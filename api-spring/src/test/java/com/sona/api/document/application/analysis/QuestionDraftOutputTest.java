package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.global.error.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class QuestionDraftOutputTest {
    static final String DRAFT = """
            {"text":"Can I claim?","generationReason":"Potential confusion",
             "options":[{"value":"1","correct":true,"critical":false},{"value":"2","correct":false,"critical":true},{"value":"3","correct":false,"critical":false}],"caseEvidence":[],
             "termsEvidence":[{"number":"Article 1","title":"Payment","paragraph":null,"subparagraph":"1.","kind":"MAIN",
             "quote":{"text":"1. Proof required.","startPage":2,"endPage":2}}],
             "productGuideEvidence":[{"text":"Pay after proof.","startPage":2,"endPage":2}]}
            """;
    private final QuestionDraftOutput output = new QuestionDraftOutput(new ObjectMapper());

    @Test
    void keepsOnlyQuestionsWithinConfiguredLimits() {
        assertThat(parse(wrap(DRAFT), QuestionLimits.DEFAULT)).hasSize(1);
        assertThat(parse(wrap(), QuestionLimits.DEFAULT)).isEmpty();
        String distinct = DRAFT.replace("Can I claim?", "Must I provide proof?");
        assertThat(parse(wrap(DRAFT, distinct), new QuestionLimits(2, 1, 2))).hasSize(1);
        assertThat(parse(wrap(DRAFT, distinct), new QuestionLimits(1, 1, 1))).hasSize(1);
        assertThatThrownBy(() -> parse(wrapCases(DRAFT), new QuestionLimits(0, 3, 3)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void acceptsThreeNumericOptionsWithOneCorrectAndAtLeastOneCriticalDistractor() {
        var parsed = parse(wrap(DRAFT), QuestionLimits.DEFAULT).getFirst();
        assertThat(parsed.options()).hasSize(3);
        assertThat(parsed.options().stream().filter(QuestionDraftOutput.Option::correct))
                .hasSize(1);
        assertThat(parsed.options().stream().filter(QuestionDraftOutput.Option::critical))
                .hasSize(1);
        assertThat(parsed.options())
                .extracting(QuestionDraftOutput.Option::value)
                .containsExactly("1", "2", "3");
        for (String invalid : new String[] {
            DRAFT.replace("\"value\":\"1\"", "\"value\":\"90일\""),
            DRAFT.replace("\"correct\":true", "\"correct\":false"),
            DRAFT.replace("\"value\":\"3\"", "\"value\":\"2\"")
        }) {
            assertThatThrownBy(() -> parse(wrap(invalid), QuestionLimits.DEFAULT))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @ParameterizedTest
    @CsvSource({"-1,5,5", "3,-1,3", "0,0,0", "4,2,3", "2,5,4", "3,1,5"})
    void rejectsInvalidLimitCombinations(int cases, int misunderstandings, int total) {
        assertThatThrownBy(() -> new QuestionLimits(cases, misunderstandings, total))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keepsFirstQuestionWhenAnotherHasEquivalentSpacingAndPunctuation() {
        String duplicate = DRAFT.replace("Can I claim?", "CAN I  CLAIM？");
        assertThat(parse(wrap(DRAFT, duplicate), QuestionLimits.DEFAULT)).hasSize(1);
    }

    @Test
    void keepsValidSiblingAfterInvalidPageAndReportsReasonWhenNoneRemain() {
        var outOfRange = DRAFT.replace("\"startPage\":2", "\"startPage\":3");
        assertThat(parse(wrap(outOfRange, DRAFT), QuestionLimits.DEFAULT)).hasSize(1);
        assertThatThrownBy(() -> parse(wrap(outOfRange), QuestionLimits.DEFAULT))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails())
                                .containsEntry("reason", "NO_VERIFIED_QUESTIONS")
                                .containsEntry("rejected", java.util.Map.of("INVALID_PDF_PAGE", 1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Can I claim? Must I prove it?", "Can I claim", "?", "Can I claim?\\nYes"})
    void rejectsMalformedOrMultiQuestionText(String text) {
        assertThatThrownBy(() -> parse(wrap(DRAFT.replace("Can I claim?", text)), QuestionLimits.DEFAULT))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void normalizesOptionalLabelsAndHarmlessNumericFormatting() {
        String draft = DRAFT.replace("\"subparagraph\":\"1.\"", "\"subparagraph\":\"   \"")
                .replace("\"value\":\"1\"", "\"value\":\" １,０００.０ \"")
                .replace("\"critical\":true", "\"critical\":false")
                .replace("Can I claim?", "최대 며칠 동안 지급되나요");
        var result = parse(wrap(draft), QuestionLimits.DEFAULT).getFirst();
        assertThat(result.text()).isEqualTo("최대 며칠 동안 지급되나요?");
        assertThat(result.options())
                .extracting(QuestionDraftOutput.Option::value)
                .containsExactly("1000", "2", "3");
        assertThat(result.options()).noneMatch(QuestionDraftOutput.Option::critical);
        assertThat(result.termsEvidence().getFirst().subparagraph()).isNull();
    }

    @Test
    void identifiesInvalidOptionsAndMissingMainEvidenceSeparately() {
        String badOptions = DRAFT.replace("\"value\":\"3\"", "\"value\":\"2.0\"");
        String missingMain = DRAFT.replace("\"kind\":\"MAIN\"", "\"kind\":\"EXCEPTION\"");
        assertThatThrownBy(() -> parse(wrap(badOptions, missingMain), QuestionLimits.DEFAULT))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.getDetails())
                                .containsEntry(
                                        "rejected",
                                        java.util.Map.of("INVALID_OPTIONS", 1, "MISSING_MAIN_TERMS_EVIDENCE", 1)));
    }

    @Test
    void rejectsMissingEvidenceAndWrongPageTypesOrRanges() {
        for (String invalid : new String[] {
            DRAFT.replace("\"kind\":\"MAIN\"", "\"kind\":\"EXCEPTION\""),
            DRAFT.replace("\"startPage\":2", "\"startPage\":1.5"),
            DRAFT.replace("\"startPage\":2", "\"startPage\":0"),
            DRAFT.replace("\"startPage\":2", "\"startPage\":3"),
            DRAFT.replace("\"endPage\":2", "\"endPage\":1"),
            DRAFT.replaceFirst(",\\s*\"productGuideEvidence\".*?]\\s*}", "}")
        }) {
            assertThatThrownBy(() -> parse(wrap(invalid), QuestionLimits.DEFAULT))
                    .isInstanceOf(BusinessException.class);
        }
    }

    static String wrap(String... drafts) {
        return wrapGroups("", String.join(",", drafts));
    }

    static String wrapCases(String... drafts) {
        return wrapGroups(String.join(",", drafts), "");
    }

    static String wrapGroups(String cases, String misunderstandings) {
        return "{\"caseBasedQuestions\":[" + cases + "],\"misunderstandingQuestions\":[" + misunderstandings + "]}";
    }

    private java.util.List<QuestionDraftOutput.Draft> parse(String json, QuestionLimits limits) {
        return output.parse(
                json,
                limits,
                2,
                2,
                new DisputeCitationSources(java.util.List.of()),
                () -> {},
                java.util.function.UnaryOperator.identity());
    }
}
