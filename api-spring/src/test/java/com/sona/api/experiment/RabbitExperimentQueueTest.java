package com.sona.api.experiment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sona.api.experiment.infrastructure.RabbitExperimentQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 이슈 #93, #187: 실제 RabbitMQ 로 실험이 큐를 거쳐 끝나는지, 큐 메시지 없이 남은 실험도 다시 발행돼 끝나는지. RabbitMQ 접속 정보가 있을 때만 돈다 (CI 에는 RabbitMQ 가 없다).
 *
 * <pre>
 * RABBITMQ_TEST_PASSWORD=... [RABBITMQ_TEST_HOST=localhost RABBITMQ_TEST_PORT=5672 RABBITMQ_TEST_USER=sona] ./gradlew test --tests '*RabbitExperimentQueueTest'
 * </pre>
 *
 * 로컬 Docker 의 RabbitMQ(infra/docker-compose.yml)를 쓴다. 큐 이름이 운영과 같으므로 공용 RabbitMQ 에는 돌리지 않는다.
 */
@EnabledIfEnvironmentVariable(named = "RABBITMQ_TEST_PASSWORD", matches = ".+")
@SpringBootTest(
        properties = {
            "spring.datasource.url=jdbc:h2:mem:sona-rabbit;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
            // mock 프로필은 RabbitMQ 를 빼 두므로 Redis 만 빼도록 다시 정한다
            "spring.autoconfigure.exclude="
                    + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                    + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
            "spring.rabbitmq.host=${RABBITMQ_TEST_HOST:localhost}",
            "spring.rabbitmq.port=${RABBITMQ_TEST_PORT:5672}",
            "spring.rabbitmq.username=${RABBITMQ_TEST_USER:sona}",
            "spring.rabbitmq.password=${RABBITMQ_TEST_PASSWORD}",
            "spring.rabbitmq.listener.simple.prefetch=1",
            "spring.rabbitmq.publisher-confirm-type=correlated",
            "spring.rabbitmq.publisher-returns=true",
            "sona.experiment.queue=rabbit"
        })
@AutoConfigureMockMvc
@ActiveProfiles("mock")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RabbitExperimentQueueTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    AmqpAdmin admin;

    @BeforeEach
    @AfterEach
    void emptyQueues() {
        admin.purgeQueue(RabbitExperimentQueue.RUN_QUEUE, false);
        admin.purgeQueue(RabbitExperimentQueue.DEAD_QUEUE, false);
    }

    @AfterEach
    void removeExperiments() {
        // 실험이 남으면 검수 3 의 페르소나가 잠겨 다른 테스트가 실험을 시작하지 못한다
        jdbc.update("DELETE FROM experiments WHERE review_id = 3 AND id >= 80");
        jdbc.update("DELETE FROM review_personas WHERE id = 81");
        jdbc.update("UPDATE reviews SET current_step = 'PERSONA_SELECT' WHERE id = 3");
    }

    @Test
    void 실험이_큐를_거쳐_끝나고_같은_메시지가_다시_와도_겹치지_않는다() throws Exception {
        mockMvc.perform(put("/api/v1/reviews/3/personas")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"personaIds\":[1,2]}"))
                .andExpect(status().isOk());
        String body = mockMvc.perform(post("/api/v1/reviews/3/experiments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"experimentType\":\"INITIAL\",\"parentExperimentId\":null}"))
                .andExpect(status().isAccepted())
                .andReturn()
                .getResponse()
                .getContentAsString();
        long id = objectMapper.readTree(body).at("/data/experimentId").asLong();

        assertThat(waitForStatus(id, "COMPLETED")).isEqualTo("COMPLETED");
        assertThat(responses(id)).isEqualTo(6);

        // 같은 실험 메시지가 다시 와도 건너뛴다
        rabbit.convertAndSend("", RabbitExperimentQueue.RUN_QUEUE, String.valueOf(id));
        Thread.sleep(1000);
        assertThat(responses(id)).isEqualTo(6);
    }

    @Test
    void 큐에_넣기_전에_꺼져_메시지가_없는_실험도_다시_발행돼_끝난다() throws Exception {
        // 커밋 후 큐에 넣기 전에 앱이 꺼진 상태: RUNNING 이지만 큐에 메시지가 없다 (이슈 #187 전에는 영원히 RUNNING)
        jdbc.update("INSERT INTO review_personas (id, review_id, persona_id) VALUES (81, 3, 1)");
        jdbc.update("INSERT INTO experiments (id, review_id, round_number, status) VALUES (81, 3, 1, 'RUNNING')");
        jdbc.update("INSERT INTO experiment_documents (experiment_id, document_id) VALUES (81, 7)");

        assertThat(waitForStatus(81, "COMPLETED")).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT run_count FROM experiments WHERE id = 81", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void 실패_큐_메시지는_맡은_실험을_실패시키지_않는다() throws Exception {
        jdbc.update("INSERT INTO experiments (id, review_id, round_number, status, run_attempt, run_count, "
                + "lease_expires_at) VALUES (80, 3, 1, 'RUNNING', RANDOM_UUID(), 1, "
                + "CURRENT_TIMESTAMP + INTERVAL '10' MINUTE)");
        rabbit.convertAndSend("", RabbitExperimentQueue.DEAD_QUEUE, "80");
        Thread.sleep(1000);
        assertThat(jdbc.queryForObject("SELECT status FROM experiments WHERE id = 80", String.class))
                .isEqualTo("RUNNING");
    }

    private String waitForStatus(long id, String expected) throws Exception {
        String current = null;
        for (int i = 0; i < 100 && !expected.equals(current); i++) {
            Thread.sleep(100);
            current = objectMapper
                    .readTree(mockMvc.perform(get("/api/v1/experiments/" + id))
                            .andReturn()
                            .getResponse()
                            .getContentAsString())
                    .at("/data/status")
                    .asText();
        }
        return current;
    }

    private int responses(long id) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM experiment_responses WHERE experiment_id = ?", Integer.class, id);
    }
}
