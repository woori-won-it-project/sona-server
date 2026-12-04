package com.sona.api.revision.application;

import com.sona.api.global.error.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * RabbitMQ 가 없는 환경(mock·test)의 수정 제안 실행: 같은 앱의 스레드 풀 (이슈 #114, #93 ThreadExperimentLauncher 방식).
 * 앱이 꺼지면 돌던 작업은 다시 돌 수 없으므로, 켜질 때 진행 중으로 남은 작업을 FAILED(INTERRUPTED) 로 정리한다.
 * 다시 발행할 곳이 없으므로 lease 복구 스케줄러는 두지 않는다. 실행 중 DB 오류 등으로 끝나지 못한 작업은 그 자리에서 FAILED(INTERNAL_ERROR).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sona.revision.queue", havingValue = "thread", matchIfMissing = true)
class ThreadRevisionLauncher {
    static final String INTERRUPTED = "INTERRUPTED";

    @Bean
    ThreadPoolTaskExecutor revisionExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("revision-");
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        return executor;
    }

    @Bean
    Launcher threadRevisionJobLauncher(
            RevisionJobs jobs,
            RevisionJobRunner runner,
            @Qualifier("revisionExecutor") ThreadPoolTaskExecutor revisionExecutor) {
        return new Launcher(jobs, runner, revisionExecutor);
    }

    @Slf4j
    static final class Launcher {
        private final RevisionJobs jobs;
        private final RevisionJobRunner runner;
        private final ThreadPoolTaskExecutor executor;

        Launcher(RevisionJobs jobs, RevisionJobRunner runner, ThreadPoolTaskExecutor executor) {
            this.jobs = jobs;
            this.runner = runner;
            this.executor = executor;
        }

        @EventListener
        public void onRequested(RevisionJobRequested event) {
            try {
                executor.execute(() -> {
                    try {
                        runner.run(event.jobId());
                    } catch (RuntimeException | Error failure) {
                        log.error("수정 제안 작업 실행 오류 jobId={}", event.jobId(), failure);
                        failQuietly(event);
                    }
                });
            } catch (TaskRejectedException failure) {
                log.error("수정 제안 작업 실행 접수 실패 jobId={}", event.jobId(), failure);
                failQuietly(event);
            }
        }

        private void failQuietly(RevisionJobRequested event) {
            try {
                jobs.failRunning(event.jobId(), ErrorCode.INTERNAL_ERROR.name());
            } catch (RuntimeException failure) {
                log.error("수정 제안 작업 실패 기록 오류 jobId={}", event.jobId(), failure);
            }
        }

        @EventListener(ApplicationReadyEvent.class)
        public void failInterrupted() {
            int failed = jobs.failActive(INTERRUPTED);
            if (failed > 0) {
                log.warn("앱 재시작으로 끊긴 수정 제안 작업을 실패 처리 count={}", failed);
            }
        }
    }
}
