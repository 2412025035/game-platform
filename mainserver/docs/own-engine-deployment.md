# 部署 mainserver（自有引擎）

本文回答一件事：**把 `mainserver` 跑在 `game-platform/engine` 上需要准备什么**。
它不解释「为什么这么设计」（见 `engine-migration-step2.md`），只给「照着做就能跑」的清单。

**现状**：只有自有引擎，没有「选引擎」参数；`ServerLauncher` 忽略命令行参数。
回滚是「用旧部署」（原 jar + 原启动脚本），不是加参数 —— 见 §6。

## 1. 需要准备什么

自有引擎下「引擎配置」与「业务配置」是**两套文件**，缺任何一套都起不来：

| 类别 | 文件 | 谁读 |
|---|---|---|
| 引擎配置 | `engine.yaml` / `observer.yaml` / `extension.yaml` / `handler.yaml`（+ 可选 `transport.yaml`） | `game-platform/engine`（`-Dcom.zyd.game.engine.configPath`） |
| 业务配置 | `msConfig.xml` + `msWorkspaceConfig.xml` | 本模块 `config/AppConfig`（`-Dcom.zyd.game.mainserver.configPath`） |
| 协议描述符 | `proto_desc_set/` + `proto_mapping/` | 引擎的 PB 处理器（两个 `-D`） |
| 日志 | `log4j2.xml` | log4j2（`-Dlog4j.configurationFile`） |

**业务那两份 XML 用现有部署的原文件**（不要重写）—— 自有引擎只是换了个「谁来驱动传输」，
配置键（`Host` / `TCPSeverPort` / `OfflineUserCacheSize` / `ProtoDescSetPath` …）完全没变。

**模块自带一套默认配置（2026-12-03 起）**：两套文件都放在
`src/main/resources/mainserver-config/`（引擎 5 个 yaml + 业务 2 个 XML + `log4j2.xml` 在
`resources` 根），所以 **IDE 里零参数就能起**（`ServerLauncher` 只在未显式 `-D` 时补
`classpath:mainserver-config/`）。部署仍用 `-D` 指向外部目录 —— 显式 `-D` 优先，行为不变。

### 1.1 JDBC 驱动：默认 MariaDB，可换 MySQL 原生（2026-11-17）

本模块默认随包带 **MariaDB Connector/J（LGPL-2.1）**。它连 MySQL 服务器可用
（实测 MySQL 5.7.44，`DriverManager` 与 HikariCP 2.7.2 两条路径都通过）。

**驱动类名出现在两处，切换时两处都要改**：

| 位置 | 作用 | 默认（MariaDB） | 换 MySQL |
|---|---|---|---|
| `msWorkspaceConfig.xml` 的 `Resource_Driver` | 连 resource 库（读 `ResourceConf`） | `org.mariadb.jdbc.Driver` | `com.mysql.cj.jdbc.Driver` |
| resource 库 `ResourceConf` 表的 `Driver` 列 | 连每个业务库（gmlog / stat / user …） | `org.mariadb.jdbc.Driver` | `com.mysql.cj.jdbc.Driver` |

只改第一处的现象：基础设施第 1 段失败，日志为
`Failed to load driver class com.mysql.cj.jdbc.Driver from HikariConfig class classloader`。

**URL 要带 `permitMysqlScheme=true`**（MariaDB 3.x 才接受 `jdbc:mysql://` 前缀；
MySQL 驱动会忽略这个未知参数，所以切回 MySQL 时 URL 不用改）：

```
jdbc:mysql://<host>:3306/<db>?permitMysqlScheme=true
```

换回 MySQL 原生驱动：把 `mysql-connector-j-*.jar` 放进发行根 `lib/`，改上面两处类名，重启。
理由与实测矩阵见 `game-platform/docs/reference/user-guide.md` §驱动。

## 2. 目录布局

**发行包由 `mvn -pl mainserver -am -DskipTests package` 产出**（assembly id `dist`）：
`mainserver/target/mainserver-1.0.0-dist/{mainserver/, .tar.gz, .zip}`。解压后的部署目录：

```
<deploy>/
  mainserver.bat / mainserver.sh   # 启动脚本：按部署根拼好 -cp 与全部 -D
  bin/                             # 本模块 classes（脚本里 -cp "bin;lib\*" 直接读目录；含 log4j2.component.properties 全异步配置）
  lib/                             # 运行期依赖 jar（含 com.lmax:disruptor，AsyncLogger 必需）
  config/                          # 脚本把业务与引擎两套配置目录都指向这里
    engine.yaml                    # 引擎：端口、会话超时、打印开关
    observer.yaml                  # 引擎：挂 InfrastructureBootstrap（本模块的 EngineServerObserver）
    extension.yaml                 # 引擎：UserExtension + Admin + 各业务模块 Extension（完整清单见 §3.3）
    handler.yaml                   # 引擎：管理通道凭据（不写 = 普通 admin 关闭）
    transport.yaml                 # 可选：多端点（默认不写）
    log4j2.xml / log4j2-prod.xml
    workspace.yaml                 # 不要创建这个文件！见 §4 的第 2 条
    msConfig.xml                   # 业务：随包默认值按环境替换
    msWorkspaceConfig.xml          # 业务：随包默认值按环境替换
    ip_white.txt / ip_block.txt    # 可选（业务按需放这里）
    port.txt / pid.txt             # 运行期自动写入的工作区状态文件
  proto/
    proto_desc_set/                # 自家协议描述符（*.ds）
    proto_mapping/                 # 自家协议映射（*.xml）
  LICENSE / NOTICE / COMMERCIAL-LICENSE.md / THIRD-PARTY-LICENSES.md
  LGPL-2.1.txt / THIRD-PARTY-SOURCES.md   # MariaDB 驱动 LGPL 合规全文与源码/替换说明
  third-party-sources/mariadb-java-client-3.5.11-sources.jar
```

> 随包 `config/` 是默认配置模板（本地默认 `EnableBackdoor=false`），部署前必须替换其中的地址、账号与口令；
> 手动部署若不用脚本默认布局，可用 `MS_HOME` / `MS_WORKSPACE` / `MS_ENGINE_CONFIG` / `MS_PROTO_ROOT` 显式指定。

## 3. 五个 yaml 的最小内容

### 3.1 `engine.yaml`

```yaml
host: "0.0.0.0"
tcpServerPort: 60201          # 见下面「端口这条」：要与 msWorkspaceConfig.xml 的 TCPSeverPort 一致
tcpInByteNumLimit: 65536
tcpTotalMaxConnLimit: 10000
tcpMaxConnLimitPerIP: 1000
session:
  validateTimeoutMS: 60000
  idleStartTimeS: 7200
  idleEventPeriodMS: 60000
  idleKickoutTimeS: 10800
print:
  output: false
  pingPongOutput: false
```

> **端口这条要说清「哪两个一致」**（2026-11-13 实测纠正，此前本文写错了）：
> 归属判断读的是 `LocalEndpoint.hostPort()`，也就是 **`msWorkspaceConfig.xml` 的
> `Host` + `TCPSeverPort`**，<b>不是</b> `engine.yaml` 的 `tcpServerPort`。
> 实测：`engine.yaml` 写 `60242`、库里 `HostPort4MainServer` 是 `192.168.60.166:60201`，
> 区服照常成为本机区服（因为 XML 里写的就是 60201）。所以是**两对**约束：
>
> | 必须一致 | 不一致的表现 |
> |---|---|
> | `msWorkspaceConfig.xml` 的 `Host`+`TCPSeverPort` ↔ 库里 `HostPort4MainServer` | 一个区服都不属于本机 → 登录回 `PARAM_ERROR(101)`。**启动第一屏会有 WARN 指名这两个取值**（见 §5） |
> | `engine.yaml` 的 `tcpServerPort` ↔ `msWorkspaceConfig.xml` 的 `TCPSeverPort` | 心跳写进 `ZoneState` 与 Redis 的地址 ≠ 实际监听地址 → 别的进程/客户端按登记的地址连不上，而本进程日志看起来一切正常 |
>
> 判据：启动日志里那行 `区服加载完成 hostPort=…`（见 §5）打的就是**归属判断实际用的地址**。

### 3.2 `observer.yaml`

```yaml
serverObserver:
  className: "com.zyd.game.gameserver.EngineServerObserver"
```

不写这一段引擎**照样能起来、端口也通**，只是基础设施一次都不会初始化 —— 登录时才会炸，
而且日志里看起来一切正常。判据：启动日志里要有 `基础设施初始化完成`。

### 3.3 `extension.yaml`

```yaml
extensionFactory:
  extensions:
    - id: 0
      className: "com.zyd.game.gameserver.user.UserExtension"
    - id: 1
      className: "com.zyd.game.gameserver.admin.EngineAdminExtension"
    - id: 2
      className: "com.zyd.game.gameserver.warzone.WarZoneExtension"
    - id: 3
      className: "com.zyd.game.gameserver.crossserver.CrossServerGatewayExtension"
    - id: 4
      className: "com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayExtension"
    - id: 5
      className: "com.zyd.game.gameserver.user.item.ItemStoreExtension"
    - id: 6
      className: "com.zyd.game.gameserver.zone.placement.PlacementExtension"
    - id: 7
      className: "com.zyd.game.gameserver.observation.PermitExpansionLogExtension"
    - id: 8
      className: "com.zyd.game.gameserver.user.mail.MailboxExtension"
    - id: 11
      className: "com.zyd.game.gameserver.module.room.RoomExtension"
    - id: 9
      className: "com.zyd.game.gameserver.peer.PeerExtension"
    - id: 10
      className: "com.zyd.game.gameserver.risk.RiskSignalExtension"
    - id: 12
      className: "com.zyd.game.gameserver.module.doudizhu.DoudizhuExtension"
```

> **顺序即 init 顺序，destroy 严格逆序**（id 只用于身份 / 去重）。不要随意把 ItemStore 排到
> Mailbox / Peer 之后，不要把 Placement 排到 Peer 之后，也不要把 Room 排到 Peer 之后
> （Peer 启动会冻结互调操作表，`RoomExtension` 晚登记会报 `peer service already started` 并丢失
> 跨服房间下行操作）；`DoudizhuExtension` 必须在 `RoomExtension` 之后。原因见随包 `extension.yaml` 顶部注释。

> **构造签名必须是 `(int id)`**。引擎的 `extension.yaml` 注释里写「无参构造」是**错的** ——
> `ExtensionManager` 用的是 `getDeclaredConstructor(int.class)`，写错只打一条
> `create extension error` 然后**继续启动**（现象：服务起来了、请求没人处理）。

### 3.4 `handler.yaml`（管理通道）

```yaml
admin:
  accessibleIpRegex: '^127\.0\.0\.1$|^10\.0\.0\..*$'
  user: 'gm'
  password: 'change-me'
  # superAdmin 通道（可选）：配的是 MD5 十六进制串，不是明文
  # superUserMd5: ''
  # superPasswordMd5: ''
```

两个通道各自 **fail-closed**：没配齐 = 该通道禁用（不是「放开所有」）。
正则用**单引号** —— YAML 双引号里 `\.` 是非法转义，会直接报 `Failed to load yaml config`。

### 3.5 `transport.yaml`

不写即可（默认走 `engine.yaml` 的 `tcpServerPort`）。要多端点（TCP + UDP/KCP）时见
`game-platform/docs/reference/user-guide.md` §3.3。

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
与传输故障分开处置，见 `server-rpc/README.md` §10。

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
操作名 = `@PeerContract` 的前缀 + 方法名（见 `server-rpc/README.md` §10.2）。
也可以直接 `PeerOperations.register("操作名", 处理器)`。

**服务启动之后再登记会抛** —— 服务定义已固定，晚登记不会生效，而对端只会收到 `UNSUPPORTED`
（与「根本没写这个操作」无法区分）。要加操作就重启进程。同名操作也会被拒绝（谁生效取决于登记顺序）；
按契约登记时是**先整体校验再登记**（有冲突就一个都不登记，不会留下半个契约）。

**排障**：向该端口发 `peer.info`（保留操作），返回 `operations=…;port=…` ——
它列的是**实际生效**的操作表与**实际**端口（配 `0` 时是系统分配的）。
判据：启动日志 `event=peer.service.started listenPort=… operations=peer.info,…`。

### 4.4 第十一个 `-D`（可选）：内容表

**默认从库读**（2026-12-08）：不写任何属性时，进程会读 `platform_config.config_snapshot`
里该环境的生效快照。

**2026-12-11 起本地开发不需要任何属性**：快照库连接由 `msWorkspaceConfig.xml` 的
`Resource_URL` 推导（**同一个实例，库名换成 `platform_config`**），账号/口令沿用
`Resource_User` / `Resource_Password`（密文按 `Resource_CipherPwd` 解）；环境名取该文件的
`Config_Env`（内置配置里是 `dev`）。所以 IDE 里零参数启动即可。

**部署方要连别的实例/环境时才覆盖**（只补空值，不覆盖显式 `-D`）：

```powershell
-Dcom.zyd.game.configEnv=dev
-Dcom.zyd.game.configSnapshotJdbcUrl=jdbc:mysql://<host>:3306/platform_config
-Dcom.zyd.game.configSnapshotJdbcUser=<用户>
-Dcom.zyd.game.configSnapshotJdbcPassword=<口令>
# 可选：解包缓存目录（默认 <user.home>/.game-platform/config-cache，与启动目录无关）
-Dcom.zyd.game.configSnapshotCacheDir=<目录>
```

> `platform_config` 与 `resource` 不在同一实例时，必须显式给
> `-Dcom.zyd.game.configSnapshotJdbcUrl` —— 推导只换库名、不换实例。

**改回读文件**（旧部署的等价行为）：

```powershell
-Dcom.zyd.game.configSource=file -Dcom.zyd.game.configDir=<deploy>\config\content
```

> 优先级：显式 `configSource` > 只写 `configDir`（视为 file）> 默认 db。
> 默认 db 而既没有 `Resource_URL` 也没配 `-D` 时**启动失败并指名缺哪个属性** ——
> 不会静默退回「不加载配置」。环境名同样不猜：`-Dcom.zyd.game.configEnv` 与
> `Config_Env` 都没有时启动失败（猜错会读到别的环境的快照）。

产物内容：`item_tbcurrency.json`（188 行）+ `item_tbstuff.json`（15 行）+ `manifest.jsonl`
（每张表的 sha256 与字节数，启动时逐个比对）。

**服务器只校验自己读的字段**（id 正整数、名字非空、子类 1/2/3、上下架 0/1、两个上限非负、
同一类型的 id 不重叠），类型 / 必填 / 枚举由导出期（Luban schema）负责。依据与取舍见
`game-platform/docs/reference/config-strategy.md` §8.2 与 §14.4。

**这两张表就是物品定义的来源**：`JsonlItemCatalog` 把它们接成 `ItemCatalog`，
`UserItemService` 的发放 / 扣减按它校验。语义只映射已确认的部分 ——
货币的「物品上限」→ 持有上限（0 或没配 = 不限）；
材料的「堆叠上限」是背包格子怎么装，**不是**持有上限，所以材料按不限处理。

**物品写服务什么时候可用**：`UserItemRuntime` 在「物品库已配置
（`-Dcom.zyd.game.itemStoreConfigPath`）**且**本节的 JSONL 配置已装载」时才可用；
缺哪个，启动日志会写一行 `物品写服务不可用：<缺什么>`。

**写入口（2026-11-27 已开放）**：可用时登记互调操作 `user.item.grant`
（启动日志 `物品发放入站操作已登记：user.item.grant`），由 GM 经 RPC 发起；
不可用时**不登记** —— 对端拿到 `UNSUPPORTED`（这个部署没有写入口），
而不是 `ITEM_SERVICE_NOT_AVAILABLE`（部署故障、值得重试）。命令身份（`commandId`）
由调用方生成并携带，服务端只校验形态与判重；业务拒绝走应答，只有部署故障才抛异常。

**同一用户的写入串行化（2026-11-27）**：`UserItemWriteGate` 按调用时刻的在线状态分流 ——
**在线投给该用户自己的 Actor 并等结果**（`UserSerialDispatch`，按 userId 串行），
**离线按 userId 加锁**（256 片 `ReentrantLock`）。在线但 Actor 收不下（邮箱满/关闭中）
时报「忙」而不是就地执行（就地执行会与排在 Actor 里的写并发）。等 Actor / 等锁超时
（默认 1.5 秒）抛 `ItemWriteUnknownException` → 框架折成 `FAILED` → GM 记「未定案」，
按原 `commandId` 重查。跨进程同时写同一用户仍不覆盖（切服/移交要先夺权）。

**快照 + 追加日志（2026-12-03 取代「增量写缓存」）**：装配好之后，余额走 `SnapshotStore`
（读与写都只碰缓存，首次访问从库加载整份状态，定时把**整行绝对值**写回库）；
命令记录与流水走 `AppendOnlyJournal`（入队后批量 `INSERT`，靠唯一键幂等）。
日志队列满（库长时间不可用）时溢出到本地 outbox：`-Dcom.zyd.game.itemOutboxDir`
（默认工作目录下的 `item-outbox`），库恢复后自动回放、成功一段删一段 —— 必须放本地持久卷。
落库顺序固定为 **余额快照 → 命令记录 → 流水**（命令记录早于余额会让重试少发），
由 `ItemFlushTarget` 内部的 `OrderedFlushTarget` 保证。写模式、决策树与崩溃窗口见
`docs/reference/storage-modes.md`。

**刷库节奏是通用抽象 `misc.writebehind`**（2026-11-29）：固定 **200ms 节拍** +
每个模块自己的间隔（运营参数 **`<模块>.flushIntervalMs`**，物品是 `item.flushIntervalMs`，
默认 1000、允许 200~10000 毫秒）。**改值不需要重启**：最多等一次参数刷新（30 秒），
或在目标服敲 `reload_config` 立刻生效。新增一个模块只需实现 `FlushTarget`
（多少条待落库 / 怎么刷 / 怎么快照），节奏与兜底都是共享的。

**关服保证**（2026-11-29）：先停调度 → 在 8 秒预算内**反复重试**排空（退避 50→1000ms）→
仍然失败就把待落库内容**落盘**到工作目录的 `item-flush-spill.jsonl`，下次启动自动补写
（补写成功才删文件；文件里有「当前进程没注册的模块」或刷库仍失败时**保留文件**并报 ERROR）。

**快照写库的批量边界是「同一个库的同一张表」，不是「一个用户」**：`ItemSnapshotSource.write`
先按 `UserShardRouter.targetOf(userId)` 聚合，**同库同表合成一条多行
`INSERT ... ON DUPLICATE KEY UPDATE`**（按 **500 行/块** 切；切块单位是「用户」，
一个用户的整份状态不会被切到两条语句里 —— 否则部分成功无法按 key 报告）。
失败时 `SnapshotWriteException.completedKeys()` 精确给出已完成的用户。
判据：`ItemSnapshotSourceTest`（绝对值/幂等/类型隔离）+ `ItemShardRoutingTest`（真库两库）。

**写法就是一条 SQL**：渲染交给 `data-support` 的
`com.zyd.game.jdbc.DeferredSql`（`render(head, row, tail, rows)` → `(sql, args)`）。
`ItemSnapshotSource` 与两个 journal sink 都用它拼语句，所以「会发几条 SQL、长什么样」在代码里直接可读。

**它不认识主键**（用户 2026-11-30 指出：不是每张表都以 `userId` 为主键）：
`DeferredSql` 的每行参数只是<b>按占位符顺序排列的列值</b>，联合主键
（例如 `(ZoneId, UserId, Seq)`）只是占位符多几个。别的表要定义自己的分组类型，
不要复用物品的 `(userId, 整份状态)` —— 复用会让「按什么回滚/报告完成」被一个不相干的键绑住。

**分库分表已实接（2026-11-30，P2-2）**：路由抽成 `UserShardRouter`
（`targetOf(userId)` + `databaseFor(targetId)`），`ItemSnapshotSource` 的
**读（load）与写（write）共用同一个判断** —— 这不是预留接口，而是正确性要求：
两处各写一遍分片算法，迟早出现「读 A 库、写 B 库」，那时余额像凭空变化而两边日志都正常。
`write` 先按目标聚合：**同库同表合成一条语句、跨库各一条**（不能跨库合成，那是不同连接）；
跨分片当前**串行**执行（并行要另配线程池，且失败语义要从「已写到第几块」扩成
「哪些目标已完成」）。
三个实现：
<ul>
<li>{@code SingleUserShardRouter} —— 单库单表（`ItemStoreConfig` 只配 `url`）的默认实现；</li>
<li>{@code DbGroupShardRouter} —— 按工作区库组分片（2026-12-01 接线，2026-12-04 起只给
  account / config / warzone 这类仍由库组选库的表用）：目标标识 = `&lt;库别名&gt;.&lt;表名&gt;`，
  库由 `DbGroup.getDb(分片键)` 选、别名由 `DbManager` 解析；数据层是 `DbSqlExecutor`。
  **玩家资产不再走它**：`ItemStoreConfig` 的 `dbGroup=&lt;库组名&gt;` 键已于 2026-12-04 退出，
  配了会在启动期失败（玩家资产的路由形态由组合根固定为 `zone-prefix`，见 §4.4a）；</li>
<li>{@code FunctionUserShardRouter} —— 自定义算法时用（两个函数即可表达），
  适配器是同一个 `DbSqlExecutor`；</li>
<li>测试用匿名实现（见下）。</li>
</ul>
判据：`DbGroupShardRouterTest`（纯函数）+ `DbSqlExecutorTest`（真库）+
`ItemShardRoutingTest.dbAdapterRoutesAndReadsThroughTheSameShard()`（真库两库，
与 `Jdbc` 通路的落点逐条对齐）+ `ItemShardRoutingViaResourceDbTest`（**真资源库 + 真玩家库**，见下）。
1:1 敏感性：把 `targetOf` 改成恒返回 `shardA.user_item` → 恰好 2 条红
（路由断言 + 落点断言）；让 `ItemStoreConfig` 忽略 `dbGroup` →
`itemStoreConfigRejectsTheRetiredDbGroupKey` 一条红。

### 4.4a 把物品挂到玩家库组（部署步骤，2026-12-01 验证）

物品是玩家个人资产，最终形态是**和玩家数据同库同分片**（一个 `userId` 一个分片键），
不是另起一套物品分片。三步都是部署侧动作：

1. **资源库放行库组**：`resourceconf` 里 `ConfType=dbGroup / ConfKey=availableDbGroups`
   要包含 `user`（代码默认只有 `resource`）。基线值已是
   `resource,config,account,user,zone,zonelog,userlog,warzone,channel,sdk,battle,gm,gmlog,stat`；
   同时 `LogicDbSource` 要有 `user` 组到玩家库的映射（本地基线：`user` → `user_0_0` → 物理库 `user`，
   算法 `IdSegmentHashDbGroup`）。
2. **每个玩家库建三张表**：`user_item` / `user_item_ledger` / `user_item_command`
   （`db/schema/20-user_z.schema.sql` 的前三张）。三张表都按 `userId` 经同一个路由落库组 ——
   流水与命令记录也带 `UserId` 查询条件，所以它们跟着玩家走，不留在单库。
3. **物品库配置**（`-Dcom.zyd.game.itemStoreConfigPath` 指向的文件，或在 `msConfig.xml` 里配
   `ItemStoreConfigPath`）：
   - **路由形态由组合根决定（2026-12-12 起不再是配置项）**：生产进程固定按 `userId` 的十进制区号
     前缀落 `user_z<originZoneId>`，`url` **可以省**（本进程不为单库开池，路由表与实例地址来自资源库）；
     本地示例见 `%LOCALAPPDATA%\platform-item-store.properties`；
   - **`routingMode` 已退出（2026-12-12）**：配了会在启动期抛并说明生产固定 `zone-prefix`；
   - **`dbGroup=<库组名>` 已退出（2026-12-04）**：配了同样在启动期抛。静默忽略会让部署方以为
     还在按库组分片，而实际全在单库。

**证据**：`ItemShardRoutingViaResourceDbTest`（`-Dplatform.resource.db.properties` 指向资源库）
在本机实测通过 —— 资源库 → `DbManager` → `user` 组 → `DbGroupShardRouter`
（目标 `user_0_0.user_item`）→ 写入后用玩家库的 `Db` 直接读回；
另有 `itemStoreConfigRejectsTheRetiredDbGroupKey` 验证 `dbGroup` 键被响亮拒绝。
缺 `user_item` 表时该用例**跳过并说明**（那是部署没做完，不是代码错）。
（那是部署没做完，不是代码错）。

判据：`ItemShardRoutingTest`（真实 MySQL，两个独立测试库 `platform_test_item_shard_a/_b`，
按 `userId % 2` 路由）3 条：
① 两个用户在 A、一个在 B → 各自落到自己的库，且**另一库里查不到别人的用户**；
② 写进 B 的用户必须能从 B **读到**（读错库会得到空状态）；
③ 把 B 库的表删掉 → 抛 `SnapshotWriteException`，`completedKeys()`**只含 A 库那个用户**，
且 A 库那笔确实已在库里。
1:1 敏感性：把 `write` 的路由换成固定目标 → 三条全红。

**切块单位必须等于「报告完成的单位」**：一条多行语句要么全成、要么全不成；两条语句之间失败就是
「前一条已提交」。物品按「用户」报告完成，所以按用户切块；把同一个用户的整份状态切到两条语句里，
第二条失败时这个用户是「完成还是没完成」就说不清（绝对值重写虽然幂等，但会多写一次，且报告失真）。

**失败必须精确到「哪些用户已落库」**：整批可能被切成多条语句，中途失败时前面的语句已提交。
所以失败一律抛 `SnapshotWriteException`（带 `completedKeys()`），调用方只把<b>没写成功的用户</b>
保持脏 —— 绝对值语义下下一轮重写整份，不会重复累加；把已成功的也标脏只会白写一次。

**代价**：进程崩溃最多丢「间隔 + 节拍」内的变更（默认 1.2 秒）；关服时若库不可用，
数据在兜底文件里（不会丢，但需要下次启动才能补）。

### 4.5 第十二个 `-D`（可选）：玩家邮箱（`com.zyd.game.mailStoreConfigPath`，2026-11-30）

GM 发信只写 `platform_gm`.`user_mail_outbox` 一行，**不碰库存、也不持有玩家分片凭据**；
离线投递器 `MailOutboxDeliverMain` 按 `userId → 原始区号 → user_z*` 把它落到玩家分片
（`user_z<originZoneId>.user_mail`）；玩家点「领取」时游戏服才加物品
（命令身份 `mail:<userId>:<mailId>`，由 `user_item_command` 判重）。协议在
`game-platform/proto/com/zyd/game/gameserver/user/mail/mail.proto`（cmd `90_2_0/1/2` = 列表 / 标记已读 / 领取），
表结构见 `game-platform/db/schema/20-user_z.schema.sql`（玩家分片）与 `schema/13-platform_gm.schema.sql`（outbox），
清单见 `docs/reference/database-schema.md` §4.6f。

**投递是运维步骤，不会自动发生**：GM 写完 outbox 后，邮件仍在 GM 库里。要用
`com.zyd.game.gameserver.ops.mail.MailOutboxDeliverMain --gm-db=… --resource-db=… --apply`
（缺省 dry-run）才会落到分片；**每人邮箱上限（默认 500 封）是懒删除**：投递成功后按发送时间
最早删「附件已领取 / 无附件」的邮件，未领取的附件邮件不删（全是这类时超过上限也照旧保存）；
「投递前已过期」同样在投递器里判。
跑法与退出码见 `docs/reference/user-guide.md` §3.7。

**两个执行点，领取必须跨过去**（本节最容易被忽略的一条）：引擎把入站命令分发到
**会话 lane**（`MessageAsynHandler#handleRequest` → `SessionRequestLane`），而 GM 直发走
**用户 Actor**（`UserItemWriteGate`）。「会话串行 ≠ 用户串行」—— 两者同时改同一个用户的余额
就会破上限或让命令记录重复。所以：

- 列表 / 标记已读就在会话 lane 上做（只读或单条条件 UPDATE）；
- **领取**经 `MailboxService.SerialRunner` 投到该用户的串行上下文，与 GM 直发排同一个队。
  实现在是 `MailboxService.defaultSerialRunner()`：Actor 可用 → 投递并等结果；不可用 → 就地执行。

**为什么不能无条件「投递并等待」**：`UserSerialDispatch` 的回落那一级是**会话 lane 本身** ——
从 lane 内部再投给它并等待，后投出的任务要等当前任务返回才可能执行，于是**自我阻塞到超时**。
所以 `UserSerialDispatch.actorAvailable()` 把那个判定透出来，让调用方选「投」还是「就地跑」。
判据：`MailboxServiceTest.claimRunsInUserSerialContext`（去掉闸门 → 红）。

**领取顺序是「先发物品、后标记已领取」**：反过来在「标记成功、发放前崩溃」时会变成
「邮件显示已领、物品从没到账」且不可自愈；现在这个顺序下重试被命令判重挡下，结果自愈。
超时（等 Actor 超 1.5 秒）回 `outcome=CLAIM_UNKNOWN`，让客户端按同一封邮件重试 —— 不能折成
`CLAIMED`（可能还没发），也不能折成 `NOT_CLAIMABLE`（玩家会以为奖励飞了）。

**未启用时的形态**：没配邮箱库（或物品写服务不可用）时三条命令照样注册，回
`status=mailDisabled`，启动日志 `邮箱未启用：<缺什么>`。刻意不让它启动失败：
邮箱只是资产的入口之一，起不来不该拖住登录、战区、跨服与 GM 直发。

**读的代价与积压无关（2026-11-30 改）**：待落库是两层索引 `(用户, 类型) → (定义 → 增量)`，
`read` 只碰该用户那一层。实测（JDK 25，本机，纯内存）：10 万条待落库时一次读 **0.1 µs**；
改之前是**扁平 map + 全量遍历**，同样条件下 **2.35 ms**（1 万条 116 µs、1 千条 5.3 µs）——
而扣减路径每次都要读，所以积压越多、每笔物品操作越慢。
写入走 `compute`、换出走 `remove`：两者对同一组互斥，避免「拿到内层 map 之后被摘除」而丢掉增量。

**回溯用的日志**（都在 `MainLogger`，前缀 `<Flush>` / `<ItemStoreExtension>`）：

| 场景 | 级别 | 内容 |
|---|---|---|
| 每轮刷了东西 | INFO | `item 刷库 N 条（balance=… command=… audit=…）耗时 M ms` |
| 刷库失败 | WARN | `item 刷库失败（第 K 次连续失败，待落库 N 条，耗时 M ms）：原因` |
| 失败后恢复 | INFO | `item 刷库恢复：期间失败 K 次，本次写入 N 条，耗时 M ms` |
| 积压超过 3 秒 | WARN（每 3 秒一条） | `item 有待落库内容积压 Nms：M 条（崩溃会丢这些；库可能不可用，或间隔配得比写入慢）` |
| 间隔被改 | INFO | `item 刷库间隔 1000ms → 3000ms（崩溃最多丢 3000ms 内的变更）` |
| 配置值不合法 | WARN（同一坏值只记一次） | `运营参数 item.flushIntervalMs=abc 不是整数，按默认值 1000 毫秒执行` |
| 关服排空成功 | INFO | `关服排空完成：K 轮，全部已落库` |
| 关服排空失败 | ERROR | `关服排空失败（K 轮后仍有 N 条未落库：原因），已落盘 N 条到 <绝对路径>（下次启动自动补写）` |
| **刷库卡住** | ERROR（每分钟最多一条，由独立的看门狗任务打） | `刷库这一轮已经跑了 N ms 还没结束（阈值 10000ms）。调度是 WithFixedDelay：上一轮不结束就不会有下一轮，积压告警也在这一轮里、同样不会报。待落库 M 条仍在内存里（崩溃会丢）…` |
| 启动补写 | WARN / ERROR | 补上则 WARN（含条数），补不上则 ERROR（含未知模块、失败模块、文件路径，并明确「处理完前不要手工删它」） |

**`print_info` 里多一行 `flush:`**：`item[intervalMs=1000 pending=0 flushes=120 failures=0
lastTookMs=8 lastFlushAtMS=…]`；`reload_config` 的应答末尾也会追加 ` flush[…]`。

**判据**：启动日志 `<ItemStoreExtension> write-behind 已启用：节拍 200ms、模块 [item]`；
没配物品库时整段不出现（`flush:disabled`）。

**GM 发放不再同步刷库（2026-11-30 用户定）**：`user.item.grant` 与游戏内写入走**同一个节奏**
（游戏服的 write-behind 周期任务），没有「回 `COMMITTED` 前先落盘」的旁路。
判据：`UserItemRuntime` 上没有 `flushNow()`、`PeerItemGrantOperation.bind` 没有第 4 个参数
（两条都有用例用反射钉住，防止被顺手加回来）。

代价与它被什么覆盖：`COMMITTED` 的含义是「**已在内存中生效**」，不是「已写库」——
进程崩溃最多丢「刷库间隔 + 节拍」（默认 1.2 秒）内的变更，**正常关服不丢**（排空 + 落盘兜底）。
那个崩溃窗口由「崩溃窗口对账脚本」（待办）覆盖，不靠同步刷库。

**为什么撤掉同步刷**：它让 GM 与游戏内出现两条写路径，而两条路径的「什么时候刷、失败怎么算」
语义必须各自解释；换来的只是把 1.2 秒的窗口缩到 0，且只在 GM 这一条路上。用户判断：
一个节奏比一个更小的窗口更重要。

**一份写缓存只能有一个周期任务**（2026-11-30 加固）：注册点只有 `ItemStoreExtension`
一处，且注册前拒绝「已经有了」；`FlushRuntime.install` 重复安装抛；
运行期自检 `tickGapMs`（真实 tick 间隔）——明显小于节拍（`TICK_MS/2`）就 WARN
「疑似有第二个周期任务在驱动同一份写缓存」，`print_info` 的 `flush:` 里也能看到这个数。

**「上一次刷库没结束，下一次又开始了」不会发生**：调度用 `WithFixedDelay`
（`SimpleScheduleManagement` → `scheduleWithFixedDelay`），语义是「上一轮**结束后**再等一个节拍」，
所以同一任务的两轮永不重叠。一次刷库耗时超过间隔时，实际节奏退化成
`max(间隔, 刷库耗时) + 节拍` —— 这是天然的背压，不会堆积任务。

代价是**卡住就停**：一次刷库卡在 JDBC 上（网络断了但 socket timeout 没配）等于整条周期任务停了，
而积压告警本身就在那一轮里、也不会再报。所以另起一条**看门狗任务**（5 秒一次、只读状态、
不刷库）：`FlushRegistry.stalled()` 发现这一轮已跑超过 10 秒就打 ERROR（每分钟最多一条），
`print_info` 的 `flush:` 里同时出现 `tickRunningMs=`。处置是运维查库或重启
（重启前先看兜底文件，因为内存里的条目会丢）。

**判据**：启动日志 `<ConfigTablesInitial> 已装载内容表（snapshot=xxxxxxxxxxxx，currency 188 行、stuff 15 行，目录 …）`；
没配时是 `<ConfigTablesInitial> com.zyd.game.configDir 未配置，本进程不加载内容表配置`。
清单里少一张表（例如只拷了 `item_tbcurrency.json`）也是启动失败 —— 两张表都要在。

**热更**（不重启换一份产物）：

```
reload_tables <目录或 zip>            只换内存（重启回退）
reload_tables <目录或 zip> persist    换内存 + 落盘到本进程的配置目录
reload_tables check <目录或 zip>      只校验
```

校验全部通过才安装，失败保留旧配置。

**产物怎么来**（在开发机上）：

```powershell
cd game-platform
java -cp "tools\config-export\target\classes;<依赖>" com.zyd.game.config.export.LubanExportMain `
     --luban="<Luban.exe>" --conf="export\luban\luban.conf" --out="common_conf\server"
```

完整参数与加表流程见 `game-platform/export/luban/README.md`。产物目录是 `game-platform/common_conf/server`，
部署时整目录拷到 `<deploy>\config\content`。

### 4.6 第十三个 `-D`（可选）：actor 额度扩容落库（`com.zyd.game.permitExpansionLogConfigPath`，2026-12-08）

actor 的模块额度可以**按运行观测自动扩容**（模块覆写 `modulePermitExpansionPolicy()` 才生效；
判据是本周期被额度挡回去的次数 `denied > 0`）。每次扩容写一行 `platform_gm.actor_permit_expansion_log`，
**GM 只读**：`GET /api/gm/actor-permits/expansions`。

**不设这个 `-D` = 不落库**（扩容本身照常工作，只是 GM 里查不到记录）。配了就必须有效：
文件不存在、缺 `url`、键名写错 → **启动失败**（静默不落库比不落库更难查）。

**2026-12-12 起也可以不写 `-D`**：在 `msConfig.xml` 里配 `PermitExpansionLogEnabled=true` 即可
（默认关）。此时 `url` 未配就按 `Resource_URL` 推导 `platform_gm`（同实例、只换库名），
账号/口令沿用 `Resource_*`，节点 id 回落 `NodeId` —— 本地开发零参数。推导不出来会明确失败，
不会静默不落库。显式 `-D` 仍然优先，properties 形态如下：

```properties
# actor-permit-expansion.properties
url=jdbc:mysql://127.0.0.1:3306/platform_gm?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC
user=<部署方提供的用户>
password=<部署方提供>
nodeId=zone-1
```

**为什么单独一个池**：这张表在运营库（`platform_gm`），而物品 / 邮箱在玩家分片；
混用会让「GM 库连不上」波及玩家资产写入，而这条链路的全部价值只是观测。

**写入边界**（排障时要知道）：写库在专用线程上批量进行，队列满或库长期不可用就**丢弃并计数**，
绝不阻塞 actor 的周期上报线程。所以「GM 里少了一条扩容记录」有两种可能 —— 真没扩，
或落库被丢；后者会打限流 WARN（日志器线程名 `actor-permit-expansion-log`）。

配置键细节见 `docs/reference/user-guide.md` §3.6，表结构见 `docs/reference/database-schema.md` §4.6d。

### 4.7 可选模块的 XML 键（`msConfig.xml`，2026-12-12）

不写任何 `-D` 时，这些键替代对应的属性（显式 `-D` 永远优先）。默认全部注释掉 = 不启用：

| XML 键 | 替代的 `-D` | 说明 |
|---|---|---|
| `ItemStoreConfigPath` | `com.zyd.game.itemStoreConfigPath` | 指向物品库 properties 文件 |
| `MailStoreConfigPath` | `com.zyd.game.mailStoreConfigPath` | 指向邮箱库 properties 文件 |
| `PeerServiceListenPort` | `com.zyd.game.peer.serviceConfigPath` 里的 `listenPort` | 互调服务端监听端口（0 = 系统分配） |
| `PeerUserCallPeers` / `PeerUserCallDeadlineMs` / `PeerUserCallToken` | `com.zyd.game.peer.userCallConfigPath` | 按用户投递的兜底候选 / 超时 / 口令 |
| `PeerReloadBroadcastPeers` / `PeerReloadBroadcastDeadlineMs` / `PeerReloadBroadcastToken` | `com.zyd.game.peer.reloadBroadcastConfigPath` | 配置刷新广播 |
| `PermitExpansionLogEnabled`（+ `PermitExpansionLogUrl` / `User` / `Password` / `NodeId`） | `com.zyd.game.permitExpansionLogConfigPath` | 扩容落库；`url` 缺省按 `Resource_URL` 推导 `platform_gm` |

写法示例：

```xml
<KeyValueBatch>
  <PeerServiceListenPort>60210</PeerServiceListenPort>
  <PeerUserCallDeadlineMs>2000</PeerUserCallDeadlineMs>
  <PermitExpansionLogEnabled>true</PermitExpansionLogEnabled>
</KeyValueBatch>
```

**不启用就不写**：这些键都没有默认值，缺键 = 模块不启用（与「不配 = 不提供」的既有口径一致）。
配了就必须有效：值非法会让对应模块在启动期失败并指名键名。

### 4.8 Prometheus 指标出口（可选，2026-12-17）

主服可以直接被 Prometheus 抓取，**不是** Spring Boot Actuator：进程内置一个只服务
`GET /metrics` 的 JDK HTTP 服务，输出 Prometheus 文本（Micrometer 1.18.0 +
`micrometer-registry-prometheus`）。

默认**关闭**。两种等价配置方式（`-D` 优先于 XML）：

| 配置 | `-D` | `msConfig.xml` 键 |
|---|---|---|
| 端口（必填才启用；`0` = 系统分配，仅测试） | `com.zyd.game.metrics.port` | `MetricsPort` |
| 绑定地址（默认 `127.0.0.1`） | `com.zyd.game.metrics.bindAddress` | `MetricsBindAddress` |
| 发布组标签（可选，空 = 不输出；`[A-Za-z0-9_.-]{1,32}`） | `com.zyd.game.metrics.releaseGroup` | `MetricsReleaseGroup` |

XML 示例：

```xml
<KeyValueBatch>
  <MetricsPort>9100</MetricsPort>
  <!-- 只在需要跨机抓取时改成内网地址，并用防火墙限定来源 -->
  <MetricsBindAddress>127.0.0.1</MetricsBindAddress>
  <!-- M3：进程组发布组标签；默认不配 = 不输出 release_group，保持旧 series 不变 -->
  <MetricsReleaseGroup>canary-a</MetricsReleaseGroup>
</KeyValueBatch>
```

`release_group` 说明（M3 §4.2）：配置后该进程导出的全部指标（业务指标 + JVM 指标）都带
`release_group="<组名>"`；组名非法会在启动期失败并指名配置项。该值在启动时固定，同进程换组需重启。
生产部署优先在 Prometheus 抓取侧标签（`deploy/monitoring/targets/game-server.yml`）声明
`release_group`；若进程侧与抓取侧同时配置，Prometheus 以抓取侧为准（进程侧会重命名为
`exported_release_group`），因此两处应保持一致。

启动成功日志：

```
<MetricsRuntime> Prometheus 指标出口已启动：http://127.0.0.1:9100/metrics（release_group=canary-a，抓取前自动同步自有计数序列）
```

抓取示例：

```powershell
Invoke-WebRequest -UseBasicParsing http://127.0.0.1:9100/metrics
```

**安全红线**：该端点没有鉴权，会暴露在线会话、调度作业、RPC 方法与内部配置刷新情况。
默认只绑回环地址；跨机抓取时绑**内网网卡**，用安全组/防火墙只允许 Prometheus 来源，
**绝不能直接暴露公网**。同一台机器多开主服时，每个进程必须用不同端口。

主要指标（完整命名以代码 `monitor/LegacySeriesBridge.java` 与
`MicrometerEngineMetrics.java` 为准）：

| 指标 | 用途 |
|---|---|
| `game_engine_sessions_active` | 当前活跃会话（Gauge；持续为负说明开关路径不平衡） |
| `game_engine_inbound_frames_total{msg_type}` / `..._bytes_total` | 入站帧与流量 |
| `game_engine_request_duration_seconds{msg_type,success}` | 请求分发耗时（count/sum，不含异步业务执行） |
| `game_engine_requests_rejected_total` | 背压拒绝；非 0 先查会话邮箱额度与下游变慢 |
| `game_engine_compressed_frames_total{result}` | 压缩帧接受/拒绝；拒绝非 0 说明对端实现有问题 |
| `game_engine_cleartext_cmdpb_requests_total` | 未压缩 CmdPb 请求，用于看客户端升级率 |
| `game_scheduler_submitted_total{job}` / `..._finished_total` | 各作业提交/完成速率与堆积 |
| `game_scheduler_running_seconds_total` / `..._async_delay_seconds_total` | 调度耗时与异步延迟 |
| `game_rpc_calls_total{service,method}` / `game_rpc_call_failures_total{status}` | 跨进程调用量与失败状态码 |
| `game_config_reload_rounds_total{cache}` | 配置刷新轮数；长期不涨 = 周期任务停了 |
| `game_config_reload_failures_total{cache}` | 配置刷新累计失败（直接读缓存） |
| `jvm_memory_used_bytes` / `jvm_gc_*` / `jvm_threads_live_threads` | JVM 标准指标 |

**怎么确认不是「端点活着但没数据」**：登录/心跳后 `game_engine_inbound_frames_total`
与 `game_engine_request_duration_seconds_count` 应增长；`reload_config` 后
`game_config_reload_rounds_total{cache="common"}` 应增加。GM `print_info` 的
`counters.*` / `rpc.*` 行保持原样，可与 Prometheus 读数交叉核对。

Prometheus 抓取配置示例（每台主服一个 target）：

```yaml
scrape_configs:
  - job_name: game-server
    metrics_path: /metrics
    static_configs:
      - targets: ["10.0.0.11:9100", "10.0.0.12:9100"]
```

本次只交付端点与指标；Grafana 看板、告警规则与服务发现属于后续部署工作。

**部署侧配置（2026-12-18 已落地一部分）**：仓库根的 `deploy/monitoring/` 提供了 Prometheus 抓取配置、
主服告警规则、Alertmanager 路由与 Grafana 总览看板，`docker-compose.yml` 里是 `monitoring` profile
（`docker compose --profile monitoring up -d`）。**仍未做**：真实的通知渠道、服务发现（静态 target 起步）、
生产环境的 Prometheus/Grafana 部署。说明与告警口径见 `deploy/monitoring/README.md`。

## 5. 启动与判据

**用 `mainserver/src/main/dist/mainserver.bat`（Linux 用 `mainserver.sh`）启动**，它把下面那串
`-D` 与 `-cp` 都拼好了；手写 `java @argfile` 只在排查时才需要（见 §5.3）。

```powershell
# 部署根布局见脚本头部与 platform-results/2026-11-16_launcher-script/README.md §1
mainserver.bat
```

脚本认的环境变量：`JAVA_HOME`（必须是 JDK 25）/ `MS_HOME` / `MS_WORKSPACE` /
`MS_ENGINE_CONFIG` / `MS_PROTO_ROOT` / `MS_JAVA_OPTS`。

**成功的五条判据**（缺一条都别当「起来了」）：

| 判据 | 期望 |
|---|---|
| 启动日志 | 有 `基础设施初始化完成`、`<UserExtension> user 端口已安装`、`<EngineAdminExtension> 管理通道已就绪，共 16 条命令` |
| 失败退出 | 引擎启动失败（如缺驱动 / 数据库连不上 / 端口占用）时进程退出码为 `1`，并先完成基础设施回滚 |
| 区服 | 有 `区服加载完成 hostPort=… 本机区服=N 个 [..] 库里区服=M 个`，且 **N 与你预期一致**（N=0 时同一行会追加诊断并升为 WARN，见 §5.1） |
| 端口 | 配置的 `tcpServerPort` 可连 |
| 登录 | 真实客户端登录回 `resultConst=1` 且 `userId>0` |
| 管理 | `print_info` 回 `resultCode=1`、正文里有 `userOnlineCount` |

### 5.1 区服那行怎么读

```
<ZoneManager> 区服加载完成 hostPort=192.168.60.166:60201 本机区服=2 个 [18, 19]
本机合服单元=2 个 [18, 19] 库里区服=37 个 库里合服单元=37 个 心跳周期=5000ms
```

- **本机 vs 库里两组计数都要看**：只有本机计数时，「库里 0 个」与「库里有 37 个但都不属于本机」
  看不出区别，而这正是最常见的两种误配；
- `hostPort` 是**归属判断实际用的地址**（来自 `msWorkspaceConfig.xml`，不是 `engine.yaml`）；
- 本机 0 个时同一行会带上诊断并升为 WARN，三种原因分开说：
  库里没有 `IsUsing` 行 / 区服都还没到运行期（**正常**，开服前部署）/ 运行中的区服但
  `HostPort4MainServer` 都不等于本机（**配错了**，会把库里现有的全部取值列出来给你比对）；
- 心跳周期按库里配置，`5000ms` 是本环境的取值。

> 这行是 2026-11-13 加的：此前成功路径**一行日志都没有**，于是上面三种原因在日志里长得一样，
> 后两种只有登录时才暴露（回 `PARAM_ERROR(101)`，日志干净）。证据见
> `platform-results/2026-11-13_zone-startup-summary/`。

### 5.2 想确认「热更真的在跑」时

热更周期 60 秒，**配置没变时成功的一轮不打任何日志**（这是对的，否则每 60 秒一条噪音）。
要确认它跑没跑，用开发探针保持一段时间再关服：

```powershell
# args.txt 里加一行
--hold-seconds=75
```

判据是两行：`ZONE_LOAD_ROUNDS_GAINED 1`（轮数涨了）与 `ZONE_IDENTITY_STABLE true`
（配置没变时**同一个 `Zone` 实例被保留** —— 重建会让在线用户与服级变量全部丢失，
而日志里只有成对的 create/destroy，很容易被当成正常刷新）。
`ZoneRuntimeCoordinator#getLoadRoundCount()` 只统计**成功**的轮次：
`轮数不涨 + 有 ERROR` = 每轮都失败，`轮数不涨 + 没 ERROR` = 调度器根本没跑。

### 5.3 手写 `java @argfile`（只在排查时用）

脚本不在手边、或要精确控制某个参数时：

```powershell
java '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' @argfile
# argfile 内容（一行一个参数，**路径用正斜杠**：引号内反斜杠是转义）
#   -cp
#   <classpath>
#   -Dcom.zyd.game.engine.configPath=...
#   ...
#   com.zyd.game.gameserver.ServerLauncher
```

classpath 用
`mvn -o -pl mainserver dependency:build-classpath -Dmdep.outputFile=cp.txt -Dmdep.pathSeparator=;`
现生成，并**把本仓库各模块的 `target/classes` 前置** —— 否则会命中本地仓库里上次 install 的旧 jar
（现象是 `NoClassDefFoundError` 指向一个早已搬走的包）。

自有引擎下 `print_info` 的 `sessionNewCount` / 两个直接内存项会显示 `-1(n/a)`、
`jobWorkersLoad` 显示 `n/a` —— 这是**「没有这项统计」**，不是 0（见 §7）。

## 6. 回滚

**只有一条路：用旧部署**（原来的 `pjc5-mainserver` jar + `msadmin.bat`，本次一个字都没改）。
所以**回滚 = 不切部署脚本**，不需要碰二进制也不需要碰配置。

> **外部引擎路径已于 2026-11-16 下线并移除**：入口只起自有引擎，历史上的引擎选择参数
> 会被当作普通参数忽略，**不会**切回外部引擎。所以**不要把它当回滚开关** ——
> 传了它进程照常起来、日志干净，跑的还是自有引擎。
>
> 下线前的实测记录：本二进制 + 生产 `msConfig.xml` 跑外部引擎缺约 84 个外部工程的类
> （`platform-results/2026-11-16_rollback-check/`）；换成只引用本工程类的配置能起
> （`platform-results/2026-11-16_mixed-parity/`）—— 但那条路已不再提供。

### 6.3 切换时不要动那两份 XML

`msConfig.xml` + `msWorkspaceConfig.xml` 是**业务**配置（区服/端口/DB/Redis 都从这里读），
自有引擎下仍然要用；它们同时是 6.1 那条回滚路径的输入，**不要改也不要删**。

### 6.4 外部引擎路径的退出进度（2026-11-16 用户口径）

**这条路径是过渡件，不是长期资产。** 进度：

| 步骤 | 状态 |
|---|---|
| ① 入口下线（删引擎选择参数、缺省引擎常量与启动前置检查） | ✅ **已完成 2026-11-16** |
| ② 加「登录只走 lane」的守卫用例 | ✅ **已完成 2026-11-16**（`UserLoginLaneOnlyTest` 4 条） |
| ③ 删 userjob / RMI 整块 | ✅ **已完成 2026-11-16**（见下方「第 ③ 步实际删了什么」） |
| ④ 删外部 dbconnector 的 SPI（T06） | ✅ **已完成 2026-11-17**（见下方「第 ④ 步」） |
| ⑤ 删 `MyServerObserver`、`DevExtensionObserver` 与外部引擎测试样例 | ✅ **已完成 2026-11-17**（见下方「第 ⑤ 步」） |
| ⑥ 删外部引擎本体与 `compat/` 的外部实现 | ✅ **已完成 2026-11-17**（见下方「第 ⑥ 步」） |

**第 ③ 步实际删了什么**（2026-11-16，`mainserver/src/main/java` 的 pjc5 import 64 行 → **1 行**）：

- `user/MyRequestExecutor`、`user/job/*` 里除 `LocalUserJob` / `LocalUserJob4User` /
  `SimpleCannotDropLocalUserJob` / `SessionHelper` 之外的整块（worker 服务、本地消费、RMI 注册门面、监控埋点）
  （其中 `LocalUserJob` 一组三个类已于 2026-12-13 删除：它们的「可丢 / 不可丢」标记已无读取方，
  见 `docs/plans/done/rpc04-task-contract-design-2026-11-23.md` §9.3 的 P1）；
- 假人登录四件套（`GlobalFake...` / `LocalFake...` / `AbstractFake...` / `UserLoginParam4Fake`）
  与 `DefaultJobSessionIdentifier` / `LocalUserSerializableJob4CloseSession`；
- `rmi` 整包（`RMIProvider` / `RemoteZoneEventService` / `RemoteZoneEventRMIServiceImpl`）；
- 外部引擎专属的 5 个探针（`XtLoginProbe` / `XtLifecycleProbe` / `XtConcurrencyProbe` /
  `XtAdminProbe` / `XtStartupFailureProbe`）与 `DevMinimalServer.startFullStack`（「全栈」档）；
- `ResultConst` 改成自包含（不再 `extends` 外部的 `pjc5.misc.constant.ResultConst`），
  `HeartbeatDbManager` 换成自有 `config/HeartbeatDb`（键名/库组语义逐项相同）；
- 登录提示文案的登记从 `MyRequestExecutor` 移到 `UserModuleLifecycle.init()`
  （此前自有引擎从未登记过，失败提示一律是 `unknown` —— 顺带修掉）。

**第 ④ 步（2026-11-17）**：删 `monitor/ServerEngineMonitorFacade` 与
`META-INF/services/...IMonitorFacade`，并从 pom 去掉 `pjc5-misc` 与 `base-schedulermonitor`
（后者只做「四个计数 + 一个时间差」，已由自有 `SchedulerJobMonitor` 取代，指标键逐字保留）。
`LegacyConstantParityTest`（比对外部常量）随外部类一起删除。
判据达成：**pjc5 import 0 行**、`dependency:tree` 里 **0 个 `pjc5-*`**。

**第 ⑤ 步（2026-11-17）**：删 `MyServerObserver`（旧引擎的生命周期适配器）、
`DevExtensionObserver` / `DevServerObserver` / `DevMinimalServer` / `RunDevMinimalServer`
（旧引擎的冒烟测试样例，只用于跑 userjob 登录链）与 `DevMinimalServerTest` / `InfraStartupTest`；
`EngineLifecycleBridgeTest` 收窄为只测 `EngineServerObserver` 的钩子映射与无参构造。
自有引擎探针共用件（`LoginClient` / `AdminClient` / `OwnEngineWorkDir`）保留。

**第 ⑥ 步（2026-11-17）：旧引擎本体与 `compat/` 的外部实现一并删除。**

| 类别 | 具体 |
|---|---|
| 依赖 | pom 去掉外部引擎本体与它的 PB / JSON 协议构件（连带三条 `netty-all` 排除块）；`dependency:tree` 里外部引擎 **0 条** |
| 旧引擎的入口绑定 | 删 `user/UserExtension`、`admin/AdminExtension`。**注意：这不是「删掉客户端入口」** —— 它们只是<b>旧引擎那一侧的绑定</b>（外部引擎的 `Extension` 基类 + 外部请求监听注解 / 外部事件）。客户端能力本身仍在：`0_0`/`0_1`/`0_2`/`0_3` 由 `user/UserCommandListeners` 承接（`@ListenCmdPbRequest`，由 `EngineRuntimeExtension` 注册），15 条 GM 命令由 `admin/AdminCommandDispatcher` + `EngineAdminExtension` 承接。守卫用例 `admin/ClientEntryPointsTest` 钉住这两份清单 |
| 其他 | 删 `MyMsgSeqGenerator`（旧引擎的序号生成器，随会话适配器一起没有调用方） |
| 端口默认值 | `AdminSupport.NOT_INSTALLED` / `SessionCloser.NOT_INSTALLED` / `PbResponseSender.NOT_INSTALLED` —— 组合根漏装端口时**抛异常**并指名该调哪个方法（不再有「外部引擎默认实现」可回落） |
| 适配器 | 删 `compat/LegacySessions` / `LegacySessionAdapter` / `LegacyIdentifierAdapter` / `LegacySessionCloser` / `LegacyPbResponseSender` / `LegacyAdminSupport` |
| 会话身份 | `User` 不再 `extends` 外部引擎的 `SessionIdentifier`（只留 `engine-api` 那一种）；`UserImpl` 删掉外部 `login(Session,...)` 重载与 `UserSessionIdentifier` 的外部分支；`UserConst` / `SimpleUserWithProp` / `ProbeSessionUser` 同步 |
| 工具 | 自有 `util/CopyAndClearList`（`ReentrantLock` + 取走即清空 + 收缩），取代旧引擎的同名工具；用例 6 条，**敏感性已确认**（去掉清空 → 4 条红） |
| 计数出口 | `monitor/EngineCounterSink` 不再转发引擎监控门面：2026-11-19 起先改为进程内聚合 + GM `print_info`；**2026-12-17 起新增可选 Prometheus 出口**（见 §4.8），GM 格式不变 |

判据：`mainserver/src/main/java` 对旧引擎的 import **0 行**、`dependency:tree` 里 **0 条外部引擎构件**、
`mainserver` **323 / 0 / 3 跳过**、全聚合 14 模块 BUILD SUCCESS（含 doclint）。
证据 `platform-results/2026-11-16_userjob-rmi-off/`。

退出时**一起删**的清单（逐条核实，别盲删）：

| 类别 | 具体 |
|---|---|
| 只服务外部引擎的适配器 | `MyServerObserver`（**已无调用方**）、`user/MyRequestExecutor`、`dev/DevExtensionObserver` |
| userjob 整块 | `com.legacy.game.pjc5.userjob.*` 与 `rmi.dto.userjob*` 的 import；连带 `misc.constant` 与 `DefaultLocalJobConsumeService`（其 javadoc 已写明「只在 `MyRequestExecutor` 构造里创建」→ 死的） |
| RMI 那一层 | `RMIProvider` / `KuRMIFacade`、`rmi.dto.event.zone`、`rmi.dto.constant`、`rmi.dto.common`、`misc.config.HeartbeatDbManager`、`misc.zone.event` |
| 外部 dbconnector 的 SPI | `monitor/ServerEngineMonitorFacade` + `META-INF/services` + pom 依赖；`EngineCounterSink` 的外部门面调用随之没有调用点 |
| 配置 | `msConfig.xml` / `msWorkspaceConfig.xml` 里的 `<ServerObserver>` / `<ExtensionFactory>` / `<ProtocolConfig>` 三段落 |

**`adjust_request_worker_size` 的现状**：`UserWorkerService` 已删，`LegacyAdminSupport` 的
`adjustRequestWorkerCount` 直接返回 `UNSUPPORTED`（`jobWorkersLoad` 返回 `n/a`），
命令层回 `EXECUTE_FAIL` + 一句「worker 数是启动期配置（handler.yaml）」的说明。
用例 `AdminSupportTest#externalSupportReportsUserJobCapabilitiesAsUnsupported` 钉住它，
避免退化成「未捕获 NPE」。

**删完的判据（2026-11-17 已达成）**：`mainserver/src/main/java` 的 `com.legacy.game.pjc5.*`
import **0 行**、`dependency:tree` 里不再有 `com.legacy.game:pjc5-*`、`MigrationBoundaryTest` 仍绿。
第 ⑥ 步（2026-11-17）之后，外部引擎构件也已不在依赖树里。

**顺序**：② → ③ → ④ → ⑤。反过来会让中间态编译不过或留下起不来的路径。

## 7. 已知差异（自有引擎已是缺省，这些差异就是**现在的默认行为**）

| 项 | 外部引擎 | 自有引擎 | 影响 |
|---|---|---|---|
| RMI / Redis 命令指标 | 有 | **关闭**（一条 WARN） | 只是没有那几项指标，RMI 注册与 Redis 读写不受影响 |
| `sessionNewCount` | 恒 0（外部侧也是硬编码） | `-1(n/a)` | 两个都不是实测值 |
| 直接内存用量 | `PlatformDependent` 读数 | `-1(n/a)` | 引擎没有访问器；补它要动 engine 模块 |
| `adjust_request_worker_size` | 生效 | `EXECUTE_FAIL` + 说明「启动期配置」 | worker 数在自有引擎里是 `handler.yaml` 的启动期配置 |
| 假用户 / 本地消费 / 跨进程任务投递 | 有（userjob） | **没有** | 本模块这两个入口当前**零业务调用方**；将来要跨进程协调按任务书 §10 的 gRPC（RPC04）做 |
| `MyDestruct`（自毁机制） | 有 | 已删除 | 它原本**零引用**，`destruct_control` 管理命令直接用 `DestructService`，行为不变 |

## 8. 入口只有一个引擎（2026-11-16 起）

任务书 §T05 的切换已于 2026-11-16 完成，随后外部引擎路径整体退出。当前状态：

- **依据**：真实进程端到端跑通（登录 / 管理 / 关服 / 区服加载 / 心跳 / 一轮热更，
  `platform-results/2026-11-13_zone-startup-summary/`）；热更「改配置 → 重建」有真实库用例
  （`platform-results/2026-11-16_zone-hotreload/`）；缺 yaml 时启动期会抛一条指名文件与回滚方式的说明；
- **回滚**：用旧部署（原 jar + 原启动脚本），不是在本二进制上加参数（§6）；
- **守卫**：启动前检查 `engine.yaml` 是否存在，缺了直接抛并指名文件（`ServerLauncherEngineConfigTest`）。

**启动前会先查 `engine.yaml` 在不在**（2026-11-13 加）：缺了它引擎不会当场报错，
而是退到默认目录 `./config/` 继续跑，最后以「端口」相关的报错失败（见 §4 第 2 条）。
现在启动期直接抛一条说明，指名缺的文件、清单位置与回滚方式 —— 这条信息是唯一的线索。
用例 `ServerLauncherEngineConfigTest` 9 条钉住它。

## 9. 验收记录

| 项 | 证据 |
|---|---|
| 生产入口 + 自有引擎跑通（登录 / 管理 / 关服 / 基础设施逆序回收） | `platform-results/2026-11-02_T05-D2/40-launcher-own/` |
| 区服加载 / 心跳 / 热更在真实进程里跑通（含「配置没变不重建」） | `platform-results/2026-11-13_zone-startup-summary/`（`run-hold.log`） |
| 外部入口回归（历史记录，该路径已移除） | `platform-results/2026-10-31_T05-C/{32,36}/` |
| 启动前置检查（`engine.yaml` 缺失时响亮失败） | `ServerLauncherEngineConfigTest` 9 条 |
| 删掉 8 个零引用类之后 | `platform-results/2026-11-02_S02-cleanup/`（用例 110/2 + 四条端到端全绿） |
| 从 `mainserver-1.0.0-dist.zip` 解压目录完成启动五判据 / `0_0` 登录 / `print_info` / 受控关服 / 三类启动失败退出码 1 | `platform-results/2026-12-26_t07-release-acceptance/`（T07 最终发行验收） |

## 10. 这份文档的边界

- 只覆盖**单进程、TCP** 的部署。多端点（UDP/KCP）、TLS、每会话密钥见
  `game-platform/docs/reference/user-guide.md` §3.3 与 `engine/copilot-instructions.md` §十九。
- 不覆盖 windowbench 压测端的连法（见 `game-platform/docs/reference/user-guide.md` §6）。
- 已知差异表是**当前状态**，不是设计目标；补齐某一项要单独排期（例如给引擎加直接内存访问器属 engine 模块）。