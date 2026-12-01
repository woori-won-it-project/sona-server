package com.sona.api.document.application.analysis;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiPredicate;

final class PdfTextIndex {
    private final String original;
    private final String compact;
    private final int[] rawOffsets;
    private final int[] pageOffsets;

    PdfTextIndex(List<String> pages) {
        original = String.join("\n", pages);
        rawOffsets = new int[original.length()];
        pageOffsets = new int[pages.size() + 1];
        var indexed = new StringBuilder();
        int offset = 0;
        for (int page = 0; page < pages.size(); page++) {
            String text = pages.get(page);
            for (int i = 0; i < text.length(); i++) {
                char character = text.charAt(i);
                if (!isSpace(character)) {
                    rawOffsets[indexed.length()] = offset + i;
                    indexed.append(character);
                }
            }
            offset += text.length() + 1;
            pageOffsets[page + 1] = indexed.length();
        }
        compact = indexed.toString();
    }

    Match find(String quote, int firstPage, int lastPage, BiPredicate<Integer, Integer> acceptsRange) {
        if (quote.isEmpty()) {
            throw invalid();
        }
        int match = -1;
        for (int start = compact.indexOf(quote, pageOffsets[firstPage - 1]);
                start >= 0 && start < pageOffsets[firstPage];
                start = compact.indexOf(quote, start + 1)) {
            int end = start + quote.length();
            if (end <= pageOffsets[lastPage - 1] || end > pageOffsets[lastPage] || !acceptsRange.test(start, end)) {
                continue;
            }
            if (match != -1) {
                throw invalid();
            }
            match = start;
        }
        if (match == -1) {
            throw invalid();
        }
        return match(match, match + quote.length());
    }

    Match locate(String text, int firstPage, int lastPage, BiPredicate<Integer, Integer> withinScope) {
        String quote = compact(text);
        var range = eligibleRange(quote, withinScope);
        try {
            return find(quote, firstPage, lastPage, range);
        } catch (BusinessException failure) {
            if (quote.length() < 12) {
                throw failure;
            }
            return findUniqueInDocument(quote, range);
        }
    }

    Match locateUnique(String text, BiPredicate<Integer, Integer> withinScope) {
        String quote = compact(text);
        if (quote.length() < 12) {
            throw invalid();
        }
        return findUniqueInDocument(quote, eligibleRange(quote, withinScope));
    }

    private BiPredicate<Integer, Integer> eligibleRange(String quote, BiPredicate<Integer, Integer> withinScope) {
        return (start, end) -> withinScope.test(start, end)
                && (coversWholeLines(start, end) || (quote.length() >= 12 && coversWholeTokens(start, end)));
    }

    private Match findUniqueInDocument(String quote, BiPredicate<Integer, Integer> acceptsRange) {
        if (quote.isEmpty()) {
            throw invalid();
        }
        int found = -1;
        for (int start = compact.indexOf(quote); start >= 0; start = compact.indexOf(quote, start + 1)) {
            if (!acceptsRange.test(start, start + quote.length())) {
                continue;
            }
            if (found >= 0) {
                throw invalid();
            }
            found = start;
        }
        if (found < 0) {
            throw invalid();
        }
        return match(found, found + quote.length());
    }

    private Match match(int start, int end) {
        return new Match(start, end, original.substring(rawOffsets[start], rawOffsets[end - 1] + 1));
    }

    int pageAt(int compactOffset) {
        for (int page = 1; page < pageOffsets.length; page++) {
            if (compactOffset < pageOffsets[page]) {
                return page;
            }
        }
        throw invalid();
    }

    boolean coversWholeTokens(int start, int end) {
        int first = rawOffsets[start];
        int last = rawOffsets[end - 1];
        return (first == 0
                        || !Character.isLetterOrDigit(original.charAt(first - 1))
                        || !Character.isLetterOrDigit(original.charAt(first)))
                && (last == original.length() - 1
                        || !Character.isLetterOrDigit(original.charAt(last + 1))
                        || !Character.isLetterOrDigit(original.charAt(last)));
    }

    Match sourceLines(int rawStart, int rawEnd) {
        int start = offsetAt(rawStart);
        int end = offsetAt(rawEnd);
        if (start >= end || !coversWholeLines(start, end)) {
            throw invalid();
        }
        return match(start, end);
    }

    Match containingLines(Match excerpt) {
        int start = original.lastIndexOf('\n', rawOffsets[excerpt.start()] - 1) + 1;
        int end = original.indexOf('\n', rawOffsets[excerpt.end() - 1] + 1);
        if (end < 0) {
            end = original.length();
        }
        return match(offsetAt(start), offsetAt(end));
    }

    String original() {
        return original;
    }

    int offsetAt(int rawOffset) {
        int found = Arrays.binarySearch(rawOffsets, 0, compact.length(), rawOffset);
        return found < 0 ? -found - 1 : found;
    }

    int pageEnd(int oneBasedPage) {
        return pageOffsets[oneBasedPage];
    }

    boolean coversWholeLines(int start, int end) {
        return onlySpaceThroughLineEnd(rawOffsets[start] - 1, -1)
                && onlySpaceThroughLineEnd(rawOffsets[end - 1] + 1, 1);
    }

    private boolean onlySpaceThroughLineEnd(int offset, int step) {
        for (int i = offset; i >= 0 && i < original.length(); i += step) {
            char character = original.charAt(i);
            if (character == '\n' || character == '\r') {
                return true;
            }
            if (!isSpace(character)) {
                return false;
            }
        }
        return true;
    }

    static String compact(String text) {
        var result = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            if (!isSpace(character)) {
                result.append(character);
            }
        }
        return result.toString();
    }

    private static boolean isSpace(char character) {
        return Character.isWhitespace(character) || Character.isSpaceChar(character);
    }

    private BusinessException invalid() {
        return new BusinessException(ErrorCode.AI_CALL_FAILED);
    }

    record Match(int start, int end, String text) {}
}
