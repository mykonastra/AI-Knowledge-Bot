package io.knowledgebot;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
    void startupReturnsWhileTheDemoIndexRetriesAProviderFailure() throws Exception {
        var demo = new DocumentLibrary(new DocumentParser(), store, embeddings, gate,
                new KnowledgeSettings(URI.create("http://localhost:8000"), true, 0.51,
                        URI.create("http://localhost:8080"), new KnowledgeSettings.OAuth(false, null, null, null)));
        var failedAttempt = new CountDownLatch(1);
        var modelReady = new AtomicBoolean(false);
        when(embeddings.embed(anyList())).thenAnswer(invocation -> {
            if (!modelReady.get()) {
                failedAttempt.countDown();
                throw new IllegalStateException("embedding unavailable");
            }
            List<String> texts = invocation.getArgument(0);
            return texts.stream().map(text -> new float[]{1f}).toList();
        });

        try {
            demo.run(new DefaultApplicationArguments());
            assertThat(failedAttempt.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(demo.demoReady()).isFalse();
            verify(store, never()).upsert(anyString(), any(), anyList(), anyList());

            modelReady.set(true);
            await().atMost(Duration.ofSeconds(12)).until(demo::demoReady);
            verify(store, times(4)).upsert(eq("demo"), any(), anyList(), anyList());
        } finally {
            demo.stopDemoIndexer();
        }
    }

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
    void removingAnIndexDoesNotWaitForTheModel() {
        String workspace = "github-101";
        String id = "doc";
        when(store.documents(workspace, id, 1))
                .thenReturn(List.of(new ChromaStore.IndexedDocument(id, "手册.md", 1, 16, "now")));

        gate.run(() -> {
            library.remove(workspace, id);
            return null;
        });

        verify(store).delete(workspace, id);
        verifyNoInteractions(embeddings);
    }

    @Test
    void archiveAndRestoreCanBeRetriedWhileInferenceIsBusy() {
        String workspace = "github-101";
        String archive = "archive/github-101";
        var document = new ChromaStore.IndexedDocument("doc", "手册.md", 3, 16, "now");
        when(store.documents(workspace, "doc", 1)).thenReturn(List.of(document), List.of(), List.of(document));
        when(store.documents(archive, "doc", 1)).thenReturn(List.of(document), List.of(document), List.of());

        gate.run(() -> {
            library.setArchived(workspace, "doc", true);
            library.setArchived(workspace, "doc", true);
            library.setArchived(workspace, "doc", false);
            library.setArchived(workspace, "doc", false);
            return null;
        });

        verify(store).moveDocument(workspace, archive, document);
        verify(store).moveDocument(workspace, workspace, document);
        verifyNoInteractions(embeddings);
    }

    @Test
    void archivedDocumentsCountTowardTheWorkspaceLimit() {
        when(store.documentCount("github-101", "archive/github-101", DocumentLibrary.DOCUMENT_LIMIT))
                .thenReturn(DocumentLibrary.DOCUMENT_LIMIT);

        assertThatThrownBy(() -> library.add("github-101", "手册.md", "文档内容。".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(ApiProblem.class,
                        error -> assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT))
                .hasMessageContaining("含已归档文档");
        verifyNoInteractions(embeddings);
    }

    @Test
    void deletingAnArchivedDocumentUsesTheOwnersArchive() {
        String archive = "archive/github-101";
        when(store.documents(archive, "doc", 1))
                .thenReturn(List.of(new ChromaStore.IndexedDocument("doc", "手册.md", 1, 16, "now")));

        library.remove("github-101", "doc");

        verify(store).delete(archive, "doc");
        assertThatThrownBy(() -> library.remove("github-202", "doc"))
                .isInstanceOfSatisfying(ApiProblem.class,
                        error -> assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(store, never()).delete("archive/github-202", "doc");
        verifyNoInteractions(embeddings);
    }

    @Test
    void storingAnIndexReleasesTheModelSlotAndStillSerializesOtherWrites() {
        when(embeddings.embed(anyList())).thenReturn(List.of(new float[]{1f}));
        doAnswer(invocation -> {
            assertThat(gate.run(() -> "model available")).isEqualTo("model available");
            assertThatThrownBy(() -> library.remove("github-202", "other"))
                    .isInstanceOfSatisfying(ApiProblem.class,
                            error -> assertThat(error.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
            return null;
        }).when(store).upsert(eq("github-101"), any(), anyList(), anyList());

        var document = library.add("github-101", "手册.md", "内容。".getBytes(StandardCharsets.UTF_8));

        assertThat(document.chunks()).isEqualTo(1);
        verify(store, never()).delete(anyString(), anyString());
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

    @Test
    void repeatedEmbeddingInputsShareAVectorWhileEveryPassageIsStored() {
        var repeated = new float[]{1f, 3f};
        var separate = new float[]{2f, 4f};
        var unique = List.of("值班.md\n交接\n记录未结告警。", "值班.md\n复核\n记录未结告警。");
        when(embeddings.embed(unique)).thenReturn(List.of(repeated, separate));
        byte[] document = """
                ## 交接
                记录未结告警。
                ## 交接
                记录未结告警。
                ## 复核
                记录未结告警。
                """.getBytes(StandardCharsets.UTF_8);

        var indexed = library.add("github-101", "值班.md", document);

        assertThat(indexed.chunks()).isEqualTo(3);
        verify(embeddings).embed(unique);
        verify(store).upsert(eq("github-101"), eq(indexed), anyList(), eq(List.of(repeated, repeated, separate)));
    }

    @Test
    void inconsistentVectorDimensionsLeaveTheIndexUntouched() {
        when(embeddings.embed(anyList())).thenReturn(List.of(new float[]{1f}, new float[]{2f, 3f}));
        byte[] document = "## 交接\n核对告警。\n## 复核\n检查日志。".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> library.add("github-101", "值班.md", document)).isInstanceOf(IllegalStateException.class);

        verify(store, never()).upsert(anyString(), any(), anyList(), anyList());
    }
}
