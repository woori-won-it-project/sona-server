package com.sona.api.persona.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class SentenceAlignerTest {

    @Test
    void 같은_문장은_제자리를_고친_문장은_원래_문장을_새_경고_줄은_없음을_가리킨다() {
        List<String> before = List.of(
                "암 진단비는 3,000만원을 지급합니다.", "(다만, 1년 미만에 재해 이외의 원인으로 지급사유가 발생하면 50%를 지급합니다.)", "갱신할 때 보험료가 오를 수 있습니다.");
        List<String> after = List.of(
                "암 진단비는 3,000만원을 지급합니다.",
                "⚠️ 꼭 확인하세요: 가입 후 1년 미만이면 50%만 지급합니다.",
                "1년 미만에 재해 이외의 원인으로 지급사유가 발생하면 50%를 지급합니다.",
                "갱신할 때 보험료가 오를 수 있습니다.");

        assertThat(SentenceAligner.align(before, after)).containsExactly(0, -1, 1, 2);
    }

    @Test
    void 한_문장을_둘로_나누면_둘_다_원래_문장을_가리킨다() {
        List<String> before = List.of("입원급여금은 1회 입원당 120일을 최고한도로 하며 통원은 연간 30회까지 지급합니다.");
        List<String> after = List.of("입원급여금은 1회 입원당 120일을 최고한도로 지급합니다.", "통원은 연간 30회까지 지급합니다.");

        assertThat(SentenceAligner.align(before, after)).containsExactly(0, 0);
    }

    @Test
    void 비슷한_원래_문장이_없으면_새_문장이다() {
        assertThat(SentenceAligner.align(List.of("보험료는 매월 냅니다."), List.of("전혀 다른 안내 문장입니다.")))
                .containsExactly(-1);
    }
}
