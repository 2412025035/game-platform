# engine 文档 §十三：包结构（按功能分层）

> **来源（2026-12-29 重组）**：原 `engine/docs/02-architecture.md` §十三，正文原样迁移，小节号沿用。
> 入口与目录见 `engine/docs/02-architecture.md`。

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
