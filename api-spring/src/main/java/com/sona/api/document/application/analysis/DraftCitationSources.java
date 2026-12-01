package com.sona.api.document.application.analysis;

import com.sona.api.document.application.analysis.QuestionDraftOutput.Kind;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Quote;
import com.sona.api.document.application.analysis.QuestionDraftOutput.TermsEvidence;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class DraftCitationSources {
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
        var result = new LinkedHashMap<String, TermsSource>();
        int size = 0;
        int offset = 0;
        for (int page = 0; page < pages.size(); page++) {
            for (String line : pages.get(page).split("\n", -1)) {
                int rawStart = offset;
                int rawEnd = offset + line.length();
                offset = rawEnd + 1;
                String source = line.strip();
                if (PdfTextIndex.compact(source).length() < 12
                        || !NUMBER_WITH_UNIT.matcher(source).find()
                        || !policy.canCite(rawStart, rawEnd)) {
                    continue;
                }
                size += source.length() + 36;
                if (size > 26_000) {
                    return result;
                }
                var quote = new Quote(source, page + 1, page + 1);
                result.put("T" + (result.size() + 1), new TermsSource(quote, rawStart, rawEnd));
            }
        }
        return result;
    }

    private static Map<String, Quote> indexGuide(List<String> pages) {
        var result = new LinkedHashMap<String, Quote>();
        int length = 0;
        for (int page = 0; page < pages.size(); page++) {
            var lines = Arrays.asList(pages.get(page).split("\n", -1));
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
                length += excerpt.length() + 36;
                if (length > 24_000) {
                    return result;
                }
                result.put("G" + (result.size() + 1), new Quote(excerpt, page + 1, page + 1));
            }
        }
        return result;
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
