package com.sona.api.experiment.application;

import com.sona.api.experiment.application.ExperimentSteps.GradedAnswer;
import com.sona.api.experiment.application.RunPlan.PersonaSlot;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.engine.ReadResult;
import com.sona.api.persona.engine.SeededRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 금융지식별 회상 모델. 정확한 근거를 회상한 경우와 무정보 선택을 채점 전에 결정한다. */
final class PersonaRecallPanel {
    static final String LABEL = "가상 고객 시뮬레이션 · 금융지식별 기준 회상률 상 70%, 중 40%, 하 10%";

    record Group(FinancialLiteracy literacy, double ageFactor) {}

    static final class Result {
        final List<String> lines = new ArrayList<>();
        final List<String> missed = new ArrayList<>();
        final List<String> seen = new ArrayList<>();
        final List<GradedAnswer> answers = new ArrayList<>();

        String memo() {
            return lines.isEmpty() ? "(기억나는 내용이 없음)" : String.join("\n", lines);
        }

        ReadResult reading(int questions) {
            // 이 모델의 읽기 단위는 승인 문항별 보장 사실 하나다.
            return new ReadResult(memo(), seen.size(), questions, missed, 0, List.of(), memo().length(), seen);
        }
    }

    private static final java.util.regex.Pattern AMOUNT =
            java.util.regex.Pattern.compile("[0-9]+(?:\\.[0-9]+)?(?:억원|만원|천원|원|%|개월|년|일|회)");

    private static boolean containsOption(String evidence, String value) {
        if (value == null || value.isBlank()) return false;
        String normalized = value.replaceAll("[,\\s]+", "");
        if (normalized.isEmpty()) return false;
        String prefix = Character.isDigit(normalized.charAt(0)) ? "(?<![0-9.])" : "";
        String suffix = Character.isDigit(normalized.charAt(normalized.length() - 1)) ? "(?![0-9.])" : "";
        String source = evidence.replaceAll("[,\\s]+", "");
        if (java.util.regex.Pattern.compile(prefix + java.util.regex.Pattern.quote(normalized) + suffix)
                .matcher(source)
                .find()) return true;
        // 문장형 금액 보기(예: "500만원만 받아요")도 단위까지 일치하는 값을 찾는다.
        var amounts = AMOUNT.matcher(normalized);
        if (!amounts.find()) return false;
        String amount = amounts.group();
        return !amounts.find()
                && java.util.regex.Pattern.compile("(?<![0-9.])" + java.util.regex.Pattern.quote(amount))
                        .matcher(source)
                        .find();
    }

    static Map<Long, Result> simulate(
            RunPlan plan, Map<Long, List<Grader.Option>> choices, Map<Long, List<String>> phrases) {
        Map<Long, Result> results = new HashMap<>();
        plan.personas().forEach(p -> results.put(p.reviewPersonaId(), new Result()));
        var groups = plan.personas().stream()
                .collect(Collectors.groupingBy(
                        p -> new Group(p.profile().literacy(), p.profile().memoryFactor())));
        for (var question : plan.questions()) {
            long id = question.questionId();
            var options = choices.get(id);
            if (options == null
                    || options.size() != 3
                    || options.stream().filter(Grader.Option::correct).count() != 1) {
                throw new IllegalArgumentException("실험에는 정답 하나와 보기 세 개가 필요합니다: " + id);
            }
            var fact = ReportCalculator.evidence(plan.guideText(), phrases.getOrDefault(id, List.of()));
            var correct =
                    options.stream().filter(Grader.Option::correct).findFirst().orElseThrow();
            boolean supported = fact != null && containsOption(fact.text(), correct.text());
            var before = plan.baselineText() == null
                    ? null
                    : ReportCalculator.evidence(plan.baselineText(), phrases.getOrDefault(id, List.of()));
            double difficulty = 0;
            if (supported) {
                long competingValues = options.stream()
                        .filter(o -> containsOption(fact.text(), o.text()))
                        .count();
                difficulty = fact.aside() || competingValues > 1 ? -0.06 : 0.035;
            }
            if (fact != null
                    && before != null
                    && !fact.text().equals(before.text())
                    && (before.aside() && !fact.aside()
                            || fact.text().length() < before.text().length() * 0.85
                            || fact.text().contains("⚠") && !before.text().contains("⚠"))) {
                difficulty += 0.12;
            }
            for (var entry : groups.entrySet()) {
                Group group = entry.getKey();
                var members = entry.getValue().stream()
                        .sorted(Comparator.comparingDouble((PersonaSlot p) ->
                                        SeededRandom.next(p.profile().seed(), "demo-recall:" + id))
                                .thenComparingLong(p -> p.profile().seed()))
                        .toList();
                double rate = switch (group.literacy()) {
                    case HIGH -> 0.70;
                    case MEDIUM -> 0.40;
                    case LOW -> 0.10;
                };
                double ageAdjustment = (group.ageFactor() - 0.75) * 0.10;
                // Fractional quota avoids rounding away small difficulty/age effects for nine-person cells.
                double rounding = SeededRandom.next(id, "demo-round:" + group);
                int remembered = supported
                        ? (int) Math.floor(
                                members.size() * Math.clamp(rate + difficulty + ageAdjustment, 0, 1) + rounding)
                        : 0;
                int offset = (int) (SeededRandom.next(id, "demo-choice:" + group) * options.size());
                for (int rank = 0; rank < members.size(); rank++) {
                    var result = results.get(members.get(rank).reviewPersonaId());
                    boolean recall = rank < remembered;
                    var selected = recall ? correct : options.get((rank + offset) % options.size());
                    String reason;
                    if (recall) {
                        result.seen.add(String.valueOf(id));
                        result.lines.add(
                                question.questionText() + " — " + fact.text().replaceAll("\\s+", " "));
                        reason = "문항의 보장 조건과 수치를 기억해 골랐습니다.";
                    } else {
                        result.missed.add(String.valueOf(id));
                        reason = "정확한 조건과 수치를 회상하지 못해 세 보기에서 균등 선택했습니다.";
                    }
                    result.answers.add(new GradedAnswer(
                            id,
                            selected.key(),
                            reason,
                            Grader.grade(options, selected.key()),
                            recall,
                            recall ? List.of(result.lines.size()) : List.of()));
                }
            }
        }
        return results;
    }
}
