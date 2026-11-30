package com.sona.api.document.application.analysis;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sona.api.document.application.DocumentStorage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@EnabledIfEnvironmentVariable(named = "SONA_LOCAL_PDF_FIXTURES", matches = ".+")
class ApprovedLocalPdfFixtureTest {
    private static final Runnable NO_DEADLINE = () -> {};

    @ParameterizedTest
    @ValueSource(strings = {"terms.pdf", "product-guide.pdf"})
    void preservesTheOriginalAndCanReadPhysicalPagesLocally(String name) throws Exception {
        var path = Path.of(System.getenv("SONA_LOCAL_PDF_FIXTURES")).resolve(name);
        assertTrue(Files.isRegularFile(path), () -> "Missing approved fixture " + name);
        var storage = mock(DocumentStorage.class);
        when(storage.get(name)).thenAnswer(ignored -> Optional.of(Files.newInputStream(path)));
        try (var input = AnalysisPdf.open(storage, name, NO_DEADLINE)) {
            var original = input.original(name);
            assertTrue(Arrays.equals(original.bytes(), Files.readAllBytes(path)), "Original PDF bytes differ");
            try (var verification = AnalysisPdf.open(original)) {
                assertTrue(!verification.readPages(NO_DEADLINE).isEmpty(), "No physical pages verified");
            }
        } catch (IOException | RuntimeException ignored) {
            throw new AssertionError("Could not prepare approved fixture " + name);
        }
    }
}
