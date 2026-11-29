package com.sona.api.document.application.analysis;

import com.sona.api.document.application.analysis.ClauseCandidates.Candidate;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class PdfClauseVerifier {
    private static final Pattern NUMBER =
            Pattern.compile("^(?:제[0-9]+조(?:의[0-9]+)?|Article[0-9]+(?:-[0-9]+)?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SECTION =
            Pattern.compile("^(?:제[0-9]+[편장절관]|(?:Chapter|Part|Section)[0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BRACKETED_TITLE = Pattern.compile("^(?:\\([^)]+\\)|\\[[^]]+]|（[^）]+）)");

    private final PdfTextIndex index;
    private final TreeMap<Integer, String> headings = new TreeMap<>();

    PdfClauseVerifier(List<String> pages) {
        index = new PdfTextIndex(pages);
        int offset = 0;
        for (String line : index.original().split("\n", -1)) {
            String heading = PdfTextIndex.compact(line);
            if (NUMBER.matcher(heading).find() || SECTION.matcher(heading).find()) {
                headings.put(index.offsetAt(offset), heading);
            }
            offset += line.length() + 1;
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
        Integer nextHeading = headings.higherKey(match.start());
        int expectedEnd = nextHeading == null ? index.length() : nextHeading;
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
                visibleEnd == expectedEnd);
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
            boolean complete) {}
}
