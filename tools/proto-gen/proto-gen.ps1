#Requires -Version 5.1
<#
.SYNOPSIS
    注意：本文件必须保存为「UTF-8 带 BOM」。Windows PowerShell 5.1 在无 BOM 时按 ANSI 读取，
    中文注释会被解成乱码并撑破字符串字面量，报错是「Unexpected token '$env:JAVA_HOME\bin'」
    这种与真实原因无关的语法错误（2026-12-08 实测踩到）。
    proto-gen 启动脚本：同一个脚本既是命令行入口，也是本地可视化界面入口。

    - 命令行：proto-gen.cmd [--check] [--platform-root=...]
    - 可视化：proto-gen-web.cmd [-Port 8767]

    同一份脚本支持两种布局（与 tools/sql-console 一致）：
      1) 源码树：game-platform\tools\proto-gen\proto-gen.cmd
         —— 先用 Maven 构建本模块，再从 target\classes 起；
      2) 发行包：<包>\bin\proto-gen.cmd
         —— 直接用包里的 lib\*.jar，不需要 Maven 和源码。

.DESCRIPTION
    脚本只做环境准备，不含业务逻辑：
      1. 找 JDK 25+（系统默认 JAVA_HOME 常是 JDK 11，直接跑会报 class file version 不支持）；
      2. 源码树布局下用 Maven 构建（默认跳过用例，-WithTests 才跑）；
      3. 组装 classpath 并启动 ProtoGenMain（或带 -Web 时启动 ProtoGenWebMain）。

    为什么是脚本而不是纯 Java：启动前必须先有 JDK（源码树还要 Maven），这一步只能由外部
    环境驱动（见 copilot-instructions 第三节的例外条款）。脚本里不做任何文本改写。

.PARAMETER Web
    启动可视化界面（ProtoGenWebMain）而不是命令行。

.PARAMETER Port
    可视化界面的监听端口，默认 8767（只绑 127.0.0.1）。

.PARAMETER SkipBuild
    源码树布局：跳过 Maven 构建与 classpath 生成，直接用上一次的 target\classes。
    改了 Java 代码又带这个开关，跑的就是旧类。

.PARAMETER WithTests
    源码树布局：构建时跑本模块用例（默认跳过，为了快速启动）。

.PARAMETER JavaHome
    显式指定 JDK 25+ 的根目录。

.PARAMETER Maven
    源码树布局：显式指定 mvn.cmd 的完整路径。

.EXAMPLE
    .\proto-gen.cmd --check

.EXAMPLE
    .\proto-gen.cmd --platform-root=G:\c5001D_JDK21\game-platform

.EXAMPLE
    .\proto-gen-web.cmd -Port 8767
#>
[CmdletBinding()]
param(
    [switch]$Web,
    [int]$Port = 8767,
    [switch]$SkipBuild,
    [switch]$WithTests,
    [string]$JavaHome = '',
    [string]$Maven = '',
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$Extra
)

$ErrorActionPreference = 'Stop'

$ScriptDir = $PSScriptRoot
$PackageRoot = if ((Split-Path $ScriptDir -Leaf) -eq 'bin') { Split-Path $ScriptDir -Parent } else { $ScriptDir }
$libDir = Join-Path $PackageRoot 'lib'
$packaged = Test-Path -LiteralPath $libDir
$platformRoot = Split-Path (Split-Path $ScriptDir -Parent) -Parent

foreach ($arg in $Extra) {
    if ($arg -like '--port=*') { $Port = [int]$arg.Substring('--port='.Length) }
}

function Get-CleanText([string]$value) {
    # 这台机器的环境变量里出现过不可见的 U+202A，直接 Join-Path 会报「驱动器不存在」。
    if ([string]::IsNullOrEmpty($value)) { return '' }
    $builder = New-Object System.Text.StringBuilder
    foreach ($ch in $value.ToCharArray()) {
        $category = [System.Globalization.CharUnicodeInfo]::GetUnicodeCategory($ch)
        if ($category -eq [System.Globalization.UnicodeCategory]::Format -or
            $category -eq [System.Globalization.UnicodeCategory]::Control) { continue }
        [void]$builder.Append($ch)
    }
    return $builder.ToString().Trim()
}

function Get-JavaMajor([string]$javaExe) {
    # java -version 把版本写到 stderr；走 cmd 重定向，避免 EA=Stop 把它当终止性错误。
    $text = (& $env:ComSpec /c "`"$javaExe`" -version 2>&1" | Out-String)
    $match = [regex]::Match($text, 'version "(\d+)')
    if ($match.Success) { return [int]$match.Groups[1].Value }
    return 0
}

function Invoke-Native([string]$exe, [string[]]$arguments) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $exe @arguments } finally { $ErrorActionPreference = $previous }
}

function Resolve-Jdk([string]$explicit) {
    $explicit = Get-CleanText $explicit
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($explicit)) { $candidates.Add((Join-Path $explicit 'bin\java.exe')) }
    $javaHomeEnv = Get-CleanText $env:JAVA_HOME
    if (-not [string]::IsNullOrWhiteSpace($javaHomeEnv)) { $candidates.Add((Join-Path $javaHomeEnv 'bin\java.exe')) }
    foreach ($dir in @((Join-Path $env:USERPROFILE '.jdks'), 'C:\Program Files\Java',
            'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Microsoft',
            'C:\Program Files\Zulu', 'C:\Program Files\BellSoft', 'C:\Program Files\Amazon Corretto')) {
        if (Test-Path -LiteralPath $dir) {
            foreach ($child in (Get-ChildItem -LiteralPath $dir -Directory -ErrorAction SilentlyContinue)) {
                $candidates.Add((Join-Path $child.FullName 'bin\java.exe'))
            }
        }
    }
    $onPath = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($onPath) { $candidates.Add($onPath.Source) }

    $found = @()
    foreach ($candidate in ($candidates | Select-Object -Unique)) {
        if (-not (Test-Path -LiteralPath $candidate)) { continue }
        $found += [pscustomobject]@{ Path = $candidate; Major = (Get-JavaMajor $candidate) }
    }
    if (-not [string]::IsNullOrWhiteSpace($explicit)) {
        $hit = $found | Where-Object { $_.Path -eq (Join-Path $explicit 'bin\java.exe') -and $_.Major -ge 25 } | Select-Object -First 1
        if ($hit) { return $hit }
    }
    $eligible = $found | Where-Object { $_.Major -ge 25 }
    $best = $eligible | Where-Object { $_.Major -eq 25 } | Select-Object -First 1
    if (-not $best) { $best = $eligible | Sort-Object Major -Descending | Select-Object -First 1 }
    if (-not $best) {
        $seen = ($found | ForEach-Object { "  $($_.Path)  (Java $($_.Major))" }) -join [Environment]::NewLine
        throw @"
找不到 JDK 25+（本工程 maven.compiler.release=25）。探测到的 JDK：
$seen
做法：安装 JDK 25+，或用 -JavaHome=<JDK 根目录> 指定。
"@
    }
    return $best
}

function Resolve-Maven([string]$explicit) {
    $explicit = Get-CleanText $explicit
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($explicit)) { $candidates.Add($explicit) }
    foreach ($envName in @('MAVEN_HOME', 'M2_HOME')) {
        $value = Get-CleanText ([Environment]::GetEnvironmentVariable($envName))
        if (-not [string]::IsNullOrWhiteSpace($value)) { $candidates.Add((Join-Path $value 'bin\mvn.cmd')) }
    }
    $onPath = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($onPath) { $candidates.Add($onPath.Source) }
    foreach ($pattern in @('G:\apache-maven-*\bin\mvn.cmd', 'C:\apache-maven-*\bin\mvn.cmd',
            'D:\apache-maven-*\bin\mvn.cmd', 'C:\Program Files\apache-maven-*\bin\mvn.cmd',
            (Join-Path $env:USERPROFILE 'apache-maven-*\bin\mvn.cmd'))) {
        foreach ($hit in (Get-ChildItem -Path $pattern -ErrorAction SilentlyContinue)) { $candidates.Add($hit.FullName) }
    }
    foreach ($candidate in ($candidates | Select-Object -Unique)) {
        if (Test-Path -LiteralPath $candidate) { return $candidate }
    }
    throw "找不到 Maven（mvn.cmd）。把 Maven 3.9+ 的 bin 加进 PATH，或用 -Maven=<mvn.cmd 完整路径> 指定。"
}

$jdk = Resolve-Jdk $JavaHome
$env:JAVA_HOME = Split-Path (Split-Path $jdk.Path)
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
Write-Host "JDK   : $env:JAVA_HOME (Java $($jdk.Major))"

if ($packaged) {
    Write-Host "布局  : 发行包 $PackageRoot（lib\*.jar，不需要 Maven）"
    $classpath = Join-Path $libDir '*'
}
else {
    Write-Host "布局  : 源码树 $PackageRoot（Maven 构建）"
    $mvn = Resolve-Maven $Maven
    $mavenJvmOpts = '--enable-native-access=ALL-UNNAMED'
    if ($jdk.Major -le 26) { $mavenJvmOpts = "$mavenJvmOpts --sun-misc-unsafe-memory-access=allow" }
    if ([string]::IsNullOrWhiteSpace($env:MAVEN_OPTS)) { $env:MAVEN_OPTS = $mavenJvmOpts }
    else { $env:MAVEN_OPTS = "$env:MAVEN_OPTS $mavenJvmOpts" }

    $classesDir = Join-Path $ScriptDir 'target\classes'
    $cpFile = Join-Path $ScriptDir 'target\proto-gen-cp.txt'
    Push-Location $platformRoot
    try {
        if (-not $SkipBuild) {
            Write-Host '构建 proto-gen ...'
            $mvnArgs = @('-B', '-q', '-pl', ':proto-gen', '-am')
            if (-not $WithTests) { $mvnArgs += '-DskipTests' }
            $mvnArgs += 'install'
            Invoke-Native $mvn $mvnArgs
            if ($LASTEXITCODE -ne 0) { throw "Maven 构建失败（退出码 $LASTEXITCODE）。去掉 -q 可看完整日志。" }
        }
        elseif (-not (Test-Path -LiteralPath $classesDir)) {
            throw "带 -SkipBuild 但找不到 $classesDir —— 先不带这个开关跑一次。"
        }
        Invoke-Native $mvn @('-B', '-q', '-pl', ':proto-gen', 'dependency:build-classpath',
            "-Dmdep.outputFile=$cpFile", '-Dmdep.includeScope=runtime')
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $cpFile)) { throw "生成 classpath 失败。" }
    }
    finally { Pop-Location }
    $classpath = "$classesDir;$((Get-Content -LiteralPath $cpFile -Raw).Trim())"
}

$mainClass = if ($Web) { 'com.zyd.game.tools.protogen.ProtoGenWebMain' } else { 'com.zyd.game.tools.protogen.ProtoGenMain' }
$javaArgs = @('-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-cp', $classpath, $mainClass)
if ($Web) { $javaArgs += "--port=$Port" }
if ($Extra) { $javaArgs += $Extra }

if ($Web) {
    Write-Host "界面  : http://127.0.0.1:$Port/   （Ctrl+C 停止）"
}
Invoke-Native $jdk.Path $javaArgs
exit $LASTEXITCODE
