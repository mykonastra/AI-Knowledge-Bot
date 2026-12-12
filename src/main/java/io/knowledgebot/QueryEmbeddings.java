package io.knowledgebot;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Component;

@Component
final class QueryEmbeddings {
    private static final int MAX_ENTRIES = 64;
    private static final long TTL_NANOS = Duration.ofMinutes(5).toNanos();
    private final LinkedHashMap<Key, Entry> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final EmbeddingModel model;

    QueryEmbeddings(EmbeddingModel model) {
        this.model = model;
    }

    Optional<float[]> embedIfNeeded(String workspace, String question, BooleanSupplier hasDocuments) {
        Key key = new Key(workspace, ChromaStore.sha256(question.getBytes(StandardCharsets.UTF_8)));
        synchronized (cache) {
            long now = System.nanoTime();
            Entry entry = cache.get(key);
            if (entry != null && now - entry.expiresAt() < 0) {
                return Optional.of(entry.vector());
            }
            cache.remove(key);
        }
        if (!hasDocuments.getAsBoolean()) {
            return Optional.empty();
        }

        // Qwen3 Embedding uses an instruction for queries and raw text for indexed passages.
        float[] vector = model.embed("Instruct: Retrieve passages that answer the user's question\nQuery: " + question);
        if (vector == null || vector.length == 0) {
            throw new IllegalStateException("Embedding model returned an empty query vector");
        }
        synchronized (cache) {
            cache.put(key, new Entry(vector, System.nanoTime() + TTL_NANOS));
            if (cache.size() > MAX_ENTRIES) {
                cache.pollFirstEntry();
            }
        }
        return Optional.of(vector);
    }

    private record Key(String workspace, String questionHash) {}
    private record Entry(float[] vector, long expiresAt) {}
}
