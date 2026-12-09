#!/usr/bin/env bash
# 운영 서버(앱 EC2) 블루그린 배포 스크립트 (이슈 #245). GitHub Actions(cd.yml)가 SSM으로 실행한다.
# 손으로 실행할 때 (서버, /opt/sona 에서):
#   sudo bash infra/prod/deploy.sh <이미지 태그>
# 하는 일:
#   1. 지금 떠 있는 색을 찾는다 (api-blue: 호스트 8080, api-green: 8081). 블루그린 이전 컨테이너(api-spring)가 8080 을 잡고 있으면 green
#   2. 반대 색에 새 이미지를 띄우고 /actuator/health/readiness 가 200 이 될 때까지 기다린다 (최대 3분)
#      - 실패: 새 색만 내리고 실패로 끝낸다. 옛 색은 그대로 요청을 받는다 (롤백할 것이 없음)
#   3. 성공: ALB 가 새 색을 healthy 로 볼 때까지 ALB_SETTLE_SECONDS(기본 30초) 기다린 뒤 옛 색을 멈춘다.
#      SIGTERM 첫 순간 readiness 가 DOWN 이 되어 ALB 가 새 색으로만 보내고, 옛 색은 돌던 실험(Drain, 최대 10분)과
#      readiness 지연(30초)이 끝날 때까지 받은 요청을 처리한 뒤 꺼진다 (stop_grace_period 11분)
#   4. 블루그린 이전 컨테이너(api-spring)가 남아 있으면 정리하고, sona-api 이미지는 지금 것 + 직전 2개만 남긴다
# 되돌리기: CD 를 strategy=legacy 로 돌리면 deploy-legacy.sh(한 컨테이너 교체)를 쓴다
set -euo pipefail
export PATH="$PATH:/snap/bin"   # Ubuntu 에서 snap 으로 설치한 aws CLI 경로

TAG="${1:?이미지 태그를 넘겨주세요 (예: git 커밋 SHA)}"
REGION="ap-northeast-2"
COMPOSE="infra/prod/docker-compose.yml"
LEGACY_COMPOSE="infra/prod/docker-compose.legacy.yml"   # 블루그린 이전 컨테이너(api-spring)를 정리할 때만
KEEP_PREVIOUS=2   # 배포 성공 시 지금 이미지 말고 더 남겨 둘 sona-api 이미지 수
# 새 색 readiness 200 뒤 옛 색을 멈추기 전에 기다리는 초. ALB 헬스체크 간격 × 정상 횟수(10초 × 2)보다 길게
ALB_SETTLE_SECONDS="${ALB_SETTLE_SECONDS:-30}"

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

port_of() {
  case "$1" in
    api-blue) echo 8080 ;;
    api-green) echo 8081 ;;
  esac
}

# compose 서비스가 지금 돌고 있나 (컨테이너가 있어도 멈춰 있으면 아님)
running() {
  local file="$1" service="$2"
  [ -n "$(docker compose -f "$file" ps -q --status running "$service" 2> /dev/null || true)" ]
}

# readiness 가 200 이 될 때까지 최대 3분 동안 5초마다 확인
wait_ready() {
  local port="$1"
  for _ in $(seq 1 36); do
    if curl -fsS -o /dev/null "localhost:${port}/actuator/health/readiness" 2> /dev/null; then
      return 0
    fi
    sleep 5
  done
  return 1
}

# sona-api 이미지는 지금 쓰는 것 + 직전 KEEP_PREVIOUS 개만 남기고 지운다.
# image prune 은 태그 없는 이미지만 지워서, 태그(커밋 SHA)가 붙은 옛 이미지는 배포마다 쌓인다.
# docker image ls 는 만든 시각이 최근인 것부터 보여 준다 (CD 가 배포마다 새로 빌드하므로 배포 순서와 같다)
# 멈춘 옛 색 컨테이너가 쓰는 이미지는 지워지지 않는다 (삭제 실패로 건너뜀)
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

# ---------- 1. 지금 색 ----------
LEGACY_RUNNING=false
if running "$LEGACY_COMPOSE" api-spring; then
  LEGACY_RUNNING=true
fi
BLUE_RUNNING=false
GREEN_RUNNING=false
running "$COMPOSE" api-blue && BLUE_RUNNING=true
running "$COMPOSE" api-green && GREEN_RUNNING=true

if [ "$BLUE_RUNNING" = true ] && [ "$GREEN_RUNNING" = true ]; then
  # 지난 배포가 중간에 끊긴 경우. 어느 쪽이 요청을 받는지 모르므로 손으로 한 색을 멈춘 뒤 다시 배포한다
  echo "배포 중단: api-blue 와 api-green 이 둘 다 떠 있음. 한 색을 멈춘 뒤 다시 배포하세요"
  echo "  예) docker compose -f $COMPOSE stop api-blue   (APP_IMAGE·RABBITMQ_PASSWORD 환경변수 필요)"
  exit 1
fi

if [ "$LEGACY_RUNNING" = true ]; then
  OLD="api-spring"   # 블루그린 첫 배포: 8080 을 잡은 옛 컨테이너 → green(8081) 부터
  NEW="api-green"
elif [ "$BLUE_RUNNING" = true ]; then
  OLD="api-blue"
  NEW="api-green"
elif [ "$GREEN_RUNNING" = true ]; then
  OLD="api-green"
  NEW="api-blue"
else
  OLD=""             # 아무것도 안 떠 있음 (처음이거나 모두 멈춘 상태)
  NEW="api-blue"
fi
NEW_PORT="$(port_of "$NEW")"
echo "지금 색: ${OLD:-없음} → 새 색: ${NEW} (포트 ${NEW_PORT})"
echo "배포 시작: ${APP_IMAGE}"

# ---------- 2. 새 색 띄우기 ----------
docker compose -f "$COMPOSE" pull "$NEW"
# rabbitmq·redis 를 먼저 올리고(이미 떠 있으면 그대로), 새 색은 --no-deps 로 그 색만 만든다 (옛 색은 건드리지 않음)
docker compose -f "$COMPOSE" up -d rabbitmq redis
docker compose -f "$COMPOSE" up -d --no-deps --force-recreate "$NEW"
echo "새 색 시작: $(date -u +%H:%M:%S)"

if ! wait_ready "$NEW_PORT"; then
  echo "배포 실패: ${NEW} 가 3분 안에 readiness 200 이 되지 않음. 최근 로그:"
  docker compose -f "$COMPOSE" logs --tail 100 "$NEW" || true
  # 새 색만 내린다. 옛 색은 계속 요청을 받으므로 되돌릴 것이 없다
  docker compose -f "$COMPOSE" stop "$NEW" || true
  echo "새 색(${NEW})을 내렸음. 옛 색(${OLD:-없음})은 그대로. 배포는 실패로 표시한다"
  exit 1
fi
echo "새 색 준비됨 (readiness UP): $(date -u +%H:%M:%S)"

# --force-recreate: 마운트한 설정 파일(alloy/config.alloy)이 바뀌어도 반영되게
docker compose -f "$COMPOSE" up -d --no-deps --force-recreate alloy > /dev/null \
  || echo "경고: alloy 시작 실패 (앱 배포는 계속). docker compose -f $COMPOSE logs alloy 로 확인"

# ---------- 3. 옛 색 멈추기 ----------
# SIGTERM → readiness DOWN(ALB 가 새 색으로만 보냄) → Drain(돌던 실험, 최대 10분)·readiness 지연(30초) → 종료. 최대 11분
if [ -n "$OLD" ]; then
  # ALB 가 새 색을 healthy 로 보기까지(간격 10초 × 정상 2번 = 20초) 기다린다. 그 전에 옛 색을 멈추면 healthy 대상이 없는 틈이 생긴다.
  # 특히 블루그린 첫 배포의 옛 api-spring 은 ReadinessDelay 가 없어 SIGTERM 뒤 바로 포트를 닫는다
  echo "ALB 가 새 색을 healthy 로 볼 때까지 ${ALB_SETTLE_SECONDS}초 대기: $(date -u +%H:%M:%S)"
  sleep "$ALB_SETTLE_SECONDS"
  echo "옛 색(${OLD}) 종료 시작 (돌던 실험이 있으면 최대 11분): $(date -u +%H:%M:%S)"
  if [ "$OLD" = "api-spring" ]; then
    docker compose -f "$LEGACY_COMPOSE" stop api-spring
  else
    docker compose -f "$COMPOSE" stop "$OLD"
  fi
  echo "옛 색(${OLD}) 종료 끝: $(date -u +%H:%M:%S)"
fi

# ---------- 4. 정리 ----------
# 블루그린 이전 컨테이너가 (멈춘 채라도) 남아 있으면 지운다. 다음 배포부터는 blue·green 만 쓴다
if [ -n "$(docker compose -f "$LEGACY_COMPOSE" ps -aq api-spring 2> /dev/null || true)" ]; then
  echo "블루그린 이전 컨테이너(api-spring) 정리"
  docker compose -f "$LEGACY_COMPOSE" rm -f -s api-spring > /dev/null || echo "경고: api-spring 정리 실패 (다음 배포 때 다시 시도)"
fi

echo "배포 성공: ${APP_IMAGE} (${NEW}, 포트 ${NEW_PORT})"
cleanup_old_images
exit 0
