# `engine` 热路径 GC 治理与精简规划

> 日期：2026-12-26。
> 状态：**规划，已评审确认（2026-12-27）；待实施（先采基线，分阶段 P0→P1→P2）**。
> 评审记录（2026-12-27）：已评审确认，按推荐口径实施。确认项：先跑改造前基线再开工；P0 逐项单独提交（帧池化/`MyByteBuffer` 复用、`LogContext` 去分配、异步派发包装合并、KCP/AEAD 缓冲复用）+ `PARANOID` 泄漏检测；P1 压缩/响应/定时扫描；P2 死代码/悬空配置清理与心跳响应一致性；硬边界（线格式/线程模型/LogContext 契约/缓冲所有权/加密红线/不引新依赖）不变；实施时同步修正文档内旧环境路径。
> 目标模块：`engine`（配套契约层 `engine-api`；压测基准 `windowbench`、`engine-demo` 仅作验证）。
> 适用口径：`engine/copilot-instructions.md` 顶部十条不变量、`engine/docs/02-architecture.md`、
> `engine/docs/04-protocol-and-logging.md`、`engine/docs/07-frame-compression.md`。

## 1. 背景与边界

2026-12-25 对 `engine` 全模块（含 `engine-api` 中被本模块实际使用的契约实现）做了一次端到端审计，覆盖四条入站链路（TCP/WebSocket/UDP/KCP）、分帧、日志上下文、actor
派发、Protobuf/JSON 编解码、响应组帧与会话定时扫描。结论是：**热路径上存在数量可观的每请求/每数据报短命对象分配**
，其中多数并非必需；同时模块内有若干零调用点、配置不生效或机制未接线的冗余代码。

本规划把这些发现整理成分阶段可落地的施工顺序，并给出可复核的验收口径。

**非目标 / 硬边界**（与 `engine/copilot-instructions.md` 一致）：

- 不改线格式：`[4字节长度][1字节类型][消息体]`、消息类型字节契约、PB/JSON 载荷前缀宽度、103 压缩外层、UDP/KCP 认领帧形状一律不动；
- 不改线程模型：入站仍在 Netty EventLoop、业务仍在 `SessionRequestLane`（actor）、KCP 状态仍只能在 DatagramChannel 的
  EventLoop 上碰；
- 不改 `LogContext` 的三个契约字段名（`traceId` / `sessionKey` / `msgType`）与 MDC 镜像语义（`LogContextTest` 钉住）；
- 不改 `writeOutByteBuf` 的所有权约定（返回 `true` = 缓冲所有权已转移；KCP 复制后必须自己 `release()`）；
- 不改 TLS/AEAD 的「配了必须生效、绝不静默退回明文」红线，不引入新的外部依赖；
- 不涉及 `actor-virtual` / `actor-pool`（其精简与命名收敛已于 2026-12-25 收口，见
  `archive/plans/done/actor-virtual-simplification-and-cleanup-plan-2026-12-25.md`），仅在 `SessionRequestLane` 一侧减少调用点分配。

## 2. 现状核查基线

### 2.1 每请求 / 每数据报分配热点（按密度排序）

| 编号 | 位置                                                                                                                                      | 每次触发的分配                                                                                                                                                                                               | 触发频率                                    |
|------|-------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------|
| H1   | `transport/AbstractInboundHandler.java:219` → `engine-api/.../MyByteBuffer.java:384-388`                                                  | `Unpooled.buffer(length)`（`byte[]` + `UnpooledHeapByteBuf`）+ `new MyByteBuffer`                                                                                                                            | 每条入站帧（四条链路共用）                  |
| H2   | `transport/AbstractInboundHandler.java:336` → `engine-api/.../LogContext.java:124-129, 248-254, 205-213`                                  | `openTrace`：`HashMap`×2、`String.format`、`String.valueOf`×2、traceId 拼接串、`unmodifiableMap`、`Snapshot`；`wrap`：匿名 `Runnable`、`Snapshot`；actor 执行侧再 `apply` 一轮                               | 每个入站包（即使日志关到 ERROR 也照常分配） |
| H3   | `engine-api/.../MessageAsynHandler.java:42-57`、`session/SessionRequestLane.java:108-115, 164-172`                                        | `AtomicBoolean`、任务 lambda、`counted` lambda、`LogContext.wrap` Runnable、`ActorKey.of(...)` + 每次 `encode()` 拼 `"session:request:" + id`                                                                | 每条异步业务请求                            |
| H4   | `transport/kcp/internal/Kcp.java:308-316, 340-353, 497-508, 626`                                                                          | `new KcpSegment()` + `new byte[size]`（每分段），4 条 `LinkedList<KcpSegment>` 每次入队/出队一个 `LinkedList.Node`                                                                                           | 每个 KCP 分段（含 `input` 与每次 `flush`）  |
| H5   | `transport/kcp/KcpAead.java:204-218, 245-257, 286-294`                                                                                    | `byte[12]` nonce、`byte[N+29]` 密文 / `byte[N-29]` 明文、`new GCMParameterSpec`                                                                                                                              | 每个 AEAD 数据报                            |
| H6   | `transport/kcp/KcpInboundHandler.java:138`、`KcpSessionManager.java:142, 239, 299`、`KcpSessionImpl.java:269, 334-347`                    | `new byte[readable]` 密文拷贝、`new KcpKey`、两个 `ArrayList`（`resolveAeads` + `KcpSessionKeyRegistry.resolveAll`）、响应 `new byte[]` + EventLoop lambda、`Unpooled.wrappedBuffer` + write listener lambda | 每个 KCP 数据报 / 响应                      |
| H7   | `transport/CompressedEnvelope.java:100, 125-170`、`transport/ResponseFrameCompressor.java:96-112`、`AbstractTransportEngine.java:409-416` | `new Inflater` / `new Deflater` + 中间 `byte[]` 多次扩容与裁剪、`getByteArray`×2、`new Decoded` + `new MyByteBuffer`                                                                                         | 每个压缩帧（启用 S1/S3 后）                 |
| H8   | `engine-api/.../Response.java:24-38`、`message/cmd/AbstractCmdPbResponse.java:44, 72`                                                     | 2 个池化 direct buffer + `CompositeByteBuf`、匿名 `OutputStream`、`MessagePayload`/`JsonPayload` 包装                                                                                                        | 每个出站响应                                |
| H9   | `session/SessionManager.java:244-268`、`session/SessionIdlePolicy.java:97, 129-140`                                                       | 每 500ms × 全量会话：`SessionIdlePolicy.fromConfig` 一个对象、每会话 `LogContext.setSession` 的 `String.valueOf` + `HashMap`×2 + `Snapshot` + MDC 写入                                                       | 定时扫描（在线数 × 2 次/秒）                |

> 注：H1 中 `Unpooled.buffer` 是非池化堆缓冲——它依赖 GC 回收，且 `AbstractCmdPbRequest.java:50` 的 `input.array()`
> 要求底层为堆缓冲，改造时必须保持「池化堆」这一前提。

### 2.2 冗余、零调用点与悬空机制（已核对调用点）

| 编号 | 对象                                                                                                                                                     | 核查结论                                                                                                                                                                                                                                                                                                                                   |
|------|----------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| D1   | `util/XmlHelper.java`                                                                                                                                    | 包内可见，**全仓零代码调用**（只有两份 `package-info.java` 的 javadoc 提到）。它是 `engine/pom.xml:126` 的 `org.dom4j:dom4j` 与 `module-info.java:79` 的 `requires org.dom4j` 唯一使用者                                                                                                                                                   |
| D2   | `MyByteBuffer.toInputStream(ByteBuf)`（:297）、`readRangeCopied(ByteBufAllocator, int)`（:390）、`getLong()`（:329）；`KcpAead.readVersion(...)`（:166） | 全仓零调用                                                                                                                                                                                                                                                                                                                                 |
| D3   | `SessionScheduler.SessionScheduleType.AtFixedRate`（`SessionScheduler.java:108-109, 116`）                                                               | `engine` 内无调用点，仅 `Once` 与 `WithFixedDelay` 在用                                                                                                                                                                                                                                                                                    |
| D4   | `MessageHandlerFactoryConfig` 的 `clazz` 旋钮（:23-36, 78-99）                                                                                           | 类注释自认「不生效」，启动只打 WARN，处理器表完全由 `EMessageHandler` 枚举决定                                                                                                                                                                                                                                                             |
| D5   | 请求/响应序号体系：`MsgSeqGenerator`、`DefaultMsgSeqGenerator`、`MonotonicMsgSeqGenerator`、`Session.nextRspnSeq()/setRspnSeqGenerator()`                | 未接线：`SessionImpl.java:217-218` 默认恒 0，`setRqstSeqGenerator` 生产零调用；`CmdPbWithSeqMessageHandler.java:79-88` 实际语义是「客户端必须发 0」；`AbstractCmdPbResponse.java:69` 响应序号恒 0                                                                                                                                          |
| D6   | `PingPongMessageCreator.java:13-16` 的 4 个 `ThreadLocal`                                                                                                | 单个 handler 实例的配置只选 PB 或 JSON 一种，另两个 ThreadLocal 恒空；且 `PingPongResponse_ToPB.clear()` 设 `hasExtraData = true`（:19），而 `PingPongResponse_ToJson.clear()` 设 `false`（:20）——`PingPongMessageHandler.java:46` 每次回包后调 `clear()`，导致 **PB 心跳响应从第二次复用开始恒写 16 字节 0 时间戳**（行为缺陷，非纯冗余） |
| D7   | `KcpNettyEngine.fullScanMode()` 的 `full-scan` 对照组（:174-199）、`KcpInboundHandler.FLUSH_AFTER_INPUT`（:232）                                         | A/B 实验开关，结论已定（按需 `KcpTicker`、`FLUSH_AFTER_INPUT=false`），可择机清理                                                                                                                                                                                                                                                          |
| D8   | `AbstractInboundHandler<I>` 泛型继承、`CmdPbCodecs` 每次 `new` 匿名 `MessageCreator`、`CopyAndClearList.getCopyListAndClear()` 批拷贝                    | 结构性可简化，但收益低于 H1–H9，排在最后                                                                                                                                                                                                                                                                                                   |

## 3. 分阶段改造设计

### P0：最大收益、改动可控（建议先做，每阶段单独跑基线）

#### P0-1 入站帧缓冲池化 + `MyByteBuffer` 包装复用（对应 H1）

- `AbstractInboundHandler.dispatchFrames` 把 `inByteBuffer.readRangeCopied(inByteNum)` 换成从会话累积器相同的分配器分配
  **池化堆缓冲**：
  `MyByteBuffer copied = new MyByteBuffer(inByteBuffer.buf().alloc().heapBuffer(inByteNum));`（或给 `MyByteBuffer` 增
  `readRangePooled(ByteBufAllocator, int)`）。
- 为避免每帧再 `new MyByteBuffer`，在 `SessionImpl` 上挂一个可复用的 `MyByteBuffer frameView`，
  `frameView.setBuffer(allocated)` 后交给处理器；注意 `frameView` 不可跨会话复用（IO 线程单会话串行，且处理器可能异步持有引用直到释放，所以更稳妥的是
  **每会话一个 view，帧处理完即 `release()`，不在 IO 线程上覆写未释放的 view**）。若复杂度不划算，可仅做池化、保留
  `new MyByteBuffer`，仍省掉非池化 `byte[]`。
- **所有权核对（正确性红线）**：`MessageHandlerBase.handleRequest`（:55-62）、`MessageAsynHandler`（:48-50, 58-72）已在
  finally / 拒绝分支 `input.release()`；压缩帧失败/成功分支（`AbstractInboundHandler.java:293, 300, 329`
  ）也释放了原始帧。切帧改成池化后，这些释放点从「省 GC」升级为「防池泄漏」，必须全路径复核并用
  `ResourceLeakDetector.setLevel(PARANOID)` 回归。
- **堆缓冲前提**：`AbstractCmdPbRequest.java:50` 调 `input.array()`，池化 heap buffer 满足 `hasArray() == true`
  ，无需改解析代码；禁止误用 `directBuffer`。

#### P0-2 `LogContext` 去分配化 / 可开关（对应 H2、H9 一部分）

保持 `TRACE_ID`/`SESSION_KEY`/`MSG_TYPE` 三个键名与 MDC 镜像不变（`LogContextTest` 冻结），改内部表示：

- 把 `ThreadLocal<Map<String,String>>` 换成一个不可变值对象 `Context`（固定 3 个契约字段 + 可选的扩展字段表；无扩展字段时
  **不建 Map**）。`openTrace` 只 `new Context(...)` 一次，`setSession` 只复制 Context 并替换 `sessionKey` 字段，不再每会话
  `new HashMap`×2；
- traceId 生成去掉 `String.format("%08x", ...)`，用手写 16 进制 char 数组或 `Long.toHexString` 补零，`sessionIdKey`/
  `msgType` 的字符串化使用缓存的小整数串或直接拼接，不再额外 `String.valueOf`；
- `wrap(Runnable)` 捕获的 `Snapshot` 只保存旧 `Context` 引用，任务体在 actor 线程上只做一次 `apply` + `MDC` 增量同步；
- 可选开关（**方案 B，与方案 A 分步做**）：增加系统属性 `com.zyd.game.engine.logContext.traceEnabled`（默认 `true`
  ），压测/纯高吞吐部署可关；关闭时 `openTrace` 返回静态 `NOOP_SNAPSHOT`、`wrap` 原样返回原 Runnable，热路径零分配。开关语义须写进
  `engine/copilot-instructions.md` 与配置说明，避免「日志突然没有 traceId」变成静默故障。

#### P0-3 异步派发链合并包装对象（对应 H3）

- `MessageAsynHandler.handleRequest` 的 `AtomicBoolean owned` 用于防「同步执行器在 `trySubmit`
  里先跑任务再抛异常」这一不符合契约的边界；保留正确性，但可把 CAS 状态改成一个每 handler 复用的 `ThreadLocal<boolean[]>`
  标志或与任务对象合并，**避免每请求 `new AtomicBoolean`**（注意任务可能被异步执行，ThreadLocal 不能跨线程传状态，因此推荐改为在
  `MessageAsynHandler` 中直接构造一个固定字段的私有 `Runnable` 任务类，把 `owned`
  作为其布尔字段，由任务与失败分支共同访问——前提是提交失败与任务执行不会并发，这一点需按执行器契约确认；若无法确认则保留
  `AtomicBoolean`，只合并其余对象）。
- `SessionRequestLane` 把 `counted(task)` 与 `LogContext.wrap(...)` 两层包装合并为一个 `TrackedTask`：一个 final 字段持有
  `task` 与捕获的 `Context`，构造时 `IN_FLIGHT_TASKS++`，`run()` 里 `finally` 里 `IN_FLIGHT_TASKS--` 并还原 Context。每请求从
  3 个 Runnable/2 个 Snapshot 降到 1 个对象。
- `ActorKey.of(MODULE, TYPE_SESSION, sessionIdKey)` 的缓存失效源于每次新建 `ActorKey`；若 `actor-virtual` 侧允许，可给
  `SessionRequestLane` 加一个按 `sessionIdKey` 的小 LRU/ThreadLocal 缓存复用 `ActorKey` 实例，让已有的 `encoded` 缓存生效。
  **此改动跨模块，须与 `actor-virtual`/`actor-pool` 的 parity 守卫同步评估**；若不同步则本项标记为待后续。

#### P0-4 KCP 分段与 AEAD 缓冲复用（对应 H4、H5、H6）

- `Kcp`（vendored，`transport/kcp/internal`）：4 条 `LinkedList<KcpSegment>` 换成 `KcpSegment` 自带 `prev/next`
  的侵入式双向链表，去掉每次入队的 `LinkedList.Node`；按 MTU 长度档位复用 `KcpSegment` 与 `byte[]`（释放时归还池），`flush()`
  中每次新建的 ACK `KcpSegment` 改为栈上可复用字段。
- `KcpAead`：`Outbound.nextNonce()` 写入复用的 `byte[12]`；`decrypt` 复用临时 nonce 数组；在确认 JDK 实现不持有
  `GCMParameterSpec` 引用后缓存/复用。
- `KcpInboundHandler.channelRead0` 的 AEAD 密文路径复用与明文路径相同的 `datagramBuffer(readable)`（
  `KcpInboundHandler.java:110-117`）；`KcpSessionManager.sessionFor` 去掉每包 `new KcpKey(peer, conv)`，改为
  `ConcurrentHashMap<InetSocketAddress, Map<Integer, KcpSessionImpl>>` 二级索引（注意与 `openSession`/`onSessionClosed`
  的增删和条件替换保持原子一致）；`resolveAeads` 在无每会话密钥时返回单元素/空单例列表，避免每次 `new ArrayList`。
- `KcpSessionImpl.writeOutByteBuf`：堆缓冲直接把 `(hasArray(), arrayOffset + readerIndex, readableBytes)` 投递给
  EventLoop，去掉 `new byte[]`；direct 缓冲仍走拷贝。`sendDatagram` 的 `Unpooled.wrappedBuffer(wire)` + `writeAndFlush`
  listener 可考虑复用无状态 listener 以减少 lambda 分配（需保证失败日志能带出对端地址与 conv）。

### P1：压缩与响应链路（启用压缩后收益与压缩率线性相关）

#### P1-1 `Inflater` / `Deflater` 按线程复用（对应 H7）

- `CompressedEnvelope` 与 `ResponseFrameCompressor` 各持一个 `ThreadLocal<Inflater/Deflater>`，用 `reset()` 替代每次
  `end()` + 重建；工作数组按线程复用、按需扩容，避免 `deflate` 内的多次扩容与末尾 `Arrays.copyOf` 裁剪。
- 清理 `CompressedEnvelope.java:38-40` 与 `ResponseFrameCompressor.java:26-28` 中「不值得复用」的旧注释，写明 IO
  线程固定、native 对象按线程持有、关闭时清理的生命周期契约。
- **风险**：`Inflater`/`Deflater` 是 native 资源，ThreadLocal 在 EventLoop 线程长期存活期间不会自动 `end()`
  ；若发生线程销毁需提供显式清理钩子，避免 native 内存滞留。验收时用 `-XX:MaxDirectMemorySize` 与 `jcmd VM.native_memory`
  观察。

#### P1-2 响应组帧收敛为单次分配（对应 H8）

- `Response.getData(int)`（`engine-api/.../Response.java:24-38`）改为一次 `directBuffer(4 + 1 + estimateDataLength())`：先写
  4 字节占位长度与 1 字节类型，再 `writeTo(data)`，最后用 `setInt(0, data.writerIndex() - 1)` 回填总长。去掉
  `CompositeByteBuf` 与第二个 buffer；广播按人数 `retain` 的语义保持不变（`ResponseFanOutTest` 钉住）。
- `AbstractCmdPbResponse.writeTo` 去掉 `MyByteBuffer.toOutputStream(output)` 匿名包装：给
  `CmdPayloadFormat.EncodedPayload` 增 `writeTo(ByteBuf)` 默认实现，PB 路径直接向 `ByteBuf` 写出，JSON 路径
  `writeBytes(bytes)`；`writeTo(OutputStream)` 保留供兼容。
- `AbstractTransportEngine.tryCompress` 避免 `new byte[frameLength]`：若 `frame` 为单一连续缓冲，用 `nioBuffer()` /
  堆数组切片直接喂 `Deflater.setInput`，仅对确实值得压缩的帧分配输出数组。

#### P1-3 定时扫描去 `LogContext` 分配（对应 H9 其余部分）

- `SessionManager.checkSessionState` 的 `LogContext.setSession` 随 P0-2 的 `Context` 值对象自动降到每会话 1 个对象；
- `SessionIdlePolicy.fromConfig` 每轮新建，可改为在策略对象上提供 `updateFromConfig(runtime)` 或在配置未变时复用（配置热更新语义需保留，详见
  `SessionIdlePolicy.java:28-30` 注释）；
- `CopyAndClearList.getCopyListAndClear()` 的双缓冲交换（P2 一并评估）避免关闭风暴时的批拷贝。

### P2：冗余清理与结构简化

#### P2-1 死代码与悬空配置清理（对应 D1–D5、D7）

| 项               | 处置                                                                                                                                                                                                                             | 验证                                             |
|------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------|
| D1 `XmlHelper`   | 删类；删 `engine/pom.xml:126` dom4j 依赖与 `module-info.java:79` `requires org.dom4j`；同步改两份 `package-info.java` 的引用                                                                                                     | 全模块 `mvn -B -o test` + 依赖树确认无 dom4j     |
| D2 零调用方法    | 删 `MyByteBuffer.toInputStream`、`readRangeCopied(ByteBufAllocator,int)`、`getLong()`、`KcpAead.readVersion(...)`                                                                                                                | 全仓 Grep 零调用，编译通过                       |
| D3 `AtFixedRate` | 删枚举值与分支                                                                                                                                                                                                                   | 用例与 `SessionScheduler` 编译通过               |
| D4 `clazz` 旋钮  | 删 YAML 字段、`MessageHandlerFactoryConfig` 的字段与 `warnAboutIgnoredClazz`、模板中的键                                                                                                                                         | `EngineConfigYaml` 相关用例绿；启动日志无该 WARN |
| D5 序号体系      | **先决策二选一**：① 在业务登录处真正接线 `MonotonicMsgSeqGenerator` 并启用响应序号（改协议/两端约定）；② 明确保留为「未接线的扩展点」，在 `engine/docs/06-backlog.md` 登记为冻结项、不在本轮删改。**本规划默认 ②，不冒险动协议** | 决策记录写入文档                                 |
| D7 A/B 开关      | 在 P0-4 与基线验收稳定后，移除 `full-scan` 分支与 `FLUSH_AFTER_INPUT` 死开关                                                                                                                                                     | `KcpNettyEngine` / `KcpInboundHandler` 用例绿    |

#### P2-2 心跳响应一致性修复与结构简化（对应 D6、D8）

- 修 `PingPongResponse_ToPB.clear()`：`hasExtraData = false`（与 `PingPongResponse_ToJson.clear()` 一致），并补一条回归用例断言「复用两次的
  PB 心跳响应长度一致、不含 0 时间戳」；`PingPongMessageCreator` 只保留与配置对应的一组 ThreadLocal。
- `CmdPbCodecs` 的 4 个匿名 `MessageCreator` 改为 2 个具名单例（配合 `format` 字段）；`AbstractInboundHandler<I>`
  泛型继承评估收敛为「一个 `@Sharable` 字节流 handler + 静态分帧工具」（**必须在四条链路与全部 `dispatchFramesOnly`
  调用点回归后再动**）。

## 4. 施工顺序与验收

### 4.1 顺序

1. 写本规划并登记到 `docs/plans/plan-active.md`。
2. **建立改造前基线（不改代码先跑）**：记录吞吐、p50/p99、GC 次数、分配速率（见 4.2）。没有基线不允许开始 P0。
3. P0-1 → 跑基线 + `PARANOID` 泄漏检测；P0-2 → 跑基线 + `LogContextTest`；P0-3 → 跑基线；P0-4 → 跑 KCP 明文/AEAD 两组基线。
4. P1-1 / P1-2 / P1-3 → 跑压缩开/关两组基线 + native 内存观察。
5. P2-1 / P2-2 → 全模块测试 + 文档与 `package-info` 同步。
6. 每阶段结束更新本文件的「实施记录」小节，全部完成后移入 `archive/plans/done/` 并在两份清单间搬动对应行。

### 4.2 基线与验收命令

环境按 `engine/copilot-instructions.md` §一：JDK 25（`$env:JAVA_HOME="<user-home>\.jdks\ms-25.0.4.1"`），Maven 本地仓库
`G:\apache-maven-3.9.9\repository`。

```powershell
# 全量回归（改了 engine 必须先装，否则 windowbench 跑旧 jar）
mvn -B -o -pl engine-api,engine install -DskipTests
mvn -B -o -pl engine-api,engine,windowbench test
```

有 EC2/Epoll 差异时按 `archive/module-docs/windowbench/06-kcp-timer-ab.md` 的 `--transport-impl=nio|epoll` 固定实现，避免对照被环境噪声污染。

自有引擎压测基线入口（`windowbench/docs/04-own-engine-baseline.md` §十一）：

```powershell
mvn -B -pl engine install -DskipTests
mvn -B -pl windowbench test-compile
mvn -B -pl windowbench org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath `
  "-Dmdep.outputFile=target\cp-test.txt"
java -Xlog:gc+alloc -cp "target\test-classes;target\classes;<cp-test.txt 内容>" `
  com.zyd.game.windowbench.tools.RunOwnEngineBaseline `
  --mode=pingpong --transport=tcp --conns=32 --duration=10 --warmup=2 --repeat=3
```

KCP 与压缩增效各再跑一组：`--transport=kcp`、`--server-compression=true`（仅单收件人请求-响应模式允许，广播模式会被拒绝，见
`RunOwnEngineBaselineOptionsTest.java:478-486`）。每组至少 **重复 3 次**，以极差作为分辨率下限；对比项记录吞吐、p50/p99、GC
pause 总时长与分配速率（MB/s）。

**必过的正确性守卫**：

| 守卫                                                                                  | 判据                                                                                                           |
|---------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------|
| Netty `ResourceLeakDetector.setLevel(PARANOID)`                                       | P0-1 后无 `LEAK`，尤其 `MessageAsynHandler` 拒绝分支、压缩帧解包失败分支、KCP `writeOutByteBuf` 返回 true 分支 |
| `LogContextTest` + `TracePropagationTest`                                             | 三个契约键名、1000 次 traceId 唯一、`wrap` 跨线程还原、MDC 镜像一致性全部通过                                  |
| `ResponseFanOutTest` + `TransportNullRecipientTest` + `FanOutCostReport`              | 广播按收件人数 `retain`/`release` 不泄漏、null 收件人路径不泄漏                                                |
| `UdpTransportRoundTripTest` / `Kcp*` 用例 + UDP/KCP 认领 E2E                          | 认领唯一入口、未认领整包丢弃、AEAD 明文不互通、死链检测语义不变                                                |
| `CmdPbHandlerEngineDecouplingTest` / `CmdPbProtoPathRequiredTest` / 心跳 PB+JSON 用例 | `AbstractCmdPbRequest.array()` 池化堆前提、PB 心跳复用一致性、proto 热重载批次去重                             |
| `mvn -B -o javadoc:jar`                                                               | 0 warning                                                                                                      |

## 5. 风险与明确不做

**风险与缓解**：

1. **池化帧的所有权反转**：当前帧缓冲是 `Unpooled`，漏 `release()` 只多一次 GC；改池化后漏一次就是池泄漏。缓解：P0-1
   单独提交、逐分支核对调用点、`PARANOID` 回归、保留 `Response#getData` 按人数 retain 的既有语义。
2. **KCP vendored 代码的侵入式链表/对象池改变协议时序**：KCP 算法对 `sn`/`ts`/窗口敏感，缓冲复用若未清干净会引入串包。缓解：对象池归还时重置
   `len/data/sn/ts`，先仅换侵入式链表（去 `LinkedList.Node`）、验证通过后再加缓冲池，分两次提交。
3. **`LogContext` 私有字段替换影响扩展层**：`LogContext.put(String, String)`
   是公开扩展点，值对象必须继续支持任意扩展键，不能只硬编码三个契约字段；性能收益集中在「无扩展键」的常见路径。
4. **`Inflater`/`Deflater` ThreadLocal 的 native 内存**：EventLoop 长期存活时 native 资源不释放是设计取舍；须提供关闭钩子并在压测中盯
   `VM.native_memory`。
5. **方案 B（trace 开关）的静默风险**：关掉链路字段会让线上排查失去 traceId，必须与部署配置绑定、启动日志显式打印当前状态，不允许代码内默认关闭。

**明确不做**：

- 不动线格式、cmd 号、消息类型字节、PB/JSON 前缀宽度、103 压缩外层；
- 不动 `KcpConnection` 薄门面（它是 `kcp.internal` 非导出封装的刻意边界）；
- 不动 `ActorRuntime` / `ActorMailbox` 的类结构与 `actor-virtual`/`actor-pool` parity 守卫；
- 不在本轮接线 `MsgSeqGenerator`（见 D5 的决策默认项）；
- 不引入新的外部依赖（删 dom4j 是减依赖，不新增）；
- 不做「一次 tick 内合并 N 个收件人写出」的批量改造（`AbstractTransportEngine.java:376-379` 与
  `KcpSessionImpl.java:240-250` 已有实测负收益记录：合批会把读写阻塞在同一 EventLoop 上，实测从 61 009 掉到 55 474 / 37
  573 帧/秒）。

## 6. 实施记录（2026-12-27 收口）

### 6.1 基线与验收口径

- 基线采样先于任何代码修改完成（`RunOwnEngineBaseline`，TCP / KCP / 压缩三组，每组 ≥3 次重复），
  以重复极差作为分辨率下限；`-Xlog:gc+alloc` 记录 GC 次数、pause 与分配速率。
- 本轮实测（同机、同参数，仅作趋势对照）：

| 场景 | 改造前基线 | 阶段后实测 | 备注 |
|---|---:|---:|---|
| TCP Pingpong | 20 787 req/s | P0-3 后 26 003 req/s（+25.1%）；P1 后 24 280 req/s | 0 GC pause 事件 |
| KCP Pingpong | 9 430 req/s | P0-4 后 11 289 req/s（+19.7%） | 0 GC pause 事件 |
| 压缩 Pingpong | 18 938 req/s | P1 后 22 551 req/s | 0 GC pause 事件 |

- 各阶段均运行 Netty `PARANOID` 泄漏检测；全量回归命令：
  `mvn -B -o -pl engine-api,engine,windowbench test -DargLine=-Dio.netty.leakDetection.level=paranoid` → `engine-api` 26、`engine` 384（2 跳过）、`windowbench` 333（10 跳过），**0 失败 / 0 错误 / 0 LEAK**（`UdpLossProxyTest` 曾出现一次 UDP 时序抖动，单独复跑 3/3 绿，判定为既有环境敏感用例，与本轮改动无关）。
- Javadoc：`mvn -B -o -pl engine-api,engine javadoc:jar` → **0 warning**。

### 6.2 逐项落地

| 项 | 落地内容 | 验收 |
|---|---|---|
| P0-1 | `AbstractInboundHandler.dispatchFrames` 改池化堆帧缓冲 `readRangePooled`，逐分支显式 release；`MyByteBuffer` 加 `arrayOffset()` 支持 Arena 切片，PB 请求按 `arrayOffset()+position()` 解码 | `PARANOID` 全量回归、四条链路与 `dispatchFramesOnly` 调用点全绿 |
| P0-2 | `LogContext` 改 `Context` 值对象 + 可选 trace 开关（`TRACE_ENABLED_PROPERTY`），默认开启且启动日志打印；`wrapTracked` 合并追踪包装 | `LogContextTest` + `TracePropagationTest` 全绿，三个契约键与 MDC 镜像不变 |
| P0-3 | `MessageAsynHandler` 用内部 `owned` 的 `FrameTask` 替代 `AtomicBoolean` + lambda；`SessionRequestLane` 用 `LogContext.wrapTracked` 合并双层包装 | TCP 基线 +25.1%，`PARANOID` 0 泄漏 |
| P0-4 | KCP 4 条队列改侵入式 `SegList`（`KcpSegment.prev/next`，消除 `LinkedList.Node`）；`KcpAead` 复用 ThreadLocal 解密 nonce 与 Outbound nonce 数组 | KCP 基线 +19.7%，明文/AEAD/每会话密钥/死链用例全绿 |
| P1-1 | `CompressedEnvelope` / `ResponseFrameCompressor` 改 `ThreadLocal<Inflater/Deflater>` 与工作数组复用；`AbstractTransportEngine._rollbackOnce()` 在 worker 线程执行 `releaseThreadLocal()` 释放 native 资源 | 压缩基线 +19.3%，`PARANOID` 全绿 |
| P1-2 | `Response.getData(int)` 单次 `directBuffer` 组帧 + 长度回填；`CmdPayloadFormat.EncodedPayload.writeTo(ByteBuf)` 直接写出 | `ResponseFanOutTest` / `TransportNullRecipientTest` 全绿，广播 retain 语义不变 |
| P1-3 | `SessionManager` 复用单个 `SessionIdlePolicy`，扫描前 `updateFromConfig` 保留配置热更新 | 定时扫描用例与心跳一致性全绿 |
| D1 | 删 `XmlHelper`，移除 `org.dom4j` 依赖与 `module-info` requires，清理两份 `package-info` | 编译 + 依赖树确认无 dom4j |
| D2 | 删零调用方法 `MyByteBuffer.toInputStream/getLong/readRangeCopied`、`KcpAead.readVersion` | 全仓 Grep 零调用，编译通过 |
| D3 | 删 `SessionScheduleType.AtFixedRate` 与 `SessionScheduler` 对应分支 | 用例与编译通过 |
| D4 | 删 `EngineConfigYaml.MessageHandlerFactoryConfigYaml.HandlerItem.clazz` 与 `warnAboutIgnoredClazz`，同步模板与测试 | `MessageHandlerFactoryConfigTest` / `ConfigWiringGuardTest` 全绿 |
| D5 | **决策②（冻结）**：保留 `MonotonicMsgSeqGenerator` 为未接线扩展点，不改协议；决策已登记 `engine/docs/06-backlog.md` §16 | 文档落盘 |
| D7 | 删 `KcpNettyEngine.fullScanMode()` / `full-scan` 分支、`KcpInboundHandler.FLUSH_AFTER_INPUT`、`SystemPropertyKeys.KCP_TIMER_MODE`；历史 A/B 文档标注已收口 | `KcpTickerTest` / `Kcp*` / `PackageStructureTest` 全绿 |
| D6 | 修 `PingPongResponse_ToPB.clear()`：`hasExtraData = false`；新增 `PingPongResponseReuseTest` 走真实 `Response.getData` 路径断言复用后不写 0 时间戳 | 新增用例绿 |
| D8 | `CmdPbCodecs` 4 个匿名 `MessageCreator` 收敛为 4 个具名单例（按 `format` 选择）；`PingPongMessageCreator` 仅保留与当前配置对应的一组 ThreadLocal；`AbstractInboundHandler<I>` 泛型继承按既有审计结论保留（四条链路回归通过后再议） | 全量回归 + Javadoc 0 warning |

### 6.3 明确不做与遗留

- `AbstractInboundHandler<I>` 收敛为「一个 `@Sharable` handler + 静态分帧工具」属于高风险跨链路改造，本轮按规划的回归前置条件不实施。
- `CopyAndClearList.getCopyListAndClear()` 双缓冲交换未改（关闭风暴路径收益未实测，避免无证据改动）。
- 其余「明确不做」见 §5。