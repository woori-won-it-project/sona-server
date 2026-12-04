-- 페르소나가 이 문항에 답할 때 본 메모 줄 번호 (1부터, 쉼표 구분). 리포트 메모에서 그 줄만 칠한다 (이슈 #175).
-- 숫자만 같은 다른 조항까지 칠하지 않도록, AI 가 답과 함께 근거로 쓴 줄을 직접 고른다. 이 칸이 생기기 전 응답은 null
ALTER TABLE experiment_responses
    ADD COLUMN memo_lines VARCHAR(100);
