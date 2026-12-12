package io.knowledgebot;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.http.HttpStatus;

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
            var second = queries.embedIfNeeded("github-101", "几点交接？", () -> true).toFuture();
            assertThat(queries.embedIfNeeded("github-101", "几点交接？", () -> false).block(Duration.ofSeconds(4))).isNull();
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
}
