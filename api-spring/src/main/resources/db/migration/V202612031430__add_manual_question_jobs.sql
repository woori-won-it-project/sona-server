CREATE TABLE manual_question_jobs (
    id UUID PRIMARY KEY,
    review_id BIGINT NOT NULL REFERENCES reviews(id) ON DELETE CASCADE,
    member_id BIGINT NOT NULL,
    target_question_id BIGINT,
    question_text TEXT NOT NULL,
    review_updated_at TIMESTAMP NOT NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('PENDING', 'QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    dispatch_after TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    publish_token UUID,
    publish_count INTEGER NOT NULL DEFAULT 0,
    run_attempt UUID,
    run_count INTEGER NOT NULL DEFAULT 0,
    lease_expires_at TIMESTAMP WITH TIME ZONE,
    result_question_id BIGINT,
    failure_code VARCHAR(64),
    failure_details TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_manual_question_jobs_dispatch ON manual_question_jobs (state, dispatch_after);
CREATE INDEX idx_manual_question_jobs_review ON manual_question_jobs (review_id, state);
