package com.sona.api.experiment;

import static org.assertj.core.api.Assertions.assertThat;

import com.sona.api.experiment.application.ExperimentRunner;
import com.sona.api.experiment.application.ThreadExperimentLauncher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

/**
 * 이슈 #93: 큐 메시지가 다시 와도 실험 결과가 겹치지 않는다. 앱이 실험 도중 꺼진 상황을 DB 에 직접 만든다.
 * mock 프로필(RabbitMQ 없음)이라 실행은 직접 부른다. 큐를 거치는 흐름은 {@link RabbitExperimentQueueTest}.
 */
@SpringBootTest(
        properties =
                "spring.datasource.url=jdbc:h2:mem:sona-redelivery;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH")
@ActiveProfiles("mock")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExperimentRedeliveryTest {

    @Autowired
    ExperimentRunner runner;

    @Autowired
    ThreadExperimentLauncher launcher;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void 도중에_끊긴_실험이_다시_오면_반쯤_저장된_결과를_지우고_처음부터_돈다() {
        // 검수 3 (승인 문항 3개, 설명서 문서 7), 페르소나 1명. 1명이 문항 1개만 답하고 멈춘 상태
        jdbc.update("INSERT INTO review_personas (id, review_id, persona_id) VALUES (70, 3, 1)");
        runningExperiment(70);
        jdbc.update("INSERT INTO reading_memos (experiment_id, review_persona_id, memo) VALUES (70, 70, 'half')");
        jdbc.update("INSERT INTO experiment_responses (experiment_id, review_persona_id, document_id, question_id, "
                + "selected_option, grading_result) VALUES (70, 70, 7, 5, 'A', 'INCORRECT')");

        runner.runQueued(70);

        assertThat(status(70)).isEqualTo("COMPLETED");
        assertThat(count("experiment_responses", 70)).isEqualTo(3);
        assertThat(count("reading_memos", 70)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT memo FROM reading_memos WHERE experiment_id = 70", String.class))
                .isNotEqualTo("half");

        // 같은 메시지가 한 번 더 와도 끝난 실험은 건너뛴다
        runner.runQueued(70);
        assertThat(status(70)).isEqualTo("COMPLETED");
        assertThat(count("experiment_responses", 70)).isEqualTo(3);
    }

    @Test
    void 없는_실험이나_실패한_실험은_실행하지_않는다() {
        runner.runQueued(999);
        jdbc.update("INSERT INTO experiments (id, review_id, round_number, status) VALUES (72, 3, 1, 'FAILED')");
        runner.runQueued(72);
        assertThat(status(72)).isEqualTo("FAILED");
        assertThat(count("experiment_responses", 72)).isZero();
    }

    @Test
    void 스레드_방식은_재시작_때_실행_중으로_남은_실험을_실패로_정리한다() {
        runningExperiment(71);
        launcher.failInterrupted();
        assertThat(status(71)).isEqualTo("FAILED");
    }

    private void runningExperiment(long id) {
        jdbc.update("INSERT INTO experiments (id, review_id, round_number, status) VALUES (?, 3, 1, 'RUNNING')", id);
        jdbc.update("INSERT INTO experiment_documents (experiment_id, document_id) VALUES (?, 7)", id);
    }

    private String status(long id) {
        return jdbc.queryForObject("SELECT status FROM experiments WHERE id = ?", String.class, id);
    }

    private int count(String table, long experimentId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM " + table + " WHERE experiment_id = ?", Integer.class, experimentId);
    }
}
