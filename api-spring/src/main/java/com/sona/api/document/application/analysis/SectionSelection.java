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

    /** 지급사유 장을 찾았는지. 못 찾으면 장 구조가 없는 문서로 보고 {@link #byPage} 로 대신 고른다 (이슈 #124) */
    static boolean hasPayoutChapter(SectionScope.Result scope) {
        return scope.with(Decision.ALWAYS).stream()
                .anyMatch(j -> j.block().chapterTitle().contains(SectionBlocks.PAYOUT_CHAPTER_KEYWORD));
    }

    /**
     * 장 구조가 없는 문서(예: 4쪽짜리 상품설명서)용 대체 경로. 쪽마다 블록 하나로 만들어 앞쪽부터 한도까지 넣는다. 쪽이 블록 단위라 최종 고르기의 "특약당 최대 개수"도
     * 쪽 기준으로 나뉜다.
     */
    static List<Block> byPage(List<SectionText.Line> lines, int budget) {
        var pages = new java.util.LinkedHashMap<Integer, StringBuilder>();
        for (var line : lines) {
            var text = pages.computeIfAbsent(line.page(), p -> new StringBuilder());
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(line.text());
        }
        var blocks = new ArrayList<Block>();
        int total = 0;
        for (var page : pages.entrySet()) {
            var block = new Block(
                    SectionBlocks.Kind.CHAPTER,
                    0,
                    "",
                    page.getKey() + "쪽",
                    page.getKey(),
                    page.getKey(),
                    page.getValue().toString());
            if (total + block.chars() > budget) {
                break;
            }
            blocks.add(block);
            total += block.chars();
        }
        return List.copyOf(blocks);
    }
}
