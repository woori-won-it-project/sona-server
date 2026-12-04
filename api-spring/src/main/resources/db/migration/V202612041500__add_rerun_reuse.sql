-- 재실험에서 바뀌지 않은 부분은 첫 실험 결과를 그대로 다시 쓴다 (AI 가 매번 조금씩 달리 써서 점수가 흔들리지 않게)

-- 그 실험에서 □□ 로 가릴 어려운 용어 목록 (줄바꿈 구분). 재실험은 첫 실험 목록을 그대로 쓴다
ALTER TABLE experiments
    ADD COLUMN hard_terms TEXT;

-- 페르소나가 구간마다 읽은 글과 그 구간 메모 (상 4 · 중 3 · 하 1 구간).
-- 재실험에서 같은 사람이 같은 글을 같은 한도로 읽은 구간은 AI 를 다시 부르지 않고 이 메모를 쓴다
CREATE TABLE reading_memo_parts
(
    id                BIGSERIAL PRIMARY KEY,
    experiment_id     BIGINT    NOT NULL REFERENCES experiments (id) ON DELETE CASCADE,
    review_persona_id BIGINT    NOT NULL REFERENCES review_personas (id) ON DELETE CASCADE,
    part_index        INTEGER   NOT NULL,
    seen_text         TEXT      NOT NULL,
    memo_budget       INTEGER   NOT NULL,
    memo_lines        TEXT      NOT NULL,
    first_impression  TEXT,
    created_at        TIMESTAMP NOT NULL DEFAULT now(),
    UNIQUE (experiment_id, review_persona_id, part_index)
);
