package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.openai.ResponsesClient.Pdf;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Optional;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.Test;

class AnalysisPdfTest {
    private static final Runnable NO_DEADLINE = () -> {};
    private final DocumentStorage storage = mock(DocumentStorage.class);

    @Test
    void originalBytesAreUnchangedAndPhysicalPageOrderIncludesBlankPages() throws Exception {
        byte[] bytes = PdfFixture.pdf("one", "", "three", "four", "five");
        when(storage.get("terms")).thenReturn(Optional.of(new ByteArrayInputStream(bytes)));
        try (var original = AnalysisPdf.open(storage, "terms", NO_DEADLINE)) {
            assertThat(original.original("terms.pdf").bytes()).isEqualTo(bytes);
        }
        try (var original = AnalysisPdf.open(new Pdf("terms.pdf", bytes))) {
            assertThat(original.readPages(NO_DEADLINE)).containsExactly("one", "", "three", "four", "five");
        }
    }

    @Test
    void rejectsPdfWithNoExtractableText() throws Exception {
        when(storage.get("terms")).thenReturn(Optional.of(new ByteArrayInputStream(PdfFixture.pdf("", ""))));
        assertTextRequired();
    }

    @Test
    void rejectsAnImageOnlyPageThatDoesContainAnImageStream() throws Exception {
        try (var pdf = new PDDocument();
                var bytes = new ByteArrayOutputStream()) {
            var page = new PDPage();
            pdf.addPage(page);
            var image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.drawImage(LosslessFactory.createFromImage(pdf, image), 30, 30);
            }
            pdf.save(bytes);
            when(storage.get("terms")).thenReturn(Optional.of(new ByteArrayInputStream(bytes.toByteArray())));
        }
        assertTextRequired();
    }

    private void assertTextRequired() throws Exception {
        try (var original = AnalysisPdf.open(storage, "terms", NO_DEADLINE)) {
            assertThatThrownBy(() -> original.readPages(NO_DEADLINE))
                    .isInstanceOfSatisfying(
                            BusinessException.class,
                            failure -> assertThat(failure.getDetails()).containsEntry("reason", "TEXT_PDF_REQUIRED"));
        }
    }
}
