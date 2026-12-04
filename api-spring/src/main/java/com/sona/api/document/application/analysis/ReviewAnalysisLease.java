package com.sona.api.document.application.analysis;

import com.sona.api.review.domain.AnalysisPhase;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

@Slf4j
final class ReviewAnalysisLease {
    private final JdbcTemplate jdbc;
    private final boolean recoverLegacy;
    private final Map<UUID, ActiveAttempt> activeAttempts = new ConcurrentHashMap<>();

    ReviewAnalysisLease(JdbcTemplate jdbc, boolean recoverLegacy) {
        this.jdbc = jdbc;
        this.recoverLegacy = recoverLegacy;
    }

    void track(long reviewId, UUID attempt) {
        // The initial lease is two minutes. Its DB timestamp anchors a fifteen-minute execution cap.
        var deadline = jdbc.queryForObject("""
                SELECT analysis_lease_expires_at + INTERVAL '13' MINUTE
                FROM reviews WHERE id = ? AND analysis_attempt_id = ?
                """, OffsetDateTime.class, reviewId, attempt);
        track(reviewId, attempt, deadline);
    }

    void track(long reviewId, UUID attempt, OffsetDateTime deadline) {
        activeAttempts.put(attempt, new ActiveAttempt(reviewId, deadline));
    }

    void untrack(UUID attempt) {
        activeAttempts.remove(attempt);
    }

    @Scheduled(fixedDelay = 30_000)
    void maintain() {
        activeAttempts.forEach((attempt, active) -> {
            if (!renew(active.reviewId(), attempt)) {
                activeAttempts.remove(attempt, active);
            }
        });
        int recovered = recoverExpired();
        if (recoverLegacy) {
            recovered += recoverLegacy();
        }
        if (recovered > 0) {
            log.info("Recovered abandoned review analyses: count={}", recovered);
        }
    }

    void start(long reviewId, UUID attempt) {
        jdbc.update("""
                UPDATE reviews SET current_step = 'ANALYZING', analysis_attempt_id = ?,
                    analysis_lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '2' MINUTE, analysis_phase = NULL,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """, attempt, reviewId);
    }

    void enqueue(long reviewId, UUID jobId) {
        jdbc.update("""
                UPDATE reviews SET current_step = 'ANALYZING', analysis_attempt_id = ?,
                    analysis_lease_expires_at = NULL, analysis_phase = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """, jobId, reviewId);
    }

    boolean claimQueued(long reviewId, UUID jobId, UUID attempt) {
        return jdbc.update("""
                UPDATE reviews SET analysis_attempt_id = ?,
                    analysis_lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '2' MINUTE, analysis_phase = NULL
                WHERE id = ? AND current_step = 'ANALYZING' AND analysis_attempt_id = ?
                  AND analysis_lease_expires_at IS NULL
                """, attempt, reviewId, jobId) == 1;
    }

    boolean recoverQueued(ReviewAnalysisJobs.Job job, boolean retry) {
        return jdbc.update(
                        """
                UPDATE reviews SET current_step = ?, analysis_attempt_id = ?,
                    analysis_lease_expires_at = NULL, analysis_phase = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND current_step = 'ANALYZING' AND analysis_attempt_id = ?
                  AND analysis_lease_expires_at <= CURRENT_TIMESTAMP
                """, retry ? "ANALYZING" : "DOC_UPLOAD", retry ? job.id() : null, job.reviewId(), job.attempt())
                == 1;
    }

    void recordPhase(long reviewId, UUID attempt, AnalysisPhase phase) {
        try {
            jdbc.update("""
                    UPDATE reviews SET analysis_phase = ?
                    WHERE id = ? AND current_step = 'ANALYZING' AND analysis_attempt_id = ?
                      AND analysis_lease_expires_at > CURRENT_TIMESTAMP
                    """, phase.name(), reviewId, attempt);
        } catch (DataAccessException failure) {
            // Progress reporting must not fail an otherwise successful analysis.
            log.warn(
                    "Review analysis phase was not saved: reviewId={}, phase={}, reason={}",
                    reviewId,
                    phase,
                    failure.getClass().getSimpleName());
        }
    }

    boolean renew(long reviewId, UUID attempt) {
        var active = activeAttempts.get(attempt);
        if (active == null || active.reviewId() != reviewId) {
            return false;
        }
        return jdbc.update("""
                UPDATE reviews SET analysis_lease_expires_at =
                    LEAST(CURRENT_TIMESTAMP + INTERVAL '2' MINUTE, CAST(? AS TIMESTAMP WITH TIME ZONE))
                WHERE id = ? AND analysis_attempt_id = ? AND current_step = 'ANALYZING'
                  AND analysis_lease_expires_at > CURRENT_TIMESTAMP
                  AND CURRENT_TIMESTAMP < CAST(? AS TIMESTAMP WITH TIME ZONE)
                """, active.deadline(), reviewId, attempt, active.deadline()) == 1;
    }

    boolean finish(long reviewId, UUID attempt, boolean succeeded) {
        return jdbc.update("""
                UPDATE reviews SET current_step = ?, analysis_attempt_id = NULL,
                    analysis_lease_expires_at = NULL, analysis_phase = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND analysis_attempt_id = ? AND current_step = 'ANALYZING'
                  AND analysis_lease_expires_at > CURRENT_TIMESTAMP
                """, succeeded ? "QUESTION_SELECT" : "DOC_UPLOAD", reviewId, attempt) == 1;
    }

    private int recoverExpired() {
        return jdbc.update("""
                UPDATE reviews SET current_step = 'DOC_UPLOAD', analysis_attempt_id = NULL,
                    analysis_lease_expires_at = NULL, analysis_phase = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE current_step = 'ANALYZING' AND analysis_lease_expires_at <= CURRENT_TIMESTAMP
                  AND NOT EXISTS (SELECT 1 FROM review_analysis_jobs j
                      WHERE j.review_id = reviews.id AND j.state IN ('PENDING', 'QUEUED', 'RUNNING'))
                """);
    }

    private int recoverLegacy() {
        return jdbc.update("""
                UPDATE reviews SET current_step = 'DOC_UPLOAD', analysis_phase = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE current_step = 'ANALYZING' AND analysis_attempt_id IS NULL
                  AND updated_at < CURRENT_TIMESTAMP - INTERVAL '5' MINUTE
                """);
    }

    private record ActiveAttempt(long reviewId, OffsetDateTime deadline) {}
}
