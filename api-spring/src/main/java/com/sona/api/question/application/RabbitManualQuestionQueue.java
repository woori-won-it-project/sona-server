package com.sona.api.question.application;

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

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "sona.question.manual-queue", havingValue = "rabbit")
class RabbitManualQuestionQueue {
    private static final String QUEUE = "sona.question.manual.run";
    private static final String DEAD_QUEUE = "sona.question.manual.run.dead";

    @Bean
    Queue manualQuestionRunQueue() {
        return QueueBuilder.durable(QUEUE)
                .quorum()
                .deliveryLimit(3)
                .deadLetterExchange("")
                .deadLetterRoutingKey(DEAD_QUEUE)
                .build();
    }

    @Bean
    Queue manualQuestionDeadQueue() {
        return QueueBuilder.durable(DEAD_QUEUE).build();
    }

    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler manualQuestionScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("manual-question-dispatch-");
        return scheduler;
    }

    @Bean
    SimpleRabbitListenerContainerFactory manualQuestionListenerFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer, ConnectionFactory connectionFactory) {
        var factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setPrefetchCount(1);
        factory.setDefaultRequeueRejected(false);
        return factory;
    }

    @Bean
    Dispatcher manualQuestionDispatcher(ConnectionFactory connectionFactory, ManualQuestionJobs jobs) {
        var rabbit = new RabbitTemplate(connectionFactory);
        rabbit.setMandatory(true);
        return new Dispatcher(rabbit, jobs);
    }

    @Bean
    Worker manualQuestionWorker(ManualQuestionJobService service) {
        return new Worker(service);
    }

    @Slf4j
    record Dispatcher(RabbitTemplate rabbit, ManualQuestionJobs jobs) {
        @Scheduled(fixedDelay = 2_000, scheduler = "manualQuestionScheduler")
        void dispatch() {
            jobs.recover();
            for (UUID id : jobs.due()) {
                UUID token = UUID.randomUUID();
                if (jobs.claimDispatch(id, token) && !send(id, token)) {
                    return;
                }
            }
        }

        private boolean send(UUID id, UUID token) {
            try {
                var correlation = new CorrelationData(token.toString());
                rabbit.convertAndSend("", QUEUE, id.toString(), correlation);
                var confirm = correlation.getFuture().get(3, TimeUnit.SECONDS);
                if (confirm.isAck() && correlation.getReturned() == null) {
                    jobs.dispatched(id, token);
                    return true;
                }
                log.warn("Manual question job was not routed jobId={}", id);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (AmqpException | ExecutionException | TimeoutException failure) {
                log.warn(
                        "Manual question job dispatch will retry jobId={} type={}",
                        id,
                        failure.getClass().getSimpleName());
            }
            return false;
        }
    }

    @Slf4j
    record Worker(ManualQuestionJobService service) {
        @RabbitListener(
                queues = QUEUE,
                containerFactory = "manualQuestionListenerFactory",
                concurrency = "${sona.question.manual-queue-concurrency:2}")
        public void run(String payload) {
            UUID id;
            try {
                id = UUID.fromString(payload);
            } catch (IllegalArgumentException malformed) {
                throw new AmqpRejectAndDontRequeueException("Invalid manual question job ID", malformed);
            }
            service.run(id);
        }

        @RabbitListener(queues = DEAD_QUEUE, containerFactory = "manualQuestionListenerFactory")
        public void dead(String payload) {
            log.warn("Manual question message reached the dead letter queue");
        }
    }
}
