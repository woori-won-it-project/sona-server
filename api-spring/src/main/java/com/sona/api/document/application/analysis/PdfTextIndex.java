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
        int end = match + quote.length();
        return new Match(match, end, original.substring(rawOffsets[match], rawOffsets[end - 1] + 1));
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

    int length() {
        return compact.length();
    }

    boolean hasLetters(int start, int end) {
        return compact.substring(start, end).codePoints().anyMatch(Character::isLetter);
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
