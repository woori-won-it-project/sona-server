package com.sona.api.experiment.application;

import com.sona.api.experiment.api.ExperimentReportResponse;
import com.sona.api.experiment.api.ExperimentReportResponse.AnswerReport;
import com.sona.api.experiment.api.ExperimentReportResponse.Causes;
import com.sona.api.experiment.api.ExperimentReportResponse.Evidence;
import com.sona.api.experiment.api.ExperimentReportResponse.Memo;
import com.sona.api.experiment.api.ExperimentReportResponse.OptionCount;
import com.sona.api.experiment.api.ExperimentReportResponse.PersonaReport;
import com.sona.api.experiment.api.ExperimentReportResponse.QuestionReport;
import com.sona.api.experiment.api.ExperimentReportResponse.Summary;
import com.sona.api.experiment.application.ReportCalculator.Cause;
import com.sona.api.experiment.application.ReportCalculator.EvidenceSentence;
import com.sona.api.experiment.application.ReportCalculator.Level;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponse;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.experiment.domain.ReadingMemo;
import com.sona.api.experiment.domain.ReadingMemoRepository;
import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.domain.Persona;
import com.sona.api.persona.domain.ReviewPersona;
import com.sona.api.persona.domain.ReviewPersonaRepository;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 분석 리포트 조회 (이슈 #50). 저장된 응답·메모를 모아 화면에 필요한 값으로 계산한다. 계산 규칙은 {@link ReportCalculator} */
@Service
@RequiredArgsConstructor
public class ExperimentReportService {

    private final ExperimentRepository experimentRepository;
    private final ExperimentResponseRepository experimentResponseRepository;
    private final ReadingMemoRepository readingMemoRepository;
    private final ReviewPersonaRepository reviewPersonaRepository;
    private final QuestionOptionRepository questionOptionRepository;
    private final GuideTextReader guideTextReader;

    /** 한 사람 x 한 문항의 계산 결과 */
    private record Row(
            ExperimentResponse response, QuestionOption chosen, boolean correct, boolean critical, Cause cause) {}

    @Transactional(readOnly = true)
    public ExperimentReportResponse report(Long memberId, Long experimentId) {
        Experiment experiment = experimentRepository
                .findById(experimentId)
                .filter(e -> e.getReview().getMember().getId().equals(memberId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (experiment.getStatus() != ExperimentStatus.COMPLETED) {
            throw new BusinessException(ErrorCode.REPORT_NOT_READY);
        }

        List<ExperimentResponse> responses = experimentResponseRepository.findByExperimentId(experimentId);
        List<Question> questions = responses.stream()
                .map(ExperimentResponse::getQuestion)
                .distinct()
                .sorted(Comparator.comparing(Question::getId))
                .toList();
        Map<Long, List<QuestionOption>> optionsByQuestion = questionOptionRepository
                .findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(
                        questions.stream().map(Question::getId).toList())
                .stream()
                .collect(Collectors.groupingBy(o -> o.getQuestion().getId()));
        Map<Long, ReadingMemo> memos = readingMemoRepository.findByExperimentId(experimentId).stream()
                .collect(Collectors.toMap(m -> m.getReviewPersona().getId(), Function.identity()));
        // 페르소나를 한 번에 불러 N+1 을 피한다
        Map<Long, ReviewPersona> reviewPersonas =
                reviewPersonaRepository
                        .findWithPersonaByReviewId(experiment.getReview().getId())
                        .stream()
                        .collect(Collectors.toMap(ReviewPersona::getId, Function.identity()));

        List<Row> rows = responses.stream()
                .map(r -> toRow(
                        r, optionsByQuestion, memos.get(r.getReviewPersona().getId())))
                .toList();
        Map<Long, List<Row>> rowsByQuestion = rows.stream()
                .collect(Collectors.groupingBy(r -> r.response().getQuestion().getId()));
        Map<Long, List<Row>> rowsByPersona = rows.stream()
                .collect(Collectors.groupingBy(
                        r -> r.response().getReviewPersona().getId()));

        String guideText = guideTextReader
                .guideOf(experimentId)
                .map(guideTextReader::textOf)
                .orElse(null);
        List<QuestionReport> questionReports = new ArrayList<>();
        for (int i = 0; i < questions.size(); i++) {
            Question q = questions.get(i);
            questionReports.add(questionReport(
                    q,
                    i + 1,
                    optionsByQuestion.getOrDefault(q.getId(), List.of()),
                    rowsByQuestion.getOrDefault(q.getId(), List.of()),
                    reviewPersonas,
                    guideText));
        }

        List<PersonaReport> personaReports = rowsByPersona.keySet().stream()
                .sorted()
                .map(id ->
                        personaReport(reviewPersonas.get(id), memos.get(id), rowsByPersona.get(id), questions.size()))
                .filter(Objects::nonNull)
                .toList();

        int risky = (int)
                questionReports.stream().filter(q -> q.level() == Level.RISK).count();
        int overconfident =
                (int) personaReports.stream().filter(p -> p.criticalCount() > 0).count();
        double average = personaReports.isEmpty()
                ? 0.0
                : Math.round(personaReports.stream()
                                        .mapToDouble(PersonaReport::score)
                                        .average()
                                        .orElse(0)
                                * 10)
                        / 10.0;

        return new ExperimentReportResponse(
                experiment.getId(),
                experiment.getReview().getId(),
                experiment.getRoundNumber(),
                experiment.getCreatedAt(),
                new Summary(personaReports.size(), questions.size(), average, risky, overconfident),
                questionReports,
                personaReports);
    }

    private static Row toRow(
            ExperimentResponse r, Map<Long, List<QuestionOption>> optionsByQuestion, ReadingMemo memo) {
        List<QuestionOption> options =
                optionsByQuestion.getOrDefault(r.getQuestion().getId(), List.of());
        QuestionOption chosen = options.stream()
                .filter(o -> o.getOptionKey().equals(r.getSelectedOption()))
                .findFirst()
                .orElse(null);
        String correctText = options.stream()
                .filter(QuestionOption::isCorrect)
                .map(QuestionOption::getOptionText)
                .findFirst()
                .orElse(null);
        boolean correct = r.getGradingResult() == GradingResult.CORRECT;
        boolean critical = !correct && chosen != null && chosen.isCritical();
        boolean inMemo = memo != null
                        && ("가상 고객 시뮬레이션 · 금융지식별 기준 회상률 상 70%, 중 40%, 하 10%".equals(memo.getFirstImpression())
                                || "시연용 시뮬레이션 · 금융지식별 회상률 보정".equals(memo.getFirstImpression()))
                ? r.memoLineNumbers() != null && !r.memoLineNumbers().isEmpty()
                : ReportCalculator.inMemo(memo == null ? null : memo.getMemo(), correctText);
        return new Row(r, chosen, correct, critical, ReportCalculator.cause(correct, r.getEvidenceSeen(), inMemo));
    }

    private static QuestionReport questionReport(
            Question q,
            int number,
            List<QuestionOption> options,
            List<Row> rows,
            Map<Long, ReviewPersona> reviewPersonas,
            String guideText) {
        int total = rows.size();
        int correct = (int) rows.stream().filter(Row::correct).count();
        int critical = (int) rows.stream().filter(Row::critical).count();
        int undetermined = (int) rows.stream()
                .filter(r -> r.response().getGradingResult() == GradingResult.UNDETERMINED)
                .count();
        double accuracy = ReportCalculator.percent(correct, total);

        List<OptionCount> optionCounts = options.stream()
                .map(o -> new OptionCount(o.getOptionKey(), o.getOptionText(), o.isCorrect(), o.isCritical(), (int)
                        rows.stream().filter(r -> r.chosen() == o).count()))
                .toList();

        Map<FinancialLiteracy, Double> byLiteracy = new EnumMap<>(FinancialLiteracy.class);
        for (FinancialLiteracy level : FinancialLiteracy.values()) {
            List<Row> group = rows.stream()
                    .filter(r -> {
                        ReviewPersona rp = reviewPersonas.get(
                                r.response().getReviewPersona().getId());
                        return rp != null && rp.getPersona().getFinancialLiteracy() == level;
                    })
                    .toList();
            if (!group.isEmpty()) {
                byLiteracy.put(
                        level,
                        ReportCalculator.percent(
                                group.stream().filter(Row::correct).count(), group.size()));
            }
        }

        Causes causes = new Causes(
                count(rows, Cause.NOT_SEEN),
                count(rows, Cause.NOT_REMEMBERED),
                count(rows, Cause.REMEMBERED_BUT_WRONG),
                count(rows, Cause.UNKNOWN));

        List<String> keyPhrases = q.getKeyPhrases() == null || q.getKeyPhrases().isBlank()
                ? List.of()
                : Arrays.asList(q.getKeyPhrases().split("\n"));
        String correctAnswer = options.stream()
                .filter(QuestionOption::isCorrect)
                .map(QuestionOption::getOptionText)
                .findFirst()
                .orElse(null);
        EvidenceSentence sentence =
                ReportCalculator.evidence(guideText, keyPhrases, correctAnswer, q.getQuestionText());
        boolean recorded = rows.stream().anyMatch(r -> r.response().getEvidenceSeen() != null);
        Evidence evidence = sentence == null
                ? null
                : new Evidence(
                        sentence.text(),
                        sentence.aside(),
                        recorded
                                ? (int) rows.stream()
                                        .filter(r ->
                                                Boolean.TRUE.equals(r.response().getEvidenceSeen()))
                                        .count()
                                : null);

        return new QuestionReport(
                q.getId(),
                number,
                q.getTitle(),
                q.getQuestionText(),
                correctAnswer,
                q.getReferenceAnswerReason(),
                ReportCalculator.level(accuracy),
                accuracy,
                correct,
                total - correct - critical - undetermined,
                critical,
                undetermined,
                optionCounts,
                byLiteracy,
                causes,
                evidence);
    }

    private static int count(List<Row> rows, Cause cause) {
        return (int) rows.stream().filter(r -> r.cause() == cause).count();
    }

    private static PersonaReport personaReport(ReviewPersona rp, ReadingMemo memo, List<Row> rows, int questionCount) {
        if (rp == null) {
            return null;
        }
        Persona p = rp.getPersona();
        int correct = (int) rows.stream().filter(Row::correct).count();
        int critical = (int) rows.stream().filter(Row::critical).count();
        List<AnswerReport> answers = rows.stream()
                .sorted(Comparator.comparing(r -> r.response().getQuestion().getId()))
                .map(r -> new AnswerReport(
                        r.response().getQuestion().getId(),
                        r.response().getSelectedOption(),
                        r.chosen() == null ? null : r.chosen().getOptionText(),
                        r.response().getGradingResult(),
                        r.critical(),
                        r.response().getResponseReason(),
                        r.cause(),
                        r.response().memoLineNumbers()))
                .toList();
        Memo memoReport = memo == null
                ? null
                : new Memo(
                        memo.getMemo(),
                        memo.getFirstImpression(),
                        memo.getMemoBudget(),
                        memo.getMemo().length(),
                        memo.getReadCount(),
                        memo.getTotalSentences());
        return new PersonaReport(
                rp.getId(),
                p.getId(),
                p.getName(),
                p.getAge(),
                p.getSex(),
                p.getAgeGroup(),
                p.getHousehold(),
                p.getFinancialLiteracy(),
                p.getFinScore(),
                p.getDiligence(),
                p.getEducation(),
                p.getOccupation(),
                p.getDescription(),
                ReportCalculator.percent(correct, questionCount),
                correct,
                critical,
                memoReport,
                memo == null ? List.of() : ids(memo.getMissedQuestionIds()),
                memo == null
                                || memo.getMaskedTerms() == null
                                || memo.getMaskedTerms().isBlank()
                        ? List.of()
                        : List.of(memo.getMaskedTerms().split("\n")),
                answers);
    }

    private static List<Long> ids(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> s.matches("\\d+"))
                .map(Long::valueOf)
                .toList();
    }
}
