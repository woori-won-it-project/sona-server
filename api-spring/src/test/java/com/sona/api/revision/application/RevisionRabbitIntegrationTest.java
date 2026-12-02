package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 수정 제안 작업을 실제 RabbitMQ 로 (이슈 #114, #108 ReviewAnalysisRabbitIntegrationTest 복사). 발행 실패 → 다시 발행, 워커가 ack 전에
 * 죽음 → 재배달 중복은 건너뜀, lease 만료 → 복구 → 다시 발행 → 성공, 결과 저장 후 ack 유실 → 재배달에도 한 번만 저장.
 * RabbitMQ 포트를 SONA_REVISION_RABBIT_PORT 로 줄 때만 돈다 (계정 sona_test/sona_test).
 */
@SpringBootTest(properties = "sona.revision.queue=off")
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "SONA_REVISION_RABBIT_PORT", matches = "[0-9]+")
class RevisionRabbitIntegrationTest {
    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactions;

    @Test
    void 발행_재시도와_워커_중단_ack_유실에도_제안을_한_번만_저장한다() throws Exception {
        jdbc.update("DELETE FROM revision_suggestion_jobs"); // 발행 순서를 이 테스트 작업만으로
        var fixture = new RevisionJobFixture(jdbc);
        var jobs = new RevisionJobs(jdbc);
        UUID jobId = UUID.randomUUID();
        jobs.insert(jobId, fixture.experimentId, fixture.questionId, fixture.memberId);
        var work = fixture.work("큐에서 만든 제안");

        var publisher = connection();
        var firstDelivery = connection();
        var secondDelivery = connection();
        var finalDelivery = connection();
        try {
            var admin = new RabbitAdmin(publisher);
            admin.deleteQueue(RabbitRevisionQueue.RUN_QUEUE);
            admin.deleteQueue(RabbitRevisionQueue.DEAD_QUEUE);
            var rabbit = new RabbitTemplate(publisher);
            rabbit.setMandatory(true);
            var worker = new RevisionJobRunner(jobs, new RevisionJobLease(jobs), work, transactions);
            var dispatch = new RabbitRevisionQueue.Dispatch(rabbit, jobs);
            var consumer = new RabbitRevisionQueue.Consumer(worker);

            dispatch.dispatch(); // 큐가 아직 없어 mandatory 발행이 돌아온다 → PENDING 으로 남고 잠시 뒤 다시
            assertThat(fixture.state(jobId)).isEqualTo("PENDING");
            assertThat(jobs.dueForDispatch()).doesNotContain(jobId);

            var topology = new RabbitRevisionQueue();
            admin.declareQueue(topology.revisionDeadQueue());
            admin.declareQueue(topology.revisionRunQueue());
            makeDispatchDue(jobId);
            dispatch.dispatch();
            assertThat(fixture.state(jobId)).isEqualTo("QUEUED");

            // 첫 워커가 맡았다가 ack 전에 죽는다
            var interruptedChannel = firstDelivery.createConnection().createChannel(false);
            assertThat(payload(take(interruptedChannel))).isEqualTo(jobId.toString());
            UUID oldAttempt = UUID.randomUUID();
            assertThat(jobs.start(jobId, oldAttempt)).isTrue();
            firstDelivery.destroy();

            // 재배달: 이미 RUNNING 이라 건너뛴다
            var lostAckChannel = secondDelivery.createConnection().createChannel(false);
            var duplicate = take(lostAckChannel);
            assertThat(duplicate.getEnvelope().isRedeliver()).isTrue();
            consumer.run(payload(duplicate));
            lostAckChannel.basicAck(duplicate.getEnvelope().getDeliveryTag(), false);
            assertThat(work.generated).hasValue(0);

            // lease 가 끝나면 복구 → 다시 발행 (앱 설정으로 띄운 빈으로)
            fixture.expireLease(jobId);
            recoverAndDispatch(jobs, jobId);
            assertThat(fixture.state(jobId)).isEqualTo("QUEUED");
            assertThat(jobs.finish(jobId, oldAttempt, true, null)).isFalse();

            consumer.run(payload(take(lostAckChannel)));
            assertThat(fixture.state(jobId)).isEqualTo("SUCCEEDED");
            assertThat(work.generated).hasValue(1);
            secondDelivery.destroy(); // 결과는 커밋됐지만 ack 가 브로커에 닿지 않음

            var channel = finalDelivery.createConnection().createChannel(false);
            var redelivery = take(channel);
            assertThat(redelivery.getEnvelope().isRedeliver()).isTrue();
            consumer.run(payload(redelivery));
            channel.basicAck(redelivery.getEnvelope().getDeliveryTag(), false);

            assertThat(work.generated).hasValue(1);
            assertThat(fixture.suggestionRows()).isEqualTo(1);
            assertThat(fixture.suggestion()).isEqualTo("큐에서 만든 제안");
            assertThat(fixture.runs(jobId)).isEqualTo(2);
        } finally {
            firstDelivery.destroy();
            secondDelivery.destroy();
            finalDelivery.destroy();
            publisher.destroy();
        }
    }

    /** RabbitRevisionQueue 설정이 앱 빈으로 뜨는지 보고, 그 복구·발행 빈으로 다시 넣는다 (리스너는 켜지 않음) */
    private void recoverAndDispatch(RevisionJobs jobs, UUID jobId) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration.class))
                .withUserConfiguration(RabbitRevisionQueue.class)
                .withPropertyValues(
                        "sona.revision.queue=rabbit",
                        "spring.rabbitmq.host=127.0.0.1",
                        "spring.rabbitmq.port=" + System.getenv("SONA_REVISION_RABBIT_PORT"),
                        "spring.rabbitmq.username=sona_test",
                        "spring.rabbitmq.password=sona_test",
                        "spring.rabbitmq.publisher-confirm-type=correlated",
                        "spring.rabbitmq.publisher-returns=true",
                        "spring.rabbitmq.listener.simple.auto-startup=false")
                .withBean(RevisionJobs.class, () -> jobs)
                .withBean(
                        RevisionJobRunner.class,
                        () -> new RevisionJobRunner(
                                jobs,
                                new RevisionJobLease(jobs),
                                new RevisionWork<String>() {
                                    @Override
                                    public String generate(RevisionJobs.Job job) {
                                        throw new AssertionError("listener must not run here");
                                    }

                                    @Override
                                    public void save(RevisionJobs.Job job, String generated) {}
                                },
                                transactions))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var listener = context.getBean(RabbitListenerEndpointRegistry.class)
                            .getListenerContainer("revisionRunListener");
                    assertThat(listener).isNotNull();
                    assertThat(listener.isRunning()).isFalse();
                    context.getBean(RevisionJobRecovery.class).recoverExpired();
                    assertThat(jdbc.queryForObject(
                                    "SELECT state FROM revision_suggestion_jobs WHERE id = ?", String.class, jobId))
                            .isEqualTo("PENDING");
                    context.getBean(RabbitRevisionQueue.Dispatch.class).dispatch();
                });
    }

    private void makeDispatchDue(UUID jobId) {
        jdbc.update("UPDATE revision_suggestion_jobs SET dispatch_after = CURRENT_TIMESTAMP WHERE id = ?", jobId);
    }

    private static CachingConnectionFactory connection() {
        var factory =
                new CachingConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("SONA_REVISION_RABBIT_PORT")));
        factory.setUsername("sona_test");
        factory.setPassword("sona_test");
        factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        factory.setPublisherReturns(true);
        return factory;
    }

    private static GetResponse take(Channel channel) throws Exception {
        for (int poll = 0; poll < 100; poll++) {
            var result = channel.basicGet(RabbitRevisionQueue.RUN_QUEUE, false);
            if (result != null) {
                return result;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("No revision job delivery arrived");
    }

    private static String payload(GetResponse message) {
        return new String(message.getBody(), StandardCharsets.UTF_8);
    }
}
