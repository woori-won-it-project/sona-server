package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.experiment.application.ReportCalculator.Cause;
import com.sona.api.experiment.application.ReportCalculator.Level;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 리포트 계산 규칙 (이슈 #50). 기준은 팀이 확인한 리포트 목업과 같다 */
class ReportCalculatorTest {

    @Test
    void 문항_상태는_정답률_50_미만_위험_80_미만_주의() {
        assertThat(ReportCalculator.level(28.4)).isEqualTo(Level.RISK);
        assertThat(ReportCalculator.level(49.9)).isEqualTo(Level.RISK);
        assertThat(ReportCalculator.level(50.0)).isEqualTo(Level.CAUTION);
        assertThat(ReportCalculator.level(79.9)).isEqualTo(Level.CAUTION);
        assertThat(ReportCalculator.level(80.0)).isEqualTo(Level.GOOD);
    }

    @Test
    void 비율은_소수_첫째_자리_분모가_0이면_0() {
        assertThat(ReportCalculator.percent(23, 81)).isEqualTo(28.4);
        assertThat(ReportCalculator.percent(1, 3)).isEqualTo(33.3);
        assertThat(ReportCalculator.percent(0, 0)).isEqualTo(0.0);
    }

    @Test
    void 메모에_정답이_있으면_띄어쓰기와_쉼표는_무시한다() {
        assertThat(ReportCalculator.inMemo("- 암 입원은 1회 입원당 120 일까지", "120일")).isTrue();
        assertThat(ReportCalculator.inMemo("- 수술비 최초 500만, 2회부터 150만", "500만원")).isTrue();
        assertThat(ReportCalculator.inMemo("- 주요치료비 1000만원(1회)", "1,000만원")).isTrue();
    }

    @Test
    void 메모에_다른_숫자만_있으면_정답이_없는_것() {
        assertThat(ReportCalculator.inMemo("- 입원은 180일까지 받는다", "120일")).isFalse();
        assertThat(ReportCalculator.inMemo("- 최대 10년간 지급", "10회")).isFalse();
        assertThat(ReportCalculator.inMemo(null, "120일")).isFalse();
        assertThat(ReportCalculator.inMemo("- 메모", null)).isFalse();
    }

    @Test
    void 틀린_원인은_못봄_기억못함_기억했는데틀림_순서로_가른다() {
        assertThat(ReportCalculator.cause(false, false, true)).isEqualTo(Cause.NOT_SEEN);
        assertThat(ReportCalculator.cause(false, true, false)).isEqualTo(Cause.NOT_REMEMBERED);
        assertThat(ReportCalculator.cause(false, true, true)).isEqualTo(Cause.REMEMBERED_BUT_WRONG);
    }

    @Test
    void 맞힌_사람은_메모에_정답이_있었나로_가른다() {
        assertThat(ReportCalculator.cause(true, true, true)).isEqualTo(Cause.CORRECT_FROM_MEMO);
        assertThat(ReportCalculator.cause(true, false, false)).isEqualTo(Cause.CORRECT_WITHOUT_MEMO);
    }

    @Test
    void 근거를_봤는지_기록이_없는_예전_실험의_오답은_알_수_없음() {
        assertThat(ReportCalculator.cause(false, null, false)).isEqualTo(Cause.UNKNOWN);
        assertThat(ReportCalculator.cause(false, null, true)).isEqualTo(Cause.REMEMBERED_BUT_WRONG);
    }

    @Test
    void 근거_문장은_핵심_문구가_처음_나오는_문장이고_끊긴_괄호는_이어_붙인다() {
        String guide = "암진단비는 가입금액의 100%를 지급합니다.\n"
                + "(다만, 유방암의 경우 계약일로부터 180\n"
                + "일경과 이전에 지급사유 발생시에는 10% 지급)\n"
                + "주) 보장개시일은 90일이 지난 다음 날입니다.";
        var e = ReportCalculator.evidence(guide, List.of("유방암의 경우"));
        assertThat(e).isNotNull();
        assertThat(e.text()).startsWith("(다만, 유방암의 경우").endsWith("10% 지급)");
        assertThat(e.aside()).isTrue();
    }

    @Test
    void 줄에서_끊긴_근거_문장은_앞뒤_줄을_이어_온전한_문장으로_만든다() {
        // 이슈 #129: PDF 줄 단위라 "정한 “암” 중 … 질병을 말합" 처럼 끊겨 보였다
        String guide = "③ 이 특약에서 \"암\"이라 함은 제4항에서 규\n"
                + "정한 \"암\" 중 제5항에서 정한 \"전립선암\"을 제외하고, 제2항에\n"
                + "서 정한 \"기타피부암\"을 포함한 질병을 말합\n"
                + "니다.\n"
                + "④ 다음 항목입니다.";
        var e = ReportCalculator.evidence(guide, List.of("전립선암\"을 제외하고"));
        assertThat(e).isNotNull();
        assertThat(e.text()).startsWith("③ 이 특약에서").endsWith("니다.").doesNotContain("④");
    }

    @Test
    void section_방식처럼_근거_문장_전체를_핵심_문구로_저장해도_찾는다() {
        // 이슈 #129: 여러 줄짜리 근거 문장이 핵심 문구면 한 줄 안에 통째로 들어갈 수 없었다
        String guide = "주계약 안내입니다.\n" + "최초계약의 계약일부터 1년 미만에 암으로 진단확정된 경우\n" + "암주요치료비의 50%를 지급합니다.";
        String quote = "최초계약의 계약일부터 1년 미만에 암으로 진단확정된 경우 암주요치료비의 50%를 지급합니다.";
        var e = ReportCalculator.evidence(guide, List.of(quote));
        assertThat(e).isNotNull();
        assertThat(e.text()).startsWith("최초계약의").endsWith("지급합니다.");
    }

    @Test
    void 핵심_문구가_없거나_설명서에_없으면_근거_문장도_없다() {
        assertThat(ReportCalculator.evidence("암진단비를 지급합니다.", List.of())).isNull();
        assertThat(ReportCalculator.evidence("암진단비를 지급합니다.", List.of("요양병원"))).isNull();
        assertThat(ReportCalculator.evidence(null, List.of("암"))).isNull();
    }

    @Test
    void 비슷한_문장이_있어도_원문_근거를_찾지_못하면_표시하지_않는다() {
        String guide = "암으로 진단확정되고 직접 치료를 목적으로 상급종합병원에 통원하면 15만원을 지급합니다.";
        String quote = "암으로 진단확정되고 직접 치료를 목적으로 상급종합병원 외 의료기관에 통원하면 5만원을 지급합니다.";

        assertThat(ReportCalculator.evidence(guide, List.of(quote), "5만원")).isNull();
        assertThat(ReportCalculator.evidence(guide, List.of(guide), "5만원")).isNull();
    }

    @Test
    void 올바른_통원_근거가_줄을_넘어도_그_행의_금액을_표시한다() {
        String guide =
                String.join("\n", "■ 급부명: 상급종합병원 통원", "지급금액: 15만원", "■ 급부명: 상급종합병원 외 의료기관 통원", "지급금액: 5만 원 (통원 1회당)");
        String quote = "상급종합병원 외 의료기관 통원 지급금액: 5만원";

        var evidence = ReportCalculator.evidence(guide, List.of(quote), "5만원");

        assertThat(evidence).isNotNull();
        assertThat(evidence.text()).contains("상급종합병원 외", "5만 원").doesNotContain("15만원");
    }

    @Test
    void 다음_급부의_금액을_앞_급부에_붙이지_않는다() {
        String guide = "■ 급부명: 상급종합병원 통원 지급금액: 15만원\n" + "■ 급부명: 상급종합병원 외 통원 지급금액: 5만원";

        assertThat(ReportCalculator.evidence(guide, List.of("상급종합병원 통원 지급금액: 15만원"), "5만원"))
                .isNull();
    }
}
