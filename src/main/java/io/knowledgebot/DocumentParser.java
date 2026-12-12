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

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class DocumentParser {
    private static final int MAX_TEXT_LENGTH = 72_000;
    private static final int MAX_CHUNKS = 180;
    private static final int CHUNK_SIZE = 550;
    private static final int OVERLAP = 70;
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(\\S.*)$");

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
        int dot = title.lastIndexOf('.');
        String extension = dot > 0 ? title.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        List<Passage> passages = new ArrayList<>();
        switch (extension) {
            case "md", "txt" -> parseText(bytes, extension.equals("md"), passages);
            case "pdf" -> parsePdf(bytes, passages);
            default -> throw invalid("请上传 UTF-8 Markdown、TXT 或含文本层的 PDF 文件。");
        }
        if (passages.isEmpty()) {
            throw invalid("文件中没有可检索的文本。扫描版 PDF 请先进行文字识别。");
        }
        return List.copyOf(passages);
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
        for (String line : text.split("\n", -1)) {
            var heading = HEADING.matcher(line);
            if (heading.matches()) {
                addPassages(passages, content.toString(), section, 0);
                content.setLength(0);
                String label = heading.group(1).strip();
                int end = label.offsetByCodePoints(0, Math.min(120, label.codePointCount(0, label.length())));
                section = label.substring(0, end);
            } else {
                content.append(line).append('\n');
            }
        }
        addPassages(passages, content.toString(), section, 0);
    }

    private void parsePdf(byte[] bytes, List<Passage> passages) {
        try (var pdf = Loader.loadPDF(bytes)) {
            if (!pdf.getCurrentAccessPermission().canExtractContent() || pdf.getNumberOfPages() > 80) {
                throw invalid("PDF 必须允许文本提取，且不超过 80 页。");
            }
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            int remaining = MAX_TEXT_LENGTH;
            for (int page = 1; page <= pdf.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                var output = new BoundedTextWriter(remaining);
                stripper.writeText(pdf, output);
                remaining -= output.text.length();
                addPassages(passages, clean(output.text.toString()), "", page);
            }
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

        private BoundedTextWriter(int limit) {
            this.limit = limit;
        }

        @Override
        public void write(char[] characters, int offset, int length) throws IOException {
            if (text.length() + length > limit) {
                throw new IOException("Extracted text limit exceeded");
            }
            text.append(characters, offset, length);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }
}
