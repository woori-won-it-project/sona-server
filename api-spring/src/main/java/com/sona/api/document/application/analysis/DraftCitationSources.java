package com.sona.api.document.application.analysis;

import com.sona.api.document.application.analysis.QuestionDraftOutput.Kind;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Quote;
import com.sona.api.document.application.analysis.QuestionDraftOutput.TermsEvidence;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

final class DraftCitationSources {
    private static final int MAX_CONTEXT_LENGTH = 480;
    private static final int CATALOG_ENTRY_OVERHEAD = 36;
    private static final Pattern NUMBER_WITH_UNIT = Pattern.compile("\\d+\\s*(?:영업일|일|년|개월|회|세|퍼센트|%|만원|원)");
    private final List<String> termsPages;
    private final List<String> guidePages;
    private final PolicyEvidenceVerifier policy;
    private final Map<String, TermsSource> terms;
    private final Map<String, Quote> guide;

    DraftCitationSources(List<String> termsPages, List<String> guidePages) {
        this.termsPages = termsPages;
        this.guidePages = guidePages;
        policy = new PolicyEvidenceVerifier(termsPages);
        terms = indexTerms(termsPages);
        guide = indexGuide(this.guidePages);
    }

    List<String> termsPages() {
        return termsPages;
    }

    List<String> guidePages() {
        return guidePages;
    }

    String catalog() {
        var text = new StringBuilder("\n\nExact citation catalog (physical PDF pages):\n");
        text.append("TERMS\n");
        terms.forEach((id, source) -> append(text, id, source.quote()));
        text.append("PRODUCT_GUIDE\n");
        guide.forEach((id, quote) -> append(text, id, quote));
        return text.toString();
    }

    Quote guideQuote(String id) {
        return resolve(id, guide);
    }

    TermsEvidence termsEvidence(String id, Kind kind) {
        var source = resolve(id, terms);
        return policy.verifyCitation(kind, source.rawStart(), source.rawEnd());
    }

    private static <T> T resolve(String id, Map<String, T> catalog) {
        var stored = catalog.get(id);
        if (stored == null) {
            throw AnalysisJson.invalid();
        }
        return stored;
    }

    private Map<String, TermsSource> indexTerms(List<String> pages) {
        var candidates = new ArrayList<List<TermsSource>>();
        int offset = 0;
        for (int page = 0; page < pages.size(); page++) {
            String text = pages.get(page);
            var lines = text.split("\n", -1);
            int[] starts = new int[lines.length];
            for (int i = 1; i < lines.length; i++) {
                starts[i] = starts[i - 1] + lines[i - 1].length() + 1;
            }
            var numeric = new LinkedHashSet<TermsSource>();
            var supporting = new ArrayList<TermsSource>();
            for (int i = 0; i < lines.length; i++) {
                int start = starts[i];
                int end = start + lines[i].length();
                if (!policy.canCite(offset + start, offset + end)) {
                    continue;
                }
                boolean hasNumber = NUMBER_WITH_UNIT.matcher(lines[i]).find();
                if (hasNumber
                        && i > 0
                        && end - starts[i - 1] <= MAX_CONTEXT_LENGTH
                        && policy.canPrependContext(offset + starts[i - 1], offset + end)) {
                    start = starts[i - 1];
                }
                if (hasNumber && i + 1 < lines.length) {
                    int followingEnd = starts[i + 1] + lines[i + 1].length();
                    if (followingEnd - start <= MAX_CONTEXT_LENGTH
                            && policy.canCite(offset + start, offset + followingEnd)) {
                        end = followingEnd;
                    }
                }
                String source = text.substring(start, end).strip();
                if (PdfTextIndex.compact(source).length() < 12) {
                    continue;
                }
                var excerpt = new TermsSource(new Quote(source, page + 1, page + 1), offset + start, offset + end);
                if (hasNumber) {
                    numeric.add(excerpt);
                } else {
                    supporting.add(excerpt);
                }
            }
            numeric.addAll(supporting);
            if (!numeric.isEmpty()) {
                candidates.add(List.copyOf(numeric));
            }
            offset += text.length() + 1;
        }
        return catalogEntries(candidates, "T", 26_000, TermsSource::quote);
    }

    private static Map<String, Quote> indexGuide(List<String> pages) {
        var candidates = new ArrayList<List<Quote>>();
        for (int page = 0; page < pages.size(); page++) {
            var lines = List.of(pages.get(page).split("\n", -1));
            var excerpts = new ArrayList<Quote>();
            // Keep neighboring PDFBox lines together so a table label and its number can be cited as one excerpt.
            for (int first = 0; first < lines.size(); first += 2) {
                if (first > 0 && first == lines.size() - 1) {
                    break;
                }
                int end = Math.min(lines.size(), first + 3);
                String excerpt = String.join("\n", lines.subList(first, end)).strip();
                if (excerpt.isBlank()) {
                    continue;
                }
                excerpts.add(new Quote(excerpt, page + 1, page + 1));
            }
            if (!excerpts.isEmpty()) {
                candidates.add(excerpts);
            }
        }
        return catalogEntries(candidates, "G", 24_000, Function.identity());
    }

    private static <T> Map<String, T> catalogEntries(
            List<List<T>> pages, String prefix, int budget, Function<T, Quote> quote) {
        var result = new LinkedHashMap<String, T>();
        long firstPass = pages.stream()
                .mapToLong(page -> entryCost(quote.apply(page.getFirst())))
                .sum();
        // If even one excerpt per page cannot fit, sample pages across the document first.
        int step = Math.clamp(Math.ceilDiv(firstPass, budget), 1, Math.max(1, pages.size()));
        int depth = pages.stream().mapToInt(List::size).max().orElse(0);
        for (int row = 0; row < depth && budget > CATALOG_ENTRY_OVERHEAD; row++) {
            for (int group = 0; group < step; group++) {
                for (int page = group; page < pages.size(); page += step) {
                    var entries = pages.get(page);
                    if (row >= entries.size()) {
                        continue;
                    }
                    var entry = entries.get(row);
                    int cost = entryCost(quote.apply(entry));
                    if (cost <= budget) {
                        result.put(prefix + (result.size() + 1), entry);
                        budget -= cost;
                    }
                }
            }
        }
        return result;
    }

    private static int entryCost(Quote quote) {
        return quote.text().length() + CATALOG_ENTRY_OVERHEAD;
    }

    private static void append(StringBuilder text, String id, Quote quote) {
        text.append(id)
                .append(" [PDF page ")
                .append(quote.startPage())
                .append("] ")
                .append(quote.text())
                .append('\n');
    }

    private record TermsSource(Quote quote, int rawStart, int rawEnd) {}
}
