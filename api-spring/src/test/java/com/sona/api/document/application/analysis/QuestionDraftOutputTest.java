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
            {"sourceType":"MISUNDERSTANDING","text":"Can I claim?","generationReason":"Potential confusion",
             "termsEvidence":[{"number":"Article 1","title":"Payment","paragraph":null,"subparagraph":"1.","kind":"MAIN",
             "quote":{"text":"1. Proof required.","startPage":2,"endPage":2,"printedPageLabel":null}}],
             "productGuideEvidence":[{"text":"Pay after proof.","startPage":2,"endPage":2,"printedPageLabel":"7"}]}
            """;
    private final QuestionDraftOutput output = new QuestionDraftOutput(new ObjectMapper());

    @Test
    void acceptsFewerThanConfiguredAndRejectsCountsOverEitherLimit() {
        assertThat(parse(wrap(DRAFT), QuestionLimits.DEFAULT)).hasSize(1);
        assertThat(parse(wrap(), QuestionLimits.DEFAULT)).isEmpty();
        String distinct = DRAFT.replace("Can I claim?", "Must I provide proof?");
        assertThatThrownBy(() -> parse(wrap(DRAFT, distinct), new QuestionLimits(2, 1, 2)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> parse(wrap(DRAFT, distinct), new QuestionLimits(1, 1, 1)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(
                        () -> parse(wrap(DRAFT.replace("MISUNDERSTANDING", "CASE_BASED")), new QuestionLimits(0, 3, 3)))
                .isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @CsvSource({"-1,5,5", "3,-1,3", "0,0,0", "4,2,3", "2,5,4", "3,1,5"})
    void rejectsInvalidLimitCombinations(int cases, int misunderstandings, int total) {
        assertThatThrownBy(() -> new QuestionLimits(cases, misunderstandings, total))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsDuplicatesAcrossTypesEvenWithEquivalentSpacingAndPunctuation() {
        String duplicate = DRAFT.replace("Can I claim?", "CAN I  CLAIM？").replace("MISUNDERSTANDING", "CASE_BASED");
        assertThatThrownBy(() -> parse(wrap(DRAFT, duplicate), QuestionLimits.DEFAULT))
                .isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Can I claim? Must I prove it?", "Can I claim", "?", "Can I claim?\\nYes"})
    void rejectsMalformedOrMultiQuestionText(String text) {
        assertThatThrownBy(() -> parse(wrap(DRAFT.replace("Can I claim?", text)), QuestionLimits.DEFAULT))
                .isInstanceOf(BusinessException.class);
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
        return "{\"questions\":[" + String.join(",", drafts) + "]}";
    }

    private java.util.List<QuestionDraftOutput.Draft> parse(String json, QuestionLimits limits) {
        return output.parse(json, limits, 2, 2);
    }
}
