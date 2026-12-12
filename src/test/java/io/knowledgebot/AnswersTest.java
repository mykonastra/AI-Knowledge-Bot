package io.knowledgebot;

import java.net.URI;
import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AnswersTest {
    private final ChromaStore store = mock(ChromaStore.class);
    private final EmbeddingModel embeddings = mock(EmbeddingModel.class);
    private final ChatModel chat = mock(ChatModel.class);
    private final Answers answers = new Answers(store, embeddings, chat, new InferenceGate(), new ObjectMapper(),
            new KnowledgeSettings(URI.create("http://localhost:8000"), true, 0.51,
                    URI.create("http://localhost:8080"), new KnowledgeSettings.OAuth(false, null, null, null)));

    @Test
    void missingEvidenceSkipsTheChatModel() {
        retrievedMatch(0.88);
        assertThat(events()).extracting(ServerSentEvent::event).containsExactly("status", "sources", "replace", "done");
        verifyNoInteractions(chat);
    }

    @Test
    void streamsTokensAndReturnsCitedSources() {
        retrievedMatch(0.25);
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply("工作日 17:30"), reply(" 交班。[1]")));
        var events = events();
        assertThat(events).extracting(ServerSentEvent::event).containsExactly("status", "sources", "status", "token", "token", "done");
        assertThat(events.getLast().data().toString()).contains("outcome=answered", "cited=[1]");
    }

    @Test
    void rejectsInventedCitationNumbers() {
        retrievedMatch(0.25);
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(reply("工作日 17:30 交班。[2]")));
        var events = events();
        assertThat(events.get(events.size() - 2).event()).isEqualTo("replace");
        assertThat(events.getLast().data().toString()).contains("outcome=unverified");
    }

    @Test
    void concurrentInferenceReturnsBusyAndReleasesOnCompletion() {
        var gate = new InferenceGate();
        assertThat(gate.stream(() -> Flux.just(gate.run(() -> "nested")))
                .onErrorReturn("busy").blockFirst()).isEqualTo("busy");
        assertThat(gate.run(() -> "afterwards")).isEqualTo("afterwards");
    }

    private void retrievedMatch(double distance) {
        when(store.documents("github-101", "doc", 1)).thenReturn(List.of(new ChromaStore.IndexedDocument("doc", "title", 1, 25, "")));
        when(embeddings.embed(anyString())).thenReturn(new float[]{1f});
        when(store.query(eq("github-101"), eq("doc"), any(float[].class), eq(4))).thenReturn(List.of(
                new ChromaStore.Match("doc", "title", "交班", 0, 1, "工作日 17:30 进行交接。", distance)));
    }

    private List<ServerSentEvent<Object>> events() {
        return answers.stream("github-101", "几点交班？", "doc").collectList().block(Duration.ofSeconds(5));
    }

    private ChatResponse reply(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
