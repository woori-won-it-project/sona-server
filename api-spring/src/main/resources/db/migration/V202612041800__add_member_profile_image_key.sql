-- 회원 프로필 이미지 (시연용). 문서 저장소(SONA_DOCUMENT_S3_BUCKET) 접두사(SONA_DOCUMENT_S3_PREFIX) 아래 상대 경로
-- 예: profiles/profile-01.png → 실제 S3 키는 {SONA_DOCUMENT_S3_PREFIX}profiles/profile-01.png. 없으면 기본 이미지
ALTER TABLE members ADD COLUMN profile_image_key VARCHAR(255);
