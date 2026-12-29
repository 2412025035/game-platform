# crossserver —— 独立跨服进程宿主

> **定位**：跑「跨服两层分片」里**外层承载**的那台进程。一个进程可以同时装多个 `purpose`，
> 每个 `purpose` 内可以同时跑多个逻辑战区（`groupIndex`），新旧两期可以共存。
> 设计见 `archive/plans/done/cross-server-sharding-design-2026-12-07.md`。
>
> **LLM 导航（2026-12-29）**：§1–§2 职责与依赖边界；§3–§4 启动/配置键；§6 回源游戏服；§7 用例；§8/§8.1 发行与交接判定；§9 内置玩法模块（`match`/`room`）；§10 指标/压测/混沌。

## 1. 它做什么 / 不做什么

| 做 | 不做 |
|---|---|
| 按租约装载逻辑战区单元（`WarZoneUnit`） | 不直连玩家分片库（`user_z*`），不能改 `user_item` |
| 入站校验归属 / 代次 / 版本（`NOT_OWNER` / `EPOCH_MISMATCH` / `MIGRATING`） | 不认识玩家会话，不提供外网入口 |
| 多期共存：新期 `ACTIVE` 时旧期自动 `DRAINING` | 不替业务写 SQL（状态怎么落库由玩法自己按 `misc.storage` 决定） |
| 本地提前自裁（续租失效先停业务） | 不在高频路径开显式事务 |
| 交接：`DRAIN → 刷库 → 上报 FLUSHED → 卸载` | 不实现控制面（那是 `server-rpc` 的发布角色） |

## 2. 依赖边界

依赖 `base-util` / `misc` / `actor-virtual` / `rpc-core` / `server-rpc`。
**不依赖** `engine` / `engine-api` / `mainserver` / `gm`。
没有 `module-info`（`server-rpc` 也没有，给它加描述符会把自动模块名写死）。

## 3. 启动

源码树里用脚本起（自动编译 + 拼 classpath）：

```powershell
.\scripts\dev-run.bat crossserver
```

Git Bash / Linux 用同一功能的 `./scripts/dev-run.sh crossserver`。

发行包里直接跑脚本，配置读 `config/crossserver.properties`：

```powershell
.\crossserver.bat              # Linux: ./crossserver.sh
```

手写命令时只有一处不可省：classpath 必须同时含跨服 class、玩法 jar、依赖与日志绑定。

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 `
     -cp "<crossserver + 玩法 jar + 依赖 + 日志绑定>" `
     com.zyd.game.crossserver.CrossServerBootstrap
```

参数全部可选：`--config=<path>`（缺省 `config/crossserver.properties`，相对当前目录）、
`--seconds=<n>`（冒烟）、`--help`。

**协议资源目录**：启用 `room` 时启动期要把 `*.ds`（描述符）与 mapping `*.xml` 载入进程内协议池
（视图 `2_100` 推送与 `3_*` 命令解析都需要）。默认读部署根下的 `proto/`（发行包已打入，与 mainserver 同款）；
源码/测试目录里用 `-Dcrossserver.protoDir=<仓库>/proto` 指定。启用了 `room` 却找不到目录会**启动失败**
（不等到第一个进房请求才炸）；只跑 `match` 的节点可以没有该目录。

退出码：`0` 正常关闭；`1` 启动失败（无日志绑定 / 没有玩法模块 / 缺协议目录 / 连不上控制面 / 端口占用 /
指标端口占用）；`2` 用法或配置错误。

给脚本解析的两行（属于仓库约定的协议通道例外）：

```text
[CrossServerHost] READY nodeId=cross-1 listenPort=9101 purposes=activity_a,activity_b shards=12
[CrossServerHost] STOPPED nodeId=cross-1
```

`shards` 是启动时拿到的**分片数**，不是「已装好」的保证 —— 装载失败的组会打
`crossserver.shard.missing_zones` / `crossserver.shard.unknown_purpose` 错误事件。

## 4. 配置键

| 键 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `nodeId` | 是 | — | 稳定标识（`cross-1` / `cross-core-1`）；换机不改它 |
| `purposes` | 是 | — | 逗号分隔的玩法；本进程只装载这里点名的模块（jar 里部署了别的玩法不装）。启用的 purpose 找不到模块 → 启动失败 |
| `listenPort` | 是 | — | 对外 gRPC 端口；`0` = 系统分配（`READY` 行报实际端口） |
| `advertiseHost` | 是 | — | 注册进节点目录的地址（调用方与控制面要能连到） |
| `control.host` / `control.port` | 是 | — | 控制面 gRPC |
| `role` | 否 | `PRIMARY` | `PRIMARY` / `STANDBY` |
| `nodePools` | 否 | 空 | 逗号分隔的资源池（与承载策略的 `nodePool` 对应） |
| `deadlineMs` | 否 | `5000` | 单次控制面调用超时 |
| `leaseTtlMs` | 否 | `15000` | 租约有效期 |
| `renewIntervalMs` | 否 | `5000` | 续租间隔；必须小于 `leaseTtlMs` |
| `fenceLeadMs` | 否 | `2000` | 提前自裁量；必须小于 `leaseTtlMs` |
| `matchQueue.redis.host` | 条件 | — | 匹配队列 Redis 主机；**启用 `match` 时必填**（缺了启动期报错） |
| `matchQueue.redis.port` | 条件 | — | 匹配队列 Redis 端口（1..65535）；启用 `match` 时必填 |
| `matchQueue.redis.db` | 否 | `0` | 逻辑库编号（≥0） |
| `ticket.redis.host` / `ticket.redis.port` | 否 | 回落 `matchQueue.redis.*` | 房间票据 Redis（`room.enterByTicket` 的 GETDEL 消费）；都没配时 `room` 只服务路径 A，带票请求回 `TICKET_UNAVAILABLE` |
| `ticket.redis.db` | 否 | `0`（或回落的 matchQueue 值） | 票据逻辑库编号（≥0） |
| `metrics.port` | 否 | `0`（关闭） | 配了（1..65535）才启动只读 `GET /metrics`（Prometheus 文本，指标前缀 `crossserver_`，见 `CrossServerMetrics`） |
| `metrics.bindAddress` | 否 | `127.0.0.1` | 指标 HTTP 绑定地址；无鉴权，跨机抓取时改内网地址并限来源 |

未知键一律报错；缺键 / 越界 / 互相矛盾（`fenceLeadMs >= leaseTtlMs`、`renewIntervalMs >= leaseTtlMs`）
一次报全。`ticket.redis.*` 显式配了一半（只给 host 或只给 port）也报错，不会静默回落。

## 5. 玩法怎么接进来

实现 `CrossFeatureModule`，并在 jar 里放：

```
META-INF/services/com.zyd.game.crossserver.CrossFeatureModule
```

```java
public final class ActivityAModule implements CrossFeatureModule {
    public String purpose() { return "activity_a"; }
    public FeatureLifecycleType lifecycleType() { return FeatureLifecycleType.PERIODIC; }
    public Map<String, CrossServerHandler> operations() { ... }   // 与调用方 @PeerContract 同名
    public WarZoneUnit createUnit(WarZoneUnitContext ctx) { ... } // ctx.zoneIds() / ctx.ownerEpoch()
}
```

`WarZoneUnit` 的四条回调语义（`onLoad` / `onDraining` / `onFlushBeforeHandoff` / `onUnload`）
见其 javadoc；失联路径是 `onFenced()`（**不刷库**）。

## 6. 回源游戏服

`GameServerGateway` 是三条通道的端口（设计 §7.2），业务从 `WarZoneUnitContext.gateway()` 拿到它：

| 通道 | 方法 | 结论 | 实现（`PeerGameServerGateway`） |
|---|---|---|---|
| A 邮件 | `deliverMail(zoneId, MailDeliverRequest)` | `DELIVERED` / `DUPLICATE` / `REJECTED` / `UNREACHABLE` | 走 `user.mail.deliver`（幂等键 = `sourceCommandId`，用 `CrossCommandIds.of(...)` 生成） |
| B 实时动作 | `callUserAction(zoneId, userId, commandId, operation, payload)` | future 正常完成 = 对端 `OK`；异常完成 = 拒绝（`PeerActionRejectedException` 带原因码）或没拿到结论 | 走任意已注册 operation（例如 `user.item.grant`） |
| C 可丢通知 | `notify(zoneId, event, payload)` | 无结论，永不抛 | 同 peer 通道，短超时（默认 500 ms），失败只记 DEBUG |

四条不能改的语义：
- **通道 A 不抛异常**：没配地址 / 连不上 / 超时都折成 `UNREACHABLE`。把它当已投递就是丢件；
- **`DUPLICATE` 是正常结果**（`settled()==true`）：幂等命中说明之前已经投过，重发才会重复发奖；
- **通道 B 的「超时」绝不折成成功**：future 异常完成，调用方据此决定是否降级到通道 A；
- **通道 B 的四种业务结论由 operation 的应答载荷表达**，网关不解释字节。

### 6.1 游戏服地址怎么配

`zoneId → host:port` 由配置给（`GameServerEndpoints`）：

```properties
gameServer.zone.1=10.0.1.11:9200
gameServer.zone.18=10.0.1.12:9200
gameServer.default=10.0.1.10:9200     # 可选：未列出的区服都投到它
```

写错的键（`gameServer.zone.abc` / 漏端口 / 端口越界）**启动期就报错并指名哪一行** ——
静默忽略的表现是「某个区服的结算永远回源失败」，而日志里只有 `crossserver.gateway.unreachable`。

### 6.2 对端要注册什么

游戏服侧按 operation 名注册处理体（`peer.proto` 的注册表），跨服这边用同样的名字调用：

| 通道 | 需要的 operation | 现状 |
|---|---|---|
| A | `user.mail.deliver` | `mainserver` 的 `PeerMailDeliverOperation`（已接线） |
| B | 该业务的契约名，例如 `user.item.grant` | 复用既有契约（`commandId` 自带持久判重） |
| C | 该业务的通知名 | 由玩法自己注册 |

## 7. 用例

```powershell
mvn -B -o -pl crossserver -am test  # 默认真库；9 条真实库用例直接执行（隔离库 platform_test_warzone）
# 需要覆盖连接时仍可显式指定：
mvn -B -o -pl crossserver test -Dwarzone.db.properties=%TEMP%\warzone-db.properties
```

**测试数据库口径（2026-12-28 起）**：默认由 Surefire 注入 `platform.db.properties`，真实库用例
不再缺省跳过；缺配置 / 缺驱动 / 连库失败直接失败。`CrossServerDbTestSupport` 使用隔离库
`platform_test_warzone` 并自动补建 `10-platform_warzone.schema.sql`，不再写业务库
`platform_warzone`。

构成：版本槽 / 多期共存 10、入站硬校验 12、租约巡检 8、配置 5、幂等键 4、发行布局 5、
回源地址解析 5、回源网关 12（起真 gRPC 对端）、actor 运行时配置 3、
同进程端到端 1、**多进程端到端 2**（同机两进程 / 不同地址模拟两台机器）、
**三进程端到端 1**（控制面也是独立进程）、**交接端到端 1**、**交接一致性 1**（另一组零失败 + 在跑的写不丢）、
**交接对账 3**（通过 / 不一致回退 / 旧主无摘要退化）。

进程类用例会**真的起子进程**，配置与 argfile 生成在
`crossserver/target/{two,three}-process/<nodeId>/`，失败时把子进程全部输出打进断言消息。

八条 1:1 敏感性验证（改坏一处只红一条）：
`ShardedCrossServerRouter` 不拒绝 `DRAINING` → 只有 `drainingSlotShouldRejectAsMigrating` 红；
`CrossShardCoordinator` 关掉本地自裁 → 只有 `staleLeaseShouldFenceLocallyButKeepRenewing` 红；
`LeaseRegistry` 去掉「空表不算过期」→ 只有 `emptyRegistryShouldNeverBeStaleLocally` 红；
`CrossShardCoordinator` 空分片心跳不推进续租时钟 → 只有 `leaseGrantedBetweenTicksShouldNotBeFencedByStaleClock` 红；
`VersionSlot` 允许收尾槽复活 → 只有 `stateMachineShouldBeOneWay` 红；
网关把传输故障当已投递 → 只有 `deadPortShouldBeUnreachableInsteadOfThrowing` 红；
网关不区分 `DUPLICATE` → 只有 `duplicateShouldBeNormalResultNotFailure` 红；
配置把 `gameServer.*` 的解析放到「问题汇总」之后 → 只有地址校验那两条红。

端到端那条的正向证据是「它在真实 MySQL + 真实 gRPC 上跑绿」；反向证据是把
`ShardedCrossServerRouter` 的归属校验短路后，路由层的两条用例红（端到端仍绿 —— 因为宿主在
「有租约但没有单元」这条路上还有第二道 `NOT_OWNER`，两道都在才叫真防护）。

多进程用例的反向证据：让 `CrossServerBootstrap` 假装没找到玩法模块 → 两条用例都红，
而失败消息里带着子进程的真实原因（「一个玩法模块都没找到」）——
这正是「子进程失败必须可见」那条设计的判据：否则唯一的现象是「等 READY 超时」。

三进程用例的反向证据（开发时真实发生）：控制面 properties 漏了两个必填键时，
用例立刻红且消息**指名缺哪两个键**（`leadTimeMs` / `prepareByMs`），
而不是干等 60 秒超时。

## 8.0 部署前必须确认的一件事

`crossserver/src/main/resources/actor/actor_runtime.xml` **必须随包发布**（它已经在 jar 里）。
2026-12-10 起 `actor-virtual` 也自带一份默认配置（`src/main/resources/actor/actor_runtime.xml`），
但 crossserver 这份仍然是**生效的那一份**：消费方自己的资源排在 classpath 前面。启动日志会打印
实际生效的 URL，并列出全部副本（多于 1 份时 WARN）—— 换机器/改打包方式后先看这一行，
不要假设「我改的那份一定生效」。文件名与位置不能改（`ActorRuntimeConfig` 按固定 classpath 路径加载），
且**每个已登记的 lane** 都必须声明窗口来源。

## 8. 发行与游戏服侧（P4）

**已完成**
- 发行包：`mvn -pl crossserver package` 产出 `target/crossserver-1.0.0-dist/`（以及同内容的 `.tar.gz` / `.zip`），
  布局为 `bin/`、`lib/`、`config/`、许可文件、启动脚本；`DistributionLayoutTest` 守着
  「`.sh` 只有 LF」「`.bat` 全是 CRLF」「assembly 目录必须存在」「配置模板能被真实解析器加载」。
- 游戏服侧多路网关：`mainserver` 的 `CrossServerRouterGateway`（`-Dcom.zyd.game.crossserver.routerConfigPath`，
  默认关闭）。它按「(purpose, zoneId) → group → owner 节点」在本地路由，收到 `NOT_OWNER` 只做
  限频刷新、**不自动重发**。
- 回源：通道 A 入站（`user_mail.SourceCommandId` 持久幂等 + `PeerMailDeliverOperation`）与
  通道 B（复用 `user.item.grant` 的 `commandId` 判重）；跨服侧 `PeerGameServerGateway` 三个通道全接上。

- 端到端五种形态：
  `CrossServerEndToEndDbTest`（同进程：真库 + 真控制面 gRPC + 真宿主）、
  `TwoProcessCrossServerTest`（**多进程**：两个 `CrossServerBootstrap` 子进程，覆盖「一台机器多个进程」
  与「不同地址模拟多台机器」）、
  `ThreeProcessCrossServerTest`（**控制面也是独立进程**：`WarZonePublishProcess` + 两台宿主）、
  `SwitchoverCrossServerTest`（**交接时序**：切主 → 原主排空停接客 → 代次 +1 → 新主接手）、
  `HandoffVerifyCrossServerTest`（**交接对账**：通过 / 不一致回退 / 旧主无摘要退化）。

**未完成**
- 把游戏服也拉成独立进程（四进程形态）：需要一个「注册为跨服调用方」的游戏服装配；
  当前游戏服侧由 `CrossServerRouterGatewayTest`（7 条）覆盖路由与 `NOT_OWNER` 刷新。
- 其余已接线：游戏服侧 `CrossServerRouterGateway` 已经按本地路由表把
  `purpose / snapshot_version / group_index / owner_epoch / zone_id` 全部放进 context。

## 8.1 交接（切主）依赖的六条判定

都是端到端跑出来的，别在重构时改回去：

| 判定 | 为什么 |
|---|---|
| 版本槽 `UNLOADED` 对**命名了组**的请求回 `NOT_OWNER`，不是 `VERSION_MISMATCH` | 交接把某版本最后一组切走后原主立刻卸载；而游戏服只对 `NOT_OWNER` 刷新路由 —— 回 `VERSION_MISMATCH` 会让它一直打到原主、靠后台 30 秒刷新才恢复。（「本进程根本没这个版本」仍是 `VERSION_MISMATCH`） |
| 续租时「本节点已持有且代次 ≥ 方案代次」放行，即使**承载方案**还写着旧 owner | 方案是意图、租约是事实，交接/接管会让事实超前；不放过就等于新主接手后下一轮被 `FENCE`，交接做废。原主仍抢不回来（它的代次更低） |
| 交接**只动一个组**：`VersionSlot.drainUnit/flushUnit/releaseUnit`，槽保持 `ACTIVE` | 用整槽 `DRAINING`/`UNLOADED` 表达「一组交接」会把同机同版本的其它组一起停掉且不可自恢复（实测：另一组在一次切换里失败 8 次）。整槽收尾只留给「该期结束」与关服 |
| 顺序固定：`fence → onDraining → 组级 Actor 屏障 → quiesce() → flush(重试3次) → reportFlushed → releaseUnit` | 少任何一步都要么丢写（刷库早于在跑的写）、要么双写（先报 FLUSHED 再停受理）。刷库失败就**不上报** FLUSHED：该组停在 MIGRATING 且已停接客，下一次续租重试 |
| **对账不通过就不注册单元、也不接客**，并且必须请求控制面回退（代次再 +1） | 带着未校验的数据接客就是数据事故（原主 flush 写漏了某张表，框架看不见）。回退会先把租约拿走，所以从客户端只能看到 `NOT_OWNER` —— 「有没有注册单元」只能靠「对账不通过时**不得**打出装载成功」这条日志契约钉住 |
| 旧主没给摘要（`state_digest` 为空）时**跳过对账**，`onVerifyHandoff` 一次都不调用 | 没有摘要就没有可比对象；硬调对账等于凭空造一个「必不一致」的结论，把本来正常的交接退回原主，退化路径反而成了故障源 |

**对账的判据**（`HandoffVerifyCrossServerTest`，真两进程 + 真库 + 真控制面，摘要模式由
`-Dcrossserver.test.digestMode=honest|liar|none` 控制）：
- `verificationShouldPassAndNewOwnerShouldServe`：新主收到旧主摘要（子进程打出的 `VERIFY` 行）→ 一致才接客 → 代次只 +1；
- `verificationFailureShouldRevertToPreviousOwnerAndRefuseService`：新主不接客（`NOT_OWNER`）→ 控制面把组退回交接前持有者、代次 +2 →
  新主留下 `crossserver.shard.verify.failed` 与 `crossserver.shard.reverted` 两条证据、且**不得**出现装载成功那一行 → 原主重新装载并恢复服务；
- `handoffShouldProceedWhenOldOwnerHasNoDigest`：对账钩子零调用、代次只 +1、原主照样排空。

1:1 敏感性（三条各改坏一处，只红对应用例）：去掉 `coordinator.revertHandoff` 调用 → 回退类用例红；
新主忽略对账结论照样接客 → 通过类用例红；对账不通过仍然注册单元 → 靠上面那条「不得打出装载成功」的日志断言红
（客户端抓不到它：回退已经把租约拿走，`router` 的归属校验先回 `NOT_OWNER`，注册没注册是同一个结论）。

**玩法侧的新契约**：覆写了 `routeActorKey`（按业务实体拆桶）的玩法**必须**覆写
`WarZoneUnit.quiesce()`，等自己那些桶静默 —— 框架只等得到组级 Actor。
不覆写的后果是交接刷库看不到桶里在跑的写，新主接管后那部分数据永久丢失。

判据：
- `VersionSlotTest.handingOffOneGroupShouldKeepSiblingsAndSlotActive`（按组交接只动自己）
- `HandoffConsistencyCrossServerTest`（真两进程 + 真库）：
  ① 同机另一组在整个交接窗口**零失败**；② 耗时 2.5 秒的在跑写必须被刷进库里（`flushed >= acked`）；
  ③ 交接完成后新主服务、原主继续服务另一组。
- 1:1 敏感性：去掉屏障 → `flushed=0 / acked=1` 红；改回整槽 `drain`+`unload` → 另一组失败 8 次红。

## 9. 内置玩法模块（`match` / `room`）

生产 `META-INF/services/com.zyd.game.crossserver.CrossFeatureModule` 登记两个通用模块（`purposes` 按节点点选）：

| purpose | 模块 | 说明 |
|---|---|---|
| `match` | `com.zyd.game.crossserver.match.MatchModule` | 无状态匹配裁决：按 `ServiceLoader` 装配的 `GamePlugin` 房型读取座位数；队列在 Redis（`matchQueue.redis.*`），凑齐后经通道 C 向每个成员的游戏服推 `match.found`（只在本组 `zoneIds` 内成桌）。队列键按组隔离（`match:g<groupIndex>:<roomType>:<bucket>`）；入队 / 取消 / 领取整桌都是 Redis Lua 原子操作（多 matcher 不重复成桌）；匹配 / 等待 / 冲突指标走 `CrossServerMetrics` |
| `room` | `com.zyd.game.crossserver.room.RoomModule` | 有状态通用房间承载：按 `GamePlugin` 注册房型与处理器；`room.create`（`matchId` 幂等建房）、`room.enter`（路径 A：`leaseEpoch` 代次校验）、`room.enterByTicket`（A5-L：GETDEL 消费一次性票据进房，拒绝码 `TICKET_REPLAYED/EXPIRED/INVALID/UNAVAILABLE`）、`room.leave` / `room.ready` / `room.nextRound`（均带 `leaseEpoch` 代次校验）、`room.gameCommand`（`gameCmd` 与负载字节不透明，交插件解析） |

游戏服侧：`mainserver` 的 `MatchFlowService` 收 `match.found` → 幂等 `room.create` → 推 `2_103`；`2_5/2_6` 回 `2_104`；
本地没有房时进房 / 离开 / 准备 / 再来一局 / 游戏命令经网关转 `room` 语义操作（`room.enter` / `room.leave` /
`room.ready` / `room.nextRound` / `room.gameCommand`，请求均携带当前路由 `leaseEpoch`）。
通道 C 通知带 `crossserver.userId`（对端按它找会话）。
配置了 `ticket.redis.*`（游戏服侧 `-Dticket.redis.host/port/db` 指向同一库）时，建房成功后给在线成员签一张
一次性票据并把 nonce 记进 `MatchFlowService.Binding`（暂不下发 `2_103`；路径 A 不消费票据）。

## 10. 指标、压测与混沌（A6）

- **指标**：`CrossServerMetrics` 是日志 + 可选 Micrometer 双出口。配了 `metrics.port` 后 `GET /metrics`
  输出 `crossserver_match_join_total{result}`、`crossserver_match_wait_seconds_*{roomType}`、
  `crossserver_match_table_total`、`crossserver_match_claim_conflict_total`、`crossserver_room_active`、
  `crossserver_room_total{roomType}`（即 `room.created`，Micrometer 会去掉 `created` 后缀）、
  `crossserver_room_dismissed_total{roomType,reason}`、`crossserver_game_duration_seconds_*`、
  `crossserver_ticket_consumed_total{result}`、`crossserver_lease_fenced_total{purpose}`、
  `crossserver_unit_loaded_total{purpose}`、`crossserver_settlement_forward_total{result}` 等。
- **压测**：`CrossMatchLoadTest`（1000 人并发匹配：单 matcher 串行模型 + 双 matcher 共享队列争抢）。
  需要真 Redis，不随默认全量执行（显式运行缺参数立即失败，不跳过）：
  `node scripts/run-mvn-quiet.mjs -pl crossserver -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=CrossMatchLoadTest -Dtest.redis.host=127.0.0.1 -Dtest.redis.port=6379 test`
- **混沌**：`CrossServerNodeChaosTest`（真库 + 真控制面看门狗 + 真 Redis + 真 `room`/`match` 子进程：
  强杀承载节点 → 租约过期接管 → 旧房 `ROOM_NOT_FOUND` / 旧代次 `NOT_OWNER` / 匹配队列不丢）。
  需要真库与真 Redis（数据库默认已注入本机真库配置，真 Redis 仍需显式参数）：
  `node scripts/run-mvn-quiet.mjs -pl crossserver -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=CrossServerNodeChaosTest -Dtest.redis.host=... -Dtest.redis.port=... test`
- 报告：`archive/reports/cross-match-load-2026-12-27.md`、`archive/reports/cross-node-chaos-2026-12-27.md`。