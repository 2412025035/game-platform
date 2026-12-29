# server-rpc

服务器间互调的**协议面**：通用互调信封（`peer`，见 §10.1）、战区查询 + 发布（`warzone`），
以及跨服进程（`crossserver`，通用互调 + 可插拔路由，见 §10）。传输底座在 `../rpc-core`。

> **LLM 导航（2026-12-29 重组，LLM 先读）**：本文件是入口（§1–§6 定位/结构/改协议步骤/刷新链/测试 + §11 未做 + 目录）；组合根与跨服进程各章拆到 `server-rpc/docs/`，小节号沿用。
> | 章节 | 文档 | 内容 |
> |---|---|---|
> | §1–§6、§11 | 本文件 | 定位、结构与写入资格、改协议步骤、刷新链、测试、未做 |
> | §7、§8、§9 | `server-rpc/docs/roles-and-data.md` | 发布角色（组合根）、消费者三个角色、真实数据源 |
> | §10、§10.1、§10.2 | `server-rpc/docs/crossserver-process.md` | 跨服进程、通用互调层、契约层（接口定义协议） |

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
mvn -B -o -pl server-rpc -am test     # 默认真库；真实库断言直接执行，不再缺省跳过
```

**测试数据库口径（2026-12-28 起）**：默认由 Surefire 注入 `platform.db.properties`
（指向仓库内本机开发配置 `gm/gm-db.properties`）；显式 `-Dplatform.db.properties=<properties>` 或
`-Dwarzone.db.properties=<properties>` 仍可覆盖。缺配置 / 缺驱动 / 连库失败直接失败，不再跳过。

真实库用例（`JdbcWarZoneStoreTest` / `JdbcShardLeaseStoreTest` / `JdbcPlacementStoreTest` /
`WarZonePublishRoleTest` / `JdbcWarZoneRuleSourceTest` / `JdbcZoneDirectorySourceTest` /
`WarZonePublishProcessTest` 等）写入统一落到隔离库 `platform_test_warzone`（夹具自动建库并执行
`10-platform_warzone.schema.sql` 补表）；区服目录与进程端到端只在自己建的测试库
`platform_test_zone` 里增删行（结构见 `../db/test-fixtures/95-platform_test_zone.fixture.sql`），
**不会**碰业务库 `platform_warzone` / `resource`。

用例全部是**真实 netty loopback**（端口 `0` 由系统分配）：只测编解码会漏掉整条最容易坏的链路
（HTTP/2 帧、marshaller、状态码映射、deadline）。

`WarZoneDualJvmTest` 另外把服务端 / 发布端 / 读端放进**独立进程**（`ProcessBuilder` + 真实端口），
覆盖三件只有跨进程才存在的事：两个进程各自解析 `warzone.ds`、服务端被杀后客户端拿到 `FAILED`
而不是「没发布」、服务端重启后客户端能重新同步到同一份权威摘要。
子进程 classpath 取自 `surefire.test.class.path`（**不要**用 `java.class.path`，那是 surefire 的 booter jar）。

刷新链的判据与敏感性验证见 `platform-results/2026-11-03_RPC03-refresh/`。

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
