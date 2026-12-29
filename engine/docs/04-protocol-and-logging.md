# engine 文档：协议层、日志链路与多引擎

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§一、§二十·八 …）保持不变，便于原文里的交叉引用继续有效。
> **定位（2026-12-29 整理，LLM 先读）**：现行；§十一/§十七/§十八。

## 十一、扩展 PB 消息的协议层：两个轴 + 一个注册表（改动前必读）

`message/xt` 这套编解码是**客户端与服务器之间的字节契约**。它由两个正交的轴定义：

| 轴 | 取值 | 决定什么 |
|---|---|---|
| `CmdWireMode` | `WITH_SEQ` / `WITHOUT_SEQ` | 帧内有没有 4 字节序号；以及消息类型字节（`MessageTypes` 的 4 / 2） |
| `CmdPayloadFormat` | `PROTOBUF` / `JSON` | cmd 的长度前缀宽度；载荷怎么解析、怎么序列化 |

4 种线格式：

```
WITH_SEQ    + PROTOBUF : [4字节总长][类型4][4字节序号][1字节cmd长][cmd][protobuf]
WITHOUT_SEQ + PROTOBUF : [4字节总长][类型2]           [1字节cmd长][cmd][protobuf]
WITH_SEQ    + JSON     : [4字节总长][类型4][4字节序号][1字节cmd长][cmd][utf8 json]
WITHOUT_SEQ + JSON     : [4字节总长][类型2]           [1字节cmd长][cmd][utf8 json]
```

**为什么这么拆**（改之前先看这条，否则很容易"优化"回原来的形状）：
上一版是 4 个 `*_FromPB` / `*_FromJson` 请求类 + 4 个 `*_ToPB` / `*_ToJson` 响应类，
每个都抄了一遍"读/写序号、读/写 cmd、算长度"。这些抄本**改错一处不会编译失败**，
只会让那一种组合的 cmd 与载荷边界错位 —— 症状是"消息发出去没人回"或"对端读出乱码后断开"，
从日志上看不出是哪一层。现在每件事只有一个定义点：

| 想改什么 | 改哪里 |
|---|---|
| 序号字段宽度、消息类型字节、要不要序号 | `CmdWireMode` / `CmdPayloadFormat.seqFieldLength()` |
| cmd 长度前缀宽度、载荷解析与序列化 | `CmdPayloadFormat` |
| 帧内字段的读写顺序、长度算法 | `AbstractCmdPbRequest`（读）/ `AbstractCmdPbResponse`（写） |
| `(帧格式, 载荷格式) → 实现` 的配对 | `CmdPbCodecs` |
| `cmd → 下行消息类名` 的查询与报错 | `CmdPbMessageMapping` |

**长度算法与写出算法必须在同一个类里**（`AbstractCmdPbResponse`）：`estimateDataLength()`
算出的是外层 `[4字节总长]`，`writeTo` 写出的字节数必须与之相等。两者不一致时帧要么被截断、
要么吃掉后面报文的字节，而对端只会"卡住等剩余字节"。上一版这两个方法分散在 4 个类里，
PB 版用 `getSerializedSize()`、JSON 版用 `bytes.length`，任何一处改动都看不到另一处。

**JSON 载荷必须"先序列化再算长度"**：`JsonFormat` 的输出不保证两次调用逐字节相同
（字段顺序/空白由打印器决定），所以 `CmdPayloadFormat.JSON.encode()` 里序列化一次并留住
`byte[]`，长度取它的 `length`。分成两个方法就会写出"长度与实际字节不符"的帧。

**两处刻意的类型区分**：
- 请求类型分成 `AbstractCmdPbWithSeqRequest` / `AbstractCmdPbWithoutSeqRequest`
  两个**类型**（而不是一个类型 + 构造参数）：这样"在无序号帧上读序号"编译不过。
  载荷格式只是构造参数，不影响业务代码。
- 序号当前恒写 0（`AbstractCmdPbResponse.writeTo`），**不要**顺手改成回写请求的 seq ——
  对端是按"恒 0"实现的（见 `CmdPbWithSeqMessageHandler` 的类注释）。

**失败语义（改过，需知悉）**：`cmd` 查不到下行消息定义时，上一版抛无上下文的
`NullPointerException`；现在 `CmdPbMessageMapping` 抛 `IllegalStateException` 并在消息里列出
三条常见原因（cmd 大小写、`<resp>` 缺失、映射文件没加载）。若哪天真有代码 catch NPE 兜底，
会在这里暴露出来。

**依赖口径（踩过一次）**：`com.google.protobuf:protobuf-java` 在 engine 的 pom 里是
**compile** 作用域，不是 test —— 主代码 `message/MessageUtil` 直接用
`MessageOrBuilder` / `TextFormat`。写成 `test` 之后 `MessageUtil` 立刻编译失败
（`找不到符号 com.google.protobuf.MessageOrBuilder`），而报错指向的是"协议库"，
看不出是作用域问题。用例侧的 `CmdWireFixture` 也用它（现场构造描述符集），compile 已覆盖。

**用例怎么做到自包含**：引擎测试树里有一份**唯一的**自建协议测试样例 `CmdWireFixture`
（`src/test/java/com/zyd/game/engine/message/cmd/CmdWireFixture.java`）：用 `protobuf-java` 的
`DescriptorProtos` **现场构造**一份最小 `FileDescriptorSet` + 一份同构的 `proto_mapping.xml`
（默认写到 `target/xt-wire-fixture/`，也可写到任意临时目录），再传给真实的
`ProtobufDescriptorPool` / `ProtobufMappingPool`。走的是同一条解析路径，但离线可跑、结果确定。
**不使用**仓库里外部的 `业务服工程` 构建产物（那些 `.ds` / `proto_mapping.xml` 不在
classpath 上，而且不该让自有模块依赖一个"最终会被删掉的模块"的输出）。

它有三个使用者，覆盖"字节级 → 装池 → 端到端"三段：
`CmdPbWireFormatTest`（4 种线格式的完整字节）、`handler/CmdPbProtoPathRequiredTest`
（配齐路径 → 装池成功）、`transport/CmdPbEndToEndRoundTripTest`（真实 socket 一条 CmdPb 往返）。
**改测试样例就是改这三条的共同输入**，所以定义只留一处。

### 十一·一、客户端侧**不复用**这两个类（2026-10-10 核查，回答"windowbench 是否与 engine 共用"）

**结论：没有共用，而且按设计不该共用。** 三个硬事实：

1. **`CmdPbCodecs` / `CmdPbMessageMapping` 是包内可见的服务端内部件**：两者都是
   `final class`（**没有** `public`），签名绑在 `MyByteBuffer` / `MessageCreator` /
   `AbstractCmdPb*Request` 上 —— 它们是服务端入站/出站的编解码注册表，不是客户端 API。
2. **`game-platform/windowbench` 不依赖 engine**：其 pom 的依赖是 actor / base-util / proto / slf4j /
   log4j / netty 显式模块 / junit；全仓
   `game-platform/windowbench/src` 对 `CmdPb*` **零引用**（旧引擎名只出现在注释里）。
   （2026-10-26：`dbconnector` 已删除 —— 它没有声明许可证，且会传递引入 GPL-2.0 的 mysql 驱动；
   它唯一的作用「解密配置里的数据库口令」由 `fleet/WorkspacePasswordCipher` 承接。
   `protobuf3-wrapper` 同样已删除，改由自有模块 `com.zyd.game:proto` 提供编解码。）
3. **"两处独立实现"是原版就有的架构**：`server/原版压测工具` 也自带一份
   `client/MessageCodec` + `client/PbCodec`，同样不复用服务端编解码；复制版只是跟着改包名。

**字节一致是核过的**（这是"能不能替代"的判据，不是声称）：
windowbench `MessageCodec.encode` 产出 `[int32 length][msgType][cmdLen=1][cmd][payload]`，
`length = 1 + 1 + cmd + payload`；engine-demo `SimpleWebSocketClient.innerWrapWrite` 写的是
`[int32 length = data.length][data]`，而 `write4Xt` / `write4Admin` 把 `requestType`(msgType)
作为 `data` 的**第 1 个字节**、cmd 用 `putPrefixedString(cmd, 1)`。常量也对得上：
`MESSAGE_BYTE_NUM_SIZE = 4`、`XT_PB_MESSAGE_CMD_STRING_PREFIX_LENGTH = 1`、
`XT_JSON_MESSAGE_CMD_STRING_PREFIX_LENGTH = 1`（`ConfigConst`）。
engine 用例里的 `CmdPbWireFormatTest.withoutSeqFrame` = `putPrefixedString(cmd, 1) + payload`，
与 windowbench 的帧内布局逐字段对应。

**覆盖差异（不是缺口，已由用例钉住）**：engine 支持 4 种线格式，windowbench 的
**帧格式轴**（无序号 / 带序号）两种都实现并与 engine 真实编解码对过字节；
**载荷格式轴**（Protobuf / JSON）在本层不需要代码 —— 两种格式的 cmd 前缀宽度都是 1
（`XT_PB_…` 与 `XT_JSON_…` 两个常量当前取值相同），载荷在本层是不透明字节，
"发 JSON"只是把 JSON 字节当 payload 传进来。这与 gameclient 的实际用法一致。

**2026-10-10 已闭环**：原来"没有一条真实往返用例把两边接起来"这件事，现在由 windowbench 的
三条用例覆盖（engine 只作 **test 作用域**依赖）：
`client/EngineWireCompatibilityTest`（4 条：字节双向 × 帧格式轴两个取值）
与 `client/EngineWebSocketRoundTripTest`（1 条：真实 WebSocket 一跳，真客户端 + 照抄本模块
`WebSocketChannelInitializer` 的管线，最后一环用 engine 真实编解码）。
踩到的两个坑（自建 proto 测试样例污染进程级池、WS 帧内容是 direct buffer 被
`MyByteBuffer.array()` 拒绝）写在 `game-platform/windowbench/copilot-instructions.md` §八 —— 只写一处。

---

## 十七、日志链路：字段、跨线程传播、以及"接收集"的边界（2026-10-14）

**触发条件**：改请求处理链路（入站分帧、lane 提交、事件分发、定时任务、关服），
或者准备接入日志收集（ELK / Loki / Fluent Bit / 自建管道）。

**要解决的问题**：一次业务请求会跨三次线程 —— Netty IO 线程（收包、分帧）→
会话串行通道（actor 虚拟线程，跑业务）→ 其间提交的定时任务与会话事件（调度线程、actor 线程）。
收集端只看到一堆按时间排好的行，**没有关联字段就无法回答"这个玩家这次登录到底发生了什么"**。
所以字段必须由引擎在**跨线程的那几跳**上显式带过去，而不是等接收集时再补。

### 十七·一、契约：三个字段名 + layout 写法

| 字段 | 含义 | 谁写 |
|---|---|---|
| `traceId` | 一次入站消息一个，跨线程跟随 | 入站入口 `AbstractInboundHandler#processOneMessage`（`LogContext.openTrace`） |
| `sessionKey` | 会话主键（`SessionIdentifier.getSessionIdKey()`） | 同上；定时器驱动的路径用 `LogContext.setSession` |
| `msgType` | 入站消息类型（协议层那 1 字节） | 入站入口 |

消费方的 layout 按这些名字取值，例如 log4j2：

`<PatternLayout pattern="%d %-5level [%X{traceId}] [%X{sessionKey}] [%X{msgType}] %logger{36} - %msg%n"/>`

logback 同理（`%X{traceId}`）。**改名等于让收集端静默取到空值** ——
所以 `engine-api` 的 `LogContextTest.theThreeFieldNamesAreFrozenContract` 把这三个字面量钉住，
改名必须先改那条用例（等于一次显式决定）。这与日志器名（`EngineLogger.LOGGER_NAME_PREFIX`）、
4 个系统属性键是同一类契约。

扩展可以加自己的键（`LogContext.put`，例如 `userId` / `roleId`）：引擎不解释它们，
但会把它们和契约字段**一起**跨线程带过去 —— 业务只要在处理请求时 `put` 一次，
后续同一链路的所有日志（含异步段）都带得上。这也是"引擎层面为接收集做准备"的落点：
机制与契约在引擎，业务字段由业务自己加。

### 十七·二、接线点（改链路时先看这张表）

| 跳线 | 谁在带 | 怎么带 |
|---|---|---|
| 入站消息（IO 线程） | `AbstractInboundHandler#processOneMessage` | `openTrace(...)` + `finally restore(...)`：IO 线程是**所有连接共用**的，不还原就会让下一个连接带上这个连接的会话键 |
| 引擎 → actor（**唯一通道**） | `SessionRequestLane.submit` / `submitDroppable` | `LogContext.wrap(task)`，在**提交方**捕获 |
| 定时任务（调度线程） | `SessionScheduler.schedule` | `LogContext.wrap(command)` —— 延迟关闭要能追到"哪个请求触发的" |
| 空闲检测 / 关会话（按会话的定时动作） | `SessionManager.checkSessionState` / `closeSession` | `LogContext.setSession(...)`：这条路径没有 traceId，但**必须有会话键**，否则"谁被踢下线"查不出来 |
| 关服线程 | `GameServerEngine#shutdown` | `LogContext.wrap(...)`，且**必须在 `new Thread` 之前**捕获 |

**判据（新增跳线时怎么判断要不要带）**：这个任务会不会在**另一条线程**上执行？
会 → 用 `LogContext.wrap` 在提交方包一层；如果它是"按会话的动作"但没有入站消息触发 → 再加 `setSession`。

**为什么不是 `InheritableThreadLocal`**：业务跑在 actor 的**虚拟线程**上，
虚拟线程不继承线程局部变量（JEP 444），平台线程池更是"谁先跑谁留值"。
所以只能"提交时捕获 → 执行前恢复 → 执行后还原"，即 `wrap` 的 `apply → try → finally restore`。

### 十七·三、为什么自带 ThreadLocal，MDC 只是镜像（实测，别改回去）

**实测（2026-10-14，`MdcProbe` 探针）**：`slf4j-simple 1.7.36` —— 也就是本模块用例的绑定 ——
提供的是 `org.slf4j.helpers.NOPMDCAdapter`：`MDC.put` 不生效、`MDC.get` 恒为 null。
若把 MDC 当真相，同一份代码在 log4j2 下正常、在 slf4j-simple 下**静默失效**，而用例也测不出来。
所以设计是：**`LogContext` 自己的 ThreadLocal 是真相，MDC 只是镜像**（镜像给消费方的 layout 用）。

镜像失败是静默的（日志照常输出、只是字段全空，看起来像"引擎没打字段"），
所以 `LoggingCommand` 启动时跑一次 `LogContext.isMdcMirrorUsable()` 探针，不可用就打一条 WARN
指名后果与出路（"收集端按 %X{traceId} 取不到字段，请换 log4j2 / logback 绑定"）。
**只 WARN 不抛异常**：进程内的链路关联不依赖 MDC，照样完整 ——
"失败路径要可见"在这里的落点是**启动期一条告警**，而不是让请求路径去处理绑定问题。

### 十七·四、已知边界（别高估）

- **不跨进程**：协议头是 `[4字节长度][1字节类型][消息体]`，没有放 traceId 的位置。
  要跨服务透传得先改协议；本轮只保证**进程内**链路完整。
- **入站入口与定时器那两条跳线没有端到端用例**（覆盖缺口，不是"已验证"）：
  前者要 `GameServerEngine`（构造它就读配置、起事件总线，而进程级 actor runtime 一旦关闭
  就不可重启，会污染同 JVM 的其它用例），后者要一个已启动的 `SessionScheduler`。
  它们与 `TracePropagationTest` 用的是同一个 `wrap` / `setSession`，属于"接线点"而非"新机制" ——
  所以那两条的保障是**代码审查 + 这张表**，不是用例。
- **业务侧直接写 `MDC` 的键会被下一次还原清掉**：扩展字段请走 `LogContext.put`。

### 十七·五、守卫与敏感性验证（1:1，实测）

| 用例 | 守什么 | 敏感性验证（撤掉缺陷 → 用例失败） |
|---|---|---|
| `LogContextTest`（engine-api，12 条） | 字段名契约、跨线程传播、还原不残留、MDC 探针不说谎 | 去掉 `wrap` 的 `finally restore` → `wrappedTaskRestoresWhatTheWorkerThreadHadBefore` 报 `expected:<mine> but was:<null>`（正是"线程复用串味"） |
| `TracePropagationTest`（engine，3 条） | 引擎**真的**在 lane 那一跳带了字段；没有上下文的提交**不继承**上一个任务的字段 | 把 `submit` 的 `LogContext.wrap(task)` 撤掉 → 2 条失败，`expected:<b0cf00000003> but was:<null>` |

两次都按协议复核过：还原 → 删 `target/classes` + `target/test-classes` → 重编译
（能看到 `Compiling 68 source files` / `Compiling 100 source files`，确认不是跑旧 class）。

---

## 十八、多个传输引擎同时对外服务：配置、路由、实测代价（2026-10-14）

**触发条件**：要同时接 TCP 客户端与网页端（WebSocket）；或者改 `transport.yaml` / `TransportManager`。

**改了什么**：`transport.yaml` 从"一个 `transportEngine.className`"变成 **`transportEngines` 列表**，
每项 = 一个监听端点（`className` 可省略 = TCP，`port` 必填）：

```yaml
transportEngines:
  - className: "com.zyd.game.engine.transport.tcp.TCPNettyEngine"
    port: 61234
  - className: "com.zyd.game.engine.transport.websocket.WebSocketNettyEngine"
    port: 61235
```

列表为空 = 没配 → 单个 TCP 引擎、端口取 `tcpServerPort`（改造前行为，向后兼容）。
**端口的来源从"读全局键"改成"构造参数"**（`AbstractTransportEngine` 的 `(server, port)` 构造器）：
改造前两个引擎的 `getPort()` 都返回 `config.getTCPSeverPort()`，所以第二个引擎必然在 `bind()` 时报
`Address already in use` —— "两个引擎同时服务"在那时是**做不到**的。

**启动期必须报出来的两类配置错误**（不要留给 Netty 的 `bind()`）：
`port` **没写**（POJO 用 `Integer` 而不是 `int` 才能区分"没写"与"写了 0"；0 是合法值 = OS 分配临时端口）、
两个端点**端口重复**。两条都指名是列表里的第几项。

**发响应要路由**：`TransportManager.sendResponse` 按"哪个引擎拥有这个会话"分组，
每个引擎只序列化一次（`Response.getData(收件人数)` 按人数 retain，见其 javadoc ——
"每个引擎都发一遍"会让非属主引擎白分配缓冲 + 白序列化一次）。
`getSession` / `closeSessionAsyn` / 两个会话计数同理：找属主 / 求和。

**实测代价（2026-10-14 复测，本机 Windows + JDK 25；standalone `main` 探针、空载、
每个引擎各连 1 个客户端；探针跑完即删）**

| | JVM 线程数 | 堆已用 | direct buffer | Netty 线程 |
|---|---|---|---|---|
| 基线（不启引擎） | 7 | 1.6 MB | 0 个 / 0 KB | — |
| 1 个引擎（TCP） | 10 | 5.6 MB | 2 个 / 1.0 KB | Boss×1 + Worker×1 |
| 2 个引擎（**各起一组**，改造前） | 13 | 5.7 MB | 5 个 / 4.0 MB | **Boss×2** + Worker×2 |
| 2 个引擎（**共享一组**，当前实现） | 12 | 5.6 MB | 5 个 / 4.0 MB | **Boss×1** + Worker×2 |
| 收尾（引擎全部回滚后） | 7 | 5.5 MB | 5 个 / 8.0 MB | Boss×0 + Worker×0 |

上面两行"2 个引擎"是**同一次会话、同一个探针跑两遍**：第二遍临时把
`TransportEventLoopGroups.acquire()` 改成"每次新建 + 各自计数"来还原改造前的行为，跑完即还原。
所以这张表内部可比，不与 2026-10-14 上半场那张旧表可比（旧表基线 9 线程 / 25.6 MB 堆，
direct buffer 也更多 —— 那是客户端发了数据的口径）。

- **共享省下的是 boss 线程**：`NIO_EVENT_LOOP_BOSS_THREAD_NUM = 1` 是"每个引擎一个"，
  共享后全进程 1 个（上表 13 → 12，`Boss×2` → `Boss×1`）。
- **worker 线程是"用到才起"**：探针里每个引擎只连 1 个客户端，所以两行都是 Worker×2；
  差别在**上限** —— `NIO_EVENT_LOOP_THREAD_NUM = 4`，各起一组时 2 个引擎最多 8 个 worker 线程，
  共享一组最多 4 个。两个常量都是**硬编码**（1 / 4），不按核数缩放。
- **每个引擎还有 1 个 `SessionScheduler` 线程**（每个 `SessionManager` 一个）——
  这一条共享组**省不掉**，所以共享之后仍是"每引擎 +2 线程"（worker + scheduler）。
- **旧表"+4 MB direct buffer / 引擎"的归因是错的**（2026-10-14 复测推翻）：
  两种变体的 direct buffer 一模一样（5 个 / 4.0 MB），说明那 4 MB 是**连接/分配器**成本，
  与"有几个 event loop 组"无关。上表的 direct 计数还随"客户端发了多少数据"变化，
  所以**不要**把它当"每引擎一组"的代价引用。
- **热路径代价 ≈ 6 ns / 响应 / 每个额外引擎**（实测 200 万次"这个会话是不是我的"查表：
  `ConcurrentHashMap.get` 未命中）。相对一次响应序列化（µs 级）可忽略。
- 空载 CPU 无可测差异。

**判据**：需要"两种协议共存"就开两个引擎 —— event loop 组是**共享的**（见十八·一），
多开的固定代价只剩 `SessionScheduler` 线程与连接成本。
反过来，只需要一种协议时别多开一个引擎：那部分开销与流量无关。

**顺带发现的两个问题**：
1. ~~`MessageHandlerFactory.execute()` 在**没配** `com.zyd.game.engine.protoDescSetPath` 时
   `new File(null)` → NPE，报错里看不出是"少配了一个系统属性"。~~ **已于 2026-10-14 修**：
   改为**启动期失败并列出缺的键**（同时拆掉反射包装，否则消息为 null）——
   见 §八·8 的"第三个同类阻塞"，守卫是 `handler/CmdPbProtoPathRequiredTest`（3 条）。
   用例里的 proto 路径**不再指向空目录**，改用自建测试样例 `CmdWireFixture` 并断言池里真的查得到；
   正面证据是 `transport/CmdPbEndToEndRoundTripTest`（真实 socket 一条 CmdPb 往返，见 §十一）。
2. `sendResponse` 在"一个引擎都没有"时会把响应**静默丢掉**（写多引擎用例时实测踩到：
   用例自己 `new` 了一个 `TransportManager`，而回包走的是引擎持有的那个实例，于是客户端什么都收不到）。
   **2026-10-14 已修**：把"没有引擎"拆成两种情况分别处置 —— **不在命令链上的实例 → 抛
   `IllegalStateException` 并指路（`engine.getTransportManager()`）**；链上实例但传输层还没启动 →
   只告警（合法中间状态）。守卫：`transport/TransportManagerSendResponseTest`（2 条）。

**守卫与敏感性验证（1:1，实测）**
- `transport/MultiTransportServeTest`（端到端，真实 socket：TCP 与 WS 同时各跑一次心跳往返）：
  ① 把 `getPort()` 改回"读 `tcpServerPort`" → `BindException: Address already in use`；
  ② 把 `sendResponse` 改成只发给第一个引擎 → WS 那条 `SocketTimeoutException: Read timed out`（TCP 仍通过）；
  ③ 共享 event loop 那几条（同实例 / executor 数 / 关一个引擎后另一个仍能回包）见十八·一。
- `transport/TransportEngineSelectionTest`（10 条）：① 同上 → `expected:<61235> but was:<61234>`；
  ② 删掉端口校验 → "没写 port" 与 "端口重复" 两条失败（本该抛异常却拿到引擎）。

### 十八·一、event loop 组是**进程内共享**的：谁负责关（2026-10-14 下半场）

**触发条件**：改 `AbstractTransportEngine` 的启停、改 `TransportEventLoopGroups`，
或者新增第三种传输引擎。

**改了什么**：`AbstractTransportEngine` 不再各起 `1 boss + N worker`，改为向
`TransportEventLoopGroups.acquire()` 取**进程内唯一**的一组（引用计数 + `ReentrantLock`，
本模块禁 `synchronized`），`_rollbackOnce` 里 `release()`。计数归零后丢掉引用，
下次 `acquire()` **新建**一组 —— Netty 的 `EventLoopGroup` shutdown 之后不能复用，
所以"同一 JVM 里先关引擎再起一个新引擎"仍然可用。

**"关自己 ≠ 关组"（共享唯一的难点；三条都容易写错，而且都**不报错**）**：
- **关自己**：`_rollbackOnce` 必须**显式** `serverChannel.close().sync()`。旧实现是靠 boss 组的
  `shutdownGracefully()` 顺带关掉监听 socket 的 —— 共享之后那条路会把另一个还在服务的引擎一起关掉。
  已建立的连接不在这里关：由 `sessionManager.rollback()` 逐个关会话负责（与改造前一致）。
- **关组**：只有最后一个 `release()` 才 `shutdownGracefully()`；`release()` 一个**过期**持有者
  （不是当前共享组）只告警、不减计数 —— 盲目减会把新组提前关掉。
- **失败也要还**：`_executeOnce` 里 `bind()` 失败时**必须** `release()`，否则这一次 acquire
  永久占着一个计数、组再也不会被关闭；而这条路径不报错也不失败（2026-10-14 注入实测：
  泄漏的组照样跑完、surefire 正常退出），只有线程数/内存能看出来。

**守卫与敏感性验证（1:1，实测）**
- `transport/TransportEventLoopGroupsTest`（5 条）：两次 `acquire()` 拿到**同一实例**；
  `release()` 一次不关组（还有别的使用者）；最后一个 release 关组；归零后再 acquire 拿到**新**实例；
  过期持有者 release 只告警、不动新组。注入"第一个 `release()` 就关组"
  （删掉 `if (refCount > 0) return;`）→ 第 2 条失败；注入"每次 acquire 都新建"
  （还原改造前行为）→ 第 1、5 条失败。
- `transport/MultiTransportServeTest` 追加断言：两个引擎的 `bootstrap.config().group()` /
  `childGroup()` 必须是**同一个实例**；executor 数等于 `ConfigConst` 里的配置值（不随引擎个数增长）；
  **关掉第一个引擎之后共享组仍存活、第二个引擎仍能回包**。
  注入"第一个 `release()` 就关组" → 在"关掉第一个引擎不能把共享组关掉"那条断言失败；
  注入"每次 acquire 都新建" → 两条 `assertSame` 失败。
