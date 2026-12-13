package io.knowledgebot;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import io.knowledgebot.Answers.Mode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AnswersTest {
    private final ChromaStore store = mock(ChromaStore.class);
    private final EmbeddingModel embeddings = mock(EmbeddingModel.class);
    private final OllamaChatModel chat = mock(OllamaChatModel.class);
    private final InferenceGate inference = new InferenceGate();
    private final Answers answers = new Answers(store, new DocumentCodeIndex(store), new QueryEmbeddings(embeddings, inference),
            chat, inference, new ObjectMapper(),
            new KnowledgeSettings(URI.create("http://localhost:8000"), true, 0.51,
                    URI.create("http://localhost:8080"), new KnowledgeSettings.OAuth(false, null, null, null)));

    @BeforeEach
    void configureModelsAndIndex() {
        when(chat.getOptions()).thenReturn(OllamaChatOptions.builder().model("test-chat-model")
                .numPredict(240).seed(42).numThread(2).keepAlive("1m").build());
        when(store.indexVersion(anyString())).thenReturn("current");
    }

    @Test
    void missingEvidenceSkipsTheChatModel() {
        retrievedMatch(0.88);
        assertThat(events()).extracting(ServerSentEvent::event).containsExactly("status", "sources", "replace", "done");
        verifyNoInteractions(chat);
    }

    @Test
    void rawSearchRejectsAnInvalidatedScopeEvenWhenItsEmbeddingIsCached() {
        List<String> scope = List.of("doc-a", "doc-b");
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(scope), any(float[].class), eq(4)))
                .thenReturn(List.of(new ChromaStore.Match("doc-a", "排班制度", "交接", 0, 1, "应当交接。", 0.25)));
        var matches = events("几点交班？", scope, Mode.SEARCH);
        assertThat(matches).extracting(ServerSentEvent::event).containsExactly("status", "sources", "done");
        assertThat(matches.get(1).data().toString()).contains("排班制度");
        assertThat(matches.getLast().data().toString()).contains("outcome=matched", "cited=[]");

        doThrow(new ApiProblem(HttpStatus.CONFLICT, "文档范围变化", "documentScopeChanged"))
                .when(store).requireDocuments("github-101", scope);
        var afterDeletion = events("几点交班？", scope, Mode.SEARCH);
        assertThat(afterDeletion).extracting(ServerSentEvent::event).containsExactly("status", "failure");
        assertThat(afterDeletion.getLast().data().toString()).contains("status=409", "code=documentScopeChanged");
        verify(store, times(2)).requireDocuments("github-101", scope);
        verify(store).query(eq("github-101"), eq(scope), any(float[].class), eq(4));
        verifyNoInteractions(chat);
    }

    @Test
    void semanticSearchRefillsRepeatedPassagesWithoutCollapsingDifferentEvidenceLocations() {
        var documents = List.of("manual", "policy");
        String question = "记录巡检需要注意什么？";
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        String repeated = "登记巡检编号。";
        var top = IntStream.rangeClosed(1, 4).mapToObj(part ->
                new ChromaStore.Match("manual", "值班手册", "交接", 1, part, repeated, 0.1)).toList();
        var expanded = new ArrayList<>(top);
        expanded.addAll(List.of(
                new ChromaStore.Match("manual", "值班手册", "交接", 2, 5, repeated, 0.15),
                new ChromaStore.Match("manual", "值班手册", "抽查", 2, 6, repeated, 0.2),
                new ChromaStore.Match("policy", "巡检制度", "交接", 1, 1, "回执需要保留至下一班。", 0.25)));
        when(store.query(eq("github-101"), eq(documents), any(float[].class), eq(4))).thenReturn(top);
        when(store.query(eq("github-101"), eq(documents), any(float[].class), eq(16))).thenReturn(expanded);

        var result = events(question, documents, Mode.SEARCH);
        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "sources", "done");
        var sources = ((List<?>) result.get(1).data()).stream().map(Answers.Source.class::cast).toList();
        assertThat(sources).extracting(Answers.Source::part).containsExactly(1, 5, 6, 1);
        assertThat(sources.getLast().documentId()).isEqualTo("policy");
        assertThat(sources.getLast().excerpt()).isEqualTo("回执需要保留至下一班。");
        verify(store).query(eq("github-101"), eq(documents), any(float[].class), eq(16));
        verifyNoInteractions(chat);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void archiveDuringAnIndexReadReportsTheChangedSelection(boolean continuation) {
        String workspace = "github-101";
        String question = "执行巡检";
        var scope = List.of("manual");
        var revision = new AtomicReference<>("before");
        when(store.indexVersion(workspace)).thenAnswer(invocation -> revision.get());
        doAnswer(invocation -> {
            if (revision.get().equals("after")) {
                throw new ApiProblem(HttpStatus.CONFLICT, "文档范围变化", "documentScopeChanged");
            }
            return null;
        }).when(store).requireDocuments(workspace, scope);
        var hit = new ChromaStore.Match("manual", "手册", "巡检计划", 0, 5, "执行巡检并记录结果。", 0.25);
        String cursor = null;
        if (continuation) {
            String pattern = TextSearch.exact(question).storagePattern();
            when(store.findTextPage(workspace, scope, pattern, 0, 4))
                    .thenReturn(new ChromaStore.TextPage(List.of(hit), true));
            var first = events(question, scope, Mode.EXACT);
            cursor = ((Map<?, ?>) first.getLast().data()).get("nextCursor").toString();
            when(store.findTextPage(workspace, scope, pattern, 4, 4)).thenAnswer(invocation -> {
                revision.set("after");
                return new ChromaStore.TextPage(List.of(hit), false);
            });
        } else {
            when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
            when(store.query(eq(workspace), eq(scope), any(float[].class), eq(4))).thenAnswer(invocation -> {
                revision.set("after");
                return List.of(hit);
            });
        }
        var mode = continuation ? Mode.EXACT : Mode.SEARCH;
        var result = events(new Answers.Request(question, scope, mode, cursor, List.of(), false));
        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "failure");
        assertThat(result.getLast().data().toString()).contains("status=409", "code=documentScopeChanged");
    }

    @Test
    void aColdSearchWithNoAccessibleDocumentsSkipsBothModels() {
        var events = events("几点交班？", List.of(), Mode.SEARCH);
        assertThat(events.getLast().data().toString()).contains("outcome=insufficient");
        verifyNoInteractions(chat, embeddings);
    }

    @Test
    void aScopeMutationDuringEmbeddingIsRevalidatedBeforeReturningEvidence() {
        String workspace = "github-101";
        var scope = List.of("manual", "policy");
        var revision = new AtomicReference<>("before");
        when(store.indexVersion(workspace)).thenAnswer(invocation -> revision.get());
        doAnswer(invocation -> {
            if (revision.get().equals("after")) {
                throw new ApiProblem(HttpStatus.CONFLICT, "文档范围变化", "documentScopeChanged");
            }
            return null;
        }).when(store).requireDocuments(workspace, scope);
        when(embeddings.embed(anyString())).thenAnswer(invocation -> {
            revision.set("after");
            return new float[]{1f};
        });

        var result = events("核对工单的办理要求。", scope, Mode.ANSWER);

        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "failure");
        assertThat(result.getLast().data().toString()).contains("status=409", "code=documentScopeChanged");
        verify(store, times(2)).requireDocuments(workspace, scope);
        verify(store, never()).query(anyString(), any(), any(), anyInt());
        verifyNoInteractions(chat);
    }

    @Test
    void exactLookupSucceedsWhileOtherRequestsAreWaitingForOneEmbedding() throws Exception {
        var scope = List.of("manual");
        var preflights = new CountDownLatch(8);
        var modelStarted = new CountDownLatch(1);
        var modelReady = new CountDownLatch(1);
        var passage = new ChromaStore.Match("manual", "手册", "P1", 0, 1, "P1 在 10 分钟内确认。", 0.25);
        doAnswer(invocation -> {
            preflights.countDown();
            return null;
        }).when(store).requireDocuments("github-101", scope);
        when(embeddings.embed(anyString())).thenAnswer(invocation -> {
            modelStarted.countDown();
            if (!modelReady.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test did not release the embedding");
            }
            return new float[]{1f};
        });
        when(store.query(eq("github-101"), eq(scope), any(float[].class), eq(4))).thenReturn(List.of(passage));
        when(store.indexVersion("github-101")).thenReturn("current");
        when(store.findTextPage("github-101", scope, TextSearch.exact("p1").storagePattern(), 0, 4))
                .thenReturn(new ChromaStore.TextPage(List.of(passage), false));
        var query = new Answers.Request("多久确认？", scope, Mode.SEARCH, null, List.of(), false);
        var waiters = Flux.merge(IntStream.range(0, 8).mapToObj(index -> answers.stream("github-101", query)).toList())
                .collectList().toFuture();
        try {
            assertThat(preflights.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(modelStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(waiters.isDone()).isFalse();
            var exact = events("p1", scope, Mode.EXACT);
            assertThat(exact.getLast().data().toString()).contains("outcome=matched");
        } finally {
            modelReady.countDown();
        }
        assertThat(waiters.get(5, TimeUnit.SECONDS).stream().filter(event -> "done".equals(event.event()))).hasSize(8);
        verify(embeddings).embed(anyString());
    }

    @Test
    void rawSearchReportsMissingIdentifiersAlongsideAvailableEvidence() {
        var scope = List.of("manual");
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(scope), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("manual", "手册", "P1 故障", 0, 1, "P1 在 10 分钟内确认。", 0.25)));
        var result = events("P1 与 P42 故障需要多久确认？", scope, Mode.SEARCH);
        assertThat(result.get(1).data().toString()).contains("P1 在 10 分钟内确认");
        assertThat(result.getLast().data().toString()).contains("outcome=matched", "missingCodes=[p42]");
        verifyNoInteractions(chat);
    }

    @Test
    void aStandaloneCodeUsesScopedExactEvidenceEvenWhileTheModelIsBusy() {
        var documents = List.of("manual");
        when(store.findText("github-101", documents, TextSearch.exact("p1").storagePattern(), 4))
                .thenReturn(List.of(
                        new ChromaStore.Match("manual", "手册", "故障", 0, 1, "P10 在当日处理。", Double.NaN),
                        new ChromaStore.Match("manual", "手册", "故障", 0, 2, "P1 在十分钟内确认。", Double.NaN)));

        var result = inference.run(() -> events("p1", documents, Mode.SEARCH));

        assertThat(result.get(1).data().toString()).contains("P1 在十分钟内确认", "Range[start=0, end=2]")
                .doesNotContain("P10");
        assertThat(result.getLast().data().toString()).contains("outcome=matched");
        verifyNoInteractions(embeddings, chat);
    }

    @Test
    void aFullWidthStandaloneCodeStillBypassesTheEmbeddingModel() {
        var documents = List.of("manual");
        when(store.findText("github-101", documents, TextSearch.exact("p1").storagePattern(), 4)).thenReturn(List.of(
                new ChromaStore.Match("manual", "手册", "故障", 0, 1, "🚨 Ｐ1 要在十分钟内确认。", Double.NaN)));

        var result = inference.run(() -> events("Ｐ１", documents, Mode.SEARCH));

        assertThat(result.get(1).data().toString()).contains("Ｐ1 要在十分钟内确认", "Range[start=3, end=5]");
        assertThat(result.getLast().data().toString()).contains("outcome=matched");
        verifyNoInteractions(embeddings, chat);
    }

    @Test
    void aCodeInTheHeadingCanBeReadDirectlyWithoutEitherModel() {
        var documents = List.of("manual");
        var key = new ChromaStore.PassageKey("manual", 1);
        when(store.labels("github-101", "manual")).thenReturn(List.of(new ChromaStore.LabeledPassage(key, "手册", "P1 故障")));
        when(store.passages("github-101", documents, List.of(key))).thenReturn(List.of(
                new ChromaStore.Match("manual", "手册", "P1 故障", 0, 1, "十分钟内确认。", Double.NaN)));

        var result = inference.run(() -> events("p1", documents, Mode.SEARCH));

        assertThat(result.get(1).data().toString()).contains("P1 故障", "十分钟内确认");
        assertThat(result.getLast().data().toString()).contains("outcome=matched");
        verifyNoInteractions(embeddings, chat);
    }

    @Test
    void modelOutageCanReturnAnExcerptForACodeAppearingOnlyInTheFilename() {
        var documents = List.of("manual");
        var key = new ChromaStore.PassageKey("manual", 1);
        when(embeddings.embed(anyString())).thenThrow(new IllegalStateException("provider unavailable"));
        when(store.labels("github-101", "manual")).thenReturn(List.of(new ChromaStore.LabeledPassage(key, "OPS-286.txt", "")));
        when(store.passages("github-101", documents, List.of(key))).thenReturn(List.of(
                new ChromaStore.Match("manual", "OPS-286.txt", "", 0, 1, "记录巡查结果。", Double.NaN)));

        var result = events("OPS-286 需要记录什么？", documents, Mode.ANSWER);

        assertThat(result.get(2).data().toString()).contains("OPS-286.txt", "记录巡查结果。");
        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "fallback=embeddingUnavailable");
        verifyNoInteractions(chat);
    }

    @Test
    void unavailableEmbeddingsCanStillFindLiteralEvidenceWithoutGeneratingAnAnswer() {
        var documents = List.of("manual");
        when(embeddings.embed(anyString())).thenThrow(new IllegalStateException("provider unavailable"));
        when(store.findText("github-101", documents, TextSearch.exact("回滚复核").storagePattern(), 4)).thenReturn(List.of(
                new ChromaStore.Match("manual", "规程.md", "流程", 0, 1, "🚨 回滚复核完成后再关闭告警。", Double.NaN)));

        var result = events("回滚复核", documents, Mode.SEARCH);

        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "sources", "done");
        assertThat(result.get(1).data().toString()).contains("回滚复核完成后", "Range[start=3, end=7]");
        assertThat(result.getLast().data().toString()).contains("outcome=matched", "fallback=embeddingUnavailableLiteral");
        verifyNoInteractions(chat);
    }

    @Test
    void busyEmbeddingsReturnLiteralEvidenceOnlyWithinTheRequestedScope() {
        var documents = List.of("manual");
        when(store.findText("github-101", documents, TextSearch.exact("回滚复核").storagePattern(), 4)).thenReturn(List.of(
                new ChromaStore.Match("manual", "规程.md", "流程", 0, 1, "回滚复核完成后再关闭告警。", Double.NaN)));

        var result = inference.run(() -> events("回滚复核", documents, Mode.SEARCH));

        assertThat(result.getLast().data().toString()).contains("outcome=matched", "fallback=embeddingBusyLiteral");
        verify(store).requireDocuments("github-101", documents);
        verifyNoInteractions(embeddings, chat);
    }

    @Test
    void aLiteralMissWhileEmbeddingIsBusyReportsFailure() {
        var result = inference.run(() -> events("无关的检索词", List.of("manual"), Mode.SEARCH));

        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "failure");
        assertThat(result.getLast().data().toString()).contains("status=429");
        verifyNoInteractions(embeddings, chat);
    }

    @Test
    void rawSearchFindsTheOriginalPhraseWhenVectorScoresAreTooLow() {
        var documents = List.of("manual");
        String phrase = "执行健康检查";
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(documents), any(float[].class), eq(4))).thenReturn(List.of(
                new ChromaStore.Match("manual", "规程.md", "流程", 0, 1, "先执行健康检查，再关闭告警。", 0.9)));
        when(store.findText("github-101", documents, TextSearch.exact(phrase).storagePattern(), 4)).thenReturn(List.of(
                new ChromaStore.Match("manual", "规程.md", "流程", 0, 1, "先执行健康检查，再关闭告警。", Double.NaN)));

        var result = events(phrase, documents, Mode.SEARCH);
        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "sources", "done");
        assertThat(result.get(1).data().toString()).contains("Range[start=1, end=7]");
        assertThat(result.getLast().data().toString()).contains("outcome=matched", "fallback=semanticMissLiteral");
        verifyNoInteractions(chat);
    }

    @Test
    void modelOutageDoesNotTreatAQuestionWithoutACodeAsAnExactAnswer() {
        var documents = List.of("manual");
        when(embeddings.embed(anyString())).thenThrow(new IllegalStateException("provider unavailable"));

        assertThat(events("回滚复核", documents, Mode.ANSWER)).extracting(ServerSentEvent::event)
                .containsExactly("status", "failure");
        verify(store, never()).findText(eq("github-101"), eq(documents), anyString(), anyInt());
        verifyNoInteractions(chat);
    }

    @Test
    void anUnavailableEmbeddingModelCanStillReturnScopedOriginalsForAKnownCode() {
        var documents = List.of("manual");
        when(embeddings.embed(anyString())).thenThrow(new IllegalStateException("provider unavailable"));
        when(store.findText("github-101", documents, TextSearch.anyCode(List.of("ops-317")), 16))
                .thenReturn(List.of(new ChromaStore.Match("manual", "规程", "故障", 0, 1,
                        "OPS-317 在 12 分钟内确认。", Double.NaN)));

        var result = events("OPS-317 的确认时限是什么？", documents, Mode.ANSWER);

        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "sources", "replace", "done");
        assertThat(result.get(2).data().toString()).contains("OPS-317 在 12 分钟内确认。[1]");
        assertThat(result.getLast().data().toString())
                .contains("outcome=excerpt", "cited=[1]", "fallback=embeddingUnavailable");
        verify(store, never()).query(eq("github-101"), eq(documents), any(float[].class), eq(8));
        verifyNoInteractions(chat);
    }

    @Test
    void anOccupiedModelSlotCanStillSearchByCode() {
        var documents = List.of("manual");
        when(store.findText("github-101", documents, TextSearch.anyCode(List.of("ops-317")), 16))
                .thenReturn(List.of(new ChromaStore.Match("manual", "规程", "故障", 0, 1,
                        "OPS-317 登记处置状态。", Double.NaN)));

        var result = inference.run(() -> events("查找 OPS-317 的登记原文", documents, Mode.SEARCH));

        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "sources", "done");
        assertThat(result.getLast().data().toString())
                .contains("outcome=matched", "fallback=embeddingBusy", "cited=[]");
        verifyNoInteractions(embeddings, chat);
    }

    @Test
    void aStorageFailureDoesNotGetReportedAsAnEmbeddingFallback() {
        var documents = List.of("manual");
        doThrow(new IllegalStateException("storage unavailable")).when(store).requireDocuments("github-101", documents);

        var result = events("OPS-317 需要登记什么？", documents, Mode.ANSWER);

        assertThat(result.getLast().event()).isEqualTo("failure");
        verify(store, never()).findText(anyString(), eq(documents), anyString(), eq(16));
        verifyNoInteractions(embeddings, chat);
    }

    @Test
    void exactSearchUsesIndexAndValidatesTheHighlightWithoutEitherModel() {
        var scope = List.of("doc-a", "doc-b");
        when(store.indexVersion("github-101")).thenReturn("revision-one");
        when(store.findTextPage("github-101", scope, TextSearch.exact("p1").storagePattern(), 0, 4))
                .thenReturn(new ChromaStore.TextPage(List.of(
                new ChromaStore.Match("doc-a", "手册", "高优先", 0, 1, "🚨P10：半小时，P1 告警：十分钟。", Double.NaN),
                new ChromaStore.Match("doc-b", "手册", "低优先", 0, 1, "P10 故障。", Double.NaN)), false));
        var events = inference.run(() -> events("p1", scope, Mode.EXACT));
        assertThat(events).extracting(ServerSentEvent::event).containsExactly("status", "sources", "done");
        assertThat((List<?>) events.get(1).data()).singleElement().satisfies(result -> {
            var source = (Answers.Source) result;
            assertThat(source.documentId()).isEqualTo("doc-a");
            assertThat(source.excerpt().substring(source.match().start(), source.match().end())).isEqualTo("P1");
        });
        verifyNoInteractions(embeddings, chat);
    }

    @Test
    void exactContinuationIsBoundToTheQuerySelectionAndIndexRevision() {
        var documents = List.of("doc");
        when(store.indexVersion("github-101")).thenReturn("revision-one");
        String pattern = TextSearch.exact("巡检").storagePattern();
        var first = new ChromaStore.Match("doc", "清单", "第一段", 0, 1, "巡检第一段。", Double.NaN);
        var second = new ChromaStore.Match("doc", "清单", "第五段", 0, 5, "巡检第五段。", Double.NaN);
        when(store.findTextPage("github-101", documents, pattern, 0, 4))
                .thenReturn(new ChromaStore.TextPage(List.of(first), true));
        when(store.findTextPage("github-101", documents, pattern, 4, 4))
                .thenReturn(new ChromaStore.TextPage(List.of(second), false));

        var opening = events("巡检", documents, Mode.EXACT);
        String cursor = (String) ((Map<?, ?>) opening.getLast().data()).get("nextCursor");
        assertThat(cursor).matches(Answers.CURSOR_FORMAT);
        assertThat(((Map<?, ?>) opening.getLast().data()).get("previousCursor")).isNull();
        var next = events("巡检", documents, Mode.EXACT, cursor);
        assertThat(next.get(1).data().toString()).contains("第五段");
        assertThat(((Map<?, ?>) next.getLast().data()).get("nextCursor")).isNull();
        String previous = (String) ((Map<?, ?>) next.getLast().data()).get("previousCursor");
        assertThat(previous).matches(Answers.CURSOR_FORMAT).startsWith("0.");
        assertThat(events("巡检", documents, Mode.EXACT, previous).get(1).data().toString()).contains("第一段");
        assertThat(events("交接", documents, Mode.EXACT, cursor).getLast().data().toString()).contains("status=409");
        assertThat(events("巡检", List.of("other"), Mode.EXACT, cursor).getLast().data().toString()).contains("status=409");
        when(store.indexVersion("github-101")).thenReturn("revision-two");
        assertThat(events("巡检", documents, Mode.EXACT, cursor).getLast().data().toString()).contains("status=409");
        assertThat(events("巡检", documents, Mode.EXACT, previous).getLast().data().toString()).contains("status=409");
        verify(store, times(2)).findTextPage("github-101", documents, pattern, 0, 4);
        verify(store).findTextPage("github-101", documents, pattern, 4, 4);
        verifyNoInteractions(embeddings, chat);
    }

    @Test
    void cachedSemanticSearchCanFinishWhileInferenceIsOccupied() {
        retrievedMatch(0.25);
        var scope = List.of("doc");
        assertThat(events("几点交班？", scope, Mode.SEARCH).getLast().data().toString()).contains("outcome=matched");
        inference.run(() -> {
            assertThat(events("几点交班？", scope, Mode.SEARCH).getLast().data().toString()).contains("outcome=matched");
            assertThat(events("从未查过的语句", scope, Mode.SEARCH).getLast().event()).isEqualTo("failure");
            return null;
        });
        verify(embeddings).embed(anyString());
        verifyNoInteractions(chat);
    }

    @Test
    void busyGenerationReturnsTheRetrievedExcerptsAndTheirCitations() {
        retrievedMatch(0.25);
        events("几点交班？", List.of("doc"), Mode.SEARCH);

        var result = inference.run(this::events);

        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "sources", "replace", "done");
        assertThat(result.get(2).data().toString()).contains("工作日 17:30 进行交接。[1]");
        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "cited=[1]", "fallback=modelBusy");
        verifyNoInteractions(chat);
    }

    @Test
    void generationFailureReplacesAPartialDraftWithCitedExcerpts() {
        retrievedMatch(0.25);
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.concat(
                Flux.just(reply("{\"answer\":\"草稿中的错误时间")),
                Flux.error(new IllegalStateException("private provider payload"))));

        var result = events();

        assertThat(result).extracting(ServerSentEvent::event)
                .containsExactly("status", "sources", "status", "token", "replace", "done");
        assertThat(result.get(4).data().toString()).contains("工作日 17:30 进行交接。[1]").doesNotContain("错误时间");
        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "fallback=generationUnavailable");
        assertThat(result.toString()).doesNotContain("private provider payload");
        assertThat(inference.run(() -> "available")).isEqualTo("available");
    }

    @Test
    void streamsTokensAndReturnsCitedSources() {
        retrievedMatch(0.25);
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(
                reply("{\"answer\":\"工作日 17:30\\u"),
                reply("0020交班。\",\"citations\":[1]}")), Flux.never()));
        var events = events();
        assertThat(events).extracting(ServerSentEvent::event)
                .containsExactly("status", "sources", "status", "token", "token", "replace", "done");
        assertThat(events.get(3).data().toString()).contains("工作日 17:30");
        assertThat(events.get(4).data().toString()).contains("text= 交班。");
        assertThat(events.get(5).data().toString()).contains("工作日 17:30 交班。[1]");
        assertThat(events.getLast().data().toString()).contains("outcome=answered", "cited=[1]");
    }

    @Test
    void joinsSplitSurrogatePairsAndEscapedQuotesWithoutRepeatingThePrefix() {
        retrievedMatch(0.25, "状态正常。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(
                reply("{\"citations\":[1],\"ans"),
                reply("wer\":\"状态\\uD8"),
                reply("3D"),
                reply("\\uDC1B\\"),
                reply("\"正常\\"),
                reply("\"。\"}")));
        var events = events();
        var deltas = events.stream().filter(event -> event.event().equals("token"))
                .map(event -> (String) ((Map<?, ?>) event.data()).get("text")).toList();
        assertThat(deltas).containsExactly("状态", "🐛", "\"正常", "\"。");
        assertThat(events.get(events.size() - 2).data().toString()).contains("状态🐛\"正常\"。[1]");
    }

    @Test
    void excessiveProviderOutputStopsAndReleasesTheStreamSlot() {
        retrievedMatch(0.25);
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply("x".repeat(17_000)))).thenReturn(Flux.empty());
        var failed = events();
        assertThat(failed.getLast().event()).isEqualTo("failure");
        assertThat(failed.getLast().data().toString()).contains("超出长度限制");
        assertThat(events().getLast().data().toString()).contains("outcome=unverified");
    }

    @Test
    void rejectsInventedCitationNumbers() {
        retrievedMatch(0.25);
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply("{\"answer\":\"工作日 17:30 交班。\",\"citations\":[2]}")));
        var events = events();
        assertThat(events.get(events.size() - 2).event()).isEqualTo("replace");
        assertThat(events.getLast().data().toString()).contains("outcome=unverified");
    }

    @Test
    void citationOffsetsIdentifyAppendedReferencesAndKeepLiteralBracketedNumbers() {
        String literal = "将 🧰[1] 作为占位符。";
        retrievedMatch(0.25, literal);
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"" + literal + "\",\"citations\":[1]}")));

        var events = events();
        var response = new ObjectMapper().valueToTree(events.get(events.size() - 2).data());

        assertThat(response.path("text").asText()).isEqualTo(literal + "[1]");
        assertThat(response.path("citationSpans").size()).isEqualTo(1);
        var link = response.path("citationSpans").path(0);
        assertThat(link.path("number").asInt()).isEqualTo(1);
        assertThat(link.path("start").asInt()).isEqualTo(literal.length());
        assertThat(link.path("end").asInt()).isEqualTo(literal.length() + 3);
    }

    @Test
    void fallbackExcerptsAlsoDistinguishReferenceOffsetsFromTheOriginalText() {
        String literal = "使用 🧰[1] 作为占位符。";
        retrievedMatch(0.25, literal);
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.error(new IllegalStateException("Model unavailable")));

        var events = events();
        assertThat(events.getLast().data().toString()).contains("outcome=excerpt");
        var response = new ObjectMapper().valueToTree(events.get(events.size() - 2).data());

        assertThat(response.path("text").asText()).isEqualTo(literal + "[1]");
        assertThat(response.path("citationSpans").size()).isEqualTo(1);
        assertThat(response.path("citationSpans").path(0).path("start").asInt()).isEqualTo(literal.length());
    }

    @Test
    void concurrentInferenceReturnsBusyAndReleasesOnCompletion() {
        var gate = new InferenceGate();
        assertThat(gate.stream(() -> Flux.just(gate.run(() -> "nested")))
                .onErrorReturn("busy").blockFirst()).isEqualTo("busy");
        assertThat(gate.run(() -> "afterwards")).isEqualTo("afterwards");
    }

    @Test
    void prefersTheExactIncidentLevelWithinOneManual() {
        when(store.hasDocuments("github-101", List.of())).thenReturn(true);
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(List.of()), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("manual", "手册", "P1 故障", 0, 1, "十分钟内确认。", 0.25),
                new ChromaStore.Match("manual", "手册", "P10 故障", 0, 2, "当日确认。", 0.28),
                new ChromaStore.Match("manual", "手册", "复盘", 0, 3, "两个工作日内复盘。", 0.30)));
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply("{\"answer\":\"十分钟内确认。\",\"citations\":[1]}")));
        assertThat(events("P1 故障需要何时确认？", List.of(), Mode.ANSWER).get(1).data().toString())
                .contains("P1 故障").doesNotContain("P10 故障", "复盘");
        assertThat(events("P1 故障的确认和复盘时限？", List.of(), Mode.SEARCH).get(1).data().toString())
                .contains("P1 故障", "两个工作日内复盘").doesNotContain("P10 故障");
    }

    @Test
    void aSimilarIncidentLevelCannotStandInForAnAbsentIdentifier() {
        when(store.hasDocuments("github-101", List.of())).thenReturn(true);
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(List.of()), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("manual", "手册", "P1 故障", 0, 1, "10 分钟内确认。", 0.25)));
        var events = events("P10 故障多久确认？", List.of(), Mode.ANSWER);
        assertThat(events).extracting(ServerSentEvent::event).containsExactly("status", "sources", "replace", "done");
        assertThat(events.get(1).data()).isEqualTo(List.of());
        assertThat(events.get(2).data().toString()).contains("p10");
        assertThat(events.getLast().data().toString()).contains("outcome=insufficient");
        verify(store).findText("github-101", List.of(), TextSearch.anyCode(List.of("p10")), 16);
        verifyNoInteractions(chat);
    }

    @Test
    void exactEvidenceCanRescueAnIdentifierMissingFromTheDenseResults() {
        when(store.hasDocuments("github-101", List.of())).thenReturn(true);
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(List.of()), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("other", "手册", "P1 故障", 0, 1, "10 分钟内确认。", 0.25)));
        when(store.findText("github-101", List.of(), TextSearch.anyCode(List.of("p10")), 16)).thenReturn(List.of(
                new ChromaStore.Match("exact", "工单", "P10 故障", 0, 1, "P10 工单需 45 分钟内确认。", Double.NaN)));
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply("{\"answer\":\"P10 在 45 分钟内确认。\",\"citations\":[1]}")));
        var events = events("P10 故障多久确认？", List.of(), Mode.ANSWER);
        assertThat(events.get(1).data().toString()).contains("45 分钟").doesNotContain("10 分钟内确认");
        assertThat(events.getLast().data().toString()).contains("outcome=answered");
    }

    @Test
    void aVersionChangeBetweenVectorAndTextLookupDiscardsTheMixedSources() {
        String workspace = "github-101";
        when(store.hasDocuments(workspace, List.of())).thenReturn(true);
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.indexVersion(workspace)).thenReturn("before", "after");
        when(store.query(eq(workspace), eq(List.of()), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("old", "值班.md", "ERR-301", 0, 1, "ERR-301 原规程。", 0.25)));
        var exactCode = TextSearch.anyCode(List.of("err-302"));
        when(store.findText(workspace, List.of(), exactCode, 16)).thenReturn(List.of(
                new ChromaStore.Match("new", "值班.md", "ERR-302", 0, 2, "ERR-302 新规程。", Double.NaN)));

        var result = events("ERR-301 和 ERR-302 怎么处理？", List.of(), Mode.ANSWER);

        assertThat(result).extracting(ServerSentEvent::event).containsExactly("status", "failure");
        assertThat(result.getLast().data().toString()).contains("status=409");
        verify(store).findText(workspace, List.of(), exactCode, 16);
        verifyNoInteractions(chat);
    }

    @Test
    void aFrequentCodeCannotFillTheWindowAndHideTheOtherCode() {
        var documents = List.of("manual");
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        var frequent = IntStream.rangeClosed(1, 16)
                .mapToObj(part -> new ChromaStore.Match("manual", "手册", "常见告警", 0, part,
                        "ERR-301 记录变更单。", Double.NaN)).toList();
        when(store.findText("github-101", documents, TextSearch.anyCode(List.of("err-301", "err-302")), 16))
                .thenReturn(frequent);
        when(store.findText("github-101", documents, TextSearch.anyCode(List.of("err-302")), 4)).thenReturn(List.of(
                new ChromaStore.Match("manual", "手册", "稀有告警", 0, 18, "ERR-302 保留链路抓包。", Double.NaN)));
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(
                reply("{\"answer\":\"ERR-301 记录变更单。ERR-302 保留链路抓包。\",\"citations\":[1,2]}")));

        var result = events("ERR-301 与 ERR-302 分别需要什么记录？", documents, Mode.ANSWER);

        assertThat(result.get(1).data().toString()).contains("ERR-301 记录变更单", "ERR-302 保留链路抓包");
        assertThat(result.getLast().data().toString()).contains("outcome=answered", "cited=[1, 2]");
    }

    @Test
    void aGeneratedCodeMustBeSupportedEvenWhenItsDigitsArePresentInTheSource() {
        retrievedMatch(0.25, "P1 工单在 10 分钟内确认。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply("{\"answer\":\"P10 需在 10 分钟内确认。\",\"citations\":[1]}")));
        var events = events();
        assertThat(events.get(events.size() - 2).data().toString()).contains("P1 工单").doesNotContain("P10");
        assertThat(events.getLast().data().toString()).contains("outcome=excerpt");
    }

    @Test
    void preservesRecurringIntervalsByUsingTheOriginalExcerpt() {
        retrievedMatch(0.25, "告警发出后 10 分钟内确认。每 30 分钟同步一次进展。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"10分钟内确认，30分钟后同步一次进展。\",\"citations\":[1]}")));
        var events = events();
        assertThat(events.get(events.size() - 2).data().toString()).contains("每 30 分钟同步一次进展。[1]");
        assertThat(events.getLast().data().toString()).contains("outcome=excerpt");
    }

    @Test
    void aDifferentDurationIsNotMistakenForTheRecurringInterval() {
        retrievedMatch(0.25, "每 30 分钟检查一次。工单必须在 130 分钟内处理完成。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"工单必须在 130 分钟内处理完成。\",\"citations\":[1]}")));
        var result = events("工单什么时候处理完成？", List.of("doc"), Mode.ANSWER);
        assertThat(result.getLast().data().toString()).contains("outcome=answered", "cited=[1]");
    }

    @Test
    void reversingTheDirectionOfADurationReturnsTheOriginalExcerpt() {
        retrievedMatch(0.25, "告警发出后 10 分钟内确认，然后通知负责人。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"告警发出 10 分钟后确认。\",\"citations\":[1]}")));
        var result = events();
        assertThat(result.get(result.size() - 2).data().toString()).contains("10 分钟内确认");
        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "cited=[1]");
    }

    @Test
    void changingTheTimeUnitWhileKeepingTheNumberReturnsTheOriginalExcerpt() {
        retrievedMatch(0.25, "告警发出后 10 分钟内确认，然后通知负责人。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"告警发出后 10 小时内确认。\",\"citations\":[1]}")));
        var result = events();
        assertThat(result.get(result.size() - 2).data().toString()).contains("10 分钟内确认").doesNotContain("小时");
        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "cited=[1]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"三个工作日", "3 个工作日", "两小时"})
    void rejectsChangedChineseDeadlines(String deadline) {
        retrievedMatch(0.25, "事件恢复后两个工作日内完成复盘。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"恢复后" + deadline + "内完成复盘。\",\"citations\":[1]}")));

        var result = events("复盘什么时候完成？", List.of("doc"), Mode.ANSWER);

        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "cited=[1]", "fallback=quantityMismatch");
        assertThat(result.get(result.size() - 2).data().toString()).contains("两个工作日内");
    }

    @Test
    void acceptsEquivalentArabicAndChineseDeadlines() {
        retrievedMatch(0.25, "事件恢复后两个工作日内完成复盘。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"恢复后２个工作日内完成复盘。\",\"citations\":[1]}")));

        assertThat(events("复盘什么时候完成？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=answered", "cited=[1]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"最多 6 GB", "最多 6 Mb", "最多 6 MB/s", "至少 6 MB", "最多 6 MiB"})
    void changesToCapacityOrItsLimitFallBackToTheCitedPassage(String claim) {
        retrievedMatch(0.25, "单份附件最多 6 MB，需填写归档编号。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"单份附件" + claim + "。\",\"citations\":[1]}")));

        var result = events("单份附件容量限制是什么？", List.of("doc"), Mode.ANSWER);
        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "fallback=quantityMismatch");
        assertThat(result.get(result.size() - 2).data().toString()).contains("最多 6 MB");
    }

    @Test
    void equivalentDataLimitsAndSharedUnitRangesMatchTheCitedValues() {
        assertThat(NumericEvidence.conflicts("单份附件不超过 6,144 KiB。", List.of("单份附件最多 6 MiB。"))).isFalse();
        assertThat(NumericEvidence.conflicts("下载速率不超过 80 Mbps。", List.of("下载速率最多每秒 10 MB。"))).isFalse();
        var ranges = List.of("测试档位为 1 至 5 MB，另有 2 MB 日志。");
        assertThat(NumericEvidence.conflicts("档位为 1000 kB 至 5 MB。", ranges)).isFalse();
        assertThat(NumericEvidence.conflicts("档位为 2 至 5 MB。", ranges)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"回执", "OPS-681 回执"})
    void numericEvidenceCanComeFromTheCitedHeading(String subject) {
        var documents = List.of("doc");
        var heading = subject + "必须在 10 分钟内完成";
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(documents), any(float[].class), anyInt())).thenReturn(List.of(
                new ChromaStore.Match("doc", "30 分钟示例.md", heading, 0, 1, "完成回执后请登记工单。", 0.25)));
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"" + subject + "必须在十分钟内完成。\",\"citations\":[1]}")),
                Flux.just(reply("{\"answer\":\"" + subject + "必须在 30 分钟内完成。\",\"citations\":[1]}")));

        var question = subject + "的完成时限是什么？";
        assertThat(events(question, documents, Mode.ANSWER).getLast().data().toString())
                .contains("outcome=answered", "cited=[1]");
        var unsupported = events(question, documents, Mode.ANSWER);
        assertThat(unsupported.getLast().data().toString()).contains("outcome=excerpt", "fallback=quantityMismatch");
        assertThat(unsupported.get(unsupported.size() - 2).data().toString()).contains(heading, "请登记工单");
    }

    @Test
    void anAddedRecurringIntervalFallsBackToTheOneTimeDeadline() {
        retrievedMatch(0.25, "告警发出后 10 分钟内确认一次。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"每 10 分钟确认一次。\",\"citations\":[1]}")));

        assertThat(events().getLast().data().toString()).contains("outcome=excerpt", "cited=[1]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"允许至少重试三次。", "只允许重试超过 3 次。", "最多重试三项。"})
    void rejectsChangedRetryConditions(String answer) {
        retrievedMatch(0.25, "连接失败时最多重试三次。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"" + answer + "\",\"citations\":[1]}")));

        assertThat(events("失败时允许重试几次？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=excerpt", "cited=[1]");
    }

    @Test
    void acceptsAnEquivalentRetryLimit() {
        retrievedMatch(0.25, "连接失败时最多重试二十三次。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"重试次数不超过 23 次。\",\"citations\":[1]}")));

        assertThat(events("失败时允许重试几次？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=answered", "cited=[1]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2 至 5 次", "5 至 1 次", "1 至 2 次"})
    void checksThatQuantityRangeEndpointsAppearTogetherInTheEvidence(String range) {
        retrievedMatch(0.25, "每批允许重试 1 至 5 次。失败后安排 2 次人工复核。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"每批允许重试 " + range + "。\",\"citations\":[1]}")));

        var result = events("每批的重试次数范围是什么？", List.of("doc"), Mode.ANSWER);

        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "fallback=quantityMismatch");
        assertThat(result.get(result.size() - 2).data().toString()).contains("允许重试 1 至 5 次");
    }

    @ParameterizedTest
    @ValueSource(strings = {"一至五次", "1次～5次", "1—5 次"})
    void acceptsEquivalentQuantityRanges(String range) {
        retrievedMatch(0.25, "每批允许重试 1 至 5 次。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"每批允许重试 " + range + "。\",\"citations\":[1]}")));

        assertThat(events("每批的重试次数范围是什么？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=answered", "cited=[1]");
    }

    @Test
    void quantityRangesRetainUnitsAcrossChineseAndArabicNotation() {
        var excerpts = List.of("测试持续二秒钟到五秒钟，观察错误率百分之一至 5%。另一项记录为 2%。");
        assertThat(NumericEvidence.conflicts("测试持续２至５秒，观察错误率 1%～5%。", excerpts)).isFalse();
        assertThat(NumericEvidence.conflicts("观察错误率 2% 至 5%。", excerpts)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"超过百分之二点四", "不超过百分之二点五", "超过百分之二点五"})
    void verifiesChineseDecimalPercentagesAndTheirComparison(String condition) {
        retrievedMatch(0.25, "错误率连续 5 分钟超过 2.5% 时回滚。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"错误率连续五分钟" + condition + "时回滚。\",\"citations\":[1]}")));

        String expected = condition.equals("超过百分之二点五") ? "answered" : "excerpt";
        assertThat(events("何时回滚？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=" + expected, "cited=[1]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"连续 5 分钟低于 2%", "连续 5 分钟达到 2%", "连续 5 分钟不超过 2%", "超过 2%",
            "连续 5 分钟为 2%", "连续五分钟是百分之二"})
    void changingTheComparisonOnAPercentageReturnsTheOriginalExcerpt(String comparison) {
        retrievedMatch(0.25, "核心接口错误率连续 5 分钟超过 2% 时触发回滚。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"核心接口错误率" + comparison + "时触发回滚。\",\"citations\":[1]}")));
        var result = events(new Answers.Request("何时触发回滚？", List.of("doc"), Mode.ANSWER, null, List.of(), false));
        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "cited=[1]");
        assertThat(result.get(result.size() - 2).data().toString()).contains("连续 5 分钟超过 2%");
    }

    @ParameterizedTest
    @ValueSource(strings = {"连续 5 分钟高于 ２％", ">2% 且持续 5 分钟"})
    void anEquivalentPercentageComparisonCanStayInTheVerifiedAnswer(String comparison) {
        retrievedMatch(0.25, "核心接口错误率连续 5 分钟超过 2% 时触发回滚。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"错误率" + comparison + "时触发回滚。\",\"citations\":[1]}")));
        var result = events("何时触发回滚？", List.of("doc"), Mode.ANSWER);
        assertThat(result.getLast().data().toString()).contains("outcome=answered", "cited=[1]");
    }

    @Test
    void namingAThresholdDoesNotAssertAnEqualityCondition() {
        retrievedMatch(0.25, "核心接口错误率连续 5 分钟超过 2% 时触发回滚。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"错误率的回滚阈值为 2%。\",\"citations\":[1]}")));
        assertThat(events("错误率的回滚阈值是多少？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=answered", "cited=[1]");
    }

    @Test
    void anInventedTimeFallsBackToTheOriginalExcerpt() {
        retrievedMatch(0.25, "工作日 17:30 进行交接。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"工作日 19:30 进行交接。\",\"citations\":[1]}")));
        var events = events();
        assertThat(events.get(events.size() - 2).data().toString()).contains("17:30").doesNotContain("19:30");
        assertThat(events.getLast().data().toString()).contains("outcome=excerpt");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "每周二、周四 16:00–14:00 可常规发布。",
            "每周二、周四从 16:00 开始，到 14:00 结束。",
            "每周二、周五 14:00–16:00 可常规发布。",
            "每周二、周三 14:00–16:00 可常规发布。"
    })
    void checksTheOrderAndWeekdaysOfAnExplicitReleaseWindow(String answer) {
        retrievedMatch(0.25, "常规发布窗口为每周二、周四 14:00–16:00。周五冻结常规发布。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"" + answer + "\",\"citations\":[1]}")));

        var result = events("何时可常规发布？", List.of("doc"), Mode.ANSWER);

        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "fallback=quantityMismatch");
        assertThat(result.get(result.size() - 2).data().toString()).contains("每周二、周四 14:00–16:00");
    }

    @Test
    void checksWeekdaysAgainstTheCorrespondingWindowInTheSameSentence() {
        retrievedMatch(0.25, "周二 14:00–16:00 可发布，周四 18:00–20:00 可发布。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"周四 14:00 到 16:00 可以发布。\",\"citations\":[1]}")));

        assertThat(events("周四几点可以发布？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=excerpt", "fallback=quantityMismatch");
    }

    @Test
    void acceptsEquivalentClockNotationAndWeekdayLists() {
        retrievedMatch(0.25, "常规发布窗口为星期二、星期四 09:00–12:00。周五冻结常规发布。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"每周二和四的 ９：００至１２：００可以发布。\",\"citations\":[1]}")));

        assertThat(events("哪天几点可以发布？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=answered", "cited=[1]");
    }

    @Test
    void rejectsChangingAClockDeadlineFromBeforeToAfter() {
        retrievedMatch(0.25, "接班人于 18:00 前确认告警可达。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"接班人应于 18:00 之后确认告警可达。\",\"citations\":[1]}")));

        assertThat(events("几点前要确认告警？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=excerpt", "fallback=quantityMismatch");
    }

    @ParameterizedTest
    @ValueSource(strings = {"每天 17:30 交接。", "周末 17:30 交接。", "工作日 16:00 交接。"})
    void rejectsChangingTheCalendarQualifierOfAHandoffTime(String answer) {
        retrievedMatch(0.25, "工作日 17:30 交接，周末 16:00 交接。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"" + answer + "\",\"citations\":[1]}")));

        var result = events("值班交接是几点？", List.of("doc"), Mode.ANSWER);

        assertThat(result.getLast().data().toString()).contains("outcome=excerpt", "fallback=quantityMismatch");
        assertThat(result.get(result.size() - 2).data().toString()).contains("工作日 17:30");
    }

    @Test
    void acceptsTheSameCalendarAndClockInEquivalentWording() {
        retrievedMatch(0.25, "工作日 09:30 交接，周末 16:00 交接。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"每个工作日北京时间９：３０交接。\",\"citations\":[1]}")));
        assertThat(events("工作日值班交接是几点？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=answered");
    }

    @Test
    void aNextDayWindowWithIncreasingClockTimesDoesNotBecomeASameDayWindow() {
        retrievedMatch(0.25, "维护从 09:00 到次日 12:00。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"维护时间为 09:00 至 12:00。\",\"citations\":[1]}")));

        assertThat(events("维护窗口是什么？", List.of("doc"), Mode.ANSWER).getLast().data().toString())
                .contains("outcome=excerpt", "fallback=quantityMismatch");
    }

    @Test
    void anIdentifierSupportedByAHeadingIsNotAnUnsubstantiatedQuantity() {
        var scope = List.of("manual");
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(scope), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("manual", "手册.md", "OPS-281 复核", 0, 1, "在 12 分钟内完成复核。", 0.25)));
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"OPS-281 在 12 分钟内完成复核。\",\"citations\":[1]}")));

        var result = events("OPS-281 多久要完成复核？", scope, Mode.ANSWER);

        assertThat(result.getLast().data().toString()).contains("outcome=answered");
    }

    @ParameterizedTest
    @ValueSource(strings = {"P1 在 20 分钟内确认；P2 在 10 分钟内确认。", "两个确认时限分别是 20 分钟和 10 分钟。"})
    void swappedOrUnassignedDeadlinesFallBackEvenIfBothNumbersAreCited(String answer) {
        var scope = List.of("manual");
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(scope), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("manual", "值班手册.md", "P1 响应", 0, 1, "P1 在 10 分钟内确认。", 0.25),
                new ChromaStore.Match("manual", "值班手册.md", "P2 响应", 0, 2, "P2 在 20 分钟内确认。", 0.25)));
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"" + answer + "\",\"citations\":[1,2]}")));

        var result = events("P1 和 P2 各多久确认？", scope, Mode.ANSWER);

        assertThat(result.getLast().data().toString()).contains("outcome=excerpt");
        assertThat(result.get(result.size() - 2).data().toString())
                .contains("P1 在 10 分钟内确认。", "P2 在 20 分钟内确认。");
    }

    @ParameterizedTest
    @ValueSource(strings = {"P1 在 10 分钟内确认，P2 在 20 分钟内确认。", "P1 在 10 分钟内确认。P2 在 20 分钟内确认。"})
    void correctlyAttributedDeadlinesInOnePassagePassVerification(String answer) {
        var scope = List.of("manual");
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(scope), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("manual", "值班手册.md", "故障时限", 0, 1,
                        "严重事件记为 P1，10 分钟内确认；一般事件记为 P2，20 分钟内确认。", 0.25)));
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"" + answer + "\",\"citations\":[1]}")));

        var result = events("P1 和 P2 各多久确认？", scope, Mode.ANSWER);

        assertThat(result.getLast().data().toString()).contains("outcome=answered");
    }

    @Test
    void aSyncIntervalAndADifferentCodesDeadlineCanHaveTheSameDuration() {
        var scope = List.of("manual");
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(scope), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("manual", "值班手册.md", "P1 响应", 0, 1,
                        "P1 在 10 分钟内确认。每 30 分钟同步。", 0.25),
                new ChromaStore.Match("manual", "值班手册.md", "P2 响应", 0, 2, "P2 在 30 分钟内确认。", 0.25)));
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply(
                "{\"answer\":\"P1 在 10 分钟内确认。P2 在 30 分钟内确认。\",\"citations\":[1,2]}")));

        var result = events("P1 和 P2 各多久确认？", scope, Mode.ANSWER);

        assertThat(result.getLast().data().toString()).contains("outcome=answered");
    }

    @Test
    void verifiedOnlyModeKeepsSourcesAndDropsIncorrectProvisionalText() {
        retrievedMatch(0.25, "工作日 17:30 进行交接。");
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(
                reply("{\"answer\":\"工作日 19:30"),
                reply(" 进行交接。\",\"citations\":[1]}")), Flux.never()));
        var events = events(new Answers.Request("几点交班？", List.of("doc"), Mode.ANSWER, null, List.of(), false));
        assertThat(events).extracting(ServerSentEvent::event)
                .containsExactly("status", "sources", "status", "replace", "done");
        assertThat(events.get(3).data().toString()).contains("17:30");
        assertThat(events).allSatisfy(event -> assertThat(event.data().toString()).doesNotContain("19:30"));
        assertThat(events.getLast().data().toString()).contains("outcome=excerpt");
    }

    @Test
    void followupUsesPriorQuestionsForRetrievalAndPassesThemSeparatelyFromSources() throws Exception {
        var documents = List.of("doc");
        String latest = "它多久同步一次进展？";
        String earlier = "P1 故障需要在多久内确认？";
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(documents), any(float[].class), eq(8))).thenReturn(List.of(
                new ChromaStore.Match("doc", "手册", "P2 故障", 0, 2, "P2 每 60 分钟同步。", 0.15),
                new ChromaStore.Match("doc", "手册", "P1 故障响应", 0, 1, "P1 每 30 分钟同步一次进展。", 0.17)));
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(
                reply("{\"answer\":\"P1 每 30 分钟同步一次进展。\",\"citations\":[1]}")));

        var events = events(new Answers.Request(latest, documents, Mode.ANSWER, null, List.of(earlier), false));
        assertThat(events.get(1).data().toString()).contains("P1").doesNotContain("P2");
        assertThat(events.getLast().data().toString()).contains("outcome=answered");
        verify(embeddings).embed(contains(latest + "\n" + earlier));
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chat).stream(prompt.capture());
        var options = (OllamaChatOptions) prompt.getValue().getOptions();
        assertThat(options.getModel()).isEqualTo("test-chat-model");
        assertThat(options.getNumPredict()).isEqualTo(240);
        assertThat(options.getSeed()).isEqualTo(42);
        assertThat(options.getNumThread()).isEqualTo(2);
        assertThat(options.getKeepAlive()).isEqualTo("1m");
        var body = new ObjectMapper().readTree(prompt.getValue().getInstructions().getLast().getText());
        assertThat(body.path("question").asText()).isEqualTo(latest);
        assertThat(body.path("previousQuestions").path(0).asText()).isEqualTo(earlier);
        assertThat(body.path("sources").size()).isEqualTo(1);
    }

    @Test
    void queryVectorsAreReusedOnlyWithinTheSameWorkspace() {
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f}, new float[]{2f});
        var queryEmbeddings = new QueryEmbeddings(embeddings, inference);
        var timeout = Duration.ofSeconds(4);
        assertThat(queryEmbeddings.embedIfNeeded("github-101", "几点交班？", () -> true).block(timeout)).containsExactly(1f);
        assertThat(queryEmbeddings.embedIfNeeded("github-101", "几点交班？", () -> false).block(timeout)).containsExactly(1f);
        assertThat(queryEmbeddings.embedIfNeeded("github-202", "几点交班？", () -> false).block(timeout)).isNull();
        assertThat(queryEmbeddings.embedIfNeeded("github-202", "几点交班？", () -> true).block(timeout)).containsExactly(2f);
        verify(embeddings, times(2)).embed(anyString());
    }

    private void retrievedMatch(double distance) {
        retrievedMatch(distance, "工作日 17:30 进行交接。");
    }

    private void retrievedMatch(double distance, String text) {
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq(List.of("doc")), any(float[].class), eq(4))).thenReturn(List.of(
                new ChromaStore.Match("doc", "title", "交班", 0, 1, text, distance)));
    }

    private List<ServerSentEvent<Object>> events() {
        return events("几点交班？", List.of("doc"), Mode.ANSWER);
    }

    private List<ServerSentEvent<Object>> events(String question, List<String> scope, Mode mode) {
        return events(question, scope, mode, null);
    }

    private List<ServerSentEvent<Object>> events(String question, List<String> scope, Mode mode, String cursor) {
        return events(new Answers.Request(question, scope, mode, cursor, List.of(), true));
    }

    private List<ServerSentEvent<Object>> events(Answers.Request request) {
        return answers.stream("github-101", request).collectList().block(Duration.ofSeconds(5));
    }

    private ChatResponse reply(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
