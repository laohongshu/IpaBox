# SPDX-License-Identifier: GPL-3.0-or-later
param(
    [ValidateSet("release", "debug")][string]$BuildType = "release",
    [string]$UpstreamApk = "",
    [string]$GpuNativeDir = "",
    [string]$DaemonBin = ""
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'

$NativeDir = Join-Path $Root "build\native"
$TaskName = if ($BuildType -eq "release") { ":app:assembleRelease" } else { ":app:assembleDebug" }
$GradleBuildFile = Get-Content -Raw (Join-Path $Root "app\build.gradle.kts")
$VerMatch = [regex]::Match($GradleBuildFile, 'versionName\s*=\s*"([^"]+)"')
$VerName = if ($VerMatch.Success) { $VerMatch.Groups[1].Value } else { "dev" }
$OutApk = Join-Path $Root ("build\apk\IpaBox-v" + $VerName + "-" + $BuildType + ".apk")

if (!(Test-Path "$NativeDir\libipaboxpanel.so") -or !(Test-Path "$NativeDir\libipaboxrelay.so") -or !(Test-Path "$NativeDir\libipaboxfiles.so")) {
    throw "Missing build/native/*.so; run scripts/build-native.sh in WSL first."
}
if ($UpstreamApk -and !(Test-Path $UpstreamApk)) { throw "Missing UpstreamApk: $UpstreamApk" }
if ($GpuNativeDir -and !(Test-Path "$GpuNativeDir\libreims_vgpu.so")) { throw "Missing GpuNativeDir: $GpuNativeDir" }

if ($BuildType -eq "release" -and !(Test-Path (Join-Path $Root "keystore.properties")) -and !$env:IPABOX_KEYSTORE_PATH) {
    Write-Warning "No keystore.properties or IPABOX_KEYSTORE_PATH found; Release APK will use the debug keystore."
}

$GradleCmd = Join-Path $Root "gradlew.bat"
if (!(Test-Path $GradleCmd)) {
    $GradleCmd = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-*-bin\*\gradle-*\bin\gradle.bat" -ErrorAction SilentlyContinue |
        Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if (!$GradleCmd -or !(Test-Path $GradleCmd)) {
    throw "Could not find gradlew.bat or cached Gradle binary."
}

$AppBuildDir = Join-Path $Root "app\build"
$TargetOutDir = Join-Path $AppBuildDir ("outputs\apk\" + $BuildType)
if (Test-Path $TargetOutDir) {
    Remove-Item -Force -Recurse $TargetOutDir -ErrorAction SilentlyContinue
    if (Test-Path $TargetOutDir) {
        $AppBuildDir = Join-Path $Root "build\gradle-app"
        Write-Warning "Default $TargetOutDir is locked by another process; using $AppBuildDir"
    }
}

$GradleArgs = @("--no-daemon", $TaskName, "-Pipabox.nativeDir=$NativeDir")
if ($AppBuildDir -ne (Join-Path $Root "app\build")) { $GradleArgs += "-Pipabox.buildDir=$AppBuildDir" }
if ($UpstreamApk) { $GradleArgs += "-Pipabox.upstreamApk=$UpstreamApk" }
if ($GpuNativeDir) { $GradleArgs += "-Pipabox.gpuNativeDir=$GpuNativeDir" }
if ($DaemonBin) { $GradleArgs += "-Pipabox.daemonBin=$DaemonBin" }

Push-Location $Root
try {
    & $GradleCmd @GradleArgs
    if ($LASTEXITCODE -ne 0) { throw "Gradle $TaskName failed" }
} finally {
    Pop-Location
}

$BuiltApk = if ($BuildType -eq "release") {
    Join-Path $AppBuildDir "outputs\apk\release\app-release.apk"
} else {
    Join-Path $AppBuildDir "outputs\apk\debug\app-debug.apk"
}
if (!(Test-Path $BuiltApk)) { throw "Expected APK not found: $BuiltApk" }
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $OutApk) | Out-Null
Copy-Item -Force $BuiltApk $OutApk
Write-Output "Built $OutApk"
