# engine 文档：并发、Netty、JPMS、包名

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§一、§二十·八 …）保持不变，便于原文里的交叉引用继续有效。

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

## 十四、包名统一成 `com.zyd.game.engine`（2026-10-12，2026-10-27 补完）

**触发条件**：读 `module-info.java` 时最刺眼的一处 —— 模块名是 `com.zyd.game.engine`、
artifactId 是 `engine`、文档里全叫「引擎」，**只有包名还留着上游那套的名字**（actor 与 windowbench
都是自洽的：模块名与包名前缀一致）。engine-demo 同理（模块 `com.zyd.game.engine.demo`）。

**做法分两轮**，因为两轮的判据不同：

| | 2026-10-12 | 2026-10-27 | 为什么 |
|---|---|---|---|
| 包名（`package` / `import` / 目录） | **改** → `com.zyd.game.engine.*` | — | 只决定「源码里 import 怎么写」；漏改会编译失败（好抓） |
| 线程名 / 事件总线 id / `MS*` 类名前缀 | **改**（见 §十四·一） | — | 名字不解释自己，每天增加阅读成本 |
| 日志器名前缀（`EngineLogger.LOGGER_NAME_PREFIX`） | 保留旧前缀 | **改** → `com.zyd.game.engine` | 当时判据是「消费方 log4j2 按名匹配，改了日志静默落到 root」；实际全仓只有 `engine-demo/log4j2.xml` 与文档引用，跟着改即可 —— **判据从「有没有外部消费方」变成「有没有跟着一起改的清单」** |
| 4 个系统属性键（`SystemPropertyKeys` 的值） | 保留旧前缀 | **改** → `com.zyd.game.engine.*` | 同上：启动脚本要一起改，改完在 `docs/reference/user-guide.md` 里只留一套写法 |
| `setServerContext(...)` 方法名、`Init Engine Logger fail!` 文案 | 概念名 | **改** | 旧名带的是上游产品名，留着它等于把上游名字写进对外 API |

**规模（实测）**：754 处引用 / 195 个文件（engine 658、engine-demo 68、windowbench 18、
actor 6 处**纯 javadoc**、`.idea/workspace.xml` 4 处 IDE 状态）；3 个源码目录改名。
**没有真实部署受影响** —— 引擎此前连入口都没有（唯一启动过它的是 §十一 的基准），
这也是「现在改最便宜」的理由。

**两条实测踩到的坑**：
1. **`package` 声明不会被「按 import 改」的规则命中**（重排时也踩过）：必须同时改包声明与目录名，
   否则报 `类 X 是公共的, 应在名为 <新包>.X 的文件中声明`。
2. **包名被拼成路径字面量时不会被点号形式的替换命中**（本轮唯一漏改）：
   `CommandStageDeclarationTest.SOURCE_ROOT = "src/main/java/<旧前缀>"` ——
   斜杠形式，编译不报错，只在运行时报「源目录不存在或为空，用例失效」。
   **判据**：改名必须同时查**点号形式与斜杠形式**，这条现在由守卫用例强制。

**守卫**：`PackageStructureTest.noSourceStillReferencesTheOldPackageName` ——
扫 main+test 源码，点号形式与斜杠形式都查，**白名单为空**（旧前缀没有任何合法残留）。
**敏感性验证 1:1**：在 `Command.java` 里插一行 `// com/zyd/game/<旧前缀>` →
用例报出「`main/java/.../Command.java` 里出现了旧包名的路径写法」。

**2026-10-14 修正（这条守卫自己就踩了它要防的坑）**：它原来用
`sourceRoot.getParent().getParent()` 定位模块目录，而源码根是 `<module>/src/main/java`，
两次 `getParent()` 得到的是 `src` —— 于是 `testRoot` **恒不存在**、`Files.isDirectory` 判否后
**静默跳过**，test 源码从未被扫过。现在改为按 `pom.xml` 定位（`findModuleDir()`）。
随之要跳过用例**自己**（它必须写出旧包名的两种字面量才能搜它们，否则恒失败）。
判据：**源码扫描类用例里凡是"找不到就跳过"的分支都要能报出来**，
否则它守的东西会在某次路径变动后静默失效。

**验证**：`mvn -B install` = BUILD SUCCESS · 5 模块全 SUCCESS · **365 用例全绿**
（actor 12 + engine 69 + windowbench 284，跳过 1）· doclint 0 告警；
**并重跑了 §十一 的基准**（同一份负载）：8/32/128 连接 → 75.6k / 133.2k / 129.8k 往返/秒、
0 失败，与改名前的 71.3k / 123.2k / 114.7k 同量级、同一形状（峰值仍在 32 连接）——
证明改名没有把端到端弄坏。两次留底都在 `windowbench/results/`，`windows-history.tsv` 里可直接对比。

**失效条件**：等引擎真的要对外发布、且日志器名/属性键也需要统一口径时，
再按"加别名 + 弃用告警 + 一个过渡期"的方式改那两类字符串，不要直接改。

### 十四·二、外部的协议族前缀 `Xt*` → 按"它是什么"命名成 `Cmd*` / `CmdPb*`（2026-10-20）

**触发条件**：`handler/xt`、`message/xt`、`api/message/xt` 三个包与 38 个类型都带着 `Xt` 前缀，
而**这个前缀在仓库里没有任何文档含义** —— 它和已经清掉的 `MS` 前缀同类，
是外部那套产品的协议族名。比 `MS` 更糟的是：`MS` 至少能猜出是两个英文词的缩写，`Xt` 连猜都猜不出。

**我为什么按 `Cmd` 命名**（读代码才知道，不是猜的）：这一族类型的本质是
**「带命令字（cmd）的消息」** —— `CmdRequest`/`CmdResponse` 是在 `Request`/`Response` 上加 cmd；
`CmdPbRequest`/`CmdPbResponse` 是 cmd + **protobuf 载荷**的实现，而**载荷还有 JSON 这一种**
（`CmdPayloadFormat` 就是那个轴）。所以不能按载荷命名成 `Pb*` —— 那会让 JSON 那条路名不副实。

| 现名 | 新名 |
|---|---|
| `XtRequest` / `XtResponse` | `CmdRequest` / `CmdResponse` |
| `XtPBRequest` / `XtPBResponse` | `CmdPbRequest` / `CmdPbResponse` |
| `XtPBMessageHandler`（+With/WithoutSeq） | `CmdPbMessageHandler`（+With/WithoutSeq） |
| `XtPayloadFormat` / `XtWireMode` | `CmdPayloadFormat` / `CmdWireMode` |
| `XtRequestType` / `XtRequestListener` / `XtRequestDispatcher` | `CmdRequestType` / `CmdRequestListener` / `CmdRequestDispatcher` |
| `XtPBMessageMapping` / `XtPBCodecs` | `CmdPbMessageMapping` / `CmdPbCodecs` |
| `XtUtil` / `sendXtPBResponse` | `CmdResponseSender` / `sendCmdPbResponse` |
| 包 `handler/xt`、`message/xt`、`api/message/xt` | `handler/cmd`、`message/cmd`、`api/message/cmd` |

**冻结的一处（这条最重要）**：YAML 键 **`enableXtPBResponseWithSeq` 不改**。
它是部署配置的键，改了会**静默失效**（读不到就走默认值 `false`，表现是"响应突然不带序号"）。
所以 `EngineConfigYaml` 的字段与 Bean 访问器、`EngineConfigFile` 的键登记、`engine.yaml` 的注释
全部保留旧名 —— 判据仍是"**谁在读它**"（见上一节）。Java 方法名 `enableXtPBResponseWithSeq()`
改成了 `enableCmdPbResponseWithSeq()`，两者是不同层的东西。

**规模（实测）**：84 个 `.java` 文件、419 处 `XtPB` + 658 处 `Xt`、5 个目录改名、32 个文件改名；
文档 11 个文件、202 处。**一次全量替换 + 分模块编译**即可，编译错误会把漏网的都点出来。

**踩到的两个坑**：
1. **`isEnableXtPBResponseWithSeq` 这类"大写 E"变体不会被小写开头的整串替换命中** ——
   我第一遍只换了 `enable...`，getter/setter 仍是新名，于是编译报
   `找不到符号: 方法 isEnableXtPBResponseWithSeq()`。判据：**改名后必须再 grep 一次大小写变体**
   （与上一节 `MS*` 那条同一个坑，第二次踩）。
2. **用例会抓住自己**：`LegacyXtNamingTest` 的 javadoc 里我写了旧类型名当例子，于是它先失败。
   我没有加"跳过自己"的分支（那会让"这个文件里真的写了旧名字"永远查不出来），
   而是把例子改成不带该字面量的写法。

**守卫**：`engine/src/test/java/com/zyd/game/engine/LegacyXtNamingTest` ——
扫 `game-platform/` 下所有 `.java`，白名单**只有**冻结的 YAML 键；白名单那条若消失也会失败
（提醒"键被改了、线上配置会静默失效"）。**敏感性验证 1:1**：在 `Version.java` 里插一行带旧前缀的注释
→ 用例报出 `Version.java:2`；删掉 → 通过（本轮实测两次）。

**另外**：`windowbench` 的 `Backdoor.java` 里保留了一个**上游方法名**（`sendXtResponse`）作为注释：
它说明"这条命令号是照着服务端哪个方法复刻的"。注释里的历史名不算违规（判据见
`PackageStructureTest` 的 `noOwnSourceKeepsTheLegacyProductNamePrefix` javadoc），
所以没有跟着改名 —— 改了反而看不出对应关系。

### 十四·一、`MS*` 类名前缀 → 按"它是什么"命名（2026-10-14）

**触发条件**：包名早就改成 `com.zyd.game.engine` 了，但**类名**还留着一批 `MS*`（两个英文词的缩写）前缀。
看 `MSConfig` 既猜不出它是什么，也猜不出它跟同包的 `EngineConfig` 是什么关系 ——
**名字不解释自己就是噪声**。上一轮（§十四）把这一栏判成"不改（纯观感、改动量巨大）"，
**那个判断是错的**：实测只有 8 个类、约 250 处引用，机械替换即可，成本远低于它每天制造的阅读成本。

| 现名 | 新名 | 依据 |
|---|---|---|
| `MSConfig`（配置组件：加载 5 个 YAML + 合并 + 取值） | `EngineConfig` | 它就是引擎配置 |
| `EngineConfig`（YAML POJO） | `EngineConfigYaml` | **跟本仓库既有约定**：`MessageHandlerFactoryConfigYaml` / `ExtensionFactoryConfigYaml` 都带 `Yaml` |
| `MSSystemPropertyKeys` | `SystemPropertyKeys` | 就是系统属性键（**值**冻结，见上表） |
| `MSLogger` | `EngineLogger` | 引擎的日志出口（`LOGGER_NAME_PREFIX` **值**冻结，见上表） |
| `MSEventBusProvider` | `EventBusProvider` | 事件总线提供者 |
| `MSEventBusIdentifiers`（嵌套类） | `EventBusIdentifiers` | 同上 |
| `MSThreadTrack` | `ThreadUsageTracker` | 按组件记录平台线程数 |
| `MSHelper` | `ChannelIpHelper` | 只剩"从 Netty Channel 取客户端 IP"（`checkIPString` 只在内部用） |
| `MSLogo` | `StartupBanner` | 启动/关闭横幅 |

**两个会静默做错的坑**：

1. **改名的先后顺序有意义**。`EngineConfig` 这个名字要先被 POJO 让出来（→ `EngineConfigYaml`），
   `MSConfig` 才能改成 `EngineConfig`；反序会让第二步把刚生成的 `EngineConfig` 再替换一遍。
   顺带一条好消息：`\bEngineConfig\b` 的**词边界**保证 `EngineConfigFile` 不被误伤（下一位是 `F`）。
2. **驼峰/下划线变体不会被整词替换命中**。`MS_CONFIG_SOURCE`、
   `everyMsConfigAccessorIsReadSomewhere`、局部变量 `msConfigSource` 在替换后仍是旧名 ——
   编译不报错、用例照样绿，只是读的人又被误导一次（本轮实测漏了 3 处）。
   **判据**：改名后要再 grep 一遍**大小写不敏感的 `ms` 词根 + 各种命名变体**，不要只 grep 整词。

**"改类名、冻结字符串"这条线怎么划**：判据是**谁在读它**，不是"看起来像不像名字"。

| | 谁在读 | 改不改 |
|---|---|---|
| 类名 / 文件名 | 编译器、IDE、读代码的人 | **改** |
| 线程名（`MS-ShutdownThread` / `MS-SessionScheduler`） | **没有人**（本轮核实） | **改** → `engine-shutdown` / `engine-session-scheduler` |
| 事件总线 id（`MS-SessionCommonEventBus`） | **没有人**（本轮核实） | **改** → `engine-session-common-event-bus` |
| 日志器名前缀、4 个系统属性键 | 消费方的 log4j2/logback 配置、启动脚本 | 2026-10-14 判**不改**（当时有外部消费方）；2026-10-27 全仓只有 `engine-demo/log4j2.xml` 与文档引用，**一起改**成 `com.zyd.game.engine.*` |

**后两栏"没有人读"是查出来的，不是猜的**（这条是 2026-10-14 改的，此前我把它们和日志器名
一起判成"对外可观测标识"，**判错了**）：

- **事件总线 id**：`EventBusProvider.EventBusIdentifiers.SESSION_COMMON` 是
  `new EventBus(id, dispatcher)` 的入参，而 `EventBus` 是**平台自己的类**
  （`com.zyd.game.engine.api.event.EventBus`），它把 id 存进 `private final String id`
  就再没读过 —— 无 getter、无"按名字找总线"的注册表；订阅是按 **bus 对象**登记的
  （`registerByReflection` 只读方法参数类型）。所以这个字符串连"运维 grep"的价值都没有。
  **旁证**：全仓搜该字面量只命中它自己的声明处。
- **线程名**：全仓没有任何按线程名匹配的地方（`ThreadUsageTracker` 记的是同一个字符串，
  见下条坑），改名的代价只是"历史 jstack 截图里的名字对不上"。

**顺带踩到的坑（线程名与记账名必须同源）**：`SessionScheduler` 原本把 `"MS-SessionScheduler"`
写成**两处字面量** —— 一处给 `new Thread(r, ...)`，一处给 `ThreadUsageTracker.addThreadUseRecord(...)`。
两者一旦漂移，现象是"启动日志说有一个调度线程、jstack 里找不到它"，而且不报错。
**处置**：钉成一个 `public static final String THREAD_NAME`，javadoc 里写明它就是记账名。

**守卫**：`PackageStructureTest.noOwnSourceKeepsTheLegacyProductNamePrefix` ——
① 文件名与类型声明（`class|interface|enum|record`）不得以 `MS` + 大写字母开头；
② **字符串字面量**不得以 `MS-` 开头（注释里提到历史名不算违规，那是"它当时叫什么"的事实）。
覆盖**全部 5 个自有模块**的 main+test（actor / engine / engine-api / engine-demo / windowbench）——
`MSLogger` 就在 engine-api，只查 engine 会漏掉它。另有"扫到的源文件数 ≥ 350"的自检，
防止某次路径变动后静默扫空。
**敏感性验证 1:1（两条都做过）**：
① 新建 `engine/src/test/java/.../MSProbe.java` → 报出"文件名本身带 MS 前缀"与"类型声明 MSProbe"
（删掉后 `Compiling 24 source files`，确认不是跑旧 class）；
② 在 **actor** 里新建一个含 `static final String NAME = "MS-Probe";` 的类 →
报出 `actor/src/main/java/.../ThreadNameProbe.java：字符串字面量 "MS-Probe"`
（同时证明覆盖范围真的跨模块，不是只扫 engine）。

**验证**：`mvn -B install` = BUILD SUCCESS · **6 模块**全 SUCCESS ·
**422 用例全绿**（actor 12 + engine-api **18** + engine **103** + windowbench 289，跳过 1）。

**失效条件**：无 —— 这条是永久命名规则（外部的产品名不该出现在自有代码的类型名与运行时字符串里）。
唯一要跟着更新的是覆盖范围：**新增自有模块时，把它的源码根加进 `PackageStructureTest.SCOPES`**。

---

