# 数据库结构与初始化（入口 + 索引）

> **定位（2026-12-29 重组，LLM 先读）**：本文件是数据库文档的**入口**：库组/连接、初始化与校验、改表流程，以及表清单索引。建表 SQL 唯一出处 `db/schema/`。
> 表清单正文已按库拆到 `docs/reference/database/`（每份对应一个 DDL 文件，正文原样迁移、小节号沿用）；按表名或库名进对应文件，不必通读本文件。
> - 现行边界 §1–§3、§6；表清单索引 §4；初始化 §5（§5.5 默认真库 + 写入隔离）；改表流程 §8。
> - 运营参数表：旧 `config_param` / `config_override` 已定退出（§4.6e，见 `platform-config.md`），现行通用配置见 §4.6j `app_config`；分层边界见 `docs/reference/config-strategy/editing.md` §9.3。
> - 历史迁移链与 2026-11～12 测试环境实测记录见 `archive/module-docs/reference/database-schema-history-2026-12-29.md`。

> **表结构不写在这份文件里**：建表 SQL 全部在 `game-platform/db/schema/`（`00-` 建库 → `10-` game-platform 自己的表 → `90-` 外部工程的本地镜像）。这份文件负责回答**为什么**、**怎么初始化**、**怎么校验**、**去哪找表**。规则见 `docs/rules.md`。

## 1. 先看清一件事：`game-platform` 目前**不拥有**任何正在使用的数据库

| 模块                                                                     | 与数据库的关系                                                                                                                                                                                                                                             |
|--------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `base-util` / `protobuf-support` / `actor-*` / `engine*` / `windowbench` | **零**（不连库，也不声明驱动）                                                                                                                                                                                                                             |
| `misc`                                                                   | **读 `platform_config`**（`gameplayconfig.JdbcGameplayConfigStore`，只读接口）与**写同一个库**（`JdbcGameplayConfigPublisher`，受控发布角色用）；连接由组合根注入，**本模块不建池、不声明驱动**（2026-12-28 起 MariaDB Connector/J 默认进入测试作用域；默认 `mvn test` 直接连本机真库） |
| `rpc-core`                                                               | **零**（只传数据，不碰库）                                                                                                                                                                                                                                 |
| `server-rpc`                                                             | **读写 `platform_warzone`**（`store.JdbcWarZoneStore` / `store.JdbcWarZoneRuleSource`），**只读**资源库的 `ZoneConfig` / `ZoneUnit`（`store.JdbcZoneDirectorySource`）；默认随包 MariaDB Connector/J（LGPL-2.1）；MySQL Connector/J 不进 pom                                                     |
| `mainserver`                                                             | **通过自有的 `db` 包读写外部库**（原外部 `dbconnector` 已于 2026-11-19 完全退出，含 test 作用域；库组见 §3）；本工程没有自己的建库脚本                                                                                                                     |

所以本文件覆盖两类库表：

1. **外部工程的库**（我们不拥有，但 `mainserver` 必须读写）：结构在
   `game-platform/db/schema/90-external/<库名>.schema.sql`（一个库一个文件，本地开发用），
   权威来源是 `server/db/**` 的迁移链；
2. **`game-platform` 自己的表**：`game-platform/db/schema/10-platform_warzone.schema.sql`（战区发布记录 + 每期规则，
   **已接线**，`server-rpc` 的 `store` 包，真实库 23 条用例）与
   `game-platform/db/schema/11-platform_config.schema.sql`（玩法配置的版本与内容，2026-11-20 加，见 §4.6b / §7.1）。

**本地开发的资源库完全在本机**（2026-11-17 起；2026-12-02 起**不再依赖外部迁移链**）：
`resource` 库由 `game-platform/db/schema/05-resource.schema.sql` 建结构、`06-resource.schema.sql` 补运行期租约（
`game_unit_lease`）、
`07-resource.schema.sql` 补注册人数上限计数/预留表（§4.6k）、`92-resource.local-overlay.sql`
灌本地取值。一条命令的做法见 §5.0；实测见 `platform-results/2026-11-17_local-resource-db/`
（那份记录的是迁移链时期的做法，结论仍然有效：共享库上「改一行配置」不是本地动作）。

## 2. 本机实例（不写口令）

| 项     | 值                                                                                                                                                                                                                                                                                                                                                                               |
|--------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 实例   | 本机已装 MySQL **5.7.44**，`G:\mysql-5.7.44-winx64`，Windows 服务名 `MySQL`，端口 `3306`                                                                                                                                                                                                                                                                                         |
| 客户端 | `G:\mysql-5.7.44-winx64\bin\mysql.exe`、`mysqldump.exe`                                                                                                                                                                                                                                                                                                                          |
| 口令   | **建库脚本**用 `--defaults-extra-file` 指向仓库之外的文件（§5）。**运行期本机开发默认值**在 `mainserver/src/main/resources/mainserver-config/msWorkspaceConfig.xml`（`127.0.0.1:3306`，`root` / `Zyd123456`，用户已授权写进仓库，仅限本机开发）；GM 的审计库默认值在 `gm/src/main/resources/application.yml`（`platform_gm`）。外部部署不要用这些默认值，用环境变量/外部配置覆盖 |
| 驱动   | **默认打包 MariaDB Connector/J（LGPL-2.1）**；不打包 MySQL Connector/J（GPL-2.0），见 `THIRD-PARTY-LICENSES.md`                                                                                                                                                                                                                                                                              |

> **本机实例现在就是完整的开发库**（2026-11-17 起）：资源库与业务库都在本机，
> 由 `db/schema/` 下的脚本建出来（§5.0；目标库由文件名决定，脚本里没有 `USE`）。
> 此前它还只是「验证建表脚本」用的空壳（只有 `db_cggame` / `library`），
> 那种状态下**不要**拿它当「线上库的副本」做结构比对；现在本地就是唯一开发环境，不需要再连任何外部实例。

## 3. 库组（`com.zyd.game.gameserver.db.DbNames`）

`mainserver` 用**库组名**取连接，不写死库名：

| 库组常量         | 本工程用途                                           | 谁在用                                                                                     |
|------------------|------------------------------------------------------|--------------------------------------------------------------------------------------------|
| `RESOURCE`       | 资源/配置（只读）                                    | `ResourceRoot` → `ResourceDbConfigLoader`                                                  |
| `CONFIG`         | 通用计数器、对象存储                                 | `CounterProvider`（`C_Counter`）、`objectstorage`                                          |
| `USER`           | 用户数据、在线/登录记录、用户计数                    | `UserDAO`、`UserOnlineRecordDAO`、`UserLoginRecordDAO`、`MyRequestExecutor`、`UserService` |
| `USER_LOG`       | 用户行为日志（按天分表）                             | `UserLogWriter`                                                                            |
| `ACCOUNT`        | 账号、账号↔区服、实名、账号在线记录                  | `AccountDAO`、`AccountOnlineRecordDAO`                                                     |
| `CHANNEL`        | 渠道账号映射（按渠道分表）                           | `ChannelDAO`                                                                               |
| `ZONE`           | 区服级计数                                           | `CounterProvider`（`C_ZoneCounter`）                                                       |
| `ZONE_LOG`       | 区服在线日志（按天分表）                             | `ZonePlatformOnlineLogWriter`                                                              |
| `WARZONE`        | 战区级计数（**与本工程 `misc.warzone` 不是一回事**） | `CounterProvider`（`C_WarZoneCounter`）                                                    |
| `MEMORY` / `SDK` | 本工程未使用                                         | —                                                                                          |

**库组 → 物理库（host/port/账号/口令）的映射不在本仓库**：由部署方**资源库**里的 `resourceconf` /
`LogicDbSource` / `PhysicalDbSource` 三张表提供（自有 `ResourceDbConfigLoader` 读出来装配成配置树，
`ResourceRoot` 只提供资源库连接本身）。所以「这个库组连到哪台机器」
必须在部署环境里查，不能从 pom/源码推断。

### 3.1 命名约定（2026-11-03 用户定）

| 对象                     | 命名                                                                                                | 说明                                                                                                                                                                                   |
|--------------------------|-----------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 物理库                   | `user` / `account` / `channel` / `zone` / `config` / `warzone` / `userlog` / `zonelog` / `resource` | **不带 `pjc5` 前缀**（那是外部工程的产品名），也不加别的项目前缀 —— 直接按库组语义命名                                                                                                 |
| `game-platform` 自己的库 | `platform_warzone` / `platform_config` / `platform_gm`                                              | 与外部同名库区分（如 `warzone`）：同名会让人以为它是外部工程的；每个库一套生命周期，见 §4.6 起。**玩家资产（物品 / 邮箱）不在这里建库**：它们落每个 `user_z<originZoneId>`（§4.6h）    |
| 分片库                   | `user_z<originZoneId>` / `zone_u<unitId>`                                                           | 玩家分片（物品 + 邮箱）与单元分片（区服级共享资产）。玩家分片**结构完全相同**，靠 `20-user_z.schema.sql` 逐库下发；单元分片当前**只建库、无表**（`zone_u18` 是本地预留实例，见 §4.6h） |
| 表名                     | 沿用外部工程原名（`userdata` / `account` / `c_counter` …）                                          | 表名本来就没有 `pjc5`，且**被 SQL 字符串写死**，不改                                                                                                                                   |
| 迁移链文件名             | 仍是 `pjc5_<family>.sql`                                                                            | 那是外部工程仓库里的真名，改它等于改别人的仓库；它只用于「哪个文件对应哪个库」                                                                                                         |

库组常量（`DbNames.USER` 等）不变：代码按库组取连接，物理库名由部署方映射 —— 所以改库名**不需要改代码**，
只需要在部署方的 `db` 定义里把物理库名对上。

### 3.2 连接池：懒建 + 云 RDS 推荐参数（2026-12-02）

`DbManager`（`gameserver/db/runtime/DbManager`）**只在首次访问某个逻辑库时才建池**，启动期只登记元数据。
理由：云 MySQL 的 `max_connections` 是硬配额，一个只承载部分合服单元的进程不应把配置里所有库的池都拉起来。

| 事实                                                                                        | 含义 / 判据                                                                        |
|---------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------|
| 池按 `ConnPoolSpec`（url + 账号 + 口令 + 属性）去重                                         | 同一台物理实例上的多个逻辑库**共用 1 个池**；分散到不同实例则各自建池，无需改代码  |
| `getRegisteredDbCount()` / `getActiveDbCount()` / `getPoolCount()` / `getPoolCreateCount()` | 四个诊断数字：登记数、已访问数、已建池数、历史建池次数。后两者在正确实现里应当相等 |
| `closeUnusedPools(activeDbNames)`                                                           | 热迁移把单元迁走后释放云实例连接配额；**只传本进程仍承载的库别名**                 |

**云 RDS 推荐池属性**（写在部署方资源库的 `connPool` 作用域里，键即 Hikari setter 名）：

| 键              | 建议值                       | 为什么                                                                                                          |
|-----------------|------------------------------|-----------------------------------------------------------------------------------------------------------------|
| `maxLifetime`   | `1200000`（20 分钟）         | 必须**低于**云实例的 `wait_timeout`，否则池里会留着服务端已掐断的连接，表现是偶发 `Communications link failure` |
| `keepaliveTime` | `300000`（5 分钟）           | 主动探活，避免闲置连接被中间网络设备静默丢弃                                                                    |
| `minimumIdle`   | 按实例配额压到最小（如 2~5） | 云实例 `max_connections` 是硬上限；懒建池已减少池数量，单池下限也要收着                                         |

**JVM 参数**：`-Dsun.net.inetaddr.ttl=30` —— 云 HA 故障切换会把域名指向新 IP，
默认 DNS 缓存可能长达 30 分钟，期间所有新连接都打到已下线的地址。

**`setCatalog` 与云代理**：库名默认按每次借连接下发（`setCatalog`），但
① 若连接当前库名已是目标库则跳过（省一次代理往返）；
② 若 `ConnPoolSpec.url` 本身已带同一个库名（如 `jdbc:mysql://proxy:3306/user_z7`），则一次都不下发。
遇到禁止跨库切 catalog 的代理时，运维给该库写带库名的独立 URL 即可绕过，**不需要改代码**。

## 4. 表清单（索引）

DDL 全部在 `game-platform/db/schema/` 下；本小节只做索引。每张表的「用途、谁在用、出自哪个迁移版本、边界」见「文档」列指向的库文档（保留原 §4.x 小节号）。

| 库 / DDL 文件 | 文档 | 覆盖小节 |
|---|---|---|
| 外部业务库（`USER` / `ACCOUNT` / `CHANNEL` / `ZONE` / `CONFIG` / `WARZONE`；本地镜像 `db/schema/90-external/`） | `docs/reference/database/external-tables.md` | §4.1 `user`、§4.2 `account`、§4.3 `channel`、§4.4 `zone`/`config`/`warzone`、§4.5 `resource` 只读概览 |
| `platform_warzone`（`db/schema/10-platform_warzone.schema.sql`） | `docs/reference/database/platform-warzone.md` | §4.6 基础表、§4.6c 承载分片表、§7 发布记录与写约束 |
| `platform_config`（`db/schema/11-platform_config.schema.sql`） | `docs/reference/database/platform-config.md` | §4.6b `platform_config`、§4.6e 运营参数三张表、§4.6f 内容表快照、§4.6j 通用配置三张表、§7.1 `gameplay_config`、§7.2 旧表 |
| `platform_gm`（`db/schema/13-platform_gm.schema.sql`） | `docs/reference/database/platform-gm.md` | §4.6d；§4.6m 审批与风控表（2026-12-29 补） |
| `platform_pay`（`db/schema/14-platform_pay.schema.sql`） | `docs/reference/database/platform-pay.md` | §4.6p 支付订单账本 + 回调审计（2026-12-29 补） |
| 玩家分片库 `user_z<N>`（`db/schema/20-user_z.schema.sql`） | `docs/reference/database/user-shard-item.md`、`docs/reference/database/user-shard-mail.md` | §4.6c `user_item` 三表、§4.6h 玩家资产归属、§4.6n `user_settlement`/`risk_signal_log`（补）；§4.6g `user_mail` |
| `resource`（`db/schema/05/06/07-resource.schema.sql` + `db/schema/90-external/`） | `docs/reference/database/resource.md` | §4.6h `zone_user_seq`、§4.6i `game_unit_lease`、§4.6k 注册人数上限、§4.7 只读表、§4.6q 其余资源库表（补） |

**覆盖面**：上表七组文档覆盖 `db/schema/*.sql`（含 `90-external/`）中的全部 `CREATE TABLE`；表名对照见各库文档。

## 5. 初始化步骤

### 5.0 一条命令建好本地库（**含资源库**，2026-12-02 起不再依赖外部迁移链）

资源库（`resource`）此前靠外部工程的迁移链建出来。那条链有三个问题：结构要「初始 CREATE + 一串 ALTER」
合起来才读得懂；增量脚本里带着外部环境的库名与数据；每次改列都要在覆盖层里「先删列再插数据」。
2026-12-02（Stage 5 A5）起，资源库的结构由 `game-platform/db/schema/05-resource.schema.sql` 一份 CREATE 给出：

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
cd game-platform
mvn -B -o -q -pl ops-toolkit dependency:build-classpath -Dmdep.outputFile=target\cp.txt -Dmdep.includeScope=test
$cp = "ops-toolkit\target\classes;$(Get-Content ops-toolkit\target\cp.txt -Raw)"
& "$env:JAVA_HOME\bin\java.exe" '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp $cp `
  com.zyd.game.gameserver.ops.LocalResourceDbInitializer `
  --db-properties=C:\secure\platform-db.properties --platform-db-dir=db
```

> 本工具只建不删，`--recreate` 已移除。要删档重建，改用 `RecreateServerMain`：
> `--scope=zone` 删除平台库并重建，`--scope=player` 只处理玩家分片，`--scope=all` 清空本地全套库；
> 必须先按打印的计划取得并逐字复制 `--confirm` 令牌。日常本地初始化也可直接运行
> `scripts/init-local-db.ps1`（它内部调用 `OpenServerMain`）。

> 固定路径可以写进工作目录的 `ops.properties`（模板 `ops-toolkit/ops.properties.example`），
> 之后 `--db-properties` / `--platform-db-dir` 都可以不写。

`LocalResourceDbInitializer` 依次执行：

| 步骤 | 输入                                                              | 结果                                                                                                                                                                                                        |
|------|-------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 1    | `--db-properties`（仓库外）                                       | 连本机 MySQL，幂等 `CREATE DATABASE IF NOT EXISTS resource`；不删除任何库                                                                                                                                   |
| 2    | `game-platform/db/schema/`（**除 `20-` 外全部**，按相对路径升序） | 目标库取自文件名：`00-` 只建库（不切库）→ `05-` 资源库 16 张表 → `06-` 租约 → `07-` 注册计数/预留 → `10-`/`11-`/`13-` 业务表 → `90-external/` 外部库结构 → `92-` 本地取值                                   |
| 3    | `20-user_z.schema.sql` → `--player-db`（默认 `user_z18`）         | 4 张玩家资产表（`user_item` / `user_item_ledger` / `user_item_command` / `user_mail`）。它是**分片**脚本（文件名 target=`user_z`），不能跟着第 2 步落到 `resource`                                          |
| 4    | 本地专用库                                                        | 8 个外部库（`user`/`account`/`channel`/`zone`/`config`/`warzone`/`userlog`/`zonelog`）+ 5 个空库（`gm`/`gmlog`/`battle`/`stat`/`sdk_0`）+ 预留 `zone_u18`。**它们不是交付物**，所以不写进 `00-`             |
| 5    | `--db-properties` 里的账号                                        | 填 `PhysicalDbSource` 三档账号（**口令不落仓库**）                                                                                                                                                          |
| 6    | 结构校验                                                          | 16 张资源库表 + `zone_register_counter` / `zone_register_reservation` + 4 张玩家表齐全、`zoneconfig.UserDbAlias` / `zoneunit.NodeId` 存在、旧列不存在 → `VERIFY_OK`（`game_unit_lease` 可选，不参与必需项） |

**三个必须知道的细节**：

- **只接受本机地址**。工具会建库并改写 `physicaldbsource` 账号，非 `127.0.0.1` / `localhost` 一律拒绝
  （要远端必须显式 `--allow-remote`）；它不执行任何 DROP / TRUNCATE / DELETE / RENAME，
  混入这类语句的脚本会在建连前被 `OpenServerMain` 的同一道闸门拒绝；
- **目标库来自文件名**（`<NN>-<target>.<kind>.sql`）：工具解析 target 后 `setCatalog(target)`；
  脚本里**不写 `USE`**（写了会被拒绝），所以不会出现「上一个文件把连接切走、下一个文件落到错的库」；
- **语句逐条执行**（不依赖驱动的 `allowMultiQueries`）：本模块不声明 JDBC 驱动，
  部署方提供哪个驱动行为都要一致；`/*! ... */` 可执行注释会被拒绝（当注释丢掉等于静默少执行一条语句）。

判据：`VERIFY_OK`，且各表行数非零（`resourceconf=26` / `logicdbsource=16` / `redissource=6` /
`nodeconfig=1` / `zoneunit=1` / `zoneconfig=1`）。实测（2026-12-02 建资源库 / 2026-12-03 加玩家分片 /
2026-12-04 邮件表改名 `user_mail` + 预留 `zone_u18`，本机 MySQL 5.7.44）：
建出 16 张资源库表 + 4 张玩家表（含 `user_mail`）并 `VERIFY_OK`（`06-resource.schema.sql` 另建可选的 `game_unit_lease`）；
`zone_u18` 只建库、无表。 **再跑一次** 行数不变（幂等）；
`ResourceDbProbe --resources --redis` 能读出 `ZONES count=1` / `RESOURCES ... nodeId=1` / `REDIS nodes=6`。

**生产不要用这个工具建库**：它建的是「本地开发取值」（`92-` 把地址写死成 `127.0.0.1`）。
生产按 5.1 / 5.2 自己准备 `PhysicalDbSource` 与 `LogicDbSource`。

### 5.1 只建业务库：直接执行 `game-platform/db/schema/` 下的 SQL

脚本里没有 `USE`，所以**必须按文件名的目标段选库**：

```powershell
$mysql  = 'G:\mysql-5.7.44-winx64\bin\mysql.exe'
$cnf    = "$env:LOCALAPPDATA\mysql-client.cnf"     # 仓库之外，格式见 5.2
$schema = 'G:\c5001D_JDK21\game-platform\db\schema'
# 00- 只建库：不选库
& cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" < `"$schema\00-server.create-databases.sql`""
# 其余：目标库 = 文件名第 2 段（- 之后、第一个 . 之前）
foreach ($f in @('05-resource.schema.sql','06-resource.schema.sql','07-resource.schema.sql','10-platform_warzone.schema.sql',
                 '11-platform_config.schema.sql','13-platform_gm.schema.sql','14-platform_pay.schema.sql',
                 '92-resource.local-overlay.sql')) {
  $db = ($f -split '-')[1].Split('.')[0]
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" --database=$db < `"$schema\$f`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$f" }
}
foreach ($f in Get-ChildItem "$schema\90-external" -Filter '*.sql' | Sort-Object Name) {
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" --database=$($f.Name.Split('.')[0]) < `"$($f.FullName)`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$($f.Name)" }
}
```

> **`20-user_z.schema.sql` 不在这个循环里**：它是分片脚本（target=`user_z`），目标是每个 `user_z*`。
> 玩家分片请单独执行：`mysql ... --database=user_z18 < 20-user_z.schema.sql`，或直接用
> `LocalResourceDbInitializer`（§5.0，它会把 `20-` 单独应用到 `--player-db`）。
> 生产环境用 `DdlBatchMain --scope=user`（见 `db/README.md`）。

### 5.2 口令：`--defaults-extra-file`（不要写进命令行）

在**仓库之外**建一个文件（例如 `%LOCALAPPDATA%\mysql-client.cnf`），内容：

```ini
[client]
user=<部署方提供的用户>
password=<口令>
host=127.0.0.1
port=3306
default-character-set=utf8mb4
```

> 口令进命令行会留在 PowerShell 历史与进程列表里。仓库里只出现占位符。

### 5.3 历史迁移链（已归档）

> 外部 `server/db/**` 迁移链做法已于 2026-12-02 退役；原记录迁至 `archive/module-docs/reference/database-schema-history-2026-12-29.md`。现行初始化见 §5.0–§5.2。

### 5.4 校验（建完就跑，别只看「没报错」）

> **本节的命令已在本机 MySQL 5.7.44 上实际跑过**（2026-11-03）：`db/schema/*.sql` 三个文件退出码都是 0，
> 建出 9 个库 / 22 张表；`userdata` 的关键列 4 行齐全且 `PackageId` 是 `varchar(50)`。
> 日志：`platform-results/2026-11-03_DB-schema/01-apply-and-verify.log`。

```sql
-- 1) 每个库至少要有这几张表；少了说明某个版本的迁移没应用
SELECT table_schema, COUNT(*) AS tables FROM information_schema.tables
 WHERE table_schema IN ('user','account','channel','zone','config','warzone')
 GROUP BY table_schema;

-- 2) 关键列必须在（漏 ALTER 时这里会少 —— 这正是「镜像文件」最容易过期的点）
SELECT column_name, column_type FROM information_schema.columns
 WHERE table_schema='user' AND table_name='userdata'
   AND column_name IN ('IdCard','LatestDeviceInfo','SdkUserId','PackageId');
-- 期望 4 行；PackageId 的 column_type 必须是 varchar(50)
```

**复核外部库结构文件**（用真实库反查，确认 `90-external/` 没有过期）：

```powershell
& 'G:\mysql-5.7.44-winx64\bin\mysqldump.exe' "--defaults-extra-file=$cnf" `
    --no-data --skip-add-drop-table `
    --databases user account channel zone config warzone
```

### 5.5 测试数据库口径：默认真库 + 写入隔离（2026-12-28 起，用户确认）

> **这是现行测试口径**，覆盖本文中 2026-12-28 之前“缺省跳过 / `-Preal-db-tests` 才启用”的历史记录。

1. **默认真库**：所有 DB 相关测试连接真实 MySQL；根目录 `mvn -B test` 直接连本机真库。
   缺少配置、缺少 JDBC 驱动或连库失败必须让测试**直接失败**，不再用 `Assume` 静默跳过。
   仅 `GoldenRegenerator` 保留 `-Dgolden.regenerate=true` 的显式运行开关；Redis 压测 / 混沌 /
   登录 E2E 的 `test.redis.host/port`、`platform.redis.endpoint` 仍为可选显式入口。
2. **默认配置注入**：根 POM 及 Boot 模块（`gm` / `paymentserver` / `loginserver`）的 Surefire
   默认注入 `platform.db.properties` / `gm.db.properties`，指向仓库内本机开发配置
   `gm/gm-db.properties`。显式 `-D`（如 `-Dplatform.db.properties=<properties>`、
   `-Dwarzone.db.properties=<properties>`、`-Dgm.db.properties=<properties>`）仍可覆盖；
   `-Preal-db-tests` 仅保留为兼容开关，不再是启用真库测试的前置条件。
3. **驱动**：默认随包 MariaDB Connector/J（LGPL-2.1，`org.mariadb.jdbc.Driver`）；
   `misc` 测试作用域默认带该驱动；不打包 MySQL Connector/J（GPL-2.0）。
4. **写入隔离**：写入型用例只能写独立 `platform_test_*` 库（由夹具自动建库 / 建表）；不得写
   `platform_gm` / `platform_warzone` / `resource` / `user_z*` 等业务库。清理失败必须让测试失败。
   - `gm`：`platform_test_gm_*`（审计 / 风控 / 命令 / 审批 / 参数发布 / 配置快照 / 表重载）
   - `paymentserver`：`platform_test_pay`
   - `misc`：`platform_test_permit`、`platform_test_mail*`、`platform_test_config*` 等
   - `mainserver`：`platform_test_counter` / `platform_test_jdbc_db` /
     `platform_test_object_storage` / `platform_test_item*` / `platform_test_mail*` /
     `platform_test_bargain` / `platform_test_register` / `platform_test_zone_runtime` /
     `platform_test_configsnapshot_e2e` / `platform_test_resource` /
     `platform_test_resource_routing` 等
   - `server-rpc` / `crossserver`：`platform_test_warzone`（自动补 `10-platform_warzone.schema.sql`）、
     `platform_test_zone`
   - `loginserver`：`platform_test_login`；`ResourceZoneLoaderRealDbTest` 对 `resource` 只读
5. **资源库 golden**：主服资源库基线变化（如新增 `zoneunit` 组、userlog 参数调整）时需按
   `GoldenRegenerator` 重新生成 `mainserver/src/test/resources/golden/{resource-db,db-selector}.tsv`。
6. **验证记录（2026-12-28）**：全量 `mvn -B -DskipTests test-compile` 通过；默认真库分模块验证：
   `gm` 42、`paymentserver` 6、`misc` 546、`server-rpc` 120、`crossserver` 12、
   `loginserver` 真库 / 真 Redis E2E（3 + 2，1 条可选断言跳过）、`mainserver` DB 夹具相关
   157 + 19 条通过。根目录全量 `mvn test` 尚未复跑。

## 6. 已知边界（读这份文件前必须知道）

- **`business_open_record` 的原迁移脚本建不出来**（2026-11-03 实测）：
  `server/db/20211207_154800/pjc5_user.sql` 写的是可空列 + `PRIMARY KEY (UserId, BusinessId)`，
  MySQL 直接拒绝 `ERROR 1171 (42000): All parts of a PRIMARY KEY must be NOT NULL`。
  也就是说**按迁移链重建会在这里中断**（线上那张表要么是手工建的、要么从未建过）。 **本地结构已不再包含这张表**
  （2026-12-04：唯一引用它的查询零调用方）；生产重建线上库前请先与真实库对一次。
- **库组 → 物理库的映射不在仓库里**（§3），「本工程连的是哪台机器」只能问部署环境。
- **字符集不统一**：绝大多数表是 `utf8mb4`，`c_warzonecounter` / `os_warzoneobjectstorage` 是 `utf8`，
  `ZonePlatformOnlineLog*` 也是 `utf8`。不要假设统一。
- **大小写**：**表名一律小写**（`userdata` / `account` / `zoneunit`），**列名保持驼峰**（`ZoneUnitId`）。
  2026-12-10 之前代码里写过 `UserData` / `ZoneUnit` 这类驼峰表名，靠 Windows 的
  `lower_case_table_names=1`（把建表名折叠成小写）才对上；那次已全部改成小写。 **不需要也不要依赖 `lower_case_table_names`**
  ：它在 Linux 默认 `0`（大小写敏感），
  且 MySQL 8.0 初始化后不允许再改。理由、`lctn` 三种取值的对照与判据见 `game-platform/db/README.md`
  的「大小写」一节；守卫用例是 `mainserver` 的 `SqlTableNameCaseTest`。 **列名不用改**：MySQL 的列名永远大小写不敏感，驼峰列没有任何跨平台风险。
- **迁移链最晚到 `20260911_154500`**（883 个版本目录）。本文件与 `90-` 镜像只覆盖 `game-platform` 代码
  实际读写的表；要全库结构就按 §5.3 应用整条链再 `mysqldump`。
- **外部工程的库不属于本工程许可范围**：`90-` 是本地联调镜像，**不要当交付物分发**。

## 7. `game-platform` 自己的表（设计约束，已随库文档迁出）

> 原 §7、§7.1、§7.2 已按库迁入对应文档（保留原小节号）：
> - `platform_warzone` 发布记录与写约束 → `docs/reference/database/platform-warzone.md` §7
> - `platform_config` 的 `gameplay_config` 版本登记 → `docs/reference/database/platform-config.md` §7.1
> - 旧运营参数两张表（已退出，历史）→ `docs/reference/database/platform-config.md` §7.2

## 8. 改表流程

1. **建表 SQL**：改 `game-platform/db/schema/` 下对应文件（幂等 DDL）；退役脚本移到 `game-platform/db/history/<日期>/`；
2. **表清单**：同步 `docs/reference/database/` 对应库文档（表、用途、谁在用、出处）、本文件 §4 的索引与 §6 的边界；
3. 若涉及 `game-platform` 自己的表：同时给 `WarZoneRepository` 实现与用例；
4. 校验：§5.4 的两条 SQL 必须给出预期行数。
