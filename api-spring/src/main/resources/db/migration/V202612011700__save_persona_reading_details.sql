-- 분석 리포트 1단계 (이슈 #50): 실험 중 계산만 하고 버리던 페르소나 읽기 결과를 저장한다.
-- 모두 nullable: 이 파일 이전에 끝난 실험은 값이 비어 있고, 리포트는 '알 수 없음'으로 보여 준다.

-- 페르소나 한 명이 설명서를 어떻게 읽었나
ALTER TABLE reading_memos ADD COLUMN read_count          INT;   -- 실제로 읽은 문장 수
ALTER TABLE reading_memos ADD COLUMN total_sentences     INT;   -- 설명서 전체 문장 수
ALTER TABLE reading_memos ADD COLUMN memo_budget         INT;   -- 메모 글자 수 한도 (기억할 수 있는 양)
ALTER TABLE reading_memos ADD COLUMN missed_question_ids TEXT;  -- 통째로 놓친 내용의 질문 id, 쉼표로 구분 (예: '12,15')
ALTER TABLE reading_memos ADD COLUMN masked_terms        TEXT;  -- 어려워서 □□ 로 가려진 용어, 줄바꿈으로 구분

-- 질문의 정답 근거 문장(핵심 문구가 나오는 문장)을 하나라도 읽었나. 핵심 문구가 없는 질문이면 null
ALTER TABLE experiment_responses ADD COLUMN evidence_seen BOOLEAN;
