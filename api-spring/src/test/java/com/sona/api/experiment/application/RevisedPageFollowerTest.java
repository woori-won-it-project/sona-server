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
    void returnsNothingWhenNoSentenceIsKept() {
        assertThat(RevisedPageFollower.follow(PREVIOUS, List.of("완전히 새 문서입니다.", "모두 다시 썼습니다.")))
                .isEmpty();
        assertThat(RevisedPageFollower.follow(List.of(new Part(2, null)), List.of("가입 안내입니다.")))
                .isEmpty();
    }
}
