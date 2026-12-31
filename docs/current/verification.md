# 验证入口、反兼容守卫与收口证据（2026-12-29）

> 规则见 `docs/rules.md`；守卫清单完整版见 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §4。
> 默认真库/真 Redis 前置见 `archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md` 与 `archive/reports/external-integration-regression-2026-12-29.md`（该报告为 2026-12-29 阶段 3 之前的回归口径 `5180/0/0/26`；当前基线以 `scripts/verification-baseline.json` 为准）。

## 1. 默认验证命令

| 目的 | 命令 | 判据 |
|---|---|---|
| 文档索引与路径 | `node scripts/check-doc-links.mjs` | 退出码 0；索引覆盖、仓库根引用、规则入口、`docs/current/` 体积守卫通过 |
| 文档分层与归档隔离 | `node scripts/check-doc-layering.mjs` | 退出码 0；`docs/` 无历史/归档目录，全仓无旧路径残留，冻结登记表哈希未变 |
| 数据库文档表覆盖 | `node scripts/check-db-doc-coverage.mjs`（已含在 `check-guards`） | 退出码 0；`db/schema/**/*.sql` 每个 `CREATE TABLE` 的 `表名` 都在 `docs/reference/database-schema.md` 或 `docs/reference/database/*.md` 列出 |
| LLM 文档形态 | `node scripts/check-llm-doc-shape.mjs`（已含在 `check-guards`） | 退出码 0；活动文档单份 ≤ 60 KB，> 16 KB 必须有标题结构或导航/定位块（`docs/rules.md` §7） |
| 快速守卫（提交前 / 文档与守卫变更后） | `node scripts/check-guards.mjs`（可选接入 Git 钩子：`git config core.hooksPath .githooks`，执行 `.githooks/pre-commit`） | 退出码 0；文档双校验 + 数据库文档表覆盖 + LLM 文档形态、基线 JSON 结构与 `skipAllowlist` 测试类存在性、三类重型用例排除且 0 `Assume` 全部通过 |
| 基线草稿校准 | `node scripts/run-mvn-quiet.mjs baseline-calibrate [-- <log-path>]` | 从全量日志的 `Maven Results` 与按类跳过摘要输出 `run` / `skipped` / `skipAllowlist` 草稿，**不自动覆写** `scripts/verification-baseline.json`；须逐条核对跳过原因并写入 `comment` 后人工更新；失败/错误日志或按类跳过合计与总数不一致即红 |
| L0 编译门禁（每轮改动） | `mvn -B -DskipTests test-compile` | BUILD SUCCESS |
| L1 依赖准备（只编译/安装，不跑测试） | `mvn -B -pl <module> -am -Dmaven.test.skip=true install` | BUILD SUCCESS；只准备依赖与目标模块产物，不执行任何模块测试 |
| L1 下游单向重装（防「改了没生效」） | `node scripts/run-mvn-quiet.mjs upgrade <module[,module...]>` | BUILD SUCCESS；按 `-amd` 单向重装目标模块及全部下游（如改 `actor-virtual` 后自动重装 `engine`），只 install 不跑测试，随后对下游执行 L1 定向验证 |
| L1 定向验证（只测目标模块） | `node scripts/run-mvn-quiet.mjs fast <module> -- '-Dtest=<Class[,Class...]>'`（等价 `mvn -B -pl <module> -Dsurefire.failIfNoSpecifiedTests=false -Dtest=... test`） | 0 失败 / 0 错误；先探测真 MySQL / Redis，缺服务即红；禁止 `-am` 与省略 `-Dtest`；收窄只靠 `-pl` / `-Dtest`，禁止新增加载裁剪 profile |
| L1 底层改动回归（向上传导） | 先对改动模块做 L1 依赖准备与定向验证，再重装直接依赖它的上层模块（如改 `actor-virtual` 后跑 `engine`、`mainserver`、`crossserver`、`windowbench` 的受影响用例）并执行 L1 定向验证 | 受影响上层用例 0 失败 / 0 错误；契约或行为变化须同步修正上层断言，纯内部实现优化且契约不变时只跑上层回归 |
| L2 全量回归（默认真库，收口必跑） | `node scripts/run-mvn-quiet.mjs test` | 0 失败 / 0 错误；运行数 ≥ 基线、跳过数 ≤ 基线，且逐类跳过与 `scripts/verification-baseline.json` 的 `skipAllowlist` 一致（未登记或数量变化即红）；写入只落 `platform_test_*`，清理失败即红 |
| 重型验收（默认全量排除） | `node scripts/run-mvn-quiet.mjs heavy`（默认 `127.0.0.1:6379`；可用 `REDIS_HOST` / `REDIS_PORT` 或 `-- <A> <B> ...` 指定测试类） | 先探测 Redis，缺服务立即失败（不跳过）；显式提供后 0 失败 / 0 错误；证据落 `archive/reports/` |
| 协议门禁（S3） | `node scripts/check-proto-gate.mjs`（等价 `tools/proto-gen` 的 `ProtoGenMain --check`；网页 `/api/check` 同一入口） | 退出码 0；字段号基线 `proto/baseline/field-numbers.txt`、cmd 号段表登记与产物一致全过；删/改名/改号/改类型/复用均被拒 |
| 专项报告 | `archive/reports/cross-match-load-2026-12-27.md`、`archive/reports/cross-node-chaos-2026-12-27.md` | 真依赖可复现、命令原样记录 |

Redis 默认真实地址：读资源库 `redissource` 中启用的 `session` 节点（与 mainserver 的 `RedisConfigLoader` 同一配置源，端口变更会同步到该表）；显式 `-Dplatform.redis.endpoint=host:port` 仍可覆盖；配置缺失、读取失败或无可用节点直接失败，不跳过。

Luban 默认工具路径：读仓内本地配置 `tools/config-export/luban.properties`（默认指向 gitignore 的 `.tools/luban/v5.1.0`，由 `scripts/setup-luban.ps1` 下载校验；`luban.home` / `luban.exe`，可用 `-Dluban.config=<路径>` 覆盖配置文件位置）；`--luban` / `LUBAN_EXE` / `LUBAN_HOME` 仍优先；配置了但路径不存在直接失败，不静默跳过。

根 POM 默认 Surefire 降噪：`surefire.printSummary=false`、`maven.test.redirectTestOutputToFile=true`、`trimStackTrace=true`，并默认排除三类重型验收（`CrossMatchLoadTest` / `CrossServerNodeChaosTest` / `ThreeGameServerMatchE2ETest`）；它们不随全量 `test` 执行，必须用上表的显式命令运行。全量 `test` 在启动 Maven 前自动执行 `check-guards.mjs` 快速守卫与真 MySQL/Redis 前置探测（从 `gm/gm-db.properties` 解析 MySQL，Redis 默认 `127.0.0.1:6379` 或显式 `-Dplatform.redis.endpoint`；`QUIET_MYSQL_HOST/PORT`、`QUIET_REDIS_HOST/PORT` 可覆盖），缺服务即 fail-closed、不产生误导性跳过，失败即中止。`node scripts/run-mvn-quiet.mjs [maven-args...]` 运行前清理旧 Surefire 报告，全量日志流式写入 `platform-results/mvn/<时间戳>-mvn.log`，控制台只回显摘要、按类跳过清单（含白名单原因）、最慢测试类前 10、失败类全量列表与模块汇总；全量 `test` 读取 `scripts/verification-baseline.json`（`run` / `skipped` / `skipAllowlist`），少跑、跳过数增加、未登记跳过或白名单数量变化即红。需要详细日志时传 `-Dsurefire.printSummary=true` / `-Dmaven.test.redirectTestOutputToFile=false` / `-DtrimStackTrace=false`，或设 `QUIET_SHOW_LOG=1` 回显全量日志。测试稳定性排查优先用 L1 定向验证（只跑目标模块）重复验证，不靠放宽断言；全量回归必须串行执行（共享本机 MySQL 与固定端口），不要并行启动多个 Maven。测试执行按依赖方向单向分层：上层模块（如 `mainserver`）改动只跑上层用例，`-am` 只用于 L1 依赖准备；底层共享模块（如 `actor-virtual`、`server-rpc`）改动先跑自身用例，再向上跑受影响的依赖方用例，契约或行为变化时同步修改上层断言（`-pl <改动模块> -amd -Dmaven.test.skip=true install` 可重建下游，但不得据此默认跑下游全量测试）；收口前再跑 L2 全量回归。

**跨平台与环境要点**：Windows PowerShell 5.1 会拆开带点号的 `-D` 参数（如 `-Dsurefire.failIfNoSpecifiedTests=false`），`run-mvn-quiet.mjs` 已在入口自动拼回这类参数；重型验收命令中 bash 的 `\|` 在 PowerShell 下无「或」语义，统一用 `node scripts/run-mvn-quiet.mjs heavy` 屏蔽平台引号差异。工程 `maven.compiler.release=25`，默认 `JAVA_HOME` 若为 JDK 11 会报「不支持发行版本 25」：`run-mvn-quiet.mjs` 默认自动探测 `~/.jdks` 下的 JDK 25（可用 `QUIET_JAVA_HOME` 覆盖，`QUIET_JAVA_HOME=""` 沿用当前 `JAVA_HOME`）；直接运行 `mvn` 时需先设置 `JAVA_HOME` 到 JDK 25。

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
| `real-db-tests` / 未登记的 `Assume` | `*.java`、`pom.xml` 对照 `scripts/verification-baseline.json` 的 `skipAllowlist` | 0 命中 `real-db-tests`；`Assume.assume` 仅用于平台/工具/可选外部依赖条件守卫，默认全量实际发生的跳过须与 `skipAllowlist` 逐类一致（未登记或数量变化由 `run-mvn-quiet.mjs` 报红）；三类重型验收用例不得含 `Assume` |
| `enterByTicket` / `RoomTicketStore` / `ticketNonce` / `linkMode` | `*.java`、`*.proto` |
| C1 匹配池 group（`canaryGroup` / `ruleVersion` / `RULE_POOL`） | `misc.match`、`rpc.match`、`crossserver.match` |

## 4. 收口证据格式

每步收口在 `archive/reports/` 新增或更新一份证据，包含：日期、commit/版本、真实依赖版本（MySQL / Redis / JDK）、可复现命令原样、测试计数（总数/失败/跳过及每条跳过原因）、§3 静态守卫逐条命中数、故障注入输入/预期/实际、日志/指标/截图产物路径。证据只写一次（done 文档或报告），不复制进 `archive/plans/plan-done.md`。

无完整证据不标完成；按 `docs/rules.md` §4 运行 `node scripts/archive-completed-doc.mjs` 收口并跑 `node scripts/check-doc-links.mjs` 与 `node scripts/check-doc-layering.mjs`。
