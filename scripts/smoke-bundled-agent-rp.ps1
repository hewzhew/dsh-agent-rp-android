[CmdletBinding()]
param(
    [string]$SourceDshRoot,
    [string]$BrowserExecutable,
    [int]$Port = 3093
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

if ($Port -lt 1 -or $Port -gt 65535) {
    throw "Invalid smoke port: $Port"
}

$AndroidRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$RuntimeManifest = Join-Path $AndroidRoot 'app\src\main\java\com\deepseekharness\app\RuntimeManifest.java'
$BuildRoot = [System.IO.Path]::GetFullPath((Join-Path $AndroidRoot 'build'))
$SmokeRoot = [System.IO.Path]::GetFullPath((Join-Path $BuildRoot 'bundled-agent-rp-smoke'))
$BehaviorSmoke = Join-Path $PSScriptRoot 'verify-bundled-agent-rp.mjs'
$ClientSmoke = Join-Path $PSScriptRoot 'verify-bundled-agent-rp-client.mjs'
$RecoverySmoke = Join-Path $PSScriptRoot 'verify-bundled-agent-rp-recovery.mjs'
$Node = (Get-Command node -ErrorAction Stop).Source

if (-not (Test-Path -LiteralPath $RuntimeManifest -PathType Leaf)) {
    throw "Android runtime manifest not found: $RuntimeManifest"
}
if (-not (Test-Path -LiteralPath $BehaviorSmoke -PathType Leaf)) {
    throw "Bundled Agent RP behavior smoke not found: $BehaviorSmoke"
}
if (-not (Test-Path -LiteralPath $ClientSmoke -PathType Leaf)) {
    throw "Bundled Agent RP Web client smoke not found: $ClientSmoke"
}
if (-not (Test-Path -LiteralPath $RecoverySmoke -PathType Leaf)) {
    throw "Bundled Agent RP recovery smoke not found: $RecoverySmoke"
}
if ((Split-Path -Parent $SmokeRoot) -ne $BuildRoot) {
    throw "Smoke directory escaped the Android build directory: $SmokeRoot"
}

function Read-RuntimeManifestString([string]$Name) {
    $source = Get-Content -Raw -LiteralPath $RuntimeManifest
    $pattern = 'public static final String\s+' + [regex]::Escape($Name) + '\s*=\s*"([^"]+)";'
    $match = [regex]::Match($source, $pattern, [System.Text.RegularExpressions.RegexOptions]::Singleline)
    if (-not $match.Success) {
        throw "RuntimeManifest string not found: $Name"
    }
    return $match.Groups[1].Value
}

function Test-SmokePortInUse {
    $client = [System.Net.Sockets.TcpClient]::new()
    try {
        $connect = $client.ConnectAsync('127.0.0.1', $Port)
        return $connect.Wait(250) -and $client.Connected
    } catch {
        return $false
    } finally {
        $client.Dispose()
    }
}

function Stop-SmokeServer([System.Diagnostics.Process]$Process) {
    if ($null -eq $Process -or $Process.HasExited) { return }
    Stop-Process -Id $Process.Id -ErrorAction SilentlyContinue
    if (-not $Process.WaitForExit(3000)) {
        Stop-Process -Id $Process.Id -Force -ErrorAction SilentlyContinue
        $Process.WaitForExit(3000) | Out-Null
    }
}

function Start-SmokeServer([string]$LogName) {
    return Start-Process -FilePath $Node `
        -ArgumentList (@($DshNodeArguments) + @($DshBin, '--profile', 'web',
            '--host', '127.0.0.1', '--port', [string]$Port) + @($DshLaunchArguments)) `
        -WorkingDirectory $DshWorkingDirectory `
        -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $Logs "$LogName.log") `
        -RedirectStandardError (Join-Path $Logs "$LogName.error.log") `
        -PassThru
}

function Wait-SmokeEndpoint([System.Diagnostics.Process]$Process, [string]$Label) {
    $deadline = [DateTime]::UtcNow.AddSeconds(90)
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($Process.HasExited) {
            throw "$Label exited with code $($Process.ExitCode)."
        }
        try {
            $response = Invoke-WebRequest -UseBasicParsing -Uri $Endpoint -TimeoutSec 2
            if ($response.StatusCode -eq 200 -and
                    $response.Headers['Content-Type'] -like 'application/json*') {
                $candidate = $response.Content | ConvertFrom-Json
                if ($candidate.format -eq 0 -and $null -ne $candidate.entries) {
                    return
                }
            }
        } catch {
        }
        Start-Sleep -Milliseconds 250
    }
    throw "$Label did not become ready within 90 seconds: $Endpoint"
}

function Wait-SmokePortReleased {
    $deadline = [DateTime]::UtcNow.AddSeconds(10)
    while ([DateTime]::UtcNow -lt $deadline) {
        if (-not (Test-SmokePortInUse)) { return }
        Start-Sleep -Milliseconds 100
    }
    throw "Smoke port $Port was not released after stopping the first DSH process."
}

function Test-ManifestVersion([string]$Path, [string]$ExpectedVersion) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $false }
    try {
        $manifest = Get-Content -Raw -LiteralPath $Path | ConvertFrom-Json
        return $manifest.version -eq $ExpectedVersion
    } catch {
        return $false
    }
}

function Resolve-SmokeBrowser {
    if ($BrowserExecutable) {
        return (Resolve-Path -LiteralPath $BrowserExecutable).Path
    }
    $candidates = @(
        'C:\Program Files\Google\Chrome\Application\chrome.exe',
        'C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe',
        'C:\Program Files (x86)\Google\Chrome\Application\chrome.exe'
    )
    $candidate = $candidates | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    if ($null -eq $candidate) {
        throw 'Chrome or Edge is required to verify the bundled Agent RP Web client.'
    }
    return $candidate
}

if (Test-SmokePortInUse) {
    throw "Port $Port is already in use."
}

$AssetName = Read-RuntimeManifestString 'AGENT_RP_ASSET'
$ExpectedVersion = Read-RuntimeManifestString 'AGENT_RP_PACKAGE_VERSION'
$ExpectedHash = Read-RuntimeManifestString 'AGENT_RP_SHA256'
$PinnedDshVersion = Read-RuntimeManifestString 'DSH_VERSION'
$AgentHostRunnerVersion = Read-RuntimeManifestString 'AGENT_HOST_RUNNER_VERSION'
$Asset = Join-Path $AndroidRoot "app\src\main\assets\$AssetName"
if (-not (Test-Path -LiteralPath $Asset -PathType Leaf)) {
    throw "Bundled Agent RP archive not found: $Asset"
}
$ActualHash = (Get-FileHash -LiteralPath $Asset -Algorithm SHA256).Hash.ToLowerInvariant()
if ($ActualHash -ne $ExpectedHash) {
    throw "Bundled Agent RP digest mismatch: expected $ExpectedHash, received $ActualHash"
}
$AgentHostAssets = @(
    @{
        ManifestName = 'AGENT_HOST_PACKAGE_ASSET'
        HashName = 'AGENT_HOST_PACKAGE_SHA256'
        Destination = 'package.json'
    },
    @{
        ManifestName = 'AGENT_HOST_LOCK_ASSET'
        HashName = 'AGENT_HOST_LOCK_SHA256'
        Destination = 'pnpm-lock.yaml'
    },
    @{
        ManifestName = 'AGENT_HOST_WORKSPACE_ASSET'
        HashName = 'AGENT_HOST_WORKSPACE_SHA256'
        Destination = 'pnpm-workspace.yaml'
    },
    @{
        ManifestName = 'AGENT_HOST_SESSION_PATCH_ASSET'
        HashName = 'AGENT_HOST_SESSION_PATCH_SHA256'
        Destination = 'patches\@deepseek-ai__dsh-session@0.1.1-rc.2.patch'
    }
)
foreach ($entry in $AgentHostAssets) {
    $entry.AssetName = Read-RuntimeManifestString $entry.ManifestName
    $entry.ExpectedHash = Read-RuntimeManifestString $entry.HashName
    $entry.Source = Join-Path $AndroidRoot "app\src\main\assets\$($entry.AssetName)"
    if (-not (Test-Path -LiteralPath $entry.Source -PathType Leaf)) {
        throw "Agent Host runner asset not found: $($entry.Source)"
    }
    $entry.ActualHash = (Get-FileHash -LiteralPath $entry.Source -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($entry.ActualHash -ne $entry.ExpectedHash) {
        throw "Agent Host runner digest mismatch for $($entry.AssetName): expected $($entry.ExpectedHash), received $($entry.ActualHash)"
    }
}
$Browser = Resolve-SmokeBrowser

if (Test-Path -LiteralPath $SmokeRoot) {
    Remove-Item -LiteralPath $SmokeRoot -Recurse -Force
}
$SmokeDshHome = Join-Path $SmokeRoot 'home'
$Logs = Join-Path $SmokeRoot 'logs'
New-Item -ItemType Directory -Path $SmokeDshHome, $Logs | Out-Null

$DshNodeArguments = @()
$DshLaunchArguments = @()
if ($SourceDshRoot) {
    $DshWorkingDirectory = (Resolve-Path -LiteralPath $SourceDshRoot).Path
    $DshBin = Join-Path $DshWorkingDirectory 'apps\cli\src\bin.ts'
    $DshNodeArguments = @('--import', 'tsx/esm')
    $DshRuntimeLabel = "source:$DshWorkingDirectory"
    if (-not (Test-Path -LiteralPath $DshBin -PathType Leaf)) {
        throw "DSH source CLI not found: $DshBin"
    }
} else {
    $DshLaunchArguments = @('--no-open')
    $AgentHostRuntimeRoot = [System.IO.Path]::GetFullPath(
        (Join-Path $BuildRoot "agent-host-runner\$AgentHostRunnerVersion"))
    $AgentHostRuntimeParent = [System.IO.Path]::GetFullPath(
        (Join-Path $BuildRoot 'agent-host-runner'))
    if ((Split-Path -Parent $AgentHostRuntimeRoot) -ne $AgentHostRuntimeParent) {
        throw "Agent Host runtime escaped its cache directory: $AgentHostRuntimeRoot"
    }
    $DshWorkingDirectory = Join-Path $AgentHostRuntimeRoot 'node_modules\@deepseek-ai\dsh'
    $DshManifest = Join-Path $DshWorkingDirectory 'package.json'
    $DshBin = Join-Path $DshWorkingDirectory 'lib\bin.js'
    $PnpmVirtualStore = Join-Path $AgentHostRuntimeRoot 'node_modules\.pnpm'
    $AgentHostMarker = Join-Path $AgentHostRuntimeRoot '.agent-rp-host-capability'
    $CachedRunnerVersion = if (Test-Path -LiteralPath $AgentHostMarker -PathType Leaf) {
        (Get-Content -Raw -LiteralPath $AgentHostMarker).Trim()
    } else {
        $null
    }
    if (-not (Test-ManifestVersion $DshManifest $PinnedDshVersion) -or
            -not (Test-Path -LiteralPath $DshBin -PathType Leaf) -or
            -not (Test-Path -LiteralPath $PnpmVirtualStore -PathType Container) -or
            $CachedRunnerVersion -ne $AgentHostRunnerVersion) {
        if (Test-Path -LiteralPath $AgentHostRuntimeRoot) {
            Remove-Item -LiteralPath $AgentHostRuntimeRoot -Recurse -Force
        }
        New-Item -ItemType Directory -Path $AgentHostRuntimeRoot,
            (Join-Path $AgentHostRuntimeRoot 'patches') | Out-Null
        foreach ($entry in $AgentHostAssets) {
            Copy-Item -LiteralPath $entry.Source `
                -Destination (Join-Path $AgentHostRuntimeRoot $entry.Destination)
        }
        $Pnpm = (Get-Command pnpm.cmd -ErrorAction Stop).Source
        & $Pnpm --dir $AgentHostRuntimeRoot install --frozen-lockfile `
            --reporter=append-only *> (Join-Path $Logs 'runtime-install.log')
        if ($LASTEXITCODE -ne 0 -or
                -not (Test-ManifestVersion $DshManifest $PinnedDshVersion) -or
                -not (Test-Path -LiteralPath $DshBin -PathType Leaf) -or
                -not (Test-Path -LiteralPath $PnpmVirtualStore -PathType Container)) {
            throw "Installing Android's pinned Agent Host runner failed: $AgentHostRunnerVersion"
        }
    }
    $DshRuntimeLabel = "agent-host:$AgentHostRunnerVersion (DSH $PinnedDshVersion)"
}

Push-Location $DshWorkingDirectory
try {
    $AgentHostCapability = & $Node --input-type=module --eval `
        "import { Session } from '@deepseek-ai/dsh-session'; process.stdout.write(typeof Session.prototype.appendIgnorable)"
    if ($LASTEXITCODE -ne 0 -or $AgentHostCapability -ne 'function') {
        throw "DSH runtime lacks Session.prototype.appendIgnorable: $DshRuntimeLabel"
    }
    if (-not $SourceDshRoot) {
        Set-Content -NoNewline -LiteralPath $AgentHostMarker -Value $AgentHostRunnerVersion
    }
} finally {
    Pop-Location
}

$PreviousDshHome = $env:DSH_HOME
$Server = $null
$Origin = "http://127.0.0.1:$Port"
$Endpoint = "$Origin/api/agent-rp/characters"
$Timer = [System.Diagnostics.Stopwatch]::StartNew()
try {
    $env:DSH_HOME = $SmokeDshHome
    Push-Location $DshWorkingDirectory
    try {
        & $Node @DshNodeArguments $DshBin plugin --profile web add $Asset `
            *> (Join-Path $Logs 'install.log')
        if ($LASTEXITCODE -ne 0) {
            throw 'Installing the bundled Agent RP archive into the isolated profile failed.'
        }
    } finally {
        Pop-Location
    }

    $InstalledManifest = Join-Path $SmokeDshHome 'profiles\web\node_modules\@dsh-external\dsh-agent-rp\package.json'
    $Installed = Get-Content -Raw -LiteralPath $InstalledManifest | ConvertFrom-Json
    if ($Installed.name -ne '@dsh-external/dsh-agent-rp' -or $Installed.version -ne $ExpectedVersion) {
        throw "Installed Agent RP identity mismatch: $($Installed.name)@$($Installed.version)"
    }

    $Server = Start-SmokeServer 'server'
    Wait-SmokeEndpoint $Server 'Bundled Agent RP server'

    $WorkspacePath = Join-Path $SmokeRoot 'workspace'
    $BehaviorLog = Join-Path $Logs 'behavior.log'
    & $Node $BehaviorSmoke --origin $Origin --workspace $WorkspacePath *> $BehaviorLog
    if ($LASTEXITCODE -ne 0) {
        throw 'Bundled Agent RP Tavern behavior smoke failed.'
    }
    $Behavior = Get-Content -Raw -LiteralPath $BehaviorLog | ConvertFrom-Json
    if ($Behavior.format -ne 0 -or $Behavior.worldInfoEntries -ne 1 -or
            @($Behavior.launchedSessions).Count -ne 2 -or
            -not ($Behavior.sourceSessionId -is [string]) -or
            -not ($Behavior.characterId -is [string]) -or
            -not ($Behavior.presetId -is [string]) -or
            -not ($Behavior.selectedGreeting -is [string]) -or
            -not ($Behavior.stateSessionId -is [string]) -or
            $Behavior.stateCommand -ne $true) {
        throw 'Bundled Agent RP behavior smoke returned an invalid summary.'
    }

    $BrowserProfile = Join-Path $SmokeRoot 'chromium-profile'
    $ClientLog = Join-Path $Logs 'client.log'
    $BrowserTimer = [System.Diagnostics.Stopwatch]::StartNew()
    & $Node $ClientSmoke --origin $Origin --browser $Browser --profile $BrowserProfile `
        --source-session $Behavior.sourceSessionId --character-id $Behavior.characterId `
        --preset-id $Behavior.presetId --expected-greeting $Behavior.selectedGreeting *> $ClientLog
    $BrowserTimer.Stop()
    if ($LASTEXITCODE -ne 0) {
        throw 'Bundled Agent RP Web client browser probe failed.'
    }
    $Client = Get-Content -Raw -LiteralPath $ClientLog | ConvertFrom-Json
    if ($Client.format -ne 0 -or $Client.destination -ne $true -or $Client.workbench -ne $true -or
            $Client.sidebarSlot -ne 'footer-action' -or $Client.roleplayLaunch -ne $true -or
            -not ($Client.sessionId -is [string])) {
        throw 'Published DSH did not mount the Agent RP Web client from the APK bundle.'
    }

    Stop-SmokeServer $Server
    $Server = $null
    Wait-SmokePortReleased
    $RecoveryTimer = [System.Diagnostics.Stopwatch]::StartNew()
    $Server = Start-SmokeServer 'server-recovery'
    Wait-SmokeEndpoint $Server 'Recovered Agent RP server'
    $RecoveryLog = Join-Path $Logs 'recovery.log'
    & $Node $RecoverySmoke --origin $Origin --session-id $Client.sessionId `
        --character-id $Behavior.characterId --preset-id $Behavior.presetId `
        --expected-greeting $Behavior.selectedGreeting --state-session-id $Behavior.stateSessionId `
        *> $RecoveryLog
    $RecoveryTimer.Stop()
    if ($LASTEXITCODE -ne 0) {
        throw 'Bundled Agent RP recovery smoke failed after restarting DSH.'
    }
    $Recovery = Get-Content -Raw -LiteralPath $RecoveryLog | ConvertFrom-Json
    if ($Recovery.format -ne 0 -or $Recovery.recovered -ne $true -or
            $Recovery.stateRecovered -ne $true -or
            $Recovery.sessionId -ne $Client.sessionId) {
        throw 'Bundled Agent RP recovery smoke returned an invalid summary.'
    }

    $Timer.Stop()
    Write-Host "Bundled Agent RP smoke passed: $ExpectedVersion"
    Write-Host "DSH runtime: $DshRuntimeLabel"
    Write-Host "Endpoint: $Endpoint"
    Write-Host "Web client DOM ready: $($BrowserTimer.ElapsedMilliseconds) ms"
    Write-Host "DSH restart + persisted roleplay recovery: $($RecoveryTimer.ElapsedMilliseconds) ms"
    Write-Host "Profile install + cold start + Tavern migration launches: $($Timer.ElapsedMilliseconds) ms"
    Write-Host "Logs: $Logs"
} catch {
    $Timer.Stop()
    @('server.error.log', 'server-recovery.error.log', 'behavior.log', 'client.log', 'recovery.log') |
        ForEach-Object {
            $errorLog = Join-Path $Logs $_
            if (Test-Path -LiteralPath $errorLog) {
                Write-Error ((Get-Content -LiteralPath $errorLog -Tail 80) -join [Environment]::NewLine) `
                    -ErrorAction Continue
            }
        }
    throw
} finally {
    Stop-SmokeServer $Server
    if ($null -eq $PreviousDshHome) {
        Remove-Item Env:DSH_HOME -ErrorAction SilentlyContinue
    } else {
        $env:DSH_HOME = $PreviousDshHome
    }
}
