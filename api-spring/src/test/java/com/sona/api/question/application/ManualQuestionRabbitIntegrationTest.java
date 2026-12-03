package com.sona.api.question.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "sona.question.manual-queue=off")
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "SONA_MANUAL_QUESTION_RABBIT_TEST_PORT", matches = "[0-9]+")
class ManualQuestionRabbitIntegrationTest {
    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ManualQuestionJobs jobs;

    @Autowired
    ManualQuestionJobService service;

    @Test
    void retriesDispatchRecoversExpiredWorkerAndIgnoresRedeliveryAfterCommit() throws Exception {
        Long member = jdbc.queryForObject("""
                INSERT INTO members(employee_number, name, password_hash)
                VALUES ('manual-async-rabbit', 'Test member', 'unused') RETURNING id
                """, Long.class);
        var connection = new CachingConnectionFactory(
                "127.0.0.1", Integer.parseInt(System.getenv("SONA_MANUAL_QUESTION_RABBIT_TEST_PORT")));
        connection.setUsername("sona_test");
        connection.setPassword("sona_test");
        connection.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        connection.setPublisherReturns(true);
        try {
            Long review = jdbc.queryForObject("""
                    INSERT INTO reviews(member_id, current_step)
                    VALUES (?, 'QUESTION_SELECT') RETURNING id
                    """, Long.class, member);
            jdbc.update("""
                    INSERT INTO documents(review_id, document_type, version, original_filename, s3_path)
                    VALUES (?, 'TERMS', 1, 'fixture.pdf', 'fixture')
                    """, review);
            UUID job = service.submit(member, review, null, "감액기간 중 수술보험금의 지급률은 몇 %인가요?")
                    .jobId();

            var topology = new RabbitManualQuestionQueue();
            var queue = topology.manualQuestionRunQueue();
            var rabbit = new RabbitTemplate(connection);
            rabbit.setMandatory(true);
            var dispatcher = new RabbitManualQuestionQueue.Dispatcher(rabbit, jobs);
            var worker = new RabbitManualQuestionQueue.Worker(service);
            dispatcher.dispatch();
            assertThat(service.status(member, job).state()).isEqualTo("PENDING");
            assertThat(jobs.due()).doesNotContain(job);

            var admin = new RabbitAdmin(connection);
            admin.declareQueue(topology.manualQuestionDeadQueue());
            admin.declareQueue(queue);
            jdbc.update("UPDATE manual_question_jobs SET dispatch_after = CURRENT_TIMESTAMP WHERE id = ?", job);
            dispatcher.dispatch();
            assertThat(service.status(member, job).state()).isEqualTo("QUEUED");

            var channel = connection.createConnection().createChannel(false);
            try {
                var message = channel.basicGet(queue.getName(), false);
                assertThat(message).isNotNull();
                String payload = new String(message.getBody(), StandardCharsets.UTF_8);
                assertThat(payload).isEqualTo(job.toString());
                UUID abandoned = UUID.randomUUID();
                assertThat(jobs.start(job, abandoned)).isTrue();
                channel.basicAck(message.getEnvelope().getDeliveryTag(), false);

                jdbc.update("""
                        UPDATE manual_question_jobs SET lease_expires_at = CURRENT_TIMESTAMP WHERE id = ?
                        """, job);
                dispatcher.dispatch();
                assertThat(jobs.finish(job, abandoned, 1L, null, null)).isFalse();
                var retried = channel.basicGet(queue.getName(), false);
                assertThat(retried).isNotNull();
                worker.run(new String(retried.getBody(), StandardCharsets.UTF_8));
                channel.basicNack(retried.getEnvelope().getDeliveryTag(), false, true);

                var redelivered = channel.basicGet(queue.getName(), false);
                assertThat(redelivered).isNotNull();
                worker.run(new String(redelivered.getBody(), StandardCharsets.UTF_8));
                channel.basicAck(redelivered.getEnvelope().getDeliveryTag(), false);
                assertThat(service.status(member, job).state()).isEqualTo("SUCCEEDED");
                assertThat(jdbc.queryForObject(
                                "SELECT count(*) FROM questions WHERE review_id = ?", Long.class, review))
                        .isEqualTo(1L);
            } finally {
                channel.close();
            }
        } finally {
            connection.destroy();
            jdbc.update("DELETE FROM reviews WHERE member_id = ?", member);
            jdbc.update("DELETE FROM members WHERE id = ?", member);
        }
    }
}
