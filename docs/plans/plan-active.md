# 未完成的规划与设计

> **用途**：`docs/plans/todo/` 下仍在进行、只有草案、或仍在持续维护的规划文档一览（按可执行的施工队列组织）。
> **配套**：已完成并验收见 `docs/plans/plan-done.md`；完整状态与验收证据的原始登记表见 `docs/history/plan-status.md`；维护规则见 `docs/rules.md`。
> **校验**：`node scripts/check-doc-links.mjs`（索引覆盖、仓库根文档路径、规则入口）。
> **收口时**：把文档从 `docs/plans/todo/` 移到 `docs/plans/done/`，并在两份清单间搬动对应行；交接单可直接归档到 `docs/history/`。
> **状态口径**：`🚧 进行中/施工中` 已开工且有阶段完成；`📐 设计定稿` 已评审确认但未实施；`📝 草案` 未实施；`⏸ 挂起/触发` 有前置决策或触发条件；`📦 基准/交接` 不单独立项施工。
> `✅ 已交付` 只用于 `plan-done.md`，表示目标已验收。每份文档头部仍是最新出处的第一来源。
> **同步规则**：文档状态变更时同步本表与 `docs/history/plan-status.md`；每行「最近活动」超过 14 天未更新时须与文档头对账一次。
> **最后核对**：2026-12-28 —— 按方案审核结论修订施工队列：P0 第二施工位显式列为「多进程联调 + 写隔离前置」，P1 改为线性依赖链并移除交叉「先做」措辞；状态标记与 `risk-unified-entry` / `open-server-init` / `room-framework-design` / `cross-server-matchmaking` 文档头对账；修正 DEP02 取代出处、R4 进度、anti-bot 活动日期与报告完整路径。
> 历史累积记录（2026-12-24 ～ 2026-12-27 收口/评审/收口登记）保留在 `docs/history/plan-status.md` 顶部「最后核对 / 补记」。

## 施工总原则

1. **先收口 P0 当前主线**（通用房间改造 → 跨服匹配真进程联调），其 P4/P6 一并清理 `room.command` 透传残余、purpose 中性化与 `ddz-*` 字样；不做兼容垫片。`room-refactor-plan-2026-12-27.md` 是语义化房间 RPC 的唯一现行出处；`cross-server-matchmaking-plan-2026-12-21.md` §8/§10/§12.8 中 `room.command` 相关段落为 2026-12-26 历史审计快照。
2. **P0 的真库/压测写隔离前置**：先完成 `external-integration-test-configuration-cleanup` 工作项 1/4（盘点外部测试与写入副作用隔离），再执行真 Redis 压测/混沌复跑与三服真多进程联调。
3. **P1 线性依赖链（禁止并行跳序）**：`S3` 协议门禁 → `external-integration-test-configuration-cleanup`（全量）→ `M2` 路由快照（含 `HELD` 数据面契约与引导层 `no-cache`）→ `M3` 控制面鉴权/强切审批/自动编排/自动熔断 → `failure-recovery R1`（`HELD` 快速拒绝，依赖 M2/M3 鉴权）→ `R2 UNIT 自动接管` → `R3 进程恢复` → `R4 自动回切` → `R5 混沌演练`。`G0–G4` 与 `R1` 策略底座无 M2 依赖，可在 P1 前置完成后并行；口径冲突以 `canary-release-master-plan-2026-12-24.md` 为准。
4. **灰度门槛**：无按组观测与可执行一键回滚不放 5%；在 M3 §4.3 自动熔断与 §4.4 回滚面板落地前，上限为「1 内部服 → 1 小服」，且 `STEP`/`PROMOTE` 不得绕过回滚就绪校验。
5. 交付判据见各文档「验收标准」；完成并验收的文档移入 `docs/plans/done/`，不在此表留行。

## 一、🔥 当前施工（WIP，最多 2 条）

| 优先级 | 文档 | 状态 | 下一步（恢复入口） | 最近活动 |
|---|---|---|---|---|
| **P0-1** | `docs/plans/todo/room-refactor-plan-2026-12-27.md` | 🚧 施工中（暂停；P1–P3 ✅、P2 验收 🟡、P4 🟡、P5–P6 ⬜；§6.1） | 从 **P4 未完成** 起：插件 SPI 接线（`GamePlugins` 在两处组合根装配 + `RoomManager.register(GamePlugin)` 一致性校验）、`DdzRoomUnit`/`DdzRoomModule`/`DdzMatchUnit`/`DdzMatchModule` 通用化改名与 `crossserver.room` 拆分、按 `RoomType` 取座位数/超时、补 `leave/ready/nextRound` 的 `leaseEpoch` 代次校验、假插件 `room-test` 守卫测试 → P5 插件归位与合并 `games/doudizhu` → P6 文档清理与全量回归。P2 补并发阻塞冒烟 + JFR 载体钉住检查与有界 `join()`/下游信号量预算。P4/P6 完成后以 `room`/`match` purpose 与通用 `RoomUnit` 复跑真 Redis 压测/混沌（已有 2026-12-27 真 Redis 基线，不是首次运行） | 2026-12-27 |
| **P0-2** | `docs/plans/todo/external-integration-test-configuration-cleanup-2026-12-22.md`（工作项 1/4）＋ `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md`（真多进程验收） | 🚧 前置盘点待启动；真多进程联调未验收 | 先完成工作项 1/4：全仓盘点外部测试与写入副作用隔离，明确默认 `mvn test` 不写真库；随后共用一套环境跑「三游戏服 + 控制面 + 真库/Redis」联调，验收 `cross-server-matchmaking-plan` §6 P1/P2（同一 `roomId`/路由、三端完成一局、切主 Fence、重连恢复），只搭一次环境、只记一份证据 | 2026-12-27 |

> **合并验收里程碑**：P0-1 的 P4/P6 全量回归与 P0-2 的三服真多进程联调共用一套环境、一条链路；`cross-server-matchmaking-plan` 的 §12.8 技术债已随房间改造 P1–P4 代码落地（`room.command`/`DEFAULT_ROOM_TYPE` 已删、purpose 已中性 `room`/`match`、`RoomExecutor` future 化已落），但文档 §8/§10/§12.8 的过期口径与剩余 `DdzRoomUnit` 通用化、插件 SPI 接线、`games/doudizhu` 合并、P6 清理仍由 P0-1 收尾。收口前不得把 `cross-server-matchmaking-plan` P1/P2 标为已验收。

## 二、▶️ 设计定稿待实施（Ready，按依赖顺序）

| 顺序 | 文档 | 状态 | 下一步 / 验收判据 | 最近活动 |
|---|---|---|---|---|
| **1 / P1** | `docs/plans/todo/s3-protocol-evolution-gate-design-2026-12-25.md` | 📐 设计定稿；待实施 | `proto/baseline/field-numbers.txt` + `ProtoValidator.validateBaseline` + 号段表登记校验 + CI `--check`；**排在 P0/P4 协议破坏性变更之后**（或对 P0 已评审的一次性不兼容变更走显式审批基线刷新），避免门禁与 P4 删除 `roomType`/`room.command` 直接冲突；验收见 §7 | 2026-12-27 |
| **2 / P1** | `docs/plans/todo/external-integration-test-configuration-cleanup-2026-12-22.md` | 📝 待启动（工作项 1/4 已列 P0-2） | 完成工作项 2–6：统一显式集成入口、配置回退、写入副作用分类与清理守卫；作为 M3 回滚演练与 R5 混沌的硬前置 | 2026-12-22 |
| **3 / P1** | `docs/plans/todo/m2-dynamic-route-snapshot-design-2026-12-24.md` | 📐 设计定稿；待实施 | 明确 `control_plane_unit_route` 迁移与同事务边界、启动期动态模式就绪断言（存在 `RULE_POOL` 切片时不允许静默回落静态目录）、统一 `HELD`/`state`/`ttlMs` 快照契约与刷新 SLA；`ZoneRoute` 扩展、TTL 超期 fail-closed、`/zones` 展示 + `/choose` 403 硬拦；承接 A0–A6/资源热更遗留：启用 `minClientAsset`、部署侧引导层 `no-cache` 头；验收见 §8 | 2026-12-27 |
| **4 / P1** | `docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md` | 📐 设计定稿；🟡 部分实施（§4.2 `release_group`、§3 发布状态机 GM 侧） | 依赖 M2；**先补控制面 API 鉴权与 `operator` 主体来源、强切审批流（含人工与 `system:auto-failover`）**，再补发布状态机到 M1 控制面的自动编排、§4.3 自动熔断、`STEP`/`PROMOTE` 回滚就绪闸门、§4.4 GM 发布面板与看板一键回滚可执行入口、P99 直方图桶、控制面表入库；承接 S1 遗留（自动熔断）；补多组 `reload_config` 广播隔离与共存测试 | 2026-12-27 |
| **5 / P1** | `docs/plans/todo/failure-recovery-mode-design-2026-12-27.md` | 📐 设计定稿；待实施（未改代码） | 实施顺序：R1 策略底座/SHARD 模式/`HELD` 快速拒绝（`HELD` 需 M2 数据面契约、M3 控制面鉴权就绪）→ R2 UNIT 自动接管（等 M3）→ R3 进程恢复 → R4 自动回切 → R5 混沌演练（依赖配置与写隔离）；`PROCESS_EXIT` 加速接管默认关；与 M3 统一 force-handoff 审批策略 | 2026-12-27 |
| **6 / P2（可并行）** | `docs/plans/todo/in-game-canary-layering-design-2026-12-24.md` | 📐 设计定稿；未实施 | G0–G4 不依赖 M2，可与 P1 前置并行（每层独立 salt + 切片登记表 + `prerequisite` 守卫）；G5 `RULE_POOL` 须 M2 动态模式就绪断言通过后放行；验收见 §8 | 2026-12-27 |
| **7 / P1 长期** | `docs/plans/todo/platform-refactor-plan.md`（含分卷 `-08`…`-13`）；`docs/plans/todo/platform-refactor-continuation_plan.md` | 🚧 进行中 | 主线剩 placement/排空边界、C02/S02 残留清理、T08（T07 已收口）；当前回归基线（2026-12-26/27）见 `docs/plans/plan-done.md` 与 `docs/history/plan-status.md`，不再使用 2026-12-17 的 26 reactor / 4207 条旧基线 | 2026-12-17 |

## 三、⏸ 挂起 / 触发项（暂不排施工位）

| 文档 | 状态 | 触发 / 决策条件 | 最近活动 |
|---|---|---|---|
| `docs/plans/todo/doudizhu-h5-plan-2026-12-17.md` | 🚧 M0/R2/M2 初版完成；M3/M4 挂起 | M3 大厅完善与 M4 加固挂到 `docs/plans/todo/room-refactor-plan-2026-12-27.md` P5（斗地主插件归位 + 合并纯规则模块）同步推进；M0 的 1 万局随机对局模拟另列 | 2026-12-20 |
| `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` | 🚧 代码闭环已接线；真多进程 P1/P2 验收未达 | 主体为**代码级闭环**：A6-3b 强制解散待产品语义；路径 B 网关/票据签名并入网关/灰度改造；真三服联调已列 P0-2 合并验收里程碑；报告 `docs/reports/cross-match-load-2026-12-27.md`、`docs/reports/cross-node-chaos-2026-12-27.md` 只覆盖真 Redis 单 JVM 压测与跨服宿主真多进程混沌，不替代三游戏服验收 | 2026-12-27 |
| `docs/plans/todo/client-hot-update-ab-design-2026-12-24.md` | 🚧 方案 A 已实施；方案 B 未启动 | 方案 B（外壳与游戏工程拆分）按文档触发条件启动；方案 A 已覆盖 R0–R4 + A0–A6；D1–D8 已在 A0–A6 修复，W1 口径按总纲与 `docs/plans/done/a0-a6-client-loading-design-2026-12-24.md` 同步 | 2026-12-26 |
| `docs/plans/todo/h5-client-tech-stack-plan-2026-12-17.md` | 📝 草案（选型讨论记录） | 待定共享客户端 SDK 与渲染层最终取舍；现状已按 Vue + PixiJS 落地，必要时收口 | 2026-12-17 |
| `docs/plans/todo/risk-unified-entry-plan-2026-12-17.md` | 🚧 主体完成（P0–P5 ✅ 2026-12-22）；⏸ P6 | 仅剩 P6「边缘形态与游戏网关」，决策已定、实施待排期；P4 真 Redis 双进程 E2E 未补验 | 2026-12-22 |
| `docs/plans/todo/anti-bot-account-farming-plan.md` | 🚧 登录层多项已落地 | 剩余设备维度分布、行为评分/经济分析/联盟地图关联的部分未落项；P0 表中 `c_accountcounter` / `risk_device` / `risk_account_device` 已被 Redis 方案取代，§10 四项待确认事项需先定责 | 2026-12-19 |
| `docs/plans/todo/anti-bot-implementation-checklist.md` | 🚧 与总体方案同步；指标看板部分完成 | 仅设备维度分布未落（`risk` 侧 `ResourceFlowGraphAnalyzer` 已就绪）；按产品与数据条件启动 | 2026-12-19 |
| `docs/plans/todo/log-system-handoff-2026-12-12.md` §7.2 | ⏸ 待规范决策 | `behaviorLog` 无真实写入点；先定埋点规范与验收判据再动代码（主体已交付并验证通过） | 2026-12-12 |
| `docs/plans/todo/open-server-init-handoff-2026-12-12.md` | 📦 交接（P0/P1/P2 与 §5 验收均已完成） | 无剩余施工项；§3 仅作原始交接规格记录，可归档至 `docs/history/` | 2026-12-12 |

## 四、📦 基准 / 总纲 / 交接（不单独立项施工）

| 文档 | 作用 | 现行口径 |
|---|---|---|
| `docs/plans/todo/canary-release-master-plan-2026-12-24.md` | 灰度总纲、唯一决策入口（P1） | 四层正交架构、策略选择器、A0–A6/S1–S5/G0–G5/M0–M3 路线图；口径冲突以本文件为准；§8 代码评估为 2026-12-24 历史快照，现状以 `docs/plans/done/` 各收口行与 M3 文档头为准 |
| `docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` | 范围权威表 + 改造清单（P1） | W1–W6 / B1–B6 / C1–C2；服务端玩法规则首选控制面统一归属（M0–M3），C1 仅备选 |
| `docs/plans/todo/process-group-canary-design-2026-12-24.md` | 控制面统一归属目标形态（P1） | M0–M3；M1 已落地（见 `docs/plans/plan-done.md`），M2/M3 见「二、Ready」 |
| `docs/plans/todo/room-framework-design-2026-12-17.md` | 房间框架设计基准（P0 基准） | R0–R3 已落地、R4 🚧 进行中（压测、混沌重连、配置热更、结算对账未完成）；后续改造按 `docs/plans/todo/room-refactor-plan-2026-12-27.md` |
| `docs/plans/todo/platform-refactor-plan-08-misc-warzone.md` | `platform-refactor-plan.md` §8 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md` |
| `docs/plans/todo/platform-refactor-plan-09-cleanup.md` | `platform-refactor-plan.md` §9 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md` |
| `docs/plans/todo/platform-refactor-plan-10-rpc.md` | `platform-refactor-plan.md` §10 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md`；DEP02 第七/八组结论见 §10、§10.x 的 2026-12-01 更新块 |
| `docs/plans/todo/platform-refactor-plan-11-dependency-upgrade.md` | `platform-refactor-plan.md` §11 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md`；外部依赖退出以 `docs/plans/done/dependency-exit.md` 为准 |
| `docs/plans/todo/platform-refactor-plan-12-extension-roadmap.md` | `platform-refactor-plan.md` §12 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md` |
| `docs/plans/todo/platform-refactor-plan-13-gm-and-item.md` | `platform-refactor-plan.md` §13 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md` |

## 已被取代 / 仅作历史的设计

这些文档保留下来只为说明「当初为什么这样定」，现行口径一律以新文档为准。
目前记录在案的是**文档内的章节级取代**（不是整份文档），所以在原文件里就地标注、未拆分移动：

| 被取代的内容 | 所在文档 | 现行出处 |
|---|---|---|
| Phase 2 配置形态（`<Common>` / `<Global>` / `<Sworn>` / `<Module>` 节点、`ActorRuntimeProfile`、permit 绑在 actor 类型上） | `docs/plans/done/actor-improvement-and-config-simplification-plan-2026-12-04.md` §3 | `docs/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` + 随包 `actor/actor_runtime.xml` |
| 首版 RPC04 实现描述、旧 RMI/userjob 六步退出表 | `docs/plans/done/rpc04-task-contract-design-2026-11-23.md`、`docs/plans/todo/platform-refactor-plan-10-rpc.md`、`mainserver/docs/external-dependencies.md` §2.4.3 | `docs/plans/todo/platform-refactor-plan.md` §4.1 对账 |
| DEP02 第七/八组结论 | `docs/plans/todo/platform-refactor-plan-10-rpc.md` §10.x（2026-12-01 更新块） | `docs/plans/done/dependency-consolidation-plan-2026-12-24.md` §7.1（gRPC 1.86.0 / netty 4.2.22.Final） |

## 历史资料（docs/history/）

| 文档 | 说明 |
|---|---|
| `docs/history/plan-status.md` | 规划/设计文档状态总表（本清单的原始来源）。其中被取代的章节（如 `actor-improvement…` 的 Phase 2 配置形态）保留作演化历史，现行口径以新文档为准 |
