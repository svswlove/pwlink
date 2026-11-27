# 职责：一键构建 pwgraph Android Release APK 与运行 JVM 单元测试，并将签名产物复制到 releases/pwgraph-android-<版本>.apk。
# 设计初心：显式隔离 Gradle 缓存与 build 输出至系统 LOCALAPPDATA 目录，确保仓库内零临时产物残留并兼容未配置全局 PATH 的环境。
# 数据源与口径：优先使用环境变量 JAVA_HOME / ANDROID_HOME；缺失时自动回退至用户目录默认安装位。
#               外部已设 GRADLE_USER_HOME（如 CI 的 actions/cache 目录）时尊重外部设置，不覆盖。
# 上下游调用关系：调用 android/gradlew.bat，输出 releases/pwgraph-android-<版本>.apk 供真机安装与权限审计。

param(
    [string]$Version = "v1.0"
)

$ErrorActionPreference = "Stop"

$PwGraphRoot = Split-Path -Parent $PSScriptRoot
$AndroidDir = Join-Path $PwGraphRoot "android"
$ReleaseDir = Join-Path $PwGraphRoot "releases"
$OutApk = Join-Path $ReleaseDir "pwgraph-android-$Version.apk"

$BuildBase = if ($env:LOCALAPPDATA) {
    Join-Path $env:LOCALAPPDATA "pwgraph-android-build"
} else {
    Join-Path ([IO.Path]::GetTempPath()) "pwgraph-android-build"
}

if (-not $env:JAVA_HOME -or -not (Test-Path $env:JAVA_HOME)) {
    $candJdk = Join-Path $env:USERPROFILE "jdk\jdk-17.0.2"
    if (Test-Path $candJdk) { $env:JAVA_HOME = $candJdk }
}
if (-not $env:ANDROID_HOME -or -not (Test-Path $env:ANDROID_HOME)) {
    $candSdk = Join-Path $env:LOCALAPPDATA "Android\Sdk"
    if (Test-Path $candSdk) { $env:ANDROID_HOME = $candSdk }
}

if (-not $env:GRADLE_USER_HOME) {
    $env:GRADLE_USER_HOME = Join-Path $BuildBase "gradle-home"
}
$ProjectCacheDir = Join-Path $BuildBase "cache"

New-Item -ItemType Directory -Force -Path $BuildBase, $ReleaseDir | Out-Null

Push-Location $AndroidDir
try {
    & ".\gradlew.bat" --no-daemon --project-cache-dir $ProjectCacheDir testDebugUnitTest :app:writeInteropClasspath assembleRelease
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle build failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$BuiltApk = Join-Path $BuildBase "app\outputs\apk\release\app-release.apk"
if (-not (Test-Path $BuiltApk)) {
    throw "Expected APK not found at $BuiltApk"
}

Copy-Item -Path $BuiltApk -Destination $OutApk -Force
$Info = Get-Item $OutApk
Write-Output ("Built APK: {0} ({1} bytes)" -f $Info.FullName, $Info.Length)
