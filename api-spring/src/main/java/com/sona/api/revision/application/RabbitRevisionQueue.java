package com.sona.api.revision.application;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 수정 제안 생성을 RabbitMQ 로 실행한다 (이슈 #114). #108 RabbitReviewAnalysisQueue 를 복사했다.
 *
 * <ul>
 *   <li>POST 는 작업 행만 커밋한다. 발행은 2초마다 DB 에서 PENDING 을 가져가 mandatory + 확인 응답으로 넣는다. 실패하면 5~60초 뒤 다시
 *   <li>quorum 큐 {@code sona.revision.run}, 전달 3번 초과 → {@code sona.revision.run.dead} (로그만, 판단은 DB 상태)
 *   <li>한 번에 하나씩(prefetch 1), 동시 {@code sona.revision.queue-concurrency} (기본 2)
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sona.revision.queue", havingValue = "rabbit")
class RabbitRevisionQueue {
    static final String RUN_QUEUE = "sona.revision.run";
    static final String DEAD_QUEUE = "sona.revision.run.dead";
    static final int MAX_RUNS = 3;

    @Bean
    Queue revisionRunQueue() {
        return QueueBuilder.durable(RUN_QUEUE)
                .quorum()
                .deliveryLimit(3)
                .deadLetterExchange("")
                .deadLetterRoutingKey(DEAD_QUEUE)
                .build();
    }

    @Bean
    Queue revisionDeadQueue() {
        return QueueBuilder.durable(DEAD_QUEUE).build();
    }

    @Bean
    SimpleRabbitListenerContainerFactory revisionListenerFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer, ConnectionFactory connectionFactory) {
        var factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setPrefetchCount(1);
        factory.setAcknowledgeMode(AcknowledgeMode.AUTO);
        factory.setDefaultRequeueRejected(false);
        return factory;
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler revisionDispatchScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("revision-dispatch-");
        return scheduler;
    }

    @Bean
    RevisionJobRecovery revisionJobRecovery(RevisionJobs jobs) {
        return new RevisionJobRecovery(jobs, MAX_RUNS);
    }

    @Bean
    Dispatch revisionDispatch(ConnectionFactory connectionFactory, RevisionJobs jobs) {
        var rabbit = new RabbitTemplate(connectionFactory);
        rabbit.setMandatory(true);
        return new Dispatch(rabbit, jobs);
    }

    @Bean
    Consumer revisionConsumer(RevisionJobRunner runner) {
        return new Consumer(runner);
    }

    @Slf4j
    static final class Dispatch {
        private final RabbitTemplate rabbit;
        private final RevisionJobs jobs;

        Dispatch(RabbitTemplate rabbit, RevisionJobs jobs) {
            this.rabbit = rabbit;
            this.jobs = jobs;
        }

        @Scheduled(fixedDelay = 2_000, scheduler = "revisionDispatchScheduler")
        void dispatch() {
            for (UUID id : jobs.dueForDispatch()) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                UUID token = UUID.randomUUID();
                if (jobs.claimDispatch(id, token) && !publish(id, token)) {
                    return;
                }
            }
        }

        private boolean publish(UUID id, UUID token) {
            var correlation = new CorrelationData(token.toString());
            try {
                rabbit.convertAndSend("", RUN_QUEUE, id.toString(), correlation);
                var confirm = correlation.getFuture().get(3, TimeUnit.SECONDS);
                boolean routed = confirm.isAck() && correlation.getReturned() == null;
                jobs.settleDispatch(id, token, routed);
                if (!routed) {
                    log.warn("수정 제안 작업 발행이 큐에 닿지 않음 jobId={}", id);
                }
                return routed;
            } catch (InterruptedException interrupted) {
                // 발행 점유가 끝나면 다음 주기에 다시 발행한다
                Thread.currentThread().interrupt();
            } catch (AmqpException | ExecutionException | TimeoutException failure) {
                jobs.settleDispatch(id, token, false);
                log.warn(
                        "수정 제안 작업 발행 재시도 예정 jobId={} reason={}",
                        id,
                        failure.getClass().getSimpleName());
            }
            return false;
        }
    }

    @Slf4j
    static final class Consumer {
        private final RevisionJobRunner runner;

        Consumer(RevisionJobRunner runner) {
            this.runner = runner;
        }

        @RabbitListener(
                id = "revisionRunListener",
                queues = RUN_QUEUE,
                containerFactory = "revisionListenerFactory",
                concurrency = "${sona.revision.queue-concurrency:2}")
        public void run(String payload) {
            UUID id;
            try {
                id = UUID.fromString(payload);
            } catch (IllegalArgumentException malformed) {
                throw new AmqpRejectAndDontRequeueException("Invalid revision job ID", malformed);
            }
            runner.run(id);
        }

        @RabbitListener(queues = DEAD_QUEUE, containerFactory = "revisionListenerFactory")
        public void dead(String payload) {
            // 복구는 DB 작업 상태로 판단하므로 오래된 실패 메시지가 새 작업을 실패시키지 않는다
            log.warn("수정 제안 작업 메시지가 실패 큐에 도착 payload={}", payload);
        }
    }
}
