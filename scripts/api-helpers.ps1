<#
.SYNOPSIS
  Shared helpers for the test scripts: log in to the coordinator API (JWT) and call it with the token.
  Dot-source it:  . (Join-Path $root "scripts\api-helpers.ps1")
.NOTES
  Set the login once per PowerShell window (use a seeded user, see UserSeeder.java):
      $env:MKT_USER = "<username>"
      $env:MKT_PASS = "<password>"
  The leader is found by logging in: the leader answers 200, the standby answers 503 (StandbyFilter).
  The token is kept in $script:MktToken. It is refreshed every time Get-MktLeader runs.
#>

$script:MktToken = $null

function Get-MktLeader {
    param([string[]]$Urls = @("http://localhost:8080", "http://localhost:8081"))
    if (-not $env:MKT_USER -or -not $env:MKT_PASS) {
        throw "Set the login first: `$env:MKT_USER = '<username>'; `$env:MKT_PASS = '<password>' (see UserSeeder.java)"
    }
    $body = @{ username = $env:MKT_USER; password = $env:MKT_PASS } | ConvertTo-Json -Compress
    foreach ($u in $Urls) {
        try {
            $r = Invoke-RestMethod -Uri "$u/api/auth/login" -Method Post -ContentType "application/json" -Body $body -TimeoutSec 3
            $t = $r.token
            if (-not $t) { $t = $r.accessToken }
            if (-not $t) { $t = $r.jwt }
            if ($t) { $script:MktToken = $t; return $u }
        } catch {
            $resp = $_.Exception.Response
            if ($resp -and [int]$resp.StatusCode -eq 401) {
                throw "Login refused (401): check MKT_USER / MKT_PASS against UserSeeder.java"
            }
            # 503 = standby, anything else = coordinator down: try the next one
        }
    }
    return $null
}

function Invoke-MktGet {
    param([string]$Url, [string]$Path)
    $out = curl.exe -s -H "Authorization: Bearer $script:MktToken" "$Url$Path"
    if (-not $out) { return $null }
    try { return ($out | ConvertFrom-Json) } catch { return $null }
}

function Submit-MktTask {
    param([string]$Url, [string]$File)
    $out = curl.exe -s -X POST -H "Authorization: Bearer $script:MktToken" -H "Content-Type: application/json" -d "@$File" "$Url/api/tasks"
    $obj = $null
    try { $obj = $out | ConvertFrom-Json } catch { }
    if (-not $obj -or -not $obj.id) { throw "Task submit refused. Server said: $out" }
    return $obj.id
}
