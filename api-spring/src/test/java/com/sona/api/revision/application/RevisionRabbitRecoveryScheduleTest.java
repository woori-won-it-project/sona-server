package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * prod·local(rabbit) 설정에서 5초 lease 복구가 스케줄로 실제 도는지 (이슈 #114). lease 가 끝나면 PENDING 으로 돌려 다시 발행하고,
 * 3번째도 끝나면 FAILED(RECOVERY_EXHAUSTED). 브로커는 필요 없다 (리스너는 켜지 않고, 발행은 닿지 않는 포트라 실패 후 다시 시도할 뿐).
 */
@SpringBootTest(properties = "sona.revision.queue=off")
@ActiveProfiles("test")
class RevisionRabbitRecoveryScheduleTest {
    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactions;

    private RevisionJobFixture fixture;

    @AfterEach
    void tearDown() {
        if (fixture != null) {
            jdbc.update("DELETE FROM revision_suggestion_jobs WHERE experiment_id = ?", fixture.experimentId);
        }
    }

    @Test
    void prod_와_local_은_rabbit_실행이다() {
        assertThat(yaml("application-prod.yml").getProperty("sona.revision.queue"))
                .isEqualTo("rabbit");
        assertThat(yaml("application-local.yml").getProperty("sona.revision.queue"))
                .isEqualTo("${SONA_REVISION_QUEUE:rabbit}");
    }

    @Test
    void rabbit_설정에서_5초_복구가_lease_만료를_다시_발행하고_3번째면_RECOVERY_EXHAUSTED() {
        fixture = new RevisionJobFixture(jdbc);
        var jobs = new RevisionJobs(jdbc);
        UUID jobId = UUID.randomUUID();
        jobs.insert(jobId, fixture.experimentId, fixture.questionId, fixture.memberId);

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration.class))
                .withUserConfiguration(Scheduling.class, RabbitRevisionQueue.class)
                .withPropertyValues(
                        "sona.revision.queue=rabbit",
                        "spring.rabbitmq.host=127.0.0.1",
                        "spring.rabbitmq.port=1",
                        "spring.rabbitmq.connection-timeout=500ms",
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
                                        throw new AssertionError("listener must not run");
                                    }

                                    @Override
                                    public void save(RevisionJobs.Job job, String generated) {}
                                },
                                transactions))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(RevisionJobRecovery.class);
                    for (int run = 1; run <= RabbitRevisionQueue.MAX_RUNS; run++) {
                        assertThat(jobs.start(jobId, UUID.randomUUID())).isTrue();
                        fixture.expireLease(jobId);
                        String expected = run < RabbitRevisionQueue.MAX_RUNS ? "PENDING" : "FAILED";
                        assertThat(waitForState(jobId, expected, Duration.ofSeconds(12)))
                                .as("run %d", run)
                                .isEqualTo(expected);
                    }
                    assertThat(fixture.failureCode(jobId)).isEqualTo(RevisionJobs.RECOVERY_EXHAUSTED);
                    assertThat(fixture.runs(jobId)).isEqualTo(RabbitRevisionQueue.MAX_RUNS);
                });
    }

    private String waitForState(UUID jobId, String expected, Duration limit) throws InterruptedException {
        long until = System.nanoTime() + limit.toNanos();
        String state = fixture.state(jobId);
        while (!expected.equals(state) && System.nanoTime() < until) {
            Thread.sleep(200);
            state = fixture.state(jobId);
        }
        return state;
    }

    private static Properties yaml(String name) {
        var factory = new YamlPropertiesFactoryBean();
        factory.setResources(new ClassPathResource(name));
        return factory.getObject();
    }

    /** @Configuration 을 붙이면 @SpringBootTest 가 앱 설정 대신 이것을 쓰므로 붙이지 않는다 */
    @EnableScheduling
    static class Scheduling {}
}
