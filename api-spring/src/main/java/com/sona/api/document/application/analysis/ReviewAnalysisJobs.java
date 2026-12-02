package com.sona.api.document.application.analysis;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

final class ReviewAnalysisJobs {
    private final JdbcTemplate jdbc;

    ReviewAnalysisJobs(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insert(UUID jobId, long reviewId) {
        jdbc.update(
                "DELETE FROM review_analysis_jobs WHERE review_id = ? AND state IN ('SUCCEEDED', 'FAILED')", reviewId);
        jdbc.update(
                "INSERT INTO review_analysis_jobs (id, review_id, state) VALUES (?, ?, 'PENDING')", jobId, reviewId);
    }

    Optional<Job> find(UUID jobId) {
        return jdbc.query("""
                SELECT j.id, j.review_id, r.member_id, j.run_attempt, j.run_count
                FROM review_analysis_jobs j JOIN reviews r ON r.id = j.review_id
                WHERE j.id = ?
                """, ReviewAnalysisJobs::readJob, jobId).stream().findFirst();
    }

    List<UUID> dueForDispatch() {
        return jdbc.query("""
                SELECT id FROM review_analysis_jobs
                WHERE state IN ('PENDING', 'QUEUED') AND dispatch_after <= CURRENT_TIMESTAMP
                ORDER BY dispatch_after, id LIMIT 32
                """, (rs, row) -> rs.getObject(1, UUID.class));
    }

    boolean claimDispatch(UUID jobId, UUID token) {
        return jdbc.update("""
                UPDATE review_analysis_jobs SET publish_token = ?, publish_count = publish_count + 1,
                    dispatch_after = CURRENT_TIMESTAMP + INTERVAL '30' SECOND
                WHERE id = ? AND state IN ('PENDING', 'QUEUED') AND dispatch_after <= CURRENT_TIMESTAMP
                """, token, jobId) == 1;
    }

    void settleDispatch(UUID jobId, UUID token, boolean routed) {
        if (routed) {
            // The consumer may already own or have completed this job when the confirm arrives.
            jdbc.update("""
                    UPDATE review_analysis_jobs SET state = 'QUEUED', publish_token = NULL, publish_count = 0,
                        dispatch_after = CURRENT_TIMESTAMP + INTERVAL '15' MINUTE
                    WHERE id = ? AND publish_token = ? AND state IN ('PENDING', 'QUEUED')
                    """, jobId, token);
        } else {
            jdbc.update("""
                    UPDATE review_analysis_jobs SET publish_token = NULL,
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

    boolean start(UUID jobId, UUID attempt) {
        return jdbc.update("""
                UPDATE review_analysis_jobs SET state = 'RUNNING', run_attempt = ?, run_count = run_count + 1,
                    publish_token = NULL
                WHERE id = ? AND state IN ('PENDING', 'QUEUED')
                """, attempt, jobId) == 1;
    }

    boolean finish(UUID jobId, UUID attempt, boolean succeeded) {
        return jdbc.update("""
                UPDATE review_analysis_jobs SET state = ?, run_attempt = NULL
                WHERE id = ? AND state = 'RUNNING' AND run_attempt = ?
                """, succeeded ? "SUCCEEDED" : "FAILED", jobId, attempt) == 1;
    }

    List<Job> expired() {
        return jdbc.query("""
                SELECT j.id, j.review_id, r.member_id, j.run_attempt, j.run_count
                FROM review_analysis_jobs j JOIN reviews r ON r.id = j.review_id
                WHERE j.state = 'RUNNING' AND r.current_step = 'ANALYZING'
                  AND r.analysis_attempt_id = j.run_attempt AND r.analysis_lease_expires_at <= CURRENT_TIMESTAMP
                ORDER BY r.analysis_lease_expires_at, j.id LIMIT 32
                """, ReviewAnalysisJobs::readJob);
    }

    boolean recover(Job job, boolean retry) {
        return jdbc.update("""
                UPDATE review_analysis_jobs SET state = ?, run_attempt = NULL, publish_count = 0,
                    dispatch_after = CURRENT_TIMESTAMP
                WHERE id = ? AND state = 'RUNNING' AND run_attempt = ?
                """, retry ? "PENDING" : "FAILED", job.id(), job.attempt()) == 1;
    }

    private static Job readJob(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Job(
                rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3), rs.getObject(4, UUID.class), rs.getInt(5));
    }

    record Job(UUID id, long reviewId, long memberId, UUID attempt, int runs) {}
}
