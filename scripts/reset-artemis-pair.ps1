<#
.SYNOPSIS
  Rebuilds the Artemis live/backup pair from scratch (artemis1 live, artemis2 backup) and restarts the stack.
  Use it before every broker failover test: after a failover the killed broker cannot simply rejoin, so the pair is recreated.
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\reset-artemis-pair.ps1
.NOTES
  Deletes only the two broker volumes (queued messages). PostgreSQL volumes are not touched. Takes about 2 to 3 minutes.
  The check-for-active-server line is added to the primary's broker.xml after creation, as in our manual procedure.
#>
$ErrorActionPreference = "Continue"
$root = Split-Path -Parent $PSScriptRoot
$compose = Join-Path $root "deploy\docker-compose.yml"

function Wait-Healthy([string]$name, [int]$sec = 90) {
    Start-Sleep -Seconds 5   # a restarted container still shows its old health for a moment
    $t0 = Get-Date
    while (((Get-Date) - $t0).TotalSeconds -lt $sec) {
        $h = docker inspect -f "{{.State.Health.Status}}" $name 2>$null
        if ($h -and ($h | Select-Object -First 1).ToString().Trim() -eq "healthy") { return }
        Start-Sleep -Seconds 2
    }
    throw "$name did not become healthy within $sec s: docker logs $name --tail 30"
}

Write-Host "1/6 stopping the clients (workers, coordinators, dashboard)"
docker compose -f $compose stop w0 w1 w2 coordinator coordinator2 frontend | Out-Null

Write-Host "2/6 removing both brokers and their volumes"
docker rm -f artemis1 artemis2 2>$null | Out-Null
docker volume rm marketplace_artemisdata marketplace_artemisdata2 2>$null | Out-Null

Write-Host "3/6 starting artemis1 (live)"
docker compose -f $compose up -d artemis | Out-Null
Wait-Healthy "artemis1"

Write-Host "4/6 adding check-for-active-server to artemis1 and restarting it"
docker exec artemis1 sed -i "s#</vote-on-replication-failure>#</vote-on-replication-failure><check-for-active-server>true</check-for-active-server>#" /var/lib/artemis-instance/etc/broker.xml
$check = docker exec artemis1 grep -c "check-for-active-server" /var/lib/artemis-instance/etc/broker.xml
if (-not $check -or [int]($check | Select-Object -First 1) -lt 1) { throw "the check-for-active-server line was not added to broker.xml" }
docker restart artemis1 | Out-Null
Wait-Healthy "artemis1"

Write-Host "5/6 starting artemis2 (backup) and waiting for synchronization"
docker compose -f $compose up -d artemis2 | Out-Null
$sync = $false
$t0 = Get-Date
while (((Get-Date) - $t0).TotalSeconds -lt 90) {
    $l = docker logs artemis2 2>&1 | findstr /i "AMQ221024"
    if ($l) { $sync = $true; break }
    Start-Sleep -Seconds 2
}
if (-not $sync) { throw "artemis2 did not synchronize within 90 s: docker logs artemis2 --tail 30" }

Write-Host "6/6 starting the rest of the stack"
docker compose -f $compose up -d | Out-Null
Start-Sleep -Seconds 40
docker compose -f $compose ps
Write-Host "Pair ready. Check that w0, w1 and w2 are healthy, then run the broker test." -ForegroundColor Green
