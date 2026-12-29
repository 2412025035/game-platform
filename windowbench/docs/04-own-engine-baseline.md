# windowbench 文档：自有引擎基准（含 KCP/AEAD/广播/丢包）

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），章节号保持不变（§二·四、§十一·二·三 …）。
> **定位（2026-12-29 整理，LLM 先读）**：现行保留 §八 线格式兼容用例、§十一 intro（工具/参数/读法）与 §十一·四 帧压缩基准；原 §十一·一～§十一·三 已迁至 `archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md`。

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


> **历史实验记录（2026-10-12 ～ 2026-10-23，已归档）**：原 §十一·一～§十一·三（`--mode=lane`、UDP / broadcast / KCP、认领窗口、KCP 参数、`--in-flight`、丢包等实测与回退记录）已迁至 `archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md`（保留原章节号十一·一 / 十一·二 / 十一·三）。以下只保留 §十一·四。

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