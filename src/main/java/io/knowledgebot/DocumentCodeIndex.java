package io.knowledgebot;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

@Component
final class DocumentCodeIndex {
    private static final int MAX_WORKSPACES = 8;
    private final LinkedHashMap<String, Snapshot> snapshots = new LinkedHashMap<>(16, 0.75f, true);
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
        String version = store.indexVersion(workspace);
        synchronized (snapshots) {
            var cached = snapshots.get(workspace);
            if (cached != null && cached.version().equals(version)) {
                return cached;
            }
        }
        var snapshot = new Snapshot(version, index(store.labels(workspace)));
        // Answers verifies the revision around the entire read, including the selected passage bodies.
        if (version.equals(store.indexVersion(workspace))) {
            synchronized (snapshots) {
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

    private record Snapshot(String version, Map<String, List<ChromaStore.PassageKey>> labels) {}
}
