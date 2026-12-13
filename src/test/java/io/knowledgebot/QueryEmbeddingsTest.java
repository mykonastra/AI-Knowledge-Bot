package io.knowledgebot;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.http.HttpStatus;
import reactor.core.scheduler.Schedulers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QueryEmbeddingsTest {
    private final EmbeddingModel model = mock(EmbeddingModel.class);
    private final QueryEmbeddings queries = new QueryEmbeddings(model, new InferenceGate());

    @Test
    void sameWorkspaceSharesAColdEmbeddingAndAClientCanCancelItsOwnWait() throws Exception {
        var started = new CountDownLatch(1);
        var complete = new CountDownLatch(1);
        when(model.embed(anyString())).thenAnswer(invocation -> {
            started.countDown();
            if (!complete.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test did not release the embedding");
            }
            return new float[]{1f};
        });
        var first = queries.embedIfNeeded("github-101", "几点交接？", () -> true).toFuture();

        try {
            assertThat(started.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(queries.embedIfNeeded("github-101", "几点交接？", () -> false).block(Duration.ofSeconds(4))).isNull();
            // A validated selection attaches to the in-flight vector without another asynchronous document check.
            var second = queries.embed("github-101", "几点交接？").toFuture();
            assertThatThrownBy(() -> queries.embedIfNeeded("github-202", "几点交接？", () -> true)
                    .block(Duration.ofSeconds(4)))
                    .hasCauseInstanceOf(ApiProblem.class)
                    .satisfies(error -> assertThat(((ApiProblem) error.getCause()).status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
            assertThat(first.cancel(false)).isTrue();
            assertThatThrownBy(() -> first.get(4, TimeUnit.SECONDS)).isInstanceOf(CancellationException.class);
            assertThat(second.isDone()).isFalse();
            complete.countDown();
            assertThat(second.get(4, TimeUnit.SECONDS)).containsExactly(1f);
            verify(model).embed(anyString());
        } finally {
            complete.countDown();
        }
    }

    @Test
    void failedEmbeddingCanBeRetriedWithoutReusingTheFailedComputation() {
        when(model.embed(anyString())).thenThrow(new IllegalStateException("temporary")).thenReturn(new float[]{2f});
        assertThatThrownBy(() -> queries.embedIfNeeded("github-101", "几点交接？", () -> true).block(Duration.ofSeconds(4)))
                .isInstanceOf(IllegalStateException.class).hasMessage("temporary");
        assertThat(queries.embedIfNeeded("github-101", "几点交接？", () -> true).block(Duration.ofSeconds(4))).containsExactly(2f);
        verify(model, times(2)).embed(anyString());
    }

    @Test
    void aNonFiniteQueryVectorIsRejectedAndCanBeRecalculated() {
        when(model.embed(anyString())).thenReturn(new float[]{Float.NaN}, new float[]{1f});
        assertThatThrownBy(() -> queries.embedIfNeeded("github-101", "几点交接？", () -> true).block(Duration.ofSeconds(4)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(queries.embedIfNeeded("github-101", "几点交接？", () -> true).block(Duration.ofSeconds(4))).containsExactly(1f);
        verify(model, times(2)).embed(anyString());
    }

    @Test
    void concurrentColdRequestsShareTheDocumentCheckAndSurviveCancellation() throws Exception {
        var reads = new AtomicInteger();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        BooleanSupplier hasDocuments = () -> {
            if (reads.incrementAndGet() == 1) {
                started.countDown();
                try {
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("Test document check was interrupted");
                }
            }
            return true;
        };
        when(model.embed(anyString())).thenReturn(new float[]{1f});
        var first = queries.embedIfNeeded("github-101", "交接时间？", hasDocuments)
                .subscribeOn(Schedulers.boundedElastic()).toFuture();
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var remaining = IntStream.range(0, 7).mapToObj(ignored ->
                    queries.embedIfNeeded("github-101", "交接时间？", hasDocuments).toFuture()).toList();
            assertThat(first.cancel(false)).isTrue();
            release.countDown();
            for (var request : remaining) assertThat(request.get(5, TimeUnit.SECONDS)).containsExactly(1f);
            assertThat(reads).hasValue(1);
            verify(model).embed(anyString());
        } finally {
            release.countDown();
        }
    }

    @Test
    void retriesAnEmptyOrFailedDocumentCheck() {
        var temporary = new IllegalStateException("index unavailable");
        var timeout = Duration.ofSeconds(4);
        assertThat(queries.embedIfNeeded("github-101", "几点交接？", () -> false).block(timeout)).isNull();
        assertThatThrownBy(() -> queries.embedIfNeeded("github-101", "几点交接？", () -> { throw temporary; })
                .block(timeout)).isSameAs(temporary);

        when(model.embed(anyString())).thenReturn(new float[]{1f});
        assertThat(queries.embedIfNeeded("github-101", "几点交接？", () -> true).block(timeout)).containsExactly(1f);
        verify(model).embed(anyString());
    }

    @Test
    void aValidatedSelectionAndOtherWorkspacesDoNotWaitForAnUnscopedCheck() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var unscoped = queries.embedIfNeeded("github-101", "几点交接？", () -> {
            started.countDown();
            try {
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                return false;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Test document check was interrupted");
            }
        }).toFuture();
        try {
            assertThat(started.await(4, TimeUnit.SECONDS)).isTrue();
            var timeout = Duration.ofSeconds(4);
            when(model.embed(anyString())).thenReturn(new float[]{1f});
            assertThat(queries.embed("github-101", "几点交接？").block(timeout)).containsExactly(1f);
            assertThat(queries.embedIfNeeded("github-202", "几点交接？", () -> false).block(timeout)).isNull();
            release.countDown();
            assertThat(unscoped.get(4, TimeUnit.SECONDS)).isNull();
            verify(model).embed(anyString());
        } finally {
            release.countDown();
        }
    }
}
