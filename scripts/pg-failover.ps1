<#
.SYNOPSIS
  PostgreSQL failover: promotes the standby when the primary is gone.
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\pg-failover.ps1           # show roles, promote only if there is no primary
  powershell -ExecutionPolicy Bypass -File scripts\pg-failover.ps1 -Watch    # watchdog: promotes automatically
.NOTES
  The coordinators need no change: their JDBC URL lists both nodes (targetServerType=primary) and finds the new primary.

  FENCING: before a standby is promoted, the node that is unreachable is STOPPED (docker stop, then docker kill and
  restart=no if it will not stop). Without this, a node that is hung or slow to recover could come back later as a
  second primary (split-brain). A manually stopped container is not restarted by "restart: unless-stopped".
  The old primary is then rebuilt with scripts\pg-rebuild-replica.ps1.

  PROBE TIMEOUT: every role check runs psql under "timeout", so a hung node counts as "down" instead of blocking us.
  Automatic promotion can promote a node that was only unreachable for a moment: -Checks and -IntervalSec set how long
  the primary must stay unreachable (default 3 checks, 2 s apart).
#>
param(
    [switch]$Watch,
    [int]$Checks = 3,
    [int]$IntervalSec = 2,
    [int]$ProbeTimeoutSec = 3
)

$ErrorActionPreference = "Continue"
$nodes = @("pg1", "pg2")

function Get-PgRole([string]$container) {
    # "timeout" runs inside the container; a hung psql is killed after $ProbeTimeoutSec seconds
    $out = docker exec $container timeout $ProbeTimeoutSec psql -U marketplace -d marketplace -Atc "select pg_is_in_recovery()" 2>$null
    if ($LASTEXITCODE -ne 0 -or -not $out) { return "down" }
    if (($out | Select-Object -First 1).ToString().Trim() -eq "f") { return "primary" }
    return "standby"
}

function Get-Roles {
    $roles = @{}
    foreach ($n in $nodes) { $roles[$n] = Get-PgRole $n }
    return $roles
}

function Test-Running([string]$container) {
    $r = docker inspect -f "{{.State.Running}}" $container 2>$null
    return ($LASTEXITCODE -eq 0 -and $r -and ($r | Select-Object -First 1).ToString().Trim() -eq "true")
}

# Make sure a node that does not answer can never come back as a primary by itself.
function Invoke-Fence([string]$container) {
    docker update --restart=no $container | Out-Null
    if (-not (Test-Running $container)) {
        Write-Host "  fence: $container is already stopped"
        return
    }
    Write-Host "  fence: stopping $container (it does not answer, it must not come back as a second primary)"
    docker stop -t 2 $container | Out-Null
    if (Test-Running $container) {
        Write-Host "  fence: stop failed, killing $container and disabling its restart policy" -ForegroundColor Yellow
        docker kill $container | Out-Null
        docker update --restart=no $container | Out-Null
    }
    if (Test-Running $container) {
        Write-Host "  fence: $container is STILL running. Not promoting: two primaries are possible." -ForegroundColor Red
        throw "fencing of $container failed"
    }
}

function Invoke-Promote([string]$container) {
    $t = Get-Date
    $r = docker exec $container psql -U marketplace -d marketplace -Atc "select pg_promote(true, 30)"
    Write-Host ("  promoted {0}: {1} ({2:N1} s)" -f $container, ($r | Select-Object -First 1), ((Get-Date) - $t).TotalSeconds)
}

# true if a node was promoted
function Invoke-Failover($roles) {
    $primary = @($nodes | Where-Object { $roles[$_] -eq "primary" })
    $standby = @($nodes | Where-Object { $roles[$_] -eq "standby" })
    $down    = @($nodes | Where-Object { $roles[$_] -eq "down" })
    if ($primary.Count -gt 0) { return $false }
    if ($standby.Count -eq 0) { return $false }

    # 1. fence every node that does not answer, 2. only then promote
    foreach ($d in $down) { Invoke-Fence $d }
    Invoke-Promote $standby[0]
    return $true
}

if (-not $Watch) {
    $roles = Get-Roles
    Write-Host "PostgreSQL roles:"
    foreach ($n in $nodes) { Write-Host ("  {0}: {1}" -f $n, $roles[$n]) }
    if (Invoke-Failover $roles) {
        Write-Host "Failover done. Rebuild the old primary: scripts\pg-rebuild-replica.ps1 -Node <its name>"
    } elseif (@($nodes | Where-Object { $roles[$_] -eq "primary" }).Count -gt 0) {
        Write-Host "There is a primary: nothing to do."
    } else {
        Write-Host "No primary and no running standby: cannot fail over." -ForegroundColor Red
    }
    return
}

Write-Host "Watching: the standby is promoted after $Checks failed checks, $IntervalSec s apart. Ctrl+C to stop."
$misses = 0
while ($true) {
    $roles = Get-Roles
    $hasPrimary = @($nodes | Where-Object { $roles[$_] -eq "primary" }).Count -gt 0
    if ($hasPrimary) {
        $misses = 0
    } else {
        $misses++
        Write-Host ("{0} no primary ({1}/{2})" -f (Get-Date -Format "HH:mm:ss"), $misses, $Checks)
    }
    if ($misses -ge $Checks) {
        if (Invoke-Failover $roles) { $misses = 0 }
    }
    Start-Sleep -Seconds $IntervalSec
}