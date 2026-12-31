# resource 库表（`05/06/07-resource.schema.sql`）

> **来源（2026-12-29 重组）**：原 `docs/reference/database-schema.md` §4.6h（`zone_user_seq`）、§4.6i（`game_unit_lease`）、§4.6k（注册人数上限）、§4.7（只读表）；正文原样迁移，小节号沿用原文；§4.6q 为同日按 DDL 补入的其余 5 张表。
> 入口见 `docs/reference/database-schema.md`；外部业务库表见 `docs/reference/database/external-tables.md`。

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

- **游戏服数据面（`mainserver`）**：目前没有租约行的单元仍按 `ZoneUnit.NodeId` 静态归属处理
  （`ACTIVE` / `epoch=1` / 无租约，`DbPlacementLeaseReader` + `LeaseAwarePlacementSource`），
  表不存在时也回落并打一条 INFO；这类静态回落（含 `UNKNOWN→放行`）将在 M3 收口为 fail-closed
  （守门 §2.2 第 8 项）；其它读失败保留上一份快照并计数；
- **登录网关（`loginserver`）不回落**：M2 起启动期要求 `game_unit_lease` 与 `control_plane_unit_route`
  都存在、有行且 `RouteVersion > 0`，否则启动失败；读取走 `JdbcControlPlaneRouteStore` 的合并快照，
  缺行/超 TTL/`Held=1`/`State != ACTIVE` 一律 fail-closed，不回退静态目录；
- **读口**：游戏服侧 `gameserver/zone/placement/DbPlacementLeaseReader`（资源库现有连接，不新建池）；
  登录网关侧 `loginserver/zone/JdbcControlPlaneRouteStore`；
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

### 4.6q resource 库其余表（`redissource` / `redisresourceconf` / `idgenerator` / `idgeneratorw` / `zonemergerecord`；2026-12-29 补入清单）

> 按 `db/schema/05-resource.schema.sql` 的表注释补入；此前只在 `db/README.md`、`docs/reference/redis-deployment-guide.md` 等处零散提及。

| 表 | 用途 |
|---|---|
| `redissource` | Redis 节点目录（`AliasName` / `Urls` 单实例 `host:port` 或 `host:port/db`，当前不支持多地址 / `IsUsing`）；按用途命名：session / counter / cache / rank / map / battle |
| `redisresourceconf` | Redis 配置（可用节点类型 + 连接池参数）：`ConfType` / `ConfScopes` / `AppScopes` / `ConfKey` / `ConfValue` / `Description` |
| `idgenerator` | 单段发号器（`Name` / `InitId` / `MaxId` / `Step` / `NextId`） |
| `idgeneratorw` | 加权多段发号器（同 `idgenerator`，另有 `Weight`） |
| `zonemergerecord` | 合服记录（按 `RecordDateTime` 升序应用）：`TaskIdentifier` / `FromZoneRIds` / `ToZoneRId` / `FromZoneIds` / `ToZoneIds` / `EnableActivity`（活动是否沿用老区开服时间） |

### 4.6r 控制面版本化路由快照 `control_plane_unit_route`（2026-12-30 加，M2 终态）

> DDL 在 `db/schema/06-resource.schema.sql`；与 `game_unit_lease` 由控制面在同一事务维护。
> 登录网关启动期要求两表存在、有行且 `RouteVersion > 0`，缺任何一项启动失败（不存在静态目录回落）。

| 列 | 含义 |
|---|---|
| `ZoneUnitId` | 合服单元 id（与 `game_unit_lease.ZoneUnitId` 一对一） |
| `ReleaseGroup` | 目标进程组（发布组）名 |
| `PeerHostPort` | owner 节点互调地址（与 `nodeconfig.PeerHostPort` 一致，控制面按目标 owner 读取写入） |
| `MinClientAsset` | 最低客户端外壳 build（必填，按 buildId 字典序比较） |
| `MinClientVersion` | 最低客户端版本（语义化版本；空串 = 不限制版本） |
| `Held` | HOLD 快速拒绝标记（登录/网关直接返回 `SERVICE_HELD`，不改变租约归属） |
| `RouteVersion` | 路由版本：每次归属/门槛/状态变化 +1 |
| `TtlMs` | 路由快照有效期（毫秒；默认 180000，登录网关要求的最终口径为 ≥ 3× 目录刷新间隔） |
| `UpdatedAtMs` | 最后一次更新时刻 |

`game_unit_lease` 的 `OwnerNodeId / OwnerEpoch / State` 是所有权与状态的唯一权威；登录网关读取
`game_unit_lease LEFT JOIN control_plane_unit_route` 的合并快照（`JdbcControlPlaneRouteStore`），
快照超 `TtlMs` / `Held=1` / `State != ACTIVE` 一律 fail-closed，不回落 `ZoneUnit.NodeId` 静态目录。