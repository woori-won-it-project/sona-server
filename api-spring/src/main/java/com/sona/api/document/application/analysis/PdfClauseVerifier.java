package com.sona.api.document.application.analysis;

import com.sona.api.document.application.analysis.ClauseCandidates.Candidate;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.Collection;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class PdfClauseVerifier {
    private static final Pattern NUMBER =
            Pattern.compile("^(?:제[0-9]+조(?:의[0-9]+)?|Article[0-9]+(?:-[0-9]+)?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SECTION =
            Pattern.compile("^(?:제[0-9]+[편장절관]|(?:Chapter|Part|Section)[0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BRACKETED_TITLE = Pattern.compile("^(?:\\([^)]+\\)|\\[[^]]+]|（[^）]+）)");
    private static final Pattern CONTENTS_PAGE = Pattern.compile("(?:\\.{3,}|…+|·{3,})[0-9]+$");
    private static final Pattern KOREAN_REFERENCE =
            Pattern.compile("^제[0-9]+조(?:의[0-9]+)?(?:에(?:따라|따른|의하여|의한)|에서(?:정한|규정한)|의규정에따라)");

    private final PdfTextIndex index;
    private final TreeMap<Integer, String> headings = new TreeMap<>();

    PdfClauseVerifier(List<String> pages) {
        index = new PdfTextIndex(pages);
        int offset = 0;
        for (String line : index.original().split("\n", -1)) {
            String heading = PdfTextIndex.compact(line);
            if (isHeading(heading)) {
                headings.put(index.offsetAt(offset), heading);
            }
            offset += line.length() + 1;
        }
    }

    private boolean isHeading(String heading) {
        return (NUMBER.matcher(heading).find() || SECTION.matcher(heading).find())
                && !CONTENTS_PAGE.matcher(heading).find()
                && !KOREAN_REFERENCE.matcher(heading).find();
    }

    void requireCoverage(Collection<Integer> verifiedStarts) {
        for (var entry : headings.entrySet()) {
            int start = entry.getKey();
            String heading = entry.getValue();
            var number = NUMBER.matcher(heading);
            if (!number.find() || verifiedStarts.contains(start)) {
                continue;
            }
            String remainder = heading.substring(number.end());
            // Require separate body text and a standalone number or bracketed heading. Unbracketed
            // titles, references and table-of-contents lines can be indistinguishable in flattened text.
            if ((remainder.isEmpty() || BRACKETED_TITLE.matcher(remainder).matches())
                    && index.hasLetters(start + heading.length(), clauseEnd(start))) {
                throw new BusinessException(ErrorCode.AI_CALL_FAILED);
            }
        }
    }

    Span verify(Candidate candidate, AnalysisPdf.Window window) {
        String number = PdfTextIndex.compact(candidate.number());
        String title = candidate.title() == null ? null : PdfTextIndex.compact(candidate.title());
        String quote = PdfTextIndex.compact(candidate.text());
        int first = window.originalPage(candidate.startPage());
        int last = window.originalPage(candidate.endPage());
        var match = index.find(
                quote, first, last, (start, end) -> headingMatches(headings.get(start), quote, number, title));
        int expectedEnd = clauseEnd(match.start());
        int visibleEnd = Math.min(expectedEnd, index.pageEnd(window.last()));
        if (match.end() != visibleEnd) {
            throw new BusinessException(ErrorCode.AI_CALL_FAILED);
        }
        return new Span(
                candidate.number(),
                candidate.title(),
                match.text(),
                first,
                last,
                match.start(),
                match.end(),
                expectedEnd);
    }

    boolean canCompleteIn(Span span, AnalysisPdf.Window window) {
        return span.expectedEnd() <= index.pageEnd(window.last());
    }

    private int clauseEnd(int start) {
        Integer nextHeading = headings.higherKey(start);
        return nextHeading == null ? index.length() : nextHeading;
    }

    private boolean headingMatches(String heading, String quote, String number, String title) {
        if (heading == null) {
            return false;
        }
        var prefix = NUMBER.matcher(heading);
        if (!prefix.find() || !prefix.group().equals(number)) {
            return false;
        }
        String remainder = heading.substring(prefix.end());
        var bracketedTitle = BRACKETED_TITLE.matcher(remainder);
        if (bracketedTitle.find()) {
            String writtenTitle = bracketedTitle.group();
            return writtenTitle.substring(1, writtenTitle.length() - 1).equals(title)
                    && quote.startsWith(number + writtenTitle);
        }
        return (remainder.isEmpty() ? title == null : remainder.equals(title)) && quote.startsWith(heading);
    }

    record Span(
            String number,
            String title,
            String text,
            int firstPage,
            int lastPage,
            int start,
            int end,
            int expectedEnd) {
        boolean complete() {
            return end == expectedEnd;
        }
    }
}
