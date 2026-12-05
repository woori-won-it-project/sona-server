package com.sona.api.experiment.application;

import com.sona.api.document.domain.Document;
import com.sona.api.experiment.application.RunPlan.PersonaSlot;
import com.sona.api.experiment.application.RunPlan.QuestionSnapshot;
import com.sona.api.experiment.domain.Experiment;
import com.sona.api.experiment.domain.ExperimentRepository;
import com.sona.api.experiment.domain.ExperimentResponse;
import com.sona.api.experiment.domain.ExperimentResponseRepository;
import com.sona.api.experiment.domain.ExperimentStatus;
import com.sona.api.experiment.domain.GradingResult;
import com.sona.api.experiment.domain.ReadingMemo;
import com.sona.api.experiment.domain.ReadingMemoPart;
import com.sona.api.experiment.domain.ReadingMemoPartRepository;
import com.sona.api.experiment.domain.ReadingMemoRepository;
import com.sona.api.persona.ai.PersonaAi.GeneratedOptions;
import com.sona.api.persona.application.PersonaCard;
import com.sona.api.persona.domain.FinancialLiteracy;
import com.sona.api.persona.domain.Persona;
import com.sona.api.persona.domain.ReviewPersona;
import com.sona.api.persona.domain.ReviewPersonaRepository;
import com.sona.api.persona.engine.PersonaProfile;
import com.sona.api.persona.engine.ReadResult;
import com.sona.api.question.application.QuestionApprovalChecker;
import com.sona.api.question.domain.Question;
import com.sona.api.question.domain.QuestionOption;
import com.sona.api.question.domain.QuestionOptionRepository;
import com.sona.api.question.domain.QuestionRepository;
import com.sona.api.review.domain.ReviewStep;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 실험 실행 중 DB 를 읽고 쓰는 단계들. 단계마다 짧은 트랜잭션으로 끊는다 (AI 호출 동안 트랜잭션을 잡지 않으려고). */
@Component
@RequiredArgsConstructor
public class ExperimentSteps {

    private static final List<String> KEYS = List.of("A", "B", "C");

    private final ExperimentRepository experimentRepository;
    private final ExperimentResponseRepository experimentResponseRepository;
    private final ReadingMemoRepository readingMemoRepository;
    private final ReadingMemoPartRepository readingMemoPartRepository;
    private final ReviewPersonaRepository reviewPersonaRepository;
    private final QuestionRepository questionRepository;
    private final QuestionOptionRepository questionOptionRepository;
    private final QuestionApprovalChecker questionApprovalChecker;
    private final GuideTextReader guideTextReader;
    private final ExperimentRuns runs;

    /**
     * @param evidenceSeen 정답 근거 문장을 하나라도 읽었나. 핵심 문구가 없는 질문이면 null
     * @param memoLines 이 답을 고를 때 본 메모 줄 번호 (1부터)
     */
    public record GradedAnswer(
            long questionId,
            String option,
            String reason,
            GradingResult result,
            Boolean evidenceSeen,
            List<Integer> memoLines) {}

    @Transactional(readOnly = true)
    public RunPlan prepare(long experimentId) {
        Experiment experiment = experimentRepository.findById(experimentId).orElseThrow();
        Long reviewId = experiment.getReview().getId();

        Document guide = guideOf(experimentId);
        String guideText = guideText(guide);
        if (guideText.isBlank()) {
            throw new IllegalStateException("상품설명서 텍스트가 비어 있습니다 (조항 추출 전).");
        }
        // 재실험이면 첫 실험의 설명서 길이로 메모 한도를 정한다 (설명서만 바뀌고 사람은 그대로)
        Experiment first = experiment;
        while (first.getParentExperiment() != null) {
            first = first.getParentExperiment();
        }
        String baselineText = first == experiment ? null : guideText(guideOf(first.getId()));
        int memoDocChars = baselineText == null ? guideText.length() : baselineText.length();

        List<ReviewPersona> selected = reviewPersonaRepository.findWithPersonaByReviewId(reviewId);
        Map<FinancialLiteracy, Double> finMean = finScoreMean(selected);
        List<PersonaSlot> personas =
                selected.stream().map(rp -> slot(rp, finMean)).toList();
        List<QuestionSnapshot> questions = questionApprovalChecker.requireApproved(reviewId).stream()
                .map(q -> new QuestionSnapshot(
                        q.getId(),
                        q.getQuestionText(),
                        q.getReferenceAnswer() == null
                                ? ""
                                : q.getReferenceAnswer().name(),
                        q.getReferenceAnswerReason()))
                .toList();
        return new RunPlan(
                experimentId,
                experiment.isInitial(),
                guide.getId(),
                guideText,
                memoDocChars,
                baselineText,
                first == experiment ? null : first.getId(),
                personas,
                questions);
    }

    private String guideText(Document guide) {
        return guideTextReader.textOf(guide);
    }

    /** 금융지식 단계별 개인 점수 평균 (점수가 있는 페르소나만). 같은 단계 안의 미세 보정 기준 */
    static Map<FinancialLiteracy, Double> finScoreMean(List<ReviewPersona> selected) {
        return selected.stream()
                .map(ReviewPersona::getPersona)
                .filter(p -> p.getFinScore() != null)
                .collect(Collectors.groupingBy(
                        Persona::getFinancialLiteracy,
                        Collectors.averagingDouble(p -> p.getFinScore().doubleValue())));
    }

    private Document guideOf(long experimentId) {
        return guideTextReader.guideOf(experimentId).orElseThrow(() -> new IllegalStateException("실험에 상품설명서가 없습니다."));
    }

    private static PersonaSlot slot(ReviewPersona rp, Map<FinancialLiteracy, Double> finMean) {
        Persona p = rp.getPersona();
        double finDelta = p.getFinScore() == null || !finMean.containsKey(p.getFinancialLiteracy())
                ? 0.0
                : (p.getFinScore().doubleValue() - finMean.get(p.getFinancialLiteracy())) / 100.0;
        PersonaProfile profile = new PersonaProfile(
                p.getId(),
                p.getFinancialLiteracy(),
                p.getDiligence().doubleValue(),
                p.getDisposition(),
                p.getAgeGroup().memoryFactor(),
                finDelta);
        return new PersonaSlot(
                rp.getId(), profile, p.getInfoPath(), PersonaCard.forAnswer(p), PersonaCard.forReading(p));
    }

    @Transactional(readOnly = true)
    public boolean rootUsedDemoRecall(Long rootId) {
        return rootId != null
                && readingMemoRepository.existsByExperimentIdAndFirstImpression(rootId, DemoRecallPanel.LABEL);
    }

    /** 보기가 없는 질문 id */
    @Transactional(readOnly = true)
    public List<Long> questionsWithoutOptions(Collection<Long> questionIds) {
        Set<Long> having =
                questionOptionRepository.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(questionIds).stream()
                        .map(o -> o.getQuestion().getId())
                        .collect(Collectors.toSet());
        return questionIds.stream().filter(id -> !having.contains(id)).toList();
    }

    /** AI 가 만든 보기를 저장한다. 정답 위치는 질문 id 로 섞어 고정한다 (같은 질문은 언제나 같은 순서) */
    @Transactional
    public void saveOptions(List<GeneratedOptions> generated, String guideText) {
        String compactGuide = guideText.replace(" ", "");
        for (GeneratedOptions g : generated) {
            if (g.wrong() == null || g.wrong().size() < 2 || g.correct() == null) {
                throw new IllegalStateException("보기를 3개 만들지 못했습니다. questionId=" + g.questionId());
            }
            Question question = questionRepository.findById(g.questionId()).orElseThrow();
            List<Grader.Option> opts = new ArrayList<>();
            opts.add(new Grader.Option(null, g.correct(), true, false));
            g.wrong().stream().limit(2).forEach(w -> opts.add(new Grader.Option(null, w.text(), false, w.critical())));
            Collections.shuffle(opts, new Random(g.questionId()));
            for (int i = 0; i < opts.size(); i++) {
                Grader.Option o = opts.get(i);
                questionOptionRepository.save(QuestionOption.builder()
                        .question(question)
                        .optionKey(KEYS.get(i))
                        .optionText(o.text())
                        .correct(o.correct())
                        .critical(o.critical())
                        .build());
            }
            // 설명서에 글자 그대로 있는 문구만 남긴다 (띄어쓰기 무시)
            List<String> phrases = g.keyPhrases() == null
                    ? List.of()
                    : g.keyPhrases().stream()
                            .filter(k -> k != null && !k.isBlank() && compactGuide.contains(k.replace(" ", "")))
                            .toList();
            question.assignKeyPhrases(String.join("\n", phrases));
        }
    }

    /** 질문 id → 보기 (A, B, C 순) */
    @Transactional(readOnly = true)
    public Map<Long, List<Grader.Option>> loadOptions(Collection<Long> questionIds) {
        Map<Long, List<Grader.Option>> out = new LinkedHashMap<>();
        for (QuestionOption o :
                questionOptionRepository.findByQuestionIdInOrderByQuestionIdAscOptionKeyAsc(questionIds)) {
            out.computeIfAbsent(o.getQuestion().getId(), k -> new ArrayList<>())
                    .add(new Grader.Option(o.getOptionKey(), o.getOptionText(), o.isCorrect(), o.isCritical()));
        }
        return out;
    }

    /** 질문 id → 핵심 문구 (보기를 만든 뒤 다시 읽는다) */
    @Transactional(readOnly = true)
    public Map<Long, List<String>> loadKeyPhrases(Collection<Long> questionIds) {
        Map<Long, List<String>> out = new LinkedHashMap<>();
        for (Question q : questionRepository.findAllById(questionIds)) {
            String k = q.getKeyPhrases();
            out.put(q.getId(), k == null || k.isBlank() ? List.of() : List.of(k.split("\n")));
        }
        return out;
    }

    /** 메모 한 구간: 읽은 글, 메모 한도, AI 가 쓴 줄(자르기 전), 첫인상 */
    public record PartMemo(String seenText, int budget, List<String> lines, String firstImpression) {}

    /** 첫 실험에서 이 사람이 쓴 것: 구간 메모, 합친 메모, 질문별 답(보기·이유). 다시 쓸 게 없으면 비어 있다 */
    public record Reusable(List<PartMemo> parts, String memo, Map<Long, PriorAnswer> answers) {
        public static final Reusable NONE = new Reusable(List.of(), null, Map.of());

        /** 같은 글을 같은 한도로 읽은 구간 메모 */
        public Optional<PartMemo> part(String seenText, int budget) {
            return parts.stream()
                    .filter(p -> p.budget() == budget && p.seenText().equals(seenText))
                    .findFirst();
        }
    }

    public record PriorAnswer(String option, String reason, List<Integer> memoLines) {}

    /** 재실험: 첫 실험의 용어 목록. 첫 실험이거나 이 칸이 생기기 전 실험이면 null */
    @Transactional(readOnly = true)
    public List<String> hardTermsOf(Long rootExperimentId) {
        return rootExperimentId == null
                ? null
                : experimentRepository
                        .findById(rootExperimentId)
                        .map(Experiment::hardTermList)
                        .orElse(null);
    }

    @Transactional
    public void recordHardTerms(long experimentId, List<String> terms) {
        experimentRepository.findById(experimentId).orElseThrow().recordHardTerms(terms);
    }

    /** 재실험: 첫 실험에서 이 사람이 남긴 구간 메모·메모·답 */
    @Transactional(readOnly = true)
    public Reusable reusableOf(Long rootExperimentId, long reviewPersonaId) {
        if (rootExperimentId == null) {
            return Reusable.NONE;
        }
        List<PartMemo> parts =
                readingMemoPartRepository
                        .findByExperimentIdAndReviewPersonaId(rootExperimentId, reviewPersonaId)
                        .stream()
                        .map(p -> new PartMemo(p.getSeenText(), p.getMemoBudget(), p.lines(), p.getFirstImpression()))
                        .toList();
        String memo = readingMemoRepository
                .findByExperimentIdAndReviewPersonaId(rootExperimentId, reviewPersonaId)
                .map(ReadingMemo::getMemo)
                .orElse(null);
        Map<Long, PriorAnswer> answers = new HashMap<>();
        for (ExperimentResponse r :
                experimentResponseRepository.findByExperimentIdAndReviewPersonaId(rootExperimentId, reviewPersonaId)) {
            answers.put(
                    r.getQuestion().getId(),
                    new PriorAnswer(
                            r.getSelectedOption(),
                            r.getResponseReason(),
                            r.memoLineNumbers() == null ? List.of() : r.memoLineNumbers()));
        }
        return new Reusable(parts, memo, answers);
    }

    @Transactional
    public void saveResult(
            long experimentId,
            UUID attempt,
            long reviewPersonaId,
            String memo,
            String firstImpression,
            ReadResult read,
            List<GradedAnswer> answers) {
        saveResult(experimentId, attempt, reviewPersonaId, memo, firstImpression, read, answers, List.of());
    }

    /** 이번 실행이 실험을 맡고 있을 때만 저장한다 (이슈 #187). 아니면 {@link ExperimentLeaseLostException} */
    @Transactional
    public void saveResult(
            long experimentId,
            UUID attempt,
            long reviewPersonaId,
            String memo,
            String firstImpression,
            ReadResult read,
            List<GradedAnswer> answers,
            List<PartMemo> parts) {
        requireHeld(experimentId, attempt);
        Experiment experiment = experimentRepository.getReferenceById(experimentId);
        ReviewPersona reviewPersona = reviewPersonaRepository.getReferenceById(reviewPersonaId);
        Document guide = guideOf(experimentId);
        readingMemoRepository.save(ReadingMemo.builder()
                .experiment(experiment)
                .reviewPersona(reviewPersona)
                .memo(memo)
                .firstImpression(firstImpression)
                .readCount(read.readCount())
                .totalSentences(read.totalSentences())
                .memoBudget(read.memoBudget())
                .missedQuestionIds(String.join(",", read.missedUnits()))
                .maskedTerms(String.join("\n", read.maskedTerms()))
                .build());
        for (int i = 0; i < parts.size(); i++) {
            PartMemo part = parts.get(i);
            readingMemoPartRepository.save(ReadingMemoPart.builder()
                    .experiment(experiment)
                    .reviewPersona(reviewPersona)
                    .partIndex(i)
                    .seenText(part.seenText())
                    .memoBudget(part.budget())
                    .lines(part.lines())
                    .firstImpression(part.firstImpression())
                    .build());
        }
        for (GradedAnswer a : answers) {
            experimentResponseRepository.save(ExperimentResponse.builder()
                    .experiment(experiment)
                    .reviewPersona(reviewPersona)
                    .document(guide)
                    .question(questionRepository.getReferenceById(a.questionId()))
                    .selectedOption(a.option())
                    .responseReason(a.reason())
                    .gradingResult(a.result())
                    .evidenceSeen(a.evidenceSeen())
                    .memoLines(a.memoLines())
                    .build());
        }
    }

    /** 이번 실행이 실험을 맡고 있을 때만 완료한다 (이슈 #187). 아니면 {@link ExperimentLeaseLostException} */
    @Transactional
    public void complete(long experimentId, UUID attempt) {
        requireHeld(experimentId, attempt);
        runs.clearLease(experimentId);
        Experiment experiment = experimentRepository.findById(experimentId).orElseThrow();
        experiment.complete();
        experiment.getReview().moveTo(ReviewStep.REPORT);
        experiment.getReview().complete();
    }

    /**
     * 실험 실행을 맡는다 (이슈 #93, #187). 아직 아무도 맡지 않은 RUNNING 실험이면 이번 실행(attempt)으로 맡고, 반쯤 저장된 응답·메모를 지운 뒤
     * true. 이미 끝났거나, 없거나, 다른 실행이 맡고 있으면 false (같은 메시지가 다시 왔거나 두 서버가 같은 메시지를 받은 경우).
     */
    @Transactional
    public boolean claimForRun(long experimentId, UUID attempt, String owner) {
        if (!runs.claimRun(experimentId, attempt, owner)) {
            return false;
        }
        experimentResponseRepository.deleteByExperimentId(experimentId);
        readingMemoRepository.deleteByExperimentId(experimentId);
        readingMemoPartRepository.deleteByExperimentId(experimentId);
        return true;
    }

    /** 이번 실행이 맡고 있을 때만 실패 처리한다. 다른 실행으로 넘어갔으면 false (새 실행을 실패시키지 않게) */
    @Transactional
    public boolean failRun(long experimentId, UUID attempt) {
        if (!runs.holds(experimentId, attempt)) {
            return false;
        }
        runs.clearLease(experimentId);
        fail(experimentId);
        return true;
    }

    /** 복구: lease 가 지나고 실행 횟수를 다 쓴 실험을 실패 처리한다. 다른 서버가 먼저 처리했으면 false */
    @Transactional
    public boolean failExhausted(ExperimentRuns.Expired run) {
        if (!runs.claimExhausted(run)) {
            return false;
        }
        fail(run.id());
        return true;
    }

    private void requireHeld(long experimentId, UUID attempt) {
        if (!runs.holds(experimentId, attempt)) {
            throw new ExperimentLeaseLostException(experimentId);
        }
    }

    /** 아직 실행 중으로 남은 실험만 실패 처리한다 (스레드 방식에서 재시작으로 끊긴 실험) */
    @Transactional
    public boolean failIfRunning(long experimentId) {
        Experiment experiment = experimentRepository.findById(experimentId).orElse(null);
        if (experiment == null || experiment.getStatus() != ExperimentStatus.RUNNING) {
            return false;
        }
        fail(experimentId);
        return true;
    }

    /** 실행 중으로 남은 실험 ID (스레드 방식에서 재시작으로 끊긴 실험 정리용) */
    @Transactional(readOnly = true)
    public List<Long> runningExperimentIds() {
        return experimentRepository.findByStatus(ExperimentStatus.RUNNING).stream()
                .map(Experiment::getId)
                .toList();
    }

    /** 실패: 그 실험의 응답·메모를 지우고, 검수 단계를 실험 전으로 되돌린다 (api.md 20) */
    @Transactional
    public void fail(long experimentId) {
        Experiment experiment = experimentRepository.findById(experimentId).orElseThrow();
        experimentResponseRepository.deleteByExperimentId(experimentId);
        readingMemoRepository.deleteByExperimentId(experimentId);
        readingMemoPartRepository.deleteByExperimentId(experimentId);
        experiment.fail();
        experiment.getReview().moveTo(experiment.isInitial() ? ReviewStep.PERSONA_SELECT : ReviewStep.REUPLOAD);
    }
}
