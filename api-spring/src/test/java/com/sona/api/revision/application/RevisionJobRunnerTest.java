package com.sona.api.revision.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sona.api.global.error.BusinessException;
import com.sona.api.global.error.ErrorCode;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 수정 제안 작업 실행·복구 규칙 (이슈 #114). 실제 PostgreSQL(테스트 DB) 에서 작업 표·lease·유니크 제약을 본다. AI 는 부르지 않는다.
 * 앱의 실행기(thread/rabbit)와 섞이지 않게 sona.revision.queue=off 로 띄운다.
 */
@SpringBootTest(properties = "sona.revision.queue=off")
@ActiveProfiles("test")
class RevisionJobRunnerTest {
    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactions;

    private RevisionJobFixture fixture;
    private RevisionJobs jobs;
    private RevisionJobLease lease;

    @BeforeEach
    void setUp() {
        fixture = new RevisionJobFixture(jdbc);
        jobs = new RevisionJobs(jdbc);
        lease = new RevisionJobLease(jobs);
    }

    @AfterEach
    void tearDown() {
        // 남은 진행 중 작업이 다른 테스트(RabbitMQ 발행)에 섞이지 않게
        jdbc.update("DELETE FROM revision_suggestion_jobs WHERE experiment_id = ?", fixture.experimentId);
    }

    private UUID submit() {
        UUID jobId = UUID.randomUUID();
        jobs.insert(jobId, fixture.experimentId, fixture.questionId, fixture.memberId);
        return jobId;
    }

    private RevisionJobRunner runner(RevisionWork<?> work) {
        return new RevisionJobRunner(jobs, lease, work, transactions);
    }

    @Test
    void 성공하면_제안을_저장하고_다시_와도_다시_만들지_않는다() {
        UUID jobId = submit();
        var work = fixture.work("고친 문장");
        var runner = runner(work);

        runner.run(jobId);
        runner.run(jobId); // 재배달

        assertThat(fixture.state(jobId)).isEqualTo("SUCCEEDED");
        assertThat(fixture.failureCode(jobId)).isNull();
        assertThat(fixture.suggestion()).isEqualTo("고친 문장");
        assertThat(work.generated).hasValue(1);
        assertThat(fixture.runs(jobId)).isEqualTo(1);
    }

    @Test
    void 업무_실패는_FAILED_와_이유를_남기고_이전_제안은_그대로_둔다() {
        runner(fixture.work("이전 제안")).run(submit());
        UUID jobId = submit(); // 끝난 작업은 지우고 새로 넣는다

        runner(fixture.failing(new BusinessException(ErrorCode.REVISION_GENERATION_FAILED)))
                .run(jobId);

        assertThat(fixture.state(jobId)).isEqualTo("FAILED");
        assertThat(fixture.failureCode(jobId)).isEqualTo("REVISION_GENERATION_FAILED");
        assertThat(fixture.suggestion()).isEqualTo("이전 제안");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM revision_suggestion_jobs WHERE question_id = ?",
                        Integer.class,
                        fixture.questionId))
                .isEqualTo(1);
    }

    @Test
    void 진행_중_작업이_있으면_같은_문항에_새_작업을_넣지_못한다() {
        submit();

        assertThatThrownBy(this::submit).isInstanceOf(DuplicateKeyException.class);
        assertThat(jobs.status(fixture.experimentId, fixture.questionId)
                        .orElseThrow()
                        .state()
                        .active())
                .isTrue();
    }

    @Test
    void DB_오류는_다시_던지고_RUNNING_으로_남아_lease_복구를_기다린다() {
        UUID jobId = submit();
        var work = fixture.new FakeWork("unused", job -> {
            throw new DataAccessResourceFailureException("db down");
        });

        assertThatThrownBy(() -> runner(work).run(jobId)).isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(fixture.state(jobId)).isEqualTo("RUNNING");
        assertThat(fixture.suggestion()).isNull();
    }

    @Test
    void lease_가_끝난_옛_실행은_결과를_저장하지_못한다() {
        UUID jobId = submit();
        var work = fixture.new FakeWork("늦은 결과", job -> fixture.expireLease(job.id()));

        runner(work).run(jobId);

        assertThat(fixture.suggestion()).isNull();
        assertThat(fixture.state(jobId)).isEqualTo("RUNNING");
    }

    @Test
    void lease_만료는_3번까지_다시_발행하고_그다음은_RECOVERY_EXHAUSTED() {
        UUID jobId = submit();
        var recovery = new RevisionJobRecovery(jobs, RabbitRevisionQueue.MAX_RUNS);
        for (int run = 1; run <= 3; run++) {
            assertThat(jobs.start(jobId, UUID.randomUUID())).isTrue();
            assertThat(fixture.runs(jobId)).isEqualTo(run);
            fixture.expireLease(jobId);
            recovery.recoverExpired();
            if (run < 3) {
                assertThat(fixture.state(jobId)).isEqualTo("PENDING");
                assertThat(jobs.dueForDispatch()).contains(jobId);
            }
        }

        assertThat(fixture.state(jobId)).isEqualTo("FAILED");
        assertThat(fixture.failureCode(jobId)).isEqualTo(RevisionJobs.RECOVERY_EXHAUSTED);
        assertThat(jobs.dueForDispatch()).doesNotContain(jobId);
    }

    @Test
    void lease_는_연장되지만_15분_상한을_넘지_않는다() {
        UUID jobId = submit();
        UUID attempt = UUID.randomUUID();
        jobs.start(jobId, attempt);
        var deadline = jobs.deadline(jobId, attempt);

        assertThat(jobs.renew(jobId, attempt, deadline)).isTrue();
        assertThat(jobs.renew(jobId, UUID.randomUUID(), deadline)).isFalse();
        assertThat(jobs.renew(jobId, attempt, deadline.minusMinutes(20))).isFalse();
        assertThat(jdbc.queryForObject(
                        "SELECT lease_expires_at <= CAST(? AS TIMESTAMP WITH TIME ZONE) FROM revision_suggestion_jobs WHERE id = ?",
                        Boolean.class,
                        deadline,
                        jobId))
                .isTrue();
    }
}
