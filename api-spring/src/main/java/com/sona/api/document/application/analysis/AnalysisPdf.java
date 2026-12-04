package com.sona.api.document.application.analysis;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentUploadValidator;
import com.sona.api.document.application.TableAwareTextStripper;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;

final class AnalysisPdf implements AutoCloseable {
    private final PDDocument source;
    private final byte[] bytes;

    private AnalysisPdf(PDDocument source, byte[] bytes) {
        this.source = source;
        this.bytes = bytes;
    }

    static AnalysisPdf open(DocumentStorage storage, String key, Runnable checkDeadline) throws IOException {
        checkDeadline.run();
        byte[] bytes;
        try (var input = storage.get(key).orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR))) {
            checkDeadline.run();
            bytes = input.readNBytes(DocumentUploadValidator.MAX_FILE_SIZE + 1);
        }
        checkDeadline.run();
        if (bytes.length > DocumentUploadValidator.MAX_FILE_SIZE) {
            throw unsupportedTextPdf();
        }
        return load(bytes);
    }

    static AnalysisPdf open(Pdf original) {
        return load(original.bytes());
    }

    private static AnalysisPdf load(byte[] bytes) {
        try {
            var document = Loader.loadPDF(new RandomAccessReadBuffer(bytes), IOUtils.createTempFileOnlyStreamCache());
            if (document.getNumberOfPages() == 0) {
                document.close();
                throw unsupportedTextPdf();
            }
            return new AnalysisPdf(document, bytes);
        } catch (IOException failure) {
            throw unsupportedTextPdf();
        }
    }

    Pdf original(String filename) {
        return new Pdf(filename, bytes);
    }

    List<String> readPages(Runnable checkDeadline) throws IOException {
        return readPages(checkDeadline, true);
    }

    /**
     * sortByPosition: true 면 화면 위치 순(기존 pdf 방식), false 면 PDF 에 적힌 순서(section 방식). 표가 많은 상품요약서는
     * 위치 정렬을 하면 표 칸이 옆 칸 글과 섞여서 section 방식은 PDF 순서를 쓴다.
     */
    List<String> readPages(Runnable checkDeadline, boolean sortByPosition) throws IOException {
        checkDeadline.run();
        if (!source.getCurrentAccessPermission().canExtractContent()) {
            throw unsupportedTextPdf();
        }
        var stripper = new PageTextStripper(source.getNumberOfPages(), checkDeadline, sortByPosition);
        stripper.writeText(source, stripper.buffer);
        if (stripper.pages.stream().noneMatch(page -> page.codePoints().anyMatch(Character::isLetterOrDigit))) {
            throw unsupportedTextPdf();
        }
        return List.copyOf(stripper.pages);
    }

    @Override
    public void close() throws IOException {
        source.close();
    }

    private static BusinessException unsupportedTextPdf() {
        return new BusinessException(
                ErrorCode.INTERNAL_ERROR,
                Map.of("reason", "TEXT_PDF_REQUIRED", "message", "텍스트를 추출할 수 있는 PDF 문서를 등록해 주세요."));
    }

    private static final class PageTextStripper extends TableAwareTextStripper {
        private final List<String> pages;
        private final StringWriter buffer = new StringWriter();
        private final Runnable checkDeadline;

        private PageTextStripper(int pageCount, Runnable checkDeadline, boolean sortByPosition) {
            pages = new ArrayList<>(Collections.nCopies(pageCount, ""));
            this.checkDeadline = checkDeadline;
            setLineSeparator("\n");
            setSortByPosition(sortByPosition);
            setShouldSeparateByBeads(false);
        }

        @Override
        public void processPage(PDPage page) throws IOException {
            checkDeadline.run();
            super.processPage(page);
        }

        @Override
        protected void writePage() throws IOException {
            super.writePage();
            pages.set(getCurrentPageNo() - 1, buffer.toString().strip());
            buffer.getBuffer().setLength(0);
        }
    }
}
