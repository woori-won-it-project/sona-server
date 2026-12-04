package com.sona.api.revision.application;

import com.sona.api.revision.domain.RevisionJobState;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 수정 제안 생성 작업 표 revision_suggestion_jobs (이슈 #114). 문서 분석 작업 표(#108 ReviewAnalysisJobs)를 복사해 고쳤다.
 *
 * <p>분석과 다른 점: 실행 lease(lease_expires_at)를 검수 행이 아니라 작업 행에 둔다. 문항(실험 x 질문)마다 작업 행은 하나다.
 */
final class RevisionJobs {
    private final JdbcTemplate jdbc;

    RevisionJobs(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 작업 행이 없어도 단건과 일괄 접수가 같은 문항에서 직렬화된다. */
    boolean lockQuestion(long questionId) {
        return !jdbc.queryForList("SELECT id FROM questions WHERE id = ? FOR UPDATE", Long.class, questionId)
                .isEmpty();
    }

    /** 같은 문항의 끝난 작업을 지우고 새 작업을 넣는다. 진행 중 작업이 있으면 (실험, 질문) 유니크 제약에 걸린다 */
    void insert(UUID jobId, long experimentId, long questionId, long memberId) {
        jdbc.update("""
                DELETE FROM revision_suggestion_jobs
                WHERE experiment_id = ? AND question_id = ? AND state IN ('SUCCEEDED', 'FAILED')
                """, experimentId, questionId);
        jdbc.update("""
                INSERT INTO revision_suggestion_jobs (id, experiment_id, question_id, member_id, state)
                VALUES (?, ?, ?, ?, 'PENDING')
                """, jobId, experimentId, questionId, memberId);
    }

    Optional<Job> find(UUID jobId) {
        return jdbc.query(SELECT_JOB + " WHERE id = ?", RevisionJobs::readJob, jobId).stream()
                .findFirst();
    }

    /** 문항의 작업 (하나뿐). 없으면 empty */
    Optional<Status> status(long experimentId, long questionId) {
        return jdbc.query("""
                SELECT id, state, failure_code FROM revision_suggestion_jobs
                WHERE experiment_id = ? AND question_id = ?
                """, RevisionJobs::readStatus, experimentId, questionId).stream()
                .findFirst();
    }

    /** 실험의 문항별 작업 상태 (질문 id → 상태) */
    Map<Long, RevisionJobState> states(long experimentId) {
        return jdbc
                .query(
                        "SELECT question_id, state FROM revision_suggestion_jobs WHERE experiment_id = ?",
                        (rs, row) -> Map.entry(rs.getLong(1), RevisionJobState.valueOf(rs.getString(2))),
                        experimentId)
                .stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    List<UUID> dueForDispatch() {
        return jdbc.query("""
                SELECT id FROM revision_suggestion_jobs
                WHERE state IN ('PENDING', 'QUEUED') AND dispatch_after <= CURRENT_TIMESTAMP
                ORDER BY dispatch_after, id LIMIT 32
                """, (rs, row) -> rs.getObject(1, UUID.class));
    }

    boolean claimDispatch(UUID jobId, UUID token) {
        return jdbc.update("""
                UPDATE revision_suggestion_jobs SET publish_token = ?, publish_count = publish_count + 1,
                    dispatch_after = CURRENT_TIMESTAMP + INTERVAL '30' SECOND
                WHERE id = ? AND state IN ('PENDING', 'QUEUED') AND dispatch_after <= CURRENT_TIMESTAMP
                """, token, jobId) == 1;
    }

    void settleDispatch(UUID jobId, UUID token, boolean routed) {
        if (routed) {
            // 확인 응답이 올 때 이미 소비자가 가져갔거나 끝냈을 수 있다
            jdbc.update("""
                    UPDATE revision_suggestion_jobs SET state = 'QUEUED', publish_token = NULL, publish_count = 0,
                        dispatch_after = CURRENT_TIMESTAMP + INTERVAL '15' MINUTE, updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND publish_token = ? AND state IN ('PENDING', 'QUEUED')
                    """, jobId, token);
        } else {
            jdbc.update("""
                    UPDATE revision_suggestion_jobs SET publish_token = NULL,
                        dispatch_after = CURRENT_TIMESTAMP + CASE
                            WHEN publish_count = 1 THEN INTERVAL '5' SECOND
                            WHEN publish_count = 2 THEN INTERVAL '10' SECOND
                            WHEN publish_count = 3 THEN INTERVAL '20' SECOND
                            WHEN publish_count = 4 THEN INTERVAL '40' SECOND
                            ELSE INTERVAL '60' SECOND END
                    WHERE id = ? AND publish_token = ? AND state IN ('PENDING', 'QUEUED')
                    """, jobId, token);
        }
    }

    /** 실행을 맡는다. lease 2분으로 시작 */
    boolean start(UUID jobId, UUID attempt) {
        return jdbc.update("""
                UPDATE revision_suggestion_jobs SET state = 'RUNNING', run_attempt = ?, run_count = run_count + 1,
                    publish_token = NULL, lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '2' MINUTE,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND state IN ('PENDING', 'QUEUED')
                """, attempt, jobId) == 1;
    }

    /** 처음 lease(2분)에서 13분 더 = 실행 상한 15분 */
    OffsetDateTime deadline(UUID jobId, UUID attempt) {
        return jdbc.queryForObject("""
                SELECT lease_expires_at + INTERVAL '13' MINUTE FROM revision_suggestion_jobs
                WHERE id = ? AND run_attempt = ?
                """, OffsetDateTime.class, jobId, attempt);
    }

    boolean renew(UUID jobId, UUID attempt, OffsetDateTime deadline) {
        return jdbc.update("""
                UPDATE revision_suggestion_jobs SET lease_expires_at =
                    LEAST(CURRENT_TIMESTAMP + INTERVAL '2' MINUTE, CAST(? AS TIMESTAMP WITH TIME ZONE))
                WHERE id = ? AND run_attempt = ? AND state = 'RUNNING'
                  AND lease_expires_at > CURRENT_TIMESTAMP
                  AND CURRENT_TIMESTAMP < CAST(? AS TIMESTAMP WITH TIME ZONE)
                """, deadline, jobId, attempt, deadline) == 1;
    }

    /** lease 가 살아 있는 이번 실행만 끝낼 수 있다 (늦게 끝난 옛 실행은 false) */
    boolean finish(UUID jobId, UUID attempt, boolean succeeded, String failureCode) {
        return jdbc.update("""
                UPDATE revision_suggestion_jobs SET state = ?, failure_code = ?, run_attempt = NULL,
                    lease_expires_at = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND state = 'RUNNING' AND run_attempt = ? AND lease_expires_at > CURRENT_TIMESTAMP
                """, succeeded ? "SUCCEEDED" : "FAILED", succeeded ? null : failureCode, jobId, attempt)
                == 1;
    }

    List<Job> expired() {
        return jdbc.query(SELECT_JOB + """
                 WHERE state = 'RUNNING' AND lease_expires_at <= CURRENT_TIMESTAMP
                ORDER BY lease_expires_at, id LIMIT 32
                """, RevisionJobs::readJob);
    }

    /** lease 가 끝난 실행: retry 면 다시 발행할 수 있게 PENDING, 아니면 FAILED(RECOVERY_EXHAUSTED) */
    boolean recover(Job job, boolean retry) {
        return jdbc.update(
                        """
                UPDATE revision_suggestion_jobs SET state = ?, failure_code = ?, run_attempt = NULL,
                    lease_expires_at = NULL, publish_count = 0, dispatch_after = CURRENT_TIMESTAMP,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND state = 'RUNNING' AND run_attempt = ? AND lease_expires_at <= CURRENT_TIMESTAMP
                """, retry ? "PENDING" : "FAILED", retry ? null : RECOVERY_EXHAUSTED, job.id(), job.attempt())
                == 1;
    }

    /** 스레드 실행(mock·test)에서 작업이 끝나지 못하고 예외로 빠졌을 때 */
    boolean failRunning(UUID jobId, String failureCode) {
        return jdbc.update("""
                UPDATE revision_suggestion_jobs SET state = 'FAILED', failure_code = ?, run_attempt = NULL,
                    lease_expires_at = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND state IN ('PENDING', 'QUEUED', 'RUNNING')
                """, failureCode, jobId) == 1;
    }

    /** 스레드 실행(mock·test)에서 앱이 다시 켜질 때: 끊긴 작업을 모두 실패로 */
    int failActive(String failureCode) {
        return jdbc.update("""
                UPDATE revision_suggestion_jobs SET state = 'FAILED', failure_code = ?, run_attempt = NULL,
                    lease_expires_at = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE state IN ('PENDING', 'QUEUED', 'RUNNING')
                """, failureCode);
    }

    static final String RECOVERY_EXHAUSTED = "RECOVERY_EXHAUSTED";

    private static final String SELECT_JOB = """
            SELECT id, experiment_id, question_id, member_id, run_attempt, run_count FROM revision_suggestion_jobs""";

    private static Job readJob(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Job(
                rs.getObject(1, UUID.class),
                rs.getLong(2),
                rs.getLong(3),
                rs.getLong(4),
                rs.getObject(5, UUID.class),
                rs.getInt(6));
    }

    private static Status readStatus(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Status(rs.getObject(1, UUID.class), RevisionJobState.valueOf(rs.getString(2)), rs.getString(3));
    }

    record Job(UUID id, long experimentId, long questionId, long memberId, UUID attempt, int runs) {}

    record Status(UUID jobId, RevisionJobState state, String failureCode) {}
}
