[CmdletBinding()]
param(
    [string]$DshRoot = (Join-Path $PSScriptRoot '..\..\dsh'),
    [string]$AgentRpRoot = (Join-Path $PSScriptRoot '..\..\dsh-agent-rp')
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$DevPort = 3092
$AndroidRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$DshRoot = (Resolve-Path -LiteralPath $DshRoot).Path
$AgentRpRoot = (Resolve-Path -LiteralPath $AgentRpRoot).Path
$DevHome = Join-Path $AndroidRoot 'build\agent-rp-dev-home'
$LogDir = Join-Path $AndroidRoot 'build\agent-rp-dev-logs'
$Node = (Get-Command node -ErrorAction Stop).Source
$DshBin = Join-Path $DshRoot 'apps\cli\src\bin.ts'
$TsdownBin = Join-Path $AgentRpRoot 'node_modules\tsdown\dist\run.mjs'
$DevPatch = Join-Path $AndroidRoot 'runtime\agent-rp-dev.cordis.patch.yml'
$Endpoint = "http://127.0.0.1:$DevPort/api/agent-rp/characters"

if (-not (Test-Path -LiteralPath $DshBin -PathType Leaf)) {
    throw "DSH source CLI not found: $DshBin"
}
if (-not (Test-Path -LiteralPath $TsdownBin -PathType Leaf)) {
    throw "Agent RP dependencies are missing. Run pnpm install in $AgentRpRoot"
}
if (-not (Test-Path -LiteralPath $DevPatch -PathType Leaf)) {
    throw "Android development profile patch not found: $DevPatch"
}

New-Item -ItemType Directory -Force -Path $DevHome, $LogDir | Out-Null

function Test-DevPortInUse {
    $client = [System.Net.Sockets.TcpClient]::new()
    try {
        $connect = $client.ConnectAsync('127.0.0.1', $DevPort)
        return $connect.Wait(250) -and $client.Connected
    } catch {
        return $false
    } finally {
        $client.Dispose()
    }
}

function Stop-TrackedProcess([System.Diagnostics.Process]$Process) {
    if ($null -eq $Process -or $Process.HasExited) { return }
    Stop-Process -Id $Process.Id -ErrorAction SilentlyContinue
    if (-not $Process.WaitForExit(3000)) {
        & taskkill.exe /PID $Process.Id /T /F *> $null
    }
}

function Find-Adb {
    $command = Get-Command adb -ErrorAction SilentlyContinue
    if ($null -ne $command) { return $command.Source }
    foreach ($root in @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME)) {
        if ([string]::IsNullOrWhiteSpace($root)) { continue }
        $candidate = Join-Path $root 'platform-tools\adb.exe'
        if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
    }
    $properties = Join-Path $AndroidRoot 'local.properties'
    if (Test-Path -LiteralPath $properties) {
        $line = Get-Content -LiteralPath $properties |
            Where-Object { $_ -match '^sdk\.dir=' } |
            Select-Object -First 1
        if ($null -ne $line) {
            $sdk = ($line -replace '^sdk\.dir=', '') -replace '\\:', ':' -replace '\\\\', '\'
            $candidate = Join-Path $sdk 'platform-tools\adb.exe'
            if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
        }
    }
    return $null
}

if (Test-DevPortInUse) {
    throw "Port $DevPort is already in use. Stop the existing development server before starting this one."
}

$PreviousDshHome = $env:DSH_HOME
$Watcher = $null
$Server = $null
try {
    $env:DSH_HOME = $DevHome
    Push-Location $DshRoot
    try {
        & $Node --import tsx/esm $DshBin plugin --profile web add "link:$AgentRpRoot"
        if ($LASTEXITCODE -ne 0) { throw 'Failed to link Agent RP into the isolated web profile.' }
    } finally {
        Pop-Location
    }

    $Watcher = Start-Process -FilePath $Node `
        -ArgumentList @($TsdownBin, '--watch') `
        -WorkingDirectory $AgentRpRoot `
        -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $LogDir 'agent-rp-watch.log') `
        -RedirectStandardError (Join-Path $LogDir 'agent-rp-watch.error.log') `
        -PassThru

    $Server = Start-Process -FilePath $Node `
        -ArgumentList @('--import', 'tsx/esm', $DshBin, '--profile', 'web',
            '--patch', $DevPatch, '--host', '127.0.0.1', '--port', [string]$DevPort) `
        -WorkingDirectory $DshRoot `
        -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $LogDir 'dsh-web.log') `
        -RedirectStandardError (Join-Path $LogDir 'dsh-web.error.log') `
        -PassThru

    $deadline = [DateTime]::UtcNow.AddSeconds(90)
    $ready = $false
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($Watcher.HasExited) { throw "Agent RP watcher exited with code $($Watcher.ExitCode)." }
        if ($Server.HasExited) { throw "DSH Web exited with code $($Server.ExitCode)." }
        try {
            $response = Invoke-WebRequest -UseBasicParsing -Uri $Endpoint -TimeoutSec 2
            if ($response.StatusCode -eq 200 -and
                    $response.Headers['Content-Type'] -like 'application/json*') {
                $payload = $response.Content | ConvertFrom-Json
                if ($payload.format -eq 0 -and $null -ne $payload.entries) {
                    $ready = $true
                    break
                }
            }
        } catch {
        }
        Start-Sleep -Milliseconds 500
    }
    if (-not $ready) { throw "Agent RP endpoint did not become ready within 90 seconds: $Endpoint" }

    $Adb = Find-Adb
    if ($null -ne $Adb) {
        $devices = @(& $Adb devices | Select-String "`tdevice$")
        if ($devices.Count -eq 1) {
            & $Adb reverse "tcp:$DevPort" "tcp:$DevPort" | Out-Null
            Write-Host "USB reverse is active: device tcp:$DevPort -> desktop tcp:$DevPort"
        } else {
            Write-Host 'USB reverse was skipped because exactly one ready Android device was not found.'
        }
    } else {
        Write-Host 'adb was not found; the desktop browser remains usable.'
    }

    Write-Host "Agent RP development service is ready: http://127.0.0.1:$DevPort/"
    Write-Host "Using the real linked package: $AgentRpRoot"
    Write-Host 'Source changes rebuild and reload through DSH client HMR. Press Ctrl+C to stop both processes.'

    while (-not $Watcher.HasExited -and -not $Server.HasExited) {
        Start-Sleep -Seconds 1
    }
    if ($Watcher.HasExited) { throw "Agent RP watcher exited with code $($Watcher.ExitCode)." }
    throw "DSH Web exited with code $($Server.ExitCode)."
} finally {
    if ($null -eq $PreviousDshHome) {
        Remove-Item Env:DSH_HOME -ErrorAction SilentlyContinue
    } else {
        $env:DSH_HOME = $PreviousDshHome
    }
    Stop-TrackedProcess $Server
    Stop-TrackedProcess $Watcher
}
