package io.knowledgebot;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
    void markdownReadsUnderlinedHeadingsAndKeepsLeafHeadingsWithNoBody() {
        String fixture = """
                值班规范
                ========

                日志留存
                --------

                保留审核记录。

                ## OPS-212 临时日志最多保留 7 天 ##
                ## OPS-213 授权必须在 2 小时内完成
                """;
        var passages = parser.parse("值班.md", fixture.getBytes(StandardCharsets.UTF_8));
        assertThat(passages).containsExactly(
                new DocumentParser.Passage("保留审核记录。", "日志留存", 0, 1),
                new DocumentParser.Passage("OPS-212 临时日志最多保留 7 天", "OPS-212 临时日志最多保留 7 天", 0, 2),
                new DocumentParser.Passage("OPS-213 授权必须在 2 小时内完成", "OPS-213 授权必须在 2 小时内完成", 0, 3));
    }

    @Test
    void markdownKeepsIndentedExamplesAndQuotedHeadingsInTheirOriginalSection() {
        String fixture = """
                ## 排查

                    示例输出
                    --------

                > ## 外部记录
                > 脚本输出。

                ## 收尾

                清理临时文件。
                """;
        var passages = parser.parse("值班.md", fixture.getBytes(StandardCharsets.UTF_8));
        assertThat(passages).extracting(DocumentParser.Passage::section).containsExactly("排查", "收尾");
        assertThat(passages.getFirst().text()).contains("示例输出\n    --------", "> ## 外部记录");
    }

    @Test
    void plainTextNormalizesNewlinesAndSupplementaryCharactersAcrossReadBuffers() {
        String prefix = " ".repeat(4094) + "前";
        String raw = prefix + "\r\n后🧪正文";
        var passages = parser.parse("清单.txt", raw.getBytes(StandardCharsets.UTF_8));
        assertThat(passages).containsExactly(new DocumentParser.Passage("前\n后🧪正文", "", 0, 1));

        var withFormatControl = parser.parse("清单.txt", (prefix + "\uDB40\uDC01🧪").getBytes(StandardCharsets.UTF_8));
        assertThat(withFormatControl).extracting(DocumentParser.Passage::text).containsExactly("前🧪");
    }

    @Test
    void largeTextBudgetCountsNormalizedCharacters() {
        assertThat(parser.parse("清单.txt", ("\ufeff".repeat(72_001) + "正文").getBytes(StandardCharsets.UTF_8)))
                .extracting(DocumentParser.Passage::text).containsExactly("正文");
        assertThatThrownBy(() -> parser.parse("清单.txt", "a".repeat(72_001).getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ApiProblem.class).hasMessageContaining("72,000");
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
    void wordReadsHeadingStylesAndTablesInOrder() throws Exception {
        var passages = parser.parse("应急处置.docx", docx("""
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>切换步骤</w:t></w:r></w:p>
                    <w:p><w:r><w:t>先检查 </w:t></w:r><w:r><w:t>检查点 &amp; 应急开关。</w:t></w:r></w:p>
                    <w:tbl><w:tr>
                      <w:tc><w:p><w:r><w:t>复核标记</w:t></w:r></w:p></w:tc>
                      <w:tc><w:p><w:r><w:t>北辰-018</w:t></w:r></w:p></w:tc>
                    </w:tr></w:tbl>
                    <w:p><w:pPr><w:outlineLvl w:val="1"/></w:pPr><w:r><w:t>收尾检查</w:t></w:r></w:p>
                    <w:p><w:r><w:t>通知值班员。</w:t></w:r></w:p>
                  </w:body>
                </w:document>
                """));
        assertThat(passages).extracting(DocumentParser.Passage::section).containsExactly("切换步骤", "收尾检查");
        assertThat(passages.getFirst().text()).isEqualTo("先检查 检查点 & 应急开关。\n复核标记 | 北辰-018");
        assertThat(passages.getLast().text()).isEqualTo("通知值班员。");
        assertThat(passages).extracting(DocumentParser.Passage::page).containsOnly(0);
    }

    @Test
    void wordIndexesHeadingOnlyLeafInstructionsWithTheirFullText() throws Exception {
        String longHeading = "签".repeat(122) + " OPS-541 必须在两小时内复核";
        var passages = parser.parse("应急处置.docx", docx("""
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:pPr><w:pStyle w:val="Title"/></w:pPr><w:r><w:t>应急处置</w:t></w:r></w:p>
                    <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>签署</w:t></w:r></w:p>
                    <w:p><w:pPr><w:outlineLvl w:val="1"/></w:pPr><w:r><w:t>%s</w:t></w:r></w:p>
                    <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>告警须单独发给值班员</w:t></w:r></w:p>
                  </w:body>
                </w:document>
                """.formatted(longHeading)));

        assertThat(passages).containsExactly(
                new DocumentParser.Passage(longHeading, "签".repeat(120), 0, 1),
                new DocumentParser.Passage("告警须单独发给值班员", "告警须单独发给值班员", 0, 2));
    }

    @Test
    void wordUsesLocalizedStyleIdsAndInheritedOutlineLevels() throws Exception {
        String document = """
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
                  <w:p><w:r><w:t>说明表仅供值班员使用。</w:t></w:r></w:p>
                  <w:p><w:pPr><w:pStyle w:val="12"/></w:pPr><w:r><w:t>交接分组</w:t></w:r></w:p>
                  <w:p><w:pPr><w:pStyle w:val="Review"/></w:pPr><w:r><w:t>OPS-681 必须在两小时内回执</w:t></w:r></w:p>
                  <w:p><w:pPr><w:pStyle w:val="13"/></w:pPr><w:r><w:t>审批流程</w:t></w:r></w:p>
                  <w:p><w:pPr><w:pStyle w:val="ReviewBody"/></w:pPr><w:r><w:t>核对工单后记录编号。</w:t></w:r></w:p>
                  <w:p><w:pPr><w:pStyle w:val="Review"/><w:outlineLvl w:val="9"/></w:pPr><w:r><w:t>此行也是正文。</w:t></w:r></w:p>
                </w:body></w:document>
                """;
        String styles = """
                <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:style w:type="paragraph" w:styleId="12"><w:name w:val="heading 1"/><w:pPr><w:outlineLvl w:val="0"/></w:pPr></w:style>
                  <w:style w:type="paragraph" w:styleId="13"><w:name w:val="heading 2"/><w:pPr><w:outlineLvl w:val="1"/></w:pPr></w:style>
                  <w:style w:type="paragraph" w:styleId="Section"><w:basedOn w:val="13"/></w:style>
                  <w:style w:type="paragraph" w:styleId="Review"><w:basedOn w:val="Section"/></w:style>
                  <w:style w:type="paragraph" w:styleId="ReviewBody"><w:basedOn w:val="Review"/><w:pPr><w:outlineLvl w:val="9"/></w:pPr></w:style>
                </w:styles>
                """;

        assertThat(parser.parse("交接.docx", docx(document, styles))).containsExactly(
                new DocumentParser.Passage("说明表仅供值班员使用。", "", 0, 1),
                new DocumentParser.Passage("OPS-681 必须在两小时内回执", "OPS-681 必须在两小时内回执", 0, 2),
                new DocumentParser.Passage("核对工单后记录编号。\n此行也是正文。", "审批流程", 0, 3));
    }

    @Test
    void wordKeepsTheVisibleBodyAndTableTextWhenRunsAreDirectlyHidden() throws Exception {
        var passages = parser.parse("当前流程.docx", docx("""
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
                  <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr>
                    <w:r><w:rPr><w:vanish/></w:rPr><w:t>弃用说明 </w:t></w:r><w:r><w:t>复核时限</w:t></w:r>
                  </w:p>
                  <w:p><w:r><w:rPr><w:vanish w:val="true"/></w:rPr><w:t>原 90 分钟方案。</w:t><w:br/></w:r>
                    <w:r><w:rPr><w:vanish w:val="0"/></w:rPr><w:t>收到工单后在 10 分钟内确认。</w:t></w:r>
                  </w:p>
                  <w:tbl><w:tr>
                    <w:tc><w:p><w:r><w:rPr><w:vanish w:val="on"/></w:rPr><w:t>旧标签</w:t></w:r>
                      <w:r><w:t>当前标签</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:rPr><w:rPrChange w:id="7"><w:rPr><w:vanish/></w:rPr></w:rPrChange></w:rPr>
                      <w:t>值班回执</w:t></w:r></w:p></w:tc>
                  </w:tr></w:tbl>
                </w:body></w:document>
                """));

        assertThat(passages).containsExactly(new DocumentParser.Passage(
                "收到工单后在 10 分钟内确认。\n当前标签 | 值班回执", "复核时限", 0, 1));
    }

    @Test
    void wordKeepsTextWhenOptionalStylesAreBrokenCyclicOrOversized() throws Exception {
        String document = """
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>
                  <w:p><w:pPr><w:pStyle w:val="A"/></w:pPr><w:r><w:t>常规说明。</w:t></w:r></w:p>
                  <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>收尾</w:t></w:r></w:p>
                  <w:p><w:r><w:t>记录复核结果。</w:t></w:r></w:p>
                </w:body></w:document>
                """;
        String cyclic = """
                <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:style w:type="paragraph" w:styleId="A"><w:basedOn w:val="B"/></w:style>
                  <w:style w:type="paragraph" w:styleId="B"><w:basedOn w:val="A"/></w:style>
                </w:styles>
                """;
        for (String styles : List.of(cyclic, "<w:styles", " ".repeat(1024 * 1024) + cyclic)) {
            assertThat(parser.parse("旧文件.docx", docx(document, styles))).containsExactly(
                    new DocumentParser.Passage("常规说明。", "", 0, 1),
                    new DocumentParser.Passage("记录复核结果。", "收尾", 0, 2));
        }
    }

    @Test
    void wordImportsTheCurrentTableAndIgnoresTrackedDeletedRowsAndCells() throws Exception {
        var passages = parser.parse("确认时限.docx", docx("""
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>确认时限</w:t></w:r></w:p>
                    <w:tbl>
                      <w:tr>
                        <w:trPr><w:del w:id="1" w:author="Review"/></w:trPr>
                        <w:tc><w:p><w:r><w:t>已撤销的时限：90 分钟</w:t></w:r></w:p></w:tc>
                      </w:tr>
                      <w:tr>
                        <w:trPr><w:ins w:id="2" w:author="Review"/></w:trPr>
                        <w:tc><w:p><w:r><w:t>当前时限</w:t></w:r></w:p></w:tc>
                        <w:tc>
                          <w:tcPr><w:cellDel w:id="3" w:author="Review"/></w:tcPr>
                          <w:p><w:r><w:t>已删除的说明：45 分钟</w:t></w:r></w:p>
                        </w:tc>
                        <w:tc><w:p><w:r><w:t>10 分钟</w:t></w:r></w:p></w:tc>
                      </w:tr>
                    </w:tbl>
                  </w:body>
                </w:document>
                """));

        assertThat(passages).containsExactly(new DocumentParser.Passage("当前时限 | 10 分钟", "确认时限", 0, 1));
    }

    @Test
    void wordFiltersNestedTableRevisionsAndKeepsHistoricallyMarkedCellsThatAreStillPresent() throws Exception {
        var passages = parser.parse("嵌套.docx", docx("""
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:tbl><w:tr><w:tc>
                      <w:tcPr><w:tcPrChange w:id="4"><w:tcPr><w:cellDel w:id="5"/></w:tcPr></w:tcPrChange></w:tcPr>
                      <w:p><w:r><w:t>现用说明</w:t></w:r></w:p>
                      <w:tbl>
                        <w:tr><w:trPr><w:del w:id="1"/></w:trPr><w:tc><w:p><w:r><w:t>旧行</w:t></w:r></w:p></w:tc></w:tr>
                        <w:tr>
                          <w:tc><w:tcPr><w:cellDel w:id="3"/></w:tcPr><w:p><w:r><w:t>旧单元格</w:t></w:r></w:p></w:tc>
                          <w:tc><w:p><w:r><w:t>现用行</w:t></w:r></w:p></w:tc>
                        </w:tr>
                      </w:tbl>
                      <w:p><w:r><w:t>表后说明</w:t></w:r></w:p>
                    </w:tc></w:tr></w:tbl>
                  </w:body>
                </w:document>
                """));

        assertThat(passages).extracting(DocumentParser.Passage::text).containsExactly("现用说明 现用行 表后说明");
    }

    @Test
    void wordRejectsUnsupportedDeclarationsAndOversizedText() throws Exception {
        String markup = """
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body><w:p><w:r><w:t>%s</w:t></w:r></w:p></w:body>
                </w:document>
                """;
        byte[] oversized = docx(markup.formatted("字".repeat(72_001)));
        byte[] withDeclaration = docx("<!DOCTYPE w:document>\n" + markup.formatted("正常正文"));
        assertThatThrownBy(() -> parser.parse("报告.docx", oversized)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> parser.parse("报告.docx", withDeclaration)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> parser.parse("报告.docx", new byte[]{1, 2})).isInstanceOf(ApiProblem.class);
    }

    @Test
    void wordEnforcesTheDecompressedXmlBudgetIndependentlyOfVisibleText() throws Exception {
        String prefix = "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><!--";
        String suffix = "--><w:p><w:r><w:t>Current.</w:t></w:r></w:p></w:body></w:document>";
        String padding = " ".repeat(8 * 1024 * 1024 - prefix.length() - suffix.length());
        assertThat(parser.parse("边界.docx", docx(prefix + padding + suffix)))
                .extracting(DocumentParser.Passage::text).containsExactly("Current.");
        byte[] overBudget = docx(prefix + padding + " " + suffix);
        assertThatThrownBy(() -> parser.parse("边界.docx", overBudget)).isInstanceOf(ApiProblem.class);
    }

    @Test
    void rejectsInvalidUtf8UnsupportedFilesAndEmptyText() {
        assertThatThrownBy(() -> parser.parse("a.txt", new byte[]{(byte) 0xff})).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> parser.parse("a.html", new byte[]{1})).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> parser.parse("a.md", "  \n### ".getBytes(StandardCharsets.UTF_8))).isInstanceOf(ApiProblem.class);
    }

    private byte[] docx(String xml) throws Exception {
        return docx(xml, null);
    }

    private byte[] docx(String xml, String styles) throws Exception {
        var output = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(xml.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            if (styles != null) {
                zip.putNextEntry(new ZipEntry("word/styles.xml"));
                zip.write(styles.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }
}
