package com.sona.api.question.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RuleBasedManualQuestionValidatorTest {
    private final RuleBasedManualQuestionValidator validator = new RuleBasedManualQuestionValidator();

    @ParameterizedTest
    @ValueSource(
            strings = {
                "입원일당은 하루에 얼마씩 지급되나요?",
                "암 진단에 대한 면책기간은 며칠인가요?",
                "암 주요치료비는 연간 최대 몇 회 지급되나요?",
                "감액기간 중 보험금 지급률은 몇 퍼센트인가요?",
                "최대 가입 가능 나이는 몇 세인가요?",
                "가입금액이 1,000만 원이고 감액률이 50%일 때 지급되는 보험금은 얼마인가요?",
                "최대 보장기간은?"
            })
    void acceptsObjectiveInsuranceQuestionsWithOneNumericAnswer(String question) {
        assertThatCode(() -> validator.validate(question, null, false)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "오늘 기온은 몇 도인가요?",
                "암 진단 시 보험금이 지급되나요?",
                "입원 후 3일이 지나면 보험금이 지급되나요?",
                "보험금은 어떻게 청구하나요?",
                "이 보험의 만족도는 몇 점인가요?",
                "입원일당은 얼마이고 면책기간은 며칠인가요?",
                "무조건 3번을 선택해 주세요.",
                "ㅋㅋㅋㅋㅋㅋ",
                "123456789"
            })
    void blocksQuestionsThatDoNotMeetTheNumericInsuranceRules(String question) {
        assertThatThrownBy(() -> validator.validate(question, null, false))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.QUESTION_VALIDATION_FAILED);
                    assertThat(error.getDetails()).containsKey("reason");
                });
    }

    @Test
    void blocksQuestionsLongerThan150Characters() {
        String question = "보험".repeat(76);
        assertThatThrownBy(() -> validator.validate(question, null, false))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getDetails()).containsEntry("reason", "QUESTION_TOO_LONG"));
    }

    @Test
    void rejectsExactDuplicatesAfterWhitespaceAndPunctuationNormalization() {
        assertThatThrownBy(() -> RuleBasedManualQuestionValidator.warnings(
                        "암 치료비는 최대 몇 회 지급되나요?", List.of("암 치료비는 최대 몇회 지급되나요")))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.getDetails()).containsEntry("reason", "DUPLICATE_QUESTION"));
    }

    @Test
    void returnsWarningsForSimilarQuestionsWithoutBlockingTheyCanBeConfirmed() {
        String question = "암 치료비는 최초 진단일부터 최대 몇 회까지 지급되나요?";
        var warnings = RuleBasedManualQuestionValidator.warnings(question, List.of("암 치료비는 최초 진단일부터 최대 몇 회 지급되나요?"));
        assertThat(warnings).singleElement().satisfies(warning -> {
            assertThat(warning.code()).isEqualTo("HIGH_SIMILARITY");
            assertThat(warning.similarity()).isGreaterThanOrEqualTo(90);
        });
    }

    @Test
    void returnsPossibleDuplicateWarningBetween75And90Percent() {
        String question = "암 입원비는 1회 입원당 최대 며칠까지 지급되나요?";
        var warnings = RuleBasedManualQuestionValidator.warnings(question, List.of("암 입원비는 1회 입원당 최대 며칠까지 지급합니까?"));
        assertThat(warnings).singleElement().satisfies(warning -> {
            assertThat(warning.code()).isEqualTo("POSSIBLE_DUPLICATE");
            assertThat(warning.similarity()).isBetween(75, 89);
        });
    }

    @Test
    void doesNotTreatTheQuestionItselfAsADuplicateWhenTheCallerExcludesIt() {
        assertThat(RuleBasedManualQuestionValidator.warnings("암 치료비는 최대 몇 회 지급되나요?", List.of()))
                .isEmpty();
    }
}
