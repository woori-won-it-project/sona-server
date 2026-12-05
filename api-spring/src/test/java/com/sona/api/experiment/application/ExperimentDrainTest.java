package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** 이슈 #188: 종료 때 돌던 실험이 끝날 때까지 기다리고, 상한을 넘기면 lease 를 놓는다 */
class ExperimentDrainTest {

    final FakeRuns runs = new FakeRuns();
    final ExperimentLease lease = new ExperimentLease(runs, Duration.ofMinutes(60));

    @AfterEach
    void tearDown() {
        lease.destroy();
    }

    @Test
    void 돌던_실험이_없으면_바로_끝난다() throws Exception {
        long took = drainMillis(Duration.ofSeconds(10));
        assertThat(took).isLessThan(1_000);
    }

    @Test
    void 돌던_실험이_끝나면_기다림을_멈추고_lease_를_놓지_않는다() throws Exception {
        UUID attempt = UUID.randomUUID();
        lease.track(1, attempt);
        Thread finisher = new Thread(() -> {
            sleep(700);
            lease.untrack(attempt);
        });
        finisher.start();

        long took = drainMillis(Duration.ofSeconds(10));

        assertThat(took).isBetween(500L, 3_000L);
        assertThat(runs.released).isEmpty();
    }

    @Test
    void 상한을_넘기면_lease_를_놓고_남은_페르소나를_멈춘다() throws Exception {
        UUID attempt = UUID.randomUUID();
        lease.track(2, attempt);

        long took = drainMillis(Duration.ofMillis(800));

        assertThat(took).isBetween(700L, 3_000L);
        assertThat(runs.released).containsExactly(2L);
        assertThat(lease.lost(attempt)).isTrue();
        assertThat(lease.activeCount()).isZero();
    }

    private long drainMillis(Duration timeout) throws InterruptedException {
        var drain = new ExperimentDrain(
                lease,
                new DefaultListableBeanFactory()
                        .getBeanProvider(org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry.class),
                timeout);
        drain.start();
        var done = new CountDownLatch(1);
        long started = System.nanoTime();
        drain.stop(done::countDown);
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(drain.isRunning()).isFalse();
        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** DB 없이 lease 칸만 흉내 낸다 */
    static final class FakeRuns extends ExperimentRuns {
        final List<Long> released = new ArrayList<>();

        FakeRuns() {
            super(null);
        }

        @Override
        public OffsetDateTime deadline(long experimentId, UUID attempt, Duration maxRun) {
            return OffsetDateTime.now().plus(maxRun);
        }

        @Override
        public boolean renew(long experimentId, UUID attempt, OffsetDateTime deadline) {
            return true;
        }

        @Override
        public boolean release(long experimentId, UUID attempt) {
            released.add(experimentId);
            return true;
        }
    }
}
