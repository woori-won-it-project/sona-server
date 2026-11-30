# Knowledge dump file -> Local DB (docker postgres)
#   Replaces only dispute_case, case_chunk, case_tag. Run the app once first so Flyway creates the tables.
#   In one transaction: DELETE the 3 tables, then load the dump (data only). If anything fails, nothing changes.
#   No TRUNCATE ... CASCADE / --clean: question_evidences must survive (its case_chunk_id just becomes NULL).
# Usage (repo root):
#   .\scripts\db-restore.ps1                   # most recently modified dumps/*.dump
#   .\scripts\db-restore.ps1 dumps/my.dump     # given file
param([string]$DumpFile)
$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent $PSScriptRoot
$EnvFile = Join-Path $Root '.env'
$ComposeFile = Join-Path $Root 'infra/docker-compose.yml'
if (-not $DumpFile) {
    $Latest = Get-ChildItem -Path (Join-Path $Root 'dumps') -Filter '*.dump' -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $Latest) { throw "No .dump file in $(Join-Path $Root 'dumps')" }
    $DumpFile = $Latest.FullName
}

if (-not (Test-Path $EnvFile)) { throw '.env not found. Copy .env.example to .env first.' }
if (-not (Test-Path $DumpFile -PathType Leaf)) { throw "Dump file not found: $DumpFile" }
$DumpFile = (Resolve-Path $DumpFile).Path
$EnvVars = @{}
Get-Content $EnvFile | ForEach-Object {
    if ($_ -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') { $EnvVars[$Matches[1]] = $Matches[2].Trim() }
}
$Db = if ($EnvVars['POSTGRES_DB']) { $EnvVars['POSTGRES_DB'] } else { 'sona' }
$User = if ($EnvVars['POSTGRES_USER']) { $EnvVars['POSTGRES_USER'] } else { 'sona' }

Write-Host "Restoring $DumpFile into database '$Db' (dispute_case, case_chunk, case_tag) ..."

$Container = docker compose -f $ComposeFile --env-file $EnvFile ps -q postgres
if (-not $Container) { throw 'postgres container is not running. Run docker compose up -d first.' }

docker cp $DumpFile "${Container}:/tmp/sona_knowledge.dump"
if ($LASTEXITCODE -ne 0) { throw 'docker cp failed.' }

# 컨테이너 안에서 sh 스크립트로 실행한다. PowerShell 5.1 은 외부 명령 인자 속 큰따옴표를 망가뜨리므로
# 스크립트를 LF 파일로 만들어 docker cp 로 넣는다
$Script = @'
set -e
psql -Atqc "SELECT to_regclass('public.dispute_case') IS NOT NULL" | grep -qx t \
  || { echo "dispute_case table not found. Run the app once (Flyway creates the tables), then restore." >&2; exit 1; }
{ echo "DELETE FROM case_tag; DELETE FROM case_chunk; DELETE FROM dispute_case;"
  pg_restore --data-only --no-owner -f - /tmp/sona_knowledge.dump
} | psql -q -o /dev/null -v ON_ERROR_STOP=1 --single-transaction
'@
$ScriptFile = [System.IO.Path]::GetTempFileName()
[System.IO.File]::WriteAllText($ScriptFile, ($Script -replace "`r", ''), (New-Object System.Text.UTF8Encoding $false))
docker cp $ScriptFile "${Container}:/tmp/sona_restore.sh"
Remove-Item $ScriptFile
if ($LASTEXITCODE -ne 0) { throw 'docker cp failed.' }

docker exec -e PGUSER=$User -e PGDATABASE=$Db $Container sh /tmp/sona_restore.sh
$RestoreExit = $LASTEXITCODE
docker exec $Container rm -f /tmp/sona_knowledge.dump /tmp/sona_restore.sh
if ($RestoreExit -ne 0) { throw "pg_restore failed (exit $RestoreExit)." }

Write-Host "Restored $DumpFile into database '$Db'."
