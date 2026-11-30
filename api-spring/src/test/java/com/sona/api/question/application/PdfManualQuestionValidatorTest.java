package com.sona.api.question.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.document.application.DocumentStorage;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

class PdfManualQuestionValidatorTest {
    private static final String KEY = "fixture/terms-v1.pdf";
    private static final String QUESTION = "최초 진단일부터 치료비는 최대 몇 회 지급되나요?";
    private static final String EXCLUSION = "Diagnosis alone does not qualify for the treatment benefit.";
    private static final String APPENDIX_REFERENCE = "The annual limit is defined in Appendix A.";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void passesTheUnmodifiedPdfAndUsesNumericValidationInstructions() throws IOException {
        var bytes = pdf();
        var storage = storage(bytes);
        var captured = new AtomicReference<ResponsesClient.Request>();
        var validator = validator(storage, request -> {
            captured.set(request);
            return accepted(null);
        });

        validator.validate(QUESTION, KEY, false);

        var request = captured.get();
        assertThat(request.instructions())
                .contains("숫자형 여부보다 먼저", "REJECT / PRODUCT_UNRELATED")
                .doesNotContain(QUESTION);
        assertThat(request.content()).hasSize(2);
        assertThat(((ResponsesClient.Text) request.content().getFirst()).text())
                .isEqualTo(MAPPER.createObjectNode()
                        .put("questionText", QUESTION)
                        .put("suggestCorrection", false)
                        .toString());
        assertThat(((ResponsesClient.Pdf) request.content().getLast()).bytes()).containsExactly(bytes);
        assertThat(request.schema().path("additionalProperties").asBoolean()).isFalse();
        assertThat(request.schemaName()).isEqualTo("manual_question_pdf_validation_v5");
        assertThat(request.schema().path("required").toString())
                .contains("verdict", "reason", "citations", "suggestedQuestionText");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1+1은?", "1 + 1은", "２×３?"})
    void rejectsStandaloneArithmeticBeforeReadingThePdf(String question) throws IOException {
        var storage = mock(DocumentStorage.class);
        var client = mock(ResponsesClient.class);
        var validator = validator(storage, client);
        assertThatThrownBy(() -> validator.validate(question, KEY, false))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_VALIDATION_FAILED);
                    assertThat(error.getDetails()).containsEntry("reason", "PRODUCT_UNRELATED");
                });
        verifyNoInteractions(storage, client);
    }

    @Test
    void distinguishesAReferencedMissingAppendixFromAnUnsuitableQuestion() throws IOException {
        var storage = storage(pdf());
        assertCode(
                validator(storage, request -> new ResponsesClient.Completed("""
                {"verdict":"CONTEXT_INSUFFICIENT","reason":"REQUIRED_TERMS_MISSING",
                 "citations":[{"page":2,"quote":"%s"}],"suggestedQuestionText":null}
                """.formatted(APPENDIX_REFERENCE))),
                ErrorCode.QUESTION_VALIDATION_CONTEXT_UNAVAILABLE);
        assertCode(
                validator(storage, request -> new ResponsesClient.Completed("""
                {"verdict":"REJECT","reason":"NOT_NUMERIC_ANSWERABLE","citations":[],"suggestedQuestionText":null}
                """)),
                ErrorCode.QUESTION_VALIDATION_FAILED);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "truncated",
                "{\"verdict\":\"ACCEPT\",\"reason\":null,\"citations\":[]}",
                "{\"verdict\":\"REJECT\",\"reason\":\"PRODUCT_UNRELATED\",\"citations\":[],\"suggestedQuestionText\":null,\"verdict\":\"ACCEPT\"}",
                "{\"verdict\":\"ACCEPT\",\"reason\":null,\"citations\":[{\"page\":2,\"quote\":\"A fabricated benefit statement.\"}],\"suggestedQuestionText\":null}",
                "{\"verdict\":\"CONTEXT_INSUFFICIENT\",\"reason\":\"REQUIRED_TERMS_MISSING\",\"citations\":[],\"suggestedQuestionText\":null}",
                "{\"verdict\":\"REJECT\",\"reason\":null,\"citations\":[],\"suggestedQuestionText\":null}",
                "{\"verdict\":\"REJECT\",\"reason\":\"PRODUCT_UNRELATED\",\"citations\":[],\"suggestedQuestionText\":null} true",
                "{\"verdict\":\"REJECT\",\"reason\":\"AMBIGUOUS_WORDING\",\"citations\":[],\"suggestedQuestionText\":\"보험금을 받나요?\"}",
                "{\"verdict\":\"ACCEPT\",\"reason\":null,\"citations\":[],\"suggestedQuestionText\":1}"
            })
    void treatsMalformedResponsesAndForgedCitationsAsProviderFailures(String json) throws IOException {
        assertCode(validator(storage(pdf()), request -> new ResponsesClient.Completed(json)), ErrorCode.AI_CALL_FAILED);
    }

    @ParameterizedTest
    @CsvSource({
        "진단만으로 지급됍니까?, 진단만으로 지급됩니까?",
        "보험금을 받을수있나요?, 보험금을 받을 수 있나요?",
        "암 진단만으로  보장됩니까?, 암 진단만으로 보장됩니까?",
        "90일 이후 100만 원의 1.5%가 지급됍니까?, 90일 이후 100만 원의 1.5%가 지급됩니까?",
        "양성자치료가 아니라면 지급됍니까?, 양성자치료가 아니라면 지급됩니까?"
    })
    void suggestsOnlyReviewedSurfaceEditsAndAllowsTheUncorrectedInput(String original, String corrected)
            throws IOException {
        var validator = validator(storage(pdf()), request -> accepted(corrected));
        assertThatThrownBy(() -> validator.validate(original, KEY, true))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_CORRECTION_CONFIRMATION_REQUIRED);
                    assertThat(error.getDetails()).containsEntry("suggestedQuestionText", corrected);
                });
        assertThatCode(() -> validator.validate(original, KEY, false)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({
        "90일 이후 지급됍니까?, 60일 이후 지급됩니까?",
        "100만 원이 지급됍니까?, 1천만 원이 지급됩니까?",
        "1.5%가 지급됍니까?, 15%가 지급됩니까?",
        "1 0일 이후 지급됍니까?, 10일 이후 지급됩니까?",
        "90일 미만에도 지급됍니까?, 90일 이하에도 지급됩니까?",
        "양성자치료가 지급됍니까?, 중입자치료가 지급됩니까?",
        "직접 치료가 아니어도 지급됍니까?, 직접 치료라면 지급됩니까?",
        "피보험자에게 지급됍니까?, 계약자에게 지급됩니까?"
    })
    void discardsMeaningChangingSuggestions(String original, String proposed) throws IOException {
        var validator = validator(storage(pdf()), request -> accepted(proposed));
        assertThatCode(() -> validator.validate(original, KEY, true)).doesNotThrowAnyException();
    }

    @Test
    void asksForClarificationWithoutInventingACorrection() throws IOException {
        var validator = validator(storage(pdf()), request -> new ResponsesClient.Completed("""
                {"verdict":"REJECT","reason":"AMBIGUOUS_WORDING","citations":[],"suggestedQuestionText":null}
                """));
        assertThatThrownBy(() -> validator.validate("그거 안 했으면 되나요?", KEY, true))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_VALIDATION_FAILED);
                    assertThat(error.getDetails())
                            .containsEntry("reason", "AMBIGUOUS_WORDING")
                            .doesNotContainKey("suggestedQuestionText");
                });
    }

    @Test
    void proposesOnlySpacingOnAnAcceptedNumericQuestion() throws IOException {
        var validator = validator(storage(pdf()), request -> accepted(null));
        String statement = "해약시 해약환급금은 접수 후 며칠(영업일 기준) 이내에 받을 수 있나요?";
        assertThatCode(() -> validator.validate(statement, KEY, false)).doesNotThrowAnyException();
        assertThatThrownBy(() -> validator.validate(statement, KEY, true))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_CORRECTION_CONFIRMATION_REQUIRED);
                    assertThat(error.getDetails())
                            .containsEntry("suggestedQuestionText", "해약 시 해약환급금은 접수 후 며칠(영업일 기준) 이내에 받을 수 있나요?");
                });
    }

    @Test
    void acceptsAnExactQuotationOnItsUniquePhysicalPage() throws IOException {
        var validator = validator(storage(pdf()), request -> {
            var output = accepted(null).json().replace("\"page\":2", "\"page\":1");
            return new ResponsesClient.Completed(output);
        });
        assertThatCode(() -> validator.validate(QUESTION, KEY, false)).doesNotThrowAnyException();
    }

    @Test
    void distinguishesATimeoutFromMissingOrUnreadableStorage() throws IOException {
        var slow = validator(storage(pdf()), request -> ResponsesClient.Failure.TIMEOUT);
        assertThatThrownBy(() -> slow.validate(QUESTION, KEY, false))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.AI_CALL_FAILED);
                    assertThat(error.getDetails())
                            .containsEntry("reason", "UPSTREAM_TIMEOUT")
                            .containsEntry("stage", "MANUAL_QUESTION_VALIDATION");
                });
        var client = mock(ResponsesClient.class);
        assertCode(validator(storage(new byte[] {1, 2}), client), ErrorCode.QUESTION_VALIDATION_CONTEXT_UNAVAILABLE);
        var missing = mock(DocumentStorage.class);
        when(missing.get(KEY)).thenReturn(Optional.empty());
        assertCode(validator(missing, client), ErrorCode.QUESTION_VALIDATION_CONTEXT_UNAVAILABLE);
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "mock", "test"})
    void missingKeyOrIsolatedProfileFailsClosed(String profile) throws IOException {
        var storage = mock(DocumentStorage.class);
        var client = mock(ResponsesClient.class);
        var beans = new StaticListableBeanFactory();
        beans.addBean("storage", storage);
        beans.addBean("client", client);
        var environment = new MockEnvironment()
                .withProperty("sona.question.validation.enabled", "true")
                .withProperty("sona.question.validation.model", "test-model");
        environment.setActiveProfiles(profile);
        if (!profile.equals("local")) {
            environment.setProperty("OPENAI_API_KEY", "fixture-placeholder");
        }
        var validator = new ManualQuestionValidationConfiguration()
                .manualQuestionValidator(
                        environment,
                        beans.getBeanProvider(DocumentStorage.class),
                        beans.getBeanProvider(ResponsesClient.class),
                        MAPPER);
        assertCode(validator, ErrorCode.AI_CALL_FAILED);
        verifyNoInteractions(storage, client);
    }

    private void assertCode(ManualQuestionValidator validator, ErrorCode code) {
        assertThatThrownBy(() -> validator.validate(QUESTION, KEY, false))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }

    private ResponsesClient.Completed accepted(String suggestion) {
        var response = MAPPER.createObjectNode().put("verdict", "ACCEPT").putNull("reason");
        response.putArray("citations").addObject().put("page", 2).put("quote", EXCLUSION);
        response.put("suggestedQuestionText", suggestion);
        return new ResponsesClient.Completed(response.toString());
    }

    private ManualQuestionValidator validator(DocumentStorage storage, ResponsesClient client) throws IOException {
        return new PdfManualQuestionValidator(storage, client, MAPPER, "test-model", Duration.ofSeconds(1));
    }

    private DocumentStorage storage(byte[] bytes) throws IOException {
        var storage = mock(DocumentStorage.class);
        when(storage.get(KEY)).thenAnswer(invocation -> Optional.of(new ByteArrayInputStream(bytes)));
        return storage;
    }

    private byte[] pdf() throws IOException {
        try (var document = new PDDocument();
                var output = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            var page = new PDPage();
            document.addPage(page);
            try (var stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                stream.newLineAtOffset(30, 700);
                stream.showText(EXCLUSION);
                stream.newLineAtOffset(0, -20);
                stream.showText(APPENDIX_REFERENCE);
                stream.endText();
            }
            document.save(output);
            return output.toByteArray();
        }
    }
}
