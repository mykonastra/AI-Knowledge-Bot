package io.knowledgebot;

import java.util.HashMap;
import java.util.Map;

import reactor.core.publisher.Mono;

final class SharedRead<K, V> {
    private final Map<K, Mono<V>> active = new HashMap<>();

    Mono<V> share(K key, Mono<V> read) {
        return Mono.defer(() -> {
            synchronized (active) {
                // Subscribers can detach independently. Completed values and errors leave the registry.
                return active.computeIfAbsent(key, current -> read.doOnTerminate(() -> {
                    synchronized (active) {
                        active.remove(current);
                    }
                }).cache());
            }
        });
    }
}
