package io.knowledgebot;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

record TextSearch(String storagePattern, Pattern previewPattern) {
    private static final String ASCII_WORD = "[a-z0-9_-]";
    private static final String JAVA_START = "(?<!" + ASCII_WORD + ")";
    private static final String JAVA_END = "(?!" + ASCII_WORD + "|\\.[a-z0-9])";
    private static final Pattern IDENTIFIER = Pattern.compile(JAVA_START
            + "[a-z]+(?:[-_][a-z]+)*[-_]?\\d[a-z0-9]*(?:[._-][a-z0-9]+)*" + JAVA_END,
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPLICIT_CODE = Pattern.compile("p\\d+|v\\d+\\.[a-z0-9._-]+|.*[-_]\\d.*");
    private static final Pattern DOCUMENT_EXTENSION = Pattern.compile("\\.(?:md|txt|docx|pdf)$", Pattern.CASE_INSENSITIVE);
    private static final String REGEX_META = "\\.^$|?*+()[]{}";

    record Range(int start, int end) {}

    static TextSearch exact(String phrase) {
        boolean identifier = IDENTIFIER.matcher(phrase).matches();
        String literal = escape(phrase);
        String storage = identifier ? bounded(literal) : "(?i)" + literal;
        String preview = identifier ? JAVA_START + Pattern.quote(phrase) + JAVA_END : Pattern.quote(phrase);
        return new TextSearch(storage, Pattern.compile(preview, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
    }

    static Set<String> identifiers(String text) {
        return IDENTIFIER.matcher(text).results().map(match -> match.group().toLowerCase(Locale.ROOT))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    static Set<String> explicitCodes(String text) {
        var codes = identifiers(text);
        codes.removeIf(code -> !EXPLICIT_CODE.matcher(code).matches());
        return codes;
    }

    static Set<String> titleCodes(String title) {
        var codes = explicitCodes(title);
        codes.addAll(explicitCodes(DOCUMENT_EXTENSION.matcher(title).replaceFirst("")));
        return codes;
    }

    static Set<String> passageCodes(String title, String section, String text) {
        var codes = explicitCodes(section + "\n" + text);
        codes.addAll(titleCodes(title));
        return codes;
    }

    static String keepContextCodes(String text, Set<String> activeCodes) {
        return IDENTIFIER.matcher(text).replaceAll(match -> {
            String original = match.group();
            String code = original.toLowerCase(Locale.ROOT);
            return EXPLICIT_CODE.matcher(code).matches() && !activeCodes.contains(code)
                    ? " " : Matcher.quoteReplacement(original);
        });
    }

    static String anyCode(Collection<String> codes) {
        String alternatives = codes.stream().map(TextSearch::escape).collect(Collectors.joining("|"));
        return bounded("(?:" + alternatives + ")");
    }

    Range firstIn(String text) {
        var match = previewPattern.matcher(text);
        return match.find() ? new Range(match.start(), match.end()) : null;
    }

    private static String bounded(String pattern) {
        // Chroma's regex uses consuming boundaries. Java uses lookarounds to return highlight offsets.
        return "(?i)(?:^|[^a-z0-9_-])" + pattern + "(?:$|\\.(?:$|[^a-z0-9])|[^.a-z0-9_-])";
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
