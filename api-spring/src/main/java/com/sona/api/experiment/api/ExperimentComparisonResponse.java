package com.sona.api.experiment.api;

import java.util.List;

/**
 * 13 실험 전후 비교 응답. 프론트 {@code experimentComparison.js} 의 readComparison·ComparisonSummary·ClauseComparison 이 쓰는 모양.
 * rates 가 있으면 화면은 정답 / 일반 오답 / 치명적 오답 3분류와 비율 변화를 보여 준다.
 */
public record ExperimentComparisonResponse(Long reviewId, Version baseline, Version target, List<Row> rows) {

    /** 한 실험의 응답 분포. incorrectCount 는 치명적 오답을 뺀 일반 오답 */
    public record Version(
            Long experimentId,
            int roundNumber,
            Long documentVersion,
            int responseCount,
            int correctCount,
            int incorrectCount,
            int criticalCount,
            int undeterminedCount,
            Rates rates) {}

    /** 전체 응답 대비 % (소수 첫째 자리) */
    public record Rates(double correctCount, double incorrectCount, double criticalCount) {}

    /**
     * 문항 하나. before·after 는 수정 전 실험의 수정 제안(원문 → 수정문). 제안이 없으면 상품설명서 근거 문장이 그대로다(revised=false).
     * clause 는 화면 위치 칸 표시용 문항 번호(Q1 ...)
     */
    public record Row(
            Long questionId,
            int number,
            String questionText,
            Integer page,
            String clause,
            String before,
            String after,
            boolean revised,
            Result result) {}

    /** 오답률(일반 + 치명적 + 판단 불가) 수정 전 → 수정 후. label: 오해 해소(20% 이하로 내려감) / 일부 남음 / 개선 없음 */
    public record Result(Double before, Double after, String metric, String label) {}
}
