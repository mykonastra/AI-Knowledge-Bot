package io.knowledgebot;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocumentCodeIndexTest {
    @Test
    void titleAndHeadingLookupSharesOneRevisionAndRefreshesAfterAnIndexChange() {
        var store = mock(ChromaStore.class);
        var index = new DocumentCodeIndex(store);
        String workspace = "github-101";
        var title = new ChromaStore.PassageKey("first", 1);
        var heading = new ChromaStore.PassageKey("second", 1);
        var headingContinuation = new ChromaStore.PassageKey("second", 2);
        when(store.indexVersion(workspace)).thenReturn("one");
        when(store.labels(workspace)).thenReturn(List.of(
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
        verify(store).labels(workspace);

        when(store.indexVersion(workspace)).thenReturn("two");
        when(store.labels(workspace)).thenReturn(List.of());
        assertThat(index.find(workspace, List.of(), Set.of("ops-286"), 4)).isEmpty();
        verify(store, times(2)).labels(workspace);

        when(store.indexVersion("github-202")).thenReturn("two");
        assertThat(index.find("github-202", List.of("first"), Set.of("ops-286"), 4)).isEmpty();
        verify(store, never()).passages(eq("github-202"), anyList(), anyList());
    }
}
