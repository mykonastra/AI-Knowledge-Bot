package io.knowledgebot;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Component;

@Component
final class QueryEmbeddings {
    private static final int MAX_ENTRIES = 64;
    private static final long TTL_NANOS = Duration.ofMinutes(5).toNanos();
    private final LinkedHashMap<Key, Entry> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Key, CompletableFuture<float[]>> inFlight = new HashMap<>();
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

    Optional<float[]> embedIfNeeded(String workspace, String question, BooleanSupplier hasDocuments) {
        Key key = new Key(workspace, ChromaStore.sha256(question.getBytes(StandardCharsets.UTF_8)));
        var cached = cachedVector(key);
        if (cached.isPresent()) {
            return cached;
        }
        if (!hasDocuments.getAsBoolean()) {
            return Optional.empty();
        }
        return Optional.of(await(sharedVector(key, question)));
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
            var started = inference.submit(() -> embedAndCache(key, question));
            inFlight.put(key, started);
            started.whenComplete((vector, error) -> {
                synchronized (cache) {
                    inFlight.remove(key, started);
                }
            });
            return started;
        }
    }

    private float[] await(CompletableFuture<float[]> pending) {
        try {
            // Request cancellation stops this wait. The same computation may still have other callers.
            return pending.get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Question embedding wait interrupted");
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            if (exception.getCause() instanceof Error cause) {
                throw cause;
            }
            throw new IllegalStateException("Question embedding failed", exception.getCause());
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
