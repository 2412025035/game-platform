#Requires -Version 5.1
<#
.SYNOPSIS
    下载并校验官方 Luban 发布包到模块本地工具目录（已 gitignore），不把二进制提交进仓库。

.DESCRIPTION
    从 GitHub Release 下载固定版本的 Luban.7z，校验 SHA256 后解压到
    tools\config-export\.tools\luban\<版本>\Luban\Luban.exe。
    tools\config-export\luban.properties 默认指向 .tools/luban/v5.1.0，因此跑完本脚本后
    默认 mvn test / 导表命令即可直接找到 Luban，无需设置 LUBAN_EXE / LUBAN_HOME。

    需要 7z / 7za / 7zr 之一在 PATH 上（或装在默认路径 C:\Program Files\7-Zip\7z.exe）。

.PARAMETER Version
    要安装的 Luban 版本（GitHub tag），默认 v5.1.0（与仓库已提交的生成产物一致）。

.PARAMETER Sha256
    发布包 Luban.7z 的 SHA256；默认使用脚本内置的 v5.1.0 校验值，其它版本必须显式传入。

.PARAMETER InstallRoot
    安装根目录，默认 tools\config-export\.tools\luban。

.PARAMETER Force
    已存在也重新下载覆盖。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\setup-luban.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\setup-luban.ps1 -Version v5.1.0 -Force
#>
[CmdletBinding()]
param(
    [string]$Version = 'v5.1.0',
    [string]$Sha256 = '',
    [string]$InstallRoot = '',
    [switch]$Force
)

$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not $InstallRoot) {
    $InstallRoot = Join-Path $repoRoot 'tools\config-export\.tools\luban'
}

# GitHub Release 资产的 SHA256（来源 GitHub API assets[].digest）。
$knownSha256 = @{
    'v5.1.0' = 'bac9a1b8d69cfeaa7ef1d8c67b34a007324d1cd158e0b14294521b3879ba5213'
}

if (-not $Sha256) {
    if ($knownSha256.ContainsKey($Version)) {
        $Sha256 = $knownSha256[$Version]
    } else {
        throw "未内置 $Version 的 SHA256；请显式传 -Sha256=<64 位十六进制>"
    }
}
$Sha256 = $Sha256.Trim().ToLowerInvariant()
if ($Sha256 -notmatch '^[0-9a-f]{64}$') {
    throw "SHA256 格式不对：$Sha256"
}

$target = Join-Path $InstallRoot $Version
$lubanExe = Join-Path $target 'Luban\Luban.exe'
if ((Test-Path -LiteralPath $lubanExe) -and -not $Force) {
    Write-Host "Luban $Version 已安装：$lubanExe"
    exit 0
}

function Find-SevenZip {
    foreach ($name in @('7z', '7za', '7zr')) {
        $cmd = Get-Command $name -ErrorAction SilentlyContinue
        if ($cmd -and $cmd.Source -and (Test-Path -LiteralPath $cmd.Source)) {
            return $cmd.Source
        }
    }
    foreach ($candidate in @(
            'C:\Program Files\7-Zip\7z.exe',
            'C:\Program Files (x86)\7-Zip\7z.exe')) {
        if (Test-Path -LiteralPath $candidate) {
            return $candidate
        }
    }
    throw '找不到 7z / 7za / 7zr 解压工具：请先安装 7-Zip（或把 7zr.exe 加入 PATH）后重试。'
}

$url = "https://github.com/focus-creative-games/luban/releases/download/$Version/Luban.7z"
$tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ('setup-luban-' + [Guid]::NewGuid().ToString('N'))
$archive = Join-Path $tempRoot 'Luban.7z'
$extractDir = Join-Path $tempRoot 'extract'

$progressWas = $ProgressPreference
try {
    $ProgressPreference = 'SilentlyContinue'
    New-Item -ItemType Directory -Force -Path $tempRoot | Out-Null

    Write-Host "下载 Luban $Version：$url"
    Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $archive

    $actualHash = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actualHash -ne $Sha256) {
        throw "SHA256 校验失败：期望 $Sha256，实际 $actualHash（$archive）"
    }
    Write-Host "SHA256 校验通过：$actualHash"

    $sevenZip = Find-SevenZip
    New-Item -ItemType Directory -Force -Path $extractDir | Out-Null
    & $sevenZip x $archive "-o$extractDir" -y | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "解压失败（7z 退出码 $LASTEXITCODE）：$archive"
    }
    $extractedExe = Join-Path $extractDir 'Luban\Luban.exe'
    if (-not (Test-Path -LiteralPath $extractedExe)) {
        throw "压缩包结构与预期不符，缺少 Luban\Luban.exe：$archive"
    }

    if (Test-Path -LiteralPath $target) {
        Remove-Item -LiteralPath $target -Recurse -Force
    }
    New-Item -ItemType Directory -Force -Path $InstallRoot | Out-Null
    Move-Item -LiteralPath $extractDir -Destination $target
    if (-not (Test-Path -LiteralPath $lubanExe)) {
        throw "安装后找不到可执行文件：$lubanExe"
    }
    Write-Host "Luban $Version 已安装：$lubanExe"
    if ($Version -ne 'v5.1.0') {
        Write-Host "提示：tools/config-export/luban.properties 默认指向 .tools/luban/v5.1.0；" +
            "要让它默认生效，请把 luban.home 改为 .tools/luban/$Version"
    }
} finally {
    $ProgressPreference = $progressWas
    Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
}
