package com.sona.api.persona.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 답할 때 본 메모 줄 번호: 화면과 같은 방식으로 줄을 나눠 번호를 붙이고, 있는 줄 번호만 받는다 */
class MemoLineNumbersTest {

    @Test
    void 메모_줄은_빈_줄을_빼고_앞의_대시를_떼어_1부터_번호를_붙인다() {
        List<String> lines = LlmPersonaAi.memoLines("- 암수술비 최초 500만원\n\n- 입원 1회 120일\n");

        assertThat(lines).containsExactly("암수술비 최초 500만원", "입원 1회 120일");
        assertThat(LlmPersonaAi.numbered(lines)).isEqualTo("1. 암수술비 최초 500만원\n2. 입원 1회 120일");
    }

    @Test
    void 없는_줄_번호와_겹치는_번호는_빼고_세_개까지만_받는다() {
        assertThat(LlmPersonaAi.validLines(Arrays.asList(2, 0, 9, 2, null, 1, 3, 4), 5))
                .containsExactly(2, 1, 3);
        assertThat(LlmPersonaAi.validLines(null, 5)).isEmpty();
    }
}
