# 规划与设计文档状态总览

> **用途**：一眼看出 `docs/` 下每份规划 / 设计文档的当前状态，不用逐个打开。
> **最后核对**：2026-12-13（本次确认 `actor-improvement-and-config-simplification-plan-2026-12-04.md` §6 七项全部完成：18:56 全聚合 `mvn -B test` 成功（24 个 reactor 项目、约 3814 条 0 失败、133 跳过），并更新该行；同日并行按根 POM、模块 README、登录配置与本表刷新根 `README.md`：更正 `loginserver` 命名和启动方式、模块/工具链说明、当前状态及已知边界，21 个本地 Markdown/文件链接均确认存在；仅改文档，未运行构建或测试。发现 `development-index.md` 尚未单列 `loginserver` 与独立 `crossserver`，已记入第三节。此前更新 `actor-improvement-and-config-simplification-plan-2026-12-04.md` 行：Actor 实施、模块验收、性能/内存留底已完成，§6 全聚合项因并行邮件 WIP 编译错误与双 JVM 超时未达零失败；同日早先更新 `engine-runtime-extension-split-plan-2026-12-12.md`、`cross-server-sharding-design-2026-12-07.md`、`rpc04-task-contract-design-2026-11-23.md`、`reliable-delivery-design-2026-11-24.md` 与 `login-gateway-plan.md`，进度细节以各文档自身为准）
> **维护规则**：某份文档的状态变化时（开始实施、分阶段完成、被取代、定稿），同步更新本表；
> 本表只记录「状态」，不复制设计内容。每份文档头部仍是最新出处的第一来源。
> **开发规则**：任何开发任务完成后，必须在本表登记结果（更新对应行，或新增文档行），
> 并写明完成日期与验收证据；未登记的完成不算收口。规则文件见 `.trae/rules/plan-status-registration.md`。

## 图例

| 标记 | 含义 |
|---|---|
| ✅ 已完成 | 文档声明的目标已交付并验收 |
| 🚧 进行中 | 已开始实施，尚有阶段未完成 |
| 📝 草案 | 只有规划 / 设计，尚未实施 |
| 📚 长期参考 | 不是一次性任务，持续维护的说明或规范 |
| ⛔ 已取代 | 内容被更新的文档取代，仅留作历史依据 |

## 一、规划与设计文档

| 文档 | 类型 | 状态 | 说明 / 下一步 |
|---|---|---|---|
| `platform-refactor-plan.md` | 总体任务书 | 🚧 进行中 | 主文件保留 §1–§7；§8–§13 已拆分为同名分卷（`platform-refactor-plan-08…13`，编号不变） |
| `cross-server-sharding-design-2026-12-07.md` | 架构设计 + 实施蓝图 | ✅ P1–P4 已完成（2026-12-11；本轮仅核对登记） | 设计定稿；P1–P3 已完成。P4 六项基础设施及四条核心场景的多 JVM 自动化验收已跑通并纳入回归（15 条场景用例全绿，详见 §10 P4 与 §11）；完整生产拓扑、跨机网络部署未作为本轮验收项。2026-12-13 仅按文档既有证据修正本表此前“P3/P4 未完成”的滞后状态，未复跑这些跨服用例 |
| `actor-lane-and-scope-refactor-2026-12-09.md` | 设计 | ✅ 已完成（T01–T21，2026-12-12） | 全模块实测 0 失败（actor 216/226、mainserver 1112、engine 384、crossserver 71、windowbench 333、engine-demo 17、ops 88），8 份 `*-javadoc.jar` 已生成；T21 12 条注入留档见 `platform-results/2026-12-12_actor-lane-baseline/` |
| `actor-lane-and-scope-refactor-tasks-2026-12-09.md` | 任务编排 | ✅ 已完成（T01–T21） | 头部已回写「已落地」；**逐条状态见 §1 总览表「状态」列**（T01 补记，其余已完成）。测试类 `Module*`→`Type*`（17 个文件 + pom + copilot-instructions）与生产 API 的 `Module`→`Type`（约 24 个符号，含日志标签）均已改名；`reportFlushed` 已严格化为「没记到 FLUSHED 就不交接」 |
| `actor-improvement-and-config-simplification-plan-2026-12-04.md` | 实施规划 | ✅ 已完成（§6 七项全部通过，2026-12-13） | 旧配置残留、`<Type cap>`、未匹配启动校验、windowbench 迁移均完成；actor 216/226、engine 384、windowbench 333 联合 `clean install` 成功。吞吐与 10 万空邮箱内存数据已落盘 `platform-results/2026-12-13_actor-plan-acceptance/`（内存整实例增量降 16.3%，吞吐仅记噪声内无稳定回退）。**最终全聚合**：18:56 `mvn -B test` BUILD SUCCESS，24 个 reactor 项目、约 3814 条 0 失败、133 跳过；mainserver 1140、server-rpc 254、GM 282、loginserver 84。历史双 JVM 超时作为独立稳定性风险留档，详见原规划末尾 |
| `engine-runtime-extension-split-plan-2026-12-12.md` | 重构实施规划 | ✅ 已完成（Phase A–I，2026-12-13；含真实进程关服顺序实测） | permitLog / mailbox / peer / itemStore / placement / warzone / crossGw / routerGw 均已迁入独立 Extension；生产 yaml 与两个 ops 探针顺序一致。`mainserver,ops-toolkit -am compile` 通过（Phase FGH 在并发清 `target` 的环境下用 `-Dproject.build.directory` 指到临时目录验证），placement 6 个测试类与 `ServerLauncherEngineConfigTest` 10 条通过（含完整扩展顺序、类型与 `(int)` 构造守卫）；2026-12-13 单独运行 **mainserver 全量 183 个测试类 / 1112 条，0 失败、0 错误、30 跳过，退出码 0**，双 JVM 战区用例隔离重跑 3/3 通过。**Phase I 代码收口（2026-12-13）**：`user.UserExtension` 已接替 `EngineRuntimeExtension`，生产 yaml 与两个探针均已切换，旧类保留为 `@Deprecated` 兼容壳（不得与新类同时登记），35 个 Java 文件的旧归属注释及 `runtime/package-info.java` 已清理；编译、`mainserver javadoc:javadoc` 与扩展顺序/用户运行时/生命周期定向测试通过。**2026-12-13 进程级验收**：`OwnEngineLoginProbe --flow=admin` 装载完整 10 个扩展并优雅关服，退出码 0、`SHUTDOWN_TERMINATED true`、基础设施 init/destroy 各 1，管理与 placement 命令成功、协议热更两轮 `handlers=4 failures=0`；实际 destroy 顺序与 yaml 严格逆序一致且无扩展销毁异常。Phase A–I 与部署补测全部收口 |
| `generic-item-system-2026-11-24.md` | 设计 | 🚧 进行中（**ITEM02 读侧补强、ITEM03 余额缓存整批原子已验收**；持久化修订/提交边界、重启判重窗口、ITEM04 预览/审批待做） | ITEM01 已完成；ITEM02 / 03 / 04 部分完成。已交付查询 RPC、幂等发放、GM 受理、崩溃对账、同用户兑换及内部 `user.item.exchange`（未接 GM / 具体玩法）。**2026-12-12 验收**：①读侧 `source=owner`、`online`、`userExists`、`revisionScope=cache` 已展示到 GM，前端构建与 `GmWebBundleTest` 4 条通过；②`SnapshotItemStore.applyDeltas` 将一条命令的跨类型余额变化一次发布，失败不留前项、版本不推进，物品面回归 185 条 mainserver 用例 0 失败（11 条环境跳过，`SnapshotItemStoreTest` 6 条）。**边界**：ITEM02 的跨重启持久化修订及条件读写未做；ITEM03 仅余额缓存整批原子，余额与命令/流水仍非同一持久化事务，重启判重窗口按既有裁决保留；ITEM04 预览/审批未做。D1–D5 与 2026-12-11 四项裁决详见文档 §4.3、§7 |
| `mail-delivery-design-2026-11-27.md` | 设计 | 🚧 进行中（2026-12-13 主体编码完成，真库/多 JVM 验收待补） | 已完成普通邮件持久发号 `user_mail_seq` + `ClaimCommandId`、GM `user.mail.send` RPC（不写 outbox）、全服/原始区/UNIT 模板 + 冻结区 + 玩家懒状态、停止领取、GM 页面与中英文案。GM 全量测试通过；新增 GM 5 条、RPC codec 3 条、广播/监听/协议 16 条、入站安全 2 条及存储/邮箱回归通过；`gm-web` 构建通过。**未完成**：真实 MySQL 5.7 DDL/迁移与并发发号、双分片、GM HTTP→RPC→领取端到端、多节点路由、protoc 注释产物刷新；当前 mainserver 全量编译受并行物品预览改动影响，最终需复跑。发布须先停旧 `MAX+1` 写入并初始化序号，GM/mainserver 同批发布，详见 `database-schema.md` §4.6f |
| `reliable-delivery-design-2026-11-24.md` | 设计 | 🚧 进行中 | GM 侧受理状态机已实现；游戏服侧提交边界后续更新。**2026-12-13**：负余额口径收敛为「仅追缴补偿（`RECLAIM`）允许透支」；§3.3 命令记录保留清理已交付（`Idx_Created` 索引 + `com.zyd.game.misc.item.retention.ItemCommandRetentionMain` 离线 CLI + 用例）；§3.2.4 ④ 跨进程移交补齐「交接后本地自裁」窗口（`PlacementRuntime.fenceLocally` + `DrainCoordinator` 交接后调用，`flush → markFlushed → handover → localFence` 顺序有用例钉住），并新增 `ItemReplayAcrossRestartTest` 覆盖「重启后重放/冲突/上限」三例。mainserver 全量 1111 条 0 失败（29 跳过）；真库重启用例缺省跳过（`platform_test_item_restart`） |
| `rpc04-task-contract-design-2026-11-23.md` | 设计 + 施工计划 | ✅ 施工项已全部完成（2026-12-13）；最后一项改动待上游可编译后补跑全量 | 2026-11-23/24 已落地契约、入站、出站、GM 接线与路由。**2026-12-13**：①按代码核对，§1–§8 的过期表述已就地修正，新增 **§9 后续规划**；②**进程内整理完成**：`UserService.runIfOnline*` 由 7 个 public 方法收敛为 2 个，删除 `LocalUserJob` / `LocalUserJob4User` / `SimpleCannotDropLocalUserJob`，`UserSerialDispatch` 新增 `postIfStillOnline`；`UserSerialDispatchTest` 4→8 条，mainserver 全量 **1116 条 0 失败、0 错误、30 跳过**，1:1 注入只红 1 条（见文档 §9.3 的 P1）；③**去重表绑定请求内容完成**：`RequestIdDedup.begin(requestId, 内容指纹)`，同键不同内容回 `REQUEST_ID_CONFLICT`（不执行、不重放），新增淘汰计数；线格式不变；`RequestIdDedupTest` 9→14 条、`PeerKickOutOperationTest` 7→8 条，`server-rpc` 全量 251 条、`mainserver` 全量 1117 条均 0 失败，1:1 注入只红 2 条（见文档 §8.7）。④**未启用代码已删除**（`createJobContextForTotalOnlineSecond` / `UserOnlineSecondChangeEvent` / `runIfOnline(Long, Consumer)` / `UserOfflineException`）；⑤**通用按用户调用完成**（见文档 §8.8）：`UserCallDispatcher.call(userId, UserCall)`，业务实现 `UserCall` 即可加按用户操作，`kickOut` 改为它的一个用法；`UserCallDispatcherTest` 10→15 条，1:1 注入红 3 条；mainserver 全量 1122 条中仅 `StorageModeCoverageTest` 1 条失败（比对 `db/schema` 与 `misc` 写模式登记，由同时段别处正在进行的邮件相关改动引起，与本文档的改动无关）。⑥**口令校验收敛完成**（见文档 §8.9）：新增 `peer.TokenGuard`，7 个入站操作里重复的口令包装改为调用它，规则不变；新增 `TokenGuardTest` 5 条。⑦`mainserver/docs/external-dependencies.md` §2.4.3 六步表上方已加逐条状态（第 1、2、4、5、6 步已完成，第 3 步已失效）。⑧跨服（按战区）方向已对账：另有独立的一套网关与路由，游戏服业务代码里尚无调用方，本文档在该方向无待施工项。**最近一次全量（2026-12-13）**：mainserver 1132 条，0 失败、0 错误、30 跳过（用 `-pl mainserver -am` 从源码构建；此前失败的 `StorageModeCoverageTest` 已通过）。⑨**补登记与收尾完成**：9 个互调操作的可否重试 / 成功时点 / 去重 / 持久化已逐个读处理器后登记，载荷版本与调用顺序也已登记（见文档 §9.2，任务书 §12.1 的七项登记齐）；配置刷新广播的口令校验并入 `TokenGuard.require`，`PeerReloadOperationTest` 新增 2 条；`external-dependencies.md` 的换行符由只有回车符统一为回车换行。**⑩最后一项（P2-3）完成**：新增 `PeerOperations.registerAll`（整组检查后再登记，重名时一个都不登记），`PeerKickOutOperation` 改为使用它；`PeerOperationsTest` 新增 4 条，1:1 注入只红 1 条。**这一步之后没有全量结果**：上游 `misc` 模块因同时进行的邮件广播改动编译不过（`JdbcMailBroadcastStore`），改为单独编译改动的 3 个文件并单独运行 6 个相关用例类（69 条通过）；待上游恢复后用 `-pl mainserver -am` 重跑全量。`user.mail.deliver` 目前不校验口令（跨服设计里通道 A 未要求口令），已登记在 `cross-server-sharding-design-2026-12-07.md`，不属于本文档的施工项 |
| `zone-model-and-rpc-design-2026-10-30.md` | 设计 | 📚 参考（节点目录统一读模型与地址一致性检查已完成，2026-12-13） | M01 + W01 + RPC01 的设计交付物，含「建议 / 待确认」项。**2026-12-13 落地**：`misc.node` 统一节点读模型（`NodeRole` / `NodeStatus` / `NodeRegistration` / `NodeRegistrySnapshot` / `NodeDirectoryConflict`，含 `crossCheck`），游戏服与跨服适配器 `NodeRegistrations` / `PlacementNodeRegistrations`；跨服 `CrossShardCoordinator.bootstrap` 在注册前比对配置地址与控制面登记地址，不一致记 `crossserver.node.address.conflict` 并拒绝启动（`crossserver` 全量 79 条 0 失败）；游戏服 `CrossServerRouterGateway` 每次刷新后比对 `nodeconfig` 与跨服目录，冲突记 `crossserver.router.node_address_conflict`（该测试类 9 条通过，用局部编译 + JUnit 直跑验证）。**未做**：mainserver 全量回归待其恢复可编译后补跑（当前被并行的物品/邮件 WIP 编译错误挡住） |
| `dbconnector-exit-plan.md` | 施工计划 | ✅ 已完成（S1–S5，2026-11-19） | `dbconnector` 已完全退出（含 test 作用域）：主源码零引用、`dependency:tree` 无该构件、三条 parity 改成 golden 向量（§15）；端到端 `LAUNCHER_OK`（§14）。进度总表仍以 `dependency-exit.md` 为准。**2026-12-13 补强**：资源库有 `connPool/connPoolProperties=connPool` 这一行时进程曾在 `ZoneService.init` 建池处启动失败（该键与池参数落在同一段，被 `HikariPools` 当成拼写错误）。现由 `ResourceDbConfigLoader` 读配置时取走 `connPoolClassName` / `connPoolProperties`，`HikariPools` 不再有白名单；新增不连库的 `ResourceDbConfigLoaderRowsTest`（3 条，覆盖「配置行 → 配置树 → 建池」），`92-resource.local-overlay.sql` 补上 `connPoolProperties` 行，`resource-db.tsv` 池属性同步去掉 `connPoolClassName=own`（手工改，未连真实资源库重新生成）。`HikariPoolsTest` 11 条、`mainserver` 定向 4 个测试类 13 条（跳过 1 条）均 0 失败；去掉加载器的剥离后 `ResourceDbConfigLoaderRowsTest` 2 条转红。**未验证**：真实资源库对照用例与真实进程启动 |
| `dependency-exit.md` | 进度 | 🚧 进行中 | **外部依赖退出的当前状态唯一出处**（2026-11-18 起）；`com.legacy.*` 已归零，§6 热更三阶段（刷新 → 踢人 → 客户端握手 / 跨进程广播 / 失败计数接指标）全部收口（§6.8，2026-12-12）；仍未做的是外部指标后端（现为进程内聚合 + GM `print_info`） |
| `login-gateway-plan.md` | 规划 | 🚧 进行中（P6 已完成，后续项未做） | 2026-12-13 完成安全与契约闭环：选服改用 `loginTicket`、实名改用一次性 `idCardTicket`，RPC v2 返回实名状态/created/有效区服与地址，修复合服响应、原子会话轮换、在线管理员踢人撤销与账号/角色主体行恢复；收尾补齐流式重复 JSON 字段拒绝、实名长度校验，并避免归属迁移排空误撤 token。隔离 Docker + 真实 Redis/MySQL + mainserver 跑通 HTTP→`0_1`、合服 17→18、普通重连/轮换/管理员踢人、实名和真实资源库只读用例；最终网关 77 条（75 通过、2 跳过），mainserver 全量 1085 条（1056 通过、29 跳过、0 失败）。管理员离线会话撤销已补代码与定向测试（真实 GM→Redis E2E 未跑）；跨节点选服已按 `zoneUnit→PeerHostPort`、静态 `zones[].peer` 与合服单元链实现，真实 SQL/环回 gRPC 通过，真实双 mainserver E2E 与租约动态 owner 未验收；最新网关 84 条（81 通过、3 跳过）。仍未做：`envId`、标签/注册上限/上次登录、按账号角色列表、封号/改密事件接入；迁移双节点重连未实测；`accountidcard.Name` 的加密列类型需部署前核对（详见文档顶部风险） |
| `payment-callback-plan.md` | 规划 | 📝 草案 | 未实施；下一步 P0（冻结订单状态机与 `user.pay.deliver` 契约） |
| `baseline-2026-10-28-T00.md` | 基线记录 | ✅ 已完成（T00） | 编译与单测有证据；集成 / 进程启动 / 业务闭环未验证 |
| `classification-and-dependencies-2026-10-30.md` | 盘点 | ✅ 已完成（C01 + S01 + DEP01） | 只做盘点与结论，不改代码 |

## 二、长期参考文档（非一次性任务）

| 文档 | 用途 |
|---|---|
| `../README.md` | 根项目门面：定位、能力与模块总览、快速开始、文档入口、许可；2026-12-13 已按当前 POM/配置和本表刷新，未运行构建或测试 |
| `user-guide.md` | 使用手册：跑起来、接客户端、改配置、排障、压测 |
| `development-index.md` | 开发索引：改什么 → 读哪里 |
| `database-schema.md` | 数据库结构索引与初始化流程（建表 SQL 在 `db/schema/`） |
| `config-strategy.md` | 内容表 / 运营参数 / 常量的配置方案 |
| `storage-modes.md` | 三种写模式与落库顺序的不变量 |
| `dependency-exit.md` | 兼作长期进度表（见上） |

## 三、已知的文档不一致（待处理）

1. `actor-improvement-and-config-simplification-plan-2026-12-04.md` 的 Phase 2 配置形态章节仅作历史记录；
   现行配置以其顶部警告指向的 lane/type 文档与随包 XML 为准（2026-12-13 已补收尾记录）。
2. `generic-item-system-2026-11-24.md` 与 `reliable-delivery-design-2026-11-24.md` 的写路径
   描述已被 2026-12-03 的修订覆盖，阅读时以各自开头的横幅与 `storage-modes.md` 为准。
3. `development-index.md` 的模块清单尚未单列 `loginserver`，也未把独立 `crossserver` 与
   `server-rpc` 分开说明；2026-12-13 更新根 README 时发现，本轮未扩大范围改写该文档。
   根 README 与 `login-gateway-plan.md`、`crossserver/README.md` 可作为当前入口。