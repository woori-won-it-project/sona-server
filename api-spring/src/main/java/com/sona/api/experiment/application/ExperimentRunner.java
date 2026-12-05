package com.sona.api.experiment.application;

import com.sona.api.experiment.application.RunPlan.QuestionSnapshot;
import com.sona.api.persona.ai.PersonaAi;
import com.sona.api.persona.ai.PersonaAi.GeneratedOptions;
import com.sona.api.persona.ai.PersonaAi.QuestionBrief;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * 2) 페르소나마다: 금융지식별 근거 회상 → 회상한 근거 기록 또는 균등 선택 → 코드 채점 → 저장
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

            var panel = PersonaRecallPanel.simulate(plan, options, keyPhrases);
            List<CompletableFuture<Void>> jobs = panel.entrySet().stream()
                    .map(entry -> personaExecutor.submit(experimentId, () -> {
                        if (lease.lost(attempt)) throw new ExperimentLeaseLostException(experimentId);
                        var result = entry.getValue();
                        steps.saveResult(
                                experimentId,
                                attempt,
                                entry.getKey(),
                                result.memo(),
                                PersonaRecallPanel.LABEL,
                                result.reading(plan.questions().size()),
                                result.answers);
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
}
