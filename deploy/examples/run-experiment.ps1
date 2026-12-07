<#
.SYNOPSIS
  Compares the three scheduling policies on one fixed, seeded workload.
  For each policy and each run: switch the policy, wait for an idle cluster, submit the workload, wait for every task to
  be terminal, and record makespan, mean queue wait, load spread across workers, average scheduling time and the counts.
.EXAMPLE
  $env:MKT_USER = "admin"; $env:MKT_PASS = "admin"
  powershell -ExecutionPolicy Bypass -File deploy\examples\run-experiment.ps1                # 3 policies x 5 runs
  powershell -ExecutionPolicy Bypass -File deploy\examples\run-experiment.ps1 -Runs 1 -TaskCount 12   # smoke test
.NOTES
  -Seed fixes the workload: every policy and every run sees exactly the same 30 tasks, in the same order.
  Rows are appended to docs\evidence\experiment-runs.csv (so several sessions can be accumulated); the summary
  (mean and sample standard deviation per policy) and the chart page are rewritten after every invocation.
  The workload is generated here, not read from the task files, to keep CPU/memory/priority coverage explicit.
#>
param(
    [int]$Runs = 5,
    [int]$TaskCount = 30,
    [int]$Seed = 20261206,
    [string[]]$Policies = @("ROUND_ROBIN", "LEAST_LOADED", "BEST_FIT"),
    [int]$IdleTimeoutSec = 300,
    [int]$DrainTimeoutSec = 900
)

# -File passes one string per argument in Windows PowerShell 5.1: accept "A,B" as well as -Policies A,B
$Policies = @($Policies | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
. (Join-Path $root "scripts\api-helpers.ps1")
$evidence = Join-Path $root "docs\evidence"
New-Item -ItemType Directory -Force -Path $evidence | Out-Null
$runsCsv = Join-Path $evidence "experiment-runs.csv"
$summaryCsv = Join-Path $evidence "experiment-summary.csv"
$chartsHtml = Join-Path $evidence "experiment-charts.html"
$sampleCsv = Join-Path $root "deploy\examples\sample.csv"
$terminal = @("COMPLETED", "FAILED", "REJECTED", "CANCELLED")
$inv = [Globalization.CultureInfo]::InvariantCulture

function Fmt([double]$x) { return $x.ToString("F2", $inv) }
function Sd($values) {
    $v = @($values | Where-Object { $null -ne $_ } | ForEach-Object { [double]$_ })
    if ($v.Count -lt 2) { return 0.0 }
    $m = ($v | Measure-Object -Average).Average
    $sum = 0.0
    foreach ($x in $v) { $sum += ($x - $m) * ($x - $m) }
    return [math]::Sqrt($sum / ($v.Count - 1))
}
function Mean($values) {
    $v = @($values | Where-Object { $null -ne $_ } | ForEach-Object { [double]$_ })
    if ($v.Count -eq 0) { return 0.0 }
    return ($v | Measure-Object -Average).Average
}
function ToUtc($instant) {
    if (-not $instant) { return $null }
    return ([datetimeoffset]$instant).UtcDateTime
}

# ------------------------------------------------------------------ fixed workload

function New-Workload([int]$count, [int]$seed) {
    $rnd = [System.Random]::new($seed)
    $nBig = if ($count -ge 10) { 2 } else { 1 }
    $normal = $count - $nBig
    if ($normal -lt 1) { $normal = 1; $nBig = 0 }
    $nStress = [math]::Max(1, [math]::Round($normal * 0.29))
    $nPrime = [math]::Max(1, [math]::Round($normal * 0.25))
    $nCsv = [math]::Max(1, [math]::Round($normal * 0.25))
    $nComp = $normal - $nStress - $nPrime - $nCsv
    if ($nComp -lt 0) { $nCsv = [math]::Max(0, $nCsv + $nComp); $nComp = 0 }
    $specs = @()
    $specs += @{ Type = "STRESS"; Count = $nStress }
    $specs += @{ Type = "PRIME_COMPUTE"; Count = $nPrime }
    $specs += @{ Type = "CSV_STATS"; Count = $nCsv }
    $specs += @{ Type = "FILE_COMPRESS"; Count = $nComp }
    $plan = @()
    foreach ($s in $specs) { for ($i = 0; $i -lt $s.Count; $i++) { $plan += @{ Type = $s.Type; Big = $false } } }
    # tasks that no registered offer can ever fit: the coordinator must reject them at submission
    for ($i = 0; $i -lt $nBig; $i++) { $plan += @{ Type = "STRESS"; Big = $true } }
    # seeded Fisher-Yates so both the mix and the order are identical in every run
    for ($i = $plan.Count - 1; $i -gt 0; $i--) {
        $j = $rnd.Next($i + 1)
        $tmp = $plan[$i]; $plan[$i] = $plan[$j]; $plan[$j] = $tmp
    }
    $cpuChoices = @(200, 300, 400, 500, 600, 800, 1000, 1200, 1500)
    $memChoices = @(128, 256, 400, 512, 768, 1024, 1536)
    $work = @()
    for ($i = 0; $i -lt $plan.Count; $i++) {
        $type = $plan[$i].Type
        $big = $plan[$i].Big
        $cpu = $cpuChoices[$rnd.Next($cpuChoices.Count)]
        $mem = $memChoices[$rnd.Next($memChoices.Count)]
        $priority = 1 + $rnd.Next(3)
        $params = @{}
        if ($type -eq "STRESS") { $params = @{ seconds = 3 + $rnd.Next(6); memMb = 50 } }
        if ($type -eq "PRIME_COMPUTE") { $params = @{ limit = 500000 * (1 + $rnd.Next(6)) } }
        if ($big) { $mem = 5000; $cpu = 400; $params = @{ seconds = 3; memMb = 10 } }
        $work += [pscustomobject]@{
            Name = "$($type.ToLower())-$($i + 1)"; Type = $type; Cpu = $cpu; Mem = $mem
            Priority = $priority; Params = $params; Big = $big
        }
    }
    return $work
}

$work = New-Workload $TaskCount $Seed
$payloadDir = Join-Path ([IO.Path]::GetTempPath()) "marketplace-experiment"
New-Item -ItemType Directory -Force -Path $payloadDir | Out-Null
foreach ($t in $work) {
    $body = [ordered]@{
        name = $t.Name; type = $t.Type; requiredCpuMillis = $t.Cpu; requiredMemMb = $t.Mem
        priority = $t.Priority; timeoutSec = 60; maxRetries = 1; parameters = $t.Params
    } | ConvertTo-Json -Compress
    $t | Add-Member -NotePropertyName File -NotePropertyValue (Join-Path $payloadDir "$($t.Name).json")
    [IO.File]::WriteAllText($t.File, $body, (New-Object System.Text.UTF8Encoding($false)))
}
$multipart = @("CSV_STATS", "FILE_COMPRESS")
Write-Host ("Workload: {0} tasks, seed {1} ({2} rejected by design)" -f $work.Count, $Seed, @($work | Where-Object Big).Count)

# ------------------------------------------------------------------ API helpers

function Set-MktPolicy([string]$url, [string]$policy) {
    # a JSON string passed as a native argument loses its quotes in Windows PowerShell 5.1: use a file
    $file = Join-Path ([IO.Path]::GetTempPath()) "marketplace-policy-request.json"
    $body = @{ policy = $policy } | ConvertTo-Json -Compress
    [IO.File]::WriteAllText($file, $body, (New-Object System.Text.UTF8Encoding($false)))
    $out = curl.exe -s -X PUT -H "Authorization: Bearer $script:MktToken" -H "Content-Type: application/json" -d "@$file" "$url/api/policy"
    $p = $null
    try { $p = $out | ConvertFrom-Json } catch { throw "PUT /api/policy failed: $out" }
    if (-not $p -or $p.active -ne $policy) { throw "Policy was not switched to $policy : $out" }
}

function Get-AllTasks([string]$url) {
    $out = Invoke-MktGet $url "/api/tasks?page=0"
    return @($out)
}

function Wait-Idle([string]$url, [int]$timeoutSec) {
    $t0 = Get-Date
    $quiet = 0
    while (((Get-Date) - $t0).TotalSeconds -lt $timeoutSec) {
        $busy = 0
        foreach ($s in @("PENDING", "SCHEDULED", "RUNNING")) {
            $busy += @(Invoke-MktGet $url "/api/tasks?status=$s&page=0").Count
        }
        if ($busy -eq 0) { $quiet++; if ($quiet -ge 3) { return $true } } else { $quiet = 0 }
        Start-Sleep -Seconds 2
    }
    return $false
}

# ------------------------------------------------------------------ one run

function Invoke-Run([string]$url, [string]$policy, [int]$run) {
    Set-MktPolicy $url $policy
    if (-not (Wait-Idle $url $IdleTimeoutSec)) { throw "The cluster did not become idle within $IdleTimeoutSec s." }
    $workers = @(Invoke-MktGet $url "/api/workers" | Where-Object { $_.status -eq "ONLINE" } | ForEach-Object { $_.name })

    $ids = @()
    $t0 = Get-Date
    foreach ($t in $work) {
        if ($multipart -contains $t.Type) {
            $out = curl.exe -s -X POST -H "Authorization: Bearer $script:MktToken" -F "task=@$($t.File);type=application/json" -F "file=@$sampleCsv" "$url/api/tasks"
        } else {
            $out = curl.exe -s -X POST -H "Authorization: Bearer $script:MktToken" -H "Content-Type: application/json" -d "@$($t.File)" "$url/api/tasks"
        }
        $obj = $null
        try { $obj = $out | ConvertFrom-Json } catch { }
        if (-not $obj -or -not $obj.id) { throw "Task submit refused for $($t.Name): $out" }
        $ids += [long]$obj.id
    }
    Write-Host ("  [{0} run {1}] {2} tasks submitted in {3:N1} s, waiting for the drain..." -f $policy, $run, $ids.Count, ((Get-Date) - $t0).TotalSeconds)

    $t0 = Get-Date
    while (((Get-Date) - $t0).TotalSeconds -lt $DrainTimeoutSec) {
        $tasks = @(Get-AllTasks $url | Where-Object { $ids -contains $_.id })
        $open = @($tasks | Where-Object { $terminal -notcontains $_.status })
        if ($tasks.Count -eq $ids.Count -and $open.Count -eq 0) { break }
        Start-Sleep -Seconds 2
    }
    if ($open.Count -gt 0) { Write-Host ("  WARNING: {0} tasks still not terminal after {1} s" -f $open.Count, $DrainTimeoutSec) -ForegroundColor Yellow }

    # JSON ids come back as Int32 or Int64 depending on their size: use string keys so lookups always match
    $events = @{}
    foreach ($id in $ids) { $events["$id"] = @(Invoke-MktGet $url "/api/tasks/$id/events") }

    $submitted = @(); $started = @(); $finished = @(); $waits = @(); $sched = @(); $busy = @{}
    foreach ($w in $workers) { $busy[$w] = 0.0 }
    $completed = 0; $failed = 0; $rejected = 0; $retried = 0; $lost = 0
    foreach ($t in $tasks) {
        $sub = ToUtc $t.submittedAt
        if ($sub) { $submitted += $sub }
        $fin = ToUtc $t.finishedAt
        $evs = $events["$($t.id)"]
        if (-not $fin -and $evs.Count -gt 0) { $fin = ToUtc ($evs[-1].createdAt) }
        if ($fin) { $finished += $fin }
        $st = ToUtc $t.startedAt
        if ($st) {
            $started += $st
            if ($sub) { $waits += ($st - $sub).TotalSeconds }
        }
        $decision = @($evs | Where-Object { $_.eventType -eq "DECISION" } | Sort-Object createdAt | Select-Object -First 1)
        if ($decision.Count -eq 1 -and $sub) { $sched += ((ToUtc $decision[0].createdAt) - $sub).TotalSeconds }
        if ($st -and $fin -and $t.workerId -and $busy.ContainsKey($t.workerId)) {
            $busy[$t.workerId] += ($fin - $st).TotalSeconds
        }
        switch ($t.status) {
            "COMPLETED" { $completed++ }
            "FAILED" { $failed++ }
            "REJECTED" { $rejected++ }
        }
        if ($t.attempt -gt 1) { $retried++ }
        $lost += @($evs | Where-Object { $_.eventType -eq "LOST" }).Count
    }

    $makespan = 0.0
    if ($submitted.Count -gt 0 -and $finished.Count -gt 0) {
        $makespan = (((($finished | Measure-Object -Maximum).Maximum) - (($submitted | Measure-Object -Minimum).Minimum)).TotalSeconds)
    }
    $loadValues = @($workers | ForEach-Object { $busy[$_] })
    return [pscustomobject]@{
        policy = $policy; run = $run; tasks = $ids.Count
        makespan = $makespan; queueWait = (Mean $waits); loadSd = (Sd $loadValues)
        sched = (Mean $sched); completed = $completed; retried = $retried; rejected = $rejected; failed = $failed
        lost = $lost; workers = ($workers -join "|"); startedUtc = (Get-Date).ToUniversalTime().ToString("s", $inv)
    }
}

# ------------------------------------------------------------------ CSVs and charts

function Append-Run($r) {
    $header = "policy,run,tasks,makespan_s,mean_queue_wait_s,load_sd_s,avg_sched_s,completed,retried,rejected,failed,lost,tasks_rejected_by_design,workers,started_utc"
    if (-not (Test-Path $runsCsv)) { [IO.File]::WriteAllText($runsCsv, $header + "`n", (New-Object System.Text.UTF8Encoding($false))) }
    $line = @($r.policy, $r.run, $r.tasks, (Fmt $r.makespan), (Fmt $r.queueWait), (Fmt $r.loadSd), (Fmt $r.sched),
        $r.completed, $r.retried, $r.rejected, $r.failed, $r.lost, @($work | Where-Object Big).Count, $r.workers, $r.startedUtc) -join ","
    [IO.File]::AppendAllText($runsCsv, $line + "`n", (New-Object System.Text.UTF8Encoding($false)))
    Write-Host ("  [{0} run {1}] makespan {2:N1} s, queue wait {3:N1} s, load sd {4:N1} s, sched {5:N2} s, done {6}, retried {7}, rejected {8}, failed {9}, LOST {10}" -f `
        $r.policy, $r.run, $r.makespan, $r.queueWait, $r.loadSd, $r.sched, $r.completed, $r.retried, $r.rejected, $r.failed, $r.lost)
}

function Write-Summary() {
    $rows = @(Import-Csv $runsCsv)
    $metrics = @("makespan_s", "mean_queue_wait_s", "load_sd_s", "avg_sched_s")
    $summary = @()
    foreach ($policy in $Policies) {
        $mine = @($rows | Where-Object { $_.policy -eq $policy })
        if ($mine.Count -eq 0) { continue }
        $o = [ordered]@{ policy = $policy; runs = $mine.Count }
        foreach ($m in $metrics) {
            $vals = @($mine | ForEach-Object { [double]::Parse($_.$m, $inv) })
            $o[$m + "_mean"] = (Fmt (Mean $vals)); $o[$m + "_sd"] = (Fmt (Sd $vals))
        }
        $summary += [pscustomobject]$o
    }
    if ($summary.Count -eq 0) { return }
    $cols = @($summary[0].PSObject.Properties.Name)
    $sb = New-Object System.Text.StringBuilder
    [void]$sb.AppendLine(($cols -join ","))
    foreach ($s in $summary) { [void]$sb.AppendLine((@($cols | ForEach-Object { $s.$_ }) -join ",")) }
    [IO.File]::WriteAllText($summaryCsv, $sb.ToString(), (New-Object System.Text.UTF8Encoding($false)))
    Write-Host "Summary written: $summaryCsv"
    return $summary
}

function Write-Charts($summary) {
    if (-not $summary) { return }
    $charts = @(
        @{ Key = "makespan_s"; Title = "Makespan (s)"; Better = "lower" },
        @{ Key = "mean_queue_wait_s"; Title = "Mean queue wait (s)"; Better = "lower" },
        @{ Key = "load_sd_s"; Title = "Load spread across workers (s of busy time, sd)"; Better = "lower" },
        @{ Key = "avg_sched_s"; Title = "Average scheduling time (s)"; Better = "lower" }
    )
    $colors = @("#2563eb", "#16a34a", "#d97706")
    $blocks = @()
    foreach ($c in $charts) {
        $max = 0.01
        foreach ($s in $summary) { $v = [double]::Parse($s.($c.Key + "_mean"), $inv) + [double]::Parse($s.($c.Key + "_sd"), $inv); if ($v -gt $max) { $max = $v } }
        $bars = @(); $x = 90
        for ($i = 0; $i -lt $summary.Count; $i++) {
            $s = $summary[$i]
            $mean = [double]::Parse($s.($c.Key + "_mean"), $inv)
            $sd = [double]::Parse($s.($c.Key + "_sd"), $inv)
            $h = [int](($mean / $max) * 220); $w = 100
            $y = 260 - $h
            $top = $y - [int](($sd / $max) * 220); $bottom = $y + [int](($sd / $max) * 220)
            $bars += "<rect x='$x' y='$y' width='$w' height='$h' fill='$($colors[$i % 3])'></rect>"
            $bars += "<line x1='$($x + $w / 2)' y1='$top' x2='$($x + $w / 2)' y2='$bottom' stroke='#111' stroke-width='2'></line>"
            $bars += "<line x1='$($x + $w / 2 - 12)' y1='$top' x2='$($x + $w / 2 + 12)' y2='$top' stroke='#111' stroke-width='2'></line>"
            $bars += "<line x1='$($x + $w / 2 - 12)' y1='$bottom' x2='$($x + $w / 2 + 12)' y2='$bottom' stroke='#111' stroke-width='2'></line>"
            $bars += "<text x='$($x + $w / 2)' y='$($y - 10)' text-anchor='middle' font-size='12'>$($mean.ToString('F1', $inv))</text>"
            $bars += "<text x='$($x + $w / 2)' y='282' text-anchor='middle' font-size='11'>$($s.policy)</text>"
            $x += 160
        }
        $blocks += "<h2>$($c.Title)</h2><svg width='$($x + 20)' height='300'>$($bars -join '')</svg>"
    }
    $html = @"
<!doctype html><html><head><meta charset='utf-8'><title>Policy comparison</title>
<style>body{font-family:Segoe UI,Arial,sans-serif;margin:24px;color:#111}h1{font-size:22px}h2{font-size:15px;margin-top:28px}svg{border-bottom:1px solid #ccc}</style>
</head><body>
<h1>Scheduling policy comparison (mean over $($summary[0].runs) runs, whiskers = sample sd)</h1>
<p>Same seeded workload for every policy. Lower is better for every metric shown.</p>
$($blocks -join "`n")
</body></html>
"@
    [IO.File]::WriteAllText($chartsHtml, $html, (New-Object System.Text.UTF8Encoding($false)))
    Write-Host "Charts written: $chartsHtml"
}

# ------------------------------------------------------------------ main

foreach ($policy in $Policies) {
    for ($run = 1; $run -le $Runs; $run++) {
        $url = Get-MktLeader
        if (-not $url) { throw "No coordinator is leading: set MKT_USER / MKT_PASS (see UserSeeder.java)." }
        Write-Host ("[{0} run {1}/{2}] leader {3}" -f $policy, $run, $Runs, $url)
        $r = Invoke-Run $url $policy $run
        Append-Run $r
    }
}
$summary = Write-Summary
Write-Charts $summary
