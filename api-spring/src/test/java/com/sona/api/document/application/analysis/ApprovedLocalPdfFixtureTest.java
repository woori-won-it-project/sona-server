package com.sona.api.document.application.analysis;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.application.analysis.AnalysisPdf.Window;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@EnabledIfEnvironmentVariable(named = "SONA_LOCAL_PDF_FIXTURES", matches = ".+")
class ApprovedLocalPdfFixtureTest {
    private static final Runnable NO_DEADLINE = () -> {};

    @ParameterizedTest
    @CsvSource({"terms.pdf, 12, 3", "product-guide.pdf, 8, 2"})
    void preservesTextAndPhysicalPageMappingInEveryWindow(String name, int size, int overlap) throws Exception {
        var path = Path.of(System.getenv("SONA_LOCAL_PDF_FIXTURES")).resolve(name);
        assertTrue(Files.isRegularFile(path), () -> "Missing approved fixture " + name);
        var storage = mock(DocumentStorage.class);
        when(storage.get(name)).thenAnswer(ignored -> Optional.of(Files.newInputStream(path)));
        try {
            verifyWindows(storage, name, size, overlap);
        } catch (IOException | RuntimeException failure) {
            throw new AssertionError("Could not read or split approved fixture " + name);
        }
    }

    private void verifyWindows(DocumentStorage storage, String name, int size, int overlap) throws IOException {
        try (var original = AnalysisPdf.open(storage, name, NO_DEADLINE)) {
            var pages = original.readPages(NO_DEADLINE);
            for (Window window : Window.partition(pages.size(), size, overlap)) {
                try (var segment = Loader.loadPDF(original.copy(window, NO_DEADLINE))) {
                    assertTrue(segment.getNumberOfPages() == window.size(), "Unexpected segment page count");
                    var text = new PDFTextStripper();
                    text.setSortByPosition(true);
                    text.setShouldSeparateByBeads(false);
                    text.setLineSeparator("\n");
                    for (int localPage = 1; localPage <= window.size(); localPage++) {
                        int originalPage = window.originalPage(localPage);
                        text.setStartPage(localPage);
                        text.setEndPage(localPage);
                        assertTrue(
                                pages.get(originalPage - 1)
                                        .equals(text.getText(segment).strip()),
                                "Text mismatch at physical page " + originalPage);
                    }
                }
            }
        }
    }
}
