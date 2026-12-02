-- 09 수정 제안 생성 작업 (이슈 #114). 문서 분석 작업(review_analysis_jobs, #108)과 같은 상태·발행 칸에 실행 lease 를 작업 행에 둔다.
-- 문항(실험 x 질문)마다 작업 행은 하나: 새로 만들 때 끝난(SUCCEEDED/FAILED) 행을 지우고 넣는다. 진행 중이면 그 작업을 돌려준다
CREATE TABLE revision_suggestion_jobs (
    id UUID PRIMARY KEY,
    experiment_id BIGINT NOT NULL REFERENCES experiments(id) ON DELETE CASCADE,
    question_id BIGINT NOT NULL REFERENCES questions(id) ON DELETE CASCADE,
    member_id BIGINT NOT NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('PENDING', 'QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    run_attempt UUID,
    run_count INTEGER NOT NULL DEFAULT 0,
    lease_expires_at TIMESTAMPTZ,
    publish_token UUID,
    publish_count INTEGER NOT NULL DEFAULT 0,
    dispatch_after TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    failure_code VARCHAR(50),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (experiment_id, question_id)
);

CREATE INDEX idx_revision_suggestion_jobs_dispatch ON revision_suggestion_jobs (state, dispatch_after);
