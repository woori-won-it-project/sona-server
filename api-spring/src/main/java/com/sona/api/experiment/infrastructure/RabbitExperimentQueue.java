package com.sona.api.experiment.infrastructure;

import com.sona.api.experiment.application.ExperimentRunner;
import com.sona.api.experiment.application.ExperimentRuns;
import com.sona.api.experiment.application.ExperimentStartedEvent;
import com.sona.api.experiment.application.ExperimentSteps;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 실험 실행 큐 (이슈 #93, #187).
 *
 * <ul>
 *   <li>발행: 실험 시작이 커밋되면 바로 한 번 넣고, 2초마다 DB 에서 아직 큐에 없는 RUNNING 실험을 다시 넣는다 (mandatory + 확인 응답).
 *       커밋 후 큐에 넣기 전에 앱이 꺼지거나 RabbitMQ 가 잠깐 안 돼도 실험이 RUNNING 에 멈추지 않는다
 *   <li>실행: 메시지를 받은 서버가 조건부 UPDATE 로 실험을 맡는다(claim). 같은 메시지가 두 번 오거나 두 서버가 받아도 한 번만 돈다.
 *       처리가 끝나야(성공·실패 저장까지) ack 한다
 *   <li>복구: 5초마다 lease 가 지난 실행 중 실험을 찾아, 맡은 횟수가 3번보다 적으면 다시 발행하고, 다 썼으면 FAILED (응답 삭제, 검수 단계 되돌림)
 *   <li>quorum 큐 전달 3번 초과 → 실패 큐. 실패 판단은 DB 의 맡은 횟수(run_count)로 하므로 실패 큐는 로그만 남긴다
 *   <li>한 번에 하나씩 받는다(prefetch 1). 동시에 돌릴 실험 수는 {@code sona.experiment.queue-concurrency}
 * </ul>
 *
 * RabbitMQ 는 30분 안에 확인이 없으면 연결을 끊는다(consumer_timeout 기본값). 지금 실험은 81명 기준 약 5분이다.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sona.experiment.queue", havingValue = "rabbit")
public class RabbitExperimentQueue {

    public static final String RUN_QUEUE = "sona.experiment.run";
    public static final String DEAD_QUEUE = "sona.experiment.run.dead";
    public static final String RUN_LISTENER = "experimentRunListener";
    static final int DELIVERY_LIMIT = 3;
    /** lease 가 지난 실험을 다시 돌리는 최대 횟수 (처음 실행 포함) */
    static final int MAX_RUNS = 3;

    @Bean
    Queue experimentRunQueue() {
        return QueueBuilder.durable(RUN_QUEUE)
                .quorum()
                .deliveryLimit(DELIVERY_LIMIT)
                .deadLetterExchange("")
                .deadLetterRoutingKey(DEAD_QUEUE)
                .build();
    }

    @Bean
    Queue experimentDeadQueue() {
        return QueueBuilder.durable(DEAD_QUEUE).build();
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler experimentDispatchScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("experiment-dispatch-");
        return scheduler;
    }

    @Bean
    Dispatch experimentDispatch(ConnectionFactory connectionFactory, ExperimentRuns runs) {
        var rabbit = new RabbitTemplate(connectionFactory);
        rabbit.setMandatory(true);
        return new Dispatch(rabbit, runs);
    }

    @Bean
    Publisher experimentQueuePublisher(
            Dispatch dispatch, @Qualifier("experimentDispatchScheduler") ThreadPoolTaskScheduler scheduler) {
        return new Publisher(dispatch, scheduler);
    }

    @Bean
    Recovery experimentRecovery(ExperimentRuns runs, ExperimentSteps steps, MeterRegistry registry) {
        return new Recovery(runs, steps, MAX_RUNS, registry);
    }

    @Bean
    Consumer experimentQueueConsumer(ExperimentRunner runner) {
        return new Consumer(runner);
    }

    /** DB 에서 큐에 넣을 실험을 맡아 넣는다. 확인 응답(confirm)이 와야 넣은 것으로 적는다 */
    public static final class Dispatch {
        private final RabbitTemplate rabbit;
        private final ExperimentRuns runs;

        Dispatch(RabbitTemplate rabbit, ExperimentRuns runs) {
            this.rabbit = rabbit;
            this.runs = runs;
        }

        @Scheduled(fixedDelay = 2_000, scheduler = "experimentDispatchScheduler")
        public void dispatch() {
            for (long id : runs.dueForDispatch()) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (!publish(id)) {
                    return;
                }
            }
        }

        /** 실험 하나를 맡아 넣는다. 맡지 못했으면(다른 서버가 넣는 중이거나 이미 큐에 있음) true, 넣다가 실패하면 false */
        boolean publish(long id) {
            UUID token = UUID.randomUUID();
            if (!runs.claimDispatch(id, token)) {
                return true;
            }
            var correlation = new CorrelationData(token.toString());
            try {
                rabbit.convertAndSend("", RUN_QUEUE, String.valueOf(id), correlation);
                var confirm = correlation.getFuture().get(3, TimeUnit.SECONDS);
                boolean routed = confirm.isAck() && correlation.getReturned() == null;
                runs.settleDispatch(id, token, routed);
                if (routed) {
                    log.info("실험 큐에 넣음 experimentId={}", id);
                } else {
                    log.warn("실험 발행이 큐에 닿지 않음 (다시 발행 예정) experimentId={}", id);
                }
                return routed;
            } catch (InterruptedException interrupted) {
                // 발행 점유(30초)가 끝나면 다음 주기에 다시 발행한다
                Thread.currentThread().interrupt();
            } catch (AmqpException | ExecutionException | TimeoutException failure) {
                runs.settleDispatch(id, token, false);
                log.warn(
                        "실험 발행 실패 (다시 발행 예정) experimentId={} reason={}",
                        id,
                        failure.getClass().getSimpleName());
            }
            return false;
        }
    }

    /** 실험 시작 트랜잭션이 커밋된 뒤 바로 한 번 넣는다. 요청 스레드를 붙잡지 않게 발행 스레드에서. 실패해도 2초 주기 발행이 다시 넣는다 */
    public static final class Publisher {
        private final Dispatch dispatch;
        private final ThreadPoolTaskScheduler scheduler;

        Publisher(Dispatch dispatch, ThreadPoolTaskScheduler scheduler) {
            this.dispatch = dispatch;
            this.scheduler = scheduler;
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        public void onStarted(ExperimentStartedEvent event) {
            long id = event.experimentId();
            try {
                scheduler.execute(() -> dispatch.publish(id));
            } catch (RuntimeException e) {
                log.warn("실험 바로 발행을 건너뜀 (2초 주기 발행이 넣음) experimentId={}", id, e);
            }
        }
    }

    /** lease 가 지난 실행 중 실험을 정리한다. 조건부 UPDATE 라 서버 여러 대에서 동시에 돌아도 한 서버만 처리한다 */
    @Slf4j
    public static final class Recovery {
        private final ExperimentRuns runs;
        private final ExperimentSteps steps;
        private final int maxRuns;
        private final Counter requeued;
        private final Counter failed;

        Recovery(ExperimentRuns runs, ExperimentSteps steps, int maxRuns, MeterRegistry registry) {
            this.runs = runs;
            this.steps = steps;
            this.maxRuns = maxRuns;
            this.requeued = recovered(registry, "requeued");
            this.failed = recovered(registry, "failed");
        }

        private static Counter recovered(MeterRegistry registry, String result) {
            return Counter.builder("sona.experiment.recovered")
                    .description("lease 가 지나 복구한 실험 수 (requeued = 다시 발행, failed = 횟수를 다 써 실패)")
                    .tag("result", result)
                    .register(registry);
        }

        @Scheduled(fixedDelay = 5_000, scheduler = "experimentDispatchScheduler")
        public void recoverExpired() {
            for (ExperimentRuns.Expired run : runs.expired()) {
                try {
                    if (run.runs() < maxRuns) {
                        if (runs.requeue(run)) {
                            requeued.increment();
                            log.warn(
                                    "실험 lease 만료로 다시 발행 experimentId={} runs={} owner={}",
                                    run.id(),
                                    run.runs(),
                                    run.owner());
                        }
                    } else if (steps.failExhausted(run)) {
                        failed.increment();
                        log.error(
                                "실험 lease 만료, 실행 {}번을 다 써 실패 처리 experimentId={} owner={}",
                                run.runs(),
                                run.id(),
                                run.owner());
                    }
                } catch (RuntimeException e) {
                    log.warn("실험 복구 오류 (다음 주기에 다시) experimentId={}", run.id(), e);
                }
            }
        }
    }

    public static final class Consumer {
        private final ExperimentRunner runner;

        Consumer(ExperimentRunner runner) {
            this.runner = runner;
        }

        @RabbitListener(id = RUN_LISTENER, queues = RUN_QUEUE, concurrency = "${sona.experiment.queue-concurrency:2}")
        public void run(String payload) {
            long id;
            try {
                id = Long.parseLong(payload);
            } catch (NumberFormatException malformed) {
                throw new AmqpRejectAndDontRequeueException("Invalid experiment ID", malformed);
            }
            runner.runQueued(id);
        }

        @RabbitListener(queues = DEAD_QUEUE)
        public void dead(String payload) {
            // 실패 판단은 DB 의 맡은 횟수와 lease 로 한다. 오래된 실패 메시지가 새로 맡은 실행을 실패시키지 않게 로그만
            log.warn("실험 메시지가 실패 큐에 도착 payload={}", payload);
        }
    }
}
