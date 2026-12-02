package com.sona.api.document.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class GuidePageSelectorTest {

    /** 10쪽, 쪽마다 100자 */
    private static final List<String> PAGES = IntStream.rangeClosed(1, 10)
            .mapToObj(i -> String.valueOf((char) ('a' + i)).repeat(100))
            .toList();

    @Test
    void 근거_쪽은_반드시_넣고_가까운_쪽부터_분량까지_채운다() {
        // 근거 3·8쪽 (200자) + 거리 1인 2·4·7·9쪽 (400자) = 600자에서 멈춘다
        assertThat(GuidePageSelector.select(PAGES, List.of(8, 3), 650)).containsExactly(2, 3, 4, 7, 8, 9);
    }

    @Test
    void 근거_쪽만으로_분량을_넘어도_근거_쪽은_모두_넣는다() {
        assertThat(GuidePageSelector.select(PAGES, List.of(1, 5, 10), 150)).containsExactly(1, 5, 10);
    }

    @Test
    void 근거_쪽이_없으면_앞에서부터_분량까지() {
        assertThat(GuidePageSelector.select(PAGES, List.of(), 300)).containsExactly(1, 2, 3);
    }

    @Test
    void 범위_밖이나_빈_쪽은_고르지_않는다() {
        var pages = List.of("a".repeat(100), "", "c".repeat(100));
        assertThat(GuidePageSelector.select(pages, List.of(2, 7), 1000)).containsExactly(1, 3);
    }

    @Test
    void 들어가지_않는_긴_쪽은_건너뛰고_다음_쪽을_넣는다() {
        var pages = List.of("a".repeat(100), "b".repeat(1000), "c".repeat(100), "d".repeat(100));
        assertThat(GuidePageSelector.select(pages, List.of(3), 300)).containsExactly(1, 3, 4);
    }
}
