package io.knowledgebot;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ChromaStoreTest {
    private static final String OLD = "11111111-1111-1111-1111-111111111111";
    private static final String RESTORED = "22222222-2222-2222-2222-222222222222";

    @Test
    void readerRefreshesARestoredCollectionAndKeepsWorkspaceFiltering() throws IOException {
        var creates = new AtomicInteger();
        var filter = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (path.endsWith("/collections")) {
                String id = creates.incrementAndGet() == 1 ? OLD : RESTORED;
                json(exchange, 200, "{\"id\":\"" + id + "\"}");
            } else if (path.endsWith("/" + OLD + "/get")) {
                json(exchange, 404, "{\"message\":\"collection not found\"}");
            } else if (path.endsWith("/" + RESTORED + "/get")) {
                filter.set(body);
                json(exchange, 200, """
                        {
                          "documents": ["第二段", "其他账号文本", "第一段"],
                          "metadatas": [
                            {"workspace":"github-101","document_id":"doc","title":"手册.md","part":2,"parts":2},
                            {"workspace":"github-202","document_id":"doc","title":"私有.md","part":1,"parts":1},
                            {"workspace":"github-101","document_id":"doc","title":"手册.md","part":1,"parts":2}
                          ]
                        }
                        """);
            } else {
                json(exchange, 500, "{}");
            }
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var settings = new KnowledgeSettings(endpoint, false, 0.51, endpoint,
                    new KnowledgeSettings.OAuth(false, null, null, null));
            var store = new ChromaStore(settings, "test-embeddings");
            var content = store.content("github-101", "doc").orElseThrow();
            assertThat(content.document().title()).isEqualTo("手册.md");
            assertThat(content.passages()).extracting(DocumentParser.Passage::text).containsExactly("第一段", "第二段");
            var where = new ObjectMapper().readTree(filter.get()).path("where").path("$and");
            assertThat(where.path(0).path("workspace").asText()).isEqualTo("github-101");
            assertThat(where.path(1).path("document_id").asText()).isEqualTo("doc");
            assertThat(creates).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    private void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var response = exchange.getResponseBody()) {
            response.write(bytes);
        }
    }
}
