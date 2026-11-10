# 数据库结构与初始化（**索引与流程**）

> **表结构不写在这份文件里**：建表 SQL 全部在 `platform/db/`（`00-` 建库 → `10-` platform 自己的表 →
> `90-` 借来工程的本地镜像）。这份文件负责回答**为什么**、**谁在用**、**怎么初始化**、**怎么校验**。
> 规则见 `.github/copilot-instructions.md` §八。

## 1. 先看清一件事：`platform` 目前**不拥有**任何正在使用的数据库

| 模块 | 与数据库的关系 |
|---|---|
| `base-util` / `protobuf-support` / `actor-*` / `engine*` / `windowbench` | **零**（不连库，也不声明驱动） |
| `misc` | **零**（设计约束：只用 `java.base`；`MiscClasspathIsolationTest` 断言 classpath 上没有 mysql 驱动） |
| `rpc-core` | **零**（只传数据，不碰库） |
| `server-rpc` | **读写 `platform_warzone`**（`store.JdbcWarZoneStore` / `store.JdbcWarZoneRuleSource`），**只读**资源库的 `ZoneConfig` / `ZoneResource`（`store.JdbcZoneDirectorySource`）；驱动由部署方提供，**不进 pom** |
| `mainserver` | **通过借来的 `dbconnector` 读写外部库**（库组见 §3）；本工程没有自己的建库脚本 |

所以本文件覆盖两类库表：

1. **借来工程的库**（我们不拥有，但 `mainserver` 必须读写）：结构镜像在
   `platform/db/90-borrowed-schema-mirror.sql`，权威来源是 `server/db/**` 的迁移链；
2. **`platform` 自己的表**（战区发布记录 + 每期规则）：`platform/db/10-platform-warzone.sql`，
   **已接线**（`server-rpc` 的 `store` 包，真实库 23 条用例）。

## 2. 本机实例（不写口令）

| 项 | 值 |
|---|---|
| 实例 | 本机已装 MySQL **5.7.44**，`G:\mysql-5.7.44-winx64`，Windows 服务名 `MySQL`，端口 `3306` |
| 客户端 | `G:\mysql-5.7.44-winx64\bin\mysql.exe`、`mysqldump.exe` |
| 口令 | **不在仓库里**。用 `--defaults-extra-file` 指向仓库之外的文件（§5）。`msWorkspaceConfig.xml` 里的 `Resource_Password` 是借来工程的密文，由 `dbconnector` 按自己的规则解密，**不要抄进新代码** |
| 驱动 | `com.mysql.cj.jdbc.Driver`（部署方提供；**GPL-2.0，不进本工程依赖**，见 `THIRD-PARTY-LICENSES.md`） |

> **本机实例不是迁移前的真实库**（2026-11-03 实测）：它里面只有 `db_cggame` / `library` 两个业务库，
> **没有**这些业务库（`user` / `account` / …）。探针用的真实库在部署环境里（`msWorkspaceConfig.xml` 的 `RESOURCE` 组指向
> `10.10.11.231`，其余库组的映射由部署方 resource 根目录提供）。
> 所以本机实例的用途是**验证建表脚本**（`db/*.sql`），不要拿它当「线上库的副本」做结构比对 ——
> 要比对得连部署环境那台。

## 3. 库组（`com.cokutau.common.dbconnector.DbNames`）

`mainserver` 用**库组名**取连接，不写死库名：

| 库组常量 | 本工程用途 | 谁在用 |
|---|---|---|
| `RESOURCE` | 资源/配置（只读） | `MyResourceRoot` → `ResourceRoot` |
| `CONFIG` | 通用计数器、对象存储 | `CounterProvider`（`C_Counter`）、`objectstorage` |
| `USER` | 用户数据、在线/登录记录、用户计数 | `UserDAO`、`UserOnlineRecordDAO`、`UserLoginRecordDAO`、`MyRequestExecutor`、`UserService` |
| `USER_LOG` | 用户行为日志（按天分表） | `UserLogWriter` |
| `ACCOUNT` | 账号、账号↔区服、实名、账号在线记录 | `AccountDAO`、`AccountOnlineRecordDAO` |
| `CHANNEL` | 渠道账号映射（按渠道分表） | `ChannelDAO` |
| `ZONE` | 区服级计数 | `CounterProvider`（`C_ZoneCounter`） |
| `ZONE_LOG` | 区服在线日志（按天分表） | `ZonePlatformOnlineLogWriter` |
| `WARZONE` | 战区级计数（**与本工程 `misc.warzone` 不是一回事**） | `CounterProvider`（`C_WarZoneCounter`） |
| `MEMORY` / `SDK` | 本工程未使用 | — |

**库组 → 物理库（host/port/账号/口令）的映射不在本仓库**：由部署方的 resource 根目录里的 `db` 定义提供
（`DbResource` 读 `root.db`，`MyResourceRoot` 只提供 `RESOURCE` 组本身）。所以「这个库组连到哪台机器」
必须在部署环境里查，不能从 pom/源码推断。

### 3.1 命名约定（2026-11-03 用户定）

| 对象 | 命名 | 说明 |
|---|---|---|
| 物理库 | `user` / `account` / `channel` / `zone` / `config` / `warzone` / `userlog` / `zonelog` / `resource` | **不带 `pjc5` 前缀**（那是借来工程的产品名），也不加别的项目前缀 —— 直接按库组语义命名 |
| `platform` 自己的库 | `platform_warzone` | 与借来的 `warzone` 库区分：同名会让人以为它是借来工程的 |
| 表名 | 沿用借来工程原名（`userdata` / `account` / `c_counter` …） | 表名本来就没有 `pjc5`，且**被 SQL 字符串写死**，不改 |
| 迁移链文件名 | 仍是 `pjc5_<family>.sql` | 那是借来工程仓库里的真名，改它等于改别人的仓库；它只用于「哪个文件对应哪个库」 |

库组常量（`DbNames.USER` 等）不变：代码按库组取连接，物理库名由部署方映射 —— 所以改库名**不需要改代码**，
只需要在部署方的 `db` 定义里把物理库名对上。

## 4. 表清单（`platform` 代码实际读写的）

DDL 全部在 `platform/db/` 下；这里只记「哪张表、干什么、谁在用、出自哪个迁移版本」。

### 4.1 `user`（库组 `USER` / `USER_LOG`）

| 表 | 用途 | 谁在用 | DDL 出处 |
|---|---|---|---|
| `userdata` | 用户主表（`LatestLoginTime`/`LatestLogoutTime`/`LatestDeviceInfo`/`AddictionSeconds`/`IsAssistAccount`/`IdCard`/`SdkUserId`） | `UserDAO` | `20200220_184517` + `20201029_143500` + `20210424_195322` + `20211019_150724` + `20260511_183107` |
| `useronlinerecord` | 每天每用户在线秒数（注销时累加） | `UserOnlineRecordDAO` | `20200220_184517` + `20220424_175901`（`armyId`） |
| `userloginrecord` | 登录记录位图（按 `LoginIndex` 分片，位或累加） | `UserLoginRecordDAO` | `20200220_184517` |
| `business_open_record` | 玩法开服记录（**只读**，按 `LatestLoginTime>=?` 筛） | `UserDAO` | `20211207_154800`（**原脚本不可执行**，见 §6） |
| `c_usercounter` | 用户级计数器（主键列 `UserId`） | `CounterProvider` | `20200219_184053` |
| `os_userobjectstorage` | 用户级对象存储 | `objectstorage` | `20200219_184053` |
| `UserMonitorLogs<日期>` | 用户行为日志，**运行期自动建表** | `UserLogWriter`（`USER_LOG` 组） | 代码内 `CREATE TABLE IF NOT EXISTS` |

### 4.2 `account`（库组 `ACCOUNT`）

| 表 | 用途 | 谁在用 | DDL 出处 |
|---|---|---|---|
| `account` | 账号主表（`FacilityId` 用于设备绑定；含 `Wechat*` 四列） | `AccountDAO` | `20200218_183816` + `20201201_212244` + `20250527_173212` |
| `accountdata` | 注册/最近登录登出时间 | `AccountDAO` | `20200218_183816` |
| `account2zone` | 账号在哪些区服有哪些 `UserId` | `AccountDAO` | `20200218_183816` |
| `accountidcard` | 实名信息（写入 `AES_ENCRYPT`，读回是密文） | `AccountDAO` | `20201029_152800` |
| `accountonlinerecord` | 账号级每日在线秒数/登录次数 | `AccountOnlineRecordDAO` | `20200218_183816` |
| `c_accountcounter` | 账号级计数器 | `CounterProvider` | `20200219_184053` |

### 4.3 `channel`（库组 `CHANNEL`）

| 表 | 用途 | 谁在用 | DDL 出处 |
|---|---|---|---|
| `channel2account0` / `channel2account1` | 渠道账号 → `AccountId`（`ChannelDAO` 的 SQL 是 `Channel2Account%s`，**按渠道分表**） | `ChannelDAO` | `20201028_201534` / `20201201_212244` |

> **新增渠道要同时建表**：`Channel2Account<channelId>`。漏建的症状是登录报「表不存在」，
> 而错误信息只带表名，不带「你少建了一张分表」。

### 4.4 `zone` / `config` / `warzone`

| 表 | 用途 | 谁在用 | DDL 出处 |
|---|---|---|---|
| `c_zonecounter` / `os_zoneobjectstorage` | 区服级计数 / 对象存储 | `CounterProvider`、`objectstorage` | `20200219_184053` |
| `ZonePlatformOnlineLog<日期>` | 区服在线日志，**运行期自动建表**（`utf8`，不是 `utf8mb4`） | `ZonePlatformOnlineLogWriter`（`ZONE_LOG` 组） | 代码内 `CREATE TABLE IF NOT EXISTS` |
| `c_counter` / `os_objectstorage` | 通用计数 / 对象存储 | `CounterProvider`、`objectstorage` | `20200219_184053` |
| `c_warzonecounter` | 战区级计数（借来工程的战区玩法，与 `misc.warzone` 无关） | `CounterProvider` | `20201218_135500` |

### 4.5 `resource`（库组 `RESOURCE`，只读）

由 `server/db/20200217_182115/resource_struct.sql`（结构）+ `resource_data.sql`（数据）+ 后续版本维护。
`mainserver` 只通过 `ResourceRoot` 读配置，**不建表、不写**。要重建就按 §5 应用整条迁移链。

### 4.6 `platform_warzone`（**`platform` 自己的库**，2026-11-04 起已接线）

| 表 | 用途 | 谁在用 |
|---|---|---|
| `warzone_revision` | 每个用途一行的版本分配 + 并发串行化定位行 | `JdbcWarZoneStore` |
| `warzone_publication` | 每次成功发布一行（不可变：操作来源 / 差异 / 生效区间 / 是否强改） | `JdbcWarZoneStore` |
| `warzone_publication_zone` | 版本内的服归属（按 `zoneId` 反查走索引） | `JdbcWarZoneStore` |
| `warzone_publication_resource` | 版本内每个战区涉及的合服单元 | `JdbcWarZoneStore` |
| `warzone_rule` | 每期一行：`EXPLICIT` / `OPEN_TIME_GROUPED` / `NOT_SCHEDULED`（三态） | `JdbcWarZoneRuleSource` |
| `warzone_rule_group` | `EXPLICIT` 的手排分组（含组内 `Position`） | `JdbcWarZoneRuleSource` |

DDL 出处：`platform/db/10-platform-warzone.sql`。设计理由（为什么「不开」要写成一行、
为什么成员不塞 JSON 列、为什么版本号由存储分配）写在该文件的注释里。

### 4.7 资源库里 `platform` **只读**的两张表（借来的结构）

| 表 | 用途 | 谁在用 |
|---|---|---|
| `ZoneConfig` | 区服定义（`ZoneId` / `Name` / `ZoneResourceId` / `OpenDateTime` / `IsUsing` / 运行起止） | `JdbcZoneDirectorySource` |
| `ZoneResource` | 合服单元（`ZoneResourceId` / `ZoneDbName` …） | `JdbcZoneDirectorySource` |

权威结构在 `server/db/20200217_182115/resource_struct.sql`（+ 后续 ALTER）。
**这两张表没有镜像到 `platform/db/90-`**，原因是 `ZoneConfig` 有**动态列** `HostPort4<用途>`
（按用途一列、列名不固定），任何镜像都不忠实 —— 与其给一份「看起来像真的」结构，
不如只写清「我们读了哪几列」。真实库用例用独立夹具库 `platform_test_zone`
（`platform/db/95-test-fixture-zone-directory.sql`，只含被读取的列），**不碰 `resource`**。

`ZoneResource.ZoneDbName` 被当作 `ZoneDefinition.isolationKey`（隔离域）：不同区服库 = 不同隔离域，
`WarZonePartitionCalculator` 用它挡住「一个战区混了两个隔离域」。

## 5. 初始化步骤

### 5.1 本地开发：直接执行 `platform/db/` 下的 SQL

```powershell
$mysql = 'G:\mysql-5.7.44-winx64\bin\mysql.exe'
$cnf   = "$env:LOCALAPPDATA\mysql-client.cnf"     # 仓库之外，格式见 5.2
foreach ($f in Get-ChildItem 'G:\c5001D_JDK21\platform\db' -Filter '*.sql' | Sort-Object Name) {
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" < `"$($f.FullName)`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$($f.Name)" }
}
```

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

### 5.3 生产/联调环境：按迁移链建（`server/db/**`）

镜像文件（`90-`）只是「当前结构」的快照，**生产不要用它**，要按迁移链逐版本应用：

```powershell
$dbRoot = 'G:\c5001D_JDK21\server\db'
# 目录名是 yyyyMMdd_HHmmss，字符串排序即时间顺序；文件名 pjc5_<family>.sql 决定目标库
# （**文件名是借来工程的真名，保留 pjc5**；目标库名已按本项目约定去掉前缀，见 §3.1）
Get-ChildItem $dbRoot -Directory | Sort-Object Name | ForEach-Object {
  Get-ChildItem $_.FullName -Filter '*.sql' | ForEach-Object {
    $db = switch -Regex ($_.Name) {
      'pjc5_user\.sql'     { 'user' }
      'pjc5_account\.sql'  { 'account' }
      'pjc5_channel\.sql'  { 'channel' }
      'pjc5_zone\.sql'     { 'zone' }
      'pjc5_config\.sql'   { 'config' }
      'pjc5_warzone\.sql'  { 'warzone' }
      'pjc5_resource\.sql' { 'resource' }
      default              { $null }
    }
    if ($db) {
      & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" --database=$db < `"$($_.FullName)`""
    }
  }
}
```

### 5.4 校验（建完就跑，别只看「没报错」）

> **本节的命令已在本机 MySQL 5.7.44 上实际跑过**（2026-11-03）：`db/*.sql` 三个文件退出码都是 0，
> 建出 9 个库 / 22 张表；`userdata` 的关键列 4 行齐全且 `PackageId` 是 `varchar(50)`。
> 日志：`results/2026-11-03_DB-schema/01-apply-and-verify.log`。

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

**复核镜像文件**（用真实库反查，确认 `90-` 没有过期）：

```powershell
& 'G:\mysql-5.7.44-winx64\bin\mysqldump.exe' "--defaults-extra-file=$cnf" `
    --no-data --skip-add-drop-table `
    --databases user account channel zone config warzone
```

## 6. 已知边界（读这份文件前必须知道）

- **`business_open_record` 的原迁移脚本建不出来**（2026-11-03 实测）：
  `server/db/20211207_154800/pjc5_user.sql` 写的是可空列 + `PRIMARY KEY (UserId, BusinessId)`，
  MySQL 直接拒绝 `ERROR 1171 (42000): All parts of a PRIMARY KEY must be NOT NULL`。
  也就是说**按迁移链重建会在这里中断**（线上那张表要么是手工建的、要么从未建过）。
  `db/90-` 里把这两列补成 `NOT NULL`（代码只做 `WHERE BusinessId=? AND UserId IN (...)` 的读，
  补 `NOT NULL` 不改变读语义），重建线上库前请先与真实库对一次。
- **库组 → 物理库的映射不在仓库里**（§3），「本工程连的是哪台机器」只能问部署环境。
- **字符集不统一**：绝大多数表是 `utf8mb4`，`c_warzonecounter` / `os_warzoneobjectstorage` 是 `utf8`，
  `ZonePlatformOnlineLog*` 也是 `utf8`。不要假设统一。
- **大小写**：迁移链建的是小写表名（`userdata` / `account`），代码里写的是 `UserData` / `Account`。
  Windows 默认不区分大小写所以能跑；**Linux 部署必须 `lower_case_table_names=1`**，
  否则报「表不存在」，而错误信息只带表名。
- **迁移链最晚到 `20260911_154500`**（883 个版本目录）。本文件与 `90-` 镜像只覆盖 `platform` 代码
  实际读写的表；要全库结构就按 §5.3 应用整条链再 `mysqldump`。
- **借来工程的库不属于本工程许可范围**：`90-` 是本地联调镜像，**不要当交付物分发**。

## 7. `platform` 自己的表

DDL：`platform/db/10-platform-warzone.sql`（**四张表**）。实现：`platform/server-rpc` 的
`com.zyd.game.rpc.warzone.store.JdbcWarZoneStore`（同时实现 `WarZoneRepository` 与 `WarZoneQuery`），
SQL 之上的连接/绑定/映射/事务由 `platform/jdbc-support`（自有薄封装，零第三方依赖）提供。

| 表 | 作用 |
|---|---|
| `warzone_revision` | 每个用途一行的**版本分配 + 并发串行化定位行** |
| `warzone_publication` | 每次成功发布一行（不可变：版本、摘要、生效区间、操作来源、差异、**是否强改**） |
| `warzone_publication_zone` | 版本内每个战区包含哪些服（按 `ZoneId` 反查走索引） |
| `warzone_publication_resource` | 版本内每个战区涉及的合服单元 |

三条实现约束（写错会静默出错，不是风格问题；`JdbcWarZoneStore` 已按这三条实现并有真实库用例）：

1. **版本号在事务内分配**：`SELECT MAX(SnapshotVersion) ... FOR UPDATE`（或独立序列表）。
   JVM 自增重启归零，会让两份不同内容自称同一版本。
2. **先判幂等、再判乐观锁**（`WarZoneRepository#append` 的契约）：当前最新版本的
   `PeriodKey + Digest` 与请求一致 → 直接返回已有版本号，**不写**；否则才比 `Revision`。
   写反了，「响应已提交但响应丢失」的重试会一直冲突。
3. **生效区间衔接只写一处**：用 `misc` 的 `EffectiveWindows`，不要在 SQL 里再算一遍。

**写用事务、读不用**（2026-11-03 用户定，与规则第八节一致）：
`append` 必须在一个事务里（定位行加锁 → 判幂等/修订号 → 写记录与成员 → 关上一版本 → 更新定位行）；
**读一律不开事务** —— 版本写入后不可变，且父行与成员行是同一个事务提交的，
所以父行可见时成员行必然也可见，按 `(Purpose, SnapshotVersion)` 取成员也不会串到别的版本。
多两个往返（BEGIN/COMMIT）换不到任何一致性收益。
**游戏服（`mainserver`）里一条事务都不要开**：那里的原子性用单条 SQL 解决（见规则第八节）。

**发布记录的两个字段怎么填**（2026-11-04）：

- `Operator` 由**调用方**给（契约 `WarZoneRepository#append` / `WarZonePublicationService#publish` 的第 6 个参数）：
  人工发布用真实操作人，自动周期发布用 `PeriodicPublisher.SYSTEM_OPERATOR`（`system:periodic`）。
  空串表示「不知道」，实现**原样存空**，不编造来源。
- `DiffSummary` 由**存储实现**在写入时算（`misc.WarZoneDiff`，它手里有上一版与新版）；
  契约里**不传** —— 两处各算一次必然漂移，而漂移的表现是「GM 页面看到的差异」与「记录里的差异」不一致。
  第一个版本没有上一版，为空。
- `Forced`：`1` = 这次是显式 `FORCE` 的强改（同期重发 / 期内替换）。监控可以直接按这一列捞
  「哪一期被中途换过」。判据见 `PublishMode.replacesPublishedContent`（同 `periodKey`，
  或新起点落在上一版的**显式**区间内；开放终点 `-1` 不算 —— 否则每次正常换期都会被判成强改）。

**「这一期不开」与「该开但缺配置」必须分开**（2026-11-04）：`WarZoneRuleSource` 返回三态
`RuleLookup`（`Found` / `NotScheduled` / `Missing`）。`NotScheduled` 记 `NOT_SCHEDULED`，
**不进** `TickReport.alerts()`；`Missing` 记 `NO_RULE`，过了准备截止才告警。
循环时间类（一个版本跨多期生效）走 `ALREADY_PUBLISHED`，同样不告警。

**实测踩到的一条**（2026-11-03，并发用例必现）：定位行**不能用 `INSERT IGNORE`**。
它先对已存在的行加共享锁（唯一键检查），随后 `SELECT ... FOR UPDATE` 要把同一行升级成排他锁 ——
两个并发发布会互相等对方的共享锁，MySQL 直接报 `ERROR 1213 Deadlock`。
改成「无副作用的 upsert」（`ON DUPLICATE KEY UPDATE UpdatedAtMs = UpdatedAtMs`），
一次就拿到排他锁，后来的事务在第一步排队。证据：`results/2026-11-03_RPC03-store/03-*.log`。

## 8. 改表流程

1. **建表 SQL**：改 `platform/db/` 下对应文件（幂等 DDL）；
2. **本文件**：同步 §4 的清单（表、用途、谁在用、出处）与 §6 的边界；
3. 若涉及 `platform` 自己的表：同时给 `WarZoneRepository` 实现与用例；
4. 校验：§5.4 的两条 SQL 必须给出预期行数。