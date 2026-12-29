# windowbench — 承载量压测与 Actor 窗口基准

本模块是**自有**的压测工具（`com.zyd.game:windowbench`）：量 Actor 窗口容量、量整服承载量，
独立于生产代码，不参与任何服务运行。

> **LLM 导航（2026-12-29 重组，LLM 先读）**：本文件是入口（模块定位 + §0 三种运行模式 + §1 快速开始 + 目录）；其余章节拆到 `windowbench/readme/`，小节号沿用原文。
>
> | 章节 | 文档 | 内容 |
> |---|---|---|
> | §0–§1 | 本文件 | 三种运行模式、快速开始 |
> | §2–§6、§8 | `windowbench/readme/modes-and-load.md` | 单次命令六子命令、读结果、每窗口 fork、接真实负载、场景编排、用窗口改配置 |
> | §7 | `windowbench/readme/fleet.md` | 舰队压测模式：算出整服能承载多少玩家 |
> | §9–§10 | `windowbench/readme/code-and-package.md` | 代码结构、发行包（含 Linux/WSL） |
>
> 细节文档在 `windowbench/docs/01..05`；历史实验/旧版手册见 `archive/module-docs/windowbench/`。

> **2026-12-10 配置形态**：Actor 运行时配置为 `<Common>` / `<Lane>` / `<Type>`；`--profile` 取
> `CRITICAL` / `NORMAL` / `BEST_EFFORT`。以 `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`
> 与 `docs/reference/user-guide/config-game.md` §3.5b 为准。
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
