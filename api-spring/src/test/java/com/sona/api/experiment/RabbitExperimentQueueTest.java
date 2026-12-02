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
 * 이슈 #93: 실제 RabbitMQ 로 실험이 큐를 거쳐 끝나는지. RabbitMQ 접속 정보가 있을 때만 돈다 (CI 에는 RabbitMQ 가 없다).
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
    void 실패_큐로_간_실험은_FAILED_로_정리한다() throws Exception {
        jdbc.update("INSERT INTO experiments (id, review_id, round_number, status) VALUES (80, 3, 1, 'RUNNING')");
        rabbit.convertAndSend("", RabbitExperimentQueue.DEAD_QUEUE, "80");
        assertThat(waitForStatus(80, "FAILED")).isEqualTo("FAILED");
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
