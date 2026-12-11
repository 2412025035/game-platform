[CmdletBinding()]
param(
    [int]$MySqlPort = 0,
    [int]$RedisPort = 6379,
    [string]$RootPassword = 'Zyd123456',
    [switch]$Recreate,
    [switch]$SkipStart
)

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

function Invoke-MySqlSql([string]$Sql) {
    $out = & docker exec -e "MYSQL_PWD=$RootPassword" $mysqlContainer mysql -uroot --default-character-set=utf8mb4 -N -e $Sql 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "SQL 执行失败：`n$Sql`n$out"
    }
    return @($out | Where-Object { $_ -isnot [System.Management.Automation.ErrorRecord] })
}

function Invoke-MySqlFile([string]$File, [string]$Database) {
    $command = "docker exec -i -e MYSQL_PWD=$RootPassword $mysqlContainer mysql -uroot --default-character-set=utf8mb4"
    if ($Database) {
        $command += " --database=$Database"
    }
    $command += " < `"$File`""
    & cmd.exe /c $command
    if ($LASTEXITCODE -ne 0) {
        throw "SQL 执行失败：$([System.IO.Path]::GetFileName($File)) -> $Database"
    }
    $target = if ($Database) { $Database } else { '(server)' }
    Write-Host "  applied $([System.IO.Path]::GetFileName($File)) -> $target"
}

function Get-FileSha256Hex([string]$File) {
    $bytes = [System.IO.File]::ReadAllBytes($File)
    $digest = [System.Security.Cryptography.SHA256]::Create().ComputeHash($bytes)
    return ([System.BitConverter]::ToString($digest) -replace '-', '').ToLowerInvariant()
}

function Publish-LocalContentSnapshot([string]$Dir, [string]$Env) {
    if (-not (Test-Path $Dir)) {
        Write-Warning "找不到内容表产物目录：$Dir，跳过本地快照发布"
        return
    }
    $manifest = Join-Path $Dir 'manifest.jsonl'
    if (-not (Test-Path $manifest)) {
        Write-Warning "产物目录里没有 manifest.jsonl：$Dir，跳过本地快照发布"
        return
    }
    $entries = @(Get-Content -LiteralPath $manifest -Encoding UTF8 |
        Where-Object { $_.Trim() } |
        ForEach-Object { $_.Trim() | ConvertFrom-Json })
    if ($entries.Count -eq 0) {
        throw "产物清单是空的：$manifest"
    }
    # 快照 id = 清单的 sha256（清单里带每个文件的 sha256），所以内容一改 id 就变。
    # 先算 id 再判断「已生效」，否则开发期每次改完内容表重跑脚本都会被「不覆盖」挡回去，
    # 现象是库里还是旧快照、代码却已按新表生成 —— 启动报 JsonObject.get(...) 为 null。
    $snapshotId = Get-FileSha256Hex $manifest
    $active = @(Invoke-MySqlSql "SELECT SnapshotId FROM platform_config.config_snapshot WHERE Env='$Env' AND IsActive=1")
    if ($active.Count -gt 0 -and $active[0] -eq $snapshotId) {
        Write-Host "  内容表快照已是最新：$snapshotId（$Env）"
        return
    }
    if ($active.Count -gt 0) {
        Write-Host "  内容表产物已变化，重新发布（旧 $($active[0]) → 新 $snapshotId）"
    }
    foreach ($entry in $entries) {
        $file = Join-Path $Dir $entry.file
        if (-not (Test-Path $file)) {
            throw "清单列了 $($entry.table) 的 $($entry.file)，但产物目录里没有它"
        }
        if ((Get-Item -LiteralPath $file).Length -ne [int64]$entry.bytes) {
            throw "产物 $($entry.file) 的字节数与清单不符"
        }
        if ((Get-FileSha256Hex $file) -ne $entry.sha256) {
            throw "产物 $($entry.file) 的 sha256 与清单不符"
        }
    }
    $tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("gp-snapshot-" + [Guid]::NewGuid().ToString('N'))
    $null = New-Item -ItemType Directory -Path $tmpDir
    $zipPath = Join-Path $tmpDir 'snapshot.zip'
    $sqlPath = Join-Path $tmpDir 'snapshot.sql'
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
        [System.IO.Compression.ZipFile]::CreateFromDirectory($Dir, $zipPath,
            [System.IO.Compression.CompressionLevel]::Optimal, $false)
        $content = [System.IO.File]::ReadAllBytes($zipPath)
        $base64 = [Convert]::ToBase64String($content)
        $now = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        $sql = @"
INSERT INTO config_snapshot (Env, SnapshotId, Content, Bytes, Operator, Reason, CreatedAtMs, IsActive)
VALUES ('$Env', '$snapshotId', FROM_BASE64('$base64'), $($content.Length), 'init-local-db',
        '本地开发基线：common_conf/server', $now, 0)
ON DUPLICATE KEY UPDATE Content=VALUES(Content), Bytes=VALUES(Bytes),
        Operator=VALUES(Operator), Reason=VALUES(Reason), CreatedAtMs=VALUES(CreatedAtMs);
UPDATE config_snapshot SET IsActive = (SnapshotId = '$snapshotId') WHERE Env = '$Env';
"@
        [System.IO.File]::WriteAllText($sqlPath, $sql, (New-Object System.Text.UTF8Encoding($false)))
        Invoke-MySqlFile $sqlPath 'platform_config'
        Write-Host ("  已发布内容表快照 {0}（{1}，{2} 字节，{3} 张表）" -f $snapshotId, $Env, $content.Length, $entries.Count)
    } finally {
        Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

if (-not (Test-Path $composeFile)) {
    throw "找不到编排文件：$composeFile"
}
if (-not (Test-Path $schemaDir)) {
    throw "找不到建表脚本目录：$schemaDir"
}

$null = & docker info 2>$null
if ($LASTEXITCODE -ne 0) {
    throw "Docker 未运行"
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
        throw "端口 6379 已被占用，请用 -RedisPort 指定其他端口"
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
    # 固定项目名：不固定时它取当前目录名，目录一改名（zyd-game -> game-platform）
    # 就会变成另一个项目 —— 卷名换一套、数据看起来「没了」，而容器名固定会直接撞名失败。
    & docker compose -p $composeProject -f $composeFile up -d
    if ($LASTEXITCODE -ne 0) {
        throw "docker compose up 失败"
    }
}

Write-Host "等待 MySQL 与 Redis 就绪 ..."
Wait-ContainerHealthy $mysqlContainer 180
Wait-ContainerHealthy $redisContainer 60

$deadline = (Get-Date).AddSeconds(180)
$mysqlReady = $false
while (-not $mysqlReady -and (Get-Date) -lt $deadline) {
    $out = & docker exec -e "MYSQL_PWD=$RootPassword" $mysqlContainer mysql -uroot -N -e 'SELECT 1' 2>&1
    $mysqlReady = ($LASTEXITCODE -eq 0)
    if (-not $mysqlReady) {
        Start-Sleep -Seconds 3
    }
}
if (-not $mysqlReady) {
    throw "MySQL 未能接受查询：$out"
}

$pong = & docker exec $redisContainer redis-cli ping 2>&1
if ($pong -ne 'PONG') {
    throw "Redis 未就绪：$pong"
}

$managedDbs = @(
    'resource', 'platform_warzone', 'platform_config', 'platform_gm',
    'user', 'account', 'channel', 'zone', 'config', 'warzone',
    'userlog', 'zonelog', 'gm', 'gmlog', 'battle', 'stat', 'sdk_0',
    'user_z18', 'zone_u18'
)
$localDbs = @(
    'user', 'account', 'channel', 'zone', 'config', 'warzone',
    'userlog', 'zonelog', 'gm', 'gmlog', 'battle', 'stat', 'sdk_0',
    'user_z18', 'zone_u18'
)

if ($Recreate) {
    foreach ($db in $managedDbs) {
        $null = Invoke-MySqlSql "DROP DATABASE IF EXISTS ``$db``"
    }
    Write-Host "已删除数据库：$($managedDbs.Count) 个"
}

$createLocalSql = ($localDbs | ForEach-Object {
        "CREATE DATABASE IF NOT EXISTS ``$_`` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci"
    }) -join ";`n"
$null = Invoke-MySqlSql $createLocalSql

Write-Host "执行建库/建表脚本 ..."
Invoke-MySqlFile (Join-Path $schemaDir '00-server.create-databases.sql') $null
Invoke-MySqlFile (Join-Path $schemaDir '05-resource.schema.sql') 'resource'
Invoke-MySqlFile (Join-Path $schemaDir '06-resource.schema.sql') 'resource'
Invoke-MySqlFile (Join-Path $schemaDir '10-platform_warzone.schema.sql') 'platform_warzone'
Invoke-MySqlFile (Join-Path $schemaDir '11-platform_config.schema.sql') 'platform_config'
Invoke-MySqlFile (Join-Path $schemaDir '13-platform_gm.schema.sql') 'platform_gm'
Get-ChildItem (Join-Path $schemaDir '90-external') -Filter '*.sql' | Sort-Object Name | ForEach-Object {
    $targetDb = $_.Name -replace '\.schema\.sql$', ''
    Invoke-MySqlFile $_.FullName $targetDb
}
Invoke-MySqlFile (Join-Path $schemaDir '92-resource.local-overlay.sql') 'resource'
Invoke-MySqlFile (Join-Path $schemaDir '20-user_z.schema.sql') 'user_z18'

$account = "root/$RootPassword"
$null = Invoke-MySqlSql "UPDATE resource.physicaldbsource SET IP='127.0.0.1', Port=$MySqlPort, AccountLevel1='$account', AccountLevel2='$account', AccountLevel3='$account' WHERE Name='rds001'"
if ($RedisPort -ne 6379) {
    $null = Invoke-MySqlSql "UPDATE resource.redissource SET Urls='127.0.0.1:$RedisPort'"
}

$requiredResource = @(
    'resourceconf', 'logicdbsource', 'physicaldbsource', 'redissource', 'redisresourceconf',
    'commonconfig', 'packagestateconfig', 'idgenerator', 'idgeneratorw', 'zoneconfig',
    'zoneunit', 'zonemergerecord', 'nodeconfig', 'zonestate', 'zoneplatformstate', 'zone_user_seq'
)
$existingResource = @(Invoke-MySqlSql "SELECT table_name FROM information_schema.tables WHERE table_schema='resource'")
$missingResource = $requiredResource | Where-Object { $existingResource -notcontains $_ }
if ($missingResource) {
    throw "资源库缺表：$($missingResource -join ', ')"
}

$requiredPlayer = @('user_item', 'user_item_ledger', 'user_item_command', 'user_mail')
$existingPlayer = @(Invoke-MySqlSql "SELECT table_name FROM information_schema.tables WHERE table_schema='user_z18'")
$missingPlayer = $requiredPlayer | Where-Object { $existingPlayer -notcontains $_ }
if ($missingPlayer) {
    throw "玩家分片库 user_z18 缺表：$($missingPlayer -join ', ')"
}

Write-Host "发布本地内容表快照 ..."
Publish-LocalContentSnapshot (Join-Path $repoRoot 'common_conf\server') 'dev'

$counts = Invoke-MySqlSql @'
SELECT 'resourceconf', COUNT(*) FROM resource.resourceconf
UNION ALL SELECT 'logicdbsource', COUNT(*) FROM resource.logicdbsource
UNION ALL SELECT 'physicaldbsource', COUNT(*) FROM resource.physicaldbsource
UNION ALL SELECT 'redissource', COUNT(*) FROM resource.redissource
UNION ALL SELECT 'nodeconfig', COUNT(*) FROM resource.nodeconfig
UNION ALL SELECT 'zoneunit', COUNT(*) FROM resource.zoneunit
UNION ALL SELECT 'zoneconfig', COUNT(*) FROM resource.zoneconfig
UNION ALL SELECT 'config_snapshot(active)', COUNT(*) FROM platform_config.config_snapshot WHERE IsActive = 1
'@

Write-Host ''
Write-Host ("MySQL : 127.0.0.1:{0}  (container {1}, user root/{2})" -f $MySqlPort, $mysqlContainer, $RootPassword)
Write-Host ("Redis : 127.0.0.1:{0}  (container {1})" -f $RedisPort, $redisContainer)
Write-Host '表行数:'
$counts | ForEach-Object { Write-Host "  $_" }
Write-Host 'VERIFY_OK'

if ($MySqlPort -ne 3306) {
    Write-Warning ("MySQL 映射在 $MySqlPort，而 msWorkspaceConfig.xml 的 Resource_URL 默认写 " +
        "127.0.0.1:3306（docker-compose.yml 的默认宿主端口）。用本容器时请把那一行改成 " +
        "127.0.0.1:$MySqlPort，或腾出 3306 后重建。" +
        "业务库连接已写入 resource.physicaldbsource.Port=$MySqlPort。")
}