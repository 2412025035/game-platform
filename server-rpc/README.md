# server-rpc

服务器间互调的**协议面**（当前只有战区：查询 + 发布）。传输底座在 `../rpc-core`。

## 1. 定位：只对内

除 `mainserver`、将来的 SDK / 登录模块这类对外入口外，本工程的模块之间是内部互调。
所以这里**不为外部客户端保留跨语言 / 跨版本的长期兼容承诺** —— 两侧总是同一个发布版本一起上线，
明文传输是默认（与仓库「加密能力默认关闭」的约定一致；要 TLS 的部署自己开）。

字段号仍然冻结：滚动重启期间新旧版本会并存，改号等于改线格式。

## 2. 结构

| 位置 | 内容 |
|---|---|
| `../rpc-core` | 传输底座：`.ds` → `FileDescriptor`、`MethodDescriptor` 构造、起服务（含拦截器）、连通道与 deadline。**零业务消息** |
| `src/main/proto/warzone.proto` | 唯一权威协议定义（两个 service，一份描述符） |
| `src/main/resources/rpc/warzone/warzone.ds` | protoc 产出的 `FileDescriptorSet`，运行期读它构造描述符 |
| `src/main/java/com/zyd/game/rpc/warzone/` | 编解码、服务端两个面、客户端、方法常量 |
| `src/main/java/com/zyd/game/rpc/warzone/publish/` | 组合根 `WarZonePublishRole`、调度 `PeriodicPublishDriver`、日志出口 `LogSinkTickSink` / `Slf4jLogSink` |
| `src/main/java/com/zyd/game/rpc/warzone/consumer/` | 消费者侧三个角色：`WarZoneGameServerRole` / `WarZoneCrossServerRole` / `WarZoneGmRole`（见 §8） |
| `src/main/java/com/zyd/game/rpc/warzone/store/` | MySQL 实现 `JdbcWarZoneStore`（`WarZoneRepository` 的落地，用 `../jdbc-support` 写 SQL） |

**为什么查询与发布在同一个模块**：曾经拆成 `rpc-query` / `rpc-publish` 用 classpath 保证
「引了读面的进程调不到写」。本层只对内，而战区本来就是同一份协议 / 同一批类型 / 同一份描述符，
拆开只换来两个只有两个类的 artifact + 两套重复的 pom/README/夹具。代价见 §3。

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
D:\protoc\bin\protoc.exe --proto_path=src/main/proto --include_imports `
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
mvn -B -o -pl server-rpc test        # 61 条：Proto 5 / 查询 e2e 9 / 发布 e2e 6 / 重试语义 4 / 暴露面 3 / 刷新 e2e 5 /
                                     #        消费者三角色 e2e 11 / 双 JVM 3 / 调度节拍 6 / 日志形状 4+3 /
                                     #        发布角色 2（真实库，缺省跳过）/ 真实存储 10（真实库，缺省跳过）
```

真实库那两组用 `-Dplatform.db.properties=<仓库外的 properties>` 显式开启（属性文件含 `url`/`user`/`password`/`driver`，
驱动不进 pom）。缺省**跳过而不是失败** —— 本机没起库时不该红。

用例全部是**真实 netty loopback**（端口 `0` 由系统分配）：只测编解码会漏掉整条最容易坏的链路
（HTTP/2 帧、marshaller、状态码映射、deadline）。

`WarZoneDualJvmTest` 另外把服务端 / 发布端 / 读端放进**独立进程**（`ProcessBuilder` + 真实端口），
覆盖三件只有跨进程才存在的事：两个进程各自解析 `warzone.ds`、服务端被杀后客户端拿到 `FAILED`
而不是「没发布」、服务端重启后客户端能重新同步到同一份权威摘要。
子进程 classpath 取自 `surefire.test.class.path`（**不要**用 `java.class.path`，那是 surefire 的 booter jar）。

刷新链的判据与敏感性验证见 `../results/2026-11-03_RPC03-refresh/`。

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

## 8. 消费者三个角色（组合根）

`com.zyd.game.rpc.warzone.consumer` 里三个类，回答的是**同一个协议的三种用法**。
它们的差别不在「怎么调客户端」，而在「需要什么保证」：

| 角色 | 需要什么 | 做法 | 关键判据 |
|---|---|---|---|
| `WarZoneGameServerRole` | 持续可用的本地副本 | 周期拉 `latest` 进 `WarZoneNodeCache`，业务只读本地 | 稳态下不产生额外 RPC；刷新失败不停摆 |
| `WarZoneCrossServerRole` | 一个钉死的版本 | 启动时拉一次，之后拒绝任何别的版本 | 版本不符**抛**，不自动跟随 |
| `WarZoneGmRole` | 看得见的状态 | 直接把状态码折成 `Optional`；发布带 `expectedRevision` | 「没发布」是空值不是异常 |

```java
// 游戏服：起角色 → 就绪后只查本地
WarZoneGameServerRole game = new WarZoneGameServerRole(queryClient,
        new WarZoneGameServerRole.Config("ranking", 30_000L), new Slf4jLogSink());
game.start();                                        // 同步拉一轮 + 起周期刷新
if (game.readiness(now).ready()) {
    WarZoneRef ref = game.warZoneOf(now, zoneId);    // 本地，不走网络
}

// 跨服：钉死版本，消息入口校验版本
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

**为什么不共享 `misc` 测试树里的那三个夹具**（`GameServerWarZoneView` / `CrossServerWarZoneView` /
`GmWarZoneConsole`）：那三个跑在 `WarZoneQuery` 上，用来证明「同一份已发布版本、三种访问方式给出同一份答案」
这件事与传输无关。产品侧共享它们会让那条证明退化成「同一份代码自己证明自己」。
两边都不共享是**故意的**，见 `misc/src/test/.../consumer/package-info.java`。

**新增的两条协议方法**（GM 需要，此前只有存储层有、没有协议面）：

- `ListWarZoneSnapshots(purpose, from_ms, to_ms)` —— 「区间内发过哪些版本」。
  空列表是正常结论；`to_ms <= from_ms` 是 `INVALID_ARGUMENT`。
- `GetWarZoneRevision(purpose)` —— 当前修订号（乐观锁令牌）。没有它，跨进程的 GM 只能靠
  「先发一次、吃一次 conflict、从结果里抄回修订号」拿到它，每次开页面都多一次必然失败的写入。

## 9. 未做

- Redis 侧存储：只做了 MySQL。
- 三个角色的**进程入口**：本模块只提供装配好的角色，谁在什么时机 `start()` / `close()`
  由各进程自己的启动器决定（与 `WarZonePublishRole` 一致）。
