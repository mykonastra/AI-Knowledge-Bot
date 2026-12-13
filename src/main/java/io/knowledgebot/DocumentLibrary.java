package io.knowledgebot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Semaphore;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
final class DocumentLibrary implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DocumentLibrary.class);
    private static final List<String> DEMO_FILES = List.of("版本发布规范.md", "生产故障分级.md", "回滚与恢复手册.md", "值班交接清单.md");
    private static final Duration DEMO_RETRY_DELAY = Duration.ofSeconds(5);
    static final int DOCUMENT_LIMIT = 30;
    private static final int EMBEDDING_BATCH_SIZE = 16;
    private static final int READER_PAGE_SIZE = 12;
    private static final int MAX_FIND_RESULTS_CACHED = 32;
    private static final Comparator<ChromaStore.IndexedDocument> DOCUMENT_ORDER =
            Comparator.comparing(ChromaStore.IndexedDocument::title).thenComparing(ChromaStore.IndexedDocument::id);
    private final DocumentParser parser;
    private final ChromaStore store;
    private final EmbeddingModel embeddings;
    private final InferenceGate inference;
    private final KnowledgeSettings settings;
    // Only uploads can add documents. Archive, restore and replace preserve the combined quota.
    private final Semaphore uploads = new Semaphore(1);
    private final Semaphore writes = new Semaphore(1);
    private final LinkedHashMap<FindKey, FindResult> findCache = new LinkedHashMap<>(16, 0.75f, true);
    private volatile Thread demoIndexer;
    private volatile boolean demoIndexed;

    record PassageHit(int part, int page, String section,
                      @JsonInclude(JsonInclude.Include.NON_NULL) TextSearch.Range sectionMatch,
                      @JsonInclude(JsonInclude.Include.NON_NULL) TextSearch.Range textMatch) {}
    record Inventory(List<ChromaStore.IndexedDocument> active, List<ChromaStore.IndexedDocument> archived, int limit) {}
    private record FindKey(String location, String documentId, String phraseHash) {}
    private record FindResult(ChromaStore.IndexedDocument document, List<PassageHit> hits) {}

    DocumentLibrary(DocumentParser parser, ChromaStore store, EmbeddingModel embeddings, InferenceGate inference,
                    KnowledgeSettings settings) {
        this.parser = parser;
        this.store = store;
        this.embeddings = embeddings;
        this.inference = inference;
        this.settings = settings;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!settings.demoEnabled()) {
            return;
        }
        var worker = Thread.ofVirtual().name("demo-index").unstarted(this::indexDemo);
        demoIndexer = worker;
        worker.start();
    }

    @PreDestroy
    void stopDemoIndexer() {
        Thread worker = demoIndexer;
        demoIndexer = null;
        if (worker != null) {
            worker.interrupt();
        }
    }

    boolean demoReady() {
        return !settings.demoEnabled() || demoIndexed;
    }

    private void indexDemo() {
        Thread worker = Thread.currentThread();
        boolean retrying = false;
        while (demoIndexer == worker) {
            try {
                for (String filename : DEMO_FILES) {
                    if (demoIndexer != worker) {
                        return;
                    }
                    try (var stream = new ClassPathResource("demo/" + filename).getInputStream()) {
                        add("demo", filename, stream.readAllBytes());
                    }
                }
                demoIndexed = true;
                log.info("Bundled demo library is ready");
                return;
            } catch (IOException exception) {
                log.error("Could not read the bundled demo library", exception);
                return;
            } catch (RuntimeException exception) {
                if (!retrying && demoIndexer == worker) {
                    log.warn("Demo indexing will retry ({})", exception.getClass().getSimpleName());
                    retrying = true;
                }
            }
            try {
                Thread.sleep(DEMO_RETRY_DELAY);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    List<ChromaStore.IndexedDocument> list(String workspace) {
        return store.documents(workspace, null, DOCUMENT_LIMIT).stream().sorted(DOCUMENT_ORDER).toList();
    }

    List<ChromaStore.IndexedDocument> archived(String workspace) {
        return list(archiveWorkspace(workspace));
    }

    Inventory inventory(String workspace) {
        var active = new ArrayList<ChromaStore.IndexedDocument>();
        var archived = new ArrayList<ChromaStore.IndexedDocument>();
        for (var item : store.inventory(workspace, archiveWorkspace(workspace), DOCUMENT_LIMIT)) {
            (workspace.equals(item.workspace()) ? active : archived).add(item.document());
        }
        active.sort(DOCUMENT_ORDER);
        archived.sort(DOCUMENT_ORDER);
        return new Inventory(List.copyOf(active), List.copyOf(archived), DOCUMENT_LIMIT);
    }

    ChromaStore.DocumentContent content(String workspace, String docId) {
        return store.content(workspace, docId)
                .orElseThrow(DocumentLibrary::notFound);
    }

    ChromaStore.DocumentContent contentPage(String workspace, String docId, int part) {
        int first = (part - 1) / READER_PAGE_SIZE * READER_PAGE_SIZE + 1;
        return store.contentPage(workspace, docId, first, Math.min(first + READER_PAGE_SIZE - 1, DocumentParser.MAX_CHUNKS))
                .filter(content -> content.passages().stream().anyMatch(passage -> passage.part() == part))
                .orElseThrow(() -> new ApiProblem(HttpStatus.NOT_FOUND, "当前文档中找不到此片段。"));
    }

    ChromaStore.DocumentContent archivedContent(String workspace, String docId, Integer part) {
        String archive = archiveWorkspace(workspace);
        return part == null ? content(archive, docId) : contentPage(archive, docId, part);
    }

    List<ChromaStore.PassagePosition> outline(String workspace, String docId, boolean archived) {
        String location = archived ? archiveWorkspace(workspace) : workspace;
        var positions = inference.lookup(() -> store.positions(location, docId));
        if (positions.isEmpty()) {
            throw notFound();
        }
        List<ChromaStore.PassagePosition> sections = new ArrayList<>();
        for (var position : positions) {
            if (sections.isEmpty() || sections.getLast().page() != position.page()
                    || !sections.getLast().section().equals(position.section())) {
                sections.add(position);
            }
        }
        return sections;
    }

    List<PassageHit> findInDocument(String workspace, String docId, boolean archived, String phrase) {
        String location = archived ? archiveWorkspace(workspace) : workspace;
        var key = new FindKey(location, docId, ChromaStore.sha256(phrase.getBytes(StandardCharsets.UTF_8)));
        return inference.lookup(() -> findPassages(key, phrase));
    }

    private List<PassageHit> findPassages(FindKey key, String phrase) {
        FindResult cached;
        synchronized (findCache) {
            cached = findCache.get(key);
        }
        if (cached != null) {
            // Chroma still decides access. An import's document ID identifies immutable passage text.
            if (store.documents(key.location(), key.documentId(), 1).contains(cached.document())) {
                return cached.hits();
            }
            synchronized (findCache) {
                findCache.remove(key, cached);
            }
        }

        var document = content(key.location(), key.documentId());
        var criterion = TextSearch.exact(phrase);
        List<PassageHit> hits = new ArrayList<>();
        String previousSection = "";
        for (var passage : document.passages()) {
            var sectionMatch = previousSection.equals(passage.section()) ? null : criterion.firstIn(passage.section());
            var textMatch = criterion.firstIn(passage.text());
            if (sectionMatch != null || textMatch != null) {
                hits.add(new PassageHit(passage.part(), passage.page(), passage.section(), sectionMatch, textMatch));
            }
            previousSection = passage.section();
        }
        var result = new FindResult(document.document(), List.copyOf(hits));
        synchronized (findCache) {
            findCache.put(key, result);
            if (findCache.size() > MAX_FIND_RESULTS_CACHED) {
                findCache.pollFirstEntry();
            }
        }
        return result.hits();
    }

    ChromaStore.IndexedDocument add(String workspace, String originalName, byte[] bytes) {
        return add(workspace, originalName, bytes, false, false);
    }

    ChromaStore.IndexedDocument addArchived(String workspace, String originalName, byte[] bytes) {
        return add(workspace, originalName, bytes, true, false);
    }

    ChromaStore.IndexedDocument reextractArchived(String workspace, String originalName, byte[] bytes) {
        return add(workspace, originalName, bytes, true, true);
    }

    private ChromaStore.IndexedDocument add(String workspace, String originalName, byte[] bytes,
                                            boolean archived, boolean reextract) {
        String title = parser.title(originalName);
        var revisions = parser.extractionRevisions(title);
        if (reextract && revisions.isEmpty()) {
            throw new ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "重新提取支持 Word DOCX 和 Markdown 文件。");
        }
        String identity = workspace + "\n" + title + "\n" + ChromaStore.sha256(bytes);
        var ids = new ArrayList<String>(revisions.size() + 1);
        for (String revision : revisions) {
            ids.add(ChromaStore.sha256((identity + "\n" + revision).getBytes(StandardCharsets.UTF_8)));
            if (reextract) break;
        }
        // Ordinary retries find older imports. Re-extraction creates or reuses the current revision.
        if (!reextract) ids.add(ChromaStore.sha256(identity.getBytes(StandardCharsets.UTF_8)));
        String docId = ids.getFirst();
        String archive = archiveWorkspace(workspace);
        String target = archived ? archive : workspace;
        boolean uploadSlot = uploads.tryAcquire();
        try {
            var locations = store.findDocuments(workspace, archive, ids);
            for (String id : ids) {
                var existing = locations.get(id);
                if (existing != null && target.equals(existing.workspace())) {
                    return existing.document();
                }
            }
            if (!uploadSlot) {
                throw indexBusy();
            }
            if (!locations.isEmpty()) {
                if (reextract) {
                    throw new ApiProblem(HttpStatus.CONFLICT, "这份文件已按当前规则收录到检索范围。");
                }
                throw new ApiProblem(HttpStatus.CONFLICT, archived
                        ? "这份文档已在检索范围内，可从文档列表归档。"
                        : "这份文档已归档，可从归档列表恢复。");
            }
            if (store.documentCount(workspace, archive, DOCUMENT_LIMIT) >= DOCUMENT_LIMIT) {
                throw new ApiProblem(HttpStatus.CONFLICT, "此空间最多收录 30 份文档，含已归档文档。请先删除不再使用的文档。");
            }
            return index(target, title, bytes, docId);
        } finally {
            if (uploadSlot) {
                uploads.release();
            }
        }
    }

    private ChromaStore.IndexedDocument index(String target, String title, byte[] bytes, String docId) {
        var passages = parser.parse(title, bytes);
        var vectors = inference.run(() -> embed(title, passages));
        var document = new ChromaStore.IndexedDocument(docId, title, passages.size(), bytes.length, Instant.now().toString());
        // Compute every embedding before the single upsert, so indexing failures leave no partial document.
        try {
            // Wait for an in-flight storage mutation without holding the model slot.
            writes.acquire();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw indexBusy();
        }
        try {
            store.upsert(target, document, passages, vectors);
            return document;
        } finally {
            writes.release();
        }
    }

    private List<float[]> embed(String title, List<DocumentParser.Passage> passages) {
        List<String> inputs = passages.stream()
                .map(passage -> title + "\n" + passage.section() + "\n" + passage.text()).toList();
        List<String> unique = inputs.stream().distinct().toList();
        var vectors = new HashMap<String, float[]>(unique.size());
        int dimensions = 0;
        for (int start = 0; start < unique.size(); start += EMBEDDING_BATCH_SIZE) {
            List<String> texts = unique.subList(start, Math.min(start + EMBEDDING_BATCH_SIZE, unique.size()));
            var batch = embeddings.embed(texts);
            if (batch == null || batch.size() != texts.size()) {
                throw new IllegalStateException("Embedding model returned an incomplete batch");
            }
            for (int index = 0; index < texts.size(); index++) {
                float[] vector = batch.get(index);
                if (!ChromaStore.validVector(vector) || (dimensions != 0 && vector.length != dimensions)) {
                    throw new IllegalStateException("Embedding model returned an invalid document vector");
                }
                dimensions = vector.length;
                vectors.put(texts.get(index), vector);
            }
        }
        return inputs.stream().map(vectors::get).toList();
    }

    void setArchived(String workspace, String docId, boolean archived) {
        if (!writes.tryAcquire()) {
            throw indexBusy();
        }
        try {
            String archive = archiveWorkspace(workspace);
            String source = archived ? workspace : archive;
            String destination = archived ? archive : workspace;
            var documents = store.documents(source, docId, 1);
            if (!documents.isEmpty()) {
                store.moveDocument(workspace, destination, documents.getFirst());
            } else if (store.documents(destination, docId, 1).isEmpty()) {
                throw notFound();
            }
        } finally {
            writes.release();
        }
    }

    void replaceVersion(String workspace, String currentId, String replacementId) {
        if (currentId.equals(replacementId)) {
            throw new ApiProblem(HttpStatus.BAD_REQUEST, "请选择不同的文档版本。");
        }
        if (!writes.tryAcquire()) {
            throw indexBusy();
        }
        try {
            String archive = archiveWorkspace(workspace);
            var documents = store.findDocuments(workspace, archive, List.of(currentId, replacementId));
            var current = documents.get(currentId);
            var replacement = documents.get(replacementId);
            if (current == null || replacement == null) {
                throw notFound();
            }
            if (!current.document().title().equals(replacement.document().title())) {
                throw new ApiProblem(HttpStatus.CONFLICT, "只能使用同名的归档文档替换在用版本。");
            }
            // A retry after the response was lost already has the requested documents in place.
            if (archive.equals(current.workspace()) && workspace.equals(replacement.workspace())) {
                return;
            }
            if (!workspace.equals(current.workspace()) || !archive.equals(replacement.workspace())) {
                throw new ApiProblem(HttpStatus.CONFLICT, "文档版本状态已变化，请刷新列表后重试。");
            }
            store.swapVersions(workspace, archive, current.document(), replacement.document());
        } finally {
            writes.release();
        }
    }

    void remove(String workspace, String docId) {
        if (!writes.tryAcquire()) {
            throw indexBusy();
        }
        try {
            String location = workspace;
            if (store.documents(location, docId, 1).isEmpty()) {
                location = archiveWorkspace(workspace);
                if (store.documents(location, docId, 1).isEmpty()) {
                    throw notFound();
                }
            }
            store.delete(location, docId);
            String archive = archiveWorkspace(workspace);
            synchronized (findCache) {
                findCache.keySet().removeIf(key -> key.documentId().equals(docId)
                        && (key.location().equals(workspace) || key.location().equals(archive)));
            }
        } finally {
            writes.release();
        }
    }

    private static String archiveWorkspace(String workspace) {
        return "archive/" + workspace;
    }

    private static ApiProblem notFound() {
        return new ApiProblem(HttpStatus.NOT_FOUND, "当前空间中找不到此文档。");
    }

    private static ApiProblem indexBusy() {
        return new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, "文档索引正在更新，请稍后重试。");
    }
}
