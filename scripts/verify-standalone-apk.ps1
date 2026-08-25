param(
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$repoRoot = Split-Path -Parent $PSScriptRoot
$manifestPath = Join-Path $repoRoot 'app\src\main\java\com\deepseekharness\app\RuntimeManifest.java'
$apkPath = Join-Path $repoRoot 'app\build\outputs\apk\real\debug\app-real-debug.apk'
$metadataPath = Join-Path $repoRoot 'app\build\outputs\apk\real\debug\output-metadata.json'

function Read-RuntimeManifestString([string]$Name) {
    $source = Get-Content -Raw -LiteralPath $manifestPath
    $match = [regex]::Match(
        $source,
        "public static final String $([regex]::Escape($Name))\s*=\s*(?:\r?\n\s*)?`"([^`"]+)`";"
    )
    if (-not $match.Success) { throw "RuntimeManifest string not found: $Name" }
    return $match.Groups[1].Value
}

Push-Location $repoRoot
try {
    if (-not $SkipBuild) {
        & .\gradlew.bat --no-daemon :app:assembleRealDebug
        if ($LASTEXITCODE -ne 0) { throw 'Standalone real APK build failed.' }
    }
    if (-not (Test-Path -LiteralPath $apkPath -PathType Leaf)) {
        throw "Standalone real APK not found: $apkPath"
    }
    if (-not (Test-Path -LiteralPath $metadataPath -PathType Leaf)) {
        throw "Standalone real APK metadata not found: $metadataPath"
    }

    $metadata = Get-Content -Raw -LiteralPath $metadataPath | ConvertFrom-Json
    if ($metadata.applicationId -ne 'com.dsh.agentrp.preview' -or
            $metadata.variantName -ne 'realDebug' -or
            @($metadata.elements).Count -ne 1 -or
            $metadata.elements[0].outputFile -ne 'app-real-debug.apk') {
        throw 'Standalone APK metadata does not describe the embedded real flavor.'
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [System.IO.Compression.ZipFile]::OpenRead($apkPath)
    try {
        $entries = @($archive.Entries | ForEach-Object { $_.FullName })
        $required = @(
            'lib/arm64-v8a/libandroidshmem.so',
            'lib/arm64-v8a/libproot.so',
            'lib/arm64-v8a/libprootloader.so',
            'lib/arm64-v8a/libprootloader32.so',
            'lib/arm64-v8a/libtalloc.so',
            "assets/$(Read-RuntimeManifestString 'NATIVE_HOST_ASSET')",
            "assets/$(Read-RuntimeManifestString 'NATIVE_HOST_HTTP_ASSET')",
            "assets/$(Read-RuntimeManifestString 'NATIVE_HOST_PATCH_ASSET')",
            "assets/$(Read-RuntimeManifestString 'AGENT_HOST_PACKAGE_ASSET')",
            "assets/$(Read-RuntimeManifestString 'AGENT_HOST_LOCK_ASSET')",
            "assets/$(Read-RuntimeManifestString 'AGENT_HOST_WORKSPACE_ASSET')",
            "assets/$(Read-RuntimeManifestString 'AGENT_HOST_SESSION_PATCH_ASSET')",
            "assets/$(Read-RuntimeManifestString 'AGENT_RP_ASSET')"
        )
        $missing = @($required | Where-Object { $_ -notin $entries })
        if ($missing.Count -gt 0) {
            throw "Standalone APK is missing embedded runtime entries: $($missing -join ', ')"
        }
        $foreignAbi = @($entries | Where-Object {
            $_.StartsWith('lib/') -and -not $_.StartsWith('lib/arm64-v8a/')
        })
        if ($foreignAbi.Count -gt 0) {
            throw "Standalone APK contains unexpected native ABIs: $($foreignAbi -join ', ')"
        }
    } finally {
        $archive.Dispose()
    }

    $apk = Get-Item -LiteralPath $apkPath
    $digest = (Get-FileHash -Algorithm SHA256 -LiteralPath $apkPath).Hash.ToLowerInvariant()
    [pscustomobject]@{
        format = 0
        package = $metadata.applicationId
        variant = $metadata.variantName
        version = $metadata.elements[0].versionName
        bytes = $apk.Length
        sha256 = $digest
        nativeAbi = 'arm64-v8a'
        agentRp = Read-RuntimeManifestString 'AGENT_RP_PACKAGE_VERSION'
        desktopRuntime = $false
    } | ConvertTo-Json
} finally {
    Pop-Location
}
