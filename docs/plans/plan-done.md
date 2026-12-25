# 已完成的规划与设计

> **用途**：`docs/plans/done/` 下已交付并验收的规划 / 设计文档一览（每份文档一行）。
> **配套**：未完成项见 `docs/plans/plan-todo.md`；完整状态与验收证据的原始登记表仍保留在 `docs/history/plan-status.md`。
> **判定口径**：文档声明的目标已交付并验收才算完成。分阶段文档只在全部阶段收口后进入本表，
> 中途状态留在 `plan-todo.md`。
> **最后核对**：2026-12-25（收口依赖版本收敛与升级规划：阶段 A/B/A5 完成，C1 gRPC 1.86.0 与 D1 POI 6.0.1 实测后升级）；此前 2026-12-22（收口通用物品系统当前需求范围；收口可靠投递设计）。

## 一览

| 文档 | 类型 | 完成日期 | 结果与验收证据（摘要） |
|---|---|---|---|
| `docs/plans/done/dependency-consolidation-plan-2026-12-24.md` | 规划 + 实施 | 2026-12-25 | 阶段 A：全仓统一 Jedis 8.0.2 / HikariCP 7.1.0，删除 `checker-qual` 死配置，许可清单 119 构件（Apache-2.0 104、MIT 5）；HikariCP 7 `setDriverClassName` 行为变化已适配测试并记录。阶段 B：`client` vite 8.4.6 / vue-tsc 3.4.4；gm-web/config-export 统一 Vite 8.4.6 + plugin-vue 6.1.2 并重建 `dist`/`studio`（同步 `i18n.js`，两处 audit 0）。A5：新增 `DependencyVersionAlignmentTest`（2/2，含 gRPC / Boot 版本对齐）。C1/D1：gRPC 1.84.1 → 1.86.0（三个 Boot 模块用 `grpc-java.version=1.86.0` 覆盖 Boot BOM 的 1.84.1），Gson 统一到 2.15.0、error_prone_annotations 统一到 2.52.0；POI 5.4.1 → 6.0.1 + commons-io 2.22.0，`ParamSnapshotMain` 用 `setUseCachedValuesForFormulaCells(false)` 保持公式文本行为并新增公式回归用例（config-export 50 条）。验证：全聚合 `mvn -B -o test` 29 模块 BUILD SUCCESS（ParamSnapshotMainTest 6/6、GmWebBundleTest 4/4、StudioBundleTest 4/4、DependencyVersionAlignmentTest 2/2）；`mvn -B install -DskipTests` 成功；目标版本 OSV 0；证据 `platform-results/2026-12-25_dependency-consolidation/`（`A/`、`B/`、`A5/`、`C-D/`） |
| `docs/plans/done/cross-server-sharding-design-2026-12-07.md` | 架构设计 + 实施蓝图 | 2026-12-11（P1–P4） | 独立跨服服务器与两层自动分片：P1–P3 完成，P4 六项基础设施及四条核心场景的多 JVM 自动化验收跑通并纳入回归（15 条场景用例全绿，见 §10 P4 与 §11）。完整生产拓扑、跨机网络部署不在本轮验收范围 |
| `docs/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` | 设计 | 2026-12-13（T01–T21 全量复跑） | 执行资源分 lane、下游扩展自定义 lane、按归属域批量关闭 actor。T20 全量验收复跑通过：全模块 0 失败（actor 216/226、mainserver 1112、engine 384、crossserver 71、windowbench 333、engine-demo 17、ops 88），8 份 `*-javadoc.jar` 已生成；T21 12 条注入留档见 `platform-results/2026-12-12_actor-lane-baseline/baseline-and-acceptance.md` |
| `docs/plans/done/actor-lane-and-scope-refactor-tasks-2026-12-09.md` | 任务编排 | 2026-12-13 | T01–T21 逐条落地；测试类 `Module*`→`Type*` 与生产 API 的 `Module`→`Type` 改名完成，`reportFlushed` 严格化为「没记到 FLUSHED 就不交接」 |
| `docs/plans/done/actor-improvement-and-config-simplification-plan-2026-12-04.md` | 实施规划 | 2026-12-13（§6 七项全部通过） | 旧配置残留、`<Type cap>`、未匹配启动校验、windowbench 迁移均完成；最终全聚合 `mvn -B test` BUILD SUCCESS（约 3814 条 0 失败、133 跳过）。吞吐与 10 万空邮箱内存数据见 `platform-results/2026-12-13_actor-plan-acceptance/`。**注意**：Phase 2 配置形态章节已被 lane/type 文档取代，仅作历史 |
| `docs/plans/done/engine-runtime-extension-split-plan-2026-12-12.md` | 重构实施规划 | 2026-12-13（Phase A–I） | permitLog / mailbox / peer / itemStore / placement / warzone / crossGw / routerGw 迁入独立 Extension；`UserExtension` 接替旧类；mainserver 全量 1112 条 0 失败；进程级优雅关服实测通过（10 个扩展、销毁顺序与 yaml 严格逆序） |
| `docs/plans/done/rpc04-task-contract-design-2026-11-23.md` | 设计 + 施工计划 | 2026-12-13（施工项）；2026-12-14 补跑全量回归 | 契约、入站、出站、GM 接线与路由落地；`runIfOnline*` 收敛、去重表绑定请求内容、`UserCallDispatcher`、`TokenGuard`、`PeerOperations.registerAll` 等完成；mainserver 全量 1152+ 条 0 失败。后续规划另见文档 §9 |
| `docs/plans/done/zone-model-and-rpc-design-2026-10-30.md` | 设计 | 2026-12-14（§4 待确认项全部定案） | 公共区服模型、战区规则与互调契约。`misc.node` 统一节点读模型、地址冲突拒绝启动、合服单元按用途拆分可配置（默认拒绝）已落地；mainserver 全量回归 1152 条 0 失败（2026-12-14） |
| `docs/plans/done/dbconnector-exit-plan.md` | 施工计划 | 2026-11-19（S1–S5） | `dbconnector` 完全退出（含 test 作用域）：主源码零引用、依赖树无该构件、parity 改为 golden 向量；端到端 `LAUNCHER_OK`。2026-12-13 补强资源库 `connPool` 配置行解析 |
| `docs/plans/done/payment-callback-plan.md` | 规划 | 2026-12-14（P1–P5） | `user.pay.deliver` 契约、独立 `paymentserver`（HMAC 验签、CAS 订单状态机、发货 worker、指标、对账任务）、`pay_order` / `pay_callback_log` 表、mainserver 入站发货操作；核心闭环用例 20 条通过，真实库用例 6 条本机全绿；告警规则见 `docs/reference/payment-alert-rules.md` |
| `docs/plans/done/gm-item-approval-design-2026-12-14.md` | 设计 | 2026-12-15（C1–C5） | 审批表与判定器、审批角色与接口、审批队列前端、预览上下文冻结、批量审批；gm 全量 346 条 0 失败（33 跳过），真库审计/审批/命令 16 条全绿 |
| `docs/plans/done/classification-and-dependencies-2026-10-30.md` | 盘点 | 2026-10-30（C01 + S01 + DEP01） | 内容/功能分类与依赖升级盘点的交付物；只做盘点与结论，未改代码 |
| `docs/plans/done/baseline-2026-10-28-T00.md` | 基线记录 | 2026-10-28（T00） | 任务书 T00 基线：编译与单测有证据；集成 / 进程启动 / 业务闭环未验证（文档已注明） |
| `docs/plans/done/actor-improvement-completion_plan.md` | 收尾实施计划 | 2026-12-13 | Lane/Type 配置迁移收尾：与原规划 §6 七项验收全部完成，`mvn -B test` BUILD SUCCESS（24 个 reactor、约 3814 条 0 失败、133 跳过）。原位于 `.trae/documents/`，2026-12-18 迁入 |
| `docs/plans/done/avoid-multiple-startup-plan.md` | 实施计划 | 2026-12-12 | 把 `AvoidMultipleStartup` 拆为只管工作区状态文件的 `RuntimeStatusFileCommand`；同目录多实例不再互斥，`pid.txt` / `port.txt` 明确为「最后写入者」语义（`RuntimeStatusFileCommandTest`） |
| `docs/plans/done/generic-item-system-2026-11-24.md` | 设计 | 2026-12-22（当前需求范围） | ITEM01–04 当前范围交付并验收；GM 发放支持在线库存、离线邮件及预览确认。根据用户裁决，不实现 GM 兑换、扣减/删除，不接无明确需求的玩法调用方；ITEM05 按需启动。真库迁移/JDBC 8/8、mainserver 单模块 1360 条、GM 460 条、Web 构建与页面检查通过；`mainserver -am` 全聚合 6104 tests / 0 failures/errors / 164 skipped；2026-12-22 隔离真实页面派发 E2E 通过（在线库存、离线邮件、二次确认幂等、重复领取），日志与截图见 `platform-results/2026-12-21_item-e2e/` |
| `docs/plans/done/item-gm-preview-confirm-spec.md` / `docs/plans/done/item-gm-preview-confirm-tasks.md` | 规格 + 实施计划 | 2026-12-22（Task 1–8） | GM grant 预览确认、固定路径重放、真实 `platform_gm` 迁移/JDBC 测试、GM/mainserver 回归与页面检查完成。`mainserver -am` 全聚合 BUILD SUCCESS（14 modules，6104 tests，0 failures/errors，164 skipped）；隔离真实页面派发 E2E 通过，证据见 `platform-results/2026-12-21_item-e2e/dispatch-pass.log` 与截图 |
| `docs/plans/done/reliable-delivery-design-2026-11-24.md` | 设计 | 2026-12-22（剩余项裁决并落地） | GM 预览/确认状态机与固定路径重试、命令记录清理、本地自裁/排空边界已落地；2026-12-22 完成观测（应答 v2 带 revision、`gm_item_command` 前后修订、3 个 Micrometer 指标）、`RECLAIM` 强制 operator 并落 `user_item_command.Operator/Reason`、两处归属边界修复；提交边界按用户裁决接受崩溃窗口，不做逐玩家定义版本/有效期与启动自恢复，批量复用统一命令记录（可选 `BatchId` 汇总暂不实现）。迁移脚本仅交付未执行；验证 server-rpc 17、mainserver 定向 130（1 跳过）与单模块全量 1355（30 跳过，唯一失败为无关既有 `RoomProtoContractTest`）、gm 58（8 跳过），详见 `docs/history/plan-status.md` 第三节第 5 条 |
| `docs/plans/done/login-gateway-completion-plan.md` | 实施计划 | 2026-12-13 | 登录网关安全与契约闭环（P6）：`loginTicket` 选服、一次性 `idCardTicket` 实名、RPC v2、原子会话轮换、管理员踢人撤销；真实 Redis/MySQL/mainserver 隔离环境验证通过。未做项保留在原规划中 |
| `docs/plans/done/prometheus-metrics_plan.md` | 实施计划 | 2026-12-17 | 主服 Prometheus 指标出口：Micrometer 1.18.0 + `/metrics`，mainserver 全量 1280 条 0 失败，真实进程抓取 HTTP 200；证据 `platform-results/2026-12-17_prometheus-metrics/`。`LAUNCHER_OK` 登录链路因本机缺外部协议集未跑 |
| `docs/plans/done/risk-generic-capability-and-mobile-plan-2026-12-19.md` | 设计 + 迁移计划 | 2026-12-20（迁移步骤 1–6） | 风控通用化与手机端适配：产品前缀信号键 `rs:<product>:sig:<type>:<id>:<src>`、`RiskPolicy`/`RiskPolicyCodec` 每游戏策略文件、`RiskActionHandler` 执行端口、`RiskRule`/`RiskRuleSet` 规则扩展、`EntitySource` 可注册来源、PoW 机型分档（只升不降）与上报去重。`risk`/`gm`/`loginserver` 全量用例通过；§10 开放问题留待客户端与运营决定 |

## 相关

- `docs/plans/todo/dependency-exit.md` 虽已完成大部分退出工作，但仍作为长期进度表维护，列在 `plan-todo.md`。
