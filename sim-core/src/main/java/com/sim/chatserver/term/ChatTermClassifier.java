package com.sim.chatserver.term;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public final class ChatTermClassifier {
    private final List<TermDefinition> terms = new ArrayList<>();
    private final List<Pattern> patterns = new ArrayList<>();

    public ChatTermClassifier(List<TermDefinition> definitions) {
        for (TermDefinition term : definitions) {
            if (term != null && !term.isSystemFlag()) {
                terms.add(term);
                patterns.add(TermMatcher.buildStrictPattern(term));
            }
        }
    }

    public String classify(String prompt) { return resolve(prompt, terms, patterns); }

    public static String resolve(String prompt, List<TermDefinition> terms, List<Pattern> patterns) {
        String text = TextSanitizer.sanitizeForMatching(prompt);
        String selected = TermsStore.OTHER_PARASOFT_LABEL;
        int earliest = Integer.MAX_VALUE;
        for (int index = 0; index < patterns.size(); index++) {
            Pattern pattern = patterns.get(index);
            if (pattern == null) continue;
            var matcher = pattern.matcher(text);
            if (matcher.find() && matcher.start() < earliest) {
                earliest = matcher.start();
                selected = terms.get(index).getName();
                if (earliest == 0) break;
            }
        }
        return selected;
    }
}