# 故障恢复模式与自动回切 / 进程恢复设计

状态：**✅ 设计已评审确认（2026-12-27，§9 七项全部定稿）；待实施 R1–R5；未改代码**。
关联：
- `docs/plans/done/cross-server-sharding-design-2026-12-07.md`（跨服租约、租约过期自动接管、`ownerEpoch`）
- `docs/plans/done/m1-control-plane-drain-design-2026-12-24.md`（`control-plane`、`game_unit_lease` 排空/切主）
- `docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md`（统一编排、发布状态机、自动熔断）
- `docs/plans/todo/process-group-canary-design-2026-12-24.md`（控制面统一归属目标形态）
- `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md`（`A6-4` 混沌与故障语义）

> 本文只确定「故障之后做什么、由谁做、做到什么程度」以及可配置的恢复模式；不改变租约/`ownerEpoch`
> 这几个安全底座。核心原则：**模式只决定“是否自动动作”，永远不能关闭 epoch 栅栏、请求代次校验与 fail-closed。**

## 0. 背景与目标

### 0.1 现状事实

| 能力 | 现状 | 缺口 |
|---|---|---|
| 跨服分片自动接管 | `LeaseWatchdog.tick` 对 `cross_shard_lease` 过期 + `failoverGraceMs` 自动 `forceSwitchover`（`ownerEpoch+1`）并 `republishOwner` | **自动切回（failback）不存在**；原主恢复后长期由备机超配运行，需人工迁移 |
| 游戏服单元接管 | `control-plane` 提供 `begin-drain / complete-handoff / rollback / force-handoff`（M1） | 没有自动失联接管；进程宕机依赖人工 |
| 进程恢复 | 依赖部署环境人工或外部手段，仓库内无监督策略 | 没有统一的自动重启、退避、崩溃循环（crash-loop）隔离与启动对账协议 |
| 恢复模式控制 | 只有一组启动/配置参数（`leaseTtlMs`/`failoverGraceMs`/`watchdogIntervalMs`/`failoverBatchSize`） | 不能在故障时按范围选择「不接管、不恢复进程」等模式；无运行时审计与状态视图 |
| 节点状态 | `cross_node_registry.Status` = `UP / DRAINING / DOWN`；`Generation` 区分进程代次 | 缺少 `RECOVERING`（重启中）/ `QUARANTINED`（崩溃循环隔离）/ `HELD`（人为冻结）等恢复态 |

### 0.2 目标

1. **可配置恢复模式**：按范围（全局 / 用途 / 组 / 单元 / 节点）选择：
   - 是否自动获得控制权（`AUTO_FAILOVER` / `MANUAL` / `HOLD`）；
   - 是否自动恢复进程（`AUTO_RESTART` / `MANUAL` / `HOLD`）；
   - 是否自动切回（`AUTO` / `MANUAL` / `OFF`）。
   - 其中 `HOLD` 即「**不获得控制权，也不恢复进程**」：只告警、保持现场，等待人工处理。
2. **自动回切**：原属节点恢复健康并稳定后，按条件自动把资源优雅迁回首选归属，不再依赖人工切回；同时防抖动、防二次中断。
3. **进程自动恢复**：受监督进程异常退出后按策略自动重启；启动后先对账再服务，不抢不属于自己的租约。
4. **安全底座不变**：模式控制只在控制器/监督器动作前生效；代次栅栏、CAS 条件更新、`NOT_OWNER`/Fail-closed、审计永远生效。

### 0.3 非目标（本文不做）

- 不做房间/对局状态的热迁移（房间仍是内存态；硬故障后按现有语义 `ROOM_NOT_FOUND`，客户端重进/重配）。
- 不改协议线格式、不改 `ownerEpoch`/租约条件更新的正确性语义、不引入跨库事务。
- 不做跨机房容灾、DB/Redis 自身高可用、自动扩缩容。
- 不自动清理数据、不自动回滚版本；发布回滚仍走 M3 发布状态机。
- 不把控制面变成进程启动器唯一依赖：控制面不可用时，已运行租约与已缓存模式仍生效（见 §7.4）。

## 1. 概念模型

### 1.1 资源（Resource）

统一抽象「可被归属、可恢复」的对象，两个现有适配器：

| 资源类型 | 实例键 | 租约表 / 状态 | 现有切换路径 |
|---|---|---|---|
| 跨服分片（SHARD） | `(purpose, snapshotVersion, groupIndex)` | `cross_shard_lease`（`ACTIVE/MIGRATING/RELEASED`，`OwnerNodeId` 字符串，`OwnerEpoch`，`LeaseExpireAtMs`） | `beginSwitchover` → `completeHandoff`；紧急 `forceSwitchover` |
| 游戏服单元（UNIT） | `unitId`（`ZoneUnitId`） | `game_unit_lease`（`ACTIVE/DRAINING/FLUSHED/FENCED`，`OwnerNodeId` int，`OwnerEpoch`，`LeaseExpireAtMs`） | `control-plane` `begin-drain → complete-handoff`；`force-handoff` / `rollback` |

统一用一个**恢复控制器**（Recovery Controller）做决策；具体搬迁仍调用现有安全路径，不复制第二套切主逻辑。

#### 1.1.1 模块迁移语义优先（2026-12-27 评审确认）

通用恢复控制器只回答「**要不要**做恢复动作（接管 / 回切 / 重启）」；「**现在能不能切、要不要等对局结束、超时能否强切**」
一律**以资源所属模块自身的迁移/排空需求为准**，通用层不设统一的强制打断开关：

| 模块 | 自身迁移语义（示例） | 通用控制器必须遵守 |
|---|---|---|
| 跨服房间（`ddz-room`） | 有活跃对局/房间时不能被强制打断；优雅切主需房间模块完成排空或明确判定可切 | 模块返回「暂不可切」→ 延后重试；不得以超时为名强切（除非模块自己声明允许） |
| 跨服匹配（`ddz-match`） | 无状态，队列在 Redis，可快速排空/切换 | 模块允许即直接走现有切换路径 |
| 游戏服单元（UNIT） | 有在线用户/进行中对局；排空语义由模块/单元控制面（`DrainCoordinator`/`FlushRegistry`）决定 | 复用现有 `beginDrain → completeHandoff` 的模块判定；`force-handoff` 仅模块/人工显式允许时使用 |

实现上，资源模块通过适配器声明自己的约束（建议接口 `RecoveryConstraint`：`canSwitchNow(resource)`、`drainTimeoutMs()`、
`timeoutAction = ABORT | FORCE`，`FORCE` 仅在模块显式返回时才生效）；控制器在每次接管/回切前先询问模块。

### 1.2 故障事件（Failure）

| 事件 | 来源 | 判定 | 说明 |
|---|---|---|---|
| `PROCESS_EXIT` | 本机监督器（观察到进程退出/被杀/OOM） | 本机权威 | 最可靠；可缩短等待（若策略允许），但租约变更仍需 `ownerEpoch+1` CAS |
| `UNHEALTHY` | 健康检查/就绪探针连续失败 | 节点本地或远端探活 | 先隔离新流量（置 `DRAINING`），不一定立刻切主 |
| `HEARTBEAT_LOST` | 控制面/看门狗租约过期（`nowMs > LeaseExpireAtMs + failoverGraceMs`） | 非权威（可能是 GC/网络分区） | 只能按 TTL+grace 后判定，禁止据此让其他机器「重启」原进程 |
| `PARTITION` | 心跳丢失但本机进程仍存活（对端视角） | 保守处理 | 仍允许按租约接管（epoch 栅栏防脑裂）；原进程本地 self-fence，不得由远程强行重启 |
| `CRASH_LOOP` | 监督器在窗口内连续重启失败 | 本机权威 | 超过阈值 → 节点 `QUARANTINED`，停止重启、停止接新流量，告警 |

> **失败判定不改变现有安全语义**：租约时间仍以控制器传入的 `nowMs` + 宽限为准；`PROCESS_EXIT` 只是允许控制器**提前**认定可切主（可配置 `clockToleranceMs` 与确认规则），不允许绕过条件更新与代次递增。

### 1.3 三个独立开关（模式）

不建议做成不可拆分的大枚举；用三个独立轴表达，预设模式只是命名糖：

| 轴 | 取值 | 语义 |
|---|---|---|
| `ownershipMode` | `AUTO_FAILOVER` / `MANUAL` / `HOLD` | 资源故障后是否由控制器自动切到候选节点；`MANUAL`=只告警等人工确认；`HOLD`=**不获得控制权**，保持现状不回退/不迁移 |
| `processMode` | `AUTO_RESTART` / `MANUAL` / `HOLD` | 进程异常退出后是否自动拉起；`HOLD`=**不恢复进程** |
| `failbackMode` | `AUTO` / `MANUAL` / `OFF` | 原主/首选归属恢复后是否自动优雅切回；`AUTO` 仍受 §6 条件约束 |

**预设模式（常用组合，可被逐轴覆盖）**

| 预设 | ownership | process | failback | 典型用途 |
|---|---|---|---|---|
| `FULL_AUTO`（推荐生产默认，需监督器就绪） | `AUTO_FAILOVER` | `AUTO_RESTART` | `AUTO` | 无人值守自愈：挂 → 重启 → 必要时接管 → 恢复后切回 |
| `AUTO_TAKEOVER` | `AUTO_FAILOVER` | `MANUAL` | `AUTO` | 自动保业务连续，但进程保留现场给研发取证 |
| `LOCAL_RECOVERY` | `MANUAL` | `AUTO_RESTART` | `MANUAL` | 只自动拉起进程（单机/实验环境），不跨机接管 |
| `MANUAL` | `MANUAL` | `MANUAL` | `MANUAL` | 全人工，只告警 |
| `HOLD`（冻结） | `HOLD` | `HOLD` | `OFF` | **不获得控制权、不恢复进程**：故障现场保留，等待人工决策 |
| `NO_FAILBACK`（可叠加） | 由其他轴决定 | 由其他轴决定 | `OFF`/`MANUAL` | 保持长驻迁移结果，不做自动回切 |

> `HOLD` 下：看门狗跳过过期租约（记事件/指标）、监督器不拉起进程、自动回切不执行；**租约过期/心跳失败仍然告警，路由仍 fail-closed**，不是把错误掩盖成正常。人工通过控制面显式恢复（改模式或执行 resume/manual action），全程审计。

## 2. 策略模型与生效规则

### 2.1 作用域与优先级

策略按作用域声明，最具体者优先：

```
NODE / RESOURCE（精确到 nodeId 或 unitId / (purpose, groupIndex)）
        ↓ 覆盖
PURPOSE（purpose：如 ddz-match / ddz-room）
        ↓ 覆盖
GLOBAL（全局默认，控制面配置或启动配置）
```

> 评审确认（2026-12-27）：四层够用，**暂不增加 `NODE_POOL` / `RELEASE_GROUP` 作用域**；出现「整组机器/单元批量设置」需求时再加一层。

### 2.2 持久化与运行时读取

- 新增 `recovery_policy` 表（资源库/控制面库，按现有控制面归属选择；不新建第二套配置文件作为唯一事实）：

| 列 | 说明 |
|---|---|
| `ScopeType` | `GLOBAL` / `PURPOSE` / `RESOURCE` / `NODE` |
| `ScopeKey` | 对应键；`GLOBAL` 为空串 |
| `OwnershipMode` | `AUTO_FAILOVER` / `MANUAL` / `HOLD` |
| `ProcessMode` | `AUTO_RESTART` / `MANUAL` / `HOLD` |
| `FailbackMode` | `AUTO` / `MANUAL` / `OFF` |
| `PolicyVersion` | 每次修改 +1，用于缓存与审计对账 |
| `UpdatedAtMs` / `UpdatedBy` / `Reason` | 操作追溯 |

- 失败安全：控制器读取策略失败时使用**最近一次成功缓存**；从未成功读取则使用 `GLOBAL` 启动默认（默认建议 `ownership=AUTO_FAILOVER`、`process=MANUAL`、`failback=AUTO`；若启用自动重启则 `process=AUTO_RESTART`）。**策略读取失败时不得扩大自动动作**（不因读不到 `HOLD` 就自动接管/重启）。
- `HOLD` 必须 sticky：直到显式改策略或人工动作才解除；不允许因重启/缓存过期自动消失。
- 控制面本身仍需补齐 M1 遗留鉴权：读 `GM_VIEWER`，写 `GM_OPERATOR`/运维角色 + `confirm` + reason，写审计 `recovery_audit`（与 GM 审计同风格）。
  评审确认：先按此方案实施，等 M3 审批流成熟后再把 `force` 系与 `HOLD` 接入审批（§9 第 7 条）。

### 2.3 控制面接口（拟）

| 方法 | 路径 | 说明 |
|---|---|---|
| `GET` | `/control/recovery/policies` | 列出策略与默认值 |
| `PUT` | `/control/recovery/policies/{scopeType}/{scopeKey}` | 修改模式（`reason` 必填，`HOLD`/解冻需 `confirm=true`） |
| `GET` | `/control/recovery/status` | 节点恢复态、资源恢复态、失败/重启次数、next failback 时间、HOLD 列表 |
| `POST` | `/control/recovery/actions/{resourceKind}/{id}` | 人工 `resume` / `failover` / `failback` / `clear-quarantine` / `reset-policy-cache`，带 `expectedEpoch`、`idempotencyKey`、`reason`、`operator` |
| `GET` | `/control/recovery/audit?resource=` | 恢复事件审计流水 |

现有 M1 `/control/units/**` 的 `begin-drain/complete-handoff/rollback/force-handoff` 保留；新控制器内部复用同一 service，不另造一套写表逻辑。

## 3. 节点与资源状态机

### 3.1 节点状态扩展

`cross_node_registry.Status` 现有 `UP / DRAINING / DOWN`，建议增加（或单独恢复状态表，不改旧列取值语义）：

- `RECOVERING`：进程刚启动/重启，正在注册、加载、对账，**不接收新流量、不持有新租约**；
- `QUARANTINED`：崩溃循环/健康持续失败，控制器与监督器都停止自动动作，需人工 `clear-quarantine`；
- `HELD`：策略 `HOLD` 命中，冻结恢复动作（可继续保留心跳观察，但不切主/不重启）；
- 原有 `DRAINING`（计划内排空）、`DOWN`（确认失联/停止）继续使用。

> 数据面就绪判定：`UP` 必须同时满足「租约对账完成 + 依赖就绪（DB/Redis/协议池）+ 健康检查通过」；不能仅凭进程端口打开就接流量。

### 3.2 资源恢复态（供状态页/指标/审计，不替代租约表状态）

```
HEALTHY
  │ 故障事件
  ▼
FAILED ──HOLD──────────────▶ HELD ──人工 resume/改策略──▶ HEALTHY / FAILED_OVER
  │ MANUAL                    │
  ▼                           ▼
MANUAL_PENDING           （不接管、不重启）
  │ AUTO_FAILOVER
  ▼
FAILOVER_PENDING ──成功──▶ FAILED_OVER ──原主稳定 & failback条件满足──▶ FAILBACK_PENDING
  │ 无候选/策略变化                                                        │ 成功
  ▼                                                                       ▼
FAILED（候选耗尽，告警）                                                  HEALTHY
```

（`FAILED_OVER` 与 `FAILBACK_PENDING` 可叠加在租约 `ACTIVE/MIGRATING` 之上，仅作恢复视角状态，避免改动 `cross_shard_lease.State` 的业务含义。）

## 4. 故障处理流程（按模式）

### 4.1 控制器统一决策

新增 `RecoveryController`（全服唯一按范围生效的决策点，位于 `control-plane`；跨服发布进程的看门狗可通过租约库/回调委托它，或把看门狗 tick 迁入控制面同一决策引擎）：

每次故障/巡检：

1. 解析资源有效策略（§2.1）；若 `HOLD`/`MANUAL` 按对应分支记录事件后返回；
2. 若启用 `AUTO_FAILOVER`：
   - 先校验候选节点（`chooseFailoverTarget` 已有：UP、节点池匹配、`targetNodeIdAvailable`），再加**容量余量校验**（候选节点当前组数/权重或显式 headroom；不足则跳过并告警 `recovery.no_capacity`，不得强行塞满）；
   - 复用现有切换：分片 `forceSwitchover`（`ownerEpoch+1` + CAS）后 `republishOwner`；单元走 M1 的 `beginDrain → completeHandoff` 或紧急 `forceHandoff`；
     是否可切、能否强切**按模块自身迁移语义（§1.1.1）**判断；`forceOnTimeout` 由模块约束决定，通用层默认不强制；
   - 每轮受 `failoverBatchSize` 与新增 `failoverRatePerMinute` 双重限速，避免故障风暴一次打满备机；
   - 失败可重试（下一 tick），不吞异常；无候选/数据库失败均告警。
3. 若 `ownershipMode=HOLD`：记录 `recovery.held`，不写租约；资源仍指向原主，**控制面/路由缓存标记 `HELD`，网关/登录不等超时直接快速返回明确错误**（见 §4.3），不静默回落其他节点。
4. 若 `ownershipMode=MANUAL`：记录 `recovery.manual_pending`，只告警；运维沿用现有控制面手工切主接口，不自动执行。

### 4.2 `PROCESS_EXIT` 加速接管（默认关闭，安全优先；2026-12-27 评审确认）

评审口径：**尽可能降低双主风险，可以牺牲恢复速度。**

#### 4.2.1 目标与双主来源

- **区分「双在线」与「双主权」**：网络分区、GC 停顿时两个节点都活着无法彻底消除（双在线）；要降到零的是「两个节点同时拥有写权限/同时提交」（双主权）。目标：**最多短暂双在线，绝不允许双主提交**。
- 来源：① 故障误判（GC/卡住/分区被当作死亡）；② 时钟偏差（旧主以为未过期、新主以为已过期）；
  ③ 网关/客户端路由缓存陈旧；④ 看门狗、回切、人工强切并发打架；⑤ 重启重叠（旧进程未彻底退出、僵尸进程）；
  ⑥ 旁路副作用（请求入口已拒，但定时器/异步回调/结算转发/跨服推送仍带旧主数据发出）。

#### 4.2.2 六层防线（L1–L6，缺一层不启用加速）

| 层 | 防线 | 落地要求（现有 / 本方案补齐） |
|---|---|---|
| **L1** | **单一权威 + CAS + 单调 epoch** | 归属只认租约表；所有切换 `WHERE OwnerEpoch=expected` 条件更新，赢家 `epoch+1`，输家冲突退出；同一资源任一时刻只有一个有效 epoch，旧 epoch 永久失效（现有 `forceSwitchover/completeHandoff` 已具备） |
| **L2** | **时间防线（核心）** | 旧主在 `expireAt - fenceLead - skew` **本地自 fence**（停接请求、停写、关房），不依赖收到被切通知；新主不早于 `expireAt + failoverGrace + skew` 才激活；租约时间以 DB 时钟/统一时间源为准，节点本地只做保守估计；NTP/chrony 偏差监控告警；标准安全空窗 `grace + fenceLead - 2×skew > 0`（现网 10s+3s≈13s，足够覆盖时钟漂移） |
| **L3** | **请求入口 epoch 校验** | 网关路由带 `leaseEpoch/ownerEpoch`、客户端进房带代次；房间/匹配/单元入口校验 `epoch==当前 && !fenced`，否则 `NOT_OWNER`；网关收到后刷新路由。旧主收到旧代次请求或被切后的新代次请求一律拒绝 |
| **L4** | **提交时（commit-time）写栅栏** | 入口校验不够：请求可能在 Actor 队列等待、跨越 fence 时刻，定时器/结算回调/推送也可能滞后。**每次真正落地前再校验**：DB 写带 `WHERE owner_epoch=?` 或写入 epoch 列（fencing token），结算/幂等键带 epoch，Redis Lua 校验 epoch，推送帧带来源 epoch 由网关丢弃过期来源 |
| **L5** | **单控制器与动作互斥** | 看门狗、自动回切、人工强切共用资源级状态机/CAS 前置与幂等键；切换/回切/冻结互斥，杜绝「回切与接管同时进行」；重复或迟到动作因前置不成立而无副作用 |
| **L6** | **进程代次与重启对账** | 监督器先确认旧进程彻底退出（进程组/端口回收）再拉新进程；同节点 `Generation+1`，控制面拒绝旧 Generation 的注册/心跳/请求；重启进 `RECOVERING` 先对账再服务；reclaim 也必须 `epoch+1` CAS，让旧连接与旧缓存失效 |

> 仅靠 L1–L3 是「入口拒绝」，L4 才保证**任意时序下旧主无法提交**（即使它以为自己还持有资源）。

#### 4.2.3 时间窗口（标准路径）

```
旧主正常服务 ── 停续租 ──► expireAt-fenceLead-skew 自 fence（停写/停推）
                                   │
                                   │ 安全空窗 ≥ grace + fenceLead - 2×skew
                                   ▼
新主 CAS 成功 ── 等 expireAt+grace+skew ──► 激活服务（epoch+1）
```

加速接管只允许在这个空窗内做「**有权威退出证明的提前**」，且缩短后等待不得低于 `exitFastFailoverMinGraceMs`
（建议 ≥ 一次健康检查周期 + 时钟偏差容差）；任何一环无法确认一律退回标准 `TTL + 宽限`。

#### 4.2.4 `exitFastFailover` 准入门槛（全部门槛通过才允许开启；缺任一条件退回标准路径）

| 门槛 | 要求 | 验证方式 |
|---|---|---|
| **G1 权威退出** | 本机监督器确实观察到进程退出并被回收（进程组/pid/端口已释放），不是心跳丢失/分区推断 | 监督器上报字段 `(nodeId, generation, exitAtMs, pidReaped)`；假死/分区不产生该事件 |
| **G2 代次一致 + 落库审计** | 上报的 `generation` 与节点当前代次、租约 `OwnerNodeId` 一致；上报先持久化、可审计、幂等 | 单元用例：代次不符/重复上报被拒；审计可查 |
| **G3 时间源与偏斜** | 租约到期以 DB 时钟/统一时间源判定；节点时钟偏差在容差内，超限告警并不启用加速 | 时钟偏移注入测试；偏差超限自动退回标准路径 |
| **G4 旧主自 fence 生效** | 旧主在截止点前本地自 fence（停接请求/停写/停推、关房）经故障注入验证 | SIGSTOP 超过 TTL+宽限 → 新主接管 → SIGCONT：旧主立即 fence、全部 `NOT_OWNER`、零推送、零 DB/Redis 写 |
| **G5 提交时写栅栏** | DB 条件写/epoch 列、结算幂等键带 epoch、Redis Lua 校验、推送帧带 epoch 由网关过滤 | 旁路审计用例：fence 之后的定时器、结算回调、推送队列均无外部副作用 |
| **G6 动作互斥** | 看门狗/回切/人工接口共用状态机与 CAS；并发或秒切只有一个成功 | 双控制器/手动+自动并发切换用例：仅一个 CAS 成功，另一个冲突无副作用 |
| **G7 入口校验与路由刷新** | 网关/进房代次校验、`NOT_OWNER` 触发路由刷新已覆盖 | 旧代次请求全拒绝；网关刷新后路由到新主 |
| **G8 混沌矩阵通过** | G4–G7 场景 + 分区（旧主连不上控制面/DB 但连得上网关/Redis）+ 重启重叠/僵尸进程全部通过；无 `dual_active_detect` 告警 | 真库/真 Redis + 多进程用例与演练报告；任一失败保持关闭 |

- 默认关闭 `recovery.exitFastFailover=false`；标准恢复主路径仍是 `TTL + failoverGraceMs + 巡检`。
- 一期（R1–R4）不启用；**R5 逐条核对 §4.2.4 门槛**，通过后按资源范围灰度评估开启。
- 不得为提速取消宽限、跳过校验或绕过 CAS；开启后若出现 `dual_active_detect`/`stale_epoch_write_accepted`，自动回退为标准路径并告警。

#### 4.2.5 无法消除的残余风险与兜底

- 极端分区叠加严重时钟失准、或存储自身不可用时仍可能出现短暂双在线：靠保守时间窗口（宁可恢复慢）、fail-closed、业务侧幂等与对账兜底。
- 将「双主权」作为审计级灾难告警（`dual_active_detect`、`stale_epoch_write_accepted`、`stale_epoch_push_dropped`），默认不允许，不作为可接受常态。

### 4.3 `HOLD` 的行为定义（用户示例：不获得控制权，也不恢复进程）

| 维度 | 行为 |
|---|---|
| 租约/控制权 | 不执行任何自动切主；不推进 `ownerEpoch`；原资源归属/过期态保留 |
| 进程 | 不自动重启；若进程本机仍在运行（分区场景），不远程销毁（无法确认时）；本机监督器收到 `HOLD` 缓存后不再拉起 |
| 流量 | **快速拒绝**：控制面/路由缓存标记 `HELD`，网关/登录不等超时直接返回明确错误码（如 `SERVICE_HELD` /「该区服临时维护中」），不静默回落其他节点；该标记只读、不改变租约归属与 fail-closed 原则 |
| 告警/审计 | 持续告警（`recovery.held` + 资源列表），记录进入 HOLD 的操作者/reason；状态页标 `HELD` |
| 退出 | 仅人工：修改策略（如改回 `MANUAL`/`AUTO_FAILOVER`）或调用 `resume` 动作；记录审计，不因进程/看门狗重启自动解除 |

## 5. 自动回切（Auto Failback）

### 5.1 首选归属

- 分片：以最近一次**非故障**的承载方案/原 owner 作为候选首选（若 placement policy 显式 pin/权重已变化，以当前方案为准）。
- 单元：以 `ZoneUnit.NodeId`/原 owner 意图为准（控制面台账记录 `preferredOwnerNodeId`）。
- 没有首选或首选仍在 `QUARANTINED`/容量不足 → 不切回。

### 5.2 允许条件（全部满足才计划回切）

1. `failbackMode=AUTO`（`MANUAL` 需人工触发；`OFF` 永不自动回切）；
2. 首选节点健康连续稳定 ≥ `failbackStableMs`（建议默认 10 分钟；可配置），期间无退出/心跳丢失/健康失败/崩溃循环；
3. 距上次切走已过 `failbackCooldownMs`（建议 10–30 分钟），且该节点未处于 `QUARANTINED`/`RECOVERING`；
4. 回切窗口满足（可选 `failbackWindow`，如维护窗口或低峰时段；为空表示不限）；
5. 当前持主节点可正常排空：先 `beginSwitchover`/`beginDrain` 停新流量，等待活动房间/对局/在线用户按**模块自身的迁移/排空要求**结束或迁出；
   **以模块判定为准**（§1.1.1）：模块要求必须排空完成则超时中止并稍后重试；只有模块显式允许 `FORCE` 才可强制切换——通用层不以超时为由强切，避免为了"切回"打断进行中对局；
6. 首选节点容量余量充足、当前集群健康（没有其它更大范围故障/告警风暴）、本窗口回切速率未超限（建议默认 1 个组/分钟）。

> 回切不是直接改租约指向：必须走**现有优雅路径**（`MIGRATING → DRAINING → reportFlushed → completeHandoff`，`ownerEpoch+1`），复用审计与代次栅栏。

### 5.3 反抖动（hysteresis）

- 同一资源两次自动回切间隔 ≥ `failbackCooldownMs`；同一节点 30 分钟内发生两次故障 → 标记 `failbackEligible=false` 直到人工确认或更长冷却；
- 回切过程中当前持主或首选节点故障 → 取消回切并清理目标状态（`revert`），不留下中间态；
- 回切失败计数超阈值 → 告警并转人工；不无限重试。

### 5.4 与 `HOLD` / `MANUAL` 的关系

- 只要资源有效策略 `ownershipMode=HOLD` 或 `failbackMode=OFF`，不执行回切；
- `failbackMode=MANUAL` 保留人工切回入口（沿用现有 `switchover`/`complete-handoff`），不破坏现有兜底；
- 回切期间策略被修改 → 在下一次决策点立即生效（正在执行的优雅排空可安全 abort/revert）。

## 6. 自动进程恢复（Auto Process Recovery）

### 6.1 架构与职责边界

```
┌──────────────────────────────┐        ┌───────────────────────────────┐
│ 本机 Process Supervisor       │        │ Recovery Controller (控制面)   │
│ - 每进程启停/退出检测          │上报事件│ - 恢复策略解析/审计            │
│ - 退避 + crash-loop 隔离       │───────▶│ - 归属切主/回切决策与执行       │
│ - 读取缓存的 processMode       │◀───────│ - 节点/资源恢复态与容量校验     │
│ - 启动后等待就绪/租约对账       │下发策略│ - 监控、告警、人工动作接口      │
└──────────────┬───────────────┘        └───────────────────────────────┘
               │ 启动新 generation 进程
               ▼
        被管理进程（跨服宿主 / 游戏服 / 支撑进程）
```

- **进程启停由本机监督器负责；评审确认以方案 A 为主**：复用部署环境自带进程守护（Linux `systemd` `Restart=on-failure`、
  Kubernetes `restartPolicy`、Windows 服务包装），仓库提供各环境部署模板与启动对账协议，不内置跨平台 PID1；
  **同时保留方案 B 的接口**（`process-recovery-agent` 上报/策略读取协议与字段），以后需要跨平台内置 agent 时再补实现，不改变协议。
- **控制面不远程启动别台机器上的进程**：它只下发策略、接收事件、做租约/归属决策；禁止“发现心跳没了就 SSH 拉起”（分区时会制造双实例 + 脑裂风险）。

### 6.2 重启策略

- `processMode=AUTO_RESTART`：异常退出自动拉起；正常停服/人工停止（exit 0 或控制面 `stop`）**不自动重启**。
- 退避：`restartBackoff = 1s, 2s, 5s, 15s, 60s（cap）` + 抖动；窗口内最多 `restartMaxAttempts`（建议 5 次/10 分钟，可配）。
- 达到阈值或健康探针连续失败 → 节点转 `QUARANTINED`，停止重启并告警（`recovery.node.quarantined`）；人工 `clear-quarantine` 重置计数。
- `processMode=MANUAL/HOLD`：退出后不拉起，记录状态/告警。
- 监督器必须**先确认旧进程已死**（pid 文件/进程组回收，stop 超时强杀）再启动新进程；新进程注册时 `Generation` 递增，旧 `Generation` 的心跳/请求一律拒绝。

### 6.3 启动与租约对账（restart ≠ 立即接管）

重启后进程进入 `RECOVERING`，**不允许直接恢复服务或自动接管旧资源**，按以下顺序：

1. 注册节点：`NodeId` 稳定、`Generation+1`、能力/地址/端口上报；控制面校验无同节点旧 generation 存活；
2. 加载本地依赖（配置、协议池、DB/Redis 连接）；健康探针返回就绪但标记“未分配”；
3. 控制器对账其原资源：
   - 已被切走 → 保持无主/待命；进入自动回切候选池（受 §5 约束，不立即抢回）；
   - 仍归它（发生在 TTL 宽限内、看门狗还没切）且策略允许 → 通过 `reclaim/resume` **推进 `ownerEpoch+1`** 后恢复归属（新代次让旧连接/缓存失效，重新建立 fenceline）；
   - 策略 `HOLD`/`MANUAL` 或租约已被接管 → 不恢复归属；
4. 就绪后节点转 `UP`，由控制器按承载方案下发/恢复租约，开始接流量。
- 内存态语义沿用现有事实：房间/会话/局内状态随旧进程消失，恢复后旧房回 `ROOM_NOT_FOUND`；匹配队列/票据在 Redis 或 DB 中则自然继续。

### 6.4 控制面不可用时的本地行为

- 监督器本地缓存最近一次生效的 `processMode` 与策略版本（写本地状态文件，校验版本不会倒退）；
- 控制面不可达：已运行进程继续运行；进程退出时按**last-known** `processMode` 执行（`AUTO_RESTART` 仍按退避重启，`HOLD/MANUAL` 不重启）；从未成功获取策略时按部署静态配置（缺省 `MANUAL`）；
- 控制面恢复后以更高 `PolicyVersion` 覆盖缓存，不要求重启进程生效；
- 该行为与 M1「控制面不在登录热路径」一致：控制面宕机不等于业务停摆。

## 7. 可观测、审计与安全不变量

### 7.1 指标 / 事件

统一前缀 `recovery.`（日志 + 指标，沿用 `CrossServerMetrics` 双出口）：

| 名称 | 类型 | 说明 |
|---|---|---|
| `recovery.policy.changed` | event | 策略变更（scope/值/operator/reason） |
| `recovery.held` | event/counter | 模式命中 HOLD 跳过的动作 |
| `recovery.manual_pending` | gauge/counter | MANUAL 下待人工处理的资源数 |
| `recovery.failover.done` / `skipped` / `no_capacity` | counter / event | 自动接管结果与跳过原因 |
| `recovery.failback.planned` / `skipped` / `done` / `aborted` | event/counter | 回切各阶段与等待原因 |
| `recovery.restart.attempt` / `succeeded` / `failed` / `quarantined` | counter | 进程重启与隔离 |
| `recovery.exit_fast_failover` | counter | 权威退出上报加速接管次数 |
| `recovery.node_state{state}` | gauge | UP/DRAINING/RECOVERING/QUARANTINED/HELD/DOWN 数量 |
| `recovery.stale_epoch_reject` / `recovery.stale_epoch_push_dropped` | counter | 旧代次请求/推送被拒次数（正常应随切换短暂出现） |
| `recovery.dual_active_detect` / `recovery.stale_epoch_write_accepted` | counter（灾难告警） | 检测到双主权/旧代次写入被接受：必须为 0，非 0 自动回退标准恢复并告警 |

看板至少看：HOLD/待人工资源、切换/回切耗时、`no_capacity`、崩溃循环、同节点 30 分钟内重复故障。告警：`recovery.manual_pending>0`、`no_capacity`、`quarantined`、`failback_aborted` 持续增长。

### 7.2 审计

复用控制面/GM 审计（追加 JSONL/表）：每次策略修改、切主/回切/重启/隔离/人工 clear 都必须记录 `operator`、`reason`、`scope`、`expectedEpoch`、`newEpoch`、`idempotencyKey`、结果；系统自动节点 `operator=system:auto-failover|auto-failback|supervisor`。

### 7.3 安全不变量（模式不可违反）

1. `ownerEpoch` 单调递增；任何租约变更（含 `reclaim`）都走条件更新 `WHERE OwnerEpoch=expected`；
2. 旧代次/已 Fence 节点不可通过重启“抢回”已被接管的资源；
3. 模式无法关闭请求代次校验、`NOT_OWNER`/`ROOM_NOT_FOUND`/写闸 fail-closed；
4. 自动动作（切主/回切/重启）有速率上限、退避、冷却，且不自动清理数据；
5. 分区场景不远程杀/启进程，不因心跳丢失就判断进程死亡；
6. `HOLD` sticky 且全链路可见（控制面状态、租约/路由不静默切走、监督器不重启）。

## 8. 落点与实施拆分

### 8.1 模块改动清单

- `server-rpc`（或 `misc`/新共享模块）：`RecoveryPolicy` 模型与解析器（无 Spring 依赖）、`RecoveryMode`/`Preset` 常量、策略缓存与版本校验；`LeaseWatchdog` 注入策略检查与事件出口（不改其既有切主正确性）。
- `control-plane`：`RecoveryPolicyStore`（JDBC，新建 `recovery_policy`/`recovery_audit` 表）、`RecoveryController`（覆盖 SHARD + UNIT 两个适配器，复用 `PlacementControlService`/`LeaseManager`）、恢复状态查询与人工动作 API、鉴权收口。
- `crossserver`：节点注册支持 `RECOVERING`→`UP` 对账；`CrossShardCoordinator`/`CrossServerHost` 读取策略；`CrossServerBootstrap` 增加启动时恢复态与本地策略缓存路径；监督器退出上报接入（`PROCESS_EXIT`）。
- `mainserver`：单元租约消费方识别 `HELD`/`RECOVERING`；**网关/登录读取 `HELD` 标记快速拒绝**（明确错误码，不等超时）；接入进程监督器事件。
- `loginserver` / 网关：`HELD` 快速拒绝错误码与路由缓存读取（标志只读，不改变选路归属）。
- `db/schema`：`recovery_policy`、`recovery_audit`、节点恢复态字段/表；`cross_node_registry`/`game_unit_lease` 兼容迁移（只加列/表，不改旧列语义）。
- `ops-toolkit` / 部署模板：**systemd / k8s / Windows 服务配置模板（方案 A 主路径）**、`process-recovery-agent` 协议接口（方案 B 预留，不先实现）、运维手册（HOLD/恢复/回切 SOP）。

### 8.2 分阶段（建议）

| 阶段 | 内容 | 验收（可用故障注入/真实杀进程） |
|---|---|---|
| **R0 设计定稿** | 本文评审确认；确定默认模式、作用域、监督器选型（§9） | 评审记录写入本文；无代码改动 |
| **R1 策略底座 + SHARD 模式** | `recovery_policy` 表/API/审计；`LeaseWatchdog` 支持 `ownershipMode=AUTO/MANUAL/HOLD`；`HELD` 快速拒绝（网关/登录明确错误码）；指标与状态查询 | HOLD：杀跨服主节点 → 不切主、不重启、告警 `held`、网关/登录**快速返回明确 `HELD` 错误**（不等超时）；MANUAL 只告警；AUTO 行为与现网一致（回归零差异） |
| **R2 UNIT 自动接管** | 统一 `RecoveryController` 接管 `game_unit_lease` 自动 `force-handoff`（补 M3 缺口），候选容量校验与限速 | 杀游戏服单元 → 自动切到候选、epoch 严格 +1、audit；HOLD 不切；无候选告警 |
| **R3 进程恢复协议** | 监督器适配（方案 A：systemd/k8s/Windows 服务模板；保留方案 B `process-recovery-agent` 接口协议）；退出上报、退避、crash-loop 隔离、重启对账（RECOVERING→UP） | 杀进程 → 监督器自动拉起；重启后不抢已切走资源；采集崩溃循环触发 `QUARANTINED`；控制面不可达时按 last-known 行为 |
| **R4 自动回切** | Failback planner：稳定窗口、冷却、维护窗口、容量、模块约束（§1.1.1）、abort/revert、反抖动 | 备机接管后原主恢复 → 稳定后自动优雅切回（epoch+1、审计）；有活跃房间/排空超时 → 延后不打断；策略 OFF/MANUAL 不切 |
| **R5 观测与故障演练** | 看板/告警/runbook；混沌矩阵（杀进程、杀节点、分区、HOLD、崩溃循环、策略热改、回切失败）；**逐条验证 §4.2.4 的 G1–G8 门槛**后决定 `exitFastFailover`（默认关）是否灰度开启 | 全场景用例（真库/真 Redis + 多进程）与预发演练报告；任一门槛不通过保持关闭并自动回退标准路径 |

## 9. 待评审确认的决策点

> 评审记录（2026-12-27）：**7 项已全部确认**（第 1/4 条首批，第 2/3/5/6/7 条第二批按推荐/指示定稿）。

1. **默认策略**：`GLOBAL` 默认 `ownership=AUTO_FAILOVER`、`failback=AUTO`、`process=AUTO_RESTART`（前提是部署启用了受监督进程）；未提供监督器时 `process=MANUAL` 并启动告警。**✅ 已确认（2026-12-27）。**
2. **策略作用域**：四层 `GLOBAL → PURPOSE → RESOURCE(unit / shard group) → NODE`。**✅ 已确认（2026-12-27）：四层够用，暂不增加 `nodePool`/`releaseGroup` 作用域。**
3. **进程监督器形态**：**✅ 已确认（2026-12-27）：以方案 A 为主**（systemd/k8s/Windows 服务模板），**保留方案 B 的接口**（`process-recovery-agent` 协议），以后需要时再补实现。
4. **自动回切对进行中对局的处理**：**✅ 已确认（2026-12-27）：以模块自身需求为先**（§1.1.1、§5.2）；通用层不设统一强制开关，`FORCE` 仅模块显式允许时生效。
5. **HOLD 的流量表现**：**✅ 已确认（2026-12-27）：直接实现快速拒绝**——控制面/路由缓存标记 `HELD`，网关/登录不等超时直接返回明确错误码（如 `SERVICE_HELD` /「该区服临时维护中」），不回落其他节点；一期即做（§4.3、R1）。
6. **`PROCESS_EXIT` 加速接管**：**✅ 已确认（2026-12-27）：安全优先、可牺牲恢复速度**——默认关闭，标准主路径为 `TTL + failoverGraceMs + 巡检`；仅严格条件（权威退出上报 + 代次一致 + 落库审计 + 下限宽限）下才可缩短，任何不确定都退回标准等待；R1–R4 不启用，R5 逐条核对 §4.2.4 准入门槛（G1–G8）后再灰度评估（§4.2）。
7. **权限与审批**：**✅ 已确认（2026-12-27）：先方案 1**（控制面角色校验 + `reason` + `confirm` + 审计），**M3 审批流成熟后再把 `force` 系与 `HOLD` 接入审批**。

## 10. 明确不做

- 不做跨节点热迁移内存房间/会话（回切与接管均按现有 DRAIN/ROOM_NOT_FOUND 语义）。
- 不自动把挂掉节点上的持久化数据“迁移/删除/回滚”；数据一致性仍由租约、写闸、幂等/对账保证。
- 不远程 SSH/杀/启别台机器进程；不引入“基于心跳丢失即启动进程”的危险逻辑。
- 不自动切回被隔离（`QUARANTINED`）或持续不健康、容量不足的原主。
- 不改 `cross_shard_lease`/`game_unit_lease` 现有 epoch 栅栏与状态机语义（仅加恢复视角的状态与策略表）。
