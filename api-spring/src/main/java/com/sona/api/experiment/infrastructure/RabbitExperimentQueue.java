package com.sona.api.experiment.infrastructure;

import com.sona.api.experiment.application.ExperimentRunner;
import com.sona.api.experiment.application.ExperimentStartedEvent;
import com.sona.api.experiment.application.ExperimentSteps;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 실험 실행 큐 (이슈 #93). 실험 시작이 커밋되면 실험 ID 를 큐에 넣고, 큐에서 받아 실행한다.
 *
 * <ul>
 *   <li>처리가 끝나야(성공·실패 저장까지) 메시지를 확인(ack)한다. 앱이 실행 도중 꺼지면 메시지가 남아 재시작 후 다시 온다.
 *       다시 온 실험은 반쯤 저장된 응답을 지우고 처음부터 돈다 ({@link ExperimentRunner#runQueued})
 *   <li>quorum 큐의 전달 한도(3번)를 넘기면 실패 큐로 보내고 실험을 FAILED 로 정리한다 (같은 메시지가 계속 앱을 죽이는 경우 대비)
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
    static final int DELIVERY_LIMIT = 3;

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

    @Bean
    Publisher experimentQueuePublisher(RabbitTemplate rabbit, ExperimentSteps steps) {
        return new Publisher(rabbit, steps);
    }

    @Bean
    Consumer experimentQueueConsumer(ExperimentRunner runner, ExperimentSteps steps) {
        return new Consumer(runner, steps);
    }

    /** 실험 시작 트랜잭션이 커밋된 뒤에 보낸다 (커밋 전에 보내면 받는 쪽이 아직 없는 실험을 볼 수 있다) */
    public static class Publisher {
        private final RabbitTemplate rabbit;
        private final ExperimentSteps steps;

        Publisher(RabbitTemplate rabbit, ExperimentSteps steps) {
            this.rabbit = rabbit;
            this.steps = steps;
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        public void onStarted(ExperimentStartedEvent event) {
            long id = event.experimentId();
            try {
                rabbit.convertAndSend("", RUN_QUEUE, String.valueOf(id));
                log.info("실험 큐에 넣음 experimentId={}", id);
            } catch (AmqpException e) {
                // 큐에 못 넣으면 아무도 실행하지 않으므로 바로 실패로 돌린다 (검수 단계도 실험 전으로)
                log.error("실험 큐에 넣지 못해 실패 처리 experimentId={}", id, e);
                steps.failIfRunning(id);
            }
        }
    }

    public static class Consumer {
        private final ExperimentRunner runner;
        private final ExperimentSteps steps;

        Consumer(ExperimentRunner runner, ExperimentSteps steps) {
            this.runner = runner;
            this.steps = steps;
        }

        @RabbitListener(queues = RUN_QUEUE, concurrency = "${sona.experiment.queue-concurrency:2}")
        public void run(String experimentId) {
            runner.runQueued(Long.parseLong(experimentId));
        }

        @RabbitListener(queues = DEAD_QUEUE)
        public void dead(String experimentId) {
            long id = Long.parseLong(experimentId);
            if (steps.failIfRunning(id)) {
                log.error("실험 메시지가 {}번 넘게 처리되지 못해 실패 처리 experimentId={}", DELIVERY_LIMIT, id);
            }
        }
    }
}
