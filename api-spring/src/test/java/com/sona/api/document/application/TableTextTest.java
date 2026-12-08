package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TableTextTest {

    /** 검수 103 Q4 근거: 칸마다 붙은 "지급금액:" 을 한 줄로 묶고 칸을 줄마다 나눈다 (이슈 #209) */
    @Test
    void groupsRepeatedColumnTitle() {
        String text = "지급금액: 최초계약의계약일로부터 1년 이상 → 특약보험가입금액 "
                + "지급금액: 최초계약의계약일로부터 181일 이상 ~ 1년 미만 → 특약보험가입금액의 50% "
                + "지급금액: 최초계약의계약일로부터 180일 경과 이내 → 특약보험가입금액의 25% 주)";

        assertThat(TableText.readable(text))
                .isEqualTo("[지급금액]\n"
                        + "최초계약의계약일로부터 1년 이상 → 특약보험가입금액\n"
                        + "최초계약의계약일로부터 181일 이상 ~ 1년 미만 → 특약보험가입금액의 50%\n"
                        + "최초계약의계약일로부터 180일 경과 이내 → 특약보험가입금액의 25% 주)");
    }

    @Test
    void keepsTextBeforeFirstTitleAndAddedNote() {
        String text = "■ 급부명: 암수술비\n  지급금액: 1년 이상 → 100%\n  지급금액: 1년 미만 → 50%\n주) 1년 미만이면 절반만 지급합니다.";

        assertThat(TableText.readable(text))
                .isEqualTo("■ 급부명: 암수술비\n[지급금액]\n1년 이상 → 100%\n1년 미만 → 50%\n주) 1년 미만이면 절반만 지급합니다.");
    }

    @Test
    void leavesSingleTitleAndSentencesAsTheyAre() {
        String single = "지급금액: 특약 보험가입금액의 10% (다만, 1년 미만에 지급사유 발생시 5%를지급함)";
        String qa = "Q : 표준체 계약전환제도는 무엇입니까? A : ① 계약일로부터 1 년이후 전환하는 제도입니다.";

        assertThat(TableText.readable(single)).isEqualTo(single);
        assertThat(TableText.readable(qa)).isEqualTo(qa);
        assertThat(TableText.readable(null)).isNull();
    }
}
