package com.sona.api.persona.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.sona.api.persona.domain.AgeGroup;
import com.sona.api.persona.domain.Disposition;
import com.sona.api.persona.domain.FinancialLiteracy;
import java.util.List;
import org.junit.jupiter.api.Test;

class PersonaReaderTest {

    private static final String GUIDE = "이 보험은 암 주요치료를 받으면 치료비를 드리는 갱신형 보험입니다.\n"
            + "암 주요치료비는 연간 1회, 최대 10회까지 1,000만원을 지급합니다.\n"
            + "다만 가입 후 1년이 지나기 전에 지급사유가 생기면 50%인 500만원을 지급합니다.\n"
            + "호르몬 관련 치료제를 쓰는 치료는 암 주요치료에서 제외합니다.\n"
            + "갱신할 때 보험료가 인상될 수 있습니다.";
    private static final List<String> TERMS = List.of("암 주요치료", "호르몬 관련 치료제", "갱신형");

    @Test
    void 같은_사람이면_언제나_같은_글을_본다() {
        var p = new PersonaProfile(7, FinancialLiteracy.MEDIUM, 0.5, Disposition.CAUTIOUS);
        assertThat(PersonaReader.read(p, GUIDE, List.of(), TERMS))
                .isEqualTo(PersonaReader.read(p, GUIDE, List.of(), TERMS));
    }

    @Test
    void 금융지식_하는_100자가_넘는_문장이_잘린다() {
        String longSentence = "가".repeat(120) + "는 보장하지 않습니다.";
        var p = new PersonaProfile(1, FinancialLiteracy.LOW, 1.0, Disposition.CAUTIOUS);
        var r = PersonaReader.read(p, longSentence, List.of(), List.of());
        assertThat(r.cutSentences()).isEqualTo(1);
        assertThat(r.seenText()).hasSize(101).doesNotContain("보장하지");
    }

    @Test
    void 금융지식_중은_문장이_잘리지_않는다() {
        String longSentence = "가".repeat(120) + "는 보장하지 않습니다.";
        var p = new PersonaProfile(1, FinancialLiteracy.MEDIUM, 1.0, Disposition.CAUTIOUS);
        assertThat(PersonaReader.read(p, longSentence, List.of(), List.of()).cutSentences())
                .isZero();
    }

    @Test
    void 금융지식_하는_어려운_용어를_40퍼센트쯤_가린다() {
        int masked = 0;
        int total = 0;
        for (long seed = 1; seed <= 60; seed++) {
            var p = new PersonaProfile(seed, FinancialLiteracy.LOW, 1.0, Disposition.CAUTIOUS);
            masked +=
                    PersonaReader.read(p, GUIDE, List.of(), TERMS).maskedTerms().size();
            total += TERMS.size();
        }
        assertThat((double) masked / total).isBetween(0.2, 0.6);
    }

    @Test
    void 금융지식_상은_자르지도_가리지도_않는다() {
        var p = new PersonaProfile(1, FinancialLiteracy.HIGH, 1.0, Disposition.CAUTIOUS);
        var r = PersonaReader.read(p, GUIDE, List.of(), TERMS);
        assertThat(r.cutSentences()).isZero();
        assertThat(r.maskedTerms()).isEmpty();
    }

    @Test
    void 놓친_내용은_나오는_문장이_모두_빠진다() {
        var unit = new ContentUnit("q1", List.of("50%"));
        // 꼼꼼함 0, 60대면 볼 확률 (0.2 + 0 + 0.5) x 0.736 ≈ 0.52: 놓친 사람이 있어야 하고, 그 사람의 글에는 문구가 없어야 한다
        int missedPeople = 0;
        for (long seed = 1; seed <= 30; seed++) {
            var p = new PersonaProfile(
                    seed, FinancialLiteracy.HIGH, 0.0, Disposition.OPTIMISTIC, AgeGroup.SIXTIES.memoryFactor(), 0.0);
            var r = PersonaReader.read(p, GUIDE, List.of(unit), List.of());
            if (r.missedUnits().contains("q1")) {
                missedPeople++;
                assertThat(r.seenText()).doesNotContain("50%");
            }
        }
        assertThat(missedPeople).isPositive();
    }

    @Test
    void 나이_배수는_1로_자르기_전에_곱해서_상과_중이_달라진다() {
        // 꼼꼼함 0.55, 60대: 상 (0.2+0.55+0.5) x 0.736 = 0.92, 중 (0.2+0.55+0.3) x 0.736 = 0.7728
        var high = new PersonaProfile(1, FinancialLiteracy.HIGH, 0.55, Disposition.CAUTIOUS, 0.56, 0.0);
        var mid = new PersonaProfile(1, FinancialLiteracy.MEDIUM, 0.55, Disposition.CAUTIOUS, 0.56, 0.0);
        assertThat(PersonaReader.catchProbability(high, 1.0)).isCloseTo(0.92, within(1e-9));
        assertThat(PersonaReader.catchProbability(mid, 1.0)).isCloseTo(0.7728, within(1e-9));
        // 40대(1.0)는 둘 다 1로 잘린다
        var high40 = new PersonaProfile(1, FinancialLiteracy.HIGH, 0.55, Disposition.CAUTIOUS, 1.0, 0.0);
        assertThat(PersonaReader.catchProbability(high40, 1.0)).isEqualTo(1.0);
    }

    @Test
    void 개인_점수가_단계_평균보다_높으면_덜_놓친다() {
        var base = new PersonaProfile(1, FinancialLiteracy.MEDIUM, 0.4, Disposition.CAUTIOUS, 0.56, 0.0);
        var better = new PersonaProfile(1, FinancialLiteracy.MEDIUM, 0.4, Disposition.CAUTIOUS, 0.56, 0.05);
        assertThat(PersonaReader.catchProbability(better, 1.0))
                .isGreaterThan(PersonaReader.catchProbability(base, 1.0));
    }

    @Test
    void 경고문에_있는_내용은_덜_놓치고_괄호_속에만_있으면_더_놓친다() {
        var unit = new ContentUnit("q1", List.of("1회 입원당 120일"));
        assertThat(PersonaReader.prominence(unit, List.of("⚠️ 꼭 확인하세요: 1회 입원당 120일까지만 지급됩니다.")))
                .isEqualTo(1.3);
        assertThat(PersonaReader.prominence(unit, List.of("(1회 입원당 120일 한도)"))).isEqualTo(0.5);
        assertThat(PersonaReader.prominence(unit, List.of("(1회 입원당 120일 한도)", "1회 입원당 120일을 최고한도로 합니다.")))
                .isEqualTo(1.0);
    }

    @Test
    void 메모_한도는_설명서_길이_x_단계_비율_x_꼼꼼함_x_나이() {
        // 꼼꼼함 0.525 → 꼼꼼함 계수 1.0
        assertThat(PersonaReader.memoBudget(10_000, 0.525, FinancialLiteracy.LOW, 1.0))
                .isEqualTo(500);
        assertThat(PersonaReader.memoBudget(10_000, 0.525, FinancialLiteracy.MEDIUM, 1.0))
                .isEqualTo(2500);
        assertThat(PersonaReader.memoBudget(10_000, 0.525, FinancialLiteracy.HIGH, 1.0))
                .isEqualTo(5000);
        assertThat(PersonaReader.memoBudget(10_000, 0.525, FinancialLiteracy.HIGH, 0.56))
                .isEqualTo(2800);
        // 꼼꼼함 0.30 이하 0.6배, 0.75 이상 1.4배
        assertThat(PersonaReader.memoBudget(10_000, 0.1, FinancialLiteracy.LOW, 1.0))
                .isEqualTo(300);
        assertThat(PersonaReader.memoBudget(10_000, 0.9, FinancialLiteracy.LOW, 1.0))
                .isEqualTo(700);
    }

    @Test
    void 재실험은_첫_실험_설명서_길이로_메모_한도를_정한다() {
        var p = new PersonaProfile(1, FinancialLiteracy.MEDIUM, 0.525, Disposition.CAUTIOUS);
        String longer = GUIDE + "\n⚠️ 꼭 확인하세요: 가입 후 1년이 지나기 전에는 50%만 지급합니다.";
        int first = PersonaReader.read(p, GUIDE, List.of(), List.of()).memoBudget();
        int rerun = PersonaReader.read(p, longer, List.of(), List.of(), GUIDE.length())
                .memoBudget();
        assertThat(rerun).isEqualTo(first);
    }

    @Test
    void 재실험에서_고친_문장을_읽던_사람은_계속_읽는다() {
        // 괄호 속 예외 문장을 본문으로 꺼내고 앞 문장을 다듬었다: 고친 문장은 원래 문장의 제비를 물려받아,
        // 첫 실험에서 읽은 사람은 재실험에서도 읽고(확률이 낮아지지 않음) 읽는 사람 수는 늘거나 같다
        String revised =
                GUIDE.replace("다만 가입 후 1년이 지나기 전에", "가입 후 1년이 지나기 전에는").replace("암 주요치료비는 연간 1회", "암 주요치료비는 1년에 1회");
        var unit = new ContentUnit("q1", List.of("50%"));
        int before = 0;
        int after = 0;
        for (long seed = 1; seed <= 200; seed++) {
            var p = new PersonaProfile(
                    seed, FinancialLiteracy.LOW, 0.3, Disposition.OPTIMISTIC, AgeGroup.SIXTIES.memoryFactor(), 0.0);
            boolean was = PersonaReader.read(p, GUIDE, List.of(unit), List.of())
                    .seenUnits()
                    .contains("q1");
            boolean now = PersonaReader.read(p, revised, List.of(unit), List.of(), GUIDE.length(), GUIDE)
                    .seenUnits()
                    .contains("q1");
            if (was) {
                assertThat(now).as("seed %d", seed).isTrue();
            }
            before += was ? 1 : 0;
            after += now ? 1 : 0;
        }
        assertThat(after).isGreaterThanOrEqualTo(before);
    }

    @Test
    void 재실험이라도_설명서가_그대로면_첫_실험과_똑같이_읽는다() {
        var unit = new ContentUnit("q1", List.of("50%"));
        for (long seed = 1; seed <= 20; seed++) {
            var p = new PersonaProfile(seed, FinancialLiteracy.MEDIUM, 0.5, Disposition.CAUTIOUS);
            assertThat(PersonaReader.read(p, GUIDE, List.of(unit), TERMS, GUIDE.length(), GUIDE))
                    .isEqualTo(PersonaReader.read(p, GUIDE, List.of(unit), TERMS));
        }
    }

    @Test
    void 메모는_상_4구간_중_3구간_하는_한번에_적는다() {
        assertThat(PersonaReader.memoChunks(FinancialLiteracy.HIGH)).isEqualTo(4);
        assertThat(PersonaReader.memoChunks(FinancialLiteracy.MEDIUM)).isEqualTo(3);
        assertThat(PersonaReader.memoChunks(FinancialLiteracy.LOW)).isEqualTo(1);
        String tenLines = String.join("\n", List.of("1", "2", "3", "4", "5", "6", "7", "8", "9", "10"));
        assertThat(PersonaReader.splitForMemo(tenLines, 4)).containsExactly("1\n2\n3", "4\n5\n6", "7\n8\n9", "10");
        assertThat(PersonaReader.splitForMemo(tenLines, 1)).containsExactly(tenLines);
    }

    @Test
    void 메모는_한도를_넘으면_코드가_자른다() {
        var cut = PersonaReader.cutMemo(List.of("가".repeat(100), "나".repeat(100)), 150);
        assertThat(String.join("", cut).replace("…", "")).hasSize(150);
    }

    // 리포트 '틀린 원인'용 (이슈 #50)

    @Test
    void 첫_문장의_근거는_꼭_보이므로_seenUnits_에_들어간다() {
        // 첫 문장은 늘 읽고, 상 · 꼼꼼함 1.0 이면 내용을 볼 확률이 1 이라 놓치지 않는다
        var unit = new ContentUnit("q1", List.of("갱신형 보험"));
        var p = new PersonaProfile(3, FinancialLiteracy.HIGH, 1.0, Disposition.CAUTIOUS);
        var r = PersonaReader.read(p, GUIDE, List.of(unit), TERMS);
        assertThat(r.missedUnits()).isEmpty();
        assertThat(r.seenUnits()).containsExactly("q1");
    }

    @Test
    void 통째로_놓친_내용은_seenUnits_에_없다() {
        var unit = new ContentUnit("q1", List.of("1,000만원"));
        for (long seed = 1; seed <= 60; seed++) {
            var p = new PersonaProfile(seed, FinancialLiteracy.LOW, 0.3, Disposition.OPTIMISTIC);
            var r = PersonaReader.read(p, GUIDE, List.of(unit), TERMS);
            if (r.missedUnits().contains("q1")) {
                assertThat(r.seenUnits()).doesNotContain("q1");
            }
        }
    }
}
