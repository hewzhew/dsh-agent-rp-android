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

function Invoke-SmokeJson(
    [string]$Uri,
    [string]$Origin,
    [string]$Method = 'GET',
    [object]$Body = $null
) {
    $arguments = @{
        UseBasicParsing = $true
        Uri = $Uri
        Method = $Method
        TimeoutSec = 10
        Headers = @{ accept = 'application/json'; origin = $Origin }
    }
    if ($null -ne $Body) {
        $arguments.ContentType = 'application/json'
        $arguments.Body = [System.Text.Encoding]::UTF8.GetBytes(
            ($Body | ConvertTo-Json -Depth 16 -Compress))
    }
    $response = Invoke-WebRequest @arguments
    if ($response.StatusCode -ne 200 -or
            $response.Headers['Content-Type'] -notlike 'application/json*') {
        throw "Smoke request did not return JSON success: $Method $Uri"
    }
    return $response.Content | ConvertFrom-Json
}

function Invoke-SmokeRpc([string]$Origin, [string]$Method, [object]$Payload) {
    $envelope = Invoke-SmokeJson -Uri "$Origin/api/$Method" -Origin $Origin -Method 'POST' -Body ([ordered]@{
        type = 'client-request'
        rpcId = "bundled-agent-rp-$Method"
        method = $Method
        payload = $Payload
    })
    if ($envelope.result.ok -ne $true) {
        throw "DSH RPC failed during bundled Agent RP smoke: $Method - $($envelope.result.error.message)"
    }
    return $envelope.result.value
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

    $SelectedGreeting = 'The reusable character resource is ready.'
    $Card = [ordered]@{
        spec = 'chara_card_v2'
        spec_version = '2.0'
        data = [ordered]@{
            name = 'Android assembly smoke'
            description = 'Synthetic SillyTavern card used only inside an isolated smoke profile.'
            personality = 'Deterministic.'
            scenario = 'Bundled runtime verification.'
            first_mes = 'Agent RP is running independently.'
            mes_example = ''
            creator_notes = ''
            system_prompt = ''
            post_history_instructions = ''
            alternate_greetings = @($SelectedGreeting)
            tags = @('smoke')
            creator = 'dsh-android'
            character_version = '1.0'
            extensions = [ordered]@{}
        }
    }
    $Import = Invoke-SmokeJson -Uri "$Endpoint/import?filename=android-assembly-smoke.json" `
        -Origin $Origin -Method 'POST' -Body $Card
    if ($Import.format -ne 0 -or $Import.outcome -ne 'created' -or
            $Import.entry.name -ne 'Android assembly smoke' -or
            -not ($Import.entry.id -is [string])) {
        throw 'Bundled Agent RP could not import a synthetic SillyTavern character resource.'
    }
    $CharacterId = $Import.entry.id
    $Library = Invoke-SmokeJson -Uri $Endpoint -Origin $Origin
    if (-not @($Library.entries | Where-Object { $_.id -eq $CharacterId })) {
        throw 'Imported SillyTavern character was not retained in the Agent RP library.'
    }

    $WorkspacePath = Join-Path $SmokeRoot 'workspace'
    New-Item -ItemType Directory -Path $WorkspacePath | Out-Null
    $Workspace = Invoke-SmokeRpc -Origin $Origin -Method 'workspace.create' -Payload ([ordered]@{
        path = $WorkspacePath
    })
    $WorkspaceId = $Workspace.workspace.workspaceId
    if (-not ($WorkspaceId -is [string]) -or $WorkspaceId -eq '') {
        throw 'Bundled DSH did not create the isolated smoke Workspace.'
    }
    $SourceSession = Invoke-SmokeRpc -Origin $Origin -Method 'session.create' -Payload ([ordered]@{
        workspaceId = $WorkspaceId
    })
    if (-not ($SourceSession.sessionId -is [string]) -or $SourceSession.sessionId -eq '') {
        throw 'Bundled DSH did not create the source Session for Agent RP launch.'
    }
    $Launch = Invoke-SmokeJson -Uri "$Origin/api/agent-rp/sessions" -Origin $Origin -Method 'POST' -Body ([ordered]@{
        format = 0
        sourceSessionId = $SourceSession.sessionId
        kind = 'character'
        characterId = $CharacterId
        greetingIndex = 1
    })
    if ($Launch.format -ne 0 -or -not ($Launch.sessionId -is [string]) -or
            $Launch.sessionId -eq '' -or $Launch.title -ne 'Android assembly smoke') {
        throw 'Bundled Agent RP did not launch a Session from the retained character resource.'
    }
    $History = Invoke-SmokeRpc -Origin $Origin -Method 'session.history' -Payload ([ordered]@{
        sessionId = $Launch.sessionId
    })
    $EventTypes = @($History.events | ForEach-Object { $_.event.type })
    $AssistantTexts = @($History.events |
        Where-Object { $_.event.type -eq 'assistant/message' } |
        ForEach-Object { $_.event.data.message.content } |
        Where-Object { $_.type -eq 'text' } |
        ForEach-Object { $_.text })
    if ($EventTypes -notcontains 'agent-rp/character-card-seed' -or
            $AssistantTexts -notcontains $SelectedGreeting) {
        throw 'Launched Agent RP Session did not retain its character seed and selected greeting.'
    }

    $Timer.Stop()
    Write-Host "Bundled Agent RP smoke passed: $ExpectedVersion"
    Write-Host "DSH runtime: $DshRuntimeLabel"
    Write-Host "Endpoint: $Endpoint"
    Write-Host "Profile install + cold start + character Session launch: $($Timer.ElapsedMilliseconds) ms"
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
