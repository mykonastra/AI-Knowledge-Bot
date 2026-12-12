package io.knowledgebot;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

@Component
final class InferenceGate {
    // One local Ollama job at a time keeps a small CPU-only server responsive.
    private static final String MODEL_BUSY = "本地模型或索引正在处理请求，请稍后重试。";
    private final Semaphore modelSlot = new Semaphore(1);
    private final Semaphore lookupSlots = new Semaphore(8);

    <T> T run(Supplier<T> job) {
        return runWithPermit(modelSlot, MODEL_BUSY, job);
    }

    <T> CompletableFuture<T> submit(Supplier<T> job) {
        Semaphore slot = acquire(modelSlot, MODEL_BUSY);
        try {
            // Reserve the slot before starting the worker so unrelated jobs still fail fast.
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return job.get();
                } finally {
                    slot.release();
                }
            }, Thread::startVirtualThread);
        } catch (RuntimeException | Error exception) {
            slot.release();
            throw exception;
        }
    }

    <T> T lookup(Supplier<T> job) {
        return runWithPermit(lookupSlots, "原文检索请求较多，请稍后重试。", job);
    }

    private <T> T runWithPermit(Semaphore slots, String busy, Supplier<T> job) {
        Semaphore slot = acquire(slots, busy);
        try {
            return job.get();
        } finally {
            slot.release();
        }
    }

    <T> Flux<T> stream(Supplier<Flux<T>> job) {
        return Flux.using(() -> acquire(modelSlot, MODEL_BUSY), slot -> job.get(), Semaphore::release);
    }

    private Semaphore acquire(Semaphore slots, String busy) {
        if (!slots.tryAcquire()) {
            throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, busy);
        }
        return slots;
    }
}
