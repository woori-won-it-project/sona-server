package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.experiment.application.RevisedPageFollower.Part;
import java.util.List;
import org.junit.jupiter.api.Test;

class RevisedPageFollowerTest {

    /** V1 이 1·3쪽을 읽음. 1쪽 끝 글이 수정하면서 2쪽 첫머리로 밀렸다 (검수 115 Q4: 44쪽 → 45쪽) */
    private static final List<Part> PREVIOUS = List.of(
            new Part(1, "가입 안내입니다.\n보장은 90일 뒤 시작합니다.\n입원은 120일까지 지급합니다."),
            new Part(3, "해지 환급금은 적습니다.\n갱신 때 보험료가 오릅니다."));

    @Test
    void followsTextPushedToNextPageWithInsertedSentence() {
        List<String> pages = List.of(
                "가입 안내입니다.\n보장은 90일 뒤 시작합니다.",
                "⚠ 꼭 확인하세요: 입원은 한 번에 최대 120일입니다.\n입원은 120일까지 지급합니다.\n" + "다른 특약의 입원은 180일까지 지급합니다.",
                "해지 환급금은 적습니다.\n갱신 때 보험료가 오릅니다.");

        var parts = RevisedPageFollower.follow(PREVIOUS, pages);

        assertThat(parts).extracting(Part::page).containsExactly(1, 2, 3);
        assertThat(parts.get(1).content())
                .contains("⚠ 꼭 확인하세요")
                .contains("입원은 120일까지 지급합니다.")
                // V1 이 따로 읽은 1쪽과 3쪽 사이의 다른 글은 더 읽히지 않는다
                .doesNotContain("다른 특약");
        // 쪽 전체를 읽으면 쪽 글을 그대로 둔다
        assertThat(parts.get(2).content()).isEqualTo(pages.get(2));
    }

    @Test
    void doesNotReadPagesBetweenSeparatelyReadPages() {
        List<String> pages = List.of(
                "가입 안내입니다.\n보장은 90일 뒤 시작합니다.\n입원은 120일까지 지급합니다.",
                "다른 특약의 입원은 180일까지 지급합니다.\n다른 특약의 수술비는 따로 지급합니다.",
                "해지 환급금은 적습니다.\n갱신 때 보험료가 오릅니다.");

        assertThat(RevisedPageFollower.follow(PREVIOUS, pages))
                .extracting(Part::page)
                .containsExactly(1, 3);
    }

    @Test
    void readsEditedRowInsteadOfSameRowInRepeatedTable() {
        // 검수 115 V5 Q6: 20쪽(L1 표) 칸에 주)를 붙였는데, 21쪽(L2 표)의 똑같은 칸을 읽었다 (이슈 #242)
        String table = "■ 급부명: 암중환자실치료비\n"
                + "지급사유: 암의 직접적인 치료를 목적으로 중환자실 치료를 받았을 때\n"
                + "지급금액: 특약 보험가입금액의 50% (다만, 1년 미만에 지급사유 발생시 25%를지급함)\n"
                + "■ 급부명: 기타피부암중환자실치료비\n"
                + "지급사유: 기타피부암의 직접적인 치료를 목적으로 중환자실 치료를 받았을 때\n"
                + "지급금액: 특약 보험가입금액의 10% (다만, 1년 미만에 지급사유 발생시 5%를지급함)";
        String edited = table.replace("25%를지급함)", "25%를지급함) 주) 1년 미만에 지급사유가 발생하면 25%를 지급함");
        List<Part> previous = List.of(new Part(1, "[L1 표]\n" + table));

        var parts = RevisedPageFollower.follow(previous, List.of("[L1 표]\n" + edited, "[L2 표]\n" + table));

        assertThat(parts).extracting(Part::page).containsExactly(1);
        assertThat(parts.get(0).content()).contains("주) 1년 미만에");
    }

    @Test
    void returnsNothingWhenNoSentenceIsKept() {
        assertThat(RevisedPageFollower.follow(PREVIOUS, List.of("완전히 새 문서입니다.", "모두 다시 썼습니다.")))
                .isEmpty();
        assertThat(RevisedPageFollower.follow(List.of(new Part(2, null)), List.of("가입 안내입니다.")))
                .isEmpty();
    }
}
