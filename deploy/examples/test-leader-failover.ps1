<#
.SYNOPSIS
  Coordinator failover under load: kill the leader while a task runs, measure the takeover, check the task.
.EXAMPLE
  $env:MKT_USER = "admin"; $env:MKT_PASS = "admin"
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-leader-failover.ps1            # crash: docker kill
  powershell -ExecutionPolicy Bypass -File deploy\examples\test-leader-failover.ps1 -Mode stop # clean stop: lease released
.NOTES
  Run from the repo root with the stack up and MKT_USER / MKT_PASS set. PASS = the task finished on attempt 1 without a LOST event.
#>
param(
    [ValidateSet("kill", "stop")][string]$Mode = "kill",
    [int]$WaitSec = 90
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $root "scripts\api-helpers.ps1")
$nodes = @(
    @{ Name = "coordinator1"; Url = "http://localhost:8080" },
    @{ Name = "coordinator2"; Url = "http://localhost:8081" }
)

function Get-Role($node) {
    try { return Invoke-RestMethod -Uri "$($node.Url)/api/leader" -TimeoutSec 2 } catch { return $null }
}

$old = $null
$before = $null
foreach ($n in $nodes) {
    $s = Get-Role $n
    if ($s -and $s.role -eq "LEADER") { $old = $n; $before = $s }
}
if (-not $old) { throw "No leader found. Is the stack up? (docker compose -f deploy/docker-compose.yml up -d)" }
if (-not (Get-MktLeader)) { throw "Login on the leader failed: set MKT_USER / MKT_PASS (see UserSeeder.java)." }
$other = $nodes | Where-Object { $_.Name -ne $old.Name } | Select-Object -First 1
Write-Host "Leader before: $($old.Name), term $($before.term)"

$body = Join-Path $root "deploy\examples\stress-long.json"
$id = Submit-MktTask $old.Url $body
Write-Host "Submitted task $id. Waiting 10 s, then: docker $Mode $($old.Name)"
Start-Sleep -Seconds 10

$t0 = Get-Date
if ($Mode -eq "kill") { docker kill $old.Name | Out-Null } else { docker stop $old.Name | Out-Null }

$new = $null
while (((Get-Date) - $t0).TotalSeconds -lt 40) {
    $s = Get-Role $other
    if ($s -and $s.role -eq "LEADER") { $new = $s; break }
    Start-Sleep -Milliseconds 250
}
if ($new) {
    Write-Host ("Takeover: {0} is LEADER, term {1}, {2:N1} s after the {3}" -f $other.Name, $new.term, ((Get-Date) - $t0).TotalSeconds, $Mode)
} else {
    Write-Host "NO takeover within 40 s" -ForegroundColor Red
}

Write-Host "Waiting $WaitSec s for the task to finish..."
Start-Sleep -Seconds $WaitSec
$task = Invoke-MktGet $other.Url "/api/tasks/$id"
$events = Invoke-MktGet $other.Url "/api/tasks/$id/events"
$lost = @($events | Where-Object { $_.eventType -eq "LOST" })
$terms = ($events | ForEach-Object { $_.term } | Sort-Object -Unique) -join ", "
Write-Host ("Task {0}: {1} on {2}, attempt {3}; terms in its events: {4}" -f $id, $task.status, $task.workerId, $task.attempt, $terms)

if ($new -and $task.status -eq "COMPLETED" -and $task.attempt -eq 1 -and $lost.Count -eq 0) {
    Write-Host "RESULT: PASS - the leader died, the standby took over, the task was not lost" -ForegroundColor Green
} else {
    Write-Host "RESULT: CHECK - see above (LOST events: $($lost.Count))" -ForegroundColor Yellow
}

Write-Host "Restarting $($old.Name): it should come back as STANDBY..."
docker start $old.Name | Out-Null
Start-Sleep -Seconds 30
foreach ($n in $nodes) {
    $s = Get-Role $n
    if ($s) { Write-Host ("{0}: {1} (term {2})" -f $n.Name, $s.role, $s.term) } else { Write-Host "$($n.Name): not answering yet" }
}
