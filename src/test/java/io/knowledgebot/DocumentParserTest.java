package io.knowledgebot;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentParserTest {
    private final DocumentParser parser = new DocumentParser();

    @Test
    void markdownKeepsSectionNamesAndChineseText() {
        String fixture = "\ufeff# 运维说明\r\n\r\n## 常规发布\r\n每周二发布。\r\n## 回滚\r\n保留上一个版本。";
        var passages = parser.parse("运维说明.md", fixture.getBytes(StandardCharsets.UTF_8));
        assertThat(passages).extracting(DocumentParser.Passage::section).containsExactly("常规发布", "回滚");
        assertThat(passages.getFirst().text()).isEqualTo("每周二发布。");
        assertThat(parser.title("C:\\fakepath\\运维说明.md")).isEqualTo("运维说明.md");
    }

    @Test
    void longTextRetainsSupplementaryCharacters() {
        var passages = parser.parse("a.txt", "测试🧪".repeat(300).getBytes(StandardCharsets.UTF_8));
        assertThat(passages).hasSize(2).allSatisfy(passage -> {
            assertThat(passage.text().codePointCount(0, passage.text().length())).isLessThanOrEqualTo(550);
            assertThat(passage.text().codePoints().noneMatch(cp -> cp >= 0xD800 && cp <= 0xDFFF)).isTrue();
        });
    }

    @Test
    void markdownDoesNotTreatCodeCommentsAsSections() {
        String fixture = "## 命令\n~~~sh\n# Keep this comment\n~~~\n## 检查\n查看日志。";
        var passages = parser.parse("运维.md", fixture.getBytes(StandardCharsets.UTF_8));
        assertThat(passages).extracting(DocumentParser.Passage::section).containsExactly("命令", "检查");
        assertThat(passages.getFirst().text()).contains("# Keep this comment");
    }

    @Test
    void pdfReferencesOriginalPages() throws Exception {
        var output = new ByteArrayOutputStream();
        try (var pdf = new PDDocument()) {
            for (String text : new String[]{"Release window", "", "Rollback plan"}) {
                var page = new PDPage();
                pdf.addPage(page);
                if (text.isEmpty()) {
                    continue;
                }
                try (var content = new PDPageContentStream(pdf, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    content.newLineAtOffset(40, 700);
                    content.showText(text);
                    content.endText();
                }
            }
            pdf.save(output);
        }
        var passages = parser.parse("runbook.pdf", output.toByteArray());
        assertThat(passages).extracting(DocumentParser.Passage::page).containsExactly(1, 3);
        assertThat(passages.getLast().text()).isEqualTo("Rollback plan");
    }

    @Test
    void rejectsInvalidUtf8UnsupportedFilesAndEmptyText() {
        assertThatThrownBy(() -> parser.parse("a.txt", new byte[]{(byte) 0xff})).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> parser.parse("a.html", new byte[]{1})).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> parser.parse("a.md", "  \n# Empty".getBytes(StandardCharsets.UTF_8))).isInstanceOf(ApiProblem.class);
    }
}
