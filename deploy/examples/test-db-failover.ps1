<#
.SYNOPSIS
  Database failover under load: kill the PostgreSQL primary while a task runs, promote the standby, and check that the
  platform comes back by itself (a coordinator leads again) and that the task is not lost.
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-db-failover.ps1            # leaves the old primary stopped
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-db-failover.ps1 -Rebuild   # then rebuilds it as a replica
.NOTES
  Run from the repo root with the stack up. The promotion is triggered right after the kill; a real watchdog
  (scripts\pg-failover.ps1 -Watch) adds 3 checks x 2 s before it promotes.
  PASS = a coordinator answers again, and the task ended COMPLETED on attempt 1 without a LOST event.
#>
param(
    [int]$WaitSec = 90,
    [switch]$Rebuild
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$pgNodes = @("pg1", "pg2")
$coordinators = @(
    @{ Name = "coordinator1"; Url = "http://localhost:8080" },
    @{ Name = "coordinator2"; Url = "http://localhost:8081" }
)

function Get-PgRole([string]$container) {
    $out = docker exec $container timeout 3 psql -U marketplace -d marketplace -Atc "select pg_is_in_recovery()" 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $out) { return "down" }
    if (($out | Select-Object -First 1).ToString().Trim() -eq "f") { return "primary" }
    return "standby"
}

function Get-LeaderUrl {
    foreach ($c in $coordinators) {
        try {
            $s = Invoke-RestMethod -Uri "$($c.Url)/api/leader" -TimeoutSec 2
            if ($s.role -eq "LEADER") { return $c.Url }
        } catch { }
    }
    return $null
}

$primary = $pgNodes | Where-Object { (Get-PgRole $_) -eq "primary" } | Select-Object -First 1
$standby = $pgNodes | Where-Object { $_ -ne $primary } | Select-Object -First 1
if (-not $primary -or (Get-PgRole $standby) -ne "standby") { throw "Need one primary and one running standby (docker ps; scripts\pg-rebuild-replica.ps1)." }
$leaderUrl = Get-LeaderUrl
if (-not $leaderUrl) { throw "No coordinator is leading. Is the stack up?" }
Write-Host "Primary: $primary, standby: $standby, coordinator API: $leaderUrl"

$body = Join-Path $root "deploy\examples\stress-long.json"
$id = (curl.exe -s -X POST -H "Content-Type: application/json" -d "@$body" "$leaderUrl/api/tasks" | ConvertFrom-Json).id
Write-Host "Submitted task $id. Waiting 10 s, then: docker kill $primary"
Start-Sleep -Seconds 10

$t0 = Get-Date
docker kill $primary | Out-Null
& powershell -ExecutionPolicy Bypass -File (Join-Path $root "scripts\pg-failover.ps1")
$tPromoted = ((Get-Date) - $t0).TotalSeconds

# the platform is back when a coordinator answers a leader-only call again
$back = $null
while (((Get-Date) - $t0).TotalSeconds -lt 120) {
    foreach ($c in $coordinators) {
        try {
            Invoke-RestMethod -Uri "$($c.Url)/api/overview" -TimeoutSec 2 | Out-Null
            $back = $c; break
        } catch { }
    }
    if ($back) { break }
    Start-Sleep -Milliseconds 500
}
if ($back) {
    Write-Host ("Standby promoted after {0:N1} s; {1} answers the API again {2:N1} s after the kill" -f $tPromoted, $back.Name, ((Get-Date) - $t0).TotalSeconds)
} else {
    Write-Host "No coordinator answered within 120 s: docker logs coordinator1 --tail 30" -ForegroundColor Red
}

Write-Host "Waiting $WaitSec s for the task to finish..."
Start-Sleep -Seconds $WaitSec
$url = Get-LeaderUrl
if (-not $url) { throw "No coordinator is leading after $WaitSec s." }
$task = curl.exe -s "$url/api/tasks/$id" | ConvertFrom-Json
$events = curl.exe -s "$url/api/tasks/$id/events" | ConvertFrom-Json
$lost = @($events | Where-Object { $_.eventType -eq "LOST" })
$terms = ($events | ForEach-Object { $_.term } | Sort-Object -Unique) -join ", "
Write-Host ("Task {0}: {1} on {2}, attempt {3}; terms in its events: {4}" -f $id, $task.status, $task.workerId, $task.attempt, $terms)

if ($back -and $task.status -eq "COMPLETED" -and $task.attempt -eq 1 -and $lost.Count -eq 0) {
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
