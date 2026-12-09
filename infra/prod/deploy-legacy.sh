#!/usr/bin/env bash
# [되돌리기용] 블루그린 이전의 한 컨테이너(api-spring) 교체 배포 (이슈 #245 에서 deploy.sh 를 옮겨 보존).
# 보통 배포는 infra/prod/deploy.sh(블루그린). CD 를 손으로 돌릴 때 strategy=legacy 를 고르면 이 스크립트가 돈다.
# 블루그린 색(api-blue·api-green)이 떠 있으면 먼저 멈춘다 (8080 을 같이 쓸 수 없음). 멈추는 동안·새 컨테이너가 뜨기 전에는 요청을 받지 못한다.
# 손으로 실행할 때 (서버, /opt/sona 에서):
#   sudo bash infra/prod/deploy-legacy.sh <이미지 태그>
# 하는 일: ECR 로그인 → 새 이미지 받기 → compose 재시작(모니터링 alloy 포함) → /actuator/health 가 UP 될 때까지 확인
#   성공하면 sona-api 이미지는 지금 것 + 직전 2개만 남기고 정리한다
#   실패하면 로그를 남기고 배포 전 이미지로 롤백한다 (롤백이 성공해도 exit 1 → CD 는 실패로 표시)
set -euo pipefail
export PATH="$PATH:/snap/bin"   # Ubuntu 에서 snap 으로 설치한 aws CLI 경로

TAG="${1:?이미지 태그를 넘겨주세요 (예: git 커밋 SHA)}"
REGION="ap-northeast-2"
COMPOSE="infra/prod/docker-compose.legacy.yml"
BLUE_GREEN_COMPOSE="infra/prod/docker-compose.yml"   # 블루그린 색을 멈출 때만 쓴다
KEEP_PREVIOUS=2   # 배포 성공 시 지금 이미지 말고 더 남겨 둘 sona-api 이미지 수 (롤백용)

cd /opt/sona

# 계정 ID는 코드에 적지 않고 서버의 IAM 역할에서 알아낸다
ACCOUNT_ID="$(aws sts get-caller-identity --query Account --output text)"
REGISTRY="${ACCOUNT_ID}.dkr.ecr.${REGION}.amazonaws.com"
REPO="${REGISTRY}/sona-api"

aws ecr get-login-password --region "$REGION" | docker login --username AWS --password-stdin "$REGISTRY" > /dev/null

export APP_IMAGE="${REPO}:${TAG}"
# RabbitMQ 컨테이너 비밀번호. 앱도 Parameter Store 에서 같은 값을 읽는다. 파일로 저장하지 않는다.
RABBITMQ_PASSWORD="$(aws ssm get-parameter --region "$REGION" \
  --name /sona/prd/spring.rabbitmq.password --with-decryption \
  --query Parameter.Value --output text)"
export RABBITMQ_PASSWORD

# 모니터링(Grafana Alloy) 접속 정보 5개 → MONITORING_PROMETHEUS_URL 등 환경변수. 값은 출력하지 않는다.
# 없거나 못 읽어도 앱 배포는 계속한다 (Alloy 만 전송 오류). get-parameters 는 없는 이름이 있어도 실패로 끝나지 않는다
MONITORING_COUNT=0
while IFS=$'\t' read -r name value; do
  [ -n "$name" ] || continue
  key="MONITORING_$(echo "${name##*/monitoring.}" | tr 'a-z-' 'A-Z_')"   # monitoring.loki-url → MONITORING_LOKI_URL
  export "$key=$value"
  MONITORING_COUNT=$((MONITORING_COUNT + 1))
done < <(aws ssm get-parameters --region "$REGION" --with-decryption \
  --names /sona/prd/monitoring.prometheus-url /sona/prd/monitoring.prometheus-user \
  /sona/prd/monitoring.loki-url /sona/prd/monitoring.loki-user /sona/prd/monitoring.token \
  --query "Parameters[].[Name,Value]" --output text || true)
echo "모니터링 설정: ${MONITORING_COUNT}/5 개 읽음"

# health 가 UP 될 때까지 최대 3분 동안 5초마다 확인
wait_healthy() {
  for _ in $(seq 1 36); do
    if curl -fsS localhost:8080/actuator/health 2> /dev/null | grep -q '"UP"'; then
      return 0
    fi
    sleep 5
  done
  return 1
}

# sona-api 이미지는 지금 쓰는 것 + 직전 KEEP_PREVIOUS 개만 남기고 지운다.
# image prune 은 태그 없는 이미지만 지워서, 태그(커밋 SHA)가 붙은 옛 이미지는 배포마다 쌓인다.
# docker image ls 는 만든 시각이 최근인 것부터 보여 준다 (CD 가 배포마다 새로 빌드하므로 배포 순서와 같다)
cleanup_old_images() {
  local kept=0 ref
  docker image ls "$REPO" --format '{{.Repository}}:{{.Tag}}' | while read -r ref; do
    case "$ref" in
      *:"<none>") continue ;;               # 태그 없는 것은 아래 prune 이 지운다
      "$APP_IMAGE") continue ;;             # 지금 쓰는 이미지
    esac
    if [ "$kept" -lt "$KEEP_PREVIOUS" ]; then
      kept=$((kept + 1))
      continue
    fi
    echo "옛 이미지 삭제: ${ref}"
    docker image rm "$ref" > /dev/null || echo "삭제 실패(건너뜀): ${ref}"
  done
  docker image prune -f > /dev/null
}

# 롤백용: 지금 돌고 있는 앱 이미지를 기억해 둔다 (처음 배포면 비어 있음)
PREV_IMAGE=""
PREV_ID="$(docker compose -f "$COMPOSE" ps -q api-spring 2> /dev/null || true)"
if [ -n "$PREV_ID" ]; then
  PREV_IMAGE="$(docker inspect --format '{{.Config.Image}}' "$PREV_ID" 2> /dev/null || true)"
fi
echo "현재 이미지: ${PREV_IMAGE:-없음 (처음 배포)}"

echo "배포 시작: ${APP_IMAGE}"
docker compose -f "$COMPOSE" pull api-spring
# 앱(+ 의존하는 rabbitmq·redis)을 먼저 올린다. 모니터링(alloy)은 따로 올려서, 실패해도 health 확인·롤백까지 그대로 진행한다
# 옛 컨테이너가 돌던 실험을 끝낼 때까지 최대 11분(stop_grace_period) 기다린 뒤 새 컨테이너가 뜬다 (이슈 #188)
echo "옛 컨테이너 종료 대기 시작 (돌던 실험이 있으면 최대 11분): $(date -u +%H:%M:%S)"
# 블루그린에서 되돌아온 경우: 떠 있는 색을 먼저 멈춘다 (stop_grace_period 11분, Drain). 이 compose 프로젝트(sona-prd)는 같다
for color in api-blue api-green; do
  if [ -n "$(docker compose -f "$BLUE_GREEN_COMPOSE" ps -q --status running "$color" 2> /dev/null || true)" ]; then
    echo "블루그린 ${color} 멈춤"
    docker compose -f "$BLUE_GREEN_COMPOSE" stop "$color"
  fi
done
docker compose -f "$COMPOSE" up -d api-spring
echo "새 컨테이너 시작: $(date -u +%H:%M:%S)"
# --force-recreate: 마운트한 설정 파일(alloy/config.alloy)이 바뀌어도 반영되게
docker compose -f "$COMPOSE" up -d --force-recreate alloy > /dev/null \
  || echo "경고: alloy 시작 실패 (앱 배포는 계속). docker compose -f $COMPOSE logs alloy 로 확인"

if wait_healthy; then
  echo "배포 성공: ${APP_IMAGE}"
  cleanup_old_images
  exit 0
fi

echo "배포 실패: 3분 안에 UP 이 되지 않음. 최근 로그:"
docker compose -f "$COMPOSE" logs --tail 100 api-spring

if [ -z "$PREV_IMAGE" ]; then
  echo "롤백 안 함: 처음 배포라 되돌릴 이미지가 없음"
  exit 1
fi
if [ "$PREV_IMAGE" = "$APP_IMAGE" ]; then
  echo "롤백 안 함: 배포 전과 같은 이미지라 되돌려도 같음"
  exit 1
fi

# 롤백. 성공해도 아무것도 지우지 않고, 배포는 실패로 끝낸다
echo "롤백 시작: ${PREV_IMAGE}"
export APP_IMAGE="$PREV_IMAGE"
docker compose -f "$COMPOSE" up -d api-spring
if wait_healthy; then
  echo "롤백 성공: ${PREV_IMAGE} 로 되돌림. 배포는 실패로 표시한다"
else
  echo "롤백 실패: ${PREV_IMAGE} 도 UP 이 되지 않음. 최근 로그:"
  docker compose -f "$COMPOSE" logs --tail 100 api-spring
fi
exit 1
