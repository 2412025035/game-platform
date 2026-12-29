# db 执行顺序

> **来源（2026-12-29 重组）**：原 `db/README.md` 「执行顺序」小节，正文原样迁移，小节标题沿用。
> 入口与目录见 `db/README.md`。

## 执行顺序

**推荐：一条命令建好整个本地库**（含资源库）：

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
cd game-platform
mvn -B -o -q -pl ops-toolkit dependency:build-classpath -Dmdep.outputFile=target\cp.txt -Dmdep.includeScope=test
$cp = "ops-toolkit\target\classes;$(Get-Content ops-toolkit\target\cp.txt -Raw)"
& "$env:JAVA_HOME\bin\java.exe" '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp $cp `
  com.zyd.game.gameserver.ops.LocalResourceDbInitializer `
  --db-properties=C:\secure\platform-db.properties --platform-db-dir=db
```

> 本工具只做基础初始化，**不删库、不接受 `--recreate`**。需要删档重建时用
> `RecreateServerMain --scope=zone|player|all`：先不带 `--confirm` 运行获取计划与令牌，
> 再把令牌逐字复制到 `--confirm=<token>`。日常一键流程也可以用 `scripts/init-local-db.ps1`。

> 固定路径可以写进工作目录的 `ops.properties`（模板 `ops-toolkit/ops.properties.example`），
> 之后 `--db-properties` / `--platform-db-dir` 都可以不写。`ops-toolkit` 是**运维工具模块**：
> 随发布件交付，但不参与启动、只由人工执行（见 `ops-toolkit/pom.xml`）。

它做四件事（2026-12-02 起，不再依赖外部迁移链）：按相对路径顺序执行 `schema/` 下的脚本
（目标库由文件名决定；`00-` 只建库）→ 把 `20-user_z.schema.sql` 应用到
`--player-db`（默认 `user_z18`）→ 建本地专用库（8 个外部库 / 5 个空库 / `zone_u18`）→
用仓库外 properties 填 `PhysicalDbSource` 账号并校验 16 张资源库表、4 张玩家表
（`user_item` / `user_item_ledger` / `user_item_command` / `user_mail`）与关键列（`VERIFY_OK`）。 **口令只从仓库外的
properties 读**，本目录里没有、也不该有口令。
`--platform-db-dir` 可以指向 `game-platform/db` 或 `game-platform/db/schema`（两者都认）。
细节与实测见 `docs/reference/database-schema.md` §5.0。

**只想手工跑本目录的脚本**（不经过 Java 工具）：按文件名的目标段选库，**不要**在脚本里写 `USE`：

```powershell
$mysql = 'G:\mysql-5.7.44-winx64\bin\mysql.exe'
$cnf   = "$env:LOCALAPPDATA\mysql-client.cnf"     # 仓库之外，见 docs/reference/database-schema.md §5
$schema = 'G:\c5001D_JDK21\game-platform\db\schema'
# 00- 只建库：不选库执行
& cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" < `"$schema\00-server.create-databases.sql`""
# 单库脚本：文件名第 2 段就是目标库
foreach ($f in @('05-resource.schema.sql','06-resource.schema.sql','07-resource.schema.sql','10-platform_warzone.schema.sql',
                 '11-platform_config.schema.sql','13-platform_gm.schema.sql',
                 '92-resource.local-overlay.sql')) {
  $db = ($f -split '-')[1].Split('.')[0]
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" --database=$db < `"$schema\$f`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$f" }
}
# 外部库结构（90-external/）
foreach ($f in Get-ChildItem "$schema\90-external" -Filter '*.sql' | Sort-Object Name) {
  $db = $f.Name.Split('.')[0]
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" --database=$db < `"$($f.FullName)`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$($f.Name)" }
}
```

序号就是执行顺序：`00` 建库 → `05` 资源库结构 → `10`/`11`/`13` game-platform 自己的表 →
`90-external/` 外部库结构 → `92` 资源库覆盖层。除 `92` 外都是幂等的（`CREATE ... IF NOT EXISTS`），
可以重复跑；`92` 全部是 `UPDATE` / `INSERT ... ON DUPLICATE KEY UPDATE`，也可以重复跑。

**`20-user_z.schema.sql` 不在上面的循环里**：它是分片脚本，必须落到每个玩家分片库
（本地是 `user_z18`）。手工执行时逐个库应用，例如：

```powershell
& cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" user_z18 < `"G:\c5001D_JDK21\game-platform\db\schema\20-user_z.schema.sql`""
```

漏掉这一步的表现不是报错，而是「玩家登录正常、物品与邮件表不存在」—— 所以 `LocalResourceDbInitializer`
把它做成了必做步骤并纳入 `VERIFY_OK`。

`test-fixtures/` **不在上面的循环里**：`95/96/97` 只建独立的 `platform_test_*` 库，
由真实库用例自己执行（`JdbcZoneDirectorySourceTest` / `JdbcConfigRowSourceTest` / `ZoneConfigRowTest`），
与 `resource` 无关 —— 不要把它们当成资源库的结构镜像，也不要放进建库脚本。 **已验证（2026-11-03，改名后重跑；当时 `schema/`
还只有 `00-` / `10-` / `90-` 三个文件）**：三个文件在本机 MySQL 5.7.44 上依次执行，退出码均为 0，
建出 9 个库 / 22 张表（`user` 6 / `account` 6 / `channel` 2 / `zone` 2 / `config` 2 / `warzone` 1 /
`userlog` 1 / `zonelog` 1 / `platform_warzone` 1）；`userdata` 的
`IdCard` / `LatestDeviceInfo` / `SdkUserId` / `PackageId(varchar 50)` 齐全。
日志：`platform-results/2026-11-03_DB-schema/02-renamed-and-verified.log`。

> 执行时发现一处**原迁移脚本建不出来**：`business_open_record` 把可空列放进主键
> （MySQL `ERROR 1171`）。`90-` 里已补成 `NOT NULL` 并注明差异，见 `docs/reference/database-schema.md` §6。
