[CmdletBinding()]
param(
    [string]$JavaHome = '',
    [string]$Serial = '',
    [string]$AppLocale = ''
)

$ErrorActionPreference = 'Stop'
$DevPort = 3092
$AndroidRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path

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
    throw 'adb was not found. Install Android platform-tools or set ANDROID_SDK_ROOT.'
}

function Find-Jdk17([string]$Requested) {
    $candidates = @(
        $Requested,
        $env:JAVA_HOME,
        'C:\Program Files\Amazon Corretto\jdk17.0.17_10',
        'C:\Program Files\Android\Android Studio\jbr'
    ) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }
    foreach ($candidate in $candidates) {
        $java = Join-Path $candidate 'bin\java.exe'
        if (-not (Test-Path -LiteralPath $java -PathType Leaf)) { continue }
        $version = & $java -version 2>&1 | Select-Object -First 1
        if ($version -match 'version "17\.') { return (Resolve-Path -LiteralPath $candidate).Path }
    }
    throw 'JDK 17 was not found. Pass -JavaHome with a JDK 17 directory.'
}

$Adb = Find-Adb
$ReadyDevices = @(& $Adb devices | ForEach-Object {
    if ($_ -match '^([^\s]+)\s+device(?:\s|$)') { $Matches[1] }
})
if ([string]::IsNullOrWhiteSpace($Serial)) {
    if ($ReadyDevices.Count -ne 1) {
        throw "Expected exactly one authorized Android device or an explicit -Serial, found $($ReadyDevices.Count): $($ReadyDevices -join ', ')."
    }
    $Serial = $ReadyDevices[0]
} elseif ($Serial -notin $ReadyDevices) {
    throw "Requested Android device is not ready: $Serial. Ready devices: $($ReadyDevices -join ', ')."
}

$SelectedJavaHome = Find-Jdk17 $JavaHome
$PreviousJavaHome = $env:JAVA_HOME
try {
    $env:JAVA_HOME = $SelectedJavaHome
    & (Join-Path $AndroidRoot 'gradlew.bat') :app:assembleDevDebug
    if ($LASTEXITCODE -ne 0) { throw 'Dev APK build failed.' }
} finally {
    if ($null -eq $PreviousJavaHome) {
        Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue
    } else {
        $env:JAVA_HOME = $PreviousJavaHome
    }
}

$Apk = Join-Path $AndroidRoot 'app\build\outputs\apk\dev\debug\app-dev-debug.apk'
if (-not (Test-Path -LiteralPath $Apk -PathType Leaf)) { throw "Dev APK not found: $Apk" }

& $Adb -s $Serial install -r $Apk
if ($LASTEXITCODE -ne 0) { throw 'Installing the dev APK failed.' }
& $Adb -s $Serial reverse "tcp:$DevPort" "tcp:$DevPort"
if ($LASTEXITCODE -ne 0) { throw 'Registering USB reverse failed.' }
if (-not [string]::IsNullOrWhiteSpace($AppLocale)) {
    & $Adb -s $Serial shell cmd locale set-app-locales `
        'com.dsh.agentrp.preview.dev' `
        --user 0 `
        --locales $AppLocale
    if ($LASTEXITCODE -ne 0) { throw "Setting the Dev app locale failed: $AppLocale" }
}
& $Adb -s $Serial shell am start -n 'com.dsh.agentrp.preview.dev/com.deepseekharness.app.MainActivity'
if ($LASTEXITCODE -ne 0) { throw 'Launching Agent RP Dev failed.' }

Write-Host "Agent RP Dev was updated on $Serial without uninstalling or clearing either app."
Write-Host "It connects to the desktop development service on port $DevPort."
