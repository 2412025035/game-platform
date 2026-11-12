<#
.SYNOPSIS
    核对「源工程 → 本工程」的覆盖式同步是否完整。

.DESCRIPTION
    覆盖式同步只做「复制 + 替换同名文件」，不会删除源端已经删掉的文件，于是会留下
    孤儿文件（旧类、旧资源、旧测试）。本脚本按相对路径比对两边，输出三类差异：

      仅目标存在  —— 源里没有、目标里还在：孤儿，通常应删除
      仅源存在    —— 源里有、目标里没有：漏拷
      内容不同    —— 两边都有但内容不一样：覆盖没成功（或目标有本地改动）

    比较前把 CRLF 归一化为 LF，避免行尾差异造成假阳性；二进制文件按原始字节比较。

.PARAMETER Source
    源工程根目录。

.PARAMETER Target
    目标工程根目录，默认是本脚本所在目录的上一级。

.PARAMETER ExcludeDirs
    按目录名排除（任意层级匹配），默认排除构建产物与 IDE 状态。

.PARAMETER ExcludeFiles
    按文件名通配符排除（任意层级匹配）。

.PARAMETER IgnoreOnlyInTarget
    只应存在于目标的本地文件：会被单独列出，但不计入差异。

.PARAMETER FailOnDiff
    有差异时以退出码 1 结束（可用于提交前钩子）。

.EXAMPLE
    .\tools\sync-check.ps1

.EXAMPLE
    .\tools\sync-check.ps1 -Source 'D:\other\platform' -FailOnDiff
#>
[CmdletBinding()]
param(
    [string]$Source = 'G:\c5001D_JDK21\platform',
    [string]$Target = '',
    [string[]]$ExcludeDirs = @('.git', 'target', '.idea', 'out', 'loads', 'accounts', 'results'),
    [string[]]$ExcludeFiles = @('*.iml'),
    [string[]]$IgnoreOnlyInTarget = @('.gitignore', 'tools/sync-check.ps1'),
    [switch]$FailOnDiff
)

$ErrorActionPreference = 'Stop'

# $PSScriptRoot 在参数默认值求值阶段可能尚未就绪，放到这里解析。
if (-not $Target) {
    $Target = Split-Path -Parent $PSScriptRoot
}

function Test-ExcludedDir {
    param([string]$RelativePath, [string[]]$Names)
    if (-not $Names -or $Names.Count -eq 0) { return $false }
    $parts = $RelativePath -split '\\'
    for ($i = 0; $i -lt $parts.Length - 1; $i++) {
        if ($Names -contains $parts[$i]) { return $true }
    }
    return $false
}

function Test-ExcludedFile {
    param([string]$RelativePath, [string[]]$Patterns)
    if (-not $Patterns -or $Patterns.Count -eq 0) { return $false }
    $name = [System.IO.Path]::GetFileName($RelativePath)
    foreach ($p in $Patterns) {
        if ($name -like $p) { return $true }
    }
    return $false
}

function Get-RelativeFiles {
    param([string]$Root)
    Get-ChildItem -LiteralPath $Root -Recurse -File -ErrorAction SilentlyContinue |
        ForEach-Object { $_.FullName.Substring($Root.Length + 1) } |
        Where-Object {
            -not (Test-ExcludedDir -RelativePath $_ -Names $ExcludeDirs) -and
            -not (Test-ExcludedFile -RelativePath $_ -Patterns $ExcludeFiles)
        }
}

function Get-ContentHash {
    param([string]$Path)
    $bytes = [System.IO.File]::ReadAllBytes($Path)
    $probe = [Math]::Min($bytes.Length, 8192)
    $isBinary = $false
    for ($i = 0; $i -lt $probe; $i++) {
        if ($bytes[$i] -eq 0) { $isBinary = $true; break }
    }
    if (-not $isBinary) {
        $text = [System.Text.Encoding]::UTF8.GetString($bytes) -replace "`r`n", "`n"
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($text)
    }
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        return [BitConverter]::ToString($sha.ComputeHash($bytes))
    }
    finally {
        $sha.Dispose()
    }
}

if (-not (Test-Path -LiteralPath $Source -PathType Container)) {
    throw "源目录不存在：$Source"
}
if (-not (Test-Path -LiteralPath $Target -PathType Container)) {
    throw "目标目录不存在：$Target"
}

$srcRoot = (Resolve-Path -LiteralPath $Source).Path.TrimEnd('\')
$dstRoot = (Resolve-Path -LiteralPath $Target).Path.TrimEnd('\')

$srcFiles = @(Get-RelativeFiles -Root $srcRoot)
$dstFiles = @(Get-RelativeFiles -Root $dstRoot)

$srcSet = New-Object 'System.Collections.Generic.HashSet[string]' ([StringComparer]::Ordinal)
foreach ($f in $srcFiles) { [void]$srcSet.Add($f) }
$dstSet = New-Object 'System.Collections.Generic.HashSet[string]' ([StringComparer]::Ordinal)
foreach ($f in $dstFiles) { [void]$dstSet.Add($f) }

$onlyDst = @($dstFiles | Where-Object { -not $srcSet.Contains($_) } | Sort-Object)
$onlySrc = @($srcFiles | Where-Object { -not $dstSet.Contains($_) } | Sort-Object)
# 忽略清单统一用反斜杠比较，避免 / 与 \ 写法差异导致漏匹配。
$ignoreList = @($IgnoreOnlyInTarget | ForEach-Object { $_ -replace '/', '\' })
$ignored = @($onlyDst | Where-Object { $ignoreList -contains $_ })
$onlyDst = @($onlyDst | Where-Object { $ignoreList -notcontains $_ })

$changed = New-Object 'System.Collections.Generic.List[string]'
foreach ($f in $srcFiles) {
    if (-not $dstSet.Contains($f)) { continue }
    if ((Get-ContentHash (Join-Path $srcRoot $f)) -ne (Get-ContentHash (Join-Path $dstRoot $f))) {
        $changed.Add($f)
    }
}

Write-Output "源  ：$srcRoot ($($srcFiles.Count) 个文件)"
Write-Output "目标：$dstRoot ($($dstFiles.Count) 个文件)"
Write-Output ""

function Write-Section {
    param([string]$Title, [string[]]$Items)
    if ($Items.Count -eq 0) {
        Write-Output "$Title 0"
        return
    }
    Write-Output "$Title $($Items.Count)"
    foreach ($i in $Items) { Write-Output "    $i" }
}

Write-Section '[仅目标存在·孤儿，通常应删除]' $onlyDst
Write-Section '[仅源存在·漏拷]' $onlySrc
Write-Section '[内容不同·覆盖失败或有本地改动]' $changed.ToArray()
Write-Section '[已忽略·本地文件]' $ignored

$diffCount = $onlyDst.Count + $onlySrc.Count + $changed.Count
Write-Output ""
if ($diffCount -eq 0) {
    Write-Output '结果：一致'
    exit 0
}
Write-Output "结果：不一致（$diffCount 处）"
if ($FailOnDiff) { exit 1 }
exit 0
