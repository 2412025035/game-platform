# mainserver 部署手册 §4 intro、§4.1–§4.3、§4.2b：战区 / 跨服网关 / 互调服务端

> **来源（2026-12-29 重组）**：原 `mainserver/docs/own-engine-deployment.md` §4 intro、§4.1、§4.2、§4.2b、§4.3，正文原样迁移，小节号沿用。
> 入口与目录见 `mainserver/docs/own-engine-deployment.md`。

## 4. 七个 `-D`（外部部署用；IDE 零参数可起）

以下是**外部部署**的写法（显式 `-D` 优先于模块自带默认值）。其中两个 proto 路径在未显式传时
会从 `msConfig.xml` 的 `ProtoDescSetPath` / `ProtoMappingPath` 读取（模块自带的默认值指向
`game-platform/proto`，两个池递归扫 `.ds` / `.xml`）；外部部署仍建议显式传，避免部署根里的 XML
与启动脚本各说一套。

**可选模块可以完全不写 `-D`**（2026-12-12 起）：物品库、邮箱、互调、投递、广播、扩容落库都支持
`msConfig.xml` 的 `<KeyValueBatch>` 键（见 §4 末尾的键表）。优先级统一为
**显式 `-D` > 业务 XML > 不启用**，所以下面的 `-D` 写法仍然有效，只是不再是唯一入口。

```powershell
-Dcom.zyd.game.engine.configPath=<deploy>
-Dcom.zyd.game.engine.workspaceConfigPath=<deploy>\workspace.yaml      # 指向一个**不存在**的文件
-Dcom.zyd.game.engine.protoDescSetPath=<proto>\proto_desc_set
-Dcom.zyd.game.engine.protoMappingPath=<proto>\proto_mapping
-Dcom.zyd.game.mainserver.configPath=<deploy>
-Dcom.zyd.game.mainserver.workspaceConfigPath=<deploy>
-Dlog4j.configurationFile=<deploy>\log4j2.xml
```

两条容易踩的：

1. **两组前缀不能混**：`com.zyd.game.engine.*` 是引擎读的，`com.zyd.game.mainserver.*`
   是业务 `AppConfig` 读的。只设一组的表现是「引擎起来了、业务读不到配置」（或反之），
   而报错都在**另一个模块**里。
2. **`workspaceConfigPath` 要指向一个不存在的文件**。它存在时会被当成「旧版单文件覆盖」读进去。
   它的父目录用于写 `port.txt` / `pid.txt`，当前会自动创建；只有目录无法创建或没有写权限时才在
   `GUARD` 阶段报状态文件错误，这不是端口冲突。工作区不做实例互斥，同目录多实例会覆盖这两个状态文件。

### 4.1 第八个 `-D`（可选）：战区模块

```powershell
-Dcom.zyd.game.warzone.gameConfigPath=<deploy>\warzone-game.properties
```

**不设 = 战区模块不启动**（只打一行 `warzone.game.disabled`），进程照常起来 ——
默认关闭是为了「升级一次部署不该因为少配一个键就起不来」。设了就必须读得出、键必须合法，
否则 `WarZoneExtension.init()` 会记一条 ERROR 并**继续**启动（登录不受影响，但本进程没有战区）。

`warzone-game.properties` 的键（未知键一律报错）：

| 键 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `purpose` | 是 | — | 用途，必须与发布侧一致（配错不会报错，只会一直「没发布」） |
| `host` / `port` | 是 | — | 发布服务的 gRPC 地址（`WarZonePublishProcess` 的 `grpcPort`） |
| `refreshIntervalMs` | 否 | `30000` | 刷新间隔（必须为正；没有「只拉一次」这种配置） |
| `deadlineMs` | 否 | `5000` | 单次 RPC 超时；也是**启动时最长阻塞时间**（首轮是同步拉取） |

判据：启动日志里出现 `event=warzone.game.module.started ... ready=true loadedVersion=1`。
`ready=false` 说明发布服务不可达或该用途还没发布 —— **进程仍然起来**，角色按间隔重试；
业务起活动前必须问 `WarZoneGameModule.readiness(now)`，不要假设「引擎起来了战区就可用了」。

管理通道多了一条命令（两个引擎共用同一份实现）：

```text
warzone_status
```

它只读：远端修订号 / 最新版本 / 此刻生效版本 / 本地就绪与刷新计数。
**未启用时明确回 `warzone.enabled:false`**（而不是「未发布」）；远端查询失败回 `EXCEPTION` 并带原因
（网络故障不会被折成「还没发布」）。人工发布**不在这里** —— 写路径要带操作者与 `expectedRevision`，
走发布进程里的同一个入口。

### 4.2 第九个 `-D`（可选）：跨服网关

```powershell
-Dcom.zyd.game.crossserver.clientConfigPath=<deploy>\crossserver-client.properties
```

**不设 = 不创建网关**（只打一行 `event=warzone.crossserver.client.disabled`）。设了但文件读不出 / 键非法
→ 记 ERROR 并**继续**启动（登录与战区不受影响，只是本进程不提供跨服调用）。

`crossserver-client.properties` 的键（未知键一律报错）：

| 键 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `purpose` | 是 | — | 用途，必须与跨服进程固定的那个一致（不一致会被对端回 `INVALID_ARGUMENT`） |
| `host` / `port` | 是 | — | 跨服进程的 gRPC 地址（`CrossServerProcess` 的 `listenPort`） |
| `deadlineMs` | 否 | `5000` | 单次调用超时；必须为正（没有「无限等」） |

**建网关不等于连上了**：gRPC 通道是惰性连接，第一次调用才会发现连不上（抛传输异常）。
所以启动日志只说明「配好了」，不说明「跨服可达」—— 不要在启动期用它判断对端存活。
业务侧调 `CrossServerGateway.call(snapshotVersion, zoneId, operation, payload)`；
**它不自动重试**（跨服操作可能不幂等），业务结论（`OK` / `VERSION_MISMATCH` / `NO_ROUTE` / …）
与传输故障分开处置，见 `server-rpc/docs/crossserver-process.md` §10。

### 4.2b 多路跨服网关（可选，按承载方案路由）

```powershell
-Dcom.zyd.game.crossserver.routerConfigPath=<deploy>\crossserver-router.properties
```

**不设 = 不启用**（只打一行 `crossserver.router.disabled`）。它与 4.2 的单路网关并存：
4.2 打固定地址；本项按控制面的「战区快照 + 承载方案 + 节点目录」在本地算路由 ——
扩缩容与切主只改控制面，本机配置不动。

| 键 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `control.host` / `control.port` | 是 | — | 控制面（发布角色的 gRPC） |
| `purposes` | 是 | — | 逗号分隔；本进程会用到的用途 |
| `deadlineMs` | 否 | `5000` | 单次调用超时 |
| `refreshIntervalMs` | 否 | `30000` | 路由表刷新间隔 |

两条口径：**刷新失败保留上一份路由表**（控制面抖一下不中断跨服活动）；
收到 `NOT_OWNER` 只**限频刷新**（1 秒最多一次）、**绝不自动重发原请求**（可能非幂等）。

### 4.3 第十个 `-D`（可选）：互调服务端（入站方向）

```powershell
-Dcom.zyd.game.peer.serviceConfigPath=<deploy>\peer-service.properties
```

**不设 = 本进程不接受跨服 / GM 的互调调用**（只打一行 `event=peer.service.disabled`）。
设了但文件读不出 / 键非法 → 记 ERROR 并**继续**启动（登录、战区与出站跨服都不受影响）。

`peer-service.properties` 的键（未知键一律报错）：

| 键 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `listenPort` | 是 | — | 监听端口。**没有默认值**：给默认端口等于让两个进程可能抢同一个端口，或更糟——接到本该发给别的进程的调用。`0` = 系统分配，只用于用例与本地调试 |

**为什么游戏服也要能「被调」**：方向不固定 —— mainserver → 跨服、跨服 → mainserver、
GM → mainserver 都用同一套互调机制（`server-rpc` 的 `peer` 协议：操作名 + 上下文 + 字节负载）。
出站是 `crossserver.CrossServerGateway`，入站就是这一条。

**业务怎么加操作**：推荐用**契约**（接口即协议）——
`PeerOperations.registerContract(契约接口, 本地实现, codec 表)`，一个接口方法一个操作，
操作名 = `@PeerContract` 的前缀 + 方法名（见 `server-rpc/docs/crossserver-process.md` §10.2）。
也可以直接 `PeerOperations.register("操作名", 处理器)`。

**服务启动之后再登记会抛** —— 服务定义已固定，晚登记不会生效，而对端只会收到 `UNSUPPORTED`
（与「根本没写这个操作」无法区分）。要加操作就重启进程。同名操作也会被拒绝（谁生效取决于登记顺序）；
按契约登记时是**先整体校验再登记**（有冲突就一个都不登记，不会留下半个契约）。

**排障**：向该端口发 `peer.info`（保留操作），返回 `operations=…;port=…` ——
它列的是**实际生效**的操作表与**实际**端口（配 `0` 时是系统分配的）。
判据：启动日志 `event=peer.service.started listenPort=… operations=peer.info,…`。
