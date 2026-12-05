package com.sona.api.experiment.application;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 페르소나 실행 스레드 (이슈 #136). 스레드 수는 {@code sona.experiment.persona-concurrency} (기본 4, 운영은 Parameter Store).
 *
 * <p>예전에는 한 줄 대기열이라 81명 실험이 먼저 들어오면 3명 실험이 81명이 거의 다 끝날 때까지 기다렸다 (운영: 3명 실험이 3분 대기, 스레드 4 /
 * 대기 14). 이제 실험마다 대기열을 따로 두고, 빈 스레드가 생기면 실험을 돌아가며 하나씩 꺼낸다. 실험 2개가 돌면 스레드를 반씩 쓰는 것과 같아 작은
 * 실험이 먼저 끝난다.
 */
@Slf4j
@Component
public class FairPersonaExecutor implements DisposableBean {

    private final Object lock = new Object();
    /** 실험 ID → 그 실험의 기다리는 작업 */
    private final Map<Long, Deque<Job>> waiting = new HashMap<>();
    /** 기다리는 작업이 있는 실험 차례 (실험마다 한 번만 들어 있다) */
    private final Deque<Long> turns = new ArrayDeque<>();

    private final List<Thread> workers = new ArrayList<>();
    private int queued;
    private boolean closed;

    public FairPersonaExecutor(
            @Value("${sona.experiment.persona-concurrency:4}") int concurrency, MeterRegistry registry) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("sona.experiment.persona-concurrency 는 1 이상이어야 합니다.");
        }
        for (int i = 1; i <= concurrency; i++) {
            Thread worker = new Thread(this::work, "persona-" + i);
            worker.setDaemon(true);
            workers.add(worker);
            worker.start();
        }
        Gauge.builder("sona.experiment.persona.waiting", this, FairPersonaExecutor::waitingCount)
                .description("실행을 기다리는 페르소나 작업 수 (모든 실험 합)")
                .register(registry);
        Gauge.builder("sona.experiment.persona.threads", workers, List::size)
                .description("페르소나 실행 스레드 수 (sona.experiment.persona-concurrency)")
                .register(registry);
        log.info("페르소나 실행 스레드 {}개", concurrency);
    }

    public int concurrency() {
        return workers.size();
    }

    /** 실험의 페르소나 작업 하나를 넣는다. 작업이 끝나면(실패 포함) 돌려준 future 가 끝난다 */
    public CompletableFuture<Void> submit(long experimentId, Runnable task) {
        var job = new Job(task, new CompletableFuture<>());
        synchronized (lock) {
            if (closed) {
                job.done().completeExceptionally(closedFailure());
                return job.done();
            }
            Deque<Job> queue = waiting.computeIfAbsent(experimentId, id -> new ArrayDeque<>());
            if (queue.isEmpty()) {
                turns.addLast(experimentId);
            }
            queue.addLast(job);
            queued++;
            lock.notify();
        }
        return job.done();
    }

    int waitingCount() {
        synchronized (lock) {
            return queued;
        }
    }

    private void work() {
        while (true) {
            Job job;
            synchronized (lock) {
                while (turns.isEmpty() && !closed) {
                    try {
                        lock.wait();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (closed) {
                    return;
                }
                job = next();
            }
            job.run();
        }
    }

    /** 맨 앞 실험의 작업 하나를 꺼내고, 남은 작업이 있으면 그 실험을 맨 뒤로 보낸다 (돌아가며 하나씩) */
    private Job next() {
        long experimentId = turns.pollFirst();
        Deque<Job> queue = waiting.get(experimentId);
        Job task = queue.pollFirst();
        queued--;
        if (queue.isEmpty()) {
            waiting.remove(experimentId);
        } else {
            turns.addLast(experimentId);
        }
        return task;
    }

    @Override
    public void destroy() {
        List<Job> dropped = new ArrayList<>();
        synchronized (lock) {
            closed = true;
            waiting.values().forEach(dropped::addAll);
            waiting.clear();
            turns.clear();
            queued = 0;
            lock.notifyAll();
        }
        // 기다리던 작업은 실행하지 않고 ClosedException 으로 끝낸다. 실험은 lease 를 놓고, 복구가 다시 발행한다 (이슈 #187)
        dropped.forEach(job -> job.done().completeExceptionally(closedFailure()));
        workers.forEach(Thread::interrupt);
    }

    private static ClosedException closedFailure() {
        return new ClosedException();
    }

    /** 앱 종료로 실행하지 못한 작업. 실험 실패가 아니라 다시 돌릴 대상이다 (이슈 #187) */
    public static final class ClosedException extends IllegalStateException {
        ClosedException() {
            super("페르소나 실행 스레드가 종료됐습니다.");
        }
    }

    private record Job(Runnable task, CompletableFuture<Void> done) {
        void run() {
            try {
                task.run();
                done.complete(null);
            } catch (Throwable failure) {
                done.completeExceptionally(failure);
            }
        }
    }
}
