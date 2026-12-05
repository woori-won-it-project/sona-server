package com.sona.api.experiment.application;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 실행 중인 실험의 lease 를 30초마다 2분씩 늘린다 (이슈 #187). 실행 상한은 {@code sona.experiment.max-run} (기본 60분).
 *
 * <p>공용 {@code @Scheduled} 스케줄러를 쓰지 않고 전용 스레드를 둔다: 앱이 끝날 때 공용 스케줄러가 먼저 멈춰도, 끝까지 기다리는 실험의
 * lease 가 끊기지 않게 (끊기면 다른 서버가 같은 실험을 다시 돌린다).
 *
 * <p>늘리지 못하면(다른 실행이 맡았거나 lease 가 지났거나 상한을 넘김) 그 실행을 잃은 것으로 표시한다. 실행기는 남은 페르소나를 돌리지 않고, 저장도
 * {@link ExperimentRuns#holds} 에서 막힌다.
 */
@Slf4j
@Component
public class ExperimentLease implements DisposableBean {

    private final ExperimentRuns runs;
    private final Duration maxRun;
    private final Map<UUID, Active> active = new ConcurrentHashMap<>();
    private final ScheduledExecutorService renewer;

    public ExperimentLease(ExperimentRuns runs, @Value("${sona.experiment.max-run:60m}") Duration maxRun) {
        this.runs = runs;
        this.maxRun = maxRun;
        this.renewer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "experiment-lease");
            thread.setDaemon(true);
            return thread;
        });
        renewer.scheduleWithFixedDelay(this::renewAll, 30, 30, TimeUnit.SECONDS);
    }

    public void track(long experimentId, UUID attempt) {
        active.put(attempt, new Active(experimentId, runs.deadline(experimentId, attempt, maxRun)));
    }

    public void untrack(UUID attempt) {
        active.remove(attempt);
    }

    /** 이 실행이 lease 를 잃었나 (추적 중이 아니면 잃은 것으로 본다) */
    public boolean lost(UUID attempt) {
        Active run = active.get(attempt);
        return run == null || run.lost;
    }

    /** 지금 lease 를 잡고 있는 실행 수 (종료 대기용) */
    public int activeCount() {
        return (int) active.values().stream().filter(a -> !a.lost).count();
    }

    /**
     * 종료 대기 상한을 넘겼을 때: 잡고 있는 lease 를 모두 놓는다 (이슈 #188). 다른 서버(또는 다시 뜬 이 서버)의 복구가 바로 다시 발행하고, 이 서버의
     * 남은 페르소나는 AI 를 부르지 않는다. 놓은 실행 수를 돌려준다
     */
    public int releaseAll() {
        int released = 0;
        for (var entry : active.entrySet()) {
            Active run = entry.getValue();
            if (run.lost) {
                continue;
            }
            run.lost = true;
            try {
                if (runs.release(run.experimentId, entry.getKey())) {
                    released++;
                    log.warn("종료 대기 상한을 넘겨 실험 lease 를 놓음 experimentId={}", run.experimentId);
                }
            } catch (RuntimeException e) {
                // 못 놓아도 lease 는 2분 안에 지나 복구된다
                log.warn("실험 lease 를 놓지 못함 experimentId={}", run.experimentId, e);
            }
        }
        return released;
    }

    void renewAll() {
        active.forEach((attempt, run) -> {
            if (run.lost) {
                return;
            }
            try {
                if (!runs.renew(run.experimentId, attempt, run.deadline)) {
                    run.lost = true;
                    log.warn("실험 lease 를 늘리지 못해 이 실행을 멈춤 experimentId={} attempt={}", run.experimentId, attempt);
                }
            } catch (RuntimeException e) {
                // DB 가 잠깐 안 되면 다음 주기에 다시. 2분 안에 못 늘리면 다른 서버가 이어받는다
                log.warn("실험 lease 연장 오류 experimentId={}", run.experimentId, e);
            }
        });
    }

    @Override
    public void destroy() {
        renewer.shutdownNow();
    }

    private static final class Active {
        final long experimentId;
        final OffsetDateTime deadline;
        volatile boolean lost;

        Active(long experimentId, OffsetDateTime deadline) {
            this.experimentId = experimentId;
            this.deadline = deadline;
        }
    }
}
