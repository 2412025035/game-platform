# server-rpc

服务器间互调的**协议面**：通用互调信封（`peer`，见 §10.1）、战区查询 + 发布（`warzone`），
以及跨服进程（`crossserver`，通用互调 + 可插拔路由，见 §10）。传输底座在 `../rpc-core`。

## 1. 定位：只对内

除 `mainserver`、将来的 SDK / 登录模块这类对外入口外，本工程的模块之间是内部互调。
所以这里**不为外部客户端保留跨语言 / 跨版本的长期兼容承诺** —— 两侧总是同一个发布版本一起上线，
明文传输是默认（与仓库「加密能力默认关闭」的约定一致；要 TLS 的部署自己开）。

字段号仍然冻结：滚动重启期间新旧版本会并存，改号等于改线格式。

## 2. 结构

| 位置 | 内容 |
|---|---|
| `../rpc-core` | 传输底座：`.ds` → `FileDescriptor`、`MethodDescriptor` 构造、起服务（含拦截器）、连通道与 deadline。**零业务消息** |
| `../proto/com/zyd/game/rpc/warzone/warzone.proto` | 唯一权威协议定义（两个 service，一份描述符）。**`.proto` 按消费方 Java 包放在 game-platform 根的 `proto/`**（见 `../proto/README.md`），本模块只保留它产出的 `.ds` |
| `src/main/resources/rpc/warzone/warzone.ds` | protoc 产出的 `FileDescriptorSet`，运行期读它构造描述符 |
| `../proto/com/zyd/game/rpc/peer/peer.proto` + `src/main/resources/rpc/peer/peer.ds` | **通用互调**协议（一个 service；信封 = 操作名 + 上下文 + 字节负载），以及它自己的描述符。**不含任何业务字段** |
| `src/main/java/com/zyd/game/rpc/warzone/` | 编解码、服务端两个面、客户端、方法常量 |
| `src/main/java/com/zyd/game/rpc/warzone/publish/` | 组合根 `WarZonePublishRole`、调度 `PeriodicPublishDriver`、日志出口 `LogSinkTickSink` / `Slf4jLogSink`、**常驻进程入口** `WarZonePublishProcess` + 配置 `PublishProcessConfig`（见 §7.1） |
| `src/main/java/com/zyd/game/rpc/warzone/consumer/` | 消费者侧三个角色：`WarZoneGameServerRole` / `WarZoneCrossServerRole` / `WarZoneGmRole`（见 §8），以及**跨服的装配与生命周期** `WarZoneCrossServerModule`（见 §8.1） |
| `src/main/java/com/zyd/game/rpc/warzone/store/` | 真实数据源（用 `../data-support` 的 `Jdbc` 写 SQL）：`JdbcWarZoneStore`（发布记录，实现 `WarZoneRepository` + `WarZoneQuery`）、`JdbcWarZoneRuleSource`（每期规则，三态）、`JdbcZoneDirectorySource`（资源库 → `ZoneDirectorySnapshot`）。表结构见 `../db/` |
| `src/main/java/com/zyd/game/rpc/peer/` | **通用互调层**（方向无关）：`PeerProto` / `PeerMethods` / `PeerCall` / `PeerResult` / `PeerStatus` / `PeerCallReply` / `PeerCallHandler` / `PeerCallRejectedException` / `PeerMaps` / `PeerCallServer` / `PeerCallClient`（见 §10.1） |
| `src/main/java/com/zyd/game/rpc/crossserver/` | **跨服 = 通用互调 + 可插拔路由**：`CrossServerRouter`（接口）/ `WarZoneCrossServerRouter`（按战区）/ `CrossServerRouting`（把业务处理器包成带路由的互调处理器）/ `CrossServerContracts`（契约实现 → 带路由的处理器）/ `CrossServerOperations`（**处理器登记点**）/ `CrossServerClient`（带类型的门面）/ `CrossServerHandler`（业务操作）/ `CrossServerProcess` + `CrossServerProcessConfig`（见 §10） |

**为什么查询与发布在同一个模块**：曾经拆成 `rpc-query` / `rpc-publish` 用 classpath 保证
「引了读面的进程调不到写」。本层只对内，而战区本来就是同一份协议 / 同一批类型 / 同一份描述符，
拆分只换来两个只有两个类的 artifact + 两套重复的 pom/README/测试样例。代价见 §3。

**为什么是两个 service 而不是一个**：服务端可以只 bind 读服务，于是「这个进程不提供发布」
在运行期是明确的 —— 对端拿到 `UNIMPLEMENTED`，而不是「被业务规则拒绝」。合并成一个之后，
没挂写服务的进程连读也提供不了。

## 3. 「唯一写入资格」靠运行期三条，不再靠 classpath

合并之后编译期看不到「谁能写」。实际保证是：

1. **服务端只 bind 它该提供的服务** —— 没挂写服务的进程收到写调用得到 `UNIMPLEMENTED`；
   `PublishExposureTest` 钉住这条，并断言「被拒的调用不留任何写入」。
2. **存储侧乐观锁 + 幂等**（`expectedRevision` + 摘要；`WarZoneRepository#append` 要求
   **先判幂等、再判修订号**，见 misc 的 javadoc）。
3. 需要更强保证时用 `RpcServer.startWithInterceptors(...)` 加 operator 鉴权。

## 4. 改协议：必须同时改 `.proto`、重生成 `.ds`、同步冻结用例

```powershell
# 在本目录执行（protoc 26.1 实测与已提交的 .ds 字节一致；3.10.0 时代那条「必须对齐」的限制已不适用）
# 注意 --proto_path 指向该协议面的目录（2026-12-03 起 proto/ 按消费方 Java 包分目录），.ds 仍写回本模块
D:\protoc\bin\protoc.exe --proto_path=../proto/com/zyd/game/rpc/warzone --include_imports `
    --descriptor_set_out=src/main/resources/rpc/warzone/warzone.ds warzone.proto
```

判据：同一条命令重跑，`warzone.ds` 字节不变（可以 `git diff`，本仓库不是 git 时用哈希比对）。

**只改 `.proto` 不重生成 `.ds`**：编译通过、用例可能也通过，但运行期按字段名取描述符时会抛
`IllegalStateException: 描述符 X 里没有字段 Y（是不是改了 .proto 但没重新生成 warzone.ds？）`
—— 这是 `WarZoneProto.field` 唯一会立刻报错的地方，也是**有意**这么设计的：
返回 `null` 的症状会是「字段永远是默认值」，运行期表现为「跨周期查不到」或「摘要对不上」，
比直接抛难查得多。

`.ds` 是**构建产物但必须入库**：离线构建（`mvn -o`）不能依赖 protoc 前置。
Java 侧不生成 message 类，一律用 `DynamicMessage` 读写，与 `protobuf-support` 的描述符池同一套路。

`WarZoneProtoTest` 把字段号、枚举名、服务名与方法名写死成断言：三处一起改才叫「有意变更」。

通用互调协议（`peer.proto`）单独一份 `.ds`，重生成命令与上面同形（只换文件名）：

```powershell
D:\protoc\bin\protoc.exe --proto_path=../proto/com/zyd/game/rpc/peer --include_imports `
    --descriptor_set_out=src/main/resources/rpc/peer/peer.ds peer.proto
```

判据：同一条命令重跑字节不变（2026-11-09 实测 `peer.ds` 752 字节，
SHA256 `A3C8F2334BF50DEDBE6E6EA051C81241780985D71F6914DE51B71A09EA3C7194`）；
`PeerProtoTest` 把服务名、方法名、字段号与状态枚举值写死成断言。

## 5. 刷新链（预加载 / NOT_READY）

游戏服「发布之后怎么知道」走**拉取**，不靠服务端推送：

```java
WarZoneNodeCache cache = new WarZoneNodeCache();
WarZoneSync sync = new WarZoneSync(queryClient.asSource(), cache);

SyncReport report = sync.pull(purpose, nowMs);     // 拉「最新版本」（可能是未来才生效的那一期）
if (!report.ready()) {
    // report.readiness().status() 区分「还没发布 / 缺这个周期 / 摘要不符」，
    // 三者处置不同（等 / 告警 + 重拉 / 拒绝使用），不要一律当「没有」。
}
WarZoneSnapshot snapshot = cache.snapshotFor(purpose, nowMs);   // 只用本地这份，运行中不再跟随新发布
```

- `latest`（`GetWarZoneSnapshotRequest.oneof at` 的第 4 个分支）取「最新版本，不管是否已生效」。
  按时刻查（`at_ms`）在版本生效前查不到它，拿它做刷新会让节点永远比发布晚一个周期。
- **拉取而不是推送**：发布角色与查询角色可能是两个进程，推送只覆盖其中一种部署，
  其余部署照样要回落，于是会出现两套语义。推送将来只能作为「让拉取更快发生」的优化，
  不改变 `WarZoneSync.pull` 这个调用面。
- **传输故障不折成「没发布」**：`SyncReport.Outcome.FAILED` 与 `NOTHING_PUBLISHED` 分开报告；
  折成空会让节点带着旧数据继续跑而没人知道。

## 6. 测试

```powershell
mvn -B -o -pl server-rpc test        # 106 条（6 跳过）：Proto 5 / 查询 e2e 9 / 发布 e2e 6 / 重试语义 4 / 暴露面 3 /
                                     #        刷新 e2e 5 / 消费者三角色 e2e 11 / 跨服模块 5 / 双 JVM 3 / 调度节拍 6 /
                                     #        日志形状 4+4 / 配置解析 9 / 进程入口 12（2 跳过 = 真实库）/
                                     #        跨服协议+进程 17（Proto 3 / 端到端 8 / 进程 6）
                                     #        真实库五组（缺省跳过，开启后 +36 条）
```

真实库那五组（`JdbcWarZoneStoreTest` 10 / `WarZonePublishRoleTest` 2 / `JdbcWarZoneRuleSourceTest` 8 /
`JdbcZoneDirectorySourceTest` 5 / `WarZonePublishProcessTest` 1 条端到端）用
`-Dplatform.db.properties=<仓库外的 properties>` 显式开启
（属性文件含 `url`/`user`/`password`/`driver`，驱动不进 pom）。缺省**跳过而不是失败** —— 本机没起库时不该红。
`JdbcZoneDirectorySourceTest` 与进程端到端只在自己建的测试库 `platform_test_zone` 里增删行
（结构见 `../db/test-fixtures/95-platform_test_zone.fixture.sql`），**不会**碰 `resource` 库。

用例全部是**真实 netty loopback**（端口 `0` 由系统分配）：只测编解码会漏掉整条最容易坏的链路
（HTTP/2 帧、marshaller、状态码映射、deadline）。

`WarZoneDualJvmTest` 另外把服务端 / 发布端 / 读端放进**独立进程**（`ProcessBuilder` + 真实端口），
覆盖三件只有跨进程才存在的事：两个进程各自解析 `warzone.ds`、服务端被杀后客户端拿到 `FAILED`
而不是「没发布」、服务端重启后客户端能重新同步到同一份权威摘要。
子进程 classpath 取自 `surefire.test.class.path`（**不要**用 `java.class.path`，那是 surefire 的 booter jar）。

刷新链的判据与敏感性验证见 `platform-results/2026-11-03_RPC03-refresh/`。

## 7. 发布角色（组合根）

`com.zyd.game.rpc.warzone.publish.WarZonePublishRole` 把「存储 + 发布服务 + 调度 + 协议面 + 日志出口」装起来，
它是**唯一**一个同时认识这几层的类；判定在 `misc`、SQL 在 `store`、节拍在 `PeriodicPublishDriver`。

```java
WarZonePublishRole role = new WarZonePublishRole(
        dataSource,                                                     // 连接池（驱动由部署方提供）
        new WarZonePublishRole.Config("ranking", ZoneOffset.UTC, 1, 3 * DAY, DAY, 60_000L, 9527),
        (purpose, periodKey) -> RuleLookup.found(ruleFromConfigStore(purpose, periodKey)),
        () -> zoneDirectory.load(),
        new Slf4jLogSink());                                            // 或任意 LogSink 实现
role.start();   // 返回实际监听端口；grpcPort=0 时返回 -1（只跑调度，不对外服务）
role.close();   // 先停调度再关服务端，逆序
```

- **启动顺序**：先起 gRPC 再启动调度。反过来的话首轮发布成功后可能立刻有客户端来查，而服务端还没在监听。
- **关闭顺序**：停调度 → 关 gRPC → **不关** `DataSource`（调用方建的由调用方关）。
- **幂等**：`start()` 可重复调用；`close()` 可重复调用。重复 tick 靠存储的幂等分支（同期同摘要直接返回已有版本），
  用例钉住的是「同一期只能有一条发布记录」而不是「版本号等于 1」—— 提前量大于周期时多个未来期会同时进入窗口，这是合法的。
- **`Config` 的校验**：`prepareByMs < leadTimeMs`（否则允许发布的时间窗为空，任务永远在截止后才被允许执行）、
  `periodDays > 0`、`tickIntervalMs > 0`、`0 <= grpcPort <= 65535`。
- **观测**：`tickCount()` / `failedTickCount()` 给监控抓；结构化事件见 `LogSinkTickSink`
  （`warzone.tick` / `warzone.tick.alerts` / `warzone.tick.failed`）与角色自身两条
  （`warzone.role.started` / `warzone.role.stopped`）。

`Slf4jLogSink` 是现成的日志出口（一行 `event=... k=v ...`，logger 名固定为 `com.zyd.game.structured`）。
**没有绑定时它会静默落到 NOP**（slf4j 1.7 只打一行警告）—— 「日志没出来」先查运行方有没有放绑定。
常驻进程在启动期就会判掉这件事（见 §7.1）。

### 7.1 常驻进程入口（`WarZonePublishProcess`，2026-11-05）

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 `
     -cp "<server-rpc.jar + 依赖 + MySQL 驱动 + 日志绑定>" `
     com.zyd.game.rpc.warzone.publish.WarZonePublishProcess --config=<properties 文件>
```

参数：

| 参数 | 含义 |
|---|---|
| `--config=<path>` | **必需**。配置文件（UTF-8；中文注释按 UTF-8 读） |
| `--seconds=<n>` | 跑 n 秒后自行关闭（冒烟 / 自动化）；0 或缺省 = 常驻，等 SIGTERM / Ctrl+C |
| `--help` | 打印用法 |

配置键（未知键一律报错，避免拼错的键静默落到默认值）：

| 键 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `purpose` | 是 | — | 用途（一个进程一个用途） |
| `zone` | 是 | — | 周期对齐的**固定偏移**：`UTC` / `Z` / `+08:00` / `-05:30`。不接受 `Asia/Shanghai`：周期边界不能随夏令时变化 |
| `periodDays` | 是 | — | 周期长度（天） |
| `leadTimeMs` | 是 | — | 提前量（毫秒）：生效前多久允许发布 |
| `prepareByMs` | 是 | — | 准备截止（毫秒）：必须**小于** `leadTimeMs`，否则允许发布的时间窗为空 |
| `url` / `user` / `password` | 是 | — | 发布库（`platform_warzone`）。`password` 键必须在，值可以为空 |
| `driver` | 否 | `com.mysql.cj.jdbc.Driver` | 驱动类名（驱动 jar 不进本工程） |
| `directory.url` | 是 | — | **资源库**（`ZoneConfig` + `ZoneUnit`）；与发布库是两个 schema |
| `directory.user` / `directory.password` / `directory.driver` | 否 | 跟随发布库 | 资源库账号 |
| `tickIntervalMs` | 否 | `60000` | 调度间隔（用户 2026-11-04 拍板 60 秒） |
| `grpcPort` | 否 | `0` | `0` = 只跑调度、不对外提供服务；>0 = 同时提供查询/发布服务 |

退出码：`0` = 正常关闭；`2` = 用法或配置错误（缺键、值非法、文件不存在）；`1` = 启动失败
（无日志绑定 / 驱动缺失 / 连不上库 / 端口占用）。

给脚本解析的两行（属于仓库约定的「协议/数据通道」例外）：

```text
[WarZonePublish] READY purpose=ranking grpcPort=9527 tickIntervalMs=60000
[WarZonePublish] STOPPED purpose=ranking tickCount=6 failedTickCount=0
```

`READY` 的含义是「gRPC 已在监听 + 调度已启动」，**不是**「首轮已经发布完成」——
首轮 tick 是异步的，自动化要查版本请轮询 `latest`（用例就是这么做的），不要看到 `READY` 就断言版本存在。

启动期三个硬检查（**都拒绝启动，不折成「跑起来但什么都看不到」**）：

1. **没有 slf4j 绑定** → 退出 1。本进程唯一的观测出口是结构化日志；没有绑定时 tick 日志与告警全进 NOP。
2. **驱动类不在 classpath** → 退出 1，报出类名。
3. **两个库各探一次连接** → 连不上就退出，而不是每 60 秒打一条 `warzone.tick.failed`。

关闭顺序由 `WarZonePublishRole` 保证：**先停调度、再关 gRPC**。信号路径与 `--seconds` 到点走同一个出口，
`close()` 只执行一次（`AtomicBoolean` + 角色自身幂等）。

**一个已知行为（不是缺陷）**：进程在**周期中途**第一次启动时，当前周期会记 `FAILED`
（`BASIS_TIME_INVALID`：周期的计算基准早于目录快照的创建时间），下一个周期正常发布；
`warzone.tick.alerts` 会带上这条告警。这是 `WarZonePartitionCalculator` 的有意校验 ——
不能拿「此刻才读到的目录」去回算一个在目录存在之前就已经开始的周期。稳态下（目录早于周期）不会出现。

### 7.2 人工发布（`--manual-publish`）

自动调度不该发、但人要发的场景（活动临时开、内容修正）走同一个可执行文件的一次性模式：
**不启动调度、不监听端口**，写完就退出。

```powershell
java -cp "<server-rpc + 依赖 + MySQL 驱动>" `
     com.zyd.game.rpc.warzone.publish.WarZonePublishProcess `
     --config=<properties 文件> --manual-publish --operator=gm-001 `
     [--from-ms=<ms>] [--to-ms=<ms>] [--expected-revision=<n>] [--force]
```

| 参数 | 说明 |
|---|---|
| `--manual-publish` | 开人工模式（必需，否则其它人工参数会被拒） |
| `--operator=<名>` | **必需**。操作来源（账号/工单号），进发布记录；空字符串会被拒 —— 编一个来源比空着更糟 |
| `--from-ms` | 生效起点；缺省 = **当前周期**的起点 |
| `--to-ms` | 生效终点（不含）；`-1` = 直到下一个版本；缺省 = 该周期的终点 |
| `--expected-revision` | 乐观锁令牌；缺省 = 读当前修订号 |
| `--force` | 明确强改（同期重发 / 生效期内替换），会在记录里留 `Forced=1` |

退出码与输出行（给脚本解析）：

| 退出码 | 输出行 | 含义 |
|---|---|---|
| `0` | `MANUAL_PUBLISHED version=… revision=… operator=… digest=…` | 写入了新版本 |
| `0` | `MANUAL_IDEMPOTENT version=…` | 内容与当前版本相同，**没有**产生新版本（重复执行同一条命令是正常的） |
| `3` | `MANUAL_CONFLICT …（重读修订号再试；同期重发或生效期内替换要加 --force）` | 冲突：修订号变了 / 未声明的强改 |
| `1` | `MANUAL_REJECTED …`（规则缺失 / 本期登记为不开 / 计算失败）或 `MANUAL_FAILED …` | 拒绝或执行失败 |

三条语义与自动路径**完全一致**（共用 `StoreBackedPublicationService`）：

- **不绕乐观锁**：`--expected-revision` 不给就读当前值；猜 0 在已有发布时必然冲突；
- **不绕「本期不开」**：规则是 `NOT_SCHEDULED` 时人工发布被拒（要开就改规则，让记录里能看出是谁改的）；
- **强改必须显式**：不带 `--force` 的同期重发会被存储拒绝；带了 `--force` 仍要求**新起点晚于上一版**
  （否则同一时刻会有两个答案），所以强改通常要同时给一个更晚的 `--from-ms`。

**已知限制（与 §7.1 同一个 `BASIS_TIME_INVALID`）**：目录快照是进程启动时读的，
所以**当前周期**在「进程刚起、周期已经开始」时不能被回算 —— 人工发布当前期会得到
`MANUAL_REJECTED … BASIS_TIME_INVALID`，消息里会提示用 `--from-ms=<下一期起点>` 发布下一期。
要不要允许人工补发当前期是待拍板的设计问题（它会改 `WarZonePartitionCalculator` 的基准规则）。

**为什么不给发布进程加一个管理通道**：新开一个网络管理口要先定「谁有权限、怎么鉴权、审计落到哪」；
一次性命令行由**操作系统级访问权**（能读到配置与库口令的人）授权，操作者必须显式给 `--operator`。
将来做管理通道时，它调的还是这几个方法。

证据：`platform-results/2026-11-05_warzone-publish-process/`（真进程 + 真库 + 真端口，7 条进程用例、
4 次 1:1 敏感性验证）。

## 8. 消费者三个角色（组合根）

`com.zyd.game.rpc.warzone.consumer` 里三个类，回答的是**同一个协议的三种用法**。
它们的差别不在「怎么调客户端」，而在「需要什么保证」：

| 角色 | 需要什么 | 做法 | 关键判据 |
|---|---|---|---|
| `WarZoneGameServerRole` | 持续可用的本地副本 | 周期拉 `latest` 进 `WarZoneNodeCache`，业务只读本地 | 稳态下不产生额外 RPC；刷新失败不停摆 |
| `WarZoneCrossServerRole` | 一个固定的版本 | 启动时拉一次，之后拒绝任何别的版本 | 版本不符**抛**，不自动跟随 |
| `WarZoneGmRole` | 看得见的状态 | 直接把状态码折成 `Optional`；发布带 `expectedRevision` | 「没发布」是空值不是异常 |

```java
// 游戏服：起角色 → 就绪后只查本地
WarZoneGameServerRole game = new WarZoneGameServerRole(queryClient,
        new WarZoneGameServerRole.Config("ranking", 30_000L), new Slf4jLogSink());
game.start();                                        // 同步拉一轮 + 起周期刷新
if (game.readiness(now).ready()) {
    WarZoneRef ref = game.warZoneOf(now, zoneId);    // 本地，不走网络
}

// 跨服：固定版本，消息入口校验版本
WarZoneCrossServerRole cross = WarZoneCrossServerRole.pin(queryClient, "ranking", 17L, logSink);
cross.verifyVersion(message.snapshotVersion());      // 不符抛 IllegalStateException
WarZoneCrossServerRole.Route route = cross.route(zoneId);   // 带 snapshotVersion

// GM：查 → 预览差异 → 用读到的修订号提交
WarZoneGmRole gm = new WarZoneGmRole(queryClient, publishClient, "ranking", logSink);
long revision = gm.currentRevision();
WarZoneDiff preview = gm.previewDiff(plan);          // 页面上先给操作者看
gm.publishManual(operator, plan, fromMs, toMs, revision, force);
```

**「只拉 latest」不够，这一点有运行证据（2026-11-04）**：`latest` 可能是**还没生效**的未来版本。
只拉它的话，本地就只有一份未来版本，业务问「现在」会得到 `NOT_PUBLISHED` ——
一个**在提前量窗口里重启**的游戏服会答不出「现在」，表现为活动起不来而没人知道原因。
所以 `refresh()` 拉完 `latest` 后若此刻仍没有覆盖版本，会补拉「此刻生效的那一份」
（事件 `warzone.game.backfill`）。稳态下不产生额外 RPC。
敏感性验证：去掉这一步 → `gameServerRoleShouldPreloadTheNextPeriodBeforeItTakesEffect` 报
`WarZoneNotPublishedException`，其余 10 条全绿（1:1）。

**为什么不共享 `misc` 测试树里的那三个测试样例**（`GameServerWarZoneView` / `CrossServerWarZoneView` /
`GmWarZoneConsole`）：那三个跑在 `WarZoneQuery` 上，用来证明「同一份已发布版本、三种访问方式给出同一份答案」
这件事与传输无关。产品侧共享它们会让那条证明退化成「同一份代码自己证明自己」。
两边都不共享是**故意的**，见 `misc/src/test/.../consumer/package-info.java`。

### 8.1 跨服的装配与生命周期（`WarZoneCrossServerModule`）

`WarZoneCrossServerRole` 只做「按版本查一次 → 之后只在内存里路由」，它**不持有连接**。
`WarZoneCrossServerModule` 补上另一半：谁创建客户端、钉版本失败时谁关它、关闭时先关谁。

```java
WarZoneCrossServerModule module = WarZoneCrossServerModule.pin(
        new WarZoneCrossServerModule.Config("ranking", "10.0.0.5", 9527, 17L, 5_000L),
        new Slf4jLogSink());
module.verifyVersion(message.snapshotVersion());   // 不符抛 IllegalStateException（不自动跟随）
WarZoneCrossServerRole.Route route = module.route(zoneId);   // 带 snapshotVersion
module.close();                                    // 只关通道；固定的快照仍然可用
```

- **两种失败必须分开**：版本不存在 / 用途从未发布 → `IllegalStateException`（配置错，改版本号）；
  连不上发布服务 → 传输异常原样抛（链路问题，查网络）。折成同一种会让运维去改一个本来正确的版本号。
- **`close()` 之后快照仍可用**：跨服关服时可能还有在途消息要路由；把「连接」与「数据」分开，
  关服不会让正在结算的那批消息突然找不到战区。
- **为什么放在 `server-rpc` 而不是某个进程模块**：跨服进程目前还不存在。等进程形态定了，
  进程只需解析自己的配置再调 `pin`；反过来写进某个具体进程，将来那个进程一变就要搬一遍。
  用例 5 条（真 loopback）：钉版本 + 归属、拒绝缺失版本、两种失败不混淆、关通道后仍可路由、配置校验。

**新增的两条协议方法**（GM 需要，此前只有存储层有、没有协议面）：

- `ListWarZoneSnapshots(purpose, from_ms, to_ms)` —— 「区间内发过哪些版本」。
  空列表是正常结论；`to_ms <= from_ms` 是 `INVALID_ARGUMENT`。
- `GetWarZoneRevision(purpose)` —— 当前修订号（乐观锁令牌）。没有它，跨进程的 GM 只能靠
  「先发一次、吃一次 conflict、从结果里抄回修订号」拿到它，每次开页面都多一次必然失败的写入。

## 9. 真实数据源：让发布角色能真跑起来（2026-11-04）

组合根 `WarZonePublishRole` 有四个注入，此前**两个只有测试替身**（`WarZoneRuleSource` 与
`Supplier<ZoneDirectorySnapshot>`），所以「装配起来」和「真能跑」之间还差这一层。现在四个都是真的：

| 注入 | 实现 | 读哪 |
|---|---|---|
| `DataSource` | 部署方提供（驱动不进 pom） | `platform_warzone` |
| `WarZoneRuleSource` | `store/JdbcWarZoneRuleSource` | `platform_warzone.warzone_rule` + `warzone_rule_group` |
| `Supplier<ZoneDirectorySnapshot>` | `store/JdbcZoneDirectorySource` | 资源库 `ZoneConfig` + `ZoneUnit` |
| `LogSink` | `publish/Sl4jLogSink` | — |

**规则的三态必须从库里能区分**（`RuleLookup`）：行不存在 = `Missing`（**告警**：没人安排这一期）；
`RuleType='NOT_SCHEDULED'` = `NotScheduled`（**不告警**：循环时间类活动、本期停开都是合法安排）。
把「不开」写成一行而不是「不建行」，是因为空白的语义在库里看不出来 ——
区分不出来就只能二选一：漏配时静默，或停开时误告警。

**配置错误一律响亮失败**，不折成 `Missing`：`RuleType` 拼错、`OPEN_TIME_GROUPED` 少填
`RemainderPolicy`、`EXPLICIT` 一行分组都没有 —— 折成 `Missing` 会变成「下一轮继续安静地不发布」。
报错带 `Purpose` / `PeriodKey` / 具体列名。

**目录版本是内容哈希，不是时间戳也不是自增**（`JdbcZoneDirectorySource`）：
`WarZoneDigest` 把 `directoryVersion` 算进摘要，而摘要决定「同一期重发是不是幂等命中」。
取时间戳 → 每轮 tick 都是新摘要，同一期会发出很多版本；取自增 → 重启归零会把两份不同内容说成同一版本。
取内容哈希的语义正好是我们要的：内容不变 → 版本不变 → 摘要不变 → 幂等命中。
代价写在明处：**它只能判等，不能判新旧**（不再单调递增）。
区服**改名不参与**版本 —— 改名不该让战区重新发布。

**状态只映射三态，不猜 `MAINTENANCE`**：资源库没有「维护中」这一列，能读的只有 `IsUsing` 与运行起止时间。
`IsUsing=0` / 运行起点在未来 / 运行终点已过 → `CLOSED`，其余 → `OPEN`。
猜 `MAINTENANCE` 的后果是「维护中的服被悄悄排进战区」，而战区一旦发布就影响结算 ——
要支持它得在资源库加一列，不是在这里加分支。

**空目录直接抛 `ZoneDirectoryException`**：空快照发布出去就是「所有服都不在任何战区」，
从外部看只是「战区没了」，查不出是连错库还是表被清过。

证据：真实库 13 条（规则 8 / 目录 5）+ 三次 1:1 敏感性，见 `platform-results/2026-11-04_warzone-sources/`。

## 10. 跨服进程（`CrossServerProcess`，2026-11-05；2026-11-09 改为「通用互调 + 可插拔路由」）

**形态（用户拍板）**：类似 `mainserver`，但**不对接游戏用户** —— 没有会话、没有登录。
它处理的是来自 `mainserver` 的「涉及跨服 / 跨进程」的用户请求：按固定的战区版本做路由，
交给注册的处理器执行，再把结果带回 `mainserver`。

```powershell
java -cp "<server-rpc + 依赖 + 日志绑定>" `
     com.zyd.game.rpc.crossserver.CrossServerProcess --config=<properties 文件>
```

配置键（未知键一律报错）：

| 键 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `purpose` | 是 | — | 战区用途；一个进程只服务一个用途 |
| `publishHost` / `publishPort` | 是 | — | 发布服务的 gRPC 地址（取战区快照） |
| `pinnedVersion` | 是 | — | 要固定的版本号（必须为正）。**不给默认值**：给「取最新」等于把「按版本启动」变成「按当前启动」 |
| `listenPort` | 是 | — | 本进程监听的 gRPC 端口；`0` = 系统分配（`READY` 行报实际端口） |
| `deadlineMs` | 否 | `5000` | 单次 RPC 超时 |

退出码：`0` = 正常关闭；`1` = 启动失败（无日志绑定 / 版本钉不上 / 连不上发布服务 / 端口占用）；
`2` = 用法或配置错误。协议行：`[CrossServer] READY purpose=… listenPort=… pinnedVersion=… periodKey=… digest=…`
与 `[CrossServer] STOPPED …`。

**协议分两层**（2026-11-09 用户拍板：「跨服调用是一种模式，不是一份写死的协议」）：

1. **通用互调层**（`peer.proto`，见 §10.1）：一个 `Call` 方法，信封 = **操作名 + 上下文（字符串键值对）+ 字节负载**；
   响应 = 五种状态 + 原因码 + 字节负载 + 说明 + 回填上下文。**它不含战区 / 版本 / 服号** ——
   mainserver → 跨服、跨服 → mainserver、GM → mainserver 都用这一份；
2. **跨服语义层**（`CrossServerRouter` 的实现）：从 context 里读 `purpose` / `zone_id` /
   `snapshot_version` 决定分片。语义结论（`VERSION_MISMATCH` / `NO_ROUTE`）是 `REJECTED` 的
   **原因码**，由 `CrossServerClient` 映射成带类型的 `Status`。

**五种协议结论 + 三种跨服原因码**（调用方处置不同，不能折成一种）：

| 状态 / 原因码 | 含义 | 调用方该做什么 |
|---|---|---|
| `OK` | 处理器成功 | 用返回负载 |
| `REJECTED` + `VERSION_MISMATCH` | 调用方钉的版本 ≠ 服务端固定的 | **不要自动改用服务端版本重发**（那正是「同一活动跨版本」的来源）；响应 context 带回服务端的版本 |
| `REJECTED` + `NO_ROUTE` | 该服在本版本被排除 | 合法结果，**不要重试** |
| `REJECTED` + `INVALID_ARGUMENT` | 缺 `purpose` / `zone_id`，或用途与本进程不一致 | 改配置或改请求 |
| `UNSUPPORTED` | 本进程没注册这个操作 | 部署缺件 / 操作名拼错（消息里列出已知操作） |
| `INVALID_ARGUMENT` | 请求本身不合法（空 operation） | 改代码 |
| `FAILED` | 处理器抛异常，或原因码不认识 | 看消息（带类型与原因，堆栈在服务端日志） |

**未知原因码一律归 `FAILED`，不能当 `OK`**：新加的原因码在旧客户端上会显示消息，而不是让调用方拿空负载去结算。

传输故障（`UNAVAILABLE` / `DEADLINE_EXCEEDED`）**照常抛** `StatusRuntimeException` —— 它是「没拿到结论」，
与上面这些「拿到了结论」在重试与告警上完全不同。

**业务操作怎么接（2026-11-10 起有登记点）**：业务模块自己写一个 `main` —— **先登记、再转调**
`CrossServerProcess.main(args)`（public 入口，进程参数与退出码都不变）：

```java
public static void main(String[] args) {
    // 推荐：契约层（接口即协议），一个接口方法一个操作
    CrossServerOperations.registerContract(SettleContract.class, new SettleImpl(), SettleCodec.ALL);
    // 或字节层：自己解负载，输入里带已经算好的 Route
    // CrossServerOperations.register("settle.reward", call -> ...);
    CrossServerProcess.main(args);
}
```

三种写法各有位置：
- **契约层**（推荐）：`@PeerContract` 接口 + `PeerMethodCodec`，适配由 `CrossServerContracts.adapt` 完成 ——
  调用方可以原样用 `PeerRemotes.remote(契约, 客户端, codecs)`，不需要知道对端是跨服进程；
- **字节层** `CrossServerHandler`：输入里带着**已经算好的** `CrossServerRouter.Route`（分片号 + 回填元信息 +
  领域附加对象）。处理器**不要再自己算路由** —— 两处算法一漂移就会出现「路由到这里、按另一个组的规则结算」。
  需要把 group / period 回显出来的**诊断类**操作用这条（契约层拿不到 Route，见 §10.2 的理由）；
- 内置诊断操作 `warzone.info`（返回 `zone=…;group=…;version=…;period=…`）由进程自己加，**不经过登记表**。

**登记表的三个约束**（与 `mainserver` 的 `PeerOperations` 完全同构）：
同名操作拒绝（谁生效取决于登记顺序）；端口起来之后 `seal()` → 再登记抛
（晚登记**不会生效**，对端只看到 `UNSUPPORTED`，与「根本没写这个操作」无法区分）；
关闭后 `unseal()` → 允许重启重新登记。按契约登记是**先整体校验再登记**（不留半个契约）。
`READY` 行末尾的 `operations=…` 列出实际生效的操作 —— 排障先看它。

**为什么不按配置类名反射加载**：登记是编译期就能查的事（契约、codec、实现类型）；反射加载会把
「类名写错」推迟到运行期，失败信息只剩一条 `ClassNotFoundException`。

**换一种路由规则不改协议**：换一个 `CrossServerRouter` 实现即可（按战区 / 渠道 / 战场 / 自定义键）。
`CrossServerRoutingTest` 用一条**与战区无关**的规则（按 `shard` 上下文键分组）跑完整 loopback，
证明「协议与业务处理器都不用改」。

## 10.1 通用互调层（`com.zyd.game.rpc.peer`，2026-11-09）

**为什么抽出来**：跨服只是「两个进程之间按名字调一个操作」的一个实例。方向不固定
（mainserver → 跨服、跨服 → mainserver、GM → mainserver），把业务字段（战区 / 版本 / 服号）写进协议
会让每加一种调用就要改协议 + 重生成 `.ds`。所以协议只固定**信封**，业务放 `context` 与 `payload`。

| 类型 | 作用 |
|---|---|
| `PeerCallServer` | 服务端：按 `operation` 分发；五种结论；处理器抛异常折成 `FAILED`（堆栈留服务端日志） |
| `PeerCallClient` | 客户端：发一条、解一条。**不重试、不缓存、不判断业务语义**（跨服操作可能不幂等） |
| `PeerCallHandler` / `PeerResult` | 一个操作一个实现；返回值 = 负载 + 回填给调用方的元信息 |
| `PeerCallRejectedException` | 业务拒绝：带**机器可读原因码**与可选回填上下文（与「抛异常」分开） |
| `PeerStatus` / `PeerCallReply` | 五种结论与它们的统一载体 |

**放进 `server-rpc` 而不是 `rpc-core`**：`rpc-core` 是传输底座（通道、方法描述符、起服务），
刻意保持「零业务消息」；而「互调协议面」正是本模块的定位。

## 10.2 契约层：用接口定义协议（`com.zyd.game.rpc.peer.contract`，2026-11-09）

**为什么**：§10.1 的协议面还是「操作名字符串 + 字节负载」—— 业务侧要自己拼名字、自己判状态、
自己解负载，名字拼错只能到联调才发现。契约层把它抬到接口：**两侧共享同一个接口**，
编译器保证参数个数/类型/返回类型一致。

```java
@PeerContract("warzone")            // 操作名 = warzone.getSnapshot
public interface WarZoneQueryContract {
    byte[] getSnapshot(long version);   // 返回类型由 codec 决定（可以是业务类型）
}
```

| 一侧 | 写法 |
|---|---|
| **服务端**（纯业务，不认识网络） | `class WarZoneQueryImpl implements WarZoneQueryContract { ... }`，然后 `PeerBindings.bind(契约, 实现, codecs)` 交给 `PeerCallServer`；在 `mainserver` 里是 `PeerOperations.registerContract(...)` |
| **调用方**（独立的远端实现） | `PeerRemotes.remote(契约, peerCallClient, codecs)` —— 拿到一个实现了接口的对象，每次调用走一次互调；需要重试 / 缓存 / 指标时改手写 `XxxRemote implements Xxx`，用 `PeerCalls.call(...)` |

**编解码是每个方法一段代码**（`PeerMethodCodec` 的四个方向：编码请求 / 解请求 / 编码返回 / 解返回）。
它不绑定格式：protobuf（`.ds` + `DynamicMessage`）、轻量二进制、UTF-8 字符串都可以，两侧用同一个 codec 类即可。
理由：自动推导只能覆盖基础类型，参数一旦是业务对象就得靠反射猜字段 —— 猜错的表现是「字段永远是默认值」，不报错。

**创建/绑定时就拒绝的写法**（都「编译通过、运行期才暴露」，且暴露形态误导）：

| 写法 | 为什么拒绝 |
|---|---|
| 重载方法 | 操作名 = 前缀 + 方法名，两个同名方法撞成一个，其中一个永远调不到 |
| 静态方法 | 没有「被调用的对象」，把它当远程方法只会误导 |
| `default` 方法 | 有本地实现，永远走不到网络，留在接口里会让人以为它被远程执行了 |
| 缺 / 多 codec | 缺 → 那个方法永远调不通；多 → 方法名拼错，真实方法静默走不到 |

**失败语义与手写 stub 完全一致**：`REJECTED` → `PeerCallRejectedException`（原因码原样带回）；
`UNSUPPORTED` / `INVALID_ARGUMENT` / `FAILED` → `PeerRemoteException`（带状态）；
传输故障 → `StatusRuntimeException`（没拿到结论）。
`toString` / `equals` / `hashCode` **不发 RPC**（日志与集合会随手调它们）。

**跨服进程侧怎么用**：`CrossServerContracts.adapt(契约, 实现, codecs)` 把契约实现变成
`Map<String, CrossServerHandler>`，再交给 `CrossServerRouting.wrap(router, handlers)` —— 先路由、再执行。
**路由结果不传给实现**（`Route` 决定「由哪个分片实例处理」，不是「业务要做什么」；需要的输入本来就由调用方放在参数里）。
只有要把 group / period 回显出来的诊断操作才需要 route，那类继续用字节层的 `CrossServerHandler`。

**出站怎么用**：`CrossServerClient.peer()` 给出底层 `PeerCallClient`，于是
`PeerRemotes.remote(契约, client.peer(), codecs, context)`。上下文约定：
**连接级 / 调用方级不变的元信息放 context；按调用变化的字段放方法参数**（codec 编进负载）——
把「发起服」写入固定 context，会让同一个代理不能服务多个服。
注意它**绕过战区的版本校验**（版本要由契约自己带），所以战区语义的调用仍应走 `CrossServerClient.call`。

证据：`PeerContractsTest` 8 + `PeerContractEndToEndTest` 6（真 loopback，`platform-results/2026-11-09_peer-routing-refactor/` §6）。

**关闭顺序**：先关 gRPC（不再接新调用）再关模块（释放查询通道）。反过来的话，
正在处理的请求会在路由阶段撞上一个已关闭的客户端。

**未做**见 §11（跨服业务处理器与 `mainserver` 侧接入点）。

## 11. 未做

- Redis 侧存储：只做了 MySQL。
- **跨服业务**：进程入口、通用互调层、可插拔路由与**处理器登记点**都已就绪（§10 / §10.1 /
  `CrossServerOperations`）；`mainserver` 侧的两个方向也都通了 —— 出站是
  `crossserver.CrossServerGateway`（配置键 `purpose` / `host` / `port` / `deadlineMs`，
  业务按用途从 `CrossServerRuntime.current(purpose)` 取），入站是 `peer.PeerService`
  （配置键 `listenPort`，业务操作在引擎初始化期间用 `PeerOperations.register` 登记，启动后登记会抛）。
  还缺的是**业务处理器**与「哪类用户请求算跨服、失败怎么处置（重试 / 拒绝 / 告警）」的业务口径。
- **人工发布没有管理通道入口**：命令行模式已就绪（§7.2），但发布进程没有网络管理口 ——
  谁有权限、怎么鉴权、审计落到哪要先定。从游戏服的会话通道发布被**有意排除**（那等于给「谁能改战区」
  开第二个口子）。
- 已完成的入口：发布角色 `WarZonePublishProcess`（§7.1）；**游戏服**侧由
  `mainserver` 的 `com.zyd.game.gameserver.warzone.WarZoneGameModule`（战区）与
  `com.zyd.game.gameserver.crossserver.CrossServerGateway`（跨服调用）提供，
  分别挂在 `warzone.WarZoneExtension` 与
  `crossserver.CrossServerGatewayExtension` 的 `init()` / `destroy()` 上
  （2026-11-09 从 `user` 包下的 `EngineUserExtension` 迁出；2026-12 拆为独立扩展；
  配置键见 `../mainserver/docs/own-engine-deployment.md`），并有管理命令 `warzone_status`（只读）。

