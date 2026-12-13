package io.knowledgebot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

final class DocxText {
    static final List<String> EXTRACTION_REVISIONS = List.of("docx-v5", "docx-v4", "docx-v3", "docx-v2");
    private static final int BODY = -1;
    private static final int MAX_DOCUMENT_BYTES = 8 * 1024 * 1024;
    private static final int MAX_STYLES_BYTES = 1024 * 1024;
    private static final String WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String WORD_STRICT = "http://purl.oclc.org/ooxml/wordprocessingml/main";
    private static final Pattern HEADING_STYLE = Pattern.compile("heading([1-9])", Pattern.CASE_INSENSITIVE);

    record Block(String text, int headingLevel) {}

    private record Paragraph(String text, ParagraphFormat format) {}
    private record ParagraphFormat(String style, Integer outlineLevel) {
        private static final ParagraphFormat PLAIN = new ParagraphFormat(null, null);
    }
    private record ParagraphStyle(String parent, Integer outlineLevel) {}

    private DocxText() {}

    static List<Block> read(byte[] bytes, int textLimit) throws IOException, XMLStreamException {
        // Open only the two XML parts needed for text and paragraph headings.
        var temporary = Files.createTempFile("kb-word-", ".docx");
        try {
            Files.write(temporary, bytes);
            try (var zip = new ZipFile(temporary.toFile())) {
                var part = zip.getEntry("word/document.xml");
                if (part == null || part.getSize() > MAX_DOCUMENT_BYTES) {
                    throw new IOException("Missing or oversized Word document part");
                }
                var factory = xmlFactory();
                var styles = new ParagraphStyles(readStyles(zip, factory));
                try (var stream = zip.getInputStream(part)) {
                    return parse(factory, new LimitedXmlInput(stream, MAX_DOCUMENT_BYTES), styles, textLimit);
                }
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static XMLInputFactory xmlFactory() {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        return factory;
    }

    private static Map<String, ParagraphStyle> readStyles(ZipFile zip, XMLInputFactory factory) {
        var part = zip.getEntry("word/styles.xml");
        if (part == null || part.getSize() > MAX_STYLES_BYTES) return Map.of();
        try (var stream = zip.getInputStream(part)) {
            var xml = factory.createXMLStreamReader(new LimitedXmlInput(stream, MAX_STYLES_BYTES));
            try {
                xml.nextTag();
                if (!wordElement(xml, "styles")) return Map.of();
                var styles = new HashMap<String, ParagraphStyle>();
                while (xml.nextTag() == XMLStreamReader.START_ELEMENT) {
                    String id = wordAttribute(xml, "styleId");
                    if (wordElement(xml, "style") && "paragraph".equals(wordAttribute(xml, "type"))
                            && id != null && !id.isBlank()) {
                        styles.put(id, readStyle(xml));
                    } else {
                        skipRestOfElement(xml);
                    }
                }
                while (xml.hasNext()) xml.next();
                return styles;
            } finally {
                xml.close();
            }
        } catch (IOException | XMLStreamException unreadable) {
            // A damaged optional style table must not discard otherwise readable document text.
            return Map.of();
        }
    }

    private static ParagraphStyle readStyle(XMLStreamReader xml) throws XMLStreamException {
        String parent = null;
        Integer outlineLevel = null;
        while (xml.nextTag() == XMLStreamReader.START_ELEMENT) {
            if (wordElement(xml, "pPr")) {
                outlineLevel = readParagraphFormat(xml).outlineLevel();
            } else {
                if (wordElement(xml, "basedOn")) parent = wordAttribute(xml, "val");
                skipRestOfElement(xml);
            }
        }
        return new ParagraphStyle(parent, outlineLevel);
    }

    private static List<Block> parse(XMLInputFactory factory, InputStream content, ParagraphStyles styles,
                                     int textLimit) throws XMLStreamException {
        var xml = factory.createXMLStreamReader(content);
        try {
            // A DTD is outside this format's body text and is rejected by nextTag.
            xml.nextTag();
            if (!wordElement(xml, "document")) {
                throw new XMLStreamException("Unexpected Word root element");
            }
            while (xml.hasNext()) {
                xml.next();
                if (xml.isStartElement() && wordElement(xml, "body")) {
                    return readBody(xml, styles, textLimit);
                }
            }
            throw new XMLStreamException("Missing Word document body");
        } finally {
            xml.close();
        }
    }

    private static List<Block> readBody(XMLStreamReader xml, ParagraphStyles styles, int textLimit)
            throws XMLStreamException {
        var blocks = new ArrayList<Block>();
        int length = 0;
        while (xml.hasNext()) {
            xml.next();
            if (xml.isEndElement() && wordElement(xml, "body")) {
                // Validate the remainder of the document before making parsed text available to indexing.
                while (xml.hasNext()) xml.next();
                return blocks;
            }
            if (!xml.isStartElement() || !wordNamespace(xml)) {
                continue;
            }
            Block block = switch (xml.getLocalName()) {
                case "p" -> {
                    var paragraph = readParagraph(xml);
                    yield new Block(paragraph.text(), styles.level(paragraph.format()));
                }
                case "tr" -> new Block(readRow(xml), BODY);
                case "del", "moveFrom" -> {
                    skipRestOfElement(xml);
                    yield null;
                }
                default -> null;
            };
            if (block == null || block.text().isBlank()) {
                continue;
            }
            length += block.text().length() + (blocks.isEmpty() ? 0 : 1);
            if (length > textLimit) {
                throw new XMLStreamException("Word text exceeds its limit");
            }
            blocks.add(block);
        }
        throw new XMLStreamException("Incomplete Word document body");
    }

    private static Paragraph readParagraph(XMLStreamReader xml) throws XMLStreamException {
        var text = new StringBuilder();
        var format = ParagraphFormat.PLAIN;
        while (xml.hasNext()) {
            xml.next();
            if (xml.isEndElement() && wordElement(xml, "p")) {
                return new Paragraph(text.toString(), format);
            }
            if (!xml.isStartElement() || !wordNamespace(xml)) {
                continue;
            }
            switch (xml.getLocalName()) {
                case "pPr" -> format = readParagraphFormat(xml);
                case "r" -> readRun(xml, text);
                default -> appendText(xml, text);
            }
        }
        throw new XMLStreamException("Incomplete Word paragraph");
    }

    private static void readRun(XMLStreamReader xml, StringBuilder text) throws XMLStreamException {
        while (xml.hasNext()) {
            xml.next();
            if (xml.isEndElement() && wordElement(xml, "r")) return;
            if (!xml.isStartElement() || !wordNamespace(xml)) continue;
            if (wordElement(xml, "rPr")) {
                if (directlyHidden(xml)) {
                    skipRestOfElement(xml);
                    return;
                }
            } else {
                appendText(xml, text);
            }
        }
        throw new XMLStreamException("Incomplete Word run");
    }

    private static boolean directlyHidden(XMLStreamReader xml) throws XMLStreamException {
        boolean hidden = false;
        while (xml.nextTag() == XMLStreamReader.START_ELEMENT) {
            if (wordElement(xml, "vanish")) {
                String value = wordAttribute(xml, "val");
                hidden = value == null || value.equals("true") || value.equals("on") || value.equals("1");
            }
            // A tracked change can contain prior properties. Only inspect the current run properties.
            skipRestOfElement(xml);
        }
        return hidden;
    }

    private static void appendText(XMLStreamReader xml, StringBuilder text) throws XMLStreamException {
        switch (xml.getLocalName()) {
            case "t" -> text.append(xml.getElementText());
            case "tab" -> text.append('\t');
            case "br", "cr" -> text.append('\n');
            case "drawing", "pict", "del", "moveFrom", "pPrChange" -> skipRestOfElement(xml);
            default -> { }
        }
    }

    private static ParagraphFormat readParagraphFormat(XMLStreamReader xml) throws XMLStreamException {
        String style = null;
        Integer outlineLevel = null;
        while (xml.nextTag() == XMLStreamReader.START_ELEMENT) {
            if (wordElement(xml, "pStyle")) style = wordAttribute(xml, "val");
            if (wordElement(xml, "outlineLvl")) outlineLevel = outlineLevel(wordAttribute(xml, "val"));
            skipRestOfElement(xml);
        }
        return new ParagraphFormat(style, outlineLevel);
    }

    private static Integer outlineLevel(String value) {
        if (value == null) return null;
        try {
            int level = Integer.parseInt(value.strip());
            if (level == 9) return BODY;
            if (level >= 0 && level < 9) return level + 1;
        } catch (NumberFormatException ignored) {
            // An invalid outline value provides no heading override.
        }
        return null;
    }

    private static String readRow(XMLStreamReader xml) throws XMLStreamException {
        var cells = new ArrayList<String>();
        while (xml.hasNext()) {
            xml.next();
            if (xml.isEndElement() && wordElement(xml, "tr")) {
                return cells.stream().allMatch(String::isBlank) ? "" : String.join(" | ", cells);
            }
            if (!xml.isStartElement() || !wordNamespace(xml)) {
                continue;
            }
            switch (xml.getLocalName()) {
                case "trPr" -> {
                    if (hasDirectChild(xml, "del")) {
                        skipRestOfElement(xml);
                        return "";
                    }
                }
                case "tc" -> {
                    String text = readCell(xml);
                    if (text != null) {
                        cells.add(text);
                    }
                }
                case "del", "moveFrom" -> skipRestOfElement(xml);
                default -> { }
            }
        }
        throw new XMLStreamException("Incomplete Word table row");
    }

    private static String readCell(XMLStreamReader xml) throws XMLStreamException {
        var text = new StringBuilder();
        int depth = 1;
        while (depth > 0 && xml.hasNext()) {
            xml.next();
            if (xml.isStartElement()) {
                if (wordElement(xml, "p")) {
                    String paragraph = readParagraph(xml).text().strip();
                    if (!paragraph.isEmpty()) {
                        if (!text.isEmpty()) text.append(' ');
                        text.append(paragraph);
                    }
                } else if (wordElement(xml, "tcPr") || wordElement(xml, "trPr")) {
                    String deletion = wordElement(xml, "tcPr") ? "cellDel" : "del";
                    if (hasDirectChild(xml, deletion)) {
                        // The property element is a direct child of the cell or nested row it describes.
                        skipRestOfElement(xml);
                        if (--depth == 0) {
                            return null;
                        }
                    }
                } else if (wordElement(xml, "del") || wordElement(xml, "moveFrom")) {
                    skipRestOfElement(xml);
                } else {
                    depth++;
                }
            } else if (xml.isEndElement()) {
                depth--;
            }
        }
        return text.toString();
    }

    private static boolean hasDirectChild(XMLStreamReader xml, String name) throws XMLStreamException {
        int depth = 1;
        boolean found = false;
        while (depth > 0 && xml.hasNext()) {
            xml.next();
            if (xml.isStartElement()) {
                if (depth == 1 && wordElement(xml, name)) {
                    found = true;
                }
                depth++;
            } else if (xml.isEndElement()) {
                depth--;
            }
        }
        return found;
    }

    private static void skipRestOfElement(XMLStreamReader xml) throws XMLStreamException {
        int depth = 1;
        while (depth > 0 && xml.hasNext()) {
            xml.next();
            if (xml.isStartElement()) depth++;
            if (xml.isEndElement()) depth--;
        }
    }

    private static boolean wordElement(XMLStreamReader xml, String name) {
        return wordNamespace(xml) && name.equals(xml.getLocalName());
    }

    private static String wordAttribute(XMLStreamReader xml, String name) {
        return xml.getAttributeValue(xml.getNamespaceURI(), name);
    }

    private static boolean wordNamespace(XMLStreamReader xml) {
        String namespace = xml.getNamespaceURI();
        return WORD.equals(namespace) || WORD_STRICT.equals(namespace);
    }

    private static final class ParagraphStyles {
        private final Map<String, ParagraphStyle> styles;
        private final Map<String, Integer> resolved = new HashMap<>();

        private ParagraphStyles(Map<String, ParagraphStyle> styles) {
            this.styles = styles;
        }

        int level(ParagraphFormat format) {
            if (format.outlineLevel() != null) return format.outlineLevel();
            if (format.style() == null) return BODY;
            Integer level = resolved.get(format.style());
            if (level != null) return level;

            // Walk each inheritance chain once, including its missing or cyclic terminators.
            var seen = new HashSet<String>();
            String current = format.style();
            while (current != null && seen.add(current)) {
                level = resolved.get(current);
                if (level != null) break;
                var style = styles.get(current);
                if (style != null && style.outlineLevel() != null) {
                    level = style.outlineLevel();
                    break;
                }
                var match = HEADING_STYLE.matcher(current);
                if (match.matches()) {
                    level = Integer.parseInt(match.group(1));
                    break;
                }
                if (current.equalsIgnoreCase("title")) {
                    level = 0;
                    break;
                }
                current = style == null ? null : style.parent();
            }
            int result = level == null ? BODY : level;
            for (String id : seen) resolved.put(id, result);
            return result;
        }
    }

    private static final class LimitedXmlInput extends InputStream {
        private final InputStream source;
        private int remaining;

        private LimitedXmlInput(InputStream source, int limit) {
            this.source = source;
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            int value = source.read();
            if (value != -1) {
                consume(1);
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            int read = source.read(bytes, offset, Math.min(length, remaining + 1));
            if (read > 0) {
                consume(read);
            }
            return read;
        }

        private void consume(int read) throws IOException {
            if (read > remaining) {
                throw new IOException("Word document part exceeds its limit");
            }
            remaining -= read;
        }
    }
}
