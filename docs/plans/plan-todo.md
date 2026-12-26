# 未完成的规划与设计

> **用途**：`docs/plans/todo/` 下仍在进行、只有草案、或仍在持续维护的规划文档一览（每份文档一行）。
> **配套**：已完成项见 `docs/plans/plan-done.md`；完整状态与验收证据的原始登记表仍保留在 `docs/history/plan-status.md`。
> **收口时**：把文档从 `docs/plans/todo/` 移到 `docs/plans/done/`，并在两份清单间搬动对应行。
> **最后核对**：2026-12-26（新增 `engine-demo` 定位收敛与死示例清理规划（草案）、`engine` 热路径 GC 治理与精简规划、`actor-virtual` 精简与修正独立实施规划）；此前 2026-12-25（依赖版本收敛规划收口并移入 `plan-done.md`：阶段 A/B/A5 完成，C1 gRPC 1.86.0 / D1 POI 6.0.1 实测后升级；新增 `actor-virtual` 精简与修正设计）；此前 2026-12-24（新增依赖版本收敛与升级规划（草案）；跨服匹配 P0–P4 落地，一次性房间票据 GETDEL 防重放验收通过；新增**灰度发布总纲**统一全部口径、灰度使用范围与改造方案、客户端热更方案 A/B 对比与迁移设计、游戏内分层灰度设计、**控制面统一归属服务端灰度目标形态（M0–M3）与 A0–A6/M1/M2/M3/S1/S3 施工设计**；此前 2026-12-23：邮件真实库 DDL/迁移与并发发号验收通过、跨服匹配 P0–P3 落地；2026-12-22：收口可靠投递设计，移入 `plan-done.md`；新增外部集成测试配置与真库副作用治理计划；新增客户端资源热更设计）。

## 一览

| 文档 | 类型 | 状态 | 下一步 / 缺口 |
|---|---|---|---|
| `docs/plans/todo/platform-refactor-plan.md`（含分卷 `-08`…`-13`） | 总体任务书 | 🚧 进行中 | 主线剩 placement/排空边界、C02/S02、T07 发行目录验收、T08；RPC05 旧 RMI/userjob 接线已删除，不再按「六步退出」施工。继续计划见 `docs/plans/todo/platform-refactor-continuation_plan.md`。最近全聚合基线 26 个 reactor 成功、4207 条 / 0 失败 / 140 跳过 |
| `docs/plans/todo/login-gateway-plan.md` | 规划 | 🚧 进行中（P1–P6 已完成） | 未做：`envId`、标签/注册上限/区服上次登录标记、封号/改密事件接入、双 mainserver 与合服切换 E2E；`accountidcard.Name` 加密列类型需部署前核对 |
| `docs/plans/todo/mail-delivery-design-2026-11-27.md` | 设计 | 🚧 进行中（2026-12-13 主体编码完成；2026-12-23 真库 DDL/迁移与并发发号验收通过） | 双分片、GM HTTP→RPC→领取端到端、多节点路由、protoc 注释产物刷新；发布须先停旧 `MAX+1` 写入并执行 `db/history/2026-12-23/10-mail-seq-init.sql`（见 `docs/reference/database-schema.md` §4.6f） |
| `docs/plans/todo/room-framework-design-2026-12-17.md` | 设计 | 🚧 进行中（R0/R1 服务端完成；R2 服务端完成 2026-12-20） | R1 剩余：匹配队列、房间空闲回收、结算落库（由具体游戏注入端口）；R2 斗地主：规则层（`doudizhu`）＋房间插件（`DoudizhuHandler`/`DdzRound`/`3_*` 协议/`DoudizhuExtension`）已完成并有全链路用例 → R3 客户端 → R4 加固 |
| `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` | 规划 | 🚧 P0–P4 已落地（2026-12-24） | P0：`games/doudizhu-room` 模块已建、插件已迁、mainserver 全量绿；P1：`misc.match` 凑桌裁决 + Redis ZSET 队列已落地（RedisNode 扩展 ZSET default 方法）；P2：跨服房间承载（`DdzRoomUnit`/`RoomManager` 下沉 `misc`、三区服端到端用例）；P3：结算回源与幂等（`SettlementFact` → `SettlementPort` → 通道 B `user.settlement.apply` → 游戏服 `user_settlement` 判重入账，重投 5 次只落账一次）；P4：一次性房间票据 proto + `RoomTicketStore`（Redis `GETDEL` 防重放、四态拒绝理由），`MatchResult.linkMode` 预留且未改房间核心；剩余 P5 加固 |
| `docs/plans/todo/doudizhu-h5-plan-2026-12-17.md` | 实施计划 | 🚧 进行中（M0 规则引擎、R2 服务端插件、M2 客户端初版完成 2026-12-20） | `doudizhu` 模块（36 条）+ `mainserver` 斗地主插件（`DdzRoundTest` 10 条、`DoudizhuRoomIntegrationTest` 6 条、`DoudizhuProtoContractTest` 4 条）+ `client/`（Vue 大厅 + PixiJS 牌桌，规则/帧编解码 31 条 vitest、`vue-tsc` 严格检查、`vite build` 通过）；下一步 M3 大厅完善 → M4 加固 |
| `docs/plans/todo/h5-client-tech-stack-plan-2026-12-17.md` | 规划 | 📝 草案（选型讨论记录） | 待定：共享客户端 SDK 与渲染层选型（Phaser 3 / PixiJS / Godot 演示）的最终取舍 |
| `docs/plans/todo/risk-unified-entry-plan-2026-12-17.md` | 实施计划 | 🚧 主体完成（P0–P5 ✅ 2026-12-22；仅 P6 待排期） | 统一风控入口 + 灰度：决策面在 `gm`、画像走 Redis、快照 v2 分组多实体、执行面闭环（封禁踢人/登录准入/审核处理）、区服灰度分流（CanaryRouter + 按组快照）、GM 全链路 group 与看板按组统计均已落地。四模块（risk/loginserver/mainserver/gm）全量测试通过；剩余 P6「边缘形态与游戏网关」决策已定、实施待排期 |
| `docs/plans/todo/t07-independent-delivery-2026-12-15.md` | 核对 + 施工记录 | ✅ 本轮三项收口；最终验收待后续 | 发行目录的启动/停止/诊断验收；`mainserver` jar 若单独分发需补 `META-INF` 许可副本 |
| `docs/plans/todo/dependency-exit.md` | 进度（长期维护） | 🚧 进行中 | 只剩两条判据：`mainserver` 全量用例绿、`THIRD-PARTY-LICENSES.md` 里没有「无许可证声明」的构件。监控部署与通知渠道不归本文件（见 `deploy/monitoring/README.md`） |
| `docs/plans/todo/anti-bot-account-farming-plan.md` / `docs/plans/todo/anti-bot-implementation-checklist.md` | 方案 + 实现清单 | 🚧 进行中（登录层多项已落地） | SLG 防刷号：注册限流、设备指纹、IP 风控、人机校验（PoW）、信任分级已在 `loginserver`/`risk` 实现；行为评分、经济分析、联盟/地图关联（部分纯计算已落 `risk`）已部分落地；GM 审核台（审核队列/处置/白名单/登录拒绝/申诉）已于 2026-12-18/19 落地（`gm` + `loginserver` + `gm-web`）；决策面最小版（规则评分 → 自动入队，可冷却去重）已于 2026-12-19 落地（`gm` 的 `RiskDecisionJob`），上游信号接入（`rs:sig:*` 覆盖写 + TTL、游戏服写入、GM 按索引读回）也于同日完成；指标看板已给出确认率 / 误报率 / 申诉通过率与线索分布。剩余：设备维度的分布（单设备账号数、资源集中度） |
| `docs/plans/todo/log-system-handoff-2026-12-12.md` | 交接 | 🚧 进行中（本轮改造已交付） | `behaviorLog` 通道还没有真实写入点；文档登记见其 §7 |
| `docs/plans/todo/open-server-init-handoff-2026-12-12.md` | 交接 | 🚧 进行中（`OpenServerMain` 已改造） | 后续项：收敛 `scripts/init-local-db.ps1`、本地多服实测、按 §5 验收清单逐条勾选（`RecreateServerMain` 后来已落地，交接单的 P0 需回填） |
| `docs/plans/todo/handoff-generic-item-exchange-2026-12-12.md` | 交接 | ⏸️ 按 2026-12-22 用户范围决策暂缓 | 内部同用户兑换实现保留但不接 GM/玩法；GM 发放（在线库存、离线邮件）满足当前需求。GM 扣减/删除不做，因无法保证原子性；仅在出现明确业务需求后重新评估 |
| `docs/plans/todo/mail-delivery-broadcast_plan.md` | 实施计划 | 🚧 进行中 | 邮件链路收口：RPC 单发、全服邮件「全局模板 + 分区范围 + 玩家懒状态」、负数虚 `mailId` 协议兼容、发布窗口内停止旧写入并初始化 `user_mail_seq`。原位于 `.trae/documents/`，2026-12-18 迁入 |
| `docs/plans/todo/platform-refactor-continuation_plan.md` | 继续计划 | 🚧 进行中 | 任务书主线的后续施工顺序：placement/排空边界、C02/S02 残留清理、T07 发行目录验收、T08。原位于 `.trae/documents/`，2026-12-18 迁入 |
| `docs/plans/todo/client-asset-hot-update-plan-2026-12-22.md` | 设计 | ✅ R0–R4 已实施（2026-12-23） | H5 客户端资源热更：外壳 + 多游戏应用、清单/CAS、灰度解析链（默认跟随账号灰度组，可独立覆盖）、大厅静默更新/牌桌提示、nginx 起步可切 CDN、GM app×group 发布页。client 56 条 vitest 全绿 + vue-tsc + build 通过；gm 新增 `AssetReleaseStoreTest` 8 条、GM 全量测试通过。已接：启动崩溃自动回退、房间内提示、进程内指标。剩余：`bootstrapUpdates` 默认关闭（部署配 `VITE_ASSET_BASE_URL` 启用）、指标上报服务端 |
| `docs/plans/todo/external-integration-test-configuration-cleanup-2026-12-22.md` | 盘点 + 整治计划 | 📝 待启动 | 盘点 GM / mainserver / crossserver / loginserver 等外部 DB、Redis 测试的配置入口和写入副作用；保留默认构建安全隔离，建立显式集成测试入口与真库清理验收标准 |
| `docs/plans/todo/canary-release-master-plan-2026-12-24.md` | **总纲 / 唯一决策入口** | 📝 方案待评审 | 以「一致性边界」统一全部灰度策略：四层正交架构（客户端地基 + 游戏间 + 游戏内分层 + 服务端控制面统一归属）、策略选择器、A0–A6/S1–S5/G0–G5/M0–M3 统一路线图（含 M1/M2/M3 施工设计）、明确不做清单、标准作业流程；口径冲突时以本文件为准 |
| `docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` | 范围 + 改造方案 | 📝 方案待评审 | 灰度使用范围权威表：白名单 W1–W6、黑名单 B1–B6、条件放行 C1–C2；服务端玩法规则首选控制面统一归属的进程组灰度（M0–M3），C1 降级为备选；S0–S5 分阶段改造 |
| `docs/plans/todo/client-hot-update-ab-design-2026-12-24.md` | 设计对比 + 迁移 | 📝 待评审（未实施） | 指出 R0–R4 已落地部分「下载链路与加载链路脱节」等 D1–D8 缺陷；方案 A（Service Worker + 固定引导页，推荐起步）vs 方案 B（外壳与游戏工程拆分，多游戏目标形态），A0–A6 迁移步骤与 B 的触发条件 |
| `docs/plans/todo/in-game-canary-layering-design-2026-12-24.md` | 设计 | 📝 待评审（未实施） | 单个游戏内的细粒度灰度：分层正交分桶（每层独立 salt）+ 切片登记表（`scope` 白名单 + `prerequisite` 守卫），覆盖资源/入口/参数/风控/区服可见性；**`RULE_POOL` 前置为控制面 M2 就绪**（C1 降级为备选）；G0–G5 落地步骤 |
| `docs/plans/todo/process-group-canary-design-2026-12-24.md` | 设计 | 📝 待评审（未实施） | **控制面统一归属：服务端灰度目标形态**（M0 手工物理隔离 → M1 控制面接管 `game_unit_lease` 唯一写权 + 按单元 flush → M2 版本化路由快照 + `ZoneRoute` 扩展 + 版本门槛 → M3 `cross_shard_lease` 纳入统一编排与按组熔断）；代码核查确认三处归属来源尚未统一（跨服侧已有 `JdbcShardLeaseStore` 控制侧，游戏服单元仅手工 CLI），故定位为高成本、分阶段可回退演进 |
| `docs/plans/todo/m1-control-plane-drain-design-2026-12-24.md` | 施工设计 | 📝 待评审（未实施） | M1 详细施工：控制面最小 API（接管 `game_unit_lease` 写权 + 审计）、数据面四项改动（动态模式 fail-closed、按单元 `flush(unitId)`、`PlacementSwitchover` 收敛为紧急入口）、发布/回滚时序与确定性测试清单；核心风险是 `FlushRegistry.drainOnShutdown` 目前全局刷库 |
| `docs/plans/todo/m2-dynamic-route-snapshot-design-2026-12-24.md` | 施工设计 | 📝 待评审（未实施） | M2 详细施工：控制面版本化路由快照契约、`ZoneRoute` 向后兼容扩展（保留旧 3 参构造）、`ResourceZoneDirectory` 动态覆盖层（TTL 超期 fail-closed 不回落静态 peer）、`/zones` 展示与 `/choose` 403 `CLIENT_VERSION_TOO_OLD` 硬拦；前置 M1 与 A0–A6 的 `minClientAsset` 联动 |
| `docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md` | 施工设计 | 📝 待评审（未实施） | M3 详细施工：统一发布状态机（PREPARE→CANARY→STEP→PROMOTE→DONE / ROLLBACK）、复用既有 `JdbcShardLeaseStore` 而非重建跨服控制面、`release_group` 抓取侧标签优先（尊重 `MetricsRuntime` 只挂 `application` 的设计意图）、自动熔断闭环与 GM 发布控制面板；权限统一 `GM_OPERATOR` |
| `docs/plans/todo/a0-a6-client-loading-design-2026-12-24.md` | 施工设计 | 📝 待评审（未实施） | A0–A6 详细施工：固定引导页 + SW build 桶 + `boot.js` 接线（先启动后后台更新、按指针键分桶 `h5.boot.{key}`、超时重试与 prune）+ `rememberCanaryGroup` + GM promote 重写 `group` 与 `GM_OPERATOR` 收口 + B 类 `logical` 映射；明确 A6 前 M2 不得启用 `minClientAsset` |
| `docs/plans/todo/s1-group-observability-design-2026-12-25.md` | 施工设计 | 📝 待评审（未实施） | S1 详细施工：登录 `AuditLog` 按 `canaryGroup` 内存聚合（不新增外部依赖、不记 PII）、客户端 `metrics.ts` 上报到服务端、GM 一页汇总看板（登录/风控/资源/客户端指标 + 一键回滚），显式收口 `/api/gm/asset-release/promote` 与 rollback 接口为 `GM_OPERATOR`；S1 验收前禁止按百分比扩量 |
| `docs/plans/todo/s3-protocol-evolution-gate-design-2026-12-25.md` | 施工设计 | 📝 待评审（未实施） | S3 详细施工：在 `tools/proto-gen` 加基线字段号校验（删除/改类型/复用已发布字段号即拒绝）、号段表登记校验、PR 三步兼容证明检查单与 CI `--check` 门禁；覆盖 gRPC `.proto`，命令行与网页 `/api/check` 共用校验入口 |
| `docs/plans/todo/actor-virtual-simplification-and-cleanup-plan-2026-12-25.md` | 设计 + 实施记录 | ✅ 已实施并验证（2026-12-25） | `actor-virtual` 文档计数/节序/旧术语修正、`maxConcurrentTasks` 按「lane 窗口 / 类型 cap」拆分命名、`TypePermitReporter` 冗余未匹配 `<Type>` 周期 WARN 删除；同步 `actor-pool` 与 `windowbench`，两边 `mvn -B -o test` 全绿（217 / 227 条，parity 守卫通过） |
| `docs/plans/todo/actor-virtual-cleanup-implementation-plan-2026-12-26.md` | 独立规划（实施记录） | ✅ 已实施并验证（2026-12-25 实施，2026-12-26 成文） | 将 `actor-virtual` 精简与修正整理为独立施工规划：T1 文档计数/节序/笔误、T2 现行类注释术语、T3 删除 `TypePermitReporter` 冗余周期 WARN、T4 `maxConcurrentTasks` 按 `window`/`cap` 拆分、T5 parity 同步与全量验收； `actor-virtual` 217 / `actor-pool` 227（parity 5/5）/ `windowbench -am` 全绿 / javadoc 0 warning |
| `docs/plans/todo/engine-demo-repositioning-and-cleanup-plan-2026-12-26.md` | 规划 | 📝 待评审（未实施） | `engine-demo` 定位从「示例扩展」收敛为「裸引擎入口 + 部署自检工具箱」；P1 删 11 个零引用死示例并收窄 `module-info` 的 `exports`/`opens`，P2 统一 `README.md`/开发索引/`engine`/`windowbench` 口径，P3 全量与 `RunEngine`/`CheckPlatform`/外部压测验收；`RunEngine`、`RateLoggingMetrics`、`LoggingBindingTest`、`UserOnlineLifecycleEntry`、`CheckPlatform` 全保留，D/E 类工具迁出留 P4 评估 |
| `docs/plans/todo/engine-hot-path-gc-and-simplification-plan-2026-12-26.md` | 规划 | 📝 待评审（未实施） | `engine` 热路径每请求/每数据报分配热点（入站帧池化、`LogContext` 去分配化、异步派发包装合并、KCP 分段/AEAD 缓冲复用、压缩器 ThreadLocal 复用、响应单次分配）与死代码清理；P0 前先跑 `RunOwnEngineBaseline` 改造前基线，逐阶段用 `PARANOID` 泄漏检测与重复 ≥3 次对照验收 |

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
