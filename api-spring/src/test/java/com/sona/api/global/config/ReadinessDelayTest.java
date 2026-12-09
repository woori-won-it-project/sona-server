package com.sona.api.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ReadinessDelayTest {

    /** Drain(ExperimentDrain)과 같은 단계에서 함께 멈춘다 */
    @Test
    void runsInSamePhaseAsDrain() {
        assertThat(new ReadinessDelay(Duration.ofSeconds(30)).getPhase()).isEqualTo(Integer.MAX_VALUE);
    }

    /** 기다리는 동안 호출한 스레드를 붙잡지 않고, 지정한 시간이 지난 뒤에 callback 을 부른다 */
    @Test
    void callsBackAfterDelayWithoutBlockingCaller() throws Exception {
        var delay = new ReadinessDelay(Duration.ofMillis(300));
        delay.start();
        var done = new CountDownLatch(1);

        long started = System.nanoTime();
        delay.stop(done::countDown);
        long returnedAfter = System.nanoTime() - started;

        assertThat(Duration.ofNanos(returnedAfter)).isLessThan(Duration.ofMillis(200));
        assertThat(delay.isRunning()).isTrue();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        assertThat(delay.isRunning()).isFalse();
    }

    /** 0 이면(local·mock·test) 바로 callback */
    @Test
    void zeroDelayCallsBackImmediately() {
        var delay = new ReadinessDelay(Duration.ZERO);
        delay.start();
        var called = new boolean[1];

        delay.stop(() -> called[0] = true);

        assertThat(called[0]).isTrue();
        assertThat(delay.isRunning()).isFalse();
    }

    /** 동기 stop() 도 지정한 시간만큼 기다린다 */
    @Test
    void synchronousStopWaits() {
        var delay = new ReadinessDelay(Duration.ofMillis(200));
        delay.start();

        long started = System.nanoTime();
        delay.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(200));
        assertThat(delay.isRunning()).isFalse();
    }

    @Test
    void negativeDelayIsTreatedAsZero() {
        assertThat(new ReadinessDelay(Duration.ofSeconds(-1)).delay()).isZero();
    }
}
