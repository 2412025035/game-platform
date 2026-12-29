# platform_warzone 库表（`10-platform_warzone.schema.sql`）

> **来源（2026-12-29 重组）**：原 `docs/reference/database-schema.md` §4.6、§4.6c（承载分片表）、§7；正文原样迁移，小节号沿用原文。
> 入口见 `docs/reference/database-schema.md`。DDL 唯一出处：`db/schema/10-platform_warzone.schema.sql`。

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

## 7. `game-platform` 自己的表（platform_warzone：发布记录与写约束）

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
