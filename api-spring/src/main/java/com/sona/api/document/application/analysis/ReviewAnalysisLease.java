package com.sona.api.document.application.analysis;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

@Slf4j
final class ReviewAnalysisLease {
    private final JdbcTemplate jdbc;
    private final boolean recoverLegacy;
    private final Map<UUID, Long> activeAttempts = new ConcurrentHashMap<>();

    ReviewAnalysisLease(JdbcTemplate jdbc, boolean recoverLegacy) {
        this.jdbc = jdbc;
        this.recoverLegacy = recoverLegacy;
    }

    void track(long reviewId, UUID attempt) {
        activeAttempts.put(attempt, reviewId);
    }

    void untrack(UUID attempt) {
        activeAttempts.remove(attempt);
    }

    @Scheduled(fixedDelay = 30_000)
    void maintain() {
        activeAttempts.forEach((attempt, reviewId) -> renew(reviewId, attempt));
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
                    analysis_lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '2' MINUTE,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """, attempt, reviewId);
    }

    boolean renew(long reviewId, UUID attempt) {
        return jdbc.update("""
                UPDATE reviews SET analysis_lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '2' MINUTE
                WHERE id = ? AND analysis_attempt_id = ? AND current_step = 'ANALYZING'
                  AND analysis_lease_expires_at > CURRENT_TIMESTAMP
                """, reviewId, attempt) == 1;
    }

    boolean finish(long reviewId, UUID attempt, boolean succeeded) {
        return jdbc.update("""
                UPDATE reviews SET current_step = ?, analysis_attempt_id = NULL,
                    analysis_lease_expires_at = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND analysis_attempt_id = ? AND current_step = 'ANALYZING'
                  AND analysis_lease_expires_at > CURRENT_TIMESTAMP
                """, succeeded ? "QUESTION_SELECT" : "DOC_UPLOAD", reviewId, attempt) == 1;
    }

    private int recoverExpired() {
        return jdbc.update("""
                UPDATE reviews SET current_step = 'DOC_UPLOAD', analysis_attempt_id = NULL,
                    analysis_lease_expires_at = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE current_step = 'ANALYZING' AND analysis_lease_expires_at <= CURRENT_TIMESTAMP
                """);
    }

    private int recoverLegacy() {
        return jdbc.update("""
                UPDATE reviews SET current_step = 'DOC_UPLOAD', updated_at = CURRENT_TIMESTAMP
                WHERE current_step = 'ANALYZING' AND analysis_attempt_id IS NULL
                  AND updated_at < CURRENT_TIMESTAMP - INTERVAL '5' MINUTE
                """);
    }
}
