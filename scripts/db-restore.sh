#!/usr/bin/env bash
# Knowledge dump file -> Local DB (docker postgres)
#   Replaces only dispute_case, case_chunk, case_tag. Run the app once first so Flyway creates the tables.
#   In one transaction: DELETE the 3 tables, then load the dump (data only). If anything fails, nothing changes.
#   No TRUNCATE ... CASCADE / --clean: question_evidences must survive (its case_chunk_id just becomes NULL).
# Usage (repo root):
#   ./scripts/db-restore.sh                    # most recently modified dumps/*.dump
#   ./scripts/db-restore.sh dumps/my.dump      # given file
set -euo pipefail
export MSYS_NO_PATHCONV=1  # Git Bash(Windows)에서 /tmp 경로 변환 방지

ROOT="$(cd "$(dirname "$0")/.." && (pwd -W 2>/dev/null || pwd))"  # pwd -W: Git Bash에서 C:/... 형식
ENV_FILE="$ROOT/.env"
COMPOSE_FILE="$ROOT/infra/docker-compose.yml"
if [ $# -ge 1 ] && [ -n "$1" ]; then
  DUMP_FILE="$1"
else
  DUMP_FILE="$(ls -t "$ROOT"/dumps/*.dump 2>/dev/null | head -n1 || true)"
  [ -n "$DUMP_FILE" ] || { echo "No .dump file in $ROOT/dumps" >&2; exit 1; }
fi

[ -f "$ENV_FILE" ] || { echo ".env not found. Copy .env.example to .env first." >&2; exit 1; }
[ -f "$DUMP_FILE" ] || { echo "Dump file not found: $DUMP_FILE" >&2; exit 1; }
env_get() { grep -E "^\s*$1\s*=" "$ENV_FILE" | tail -n1 | cut -d= -f2- | tr -d '\r' | xargs; }
DB="$(env_get POSTGRES_DB)"; DB="${DB:-sona}"
USER_NAME="$(env_get POSTGRES_USER)"; USER_NAME="${USER_NAME:-sona}"

echo "Restoring $DUMP_FILE into database '$DB' (dispute_case, case_chunk, case_tag) ..."

CONTAINER="$(docker compose -f "$COMPOSE_FILE" --env-file "$ENV_FILE" ps -q postgres)"
[ -n "$CONTAINER" ] || { echo "postgres container is not running. Run docker compose up -d first." >&2; exit 1; }

docker cp "$DUMP_FILE" "$CONTAINER:/tmp/sona_knowledge.dump"
trap 'docker exec "$CONTAINER" rm -f /tmp/sona_knowledge.dump' EXIT
docker exec -e PGUSER="$USER_NAME" -e PGDATABASE="$DB" "$CONTAINER" sh -c '
  set -e
  psql -Atqc "SELECT to_regclass('"'"'public.dispute_case'"'"') IS NOT NULL" | grep -qx t \
    || { echo "dispute_case table not found. Run the app once (Flyway creates the tables), then restore." >&2; exit 1; }
  { echo "DELETE FROM case_tag; DELETE FROM case_chunk; DELETE FROM dispute_case;"
    pg_restore --data-only --no-owner -f - /tmp/sona_knowledge.dump
  } | psql -q -o /dev/null -v ON_ERROR_STOP=1 --single-transaction
'

echo "Restored $DUMP_FILE into database '$DB'."
