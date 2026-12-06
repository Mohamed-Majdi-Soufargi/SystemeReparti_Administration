<#
.SYNOPSIS
  Broker failover under load: crash the live Artemis broker while a task runs, and check that the backup takes over,
  that messaging works again, and that the task is not lost.
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-broker-failover.ps1            # leaves the crashed broker down
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-broker-failover.ps1 -Restore   # then starts it again
.NOTES
  Run from the repo root with the stack up (artemis1 live, artemis2 backup).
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
$brokers = @("artemis1", "artemis2")
$coordinators = @(
    @{ Name = "coordinator1"; Url = "http://localhost:8080" },
    @{ Name = "coordinator2"; Url = "http://localhost:8081" }
)

# A backup broker does not accept connections, so "artemis check node" succeeds only on the live one.
function Test-BrokerLive([string]$container) {
    & docker exec $container /var/lib/artemis-instance/bin/artemis check node --user artemis --password artemis *> $null
    return ($LASTEXITCODE -eq 0)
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

function Submit-Task([string]$url, [string]$file) {
    $body = Join-Path $root "deploy\examples\$file"
    return (curl.exe -s -X POST -H "Content-Type: application/json" -d "@$body" "$url/api/tasks" | ConvertFrom-Json).id
}

$live = $brokers | Where-Object { Test-BrokerLive $_ } | Select-Object -First 1
$backup = $brokers | Where-Object { $_ -ne $live } | Select-Object -First 1
if (-not $live) { throw "No live broker found. Check: docker ps, docker logs artemis1 --tail 30, docker logs artemis2 --tail 30" }
$leaderUrl = Get-LeaderUrl
if (-not $leaderUrl) { throw "No coordinator is leading. Is the stack up?" }
Write-Host "Live broker: $live, backup: $backup, coordinator API: $leaderUrl"

$id = Submit-Task $leaderUrl "stress-long.json"
Write-Host "Submitted task $id. Waiting until it runs (max 60 s)..."
$ready = $false
for ($i = 0; $i -lt 60; $i++) {
    $s = (curl.exe -s "$leaderUrl/api/tasks/$id" | ConvertFrom-Json).status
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
    $probeUrl = Get-LeaderUrl
    if ($probeUrl) {
        try { $probeId = Submit-Task $probeUrl "stress-small.json" } catch { }
    }
    if (-not $probeId) { Start-Sleep -Milliseconds 500 }
}
if (-not $probeId) { throw "Could not submit the probe task within 60 s: is a coordinator leading?" }

$back = $null
while (((Get-Date) - $t0).TotalSeconds -lt 120) {
    try {
        $p = curl.exe -s "$probeUrl/api/tasks/$probeId" | ConvertFrom-Json
        if ($p.status -eq "RUNNING" -or $p.status -eq "COMPLETED") { $back = $p; break }
    } catch { }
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
$url = Get-LeaderUrl
if (-not $url) { throw "No coordinator is leading after $WaitSec s." }
$task = curl.exe -s "$url/api/tasks/$id" | ConvertFrom-Json
$events = curl.exe -s "$url/api/tasks/$id/events" | ConvertFrom-Json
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
