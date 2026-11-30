package com.sona.api.document.application.analysis;

import static com.sona.api.document.application.analysis.PdfTextIndex.compact;

import com.sona.api.document.application.analysis.PdfTextIndex.Match;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Kind;
import com.sona.api.document.application.analysis.QuestionDraftOutput.Quote;
import com.sona.api.document.application.analysis.QuestionDraftOutput.TermsEvidence;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.List;
import java.util.Map;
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
    private static final Pattern TITLE =
            Pattern.compile("^(?:\\((?:[^()]|\\([^()]*\\))*\\)|\\[[^]]+\\]|（[^）]+）|【[^】]+】|「[^」]+」|『[^』]+』)");
    private static final Pattern CONTENTS_PAGE = Pattern.compile("(?:\\.{3,}|…+|·{3,})\\d+$");
    private static final Pattern KOREAN_REFERENCE =
            Pattern.compile("^제\\d+조(?:의\\d+)?(?:\\((?:[^()]|\\([^()]*\\))*\\)|（[^）]*）|【[^】]*】|\\[[^]]*\\])?"
                    + "(?:에(?:따라|따른|의하여|의한)|에서(?:정한|규정한)|의규정에따라)");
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
        Match match = findInSource(evidence);
        Match original = index.containingLines(match);
        if (!withinArticle(evidence.kind(), original.start(), original.end())) {
            throw rejected("TERMS_EXCERPT_CROSSES_CLAUSE");
        }
        var article = headings.floorEntry(original.start());
        int articleStart = article.getKey();
        var heading = article.getValue();
        String paragraph = sourceMarker(paragraphs, articleStart, original.start(), original.end());
        var paragraphStart = paragraphs.floorKey(original.start());
        int subparagraphStart = paragraphStart == null ? articleStart : Math.max(articleStart, paragraphStart);
        String subparagraph = sourceMarker(subparagraphs, subparagraphStart, original.start(), original.end());

        return new TermsEvidence(
                heading.number(),
                heading.title().isBlank() ? null : heading.title(),
                paragraph,
                subparagraph,
                evidence.kind(),
                verifiedSourceQuote(pages, index, quote, original));
    }

    private Match findInSource(TermsEvidence evidence) {
        Quote quote = evidence.quote();
        try {
            return index.locate(
                    quote.text(),
                    quote.startPage(),
                    quote.endPage(),
                    (start, end) -> withinArticle(evidence.kind(), start, end)
                            && headings.floorEntry(start).getValue().number().equals(compact(evidence.number())));
        } catch (BusinessException mismatch) {
            try {
                // Override a model-supplied clause number only when the excerpt has one source location.
                return index.locateUnique(quote.text(), (start, end) -> withinArticle(evidence.kind(), start, end));
            } catch (BusinessException unverified) {
                throw rejected("TERMS_QUOTE_OR_SOURCE_CLAUSE_UNVERIFIED");
            }
        }
    }

    private String sourceMarker(NavigableMap<Integer, String> markers, int scopeStart, int start, int end) {
        var active = markers.floorEntry(start);
        Integer following = markers.higherKey(start);
        return active != null && active.getKey() >= scopeStart && (following == null || end <= following)
                ? active.getValue()
                : null;
    }

    private BusinessException rejected(String reason) {
        return new BusinessException(ErrorCode.AI_CALL_FAILED, Map.of("reason", reason));
    }

    static Quote verifiedSourceQuote(List<String> pages, PdfTextIndex index, Quote reported, Match match) {
        int firstPage = index.pageAt(match.start());
        int lastPage = index.pageAt(match.end() - 1);
        var actual = new Quote(match.text(), firstPage, lastPage, reported.printedPageLabel());
        try {
            return verifiedQuote(pages, actual, match);
        } catch (BusinessException rejectedLabel) {
            return new Quote(match.text(), firstPage, lastPage, null);
        }
    }

    static Quote verifiedQuote(List<String> pages, Quote quote, Match match) {
        String printed = quote.printedPageLabel();
        if (printed != null) {
            var lines = pages.get(quote.startPage() - 1).strip().lines().toList();
            String label = compact(printed);
            if (lines.isEmpty()
                    || (!pageLabelMatches(lines.getFirst(), label) && !pageLabelMatches(lines.getLast(), label))) {
                throw AnalysisJson.invalid();
            }
        }
        return new Quote(match.text(), quote.startPage(), quote.endPage(), printed);
    }

    private static boolean pageLabelMatches(String line, String label) {
        String normalized = compact(line);
        return normalized.equals(label) || normalized.equals("-" + label + "-");
    }

    private boolean withinArticle(Kind kind, int start, int end) {
        var article = headings.floorEntry(start);
        if (article == null || article.getValue() == null || article.getValue().appendix() != (kind == Kind.APPENDIX)) {
            return false;
        }
        Integer next = headings.higherKey(article.getKey());
        return next == null || end <= next;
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
            return wrapped.substring(1, wrapped.length() - 1).strip();
        }
        return remainder.strip();
    }

    private void addMarker(Pattern pattern, NavigableMap<Integer, String> markers, String line, int location) {
        var matcher = pattern.matcher(line);
        if (matcher.find()) {
            markers.put(location, compact(matcher.group(1)));
        }
    }

    private record Heading(String number, String title, boolean appendix) {}
}
