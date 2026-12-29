# 已完成规划的历史验收证据（2026-12-29 索引瘦身迁出）

> 来源：`archive/plans/plan-done.md` 原「结果与验收证据（摘要）」列（39 条，覆盖 40 份文档，约 37.9 KB）。
> 2026-12-29 按 `docs/rules.md` §4 把详细证据从索引迁出，索引仅保留「文档 | 类型 | 完成日期 | 证据入口」。
> 本文件是只读历史证据汇册；后续新收口任务按 `docs/current/verification.md` §4 把证据写入对应 done 文档或 `archive/reports/`，不再追加到本文件。

## `archive/plans/done/room-refactor-plan-2026-12-27.md`

- 类型：规划 + 实施
- 完成日期：2026-12-28
- 证据摘要：通用房间框架 P1–P6 全部落地：`RoomUnit/MatchUnit` 通用化并中性化为 `room`/`match` purpose；`GamePlugin` SPI 由 `GamePlugins` 装配且 `RoomManager.register` 原子校验；匹配按 `RoomType.maxSeats()`；`room.command` 删除并切换语义化 `room.leave/ready/nextRound/gameCommand`（请求带 `leaseEpoch`）+ `RoomEnter` 请求版本 3；`DoudizhuCommandService`/`RoomGameCommandService`/`RoomCrossClient` 收敛调用；`games/doudizhu` 并入 `games/doudizhu-room` 并删除；P2 补齐虚拟线程并发阻塞/JFR 无钉住、per-channel 信号量预算、有界 Actor 等待与调度器关闭策略。验收：受影响模块全量回归 3422 条 / 0 错误 / 105 跳过，唯一失败为既有 HEAD 基线 `SourceHygieneTest`（本轮未改的 `engine-api` 3 处 `synchronized`），其余全绿（`mainserver` 1423 条、`crossserver` 168 条、`doudizhu-room` 46 条）；真 Redis `CrossMatchLoadTest` 2/2（999/1000 人各 333 桌、零重复）；真 MySQL/Redis `CrossServerNodeChaosTest` 2/2（`room`/`match` 切主接管）

## `archive/plans/done/engine-hot-path-gc-and-simplification-plan-2026-12-26.md`

- 类型：规划 + 实施
- 完成日期：2026-12-27
- 证据摘要：P0 热路径去分配：入站池化帧缓冲与 `arrayOffset()`、LogContext `Context` 值对象与可选 trace、异步派发包装合并、KCP 侵入式 `SegList` 与 AEAD nonce 复用；P1 压缩器 ThreadLocal + 关闭钩子、`Response.getData` 单次分配、空闲扫描策略复用；P2 D1–D8 死代码/悬空配置清理、D5 冻结决策、D6 PB 心跳 clear 修复与回归用例、D7 A/B 开关移除。验收：`mvn -B -o -pl engine-api,engine,windowbench test -DargLine=-Dio.netty.leakDetection.level=paranoid` 26+384+333 用例 0 失败 / 0 错误 / 0 LEAK；`mvn -B -o -pl engine-api,engine javadoc:jar` 0 warning；吞吐对照 TCP 20 787→26 003/24 280、KCP 9 430→11 289、压缩 18 938→22 551 req/s，0 GC pause

## `archive/plans/done/dependency-exit.md`

- 类型：进度（长期维护，已收口归档）
- 完成日期：2026-12-26
- 证据摘要：外部依赖全部退出：`com.legacy.*` 14 → 0（2026-11-19，自有 `base-util` / `data-support` / `protobuf-support` / `misc` 顶替）；热更重新设计三阶段（配置刷新 + 踢人 + 客户端握手/跨进程广播）、配置刷新失败计数接指标（§6.5–§6.8）与 Prometheus 出口均已交付（监控部署/看板/告警归 `deploy/monitoring/README.md`）。收口判据实测：`mvn -B -o -pl mainserver dependency:list -DincludeScope=runtime` 无 `com.legacy` 条目；`mainserver` 全量 **1400 用例 / 0 失败 / 0 错误 / 37 跳过**（原红的 `PackageInfoCoverageTest` 已补齐 `user.account` 的 `package-info`，2/0/0/0）；`THIRD-PARTY-LICENSES.md` 运行期闭包 118 个构件全部有声明许可、无「无许可证声明」条目（`mariadb-java-client` 的 LGPL-2.1-or-later 法务确认属发布前事项，见 T07 文档）。证据 `platform-results/2026-12-26_dependency-exit-closure/`

## `archive/plans/done/t07-independent-delivery-2026-12-15.md`

- 类型：核对 + 施工记录
- 完成日期：2026-12-26
- 证据摘要：T07/DEP03 独立交付收口：2026-12-15 独立构建、JPMS split package 与 119 构件许可清单已收；2026-12-26 新增 `mainserver` `dist` assembly 与 jar 内 `META-INF` 许可副本，全聚合 `mvn -B -DskipTests package`（29 个 reactor）BUILD SUCCESS；从 `mainserver-1.0.0-dist.zip`（SHA-256 `4150C43E…E11F65`）解压目录实测启动五判据、`0_0` 登录、`print_info`、受控关服与逆序回收，以及缺驱动/错误数据库/端口占用三类失败均退出码 1 且无残留进程；修正 `RoomExtension` 与 `PeerExtension` 顺序、启动失败退出码与 javadoc 构建阻塞。证据 `platform-results/2026-12-26_t07-release-acceptance/`。全工程运行期日志已异步化（Boot 三模块排除 logback 改 Log4j2 + Disruptor 4.0.0；`mainserver` / `engine-demo` / `ops-toolkit` 加 `AsyncLoggerContextSelector` + Disruptor；`windowbench` 既有 AsyncAppender）；MariaDB 驱动 LGPL-2.1-or-later 开发侧合规已补齐（`LGPL-2.1.txt`、`THIRD-PARTY-SOURCES.md`、3.5.11 源码包随发行包与 jar `META-INF/` 附带，最终法务签认按发布流程），`jakarta.annotation-api` 按 EPL-2.0 随包附带 `EPL-2.0.txt`，许可清单 118 构件

## `archive/plans/done/engine-demo-repositioning-and-cleanup-plan-2026-12-26.md`

- 类型：规划 + 实施
- 完成日期：2026-12-26
- 证据摘要：P1 删除 11 个零引用死示例文件与 4 条 exports/2 条 opens，`engine-demo` 收敛为「裸引擎入口 + 部署自检工具箱」，`module-info`/`package-info`/`engine-demo/pom.xml` 描述同步；P2 统一 `README.md`、`docs/reference/development-index.md`（新增「看什么去哪看」对照表）、`engine/docs/` 与 `actor-virtual`/`actor-pool` 接线示例口径，保留 `RunEngine`、`RateLoggingMetrics`、`LoggingBindingTest`、`UserOnlineLifecycleEntry`、`CheckPlatform` 与 `[RunEngine] READY` 契约。验收：`mvn -B -o -pl engine-demo -am test` 17/17 与 `PackageStructureTest` 6/6 全绿；`jdeps` 依赖清单不变；`RunEngine --metrics --seconds=3` 输出 READY/RateLoggingMetrics/终止 true；`CheckPlatform` Windows 退出码 0；`windowbench --engine=external --mode=pingpong --transport=tcp --conns=2 --duration=3` 失败=0（11380 往返/秒，按口径仅证明通路）；全聚合 29 模块 BUILD SUCCESS（`-Dmaven.test.failure.ignore=true` 收集全量）：仅 2 条既有基线用例失败并在干净 HEAD 复跑证实同样失败、与本次改动无关（`actor-pool/ActorStatefulTest.shouldSerializeStateMutationWithoutBusinessLocks` 与 `gm-web/GmWebBundleTest.源码哈希与构建时一致`）；其余 0 失败。P4 `client/*` 与 `CommentStyleReport` 迁移留独立评估

## `archive/plans/done/dependency-consolidation-plan-2026-12-24.md`

- 类型：规划 + 实施
- 完成日期：2026-12-25
- 证据摘要：阶段 A：全仓统一 Jedis 8.0.2 / HikariCP 7.1.0，删除 `checker-qual` 死配置，许可清单 119 构件（Apache-2.0 104、MIT 5）；HikariCP 7 `setDriverClassName` 行为变化已适配测试并记录。阶段 B：`client` vite 8.4.6 / vue-tsc 3.4.4；gm-web/config-export 统一 Vite 8.4.6 + plugin-vue 6.1.2 并重建 `dist`/`studio`（同步 `i18n.js`，两处 audit 0）。A5：新增 `DependencyVersionAlignmentTest`（2/2，含 gRPC / Boot 版本对齐）。C1/D1：gRPC 1.84.1 → 1.86.0（三个 Boot 模块用 `grpc-java.version=1.86.0` 覆盖 Boot BOM 的 1.84.1），Gson 统一到 2.15.0、error_prone_annotations 统一到 2.52.0；POI 5.4.1 → 6.0.1 + commons-io 2.22.0，`ParamSnapshotMain` 用 `setUseCachedValuesForFormulaCells(false)` 保持公式文本行为并新增公式回归用例（config-export 50 条）。验证：全聚合 `mvn -B -o test` 29 模块 BUILD SUCCESS（ParamSnapshotMainTest 6/6、GmWebBundleTest 4/4、StudioBundleTest 4/4、DependencyVersionAlignmentTest 2/2）；`mvn -B install -DskipTests` 成功；目标版本 OSV 0；证据 `platform-results/2026-12-25_dependency-consolidation/`（`A/`、`B/`、`A5/`、`C-D/`）

## `archive/plans/done/cross-server-sharding-design-2026-12-07.md`

- 类型：架构设计 + 实施蓝图
- 完成日期：2026-12-11（P1–P4）
- 证据摘要：独立跨服服务器与两层自动分片：P1–P3 完成，P4 六项基础设施及四条核心场景的多 JVM 自动化验收跑通并纳入回归（15 条场景用例全绿，见 §10 P4 与 §11）。完整生产拓扑、跨机网络部署不在本轮验收范围

## `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`

- 类型：设计
- 完成日期：2026-12-13（T01–T21 全量复跑）
- 证据摘要：执行资源分 lane、下游扩展自定义 lane、按归属域批量关闭 actor。T20 全量验收复跑通过：全模块 0 失败（actor 216/226、mainserver 1112、engine 384、crossserver 71、windowbench 333、engine-demo 17、ops 88），8 份 `*-javadoc.jar` 已生成；T21 12 条注入留档见 `platform-results/2026-12-12_actor-lane-baseline/baseline-and-acceptance.md`

## `archive/plans/done/actor-lane-and-scope-refactor-tasks-2026-12-09.md`

- 类型：任务编排
- 完成日期：2026-12-13
- 证据摘要：T01–T21 逐条落地；测试类 `Module*`→`Type*` 与生产 API 的 `Module`→`Type` 改名完成，`reportFlushed` 严格化为「没记到 FLUSHED 就不交接」

## `archive/plans/done/actor-improvement-and-config-simplification-plan-2026-12-04.md`

- 类型：实施规划
- 完成日期：2026-12-13（§6 七项全部通过）
- 证据摘要：旧配置残留、`<Type cap>`、未匹配启动校验、windowbench 迁移均完成；最终全聚合 `mvn -B test` BUILD SUCCESS（约 3814 条 0 失败、133 跳过）。吞吐与 10 万空邮箱内存数据见 `platform-results/2026-12-13_actor-plan-acceptance/`。**注意**：Phase 2 配置形态章节已被 lane/type 文档取代，仅作历史

## `archive/plans/done/engine-runtime-extension-split-plan-2026-12-12.md`

- 类型：重构实施规划
- 完成日期：2026-12-13（Phase A–I）
- 证据摘要：permitLog / mailbox / peer / itemStore / placement / warzone / crossGw / routerGw 迁入独立 Extension；`UserExtension` 接替旧类；mainserver 全量 1112 条 0 失败；进程级优雅关服实测通过（10 个扩展、销毁顺序与 yaml 严格逆序）

## `archive/plans/done/rpc04-task-contract-design-2026-11-23.md`

- 类型：设计 + 施工计划
- 完成日期：2026-12-13（施工项）；2026-12-14 补跑全量回归
- 证据摘要：契约、入站、出站、GM 接线与路由落地；`runIfOnline*` 收敛、去重表绑定请求内容、`UserCallDispatcher`、`TokenGuard`、`PeerOperations.registerAll` 等完成；mainserver 全量 1152+ 条 0 失败。后续规划另见文档 §9

## `archive/plans/done/zone-model-and-rpc-design-2026-10-30.md`

- 类型：设计
- 完成日期：2026-12-14（§4 待确认项全部定案）
- 证据摘要：公共区服模型、战区规则与互调契约。`misc.node` 统一节点读模型、地址冲突拒绝启动、合服单元按用途拆分可配置（默认拒绝）已落地；mainserver 全量回归 1152 条 0 失败（2026-12-14）

## `archive/plans/done/dbconnector-exit-plan.md`

- 类型：施工计划
- 完成日期：2026-11-19（S1–S5）
- 证据摘要：`dbconnector` 完全退出（含 test 作用域）：主源码零引用、依赖树无该构件、parity 改为 golden 向量；端到端 `LAUNCHER_OK`。2026-12-13 补强资源库 `connPool` 配置行解析

## `archive/plans/done/payment-callback-plan.md`

- 类型：规划
- 完成日期：2026-12-14（P1–P5）
- 证据摘要：`user.pay.deliver` 契约、独立 `paymentserver`（HMAC 验签、CAS 订单状态机、发货 worker、指标、对账任务）、`pay_order` / `pay_callback_log` 表、mainserver 入站发货操作；核心闭环用例 20 条通过，真实库用例 6 条本机全绿；告警规则见 `docs/reference/payment-alert-rules.md`

## `archive/plans/done/gm-item-approval-design-2026-12-14.md`

- 类型：设计
- 完成日期：2026-12-15（C1–C5）
- 证据摘要：审批表与判定器、审批角色与接口、审批队列前端、预览上下文冻结、批量审批；gm 全量 346 条 0 失败（33 跳过），真库审计/审批/命令 16 条全绿

## `archive/plans/done/classification-and-dependencies-2026-10-30.md`

- 类型：盘点
- 完成日期：2026-10-30（C01 + S01 + DEP01）
- 证据摘要：内容/功能分类与依赖升级盘点的交付物；只做盘点与结论，未改代码

## `archive/plans/done/baseline-2026-10-28-T00.md`

- 类型：基线记录
- 完成日期：2026-10-28（T00）
- 证据摘要：任务书 T00 基线：编译与单测有证据；集成 / 进程启动 / 业务闭环未验证（文档已注明）

## `archive/plans/done/actor-improvement-completion_plan.md`

- 类型：收尾实施计划
- 完成日期：2026-12-13
- 证据摘要：Lane/Type 配置迁移收尾：与原规划 §6 七项验收全部完成，`mvn -B test` BUILD SUCCESS（24 个 reactor、约 3814 条 0 失败、133 跳过）。原位于 `.trae/documents/`，2026-12-18 迁入

## `archive/plans/done/avoid-multiple-startup-plan.md`

- 类型：实施计划
- 完成日期：2026-12-12
- 证据摘要：把 `AvoidMultipleStartup` 拆为只管工作区状态文件的 `RuntimeStatusFileCommand`；同目录多实例不再互斥，`pid.txt` / `port.txt` 明确为「最后写入者」语义（`RuntimeStatusFileCommandTest`）

## `archive/plans/done/generic-item-system-2026-11-24.md`

- 类型：设计
- 完成日期：2026-12-22（当前需求范围）
- 证据摘要：ITEM01–04 当前范围交付并验收；GM 发放支持在线库存、离线邮件及预览确认。根据用户裁决，不实现 GM 兑换、扣减/删除，不接无明确需求的玩法调用方；ITEM05 按需启动。真库迁移/JDBC 8/8、mainserver 单模块 1360 条、GM 460 条、Web 构建与页面检查通过；`mainserver -am` 全聚合 6104 tests / 0 failures/errors / 164 skipped；2026-12-22 隔离真实页面派发 E2E 通过（在线库存、离线邮件、二次确认幂等、重复领取），日志与截图见 `platform-results/2026-12-21_item-e2e/`

## `archive/plans/done/item-gm-preview-confirm-spec.md` / `archive/plans/done/item-gm-preview-confirm-tasks.md`

- 类型：规格 + 实施计划
- 完成日期：2026-12-22（Task 1–8）
- 证据摘要：GM grant 预览确认、固定路径重放、真实 `platform_gm` 迁移/JDBC 测试、GM/mainserver 回归与页面检查完成。`mainserver -am` 全聚合 BUILD SUCCESS（14 modules，6104 tests，0 failures/errors，164 skipped）；隔离真实页面派发 E2E 通过，证据见 `platform-results/2026-12-21_item-e2e/dispatch-pass.log` 与截图

## `archive/plans/done/handoff-generic-item-exchange-2026-12-12.md`

- 类型：交接
- 完成日期：2026-12-26（归档；范围裁决 2026-12-22）
- 证据摘要：同用户物品兑换交付并验收：两条各自幂等的物品命令 `<exchangeId>:d` / `<exchangeId>:g`（原因 `EXCHANGE`），`UserItemExchangeService` 编排，`:d` 保存扣+发整单摘要，内部 RPC `user.item.exchange` 已登记；`UserItemExchangeServiceTest` 11/11 全绿，物品面过滤用例全绿（mainserver 160 条 0 失败）。按 2026-12-22 用户范围裁决：GM 发放（在线库存、离线邮件）已满足需求，不实现 GM 兑换/扣减/删除，内部兑换保留但不接无明确需求的调用方；归档后仅作历史交接参考，设计以 `generic-item-system-2026-11-24.md` §4.4 为准

## `archive/plans/done/reliable-delivery-design-2026-11-24.md`

- 类型：设计
- 完成日期：2026-12-22（剩余项裁决并落地）
- 证据摘要：GM 预览/确认状态机与固定路径重试、命令记录清理、本地自裁/排空边界已落地；2026-12-22 完成观测（应答 v2 带 revision、`gm_item_command` 前后修订、3 个 Micrometer 指标）、`RECLAIM` 强制 operator 并落 `user_item_command.Operator/Reason`、两处归属边界修复；提交边界按用户裁决接受崩溃窗口，不做逐玩家定义版本/有效期与启动自恢复，批量复用统一命令记录（可选 `BatchId` 汇总暂不实现）。迁移脚本仅交付未执行；验证 server-rpc 17、mainserver 定向 130（1 跳过）与单模块全量 1355（30 跳过，唯一失败为无关既有 `RoomProtoContractTest`）、gm 58（8 跳过），详见 `archive/history/plan-status.md` 第三节第 5 条

## `archive/plans/done/login-gateway-plan.md`

- 类型：规划
- 完成日期：2026-12-26
- 证据摘要：登录网关「渠道鉴权 → 选服 → 签发会话 → 实名」主线（P1–P6）及后续 L1/L2/L3：`/login/{envId}/*` 多环境路由与 Redis 逻辑库隔离、`packageId` 必填与标签可见性、注册人数上限（计数/预留/对账）全部实现并验收；真实 MySQL/Redis 隔离 E2E、真实 `mainserver`+网关进程链路 E2E（顺序/并发/重启）、L3.6c 当前环境只读审计通过。角色职业/等级/外观过滤明确不做；风控准入/灰度/动态路由移交相邻规划。上线前复核项：双 `mainserver` 共享库合服切换与迁移保留 token 重连 E2E、`accountidcard.Name` 兼容迁移

## `archive/plans/done/login-gateway-completion-plan.md`

- 类型：实施计划
- 完成日期：2026-12-13
- 证据摘要：登录网关安全与契约闭环（P6）：`loginTicket` 选服、一次性 `idCardTicket` 实名、RPC v2、原子会话轮换、管理员踢人撤销；真实 Redis/MySQL/mainserver 隔离环境验证通过。未做项保留在原规划中

## `archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md`

- 类型：设计 + 实施
- 完成日期：2026-12-26
- 证据摘要：登录网关单网关多环境与包体标签过滤（L1/L2）：`/login/{envId}/*` 路由（旧 `/login/*` 移除）、注册表与每环境独立上下文（目录/会话 Redis 逻辑库/账号对端/渠道/缓存）、配置继承与覆盖、启动期严格校验与运行期单环境故障隔离；`packageId` 必填（缺失/非法 400）、`PackageStateConfig` 标签过滤（Deny 拒绝、Hidden 可直选、Allowed 未命中 403 `ZONE_PACKAGE_DENIED`、无配置 fail-open + 告警）、`CanaryRouter` 兼容 `#` 分隔。验收：`loginserver` 带 Docker 真实 MySQL 5.7 + Redis 全量 192 条通过（1 条可选合服断言跳过）；`PackageVisibilityTest`、`LoginEnvironmentRoutingTest`、`LoginControllerTest`、`LoginApplicationContextTest` 与 `LoginMultiEnvRealDbAndRedisE2ETest` 3/3（真实 MySQL `platform_test_login` + Redis 同一实例 DB 14/15 隔离、跨环境票据 401、旧路径 404）通过；`ResourceZoneLoaderRealDbTest` 对 Docker 真实 `resource` 只读库通过（1 条可选跳过）

## `archive/plans/done/login-gateway-registration-limit-plan-2026-12-26.md`

- 类型：设计 + 实施
- 完成日期：2026-12-26
- 证据摘要：注册人数上限（L3）：累计注册角色按合服单元归集，删除不释放、合服累加、迁移携带；仅拦新建角色（已有角色可登录）；`/zones` 展示 FULL；`UserResolveOutcome.ZONE_REGISTER_LIMIT` 与网关 409；`07-resource` 的 `zone_register_counter`/`zone_register_reservation`、`ZoneRegisterLimiter` 条件扣减与预留状态机、`PeerUserResolveOperation` 新建分支接入、`ZoneRegisterReconciler`+`ZoneRegisterReconcileMain` 对账/修复。验收：真实库 `ZoneRegisterLimiterRealDbTest` 6/6、`ZoneRegisterReconcilerRealDbTest` 5/5、`AccountCodecsTest`、`mainserver` 登录相关 43 条、`loginserver` 194 条；真实进程链路 E2E（顺序建号/满员 409/已有角色复用/主服重启/8 并发不超发）；L3.6c 当前环境（即生产）`DRY-RUN` 无差异且无第二写入方，证据 `platform-results/2026-12-26_login-register-reconcile/`

## `archive/plans/done/login-gateway-remaining-todo.md`

- 类型：待办清单
- 完成日期：2026-12-26
- 证据摘要：登录网关 §9.1 剩余三项（L1/L2/L3）唯一同步清单，全部勾选：L1/L2 真实 MySQL 5.7/Redis 隔离 E2E；L3 真实 MySQL 用例与真实 `mainserver`+网关进程链路 E2E（顺序/并发/重启）；L3.6c 当前环境只读审计通过（`stalePending=0 staleReserved=0`，计数一致，无第二写入方）

## `archive/plans/done/prometheus-metrics_plan.md`

- 类型：实施计划
- 完成日期：2026-12-17
- 证据摘要：主服 Prometheus 指标出口：Micrometer 1.18.0 + `/metrics`，mainserver 全量 1280 条 0 失败，真实进程抓取 HTTP 200；证据 `platform-results/2026-12-17_prometheus-metrics/`。`LAUNCHER_OK` 登录链路因本机缺外部协议集未跑

## `archive/plans/done/risk-generic-capability-and-mobile-plan-2026-12-19.md`

- 类型：设计 + 迁移计划
- 完成日期：2026-12-20（迁移步骤 1–6）
- 证据摘要：风控通用化与手机端适配：产品前缀信号键 `rs:<product>:sig:<type>:<id>:<src>`、`RiskPolicy`/`RiskPolicyCodec` 每游戏策略文件、`RiskActionHandler` 执行端口、`RiskRule`/`RiskRuleSet` 规则扩展、`EntitySource` 可注册来源、PoW 机型分档（只升不降）与上报去重。`risk`/`gm`/`loginserver` 全量用例通过；§10 开放问题留待客户端与运营决定

## `archive/plans/done/mail-delivery-design-2026-11-27.md`

- 类型：设计
- 完成日期：2026-12-26（主体 2026-12-13，真库验收 2026-12-23，多节点与测试收口 2026-12-26）
- 证据摘要：奖励邮件由 GM 直发改为「写邮件 + 玩家领取」：`user_mail_seq` 持久发号 + `ClaimCommandId`、GM→mainserver `user.mail.send` RPC（不写 outbox）、全服/原始区/合服单元广播模板 + 玩家懒状态、负数虚拟 `mailId`、停止领取（不追回）、历史 outbox 兼容。验收：真库 DDL/迁移两遍退出码 0、并发发号 `MailIdsTest` 4 条、双分片 `DualShardMailRealDbTest` 3 条、单节点 GM HTTP→RPC→领取 E2E（`platform-results/2026-12-23_mail-e2e/`）、多节点转发 `PeerMailSendForwarder`（ `PeerMailSendForwarderTest` 12 条、`PeerMailSendOperationTest` 5 条、新增 `PeerExtensionMailForwarderTest` 3 条、真实 gRPC 双节点 + 真实 MySQL `ForwardedMailRealDbTest` 2 条）、`mail.proto` 注释刷新（`MailProtoContractTest` 3 条）；单测 20 条、邮件包 + 转发/真库 53 条 0 失败，mainserver 真库全集 181 条 / 0 失败 / 1 跳过（`ResourceDbConfigLoaderTest` 需独立资源库配置）；证据 `platform-results/2026-12-26_mail-forwarding/`（`TEST-CASES.md`、`TEST-CASE-GAPS.md` 已全部勾选、 `mainserver-real-db-tests-after-gap.log`）。真实双 mainserver 进程启动式 E2E 为可选加测、未做；发布前须停旧 `MAX+1` 写入并执行 `db/history/2026-12-23/10-mail-seq-init.sql`（见 `docs/reference/database-schema.md` §4.6f）

## `archive/plans/done/mail-delivery-broadcast_plan.md`

- 类型：实施计划
- 完成日期：2026-12-26
- 证据摘要：邮件链路收口计划（RPC 单发、全服模板 + 分区范围 + 玩家懒状态、负数虚 `mailId`、持久发号与发布窗口迁移）：八步实施顺序与验证要求全部交付，风险项「GM 固定入口不拥有目标用户」以 `PeerMailSendForwarder` + 真实 gRPC 双节点用例闭环。验收证据同上；可选加测（真实双进程启动式 E2E）未做，不阻塞收口。原位于 `.trae/documents/`，2026-12-18 迁入

## `archive/plans/done/actor-virtual-simplification-and-cleanup-plan-2026-12-25.md`

- 类型：设计 + 实施记录
- 完成日期：2026-12-25（2026-12-26 收口归档）
- 证据摘要：`actor-virtual` 文档计数/节序/旧术语修正、`maxConcurrentTasks` 按「lane 窗口 / 类型 cap」拆分命名、`TypePermitReporter` 冗余未匹配 `<Type>` 周期 WARN 删除；同步 `actor-pool` 与 `windowbench`，parity 差异集合仍为 9 / 5 / 1 / 2 / 1。验收：`actor-virtual` 202 + 15 = 217、`actor-pool` 212 + 15 = 227（parity 5/5）、 `mvn -B -o -pl actor-virtual,actor-pool,windowbench -am test` 5 模块 BUILD SUCCESS、 `mvn -B -o -pl actor-virtual,actor-pool javadoc:jar` 0 warning（2026-12-26 复核重跑全绿）

## `archive/plans/done/actor-virtual-cleanup-implementation-plan-2026-12-26.md`

- 类型：独立规划（实施记录）
- 完成日期：2026-12-26（实施于 2026-12-25）
- 证据摘要：将上述改造整理为独立施工规划：T1 文档计数/节序/笔误、T2 现行类注释术语、T3 删除 `TypePermitReporter` 冗余周期 WARN、T4 `maxConcurrentTasks` 按 `window`/`cap` 拆分、T5 parity 同步与全量验收；验收证据同上（217 / 227 条、parity 5/5、 `windowbench -am` 全绿、javadoc 0 warning）

## `archive/plans/done/m1-control-plane-drain-design-2026-12-24.md`

- 类型：施工设计
- 完成日期：2026-12-27
- 证据摘要：控制面统一单元编排 M1 落地：独立 `control-plane` 模块 `/control/units/**`（GET 列表/单行、`begin-drain`、`complete-handoff`、`rollback`、`force-handoff` 需 `confirm=true`、`import-static`；默认绑定 `127.0.0.1:17100`，零 DDL 复用 `game_unit_lease`）；`misc` `com.zyd.game.misc.warzone.lease`（`PlacementLeaseStore`/`JdbcPlacementLeaseStore` 条件更新 `NOT_FOUND/EPOCH_CONFLICT/STATE_CONFLICT`、`PlacementControlService`、`FilePlacementAuditLog`）；数据面 `PlacementSnapshot.dynamicMode` + `PlacementRuntime.decisionOf` 动态缺行/UNKNOWN fail-closed，`DrainCoordinator.FlushAction.flush(int)` + `FlushRegistry.flushUnitNow`/`ItemFlushTarget.flushUnit`，`UserService.drainOnlineUsersForUnit`；`PlacementSwitchover` 收敛同一 service（`--reason`/`--operator`/`--audit-file`/`--rollback`/`--force`）。验证：`PlacementLeaseStoreTest` 5、`SnapshotStoreTest`/`AppendOnlyJournalTest` +2、`PlacementRuntimeTest` 12、`LeaseAwarePlacementSourceTest` 6、`DrainCoordinatorTest` 11、`LoginPlacementGateTest` 7、`PlacementSwitchoverTest` 8、`PlacementControlControllerTest` 3 全绿。遗留（并入 M2/M3）：控制面 API 鉴权、强切审批流、与 M2 路由快照/M3 发布状态机编排对接

## `archive/plans/done/s1-group-observability-design-2026-12-25.md`

- 类型：施工设计
- 完成日期：2026-12-27
- 证据摘要：S1 按组观测闭环：loginserver `GroupMetrics` 5 分钟滚动窗口计数 + `AuditLog` 追加 `group={}` + `GET /internal/metrics/groups`；`POST /h5/metrics/client` 复用登录票据/限流并做白名单校验（无 PII）；客户端 `metricsReporter` 健康启动/失败/回退/登录后上报（退避 + 会话上限）；GM `GET /api/gm/canary/dashboard` 汇总登录/客户端/风控/资源/服务端占位并缺源降级，`POST /api/gm/canary/rollback/{login,asset}` 要求 `GM_OPERATOR` 且写审计；gm-web 灰度看板页。验证：loginserver 66 条、gm 42 条、client 88 条 vitest 通过，client/gm-web 构建通过。遗留（并入 M3）：服务端 `release_group`（M3 §4.2 已落）、M1 自动熔断（M3 §4.3）

## `archive/plans/done/a0-a6-client-loading-design-2026-12-24.md`

- 类型：施工设计
- 完成日期：2026-12-26
- 证据摘要：A0–A6 客户端加载链路落地：固定引导页 + Service Worker build 桶 + `boot.js` 接线（先启动后后台更新、按指针键分桶 `h5.boot.{key}`、超时重试与 prune）+ `rememberCanaryGroup`；GM promote 重写 `group` 与 `GM_OPERATOR` 收口 + B 类 `logical` 映射；浏览器实测刷新后经 SW 缓存正常渲染。遗留（并入 M2）：启用 `minClientAsset`

## `archive/plans/done/client-asset-hot-update-plan-2026-12-22.md`

- 类型：设计
- 完成日期：2026-12-26
- 证据摘要：R0–R4 已实施（2026-12-23）：H5 客户端资源热更外壳 + 多游戏应用、清单/CAS、灰度解析链（默认跟随账号灰度组、可独立覆盖）、大厅静默更新/牌桌提示、nginx 起步可切 CDN、GM app×group 发布页；A0–A6 加载链路见 `a0-a6-client-loading-design-2026-12-24.md`。验证：client 80 条 vitest 全绿 + `vue-tsc` + build + release 通过；gm `AssetReleaseStoreTest`/`GmApplicationTest`、loginserver `CanaryRouterTest`、gm-web 构建通过。遗留（并入 M2）：部署侧引导层 `no-cache` 头、启用 `minClientAsset`（指标上报服务端 S1 已落）

