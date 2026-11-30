package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockPart;

class DocumentPdfParserTest {

    private final DocumentPdfParser parser = new DocumentPdfParser();

    @Test
    void 실제_PDF를_검증하고_원본을_다시_열도록_제공한다() throws IOException {
        byte[] original = pdf(false);
        var terms = new MockPart("terms", "약관.bin", original);
        terms.getHeaders().set("Content-Type", "application/octet-stream");

        var result = parser.parse(List.of(terms, new MockPart("productGuide", "설명서.pdf", original)));

        assertThat(result.terms().filename()).isEqualTo("약관.bin");
        assertThat(result.productGuide().contentLength()).isEqualTo(original.length);
        try (var first = result.terms().source().open();
                var second = result.terms().source().open()) {
            assertThat(first.readAllBytes()).containsExactly(original);
            assertThat(second.readAllBytes()).containsExactly(original);
        }
    }

    @Test
    void PDF_헤더를_위장하거나_PDF_구조가_손상되면_거절한다() throws IOException {
        byte[] valid = pdf(false);
        assertInvalid(valid, "%PDF-1.7\nnot a PDF\n".getBytes(StandardCharsets.US_ASCII));
        assertInvalid(valid, Arrays.copyOf(valid, valid.length / 2));
    }

    @Test
    void 열려면_암호가_필요한_PDF를_거절한다() throws IOException {
        assertInvalid(pdf(false), pdf(true));
    }

    private void assertInvalid(byte[] valid, byte[] invalid) {
        var guide = new MockPart("productGuide", "설명서.pdf", invalid);
        guide.getHeaders().set("Content-Type", "application/pdf");
        assertThatThrownBy(() -> parser.parse(List.of(new MockPart("terms", "약관.pdf", valid), guide)))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.INVALID_FILE_TYPE));
    }

    private byte[] pdf(boolean passwordRequired) throws IOException {
        try (var pdf = new PDDocument();
                var bytes = new ByteArrayOutputStream()) {
            pdf.addPage(new PDPage());
            if (passwordRequired) {
                pdf.protect(new StandardProtectionPolicy("test-owner", "test-reader", new AccessPermission()));
            }
            pdf.save(bytes);
            return bytes.toByteArray();
        }
    }
}
