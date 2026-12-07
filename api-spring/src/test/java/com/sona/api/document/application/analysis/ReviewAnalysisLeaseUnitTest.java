package com.sona.api.document.application.analysis;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sona.api.review.domain.AnalysisPhase;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class ReviewAnalysisLeaseUnitTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final UUID attempt = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();
    private final OffsetDateTime deadline = OffsetDateTime.parse("2026-02-03T10:00:00Z");
    private final ReviewAnalysisLease lease = new ReviewAnalysisLease(jdbc, true);
    private final ReviewAnalysisJobs.Job job = new ReviewAnalysisJobs.Job(id, 12, 7, attempt, 2);

    @Test
    void maintainsOwnedAttemptUntilLeaseIsLostAndAlsoRecoversLegacyRows() {
        when(jdbc.queryForObject(contains("INTERVAL '13' MINUTE"), eq(OffsetDateTime.class), eq(12L), eq(attempt)))
                .thenReturn(deadline);
        when(jdbc.update(contains("LEAST("), eq(deadline), eq(12L), eq(attempt), eq(deadline)))
                .thenReturn(1, 0);
        when(jdbc.update(contains("NOT EXISTS"))).thenReturn(1);

        assertThat(lease.renew(12, attempt)).isFalse();
        lease.track(12, attempt);
        assertThat(lease.renew(13, attempt)).isFalse();
        lease.maintain();
        lease.maintain();
        lease.maintain();

        verify(jdbc, times(2)).update(contains("LEAST("), eq(deadline), eq(12L), eq(attempt), eq(deadline));
        verify(jdbc, times(3)).update(contains("NOT EXISTS"));
        verify(jdbc, times(3)).update(contains("analysis_attempt_id IS NULL"));
        assertThat(lease.renew(12, attempt)).isFalse();
    }

    @Test
    void claimsQueuedWorkAndSettlesOnlyRowsStillOwnedByTheAttempt() {
        when(jdbc.update(contains("analysis_lease_expires_at IS NULL"), eq(attempt), eq(12L), eq(id)))
                .thenReturn(1, 0);
        when(jdbc.update(
                        contains("analysis_lease_expires_at > CURRENT_TIMESTAMP"),
                        eq("QUESTION_SELECT"),
                        eq(12L),
                        eq(attempt)))
                .thenReturn(1);

        lease.start(12, attempt);
        lease.enqueue(12, id);
        assertThat(lease.claimQueued(12, id, attempt)).isTrue();
        assertThat(lease.claimQueued(12, id, attempt)).isFalse();
        assertThat(lease.finish(12, attempt, true)).isTrue();
        assertThat(lease.finish(12, attempt, false)).isFalse();

        verify(jdbc).update(contains("INTERVAL '2' MINUTE"), eq(attempt), eq(12L));
        verify(jdbc).update(contains("analysis_lease_expires_at = NULL"), eq(id), eq(12L));
        verify(jdbc)
                .update(
                        contains("analysis_lease_expires_at > CURRENT_TIMESTAMP"),
                        eq("DOC_UPLOAD"),
                        eq(12L),
                        eq(attempt));
    }

    @Test
    void choosesReviewStateAndOwnershipFromRecoveryBudget() {
        when(jdbc.update(
                        contains("analysis_lease_expires_at <= CURRENT_TIMESTAMP"),
                        eq("ANALYZING"),
                        eq(id),
                        eq(12L),
                        eq(attempt)))
                .thenReturn(1);

        assertThat(lease.recoverQueued(job, true)).isTrue();
        assertThat(lease.recoverQueued(job, false)).isFalse();
        verify(jdbc)
                .update(
                        contains("analysis_lease_expires_at <= CURRENT_TIMESTAMP"),
                        eq("DOC_UPLOAD"),
                        isNull(),
                        eq(12L),
                        eq(attempt));
    }

    @Test
    void toleratesProgressWriteFailureAndUntracksCompletedWork() {
        doThrow(new DataAccessResourceFailureException("offline"))
                .when(jdbc)
                .update(contains("SET analysis_phase"), eq("READING_DOCUMENTS"), eq(12L), eq(attempt));
        lease.track(12, attempt, deadline);
        assertThatCode(() -> lease.recordPhase(12, attempt, AnalysisPhase.READING_DOCUMENTS))
                .doesNotThrowAnyException();
        lease.untrack(attempt);
        assertThat(lease.renew(12, attempt)).isFalse();
    }

    @Test
    void recoveryRollsBackWhenJobChangesAfterReviewWasReclaimed() {
        var jobs = mock(ReviewAnalysisJobs.class);
        var reviewLease = mock(ReviewAnalysisLease.class);
        var tx = mock(PlatformTransactionManager.class);
        var status = new SimpleTransactionStatus();
        var exhausted = new ReviewAnalysisJobs.Job(UUID.randomUUID(), 13, 7, UUID.randomUUID(), 3);
        when(tx.getTransaction(any())).thenReturn(status);
        when(jobs.expired()).thenReturn(List.of(exhausted, job));
        when(reviewLease.recoverQueued(job, true)).thenReturn(true);

        assertThatThrownBy(() -> new ReviewAnalysisRecovery(jobs, reviewLease, tx).recoverExpired())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("changed during recovery");

        verify(reviewLease).recoverQueued(exhausted, false);
        verify(jobs, never()).recover(exhausted, false);
        verify(jobs).recover(job, true);
        verify(tx).commit(status);
        verify(tx).rollback(status);
    }
}
