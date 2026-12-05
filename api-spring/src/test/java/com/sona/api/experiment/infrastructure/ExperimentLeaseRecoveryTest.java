package com.sona.api.experiment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sona.api.experiment.application.ExperimentLeaseLostException;
import com.sona.api.experiment.application.ExperimentRuns;
import com.sona.api.experiment.application.ExperimentSteps;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

/**
 * 이슈 #187: 실험 실행 lease. 맡기(claim)는 한 번만, 다른 실행으로 넘어간 뒤 옛 실행은 저장·완료·실패 못 함(fencing), lease 가 지난 실험은 3번까지
 * 다시 발행하고 넘으면 FAILED, 큐에 못 들어간 실험은 다시 발행 대상. 서버 두 대 상황은 같은 DB 에 두 실행 ID 로 만든다.
 */
@SpringBootTest(
        properties =
                "spring.datasource.url=jdbc:h2:mem:sona-lease;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH")
@ActiveProfiles("mock")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExperimentLeaseRecoveryTest {

    @Autowired
    ExperimentSteps steps;

    @Autowired
    ExperimentRuns runs;

    @Autowired
    JdbcTemplate jdbc;

    RabbitExperimentQueue.Recovery recovery;

    @BeforeEach
    void setUp() {
        recovery = new RabbitExperimentQueue.Recovery(
                runs, steps, RabbitExperimentQueue.MAX_RUNS, new SimpleMeterRegistry());
        jdbc.update("DELETE FROM experiments WHERE id >= 90 AND id < 100");
        jdbc.update("UPDATE reviews SET current_step = 'EXPERIMENT' WHERE id = 3");
    }

    @Test
    void 같은_실험은_한_실행만_맡는다() {
        runningExperiment(90);
        UUID serverA = UUID.randomUUID();
        UUID serverB = UUID.randomUUID();

        assertThat(steps.claimForRun(90, serverA, "a")).isTrue();
        assertThat(steps.claimForRun(90, serverB, "b")).isFalse();
        assertThat(jdbc.queryForObject("SELECT run_owner FROM experiments WHERE id = 90", String.class))
                .isEqualTo("a");
        assertThat(jdbc.queryForObject("SELECT run_count FROM experiments WHERE id = 90", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void 끝난_실험은_맡지_않는다() {
        jdbc.update("INSERT INTO experiments (id, review_id, round_number, status) VALUES (91, 3, 1, 'COMPLETED')");
        assertThat(steps.claimForRun(91, UUID.randomUUID(), "a")).isFalse();
    }

    @Test
    void lease_가_지나_다른_실행이_맡으면_옛_실행은_저장도_완료도_실패도_못_한다() {
        runningExperiment(92);
        UUID old = UUID.randomUUID();
        steps.claimForRun(92, old, "a");
        expireLease(92);

        recovery.recoverExpired();
        assertThat(attemptOf(92)).isNull(); // 다시 발행 대상
        assertThat(runs.dueForDispatch()).contains(92L);

        UUID fresh = UUID.randomUUID();
        assertThat(steps.claimForRun(92, fresh, "b")).isTrue();

        assertThatThrownBy(() -> steps.complete(92, old)).isInstanceOf(ExperimentLeaseLostException.class);
        assertThat(steps.failRun(92, old)).isFalse();
        assertThat(status(92)).isEqualTo("RUNNING");
        assertThat(attemptOf(92)).isEqualTo(fresh);

        steps.complete(92, fresh);
        assertThat(status(92)).isEqualTo("COMPLETED");
        assertThat(step()).isEqualTo("REPORT");
    }

    @Test
    void 세_번_맡고도_lease_가_지나면_실패로_정리하고_검수를_실험_전으로_되돌린다() {
        runningExperiment(93);
        for (int run = 1; run <= 3; run++) {
            assertThat(steps.claimForRun(93, UUID.randomUUID(), "a")).isTrue();
            jdbc.update("INSERT INTO experiment_responses (experiment_id, review_persona_id, document_id, question_id, "
                    + "selected_option, grading_result) VALUES (93, 1, 7, 5, 'A', 'INCORRECT')");
            expireLease(93);
            recovery.recoverExpired();
        }

        assertThat(status(93)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT run_count FROM experiments WHERE id = 93", Integer.class))
                .isEqualTo(3);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM experiment_responses WHERE experiment_id = 93", Integer.class))
                .isZero();
        assertThat(step()).isEqualTo("PERSONA_SELECT");
    }

    @Test
    void 이미_RUNNING_으로_남은_실험은_마이그레이션_표시대로_첫_복구_때_실패한다() {
        runningExperiment(94);
        // V202612051100 이 기존 RUNNING 실험에 남기는 값
        jdbc.update(
                "UPDATE experiments SET run_attempt = ?, run_owner = 'migration', run_count = 3, "
                        + "lease_expires_at = CURRENT_TIMESTAMP WHERE id = 94",
                UUID.randomUUID());
        assertThat(steps.claimForRun(94, UUID.randomUUID(), "a")).isFalse(); // 남은 메시지가 와도 돌지 않는다

        recovery.recoverExpired();
        assertThat(status(94)).isEqualTo("FAILED");
    }

    @Test
    void 큐에_넣지_못한_실험은_다시_발행_대상이고_한_서버만_발행을_맡는다() {
        runningExperiment(95);
        assertThat(runs.dueForDispatch()).contains(95L);

        UUID tokenA = UUID.randomUUID();
        assertThat(runs.claimDispatch(95, tokenA)).isTrue();
        assertThat(runs.claimDispatch(95, UUID.randomUUID())).isFalse();
        assertThat(runs.dueForDispatch()).doesNotContain(95L);

        // 발행 실패 → 잠시 뒤 다시
        runs.settleDispatch(95, tokenA, false);
        jdbc.update("UPDATE experiments SET dispatch_after = CURRENT_TIMESTAMP WHERE id = 95");
        assertThat(runs.dueForDispatch()).contains(95L);

        // 발행 성공 → 15분 동안 다시 넣지 않는다. 그 사이 맡으면 발행 대상에서 빠진다
        UUID tokenB = UUID.randomUUID();
        runs.claimDispatch(95, tokenB);
        runs.settleDispatch(95, tokenB, true);
        assertThat(runs.dueForDispatch()).doesNotContain(95L);
        steps.claimForRun(95, UUID.randomUUID(), "a");
        jdbc.update("UPDATE experiments SET dispatch_after = CURRENT_TIMESTAMP WHERE id = 95");
        assertThat(runs.dueForDispatch()).doesNotContain(95L);
    }

    @Test
    void lease_는_실행_상한까지만_늘어난다() {
        runningExperiment(96);
        UUID attempt = UUID.randomUUID();
        steps.claimForRun(96, attempt, "a");
        var deadline = runs.deadline(96, attempt, java.time.Duration.ofMinutes(60));
        assertThat(runs.renew(96, attempt, deadline)).isTrue();
        assertThat(runs.renew(96, UUID.randomUUID(), deadline)).isFalse();
        assertThat(runs.renew(96, attempt, java.time.OffsetDateTime.now().minusSeconds(1)))
                .isFalse();
    }

    @Test
    void 놓은_lease_는_바로_복구된다() {
        runningExperiment(97);
        UUID attempt = UUID.randomUUID();
        steps.claimForRun(97, attempt, "a");
        assertThat(runs.release(97, attempt)).isTrue();
        assertThat(List.copyOf(runs.expired()).stream().map(ExperimentRuns.Expired::id))
                .contains(97L);
        recovery.recoverExpired();
        assertThat(attemptOf(97)).isNull();
        assertThat(status(97)).isEqualTo("RUNNING");
    }

    private void runningExperiment(long id) {
        jdbc.update("INSERT INTO experiments (id, review_id, round_number, status) VALUES (?, 3, 1, 'RUNNING')", id);
        jdbc.update("INSERT INTO experiment_documents (experiment_id, document_id) VALUES (?, 7)", id);
    }

    private void expireLease(long id) {
        jdbc.update(
                "UPDATE experiments SET lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1' SECOND WHERE id = ?", id);
    }

    private UUID attemptOf(long id) {
        return jdbc.queryForObject("SELECT run_attempt FROM experiments WHERE id = ?", UUID.class, id);
    }

    private String status(long id) {
        return jdbc.queryForObject("SELECT status FROM experiments WHERE id = ?", String.class, id);
    }

    private String step() {
        return jdbc.queryForObject("SELECT current_step FROM reviews WHERE id = 3", String.class);
    }
}
