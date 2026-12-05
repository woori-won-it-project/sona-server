package com.sona.api.experiment.application;

import com.sona.api.experiment.application.ExperimentSteps.GradedAnswer;
import com.sona.api.experiment.application.ExperimentSteps.PartMemo;
import com.sona.api.experiment.application.ExperimentSteps.PriorAnswer;
import com.sona.api.experiment.application.ExperimentSteps.Reusable;
import com.sona.api.experiment.application.RunPlan.PersonaSlot;
import com.sona.api.experiment.application.RunPlan.QuestionSnapshot;
import com.sona.api.persona.ai.PersonaAi;
import com.sona.api.persona.ai.PersonaAi.GeneratedOptions;
import com.sona.api.persona.ai.PersonaAi.Memo;
import com.sona.api.persona.ai.PersonaAi.OptionView;
import com.sona.api.persona.ai.PersonaAi.PersonaAnswer;
import com.sona.api.persona.ai.PersonaAi.QuestionBrief;
import com.sona.api.persona.ai.PersonaAi.QuestionWithOptions;
import com.sona.api.persona.application.PersonaCard;
import com.sona.api.persona.domain.InfoPath;
import com.sona.api.persona.engine.ContentUnit;
import com.sona.api.persona.engine.PersonaReader;
import com.sona.api.persona.engine.ReadResult;
import com.sona.api.persona.engine.SeededRandom;
import com.sona.api.persona.engine.SentenceSplitter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * 실험 백그라운드 실행 (spec 4.7.2).
 * 1) 질문마다 3지선다 보기 준비 (없으면 AI 가 한 번 만들고 저장)
 * 2) 페르소나마다: 정보 경로의 글을 규칙대로 덜어 내 읽기 → 메모 → 메모만 보고 보기 고르기 → 코드 채점 → 저장
 * 3) 모두 끝나면 COMPLETED, 하나라도 실패하면 FAILED (응답·메모 삭제)
 *
 * <p>실행 lease (이슈 #187): 실행을 맡을 때 이번 실행 ID(attempt)를 실험 행에 적고({@link ExperimentSteps#claimForRun}), 실행 동안
 * {@link ExperimentLease} 가 lease 를 늘린다. 저장·완료·실패는 이 실행이 아직 맡고 있을 때만 된다. 앱 종료·DB 오류로 끝내지 못하면 실패로
 * 저장하지 않고 lease 를 놓는다 → 복구 작업이 다시 발행한다 (최대 3번).
 *
 * 누가 실행을 시작하는지는 {@code sona.experiment.queue} 로 정한다 (이슈 #93).
 * rabbit = RabbitMQ 큐({@code RabbitExperimentQueue}), thread = 같은 앱의 스레드 풀({@code ThreadExperimentLauncher}).
 */
@Slf4j
@Component
public class ExperimentRunner {

    private final ExperimentSteps steps;
    private final PersonaAi ai;
    private final FairPersonaExecutor personaExecutor;
    private final ExperimentRuns runs;
    private final ExperimentLease lease;
    private final String owner;
    // 메트릭: 태그에 실험 ID 를 넣지 않는다 (시계열 폭증 방지). 시작 전부터 0 으로 보이게 미리 등록
    private final Counter started;
    private final Timer succeeded;
    private final Timer failed;

    public ExperimentRunner(
            ExperimentSteps steps,
            PersonaAi ai,
            FairPersonaExecutor personaExecutor,
            ExperimentRuns runs,
            ExperimentLease lease,
            @Value("${sona.instance-id:${HOSTNAME:local}}") String owner,
            MeterRegistry registry) {
        this.steps = steps;
        this.ai = ai;
        this.personaExecutor = personaExecutor;
        this.runs = runs;
        this.lease = lease;
        this.owner = owner.length() > 100 ? owner.substring(0, 100) : owner;
        this.started = Counter.builder("sona.experiment.started")
                .description("시작한 실험 수")
                .register(registry);
        this.succeeded = runs(registry, "success");
        this.failed = runs(registry, "failure");
    }

    private static Timer runs(MeterRegistry registry, String outcome) {
        return Timer.builder("sona.experiment.runs")
                .description("실험 실행 시간과 결과")
                .tag("outcome", outcome)
                .register(registry);
    }

    /**
     * 큐(또는 스레드)에서 받은 실험 실행 (이슈 #93, #187). 아직 아무도 맡지 않은 실험이면 맡아서 반쯤 저장된 결과를 지우고 처음부터 돈다. 이미
     * 끝났거나 다른 실행이 맡고 있으면 건너뛴다. 예외를 밖으로 내지 않는다 (같은 실험을 큐가 계속 다시 주지 않게).
     */
    public void runQueued(long experimentId) {
        UUID attempt = UUID.randomUUID();
        if (!steps.claimForRun(experimentId, attempt, owner)) {
            log.info("끝났거나 다른 실행이 맡은 실험이라 건너뜀 experimentId={}", experimentId);
            return;
        }
        lease.track(experimentId, attempt);
        try {
            run(experimentId, attempt);
        } finally {
            lease.untrack(attempt);
        }
    }

    private void run(long experimentId, UUID attempt) {
        started.increment();
        long startedAt = System.nanoTime();
        log.info("실험 실행 시작 experimentId={} attempt={} owner={}", experimentId, attempt, owner);
        try {
            RunPlan plan = steps.prepare(experimentId);
            List<Long> questionIds =
                    plan.questions().stream().map(QuestionSnapshot::questionId).toList();
            prepareOptions(plan, questionIds);
            Map<Long, List<Grader.Option>> options = steps.loadOptions(questionIds);
            Map<Long, List<String>> keyPhrases = steps.loadKeyPhrases(questionIds);

            List<QuestionWithOptions> views = plan.questions().stream()
                    .map(q -> new QuestionWithOptions(
                            q.questionId(),
                            q.questionText(),
                            options.get(q.questionId()).stream()
                                    .map(o -> new OptionView(o.key(), o.text()))
                                    .toList()))
                    .toList();
            // 문구가 설명서 줄을 넘어 이어져도 찾도록 설명서 문장을 보고 맞춘다 (이슈 #135)
            List<String> guideSentences = SentenceSplitter.split(plan.guideText());
            List<ContentUnit> units = plan.questions().stream()
                    .map(q -> ContentUnit.of(
                            String.valueOf(q.questionId()),
                            keyPhrases.getOrDefault(q.questionId(), List.of()),
                            guideSentences))
                    .filter(u -> !u.phrases().isEmpty())
                    .toList();
            // 재실험은 첫 실험 용어 목록을 그대로 쓴다: AI 가 매번 다르게 뽑으면 가려지는 단어가 달라져 점수가 흔들린다
            List<String> rootTerms = steps.hardTermsOf(plan.rootExperimentId());
            List<String> hardTerms = rootTerms != null ? rootTerms : ai.extractHardTerms(plan.guideText());
            steps.recordHardTerms(plan.experimentId(), hardTerms);
            String agentTalk = plan.needsAgentTalk() ? ai.agentTalk(plan.guideText()) : null;

            List<CompletableFuture<Void>> jobs = plan.personas().stream()
                    // 실험마다 따로 줄을 세워 돌아가며 실행한다. 작은 실험이 큰 실험 뒤에서 기다리지 않게 (이슈 #136)
                    .map(slot -> personaExecutor.submit(experimentId, () -> {
                        // lease 를 잃었으면 남은 페르소나는 AI 를 부르지 않고 바로 끝낸다
                        if (lease.lost(attempt)) {
                            throw new ExperimentLeaseLostException(experimentId);
                        }
                        runPersona(plan, attempt, slot, agentTalk, units, hardTerms, views, options);
                    }))
                    .toList();
            CompletableFuture.allOf(jobs.toArray(new CompletableFuture[0])).join();

            steps.complete(experimentId, attempt);
            succeeded.record(Duration.ofNanos(System.nanoTime() - startedAt));
            log.info(
                    "실험 완료 experimentId={} personas={} questions={}",
                    experimentId,
                    plan.personas().size(),
                    questionIds.size());
        } catch (RuntimeException e) {
            stopped(experimentId, attempt, startedAt, e);
        }
    }

    /** 실행이 예외로 끝났을 때: lease 를 잃었으면 손대지 않고, 앱 종료·DB 오류면 lease 를 놓고, 그 밖의 오류만 FAILED */
    private void stopped(long experimentId, UUID attempt, long startedAt, RuntimeException e) {
        if (has(e, ExperimentLeaseLostException.class)) {
            log.warn("실험 lease 를 잃어 이 실행을 멈춤 experimentId={} attempt={}", experimentId, attempt);
            return;
        }
        if (retryable(e)) {
            boolean released = releaseQuietly(experimentId, attempt);
            log.warn(
                    "실험을 끝내지 못해 lease 를 놓음 (복구가 다시 실행) experimentId={} attempt={} released={} reason={}",
                    experimentId,
                    attempt,
                    released,
                    e.toString());
            return;
        }
        failed.record(Duration.ofNanos(System.nanoTime() - startedAt));
        log.error("실험 실패 experimentId={}", experimentId, e);
        try {
            if (!steps.failRun(experimentId, attempt)) {
                log.warn("다른 실행이 맡은 실험이라 실패로 저장하지 않음 experimentId={}", experimentId);
            }
        } catch (RuntimeException failToSave) {
            log.error("실험 실패 저장 오류 (lease 가 지나면 복구가 처리) experimentId={}", experimentId, failToSave);
        }
    }

    /** 다시 돌리면 될 수 있는 실패: 앱 종료로 페르소나 스레드가 닫힘, 인터럽트, DB·트랜잭션 오류 */
    private static boolean retryable(Throwable e) {
        return Thread.currentThread().isInterrupted()
                || has(e, FairPersonaExecutor.ClosedException.class)
                || has(e, InterruptedException.class)
                || has(e, DataAccessException.class)
                || has(e, TransactionException.class);
    }

    private boolean releaseQuietly(long experimentId, UUID attempt) {
        try {
            return runs.release(experimentId, attempt);
        } catch (RuntimeException e) {
            // DB 가 안 되면 lease 가 2분 뒤 저절로 지나 복구된다
            return false;
        }
    }

    private static boolean has(Throwable e, Class<? extends Throwable> type) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }

    private void prepareOptions(RunPlan plan, List<Long> questionIds) {
        List<Long> missing = steps.questionsWithoutOptions(questionIds);
        if (missing.isEmpty()) {
            return;
        }
        List<QuestionBrief> briefs = plan.questions().stream()
                .filter(q -> missing.contains(q.questionId()))
                .map(q -> new QuestionBrief(q.questionId(), q.questionText(), q.referenceAnswer(), q.referenceReason()))
                .toList();
        Map<Long, GeneratedOptions> byId = ai.generateOptions(plan.guideText(), briefs).stream()
                .filter(g -> missing.contains(g.questionId()))
                .collect(Collectors.toMap(GeneratedOptions::questionId, Function.identity(), (a, b) -> a));
        if (byId.size() != missing.size()) {
            throw new IllegalStateException("보기를 만들지 못한 질문이 있습니다. 필요=" + missing + ", 받은=" + byId.keySet());
        }
        steps.saveOptions(new ArrayList<>(byId.values()), plan.guideText());
    }

    /** Starts at a reproducible, answer-blind position. Keep original option keys for grading. */
    static List<QuestionWithOptions> orderedForPersona(long seed, List<QuestionWithOptions> questions) {
        return questions.stream()
                .map(q -> {
                    var options = new ArrayList<>(q.options());
                    int offset = (int) (SeededRandom.next(seed, "guess:" + q.questionId()) * options.size());
                    Collections.rotate(options, offset);
                    return new QuestionWithOptions(q.questionId(), q.questionText(), options);
                })
                .toList();
    }

    private void runPersona(
            RunPlan plan,
            UUID attempt,
            PersonaSlot slot,
            String agentTalk,
            List<ContentUnit> units,
            List<String> hardTerms,
            List<QuestionWithOptions> views,
            Map<Long, List<Grader.Option>> options) {
        String text = slot.infoPath() == InfoPath.GUIDE ? plan.guideText() : agentTalk;
        // 재실험이면 첫 실험 설명서와 맞대어 읽는다: 고친 문장도 같은 사람은 같은 제비로 읽는다 (설계사 말은 매번 새로 만들어 제외)
        String baseline = slot.infoPath() == InfoPath.GUIDE ? plan.baselineText() : null;
        ReadResult read = PersonaReader.read(slot.profile(), text, units, hardTerms, plan.memoDocChars(), baseline);

        // 재실험: 첫 실험에서 같은 글을 같은 한도로 읽은 구간 메모와, 메모가 같을 때의 답을 그대로 다시 쓴다
        Reusable prior = slot.infoPath() == InfoPath.GUIDE
                ? steps.reusableOf(plan.rootExperimentId(), slot.reviewPersonaId())
                : Reusable.NONE;

        // 구간 나눠 메모 (상 4 · 중 3 · 하 1): 구간마다 한도/구간 수만큼 적고 이어 붙인다
        List<String> parts = PersonaReader.splitForMemo(
                read.seenText(), PersonaReader.memoChunks(slot.profile().literacy()));
        int subBudget = read.memoBudget() / Math.max(1, parts.size());
        List<String> written = new ArrayList<>();
        List<PartMemo> partMemos = new ArrayList<>();
        String firstImpression = null;
        int reusedParts = 0;
        for (String part : parts) {
            PartMemo memo = prior.part(part, subBudget).orElse(null);
            if (memo == null) {
                String card = PersonaCard.withWarnClause(
                        slot.readingCard(), slot.profile().literacy(), part);
                Memo fresh = ai.writeMemo(card, slot.infoPath().label(), part, subBudget);
                memo = new PartMemo(
                        part, subBudget, fresh.lines() == null ? List.of() : fresh.lines(), fresh.firstImpression());
            } else {
                reusedParts++;
            }
            partMemos.add(memo);
            written.addAll(PersonaReader.cutMemo(memo.lines(), subBudget));
            if (firstImpression == null) {
                firstImpression = memo.firstImpression();
            }
        }
        List<String> lines = PersonaReader.cutMemo(written, read.memoBudget());
        String memoText = lines.isEmpty()
                ? "(기억나는 내용이 없음)"
                : lines.stream().map(l -> "- " + l).collect(Collectors.joining("\n"));

        Map<Long, PersonaAnswer> answers = new HashMap<>();
        boolean reusedAnswers = !prior.parts().isEmpty()
                && memoText.equals(prior.memo())
                && views.stream().allMatch(q -> prior.answers().containsKey(q.questionId()));
        if (reusedAnswers) {
            for (QuestionWithOptions q : views) {
                PriorAnswer a = prior.answers().get(q.questionId());
                answers.put(q.questionId(), new PersonaAnswer(q.questionId(), a.option(), a.reason(), a.memoLines()));
            }
        } else {
            // 의미 있는 기억은 그대로 사용한다. 아무 보기도 구분할 수 없을 때만 제시 순서를 제비로 쓴다.
            String card = slot.card() + "\n메모의 보장 대상·조건·수치로 보기를 구분할 수 있는지 먼저 판단하세요."
                    + " 서로 다른 항목의 숫자는 근거가 아닙니다. 일부 보기를 배제할 근거가 있으면 이를 사용하세요."
                    + " 아무 단서도 없으면 이 질문에서 처음 제시된 보기를 선택하고, 이유에 추측임을 밝히고 memoLines는 비우세요.";
            for (PersonaAnswer a :
                    ai.answer(card, memoText, orderedForPersona(slot.profile().seed(), views))) {
                answers.putIfAbsent(a.questionId(), a);
            }
        }
        Set<String> unitKeys = units.stream().map(ContentUnit::key).collect(Collectors.toSet());
        List<GradedAnswer> graded = new ArrayList<>();
        for (QuestionWithOptions q : views) {
            PersonaAnswer a = answers.get(q.questionId());
            String choice = a == null ? null : a.choice();
            String reason = a == null ? "응답을 받지 못했습니다." : a.reason();
            String key = String.valueOf(q.questionId());
            // 핵심 문구가 없는 질문은 근거 문장을 정할 수 없어 null
            Boolean evidenceSeen = unitKeys.contains(key) ? read.seenUnits().contains(key) : null;
            graded.add(new GradedAnswer(
                    q.questionId(),
                    choice,
                    reason,
                    Grader.grade(options.get(q.questionId()), choice),
                    evidenceSeen,
                    a == null ? List.of() : a.memoLines()));
        }
        steps.saveResult(
                plan.experimentId(),
                attempt,
                slot.reviewPersonaId(),
                memoText,
                firstImpression,
                read,
                graded,
                partMemos);
        log.info(
                "페르소나 완료 experimentId={} reviewPersonaId={} 읽은문장={}/{} 놓친내용={} 잘린문장={} 가린용어={} 다시쓴구간={}/{} 다시쓴답={}",
                plan.experimentId(),
                slot.reviewPersonaId(),
                read.readCount(),
                read.totalSentences(),
                read.missedUnits().size(),
                read.cutSentences(),
                read.maskedTerms().size(),
                reusedParts,
                parts.size(),
                reusedAnswers);
    }
}
