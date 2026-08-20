[CmdletBinding()]
param(
    [string]$DshRoot = (Join-Path $PSScriptRoot '..\..\dsh'),
    [string]$AgentRpRoot = (Join-Path $PSScriptRoot '..\..\dsh-agent-rp'),
    [string]$Serial = '',
    [string]$Avd = '',
    [string]$AppLocale = '',
    [switch]$Reinstall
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
$DevPackage = 'com.dsh.agentrp.preview.dev'
$DevActivity = "$DevPackage/com.deepseekharness.app.MainActivity"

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

function Get-ReadyDeviceSerials([string]$Adb) {
    return @(& $Adb devices | ForEach-Object {
        if ($_ -match '^([^\s]+)\s+device(?:\s|$)') { $Matches[1] }
    })
}

function Get-RunningAvdSerial([string]$Adb, [string]$Name) {
    foreach ($candidate in @(Get-ReadyDeviceSerials $Adb | Where-Object { $_.StartsWith('emulator-') })) {
        $reported = @(& $Adb -s $candidate emu avd name 2>$null |
            Where-Object { -not [string]::IsNullOrWhiteSpace($_) -and $_ -ne 'OK' } |
            Select-Object -First 1)
        if ($reported.Count -eq 1 -and $reported[0].Trim() -eq $Name) { return $candidate }
    }
    return $null
}

function Start-And-WaitForAvd([string]$Adb, [string]$Name) {
    $sdkRoot = Split-Path (Split-Path $Adb -Parent) -Parent
    $emulator = Join-Path $sdkRoot 'emulator\emulator.exe'
    if (-not (Test-Path -LiteralPath $emulator -PathType Leaf)) {
        throw "Android emulator was not found: $emulator"
    }
    $available = @(& $emulator -list-avds)
    if ($Name -notin $available) {
        if ($Name -ne 'dsh_mobile') {
            throw "Android AVD does not exist: $Name. Available AVDs: $($available -join ', ')."
        }

        $systemImage = 'system-images;android-36;google_apis;x86_64'
        $systemImagePath = Join-Path $sdkRoot 'system-images\android-36\google_apis\x86_64\package.xml'
        $avdManager = Join-Path $sdkRoot 'cmdline-tools\latest\bin\avdmanager.bat'
        if (-not (Test-Path -LiteralPath $systemImagePath -PathType Leaf)) {
            throw "The dsh_mobile AVD requires the installed Android system image: $systemImage"
        }
        if (-not (Test-Path -LiteralPath $avdManager -PathType Leaf)) {
            throw "Android avdmanager was not found: $avdManager"
        }

        Write-Host 'Creating the project-owned dsh_mobile AVD from the installed Android 36 image.'
        $previousSdkRoot = $env:ANDROID_SDK_ROOT
        $previousAndroidHome = $env:ANDROID_HOME
        try {
            $env:ANDROID_SDK_ROOT = $sdkRoot
            $env:ANDROID_HOME = $sdkRoot
            'no' | & $avdManager create avd `
                --name dsh_mobile `
                --package $systemImage `
                --device medium_phone
            if ($LASTEXITCODE -ne 0) { throw 'Creating the dsh_mobile AVD failed.' }
        } finally {
            if ($null -eq $previousSdkRoot) { Remove-Item Env:ANDROID_SDK_ROOT -ErrorAction SilentlyContinue }
            else { $env:ANDROID_SDK_ROOT = $previousSdkRoot }
            if ($null -eq $previousAndroidHome) { Remove-Item Env:ANDROID_HOME -ErrorAction SilentlyContinue }
            else { $env:ANDROID_HOME = $previousAndroidHome }
        }
    }

    $running = Get-RunningAvdSerial $Adb $Name
    $emulatorProcess = $null
    $emulatorOutput = Join-Path $LogDir "$Name-emulator.log"
    $emulatorError = Join-Path $LogDir "$Name-emulator.error.log"
    if ($null -eq $running) {
        Write-Host "Starting interactive Android AVD: $Name"
        $previousSdkRoot = $env:ANDROID_SDK_ROOT
        $previousAndroidHome = $env:ANDROID_HOME
        try {
            $env:ANDROID_SDK_ROOT = $sdkRoot
            $env:ANDROID_HOME = $sdkRoot
            $emulatorProcess = Start-Process -FilePath $emulator `
                -ArgumentList @('-avd', $Name, '-no-boot-anim') `
                -RedirectStandardOutput $emulatorOutput `
                -RedirectStandardError $emulatorError `
                -PassThru
        } finally {
            if ($null -eq $previousSdkRoot) { Remove-Item Env:ANDROID_SDK_ROOT -ErrorAction SilentlyContinue }
            else { $env:ANDROID_SDK_ROOT = $previousSdkRoot }
            if ($null -eq $previousAndroidHome) { Remove-Item Env:ANDROID_HOME -ErrorAction SilentlyContinue }
            else { $env:ANDROID_HOME = $previousAndroidHome }
        }
    }

    $deadline = [DateTime]::UtcNow.AddMinutes(3)
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($null -ne $emulatorProcess -and $emulatorProcess.HasExited) {
            $details = @(Get-Content -LiteralPath $emulatorError -ErrorAction SilentlyContinue |
                Select-Object -Last 20) -join [Environment]::NewLine
            throw "Android AVD exited during startup with code $($emulatorProcess.ExitCode): $Name$([Environment]::NewLine)$details"
        }
        $running = Get-RunningAvdSerial $Adb $Name
        if ($null -ne $running) {
            $booted = (& $Adb -s $running shell getprop sys.boot_completed 2>$null | Select-Object -First 1)
            if ($null -ne $booted -and $booted.Trim() -eq '1') {
                & $Adb -s $running shell input keyevent 82 2>$null | Out-Null
                return $running
            }
        }
        Start-Sleep -Milliseconds 500
    }
    throw "Android AVD did not finish booting within 3 minutes: $Name"
}

function Resolve-TargetSerial([string]$Adb) {
    if (-not [string]::IsNullOrWhiteSpace($Serial) -and -not [string]::IsNullOrWhiteSpace($Avd)) {
        throw 'Pass either -Serial or -Avd, not both.'
    }
    if (-not [string]::IsNullOrWhiteSpace($Avd)) {
        return Start-And-WaitForAvd $Adb $Avd
    }

    $ready = @(Get-ReadyDeviceSerials $Adb)
    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        if ($Serial -notin $ready) {
            throw "Requested Android device is not ready: $Serial. Ready devices: $($ready -join ', ')."
        }
        return $Serial
    }
    if ($ready.Count -eq 1) { return $ready[0] }
    if ($ready.Count -gt 1) {
        Write-Host "Multiple Android devices are connected; pass -Serial or -Avd to select one: $($ready -join ', ')."
    }
    return $null
}

function Open-DevApp([string]$Adb, [string]$TargetSerial) {
    $installed = @(& $Adb -s $TargetSerial shell pm path $DevPackage 2>$null)
    if ($Reinstall -or $LASTEXITCODE -ne 0 -or $installed.Count -eq 0) {
        & (Join-Path $PSScriptRoot 'install-agent-rp-dev.ps1') `
            -Serial $TargetSerial `
            -AppLocale $AppLocale
        if ($LASTEXITCODE -ne 0) { throw "Installing Agent RP Dev failed on $TargetSerial." }
        return
    }

    & $Adb -s $TargetSerial reverse "tcp:$DevPort" "tcp:$DevPort" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Registering USB reverse failed on $TargetSerial." }
    if (-not [string]::IsNullOrWhiteSpace($AppLocale)) {
        & $Adb -s $TargetSerial shell cmd locale set-app-locales `
            $DevPackage `
            --user 0 `
            --locales $AppLocale | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Setting the Dev app locale failed: $AppLocale" }
    }
    & $Adb -s $TargetSerial shell am start -n $DevActivity | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Launching Agent RP Dev failed on $TargetSerial." }
    Write-Host "Agent RP Dev is open on $TargetSerial; its installed native shell was reused."
}

function Connect-WebViewDevTools([string]$Adb, [string]$TargetSerial, [int]$Port = 9223) {
    $deadline = [DateTime]::UtcNow.AddSeconds(15)
    while ([DateTime]::UtcNow -lt $deadline) {
        $pidText = (& $Adb -s $TargetSerial shell pidof $DevPackage 2>$null | Select-Object -First 1)
        if (-not [string]::IsNullOrWhiteSpace($pidText)) {
            $appPid = ($pidText.Trim() -split '\s+')[0]
            $socketName = "webview_devtools_remote_$appPid"
            $sockets = @(& $Adb -s $TargetSerial shell cat /proc/net/unix 2>$null)
            if ($sockets -match "@$([regex]::Escape($socketName))(?:\s|$)") {
                & $Adb -s $TargetSerial forward "tcp:$Port" "localabstract:$socketName" | Out-Null
                if ($LASTEXITCODE -ne 0) {
                    throw "Forwarding WebView DevTools failed on $TargetSerial port $Port."
                }
                Write-Host "WebView DevTools is ready: http://127.0.0.1:$Port -> $TargetSerial/$socketName"
                return
            }
        }
        Start-Sleep -Milliseconds 100
    }
    throw "The Agent RP Dev WebView did not expose a DevTools socket within 15 seconds on $TargetSerial."
}

if (Test-DevPortInUse) {
    throw "Port $DevPort is already in use. Stop the existing development server before starting this one."
}

$Adb = Find-Adb
$TargetSerial = if ($null -eq $Adb) { $null } else { Resolve-TargetSerial $Adb }
if ($Reinstall -and $null -eq $TargetSerial) {
    throw '-Reinstall requires a ready -Serial or -Avd target.'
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

    if ($null -ne $Adb -and $null -ne $TargetSerial) {
        Open-DevApp $Adb $TargetSerial
        Connect-WebViewDevTools $Adb $TargetSerial
    } elseif ($null -eq $Adb) {
        Write-Host 'adb was not found; the desktop browser remains usable.'
    }

    Write-Host "Agent RP development service is ready: http://127.0.0.1:$DevPort/"
    Write-Host "Using the real linked package: $AgentRpRoot"
    if (-not [string]::IsNullOrWhiteSpace($AppLocale)) {
        Write-Host "Android app locale: $AppLocale"
    }
    Write-Host 'Source changes rebuild and reload through DSH client HMR; rerun with -Reinstall only after native Android changes.'
    Write-Host 'Press Ctrl+C to stop both development processes. The selected emulator remains running for the next loop.'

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
