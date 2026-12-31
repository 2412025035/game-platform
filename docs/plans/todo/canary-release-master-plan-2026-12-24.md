# 灰度发布总体方案（统一口径）

> 日期：2026-12-28（按 2026-12-27 落地结果刷新 §8 代码基线与结论）；
> 状态：**总纲方案，已评审确认（2026-12-27）；实施按分阶段推进**。
> 评审记录（2026-12-27）：已评审确认，按推荐口径实施。确认项：策略选择器以一致性边界为唯一判据；B1 服务端玩法规则不按账号灰度，首选控制面统一归属的进程组灰度（M0–M3），C1 仅备选；各层分桶独立；无按组指标与一键回滚不放 5%。
> 本文件收敛并取代此前分散结论，是灰度体系的**单一入口**；细节见各分册：
> - `docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md`（范围权威表 + 策略选择器）
> - `docs/plans/todo/client-hot-update-ab-design-2026-12-24.md`（客户端加载链路 A/B）
> - `docs/plans/todo/in-game-canary-layering-design-2026-12-24.md`（游戏内分层切片）
> - `docs/plans/todo/process-group-canary-design-2026-12-24.md`（**控制面统一归属：服务端灰度目标形态**，M0–M3）
> - `archive/plans/done/m1-control-plane-drain-design-2026-12-24.md`（M1 施工设计：控制面接管写权与按单元排空）
> - `archive/plans/done/m2-dynamic-route-snapshot-design-2026-12-24.md`（M2 施工设计：版本化路由快照与登录期版本门槛）
> - `docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md`（M3 施工设计：统一编排、发布状态机与按组熔断）
> - `archive/plans/done/a0-a6-client-loading-design-2026-12-24.md`（A0–A6 施工设计：客户端加载链路）
> - `archive/plans/done/s1-group-observability-design-2026-12-25.md`（S1 施工设计：按组观测与 GM 汇总看板）
> - `archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md`（S3 施工设计：协议演进门禁）

## 1. 第一性原理：一致性边界决定策略

**不是「按玩法」决定灰度策略，也不是「按技术层」决定，而是「这次改动要求哪些人必须看到同一个结果」。**

按顺序问三个问题：

1. **这次改动会不会让同一局 / 同一区服内的两个人跑出不同结果？**
   会 → 必须按**进程组 / 区服整块**隔离，禁止按账号。
2. **改的是线格式（协议字段/cmd 语义）或存储结构吗？**
   是 → **不灰度**，走向后兼容演进或全量热修。
3. **都不是（单人展示 / 单人参数 / 单人判定）？**
   才可以用**账号分层切片**，按功能独立放量、独立回滚。

再叠加三条通用门槛：**影响面可隔离、有按组观测、能一步回滚（不改数据）**。三者缺一不灰度。

## 2. 策略选择器（唯一决策表）

| 改动类型 | 一致性边界 | 隔离粒度 | 放量方式 | 回滚 | 典型例子 |
|---|---|---|---|---|---|
| 客户端资源 / UI / 美术 | 单浏览器 | 浏览器缓存桶 | 资源层 `manifest` 指针 + `asset.<appId>` | GM 组指针切回旧 build | 皮肤、牌桌布局、音效 |
| 单人参数 / 数值 / 功能开关 | 单人（服务端裁决） | 账号分层切片 | `game.<appId>.params` 正交 salt 分桶 + rollout | rollout 归零 / 改回 baseline | 叫分超时、奖励展示 |
| 单人入口 / 活动可见性 | 单人 | 账号分层切片 | `game.<appId>.mode` | rollout 归零 | 快速匹配入口、活动页 |
| 风控规则 / 快照 | 单人 / 设备判定 | 账号组 → 快照组 | `platform.risk` + `risk:snapshot:{group}` | 改 `snapshotGroupOf` 或百分比归零 | 阈值、误伤档位 |
| 区服可见性 / 新服开服 | 区服 | 区服标签 + 账号组 | `canary:<组>` | 改标签或百分比归零 | 新服小流量开放 |
| **服务端玩法规则 / 结算 / 匹配规则** | **一局强一致** | **进程组 × 区服单元** | **进程组灰度：按区服渐进**（1 服 → 5% → 25% → 100%） | **路由指回旧进程组** | 牌型判定、结算公式 |
| 无状态接入层（网关 / 限流） | 单连接 | 网关实例 / 节点 | 按进程权重切流 | 切回旧实例组 | P6 网关、登录限流 |
| 协议线格式与 cmd 语义 | 全链路契约 | 全局 | **不灰度**：字段号冻结 + 双版本接收端 → 发送端切换 → 清理 | 全量兼容发布 | proto 字段增减 |
| 存储 Schema / 不可逆迁移 | 全局 | 全局 | **不灰度**：扩展 → 双写兼容 → 迁移 → 收缩 | 全量兼容发布 | 表结构切换 |
| 安全封堵 / 全量故障修复 | 全局 | 全局 | **不灰度**：直接全量热修 | 全量恢复上一版 | 漏洞封堵、紧急回滚 |

## 3. 体系架构：三个正交维度 + 一个客户端地基

这四件事不是互相竞争的方案，而是**四个独立维度**，组合起来覆盖全部场景：

```
┌─ 客户端地基（方案 A）：固定引导页 + Service Worker + 清单桶
│    解决「下载了却没按清单加载」的最后一公里，让 W1 真生效
│
├─ 维度 1｜游戏之间（方案 B）：外壳 + N 个 app 独立构建 / 独立清单
│    决定「哪个游戏跑哪个 build」
│
├─ 维度 2｜游戏内部（分层正交 + 切片登记表）：
│    asset.<appId> / game.<appId>.params / game.<appId>.mode 各层独立 salt
│    决定「这个游戏里哪些功能对哪些账号放开」
│
└─ 维度 3｜服务端（控制面统一归属 + 进程组）：唯一权威 + 区服整块路由
     ├─ 控制面：unit_assignment（归属/release_group/epoch/版本门槛）＋ 发布状态机 ＋ 排空编排
     ├─ 数据面：loginserver 读版本化路由快照；游戏服只认 ownerEpoch + fence
     └─ 演进：M0 手工物理隔离 → M1 控制面接管写权 → M2 动态快照 → M3 统一编排与熔断
```

**组合关系**：
- 客户端资源（维度 1/2）与服务端进程组（维度 3）**正交**，互不绑定；
- 但新进程组的区服设 `minClientAsset` / `minClientVersion` 门槛，登录期挡住旧客户端；
- 游戏内分层里 `scope=RULE_POOL` 的切片直接映射到维度 3（控制面 `release_group` × 区服），不再依赖匹配队列加 group；
- 推荐放量顺序：**客户端资源 → 进程组规则 → 游戏内参数/入口**（先放最容易回退的）。

## 4. 口径修订（统一后的定论）

| 旧口径 | 新定论 |
|---|---|
| C1 匹配池加 group 是服务端玩法灰度首选 | **控制面统一归属的进程组灰度为首选（M0–M3）**；C1 降级为「同服内必须按账号细分玩法」时的备选，非必要不做 |
| `RULE_POOL` 前置 = C1 匹配池隔离 | `RULE_POOL` 前置 = **控制面 M2 就绪**（动态归属快照 + 版本门槛 + 按组观测） |
| 范围表只列 W/B/C 三类，无策略判据 | 范围表增加「策略选择器」章节，以一致性边界为唯一判据 |
| 客户端 R0–R4 已实施 = W1 已生效 | R0–R4 只是库与后台；**须完成方案 A（A0–A6）才算端到端生效** |

## 5. 统一路线图（合并所有分册阶段）

> **成本校正（2026-12-24 代码核查后）**：总纲初稿把进程组底座写得过于乐观。真实情况是：`ZoneRoute` 只有静态 `zoneId→zoneUnitId→peer`；登录网关不读任何 lease；`game_unit_lease`（游戏服归属，只有手工 CLI）与 `cross_shard_lease`（跨服分片，已有 `JdbcShardLeaseStore` 控制侧）尚未统一到同一发布状态机与观测口径；`DrainCoordinator.flush` 仍是全局而非按单元；`release_group` 指标标签代码零实现。因此服务端目标形态改为**控制面统一归属**（M0–M3 分阶段演进，见 `process-group-canary-design-2026-12-24.md`）而非在静态目录上堆手工流程；在 M0 之后、控制面就绪前，B1 的短期可行做法仍是 `canary:<组>` 区服标签 + 手工调整 `ZoneUnit.NodeId`/`nodeconfig` 的物理隔离（零代码、可回滚）。

| 阶段 | 归属维度 | 内容 | 前置 | 验收 | 成本 |
|---|---|---|---|---|---|
| **A0–A6** | 客户端地基 | 固定引导页、`sw.js` 按 build 桶服务、`boot.js` 超时/重试/回退/按键分桶 `bootGuard`、打通 `rememberCanaryGroup`、GM promote 重写 `group`、app 入口与 B 类 `logical` 映射 | 无 | 断网可用、坏包 3 次回退真加载旧入口、两组拿不同清单 | 中 |
| **S1** | 观测 | 登录按组失败率、客户端指标上报、GM 汇总分组版本+回滚入口 | A 部分 | 一页看到每组版本与失败率 | 中低 |
| **S2 / G0–G3** | 游戏内 | 分层正交 `LayerRouter` + 切片校验；参数层、入口层接入 | A、S1 | 同层互斥/跨层正交；两组读不同参数、看不同入口 | 中 |
| **S3** | 协议门禁 | 字段号/cmd 冻结检查写进 `proto/README.md` 与 PR 检查 | 无 | 协议变更有兼容性证明 | 低 |
| **B** | 游戏间 | 拆外壳工程与各游戏 app 工程、独立构建与清单 | 触发条件满足时 | 新增游戏不改加载器 | 中 |
| **M0–M3** | 服务端控制面 | **M0** 手工物理隔离（零代码）；**M1** 控制面成为 `game_unit_lease` 唯一写者 + 按单元 flush + 缺失归属 fail-closed；**M2** 版本化路由快照 + `ZoneRoute` 扩展 + 版本门槛；**M3** `cross_shard_lease` 纳入统一编排 + 发布状态机 + 按组熔断 | M1 依赖 `DRAIN_BARRIER`（已具备）；M2 依赖 A0–A6 版本门槛 | 新旧组并存不串、FLUSHED 无残留写、一键路由回退、声明式按区服渐进 | **高**（分阶段可回退） |
| **S5** | 接入层 | P6 独立游戏网关按节点/区服灰度 | P6 | 网关可独立扩容与回滚 | 中 |
| **G5** | 解锁 | **控制面 M2 就绪后**放行 `RULE_POOL` 切片 | M2 | 两组永不混桌 | — |

> 当前状态：W1 库与 GM 后台已落地（缺 A0–A6 加载链路）；W2/W3 与风控按组统计已落地；服务端控制面目标形态见 `process-group-canary-design-2026-12-24.md`。其余为待评审/待实施。**本轮不修改实现代码。**

## 6. 明确不做

- 单实例权重切流放有状态游戏服（会版本分裂、重连丢会话）。
- 按账号哈希放服务端玩法规则或协议线格式（C1 仅作备选，不默认启用）。
- 用灰度掩盖可由测试完全判定的纯逻辑 bug，或用灰度替代数据迁移兼容设计。
- 所有层共用一组（资源、参数、入口观测无法归因，也无法独立回滚）。
- 无按组指标与一键回滚就先放 5%。

## 7. 一次发布怎么走（标准作业）

1. 改动归类 → 用 §2 策略选择器确定隔离边界（不允许自由选择）。
2. 检查前置：协议/存储兼容、观测到位、回滚开关可用。
3. 按对应维度的节奏放量：客户端切片/百分比、服务端按区服渐进。
4. 按边界聚合指标观测（账号切片看组，进程组看 `release_group`）。
5. 超阈值 → 停扩量 + 一步回滚（改指针 / rollout 归零 / 路由指回旧组），不迁数据。

## 8. 对当前代码与改造成本的诚实评估（2026-12-24 初核；2026-12-28 按落地结果刷新）

### 8.1 已落地 vs 真实缺口
### 8.1 已落地 vs 真实缺口（2026-12-28 基线）
| 维度 | 已落地，可直接复用 | 真实缺口（总纲初稿低估） |
|---|---|---|
| 维度 | 已落地，可直接复用 | 真实缺口（2026-12-28，按依赖顺序） |
|---|---|---|
| 客户端 W1 | `client/src/hotupdate/*` 清单/SRI/CAS/原子指针、`scripts/gen-hotupdate.mjs`；A0–A6 已打通固定引导页 + SW build 桶加载与 `rememberCanaryGroup` / `AssetCache.prune` 调用链（见 `archive/plans/done/a0-a6-client-loading-design-2026-12-24.md`，D1–D8 已修复） | 部署侧引导层 `Cache-Control: no-cache` 配置未落地（M2 验收项）；方案 B 外壳拆分未启动 |
| 登录分流 / 风控 W2/W3 | `CanaryRouter` 组计算与区服可见、`/login/zones` 回显 `canaryGroup`、`/login/choose` 重校验、`RiskSnapshotKeys` 按组快照、GM 按组统计（P5 收口 2026-12-22） | 只有单一 `platform.zone` 分组；组名校验口径不一致（`LoginProperties` `[A-Za-z0-9_-]{1,16}` vs 客户端/GM `[A-Za-z0-9_.-]{1,32}`）；按层切片待 G0–G4 |
| 服务端路由 / 排空 | `ZoneRoute` / `ResourceZoneLoader`（静态 `zoneUnit→peer`，60s 缓存刷新）、`CrossServerHost.onDrain` 七步已实测、`game_unit_lease` + `PlacementRuntime` 缺行保持自裁 + `DRAIN_BARRIER`；M1 控制面排空/切主已落地（见 `archive/plans/done/m1-control-plane-drain-design-2026-12-24.md`） | `ZoneRoute` 无 `release_group`/版本/epoch，登录网关不读 lease；M3 §4.2 服务端 `release_group` 维度已落但动态路由快照未接；M2 `control_plane_unit_route` 迁移与同事务边界、启动期动态模式就绪断言、扩容 `HELD` 数据面契约；M3 控制面 API 鉴权与强切审批、自动编排、自动熔断、GM 面板；多组 `reload_config` 广播隔离；`DrainCoordinator.flush` 全局而非按单元，两套状态机尚未统一 |
| 观测 | `/metrics` + Prometheus/Grafana/告警规则；S1 按组观测与 M3 §4.2 `release_group` 指标已落地（见 `archive/plans/done/s1-group-observability-design-2026-12-25.md`） | 自建 Timer 无直方图桶算不了 P99；通知渠道未配；按组自动熔断（`STEP`/`PROMOTE` 闸门）与看板一键回滚可执行入口未落 |
| 配置下发 | `90_1_0` 按 family 版本整族下发；`/login/zones` 已回显 `canaryGroup` | `90_1_0` 无分组维度、默认 `disabled`；分层结果下发需在 `/login/zones` 追加字段（低代价，G0–G4） |

- **今天就能做、零代码**：`canary:<组>` 区服标签 + 手工调整 `ZoneUnit.NodeId` / `nodeconfig`，把若干区服整块指向独立部署的新进程组。区服可见性、`.onDrain` 七步、`DRAIN_BARRIER` 已提供基础；**缺的是自动化控制面与可执行一键回滚**，所以放量步长要保守（1 个内部服 → 1 个小服），M3 自动熔断与回滚面板落地前不得扩至 5%。
- **要投入中大型工程才能自动化**：按 `process-group-canary-design-2026-12-24.md` 的 M1–M3 收敛——M1 已交付；M2 让登录网关改读版本化动态路由快照并加登录期版本门槛；M3 补控制面 API 鉴权与强切审批、发布状态机自动编排、按 `release_group` 自动熔断与可执行一键回滚，并把游戏服单元与既有跨服控制侧统一到同一发布状态机与观测口径（不合并两张 lease 表）。

### 8.3 抛开现有代码，有没有更好的方案？

**有，而且更干净——但仅对「新平台」成立；在现有系统上它不是免费午餐。已作为目标形态正文落在 `docs/plans/todo/process-group-canary-design-2026-12-24.md`（M0–M3 演进）。**

控制面统一归属 + 数据面按版本路由 + 声明式放量的形态：

```
控制面（单独部署，唯一权威）
  ├─ 单元归属表：zoneUnitId → releaseGroup → ownerPeer + ownerEpoch + minClientVersion
  ├─ 发布状态机：prepare → canary(1→5→25→50%) → promote → rollback
  ├─ 排空编排：fence → drain → flush(按单元) → digest → switch → verify
  └─ 按 releaseGroup 的指标/熔断闭环

数据面（无状态化）
  ├─ 游戏服：只认 ownerEpoch + fence，进程本地无权威归属
  ├─ 网关：只查控制面下发的路由快照（本地缓存 + 版本号）
  └─ 客户端：登录回包拿分层结果 + 资源组，按 build 桶加载
```

与当前架构对比：

| 维度 | 当前架构 | Greenfield 最优解 | 评价 |
|---|---|---|---|
| 归属权威 | `ZoneUnit.NodeId` 静态 + `game_unit_lease` + `cross_shard_lease` 三处 | 控制面唯一权威 | 当前是历史演进结果，不是设计选择 |
| 路由切换 | 改资源库/重启游戏服 + 手工切主 | 声明式、秒级、可审计 | 当前改 `ZoneUnit.NodeId` 无需改 Java/重启登录服（60s 刷新），但游戏服需重载 |
| 排空 | 游戏服 flush 全局；跨服侧已有 `JdbcShardLeaseStore` 的 digest/回退语义 | 按单元 flush + 统一发布编排 | 游戏服按单元 flush 与两套统一编排是当前的重点 |
| 观测 | `application=game-server`，`instance` 聚合 | `release_group` 一等标签 | 当前 Prometheus 标签刻意克制，加组标签需改代码 |
| 客户端 | 静态 index.html + 更新库（未接） | 固定引导页 + SW build 桶 | A0–A6 方案 A 已覆盖，方案 B 未启动 |

**迁移路径不是推翻现有系统，而是「先补齐游戏服控制面，再逐步统一编排」**：把静态 `ZoneUnit.NodeId` 作为控制面初始快照；控制面开始写 `game_unit_lease` 并作为唯一 owner；登录网关改读控制面快照；跨服侧复用既有 `JdbcShardLeaseStore` 纳入同一发布状态机与 `release_group` 观测（不重建、不合表）。这样**不重写游戏服、不重写协议**，还可分阶段验收；比「另起炉灶」成本低得多，也比继续堆补丁更干净。

**结论**：总纲的一致性边界策略、四层正交、进程组方向是成立的；当前真实的重点是**先补控制面鉴权与动态路由、再统一编排和熔断**——M1、A0–A6、S1 已交付，M2/M3 与 failure-recovery R1–R5 按 `docs/plans/plan-active.md` 的依赖链推进。抛开代码的最优解正好是这套「控制面统一归属」的演进目标，不是另一套互斥方案。
