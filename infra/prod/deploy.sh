#!/usr/bin/env bash
# 운영 서버(앱 EC2) 배포 스크립트. GitHub Actions(cd.yml)가 SSM으로 실행한다.
# 손으로 실행할 때 (서버, /opt/sona 에서):
#   sudo bash infra/prod/deploy.sh <이미지 태그>
# 하는 일: ECR 로그인 → 새 이미지 받기 → compose 재시작 → /actuator/health 가 UP 될 때까지 확인
set -euo pipefail
export PATH="$PATH:/snap/bin"   # Ubuntu 에서 snap 으로 설치한 aws CLI 경로

TAG="${1:?이미지 태그를 넘겨주세요 (예: git 커밋 SHA)}"
REGION="ap-northeast-2"
COMPOSE="infra/prod/docker-compose.yml"

cd /opt/sona

# 계정 ID는 코드에 적지 않고 서버의 IAM 역할에서 알아낸다
ACCOUNT_ID="$(aws sts get-caller-identity --query Account --output text)"
REGISTRY="${ACCOUNT_ID}.dkr.ecr.${REGION}.amazonaws.com"

aws ecr get-login-password --region "$REGION" | docker login --username AWS --password-stdin "$REGISTRY" > /dev/null

export APP_IMAGE="${REGISTRY}/sona-api:${TAG}"
# RabbitMQ 컨테이너 비밀번호. 앱도 Parameter Store 에서 같은 값을 읽는다. 파일로 저장하지 않는다.
RABBITMQ_PASSWORD="$(aws ssm get-parameter --region "$REGION" \
  --name /sona/prd/spring.rabbitmq.password --with-decryption \
  --query Parameter.Value --output text)"
export RABBITMQ_PASSWORD

echo "배포 시작: ${APP_IMAGE}"
docker compose -f "$COMPOSE" pull api-spring
docker compose -f "$COMPOSE" up -d

# 최대 3분 동안 5초마다 상태 확인
for _ in $(seq 1 36); do
  if curl -fsS localhost:8080/actuator/health 2> /dev/null | grep -q '"UP"'; then
    echo "배포 성공: ${APP_IMAGE}"
    docker image prune -f > /dev/null   # 안 쓰는 옛 이미지 정리 (디스크 절약)
    exit 0
  fi
  sleep 5
done

echo "배포 실패: 3분 안에 UP 이 되지 않음. 최근 로그:"
docker compose -f "$COMPOSE" logs --tail 100 api-spring
exit 1
