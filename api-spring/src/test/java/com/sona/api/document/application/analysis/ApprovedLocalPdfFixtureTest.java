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

    @org.junit.jupiter.api.Test
    void verifiesWithdrawalSentenceInRealTerms() throws Exception {
        var path = Path.of(System.getenv("SONA_LOCAL_PDF_FIXTURES")).resolve("terms.pdf");
        var storage = mock(DocumentStorage.class);
        when(storage.get("terms.pdf")).thenAnswer(ignored -> Optional.of(Files.newInputStream(path)));
        try (var pdf = AnalysisPdf.open(storage, "terms.pdf", NO_DEADLINE)) {
            var verifier = new PolicyEvidenceVerifier(pdf.readPages(NO_DEADLINE));
            var evidence = new QuestionDraftOutput.TermsEvidence(
                    "제24조",
                    "청약의 철회",
                    "④",
                    null,
                    QuestionDraftOutput.Kind.MAIN,
                    new QuestionDraftOutput.Quote("이 경우 회사는 보험료를 반환한 것으로 봅니다.", 41, 41, null));
            var verified = verifier.verify(evidence);
            org.assertj.core.api.Assertions.assertThat(verified.quote().startPage())
                    .isEqualTo(42);
            org.assertj.core.api.Assertions.assertThat(verified.title()).isEqualTo("청약의 철회");
            org.assertj.core.api.Assertions.assertThat(verified.quote().text())
                    .startsWith("대금청구를 하지 않도록")
                    .endsWith("보험료를 반환한 것으로 봅니다.");
        }
    }
}
