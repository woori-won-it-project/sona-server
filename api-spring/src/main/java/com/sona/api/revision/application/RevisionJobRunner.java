package com.sona.api.revision.application;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 수정 제안 작업 하나를 실행한다 (이슈 #114, #108 ReviewQuestionAnalysisService.runQueued 와 같은 규칙).
 *
 * <ul>
 *   <li>PENDING/QUEUED 일 때만 맡는다. 이미 RUNNING·끝난 작업이 다시 오면(재배달) 아무것도 하지 않는다
 *   <li>업무 실패(근거 문장 없음, 검사 3번 실패, AI 오류)는 FAILED + failure_code. 다시 돌려도 같으므로 재시도하지 않는다
 *   <li>DB 오류·인터럽트·Error 는 예외를 던진다. 작업은 RUNNING 으로 남고, lease 가 끝나면 복구가 다시 발행한다
 *   <li>저장은 이번 실행의 lease 가 살아 있을 때만. 늦게 끝난 옛 실행은 새 결과를 덮지 못한다
 *   <li>실패해도 이전에 저장된 제안은 그대로 둔다
 * </ul>
 */
@Slf4j
final class RevisionJobRunner {
    private final RevisionJobs jobs;
    private final RevisionJobLease lease;
    private final RevisionWork<Object> work;
    private final TransactionTemplate transaction;

    @SuppressWarnings("unchecked")
    RevisionJobRunner(
            RevisionJobs jobs, RevisionJobLease lease, RevisionWork<?> work, PlatformTransactionManager transactions) {
        this.jobs = jobs;
        this.lease = lease;
        this.work = (RevisionWork<Object>) work;
        this.transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    void run(UUID jobId) {
        var job = jobs.find(jobId).orElse(null);
        if (job == null) {
            return;
        }
        UUID attempt = UUID.randomUUID();
        if (!Boolean.TRUE.equals(transaction.execute(status -> jobs.start(jobId, attempt)))) {
            return;
        }
        lease.track(jobId, attempt);
        try {
            Object generated;
            try {
                generated = work.generate(job);
            } catch (BusinessException failure) {
                fail(job, attempt, failure.getErrorCode().name());
                log.warn("수정 제안 작업 실패 jobId={} code={}", jobId, failure.getErrorCode());
                return;
            }
            boolean saved = Boolean.TRUE.equals(transaction.execute(status -> {
                if (!jobs.finish(jobId, attempt, true, null)) {
                    return false;
                }
                work.save(job, generated);
                return true;
            }));
            if (!saved) {
                log.warn("수정 제안 작업 lease 만료로 결과를 버림 jobId={}", jobId);
            }
        } catch (RuntimeException | Error failure) {
            if (retryAfterLeaseExpiry(failure)) {
                throw failure;
            }
            log.error("수정 제안 작업 오류 jobId={}", jobId, failure);
            fail(job, attempt, ErrorCode.INTERNAL_ERROR.name());
        } finally {
            lease.untrack(attempt);
        }
    }

    private void fail(RevisionJobs.Job job, UUID attempt, String code) {
        transaction.executeWithoutResult(status -> jobs.finish(job.id(), attempt, false, code));
    }

    private static boolean retryAfterLeaseExpiry(Throwable failure) {
        return Thread.currentThread().isInterrupted()
                || failure instanceof Error
                || failure instanceof DataAccessException
                || failure instanceof TransactionException;
    }
}
