package com.sona.api.global.config;

import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * 종료(SIGTERM) 때 readiness 가 DOWN 이 된 뒤 웹서버를 닫기 전에 잠시 기다린다 (이슈 #245).
 *
 * <p>스프링은 종료 첫 순간 readiness 를 REFUSING_TRAFFIC 으로 바꾸지만, ALB 는 헬스체크를 몇 번 실패해야(간격 × 실패 횟수) 이 대상에
 * 보내기를 멈춘다. 돌던 실험이 없으면 {@code ExperimentDrain} 이 바로 끝나 웹서버가 곧 닫히므로, 그 사이 들어온 요청이 끊긴다. 그래서
 * Drain 과 같은 단계(phase {@code Integer.MAX_VALUE})에서 {@code sona.shutdown.readiness-delay} 만큼 함께 기다린다. 같은 단계의 bean
 * 들은 동시에 멈추므로 실제 대기는 Drain 과 이 값 중 긴 쪽이다. 웹서버 graceful 종료는 더 늦은 단계라 그동안 요청을 그대로 받는다.
 *
 * <p>local·mock·test 프로필은 0 (기다리지 않음).
 */
@Slf4j
@Component
public class ReadinessDelay implements SmartLifecycle {

    private final Duration delay;
    private volatile boolean running;

    public ReadinessDelay(@Value("${sona.shutdown.readiness-delay:30s}") Duration delay) {
        this.delay = delay.isNegative() ? Duration.ZERO : delay;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        waitDelay();
        running = false;
    }

    @Override
    public void stop(Runnable callback) {
        if (delay.isZero()) {
            running = false;
            callback.run();
            return;
        }
        // 같은 단계의 다른 bean(Drain·RabbitMQ listener)이 함께 멈출 수 있게 따로 기다린다
        Thread waiter = new Thread(
                () -> {
                    try {
                        waitDelay();
                    } finally {
                        running = false;
                        callback.run();
                    }
                },
                "readiness-delay");
        waiter.start();
    }

    private void waitDelay() {
        if (delay.isZero()) {
            return;
        }
        log.info("종료: readiness DOWN 뒤 {} 동안 요청을 계속 받음 (ALB 가 이 대상을 빼는 시간)", delay);
        try {
            Thread.sleep(delay);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    Duration delay() {
        return delay;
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
