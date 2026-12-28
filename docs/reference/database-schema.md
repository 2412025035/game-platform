# 数据库结构与初始化（**索引与流程**）

> **表结构不写在这份文件里**：建表 SQL 全部在 `game-platform/db/schema/`（`00-` 建库 → `10-` game-platform 自己的表 →
> `90-` 外部工程的本地镜像）。这份文件负责回答**为什么**、**谁在用**、**怎么初始化**、**怎么校验**。
> 规则见 `.github/copilot-instructions.md` §八。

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

## 4. 表清单（`game-platform` 代码实际读写的）

DDL 全部在 `game-platform/db/schema/` 下；这里只记「哪张表、干什么、谁在用、出自哪个迁移版本」。

### 4.1 `user`（库组 `USER` / `USER_LOG`）

| 表                      | 用途                                                                                                                                                                 | 谁在用                                               | DDL 出处                                                                                                |
|-------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------|---------------------------------------------------------------------------------------------------------|
| `userdata`              | 用户主表（`LatestLoginTime`/`LatestLogoutTime`/`LatestDeviceInfo`/`AddictionSeconds`/`IsAssistAccount`/`IdCard`/`SdkUserId`）；按 `userId` 路由到 `user_z<原始区号>` | `UserDAO`                                            | `20200220_184517` + `20201029_143500` + `20210424_195322` + `20211019_150724` + `20260511_183107`       |
| `majesty`               | 角色主体资料；`user.listRoles` 只批量读 `UserId/Nickname` 做角色名展示与包含筛选。与 `userdata` 同属 `user_z<原始区号>`，不是账号渠道昵称 `ThirdUserName`            | `UserDAO.selectRoleNames` / `PeerUserRolesOperation` | 外部 `20200806_160855`；本地最小列集见 `schema/90-external/user.schema.sql`，生产完整表由外部迁移链维护 |
| `useronlinerecord`      | 每天每用户在线秒数（注销时累加）                                                                                                                                     | `UserOnlineRecordDAO`                                | `20200220_184517` + `20220424_175901`（`armyId`）                                                       |
| `userloginrecord`       | 登录记录位图（按 `LoginIndex` 分片，位或累加）                                                                                                                       | `UserLoginRecordDAO`                                 | `20200220_184517`                                                                                       |
| `userplaystate`         | 玩家的游玩状态（防沉迷时长 / 限时活动）；登录校验会读                                                                                                                | `OwnerPlayStates` / `UserData`                       | `20200220_184517`                                                                                       |
| `c_usercounter`         | 用户级计数器（主键列 `UserId`）                                                                                                                                      | `CounterProvider`                                    | `20200219_184053`                                                                                       |
| `os_userobjectstorage`  | 用户级对象存储                                                                                                                                                       | `objectstorage`                                      | `20200219_184053`                                                                                       |
| `UserMonitorLogs<日期>` | 用户行为日志，**运行期自动建表**                                                                                                                                     | `UserLogWriter`（`USER_LOG` 组）                     | 代码内 `CREATE TABLE IF NOT EXISTS`                                                                     |

> **`business_open_record` 已从本地结构移除**（2026-12-04）：唯一引用它的
> `UserDAO.selectLatestLoginUserIdsWithBusinessOpen` 零调用方，本地登录链路用不到；
> 生产那张表仍由外部迁移链维护（见 §6 的建表缺陷记录）。

### 4.2 `account`（库组 `ACCOUNT`）

| 表                    | 用途                                                                                            | 谁在用                   | DDL 出处                                                  |
|-----------------------|-------------------------------------------------------------------------------------------------|--------------------------|-----------------------------------------------------------|
| `account`             | 账号主表（`FacilityId` 用于设备绑定；含 `Wechat*` 四列）                                        | `AccountDAO`             | `20200218_183816` + `20201201_212244` + `20250527_173212` |
| `accountdata`         | 注册/最近登录登出时间                                                                           | `AccountDAO`             | `20200218_183816`                                         |
| `account2zone`        | 账号在哪些区服有哪些 `UserId`                                                                   | `AccountDAO`             | `20200218_183816`                                         |
| `accountidcard`       | 实名信息（现有 `AccountDAO` 只对 `Name` 使用 `AES_ENCRYPT`；`IdCard` 明文存储，读取后直接校验） | `AccountDAO`             | `20201029_152800`                                         |
| `accountonlinerecord` | 账号级每日在线秒数/登录次数                                                                     | `AccountOnlineRecordDAO` | `20200218_183816`                                         |
| `c_accountcounter`    | 账号级计数器                                                                                    | `CounterProvider`        | `20200219_184053`                                         |

### 4.3 `channel`（库组 `CHANNEL`）

| 表                                      | 用途                                                                                 | 谁在用       | DDL 出处                              |
|-----------------------------------------|--------------------------------------------------------------------------------------|--------------|---------------------------------------|
| `channel2account0` / `channel2account1` | 渠道账号 → `AccountId`（`ChannelDAO` 的 SQL 是 `Channel2Account%s`，**按渠道分表**） | `ChannelDAO` | `20201028_201534` / `20201201_212244` |

> **新增渠道要同时建表**：`Channel2Account<channelId>`。漏建的症状是登录报「表不存在」，
> 而错误信息只带表名，不带「你少建了一张分表」。

### 4.4 `zone` / `config` / `warzone`

| 表                                       | 用途                                                       | 谁在用                                         | DDL 出处                            |
|------------------------------------------|------------------------------------------------------------|------------------------------------------------|-------------------------------------|
| `c_zonecounter` / `os_zoneobjectstorage` | 区服级计数 / 对象存储                                      | `CounterProvider`、`objectstorage`             | `20200219_184053`                   |
| `ZonePlatformOnlineLog<日期>`            | 区服在线日志，**运行期自动建表**（`utf8`，不是 `utf8mb4`） | `ZonePlatformOnlineLogWriter`（`ZONE_LOG` 组） | 代码内 `CREATE TABLE IF NOT EXISTS` |
| `c_counter` / `os_objectstorage`         | 通用计数 / 对象存储                                        | `CounterProvider`、`objectstorage`             | `20200219_184053`                   |
| `c_warzonecounter`                       | 战区级计数（外部工程的战区玩法，与 `misc.warzone` 无关）   | `CounterProvider`                              | `20201218_135500`                   |

### 4.5 `resource`（库组 `RESOURCE`，只读）

**权威结构是 `game-platform/db/schema/05-resource.schema.sql`（2026-12-02 起）**：16 张表一份最终 `CREATE`，
另有 `06-resource.schema.sql` 的 `game_unit_lease`（§4.6i）与 `07-resource.schema.sql` 的
`zone_register_counter` / `zone_register_reservation`（注册人数上限，§4.6k），
由 `LocalResourceDbInitializer` 从空库建出来（§5.0）。`mainserver` 只通过 `ResourceDbConfigLoader`
（连接来自 `ResourceRoot.jdbc()`）读配置， **不建表、不写**（心跳表 `ZoneState` / `ZonePlatformState` 除外，它们是 `REPLACE`
写入）。
外部迁移链（`server/db/**`）只作为历史参考，不再参与建库。

### 4.6 `platform_warzone`（**`game-platform` 自己的库**，2026-11-04 起已接线）

| 表                             | 用途                                                                 | 谁在用                  |
|--------------------------------|----------------------------------------------------------------------|-------------------------|
| `warzone_revision`             | 每个用途一行的版本分配 + 并发串行化定位行                            | `JdbcWarZoneStore`      |
| `warzone_publication`          | 每次成功发布一行（不可变：操作来源 / 差异 / 生效区间 / 是否强改）    | `JdbcWarZoneStore`      |
| `warzone_publication_zone`     | 版本内的服归属（按 `zoneId` 反查走索引）                             | `JdbcWarZoneStore`      |
| `warzone_publication_resource` | 版本内每个战区涉及的合服单元                                         | `JdbcWarZoneStore`      |
| `warzone_rule`                 | 每期一行：`EXPLICIT` / `OPEN_TIME_GROUPED` / `NOT_SCHEDULED`（三态） | `JdbcWarZoneRuleSource` |
| `warzone_rule_group`           | `EXPLICIT` 的手排分组（含组内 `Position`）                           | `JdbcWarZoneRuleSource` |

DDL 出处：`game-platform/db/schema/10-platform_warzone.schema.sql`。设计理由（为什么「不开」要写成一行、
为什么成员不塞 JSON 列、为什么版本号由存储分配）写在该文件的注释里。

### 4.6c `platform_warzone` 的承载分片表（2026-12-07 加）

跨服两层分片的**外层**：回答「每个逻辑战区由哪台跨服进程承载」。与 §4.6 的内层（哪些服一起玩）
共用一个库，但**主键不同层面**：内层是 `(Purpose, SnapshotVersion, GroupIndex, ZoneId)`，
外层是 `(Purpose, SnapshotVersion, PlacementVersion, GroupIndex) -> OwnerNodeId`。

| 表                            | 用途                                                                                                                               | 谁在用                                   |
|-------------------------------|------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------|
| `cross_node_registry`         | 跨服节点目录：角色 / 状态 / 资源池 / 已启用玩法 / 地址 / 进程代次 / 心跳                                                           | `JdbcCrossNodeStore`（控制面写、各方读） |
| `cross_placement_policy`      | 每个用途一份承载策略：自动铺排参数 + 显式指定                                                                                      | `JdbcPlacementPolicyStore`               |
| `cross_placement_revision`    | 按 `(Purpose, SnapshotVersion)` 的版本分配与并发串行化定位行                                                                       | `JdbcPlacementStore`                     |
| `cross_placement_publication` | 每次成功发布一行（不可变：策略版本 / 摘要 / 操作来源 / 差异 / 是否强改）                                                           | `JdbcPlacementStore`                     |
| `cross_placement_group`       | 版本内每个逻辑战区的承载落点与栅栏令牌 `OwnerEpoch`                                                                                | `JdbcPlacementStore`                     |
| `cross_shard_lease`           | 运行期租约：`ACTIVE` / `MIGRATING` / `RELEASED` + 到期时刻 + 目标节点 + 交接对账摘要 `StateDigest` / 交接前持有者 `PreviousNodeId` | `JdbcShardLeaseStore`                    |

`cross_shard_lease` 的两个交接对账列（2026-12-11，与 `warzone_rule` 同款幂等 `PREPARE` DDL，
`information_schema` 判断后加列，兼容已建过表的生产库）：

| 列               | 用途                                                                                                                 |
|------------------|----------------------------------------------------------------------------------------------------------------------|
| `StateDigest`    | 原主刷库完成时算出的状态摘要（`VARCHAR(128)`，空表示这个玩法不支持对账）；新主装载后必须用它校验，一致才注册单元接客 |
| `PreviousNodeId` | 交接前的持有者（`VARCHAR(64)`）；对账不通过时靠它回退，回退后代次再 +1，回退成功后清空                               |

三条注意（写错会静默出错）：

1. **`OwnerEpoch` 是栅栏令牌**，不是版本号：所有权每次变化严格 +1，业务写 SQL 要带
   `AND OwnerEpoch <= ?` 才能拒绝旧主迟到的写包；
2. **承载表主键不带 `NodeId`**：逻辑战区换机时按 `(Purpose, SnapshotVersion, GroupIndex)` 重新加载，
   不改结构、不搬库；
3. **`NodePools` / `EnabledPurposes` 是逗号分隔列**：节点表只有个位数到几十行，按池筛在内存里做。

`warzone_rule` 同批补两列（幂等：`information_schema` 判断后 `PREPARE` DDL，兼容已建过表的生产库）：

| 列               | 用途                                                                     |
|------------------|--------------------------------------------------------------------------|
| `RangeConfig`    | 仅 `ZONE_RANGE_GROUPED` 用，格式 `min-max,min-max`（闭区间，顺序即组号） |
| `SourceRuleNote` | GM 由哪条规则生成后微调；直接手填时为空                                  |

**GM 工作台不直接连库**（2026-12-09）：`game-platform/gm` 的 `com.zyd.game.gm.warzone` 一律走控制面
gRPC（`PlacementQueryService` / `PlacementControlService`，实现在 `server-rpc`），因此上面这些表
只有控制面一个写者。接口与落点：

| 接口                                                                              | 读/写到的表                                                                                                                     |
|-----------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------|
| `GET /api/gm/warzone/{purpose}/versions`                                          | `warzone_snapshot` / `warzone_group`（内层分组，见 §4.6）                                                                       |
| `GET /api/gm/warzone/{purpose}/placement?snapshotVersion=`                        | `cross_placement_group` + `cross_node_registry` + `cross_shard_lease`（页面要同时回答「归谁 / 那台机器活着吗 / 租约何时到期」） |
| `GET /api/gm/warzone/nodes`、`GET /leases?nodeId=`                                | `cross_node_registry` / `cross_shard_lease`                                                                                     |
| `POST /api/gm/warzone/{purpose}/placement`                                        | 乐观锁写 `cross_placement_revision` → `cross_placement_publication` → `cross_placement_group`                                   |
| `POST /api/gm/warzone/{purpose}/{snapshotVersion}/shards/{groupIndex}/switchover` | `cross_shard_lease` 置 `MIGRATING` 并把 `OwnerEpoch` +1                                                                         |

默认关闭（`gm.warzone.enabled=false`，关闭时接口 404）；开启后 `gm.warzone.control.host` / `port`
缺失即**启动失败**（没有控制面就没有任何可查可改的东西，静默退化成「接口在、查不到」更难查）。
发布/切主失败走 200 + 结论体（`published=false` / `accepted=false`）：乐观锁冲突是可预期结果，
映射成 5xx 会让运维以为控制面挂了。

`cross_placement_policy.PinOverrides` 的文本格式（避免一个 JSON 解析依赖）：

```
ALL=cross-core-1                      全部组固定到该节点
GROUP=0@cross-vip-1                   指定组号固定到该节点
ZONE=1-100@cross-1                    指定区服区间固定到该节点（必须整组覆盖，否则拒绝）
```

多条用分号分隔。格式错误在读取时**响亮失败**（抛异常并指名哪一段），不静默当作「无指定」。

### 4.6b `platform_config`（**`game-platform` 自己的库**，2026-11-20 加）

玩法配置的「版本登记 + 内容」。目的是让客户端只比版本，不必每次登录都拉全量：
客户端存 `(族, 版本)`，登录时报上来，一致就不下发内容。

| 表                        | 用途                                                               | 谁在用                                                               |
|---------------------------|--------------------------------------------------------------------|----------------------------------------------------------------------|
| `gameplay_config_version` | 每族一行：当前生效版本 + 内容摘要 + 谁改的 + 改了什么              | `JdbcGameplayConfigStore`（读）/ `JdbcGameplayConfigPublisher`（写） |
| `gameplay_config`         | 每族每版本一套键值（`Family` / `Version` / `ConfigKey` / `Value`） | 同上                                                                 |

DDL 出处：`game-platform/db/schema/11-platform_config.schema.sql`（**建库语句在 `00-server.create-databases.sql`**）。
四条设计约束写在该文件的注释里，这里只列判据：

- **版本与内容同库同事务**：分开提交会出现「版本涨了、内容还是旧的」，客户端会认为自己是新的、永远不再拉；
- **版本号由存储分配**（`SELECT ... FOR UPDATE` 后 +1），不靠 JVM 计数器；
- **幂等优先**：内容摘要与当前版本相同就<b>不写库、不涨版本号</b>（顺序写反了，重试会把版本号一路涨上去）；
- **空族一律拒绝**：发布一个空族等于把玩法配置清空，而它的表现是「线上玩法突然什么都不给」。

旧版本的行<b>不删</b>：客户端可能还在用旧版本，回滚也不用重新导入；代价是表随发布次数增长，
清理按 `PublishedAtMs` 归档，属运维动作（不在写入路径上做删除）。

读侧在 `misc` 的 `com.zyd.game.misc.gameplayconfig`（`GameplayConfigStore`，游戏服/GM/跨服/战斗服共用），
写侧是同一个包里的 `GameplayConfigPublisher`（受控发布角色用，**游戏服不要调**）。

### 4.6c 玩家分片库的 `user_item` / `user_item_ledger` / `user_item_command`（2026-11-24 加；2026-12-03 改属玩家分片）

通用物品原型的表。**余额表是权威，流水表只做审计，命令表做判重**（2026-11-26 用户定案）：
`user_item` 回答「现在有多少」，`user_item_ledger` 回答「这条命令当时改了什么、为什么」，
`user_item_command` 回答「这条命令做过没有、结果是什么」。 **2026-12-15 注：已接入 mainserver**（`itemStore` 扩展装配
`SnapshotItemStore` + `UserItemService`，
GM 经 `user.item.grant` / `snapshot` / `exchange` 互调访问，见 `rpc04-task-contract-design-2026-11-23.md` §9.2）。
用户库存的权威写入应归属于游戏服，不因数据在独立库就允许 GM 或跨服直接更新。

| 表                  | 用途                                                                                                                                                                                                                                         | 写模式与当前代码                                                                                                                                                                                                                                                                                                                                                                                            |
|---------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `user_item`         | **权威余额**：每个用户每个物品一行（数量 + 最后变更时间）                                                                                                                                                                                    | **SNAPSHOT**：缓存即权威，读只读缓存，定时整行绝对值写回。代码 `ItemSnapshot` / `ItemSnapshotSource` / `SnapshotItemStore`（`SnapshotStore` 提供版本与脏标记）                                                                                                                                                                                                                                              |
| `user_item_ledger`  | **审计流水**：唯一键 `(CommandId, ItemType, DefineId)`，`Delta` 可正可负，带 `PayloadDigest` 与 `Reason`；另有溢出五列 `Requested` / `Granted` / `Overflow` / `Policy` / `Remainder`（`Delta = 0` 也允许，只要 `Overflow > 0` 有事实要解释） | **APPEND_ONLY**：入队后批量 INSERT，`ON DUPLICATE KEY UPDATE` 幂等。代码 `LedgerRow` / `LedgerJournalSink` / `JournalItemAuditStore`；**只追加、不汇总、不压缩、不清理**；哪些物品要记由 `ItemDefine.storage = ledger` 声明。溢出（截断 / 拒收 / 折算余数 / 转邮件）**与形态无关**一律出行：命令里有审计物品时与普通行按（类型, 定义 id）合并成一行，一个审计物品都没有时走 `ItemAuditStore.recordOverflow` |
| `user_item_command` | **命令记录（判重与结果）**：主键 `CommandId`，存请求载荷摘要、结果码、记录生成时间、操作者 `Operator` 与原因 `Reason`（2026-12-22 加，负余额/追缴可凭命令 + 原因 + 操作员解释）；不存结果详情                                                | **APPEND_ONLY**：同上。代码 `CommandRow` / `CommandJournalSink` / `JournalItemCommandRecordStore`（判重读「内存 + 库」）；**按时间清理**，保留窗口必须覆盖「客户端/上游会重试的那段时间」。清理工具 `com.zyd.game.misc.item.retention.ItemCommandRetentionMain`（离线 CLI，默认 dry-run，可按 `Idx_Created` 归档后再删）                                                                                    |

DDL 出处：`game-platform/db/schema/20-user_z.schema.sql`（应用到每个 `user_z<originZoneId>`，**脚本不含 `USE`**；
本地由 `LocalResourceDbInitializer` 应用到 `user_z18`）。
写模式由 `com.zyd.game.misc.storage.PlatformWriteModes` 统一声明（启动期登记，`StorageModeCoverageTest` 守着
「schema 里每张平台表都已登记」）。

当前结构的能力与边界：

- **玩家库分片由 `UserDbRouteTable` 决定（2026-12-04 起）**：物品库配置写
  `routingMode=zone-prefix` 时，三张表都按 `userId` 落到
  `user_z<originZoneId>`（表随库走 —— **每个玩家库都要建这三张表**）。
  部署步骤见 `mainserver/docs/own-engine-deployment.md` §4.4a；
  证据 `ItemShardRoutingViaResourceDbTest`、`ItemShardRoutingTest`。 **`dbGroup=<库组名>` 模式已于 2026-12-04 退出**
  ：配了会在启动期失败并指名改用
  `routingMode=zone-prefix`（静默忽略会让部署方以为还在按库组分片）；

- **余额是快照（2026-12-03）**：读与写都只碰缓存（首次访问从库加载整份状态），
  刷库按 `item.flushIntervalMs`（默认 1 秒）把整行**绝对值**写回。
  所以**没有** `UPDATE ... WHERE Amount >= ?` 这条数据库条件更新 ——
  扣减的原子性改由「同一用户只有一个写者」保证（`UserItemWriteGate` / 用户 Actor），
  这是正确性前提，不是优化。写绝对值让重试幂等（不需要「已写组回并」）；
- **落库顺序是 快照 → 命令记录 → 流水**：命令记录早于余额落库的崩溃窗口是
  「重试被判重挡下、而余额还在内存」→ **静默少发**；余额早于命令记录则是重复发放
  （已接受的代价，可由对账发现）。顺序由组合根的 `OrderedFlushTarget` 保证；
- **跨模式提交**：邮件领取（`user_mail` 是立即写）必须先调 `durabilityBarrier.flushOwner(userId)`
  把余额刷进库，再标「已领取」。否则崩溃窗口是「邮件已领、物品在内存里丢了」，
  没有任何记录可重放（用例 `claimPersistsItemsBeforeMarkingClaimed`）；
- **队列满时溢出到本地 outbox**：`-Dcom.zyd.game.itemOutboxDir`（默认工作目录下的 `item-outbox`），
  库恢复后自动回放、成功一段删一段。它是本地持久卷上的最后一级缓冲，不是长期存储；
- **流水不是余额**：读路径只读缓存。不要用流水算余额，也不要「压缩」流水；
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
- **快照 + 追加日志（2026-12-03 已接运行期）**：余额走 `SnapshotStore`（缓存权威、
  定时整行绝对值写回）；命令记录与流水走 `AppendOnlyJournal`（入队后批量 INSERT、幂等、
  队列满溢出到本地 outbox）。`ItemStoreExtension` 按间隔批量刷（通用抽象 `misc.writebehind`：
  固定 200ms 节拍 + 运营参数 `item.flushIntervalMs`，默认 1000ms、可热改），
  关服时 8 秒预算内重试排空，仍失败则把内存里的待落库内容落盘 `item-flush-spill.jsonl`
  并在下次启动补写；outbox 段文件留在磁盘上，库恢复后自动回放。
  代价是**进程崩溃会丢「间隔 + 节拍」内的余额变更**（默认 1.2 秒）；正常关服不丢。 **GM 发放也走这个节奏**：`user.item.grant`
  不回「已落库」，`COMMITTED` 的含义是
  「已在内存中生效」；需要落库的跨模式步骤（邮件领取）用 `flushOwner` 定向刷。
  配置发布与版本语义见物品设计，不在这里重复维护。

物品系统的目标边界与原子持久化实验见 `generic-item-system-2026-11-24.md` §1、§5；
可靠命令见 `reliable-delivery-design-2026-11-24.md`。 **2026-12-15 注：本节早先写的「本次只是规划，没有更改现有
DDL」已过期** ——
三张表已落在 `db/schema/20-user_z.schema.sql`，表结构以该文件与本清单 §4.6c 为准。
未来的新修订/幂等结构必须在存储方案通过后同时更新 SQL 与本清单，不把原型的逐项增减
宣称为已具备可靠发放；也不在 GM 中直接装配这份仓储作为捷径。

### 4.6d `platform_gm`（**`game-platform` 自己的库**，2026-11-25 加）

GM 管理端自己的库：**只存「谁在什么时候做了什么」这类证据**，不存任何玩家数据。
玩家库存、会话、区服状态仍由游戏服回答，GM 经 RPC 请求，不直连用户库。

| 表                           | 用途                                                                                                                                                                                                                                           | 当前代码                                                                                                                                                                                                                                              |
|------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `gm_audit_log`               | 每条 HTTP 请求一行：操作员、方法、路径、状态、结论、耗时、来源地址                                                                                                                                                                             | `gm` 的 `com.zyd.game.gm.audit.JdbcAuditStore`（只写）；查询直接查库，接口未开                                                                                                                                                                        |
| `gm_item_command`            | **物品发放的待确认预览、受理意图 + 推进状态 + 结果**（2026-11-27 加；2026-12-21 扩展；2026-12-22 增 `RevisionBefore`/`RevisionAfter`）：主键 `CommandId`，存规范化载荷/摘要、固定路径、预览摘要/结果/所有者上下文/过期与确认时刻、库存前后修订 | `gm` 的 `com.zyd.game.gm.user.JdbcGmItemCommandStore`（`find` / `insert` / `confirmPreview` / `expirePreview` / `claimForDispatch` / `finish` / `findUnfinished`），状态机在 `GmItemGrantService`                                                     |
| `actor_permit_expansion_log` | **actor 模块额度扩容记录**（2026-12-08 加）：每行一次已发生的扩容（模块 / 档位 / `FromPermit -> ToPermit` / 触发它的本周期 `denied` 次数 / 模块上限），只增不改                                                                                | 写：`mainserver` 的 `com.zyd.game.gameserver.observation.ActorPermitExpansionLogConfig`（经 `misc` 的 `PermitExpansionEventWriter` 异步批量写）；读：`gm` 的 `GET /api/gm/actor-permits/expansions`（`misc` 的 `JdbcPermitExpansionEventQueryStore`） |

`gm_item_command` 的几条边界（读这张表之前先看）：

- **它不是玩家库存**：GM 只记录「谁批的、批了什么、推进到哪」；库存的权威在游戏服的
  `user_item`，两者不一致时以游戏服为准。GM 不直连用户库，写入经 `user.item.grant`；
- **受理先于派发**：状态 `ACCEPTED` 的行代表「已授权、尚未证明游戏服成功执行」。管理库不可用时 **不派发**（发出去的东西必须能追溯），接口回
  503 并给原因码 `ITEM_COMMAND_STORE_NOT_CONFIGURED`；
- **新写入必须预览确认**：`PREVIEW` 表示所有者已返回真实预览、GM 已持久化完整待确认草稿；
  `DeliveryPath` 固定 `INVENTORY` / `MAIL`，`PreviewDigest` 绑定意图、逐项结果、所有者上下文和过期时刻。
  `POST /preview` 创建，`POST /{commandId}/confirm` 条件更新为 `ACCEPTED` 并同步派发；
  旧一步 `POST /api/gm/item-commands` 返回 `PREVIEW_REQUIRED`。`PREVIEW` 不进入未定案重试列表，
  默认有效 5 分钟；首次派发发现所有者上下文变化时返回 `PREVIEW_STALE`，不改资产。
  旧 `ACCEPTED` 行保留原 retry 兼容；这次确认是操作员本人二次确认，不代表新增双人审批或共同事务；
- **`ItemsText` 是规范化文本**（`type:defineId:amount;...`，已排序、同键行已合并），不是 JSON：
  它只服务「重启后按原样重放」。`PayloadDigest` 是它的 sha256（含 userId 与 reason），
  「同一个 `CommandId` 换了内容」必须被拒；
- **派发权是条件 UPDATE**（`ACCEPTED` / `UNKNOWN` / 租约过期的 `PROCESSING` → `PROCESSING`），
  两个操作员同时点重试只有一方领到。租约 60 秒；过期可被重新领取，但**不证明**旧执行者已停 ——
  最终防重复靠游戏服按 `CommandId` 判重；
- **状态迁移**：新命令 `PREVIEW → ACCEPTED → PROCESSING → COMMITTED / REJECTED / UNKNOWN`；
  预览确认成功后设 `ConfirmedAtMs`，旧版 `ACCEPTED` 行仍可按原路径 retry；
  `UNKNOWN` 可再推进；`COMMITTED` / `REJECTED` / `EXPIRED` / `CANCELLED` 是终态。
  `COMMITTED` 只表示游戏服成功定案：在线 `SUCCESS` 为所有者内存口径（不代表已刷库），
  `MAILED` 为邮件已入库；它不等于库存与命令记录已共同持久化提交。
  `UNKNOWN`（超时/连接中断）**不能**当「确定没执行」；
- **启动不自动重放**：`findUnfinished` 只列出待处理命令（`ACCEPTED` / `PROCESSING` / `UNKNOWN`），
  不含待人工确认或过期的 `PREVIEW`；
  推进由人按原身份触发。自动重放会替运维做「这笔奖励该不该发」的判断；
- **升级**：新建表列在 `db/schema/13-platform_gm.schema.sql`；既有库执行
  `db/history/2026-12-21/10-gm-item-preview-confirm.sql`（刷新 `Status` 注释、逐列检查 `information_schema` 后幂等补列）。
  历史命令新增列均为 `NULL`，不伪造预览；schema 和迁移均不删表、不重写旧命令；
- **保留期由部署方定**：已定案的行可归档后删除（按 `Idx_Status_Time`）；未定案的行删掉就丢了
  「已受理」这件事，不要清理。

DDL 出处：`game-platform\db\schema\13-platform_gm.schema.sql`，建库在 `00-server.create-databases.sql`。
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
「先审计落盘、再执行」（见 `platform-refactor-plan-13-gm-and-item.md` §13.4）。

证据：`platform-results/2026-11-25_gm03-audit/`（含真库端到端与 1:1 位置敏感性验证）。

#### `actor_permit_expansion_log` 的几条边界（2026-12-08 加）

- **写者只有一个**：游戏服（`mainserver`）在 actor 的周期上报线程上收到扩容回调后，
  只入队、由专用线程批量 INSERT。**GM 不写** —— 扩容判据（本周期 `denied > 0`）只有运行
  actor 的进程里有，让 GM 写会让「人工值」与「自动值」互相覆盖，且改动无法追溯到某次观测；
- **`DeniedInWindow` 是判据**：它是触发这次扩容的「本周期被额度挡回去次数」（精确计数）。
  没有它，事后分不清「因为被拒而扩」与「因为配置变了」；
- **`ToPermit` 可能小于 `FromPermit × 1.5`**：扩容会被「该档位 Σ(额度) ≤ 窗口」夹住。
  被夹住说明窗口已经分完 —— 那是抬窗口的信号，不是继续调这个模块的信号；
- **丢弃是允许的，但必须可见**：写不进去时（队列满 / 库长期不可用）入队侧直接丢弃并计数， **绝不阻塞上报线程**；丢弃数会以限流
  WARN 打在 `actor-permit-expansion-log` 线程上。
  所以「GM 里少了某次扩容」有两种原因：真没扩，或落库被丢——看日志能区分；
- **只增不改**：应用层没有 UPDATE/DELETE 入口。保留期按 `Idx_Time` 归档，脚本不做清理。

DDL 出处：`game-platform/db/schema/13-platform_gm.schema.sql`；写模式登记（APPEND-ONLY）在
`misc` 的 `PlatformWriteModes`，由 `mainserver` 的 `StorageModeCoverageTest` 双向守门。

**真实库用例**（2026-12-28 起默认真库，不再跳过）：

```powershell
mvn -B -pl misc test
```

默认由 Surefire 注入本机开发配置（`gm/gm-db.properties`）；显式
`-Dplatform.db.properties=<properties>` 仍可覆盖。缺配置 / 驱动 / 连库直接失败。它自建夹具库
`platform_test_permit` 并执行 `13-platform_gm.schema.sql`（**不碰** `platform_gm`）。
判据：`JdbcPermitExpansionEventStoreDbTest` 5 条（列顺序/类型往返/中文模块名/分页/过滤 +
writer 从入队到落库整条链路）；敏感性：把 `FromPermit`/`ToPermit` 对调 → 该用例 1:1 红。

### 4.6e `platform_config` 的运营参数三张表（2026-11-27 加；2026-12-09 加发布记录；2026-12-10 删掉到期）

运营参数（活动开关、消耗、概率这类「策划随时要改、又不能发版」的键）按**写入路径**分表，
每条路径一个写者：

| 表                     | 写者                                | 用途                                                                              |
|------------------------|-------------------------------------|-----------------------------------------------------------------------------------|
| `config_param`         | **导出流程 或 GM 一键发布**（见下） | base 值；带批次号 `Version` 与 `UpdatedAtMs`                                      |
| `config_override`      | **只有 GM**                         | 长期覆盖；带 `Operator` / `Reason` / `CreatedAtMs`，撤销 = `IsActive=0`（不删行） |
| `config_param_publish` | **只有 GM 一键发布**                | 每次发布一行：批次号、来源、sha256、解析/写入行数、操作员、原因                   |

生效值 = `override ?? base`，读取侧两条查询在内存合并（`CommonConfigCache` 已是「读快照 + 失败保留旧值」）。

**`config_param` 为什么现在有两个写者**（2026-12-09 用户定）：线上救火不想再走
「导出 → 生成增量 SQL → 人工执行 → 通知」四步，于是 GM 也能写 base。
两条路都遵守同一套规则：**只写变化行**（值没变的不碰 `UpdatedAtMs`）、批次号整批一个、
`config_override` 一行都不碰。GM 那条额外在**同一个事务**里写 `config_param_publish` ——
没有这条记录，事后无法回答「这批是导出写的，还是 GM 从哪个文件推的」。 **这也是这张表存在的唯一理由**：`config_param`
本身没有「谁改的」列，只留最后写者会丢历史。

**为什么覆盖不再有到期时刻（2026-12-10 删 `ExpireAtMs`）**：设计「临时覆盖」时以为
「到期自动失效」能防「忘了撤销」，实际带来的是更难查的问题 ——
同一个键可能同时存在「还没到期的旧覆盖」与「刚写的新覆盖」，谁是当前值要靠时间判断，
出事时第一反应是查时间而不是查人；「到期了」与「撤销了」在日志里也看不出区别，追责链断掉。
现在覆盖**一律长期生效，只有显式撤销才结束**；代价（忘了撤销）由两处兜：
GM 列表显示「写入时刻 · 已生效多久」（`overrideAtMs` / `overrideAgeMs`），
以及校验 SQL 第 2 条（把所有生效覆盖按写入时刻列出来）。 **升级注意**：旧库里 `IsActive=1` 且原本「即将到期」的覆盖会变成永久生效，升级后请跑一次那条
SQL 逐个确认。

**为什么不是一张表加「来源」列**：两个写者的生命周期不同 —— base 是整批覆盖，override 是单点、可撤销。
混在一起之后「这一行为什么是这个值」只能靠列的组合去猜，猜错的表现就是「我导了库怎么没生效」。

五条硬规则（工具与库脚本强制）：① `config_param` 只由那两条路径写，`config_override` 只由 GM 写；
② GM 改覆盖只能改白名单里的键（`gm.params.hotfix-keys`）；
③ override 只有两种状态：生效（`IsActive=1`）与已撤销（`IsActive=0`），**没有「自然到期」**；
④ 发布时必须报告被遮蔽的键；⑤ GM 发布默认 dry-run，且路径模式只允许配置里列出的根目录。

> **2026-12-10 定稿：这三张表要退场。** `config_override` 删除、`config_param` 并入
> `app_config` 的 `Scope='BIZ'`，GM 可改的通用配置按 **ENV / BIZ 两类 Scope** 划分
> （ENV 启动期读、可能要重启；BIZ 周期刷新）。分层、硬边界（哪些项**不能**进库）、
> 类型校验与版本行轮询见 **`docs/reference/config-strategy.md` §9.3** —— 那是唯一出处，本节不重复。
> 现状与目标的差异只在「表」这一层：读侧 `override ?? base` 的合并、遮蔽报告都会随之一并消失。

已知边界：**同一 `(Env, TableName, ParamKey)` 同时最多一条 `IsActive=1`**，而 MySQL 5.7 没有部分索引
—— 这条由 GM 的写入路径保证（新增前先把旧的置 0），越界用 DDL 文件末尾的校验 SQL 第 1 条查出来
（应为 0 行）。

**实测**（2026-12-10，本机 MySQL 5.7.44）：`schema/11-platform_config.schema.sql` 连跑两遍退出码都是 0
（幂等）；`config_override` 删列后是 **8 列**，`Information_schema.COLUMNS` 里查不到 `ExpireAtMs`
（`JdbcConfigParamStoreTest.schemaHasNoExpireColumn` 守着）。
`misc` 的 `ConfigParamMergerTest`（8 条）、`JdbcConfigParamStoreTest`（10 条真库）、
`JdbcConfigParamOverrideWriterTest`（8 条真库）与 `gm` 的 `GmConfigParamServiceTest`、
`GmParamPublishDbTest`（4 条真库）全绿。

**实测**（2026-12-09，加 `config_param_publish` 之后）：`misc` 的
`JdbcConfigParamBaseWriterTest`（8 条真库）与 `gm` 的 `GmParamPublishDbTest`（4 条真库）
在新建的 `platform_test_configparambase` / `platform_test_gm_parampublish` 上全绿；
覆盖了「`config_param.Version` 与 `config_param_publish.BatchVersion` 是同一个数」、
「未变化的行 `UpdatedAtMs` 不被刷新」、「第二次发同一份文件不产生新批次也不写记录」。
敏感性验证：把「只写变化行」改成整批写，`secondPublishOnlyTouchesTheRowsThatChanged` 立刻红。

### 4.6f `platform_config` 的内容表快照表（2026-12-08 加，DDL 在 `schema/11-platform_config.schema.sql`）

内容表（Luban 产物）要「上传 → 立刻生效」，而 GM 与游戏服之间没有共享文件系统，
所以库里存一份**不可变快照**，游戏服按 `SnapshotId` 取内容：

| 表                | 写者                           | 用途                                                                 |
|-------------------|--------------------------------|----------------------------------------------------------------------|
| `config_snapshot` | **只有 GM**（上传 / 切换生效） | 一行一份快照（zip）+ 生效指针 `IsActive`；`(Env, SnapshotId)` 是主键 |

**行不可变**：`SnapshotId` 就是清单哈希，同一主键的内容必然相同，所以「回滚」= 把 `IsActive` 指回旧行，
不是改内容。上传走 `ON DUPLICATE KEY UPDATE` 只更新审计字段（`Operator` / `Reason`）。

**生效切换是一条 SQL**：`UPDATE config_snapshot SET IsActive = (SnapshotId = ?) WHERE Env = ?`
—— 同时把目标置 1、同环境其它行置 0。拆成「先清空再置 1」会在两步之间没有生效版本，
而那期间重启的游戏服会读不到配置。

**为什么不用自增 Id**：没人需要行号，而 `SnapshotId` 本身就是业务身份（与游戏服日志里的
`snapshot=` 同值），直接做联合主键更简单，也避免「要回读自增 id」这种必须同步写入的形态。

**热更链路**：GM 上传（写本表）→ GM「切换生效并通知」→ 对端 `reload.config` 带 `tablesSnapshotId`
→ 游戏服按 id 读本表 → 解包 → 校验 → 原子替换。逐台结论由 GM 展示（一台失败不影响其余台）。

写模式登记：`PlatformWriteModes` 里是 **IMMEDIATE**（GM 切完，游戏服立刻要能读到）。

**校验 SQL**（部署后跑；第 1 条必须返回 0 行，第 2 条只在「该环境一份生效快照都没有」时返回行）：

```sql
-- 1) 同一环境多个生效快照 —— 有人绕过了应用侧的单条条件 UPDATE
SELECT Env, COUNT(*) AS ActiveRows FROM config_snapshot
 WHERE IsActive = 1 GROUP BY Env HAVING COUNT(*) > 1;

-- 2) 有快照但一份都没生效的环境（只在首次上传前、或有人手工清过指针时出现）
SELECT s.Env, COUNT(*) AS RowsWithoutActive FROM config_snapshot s
 WHERE NOT EXISTS (SELECT 1 FROM config_snapshot a WHERE a.Env = s.Env AND a.IsActive = 1)
 GROUP BY s.Env;

-- 3) 当前生效的是哪一份（与游戏服启动日志的 snapshot= 核对）
SELECT Env, SnapshotId, Bytes, Operator, CreatedAtMs FROM config_snapshot WHERE IsActive = 1;
```

**实测**（2026-12-09，本机 MySQL 5.7.44）：`JdbcConfigSnapshotStoreTest`（10 条）覆盖
「切换把同环境其它行置 0」「重复上传同 id 只更新审计字段」「列表按上传时刻倒序」；
`ConfigSnapshotDbEndToEndTest`（4 条）走「上传 → 切换 → 游戏服按 id 读库 → 解包 → 校验 → 装载」全链路；
`GmConfigTableSnapshotDbTest`（5 条）验证 GM 上传写库与 apply 逐台结论。
敏感性验证：把 ACTIVE 那句 SQL 改成「先 `UPDATE ... SET IsActive=0 WHERE Env=?` 再置 1」，
`JdbcConfigSnapshotStoreTest` 的切换用例立刻红（两步之间没有任何生效行）。

### 4.6g 玩家分片库的 `user_mail`（2026-11-30 加；2026-12-03 改属玩家分片，DDL 在 `schema/20-user_z.schema.sql`）

奖励邮件：**GM 受理 → mainserver `user.mail.send` RPC 直投到收件人分片 → 玩家在游戏内读 / 领取**。
GM 不再当场改库存，所以「钱动了」与「命令做过了」不再是两条必须同时成立的 SQL —— 写邮件是**单行 INSERT**，
领取时才走已有的发放路径（命令身份持久化在 `ClaimCommandId`，旧行回退 `mail:<userId>:<mailId>`，
判重由 `user_item_command` 闭合）。全服/区服广播是 `platform_gm.mail_broadcast` 一份模板 + 玩家懒状态
（见本节末尾与 §4.6g 的广播条目），历史 `user_mail_outbox` 只承接升级前的 PENDING 行。

**为什么邮件属于玩家资产**（2026-12-03 修订）：邮件的键是 `UserId`，读的人是玩家，
附件领取时写的是同一个玩家的 `user_item`。把它单独放一个库，会让「同一玩家的资产分布在两个库」；
而分片模式下 GM 又只有一个连接 —— 写一处、玩家从另一处读，邮件必然收不到。
所以 `user_mail` 与 `user_item` 同库（同 `user_z<originZoneId>`）。指定玩家的新邮件走
GM → mainserver `user.mail.send` RPC；入口节点本机路由表查不到收件人区号时，由
`PeerMailSendForwarder` 按 `ZoneUserCallRouter` 转发到归属节点（仍是同一契约，「本机能解析则本地投递」）；
历史 `platform_gm.user_mail_outbox` 积压仍由 `MailOutboxDeliverMain` 投递。

| 表                     | 位置                   | 用途                                                                                        | 当前代码                                                                                                                               |
|------------------------|------------------------|---------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------|
| `user_mail`            | `user_z<originZoneId>` | 一封邮件一行：类型、标题/正文、规范化附件文本、发送人、原因、发送/过期/已读/已领/撤回时刻   | `misc` 的 `com.zyd.game.misc.mail.JdbcMailboxStore`（写 + 读 + 状态迁移）；游戏服侧 `com.zyd.game.gameserver.user.mail.MailboxService` |
| `user_mail_outbox`     | `platform_gm`          | **历史/兼容通道**的投递受理：正文 + 状态 + 重试计数。2026-12-13 起新的指定玩家 RPC 不再写它 | `JdbcGmMailOutboxStore` / `MailOutboxDeliverMain`                                                                                      |
| `mail_broadcast`       | `platform_gm`          | 全服/区服邮件的**一份模板**、幂等键、是否包含未来角色、ACTIVE/TERMINATED                    | `JdbcMailBroadcastStore`；GM 写、mainserver 只读                                                                                       |
| `mail_broadcast_zone`  | `platform_gm`          | 模板创建时冻结的原始区集合；ALL 无行，ZONE 一行，UNIT 为解析后的全部原始区                  | 同上                                                                                                                                   |
| `user_mail_seq`        | `user_z<originZoneId>` | 每用户持久 `NextMailId`，CAS 取号，删除邮件不回退                                           | `MailIds`                                                                                                                              |
| `mail_broadcast_state` | `user_z<originZoneId>` | 玩家对广播的懒状态：已读、已领、稳定领取命令 id；无行 = 未读未领                            | `JdbcBroadcastStateStore` / `ShardedBroadcastStateStore`                                                                               |

`user_mail` 的几条边界（读这张表之前先看）：

- **不是玩家库存**：附件只是「待领清单」，真正加物品在领取时写 `user_item`。
  两表不在一个事务里，也不需要 —— 领取的判重靠 `user_item_command` 的 `ClaimCommandId`（旧行回退
  `mail:<userId>:<mailId>`）；
- **主键是 `(UserId, MailId)`，`MailId` 是该用户邮箱内的持久序号**（2026-12-13 修订）：
  由 `MailIds` 对 `user_mail_seq` 做 CAS 取号；首次用现有 `MAX(MailId)+1` 初始化，之后只增不减。 **不要再改回 `MAX+1`**
  ：邮件删除后最大值会回退，旧领取命令键可能撞上新邮件。
  `ClaimCommandId` 保存领取命令身份；旧行 NULL 时回退 `mail:<userId>:<mailId>`；
- **投递幂等键是 `(UserId, OutboxId)`**：`OutboxId` 是 GM 受理行的 id
  （`platform_gm.user_mail_outbox.OutboxId`）。没有它，「插入成功、还没标 outbox 就崩溃」
  会重发一封新 id 的邮件；有了唯一键，重投命中重复键 → 视为已投递；
- **跨服投递的幂等键是 `(UserId, SourceCommandId)`**（2026-12-08 加，P4-2）：
  `SourceCommandId` 是外部投递方给的确定性键（如 `cross:<purpose>:<period>:<biz>:<userId>`），
  由 `user_mail` 增列 + 唯一键 `Uk_User_SourceCmd` 承担。**NULL 在唯一索引里彼此不相等**，
  所以 GM 邮件（走 `OutboxId`）与老数据不受影响。
  实现口径与 `OutboxId` 一致：**先按幂等键查一次 → 普通 INSERT → 异常后再查一次**，
  用后一次查的结果区分「并发同键（幂等命中）」与「发号/主键冲突（重试）」—— **不要**改成 `ON DUPLICATE KEY UPDATE`
  ，那会把后者静默吞成「已投递」，邮件就丢了。
  实现：`JdbcMailboxStore#deliverIfAbsent` + `MailIds`；
  GM RPC 的键为 `gm:<requestKey>:<userId>`，显式过期时间参与同键载荷比较；
  跨服默认 `expireAtMs=0` 重试会重新推算有效期，不比较该时间；
  入站操作：`user.mail.deliver`（`mainserver` 的 `PeerMailDeliverOperation`）。
- **跨服实时动作（砍价、即时扣费）不走邮件**：它们直接调 `user.item.grant`
  （已有 `commandId` 持久判重，见 §4.6g），语义是「当场定案」，与「信送到、玩家再领」不同；
- **投递侧不要用 `ON DUPLICATE KEY UPDATE` 吞重复键**：这里有两类重复
  （`(UserId, OutboxId)` = 幂等命中，`(UserId, MailId)` = 两个投递器抢到同一个 `MAX+1` 的错误），
  吞掉后者会让第二封邮件静默丢失却记成 DELIVERED。投递器先按 `OutboxId` 查一次幂等，
  再用普通 INSERT —— 抢号冲突以重复键异常响亮失败、按可重试处理；
- **三个时间戳彼此独立**：`ReadAtMs`（看过没有）、`ClaimedAtMs`（领过没有）、
  `WithdrawnAtMs`（撤回没有）。「已读」不等于「已领取」，「已领取」也不等于「已读」，
  合成一个状态列会让这三种问题互相冒充；
- **能否领取 = 三者全空 + 未过期**（`Mail.claimableAt`）。库里再用条件 UPDATE 兜一次
  （并发时只有一方成功）。两处口径必须一致，否则会出现「界面说能领、点下去报错」；
- **领取顺序是先发物品、后标记**：反过来崩溃会「邮件显示已领、物品没到账」，不可自愈；
  先发后标记崩溃后玩家再点一次，命令判重挡住重复发放、然后标记，可自愈；
- **邮箱上限是懒删除**（2026-12-04 用户定）：每人最多 500 封（投递器 `--mailbox-limit`）。
  投递成功后按发送时间最早删「**附件已领取 / 无附件**」的邮件，直到回到上限内； **未领取的附件邮件一封都不删** ——
  删了等于吞掉玩家还没拿到的东西，全是这类时超过上限也照旧保存。
  上限是体验保护，不是安全边界；**拒收新邮件才是错的**（玩家会永远收不到补偿）。
  为什么先投递再删：先删会让「插入失败」变成白删老邮件；
- **能按时间清理**（与 `user_item` 最大的区别）：过期邮件由离线 CLI
  `com.zyd.game.misc.mail.retention.MailRetentionMain` 按 `Idx_Expire` 批量归档/删除
  （默认 dry-run，`--archive-dir` 先写 TSV 再删）。**建表脚本本身不做清理**。
  为什么需要单独的 `Idx_Expire`：`Idx_User_Expire` 的前缀是 `UserId`，全表按 `ExpireAtMs`
  过滤用不上它（MySQL 5.7 没有 index skip scan），表一大每批 DELETE 都要扫全索引。
  三种类型的默认过期：`SYSTEM` 30 天、`ACTIVITY` 7 天、`COMPENSATION` 30 天；
- **普通邮件撤回只允许 outbox `PENDING`**，且 `SYSTEM` 不允许撤回；已投递普通邮件不提供撤回。
  旧投递器中的 `DELIVERED + WithdrawnAtMs` 同步只用于兼容历史数据。
  广播模板由 GM 调 `TERMINATED` **停止新领取**，不追回已领物品；停止后在过期前仍显示为失效。
- **全服广播不是 N 行邮件**：`mail_broadcast` 只有一份内容，`mail_broadcast_zone` 冻结原始区；
  玩家列表按 `userId` 原始区 + 注册时间（`IncludeFuture=false` 时）过滤，
  已读/领取才写 `mail_broadcast_state`。协议用负数 `mailId=-BroadcastId` 区分；
  领取命令为 `broadcast:<broadcastId>:<userId>`，同样走串行闸门、`grant → flushOwner → claim state`。
  模板库读取失败必须显式降级为 `mailBroadcastUnavailable`，不能假装“没有广播”。

**谁来连这个库**（三个执行点、三套配置键，别配混）：

| 进程          | 配置键                                                                                                                          | 干什么                                                                 |
|---------------|---------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------|
| `gm`          | `gm.mail.jdbc.url/user/password`；广播 ZONE/UNIT 另用 `gm.mail.resource-jdbc.*`（可从 platform_gm URL 推导 resource）           | 指定玩家 RPC、广播创建/停止、历史 outbox 查询/撤回；不持有玩家分片凭据 |
| `ops-toolkit` | `MailOutboxDeliverMain --gm-db=<properties> --resource-db=<properties>`（缺省 dry-run）                                         | 只投递历史 outbox；新的 RPC 邮件不经此队列                             |
| `mainserver`  | `-Dcom.zyd.game.mailStoreConfigPath`；广播读侧 `-Dcom.zyd.game.mailBroadcastConfigPath`（缺省从 Resource_URL 推导 platform_gm） | 普通邮件 + 广播列表/已读/领取；注册时间走角色主数据现行路由            |

**2026-12-13 发布迁移约束**：先执行 `13-platform_gm.schema.sql` 与每个 `user_z*` 的
`20-user_z.schema.sql`，补 `user_mail.ClaimCommandId`、`user_mail_seq`、`mail_broadcast_state`
及广播模板表。初始化 `user_mail_seq` 时必须确认没有旧版 `MAX+1` 写入端仍在运行：
新用户首次初始化为 `COALESCE(MAX(user_mail.MailId),0)+1`；对已有序号行只能核对并取
`GREATEST(NextMailId, MAX(MailId)+1)`，**绝不允许调低**。已有库的序号初始化/校正脚本：
`db/history/2026-12-23/10-mail-seq-init.sql`（按 `user_z*` 逐库执行，幂等，只前进）。
新旧写入端混用会增加主键冲突与重复领取风险；RPC 入站与 GM/mainserver 需同批发布。

**2026-12-23 真实 MySQL 5.7.44 验收**：`13-platform_gm.schema.sql`（`platform_gm`）与
`20-user_z.schema.sql`（`user_z18`）各连续执行两遍均退出码 0；模拟旧结构（无
`ClaimCommandId`/`SourceCommandId`/新表）执行 schema 后自动补列建表（16 列，旧行
`ClaimCommandId` 为 NULL 走回退），再执行 `10-mail-seq-init.sql` 得到
`MAX(MailId)+1`，重跑时已有序号行的更高值保持不变、偏低值被抬到 `MAX+1`，校验 SQL 0 行。
并发发号 `MailIdsTest` 4 条（8 线程 × 10 次 80 个唯一号、删除最高邮件不回退、首次从
`MAX+1` 起步、已有序号不被调低）与邮件模块真库启用模式 43 条 0 失败（顺带修正保留清理
扫描按接口约定改为 `MailId` 升序）。**双分片**：`DualShardMailRealDbTest` 3 条用两个真实
分片库（`platform_test_mail_shard_a/b`）+ `ZoneUserShardRouter` 验证普通邮件投递/发号/领取
只落收件人分片、广播懒状态只在操作者分片建行、广播领取物品与命令只落本人分片；mainserver
邮件测试包 31 条 0 失败。证据：`platform-results/2026-12-23_mail-real-db/`。 **2026-12-23 单节点 GM HTTP→RPC→领取 E2E
已通过**（真实 mainserver + 真实 GM；
证据 `platform-results/2026-12-23_mail-e2e/`：直投 OK → 同键 DUPLICATE → 同键异载荷 SOURCE_CONFLICT
→ 玩家列表 → 领取 CLAIMED → 重复领取 NOT_CLAIMABLE）。**2026-12-26 多节点转发**：
`PeerMailSendForwarder` 在入口节点本地路由表查不到收件人区号时按 `ZoneUserCallRouter` 转发到归属节点
（路由失败 `REJECTED`，转发/归属节点执行失败回 `FAILED` 由 GM 记 `UNKNOWN` 按原 `requestKey` 重试）；
`PeerMailSendForwarderTest` 12 条（含真实 gRPC loopback 双节点）、`PeerMailSendOperationTest` 5 条、
`PeerExtensionMailForwarderTest` 3 条（2026-12-26 补 GAP-1..6：空候选落本地、对端拒绝/不支持映射 `PEER_REJECTED`
、多候选按序切换与全失败、非法 peer、装配退化、入参 `BAD_REQUEST`）；单测 20 条，邮件包 + 转发/真库 53 条 0 失败 0 跳过。
**2026-12-26 真实库转发补强**：新增 `ForwardedMailRealDbTest` 2 条——真实 gRPC 入口节点 A（本机无收件人区号路由、
本地投递计数为 0）→ 转发到归属节点 B（生产 `ShardedMailboxStore` + `ZoneUserShardRouter` 写真实 MySQL 分片
`platform_test_mail_forward`），覆盖字段/序号、`DUPLICATE`、`SOURCE_CONFLICT`（含异 `expireAtMs`）、可领取、
错误 token 不落行；带真库配置复跑 mainserver 真库用例全集 **181 条 / 0 失败 / 1 跳过**（跳过项为需独立
`-Dplatform.resource.db.properties` 的 `ResourceDbConfigLoaderTest`），证据 `platform-results/2026-12-26_mail-forwarding/`
（用例明细 `TEST-CASES.md`、待补清单 `TEST-CASE-GAPS.md` 已全部勾选，日志 `mainserver-real-db-tests-after-gap.log`）。
**2026-12-26 收口**：邮件设计与实施计划移入 `archive/plans/done/`；可选加测「真实双 mainserver 进程启动式转发 E2E」未做
（同一链路已由真实 gRPC 双节点 + 真实 MySQL 用例覆盖）。

`mainserver` 侧**另外要求物品写服务可用**（`-Dcom.zyd.game.itemStoreConfigPath` + JSONL 配置）——
领取要发物品，缺它邮箱装配不上（启动日志写原因，三条命令回 `status=mailDisabled`）。
侧别细节见 `docs/reference/user-guide.md` §3.6 与 `mainserver/docs/own-engine-deployment.md` §4.5。

**实测**（2026-11-30 建表 / 2026-12-03 迁移到玩家分片 / 2026-12-04 改复合主键 + `OutboxId`，
本机 MySQL 5.7.44）：`schema/20-user_z.schema.sql` 在 `user_z18` 上连跑两遍退出码都是 0（幂等），
`user_mail` 共 16 列（新增 `OutboxId`），主键 `(UserId, MailId)`、唯一键 `(UserId, OutboxId)`。
旧表（单列主键）的改法见 `20-user_z.schema.sql` 头部的三条 `ALTER`；本地需要删档重建时用
`RecreateServerMain --scope=player --confirm=<计划令牌>`（只删玩家分片及本区服发号/登记行）。
清理索引 `Idx_Expire (ExpireAtMs)` 新库由建表脚本自带，已有库需执行一次
`ALTER TABLE user_mail ADD INDEX Idx_Expire (ExpireAtMs)`
（MySQL 5.7 没有 `ADD INDEX IF NOT EXISTS`，执行前先查 `information_schema.statistics`）。

### 4.6h 资源库的 `zone_user_seq`（2026-12-02 加；2026-12-03 并入 `resource`，DDL 在 `schema/05-resource.schema.sql`）

区服级**应用侧发号**。玩家 id 的规则是十进制区号前缀：

```
userId = originZoneId * 10_000_000 + seq        (originZoneId >= 1, 1 <= seq <= 9_999_999)
originZoneId = userId / 10_000_000              (O(1) 反解，人眼可读：7 服第 123 号 = 70000123)
```

实现见 `gameserver/zone/config/ZoneUserIdCodec`（编码/解码，**越界抛异常、绝不进位到下一个区号**）。

| 表              | 用途                                                                | 当前代码                             |
|-----------------|---------------------------------------------------------------------|--------------------------------------|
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
- **`zone_user_seq` 放在资源库**（2026-12-03 起，原 `platform_zone` 已删除）：发号与「区服目录 /
  玩家库别名」是同一类全局配置，分成两个库只会让「建库时漏建一个」变成「玩家登录时发号失败」。
  它仍然只放发号状态，不要往里塞玩家资产或 GM 证据（生命周期不同）。

**玩家资产库的路由唯一真源**：`gameserver/zone/config/UserDbRouteTable`（挂在 `ZoneTopologySnapshot` 上）。
`originZoneId -> user_z<originZoneId>`（默认命名，可显式覆盖），**覆盖含已合服老区**——
合服后玩家表 0 迁移，老区玩家仍落 `user_z<老区号>`。单元全库列表
（`userDbAliasesOfUnit`）= 该单元下属区号 + 已并入的老区，逐个查同一张映射再取并集，
不再有 `UserDbRegexNames` 那种「正则猜库」的第二套说法。

**显式覆写走 `ZoneConfig.UserDbAlias`**（2026-12-02，Stage 5 A2；列定义在 `schema/05-resource.schema.sql`）：
写在**区服行**上（不是单元行），因为库归属跟着「玩家原始区」走 —— 同一个单元下的 7 服与 8 服
可以落在两个不同的物理库。空白视为「没覆写」，默认命名只在 `UserDbRouteTable` 一处生成；
本地开发把 18 服指到 `user_z18`（`logicdbsource` 的 **AliasName**，不是 RealName）。
`userId → 合服单元` 也只剩一条路径：`ZoneTopologySnapshot#unitIdOfUser(long)`
（id 前缀解原始区号 → 活区直取 / 老区走合服重定向）。

### 4.6h 四张玩家资产表的生产归属（2026-12-02；2026-12-03 收敛为「只有分片」）

| 表                  | DDL 出处                      | 归属                   |
|---------------------|-------------------------------|------------------------|
| `user_item`         | `schema/20-user_z.schema.sql` | `user_z<originZoneId>` |
| `user_item_ledger`  | 同上                          | `user_z<originZoneId>` |
| `user_item_command` | 同上                          | `user_z<originZoneId>` |
| `user_mail`         | 同上                          | `user_z<originZoneId>` |

- **`user_mail` 不是 `gm_mail`**（2026-12-04 用户定）：本表是**玩家的邮箱**（键 `UserId`、读的人是玩家、
  领取写同一玩家的 `user_item`）。`gm_mail` 这个名字留给另一种东西 —— **GM 下发的条件邮件**
  （玩家达到某个条件时才可领取），那种表以「条件」为键。两个名字混用会让后来者以为邮箱在 GM 库，
  于是把「GM 受理」与「玩家资产」又搅在一起。GM 受理的那一侧叫 `platform_gm.user_mail_outbox`；
- **四张表的键不同，别一律按 id 查**：`user_item` 主键 `(UserId, ItemType, DefineId)`；
  `user_item_command` 主键 `CommandId`（全局，查询必须带 `UserId`）；
  `user_mail` 主键 `(UserId, MailId)` —— **`MailId` 只是该用户内的序号**，
  由投递器按用户 `MAX+1` 分配，投递幂等键是 `(UserId, OutboxId)`；
- **单元分片 `zone_u<unitId>` 目前只建库、无表**（2026-12-04 用户定：**按实际需要再设计表**，
  现在只需要「有这么一个库」）：它将来放**区服级共享资产**（具体是哪些表由需求决定，现在不预设）。
  本地已建空库 `zone_u18` 并登记 `logicdbsource`（组 `zoneunit`），
  `DdlBatchMain --scope=zone` 与文件名目标段 `zone_u` 都已就绪 —— 表设计出来后
  写一个 `NN-zone_u.schema.sql` 就能按分片下发，不需要改工具；
  切换 `zoneunit.ZoneDbName` 时只改 `'zone'` → `'zone_u18'` 一列（`ZoneDbRouter` 只认这一列，不猜库名）；

- **没有「单库模式」了**（2026-12-03 用户定）：原先 `platform_item` / `platform_mail` 是本地单库开发的占位，
  现在 `00-server.create-databases.sql` 不再建这两个库，`DdlScope` 也不再提供 `item` / `mail` 单库 scope。
  理由：按功能拆库（item 一个库、mail 一个库）与「玩家数据按 userId 归属」直接冲突 ——
  同一玩家的资产被拆到两个库，分片路由就得多维护两套，而两套必然漂移；
- **部署**：同一份 `20-user_z.schema.sql` 在每个 `user_z*` 上执行一遍（`DdlBatchMain --scope=user`）。
  脚本**不含 `USE`**：`DdlBatchMain` 对分片范围会直接拒绝含 `USE` 的脚本
  （否则脚本里的 `USE` 会把连接改道，报告写 `user_z7`、实际改的是别的库且不报错）；
- **路由唯一真源**：`gameserver/zone/config/UserDbRouteTable`（挂在 `ZoneTopologySnapshot` 上），
  经 `gameserver/db/shard/ZoneUserShardRouter` 把 `userId` 解成 `user_z<originZoneId>.<table>`。
  四张表**必须共用同一个路由**：各写一套的结果是「读 A 库、写 B 库」，两边日志都正常；
- **判重与查询必须带 `userId`**：`ItemCommandRecordStore.find(userId, commandId)`、
  `MailboxStore.find(userId, mailId)`、`MailboxStore.withdraw(userId, mailId, nowMs)`。
  没有 `userId` 的实现只能广播扫全库（`ShardedMailboxStore` 对旧方法**直接抛**）；
- **合服零迁移**：7 服玩家永远落 `user_z7`（`originZoneId` 是 id 的前缀，不随合服改变）。

### 4.6i 资源库的 `game_unit_lease`（2026-12-08 加；DDL 在 `schema/06-resource.schema.sql`）

合服单元的**运行期归属 / 租约**。归属的**意图**仍然是 `ZoneUnit.NodeId`（§4.7），
本表只记「运行期谁在第几代持有、当前什么状态、租约何时到期」：

| 列                | 含义                                            |
|-------------------|-------------------------------------------------|
| `ZoneUnitId`      | 合服单元 id（主键）；**一行一个单元，不按用户** |
| `OwnerNodeId`     | 当前持有节点；`0` = 无主                        |
| `OwnerEpoch`      | 栅栏令牌：所有权每次变化严格 +1（防脑裂）       |
| `State`           | `ACTIVE` / `DRAINING` / `FLUSHED` / `FENCED`    |
| `LeaseExpireAtMs` | 租约到期；`0` = 不设租约（按静态归属）          |
| `UpdatedAtMs`     | 最后一次状态变更时刻                            |

三条边界：

- **没有行 = 静态归属**：按 `ZoneUnit.NodeId` 处理（`ACTIVE` / `epoch=1` / 无租约）。
  所以本表可以**先建表不写行**，行为与接入前完全一致；控制面开始写行后，登录闸/写闸才看到
  `DRAINING`/`FENCED`；
- **读口**：`gameserver/zone/placement/DbPlacementLeaseReader`（资源库现有连接，不新建池）；
  `LeaseAwarePlacementSource` 把租约行与 `ZoneUnit.NodeId` 合成快照。表不存在时回落静态归属
  并打一条 INFO（不是错误）；其它读失败保留上一份快照并计数；
- **写口**：控制面负责改 `OwnerNodeId` / `OwnerEpoch`（切主）；游戏服只做 **`DRAINING → FLUSHED`**
  这一步（`JdbcPlacementLeaseWriter`，条件 `WHERE ZoneUnitId=? AND OwnerEpoch=? AND State='DRAINING'`）。
  影响 0 行 = 代次/状态已变（有人先切了或已上报过），不重试。所有写路径都必须带 `OwnerEpoch`
  条件更新，否则旧主迟到的写包会覆盖新主；**不要**在游戏服里改 owner/epoch。

校验（建表后）：

```sql
SELECT COUNT(*) FROM information_schema.tables
 WHERE table_schema = 'resource' AND table_name = 'game_unit_lease';  -- 期望 1
SELECT ZoneUnitId, OwnerNodeId, OwnerEpoch, State, LeaseExpireAtMs
  FROM resource.game_unit_lease ORDER BY ZoneUnitId;              -- 没接入时为空
```

**接入一个单元**（把静态归属 `ZoneUnit.NodeId` 显式登记成租约行；之后才能用
`PlacementSwitchover` 切主）：

```sql
INSERT INTO resource.game_unit_lease
  (ZoneUnitId, OwnerNodeId, OwnerEpoch, State, LeaseExpireAtMs, UpdatedAtMs)
VALUES (70, 1, 1, 'ACTIVE', 0, UNIX_TIMESTAMP() * 1000)
ON DUPLICATE KEY UPDATE UpdatedAtMs = VALUES(UpdatedAtMs);
```

`OwnerNodeId` 必须等于 `ZoneUnit.NodeId`（否则下一次快照就会认为归属变了）；没登记行的单元
仍然按静态归属，行为与接入前一致。

### 4.6j `platform_config` 的通用配置三张表（`app_config` / `app_config_version` / `app_config_publish`，2026-12-10 加）

GM 可改的「通用配置」：ENV（环境配置，启动期读、可能要重启）与 BIZ（业务通用，周期刷新）
放**同一张表**、用 `Scope` 区分。分层定义与硬边界（哪些项**不能**进库）见
`docs/reference/config-strategy.md` §9.3；DDL 的唯一出处是 `db/schema/11-platform_config.schema.sql`
（`app_config` 从 224 行起、版本行 243 行起、发布记录 253 行起），本节只列列与写者。

**`app_config`（唯一一张通用配置表）**

| 列                | 含义                                                                               |
|-------------------|------------------------------------------------------------------------------------|
| `Env`             | 环境（dev/test/prod）；主键第一列                                                  |
| `Scope`           | `ENV` / `BIZ`；决定「什么时候生效」                                                |
| `GroupName`       | 命名空间（`debug` / `item` / `activity` …）；**空串 = 全局**，GM 路径里用 `_` 表示 |
| `AppKey`          | 键                                                                                 |
| `AppValue`        | 值（字符串；类型由 `ValueType` 声明）                                              |
| `ValueType`       | `STRING` / `INT` / `LONG` / `BOOL`；写入时按它校验（`DEBUG=tru` 直接拒）           |
| `RestartRequired` | `1` = 改了必须重启才生效（ENV 类常见；BIZ 恒为 0）                                 |
| `UpdatedBy`       | 谁改的（GM 账号或 `export`）                                                       |
| `Reason`          | 为什么改（工单号/说明）                                                            |
| `UpdatedAtMs`     | 写入时刻（epoch 毫秒）                                                             |
| `Version`         | 批次号：整批发布一个号；单键改也分配一个号                                         |

主键 `(Env, Scope, GroupName, AppKey)`。

| 表                   | 写者                                                                | 用途                                         |
|----------------------|---------------------------------------------------------------------|----------------------------------------------|
| `app_config`         | **GM 通用配置接口**（`/api/gm/app-config` 的 PUT/DELETE）或导出流程 | 值本身；**没有覆盖层**，这一行就是生效值     |
| `app_config_version` | 同上（与 `app_config` 的写**同一事务**）                            | 版本行：每 `Env` 一行，`Version` 单调递增    |
| `app_config_publish` | 同上                                                                | 变更记录（只追加）：整批发布与单键改各写一行 |

**版本行机制（为什么能省掉 30 秒全表读）**：写侧在同一个事务里 `Version = max(now, old+1)`
（`SELECT ... FOR UPDATE` 分配，不会回退），读侧每 30 秒只 `SELECT Version FROM app_config_version`， **变了才拉全表**
。常态成本从「~20 KB / 30 秒」降到「1 行 / 30 秒」；版本号同时是对账依据：
GM 应答带 `configVersion=N`，游戏服 reload 后回报自己的 `loadedVersion`，对不上就是没刷到。
周期还加了 jitter，避免同批部署的进程同一毫秒打库。

**为什么单键改也写一行 `app_config_publish`**：`app_config` 只留最后写者（`UpdatedBy` 会被下一个人覆盖），
没有发布记录就无法回答「这个键是哪一批、从哪个来源改的」。单键改写 `Source='gm:single'`，
`BatchVersion` 等于该行 `app_config.Version`，于是「谁在哪一批改的」始终是一条链。
`Digest` 是该键内容的 sha256（整批发布时是整份文件的）。

**与 `table_reload_log` 的分工**：两者都是 GM 写的审计流水，但记的粒度不同 ——

|            | `table_reload_log`                                  | `app_config_publish`                                               |
|------------|-----------------------------------------------------|--------------------------------------------------------------------|
| 回答的问题 | **刷了哪张表**（活动参数宽表整表替换）              | **哪批改了哪些键**（通用配置）                                     |
| 一行对应   | 一次上传中的一张表                                  | 一个批次（整批发布或一次单键改）                                   |
| 目标       | 任意白名单活动参数表（`gm.table-reload.tables`）    | 固定三张 `app_config*` 表                                          |
| 内容变化   | `RowsWritten` / `RowsDeleted`（整表替换，含 prune） | `RowsParsed` / `RowsWritten` / `RowsDeleted` + `Source` / `Digest` |

同一个动作（GM 改了一个运营值）只会在其中一个留痕：改活动宽表走 `/api/gm/table-reload`，
改通用键走 `/api/gm/app-config`。

**实测**（2026-12-10）：`JdbcAppConfigStoreTest`（10 条真库，`misc`）覆盖版本单调、
upsert 不新增行、删不存在的键不 bump 版本、非法类型被拒、Scope 隔离、
publish 整表替换 + `RowsWritten`/`RowsDeleted`；`GmAppConfigServiceTest`（12 条，`gm`）覆盖
白名单 403、类型 400、BIZ 忽略 `restartRequired`、写后读回、删不存在 404。
`mainserver` 的 `AppConfigParamStoreTest`（4 条）与 `GameParamCacheTest`（新增 4 条，共 8 条）
覆盖「只取 BIZ」、全局项映射成 `global`、版本没变不拉全表。

### 4.6k 资源库的注册人数上限计数/预留（2026-12-26 加；DDL 在 `schema/07-resource.schema.sql`）

登录网关选服建号的上限口径见 `archive/plans/done/login-gateway-registration-limit-plan-2026-12-26.md`：
**历史累计注册角色数**，删除角色不释放名额、合服累加、迁移携带；达到上限只拦新建角色，已有角色正常登录。
DDL 唯一出处是 `db/schema/07-resource.schema.sql`（两张表，可重复执行）。

**`zone_register_counter`（按合服单元归集的累计注册数）**

| 列              | 含义                                                                        |
|-----------------|-----------------------------------------------------------------------------|
| `ZoneUnitId`    | 合服单元 id（主键，= `zoneunit.ZoneUnitId`）                                |
| `RegisterCount` | 历史累计注册人数（含已删除角色），只增不减（除建号失败/并发冲突的补偿回退） |
| `UpdatedAtMs`   | 最后一次变更时刻（epoch 毫秒）                                              |

**`zone_register_reservation`（建号幂等键 + 预留状态机）**

| 列                             | 含义                                                                                                                                 |
|--------------------------------|--------------------------------------------------------------------------------------------------------------------------------------|
| `AccountId` / `ZoneUnitId`     | 联合主键：一账号在一合服单元只允许一个建号请求/一条幂等记录                                                                          |
| `ZoneId`                       | 本次建号解析出的有效区服 id（审计/对账用）                                                                                           |
| `State`                        | `0=PENDING`（已占幂等键、未计数）/ `1=RESERVED`（已加计数、待 `account2zone` 确认）/ `2=CONFIRMED`（角色已创建，保留作历史注册记录） |
| `Token`                        | 本次预留尝试令牌；确认/释放必须匹配，防止旧请求误操作接管后的预留                                                                    |
| `ReservedAtMs` / `UpdatedAtMs` | 预留占用时刻 / 最后状态变更时刻（超时接管与残留清理用）                                                                              |

**写者与状态机**

- **唯一写者**：`mainserver` 的 `user.resolveOrCreate` 新建路径 → `ZoneRegisterLimiter`（`reserve → confirm/release`）。
  名额扣减是单条条件更新 `RegisterCount = RegisterCount + 1 WHERE RegisterCount < MaxRegisterCount`，
  多进程/多网关并发不超发；同账号并发重试只有一个有效预留（另一个收到 `InProgressException`，不双扣）；
  进程在 `RESERVED` 后崩溃留下的预留超过 `RESERVATION_TTL_MS`（30s）可被同账号接管，接管不重复计数。
- **已有角色登录**直接走复用分支，不经过上限判断，也不改计数。
- **开关**：`zoneconfig.EnableLimitRegister=1` 且 `MaxRegisterCount>0` 才启用；上限值取有效区服配置。
- **`zoneconfig.CurRegisterCount` 不是事实源**：不回写、不双写；对账只报告差异。
- **满员展示**：`loginserver` 只读 `zone_register_counter`（按区服所属单元）生成 `/zones` 的
  `state=FULL` / `selectable=false`；`/choose` 仍由 `mainserver` 裁决，超限返回 `409 ZONE_REGISTER_LIMIT`
  （`UserResolveOutcome.ZONE_REGISTER_LIMIT`）。
- **合服 / 对账 / 修复**：`ZoneRegisterReconciler`（`ops-toolkit` 的 `ZoneRegisterReconcileMain`，默认 dry-run、加 `--apply`
  才写）：
  按 `zonemergerecord.FromZoneRIds → ToZoneRId` 把老单元计数并入目标单元（单条自连接 `UPDATE`，可重跑不重复累加）；
  累计数低于 `RESERVED+CONFIRMED` 行数时上调下界（只上调不下调）；清理超时 `PENDING`；
  超时 `RESERVED` 只报告不改（删掉可能释放不该释放的名额）。合服窗口后应执行一次 `--apply`。

**真实库验收**（2026-12-26，夹具 `db/test-fixtures/100-platform_test_register.fixture.sql`，独立库
`platform_test_register`，不碰 `resource`）：`ZoneRegisterLimiterRealDbTest` 6 条（并发不超发、失败释放、
超时接管不重扣、确认后删角色再注册占新名额）；`ZoneRegisterReconcilerRealDbTest` 5 条（合服累加与多级合服、
欠账补齐、超时残留、满员/差异只读报告、幂等重跑）；`ops-toolkit` 的 `ZoneRegisterReconcileMain`
对 Docker 资源库 dry-run 冒烟通过。进程级真实 `mainserver` + 网关建号链路 E2E 仍待验收。

### 4.7 资源库里 `game-platform` **只读**的表（外部的结构）

| 表                   | 用途                                                                                                     | 谁在用                                                                        |
|----------------------|----------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------|
| `ZoneConfig`         | 区服定义（`ZoneId` / `Name` / `ZoneUnitId` / `OpenDateTime` / `IsUsing` / 运行起止 / **`UserDbAlias`**） | `JdbcZoneDirectorySource`                                                     |
| `ZoneUnit`           | 合服单元（`ZoneUnitId` / `ZoneDbName` / **`NodeId`** / `RedisNodeNames`）                                | `JdbcZoneDirectorySource`                                                     |
| `nodeconfig`         | **节点目录**（2026-12-02 加）：`NodeId` PK / `TcpHostPort`（客户端连）/ `PeerHostPort`（进程互调）       | `gameserver/zone/config/NodeDirectory`（经 `ZoneLoader.loadNodeDirectory()`） |
| `CommonConfig`       | 公共配置（`Name` PK / `Value`）                                                                          | `misc.config.CommonConfigCache`（游戏服 `ConfigCaches.common()`）             |
| `PackageStateConfig` | 包状态配置（10 列，`IsUsing` 是 `tinyint`）                                                              | `misc.config.PackageStateConfigCache`（游戏服 `ConfigCaches.packageState()`） |

**归属列从 `ZoneConfig` 上移到 `ZoneUnit.NodeId`（2026-12-02，DDL 在 `schema/05-resource.schema.sql`）**：
「哪些区服属于本机」不再逐字比较 `Host:Port`，而是比较「区服所属单元的 `NodeId`」与本进程的
`-Dcom.zyd.game.nodeId`。一个单元只有一行、一行只有一个 `NodeId`，所以「同单元拆进程」在 schema 层就不可能。
`NodeId = 0` 表示还没回填，**永不属于任何节点**（fail-closed，启动摘要会点名）。

- **表名与列名在 2026-12-10 改名：`zoneresource` → `zoneunit`、`ZoneResourceId` → `ZoneUnitId`**。
  改名的理由不是洁癖：Java 侧同一个概念已经叫 `ZoneUnit` / `ZoneUnitId`（`ZoneUnit` 类、`ZoneUnitConfig`、
  `game_unit_lease.ZoneUnitId`），只有 DB 还叫旧名，于是同一行代码里出现
  `zone.getZoneUnit().getZoneUnitId()` 配 `rs.getInt("ZoneResourceId")` —— 读的人必须先证明
  「这两个名字指的是同一列」，而证明的依据只存在于某个人的记忆里。改完全仓一处命名。 **已有库**（2026-12-10 之前建的）要执行一次
  `db/history/2026-12-10/99-rename-zone-resource-to-zone-unit.sql`；
  重跑 `schema/*.sql` 不会搬数据，只会建出一张新的空 `zoneunit`。
- **`ZoneConfig.HostPort4<用途>` 两列已从结构里删除**（`HostPort4MainServer` / `HostPort4MainApp`）：
  归属改看 `NodeId` 之后没有任何读者。2026-12-02（Stage 5 A5）起 `05-` 的 CREATE 里就没有这两列，
  不再需要「先删列再插数据」的顺序补丁。
- **`ZoneUnit.UserDbRegexNames` / `UserIdRanges` 两列已删除**（2026-12-02，Stage 5 A2）：
  旧分片模型（正则猜库 + userId 区间表）没有读者了 —— 玩家库别名由 `UserDbRouteTable` 从原始区号
  一处推导，`userId → 单元` 由 id 前缀解出。同样直接体现在 `05-` 的 CREATE 里。
- **`ZoneConfig.UserDbAlias` 是可选列**：NULL = 按 `user_z<zoneId>` 推导；本地 18 服填 `user_z18`。
- 本机地址（心跳 / 用户位置）仍由 `msWorkspaceConfig.xml` 的 `Host` + `TCPSeverPort` 给出（`LocalEndpoint`），
  与归属解耦；客户端要连的地址来自 `nodeconfig.TcpHostPort`。

**权威结构是 `game-platform/db/schema/05-resource.schema.sql`（2026-12-02 起）**：
`game-platform` 只读写的 16 张资源库表由 `05-resource.schema.sql` 这一份 `CREATE TABLE IF NOT EXISTS` 给出；
`06-resource.schema.sql` 另加可选的 `game_unit_lease`（运行期归属/租约，见 §4.6i）；
`07-resource.schema.sql` 另加 `zone_register_counter` / `zone_register_reservation`（注册人数上限，见 §4.6k），**不再依赖**
`server/db/**` 的迁移链（那条链只作为历史参考，外部工程的结构不再影响本工程）。
`LocalResourceDbInitializer` 按相对路径顺序执行 `schema/` 下的脚本（目标库由文件名决定，脚本里没有 `USE`）
就能从空库建出全套结构 + 本地取值，
实测判据见 §5.0。真实库用例仍用独立测试库：
`platform_test_zone`（`game-platform/db/test-fixtures/95-platform_test_zone.fixture.sql`，战区目录用）、
`platform_test_config`（`game-platform/db/test-fixtures/96-platform_test_config.fixture.sql`，配置缓存用，**只含 10 列**）、
`platform_test_zone_runtime`（`game-platform/db/test-fixtures/97-platform_test_zone_runtime.fixture.sql`，
**运行期区服配置全列**
含 `UserDbAlias` / `NodeId`，另有旧库形态 `ZoneConfigLegacy` 验证缺列回落）、
`platform_test_login`（`99-platform_test_login.fixture.sql`，多环境登录/包体过滤 E2E）、
`platform_test_register`（`100-platform_test_register.fixture.sql`，注册上限/对账真实库用例）。
这些测试库都**不碰 `resource`**。

`PackageStateConfig` 的 `IsUsing` 是 `tinyint(4)`：JDBC 取字符串得到 `"1"`，
所以自有的 `PackageStateConfig.parseUsing` 把 `"1"` / `"true"` 认成 true —— **不要**改成 `Boolean.parseBoolean`
（那会让所有行都进不了缓存，且不报错）。

`ZoneUnit.ZoneDbName` 被当作 `ZoneDefinition.isolationKey`（隔离域）：不同区服库 = 不同隔离域，
`WarZonePartitionCalculator` 用它挡住「一个战区混了两个隔离域」。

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

### 5.3 历史做法：按外部迁移链建（`server/db/**`，2026-12-02 起不再推荐）

> **本节的迁移链做法已退役**：资源库结构改由 `schema/05-resource.schema.sql` 给出（§5.0），
> 外部链不再参与建库。下面这段保留作历史参考 —— 只有在「需要对照外部工程的原始结构」时才用，
> 且**不要**把按它建出来的库直接交给当前代码（缺 `NodeId` / `UserDbAlias`，多出已删除的旧列）。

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

## 7. `game-platform` 自己的表

DDL：`game-platform/db/schema/10-platform_warzone.schema.sql`（**四张表**）。实现：`game-platform/server-rpc` 的
`com.zyd.game.rpc.warzone.store.JdbcWarZoneStore`（同时实现 `WarZoneRepository` 与 `WarZoneQuery`），
SQL 之上的连接/绑定/映射/事务由 `game-platform/data-support` 的 `com.zyd.game.jdbc`（自有数据层）提供。

| 表                             | 作用                                                                           |
|--------------------------------|--------------------------------------------------------------------------------|
| `warzone_revision`             | 每个用途一行的**版本分配 + 并发串行化定位行**                                  |
| `warzone_publication`          | 每次成功发布一行（不可变：版本、摘要、生效区间、操作来源、差异、**是否强改**） |
| `warzone_publication_zone`     | 版本内每个战区包含哪些服（按 `ZoneId` 反查走索引）                             |
| `warzone_publication_resource` | 版本内每个战区涉及的合服单元                                                   |

三条实现约束（写错会静默出错，不是风格问题；`JdbcWarZoneStore` 已按这三条实现并有真实库用例）：

1. **版本号在事务内分配**：`SELECT MAX(SnapshotVersion) ... FOR UPDATE`（或独立序列表）。
   JVM 自增重启归零，会让两份不同内容自称同一版本。
2. **先判幂等、再判乐观锁**（`WarZoneRepository#append` 的契约）：当前最新版本的
   `PeriodKey + Digest` 与请求一致 → 直接返回已有版本号，**不写**；否则才比 `Revision`。
   写反了，「响应已提交但响应丢失」的重试会一直冲突。
3. **生效区间衔接只写一处**：用 `misc` 的 `EffectiveWindows`，不要在 SQL 里再算一遍。

**写用事务、读不用**（2026-11-03 用户定，与规则第八节一致）：
`append` 必须在一个事务里（定位行加锁 → 判幂等/修订号 → 写记录与成员 → 关上一版本 → 更新定位行）； **读一律不开事务** ——
版本写入后不可变，且父行与成员行是同一个事务提交的，
所以父行可见时成员行必然也可见，按 `(Purpose, SnapshotVersion)` 取成员也不会串到别的版本。
多两个往返（BEGIN/COMMIT）换不到任何一致性收益。 **游戏服（`mainserver`）里一条事务都不要开**：那里的原子性用单条 SQL
解决（见规则第八节）。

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
`RuleLookup`（`Found` / `NotScheduled` / `Missing`）。`NotScheduled` 记 `NOT_SCHEDULED`， **不进** `TickReport.alerts()`；
`Missing` 记 `NO_RULE`，过了准备截止才告警。
循环时间类（一个版本跨多期生效）走 `ALREADY_PUBLISHED`，同样不告警。

**实测踩到的一条**（2026-11-03，并发用例必现）：定位行**不能用 `INSERT IGNORE`**。
它先对已存在的行加共享锁（唯一键检查），随后 `SELECT ... FOR UPDATE` 要把同一行升级成排他锁 ——
两个并发发布会互相等对方的共享锁，MySQL 直接报 `ERROR 1213 Deadlock`。
改成「无副作用的 upsert」（`ON DUPLICATE KEY UPDATE UpdatedAtMs = UpdatedAtMs`），
一次就拿到排他锁，后来的事务在第一步排队。证据：`platform-results/2026-11-03_RPC03-store/03-*.log`。

### 7.1 `platform_config`（玩法配置的版本登记 + 内容，2026-11-20）

DDL：`game-platform/db/schema/11-platform_config.schema.sql`（建库语句在 `00-server.create-databases.sql`）。表结构与清单见
§4.6b。
实现：`game-platform/misc` 的 `com.zyd.game.misc.gameplayconfig` ——
`JdbcGameplayConfigStore`（只读，游戏服 / GM / 跨服 / 战斗服共用）与
`JdbcGameplayConfigPublisher`（写，受控发布角色用）。

四条实现约束（写错不会报错，只会让版本号与内容对不上）：

1. **版本与内容同一次事务提交**。分开提交会出现「版本已经涨了、内容还是旧的」，
   而客户端只比版本号 —— 它会认为自己是新的，**永远**不再拉内容。
2. **版本号在事务内分配**：`SELECT Version ... FOR UPDATE` 之后 +1。JVM 计数器重启归零，
   会让两份不同内容自称同一版本。
3. **先判幂等、再分配版本号**：内容摘要（`GameplayConfigDigest`）与当前版本相同就 **不写库、不涨版本号**
   。顺序写反了，「写库成功但应答丢失」的重试会把版本号一路涨上去，
   每涨一次所有客户端都要白拉一遍。
4. **空族一律拒绝**（`IllegalArgumentException`，消息里说清为什么）。发布一个空族等于把这一族清空，
   而它的表现是「线上玩法突然什么都不给」——那通常是发布脚本读错了文件。

**`INSERT IGNORE` 那个坑在这里的处置**（同 §7 末尾那条实测）：本表把「保证版本行存在」
做成**事务外的单条 upsert**（`ON DUPLICATE KEY UPDATE Version = Version`），
锁在语句结束即释放，随后的 `FOR UPDATE` 只做排他锁、不做锁升级 ——
既不会死锁，也不会像 `INSERT IGNORE` 那样把共享锁带进事务。用例
`concurrentPublishOfSameFamilyGetsDistinctVersions`（4 个线程并发发布同族）守着这条。

**校验**（真实库，2026-12-28 起默认启用）：

```powershell
mvn -B -pl misc test
```

默认由 Surefire 注入本机开发配置；显式 `-Dplatform.db.properties=<properties>` 可覆盖。它会自己建测试库 `platform_test_gameplayconfig`（执行的就是 `db/schema/11-platform_config.schema.sql`，
`USE` 换成测试库），**不会**碰生产库。判据：`JdbcGameplayConfigStoreTest` 7 条 +
`GameplayConfigDigestDiffTest` 7 条全绿（2026-11-20 实测 `OK (14 tests)`）。

**`-Dplatform.db.properties` 指向哪个库，取决于模块怎么用那个 URL**（2026-11-27 实测踩到）：

- **自己换库名**的用例（`mainserver` 的物品表、`misc` 的玩法配置、`server-rpc` 的测试库）
  只要账号能建库，URL 指向哪个库都行 —— 它们会把库名换成 `platform_test_*` 再执行建表脚本；
- **原样使用**的用例（`server-rpc` 的 `TestDatabases.platform()`：战区的 `warzone_rule*` /
  `warzone_publication*`）**必须让 URL 直接指向 `platform_warzone`**（2026-12-10 起这条要求已由
  自动换库名消化，见下）。指向 `platform_config` 时的
  报错是「Table 'platform_config.warzone_rule' doesn't exist」，看起来像「没建表」，
  实际是 properties 文件拿错了。

**2026-12-10 起：`server-rpc` 的这条要求取消了，一个配置来源就够**。四条改动：

1. **可以读现成的配置文件**：`-Dplatform.db.config=<application.yml>` 直接吃 `gm` 的那份配置
   （`gm/src/main/resources/application.yml`，部署目录里是 `conf/application.yml`），从中取
   `gm.audit.jdbc.*` / `gm.params.jdbc.*` / `gm.config-tables.jdbc.*` 的 `url/username/password`， **把库名换成
   `platform_warzone`** —— 因为那份配置写的是 `platform_gm`，而服务器地址与账号是同一套。
   支持 `${ENV:默认值}` 占位符；源码树里 `gm.version: @project.version@` 这种 Maven 过滤标记会先被加引号
   （否则 YAML 解析直接抛 `found character '@'`）。配置里 `driver` 留空时落成
   `org.mariadb.jdbc.Driver`（起子进程的用例要把这份 properties 抄给子进程，子进程对空 driver
   的默认值是仓库不带的 MySQL 驱动，会报「JDBC 驱动不在 classpath」）；
2. `TestDatabases.platform()` 在**没有**显式给 `-Dwarzone.db.properties` 时，会把 URL 的库名换成
   `platform_warzone`（`withDatabase`）—— 于是 `%TEMP%\platform.db.properties` 既能喂
   `mainserver` / `misc`（它们自己换库名），也能喂 `server-rpc`。显式给了专用属性时仍原样使用（老脚本不变）；
3. **表结构自动补齐**（`ensureWarzoneSchema`）：四张关键表（`warzone_rule` / `warzone_publication` /
   `cross_placement_revision` / `cross_shard_lease`）缺任意一张就建库并执行
   `db/schema/10-platform_warzone.schema.sql`（幂等 DDL，含 `PREPARE` 补列块）。
   原因：真库是逐步加表的，库早就建过但缺新加的 `cross_*` 表时报的是「Table 'cross_shard_lease'
   doesn't exist」，看起来像代码写错 —— 2026-12-10 实测踩到，15 条新用例全红在缺表上；
4. **库名防呆**：缺表且目标库名既不含 `warzone` 也不含 `test` 时**抛错并指名 URL**，
   而不是默默去 `user_z18` 这类库里建 `cross_*` 表。这同时把 2026-11-30 那个真实事故
   （专用属性误指 `platform_config`）从「23 条各自报 doesn't exist」变成**一条指名问题的错误**。

三级优先级（前面的赢了就用它）：`-Dwarzone.db.properties`（原样）→ `-Dplatform.db.properties`
（换库名）→ `-Dplatform.db.config`（读现成 YAML，换库名）。

> **口径更新（2026-12-28）**：默认构建由 Surefire 注入 `platform.db.properties`（指向
> `gm/gm-db.properties`），不再是“都不给 = 跳过”；缺配置 / 驱动 / 连库直接失败。战区测试库
> 统一换成隔离库 `platform_test_warzone`（自动补表），不再写业务库 `platform_warzone`。

实测（2026-12-10）：

```powershell
# 完全不给 properties，直接吃仓库里现成的 gm 配置（IDE / 部署机最省事的一种）
mvn -o -pl server-rpc clean install "-Dplatform.db.config=$PWD\gm\src\main\resources\application.yml"
#  → 253 条全绿、0 skipped（含 15 条承载/租约真库用例、TestDatabasesTest 5 条、起真进程的用例）

# 单份 properties（指向 platform_config）也一样
mvn -o -pl server-rpc clean install -Dplatform.db.properties=%TEMP%\platform.db.properties
#  → 247 条全绿、0 skipped（当时还没有 TestDatabasesTest）
```

另一个方向也验过：把 URL 指到一个**空库**（`platform_test_warzone_auto`，先 `DROP DATABASE`）→
自动建库 + 建 12 张表（含 `RangeConfig` / `SourceRuleNote` 两列）后 34 条全绿；
1:1 敏感性：去掉库名改写 → 三个真库类在 `@BeforeClass` 全红。

**开关仍在：`-Dwarzone.db.properties`（2026-11-30 引入）保留为可选覆盖**（未设时回退到
`platform.db.properties`）。原因见上：同一个属性名曾被两个模块按**不同库**使用，
现在这个矛盾由「自动换库名 + 自动补表」消化掉了，专用属性只用于「我想精确指定另一个库」。

**2026-12-10 起推荐：直接读现成的配置文件**（IDE / 部署机都不必再维护 properties）：

```powershell
mvn -o install -Preal-db-tests `
  -Dplatform.db.config=$PWD\gm\src\main\resources\application.yml `
  -Dgm.db.properties=%TEMP%\gm-db.properties
```

`gm` 自己的真实库用例仍走 `-Dgm.db.properties`（它连 `platform_gm`，与 `platform_warzone` 不是同一件事），
其中 `JdbcAuditStoreTest` / `JdbcGmItemCommandStoreTest` 认 `-Dgm.db.properties`，
而 `GmParamPublishDbTest` / `GmConfigTableSnapshotDbTest` 仍只认 `-Dplatform.db.properties`
（2026-12-10 实测：只给 `-Dplatform.db.config` 时它们 9 条被跳过 —— 不是失败，是没拿到连接）。
想一条命令把 gm 的真库用例也带上，就同时给两个键：

```powershell
mvn -o install -Preal-db-tests `
  -Dplatform.db.config=$PWD\gm\src\main\resources\application.yml `
  -Dplatform.db.properties=%TEMP%\platform.db.properties `
  -Dgm.db.properties=%TEMP%\gm-db.properties
```

`-Dwarzone.db.properties` / `-Dplatform.db.properties` 两种写法仍然可用：前者表示「战区库放在另一台
服务器 / 另一个账号」，后者是「已有脚本只传一个键」。

**另一种做法：一个库装全部 schema，properties 指向同一个库**（2026-12-09 实测）。
适合「只想一条命令跑完全部真库用例、又不想维护三份文件」的验证场景（不要用于生产）：

```powershell
# 建一个空库，然后按文件名顺序应用 schema（00 只建库，单独执行；其余都落到这个库）
#   05-resource → 06-resource → 10-platform_warzone → 11-platform_config
#   → 13-platform_gm → 14-platform_pay → 20-user_z → 92-resource.local-overlay
# 实测：7 个脚本退出码全 0，得到 42 张表；warzone_rule* / config_snapshot / cross_shard_lease 都在。
# 跑全量（未给 warzone.db.properties 时 server-rpc 回退到 platform.db.properties，所以一个键就够）：
mvn -o clean install -Preal-db-tests `
  -Dplatform.db.properties=%TEMP%\verifyall.db.properties `
  -Dgm.db.properties=%TEMP%\verifyall.db.properties
```

实测（2026-12-09）：全量 **3443 条用例**，`server-rpc` 232 条全绿、`mainserver` 1025 条全绿；
只给 `-Dplatform.db.properties` 时 `gm` 有 **11 条审计用例被跳过**（`JdbcAuditStoreTest` 认
`gm.db.properties`），补上 `-Dgm.db.properties` 后单独跑 `-pl gm` 是 **200 条 / 0 跳过**。
留底 `platform-results/2026-12-09_config-snapshot-db-verify/`。

**两条代价**（都实测过）：

- **warzone 真库用例会写行、不幂等**：`JdbcPlacementStoreTest` 断言「第一条 placement 的 Version 是 1」，
  在同一个库上第二次跑会读到残留（实测 `expected:<1> but was:<7>`）。合并库只用于一次性验证，
  重跑前先重建库；
- 合并库只有一套 `lower_case_table_names` 与库级 collation，「分库部署」本身（每个库各自的
  collation）测不出来 —— 生产前仍要用三份 properties 各指各的库跑一次。

> **历史记录（2026-12-28 已失效）**：以下“`-Preal-db-tests` 不能省 / 缺省跳过”为旧口径记录。
> 现行口径见 §5.5：`misc` 的 MariaDB Connector/J 默认进入测试作用域，默认 `mvn test` 直接连
> 本机真库，缺配置 / 驱动直接失败。

**`-Preal-db-tests` 不能省**（2026-11-30 实测，历史）：`misc` 的 `pom.xml` 把 JDBC 驱动放在该 profile 的
测试作用域里（MySQL Connector/J 是 GPL-2.0，不能进默认依赖）。省掉它时 `misc` 是 **268 条 / 6 skipped**，加上才是 **291 条 /
0 skipped** —— 差的 23 条正是真库断言，
而「跳过」在报告里看着和「通过」几乎一样。

实测（2026-11-30，一条命令）：`server-rpc` 由「207 条 / 23 errors」变为 **207 条 / 0 失败 / 0 跳过**
（此前 `WarZonePublishRoleTest` 与 `JdbcWarZoneStoreTest` 各自读旧属性，一个被静默跳过、
一个连错库），全量 17/17 `BUILD SUCCESS`。 **这属于「跳过看起来像通过」的典型形态**：真库断言一条没跑，报告却是绿的。

**游戏服侧怎么接**（2026-11-20；2026-11-30 移到活动模块 `module.activity.config`）：
`mainserver` 的 `GameplayConfigCache` 只缓存<b>每族的当前版本</b>
（内容按需按版本号读库），随 `reload_config` 与 30 秒周期一起刷新；GM `config_version` 可查。
启用方式是 `-Dcom.zyd.game.gameplayConfig.dbProperties=<仓库外的 properties>`（**不设 = 不启用**，
`reload_config` / `config_version` 会明确写 `disabled`）。键名与校验见 `GameplayConfigDb`
（配了就必须生效：缺键/拼错一律启动期失败）。

### 7.2 `platform_config` 的运营参数两张表（2026-11-27；2026-12-10 起由 `app_config` 取代）

> **状态（2026-12-10）**：本节描述的旧表 `config_param` / `config_override` 已定退出，
> 通用配置改由 `app_config`（ENV / BIZ）承载，列与写者见 **§4.6j**，分层边界见
> `docs/reference/config-strategy.md` §9.3。下面的记录保留为历史。

DDL：`game-platform/db/schema/11-platform_config.schema.sql` 末尾（表结构与四条硬规则见 §4.6e）。
状态说明，避免下一个人误以为已经能用：

- **已做**：
    - DDL（本机 MySQL 5.7.44 连跑两遍退出码 0，幂等）+ 本文件与 `docs/reference/config-strategy.md` §9 的口径对齐；
    - **导出侧写 base**：`config-export` 的 `ParamPublishMain` 生成只写 `config_param` 的增量 SQL，
      并报告被 GM 覆盖遮蔽的键（`docs/reference/config-strategy.md` §10 有用法、实测与三条边界）；
    - **读取侧**（2026-11-27）：`misc` 的 `com.zyd.game.misc.configparam` ——
      `ConfigParamStore`（只读）+ `JdbcConfigParamStore`（两条查询：本环境全部 base、本环境
      `IsActive=1` 且未到期的覆盖）+ `ConfigParamMerger`（`override ?? base` 合并，纯函数）。 **16 条用例**（合并规则 7 + 真库
      9，真库实测 2026-11-27 全绿）。
      四条规则：覆盖优先、到期即失效（判据 `ExpireAtMs > now`，不看 `IsActive`）、
      只有覆盖没有 base 的键也保留（GM 的动作必须立刻生效）、同一键两条生效覆盖直接抛。
- **未做**：任何真正的消费方 —— 游戏服还没读这些参数。
- **已完成（2026-11-27）**：GM 侧的读写接口 —— `game-platform/gm` 的 `com.zyd.game.gm.configparam`
  （`GET /api/gm/config-params` 要 `GM_VIEWER`；`PUT` / `DELETE` 要 `GM_OPERATOR`），
  写要过 `gm.params.hotfix-keys` 白名单、到期时刻默认 24 小时且上限 30 天、撤销不看白名单且不删行。 **默认关闭**（
  `gm.params.enabled=false`，关着时接口 404）。用例 18 条（服务层 11 + 控制器 7），
  另加 `GmApplicationTest` 2 条（关闭时 404、只读角色不能 PUT/DELETE）。
  界面：GM 管理端第 5 个页面「运营参数」。
  写侧实现在 `misc` 的 `configparam.publish`（`ConfigParamOverrideWriter`，7 条真库用例）。
- **游戏服侧已接（2026-11-27；2026-11-30 移到活动模块）**：`mainserver` 的
  `com.zyd.game.gameserver.module.activity.config` 新增
  `GameParamDb`（连接配置，`-Dcom.zyd.game.params.dbProperties`，**默认不启用**、配了就必须生效、
  显式加载 `driver` 并指名类名）/ `GameParams`（不可变快照 + 类型化取值）/ `GameParamCache`
  （启动加载 + 30 秒周期刷新 + **失败保留旧快照** + 状态串）。挂进 `ActivityConfigCaches`：
  `print_info` 多了 `activityConfig: gameplayConfig[...] params[env=… keys=N rounds=… failures=…]` 一行，
  `reload_config` 的应答里带上活动配置的刷新摘要。 **20 条用例**（`GameParamsTest` 8 + `GameParamCacheTest` 4 +
  `GameParamDbTest` 8）。
  两次 1:1 敏感性：失败时清空快照 → `failedReloadKeepsThePreviousSnapshot` 红；
  类型不对静默退回默认值 → `badNumberIsLoud` 红。
  真库探针实测：`status=env=dev keys=2 rounds=1 failures=0`、`openCost=200`、`enabled=true`、
  缺失键走默认值 42；再插一条 GM 覆盖（180）后重跑 → `openCost=180`（`override ?? base` 生效）。
- **仍未做**：还没有任何**业务决策**读这些参数（现在只有 `reload_config` 状态与运维排查在用）。
  下一个真实消费点需要一个产品决定（例如「GM 每日发放上限」或「物品写缓存刷库间隔」）。

## 8. 改表流程

1. **建表 SQL**：改 `game-platform/db/schema/` 下对应文件（幂等 DDL）；退役脚本移到 `game-platform/db/history/<日期>/`；
2. **本文件**：同步 §4 的清单（表、用途、谁在用、出处）与 §6 的边界；
3. 若涉及 `game-platform` 自己的表：同时给 `WarZoneRepository` 实现与用例；
4. 校验：§5.4 的两条 SQL 必须给出预期行数。