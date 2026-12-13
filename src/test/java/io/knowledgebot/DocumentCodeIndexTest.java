package io.knowledgebot;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocumentCodeIndexTest {
    @Test
    void selectedLookupsReuseTheInFlightWorkspaceReadAndKeepTheirOwnScope() throws Exception {
        var store = mock(ChromaStore.class);
        var index = new DocumentCodeIndex(store);
        String workspace = "github-101";
        var started = new CountDownLatch(1);
        var versionsRead = new CountDownLatch(8);
        var ready = new CountDownLatch(1);
        var first = new ChromaStore.PassageKey("first", 1);
        var second = new ChromaStore.PassageKey("second", 1);
        when(store.indexVersion(workspace)).thenAnswer(invocation -> {
            versionsRead.countDown();
            return "one";
        });
        when(store.labels(workspace, null)).thenAnswer(invocation -> {
            started.countDown();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            return List.of(new ChromaStore.LabeledPassage(first, "first.md", "OPS-286"),
                    new ChromaStore.LabeledPassage(second, "second.md", "OPS-286"));
        });
        var firstMatch = new ChromaStore.Match("first", "first.md", "OPS-286", 0, 1, "第一份。", Double.NaN);
        var secondMatch = new ChromaStore.Match("second", "second.md", "OPS-286", 0, 1, "第二份。", Double.NaN);
        when(store.passages(workspace, List.of("first", "second"), List.of(first))).thenReturn(List.of(firstMatch));
        when(store.passages(workspace, List.of("second"), List.of(second))).thenReturn(List.of(secondMatch));
        when(store.indexVersion("github-202")).thenReturn("one");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var left = pool.submit(() -> index.find(workspace, List.of("first", "second"), Set.of("ops-286"), 1));
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                var others = IntStream.range(0, 7).mapToObj(ignored ->
                        pool.submit(() -> index.find(workspace, List.of("second"), Set.of("ops-286"), 4))).toList();
                assertThat(versionsRead.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.submit(() -> index.find("github-202", List.of(), Set.of("ops-286"), 4))
                        .get(2, TimeUnit.SECONDS)).isEmpty();
                ready.countDown();
                assertThat(left.get(2, TimeUnit.SECONDS)).containsExactly(firstMatch);
                for (var lookup : others) {
                    assertThat(lookup.get(2, TimeUnit.SECONDS)).containsExactly(secondMatch);
                }
            } finally {
                ready.countDown();
            }
        }
        verify(store).labels(workspace, null);
        verify(store, never()).labels(workspace, "second");
    }

    @Test
    void cancelingTheFirstLookupDoesNotInterruptTheSharedRead() throws Exception {
        var store = mock(ChromaStore.class);
        var index = new DocumentCodeIndex(store);
        String workspace = "github-101";
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(store.indexVersion(workspace)).thenReturn("one");
        when(store.labels(workspace, null)).thenAnswer(invocation -> {
            reading.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return List.of();
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = pool.submit(() -> index.find(workspace, List.of(), Set.of("ops-286"), 4));
                assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(first.cancel(true)).isTrue();
                var next = pool.submit(() -> index.find(workspace, List.of(), Set.of("ops-286"), 4));
                release.countDown();
                assertThat(next.get(2, TimeUnit.SECONDS)).isEmpty();
            } finally {
                release.countDown();
            }
        }
        verify(store).labels(workspace, null);
    }

    @Test
    void aFailedMetadataLoadCanBeRetriedOnTheSameRevision() {
        var store = mock(ChromaStore.class);
        var index = new DocumentCodeIndex(store);
        String workspace = "github-101";
        when(store.indexVersion(workspace)).thenReturn("one");
        when(store.labels(workspace, null)).thenThrow(new IllegalStateException("Index temporarily unavailable"))
                .thenReturn(List.of());

        assertThatThrownBy(() -> index.find(workspace, List.of(), Set.of("ops-286"), 4))
                .isInstanceOf(IllegalStateException.class).hasMessage("Index temporarily unavailable");
        assertThat(index.find(workspace, List.of(), Set.of("ops-286"), 4)).isEmpty();
        verify(store, times(2)).labels(workspace, null);
    }

    @Test
    void titleAndHeadingLookupSharesOneRevisionAndRefreshesAfterAnIndexChange() {
        var store = mock(ChromaStore.class);
        var index = new DocumentCodeIndex(store);
        String workspace = "github-101";
        var title = new ChromaStore.PassageKey("first", 1);
        var heading = new ChromaStore.PassageKey("second", 1);
        var headingContinuation = new ChromaStore.PassageKey("second", 2);
        when(store.indexVersion(workspace)).thenReturn("one");
        when(store.labels(workspace, null)).thenReturn(List.of(
                new ChromaStore.LabeledPassage(title, "OPS-286.TXT", ""),
                new ChromaStore.LabeledPassage(heading, "other.md", "OPS-286 核对"),
                new ChromaStore.LabeledPassage(headingContinuation, "other.md", "OPS-286 核对")));
        var first = new ChromaStore.Match("first", "OPS-286.TXT", "", 0, 1, "正文。", Double.NaN);
        var second = new ChromaStore.Match("second", "other.md", "OPS-286 核对", 0, 1, "记录。", Double.NaN);
        when(store.passages(workspace, List.of(), List.of(heading, title))).thenReturn(List.of(second, first));
        when(store.passages(workspace, List.of("first"), List.of(title))).thenReturn(List.of(first));

        assertThat(index.find(workspace, List.of(), Set.of("ops-286"), 4)).containsExactly(second, first);
        assertThat(index.find(workspace, List.of("first"), Set.of("ops-286"), 4)).containsExactly(first);
        assertThat(index.find(workspace, List.of("absent"), Set.of("ops-286"), 4)).isEmpty();
        verify(store).labels(workspace, null);

        when(store.indexVersion(workspace)).thenReturn("two");
        when(store.labels(workspace, null)).thenReturn(List.of());
        assertThat(index.find(workspace, List.of(), Set.of("ops-286"), 4)).isEmpty();
        verify(store, times(2)).labels(workspace, null);

        when(store.indexVersion("github-202")).thenReturn("two");
        assertThat(index.find("github-202", List.of("first"), Set.of("ops-286"), 4)).isEmpty();
        verify(store, never()).passages(eq("github-202"), anyList(), anyList());
    }

    @Test
    void concurrentColdSingleDocumentLookupsShareTheSmallSnapshotUntilTheRevisionChanges() throws Exception {
        var store = mock(ChromaStore.class);
        var index = new DocumentCodeIndex(store);
        String workspace = "github-101";
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var key = new ChromaStore.PassageKey("manual", 2);
        var match = new ChromaStore.Match("manual", "规程.md", "ＯＰＳ－２８６", 0, 2, "正文。", Double.NaN);
        var selected = List.of("manual");
        var codes = Set.of("ops-286");
        when(store.indexVersion(workspace)).thenReturn("one");
        when(store.labels(workspace, "manual")).thenAnswer(invocation -> {
            reading.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return List.of(new ChromaStore.LabeledPassage(key, match.title(), match.section()));
        });
        when(store.passages(workspace, selected, List.of(key))).thenReturn(List.of(match));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = pool.submit(() -> index.find(workspace, selected, codes, 4));
                assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
                var next = pool.submit(() -> index.find(workspace, selected, codes, 4));
                release.countDown();
                assertThat(first.get(5, TimeUnit.SECONDS)).containsExactly(match);
                assertThat(next.get(5, TimeUnit.SECONDS)).containsExactly(match);
            } finally {
                release.countDown();
            }
        }
        assertThat(index.find(workspace, selected, codes, 4)).containsExactly(match);
        verify(store).labels(workspace, "manual");
        verify(store, never()).labels(workspace, null);

        when(store.indexVersion(workspace)).thenReturn("two");
        when(store.labels(workspace, "manual")).thenReturn(List.of());
        assertThat(index.find(workspace, selected, codes, 4)).isEmpty();
        verify(store, times(2)).labels(workspace, "manual");
    }
}
