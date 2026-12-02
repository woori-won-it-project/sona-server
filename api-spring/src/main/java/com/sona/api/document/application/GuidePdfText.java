package com.sona.api.document.application;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * 페르소나가 읽을 상품설명서 쪽별 글 (이슈 #90).
 *
 * <p>위치 정렬을 끈다. 정렬하면 표의 칸끼리 줄이 섞여 문장이 끊긴다(파일럿 확인). 문항 생성의 근거 대조는 공백을 빼고 비교하므로
 * 정렬 여부와 상관없이 같은 문장을 찾는다. 줄 앞뒤 공백과 연속 공백은 정리한다.
 */
public final class GuidePdfText {

    private GuidePdfText() {}

    /** @return 쪽별 글 (0번 = 1쪽). 글자를 뽑을 수 없는 PDF 면 TEXT_PDF_REQUIRED */
    public static List<String> pages(byte[] pdf) {
        try (var document = Loader.loadPDF(new RandomAccessReadBuffer(pdf), IOUtils.createTempFileOnlyStreamCache())) {
            if (document.getNumberOfPages() == 0
                    || !document.getCurrentAccessPermission().canExtractContent()) {
                throw textPdfRequired();
            }
            var stripper = new PageStripper(document.getNumberOfPages());
            stripper.writeText(document, stripper.buffer);
            if (stripper.pages.stream().noneMatch(page -> page.codePoints().anyMatch(Character::isLetterOrDigit))) {
                throw textPdfRequired();
            }
            return List.copyOf(stripper.pages);
        } catch (IOException failure) {
            var exception = textPdfRequired();
            exception.initCause(failure);
            throw exception;
        }
    }

    static String tidy(String text) {
        var lines = new ArrayList<String>();
        for (String line : text.split("\n")) {
            String cleaned = line.replaceAll("[ \\t\\u00a0]+", " ").strip();
            if (!cleaned.isEmpty()) {
                lines.add(cleaned);
            }
        }
        return String.join("\n", lines);
    }

    public static BusinessException textPdfRequired() {
        return new BusinessException(
                ErrorCode.INVALID_FILE_TYPE,
                Map.of("reason", "TEXT_PDF_REQUIRED", "message", "텍스트를 추출할 수 있는 PDF 문서를 등록해 주세요."));
    }

    private static final class PageStripper extends PDFTextStripper {
        private final List<String> pages;
        private final StringWriter buffer = new StringWriter();

        private PageStripper(int pageCount) throws IOException {
            pages = new ArrayList<>(Collections.nCopies(pageCount, ""));
            setLineSeparator("\n");
            setSortByPosition(false);
            setShouldSeparateByBeads(false);
        }

        @Override
        protected void writePage() throws IOException {
            super.writePage();
            pages.set(getCurrentPageNo() - 1, tidy(buffer.toString()));
            buffer.getBuffer().setLength(0);
        }
    }
}
