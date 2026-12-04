-- 테스트 계정 (local·prod 프로필에서만 적용. test 프로필·mock 프로필에는 넣지 않는다)
-- 사번 규칙(프론트 로그인 규칙): 8자리 숫자 = 성별(3 남, 4 여) + 입사년도 끝 2자리 + 0 + 랜덤 4자리, 8자리 합이 20
-- 비밀번호 규칙: 8자 이상, 영문 대문자·소문자·숫자·특수문자(@ 또는 !) 각 1개 이상
-- 비밀번호는 시연용 공통 규칙 비밀번호(담당자에게 문의)를 BCryptPasswordEncoder 로 해시한 값만 둔다. 평문은 이 저장소에 두지 않는다
-- 프로필 이미지(profile_image_key)는 문서 저장소 접두사(SONA_DOCUMENT_S3_PREFIX) 아래 상대 경로. 실제 S3 키 = 접두사 + 이 값
-- Flyway 반복 마이그레이션(R__): 파일 내용이 바뀌면 다시 실행된다. 몇 번을 다시 실행해도 결과가 같다
--   1) 예전 사번(EMP...) 계정이 있으면 사번만 새 사번으로 바꾼다 (id 가 그대로라 검수 등 연결된 데이터가 보존된다)
--   2) 계정을 넣고, 이미 있으면 이름·비밀번호·프로필 이미지를 이 파일 값으로 맞춘다 (사번 31607300~31603016 은 팀원1~5 → 실명)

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

INSERT INTO members (employee_number, name, password_hash, profile_image_key) VALUES
('32202326', '홍길동',   '{bcrypt}$2a$10$oi5I.8IEvk7T80WdKGUcC.NZvWnbaLGfevCJedCWsZjm7546/gh/a', 'profiles/profile-01.png'),  -- 데모·공용
('42108203', '김테스트', '{bcrypt}$2a$10$VJGK1mDHiY2zbvmLIfbRfeiNZpxlGNwq/2x5H8ucqEeWWGHVZu9JW', 'profiles/profile-02.png'),  -- 권한 테스트용
('31607300', '최민호',   '{bcrypt}$2a$10$LEL1bVsWyB1sweyUUrJw1.JGrs4iFY8p8bymQaUJvQ4PY/KMbyZku', 'profiles/profile-03.png'),
('41900330', '정유진',   '{bcrypt}$2a$10$Ajbx8tq1zNrhucxYS6sFtOmn67h5ol2G5Ho7U0g1PMHFOSibjI95O', 'profiles/profile-04.png'),
('32303504', '강도윤',   '{bcrypt}$2a$10$9YfTxmYYWc0l5hjtZVbxreDOpZTDkLMFC5bzH0yPWEhMM7nDGgs7q', 'profiles/profile-05.png'),
('42001472', '윤서연',   '{bcrypt}$2a$10$hh12uxcUHvfosyJQisgl4OM8d.N1u0AwD.H0mkGG2ASAwv5LSyyFC', 'profiles/profile-06.png'),
('31603016', '한지훈',   '{bcrypt}$2a$10$hV/p3Iov5E/lJVKE058CFuWz1gNxkNoNgRd86pHJXkVz9sOrrh0Uu', 'profiles/profile-07.png'),
('42104360', '송하린',   '{bcrypt}$2a$10$70.th50daqBGRblCsFXyIOYptF2O6hBBrQ/g5hKX8fe5Cdi/fGBwi', 'profiles/profile-08.png'),
('32001644', '권준혁',   '{bcrypt}$2a$10$uN1ngKxi5jq70xk5aJC4secfgJe/.FMdQMRGwXDkg0UNj2nRVkyEa', 'profiles/profile-09.png'),
('42301640', '문채원',   '{bcrypt}$2a$10$DZVZcnhZ3GgIHXKtT9WUl.6Yj2c9dzs.M1XJF9mbptJT6YfK2YCbe', 'profiles/profile-10.png'),
('31902500', '류현우',   '{bcrypt}$2a$10$15cqELfds3X9qCChapMlLeIOKY8FFPgvHAduDK4OhmEpOxNy3wNH2', 'profiles/profile-11.png'),
('42203117', '홍수아',   '{bcrypt}$2a$10$fa6AaC/SPGn61gJAadMw4uqCLMa4ZbuurGFjYjrS5GjD1OQPnJ.x2', 'profiles/profile-12.png'),
('32101517', '남궁민',   '{bcrypt}$2a$10$hezO2lyW8XmTqJMngcdfIelWjjuXL7zpr.7VcZ8ztffq1wb83ZW8O', 'profiles/profile-13.png'),
('41800133', '서다인',   '{bcrypt}$2a$10$TR7.1MLDlMOszkuww7JsQu6KNpuqSdtILAW9J1oemZderJll71jKe', 'profiles/profile-14.png'),
('30506204', '김영철',   '{bcrypt}$2a$10$2tKj5t7bTi9NlrxExB1Hz.CA/7lbKVjpPfU0E8QyWnzdMk5K92XUi', 'profiles/profile-15.png'),
('40802114', '이미숙',   '{bcrypt}$2a$10$mzzHlMnf5J8fKKvzgSA7xeHHMJavzlBKPTbKjo4gl2KUaCapI8fie', 'profiles/profile-16.png'),
('30605132', '박정훈',   '{bcrypt}$2a$10$g3ntymMdnujA92Pz.ZGGE..a8Ax9XNWLPVKEYTqocNH7IdfrqerU.', 'profiles/profile-17.png'),
('40902104', '최은영',   '{bcrypt}$2a$10$3.31c7seOwGL2pBoHzKHteUiveMMUGlCPOP5bxwML1q5GyprFvRO.', 'profiles/profile-18.png'),
('30402632', '정만수',   '{bcrypt}$2a$10$OoMRMpju2MfegxYvFU61leQYgEQq6v4yJYIVU.7BnKU3yC8Wgd55e', 'profiles/profile-19.png'),
('40702070', '한경희',   '{bcrypt}$2a$10$lpMN2co9XBARVLRSj2xAtOzXm/lKMe.71nu3zZk3aCSlzucUvDgDW', 'profiles/profile-20.png')
ON CONFLICT (employee_number) DO UPDATE SET
    name              = EXCLUDED.name,
    password_hash     = EXCLUDED.password_hash,
    profile_image_key = EXCLUDED.profile_image_key;
