-- 테스트 계정 (local·prod 프로필에서만 적용. test 프로필·mock 프로필에는 넣지 않는다)
-- 사번 규칙(프론트 로그인 규칙): 8자리 숫자 = 성별(3 남, 4 여) + 입사년도 끝 2자리 + 0 + 랜덤 4자리, 8자리 합이 20
-- 비밀번호 규칙: 8자 이상, 영문 대문자·소문자·숫자·특수문자(@ 또는 !) 각 1개 이상
-- 비밀번호는 계정마다 다른 랜덤 16자를 BCryptPasswordEncoder 로 해시한 값만 둔다. 평문은 이 저장소에 두지 않는다 (담당자에게 문의)
-- Flyway 반복 마이그레이션(R__): 파일 내용이 바뀌면 다시 실행된다. 몇 번을 다시 실행해도 결과가 같다
--   1) 예전 사번(EMP...) 계정이 있으면 사번만 새 사번으로 바꾼다 (id 가 그대로라 검수 등 연결된 데이터가 보존된다)
--   2) 계정을 넣고, 이미 있으면 비밀번호를 이 파일 값으로 맞춘다

UPDATE members m SET employee_number = v.new_no
FROM (VALUES
    ('EMP001', '32202326'),
    ('EMP002', '42108203'),
    ('EMP101', '31607300'),
    ('EMP102', '41900330'),
    ('EMP103', '32303504'),
    ('EMP104', '42001472'),
    ('EMP105', '31603016')
) AS v (old_no, new_no)
WHERE m.employee_number = v.old_no
  AND NOT EXISTS (SELECT 1 FROM members x WHERE x.employee_number = v.new_no);

INSERT INTO members (employee_number, name, password_hash) VALUES
('32202326', '홍길동',   '{bcrypt}$2a$10$WaJEJ4FUbxaQf5/VIGTwYOkr1Df9yHrB7e7hmzo0B6xiVpFcwHNn.'),  -- 데모·공용
('42108203', '김테스트', '{bcrypt}$2a$10$RC9U2AvR5osSMltqP4fb4eE0C8d.U1gUS6PhC0TK7n4ZWg.G.All2'),  -- 권한 테스트용
('31607300', '팀원1',    '{bcrypt}$2a$10$VrMVyaJap8qXkoTOut7iHei0cBBRfsrBlQ.rixl1ETbeFkWcufMde'),
('41900330', '팀원2',    '{bcrypt}$2a$10$95fTTqJWncQWYva5dJQuOeU/Jx3rOnZcXWR.V9PLp7Z47WfPokERy'),
('32303504', '팀원3',    '{bcrypt}$2a$10$/F5X70u72VJth3uHqjiGN.9Mc.akjkPfoxpt5EL1zGrIMg9F2MrD.'),
('42001472', '팀원4',    '{bcrypt}$2a$10$jTvF1KkDBKXGoXvZkl2jHe2AHvATRBCw2JmiVr5qELIUxv5ZFDvci'),
('31603016', '팀원5',    '{bcrypt}$2a$10$i//4HIzbvsBrp6iIENth4u39.SocOWYfvq7.zKfUxPd0TbdRYk3ne')
ON CONFLICT (employee_number) DO UPDATE SET password_hash = EXCLUDED.password_hash;
