param(
    [Parameter(Mandatory = $true)]
    [string]$Serial,
    [int]$ForwardPort = 13080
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
    & $adb -s $Serial shell am force-stop $packageName
    & $adb -s $Serial shell am start -W -a $startAction -n $activity
    if ($LASTEXITCODE -ne 0) { throw 'Starting the mock Activity failed.' }

    & $adb -s $Serial forward "tcp:$ForwardPort" 'tcp:3080'
    if ($LASTEXITCODE -ne 0) { throw 'Forwarding the mock HTTP port failed.' }
    $deadline = [DateTime]::UtcNow.AddSeconds(15)
    $response = $null
    while ([DateTime]::UtcNow -lt $deadline) {
        try {
            $response = Invoke-WebRequest -UseBasicParsing "http://127.0.0.1:$ForwardPort/" -TimeoutSec 2
            if ($response.StatusCode -eq 200) { break }
        } catch {
            Start-Sleep -Milliseconds 250
        }
    }
    if ($null -eq $response -or $response.StatusCode -ne 200 -or $response.Content -notmatch 'Mock runtime') {
        throw 'Mock loopback response did not match the expected fixture.'
    }
    # The Activity's readiness loop may have taken its first sample before
    # the private Service reached HTTP-ready; allow its next two-second tick
    # to open the WebView before capturing the visual artifact.
    Start-Sleep -Milliseconds 2500

    $remoteShot = '/sdcard/dsha-mock-smoke.png'
    $localShot = Join-Path $repoRoot 'build\dsha-mock-smoke.png'
    & $adb -s $Serial shell screencap -p $remoteShot
    & $adb -s $Serial pull $remoteShot $localShot
    Write-Host "Mock smoke passed. Screenshot: $localShot"
} finally {
    & $adb -s $Serial shell am force-stop $packageName 2>$null | Out-Null
    & $adb -s $Serial forward --remove "tcp:$ForwardPort" 2>$null | Out-Null
    Pop-Location
}
