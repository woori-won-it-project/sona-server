package com.sona.api.document.application.analysis;

import com.sona.api.document.application.analysis.SectionBlocks.Block;
import com.sona.api.document.application.analysis.SectionBlocks.Kind;
import java.util.ArrayList;
import java.util.List;

/**
 * section 방식 읽을 범위 판정 1단계 (이슈 #84). 블록마다 항상 넣기 / 특약 점수 후보 / 빼기 를 정하고 이유를 남긴다.
 * 특약 점수(2단계)와 13,000자 고르기(3단계)는 후보를 받아 이어서 한다.
 *
 * <ul>
 *   <li>빼기: 머리 줄에 (L2) (가입 유형만 다르고 글이 거의 같은 (L1) 이 있음), 배당·해약환급금 장, 혼자 6,000자(공백 제외) 넘는 특약,
 *       표지·보험료 산출기초·보험가격지수처럼 지급 쟁점과 관계없는 장
 *   <li>항상 넣기: 상품 특이사항·가입 자격 장, 지급사유 장의 머리말과 하위 제목(가·나·다, 공통 지급제한 포함), 주계약
 *   <li>특약 점수 후보: 위에 해당하지 않는 특약
 * </ul>
 */
final class SectionScope {
    static final int MAX_BLOCK_CHARS = 6_000;

    private SectionScope() {}

    enum Decision {
        ALWAYS,
        CANDIDATE,
        EXCLUDED
    }

    enum Reason {
        ESSENTIAL,
        RIDER_CANDIDATE,
        L2_DUPLICATE,
        DIVIDEND,
        SURRENDER_VALUE,
        TOO_LONG,
        OUT_OF_SCOPE
    }

    record Judged(Block block, Decision decision, Reason reason) {}

    record Result(List<Judged> blocks) {
        Result {
            blocks = List.copyOf(blocks);
        }

        List<Judged> with(Decision decision) {
            return blocks.stream().filter(j -> j.decision() == decision).toList();
        }

        long count(Reason reason) {
            return blocks.stream().filter(j -> j.reason() == reason).count();
        }

        int chars(Decision decision) {
            return with(decision).stream().mapToInt(j -> j.block().chars()).sum();
        }

        /** 예외 숫자를 셀 "남은 글 전체": 빼기 블록((L2) 포함)을 뺀 블록 글 (동하 방식) */
        String remainingText() {
            return blocks.stream()
                    .filter(j -> j.decision() != Decision.EXCLUDED)
                    .map(j -> j.block().text())
                    .collect(java.util.stream.Collectors.joining("\n"));
        }

        int length(Decision decision) {
            return with(decision).stream().mapToInt(j -> j.block().length()).sum();
        }
    }

    static Result judge(List<Block> blocks) {
        var judged = new ArrayList<Judged>();
        for (Block block : blocks) {
            judged.add(judge(block));
        }
        return new Result(judged);
    }

    static Judged judge(Block block) {
        String chapter = block.chapterTitle();
        if (block.kind() == Kind.PREFACE) {
            return new Judged(block, Decision.EXCLUDED, Reason.OUT_OF_SCOPE);
        }
        if (chapter.contains("배당")) {
            return new Judged(block, Decision.EXCLUDED, Reason.DIVIDEND);
        }
        if (chapter.contains("해약환급금")) {
            return new Judged(block, Decision.EXCLUDED, Reason.SURRENDER_VALUE);
        }
        if (chapter.contains("특이사항") || chapter.contains("가입자격")) {
            return new Judged(block, Decision.ALWAYS, Reason.ESSENTIAL);
        }
        if (!chapter.contains(SectionBlocks.PAYOUT_CHAPTER_KEYWORD)) {
            return new Judged(block, Decision.EXCLUDED, Reason.OUT_OF_SCOPE);
        }
        return switch (block.kind()) {
            case CHAPTER, SUBSECTION, MAIN -> new Judged(block, Decision.ALWAYS, Reason.ESSENTIAL);
            case RIDER -> {
                if (block.title().contains("(L2)")) {
                    yield new Judged(block, Decision.EXCLUDED, Reason.L2_DUPLICATE);
                }
                if (block.chars() > MAX_BLOCK_CHARS) {
                    yield new Judged(block, Decision.EXCLUDED, Reason.TOO_LONG);
                }
                yield new Judged(block, Decision.CANDIDATE, Reason.RIDER_CANDIDATE);
            }
            case PREFACE -> new Judged(block, Decision.EXCLUDED, Reason.OUT_OF_SCOPE);
        };
    }
}
