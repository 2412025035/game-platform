# 未完成的规划与设计

> **用途**：`docs/plans/todo/` 下仍在进行、只有草案、或仍在持续维护的规划文档一览（每份文档一行）。
> **配套**：已完成项见 `docs/plans/plan-done.md`；完整状态与验收证据的原始登记表仍保留在 `docs/history/plan-status.md`。
> **收口时**：把文档从 `docs/plans/todo/` 移到 `docs/plans/done/`，并在两份清单间搬动对应行。
> **最后核对**：2026-12-27（新增并评审确认 `failure-recovery-mode-design-2026-12-27.md`（P1 待实施；§9 七项定稿：模块优先回切、`HELD` 快速拒绝、方案 A 监督器+保留 B 接口、四层作用域、加速接管安全优先默认关、先角色+审计后接 M3 审批）；8 份待评审文档已评审确认并同步优先级：S3 提前至 P1，M2 为首个实施项，M3/游戏内分层/engine 热路径按推荐口径推进；将已完成文档移入 `docs/plans/done/`：`m1-control-plane-drain-design-2026-12-24.md`、`s1-group-observability-design-2026-12-25.md`、`a0-a6-client-loading-design-2026-12-24.md`、`client-asset-hot-update-plan-2026-12-22.md`，遗留项并入 M2/M3 行；同步按优先级重排任务一览：P0/P1/P2/P3，去除重复行，补 `room-framework-design` 行，纳入 `room-refactor-plan` §2.2/§2.2.1）；此前 2026-12-26（收口外部依赖退出进度总表 `dependency-exit.md` 并移入 `plan-done.md`：`com.legacy.*` 运行期依赖 0 条、`mainserver` 全量 1400 用例 / 0 失败 / 0 错误 / 37 跳过、许可清单无「无许可证声明」构件；收口通用物品兑换交接单并移入 `plan-done.md`：按 2026-12-22 用户范围裁决关闭，内部兑换保留但不接 GM/玩法调用方；收口 `engine-demo` 定位收敛与死示例清理规划并移入 `plan-done.md`；收口 T07/DEP03 独立交付与最终发行验收并移入 `plan-done.md`；**跨服匹配规划代码审计并回写**：P1/P2 底座代码已落但生产闭环未接线，P4 票据未接调用方，规划新增
> §8 审计证据与 §9 施工拆分；房间框架 R1 剩余项收口 + R4 指标接入（`RoomMetrics`/`MicrometerRoomMetrics`、`emptyReclaim`
> 空闲回收、托管座位局末释放、离线宽限独立槽位）；收口登录网关主规划、包体/环境设计、注册上限设计与剩余待办清单并移入
> `plan-done.md`
> ；收口邮件投递设计与实施计划并移入 `plan-done.md`：多节点转发、真实库双节点转发补强、测试 GAP-1..6 补齐与真库全集 181
> 条复跑；新增
> ；收口 `actor-virtual` 精简与修正设计及其独立实施规划并移入 `plan-done.md`：计数/节序/旧术语修正、`TypePermitReporter`
> 冗余周期 WARN 删除、`maxConcurrentTasks` 按 `window`/`cap` 拆分，217 / 227 条与 parity 守卫全绿；
> 新增 `engine` 热路径 GC 治理与精简规划）；此前
> 2026-12-25（依赖版本收敛规划收口并移入 `plan-done.md`：阶段 A/B/A5 完成，C1 gRPC 1.86.0 / D1 POI 6.0.1 实测后升级；新增
> `actor-virtual` 精简与修正设计）；此前 2026-12-24（新增依赖版本收敛与升级规划（草案）；跨服匹配 P0–P4 落地，一次性房间票据
> GETDEL 防重放验收通过；新增**灰度发布总纲**统一全部口径、灰度使用范围与改造方案、客户端热更方案 A/B 对比与迁移设计、游戏内分层灰度设计、
> **控制面统一归属服务端灰度目标形态（M0–M3）与 A0–A6/M1/M2/M3/S1/S3 施工设计**；此前 2026-12-23：邮件真实库
> DDL/迁移与并发发号验收通过、跨服匹配 P0–P3 落地；2026-12-22：收口可靠投递设计，移入 `plan-done.md`
> ；新增外部集成测试配置与真库副作用治理计划；新增客户端资源热更设计）。

## 一览（按优先级排序，2026-12-27）

> **施工顺序结论**：先做 **P0 当前主线**（通用房间改造 → 跨服匹配收尾），其 P2/P4 会一并清掉 `room.command` 透传、
> 线程模型（gRPC 虚拟线程执行器）与 `purpose` 中性化；**P1** 是灰度/控制面与平台主线；**P2** 按前置满足后排期；
> **P3** 为触发项/交接收尾。已完成并验收的文档已移入 `docs/plans/done/`（登记见 `plan-done.md`）；
> 原 M1/S1/A0–A6/资源热更的少量遗留项已并入 M2/M3 行继续跟踪。

| 优先级 | 文档 | 类型 | 状态 | 下一步 / 缺口 |
|---|---|---|---|---|
| **P0** | `docs/plans/todo/room-refactor-plan-2026-12-27.md` | 改造总方案 | 📝 待实施（2026-12-27 成稿） | 通用房间去斗地主化 / RoomType 驱动 / 语义化 RPC / `RoomExecutor` future 化 / 线程模型（§2.2 虚拟线程 × CompletableFuture、§2.2.1 gRPC 阻塞治理）；施工顺序 P1 常量化+FQN+`MessageBytes` → P2 future 化+并发建房+`RpcServer` 虚拟线程执行器+平台线程等待清理 → P3 去斗地主化+匹配拆 `module.match` → P4 跨服 `RoomUnit`/`MatchUnit`+语义化 `room.leave/ready/nextRound/gameCommand` → P5 斗地主插件归位+合并 `games/doudizhu` → P6 清理；不做兼容垫片 |
| **P0** | `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` | 规划 | 🚧 进行中（A2–A4、A5-L、A6-1/2/4、A6-3a 已落地 2026-12-27） | 剩余：A6-3b 强制解散（待产品语义）、路径 B 网关/票据签名、三游戏服+控制面+Redis 真多进程联调；**已知技术债 §12.8** 由 `room-refactor-plan` 的 P3/P4 一并解决（`room.command` 透传、purpose 中性化、`RoomExecutor`/`DdzRoomUnit` 拆分、`doudizhu` 模块合并）；压测/混沌报告见 `docs/reports/cross-match-load-2026-12-27.md`、`cross-node-chaos-2026-12-27.md` |
| **P0** | `docs/plans/todo/room-framework-design-2026-12-17.md` | 设计基准 | 🚧 R0–R3 已落地，R4 指标收尾（2026-12-27 复核修正） | 作为房间框架设计基准，不再单独立项施工：后续改造按 `room-refactor-plan-2026-12-27.md` 推进；剩余指标随改造收尾后可移入 `plan-done.md` |
| **P1** | `docs/plans/todo/m2-dynamic-route-snapshot-design-2026-12-24.md` | 施工设计 | ✅ 已评审确认（2026-12-27）；待实施（P1） | 控制面版本化路由快照、`ZoneRoute` 向后兼容扩展、动态目录覆盖层（TTL 超期 fail-closed）、`/zones` 展示与 `/choose` 403 硬拦；**M1 已落地，是游戏内灰度/组灰度前置**；与 A0–A6 `minClientAsset` 联动；承接已移入 done 的 A0–A6/资源热更遗留：启用 `minClientAsset`、部署侧引导层 `no-cache` 头 |
| **P1** | `docs/plans/todo/s3-protocol-evolution-gate-design-2026-12-25.md` | 施工设计 | ✅ 已评审确认（2026-12-27）；待实施（低成本，建议与 M2 并行早做） | `tools/proto-gen` 加基线字段号校验（删除/改类型/复用已发布号即拒绝）、号段表登记校验、PR 三步兼容证明、CI `--check` 门禁 |
| **P1** | `docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md` | 施工设计 | ✅ 已评审确认（2026-12-27）；🟡 部分实施（2026-12-27：§4.2 `release_group`、§3 发布状态机 GM 侧已落） | 剩余：M2 路由快照与 M1 控制面编排对接、§4.3 自动熔断、§4.4 GM 发布面板页面、P99 直方图桶、控制面表入库、看板一键回滚接入；承接原 M1 遗留（控制面 API 鉴权、强切审批流）与原 S1 遗留（M1 自动熔断 §4.3） |
| **P1** | `docs/plans/todo/failure-recovery-mode-design-2026-12-27.md` | 设计 | ✅ 已评审确认（2026-12-27）；待实施（未改代码） | 故障恢复模式控制（ownership/process/failback 三轴 + `HOLD` 不接管不重启 + **`HELD` 快速拒绝**）、**自动切回**（稳定窗口/冷却/优雅 DRAIN/反抖动，**排空与能否强切以模块自身需求为先** §1.1.1）、**进程自动恢复**（方案 A：systemd/k8s/Windows 模板；保留方案 B `process-recovery-agent` 接口；退避、crash-loop 隔离、重启对账）、策略四层作用域（不加 nodePool/releaseGroup）、角色+reason+confirm+审计（后续接 M3 审批）；`PROCESS_EXIT` 加速接管默认关、安全优先（§4.2：L1–L6 双主防线 + G1–G8 准入门槛）；R1 策略底座+SHARD 模式+HELD 快速拒绝 → R2 UNIT 自动接管（补 M3 缺口）→ R3 进程恢复 → R4 自动回切 → R5 混沌演练 |
| **P1** | `docs/plans/todo/canary-release-master-plan-2026-12-24.md` | 总纲 / 唯一决策入口 | ✅ 已评审确认（2026-12-27） | 评审锁定口径：四层正交架构、策略选择器、A0–A6/S1–S5/G0–G5/M0–M3 统一路线图；口径冲突以本文件为准 |
| **P1** | `docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` | 范围 + 改造方案 | ✅ 已评审确认（2026-12-27） | 白名单 W1–W6 / 黑名单 B1–B6 / 条件白名单 C1–C2 评审；服务端玩法规则以控制面统一归属（M0–M3）为首选，C1 降级为备选 |
| **P1** | `docs/plans/todo/process-group-canary-design-2026-12-24.md` | 设计 | ✅ 已评审确认（2026-12-27）；未实施（M1 已落地，M2/M3 待做） | 控制面统一归属目标形态 M0–M3；M1 已落地，M2/M3 随 P1 两项推进；解决 `game_unit_lease` / `cross_shard_lease` / 静态目录三处归属不统一 |
| **P1** | `docs/plans/todo/platform-refactor-plan.md`（含分卷 `-08`…`-13`） | 总体任务书 | 🚧 进行中 | 主线剩 placement/排空边界、C02/S02、T08；RPC05 旧 RMI/userjob 接线已删；基线 26 个 reactor、4207 条 / 0 失败 / 140 跳过 |
| **P1** | `docs/plans/todo/platform-refactor-continuation_plan.md` | 继续计划 | 🚧 进行中 | 任务书后续施工顺序：placement/排空边界、C02/S02 残留清理、T08（T07 已收口） |
| **P2** | `docs/plans/todo/engine-hot-path-gc-and-simplification-plan-2026-12-26.md` | 规划 | ✅ 已评审确认（2026-12-27）；待实施（先采基线，P0→P1→P2） | 先跑 `RunOwnEngineBaseline` 采改造前基线，再按阶段做入站帧池化、`LogContext` 去分配、异步派发包装合并、KCP/AEAD 缓冲复用、压缩器 ThreadLocal 复用、响应单次分配与死代码清理；`PARANOID` 泄漏检测 + 重复 ≥3 次对照验收 |
| **P2** | `docs/plans/todo/in-game-canary-layering-design-2026-12-24.md` | 设计 | ✅ 已评审确认（2026-12-27）；未实施（G0–G4 可启动，G5 等 M2） | 单个游戏内分层正交灰度（每层独立 salt + 切片登记表 + `prerequisite` 守卫），覆盖资源/入口/参数/风控/区服可见性；`RULE_POOL` 等 M2 就绪后按 G0–G5 实施 |
| **P2** | `docs/plans/todo/doudizhu-h5-plan-2026-12-17.md` | 实施计划 | 🚧 进行中（M0 规则、R2 服务端插件、M2 客户端初版完成） | 下一步 M3 大厅完善 → M4 加固；与 `room-refactor-plan` P5（斗地主插件归位 `games/doudizhu-room`、合并纯规则模块）同步推进 |
| **P2** | `docs/plans/todo/risk-unified-entry-plan-2026-12-17.md` | 实施计划 | 🚧 主体完成（P0–P5 ✅ 2026-12-22） | 仅剩 P6「边缘形态与游戏网关」（决策已定，实施待排期） |
| **P2** | `docs/plans/todo/anti-bot-account-farming-plan.md` / `docs/plans/todo/anti-bot-implementation-checklist.md` | 方案 + 实现清单 | 🚧 进行中（登录层多项已落地） | 剩余：设备维度分布（单设备账号数、资源集中度）、行为评分/经济分析/联盟地图关联的部分未落项 |
| **P2** | `docs/plans/todo/external-integration-test-configuration-cleanup-2026-12-22.md` | 盘点 + 整治计划 | 📝 待启动 | 盘点 GM/mainserver/crossserver/loginserver 外部 DB/Redis 测试配置入口与写入副作用；保留默认构建隔离，建立显式集成测试入口与真库清理验收标准 |
| **P3** | `docs/plans/todo/client-hot-update-ab-design-2026-12-24.md` | 设计对比 + 迁移 | 🚧 方案 A 已实施；方案 B 未启动 | 方案 B（外壳与游戏工程拆分）为触发项，按文档触发条件启动；当前方案 A 已覆盖 R0–R4 + A0–A6 |
| **P3** | `docs/plans/todo/h5-client-tech-stack-plan-2026-12-17.md` | 规划 | 📝 草案（选型讨论记录） | 待定：共享客户端 SDK 与渲染层选型（Phaser 3 / PixiJS / Godot 演示）最终取舍；现状已按 Vue + PixiJS 落地，必要时收口 |
| **P3** | `docs/plans/todo/log-system-handoff-2026-12-12.md` | 交接 | 🚧 进行中（本轮改造已交付） | `behaviorLog` 通道仍无真实写入点（§7） |
| **P3** | `docs/plans/todo/open-server-init-handoff-2026-12-12.md` | 交接 | 🚧 进行中（`OpenServerMain` 已改造） | 收敛 `scripts/init-local-db.ps1`、本地多服实测、按 §5 验收清单逐条勾选；回填 `RecreateServerMain` 的 P0 |

## 已被取代 / 仅作历史的设计

这些文档保留下来只为说明「当初为什么这样定」，现行口径一律以新文档为准。
目前记录在案的是**文档内的章节级取代**（不是整份文档），所以在原文件里就地标注、未拆分移动：

| 被取代的内容                                                                                                               | 所在文档                                                                                                                                                          | 现行出处                                                                                       |
|----------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------|
| Phase 2 配置形态（`<Common>` / `<Global>` / `<Sworn>` / `<Module>` 节点、`ActorRuntimeProfile`、permit 绑在 actor 类型上） | `docs/plans/done/actor-improvement-and-config-simplification-plan-2026-12-04.md` §3                                                                               | `docs/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` + 随包 `actor/actor_runtime.xml` |
| 首版 RPC04 实现描述、旧 RMI/userjob 六步退出表                                                                             | `docs/plans/done/rpc04-task-contract-design-2026-11-23.md`、`docs/plans/todo/platform-refactor-plan-10-rpc.md`、`mainserver/docs/external-dependencies.md` §2.4.3 | `docs/plans/todo/platform-refactor-plan.md` §4.1 对账                                          |
| DEP02 第七/八组结论                                                                                                        | `docs/plans/todo/platform-refactor-plan-11-dependency-upgrade.md`                                                                                                 | 文档内 2026-12-01 更新块                                                                       |

## 历史资料（docs/history/）

| 文档                          | 说明                                                                                                                                           |
|-------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------|
| `docs/history/plan-status.md` | 规划/设计文档状态总表（本清单的原始来源）。其中被取代的章节（如 `actor-improvement…` 的 Phase 2 配置形态）保留作演化历史，现行口径以新文档为准 |
