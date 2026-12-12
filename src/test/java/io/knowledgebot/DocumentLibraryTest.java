package io.knowledgebot;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DocumentLibraryTest {
    private final ChromaStore store = mock(ChromaStore.class);
    private final EmbeddingModel embeddings = mock(EmbeddingModel.class);
    private final InferenceGate gate = new InferenceGate();
    private final DocumentLibrary library = new DocumentLibrary(new DocumentParser(), store, embeddings, gate,
            new KnowledgeSettings(URI.create("http://localhost:8000"), false, 0.51,
                    URI.create("http://localhost:8080"), new KnowledgeSettings.OAuth(false, null, null, null)));

    @Test
    void committedUploadIsReusableWhileTheModelIsBusy() {
        String workspace = "github-101";
        String title = "手册.md";
        byte[] bytes = "此内容已收录。".getBytes(StandardCharsets.UTF_8);
        String identity = workspace + "\n" + title + "\n" + ChromaStore.sha256(bytes);
        String documentId = ChromaStore.sha256(identity.getBytes(StandardCharsets.UTF_8));
        var previous = new ChromaStore.IndexedDocument(documentId, title, 1, bytes.length, "now");
        when(store.documents(workspace, documentId, 1)).thenReturn(List.of(previous));

        assertThat(gate.run(() -> library.add(workspace, title, bytes))).isEqualTo(previous);
        assertThatThrownBy(() -> gate.run(() -> library.add("github-202", title, bytes)))
                .isInstanceOfSatisfying(ApiProblem.class,
                        error -> assertThat(error.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        verifyNoInteractions(embeddings);
        verify(store, never()).upsert(anyString(), any(), anyList(), anyList());
    }

    @Test
    void failureAfterTheFirstEmbeddingBatchLeavesNothingToCleanBeforeRetry() {
        byte[] bytes = IntStream.rangeClosed(1, 17).mapToObj(index -> "## 小节 " + index + "\n\n测试正文段落。")
                .collect(Collectors.joining("\n\n")).getBytes(StandardCharsets.UTF_8);
        var failSecondBatch = new AtomicBoolean(true);
        when(embeddings.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            if (texts.size() == 1 && failSecondBatch.getAndSet(false)) {
                throw new IllegalStateException("temporary");
            }
            return texts.stream().map(text -> new float[]{1f}).toList();
        });

        assertThatThrownBy(() -> library.add("github-101", "长手册.md", bytes))
                .isInstanceOf(IllegalStateException.class).hasMessage("temporary");
        verify(store, never()).upsert(anyString(), any(), anyList(), anyList());

        var indexed = library.add("github-101", "长手册.md", bytes);
        assertThat(indexed.chunks()).isEqualTo(17);
        verify(store).upsert(eq("github-101"), eq(indexed), anyList(), anyList());
    }
}
