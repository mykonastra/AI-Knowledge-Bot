package io.knowledgebot;

import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TextSearchTest {
    @Test
    void numberedCodesHaveCaseInsensitiveBoundaries() {
        var query = TextSearch.exact("p1");
        assertThat(query.firstIn("🚨 P10、XP1、P1.2、P1。")).isEqualTo(new TextSearch.Range(16, 18));
        assertThat(query.firstIn("P10 和 P1.2")).isNull();
        assertThat(Pattern.compile(query.storagePattern()).matcher("P10 和 P1.2").find()).isFalse();
        assertThat(Pattern.compile(query.storagePattern()).matcher("请处理P1。").find()).isTrue();
    }

    @Test
    void punctuationIsMatchedLiterallyInBothPatterns() {
        var query = TextSearch.exact("[ERR-301].*");
        assertThat(Pattern.compile(query.storagePattern()).matcher("请查 [ERR-301].* 原文").find()).isTrue();
        assertThat(Pattern.compile(query.storagePattern()).matcher("请查 ERR-301 任意字符").find()).isFalse();
        assertThat(query.firstIn("请查 [ERR-301].* 原文").start()).isEqualTo(3);
    }

    @Test
    void explicitReferencesExcludeOrdinaryProductNamesAndKeepDottedVersions() {
        assertThat(TextSearch.explicitCodes("查 P10、OPS-SVC-302、v1.2.1 和 HTML5。"))
                .containsExactly("p10", "ops-svc-302", "v1.2.1");
    }
}
