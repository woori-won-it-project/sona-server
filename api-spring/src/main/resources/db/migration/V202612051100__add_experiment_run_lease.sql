-- 실험 실행 lease 와 발행 상태 (이슈 #187). 수정 제안 작업(revision_suggestion_jobs, #114)과 같은 칸을 실험 행에 둔다.
-- 컬럼 추가만 한다: 이 칸을 모르는 옛 코드가 함께 돌아도 깨지지 않게 (순차 배포 대비)
--   run_attempt      이번 실행 ID. 메시지를 받은 서버가 조건부 UPDATE 로 맡는다(claim). 저장·완료·실패는 이 값이 같을 때만
--   run_owner        실행 중인 서버 (SONA_INSTANCE_ID, 없으면 컨테이너 hostname)
--   run_count        실행을 맡은 횟수. lease 가 끝난 실험은 3번까지 다시 돌리고, 넘으면 FAILED
--   lease_expires_at 실행 중인 서버가 30초마다 2분씩 늘린다. 지나면 복구 작업이 다시 발행하거나 FAILED 로
--   publish_token / publish_count / dispatch_after  큐 발행 상태. 커밋 후 큐에 넣기 전에 서버가 꺼져도 다시 발행한다
ALTER TABLE experiments
    ADD COLUMN run_attempt UUID,
    ADD COLUMN run_owner VARCHAR(100),
    ADD COLUMN run_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN lease_expires_at TIMESTAMPTZ,
    ADD COLUMN publish_token UUID,
    ADD COLUMN publish_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN dispatch_after TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;

-- 이미 RUNNING 으로 남은 실험(배포·재시작으로 멈춘 것)은 다시 돌리지 않고 첫 복구 때 FAILED 로 정리한다.
-- 며칠 전에 멈춘 실험이 갑자기 다시 돌아 비용이 나가지 않게. 사용자는 "다시 실험하기"로 새로 시작한다
UPDATE experiments
SET run_attempt = gen_random_uuid(),
    run_owner = 'migration',
    run_count = 3,
    lease_expires_at = CURRENT_TIMESTAMP
WHERE status = 'RUNNING';

CREATE INDEX idx_experiments_running_lease ON experiments (status, lease_expires_at);
