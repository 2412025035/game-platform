# windowbench — 承载量压测与 Actor 窗口基准

本模块是**自有**的压测工具（`com.zyd.game:windowbench`）：量 Actor 窗口容量、量整服承载量，
独立于生产代码，不参与任何服务运行。

> **2026-12-10 配置形态**：Actor 运行时配置为 `<Common>` / `<Lane>` / `<Type>`；`--profile` 取
> `CRITICAL` / `NORMAL` / `BEST_EFFORT`。以 `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`
> 与 `docs/reference/user-guide.md` §3.5b 为准。
> **本模块的约定见 [`copilot-instructions.md`](copilot-instructions.md)** ——
> 测试脚本一律用 Java 写、三个模式不混、配置文件一律 XML、结果必须落盘。

要点（改代码前先知道）：

1. 依赖只走自有模块（`actor`；`engine` 仅 **test** 作用域），版本全部显式声明（见 `pom.xml` 顶部注释）；
2. **没有现成的业务适配器**：业务负载适配器不随本模块分发。内置模拟负载可以直接点名
   `--adapterClass=com.zyd.game.windowbench.load.SyntheticLoad`；要压自己的业务模块，
   先用 `GenerateAdapterSkeleton` 生成适配器，或用 `--adapterSource`；
3. **proto 产物不在 jar 里**：描述符集合与 cmd 映射由业务服工程的 `generate-sources` 产出，
   本模块按约定定位（见 `client/ProtoAssets`）—— 发行包（`-Pdist`）会把它们放进 `proto/`，
   其余场景用 `-Dwindowbench.proto.descSet` / `-Dwindowbench.proto.mapping` 指定；
4. **`module-info.java`**（模块名 `com.zyd.game.windowbench`，多一条 `requires java.compiler`
   给适配器源码就地编译用），见 `copilot-instructions.md` §九；
5. **与自有引擎的线格式兼容用例**（`client` 包：`EngineWireCompatibilityTest` ×2 +
   `EngineWebSocketRoundTripTest` ×1）把"两端跑在同一条 TCP 上"钉住；
   坑与判据见 `copilot-instructions.md` §八；
6. **自有引擎基准入口 `tools/RunOwnEngineBaseline`**：把 `com.zyd.game:engine` 在本进程内拉起来
   跑一轮心跳负载，结果落到 `platform-results/`；用法与实测数字见 `copilot-instructions.md` §十一；
7. **压测端支持 `wss`**：`client/WebSocketTransport` 提供 `Factory.withSslContext(...)` 与
   `Factory.insecureClientContext()`（只给自签证书的测试服用）。**加密默认关闭**，且
   "地址写 `wss://` 却没给上下文"（或反过来）会**直接失败**，不会静默压一条明文链路；
   `client/WebSocketTransportTlsTest` 守住三点（配置一致、首条记录是 TLS `ClientHello`、
   明文 HTTP 101 在 TLS 层被拒）；
8. **`client/MessageCodec` 支持带序号帧**（`msgType=4`，序号 4 字节），与 engine 真实编解码对过字节。

本模块做两件事：

1. 测量并给出 Actor 框架**每个 lane / 类型该配多大并发窗口**（进程内，不连服务器）；
2. **逐档位压测算出整服能承载多少玩家**，并据此调参（端到端，连游戏服，走真协议）。

> 与 `旧版压测工程`（旧的协议级压测工程）解决的是同一个大方向的问题，
> 但那是另一套难读的老代码；本模块是重新实现的，**不要把它当依赖去调用**，
> 只当参考。本模块压的对象有两类：
> - **进程内 Actor runtime 的窗口容量**（模式 1/2）：不需要启动服务器、不需要客户端，
>   也不关心网络与协议；
> - **整服端到端承载量**（模式 3）：必须连游戏服、发真 Protobuf、走真协议。

---

## 0. 三个运行模式（三个入口）

本工程有**三个互相独立**的模式。先想清楚你要哪个，再往下看。

| | **单次命令模式** | **场景编排模式** | **舰队压测模式** |
|---|---|---|---|
| 回答的问题 | 现在这个负载、这个窗口能跑多少 | 整场评估怎么做（有序、有依赖、有判定） | **整服能承载多少玩家** |
| **是否连游戏服** | 否（进程内 Actor） | 否（进程内 Actor） | **是（WebSocket/TCP 长连接）** |
| CLI 入口 | `ClasspathLauncher` **`single`** `<子命令> ...` | `ClasspathLauncher` **`scenario`** `--file=...` | `FleetMain` `--players=...` |
| 入口类 | `cli.SingleRunMain` | `cli.ScenarioMain` | `cli.FleetMain` |
| IDE 入口 | `tools.RunSingle` | `tools.RunScenario` | `tools.RunFleet` |
| 参数形态 | 命令行选项 | 场景脚本文件（XML） | 配置文件（XML）+ 命令行覆盖 |
| 典型用法 | 随手量一下、定位瓶颈 | 预热 → 阶梯 → 稳态 → 断言 → 复测 | 逐档位扫描玩家数，算出承载量 |

```bash
# 模式 1：单次命令（不连服务器）
java -cp windowbench\target\classes ^
     com.zyd.game.windowbench.ClasspathLauncher single sweep --io=10

# 模式 1 的 advise 子命令：给"每个 actor 模块该拿多少额度"出建议（不连服务器）
java -cp windowbench\target\classes ^
     com.zyd.game.windowbench.ClasspathLauncher single advise ^
     --targets=targets\example-modules.xml

# 模式 2：场景编排（不连服务器）
java -cp windowbench\target\classes ^
     com.zyd.game.windowbench.ClasspathLauncher scenario ^
     --file=windowbench\scenarios\<你的场景>.xml

# 模式 3：舰队压测（连真实游戏服；本命令需要完整依赖 classpath，IDE 里点 Run 更省事）
java -cp <完整 classpath> com.zyd.game.windowbench.cli.FleetMain ^
     --host=10.0.0.5 --port=9100 --sweep=50,200,800 --script=idle --duration=60
```

**共用的只有执行层**（`BenchExecutor` / `PlanFactory` / `Options` / `RunRecorder`），
这是有意的：各写一份会让同一份负载参数在两个入口下得出不同结果，那是最难查的一类偏差。
入口、参数风格、报告结构**各自独立**。

**为什么模式 3 与前两个刻意不共用代码**：被测对象完全不同 —— 前两个压的是进程内的
Actor 单例（生命周期 = 进程），模式 3 压的是一条条网络连接（生命周期 = 会话），
失败语义（背压拒绝 vs 超时/断连）与测量口径都不同。强行抽象只会得到一个什么都不像的中间层。

前两个测的是**模块级能力**，模式 3 测的是**端到端能力**。
模块级是必要条件、端到端是充分条件，**两者不能互相替代**：
"Actor 能跑 10000 并发"不代表"能承载 10000 个在线玩家"（还有网关、序列化、DB、网络）。

### 为什么需要一个启动器

接真实业务负载时，子进程需要几百个 classpath 条目（业务模块 + 全部传递依赖）。
`ClasspathLauncher` 把这件脏活做完，于是启动命令只需要 windowbench 自己的 classes 一个条目。
它**只用 JDK**（加上本模块里同样只用 JDK 的类）—— 因为启动器跑在"classpath 还没装配好"的时刻，
任何第三方依赖都会以 `NoClassDefFoundError` 失败（实测：给它加一个日志字段就直接崩），
所以日志由**子进程入口**初始化。

### 结果会留底

每次运行都会写一个目录（默认 `windowbench\results\<时间戳>-<命令>\`）：

| 文件 | 内容 |
|---|---|
| `meta.txt` | 时间、完整命令与参数、工作目录、核数、JVM/OS、虚拟线程并行度、**日志设施状态、控制台编码** |
| `report.txt` | 本次运行的**完整控制台输出**（含子进程输出） |
| `report.html` | **给人看的自包含报告**（Vue 渲染，中/英双语 + 明暗主题）：概览卡片、逐列注解的结果表、结论、适用前提、指标词典、跨运行趋势 |
| `results.tsv` | 每次测量一行（机器可读，便于排序、画曲线、跨次合并） |
| `steps.tsv` | 流程事件：阶段、停顿、断言通过/失败 |
| `conclusion.txt` | 结论与建议，**含适用前提与已知局限** |
| `fleet.tsv` | 舰队压测每个档位一行（仅模式 3）：玩家数、吞吐、p50/p95/p99、超时、断连、判定 |
| `capacity.tsv` | 承载量结论（仅模式 3 的 `--sweep`）：实测边界、退化起点、建议承载量 |
| `moduleAdvice.tsv` | 模块额度建议（仅 `advise`）：模块、目标QPS、理论额度、实测拐点、建议额度、负载性质、依据 |

`report.html` 是**自包含**的（样式、Vue 运行时与报告应用全部内联，无外部资源），可以直接拷给不熟悉这套指标的人看。
报告由 Vue 在浏览器里渲染（**需要启用 JavaScript**），支持**中文 / English 切换**（默认中文，右上角切换；
也可以用 `report.html?lang=en` 直接打开英文）与**浅色 / 深色主题**（默认跟随系统）。语言与主题的选择存在浏览器
`localStorage`（`windowbench.report.lang` / `windowbench.report.theme`）。
它不会自动打开浏览器（CI/无桌面环境里那只会多一层报错），路径在报告末尾一行：

```
HTML 报告     : ...\results\2026-09-18_173250-sweep\report.html
```

报告里每个指标都带注解（鼠标悬停列名可见"是什么 / 怎么读"），文末还有一节**指标词典**，
把"最容易误读的地方"逐条写出来（例如：别拿端到端延迟换算窗口、`peakRunning` 是下界）。

### 日志与报告是两条通道

| | 报告正文（`Report`） | 诊断日志（`BenchLog`） |
|---|---|---|
| 内容 | 表格、结论、用法说明 | classpath 装配、降级提示、失败原因、内部决策 |
| 格式 | 不加前缀（表格要对齐、结论能直接贴进文档） | `时间 级别 [线程] 消息` |
| 去向 | 控制台 + `report.txt` | log4j2 异步 appender（`blocking=false`）→ 控制台 |

- 日志用 **log4j2 程序化配置 + 异步 appender**：同步日志会把 I/O 时间算进被测路径，
  测出来的是"压测端写日志有多慢"。队列满时**丢弃而不是阻塞**，所以 `meta.txt` 会记下
  "日志设施 = 异步（blocking=false）"这一事实。
- 走 log4j2 API 而**不走 SLF4J**：本模块 classpath 上同时存在多个 SLF4J 绑定
  （logback / slf4j-simple / log4j-slf4j2-impl…），走门面等于"日志去哪由装配顺序决定"。
- 日志会跟随 `System.out` 的替换（`follow=true`），所以**子进程与父进程的日志都会进 `report.txt`**。
- 想临时调级别：`-Dorg.apache.logging.log4j.simplelog.StatusLogger.level=...` 之类不适用
  （配置在代码里），需要改级别请改 `BenchLog`；需要完整调用栈用 `-Dwindowbench.stacktrace=true`。
跨运行汇总（用来观察"改配置/换版本之后容量怎么变"）：

- `results\history.tsv` —— 模式 1/2 的测量累积
- `results\fleet-history.tsv` —— 模式 3 每个档位的累积
- `results\capacity-history.tsv` —— 模式 3 每次扫描的承载量结论

`history.tsv` 的列：`timestamp, command, profile, adapter, window, actors, messages, completed,
rejected, throughput, e2eP50ms, e2eP99ms, peakRunning, cpuPercent, note`。

其中 **`profile` 与 `adapter` 是必须的两列**（后补的，历史行已按当时的实测值回填）：
只看窗口/actor 数根本分不清这一行测的是**什么负载** —— 同样是窗口 512、actor 2000，
"`NORMAL` + 内置模拟负载"（只反映框架与调度能力）和"`CRITICAL` + 业务适配器"
（含业务逻辑与下游）的数字完全不是一回事。这两列由 `PlanFactory.profileName/adapterName`
统一产出，命令行与场景编排用的是同一套键名。

**两张主表刻意分开**：模式 1/2 的列是"窗口/actor 数/消息数"，模式 3 是
"玩家数/吞吐/分位延迟/超时/断连"，列含义与量纲都不同，混在一张表里两类压测会互相污染。

---

## 1. 快速开始

> **两个实际踩过的坑**（都在本节命令里体现）
>
> 1. **命令行跑的是 `target\classes`，不是源码**。改了代码不重新构建，`ClasspathLauncher`
>    fork 出来的子进程用的还是旧类 —— 症状是"我明明改了，跑出来还是老行为"
>    （实测：源码改到 09-18，`target/classes` 还是 09-17 的构建）。
>    改完源码先 `mvn -pl windowbench -am install -DskipTests`，或让 IDE 重新 build。
> 2. **编码**：所有入口类（`ClasspathLauncher` / `SingleRunMain` / `ScenarioMain` / `FleetMain`）
>    的第一件事都是 `ConsoleEncoding.apply()`，把控制台流**统一成 UTF-8**，所以<b>不必</b>自己加
>    `-Dstdout.encoding`。理由：JEP 400 只把 `file.encoding` 默认成 UTF-8，控制台流仍是平台编码
>    （中文 Windows 上是 GBK），于是会出现"子进程报告正常、启动器那几行乱码"
>    （实测复现过 `[launcher] ģʽ = single`；根因是 `stdout.encoding` 的默认值**就是**平台编码，
>    所以要显式重设，不能只看属性是否存在）。
>    **要按环境来**（例如在 GBK 的 cmd.exe 里）：`-Dwindowbench.console.encoding=GBK`。
>    留底文件**始终**是 UTF-8，不随环境变 —— 留底要能被 diff、被别的工具读。
>
> **按父目录 classpath 拼长 classpath 会以 "filename or extension is too long" 失败**：
> 一百多个条目就超 Windows 命令行上限，且报错完全不提 classpath。这就是 `ClasspathLauncher`
> 存在的理由（它自己用 `@argfile` 传参）。

```bash
# 先构建（一次即可）
cd game-platform && mvn -pl windowbench -am install -DskipTests

# 下面所有命令的前缀（编码由入口类自己统一，无需额外 -D）
#   java -cp windowbench\target\classes

# 模式1：量框架自身（模拟负载：每条消息 10ms IO）
...ClasspathLauncher single sweep --io=10

# 模式1：用真实业务模块压（适配器要自己生成，见 §5.1；本副本没有预置适配器）
...ClasspathLauncher single sweep ^
    --profile=NORMAL --adapterClass=<你的适配器全限定名> ^
    --actors=2000 --messages=200000

# 模式2：整场容量评估（预热→阶梯→模块额度→稳态→复测→背压）
...ClasspathLauncher scenario ^
    --file=windowbench\scenarios\<你的场景>.xml

# 模式3：先只校验配置（不建任何连接）—— 最省事的第一次运行
java -cp <完整 classpath> ...cli.FleetMain --dry-run

# 模式3：对着替身服务器演练（不依赖任何外部设施，自己起替身服务器）
java -cp <完整 classpath> ...tools.RunFleetAgainstStub --sweep=30,120,480 --duration=8

# 模式3：压真实游戏服，逐档位找承载边界
java -cp <完整 classpath> ...cli.FleetMain ^
    --host=10.0.0.5 --port=9100 --zone=1001 ^
    --script=idle --sweep=50,200,800 --duration=60 --stagger=5
```

> IDE 里更省事：`tools/RunSingle`、`tools/RunScenario`、`tools/RunFleet`、
> `tools/RunFleetAgainstStub` 四个入口的参数都写成了类常量，点 Run 即可。
> 模式 3 的完整 classpath 很长（1700+ 条目），**IDE 会自动拼好，命令行则要自己拼**。
>
> **也可以直接点 Run 跑 `cli/SingleRunMain`（不带参数）** —— 它等价于 `sweep` 的默认参数，
> 并且会先打印"未给参数 → 按什么默认值跑、默认窗口是哪些、去哪改"。
> 想改参数：命令行加选项，或在运行配置里填 Program arguments，或改 `tools/RunSingle` 的 `ARGS`。
> **任何入口都支持 `--help`**（列出全部选项与默认值）。
> 出错时会打印四段：异常链 / 消息 / **出错位置（指向压测端自己的那一行）** / **怎么调整**；
> 完整调用栈用 `-Dwindowbench.stacktrace=true`。

---

## 2. 单次命令模式的六个子命令

不给子命令时默认 `sweep`；**选项在首位也可以**（`--io=10` 等价于 `sweep --io=10`）。

| 命令 | 作用 |
|---|---|
| `sweep` | 扫描多个窗口，输出"窗口 - 吞吐"曲线，并给出推荐窗口（默认命令） |
| `single` | 单窗口完整指标 |
| `calibrate` | 由目标吞吐与实测服务时长反推窗口（Little's Law） |
| `moduleGate` | 固定窗口、只改模块额度：确认瓶颈是不是模块额度 |
| `discover` | 扫描 classpath，列出可压测的 Actor 模块及其公开静态方法 |
| `template` | 生成真实业务负载适配器骨架（IDE 里点运行 `tools/GenerateAdapterSkeleton` 更省事） |


### 通用选项

```
--windows=16,32,64,128,256,512   sweep 待测窗口
--window=256                     single / moduleGate / calibrate 的窗口
--profile=CRITICAL|NORMAL|BEST_EFFORT  压哪个 lane
--messages=20000                 消息总数
--actors=500                     参与的 actor 数（必须 >= 窗口，否则窗口压不满）
--io=10                          模拟 IO 毫秒（DB/Redis/RPC 往返）
--cpu=200                        每条 CPU 型消息的 CPU 微秒
--cpuPercent=20                  多少比例的消息走 CPU 路径
--modulePermit=0                 类型 cap（0 = 不声明 <Type cap>，共享 lane 窗口）
--mailbox=2048                   单 actor 邮箱容量
--classpath=<paths>              追加子进程 classpath（接真实业务时填业务模块目录）
--adapterClass=com.x.FooLoad     真实业务适配器类名
--adapterSource=/path/FooLoad.java  适配器源码（就地编译）
--targetQps=20000                calibrate 的目标吞吐
--serviceMs=11                   calibrate 的服务时长（不填则实测）
--safety=20                      calibrate 的安全余量百分比
```

---

## 3. 怎么读结果

**三类延迟必须分开看**，混在一起会得出错误的窗口结论：

| 指标 | 含义 | 用途 |
|---|---|---|
| `svcP50us` / `svcP99us` | 消息体自身耗时 | **Little's Law 的输入**：`窗口 ≈ 目标吞吐 × 服务时长` |
| `queueP99ms` | 提交 → 消息体开始 | **窗口够不够的直接证据**：窗口小时它涨，而服务时长不变 |
| `e2eP99ms` | 提交 → 完成 | 业务真正感知的延迟 |

**两个系统信号**：

- `cpu%`：接近 100 说明 CPU/carrier 已饱和，再加窗口不会涨吞吐、只会抬高 P99；
- `rejected`：> 0 说明邮箱被打满（背压已发生），容量规划时正常水位应保持 0。

- **`peakRun`**：并发执行的峰值（采样自框架的 `runningSlices`，上限就是窗口）。
  它是"窗口有没有被压满"的直接证据，但**只在带 IO 等待的负载下等于窗口**：
  纯 IO 负载下 `吞吐 ≈ 窗口 / 服务时长`，且 `peakRun == 窗口`；
  消息体只有几微秒的负载（内存型操作）下，采样抽点读不到并发，
  `peakRun` 会远小于窗口甚至为 0 —— 那只说明**该负载本身并发深度不足**，
  此时瓶颈不是窗口（要查提交路径、下游 flush 等）。要测窗口容量本身，用 `--io=10` 让消息真正阻塞。
  若 `peakRun < 窗口` 且负载确实是 IO 阻塞型，才是"窗口没被压满，这个窗口的吞吐不代表它的能力"。

---

## 4. 为什么每个窗口要 fork 一个 JVM

`ActorRuntimeConfig` 是**进程级单例**，且 `ActorRuntime` / `ActorRuntimeFactory` 是**包内可见**
（外部模块无法注入窗口）。所以"换窗口"只能换进程。

代价是每个窗口一次 JVM 启动；换来的是每个窗口都走**与生产完全相同**的路径：
读 `actor/actor_runtime.xml` → 推导窗口 → 建 runtime。

父进程为每个待测窗口生成一份**临时**配置（目标 lane 写显式 `<Lane name="..." window="N"/>`，精确到整数），
放在临时目录并置于子进程 classpath 最前 —— 因此**不会修改也不依赖**生产配置文件。

`--modulePermit` > 0 时，临时配置只为目标 actorType 额外写一条 `<Type name="..." cap="..."/>`（`moduleGate` 用它扫描类型 cap）；默认 0 不写 `<Type>`，类型共享 lane 窗口。
生产上同一 lane 的 `Σ(显式 cap) ≤ lane 窗口`，多个热点类型共用时需按预算分摊。

---

## 5. 接入真实游戏服务负载

### 5.1 生成适配器（IDE 里点运行，不敲命令）

在 IDE 里**直接运行**：

```
com.zyd.game.windowbench.tools.GenerateAdapterSkeleton
```

参数写在类里的常量区（改完点绿三角即可）。生成位置由类名决定，落在**本模块源码树**
（默认 `com.example.MyActorLoad` → `src/main/java/com/example/MyActorLoad.java`）——
于是它是正式代码：IDE 能补全、能编译、业务方法签名变化会在**编译期**报错，而不是拖到运行时。

> 想把适配器放在本模块自己的命名空间（例如 `com.zyd.game.windowbench.loads`）时，
> 记得**同时补 `package-info.java`**：`PackageDocumentationTest` 要求本模块命名空间下的每个包
> 都有包文档（生成器只写适配器那一个文件，不会替你写包文档）。

不确定该调哪个业务方法时，先看 `discover` 的输出（见 §2 `discover` 子命令）。

### 5.2 预置适配器：本副本没有

本模块不预置业务适配器。要压真实业务：用 §5.1 生成一个适配器（或 `--adapterSource=<文件>` 就地编译，不必进源码树）；
只想量框架本身：用内置模拟负载（`--io=<毫秒>` / `--cpu=<微秒>`），不需要任何业务依赖；
`--profile` 取 `CRITICAL` / `NORMAL` / `BEST_EFFORT`，只决定临时配置里哪个 lane 拿显式窗口，与是否使用内置脚本无关。

**为什么 profile 必须和业务模块一致**：业务类型在构造器里声明 `ActorLane`，而 `--profile` 只决定"临时配置里哪个 lane 拿显式窗口"。
两者不一致时窗口会被配到没人用的 lane 上，测出来的数字与目标窗口无关 ——
工具会检测这种情况并报警（`mailboxes=0` 而消息已完成）。换成自己的业务模块时，
先去模块构造里看它绑定的是哪个 lane。

### 5.3 接入别的业务模块

#### 第 1 步：看有哪些模块可以压

```bash
java -cp windowbench\target\classes ...ClasspathLauncher single discover ^
    --package=com.example.mainserver.zz
```

输出会把每个 `ActorTypeEntry` 子类的 `public static` 方法列出来（标 `->` 的是入口候选项）。

#### 第 2 步：改常量并点运行

打开 `tools/GenerateAdapterSkeleton`，把 4 个常量改成你的类名与业务调用，然后**点 Run**。
（命令行等价物：`ClasspathLauncher single template --adapterClass=... --out=...`，适合脚本化。）

#### 第 3 步：确认契约

**`submit` 返回的 future 必须在这条消息真正处理完时完成。**
返回值本身不参与计时，但完成时刻决定延迟与吞吐的准确性。

**当业务方法返回 `void` 时**：投两条到<b>同一个 actor</b>，
用第二条的 future 作完成信号（同一 actor 串行 ⇒ 第二条完成蕴含第一条完成）。

多步流程（读快照 → 写 → 回读校验）直接顺序写在 `submit` 里即可 ——
这正是本工具不做"反射调用业务方法"的原因：反射表达不了多步流程，参数错误还会拖到运行时。

#### 第 4 步：跑

```bash
... ClasspathLauncher single sweep --profile=NORMAL ^
    --adapterClass=com.example.你的适配器 --actors=2000 --messages=100000
```

> **临时适配器**可以用 `--adapterSource=<文件路径>` 直接跑（工具会就地编译，不必进源码树）。
> 区别只有一个：**进了源码树就会被编译器检查**，所以长期使用的适配器建议放源码树。

> **注意**：真实业务负载**没有服务时长指标**（业务 actor 内部无法埋点），报告里显示 `n/a`。
> 因此 `calibrate` 不会拿端到端延迟当服务时长 —— 那会把排队时间再算一遍，把窗口配大。
> 要用 `calibrate` 标定真实业务，请把业务侧自己埋点的服务时长用 `--serviceMs` 传进来。

---

## 6. 场景编排模式

用一份**场景脚本**把多步压测按顺序串起来。这是本工程的第二个运行模式，
入口是 `cli.ScenarioMain`（CLI：`ClasspathLauncher scenario`；IDE：`tools.RunScenario`）。

**为什么需要它**：单次 `sweep` 只能回答"某个负载下窗口多大"。真实评估往往是一串
有顺序、有依赖的动作 —— 用命令行一条条敲不仅容易漏，还会丢掉"这次评估是在什么前提下做的"。

### 6.1 脚本格式：XML

与框架配置（`actor_runtime.xml`）同一种格式。**为什么用 XML 而不是自定义行式语法**：

- 本项目已有 XML 解析能力（`javax.xml`），**不引入任何新依赖**（JSON/YAML 要么加库，要么自己写容错解析器）；
- XML 有**标准的结构与转义校验**：少标签、拼错属性会立刻报出位置，自定义格式只能靠自己的错误处理，容易静默曲解；
- IDE 对 XML 有结构高亮、折叠、跳转，长场景读起来清楚得多；
- 与框架配置同一套心智模型，改配置的人不用再学一套 mini 语法。

```xml
<?xml version="1.0" encoding="UTF-8"?>
<Scenario name="窗口阶梯示例" onFail="continue">

    <!-- 全局默认：所有 <run> 继承。属性名就是命令行选项名，新增选项不用改解析器 -->
    <defaults profile="NORMAL" actors="2000"
              adapterClass="com.example.MyActorLoad"/>

    <phase name="预热">
        <echo>先烧掉 JIT 与 actor 创建的一次性开销</echo>
        <run command="single" window="512" messages="100000"/>
        <expect metric="rejected" equals="0"/>
        <pause seconds="5"/>
    </phase>

    <phase name="窗口阶梯">
        <run command="sweep" windows="64,128,256,512" messages="200000"/>
        <expect metric="e2eP99ms" max="500"/>
    </phase>

    <!-- 步骤也可以直接放在 Scenario 下（不带 phase，只影响报告分组） -->
    <run command="single" window="256" messages="50000"/>
</Scenario>
```

| 节点 | 含义 |
|---|---|
| `<Scenario name onFail>` | 根节点。`onFail` 取 `continue`（默认，失败不中断）或 `abort` |
| `<defaults .../>` | 全局默认选项；不认识的属性原样透传给基准 |
| `<phase name="...">` | 阶段分组（容器，只影响报告） |
| `<run command="..." 选项="..."/>` | 执行一次基准（`sweep`/`single`/`moduleGate`/`calibrate`，大小写不敏感） |
| `<pause seconds="5"/>` | 停顿 |
| `<expect metric="..." max\|min\|equals="..."/>` | 断言上一步 `run` 的**每一行** |
| `<echo>文本</echo>` | 打印一行（报告里留记号） |

**断言的三种写法**：`max`（不得超过）、`min`（至少要达到）、`equals`（必须相等，典型是
`rejected` 必须为 0）。三者只能选一个，同时写两个会在加载期报错。
之所以不写运算符：XML 属性里的 `<` 必须转义成 `&lt;`，写成
`op="&lt;" value="500"` 又长又容易看漏。

断言可用指标：`throughput / e2eP99ms / e2eP50ms / e2eMaxMs / svcP99us / queueP99ms / rejected /
peakRunning / cpuPercent / completed / mailboxes / window`。

**写 XML 时的一个坑**（踩过）：**XML 注释里不能出现 `--`**，
所以注释里不要贴 `--file=...` 这类命令行示例（会直接报"XML 注释中不能包含 --"）。
命令示例请看 README。

> `discover` 与 `template` **不能**出现在场景里 —— 它们属于单次命令模式
> （不产生测量结果，放进场景只会制造一张空表）。

### 6.2 三个设计取舍

1. **断言按"每一行"求值**，不是只看最后一行或最大值。
   `sweep` 产生多行；只看最大值会漏掉"中间某个窗口已经劣化"这种最该发现的情况。
2. **断言失败默认不中断**（`onFail=continue`）。
   一次跑完才能看出"是只有某一步劣化，还是全程都劣化"；提前中断反而要再跑一遍才知道全貌。
   需要严格门禁时用 `onFail=abort`。
3. **失败信息必须可定位**：报出「哪个 run、哪个窗口、实际值、期望值」，
   而不是只说"断言失败"。见 `conclusion.txt` 与 `steps.tsv`。

### 6.3 退出码

| 码 | 含义 | 该怎么处理 |
|---|---|---|
| 0 | 全部执行完且断言通过 | — |
| 2 | 执行完了但**有断言失败** | 查性能或改配置（报告已写好） |
| 1 | 场景文件读不了/格式错误 | 改场景文件 |

刻意区分 2 与 1：前者是"测出来了，但不达标"，后者是"根本没测成"。

### 6.4 场景运行的留底

见第 0 节的表。场景模式额外产出 `steps.tsv`（流程事件）与断言明细。
`results.tsv` 与 `steps.tsv` **刻意分开**：前者每行都是"一次测量的数字"（能直接排序/画图），
后者是流程事件；混在一起会让数字表没法直接用。

整个场景（多步、多次 `run`）的**汇总报告**是同一个目录下的 `report.html`：
逐档位结果表按"备注"列区分是哪一步产生的，断言失败明细在 `steps.tsv` 与 `conclusion.txt` 里。

### 6.5 现成的场景

| 文件 | 用途 |
|---|---|
| `scenarios/_selfcheck-assert-fail.xml` | 断言失败路径自检（故意必败，验证"失败不中断 + 退出码 2 + 报告留痕"） |

---

## 7. 舰队压测模式：算出整服能承载多少玩家

前两个模式压的是**进程内的 Actor 框架**，回答"这个模块需要多大窗口"。
这一节回答另一个问题：**整服能承载多少玩家**。它必须跟游戏服通信 ——
建 TCP 长连接、发 Protobuf 业务消息、等响应，和生产客户端走同一套协议。

### 7.1 它怎么工作

```
┌─ 舰队（PlayerFleet）────────────────────────────────────────────┐
│  虚拟玩家 1 ──┐                                                  │
│  虚拟玩家 2 ──┤  每个玩家 = 1 条长连接 + 1 个账号 + 1 个虚拟线程    │
│  ...          │  错峰登录 → 反复跑脚本 → 采集 RTT/成功率          │
│  虚拟玩家 N ──┘                                                  │
└────────┬────────────────────────────────────────────────────────┘
         │ Transport（可替换：websocket / 以后可能是 tcp、udp）
         │ MessageCodec（长度前缀 + msgType + cmd，与载体无关）
         │ PbCodec（Protobuf，cmd ↔ 消息类名从 proto_mapping.xml 查）
         ▼
     游戏服
```

三层刻意解耦，所以**换连接协议只改一行**（`fleet.xml` 的 `transport`），
虚拟玩家、脚本、指标、报告全都不用动。

### 7.2 Protobuf，不是 JSON

业务载荷是 **Protobuf**，权威依据是 `proto_mapping.xml`（由 `protobuf-mapping`
插件从 `.proto` 直接生成）：

```xml
<File file="user/user_messages.proto" package="app.cs.user">
  <req  cmd="0_0" message="TestLoginRequest"  />   <!-- 登录：只要 account -->
  <resp cmd="0_0" message="TestLoginResponse" />   <!-- resultConst=1 表示成功 -->
</File>
```

所以 `PbCodec` 是**按 cmd 查出类名再动态建消息**，字段名用 `.proto` 里的原名。
好处是协议改了压测端自动跟着改；压测脚本可以按 cmd 字符串任意取消息，
不必为每条消息写 Java 类（描述符集合覆盖全部 223 个 proto 文件）。

**不要**从 `SimpleWebSocketClient.write4Xt(..., String jsonStr)` 的签名去推断协议是 JSON ——
那条是 `旧引擎 jar（2.1.2）` 里**旧代 JSON 协议**，与生产用的
`旧引擎 API jar（2.2.83）` + `protobuf3-wrapper` 那条线无关。

### 7.3 内置脚本

`--list-scripts` 会列出当前注册的全部脚本（含业务协议脚本与 XML 场景脚本）。
本模块自带的通用脚本是 `idle`（纯连接承载量：只登录挂着，不跑业务）；
业务脚本按运行环境由使用方选择，本模块的引擎、指标与报告不依赖任何具体业务脚本。

`idle` 的业务吞吐为 0 是**预期**（`request数=0` 就是"连接承载量"的证据）。

脚本用 **Java 写**（`fleet/PlayerScript`）：业务参数常要从上一条响应里推出来，
用配置描述会变成一门自制小语言，既不能调试也不能补全。
**顺序编排用 XML，单个玩家的行为用 Java。**

```java
// 加脚本：实现 PlayerScript，用 Scripts.register(...) 注册即可，不用改本模块别的代码
player.exchangeExpect("<cmd>", null, "resultConst", 1);
```

### 7.4 怎么用

**先在 IDE 里点 `tools/RunFleet`** —— 参数写在类常量里，不用记命令行。
最省事的第一次运行：把 `ARGS` 设成 `{"--dry-run"}`，它会打印"要压什么"但不建任何连接。

**先查清压哪个服**（一条命令，省掉最容易错的三个数字）：

```bash
# 列出 resource 库里全部 zone，标出哪个挂在本机、在线上限是多少
java -cp <完整 classpath> ...cli.FleetMain --list-zones
```

```
本进程地址  : 127.0.0.1:60201（来自配置的 Host + TCPSeverPort）
压测目标    : 127.0.0.1:60201（与本进程地址相同）
ZoneId   Name             外显编号   启用    在线上限   挂载地址
18       zone-a           18      是      1000    127.0.0.1:60201   ← 本次目标（本机）
19       zone-b           19      是      1000    127.0.0.1:60201   ← 本次目标（本机）
```

命令行（`FleetMain`）：

```
--config=<file>      配置文件（默认 classpath 上的 windowbench/fleet.xml）
--host= --port= --path=     覆盖目标地址（写 auto 则读 msWorkspaceConfig.xml）
--players=<n>        虚拟玩家数
--script=<name>      玩家脚本（见 --list-scripts）
--duration=<sec>     稳态时长
--iterations=<n>     每玩家轮数（>0 时优先于时长，跑满就收工）
--stagger=<ms>       登录错峰间隔（0 = 登录风暴模式）
--think=<ms>         脚本轮之间的间隔
--threads=<n>        平台线程数（0 = 虚拟线程，推荐）
--zone=<id>         服编号（写 auto 则查 resource 库解析）
--account=<prefix>  账号前缀
--results=<dir>      结果留底目录
--list-scripts       列出可用脚本
--list-zones         列出 resource 库里全部 zone，标出本机与在线上限
--dry-run            只校验配置并打印计划
--sweep=30,120,480   逐档位扫描玩家数，自动给出实测承载边界与建议承载量
```

### 7.4.1 不要再手工抄 host / port / zoneId

`fleet.xml` 的默认值刻意全是 `auto`：`host` / `port` 从
业务服的 `src/main/config/msWorkspaceConfig.xml` 的 `Host` + `TCPSeverPort` 读，
`zoneId` 用该 `host:port` 反查 resource 库的 `ZoneConfig.HostPort4MainServer`。

**为什么必须这么做**：`zoneId` 不能猜。猜错的表现是"连上了、握手成功、然后登录被业务拒绝" ——
和"服务端扛不住"看起来一模一样。这不是假想，是实测过的：

| | 第一版（`zoneId="1001"`） | 改成 `auto` 之后 |
|---|---|---|
| 目标 | `ws://127.0.0.1:60201/ws` | `ws://127.0.0.1:60201/ws` |
| 登录成功/失败 | **0 / 4** | 20 / 0 |
| 峰值在线 | 0 / 2 | 20 / 20 |
| 判定 | DEGRADED | clean |

本机 `127.0.0.1:60201` 上挂的是 zone **18（zone-a）/ 19（zone-b）**，
`1001` 不存在于这张表里。同一个 `host:port` 挂多个 zone 时 `auto` 取 `ZoneId` 最小的那个，
要压另一个用 `--zone=<id>`。

**显式值永远优先**，所以连替身服务器（端口随机）与连远程服不受影响 ——
`tools/RunFleetAgainstStub` 就是显式传 `--host/--port/--zone`。

**代价**：`auto` 需要能连上 resource 库（本机是 `<db-host>:3306/resource`）
并读到 `msWorkspaceConfig.xml`，用 `-Dwindowbench.workspace.config=<文件>` 可指定另一份。
读不到会明确报错并给出 `--host/--port/--zone` 的绕行办法，不会静默猜一个值。

**逐个档位扫描是标准做法**（`--sweep`）：

```bash
java -cp <完整 classpath> com.zyd.game.windowbench.cli.FleetMain ^
     --host=10.0.0.5 --port=9100 --zone=1001 ^
     --script=idle --sweep=50,200,800 --duration=60 --stagger=5
```

### 7.5 承载量怎么判定

**主判据是"是否干净"**，不是吞吐拐点。但"干净"分两层，缺一条都不算：

| 层 | 内容 | 不满足时该做什么 |
|---|---|---|
| **容量层** | 无超时 + 无断连 + 无协议错 + 无登录失败 + 无玩家掉队 | 调窗口 / 调配置 / 加机器（或把玩家数往下收） |
| **前提层** | 峰值在线 = 配置的玩家数 + 跑满稳态时长 + 无玩家中途退出 | **不是容量问题**：对齐脚本与业务前提（业务是否在本服开放、账号是否可用） |

- **实测边界** = 最大的干净档位；
- **退化起点** = 最小的不干净档位；
- **建议承载量** = 实测边界 × **0.7**。

为什么不用吞吐拐点：它取决于数据量、连接分布、GC 时机，同档位跑两次能差 20%；
而"有没有超时/掉线"是二值的、可复现的，且直接对应玩家能不能玩 ——
承不住时玩家体验是"点不动"，不是"慢一点"。吞吐与分位延迟用来解释"为什么"。

**为什么把前提层也纳入"干净"**（这一条是踩出来的）：脚本第一条请求被业务拒绝后
玩家线程直接退出，实测出现过这样一份报告 ——

```
实际耗时      : 1.643 s（配置 5s）
峰值在线      : 5 / 5
失败原因（去重，最多 1 条）:
  - 业务返回非成功码: cmd=<cmd>, resultConst=<code>
判定：不干净：超时 0、断连 0、协议错 0、登录失败 0；峰值在线 5/5、实际耗时 1.6s（配置 5s）、中途退出 5 个玩家
      → 但退化里含前提问题（峰值在线不足 / 时长没跑满 / 玩家中途退出）：
        这不是容量问题，先对齐脚本与业务前提再重测
```

按旧的判据（只看超时/断连/协议错）这份报告会被判成"干净 → 这个玩家数承载得住"，
而它其实什么都没测出来（脚本前提或服务端配置未满足，见 §7.7）。
两类原因必须分开写：都叫"不干净"的话，人会在窗口和配置上调半天，
而真正要改的是脚本或业务前提。

逐档扫描时，前提类退化会**立刻停止加档**（加玩家永远不会改善它），
容量类退化则至少再测一档（只有一个点看不出趋势）。

扫描结束后 `CapacityReport` 会打印一张对比表和一句话结论，例如：

```
玩家数      峰值在线         吞吐/s       单玩家/s     p50ms    p95ms    p99ms    超时      断连      判定
30       30           113749.7   3791.66   0.228    0.415    0.831    0       0       clean
120      120          105046.2   875.38    1.023    1.919    3.199    0       0       clean
480      480          92237.6    192.16    4.863    6.911    8.703    0       0       clean

实测边界（最大的干净档位）  : 480 个玩家
退化起点（最小的不干净档位）: 无（全部档位都干净）
建议承载量（边界 × 70%）    : 336 个玩家
```

判定列除了 `clean` / `DEGRADED`，还会出现 `DEGRADED(前提)` —— 那是脚本或业务前提的问题。
一个干净档位都没有时，"建议承载量"会直接写"无（没有干净档位，先解决结论里列出的问题）"，
不会给一个会被误用的 0。

注意"单玩家/s"这一列：它从 3791 掉到 192，说明**单玩家体验已经在退化**，
但还没有出现超时/掉线 —— 这正是"承载边界还没到，但性能已经在下坡"的信号。
继续加档位，找到真正出现超时的那一档。

### 7.6 没有真实游戏服也能跑（演练）

`tools/RunFleetAgainstStub` **自己把替身服务器起起来**，不依赖任何外部设施：

```bash
java -cp <classpath> ...tools.RunFleetAgainstStub --sweep=30,120,480 --script=idle --duration=8
```

它是**真的 WebSocket 服务端 + 真的协议帧 + 真的 Protobuf**，只是业务应答由用例指定。
它验证协议、编解码、连接层状态机、舰队编排、指标与报告 —— 除了"真实业务耗时"以外的每一层。

⚠ 替身服务器回一条只要几百微秒，所以它跑出来的吞吐**不代表真实承载量**。
它的价值是让"协议对不对、脚本通不通"和"服务器扛不扛得住"这两个完全不同的问题分开排查。

### 7.7 留底

舰队压测走同一套 `RunRecorder`，额外产出：

| 文件 | 内容 |
|---|---|
| `fleet.tsv` | 每个档位一行：玩家数、吞吐、p50/p95/p99、登录 p95、请求数、超时、断连、判定 |
| `capacity.tsv` | 本次扫描的承载量结论：实测边界、退化起点、建议承载量 |
| `report.txt` | 完整输出，含**去重后的失败原因**（见下） |
| `report.html` | 汇总报告：概览卡片（判定/峰值在线/吞吐/P99）+ 两张表（逐列注解）+ 每档详细结果 + 结论 + 前提 + 词典 + 跨运行趋势 |
| `conclusion.txt` | 一句话结论 + 下一步动作 + **适用前提与已知局限** |

失败原因那段是"报告能不能自助排查"的分界线。只有"失败 N 次"没有原因，报告就退化成
"不干净，请自查"。所以失败在发生的那一层就会被记一条去重样本（上限 20 条）：

```
── 其它失败 ──
其它失败      : 0
重连次数      : 0
失败原因（去重，最多 1 条）:
  - 业务返回非成功码: cmd=<cmd>, resultConst=<code>
```

记录时**刻意去掉账号**：账号每轮、每个玩家都不同，带上它去重等于不去重 ——
20 条样本会被 20 个只差账号的同一句话占满，而真正要看的
"哪个 cmd + 哪个返回码"反而被挤没了。

跨运行汇总：`platform-results/fleet-history.tsv`（逐档位）与 `platform-results/capacity-history.tsv`（逐次扫描）。
用来观察"改了配置 / 换了版本之后承载力怎么变"。

`fleet-history.tsv` 最后一列"判定"有**三种**取值，别把它们当成同一个意思：

| 取值 | 含义 | 下一步 |
|---|---|---|
| `clean` | 前提与容量两层都满足 | 可以用来谈承载量 |
| `DEGRADED` | 有服务端承不住的证据（超时/断连/协议错/登录失败/掉队） | 调窗口 / 调配置 / 加机器 |
| `DEGRADED(前提)` | 这一轮根本没按配置跑起来（峰值在线不足 / 时长没跑满 / 玩家中途退出） | 先对齐脚本与业务前提，按容量调参解决不了 |

分开写是因为趋势表的用途是"判断要不要调参"：一行只写 `DEGRADED`，
下一个看表的人会去调窗口，而真正要改的是脚本或业务前提。

⚠ 已知局限：`fleet-history.tsv` 的"时长s"记的是**配置时长**，不是实际耗时。
按时长跑却被前提问题提前带走的轮次（例如实际 1.8s / 配置 6s）在表里看不出来，
要看 `conclusion.txt` 或 `steps.tsv` 里的"退化原因"。判定列会写成 `DEGRADED(前提)` 提示这一点。

---

## 8. 用测出来的窗口改配置

1. `sweep` / `calibrate` 给出推荐窗口；按 `windowFactor = ceil(窗口 / 核数)` 换算（命令会打印换算结果）。
2. **当前配置形态（2026-12-10 起）**：`actor/actor_runtime.xml` 只剩 `<Common>` / `<Lane>` / `<Type>`：
   - `<Common readyQueueCapacity="..."/>`（`actor-pool` 另支持 `sharedWorkerPoolSize` / `sharedWorkerQueueCapacity`）；
   - `<Lane name="NORMAL" windowFactor="32"/>`：`window` 与 `windowFactor` 恰好写一个，没有隐藏 32 倍下界；
   - 只给实测热点声明 `<Type name="..." cap="..."/>`，同一 lane 上 `Σ(显式 cap) ≤ 该 lane 窗口`；
   - 未知节点或属性（例如旧配置里的按模块额度字段）会在启动期直接失败，不会静默忽略。
   完整白名单、默认值与校验见 `docs/reference/user-guide.md` §3.5b 与 `actor-virtual` 的 `actor-key-rules.md`。
3. **观测与判据**：用 `-Dcom.zyd.game.actor.observe=true` 开启观测；按 `<Type>` 上报的 `denied`（本周期被 cap 挡回次数）判断 cap 是否偏小，`peak` / `denied` 在观测关闭时恒为 0（不代表没压力）。上报周期可用 `-Dcom.zyd.game.actor.modulePermitReportMillis=<毫秒>` 调整。
4. **`advise` 批量评估**：输入清单见 `windowbench/targets/example-modules.xml`（工具按历史习惯把被测 actorType 称为“模块”，输入 XML 仍写 `<Module>`）；输出可直接粘贴进 `actor_runtime.xml` 的 `<Type name="..." cap="..."/>` 片段，写的是分配后额度。它只做单模块独立实测，未计入模块间窗口挤占，“建议额度之和 ≤ 目标窗口”仍需人工满足。
5. **改配置前确认前提**：下游连接池能承接同等在途请求；不要把 `maxMessagesPerSchedule` 跟着放大；CPU / 下游瓶颈先量再决定。窗口、cap 与 `peak` / `denied` 的完整读法见 `windowbench/copilot-instructions.md` → `windowbench/docs/02-fleet-load.md`（现行 lane / `<Type cap>` 模型）与 `actor-virtual` 的 `actor-key-rules.md`。


---

## 9. 代码结构

### 9.1 通用（三个模式共用）

| 文件 | 职责 |
|---|---|
| `ClasspathLauncher` | **通用启动器**：装配业务 classpath，按模式启动 `cli.SingleRunMain` / `cli.ScenarioMain`（只用 JDK，不能用日志设施） |
| `ClasspathAssembler` | classpath 装配（模块产物 + 必需 jar 清单 + 仓库扫描，含遮蔽/损坏 jar 排除） |
| `RunRecorder` | 结果留底：双写 stdout、写 meta/report/results.tsv/steps.tsv/conclusion、`recordRow` 写通用表、收尾生成 `report.html` |
| `Report` | **报告正文的唯一出口**（表格/结论/用法说明 → 控制台 + `report.txt`） |
| `BenchLog` | **诊断日志的唯一出口**（log4j2 异步 appender，`follow=true` 跟随 stdout 替换） |
| `HtmlReport` | 生成自包含 `report.html`（概览卡片 + 逐列注解表 + 结论 + 前提 + 词典 + 跨运行趋势） |
| `MetricGlossary` | 指标的"是什么 / 怎么读 / 易误读"单一来源（列注解与词典章节都取自它） |
| `ModuleAdvisor` | 由逐额度实测推出每个模块的建议额度（拐点 + Little's Law 取大者），并生成可粘贴的 `<Type cap>` 片段 |
| `ModuleTargets` | `advise` 的模块清单（XML）：模块名、目标 λ、驱动适配器、扫描档位 |
| `ConsoleEncoding` | 控制台流统一 UTF-8（JEP 400 只管 `file.encoding`，控制台流仍是平台编码） |
| `CliFailure` | 命令行失败的四段式报错（异常链/信息/定位/怎么调整） |
| `Options` | 参数解析与取值工具 |

### 9.2 单次命令模式 / 场景编排模式（进程内，不连服务器）

| 文件 | 职责 |
|---|---|
| `cli.SingleRunMain` | **单次命令模式入口**：解析参数、分发命令、生成结论 |
| `cli.ScenarioMain` | **场景编排模式入口**：读场景脚本、按顺序执行、汇总断言 |
| `tools/RunSingle` | **IDE 入口（单次模式）**：参数写成常量，点 Run 即可 |
| `tools/RunScenario` | **IDE 入口（编排模式）**：场景文件路径写成常量，点 Run 即可 |
| `tools/GenerateAdapterSkeleton` | **IDE 入口（生成适配器）**：参数写成常量，点 Run 即可 |
| `AdapterSkeleton` | 适配器骨架模板（唯一的一份定义，被生成器与 CLI 共用） |
| `scenario/Scenario` | 场景模型与 XML 解析（`javax.xml`，禁 DOCTYPE 防 XXE） |
| `scenario/ScenarioRunner` | 按顺序执行步骤、断言、汇总留底 |
| `BenchExecutor` | **跑一个窗口**（fork 子进程、解析结果） |
| `PlanFactory` | 从选项表构造 `BenchPlan`（两个模式共用同一套默认值） |
| `BenchRunner` | 子进程：在一个固定窗口下灌负载、采样 CPU 与并发执行数、输出结果协议行 |
| `BenchPlan` | 不可变运行参数；父子进程参数传递与序列化 |
| `BenchResult` | 结果 + 分位数 + 表格/摘要渲染 + 结论（平台期/瓶颈/压错档位）诊断 |
| `BenchDriverEntry` | 基准自己的 `ActorTypeEntry`（走与业务相同的公开提交路径） |
| `load/LoadSource` | 负载 SPI（模拟负载 / 真实业务适配器） |
| `load/SyntheticLoad` | 内置模拟负载（IO + CPU 混合） |
| `load/AdapterLoader` | 适配器加载（`--adapterClass` 直接实例化；`--adapterSource` 就地编译） |
| `discovery/ModuleScanner` | 扫描 classpath 列出可压测的 Actor 模块 |
| `ModuleLocator` | 定位本模块目录（按源码标记认，不按目录名）—— IDE 入口、场景工具、启动器、用例共用 |
| `loads/required-jars.txt` | 必需 jar 清单（数据文件，换版本只改它；**注意它在模块根的 `loads/` 下**，不在这个包路径里） |

> 本模块不随带业务适配器；要接业务负载，用
> `tools/GenerateAdapterSkeleton` 生成一个适配器，或 `--adapterSource` 就地编译。

每个包**都有 `package-info.java`**（职责 / 依赖方向 / 并发约定 / 边界），
由 `PackageDocumentationTest` 守着；包与包之间的依赖方向以那些文档为准，
本节的表只回答「某个类放在哪」。

### 9.3 舰队压测模式（端到端，连游戏服）

| 文件 | 职责 |
|---|---|
| `cli.FleetMain` | **舰队压测入口**：解析参数、逐档位扫描、渲染承载量结论、留底 |
| `tools/RunFleet` | **IDE 入口（舰队）**：参数写成常量，点 Run 即可 |
| `tools/RunFleetAgainstStub` | **IDE 入口（替身服务器演练）**：自己起替身服务器，不依赖任何外部设施 |
| `client/Transport` | **载体接口**（可替换）：只认 `byte[]`，不认识任何协议细节 |
| `client/TransportFactory` | 载体工厂 SPI：持有跨连接共享的资源（事件循环组） |
| `client/TransportSelector` | 按名字选载体（`websocket` / …）；换协议的唯一落点 |
| `client/WebSocketTransport` | Netty WebSocket V13 载体（**共享事件循环组**，二进制帧只搬字节） |
| `client/LoopbackTransport` | 内存回环载体：让上层状态机脱离网络可测（可强制半包/断连） |
| `client/MessageCodec` | **消息层**：帧编解码 + 流式拆包（粘包/半包），与载体无关 |
| `client/PbCodec` | **业务编码层**：cmd ↔ Protobuf 类名、消息 ↔ 字节 |
| `client/ProtoAssets` | 定位 proto 产物（`.ds` 描述符集合 / `proto_mapping.xml`） |
| `client/GameServerConnection` | 载体 + 消息层 + 请求响应关联 + 超时 + 断连失败；`open(factory)` 免接线顺序出错 |
| `client/StubGameServer`（test） | 替身游戏服：真 WebSocket + 真协议 + 真 Protobuf，业务应答可编程 |
| `fleet/FleetConfig` | 舰队配置（XML）+ 覆盖入口 + 开跑前的校验 |
| `fleet/PlayerScript` / `fleet/Scripts` | 玩家脚本 SPI 与内置脚本注册表（`--list-scripts` 查看） |
| `fleet/VirtualPlayer` | 一个虚拟玩家：连接 + 登录 + 业务请求 + 采点 |
| `fleet/PlayerFleet` | 舰队编排：错峰登录、虚拟线程、重连、停止条件、指标合并 |
| `fleet/FleetMetrics` | 共享计数（`LongAdder`，不加锁）+ 失败分类 |
| `fleet/LatencyHistogram` | 定长桶延迟直方图（内存固定，相对误差 ≤ 6.25%） |
| `fleet/FleetRun` | 单轮结果：报告渲染 + 历史表行 + `isClean()` 判定 |
| `fleet/CapacityReport` | 逐档位结果 → 承载量结论（实测边界 / 退化起点 / 建议承载量） |
| `src/main/resources/windowbench/fleet.xml` | 舰队配置（目标地址、玩家数、脚本、错峰、重试）；打进 jar，按 classpath 资源读 |


> 本模块**没有任何 shell 脚本**：启动、classpath 装配、结果留底、骨架生成全部是 Java。
> 原因见仓库约定 —— shell 的编码/转义极易出错（`.ps1` 缺 BOM 时中文会撑破字符串字面量、
> `.cmd` 重写文件会把中文变乱码），且无法单测。

### 依赖说明

依赖清单与每条依赖的**理由**都在 `pom.xml` 里（那里是唯一权威）：被测量的对象是
`actor-virtual`（底层 Actor 框架，不是 engine），协议层是自有的 `com.zyd.game:proto`，
`engine` 只在 **test** 作用域出现（线格式兼容用例）。这里不再重复一份会漂移的清单。

两条容易误会的边界：

- **主代码零 engine 依赖**：`client` 包不碰传输、会话与配置，才能脱离网络单测。
  写成主作用域等于把 engine 的整条栈绑进压测工具。
- **协议层是自有的 `protobuf-support`**（2026-10-26 起，原名 `proto`，2026-10-27 改名）：原来用的 `protobuf3-wrapper` + `message-api`
  没有声明许可证、且来自私有仓库，已删除；它们会传递引入 GPL-2.0 的 mysql 驱动，
  对会被分发的发行包是硬阻断。

构建（依赖会自动按 reactor 顺序装好）：

```bash
cd game-platform && mvn -pl windowbench -am install -DskipTests
```

**模式 3 的额外前提**：PB 描述符集合与 cmd 映射由协议层提供，**不在本模块的 jar 里**，
只能按路径找。`ProtoAssets` 的定位顺序是：① `-D` 覆盖 → ② 发行包内的 `proto/` →
③ 从当前工作目录逐级向上找描述符目录；找不到会明确报错（而不是让后面每个 cmd 都查不到类名）。
要指向另一份协议时用 `-Dwindowbench.proto.descSet=<目录> -Dwindowbench.proto.mapping=<文件>` 覆盖
（属性名里的 `windowbench.` 前缀是**冻结的运行时契约**，不要因为模块改名就跟着改）。

---

## 10. 打成发行包，拷到别的机器（含 Linux）

> **当前状态（2026-12-01）：发行包由 `-Pdist` 显式开启**，默认构建不产出
> （理由：发行包要把协议描述符集合一起打包，而它们由外部业务服工程的 generate-sources 产出；
> 默认绑定会让「只有 game-platform/ 的干净检出」一打包就在最后一步失败）。
> 2026-12-01 已在 WSL（真实 Linux 内核）上验证过：解压后脚本可执行、proto 按发行根定位成功、
> `fleet --dry-run` 正常；证据 `platform-results/2026-12-01_t08-wsl-correctness-and-dist/`。

这个工具不只在 IDE 里用。`mvn -Pdist package` 会产出一个自包含的发行包，
解压后直接跑，**不需要仓库、不需要 Maven、不需要 IDE**。

### 10.1 构建

```bash
mvn -pl windowbench -Pdist -DskipTests package
```

proto 产物默认取仓库内的业务服参考工程
（`../../server/pjc5-mainserver/target/generated-sources/{proto_desc_set,proto_mapping}`）；
别的检出用 `-DprotoDescSetDirectory=<目录> -DprotoMappingDirectory=<目录>` 覆盖。

产物在 `windowbench/target/`：

| 文件 | 用途 |
|---|---|
| `windowbench-1.0.0-dist/` | 目录形式，本机直接跑 |
| `windowbench-1.0.0-dist.tar.gz` | **Linux 首选** —— 保留 `.sh` 的可执行位（实测 `-rwxr-xr-x`） |
| `windowbench-1.0.0-dist.zip` | Windows 上解压方便 |

`-DskipTests` 只是跳过**执行**用例；测试仍然会**编译**。要连编译都跳过用
`-Dmaven.test.skip=true`。

**`.sh` 必须是 LF**：CRLF 会让 shebang 变成 `#!/bin/bash\r`，Linux 上直接报
`bad interpreter: No such file or directory`（2026-12-01 在 WSL 实测踩到）。
`game-platform/.gitattributes` 钉了 `*.sh text eol=lf`，
`AssemblyDescriptorTest.linuxLaunchScriptUsesLfLineEndings` 在构建期检查磁盘字节。

### 10.2 包里有什么

```
windowbench/
  bin/                     本模块自己的 class
  lib/                     全部依赖 jar（含 业务服工程，业务适配器需要它）
  proto/proto_desc_set/    PB 描述符集合（.ds）—— 从业务服工程的构建产物里取的
  proto/proto_mapping/     cmd 映射 XML
  scenarios/  targets/     现成的编排与清单 XML
  config/                  使用者自备的 msWorkspaceConfig.xml（见 10.4）
  windowbench.sh / .bat    启动脚本
```

**proto 产物必须随包发出**：它们由 mainserver 的 `generate-sources` 生成、不在任何 jar 里，
到了没有仓库的机器上就再也找不到。所以 `DistributionLayout` 会**按本类所在位置反推发行根**
（`bin/` 或 `lib/` 的父目录），再找 `<发行根>/proto/...` —— 于是**不用加任何 `-D` 参数**，
从任意工作目录启动都能找到。

**许可证文件也要随包发出**：`LICENSE` + `NOTICE` + `COMMERCIAL-LICENSE.md` + `THIRD-PARTY-LICENSES.md`
+ `LGPL-2.1.txt` + `THIRD-PARTY-SOURCES.md` + `third-party-sources/mariadb-java-client-3.5.11-sources.jar`
（AGPL-3.0 要求接收方拿到许可证副本；MIT 要求保留 KCP 的版权声明；MariaDB 驱动的 LGPL-2.1-or-later
要求附许可全文、对应源码与替换说明）。
本工程自身的许可是 **AGPL-3.0 + 商业授权（双许可）**，判据与四条硬约束见 `game-platform/README.md` 的「许可」一节，
什么时候要付费见 `game-platform/COMMERCIAL-LICENSE.md`。
注意 `lib/` 里**不会有** MySQL 驱动 —— 它由使用者自备（见 10.4）。

### 10.3 在 Linux 上跑

```bash
tar xzf windowbench-1.0.0-dist.tar.gz
cd windowbench

# 只校验配置、不建连接（第一次务必先跑这个）
./windowbench.sh fleet --dry-run

# 连真实服压测
./windowbench.sh fleet --script=idle --players=10 --duration=20 \
    --host=10.0.0.5 --port=9100 --zone=1

# 只量 Actor 窗口（进程内，不连服务器）
./windowbench.sh single sweep --io=10
```

脚本只做三件事：定位发行根 → 拼 `-cp "bin:lib/*"` → 把参数原样转给入口类。
**参数解析与默认值全在 Java 里**（有用法说明、有单测），脚本里不重复一份 ——
两边各写一份必然漂移。

不想用脚本也行，脚本拼出来的就是：

```bash
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "bin:lib/*" \
     com.zyd.game.windowbench.cli.FleetMain --dry-run
```

（`single` / `scenario` 换对应的入口类：`cli.SingleRunMain` / `cli.ScenarioMain`。）

### 10.4 `--zone=auto` 需要你自备 `config/msWorkspaceConfig.xml`

发行包里**故意不预置**这份文件 —— 它带数据库连接（`Resource_User` / `Resource_Password`，
密码是密文但解密方式就在同一个仓库里）。把它打进包等于让每个拿到包的人都拿到这套凭据。

需要 `--zone=auto` 时自己拷一份进去：

```bash
scp <服务器>:<服务器根>/<业务服模块>/src/main/config/msWorkspaceConfig.xml ./config/
```

定位顺序：① `-Dwindowbench.workspace.config=<文件>` → ② `<发行根>/config/msWorkspaceConfig.xml`
→ ③ 从当前工作目录逐级向上找任一模块下的 `src/main/config/msWorkspaceConfig.xml`。

**不拷也能跑**：`--host` / `--port` / `--zone` 直接给值时完全不读它。

**密文口令需要你提供解密密钥（2026-10-27 起）**：配置里 `Resource_CipherPwd=true` 时，
`Resource_Password` 是 DES 密文，而本工具**不再内置密钥**（那把密钥属于目标系统，
留在源码里等于把对方的密钥和产品名一起分发）。用
`-Dwindowbench.workspace.cipherKey=<密钥>` 传进来，否则 `--zone=auto` 会明确报错：

```
配置里的库口令是密文（Resource_CipherPwd=true），但本工具没有内置解密密钥 ——
请用 -Dwindowbench.workspace.cipherKey=<密钥> 提供；不提供就只能改用明文口令（Resource_CipherPwd=false）
```

不想传密钥就把那行改成明文：`<Resource_CipherPwd>false</Resource_CipherPwd>` + 明文口令。
（`fleet/WorkspacePasswordCipherTest` 用固定向量钉住"DES/ECB/PKCS5Padding + 十六进制"这条变换，
改算法或编码会在那里失败。）

**还需要 JDBC 驱动，而发行包里也没有它**（2026-10-26）：查 `ZoneConfig` 表要用驱动，
而 MySQL Connector/J 是 **GPL-2.0 + FOSS 例外** —— 打进发行包等于让每个拿到包的人
承担一次 GPL 再分发义务，而本工程整体是 AGPL-3.0（双许可）。所以驱动由你自备：

```bash
cp mysql-connector-j-*.jar <发行根>/lib/     # 启动脚本用 -cp "bin;lib/*"，放进去即生效
```

本机/IDE 里跑用 `mvn -Pmysql-driver ...`（见 `pom.xml` 里该 profile 的注释）。
忘了放不会静默失败：报的是"classpath 上没有能处理该 URL 的 JDBC 驱动"，
并给出上面两条办法（由 `ZoneResolverDriverTest` 守着，它不会被误报成网络/密码问题）。

### 10.5 打包这件事本身怎么被守住的

assembly 的错误几乎都是**静默**的，所以有 `AssemblyDescriptorTest` 盯着四条：

| 用例 | 守什么 | 踩过的坑 |
|---|---|---|
| `descriptorParsesAndCommentsHaveNoDoubleDash` | 能解析 + 注释里没有 `--` | XML 注释里写 `--file=...` 示例 → 解析直接失败（只有跑到 assembly 那一步才报，前面几分钟构建白等） |
| `everyFileSetDirectoryExists` | 每个 `<fileSet><directory>` 都真实存在 | **assembly 对不存在的目录是静默跳过的** —— 实测指错一个路径，构建成功、包里没有启动脚本、没有任何警告 |
| `launchScriptsArePresentAndShipped` | 两个脚本在位且真的被打进包 | 少文件里最容易被忽略的一种：包能解压、jar 齐全、就是没法启动 |
| `packagedPathsMatchRuntimeConstants` | 包内路径与 `DistributionLayout` 常量一致 | 打包侧与运行侧的**接口**；改一边忘另一边 → "包里明明有 proto/，运行时说找不到" |

另有一条 `formatsIncludeTarGzForLinux`：必须有 `tar.gz`，因为 **zip 不保证保留 `.sh` 的可执行位**
（Linux 上会变成 `Permission denied`）。

### 10.6 构建环境上的两个坑（不是本模块的问题，但会挡住打包）

1. **`junit` 版本**：本工程父 pom 把 `junit` 钉在 **4.12**，而 `Assert.assertThrows` 是 **4.13** 才有的。
   在 IDE 里"能编译"是因为本模块原来没声明 junit、版本由传递依赖决定，恰好命中了 4.13.2；
   走 `mvn package` 时是 4.12 → 测试编译失败（`找不到符号: 静态 assertThrows`）。
   已修：本模块显式声明 `junit`（继承父 pom 的 4.12），需要 `assertThrows` 的地方用测试树里的
   `Throws` 助手（签名与 JUnit 4.13 一致，4.12/4.13 都能编）。
   **推论**：别用"手工拼 classpath 跑用例全绿"去证明"用 Maven 也能过" —— 两者解析出的依赖版本可能不同。
2. **Maven `settings.xml` 的 `localRepository` 里混进了不可见字符**（U+202A）：
   现象是 `Could not create local repository at <cwd>\?G:\...\repository`。
   `-Dmaven.repo.local=` 在命令行上不生效，用环境变量可以：
   ```bash
   MAVEN_OPTS='-Dmaven.repo.local=G:\apache-maven-3.9.9\repository' mvn ...
   ```
   根治办法是把 `conf/settings.xml` 第 54 行那个路径重新手打一遍（去掉隐藏字符）。

**离线构建的额外限制**：`业务服工程` 的 `generate-sources` 会用 `maven-scm-plugin`
从 SVN 检出 proto 源码，离线（`-o`）时必然失败；若该服正在运行、`target/generated-sources/proto`
被占用，还会报 `Cannot remove ...`。所以**完整的 `mvn package` 需要在有网络、且目标服未运行的环境上做**。
本模块的 assembly 描述已用"指向真实产物的临时工程"单独验证过（产出目录/zip/tar.gz 布局与
`-rwxr-xr-x` 都核对过）。
