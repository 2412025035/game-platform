# S3 协议演进门禁 + 死路径清理：验收证据（2026-12-30）

- 关联规划：`archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md`；守门口径：`docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.4 / §2.7 / §2.8 / §3 步骤 1。
- 日期：2026-12-30。代码版本：`master` 工作树（基于 `6925c9b`，本次改动 + 校准 `scripts/verification-baseline.json`）。
- 环境：Windows 10 + Microsoft JDK 25.0.4.1（`C:/Users/dell/.jdks/ms-25.0.4.1`）+ Maven 3.9.x + protoc 26.1（`D:/protoc/bin/protoc.exe`）+ Node v22.23.4；
  真实 MySQL 8.4.13（WSL，`127.0.0.1:3306`，连接见 `gm/gm-db.properties`）+ Redis（资源库 `redissource`，同 `archive/reports/external-integration-regression-2026-12-29.md` 环境）。

## 1. 交付内容

| 项 | 结果 | 关键文件 |
|---|---|---|
| 删跨服房间票据死链路 | 已删：`room.enterByTicket`、`room_ticket.proto/.ds`、`RoomTicket/RoomTicketStore/RoomTicketRedis/TicketRejectReason`、`RoomTicketEnter{Request,Reply,Codec}`、`RoomTicketKeys`、`misc.key.RoomTicketKeys`、`ticket.redis.*` 配置/回落、mainserver 出票与 `Binding.ticketNonce`、`crossserver.ticket.consumed` 指标、对应测试 | `server-rpc`、`crossserver`、`mainserver`、`misc`、`proto/`、`crossserver/src/main/dist/config/crossserver.properties` |
| 删 `MatchResultNotify.linkMode` | `room.proto` 删字段 3（号永不复用，重生成 `room.ds`）；`MatchFoundNotice.linkMode` 与 `MatchFoundCodec` v1 线格式删除并升 `VERSION=2`（v1 载荷按版本拒绝）；游戏服 `2_103` 不再写该字段；客户端 `session.ts` 同步删除 | `proto/.../room/room.proto`、`server-rpc/.../MatchFound*`、`mainserver/.../MatchFlowService`、`client/src/state/session.ts` |
| 删 `RiskSnapshot` v1 文本 | 唯一文本格式：只写/只读 `entity=` 行（玩家维度 `entity=u:<id>`）；删 `levels` 维度、`level=` 行编解码与 sink 双写；`instance risk` 消费方与测试同步 | `risk/.../RiskSnapshot.java`、`RiskSnapshotCodec.java`、`gm/.../RedisRiskSnapshotSink.java` |
| S3 字段号基线 | `proto/baseline/field-numbers.txt`（7 份协议 354 个字段；`文件路径 \| message \| 字段 \| 号 \| 类型`）；`ProtoGenMain --emit-baseline` 为唯一刷新入口 | `proto/baseline/field-numbers.txt`、`scripts/gen-proto-baseline.mjs` |
| S3 校验 | `ProtoValidator.validateBaseline`（删字段/改名/复用/改类型/改 repeated 即拒，只追加通过）+ `validateCmdRegistry`（cmd 首段须在 `proto/README.md` 号段表登记且「已用」）；`ProtoGenPipeline` 全模式执行，命令行 `--check` 与网页 `/api/check` 共用同一份结论 | `tools/proto-gen/.../ProtoValidator.java`、`ProtoGenPipeline.java`、`ProtoGenMain.java`、`scripts/check-proto-gate.mjs` |
| 文档口径 | `proto/README.md` 增补字段冻结/基线/三步切换/PR 兼容证明检查单与 2_103 描述；`platform-refactor-plan-10-rpc.md` §10.2 改为指向 S3 口径；`docs/current/*` 同步 | `proto/README.md`、`docs/plans/todo/platform-refactor-plan-10-rpc.md`、`docs/current/{architecture,decisions,verification,active-work}.md` |

## 2. 可复现命令

```bash
node scripts/check-proto-gate.mjs                     # S3 门禁：ProtoGenMain --check（基线 + 号段表 + 产物一致）
node scripts/gen-proto-baseline.mjs                   # 仅阶段三经审批后刷新基线（本次已执行一次生成基线）
node scripts/run-mvn-quiet.mjs test                   # L2 全量（默认真库/真 Redis，含 check-guards 快速守卫）
cd client && npm run typecheck && npm test            # 客户端类型检查 + 单测
```

定向命令（L1，按模块）：

```bash
node scripts/run-mvn-quiet.mjs -B -pl :proto-gen test
node scripts/run-mvn-quiet.mjs -B -pl risk,server-rpc -Dtest=RiskSnapshotCodecTest,RoomExtensionsCodecTest test
node scripts/run-mvn-quiet.mjs -B -pl crossserver -Dtest=RoomUnitTest,CrossMatchRoomFlowTest,RoomUnitPluginTest,RoomUnitActorRuntimeTest,RoomModuleWiringTest,CrossServerHostConfigTest,CrossServerMetricsTest,MatchUnitTest,CrossServerBootstrapOptionsTest test
node scripts/run-mvn-quiet.mjs -B -pl mainserver -Dtest=MatchFlowServiceTest,RoomProtoContractTest,RiskSnapshotPollerTest,RiskScoringJobTest,RiskKickJobTest,RiskLoginGateTest test
node scripts/run-mvn-quiet.mjs -B -pl mainserver -Dtest=MatchFlowServiceTest,RoomProtoContractTest,DoudizhuProtoContractTest,MailProtoContractTest,UserProtoContractTest test
node scripts/run-mvn-quiet.mjs -B -pl loginserver -Dtest=LoginAdmissionTest test
node scripts/run-mvn-quiet.mjs -B -pl gm -Dtest=RedisRiskSnapshotSinkTest,RiskDecisionJobTest test
```

## 3. 测试计数

| 范围 | 运行 | 失败 | 错误 | 跳过 | 日志 |
|---|---:|---:|---:|---:|---|
| `tools/proto-gen`（含新增基线/号段用例） | 33 | 0 | 0 | 0 | `platform-results/mvn/2026-12-30T05-13-25-185Z-mvn.log`（修测试后复跑仍 33/0/0/0） |
| `risk` + `server-rpc` 定向 | 18 | 0 | 0 | 0 | `platform-results/mvn/2026-12-30T05-15-00-321Z-mvn.log` |
| `crossserver` 定向 9 类 | 66 | 0 | 0 | 0 | `platform-results/mvn/2026-12-30T05-15-09-937Z-mvn.log` |
| `mainserver` 定向（匹配/房间/风控） | 35 | 0 | 0 | 0 | `platform-results/mvn/2026-12-30T05-15-34-330Z-mvn.log` |
| `mainserver` 契约（4 个 `*ProtoContractTest` + MatchFlow 复跑） | 25 | 0 | 0 | 0 | 同 `mainserver` 定向命令（05:17 复跑，控制台输出） |
| `loginserver` LoginAdmission | 9 | 0 | 0 | 0 | `platform-results/mvn/2026-12-30T05-15-52-843Z-mvn.log` |
| `gm` 风控快照 | 18 | 0 | 0 | 0 | `platform-results/mvn/2026-12-30T05-16-06-244Z-mvn.log` |
| client（`vue-tsc --noEmit` + `vitest run`） | 88 | 0 | 0 | 0 | 终端输出（7 files passed） |
| **L2 全量**（`node scripts/run-mvn-quiet.mjs test`） | **5223** | **0** | **0** | **2** | `platform-results/mvn/l2-s3-run.out`、`platform-results/mvn/2026-12-30T05-18-09-821Z-mvn.log` |

- L2 跳过 2 条与 `skipAllowlist` 一致（`UdpGroDatagramCountTest` / `UdpReusePortBindTest`：仅 Linux/epoll 可验）。
- 运行数由 5242 → 5223（净 −19：删票据相关与双写测试，新增基线与号段用例），`scripts/verification-baseline.json` 已同步校准为 `5223 / 0 / 0 / 2`；`check-guards.mjs` 通过。
- `node scripts/check-proto-gate.mjs` / `ProtoGenMain --check`：退出码 0，输出「全部一致：7 份协议的 .ds 与映射均与 .proto 匹配」。

## 4. 静态守卫（守门文档 §4.1 逐条）

| 守卫 | 本步结果 |
|---|---|
| 房间旧协议/purpose（`room.command|RoomCommandRequest|METHOD_COMMAND|ddz-room|ddz-match|DdzRoomUnit|DdzMatchUnit|DEFAULT_ROOM_TYPE`，`*.java`/`*.proto`） | 无协议入口残留；仅剩两个源守卫测试里的自检字符串与 `Room.command(...)` Java 方法调用（既有，非协议名） |
| M2 / M1 静态回落与旧 `ZoneRoute` | 未清零（`ZoneRoute.USE_DEFAULT_PEER`、`StaticPlacementSource`、`PlacementExtension` 等仍在）——归守门文档 §3 步骤 2（M2），本步不动 |
| 无认证 / 自报操作者（`X-Operator|headerOperator|body.operator` in `control-plane`） | 未清零（`PlacementControlController` 13 处）——归步骤 3（M3），本步不动 |
| `HELD` 单一来源 | 未到（M2/R1 范围） |
| 测试旧开关与静默跳过：`real-db-tests` / `Assume.assume` | 本步不动：`real-db-tests` 仍残留在 `gm`/`misc`/`paymentserver` 的 pom 与若干 javadoc、`Assume.assume` 仍在平台/工具条件守卫中——归守门文档 §2.6 / 后续收口；本步新增代码 0 命中 |
| 死票据与 `linkMode`：`enterByTicket|RoomTicketStore|ticketNonce|linkMode`（`*.java`/`*.proto`） | **0 命中** |
| 风控 v1 与渠道兼容列：`level=` 编解码 / `hasEntityLevels` / `levels()` | 编解码与双写 **0 命中**（仅测试断言与注释提及 v1 已删）；`account` 行渠道兼容列（§2.8 DB 部分）未动，归后续 |
| C1 匹配池 group（`canaryGroup|ruleVersion|RULE_POOL`） | 未到（G5 范围） |
| 协议门禁 | `ProtoGenMain --check` / `node scripts/check-proto-gate.mjs` 退出码 0；`--emit-baseline` 重跑后基线字节与现基线一致 |

## 5. 故障注入 / 反向验证

| 输入 | 预期 | 实际 |
|---|---|---|
| 临时 proto 副本的基线多一行幽灵已发布字段 `GhostMsg.ghostField #1`，`--check` | 退出码 1，报「已发布字段号不得删除」并定位 | 退出码 1；`com/.../room.proto GhostMsg.ghostField #1: 已发布字段号不得删除：基线里有 ghostField（string）`（`platform-results/s3-smoke`，已清理） |
| 单测：删已发布字段 / 改名复用同号 / 改类型 / repeated↔单值 / 基线缺失 | 各自拒绝 | `ProtoValidatorTest` 5 条全过（含 `Msg.legacyField #3` 定位断言） |
| 单测：只追加新字段；`4_*` 预留段新增 cmd；未登记首段 `A_0`；已登记已用 `2_0` | 追加通过；预留/未登记拒绝；已用通过 | 全部符合 |
| `MatchFoundCodec` 读 v1 载荷（含链路模式串）；读 v2 往返 | v1 拒绝、v2 往返一致 | `RoomExtensionsCodecTest` 两用例通过；`VERSION == 2` |
| `RiskSnapshotCodec` 解码含 `level=` 旧文本 / 编码玩家档位 | 不产生玩家档位；不写 `level=` 行，只写 `entity=u:` | `RiskSnapshotCodecTest` / `RedisRiskSnapshotSinkTest` 通过 |
| `CrossServerHostConfig` 配 `ticket.redis.host` | 按未知键拒绝 | `CrossServerHostConfigTest` 通过（报 `ticket.redis.host`） |
| `RoomCalls.codecs()` 键集合 | 不含 `enterByTicket` | 断言通过（`create/enter/leave/ready/nextRound/gameCommand`） |
| 游戏服 `2_103` 推送 | 不含 `linkMode` 字段 | `RoomProtoContractTest` 按描述符字段表断言通过 |

## 6. 残留与后续

- 守门文档 §3 步骤 2（M2 终态动态快照）为下一施工入口；步骤 3–5 见 `docs/current/active-work.md`。
- `risk` §2.8 的 `account` 行渠道兼容列与 `account2channel` 唯一权威（DB 列收缩）未在本步处理。
- 未执行 `git commit`（工作区改动即交付内容）。
