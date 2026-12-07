package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class ThreadRevisionLauncherUnitTest {
    @Test
    void submitsAndSettlesOnlyWhenAsynchronousExecutionFails() {
        var jobs = mock(RevisionJobs.class);
        var runner = mock(RevisionJobRunner.class);
        var executor = mock(ThreadPoolTaskExecutor.class);
        var config = new ThreadRevisionLauncher();
        var launcher = config.threadRevisionJobLauncher(jobs, runner, executor);
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        doAnswer(call -> {
                    call.<Runnable>getArgument(0).run();
                    return null;
                })
                .when(executor)
                .execute(any(Runnable.class));
        doThrow(new IllegalStateException("database unavailable")).when(runner).run(second);

        launcher.onRequested(new RevisionJobRequested(first));
        launcher.onRequested(new RevisionJobRequested(second));

        verify(runner).run(first);
        verify(runner).run(second);
        verify(jobs).failRunning(second, "INTERNAL_ERROR");
        verifyNoMoreInteractions(jobs);
        assertThat(config.revisionExecutor().getCorePoolSize()).isEqualTo(2);
    }

    @Test
    void settlesRejectedWorkAndMarksInterruptedJobsAtStartup() {
        var jobs = mock(RevisionJobs.class);
        var runner = mock(RevisionJobRunner.class);
        var executor = mock(ThreadPoolTaskExecutor.class);
        var id = UUID.randomUUID();
        doThrow(new TaskRejectedException("executor closed")).when(executor).execute(any(Runnable.class));
        when(jobs.failRunning(id, "INTERNAL_ERROR")).thenThrow(new IllegalStateException("database unavailable"));
        when(jobs.failActive("INTERRUPTED")).thenReturn(2);
        var launcher = new ThreadRevisionLauncher.Launcher(jobs, runner, executor);

        launcher.onRequested(new RevisionJobRequested(id));
        launcher.failInterrupted();

        verify(jobs).failRunning(id, "INTERNAL_ERROR");
        verify(jobs).failActive("INTERRUPTED");
        verifyNoInteractions(runner);
    }

    @Test
    void leaseMaintenanceStopsRenewingWhenOwnershipHasChanged() {
        var jobs = mock(RevisionJobs.class);
        var id = UUID.randomUUID();
        var attempt = UUID.randomUUID();
        var deadline = OffsetDateTime.parse("2026-02-03T10:00:00Z");
        when(jobs.deadline(id, attempt)).thenReturn(deadline);
        when(jobs.renew(id, attempt, deadline)).thenReturn(true, false);
        var lease = new RevisionJobLease(jobs);

        lease.track(id, attempt);
        lease.maintain();
        lease.maintain();
        lease.maintain();
        lease.track(id, attempt);
        lease.untrack(attempt);
        lease.maintain();

        verify(jobs, times(2)).deadline(id, attempt);
        verify(jobs, times(2)).renew(id, attempt, deadline);
    }
}
