package com.sona.api.document.application.analysis;

import com.sona.api.document.application.analysis.QuestionDraftOutput.Quote;
import com.sona.api.document.application.analysis.QuestionDraftOutput.TermsEvidence;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class DraftCitationSources {
    private static final Pattern NUMBER_WITH_UNIT = Pattern.compile("\\d+\\s*(?:영업일|일|년|개월|회|세|퍼센트|%|만원|원)");
    private static final Pattern CITATION_ID = Pattern.compile("[TG]\\d+");
    private final List<String> termsPages;
    private final List<String> guidePages;
    private final Map<String, Quote> terms;
    private final Map<String, Quote> guide;

    DraftCitationSources(List<String> termsPages, List<String> guidePages) {
        this.termsPages = termsPages;
        this.guidePages = guidePages;
        terms = index(this.termsPages, "T", 26_000);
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
        append(text, "TERMS", terms);
        append(text, "PRODUCT_GUIDE", guide);
        return text.toString();
    }

    Quote guideQuote(Quote quote) {
        return resolve(quote, guide);
    }

    TermsEvidence termsEvidence(TermsEvidence evidence) {
        var quote = resolve(evidence.quote(), terms);
        return new TermsEvidence(
                evidence.number(),
                evidence.title(),
                evidence.paragraph(),
                evidence.subparagraph(),
                evidence.kind(),
                quote);
    }

    private static Quote resolve(Quote quote, Map<String, Quote> catalog) {
        if (!CITATION_ID.matcher(quote.text()).matches()) {
            return quote;
        }
        var stored = catalog.get(quote.text());
        if (stored == null) {
            throw AnalysisJson.invalid();
        }
        return stored;
    }

    private static Map<String, Quote> index(List<String> pages, String prefix, int limit) {
        var result = new LinkedHashMap<String, Quote>();
        int size = 0;
        for (int page = 0; page < pages.size(); page++) {
            for (String line : pages.get(page).split("\\R")) {
                String source = line.strip();
                if (PdfTextIndex.compact(source).length() < 12
                        || !NUMBER_WITH_UNIT.matcher(source).find()) {
                    continue;
                }
                size += source.length() + 36;
                if (size > limit) {
                    return result;
                }
                result.put(prefix + (result.size() + 1), new Quote(source, page + 1, page + 1));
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

    private static void append(StringBuilder text, String title, Map<String, Quote> catalog) {
        text.append(title).append('\n');
        catalog.forEach((id, quote) -> text.append(id)
                .append(" [PDF page ")
                .append(quote.startPage())
                .append("] ")
                .append(quote.text())
                .append('\n'));
    }
}
