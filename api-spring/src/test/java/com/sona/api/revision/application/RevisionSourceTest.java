package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.document.domain.Clause;
import com.sona.api.experiment.application.GuideTextReader;
import com.sona.api.persona.engine.SentenceSplitter;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** 수정 제안 근거: 쪽수는 문장 위치로, 표 칸이면 표 방식으로 고치라고 알린다 (이슈 #173) */
class RevisionSourceTest {

    private static Clause clause(int page, String content) {
        return Clause.builder()
                .content(content)
                .startPage(page)
                .endPage(page)
                .sequence(page)
                .build();
    }

    @Test
    void 쪽수는_짧은_표_조각을_글자로_찾지_않고_문장_위치로_찾는다() {
        // 6쪽 표에도 "최초계약의" 가 먼저 나온다. 근거는 41쪽 다빈치 표의 칸
        List<Clause> clauses = List.of(
                clause(6, "계속받는항암약물치료비\n특약 보험가입금액\n(다만, 최초계약의 경우 계약일로부터 1년미만에 50%)"),
                clause(41, "암다빈치\n로봇수술비Ⅰ\n최초계약의\n계약일로부터\n180일 경과 이내\n특약보험가입금액의\n25%\n주)"));
        List<String> sentences = SentenceSplitter.split(
                clauses.stream().map(GuideTextReader::clauseText).collect(Collectors.joining("\n")));
        int first = sentences.indexOf("최초계약의");

        assertThat(RevisionSuggestionService.pageOf(clauses, sentences, first, "최초계약의 계약일로부터 180일 경과 이내"))
                .isEqualTo(41);
    }

    @Test
    void 문장_수가_맞지_않으면_근거_전체_글로_찾는다() {
        List<Clause> clauses = List.of(clause(3, "보험료는 매월 냅니다."), clause(9, "입원 1일당 3만원을 지급합니다."));

        assertThat(RevisionSuggestionService.pageOf(clauses, List.of("다른 글"), 0, "입원 1일당 3만원을 지급합니다."))
                .isEqualTo(9);
    }

    @Test
    void 표_칸_근거를_알아본다() {
        // 칸 단위로 읽은 표 (#169)
        assertThat(RevisionSuggestionService.tableCell(
                        "지급금액: 최초 500만원, 2회이후 150만원", "지급사유: 수술을 받았을 때", "■ 급부명: 소액암수술비"))
                .isTrue();
        // 예전처럼 글자만 뽑은 표 조각
        assertThat(RevisionSuggestionService.tableCell("최초계약의 계약일로부터 180일 경과 이내 특약보험가입금액의 25%", "특약보험가입금액의 50%", "주)"))
                .isTrue();
        // 금액으로 끝나는 표 조각 ("원" 은 문장 끝이 아니다)
        assertThat(RevisionSuggestionService.tableCell("최초 2회이후 500만원 150만원", "최초", "(수술 1회당, 다만, 1년 미만에 50%지급)"))
                .isTrue();
        // 본문 문장
        assertThat(RevisionSuggestionService.tableCell(
                        "암 진단비는 계약일로부터 1년 미만이면 50%를 지급합니다.", "이 특약은 암보장개시일 이후 보장합니다.", "갱신할 때 보험료가 오를 수 있습니다."))
                .isFalse();
    }

    private static final String TABLE =
            "지급금액: 최초계약의계약일로부터 181일 이상 ~ 1년 미만 → 특약보험가입금액의 50% " + "지급금액: 최초계약의계약일로부터 180일 경과 이내 → 특약보험가입금액의 25%";

    /** 표 칸 근거는 표를 고쳐 쓰지 않고 AI 답에서 주) 줄만 쓴다 (이슈 #209) */
    @Test
    void 표_칸_수정안은_주_줄만_고른다() {
        String revised = "180일 경과 이내 → 특약보험가입금액의 25%\n주) 최초계약의 계약일부터 180일째 되는 날까지는 25%를 지급합니다.";

        assertThat(RevisionSuggestionService.tableNotes(revised))
                .containsExactly("주) 최초계약의 계약일부터 180일째 되는 날까지는 25%를 지급합니다.");
        assertThat(RevisionSuggestionService.tableNoteProblems(TABLE, RevisionSuggestionService.tableNotes(revised)))
                .isEmpty();
    }

    private static final String FAQ_ANSWER = "A : ① 표준체계약전환제도는 계약일로부터 1 년이후 아래의 조건을 충족할 경우 일반심사 형 상품으로 전환하는 제도입니다.";

    /** 검수 103 Q5: 'Q : / A :' 문답은 표 칸이 아니다 (이슈 #211) */
    @Test
    void 문답_줄은_표_칸으로_보지_않는다() {
        assertThat(RevisionSuggestionService.tableCell(
                        FAQ_ANSWER, "Q : 표준체 계약전환제도는 무엇입니까?", "(1) 전환신청 시 전환 전 계약의 보험료가 정상적으로 납입된 유효한 계약"))
                .isFalse();
        // 표를 읽은 줄은 그대로 표 칸
        assertThat(RevisionSuggestionService.tableCell("지급금액: 특약 보험가입금액의 10%", "지급사유: 중환자실 치료를 받았을 때", "주)"))
                .isTrue();
    }

    /** 검수 103 Q5: 핵심 문구만 남긴 수정안은 숫자·핵심 문구 검사를 통과해도 다시 만든다 (이슈 #211) */
    @Test
    void 문장을_잘라_낸_수정안은_다시_만든다() {
        assertThat(RevisionSuggestionService.sentenceProblems(FAQ_ANSWER, "계약일로부터 1 년이후"))
                .hasSize(2);
        assertThat(RevisionSuggestionService.sentenceProblems(
                        FAQ_ANSWER, "A : ① 표준체계약전환제도는 계약일로부터 1 년이후 아래 조건을 충족하면 일반심사형 상품으로 전환할 수 있는 제도입니다."))
                .isEmpty();
        // 경고 줄은 분량에 넣지 않는다
        assertThat(RevisionSuggestionService.sentenceProblems(
                        FAQ_ANSWER, "⚠️ 꼭 확인하세요: 계약일로부터 1 년이후에만 전환할 수 있습니다.\n계약일로부터 1 년이후 전환합니다."))
                .singleElement()
                .asString()
                .contains("짧습니다");
    }

    @Test
    void 주가_없거나_표를_되풀이하면_다시_만든다() {
        assertThat(RevisionSuggestionService.tableNoteProblems(TABLE, List.of()))
                .singleElement()
                .asString()
                .contains("'주)' 줄이 없습니다");
        assertThat(RevisionSuggestionService.tableNoteProblems(
                        TABLE, List.of("주) 최초계약의계약일로부터 180일 경과 이내 → 특약보험가입금액의 25%")))
                .singleElement()
                .asString()
                .contains("화살표");
        assertThat(RevisionSuggestionService.tableNoteProblems(TABLE, List.of("주) 특약보험가입금액의 25%")))
                .singleElement()
                .asString()
                .contains("되풀이");
    }

    /** 상품요약서 p.20: 같은 "1년 미만" 조건이 여러 급부에 있어 주)에 급부명이 있어야 한다 (이슈 #229) */
    private static final List<String> P20 = List.of(
            "■ 급부명: 암항암방사선치료비",
            "지급사유: 피보험자가 암으로 진단확정 되고 항암방사선치료를 받았을 때",
            "지급금액: 특약 보험가입금액의 100% (다만, 계약일로부터 1년 미만에 지급사유 발생시 특약 보험가입금액의 50%를지급함)",
            "■ 급부명: 암중환자실치료비",
            "지급사유: 피보험자가 암으로 진단확정 되고 중환자실 치료를 받았을 때",
            "지급금액: 특약 보험가입금액의 50% (다만, 계약일로부터 1년 미만에 지급사유 발생시 특약 보험가입금액의 25%를지급함)");

    @Test
    void 근거_바로_위_급부명을_찾는다() {
        assertThat(RevisionSuggestionService.benefit(P20, 5, P20.get(5))).isEqualTo("암중환자실치료비");
        assertThat(RevisionSuggestionService.benefit(P20, 2, P20.get(2))).isEqualTo("암항암방사선치료비");
    }

    @Test
    void 근거_글_안의_급부명을_먼저_쓴다() {
        String evidence = "■ 급부명: 암수술비 지급사유: 암의 직접적인 치료를 목적으로 수술을 받았을 때 지급금액: 최초 500만원";

        assertThat(RevisionSuggestionService.benefit(List.of(), -1, evidence)).isEqualTo("암수술비");
    }

    @Test
    void 급부명이_멀거나_없으면_빈_글() {
        var far = new java.util.ArrayList<String>();
        far.add("■ 급부명: 암진단비");
        for (int i = 0; i < RevisionSuggestionService.BENEFIT_LOOKBACK + 1; i++) {
            far.add("1. 피보험자가 보험기간 중 사망하였을 경우 효력이 없습니다.");
        }
        far.add("지급금액: 특약 보험가입금액");

        assertThat(RevisionSuggestionService.benefit(far, far.size() - 1, far.getLast()))
                .isEmpty();
        assertThat(RevisionSuggestionService.benefit(List.of("본문 문장입니다."), 0, "본문 문장입니다."))
                .isEmpty();
    }

    @Test
    void 주에_급부명이_없으면_다시_만든다() {
        String table = P20.get(5);

        assertThat(RevisionSuggestionService.tableNoteProblems(
                        table, List.of("주) 계약일부터 1년이 되기 전에 지급사유가 생기면 50%가 아니라 25%를 받습니다."), "암중환자실치료비", List.of()))
                .singleElement()
                .asString()
                .contains("급부명");
        assertThat(RevisionSuggestionService.tableNoteProblems(
                        table,
                        List.of("주) 암중환자실치료비: 계약일부터 1년이 안 돼 중환자실 치료를 받으면 특약 보험가입금액의 25%를 받습니다."),
                        "암중환자실치료비",
                        List.of()))
                .isEmpty();
    }

    /** 검수 9 Q1: 주)가 표 칸 괄호 글을 그대로 옮겨 붙였다 (이슈 #229) */
    @Test
    void 주가_표_칸_글을_옮겨_붙이면_다시_만든다() {
        String table = P20.get(5);
        String copied = "주) 암중환자실치료비: 1년 안이면 25%이며, 계약일로부터 1년 미만에 지급사유 발생시 특약 보험가입금액의 25%를지급함.";

        assertThat(RevisionSuggestionService.tableNoteProblems(table, List.of(copied), "암중환자실치료비", List.of()))
                .singleElement()
                .asString()
                .contains("옮겨 붙였습니다");
        // 그대로 둘 문구는 옮겨도 된다
        assertThat(RevisionSuggestionService.tableNoteProblems(
                        table, List.of(copied), "암중환자실치료비", List.of("계약일로부터 1년 미만에 지급사유 발생시 특약 보험가입금액의 25%를지급함")))
                .isEmpty();
    }
}
