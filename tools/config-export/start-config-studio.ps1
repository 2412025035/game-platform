#Requires -Version 5.1
<#
.SYNOPSIS
    启动 config-studio（本地导表页面）。同一个脚本支持两种布局：

      1) 源码树：game-platform\tools\config-export\start-config-studio.cmd
         —— 先用 Maven 构建 config-export（连带 config-tables 等依赖），再从 target\classes 起服务；
      2) 发行包：<包>\bin\start-config-studio.cmd
         —— 直接用包里的 lib\*.jar 起服务，不需要 Maven，也不需要源码。

    布局靠「脚本所在目录的上一级有没有 lib\」判断，见 $packaged。这样一份脚本
    只维护一处，不会出现「源码树能跑、发行包跑不起来」的漂移。

.DESCRIPTION
    脚本只做三件"环境准备"的事，不含业务逻辑：
      1. 找到 JDK 25+（系统默认的 JAVA_HOME 是 JDK 11，直接跑会报 class file version 不支持）；
      2. 源码树布局下用 Maven 构建（默认跳过用例，-WithTests 才跑）；
      3. 组装 classpath 并启动 com.zyd.game.config.export.ConfigStudioMain。

    为什么是脚本而不是 Java 工具：启动前必须先有 JDK（源码树还要 Maven），这一步只能由
    外部环境驱动（见 copilot-instructions §三 的例外条款）。脚本里不做任何文本改写。

    默认行为：Luban 工程目录 = 源码树下的 game-platform\export / 发行包下的 <包>\export
    （后端按目录里有没有 luban.conf 判断，见 StudioBackends）；
    端口 8765（与 gm 的 17000 错开）；启动后自动打开浏览器；Ctrl+C 停止。

.PARAMETER Port
    监听端口，默认 8765。也接受 --port=<N>（Java 风格参数，便于和文档里的命令对照）。

.PARAMETER Root
    Luban 工程根（含 luban.conf；选它的上级或下级也能识别，最多向上/向下搜 3 层）。
    产物目录不在这里配置：它由 luban.conf 的导出参数决定，本工程的产物是
    game-platform\common_conf\server。

.PARAMETER NoBrowser
    不自动打开浏览器（无头环境、或想自己贴地址时用）。

.PARAMETER SkipBuild
    源码树布局：跳过 Maven 构建，直接用上一次的 target\classes。改了 Java 代码又带这个开关，
    跑的就是旧类 —— 只在确认没改代码时用。发行包布局下忽略。

.PARAMETER WithTests
    源码树布局：构建时跑用例（默认 -DskipTests，为了"快速启动"）。发行包布局下忽略。

.PARAMETER JavaHome
    显式指定 JDK 25+ 的根目录（默认自动探测 JAVA_HOME、%USERPROFILE%\.jdks、常见安装目录）。

.PARAMETER Maven
    源码树布局：显式指定 mvn.cmd 的完整路径（默认自动探测 MAVEN_HOME/M2_HOME/PATH/常见目录）。

.EXAMPLE
    .\start-config-studio.cmd

.EXAMPLE
    .\start-config-studio.cmd -Port 9000 -NoBrowser

.EXAMPLE
    .\start-config-studio.ps1 -SkipBuild --root=G:\c5001D_JDK21\game-platform\export
#>
[CmdletBinding()]
param(
    [int]$Port = 8765,
    [string]$Root = '',
    [switch]$NoBrowser,
    [switch]$SkipBuild,
    [switch]$WithTests,
    [string]$JavaHome = '',
    [string]$Maven = '',
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$Extra
)

$ErrorActionPreference = 'Stop'

$ScriptDir = $PSScriptRoot
# 发行包的脚本在 bin\ 下，lib\ 与 bin\ 同级；源码树的脚本在模块根，没有 lib\。
$PackageRoot = if ((Split-Path $ScriptDir -Leaf) -eq 'bin') {
    Split-Path $ScriptDir -Parent
}
else {
    $ScriptDir
}
$libDir = Join-Path $PackageRoot 'lib'
$packaged = Test-Path -LiteralPath $libDir

# 源码树布局下本模块在 game-platform/tools/config-export，game-platform 是脚本目录的上两级
# （2026-12-02 从 game-platform/config-export 下移到 tools 层；少退一级会找不到 export/ 与 Maven 根）。
$platformRoot = Split-Path (Split-Path $ScriptDir -Parent) -Parent

function Get-DefaultRoot {
    if ($packaged) {
        return Join-Path $PackageRoot 'export'
    }
    return Join-Path $platformRoot 'export'
}

if ([string]::IsNullOrWhiteSpace($Root)) {
    $Root = Get-DefaultRoot
}

# --port= / --root= 是 Java 工具的参数风格；脚本自己也认，免得同一个值出现两种写法时打印错地址。
foreach ($arg in $Extra) {
    if ($arg -like '--port=*') {
        $Port = [int]$arg.Substring('--port='.Length)
    }
    elseif ($arg -like '--root=*') {
        $Root = $arg.Substring('--root='.Length)
    }
}

function Get-CleanText([string]$value) {
    # 这台机器的环境变量里出现过不可见的 U+202A（settings.xml 同样踩过），
    # 直接 Join-Path 会报「驱动器 'G' 不存在」。统一剥掉 Format/Control 类字符。
    if ([string]::IsNullOrEmpty($value)) { return '' }
    $builder = New-Object System.Text.StringBuilder
    foreach ($ch in $value.ToCharArray()) {
        $category = [System.Globalization.CharUnicodeInfo]::GetUnicodeCategory($ch)
        if ($category -eq [System.Globalization.UnicodeCategory]::Format -or
            $category -eq [System.Globalization.UnicodeCategory]::Control) {
            continue
        }
        [void]$builder.Append($ch)
    }
    return $builder.ToString().Trim()
}

function Get-JavaMajor([string]$javaExe) {
    # 走 cmd 的重定向而不是 PowerShell 的 2>&1：java -version 把版本写到 stderr，
    # 在 $ErrorActionPreference='Stop' 下会被当成终止性错误，探测就永远拿到 0。
    $text = (& $env:ComSpec /c "`"$javaExe`" -version 2>&1" | Out-String)
    $match = [regex]::Match($text, 'version "(\d+)')
    if ($match.Success) {
        return [int]$match.Groups[1].Value
    }
    return 0
}

# 原生命令的 stderr（mvn 的 JVM 警告、java 的告警）在 EA=Stop 下会抛异常，
# 所以这些调用统一在 Continue 下执行，失败与否只看 $LASTEXITCODE。
function Invoke-Native([string]$exe, [string[]]$arguments) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $exe @arguments
    }
    finally {
        $ErrorActionPreference = $previous
    }
}

function Resolve-Jdk([string]$Explicit) {
    $Explicit = Get-CleanText $Explicit
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($Explicit)) {
        $candidates.Add((Join-Path $Explicit 'bin\java.exe'))
    }
    $javaHomeEnv = Get-CleanText $env:JAVA_HOME
    if (-not [string]::IsNullOrWhiteSpace($javaHomeEnv)) {
        $candidates.Add((Join-Path $javaHomeEnv 'bin\java.exe'))
    }

    $roots = @(
        (Join-Path $env:USERPROFILE '.jdks'),
        'C:\Program Files\Java',
        'C:\Program Files\Eclipse Adoptium',
        'C:\Program Files\Microsoft',
        'C:\Program Files\Zulu',
        'C:\Program Files\BellSoft',
        'C:\Program Files\Amazon Corretto'
    )
    foreach ($dir in $roots) {
        if (Test-Path -LiteralPath $dir) {
            foreach ($child in (Get-ChildItem -LiteralPath $dir -Directory -ErrorAction SilentlyContinue)) {
                $candidates.Add((Join-Path $child.FullName 'bin\java.exe'))
            }
        }
    }

    $onPath = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($onPath) {
        $candidates.Add($onPath.Source)
    }

    $found = @()
    foreach ($candidate in ($candidates | Select-Object -Unique)) {
        if (-not (Test-Path -LiteralPath $candidate)) { continue }
        $found += [pscustomobject]@{ Path = $candidate; Major = (Get-JavaMajor $candidate) }
    }

    # 显式指定的优先；否则优先正好 25（本工程验证过的版本），再退到 25 以上的最高版本。
    if (-not [string]::IsNullOrWhiteSpace($Explicit)) {
        $explicit = $found | Where-Object { $_.Path -eq (Join-Path $Explicit 'bin\java.exe') -and $_.Major -ge 25 } |
            Select-Object -First 1
        if ($explicit) {
            return $explicit
        }
    }
    $eligible = $found | Where-Object { $_.Major -ge 25 }
    $best = $eligible | Where-Object { $_.Major -eq 25 } | Select-Object -First 1
    if (-not $best) {
        $best = $eligible | Sort-Object Major -Descending | Select-Object -First 1
    }
    if (-not $best) {
        $seen = ($found | ForEach-Object { "  $($_.Path)  (Java $($_.Major))" }) -join [Environment]::NewLine
        throw @"
找不到 JDK 25+（本工程 maven.compiler.release=25）。
探测到的 JDK：
$seen
做法：安装 JDK 25+，或用 -JavaHome=<JDK 根目录> 指定，例如：
  .\start-config-studio.cmd -JavaHome "C:\Users\$env:USERNAME\.jdks\ms-25.0.4.1"
"@
    }
    return $best
}

function Resolve-Maven([string]$Explicit) {
    $Explicit = Get-CleanText $Explicit
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($Explicit)) {
        $candidates.Add($Explicit)
    }
    foreach ($envName in @('MAVEN_HOME', 'M2_HOME')) {
        $value = Get-CleanText ([Environment]::GetEnvironmentVariable($envName))
        if (-not [string]::IsNullOrWhiteSpace($value)) {
            $candidates.Add((Join-Path $value 'bin\mvn.cmd'))
        }
    }
    $onPath = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($onPath) {
        $candidates.Add($onPath.Source)
    }
    foreach ($pattern in @(
            'G:\apache-maven-*\bin\mvn.cmd',
            'C:\apache-maven-*\bin\mvn.cmd',
            'D:\apache-maven-*\bin\mvn.cmd',
            'C:\Program Files\apache-maven-*\bin\mvn.cmd',
            'C:\Program Files\Apache\maven*\bin\mvn.cmd',
            (Join-Path $env:USERPROFILE 'apache-maven-*\bin\mvn.cmd'))) {
        foreach ($hit in (Get-ChildItem -Path $pattern -ErrorAction SilentlyContinue)) {
            $candidates.Add($hit.FullName)
        }
    }

    foreach ($candidate in ($candidates | Select-Object -Unique)) {
        if (Test-Path -LiteralPath $candidate) {
            return $candidate
        }
    }
    throw @"
找不到 Maven（mvn.cmd）。做法：把 Maven 3.9+ 的 bin 加进 PATH，或用 -Maven=<mvn.cmd 完整路径> 指定。
（用发行包时不需要 Maven：bin\ 的同级有 lib\ 就走发行包布局。）
"@
}

$Root = Get-CleanText $Root
if ([string]::IsNullOrWhiteSpace($Root)) {
    $Root = Get-DefaultRoot
}

$jdk = Resolve-Jdk $JavaHome

$env:JAVA_HOME = Split-Path (Split-Path $jdk.Path)
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

Write-Host "JDK    : $env:JAVA_HOME (Java $($jdk.Major))"
if ($packaged) {
    Write-Host "布局   : 发行包 $PackageRoot（lib\*.jar，不需要 Maven）"
}
else {
    Write-Host "布局   : 源码树 $PackageRoot（Maven 构建）"
}
Write-Host "描述符目录: $Root"
Write-Host "端口   : $Port"

if ($packaged) {
    if ($SkipBuild -or $WithTests) {
        Write-Host "（发行包不需要构建：-SkipBuild / -WithTests 被忽略）"
    }
    $classpath = Join-Path $libDir '*'
}
else {
    $mvn = Resolve-Maven $Maven
    Write-Host "Maven  : $mvn"

    # 压掉 Maven 在 JDK 25 上的两条启动告警（jansi 的 native access、guava 的 Unsafe）。
    # 它们不是错误，但在"快速启动"里看起来像出错；--sun-misc-unsafe-memory-access 只在 23~26 存在，
    # 更高版本可能已移除，所以只在确认的版本区间里加。
    $mavenJvmOpts = '--enable-native-access=ALL-UNNAMED'
    if ($jdk.Major -le 26) {
        $mavenJvmOpts = "$mavenJvmOpts --sun-misc-unsafe-memory-access=allow"
    }
    if ([string]::IsNullOrWhiteSpace($env:MAVEN_OPTS)) {
        $env:MAVEN_OPTS = $mavenJvmOpts
    }
    else {
        $env:MAVEN_OPTS = "$env:MAVEN_OPTS $mavenJvmOpts"
    }

    $moduleDir = $ScriptDir
    $classesDir = Join-Path $moduleDir 'target\classes'
    $cpFile = Join-Path $moduleDir 'target\studio-cp.txt'

    Push-Location $platformRoot
    try {
        if (-not $SkipBuild) {
            Write-Host ''
            Write-Host '构建 config-export（连带 config-tables 等依赖）...'
            $mvnArgs = @('-B', '-q', '-pl', ':config-export', '-am')
            if (-not $WithTests) { $mvnArgs += '-DskipTests' }
            $mvnArgs += 'install'
            Invoke-Native $mvn $mvnArgs
            if ($LASTEXITCODE -ne 0) {
                throw "Maven 构建失败（退出码 $LASTEXITCODE）。加上 -WithTests 可看到用例输出；完整日志去掉 -q 再跑一次。"
            }
        }
        elseif (-not (Test-Path -LiteralPath $classesDir)) {
            throw "带 -SkipBuild 但找不到 $classesDir —— 先不带这个开关跑一次。"
        }

        Write-Host '生成运行时 classpath ...'
        Invoke-Native $mvn @('-B', '-q', '-pl', ':config-export', 'dependency:build-classpath',
            "-Dmdep.outputFile=$cpFile", '-Dmdep.includeScope=runtime')
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $cpFile)) {
            throw "生成 classpath 失败（退出码 $LASTEXITCODE）。"
        }
    }
    finally {
        Pop-Location
    }

    $classpath = "$classesDir;$((Get-Content -LiteralPath $cpFile -Raw).Trim())"
}

if (-not (Test-Path -LiteralPath $Root)) {
    Write-Warning "工程目录不存在：$Root（服务仍会启动，页面里可以点选其它目录）"
}
else {
    $confCount = 0
    try {
        $confCount = @(Get-ChildItem -LiteralPath $Root -Recurse -Depth 3 -Filter 'luban.conf' -File -ErrorAction SilentlyContinue).Count
    }
    catch {
        $confCount = 0
    }
    if ($confCount -eq 0) {
        Write-Warning "工程目录里没有 luban.conf：$Root（页面里可以再点选；Luban 工程根必须含 luban.conf）"
    }
}

$javaArgs = @(
    '-Dstdout.encoding=UTF-8',
    '-Dstderr.encoding=UTF-8',
    '-cp', $classpath,
    'com.zyd.game.config.export.ConfigStudioMain',
    "--port=$Port",
    "--root=$Root"
)
if ($NoBrowser) { $javaArgs += '--no-browser' }
if ($Extra) { $javaArgs += $Extra }

Write-Host ''
Write-Host "启动 config-studio：http://127.0.0.1:$Port/   （Ctrl+C 停止）"
Invoke-Native $jdk.Path $javaArgs
exit $LASTEXITCODE
