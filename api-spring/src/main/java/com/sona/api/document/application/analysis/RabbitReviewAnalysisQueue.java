package com.sona.api.document.application.analysis;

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
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@Profile("!mock & !test")
@ConditionalOnProperty(name = "sona.question.analysis.queue", havingValue = "rabbit")
class RabbitReviewAnalysisQueue {
    static final String RUN_QUEUE = "sona.review-analysis.run";
    static final String DEAD_QUEUE = "sona.review-analysis.run.dead";

    @Bean
    Queue reviewAnalysisRunQueue() {
        return QueueBuilder.durable(RUN_QUEUE)
                .quorum()
                .deliveryLimit(3)
                .deadLetterExchange("")
                .deadLetterRoutingKey(DEAD_QUEUE)
                .build();
    }

    @Bean
    Queue reviewAnalysisDeadQueue() {
        return QueueBuilder.durable(DEAD_QUEUE).build();
    }

    @Bean
    ReviewAnalysisJobs reviewAnalysisJobs(JdbcTemplate jdbc) {
        return new ReviewAnalysisJobs(jdbc);
    }

    @Bean
    SimpleRabbitListenerContainerFactory reviewAnalysisListenerFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer,
            ConnectionFactory connectionFactory,
            ReviewQuestionAnalysis analysis) {
        var factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setPrefetchCount(1);
        factory.setAcknowledgeMode(AcknowledgeMode.AUTO);
        factory.setDefaultRequeueRejected(false);
        factory.setAutoStartup(analysis instanceof ReviewQuestionAnalysisService);
        return factory;
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler reviewAnalysisDispatchScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("review-analysis-dispatch-");
        return scheduler;
    }

    @Bean
    ReviewAnalysisRecovery reviewAnalysisRecovery(
            ReviewAnalysisJobs jobs, ReviewAnalysisLease lease, PlatformTransactionManager transactions) {
        return new ReviewAnalysisRecovery(jobs, lease, transactions);
    }

    @Bean
    Dispatch reviewAnalysisDispatch(ConnectionFactory connectionFactory, ReviewAnalysisJobs jobs) {
        var rabbit = new RabbitTemplate(connectionFactory);
        rabbit.setMandatory(true);
        return new Dispatch(rabbit, jobs);
    }

    @Bean
    Consumer reviewAnalysisConsumer(ReviewQuestionAnalysis analysis) {
        return new Consumer(analysis);
    }

    @Slf4j
    static final class Dispatch {
        private final RabbitTemplate rabbit;
        private final ReviewAnalysisJobs jobs;

        Dispatch(RabbitTemplate rabbit, ReviewAnalysisJobs jobs) {
            this.rabbit = rabbit;
            this.jobs = jobs;
        }

        @Scheduled(fixedDelay = 2_000, scheduler = "reviewAnalysisDispatchScheduler")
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
                    log.warn("Review analysis publish was not routed: jobId={}", id);
                }
                return routed;
            } catch (InterruptedException interrupted) {
                // The dispatch claim expires and another cycle can publish again.
                Thread.currentThread().interrupt();
            } catch (AmqpException | ExecutionException | TimeoutException failure) {
                jobs.settleDispatch(id, token, false);
                log.warn(
                        "Review analysis publish will retry: jobId={}, reason={}",
                        id,
                        failure.getClass().getSimpleName());
            }
            return false;
        }
    }

    @Slf4j
    static final class Consumer {
        private final ReviewQuestionAnalysis analysis;

        Consumer(ReviewQuestionAnalysis analysis) {
            this.analysis = analysis;
        }

        @RabbitListener(
                id = "reviewAnalysisRunListener",
                queues = RUN_QUEUE,
                containerFactory = "reviewAnalysisListenerFactory",
                concurrency = "${sona.question.analysis.queue-concurrency:2}")
        public void run(String payload) {
            UUID id;
            try {
                id = UUID.fromString(payload);
            } catch (IllegalArgumentException malformed) {
                throw new AmqpRejectAndDontRequeueException("Invalid review analysis job ID", malformed);
            }
            if (!(analysis instanceof ReviewQuestionAnalysisService service)) {
                throw new AmqpRejectAndDontRequeueException("Review analysis is unavailable");
            }
            service.runQueued(id);
        }

        @RabbitListener(queues = DEAD_QUEUE, containerFactory = "reviewAnalysisListenerFactory", autoStartup = "true")
        public void dead(String payload) {
            // Recovery is based on the DB job state, so stale dead letters cannot fail newer work.
            log.warn("Review analysis message reached the dead-letter queue");
        }
    }
}
