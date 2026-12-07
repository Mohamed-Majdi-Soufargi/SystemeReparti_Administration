<#
.SYNOPSIS
  Rebuilds one PostgreSQL node as a replica of the current primary: stops it, WIPES its data volume, starts it again.
  The node's entrypoint then clones the primary (pg_basebackup) and starts as a standby.
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\pg-rebuild-replica.ps1 -Node pg1
#>
param(
    [Parameter(Mandatory = $true)][ValidateSet("pg1", "pg2")][string]$Node,
    [switch]$Force
)

$ErrorActionPreference = "Continue"
$root = Split-Path -Parent $PSScriptRoot
$compose = Join-Path $root "deploy\docker-compose.yml"

if ($Node -eq "pg1") { $service = "postgres";  $volume = "marketplace_pgdata";  $other = "pg2" }
else                 { $service = "postgres2"; $volume = "marketplace_pgdata2"; $other = "pg1" }

$r = docker exec $other psql -U marketplace -d marketplace -Atc "select pg_is_in_recovery()" 2>$null
if ($LASTEXITCODE -ne 0 -or -not $r -or ($r | Select-Object -First 1).ToString().Trim() -ne "f") {
    throw "$other is not a running primary: there is nothing to copy from."
}
if (-not $Force) {
    $answer = Read-Host "This DELETES all data of $Node and copies it again from $other. Type yes to continue"
    if ($answer -ne "yes") { Write-Host "Cancelled."; return }
}

Write-Host "Stopping $Node..."
docker compose -f $compose stop $service | Out-Null
Write-Host "Wiping volume $volume..."
docker run --rm -v "${volume}:/d" alpine sh -c "rm -rf /d/* /d/.[!.]* /d/..?*" | Out-Null
Write-Host "Starting $Node: it will clone $other..."
docker compose -f $compose up -d $service | Out-Null
docker update --restart=unless-stopped $Node | Out-Null
# pg-failover.ps1 sets restart=no on the node it fences, and "compose up" does not undo that: restore the policy
docker update --restart=unless-stopped $Node | Out-Null

$t0 = Get-Date
while (((Get-Date) - $t0).TotalSeconds -lt 90) {
    $s = docker exec $Node psql -U marketplace -d marketplace -Atc "select pg_is_in_recovery()" 2>$null
    if ($LASTEXITCODE -eq 0 -and $s -and ($s | Select-Object -First 1).ToString().Trim() -eq "t") {
        Write-Host ("{0} is a standby of {1} again ({2:N0} s)" -f $Node, $other, ((Get-Date) - $t0).TotalSeconds)
        return
    }
    Start-Sleep -Seconds 2
}
Write-Host "$Node did not become a standby within 90 s: docker logs $Node --tail 30" -ForegroundColor Red