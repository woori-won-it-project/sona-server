package com.sona.api.revision.application;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * lease 가 끝난 RUNNING 작업을 되돌린다 (#108 ReviewAnalysisRecovery 복사). 실행 횟수가 maxRuns 보다 적으면 PENDING 으로 돌려
 * 다시 발행하고, 다 썼으면 FAILED(RECOVERY_EXHAUSTED). 이미 저장된 이전 제안은 건드리지 않는다.
 *
 * <p>RabbitMQ 실행에서만 쓴다 (maxRuns 3). 스레드 실행(mock·test)은 {@link ThreadRevisionLauncher} 가 따로 정리한다.
 */
@Slf4j
final class RevisionJobRecovery {
    private final RevisionJobs jobs;
    private final int maxRuns;

    RevisionJobRecovery(RevisionJobs jobs, int maxRuns) {
        this.jobs = jobs;
        this.maxRuns = maxRuns;
    }

    @Scheduled(fixedDelay = 5_000)
    void recoverExpired() {
        for (var job : jobs.expired()) {
            boolean retry = job.runs() < maxRuns;
            if (jobs.recover(job, retry)) {
                log.warn("수정 제안 작업 lease 만료 jobId={} runs={} retry={}", job.id(), job.runs(), retry);
            }
        }
    }
}
