# 未完成的规划与设计

> **用途**：`docs/plans/todo/` 下仍在进行、只有草案、或仍在持续维护的规划文档一览（按可执行的施工队列组织）。
> **配套**：已完成并验收见 `archive/plans/plan-done.md`；完整状态与验收证据的原始登记表见 `archive/history/plan-status.md`；维护规则见 `docs/rules.md`。
> **校验**：`node scripts/check-doc-links.mjs` 与 `node scripts/check-doc-layering.mjs`（索引覆盖、仓库根文档路径、规则入口、归档隔离与薄索引体量）。
> **收口时**：运行 `node scripts/archive-completed-doc.mjs <doc.md> --type="..." --date=YYYY-MM-DD --evidence=<路径>`；自动移文件、搬动索引行（薄索引）、改写全仓引用并跑双校验，详见 `docs/rules.md` §4。
> **状态口径**：`🚧 进行中/施工中` 已开工且有阶段完成；`📐 设计定稿` 已评审确认但未实施；`📝 草案` 未实施；`⏸ 挂起/触发` 有前置决策或触发条件；`📦 基准/交接` 不单独立项施工。
> `✅ 已交付` 只用于 `plan-done.md`，表示目标已验收。每份文档头部仍是最新出处的第一来源。
> **同步规则**：文档状态变更时同步 `docs/plans/plan-active.md` / `archive/plans/plan-done.md` 与 `docs/current/` 现行层；`archive/history/plan-status.md` 自 2026-12-28 起冻结、不再逐行同步。每行「最近活动」超过 14 天未更新时须与文档头对账一次。
> **默认阅读入口**：`docs/current/README.md`（现行架构、施工队列、决策裁决、验证守卫，约 17 KB）；本表是完整施工登记，不要求默认通读。
> **最后核对**：2026-12-29 —— 外部集成测试配置治理（external-integration-test-configuration-cleanup-2026-12-22.md）工作项 1–6 全部完成并移入 archive/plans/done/，根目录默认真库 mvn -B test 全量 5180 条 / 0 失败 / 0 错误 / 26 条显式条件跳过，证据 archive/reports/external-integration-regression-2026-12-29.md；施工队列下一入口为 cross-server-matchmaking-plan 的三服真多进程 P1/P2 联调验收；此前 2026-12-28 —— 通用房间改造 `room-refactor-plan-2026-12-27.md` P1–P6 全部完成并验收，已移入 `archive/plans/done/`；外部集成测试配置治理工作项 1–5 完成（默认 `mvn test` 连本机真库、缺配置/驱动直接失败、写入统一隔离 `platform_test_*`、资源库 golden 重生成），工作项 6 分模块验证通过（gm 42、paymentserver 6、misc 546、server-rpc 120、crossserver 12、loginserver 真库/真 Redis E2E 与主服 DB 夹具相关用例），根目录全量 `mvn test` 按用户要求暂停；施工队列下一入口为复跑根目录全量回归后执行三服真多进程联调；状态标记与 `risk-unified-entry` / `open-server-init` / `room-framework-design` / `cross-server-matchmaking` 文档头对账。
> 历史累积记录（2026-12-24 ～ 2026-12-27 收口/评审/收口登记）保留在 `archive/history/plan-status.md` 顶部「最后核对 / 补记」。

## 施工总原则

1. **完整性守门（用户口径）**：后续所有「达成最终目的」的改造按 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §1 执行——目标语义必须成为唯一语义，禁止为兼容旧代码保留双代码、旧构造器/标志、静默回落与隐式默认；确需迁移时只允许该文 §1.2 的三种带终点机制。通用房间改造（`archive/plans/done/room-refactor-plan-2026-12-27.md`）是正面样板；`cross-server-matchmaking-plan-2026-12-21.md` §8/§10/§12.8 中旧协议段落为 2026-12-26 历史审计快照。
2. **P0 当前主线只剩跨服匹配真进程联调**：通用房间改造（`archive/plans/done/room-refactor-plan-2026-12-27.md`）P1–P6 已于 2026-12-28 验收关闭，不做兼容垫片；后续以该 done 文档作为语义化房间 RPC 与 `room`/`match` 中性 purpose 的现行口径。
3. **P0 的默认真库/写隔离口径已收口**：`archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md` 工作项 1–6 全部完成（默认 `mvn test` 连本机真库、缺配置/驱动直接失败、写入统一 `platform_test_*` 隔离库；全量 5180/0/0/26，见 `archive/reports/external-integration-regression-2026-12-29.md`）。P1 线性链中 `real-db-tests` / `Assume` 红线清零归 `clean-final-state-refactor-2026-12-28.md` §4 守门。
4. **P1 线性依赖链（禁止并行跳序）**：`S3` 协议门禁 → `external-integration-test-configuration-cleanup`（已完成）→ `M2` 路由快照（含 `HELD` 数据面契约与引导层 `no-cache`）→ `M3` 控制面鉴权/强切审批/自动编排/自动熔断 → `failure-recovery R1`（`HELD` 快速拒绝，依赖 M2/M3 鉴权）→ `R2 UNIT 自动接管` → `R3 进程恢复` → `R4 自动回切` → `R5 混沌演练`。`G0–G4` 与 `R1` 策略底座无 M2 依赖，可在 P1 前置完成后并行；口径冲突以 `canary-release-master-plan-2026-12-24.md` 为准。
5. **灰度门槛**：无按组观测与可执行一键回滚不放 5%；在 M3 §4.3 自动熔断与 §4.4 回滚面板落地前，上限为「1 内部服 → 1 小服」，且 `STEP`/`PROMOTE` 不得绕过回滚就绪校验。
6. 交付判据见各文档「验收标准」；完成并验收的文档移入 `archive/plans/done/`，不在此表留行。

## 一、🔥 当前施工（WIP，最多 2 条）

| 优先级 | 文档 | 状态 | 下一步（恢复入口） | 最近活动 |
|---|---|---|---|---|
| **P0-1** | `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md`（真多进程验收） | 🚧 代码闭环已接线；跨服推送断点已修 + 三服验收脚手架已编译；真库/Redis 未实跑 | 沿用已收口的默认真库/写隔离环境（`archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md`、`archive/reports/external-integration-regression-2026-12-29.md`），实跑 `ThreeGameServerMatchE2ETest`（三游戏服 + 控制面 + 真库/Redis），验收 `cross-server-matchmaking-plan` §6 P1/P2（同一 `roomId`/路由、三端完成一局、切主 Fence、重连恢复），只搭一次环境、只记一份证据；进度见该文档头 2026-12-29 段 | 2026-12-29 |

> **验收里程碑**：通用房间改造已收口（P1–P6 全量回归、真 Redis 压测/混沌复跑与真 MySQL 混沌均通过）；`cross-server-matchmaking-plan` §12.8 技术债已全部落地（语义化 RPC、`room`/`match` purpose、通用 `RoomUnit/MatchUnit`、插件 SPI、`games/doudizhu` 并入删除）。相关设计文档中的 §8/§10/§12.8 旧口径仅作历史审计快照；`cross-server-matchmaking-plan` P1/P2 仍需由当前 P0-1 的三服真多进程联调验收，验收前不得标为已验收。

## 二、▶️ 设计定稿待实施（Ready，按依赖顺序）

| 顺序 | 文档 | 状态 | 下一步 / 验收判据 | 最近活动 |
|---|---|---|---|---|
| **1 / P1（守门）** | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` | 📐 设计定稿（待评审）；未实施 | 按 §3 线性链执行「外部测试基线 → S3 → M2 → M3 → R1..R5 → G0..G5」，逐项落实 §2 兼容项清理；以 §4 静态/测试守卫与证据格式收口，完成后按 `docs/rules.md` §4 移入 `archive/plans/done/` | 2026-12-28 |
| **2 / P1** | `docs/plans/todo/s3-protocol-evolution-gate-design-2026-12-25.md` | 📐 设计定稿；待实施 | `proto/baseline/field-numbers.txt` + `ProtoValidator.validateBaseline` + 号段表登记校验 + CI `--check`；**排在已完成的房间协议破坏性变更之后**（或对已评审的一次性不兼容变更走显式审批基线刷新），避免门禁与房间语义化 RPC 升级直接冲突；验收见 §7 | 2026-12-27 |
| **3 / P1** | `docs/plans/todo/m2-dynamic-route-snapshot-design-2026-12-24.md` | 📐 设计定稿；待实施 | 明确 `control_plane_unit_route` 迁移与同事务边界、启动期动态模式就绪断言（存在 `RULE_POOL` 切片时不允许静默回落静态目录）、统一 `HELD`/`state`/`ttlMs` 快照契约与刷新 SLA；`ZoneRoute` 扩展、TTL 超期 fail-closed、`/zones` 展示 + `/choose` 403 硬拦；承接 A0–A6/资源热更遗留：启用 `minClientAsset`、部署侧引导层 `no-cache` 头；验收见 §8 | 2026-12-27 |
| **4 / P1** | `docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md` | 📐 设计定稿；🟡 部分实施（§4.2 `release_group`、§3 发布状态机 GM 侧） | 依赖 M2；**先补控制面 API 鉴权与 `operator` 主体来源、强切审批流（含人工与 `system:auto-failover`）**，再补发布状态机到 M1 控制面的自动编排、§4.3 自动熔断、`STEP`/`PROMOTE` 回滚就绪闸门、§4.4 GM 发布面板与看板一键回滚可执行入口、P99 直方图桶、控制面表入库；承接 S1 遗留（自动熔断）；补多组 `reload_config` 广播隔离与共存测试 | 2026-12-27 |
| **5 / P1** | `docs/plans/todo/failure-recovery-mode-design-2026-12-27.md` | 📐 设计定稿；待实施（未改代码） | 实施顺序：R1 策略底座/SHARD 模式/`HELD` 快速拒绝（`HELD` 需 M2 数据面契约、M3 控制面鉴权就绪）→ R2 UNIT 自动接管（等 M3）→ R3 进程恢复 → R4 自动回切 → R5 混沌演练（依赖配置与写隔离）；`PROCESS_EXIT` 加速接管默认关；与 M3 统一 force-handoff 审批策略 | 2026-12-27 |
| **6 / P2（可并行）** | `docs/plans/todo/in-game-canary-layering-design-2026-12-24.md` | 📐 设计定稿；未实施 | G0–G4 不依赖 M2，可与 P1 前置并行（每层独立 salt + 切片登记表 + `prerequisite` 守卫）；G5 `RULE_POOL` 须 M2 动态模式就绪断言通过后放行；验收见 §8 | 2026-12-27 |
| **7 / P1 长期** | `docs/plans/todo/platform-refactor-plan.md`（含分卷 `-08`…`-13`）；`docs/plans/todo/platform-refactor-continuation_plan.md` | 🚧 进行中 | 主线剩 placement/排空边界、C02/S02 残留清理、T08（T07 已收口）；当前回归基线（2026-12-26/27）见 `archive/plans/plan-done.md` 与 `archive/history/plan-status.md`，不再使用 2026-12-17 的 26 reactor / 4207 条旧基线 | 2026-12-17 |

## 三、⏸ 挂起 / 触发项（暂不排施工位）

| 文档 | 状态 | 触发 / 决策条件 | 最近活动 |
|---|---|---|---|
| `docs/plans/todo/doudizhu-h5-plan-2026-12-17.md` | 🚧 M0/R2/M2 初版完成；M3/M4 挂起 | 斗地主纯规则已并入 `games/doudizhu-room`（房间改造 P5 已完成）；M3 大厅完善与 M4 加固仍待排期；M0 的 1 万局随机对局模拟另列 | 2026-12-28 |
| `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` | 🚧 代码闭环已接线；真多进程 P1/P2 验收未达（2026-12-29：跨服推送断点已修、三服脚手架已编译，真库/Redis 未实跑） | 主体为**代码级闭环**：A6-3b 强制解散待产品语义；路径 B 网关/票据签名并入网关/灰度改造；真三服联调已列 P0-1 验收里程碑，进度见文档头 2026-12-29 段；报告 `archive/reports/cross-match-load-2026-12-27.md`、`archive/reports/cross-node-chaos-2026-12-27.md` 只覆盖真 Redis 单 JVM 压测与跨服宿主真多进程混沌，不替代三游戏服验收 | 2026-12-29 |
| `docs/plans/todo/client-hot-update-ab-design-2026-12-24.md` | 🚧 方案 A 已实施；方案 B 未启动 | 方案 B（外壳与游戏工程拆分）按文档触发条件启动；方案 A 已覆盖 R0–R4 + A0–A6；D1–D8 已在 A0–A6 修复，W1 口径按总纲与 `archive/plans/done/a0-a6-client-loading-design-2026-12-24.md` 同步 | 2026-12-26 |
| `docs/plans/todo/h5-client-tech-stack-plan-2026-12-17.md` | 📝 草案（选型讨论记录） | 待定共享客户端 SDK 与渲染层最终取舍；现状已按 Vue + PixiJS 落地，必要时收口 | 2026-12-17 |
| `docs/plans/todo/risk-unified-entry-plan-2026-12-17.md` | 🚧 主体完成（P0–P5 ✅ 2026-12-22）；⏸ P6 | 仅剩 P6「边缘形态与游戏网关」，决策已定、实施待排期；P4 真 Redis 双进程 E2E 未补验 | 2026-12-22 |
| `docs/plans/todo/anti-bot-account-farming-plan.md` | 🚧 登录层多项已落地 | 剩余设备维度分布、行为评分/经济分析/联盟地图关联的部分未落项；P0 表中 `c_accountcounter` / `risk_device` / `risk_account_device` 已被 Redis 方案取代，§10 四项待确认事项需先定责 | 2026-12-19 |
| `docs/plans/todo/anti-bot-implementation-checklist.md` | 🚧 与总体方案同步；指标看板部分完成 | 仅设备维度分布未落（`risk` 侧 `ResourceFlowGraphAnalyzer` 已就绪）；按产品与数据条件启动 | 2026-12-19 |
| `docs/plans/todo/log-system-handoff-2026-12-12.md` §7.2 | ⏸ 待规范决策 | `behaviorLog` 无真实写入点；先定埋点规范与验收判据再动代码（主体已交付并验证通过） | 2026-12-12 |
| `docs/plans/todo/open-server-init-handoff-2026-12-12.md` | 📦 交接（P0/P1/P2 与 §5 验收均已完成） | 无剩余施工项；§3 仅作原始交接规格记录，可归档至 `archive/history/` | 2026-12-12 |

## 四、📦 基准 / 总纲 / 交接（不单独立项施工）

| 文档 | 作用 | 现行口径 |
|---|---|---|
| `docs/plans/todo/canary-release-master-plan-2026-12-24.md` | 灰度总纲、唯一决策入口（P1） | 四层正交架构、策略选择器、A0–A6/S1–S5/G0–G5/M0–M3 路线图；口径冲突以本文件为准；§8 代码评估为 2026-12-24 历史快照，现状以 `archive/plans/done/` 各收口行与 M3 文档头为准 |
| `docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` | 范围权威表 + 改造清单（P1） | W1–W6 / B1–B6 / C1–C2；服务端玩法规则首选控制面统一归属（M0–M3），C1 仅备选 |
| `docs/plans/todo/process-group-canary-design-2026-12-24.md` | 控制面统一归属目标形态（P1） | M0–M3；M1 已落地（见 `archive/plans/plan-done.md`），M2/M3 见「二、Ready」 |
| `docs/plans/todo/room-framework-design-2026-12-17.md` | 房间框架设计基准（P0 基准） | R0–R3 已落地、R4 🚧 进行中（压测、混沌重连、配置热更、结算对账未完成）；通用房间改造已按 `archive/plans/done/room-refactor-plan-2026-12-27.md` 完成 P1–P6 收口 |
| `docs/plans/todo/platform-refactor-plan-08-misc-warzone.md` | `platform-refactor-plan.md` §8 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md` |
| `docs/plans/todo/platform-refactor-plan-09-cleanup.md` | `platform-refactor-plan.md` §9 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md` |
| `docs/plans/todo/platform-refactor-plan-10-rpc.md` | `platform-refactor-plan.md` §10 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md`；DEP02 第七/八组结论见 §10、§10.x 的 2026-12-01 更新块 |
| `docs/plans/todo/platform-refactor-plan-11-dependency-upgrade.md` | `platform-refactor-plan.md` §11 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md`；外部依赖退出以 `archive/plans/done/dependency-exit.md` 为准 |
| `docs/plans/todo/platform-refactor-plan-12-extension-roadmap.md` | `platform-refactor-plan.md` §12 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md` |
| `docs/plans/todo/platform-refactor-plan-13-gm-and-item.md` | `platform-refactor-plan.md` §13 分卷 | 章节编号与原文档一致；总览见 `docs/plans/todo/platform-refactor-plan.md` |

## 已被取代 / 仅作历史的设计

这些文档保留下来只为说明「当初为什么这样定」，现行口径一律以新文档为准。
目前记录在案的是**文档内的章节级取代**（不是整份文档），所以在原文件里就地标注、未拆分移动：

| 被取代的内容 | 所在文档 | 现行出处 |
|---|---|---|
| Phase 2 配置形态（`<Common>` / `<Global>` / `<Sworn>` / `<Module>` 节点、`ActorRuntimeProfile`、permit 绑在 actor 类型上） | `archive/plans/done/actor-improvement-and-config-simplification-plan-2026-12-04.md` §3 | `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` + 随包 `actor/actor_runtime.xml` |
| 首版 RPC04 实现描述、旧 RMI/userjob 六步退出表 | `archive/plans/done/rpc04-task-contract-design-2026-11-23.md`、`docs/plans/todo/platform-refactor-plan-10-rpc.md`、`archive/module-docs/mainserver/external-dependencies.md` §2.4.3 | `docs/plans/todo/platform-refactor-plan.md` §4.1 对账 |
| DEP02 第七/八组结论 | `docs/plans/todo/platform-refactor-plan-10-rpc.md` §10.x（2026-12-01 更新块） | `archive/plans/done/dependency-consolidation-plan-2026-12-24.md` §7.1（gRPC 1.86.0 / netty 4.2.22.Final） |

## 历史资料（archive/history/）

| 文档 | 说明 |
|---|---|
| `archive/history/plan-status.md` | 规划/设计文档状态总表（本清单的原始来源）。其中被取代的章节（如 `actor-improvement…` 的 Phase 2 配置形态）保留作演化历史，现行口径以新文档为准 |
