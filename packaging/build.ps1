# 打包脚本：把密码本打成单文件 exe
#
# 用法（在 pwgraph 目录下，需要 PowerShell 7 的 pwsh）：
#   pwsh -File packaging\build.ps1
#   pwsh -File packaging\build.ps1 -Version v1.2.0
#   pwsh -File packaging\build.ps1 -Python "C:\path\to\venv\Scripts\python.exe"
#
# 版本号唯一来源是 version.py 的 APP_VERSION：-Version 只是本次打标的核对项，
# 传了就必须和 version.py 一致，否则直接报错，避免包里包外两个版本号。
#
# 前置：需要一个装了 pyinstaller + cryptography 的 Python（3.10 ~ 3.13）。
# 解析顺序：-Python 参数 > 工作区 envs\pwgraph-build > 系统 PATH 上的 python
#（后者用于 GitHub Actions windows-latest 这类没有工作区 venv 的环境）。
# 注意：本机 Python 3.14 目前没有 PyInstaller 轮子，装不上依赖时需要显式建 3.12/3.13 虚拟环境。

param(
    [string]$Python = "",
    [string]$Name = "PWlink",
    [string]$Version = ""
)

$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path $PSScriptRoot -Parent

# 从 version.py 读 APP_VERSION（纯文本解析，不依赖解释器）
function Get-AppVersion {
    param([string]$Path)
    if (-not (Test-Path $Path)) { throw "缺少版本号文件：$Path" }
    $hit = Select-String -Path $Path -Pattern '^\s*APP_VERSION\s*=\s*"([^"]+)"' | Select-Object -First 1
    if (-not $hit) { throw "$Path 里找不到 APP_VERSION" }
    return $hit.Matches[0].Groups[1].Value
}

$AppVersion = Get-AppVersion (Join-Path $ProjectRoot "version.py")
$VersionRaw = $Version.Trim()
if (-not $VersionRaw) {
    $Version = "v$AppVersion"
    Write-Host "版本：$Version（取自 version.py）"
} elseif ($VersionRaw -match '^[vV]?(\d+(?:\.\d+)*)$') {
    # 版本号形态：必须与 version.py 一致，避免包里包外两个版本号
    $VersionNorm = $Matches[1]
    if ($VersionNorm -ne $AppVersion) {
        throw "版本号不一致：version.py 是 $AppVersion，这次打 $VersionNorm，请先改 version.py"
    }
    $Version = "v$VersionNorm"
    Write-Host "版本：$Version（version.py = $AppVersion）"
} else {
    # 非版本号形态（CI 分支构建的 ci-63 这类构建标识）：只当产物目录名用，
    # 不参与一致性核对——它本来就不是发布版本号。程序内显示的版本仍来自 version.py。
    $Version = $VersionRaw
    Write-Host "构建标识：$VersionRaw（非版本号，跳过一致性核对；程序内版本 = $AppVersion）"
}

function Resolve-PythonExecutable {
    param([string]$Explicit)

    if ($Explicit) {
        if (-not (Test-Path $Explicit)) { throw "指定的 Python 不存在：$Explicit" }
        return (Resolve-Path $Explicit).Path
    }

    $venv = Join-Path (Split-Path (Split-Path $ProjectRoot -Parent) -Parent) "envs\pwgraph-build\Scripts\python.exe"
    if (Test-Path $venv) { return $venv }

    # 回退系统 python（Windows 的 Store 别名桩会在 -c 时非零退出，借此跳过）
    foreach ($cmd in @("python", "python3")) {
        $found = Get-Command $cmd -ErrorAction SilentlyContinue
        if (-not $found -or -not $found.Source) { continue }
        & $found.Source -c "import sys" 2>$null
        if ($LASTEXITCODE -eq 0) { return $found.Source }
    }

    throw "找不到可用的 Python。请先建虚拟环境并安装：`n  python -m venv envs\pwgraph-build`n  envs\pwgraph-build\Scripts\python.exe -m pip install pyinstaller cryptography`n然后用 -Python 参数指定路径。"
}

$Python = Resolve-PythonExecutable -Explicit $Python

Write-Host "使用 Python: $Python"
& $Python -c "import PyInstaller, cryptography" 2>$null
if ($LASTEXITCODE -ne 0) {
    throw "该 Python 缺少 pyinstaller 或 cryptography，请先执行：`n  `"$Python`" -m pip install pyinstaller cryptography"
}

Push-Location $ProjectRoot
try {
    # 清掉上一次的构建目录，保证产物干净
    Remove-Item "build", "dist" -Recurse -Force -ErrorAction SilentlyContinue

    & $Python -m PyInstaller `
        --onefile `
        --noconsole `
        --name $Name `
        --icon "$(Join-Path $PSScriptRoot 'pwlink.ico')" `
        --add-data "$(Join-Path $ProjectRoot 'static');static" `
        --specpath (Join-Path $env:TEMP "pwgraph_spec") `
        --clean `
        --noconfirm `
        app.py

    if ($LASTEXITCODE -ne 0) { throw "PyInstaller 打包失败" }

    $exe = Join-Path $ProjectRoot "dist\$Name.exe"
    if (-not (Test-Path $exe)) { throw "没找到产物 $exe" }

    # 组装发布包
    $stageName = "$Name-$Version-win64"
    $stage = Join-Path $env:TEMP "pwgraph_pkg\$stageName"
    Remove-Item (Join-Path $env:TEMP "pwgraph_pkg") -Recurse -Force -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force $stage | Out-Null
    Copy-Item $exe $stage
    Copy-Item (Join-Path $PSScriptRoot "使用说明.txt") $stage

    # 分发物随附许可文本（Apache 2.0 第 4 条要求收件人拿到 License 副本）
    foreach ($doc in @("LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md")) {
        $docPath = Join-Path $ProjectRoot $doc
        if (-not (Test-Path $docPath)) { throw "缺少许可文件：$docPath" }
        Copy-Item $docPath $stage
    }

    New-Item -ItemType Directory -Force (Join-Path $ProjectRoot "releases") | Out-Null
    $zip = Join-Path $ProjectRoot "releases\$stageName.zip"
    Remove-Item $zip -Force -ErrorAction SilentlyContinue
    Compress-Archive -Path $stage -DestinationPath $zip -CompressionLevel Optimal

    $size = [math]::Round((Get-Item $zip).Length / 1MB, 1)
    Write-Host ""
    Write-Host "打包完成：$zip ($size MB)"
    Write-Host "目标机器要求：Windows 10/11 64 位，无需安装 Python"
} finally {
    Pop-Location
}
