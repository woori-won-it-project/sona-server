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
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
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
