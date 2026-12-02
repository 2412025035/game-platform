#Requires -Version 5.1
<#
.SYNOPSIS
    把本地提交依次推送到 Gitee(origin) 与 GitHub(github)。

.DESCRIPTION
    日常开发只需要这一条命令：先把本地提交推到 Gitee，成功后再推到 GitHub。
    为什么要"依次"而不是并行：GitHub 只是镜像，Gitee 才是主仓；Gitee 失败时
    不应该让两个远端出现分叉，所以这里一旦 Gitee 推送失败就立即中止。

    脚本不绑定任何账号或仓库：GitHub 地址一律从 remote 推导，因此换仓库、
    换账号、fork 之后都能直接用。

    脚本做的事：
      1. 校验当前目录是 Git 仓库，确定要推送的分支（默认当前分支）；
      2. 解析 github 远端地址（缺失时可用 -GitHubUrl 自动添加）；
      3. 提示未提交的改动（它们不会被推送，避免误会）；
      4. 推 Gitee -> 推 GitHub，网络类错误自动重试；
      5. GitHub 的 SSH(22) 不通时自动回退到 HTTPS（由 SSH 地址推导，依赖 gh 凭据助手）；
      6. 推送后用 ls-remote 比对本地与两个远端的提交号，打印汇总。

    不做的事：不自动提交、不改写历史、不强推（--force）、不动 tag（除非 -Tags）。

.PARAMETER Branch
    要推送的分支名，默认当前分支。处于 detached HEAD 时必须显式指定。

.PARAMETER All
    推送所有本地分支（等价于 git push <remote> --all）。

.PARAMETER Tags
    同时推送所有 tag（等价于追加 --tags）。

.PARAMETER SkipGitee
    只推 GitHub，不动 Gitee。用于补推 GitHub 失败的情况。

.PARAMETER DryRun
    演练：只做 git push --dry-run，不真正写入远端。

.PARAMETER GitHubUrl
    仅在尚未配置 github 远端时使用，用于自动添加该远端。

.PARAMETER Retries
    遇到网络类错误时每个目标的最大尝试次数，默认 3。

.EXAMPLE
    .\tools\sync-github.ps1

.EXAMPLE
    .\tools\sync-github.ps1 -DryRun

.EXAMPLE
    .\tools\sync-github.ps1 -SkipGitee -Branch master

.EXAMPLE
    .\tools\sync-github.ps1 -GitHubUrl git@github.com:<user>/<repo>.git
#>
[CmdletBinding()]
param(
    [string]$Branch,
    [switch]$All,
    [switch]$Tags,
    [switch]$SkipGitee,
    [switch]$DryRun,

    [string]$GitHubUrl,
    [int]$Retries = 3
)

$ErrorActionPreference = 'Continue'

# GitHub 的 SSH 连接偶尔会超时，给 ssh 加超时与保活，避免长时间卡住。
if (-not $env:GIT_SSH_COMMAND) {
    $env:GIT_SSH_COMMAND = 'ssh -o ConnectTimeout=15 -o ServerAliveInterval=10'
}

$GiteeRemote  = 'origin'
$GitHubRemote = 'github'

function Write-Step {
    param([string]$Text)
    Write-Host "==> $Text" -ForegroundColor Cyan
}

function Write-Ok {
    param([string]$Text)
    Write-Host "    ✓ $Text" -ForegroundColor Green
}

function Write-Note {
    param([string]$Text)
    Write-Host "    ! $Text" -ForegroundColor Yellow
}

function Fail {
    param([string]$Text)
    Write-Host "    ✗ $Text" -ForegroundColor Red
    exit 1
}

function ConvertTo-HttpsUrl {
    param([string]$Url)

    if ($Url -match '^https?://') { return $Url }

    if ($Url -match '^git@([^:]+):(.+)$') {
        $hostName = $Matches[1]
        $path = $Matches[2] -replace '\.git$', ''
        return "https://$hostName/$path.git"
    }
    if ($Url -match '^ssh://[^@]+@([^/]+)/(.+)$') {
        $hostName = $Matches[1]
        $path = $Matches[2] -replace '\.git$', ''
        return "https://$hostName/$path.git"
    }
    return $null
}

function Invoke-Push {
    param(
        [string]$Label,
        [string]$Remote,
        [string[]]$Refspec,
        [string]$FallbackUrl
    )

    # 先试配置里的远端；GitHub 的 SSH 不稳定时再试 HTTPS。
    $targets = @($Remote)
    if ($FallbackUrl) { $targets += $FallbackUrl }

    for ($t = 0; $t -lt $targets.Count; $t++) {
        $target = $targets[$t]
        if ($t -gt 0) {
            Write-Note "改用 HTTPS 通道重试：$target"
        }

        $arguments = @('push')
        if ($DryRun) { $arguments += '--dry-run' }
        $arguments += $target
        $arguments += $Refspec

        Write-Step ("推送 $Label（$target）：git " + ($arguments -join ' '))

        $attempt = 0
        while ($true) {
            $attempt++
            $lines = & git @arguments 2>&1 | ForEach-Object { $_.ToString() }
            $code = $LASTEXITCODE
            $text = $lines -join "`n"

            if ($code -eq 0) {
                foreach ($line in $lines) {
                    if ($line.Trim()) { Write-Host "      $line" }
                }
                Write-Ok "$Label 推送成功"
                return
            }

            $transient = $text -match 'Connection reset|Connection timed out|Connection refused|No route to host|Network is unreachable|Could not read from remote|TLS handshake timeout|early EOF|RPC failed|Operation timed out|timed out|unable to access'
            if ($transient -and $attempt -lt $Retries) {
                Write-Note "第 $attempt 次尝试失败（网络原因），$($attempt * 5) 秒后重试…"
                Start-Sleep -Seconds ($attempt * 5)
                continue
            }

            foreach ($line in $lines) {
                if ($line.Trim()) { Write-Host "      $line" }
            }
            if ($text -match 'hash algorithm') {
                Write-Host ''
                Write-Note '远端与本地使用了不同的对象哈希格式（SHA-1 / SHA-256 不能互推）。'
                Write-Note 'GitHub 仓库需为 SHA-1：用 API 创建，或网页创建时选 SHA-1。'
            }
            if ($text -match 'Permission denied|Authentication failed') {
                Write-Host ''
                Write-Note '认证失败：确认 SSH key 已加到 GitHub（ssh -T git@github.com）。'
            }

            if ($transient -and $t -lt ($targets.Count - 1)) {
                Write-Note "$Label 经 $target 推送失败（网络原因），准备切换通道。"
                break
            }

            Fail "$Label 推送失败（退出码 $code，已尝试 $attempt 次），已中止后续步骤。"
        }
    }
}

function Get-RemoteSha {
    param([string]$Url, [string]$Ref)

    $out = & git ls-remote $Url $Ref 2>$null
    if ($LASTEXITCODE -ne 0) { return $null }
    $line = @($out | Where-Object { $_.Trim() } | Select-Object -First 1)
    if ($line.Count -eq 0) { return $null }
    return (($line[0] -split "`t")[0]).Trim()
}

$scriptDir = Split-Path -Parent $PSCommandPath

# 脚本放在 <仓库根>/tools/ 下：向上找到含 .git 的目录作为工作目录，
# 这样从任意位置（含双击 tools\sync-github.cmd）调用都能定位到仓库根。
$repoCandidate = $scriptDir
while ($repoCandidate -and -not (Test-Path -LiteralPath (Join-Path $repoCandidate '.git'))) {
    $parent = Split-Path -Parent $repoCandidate
    if (-not $parent -or $parent -eq $repoCandidate) { break }
    $repoCandidate = $parent
}
if ($repoCandidate -and (Test-Path -LiteralPath (Join-Path $repoCandidate '.git'))) {
    Set-Location $repoCandidate
}
else {
    Set-Location $scriptDir
}

Write-Step '检查仓库'

$null = & git rev-parse --git-dir 2>&1
if ($LASTEXITCODE -ne 0) {
    Fail "当前目录不是 Git 仓库：$scriptDir（本脚本应放在 <仓库根>\tools\ 下）"
}
$repoRoot = (& git rev-parse --show-toplevel).Trim()
Write-Ok "仓库：$repoRoot"

if ($All) {
    $branchName = '(所有分支)'
    $refspec = @('--all')
}
else {
    if (-not $Branch) {
        $Branch = (& git rev-parse --abbrev-ref HEAD).Trim()
    }
    if ($Branch -eq 'HEAD') {
        Fail '当前处于 detached HEAD，请用 -Branch 指定要推送的分支。'
    }
    $branchName = $Branch
    $refspec = @($Branch)
}
if ($Tags) { $refspec += '--tags' }
Write-Ok "目标：$branchName"

$remotes = @(& git remote)
if ($remotes -notcontains $GitHubRemote) {
    if (-not $GitHubUrl) {
        Fail "未找到 remote '$GitHubRemote'，请用 -GitHubUrl 指定（如 git@github.com:<user>/<repo>.git）。"
    }
    Write-Note "未找到 remote '$GitHubRemote'，自动添加：$GitHubUrl"
    & git remote add $GitHubRemote $GitHubUrl
    if ($LASTEXITCODE -ne 0) { Fail "添加 remote '$GitHubRemote' 失败。" }
}

$GitHubRemoteUrl = @(& git remote get-url --push $GitHubRemote) | Select-Object -First 1
if (-not $GitHubRemoteUrl) { Fail "无法解析 remote '$GitHubRemote' 的地址。" }
$GitHubRemoteUrl = $GitHubRemoteUrl.Trim()
$GitHubHttpsUrl = ConvertTo-HttpsUrl $GitHubRemoteUrl
Write-Ok "GitHub 远端：$GitHubRemoteUrl"

$dirty = @(& git status --porcelain)
if ($dirty.Count -gt 0) {
    Write-Note '工作区有未提交的改动，本次不会推送它们：'
    $dirty | Select-Object -First 5 | ForEach-Object { Write-Host "        $_" -ForegroundColor DarkGray }
    if ($dirty.Count -gt 5) {
        Write-Host "        …… 共 $($dirty.Count) 项" -ForegroundColor DarkGray
    }
}

if (-not $SkipGitee) {
    Invoke-Push -Label 'Gitee' -Remote $GiteeRemote -Refspec $refspec
}
Invoke-Push -Label 'GitHub' -Remote $GitHubRemote -Refspec $refspec -FallbackUrl $GitHubHttpsUrl

if ($DryRun) {
    Write-Host ''
    Write-Step '演练完成（未写入任何远端）'
    exit 0
}

Write-Step '校验一致性'
$localSha = (& git rev-parse $branchName).Trim()
$mismatch = $false
$verified = 0

$checks = @()
if (-not $SkipGitee) {
    $checks += @{ Name = 'Gitee'; Urls = @((& git remote get-url --push $GiteeRemote).Trim()) }
}
$checks += @{ Name = 'GitHub'; Urls = @($GitHubRemoteUrl, $GitHubHttpsUrl) }

foreach ($check in $checks) {
    $sha = $null
    foreach ($url in ($check.Urls | Where-Object { $_ } | Select-Object -Unique)) {
        $sha = Get-RemoteSha -Url $url -Ref "refs/heads/$branchName"
        if ($sha) { break }
    }

    if (-not $sha) {
        Write-Note ("{0,-6} 无法校验（远端不可达或分支不存在）" -f $check.Name)
        continue
    }

    $verified++
    if ($sha -eq $localSha) {
        Write-Ok ("{0,-6} {1}" -f $check.Name, $sha.Substring(0, 7))
    }
    else {
        Write-Note ("{0,-6} {1}（本地 {2}）" -f $check.Name, $sha.Substring(0, 7), $localSha.Substring(0, 7))
        $mismatch = $true
    }
}

Write-Host ''
Write-Host "  分支 $branchName @ $($localSha.Substring(0, 7))" -ForegroundColor White
if ($GitHubHttpsUrl) {
    Write-Host "  GitHub: $GitHubHttpsUrl" -ForegroundColor DarkGray
}

if ($mismatch) {
    Write-Host ''
    Fail '远端提交号与本地不一致，请检查上面的输出。'
}
if ($verified -eq 0) {
    Write-Host ''
    Write-Note '两个远端都没能校验（网络问题），但推送命令已返回成功。'
}

Write-Host ''
Write-Host '同步完成。' -ForegroundColor Green
exit 0
