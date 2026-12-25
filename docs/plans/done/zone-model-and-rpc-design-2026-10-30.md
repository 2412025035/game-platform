# 公共区服模型、战区规则与服务器间调用契约（M01 + W01 + RPC01，2026-10-30）

任务书 §4.1 第 3 行、§8、§10 的设计交付物。**本轮只做设计**：不新增模块、不改代码、不引依赖。
标「建议」的是本文档的主张；标「待确认」的是必须由后续实验或业务拍板的。

> **状态（2026-12-14）**：设计已落地，§4 的待确认项已全部定案（见 §4 表格），节点目录统一读模型与地址一致性检查也已完成。

## 0. 范围与前置

| 项 | 本轮结论 |
|---|---|
| 新模块 | 建议 `game-platform/misc`（`com.zyd.game:misc`，包 `com.zyd.game.misc.zone`），只依赖 JDK + `base-util`。**不**依赖 engine/engine-api/mainserver/外部构件 |
| 与 RPC 的关系 | `misc` 只放领域模型与契约；gRPC 端点在 `game-platform/server-rpc`（RPC02 再建）。`misc` **不**依赖 gRPC |
| 与旧库的关系 | 旧库的 `Host:Port` 判本机、`zoneResourceId` 合服映射**只作为兼容适配的输入**，不进入新模型的身份定义 |
| 本轮不做的 | 不实现算法、不建模块、不改 `msConfig.xml`、不碰 `User`/`Session`/DB |

## 1. M01：先分开四个概念

### 1.1 概念与字段

| 概念 | 建议类型 | 关键字段 | **不是**什么 |
|---|---|---|---|
| 逻辑区服 | `ZoneDefinition` | `zoneId:int`（稳定身份）、`name`、`openTimeMs`、`status`（OPEN/CLOSED/MAINTENANCE）、`resourceId:int`（所属合服单元） | 不是进程地址；不是战区编号；`status` 变化不改身份 |
| 合服/资源单元 | `ZoneResourceDefinition` | `resourceId:int`、`zoneIds:int[]`（成员逻辑服，**有序且稳定**） | 不因换端口/换主机/换进程而改变 |
| 战区 | `WarZoneRef` | `purpose:String`、`periodKey:String`、`groupIndex:int` | 不是「全局唯一的区服归属」；同一 zone 在不同 purpose 下可在不同战区 |
| 承载节点 | `NodeRef` | `role`（GAME/CROSS/GM…）、`instanceId`、`generation:long`、`host`、`port` | **不进战区规则**；地址变化不触发重新分战区 |

`periodKey` 的格式由规则决定（例如 `2026-W45` 或 `2026-11-02T10:00+08:00`），
但**必须是字符串且可排序**：它出现在 `WarZoneRef` 与持久化记录里，不能是数组下标。

### 1.2 身份 vs 地址：迁移边界

| 旧库行为 | 新模型的位置 | 迁移方式（建议） |
|---|---|---|
| `HostPort4MainServer` 与 `Host:TCPSeverPort` 逐字比较，决定「哪些区服属于本机」 | **不进**模型。属于「本机装载哪些区服」的**组合根决策** | 由组合根把「本机负责的 zoneId 集合」显式传给区服加载器；旧比较逻辑留在 `mainserver` 的兼容适配里，直到 T07 清理 |
| `zoneResourceId` 表示合服资源 | 进入 `ZoneResourceDefinition`（**保留字段名与语义**） | 先原样读出、原样比对；新增 `ZoneDirectorySnapshot` 时同时给 `zoneId → resourceId` 与反向索引 |
| 战区 tag 存在 `WarZoneConfig.tag` | 映射为 `purpose`，但**不做枚举** | 配置数据照旧；代码里只按字符串处理，禁止在框架内硬编码玩法 tag |
| 节点地址来自心跳库（`HeartbeatDbManager`） | 成为 `NodeRef` 的**来源之一**（适配器） | RPC01 之后由 `server-rpc` 的发现适配器读；`misc` 不认识心跳库 |

### 1.3 类型草图（设计级，非实现）

```java
package com.zyd.game.misc.zone;

/** 逻辑区服：稳定身份。状态可改，身份不可改。 */
public record ZoneDefinition(int zoneId, String name, long openTimeMs, ZoneStatus status, int resourceId) {}

public enum ZoneStatus { OPEN, CLOSED, MAINTENANCE }

/** 合服/资源单元：成员有序，内部不可拆散。 */
public record ZoneResourceDefinition(int resourceId, List<Integer> zoneIds) {}

/**
 * 目录快照：<b>不可变</b>，带版本号。所有战区计算只吃它，不读实时库。
 * 并发：构造后只读；不持有 DB/Redis/User 对象。
 */
public record ZoneDirectorySnapshot(long directoryVersion, List<ZoneDefinition> zones,
                                    List<ZoneResourceDefinition> resources) {
    public ZoneDefinition zone(int zoneId) { ... }          // 未知 → 抛，不返回 null
    public int resourceOf(int zoneId) { ... }
}

/** 战区身份：用途 + 周期 + 组号。发布版本号<b>不在</b>这里（它属于发布记录）。 */
public record WarZoneRef(String purpose, String periodKey, int groupIndex) {}

/** 已发布结果：不可变、带摘要、带生效区间。 */
public record WarZoneSnapshot(String purpose,
                              long snapshotVersion,
                              long directoryVersion,
                              long ruleVersion,
                              long effectiveFromMs,
                              long effectiveToMs,      // 开区间；-1 表示「直到下一个版本」
                              List<WarZone> warZones,
                              String digest) {}

// 实现备注（2026-12-14 对账）：快照不带「替代了哪个版本」的字段。替代关系由发布记录的
// Revision（单调递增）+ Forced（强改留痕）+ 上一版本被落成的 EffectiveToMs 表达；
// 快照本身也不携带排除清单（排除原因留在预览 PartitionPlan.exclusions 里）。

public record WarZone(WarZoneRef ref, List<Integer> zoneIds, List<Integer> resourceIds) {}

/** 查询：只读，不启动引擎、不连库。 */
public interface WarZoneQuery {
    WarZoneSnapshot snapshotFor(String purpose, long atMs);        // 无结果 → 抛 NotPublished，不返回空
    Optional<WarZoneSnapshot> latestFor(String purpose);
    List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs);
    WarZoneRef warZoneOf(String purpose, long atMs, int zoneId);   // 反向索引
}

/** 发布：自动与人工<b>共用</b>同一个入口。 */
public interface WarZonePublicationService {
    PartitionPlan preview(WarZoneRule rule, ZoneDirectorySnapshot directory, long basisMs);
    PublishResult publish(PartitionPlan plan, long expectedRevision);  // 冲突 → 返回当前修订，不覆盖
}
```

### 1.4 可断言的不变量

1. `ZoneDirectorySnapshot` 里 `zoneId` 唯一；`ZoneResourceDefinition.zoneIds` 不跨单元重复。
2. `WarZoneSnapshot.warZones` 内每个 `zoneId` 在该 purpose 下**恰好出现一次**；被排除的服必须有 `exclusionReason`。
3. `snapshotFor(purpose, atMs)` 的结果区间**不含糊**：同一 purpose、同一时刻最多一个版本可用。
4. `digest` 是对成员（含 `WarZoneRef`、排序后的 `zoneId`）的规范化编码做的摘要；
   **同一版本在任何进程算出的摘要相同**。
5. 所有「当前时间」都来自显式参数（`basisMs` / `atMs`），类型里不出现 `System.currentTimeMillis()`。

## 2. W01：战区规则第一版（规则做小，契约完整）

### 2.1 用途（purpose）

- 用途是**配置数据**（`ranking`、`cross_event` 是示例，不是枚举）；
- 不同用途可以给出**不同的成员划分**，同一用途内部**不允许重叠**；
- 同一业务若需要「同一用途的两套划分」，应当**拆成两个 purpose**，不引入可变全局「当前战区」。

### 2.2 两种策略与统一流水线

```text
目录快照 → 按合服映射归一 → 筛选（状态 / 最低开服天数）
        → 按隔离条件分桶（地域/渠道，仅当规则显式声明）
        → 分组（显式名单 或 开服时间排序+组大小）
        → 校验（§2.3）
        → 预览（PartitionPlan）
```

| 策略 | 输入 | 约束 |
|---|---|---|
| `EXPLICIT_LIST` | 管理员给的 `zoneIds` 分组 | 校验不存在的服、重复归属、遗漏、跨隔离域混组、合服单元被拆散 |
| `OPEN_TIME_GROUPED` | 筛选条件 + `groupSize` + 排序规则 | 排序键 `(openTimeMs, zoneId)`，**并列用 zoneId 兜底**；不足一组按 `remainderPolicy` 处置（`DROP` 必须显式配置并在预览里标出，默认 `REJECT`） |

**基准时间**：开服天数按 `basisMs`（建议取 `effectiveAt`）判断，**不按任务实际运行时刻**。
理由：提前一天准备时，用运行时刻会把「活动开始时已满足开服天数」的服错误排除（任务书 §8.4）。

### 2.3 校验错误（每一种都要能指名到 zone/组）

| 码 | 含义 | 处置 |
|---|---|---|
| `UNKNOWN_ZONE` | 目录里没有这个 zoneId | 拒绝发布 |
| `DUPLICATE_ASSIGNMENT` | 同一 zone 出现在两个组 | 拒绝 |
| `MISSING_ZONE` | 符合条件的 zone 没被分配 | 拒绝（显式名单）；自动策略应不可能出现 |
| `MERGE_UNIT_SPLIT` | 同一 `resourceId` 的 zone 被分到不同战区 | 拒绝（任务书 §8.1 建议） |
| `ISOLATION_VIOLATION` | 一个组里混了不同隔离域 | 拒绝 |
| `GROUP_SIZE_MISMATCH` | 组大小不等于配置（末组除外） | 拒绝或按 `remainderPolicy` |
| `EMPTY_GROUP` | 空组 | 拒绝 |
| `BASIS_TIME_INVALID` | `basisMs` 不在允许窗口（例如早于目录版本时间） | 拒绝 |

**预览必须列出**：每个组的成员、被排除的服及原因、与上一版本的差异（新增/移除/换组）。

### 2.4 版本身份与摘要

- `snapshotVersion` 每个 purpose 单调递增，由**持久化侧**分配（不是 JVM 计数器）；
- `digest` 计算输入：`purpose` + `periodKey` + 排序后的 `(groupIndex, zoneId)` + `directoryVersion` + `ruleVersion`；
  输入相同 → 摘要相同；成员变一个 → 摘要必变；
- **同一版本不原地修改**：改安排 = 发布新版本，历史版本只读。实现上不是用 `supersedes` 指针，
  而是 `warzone_publication.Revision` 单调递增 + `Forced` 标记强改 + 上一版本的 `EffectiveToMs`
  被 `EffectiveWindows` 落成新版本起点（`db/schema/10-platform_warzone.schema.sql`）；

### 2.5 预览 vs 发布

| 动作 | 副作用 | 谁能做 |
|---|---|---|
| `preview` | 无（纯计算，返回 `PartitionPlan` + 差异） | 任何有目录快照的进程 |
| `publish` | 写一条不可变发布记录（可 `effectiveFrom` 在未来） | 受控发布角色；靠**存储侧**版本比较，不靠 JVM 锁 |

### 2.6 验收（对应任务书 §8.3 的 W01–W03 用例）

确定性排序、多个用途、合服归一、重复/遗漏、未到开服条件、末组不足、时区与跨日边界、
自动重复执行、人工指定覆盖未来安排、竞争发布、节点错过通知、重启恢复、未来版本提前读取、
活动跨版本保持原成员、无结果时明确不可用。

**时间相关用例注入 `Clock`/`basisMs`**，不靠 sleep 或等到真实某一秒。

## 3. RPC01：旧调用盘点与分类

### 3.1 盘点（全部来自本轮源码实测）

| # | 旧机制 | 真实调用点 | 本地消费者 | 失败语义（现状） | 分类 | 新协议映射（建议） |
|---|---|---|---|---|---|---|
| 1 | `RMIProvider.registerForAllZone(REMOTE_ZONE_EVENT, …)` | 唯一调用点在 `rmi/RemoteZoneEventService.init()` | **无**（`dispatchEvent` 零调用方；`init()` 本身也**零调用方**） | 该服务**从未注册**（见下方「关键发现」） | **命令（跨区服事件）**，当前**未接线** | `ZoneEventService.SendEvent(zoneId, eventType, payload, commandId)`；入站后投递到目标 zone 的唯一所有者，响应只表示「已接受」 |
| 2 | `RemoteZoneEventService.dispatchEvent` | 同上（本地/远程二选一） | 无 | 本地直调 `RemoteZoneEventRMIServiceImpl`；远程走 `RemoteZoneEventRMIClientGroup`（心跳库寻址） | **命令** | 同一个 `SendEvent`；**本地与远程走同一入口**，禁止「远程有序、本地旁路」 |
| 3 | `RMIProvider` 服务端注册（`newDbHeartbeatRMIServer`） | `RMIProvider.register(...)`：`KuRMIFacade.bind` + 心跳库写 | — | **端口被占 → 启动失败**（`ExportException: Port already in use`） | **服务发现** | `NodeRef` 的来源适配器；gRPC 不自带服务发现 |
| 4 | `RMIClientGroup`（心跳库寻址 + 代理缓存） | 外部的 `RemoteZoneEventRMIClientGroup`；**我们自己的 `RMIClientGroup` 零引用** | 无 | 查不到 → 返回替身对象（失败延后到调用） | **服务发现 + 客户端缓存** | `server-rpc` 的地址解析 + 每节点 Channel 复用；**删除我们那份重复实现**（S02） |
| 5 | `UserService.runJobGlobal` → `MyRequestExecutor.sendJob2UserGlobal` → `UserSerializableRunnable` | `user/UserService:379`（**本仓库零调用方**） | 无 | 原注释承认可能丢任务；`canDrop` 由业务给 | **不可丢任务（若纳入交付）** | 持久化 outbox + 幂等 inbox；gRPC 只作投递通道 |
| 6 | `DefaultUserJobClientRMIRegisterFacade.register` | 由**外部的 userjob 客户端** `UserJobSessionRMIServiceImpl._init()` 调；客户端由 `MyRequestExecutor` 装配（`MyRequestExecutor:64`） | 间接（外部链路） | 注册失败 → **启动失败**（实测见下） | **服务发现/注册** | 随 T05-E 一起退出；新方案用 `server-rpc` 的节点注册 |
| 7 | 区服心跳写库（`ZoneManager.heartBeat` → `ZoneLoader.keepHeartbeat`） | 每 `heartbeatPeriodMS` | 是（在线人数/状态） | 失败只记 ERROR，不影响主流程 | **可丢事件（周期上报）** | 先保留直连 DB；若要 RPC 化，走 `ReportNodeStatus`（幂等、可丢） |
| 8 | 区服重载/全局区服监听（`GlobalZoneManager` 的 reload 调度） | 每 60s | 是 | 失败记日志，保留旧值 | **查询 + 本地缓存** | 目录查询 `GetDirectory`（带 `directoryVersion`） |

**关键发现（本轮实测，纠正上一版判断）**：

- 本仓库**运行时真正 bind 的 RMI 服务只有一个**：userjob 客户端的踢人回调
  （`UserJobSessionRMIServiceImpl._init()` → `DefaultUserJobClientRMIRegisterFacade.register()` →
  `RMIProvider.register()` → `KuRMIFacade.bind`）。证据：
  `platform-results/2026-10-29_startup-failure/03-mode-rmi.log` 的异常栈
  （`SimpleRMIServer.bind` ← `HeartbeatRMIServer.bind` ← `RMIProvider.register` ←
  `DefaultUserJobClientRMIRegisterFacade.register` ← `UserJobSessionRMIServiceImpl._init`），
  被代理对象的方法签名是 `kickOutJobSessionRemotely` / `kickOutCallback`。
- **`REMOTE_ZONE_EVENT` 从未注册**：`RemoteZoneEventService.init()` 在本仓库零调用方；
  `dispatchEvent` 同样零调用方。它和 `runJobGlobal` 一样是「给别的模块用的出口」。
- 因此**调用频率与失败率在本仓库测不到**（只有一次「端口被占导致启动失败」的失败面证据）。
  按任务书要求标**待核查**，补证方式：① RMI 服务端的调用计数
  （`StatInvokeBehaviorRemoteObjectMonitor`，自有引擎下被 R00 关掉）；② 心跳库里的服务表；
  ③ 外部模块负责人确认。

### 3.2 四类流量与边界（第一版）

| 类型 | 第一版承载 | 明确不做 |
|---|---|---|
| 查询（目录/战区/节点状态） | 异步 unary + 有限 deadline + 按版本缓存 | 不在每条玩家请求上远程查战区 |
| 命令（区服/用户状态变更） | 有类型 RPC → 状态所有者 Actor；区分 ACCEPTED / COMPLETED | 不在回调线程直接改状态；不传 Runnable/Java 序列化图 |
| 可丢事件（心跳、状态上报） | 直接上报或 unary；丢了下一轮补 | 不做持久化积压 |
| 不可丢任务（奖励/结算） | outbox/inbox + 幂等键 | 不承诺端到端 exactly-once |

### 3.3 与 T05-E / T06 的边界

- 一条状态修改命令**只选一条传输**（不双写 RMI+gRPC）；RPC 超时**不自动改走 RMI** 重发；
- RPC04 与 T05-E 同批：Actor 唯一写入、重复投递、响应丢失、离线接收、节点迁移、过期路由各自要有判据；
- RPC05 才删 RMI 接线与 DTO；对端未迁移完不删。

## 4. 待确认与 RPC02 前置实验

| # | 待确认 | 为什么不能现在定 | 怎么定 |
|---|---|---|---|
| 1 | 合服单元是否允许在某些用途里按原始逻辑服拆分 | **已定（2026-12-14，用户拍板）**：允许，但默认拒绝、按用途显式打开 | 落在 `WarZoneRule.allowsMergeUnitSplit()`（默认 `false`）；`warzone_rule.AllowMergeUnitSplit` 列配置。跨服设计的「合服单元不拆散」硬不变量仍默认成立 |
| 2 | `remainderPolicy` 默认值 | **已定**：不给默认值，`OPEN_TIME_GROUPED` 必须显式填（`WarZoneRule` 构造校验 + `JdbcWarZoneRuleSource` 缺列即报错） | 代码：`RemainderPolicy` 三个值语义不同（`REJECT` / `ACCEPT` / `DROP`），替你选会静默改结果 |
| 3 | 发布记录存哪（现有配置存储？新表？） | **已落地**：`platform_warzone` 下的 `warzone_publication` / `warzone_publication_zone` / `warzone_publication_resource` 等表 | 代码：`JdbcWarZoneStore` 读写这些表；版本比较在存储侧完成 |
| 4 | gRPC/protoc/protobuf 版本组合 | **已落地**：gRPC 1.86.0 + protobuf 4.36.2 + netty 4.2.22.Final（2026-12-25 由 1.84.1/4.2.20 升级，DEP02 第八组原为 1.84.1/4.2.20） | 代码：`pom.xml` 的 `grpc.version`；Boot 模块用 `grpc-java.version` 覆盖 Boot BOM；实际用 `grpc-netty`（不是 shaded），跨服 `peer.proto` 往返用例已跑 |
| 5 | 节点发现是否沿用心跳库 | **已落地**：用 `cross_node_registry` 表 + 注册/心跳 upsert（代次只前进），静态节点表与运行时快照有 `crossCheck` | 代码：`JdbcCrossNodeStore` / `CrossNodeStore` / `NodeRegistrySnapshot.crossCheck` |
| 6 | 调用频率与失败率 | **不再考虑（2026-12-14，用户拍板）**：旧 RMI/userjob 机制已全部删除，没有可迁移的流量 | — |

## 5. 与后续任务的接口

- **M02**：按 §1.3 建 `game-platform/misc`，先只做 `ZoneDefinition`/`ZoneDirectorySnapshot`/`WarZoneQuery` 的只读实现 + 三类消费样例（游戏服/跨服/GM），
  验收：测试样例 classpath **不含** mainserver、旧引擎、旧公共库，不启监听端口。
- **W02/W03**：按 §2 实现两种策略 + 预览 + 发布；W03 的周期任务与人工发布共用 §2.5 的入口。
- **RPC02**：只做通信底座（两个独立 JVM 往返、超时/过载/关闭），**不改用户注册主链**。
- **RPC03**：落地 `GetDirectory` / `GetWarZoneSnapshot` / `PublishWarZoneVersion`。
- **T05-E**：命令类替换 `REMOTE_ZONE_EVENT` 与 `runJobGlobal` 时，按 §3.1 的映射表逐条对照。
