package io.knowledgebot;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
        String current = ChromaStore.sha256((identity + "\n" + DocumentParser.MARKDOWN_REVISION).getBytes(StandardCharsets.UTF_8));
        var previous = new ChromaStore.IndexedDocument(documentId, title, 1, bytes.length, "now");
        when(store.findDocuments(workspace, "archive/github-101", List.of(current, documentId)))
                .thenReturn(Map.of(documentId, new ChromaStore.LocatedDocument(workspace, previous)));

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
    void archiveAndDeleteCanFinishWhileAnotherUploadAwaitsEmbeddings() throws Exception {
        var embeddingStarted = new CountDownLatch(1);
        var releaseEmbedding = new CountDownLatch(1);
        when(embeddings.embed(anyList())).thenAnswer(invocation -> {
            embeddingStarted.countDown();
            if (!releaseEmbedding.await(8, TimeUnit.SECONDS)) {
                throw new IllegalStateException("The embedding was not released");
            }
            return List.of(new float[]{1f});
        });
        var archived = new ChromaStore.IndexedDocument("archive-me", "手册.md", 1, 16, "now");
        var deleted = new ChromaStore.IndexedDocument("delete-me", "草稿.md", 1, 16, "now");
        when(store.documents("github-202", archived.id(), 1)).thenReturn(List.of(archived));
        when(store.documents("github-202", deleted.id(), 1)).thenReturn(List.of(deleted));
        var upload = CompletableFuture.supplyAsync(() ->
                library.add("github-101", "上传.md", "正在收录。".getBytes(StandardCharsets.UTF_8)), Thread::startVirtualThread);
        try {
            assertThat(embeddingStarted.await(5, TimeUnit.SECONDS)).isTrue();
            library.setArchived("github-202", archived.id(), true);
            library.remove("github-202", deleted.id());
            assertThat(upload.isDone()).isFalse();
            verify(store).moveDocument("github-202", "archive/github-202", archived);
            verify(store).delete("github-202", deleted.id());
        } finally {
            releaseEmbedding.countDown();
        }
        assertThat(upload.get(5, TimeUnit.SECONDS).title()).isEqualTo("上传.md");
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
    void archivedUploadUsesTheSameIdentityAndOnlyWritesToTheArchive() {
        String workspace = "github-101";
        String archive = "archive/" + workspace;
        String title = "手册.md";
        byte[] bytes = "等待审阅的内容。".getBytes(StandardCharsets.UTF_8);
        when(embeddings.embed(anyList())).thenReturn(List.of(new float[]{1f}));

        var document = library.addArchived(workspace, title, bytes);
        String identity = workspace + "\n" + title + "\n" + ChromaStore.sha256(bytes);
        String legacy = ChromaStore.sha256(identity.getBytes(StandardCharsets.UTF_8));
        when(store.findDocuments(workspace, archive, List.of(document.id(), legacy)))
                .thenReturn(Map.of(document.id(), new ChromaStore.LocatedDocument(archive, document)));

        assertThat(library.addArchived(workspace, title, bytes)).isEqualTo(document);
        assertThatThrownBy(() -> library.add(workspace, title, bytes))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT))
                .hasMessageContaining("已归档");
        verify(embeddings).embed(anyList());
        verify(store).upsert(eq(archive), eq(document), anyList(), anyList());
        verify(store, never()).upsert(eq(workspace), any(), anyList(), anyList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"手册.DOCX", "手册.md"})
    void ordinaryUploadReusesLegacyWhileReextractionOnlyReusesTheCurrentRevision(String title) {
        String workspace = "github-101";
        String archive = "archive/" + workspace;
        byte[] bytes = new byte[]{1, 3, 5};
        String identity = workspace + "\n" + title + "\n" + ChromaStore.sha256(bytes);
        String legacy = ChromaStore.sha256(identity.getBytes(StandardCharsets.UTF_8));
        var ids = new ArrayList<>(new DocumentParser().extractionRevisions(title).stream()
                .map(revision -> ChromaStore.sha256((identity + "\n" + revision).getBytes(StandardCharsets.UTF_8))).toList());
        String current = ids.getFirst();
        ids.add(legacy);
        var old = new ChromaStore.IndexedDocument(legacy, title, 2, bytes.length, "then");
        var reextracted = new ChromaStore.IndexedDocument(current, title, 1, bytes.length, "now");
        when(store.findDocuments(workspace, archive, ids)).thenReturn(Map.of(
                legacy, new ChromaStore.LocatedDocument(workspace, old),
                current, new ChromaStore.LocatedDocument(archive, reextracted)));
        when(store.findDocuments(workspace, archive, List.of(current))).thenReturn(
                Map.of(current, new ChromaStore.LocatedDocument(archive, reextracted)),
                Map.of(current, new ChromaStore.LocatedDocument(workspace, reextracted)));

        assertThat(library.add(workspace, title, bytes)).isEqualTo(old);
        assertThat(library.addArchived(workspace, title, bytes)).isEqualTo(reextracted);
        assertThat(library.reextractArchived(workspace, title, bytes)).isEqualTo(reextracted);
        assertThatThrownBy(() -> library.reextractArchived(workspace, title, bytes))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> library.reextractArchived(workspace, "手册.pdf", bytes))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        verifyNoInteractions(embeddings);
        verify(store, never()).upsert(anyString(), any(), anyList(), anyList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"docx-v3", "docx-v2"})
    void ordinaryWordRetryReusesAnImportFromThePreviousParserRevision(String previousRevision) {
        String workspace = "github-101";
        String archive = "archive/" + workspace;
        String title = "手册.docx";
        byte[] bytes = {1, 3, 5};
        String identity = workspace + "\n" + title + "\n" + ChromaStore.sha256(bytes);
        String legacy = ChromaStore.sha256(identity.getBytes(StandardCharsets.UTF_8));
        var revisions = List.of("docx-v4", "docx-v3", "docx-v2").stream().collect(Collectors.toMap(
                revision -> revision, revision -> ChromaStore.sha256((identity + "\n" + revision).getBytes(StandardCharsets.UTF_8))));
        String previous = revisions.get(previousRevision);
        var existing = new ChromaStore.IndexedDocument(previous, title, 1, bytes.length, "then");
        when(store.findDocuments(workspace, archive, List.of(revisions.get("docx-v4"), revisions.get("docx-v3"),
                revisions.get("docx-v2"), legacy)))
                .thenReturn(Map.of(previous, new ChromaStore.LocatedDocument(workspace, existing)));

        assertThat(library.add(workspace, title, bytes)).isEqualTo(existing);
        verifyNoInteractions(embeddings);
        verify(store, never()).upsert(anyString(), any(), anyList(), anyList());
    }

    @Test
    void replacementMovesBothVersionsOnceAndAllowsRollbackWithTheReversePair() {
        String workspace = "github-101";
        String archive = "archive/" + workspace;
        var old = new ChromaStore.IndexedDocument("old", "手册.md", 1, 16, "before");
        var candidate = new ChromaStore.IndexedDocument("candidate", "手册.md", 2, 32, "now");
        Map<String, ChromaStore.LocatedDocument> before = Map.of(
                "old", new ChromaStore.LocatedDocument(workspace, old),
                "candidate", new ChromaStore.LocatedDocument(archive, candidate));
        Map<String, ChromaStore.LocatedDocument> after = Map.of(
                "old", new ChromaStore.LocatedDocument(archive, old),
                "candidate", new ChromaStore.LocatedDocument(workspace, candidate));
        when(store.findDocuments(workspace, archive, List.of("old", "candidate"))).thenReturn(before, after);
        when(store.findDocuments(workspace, archive, List.of("candidate", "old"))).thenReturn(after);

        gate.run(() -> {
            library.replaceVersion(workspace, "old", "candidate");
            library.replaceVersion(workspace, "old", "candidate");
            library.replaceVersion(workspace, "candidate", "old");
            return null;
        });

        verify(store).swapVersions(workspace, archive, old, candidate);
        verify(store).swapVersions(workspace, archive, candidate, old);
        verifyNoInteractions(embeddings);
    }

    @Test
    void replacementRequiresTwoOwnedVersionsWithMatchingTitlesAndOppositeStates() {
        String workspace = "github-101";
        String archive = "archive/" + workspace;
        var current = new ChromaStore.LocatedDocument(workspace,
                new ChromaStore.IndexedDocument("old", "手册.md", 1, 16, "before"));
        var activeCandidate = new ChromaStore.LocatedDocument(workspace,
                new ChromaStore.IndexedDocument("candidate", "手册.md", 1, 16, "now"));
        var unrelated = new ChromaStore.LocatedDocument(archive,
                new ChromaStore.IndexedDocument("candidate", "其他文档.md", 1, 16, "now"));
        when(store.findDocuments(workspace, archive, List.of("old", "candidate"))).thenReturn(
                Map.of("old", current),
                Map.of("old", current, "candidate", activeCandidate),
                Map.of("old", current, "candidate", unrelated));

        assertThatThrownBy(() -> library.replaceVersion(workspace, "old", "old"))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> library.replaceVersion(workspace, "old", "candidate"))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> library.replaceVersion(workspace, "old", "candidate"))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT))
                .hasMessageContaining("状态已变化");
        assertThatThrownBy(() -> library.replaceVersion(workspace, "old", "candidate"))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT))
                .hasMessageContaining("同名");
        verify(store, never()).swapVersions(anyString(), anyString(), any(), any());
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
    void readerOutlineGroupsAdjacentSectionsAndPreservesOriginalPdfPageNumbers() {
        String workspace = "github-101";
        var first = new ChromaStore.PassagePosition(1, 0, "上线准备");
        var middle = new ChromaStore.PassagePosition(3, 0, "回滚");
        var last = new ChromaStore.PassagePosition(4, 0, "上线准备");
        when(store.positions(workspace, "markdown")).thenReturn(List.of(
                first, new ChromaStore.PassagePosition(2, 0, "上线准备"), middle, last));
        var pdfStart = new ChromaStore.PassagePosition(1, 2, "");
        var pdfNext = new ChromaStore.PassagePosition(3, 5, "");
        when(store.positions("archive/" + workspace, "pdf")).thenReturn(List.of(
                pdfStart, new ChromaStore.PassagePosition(2, 2, ""), pdfNext));

        assertThat(library.outline(workspace, "markdown", false)).containsExactly(first, middle, last);
        assertThat(library.outline(workspace, "pdf", true)).containsExactly(pdfStart, pdfNext);
        assertThatThrownBy(() -> library.outline("github-202", "pdf", true))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
        verifyNoInteractions(embeddings);
    }

    @Test
    void findInArchivedDocumentMatchesHeadingOnceAndKeepsUtf16TextOffsets() {
        String workspace = "github-101";
        String heading = "AUD-270 复核";
        String body = "🚦请按 AUD-270 办理。";
        var document = new ChromaStore.IndexedDocument("doc", "巡检.md", 3, 100, "now");
        when(store.content("archive/" + workspace, "doc")).thenReturn(Optional.of(
                new ChromaStore.DocumentContent(document, List.of(
                        new DocumentParser.Passage("记录复核过程。", heading, 0, 1),
                        new DocumentParser.Passage(body, heading, 0, 2),
                        new DocumentParser.Passage("AUD-2700 另行办理。", "说明", 0, 3)))));

        var hits = gate.run(() -> library.findInDocument(workspace, "doc", true, "aud-270"));

        assertThat(hits).containsExactly(
                new DocumentLibrary.PassageHit(1, 0, heading, new TextSearch.Range(0, 7), null),
                new DocumentLibrary.PassageHit(2, 0, heading, null, new TextSearch.Range(5, 12)));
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

    @Test
    void repeatedPassageSearchUsesTheCurrentDocumentAfterReimport() {
        String workspace = "github-101";
        var document = new ChromaStore.IndexedDocument("doc", "值班规范.md", 1, 50, "yesterday");
        var afterReimport = new ChromaStore.IndexedDocument("doc", "值班规范.md", 1, 81, "today");
        when(store.documents(workspace, "doc", 1)).thenReturn(List.of(document), List.of(afterReimport), List.of());
        when(store.content(workspace, "doc")).thenReturn(
                Optional.of(new ChromaStore.DocumentContent(document, List.of(
                        new DocumentParser.Passage("复核原文。", "", 0, 1)))),
                Optional.of(new ChromaStore.DocumentContent(afterReimport, List.of(
                        new DocumentParser.Passage("应重新复核原文。", "", 0, 1)))));

        var original = library.findInDocument(workspace, "doc", false, "复核");
        assertThat(library.findInDocument(workspace, "doc", false, "复核")).isEqualTo(original);
        verify(store).content(workspace, "doc");

        assertThat(library.findInDocument(workspace, "doc", false, "复核"))
                .containsExactly(new DocumentLibrary.PassageHit(1, 0, "", null, new TextSearch.Range(3, 5)));
        assertThatThrownBy(() -> library.findInDocument(workspace, "doc", false, "复核"))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(store, times(3)).documents(workspace, "doc", 1);
        verify(store, times(2)).content(workspace, "doc");
    }

    @Test
    void differentPassageSearchesReuseOneDocumentReadAndCheckAccessEveryTime() {
        String workspace = "github-101";
        var document = new ChromaStore.IndexedDocument("doc", "巡检.md", 2, 100, "now");
        var content = new ChromaStore.DocumentContent(document, List.of(
                new DocumentParser.Passage("记录检查结果。", "交接", 0, 1),
                new DocumentParser.Passage("归档巡检清单。", "复核", 0, 2)));
        when(store.documents(workspace, "doc", 1)).thenReturn(List.of(document), List.of());
        when(store.content(workspace, "doc")).thenReturn(Optional.of(content), Optional.of(content), Optional.empty());

        assertThat(library.findInDocument(workspace, "doc", false, "交接"))
                .containsExactly(new DocumentLibrary.PassageHit(1, 0, "交接", new TextSearch.Range(0, 2), null));
        assertThat(library.findInDocument(workspace, "doc", false, "巡检"))
                .containsExactly(new DocumentLibrary.PassageHit(2, 0, "复核", null, new TextSearch.Range(2, 4)));
        verify(store).content(workspace, "doc");
        verify(store).documents(workspace, "doc", 1);
        assertThatThrownBy(() -> library.findInDocument(workspace, "doc", false, "巡检"))
                .isInstanceOfSatisfying(ApiProblem.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }
}
