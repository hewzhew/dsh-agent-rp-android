param(
    [Parameter(Mandatory = $true)]
    [string]$Serial
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

if (-not $Serial.StartsWith('emulator-')) {
    throw 'Mock smoke refuses non-emulator devices.'
}

$sdkRoot = if ($env:ANDROID_HOME) {
    $env:ANDROID_HOME
} elseif ($env:ANDROID_SDK_ROOT) {
    $env:ANDROID_SDK_ROOT
} else {
    Join-Path $env:LOCALAPPDATA 'Android\Sdk'
}
if (-not (Test-Path -LiteralPath $sdkRoot)) {
    throw 'Android SDK not found through ANDROID_HOME, ANDROID_SDK_ROOT, or the standard LocalAppData path.'
}
$adb = Join-Path $sdkRoot 'platform-tools\adb.exe'
if (-not (Test-Path -LiteralPath $adb)) { throw "adb not found: $adb" }

$repoRoot = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $repoRoot 'app\build\outputs\apk\mock\debug\app-mock-debug.apk'
$packageName = 'com.dsh.agentrp.preview.mock'
$activity = "$packageName/com.deepseekharness.app.MainActivity"
$startAction = 'com.deepseekharness.app.action.START_MOCK_SMOKE'

function Assert-NoDesktopPortMappings {
    $reverse = @(@(& $adb -s $Serial reverse --list) |
        Where-Object { $_ -is [string] -and $_.Trim().Length -gt 0 })
    if ($LASTEXITCODE -ne 0) { throw 'Reading emulator reverse mappings failed.' }
    $forward = @(@(& $adb -s $Serial forward --list) |
        Where-Object { $_ -is [string] -and $_.Trim().Length -gt 0 })
    if ($LASTEXITCODE -ne 0) { throw 'Reading emulator forward mappings failed.' }
    if ($reverse.Count -ne 0 -or $forward.Count -ne 0) {
        throw "Standalone smoke found desktop port mappings: reverse=$($reverse -join ',') forward=$($forward -join ',')"
    }
}

function Start-And-ProbeDeviceLoopback([string]$Label) {
    & $adb -s $Serial shell am force-stop $packageName
    if ($LASTEXITCODE -ne 0) { throw "$Label force-stop failed." }
    $launch = @(& $adb -s $Serial shell am start -W -a $startAction -n $activity)
    if ($LASTEXITCODE -ne 0 -or $launch -notcontains 'Status: ok') {
        throw "$Label Activity start failed: $($launch -join ' ')"
    }

    $deadline = [DateTime]::UtcNow.AddSeconds(15)
    $response = ''
    while ([DateTime]::UtcNow -lt $deadline) {
        $response = @(& $adb -s $Serial shell `
            "printf 'GET / HTTP/1.0\r\n\r\n' | toybox nc -w 2 127.0.0.1 3080" 2>$null) -join "`n"
        if ($response -match 'HTTP/1\.1 200 OK' -and $response -match 'Mock runtime · loopback only') {
            return
        }
        Start-Sleep -Milliseconds 250
    }
    throw "$Label device-local loopback response did not match the expected fixture."
}

$deviceLine = (& $adb devices -l | Where-Object { $_ -match "^$([regex]::Escape($Serial))\s+device\s" })
if (-not $deviceLine -or $deviceLine -notmatch 'model:sdk_gphone') {
    throw "Device is not a ready Android emulator: $Serial"
}

Push-Location $repoRoot
try {
    & .\gradlew.bat --no-daemon :app:assembleMockDebug
    if ($LASTEXITCODE -ne 0) { throw 'Mock APK build failed.' }
    & $adb -s $Serial install -r $apk
    if ($LASTEXITCODE -ne 0) { throw 'Mock APK install failed.' }
    & $adb -s $Serial shell pm grant $packageName android.permission.POST_NOTIFICATIONS
    & $adb -s $Serial shell settings put secure immersive_mode_confirmations confirmed
    & $adb -s $Serial reverse --remove-all
    if ($LASTEXITCODE -ne 0) { throw 'Clearing emulator reverse mappings failed.' }
    & $adb -s $Serial forward --remove-all
    if ($LASTEXITCODE -ne 0) { throw 'Clearing emulator forward mappings failed.' }
    Assert-NoDesktopPortMappings

    Start-And-ProbeDeviceLoopback 'Initial cold start'
    Assert-NoDesktopPortMappings
    Start-And-ProbeDeviceLoopback 'Cold restart after force-stop'
    Assert-NoDesktopPortMappings
    # The Activity's readiness loop may have taken its first sample before
    # the private Service reached HTTP-ready; allow its next two-second tick
    # to open the WebView before capturing the visual artifact.
    Start-Sleep -Milliseconds 2500

    $remoteShot = '/sdcard/dsha-mock-smoke.png'
    $localShot = Join-Path $repoRoot 'build\dsha-mock-smoke.png'
    & $adb -s $Serial shell screencap -p $remoteShot
    & $adb -s $Serial pull $remoteShot $localShot
    Write-Host "Standalone mock smoke passed after two cold starts with no desktop port mappings."
    Write-Host "Screenshot: $localShot"
} finally {
    & $adb -s $Serial shell am force-stop $packageName 2>$null | Out-Null
    Pop-Location
}
