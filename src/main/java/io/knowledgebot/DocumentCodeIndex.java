package io.knowledgebot;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class DocumentCodeIndex {
    private static final int MAX_WORKSPACES = 8;
    private static final int MAX_CONCURRENT_LOADS = 8;
    private final LinkedHashMap<String, Snapshot> snapshots = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Revision, CompletableFuture<Snapshot>> loading = new HashMap<>();
    private final ChromaStore store;

    DocumentCodeIndex(ChromaStore store) {
        this.store = store;
    }

    List<ChromaStore.Match> find(String workspace, List<String> documentIds, Set<String> codes, int limit) {
        var labels = snapshot(workspace).labels();
        var selection = Set.copyOf(documentIds);
        var eligible = codes.stream().map(code -> labels.getOrDefault(code, List.of()).stream()
                .filter(key -> selection.isEmpty() || selection.contains(key.documentId())).limit(limit).toList()).toList();
        var firstPerCode = eligible.stream().filter(matches -> !matches.isEmpty()).map(List::getFirst);
        var remaining = eligible.stream().flatMap(List::stream);
        var keys = Stream.concat(firstPerCode, remaining).distinct().limit(limit).toList();
        return keys.isEmpty() ? List.of() : store.passages(workspace, documentIds, keys);
    }

    private Snapshot snapshot(String workspace) {
        var revision = new Revision(workspace, store.indexVersion(workspace));
        CompletableFuture<Snapshot> task;
        synchronized (snapshots) {
            var cached = snapshots.get(workspace);
            if (cached != null && cached.version().equals(revision.version())) {
                return cached;
            }
            var active = loading.get(revision);
            task = active != null && !active.isDone() ? active : startLoad(revision);
        }
        try {
            return task.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Document label lookup was interrupted");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException problem) {
                throw problem;
            }
            if (failure.getCause() instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Could not load document labels", failure.getCause());
        }
    }

    private CompletableFuture<Snapshot> startLoad(Revision revision) {
        if (!loading.containsKey(revision) && loading.size() >= MAX_CONCURRENT_LOADS) {
            throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, "正在读取多份文档目录，请稍后重试。");
        }
        // The storage read can serve other subscribers after the first request is cancelled.
        var task = CompletableFuture.supplyAsync(() -> loadSnapshot(revision), Thread::startVirtualThread);
        loading.put(revision, task);
        task.whenComplete((snapshot, failure) -> {
            synchronized (snapshots) {
                loading.remove(revision, task);
            }
        });
        return task;
    }

    private Snapshot loadSnapshot(Revision revision) {
        String workspace = revision.workspace();
        var snapshot = new Snapshot(revision.version(), index(store.labels(workspace)));
        // Answers verifies the revision around the entire read, including the selected passage bodies.
        synchronized (snapshots) {
            if (revision.version().equals(store.indexVersion(workspace))) {
                snapshots.put(workspace, snapshot);
                if (snapshots.size() > MAX_WORKSPACES) {
                    snapshots.pollFirstEntry();
                }
            }
        }
        return snapshot;
    }

    private Map<String, List<ChromaStore.PassageKey>> index(List<ChromaStore.LabeledPassage> passages) {
        Map<String, LinkedHashSet<ChromaStore.PassageKey>> byCode = new HashMap<>();
        ChromaStore.LabeledPassage previous = null;
        for (var passage : passages) {
            // One entry per contiguous section is enough. Prefer a heading over a title-only hit.
            if (previous == null || !previous.key().documentId().equals(passage.key().documentId())
                    || !previous.section().equals(passage.section())) {
                addCodes(byCode, TextSearch.explicitCodes(passage.section()), passage.key());
            }
            previous = passage;
        }
        for (var passage : passages) {
            if (passage.key().part() == 1) {
                addCodes(byCode, TextSearch.titleCodes(passage.title()), passage.key());
            }
        }
        return byCode.entrySet().stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> List.copyOf(entry.getValue())));
    }

    private void addCodes(Map<String, LinkedHashSet<ChromaStore.PassageKey>> index, Set<String> codes, ChromaStore.PassageKey key) {
        for (String code : codes) {
            index.computeIfAbsent(code, ignored -> new LinkedHashSet<>()).add(key);
        }
    }

    private record Revision(String workspace, String version) {}
    private record Snapshot(String version, Map<String, List<ChromaStore.PassageKey>> labels) {}
}
