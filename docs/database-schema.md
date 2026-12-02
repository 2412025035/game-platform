# 数据库结构与初始化（**索引与流程**）

> **表结构不写在这份文件里**：建表 SQL 全部在 `platform/db/schema/`（`00-` 建库 → `10-` platform 自己的表 →
> `90-` 外部工程的本地镜像）。这份文件负责回答**为什么**、**谁在用**、**怎么初始化**、**怎么校验**。
> 规则见 `.github/copilot-instructions.md` §八。

## 1. 先看清一件事：`platform` 目前**不拥有**任何正在使用的数据库

| 模块 | 与数据库的关系 |
|---|---|
| `base-util` / `protobuf-support` / `actor-*` / `engine*` / `windowbench` | **零**（不连库，也不声明驱动） |
| `misc` | **读 `platform_config`**（`gameplayconfig.JdbcGameplayConfigStore`，只读接口）与**写同一个库**（`JdbcGameplayConfigPublisher`，受控发布角色用）；连接由组合根注入，**本模块不建池、不声明驱动**（真实库用例要走 `-Preal-db-tests` 才把驱动放进测试作用域） |
| `rpc-core` | **零**（只传数据，不碰库） |
| `server-rpc` | **读写 `platform_warzone`**（`store.JdbcWarZoneStore` / `store.JdbcWarZoneRuleSource`），**只读**资源库的 `ZoneConfig` / `ZoneResource`（`store.JdbcZoneDirectorySource`）；驱动由部署方提供，**不进 pom** |
| `mainserver` | **通过外部的 `dbconnector` 读写外部库**（库组见 §3）；本工程没有自己的建库脚本 |

所以本文件覆盖两类库表：

1. **外部工程的库**（我们不拥有，但 `mainserver` 必须读写）：结构镜像在
   `platform/db/schema/90-external-schema-mirror.sql`，权威来源是 `server/db/**` 的迁移链；
2. **`platform` 自己的表**：`platform/db/schema/10-platform-warzone.sql`（战区发布记录 + 每期规则，
   **已接线**，`server-rpc` 的 `store` 包，真实库 23 条用例）与
   `platform/db/schema/11-platform-config.sql`（玩法配置的版本与内容，2026-11-20 加，见 §4.6b / §7.1）。

**本地开发的资源库完全在本机**（2026-11-17 起）：`resource` 库由
`server/db/**` 的迁移链在本机建出来，再套一层 `platform/db/schema/92-local-resource-overlay.sql`
指向 `127.0.0.1`。一条命令的做法见 §5.0；实测见 `platform-results/2026-11-17_local-resource-db/`。
使用期留下的教训写在那份 README 里（共享库上「改一行配置」不是本地动作）。

## 2. 本机实例（不写口令）

| 项 | 值 |
|---|---|
| 实例 | 本机已装 MySQL **5.7.44**，`G:\mysql-5.7.44-winx64`，Windows 服务名 `MySQL`，端口 `3306` |
| 客户端 | `G:\mysql-5.7.44-winx64\bin\mysql.exe`、`mysqldump.exe` |
| 口令 | **不在仓库里**。用 `--defaults-extra-file` 指向仓库之外的文件（§5）。`msWorkspaceConfig.xml` 里的 `Resource_Password` 是外部工程的密文，由 `dbconnector` 按自己的规则解密，**不要抄进新代码** |
| 驱动 | `com.mysql.cj.jdbc.Driver`（部署方提供；**GPL-2.0，不进本工程依赖**，见 `THIRD-PARTY-LICENSES.md`） |

> **本机实例现在就是完整的开发库**（2026-11-17 起）：资源库与业务库都在本机，
> 由 `db/schema/*.sql` 与迁移链建出来（§5.0）。此前它还只是「验证建表脚本」用的空壳（只有 `db_cggame` / `library`），
> 那种状态下**不要**拿它当「线上库的副本」做结构比对；现在本地就是唯一开发环境，不需要再连任何外部实例。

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
| 物理库 | `user` / `account` / `channel` / `zone` / `config` / `warzone` / `userlog` / `zonelog` / `resource` | **不带 `pjc5` 前缀**（那是外部工程的产品名），也不加别的项目前缀 —— 直接按库组语义命名 |
| `platform` 自己的库 | `platform_warzone` / `platform_config` / `platform_item` / `platform_gm` / `platform_mail` / `platform_zone` | 与外部同名库区分（如 `warzone`）：同名会让人以为它是外部工程的；每个库一套生命周期，见 §4.6 起 |
| 表名 | 沿用外部工程原名（`userdata` / `account` / `c_counter` …） | 表名本来就没有 `pjc5`，且**被 SQL 字符串写死**，不改 |
| 迁移链文件名 | 仍是 `pjc5_<family>.sql` | 那是外部工程仓库里的真名，改它等于改别人的仓库；它只用于「哪个文件对应哪个库」 |

库组常量（`DbNames.USER` 等）不变：代码按库组取连接，物理库名由部署方映射 —— 所以改库名**不需要改代码**，
只需要在部署方的 `db` 定义里把物理库名对上。

### 3.2 连接池：懒建 + 云 RDS 推荐参数（2026-12-02）

`DbManager`（`gameserver/db/runtime/DbManager`）**只在首次访问某个逻辑库时才建池**，启动期只登记元数据。
理由：云 MySQL 的 `max_connections` 是硬配额，一个只承载部分合服单元的进程不应把配置里所有库的池都拉起来。

| 事实 | 含义 / 判据 |
|---|---|
| 池按 `ConnPoolSpec`（url + 账号 + 口令 + 属性）去重 | 同一台物理实例上的多个逻辑库**共用 1 个池**；分散到不同实例则各自建池，无需改代码 |
| `getRegisteredDbCount()` / `getActiveDbCount()` / `getPoolCount()` / `getPoolCreateCount()` | 四个诊断数字：登记数、已访问数、已建池数、历史建池次数。后两者在正确实现里应当相等 |
| `closeUnusedPools(activeDbNames)` | 热迁移把单元迁走后释放云实例连接配额；**只传本进程仍承载的库别名** |

**云 RDS 推荐池属性**（写在部署方资源库的 `connPool` 作用域里，键即 Hikari setter 名）：

| 键 | 建议值 | 为什么 |
|---|---|---|
| `maxLifetime` | `1200000`（20 分钟） | 必须**低于**云实例的 `wait_timeout`，否则池里会留着服务端已掐断的连接，表现是偶发 `Communications link failure` |
| `keepaliveTime` | `300000`（5 分钟） | 主动探活，避免闲置连接被中间网络设备静默丢弃 |
| `minimumIdle` | 按实例配额压到最小（如 2~5） | 云实例 `max_connections` 是硬上限；懒建池已减少池数量，单池下限也要收着 |

**JVM 参数**：`-Dsun.net.inetaddr.ttl=30` —— 云 HA 故障切换会把域名指向新 IP，
默认 DNS 缓存可能长达 30 分钟，期间所有新连接都打到已下线的地址。

**`setCatalog` 与云代理**：库名默认按每次借连接下发（`setCatalog`），但
① 若连接当前库名已是目标库则跳过（省一次代理往返）；
② 若 `ConnPoolSpec.url` 本身已带同一个库名（如 `jdbc:mysql://proxy:3306/user_z7`），则一次都不下发。
遇到禁止跨库切 catalog 的代理时，运维给该库写带库名的独立 URL 即可绕过，**不需要改代码**。

## 4. 表清单（`platform` 代码实际读写的）

DDL 全部在 `platform/db/schema/` 下；这里只记「哪张表、干什么、谁在用、出自哪个迁移版本」。

### 4.1 `user`（库组 `USER` / `USER_LOG`）

| 表 | 用途 | 谁在用 | DDL 出处 |
|---|---|---|---|
| `userdata` | 用户主表（`LatestLoginTime`/`LatestLogoutTime`/`LatestDeviceInfo`/`AddictionSeconds`/`IsAssistAccount`/`IdCard`/`SdkUserId`） | `UserDAO` | `20200220_184517` + `20201029_143500` + `20210424_195322` + `20211019_150724` + `20260511_183107` |
| `useronlinerecord` | 每天每用户在线秒数（注销时累加） | `UserOnlineRecordDAO` | `20200220_184517` + `20220424_175901`（`armyId`） |
| `userloginrecord` | 登录记录位图（按 `LoginIndex` 分片，位或累加） | `UserLoginRecordDAO` | `20200220_184517` |
| `userplaystate` | 玩家的游玩状态（防沉迷时长 / 限时活动）；登录校验会读 | `OwnerPlayStates` / `UserData` | `20200220_184517` |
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
| `c_warzonecounter` | 战区级计数（外部工程的战区玩法，与 `misc.warzone` 无关） | `CounterProvider` | `20201218_135500` |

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

DDL 出处：`platform/db/schema/10-platform-warzone.sql`。设计理由（为什么「不开」要写成一行、
为什么成员不塞 JSON 列、为什么版本号由存储分配）写在该文件的注释里。

### 4.6b `platform_config`（**`platform` 自己的库**，2026-11-20 加）

玩法配置的「版本登记 + 内容」。目的是让客户端只比版本，不必每次登录都拉全量：
客户端存 `(族, 版本)`，登录时报上来，一致就不下发内容。

| 表 | 用途 | 谁在用 |
|---|---|---|
| `gameplay_config_version` | 每族一行：当前生效版本 + 内容摘要 + 谁改的 + 改了什么 | `JdbcGameplayConfigStore`（读）/ `JdbcGameplayConfigPublisher`（写） |
| `gameplay_config` | 每族每版本一套键值（`Family` / `Version` / `ConfigKey` / `Value`） | 同上 |

DDL 出处：`platform/db/schema/11-platform-config.sql`（**建库语句在 `00-create-databases.sql`**）。
四条设计约束写在该文件的注释里，这里只列判据：
- **版本与内容同库同事务**：分开提交会出现「版本涨了、内容还是旧的」，客户端会认为自己是新的、永远不再拉；
- **版本号由存储分配**（`SELECT ... FOR UPDATE` 后 +1），不靠 JVM 计数器；
- **幂等优先**：内容摘要与当前版本相同就<b>不写库、不涨版本号</b>（顺序写反了，重试会把版本号一路涨上去）；
- **空族一律拒绝**：发布一个空族等于把玩法配置清空，而它的表现是「线上玩法突然什么都不给」。

旧版本的行<b>不删</b>：客户端可能还在用旧版本，回滚也不用重新导入；代价是表随发布次数增长，
清理按 `PublishedAtMs` 归档，属运维动作（不在写入路径上做删除）。

读侧在 `misc` 的 `com.zyd.game.misc.gameplayconfig`（`GameplayConfigStore`，游戏服/GM/跨服/战斗服共用），
写侧是同一个包里的 `GameplayConfigPublisher`（受控发布角色用，**游戏服不要调**）。


### 4.6c `platform_item`（**`platform` 自己的库**，2026-11-24 加；2026-11-26 按用户定案调整）

通用物品原型的表。**余额表是权威，流水表只做审计，命令表做判重**（2026-11-26 用户定案）：
`user_item` 回答「现在有多少」，`user_item_ledger` 回答「这条命令当时改了什么、为什么」，
`user_item_command` 回答「这条命令做过没有、结果是什么」。
**当前有适配器与用例，尚未接入 mainserver 的用户生命周期。**
用户库存的权威写入应归属于游戏服，不因数据在独立库就允许 GM 或跨服直接更新。

| 表 | 用途 | 当前代码与迁移方向 |
|---|---|---|
| `user_item` | **权威余额**：每个用户每个物品一行（数量 + 最后变更时间） | 适配器 `mainserver` 的 `com.zyd.game.gameserver.user.item.JdbcItemStore`（ITEM01 已从 `misc` 迁入）；读路径与上限校验都看它 |
| `user_item_ledger` | **审计流水**：唯一键 `(CommandId, ItemType, DefineId)`，`Delta` 可正可负，带 `PayloadDigest` 与 `Reason` | 适配器同包 `JdbcItemAuditStore`（只 `record` 追加）；**只追加、不汇总、不压缩、不清理**；哪些物品要记由 `ItemDefine.storage = ledger` 声明 |
| `user_item_command` | **命令记录（判重与结果）**：主键 `CommandId`，存请求载荷摘要、结果码、结果详情、发生时间 | 适配器同包 `JdbcItemCommandRecordStore`（`find` 判重 / `record` 追加，只记成功）；**按时间清理**，保留窗口必须覆盖「客户端/上游会重试的那段时间」 |

DDL 出处：`platform\db\schema\12-platform-item.sql`，建库在 `00-create-databases.sql`。
当前结构的能力与边界：

- **可以挂到玩家库组（2026-12-01）**：物品库配置加 `dbGroup=<库组名>` 时，`user_item` 按
  `userId` 落到工作区库组（通常是 `user`，即**玩家自己的库**），表随库走 ——
  **每个玩家库都要建 `user_item`**；`user_item_ledger` / `user_item_command` 按 `CommandId` 查、
  没有分片键，**留在单库**（配置里的 `url`）。部署步骤见
  `mainserver/docs/own-engine-deployment.md` §4.4a；证据 `ItemShardRoutingViaResourceDbTest`；

- **余额单条 SQL 增减**：增加用 `INSERT ... ON DUPLICATE KEY UPDATE Amount = Amount + VALUES(Amount)`，
  扣减用 `UPDATE ... WHERE Amount >= ?`（`affectedRows=0` = 不足）。**不要**写成「先查再 set」——
  并发下会互相覆盖，表现是「发的东西少了」而没有任何报错；
- **流水与余额是两条语句，没有事务**（游戏服约定）：顺序是「判重」→ 写余额 →
  追加流水 → 记命令记录。失败窗口是「余额已改、记录缺失」（账少一条，钱没少）；
  反过来先记账再写余额会留下「账有、钱没到」而重试被挡住 → **漏发**。
  **三者不一致时不自动裁决**：以谁为准由写这段代码的人按业务判断；
- **流水不是余额**：读路径只读 `user_item`。不要用流水算余额，也不要「压缩」流水；
- **判重看命令表，不看流水**（2026-11-26 补）：流水只覆盖 `storage = ledger` 的物品，
  纯余额形态（`storage = balance`）在流水里一行都没有 —— 用流水判重会漏掉这类命令。
  因此判重依据是 `user_item_command`：同 `commandId` 同载荷 = 做过 → 返回原结果并跳过余额写入；
  同键不同载荷 → `ItemCommandConflictException`；
- **上限只能写前算**（读余额 + 本次增量）：**同一进程内**由 `UserItemWriteGate` 串行化后
  可以守住（2026-11-27 实测：8 线程 × 25 次对同一用户发上限 100 的物品 → 成功 **100**、
  余额 100、命令记录 100；去掉串行化同一用例得到 **104**）；**跨进程**同时写同一用户仍可被打破
  （切服/移交要先夺权）。
  闸门的路径是：在线投给该用户自己的 Actor，离线按 userId 加锁（256 片 `ReentrantLock`）；
  在线但 Actor 收不下（邮箱满/关闭中）时报「忙」而**不**就地执行 —— 就地执行会与排在
  Actor 里的写并发。闸门超时抛 `ItemWriteUnknownException`（结果未知，按原 `commandId` 重查）；
- **`ItemType` 是存储契约**：`currency`（货币）/ `prop`（道具）；改名需要数据迁移；
- **定义不在持有表里**：当前有 `ItemCatalogFile` 文件加载器，没有 `item_define` 表。
- **写缓存 + 批量刷库（2026-11-26 已接运行期）**：`BufferedItemStore` / `BufferedItemAuditStore` /
  `BufferedItemCommandRecordStore` 把余额、流水、命令记录攒在内存，`ItemWriteBuffer.flush()`
  按「余额 → 命令记录 → 流水」批量写。这个顺序与写路径一致（先让判重依据落地，再补审计）。
  读 = 库 + 未落盘。`EngineRuntimeExtension` 按间隔批量刷（通用抽象 `misc.writebehind`：
  固定 200ms 节拍 + 运营参数 `item.flushIntervalMs`，默认 1000ms、可热改），
  关服时 8 秒预算内重试排空，仍失败则落盘 `item-flush-spill.jsonl` 并在下次启动补写。
  代价是**进程崩溃会丢「间隔 + 节拍」内的变更**（默认 1.2 秒）；正常关服不丢。
  **GM 发放也走这个节奏（2026-11-30 用户定）**：`user.item.grant` 不再在回 `COMMITTED` 前
  同步刷库，`COMMITTED` 的含义是「已在内存中生效」；崩溃窗口由对账脚本覆盖，不靠同步刷。
  配置发布与版本语义见物品设计，不在这里重复维护。

物品系统的目标边界与原子持久化实验见 `generic-item-system-2026-11-24.md` §1、§5；
可靠命令见 `reliable-delivery-design-2026-11-24.md`。**本次只是规划，没有更改现有 DDL。**
未来的新修订/幂等结构必须在存储方案通过后同时更新 SQL 与本清单，不把原型的逐项增减
宣称为已具备可靠发放；也不在 GM 中直接装配这份仓储作为捷径。

### 4.6d `platform_gm`（**`platform` 自己的库**，2026-11-25 加）

GM 管理端自己的库：**只存「谁在什么时候做了什么」这类证据**，不存任何玩家数据。
玩家库存、会话、区服状态仍由游戏服回答，GM 经 RPC 请求，不直连用户库。

| 表 | 用途 | 当前代码 |
|---|---|---|
| `gm_audit_log` | 每条 HTTP 请求一行：操作员、方法、路径、状态、结论、耗时、来源地址 | `gm` 的 `com.zyd.game.gm.audit.JdbcAuditStore`（只写）；查询直接查库，接口未开 |
| `gm_item_command` | **物品发放的受理意图 + 推进状态 + 结果**（2026-11-27 加）：主键 `CommandId`，存规范化载荷、载荷摘要、状态、结果码、派发次数与时刻 | `gm` 的 `com.zyd.game.gm.user.JdbcGmItemCommandStore`（`find` / `insert` / `claimForDispatch` / `finish` / `findUnfinished`），状态机在 `GmItemGrantService` |

`gm_item_command` 的几条边界（读这张表之前先看）：

- **它不是玩家库存**：GM 只记录「谁批的、批了什么、推进到哪」；库存的权威在游戏服的
  `user_item`，两者不一致时以游戏服为准。GM 不直连用户库，写入经 `user.item.grant`；
- **受理先于派发**：状态 `ACCEPTED` 的行代表「已授权、尚未证明库存提交」。管理库不可用时
  **不派发**（发出去的东西必须能追溯），接口回 503 并给原因码 `ITEM_COMMAND_STORE_NOT_CONFIGURED`；
- **`ItemsText` 是规范化文本**（`type:defineId:amount;...`，已排序、同键行已合并），不是 JSON：
  它只服务「重启后按原样重放」。`PayloadDigest` 是它的 sha256（含 userId 与 reason），
  「同一个 `CommandId` 换了内容」必须被拒；
- **派发权是条件 UPDATE**（`ACCEPTED` / `UNKNOWN` / 租约过期的 `PROCESSING` → `PROCESSING`），
  两个操作员同时点重试只有一方领到。租约 60 秒；过期可被重新领取，但**不证明**旧执行者已停 ——
  最终防重复靠游戏服按 `CommandId` 判重；
- **状态迁移**：`ACCEPTED → PROCESSING → COMMITTED / REJECTED / UNKNOWN`；
  `UNKNOWN` 可再推进；`COMMITTED` / `REJECTED` / `EXPIRED` / `CANCELLED` 是终态。
  `UNKNOWN`（超时/连接中断）**不能**当「确定没执行」；
- **启动不自动重放**：`findUnfinished` 只列出待处理命令（`ACCEPTED` / `PROCESSING` / `UNKNOWN`），
  推进由人按原身份触发。自动重放会替运维做「这笔奖励该不该发」的判断；
- **保留期由部署方定**：已定案的行可归档后删除（按 `Idx_Status_Time`）；未定案的行删掉就丢了
  「已受理」这件事，不要清理。

DDL 出处：`platform\db\schema\13-platform-gm.sql`，建库在 `00-create-databases.sql`。
结构上的几个约定（读这两列之前先看这里）：

- **`OccurredAtMs` 是 BIGINT 毫秒**，不是 `DATETIME`：与 `user_item.UpdatedAtMs` 同一口径，
  不受服务器时区与 session `time_zone` 影响。要人类可读就在查询里
  `FROM_UNIXTIME(OccurredAtMs/1000)`，不要在写入端转换；
- **`Path` 不含查询串**：查询串可能带 token 或用户输入，复制进长期保留的表等于新开一个泄漏面；
- **`Operator` 未认证时固定写 `-`**，不是 `NULL`：要能区分「不知道是谁」与「字段没写」；
- **`Outcome` 把 401 与 403 分开**：401 连续出现是口令爆破，403 连续出现是越权试探，
  并成 `CLIENT_ERROR` 会让这两类信号都需要回读状态码才能分辨；
- **只增不改**：应用层没有 UPDATE/DELETE 入口。保留期与归档由部署方按 `Idx_Time` 处理，
  DDL 里不做数据清理，测试代码也不删自己写的行（不给这张表做「应用层可删除」的示范）。

**失败政策（两条方向相反，别记混）**：开了审计却没有 `gm.audit.jdbc.url` → **拒绝启动**
（「以为在记、其实没记」比不记更危险）；运行期写库失败 → **WARN + 照常响应**
（库挂了的时候更需要能问「我连的是哪个构建」）。写操作上线后要拆分：写操作必须
「先审计落盘、再执行」（见 `platform-refactor-plan.md` §13.4）。

证据：`platform-results/2026-11-25_gm03-audit/`（含真库端到端与 1:1 位置敏感性验证）。

### 4.6e `platform_config` 的运营参数两张表（2026-11-27 加，DDL 在 `schema/11-platform-config.sql`）运营参数（活动开关、消耗、概率这类「策划随时要改、又不能发版」的键）拆成**两张表、各自一个写者**：

| 表 | 写者 | 用途 |
|---|---|---|
| `config_param` | **只有导出流程**（GM 只读） | base 值；带导出批次号 `Version` 与 `UpdatedAtMs` |
| `config_override` | **只有 GM** | 临时覆盖；带 `Operator` / `Reason` / `ExpireAtMs`，撤销 = `IsActive=0`（不删行） |

生效值 = `override ?? base`，读取侧两条查询在内存合并（`CommonConfigCache` 已是「读快照 + 失败保留旧值」）。

**为什么不是一张表加「来源」列**：两个写者的生命周期不同 —— base 是整批覆盖，override 是单点、有到期。
混在一起之后「这一行为什么是这个值」只能靠列的组合去猜，猜错的表现就是「我导了库怎么没生效」。

四条硬规则（工具强制）：① base 只有一个写者；② GM 只能改 schema 标了 `hotfix=true` 的键；
③ override 必须有 `ExpireAtMs`（**列上没有默认值**，「永不到期」必须是显式写下的数，不能是漏填）；
④ 导出时必须报告被遮蔽的键。

已知边界：**同一 `(Env, TableName, ParamKey)` 同时最多一条 `IsActive=1`**，而 MySQL 5.7 没有部分索引
—— 这条由 GM 的写入路径保证（新增前先把旧的置 0），越界用 DDL 文件末尾的两条校验 SQL 查出来
（都应为 0 行）。到期清理同理：读取侧按 `ExpireAtMs` 判定，不依赖 `IsActive` 被及时刷成 0。

**实测**（2026-11-27，本机 MySQL 5.7.44）：`schema/11-platform-config.sql` 连跑两遍退出码都是 0
（幂等），`platform_config` 现有 4 张表，`config_override` 的 10 列与类型/可空性/默认值全部符合预期
（`ExpireAtMs` 的 `column_default` 为 `NULL`，即无默认值）。

### 4.6f `platform_mail`（**`platform` 自己的库**，2026-11-30 加，DDL 在 `schema/14-platform-mail.sql`）

奖励邮件：**GM 写邮件 → 玩家在游戏内读 / 领取**。GM 不再当场改库存，
所以「钱动了」与「命令做过了」不再是两条必须同时成立的 SQL —— 写邮件是**单行 INSERT**，
领取时才走已有的发放路径（命令身份 `mail:<MailId>`，判重由 `user_item_command` 闭合）。

| 表 | 用途 | 当前代码 |
|---|---|---|
| `gm_mail` | 一封邮件一行：类型、标题/正文、规范化附件文本、发送人、原因、发送/过期/已读/已领/撤回时刻 | `misc` 的 `com.zyd.game.misc.mail.JdbcMailboxStore`（写 + 读 + 状态迁移）；GM 侧 `com.zyd.game.gm.mail.GmMailService`，游戏服侧 `com.zyd.game.gameserver.user.mail.MailboxService` |

`gm_mail` 的几条边界（读这张表之前先看）：

- **不是玩家库存**：附件只是「待领清单」，真正加物品在领取时写 `user_item`。
  两表不在一个事务里，也不需要 —— 领取的判重靠 `user_item_command` 的 `mail:<MailId>`；
- **`MailId` 不是自增**（2026-11-30 用户定）：自增会强迫「插入后立刻回读 id」
  （`LAST_INSERT_ID()` 是连接级状态，用连接池时极易拿到 0），那条写入就进不了定时批量刷库。
  id 由 `misc` 的 `com.zyd.game.misc.id.LocalIdGenerator` 在应用侧生成
  （41 位毫秒 + 10 位节点 + 12 位序列）；**同一环境内每个进程的 `node-id` 必须不同**。
  多进程写同一张表时改用号段发号（`DbIdGenerator`）或 Redis `INCRBY` 预取；
- **三个时间戳彼此独立**：`ReadAtMs`（看过没有）、`ClaimedAtMs`（领过没有）、
  `WithdrawnAtMs`（撤回没有）。「已读」不等于「已领取」，「已领取」也不等于「已读」，
  合成一个状态列会让这三种问题互相冒充；
- **能否领取 = 三者全空 + 未过期**（`Mail.claimableAt`）。库里再用条件 UPDATE 兜一次
  （并发时只有一方成功）。两处口径必须一致，否则会出现「界面说能领、点下去报错」；
- **领取顺序是先发物品、后标记**：反过来崩溃会「邮件显示已领、物品没到账」，不可自愈；
  先发后标记崩溃后玩家再点一次，命令判重挡住重复发放、然后标记，可自愈；
- **能按时间清理**（与 `user_item` 最大的区别）：过期邮件由离线 CLI
  `com.zyd.game.misc.mail.retention.MailRetentionMain` 按 `Idx_Expire` 批量归档/删除
  （默认 dry-run，`--archive-dir` 先写 TSV 再删）。**建表脚本本身不做清理**。
  为什么需要单独的 `Idx_Expire`：`Idx_User_Expire` 的前缀是 `UserId`，全表按 `ExpireAtMs`
  过滤用不上它（MySQL 5.7 没有 index skip scan），表一大每批 DELETE 都要扫全索引。
  三种类型的默认过期：`SYSTEM` 30 天、`ACTIVITY` 7 天、`COMPENSATION` 30 天；
- **撤回只对未领取生效**，且 `SYSTEM` 类型不允许撤回（撤回公告等于篡改内容）。

**谁来连这个库**（两个进程、两个配置键，别配混）：

| 进程 | 配置键 | 干什么 |
|---|---|---|
| `gm` | `gm.mail.jdbc.url/user/password`（`gm.mail.enabled=true` 才生效） | 发信 / 撤回 / 查询；只写 `gm_mail` |
| `mainserver` | 文件 `-Dcom.zyd.game.mailStoreConfigPath`（`url` 必填，`user`/`password`/`driver` 可选） | 玩家侧列表 / 标记已读 / 领取 |

`mainserver` 侧**另外要求物品写服务可用**（`-Dcom.zyd.game.itemStoreConfigPath` + JSONL 配置）——
领取要发物品，缺它邮箱装配不上（启动日志写原因，三条命令回 `status=mailDisabled`）。
侧别细节见 `platform/docs/user-guide.md` §3.6 与 `mainserver/docs/own-engine-deployment.md` §4.5。

**实测**（2026-11-30，本机 MySQL 5.7.44）：`schema/00-create-databases.sql` 与 `schema/14-platform-mail.sql`
连跑两遍退出码都是 0（幂等），`gm_mail` 共 15 列；已有旧表（带 `AUTO_INCREMENT`）执行一次
`ALTER TABLE gm_mail MODIFY MailId BIGINT NOT NULL` 即可。
2026-12-02 新增清理索引 `Idx_Expire (ExpireAtMs)`：新库由建表脚本自带，
已有库需执行一次 `ALTER TABLE gm_mail ADD INDEX Idx_Expire (ExpireAtMs)`
（MySQL 5.7 没有 `ADD INDEX IF NOT EXISTS`，执行前先查 `information_schema.statistics`）。

### 4.6g `platform_zone`（**`platform` 自己的库**，2026-12-02 加，DDL 在 `schema/15-platform-zone-seq.sql`）

区服级**应用侧发号**。玩家 id 的规则是十进制区号前缀：

```
userId = originZoneId * 10_000_000 + seq        (originZoneId >= 1, 1 <= seq <= 9_999_999)
originZoneId = userId / 10_000_000              (O(1) 反解，人眼可读：7 服第 123 号 = 70000123)
```

实现见 `gameserver/zone/config/ZoneUserIdCodec`（编码/解码，**越界抛异常、绝不进位到下一个区号**）。

| 表 | 用途 | 当前代码 |
|---|---|---|
| `zone_user_seq` | 每个区号一行：`zone_id`（主键）+ `next_seq`（下一个可发的区内序号） | `gameserver/id/ZoneUserSeqGenerator` |

`zone_user_seq` 的几条边界：

- **不用 `AUTO_INCREMENT`**：玩家 id 必须在插入玩家行**之前**确定（它是 `user_z<zoneId>` 路由的输入，
  也要写进跨服消息）。自增要求「先插入再回读 id」，而 `LAST_INSERT_ID()` 是连接级状态，
  用连接池时极易拿到 0；
- **号段批发 + 条件更新**：每进程按 `step`（默认 1000）批一段，
  `UPDATE zone_user_seq SET next_seq = ? WHERE zone_id = ? AND next_seq = ?` 影响 0 行就重读重试。
  崩溃只浪费未用完的那一段，**绝不重复发号**；
- **溢出绝不串区**：段尾被截到 `9_999_999`；再要号抛 `IllegalStateException`。若直接加，
  一个用满的区会把号发进下一个区的号段，表现是「两个区的玩家 id 混在一起」且没有日志；
- **`platform_zone` 只放发号这类运行期状态**，不要往里塞玩家资产或 GM 证据（生命周期不同）。

**玩家资产库的路由唯一真源**：`gameserver/zone/config/UserDbRouteTable`（挂在 `ZoneTopologySnapshot` 上）。
`originZoneId -> user_z<originZoneId>`（默认命名，可显式覆盖），**覆盖含已合服老区**——
合服后玩家表 0 迁移，老区玩家仍落 `user_z<老区号>`。单元全库列表
（`userDbAliasesOfUnit`）= 该单元下属区号 + 已并入的老区，逐个查同一张映射再取并集，
不再有 `UserDbRegexNames` 那种「正则猜库」的第二套说法。

### 4.6h 四张玩家资产表的生产归属（2026-12-02）

| 表 | DDL 出处 | 单库模式（默认） | 分片模式（`routingMode=zone-prefix`） |
|---|---|---|---|
| `user_item` | `schema/12-platform-item.sql` | `platform_item` | `user_z<originZoneId>` |
| `user_item_ledger` | 同上 | `platform_item` | `user_z<originZoneId>` |
| `user_item_command` | 同上 | `platform_item` | `user_z<originZoneId>` |
| `gm_mail` | `schema/14-platform-mail.sql` | `platform_mail` | `user_z<originZoneId>` |

- **路由唯一真源**：`gameserver/zone/config/UserDbRouteTable`（挂在 `ZoneTopologySnapshot` 上），
  经 `gameserver/db/shard/ZoneUserShardRouter` 把 `userId` 解成 `user_z<originZoneId>.<table>`。
  四张表**必须共用同一个路由**：各写一套的结果是「读 A 库、写 B 库」，两边日志都正常；
- **`platform_item` / `platform_mail` 是本地单库开发的占位**：分片模式下这两个库不再被使用
  （配置里 `url` 可以不配，本进程不为它们开池）。表结构（列/索引/唯一键）在两种模式下**完全相同**
  —— 部署方把同一份 `CREATE TABLE` 在每个 `user_z*` 库上执行一遍即可；
- **判重与查询必须带 `userId`**：`ItemCommandRecordStore.find(userId, commandId)`、
  `MailboxStore.find(userId, mailId)`、`MailboxStore.withdraw(userId, mailId, nowMs)`。
  没有 `userId` 的实现只能广播扫全库（`ShardedMailboxStore` 对旧方法**直接抛**）；
- **合服零迁移**：7 服玩家永远落 `user_z7`（`originZoneId` 是 id 的前缀，不随合服改变）。

### 4.7 资源库里 `platform` **只读**的表（外部的结构）

| 表 | 用途 | 谁在用 |
|---|---|---|
| `ZoneConfig` | 区服定义（`ZoneId` / `Name` / `ZoneResourceId` / `OpenDateTime` / `IsUsing` / 运行起止） | `JdbcZoneDirectorySource` |
| `ZoneResource` | 合服单元（`ZoneResourceId` / `ZoneDbName` / **`NodeId`** …） | `JdbcZoneDirectorySource` |
| `nodeconfig` | **节点目录**（2026-12-02 加）：`NodeId` PK / `TcpHostPort`（客户端连）/ `PeerHostPort`（进程互调） | `gameserver/zone/config/NodeDirectory`（经 `ZoneLoader.loadNodeDirectory()`） |
| `CommonConfig` | 公共配置（`Name` PK / `Value`） | `misc.config.CommonConfigCache`（游戏服 `ConfigCaches.common()`） |
| `PackageStateConfig` | 包状态配置（10 列，`IsUsing` 是 `tinyint`） | `misc.config.PackageStateConfigCache`（游戏服 `ConfigCaches.packageState()`） |

**归属列从 `ZoneConfig` 上移到 `ZoneResource.NodeId`（2026-12-02，DDL 在 `schema/16-platform-zone-node.sql`）**：
「哪些区服属于本机」不再逐字比较 `Host:Port`，而是比较「区服所属单元的 `NodeId`」与本进程的
`-Dcom.zyd.game.nodeId`。一个单元只有一行、一行只有一个 `NodeId`，所以「同单元拆进程」在 schema 层就不可能。
`NodeId = 0` 表示还没回填，**永不属于任何节点**（fail-closed，启动摘要会点名）。

- **`ZoneConfig.HostPort4<用途>` 两列已删除**（`HostPort4MainServer` / `HostPort4MainApp`）：
  删列语句在 `92-local-resource-overlay.sql`（覆盖层总是第一个执行，先删列再插数据，顺序自洽；
  若放在 `16-` 会与覆盖层的 INSERT 打架）。外部工程终将移除，这里不再保留兼容。
- 本机地址（心跳 / 用户位置）仍由 `msWorkspaceConfig.xml` 的 `Host` + `TCPSeverPort` 给出（`LocalEndpoint`），
  与归属解耦；客户端要连的地址来自 `nodeconfig.TcpHostPort`。


权威结构在 `server/db/20200217_182115/resource_struct.sql`（+ 后续 ALTER）。
**这四张表没有镜像到 `platform/db/schema/90-`**，原因是 `ZoneConfig` 有**动态列** `HostPort4<用途>`
（按用途一列、列名不固定；2026-12-02 起 `platform` 代码不再读它们），任何镜像都不忠实 —— 与其给一份「看起来像真的」结构，
不如只写清「我们读了哪几列」。真实库用例用独立测试库：
`platform_test_zone`（`platform/db/test-fixtures/95-test-fixture-zone-directory.sql`，战区目录用）、
`platform_test_config`（`platform/db/test-fixtures/96-test-fixture-config-cache.sql`，配置缓存用，**只含 10 列**）、
`platform_test_zone_runtime`（`platform/db/test-fixtures/97-test-fixture-zone-runtime.sql`，**运行期区服配置全列**
含 `HostPort4<用途>` 动态列，另有旧库形态 `ZoneConfigLegacy` 验证缺列回落）。
三个测试库都**不碰 `resource`**。

`PackageStateConfig` 的 `IsUsing` 是 `tinyint(4)`：JDBC 取字符串得到 `"1"`，
所以自有的 `PackageStateConfig.parseUsing` 把 `"1"` / `"true"` 认成 true ——
**不要**改成 `Boolean.parseBoolean`（那会让所有行都进不了缓存，且不报错）。

`ZoneResource.ZoneDbName` 被当作 `ZoneDefinition.isolationKey`（隔离域）：不同区服库 = 不同隔离域，
`WarZonePartitionCalculator` 用它挡住「一个战区混了两个隔离域」。

## 5. 初始化步骤

### 5.0 一条命令建好本地库（**含资源库**，2026-11-17 起）

资源库（`resource`）此前依赖一台外部实例。依赖外部有两类代价：改动不可控（改一行影响别人，
且改完要还回去）、也不可复现（机器不在手上就查不了「本地为什么起不来」）。现在本机自建：

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
cd platform
mvn -B -o -q -pl mainserver dependency:build-classpath -Dmdep.outputFile=target\cp.txt -Dmdep.includeScope=test
$env:JAVA_HOME\bin\java.exe @results\2026-11-17_local-resource-db\init-args.txt
```

`LocalResourceDbInitializer` 依次执行：

| 步骤 | 输入 | 结果 |
|---|---|---|
| 1 | `server/db/20200217_182115/resource_struct.sql` | `resource` 库 22 张表的初始结构 |
| 2 | `server/db/20200217_182115/resource_data.sql` | 基线配置（`ResourceConf` / `LogicDbSource` / `RedisSource` / `IdGenerator*`） |
| 3 | `server/db/<时间戳>/pjc5_resource.sql` × 32 | 后续 `ALTER` 与增量配置 |
| 4 | `platform/db/schema/92-local-resource-overlay.sql` | 指向 `127.0.0.1`、本地库名、连接池类名、本地区服 18 |
| 5 | `-Dplatform.db.properties`（仓库外） | 填 `PhysicalDbSource` 的账号（**口令不落仓库**） |
| 6 | `platform/db/schema/` 下除 `92-` 外的建表脚本（`00-` / `10-`~`15-` / `90-`） | 建业务库（`user` / `account` / … / `platform_warzone` / `platform_zone`） |

**两个必须知道的细节**：

- **只接受本机地址**。工具会 `DROP DATABASE`，非 `127.0.0.1` / `localhost` 一律拒绝
  （要远端必须显式 `--allow-remote`）—— 这是「误指向共享库不可恢复」的护栏；
- **重放迁移链时增量脚本的 `INSERT` 会被改写成 `INSERT IGNORE`**。迁移链是「每个版本目录跑一次」的，
  从零重放会撞上同一个键插两次（实测 `thingTransferStation`）。**生产不要用这个工具建库**，
  按 5.3 逐目录应用。

判据：`INIT_OK`，且 `resourceconf` / `logicdbsource` / `physicaldbsource` / `zoneconfig` 行数非零。
（2026-11-19 起 `connPoolClassName` 这一列**不参与建池**，所以不再拿它的值当判据 ——
判据要看「能不能真的建池并发一条 SQL」，见 `DbManagerTest`。）实测输出见
`platform-results/2026-11-17_local-resource-db/init.log`。

### 5.1 只建业务库：直接执行 `platform/db/schema/` 下的 SQL

```powershell
$mysql = 'G:\mysql-5.7.44-winx64\bin\mysql.exe'
$cnf   = "$env:LOCALAPPDATA\mysql-client.cnf"     # 仓库之外，格式见 5.2
foreach ($f in Get-ChildItem 'G:\c5001D_JDK21\platform\db\schema' -Filter '*.sql' | Sort-Object Name) {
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
# （**文件名是外部工程的真名，保留 pjc5**；目标库名已按本项目约定去掉前缀，见 §3.1）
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
  `db/schema/90-` 里把这两列补成 `NOT NULL`（代码只做 `WHERE BusinessId=? AND UserId IN (...)` 的读，
  补 `NOT NULL` 不改变读语义），重建线上库前请先与真实库对一次。
- **库组 → 物理库的映射不在仓库里**（§3），「本工程连的是哪台机器」只能问部署环境。
- **字符集不统一**：绝大多数表是 `utf8mb4`，`c_warzonecounter` / `os_warzoneobjectstorage` 是 `utf8`，
  `ZonePlatformOnlineLog*` 也是 `utf8`。不要假设统一。
- **大小写**：迁移链建的是小写表名（`userdata` / `account`），代码里写的是 `UserData` / `Account`。
  Windows 默认不区分大小写所以能跑；**Linux 部署必须 `lower_case_table_names=1`**，
  否则报「表不存在」，而错误信息只带表名。
- **迁移链最晚到 `20260911_154500`**（883 个版本目录）。本文件与 `90-` 镜像只覆盖 `platform` 代码
  实际读写的表；要全库结构就按 §5.3 应用整条链再 `mysqldump`。
- **外部工程的库不属于本工程许可范围**：`90-` 是本地联调镜像，**不要当交付物分发**。

## 7. `platform` 自己的表

DDL：`platform/db/schema/10-platform-warzone.sql`（**四张表**）。实现：`platform/server-rpc` 的
`com.zyd.game.rpc.warzone.store.JdbcWarZoneStore`（同时实现 `WarZoneRepository` 与 `WarZoneQuery`），
SQL 之上的连接/绑定/映射/事务由 `platform/data-support` 的 `com.zyd.game.jdbc`（自有数据层）提供。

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
一次就拿到排他锁，后来的事务在第一步排队。证据：`platform-results/2026-11-03_RPC03-store/03-*.log`。

### 7.1 `platform_config`（玩法配置的版本登记 + 内容，2026-11-20）

DDL：`platform/db/schema/11-platform-config.sql`（建库语句在 `00-create-databases.sql`）。表结构与清单见 §4.6b。
实现：`platform/misc` 的 `com.zyd.game.misc.gameplayconfig` ——
`JdbcGameplayConfigStore`（只读，游戏服 / GM / 跨服 / 战斗服共用）与
`JdbcGameplayConfigPublisher`（写，受控发布角色用）。

四条实现约束（写错不会报错，只会让版本号与内容对不上）：

1. **版本与内容同一次事务提交**。分开提交会出现「版本已经涨了、内容还是旧的」，
   而客户端只比版本号 —— 它会认为自己是新的，**永远**不再拉内容。
2. **版本号在事务内分配**：`SELECT Version ... FOR UPDATE` 之后 +1。JVM 计数器重启归零，
   会让两份不同内容自称同一版本。
3. **先判幂等、再分配版本号**：内容摘要（`GameplayConfigDigest`）与当前版本相同就
   **不写库、不涨版本号**。顺序写反了，「写库成功但应答丢失」的重试会把版本号一路涨上去，
   每涨一次所有客户端都要白拉一遍。
4. **空族一律拒绝**（`IllegalArgumentException`，消息里说清为什么）。发布一个空族等于把这一族清空，
   而它的表现是「线上玩法突然什么都不给」——那通常是发布脚本读错了文件。

**`INSERT IGNORE` 那个坑在这里的处置**（同 §7 末尾那条实测）：本表把「保证版本行存在」
做成**事务外的单条 upsert**（`ON DUPLICATE KEY UPDATE Version = Version`），
锁在语句结束即释放，随后的 `FOR UPDATE` 只做排他锁、不做锁升级 ——
既不会死锁，也不会像 `INSERT IGNORE` 那样把共享锁带进事务。用例
`concurrentPublishOfSameFamilyGetsDistinctVersions`（4 个线程并发发布同族）守着这条。

**校验**（真实库，驱动只在测试作用域）：

```powershell
mvn -o -Preal-db-tests -pl misc test -Dplatform.db.properties=<仓库外的 properties>
```

它会自己建测试库 `platform_test_gameplayconfig`（执行的就是 `db/schema/11-platform-config.sql`，
`USE` 换成测试库），**不会**碰生产库。判据：`JdbcGameplayConfigStoreTest` 7 条 +
`GameplayConfigDigestDiffTest` 7 条全绿（2026-11-20 实测 `OK (14 tests)`）。

**`-Dplatform.db.properties` 指向哪个库，取决于模块怎么用那个 URL**（2026-11-27 实测踩到）：

- **自己换库名**的用例（`mainserver` 的物品表、`misc` 的玩法配置、`server-rpc` 的测试库）
  只要账号能建库，URL 指向哪个库都行 —— 它们会把库名换成 `platform_test_*` 再执行建表脚本；
- **原样使用**的用例（`server-rpc` 的 `TestDatabases.platform()`：战区的 `warzone_rule*` /
  `warzone_publication*`）**必须让 URL 直接指向 `platform_warzone`**。指向 `platform_config` 时的
  报错是「Table 'platform_config.warzone_rule' doesn't exist」，看起来像「没建表」，
  实际是 properties 文件拿错了 —— 本机两份文件分别是 `%TEMP%\platform.db.properties`（平台库）
  与 `%TEMP%\warzone-db.properties`（`platform_warzone`），别混用。

**2026-11-30 修：`server-rpc` 改用专用属性 `-Dwarzone.db.properties`**（未设时回退到
`platform.db.properties`）。原因：同一个属性名被两个模块按**不同库**使用，
导致**一条命令跑不全量带真库测试** —— 指向 config 库时 `server-rpc` 23 条真库用例报
「Table 'platform_config.warzone_rule' doesn't exist」，指向 warzone 库时 `mainserver` / `misc`
的真库用例反过来红。现在的判据是**一条命令**：

```powershell
mvn -o install -Preal-db-tests `
  -Dplatform.db.properties=%TEMP%\platform.db.properties `
  -Dwarzone.db.properties=%TEMP%\warzone-db.properties  `
  -Dgm.db.properties=%TEMP%\gm-db.properties
```

**`-Preal-db-tests` 不能省**（2026-11-30 实测）：`misc` 的 `pom.xml` 把 JDBC 驱动放在该 profile 的
测试作用域里（MySQL Connector/J 是 GPL-2.0，不能进默认依赖）。省掉它时 `misc` 是
**268 条 / 6 skipped**，加上才是 **291 条 / 0 skipped** —— 差的 23 条正是真库断言，
而「跳过」在报告里看着和「通过」几乎一样。

实测（2026-11-30，一条命令）：`server-rpc` 由「207 条 / 23 errors」变为 **207 条 / 0 失败 / 0 跳过**
（此前 `WarZonePublishRoleTest` 与 `JdbcWarZoneStoreTest` 各自读旧属性，一个被静默跳过、
一个连错库），全量 17/17 `BUILD SUCCESS`。
**这属于「跳过看起来像通过」的典型形态**：真库断言一条没跑，报告却是绿的。

**游戏服侧怎么接**（2026-11-20；2026-11-30 移到活动模块 `module.activity.config`）：
`mainserver` 的 `GameplayConfigCache` 只缓存<b>每族的当前版本</b>
（内容按需按版本号读库），随 `reload_config` 与 30 秒周期一起刷新；GM `config_version` 可查。
启用方式是 `-Dcom.zyd.game.gameplayConfig.dbProperties=<仓库外的 properties>`（**不设 = 不启用**，
`reload_config` / `config_version` 会明确写 `disabled`）。键名与校验见 `GameplayConfigDb`
（配了就必须生效：缺键/拼错一律启动期失败）。

### 7.2 `platform_config` 的运营参数两张表（2026-11-27）

DDL：`platform/db/schema/11-platform-config.sql` 末尾（表结构与四条硬规则见 §4.6e）。
状态说明，避免下一个人误以为已经能用：

- **已做**：
  - DDL（本机 MySQL 5.7.44 连跑两遍退出码 0，幂等）+ 本文件与 `docs/config-strategy.md` §9 的口径对齐；
  - **导出侧写 base**：`config-export` 的 `ParamPublishMain` 生成只写 `config_param` 的增量 SQL，
    并报告被 GM 覆盖遮蔽的键（`docs/config-strategy.md` §10 有用法、实测与三条边界）；
  - **读取侧**（2026-11-27）：`misc` 的 `com.zyd.game.misc.configparam` ——
    `ConfigParamStore`（只读）+ `JdbcConfigParamStore`（两条查询：本环境全部 base、本环境
    `IsActive=1` 且未到期的覆盖）+ `ConfigParamMerger`（`override ?? base` 合并，纯函数）。
    **16 条用例**（合并规则 7 + 真库 9，真库实测 2026-11-27 全绿）。
    四条规则：覆盖优先、到期即失效（判据 `ExpireAtMs > now`，不看 `IsActive`）、
    只有覆盖没有 base 的键也保留（GM 的动作必须立刻生效）、同一键两条生效覆盖直接抛。
- **未做**：任何真正的消费方 —— 游戏服还没读这些参数。
- **已完成（2026-11-27）**：GM 侧的读写接口 —— `platform/gm` 的 `com.zyd.game.gm.configparam`
  （`GET /api/gm/config-params` 要 `GM_VIEWER`；`PUT` / `DELETE` 要 `GM_OPERATOR`），
  写要过 `gm.params.hotfix-keys` 白名单、到期时刻默认 24 小时且上限 30 天、撤销不看白名单且不删行。
  **默认关闭**（`gm.params.enabled=false`，关着时接口 404）。用例 18 条（服务层 11 + 控制器 7），
  另加 `GmApplicationTest` 2 条（关闭时 404、只读角色不能 PUT/DELETE）。
  界面：GM 管理端第 5 个页面「运营参数」。
  写侧实现在 `misc` 的 `configparam.publish`（`ConfigParamOverrideWriter`，7 条真库用例）。
- **游戏服侧已接（2026-11-27；2026-11-30 移到活动模块）**：`mainserver` 的
  `com.zyd.game.gameserver.module.activity.config` 新增
  `GameParamDb`（连接配置，`-Dcom.zyd.game.params.dbProperties`，**默认不启用**、配了就必须生效、
  显式加载 `driver` 并指名类名）/ `GameParams`（不可变快照 + 类型化取值）/ `GameParamCache`
  （启动加载 + 30 秒周期刷新 + **失败保留旧快照** + 状态串）。挂进 `ActivityConfigCaches`：
  `print_info` 多了 `activityConfig: gameplayConfig[...] params[env=… keys=N rounds=… failures=…]` 一行，
  `reload_config` 的应答里带上活动配置的刷新摘要。
  **20 条用例**（`GameParamsTest` 8 + `GameParamCacheTest` 4 + `GameParamDbTest` 8）。
  两次 1:1 敏感性：失败时清空快照 → `failedReloadKeepsThePreviousSnapshot` 红；
  类型不对静默退回默认值 → `badNumberIsLoud` 红。
  真库探针实测：`status=env=dev keys=2 rounds=1 failures=0`、`openCost=200`、`enabled=true`、
  缺失键走默认值 42；再插一条 GM 覆盖（180）后重跑 → `openCost=180`（`override ?? base` 生效）。
- **仍未做**：还没有任何**业务决策**读这些参数（现在只有 `reload_config` 状态与运维排查在用）。
  下一个真实消费点需要一个产品决定（例如「GM 每日发放上限」或「物品写缓存刷库间隔」）。

## 8. 改表流程

1. **建表 SQL**：改 `platform/db/schema/` 下对应文件（幂等 DDL）；退役脚本移到 `platform/db/history/<日期>/`；
2. **本文件**：同步 §4 的清单（表、用途、谁在用、出处）与 §6 的边界；
3. 若涉及 `platform` 自己的表：同时给 `WarZoneRepository` 实现与用例；
4. 校验：§5.4 的两条 SQL 必须给出预期行数。