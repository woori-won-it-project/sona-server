package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class RevisionJobExecutionUnitTest {
    private final RevisionJobs jobs = mock(RevisionJobs.class);
    private final RevisionJobLease lease = mock(RevisionJobLease.class);
    private final RevisionWork<?> work = mock(RevisionWork.class);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final RevisionJobRunner runner = new RevisionJobRunner(jobs, lease, work, tx);
    private final UUID id = UUID.randomUUID();
    private final RevisionJobs.Job job = new RevisionJobs.Job(id, 12, 23, 7, null, 1);

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void savesOnlyAfterSuccessfulAttemptSettlement(boolean ownsLease) {
        claim();
        when(jobs.finish(eq(id), any(), eq(true), isNull())).thenReturn(ownsLease);

        runner.run(id);

        var attempt = ArgumentCaptor.forClass(UUID.class);
        verify(jobs).start(eq(id), attempt.capture());
        var order = inOrder(lease, jobs, work);
        order.verify(lease).track(id, attempt.getValue());
        order.verify(work).generate(job);
        order.verify(jobs).finish(id, attempt.getValue(), true, null);
        order.verify(work, times(ownsLease ? 1 : 0)).save(eq(job), isNull());
        order.verify(lease).untrack(attempt.getValue());
    }

    @Test
    void finalizesBusinessAndUnexpectedFailuresButLetsDatabaseFailureReachBroker() {
        claim();
        var dbFailure = new DataAccessResourceFailureException("connection lost");
        when(work.generate(job))
                .thenThrow(new BusinessException(ErrorCode.AI_CALL_FAILED))
                .thenThrow(new IllegalArgumentException("invalid result"))
                .thenThrow(dbFailure);

        runner.run(id);
        runner.run(id);
        assertThatThrownBy(() -> runner.run(id)).isSameAs(dbFailure);

        verify(jobs).finish(eq(id), any(), eq(false), eq("AI_CALL_FAILED"));
        verify(jobs).finish(eq(id), any(), eq(false), eq("INTERNAL_ERROR"));
        verify(jobs, times(2)).finish(eq(id), any(), anyBoolean(), any());
        verify(lease, times(3)).untrack(any());
        verify(work, never()).save(any(), any());
    }

    @Test
    void recoveryUsesRetryBudgetAndIgnoresLostCompareAndSet() {
        var exhausted = new RevisionJobs.Job(UUID.randomUUID(), 12, 23, 7, UUID.randomUUID(), 3);
        when(jobs.expired()).thenReturn(List.of(job, exhausted));
        when(jobs.recover(job, true)).thenReturn(true);

        new RevisionJobRecovery(jobs, 3).recoverExpired();

        verify(jobs).recover(job, true);
        verify(jobs).recover(exhausted, false);
        verifyNoInteractions(work, lease);
    }

    private void claim() {
        when(jobs.find(id)).thenReturn(Optional.of(job));
        when(jobs.start(eq(id), any())).thenReturn(true);
        when(tx.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
    }
}
