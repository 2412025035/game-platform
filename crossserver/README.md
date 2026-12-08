# crossserver —— 独立跨服进程宿主

> **定位**：跑「跨服两层分片」里**外层承载**的那台进程。一个进程可以同时装多个 `purpose`，
> 每个 `purpose` 内可以同时跑多个逻辑战区（`groupIndex`），新旧两期可以共存。
> 设计见 `../docs/cross-server-sharding-design-2026-12-07.md`。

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

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 `
     -cp "<crossserver + 玩法 jar + 依赖 + 日志绑定>" `
     com.zyd.game.crossserver.CrossServerBootstrap --config=<properties 文件>
```

参数：`--config=<path>`（必需）、`--seconds=<n>`（冒烟）、`--help`。

退出码：`0` 正常关闭；`1` 启动失败（无日志绑定 / 没有玩法模块 / 连不上控制面 / 端口占用）；
`2` 用法或配置错误。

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
| `purposes` | 是 | — | 逗号分隔的玩法；必须与 `ServiceLoader` 找到的模块一一对应 |
| `listenPort` | 是 | — | 对外 gRPC 端口；`0` = 系统分配（`READY` 行报实际端口） |
| `advertiseHost` | 是 | — | 注册进节点目录的地址（调用方与控制面要能连到） |
| `control.host` / `control.port` | 是 | — | 控制面 gRPC |
| `role` | 否 | `PRIMARY` | `PRIMARY` / `STANDBY` |
| `nodePools` | 否 | 空 | 逗号分隔的资源池（与承载策略的 `nodePool` 对应） |
| `deadlineMs` | 否 | `5000` | 单次控制面调用超时 |
| `leaseTtlMs` | 否 | `15000` | 租约有效期 |
| `renewIntervalMs` | 否 | `5000` | 续租间隔；必须小于 `leaseTtlMs` |
| `fenceLeadMs` | 否 | `2000` | 提前自裁量；必须小于 `leaseTtlMs` |

未知键一律报错；缺键 / 越界 / 互相矛盾（`fenceLeadMs >= leaseTtlMs`、`renewIntervalMs >= leaseTtlMs`）
一次报全。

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

`GameServerGateway` 是三条通道的端口（设计 §7.2）：
- 通道 A `deliverMail`：默认首选，幂等键用 `CrossCommandIds.of(...)`；
- 通道 B `callUserAction`：实时动作（跨服砍价），回执必须区分
  `COMMITTED` / `REJECTED` / `USER_OFFLINE` / `UNKNOWN`；
- 通道 C `notify`：可丢通知。

**P3 只提供端口**；按 `zoneId → 游戏服 Endpoint` 寻址的 peer 实现与 `mainserver` 侧入站处理器在 P4 落地。

## 7. 用例

```powershell
mvn -B -o -pl crossserver test     # 32 条：版本槽/多期共存 7、入站硬校验 10、租约巡检 6、配置 5、幂等键 4
```

三条 1:1 敏感性验证（改坏一处只红一条）：
`ShardedCrossServerRouter` 不拒绝 `DRAINING` → 只有 `drainingSlotShouldRejectAsMigrating` 红；
`CrossShardCoordinator` 关掉本地自裁 → 只有 `staleLeaseShouldFenceLocallyButKeepRenewing` 红；
`VersionSlot` 允许收尾槽复活 → 只有 `stateMachineShouldBeOneWay` 红。

## 8. 发行与游戏服侧（P4）

**已完成**
- 发行包：`mvn -pl crossserver package` 产出 `target/crossserver-1.0.0-dist/`（以及同内容的 `.tar.gz` / `.zip`），
  布局为 `bin/`、`lib/`、`config/`、许可文件、启动脚本；`DistributionLayoutTest` 守着
  「`.sh` 只有 LF」「`.bat` 全是 CRLF」「assembly 目录必须存在」「配置模板能被真实解析器加载」。
- 游戏服侧多路网关：`mainserver` 的 `CrossServerRouterGateway`（`-Dcom.zyd.game.crossserver.routerConfigPath`，
  默认关闭）。它按「(purpose, zoneId) → group → owner 节点」在本地路由，收到 `NOT_OWNER` 只做
  限频刷新、**不自动重发**。

**未完成**
- `GameServerGateway` 的 peer 实现与 `mainserver` 侧通道 A/B 入站处理器
  （通道 A 需要先解决「邮件插入的持久幂等」，建议给 `user_mail` 加 `SourceCommandId` 唯一键）；
- GM 工作台（`gm` API + `gm-web` 页面）；
- 真实多 JVM 端到端（需要本机 MySQL）。
