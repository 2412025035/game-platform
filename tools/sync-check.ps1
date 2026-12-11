<#
.SYNOPSIS
    核对「源工程 → 本工程」的覆盖式同步是否完整。

.DESCRIPTION
    覆盖式同步只做「复制 + 替换同名文件」，不会删除源端已经删掉的文件，于是会留下
    孤儿文件（旧类、旧资源、旧测试）。本脚本按相对路径比对两边，输出三类差异：

      仅目标存在  —— 源里没有、目标里还在：孤儿，通常应删除
      仅源存在    —— 源里有、目标里没有：漏拷
      内容不同    —— 两边都有但内容不一样：覆盖没成功（或目标有本地改动）

    两组目录一起核对（2026-11-18 起）：

      1. 工程树       —— Source 与 Target 指向的两个工程根目录。results/ 与
                         windowbench/results/ 属于本地归档，已从工程树拆出，
                         所以默认排除：既不算孤儿，也不会被同步删掉。
      2. results 归档 —— 与工程树平级的 <工程名>-results 目录（历史名 platform-results
                         也兼容），单独作为一组比对。默认源 <源工程父目录>/<工程名>-results、
                         目标 <目标工程父目录>/<工程名>-results；两侧都不存在时跳过。

    比较前把 CRLF 归一化为 LF，避免行尾差异造成假阳性；二进制文件按原始字节比较。

.PARAMETER Source
    源工程根目录。

.PARAMETER Target
    目标工程根目录，默认是本脚本所在目录的上一级。

.PARAMETER ExcludeDirs
    按目录名排除（任意层级匹配），默认排除构建产物、IDE 状态与本地归档 results。

.PARAMETER ExcludeFiles
    按文件名通配符排除（任意层级匹配）。

.PARAMETER IgnoreOnlyInTarget
    本地文件：只应存在于目标，且内容也不比对（源端若有同名文件同样按本地文件处理）。

.PARAMETER ResultsSource
    results 归档的源，默认 <Source 的父目录>/<工程名>-results（兼容 platform-results）。

.PARAMETER ResultsTarget
    results 归档的目标，默认 <Target 的父目录>/<工程名>-results（兼容 platform-results）。

.PARAMETER NoResults
    不核对 results 归档。

.PARAMETER FailOnDiff
    有差异时以退出码 1 结束（可用于提交前钩子）。

.EXAMPLE
    .\tools\sync-check.ps1

.EXAMPLE
    .\tools\sync-check.ps1 -Source 'D:\other\platform' -FailOnDiff

.EXAMPLE
    .\tools\sync-check.ps1 -NoResults
#>
[CmdletBinding()]
param(
    [string]$Source = 'G:\c5001D_JDK21\game-platform',
    [string]$Target = '',
    [string[]]$ExcludeDirs = @('.git', 'target', '.idea', 'out', 'loads', 'accounts', 'results'),
    [string[]]$ExcludeFiles = @('*.iml'),
    [string[]]$IgnoreOnlyInTarget = @('.gitignore', 'tools/sync-check.ps1', 'tools/SyncCheck.java',
        'tools/sync-github.ps1', 'tools/sync-github.cmd'),
    [string]$ResultsSource = '',
    [string]$ResultsTarget = '',
    [switch]$NoResults,
    [switch]$FailOnDiff
)

$ErrorActionPreference = 'Stop'

# 从工程树拆出的归档目录名：与工程根平级，不再参与工程树的比对。
# 首选「工程根目录名 + -results」，历史名 platform-results 仍兼容（工程改名后归档未必跟着改名）。
$ResultsArchiveSuffix = '-results'
$LegacyResultsArchiveName = 'platform-results'

# 默认源的回退候选：源工程改名过渡期（game-platform 与旧名 platform 并存）时自动兜底。
$DefaultSourceCandidates = @('G:\c5001D_JDK21\game-platform', 'G:\c5001D_JDK21\platform')

if (-not (Test-Path -LiteralPath $Source -PathType Container)) {
    $fallback = $DefaultSourceCandidates | Where-Object { Test-Path -LiteralPath $_ -PathType Container } |
        Select-Object -First 1
    if ($fallback -and $Source -eq $DefaultSourceCandidates[0]) {
        Write-Verbose "默认源不存在，回退到 $fallback"
        $Source = $fallback
    }
    else {
        throw "源目录不存在：$Source"
    }
}

# $PSScriptRoot 在参数默认值求值阶段可能尚未就绪，放到这里解析。
if (-not $Target) {
    $Target = Split-Path -Parent $PSScriptRoot
}

function Get-ResultsArchiveNames {
    param([string]$ProjectRoot)
    $name = Split-Path -Leaf $ProjectRoot
    $derived = "$name$ResultsArchiveSuffix"
    if ($derived -eq $LegacyResultsArchiveName) { return @($derived) }
    return @($derived, $LegacyResultsArchiveName)
}

function Find-ResultsArchive {
    param([string]$ProjectRoot)
    $parent = Split-Path -Parent $ProjectRoot
    foreach ($name in (Get-ResultsArchiveNames -ProjectRoot $ProjectRoot)) {
        $candidate = Join-Path $parent $name
        if (Test-Path -LiteralPath $candidate -PathType Container) { return $candidate }
    }
    return $null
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

function Write-Section {
    param([string]$Title, [string[]]$Items)
    if ($Items.Count -eq 0) {
        Write-Output "  $Title 0"
        return
    }
    Write-Output "  $Title $($Items.Count)"
    foreach ($i in $Items) { Write-Output "      $i" }
}

# 比对一个目录对，返回四类清单与差异总数。
function Compare-Tree {
    param([string]$SrcRoot, [string]$DstRoot)

    $srcFiles = @(Get-RelativeFiles -Root $SrcRoot)
    $dstFiles = @(Get-RelativeFiles -Root $DstRoot)

    $srcSet = New-Object 'System.Collections.Generic.HashSet[string]' ([StringComparer]::Ordinal)
    foreach ($f in $srcFiles) { [void]$srcSet.Add($f) }
    $dstSet = New-Object 'System.Collections.Generic.HashSet[string]' ([StringComparer]::Ordinal)
    foreach ($f in $dstFiles) { [void]$dstSet.Add($f) }

    # 忽略清单统一用反斜杠比较，避免 / 与 \ 写法差异导致漏匹配。
    $ignoreList = @($IgnoreOnlyInTarget | ForEach-Object { $_ -replace '/', '\' })

    $onlyDstRaw = @($dstFiles | Where-Object { -not $srcSet.Contains($_) } | Sort-Object)
    $ignored = @($onlyDstRaw | Where-Object { $ignoreList -contains $_ })
    $onlyDst = @($onlyDstRaw | Where-Object { $ignoreList -notcontains $_ })
    $onlySrc = @($srcFiles | Where-Object { -not $dstSet.Contains($_) } | Sort-Object)

    $changed = New-Object 'System.Collections.Generic.List[string]'
    foreach ($f in $srcFiles) {
        if (-not $dstSet.Contains($f)) { continue }
        if ($ignoreList -contains $f) { continue }
        if ((Get-ContentHash (Join-Path $SrcRoot $f)) -ne (Get-ContentHash (Join-Path $DstRoot $f))) {
            $changed.Add($f)
        }
    }

    return [PSCustomObject]@{
        SrcRoot     = $SrcRoot
        DstRoot     = $DstRoot
        SrcCount    = $srcFiles.Count
        DstCount    = $dstFiles.Count
        OnlyDst     = $onlyDst
        OnlySrc     = $onlySrc
        Changed     = $changed.ToArray()
        Ignored     = $ignored
        DiffCount   = $onlyDst.Count + $onlySrc.Count + $changed.Count
    }
}

if (-not (Test-Path -LiteralPath $Target -PathType Container)) {
    throw "目标目录不存在：$Target"
}

$srcRoot = (Resolve-Path -LiteralPath $Source).Path.TrimEnd('\')
$dstRoot = (Resolve-Path -LiteralPath $Target).Path.TrimEnd('\')

$project = Compare-Tree -SrcRoot $srcRoot -DstRoot $dstRoot
Write-Output '[工程树]'
Write-Output "  源  ：$srcRoot ($($project.SrcCount) 个文件)"
Write-Output "  目标：$dstRoot ($($project.DstCount) 个文件)"
Write-Output ''
Write-Section '[仅目标存在·孤儿，通常应删除]' $project.OnlyDst
Write-Section '[仅源存在·漏拷]' $project.OnlySrc
Write-Section '[内容不同·覆盖失败或有本地改动]' $project.Changed
Write-Section '[已忽略·本地文件]' $project.Ignored

$diffCount = $project.DiffCount
$staleResults = 0

if (-not $NoResults) {
    $resSrc = if ($ResultsSource) { $ResultsSource } else { Find-ResultsArchive -ProjectRoot $srcRoot }
    $resDst = if ($ResultsTarget) { $ResultsTarget } else { Find-ResultsArchive -ProjectRoot $dstRoot }

    $srcNames = (Get-ResultsArchiveNames -ProjectRoot $srcRoot) -join '（或 '
    if ($srcNames) { $srcNames = $srcNames + '）' }
    $dstNames = (Get-ResultsArchiveNames -ProjectRoot $dstRoot) -join '（或 '
    if ($dstNames) { $dstNames = $dstNames + '）' }
    $archiveDesc = if ($srcNames -eq $dstNames) { $srcNames } else { "源侧 $srcNames / 目标侧 $dstNames" }

    $resSrcOk = [bool]$resSrc -and (Test-Path -LiteralPath $resSrc -PathType Container)
    $resDstOk = [bool]$resDst -and (Test-Path -LiteralPath $resDst -PathType Container)

    Write-Output ''
    Write-Output '[results 归档]'
    if (-not $resSrcOk -and -not $resDstOk) {
        Write-Output "  两侧都没有 $archiveDesc，跳过"
    }
    elseif (-not $resSrcOk -or -not $resDstOk) {
        Write-Output "  源  ：$(if ($resSrcOk) { $resSrc } else { '（不存在）' })"
        Write-Output "  目标：$(if ($resDstOk) { $resDst } else { '（不存在）' })"
        $missingSide = if (-not $resSrcOk) { '源' } else { '目标' }
        $expected = if (-not $resSrcOk) { $resSrc } else { $resDst }
        Write-Output "  ⚠ ${missingSide}侧缺少 $archiveDesc（期望 $expected），归档没有同步"
        $diffCount++
    }
    else {
        $results = Compare-Tree -SrcRoot $resSrc -DstRoot $resDst
        Write-Output "  源  ：$resSrc ($($results.SrcCount) 个文件)"
        Write-Output "  目标：$resDst ($($results.DstCount) 个文件)"
        Write-Output ''
        Write-Section '[仅目标存在·孤儿，通常应删除]' $results.OnlyDst
        Write-Section '[仅源存在·漏拷]' $results.OnlySrc
        Write-Section '[内容不同·覆盖失败或有本地改动]' $results.Changed
        Write-Section '[已忽略·本地文件]' $results.Ignored
        $diffCount += $results.DiffCount
    }

    # 工程树里残留的 results/：它已被拆出，留着只说明还没搬走。
    $inTreeResults = Join-Path $dstRoot 'results'
    if (Test-Path -LiteralPath $inTreeResults -PathType Container) {
        $staleResults = @(Get-ChildItem -LiteralPath $inTreeResults -Recurse -File -ErrorAction SilentlyContinue).Count
        if ($staleResults -gt 0) {
            Write-Output ''
            Write-Output "  ⚠ 工程树里仍有 results/（$staleResults 个文件）：归档已拆到平级的 $archiveDesc，这个目录应移出工程根"
        }
    }
}

Write-Output ''
if ($diffCount -eq 0) {
    Write-Output '结果：一致'
    exit 0
}
Write-Output "结果：不一致（$diffCount 处）"
if ($FailOnDiff) { exit 1 }
exit 0