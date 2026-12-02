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
import com.sona.api.question.domain.QuestionEvidence;
import com.sona.api.question.domain.QuestionEvidenceRepository;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.review.application.ReviewFinder;
import com.sona.api.revision.domain.RevisionSuggestion;
import com.sona.api.revision.domain.RevisionSuggestionRepository;
import java.util.ArrayList;
import java.util.Comparator;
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
 *   <li>문항별: 수정 전 실험의 09 수정 제안이 있으면 원문 → 수정문, 없으면 상품설명서 근거 문장(바뀌지 않음).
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

    private static final String GUIDE_EVIDENCE_PREFIX = "[상품설명서 근거]";

    private final ReviewFinder reviewFinder;
    private final ExperimentRepository experiments;
    private final ExperimentResponseRepository responses;
    private final QuestionOptionRepository options;
    private final QuestionEvidenceRepository evidences;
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
        Set<String> critical = options.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(questionIds).stream()
                .filter(QuestionOption::isCritical)
                .map(o -> key(o.getQuestion().getId(), o.getOptionKey()))
                .collect(Collectors.toSet());

        Map<Long, RevisionSuggestion> revisions = suggestions.findByExperimentId(baseline.getId()).stream()
                .collect(Collectors.toMap(s -> s.getQuestion().getId(), s -> s, (a, b) -> a));
        Map<Long, List<QuestionEvidence>> guideEvidence = evidences.findByQuestionIdIn(questionIds).stream()
                .filter(e -> e.getEvidenceText().startsWith(GUIDE_EVIDENCE_PREFIX))
                .collect(Collectors.groupingBy(e -> e.getQuestion().getId()));

        List<Row> rows = new ArrayList<>();
        int number = 1;
        for (Question question : questions) {
            long id = question.getId();
            RevisionSuggestion revision = revisions.get(id);
            QuestionEvidence evidence = guideEvidence.getOrDefault(id, List.of()).stream()
                    .findFirst()
                    .orElse(null);
            String original = revision != null
                    ? revision.getOriginalText()
                    : evidence == null
                            ? null
                            : evidence.getEvidenceText()
                                    .substring(GUIDE_EVIDENCE_PREFIX.length())
                                    .strip();
            Integer page = revision != null && revision.getSourcePage() != null
                    ? revision.getSourcePage()
                    : evidence == null ? null : evidence.getSourcePage();
            Double wrongBefore = wrongRate(before, id, critical);
            Double wrongAfter = wrongRate(after, id, critical);
            rows.add(new Row(
                    id,
                    number,
                    question.getQuestionText(),
                    page,
                    "Q" + number,
                    original,
                    revision != null ? revision.getSuggestedText() : original,
                    revision != null,
                    new Result(wrongBefore, wrongAfter, METRIC, label(wrongBefore, wrongAfter))));
            number++;
        }
        return new ExperimentComparisonResponse(
                reviewId, version(baseline, before, critical), version(target, after, critical), rows);
    }

    private Experiment load(Long reviewId, Long experimentId) {
        return experiments
                .findById(experimentId)
                .filter(e -> e.getReview().getId().equals(reviewId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private Version version(Experiment experiment, List<ExperimentResponse> rows, Set<String> critical) {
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
        Long documentVersion = guideTextReader
                .guideOf(experiment.getId())
                .map(Document::getVersion)
                .orElse(null);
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
