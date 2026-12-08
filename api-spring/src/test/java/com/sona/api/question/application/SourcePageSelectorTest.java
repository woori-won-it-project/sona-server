package com.sona.api.question.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SourcePageSelectorTest {

    @Test
    void keepsEveryPageWhenTheDocumentFitsTheLimit() {
        var pages = List.of("첫 쪽", "둘째 쪽", "셋째 쪽");

        assertThat(SourcePageSelector.select("암 수술비는 얼마인가요?", pages, 1_000)).containsExactly(1, 2, 3);
    }

    @Test
    void picksTheRiderNamedInTheQuestionAndItsNextPage() {
        var pages = new ArrayList<String>();
        for (int i = 0; i < 40; i++) {
            pages.add("무배당 암진단특약 약관\n보험금은 진단 확정 시 지급합니다. " + "본문 ".repeat(40));
        }
        pages.set(29, "무배당 암수술특약 약관\n암수술비 1회당 보험가입금액을 지급합니다. " + "본문 ".repeat(40));
        pages.set(30, "무배당 암수술특약 약관\n(표 계속) 수술 1회당 지급금액 " + "본문 ".repeat(40));
        int pageChars = pages.get(29).length();

        var selected = SourcePageSelector.select("암수술특약에서 수술 1회당 금액은 얼마인가요?", pages, pageChars * 3);

        assertThat(selected).contains(30, 31).hasSizeLessThanOrEqualTo(3);
        assertThat(selected).isSorted();
    }

    @Test
    void neverGoesOverTheCharacterLimit() {
        var pages = new ArrayList<String>();
        for (int i = 0; i < 100; i++) {
            var rider = i % 2 == 0 ? "무배당 암수술특약 약관\n암수술비 지급 " : "무배당 암진단특약 약관\n진단비 지급 ";
            pages.add(rider + "가".repeat(900));
        }

        var selected = SourcePageSelector.select("암수술비는 얼마인가요?", pages, 5_000);

        int chars =
                selected.stream().mapToInt(page -> pages.get(page - 1).length()).sum();
        assertThat(chars).isLessThanOrEqualTo(5_000);
        assertThat(selected).isNotEmpty();
    }

    @Test
    void fallsBackToTheFirstPagesWhenNoPageStandsOut() {
        var pages = new ArrayList<String>();
        for (int i = 0; i < 10; i++) {
            pages.add("같은 내용 " + "가".repeat(100));
        }

        assertThat(SourcePageSelector.select("해지환급금은 얼마인가요?", pages, 350)).containsExactly(1, 2, 3);
    }

    @Test
    void dropsQuestionEndingsAndParticles() {
        assertThat(SourcePageSelector.terms("암수술특약에서 금액은 얼마인가요?"))
                .contains("암수", "수술", "술특", "특약", "금액")
                .doesNotContain("얼마", "인가", "가요", "약에", "액은");
    }
}
