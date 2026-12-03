package com.sona.api.experiment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 이슈 #136: 페르소나 동시 수 설정과 실험별 공평 실행 (AI 호출 없음, 페르소나 작업은 잠깐 자는 가짜 작업) */
class FairPersonaExecutorTest {

    private FairPersonaExecutor executor;

    @AfterEach
    void close() {
        if (executor != null) {
            executor.destroy();
        }
    }

    @Test
    void 설정한_동시_수만큼만_동시에_돈다() {
        new ApplicationContextRunner()
                .withPropertyValues("sona.experiment.persona-concurrency=3")
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(FairPersonaExecutor.class)
                .run(context -> {
                    var bean = context.getBean(FairPersonaExecutor.class);
                    assertThat(bean.concurrency()).isEqualTo(3);
                    assertThat(context.getBean(MeterRegistry.class)
                                    .get("sona.experiment.persona.threads")
                                    .gauge()
                                    .value())
                            .isEqualTo(3);
                });
        new ApplicationContextRunner()
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(FairPersonaExecutor.class)
                .run(context -> assertThat(
                                context.getBean(FairPersonaExecutor.class).concurrency())
                        .isEqualTo(4));

        executor = new FairPersonaExecutor(2, new SimpleMeterRegistry());
        var running = new AtomicInteger();
        var peak = new AtomicInteger();
        var jobs = new ArrayList<CompletableFuture<Void>>();
        for (int i = 0; i < 10; i++) {
            jobs.add(executor.submit(1, () -> {
                peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                sleep(20);
                running.decrementAndGet();
            }));
        }
        CompletableFuture.allOf(jobs.toArray(new CompletableFuture[0])).join();
        assertThat(peak.get()).isEqualTo(2);
    }

    @Test
    void 큰_실험이_먼저_들어와도_작은_실험이_먼저_끝난다() throws Exception {
        executor = new FairPersonaExecutor(4, new SimpleMeterRegistry());
        // 81명 실험이 먼저 줄을 서고, 3명 실험이 뒤에 들어온다
        List<CompletableFuture<Void>> big = submit(25, 81);
        List<CompletableFuture<Void>> small = submit(26, 3);

        CompletableFuture.allOf(small.toArray(new CompletableFuture[0])).get(5, TimeUnit.SECONDS);
        long bigDone = big.stream().filter(CompletableFuture::isDone).count();
        // 예전 한 줄 대기열이면 81명이 모두 끝난 뒤에야 3명이 돌았다
        assertThat(bigDone).isLessThan(20);

        CompletableFuture.allOf(big.toArray(new CompletableFuture[0])).get(30, TimeUnit.SECONDS);
    }

    @Test
    void 작업_실패는_그_작업의_future_에만_전해진다() {
        executor = new FairPersonaExecutor(1, new SimpleMeterRegistry());
        var failed = executor.submit(1, () -> {
            throw new IllegalStateException("GPT 실패");
        });
        var next = executor.submit(1, () -> {});

        assertThatThrownBy(failed::join).hasCauseInstanceOf(IllegalStateException.class);
        next.join();
        assertThatThrownBy(() -> new FairPersonaExecutor(0, new SimpleMeterRegistry()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private List<CompletableFuture<Void>> submit(long experimentId, int personas) {
        var jobs = new ArrayList<CompletableFuture<Void>>();
        for (int i = 0; i < personas; i++) {
            jobs.add(executor.submit(experimentId, () -> sleep(30)));
        }
        return jobs;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
