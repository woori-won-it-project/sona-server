package com.sona.api.document.application;

import com.sona.api.document.application.DocumentRegistrationService.PdfUpload;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collection;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;

@Slf4j
public class DocumentPdfParser {

    private static final byte[] PDF_HEADER = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private final DocumentUploadValidator validator = new DocumentUploadValidator();

    public ParsedDocuments parse(Collection<Part> parts) {
        var valid = validator.validate(parts);
        return new ParsedDocuments(parseFile(valid.terms()), parseFile(valid.productGuide()));
    }

    /** 10 수정본 등록 (이슈 #90): 파일 하나를 최초 등록과 같은 기준(크기·PDF 구조)으로 검사한다 */
    public PdfUpload parseRevised(Collection<Part> parts) {
        return parseFile(validator.validateRevised(parts));
    }

    private PdfUpload parseFile(Part part) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile("sona-document-", ".pdf");
            try (var source = part.getInputStream()) {
                if (Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING) != part.getSize()) {
                    throw new IOException("첨부 파일 길이가 일치하지 않습니다.");
                }
            }
            verifyStructure(temporary);
            return new PdfUpload(part.getSubmittedFileName(), part.getSize(), part::getInputStream);
        } catch (IOException failure) {
            throw failure(ErrorCode.INTERNAL_ERROR, failure);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException failure) {
                    log.warn("문서 검증 임시 파일 정리에 실패했습니다", failure);
                }
            }
        }
    }

    private void verifyStructure(Path file) throws IOException {
        try (var source = new RandomAccessReadBufferedFile(file)) {
            var header = new byte[PDF_HEADER.length];
            if (source.length() < header.length) {
                throw new BusinessException(ErrorCode.INVALID_FILE_TYPE);
            }
            source.readFully(header);
            if (!Arrays.equals(header, PDF_HEADER)) {
                throw new BusinessException(ErrorCode.INVALID_FILE_TYPE);
            }
            source.seek(0);
            var parser = new PDFParser(source, "", null, null, IOUtils.createTempFileOnlyStreamCache());
            try (var pdf = parser.parse(false)) {
                if (pdf.getNumberOfPages() == 0) {
                    throw new BusinessException(ErrorCode.INVALID_FILE_TYPE);
                }
            } catch (IOException | IllegalArgumentException failure) {
                throw failure(ErrorCode.INVALID_FILE_TYPE, failure);
            }
        }
    }

    private BusinessException failure(ErrorCode code, Exception failure) {
        var exception = new BusinessException(code);
        exception.initCause(failure);
        return exception;
    }

    public record ParsedDocuments(PdfUpload terms, PdfUpload productGuide) {}
}
