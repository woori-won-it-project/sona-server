package com.sona.api.revision.ai;

import com.sona.api.global.llm.LlmMetrics;
import com.sona.api.revision.application.RevisionChecker;
import com.sona.api.revision.domain.ChangeType;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * AI 를 부르지 않는 가짜 구현 (기본값, mock 프로필·테스트용). 숫자와 핵심 문구는 건드리지 않고 정해진 방식으로만 고친다.
 * 결과는 화면·흐름 확인용일 뿐 수정 품질과는 상관없다.
 */
@Component
@ConditionalOnProperty(name = "sona.llm.provider", havingValue = "mock", matchIfMissing = true)
public class MockRevisionAi implements RevisionAi {

    private final LlmMetrics metrics;

    public MockRevisionAi(LlmMetrics metrics) {
        this.metrics = metrics;
    }

    @Override
    public Draft suggest(RevisionInput in, List<String> problems) {
        metrics.recordMock("revision_suggest");
        if (in.previous() != null
                && in.previous().text() != null
                && !in.previous().text().isBlank()) {
            return refine(in);
        }
        if (in.tableCell()) {
            // 표 칸은 그대로 두고 표 아래 주) 줄만 낸다 (이슈 #209)
            return new Draft(
                    "주) 표의 지급 조건을 기간별로 다시 확인하세요.",
                    ChangeType.UNHIDE,
                    "(모의 제안) 실제 AI 를 부르지 않고 표 아래 주)를 붙였습니다.",
                    List.of("표 아래 주) 한 줄을 붙임 (모의 제안)"));
        }
        String text = in.original();
        List<String> changes = new ArrayList<>();
        ChangeType type = ChangeType.REWORD;
        if (text.contains("(") && text.contains(")")) {
            text = text.replace("(", ". ")
                    .replace(")", " ")
                    .replaceAll("\\s+", " ")
                    .strip();
            changes.add("괄호 속 내용을 본문 문장으로 꺼냄");
            type = ChangeType.UNHIDE;
        }
        if (text.contains("되는 바,")) {
            text = text.replace("되는 바,", "됩니다. 따라서");
            changes.add("'~되는 바' 법률 말투를 두 문장으로 나눔");
            type = type == ChangeType.REWORD ? ChangeType.SPLIT : type;
        }
        if (changes.isEmpty()) {
            // 원문과 같은 수정안은 서버 검사에서 거절되므로 안내 한 줄을 덧붙인다
            text = text + "\n이 조건에 해당하는지 꼭 확인하세요.";
            changes.add("확인 안내 한 줄을 덧붙임 (모의 제안)");
        }
        return new Draft(text, type, "(모의 제안) 실제 AI 를 부르지 않고 정해진 방식으로 고쳤습니다.", changes);
    }

    /**
     * 재실험에서 이전 회차 제안을 다시 다듬는 흉내 (이슈 #236). 이전 제안의 숫자는 남기고, 이전 제안과 달라 보이게 문장 순서를 바꾸고 안내 한 줄을
     * 붙인다
     */
    private static Draft refine(RevisionInput in) {
        String previous = in.previous().text().strip();
        if (in.tableCell()) {
            String name = in.benefit() == null || in.benefit().isBlank()
                    ? "이 급부"
                    : in.benefit().strip();
            String facts = String.join(", ", RevisionChecker.numbers(previous).keySet());
            return new Draft(
                    "주) " + name + ": 지난 실험에서 남은 오해를 풀도록 조건을 다시 정리했습니다."
                            + (facts.isEmpty() ? "" : " 기준이 되는 값 " + facts + "은 그대로입니다."),
                    ChangeType.REWORD,
                    "(모의 제안) 실제 AI 를 부르지 않고 이전 주)를 다시 정리했습니다.",
                    List.of("이전 주)를 다시 정리함 (모의 제안)"));
        }
        List<String> lines =
                previous.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
        List<String> out = new ArrayList<>(lines.stream()
                .filter(l -> l.startsWith(RevisionChecker.WARNING))
                .toList());
        List<String> body = new ArrayList<>(lines.stream()
                .filter(l -> !l.startsWith(RevisionChecker.WARNING))
                .toList());
        java.util.Collections.reverse(body);
        out.addAll(body);
        out.add("지난 실험에서 남은 오해를 먼저 풀도록 문장 순서를 바꿔 다시 정리했습니다.");
        return new Draft(
                String.join("\n", out),
                ChangeType.REWORD,
                "(모의 제안) 실제 AI 를 부르지 않고 이전 제안의 순서를 바꿨습니다.",
                List.of("이전 제안의 문장 순서를 바꾸고 안내 한 줄을 붙임 (모의 제안)"));
    }
}
