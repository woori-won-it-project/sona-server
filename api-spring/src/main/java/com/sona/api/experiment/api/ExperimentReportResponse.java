package com.sona.api.experiment.api;

import com.sona.api.experiment.application.ReportCalculator.Cause;
import com.sona.api.experiment.application.ReportCalculator.Level;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.persona.domain.AgeGroup;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.domain.Household;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 분석 리포트 (이슈 #50). 화면의 요약 · 문항별 · 페르소나 탭이 이 응답 하나로 그려진다.
 * 고객 유형별(나이 x 금융지식 x 가구) 집계는 personas 로 프론트가 계산한다.
 * 문항 순서(number)는 질문 id 순이고, 화면의 Q1, Q2 ... 와 같다.
 */
public record ExperimentReportResponse(
        Long experimentId,
        Long reviewId,
        Integer roundNumber,
        LocalDateTime createdAt,
        Summary summary,
        List<QuestionReport> questions,
        List<PersonaReport> personas) {

    /**
     * @param averageScore 페르소나 점수(맞힌 문항 / 전체 문항 x 100) 평균
     * @param riskyQuestionCount 정답률 50% 미만 문항 수
     * @param overconfidentPersonaCount 치명적 오답(보장을 실제보다 크게 믿은 답)을 한 문항 이상 고른 사람 수
     */
    public record Summary(
            int personaCount,
            int questionCount,
            double averageScore,
            int riskyQuestionCount,
            int overconfidentPersonaCount) {}

    /**
     * @param wrongCount 치명적이지 않은 오답 수
     * @param criticalCount 치명적 오답 수
     * @param undeterminedCount 답을 받지 못한 수
     * @param accuracyByLiteracy 금융지식 단계별 정답률
     * @param evidence 정답 근거 문장. 핵심 문구가 없는 질문이면 null
     */
    public record QuestionReport(
            Long questionId,
            int number,
            String title,
            String questionText,
            String correctAnswer,
            String referenceReason,
            Level level,
            double accuracy,
            int correctCount,
            int wrongCount,
            int criticalCount,
            int undeterminedCount,
            List<OptionCount> options,
            Map<FinancialLiteracy, Double> accuracyByLiteracy,
            Causes causes,
            Evidence evidence) {}

    public record OptionCount(String key, String text, boolean correct, boolean critical, int count) {}

    /** 틀린 사람을 원인별로 센 값. unknown 은 근거를 봤는지 기록이 없는 예전 실험 */
    public record Causes(int notSeen, int notRemembered, int rememberedButWrong, int unknown) {}

    /** @param readCount 이 근거 문장을 읽은 사람 수. 기록이 없는 예전 실험이면 null */
    public record Evidence(String text, boolean aside, Integer readCount) {}

    /**
     * @param score 맞힌 문항 / 전체 문항 x 100
     * @param missedQuestionIds 읽다가 통째로 놓친 내용의 질문 id
     * @param maskedTerms 어려워서 □□ 로 가려진 용어
     */
    public record PersonaReport(
            Long reviewPersonaId,
            Long personaId,
            String name,
            Integer age,
            String sex,
            AgeGroup ageGroup,
            Household household,
            FinancialLiteracy financialLiteracy,
            BigDecimal finScore,
            BigDecimal diligence,
            String education,
            String occupation,
            String description,
            double score,
            int correctCount,
            int criticalCount,
            Memo memo,
            List<Long> missedQuestionIds,
            List<String> maskedTerms,
            List<AnswerReport> answers) {}

    /**
     * @param budget 메모 글자 수 한도 (기억할 수 있는 양). 예전 실험이면 null
     * @param length 메모 글자 수
     */
    public record Memo(
            String text,
            String firstImpression,
            Integer budget,
            int length,
            Integer readCount,
            Integer totalSentences) {}

    /** @param memoLines 이 답을 고를 때 본 메모 줄 번호 (1부터). 기록이 없는 예전 실험이면 null, 짐작으로 골랐으면 빈 목록 */
    public record AnswerReport(
            Long questionId,
            String selectedOption,
            String selectedOptionText,
            GradingResult gradingResult,
            boolean critical,
            String reason,
            Cause cause,
            List<Integer> memoLines) {}
}
