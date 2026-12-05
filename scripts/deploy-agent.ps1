<#
.SYNOPSIS
  Ship the worker to the Linux node over SSH and (re)start it. Windows PowerShell version of deploy-agent.sh.
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\deploy-agent.ps1 -Target ubuntu@192.168.1.50 -Install -HostIp 192.168.1.11
  powershell -ExecutionPolicy Bypass -File scripts\deploy-agent.ps1 -Target ubuntu@192.168.1.50
.NOTES
  -Target is your VM login and address. -HostIp is the LAN address of THIS Windows machine (ipconfig),
  where Docker publishes the broker (61616) and the coordinator (8080).
  The jar comes from the Docker image marketplace-worker, so build the images first.
#>
param(
    [Parameter(Mandatory = $true)][string]$Target,
    [switch]$Install,
    [string]$HostIp = "",
    [string]$Name = "w3",
    [string]$Dept = "C",
    [int]$Cpu = 1500,
    [int]$Mem = 1536,
    [int]$Slots = 2
)

$ErrorActionPreference = "Stop"

if ($Target -cmatch "VM_IP") { throw "Replace -Target with the real login and address of your VM, e.g. ubuntu@192.168.1.50" }
if ($Install -and -not $HostIp) { throw "-HostIp is required with -Install (the LAN IP of this Windows machine)" }

$root = Split-Path -Parent $PSScriptRoot
$stage = Join-Path $env:TEMP ("marketplace-" + [guid]::NewGuid().ToString("N"))
$remote = "/tmp/marketplace-install"
New-Item -ItemType Directory -Path $stage | Out-Null

function Run([string]$what, [scriptblock]$cmd) {
    & $cmd
    if ($LASTEXITCODE -ne 0) { throw "$what failed (exit code $LASTEXITCODE)" }
}

try {
    Write-Host "[deploy] taking worker.jar and lib/ from the image marketplace-worker"
    $cid = (docker create marketplace-worker).Trim()
    if (-not $cid) { throw "docker create failed: build the images first (docker compose -f deploy/docker-compose.yml up -d --build)" }
    Run "docker cp worker.jar" { docker cp "${cid}:/app/worker.jar" "$stage\worker.jar" }
    Run "docker cp lib" { docker cp "${cid}:/app/lib" "$stage\lib" }
    docker rm $cid | Out-Null

    if ($Install) {
        $pkg = Join-Path $stage "pkg"
        New-Item -ItemType Directory -Path "$pkg\jar", "$pkg\deploy" | Out-Null
        Copy-Item "$stage\worker.jar" "$pkg\jar\worker.jar"
        Copy-Item "$stage\lib" "$pkg\jar\lib" -Recurse
        Copy-Item "$root\scripts" "$pkg\scripts" -Recurse
        Copy-Item "$root\deploy\linux" "$pkg\deploy\linux" -Recurse

        # Linux needs LF line endings; a Windows checkout may have CRLF
        $utf8 = New-Object System.Text.UTF8Encoding($false)
        Get-ChildItem "$pkg\scripts", "$pkg\deploy" -Recurse -File | ForEach-Object {
            $text = [IO.File]::ReadAllText($_.FullName)
            [IO.File]::WriteAllText($_.FullName, $text.Replace("`r`n", "`n"), $utf8)
        }

        Write-Host "[deploy] uploading the installation package to ${Target}:$remote"
        Run "ssh mkdir" { ssh $Target "rm -rf $remote && mkdir -p $remote" }
        Run "scp" { scp -r "$pkg\jar" "$pkg\scripts" "$pkg\deploy" "${Target}:$remote/" }

        $opts = "--host-ip $HostIp --name $Name --dept $Dept --cpu $Cpu --mem $Mem --slots $Slots"
        Write-Host "[deploy] installing (sudo will ask for the VM password)"
        Run "install" { ssh -t $Target "sudo bash $remote/scripts/install-worker.sh $opts" }
    }
    else {
        Write-Host "[deploy] uploading the new jar to $Target"
        Run "ssh mkdir" { ssh $Target "rm -rf $remote/jar && mkdir -p $remote/jar" }
        Run "scp" { scp -r "$stage\worker.jar" "$stage\lib" "${Target}:$remote/jar/" }
        Run "restart" { ssh -t $Target "sudo install -m 0644 $remote/jar/worker.jar /opt/marketplace/worker.jar && sudo rm -rf /opt/marketplace/lib && sudo cp -r $remote/jar/lib /opt/marketplace/lib && sudo chmod -R a+rX /opt/marketplace && sudo systemctl restart marketplace-agent && sleep 3 && systemctl is-active marketplace-agent" }
    }
    Write-Host "[deploy] done"
}
finally {
    Remove-Item -Recurse -Force $stage -ErrorAction SilentlyContinue
}
