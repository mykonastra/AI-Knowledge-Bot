package io.knowledgebot;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

record QuestionContext(String question, List<String> previousQuestions, String retrievalText, Set<String> requiredCodes) {
    static QuestionContext from(String question, List<String> previousQuestions) {
        Set<String> codes = findCodes(question, previousQuestions);
        if (previousQuestions.isEmpty()) {
            return new QuestionContext(question, previousQuestions, question, codes);
        }
        String context = previousQuestions.stream().map(previous -> TextSearch.keepContextCodes(previous, codes))
                .collect(Collectors.joining("\n"));
        return new QuestionContext(question, previousQuestions, question + "\n" + context, codes);
    }

    private static Set<String> findCodes(String question, List<String> previousQuestions) {
        var current = TextSearch.explicitCodes(question);
        if (!current.isEmpty()) {
            return current;
        }
        for (String previous : previousQuestions.reversed()) {
            var codes = TextSearch.explicitCodes(previous);
            if (!codes.isEmpty()) {
                return codes;
            }
        }
        return current;
    }
}
