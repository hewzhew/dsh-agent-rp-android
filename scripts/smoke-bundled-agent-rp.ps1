[CmdletBinding()]
param(
    [string]$SourceDshRoot,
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
$Node = (Get-Command node -ErrorAction Stop).Source

if (-not (Test-Path -LiteralPath $RuntimeManifest -PathType Leaf)) {
    throw "Android runtime manifest not found: $RuntimeManifest"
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

function Test-ManifestVersion([string]$Path, [string]$ExpectedVersion) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $false }
    try {
        $manifest = Get-Content -Raw -LiteralPath $Path | ConvertFrom-Json
        return $manifest.version -eq $ExpectedVersion
    } catch {
        return $false
    }
}

if (Test-SmokePortInUse) {
    throw "Port $Port is already in use."
}

$AssetName = Read-RuntimeManifestString 'AGENT_RP_ASSET'
$ExpectedVersion = Read-RuntimeManifestString 'AGENT_RP_PACKAGE_VERSION'
$ExpectedHash = Read-RuntimeManifestString 'AGENT_RP_SHA256'
$PinnedDshVersion = Read-RuntimeManifestString 'DSH_VERSION'
$Asset = Join-Path $AndroidRoot "app\src\main\assets\$AssetName"
if (-not (Test-Path -LiteralPath $Asset -PathType Leaf)) {
    throw "Bundled Agent RP archive not found: $Asset"
}
$ActualHash = (Get-FileHash -LiteralPath $Asset -Algorithm SHA256).Hash.ToLowerInvariant()
if ($ActualHash -ne $ExpectedHash) {
    throw "Bundled Agent RP digest mismatch: expected $ExpectedHash, received $ActualHash"
}

if (Test-Path -LiteralPath $SmokeRoot) {
    Remove-Item -LiteralPath $SmokeRoot -Recurse -Force
}
$SmokeDshHome = Join-Path $SmokeRoot 'home'
$Logs = Join-Path $SmokeRoot 'logs'
New-Item -ItemType Directory -Path $SmokeDshHome, $Logs | Out-Null

$DshNodeArguments = @()
if ($SourceDshRoot) {
    $DshWorkingDirectory = (Resolve-Path -LiteralPath $SourceDshRoot).Path
    $DshBin = Join-Path $DshWorkingDirectory 'apps\cli\src\bin.ts'
    $DshNodeArguments = @('--import', 'tsx/esm')
    $DshRuntimeLabel = "source:$DshWorkingDirectory"
    if (-not (Test-Path -LiteralPath $DshBin -PathType Leaf)) {
        throw "DSH source CLI not found: $DshBin"
    }
} else {
    $PublishedRuntimeRoot = [System.IO.Path]::GetFullPath(
        (Join-Path $BuildRoot "published-dsh\$PinnedDshVersion"))
    $PublishedRuntimeParent = [System.IO.Path]::GetFullPath(
        (Join-Path $BuildRoot 'published-dsh'))
    if ((Split-Path -Parent $PublishedRuntimeRoot) -ne $PublishedRuntimeParent) {
        throw "Published DSH runtime escaped its cache directory: $PublishedRuntimeRoot"
    }
    $DshWorkingDirectory = Join-Path $PublishedRuntimeRoot 'node_modules\@deepseek-ai\dsh'
    $DshManifest = Join-Path $DshWorkingDirectory 'package.json'
    $DshBin = Join-Path $DshWorkingDirectory 'lib\bin.js'
    if (-not (Test-ManifestVersion $DshManifest $PinnedDshVersion) -or
            -not (Test-Path -LiteralPath $DshBin -PathType Leaf)) {
        if (Test-Path -LiteralPath $PublishedRuntimeRoot) {
            Remove-Item -LiteralPath $PublishedRuntimeRoot -Recurse -Force
        }
        New-Item -ItemType Directory -Path $PublishedRuntimeRoot | Out-Null
        $Npm = (Get-Command npm.cmd -ErrorAction Stop).Source
        & $Npm install --prefix $PublishedRuntimeRoot --no-save --no-package-lock --force `
            "@deepseek-ai/dsh@$PinnedDshVersion" *> (Join-Path $Logs 'runtime-install.log')
        if ($LASTEXITCODE -ne 0 -or
                -not (Test-ManifestVersion $DshManifest $PinnedDshVersion) -or
                -not (Test-Path -LiteralPath $DshBin -PathType Leaf)) {
            throw "Installing Android's pinned DSH runtime failed: $PinnedDshVersion"
        }
    }
    $DshRuntimeLabel = "published:@deepseek-ai/dsh@$PinnedDshVersion"
}

$PreviousDshHome = $env:DSH_HOME
$Server = $null
$Endpoint = "http://127.0.0.1:$Port/api/agent-rp/characters"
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

    $Server = Start-Process -FilePath $Node `
        -ArgumentList (@($DshNodeArguments) + @($DshBin, '--profile', 'web',
            '--host', '127.0.0.1', '--port', [string]$Port)) `
        -WorkingDirectory $DshWorkingDirectory `
        -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $Logs 'server.log') `
        -RedirectStandardError (Join-Path $Logs 'server.error.log') `
        -PassThru

    $Deadline = [DateTime]::UtcNow.AddSeconds(90)
    $Response = $null
    $Payload = $null
    while ([DateTime]::UtcNow -lt $Deadline) {
        if ($Server.HasExited) {
            throw "Bundled Agent RP server exited with code $($Server.ExitCode)."
        }
        try {
            $Response = Invoke-WebRequest -UseBasicParsing -Uri $Endpoint -TimeoutSec 2
            if ($Response.StatusCode -eq 200 -and
                    $Response.Headers['Content-Type'] -like 'application/json*') {
                $Candidate = $Response.Content | ConvertFrom-Json
                if ($Candidate.format -eq 0 -and $null -ne $Candidate.entries) {
                    $Payload = $Candidate
                    break
                }
            }
        } catch {
        }
        Start-Sleep -Milliseconds 250
    }
    if ($null -eq $Payload) {
        throw "Bundled Agent RP endpoint did not become ready within 90 seconds: $Endpoint"
    }

    $Timer.Stop()
    Write-Host "Bundled Agent RP smoke passed: $ExpectedVersion"
    Write-Host "DSH runtime: $DshRuntimeLabel"
    Write-Host "Endpoint: $Endpoint"
    Write-Host "Install + cold start: $($Timer.ElapsedMilliseconds) ms"
    Write-Host "Logs: $Logs"
} catch {
    $Timer.Stop()
    $ServerError = Join-Path $Logs 'server.error.log'
    if (Test-Path -LiteralPath $ServerError) {
        Write-Error ((Get-Content -LiteralPath $ServerError -Tail 80) -join [Environment]::NewLine) -ErrorAction Continue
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
