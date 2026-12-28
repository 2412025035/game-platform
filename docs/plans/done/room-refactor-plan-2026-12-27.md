# 通用房间框架改造方案（去斗地主化 / RoomType 驱动 / 语义化 RPC）

状态：**✅ 已完成并验收（2026-12-28）**：P1–P6 全部完成，通用房间/匹配跨服单元、插件 SPI 装配、语义化房间 RPC 与去斗地主化清理已落地；详见 **§6.1 实施验收记录**。
上游文档：`docs/plans/todo/room-framework-design-2026-12-17.md`、`docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md`。

> **原则：面向干净目标架构改造，不做兼容垫片。**
> 旧类、旧方法、旧字符串、旧 purpose 名、旧协议版本在一次变更里删干净；部署配置、测试、文档同步改。
> 「为了兼容旧调用方」而保留的双协议、双常量、默认游戏回落一律不做（除非明确要求灰度，届时单列发布方案，不混入代码结构）。

## 1. 现状问题（改造动因）

### 1.1 通用房间层混入斗地主信息

- `mainserver/.../module/room/MatchFlowService` 有 `DEFAULT_ROOM_TYPE = "doudizhu"`（无人使用但仍残留）。
- `mainserver/.../module/room/RoomCommandListeners.enterCrossRoom` 在无匹配绑定时回落 `"doudizhu"`；
  跨服进房请求需要 `roomType`，但通用层用硬编码补了一个游戏名。
- 通用房间包注释、`RoomHost`、`RoomActorRuntime` 示例中多次出现斗地主/`ddz-*`。
- 通用 `RoomCommandListeners` 同时处理 `2_5/2_6` 匹配命令与匹配绑定，匹配是独立特性却放在房间包里。
- 跨服 `DdzRoomUnit` 把「通用房间承载（RoomManager / 执行器 / 计时器 / 房间协议）」与「斗地主装配
  （DoudizhuHandler / doudizhu 房型 / DoudizhuCommands）」揉在一个类里，其他游戏无法复用。

### 1.2 协议与调用语义问题

- `room.command` 把客户端命令字 `2_2/2_3/2_4/3_*` 原样透传给跨服，跨服再按字符串 `switch` 分派。
  mainserver 已经完成路由与解析，不应再把客户端 `cmd` 交给跨服识别；只有客户端直连跨服的路径 B（未建）
  才需要跨服自己解析客户端命令。
- `DoudizhuListeners` 四个入口全部委托私有 `dispatch(cmd, "BidResp", ...)`；`dispatch` 用字符串选响应类、
  再转 `forwardCross`，是一层没有独立领域语义的壳，且与 `RoomCommandListeners.forwardCross` 重复。
- `DoudizhuListeners#encodeRequest` 把「`Message` → protobuf 字节」的通用能力写在斗地主监听器里（用
  `ByteArrayOutputStream` 手写 `getSerializedSize/writeTo`，并把「`HashMessage` 不支持序列化返回 `null`」
  这种测试替身语义写进业务代码）；通用能力应下沉到 `protobuf-support`，由通用跨服客户端/房间适配层统一调用。
- 房间命令、结果码字符串字面量散落（已部分抽到 `RoomCommands` / `CrossResultCodes` / `DoudizhuCommands`，
  但 `room.command` 的字符串 `switch` 仍在；后续语义化 RPC 后应消失）。

### 1.3 执行与装配问题

- `RoomExecutor` 只有一个 `void submit(roomId, Runnable)`，`RoomManager` 自己 `new CompletableFuture` 并在任务里
  `complete`；任务抛异常时 `join/leave/ready` 的 future 可能永不完成（只有 `command` 自己 catch）。
- `DdzRoomUnit` 有 5 个构造器（3 生产 / 2 测试）+ `executorOf` 的 `ThreadLocal` 内联 + `timers` 自建调度线程，
  业务、协议、租约、装配全在一类；`RoomHost`/`RoomHost.localExecutor` 等本服装配逻辑散落在静态方法里。
- Actor API 已有 `CompletableFuture`（`ActorTypeEntry.invoke`），但业务门面 `CrossActorDispatcher` 只暴露同步
  `call`，`CompletableFuture` 没有提到执行器接口层。
- `RoomManager` 的 `createRoom` 不在串行上下文内执行（`nextSeatNumber` 是非线程安全 `HashMap`），并发建房有竞态隐患。
- **gRPC 服务端处理器跑在平台线程池**：`RpcServer.startWithInterceptors` 未设置 executor，`NettyServerBuilder` 默认用平台线程；
  `CrossServerHost.handlers()` 在处理器里 `dispatcher.call(actorKey, ...)`（`CrossActorDispatcher.call` 内 `invoke(...).join()`），
  `PeerService`（mainserver 互调服务）同理——每个入站 RPC 都把一个平台线程睡在 Actor 等待上。
  另有若干定时线程（`crossserver-lease-tick`、`crossserver-router-refresh`、`ddz-room-timer`）里做阻塞调用或 `dispatcher.call().join()`。

### 1.4 游戏模块与全限定名

- `games/doudizhu` 仅被 `games/doudizhu-room` 依赖；`mainserver` 声明了未使用的 `doudizhu` 依赖；无第二个纯规则消费方。
- 大量方法体使用全限定名（`RoomExtension`、`RoomCommandListeners`、`DoudizhuListeners`、`PeerMatchOperation`、
  `PeerRoomPushOperation`、`RoomHost`、`RoomPushLinks`、`DdzRoomModule`、`DdzRoomUnit` 等），应改为 import。

## 2. 目标架构

```
┌──────────────────────────── 通用层（不出现任何游戏名/游戏房型常量）────────────────────────────┐
│ misc.room.core     Room / Seat / RoomPhase / RoomType / GameHandler / GameContext /            │
│                    RoomCommands / RoomResultConst / RoomMetrics ……（纯逻辑，不依赖 actor/引擎）  │
│ misc.room.runtime  RoomManager、RoomExecutor（future 化）、LinksFactory、SettlementPort、       │
│                    TimerScheduler.Factory、RoomRuntime（静态安装点）                              │
│ server-rpc.match   RoomCalls / RoomContract / CrossResultCodes / MatchCalls / MatchContract    │
│                    （语义化房间操作 + 匹配契约 + 结果码常量；purpose 中性：room / match）          │
└──────────────────────────────────────────────────────────────────────────────────────────────┘
        ▲ 依赖                                                         ▲ 依赖
┌───────┴───────────────────────────┐            ┌──────────────────┴─────────────────────────────┐
│ mainserver.module.room            │            │ crossserver.room                                │
│  RoomExtension（只装房间运行时）    │            │  RoomModule（ServiceLoader）                     │
│  RoomActorRuntime（一房一 Actor）   │            │  RoomUnit（通用有状态房间承载）                  │
│  RoomActorExecutor（想 future 化）  │            │  ShardRoomExecutor（组级 Actor + Actor 内联）    │
│  RoomTimerScheduler / RoomPushLinks│            │  CrossRoomTimers / CrossRoomLinks /            │
│  RoomCommandListeners（2_0..2_4）  │            │  SettlementForwardingPort / RoomTicketStore     │
└────────────────────────────────────┘            └────────────────────────────────────────────────┘
        ▲ 依赖 game plugin                                          ▲ 依赖 game plugin
┌───────┴────────────────────────────┐            ┌──────────────────┴────────────────────────────┐
│ games/doudizhu-room                │            │ mainserver.module.match（通用匹配特性）           │
│  DoudizhuPlugin（RoomType + Handler）│           │  MatchFlowService / MatchRuntime /              │
│  DoudizhuHandler / DdzRound /       │            │  PeerMatchOperation / MatchCommandListeners     │
│  DoudizhuCommands（3_*）/           │            │  （2_5/2_6；按 roomType 查 RoomType 配置）       │
│  DoudizhuListeners（3_* 入口）       │            └────────────────────────────────────────────────┘
│  com.zyd.game.doudizhu.*（纯规则并入）│
└────────────────────────────────────┘
```

### 2.1 核心设计决定

1. **`RoomType` 是唯一房型选择键**
   - 建房 / 匹配必须显式携带 `roomType`；找不到已注册 `RoomType` 就是参数错误，**不设默认游戏房型**。
   - 座位数、超时、gameType 全部从 `RoomType`（及 `RoomType.timeouts` / 配置表）取；匹配单元不再写死 `SEATS=3`。
   - 跨服进房按 `roomId` 找到房间后使用房间自身的 `RoomType`；`RoomEnterRequest` 删除 `roomType` 字段（房间自己知道），
     或用 `roomType` 只做断言校验（二选一在实施前定稿，推荐删除冗余字段并升协议版本）。
   - `RoomManager` 提供 `roomTypeIdOfRoomId(roomId)` 仅作为诊断/兼容查询时可选；正常链路不靠房号反推房型。

2. **游戏插件 SPI（`RoomType` + `GameHandler`）**
   - `misc.room.core` 定义纯逻辑接口；游戏插件由各自模块（`games/doudizhu-room` 等）提供 `GamePlugin`
     （返回 `List<RoomType>` 与对应 `GameHandler`），由运行时的组合根/`ServiceLoader` 注册进 `RoomManager`。
   - 通用房间运行时、协议适配、`RoomUnit`、匹配模块不 import 任何 `games.*` 或 `doudizhu` 类型。
   - 斗地主自定义规则/命令（`3_*`、叫分/出牌/过牌/提示、超时策略）全部在 `games/doudizhu-room`；
     `GameHandler.onCommand` 自己识别 `3_*`，通用层把 `GameCommand` 当不透明负载。

3. **语义化房间 RPC（移除 `room.command` 透传）**
   - `RoomContract` 操作改为：
     - `room.create(RoomCreateRequest{requestId, matchId, roomType, ownerUserId})`（已有）
     - `room.enter(RoomEnterRequest{requestId, userId, zoneId, roomId, leaseEpoch})`
     - `room.enterByTicket(RoomTicketEnterRequest{requestId, nonce, zoneId})`
     - `room.leave(RoomLeaveRequest{requestId, roomId, userId, leaseEpoch})`
     - `room.ready(RoomReadyRequest{requestId, roomId, userId, leaseEpoch})`
     - `room.nextRound(RoomNextRoundRequest{requestId, roomId, userId, leaseEpoch})`
     - `room.gameCommand(RoomGameCommandRequest{requestId, roomId, userId, gameCmd, payload, leaseEpoch})`
       （`gameCmd` 为游戏内命令字如 `3_*`，通用层不解析，仅转发给房间的 `GameHandler`）
   - 删除 `RoomCommandRequest/Reply/Codec` 与 `METHOD_COMMAND`；客户端协议 `2_2/2_3/2_4` 不再被跨服认识。
   - mainserver：`RoomCommandListeners` 直接调语义操作；`DoudizhuListeners` 只调 `room.gameCommand`（通过通用客户端）。
   - 路径 B（客户端直连跨服）若未来要做，单独设计跨服网关协议，不复用 `room.command`。

4. **`RoomExecutor` future 化（CompletableFuture 提到执行器接口层）**
   - 目标接口：
     ```java
     public interface RoomExecutor {
         <T> CompletableFuture<T> execute(String roomId, Supplier<T> work);
     }
     ```
     - `DirectRoomExecutor`（测试/单线程）：直接执行返回 `completedFuture` / `failedFuture`；
     - `RoomActorExecutor`（mainserver）：`RoomActorRuntime.invoke(roomId, work)`（已有 `ActorTypeEntry.invoke` 的 future）；
     - `ShardRoomExecutor`（crossserver）：投组级 Actor；若当前线程已在分片 Actor 上下文，内联执行并返回已完成 future；
       否则通过 `CrossActorDispatcher.invoke(...)` 返回 future；
     - 未来远程实现天然返回 future。
   - `RoomManager.join/leave/ready/command` 直接 `return executor.execute(roomId, () -> ...)`；
     无结果操作（`offline`/`voteNextRound`/close 清理）调用后对失败记日志，不静默吞异常。
   - 拒绝/异常语义统一：邮箱满、运行时关闭、任务内异常都落到 future 的失败完成；`RoomManager` 不再手工 `new CompletableFuture`。
   - `RoomManager.createRoom` 改为并发安全：房号计数器按 `RoomType` 用 `AtomicInteger`（或经 `RoomExecutor` 串行化），
     房表/玩家索引用 `ConcurrentHashMap`；补并发建房测试。

5. **运行时装配收敛**
   - 删除 `RoomHost` 静态装配方法；`RoomExtension` 只做组合根：
     `new RoomManager(new RoomActorExecutor(actors), new RoomPushLinks(...), settlementPort, new RoomTimerScheduler(actors), ...)`。
   - `DdzRoomUnit` 拆为：
     - `crossserver.room.RoomUnit`：通用房间承载（协议适配 + `RoomManager` + 租约 fence + 票据 + 指标）；
     - `crossserver.match.MatchUnit`：通用匹配裁决（按 `roomType` 取 `RoomType` 座位数/队列作用域）；
     - `games/doudizhu-room` 的 `DoudizhuPlugin`：注册 `doudizhu` `RoomType` 与 `DoudizhuHandler`（含 `DoudizhuCommands`），
       跨服 `RoomUnit` 与游戏服 `RoomExtension` 都从插件列表装配。
   - 构造函数：每个类只保留 1 个生产构造器 + 1 个包内测试工厂/builder，删除 5 套重载。

6. **匹配模块独立**
   - `mainserver.module.match`：`MatchFlowService`（改 `match.found` → `room.create` → 绑定 → `2_103/2_104`）、
     `MatchRuntime`、`PeerMatchOperation`、`MatchCommandListeners`（`2_5/2_6`）。
   - `RoomExtension` 不再创建/安装匹配流程；新增 `MatchExtension`（或由 `MatchRuntime.install` 在组合根接线），
     匹配扩展依赖 `RoomRuntime` 查询 `RoomType`，但不被 `RoomExtension` 反向依赖。
   - 绑定中的房型来自 `match.found.roomType`；缺失绑定且房型不可判定时返回明确错误，不回落默认游戏。
   - `MatchFlowService.DEFAULT_ROOM_TYPE` 删除；`RoomCommandListeners.enterCrossRoom` 不再有 `"doudizhu"` 回落。

7. **purpose 与命名中性化（无兼容层）**
   - `RoomCalls.PURPOSE = "room"`、`MatchCalls.PURPOSE = "match"`（替换 `ddz-room` / `ddz-match`）；
     模块类 `DdzMatchModule` → `MatchModule`，`DdzRoomModule` → `RoomModule`；
     配置模板、部署 yaml、测试、报告同步更新。
   - 服务发现文件指向新类；旧 purpose 名不保留双启双读逻辑（部署切换由发布流程负责）。
   - 斗地主相关标识（`DoudizhuExtension`、`DoudizhuListeners`、`DoudizhuHandler`、`DoudizhuCommands`、
     `DoudizhuPlugin`、`com.zyd.game.doudizhu` 规则包）只存在于 `games/doudizhu-room` 与 mainserver 的斗地主插件包。

8. **常量 / import 规范**
   - 协议命令字、结果码、响应消息名全部走公共常量：
     - 通用 `RoomCommands`（`2_*`）、`CrossResultCodes`（`server-rpc`）、`DoudizhuCommands`（`3_*` + 响应名常量或枚举）；
     - 不再在业务分支写 `"2_2"` / `"OK"` / `"doudizhu"` / `"BidResp"` 字面量。
   - **禁止方法体全限定名**：除了同名冲突（如两个 `Route`）或协议消息字符串常量（`ProtobufMessage.create("pkg.Msg")`）
     外一律 `import`；javadoc `{@link}` 能 import 的同样简写。
   - 每轮改动后跑 FQN 校验：
     `grep -R "com\\.zyd\\.game\\." --include=*.java <模块>/src/main | grep -v ":package \\|:import "`，
     剩余项必须都是字符串常量、javadoc 或有意消歧并注释原因。

9. **`DoudizhuListeners` 去掉 `dispatch`**
   - 删除私有 `dispatch` 与 `forwardCross`；公共逻辑提取到 `DoudizhuCommandService`（或通用 `RoomGameCommandClient`）：
     会话校验、本地 `RoomManager.command` / 跨服 `room.gameCommand`、回包、异常映射。
   - 四个注解入口（引擎要求每个 cmd 一个方法）只保留一行：
     `handleBid(...) -> commands.execute(BID, RESP_BID, requestMsg, session)`；
     响应类名用常量/枚举，不传魔法字符串。
   - 与 `RoomCommandListeners` 的跨服客户端合并为一份，避免两套编解码/错误翻译。

10. **通用消息字节编解码下沉到 `protobuf-support`**
    - 新增 `com.zyd.game.protobuf.support.MessageBytes`（名称可定稿时再统一）：
      - `byte[] encode(Message message)`：真实 protobuf 消息按 `getSerializedSize` + `writeTo` 一次写出；
        `message == null` 返回 `null`；不可序列化消息（`HashMessage`，`getSerializedSize/writeTo` 抛
        `UnsupportedOperationException`）明确抛出 `UnsupportedOperationException`/`ProtobufException`；
      - 需要「测试替身/无描述符消息不报错」的调用边界，用显式的 `tryEncode(Message) -> Optional<byte[]>`
        （或调用方 catch 后降级为空 payload），**不在通用工具里默默吞掉所有异常返回 null**；
      - 反向给房间插件提供 `decode(byte[] payload, Class<T>/* 或描述符名 */)` 仅作可选便利，**不在通用层解析游戏协议**，
        跨服 `GameHandler` 自己按 `3_*` 用 `ProtobufMessage`/描述符解析。
    - 位置：`protobuf-support`（不依赖 engine / server-rpc / actor，mainserver、crossserver、server-rpc、gm 都能用）；
      `engine-api` 的 `CmdPayloadFormat.MessagePayload` 同类字节逻辑后续可委托给它，但不强行改网络帧路径。
    - 调用点归位：
      - `room.gameCommand` 的 `payload` 由通用跨服客户端（`RoomGameCommandClient` / `DoudizhuCommandService` 背后的通用层）
        用 `MessageBytes.encode` 生成；`DoudizhuListeners` 不再出现 `encodeRequest` 与 `ByteArrayOutputStream`；
      - `RoomCommandListeners.forwardCross` 中空命令的 `new byte[0]` 与 `room.leave/ready/nextRound` 的语义化 RPC
        （无 payload）一致；跨服读 payload 也只经 `MessageBytes`/`ProtobufMessage`。
    - 验收：`grep -R "encodeRequest|ByteArrayOutputStream" mainserver/.../module/doudizhu` 为 0；
      `MessageBytes` 单测覆盖真实 protobuf 往返、null、`HashMessage` 拒绝；`DoudizhuListeners` 仅剩入口与响应组装。

### 2.2 并发与异步执行规范（虚拟线程 × CompletableFuture）

> **线程模型目标（2026-12-27 明确）**：**虚拟线程上允许同步等待**，业务逻辑尽量写成同步风格（`join()/get()`、
> gRPC blocking stub、JDBC、Jedis 直接调），只有确实需要非阻塞组合时才写异步语义；**平台线程不允许被等待/阻塞**
> （只做调度、非阻塞 I/O、短 CPU 工作）。以下规则与 §2.2.1 的 gRPC 治理都服从这个目标。
>
> 背景：JDK 25 下 `CompletableFuture.join/get` 经 `LockSupport.park` 挂起，虚拟线程会解绑载体线程（不阻塞平台线程）；
> JDBC/Jedis 的 socket 读写与连接池等待、gRPC 1.86 `blockingUnaryCall`（`ThreadlessExecutor` 用 `LockSupport.park`）
> 在 JDK 25 虚拟线程上都会解绑载体且不再被 `synchronized` 钉住。但这只解决「等的时候不占平台线程」，
> 仍需治理：平台线程上的等待点、Actor 内等待自己、下游资源/信号量与连接池上限、CPU 工作占载体。

**分层职责**

| 层 | 写法 | 原因 |
|---|---|---|
| 请求入口（会话 lane / RPC 虚拟线程） | 同步风格：`future.get(timeout)` 或 `future.join()` | 虚拟线程挂起不占载体，代码直白；超时必须显式 |
| 执行器边界（`RoomExecutor` / 跨服 RPC / Redis） | 返回 `CompletableFuture<T>` | 拒绝、异常、超时统一走 future；远程实现天然异步 |
| Actor 消息体内 | **禁止阻塞等待**；用 `thenCompose`/`whenComplete` 续投下一条消息，或同 Actor 内联执行 | 不占 Actor 并发窗口、不形成「自己等自己」的逻辑死锁 |
| 后台扇出 / 批量 I/O | `Executors.newVirtualThreadPerTaskExecutor()` + 信号量限流 | 不为每个任务池化线程，只限制下游资源与在途量 |

**规则**

1. **入口同步化、边界 future 化**
   - 外部线程（网关 RPC、会话虚拟线程）调用 `roomExecutor.execute(roomId, work).get(timeout, unit)` 即可；
   - 业务编排优先写成顺序代码，不要为了异步而异步堆回调；并行步骤才 fan-out。
2. **Actor 内绝不等待自己 / 互等**
   - `ShardRoomExecutor` / `RoomActorExecutor` 在同一 Actor 上下文内联执行并返回已完成 future；
   - 跨 Actor 依赖用续投（`whenComplete -> invoke/submit 下一条消息`），不允许 A 消息体等 B、B 等 A；
   - `DEADLINE_EXCEEDED`/超时错误应能追溯到「错误地在 Actor 内 join」而不是静默卡死。
3. **虚拟线程不池化，限流放入下游信号量**
   - 禁止 `newFixedThreadPool` 承载虚拟线程；统一使用 `Executors.newVirtualThreadPerTaskExecutor()`（或用结构化并发作用域）；
   - 用 `Semaphore` 对准 Redis/DB/gRPC 的在途预算，等待许可发生在虚拟线程上（可挂起不占载体）；
   - CPU 密集计算仍走平台线程池 / ForkJoinPool，不占用虚拟线程调度器。
4. **结构化并发（可选，JDK 25 preview）**
   - JDK 25 的 Structured Concurrency 仍是预览 API（需 `--enable-preview`）。项目若暂不启用，使用
     `newVirtualThreadPerTaskExecutor()` + `CompletableFuture.allOf` + 显式超时/取消；启用后优先 `StructuredTaskScope`，
     获得失败自动取消兄弟任务、作用域结束强收敛的语义。
5. **超时与取消统一**
   - 所有外部等待必须有 `get(timeout)` / `orTimeout` / `completeOnTimeout`；`CompletableFuture.cancel(true)` 后实现需响应中断；
   - 虚拟线程对 `Thread.interrupt()` 友好，取消应中断正在阻塞的 IO。
6. **不要用默认执行器做阻塞任务**
   - `CompletableFuture.supplyAsync(...)` 不带 executor 会落到 `ForkJoinPool.commonPool()`（平台线程），
     阻塞任务必须显式传虚拟线程执行器或专用执行器；`thenApply` 默认在完成线程上执行，回调里只做轻量操作或续投。
7. **上下文传递：`ScopedValue` 优先于 `ThreadLocal`**
   - JDK 25 的 `ScopedValue`（JEP 506）用于请求追踪 id、租户、租房上下文等不可变数据，作用域结束自动失效，避免高并发
     虚拟线程下 `ThreadLocal` 副本膨胀 / 泄漏；
   - 少数可变调用态标记（如 `DdzRoomUnit.onShardActor`）可保留 `ThreadLocal`，但必须在 `finally` 中清理，
     且不得跨异步线程传播。
8. **指标观察口径**
   - 关注队列等待、Actor 邮箱积压、信号量等待时长、下游 P99、in-flight；虚拟线程数量本身不作为容量指标。

**代码范式（改造后）**

```java
// 1) 外部入口（虚拟线程）：直接等待，有界超时
RoomEnterReply reply = roomExecutor.execute(roomId, () -> unit.enter(req))
        .get(2, TimeUnit.SECONDS);

// 2) Actor 内部：不 join，续投下一步
step1Async().whenComplete((result, error) ->
        executor.execute(nextRoomId, () -> handleStep1(result, error)));

// 3) 后台并行扇出：虚拟线程 + 信号量
try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
    // 每个任务外层先 downstream.acquire()/release()
}
```

**禁止清单（评审与测试守卫）**

- Actor 消息体 / 房间 `Supplier` 内出现 `CompletableFuture.join()/get()` 等待同一执行器；
- 业务代码使用 `ForkJoinPool.commonPool()` 或 `supplyAsync` 无 executor 执行阻塞调用；
- 无超时的 `join()/get()`；
- 用固定线程池承载虚拟线程，或无界创建后台线程不设下游信号量；
- 在异步回调中依赖 `ThreadLocal` 未清理的状态。

**验收**

- `RoomExecutor` 拒绝/取消/任务异常都在 future 中可见，不悬挂；
- 单测：在 Actor 线程内调用 `roomExecutor.execute(roomId, ...)` 走内联路径不死锁（`DdzRoomUnitActorRuntimeTest` 思路推广，在 `crossserver`/`mainserver` 各覆盖）；
- 请求线程（虚拟线程）`.get(timeout)` 在超时/取消时释放等待，不遗留线程；
- 信号量限流用例：许可耗尽时虚拟线程挂起而非占满载体；下游恢复后完成；
- 代码检查：业务模块无 `supplyAsync(` 无 executor 的阻塞调用、无无界 `join()`。

### 2.2.1 gRPC 阻塞等待治理（必须解决）

**问题**
- `RpcServer` 未配 executor → gRPC 服务处理器、拦截器跑在默认平台线程池；
  `CrossServerHost.handlers()` 的 `dispatcher.call(actorKey, ...)`（内部 `invoke(...).join()`）与 `PeerService` 的 handler
  若同步等 Actor/DB/Redis，睡的是平台线程，违背线程模型目标。
- 客户端 `RpcChannel.call` 用 `ClientCalls.blockingUnaryCall`：gRPC 1.86 实现是 `ThreadlessExecutor.waitAndDrain()`
  的 `LockSupport.park(this)`，**在虚拟线程上可安全阻塞（解绑载体）**；但若调用方本身是平台线程（Netty event loop、
  定时调度线程）就会占住平台线程。
- 定时线程里的等待也需要清理：`CrossServerHost`（`crossserver-lease-tick`）、`CrossServerRouterGateway`
  （`crossserver-router-refresh`）在平台调度线程里调 control-plane/JDBC/HTTP；`DdzRoomUnit.timers`
  （`ddz-room-timer`）在平台调度线程里 `dispatcher.call(...).join()`。

**方案（保留同步写法，不要求业务改异步回调）**

1. **`rpc-core` 的 `RpcServer` 使用虚拟线程每任务执行器**
   - 构造 `Executor`：`Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("grpc-server-", 0).factory())`，
     通过 `NettyServerBuilder.executor(executor)` 注入；`RpcServer` 持有并在 `close()` 时关闭（`AutoCloseable` 生命周期）。
   - 效果：gRPC 服务 handler / 拦截器 / `PeerCallServer` 全部在虚拟线程上运行；`dispatcher.call(...).join()`、
     JDBC、Jedis、`RpcChannel.call` 等同步等待自动解绑载体，业务与处理器代码保持同步风格。
   - 不要用 `directExecutor()`：那会把阻塞挪回 Netty event loop（event loop 是平台线程，禁止阻塞）。
   - gRPC 内部用串行化执行器保证单流回调顺序；`newThreadPerTaskExecutor(虚拟线程工厂)` 每个回调任务一条虚拟线程，
     unary 场景成本低。若后续引入流式消息，再评估每回调建线程的开销（届时可用每流单虚拟线程串行泵，不改 event loop 语义）。
2. **`RpcChannel` 双 API：同步 + 可选异步**
   - 保留同步 `call(...)`（blockingUnaryCall，deadline 必填），约定**只在虚拟线程上下文调用**；在测试/诊断环境加
     `BlockingGuard`（非虚拟线程调用记 WARN 或测试断言失败），防止平台线程退化。
   - 新增 `callAsync(...) -> CompletableFuture<DynamicMessage>`：用 `ClientCalls.futureUnaryCall` 适配，保留 deadline；
     只给必须非阻塞的上下文（Netty event loop 回调、无虚拟线程的扩展点、并行扇出编排）使用；回调里只做非阻塞操作或
     显式切到虚拟线程执行器。
3. **平台线程上的等待点逐一清理（同属本项验收）**
   - `CrossServerHost.scheduler`：调度线程只负责触发；把 `coordinator.tick` 主体投到虚拟线程执行器（防重入），
     调度线程不做 DB/HTTP 等待。
   - `CrossServerRouterGateway.scheduler`（`crossserver-router-refresh`）：同样只触发，刷新任务（placement/warZone feed）
     交虚拟线程执行器。
   - `DdzRoomUnit.timers`（`ddz-room-timer`）：`schedule` 到期任务改用 `dispatcher.invoke(...)` fire-and-forget
     （timer 不需要结果），不再在平台调度线程 `call().join()`；失败记日志/指标。
   - `CrossMetricsHttpServer`：`HttpServer` 执行器改虚拟线程执行器（或保持非阻塞读取；低优先级但顺带统一）。
   - `ActorControlPlane` 已使用 `Thread.ofVirtual()`；实施时核对会话/房间/匹配 lane 的运行线程、测试替身仅测试用同步执行器。
   - `PeerService`（mainserver）handler 随 `RpcServer` 虚拟线程执行器自动受益；handler 内的同步调用保持同步写法。
4. **验收/测试**
   - 集成测试：gRPC handler 内断言 `Thread.currentThread().isVirtual()`（`rpc-core` 加一个测试 service；`PeerService`/
     `CrossServerHost` 各验一次）。
   - 并发阻塞冒烟：N 个并发 RPC，handler 内同步等 1s（模拟 `dispatcher.call`/DB），在低载体并行度下全部完成、
     无 `DEADLINE_EXCEEDED`/线程池耗尽；用 JFR `jdk.VirtualThreadPinned` 检查无载体钉住。
   - `RpcChannel.call` 在平台线程调用被 `BlockingGuard` 抓到（测试覆盖），并验证 `callAsync` 不从 commonPool/event loop 阻塞。
   - 平台线程审计：生产代码中每一处 `new Thread` / `Executors.newSingleThreadScheduledExecutor` / `newFixedThreadPool` /
     `newCachedThreadPool` 要么是「调度触发 / 非阻塞」，要么任务体已切到虚拟线程执行器；清单写入实施记录。
   - 定时线程清理后：`crossserver-lease-tick`、`crossserver-router-refresh`、`ddz-room-timer` 线程栈在等待下游时不再
     停在 `ReentrantLock.lock`/`CompletableFuture.join`。

## 3. 目标包结构

```
misc/src/main/java/com/zyd/game/misc/room/
  core/     Room, Seat, RoomPhase, RoomType, GameHandler, GameContext, GameView, GameCommand,
            RoomCommands, RoomResultConst, RoomMetrics, TimerScheduler, RoomLinks, SettlementOutcome
  runtime/  RoomManager, RoomExecutor, LinksFactory, SettlementPort, RoomRuntime
  plugin/   GamePlugin（可选 SPI：RoomType + GameHandler 的装配描述）

server-rpc/src/main/java/com/zyd/game/rpc/match/
  RoomCalls, RoomContract, RoomCreate*, RoomEnter*, RoomLeave*, RoomReady*, RoomNextRound*,
  RoomGameCommand*, RoomTicketEnter*, RoomCommandReply（结果码）, CrossResultCodes,
  MatchCalls, MatchContract, MatchJoin*, MatchCancel*, MatchFound*, MatchResultRoute

mainserver/src/main/java/com/zyd/game/gameserver/module/room/
  RoomExtension, RoomCommandListeners, RoomPushLinks, RoomTimerScheduler, RoomRuntime
  runtime/RoomActorRuntime, runtime/RoomActorExecutor
mainserver/src/main/java/com/zyd/game/gameserver/module/match/
  MatchExtension, MatchFlowService, MatchRuntime, MatchCommandListeners, PeerMatchOperation
mainserver/src/main/java/com/zyd/game/gameserver/module/doudizhu/
  DoudizhuExtension, DoudizhuListeners, DoudizhuCommandService
  （仅保留游戏服适配；规则/局面/房型注册在 games/doudizhu-room）

games/doudizhu-room/
  com/zyd/game/gameserver/module/doudizhu/
    DoudizhuPlugin, DoudizhuHandler, DdzRound, DoudizhuCommands
  com/zyd/game/doudizhu/   ← 原 games/doudizhu 并入（Card/Deck/CardPattern/PlayValidator/GameScorer 等）
  META-INF/services/...    ← 如有插件 SPI
（删除 games/doudizhu 独立 Maven 模块；如未来确定要做“纯规则 SDK/模拟器”，再从单一模块导出独立 artifact）

crossserver/src/main/java/com/zyd/game/crossserver/
  room/     RoomModule, RoomUnit, ShardRoomExecutor, CrossRoomTimers, CrossRoomLinks,
            SettlementForwardingPort, ticket 相关调用（ticket 契约仍在 server-rpc.ticket）
  match/    MatchModule, MatchUnit
  （删除 DdzMatchModule / DdzRoomModule / DdzMatchUnit / DdzRoomUnit 命名与其中斗地主常量）

games/doudizhu-room 同时提供跨服侧插件：
  DoudizhuPlugin（RoomType=doudizhu、GameHandler=DoudizhuHandler、座位/超时配置）
```

## 4. 数据流（改造后）

### 4.1 建房 / 进房

1. 客户端 `2_0 CreateRoomReq{roomType}` → `RoomCommandListeners` → `RoomManager.createRoom`；
   查 `RoomType`（无默认回落），房主占座，回 `roomId`。
2. 客户端 `2_1 JoinRoomReq{roomId}` → 本地有房：`RoomManager.join`（future 在房间 Actor 执行）；
   本地无房：经通用跨服客户端调 `room.enter{roomId, leaseEpoch}`（不含硬编码房型；跨服按 `roomId` 定位房间，
   房间的 `RoomType` 已在建房时确定）。
3. 跨服 `RoomUnit.enter`：代次校验 → `RoomManager.join` → 回 `RoomEnterReply`；房间不存在回 `ROOM_NOT_FOUND`。

### 4.2 对局命令

1. 客户端 `3_0..3_3` → `DoudizhuListeners` → `DoudizhuCommandService.execute(BID/…)`；
   本地有房：`RoomManager.command` → `GameHandler(DoudizhuHandler).onCommand`；
   本地无房：通用客户端（`MessageBytes.encode` 把 `Message` 转 `payload`）调 `room.gameCommand{roomId,userId,gameCmd,payload,leaseEpoch}`。
2. 跨服 `RoomUnit` 只按 `op=gameCommand` 分派，不识别 `3_*`；`payload` 交给房间的 `GameHandler` 解析。
3. `2_2/2_3/2_4` 分别走 `room.leave` / `room.ready` / `room.nextRound`，跨服不再 `switch` 客户端命令字。

### 4.3 匹配

1. 客户端 `2_5/2_6` → `MatchCommandListeners` → 跨服 `MatchModule/MatchUnit`；
   `roomType` 必填，按注册 `RoomType` 取座位数/配置；队列键仍按组隔离 `match:<scope>:<roomType>:<bucket>`。
2. `match.found` → `PeerMatchOperation` → `MatchFlowService` 用 `notice.roomType()` 调 `room.create` → 绑定 → `2_103`。

## 5. 不兼容变更清单（一次性切换）

| 变更 | 旧 | 新 |
|---|---|---|
| 跨服 purpose | `ddz-match` / `ddz-room` | `match` / `room` |
| 房间命令 RPC | `room.command(RoomCommandRequest{cmd,...})` | `room.leave/ready/nextRound/gameCommand`（删除 `room.command`） |
| `RoomEnterRequest` 字段 | 含 `roomType` | 删除 `roomType`（房间自身持有 `RoomType`）；版本 +1 |
| 斗地主包/模块 | `games/doudizhu` 独立模块 + `games/doudizhu-room` | 单一 `games/doudizhu-room` 模块（规则包并入） |
| 类名 | `DdzMatchModule/DdzMatchUnit/DdzRoomModule/DdzRoomUnit` | `MatchModule/MatchUnit/RoomModule/RoomUnit` |
| `DoudizhuListeners` | `dispatch/forwardCross` 私有方法 | 删除，逻辑进 `DoudizhuCommandService` / 通用客户端 |
| `DoudizhuListeners#encodeRequest` | 斗地主监听器内手写 `Message → protobuf 字节` | 下沉 `protobuf-support` `MessageBytes.encode`，通用客户端调用 |
| `RoomExecutor` | `void submit` | `<T> CompletableFuture<T> execute(roomId, Supplier<T>)` |
| 匹配处理归属 | `module.room` 内 | `module.match` |
| 房型回落 | `"doudizhu"` 默认 | 无默认，未找到 `RoomType` 即参数错误 |
| 测试执行器 | `SyncExecutor` | `DirectRoomExecutor`（misc 状态机）/ 真 Actor（mainserver & crossserver 集成） |

协议升级要求：两端同版本上线（`RoomEnterCodec` 已有版本检查，所有改动版本号 +1；部署文档同步）。

## 6. 分阶段施工顺序与验收

| 阶段 | 内容 | 验收 |
|---|---|---|
| P0 文档与基线（当前） | 本文档、规划状态、测试基线 | 文档评审通过；现有测试可运行 |
| P1 常量化 + FQN 清理 | 完成 `CrossResultCodes`/`DoudizhuCommands` 覆盖；按 §2.8 清全限定名；`protobuf-support` 新增 `MessageBytes` 及单测；不改变行为 | 编译与全量相关测试绿；FQN grep 白名单清零；`MessageBytes` 覆盖真 protobuf / null / HashMessage |
| P2 `RoomExecutor` future 化 + 并发安全 + 线程模型 | 新接口/三个执行器；`RoomManager` 改造；`createRoom` 并发安全；删除 `RoomHost` 静态装配；`RpcServer` 虚拟线程执行器；`RpcChannel` 同步/异步双 API 与 `BlockingGuard`；清理 `lease-tick`/`router-refresh`/`ddz-room-timer` 的平台线程等待（§2.2、§2.2.1） | `misc` 单测覆盖 future 异常传播/拒绝；`RoomManagerTest` 并发建房；gRPC handler 断言运行在虚拟线程；并发阻塞冒烟与 JFR 无钉住；mainserver/crossserver 集成测试绿 |
| P3 通用房间去斗地主化 + 匹配拆模块 | 删 `DEFAULT_ROOM_TYPE`/`"doudizhu"` 回落；匹配命令/流程迁 `module.match`；`RoomType` 必填 | 源码守卫：通用 room/match 包无 `doudizhu`/`ddz` 字面量与 import；匹配/房间集成测试绿 |
| P4 跨服通用 `RoomUnit`/`MatchUnit` + 语义化 RPC | 新契约与编解码、删除 `room.command`、purpose 改中性、`RoomUnit` 支持插件注册；斗地主插件注册 | `crossserver` 单元+真 Redis 压测/混沌通过；`server-rpc` codec 往返；mainserver 语义调用通过 |
| P5 斗地主插件归位 + 模块合并 | `DoudizhuPlugin`/`DoudizhuHandler`/`DdzRound` 与纯规则并入 `games/doudizhu-room`；`DoudizhuCommandService`；删除 `dispatch`；删 `games/doudizhu` 模块与 mainserver 未用依赖 | 斗地主全链路（建房/进房/叫分/出牌/结算/重连/跨服）用例绿；插件注册测试证明 `RoomUnit` 不含斗地主类型 |
| P6 文档、报告与清理 | 更新 README/规划/部署配置/迁移说明；删除废弃代码与测试替身；避免遗留双实现 | `rg` 无旧符号/旧 purpose/旧 RPC 引用；全量回归通过 |

### 6.1 实施验收记录（2026-12-28 完成）

| 阶段 | 状态 | 交付与验证 |
|---|---|---|
| P1 常量化 + FQN 清理 | ✅ 完成 | `CrossResultCodes` / `DoudizhuCommands` 覆盖；目标模块方法体全限定名清零；`protobuf-support.MessageBytes` + 单测（真 protobuf / null / HashMessage） |
| P2 `RoomExecutor` future 化 + 并发安全 + 线程模型 | ✅ 完成 | 三个执行器（`Direct` / `RoomActor` / `Shard`）；`createRoom` 并发安全；删除 `RoomHost` 静态装配；`RpcServer` 虚拟线程执行器；`RpcChannel.callAsync` + `BlockingGuard`；下游 per-channel `Semaphore` 预算（默认 256，同步等待带截止时间、异步耗尽快速失败 `RESOURCE_EXHAUSTED`）；`RoomUnit` 有界等待改用 `orTimeout + resultNow`；`CrossActorDispatcher.call` 默认 10s 超时并有显式超时重载；并发阻塞冒烟与 JFR `jdk.VirtualThreadPinned` 用例通过；`CrossRoomTimers` 调度线程只投递任务、不执行业务阻塞，并配置取消即移除与延迟/周期关闭策略 |
| P3 通用房间去斗地主化 + 匹配拆模块 | ✅ 完成 | 匹配流程迁 `mainserver.module.match`（`MatchExtension`、`MatchCommandListeners`）；删除默认房型回落；`extension.yaml` 增 `MatchExtension`；源码守卫覆盖 `mainserver.module.room/match` 与 `crossserver.room/match`，无 `doudizhu/ddz` 字面量或 import |
| P4 跨服通用 `RoomUnit`/`MatchUnit` + 语义化 RPC | ✅ 完成 | 通用模块 `crossserver.match.MatchModule/MatchUnit` 与 `crossserver.room.RoomModule/RoomUnit`；`MatchUnit` 按 `RoomType.maxSeats()` 裁决并拒绝未注册房型；`GamePlugins` 在两处组合根装配，`RoomManager.register(GamePlugin)` 全量校验后原子提交；`RoomUnit` 所有写操作（`enter/leave/ready/nextRound/gameCommand` 及 `enterByTicket`）严格校验 `leaseEpoch == ownerEpoch`（缺失/旧代次回 `NOT_OWNER`）；`RoomEnterRequest` 删除 `roomType`，`RoomEnterCodec` 请求版本 3；`RoomLeave/Ready/NextRound` 请求版本 2 且带 `leaseEpoch`（旧版本明确拒绝）；`room.command` 及其请求/编解码器已删除，替换为 `room.leave/ready/nextRound/gameCommand`；purpose 中性化为 `room`/`match` |
| P5 斗地主插件归位 + 模块合并 | ✅ 完成 | 纯规则与房间适配并入 `games/doudizhu-room`（统一包 `com.zyd.game.doudizhu`），删除独立 `games/doudizhu` 模块、`games/pom.xml` 模块项与 `mainserver` 未用依赖；`DoudizhuExtension` 只校验 `DoudizhuPlugin` 已由 `GamePlugins` 注册；`DoudizhuListeners` 仅保留协议入口并委托 `DoudizhuCommandService`；通用 `RoomGameCommandService` / `RoomCrossClient` 收敛游戏命令与语义房间 RPC 的编码、租约代次与错误翻译；`RoomUnitPluginTest` 用测试房型 `room-test`（2 座）覆盖 `create/enter/ready/gameCommand/leave/enterByTicket`，证明通用层不依赖斗地主 |
| P6 文档、报告与清理 | ✅ 完成 | README、`crossserver/README.md`、房间/跨服/故障恢复设计、压测与混沌报告、规划索引同步到 `room`/`match` 与通用类名及模块合并口径；压测/混沌用通用单元与真 Redis/MySQL 复跑通过；临时日志清理 |

**验收证据**

- 目标单测/集成：`protobuf-support`（含 `MessageBytes`/codec 往返与旧版本拒绝）、`misc`（`RoomManager` 注册原子性、future 异常传播/拒绝、并发建房）、`rpc-core`（`RpcServerVirtualThreadTest` 7 条：虚拟线程执行、并发阻塞冒烟、per-channel 信号量耗尽、JFR 无钉住）、`crossserver`（`RoomUnitTest` / `MatchUnitTest` / `RoomUnitPluginTest` / `CrossActorDispatcherTest` / 源码守卫 / 三战区/结算/流程）、`mainserver`（房间/斗地主/通用源码守卫）、`games/doudizhu-room`（规则与插件）、`server-rpc`（`RoomExtensionsCodecTest`）。
- 真 Redis 压测（2026-12-28，WSL Redis 8.0.5，`CrossMatchLoadTest` 2/2 通过，1.716s）：
  - 1000 人单 matcher：999 匹配 / 333 桌 / 1 排队；`joinHandler` p50 26.5ms、p99 42.1ms；`matchWait` p99 7ms。
  - 999 人双 matcher：999 匹配 / 333 桌 / 0 残留 / 305 次领取冲突，无重复成桌或重复 `match.found`。
- 真 MySQL/Redis 混沌（2026-12-28，Windows MySQL 5.7.44 + WSL Redis 8.0.5，`CrossServerNodeChaosTest` 2/2 通过，69.54s）：
  - `room-owner-killed`：epoch 1→2 后旧 owner 返回 `ROOM_NOT_FOUND`，备机新房座位正常。
  - `match-owner-killed`：Redis 队列存活，备机完成成桌，剩余队列 0。
- 受影响模块全量回归（2026-12-28）：`mvn -B '-Duser.language=en' '-Dmaven.test.failure.ignore=true' -pl protobuf-support,misc,server-rpc,rpc-core,games/doudizhu-room,mainserver,crossserver -am test`（仅用于收集跨模块完整结果）。共 **3422 条 / 0 错误 / 105 跳过**；唯一失败为既有基线 `SourceHygieneTest.noSynchronizedInMainSources`（命中 HEAD 已存在且本轮未修改的 `engine-api` 3 处 `synchronized`，非本次改动引入）。受影响模块其余全绿：`mainserver` 1423 条中 1 条该基线失败 / 37 跳过，`crossserver` 168 条 0 失败 / 12 跳过（真 Redis/MySQL 外部依赖用例按 Assume 跳过，已另行显式运行通过），`games/doudizhu-room` 46 条 0 失败，`misc` 503 条 / 43 跳过，`server-rpc` 338 条 / 8 跳过，`rpc-core` 10 条 0 失败，`protobuf-support` 43 条 0 失败。

**部署提醒（不兼容变更）**

- 游戏服与跨服必须同版本上线：purpose 改为 `room` / `match`；房间操作改为语义化 `room.leave/ready/nextRound/gameCommand`；`room.enter` 请求版本 3；`leave/ready/nextRound` 请求版本 2 且必须携带当前路由 `leaseEpoch`。
- 部署配置的 purposes/指标标签/告警规则同步改为 `room`、`match`；`games/doudizhu` 独立模块不再存在，发布件只携带 `games/doudizhu-room`。

## 7. 明确不做 / 不在本方案范围

- 路径 B（客户端直连跨服、`linkMode=B`、跨服网关鉴权/签名）——不引入；`room.command` 删除后不保留兼容直连入口。
- A6-3b GM 强制解散（仍按原规划待定产品语义）。
- 房间状态持久化/跨重启恢复（仍维持内存态、切主丢失）。
- 双协议并存 / 旧 `ddz-*` purpose 双读 / 旧 `room.command` 双支持——**不做**。
- 真正的纯规则 SDK 独立 artifact：当前并入 `games/doudizhu-room`；未来若有模拟器/工具需求再单独导出。

## 8. 风险与应对

- **破坏性大**：purpose、协议、RPC、类名同时变更 → 采取 P1–P6 分阶段小步提交，但每个阶段都保持可编译可运行；
  P4 协议升级明确要求两端同版本部署。
- **测试面广**：`crossserver` 压测/混沌/多进程用例与 mainserver 集成用例强依赖 purpose 名与 `room.command`，
  在 P4 统一更新并由全量回归把关。
- **插件 SPI 过度设计**：只保留 `GamePlugin` + `RoomType`/`GameHandler` 最小接口；不引入反射扫描、不强加 Spring。
- **`RoomExecutor` future 化影响所有调用方**：先改 `misc` 与两个执行器，调用方按编译错误逐个迁移，不保留 `void submit` 旧方法。
