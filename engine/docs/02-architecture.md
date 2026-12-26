# engine 文档：架构、请求链路与包结构

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§一、§二十·八 …）保持不变，便于原文里的交叉引用继续有效。

## 二、actor 运行时**已抽成独立模块** `com.zyd.game:actor-virtual`（本模块不再有 actor 源码）

**现状（2026-10-06 改造）**：engine **不再内嵌** actor 源码，改为依赖独立模块
`com.zyd.game:actor-virtual:1.0.0`（源码在 `game-platform/actor-virtual`，包名 `com.zyd.game.actor`）。
engine 侧只剩两个引用点：`session/SessionRequestLane`（继承 `ActorTypeEntry`）与
`session/SessionRequestLaneCommand`（调 `ActorRuntimeControl.shutdownGracefully()`）。

**为什么必须抽出去**：它原本是本模块里的一份源码副本，并且**反过来 import 了本模块的
`EngineLogger`** —— 底层包依赖上层，这个包就永远无法被别的项目复用。
抽出后 actor 只依赖 slf4j；它自己的日志出口是 `com.zyd.game.actor.ActorLog`。

**日志名变了（改日志配置时注意）**：actor 的日志器名从
`com.zyd.game.engine.default` 变成 **`com.zyd.game.actor.default`**。
日志配置按**日志器名**匹配，应用的配置必须覆盖 `com.zyd.game.actor`，
否则 actor 的日志会**静默落到 root 的默认级别**上（配置文件里看起来一切正常）。

**`actor/actor_runtime.xml` 由 engine 覆盖默认配置**（路径 `src/main/resources/actor/actor_runtime.xml`）：
2026-12-10 起 `actor-virtual` 自带一份默认配置，engine 这份通过排在 classpath 前面覆盖它；
启动日志会打印实际生效的 URL，并在发现多份副本时打 WARN 列出全部路径。
结构为 `<Common>`（可选）+ **每个已登记 lane 一个** `<Lane>`（`window` / `windowFactor` 二选一）+ 可选 `<Type name cap>`，
缺已登记 lane 或出现未知节点/属性均在启动期直接抛异常。

**actor 侧的全部约定**（日志出口、配置归属、为什么 50 个类只放一个包、
公开 API 冻结用例、它自己的用例清单）见 **`game-platform/actor-virtual/copilot-instructions.md`** ——
只写一处，本文件不重复。

**改动 actor 时**：`cd game-platform/actor-virtual && mvn -s <settings> install`，然后**重新装 engine**
（engine 依赖的是本地仓库里的 actor jar，不重装就还在用旧版）。
这条踩过一次：改了 actor 却只重建 engine，用例跑的是旧 actor。

## 三、请求处理链路：哪些走 actor，哪些不走

| 处理器 | 执行位置 | 理由 |
|---|---|---|
| `CmdPbWithSeqMessageHandler` / `CmdPbWithoutSeqMessageHandler` | `SessionRequestLane`（actor，按 sessionIdKey 串行） | 业务消息，需要同会话串行 |
| `AdminMessageHandler` | `SessionRequestLane`（同上） | 会写会话状态（`setValidated()`）、会关会话，必须与同会话业务消息串行 |
| `PingPongMessageHandler` | Netty IO 线程（同步） | 心跳：无共享状态可竞争，投递只增加入队+调度开销、还会让 RTT 抖动 |

`AdminMessageHandler` 现在继承 `MessageAsynHandler`，而 `MessageAsynHandler.handleRequest` 是 `final`，
所以**结构上无法绕过 lane 自行处理**（这条不变量已用反射断言验证过）。
历史：它曾经把命令投到自己的专用单线程，与同会话业务消息可并发；
该线程、`ConfigConst.ADMIN_REQUEST_HANDLE_THREAD_SHUTDOWN_AWATI_TIMEOUT_MS`
以及 `ThreadUsageTracker` 里的对应记录都已删除。

`SessionRequestLane` 是**无状态** `ActorTypeEntry`（`actorFactoryOf` 返回 null，回收零开销），
不是 `StatefulActorTypeEntry` —— 分片只提供"串行上下文"，没有 per-session 状态要持久化。

**2026-12-10 改造后**：`SessionRequestLane` 声明在 `ActorLane.NORMAL` 上、**不设类型级 cap**，
直接共享 `NORMAL` lane 的窗口（`windowFactor=32`，12 核下为 384）；旧的 `MODULE_PERMIT_FROM_CONFIG`、
`Common.moduleMaxConcurrentTasks` 与 `ModulePermitGate` 均已移除（改为 `TypePermitGate`，
只有显式声明 `<Type name cap>` 的热点类型才受类型级限流）。下文保留的 2026-10-12 实测数据与
「额度低于稳态并发会台阶式塌方」结论仍适用于任何配置了 `<Type cap>` 的热点类型。

**调参判据（不要猜数字）**：用 VM 选项 `-Dcom.zyd.game.actor.observe=true` 打开观测
（**放 VM 选项，不是程序实参**），框架每 60 秒打一行各模块额度使用情况，看 `denied`：
持续 `>0` 就加大；恒为 0 且 `peak` 低说明有富余；恒为 0 且用量贴顶先确认吞吐是否已到平台期。
`peak=0` 是"本周期未观察到额度获取"，属于数据不足，**不能**读成"额度配大了"。
也可直接读 `ActorRuntimeMonitor.typePermitSnapshot()`。
**注意观测默认关**：关着时 `denied`/`peak` **恒为 0**，而"没采集"与"没发生"读数一样 ——
读这两个数之前先确认观测是打开的（自有基准已在 `main` 里自己打开）。

**窗口与额度的预算校验**：同一档位 `Σ(模块额度) <= 窗口`，违反时**模块登记期直接抛异常**
（不静默降级）。窗口 = `核数 × max(windowFactor, 32)`（32 是代码里的每核下界）。
**当前 `windowFactor=384`、额度 `256`**（原为 64 / 48）：额度抬到 256 之后窗口必须 ≥ 256，
而 1 核机器上窗口 = `1 × windowFactor`，所以 `windowFactor` 也得跟着抬 ——
这正是把它一起从 64 改成 384 的原因。**只抬额度不抬窗口时，1~3 核机器窗口只有 64/128/192 < 256，
启动即失败**（报 `module permit exceeds runtime window`）。
取 384 而不是 256 是为了留 128 的余量，避免"Σ 恰好等于窗口"时下一个模块一登记就失败
（改动前的比例也是 4:3：额度 48 / 窗口 64）。

**实测：额度低于稳态并发时不是"平台期"，而是台阶式塌方（2026-10-12）**。
lane 负载（每条请求都过泳道，见 `game-platform/windowbench/copilot-instructions.md` §十一·一）实测：

| conns | 吞吐中位（往返/秒） | `denied`（累计） | p50 |
|---|---|---|---|
| 48（= 原额度 48） | 158 508 | 0 | 271~287us |
| 64（> 原额度） | 37 331（**−76%**） | 30s 内 +2.3 万 | 1151us |
| 96 | 33 910 | 每 30s +2 万 | 1215us |

把额度临时改成 **256** 后，同一档位 64 → **174 606**、96 → **164 184**，`denied` 归零
（1:1 敏感性验证：只改这一个值，症状出现/消失）。
**改完之后（配置已落盘、无影子文件）复跑同一档位**：64 → **159 330**、96 → **162 654**，
`denied` 归零、0 失败，日志里额度显示 `256(default(Common))`
（留底 `game-platform/windowbench/results/2026-10-13_091527-own-engine-lane/`）。
所以"额度 48"是那道坎，不是 CPU 到顶。

原因在 `ModulePermitGate.tryAcquire()`：它是**非阻塞**的，失败方的契约是"回队尾轮转"
（见该类的 `@return` 说明）。于是超额请求变成**反复重投**，代价远大于"排队等一个许可"。
**判据：额度必须 ≥ 稳态并发（数量级上就是"同时在飞的请求数"，基准里≈连接数），
否则吞吐会以台阶方式掉下去，而不是平缓饱和。**

**为什么 48 从来不是"经验证的额度"**：它来自旧配置的
`<RequestHandleWorkersNum>48</RequestHandleWorkersNum>` —— 那是旧 `MultiWorkers` 的**线程数**，
旧实现里超额请求在 worker 队列里**排队**。换成信号量后"额度"这个数字沿用，
但背压机制从"排队"变成了"重投"，所以两个 48 不是同一个东西。
**推论（比这个数字更值钱）**：把"并发上限"从一个机制搬到另一个机制时，
**不能只搬数字** —— 要连着"超额时会发生什么"一起搬。

**这条不变量的守卫**：`ActorRuntimeBudgetTest`（1 条，2026-10-12 新增）读发布配置，
按 1 核与 2 核各算一次窗口并断言 `额度 ≤ 窗口`、`Σ(额度) ≤ 窗口`。
为什么必须有它：**这个错误在 12 核开发机上永远不报**（窗口 12 × 384 很大），
只有小核数机器启动才炸。**1:1 敏感性验证**：把 `windowFactor` 单独还原成 64（额度仍 256）
→ 该用例失败；把注释里加一个 `--` → `XmlWellFormednessTest` 失败、该用例也因解析失败而 error。

## 四、启动/关闭顺序（改动这块前先读）

**顺序的唯一来源是 `LifecycleStage`**（`com.zyd.game.engine.core.LifecycleStage`）：
每个命令用 `Command.stage()` 声明阶段，`ListCommand` 按枚举顺序排序执行、**严格逆序**回滚。
装配代码里 `addCommand` 的书写位置**不影响**行为（这一点有 7 条用例守着，见 §七）。

当前顺序：`LOGGING → PRESENTATION → CONFIG → GUARD → OBSERVER → EXTENSION → REQUEST_LANE → HANDLER → TRANSPORT → OBSERVABILITY`

所以关闭顺序（逆序）是：
`ThreadUsageTracker → transportManager → messageHandlerFactory → SessionRequestLaneCommand → extensionManager → ...`

即"**先停收（传输层）→ 再排空（actor）→ 最后关下游（扩展/DB/RMI）**"。
顺序反了会有两种坏结果：排空时下游已关（消息体访问 DB 直接失败），
或下游关闭时 actor 仍在跑（关服 passivation 写不进去）。

**代价（必须知道）**：`SessionRequestLaneCommand` 执行后 actor runtime 进入**不可逆**关闭态，
后续组件（如 `extensionManager`）的 `_rollbackOnce` 里**不能再向 actor 提交**，提交会失败。
若某个扩展需要在自身 rollback 里通过 actor 落库，必须把它挪到本命令之前关闭。

**新增命令时**：`Command.stage()` 是抽象的，直接继承 `Command` 会被编译期逼着声明阶段。
**但继承 `ListCommand` 的命令要小心** —— `ListCommand.stage()` 有默认实现（`COMPOSITE`，
意思是"我是一条链、自身不占阶段"），子类忘了覆盖也能编译通过，后果是它排到所有阶段之后启动
（现象：传输层在所有东西都起来之后才监听，而链上其它命令顺序看起来完全正常）。
`CommandStageDeclarationTest` 就是守这个的（源码扫描 + 反射双重验证）。

**一个实例只能启动一次**：`GameServerEngine` 的命令链在**构造期**装配一次，
且 `StartAttemptGate` 保证第二次 `start()` 抛 `IllegalStateException`。
这不是保守 —— 改之前第二次 `start()` 是**静默半启动**：新建的 `EngineLogger`/`StartupBanner` 会重新跑，
而长期持有的组件（配置/扩展/传输层）被 `Command` 的 CAS 拦住，`isRunning` 却照样置 true，
结果是"日志显示启动成功，但没有端口在监听"。要看实际顺序可调 `GameServerEngine.resolvedLifecycleOrder()`。

另外：`ActorRuntimeControl.shutdownGracefully()` 关闭的是**进程级**所有档位 runtime（含 `SWORN`），
不只是 engine 自己的模块 —— 因为 `GameServerEngine` 就是服务器本体的生命周期。方法是幂等的。

## 十三、包结构：按功能分层（2026-10-10 重排；2026-10-13 契约层拆到 `engine-api`）

**触发条件**：改 engine 时"这个类该放哪个包"、"能不能从 A 包引用 B 包"这类问题。

**重排前的问题（实测）**：20 个包 / 130 个类，**一个 `package-info.java` 都没有**；
根包 `com.zyd.game.engine` 一个包塞了 17 个类、混了五件事（生命周期骨架、观察者扩展点、
控制台命令、日志出口、杂项工具）；`transport` 里 15 个类有 12 个是**会话**，而专设的
`session` 包只有 2 个类；`config` 里混着文件格式工具；`event` 与 `eventbus` 是同一件事被切成两个包；
`handler` 把 SPI 与三族具体处理器混在一起；`extension.listen` 的 "listen" 不是功能名。

**现在的分层（依赖方向自上而下；同一层内不保证单向，见下）**：

| 层 | engine（运行时，18 个包） | engine-api（契约，10 个包） |
|---|---|---|
| 门面 | `com.zyd.game.engine`（`GameServerEngine` + `Version`） | `api`（`ServerContext` / `SessionRequestExecutor`） |
| 扩展点 | `observer` | `api.observer`（`ServerObserver`） |
| 处理与扩展 | `handler`、`handler.admin`、`handler.pingpong`、`handler.xt`、`extension`、`extension.request` | `api.handler`、`api.extension`、`api.extension.request`、`api.extension.request.pb` |
| 协议与会话 | `message.admin`、`message.pingpong`、`message.xt`、`session`、`transport`、`transport.tcp`、`transport.websocket` | `api.message`、`api.message.admin`、`api.message.pingpong`、`api.message.xt`、`api.session` |
| 基础件 | `config`、`core`、`util` | `api.core`（`Command` / `LifecycleStage`）、`api.buffer`、`api.constants`、`api.exception`、`api.log` |
| 最低层 | — | `api.event`（通用事件总线：**零模块内依赖**，谁都能用、它不依赖谁） |

**判据一句话**：一个类能不能进 api，只看**它是否引用引擎运行时**
（`GameServerEngine` / `SessionImpl` / `TransportManager` / `EngineConfig` ...）；引用了就不行，
需要"服务器上下文"时用 `api.ServerContext`。详见 §十五。

**每个包的职责、依赖方向与边界写在它自己的 `package-info.java` 里** ——
那是唯一权威版本，本文件不重复（重复必然漂移）。
**两个模块各有一条守卫用例**：engine 的 `PackageStructureTest`（4 条）、
engine-api 的 `PackageStructureTest`（6 条，含"契约层不得依赖运行时"）。

**重排过程中真实产生过一条新循环，值得记下来**：`EngineLogger` 原本既当"日志出口"又
`extends Command`（启动命令）。两者同在一个包时看不出来，一拆包就是
`log <-> core`（`core.Command` 回滚失败要打日志，`EngineLogger` 又要继承 `Command`）。
**处置**：拆成两个类 —— `log.EngineLogger`（只依赖 slf4j 的最低层，日志器名钉成常量）
与 `core.LoggingCommand`（启动期校验日志 + 装未捕获异常处理器）。
判据：**日志出口必须能被最低层使用，所以它不能反向依赖任何上层**。

**6 条双向边已于 2026-10-12 全部消除，`DECLARED_CYCLES` 现在是空表** ——
也就是说**一条双向边都不允许**了（门面包与父子包两条豁免仍在）。
断法与判据（每一条都不是"挪个包试试"，而是先定清归属）：

| 原双向边 | 断法 | 判据 |
|---|---|---|
| `core <-> config` | `RuntimeStatusFileCommand`（前身 `AvoidMultipleStartup`）/ `StatusFileWriter` 改成**按值注入**（端口、工作区目录） | 这两个类只用 2 个值，却为此依赖整个 `EngineConfig` |
| `config <-> handler` | `MessageHandlerFactoryConfig` 归 `handler`、`ExtensionFactoryConfig` 归 `extension` | 两个 POJO 的字段类型就是处理器/扩展类型，它们描述的是**子系统**；`config` 只留 YAML 形状（`EngineConfigYaml.*Yaml`），子系统用 `fromYaml(...)` 转成自己的运行期形状 |
| `message <-> session` | `MsgSeqGenerator` / `DefaultMsgSeqGenerator` 移入 `session` | 序号是**每会话**状态（`SessionImpl` 持有两个生成器字段） |
| `event <-> session` | `SessionCommonEvent`（+3 个子类）与 `EventBusProvider` 移入 `session` | 它们都携带 `Session`（`SessionCommonEvent.session` 是 `public final`）；搬完 `event` 零 session 依赖，成为最低层 |
| `session <-> transport.tcp\|websocket` | `SessionImpl` 里那两行 import 只被 javadoc 的 `@see` 使用 → 删 import、`@see` 写全限定名 | import 边消失即无循环；这是有意取舍（javadoc 里仍有概念上的反向引用，但不产生编译期依赖） |

**两条豁免**：门面包与任何包之间的双向边（组合根天然认识所有层）、父包与子包之间的双向边。

**改名（B，2026-10-12）**：`transport.TCPTransport` → `transport.TransportManager`，
门面方法 `GameServerEngine.getTcpTransport()` → `getTransportManager()`。
它管的是**传输引擎**而不是"自己是 TCP"（除创建引擎那一处，其余方法对引擎类型无感）。
改名时核实到一件**既有事实**（**已于 2026-10-13 修掉**）：创建引擎当时**硬编码** `TCPNettyEngine`，
`transportEngine.className` 与 `EngineConfig.getTransportEngineClassName()` 是**死配置**。
现在按配置反射创建，守卫与顺带踩到的 `AttributeKey` 地雷见 §八·3。
**2026-10-14 又往前一步**：单个类名只能表达"二选一"，已改成 `transportEngines` <b>列表</b>
（每项 `className` + `port`），于是 TCP 与 WebSocket 可以<b>同时</b>对外服务 —— 见 §十八。

**合并扩展点（C，2026-10-12）**：`observer` 包从 5 个类（+2 个并列扩展点）收敛为 2 个类
（`ServerObserver` + `ServerObserverManager`，四个钩子两个时点）；
`MixServerListener` / `MixServerListenerGroup` / `DefaultServerObserver` 已删除，
门面 `addMixServerListener` → `addServerObserver` —— 见 §八·7。

**方法名跟着类名一起改（2026-10-12，改对外 API）**：`sendTCPResponse` 里的 "TCP" 与
`TCPTransport` 是同一个历史包袱 —— 它只是把 `Response` 的 ByteBuf 交给
`sessionImpl.writeOutByteBuf`，WebSocket 版在这一步包成 `BinaryWebSocketFrame`，
**同一条路、与协议无关**。所以：

| 旧 | 新 | 位置 |
|---|---|---|
| `sendTCPResponse(Response, SessionIdentifier...)` | `sendResponse(...)` | `TransportManager` + `AbstractTransportEngine` |
| `sendTCPResponse2Session(ByteBuf, ...)` | `sendResponseToSession(...)` | `ISessionManager` + `SessionManager` |
| `AdminMessageHandler` 的私有 `sendResponse(Session,int,String)` | `sendAdminResponse(...)` | 避免与新的 `sendResponse` 同名歧义 |

历史调用点：2026-10-12 改名时共 6 处（`CmdUtil` 2 / `AdminMessageHandler` 1 /
`PingPongMessageHandler` 1 / `engine-demo` 的 `Demo`+`Benchmark` 各 1），
其中 `engine-demo` 的 2 个示例处理器已在 2026-12 随死示例清理，当前仅余自有引擎内的 4 处；
全在自有代码内，编译期即可拦住漏改。

**守卫用例**：`PackageStructureTest`（4 条）—— 每个包必须有 `package-info.java`；
`module-info` 的 exports 必须与源码里的包完全一致；包依赖**不得有**双向边
（`DECLARED_CYCLES` 已清空，2026-10-12 重做过 1:1 敏感性验证：给 `EngineLogger` 加一行
`import ...core.Command` → 断言报 `[新增] core <-> log`，还原后强制重编译复跑全绿）；
门面包里只能有组合根与版本号。**四条都做过 1:1 敏感性验证**（删 package-info、
删一个 exports、上面那条注入、往门面包塞一个类，四条断言分别失败并指名注入物）。

**改包时的三条硬约束**（都是实测踩过的）：
1. **`module-info` 的 exports 要同步** —— 漏了不会编译失败，而是消费方报"包不可见"，
   排查方向会被引到消费方身上。工具改完名字后留下过两条重复 export 与多个缺 export。
2. **跨包访问要放宽可见性** —— 重排一次共放宽 13 个类型 + 3 个成员
   （`Version` / `AvoidMultipleStartup` / `StartAttemptGate` / `StartupBanner` / `AbstractCmdPbResponse` /
   `MixServerListenerGroup` / `ServerObserverManager` / `CloseSessionHandler` /
   `TcpInboundHandler` / `TcpSessionManager` / `WebSocketBinaryFrameHandler` /
   `WebSocketSessionManager` / `YamlHelper`，以及 `MixServerListenerGroup.addListener` /
   `StartAttemptGate.tryBegin` / `MessageHandlerFactory.reload` /
   `YamlHelper.{loadYamlMap,deepMerge,bind}`）。
   **其中 `MixServerListenerGroup` 与它的 `addListener` 已于 2026-10-12 随 C 一起删除**
   （合并进 `ServerObserverManager`），清单里保留它是为了说明"当时放宽了什么"。
   **症状**是 `在 X 包中不是公共的; 无法从外部包对其进行访问`，指向的是使用方而不是定义方。
3. **`{@link}` 的简单名跨包后会失效** —— 编译期不报错（javadoc 不参与编译），
   构建时才在 `maven-javadoc-plugin` 上报 `error: reference not found`。
   重排一次共修 11 处。**只在"加 import 会新造包级边"时才写全限定名**
   （`core` 的 3 个类提到 `GameServerEngine` 就是这么处理的），其余加 import。

**回写工具与它的坑**：这次重排用了一个一次性 Java 工具（`EngineRepackage`，
放在系统临时目录，不在仓库里）做"目录级 + 文件级"移动与单遍最长前缀改名。踩到并已修：
- **per-file 移动的文件 `package` 声明不会被改名规则命中**（那一行只有包名、没有类名），
  现象是 javac 报 `类 X 是公共的, 应在名为 <旧包>.X 的文件中声明`。修法是加一条
  "目录决定包名"的自检修复（与具体重排规则无关，可复用）。
- **`[IO.File]::ReadAllText` 的相对路径用的是进程工作目录，不是 PowerShell 的 `Set-Location`** ——
  `Set-Location G:\...\platform` 之后 `[IO.File]::ReadAllText('engine\pom.xml')` 会去
  `<repo>\engine\pom.xml` 找。所有 .NET 文件 API 一律用绝对路径。
- **`mvn ... *> file` 在 Windows PowerShell 5.1 里写的是 UTF-16LE**（前 4 字节 `FF FE`），
  按 UTF-8 读会得到一片替换字符。读日志用 `[Text.Encoding]::Unicode`。
- **不要把 `[Console]::OutputEncoding` 设成 UTF-8** 再跑 Maven：javac 的中文消息是
  **GBK 字节**，被按 UTF-8 解码后整片变成 `\uFFFD`（连"找不到符号"都认不出来）。
  要让日志可解析，就**不要动 `[Console]::OutputEncoding`**（保持默认），
  再按 UTF-16LE 读重定向文件。
- 批量放宽可见性/加 import 时，**不要用跨行正则**（`\s` 会跨行、回溯会绕过否定前瞻，
  实测插进语句中间、产出 `public private`）。这次的做法是**按编译器报出的 (文件, 符号) 对**
  精确插 import，不用"文件里出现过这个名字就补"的启发式。

---

## 十五、`engine-api` 契约层：拆法、判据与边界（2026-10-13，R1 Stage 1 + Stage 2）

**触发条件**：往 `engine-api` 加类 / 改契约层的公开签名 / 判断"这个类该在哪个模块"。

**为什么要拆**：过去"只想写一个业务扩展"也必须依赖整个运行时（Netty 传输、HTTP 编解码、
YAML 配置解析）。拆出契约层后，扩展编译期只需要 `engine-api`。

**两个模块**：

| 模块 | 模块名 | 内容 |
|---|---|---|
| `engine-api` | `com.zyd.game.engine.api` | 契约：`ServerContext`、`Command`/`LifecycleStage`、`Extension` 基类与注解、处理器抽象、会话抽象与事件、观察者接口、消息模型与两个线格式轴、事件总线、日志出口、异常、字节缓冲、常量 |
| `engine` | `com.zyd.game.engine` | 组合根与全部实现：`GameServerEngine`、配置读取、传输（Netty）、会话实现、请求泳道（actor）、处理器工厂与具体处理器、扩展管理器与分发器、消息编解码实现 |

**依赖方向**：`engine --requires transitive--> engine-api`（单向）。
契约层**不得**依赖运行时 —— 这是拆模块的核心不变量。

**边界判据（改任一侧前必读）**：一个类能不能进 api，只看一条 ——
**它是否引用引擎运行时**（`GameServerEngine` / `SessionImpl` / `TransportManager` / `EngineConfig` ...）。
引用了就不行；需要"服务器上下文"时用 `api.ServerContext`（由 `GameServerEngine` 实现）。

**`ServerContext` 是窄面**（方法集由"消费方真正需要什么"倒推）：
`sendCmdPbResponse(...)` / `sendResponse(...)` / `enableXtPBResponseWithSeq()` /
`registerXtListeners(Object)` / `eventBuses()` / `sessionRequestExecutor()`。
**刻意不放**：`getConfig()` / `getTransportManager()` / `shutdown()` 等 —— 需要时再加，不加"可能有用"的。
`SessionRequestExecutor` 是把"按会话串行投递"从 actor 里抽象出来（否则契约层要依赖 `actor` 模块）。

**关键取舍（与计划的偏差，都是被事实逼出来的）**：
1. **`Command` + `LifecycleStage` 必须进 api**：`Extension extends Command`，
   否则消费方编译扩展时看不到父类。
2. **`MsgSeqGenerator` 必须进 api**：`Session.setRqstSeqGenerator(MsgSeqGenerator)` 是 `Session`
   的公开签名，`Session` 要搬它就得一起搬（默认实现 `DefaultMsgSeqGenerator` 留运行时）。
3. **`ISessionManager` 留运行时**：它的方法签名直接出现 `SessionImpl`（Netty 实现），
   属于运行时内部接口，不是契约。
4. **`ServerObserver` 的四个钩子从 `protected` 放宽到 `public`**：调用方
   `ServerObserverManager` 与本类不同包，`protected` 对它不可见。子类覆写时也必须写 `public`。
5. **`AdminRequest` 构造器 `protected`、`AdminResponse` 构造器 `public`**：实现类
   （`AdminRequest_PB` / `AdminMessageCreator`）搬到了另一个模块。
6. **`api` 新增一个自有模块依赖**：`com.zyd.game:proto`（`ServerContext` 签名里的 `Message`、
   `CmdPayloadFormat` / `CmdPbRequest` 里的 `ProtobufMessage`）。
   这是"消息模型本身就是 protobuf 的"这一既成事实的延续，不是遗漏。
   （2026-10-26 之前这里写的是两个第三方依赖 `message.api` / `protobuf3.wrapper`：
   那两个构件没有声明许可证、且只发布在私有仓库，已由自有模块 proto 取代。）
7. **具体处理器不保留 `GameServerEngine` 字段**（2026-12-11 更新，原文写的是"保留"）：
   契约基类持有 `ServerContext`；`CmdPb*` / `Admin` 处理器只在
   `(byte, boolean, GameServerEngine)` 这个**反射入口构造器**里把引擎上用到的那几样能力取出来
   （配置、分发器、`Consumer<SessionIdentifier>` 关会话动作），再委托给包级窄构造器，
   自身不留 `engine` 字段。反射入口签名因此不能改，否则 `MessageHandlerFactory` 找不到构造器。

**搬包时必踩的三件事（都在本轮踩到并修掉）**：
1. **跨模块 `{@link}` 会让 `maven-javadoc-plugin` 直接 BUILD FAILURE**
   （`error: reference not found`），而**编译早已通过** —— 不要以为"编译过了就没事"。
   做法：跨模块引用一律写 `{@code}` + 注明"在 engine 运行时模块"。
   本轮共修 10 处（`MsgSeqGenerator` / `Session` / `CmdRequest` / `CmdPbRequest` / `CmdWireMode` /
   `CmdRequestListener` / `CmdRequestType` / `ListenCmdPbRequest` / `CmdPbRequestListener` / `ServerObserver`）。
   补充（2026-12-11）：**同模块跨包**同样会失败 —— `handler.cmd` 里写 `{@link MessageHandlerFactory}`
   而没 import 时也是 `reference not found`，改成全限定名即可（不要为 javadoc 加一条未使用的 import）。
2. **同包内的 `unqualified` 引用不会被打包改名脚本命中** —— 搬走 `Session` 后，
   `engine.session` 里 7 个文件 + 1 个测试用的是不带包名的 `Session`，要**补 import**。
   症状是 `找不到符号` / `不是抽象的, 并且未覆盖抽象方法`（后者是"父类没解析到"的连带反应）。
3. **搬空一个包后必须删掉它的 `package-info.java`（连同目录）并同步 `exports`** ——
   `extension.request.pb` 搬空后只剩 `package-info.java`，
   `PackageStructureTest.moduleDescriptorExportsExactlyTheSourcePackages` 立刻失败
   （它把"只有 package-info 的目录"也算作一个包）。

**守卫用例**（engine-api 的 `PackageStructureTest`，6 条）：
每个包有 `package-info.java`；`exports` 与源码包一致；**源码里不 import 运行时类型**；
**`module-info` 不 `requires` 运行时模块**；**`pom.xml` 不依赖 `com.zyd.game:engine`**；
契约层里继承 `Command` 的具体类必须声明 `LifecycleStage`。
**可证伪性**：往 `engine-api/pom.xml` 加一条 `<artifactId>engine</artifactId>` →
`modulePomNeverDependsOnTheRuntimeModule` 立刻失败（**1:1 敏感性验证已做**，还原后清
`target/classes`、`target/test-classes` 再重编译）。
补充事实：不声明依赖时，`import com.zyd.game.engine.*` 会**直接编译失败** ——
编译器是第一道防线，本用例是第二道（挡"为了省事把运行时加进来"）。

**验证**：`mvn -B install` = BUILD SUCCESS · **6 模块**全 SUCCESS ·
**422 用例全绿**（actor 12 + engine-api **18** + engine **103** + windowbench **289**，跳过 1）·
两个模块的 `javadoc:jar` 都通过（doclint 无告警）。

**本次顺带修掉一个阻塞构建的陈旧产物**：`engine-api` 的
`api/message/AbstractMessageCreator.java` 首字节多了一个 `-`（`-package ...`），
报错是"需要类、接口、注解、枚举或记录，或者字段"指向第 1/3/4 行。
判据：**首字节异常这类损坏用字节检查**（`[IO.File]::ReadAllBytes` 看第 1 个非 BOM 字节），
不要靠控制台渲染判断。

---

## 二十一、扩展监听器的签名与"已验证"防线：**防线① 目前形同虚设**（2026-10-15 新发现）

**触发条件**：写/改 `@ListenCmdPbRequest` 的监听方法、或想用"未登录不许发业务消息"这条防线时。

### 二十一·一、这条防线的开关是**方法签名**，而且每个方法各自决定

`CmdPbRequestListener` 的构造期判据（`CmdPbRequestListener:44`）：

```
sessionMustBeValidated = (方法最后一个参数的类型 != Session.class)
```

它是**实例字段**，而每个 cmd 一个 listener 实例 → **两种签名可以混用**，这是设计的关键前提：

| 方法的角色 | 最后一个参数 | 含义 |
|---|---|---|
| **必须在"未验证状态"下被处理**的 cmd（**登录**、UDP 认领） | `Session` | 不要求已验证 |
| 其余业务 cmd | `SessionIdentifier`（推荐签名） | **要求已验证** |

**为什么登录方法必须用 `Session`（这条是永久性质，不是历史遗留）**：登录请求本身在
**未验证**会话上到达；若登录方法用 `SessionIdentifier`，防线① 会把**登录请求自己**拒掉。

### 二十一·二、而 TCP/WS 会话**永远不会** `validated` → 防线① 收不到任何消息

| 事实 | 位置 |
|---|---|
| `setValidated()` 的**唯一调用点是 admin 登录**（全仓仅此一处） | `AdminMessageHandler:121` |
| 所以按推荐签名（`SessionIdentifier`）写的业务方法**永远被拒** | 推论 |
| **证据**：全仓两个监听器**都**改成 `Session` 关掉它，注释写明"验证要过登录流程" | `OwnEngineLaneExtension:62`、`CmdPbEndToEndExtension:66` |

**这条缺口的表现是"改错不报错"**：业务按文档写了推荐签名 → 客户端**所有业务消息都超时**，
而服务端只有一条 WARN（`CmdPbRequestListener:54` 的 `session must be validated`）。

### 二十一·三、`ListenCmdPbRequest` 的 javadoc **是错的**（待纠错）

`ListenCmdPbRequest:19` 写的是"被标注的方法**必须**符合签名：(String, Message, SessionIdentifier)"，
而它**自己的示例**用的是 `Session`（`ListenCmdPbRequest:14`），且**按它写就登录不了**。
→ 纠错内容与 D9 的处置写在 `game-platform/engine/docs/udp-session-claim.md` §7 的 D9。

### 二十一·四、处置（D9 已拍板，**API 与文档纠错已落地**）

- **加 API（已落地）**：`ServerContext.completeLogin(SessionIdentifier)` —— 语义是"这条可靠会话
  已完成业务登录"，内部做两件事（`setValidated()` + 签发 UDP 凭证，未配 UDP 端点返回 `null`）。
  **只公开这一个**方法：不单独公开"只签发"，否则业务能在未登录时签发凭证。
  收益：业务少一次可漏的调用，且**"登录成功"成为引擎可观测事件** —— 在线已登录数、
  重复登录踢旧会话、以及**将来 AEAD 密钥下发**都挂这里（本文 §十九·八 已经写着
  "之后改成'登录成功后在 TLS 通道上下发会话密钥'"，那句话本身就假设了引擎知道登录成功）。
- **纠错文档（已落地）**：`ListenCmdPbRequest` 的 javadoc 改成"两种签名 + 各自含义 + 示例"。
  **但那个示例本身写不出可编译的代码**（2026-10-16 实测发现）：示例是
  `server.completeLogin(session)`，而 `Extension` 里的 `server` 字段是 **`private` 且没有访问器**
  —— 也就是说"`completeLogin` 只能在业务侧调用"，而业务侧（扩展）今天拿不到 `ServerContext`。
  两条路：① 给 `Extension` 加一个 `protected ServerContext server()`（契约层改动，
  但语义上最顺 —— `ServerContext` 就是"业务可见的能力集合"）；② 扩展自己覆写
  `public void setServerContext(ServerContext)`（它是 public）把上下文存下来（**基准的
  `tools/OwnEngineClaimExtension` 走的就是这条**，见 windowbench 文档 §十一·四）。
  **②不改契约层但是绕**；要动契约层就选 ①。**在这之前，"示例照抄"是编译不过的。**
- **实现要点（改这块前先看）**：
  - `completeLogin` 的两步都走"先按标识查出会话"（`SessionIdentifier` 上没有
    `setValidated()`），所以它调 `TransportManager.getSession(...)`；**查不到就返回 `null`
    并打 WARN**（正常竞态，不是错误）—— 不打日志的话，"业务调了却没生效"没有任何线索。
  - **"未配 UDP 端点 → 返回 `null`"不是特例，而是"没有登记表"的自然结果**：
    登记表只在 `TransportManager._beforeExecuteOnce()` 里、且只有配了 UDP 端点时才建。
    守卫：`UdpClaimWiringTest.tcpOnlyEngineHasNoClaimRegistry`。
  - **`udp.claimTimeoutMS` 同时是"凭证有效期"与"未认领会话的回收超时"**，只有一个键 ——
    分成两个键必然有人只配一个，而漏配的那个不会有任何报错。
- **不在本轮**：`setValidated()` 是否该从 `Session` 接口上收回（现在业务能对**任意**会话置位）
  —— 在 `CmdPbRequestListener` 的调用路径上业务拿到的是**当前请求的会话**，所以没有越权问题；
  要不要收紧是另一件事。

### 二十一·五、独立于上述的既有问题（只登记，不在本轮修）

**`X-Real-IP` 无任何校验、无开关地被当作 `getIP()`**（`WebSocketSessionImpl:22`）。
引擎**直连暴露**（不经会覆写该头的反代）时，客户端可设 `X-Real-IP: 127.0.0.1` →
**通过 IP 白名单**、**绕过每 IP 连接数上限**（`checkSession` 用的就是 `session.getIP()`）。
修复方向是"要么显式配'信任上游代理'、要么直连时忽略该头"，属于"加密默认关闭"那类
**默认值决策**。
