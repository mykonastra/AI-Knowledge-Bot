package io.knowledgebot;

import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

@Component
final class InferenceGate {
    // One local Ollama job at a time keeps a small CPU-only server responsive.
    private final Semaphore slots = new Semaphore(1);

    <T> T run(Supplier<T> job) {
        Semaphore slot = acquire();
        try {
            return job.get();
        } finally {
            slot.release();
        }
    }

    <T> Flux<T> stream(Supplier<Flux<T>> job) {
        return Flux.using(this::acquire, slot -> job.get(), Semaphore::release);
    }

    private Semaphore acquire() {
        if (!slots.tryAcquire()) {
            throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, "本地模型或索引正在处理请求，请稍后重试。");
        }
        return slots;
    }
}
