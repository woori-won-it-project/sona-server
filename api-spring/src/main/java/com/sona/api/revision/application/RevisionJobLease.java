package com.sona.api.revision.application;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 실행 중인 수정 제안 작업의 lease 를 30초마다 2분씩 늘린다 (최대 15분). #108 ReviewAnalysisLease 의 연장 부분을 복사했다.
 * 앱이 죽어 연장이 멈추면 {@link RevisionJobRecovery} 가 만료된 작업을 되돌린다.
 */
final class RevisionJobLease {
    private final RevisionJobs jobs;
    private final Map<UUID, Active> active = new ConcurrentHashMap<>();

    RevisionJobLease(RevisionJobs jobs) {
        this.jobs = jobs;
    }

    void track(UUID jobId, UUID attempt) {
        active.put(attempt, new Active(jobId, jobs.deadline(jobId, attempt)));
    }

    void untrack(UUID attempt) {
        active.remove(attempt);
    }

    @Scheduled(fixedDelay = 30_000)
    void maintain() {
        active.forEach((attempt, job) -> {
            if (!jobs.renew(job.jobId(), attempt, job.deadline())) {
                active.remove(attempt, job);
            }
        });
    }

    private record Active(UUID jobId, OffsetDateTime deadline) {}
}
