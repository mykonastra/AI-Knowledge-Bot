package io.knowledgebot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

final class DocxText {
    static final List<String> EXTRACTION_REVISIONS = List.of("docx-v3", "docx-v2");
    private static final int BODY = -1;
    private static final int MAX_XML_BYTES = 8 * 1024 * 1024;
    private static final String WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String WORD_STRICT = "http://purl.oclc.org/ooxml/wordprocessingml/main";
    private static final Pattern HEADING_STYLE = Pattern.compile("heading([1-9])", Pattern.CASE_INSENSITIVE);

    record Block(String text, int headingLevel) {}

    private DocxText() {}

    static List<Block> read(byte[] bytes, int textLimit) throws IOException, XMLStreamException {
        // Read only the main document part. A ZIP directory lets us skip opening other entries entirely.
        var temporary = Files.createTempFile("kb-word-", ".docx");
        try {
            Files.write(temporary, bytes);
            try (var zip = new ZipFile(temporary.toFile())) {
                var part = zip.getEntry("word/document.xml");
                if (part == null || part.getSize() > MAX_XML_BYTES) {
                    throw new IOException("Missing or oversized Word document part");
                }
                try (var stream = zip.getInputStream(part)) {
                    return parse(new LimitedXmlInput(stream), textLimit);
                }
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static List<Block> parse(InputStream content, int textLimit) throws XMLStreamException {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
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
                    return readBody(xml, textLimit);
                }
            }
            throw new XMLStreamException("Missing Word document body");
        } finally {
            xml.close();
        }
    }

    private static List<Block> readBody(XMLStreamReader xml, int textLimit) throws XMLStreamException {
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
                case "p" -> readParagraph(xml);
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

    private static Block readParagraph(XMLStreamReader xml) throws XMLStreamException {
        var text = new StringBuilder();
        int styleLevel = BODY;
        int outlineLevel = BODY;
        while (xml.hasNext()) {
            xml.next();
            if (xml.isEndElement() && wordElement(xml, "p")) {
                return new Block(text.toString(), styleLevel != BODY ? styleLevel : outlineLevel);
            }
            if (!xml.isStartElement() || !wordNamespace(xml)) {
                continue;
            }
            switch (xml.getLocalName()) {
                case "t" -> text.append(xml.getElementText());
                case "tab" -> text.append('\t');
                case "br", "cr" -> text.append('\n');
                case "pStyle" -> {
                    String style = xml.getAttributeValue(xml.getNamespaceURI(), "val");
                    if (style != null) {
                        var match = HEADING_STYLE.matcher(style);
                        if (match.matches()) styleLevel = Integer.parseInt(match.group(1));
                        if (style.equalsIgnoreCase("title")) styleLevel = 0;
                    }
                }
                case "outlineLvl" -> {
                    String level = xml.getAttributeValue(xml.getNamespaceURI(), "val");
                    if (level != null && level.length() == 1 && "012345678".contains(level)) {
                        outlineLevel = level.charAt(0) - '0' + 1;
                    }
                }
                case "drawing", "pict", "del", "moveFrom", "pPrChange" -> skipRestOfElement(xml);
                default -> { }
            }
        }
        throw new XMLStreamException("Incomplete Word paragraph");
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

    private static boolean wordNamespace(XMLStreamReader xml) {
        String namespace = xml.getNamespaceURI();
        return WORD.equals(namespace) || WORD_STRICT.equals(namespace);
    }

    private static final class LimitedXmlInput extends InputStream {
        private final InputStream source;
        private int remaining = MAX_XML_BYTES;

        private LimitedXmlInput(InputStream source) {
            this.source = source;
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
