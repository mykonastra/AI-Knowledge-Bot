package io.knowledgebot;

import java.io.IOException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamException;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class DocumentParser {
    private static final int MAX_TEXT_LENGTH = 72_000;
    static final int MAX_CHUNKS = 180;
    private static final int CHUNK_SIZE = 550;
    private static final int OVERLAP = 70;
    private static final Pattern HEADING = Pattern.compile("^ {0,3}#{1,6}\\s+(\\S.*)$");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}([\\x60]{3,}|~{3,})(.*)$");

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

    boolean isDocx(String title) {
        return extension(title).equals("docx");
    }

    private String extension(String title) {
        int dot = title.lastIndexOf('.');
        return dot > 0 ? title.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private void parseText(byte[] bytes, boolean markdown, List<Passage> passages) {
        String text;
        try {
            text = clean(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (CharacterCodingException exception) {
            throw invalid("文本文档必须以 UTF-8 编码保存。");
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            throw invalid("可索引文本超过 72,000 个字符，请拆分文档后重试。");
        }
        if (!markdown) {
            addPassages(passages, text, "", 0);
            return;
        }
        String section = "";
        StringBuilder content = new StringBuilder();
        String openingFence = "";
        for (String line : text.split("\n", -1)) {
            var fence = FENCE.matcher(line);
            if (fence.matches()) {
                String marker = fence.group(1);
                if (openingFence.isEmpty()) {
                    openingFence = marker;
                } else if (marker.startsWith(openingFence) && fence.group(2).isBlank()) {
                    openingFence = "";
                }
                content.append(line).append('\n');
                continue;
            }
            var heading = HEADING.matcher(line);
            if (openingFence.isEmpty() && heading.matches()) {
                addPassages(passages, content.toString(), section, 0);
                content.setLength(0);
                section = sectionLabel(heading.group(1));
            } else {
                content.append(line).append('\n');
            }
        }
        addPassages(passages, content.toString(), section, 0);
    }

    private void parseDocx(byte[] bytes, List<Passage> passages) {
        List<DocxText.Block> blocks;
        try {
            blocks = DocxText.read(bytes, MAX_TEXT_LENGTH);
        } catch (IOException | XMLStreamException exception) {
            throw invalid("无法读取 Word 正文，或正文超过 72,000 个字符。请检查 DOCX 文件并尝试拆分。");
        }
        String section = "";
        var content = new StringBuilder();
        for (var block : blocks) {
            String text = clean(block.text());
            if (block.heading()) {
                addPassages(passages, content.toString(), section, 0);
                content.setLength(0);
                section = sectionLabel(text);
            } else {
                content.append(text).append('\n');
            }
        }
        addPassages(passages, content.toString(), section, 0);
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
        return text.replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[\\p{Cntrl}\\p{Cf}&&[^\n\t]]", "");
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
