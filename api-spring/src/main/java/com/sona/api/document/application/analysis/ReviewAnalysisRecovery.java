package com.sona.api.document.application.analysis;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class ReviewAnalysisRecovery {
    private static final int MAX_RUNS = 3;

    private final ReviewAnalysisJobs jobs;
    private final ReviewAnalysisLease lease;
    private final TransactionTemplate transaction;

    ReviewAnalysisRecovery(
            ReviewAnalysisJobs jobs, ReviewAnalysisLease lease, PlatformTransactionManager transactions) {
        this.jobs = jobs;
        this.lease = lease;
        this.transaction = new TransactionTemplate(transactions);
    }

    @Scheduled(fixedDelay = 5_000)
    void recoverExpired() {
        for (var job : jobs.expired()) {
            boolean retry = job.runs() < MAX_RUNS;
            transaction.executeWithoutResult(status -> {
                if (lease.recoverQueued(job, retry) && !jobs.recover(job, retry)) {
                    throw new IllegalStateException("Review analysis job changed during recovery");
                }
            });
        }
    }
}
