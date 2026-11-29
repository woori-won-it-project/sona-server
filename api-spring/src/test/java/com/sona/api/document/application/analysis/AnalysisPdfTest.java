package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.analysis.AnalysisPdf.Window;
import com.sona.api.global.error.BusinessException;
import java.io.ByteArrayInputStream;
import java.util.Optional;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class AnalysisPdfTest {
    private final DocumentStorage storage = mock(DocumentStorage.class);

    @Test
    void windowsKeepBlankPagesAndIgnorePrintedPageLabels() throws Exception {
        var input = new ByteArrayInputStream(PdfFixture.pdf("one", "", "three", "four", "five"));
        when(storage.get("terms")).thenReturn(Optional.of(input));
        try (var original = AnalysisPdf.open(storage, "terms")) {
            assertThat(original.readPages()).containsExactly("one", "", "three", "four", "five");
            assertThat(Window.partition(5, 3, 1)).containsExactly(new Window(1, 3), new Window(3, 5));
            assertThat(new Window(3, 5).originalPage(2)).isEqualTo(4);
            try (var cut = Loader.loadPDF(original.copy(new Window(2, 4)))) {
                assertThat(cut.getNumberOfPages()).isEqualTo(3);
                assertThat(cut.getDocumentCatalog().getPageLabels()).isNull();
                assertThat(new PDFTextStripper().getText(cut))
                        .contains("three", "four")
                        .doesNotContain("one", "five");
            }
        }
    }

    @Test
    void rejectsPdfWithNoExtractableText() throws Exception {
        when(storage.get("terms")).thenReturn(Optional.of(new ByteArrayInputStream(PdfFixture.pdf("", ""))));
        try (var original = AnalysisPdf.open(storage, "terms")) {
            assertThatThrownBy(original::readPages)
                    .isInstanceOfSatisfying(
                            BusinessException.class,
                            failure -> assertThat(failure.getDetails()).containsEntry("reason", "TEXT_PDF_REQUIRED"));
        }
    }
}
