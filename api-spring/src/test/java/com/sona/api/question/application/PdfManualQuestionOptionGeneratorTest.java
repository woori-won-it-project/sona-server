package com.sona.api.question.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.document.domain.DocumentType;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.openai.ResponsesClient;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.pdfbox.pdfwriter.compress.CompressParameters;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDMetadata;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

class PdfManualQuestionOptionGeneratorTest {
    private static final String QUOTE = "Paid premiums are returned within 3 business days.";
    private static final String RESULT = """
            {"options":[{"value":"1","correct":false,"critical":false},
             {"value":"3","correct":true,"critical":false},
             {"value":"5","correct":false,"critical":false}],
             "answerEvidenceId":"T2-1","keyPhrases":[]}
            """;

    @Test
    void storesTheSelectedOriginalPassageAndPhysicalPage() throws IOException {
        var captured = new AtomicReference<ResponsesClient.Request>();
        var generator = generator(request -> {
            captured.set(request);
            return new ResponsesClient.Completed(RESULT);
        });
        var result = generator.generate("How many business days does the refund take?", "terms", "guide");
        assertThat(result.options())
                .extracting(ManualQuestionOptionGenerator.GeneratedOption::value)
                .containsExactly("1", "3", "5");
        assertThat(result.options())
                .filteredOn(ManualQuestionOptionGenerator.GeneratedOption::correct)
                .extracting(ManualQuestionOptionGenerator.GeneratedOption::value)
                .containsExactly("3");
        assertThat(result.evidenceDocument()).isEqualTo(DocumentType.TERMS);
        assertThat(result.sourcePage()).isEqualTo(2);
        assertThat(result.evidenceText()).isEqualTo(QUOTE);
        assertThat(result.keyPhrases()).isEmpty();

        assertThat(captured.get().content()).hasSize(1);
        var input = (ResponsesClient.Text) captured.get().content().getFirst();
        var sources = new ObjectMapper().readTree(input.text()).path("sourcePassages");
        assertThat(sources.get(1).path("id").asText()).isEqualTo("T2-1");
        assertThat(sources.get(1).path("text").asText()).isEqualTo(QUOTE);
    }

    @Test
    void rejectsAnIdThatWasNotSentToTheModel() throws IOException {
        var generator = generator(request -> new ResponsesClient.Completed(RESULT.replace("T2-1", "G9-1")));
        assertThatThrownBy(() -> generator.generate("How many business days?", "terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure ->
                                assertThat(failure.getDetails()).containsEntry("reason", "ANSWER_EVIDENCE_UNVERIFIED"));
    }

    @Test
    void distinguishesMissingEvidenceFromAnUnknownId() throws IOException {
        var generator = generator(request -> new ResponsesClient.Completed("""
                        {"options":[],"answerEvidenceId":null,"keyPhrases":[]}
                        """));
        assertThatThrownBy(() -> generator.generate("How many business days?", "terms", "guide"))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure ->
                                assertThat(failure.getDetails()).containsEntry("reason", "ANSWER_EVIDENCE_NOT_FOUND"));
    }

    @Test
    void sendsOnlyTheRelevantPagesOfALargeTermsDocument() throws IOException {
        var captured = new AtomicReference<ResponsesClient.Request>();
        var storage = mock(DocumentStorage.class);
        var filler = "Unrelated clause about premium payment grace period. ".repeat(20);
        var pages = new String[30];
        for (int i = 0; i < pages.length; i++) {
            pages[i] = filler;
        }
        pages[19] = QUOTE;
        var terms = pdf(pages);
        var guide = pdf("Guide cover", "Insurance product summary.");
        when(storage.get("terms")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(terms)));
        when(storage.get("guide")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(guide)));
        var generator = new PdfManualQuestionOptionGenerator(
                storage,
                request -> {
                    captured.set(request);
                    return new ResponsesClient.Completed(RESULT.replace("T2-1", "T20-1"));
                },
                new ObjectMapper(),
                "fixture-model",
                Duration.ofSeconds(1),
                2_000);

        var result = generator.generate("How many business days until premiums are returned?", "terms", "guide");

        assertThat(result.sourcePage()).isEqualTo(20);
        var input = (ResponsesClient.Text) captured.get().content().getFirst();
        var ids = new ArrayList<String>();
        new ObjectMapper()
                .readTree(input.text())
                .path("sourcePassages")
                .forEach(row -> ids.add(row.path("id").asText()));
        assertThat(ids).contains("T20-1", "G1-1", "G2-1");
        assertThat(ids.stream().filter(id -> id.startsWith("T")).count()).isLessThan(pages.length);
    }

    @Test
    void readsTermsLargerThanTheOldTwentyMegabyteLimit() throws IOException {
        var storage = mock(DocumentStorage.class);
        var terms = largePdf(QUOTE, 21 * 1024 * 1024);
        var guide = pdf("Guide cover", "Insurance product summary.");
        assertThat(terms.length)
                .isGreaterThan(20 * 1024 * 1024)
                .isLessThan(PdfManualQuestionOptionGenerator.MAX_PDF_BYTES);
        when(storage.get("terms")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(terms)));
        when(storage.get("guide")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(guide)));
        var generator = new PdfManualQuestionOptionGenerator(
                storage,
                request -> new ResponsesClient.Completed(RESULT.replace("T2-1", "T1-1")),
                new ObjectMapper(),
                "fixture-model",
                Duration.ofSeconds(1));

        var result = generator.generate("How many business days?", "terms", "guide");

        assertThat(result.sourcePage()).isEqualTo(1);
    }

    /** 글 한 쪽 + 압축하지 않은 큰 메타데이터 스트림으로 파일만 크게 만든다 */
    private byte[] largePdf(String text, int padding) throws IOException {
        try (var pdf = new PDDocument();
                var out = new ByteArrayOutputStream()) {
            var page = new PDPage();
            pdf.addPage(page);
            try (var stream = new PDPageContentStream(pdf, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                stream.newLineAtOffset(30, 720);
                stream.showText(text);
                stream.endText();
            }
            var metadata = new PDMetadata(pdf, new ByteArrayInputStream(new byte[padding]));
            page.setMetadata(metadata);
            pdf.save(out, CompressParameters.NO_COMPRESSION);
            return out.toByteArray();
        }
    }

    private PdfManualQuestionOptionGenerator generator(ResponsesClient client) throws IOException {
        var storage = mock(DocumentStorage.class);
        var terms = pdf("Terms cover", QUOTE);
        var guide = pdf("Guide cover", "Insurance product summary.");
        when(storage.get("terms")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(terms)));
        when(storage.get("guide")).thenAnswer(ignored -> Optional.of(new ByteArrayInputStream(guide)));
        return new PdfManualQuestionOptionGenerator(
                storage, client, new ObjectMapper(), "fixture-model", Duration.ofSeconds(1));
    }

    private byte[] pdf(String... pages) throws IOException {
        try (var pdf = new PDDocument();
                var out = new ByteArrayOutputStream()) {
            for (String text : pages) {
                var page = new PDPage();
                pdf.addPage(page);
                try (var stream = new PDPageContentStream(pdf, page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                    stream.newLineAtOffset(30, 720);
                    stream.showText(text);
                    stream.endText();
                }
            }
            pdf.save(out);
            return out.toByteArray();
        }
    }
}
