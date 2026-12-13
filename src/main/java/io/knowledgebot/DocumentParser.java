package io.knowledgebot;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamException;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.commonmark.node.Heading;
import org.commonmark.node.Node;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.NodeRenderer;
import org.commonmark.renderer.text.LineBreakRendering;
import org.commonmark.renderer.text.TextContentRenderer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class DocumentParser {
    private static final int MAX_TEXT_LENGTH = 72_000;
    private static final int TEXT_READ_BUFFER = 4096;
    static final int MAX_CHUNKS = 180;
    static final String MARKDOWN_REVISION = "markdown-v2";
    private static final int CHUNK_SIZE = 550;
    private static final int OVERLAP = 70;
    private static final Pattern NON_TEXT_CONTROLS = Pattern.compile("[\\p{Cntrl}\\p{Cf}&&[^\n\t]]");
    private static final Parser MARKDOWN = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build();
    private static final TextContentRenderer HEADING_TEXT = TextContentRenderer.builder()
            .lineBreakRendering(LineBreakRendering.STRIP)
            .nodeRendererFactory(context -> new NodeRenderer() {
                @Override
                public Set<Class<? extends Node>> getNodeTypes() {
                    return Set.of(Heading.class);
                }

                @Override
                public void render(Node heading) {
                    for (var inline = heading.getFirstChild(); inline != null; inline = inline.getNext()) {
                        context.render(inline);
                    }
                }
            }).build();

    record Passage(String text, String section, int page, int part) {}

    String title(String originalName) {
        String filename = originalName == null ? "" : originalName.replace('\\', '/');
        filename = clean(filename.substring(filename.lastIndexOf('/') + 1)).replace('\n', ' ').replace('\t', ' ').strip();
        if (filename.isEmpty() || filename.length() > 140) {
            throw invalid("文件名必须包含 1–140 个字符。");
        }
        return filename;
    }

    List<Passage> parse(String title, byte[] bytes) {
        String extension = extension(title);
        List<Passage> passages = new ArrayList<>();
        switch (extension) {
            case "md", "txt" -> parseText(bytes, extension.equals("md"), passages);
            case "pdf" -> parsePdf(bytes, passages);
            case "docx" -> parseDocx(bytes, passages);
            default -> throw invalid("请上传 UTF-8 Markdown、TXT、Word DOCX 或含文本层的 PDF 文件。");
        }
        if (passages.isEmpty()) {
            throw invalid("文件中没有可检索的文本。扫描版 PDF 请先进行文字识别。");
        }
        return List.copyOf(passages);
    }

    List<String> extractionRevisions(String title) {
        return switch (extension(title)) {
            case "md" -> List.of(MARKDOWN_REVISION);
            case "docx" -> DocxText.EXTRACTION_REVISIONS;
            default -> List.of();
        };
    }

    private String extension(String title) {
        int dot = title.lastIndexOf('.');
        return dot > 0 ? title.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private void parseText(byte[] bytes, boolean markdown, List<Passage> passages) {
        String text = readText(bytes);
        if (markdown) {
            parseMarkdown(text, passages);
        } else {
            addPassages(passages, text, "", 0);
        }
    }

    private String readText(byte[] bytes) {
        var decoder = StandardCharsets.UTF_8.newDecoder();
        try {
            if (bytes.length <= TEXT_READ_BUFFER) {
                return clean(decoder.decode(ByteBuffer.wrap(bytes)).toString());
            }
            return readBoundedText(bytes, decoder);
        } catch (IOException exception) {
            throw invalid("文本文档必须以 UTF-8 编码保存。");
        }
    }

    private String readBoundedText(byte[] bytes, CharsetDecoder decoder) throws IOException {
        var text = new StringBuilder(Math.min(bytes.length, MAX_TEXT_LENGTH));
        var buffer = new char[TEXT_READ_BUFFER];
        int carry = 0;
        try (var input = new InputStreamReader(new ByteArrayInputStream(bytes), decoder)) {
            int read;
            while ((read = input.read(buffer, carry, buffer.length - carry)) != -1) {
                int length = read + carry;
                char last = buffer[length - 1];
                // The next read may start with the LF of a CRLF or the second UTF-16 code unit.
                carry = last == '\r' || Character.isHighSurrogate(last) ? 1 : 0;
                appendCleanText(text, new String(buffer, 0, length - carry));
                if (carry != 0) {
                    buffer[0] = last;
                }
            }
            if (carry != 0) {
                appendCleanText(text, String.valueOf(buffer[0]));
            }
        }
        return text.toString();
    }

    private void appendCleanText(StringBuilder text, String raw) {
        String normalized = clean(raw);
        if (normalized.length() > MAX_TEXT_LENGTH - text.length()) {
            throw invalid("可索引文本超过 72,000 个字符，请拆分文档后重试。");
        }
        text.append(normalized);
    }

    private void parseMarkdown(String text, List<Passage> passages) {
        int bodyStart = 0;
        String section = "";
        int level = 0;
        for (var node = MARKDOWN.parse(text).getFirstChild(); node != null; node = node.getNext()) {
            if (node instanceof Heading heading) {
                var spans = heading.getSourceSpans();
                var last = spans.getLast();
                addSection(passages, text.substring(bodyStart, spans.getFirst().getInputIndex()), section,
                        level >= heading.getLevel());
                section = clean(HEADING_TEXT.render(heading)).strip();
                level = heading.getLevel();
                bodyStart = last.getInputIndex() + last.getLength();
            }
        }
        addSection(passages, text.substring(bodyStart), section, true);
    }

    private void addSection(List<Passage> passages, String body, String heading, boolean leaf) {
        // Contentless parent headings name a group; contentless leaves can carry the whole instruction.
        String text = leaf && body.isBlank() ? heading : body;
        addPassages(passages, text, sectionLabel(heading), 0);
    }

    private void parseDocx(byte[] bytes, List<Passage> passages) {
        List<DocxText.Block> blocks;
        try {
            blocks = DocxText.read(bytes, MAX_TEXT_LENGTH);
        } catch (IOException | XMLStreamException exception) {
            throw invalid("无法读取 Word 正文，或正文超过 72,000 个字符。请检查 DOCX 文件并尝试拆分。");
        }
        String section = "";
        int level = -1;
        var content = new StringBuilder();
        for (var block : blocks) {
            String text = clean(block.text());
            if (block.headingLevel() >= 0) {
                addSection(passages, content.toString(), section, level >= block.headingLevel());
                content.setLength(0);
                section = text;
                level = block.headingLevel();
            } else {
                content.append(text).append('\n');
            }
        }
        addSection(passages, content.toString(), section, true);
    }

    private String sectionLabel(String text) {
        String label = text.strip();
        int end = label.offsetByCodePoints(0, Math.min(120, label.codePointCount(0, label.length())));
        return label.substring(0, end);
    }

    private void parsePdf(byte[] bytes, List<Passage> passages) {
        try (var pdf = Loader.loadPDF(bytes)) {
            if (!pdf.getCurrentAccessPermission().canExtractContent() || pdf.getNumberOfPages() > 80) {
                throw invalid("PDF 必须允许文本提取，且不超过 80 页。");
            }
            var pageText = new BoundedTextWriter(MAX_TEXT_LENGTH);
            var stripper = new PDFTextStripper() {
                @Override
                protected void endPage(PDPage page) {
                    addPassages(passages, clean(pageText.takePage()), "", getCurrentPageNo());
                }
            };
            stripper.setSortByPosition(true);
            stripper.writeText(pdf, pageText);
        } catch (IOException exception) {
            throw invalid("无法读取 PDF，或可提取文本超过 72,000 个字符。请检查文件并尝试拆分。");
        }
    }

    private void addPassages(List<Passage> passages, String text, String section, int page) {
        int[] characters = text.strip().codePoints().toArray();
        int from = 0;
        while (from < characters.length) {
            int end = Math.min(from + CHUNK_SIZE, characters.length);
            if (end < characters.length) {
                for (int breakpoint = end - 1; breakpoint > from + CHUNK_SIZE - 100; breakpoint--) {
                    if ("\n。！？.!?；".indexOf(characters[breakpoint]) >= 0) {
                        end = breakpoint + 1;
                        break;
                    }
                }
            }
            String chunk = new String(characters, from, end - from).strip();
            if (!chunk.isBlank()) {
                if (passages.size() == MAX_CHUNKS) {
                    throw invalid("文档切片超过 180 段，请拆分文件后重试。");
                }
                passages.add(new Passage(chunk, section, page, passages.size() + 1));
            }
            if (end == characters.length) {
                return;
            }
            from = end - OVERLAP;
        }
    }

    private String clean(String text) {
        return NON_TEXT_CONTROLS.matcher(text.replace("\r\n", "\n").replace('\r', '\n')).replaceAll("");
    }

    private ApiProblem invalid(String message) {
        return new ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }

    private static final class BoundedTextWriter extends Writer {
        private final StringBuilder text = new StringBuilder();
        private final int limit;
        private int written;

        private BoundedTextWriter(int limit) {
            this.limit = limit;
        }

        @Override
        public void write(char[] characters, int offset, int length) throws IOException {
            if (written + length > limit) {
                throw new IOException("Extracted text limit exceeded");
            }
            written += length;
            text.append(characters, offset, length);
        }

        String takePage() {
            String page = text.toString();
            text.setLength(0);
            return page;
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }
}
