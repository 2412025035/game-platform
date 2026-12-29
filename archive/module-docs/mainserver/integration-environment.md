# 集成验证环境（外部依赖）与安全约束

> **2026-11-17 更新：文中的测试样例与 `Xt*` 探针已删除。**
> `DevMinimalServer.startFullStack`、`XtLoginProbe` / `XtLifecycleProbe` / `XtConcurrencyProbe` /
> `XtAdminProbe` / `XtStartupFailureProbe` 都随旧引擎路径退出。
> 当前验证走 `ops-toolkit` 的 `ServerLauncherProbe`（`LAUNCHER_OK`）、`OwnEngineLoginProbe`、
> `OwnEngineBootstrapProbe`；外部依赖（MySQL / Redis）的要求不变。本文保留为当时的实测记录。

日期：2026-10-28
相关任务：T02（最小运行闭环 / 隔离依赖的集成验证）、T04（持久化与关服排空）

## 一、用户授权

2026-10-28 14:52 用户明确：**必要的 MySQL 与 Redis 可以暂时使用迁移前（源工程）的数据库**。
这条授权解除了 T00 记录的「无外部服务 → 集成验证阻塞」中的一部分，但**不解除**下面这些约束。

## 二、实测连通性（2026-10-28）

| 依赖 | 端点 | 状态 | 证据 |
|---|---|---|---|
| MySQL（资源库） | **本机** `127.0.0.1:3306/resource`（2026-11-17 起全部本地化） | **可用**，版本 `5.7.44` | `platform-results/2026-11-17_local-resource-db/init.log`（`LocalResourceDbInitializer` 退出码 0） |
| RMI / userjob 对端 | 配置里写的是 `192.168.60.166:60211` | **该地址不可达，但不是阻塞**：`kurmi` 的 `bind` 会在**本机自建注册中心**（`LocateRegistry.createRegistry(port)`），`RMIHost` 只是写进 stub 的公告地址。实测本机 bind → lookup → unbind 全部成功，**不需要外部注册中心** | `65-t04-rmi-local-registry-probe.log` |
| Redis | **本机** `127.0.0.1:6379`（6 个逻辑别名都指向它：battle / cache / counter / map / rank / session；别名是「按用途分库」的约定，本地不必真分片） | **可用**：TCP 可连 + `PING` 全部返回 `PONG` | `platform-results/2026-11-17_local-resource-db/probe-db.log`（`ResourceDbProbe --redis` 退出码 0） |

**结论**：
- 「配置 + 资源库 + 区服 + Redis」这一段可以真实跑通了（含**加密口令解密**：
  `Resource_CipherPwd=true` 由 `dbconnector` 解密，`ResourceRoot.createInstance(...)` 直接可用）；
- **RMI 不是外部依赖**：`kurmi` 在 `bind` 时会用 `LocateRegistry.createRegistry(port)` 在**本机**
  起注册中心（2026-10-28 实测 bind/lookup/unbind 全通），所以「userjob 对端」指的是
  **跨机器的用户任务调度服务**，而不是一个必须存在的注册中心。
  在 `userFixLocationMode = true`（`MyRequestExecutor` 里写死）下，用户固定在本机、
  任务由本地 `localJobConsumerService` 消费，**不需要远端 userjob 服务**。
- 仍待验证：`RMIPort`（配置里 60211）在本机是否空闲；`RMIHost` 建议改成 `127.0.0.1`
  （否则 stub 公告的是 `192.168.60.166`，单进程测试里通常无害，但会让排查变复杂）。

## 三、怎么复核（手工工具，不进构建）

`ops/ResourceDbProbe`（`main` 入口，只读、不打印口令；2026-12-03 起随 `ops-toolkit` 模块交付）：

```powershell
Set-Location 'G:\c5001D_JDK21\game-platform'
mvn -B -o -pl ops-toolkit dependency:build-classpath -Dmdep.outputFile=target\cp.txt
# classpath 很长，必须走 argfile（命令行会超 32K）
@(
  '-cp', "ops-toolkit\target\classes;$(Get-Content ops-toolkit\target\cp.txt -Raw)",
  'com.zyd.game.gameserver.ops.ResourceDbProbe',
  '--workspace-config=..\server\pjc5-mainserver\src\main\config\msWorkspaceConfig.xml'
) | Set-Content target\probe.args -Encoding UTF8
java "@target\probe.args"
```

> 不写 `--workspace-config` 时读工作目录 `ops.properties` 的 `configDir` / `workspaceConfig`
> （模板 `ops-toolkit/ops.properties.example`）。

成功时输出 `DB_OK version=8.0.36`；退出码 0。失败时退出码 1 并把异常栈打到 stderr。

## 四、安全约束（使用这套库时必须遵守）

1. **只读优先**：探针与集成用例只做 `SELECT`；任何写操作（登录会写 `AccountDAO.incAccountLogin`、
   `UserMarkDao.incDailyLoginCount`、`UserOnlineRecord.save`）必须明确说明并限定在测试账号上。
2. **不复制凭据进 `game-platform/`**：口令只存在于源工程的 `server/pjc5-mainserver/src/main/config/`，
   工具通过 `--workspace-config=<路径>` 读取，仓库里不新增任何主机/账号/口令。
3. **不导出用户数据**：日志与结果文件里只出现版本号、计数、耗时；不打印昵称、账号、IP 等。
4. **不把「能连上」当成「验证通过」**：连上库只证明配置与网络，不证明登录、保存、重连。
5. 该库是迁移前的数据，**可能被其它进程使用**：写操作用测试账号并尽量限定在专用区服/账号。

## 五、下一步（T02 第二阶段的最小路径）

按「每步都能单独判断成败」的顺序（✅ = 已完成，日期 2026-10-28）：

1. ✅ **读区服资源**：`ResourceDbProbe --resources` 读出 37 个区服 / 37 份资源（库名、6 类 Redis 节点名、用户库组、24 个战区 tag）。
2. ✅ **连业务库**：`DbConfigInitial` 在基础设施链里已建好库组与连接池（`CounterProvider` /
   `ObjectStorageProvider` 随后就用这些库组注册了计数器与对象存储，实测无异常）。
3. ✅ **Redis**：6 个节点 TCP 可连 + `PING` 返回 `PONG`（`--redis`）。
4. ✅ **userjob/RMI**：`kurmi` 的 `bind` 在本机自建注册中心（实测 bind/lookup/unbind 全通），
   而 `userFixLocationMode=true` 让用户固定在本机、任务由本地消费 —— **不需要远端 userjob 服务**。
   待确认：`RMIPort` 在本机是否空闲（配置里 60211）、`RMIHost` 是否改成 `127.0.0.1`。
5. ⬜ 上述都通之后，才谈「启动 → 登录 → 一次无玩法请求 → 断线重连 → 注销保存 → 受控关闭」。

## 六、本轮已经落地的部分

- `dev/ResourceDbProbe`：资源库连通性探针（`--zones` 时还会加载区服），可重复执行。
- **实测：区服加载成功，`ZONES count=37`**（只打印 zoneId / 名称 / resourceId，不读用户数据）。
  证据：`platform-results/2026-10-28_T00-baseline/53-t04-zone-load-spi.log`。
- 未改动任何生产启动路径：探针只在手工调用时执行，`DevMinimalServer` 仍然不连库。

### 6.3 基础设施链（历史记录；当前入口为 `EngineServerObserver`）

当时新增 `gameserver/MyServerObserver`（**只做基础设施**，不含任何 zz 玩法初始化；该类后来已删除）：

```
ResourceRoot.init()
  → ConfigInitialManager.initial()   // 工作区配置 → 库组/连接池 → Redis → 计数器 → 对象存储
                                     //   → 调度 → 公共配置缓存 → 异步日志 → RMI
  → EventService.init()              // 事件监控采样（依赖上面的调度器）
```

关闭时反序：`EventService.destroy()` → `ConfigInitialManager.destory()`（内部也是反序）→ `ResourceRoot.destroy()`。

实测（`InfraStartupTest`，退出码 0，6.4s，日志 `67-infra-it-run.log`）：9 段初始化全部成功并按反序释放。
用例默认**跳过**（需要外部依赖），显式开启：

```powershell
mvn -B -o -pl mainserver test -Dtest=InfraStartupTest `
    -Dmainserver.infra.it=true `
    -Dmainserver.workspace.config=..\server\pjc5-mainserver\src\main\config\msWorkspaceConfig.xml
```

注意：测试样例会把 workspace 配置**复制**进临时目录，只替换 `<TCPSeverPort>`（端口属于「这次运行」，
不属于环境），**不改主机与口令**。

### 6.4 全栈启动（基础设施 + 用户扩展 + xt 协议，实测通过）

`DevMinimalServer.startFullStack(...)` 在 6.3 的基础上多装配三样（都是登录链的前置）：

| 配置项 | 值 | 为什么需要 |
|---|---|---|
| `<RequestExecutor>` | `com.zyd.game.gameserver.user.MyRequestExecutor` | 按会话分片 + 内嵌 userjob 客户端（本地消费） |
| `<Extension id="0">` | `com.zyd.game.gameserver.user.UserExtension` | 登录/身份认证/踢人/会话关闭处理；`init()` 里会建 `UserManager`、`UserHandler`、防沉迷调度等 |
| `<ProtocolItemConfig type="2">` | `XtPBWithoutSeqMessageHandler` + `XtPBWithoutSeqMessageCreator` | 登录请求走 xt（PB，无序号） |
| `OfflineUserCacheSize` / `OfflineUserCacheExpiredTimeMS` | 50 / 28800000 | `UserManager` 静态初始化直接 `Long.parseLong`，缺了会 NFE |
| `ProtoDescSetPath` / `ProtoMappingPath` | 原部署 `proto/proto_desc_set`、`proto/proto_mapping` | xt 处理器加载描述符与映射 |

实测（`FullStackStartupTest`，退出码 0，6.6s，日志 `72-fullstack-it-clean.log`）：
`<Extension> start init extension(name:UserExtension id:0)` → `finish init` → 运行 → `start destroy` → `finish destroy`。

```powershell
mvn -B -o -pl mainserver test -Dtest=FullStackStartupTest `
    -Dmainserver.infra.it=true `
    -Dmainserver.workspace.config=..\server\pjc5-mainserver\src\main\config\msWorkspaceConfig.xml `
    -Dmainserver.proto.root=..\server\pjc5-mainserver\target\pjc5-mainserver-1.0.0-assembly\mainserver\proto
```

> **注意**：`proto.root` 指向的是原工程的**构建产物目录**（`target/...-assembly`）。`mvn clean` 会删掉它，
> 届时这条用例会因「proto 目录不存在」被 `Assume` 跳过（不是失败）。要长期可跑，应把 proto 资源
> 显式化到 `game-platform/` 下（T07 的「协议资源显式化」）。

### 6.5 顺带修掉的一处跨模块守卫冲突

`engine` 的 `LegacyXtNamingTest` 会扫描**整个 `game-platform/`** 的 `.java` 找外部的协议前缀。
本轮的测试样例必须在 `msConfig.xml` 里写 `...handler.xt.` 下那几个以该前缀开头的类名，于是守卫把
**消费方**也算了进来（`mvn install` 在 engine 模块失败）。

处置：把扫描范围排除 `game-platform/mainserver`，并在用例 javadoc 里写清判据 ——
守卫要守的是「engine / engine-api 自己的类型名不再用外部的前缀」，消费方写外部的类名是**必须**的。
敏感性已验证：往 engine 源码里注入一个带旧前缀的类名 → 守卫仍然失败并指出文件:行（日志 `76-xt-guard-sensitivity.log`）。

### 6.6 端到端登录（实测通过，2026-10-29）

工具：`dev/XtLoginProbe`（手写 protobuf 编解码，不依赖 protoc 生成物）。

```powershell
java -cp "mainserver\target\classes;$(Get-Content mainserver\target\cp.txt -Raw)" `
     com.zyd.game.gameserver.dev.XtLoginProbe `
     --workspace-config=..\server\pjc5-mainserver\src\main\config\msWorkspaceConfig.xml `
     --proto-root=..\server\pjc5-mainserver\target\pjc5-mainserver-1.0.0-assembly\mainserver\proto `
     --account=probe_account --zone=18
```

实测输出（日志 `89-xt-login-zone18.log`）：

```
FIXTURE_READY port=60201
SENT cmd=0_0 account=probe_account zone=18
RESP type=2 cmd=0_0 bodyBytes=100
RESULT resultConst=1 resultMsg=success userId=17000000
```

`resultConst=1` = 成功；服务端在 `UserLoginParam4Test.preprocess` 里**创建了账号与用户**
（`probe_account` → `userId=17000000`），也就是说这一步**写库**了。

### 6.7 这一路上最关键的两个坑（都已在代码里处理）

1. **端口必须与库里的 `HostPort4MainServer` 一致，否则「一个区服都不属于本机」**。
   `MainServerGlobalZoneManageListener.checkZoneConfigList` 用
   `Host:TCPSeverPort` 与 `ZoneConfig.getHostPort4MainServer()` **逐字比较**决定哪些区服在本进程；
   测试样例若把 `TCPSeverPort` 换成随机端口，就没有任何区服被 attach，登录时 `getZone` 返回 `null`，
   业务回 `PARAM_ERROR(101)`（现象是「连上了但登录总说没有该服务器」）。
   处置：`DevMinimalServer.startFullStack(..., rewritePort=false)` 保留原端口；实测本机只有
   **zoneId 18/19（zhb-1服 / zhb-2服）** 属于这台机器。
2. **xt 登录消息类在 game-platform 侧不存在**。`pjc5.cs.user.TestLoginRequest` 需要由 `protoc`
   从 `proto/` 生成，而 game-platform 目前没有这条生成链（`pjc5-resources` 是空 jar，原工程也只留了
   `run_gen_pb.py` 之类的脚本）。所以探针**手写**了 protobuf 线格式（三个字段），
   避免把「先跑一次 protoc」变成前置步骤。真正的解法属 T06/T07：把 proto 代码生成纳入
   `protobuf-support`。

### 6.8 生命周期（登录 → 断线 → 重连 → 注销保存，实测通过）

`dev/XtLifecycleProbe`（同一套 xt 编解码，见 `LoginClient`）：

```
FIXTURE_READY port=60201
P1_LOGIN resultConst=1 resultMsg=success userId=17000000
P2_DISCONNECT (socket closed, waiting 2000ms)
P3_RELOGIN resultConst=1 resultMsg=success userId=17000000     ← 同一 userId：离线缓存复用
P4_DISCONNECT (socket closed, waiting 2000ms)
P5_ONLINE_RECORD userId=17000000 date=2026-10-29 onlineSeconds=0   ← 注销保存已落库
LIFECYCLE_OK userId=17000000
```

（日志 `95-xt-lifecycle.log`，退出码 0。）

判据说明：
- **重连复用**看的是 `userId` 不变 + 服务端日志里 `takeOfflineUser` 命中（同一 `UserImpl` 实例）；
- **注销保存**看的是 `UserOnlineRecord` 当天那一行存在；`onlineSeconds=0` 是因为会话只活了不到 1 秒，
  不是没保存（保存没跑的话这一行根本不存在）；
- 探针**直接查库**（`DbManager.getDbGroup(DbNames.USER).getDb(userId)`）而不是调 `UserOnlineRecordDAO`：
  后者是 `user` 包内可见，`dev` 包用不了。

### 6.9 并发（N 条连接同时登录 / 同时断线，实测通过）

`dev/XtConcurrencyProbe`（同一套 xt 编解码）。单连接探针证明不了「并发保存」，
这个探针把「同时」做成栅栏（`CountDownLatch`），一次压 N 条连接：

```
FIXTURE_READY port=60201 accounts=8 sameAccountThreads=4 firstAccount=probe_cc_784462_0
A_LOGIN i=0 ... userId=17000023           ← 8 条同时登录，全部 success，userId 两两不同
A_ONLINE_COUNT expected=8 actual=8 ok=true
A_ACCOUNT_ID i=0 userId=17000023 accountId=22   ← 8 个账号也两两不同
B_ONLINE_COUNT_AFTER_DISCONNECT actual=0 settleMs=502   ← 8 条同时关连接
C_ONLINE_RECORD_SUMMARY total=8 missing=0 zeroSeconds=0 totalWaitMs=28
D_OFFLINE_CACHE_SETTLE waitedMs=1 cachedIds=8
D_RELOGIN i=0 ... userId=17000023          ← 第二轮同时登录，userId 与第一轮逐一相同
D2_ONLINE_RECORD_SUMMARY total=8 missing=0 zeroSeconds=0 totalWaitMs=19  ← 秒数累加到 4
E_CONCURRENT_SUMMARY success=1 distinctUserIds=1   ← 同账号并发：1 个赢、其余 2006
E_KICK_SECOND_LOGIN resultConst=1 resultMsg=success userId=17000052   ← 重复登录成功、userId 不变
E_KICK_OLD_SESSION server-sent-data firstByte=0                       ← 旧会话收到 0_A 踢人通知
E_AFTER_LATE_CLOSE secondSucceeded=true onlineCount=1 userStillOnline=true
CONCURRENCY_OK
```

（日志 `platform-results/2026-10-29_concurrency/16-final-1.log`、`16-final-2.log`，退出码 0。）

E 段的 `distinctUserIds=1` 是 2026-10-29 修完之后的结果：修之前同一账号 4 条连接会建出 4 个账号
（`03`–`10` 那几份日志的 `FINDING E` 行）。修法与敏感性验证见
`mainserver/docs/lifecycle-and-concurrency.md` §7.3。

三个**读法陷阱**（不按这三条读，会把正常现象判成缺陷）：
1. **回读必须走主库**。`Db.executeQueryObject` 读的不一定是主库，写完立刻回读会拿到旧值
   （实测：同一份代码、8 条连接，普通读拿到 4 个 0，改走 `getMasterDbCommands()` 后 8 条全是 2）。
2. **在线表清零不等于保存落库**。注销路径里先 `UserManager.logout(user)` 摘表，再 post
   `UserLogoutEvent` → `save()`。所以「在线人数回到 0」的那一刻去读，可能还是登录时插入的 0；
   实测滞后 8–143ms（`totalWaitMs`），探针因此改成「等到非 0 或超时 20s 才算失败」。
3. **在线表清零也不等于登出流程结束**。之后还要「标离线 + 放回离线缓存」，这中间重登会拿到
   `2055`「用户正在登出中，请稍后重试」（实测 8 条里 6 条被拒）。探针用
   「离线缓存里已包含全部 userId」作为重登前置条件，压测端要把 2055 当可重试。

可选的 **F 段**（`--drain-live`）：在用户仍在线时直接调一次
`UserService.instance.drainOnlineUsersForShutdown(5000)`，验证关服排空对活用户有效 ——
实测 8 人 `total=8 flushed=8 failed=0 timedOut=false`，8 条当天记录全部落库，且排空前后在线人数都是 8。
注意**摘要里的 `flushed` 只表示「flusher 没抛异常」**，不代表落库：敏感性验证里把保存注释掉，
摘要仍是 `flushed=8`，只有回读库才看得出没写（`18-sensitivity-no-drain-save.log`）。
这一段**不证明**真实关服时排空会命中（引擎逆序回滚让 `EXTENSION` 早于 `OBSERVER`，属 T05）。


### 6.1 区服与资源（实测，2026-10-28）

`ResourceDbProbe --resources` 读出：**37 个区服 / 37 份区服资源**，每份资源都带：

| 项 | 实测值 | 说明 |
|---|---|---|
| `zoneDb` | `zone_1` … `zone_200004` | 每个区服资源一个业务库名 |
| `redisNodes` | 固定 6 类：`cache` / `counter` / `rank` / `session` / `map` / `battle` | 是**逻辑节点名**，真实 host/port 要从资源库的 Redis 定义解析（现为 `RedisConfigLoader`，2026-11-18 起；此前是 `RedisManagerInitProviderByResouceConf`） |
| `userDbGroup` | `present`（全部 37 份） | 用户库组已配置 |
| `warZoneTags` | **24** | 库里有 24 个战区配置 —— 在 T01 的「空实现」下，这 24 个 tag 都不会创建策略，启动期 `WarZoneStrategyCoverage` 会打出一条含这 24 个 tag 的 warn。**这是真实数据上的验证：那条告警不是纸上推演。** |

证据：`platform-results/2026-10-28_T00-baseline/57-t04-resource-detail.log`。

**Redis 已验证（2026-10-28）**：`--redis` 会从资源库解析节点定义（`RedisManagerInitProviderByResouceConf`
读 `ResourceConf`，**不需要初始化 `RedisManager`**，因此不依赖引擎的监控门面），然后逐个 `PING`。
实测 6 个节点全部 `PONG`：

```
node=battle  master=127.0.0.1:6379 reachable=true ping=PONG
node=cache   master=127.0.0.1:6379 reachable=true ping=PONG
node=counter master=127.0.0.1:6379 reachable=true ping=PONG
node=map     master=127.0.0.1:6379 reachable=true ping=PONG
node=rank    master=127.0.0.1:6379 reachable=true ping=PONG
node=session master=127.0.0.1:6379 reachable=true ping=PONG
```

> **2026-11-18 更新**：外部 Redis 客户端模块（`redismoudle`）已退出，节点定义改由
> `RedisConfigLoader` 解析（仍是同一张 `RedisSource` 表 + `redisresourceconf`），
> `--redis` 的输出格式随之变成 `node=… endpoint=host:port reachable=… ping=…`（不再有 `master=`）。
> 上面这段是 **2026-10-28 的原始输出**，保留作为当时的证据。

**所以本机不需要自建 Redis**（用户 2026-10-28 16:00 提出过这个备选方案）。
这条留作**失效预案**：如果本机 Redis 没起，就起一个（`C:\Users\dell\tools\redis\redis-server.exe --port 6379` 或 `docker run -d -p 6379:6379 redis:7`
或 `winget install`），然后**用 `--redis-host/--redis-port` 覆盖**（待实现）或改资源库里的 Redis 定义 ——
注意后者会改到共享库，属于「写操作」，须按 §四 的口径处理。

> 注：`RedisProvider.initial()` 里曾有一行 `new ExternalRedisMonitor(ServerEngine.instance.getOperatorMonitor())`，
> 也就是说当时**生产路径的 Redis 初始化仍然依赖引擎已装配**。探针绕开了它（只读节点定义 + Jedis 直连），
> 但这说明「Redis 初始化」与「引擎装配」之间有一处不该有的耦合。
> **2026-11-18 已消除**：外部 Redis 客户端模块退出，自有实现只依赖 `ResourceConf` 与 Jedis，不再碰引擎。

### 6.2 打通「连库 + 读区服」时踩到的三个坑（都已修）

1. **HikariCP 缺失**：`dbconnector` 把 HikariCP 声明成 `provided`，而库里的资源配置又指定
   `connPoolClassName=HikariCPConnPool` → `DbManager.init` 抛
   `NoClassDefFoundError: com/zaxxer/hikari/metrics/MetricsTrackerFactory`。
   处置：`mainserver/pom.xml` 显式依赖 `com.zaxxer:HikariCP:2.7.2`（本地仓库唯一可用版本；
   dbconnector 期望 4.0.3，升级属 T06/T07）。
2. **`IMonitorFacade` 的 SPI 没有注册**：`pjc5-misc` 的 `DbConnectorMonitor` 用
   `ServiceLoader.load(IMonitorFacade.class)` 找实现，找不到就把门面置空 →
   **每次 DB 调用**都在收尾阶段 NPE，并被包装成 `DbException`（看起来像 SQL 错）。
   处置：新增 `src/main/resources/META-INF/services/com.legacy.game.pjc5.misc.monitor.IMonitorFacade`
   指向 `ServerEngineMonitorFacade`；并让该门面在引擎未装配时**吞掉异常 + 打一次 WARN**
   （指标不可用不得影响业务，口径见 `archive/module-docs/mainserver/engine-capability-map.md` §3.5）。
3. **控制台中文乱码**：`System.out` 按 UTF-8 输出、控制台按 GBK 解码，区服名显示成 `1 后跟两个替换字符`。
   这是显示问题，不是数据问题；要看清请把输出重定向到文件后按 UTF-8 打开。
