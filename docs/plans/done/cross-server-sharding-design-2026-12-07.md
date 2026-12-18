# 独立跨服服务器与两层自动分片架构设计（2026-12-07）

> **定位**：本方案是 `game-platform` 跨服集群的权威架构设计文档兼**AI / 开发者可执行实施蓝图**。
> **状态**：设计定稿（2026-12-07 全部核心决策已拍板），按 §10 分阶段（P1 → P4）逐步实施。
> **实施进度**：P1 已完成（2026-12-07，`game-platform/misc`：`ZoneRangeGrouped` /
> `SingletonGlobal` / `warzone.placement` 纯计算层 + 31 条用例 + 5 次 1:1 敏感性验证）。
> P2 已完成（2026-12-07，控制面 6 张表 + 协议 2 个 service + 4 个 JDBC 存储 + 发布/租约/巡检编排
> + 17 条用例 + 3 次 1:1 敏感性验证；见 §10 P2 的状态块）。
> P3 已完成（2026-12-07，新建 `game-platform/crossserver`：多期共存、入站硬校验、租约自我 Fence、
> 回源三通道端口 + 32 条用例 + 3 次 1:1 敏感性验证；补齐控制面 gRPC 客户端）。
> P4 已完成基础设施六项（2026-12-08/10：发行打包 + 游戏服多路网关 + 回源入站通道 A/B +
> **跨服侧回源三通道（`PeerGameServerGateway`）** + GM 工作台（REST + `gm-web` 页面）+
> 承载/租约真实库契约）；四条核心场景的多 JVM 自动化验收已于 2026-12-11 全部跑通并纳入回归（见 §10 P4、§11）。
> 完整生产拓扑与跨机网络部署不属于本轮自动化验收范围。
> **适用范围**：`game-platform/misc`、`game-platform/db/schema`、`game-platform/proto`、`game-platform/server-rpc`、新建 `game-platform/crossserver`、`game-platform/mainserver`、`game-platform/gm`、`game-platform/gm-web`。

---

## 0. 已拍板的核心决策（执行时不得擅自推翻）

| # | 决策项 | 定案结论 | 理由与失效边界 |
|---|---|---|---|
| 1 | **进程形态** | **独立跨服进程**（新建模块 `game-platform/crossserver`），**不嵌入 `mainserver`** | 彻底隔离故障爆炸半径、发布/维护窗口、资源画像与外网安全边界；一台跨服进程只对内网暴露 gRPC，不对接玩家外网会话 |
| 2 | **两层分片架构** | **外层：物理承载分片（`Placement`）** + **内层：承载服内逻辑战区划分（`WarZone`）** | 物理承载决定「哪台跨服进程扛数据」，逻辑战区决定「哪些服一起玩」；同一物理节点可同时承载多个 `purpose` 且各自切分独立 |
| 3 | **物理承载分配** | **默认无感全自动分片**（按 `nodePool` 自动铺排），同时**允许调整分配规则**、**允许显式指定某些节点承载**（含全服唯一权威核心服） | 常规活动免运维手工编排；特殊场景（全服唯一核心服、大 R 独享组）通过 `pinOverrides` 精准指定 |
| 4 | **逻辑战区调整** | 由 **GM 工作台**按规则生成预览、支持局部微调、比对 `WarZoneDiff` 后审批发布 | 保持现有 `WarZonePublicationService` 预览/发布统一入口，杜绝旁路手改库 |
| 5 | **扩缩容与切换时机** | **日常扩缩容与规则调整默认仅对下一期生效**（零数据迁移）；**期内仅在节点故障或显式手工切主时迁移** | 避免运行中频繁搬迁状态导致抖动与一致性复杂度爆炸 |
| 6 | **核心服与分片高可用** | **冷备/温备节点由控制面租约过期后自动接管**，同时提供**手工优雅切主（`switchover`）**与**手工应急强切（`failover --force`）** | 兼顾无人值守自愈与运维计划内零丢数维护；靠 `ownerEpoch` 租约代次防脑裂 |
| 7 | **跨服 → 游戏服通信** | **能用邮件尽量用邮件**（默认异步发奖）；**实时强交互（如跨服砍价）走 RPC 入队到目标用户的 Actor 即时执行**；UI 同步走可丢推流通知 | 坚守「跨服绝不直写 `user_item` 与玩家分片库 `user_z*`」红线；实时场景即时反馈，断线可无缝降级邮件 |
| 8 | **跨服 SQL 事务边界** | **高频玩家交互路径严禁显式事务**（走 `SNAPSHOT` / `APPEND-ONLY` / 单条原子 SQL）；**低频控制面与分片修改/切主/期次归档操作允许受控显式事务**（`Jdbc.inTransaction`） | 保障高频路径无长行锁与连接池排队；保障低频元信息/租约/分片变更具备多表原子性 |

---

## 1. 现状盘点与目标差距

### 1.1 `game-platform` 已有可直接复用的基础

| 模块 | 已有能力 | 在本架构中的角色 |
|---|---|---|
| `game-platform/misc` | `ZoneDirectorySnapshot`、`WarZoneRule`（`ExplicitList` / `OpenTimeGrouped`）、`WarZoneSnapshot`、`WarZoneDigest`、`WarZoneDiff`、`PeriodicPublisher`、`WarZoneNodeCache`、`WarZoneSync`、`misc.storage`（`IMMEDIATE` / `SNAPSHOT` / `APPEND-ONLY` / `DurabilityBarrier`）、`misc.id.LocalIdGenerator`、`misc.mail` | 扩展逻辑战区规则 + 新增承载分片纯计算层 + 跨服内存存储框架 |
| `game-platform/server-rpc` | `peer.proto`（方向无关通用互调信封 `Call(operation, context, payload)`）、`warzone.proto`、`PeerCallServer` / `PeerCallClient`、`@PeerContract` / `CrossServerContracts`、`WarZonePublishRole` / `WarZonePublishProcess`、`JdbcWarZoneStore` / `JdbcWarZoneRuleSource` / `JdbcZoneDirectorySource`、`RequestIdDedup` | 扩展控制面查询/发布/租约 RPC；所有跨进程业务互调全部复用 `peer.proto` |
| `game-platform/actor-virtual` | `ActorTypeEntry`、`ActorKey`、`ActorLane`、`ActorScope`、lane 窗口与热点类型 `cap` | 跨服节点内按逻辑战区（或细粒度子键）无锁串行执行 |
| `game-platform/data-support` | `Jdbc`（含 `inTransaction` 回调）、`HikariPools`、`DriverPreflight`、Redis 客户端 | 控制面事务写 + 跨服共享业务库无事务读写 |
| `game-platform/mainserver` | `WarZoneGameModule`、`CrossServerGateway`、`PeerService`、`UserSerialDispatch`、`UserItemService`、`MailboxService` | 升级为多 `purpose` × 多节点路由网关；承接通道 A（收邮件）与通道 B（RPC 入用户 Actor） |
| `game-platform/gm` & `gm-web` | Spring Boot 4.2 API + Vue 3 前端、操作员认证、`gm_audit_log`、配置参数/邮件管理 | 新增 `gm.warzone` 控制面工作台（规则生成/微调/预览/发布/切主） |

### 1.2 当前缺口（本次要补齐的 5 块）

1. **承载分片模型与计算层**：现有 `WarZoneSnapshot` 只有逻辑分组，缺少 `PlacementPolicy`、`PlacementSnapshot`、`CrossNodeDirectory` 与 `ShardPlacementCalculator`。
2. **控制面租约与故障切换**：缺少 `cross_node_registry` / `cross_shard_lease` 表及租约续期、超时自动接管、手工切主机制。
3. **多 `purpose` × 多期共存的独立跨服宿主**：现有 `server-rpc` 中的 `CrossServerProcess` 仅支持「单进程单 `purpose` + 启动参数钉死单个 `pinnedVersion`」，无法满足一台跨服进程同时承载 A/B 多个活动且不停机换期。
4. **游戏服侧自动分片路由网关**：现有 `CrossServerGateway` 仅连单个静态 `host:port` 与单个 `purpose`，需升级为多 `purpose` × 多节点本地 O(1) 路由网关 `CrossServerRouterGateway`。
5. **跨服回源三通道 & GM 战区工作台**：缺少跨服回源 `mainserver` 的统一抽象（邮件 / RPC 入用户 Actor / 推流），以及 GM 侧战区规则编排与切主页面。

---

## 2. 总体架构与四级包含不变量

### 2.1 三层正交模型与四级包含树

```text
NodeEndpoint (物理地址 host:port + generation；换机改地址不触发战区与分片重算)
      ▲  (1:1 绑定)
CrossNode / nodeId (逻辑承载槽位，如 cross-core-1 / cross-1 / cross-2)      ◀── 外层：物理承载分片
      │  (1:N，按 purpose 独立分配；最小原子单位为完整 LogicalWarZone)
LogicalWarZone (逻辑战区 groupIndex，如 1~10服、11~20服)                    ◀── 内层：承载服内逻辑划分
      │  (1:N，不可拆散合服单元)
ZoneResource (合服单元 resourceId)
      │  (1:N)
Zone (逻辑区服 zoneId)
```

### 2.2 五条硬不变量（发布期与运行期强制断言，违背即拒绝）

1. **合服单元不拆散（`MERGE_UNIT_SPLIT`）**：同一 `resourceId` 下的全部 `zoneId` 必须落在同一 `groupIndex`（已有）。
2. **逻辑战区不拆散（`GROUP_PLACEMENT_SPLIT`）**：同一 `(purpose, snapshotVersion, groupIndex)` 必须完整落在同一 `ownerNodeId` 上，绝不允许拆给两台跨服进程。
3. **节点能力匹配（`CAPABILITY_MISMATCH`）**：被指派的 `ownerNodeId` 必须在注册能力清单中声明支持该 `purpose`。
4. **单所有者与代次单调（`SINGLE_OWNER_EPOCH`）**：任意时刻每个 `(purpose, snapshotVersion, groupIndex)` 最多只有一个有效 `ownerNodeId`，切换所有者时 `ownerEpoch` 严格单调递增（`newEpoch = oldEpoch + 1`）。
5. **地址与身份解耦**：`NodeEndpoint(host, port, generation)` 不进入 `WarZoneSnapshot` 和 `PlacementSnapshot` 的 `digest` 计算。

### 2.3 系统拓扑

```text
                       ┌──────────────────────────────────────────────────┐
                       │             控制面 (Control Plane)                │
                       │   WarZonePublishProcess + Placement & Lease Mgr  │
                       │   - 逻辑战区发布: WarZoneRule -> WarZoneSnapshot  │
                       │   - 承载分片发布: PlacementPolicy -> Placement    │
                       │   - 节点注册表 & 租约巡检 (自动接管 / 手工切主)    │
                       │   - 存储: platform_warzone (低频，可用受控事务)    │
                       └───────────┬──────────────────────────┬───────────┘
                     定时拉取(Pull) │                          │ 心跳 / 拉取 / 租约续期
                                   ▼                          ▼
┌────────────────────────────────────────────┐   ┌──────────────────────────────────────────┐
│            mainserver 集群 (玩家入口)        │   │       game-platform/crossserver 独立集群       │
│                                            │   │                                          │
│  CrossServerRouterGateway                  │   │  ┌────────────────────────────────────┐  │
│   本地 O(1) 路由:                           │   │  │ [cross-core-1] 权威核心服 (主)      │  │
│   (purpose, now/ver, zoneId)               │   │  │  - global_core (group 0, epoch=E)  │  │
│    -> groupIndex -> ownerNodeId -> host:pt │   │  ├────────────────────────────────────┤  │
│                                            │   │  │ [cross-core-2] 权威核心服 (温备)    │  │
│                   peer.proto (gRPC)        │   │  │  - role=STANDBY，租约超时自动接管   │  │
│   正向请求 ────────────────────────────────┼──►│  └────────────────────────────────────┘  │
│                                            │   │                                          │
│   PeerService                              │   │  ┌────────────────────────────────────┐  │
│   ◄─ 通道A: mail.deliver (落 user_z*.mail) ┼───┤  │ [cross-1] 普通分片承载服            │  │
│   ◄─ 通道B: user.action (入 UserActor)     ┼───┤  │  - activity_a: g0(1~10)..g9(91~100)│  │
│   ◄─ 通道C: peer.notify (可丢推流)          ┼───┤  │  - activity_b: g0(1~5)..g9(46~50)  │  │
│                                            │   │  ├────────────────────────────────────┤  │
└────────────────────────────────────────────┘   │  │ [cross-2] 普通分片承载服            │  │
                                                 │  │  - activity_a: g10(101~110)..g19   │  │
                                                 │  │  - activity_b: g10(51~55)..g19     │  │
                                                 │  └────────────────────────────────────┘  │
                                                 └──────────────────────────────────────────┘
```

---

## 3. 两层分片模型与数据契约（`game-platform/misc`）

### 3.1 内层：扩展 `WarZoneRule`（逻辑战区规则）

在 `com.zyd.game.misc.warzone.WarZoneRule`（保持 `sealed interface`）中新增两种规则：

1. **`ZoneRangeGrouped`**（按区服区间/步长分组）：
   - 字段：`purpose`、`periodKey`、`ruleVersion`、`List<ZoneIdRange> ranges`（或 `int rangeSize`）、`int minOpenDays`、`Set<ZoneStatus> includedStatuses`。
   - 校验：同一合服单元跨 `ZoneIdRange` 边界时直接报 `MERGE_UNIT_SPLIT`，禁止静默切开。
2. **`SingletonGlobal`**（全服唯一逻辑域）：
   - 字段：`purpose`、`periodKey`、`ruleVersion`、`Set<ZoneStatus> includedStatuses`、`boolean allowEmptyDirectory`。
   - 计算结果：所有符合条件的服归入唯一 `groupIndex = 0`（全服权威核心服的基础）。
3. **保留既有规则**：`ExplicitList`（GM 手排 / 基于规则微调后的最终固化形态）、`OpenTimeGrouped`（按开服时间与组大小自动分）。

### 3.2 外层：新增 `com.zyd.game.misc.warzone.placement` 包

所有类型均为不可变 `record` + 纯计算，**不读系统时钟、不持有 DB/RPC 连接**：

```java
package com.zyd.game.misc.warzone.placement;

/** 跨服节点角色：PRIMARY 参与常规自动分片；STANDBY 仅用于故障接管或手工切主。 */
public enum CrossNodeRole { PRIMARY, STANDBY }

public enum CrossNodeStatus { UP, DRAINING, DOWN }

/** 跨服物理节点注册快照（用于承载计算与寻址）。 */
public record CrossNodeInfo(
    String nodeId,
    CrossNodeRole role,
    CrossNodeStatus status,
    Set<String> nodePools,          // 如 ["default"] / ["core"]
    Set<String> enabledPurposes,    // 该进程已启用的业务 purpose 集合
    int weight,                     // 自动均衡权重，必须 > 0
    String host,
    int port,
    long generation                 // 进程每次重启单调递增
) {}

/** 自动承载策略。 */
public enum AutoPlacementStrategy {
    /** 连续打包：按 groupIndex 顺序往池内节点装填，满 maxZonesPerNode（或 maxGroupsPerNode）顺延下一台。 */
    CONTIGUOUS_PACK,
    /** 按节点权重自动均衡分配（优先把逻辑战区均摊给池内健康 PRIMARY 节点）。 */
    WEIGHTED_BALANCE
}

/**
 * 显式指定覆盖（可选）：在默认全自动基础上，允许运维/GM 把指定范围固定到某台节点。
 * 优先级高于自动分配。
 */
public sealed interface PinOverride {
    String targetNodeId();
    /** 全部逻辑战区固定到指定节点（典型：全服唯一权威核心服）。 */
    record AllGroups(String targetNodeId) implements PinOverride {}
    /** 指定逻辑战区号固定到指定节点（典型：大 R 战区独享）。 */
    record SpecificGroup(int groupIndex, String targetNodeId) implements PinOverride {}
    /** 指定区服区间固定到指定节点（典型：1~100服 -> cross-1；跨越逻辑战区边界时报错 GROUP_PLACEMENT_SPLIT）。 */
    record ZoneRange(int minZoneId, int maxZoneId, String targetNodeId) implements PinOverride {}
}

/** 每个 purpose 一份的承载分片策略。 */
public record PlacementPolicy(
    String purpose,
    long policyVersion,
    String nodePool,                          // 默认 "default"
    String standbyPool,                       // 可选；空串表示在同 nodePool 的 STANDBY/轻载 PRIMARY 中选备
    AutoPlacementStrategy autoStrategy,
    int maxZonesPerNode,                      // >0 时按区服数封顶打包（例：A=100，B=50）；0 表示不按区服数封顶
    int maxGroupsPerNode,                     // >0 时按逻辑战区数封顶打包；0 表示不限制
    boolean stickyToPreviousPeriod,           // 自动模式下是否优先粘住上期归属（减少缓存冷启动）
    List<PinOverride> pinOverrides            // 可为空；为空即 100% 无感自动分片
) {}

/** 单个逻辑战区的承载归属。 */
public record GroupPlacement(int groupIndex, String ownerNodeId, long ownerEpoch) {}

/** 已发布的不可变承载分配快照（与 WarZoneSnapshot 绑定）。 */
public record PlacementSnapshot(
    String purpose,
    long snapshotVersion,
    long placementVersion,          // 同一 snapshotVersion 下扩缩/切主递增
    long policyVersion,
    List<GroupPlacement> placements,// 按 groupIndex 升序、不可变
    String digest                   // 不含 host/port/generation
) {}
```

### 3.3 `ShardPlacementCalculator` 计算流程与校验码

计算输入：`(WarZoneSnapshot warZoneSnapshot, PlacementPolicy policy, List<CrossNodeInfo> nodes, Optional<PlacementSnapshot> previousPlacement)`。

执行步骤：
1. **筛选候选节点**：从 `nodes` 中筛出 `status == UP` 且 `nodePools.contains(policy.nodePool())` 且 `enabledPurposes.contains(policy.purpose())` 的 `PRIMARY` 节点，按 `nodeId` 字典序固定排序（保证确定性）。
2. **先应用 `pinOverrides`**（显式指定优先）：
   - 对 `ZoneRange(min, max, targetNodeId)`：检查每个 `WarZone` 的 `zoneIds()` —— 若部分落在区间内、部分落在区间外，**立即记录违规 `GROUP_PLACEMENT_SPLIT`** 并指名 `groupIndex` 与越界 `zoneId`；
   - 若两个 `PinOverride` 对同一 `groupIndex` 给出不同 `targetNodeId`，报 `CONFLICTING_PIN`；
   - 检查 `targetNodeId` 是否存在、是否 `UP`（或允许指定 `PRIMARY`）、是否包含 `purpose` 能力，否则报 `UNKNOWN_NODE` / `CAPABILITY_MISMATCH`。
3. **其余未固定的 `groupIndex` 执行自动分片**：
   - 若池内无可用 `PRIMARY` 节点 → 报 `NO_ELIGIBLE_NODE`；
   - `CONTIGUOUS_PACK`：按 `groupIndex` 升序顺延装入候选节点，受 `maxZonesPerNode` / `maxGroupsPerNode` 约束；若节点数不够装完所有组 → 报 `INSUFFICIENT_CAPACITY`（禁止静默超载，或显式配置溢出策略）；
   - `WEIGHTED_BALANCE`：优先满足 `stickyToPreviousPeriod`（若上期同一 `groupIndex` 或相同成员集合的节点仍在候选集且未超权重配额则沿用），剩余组按「当前已分配负载 / 权重」最小优先指派（并列按 `nodeId` 兜底，保证任意进程算出一致结果）。
4. **产出 `PlacementPlan`**（含每个 `groupIndex -> ownerNodeId`、与上期差异 `PlacementDiff`、规范化摘要 `digest`）。

### 3.4 典型场景配置对照

| 业务功能 | `WarZoneRule` | `PlacementPolicy` | 实际效果 |
|---|---|---|---|
| **全服唯一权威核心服** (`global_core`) | `SingletonGlobal` → `group 0 = 全部服` | `nodePool="core"`, `standbyPool="core"`, `pinOverrides=[AllGroups("cross-core-1")]` | 全服请求唯一路由至 `cross-core-1`；故障时 `cross-core-2 (STANDBY)` 自动接管 |
| **活动 A** (`activity_a`，每 10 服一起玩，每 100 服一台承载) | `OpenTimeGrouped(groupSize=10)` → `g0(1..10)..g19(191..200)` | `nodePool="default"`, `autoStrategy=CONTIGUOUS_PACK`, `maxZonesPerNode=100`, `pinOverrides=[]` | **全无感自动**：`g0..g9 (1~100服)` 自动落 `cross-1`，`g10..g19 (101~200服)` 自动落 `cross-2`；新加 `cross-3` 下一期自动承接 `201~300服` |
| **活动 B** (`activity_b`，每 5 服一起玩，每 50 服一台承载) | `OpenTimeGrouped(groupSize=5)` → `g0(1..5)..g19(96..100)` | `nodePool="default"`, `autoStrategy=CONTIGUOUS_PACK`, `maxZonesPerNode=50`, `pinOverrides=[]` | `g0..g9 (1~50服)` 自动落 `cross-1`，`g10..g19 (51~100服)` 自动落 `cross-2`；与活动 A 互不干扰 |
| **特殊指定场景** | 任意规则 | `pinOverrides=[SpecificGroup(0, "cross-vip-1")]` + 其余自动 | 0 号逻辑战区固定在高性能独享节点，1..N 号继续全自动铺排 |

---

## 4. 规则调整后的数据语义与安全迁移协议

这是本方案最核心的正确性边界，执行 AI 必须在代码与校验中严格落实以下四象限矩阵：

### 4.1 规则调整的数据处置四象限

| 调整维度 | 周期性活动（`LIFECYCLE = PERIODIC`，如 A/B 活动） | 常驻/长生命周期功能（`LIFECYCLE = PERSISTENT`，如核心服、跨服联盟、跨服结义） |
|---|---|---|
| **调整物理承载规则**（`groupIndex` 成员不变，换了 `ownerNodeId`） | **仅对下一期生效 → 零数据迁移**。<br>若新期需继承上期历史数据（如上期段位/积分），继承表必须存于**共享业务库**并按逻辑键 `(purpose, prevPeriodKey, zoneId/userId)` 查询，**禁止依赖某台跨服机的本地文件或私有库**。 | **允许触发「Stop-Flush-Fence-Load」平滑迁移**（见 §4.2）。<br>强约束：常驻业务表主键**只带 `(purpose, groupIndex, ...)`，绝不带 `nodeId`**，数据落在跨服集群共享业务库（或按 `groupIndex` 哈希分库，与 `nodeId` 无关）。 |
| **调整逻辑战区成员**（如把 `1~20服` 拆成 `1~10` 和 `11~20`） | **仅对下一期生效**。<br>当期留在 `VersionSlot(DRAINING)` 跑完结算；新期在 `VersionSlot(ACTIVE)` 用新成员独立开局，两期按 `snapshotVersion` 严格隔离。 | **运行期禁止原地修改成员（控制面默认拒绝 `IN_PLACE_RESPLIT`）！**<br>逻辑成员拆分/合并属于业务语义重组（拆榜/拆房间/拆公会），必须停服/冻结窗口内走业务显式 `DataMigrationHook` 或按新期次重算后切换。 |

### 4.2 优雅迁移 / 手工切主协议（Stop-Flush-Fence-Load，零数据丢失）

用于「计划内换机」「常驻分片规则调整重平衡」「运维手工优雅切主 `switchover`」：

```text
控制面 (Control Plane)               原承载节点 A (epoch=E)              目标节点 B
        │                                     │                              │
        │ 1. 事务写 Lease:                    │                              │
        │    state=MIGRATING, target=B        │                              │
        ├─────── 下发/拉取 DRAIN(E) ─────────►│                              │
        │                                     │ 2. 本地置 DRAINING:          │
        │                                     │    - 新请求回 REJECTED       │
        │                                     │      (reason=MIGRATING)      │
        │                                     │    - 排空该 Unit 的 Actor    │
        │                                     │    - DurabilityBarrier:      │
        │                                     │      flush SnapshotStore     │
        │                                     │      flush AppendOnlyJournal │
        │                                     │      排空该 Unit 本地 outbox │
        │                                     │    - 卸载 Unit 停止一切写库  │
        │◄────── 上报 FLUSHED(epoch=E) ───────┤                              │
        │                                     │                              │
        │ 3. 事务原子切权:                    │                              │
        │    OwnerNodeId = B                  │                              │
        │    OwnerEpoch = E + 1               │                              │
        │    State = ACTIVE                   │                              │
        │    发布新 placementVersion          │                              │
        ├─────────────────────── 唤醒/拉取 ACTIVE(epoch=E+1) ───────────────►│
        │                                                                    │ 4. 确认租约 E+1
        │                                                                    │    从共享 DB 加载快照
        │                                                                    │    注册进路由 -> ACTIVE
        │◄────────────────────── 上报 READY(epoch=E+1) ──────────────────────┤
```

- **防回卷铁律**：所有持久化更新 SQL（含 `SnapshotStore.write`）携带 `OwnerEpoch` 检查（或表上记录 `OwnerEpoch`，`UPDATE ... SET ..., OwnerEpoch = ? WHERE ... AND OwnerEpoch <= ?`）；即使极端情况下 A 发出了迟到的网络写包，数据库也会拒绝写入。

---

## 5. 高可用：租约自动接管 + 手工切换双模式

### 5.1 租约与心跳参数（可配置，默认给出保守下限防误切）

| 参数 | 建议默认值 | 含义 |
|---|---|---|
| `leaseRenewIntervalMs` | `5_000` | 跨服节点向控制面续租间隔 |
| `leaseTtlMs` | `15_000` | 租约有效期（3 次连续续租失败即过期） |
| `localFenceBeforeExpireMs` | `2_000` | **本地提前自裁冗余**：节点本地距上次续租成功超过 `leaseTtlMs - 2000` 时，**立即主动自我 Fence**（拒服 `NOT_OWNER` + 停止该 Unit 刷库），确保在控制面把租约颁给新主之前旧主已经停写 |
| `failoverGraceMs` | `10_000` | 控制面发现租约过期后再等待的确认宽限期，防短暂 Full GC 或网络抖动引发误切换 |

### 5.2 自动故障接管（Auto-Failover）

1. 控制面后台线程（`LeaseWatchdog`，按 `tickIntervalMs=3_000` 巡检）扫描 `cross_shard_lease` 中 `State = ACTIVE` 且 `nowMs > LeaseExpireAtMs + failoverGraceMs` 的记录；
2. 选备顺序（确定性）：
   - ① 若 `PlacementPolicy.standbyPool` 非空，优先从 `standbyPool` 中选健康 `STANDBY` 节点（支持 `purpose`，按负载/字典序）；
   - ② 其次从本 `nodePool` 中选健康 `STANDBY` 节点；
   - ③ 若没有温备节点且策略允许 `allowPrimaryFallback = true`，从本 `nodePool` 中选负载最轻的健康 `PRIMARY` 节点临时兼任；
   - ④ 无可用节点则打 `ERROR` 告警事件 `cross.failover.no_candidate`，**绝不静默丢弃分片**；
3. 控制面在**单事务**内完成：条件更新 `cross_shard_lease`（`WHERE OwnerEpoch = ?` → `OwnerNodeId = candidate, OwnerEpoch = E + 1, LeaseExpireAtMs = now + leaseTtlMs`）+ 写入新 `cross_placement_publication`（`Forced = 1`, `Operator = "system:auto-failover"`）+ `cross_placement_group`；
4. 目标备节点下一轮同步（或控制面主动发一条轻量 `peer.control.syncHint` 加速唤醒）拉取到新 `placementVersion` 与 `epoch = E + 1`，立刻从 DB 加载快照进入 `ACTIVE`；
5. `mainserver` 收到旧节点的 `NOT_OWNER` / 传输失败或下轮定时刷新后，自动把流量切到新节点。

### 5.3 手工切换（GM / `ops-toolkit` 双入口）

1. **手工优雅切主（`switchover`）**：走 §4.2 的 Stop-Flush-Fence-Load，要求原主在线，零丢数据，适合计划内维护/换机/切回原主节点；
2. **手工应急强切（`failover --force`）**：不等待原主 `FLUSHED` 响应，控制面直接事务推进 `OwnerEpoch = E + 1` 并切换 `OwnerNodeId`；必须填写 `--operator` 与 `--reason` 并落 `gm_audit_log`。

---

## 6. 独立跨服宿主设计（新建模块 `game-platform/crossserver`）

### 6.1 模块边界与依赖

- Maven 坐标：`com.zyd.game:crossserver`，JPMS 模块名：`com.zyd.game.crossserver`，挂入 `game-platform/pom.xml` `<modules>`。
- **允许依赖**：`base-util`、`misc`、`data-support`、`actor-virtual`（或 `actor-pool`）、`rpc-core`、`server-rpc`、日志门面（slf4j）。
- **禁止依赖**：`engine`、`engine-api`、`mainserver`、`gm`、任何外部未声明许可证或 GPL 依赖（JDBC 驱动由部署方提供或沿用父 pom 约定的 MariaDB LGPL-2.1 打包策略）。

### 6.2 进程内部三级隔离树

替代老 `CrossServerProcess` 的「单进程单 `purpose` 单版本」形态，实现**一进程多 `purpose` + 同 `purpose` 多期平滑交替**：

```text
CrossServerHost (nodeId, role, nodePools, enabledPurposes, weight, listenPort)
 ├── CrossShardCoordinator        ── 节点注册 + 心跳 + 租约续期 + 定时拉取本节点分片清单 + 处理 DRAIN/FENCE
 ├── ShardedCrossServerRouter     ── 入站硬校验: ownerNodeId / ownerEpoch / snapshotVersion / groupIndex
 ├── GameServerCallbackGateway    ── 回源网关: 通道A(邮件) / 通道B(RPC入用户Actor) / 通道C(可丢推流)
 ├── CrossActorRuntime            ── 基于 actor-virtual，按 purpose 隔离并发额度
 └── Map<String, FeatureRuntime>  ── 每个已启用的 purpose 一个 FeatureRuntime
       └── Map<Long, VersionSlot> ── 每个活跃/收尾期 snapshotVersion 一个 VersionSlot (ACTIVE / DRAINING)
             └── Map<Integer, WarZoneUnit> ── 本节点承接的每个 groupIndex 一个独立业务单元
```

### 6.3 业务插件 SPI（零感知物理拓扑）

```java
public interface CrossFeatureModule {
    String purpose();
    /** 周期型(PERIODIC) 或 常驻型(PERSISTENT)，决定控制面是否允许原地迁移/换期 */
    FeatureLifecycleType lifecycleType();
    /** 登记 @PeerContract 业务操作（操作名与 server-rpc PeerContracts 同规则） */
    void registerOperations(CrossOperationBinder binder);
    /** 为本节点承接的每个逻辑战区创建独立的逻辑单元 */
    WarZoneUnit createUnit(WarZoneUnitContext context);
}

public interface WarZoneUnit {
    void onLoad();                 // 从共享库恢复该逻辑战区状态（单所有者）
    void onDraining();             // 停新局、跑收尾/结算（老期宽限期）
    void onFlushBeforeHandoff();   // 迁移/停服前显式 DurabilityBarrier（flush Snapshot + Journal + Outbox）
    void onUnload();               // 取消定时器、释放内存
    /** 默认按逻辑战区无锁串行；全服唯一权威核心服等热点场景可覆写按 roomId/allianceId/orderId 拆桶 */
    default ActorKey routeActorKey(PeerCall call, WarZoneUnitContext ctx) {
        return ActorKey.of(ctx.purpose(), ctx.snapshotVersion() + ":" + ctx.groupIndex());
    }
}
```

### 6.4 并发规范与 Actor 路由

1. **严禁 `synchronized`**（仓库全局红线）：宿主与业务模块内凡需要互斥的均用 `ReentrantLock` 并在注释写明互斥路径。
2. **默认逻辑战区级串行**：`ActorKey(purpose, snapshotVersion:groupIndex)` 保证同一个逻辑战区（如活动 A 的 1~10 服）内所有读写串行无锁，不同逻辑战区（1~10 服 vs 11~20 服）完全并行。
3. **权威核心服防单点排队**：`global_core` 只有 `groupIndex = 0`，其业务模块通过覆写 `routeActorKey(...)` 按业务实体键（如 `auctionId` / `allianceId` / `bargainId`）拆成多个并行 Actor，仅全局聚合索引走单 Actor。
4. **并发额度隔离**：`purpose` 作为 `actorType` 的 `variant` 编码在 key 里（同一个 `actorType` 走同一条 lane，见 `CrossActorDispatcher` 声明 `ActorLane.NORMAL`），隔离靠 lane 窗口 + 热点类型在 `actor_runtime.xml` 里显式写 `<Type name="..." cap="..."/>`（同一 lane 内 `Σ(cap) ≤ 窗口`），防止单个热点活动打满其他功能的并发额度。

### 6.5 进程生命周期与优雅停服顺序

- **启动顺序**：校验配置（未知键报错）→ 校验 slf4j 绑定（无绑定退出码 1）→ 探测业务库连接（连不上退出码 1）→ 装配 `CrossFeatureModule` 登记表并封存 → 向控制面注册 `CrossNodeInfo`（生成单调 `generation`）→ 拉取本节点应承接的分片并抢占租约 → 加载 `WarZoneUnit.onLoad()` → 启动 gRPC `PeerCallServer` → 打印协议行 `[CrossServerHost] READY nodeId=... listenPort=... purposes=...`。
- **关闭顺序（逆序，防在途丢数）**：
  1. 先向控制面标记本节点 `DRAINING`（阻止新期分片分配进来）；
  2. 停止接入新业务请求（或宽限等待在途 RPC 完成）；
  3. 停所有 `WarZoneUnit` 业务定时器 → 排空 Actor 队列 → 执行 `onFlushBeforeHandoff()`（在预算内刷清 `SnapshotStore` / `AppendOnlyJournal` / 本地 `outbox`，超时未落盘写 spill 兜底文件）；
  4. 停止租约续期并显式通知控制面释放/移交租约（若配置了快速切备）→ 关闭 gRPC 服务端 → 关闭 `GameServerCallbackGateway` 与控制面客户端 → 关闭数据库连接池 → 打印 `[CrossServerHost] STOPPED ...`。

---

## 7. 双向通信协议与三条回源通道

所有业务互调统一复用 `server-rpc` 的 `peer.proto`（信封 `operation + context + payload`），不引入新 RPC 框架。

### 7.1 正向链路：`mainserver -> crossserver`

将 `mainserver` 现有 `CrossServerGateway` 升级为 **`CrossServerRouterGateway`**（保留旧单节点入口的向后兼容或平滑替换）：

1. **本地缓存**：后台定时拉取所有已配置 `purpose` 的 `WarZoneSnapshot`、`PlacementSnapshot` 与 `CrossNodeDirectory`（采用 `WarZoneSync` 同款 Pull 机制，热路径零控制面 RPC）；
2. **连接复用**：维护 `ConcurrentHashMap<String /*nodeId*/, ManagedChannelEntry>`，当 `NodeDirectory` 中某 `nodeId` 的 `(host, port, generation)` 变化时平滑重建通道并关闭旧通道；
3. **O(1) 路由与 Context 注入**：
   - 调用 `gateway.call(purpose, zoneId, operation, payload)`（或指定 `snapshotVersion`）；
   - 自动注入 context：`purpose`、`snapshot_version`、`placement_version`、`zone_id`、`group_index`、`owner_epoch`、`request_id`、`caller_zone_id`；
4. **结果处理与严格不重试原则**：
   - 收到 `REJECTED(reason=NOT_OWNER)`：触发异步刷新路由缓存（带退避防风暴）；**网关层绝不自动重试非幂等业务写请求**，把结果交给业务或带幂等键的重试器决策；
   - 收到 `REJECTED(reason=VERSION_MISMATCH / NO_ROUTE / MIGRATING)`：原样回传给业务侧。

### 7.2 反向链路：`crossserver -> mainserver` 三条明确通道

通过 `GameServerCallbackGateway` 按 `targetZoneId -> ZoneDirectory -> mainserver PeerService Endpoint` 寻址（不让跨服直连 `user_z*` 分片库，也不直写 `user_item`）：

#### 通道 A：邮件异步发奖通道（默认首选）
- **场景**：排行结算、赛季奖励、活动达标奖励、批量补偿。
- **链路**：跨服构造带确定性幂等键的邮件草稿（`sourceCommandId = "cross:<purpose>:<period>:<bizSeq>:<userId>"`、`MailId` 由 `LocalIdGenerator` 生成）→ 调目标 `mainserver` 的 `user.mail.deliver`（走 `peer.proto`）写入 `user_z<originZoneId>.user_mail`（单行 `INSERT` + 唯一键防重，天然原子）；或对大批量结算先写跨服侧 `cross_mail_outbox`（IMMEDIATE）由异步投递器匀速发往各 `mainserver` 削峰。
- **到账保障**：玩家领取时由 `mainserver` 走现有 `MailboxService` 的 `DurabilityBarrier`（`grant(SNAPSHOT) -> flushOwner -> claim(IMMEDIATE)`），彻底避开跨服直接碰玩家库存。
- **口令（2026-12-13 按代码登记）**：这条通道目前**不校验口令**。跨服侧 `PeerGameServerGateway.deliverMail` 调用时不发口令，游戏服的入站处理器 `PeerMailDeliverOperation` 登记时也不带口令；安全性依赖内网信任与幂等键。它是游戏服里唯一不校验口令的写操作，而邮件可以带物品附件。要加口令，需要先在这里定下来，并在跨服模块里增加口令配置。

#### 通道 B：实时 RPC 入队通道（实时强交互：如跨服砍价）
- **场景**：跨服砍价、实时抢购/扣费、需要客户端立刻弹窗拿到最新结果的跨服互动。
- **链路**：
  1. 跨服调用目标 `mainserver` 的有类型契约（如 `@PeerContract("user.cross.action")`），必带 `userId`、`commandId`、`payloadDigest`、`items/actionPayload`、`deadlineMs`；
  2. `mainserver` 入站处理器校验签名/token 与 `payloadDigest` 后，**绝不在 gRPC IO 线程改玩家内存**，而是通过 `UserSerialDispatch.post(userId, ...)` 入队到该用户的 Actor（或 Lane）串行执行；
  3. 用户 Actor 内调用 `UserItemService`（查 `user_item_command` 持久化判重 → 改余额 `SNAPSHOT` → 记命令与流水），通过 `CompletableFuture` 立即回传明确状态：
     - `COMMITTED`（含最新余额/回执）→ 跨服立即返回客户端成功；
     - `REJECTED`（明确业务失败，如余额不足/定义版本冲突）→ 跨服回滚或拒绝，不重试；
     - `USER_OFFLINE` → 按业务策略决定：若是**奖励发放类（如砍价成功奖品）自动降级转通道 A 补发同 `commandId` 邮件**；若是**在线扣费类**直接拒绝；
     - `UNKNOWN`（RPC 超时/断连）→ **严禁换 `commandId` 重发**；跨服记待核对记录，按原 `commandId` 查结果或降级对账（凭 `user_item_command` 唯一键防重复发放）。

#### 通道 C：可丢实时通知通道
- **场景**：房间成员变化、砍价进度条实时刷新、排行榜红点、跑马灯广播。
- **链路**：跨服调目标 `mainserver` 的 `peer.notify`，`mainserver` 查在线会话直接下推协议包；玩家离线或传输失败直接丢弃，不做积压。

---

## 8. 数据库表结构与存储写模式规范

### 8.1 新增控制面表（写入 `game-platform/db/schema/10-platform_warzone.schema.sql`，同库 `platform_warzone`）

> 全部幂等 DDL（`CREATE TABLE IF NOT EXISTS`），**禁止使用 `AUTO_INCREMENT` 做业务主键**；所有新增表必须同步登记到 `PlatformWriteModes` 并通过 `StorageModeCoverageTest`。

| 表名 | 写模式 | 主键与关键列 | 职责 |
|---|---|---|---|
| `cross_node_registry` | `IMMEDIATE` | PK(`NodeId`)；列：`Role`（`PRIMARY`/`STANDBY`）、`Status`（`UP`/`DRAINING`/`DOWN`）、`NodePools`、`EnabledPurposes`、`Weight`、`Host`、`Port`、`Generation`、`HeartbeatAtMs`、`UpdatedAtMs` | 跨服节点目录（物理地址变化只改此表） |
| `cross_placement_policy` | `IMMEDIATE` | PK(`Purpose`)；列：`PolicyVersion`、`NodePool`、`StandbyPool`、`AutoStrategy`、`MaxZonesPerNode`、`MaxGroupsPerNode`、`StickyPrev`、`PinOverrides`（文本，格式见下方）、`UpdatedBy`、`UpdatedAtMs` | 每个 `purpose` 的承载分片策略 |
| `cross_placement_revision` | `IMMEDIATE` | PK(`Purpose`, `SnapshotVersion`)；列：`PlacementVersion`、`Revision`、`UpdatedAtMs` | 承载分配版本分配与并发串行化定位行（与 `warzone_revision` 同模式） |
| `cross_placement_publication` | `IMMEDIATE` | PK(`Purpose`, `SnapshotVersion`, `PlacementVersion`)；列：`PolicyVersion`、`Digest`、`Operator`、`DiffSummary`、`Forced`、`PublishedAtMs` | 不可变承载分配快照头 |
| `cross_placement_group` | `IMMEDIATE` | PK(`Purpose`, `SnapshotVersion`, `PlacementVersion`, `GroupIndex`)，二级索引 `Idx_Owner(OwnerNodeId, Purpose, SnapshotVersion)`；列：`OwnerNodeId`、`OwnerEpoch` | 每个逻辑战区的承载落点明细 |
| `cross_shard_lease` | `IMMEDIATE` | PK(`Purpose`, `SnapshotVersion`, `GroupIndex`)；列：`OwnerNodeId`、`OwnerEpoch`、`State`（`ACTIVE`/`MIGRATING`/`RELEASED`）、`TargetNodeId`、`LeaseExpireAtMs`、`UpdatedAtMs` | 运行期租约、优雅迁移状态机与防脑裂令牌 |

`PinOverrides` 是**文本**而不是 JSON（读侧只需要拆分号/等号/@/减号，引入 JSON 解析换不到东西）：

```text
ALL=cross-core-1;GROUP=0@cross-vip-1;ZONE=1-100@cross-1
```

格式错误在读取时**响亮失败**（`PinOverridesText.parse` 抛异常并指名哪一段），不静默当作「无指定」——
否则本该钉住的全服唯一域会被自动分片摊到多台机器上。

> **2026-12-07 实施时的两处收敛（与初版设计不同，以这里为准）**：
> ① `LifecycleType`（`PERIODIC`/`PERSISTENT`）与 `AllowPrimaryFallback` **暂不加列** ——
> P2 还没有读取方；加一个没人读的列等于让「配置写了但没生效」多一种形态。
> 巡检当前口径是「先备池 STANDBY、再同池 STANDBY、最后同池 PRIMARY」。
> ② 区间参数列名为 `RangeConfig`（文本 `min-max,min-max`），不是 `RangeConfigJson`；
> 全服唯一域不需要区间参数，它靠 `RuleType=SINGLETON_GLOBAL` 表达。

同时扩展既有 `warzone_rule` 表（向后兼容，可空列）：
- `RuleType` 枚举值在既有 `EXPLICIT` / `OPEN_TIME_GROUPED` / `NOT_SCHEDULED` 基础上新增 `ZONE_RANGE_GROUPED`、`SINGLETON_GLOBAL`；
- 新增 `RangeConfig VARCHAR(1000) NULL`（承载 `ZONE_RANGE_GROUPED` 区间参数，格式 `min-max,min-max`）与 `SourceRuleNote VARCHAR(255) NULL`（记录 GM 由哪条规则生成后再微调）。

### 8.2 跨服业务表与事务红线（给所有后续玩法开发遵守）

1. **事务红线**：
   - **高频玩家交互路径（跨服业务逻辑）**：**严禁显式事务**！一律走 `misc.storage` 的三种写模式（`SNAPSHOT` 定时整行绝对值刷库、`APPEND-ONLY` 唯一键幂等批量追加、`IMMEDIATE` 单语句原子条件更新）。
   - **低频控制面与跨服治理路径**：`platform_warzone` 的发布/分片修改/租约切主，以及跨服内极低频的分片交接检查点/赛季结算归档，**允许使用受控显式事务（`Jdbc.inTransaction`）**，且必须保持短事务（严禁事务内嵌套 RPC 调用）。
2. **业务表主键规范**：
   - 必须以逻辑键 `(PeriodKey / SnapshotVersion, GroupIndex, ...)` 开头或作为联合主键/索引；**严禁把 `NodeId` 放进业务表主键**；
   - 禁止 `AUTO_INCREMENT`（纯只追加无业务引用的审计流水表除外），统一用 `LocalIdGenerator`（每跨服节点配置唯一 `workerId` 0..1023）或号段发号器 `DbIdGenerator`。
3. **跨服不碰玩家核心资产库**：
   - 跨服数据库连接池**不得配置 `user_z*` 分片库的写账号**，从物理权限层面杜绝绕过 `mainserver` 改 `user_item` 或 `user_mail`。

---

## 9. 协议增量规范（`game-platform/proto/com/zyd/game/rpc/warzone/warzone.proto`）

保持 `peer.proto` 零改动；在 `warzone.proto` 中新增两个 service 与配套消息（**既有字段号与枚举值绝对禁止修改**）。

> **实施时的一处收敛**：初版设计把承载方法挂进既有的 `WarZoneQueryService` / `WarZonePublishService`；
> 实施改为**两个独立 service**（`PlacementQueryService` / `PlacementControlService`）——
> 它们读写的表与领域接口都与战区发布不同，混进同一个 service 会让「只想查路由」的进程
> 必须先拿到「能切主」的端口。这与仓库既有的「读服务与写服务分开」是同一条理由。

- **`PlacementQueryService`（只读）**：
  - `GetPlacementSnapshot(purpose, snapshot_version=0 表示最新已发布战区版本, placement_version=0 表示该版本下最新)`
  - `GetNodeDirectory(node_pool)`（空 = 全部，按 `node_id` 升序）
  - `ListActiveShardsForNode(node_id)`（返回 `ACTIVE` 与 `MIGRATING`，供跨服宿主装载与收尾）
- **`PlacementControlService`（控制面）**：
  - `PublishPlacement(purpose, placement{snapshot_version, policy_version, group[]}, expected_revision, operator, force)`
    —— 摘要由服务端重算，客户端传来的摘要不可信
  - `RegisterOrHeartbeatNode(node)`（代次只前进）
  - `RenewShardLeases(node_id, generation, shard[])`（返回每条租约的最新状态与 `NONE`/`DRAIN`/`FENCE` 指令）
  - `ReportShardFlushed(node_id, purpose, snapshot_version, group_index, owner_epoch)`（优雅切主握手）
  - `SwitchoverShard(purpose, snapshot_version, group_index, target_node_id, expected_epoch, operator, reason, force)`
    （`force=false` = 进入 `MIGRATING` 等原主刷库；`force=true` = 应急强切，不等刷库但**仍要** `expected_epoch`）

> **强制动作**：每次改动 `warzone.proto` 后必须立即用 `protoc` 重新生成 `game-platform/server-rpc/src/main/resources/rpc/warzone/warzone.ds`（命令见 `game-platform/server-rpc/README.md` §4），并同步更新 `WarZoneProtoTest` 的冻结断言。

---

## 10. 分阶段可执行任务书（供执行 AI 按序推进）

> **执行原则**：严格按 `P1 → P2 → P3 → P4` 顺序落地；**每个阶段结束必须全量编译通过、跑通新增用例与敏感性验证、并保证存量全部用例零回归**，再进入下一阶段。

### P1：模型与两层自动分片纯计算层（`game-platform/misc`）

- **改动范围**：
  - `game-platform/misc/src/main/java/com/zyd/game/misc/warzone/`：在 `WarZoneRule` 扩展 `ZoneRangeGrouped`、`SingletonGlobal`；更新 `WarZonePartitionCalculator`、`ValidationCode`。
  - 新增包 `game-platform/misc/src/main/java/com/zyd/game/misc/warzone/placement/`：实现 `CrossNodeRole`、`CrossNodeStatus`、`CrossNodeInfo`、`AutoPlacementStrategy`、`PinOverride`、`PlacementPolicy`、`GroupPlacement`、`PlacementSnapshot`、`PlacementPlan`、`PlacementDiff`、`PlacementViolation`、`ShardPlacementCalculator`、`PlacementDigest`、`package-info.java`。
  - 更新 `game-platform/misc/src/main/java/module-info.java`：导出新包 `com.zyd.game.misc.warzone.placement`。
- **禁止越界**：本阶段**不引任何 DB / gRPC 依赖**，不调用 `System.currentTimeMillis()`。
- **必写测试与 1:1 敏感性验证**：
  1. 全服唯一权威核心服（`SingletonGlobal` + `PinOverride.AllGroups("cross-core-1")`）；
  2. 活动 A（每 10 服一组、每 100 服一台承载）与活动 B（每 5 服一组、每 50 服一台承载）在同一批 `cross-1`/`cross-2` 节点上互不干扰；
  3. 扩容 `cross-3` 后自动打包/权重均衡确定性（任意顺序输入 `nodes` 得出相同 `digest`）；
  4. `ZoneRange` 覆盖拆散逻辑战区时必报 `GROUP_PLACEMENT_SPLIT`（敏感性验证：临时去掉该检查 → 仅对应测试红）；
  5. 节点不支持该 `purpose` 时必报 `CAPABILITY_MISMATCH`；`STANDBY` 节点绝不进入常规自动分片结果。
- **阶段判据**：`mvn -B -pl misc install` 退出码 0，且确认 `javadoc:jar` 真实运行无 doclint 错误。

### P2：控制面表结构、协议与租约故障切换（`db/schema` + `proto` + `server-rpc`）

> **状态：已完成（2026-12-07）。** 实际落地：6 张表 + `warzone_rule` 两列（含幂等补列块）；
> `warzone.proto` 新增 22 条消息与 2 个 service（`PlacementQueryService` / `PlacementControlService`），
> `warzone.ds` 已重生成（7432 字节）；`JdbcCrossNodeStore` / `JdbcPlacementPolicyStore` /
> `JdbcPlacementStore` / `JdbcShardLeaseStore` / `PinOverridesText`；`PlacementPublisher` /
> `LeaseManager` / `LeaseWatchdog`；`PlacementQueryService` / `PlacementControlService` 服务端；
> `WarZonePublishRole` 增加可选 `PlacementOptions` 装配（不传 = 行为与旧版完全一致），
> `PublishProcessConfig` 增加 5 个可选键（`placement` / `leaseTtlMs` / `failoverGraceMs` /
> `watchdogIntervalMs` / `failoverBatchSize`）。
> **用例**：`server-rpc` 203 条全绿（6 条真实库用例照旧跳过），新增 17 条
> （`WarZoneProtoTest` 冻结 +1、`PlacementCodecTest` 3、`PinOverridesTextTest` 5、
> `PlacementPublisherTest` 5、`LeaseWatchdogTest` 4）；三次 1:1 敏感性验证
> （去掉宽限期 / 先挑 PRIMARY / 发布后不对齐租约，各只红对应用例）。
> **本阶段未做（留到 P3/P4）**：真实库用例（`JdbcPlacementStore` / `JdbcShardLeaseStore` 的
> 条件跳过快照）、gRPC 客户端（`PlacementQueryClient` / `PlacementControlClient`）。
> （以上两项后续均已落地：真实库用例见 §11 进度表「真实库契约」行，gRPC 客户端见 P3 状态。）
> `JdbcWarZoneRuleSource` 已同步支持读取 `ZONE_RANGE_GROUPED`（读 `RangeConfig`）与
> `SINGLETON_GLOBAL`，配置错误一律响亮失败。
>
> **2026-12-07 修正（写模式守卫）**：覆盖守卫 `StorageModeCoverageTest` 在 **`mainserver`**
> （2026-12-03 已有：双向覆盖 + 关键表模式金表），本阶段一度在 `misc` 复制一份，已删除
> （同一件事只写一处）。它原先写死「schema 表数 = 17」，新增 6 张承载表后变 23 而变红 ——
> 已改为**下限 + 双向集合相等**（魔数每次加表都要改，且「魔数没改」与「漏登记」的报错无法区分），
> 并把 6 张承载表以 `IMMEDIATE` 加进金表（租约与承载方案延迟刷会让「刚接管的节点读不到自己的租约」成为可能）。

- **改动范围**：
  - `game-platform/db/schema/10-platform_warzone.schema.sql`：追加 §8.1 的 6 张表幂等 DDL 及 `warzone_rule` 新增列；同步更新 `game-platform/docs/reference/database-schema.md`；在 `PlatformWriteModes` 登记全部新表。
  - `game-platform/proto/com/zyd/game/rpc/warzone/warzone.proto`：追加 §9 消息与方法；重生成 `warzone.ds`；同步更新 `WarZoneProtoTest`。
  - `game-platform/server-rpc/src/main/java/com/zyd/game/rpc/warzone/`：
    - `store/`：新增 `JdbcCrossNodeStore`、`JdbcPlacementPolicyStore`、`JdbcPlacementStore`、`JdbcShardLeaseStore`（低频控制面操作，**使用 `Jdbc.inTransaction` 保证乐观锁 + `ownerEpoch` 推进原子性**）；
    - `publish/`：新增 `PlacementService`、`LeaseManager`、`LeaseWatchdog`（租约过期 + `failoverGraceMs` 自动接管 + `switchover` / `failover --force`）；集成进 `WarZonePublishRole` 与 `WarZonePublishProcess`。
- **必写测试与 1:1 敏感性验证**：
  1. `StorageModeCoverageTest` 与 `WarZoneProtoTest` 全绿；
  2. 租约抢占、正常续租、过期后经宽限期自动切到 `STANDBY` 且 `ownerEpoch` 严格 `+1`；
  3. 优雅切主 `switchover` 状态流转（`ACTIVE -> MIGRATING -> FLUSHED -> ACTIVE(epoch+1)`）；
  4. 旧 `ownerEpoch` 并发提交被乐观锁/条件更新拒绝；
  5. 真实 loopback RPC 端到端用例（含 `WarZonePublishRole` 启动/关闭顺序）；真实库用例遵循现有 `-Dplatform.db.properties` 条件跳过约定（不破坏无库环境构建）。
- **阶段判据**：`mvn -B -pl misc,server-rpc install` 全绿，既有 106+ 条 `server-rpc` 用例零回归。

### P3：独立跨服宿主模块（新建 `game-platform/crossserver`）

> **状态：已完成（2026-12-07）。** 实际落地：新模块 `game-platform/crossserver`（17 个主类 + 5 个用例类），
> 含 `CrossFeatureModule` / `WarZoneUnit` / `WarZoneUnitContext` / `FeatureLifecycleType`、
> `VersionSlot`（`NEW→ACTIVE→DRAINING→UNLOADED` 单向 + 失联路径）、`FeatureRuntime`（多期共存、
> 激活新期自动收尾旧期）、`LeaseRegistry`（本地租约 + 提前自裁判定）、
> `ShardedCrossServerRouter`（`INVALID_ARGUMENT`/`VERSION_MISMATCH`/`MIGRATING`/`NOT_READY`/`NOT_OWNER`/`EPOCH_MISMATCH`）、
> `CrossShardCoordinator`（心跳 + 周期刷新指派 + 续租 + 指令分发 + 本地自裁后自愈）、
> `CrossActorDispatcher`（`actor-virtual`，按 purpose 一个 module、默认按逻辑战区串行）、
> `GameServerGateway` 三通道端口 + `CrossCommandIds`、`CrossServerHost`、`CrossServerBootstrap`、
> `PeerControlPort`（控制面 peer 实现）。
> 补齐 P2 遗留的 `PlacementQueryClient` / `PlacementControlClient`（`server-rpc`），
> 使宿主能真正连控制面。用例 32 条全绿；3 次 1:1 敏感性验证（收尾槽不拒绝 / 关掉本地自裁 /
> 允许收尾槽复活，各只红一条）。
> **本阶段未做（P4）**：发行 assembly 与启动脚本模板（`.bat` CRLF / `.sh` LF 守卫）、
> `GameServerGateway` 的 peer 实现与 `mainserver` 侧通道 A/B 入站、真实两进程端到端。
> （以上 P4 事项已于 2026-12-11 全部完成，见 §11 P4 实施进度表与「四条多 JVM 端到端验收场景」行。）

- **改动范围**：
  - 新建模块 `game-platform/crossserver`（挂入 `game-platform/pom.xml` `<modules>`，写 `module-info.java` 与 `README.md`）。
  - 核心类：
    - `CrossServerHost` / `CrossServerHostConfig`（未知键报错、无 slf4j 绑定拒绝启动、支持多 `purpose` + `nodeId` + `role` + `nodePools`）；
    - `CrossFeatureModule` / `WarZoneUnit` / `WarZoneUnitContext` / `FeatureLifecycleType`；
    - `FeatureRuntime` / `VersionSlot`（`ACTIVE` / `DRAINING` 多期共存与宽限期安全卸载）；
    - `CrossShardCoordinator`（心跳注册、租约续期、**距过期前 `localFenceBeforeExpireMs` 本地主动自我 Fence**、`DRAIN -> onFlushBeforeHandoff() -> ReportShardFlushed` 闭环）；
    - `ShardedCrossServerRouter`（校验 `ownerNodeId`、`ownerEpoch`、`snapshotVersion`、`groupIndex`，不符回 `NOT_OWNER` / `VERSION_MISMATCH` / `MIGRATING`）；
    - `CrossActorDispatcher`（基于 `actor-virtual`，默认 `ActorKey(purpose, version:groupIndex)`，支持热点业务覆写 `routeActorKey`）；
    - `GameServerCallbackGateway`（通道 A 邮件 / 通道 B 实时 RPC 入队 / 通道 C 可丢推流，封装统一幂等 `commandId` 构造）。
  - 提供独立发行启动脚本模板（`.bat` CRLF、`.sh` **严格 LF**，配 `AssemblyDescriptorTest` / 行尾守卫）。
- **必写测试与 1:1 敏感性验证**：
  1. 单节点同时托管 `activity_a` 与 `activity_b`，且每个 `purpose` 内多个 `groupIndex` 在不同 Actor 并行、同 `groupIndex` 内严格串行；
  2. `activity_a` 从 v1 切到 v2 时，v1(`DRAINING`) 与 v2(`ACTIVE`) 同进程共存互不串数据；
  3. 模拟控制面断连/续约失败 → 到 `leaseTtlMs - localFenceBeforeExpireMs` 时本地立即自我 Fence：新请求必回 `NOT_OWNER` 且停止刷库（敏感性验证：去掉自我 Fence → 测试必红）；
  4. 模拟优雅切主 → 必先排空 Actor 并调用 `onFlushBeforeHandoff()` 后才上报 `FLUSHED`。
- **阶段判据**：`mvn -B -pl crossserver install` 全绿，验证 `crossserver` 的依赖树中**不含** `engine`、`mainserver`、`gm` 及任何 GPL 依赖。

### P4：游戏服多路路由网关、实时入队与 GM 工作台（`mainserver` + `gm` + `gm-web`）

- **改动范围**：
  - `game-platform/mainserver`：
    - 新增 `CrossServerRouterGateway`（多 `purpose` × 多节点本地缓存路由 + 按 `nodeId` 复用 `PeerCallClient` + 收到 `NOT_OWNER` 限频触发路由刷新）；默认关闭（未配 `-D` 时只打 INFO，不阻塞启动）；
    - 在 `mainserver` 的 `PeerService` 注册通道 A 入站（`user.mail.deliver`，落 `user_z<originZoneId>.user_mail`）与通道 B 入站（`user.cross.action`，经 `UserSerialDispatch.post(userId, ...)` 入用户 Actor 执行并返回 `COMMITTED` / `REJECTED` / `USER_OFFLINE`）；
    - 严守 `mainserver` 无事务约定。
  - `game-platform/gm` & `game-platform/gm-web`：
    - 新增 `com.zyd.game.gm.warzone` 控制器与服务：规则登记、预览生成、局部微调预览、承载落点预览、审批发布、节点与租约状态视图、手工 `switchover` / `failover --force`（全部写入 `gm_audit_log`）；
    - `gm-web` 新增战区与跨服分片管理页面并同步构建 `dist/`（过 `GmWebBundleTest`）。
- **多 JVM 端到端验收（必跑）**：
  - 启 1 个控制面进程 + 2 个 `mainserver` 进程（1~100服、101~200服）+ 4 个独立 `crossserver` 进程（`cross-core-1 [PRIMARY]`、`cross-core-2 [STANDBY]`、`cross-1 [PRIMARY]`、`cross-2 [PRIMARY]`）；
  - 实测 4 条核心场景：
    1. 活动 A（1~100 → `cross-1` 内分 10 组，101~200 → `cross-2`）与活动 B（1~50 → `cross-1`，51~100 → `cross-2`）路由全部精确命中；
    2. 杀掉 `cross-core-1` → 租约超时后 `cross-core-2` 自动接管（`ownerEpoch + 1`），`mainserver` 自动恢复调用；再执行手工优雅切主切回 `cross-core-1`，零数据丢失；
    3. 模拟「跨服砍价」：在线玩家走通道 B 经 `UserSerialDispatch` 实时到账并返回结果；同 `commandId` 重放不重复发放；玩家离线时自动降级走通道 A 发邮件兜底；
    4. 通过 GM API 生成规则 → 局部微调一个服 → 预览 `WarZoneDiff` 与承载落点 → 发布生效。

    - **落地情况（2026-12-11，全部纳入回归）**：① 路由命中与两组隔离 → `crossserver/.../FourProcessEndToEndTest`；② 自动接管 `ownerEpoch + 1` 与手工优雅切回零数据丢失 → `LeaseWatchdogTest`（自动接管）+ `PlacementControlHandoffRepublishTest`（切主后重发方案）+ `SwitchoverCrossServerTest`（手工切主时序）；③ 跨服砍价通道 B 全链路 → `mainserver/.../BargainChannelBEndToEndTest`（4 条）；④ GM 规则生成 → 局部微调 → 预览 → 发布 → `gm/.../GmRuleToPublishEndToEndTest`（3 条：主链路 / 幂等 / 乐观锁，含 1:1 敏感性注入）。合计 15 条用例全绿。

## 11. P4 实施进度（2026-12-08）

| 项 | 状态 | 证据 |
|---|---|---|
| 发行打包与启动脚本（assembly + `.sh` LF / `.bat` CRLF 守卫） | **已完成** | `crossserver/src/main/{assembly,dist}`；`DistributionLayoutTest` 5 条；`mvn -pl crossserver package` 产出 dir/tar.gz/zip，包内 `sh CR=0`、`bat CR=46/LF=46`、54 个依赖 jar、`config/crossserver.properties` 可被真实解析器加载 |
| 游戏服多路网关（按承载方案路由 + `NOT_OWNER` 限频刷新） | **已完成** | `mainserver/.../crossserver/{CrossServerRouterGateway,CrossServerRouterGatewayConfig,PeerPlacementFeed,PeerWarZoneFeed,PeerNodeCaller,CrossServerRouterRuntime}`；`CrossServerRouterGatewayTest` 7 条；默认关闭（`-Dcom.zyd.game.crossserver.routerConfigPath`），已接进 `CrossServerRouterGatewayExtension` 的启停链 |
| `mainserver` 回源入站（通道 A 邮件 / 通道 B 实时动作） | **已完成**（通道 A）/ **无需新代码**（通道 B） | 通道 A：`user_mail` 增 `SourceCommandId` + `Uk_User_SourceCmd`（幂等补列块）；`MailboxStore.deliverIfAbsent`（`MAX+1` 与 INSERT 同语句；**先查→INSERT→异常后复查**，不吞抢号冲突）；契约 `user.mail.deliver`（`server-rpc/usermail`）；入站 `PeerMailDeliverOperation`（先校验请求再判邮箱可用；`BAD_REQUEST`/`MAIL_DISABLED`/`DUPLICATE` 三种可区分结论），已在 `PeerExtension.init()` 启动互调服务之前登记。通道 B 结论：**复用既有 `user.item.grant`**（`ItemGrantRequest.commandId` 已有持久判重），不新造通用通道。用例：`MailDeliverCodecTest` 7 条、`PeerMailDeliverOperationTest` 8 条 |
| GM 工作台（规则/预览/发布/切主 + 审计） | **已完成**（含 `gm-web` 页面） | `gm/.../warzone/`（`GmWarZoneProperties` / `WarZoneControl` 端口 / `PeerWarZoneControl` / `GmWarZoneViews` / `GmWarZoneRequests` / `GmWarZoneService` / `GmWarZoneConfig` / `GmWarZoneController`）：`GET /api/gm/warzone/{purpose}/versions`、`GET /{purpose}/placement?snapshotVersion=`、`GET /nodes`、`GET /leases?nodeId=`、`POST /{purpose}/placement`、`POST /{purpose}/{snapshotVersion}/shards/{groupIndex}/switchover`；默认关闭（`gm.warzone.enabled=true` 才注册，否则 404）；写操作的操作员只取认证会话（匿名/未认证 403）；参数错 400、无方案 404、乐观锁冲突走 200 + `published=false`；摘要与差异由 `PlacementPlan.rebuild` 按计算器同一口径重算（页面传的内容不参与摘要）。用例：`GmWarZoneServiceTest` 10 条 + `GmWarZoneControllerTest` 11 条；两次 1:1 敏感性验证（去掉空方案拒绝 / 去掉匿名校验，各只红一条）。<br>页面：`gm-web/frontend/src/views/WarZoneView.vue`（版本列表 → 承载看板（组 / 节点 / 租约）→ 发布对话框 / 切主对话框；zh+en 各 54 个 `warzone.*` key；`npm run build` 后 `GmWebBundleTest` 4 条绿） |
| 真实库契约（`cross_placement_*` + `cross_shard_lease` + `cross_node_registry`） | **已完成** | `server-rpc/.../warzone/store/{JdbcPlacementStoreTest（6 条）,JdbcShardLeaseStoreTest（9 条）,PlacementDbFixtures}`；用不在仓库里的 `-Dplatform.db.properties`（或可选的 `-Dwarzone.db.properties`）开启，缺省跳过。钉住五条：幂等先于乐观锁、期内搬组守卫、旧版本按版本号可读、续租不改代次、`alignWithPlacement` 只升不降。**顺手修掉一个真缺陷**：`JdbcShardLeaseStore` 续租成功时返回的是**续期前**的到期时刻（返回值是调用方「我持有到什么时候」的唯一依据，回旧值会让该组的到期判断永远停在第一次续租）。1:1 敏感性：改回返回旧值 → 只有 `renewShouldExtendExpiryAndKeepEpoch` 红。<br>**同一批顺手把「三份 properties」收敛成一份，并支持直接读现成配置**（2026-12-10）：三级优先级
`-Dwarzone.db.properties`（原样）→ `-Dplatform.db.properties`（换库名为 `platform_warzone`）→
`-Dplatform.db.config`（读现成的 `application.yml`，取 `gm.audit.jdbc.*` 等，换库名）；缺表就自动执行
`db/schema/10-platform_warzone.schema.sql`（幂等）；库名既不含 `warzone` 也不含 `test` 时**响亮拒绝**
（把 2026-11-30 那次「23 条各自报 doesn't exist」变成一条指名问题的错误）。实测：
`-Dplatform.db.config=gm/src/main/resources/application.yml` 单参数 → `server-rpc` **253 条全绿 0 skipped**；
只给指向 `platform_config` 的 properties → 247 条全绿；指到空库 → 自动建 12 张表后 34 条全绿；
1:1 敏感性：去掉库名改写 → 三个真库类在 `@BeforeClass` 全红 |
| 端到端（真实 MySQL + 真实控制面 gRPC + 真实跨服宿主） | **已完成**（2026-12-10） | `crossserver/.../CrossServerEndToEndDbTest`：真库建快照 → 两台节点进目录 → 发布承载方案（同时对对齐租约）→ 起真实控制面（`PlacementQueryService` + `WarZoneQueryService` + `PlacementControlService` 绑一个 gRPC 端口）→ 起真实 `CrossServerHost` → 断言：① 两组的 owner 是两台不同机器；② 宿主只装自己那一组；③ 打自己的组返回 OK 且负载原样回来；④ 打别人的组回 `NOT_OWNER`（客户端映射成 `NO_ROUTE`，不是 `FAILED`）；⑤ 版本不符回 `VERSION_MISMATCH`。<br>过程中挖出并修掉 **3 个真缺陷**：1) 本模块缺 `actor/actor_runtime.xml`，发行包起不来（`ActorRuntimeResourceTest` 3 条守它）；2) `CrossServerClient` 不认识分片宿主的拒绝码（`NOT_OWNER` 等落到 `FAILED`），且只有带 `zoneId` 的重载、对分片宿主根本不可用（补了带 `groupIndex` 的重载）；3) 客户端与宿主对「谁算组」的口径不一致（前者只传 zone，后者要 `group_index`）。<br>敏感性：把 `ShardedCrossServerRouter` 的归属校验短路 → `notOwnerShouldBeRejectedWithNoRouteToThisNode` 与 `fencedShardShouldStopServing` 红。<br>**仍然没做：两个真实 JVM 的编排**（同 JVM 不能起两台同 purpose 的宿主：`ActorManager` 是进程单例，模块名 = purpose；生产里跨服本来就是进程隔离，所以「两台进程」属于运维编排，不是代码缺口） |
| **多进程端到端**（一台机器多个进程 / 多台机器各一个进程） | **已完成**（2026-12-10） | `crossserver/.../TwoProcessCrossServerTest`：真起两个 `CrossServerBootstrap` 子进程（真配置文件、真 `ServiceLoader`、真 `READY` 协议行）+ 真库 + 真控制面。两个场景：①「同机两进程」两个都注册 `127.0.0.1`、端口不同；②「多台机器」用两个不同回环地址（`127.0.0.1` / `127.0.0.2`）模拟，且调用方**只从节点目录取地址**、不假设本机。断言：每个进程 `READY shards=1`、装的是自己那一组、自有组能被跨进程调用成功、打到别人的进程回 `NOT_OWNER`。敏感性：让 `CrossServerBootstrap` 假装没找到玩法模块 → 两条用例都红，且失败信息里带着子进程真实原因「一个玩法模块都没找到」（不是干巴巴的「等 READY 超时」）。<br>局限如实写在类注释里：本机只有一个物理机器，「多台」是不同 IP 模拟的（两个进程都能被两个地址访问）；跨机网络问题不在用例范围 |
| **三进程端到端**（控制面 + 两宿主全是独立 JVM） | **已完成**（2026-12-10） | `crossserver/.../ThreeProcessCrossServerTest`：起 `WarZonePublishProcess` 子进程（自带 properties：库、`placement=true`、`grpcPort`）+ 两台 `CrossServerBootstrap` 子进程指向它。证明「跨服只依赖控制面的 gRPC 契约」——控制面的 JDBC 配置完全由它自己的文件决定，跨服侧一行不改。敏感性（正向证据）：把 `leadTimeMs`/`prepareByMs` 漏掉时用例立刻红，且消息**指名缺哪两个键**（这就是「子进程失败必须可见」的判据）。<br>不验：发布进程的**周期发布**（本用例直接往库里写快照，`tickIntervalMs` 拉到 600s），那部分由 `server-rpc` 的 `WarZonePublishProcessTest` / `PeriodicPublishDriver` 覆盖 |
| **交接的数据正确性（P1：组级交接 + 静默屏障）** | **已完成**（2026-12-10） | 交接顺序固定为 `fence → onDraining → 组级 Actor 屏障 → quiesce() → flush（重试 3 次）→ reportFlushed → releaseUnit`；`VersionSlot` 增 `drainUnit/flushUnit/releaseUnit`（槽保持 ACTIVE，只在「该期结束」才整槽收尾）；`WarZoneUnit` 增 `quiesce()` 契约（覆写 `routeActorKey` 拆桶的玩法必须覆写）。**挖出并修掉第三个真缺陷**：`onDrain` 用整版本操作实现一组交接 —— 同机同版本其它组会集体停服且不可自恢复。<br>判据：`VersionSlotTest` 3 条（按组交接只动自己、最后一组切走才整槽卸载、交接后重登记）+ `HandoffConsistencyCrossServerTest`（真两进程 + 真库：另一组零失败、在跑的 2.5 秒写必须进刷库）。<br>1:1 敏感性：**去掉屏障 → `flushed=0 / acked=1`（写丢了）**；**改回整槽 drain+unload → 另一组在一次切换里失败 8 次** |
| **交接对账（P3）** | **已完成**（2026-12-11） | 原主刷库时上报 `state_digest`（协议字段 + `cross_shard_lease.StateDigest` 列，交接前持有者记在 `PreviousNodeId`），新主装载后**先对账再注册单元**：`onLoad` 之后、`slot.registerUnit` 之前调玩法契约 `onVerifyHandoff`，不一致就 `RevertShardHandoff` 回退旧主（代次再 +1）、本地 `forget` 该组、**不注册单元**（router 因此回 `NOT_OWNER`）。这样能抓出「业务 flush 写漏了某张表」这类框架看不见的错误。<br>三条路径：**通过**（一致 → 注册单元并接客，代次只 +1）/ **不一致**（不接客 → 回退 → 旧主重新装载）/ **旧主没给摘要**（跳过对账、钩子零调用，退化路径不能被挡住）。<br>判据：`HandoffVerifyCrossServerTest` 3 条（真两进程 + 真库 + 真控制面，摘要模式由 `-Dcrossserver.test.digestMode=honest\|liar\|none` 控制）。<br>1:1 敏感性：去掉 `coordinator.revertHandoff` → 回退用例红；新主忽略对账结论照样接客 → 通过用例红；对账不通过仍注册单元 → 「不得打出 `crossserver.shard.loaded`」的日志断言红（客户端抓不到：回退已把租约拿走，router 的归属校验先回 `NOT_OWNER`）。<br>**顺带挖出并修掉 2 个真缺陷**：<br>1) 事件名含下划线违反 `Logs.checkEvent` 的「小写点分」契约，日志调用直接抛 `IllegalArgumentException` 把巡检线程打死（用例表现为超时）—— 统一改成 `crossserver.shard.flush.failed` 这类点分形式；<br>2) 交接完成后旧主手里一组不剩，而「空租约表仍判过期」+「空分片心跳不推进续租时钟」让它被误自裁、`onLocallyFenced` 把已 `UNLOADED` 的槽也忘掉，于是对命名了组的请求从 `NOT_OWNER` 退化成 `VERSION_MISMATCH`（游戏服只对 `NOT_OWNER` 刷新路由 ⇒ 永远打到旧进程）—— `LeaseRegistry.leaseStaleLocally` 空表直接不算过期，`CrossShardCoordinator` 空分片心跳后 `markRenewOk` |
| **交接（手工切主）端到端** | **已完成**（2026-12-10） | `crossserver/.../SwitchoverCrossServerTest`：两真进程 + 真库 + 真控制面。断言顺序即真实时序：① 切主请求被接受且**只**置 `MIGRATING`（代次不推进）；② 原主下一次续租收到 `DRAIN` → 停接客（调用变 `NOT_OWNER`）；③ 刷库上报后租约交给新主且**代次 +1**、原主那把消失；④ 新主装载并开始服务；⑤ 另一组不受影响；⑥ 原主进程仍活着（只不服务那一组）。<br>**挖出并修掉 2 个真缺陷**：<br>1) `ShardedCrossServerRouter` 在版本槽 `UNLOADED` 时回 `VERSION_MISMATCH` —— 交接把某版本最后一组切走后，原主立刻回「已卸载」，而游戏服只对 `NOT_OWNER` 刷新路由 ⇒ 只能等后台 30 秒刷新；改为 `NOT_OWNER`（「本进程根本没这个版本」仍是 `VERSION_MISMATCH`）。<br>2) `JdbcShardLeaseStore` 续租时只认**承载方案**里的 owner —— 切主后方案没重发，新主下一次续租被拒并被 `FENCE`，**交接做废**；改为「本节点已持有且代次 ≥ 方案的代次」时允许续租（方案=意图，租约=事实，事实上限可以更高；原主仍抢不回来）。<br>敏感性：改回 `VERSION_MISMATCH` → 路由用例与交接用例各红一条；去掉续租例外 → `holderAfterHandoffShouldStillRenewEvenIfPlanStillNamesTheOldOwner` 红 |
| **四进程端到端（控制面 + 两跨服宿主 + 游戏服路由）** | **已完成**（2026-12-11） | `crossserver/.../FourProcessEndToEndTest`：四个**独立 JVM**全起真进程（`WarZonePublishProcess` 控制面 + 两台 `CrossServerBootstrap` + `GameServerCrossCallProbe` 游戏服），游戏服侧走**与生产同一装配路径**（`CrossServerRouterGateway`：`PeerWarZoneFeed` → 战区快照 → 组快照 → 承载方案 → 节点目录），热路径零控制面 RPC。断言：① 两个宿主是不同 pid、各自只装自己那组；② 游戏服按方案把两组分别打到 A / B，负载原样回来；③ 手工切主后被点名的组由 A 回 `NOT_OWNER`（拒绝码原样透传，网关不吞成 `FAILED`）；④ 网关只在 `NOT_OWNER` 上触发刷新、1 秒内最多一次，**绝不自动重发原请求**（非幂等操作）；⑤ 刷新后同一组打到 B 且代次 > 切主前；⑥ 另一组不受牵连、原主进程仍活着。<br>**挖出并修掉 1 个真缺陷**：`PlacementControlService` 的刷库上报 / 应急强切 / 回退三条改主路径只改了**租约**，没按设计 §4.2 第 3 步**重发承载方案** —— 游戏服刷新后读到的方案仍写着旧主，表现为「切主成功，但流量永远回不来」（`LeaseWatchdog` 的自动接管路径本来就有重发，手工路径漏了）；三条路径统一走 `republishFailure(...)`，重发失败时把「方案重发失败、路由不会自动刷新」原样写进响应 `message`。<br>敏感性：把 `republishFailure` 短路成 `Optional.empty()` → `PlacementControlHandoffRepublishTest` 两条全红（读回方案仍指 `cross-1`）；恢复后 `crossserver` 合计 **72 条全绿**、`server-rpc` **255 条全绿**、`mainserver` 跨服/战区相关 **87 条全绿** |
| 跨服侧三通道回源（`PeerGameServerGateway`） | **已完成**（2026-12-10） | `crossserver`：`GameServerEndpoint` / `GameServerEndpoints` / `PeerGameServerGateway` / `MailDelivery`；`WarZoneUnitContext.gateway()` 把网关递到玩法；配置键 `gameServer.zone.<id>` / `gameServer.default`（写错启动期报错）。通道 A 走 `user.mail.deliver`（`DELIVERED`/`DUPLICATE`/`REJECTED`/`UNREACHABLE`，**不可达不抛异常**、**DUPLICATE 算已结算**）；通道 B 走任意 operation（对端拒绝 → future 异常完成并带原因码，**超时不折成成功**）；通道 C 短超时可丢。用例：`PeerGameServerGatewayTest` 12 条（**起真 gRPC 对端**）+ `GameServerEndpointsConfigTest` 5 条；三次 1:1 敏感性（把不可达当已投递 / 不区分 `DUPLICATE` / 把 `gameServer.*` 解析放到问题汇总之后，各只红对应的一条或两条）。`crossserver` 合计 **71 条全绿**（含 9 条真库用例） |
| **P4 四条多 JVM 端到端验收场景** | **已完成**（2026-12-11） | 四条场景逐条对应：① 活动路由精确命中与两组隔离 → `crossserver/.../FourProcessEndToEndTest`；② 自动接管（`ownerEpoch + 1`）与手工优雅切回 → `LeaseWatchdogTest` + `PlacementControlHandoffRepublishTest` + `SwitchoverCrossServerTest`；③ 跨服砍价通道 B（在线串行实时到账 / 同 `commandId` 判重 / 离线转邮件可领取 / 邮箱不可用明确拒绝）→ `BargainChannelBEndToEndTest`（4 条）；④ GM 规则生成 → 局部微调 → 预览 `WarZoneDiff` 与承载落点 → 发布生效 → `GmRuleToPublishEndToEndTest`（3 条，含 1:1 敏感性注入）。2026-12-11 复跑：15 条全绿（真库用例用 `-Dwarzone.db.properties` / `-Dplatform.db.properties` 的绝对路径） |

**结论**：P4 的五项基础设施（发行、游戏服路由、回源三通道的两个方向、GM 工作台含页面、
承载/租约真实库契约）已经可用；**四条多 JVM 端到端验收场景**已于 2026-12-11 全部跑通并纳入回归：
① 活动路由精确命中与两组隔离（`FourProcessEndToEndTest`）；② 自动接管 `ownerEpoch + 1` 与手工优雅切回零数据丢失
（`LeaseWatchdogTest` / `PlacementControlHandoffRepublishTest` / `SwitchoverCrossServerTest`）；
③ 跨服砍价通道 B 全链路（`BargainChannelBEndToEndTest`）；④ GM 规则生成 → 局部微调 → 预览 → 发布（`GmRuleToPublishEndToEndTest`）。

---

## 12. 给执行 AI 的硬性注意事项与防踩坑清单

执行本方案的任何 AI 在动手前与提交前，必须逐条核对以下仓库硬约束（每条都有真实踩坑历史，不是风格建议）：

### 12.1 构建与环境
1. **JDK 版本**：本机默认 `JAVA_HOME` 为 JDK 11，编译目标为 **JDK 25**。每个新开 shell 必须先设：
   ```powershell
   $env:JAVA_HOME = 'C:\Users\dell\.jdks\ms-25.0.4.1'
   $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
   ```
2. **模块安装顺序**：改完 `misc` / `actor-virtual` / `server-rpc` 后必须先 `mvn -B -pl <被改模块> install`，再编译测试下游模块（下游读的是本地仓库里的 jar，不是源码）。
3. **验证 javadoc（防增量构建掩盖 doclint 失败）**：凡涉及新增类/改 javadoc，不能只看增量 `mvn install` 的 `BUILD SUCCESS`，必须确认构建日志里有该模块的 `javadoc:jar` 输出（必要时对该模块先 `clean` 再 `install`）。
4. **PowerShell 编码红线**：
   - 优先使用 `view` / `edit` / `create` 工具读写文件，**严禁**用 `Get-Content ... | Set-Content -Encoding utf8` 回写文件（PS 5.1 会按 ANSI 误读 UTF-8 并加 BOM 毁掉源码）；
   - 不要改 `[Console]::OutputEncoding` 为 UTF-8 后跑 Maven；
   - `.sh` 脚本必须严格 **LF** 行尾（禁止 CRLF）。

### 12.2 编码、注释与依赖红线
5. **`.java` 文件禁止 Markdown**：javadoc 与注释中用 `<b>`、`{@code}`、`{@link}`、`<p>`、`<ul><li>`，**严禁**出现 `**粗体**`、反引号、Markdown 表格或 `##` 标题。
6. **中文引号禁止用 ASCII `"`**：Java 字符串与注释里的中文引号一律用 `「」`，避免提前截断字符串字面量。
7. **禁止 `{@link}` 指向尚未创建的类**：分步落地时先用 `{@code}`，等类建好再改 `{@link}`，否则 `mvn install` 的 doclint 会失败。
8. **全局禁用 `synchronized`**：一律用显式 `ReentrantLock`，并在注释写清它与哪条路径互斥。
9. **禁止 `System.out.println` 打业务日志**：日志统一走 SLF4J / `LogSink` 结构化事件；仅协议输出行（如 `READY` / `STOPPED`）允许直写流，且必须写注释说明理由。
10. **严格禁止旧工程痕迹**：`game-platform/**` 下的源码、注释、文档、SQL、文件名中，严禁出现任何源自旧参考工程的包名、产品名、公司名、原工程归属措辞或内网 IP（具体禁用列表与验收扫描命令见仓库根 `copilot-instructions.md` §一·二，收尾前必须确认两条扫描命令命中数均为 **0**）。
11. **许可证红线**：新建 `game-platform/crossserver` 不得引入未声明 `<licenses>` 或 GPL-2.0-only 依赖（如 MySQL Connector/J）；版本统一放在 `game-platform/pom.xml` 的 `<dependencyManagement>`，子模块只声明选了谁与理由，不写 `source`/`target`，不覆盖 `annotationProcessorPaths`。

### 12.3 数据库、协议与测试红线
12. **事务边界不可越线**：跨服高频玩家交互代码（`WarZoneUnit` 业务读写）**禁止**调用 `Jdbc.inTransaction`；仅控制面与极低频分片切换/归档允许受控短事务，且事务内严禁夹带 RPC 调用。
13. **主键与写模式守卫**：业务主键禁用 `AUTO_INCREMENT`；每加一张表必更新 `10-platform_warzone.schema.sql` + `docs/reference/database-schema.md` + `PlatformWriteModes`，并跑通 `StorageModeCoverageTest`。
14. **JUnit 兼容**：新写用例遵循父 pom 钉定的 JUnit 版本约束，不使用高版本独有而父 pom 不提供的断言 API；时间相关用例一律注入 `Clock` / `basisMs`，禁止靠 `Thread.sleep` 赌时序。
15. **防回归测试必须做 1:1 敏感性验证**：每条关键不变量用例（`GROUP_PLACEMENT_SPLIT`、租约自我 Fence、通道 B `commandId` 幂等、优雅切主先刷库后移交），都必须临时注入缺陷确认对应测试变红再还原，且**还原后清 `target/classes` 确认重新编译**。
16. **禁止修改现有冻结语义**：不得改动 `warzone.proto` / `peer.proto` 既有字段号；不得让跨服默认开启（`mainserver` 侧默认不配置 `-D` 即不启用路由网关，只打一行 INFO）；不得破坏 `gm` 的独立 Boot 父 pom 结构。
