package io.knowledgebot;

import java.util.List;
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
    void whitespaceInAPhraseCanMatchWrappedTextAndKeepsUtf16Offsets() {
        var query = TextSearch.exact("校验 [READY].* 记录");
        String text = "🚨先校验\n\t[ready].*\u00a0记录。";
        var hit = query.firstIn(text);
        assertThat(hit).isNotNull();
        assertThat(text.substring(hit.start(), hit.end())).isEqualTo("校验\n\t[ready].*\u00a0记录");
        assertThat(Pattern.compile(query.storagePattern(), Pattern.UNICODE_CHARACTER_CLASS).matcher(text).find()).isTrue();
        assertThat(query.firstIn("校验 [READY].*日志记录")).isNull();
        assertThat(query.firstIn("校验[READY].*记录")).isNull();
    }

    @Test
    void explicitReferencesExcludeOrdinaryProductNamesAndKeepDottedVersions() {
        assertThat(TextSearch.explicitCodes("查 P10、OPS-SVC-302、v1.2.1 和 HTML5。"))
                .containsExactly("p10", "ops-svc-302", "v1.2.1");
    }

    @Test
    void fullWidthCodesMatchAcrossWidthsWithoutChangingOriginalOffsets() {
        var query = TextSearch.exact("Ｐ１");
        String text = "🚨 Ｐ１０、ＸP1、p1．２、Ｐ1。";
        var match = query.firstIn(text);
        assertThat(match).isNotNull();
        assertThat(text.substring(match.start(), match.end())).isEqualTo("Ｐ1");
        var storage = Pattern.compile(query.storagePattern());
        assertThat(storage.matcher("Ｐ１０、ＸP1、p1．２").find()).isFalse();
        assertThat(storage.matcher("请查 p1。").find()).isTrue();
        assertThat(Pattern.compile(TextSearch.anyCode(List.of("err-302", "v1.2.1")))
                .matcher("需检查 ＥＲＲ－３０２。").find()).isTrue();
        assertThat(TextSearch.exact("v1.2.1").firstIn("ｖ１．２．１０")).isNull();
        assertThat(TextSearch.titleCodes("ＥＲＲ－３０２．ＴＸＴ")).contains("err-302");
    }
}
