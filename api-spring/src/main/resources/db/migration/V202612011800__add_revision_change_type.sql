-- 분석 리포트 2단계 (이슈 #56): AI 수정 제안에 '어떻게 고쳤나'를 저장한다.
-- 모두 nullable: 이 파일 이전에 만든 제안은 값이 비어 있다.

-- 수정 종류 (화면 라벨): WARNING_FIRST 경고 먼저 / UNHIDE 괄호 꺼내기 / SPLIT 문장 나누기 / PLAIN_TERM 용어 풀이 / REWORD 표현 다듬기
ALTER TABLE revision_suggestions ADD COLUMN change_type VARCHAR(30)
    CHECK (change_type IN ('WARNING_FIRST', 'UNHIDE', 'SPLIT', 'PLAIN_TERM', 'REWORD'));
-- 바꾼 점을 한 줄씩 (줄바꿈으로 구분). 예: '~되는 바' 법률 말투를 두 문장으로
ALTER TABLE revision_suggestions ADD COLUMN change_notes TEXT;
