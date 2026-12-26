# windowbench 文档：自有引擎基准（含 KCP/AEAD/广播/丢包）

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§二·四、§十一·二·三 …）保持不变，便于原文里的交叉引用继续有效。

## 八、与自有引擎的线格式兼容用例（engine 只在 test 作用域）

**为什么要有这一类用例**：本模块的 `client` 包刻意**零 engine 依赖**（不碰传输、会话、配置，
才能脱离网络单测），而 engine 侧的 `CmdPbCodecs` / `CmdPbMessageMapping` 又是**包内可见**的
服务端内部件 —— 于是"两边字节到底通不通"这件事，靠读代码得出的"看起来一致"是**证明不了**的：
两处一起写错时，各自的自洽用例（编了解、解了编）全绿，线上却互相读不懂。

**这一类用例（2026-10-10 新增，`client` 包）**：

| 用例 | 覆盖 | 怎么做到"不是自说自话" |
|---|---|---|
| `EngineWireCompatibilityTest`（4） | 线格式双向 × 两条轴取值 | 上行：本模块 `MessageCodec` 的帧 → engine 真实的 `CmdPbWithoutSeqMessageCreator` / `CmdPbWithSeqMessageCreator` 解析；下行：engine 真实的 `CmdPbResponse.getData` 的帧 → 本模块真实的 `Decoder` 解析。两边都断言到 proto 字段值 |
| `EngineWebSocketRoundTripTest`（1） | 真实 WebSocket 一跳 | 客户端是真实的 `GameServerConnection` + `WebSocketTransport`（真握手、真分帧、真请求响应关联）；服务端管线照抄 `WebSocketChannelInitializer`，最后一环换成用 engine 真实编解码解析/回写的处理器 |

`pom.xml` 里 engine 是 **test 作用域**：写成主作用域等于把 engine 整条栈绑进压测工具，
放弃"载体可替换"这个设计。

**判据（改动后必看）**：改 `client/MessageCodec` 的帧布局、或改 engine 的
`AbstractCmdPb*` / `CmdPayloadFormat`，这两条必须一起跑 —— 只跑本模块的自洽用例会漏。

### 八·一、自建 proto 测试样例会**污染进程级池**，进而打挂别人的用例（2026-10-10 踩到）

**触发条件**：给兼容用例自建一份"最小描述符集 + 映射 XML"（engine 的
`CmdPbWireFormatTest` 就是这么做），再传给 `ProtobufDescriptorPool` / `ProtobufMappingPool`。

**后果**：这两个池是**进程级单例**，且**行为不对称** —— 实测：描述符池会被后一次
`loadFiles` **替换**，而映射池**保留**旧条目。于是自建的 `cmd` 留在映射池里、
它的描述符却没了，`PbCodecTest` 的"池里每个 cmd 都必须查得到类"这条不变量当场失败
（报错是 `message type(windowbench.wire.fixture.TestRequest) not exist!`，
看起来像"测试样例的 proto 写错了"，实际是**别人的用例**被打挂）。

**做法**：兼容用例只加载**仓库里真实的那两份产物**（`PbCodec.load()`，与 `PbCodecTest` 同口径），
不要往池里塞自建条目。真实协议本来就是这两条用例该覆盖的对象。

**判据**：新增用例若需要 proto 定义，先问"能不能用 `PbCodec.load()` 的产物"；
必须自建时，要确认没有别的用例对整池做全量断言。

### 八·二、WS 帧内容是**池化 direct buffer**，engine 的 `MyByteBuffer` 不接受

**触发条件**：在自建的服务端处理器里把 `BinaryWebSocketFrame.content()` 直接交给
engine 的 `createReq`。

**后果**：`MyByteBuffer.array()` 抛 `UnsupportedOperationException: direct buffer`。
表现有两个方向，都会把人带偏：服务端处理器抛错 → 连接被关 → **客户端只看到"等响应超时"**
（`TimeoutException: 等待响应超时（5000ms）: cmd=0_0`），排查方向会被引到"cmd 写错 / 网络不通"上。

**做法**：照真实服务端做 —— 先把整包**拷成堆缓冲**再交给 `createReq`
（真实服务端走 `AbstractInboundHandler.readRangeCopied`）：
`Unpooled.wrappedBuffer(ByteBufUtil.getBytes(frame.content()))`。

**判据**：用例里出现"客户端超时"时，**先把服务端的异常带出来再判**
（`EngineWebSocketRoundTripTest` 就在 `TimeoutException` 分支里 `poll` 服务端错误队列，
有就抛 `AssertionError("服务端处理请求时抛错…", cause)`）—— 否则服务端真抛的错会被超时掩盖。

---

### 八·三、只跑"部分命令链"时，扩展管理器必须显式 `execute`（2026-10-15 踩到）

**触发条件**：写一个用例，为了不拉起整条引擎命令链（那会写状态文件、关掉进程级 actor runtime，
污染同 JVM 的其它用例），只执行 `engine.getConfig()` / `getMessageHandlerFactory()` /
`getTransportManager()` 这几段 —— 此时若负载走的是 **CmdPb 扩展**（`@ListenCmdPbRequest`），
请求会到达引擎但**没人处理**。

**后果**：服务端只留一条 WARN
`<CmdRequestDispatcher> Can't find CmdRequestListener, while cmd is B_1`，
客户端只看到**等待响应超时** —— 与"网络不通 / 帧写错 / 服务端没起"完全同形，
排查方向会被引到载体层。实测（`UdpTransportTest` 第一版）：4 条走引擎的用例全超时，
而 UDP 链路本身完全正常（`datagramsSent` 有值、引擎日志里看得到数据报进来了）。

**做法**：`engine.getExtensionManager().execute()`（关闭时 `rollback()`）——
监听器是在扩展 `init()` 时注册的。**心跳负载不需要它**（`PingPongMessageHandler` 是内置处理器，
不查监听器表），所以"用心跳"也是绕开这个坑的办法。

**判据**：用例里出现"客户端超时 + 服务端没有异常日志"时，先 grep `CmdRequestListener`；
出现 `Can't find CmdRequestListener` 就是扩展没初始化（而不是载体坏了）。

## 十一、自有引擎基准：`tools/RunOwnEngineBaseline`（2026-10-12）

**它解决什么**：`platform-results/` 过去一直是空的 —— 按根文件 §四"任何基准/压测都必须落盘留底"，
自有引擎一份实测留底都没有。这个入口把**自有引擎**在本进程内拉起来，用两种负载之一压一轮并落盘。

**怎么跑**（test 作用域，engine 是 test 依赖；构建产物路径，不是源码）：
```powershell
cd <repo>\platform
mvn -B -pl engine install -DskipTests          # 改了 engine 必须先装，否则跑的是旧 jar
mvn -B -pl windowbench test-compile
mvn -B -pl windowbench org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath `
  "-Dmdep.outputFile=target\cp-test.txt"
# 然后（工作目录 = 模块目录，长 classpath 走 @argfile；见 §六·三·一）：
java -Dstdout.encoding=UTF-8 -cp "target\test-classes;target\classes;<cp-test.txt 的内容>" `
  com.zyd.game.windowbench.tools.RunOwnEngineBaseline --mode=lane --sweep=8,32,128 --duration=10 --warmup=2
```
`build-classpath` 的 `includeScope` 默认就是 `test`（实测 `cp-test.txt` 里含 `junit`/`slf4j-simple`），
不必再传；若非要传，**必须整体加引号** —— 不加引号时 PowerShell 会把 `-Dmdep.includeScope=test`
拆成两个参数，Maven 报 `Unknown lifecycle phase ".includeScope=test"`（实测踩到）。

参数：`--mode=pingpong|lane`（负载模式，见下）/ `--transport=tcp|udp`（**链路**，见 §十一·二）/
`--engine=in-process|external` + `--host` + `--port`
（**被测端位置**，见下）/ `--sweep=8,32,128`（连接档位）/ `--conns=32`（不扫描时单档）/
`--duration` / `--warmup` / `--repeat`（**做基线建议 ≥3**：重复之间的极差就是分辨率下限）/
`--payload=64`（载荷字节数，两种模式都生效）/
`--transport-impl=auto|nio|epoll`（**强制传输实现**，2026-10-27 加，见下）/
`--inByteNumLimit=65536`（引擎的上行帧长上限；**UDP 的接收缓冲 = 4 + 它** ——
调小能让"每个数据报的读都分配 64KB"变成"分配 1KB 多"，但**实测对吞吐没有可测影响**，
见 §十一·二第 3 条）/ `--timeout=3000`。

**`--transport-impl`：让"epoll vs NIO"在同一内核上可比（2026-10-27 加）**：
`auto`（默认，有 epoll 就用）= 原行为；`nio` = **即使有 epoll 也强制 NIO**（对照组）；
`epoll` = 必须有 epoll，取不到就**启动期失败**（不静默降级）。
它等价于设系统属性 `com.zyd.game.engine.transport.impl`，**只对 `--engine=in-process` 有意义**
（外部模式下实现由被测端那个 JVM 决定，本工具改不了 → 直接拒绝，与 `--claim-port` 同一条判据）。
**日志能区分"强制 NIO"与"取不到 epoll 的降级"**：前者是 INFO 且写明"这是对照组，不是降级"，
后者在 Linux 上是 WARN —— 第一版没区分，读报告的人会把一次有意的对照读成"这台机器缺原生库"。

**被测端位置（`--engine`，2026-10-14 加）**：默认 `in-process` 把引擎起在**本 JVM 里**，
于是压测线程与被测线程**抢同一批 CPU、共享同一个堆** —— 高连接档下"客户端饱和"与"服务端饱和"
**分不开**。`--engine=external --host=<地址> --port=<端口>` 改为连**已经在别处跑着**的引擎：

| | `in-process`（默认） | `external` |
|---|---|---|
| 引擎生命周期 | 本工具启动 / 关闭 | 归别人；本工具只连 |
| 引擎配置 | 本工具写 `engine-config/` 并应用为系统属性 | 仍写 `engine-config/`（留底 + 可照抄），但**不**应用 |
| `engineSessions` / `engineClosedSessions` | 引擎内部计数 | **`-1`**（读不到，别读成 0） |
| 泳道读数（额度 / denied / 拒绝提交） | 进程内观测 | **「不可得」**（在另一个进程里） |

- 引擎侧入口：`engine-demo`（裸引擎与工具模块）的 `com.zyd.game.engine.demo.RunEngine`
  （`--seconds=<n>` 可选；启动后打一行 `[RunEngine] READY <引擎类名>=<端口>`，脚本靠它拿端口 ——
  配置里写 `tcpServerPort: 0` 时只有它知道绑到哪）。配置与 proto 路径照旧由系统属性给：
  `-Dcom.zyd.game.engine.configPath` / `workspaceConfigPath` / `protoDescSetPath` / `protoMappingPath`。
- **`RunEngine` 开箱即用需要日志绑定（2026-10-20 修掉的真缺陷）**：engine 只用 SLF4J 门面，
  而 `engine-demo` 此前既没有绑定也没有 `log4j2.xml`。现象是
  `[RunEngine] 引擎启动失败（见上方日志）`，而**上方一行日志都没有** ——
  `EngineLogger.ensureInit()` 抛的 `Init Engine Logger fail!` 本身也被 NOP logger 吞掉，
  于是"启动失败但没有任何原因"，第一反应会去查 `.\config\port.txt`（实测就是这么被带偏的）。
  现在 engine-demo 自带 `log4j2` 三件套（`log4j-slf4j2-impl` + `log4j-core`，runtime 作用域）与
  `log4j2.xml`；`LoggingBindingTest`（3 条）守着，其中一条**读 pom** 防"依赖被降成 test 作用域"
  —— 那种退化在 surefire 里完全看不见（测试 classpath 仍有绑定），只有 `java -cp ... RunEngine` 才炸。
- **一台机器上的"分进程"基准（2026-10-20 实测）**：没有第二台机器时，这是能做到的最好近似 ——
  `RunEngine` 一个 JVM、压测端另一个 JVM（各自堆、各自线程），网络仍是回环。
  实测 `--engine=external --transport=tcp --conns=2 --duration=3 --warmup=1`
  → **22 366 往返/秒、p50 70us、p99 415us、失败 0**（留底
  `platform-results/2026-10-20_094539-own-engine-pingpong-tcp`）。
  **读法**：2 连接 / 3 秒 / 单次重复，**不是容量结论**，它证明的是"这条路真的能跑通"；
  跨机器的网络代价仍测不到（回环不丢包、不排队、RTT≈0），要弱网只能靠 `--loss`（§十一·三）。
- **`lane` 模式的外部引擎侧 classpath 必须含本模块的 `test-classes`**：回包的
  `OwnEngineLaneExtension` 在那里（工具会把这句打进报告）。`pingpong` 没有这个要求。
- **退出码**：前提没满足（引擎起不来 / 连不上 / `--engine=external` 忘了 `--port`）时**退出码 1**，
  且留底里已写明"本次不构成基准结论" —— 脚本据此判断，不要看 `platform-results/` 有没有新目录。
- **实测（2026-10-14，本机 12 核，两个进程）**：`--engine=external --mode=lane --conns=4 --duration=5`
  → 36 997 往返/秒、`errors=0`（每条请求都跨进程走完 TCP → 泳道 → 扩展 → 回包），
  两侧测试样例 SHA256 逐字节相同；同参数 `in-process` 是 41 782 往返/秒。留底见
  `platform-results/2026-10-14_151708-own-engine-lane`（external）与 `..._152018-own-engine-pingpong`（in-process）。
  **这两组数只用来证明"模式能跑通"，不是容量结论**（4 连接、5 秒、单次重复）。

**它测什么、刻意不测什么**（读数字前必须知道）：
两种模式跑的是**同一条**链路（默认 `TCP → Netty 读取 → 帧切分 → 会话表 → 处理器分发 → 响应写出`；
`--transport=udp` 时把 TCP 换成裸 UDP，见 §十一·二），差别只在处理器那一层：

| `--mode` | 负载 | 过泳道？ | 它回答的问题 |
|---|---|---|---|
| `pingpong`（默认） | `PING_PONG(3)` + JSON | **不过**（心跳处理器有意同步处理） | 传输层这一层能跑多少（上界） |
| `lane` | `CmdPbWithoutSeq(2)` + 真 protobuf，由自带扩展回 `value+1` | **过**（`MessageAsynHandler` → `SessionRequestLane`） | 每条请求都过一次泳道要付多少 |

两者都**不含**：protobuf 的真实业务 schema（lane 用自建测试样例）、DB/Redis/RMI 与业务逻辑、
WebSocket 端点（自有引擎的 `WebSocketNettyEngine` 要用**舰队模式**去压 —— 见 §二·一·2）。
所以它回答"引擎**连接 + 单条消息处理**这一层能跑多少"，
**不是**"整服能承载多少玩家"。

**工具自己打开 actor 观测**（`-Dcom.zyd.game.actor.observe=true`，在 `main` 第一行 `System.setProperty`）：
模块额度的 `peak`/`denied` **只在观测打开时采集**，不开时留底里恒为 0 —— 而"没采集"与"没发生"
读数完全一样，会被读成"额度没拦过"（假结论）。开销是每 60 秒一行日志。

**留底**（每次运行一个目录，全部自动生成）：
`platform-results/<时间戳>-own-engine-<mode>-<transport>/` 下 `meta.txt`（时间/命令/参数/机器/JVM）、
`report.txt`（完整控制台，stdout+stderr 双写）、`report.html`（自包含，列注解取自
`MetricGlossary`）、`windows.tsv`（每个连接档位每次重复一行）、`steps.tsv`、
`conclusion.txt`（结论 + 适用前提）、`engine-config/`（**本次用的引擎配置**，含
`engine.yaml` / `handler.yaml`，UDP 还有 `transport.yaml`，lane 模式还有 `extension.yaml`
与 `proto/` 测试样例）；
另有跨运行汇总 `platform-results/windows-history.tsv`。列名在 `MetricGlossary.OWN_ENGINE_ENTRIES` 里，
**新增列必须同时登记**，否则报告里那一列没有注解（`HtmlReportTest` 对 actor 表就是这么守的）。

### 十一·一、`--mode=lane`：过泳道的负载怎么造（2026-10-12）

**负载形状**：`OwnEngineLaneProtocol`（自建 protobuf 测试样例，cmd `B_1`，
`BenchLaneRequest{int32 value, string filler}` 上行、`BenchLaneResponse{int32 value}` 下行）
+ `OwnEngineLaneExtension`（`@ListenCmdPbRequest(B_1)`，回 `value+1`）。
链路：`CmdPbWithoutSeqMessageHandler → SessionRequestLane.submit → 会话 actor 邮箱 →
反序列化 → CmdRequestDispatcher → 扩展方法 → 序列化 → 回包`。

**为什么自建测试样例而不是用业务服工程的真实产物**：
① 基准要自包含 —— 真实产物由会被移除的 `业务服工程` 的 generate-sources 产出，
把基准绑上去等于"自有引擎能跑多少"取决于一个待删模块构建过没有；
② 两个 proto 池是**进程级单例**，若使用真实 cmd（`0_0`）就得覆盖真实映射（污染同 JVM 的其它用例，
见 §八·一）。测试样例用真实产物里不存在的 `B_1` 就避开了这个两难。
为此 `PbCodec` 加了 `load(dir, mapping, requiredCmd)` 重载（原版把自检 cmd 写死成 `0_0`），
两参数版行为不变。

**扩展的写法有三条硬约束**（都由框架定死，写错了表现为"启动期报错"或"请求没人回"）：
构造器必须是 `(int id)`（`ExtensionManager` 反射取的就是它）；`init()/destroy()` 必须实现
（`Extension` 是抽象类）；方法最后一个参数用 **`Session`** —— `CmdPbRequestListener` 的判据是
"最后一个参数不是 `Session` 就要求会话已验证"，而验证要过登录流程（基准不该引入登录依赖）。

**为什么不用 admin 通道当泳道负载（实测后放弃）**：admin 处理器确实走泳道，
但它的**拒绝分支会顺手 `closeSessionAsyn(ILLEGAL_ADMIN)`** —— 实测每连接约 10 条请求就被断连
（压测端看到 `EOFException`），量出来的是"连接建立 + 一条请求"，不是泳道吞吐。
**判据**：挑"能持续回包"的路径当负载；只看"它走不走泳道"不够。

**实测（2026-10-12，12 核 / JDK 25.0.4.1，同进程；6 档 × 3 次 × 30s，留底
`platform-results/2026-10-12_193025-own-engine-lane/`）**：

| conns | 吞吐中位 | 重复极差 | p50 | p99 | `denied`（累计） |
|---|---|---|---|---|---|
| 16 | 115 366 | 4.9% | 121~130us | 271~287us | 0 |
| 32 | 148 038 | 2.0% | 193~201us | 543~575us | 0 |
| 48 | **158 508** | 1.0% | 271~287us | 863~1151us | 0 |
| 64 | 37 331 | 3.5% | 1151us | 2431~2559us | 每 30s +2.3 万 |
| 96 | 33 910 | 1.4% | 1215us | 2431~2943us | 每 30s +2 万 |
| 128 | 33 639 | 0.9% | 1215~1279us | 2815~3583us | 每 30s +2 万（首例超时 1 次） |

**结论（这条比数字本身值钱）**：吞吐在 **48 连接（= `ms_session` 模块额度）处达到 158.5k，
一过 48 就塌到 ~34k（−79%）**，而 `denied` 正好从 0 跳到每窗口 2 万级。
**额度就是那道坎**，且**额度不够时不是"平缓饱和"，而是台阶式塌方** ——
因为 `ModulePermitGate.tryAcquire()` 是非阻塞的，失败方要"回队尾轮转"，超额请求变成反复重投。

**敏感性验证（1:1，只改一个值）**：把 `Common.moduleMaxConcurrentTasks` 临时改成 256
（把改过的 `actor/actor_runtime.xml` 放到 `windowbench/target/test-classes/actor/` 上，
**classpath 前置**即可影子掉 engine jar 里那份；跑完删掉，不落源码），同一档位：
64 → **174 606**（×4.7）、96 → **164 184**（×4.8），`denied` 归零、p50 从 1151us 回到 303~431us。
→ 证明"塌方由额度造成"，不是 CPU 到顶。**判据：额度必须 ≥ 稳态并发（基准里≈连接数）。**

**已按该判据改掉发布配置（2026-10-12，用户拍板）**：
`engine/src/main/resources/actor/actor_runtime.xml` 的 `Common.moduleMaxConcurrentTasks` 48 → **256**，
同时 `windowFactor` 64 → **384**（**必须一起改**：窗口是额度的上限，1 核机器窗口 = `1 × windowFactor`，
只抬额度会让 1~3 核机器启动即失败 —— 报 `module permit exceeds runtime window`）。
改完用**发布配置**（无影子文件）复跑同一档位：64 → **159 330**、96 → **162 654**，
`denied` 归零、0 失败，日志里额度显示 `256(default(Common))`
（留底 `platform-results/2026-10-13_091527-own-engine-lane/`）。
**所以现在这条基准的 64/96 档不再受额度限制**；表里 37 331 / 33 910 两个数是**改之前**的历史值，
留着是为了说明"塌方长什么样"。机制与调参判据见 `game-platform/engine/copilot-instructions.md` §三。

**两种模式能直接比吗**：同机同档位同窗口长度下**可以**，但要连着 `--payload` 一起引。
实测 48 档：lane 158.5k / pingpong 139.3k（第三轮基线）—— lane **更快**，
因为 pingpong 的 JSON 载荷要走 `JsonFormat` 解析，而 lane 走 protobuf 二进制；
"过泳道"那一次入队/调度的代价小于 JSON 解析的代价。
**所以"过泳道一定更慢"是错的**：要说得清"和什么比"。跨模式比较务必用同一轮配对运行
（`--mode` 两次、其余参数完全一致），不要拿不同轮次的数字混比。


**实测（2026-10-12，12 核 / JDK 25.0.4.1，压测端与被测端同进程）—— 四轮，后一轮都在修正前一轮**：

**第一轮**（3 档 × 1 次，`--duration=10`）：8 → 71 315、32 → 123 151、128 → 114 670 往返/秒
→ 当时写"饱和点在 32 附近"。

**第二轮**（7 档 × 2 次，`--duration=10 --repeat=2`）：

| conns | 吞吐中位 | 重复极差 | p99 |
|---|---|---|---|
| 8 | 84 158 | 4.1% | 180~185us |
| 16 | 107 501 | 1.2% | 367~431us |
| 24 | 105 567 | 3.4% | 927~1087us |
| 32 | 129 397 | 4.2% | 959~1023us |
| 48 | 141 206 | 5.5% | 1087~1535us |
| 64 | 142 171 | 13.6% | 1471~2303us |
| 128 | 85 608 | 33.5% | 8703~12287us |

→ 当时写"饱和点 48~64；128 是真退化（−39%）"。

**第三轮**（6 档 × 3 次，`--duration=30 --warmup=5 --repeat=3`，**actor 观测关**，
留底 `platform-results/2026-10-12_173816-own-engine-pingpong/`）：

| conns | 吞吐中位 | 重复极差 | rtt p50 | p99 |
|---|---|---|---|---|
| 16 | 113 639 | 4.4% | 129~134us | 287~303us |
| 32 | 138 470 | 2.1% | 213~218us | 607us |
| 48 | 139 253 | 5.4% | 319~335us | 799~927us |
| 64 | **143 815** | 4.0% | 431us | 1023~1407us |
| 96 | 128 370 | **15.8%** | 671us | 2431~3839us |
| 128 | 131 133 | 5.6% | 895~927us | 2559~3455us |

→ 当时写"吞吐 32~128 是平台期（≈130k~144k），没有 128 崩溃；p99 单调上升"。

**第四轮 = 配对基线（两种模式同参数各跑一轮，`--duration=30 --warmup=5 --repeat=3`，
**actor 观测开**）**：
留底 `platform-results/2026-10-12_193025-own-engine-lane/`（lane）与
`platform-results/2026-10-12_194849-own-engine-pingpong/`（pingpong）。

| conns | pingpong 吞吐中位（极差） | lane 吞吐中位（极差） | lane / pingpong |
|---|---|---|---|
| 16 | 112 887（3.7%） | 115 366（4.9%） | 1.02 |
| 32 | 135 591（10.6%） | 148 038（2.0%） | 1.09 |
| 48 | 149 089（7.1%） | **158 508**（1.0%） | 1.06 |
| 64 | 148 997（2.1%） | 37 331（3.5%） | **0.25**（额度塌方） |
| 96 | **150 691**（0.9%） | 33 910（1.4%） | 0.23 |
| 128 | 144 827（1.3%） | 33 639（0.9%） | 0.23 |

| conns | pingpong p50 / p99 | lane p50 / p99 |
|---|---|---|
| 16 | 131~140us / 240~253us | 121~130us / 271~287us |
| 48 | 319~383us / 543~575us | 271~287us / 863~1151us |
| 128 | 863~895us / 1407~1535us | 1215~1279us / 2815~3583us |

**最终结论（前三轮都被这一轮修正，读报告请以此为准）**：
- **pingpong（不过泳道）在 48~128 连接之间是平台期（≈145k~151k 往返/秒）**，
  没有"128 崩溃"：第三轮 128 档的 131k 与第四轮的 145k 差异来自重复极差（5.6% vs 1.3%）
  与 JIT/机器状态，量级上都是平台期。**判据：先看极差；极差大（>10%）时加长窗口或加重复，不要下结论**
  （第三轮 96 档极差 15.8% 就是这种"不该拿来下结论"的行）。
- **lane（过泳道）在额度以内反而更快**：≤48 档 115k~158k，比 pingpong 高 2%~9% ——
  pingpong 的 JSON 载荷要走 `JsonFormat` 解析，lane 走 protobuf 二进制。
  **"过泳道一定更慢"是错的**；要说清"和什么比、载荷是什么格式"。
- **lane 的可用上限是模块额度，不是连接数**：一过 48（= `ms_session` 额度）吞吐塌到 ~34k（−79%），
  `denied` 每 30 秒涨 2 万；把额度临时改成 256 后同档位恢复到 174 606 / 164 184、`denied` 归零
  （1:1 敏感性验证）。**判据：额度必须 ≥ 稳态并发。** 机制与调参判据写在
  `game-platform/engine/copilot-instructions.md` §三。
- **p99 随负载单调上升，是唯一持续恶化的指标**：pingpong 240us（16）→ 575us（48）→ 1.5ms（128）；
  lane 287us（16）→ 1.15ms（48）。**"该开到多少连接"是延迟决定的，不是吞吐决定的**。
- **窗口长度是结论的一部分**：10s 与 30s 在 128 档给出 85k 与 131k/145k 两组数（差 40%+），
  而两者的 `meta.txt` 里 duration 都写得清清楚楚 —— 引用数字时必须连着 duration 一起引。
- **前提（别把它读成"服务端上限"）**：这几轮的数字是压测端与被测端**同进程同机**（12 核）的结果，
  高连接档下两者**共享 CPU**，所以"客户端饱和"与"服务端饱和"在这份数据里**分不开**。
  **2026-10-14 起工具已支持分开**（`--engine=external` + `--host/--port`，见本节开头的表），
  本机两个进程已实测跑通；**真·分机器**只差第二台机器（当前只有一台，故此项仍待办）——
  届时在 B 机跑 `engine-demo` 的 `RunEngine`、在 A 机跑 `--engine=external --host=<B>` 即可。
- 跨运行对比用 `platform-results/windows-history.tsv`（`mode` 列区分两种负载，**不要跨 mode 混算中位**）。
- **观测开关不改变 pingpong 的量级**：第三轮（观测关）与第四轮（观测开）的 pingpong 平台期
  都在 145k~150k（观测只多一行 60 秒日志），所以这两轮可以放在一起看。

**它撞到的两个引擎启动阻塞（都已修，见 engine 模块文档 §八·8）**：
`ExtensionManager` 未配置扩展观察者时 `Class.forName(null)` → NPE；
`AdminMessageHandler` 未配置 admin 参数时 `Pattern.compile(null)` → NPE。
两者都发生在**命令链上**，于是"任何配置都起不来"。这印证了一条判据：
**"362 条用例全绿"不等于"引擎能启动"** —— 全仓此前没有一处 `new GameServerEngine()`。

**它需要的 slf4j 绑定**：engine 的 `LoggingCommand` 启动时用
`EngineLogger.ensureInit()`（判据是 `defaultLog.isErrorEnabled()`）校验日志设施，没有绑定
（slf4j 用 NOPLogger）时会抛 `Init Engine Logger fail!`。所以 `pom.xml` 里加了
**test 作用域**的 `slf4j-simple`（理由与选型写在 pom 注释里；发行包与主代码不受影响）。

**别用 `RunFleetAgainstStub.locateModuleDir()` 找本模块目录**：它按目录名找，
而本模块的目录名在不同检出里可能不同 → 结果会写到别的模块去（2026-10-12 已修）。
`ModuleLocator` 改成按 `src/main/java/com/zyd/game/windowbench` 包路径认模块。

**跨运行汇总表的"表头只写一次"陷阱（2026-10-12 实测踩到）**：
`RunRecorder.recordRow` 的跨运行文件 `<table>-history.tsv` **只在首次创建时写表头**，
之后一直是**追加**。所以本工具一旦改列（例如加 `repeat`），
旧行与新行会**列数不同**、而且**不报错** —— 用表格工具打开就是错列，
看起来"数据对不上"，实际是两代 schema 混在一张表里。

处置（本轮做的，可复用）：① 工具在跑之前比对历史表表头，不一致就打 WARN 并给出建议
（`warnIfHistorySchemaChanged`，不自动改文件 —— 那是改历史留底，得由人决定）；
② 人工把旧行**改名归档**（本轮两次：加 `repeat` 时归档
`platform-results/windows-history-2026-10-12-pre-repeat-schema.tsv`（11 列 7 行），
加 `mode`/`laneRejected`/`laneDenied` 时归档
`platform-results/windows-history-2026-10-12-pre-mode-schema.tsv`（12 列 15 行）；
现行表重写表头后与新列对齐（15 列））。
**判据**：追加型汇总表改 schema 时，必须"归档旧文件 + 校验新表每行列数一致"，不要就地混写。
**推论**：加列是有成本的（要归档一次），所以列要一次想清；但**"两种负载混在一张表里却看不出来源"
是更贵的成本** —— `mode` 列就是这么来的。
### 十一·二、`--transport=udp`：裸 UDP 链路的实测与读法（2026-10-15）

**怎么跑**：`--transport` 默认 `tcp`；`udp` 时本工具会**自己写一份点名 `UdpNettyEngine` 的
`transport.yaml`**（所以 `--engine=in-process` 不需要手工配），并显式写出
`udp.maxDatagramBytes = 4 + inByteNumLimit`（值等于引擎侧的自动值，写出来是为了留底里能直接看到）。
客户端侧是裸 `java.net.DatagramSocket`（与 TCP 侧的裸 `Socket` 对称 —— 基准工具不用 Netty，
理由见类注释）。

**实测（2026-10-15，本机 12 核 / Windows / JDK 25，in-process，载荷 64B，每档 2s 预热 + 10s × 3 次重复）**：

| 连接数 | TCP 吞吐中位（往返/秒） | TCP p50 | UDP 吞吐中位 | UDP p50 |
|---|---|---|---|---|
| 1 | 25 380 | 36us | 22 399 | 40us |
| 32 | 187 686 | 156us | 45 796 | 700us |
| 64 | 177 972 | 351us | 44 626 | 1 407us |

留底：`platform-results/2026-10-15_134729-own-engine-pingpong-udp`（32 连接）、
`..._135304-own-engine-pingpong-udp`（32 连接 + `--inByteNumLimit=1400`）、
`..._134821-own-engine-pingpong-tcp`（32 连接 TCP），以及 1 / 64 连接各两轮。
跨运行汇总 `platform-results/windows-history.tsv` **从 16 列起**（新增 `transport` 列）；15 列的旧行归档在
`platform-results/windows-history-2026-10-15-pre-transport-schema.tsv`（按本文件末节的判据做的人工归档）。

**三条结论（每条都写了判据，别只记数字）**：

1. **回环上 UDP 不比 TCP 快**：单连接 40us vs 36us（吞吐 22k vs 25k）—— 差异落在重复极差
   （2.7% / 3.7%）边缘。**"UDP 更快"这个直觉在没有丢包、没有排队的回环上不成立**；
   UDP 的价值（不被队头阻塞、不重传、不累积延迟）要在**丢包/高 RTT/多流**的场景里才体现，
   那需要真实网络或注入丢包 —— 本工具目前做不到，所以**这条结论的适用范围就是"回环"**。
2. **UDP 的并发天花板 ≈ 一个 worker 线程**：32 连接就到顶（45.8k），64 连接不涨反降（44.6k）
   而 p50 翻倍（700 → 1 407us）。**判据**：`45k ≈ TCP 的 187k ÷ 4 个 worker 线程 = 47k` ——
   也就是"一条 DatagramChannel 固定绑在一个 EventLoop 线程上"（Netty 的保证），
   32/64 个对端全部挤在那一个线程里处理；TCP 的 32/64 条连接则分散在 4 个 worker 上。
   **推论（容量规划用）**：一个 UDP 端点的吞吐上界就是**单线程处理能力**（本机 ≈ 45k 往返/秒），
   要更高只能**加端点**（多端口；将来可用 `SO_REUSEPORT` 把多条 DatagramChannel 绑同一端口）。
   引擎侧已登记同一条结论（`game-platform/engine/copilot-instructions.md` §二十 —— 只写一处，这里只给数字）。
3. **`maxDatagramBytes` 的大小对吞吐没有可测影响**：`--inByteNumLimit=1400`（接收缓冲 1404B）
   vs 默认 65536（65540B）= **46 084 vs 45 796**（差 0.6%，落在 1.8%~2.6% 的极差内）。
   所以取值该按「消息大小 + 路径 MTU」定（公网 1200~1400），**不要**为了"省内存"去猜 ——
   这条实测**证伪**了"每个数据报读一次分配 64KB 拖慢了 UDP"这个假设。

**已排除 / 未查清（别把结论当根因）**：
- 已排除：接收缓冲大小（上面第 3 条）、"每次往返多一次固定开销"（单连接两边持平）。
- 未查清：回环上 IP 层与 UDP syscall 的开销、Netty 每个数据报一次 buffer 分配/释放的代价。
  要定位得上 profiler（本轮没做）—— 所以第 2 条给出的是**现象 + 与线程模型的吻合**，
  不是"逐行 profile 出来的根因"。

**口径差异（读 errors 前必看）**：TCP 的 `errors` 是**故障计数**（一次超时/断连即结束该连接的窗口）；
UDP 的 `errors` 是**丢包计数**（超时记一次失败后**继续压** —— 裸 UDP 无重传，丢包是链路特性，
不该把"丢了一个包"放大成"这条连接废了"）。所以**不要跨链路比 errors**，要比就比吞吐与 RTT。
本机回环上两者都是 0（`errors=0`）。

**UDP 的外部模式（`--engine=external`）有个额外前提**：UDP **没有握手**，本工具无法在压测前探测
可达性 —— 端口/地址不对时表现为"第一个窗口全部超时"（工具会打一行提示，并把 `errors` 交给
`windows.tsv` 的 note 列解释），而**不是**像 TCP 那样在开跑前就报"连不上"。
引擎侧必须真的起 `UdpNettyEngine` 端点（配置模板随结果写到 `engine-config/transport.yaml`）。

### 十一·二·一、UDP 基准必须"先测试登录、再认领"（D7，2026-10-16）

**触发条件**：跑 `--transport=udp`（任何模式）。**2026-10-16 起这是硬前提**，
不认识它的人会看到"所有请求都超时"，而日志指向网络。

**背景（引擎侧的规则）**：UDP 会话在引擎侧"**未认领就什么都不通**" ——
连心跳都被整包丢弃（设计文档 D2 的严格口径）。而认领凭证必须由**可靠通道**上的业务登录签发
（`ServerContext.completeLogin`）。所以 UDP 基准不能只有一条 UDP 通道。

**落地（`writeEngineConfig` + `drive`）**：

1. **`transport.yaml` 写两个端点**：第一个是 **TCP 可靠通道**（`--claim-port`，进程内由本工具挑
   一个空闲 TCP 端口），第二个是**被测的 UDP 端点**（`--port`）。引擎不允许两个端点配同一个
   端口号，所以必须两个不同的端口。
2. **每条连接先经 TCP 做一次"测试登录"**：发 `OwnEngineClaimProtocol.CMD`（`B_2`）的 CmdPb 请求，
   扩展 `OwnEngineClaimExtension` 调 `server.completeLogin(session)` 并把 16 字节凭证编成
   **hex 字符串**回包（`bench.claim.BenchClaimResponse{ticket}`）。
3. **再在 UDP 上认领**：发 22 字节的认领帧，读 6 字节应答，**结果码必须是 0（OK）**；
   不是 0 就直接把这条连接记成失败（`建连或认领失败：…`），因为后面每个请求都只会超时。
4. **认领必须发生在"将要承载压测流量的那条" UDP 连接上**：服务端的会话由数据报的**源地址**
   （= 本地端口）决定，另开一条连接认领只会让新的那条（未认领）继续什么都不通。
5. **`--engine=external` 必须给 `--claim-port`**：引擎已经在别处跑着，本工具挑不了那个 TCP 端口。
   **缺了它是启动期失败**（不是"静默跳过认领"）：否则所有请求都超时，而看不出原因。
   守卫：`RunOwnEngineBaselineOptionsTest.externalUdpWithoutClaimPortIsRejected`（1:1 敏感性验证过）。

**⚠ 认领用的那条 TCP 通道必须活到连接结束（2026-10-19 实测踩到，代价是整轮数字失真）**：

引擎侧 D5 的不变量是"**可靠通道断了，它对应的 UDP 会话就不能再发业务消息**" ——
认领把 UDP 会话绑到了登录那条 TCP 会话上，而**每个已认领的业务数据报**都要现查"归属还在不在"。
所以"登录完就 `close()`"（第一版 `fetchClaimTicket` 用 try-with-resources 写的）的后果是：

| | 修之前 | 修之后 |
|---|---|---|
| `pingpong + udp`、4 连接、5s | **998 往返/秒**、`失败=2`（每连接一次） | **21 185 往返/秒**、`失败=0` |

引擎日志里的判据（出现它就是这个坑）：
`<UdpInboundHandler> 数据报被丢弃并关闭该会话：认领它的可靠会话 sessionId=N 已经不在`。
**客户端侧完全看不出是"身份没了"** —— 它只看到超时，而 UDP 的超时被记成丢包（继续压），
于是数字看起来像"链路很慢"，不像"跑错了"。

修法（现在的实现）：`claimUdpSession` 把 `TcpLink` 交给 `UdpLink.keepReliableLink(...)` 持有，
由 `UdpLink.close()` 一起关 —— 与真实客户端同形（玩家登录后 TCP 一直连着）。
**判据一句话**：UDP 基准的可靠通道生命周期必须 **≥** 被测 UDP 连接的生命周期。

**为什么凭证走 hex 字符串而不是 `bytes` 字段**：客户端要把它**原样**写入认领帧，hex 是双射
（16 字节 ↔ 32 字符）且不依赖"这个包装库的 `getValue` 到底返回什么类型" ——
后者的代价是"认领永远 BAD_TOKEN"，而两端看起来都正常。

**票必须绑到引擎里"真实存在"的会话上（2026-10-16 D5 之后的新约束）**：登记表在认领时会拿绑定去问
"签发这张票的可靠会话还在不在"，而引擎在**每个已认领会话的业务数据报**上也会再查一次 ——
所以"编造一个 `SessionIdentifier` 去领票"这条老写法（测试树里图省事用过）现在会拿到
`EXPIRED`，就算硬写进去，那条会话的第一个业务数据报也会被丢并关掉。
**测试树的对应改法**（`client/UdpTransportTest.claim(...)`）：本用例的引擎只配了 UDP 端点、
没有可靠通道，所以它先发一个**形状不完整**的数据报把服务端会话建出来（会话由源地址建立），
用 `UdpSessionManager.sessionFor(peer)` 拿到句柄、再拿它去 `issue(...)`。
**判据**：认领应答不是 0 时，先看"票是绑到谁身上的"，而不是先怀疑网络。

**为什么扩展要自己把 `ServerContext` 存下来**：`Extension.server` 是 `private` 且没有访问器，
而 `completeLogin` 只能在业务侧调用。`OwnEngineClaimExtension` 覆写 `setServerContext`
（public）把上下文留下来 —— 这是目前唯一不改契约层的取法。详见
`game-platform/engine/copilot-instructions.md` §二十一·四。

**代价与收益（诚实说明）**：认领是**一次性**的（每条连接一个 TCP 往返 + 一个 UDP 往返），
对稳态吞吐**没有可测影响**；它的价值是"**证明这条路在生产配置下真的能跑通**"，
顺带让基准开始模拟真实客户端的"两条通道同时存在"（用户 2026-10-15 明确的架构）。

**实测（2026-10-16，本机 12 核 / Windows / JDK 25 / in-process / 4 连接 / 1s 预热 + 4~5s）**：

| 组合 | 吞吐（往返/秒） | p50 | errors | 留底 |
|---|---|---|---|---|
| `pingpong + udp` | 29 653 | 107us | 0 | `platform-results/2026-10-16_114340-own-engine-pingpong-udp` |
| `lane + udp` | 23 504 | 140us | 0 | `platform-results/2026-10-16_114409-own-engine-lane-udp` |
| `pingpong + tcp`（回归） | 56 414 | 64us | 0 | `platform-results/2026-10-16_114433-own-engine-pingpong-tcp` |
引擎侧日志可核对认领真的发生了：
`<UdpInboundHandler> 来自 /127.0.0.1:xxxxx 的 UDP 会话认领成功（sessionId=…，归属可靠会话 sessionId=…）`
——**"归属可靠会话"那一列就是 TCP 登录那条会话**，也就是"两条通道同时存在"的直接证据。
**这三次是 `--repeat=1` 的验证性运行**（不是基线）：要拿容量结论仍按 §十一·二 的口径
（`--repeat=3`、同一台机器、同一档位）。

**读数字时的注意**：UDP 的 `errors` 是**丢包计数**（见 §十一·二 的口径差异），
而认领失败是**建连层失败**（记 `errors` 一次并结束该连接的窗口）—— 两者在 `windows.tsv` 里
都进 `errors` 列，靠 `note` 列的 `first=…` 区分。

> **上面那张表（含 `pingpong + tcp` 的 56 414）全部是 `--in-flight=1`（串行）的数字**（2026-10-20 补注）。
> 串行模型把每条连接的吞吐钉在 `1/RTT`，所以它们是**模型下限**、不是引擎上限：
> 同一台机器、4 连接、`--in-flight=16` 时 TCP 实测 **245 998 往返/秒**（×3.5）。
> 详见 §十一·二·六 —— 引用这些数字时请一并说明 `--in-flight`。

**外部模式实测（2026-10-19，本机 12 核 / Windows / JDK 25 / 两个进程 / 4 连接 / 1s 预热 + 5s）**：

| 模式 | 吞吐（往返/秒） | p50 | errors | 留底 |
|---|---|---|---|---|
| `--engine=external --transport=udp --claim-port=<tcp>` | 26 467 | 119us | 0 | `platform-results/2026-10-19_091010-own-engine-pingpong-udp` |
| `--engine=in-process --transport=udp`（同日同档位回归） | 21 185 | 140us | 0 | `platform-results/2026-10-19_090904-own-engine-pingpong-udp` |

**怎么跑外部模式**（实测可用的一套命令，两个进程）：
1. 先用进程内模式跑一轮，拿到它写出的 `platform-results/<时间戳>-.../engine-config/`（自包含：
   `engine.yaml` / `transport.yaml`（两个端点）/ `handler.yaml` / `extension.yaml` / `proto/`）。
2. 起被测引擎：`java -Dcom.zyd.game.engine.configPath=<那个目录> … -cp <含 windowbench
   test-classes 的 classpath> com.zyd.game.engine.demo.RunEngine --seconds=90`
   —— **classpath 必须含 `windowbench/target/test-classes`**，因为配置里的
   `OwnEngineClaimExtension` 在测试树里（引擎侧要能反射创建它）。
   就绪判据是它的 `[RunEngine] READY UdpNettyEngine=<端口>` 行。
3. 跑基准：`--engine=external --transport=udp --host=127.0.0.1 --port=<UDP 端口>
   --claim-port=<TCP 端口>`（两个端口都从第 1 步的 `transport.yaml` 读）。
4. 收尾：`Stop-Process -Id <RunEngine 的 pid>`（或等 `--seconds` 到点）。

**读法**：外部模式比进程内**略高**（26.5k vs 21.2k）是合理的 —— 压测线程与被测线程不再抢同一批
CPU/堆。**但这两个数字不能当容量结论**（`--repeat=1`、只跑一轮）；要结论仍按 §十一·二 的口径。
### 十一·二·二、`--mode=broadcast`：帧同步 / 状态同步的负载模型（2026-10-19）

**触发条件**：要回答"UDP 端点在**真实用途**下能承载多少"。现有 `pingpong`/`lane` 都是
"一请求一响应、串行等"，而 UDP 的真实用途是"客户端**不等响应**、服务端**按帧率广播**" ——
实测 5% 丢包下串行模型崩塌 332 倍（§十一·三），那是**模型的失真**，不是 UDP 的代价。

**怎么跑**：
```
--mode=broadcast --transport=udp --semantics=state|frame --frame-rate=50
--conns=4 --duration=10 --warmup=2 --repeat=3 [--loss=5]
```
- `--semantics=state`（默认）：**状态同步**（最新优先）—— 客户端只收，丢帧由下一帧覆盖。
- `--semantics=frame`：**帧同步**（可靠有序）—— 客户端发现序号缺口就发 NACK，
  服务端从**环形缓冲**（帧率 × 2 秒，至少 1024 帧）补发。
- **支持 `--transport=udp` 或 `kcp`**：TCP 的内核重传让丢帧恒为 0，两种语义会测成一模一样
  （启动期就拒绝，不静默跑）。KCP 下"丢帧"通常恒为 0（它自己重传），
  所以 `broadcast` + KCP 读的是**延迟**（p99 里含重传税），不是丢帧率 —— 见 §十一·二·三。
- `--frame-rate` 由客户端在**订阅请求**里声明、服务端**回显**生效值；不一致立刻失败
  （否则"我按 50Hz 数、它按 20Hz 发"，数字全错却看不出来）。

**指标（`broadcast.tsv` + `broadcast-history.tsv`，与 `windows.tsv` 分表）**：

| 列 | 含义 | 易误读 |
|---|---|---|
| `framesPerSec` | 到达帧/秒 | **不是容量**：理论上限 = 帧率 × 连接数。贴着上限说明跟得上 |
| `lostFrames` / `lostPercent` | 序号缺口 | 判据是**序号**，不是"等超时"（后者会把"服务端卡一下"算成丢帧） |
| `nacks` / `recovered` | 补帧请求数 / 补回来的帧数 | 帧同步语义下才有；`recovered < nacks` 说明**补帧本身也丢了** |
| `frameP*us` | 单向帧延迟（服务端发出 → 客户端收到） | 不是 RTT；**跨机器时钟不同源，这一列不可比** |
| `stalls` | 连续等待超时的次数 | 服务端停推 vs 链路丢包：`stalls` 是前者 |

**实测（2026-10-19，本机 12 核 / Windows / JDK 25 / 回环 + `--loss` / 4 连接 / 50Hz / 10s × 3 次重复）**：

理论上限 = 帧率 × 连接数 = **200 帧/秒**（无丢包时逐点吻合）。

| 丢包 | `state` 帧/秒 | `state` 丢帧 | `state` p99 | `frame` 帧/秒 | `frame` 丢帧 | `frame` 补帧（恢复率） | `frame` p99 |
|---|---|---|---|---|---|---|---|
| 0% | 200 | 0.00% | 1.7~3.3ms | 200 | 0.00% | — | 1.3~2.6ms |
| 5% | 191 | 4.59% | 1.0~2.4ms | 199 | 4.83% | 267 → 255（**95.5%**） | 22.5~23.6ms |
| 10% | 178 | 10.71% | 0.8~1.1ms | 148（极差 147~196） | 9.37% | 454 → 403（**88.8%**） | 23.6ms |
| 20% | 164 | 18.09% | 0.7~0.9ms | 185 | 18.29% | 984 → 787（**80.0%**） | 43.0ms |

**四条读法（这是 KCP 选型的直接输入）**：

1. **无丢包时两种语义完全等价**（都是 200 帧/秒、p99 1.3~3.3ms）——
   "可靠有序"只在真的丢包时才要付钱。
2. **`state` 的 p99 几乎不随丢包变化**（0.7~3.3ms）：丢帧就是"那一帧没了"，
   延迟分布不受影响。代价全部体现在**丢帧率**上（≈ 链路丢包率）。
3. **`frame` 的 p99 跳到 22~43ms**，且随丢包率上升 —— 这是"补帧"的固定税：
   发现缺口要一个 RTT + 服务端从环形缓冲补发。**判据：帧同步的 p99 ≈ 一个 RTT + 补发排队**。
4. **`frame` 的恢复率随丢包下降**：95.5% → 88.8% → 80.0%。
   缺的那部分是"**NACK 或补发本身也被丢了**" —— 在裸 UDP 上做可靠有序，
   **可靠性本身会衰减**；这正是 KCP（带重传与拥塞控制）要解决的问题。
   顺带一个反直觉现象：**20% 丢包下 `frame` 的到达帧率反而高于 `state`**（185 vs 164）——
   因为补帧把丢掉的帧补回来了，而 `state` 丢掉的就真没了。

> **口径提醒**：这些数字全部来自**回环 + 应用层丢包代理**，不是真实网络。
> 真机上的差异主要在 RTT（补帧税 ≈ 一个 RTT），所以**公网部署时 `frame` 的 p99 会比这里更差**，
> 而 `state` 几乎不变 —— 这条推论比绝对数字更有用。

**无丢包时的线性性**（同日）：1/2/4 连接 @50Hz → **50 / 100 / 201 帧/秒**，
与"帧率 × 连接数"逐点吻合 —— 所以"帧/秒 低于上限"才值得怀疑容量。

**一条产品级发现（做这套矩阵时撞出来的）**：**`udp.claimTimeoutMS`（默认 5s）在丢包链路上偏紧**。
认领帧重试的预算（3 × `--timeout` = 9s）超过了票的 TTL，于是"两次重试 + 一次成功"
必然撞 `EXPIRED`，整条连接报废。**真实客户端也会撞上**（它的处置是重新登录 —— 多一次登录往返）。
**做法**：公网/弱网部署把 `claimTimeoutMS` 调到 **10~30s**；代价是伪造源地址能占更久的未认领会话。

**两个只能跑起来才发现的坑（都已修，别再踩）**：
1. **订阅的 ack 可能排在别人的帧后面**：定时器是"第一个订阅者"起的，后续连接在等自己 ack 时，
   别人的帧已经在路上。第一版直接断言"读到的必须是 ack"，现象是
   `订阅应答的 cmd 不是 B_3，而是 B_4`，整条连接提前结束、帧率小一半。
   修法：读 ack 之前把沿途的帧消费掉，并把"期望序号"推到它们之后。
2. **补帧的 ack 与补发的帧在同一条 socket 上**：第一版在 `requestReplay` 里"读到 ack 才返回、
   顺手把先到的帧存进 pending"，结果**先到帧**时 ack 留在了流里 —— 下一轮主循环把它当成
   "意外的帧"。修法：`requestReplay` **只发不读**，ack 由主循环按 cmd 消费掉
   （补成功几帧由 `recovered` 回答，补不上由 `lost > recovered` 回答）。

**第三条（属于准备动作，不是广播特有）**：**认领帧必须重试**。丢包链路上认领帧或它的应答
丢一次就整条连接报废，而"准备动作失败"会被读成"服务端扛不住"。
实测 `--loss=5 --conns=1` 直接 0 帧。现在重试 3 次，并把 **`ALREADY_USED` 当成功**
（票是我们自己刚申请的，只可能是"上一次到了服务端、应答丢了"）。

**服务端那半边**（`OwnEngineBroadcastExtension`）的两个约束：
- **定时器用 `scheduleAtFixedRate`**（固定帧率），不是 `scheduleWithFixedDelay` ——
  后者会让"发一帧慢了"永久拉低后续帧率，测出来的帧率取决于"第一帧有多慢"。
- **定时任务必须自己兜异常**：`scheduleAtFixedRate` 里抛异常会**永久停掉**这个任务
  （JDK 的语义），现象是"广播停了"而客户端只看到帧率变 0。

### 十一·二·三、`--transport=kcp`：可靠有序的 UDP（2026-10-17）

**触发条件**：帧同步要求"所有客户端看到同一帧、且按序"（用户 2026-10-17 拍板：
**状态同步不要求一致性、帧同步要求一致性**）。裸 UDP 的应用层补帧在丢包下**恢复率会衰减**
（§十一·二·二：95.5% → 80.0%），KCP 用重传把"缺的那部分"补回来。

**怎么跑**：
```
--transport=kcp --mode=pingpong|broadcast [--semantics=state|frame] [--loss=<百分比>]
```
- 每条连接一个本地 UDP 端口 + 一个随机 conv；**仍然要认领**（与裸 UDP 共用凭证与字节形状，
  认领帧作为第一条 KCP 消息发出）。
- 参数与引擎默认值一致（`kcp.mtu=1400 / interval=10 / fastResend=2 / noCongestionControl=1`）；
  引擎侧 `transport.yaml` 会写 `KcpNettyEngine` + `kcp:` 块，**改一端必须同步改另一端**。
- `--loss` 对 KCP 也有效（它同样是数据报）：代理给每个客户端一个专属 socket，
  所以引擎看到的源地址仍是"每个客户端一个"。

**口径（与裸 UDP 不同，混比会读错）**：
- **`errors` 是故障计数**：KCP 会重传，等不到响应就是真故障（一次失败即结束该连接的窗口）。
  裸 UDP 的"超时 = 丢包、继续压"在这里**不成立**。
- **`broadcast` 的丢帧率通常恒为 0**（KCP 保证送达），代价体现在 **p99 帧延迟**上。
  所以 KCP 的广播数字要读"帧/秒 + p99"，不是"丢帧率"。

**实测（2026-10-17，本机 12 核 / Windows / JDK 25 / 回环 / 4 连接）**：

| 场景 | 吞吐 | 丢帧 | p99 | 对照（裸 UDP） |
|---|---|---|---|---|
| pingpong，0% 丢包 | **18 004 往返/秒**，p50 200us | — | 511us | 26 467 往返/秒（KCP 多了确认/重传/窗口） |
| broadcast `frame`，0% 丢包 | 200.5 帧/秒 | 0 | 1.2ms | 200 帧/秒、p99 1.3~2.6ms（等价） |
| broadcast `frame`，**10% 丢包** | **199.5 帧/秒** | **0** | **43ms** | 148 帧/秒、丢帧 9.37%、p99 23.6ms |

**三条读法**：
1. **KCP 把丢包全部补回来**（10% 丢包下仍 0 丢帧、帧率不掉）—— 这是它相对"应用层补帧"的
   唯一但关键的收益。
2. **代价是 p99 约为应用层补帧的 2 倍**（43ms vs 23.6ms）：KCP 的 RTO/重传节奏比
   "应用层快速 NACK"更保守。判据：**要"一帧不丢"选 KCP；要"最快看到最新状态"选裸 UDP**。
3. **无丢包时 KCP 比裸 UDP 慢约 30%**（pingpong 18k vs 26k）：确认、窗口、定时器都是成本。
   所以 KCP 只该用在"帧同步"这条通道上，不要拿它替代状态同步。

**加密（AEAD over KCP，2026-10-17）**：`--kcp-aead-key=<64 个 hex 字符> [--kcp-aead-key-id=<n>]`
（**只对 `--transport=kcp` 有意义**）。不传 = 明文；传了就必须生效（与引擎侧同一条红线：
缺 key / hex 非法 / 长度不对都在启动前失败）。
- **留底目录与历史表的 transport 列会写成 `kcp+aead`**（例如
  `2026-10-17_151145-own-engine-pingpong-kcp+aead`）：加密会改变吞吐，若都写 `kcp`，
  同一张表里就混着两种口径，读的人会把“加密的代价”读成“这次机器慢”。
- **实测（4 连接、3 次重复取中位）**：明文 **18 540 往返/秒**（p50 195~206us、p99 479~671us）；
  AEAD **15 949 往返/秒**（p50 221~247us、p99 511~959us）——约 **−14% 吞吐、+25~40us**。
  broadcast + 10% 丢包、加密后仍是 **200 帧/秒、0 丢帧、p99 34.8ms**。
- **客户端也必须有 KCP 时钟**：等响应时要用短超时（10ms）轮询并调用 `update + flush`，
  否则丢掉的请求永远不会重传 —— 一次丢包就变成“整条连接超时”。第一版就是这样，
  被“篡改一个数据报”的用例暴露（服务端丢弃篡改包，客户端 5 秒不重传 → 超时）。

**每会话密钥（`--kcp-aead-per-session=true`，2026-10-19）**：必须与 `--kcp-aead-key` 一起用
（PSK 是 HKDF 的根），只对 `--transport=kcp` 有意义；引擎配置里对应
`kcp.aead.perSessionKeys: true`（由本工具自动写进留底目录）。
- **它不是一个性能档位**：数据路径与全局 PSK 完全相同（同一把 AES-GCM、同一份线上格式），
  所以**吞吐不该有差异**；分开标注（`kcp+aead-session`）只是为了让“这条数字用的是哪种密钥口径”可回查。
- 派生点是“登录回回来的 16 字节凭证”，所以客户端必须在**发出第一个数据报之前**换钥匙
  （`claimSession` 里就在这一步；换晚了的现象是“认领永远超时”）。
- **实测（2026-10-19，回环，4 连接 × 5s，两次）**：**16 188 / 15 585 往返/秒**、
  p50 215~219us、p99 607~639us、失败 0、认领 4/4 —— 与全局 PSK 的 15 949（3 次中位）同档。
**一个只有跑起来才发现的坑（已修）**：**`writeOutByteBuf` 返回 true = 所有权已转移**。
KCP 是"复制 + 投递到 EventLoop"，复制完必须自己 `release()` —— 漏了不会报错，
只会每响应一次泄漏一块 direct buffer。实测（首次 KCP 基准，4 连接 × 5 秒）被
`ResourceLeakDetector` 报 LEAK，堆栈指向 `Response.getData`。
守卫：`KcpTransportRoundTripTest.writingAResponseReleasesTheBufferItCopies`（确定性断言 refCnt）。

**留底**：
- `platform-results/2026-10-17_134300-own-engine-pingpong-kcp/`（**这一轮有 LEAK**，保留作为缺陷现场）
- `platform-results/2026-10-17_134714-own-engine-pingpong-kcp/`（修好后）
- `platform-results/2026-10-17_134754-own-engine-broadcast-kcp/`（0% 丢包）
- `platform-results/2026-10-17_134829-own-engine-broadcast-kcp/`（10% 丢包）
- `platform-results/windows-history.tsv` 与 `broadcast-history.tsv` 的 `transport=kcp` 行。
### 十一·二·四、认领窗口（`claimTimeoutMS`）的调参实测：5s 在 20% 丢包下太紧（2026-10-20）

**问题**：`udp/kcp.claimTimeoutMS` 默认 **5000ms**，它同时是「认领凭证有效期」与「未认领会话的
回收超时」。引擎侧文档一直建议"弱网调到 10~30s"，但那条建议此前**没有实测支撑**。

**自变量**：丢包率（`--loss`）× 认领窗口（`--claim-timeout-ms`，本批新增选项，会写进留底配置）。
**因变量**：`EXPIRED` 次数、认领成功**平均用了几轮**（每轮 = 重新登录换新票）、
**平均发了几次认领帧**。这两个平均值才是"窗口够不够"的稳定观测量 ——
"成功/失败"看不出差别（12 个格子里 `claimsFailed` 全是 0，重试总能救回来）。
**固定**：`--conns=16 --duration=1 --warmup=0 --repeat=1`，UDP pingpong，`--timeout=3000`
（`--timeout` 同时是"等认领应答"的上限，所以客户端一轮认领重试预算 = 3 × 3s = **9s**）。

| 丢包 | `claimTimeoutMS` | `EXPIRED` | 平均轮次 | 平均认领帧 | 窗口外耗时（16 条取最大） |
|---|---|---|---|---|---|
| 0% | 5000 / 10000 / 30000 | 0 | 1.00 | 1.00 | 112 / 136 / 171 ms |
| 5% | 5000 | 0 | 1.00 | 1.00 | 2361 ms |
| 5% | 10000 | 0 | 1.00 | 1.13 | 5152 ms |
| 5% | 30000 | 0 | 1.00 | 1.00 | 2201 ms |
| 10% | 5000 | 0 | 1.00 | 1.06 | 5128 ms |
| 10% | 10000 | 0 | 1.00 | 1.13 | 8095 ms |
| 10% | 30000 | 0 | 1.00 | 2.06 | 8157 ms |
| **20%** | **5000** | **6** | **1.44** | **2.94** | 11 112 ms |
| **20%** | 10000 | **0** | 1.06 | 1.44 | 11 142 ms |
| **20%** | 30000 | **0** | 1.06 | 1.44 | 11 163 ms |

**读法（三条，都能指导动作）**：

1. **`claimTimeoutMS` 不是"网络参数"，而是"必须大于客户端一轮认领的重试预算"**：
   实测 20% 丢包下 5s（< 9s 预算）出现 **6 次 `EXPIRED`**、平均 **1.44 轮 / 2.94 帧**；
   10s 与 30s 都是 **0 次 `EXPIRED`**、1.06 轮 / 1.44 帧。
   判据：`claimTimeoutMS ≥ 认领重试次数 × 单次等待上限`（默认 3 × 3s = 9s → **配 10s**）。
2. **够用之后再配大没有额外收益**：10s 与 30s 逐项相同 —— 所以别为了"稳"配 30s，
   配大了的代价是"伪造源地址的人能占更久的未认领会话"（这是它作为安全参数的边界）。
3. **10% 及以下丢包时 5s 就够**（`EXPIRED` 0 次）；拐点在 20% 附近，与"9s 预算 vs 5s TTL"吻合。

**这张表不能读成承载量**：`--duration=1` 只是为了缩短实验，吞吐列没有意义（这里也没记）。
`窗口外耗时` 是 16 条连接里**最慢那条**的建连 + 认领耗时，噪声很大（同一格重复会差 2~3 倍），
不要拿它比 5s 与 30s；比"平均轮次 / 平均帧数"。

**留底**：`platform-results/claim-window-matrix.tsv`（12 行，机器可读）+ 每次运行各自的目录
（`meta.txt` 里有 `--claim-timeout-ms`，`engine-config/transport.yaml` 里有写进去的 `claimTimeoutMS`）。

**顺带修掉的两个测量缺陷（都会让"准备动作"污染结论，2026-10-20）**：

1. **窗口起点**：`drive()` 原来在起线程之前就算 `deadlineNanos`，于是**建连 + 认领的耗时被算进测量窗口**。
   实测 20% 丢包 + 3s 窗口时，一条连接的认领就能把整个窗口吃光 —— 读数变成
   「**0 往返/秒、失败=0**」，看起来像"服务端不干活"，实际是"窗口被准备动作吃没了"。
   现在每个线程在**自己准备好之后**才算起点（与 broadcast 早就有的做法一致）。
2. **吞吐分母**：原来用墙钟（含准备动作），现在用**配置的测量时长**。
   同一份实测里墙钟 6.0s / 配置 3s → 分母差一倍，吞吐被低估一半。
   为免读者误以为"真的压了 N 秒"，`report.txt` 在准备动作占窗口 **>25%** 时会打一行提示
   （`⚠ 准备动作占了窗口的 X%`）。
   副作用：`windows.tsv` 的吞吐会**略微**高于旧数据（TCP 建连只要几毫秒，差 <1%），
   与旧留底对比时记住这一条。

### 十一·二·五、KCP 参数曲线（`mtu` / `interval` / `fastResend`）：只有一个真的值钱（2026-10-20）

**怎么量**：新增 `--kcp-mtu` / `--kcp-interval` / `--kcp-fast-resend` / `--kcp-nodelay`
（只对 `--transport=kcp` 有意义；工具**解析一次、两处共用** —— 客户端连接与引擎配置写同一组值，
`mtu` 尤其是必须同源的：它同时是引擎的接收缓冲上限）。
固定 `--conns=4 --duration=5 --warmup=2 --repeat=2`，pingpong，`--payload=64`。

| 分组 | 单元格 | 吞吐中位（极差） | p50 | p99 | 失败 |
|---|---|---|---|---|---|
| 无丢包 | interval=10（默认） | 18 847（17 794~18 847，5.9%） | 195us | 671us | 0 |
| 无丢包 | interval=20 | 17 781（17 272~17 781，2.9%） | 203us | 959us | 0 |
| 无丢包 | interval=50 | 20 168（18 715~20 168，7.8%） | 183us | 735us | 0 |
| 无丢包 | mtu=1200（interval=10） | 21 643（19 226~21 643，12.6%） | 175us | 511us | 0 |
| 5% 丢包 | fastResend=0 | 1 088（975~1 088） | 204us | **43.0ms** | 0 |
| 5% 丢包 | fastResend=2（默认） | 1 074（1 052~1 074） | 199us | **41.0ms** | 0 |
| 5% 丢包 | fastResend=5 | 1 075（977~1 075） | 198us | **41.0ms** | 0 |
| 5% 丢包 | interval=10 | 1 086（960~1 086） | 214us | 49.2ms | 0 |
| 5% 丢包 | interval=20 | 1 017（917~1 017） | 206us | 51.2ms | 0 |
| 5% 丢包 | interval=50 | **518**（484~518） | 239us | **139.3ms** | 0 |

**三条结论（都带判据）**：

1. **`interval` 只在丢包时值钱**。无丢包时 10 / 20 / 50 的差异（17.8k~20.2k）**小于重复极差**
   （2.9%~7.8%），不能说"调 interval 有效"；5% 丢包下 **interval=50 把吞吐砍半**
   （1086 → 518）、p99 从 49ms 涨到 139ms —— 因为重传的节拍就挂在 interval 上。
   **默认 10ms 是对的**，别为了省 CPU 调到 50。
2. **`fastResend` 在"单分段"负载下测不出价值**（0 / 2 / 5 三档完全相同，p99 都是 41~43ms）。
   这不是"它没用"，而是**模型测不到**：快速重传的触发条件是"后到的 ACK 跳过了某个分段"，
   而 pingpong + 64B 载荷同一时刻只有 **一个** 分段在途，永远凑不出"后面的 ACK"。
   **把载荷放大到跨分段就测出来了** —— 见下面的补测（不用新模式，`--payload=4000 --kcp-mtu=1400` 即 3 段/条）。
3. **`mtu` 不是吞吐旋钮**：1200 与 1400 的差异（21.6k vs 18.8k）落在 12.6% 的重复极差里；
   载荷 64B 只占一个分段，改 mtu 只改"每包开销"，不改分段数。
   它的真正用途是**适配路径 MTU**（公网 1200）与 **AEAD 的 `mtu+33<=1500` 约束**。

**顺带一条模型事实（别读成缺陷）**：**5% 丢包让串行 KCP 从 ~19k 掉到 ~1.1k（−94%），而 `失败=0`**。
代价是**重传等待**（每次丢包等一个 RTO 量级的补发），不是失败 ——
这正是"可靠有序"在串行请求-响应模型上的价格，与裸 UDP 的"丢一次永久失败"是两种代价。
真实帧同步是"服务端定时推、客户端只收"，不会出现"每个往返都可能丢一次"的形状。

**留底**：`platform-results/kcp-param-matrix.tsv`（10 行）+ 每次运行各自的目录
（`engine-config/transport.yaml` 里写着这一轮真正生效的 `mtu` / `nodelay` / `interval` / `fastResend`）。

#### 补测：把载荷放大到跨分段，`fastResend` 立刻可测（2026-10-20 晚）

**动机**：上面那组结论 2 说"单分段测不出 `fastResend`" —— 但"测不出"不等于"没用"。
不用新模式也能补上：**一条消息跨多个分段**时，同一时刻就有多个分段在途，
后到的 ACK 会跳过丢掉的段，快速重传才有触发条件。
做法：`--payload=4000 --kcp-mtu=1400`（**3 段/条**，`mtu` 仍是 1400，不触发路径 MTU 问题）。

| 丢包 | `fastResend` | 吞吐中位（极差） | p50 | p99 |
|---|---|---|---|---|
| 0% | 2（默认） | 12 710（10 941~12 710，16.2%） | 335us | 799us |
| 5% | **0** | **626**（559~626，12.0%） | 319us | **86.0ms** |
| 5% | **2（默认）** | **722**（680~722，6.2%） | 303us | **69.6ms** |
| 5% | 5 | 569（454~569，25.1%） | 415us | 90.1ms |
| 10% | **0** | **264**（256~264，3.0%） | 447us | **118.8ms** |
| 10% | **2（默认）** | **322**（308~322，4.7%） | 399us | **90.1ms** |
| 10% | 5 | 267（245~267，9.2%） | 607us | 118.8ms |

**结论（三条，都是可动作的）**：
1. **默认 `fastResend=2` 就是最优**：5% 丢包下比 0 高 **+15%** 吞吐、p99 低 **19%**；
   10% 丢包下比 0 高 **+22%**、p99 低 **24%**。两次的极差区间都不重叠，差异不是噪声。
2. **关掉它（=0）的代价是 15~22% 吞吐 + 20% 左右的 p99** —— 所以"单分段测不出"**绝不能**读成"关掉也行"。
3. **调大（=5）反而更差**（5% 丢包下 569 vs 722，−21%）：多余的快速重传会抢走带宽，
   这是"重传放大"的经典形状。**不要往 5 调。**

**留底**：`platform-results/kcp-fastresend-multiseg.tsv`（7 行）+ 各自运行目录。

> **顺便记住这个方法论**：判断"某个参数有没有用"之前，先问"**我的负载形状能不能触发它的机制**"。
> 同一份代码、同一个参数，64B 载荷下"完全无效"，4000B 载荷下"+22%"。差别不在参数，在**在途分段数**。

### 十一·二·六、在途条数（`--in-flight=N`）：串行模型把吞吐钉在 `1/RTT` 上（2026-10-20 晚）

**问题**：本工具默认"发一条等一条"（`--in-flight=1`）。这个模型在物理上把每条连接的吞吐
钉在 `1/RTT` 上 —— **吞吐上不去时读不出"是服务端不行"还是"模型串行"**。
而真实客户端（尤其帧同步）会同时有多条上行在途。

**做法**：新增 `--in-flight=<n>`（默认 1；只对 `--transport=tcp|kcp` 有意义）。
实现是"窗口内保持 n 条在途、响应按发送顺序配对"（队列里存的是**那条请求**的发送时刻，
所以 p99 里含**排队时间** —— 这是刻意的：它就是要观测的东西）。
**裸 UDP 被挡在参数校验里**：它的乱序/丢包会让"响应按发送顺序回来"这个假设失效，
那种"最新优先"语义由 `--mode=broadcast --semantics=state` 表达。

**实测**（`platform-results/in-flight-matrix.tsv`，4 连接、5s、repeat=2、pingpong、64B）：

| 在途 | TCP 吞吐（极差%） | TCP p50 / p99 | KCP 吞吐（极差%） | KCP p50 / p99 |
|---|---|---|---|---|
| 1 | 71 241（3.0%） | 55 / 100us | 24 082（10.0%） | 162 / 431us |
| 2 | 104 427（9.8%） | 75 / 139us | 23 342（0.5%） | 319 / 703us |
| 4 | 150 321（9.8%） | 107 / 200us | 24 399（7.3%） | 639 / 1 919us |
| 8 | 177 628（0.3%） | 168 / 383us | 23 263（3.6%） | 1 343 / 3 199us |
| 16 | **245 998**（33.1%） | 319 / 703us | 24 752（6.2%） | 2 559 / 5 631us |

**三条结论**：

1. **TCP 的吞吐随在途近似线性上升**（71k → 246k，×3.5），p50 从 55us 涨到 319us（排队）。
   所以**"TCP 只能跑 5.6 万往返/秒"是串行模型的下限，不是引擎上限** ——
   之前所有 `pingpong + tcp` 的数字都要按这条重读（§十一·二 表里 56 414 那一行）。
   要回答"引擎的 TCP 能扛多少"，必须用 `--in-flight>1`。
2. **KCP 的吞吐在这个形状下是平的**（23.3k~24.8k，与在途无关），在途只把延迟推高
   （p50 162us → 2 559us，×16）。**不要**把它读成"KCP 协议上限 24k" ——
   本工具量不出瓶颈在哪（客户端 `KcpLink` 每条消息都要 `update+flush`、引擎侧每会话单线程推进、
   KCP 自身窗口），要分清必须做 profile。可确定的只有一条：**在这套实现上，
   "靠加在途条数提高 KCP 吞吐"是无效的**（换成 `interval=20` 也一样：24 806）。
3. **流水线能"藏住"重传**（这条最有设计价值）：串行 KCP + 5% 丢包只有 **1.1k 往返/秒**（§十一·二·五），
   而**在途 16 + 5% 丢包 = 27 502**（比串行无丢包的 24k 还高），代价是 p99 36.9ms。
   机制：串行时一次丢包阻塞整个往返；流水线时重传与其它在途请求重叠。
   **判据：丢包的代价取决于并发度，不是丢包率一个数能概括的。**
   → 帧同步/状态同步该用"多条在途 + 允许个别补发"，而不是"一问一答"。

**留底**：`platform-results/in-flight-matrix.tsv`（12 行）+ 各自运行目录。

> **口径提醒**：`--in-flight>1` 与 `=1` 的**吞吐不可直接比**（前者含并发，后者被 1/RTT 钉住）。
> 报告里会打一行说明这一点，`windows.tsv` 的 `note` 列也会写 `in-flight=N`（看列先看它）。

#### 为什么 KCP 加在途无效：**一个端点 = 一个 EventLoop = 一个线程**（2026-10-20 晚，已坐实）

上面结论 2 只说"KCP 吞吐是平的"，没说**为什么**。补了三组证据：

**证据 1 —— 与连接数无关（一个连接就已经是全部）**（`--in-flight=16`，5s，repeat=1）：

| 连接数 | KCP 吞吐 | p50 | p99 |
|---|---|---|---|
| 1 | **24 700** | 607us | 1 279us |
| 4 | 22 593 | 2 687us | 6 399us |
| 16 | 21 818 | 10 751us | 23 551us |
| 32 | 22 279 | 21 503us | 55 295us |

**1 条连接与 32 条连接的吞吐一样**（22k~25k），而延迟随连接数线性上涨 ——
这是"**存在一个全局串行瓶颈**"的典型形状（如果是"每连接串行"，conns=1 时应该只有 6k）。

**证据 2 —— 那个瓶颈是一个线程**：32 条连接 × 2 个窗口的 **64 条认领日志全部来自
`[Nio--WorkerEventLoop--0]`**（同一份 `report.txt` 里 grep `KCP 会话认领成功`）。
机制：**KCP 端点只绑一个 `DatagramChannel`**，所有会话的数据报都从它进来，
而引擎的不变量是"KCP 状态只在端点 Channel 的 EventLoop 上访问" ——
所以**入站、重传推进、响应写出全在同一个 worker 线程上**。
对照：TCP 是"每连接一个 Channel"，4 个 worker 线程能分担（4 连接 `--in-flight=16` 实测 **245 998**）。

**证据 3 —— 不是算力不够**：JFR（`settings=profile`，8 秒）只采到约 **134 个 CPU 样本**
（12 核 × 8s 按 10ms 采样本该是万级）—— 进程绝大部分时间在**阻塞/等待**，
所以"加机器核数"或"换更快的 CPU"都不会提升这个数。

**结论（可指导动作）**：
1. **KCP 端点单端口的吞吐上限 ≈ 一个 EventLoop 线程的处理能力（本机 ~22~25k 往返/秒）**，
   与连接数、在途条数、`interval` 都无关（`interval=20` 实测 24 806，一样平）。
2. **要更高吞吐只有两条路**：① **配多个 KCP 端点**（不同端口，各自独立的 EventLoop ——
   这是配置级、立刻可用）；② 把会话处理 offload 到独立线程池（**引擎侧改造，未做**，
   且会与"KCP 状态只在 EventLoop 上访问"这条不变量冲突，需要先设计）。
3. **选型含义**：KCP 适合"帧同步"（服务端定时推、客户端只收），**不适合**"高并发请求-响应"；
   后者该走 TCP（可多线程分担）或裸 UDP（无状态推进）。
   反过来：**KCP 的上限是"一个核"，而它的价值是"可靠有序"** —— 这两件事要分开评估。

> **注意本节的适用范围**：以上都是"单端点 + 本机回环"的实测。公网 RTT 更大时，
> 单线程会先被"等待"占满（同样的 ~24k 里每条的 CPU 时间更短），上限可能更高；
> 但"单线程"这条结构不会变。

#### 验证路径 ①：多端点能扩容（`--kcp-endpoints=N`，2026-10-20 晚，已实测）

工具新增 `--kcp-endpoints=<n>`：写 n 个 KCP 端点（in-process 各自探测空闲端口），
客户端按 `connIndex % n` **确定性**分散（同一份参数跑两遍，第 i 条连接连的端口一样）。
`--loss` 与它互斥（代理是"一个监听端口 → 一个目标端点"，多端点会让"经没经代理"不可核对）。

**A. 请求-响应（`--in-flight=16 --conns=16`）**：

| 端点数 | 吞吐 | p50 | p99 |
|---|---|---|---|
| 1 | 21 920 | 10 751us | 30 719us |
| 2 | 40 215（**×1.83**） | 5 631us | 16 383us |
| 4 | 63 444（**×2.90**） | 3 711us | 10 239us |

**B. 服务端推送（`--mode=broadcast --semantics=frame --conns=100`，目标 100×帧率）**：

| 帧率 | 端点数 | 实测帧/秒 | p50 | p99 |
|---|---|---|---|---|
| 800Hz（目标 80 000） | **1** | **61 009**（**饱和，追不上**） | 69 631us | 3 276 799us |
| 800Hz | 2 | **80 021**（追上） | 639us | 180 223us |
| 800Hz | 4 | **80 021**（追上） | 511us | 106 495us |
| 400Hz（目标 40 000） | 1 | 40 035（追上） | 1 471us | 155 647us |
| 200Hz（目标 20 000） | 1 | 20 012（追上） | — | — |

**三条结论**：

1. **瓶颈确实是"一个线程"，不是"KCP 协议"**：端点数翻倍，吞吐跟着涨（1.83× / 2.90×）。
   没到 4× 的原因很明确 —— **压测端与被测端在同一个 JVM、共享 12 核**（`--engine=external` 也还是同一台机器）；
   客户端本身也要花 CPU 编解码与 syscall。所以这里的倍数应读作"**至少**这么多"，不是上限。
2. **推送与往返是两个上限**：单端点往返 ~22k，而**单端点推送 ~61k 帧/秒**（推送每条只有一个 `sendto`，
   没有"等响应"）。**容量换算：20Hz 帧同步下，单端点约 3 000 客户端**（61 000 / 20），
   4 端点约 12 000 —— 这是目前能给出的、最有决策价值的数字。
3. **饱和点远早于"延迟不可用"**：单端点 800Hz 时 p50 已 69ms、p99 3.3s（帧在排队），
   而 2 端点同样负载 p50 只有 639us。**判据：不要用"饱和吞吐"当运营值**，
   用"p99 还稳得住"的那一档（本例是 ≤400Hz×100 或 2 端点×800Hz）。

**留底**：`platform-results/kcp-endpoints-matrix.tsv`、`platform-results/kcp-push-ceiling.tsv` + 各自运行目录。

> **2026-10-27 已实现（WSL 实测通过）**：`SO_REUSEPORT`（`udp.reusePort` / `kcp.reusePort`，
> 同端口多 Channel，客户端只认一个端口）与"分段合并减少 syscall"（`udp.gro` = UDP_GRO）。
> 判据与实测记录见 `game-platform/engine/docs/03-config-and-transport.md` §二十三·二。
>
> ## ⚠️ WSL 只验正确性，**不量性能**（2026-10-27 用户拍板，全仓适用）
>
> **规则**：WSL 用来在 Windows 上**验证 epoll 模式的正确性**（代码跑得通、选项生效、日志对、
> 用例全绿）；**它无法正确测算 Linux 上的性能**。
> **所以 WSL 上的吞吐/延迟不能用于**：当 Linux 生产基线、比较 epoll 与 NIO 谁快、与外部的
> Linux 数字对照。
>
> **依据（同机同参数实测）**：Windows 原生 **35 197** 往返/秒；而 WSL2 里**无论 NIO 还是 epoll**
> 都只有 26.6k~27.5k（`--transport-impl` 同内核对照：nio 26 639 vs epoll 27 511，差异 3.3%
> 小于重复极差 7.8%/6.0%）。WSL2 的 loopback 要过 Hyper-V 虚拟网卡与 virtio ——
> **瓶颈是虚拟化网络栈，不是传输实现**，于是它把要比较的那个变量整个淹掉了。
>
> **要性能结论必须在原生 Linux**（裸机或能直通网卡的机器）上量。
> 保留的证据（含"为什么不能这么比"的推导）：
> `platform-results/2026-10-27_wsl-epoll-correctness/meta.txt`（**该目录不提供任何性能结论**）。
>
> **本文件其余所有吞吐数字仍是在 Windows/NIO 上量的**，同样不能与 epoll 环境直接比较。
>
> **2026-10-27 补：WSL 上量不出 epoll 基线（实测后否掉了这条路）**
> 同参数（`--mode=pingpong --transport=udp --conns=32 --duration=10 --warmup=2 --repeat=3`）
> 在本机跑两侧：Windows/NIO **35 197 往返/秒**（p50 831~863us）、WSL2/epoll **27 161 往返/秒**（p50 1151us）。
> **这两组数不能相减**：它们量的是"Windows 原生网络栈 vs WSL2 虚拟机网络栈"，
> 不是"epoll vs NIO" —— WSL2 的 loopback 要过 Hyper-V 虚拟网卡与 virtio，
> 工具自己在开跑前就打了这句警告（`跨环境不可比`）。
> 所以：**要 epoll 基线必须原生 Linux**。
>
> **`--transport-impl=auto|nio|epoll`（2026-10-27 加）** 让对照能在**同一内核**上做：
> 用它在同一台机器上跑两遍即可。实测（WSL2，同内核、同网络栈，只换实现）：
> `nio` 26 639 往返/秒（极差 7.8%）vs `epoll` 27 511（极差 6.0%），p50 都是 1151us
> → **epoll 只高 3.3%，小于重复极差 ⇒ 在 WSL2 上没有可测差别**（瓶颈是虚拟化网络栈，
> 不是传输实现）。
> **所以这两个数字只用来证明"WSL 量不出性能"，不是性能结论** ——
> 见本节开头那条规则。完整推导见 `platform-results/2026-10-27_wsl-epoll-correctness/meta.txt`。
>
> **同一台 WSL 上 TCP 链路的两档对照（同日 14:16）** —— 保留下来是为了说明"连趋势都不可信"：
>
> | 实现 | 连接数 | 吞吐中位 | 3 次重复极差 | p50 | p99 |
> |---|---|---|---|---|---|
> | `nio` | 32 | 77 859 | 17.6% | 303us | 1 535~3 455us |
> | `epoll` | 32 | 83 613 | 9.5% | 335~351us | 1 343~1 855us |
> | `nio` | 128 | 83 558 | 9.5% | 1 343us | 4 607~6 655us |
> | `epoll` | 128 | 84 725 | **1.8%** | 1 407us | 4 351~4 607us |
>
> 1. **吞吐差异仍在噪声内**：32 连接 epoll 高 7.4%，而 nio 自己的极差就是 17.6%；128 连接只高 1.4%。
>    **不能说"epoll 更快"。**
> 2. 离散度上 epoll 看起来更稳（128 连接 1.8% vs 9.5%），**但按本节开头的规则，这个信号
>    同样不能当结论** —— 只有 3 次重复，而且在虚拟化网络栈上。
> 3. **跨传输的绝对数字不可比**：TCP 78k~85k 远高于 UDP 26k~27k，那是两种负载形状不同
>    （UDP 的 pingpong 每次往返都走认领/会话路径），不是"TCP 比 UDP 快"。
>
> **这些数字能回答的只有"代码在 epoll 下跑得通吗"**（答：通，失败 0、三轮 clean）。
> 性能问题留给原生 Linux。

#### 试过并回退的优化：把 `writeAndFlush` 拆成 `write` + 末尾 `flush`（2026-10-20，负收益）

**动机**：一个端点的所有会话共用一条 `DatagramChannel`，"推一帧给 N 个客户端"会连续产生 N 个数据报。
想用"先 `write` 全部、最后 `flush` 一次"摊薄 Netty 的写记账（这是 Netty 的常规建议）。

**做法**：`KcpSessionImpl.sendDatagram` 改 `write`；在三个"产生数据报"的任务末尾各 flush 一次
（入站 `channelRead0`、业务响应投递任务、ticker）。

**实测（`--mode=broadcast --semantics=frame --conns=100 --frame-rate=800`，单端点）**：

| 版本 | 帧/秒 | 丢帧 | p50 | p99 |
|---|---|---|---|---|
| 改前（`writeAndFlush`） | 61 009 | 0.00% | 69 631us | 3 276 799us |
| **改成 write+flush** | **37 573（−38%）** | **0.26%** | **1 572 863us** | 3 145 727us |
| 回退后复测 | 66 483 | 0.00% | 69 631us | 1 048 575us |

**为什么是负收益（这是本节最值得记的一条）**：
本结构里**每个 EventLoop 任务只带一条消息** —— 广播的 N 个收件人是 N 个独立任务
（`writeOutByteBuf` 一次投递一条），所以"攒"根本攒不到东西；
而 `write` 与 `flush` 分开会让 outbound 管线**走两遍**（`writeAndFlush` 是一次遍历）。
结果是每次发送多付一份管线成本，还把"写就绪"的时机推后 —— 队列一涨，丢帧就出现。

**真正的批量在哪里**：在"一次 tick 的 N 个收件人"层面 —— 一个任务里 write N 次、flush 一次。
`sendCmdPbResponse(cmd, msg, recipients)` 已经拿到全部收件人，所以入口是现成的，
但要新增一条"批量发送"的引擎侧路径（`AbstractTransportEngine.sendResponse` → 一个任务里写完再 flush），
属**引擎接口改动**，不在单条消息的发送函数里。**在没做那一步之前，别改 `writeAndFlush`。**

#### 第二次尝试：真的做了引擎侧合批 —— **还是更慢**（2026-10-20，已回退）

按上面那条"正确做法"真做了一遍：新增 `KcpSendBatch`（线程局部作用域），
`sendResponse` 循环期间把 N 条消息吸进批里，`close()` 时投递**一个** EventLoop 任务：
逐条 `connection.send`、每个连接 `flush`、最后 `channel.flush()` 一次（任务内 `sendDatagram` 用 `write`）。
单条消息的路径完全不变（没开批时仍是 `writeAndFlush`），TCP/UDP 走默认空实现。

**实测（同一组参数）**：

| 版本 | 端点 | 帧/秒 | 丢帧 | p50 | p99 |
|---|---|---|---|---|---|
| 基线（不合批） | 1 | 61 009 | 0.00% | 69 631us | 3 276 799us |
| **引擎侧合批** | 1 | **55 474（−9%）** | 0.05% | **1 638 399us** | 3 670 015us |
| 基线（不合批） | 2 | 80 021 | 0.00% | 639us | 180 223us |
| **引擎侧合批** | 2 | **66 249（−17%）** | 0.00% | **655 359us** | 2 883 583us |
| 回退后复测 | 1 | 64 531 | 0.00% | 69 631us | 2 883 583us |

**为什么还是负收益（这条是本节最重要的结论）**：
**入站读取与出站写入在同一条 EventLoop 上**。合批把 N 次短任务变成一个长任务，
长任务期间**读不到客户端的 ACK** → 对端（KCP）判定丢包 → 重传放大 → 队列越积越长，
p50 从 69ms 涨到 1.6s 就是这么来的。
所以在这套"一个端点一条 Channel、读写同线程"的结构里：
**短任务优于长任务；"减少任务数"不是优化方向，反而会踩到队头阻塞。**

**两次都失败说明什么**：`writeAndFlush` + 每条消息一个任务，在这个结构里**已经是对的**。
单线程上限（推送 ~61k 帧/秒、往返 ~22k）是"每消息一次 syscall + 一次 KCP 处理"的固有成本，
想突破只能**换并行结构**（多端点已验证 ×2.9）或**减少 syscall**（GSO/`recvmmsg`，仅 Linux/epoll），
而不是在单线程里做微调。

#### 补：一个数据报里实际装几段（2026-10-23 诊断，给"要不要再试合批"定前提）

两次负结果之后仍然留着一条待办「`KcpOutput` 从每段一次改成按包缓冲」。动手前先量了现状
（`com.zyd.game.engine.transport.kcp.tools.KcpDatagramPackingReport`，留底
`platform-results/2026-10-23_124639-kcp-datagram-packing/`）：

| 场景 | 消息数 | 数据报 | 分段 | 数据报/消息 | 平均段/报 |
|---|---|---|---|---|---|
| 引擎 pingpong 串行 | 200 | **400** | 400 | **2.00** | 1.00 |
| 引擎突发 50 条 | 50 | **100** | 100 | **2.00** | 1.00 |
| 裸 KCP：10 条消息一次 flush | 10 | 1 | **10** | 0.10 | 10.00 |
| 裸 KCP：收 10 报后 flush 一次 | 10 | 1 | **10** | 0.10 | 10.00 |

**结论**：现状确实是"一报一段"，但根因**不是** `KcpOutput` 按段回调（`Kcp.flush()` 本来就会攒到
`mtu`），而是**每次 flush 只有一条待发消息**；另外 `KcpInboundHandler` 在 `input` 之后**立刻 flush**，
所以请求-响应是**两个**数据报（响应 1 段 + ACK 1 段），PUSH 与 ACK 从不搭同一班车。
协议层能合并（10 段/报），但要让多条消息碰头就得跨消息攒 —— 正是上面两次负收益的做法。

**已落地的低风险变体（2026-10-23）**：入站 ACK 不再立刻 flush，搭下一次出站的班车
（业务响应或 10ms 定时器）→ **2.00 报/消息降到 1.00 报/消息**（每报 2 段：PUSH + ACK）。
吞吐测不出差异（4 连接 × 5s × 3 次重复：延后 22 242 / 立刻 21 845 往返/秒，在噪声内），
所以这条改动的价值是**线上少一个数据报 + 少一次 syscall**，不是吞吐。
退回原行为：`-Dcom.zyd.game.engine.kcp.flushAfterInput=true`。
留底 `platform-results/2026-10-23_124639-kcp-datagram-packing/ack-piggyback-comparison.tsv`；
细节见 `game-platform/engine/docs/03-config-and-transport.md` 二十二·九。

### 十一·三、丢包代理（`--loss`）：5% 丢包让串行往返崩塌 332 倍 —— 以及为什么这个模型对 UDP 不公平（2026-10-15）
**怎么跑**：`--loss=<百分比>`（**只对 `--transport=udp` 有意义**，理由见 `tools/UdpLossProxy` 的类注释：
UDP 上丢一个数据报 = 网络丢了一个包，而 TCP 上丢一段字节是**破坏字节流** —— TCP 的丢包只能在内核层
用 netem 模拟）。**出现即起代理**，所以 `--loss=0` 是"代理开销"的对照组。
代理给**每个客户端一个专属 socket**：引擎按源地址索引会话，若所有客户端都从代理的同一个端口发出，
服务端会把 N 个玩家算成**一个**会话（那时测的既不是并发也不是多玩家）。

> **代理的监听 socket 必须显式放大接收缓冲（2026-10-27 在 Linux 上实测踩到，已修）**：
> 默认缓冲在 Linux 上只够缓冲约 260 个数据报（内核按 truesize ≈768B/包计账，默认 rmem ≈212KB），
> 而单线程的转发循环每包两次 syscall —— 客户端一突发（本模块用例一次发 2000 个）就会**内核替我们丢包**。
> 危险的地方是：`measuredLossPercent()` 只统计"按策略丢的"，**内核丢的它看不见**，
> 于是报告写"丢 5%"、实际远高于 5%，而丢包率正是压测的**自变量**。
> 修法：`UdpLossProxy` 给监听 socket 设 4MB（`LISTENER_RCVBUF_BYTES`）。
> 判据：Linux 上 `UdpLossProxyTest.dropsAboutTheConfiguredShare` 从"5s 超时失败"变成"0.5s 通过"；
> 去掉那行 → 立刻退回超时失败（1:1 敏感性验证已实测）。
> **为什么 Windows 上一直没暴露**：默认缓冲的计账方式不同，同一个突发在那台机器上没触发溢出。

**实测（本机 12 核 / Windows / JDK 25 / 回环 / 心跳 / 32 连接 / 2s 预热 + 10s × 3 次重复）**：

| 场景 | 吞吐中位（往返/秒） | p50 | p90 | errors |
|---|---|---|---|---|
| 直连（§十一·二） | 45 796 | 700us | 767us | 0 |
| 经代理、丢包 **0%** | 29 551 | 927us | 1 407us | 0 |
| 经代理、丢包 **5%** | **89** | 287us | 2 175~9 727us | 384 |

留底：`platform-results/2026-10-15_*_own-engine-pingpong-udp`（`--loss` 的几轮）、
`platform-results/windows-history.tsv`（16 列，含 `transport`）。

**三条结论**：

1. **代理开销可测，且"经代理的数字"只能与 0% 档比**：0% 档 vs 直连 = 吞吐 -35%、p50 +230us、
   重复极差从 1.8% 涨到 **35.1%**（多了一跳 + 每包两次转发）。与直连档比会把"多一跳"读成"UDP 变差了"。
2. **5% 丢包让串行往返吞吐崩塌 332 倍**（89 vs 29 551）：串行往返是"发一条等一条"，
   而裸 UDP 无重传 → 每次丢包要**等满 `--timeout`（3s）**才继续。32 连接 × 10s 只够 4 轮
   （`errors=128/轮 = 32 × 4`），窗口里剩下的时间全在等超时。
3. **这是模型的失真，不是 UDP 的真实代价**（本节最重要的结论）：帧同步 / 状态同步的客户端
   **不会等响应** —— 它按帧率继续发下一帧，丢的那帧就算了。所以 5% 丢包在真实场景里的代价是
   "5% 的帧丢了"，而不是"吞吐掉 332 倍"。**用串行往返模型测 UDP，会得出与真实用途相反的数量级。**

**读法陷阱（同一批数据里就藏着）**：丢包档的 p50（287us）**低于** 0% 档（927us）——
因为超时的往返**不进 RTT 直方图**（只统计成功的），于是 p50 成了"幸存者偏差"的产物。
**看丢包场景要先看 errors 与 p90/p99，不能只看 p50。**

**下一步（由此确定）**：加"**不等响应 / 按帧广播**"的负载模型 —— 服务端按帧向全部会话广播状态、
客户端只收不请求。只有这个模型量出来的"UDP 值多少钱"才对**帧同步 / 状态同步**这个真实用途成立
（用途由用户 2026-10-15 明确：可靠操作走 TCP/WS，状态同步与帧同步走 UDP）。

### 十一·四、帧压缩接入压测主循环：三组对照、判据与三个读法陷阱（2026-12-10）

**为什么要接这一刀**：engine 侧 S1/S2/S3 都已落地（`engine/docs/07-frame-compression.md`），
但"落地"只证明了**功能**（单测与真 socket 用例覆盖）。压测端要回答的是另一个问题：
**开了压缩，这一轮的数字变成什么样、我凭什么相信它真的压了。** 只跑"两端全开、失败=0"是不够的 ——
判据可以一次都没触发，留下一份看起来完全正常的明文留底，而报告上写着"两端全开"。

**怎么跑**（三个开关互相独立，都默认关；`--payload=1024` 是为了让载荷真的超过阈值）：

| 组 | 参数 | 这一组回答什么 |
|---|---|---|
| **a 基线** | 什么都不加（`--compress-min-bytes` 默认 0、`--server-compression` 默认 false） | 与历史留底逐字节可比的那条线 |
| **b 服务端开、客户端关** | `--server-compression=true` | 灰度第一步：**行为必须零变化**（`ok` 恒 0） |
| **c 两端全开** | `--server-compression=true --compress-min-bytes=512` | 真实压缩场景：通路是否真的通（`ok` 上涨、`fail` 恒 0） |

（`--compress-min-bytes=512` 单独给是第四条对照：服务端只解压不压，用来单独量上行收益。
它与 b 组**不是**同一件事 —— b 组量的是下行，这一组量的是上行。）

**零开销约束（这条比判据更重要）**：三组用的是同一份代码，a 组能逐字节可比的前提是
**开关全关时热路径不执行任何新东西** —— 计数器不加、探针不注册、`compressIfEnabled` 在
`compressMinBodyBytes <= 0` 时原样返回同一个数组（连 `frame.length` 都不看）。
`GameServerConnectionTest#defaultKeepsUplinkByteIdenticalToLegacy` 与
`MessageCodecCompressionTest#compressionOffIsByteIdenticalToLegacy` 就是钉这一条的。

**实测（本机 12 核 / Windows / JDK 25 / 进程内引擎 / 泳道 / 8 连接 / 1s 预热 + 5s）**：

| 组 | 吞吐（往返/秒） | p50 | p99 | 上行被压 | 服务端 `onCompressedFrame` | 明文 CmdPb |
|---|---|---|---|---|---|---|
| a 基线 | **62 798** | 111us | 287us | — | — | — |
| b 服务端开 | **60 610** | 111us | 319us | 0/0（客户端没开） | **ok=0 / fail=0** | 324 982 |
| c 两端全开 | **52 224** | 132us | 367us | **278 576/278 576（100%）** | **ok=278 576 / fail=0** | **0** |

留底：`windowbench/results/2026-12-10_192721-own-engine-lane-tcp`（a）、
`…192737-…`（b）、`…192703-…`（c）；三组的整目录拷贝 + 构建日志 + 说明
归档在 `platform-results/2026-12-10_windowbench-compression-wiring/`
（`README.md` 里有三组对照的完整读法与全量构建的逐模块结果）。三组的 `meta.txt` 只有压缩参数不同，其余完全一致。

**判据（三条都要同时成立才算"通路通"）**：

1. **b 组 `ok=0`**：客户端没发过 103 → 服务端不该压任何一帧。`ok>0` 说明"响应跟随请求"失效了。
2. **c 组 `ok>0` 且 `fail=0`**：`fail` 是"压了但被判据回落"（`compressed + 5 < body` 不成立），
   它非 0 只说明这一轮响应体太小，**不是**协议错；真正的协议错表现为 `fail` 随 `ok` 一起涨。
3. **c 组明文 CmdPb 归零**：灰度期的核心指标 —— 它趋 0 才叫"客户端全升级完了"。

**三个读法陷阱（这一轮全部踩到过，都会把正确行为读成故障）**：

1. **下行 0% 不是失效**。泳道模式的响应体固定 **10 字节**（只有 `value` 字段），心跳约 30 字节，
   两者都远低于服务端 `minBodyBytes=512` → 判据本来就不该触发。结论行因此直接写出
   "本轮响应体最大 N 字节 vs 阈值 512"，并新增 `downlinkMaxBodyBytes` 计数器 ——
   没有这个数，"0%" 与"响应跟随请求坏了"在报告上长得一模一样。
   要真的测下行压缩，得让响应体超过阈值（那是 engine 的 `CmdPbEndToEndRoundTripTest` 的活）。
2. **c 组吞吐下降 17% 是压缩的代价，不是压缩的收益**。回环链路不带宽受限，所以只能看到
   "上行 1 KB 载荷在客户端 deflate + 服务端 inflate"的 CPU 开销；收益（出口字节）在回环上测不出来。
   判断"值不值"要用 `onOutboundBytes` 前后两段的比值，不是吞吐。
3. **`上行 0/0 帧（n/a）` 与 `上行 0/N 帧（0.0%）` 是两件不同的事**。前者是"客户端开关没开
   （`compressMinBodyBytes=0` 时连计数器都不加）"，后者是"开关开了但一帧都没达标"。
   结论行把这两种写成了不同措辞（`n/a` vs 带原因的 `0.0%`）—— 混在一起会让人去查一个不存在的问题。

**踩坑（已修，1:1 有用例）**：`--server-compression=true` 要让端点级 `compression` 有地方写，
TCP 模式也得显式写 `transportEngines`；那段 if 分支里原来有个**裸 `else` 补 UDP 端点**，
于是 TCP + 压缩会多出一个**同端口的 UDP 端点**，引擎启动期直接报
"transportEngines[1] 与 [0] 配了同一个端口"，压测根本没开始。
守卫：`RunOwnEngineBaselineOptionsTest#tcpServerCompressionConfigHasExactlyOneEndpoint`
（判据取"端点条数"而不是"有没有报错"——报错发生在 main 深处，断言不到）。

**1:1 敏感性验证（两次注入，2026-12-10 补做）**：上面两条"钉零开销"的用例如果本身是空转，
三组对照再漂亮也证明不了什么。做法是把守卫**故意破坏**，确认对应用例**真的变红**，再还原：

| 注入 | 改什么 | 期望变红的用例 | 实测 |
|---|---|---|---|
| 1 | `GameServerConnection` 的 `compressionMinBodyBytes` 默认值 `0` → `512` | `GameServerConnectionTest#defaultKeepsUplinkByteIdenticalToLegacy` | 红：`array lengths differed, expected.length=4105 actual.length=44` —— 4096B 载荷被压成 44B |
| 2 | `compressionYamlLines()` 去掉 `if (!serverCompression.enabled()) return List.of()`，改成恒写 | `RunOwnEngineBaselineOptionsTest#compressionSectionIsAbsentWhenServerCompressionIsOff` | 红：断言信息直接打印出本该为空的 5 行 `compression:` 段 |

两次都先 `clean` 再跑（日志里有 `Compiling 102 / 60 source files`，排除旧 class 假绿），
还原后用 SHA256 比对留底，两个文件**逐字节一致**（`GameServerConnection.java` `AC55E3F2…A5644660`、
`RunOwnEngineBaseline.java` `5CAEA44A…32160241`，全仓无注入标记残留）；还原后 `mvn -pl windowbench clean install` = **383 + 10，0 失败**。

**注入 2 只让一条用例变红，这不是漏了**：`tcpWithoutServerCompressionWritesNoTransportYaml`
仍然绿，因为它守的是"整份 `transport.yaml` 写不写"（由另一处条件决定），
不是"`compression` 段写不写"。两条用例分工不同，不是重复。

日志（与三组对照一起归档）：
`platform-results/2026-12-10_windowbench-compression-wiring/` 下的
`sensitivity-1-default-512.log`、`sensitivity-1-restored-green.log`、
`sensitivity-2-always-write.log`、`sensitivity-2-restored-green.log`。