package io.knowledgebot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

final class CodeEvidence {
    private static final Pattern CLAUSE_END = Pattern.compile(
            "[。！？；;!?\\r\\n]+|\\.(?=\\s|$)|(?<!\\p{Nd})[,，]|[,，](?!\\p{Nd})");

    private CodeEvidence() {}

    static boolean conflicts(String answer, Set<String> requestedCodes, List<Answers.Source> sources) {
        if (requestedCodes.size() > 1 && TextSearch.explicitCodes(answer).isEmpty()) {
            // Without an identifier in the answer, numeric values cannot be assigned to the requested codes.
            return NumericEvidence.conflicts(answer, List.of());
        }
        Set<String> initial = requestedCodes.size() == 1 ? requestedCodes : Set.of();
        var claims = clauses(answer, initial);
        if (claims.isEmpty()) {
            return false;
        }
        var evidence = new HashMap<String, List<String>>();
        for (var source : sources) {
            var heading = TextSearch.explicitCodes(source.section());
            var context = heading.isEmpty() ? TextSearch.titleCodes(source.title()) : heading;
            for (var clause : clauses(source.excerpt(), context)) {
                for (String code : clause.codes()) {
                    evidence.computeIfAbsent(code, ignored -> new ArrayList<>()).add(clause.text());
                }
            }
        }
        for (var claim : claims) {
            for (String code : claim.codes()) {
                if (NumericEvidence.conflicts(claim.text(), evidence.getOrDefault(code, List.of()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<Clause> clauses(String text, Set<String> initial) {
        List<Clause> clauses = new ArrayList<>();
        Set<String> context = initial;
        for (String piece : CLAUSE_END.split(text)) {
            var named = TextSearch.explicitCodes(piece);
            if (!named.isEmpty()) {
                context = named;
            }
            if (!context.isEmpty() && !piece.isBlank()) {
                clauses.add(new Clause(context, piece));
            }
        }
        return clauses;
    }

    private record Clause(Set<String> codes, String text) {}
}
