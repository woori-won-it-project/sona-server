# Local DB (docker postgres) -> dump file of the knowledge tables only (data, no schema)
#   tables: dispute_case, case_chunk, case_tag (+ their id sequences)
#   The schema itself is created by the app (Flyway, api-spring/src/main/resources/db/migration).
# Usage (repo root):
#   .\scripts\db-dump.ps1                      # dumps/sona_knowledge_YYYY-MM-DD.dump (today)
#   .\scripts\db-dump.ps1 dumps/my.dump        # given path
param([string]$OutFile)
$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent $PSScriptRoot
$EnvFile = Join-Path $Root '.env'
$ComposeFile = Join-Path $Root 'infra/docker-compose.yml'
if (-not $OutFile) {
    $OutFile = Join-Path $Root ("dumps/sona_knowledge_{0}.dump" -f (Get-Date -Format 'yyyy-MM-dd'))
} elseif (-not [System.IO.Path]::IsPathRooted($OutFile)) {
    $OutFile = Join-Path (Get-Location).Path $OutFile
}

if (-not (Test-Path $EnvFile)) { throw '.env not found. Copy .env.example to .env first.' }
$EnvVars = @{}
Get-Content $EnvFile | ForEach-Object {
    if ($_ -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') { $EnvVars[$Matches[1]] = $Matches[2].Trim() }
}
$Db = if ($EnvVars['POSTGRES_DB']) { $EnvVars['POSTGRES_DB'] } else { 'sona' }
$User = if ($EnvVars['POSTGRES_USER']) { $EnvVars['POSTGRES_USER'] } else { 'sona' }

$Container = docker compose -f $ComposeFile --env-file $EnvFile ps -q postgres
if (-not $Container) { throw 'postgres container is not running. Run docker compose up -d first.' }

docker exec $Container pg_dump -U $User -d $Db -Fc --data-only `
    -t dispute_case -t case_chunk -t case_tag `
    -t dispute_case_id_seq -t case_chunk_id_seq -t case_tag_id_seq `
    -f /tmp/sona_knowledge.dump
if ($LASTEXITCODE -ne 0) { throw 'pg_dump failed.' }

New-Item -ItemType Directory -Force (Split-Path -Parent $OutFile) | Out-Null
docker cp "${Container}:/tmp/sona_knowledge.dump" $OutFile
if ($LASTEXITCODE -ne 0) { throw 'docker cp failed.' }
docker exec $Container rm -f /tmp/sona_knowledge.dump

Write-Host "Dump created: $OutFile ($((Get-Item $OutFile).Length) bytes)"
