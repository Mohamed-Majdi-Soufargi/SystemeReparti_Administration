<#
.SYNOPSIS
  Broker failover under load: crash the live Artemis broker while a task runs, and check that the backup takes over,
  that messaging works again, and that the task is not lost.
.EXAMPLE
  $env:MKT_USER = "<username>"; $env:MKT_PASS = "<password>"
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-broker-failover.ps1            # leaves the crashed broker down
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-broker-failover.ps1 -Restore   # then starts it again
.NOTES
  Run from the repo root with the stack up (artemis1 live, artemis2 backup) and MKT_USER / MKT_PASS set.
  The live broker is killed (docker kill = a crash). A clean stop does not trigger a failover by default.
  The artemis services must have no restart policy, otherwise Docker brings the killed broker back during the test.
  "Messaging is back" = a small probe task, submitted right after the crash, reaches RUNNING or COMPLETED.
  PASS = messaging is back, and the long task ended COMPLETED. Its attempt and LOST events are printed for the report.
#>
param(
    [int]$WaitSec = 90,
    [switch]$Restore
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $root "scripts\api-helpers.ps1")
$brokers = @("artemis1", "artemis2")

# A backup broker does not accept connections, so "artemis check node" succeeds only on the live one.
function Test-BrokerLive([string]$container) {
    & docker exec $container /var/lib/artemis-instance/bin/artemis check node --user artemis --password artemis *> $null
    return ($LASTEXITCODE -eq 0)
}

$live = $brokers | Where-Object { Test-BrokerLive $_ } | Select-Object -First 1
$backup = $brokers | Where-Object { $_ -ne $live } | Select-Object -First 1
if (-not $live) { throw "No live broker found. Check: docker ps, docker logs artemis1 --tail 30, docker logs artemis2 --tail 30" }
$leaderUrl = Get-MktLeader
if (-not $leaderUrl) { throw "No coordinator is leading (login failed on both). Is the stack up?" }
Write-Host "Live broker: $live, backup: $backup, coordinator API: $leaderUrl"

$id = Submit-MktTask $leaderUrl (Join-Path $root "deploy\examples\stress-long.json")
Write-Host "Submitted task $id. Waiting until it runs (max 60 s)..."
$ready = $false
for ($i = 0; $i -lt 60; $i++) {
    $s = (Invoke-MktGet $leaderUrl "/api/tasks/$id").status
    if ($s -eq "RUNNING") { $ready = $true; break }
    Start-Sleep -Seconds 1
}
if (-not $ready) { throw "Task $id never started before the crash: the stack is not ready (workers ONLINE? docker logs coordinator1). Test aborted." }
Start-Sleep -Seconds 5
Write-Host "Task $id is running. Now: docker kill $live"

$t0 = Get-Date
docker kill $live | Out-Null

# probe: a small task submitted right after the crash. When it runs, messaging works again.
$probeUrl = $null
$probeId = $null
while (((Get-Date) - $t0).TotalSeconds -lt 60 -and -not $probeId) {
    $probeUrl = Get-MktLeader
    if ($probeUrl) {
        try { $probeId = Submit-MktTask $probeUrl (Join-Path $root "deploy\examples\stress-small.json") } catch { }
    }
    if (-not $probeId) { Start-Sleep -Milliseconds 500 }
}
if (-not $probeId) { throw "Could not submit the probe task within 60 s: is a coordinator leading?" }

$back = $null
while (((Get-Date) - $t0).TotalSeconds -lt 120) {
    $p = Invoke-MktGet $probeUrl "/api/tasks/$probeId"
    if ($p -and ($p.status -eq "RUNNING" -or $p.status -eq "COMPLETED")) { $back = $p; break }
    Start-Sleep -Milliseconds 500
}
$tBack = ((Get-Date) - $t0).TotalSeconds
if ($back) {
    Write-Host ("Messaging works again: probe task {0} is {1}, {2:N1} s after the crash of {3}" -f $probeId, $back.status, $tBack, $live)
} else {
    Write-Host "Probe task did not run within 120 s: docker logs $backup --tail 30" -ForegroundColor Red
}

Write-Host "Waiting $WaitSec s for the long task to finish..."
Start-Sleep -Seconds $WaitSec
$url = Get-MktLeader
if (-not $url) { throw "No coordinator is leading after $WaitSec s." }
$task = Invoke-MktGet $url "/api/tasks/$id"
$events = Invoke-MktGet $url "/api/tasks/$id/events"
$lost = @($events | Where-Object { $_.eventType -eq "LOST" })
Write-Host ("Task {0}: {1} on {2}, attempt {3}, LOST events: {4}" -f $id, $task.status, $task.workerId, $task.attempt, $lost.Count)

if ($back -and $task.status -eq "COMPLETED") {
    Write-Host "RESULT: PASS - the live broker crashed, the backup took over, the task was not lost" -ForegroundColor Green
} else {
    Write-Host "RESULT: CHECK - see above" -ForegroundColor Yellow
}

if ($Restore) {
    Write-Host "Starting $live again (it should come back as the backup)..."
    docker start $live | Out-Null
    Start-Sleep -Seconds 20
    Write-Host "docker logs $live --tail 5:"
    docker logs $live --tail 5
} else {
    Write-Host "The crashed broker stays down. Restore redundancy: docker start $live"
}
