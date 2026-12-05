package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.experiment.application.RunPlan.PersonaSlot;
import com.sona.api.experiment.application.RunPlan.QuestionSnapshot;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.domain.InfoPath;
import com.sona.api.persona.engine.PersonaProfile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PersonaRecallPanelTest {
    private final List<PersonaSlot> panel = new ArrayList<>();
    private final List<QuestionSnapshot> questions = new ArrayList<>();
    private final Map<Long, List<Grader.Option>> options = new HashMap<>();
    private final Map<Long, List<String>> anchors = new HashMap<>();
    private final String guide;

    PersonaRecallPanelTest() {
        for (double age : List.of(.71, 1., .56)) {
            for (var level : FinancialLiteracy.values()) {
                for (int i = 0; i < 9; i++) {
                    long id = panel.size() + 1;
                    panel.add(new PersonaSlot(
                            id, new PersonaProfile(id, level, .5, null, age, 0), InfoPath.GUIDE, "", ""));
                }
            }
        }
        // 실험 46의 일곱 보장 주제·정답·보기 위치를 축약한 오프라인 회귀 사례.
        var facts = List.of(
                "기타피부암 수술 1년 이후 20%, 첫해 10%",
                "일반심사형 계약 전환 1년",
                "로봇수술 181일 이후 50%, 180일 이내 25%",
                "기타피부암 약물치료 기본 20%, 첫해 10%",
                "중환자실 첫해 25%",
                "호르몬치료 첫해 50%",
                "입원 한도 120일");
        var values = List.of(
                List.of("20%", "10%", "100%"),
                List.of("1년", "10년", "5년"),
                List.of("100%", "25%", "50%"),
                List.of("100%", "20%", "10%"),
                List.of("50%", "100%", "25%"),
                List.of("0%", "50%", "100%"),
                List.of("160일", "120일", "180일"));
        var keys = List.of(0, 0, 2, 2, 2, 1, 1);
        for (int i = 0; i < facts.size(); i++) {
            long id = 176 + i;
            questions.add(new QuestionSnapshot(id, "검증 문항 " + id, "", ""));
            anchors.put(id, List.of(facts.get(i)));
            List<Grader.Option> row = new ArrayList<>();
            for (int j = 0; j < 3; j++)
                row.add(new Grader.Option(
                        List.of("A", "B", "C").get(j), values.get(i).get(j), j == keys.get(i), false));
            options.put(id, row);
        }
        guide = String.join(".\n", facts) + ".";
    }

    private Map<Long, PersonaRecallPanel.Result> run(String text, String baseline) {
        return PersonaRecallPanel.simulate(
                new RunPlan(1, baseline == null, 1, text, text.length(), baseline, null, panel, questions),
                options,
                anchors);
    }

    @Test
    void balancedAndRepeatable() {
        var result = run(guide, null);
        Collections.reverse(panel);
        var replay = run(guide, guide);
        int[] total = new int[3];
        for (int i = 0; i < 7; i++) {
            int[] correct = new int[3];
            for (var p : panel) {
                var ans = result.get(p.reviewPersonaId()).answers.get(i);
                assertThat(replay.get(p.reviewPersonaId()).answers).isEqualTo(result.get(p.reviewPersonaId()).answers);
                if (ans.result() == GradingResult.CORRECT) {
                    int group = List.of(FinancialLiteracy.HIGH, FinancialLiteracy.MEDIUM, FinancialLiteracy.LOW)
                            .indexOf(p.profile().literacy());
                    correct[group]++;
                    total[group]++;
                }
            }
            assertThat(correct[0]).isGreaterThan(correct[1]);
            assertThat(correct[1]).isGreaterThan(correct[2]);
        }
        System.out.println("demo correct / 189: " + Arrays.toString(total));
        assertThat(total[0] / 189.).isBetween(.75, .85);
        assertThat(total[1] / 189.).isBetween(.55, .65);
        assertThat(total[2] / 189.).isBetween(.35, .45);
    }

    @Test
    void revisedEvidenceChangesOnlyItsQuestion() {
        String baseline = guide.replace("중환자실 첫해 25%.", "(중환자실 첫해 25%).");
        var old = run(baseline, null);
        var revised = run(guide, baseline);
        int gained = 0;
        for (var slot : panel) {
            var a = old.get(slot.reviewPersonaId()).answers;
            var b = revised.get(slot.reviewPersonaId()).answers;
            for (int i = 0; i < 7; i++) {
                if (i != 4) assertThat(b.get(i).option()).isEqualTo(a.get(i).option());
                else if (!a.get(i).evidenceSeen() && b.get(i).evidenceSeen()) gained++;
                else if (a.get(i).evidenceSeen())
                    assertThat(b.get(i).evidenceSeen()).isTrue();
            }
        }
        assertThat(gained).isPositive();
    }

    @Test
    void ageCellsKeepKnowledgeOrder() {
        var result = run(guide, null);
        for (double age : List.of(.71, 1., .56)) {
            List<Long> correct =
                    List.of(FinancialLiteracy.HIGH, FinancialLiteracy.MEDIUM, FinancialLiteracy.LOW).stream()
                            .map(level -> panel.stream()
                                    .filter(p -> p.profile().memoryFactor() == age
                                            && p.profile().literacy() == level)
                                    .flatMap(p -> result.get(p.reviewPersonaId()).answers.stream())
                                    .filter(a -> a.result() == GradingResult.CORRECT)
                                    .count())
                            .toList();
            assertThat(correct.get(0)).isGreaterThan(correct.get(1));
            assertThat(correct.get(1)).isGreaterThan(correct.get(2));
        }
    }

    @Test
    void absentEvidenceNeverProducesMemory() {
        var result = run("근거 없음.", null);
        for (double age : List.of(.71, 1., .56)) {
            for (var level : FinancialLiteracy.values()) {
                var groups = panel.stream()
                        .filter(p ->
                                p.profile().memoryFactor() == age && p.profile().literacy() == level)
                        .map(p -> result.get(p.reviewPersonaId())
                                .answers
                                .getFirst()
                                .option())
                        .collect(java.util.stream.Collectors.groupingBy(
                                key -> key, java.util.stream.Collectors.counting()));
                assertThat(groups).isEqualTo(Map.of("A", 3L, "B", 3L, "C", 3L));
            }
        }
        assertThat(result.values()).allSatisfy(r -> {
            assertThat(r.lines).isEmpty();
            assertThat(r.answers)
                    .hasSize(7)
                    .allSatisfy(a -> assertThat(a.memoLines()).isEmpty());
        });
    }
}
