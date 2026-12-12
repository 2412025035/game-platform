[CmdletBinding()]
param(
    [int]$MySqlPort = 0,
    [int]$RedisPort = 0,
    [string]$RootPassword = 'Zyd123456',
    [switch]$SkipStart,
    [switch]$SkipBuild,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$JavaArgs
)

# 只负责本地 MySQL/Redis 容器、端口与健康检查；建库、建表、快照、校验和删档范围
# 全部由 ops-toolkit 的 Java 入口负责，避免 PowerShell 与 Java 各维护一份库名/DDL 清单。
#
# 常用方式：
#   .\scripts\init-local-db.ps1
#   .\scripts\init-local-db.ps1 --zone-id=19
#   .\scripts\init-local-db.ps1 --scope=zone --dry-run
#   .\scripts\init-local-db.ps1 --scope=zone --confirm=<计划里的完整令牌>
# 删档不给 --confirm 时只会打印计划并退出 2，不会执行 SQL。

# Windows PowerShell 5 会把原生命令（docker/mvn/java）写到 stderr 的普通警告
# 在 ErrorActionPreference=Stop 时包装成 NativeCommandError。这里沿用 Continue，
# 每个关键原生命令后显式检查 $LASTEXITCODE；真正的逻辑错误仍由 throw 终止。
$ErrorActionPreference = 'Continue'

$repoRoot = Split-Path -Parent $PSScriptRoot
$schemaDir = Join-Path $repoRoot 'db\schema'
$composeFile = Join-Path $repoRoot 'docker-compose.yml'
$mysqlContainer = 'zyd-game-mysql'
$redisContainer = 'zyd-game-redis'
$composeProject = 'zyd-game'

function Test-PortInUse([int]$Port) {
    $listener = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue
    return [bool]$listener
}

function Test-ContainerRunning([string]$Name) {
    $running = & docker ps --filter "name=$Name" --format '{{.Names}}'
    return (@($running) -contains $Name)
}

function Get-ContainerHostPort([string]$Name, [int]$ContainerPort) {
    $mapping = & docker port $Name $ContainerPort 2>$null | Select-Object -First 1
    if (-not $mapping) {
        throw "无法读取容器 $Name 的端口映射"
    }
    return [int](($mapping -split ':')[-1])
}

function Wait-ContainerHealthy([string]$Name, [int]$TimeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $status = & docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' $Name 2>$null
        if ($status -eq 'healthy' -or $status -eq 'running') {
            return
        }
        Start-Sleep -Seconds 3
    }
    throw "容器 $Name 未在 $TimeoutSeconds 秒内就绪"
}

function Get-JavaMajorVersion([string]$JavaHome) {
    $releaseFile = Join-Path $JavaHome 'release'
    if (Test-Path -LiteralPath $releaseFile) {
        $line = Get-Content -LiteralPath $releaseFile -ErrorAction SilentlyContinue |
            Where-Object { $_ -like 'JAVA_VERSION=*' } | Select-Object -First 1
        if ($line -and $line -match 'JAVA_VERSION="(\d+)') {
            return [int]$Matches[1]
        }
    }
    return 0
}

function Initialize-Jdk25 {
    # 本机可能只有 JRE 8 在 PATH 上，而工程按 release 25 编译。只在当前 JAVA_HOME
    # 不是可用 JDK 25+ 时查找用户已安装的 JDK，不修改系统环境变量。
    if ($env:JAVA_HOME -and
        (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\javac.exe')) -and
        (Get-JavaMajorVersion $env:JAVA_HOME) -ge 25) {
        return
    }
    $roots = @((Join-Path $env:USERPROFILE '.jdks'), 'C:\Program Files\Java')
    $candidates = foreach ($root in $roots) {
        if (Test-Path -LiteralPath $root) {
            Get-ChildItem -LiteralPath $root -Directory -ErrorAction SilentlyContinue |
                Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin\javac.exe') }
        }
    }
    $jdk = $candidates |
        ForEach-Object { [pscustomobject]@{ Home = $_.FullName; Version = (Get-JavaMajorVersion $_.FullName) } } |
        Where-Object { $_.Version -ge 25 } |
        Sort-Object Version -Descending |
        Select-Object -First 1
    if (-not $jdk) {
        throw '找不到 JDK 25+。请把 JAVA_HOME 指向 JDK 25+ 后重试（不要用 JRE 运行 Maven 编译）。'
    }
    $env:JAVA_HOME = $jdk.Home
    $env:Path = (Join-Path $jdk.Home 'bin') + ';' + $env:Path
    Write-Host "JAVA_HOME=$($jdk.Home)"
}

function ConvertTo-JavaProperty([string]$Value) {
    if ($null -eq $Value) {
        return ''
    }
    if ($Value -match "[`r`n]") {
        throw '数据库口令不能包含换行'
    }
    # java.util.Properties 的转义规则；口令只写入系统临时目录，不进仓库、不打印。
    return $Value.Replace('\', '\\').Replace('=', '\=').Replace(':', '\:')
}

if ($JavaArgs -and (@($JavaArgs) -contains '-Recreate' -or @($JavaArgs) -contains '--recreate')) {
    throw '--recreate 已从初始化脚本移除。删档请显式传 --scope=zone|player|all，并复制计划中的 --confirm 令牌。'
}

if (-not (Test-Path $composeFile)) {
    throw "找不到编排文件：$composeFile"
}
if (-not (Test-Path $schemaDir)) {
    throw "找不到建表脚本目录：$schemaDir"
}

$null = & docker info 2>$null
if ($LASTEXITCODE -ne 0) {
    throw 'Docker 未运行'
}

if ($MySqlPort -eq 0) {
    if (Test-ContainerRunning $mysqlContainer) {
        $MySqlPort = Get-ContainerHostPort $mysqlContainer 3306
    } elseif (Test-PortInUse 3306) {
        $MySqlPort = 3307
    } else {
        $MySqlPort = 3306
    }
}

if ($RedisPort -eq 0) {
    if (Test-ContainerRunning $redisContainer) {
        $RedisPort = Get-ContainerHostPort $redisContainer 6379
    } elseif (Test-PortInUse 6379) {
        throw '端口 6379 已被占用，请用 -RedisPort 指定其他端口'
    } else {
        $RedisPort = 6379
    }
}

if (-not (Test-ContainerRunning $mysqlContainer) -and (Test-PortInUse $MySqlPort)) {
    throw "端口 $MySqlPort 已被占用，请用 -MySqlPort 指定其他端口"
}
if (-not (Test-ContainerRunning $redisContainer) -and (Test-PortInUse $RedisPort)) {
    throw "端口 $RedisPort 已被占用，请用 -RedisPort 指定其他端口"
}

if (-not $SkipStart) {
    $env:MYSQL_HOST_PORT = $MySqlPort
    $env:REDIS_HOST_PORT = $RedisPort
    $env:MYSQL_ROOT_PASSWORD = $RootPassword
    # 固定项目名：目录改名后若项目名变化，会换一套卷并造成「数据没了」的假象。
    & docker compose -p $composeProject -f $composeFile up -d
    if ($LASTEXITCODE -ne 0) {
        throw 'docker compose up 失败'
    }
}

Write-Host '等待 MySQL 与 Redis 就绪 ...'
Wait-ContainerHealthy $mysqlContainer 180
Wait-ContainerHealthy $redisContainer 60

$deadline = (Get-Date).AddSeconds(180)
$mysqlReady = $false
$mysqlOutput = ''
while (-not $mysqlReady -and (Get-Date) -lt $deadline) {
    $mysqlOutput = & docker exec -e "MYSQL_PWD=$RootPassword" $mysqlContainer mysql -uroot -N -e 'SELECT 1' 2>&1
    $mysqlReady = ($LASTEXITCODE -eq 0)
    if (-not $mysqlReady) {
        Start-Sleep -Seconds 3
    }
}
if (-not $mysqlReady) {
    throw "MySQL 未能接受查询：$mysqlOutput"
}

$pong = & docker exec $redisContainer redis-cli ping 2>&1
if ($pong -ne 'PONG') {
    throw "Redis 未就绪：$pong"
}

Initialize-Jdk25
$mvn = Get-Command mvn.cmd -ErrorAction SilentlyContinue
if (-not $mvn) {
    $mvn = Get-Command mvn -ErrorAction Stop
}

Push-Location $repoRoot
$cpFile = Join-Path $repoRoot 'ops-toolkit\target\cp.txt'
$dbPropertiesFile = Join-Path ([System.IO.Path]::GetTempPath()) ("game-platform-db-" + [Guid]::NewGuid().ToString('N') + '.properties')
try {
    if (-not $SkipBuild) {
        Write-Host '编译 ops-toolkit 及其依赖模块 ...'
        & $mvn.Source -B -o -q -pl ops-toolkit -am -DskipTests compile
        if ($LASTEXITCODE -ne 0) {
            throw "Maven compile 失败（退出码 $LASTEXITCODE）"
        }
        # -am 让反应堆内模块也参与依赖解析；所有模块写同一个绝对路径，
        # ops-toolkit 在反应堆最后，最终留下的是它的完整 classpath。
        & $mvn.Source -B -o -q -pl ops-toolkit -am dependency:build-classpath `
            "-Dmdep.outputFile=$cpFile" '-Dmdep.includeScope=test'
        if ($LASTEXITCODE -ne 0) {
            throw "生成 ops-toolkit classpath 失败（退出码 $LASTEXITCODE）"
        }
    }

    if (-not (Test-Path -LiteralPath $cpFile)) {
        throw "找不到 $cpFile；不要同时使用 -SkipBuild，或先执行一次 Maven 构建"
    }

    # 各模块 target/classes 必须在依赖 jar 之前，否则可能加载到旧 mainserver jar。
    $moduleClasses = @(
        'ops-toolkit', 'mainserver', 'engine', 'engine-api', 'misc',
        'data-support', 'protobuf-support', 'config-tables'
    ) | ForEach-Object { Join-Path $repoRoot "$_\target\classes" }
    $dependencyCp = (Get-Content -LiteralPath $cpFile -Raw).Trim()
    $classpath = (@($moduleClasses) -join ';') + ';' + $dependencyCp

    $propertyLines = [string[]]@(
        ('url=jdbc:mysql://127.0.0.1:' + $MySqlPort + '/resource?permitMysqlScheme=true'),
        'user=root',
        ('password=' + (ConvertTo-JavaProperty $RootPassword)),
        'driver=org.mariadb.jdbc.Driver'
    )
    $properties = [string]::Join([Environment]::NewLine, $propertyLines)
    [System.IO.File]::WriteAllText($dbPropertiesFile, $properties + "`n",
        (New-Object System.Text.UTF8Encoding($false)))

    $isRecreate = [bool]($JavaArgs | Where-Object { $_ -like '--scope=*' })
    $mainClass = if ($isRecreate) {
        'com.zyd.game.gameserver.ops.RecreateServerMain'
    } else {
        'com.zyd.game.gameserver.ops.OpenServerMain'
    }

    Write-Host ''
    Write-Host ("MySQL : 127.0.0.1:{0}  (container {1})" -f $MySqlPort, $mysqlContainer)
    Write-Host ("Redis : 127.0.0.1:{0}  (container {1})" -f $RedisPort, $redisContainer)
    Write-Host ("Java  : {0}" -f $mainClass)
    Write-Host ''

    # 包装脚本知道本次容器实际端口；非默认端口时同步到 resource.redissource。
    # 默认 6379 不主动传 --redis-port，避免重跑时覆盖部署方已有的其它 Redis 地址。
    # 其余参数原样透传；数组调用不经 shell 拼接，--confirm 不会被二次解释。
    $javaCommandArgs = [System.Collections.Generic.List[string]]::new()
    $javaCommandArgs.Add('-Dstdout.encoding=UTF-8')
    $javaCommandArgs.Add('-Dstderr.encoding=UTF-8')
    $javaCommandArgs.Add('-cp')
    $javaCommandArgs.Add($classpath)
    $javaCommandArgs.Add($mainClass)
    $javaCommandArgs.Add("--db-properties=$dbPropertiesFile")
    $javaCommandArgs.Add("--schema-dir=$schemaDir")
    if ($RedisPort -ne 6379 -and -not ($JavaArgs -like '--redis-port=*')) {
        $javaCommandArgs.Add("--redis-port=$RedisPort")
    }
    if ($JavaArgs) {
        $javaCommandArgs.AddRange([string[]]$JavaArgs)
    }
    & (Join-Path $env:JAVA_HOME 'bin\java.exe') @javaCommandArgs
    $javaExitCode = $LASTEXITCODE
    if ($null -eq $javaExitCode) {
        throw 'Java 未能启动（没有取得退出码）'
    }
} finally {
    Remove-Item -LiteralPath $dbPropertiesFile -Force -ErrorAction SilentlyContinue
    Pop-Location
}

if ($MySqlPort -ne 3306) {
    Write-Warning ("MySQL 映射在 $MySqlPort；msWorkspaceConfig.xml 的 Resource_URL 若仍为 " +
        "127.0.0.1:3306，需要改成同一端口。业务库地址已由 OpenServerMain 写入。")
}

exit $javaExitCode
