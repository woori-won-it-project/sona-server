package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** 수정안 코드 검사 (이슈 #56, 파일럿 revise_doc.py check 와 같은 기준) */
class RevisionCheckerTest {

    private static final String ORIGINAL = "기타피부암 및 갑상선암은 암의 정의에서 제외되는 바, 진단확정 되었을 경우 암진단비(1,000만원, 최초 1회)는 지급되지 않습니다.";

    @Test
    void 숫자와_핵심_문구를_지키면_통과() {
        String revised = "기타피부암과 갑상선암은 암의 정의에서 제외됩니다. 따라서 진단확정되면 암진단비 1,000만원(최초 1회)을 지급하지 않습니다.";
        assertThat(RevisionChecker.problems(ORIGINAL, revised, List.of("암의 정의에서 제외"), false))
                .isEmpty();
    }

    @Test
    void 숫자가_사라지거나_새로_생기면_거절() {
        String lost = "기타피부암과 갑상선암은 암의 정의에서 제외되어 암진단비를 지급하지 않습니다.";
        assertThat(RevisionChecker.problems(ORIGINAL, lost, List.of(), false))
                .anyMatch(p -> p.contains("사라진 숫자") && p.contains("1,000만원") && p.contains("1회"));

        String added = ORIGINAL + " 단, 90일 이후에는 지급합니다.";
        assertThat(RevisionChecker.problems(ORIGINAL, added, List.of(), false))
                .anyMatch(p -> p.contains("새로 생긴 숫자") && p.contains("90일"));
    }

    @Test
    void PDF에서_깨진_숫자는_같은_숫자로_본다() {
        assertThat(RevisionChecker.numbers("연 10.회 지급")).containsEntry("10회", 1);
        assertThat(RevisionChecker.problems("연 10.회 지급", "1년에 10회 지급", List.of(), false))
                .noneMatch(p -> p.contains("10회"));
    }

    @Test
    void 핵심_문구가_사라지면_거절() {
        String revised = "기타피부암과 갑상선암은 암으로 보지 않습니다. 진단확정되면 암진단비 1,000만원(최초 1회)을 지급하지 않습니다.";
        assertThat(RevisionChecker.problems(ORIGINAL, revised, List.of("암의 정의에서 제외"), false))
                .anyMatch(p -> p.contains("핵심 문구"));
        // 원문에 없던 문구는 따지지 않는다
        assertThat(RevisionChecker.problems(ORIGINAL, ORIGINAL, List.of("다른 특약 문구"), false))
                .noneMatch(p -> p.contains("핵심 문구"));
    }

    @Test
    void 원문과_똑같거나_원문을_두_번_넣으면_거절() {
        // 띄어쓰기만 다른 것도 같은 글로 본다
        assertThat(RevisionChecker.problems(ORIGINAL, ORIGINAL.replace(" ", "  "), List.of(), false))
                .anyMatch(p -> p.contains("원문과 똑같습니다"));
        assertThat(RevisionChecker.problems(ORIGINAL, ORIGINAL + "\n" + ORIGINAL, List.of(), false))
                .anyMatch(p -> p.contains("두 번"));
        // 원문 한 번 + 덧붙인 말은 통과
        assertThat(RevisionChecker.problems(ORIGINAL, ORIGINAL + "\n진단을 받아도 이 암은 지급 대상이 아닙니다.", List.of(), false))
                .isEmpty();
        // 아주 짧은 원문은 두 번 나와도 따지지 않는다
        assertThat(RevisionChecker.problems("가입 후 지급", "가입 후 지급. 다시 말해 가입 후 지급입니다.", List.of(), false))
                .noneMatch(p -> p.contains("두 번"));
    }

    @Test
    void 경고_줄은_허용된_문항에만_한_줄() {
        String one = "⚠️ 꼭 확인하세요: 갑상선암은 암진단비 1,000만원을 받지 못합니다.\n" + ORIGINAL;
        assertThat(RevisionChecker.problems(ORIGINAL, one, List.of(), false)).anyMatch(p -> p.contains("규칙 9"));
        assertThat(RevisionChecker.problems(ORIGINAL, one, List.of(), true)).isEmpty();

        String two = "⚠️ 꼭 확인하세요: 갑상선암은 제외.\n⚠️ 꼭 확인하세요: 기타피부암도 제외.\n" + ORIGINAL;
        assertThat(RevisionChecker.problems(ORIGINAL, two, List.of(), true)).anyMatch(p -> p.contains("규칙 8"));
    }

    @Test
    void 빈_수정안은_거절() {
        assertThat(RevisionChecker.problems(ORIGINAL, " ", List.of(), false)).containsExactly("수정안이 비어 있습니다");
    }
}
