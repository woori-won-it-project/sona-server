package com.sona.api.persona.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.experiment.application.ReportCalculator;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 이슈 #135: 핵심 문구가 설명서 줄을 넘어 이어질 때 (section 방식 발췌, 표 칸) */
class ContentUnitLinesTest {

    /** 상품요약서 표: 칸마다 한 줄. "최초계약의 계약일로부터 180일 경과 이내 특약보험가입금액의 25%" 가 다섯 줄에 걸친다 */
    static final String TABLE = String.join(
            "\n",
            "구분 지급금액",
            "최초계약의",
            "계약일로부터 1년 이상",
            "특약보험가입금액",
            "최초계약의",
            "계약일로부터",
            "180일 경과 이내",
            "특약보험가입금액의",
            "25%",
            "이 때 별도의 계약자적립액은 지급되지 않습니다.");

    @Test
    void 짧은_문구도_줄을_넘으면_걸친_줄들로_찾는다() {
        List<String> sentences = SentenceSplitter.split(TABLE);
        var unit = ContentUnit.of("q", List.of("최초계약의 계약일로부터 180일 경과 이내 특약보험가입금액의 25%"), sentences);

        assertThat(unit.anchor()).isEqualTo(4);
        assertThat(unit.anchorEnd()).isEqualTo(8);
        // 표에 두 번 나오는 "최초계약의" 는 다른 곳을 근거로 잡지 않게 뺀다
        assertThat(unit.appearsIn("계약일로부터")).isTrue();
        assertThat(unit.appearsIn("180일 경과 이내")).isTrue();
        assertThat(unit.appearsIn("최초계약의")).isFalse();
        assertThat(unit.appearsIn("계약일로부터 1년 이상")).isFalse();

        // 예전 방식(설명서를 모르고 만든 묶음)은 어느 줄에서도 못 찾았다
        var old = new ContentUnit("q", List.of("최초계약의 계약일로부터 180일 경과 이내 특약보험가입금액의 25%"));
        assertThat(sentences).noneMatch(old::appearsIn);
    }

    @Test
    void 리포트_근거는_걸친_줄만_잇고_표_옆_칸은_붙이지_않는다() {
        var evidence = ReportCalculator.evidence(TABLE, List.of("최초계약의 계약일로부터 180일 경과 이내 특약보험가입금액의 25%"));

        assertThat(evidence).isNotNull();
        assertThat(evidence.text()).isEqualTo("최초계약의 계약일로부터 180일 경과 이내 특약보험가입금액의 25%");
    }

    @Test
    void 줄바꿈으로_조각난_예전_문구는_이어_붙여_찾는다() {
        String guide = String.join(
                "\n",
                "A : 이 보험은 주계약에서 사망을 보장하는 형태로서 다음과 같은 특징이 있습니다.",
                "“중증 갑상선암”으로 보험금 지급사유 발생시 “암”에 해당하는 보험금은 지급하고 “갑상선암”에 해당하는 보험금은 지급되지 않",
                "습니다.");
        // 예전 저장: 발췌 안의 줄바꿈이 문구 구분이 되어 "습니다." 가 따로 문구가 됐다
        List<String> fragments = List.of("“암”에 해당하는 보험금은 지급하고 “갑상선암”에 해당하는 보험금은 지급되지 않", "습니다.");

        var evidence = ReportCalculator.evidence(guide, fragments);

        assertThat(evidence).isNotNull();
        assertThat(evidence.text()).startsWith("“중증 갑상선암”").endsWith("습니다.");
        var unit = ContentUnit.of("q", fragments, SentenceSplitter.split(guide));
        assertThat(unit.appearsIn("A : 이 보험은 주계약에서 사망을 보장하는 형태로서 다음과 같은 특징이 있습니다."))
                .isFalse();
    }

    @Test
    void 같은_문장이_앞에_또_있어도_문구가_있는_자리를_근거로_잡는다() {
        String guide = String.join(
                "\n", "1. 다른 특약은 지급되", "지 않습니다.", "4. “중증 갑상선암”으로 다빈치로봇 수술을 받았을 경우 암다빈치로봇수술비Ⅱ는 지급되", "지 않습니다.");

        var evidence = ReportCalculator.evidence(guide, List.of("다빈치로봇 수술을 받았을 경우 암다빈치로봇수술비Ⅱ는 지급되 지 않습니다."));

        assertThat(evidence.text()).startsWith("4.").endsWith("지 않습니다.");
    }

    /** 이슈 #218: 같은 문장이 급부마다 되풀이되는 표 (리뷰 115 상품요약서) */
    static final String REPEATED = String.join(
            "\n",
            "■ 암수술비",
            "지급금액: 특약 보험가입금액의 20% (다만, 갱신계약은 10%를 지급함)",
            "■ 항암방사선치료비",
            "지급금액: 특약 보험가입금액의 20% (다만, 갱신계약은 10%를 지급함)",
            "■ 항암약물치료비",
            "지급금액: 특약 보험가입금액의 20% (다만, 갱신계약은 10%를 지급함)");

    @Test
    void 같은_줄이_되풀이되면_질문과_맞는_급부_아래_줄을_고른다() {
        List<String> sentences = SentenceSplitter.split(REPEATED);
        List<String> phrases = List.of("특약 보험가입금액의 20% (다만, 갱신계약은 10%를 지급함)");
        int radiation = sentences.indexOf("■ 항암방사선치료비") + 1;
        int drug = sentences.indexOf("■ 항암약물치료비") + 1;

        assertThat(ContentUnit.of("q", phrases, sentences, "항암방사선치료를 받으면 얼마를 받나요?")
                        .anchor())
                .isEqualTo(radiation);
        assertThat(ContentUnit.of("q", phrases, sentences, "항암약물치료를 받으면 얼마를 받나요?")
                        .anchor())
                .isEqualTo(drug);
        // 질문이 없거나 어느 급부와도 안 맞으면 예전처럼 첫 번째 줄
        assertThat(ContentUnit.of("q", phrases, sentences).anchor()).isEqualTo(1);
        assertThat(ContentUnit.of("q", phrases, sentences, "해지환급금은 얼마인가요?").anchor())
                .isEqualTo(1);
    }

    @Test
    void 한_줄_안의_문구와_설명서를_모르는_묶음은_예전과_같다() {
        var unit = ContentUnit.of("q", List.of("50%"), List.of("가입 1년 이내 50% 지급", "그 밖의 내용"));

        assertThat(unit.anchor()).isZero();
        assertThat(unit.anchorEnd()).isZero();
        assertThat(unit.lines()).isEmpty();
        assertThat(unit.appearsIn("가입 1년 이내 50% 지급")).isTrue();
        assertThat(ContentUnit.of("q", List.of("없는 문구"), List.of("가입 1년 이내 50% 지급"))
                        .anchor())
                .isEqualTo(-1);
    }
}
