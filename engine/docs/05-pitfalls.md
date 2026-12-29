# engine 文档：并发、Netty、JPMS、包名

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§一、§二十·八 …）保持不变，便于原文里的交叉引用继续有效。
> **定位（2026-12-29 整理，LLM 先读）**：现行；§九/§十/§十二/§十四（含历史踩坑/改名记录，包名与命名规则仍现行）。

## 九、并发原语的选择（禁 `synchronized` 之后，替代物按场景选）

根文件 §二 规定模块内禁用 `synchronized`。**"替代物"不是无脑换成 `ReentrantLock`** ——
先判断这里到底缺"互斥"还是只缺"可见性"，选错会掩盖真实缺陷。engine 已完成全部替换
（实测 `grep synchronized` 只剩 javadoc 里"为什么不用它"的说明），三处示范：

| 位置 | 原写法 | 改成 | 为什么 |
|---|---|---|---|
| `util/CopyAndClearList`（5 个方法） | `synchronized` | `ReentrantLock` | **真互斥**：`list` 的引用与内容都要保护，且"复制+清空"必须是**一个**临界区（拆分就静默丢任务）。锁可重入，故 `getCopyListAndClear()` 能在持锁下调用 `clearLocked()`（该方法约定"调用方已持锁"、自身不加锁，把持锁边界写进方法名）。 |
| `extension/listen/CmdRequestDispatcher.addListeners` | `synchronized` | `ReentrantLock` | 序列化注册批次，让日志顺序与写入顺序一致；**不**提供"批次对 `dispatch` 原子可见"——`dispatch` 刻意无锁（跑在 actor 串行上下文）。契约仍是"只在启动期注册"。 |
| `GameServerEngine.isRunning` | 字段用 `volatile`（**不**用锁） | 同上 | **不缺互斥**：`isRunning` 只有"启动流程写一次、`isRunning()` 无锁读"这一种访问形态，没有"读-改-写"或跨字段不变量，并发结果就是"最后写入胜出"，与串行一致。**缺的是可见性**：`isRunning()` 是给外部（健康检查、运维脚本）看的，不能要求调用方先拿 `mainLock`；若字段不是 `volatile`，读者没有任何 happens-before 可依赖，可能长期看到 `false`。注意它**不能**和 `isTerminated` 一起无锁读 —— 那两个字段之间有关系（"未运行且已终止"才允许启动），必须一起在 `mainLock` 下判断。 |

判据一句话：**"有没有需要一起原子完成的多个动作？"** 有 → `ReentrantLock`；
只有"一个引用写、多处读" → `volatile`。若选成锁，问题（可见性）依然存在，只是更难看出来。

`CopyAndClearList` 的并发契约由 `util/CopyAndClearListTest`（3 条）守住，
已做敏感性验证：把"复制+清空"拆成两个临界区 → `元素丢失 expected:<80000> but was:<79450>`（1:1 失败）。

## 十、Netty：为什么不用 `netty-all`（升级前必读）

**现状**：engine 用 **显式模块** `4.2.22.Final`（`<netty.version>` 属性集中一处），
清单由代码里实际用到的 `io.netty.*` 导入反推：
`netty-common / netty-buffer / netty-transport / netty-codec-base / netty-codec-http / netty-handler`
\+ `netty-transport-native-epoll`（**必须带 `<classifier>linux-x86_64</classifier>`**）。
**4.2 起 codec 类在 `netty-codec-base`**：`netty-codec` 只剩占位 jar（模块名 `io.netty.codec.unused`），
而 `netty-codec-base` 的模块名仍是 `io.netty.codec` —— 所以 `module-info` 不用改，只换 artifact。

### 十·一、`netty-all` 从 4.1.70 起是空壳 —— 最自然的升级做法会炸

实测 Maven Central 上各版本的 jar 大小：

| 版本 | jar 大小 | 性质 |
|---|---|---|
| 4.1.39 / 4.1.52 / 4.1.60 / 4.1.65 / **4.1.68** | 4.0–4.5 MB | 真 uber jar（**最后一个可用版本是 4.1.68**） |
| **4.1.70** 起（含 4.1.139） | 约 4.3 KB | **空壳**：只剩 9 个条目（MANIFEST、pom.xml、pom.properties、io.netty.versions.properties、INDEX.LIST） |

所以"把 `netty-all` 的版本号从 4.1.39 改成 4.1.139"这个最自然的动作，
结果是 **classpath 上一个 Netty 类都没有**，报满屏"找不到符号 `io.netty.*`"，
而 pom 里那一行看起来完全正常 —— 极容易往"依赖没下载下来 / 仓库坏了"方向查。
**改 netty 版本前先确认该版本是不是空壳**（看 jar 大小，或直接数 jar 里的条目）。

### 十·二、epoll 的原生库必须显式带上，否则静默退回 NIO

`TransportEventLoopGroups`（2026-10-14 之前是 `AbstractTransportEngine`）用 `Epoll.isAvailable()` 判断，
可用就上 `MultiThreadIoEventLoopGroup(EpollIoHandler.newFactory())`，否则用
`MultiThreadIoEventLoopGroup(NioIoHandler.newFactory())`
（判定与建组都在那一处，共享组只有一份判定；2026-12-02 起不用 4.2 已废弃的 `EpollEventLoopGroup` / `NioEventLoopGroup`）。
原生库不在 classpath 时**不报错**，
只是静默退回 NIO —— 表现为"功能都对、生产吞吐与连接数悄悄变差"，是最难发现的一类回归。

- 旧的 `netty-all` 4.1.39 只带 x86_64 一份原生库（4.1.52 才加上 aarch_64），
  所以现在按 `linux-x86_64` 声明，与升级前行为一致；**要部署 ARM 需再加 `linux-aarch_64`**。
- 只去掉 `classifier`（Java 类还在、原生库消失）就会踩到；已用
  `TcpFramingRoundTripTest#epollNativeLibraryIsOnClasspath` 守住，
  并做过敏感性验证（去掉 classifier → 该用例 1:1 失败，另外 2 条仍通过）。

### 十·三、为什么目标定 4.1.139 而不是 4.1.68（uber jar 上限）

OSV 查询结果（`io.netty:*`，Maven 生态）：

| 版本 | codec-http | handler | codec | common |
|---|---|---|---|---|
| 4.1.39.Final | **23** | 8 | 5 | 2 |
| 4.1.68.Final | **21** | 6 | 3 | 2 |

即停在 uber jar 上限只减掉 2 条，所以必须走显式模块以拿到 4.1.139。
**注意**：这些数字是"该版本被列为受影响"的条数，**不等于本项目可达的漏洞数**；
判断可达性要看具体用法（engine 服务端不用 SSL、不用 HTTP/2、不用 Bzip2/IoUring 等）。

### 十·四、升级的安全网（两条端到端用例，已做敏感性验证）

编译通过 + 单元用例全绿**不足以**证明 Netty 升级安全：前者只证明"用到的 API 没被删"，
后者根本不碰网络栈。所以补了两条**真实网络往返**用例：

| 用例 | 覆盖 | 敏感性验证 |
|---|---|---|
| `transport/TcpFramingRoundTripTest`（3） | 粘包（一次写两个包）、断包（一个包分三次写，含"长度头收全但数据没收全"）、epoll 原生库在 classpath | 去掉解码器的 `resetReaderIndex()` → `fragmentedPacketIsReassembled` 1:1 失败 |
| `transport/websocket/WebSocketUpgradeRoundTripTest`（1） | 真实握手 + `BinaryWebSocketFrame` 字节级往返；服务端 Pipeline 逐条照抄 `WebSocketChannelInitializer`，其中 `HttpRequestHandler` 用**真实实现** | — |

**不覆盖**：engine 自己的 `AbstractInboundHandler` / `TcpInboundHandler` 业务逻辑。
它们要 `GameServerEngine`（构造即读配置、起事件总线），而单测里拉起整套引擎不可行 ——
进程级 actor runtime 一旦关闭就不可重启，会污染同 JVM 的其它用例。
所以这两条验证的是"Netty 在新版本下是否还支持 engine 的这套用法"。

**易误读**：engine 的约定是**把 4 字节长度前缀放进帧内容里**
（见 `SimpleWebSocketClient.innerWrapWrite`），所以 WebSocket 对端看到的是
`[4 字节长度][数据]` 而不是裸数据；写用例时按裸数据断言会得到
`expected:<[]ws-binary-frame> but was:<[\0\0\0\15]ws-binary-frame>`。

### 十·五、压测工具与 engine 的 Netty 必须是同一份

`game-platform/windowbench` 会与 engine 跑在**同一个 JVM** 里压测自有引擎（`RunOwnEngineBaseline`）。
只要两边各自声明 netty，就会出现"同一个 JVM 里两套 netty"：类加载顺序决定用哪一份，
而现象是编解码偶尔对不上、或 `NoSuchMethodError` —— 与"协议写错了"长得一样，极难查。
所以 windowbench 用的是 engine 同一份**显式模块清单 + 4.1.139.Final**
（含 `netty-transport-native-epoll` 的 `linux-x86_64` classifier），不是 `netty-all`。
升级 Netty 时**两边一起改**（`engine/pom.xml` 与 `windowbench/pom.xml` 的注释里都写了这条）。

**协议栈同理（2026-10-26 起换了归属，线格式不变）**：`protobuf3-wrapper` 与 `message-api`
已从本工程删除（两者都没有声明许可证、且只发布在私有仓库），编解码改由自有模块
`com.zyd.game:proto` 提供。两端字节是否一致由 windowbench 的
`EngineWireCompatibilityTest` / `PbCodecTest` 与 engine 的 `CmdPbWireFormatTest` 守着 ——
不再靠"版本号相同"来保证。

**没有现成的业务适配器**：业务负载适配器依赖业务服那一整套构件，不在本模块里。
要压测自有引擎，用 `GenerateAdapterSkeleton` 生成一个新的。

## 十二、JPMS：四个模块都加了 module-info（2026-10-10）

| 模块 | 模块名 | 备注 |
|---|---|---|
| actor | `com.zyd.game.actor` | 只导出对外包，`.internal` 不导出（见 actor 模块文档 §四） |
| engine | `com.zyd.game.engine` | 本模块；无 `opens` |
| engine-demo | `com.zyd.game.engine.demo` | 2026-12 清理死示例后已无 `opens`（见下） |
| windowbench | `com.zyd.game.windowbench` | `requires java.compiler`（`ToolProvider` 就地编译） |

### 十二·一、`requires` 由 jdeps 推导，不要手写

```powershell
jdeps --multi-release 25 --generate-module-info <输出目录> --module-path <依赖 jars> <本模块 jar>
```

判据：**类型出现在本模块公开签名里 → `requires transitive`**（例如 actor 的类型出现在 engine
的公开方法上），只在本模块内部用到的 → 普通 `requires`。改依赖后重跑 jdeps，别手改。

**例外：目标 jar 是自动模块时只能写普通 `requires`**（2026-12-02 改，目前只涉及 protobuf-java）：
`requires transitive` 指向自动模块时 javac 必报「需要自动模块的过渡指令」
（`requires transitive directive for an automatic module`），而这条告警在源码里消不掉。
代价是消费方要自己声明 `requires com.google.protobuf;`，理由、影响面与验证判据写在
`game-platform/protobuf-support/src/main/java/module-info.java`。

**注意 jdeps 给出的名字就是最终名字**：它按"jar 里有没有 `Automatic-Module-Name`"决定，
不要去"纠正"成你以为的名字 —— 实测踩到：把 `gson` 手改成 `com.google.gson`
（`gson-2.8.5.jar` 没有 AMN，名字由**文件名**推导），编译报 `找不到模块: com.google.gson`。

### 十二·二、反射与强封装：本模块不需要 opens，被反射方需要

本模块的反射都发生在**模块内**（`MessageHandlerFactory` / `ExtensionManager` 按配置里的类名
实例化 handler / extension），同模块访问不受强封装限制。
但**别的模块**里被反射实例化的类要由那个模块自己打开 —— 规则是：
**被反射方自身声明 opens 给 `com.zyd.game.engine`**；原 `engine-demo` 的示例 handler /
extension 类已在 2026-12 清理，故 `engine-demo` 不再有 `opens`。
若将来在新模块按类名反射实例化非 public 类，仍须由该模块自己 opens，例如：

```java
opens com.example.myhandlers to com.zyd.game.engine;
```

在 classpath 上跑没有这层限制 —— 这条声明只在模块路径上生效，
等于把"引擎能反射进哪些包"从隐式成立变成显式声明；
缺 opens 的症状是运行期 `InaccessibleObjectException`。

### 十二·三、engine-demo 的两个包**改名**了（JPMS 的硬前提）

**触发条件**：JPMS 禁止 split package —— 两个模块不能包含同一个包。
实测 engine 与 engine-demo 曾共享 `com.zyd.game.engine.handler`（11 + 2 个类）与
`...engine.extension`（4 + 2 个类），模块系统直接拒绝解析。

**做法（历史，2026-10 实测）**：当时把 engine-demo 的那 4 个示例类移到
`com.zyd.game.engine.demo.handler` / `...demo.extension`，
并同步改 `engine/src/main/resources/config/engine.yaml` 里那行**注释掉的示例**
（`# clazz: "com.zyd.game.engine.demo.handler.DemoMessageHandler"`）。
**这些示例类已于 2026-12 清理**，此处只保留 split package 的历史事实与改名结论。

**注意**：同一个 `engine.yaml` 里指向 `com.zyd.game.engine.handler.xt.*` 的那几行注释
在 2026-10-10 之前是**旧路径**（当时那些类在 `...engine.handler` 下，没有 `.xt` 子包）；
包重排之后 `handler.xt` 成了真实存在的包，那几行注释**现在是对的** ——
不要再按"注释漂移"去改它们。

### 十二·四、构建期会看到的两条 Maven 警告（都不是错误）

| 警告 | 含义 | 处置 |
|---|---|---|
| `Can't extract module name from container-runtime-1.0.5.jar: Module '上游通用库.utils' is already on the module path!` | `utils` 与 `container-runtime` 两个 jar 都声明了 `Automatic-Module-Name: 上游通用库.utils`，模块路径上重名 → Maven 丢掉后者 | **已消失（2026-10-26）**：这两个 jar 都是 `旧构件 utils` 的传递依赖，而那个依赖已删除（未声明许可证）。若这条警告再次出现，说明有人把外部的通用库加回来了 —— 不要"顺手忽略"，先看为什么 |
| `Required filename-based automodules detected: [protobuf3-wrapper-1.1.6.jar, gson-2.8.5.jar, message-api-1.0.9.jar]` | 这三个 jar 没有 `Automatic-Module-Name`，模块名由**文件名**推导（`protobuf3.wrapper` / `gson` / `message.api`） | 记在心里：**改这三个 jar 的文件名或版本号会影响 `requires` 的名字**（失败是响亮的构建错误，不是静默） |

### 十二·五、用例仍在 classpath 上跑，无需配置

surefire 在模块化工程下**没有**出问题：353 个用例（actor 12 + engine 57 + windowbench 284）
在加了 module-info 之后全绿，`useModulePath` 保持默认即可。
也就是说：**描述符由构建期的 javac 校验**（写错 `requires` 名字会编译失败），
用例不需要感知模块路径。

### 十二·六、模块描述符怎么单独验证（三条命令，实测过）

```powershell
# 1) 描述符与实际引用是否一致（缺 requires / 多余的 requires）
jdeps --multi-release 25 --module-path <依赖 jars> --check com.zyd.game.engine
# 2) 模块路径上的模块是否都能解析、有没有重名/split package
java --module-path <依赖 jars> --validate-modules
# 3) 封装是否真的生效：外部 import actor 的 internal 包必须失败
javac --module-path <依赖 jars> --add-modules com.zyd.game.actor -d <out> Probe.java
#   → error: package com.zyd.game.actor.internal is not visible
```

**探针文件不要用 `Set-Content -Encoding UTF8` 写**：Windows PowerShell 5.1 会加 BOM，
javac 报 `非法字符: '\ufeff'`（实测踩到，见根文件 §三）。用
`[System.IO.File]::WriteAllText($p, $t, (New-Object System.Text.UTF8Encoding($false)))`。

**本模块没有"不可见包"可用来做第 3 条探针**：engine 的 23 个包**全部**导出（它是引擎，
不是库，消费方要按需组合各层）。第 3 条的示例用的是 actor 的 `internal` 包。

---

## 十四、包名与命名规则（历史改名经过已归档）

> 2026-10-12 ～ 10-27 的改名过程、踩坑与验证记录已迁至 `archive/module-docs/engine/pitfalls-rename-history-2026-10.md`（保留原小节号 十四 / 十四·一 / 十四·二）。
> 现行规则：
> - 模块 / 包 / 日志器前缀 / 系统属性统一 `com.zyd.game.engine`（`engine-demo` 用 `com.zyd.game.engine.demo`）；线程名、事件总线 id 不再带旧产品前缀。
> - 协议族统一 `Cmd*` / `CmdPb*`；**冻结的部署 YAML 键 `enableXtPBResponseWithSeq` 保留旧名**（读不到会静默回默认值）。
> - 守卫：`PackageStructureTest`（旧包名点号/斜杠形式、`MS` 前缀、自有源码旧产品名）、`LegacyXtNamingTest`（旧 `Xt` 前缀，白名单仅冻结 YAML 键）；新增自有模块须加入 `PackageStructureTest.SCOPES`。
> - 改名时同时检索大小写、下划线、路径字面量变体；注释中的历史名不算违规（它说明当时叫什么）。
