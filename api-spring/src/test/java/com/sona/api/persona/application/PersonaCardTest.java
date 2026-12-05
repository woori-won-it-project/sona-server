package com.sona.api.persona.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.persona.domain.FinancialLiteracy;
import org.junit.jupiter.api.Test;

class PersonaCardTest {

    private static final String CARD = "[당신은 이런 사람입니다]\n...\n메모 습관: 큰 줄기 위주로 적는다.";

    @Test
    void 경고문_기억_문장은_글에_경고_줄이_있을_때만_붙는다() {
        String withWarn = "⚠️ 꼭 확인하세요: 1회 입원당 120일까지만 지급됩니다.\n지급 사유 ...";
        String plain = "암직접치료입원급여금의 지급일수는 1회 입원당 120일을 최고한도로 합니다.";

        assertThat(PersonaCard.withWarnClause(CARD, FinancialLiteracy.MEDIUM, withWarn))
                .startsWith(CARD)
                .contains("숫자까지 적는 것은 그중 한두 개뿐");
        assertThat(PersonaCard.withWarnClause(CARD, FinancialLiteracy.LOW, withWarn))
                .contains("'이런 경고가 있었다'는 정도로 기억");
        assertThat(PersonaCard.withWarnClause(CARD, FinancialLiteracy.MEDIUM, plain))
                .isEqualTo(CARD);
    }

    @Test
    void 상은_경고문_기억_문장이_없다() {
        assertThat(PersonaCard.withWarnClause(CARD, FinancialLiteracy.HIGH, "⚠️ 꼭 확인하세요: ..."))
                .isEqualTo(CARD);
    }

    @Test
    void 답하는_습관은_상과_하만_있다() {
        assertThat(PersonaCard.answerHabit(FinancialLiteracy.HIGH)).contains("하나씩 대조");
        assertThat(PersonaCard.answerHabit(FinancialLiteracy.LOW)).contains("감으로");
        assertThat(PersonaCard.answerHabit(FinancialLiteracy.MEDIUM)).isNull();
    }

    @Test
    void 메모_습관은_단계마다_숫자를_적는_정도가_다르다() {
        assertThat(PersonaCard.memoHabit(FinancialLiteracy.HIGH)).contains("빠짐없이");
        assertThat(PersonaCard.memoHabit(FinancialLiteracy.MEDIUM)).contains("2~3개만");
        assertThat(PersonaCard.memoHabit(FinancialLiteracy.LOW)).contains("이해한 숫자", "한 가지 정도", "보장·조건과 함께");
    }
}
