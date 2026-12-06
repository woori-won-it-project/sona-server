-- 페르소나 패널의 30대·50대 추가 (이슈 #195 후속)
-- #195 에서 30대·50대를 4명씩 만든 뒤, 20대 9명을 30~33세로, 40대 9명을 50~53세로 더 바꿔 20대 14/30대 13, 40대 14/50대 13 으로 맞춘다
-- 바꾸는 것: age, description 의 'N세', prompt 의 나이 표현만. age_group·금융지식·fin_score·diligence 등 계산 값은 그대로
-- 이름 + 기존 나이 + 직업 + age_group 으로 한 행만 맞춘다. 이미 바뀐 행은 age 가 달라 다시 걸리지 않는다 (두 번 실행해도 같음)
-- 패널이 없는 DB(테스트 등)에서는 0행이 바뀌고 끝난다

-- 20대 → 30대 ----------------------------------------------------------------------
UPDATE personas
SET age = 33,
    description = REPLACE(description, '29세', '33세'),
    prompt = REPLACE(prompt, '29세 여성', '33세 여성')
WHERE name = '박채미' AND age = 29 AND occupation = '음료 서비스 종사원' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 31,
    description = REPLACE(description, '27세', '31세'),
    prompt = REPLACE(prompt, '27세 직장인', '31세 직장인')
WHERE name = '송지은' AND age = 27 AND occupation = '한식 조리사' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 31,
    description = REPLACE(description, '27세', '31세'),
    prompt = REPLACE(prompt, '27세 청년', '31세 청년')
WHERE name = '이동규' AND age = 27 AND occupation = '건물 경비원' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 32,
    description = REPLACE(description, '28세', '32세'),
    prompt = REPLACE(prompt, '20대 후반의 여성', '30대 초반의 여성')
WHERE name = '최은비' AND age = 28 AND occupation = '무직' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 31,
    description = REPLACE(description, '27세', '31세'),
    prompt = REPLACE(prompt, '20대 후반의 남성', '30대 초반의 남성')
WHERE name = '김연수' AND age = 27 AND occupation = '전직 국가행정 사무원, 현재 구직중' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 33,
    description = REPLACE(description, '29세', '33세'),
    prompt = REPLACE(prompt, '29세의 전업주부', '33세의 전업주부')
WHERE name = '박설' AND age = 29 AND occupation = '무직' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 33,
    description = REPLACE(description, '29세', '33세'),
    prompt = REPLACE(prompt, '20대 후반의 에듀테크 개발자', '30대 초반의 에듀테크 개발자')
WHERE name = '노예원' AND age = 29 AND occupation = '범용 소프트웨어 프로그래머' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 31,
    description = REPLACE(description, '27세', '31세'),
    prompt = REPLACE(prompt, '27세의 젊은 엄마', '31세의 젊은 엄마')
WHERE name = '문다경' AND age = 27 AND occupation = '도배공' AND age_group = 'TWENTIES';

UPDATE personas
SET age = 32,
    description = REPLACE(description, '28세', '32세'),
    prompt = REPLACE(prompt, '20대 워킹맘', '30대 워킹맘')
WHERE name = '양소현' AND age = 28 AND occupation = '산업 안전원' AND age_group = 'TWENTIES';

-- 40대 → 50대 ----------------------------------------------------------------------
UPDATE personas
SET age = 51,
    description = REPLACE(description, '47세', '51세'),
    prompt = REPLACE(prompt, '47세 미혼 여성', '51세 미혼 여성')
WHERE name = '박자영' AND age = 47 AND occupation = '무직' AND age_group = 'FORTIES';

UPDATE personas
SET age = 51,
    description = REPLACE(description, '47세', '51세'),
    prompt = REPLACE(prompt, '40대 여성', '50대 여성')
WHERE name = '최은희' AND age = 47 AND occupation = '유치원 교사' AND age_group = 'FORTIES';

UPDATE personas
SET age = 50,
    description = REPLACE(description, '45세', '50세')
WHERE name = '윤한진' AND age = 45 AND occupation = '경량 철골공' AND age_group = 'FORTIES';

UPDATE personas
SET age = 50,
    description = REPLACE(description, '44세', '50세'),
    prompt = REPLACE(prompt, '40대 미혼 여성', '50대 미혼 여성')
WHERE name = '이현정' AND age = 44 AND occupation = '체육 및 그 외 분야 교수' AND age_group = 'FORTIES';

UPDATE personas
SET age = 52,
    description = REPLACE(description, '48세', '52세'),
    prompt = REPLACE(prompt, '40대 중반의 남성', '50대 초반의 남성')
WHERE name = '송희도' AND age = 48 AND occupation = '그 외 금속·재료 공학 기술자 및 연구원' AND age_group = 'FORTIES';

UPDATE personas
SET age = 50,
    description = REPLACE(description, '46세', '50세'),
    prompt = REPLACE(prompt, '46세 남성', '50세 남성')
WHERE name = '진상희' AND age = 46 AND occupation = '사무 보조원' AND age_group = 'FORTIES';

UPDATE personas
SET age = 53,
    description = REPLACE(description, '49세', '53세'),
    prompt = REPLACE(prompt, '49세 전업주부', '53세 전업주부')
WHERE name = '박은정' AND age = 49 AND occupation = '무직' AND age_group = 'FORTIES';

UPDATE personas
SET age = 50,
    description = REPLACE(description, '44세', '50세')
WHERE name = '최이진' AND age = 44 AND occupation = '산업 안전원' AND age_group = 'FORTIES';

UPDATE personas
SET age = 51,
    description = REPLACE(description, '47세', '51세')
WHERE name = '류영란' AND age = 47 AND occupation = '중형 화물차 운전원' AND age_group = 'FORTIES';
