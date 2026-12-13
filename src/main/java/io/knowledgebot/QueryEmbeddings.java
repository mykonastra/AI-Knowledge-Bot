package io.knowledgebot;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Component
final class QueryEmbeddings {
    private static final int MAX_ENTRIES = 64;
    private static final long TTL_NANOS = Duration.ofMinutes(5).toNanos();
    private final LinkedHashMap<Key, Entry> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Key, CompletableFuture<float[]>> inFlight = new HashMap<>();
    private final Map<String, Mono<Boolean>> documentChecks = new HashMap<>();
    private final EmbeddingModel model;
    private final InferenceGate inference;

    QueryEmbeddings(EmbeddingModel model, InferenceGate inference) {
        this.model = model;
        this.inference = inference;
    }

    static final class Unavailable extends IllegalStateException {
        Unavailable(RuntimeException cause) {
            super(cause.getMessage(), cause);
        }
    }

    Mono<float[]> embedIfNeeded(String workspace, String question, BooleanSupplier hasDocuments) {
        return embed(workspace, question, Mono.defer(() -> sharedDocumentCheck(workspace, hasDocuments)));
    }

    Mono<float[]> embed(String workspace, String question) {
        return embed(workspace, question, Mono.just(true));
    }

    private Mono<float[]> embed(String workspace, String question, Mono<Boolean> hasDocuments) {
        Key key = new Key(workspace, ChromaStore.sha256(question.getBytes(StandardCharsets.UTF_8)));
        return Mono.defer(() -> {
            var cached = cachedVector(key);
            if (cached.isPresent()) {
                return Mono.just(cached.get());
            }
            // A cancelled HTTP request only detaches its own subscriber from the shared work.
            return hasDocuments.filter(Boolean::booleanValue)
                    .flatMap(ignored -> Mono.fromFuture(sharedVector(key, question), true));
        });
    }

    private Mono<Boolean> sharedDocumentCheck(String workspace, BooleanSupplier read) {
        synchronized (documentChecks) {
            // Share active reads only. The next request must observe any intervening library change.
            return documentChecks.computeIfAbsent(workspace, key -> Mono.fromSupplier(read::getAsBoolean)
                    .subscribeOn(Schedulers.boundedElastic())
                    .doOnTerminate(() -> {
                        synchronized (documentChecks) {
                            documentChecks.remove(key);
                        }
                    })
                    .cache());
        }
    }

    private CompletableFuture<float[]> sharedVector(Key key, String question) {
        synchronized (cache) {
            var cached = cachedVector(key);
            if (cached.isPresent()) {
                return CompletableFuture.completedFuture(cached.get());
            }
            var running = inFlight.get(key);
            if (running != null && !running.isDone()) {
                return running;
            }
            CompletableFuture<float[]> started;
            try {
                started = inference.submit(() -> embedAndCache(key, question));
            } catch (ApiProblem busy) {
                throw new Unavailable(busy);
            }
            inFlight.put(key, started);
            started.whenComplete((vector, error) -> {
                synchronized (cache) {
                    inFlight.remove(key, started);
                }
            });
            return started;
        }
    }

    private Optional<float[]> cachedVector(Key key) {
        synchronized (cache) {
            long now = System.nanoTime();
            Entry entry = cache.get(key);
            if (entry != null && now - entry.expiresAt() < 0) {
                return Optional.of(entry.vector());
            }
            cache.remove(key);
            return Optional.empty();
        }
    }

    private float[] embedAndCache(Key key, String question) {
        float[] vector;
        try {
            // Qwen3 Embedding uses an instruction for queries and raw text for indexed passages.
            vector = model.embed("Instruct: Retrieve passages that answer the user's question\nQuery: " + question);
            if (!ChromaStore.validVector(vector)) {
                throw new IllegalStateException("Embedding model returned an invalid query vector");
            }
        } catch (CancellationException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new Unavailable(exception);
        }
        synchronized (cache) {
            cache.put(key, new Entry(vector, System.nanoTime() + TTL_NANOS));
            if (cache.size() > MAX_ENTRIES) {
                cache.pollFirstEntry();
            }
        }
        return vector;
    }

    private record Key(String workspace, String questionHash) {}
    private record Entry(float[] vector, long expiresAt) {}
}
