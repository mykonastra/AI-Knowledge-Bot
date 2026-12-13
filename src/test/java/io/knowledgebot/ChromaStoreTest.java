package io.knowledgebot;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChromaStoreTest {
    private static final String OLD = "11111111-1111-1111-1111-111111111111";
    private static final String RESTORED = "22222222-2222-2222-2222-222222222222";

    @Test
    void selectedDocumentsAreFilteredAtTheStoreAndCheckedBeforeReturningSources() throws IOException {
        var filters = new CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (path.endsWith("/collections")) {
                json(exchange, 200, "{\"id\":\"" + OLD + "\"}");
            } else if (path.endsWith("/get")) {
                filters.add(body);
                json(exchange, 200, "{\"metadatas\":[{\"workspace\":\"github-202\",\"document_id\":\"doc-b\"}]}");
            } else if (path.endsWith("/query")) {
                filters.add(body);
                json(exchange, 200, """
                        {
                          "documents":[["第一份", "他人文档", "未选文档", "第二份"]],
                          "metadatas":[[
                            {"workspace":"github-101","document_id":"doc-a","part":1},
                            {"workspace":"github-202","document_id":"doc-b","part":1},
                            {"workspace":"github-101","document_id":"doc-c","part":1},
                            {"workspace":"github-101","document_id":"doc-b","part":2}
                          ]],
                          "distances":[[0.1,0.1,0.1,0.2]]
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
            var selection = List.of("doc-a", "doc-b");
            assertThat(store.hasDocuments("github-101", selection)).isFalse();
            assertThat(store.query("github-101", selection, new float[]{1f}, 4)).extracting(ChromaStore.Match::text)
                    .containsExactly("第一份", "第二份");
            var json = new ObjectMapper();
            var where = json.readTree("""
                    {"$and":[{"workspace":"github-101"},{"document_id":{"$in":["doc-a","doc-b"]}}]}
                    """);
            assertThat(filters).hasSize(2);
            assertThat(json.readTree(filters.getFirst()).path("where")).isEqualTo(where);
            assertThat(json.readTree(filters.getLast()).path("where")).isEqualTo(where);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void scopeValidationRequiresPartOneForEveryRequestedDocumentInTheCurrentWorkspace() throws IOException {
        var submitted = new AtomicReference<String>();
        var result = new AtomicReference<>("""
                {"metadatas":[{"workspace":"github-101","document_id":"doc-a","part":1},
                              {"workspace":"archive/github-101","document_id":"doc-b","part":1},
                              {"workspace":"github-101","document_id":"doc-b","part":2},
                              {"workspace":"github-202","document_id":"doc-b","part":1}]}
                """);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/collections")) {
                json(exchange, 200, "{\"id\":\"" + OLD + "\"}");
            } else {
                submitted.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                json(exchange, 200, result.get());
            }
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var settings = new KnowledgeSettings(endpoint, false, 0.51, endpoint,
                    new KnowledgeSettings.OAuth(false, null, null, null));
            var store = new ChromaStore(settings, "test-embeddings");
            assertThatThrownBy(() -> store.requireDocuments("github-101", List.of("doc-a", "doc-b")))
                    .isInstanceOfSatisfying(ApiProblem.class, error -> {
                        assertThat(error.status().value()).isEqualTo(409);
                        assertThat(error.code()).isEqualTo("documentScopeChanged");
                    });
            var mapper = new ObjectMapper();
            var query = mapper.readTree(submitted.get());
            assertThat(query.path("ids")).isEqualTo(mapper.readTree("[\"doc-a-1\",\"doc-b-1\"]"));
            assertThat(query.path("where").path("$and").path(0).path("workspace").asText()).isEqualTo("github-101");
            assertThat(query.path("include")).isEqualTo(mapper.readTree("[\"metadatas\"]"));
            result.set("""
                    {"metadatas":[{"workspace":"github-101","document_id":"doc-a","part":1},
                                  {"workspace":"github-101","document_id":"doc-b","part":1}]}
                    """);
            store.requireDocuments("github-101", List.of("doc-a", "doc-b"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void inventoryUsesOneMetadataReadForBothLocationsAndRejectsForeignRows() throws IOException {
        var reads = new CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/collections")) {
                json(exchange, 200, "{\"id\":\"" + OLD + "\"}");
                return;
            }
            reads.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            json(exchange, 200, """
                    {"metadatas":[{"workspace":"github-101","document_id":"active","part":1},
                                  {"workspace":"archive/github-101","document_id":"old","part":1},
                                  {"workspace":"github-101","document_id":"active","part":2},
                                  {"workspace":"archive/github-202","document_id":"foreign","part":1}]}
                    """);
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var settings = new KnowledgeSettings(endpoint, false, 0.51, endpoint,
                    new KnowledgeSettings.OAuth(false, null, null, null));
            var store = new ChromaStore(settings, "test-embeddings");

            assertThat(store.inventory("github-101", "archive/github-101", 30))
                    .extracting(item -> item.document().id()).containsExactly("active", "old");
            assertThat(reads).hasSize(1);
            var mapper = new ObjectMapper();
            var body = mapper.readTree(reads.getFirst());
            assertThat(body.path("where")).isEqualTo(mapper.readTree("""
                    {"$and":[{"workspace":{"$in":["github-101","archive/github-101"]}},{"part":1}]}
                    """));
            assertThat(body.path("limit").asInt()).isEqualTo(30);
            assertThat(body.path("include")).isEqualTo(mapper.readTree("[\"metadatas\"]"));
        } finally {
            server.stop(0);
        }
    }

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

    @Test
    void readerPageAndOutlineLimitTheirPayloadsAndFilterOutUnownedRows() throws IOException {
        var request = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (path.endsWith("/collections")) {
                json(exchange, 200, "{\"id\":\"" + OLD + "\"}");
            } else if (path.endsWith("/get")) {
                request.set(body);
                json(exchange, 200, """
                        {"documents":["第十四段","其他账号","不在本页","第十三段"],"metadatas":[
                          {"workspace":"github-101","document_id":"doc","part":14,"parts":24,"section":"维护"},
                          {"workspace":"github-202","document_id":"doc","part":13,"parts":24},
                          {"workspace":"github-101","document_id":"doc","part":25,"parts":25,"section":"附录"},
                          {"workspace":"github-101","document_id":"doc","part":13,"parts":24,"section":"维护"}
                        ]}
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
            var content = store.contentPage("github-101", "doc", 13, 14).orElseThrow();
            assertThat(content.passages()).extracting(DocumentParser.Passage::text).containsExactly("第十三段", "第十四段");
            var json = new ObjectMapper();
            var body = json.readTree(request.get());
            assertThat(body.path("ids")).isEqualTo(json.readTree("[\"doc-13\",\"doc-14\"]"));
            assertThat(body.path("where").path("$and").path(0).path("workspace").asText()).isEqualTo("github-101");
            assertThat(store.positions("github-101", "doc")).containsExactly(
                    new ChromaStore.PassagePosition(13, 0, "维护"),
                    new ChromaStore.PassagePosition(14, 0, "维护"),
                    new ChromaStore.PassagePosition(25, 0, "附录"));
            var outline = json.readTree(request.get());
            assertThat(outline.path("include")).isEqualTo(json.readTree("[\"metadatas\"]"));
            assertThat(outline.path("where")).isEqualTo(body.path("where"));
            assertThat(store.labels("github-101", "doc")).extracting(label -> label.key().part()).containsExactly(13, 14, 25);
            var labels = json.readTree(request.get());
            assertThat(labels.path("limit").asInt()).isEqualTo(DocumentParser.MAX_CHUNKS);
            assertThat(labels.path("where")).isEqualTo(body.path("where"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void versionLookupAndSwapScopeBothDocumentsAndUpdateOnlyMetadataInOneRequest() throws IOException {
        var reads = new CopyOnWriteArrayList<String>();
        var updates = new CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (path.endsWith("/collections")) {
                json(exchange, 200, "{\"id\":\"" + OLD + "\"}");
            } else if (path.endsWith("/get")) {
                reads.add(body);
                json(exchange, 200, """
                        {"metadatas":[
                          {"workspace":"github-101","document_id":"old","part":1,"parts":2},
                          {"workspace":"archive/github-101","document_id":"new","part":1,"parts":1},
                          {"workspace":"archive/github-202","document_id":"new","part":1,"parts":81},
                          {"workspace":"github-101","document_id":"unrelated","part":1,"parts":2}
                        ]}
                        """);
            } else if (path.endsWith("/update")) {
                updates.add(body);
                json(exchange, 200, "{}");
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
            var versions = store.findDocuments("github-101", "archive/github-101", List.of("old", "new"));
            assertThat(versions).containsOnlyKeys("old", "new");
            assertThat(versions.get("new").workspace()).isEqualTo("archive/github-101");
            assertThat(versions.get("new").document().chunks()).isEqualTo(1);
            var previous = store.indexVersion("github-101");
            var otherWorkspace = store.indexVersion("github-202");
            store.swapVersions("github-101", "archive/github-101", versions.get("old").document(), versions.get("new").document());
            assertThat(store.indexVersion("github-101")).isNotEqualTo(previous);
            assertThat(store.indexVersion("github-202")).isEqualTo(otherWorkspace);
            assertThat(reads).hasSize(1);
            assertThat(updates).hasSize(1);
            var json = new ObjectMapper();
            assertThat(json.readTree(reads.getFirst())).isEqualTo(json.readTree("""
                    {"ids":["old-1","new-1"],"where":{"workspace":{"$in":["github-101","archive/github-101"]}},"include":["metadatas"]}
                    """));
            assertThat(json.readTree(updates.getFirst())).isEqualTo(json.readTree("""
                    {"ids":["old-1","old-2","new-1"],
                     "metadatas":[{"workspace":"archive/github-101"},{"workspace":"archive/github-101"},{"workspace":"github-101"}]}
                    """));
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
