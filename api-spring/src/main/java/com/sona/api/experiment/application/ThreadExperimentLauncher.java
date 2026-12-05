package com.sona.api.experiment.application;

import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * RabbitMQ 가 없는 환경(mock·test)의 실험 실행: 같은 앱의 스레드 풀 (이슈 #93 전 방식).
 * 앱이 꺼지면 실행 중이던 실험은 다시 돌 수 없으므로, 켜질 때 실행 중으로 남은 실험을 실패로 정리한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sona.experiment.queue", havingValue = "thread", matchIfMissing = true)
public class ThreadExperimentLauncher {

    private final ExperimentRunner runner;
    private final ExperimentSteps steps;

    @Async("experimentExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStarted(ExperimentStartedEvent event) {
        runner.runQueued(event.experimentId());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void failInterrupted() {
        List<Long> running = steps.runningExperimentIds();
        for (Long id : running) {
            if (steps.failIfRunning(id)) {
                log.warn("앱 재시작으로 끊긴 실험을 실패 처리 experimentId={}", id);
            }
        }
    }
}
