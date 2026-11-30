-- 테스트 계정 (local·prod 프로필에서만 적용. test 프로필·mock 프로필에는 넣지 않는다)
-- 사번·이름은 mock/data.sql 과 같다. EMP001 홍길동 = 데모·공용, EMP002 김테스트 = 권한 테스트용, EMP101~105 = 팀원
-- 비밀번호는 계정마다 다른 랜덤 16자를 BCryptPasswordEncoder 로 해시한 값만 둔다. 평문은 이 저장소에 두지 않는다 (담당자에게 문의)
-- 이미 같은 사번이 있으면 건드리지 않는다. 비밀번호를 바꾸려면 이 파일이 아니라 DB 에서 직접 바꾼다
-- Flyway 반복 마이그레이션(R__): 파일 내용이 바뀌면 다시 실행된다
INSERT INTO members (employee_number, name, password_hash) VALUES
('EMP001', '홍길동',   '{bcrypt}$2a$10$0MhItiHmJMGJmryTxfAB8.xjtaaz8.9NmIdWHW5n5HOrQRoEkpR8W'),
('EMP002', '김테스트', '{bcrypt}$2a$10$OYdUx3r5utlHfQVOStJg.uqpkw6lmbZtkIXNaUe4xFb59t8oksD2i'),
('EMP101', '팀원1',    '{bcrypt}$2a$10$zTP69YW1qhmMPA6r6j0kheUOCI7MmprHzf.5ZUlAX.O3.Bt/.dpoS'),
('EMP102', '팀원2',    '{bcrypt}$2a$10$i5htocPQpZOaQRkzt5AfQ.b4WWWwhYn9olCoFa9vVw27A.hCtRWcy'),
('EMP103', '팀원3',    '{bcrypt}$2a$10$pLMaJiXK1JG0ENMmh2qwieIhHfNu0j97.3Q5xz6QSjha4Mvbg3Al6'),
('EMP104', '팀원4',    '{bcrypt}$2a$10$3xjgdvlqM1dg7CEexNYaVeIeVyzoZmNkhzL.a6V.5.SwbX5SuppuC'),
('EMP105', '팀원5',    '{bcrypt}$2a$10$XaIvojnH4YSfDUoTDldUxOVPpYVyEA83X9ULbz7NgI8VpVyEX0XBq')
ON CONFLICT (employee_number) DO NOTHING;
