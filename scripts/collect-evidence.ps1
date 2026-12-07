<#
.SYNOPSIS
  Collects the evidence for the report into docs\evidence\ (stack, scheduler decisions, worker node, sandbox, metrics).
.EXAMPLE
  $env:MKT_USER = "admin"; $env:MKT_PASS = "admin"
  powershell -ExecutionPolicy Bypass -File scripts\collect-evidence.ps1 -Target student@192.168.1.16 -TaskId 39
.NOTES
  -TaskId is a task that was retried after a worker failure (its events show LOST -> retry -> COMPLETED).
  -Api defaults to the current leader (found by logging in with MKT_USER / MKT_PASS).
  Asks for the VM sudo password once. Takes about 30 s because it runs 4 tasks to capture the metrics under load.
#>
param(
    [Parameter(Mandatory = $true)][string]$Target,
    [int]$TaskId = 39,
    [string]$Api = "",
    [string]$HostWorker = "w1"
)

$ErrorActionPreference = "Continue"
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $root "scripts\api-helpers.ps1")
$leaderUrl = Get-MktLeader
if (-not $leaderUrl) { throw "No coordinator is leading: set MKT_USER / MKT_PASS first (see UserSeeder.java)." }
if (-not $Api) { $Api = $leaderUrl }
$dir = Join-Path $root "docs\evidence"
New-Item -ItemType Directory -Force -Path $dir | Out-Null
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Save([string]$name, $content) {
    [IO.File]::WriteAllText((Join-Path $dir $name), (($content | Out-String).Trim() + "`n"), $utf8)
    Write-Host "  saved $name"
}
Write-Host "[evidence] stack and scheduler"
Save "01-containers.txt" (docker ps --format "table {{.Names}}`t{{.Status}}`t{{.Ports}}")
Save "02-workers.json"   (Invoke-MktGet $Api "/api/workers" | ConvertTo-Json -Depth 8)
Save "03-overview.json"  (Invoke-MktGet $Api "/api/overview" | ConvertTo-Json -Depth 8)
Save "04-policy.json"    (Invoke-MktGet $Api "/api/policy" | ConvertTo-Json -Depth 8)
Save "05-task-$TaskId-failover-events.json" (Invoke-MktGet $Api "/api/tasks/$TaskId/events" | ConvertTo-Json -Depth 8)
Save "06-task-$TaskId.json" (Invoke-MktGet $Api "/api/tasks/$TaskId" | ConvertTo-Json -Depth 8)

Write-Host "[evidence] worker node: configuration (asks for the sudo password once)"
$tmp = Join-Path $env:TEMP "collect-evidence-vm.sh"
$text = [IO.File]::ReadAllText((Join-Path $root "scripts\collect-evidence-vm.sh"))
[IO.File]::WriteAllText($tmp, $text.Replace("`r`n", "`n"), $utf8)
scp $tmp "${Target}:/tmp/collect-evidence-vm.sh" | Out-Null
ssh -t $Target "sudo bash /tmp/collect-evidence-vm.sh > /tmp/vm-evidence.txt 2>&1; sudo chown `$(id -un) /tmp/vm-evidence.txt"
scp "${Target}:/tmp/vm-evidence.txt" (Join-Path $dir "10-worker-node-w3.txt") | Out-Null
Write-Host "  saved 10-worker-node-w3.txt"

Write-Host "[evidence] negative SSH test (password login must be refused)"
$neg = ssh -o PubkeyAuthentication=no -o ConnectTimeout=8 $Target "echo should not work" 2>&1 | Out-String
Save "11-ssh-password-refused.txt" ("ssh -o PubkeyAuthentication=no $Target`n" + $neg)

Write-Host "[evidence] container vs host metrics on a Docker worker ($HostWorker)"
$script = [IO.File]::ReadAllText((Join-Path $root "scripts\compare-metrics.sh")).Replace("`r`n", "`n")
Save "12-metrics-container-$HostWorker.txt" ($script | docker exec -i $HostWorker bash -s 2>&1)

Write-Host "[evidence] sandbox and metrics under load: submitting 4 tasks"
$body = Join-Path $root "deploy\examples\stress-long.json"
$ids = 1..4 | ForEach-Object { Submit-MktTask $Api $body }
Start-Sleep -Seconds 10
$ps = ssh $Target "ps -eo user,args | grep [S]tressMain" 2>&1 | Out-String
if (-not $ps.Trim()) { $ps = "(no task was running on w3 at that moment: run the script again)" }
Save "13-sandbox-process-chain.txt" ("tasks submitted: $($ids -join ', ')`n`n" + $ps)
Save "14-metrics-w3-under-load.txt" (ssh $Target "CGROUP_DIR=/sys/fs/cgroup/system.slice/marketplace-agent.service bash /tmp/marketplace-install/scripts/compare-metrics.sh" 2>&1)

Write-Host ""
Write-Host "[evidence] done: $dir"
Write-Host "Add by hand: dashboard screenshots (workers, tasks, 'why this worker' log) and the policy comparison chart."
