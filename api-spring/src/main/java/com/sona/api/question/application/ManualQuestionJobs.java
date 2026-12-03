package com.sona.api.question.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class ManualQuestionJobs {
    private final JdbcTemplate jdbc;

    ManualQuestionJobs(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insert(UUID id, long reviewId, long memberId, Long questionId, String text, LocalDateTime reviewUpdatedAt) {
        jdbc.update("""
                INSERT INTO manual_question_jobs
                    (id, review_id, member_id, target_question_id, question_text, review_updated_at, state)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING')
                """, id, reviewId, memberId, questionId, text, reviewUpdatedAt);
    }

    Optional<Job> active(long reviewId) {
        return jdbc.query("""
                SELECT * FROM manual_question_jobs
                WHERE review_id = ? AND state IN ('PENDING', 'QUEUED', 'RUNNING')
                """, ManualQuestionJobs::read, reviewId).stream().findFirst();
    }

    Optional<Job> find(UUID id) {
        return jdbc.query("SELECT * FROM manual_question_jobs WHERE id = ?", ManualQuestionJobs::read, id).stream()
                .findFirst();
    }

    List<UUID> due() {
        return jdbc.query("""
                SELECT id FROM manual_question_jobs
                WHERE state IN ('PENDING', 'QUEUED') AND dispatch_after <= CURRENT_TIMESTAMP
                ORDER BY dispatch_after, id LIMIT 32
                """, (rs, row) -> rs.getObject(1, UUID.class));
    }

    boolean claimDispatch(UUID id, UUID token) {
        return jdbc.update("""
                UPDATE manual_question_jobs SET publish_token = ?, publish_count = publish_count + 1,
                    dispatch_after = CURRENT_TIMESTAMP + INTERVAL '15' SECOND
                WHERE id = ? AND state IN ('PENDING', 'QUEUED') AND dispatch_after <= CURRENT_TIMESTAMP
                """, token, id) == 1;
    }

    void dispatched(UUID id, UUID token) {
        jdbc.update("""
                UPDATE manual_question_jobs SET state = 'QUEUED', publish_token = NULL, publish_count = 0,
                    dispatch_after = CURRENT_TIMESTAMP + INTERVAL '5' MINUTE
                WHERE id = ? AND publish_token = ? AND state IN ('PENDING', 'QUEUED')
                """, id, token);
    }

    void recover() {
        jdbc.update("""
                UPDATE manual_question_jobs SET
                    state = CASE WHEN run_count >= 3 THEN 'FAILED' ELSE 'PENDING' END,
                    failure_code = CASE WHEN run_count >= 3 THEN 'INTERNAL_ERROR' ELSE NULL END,
                    question_text = CASE WHEN run_count >= 3 THEN '' ELSE question_text END,
                    dispatch_after = CURRENT_TIMESTAMP, run_attempt = NULL,
                    lease_expires_at = NULL, publish_count = 0
                WHERE state = 'RUNNING' AND lease_expires_at <= CURRENT_TIMESTAMP
                """);
        jdbc.update("""
                UPDATE manual_question_jobs SET state = 'FAILED', failure_code = 'INTERNAL_ERROR',
                    publish_token = NULL, question_text = ''
                WHERE state IN ('PENDING', 'QUEUED') AND publish_count >= 5
                  AND dispatch_after <= CURRENT_TIMESTAMP
                """);
    }

    boolean start(UUID id, UUID attempt) {
        return jdbc.update("""
                UPDATE manual_question_jobs SET state = 'RUNNING', run_attempt = ?, run_count = run_count + 1,
                    publish_token = NULL, lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '5' MINUTE
                WHERE id = ? AND state IN ('PENDING', 'QUEUED')
                """, attempt, id) == 1;
    }

    boolean finish(UUID id, UUID attempt, Long questionId, String code, String details) {
        return jdbc.update("""
                UPDATE manual_question_jobs SET state = ?, result_question_id = ?, failure_code = ?,
                    failure_details = ?, question_text = '', run_attempt = NULL, lease_expires_at = NULL
                WHERE id = ? AND run_attempt = ? AND state = 'RUNNING'
                  AND lease_expires_at > CURRENT_TIMESTAMP
                """, code == null ? "SUCCEEDED" : "FAILED", questionId, code, details, id, attempt) == 1;
    }

    private static Job read(ResultSet rs, int row) throws SQLException {
        return new Job(
                rs.getObject("id", UUID.class),
                rs.getLong("review_id"),
                rs.getLong("member_id"),
                rs.getObject("target_question_id", Long.class),
                rs.getString("question_text"),
                rs.getObject("review_updated_at", LocalDateTime.class),
                rs.getString("state"),
                rs.getObject("result_question_id", Long.class),
                rs.getString("failure_code"),
                rs.getString("failure_details"));
    }

    record Job(
            UUID id,
            long reviewId,
            long memberId,
            Long questionId,
            String text,
            LocalDateTime reviewUpdatedAt,
            String state,
            Long resultQuestionId,
            String failureCode,
            String failureDetails) {}
}
