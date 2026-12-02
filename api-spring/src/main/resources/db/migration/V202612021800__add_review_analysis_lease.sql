ALTER TABLE reviews
    ADD COLUMN analysis_attempt_id UUID,
    ADD COLUMN analysis_lease_expires_at TIMESTAMPTZ;

CREATE INDEX idx_reviews_expired_analysis
    ON reviews (analysis_lease_expires_at)
    WHERE current_step = 'ANALYZING';
