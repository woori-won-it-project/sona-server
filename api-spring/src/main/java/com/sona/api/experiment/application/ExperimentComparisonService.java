package com.sona.api.experiment.application;

import com.sona.api.document.domain.Document;
import com.sona.api.experiment.api.ExperimentComparisonResponse;
import com.sona.api.experiment.api.ExperimentComparisonResponse.Rates;
import com.sona.api.experiment.api.ExperimentComparisonResponse.Result;
import com.sona.api.experiment.api.ExperimentComparisonResponse.Row;
import com.sona.api.experiment.api.ExperimentComparisonResponse.Version;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponse;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.review.application.ReviewFinder;
import com.sona.api.revision.domain.RevisionSuggestion;
import com.sona.api.revision.domain.RevisionSuggestionRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 13 실험 전후 비교 (수정 전 V_n → 수정 후 V_m). 같은 검수의 완료된 두 실험을 응답 분포와 문항별로 비교한다.
 *
 * <ul>
 *   <li>응답 분포: 정답 / 일반 오답 / 치명적 오답(실제보다 더 받는다고 믿는 보기) / 판단 불가. 비율은 전체 응답 대비 %
 *   <li>문항별: 수정 제안이 있고 두 문서에서 근거가 달라진 것이 확인된 문항만 비교한다.
 *       결과는 오답률(일반 + 치명적 + 판단 불가) 수정 전 → 수정 후
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ExperimentComparisonService {

    static final String METRIC = "오답률";
    /** 수정 후 오답률이 이 값 이하로 내려가면 오해 해소로 본다 */
    static final double RESOLVED_RATE = 20.0;

    private final ReviewFinder reviewFinder;
    private final ExperimentRepository experiments;
    private final ExperimentResponseRepository responses;
    private final QuestionOptionRepository options;
    private final RevisionSuggestionRepository suggestions;
    private final GuideTextReader guideTextReader;

    public ExperimentComparisonResponse compare(
            Long memberId, Long reviewId, Long baselineExperimentId, Long targetExperimentId) {
        reviewFinder.getOwned(memberId, reviewId);
        if (baselineExperimentId == null
                || targetExperimentId == null
                || baselineExperimentId.equals(targetExperimentId)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        Experiment baseline = load(reviewId, baselineExperimentId);
        Experiment target = load(reviewId, targetExperimentId);
        if (baseline.getStatus() != ExperimentStatus.COMPLETED || target.getStatus() != ExperimentStatus.COMPLETED) {
            throw new BusinessException(ErrorCode.COMPARISON_NOT_AVAILABLE);
        }
        if (baseline.getRoundNumber() >= target.getRoundNumber()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }

        List<ExperimentResponse> before = responses.findByExperimentId(baseline.getId());
        List<ExperimentResponse> after = responses.findByExperimentId(target.getId());
        List<Question> questions = before.stream()
                .map(ExperimentResponse::getQuestion)
                .collect(Collectors.toMap(Question::getId, q -> q, (a, b) -> a))
                .values()
                .stream()
                .sorted(Comparator.comparing(Question::getId))
                .toList();
        List<Long> questionIds = questions.stream().map(Question::getId).toList();
        var questionOptions = options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(questionIds);
        Set<String> critical = questionOptions.stream()
                .filter(QuestionOption::isCritical)
                .map(o -> key(o.getQuestion().getId(), o.getOptionKey()))
                .collect(Collectors.toSet());
        Map<Long, String> correctAnswers = questionOptions.stream()
                .filter(QuestionOption::isCorrect)
                .collect(Collectors.toMap(o -> o.getQuestion().getId(), QuestionOption::getOptionText, (a, b) -> a));
        Map<Long, RevisionSuggestion> revisions = suggestions.findByExperimentId(baseline.getId()).stream()
                .collect(Collectors.toMap(s -> s.getQuestion().getId(), s -> s, (a, b) -> a));
        Set<Long> answeredAfter =
                after.stream().map(r -> r.getQuestion().getId()).collect(Collectors.toSet());

        Document originalGuide = guideTextReader.guideOf(baseline.getId()).orElse(null);
        Document revisedGuide = guideTextReader.guideOf(target.getId()).orElse(null);
        String originalText = originalGuide == null ? "" : guideTextReader.textOf(originalGuide);
        String revisedText = revisedGuide == null ? "" : guideTextReader.textOf(revisedGuide);

        List<Row> rows = new ArrayList<>();
        Set<Long> compared = new HashSet<>();
        for (int i = 0; i < questions.size(); i++) {
            Question question = questions.get(i);
            long id = question.getId();
            RevisionSuggestion revision = revisions.get(id);
            if (revision == null || !answeredAfter.contains(id)) {
                continue;
            }
            var original = ReportCalculator.evidence(
                    originalText, List.of(revision.getOriginalText()), correctAnswers.get(id));
            if (original == null) {
                continue;
            }
            // 제안 전문이 아니라 업로드 문서에서 확인한 원문만 내려 보낸다.
            var revised = ReportCalculator.evidence(
                    revisedText, List.of(revision.getSuggestedText()), correctAnswers.get(id));
            if (revised == null
                    && question.getKeyPhrases() != null
                    && ReportCalculator.evidence(
                                    revisedText, List.of(revision.getOriginalText()), correctAnswers.get(id))
                            == null) {
                var phrases = question.getKeyPhrases().lines().toList();
                original = ReportCalculator.evidence(originalText, phrases, correctAnswers.get(id));
                revised = ReportCalculator.evidence(revisedText, phrases, correctAnswers.get(id));
            }
            if (original == null || revised == null || compact(original.text()).equals(compact(revised.text()))) {
                continue;
            }
            Double wrongBefore = wrongRate(before, id, critical);
            Double wrongAfter = wrongRate(after, id, critical);
            rows.add(new Row(
                    id,
                    i + 1,
                    question.getQuestionText(),
                    revision.getSourcePage(),
                    "Q" + (i + 1),
                    original.text(),
                    revised.text(),
                    true,
                    new Result(wrongBefore, wrongAfter, METRIC, label(wrongBefore, wrongAfter))));
            compared.add(id);
        }
        var comparedBefore = before.stream()
                .filter(r -> compared.contains(r.getQuestion().getId()))
                .toList();
        var comparedAfter = after.stream()
                .filter(r -> compared.contains(r.getQuestion().getId()))
                .toList();
        return new ExperimentComparisonResponse(
                reviewId,
                version(baseline, originalGuide, comparedBefore, critical),
                version(target, revisedGuide, comparedAfter, critical),
                rows);
    }

    private static String compact(String text) {
        return text.replaceAll("(?U)\\s+", "");
    }

    private Experiment load(Long reviewId, Long experimentId) {
        return experiments
                .findById(experimentId)
                .filter(e -> e.getReview().getId().equals(reviewId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private Version version(
            Experiment experiment, Document guide, List<ExperimentResponse> rows, Set<String> critical) {
        int correct = 0;
        int incorrect = 0;
        int criticalCount = 0;
        int undetermined = 0;
        for (ExperimentResponse r : rows) {
            switch (grade(r, critical)) {
                case CORRECT -> correct++;
                case CRITICAL -> criticalCount++;
                case INCORRECT -> incorrect++;
                case UNDETERMINED -> undetermined++;
            }
        }
        int total = rows.size();
        Long documentVersion = guide == null ? null : guide.getVersion();
        return new Version(
                experiment.getId(),
                experiment.getRoundNumber(),
                documentVersion,
                total,
                correct,
                incorrect,
                criticalCount,
                undetermined,
                new Rates(percent(correct, total), percent(incorrect, total), percent(criticalCount, total)));
    }

    private static Double wrongRate(List<ExperimentResponse> rows, long questionId, Set<String> critical) {
        List<ExperimentResponse> mine =
                rows.stream().filter(r -> r.getQuestion().getId() == questionId).toList();
        if (mine.isEmpty()) {
            return null;
        }
        long wrong =
                mine.stream().filter(r -> grade(r, critical) != Grade.CORRECT).count();
        return percent((int) wrong, mine.size());
    }

    private static String label(Double before, Double after) {
        if (before == null || after == null) {
            return null;
        }
        if (after <= RESOLVED_RATE && after < before) {
            return "오해 해소";
        }
        if (after < before) {
            return "일부 남음";
        }
        return "개선 없음";
    }

    private enum Grade {
        CORRECT,
        INCORRECT,
        CRITICAL,
        UNDETERMINED
    }

    private static Grade grade(ExperimentResponse r, Set<String> critical) {
        if (r.getGradingResult() == GradingResult.CORRECT) {
            return Grade.CORRECT;
        }
        if (r.getGradingResult() == GradingResult.INCORRECT) {
            return r.getSelectedOption() != null
                            && critical.contains(key(r.getQuestion().getId(), r.getSelectedOption()))
                    ? Grade.CRITICAL
                    : Grade.INCORRECT;
        }
        return Grade.UNDETERMINED;
    }

    private static String key(Long questionId, String optionKey) {
        return questionId + ":" + optionKey;
    }

    private static double percent(int part, int total) {
        return total == 0 ? 0.0 : Math.round(1000.0 * part / total) / 10.0;
    }
}
