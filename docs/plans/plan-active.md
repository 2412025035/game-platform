# 未完成的规划与设计

> **用途**：`docs/plans/todo/` 下仍在进行、只有草案、或仍在持续维护的规划文档一览（按可执行的施工队列组织）。
> **配套**：已完成并验收见 `docs/plans/plan-done.md`；完整状态与验收证据的原始登记表见 `docs/history/plan-status.md`；维护规则见 `docs/rules.md`。
> **校验**：`node scripts/check-doc-links.mjs`（索引覆盖、仓库根文档路径、规则入口）。
> **收口时**：把文档从 `docs/plans/todo/` 移到 `docs/plans/done/`，并在两份清单间搬动对应行；交接单可直接归档到 `docs/history/`。
> **状态口径**：`🚧 进行中/施工中` 已开工且有阶段完成；`📐 设计定稿` 已评审确认但未实施；`📝 草案` 未实施；`⏸ 挂起/触发` 有前置决策或触发条件；`📦 基准/交接` 不单独立项施工。
> `✅ 已交付` 只用于 `plan-done.md`，表示目标已验收。每份文档头部仍是最新出处的第一来源。
> **同步规则**：文档状态变更时同步本表与 `docs/history/plan-status.md`；每行「最近活动」超过 14 天未更新时须与文档头对账一次。
> **最后核对**：2026-12-27 —— 按施工队列重构本表；同步 `room-refactor-plan` §6.1 实际进度、`cross-server-matchmaking-plan` §12.8 技术债现状；`engine-hot-path-gc-and-simplification-plan-2026-12-26.md` 已收口移入 `plan-done.md`；修正取代表断链 `mainserver/docs/external-dependencies.md`。
> 历史累积记录（2026-12-24 ～ 2026-12-27 收口/评审/收口登记）保留在 `docs/history/plan-status.md` 顶部「最后核对 / 补记」。

## 施工总原则

1. **先收口 P0 当前主线**（通用房间改造 → 跨服匹配真进程联调），其 P4/P6 一并清理 `room.command` 透传残余、purpose 中性化与 `ddz-*` 字样；不做兼容垫片。
2. **P1 按依赖顺序推进**：`S3` 协议门禁（低成本，先做）→ `M2` 路由快照 → `M3` 统一编排/熔断 → `failure-recovery R1`；`external-integration-test-configuration-cleanup` 的盘点与写隔离作为真库/压测前置，先做工作项 1/4。
3. **灰度门槛**：无按组观测与一键回滚不放 5%；口径冲突以 `canary-release-master-plan-2026-12-24.md` 为准。
4. 交付判据见各文档「验收标准」；完成并验收的文档移入 `docs/plans/done/`，不在此表留行。

## 一、🔥 当前施工（WIP，最多 2 条）

| 优先级 | 文档 | 状态 | 下一步（恢复入口） | 最近活动 |
|---|---|---|---|---|
| **P0** | `docs/plans/todo/room-refactor-plan-2026-12-27.md` | 🚧 施工中（暂停；P1–P3 ✅、P4 🟡、P5–P6 ⬜；§6.1） | 从 **P4 未完成** 起：插件 SPI 接线（`GamePlugins`）、`DdzRoomUnit`/`DdzRoomModule`/`DdzMatchUnit`/`DdzMatchModule` 通用化改名与 `crossserver.room` 拆分、真 Redis 压测/混沌复跑 → P5 插件归位与合并 `games/doudizhu` → P6 文档清理与全量回归。P2 未做并发阻塞冒烟 + JFR 载体钉住检查 | 2026-12-27 |

> **合并验收里程碑**：`room-refactor-plan` P4/P6 的全量回归与 `cross-server-matchmaking-plan` 的「三游戏服 + 控制面 + Redis 真多进程联调」共用一套环境、一条链路，只搭一次环境、只记一份证据；`cross-server-matchmaking` 的 §12.8 技术债已随房间改造 P1–P4 部分消解（`room.command`/`DEFAULT_ROOM_TYPE` 已删、purpose 已中性 `room`/`match`、`RoomExecutor` future 化已落），剩余 `DdzRoomUnit` 通用化、插件 SPI 接线、`games/doudizhu` 合并与 P6 清理由上述 P4–P6 收尾。

## 二、▶️ 设计定稿待实施（Ready，按依赖顺序）

| 顺序 | 文档 | 状态 | 下一步 / 验收判据 | 最近活动 |
|---|---|---|---|---|
| **1 / P1** | `docs/plans/todo/s3-protocol-evolution-gate-design-2026-12-25.md` | 📐 设计定稿；待实施 | `proto/baseline/field-numbers.txt` + `ProtoValidator.validateBaseline` + 号段表登记校验 + CI `--check`；验收见 §7（低成本，建议与 M2 并行、先于下一次协议变更） | 2026-12-27 |
| **2 / P1** | `docs/plans/todo/m2-dynamic-route-snapshot-design-2026-12-24.md` | 📐 设计定稿；待实施 | 控制面 `control_plane_unit_route`（与 `game_unit_lease` 同事务）、`ZoneRoute` 扩展、动态覆盖层 TTL 超期 fail-closed、`/zones` 展示 + `/choose` 403 硬拦；承接 done 的 A0–A6/资源热更遗留：启用 `minClientAsset`、部署侧引导层 `no-cache` 头；验收见 §8 | 2026-12-27 |
| **3 / P1** | `docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md` | 📐 设计定稿；🟡 部分实施（§4.2 `release_group`、§3 发布状态机 GM 侧） | 依赖 M2；补发布状态机到 M1 控制面的自动编排、§4.3 自动熔断、§4.4 GM 发布面板、P99 直方图桶、控制面表入库、看板一键回滚接入；承接原 M1 遗留（控制面 API 鉴权、强切审批流）与 S1 遗留（自动熔断） | 2026-12-27 |
| **4 / P1** | `docs/plans/todo/failure-recovery-mode-design-2026-12-27.md` | 📐 设计定稿；待实施（未改代码） | **R1 可先起**（策略底座 + SHARD 模式 + `HELD` 快速拒绝）；R2 UNIT 自动接管等 M3，R3 进程恢复、R4 自动回切、R5 混沌演练按 §8 拆分推进；`PROCESS_EXIT` 加速接管默认关 | 2026-12-27 |
| **5 / P1 前置** | `docs/plans/todo/external-integration-test-configuration-cleanup-2026-12-22.md` | 📝 待启动 | 先做工作项 1/4：全仓盘点外部测试与写入副作用隔离；再统一显式集成入口。为真 Redis 压测/混沌与真三服联调提供安全前提 | 2026-12-22 |
| **6 / P2** | `docs/plans/todo/in-game-canary-layering-design-2026-12-24.md` | 📐 设计定稿；未实施 | **G0–G4 不依赖 M2 可先启动**（每层独立 salt + 切片登记表 + `prerequisite` 守卫）；G5 `RULE_POOL` 等 M2 就绪后放行；验收见 §8 | 2026-12-27 |
| **7 / P1 长期** | `docs/plans/todo/platform-refactor-plan.md`（含分卷 `-08`…`-13`）；`docs/plans/todo/platform-refactor-continuation_plan.md` | 🚧 进行中 | 主线剩 placement/排空边界、C02/S02 残留清理、T08（T07 已收口）；基线（2026-12-17）26 个 reactor、4207 条 / 0 失败 / 140 跳过 | 2026-12-17 |

## 三、⏸ 挂起 / 触发项（暂不排施工位）

| 文档 | 状态 | 触发 / 决策条件 | 最近活动 |
|---|---|---|---|
| `docs/plans/todo/doudizhu-h5-plan-2026-12-17.md` | 🚧 M0/R2/M2 初版完成；M3/M4 挂起 | M3 大厅完善与 M4 加固挂到 `room-refactor-plan` P5（斗地主插件归位 + 合并纯规则模块）同步推进；M0 的 1 万局随机对局模拟另列 | 2026-12-20 |
| `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` | 🚧 A2–A4、A5-L、A6-1/2/4、A6-3a 已落地 | 主体已闭环：A6-3b 强制解散待产品语义；路径 B 网关/票据签名并入网关/灰度改造；真多进程联调已合并到「一、当前施工」验收里程碑；报告 `docs/reports/cross-match-load-2026-12-27.md`、`cross-node-chaos-2026-12-27.md` | 2026-12-27 |
| `docs/plans/todo/client-hot-update-ab-design-2026-12-24.md` | 🚧 方案 A 已实施；方案 B 未启动 | 方案 B（外壳与游戏工程拆分）按文档触发条件启动；方案 A 已覆盖 R0–R4 + A0–A6 | 2026-12-26 |
| `docs/plans/todo/h5-client-tech-stack-plan-2026-12-17.md` | 📝 草案（选型讨论记录） | 待定共享客户端 SDK 与渲染层最终取舍；现状已按 Vue + PixiJS 落地，必要时收口 | 2026-12-17 |
| `docs/plans/todo/risk-unified-entry-plan-2026-12-17.md` | 🚧 主体完成（P0–P5 ✅ 2026-12-22）；⏸ P6 | 仅剩 P6「边缘形态与游戏网关」，决策已定、实施待排期 | 2026-12-22 |
| `docs/plans/todo/anti-bot-account-farming-plan.md` / `docs/plans/todo/anti-bot-implementation-checklist.md` | 🚧 登录层多项已落地 | 剩余设备维度分布、行为评分/经济分析/联盟地图关联的部分未落项，按产品与数据条件启动 | 待核对 |
| `docs/plans/todo/log-system-handoff-2026-12-12.md` §7.2 | ⏸ 待规范决策 | `behaviorLog` 无真实写入点；先定埋点规范再动代码（主体已交付并验证通过） | 2026-12-12 |
| `docs/plans/todo/open-server-init-handoff-2026-12-12.md` §3 遗留 | ⏸ 待收尾 | 交接单 P0/P1/P2 与 §5 验收均已通过；仅剩收敛 `scripts/init-local-db.ps1`、回填 `RecreateServerMain` 的 P0 | 2026-12-12 |

## 四、📦 基准 / 总纲 / 交接（不单独立项施工）

| 文档 | 作用 | 现行口径 |
|---|---|---|
| `docs/plans/todo/canary-release-master-plan-2026-12-24.md` | 灰度总纲、唯一决策入口（P1） | 四层正交架构、策略选择器、A0–A6/S1–S5/G0–G5/M0–M3 路线图；口径冲突以本文件为准 |
| `docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` | 范围权威表 + 改造清单（P1） | W1–W6 / B1–B6 / C1–C2；服务端玩法规则首选控制面统一归属（M0–M3），C1 仅备选 |
| `docs/plans/todo/process-group-canary-design-2026-12-24.md` | 控制面统一归属目标形态（P1） | M0–M3；M1 已落地（见 `plan-done.md`），M2/M3 见「二、Ready」 |
| `docs/plans/todo/room-framework-design-2026-12-17.md` | 房间框架设计基准（P0 基准） | R0–R3 已落地、R4 指标收尾；后续改造按 `room-refactor-plan-2026-12-27.md`；剩余指标随改造收尾 |
| `docs/plans/todo/platform-refactor-plan-08-misc-warzone.md`、`docs/plans/todo/platform-refactor-plan-09-cleanup.md`、`docs/plans/todo/platform-refactor-plan-10-rpc.md`、`docs/plans/todo/platform-refactor-plan-11-dependency-upgrade.md`、`docs/plans/todo/platform-refactor-plan-12-extension-roadmap.md`、`docs/plans/todo/platform-refactor-plan-13-gm-and-item.md` | `platform-refactor-plan.md` §8–§13 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md`；外部依赖退出以 `docs/plans/done/dependency-exit.md` 为准 |

## 已被取代 / 仅作历史的设计

这些文档保留下来只为说明「当初为什么这样定」，现行口径一律以新文档为准。
目前记录在案的是**文档内的章节级取代**（不是整份文档），所以在原文件里就地标注、未拆分移动：

| 被取代的内容 | 所在文档 | 现行出处 |
|---|---|---|
| Phase 2 配置形态（`<Common>` / `<Global>` / `<Sworn>` / `<Module>` 节点、`ActorRuntimeProfile`、permit 绑在 actor 类型上） | `docs/plans/done/actor-improvement-and-config-simplification-plan-2026-12-04.md` §3 | `docs/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` + 随包 `actor/actor_runtime.xml` |
| 首版 RPC04 实现描述、旧 RMI/userjob 六步退出表 | `docs/plans/done/rpc04-task-contract-design-2026-11-23.md`、`docs/plans/todo/platform-refactor-plan-10-rpc.md`、`mainserver/docs/external-dependencies.md` §2.4.3 | `docs/plans/todo/platform-refactor-plan.md` §4.1 对账 |
| DEP02 第七/八组结论 | `docs/plans/todo/platform-refactor-plan-11-dependency-upgrade.md` | 文档内 2026-12-01 更新块 |

## 历史资料（docs/history/）

| 文档 | 说明 |
|---|---|
| `docs/history/plan-status.md` | 规划/设计文档状态总表（本清单的原始来源）。其中被取代的章节（如 `actor-improvement…` 的 Phase 2 配置形态）保留作演化历史，现行口径以新文档为准 |
