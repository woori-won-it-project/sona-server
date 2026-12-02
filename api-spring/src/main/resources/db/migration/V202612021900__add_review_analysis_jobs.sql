CREATE TABLE review_analysis_jobs (
    id UUID PRIMARY KEY,
    review_id BIGINT NOT NULL UNIQUE REFERENCES reviews(id) ON DELETE CASCADE,
    state VARCHAR(16) NOT NULL CHECK (state IN ('PENDING', 'QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    run_attempt UUID,
    run_count INTEGER NOT NULL DEFAULT 0,
    publish_token UUID,
    publish_count INTEGER NOT NULL DEFAULT 0,
    dispatch_after TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_review_analysis_jobs_dispatch ON review_analysis_jobs (state, dispatch_after);
