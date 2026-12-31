# 守门 §3 步骤 2（M2 终态动态路由快照）：验收证据（2026-12-31）

- 关联规划：`archive/plans/done/m2-dynamic-route-snapshot-design-2026-12-24.md`（收口时移至 `archive/plans/done/`）；守门口径：`docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.1 / §3 步骤 2 / §4。
- 日期：2026-12-31。代码版本：`master` 工作树（基于 `7ff70a5`，工作区 M2 改动 + 校准 `scripts/verification-baseline.json`；未执行 `git commit --trailer "Co-authored-by: Grok Build <cursoragent@cursor.com>"`）。
- 环境：Windows 10 (10.0.19045) + Microsoft OpenJDK 25.0.4.1（`C:/Users/dell/.jdks/ms-25.0.4.1`；`run-mvn-quiet.mjs` 自动探测）+ Apache Maven 3.9.9 + Node v24.12.0；
  真实 MySQL 8.4.13（WSL，`127.0.0.1:3306`，连接见 `gm/gm-db.properties`）+ Docker Redis 5.0.5（`127.0.0.1:6379`，同 `archive/reports/external-integration-regression-2026-12-29.md` 环境）。

## 1. 交付内容

| 项 | 结果 | 关键文件 |
|---|---|---|
| 控制面同事务路由快照 | `game_unit_lease` + `control_plane_unit_route` 同一事务签发，`RouteVersion` 每次归属/门槛/状态变化 +1；缺路由行、两表行数不一致、非法字段一律 fail-closed | `db/schema/06-resource.schema.sql`、`db/schema/92-resource.local-overlay.sql`、`misc/src/main/java/com/zyd/game/misc/warzone/lease/JdbcPlacementLeaseStore.java`、`misc/src/main/java/com/zyd/game/misc/warzone/lease/UnitRoute.java`、`misc/src/main/java/com/zyd/game/misc/warzone/lease/UnitRouteSnapshot.java` |
| `ZoneRoute` 全字段替换 | 删除 3 参旧构造、`USE_DEFAULT_PEER=null`、`STATIC_GROUP`、`unavailable=""` 双哨兵；显式 `Availability.{AVAILABLE, HELD, UNAVAILABLE}`，可用态必须给出非空 `peer` 与 `releaseGroup` | `loginserver/src/main/java/com/zyd/game/loginserver/zone/ZoneRoute.java` 及 `ResourceZoneLoader` / `ResourceZoneDirectory` / `MergeRouteIndex` / `LoginController` / `ZoneDirectoryView` 全部调用点 |
| 启动就绪断言 | 资源库模式下要求 `routeVersion > 0`、`ttlMs >= 3 * refreshMs`、每个区服有控制面路由；不满足启动失败。配置化目录强制每个区服显式 `peer`，无默认回落 | `loginserver/src/main/java/com/zyd/game/loginserver/env/LoginEnvironmentFactory.java`、`loginserver/src/main/resources/application.yml`、`loginserver/src/test/java/com/zyd/game/loginserver/LoginApplicationContextTest.java` |
| TTL / HELD / 非 ACTIVE fail-closed | 快照超 TTL 后 `allRoutesHavePeers()==false` 且所有路由转 `UNAVAILABLE`，不回落静态 peer；`Held=1` → `/choose` 503 `SERVICE_HELD` 并写审计，`/zones` 展示 `HELD` 且不可选；`state != ACTIVE` 与缺行同样不可用 | `loginserver/src/main/java/com/zyd/game/loginserver/zone/ResourceZoneDirectory.java`、`ResourceZoneLoader.java`、`JdbcControlPlaneRouteStore.java`、`loginserver/src/main/java/com/zyd/game/loginserver/api/LoginController.java`、`ZoneDirectoryView.java` |
| 登录期版本门槛 | `/zones` 返回 `routeVersion` 与每服 `releaseGroup` / `minClientAsset` / `minClientVersion`，旧客户端显示 `UPDATE_REQUIRED`、`selectable=false`；`/choose` 403 `CLIENT_VERSION_TOO_OLD` 并写审计，非空 `minClientAsset` 下缺 `clientAssetBuild` 一律拒绝 | `loginserver/src/main/java/com/zyd/game/loginserver/api/ZoneListRequest.java`、`ChooseZoneRequest.java`、`ZoneDirectoryView.java`、`ClientVersionGate.java`、`LoginController.java` |
| 客户端 `clientAssetBuild` 透传 | `syncCanaryGroupFromLogin` 默认从本地热更指针 `h5.shell.buildId` 读取并带上 `clientAssetBuild`；typecheck + 89 项 Vitest 全绿 | `client/src/sdk/loginGateway.ts`、`client/test/bootstrap.test.ts` |
| 部署侧引导层 no-cache | 固定引导文件 `index.html` / `boot.js` / `sw.js` 强制 `Cache-Control: no-cache`，业务层按 buildId + 内容哈希长缓存 | `deploy/nginx/h5-bootstrap.conf.example` |
| 删除静态目录源 | 删除 `StaticPlacementSource` 及其测试，`PlacementExtension` 唯一来源为 `ZoneUnit.NodeId`（意图）+ `game_unit_lease`（运行期状态/代次） | `mainserver/src/main/java/com/zyd/game/gameserver/zone/placement/PlacementExtension.java`、`package-info.java`、`db/docs/directory-conventions.md`、`docs/reference/database/resource.md` |

## 2. 可复现命令

```bash
node scripts/check-guards.mjs                              # 文档双校验 + 数据库表覆盖 + LLM 形态 + 基线结构与白名单
node scripts/check-proto-gate.mjs                          # S3 协议门禁（沿用步骤 1）
node scripts/run-mvn-quiet.mjs test                        # L2 全量（默认真 MySQL / 真 Redis，含前置探测与 check-guards）
node scripts/run-mvn-quiet.mjs baseline-calibrate -- platform-results/mvn/l2-m2-run.out
cd client && npm run typecheck && npm test                 # 客户端类型检查 + 单测
```

L2 完整日志：`platform-results/mvn/2026-12-31T02-31-13-432Z-mvn.log`；控制台摘要：`platform-results/mvn/l2-m2-run.out`。

## 3. 测试计数

| 范围 | 运行 | 失败 | 错误 | 跳过 | 日志 |
|---|---:|---:|---:|---:|---|
| client（`vue-tsc --noEmit` + `vitest run`） | 89 | 0 | 0 | 0 | 终端输出（7 files passed） |
| `node scripts/check-proto-gate.mjs` | — | 0 | — | — | 退出码 0，「全部一致：7 份协议的 .ds 与映射均与 .proto 匹配」 |
| **L2 全量**（`node scripts/run-mvn-quiet.mjs test`） | **5238** | **0** | **0** | **2** | `platform-results/mvn/2026-12-31T02-31-13-432Z-mvn.log`、`platform-results/mvn/l2-m2-run.out` |

- L2 模块关键计数：`loginserver` 234/0/0/0、`mainserver` 1519/0/0/0、`misc` 550/0/0/0、`gm` 529/0/0/0、`control-plane` 3/0/0/0、`paymentserver` 31/0/0/0、`engine` 385/0/0/2。
- 跳过 2 条均登记在 `scripts/verification-baseline.json` 的 `skipAllowlist`：`UdpGroDatagramCountTest`、`UdpReusePortBindTest`（仅 Linux/epoll 可验，Windows 无 epoll）。
- 运行数由 5223 → 5238（净 +15：M2 路由/门槛/启动期用例增补与 `StaticPlacementSourceTest` 删除），基线已校准为 `5238 / 0 / 0 / 2`；`check-guards.mjs` 通过。

## 4. 静态守卫（守门文档 §4.1 逐条命中数）

| 守卫 | 检查范围 | 命中数 | 说明 |
|---|---|---:|---|
| 房间旧协议/purpose | `room\.command|RoomCommandRequest|METHOD_COMMAND|ddz-room|ddz-match|DdzRoomUnit|DdzMatchUnit|DEFAULT_ROOM_TYPE`（`*.java`/`*.proto`/`*.xml`/`*.yml`/`*.yaml`/`*.properties`/`*.json`/`*.ts`） | 8 | 全为既有的 `RoomManager.command(...)` Java 方法调用与源守卫测试自检字符串；协议入口/旧 purpose 0 命中 |
| M2 / M1 静态回落与旧 `ZoneRoute` | `STATIC_GROUP|USE_DEFAULT_PEER|staticMode|StaticPlacementSource|fallback.*static|new ZoneRoute\([^,]+,[^,]+,[^,]+\)` in `loginserver` / `control-plane` / `mainserver` placement | **0** | 本步核心清零项 |
| 无认证 / 自报操作者 | `X-Operator|headerOperator|body\.operator` in `control-plane` | 13 | 归步骤 3（M3），本步未改 |
| `HELD` 单一来源 | `HELD|SERVICE_HELD` in `control-plane` / `loginserver` / `mainserver` / `crossserver` | 14 | 仅 `ZoneRoute.Availability.HELD`、`control_plane_unit_route.Held` 与 `/zones`、`/choose` 审计/指标消费，无第二份状态定义 |
| `real-db-tests` / `Assume` | `real-db-tests` in `*.java` / `pom.xml` | 15 | `gm`/`misc`/`paymentserver` 旧 profile 与注释残留归 §2.6/后续收口；`check-guards.mjs` 与 L2 逐类跳过核对通过，三类重型用例 0 `Assume` |
| 死票据与 `linkMode` | `enterByTicket|RoomTicketStore|ticketNonce|linkMode`（`*.java`/`*.proto`） | **0** | 步骤 1 已清零，本步保持 |
| 风控 v1 与渠道兼容列 | `entity=|level=|account2channel` in `risk`/`gm`/`mainserver`/`loginserver` | 92 | 仅唯一 `entity=` v2 编码、`account2channel` 权威与日志/测试断言中的 `level=` 字段；v1 编解码与双写 0 命中（步骤 1 已清零） |
| C1 匹配池 group | `canaryGroup|ruleVersion|RULE_POOL` in `misc.match` / `rpc.match` / `crossserver.match` | **0** | 归 G5，保持 0 |
| 协议门禁 | `node scripts/check-proto-gate.mjs` | — | 退出码 0 |

## 5. 故障注入 / 反向验证

| 输入 | 预期 | 实际（测试用例） |
|---|---|---|
| 控制面 `complete-handoff` 注入 `control_plane_unit_route` 缺行 | 租约更新整事务回滚，仍为 `FLUSHED`、旧 owner/epoch 不变 | `PlacementLeaseStoreTest.routeWriteFailureRollsBackLeaseTransaction` 通过 |
| `complete-handoff` 目标节点无 `peer` | 整事务回滚，`RouteVersion` 不变 | `PlacementLeaseStoreTest.missingNodePeerRollsBackLeaseTransaction` 通过 |
| `rollback` / `forceHandoff` | `epoch+1` 且路由指回旧组/新组并写审计 | `PlacementLeaseStoreTest.rollbackAndForceHandoffAdvanceEpochAndRoute` 通过 |
| 快照超 TTL + 多次刷新失败 | TTL 内保留旧值；超 TTL 后所有路由 `UNAVAILABLE`、`allRoutesHavePeers()==false`、展示列表仍在，不回落静态 peer | `ResourceZoneDirectoryTest.expiredSnapshotFailsClosedAndNeverFallsBack`、`ResourceZoneLoader.java#routeFor` 通过 |
| 租约 `State='DRAINING'` / 缺路由行 / 路由行数与租约行数不一致 | 目标路由 `UNAVAILABLE` / 快照加载直接抛错 | `ResourceZoneLoaderMergeRealDbTest.nonActiveLeaseStateFailsClosed`、`missingRouteRowForMergedTargetIsExplicitlyUnavailable`、`leaseRowWithoutRouteRowFailsSnapshotLoad` 通过 |
| `control_plane_unit_route.Held=1` | `/choose` 503 `SERVICE_HELD` 且不调用 owner、`/zones` 展示 `HELD` 且 `selectable=false` | `LoginControllerTest.chooseHeldRouteReturnsServiceHeldAndWritesAudit`、`zonesShowHeldAndUnavailableStatesNotSelectable`、`ResourceZoneLoaderMergeRealDbTest.heldRouteIsReportedAsHeld` 通过 |
| 低于 `minClientVersion` 或缺 `clientAssetBuild` | `/zones` `UPDATE_REQUIRED` + `selectable=false`；`/choose` 403 `CLIENT_VERSION_TOO_OLD` 并写审计 | `LoginControllerTest.zonesShowRouteVersionAndUpdateRequiredForOldClient`、`chooseRejectsOldClientWith403AndWritesAudit` 通过；`ZoneRouteTest` 语义化版本与 buildId 字典序比较通过 |
| 合服老区号解析后指向目标单元 | 老区继承目标单元的新组 peer；多级合服链一致 | `ResourceZoneLoaderMergeRealDbTest.mergedAwayZoneStillRoutesToTargetUnitAndPeer`、`multiLevelMergeChainResolvesToFinalUnitAndPeer` 通过 |
| 启动期 `routeVersion <= 0` / `ttlMs < 3*refreshMs` 或配置化区服无 `peer` | 启动失败，不存在静态模式回落 | `LoginEnvironmentFactory.assertDynamicRouteReady`、`buildZoneDirectory` 与 `LoginApplicationContextTest`（234/0/0/0）通过 |

## 6. 残留与后续

- 守门文档 §3 步骤 3（M3 控制面鉴权 + 单一审批 + 统一编排）为下一施工入口；步骤 4–5 见 `docs/current/active-work.md`。
- §2.6 `real-db-tests` profile 注释与 §2.8 `account` 行渠道兼容列（DB 列收缩）属后续收口项，本步不动。
- 未执行 `git commit --trailer "Co-authored-by: Grok Build <cursoragent@cursor.com>"`（工作区改动即交付内容）。