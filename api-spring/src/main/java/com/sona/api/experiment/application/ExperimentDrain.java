package com.sona.api.experiment.application;

import com.sona.api.experiment.infrastructure.RabbitExperimentQueue;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.listener.MessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * 앱 종료(SIGTERM) 때 돌던 실험이 끝날 때까지 기다린다 (이슈 #188).
 *
 * <p>순서:
 *
 * <ol>
 *   <li>가장 먼저 멈추는 단계(phase {@code Integer.MAX_VALUE}, RabbitMQ listener 와 같은 단계)에서 실험 큐 listener 를 멈춰 새 실험을 받지
 *       않는다
 *   <li>이 서버가 lease 를 잡고 있는 실험이 모두 끝날 때까지 최대 {@code sona.experiment.drain-timeout}(기본 10분) 기다린다. 이 동안
 *       웹서버는 그대로 요청을 받는다 (웹서버 graceful 종료는 더 늦은 단계). 페르소나 스레드({@link FairPersonaExecutor})와 DB 연결은 모든
 *       단계가 끝난 뒤 bean 을 없앨 때 닫히므로 기다리는 동안 살아 있다. lease 는 전용 스레드({@link ExperimentLease})가 계속 늘린다
 *   <li>상한을 넘기면 lease 를 놓고 끝낸다. 복구(5초마다)가 다시 발행해 다른 서버나 다시 뜬 이 서버가 처음부터 돌린다
 * </ol>
 *
 * 단계마다 기다리는 상한 {@code spring.lifecycle.timeout-per-shutdown-phase} 는 이 값보다 길어야 하고(10분 30초), 컨테이너
 * {@code stop_grace_period} 는 그보다 길어야 한다(11분).
 */
@Slf4j
@Component
public class ExperimentDrain implements SmartLifecycle {

    private final ExperimentLease lease;
    private final ObjectProvider<RabbitListenerEndpointRegistry> listeners;
    private final Duration timeout;
    private volatile boolean running;

    public ExperimentDrain(
            ExperimentLease lease,
            ObjectProvider<RabbitListenerEndpointRegistry> listeners,
            @Value("${sona.experiment.drain-timeout:10m}") Duration timeout) {
        this.lease = lease;
        this.listeners = listeners;
        this.timeout = timeout;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        drain();
        running = false;
    }

    @Override
    public void stop(Runnable callback) {
        // 같은 단계의 다른 bean(listener)이 함께 멈출 수 있게 따로 기다린다
        Thread waiter = new Thread(
                () -> {
                    try {
                        drain();
                    } finally {
                        running = false;
                        callback.run();
                    }
                },
                "experiment-drain");
        waiter.start();
    }

    void drain() {
        stopExperimentListener();
        long deadline = System.nanoTime() + timeout.toNanos();
        int active = lease.activeCount();
        if (active == 0) {
            log.info("종료: 돌던 실험 없음");
            return;
        }
        log.info("종료: 돌던 실험 {}개가 끝날 때까지 최대 {} 기다림", active, timeout);
        long nextLog = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while ((active = lease.activeCount()) > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
            if (System.nanoTime() > nextLog) {
                log.info("종료: 실험 {}개 끝나길 기다리는 중", active);
                nextLog = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            }
        }
        if (lease.activeCount() == 0) {
            log.info("종료: 돌던 실험이 모두 끝남");
            return;
        }
        int released = lease.releaseAll();
        log.warn("종료: {} 안에 끝나지 않은 실험 {}개의 lease 를 놓음 (복구가 다시 실행)", timeout, released);
    }

    private void stopExperimentListener() {
        RabbitListenerEndpointRegistry registry = listeners.getIfAvailable();
        if (registry == null) {
            return;
        }
        MessageListenerContainer container = registry.getListenerContainer(RabbitExperimentQueue.RUN_LISTENER);
        if (container != null && container.isRunning()) {
            container.stop();
            log.info("종료: 실험 큐 listener 멈춤 (새 실험을 받지 않음)");
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }
}
