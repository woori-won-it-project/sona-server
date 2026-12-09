package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TableNoteLinkerTest {

    /** 줄바꿈된 주)는 다음 '주)' 줄이나 원래 줄 전까지 한 블록이다 */
    @Test
    void blockRunsUntilNextNoteOrOriginalLine() {
        List<String> lines = List.of("주) 암수술비: 1년 미만이면", "가입금액의 50%를", "※ 드립니다.", "주) 암입원비: 하루 3만원", "원래 줄", "새 줄");
        int[] origin = {-1, -1, -1, -1, 0, -1};

        var blocks = TableNoteLinker.blocks(lines, origin, null);

        assertThat(blocks)
                .extracting(TableNoteLinker.Block::start, TableNoteLinker.Block::end, TableNoteLinker.Block::head)
                .containsExactly(tuple(0, 2, "암수술비"), tuple(3, 3, "암입원비"));
    }

    /** 원래 있던 주) 줄은 블록이 아니다 */
    @Test
    void skipsOriginalNotes() {
        assertThat(TableNoteLinker.blocks(List.of("주) 원래 있던 주)"), new int[] {0}, null))
                .isEmpty();
    }

    /** 묶음 주): 블록 안 어디에 급부명이 있어도 잇고, 한 블록을 여러 문항이 함께 쓴다 (든든 "주) 검사비: 급여 MRI검사비 …, 급여 CT검사비 …") */
    @Test
    void bundledNoteIsSharedByQuestionsNamedInside() {
        List<String> lines = page("주) 검사비: 급여 MRI검사비 5만원*, 급여 CT검사비 5만원은 연간 1회입니다.");

        var linked = link(lines, target("급여 MRI검사비", "5만원"), target("급여 CT검사비", "5만원"), target("급여 골밀도검사비", "5만원"));

        assertThat(linked.get(0).lines()).containsExactly(1);
        assertThat(linked.get(0).how()).isEqualTo("블록에 급부명");
        assertThat(linked.get(1).lines()).containsExactly(1);
        // 금액만 같은 급부는 급부명으로 잡힌 블록을 받지 않는다
        assertThat(linked.get(2).lines()).isEmpty();
    }

    /** 머리와 같음 > 머리에 포함 > 블록 안에 포함 */
    @Test
    void prefersHeadEqualThenHeadThenBody() {
        List<String> lines = page("주) 다른 안내: 암수술비는 1년 미만이면 절반입니다.", "주) 슬림형 암수술비: 5만원입니다.", "주) 암수술비 : 1년 이후는 전액입니다.");

        var linked = link(lines, target("암수술비", "50%"));

        assertThat(linked.get(0).lines()).containsExactly(3);
        assertThat(linked.get(0).how()).isEqualTo("머리=급부명");
    }

    /** 괄호 안까지 같은 급부명을 먼저, 없으면 괄호 앞 이름 ("암진단비 (대장암제외)") */
    @Test
    void prefersFullNameWithParenthesesOverBaseName() {
        List<String> lines = page("주) 암진단비: 기본 안내입니다.", "주) 암진단비(대장암제외): 대장암은 받지 못합니다.");

        var full = link(lines, target("암진단비 (대장암제외)", "1,000만원"));
        var base = link(page("주) 암진단비: 기본 안내입니다."), target("암진단비 (대장암제외)", "1,000만원"));

        assertThat(full.get(0).lines()).containsExactly(2);
        assertThat(base.get(0).lines()).containsExactly(1);
        assertThat(base.get(0).how()).isEqualTo("머리=급부명(괄호 앞)");
    }

    /** "■ 구분: 입원 (…)" 은 열 이름을 떼고 "입원" 으로 찾는다 */
    @Test
    void stripsColumnLabelFromBenefit() {
        var linked = link(page("주) 입원: 실제 본인부담금의 80%를 보상합니다."), target("구분: 입원 (입원실료, 입원제비용, 입원수술비)", "80%"));

        assertThat(linked.get(0).lines()).containsExactly(1);
        assertThat(linked.get(0).how()).isEqualTo("머리=급부명(괄호 앞)");
    }

    /** 긴 이름(갑상선암진단비)이 있는 블록에서 짧은 이름(암진단비)은 머리와 정확히 같을 때만 */
    @Test
    void shorterNameNeedsExactHeadWhenLongerNameIsPresent() {
        List<String> lines = page("주) 갑상선암진단비: 갑상선암진단비는 암진단비와 별개로 200만원입니다.", "주) 암진단비: 1,000만원입니다.");

        var linked = link(lines, target("갑상선암진단비", "200만원"), target("암진단비", "1,000만원"));

        assertThat(linked.get(0).lines()).containsExactly(1);
        assertThat(linked.get(1).lines()).containsExactly(2);
    }

    /** 괄호까지 붙인 이름이 긴 이름 안에 걸려도 같다: "갑상선암 진단비 대장암제외형…" 안의 "암진단비(대장암제외)" (다시온 8쪽) */
    @Test
    void fullNameInsideLongerNameIsNotAMatch() {
        List<String> lines = page("주) 갑상선암 진단비 대장암제외형에서의 갑상선암 진단비는 1년 이상이면 200만원입니다.");

        var linked = link(lines, target("암진단비 (대장암제외)", "1,000만원"), target("갑상선암진단비", "200만원"));

        assertThat(linked.get(0).lines()).isEmpty();
        assertThat(linked.get(1).lines()).containsExactly(1);
    }

    /** 짧은 이름이 긴 이름 밖에도 따로 적혀 있으면 인정한다 (든든 6쪽: "급여 창상봉합술치료비 …, 급여 창상봉합술치료비(안면부) …") */
    @Test
    void shorterNameWrittenSeparatelyStillMatches() {
        List<String> lines = page("주) 치료비: 급여 창상봉합술치료비 5만원*, 급여 창상봉합술치료비(안면부) 10만원* (연간 3회한).");

        var linked = link(lines, target("급여 창상봉합술치료비", "5만원"), target("급여 창상봉합술치료비(안면부)", "10만원"));

        assertThat(linked.get(0).lines()).containsExactly(1);
        assertThat(linked.get(1).lines()).containsExactly(1);
    }

    /** 금액 단계: 한 블록에 두 문항의 금액이 다 있으면 블록에서 먼저 나온 금액의 문항 하나만 */
    @Test
    void amountOnlyBlockGoesToOneQuestion() {
        List<String> lines = page("주) 비급여는 실제 부담액의 70%, 병실료는 50%를 보상합니다.");

        var linked = link(lines, target("", "70%"), target("", "50%"));

        assertThat(linked.get(0).lines()).containsExactly(1);
        assertThat(linked.get(0).how()).isEqualTo("금액");
        assertThat(linked.get(1).lines()).isEmpty();
    }

    /** 다른 쪽 블록은 급부명이 맞아도 잇지 않는다. 수정 제안의 주)는 쪽과 상관없이 잇는다 */
    @Test
    void otherPageOnlyThroughSuggestion() {
        List<String> lines = List.of("원래 줄", "주) 암수술비: 1년 안에는 50%만 받습니다.");
        int[] origin = {0, -1};
        List<Integer> pages = List.of(1, 2);
        var byName = new TableNoteLinker.Target(0, 1, null, "암수술비", Set.of("50%"));
        var bySuggestion = new TableNoteLinker.Target(0, 1, "표 글\n주) 암수술비 1년 안에는 50%만  받습니다.", "암수술비", Set.of("50%"));

        var linked = TableNoteLinker.link(lines, origin, pages, List.of(byName, bySuggestion));

        assertThat(linked.get(0).lines()).isEmpty();
        assertThat(linked.get(1).lines()).containsExactly(1);
        assertThat(linked.get(1).how()).isEqualTo("제안 주)");
    }

    /** 0번 줄은 원래 줄, 그 뒤는 모두 1쪽의 새 줄 */
    private static List<String> page(String... notes) {
        var lines = new java.util.ArrayList<String>();
        lines.add("원래 표 줄");
        lines.addAll(Arrays.asList(notes));
        return lines;
    }

    private static TableNoteLinker.Target target(String benefit, String amount) {
        return new TableNoteLinker.Target(0, 1, null, benefit, Set.of(amount));
    }

    private static List<TableNoteLinker.Linked> link(List<String> lines, TableNoteLinker.Target... targets) {
        int[] origin = new int[lines.size()];
        Arrays.fill(origin, -1);
        origin[0] = 0;
        return TableNoteLinker.link(lines, origin, Collections.nCopies(lines.size(), 1), List.of(targets));
    }
}
