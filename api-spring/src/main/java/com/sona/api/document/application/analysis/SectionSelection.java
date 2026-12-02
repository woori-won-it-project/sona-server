package com.sona.api.document.application.analysis;

import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.document.application.analysis.SectionRiderScoring.RiderScore;
import com.sona.api.document.application.analysis.SectionScope.Decision;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToIntFunction;

/**
 * section 방식 읽을 범위 최종 고르기 (이슈 #84). 항상 넣기 블록을 먼저 넣고, 쟁점이 확인된 특약을 점수 순(같으면 문서 순서)으로 한도까지 넣는다.
 * 한도를 넘는 특약은 건너뛰고 다음 특약을 본다. 글자 수는 공백 제외({@link #SIZE})로 확정 (동하 방식 비교, 이슈 #84).
 * 측정 도구는 비교용으로 공백 포함 기준도 함께 남긴다.
 */
final class SectionSelection {
    static final int CHAR_BUDGET = 13_000;
    /** 13,000자 세는 기준: 공백·줄바꿈 제외 */
    static final ToIntFunction<Block> SIZE = Block::chars;

    private SectionSelection() {}

    record Selected(List<Block> always, List<RiderScore> riders, int total, int ridersTotal) {
        Selected {
            always = List.copyOf(always);
            riders = List.copyOf(riders);
        }
    }

    static Selected select(SectionScope.Result scope, List<RiderScore> scores, int budget, ToIntFunction<Block> size) {
        var always = scope.with(Decision.ALWAYS).stream()
                .map(SectionScope.Judged::block)
                .toList();
        int total = always.stream().mapToInt(size).sum();
        var order = scores.stream()
                .filter(RiderScore::hasIssues)
                .sorted(Comparator.comparingInt(RiderScore::score)
                        .reversed()
                        .thenComparingInt(s -> s.block().startPage()))
                .toList();
        var chosen = new ArrayList<RiderScore>();
        int riders = 0;
        for (var score : order) {
            int add = size.applyAsInt(score.block());
            if (total + add <= budget) {
                chosen.add(score);
                total += add;
                riders += add;
            }
        }
        return new Selected(always, chosen, total, riders);
    }
}
