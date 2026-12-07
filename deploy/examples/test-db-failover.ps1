<#
.SYNOPSIS
  Database failover under load: kill the PostgreSQL primary while a task runs, promote the standby, and check that the
  platform comes back by itself (a coordinator leads again) and that the task is not lost.
.EXAMPLE
  $env:MKT_USER = "<username>"; $env:MKT_PASS = "<password>"
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-db-failover.ps1            # leaves the old primary stopped
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-db-failover.ps1 -Rebuild   # then rebuilds it as a replica
.NOTES
  Run from the repo root with the stack up and MKT_USER / MKT_PASS set. The promotion is triggered right after the kill;
  a real watchdog (scripts\pg-failover.ps1 -Watch) adds 3 checks x 2 s before it promotes.
  PASS = a coordinator answers again, and the task ended COMPLETED on attempt 1 without a LOST event.
#>
param(
    [int]$WaitSec = 90,
    [switch]$Rebuild
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $root "scripts\api-helpers.ps1")
$pgNodes = @("pg1", "pg2")

function Get-PgRole([string]$container) {
    $out = docker exec $container timeout 3 psql -U marketplace -d marketplace -Atc "select pg_is_in_recovery()" 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $out) { return "down" }
    if (($out | Select-Object -First 1).ToString().Trim() -eq "f") { return "primary" }
    return "standby"
}

$primary = $pgNodes | Where-Object { (Get-PgRole $_) -eq "primary" } | Select-Object -First 1
$standby = $pgNodes | Where-Object { $_ -ne $primary } | Select-Object -First 1
if (-not $primary -or (Get-PgRole $standby) -ne "standby") { throw "Need one primary and one running standby (docker ps; scripts\pg-rebuild-replica.ps1)." }
$leaderUrl = Get-MktLeader
if (-not $leaderUrl) { throw "No coordinator is leading (login failed on both). Is the stack up?" }
Write-Host "Primary: $primary, standby: $standby, coordinator API: $leaderUrl"

$id = Submit-MktTask $leaderUrl (Join-Path $root "deploy\examples\stress-long.json")
Write-Host "Submitted task $id. Waiting 10 s, then: docker kill $primary"
Start-Sleep -Seconds 10

$t0 = Get-Date
docker kill $primary | Out-Null
& powershell -ExecutionPolicy Bypass -File (Join-Path $root "scripts\pg-failover.ps1")
$tPromoted = ((Get-Date) - $t0).TotalSeconds

# the platform is back when a coordinator answers a login again (login needs the database)
$backUrl = $null
while (((Get-Date) - $t0).TotalSeconds -lt 120) {
    $backUrl = Get-MktLeader
    if ($backUrl) { break }
    Start-Sleep -Milliseconds 500
}
if ($backUrl) {
    Write-Host ("Standby promoted after {0:N1} s; the API on {1} answers again {2:N1} s after the kill" -f $tPromoted, $backUrl, ((Get-Date) - $t0).TotalSeconds)
} else {
    Write-Host "No coordinator answered within 120 s: docker logs coordinator1 --tail 30" -ForegroundColor Red
}

Write-Host "Waiting $WaitSec s for the task to finish..."
Start-Sleep -Seconds $WaitSec
$url = Get-MktLeader
if (-not $url) { throw "No coordinator is leading after $WaitSec s." }
$task = Invoke-MktGet $url "/api/tasks/$id"
$events = Invoke-MktGet $url "/api/tasks/$id/events"
$lost = @($events | Where-Object { $_.eventType -eq "LOST" })
$terms = ($events | ForEach-Object { $_.term } | Sort-Object -Unique) -join ", "
Write-Host ("Task {0}: {1} on {2}, attempt {3}; terms in its events: {4}" -f $id, $task.status, $task.workerId, $task.attempt, $terms)

if ($backUrl -and $task.status -eq "COMPLETED" -and $task.attempt -eq 1 -and $lost.Count -eq 0) {
    Write-Host "RESULT: PASS - the database primary died, the standby took over, the task was not lost" -ForegroundColor Green
} else {
    Write-Host "RESULT: CHECK - see above (LOST events: $($lost.Count))" -ForegroundColor Yellow
}

if ($Rebuild) {
    Write-Host "Rebuilding $primary as a replica of $standby..."
    & powershell -ExecutionPolicy Bypass -File (Join-Path $root "scripts\pg-rebuild-replica.ps1") -Node $primary -Force
} else {
    Write-Host "The old primary stays down. Restore redundancy: scripts\pg-rebuild-replica.ps1 -Node $primary"
}
