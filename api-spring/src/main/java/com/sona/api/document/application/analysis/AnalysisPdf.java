package com.sona.api.document.application.analysis;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.DocumentUploadValidator;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;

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
        checkDeadline.run();
        if (!source.getCurrentAccessPermission().canExtractContent()) {
            throw unsupportedTextPdf();
        }
        var stripper = new PageTextStripper(source.getNumberOfPages(), checkDeadline);
        stripper.writeText(source, stripper.buffer);
        if (stripper.pages.stream().noneMatch(page -> page.codePoints().anyMatch(Character::isLetterOrDigit))) {
            throw unsupportedTextPdf();
        }
        return List.copyOf(stripper.pages);
    }

    byte[] copy(Window window, Runnable checkDeadline) throws IOException {
        try (var segment = new PDDocument(IOUtils.createTempFileOnlyStreamCache());
                var bytes = new ByteArrayOutputStream()) {
            for (int page = window.first(); page <= window.last(); page++) {
                checkDeadline.run();
                var original = source.getPage(page - 1);
                var imported = segment.importPage(original);
                imported.setResources(original.getResources());
                // Destinations and article threads can reference pages outside the selected window.
                imported.getCOSObject().removeItem(COSName.ANNOTS);
                imported.getCOSObject().removeItem(COSName.B);
                imported.getCOSObject().removeItem(COSName.AA);
            }
            checkDeadline.run();
            segment.save(bytes);
            return bytes.toByteArray();
        }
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

    private static final class PageTextStripper extends PDFTextStripper {
        private final List<String> pages;
        private final StringWriter buffer = new StringWriter();
        private final Runnable checkDeadline;

        private PageTextStripper(int pageCount, Runnable checkDeadline) {
            pages = new ArrayList<>(Collections.nCopies(pageCount, ""));
            this.checkDeadline = checkDeadline;
            setLineSeparator("\n");
            setSortByPosition(true);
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

    record Window(int first, int last) {
        int size() {
            return last - first + 1;
        }

        int originalPage(int localPage) {
            return first + localPage - 1;
        }

        static List<Window> partition(int pages, int windowSize, int overlap) {
            if (windowSize < 1 || overlap < 0 || overlap >= windowSize) {
                throw new IllegalArgumentException("Invalid PDF window size or overlap");
            }
            var windows = new ArrayList<Window>();
            for (int first = 1; first <= pages; first += windowSize - overlap) {
                int last = first + (Math.min(windowSize, pages - first + 1) - 1);
                windows.add(new Window(first, last));
                if (last == pages) {
                    break;
                }
            }
            return List.copyOf(windows);
        }
    }
}
