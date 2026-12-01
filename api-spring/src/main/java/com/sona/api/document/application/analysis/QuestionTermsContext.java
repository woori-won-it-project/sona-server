package com.sona.api.document.application.analysis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class QuestionTermsContext {
    private static final int MAX_CONTEXT_CHARS = 48_000;
    private static final int MAX_KEYWORDS = 320;
    private static final Pattern WORD = Pattern.compile("\\p{L}{3,}");

    private QuestionTermsContext() {}

    static String select(List<String> termsPages, List<String> guidePages, List<String> searchTerms) {
        var keywords = new LinkedHashSet<String>();
        var hintText = String.join("\n", searchTerms) + "\n" + String.join("\n", guidePages);
        var words = WORD.matcher(hintText);
        while (keywords.size() < MAX_KEYWORDS && words.find()) {
            keywords.add(words.group());
        }
        var compactPages = termsPages.stream().map(PdfTextIndex::compact).toList();
        var scores = new int[termsPages.size()];
        for (String keyword : keywords) {
            var matches = new ArrayList<Integer>();
            for (int page = 0; page < scores.length; page++) {
                if (compactPages.get(page).contains(keyword)) {
                    matches.add(page);
                }
            }
            if (!matches.isEmpty()) {
                int weight = Math.min(8, scores.length / matches.size());
                matches.forEach(page -> scores[page] += weight);
            }
        }

        var rankedPages = new ArrayList<Integer>();
        for (int page = 0; page < scores.length; page++) {
            if (scores[page] > 0) {
                rankedPages.add(page);
            }
        }
        rankedPages.sort(Comparator.<Integer>comparingInt(page -> scores[page])
                .reversed()
                .thenComparingInt(page -> page));
        var selected = new TreeMap<Integer, String>();
        int chars = 0;
        for (int center : rankedPages) {
            var neighbors = new TreeMap<Integer, String>();
            for (int page = Math.max(0, center - 1); page <= Math.min(scores.length - 1, center + 1); page++) {
                if (!selected.containsKey(page) && !termsPages.get(page).isBlank()) {
                    neighbors.put(
                            page, "\n[TERMS PDF physical page " + (page + 1) + "]\n" + termsPages.get(page) + "\n");
                }
            }
            int added = neighbors.values().stream().mapToInt(String::length).sum();
            if (chars + added <= MAX_CONTEXT_CHARS) {
                selected.putAll(neighbors);
                chars += added;
            }
        }
        return String.join("", selected.values());
    }
}
