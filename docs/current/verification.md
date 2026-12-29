# 验证入口、反兼容守卫与收口证据（2026-12-29）

> 规则见 `docs/rules.md`；守卫清单完整版见 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §4。
> 默认真库/真 Redis 前置见 `archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md` 与 `archive/reports/external-integration-regression-2026-12-29.md`。

## 1. 默认验证命令

| 目的 | 命令 | 判据 |
|---|---|---|
| 文档索引与路径 | `node scripts/check-doc-links.mjs` | 退出码 0；索引覆盖、仓库根引用、规则入口、`docs/current/` 体积守卫通过 |
| 文档分层与归档隔离 | `node scripts/check-doc-layering.mjs` | 退出码 0；`docs/` 无历史/归档目录，全仓无旧路径残留，冻结登记表哈希未变 |
| L0 编译门禁（每轮改动） | `mvn -B -DskipTests test-compile` | BUILD SUCCESS |
| L1 定向验证（针对改动） | `mvn -B -pl <module> -am -Dtest=<Class> test` | 0 失败 / 0 错误；收窄只靠 `-pl` / `-Dtest`，禁止新增加载裁剪 profile |
| L2 全量回归（默认真库，收口必跑） | `node scripts/run-mvn-quiet.mjs test` | 0 失败 / 0 错误；全量结果与跳过数不低于/不高于 5180 / 26 基线；0 无理由 `Assume` 跳过；写入只落 `platform_test_*`，清理失败即红 |
| 协议门禁（S3 落地后） | `java -cp ... ProtoGenMain --platform-root=. --check` | 退出码 0；删/改号/改类型/复用均被拒 |
| 专项报告 | `archive/reports/cross-match-load-2026-12-27.md`、`archive/reports/cross-node-chaos-2026-12-27.md` | 真依赖可复现、命令原样记录 |

根 POM 默认 Surefire 降噪：`surefire.printSummary=false`、`maven.test.redirectTestOutputToFile=true`、`trimStackTrace=true`。`node scripts/run-mvn-quiet.mjs [maven-args...]` 将 Maven 全量日志落 `platform-results/mvn/`，控制台只回显摘要、失败行与按模块汇总；全量 `test` 自动与 5180 / 26 基线对比，少跑或新增跳过即红。需要详细日志时传 `-Dsurefire.printSummary=true` / `-Dmaven.test.redirectTestOutputToFile=false` / `-DtrimStackTrace=false`，或设 `QUIET_SHOW_LOG=1` 回显全量日志。

## 2. 必过测试闸门（真实依赖，禁止替身假绿）

1. **fail-closed**：快照表/行缺失、TTL 超期、`state != ACTIVE`、`HELD` → `/choose` 403 或 `SERVICE_HELD`，不回落默认 peer；策略读取失败不扩大自动动作。
2. **stale epoch**：旧 `leaseEpoch`/`ownerEpoch` 在入口与提交边界均被拒（`NOT_OWNER`），切主后旧主零写、零推送。
3. **auth**：控制面与 GM 发布接口匿名 401、只读 403；`operator` 不可由请求体/header 伪造；`force`/`HOLD` 审批与审计完整。
4. **rollback executable**：一键回滚真正驱动 `epoch+1` + 新路由快照；`STEP`/`PROMOTE` 不得绕过回滚就绪校验。
5. **同事务一致性**：`control_plane_unit_route` 与 `game_unit_lease` 注入失败时整事务回滚。
6. **组隔离**：多组 `reload_config` 不串组；`release_group` 缺失或非法值启动期失败；按组指标无 `unknown` 掩盖桶。

## 3. 静态反兼容守卫（每次 PR 必跑，命中即红）

完整命令表见 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §4.1；核心红线：

| 不允许出现 | 检查范围 |
|---|---|
| `room.command` / `RoomCommandRequest` / `METHOD_COMMAND` / `ddz-room` / `ddz-match` / `DdzRoomUnit` / `DdzMatchUnit` / `DEFAULT_ROOM_TYPE` | 生产源码、配置、测试（排除历史目录与 `docs/plans/`） |
| `STATIC_GROUP` / `USE_DEFAULT_PEER` / `staticMode` / `StaticPlacementSource` / 3 参 `ZoneRoute` | `loginserver`、`control-plane`、`mainserver` placement 路径 |
| `X-Operator` / `headerOperator` / `body.operator` | `control-plane` |
| `real-db-tests` / `Assume.assume` | `*.java`、`pom.xml` |
| `enterByTicket` / `RoomTicketStore` / `ticketNonce` / `linkMode` | `*.java`、`*.proto` |
| C1 匹配池 group（`canaryGroup` / `ruleVersion` / `RULE_POOL`） | `misc.match`、`rpc.match`、`crossserver.match` |

## 4. 收口证据格式

每步收口在 `archive/reports/` 新增或更新一份证据，包含：日期、commit/版本、真实依赖版本（MySQL / Redis / JDK）、可复现命令原样、测试计数（总数/失败/跳过及每条跳过原因）、§3 静态守卫逐条命中数、故障注入输入/预期/实际、日志/指标/截图产物路径。证据只写一次（done 文档或报告），不复制进 `archive/plans/plan-done.md`。

无完整证据不标完成；按 `docs/rules.md` §4 运行 `node scripts/archive-completed-doc.mjs` 收口并跑 `node scripts/check-doc-links.mjs` 与 `node scripts/check-doc-layering.mjs`。
