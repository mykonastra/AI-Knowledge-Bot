package io.knowledgebot;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

@Component
final class ChromaStore {
    private static final String COLLECTIONS = "/api/v2/tenants/default_tenant/databases/default_database/collections";
    private final RestClient http;
    private final String collectionName;
    private final UUID processId = UUID.randomUUID();
    private final ConcurrentHashMap<String, AtomicLong> workspaceUpdates = new ConcurrentHashMap<>();
    private volatile String collectionId;

    ChromaStore(KnowledgeSettings settings, @Value("${spring.ai.ollama.embedding.model}") String model) {
        var requestFactory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3)).build());
        requestFactory.setReadTimeout(Duration.ofSeconds(12));
        http = RestClient.builder().requestFactory(requestFactory).baseUrl(settings.chromaUrl().toString()).build();
        collectionName = "kb-v1-" + sha256(model.getBytes(StandardCharsets.UTF_8)).substring(0, 12);
    }

    record IndexedDocument(String id, String title, int chunks, long bytes, String indexedAt) {}
    record LocatedDocument(String workspace, IndexedDocument document) {}
    record DocumentContent(IndexedDocument document, List<DocumentParser.Passage> passages) {}
    record PassagePosition(int part, int page, String section) {}
    record PassageKey(String documentId, int part) {}
    record LabeledPassage(PassageKey key, String title, String section) {}
    record Match(String documentId, String title, String section, int page, int part, String text, double distance) {}
    record TextPage(List<Match> matches, boolean hasMore) {}

    List<IndexedDocument> documents(String workspace, String docId, int limit) {
        Map<String, Object> filter = Map.of("$and", List.of(scope(workspace, docId), Map.of("part", 1)));
        JsonNode rows = postToCollection("/get", Map.of("where", filter, "limit", limit, "include", List.of("metadatas")));
        List<IndexedDocument> documents = new ArrayList<>();
        for (JsonNode metadata : rows.path("metadatas")) {
            if (belongsTo(metadata, workspace, docId)) {
                documents.add(indexedDocument(metadata));
            }
        }
        return documents;
    }

    Map<String, LocatedDocument> findDocuments(String workspace, String archive, List<String> documentIds) {
        var ids = documentIds.stream().map(id -> passageId(id, 1)).toList();
        var scope = Map.of("workspace", Map.of("$in", List.of(workspace, archive)));
        JsonNode rows = postToCollection("/get", Map.of("ids", ids, "where", scope, "include", List.of("metadatas")));
        Map<String, LocatedDocument> found = new HashMap<>();
        for (JsonNode row : rows.path("metadatas")) {
            String location = row.path("workspace").asText();
            String docId = row.path("document_id").asText();
            if ((workspace.equals(location) || archive.equals(location))
                    && row.path("part").asInt() == 1 && documentIds.contains(docId)) {
                found.put(docId, new LocatedDocument(location, indexedDocument(row)));
            }
        }
        return found;
    }

    int documentCount(String workspace, String archive, int limit) {
        return postToCollection("/get", Map.of("where", inventoryScope(workspace, archive),
                "limit", limit, "include", List.of())).path("ids").size();
    }

    List<LocatedDocument> inventory(String workspace, String archive, int limit) {
        JsonNode rows = postToCollection("/get", Map.of("where", inventoryScope(workspace, archive),
                "limit", limit, "include", List.of("metadatas")));
        var documents = new ArrayList<LocatedDocument>();
        for (JsonNode row : rows.path("metadatas")) {
            String location = row.path("workspace").asText();
            if ((workspace.equals(location) || archive.equals(location)) && row.path("part").asInt() == 1) {
                documents.add(new LocatedDocument(location, indexedDocument(row)));
            }
        }
        return documents;
    }

    boolean hasDocuments(String workspace, List<String> documentIds) {
        JsonNode rows = postToCollection("/get", Map.of("where", searchScope(workspace, documentIds),
                "limit", 1, "include", List.of("metadatas")));
        JsonNode first = rows.path("metadatas").path(0);
        return matchesSelection(first, workspace, documentIds);
    }

    void requireDocuments(String workspace, List<String> documentIds) {
        if (documentIds.isEmpty()) {
            return;
        }
        var ids = documentIds.stream().map(id -> passageId(id, 1)).toList();
        JsonNode rows = postToCollection("/get", Map.of("ids", ids, "where", searchScope(workspace, documentIds),
                "include", List.of("metadatas")));
        var active = new HashSet<String>();
        for (JsonNode row : rows.path("metadatas")) {
            if (row.path("part").asInt() == 1 && matchesSelection(row, workspace, documentIds)) {
                active.add(row.path("document_id").asText());
            }
        }
        if (!active.containsAll(documentIds)) {
            throw new ApiProblem(HttpStatus.CONFLICT, "部分所选文档已不在检索范围，请重新确认。", "documentScopeChanged");
        }
    }

    Optional<DocumentContent> content(String workspace, String docId) {
        return readContent(workspace, docId, Map.of("limit", DocumentParser.MAX_CHUNKS), 1, DocumentParser.MAX_CHUNKS);
    }

    List<PassagePosition> positions(String workspace, String docId) {
        JsonNode rows = postToCollection("/get", Map.of("where", scope(workspace, docId),
                "limit", DocumentParser.MAX_CHUNKS, "include", List.of("metadatas")));
        List<PassagePosition> positions = new ArrayList<>();
        for (JsonNode row : rows.path("metadatas")) {
            int part = row.path("part").asInt();
            if (part >= 1 && part <= DocumentParser.MAX_CHUNKS && belongsTo(row, workspace, docId)) {
                positions.add(new PassagePosition(part, row.path("page").asInt(), row.path("section").asText("")));
            }
        }
        positions.sort(Comparator.comparingInt(PassagePosition::part));
        return positions;
    }

    Optional<DocumentContent> contentPage(String workspace, String docId, int first, int last) {
        var ids = IntStream.rangeClosed(first, last).mapToObj(part -> passageId(docId, part)).toList();
        return readContent(workspace, docId, Map.of("ids", ids), first, last);
    }

    private Optional<DocumentContent> readContent(String workspace, String docId, Map<String, Object> options,
                                                  int first, int last) {
        var body = new HashMap<>(options);
        body.put("where", scope(workspace, docId));
        body.put("include", List.of("documents", "metadatas"));
        JsonNode rows = postToCollection("/get", body);
        JsonNode metadata = rows.path("metadatas");
        JsonNode texts = rows.path("documents");
        IndexedDocument document = null;
        List<DocumentParser.Passage> passages = new ArrayList<>();
        for (int index = 0; index < metadata.size(); index++) {
            JsonNode row = metadata.path(index);
            int part = row.path("part").asInt();
            if (part >= first && part <= last && belongsTo(row, workspace, docId)) {
                if (document == null) {
                    document = indexedDocument(row);
                }
                passages.add(new DocumentParser.Passage(texts.path(index).asText(),
                        row.path("section").asText(), row.path("page").asInt(), part));
            }
        }
        if (document == null) {
            return Optional.empty();
        }
        passages.sort(Comparator.comparingInt(DocumentParser.Passage::part));
        return Optional.of(new DocumentContent(document, List.copyOf(passages)));
    }

    void upsert(String workspace, IndexedDocument document, List<DocumentParser.Passage> passages, List<float[]> embeddings) {
        List<String> ids = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        List<Map<String, Object>> metadata = new ArrayList<>();
        for (var passage : passages) {
            ids.add(passageId(document.id(), passage.part()));
            texts.add(passage.text());
            metadata.add(Map.of("workspace", workspace, "document_id", document.id(), "title", document.title(),
                    "part", passage.part(), "parts", document.chunks(), "bytes", document.bytes(),
                    "section", passage.section(), "page", passage.page(), "indexed_at", document.indexedAt()));
        }
        update(workspace, "/upsert", Map.of("ids", ids, "documents", texts, "metadatas", metadata, "embeddings", embeddings));
    }

    List<Match> query(String workspace, List<String> documentIds, float[] embedding, int topK) {
        JsonNode response = postToCollection("/query", Map.of("where", searchScope(workspace, documentIds),
                "n_results", topK, "query_embeddings", List.of(embedding), "include", List.of("metadatas", "documents", "distances")));
        JsonNode metadata = response.path("metadatas").path(0);
        JsonNode texts = response.path("documents").path(0);
        JsonNode distances = response.path("distances").path(0);
        List<Match> matches = new ArrayList<>();
        for (int index = 0; index < metadata.size(); index++) {
            JsonNode row = metadata.path(index);
            double distance = distances.path(index).asDouble(Double.POSITIVE_INFINITY);
            String text = texts.path(index).asText("");
            if (matchesSelection(row, workspace, documentIds) && Double.isFinite(distance) && !text.isBlank()) {
                matches.add(match(row, text, distance));
            }
        }
        return matches;
    }

    List<Match> findText(String workspace, List<String> documentIds, String exactPattern, int limit) {
        return readText(workspace, documentIds, exactPattern, 0, limit, false).matches();
    }

    List<LabeledPassage> labels(String workspace, String documentId) {
        int limit = (documentId == null ? DocumentLibrary.DOCUMENT_LIMIT : 1) * DocumentParser.MAX_CHUNKS;
        JsonNode rows = postToCollection("/get", Map.of("where", scope(workspace, documentId),
                "include", List.of("metadatas"), "limit", limit));
        List<LabeledPassage> labels = new ArrayList<>();
        for (JsonNode row : rows.path("metadatas")) {
            int part = row.path("part").asInt();
            String id = row.path("document_id").asText();
            if (part >= 1 && part <= DocumentParser.MAX_CHUNKS && !id.isEmpty() && belongsTo(row, workspace, documentId)) {
                labels.add(new LabeledPassage(new PassageKey(id, part),
                        row.path("title").asText(""), row.path("section").asText("")));
            }
        }
        labels.sort(Comparator.comparing((LabeledPassage label) -> label.key().documentId())
                .thenComparingInt(label -> label.key().part()));
        return labels;
    }

    List<Match> passages(String workspace, List<String> documentIds, List<PassageKey> keys) {
        var ids = keys.stream().map(key -> passageId(key.documentId(), key.part())).toList();
        JsonNode rows = postToCollection("/get", Map.of("ids", ids, "where", searchScope(workspace, documentIds),
                "include", List.of("metadatas", "documents")));
        Map<PassageKey, Match> byKey = new HashMap<>();
        for (var match : textMatches(rows, workspace, documentIds, ids.size())) {
            byKey.put(new PassageKey(match.documentId(), match.part()), match);
        }
        return keys.stream().filter(byKey::containsKey).map(byKey::get).toList();
    }

    TextPage findTextPage(String workspace, List<String> documentIds, String exactPattern, int offset, int limit) {
        return readText(workspace, documentIds, exactPattern, offset, limit, true);
    }

    private TextPage readText(String workspace, List<String> documentIds, String exactPattern,
                              int offset, int limit, boolean lookAhead) {
        JsonNode rows = postToCollection("/get", Map.of("where", searchScope(workspace, documentIds),
                "where_document", Map.of("$regex", exactPattern), "offset", offset,
                "limit", lookAhead ? limit + 1 : limit, "include", List.of("metadatas", "documents")));
        return new TextPage(textMatches(rows, workspace, documentIds, limit),
                lookAhead && rows.path("metadatas").size() > limit);
    }

    private List<Match> textMatches(JsonNode rows, String workspace, List<String> documentIds, int limit) {
        JsonNode metadata = rows.path("metadatas");
        JsonNode texts = rows.path("documents");
        List<Match> matches = new ArrayList<>();
        for (int index = 0; index < Math.min(limit, metadata.size()); index++) {
            JsonNode row = metadata.path(index);
            String text = texts.path(index).asText("");
            if (matchesSelection(row, workspace, documentIds) && !text.isBlank()) {
                matches.add(match(row, text, Double.NaN));
            }
        }
        return List.copyOf(matches);
    }

    void delete(String workspace, String docId) {
        update(workspace, "/delete", Map.of("where", scope(workspace, docId)));
    }

    void moveDocument(String workspace, String destination, IndexedDocument document) {
        List<String> ids = new ArrayList<>();
        List<Map<String, String>> metadata = new ArrayList<>();
        appendWorkspaceChange(document, destination, ids, metadata);
        update(workspace, "/update", Map.of("ids", ids, "metadatas", metadata));
    }

    void swapVersions(String workspace, String archive, IndexedDocument current, IndexedDocument replacement) {
        List<String> ids = new ArrayList<>();
        List<Map<String, String>> metadata = new ArrayList<>();
        appendWorkspaceChange(current, archive, ids, metadata);
        appendWorkspaceChange(replacement, workspace, ids, metadata);
        update(workspace, "/update", Map.of("ids", ids, "metadatas", metadata));
    }

    private void appendWorkspaceChange(IndexedDocument document, String destination,
                                       List<String> ids, List<Map<String, String>> metadata) {
        if (document.chunks() < 1 || document.chunks() > DocumentParser.MAX_CHUNKS) {
            throw new ApiProblem(HttpStatus.CONFLICT, "文档索引的片段数量无效，请重新收录文档。");
        }
        var change = Map.of("workspace", destination);
        for (int part = 1; part <= document.chunks(); part++) {
            ids.add(passageId(document.id(), part));
            metadata.add(change);
        }
    }

    String indexVersion(String workspace) {
        var updates = workspaceUpdates.get(workspace);
        long sequence = updates == null ? 0 : updates.get();
        if ((sequence & 1) != 0) {
            throw new ApiProblem(HttpStatus.CONFLICT, "文档正在更新，请稍后重新查找。");
        }
        String collection = collectionId;
        return processId + "/" + (collection == null ? initializeCollection() : collection) + "/" + sequence;
    }

    private void update(String workspace, String path, Object body) {
        // DocumentLibrary serializes mutations. Odd revisions mark a write that is still in progress.
        var updates = workspaceUpdates.computeIfAbsent(workspace, key -> new AtomicLong());
        updates.incrementAndGet();
        try {
            postToCollection(path, body);
        } finally {
            updates.incrementAndGet();
        }
    }

    private String passageId(String docId, int part) {
        return docId + "-" + part;
    }

    boolean healthy() {
        JsonNode result = http.get().uri("/api/v2/heartbeat").retrieve().body(JsonNode.class);
        return result != null && result.path("nanosecond heartbeat").isNumber();
    }

    private Map<String, Object> scope(String workspace, String docId) {
        if (docId == null) {
            return Map.of("workspace", workspace);
        }
        return Map.of("$and", List.of(Map.of("workspace", workspace), Map.of("document_id", docId)));
    }

    private Map<String, Object> inventoryScope(String workspace, String archive) {
        var workspaces = Map.of("workspace", Map.of("$in", List.of(workspace, archive)));
        return Map.of("$and", List.of(workspaces, Map.of("part", 1)));
    }

    private Map<String, Object> searchScope(String workspace, List<String> documentIds) {
        if (documentIds.size() <= 1) {
            return scope(workspace, documentIds.isEmpty() ? null : documentIds.getFirst());
        }
        return Map.of("$and", List.of(Map.of("workspace", workspace), Map.of("document_id", Map.of("$in", documentIds))));
    }

    private boolean matchesSelection(JsonNode metadata, String workspace, List<String> documentIds) {
        String documentId = metadata.path("document_id").asText();
        return workspace.equals(metadata.path("workspace").asText()) && !documentId.isEmpty()
                && (documentIds.isEmpty() || documentIds.contains(documentId));
    }

    private boolean belongsTo(JsonNode metadata, String workspace, String docId) {
        return workspace.equals(metadata.path("workspace").asText())
                && (docId == null || docId.equals(metadata.path("document_id").asText()));
    }

    private IndexedDocument indexedDocument(JsonNode metadata) {
        return new IndexedDocument(metadata.path("document_id").asText(), metadata.path("title").asText(),
                metadata.path("parts").asInt(), metadata.path("bytes").asLong(), metadata.path("indexed_at").asText());
    }

    private Match match(JsonNode row, String text, double distance) {
        return new Match(row.path("document_id").asText(), row.path("title").asText(),
                row.path("section").asText(), row.path("page").asInt(), row.path("part").asInt(), text, distance);
    }

    private JsonNode postToCollection(String path, Object body) {
        String id = collectionId;
        if (id == null) {
            id = initializeCollection();
        }
        try {
            return post(COLLECTIONS + "/" + id + path, body);
        } catch (HttpClientErrorException.NotFound exception) {
            // A restored volume can have a different collection UUID for the same collection name.
            return post(COLLECTIONS + "/" + refreshCollection(id) + path, body);
        }
    }

    private synchronized String refreshCollection(String staleId) {
        if (staleId.equals(collectionId)) {
            collectionId = null;
        }
        return initializeCollection();
    }

    private synchronized String initializeCollection() {
        if (collectionId == null) {
            JsonNode response = post(COLLECTIONS, Map.of("name", collectionName, "get_or_create", true,
                    "configuration", Map.of("hnsw", Map.of("space", "cosine"))));
            collectionId = UUID.fromString(response.path("id").asText()).toString();
        }
        return collectionId;
    }

    private JsonNode post(String uri, Object body) {
        JsonNode response = http.post().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(JsonNode.class);
        if (response == null) {
            throw new IllegalStateException("Empty Chroma response");
        }
        return response;
    }

    static boolean validVector(float[] vector) {
        if (vector == null || vector.length == 0) {
            return false;
        }
        for (float coordinate : vector) {
            if (!Float.isFinite(coordinate)) {
                return false;
            }
        }
        return true;
    }

    static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
}
