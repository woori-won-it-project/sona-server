package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.AnalysisJson.invalid;
import static com.sona.api.document.application.analysis.PdfTextIndex.compact;

import com.sona.api.document.application.analysis.PdfTextIndex.Match;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Kind;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Quote;
import com.sona.api.document.application.analysis.QuestionDraftOutput.TermsEvidence;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class PolicyEvidenceVerifier {
    private static final Pattern ARTICLE = Pattern.compile(
            "^(제\\s*\\d+\\s*조(?:\\s*의\\s*\\d+)?|Article\\s+\\d+(?:-\\d+)?)\\s*(.*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern APPENDIX =
            Pattern.compile("^[\\[【<]?(별표\\s*\\d+|Appendix\\s+[A-Z0-9]+)[\\]】>]?\\s*(.*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SECTION =
            Pattern.compile("^(?:제\\s*\\d+\\s*[편장절관]|(?:Chapter|Part|Section)\\s+\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE = Pattern.compile("^(?:\\(([^)]+)\\)|\\[([^]]+)]|（([^）]+)）)");
    private static final Pattern CONTENTS_PAGE = Pattern.compile("(?:\\.{3,}|…+|·{3,})\\d+$");
    private static final Pattern KOREAN_REFERENCE =
            Pattern.compile("^제\\d+조(?:의\\d+)?(?:에(?:따라|따른|의하여|의한)|에서(?:정한|규정한)|의규정에따라)");
    private static final Pattern PARAGRAPH = Pattern.compile("^([①-⑳]|제\\s*\\d+\\s*항)(?=\\s|[가-힣]|$)");
    private static final Pattern SUBPARAGRAPH = Pattern.compile("^(\\d+[.)]|제\\s*\\d+\\s*호)(?=\\s|[가-힣]|$)");

    private final PdfTextIndex index;
    private final List<String> pages;
    private final NavigableMap<Integer, Heading> headings = new TreeMap<>();
    private final NavigableMap<Integer, String> paragraphs = new TreeMap<>();
    private final NavigableMap<Integer, String> subparagraphs = new TreeMap<>();

    PolicyEvidenceVerifier(List<String> pages) {
        this.pages = List.copyOf(pages);
        index = new PdfTextIndex(pages);
        int offset = 0;
        for (String line : index.original().split("\n", -1)) {
            String stripped = line.strip();
            if (!stripped.isEmpty()) {
                int location = index.offsetAt(offset);
                addHeading(stripped, location);
                addMarker(PARAGRAPH, paragraphs, stripped, location);
                addMarker(SUBPARAGRAPH, subparagraphs, stripped, location);
            }
            offset += line.length() + 1;
        }
    }

    TermsEvidence verify(TermsEvidence evidence) {
        Quote quote = evidence.quote();
        var match = index.find(
                compact(quote.text()),
                quote.startPage(),
                quote.endPage(),
                (start, end) -> index.coversWholeLines(start, end) && matchesScope(evidence, start, end));
        return new TermsEvidence(
                evidence.number(),
                evidence.title(),
                evidence.paragraph(),
                evidence.subparagraph(),
                evidence.kind(),
                verifiedQuote(pages, quote, match));
    }

    static Quote verifiedQuote(List<String> pages, Quote quote, Match match) {
        String printed = quote.printedPageLabel();
        if (printed != null) {
            var lines = pages.get(quote.startPage() - 1).strip().lines().toList();
            String label = compact(printed);
            if (lines.isEmpty()
                    || (!pageLabelMatches(lines.getFirst(), label) && !pageLabelMatches(lines.getLast(), label))) {
                throw invalid();
            }
        }
        return new Quote(match.text(), quote.startPage(), quote.endPage(), printed);
    }

    private static boolean pageLabelMatches(String line, String label) {
        String normalized = compact(line);
        return normalized.equals(label) || normalized.equals("-" + label + "-");
    }

    private boolean matchesScope(TermsEvidence evidence, int start, int end) {
        var entry = headings.floorEntry(start);
        if (entry == null || entry.getValue() == null) {
            return false;
        }
        Heading heading = entry.getValue();
        Integer next = headings.higherKey(entry.getKey());
        String title = evidence.title() == null ? "" : compact(evidence.title());
        if ((next != null && end > next)
                || !heading.number().equals(compact(evidence.number()))
                || !heading.title().equals(title)
                || heading.appendix() != (evidence.kind() == Kind.APPENDIX)) {
            return false;
        }
        var activeParagraph = paragraphs.floorEntry(start);
        Integer nextParagraph = paragraphs.higherKey(start);
        int subparagraphStart =
                activeParagraph == null ? entry.getKey() : Math.max(entry.getKey(), activeParagraph.getKey());
        return matchesMarker(paragraphs, evidence.paragraph(), entry.getKey(), start, end)
                && (evidence.subparagraph() == null || nextParagraph == null || end <= nextParagraph)
                && matchesMarker(subparagraphs, evidence.subparagraph(), subparagraphStart, start, end);
    }

    private boolean matchesMarker(
            NavigableMap<Integer, String> markers, String label, int heading, int start, int end) {
        if (label == null) {
            return true;
        }
        var before = markers.floorEntry(start);
        Integer after = markers.higherKey(start);
        return before != null
                && before.getKey() >= heading
                && before.getValue().equals(compact(label))
                && (after == null || end <= after);
    }

    private void addHeading(String line, int location) {
        String normalized = compact(line);
        if (CONTENTS_PAGE.matcher(normalized).find()
                || KOREAN_REFERENCE.matcher(normalized).find()) {
            return;
        }
        var article = ARTICLE.matcher(line);
        var appendix = APPENDIX.matcher(line);
        if (article.matches()) {
            headings.put(location, new Heading(compact(article.group(1)), title(article.group(2)), false));
        } else if (appendix.matches()) {
            headings.put(location, new Heading(compact(appendix.group(1)), title(appendix.group(2)), true));
        } else if (SECTION.matcher(line).find()) {
            headings.put(location, null);
        }
    }

    private String title(String remainder) {
        var bracket = TITLE.matcher(remainder);
        if (bracket.find()) {
            String wrapped = bracket.group();
            return compact(wrapped.substring(1, wrapped.length() - 1));
        }
        return compact(remainder);
    }

    private void addMarker(Pattern pattern, NavigableMap<Integer, String> markers, String line, int location) {
        var matcher = pattern.matcher(line);
        if (matcher.find()) {
            markers.put(location, compact(matcher.group(1)));
        }
    }

    private record Heading(String number, String title, boolean appendix) {}
}
