package io.knowledgebot;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

record TextSearch(String storagePattern, Pattern previewPattern) {
    private static final String ASCII_WORD = "[a-z0-9_-]";
    private static final String JAVA_START = "(?<!" + ASCII_WORD + ")";
    private static final String JAVA_END = "(?!" + ASCII_WORD + "|\\.[a-z0-9])";
    private static final int WIDTH_OFFSET = '！' - '!';
    private static final String CODE_ALPHANUMERIC = "a-zA-Z0-9ａ-ｚＡ-Ｚ０-９";
    private static final String CODE_CHARACTERS = CODE_ALPHANUMERIC + "_＿\\-－";
    private static final String CODE_PERIOD = "[.．]";
    private static final Pattern IDENTIFIER = Pattern.compile(JAVA_START
            + "[a-z]+(?:[-_][a-z]+)*[-_]?\\d[a-z0-9]*(?:[._-][a-z0-9]+)*" + JAVA_END,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPLICIT_CODE = Pattern.compile("p\\d+|v\\d+\\.[a-z0-9._-]+|.*[-_]\\d.*");
    private static final Pattern DOCUMENT_EXTENSION = Pattern.compile("\\.(?:md|txt|docx|pdf)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final String REGEX_META = "\\.^$|?*+()[]{}";

    record Range(int start, int end) {}

    static TextSearch exact(String phrase) {
        String code = asciiWidth(phrase);
        if (IDENTIFIER.matcher(code).matches()) {
            String literal = codePattern(code);
            String preview = "(?<![" + CODE_CHARACTERS + "])" + literal
                    + "(?![" + CODE_CHARACTERS + "]|" + CODE_PERIOD + "[" + CODE_ALPHANUMERIC + "])";
            return new TextSearch(bounded(literal), Pattern.compile(preview));
        }
        // Match whitespace runs in both stores while keeping offsets into the unmodified passage.
        String literal = WHITESPACE.matcher(phrase).matches() ? escape(phrase)
                : Arrays.stream(WHITESPACE.split(phrase, -1)).map(TextSearch::escape)
                        .collect(Collectors.joining("\\s+"));
        return new TextSearch("(?i)" + literal,
                Pattern.compile(literal, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS));
    }

    static String canonicalCode(String text) {
        return asciiWidth(text).toLowerCase(Locale.ROOT);
    }

    static Set<String> identifiers(String text) {
        return IDENTIFIER.matcher(asciiWidth(text)).results().map(match -> match.group().toLowerCase(Locale.ROOT))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    static Set<String> explicitCodes(String text) {
        var codes = identifiers(text);
        codes.removeIf(code -> !EXPLICIT_CODE.matcher(code).matches());
        return codes;
    }

    static Set<String> titleCodes(String title) {
        String normalized = asciiWidth(title);
        var codes = explicitCodes(normalized);
        codes.addAll(explicitCodes(DOCUMENT_EXTENSION.matcher(normalized).replaceFirst("")));
        return codes;
    }

    static Set<String> passageCodes(String title, String section, String text) {
        var codes = explicitCodes(section + "\n" + text);
        codes.addAll(titleCodes(title));
        return codes;
    }

    static String keepContextCodes(String text, Set<String> activeCodes) {
        // Width conversion preserves UTF-16 positions. Copy retained text from the original string.
        var matches = IDENTIFIER.matcher(asciiWidth(text));
        var filtered = new StringBuilder();
        int offset = 0;
        while (matches.find()) {
            String code = matches.group().toLowerCase(Locale.ROOT);
            if (EXPLICIT_CODE.matcher(code).matches() && !activeCodes.contains(code)) {
                filtered.append(text, offset, matches.start()).append(' ');
                offset = matches.end();
            }
        }
        return offset == 0 ? text : filtered.append(text, offset, text.length()).toString();
    }

    static String anyCode(Collection<String> codes) {
        String alternatives = codes.stream().map(TextSearch::codePattern).collect(Collectors.joining("|"));
        return bounded("(?:" + alternatives + ")");
    }

    Range firstIn(String text) {
        var match = previewPattern.matcher(text);
        return match.find() ? new Range(match.start(), match.end()) : null;
    }

    private static String bounded(String pattern) {
        // Chroma's regex uses consuming boundaries. Java uses lookarounds to return highlight offsets.
        return "(?:^|[^" + CODE_CHARACTERS + "])" + pattern + "(?:$|" + CODE_PERIOD
                + "(?:$|[^" + CODE_ALPHANUMERIC + "])|[^" + CODE_CHARACTERS + ".．])";
    }

    private static String codePattern(String asciiCode) {
        var pattern = new StringBuilder(asciiCode.length() * 6);
        for (int index = 0; index < asciiCode.length(); index++) {
            char lower = Character.toLowerCase(asciiCode.charAt(index));
            pattern.append('[');
            if (lower == '-') pattern.append('\\');
            pattern.append(lower).append((char) (lower + WIDTH_OFFSET));
            if (lower >= 'a' && lower <= 'z') {
                char upper = Character.toUpperCase(lower);
                pattern.append(upper).append((char) (upper + WIDTH_OFFSET));
            }
            pattern.append(']');
        }
        return pattern.toString();
    }

    private static String asciiWidth(String text) {
        StringBuilder normalized = null;
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (character >= '！' && character <= '～') {
                if (normalized == null) normalized = new StringBuilder(text);
                normalized.setCharAt(index, (char) (character - WIDTH_OFFSET));
            }
        }
        return normalized == null ? text : normalized.toString();
    }

    private static String escape(String text) {
        var literal = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (REGEX_META.indexOf(character) >= 0) {
                literal.append('\\');
            }
            literal.append(character);
        }
        return literal.toString();
    }
}
