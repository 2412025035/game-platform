# 仓库 LLM 上下文与噪声清理：阶段 3 验证链路加固证据（2026-12-29）

- 日期：2026-12-29
- 关联规划：`archive/plans/done/llm-context-cleanup-2026-12-29.md`（§2.2、§3 阶段 3）
- 代码版本：`64ed6e1` + 工作区未提交改动（阶段 1–3）
- 环境：Windows 10 (10.0.19045) + Microsoft JDK 25.0.4.1 + Maven 3.9.9；
  MySQL 5.7.44（`127.0.0.1:3306`）+ MariaDB Connector/J 3.5.11；
  Docker Redis 5.0.5（`127.0.0.1:6379`）

## 1. 全量回归（L2，含基线守卫）

```bash
node scripts/run-mvn-quiet.mjs test
```

- 日志：`platform-results/mvn/2026-12-29T05-36-36-343Z-mvn.log`
- 结果：**BUILD SUCCESS**，exit 0；29 个执行块 / **5176 运行 / 0 失败 / 0 错误 / 21 跳过**
- 基线校验：`baseline: 通过（运行 5176 / 跳过 21，跳过类全部在白名单）`
- 基线文件：`scripts/verification-baseline.json`（`run=5176`、`skipped=21`、16 个 `skipAllowlist` 条目）

### 1.1 逐类跳过清单与理由（21 条）

| 测试类（全限定名） | 条数 | 跳过原因 |
|---|---:|---|
| `com.zyd.game.config.export.ConfigArtifactsUpToDateTest` | 1 | 未配置 `LUBAN_EXE`，跳过产物是否最新守卫 |
| `com.zyd.game.config.export.LubanStudioServiceTest` | 2 | 未配置 `LUBAN_EXE`，跳过依赖外部工具的导出/校验用例 |
| `com.zyd.game.engine.transport.udp.UdpGroDatagramCountTest` | 1 | 仅 Linux/epoll 可验（Windows 无 epoll） |
| `com.zyd.game.engine.transport.udp.UdpReusePortBindTest` | 1 | 仅 Linux/epoll 可验（Windows 无 epoll） |
| `com.zyd.game.loginserver.e2e.LoginMultiEnvRealDbAndRedisE2ETest` | 3 | 未提供 `-Dplatform.redis.endpoint=host:port`，跳过真 Redis 登录 E2E |
| `com.zyd.game.loginserver.zone.ResourceZoneLoaderRealDbTest` | 1 | 未提供 `-Dlogin.it.old-zone-id/expected-unit-id/expected-peer`，跳过指定合服路由断言 |
| `com.zyd.game.redis.JedisRedisNodeTest` | 3 | 未提供 `-Dplatform.redis.endpoint=host:port`，跳过真 Redis Lua/ZSET/SCAN 用例 |
| `com.zyd.game.windowbench.AssemblyDescriptorTest` | 1 | 纯 game-platform 检出缺少外部发行包描述/生成目录，跳过对应契约断言 |
| `com.zyd.game.windowbench.client.EngineWebSocketRoundTripTest` | 1 | 缺少外部业务服 proto 产物，跳过契约用例（机制覆盖见 `PbCodecMechanicsTest`） |
| `com.zyd.game.windowbench.client.EngineWireCompatibilityTest` | 1 | 同上 |
| `com.zyd.game.windowbench.client.PbCodecTest` | 1 | 同上 |
| `com.zyd.game.windowbench.client.WebSocketTransportTest` | 1 | 同上 |
| `com.zyd.game.windowbench.fleet.cmd.CommandScenarioTest` | 1 | 同上 |
| `com.zyd.game.windowbench.fleet.cmd.CrossPlayerScenarioTest` | 1 | 同上 |
| `com.zyd.game.windowbench.fleet.PlayerFleetLoginStormTest` | 1 | 同上 |
| `com.zyd.game.windowbench.fleet.PlayerFleetTest` | 1 | 同上 |

### 1.2 模块结果摘要

全量 26 个有报告的模块均 0 失败 / 0 错误；跳过集中在 `tools/config-export` 3、`data-support` 3、`loginserver` 4、`windowbench` 9、`engine` 2。主要模块运行数：`mainserver` 1523、`misc` 548、`gm` 529、`engine` 384、`server-rpc` 375、`windowbench` 330、`actor-pool` 227、`actor-virtual` 217、`loginserver` 205、`crossserver` 168（重型三类已从默认全量排除）、`risk` 143、`ops-toolkit` 91、`tools/sql-console` 64、`base-util` 54、其余 12 个模块合计 318。

## 2. 重型验收用例（默认全量排除）

根 POM Surefire `<excludes>` 排除 `**/CrossMatchLoadTest.java`、`**/CrossServerNodeChaosTest.java`、`**/ThreeGameServerMatchE2ETest.java`；三类用例 `Assume` 0 命中，缺 `-Dtest.redis.host/port` 立即抛 `IllegalStateException`（不跳过）。

### 2.1 缺参数 fail-fast（输入 / 预期 / 实际）

| 用例 | 输入（缺省不传 Redis 参数的可复现命令） | 预期 | 实际 |
|---|---|---|---|
| `ThreeGameServerMatchE2ETest` | `node scripts/run-mvn-quiet.mjs -pl crossserver -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=ThreeGameServerMatchE2ETest test` | exit 1，抛缺参数异常并打印完整显式命令 | `Tests run: 1, Errors: 1, Skipped: 0`，exit 1（`platform-results/mvn/2026-12-29T05-21-55-005Z-mvn.log`） |
| `CrossMatchLoadTest` | 同上命令将 `-Dtest` 改为 `CrossMatchLoadTest` | 同上 | `Tests run: 2, Errors: 2, Skipped: 0`，exit 1（`platform-results/mvn/2026-12-29T05-22-00-727Z-mvn.log`） |
| `CrossServerNodeChaosTest` | 同上命令将 `-Dtest` 改为 `CrossServerNodeChaosTest` | 同上 | `Tests run: 2, Errors: 2, Skipped: 0`，exit 1（`platform-results/mvn/2026-12-29T05-22-06-324Z-mvn.log`） |

### 2.2 显式真 Redis 运行（均传入 `-Dtest.redis.host=127.0.0.1 -Dtest.redis.port=6379`）

| 用例 | 结果 | 日志 |
|---|---|---|
| `CrossMatchLoadTest` | 2 运行 / 0 失败 / 0 错误 / 0 跳过，BUILD SUCCESS | `platform-results/mvn/2026-12-29T05-34-28-220Z-mvn.log` |
| `CrossServerNodeChaosTest` | 2 运行 / 0 失败 / 0 错误 / 0 跳过，BUILD SUCCESS | `platform-results/mvn/2026-12-29T05-34-35-583Z-mvn.log` |
| `ThreeGameServerMatchE2ETest` | 1 运行 / 0 失败 / 0 错误 / 0 跳过，BUILD SUCCESS | `platform-results/mvn/2026-12-29T05-32-45-302Z-mvn.log` |

可复现命令模板（`<Class>` 替换为上表三个类名）：

```bash
node scripts/run-mvn-quiet.mjs -pl crossserver -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dtest=<Class> \
  -Dtest.redis.host=127.0.0.1 -Dtest.redis.port=6379 test
```

E2E 覆盖并通过的场景：匹配取消幂等、匹配器重启队列保留、三游戏服同 `roomId`/路由、三端完成一局与结算、对局中重连全量状态回放、强制切主 Fence 后原主回 `NOT_OWNER`、游戏服刷新路由、新主回 `ROOM_NOT_FOUND`、新代次重新匹配建桌进座。

## 3. 验证过程中发现并修复的问题

- `crossserver/src/test/java/com/zyd/game/crossserver/GameServerMatchFlowProbe.java`：`gameView` 经 `DynamicMessage` 读出为 `ByteString`，原仅接受 `byte[]` 导致重连断言看不到视图；已兼容两种类型。E2E 自动出牌命令由 `auto on=on` 改为 `auto on=true`（`Boolean.parseBoolean` 只认 `true`）。
- `crossserver/src/main/java/com/zyd/game/crossserver/CrossServerHost.java`：`onFence` 不再 `runtime.forget(version)`，保留 `UNLOADED` 槽，使原主按路由契约回 `NOT_OWNER`（原会退化为 `VERSION_MISMATCH`，游戏服不会刷新路由）；重新获租时 `loadShard` 仍会重建新槽。
- `misc/src/main/java/com/zyd/game/misc/room/runtime/RoomManager.java` + `crossserver/.../RoomUnit.java`：`RoomManager` 增加可选 `roomIdNamespace`（默认空串保持 `typeId-n`），跨服房间单元按 `v<snapshot>-g<group>-e<ownerEpoch>` 生成房号，避免切主后新主复用旧房号导致 `SettlementFact.roundId = roomId#round` 幂等键相撞；新增 `RoomManagerTest.roomIdNamespaceKeepsIdsUniqueAcrossEpochs`。
- `misc/src/main/java/com/zyd/game/misc/mail/MailIds.java`：CAS 重试上限 32 → 256，修复 `MailIdsTest.concurrentAllocationIsUnique` 在 8 线程高争用下的偶发假红（复跑 6/6 通过）。
- `crossserver/.../RoomUnitTest.java` 与 `CrossMatchRoomFlowTest.java`：按 `64ed6e1` 重连回放全量状态的新语义修正过时断言。
- `scripts/archive-completed-doc.mjs`：全仓路径改写跳过 `docs/plans/plan-active.md` 与冻结的 `archive/history/plan-status.md`，避免旧快照把已删除的登记行写回或用归档路径改写冻结表。

## 4. 脚本与文档校验

- `node --check scripts/run-mvn-quiet.mjs` 通过；改写后的脚本在最终全量回归、三类 fail-fast 与显式重型运行中均按预期输出并透传退出码。
- `node scripts/check-doc-links.mjs` 通过。
- `node scripts/check-doc-layering.mjs` 通过。
- `docs/current/*.md` 5 份合计约 20 KB（≤ 40 KB 守卫；单文件 ≤ 12 KB）。

## 5. 边界说明

- 本次未新增 `real-db-tests` / 未登记 `Assume`；存量 `real-db-tests` profile 与注释清理仍按 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §4 守门推进。
- 所有写入型真库用例仍落 `platform_test_*` 隔离库；重型显式运行复用本机真 MySQL 与 Docker Redis（读取匹配队列键 `match:load<hex>:...` / 测试组键，不写业务表）。

## 6. 阶段 4（可选）构建产物清理

- 清理前仓库目录占用约 1503 MB；删除全部 Maven `target/`（961 MB，含 `tools/proto-gen`、`mainserver` 下两处残留嵌套 `target`）、`h5-dist/`（9 MB）、`client/dist/`（4.6 MB）后约 530 MB，减少约 973 MB。
- 保留 `platform-results/`（证据日志 1.3 MB）与 `client/node_modules/`（190 MB，未在本次清理范围）；`git status` 无新增/删除跟踪文件，所有产物均被 `.gitignore` 覆盖、可按构建命令重建。
- 多会话隔离（worktree/分支）保留为后续协作约定，不在仓库内做自动约束。
