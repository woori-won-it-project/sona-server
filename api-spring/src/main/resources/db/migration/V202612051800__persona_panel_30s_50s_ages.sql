-- 페르소나 패널에 30대·50대 나이 표기 추가 (이슈 #195)
-- 고정 패널 81명에 30대·50대가 없어, 직장 경력이 있는 20대 4명을 30~35세로, 40대 4명을 50~55세로 바꾼다.
-- 바꾸는 것: age, description 의 'N세', prompt 의 나이 표현만. age_group·금융지식·fin_score·diligence 등 계산 값은 그대로
-- 이름 + 기존 나이 + 직업 + age_group 으로 한 행만 맞춘다. 이미 바뀐 행은 age 가 달라 다시 걸리지 않는다 (두 번 실행해도 같음)
-- 패널이 없는 DB(테스트 등)에서는 0행이 바뀌고 끝난다

-- 20대 → 30대 ----------------------------------------------------------------------
UPDATE personas
SET age = 32,
    description = REPLACE(description, '28세', '32세'),
    prompt = REPLACE(prompt, '20대 후반의 신중한 청년', '30대 초반의 신중한 청년')
WHERE name = '임승규' AND age = 28 AND occupation = '회계 사무원' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 33,
    description = REPLACE(description, '29세', '33세'),
    prompt = REPLACE(prompt, '20대 후반의 직장인', '30대 초반의 직장인')
WHERE name = '안성희' AND age = 29 AND occupation = '일반 비서' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 31,
    description = REPLACE(description, '28세', '31세')
WHERE name = '한의현' AND age = 28 AND occupation = '소방관' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 30,
    description = REPLACE(description, '26세', '30세')
WHERE name = '김다영' AND age = 26 AND occupation = '패스트푸드 준비원' AND age_group = 'TWENTIES';

-- 40대 → 50대 ----------------------------------------------------------------------
UPDATE personas
SET age = 52,
    description = REPLACE(description, '47세', '52세'),
    prompt = REPLACE(prompt, '정년을 꿈꾸는 47세 가장', '정년을 꿈꾸는 52세 가장')
WHERE name = '정경수' AND age = 47 AND occupation = '자재 관리 사무원' AND age_group = 'FORTIES';

UPDATE personas
SET age = 53,
    description = REPLACE(description, '49세', '53세'),
    prompt = REPLACE(prompt, '40대 후반의 남성', '50대 초반의 남성')
WHERE name = '이성훈' AND age = 49 AND occupation = '경영 기획 사무원' AND age_group = 'FORTIES';

UPDATE personas
SET age = 54,
    description = REPLACE(description, '45세', '54세'),
    prompt = REPLACE(prompt, '40대 여성', '50대 여성')
WHERE name = '이채원' AND age = 45 AND occupation = '기업 대표이사' AND age_group = 'FORTIES';

UPDATE personas
SET age = 51,
    description = REPLACE(description, '48세', '51세')
WHERE name = '신민아' AND age = 48 AND occupation = '투자 권유 대행인' AND age_group = 'FORTIES';
