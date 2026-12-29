> **已归档（2026-12-29）**：这是原 `windowbench/docs/03-results-and-config.md` 的历史版本，保留 Sworn 业务压测时期的实测记录与排障经过。原文档中的 Sworn 业务代码、场景与脚本已从 `windowbench` 移除，现行手册见 `windowbench/docs/03-results-and-config.md`。本文只读参考，不可按原文复跑。

# windowbench 文档：留底、指标与生产配置

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§二·四、§十一·二·三 …）保持不变，便于原文里的交叉引用继续有效。

## 三、结果必须落盘留底

任何基准/压测的执行都要写文件，不能只打印到控制台。理由：结论要能回看、能对比、
能作为配置决策的依据；控制台输出会随会话消失。

一次运行 = 一个目录（`platform-results/<时间戳>-<命令>/`），至少包含：

| 文件 | 内容 | 为什么单独一份 |
|---|---|---|
| `meta.txt` | 时间、完整命令与参数、工作目录、核数、JVM/OS、虚拟线程并行度、**日志设施状态、控制台编码** | 换机器/换版本的差异只能从这里看出来 |
| `report.txt` | 完整控制台输出（含子进程） | 复盘现场 |
| `report.html` | **给人看的自包含报告**（Vue 渲染，需启用 JS；中/英双语 + 明暗主题）：概览卡片 + 逐列注解的结果表 + 结论 + 适用前提 + 指标词典 + 跨运行趋势 | 只给列名与数字，读的人只能靠猜；指标解释必须写在报告里 |
| `results.tsv` | **每次测量一行**（机器可读，带表头） | 能直接排序、画曲线、跨次合并 |
| `steps.tsv` | 流程事件：阶段、停顿、`run` 开始、断言通过/失败（带表头） | 与 `results.tsv` 分开，否则数字表没法直接用 |
| `conclusion.txt` | 结论 + 断言明细 + **适用前提与已知局限** | 数字脱离前提就会被误用 |

另外维护跨运行汇总：
- `platform-results/history.tsv` —— Actor 窗口/场景类结果（`results.tsv` 的同构累积）
- `platform-results/fleet-history.tsv` —— 舰队压测每轮一行（玩家数/吞吐/分位延迟/超时/断连/判定）
- `platform-results/capacity-history.tsv` —— 每次扫描的承载量结论（实测边界/退化起点/建议承载量）

**趋势类表必须带上"测的是什么负载"**：`history.tsv` 的 `profile`（档位）与 `adapter`
（真实适配器类名 / `内置模拟负载`）两列是**必需**的，由 `PlanFactory.profileName()` /
`adapterName()` 统一产出（命令行与场景编排共用，别各写一份）。
原因：同样是窗口 512、actor 2000，`GLOBAL`+模拟负载与 `SWORN`+真实适配器的数字不可比；
少了这两列，跨运行的表就分不清行与行的差别（负载身份过去只写在 per-run 的 `meta.txt` 里）。
给这类表**加列时要同时迁移已有行**（回填当时的实测值，值不明才留 `-`），
否则表头与数据行错位；迁移前先备份原文件。

**舰队压测的表必须与 Actor 窗口的表分开**（`RunRecorder.recordRow`）：
前者的列是"玩家数/吞吐/分位延迟/超时/断连"，后者是"窗口/actor 数/消息数"，
列含义与量纲都不同，混在一张表里两类压测会互相污染。

**结论里必须写清适用前提**（下游容量、连接池、采样精度、测试配置与生产的差异等），
否则数字会被带着错误的假设引用。`FleetMain.preconditions()` 是舰队侧的清单。

### 留底文件集必须"恒定"，失败必须可见

- **`results.tsv` 与 `steps.tsv` 在 `RunRecorder.start()` 时就建出来并写入表头**，
  不允许惰性创建。原因：模式 1/2 过去从不记流程事件，于是运行目录里没有 `steps.tsv`，
  而 `meta.txt` 末尾却列着它 —— 看的人无法区分"这一步没有流程事件"和"文件根本没生成"。
  现在目录一建好就齐（`conclusion.txt` 与 `report.html` 例外：它们代表"得出了结论 / 收尾完成"），
  于是"目录里缺文件"只剩一种含义：运行被中断。
- **`report.html` 在 `RunRecorder.close()` 里生成**，因此硬退出（`System.exit`）之前的正常结束都会有它。
  它的输入**不是**解析 `report.txt`，而是记录时顺手攒下的同一份数据（原始值，不靠猜）。
  生成失败要打到真 stderr；绝不允许静默少一份报告。
- **每轮的表（`recordRow`）也要带表头**，与 `history.tsv` 一致：单个目录内的表要自描述，
  不然得回头翻代码才知道列含义。
- **写留底失败绝不允许静默**（`RunRecorder.appendLine`）：一旦静默，用户看到"留底目录：…"
  就以为存下来了，事后翻目录才发现少行。失败要打到真 stderr，并说清哪个文件、什么原因。
- **`close()` 必须把 `System.out` / `System.err` 还原成真正的控制台流**。
  曾经恢复错对象（把 `System.out` 设回 tee、把 `System.err` 设成旧的 `System.out`），
  后果是一轮跑完之后的输出不再落进 `report.txt`。`RunRecorderTest` 用 `assertSame` 守住这条。

### 输出只有两条通道：`Report`（正文）与 `BenchLog`（诊断）

**不允许再用 `System.out.println` 打日志**，也不允许在业务代码里随手 `print` 结论。
两条通道各有唯一出口，判据是一句话：**这一行是"给你看的结论"，还是"给我排查的线索"**。

| | `Report` | `BenchLog` |
|---|---|---|
| 内容 | 表格、结论、用法说明、进度摘要 | classpath 装配、降级提示、失败原因、内部决策 |
| 格式 | 不加任何前缀（表格要对齐、结论要能直接贴进文档） | `时间 级别 [线程] 消息`（可用日志工具过滤） |
| 去向 | 控制台 + `report.txt`（由 `RunRecorder` 的 tee 同步） | log4j2 `AsyncAppender(blocking=false)` → 控制台 |
| 用法 | `Report.line/blank/block/stream` | `private static final Logger LOG = BenchLog.of(X.class);` |

几条必须记住的细节（都是实测踩出来的）：

- **`BenchLog.init()` 必须在 `ConsoleEncoding.apply()` 之后**：日志编码取自当时的 `System.out`。
  两者不一致时，同一终端里报告与日志会各用一种编码，必然有一边乱码。
- **`AsyncAppender` 必须配 `follow=true`**：`RunRecorder.start()` 会替换 `System.out`。
  不跟随替换，日志就只到控制台、**不进 `report.txt`**，留底从此不再是"完整输出"。
  （实测证据：探针里替换 `System.out` 后，日志确实写进了新流。）
- **异步日志会在退出时丢最后几条**：`shutdownTimeout` 设成非 0，并且 `RunRecorder.close()`
  在恢复流之前调 `BenchLog.drain(500)` —— 否则日志会出现在收尾行之后或直接消失
  （现象是"我明明记了日志，report.txt 里没有"）。
- **协议通道例外**：`BenchRunner` 的 stdout（`WINDOWBENCH_RESULT` 行）与 stderr（`BENCH_FAILED`）
  是父进程解析的**数据**，既不能走 `Report`（会被 tee 改写去向）也不能走日志（前缀会破坏解析）。
  这类地方要写明"这是协议通道"，而不是当成漏改的 `println`。
- 极端情况下仍可直写流：`ConsoleEncoding` 的编码名非法提示、`CliFailure` 的四段式报错。
  它们要么发生在日志设施可用之前，要么必须留在 stderr 上给流水线看。这两处都有注释说明理由。

### 启动器路径只能用 JDK（`ClasspathLauncher` / `ClasspathAssembler`）

启动器跑在**classpath 还没装配好**的时刻，此刻它只能看到 `windowbench/target/classes`
自己。因此：

- **不能用 `BenchLog`**（要 log4j-core）。实测：给启动器加一个 `BenchLog.of(...)` 字段，
  直接 `NoClassDefFoundError: org/apache/logging/log4j/core/appender/ConsoleAppender$Target`。
  日志由**子进程入口**初始化 —— 它们才有完整依赖。
- 可以用 `ConsoleEncoding` / `Report` / `ClasspathAssembler`（只 import JDK），
  所以启动器的中文不乱码、格式与报告正文一致。
- 启动器的失败直接写 `System.err` 并 `System.exit(1)`：此时还没有报告设施，
  而退出码 1 是流水线判断"没启动起来"的依据。

---

## 四、测量口径：不要用错指标

这是本工程最容易出错的地方，写代码改指标前先读这一节。

| 指标 | 含义 | 用途 |
|---|---|---|
| `svcP50us` / `svcP99us` | 消息体自身耗时 | **Little's Law 的输入**：`窗口 ≈ 目标吞吐 × 服务时长` |
| `queueP99ms` | 提交 → 消息体开始 | **窗口够不够的直接证据**：窗口小时它涨，而服务时长不变 |
| `e2eP99ms` | 提交 → 完成 | 业务真正感知的延迟 |
| `peakRunning` | 并发执行峰值（采样自 `runningSlices`） | 应接近窗口；远小于窗口说明没压满 |
| `cpuPercent` | 进程 CPU 峰值 | ≥90% 时加窗口不会涨吞吐，只会抬 P99 |
| `rejected` | 背压拒绝数 | >0 说明邮箱被打满，正常水位应为 0 |

三条硬规则：

1. **不要用端到端延迟当服务时长去换算窗口** —— 那会把排队时间再算一遍，窗口被系统性放大。
   真实业务负载拿不到服务时长时，必须由业务侧埋点提供 `serviceMs`。
2. **不要用"已提交未完成"当并发数** —— 那是队列里的消息数（可达 actor 数 × 邮箱容量），
   与"同时有几个邮箱在执行"完全不是一回事。用 `runningSlices`。
3. **不要在"没到平台期"时给推荐窗口** —— 曲线还在上升时，推荐值只是"已测范围内最小的"，
   必须明确告诉使用者"测试范围不够"。

两条数据完整性规则（都有防回归用例）：

4. **父子进程之间的结果行解析必须严格**（`BenchResult.decode`）：缺字段/字段不是数值/布尔不是
   true|false 都要**当场报错并点出字段名**，不许用 `getOrDefault(key, "0")` 填 0。
   原因：填 0 不会报错，只会产出"看起来完美的错数字" —— 最典型的是 `rejected` 缺失被当成 0，
   于是场景里 `<expect metric="rejected" equals="0"/>` 静默通过。
   必需字段清单由 `BenchResult.requiredFields()` 给出，用例会校验它与 `encode()` 写出的字段一致。
5. **分位数不得超过精确记录的最大值**（`LatencyHistogram.percentileMicros`）：分位数来自定长桶，
   返回的是桶上界，而桶上界可能大于真实最大值（最大值落在桶中间时）——
   报告里"p99 比最大还大"只会让人认为分位数算错。所以取 `min(桶上界, max)`：
   真分位数必然 ≤ max，取小仍然不会低估。
6. **"成功率"必须分清传输层还是业务层**（2026-09-20 实测踩到）：舰队报告一度同时输出
   `请求总数 110（成功 110）`、`成功率 100.000%`、`协议错 / 业务 : 0 / 100` ——
   三个数放在一起是矛盾的，读的人会得出"这一轮跑得很好"的**反向结论**。
   根因：`VirtualPlayer.exchangeRaw` 在"传输 + 解码成功"时就记了一次成功，而业务返回码是在
   `exchangeExpect` 里才校验的，于是被拒的请求**同时**进了 `successes` 和 `businessErrors`。
   现在两个口径分开写：
   - `transportSuccessRate()` —— 收到成功响应 / 请求总数，只说明网络与编解码没问题；
   - `businessSuccessRate()` —— 业务码被接受 / 请求总数（`1 − 全部失败数 / 请求总数`），
     **判承载量看这个**。
   同一轮的实测对照：传输成功率 `100.000%`，业务成功率 `9.091%` —— 后者才是"每个玩家第一条
   业务就被拒、整轮负载没成立"的真相。回归用例 `FleetMetricsTest`（4 条）。
   推广规则：**任何一个"率"，都要能回答"分子扣掉了哪些失败"**；答不上来就说明口径没定义清楚。

---

## 五、测试配置与生产的差异（必须在报告里说明）

### Actor 窗口 / 场景编排模式

- 每一步都 fork **独立 JVM**：`ActorRuntimeConfig` 是进程级单例，换窗口只能换进程；
- 测试配置给被测模块 `窗口 - 1` 的额度（另一个 driver 模块占 1），因此 `sweep` 测的是窗口本身；
  评估生产效果要看 `moduleGate` 的结果（生产上同窗口若有多个模块，额度要按 `Σ ≤ 窗口` 分摊）；
- 模拟负载的"服务时长"是基准自造的 IO/CPU，不含真实下游（DB/Redis）容量；
- 真实业务负载会**写真实数据**，必须用测试账号/测试库，并在报告里写明。

### 舰队压测模式

- **替身服务器 vs 真实服**：替身服务器回一条只要几百微秒，跑出来的吞吐（本机 30 玩家可达
  11 万 请求/秒）**不代表真实承载量**，只用来确认工具链是对的；
- **压测端也是被测对象的一部分**：虚拟线程调度、Netty 事件循环、直方图与计数都吃 CPU。
  压测机与游戏服同机时会互相影响 —— 要测服务端上限时尽量分机；
- **客户端指标看不到服务端余量**：要知道"还能不能再加"必须同时看服务端的
  `ActorRuntimeMonitor` 快照（CPU/内存/邮箱水位）。客户端指标只能告诉你"玩家有没有受影响"；
- **`loginSpanMillis` 暴露压测端自己的连接上限**：如果峰值在线达不到配置的玩家数，
  说明是压测端先到顶了，此时任何"承载量"结论都不成立；
- **账号必须每轮唯一**（`accountPrefix` + 运行戳 + 序号）。账号重复会被服务端当成
  "已在同线"而拒绝登录，表现是"登录全失败"，很容易被误读成服务端承载不够。

### 入口类必须"命令行能跑、IDE 点 Run 也能跑、出错能看懂"

这三条都是实际踩出来的（IDE 里点 Run 是**最常见**的入口方式，却最容易没人测）：

1. **无参数必须能跑**：`Options.split(args)` 负责拆"子命令 + 其余参数"——
   无参数 / 选项在首位 → 用 `Options.DEFAULT_SUBCOMMAND`。
   事故：`SingleRunMain` 原来写成"先把命令默认成 sweep，再无脑剥掉第一个参数"，
   于是无参数时 `Arrays.copyOfRange(args, 1, 0)` 抛 `IllegalArgumentException("1 > 0")`，
   用户只看到"失败: 1 > 0"—— 这条最常见的路径从来没跑通过。
   所以**拆参逻辑必须是可测的纯函数**，并有"空参数 / 选项在前 / 带子命令"三种用例（见 `OptionsTest`）。
2. **无参数时要说明"我按什么默认值跑"**：`SingleRunMain.printDefaultRunNotice()` 会打印
   默认子命令、默认窗口、以及"去哪改参数"。不然用户点了 Run 只能靠猜。
3. **`--help` 列出全部选项与默认值**；错误一律走 `CliFailure.reportAndExit(...)`，
   **禁止只打 `e.getMessage()`**：框架前置校验抛出来的消息可能是 `1 > 0` 这种纯条件文本，
   既没有类名也没有行号。`CliFailure` 输出四段：异常链 / 最内层消息 / **出错位置（优先非 JDK 帧，
   即压测端自己的那一行）** / 怎么调整；并能区分"参数不合法"与"压测端自己的缺陷"——
   判错方向比不判更糟（实测：把 `copyOfRange` 的用法错误说成"参数不合法"，
   会让人对着参数表查半天）。需要完整栈：`-Dwindowbench.stacktrace=true`。
   `CliFailure.hintFor/location` 都有用例（`CliFailureTest`）。

### 改完注释跑一次 doclint（可复现，零噪音）

```bash
javadoc -Xdoclint:all,-missing -quiet -encoding UTF-8 \
        -classpath <模块 classpath> -sourcepath src/main/java \
        -subpackages com.zyd.game.windowbench
```

`-missing` 关掉"缺 @param/@return"这类噪音，于是**剩下能报出来的都是结构性问题**：
`{@link}` 指向不存在的方法/类、`<table>` 缺 `<caption>`、未转义的 `<`（例如 javadoc 里写
`--classpath=<paths>` 会被当成 HTML 标签）、空 `<p>` 标签。

实测收获（一次跑出 6 个 error）：`{@link #peakInFlight()}` 指向不存在的方法
（组件真名是 `peakRunning`）、`FleetConfig` 里 3 处 `{@link FleetMain}` 跨包没写全限定名、
`ClasspathLauncher` 的表格缺 caption、`SingleRunMain` 的 `--classpath=<paths>` 未转义。
**结论：注释不是"写完就算"，它是要能被工具验证的** —— 版本升级/重构后链接最容易悄悄失效。

两个实操坑（都踩过）：

- **报错是本地语言并且终端读不出来时**，用环境变量强制英文，再往文件里写：
  `$env:JAVA_TOOL_OPTIONS='-Duser.language=en -Duser.country=US -Dfile.encoding=UTF-8'`，
  然后 `javadoc ... > target\javadoc.log 2>&1`。`-J-Duser.language=en` 在 PowerShell 里会被
  拆错参数、放进 argfile 又会被判"无效的标记"（`-J` 只能出现在命令行）。
- **成员注释里不要写 `<h2>` / `<h3>`**：doclint 认为成员注释的"隐含前序标题"已经是 `<h3>`，
  于是报 `unexpected heading used: <H2>, compared to implicit preceding heading: <H3>`。
  要么用 `<h4>`，要么改成一行加粗引导句（`<p><b>…</b>：`）—— 后者更省事，也更好读。

### 输出通道的约定由用例守住（`OutputChannelTest`）

"不要用 `System.out.println` 打日志"这条如果只写在文档里，迟早被"顺手加一行调试打印"破掉。
所以有两条用例，跑在同一个类里（都只读源码，不需要重新编译）：

- `onlyWhitelistedFilesWriteToStandardStreams`：主源码里出现 `System.out.print` / `System.err.print`
  的文件必须**恰好等于白名单**（`BenchLog` / `BenchRunner` / `ClasspathLauncher` / `ConsoleEncoding`，
  每个都有注释说明为什么不能走统一出口）。新增例外必须同时改白名单 —— 强制"把理由写下来"。
- `sourceFilesAreUtf8`：所有源文件必须是合法 UTF-8。
  **实测踩过**：用 PowerShell 的 `Add-Content` 往 Java 源文件追加一行（它按控制台代码页写），
  文件立刻不再是合法 UTF-8 —— 而且**照样能编译**（乱码落在字符串字面量里），
  只是报告的中文全变成问号。这类缺陷只有在"读回来按 UTF-8 严格解码"时才暴露。

两条都做过敏感性验证（1:1）：临时加一处 `System.out.println` → 第 1 条失败且只失败这一条；
把某个源文件按 GBK 追加字节 → 第 2 条失败并**报出文件名**。验证完即还原。

"按模块分配额度"（§二·四）的两条关键校验也做过敏感性验证：
临时去掉 `<Module>` 的"额度必须 ≥ 1"校验 → `ActorRuntimeConfigModuleOverrideTest` 只失败那一条；
把拐点算法改成"取最后一个点" → `ModuleAdvisorTest` 的三条相关断言同时失败（期望 16 实际 512/1024）。

窗口分配（"谁被削到排队"）的敏感性验证：把 `allocateByPriority` 的优先级排序改成"按输入顺序"
→ `priorityOrderDecidesWhoQueuesWhenFloorCannotBeMet` 失败（优先保障的模块不再先拿满）。
这条用例守的是"少给资源的依据是负载性质、不是模块顺序" —— 顺序一改结论就变，说明用例有效。

**单位陷阱（踩过，值得记）**：`ModuleAdvisor` 里 `serviceSecondsOf()` 返回**秒**，
而 `Advice.serviceMillis` 是**毫秒**；局部变量原来叫 `serviceMs` 却装的是秒。
加"并发需求 = λ × S"时直接把它当毫秒用，需求算出来小 1000 倍
（5ms 的服务时长被当成 0.005ms），4 条用例同时失败。已把变量改名为 `serviceSeconds`，
并让 `Advice` 的字段名带单位（`serviceMillis`）。教训：**跨单位传递时，变量名与字段名都要带单位**。

---

## 六、临时放宽服务端配置来压测：必须备份、留底、还原

> **先看这一条**：如果门槛能用**后门把账号养成**满足（升级、跳主线进度），就不要改共享配置。
> 后门只改玩家数据，不碰共享配置、不用重启、不用还原 —— 已实现的例子见
> `Backdoor` + `sworn-ready` 脚本（README §7.3）。下面的四步流程只在"后门也没有的办法"时才用
> （例如某个门槛没有对应的后门命令、或要压的正是"门槛生效时"的行为）。

**什么时候会遇到**：压测脚本依赖的业务在目标服上没开放、或有门槛。实测（结义链路）：

| 返回码 | 含义 | 门槛在哪 |
|---|---|---|
| `176012` | 业务未开放 | `common_conf/business/business.xml` 里该 `BusinessType` 的 `levelOpenId` / `chapterOpenId` |
| `176017` | 建队条件不满足（实测是 `VipLevelLimit(5)`） | 模块自己的 kv 配置（`common_conf/sworn_friend/sworn.xml` 的"小队创建条件"） |
| `50005` | 名称撞屏蔽词库（含单字符条目 `v`/`q`/`X`…） | `common_conf/text/forbidden_words.txt`（5.5 万条） |

**查门槛时别把 define id 当数值**（踩过）：`business.xml` 里
`<Business id="183" levelOpenId="56" chapterOpenId="61"/>` 的 `56`/`61` 是 **define 的 id**，
真实条件要去同一份文件里查那两个 define ——
`<LevelOpen id="56" majestyLevel="12"/>`（主公等级 ≥ 12）与
`<ChapterOpen id="61" mainFbProgress="1#3"/>`（主线到 1#3 = 关卡 id 100103）。
一度把 56 记成"等级要 56"写进了留底，所以这里明确写出来。

**这些文件是共享玩法配置，不是压测开关** —— 任何重新构建/发布并用到它的环境都会受影响。
所以改动必须走固定四步（都做过一遍，照抄即可）：

1. **先定位限制在哪**，别猜：按 `BusinessType` 的 id 搜 `business.xml`；
   模块级门槛在模块的 kv 配置里（`SwornContext` 就是读 `sworn.xml` 的 KVConfigBatch）。
   同时确认**服读的到底是哪个文件**：当时的 `ServerLauncherTest`（该类已随引擎选择参数删除）设 `OTHER_CONFIG_PATH`，
   再叠加 IDE 的工作目录才决定最终路径（实测 `../common_conf` + 工作目录 `server/业务服工程`
   → 读的是 `server/common_conf`，不是 `target/generated-sources` 那份）。
2. **改前备份两处**：就地 `配置文件.YYYYMMDD-bak` + 留底目录 `platform-results/<时间戳>-<改动名>/<配置文件>.orig`；
   并做校验：逐行 diff 只应有一行不同、XML 能解析。
3. **留底写清五件事**：改了什么、为什么、依据（文件:行）、影响面、**还原命令**；
   验证判据与实测结果写进同一个目录的 `conclusion.txt`。
4. **改完必须重启游戏服**（配置是启动时加载的单例），**测完必须还原并再重启**。
5. **还原同样要留底**：逐字节校验（`Get-FileHash` 比对就地备份与留底原件三方一致）、
   记录还原时间与结论，并**回改原记录**里"当前未还原"这类会过期的表述 ——
   否则下一个人读到的状态是错的。

**⚠ 还原"做了"不等于"生效了"**（2026-09-20 实测踩到）：配置是启动时加载的单例，
仓库里没有重载入口。还原当天有一个正在跑的服（IDE debug 里的 `ServerLauncherTest`，该类已删除），
它是在配置被放宽**之后**启动的 → **内存里仍是放宽后的值**。
所以：还原后必须重启，且**不要**为了"让还原生效"去杀别人的 IDE debug 会话
（那是破坏现场；正确做法是记录状态、由人决定何时重启）。
判断"当前跑着的服加载的是哪一版"最省事的办法：看进程启动时间与配置文件的修改时间谁更晚。

实例（可当模板）：`platform-results/2026-09-18_122500-sworn183-open-condition/`、
`platform-results/2026-09-18_124700-sworn-create-team-condition/`（后者含"四层门槛逐层实测"的完整记录）；
**还原留底**：`platform-results/2026-09-20_113827-server-config-restore/README.md`
（两处一起还原，含三方 SHA256 与"需重启才生效"的说明）。

**失效条件**（2026-09-20 已把原因固定，此条取代早先"等跨服服版本对齐"的猜测）：
建队路径**不是版本不一致，是跨服服漏了一次回调** —— 见下一节。所以"等版本对齐"这个前提是错的，
不要再照它等下去。配置放宽这一套流程仍然有效，但它解决不了这个缺陷。

## 六·一、结义建队回调：跨服服漏调 `notifySwornTeamCreated`（**已修并验证**）

**什么时候会遇到**：跑 `sworn-ready` / `sworn-read`（任何以"已在小队中"为前提的脚本），
`80_2`（建队）成功但紧接着 `80_0` 回 `176005 USER_NOT_IN_TEAM`，玩家在建队后立刻退出。

**根因**：`跨服工程的 SwornGlobalRMIServiceImpl.processUserCreateSwornTeamAsync`
原本是结义模块 **7 个 `process*` 方法里唯一不回调主服的那个** ——
队伍在全球服建好了、也落库了，但从不调用 `SwornMSRMIService.notifySwornTeamCreated`。
主服侧 `Majesty.swornTeamId` 只由那几个 RMI 回调写入（`SwornHandler` 自己不写），
所以它永远是 0，而所有读接口都只看这个字段。**这是玩家可见的缺陷**：真实客户端建队后也读不到队伍。

**修法**（已落地）：在 lambda 末尾补上与另外 6 个方法一致的 5 行
（`getZoneResourceIdByUserId` + `getRemoteObject` + null 判空 + `notifyRefreshSwornTeamInfo`）。

**验证证据**（修复前 9.091% → 修复后 98.984%，判定从"不干净(前提)"变成"干净"）：

```
全球服: create sworn team done. userId=17000289, teamUId=14, zoneResourceId=18, remoteObjectFound=true
主服  : notifySwornTeamCreated received. userId=17000289, teamUId=14, online=true, readBack=14
```

**从这里学到的东西（比这一条本身重要）**：

1. **"多重试几次"修不了"通知从来不会发生"** —— 判据是**"那个回调有没有调用点"**（`grep` 调用点），
   不是"等了多久"。反例：当时第一反应是"2 秒不够，调大 `CREATE_TEAM_SETTLE_ATTEMPTS`"，
   照做会把一个确定性缺陷伪装成"偶发超时"，而且怎么调都不会好。
2. **"没有 warn 日志"推不出"成功"** —— `notifyRefreshSwornTeamInfo` 在 `RMINode == null` 时是
   **静默 `continue`** 的。只有"代码里那条失败分支会不会打日志"确认过，才能把"无日志"当证据。
3. **第一次验证给了假阴性，原因是运行中的进程没加载修复版 class**。
   跨进程修复（改全球服 + 主服）之后，**必须重启对应进程**再验证；
   而且要先确认**日志设施真的在写**（当时全球服 debug 日志是 0 字节、主服 debug 停在 1 小时前，
   两边都取不到证据）—— 否则会误判成"修复无效"。
4. **拿不准时就上诊断日志，别靠推断**。这次在两个进程各加一行
   （`create sworn team done` / `notifySwornTeamCreated received ... readBack=`），
   一次重启就把"①lambda 没跑 / ②回调没发出 / ③回调到了没生效"三种可能区分开。
   `readBack` 是回读值，专为区分"写进库但内存没变"：
   `MajestyHandler.setSwornTeamId` 对**在线**玩家走内存分支、对**离线**玩家走落库分支。
   诊断日志用完即删，源码里不留。

**残留的 1% 业务失败是预期的**：每玩家建队后的第一次 `80_0` 落在"跨服服通知还没到主服"的窗口内，
`awaitTeamUsable` 重试后成功。实测 10/984 = 1.0%，照实计入业务失败数（那是真实被拒的往返）。

**失效条件**：`notifySwornTeamCreated` 改为被别处调用、或主服改为自己在 `createSwornInfo` 里写
`swornTeamId` 之后，本条作废。

## 六·一·二、`sworn-ready` 的 30 档仍有 2~7 个玩家拿到 `80_2 → 176012`（**方向已定位：`999_4` 静默未落地**）

> **2026-09-22 更新**：下面"最值得先查的两条"里的**第 2 条已证伪**（`999_0` 是生效的），
> 第 1 条**已证实**（`999_4` 回成功码但进度没落地）。取证见
> `platform-results/2026-09-22_102800-open-item-176012-log-forensics/README.md`。原文保留在下方，便于对照。

**什么时候会遇到**：`--sweep` 或 `--players=30` 跑 `sworn-ready` 时，少数玩家在 `80_2` 上收到
`176012`（`BUSINESS_NOT_OPEN`）后中途退出，整档被判成**前提类退化**，扫描因此停在 30 档。

**判据（2026-09-22 新增，可直接复用）**：

- 业务 183 的两个条件里，`LevelOpen majestyLevel=12` **一定满足**（后门把等级拉到 82），
  因为 `vipLevelOpenId=""` 时 `BusinessDefine.satisfyVipLevel` **恒返回 false**
  （`BusinessDefine.java:412-417`），所以 `BusinessDefine.java:138` 的
  `(satisfyVipLevel || satisfyMainFbGate)` **实际只剩主线条件**：
  `100103 <= MainFbService.getHighestPassGateId(user)`。
  ⇒ **`176012` 就是"最高已通关卡 < 100103"**，与等级/VIP 无关。
- **`999_4` 的响应耗时是"进度有没有落地"的代理信号**：实测 35 个玩家，
  耗时 **29 / 42 ms 的 2 个全部失败**，耗时 **≥396 ms 的 33 个全部建队成功**，中间没有重叠。
  ⇒ 看到 `999_4` 在几十毫秒内返回，就应该预期这次养成没生效。
- **不要用 `80_16` 的 `mainFbProgress` 当证据**：实测**成功建队**的玩家在该字段上仍是 `0-0`
  （推测是登录时快照）。拿它当证据会得出"所有人都没推图"的错结论。

**已用实测排除的路（不要再试）**：
- **不是"后门效果可见性延迟"** —— 加了有界等待（只对 `176012` 重试、不换名字）并确认重试路径真的跑了：
  等 3 秒时那 2 个玩家 15 次全失败；把上限提到 **15 秒**后失败玩家数反而从 2 升到 **7**、整轮 25.8s。
  等待没用且更差，所以"把 `CREATE_TEAM_OPEN_WAIT_ATTEMPTS` 调大"这条路已经证伪。
  （现在有了解释：失败者的进度**从头到尾没被改过**，不是"改晚了"。）
- **不是后门请求失败** —— 失败原因里没有 `准备请求被拒` 这一类，`999_0` / `999_4` 都回了成功。
- **不是 `hadOpen` 有缓存** —— `BusinessService.hadOpen` → `BusinessDefine.satisfyCondition(user)`
  每次实时求值。
- **不是 `999_0` 的批量问题**（2026-09-22 证伪）—— 服务端推 `12_A` 显示
  `majestyLevel=82` / `vipLevel=9`，两件都生效了，**拆成两次单件请求没有必要**。

**下一步**：`MainFbService.changeMainFbProgress:176-212` 的顺序是
`deleteUserProp(MAIN_FB)` → `deleteAll()` → `set(...)` → **无条件回 SUCCESS**；
期间若有别的路径读 `MAIN_FB`，`SimpleUserFbProgress` 会因空集合走 `createInitBeanData()`
把 `getHighestPassGateId()` 变成 0 并缓存进 User（**机制是代码推断，未证实**）。
先让 `999_4` 的失败可见（记录耗时/读回进度），再考虑动服务端。

**压测端的行为是对的，不要为了"让扫描跑完"而放宽判定**：这一档被判成前提类退化而不是容量退化，
`--sweep` 停止加档并写明"不是服务端承载到顶"。**它没有输出一个看起来像结论的错数字。**

**推广**：扫描停在中途时，先看它判的是**前提类**还是**容量类**退化 ——
前者调窗口/加机器都没用，必须先把脚本与业务前提对齐。

### 六·一·二·一、`176012` 被 `awaitTeamGone` 报成"退队没落地"（2026-09-23 修）

**什么时候会遇到**：多玩家交互（`sworn-team-pair.xml`）里队员的 `sworn-quit-team-if-any`
之后，日志出现

```
退队后等 10 次（每次 200ms）仍没读到 176005，最后一次返回码=176012，account=swpool-000362
```

而报错正文把人引向 `176013` 与 `USER_ALREADY_IN_TEAM` —— **方向完全错了**。

**真因（读代码固定的）**：`SwornHandler.getSwornInfo`（`SwornHandler.java:92-97`）
**先查业务开放，不开放就直接返回**，所以 `80_0` 的 `176012`
**根本不反映"在不在队里"**。`awaitTeamGone` 只认 `176005`，于是把
"前提还没生效"当成了"退队还没落地"，等满预算后抛出一条误导性的报错。
**实测代价**：20 档多玩家交互里 2 个队员因此掉队，同组的 2 个队长在
`acceptJoinRequest` 里白等 20 秒，4 个玩家一起退出。

**做法（三件事，都别只做一件）**：

1. 新增**有界**的 `SwornTeamOps.awaitBusinessOpen(player[, budgetMillis])`：
   轮询 `80_0`，**只要还回 `176012` 就继续等**；返回别的码（`1` / `176005` / …）就立刻返回。
   判据是**排除法**而不是"等于某个成功码" —— 业务开放后 `80_0` 的合法码至少有两个
   （在队里 `1`、不在队里 `176005`），要求"等于 1"会把"不在队里"也当成"还没开放"，
   于是永远等不到、每次都抛，比原缺陷更难查。
2. `createTeam` 里那段**内联**的 `176012` 等待（原 15 × 200ms）**删掉**，改调同一个方法 ——
   等待的实现与预算**只有一处**。`qualifyAccount` 也走它（预算由调用方给 60 秒，
   理由是一次性准备宁可慢）。
3. `awaitTeamGone` **遇到 `176012` 先调 `awaitBusinessOpen`**（只调一次，避免每轮拖满一个预算），
   并把用尽后的异常消息**按返回码分流**：`176012` = 养成没生效；`176013` = 队伍对象已消失但
   `swornTeamId` 没归零；其它 = 队伍还在、退队没生效。

**预算取值（`OPEN_WAIT_BUDGET_MILLIS` = 3 秒，2026-09-23 实测定值）**：**不是**靠"3 秒不够就调大"
定的 —— 正式服 `sworn-team-pair` 20 档各跑两轮（共 40 个账号），`awaitBusinessOpen` 打出的
实测分布是**两峰**：

| 情形 | 账号数 | 实测 |
|---|---|---|
| 第一次轮询就看到前提生效 | 38 / 40 | 等了 **0ms** |
| 等满 10 秒也没生效 | 2 / 40（`swpool-000604`、`swpool-000626`） | 10.177s / 10.181s，报 `176012` |
| 中间（等一会儿就好） | **0 / 40** | —— |

⇒ 这些账号不是"前提生效得慢"，而是**后门 `999_4` 静默没落地**这个确定性缺陷（§六·一·二）。
**把预算调大解决不了它**，只会让报告晚一点说出同一句话；所以取 3 秒（= 原来的上界 15 × 200ms，
保留它意味着"不比原来更容易掉队"），并对实测的 0ms 滞后留 3 秒余量。
**什么时候该调大**：日志里出现 `业务开放生效：等了 N 次轮询`（N > 1）时 —— 那才是"生效得慢"的证据。

**证据文件**：`target\_rp20b.txt` / `target\_rp20c.txt`（各一轮 20 档，含上面那两条 WARN）、
`target\_rp20d.txt`（第三轮：**这一轮没有"注定不生效"的账号 ⇒ 20/20 在线、
会合点发布 10 / 取走 10 / 等超时 0、业务成功率 100%、判定"干净"**）。

**修好的是什么、没修好的是什么（别混）**：

- ✅ **修好的**：报错方向。以前撞到 `176012` 会得到"退队没落地，去查 `176013` /
  `USER_ALREADY_IN_TEAM`"，现在是"后门养成没生效（`999_0` + `999_4`）"——
  指向真正要查的地方。多玩家交互在"没有注定不生效的账号"时跑成干净（`_rp20d.txt`）。
- ❌ **没修好的**：`999_4` 静默不落地本身（服务端缺陷，§六·一·二）。
  受影响账号仍会掉队，只是报告现在说得清原因。**不要靠调大预算"修"它。**

**回归用例（`BackdoorScriptTest`，6 条）**：`awaitBusinessOpen` 的
"已开放就一次返回 / 等到可见 / 用尽抛真因且不带账号"，`awaitTeamGone` 的
"不再报退队没落地 / 挺过比旧预算更长的前提延迟 / `176013` 说清是 `swornTeamId` 没归零"。
**敏感性验证 1:1**：把 `awaitTeamGone` 与 `createTeam` 临时还原成旧实现后，
**正好这 4 条失败**（`awaitTeamGone*` 两条 + `createTeam*` 两条），恢复后哈希逐字节一致。

**踩坑记录（替身也会骗人）**：`StubGameServer.swornCreateTeamOpensLate` 原来只让 `80_2` 回
`176012`、而 `80_0` 一律回成功。加了"先探测业务开放"的逻辑之后，这个不一致的替身会
**把等待逻辑整个绕过去**（`80_0` 说开放了 → 直接建队 → 又被拒），用例看着绿、实际什么都没守住。
替身必须与真实服务端一致：**业务没开放时 `80_0` 同样回 `176012`**。

## 六·一·三、日志取证：业务拒绝在 `debug`，服务端异常才在 `error`

**什么时候会遇到**：脚本报告里写着"失败原因"，去服务端找 `error` 日志却一条都没有，
于是怀疑"日志没打/服务没连上/看错环境"。

**判据**：`G:\data\logs\上游工程\<server>\workspace1\` 下四个通道各有分工，
**业务返回码只进 `debug`，永远不进 `error`；只有抛异常才进 `error`**。

| 要找的东西 | 去哪找 | 匹配串 |
|---|---|---|
| 业务返回码（`176012` / `2056` / `2006` / `176005` …） | `debug\debug` | `resultConst":<码>` |
| 后门请求与响应（`999_0` / `999_4` …） | `debug\debug` | `CmdRequest[cmd=999_0,` / `CmdPbWithoutSeqResponse[cmd=999_0,` |
| 服务端异常（NPE 等） | `error\error` | 异常类名 / 业务类方法名 |
| 登录、启动、模块登记 | `info\info` | `<ActorTypePermit>` 等 |

**实测计数（2026-09-22 主服）**：`176012` → error 0 / warn 0 / debug 32；
`SwornTeamInfo.toView()`（`80_0` 的 NPE）→ error **16** / warn 0 / debug 0。

**三个读法坑**：
1. `error` / `warn` / `info` / `debug` 这几个**当前**日志文件**没有 `.log` 后缀**，
   当天**不会**有 `error_2026-09-22.log`（按天滚动时，被换下去的那个旧文件才带日期）。
2. 用裸数字搜 `warn` 会命中 `TaskDefineContext ... taskItemId=2056`（无关噪声）。
   必须带上下文（`resultConst":2056`）。
3. `error` 文件被运行中的服务进程独占，`[System.IO.File]::ReadAllText` 会报
   "正由另一进程使用"；用 `Get-Content` / `Select-String`（共享读）即可。

**"请求数 − 响应数 = 异常数"这个判据很好用**：
`debug` 里数 `CmdRequest[cmd=X,` 与 `CmdPbWithoutSeqResponse[cmd=X,`，
缺口就是"服务端抛异常、一个字节都没回"的请求数 —— 客户端会表现为**等满超时才失败**。
实测 `80_0`：438 请求 / 422 响应，缺口 16，与 `error` 里 16 条 NPE 完全对上。
（注意：`CmdPbWithoutSeqResponse` 这个类名在 2026-10-10 的协议层重构里
从 `CmdPbWithoutSeqResponse_ToPB` 改短了 —— 上面那条计数是**重构前**的记录，
匹配串要按当时的代码取。）

## 六·一·四、`80_0` 的 NPE：`swornTeamId` 还在但队伍对象已没了（**已修 + 已重建重启 + 已端到端验证**）

**什么时候会遇到**：`sworn-write` 的稳态是"建队 → 退队"循环，退队后紧接着读 `80_0`。
客户端表现为 **10 秒超时**（不是业务错误码），服务端 `error` 日志里是

```text
java.lang.NullPointerException: Cannot invoke "SwornTeamInfo.toView()" because "swornTeamInfo" is null
    at SwornHandler.getSwornInfo(SwornHandler.java:107)
```

**根因**：退队/解散后，`Majesty.swornTeamId` 归零是**经 RMI 回调**写入的，晚于队伍对象被移除，
所以必然存在"玩家数据里还记着队、但 `SwornTeamInfos.getSwornTeamInfo(...)` 返回 null"的窗口。
`getSwornInfo` 对 `swornTeamId == 0` 有分支，但对"id 非 0 且对象为 null"没有 —— 直接解引用就 NPE。

**判据**：主服 `error` 日志里出现 `SwornTeamInfo.toView()`（或任何 `SwornHandler` 的
`getSwornTeamInfo(...)` 解引用）即命中；用上面的"请求数 − 响应数"缺口可以量化次数。

**已做的修复**（2026-09-22，`业务服工程` 的 `SwornHandler.java`）：
同一个根因在该文件里有 **7 处**直接解引用，全部补了 null 保护，
返回 `SWORN_TEAM_NOT_EXISTS(176013)`；`requestJoinSwornTeam` 那处改为让 null 参与判断
（玩家实际上没队，按"队里只有一个人"放行）。

**为什么是 `176013` 而不是 `176005`**：`176013` = "你的 `swornTeamId` 指向一个不存在的队"
（退队只生效了一半），`176005` = "你本来就没队"。压测端 `awaitTeamGone` 靠这个区别判断
退队是否真的生效 —— 若这里回 `176005`，脚本会立刻认为退队成功，
而服务端 `swornTeamId` 还没归零，下一次 `80_2` 就会拿到 `USER_ALREADY_IN_TEAM`。

**生效条件**：产品代码，**必须重新构建 `业务服工程` 并重启主服**。
重启前 `target\classes` 里还是旧 class，现象不变（仍是 10 秒超时）。

**验证（2026-09-22 10:39 重建重启后，已通过）**：
判据是"`80_0` 请求数 − 响应数"这个缺口。

| | `error` 里 NPE | `80_0` 请求 | `80_0` 响应 | 缺口 | 客户端超时 |
|---|---|---|---|---|---|
| 修复前（09:30，10 玩家） | 16 | 438 | 422 | **16** | 有（2 个玩家 10s） |
| 修复后（10:40，10 玩家） | +0 | +564 | +564 | **0** | **0** |
| 修复后（10:43，10+30+100 三档） | +0 | **+3230** | **+3230** | **0** | 100 档有，原因是登录风暴 |

⇒ **3230 次 `80_0` 零异常、零缺口**；`sworn-write` 10/30 档判定由"不干净（超时 2）"变成 **clean**。

### 六·一·四·一、修复之后：`176013` 在**建队阶段**也会出现（压测端必须认它）

**什么时候会遇到**：服务端改成回业务码之后，跑 `sworn-write` 会看到

```text
IllegalStateException: 等待小队生效时拿到非预期返回码 176013（cmd=80_0）
```

**为什么**：`176013` 有两个来源，都是"正在生效"的中间态：

- **建队刚受理**：跨服回调已经把 `swornTeamId` 写到玩家身上，
  但队伍对象还没注册到本地 `SwornTeamInfos`（此时 `awaitTeamUsable` 正在等）；
- **退队刚生效**：队伍对象已移除，但 `swornTeamId` 还没被回调归零（此时 `awaitTeamGone` 正在等）。

**后果（踩到了）**：`awaitTeamUsable` 原来只认 `176005`，把 `176013` 当"非预期返回码"立刻抛错，
10 玩家一轮**掉 4 个玩家**、整档被判成前提类退化。

**做法**：等待类方法要认**所有表示"还没生效"的码** —— 现在 `awaitTeamUsable` 对
`176005` 与 `176013` 都继续等（重试预算不变，仍然有界）；用尽后把**最后一次返回码**带进异常消息。
`awaitTeamGone` 只认 `176005`（只有 `swornTeamId` 真的归零，下一次建队才不会拿到
`USER_ALREADY_IN_TEAM`），它靠"其它码一律继续等"天然覆盖 `176013`。

**判据**：加了新的业务返回码之后，**先搜压测端的等待循环有没有把它当失败** ——
`grep -n 'USER_NOT_IN_TEAM\|TEAM_NOT_EXISTS' src\main\java\...\fleet\sworn\SwornTeamOps.java`
（返回码常量本身在 `fleet.sworn.SwornProtocol`）。
把"正在生效"当失败，会把服务端的一个中间态伪装成"服务端出错"，而且现象是**立刻掉队**（不是超时），
比 NPE 时代更难看出来源。

**注意不要误判成回归**：修复前同一状态是"NPE + 10 秒超时"，现象同样是掉队，只是看不到原因。
所以这是**把不可见的失败变成可见的失败**，不是新引入的问题。

## 六·一·一、`80_16` 成功路径不写 `resultConst`（服务端不一致，压测端适配）

**什么时候会遇到**：脚本用 `exchangeExpect(cmd, fill, "resultConst", 1)` 校验 `80_16`
（获取可邀请成员）时，**所有玩家**都被判成 `cmd=80_16, resultConst=0` 业务失败，
业务成功率被压到 ~67%，看起来像服务端坏了。

**根因**：`SwornHandler.getRecommendSwornUsers`（80_16）的**成功路径只写 `recommendList`，
不写 `resultConst`**；失败路径才写。同文件其它处理器（`getSwornInfo` 等）成功路径都写
`ResultConst.SUCCESS`，所以这是那一处的不一致。真实客户端读的是 `recommendList`，不会因此失败。

**做法**：改压测端而不是改服务端 —— 压测端要复刻**客户端**的判定，
否则量到的是"脚本的口径"而不是"服务端的负载"。用
`VirtualPlayer.exchangeExpectIfPresent(cmd, fill, "resultConst", 1)`：
判定是 `hasValue(resultField) && resultConst != successValue`，即**字段在场且不是成功值才算失败**。

- **不能**直接换成不校验的 `exchange`：那会把失败路径真的写进去的 `176005` 也当成功，
  是"静默吞掉失败"（本工程明令禁止）。
- 成立前提：解码后的响应 `hasValue` → `ReadOnlyProtobufMessage.hasValue` →
  `DynamicMessageUtil.hasField`，语义是"该字段出现在报文字节里"，所以"没写"与"写了 0"能区分。
- 回归用例成对：`PlayerFleetTest#recommendWithoutResultConstIsNotAFailure`（放宽缺失）
  与 `#recommendWithErrorResultConstIsStillAFailure`（守住在场即失败）；
  替身服务器 `StubGameServer.swornRecommend(codec, omitResultConst, resultConst)` 复刻两种形状。
  敏感性验证 1:1（还原成 `exchangeExpect` 后前者失败，报的正是真服那个现象）。

**推广规则**：**校验返回码前先确认"这个命令的成功路径到底写不写返回码"**。
同一个 handler 类里不同命令的写法可能不一致，照抄隔壁那条就会踩到。

## 六·二、队名生成：字母表必须与词库零冲突，且盐要影响每一位

**什么时候会遇到**：任何要服务端校验名称的脚本（建队、改名、起昵称）。

**踩到的两件事，都修了**：

1. **字母表与词库冲突**：旧字母表 `0123456789abcdefhijklnoprstuwyz`（31 字符）能拼出
   `common_conf/text/forbidden_words.txt`（55402 条）里的 **1900 条**，其中包括 `OO`
   （队名 `Tdra7oo` 命中的就是它）和 `ri`（`Tbri7oo` 命中的是它）。
   实测拒绝率 **14.8%**（30 万次随机采样）—— "10 个玩家 × 5 次换名全被拒"不是运气差。
   判定实现是 `TextValidator_Dictionary`：以 `Character.toLowerCase(text.charAt(i))` 做首字符索引，
   再用 `keyWord.equalsIgnoreCase(...)` 比较，**大小写不敏感**（所以 `OO` 命中 `oo`），
   且循环上界是 `i < len - 1`（最后一个字符不能作为匹配起点）。
2. **盐没有扩散到每一位**：旧实现先取低位、并把低位放在名字**前面**，
   于是 `salt` 只改开头几个字符，结尾几位来自 `hashCode` 的高位、对所有 `salt` 完全相同。
   恰好命中的是结尾的 `oo` → 换名重试也只能换出一模一样的后缀，**重试次数再多都没用**。

**现在的做法**：字母表 `27dklstuz`（9 字符，含前缀 `T` 用的 `t`），
与词库**逐条穷举零冲突**；生成时每位先跑一次 splitmix64（`mix64`），让 `salt` 扩散到每一位。
代价（可选字符少、名字重复度高）是免费的：服务端建队路径**没有任何重名校验**
（`SwornHandler.createSwornInfo` → `processUserCreateSwornTeamAsync` 直接建），名字只是展示用。

**为什么字母表不能靠"多试几次"兜底**：14.8% 拒绝率下 5 次全败只有 0.007%，
但真实发生的是**每个玩家都全败** —— 因为盐没扩散。两个问题必须一起修。

**守住它的用例**（都是"读真实词库做性质断言"，不是手写黑名单 —— 黑名单是穷举，
词库改一条就失效且失效时没人知道）：
- `BackdoorScriptTest#nameAlphabetCannotFormShortForbiddenWords`：字母表 + 前缀 `T` 拼不出
  词库里的任何一条（全长度，不只是 1~2 字符）；
- `BackdoorScriptTest#generatedTeamNamesAreNeverForbidden`：真实生成 200 个队名逐个查词库，
  判定逻辑是 `TextValidator_Dictionary` 的忠实复刻（含上面那两个容易漏的细节）；
- `BackdoorScriptTest#saltVariesEveryCharacterOfTeamName`：30 个 `salt` 下每一位都要出现 ≥5 种字符
  （旧实现下末尾位只有 1 种，必然失败）。

**失效条件**：字母表是与当前词库穷举得出的最优解（9 字符已是上限，由局部搜索验证）。
词库新增含 `2/7/d/k/l/s/t/u/z` 的短条目时，第一条用例会失败并列出冲突词 —— 那时重新求解字母表。

## 六·三、PowerShell 会把源文件写成带 BOM 的 UTF-8，javac 直接失败

**什么时候会遇到**：用 PowerShell 回写 `.java` 源文件（`Set-Content -Encoding UTF8`、
`Out-File`），Windows PowerShell 5.1 默认**带** BOM。

**后果（两层，第二层更阴）**：
1. `javac -encoding UTF-8` 报 `非法字符: '\ufeff'`，编译整体失败；
2. 更阴的是它会让**敏感性验证给出假通过** —— 编译失败后 `target/classes` 里还是旧类，
   用例照样"全绿"，于是你以为"缺陷没被用例覆盖"，其实是根本没编译进去。
   实测踩到：第一次敏感性验证就是这个假通过，第二次才拿到 1:1 结果。

**做法**：
- 回写源文件用 `[System.IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding($false)))`；
- 看到"`MAIN_EXIT`"之类的编译退出码时**不要把它丢进 `Out-Null`** ——
  编译失败必须当场看见，否则后面所有验证都不可信；
- 敏感性验证的正确姿势：改完先确认编译退出码为 0，再跑用例。
  用例没失败时要先问"是不是没编译进去"。

**守住的用例**：`OutputChannelTest#sourceFilesAreUtf8` 现在**两条断言**：
严格 UTF-8 解码 + **不带 BOM**。BOM 本身是合法 UTF-8（解码成 `U+FEFF`），
所以只靠解码发现不了它 —— 必须单独查前三个字节。

### 六·三·一、`@argfile` 里**引号内的反斜杠是转义字符**（2026-09-22 踩到）

**什么时候会遇到**：写一个新的 `javac @xxx-args.txt`（例如只想编译**一个**源文件来验证改动，
而不是走全量 `javac-main-args.txt`），并且路径用引号包起来。

**后果**：`-cp "<repo>\server\..."` 里的 `\c`、`\s` 会被当成转义序列吃掉，
javac 拿到的是一串**根本不存在的路径**，于是报**满屏**"程序包 com.上游.xxx 不存在"、
"找不到符号" —— 看起来像"依赖全丢了/源码坏了"，其实是 argfile 的写法错。
实测：同一个 argfile，加引号 → 412 行错误；去掉引号 → `exit=0`、0 行输出。

**做法**：
- argfile 里的路径**一律不加引号**（本模块现有的 `javac-*-args.txt` 全都是这个写法）；
- 代价是**带空格的路径没法写** —— 所以从别处（例如运行中进程的命令行）抄 classpath 时，
  先把含空格的条目剔掉。实测能剔的就一条：IDEA 的 `G:\Jetbrains\IntelliJ IDEA Ultimate\lib\idea_rt.jar`
  （编译期用不到）；
- 反例判据：如果一次"只编译一个文件"的验证出现**几十上百行**"程序包不存在"，
  先怀疑 argfile 写法，不要先怀疑代码。

**2026-10-15 又踩了一次（同一条坑，但现象完全不同）**：`java @args.txt` 里给 `-cp` 的值加引号 ——
`-cp "target\test-classes;target\classes;G:\apache-maven-3.9.9\repository\..."` 里的 `\a`
被当成转义序列吃掉（变成 `G:apache-maven-3.9.9\...`），于是 java 报
`错误: 找不到或无法加载主类 com.zyd.game.windowbench.tools.RunOwnEngineBaseline`
（`ClassNotFoundException`）—— 看起来像"类没编译 / classpath 没拼对"，其实是引号。
实测对照（同一份 argfile、只改引号）：值带引号（`-cp` 同行或分行都一样）→ 找不到主类；
**值不带引号（`-cp` 与值分两行）→ 正常跑起来**。
判据：`java @argfile` 报"找不到主类"而 `Test-Path target\test-classes\...\Foo.class` 是 True 时，
先看 argfile 里的引号，**不要**先去怀疑编译或依赖。

**顺带一条有用的做法**：验证**服务端产品代码**（`业务服工程`）改动能编译，
不必跑 maven —— 从**运行中的服务进程**取 classpath 即可：
```powershell
$cl = (Get-CimInstance Win32_Process -Filter "ProcessId=<主服PID>").CommandLine
$i  = $cl.IndexOf('-classpath'); $s = $cl.IndexOf('"', $i)
$cp = $cl.Substring($s+1, $cl.IndexOf('"', $s+1) - $s - 1)
$cp = ($cp.Split(';') | Where-Object { $_ -notmatch ' ' }) -join ';'   # 剔掉带空格的
# 再把 -d <临时目录> / -nowarn / -encoding UTF-8 / -cp <$cp> / <单个源文件> 写进 argfile（不加引号）
```

它拿到的是**这个进程真实在用的那套依赖**，比手工拼 classpath 可靠；
`-d` 指向临时目录，不会污染 `target\classes`。

## 六·四、发行包：这个工具要能拷到别的机器（含 Linux）上跑

**当前状态（2026-12-01）**：发行包由 **`-Pdist`** 显式开启（`mvn -pl windowbench -Pdist -DskipTests package`），
默认构建仍不产出 —— 它需要 proto 产物，而干净检出上没有。已在 WSL（真实 Linux 内核）验证：
解压后脚本可执行、`fleet --dry-run` 正常、proto 按发行根定位成功；
证据 `platform-results/2026-12-01_t08-wsl-correctness-and-dist/`。

**什么时候会遇到**：不在 IDE 里用，而是 `mvn -Pdist package` 打成包拷到别的机器（通常是 Linux）上跑。

**做法**：产出 `target/` 下的 `windowbench-1.0.0-dist/`（目录）+ `.tar.gz` + `.zip`。布局：
`bin/`（本模块 class）+ `lib/`（全部依赖）+ `proto/`（PB 产物）+ `scenarios/`、`targets/`
+ `config/` + `windowbench.sh`/`.bat`。详细用法见 README §10。

**五条必须记住的**：

1. **proto 产物要随包发出，并且运行时能自己找到**。
   原版里它们由 `业务服工程` 的 `generate-sources` 生成；本副本没有那个生成步骤，
   基准用的是自建测试样例（`tools/OwnEngineLaneProtocol` / `OwnEngineClaimProtocol` /
   `OwnEngineBroadcastProtocol`，描述符集合与 cmd 映射都自包含）。无论哪种来源，
   它们都**不在本模块的 jar 里**，所以要随包发出并在运行时按路径找。
   所以 `DistributionLayout` 按**本类所在位置**（`CodeSource`）反推发行根 ——
   `bin/` / `lib/` / `classes/` 三者的父目录 —— 再找 `<发行根>/proto/...`。
   用工作目录推是错的：使用者可能在任意目录执行 `/opt/windowbench/windowbench.sh`。
   **这三个目录名必须显式列出**，放宽成"任意目录的父目录"会在错误的位置找 `proto/`，
   那种失败比返回 null 难查得多。
2. **`config/msWorkspaceConfig.xml` 故意不随包发出**：它带数据库连接（含密码）。
   需要 `--zone=auto` 的人自己拷进 `config/`。这是有意的取舍，不是漏了。
3. **assembly 的错误几乎都是静默的**，所以有 `AssemblyDescriptorTest` 守着：
   - **XML 注释里不能有连续两个减号**：写 `--file=...` 这种命令行示例就会让解析失败，
     而报错要等 assembly 那一步（前面几分钟构建白等）。实测踩到，而且是**同一个坑第二次**
     （第一次在 `actor_runtime.xml`）；
   - **`<fileSet><directory>` 指向不存在的目录会被静默跳过**：实测指错一个路径，
     构建成功、包里没有启动脚本、**没有任何警告**。用例现在逐条检查目录存在性；
   - 启动脚本在位且真的被打进包；包内路径与 `DistributionLayout` 常量一致（打包侧与运行侧的接口）；
   - 必须产出 `tar.gz`：**zip 不保证保留 `.sh` 的可执行位**（Linux 上变 `Permission denied`），
     实测 tar.gz 里是 `-rwxr-xr-x`。
4. **`.sh` 必须是 LF，否则 Linux 上根本起不来**（2026-12-01 实测，阻断级）：
   CRLF 让 shebang 变成 `#!/bin/bash\r`，执行报
   `bash: ./windowbench.sh: /bin/bash^M: bad interpreter: No such file or directory`，
   而包内容、jar、权限位看起来全都正常。`game-platform/.gitattributes` 钉了 `*.sh text eol=lf`；
   守卫是 `AssemblyDescriptorTest.linuxLaunchScriptUsesLfLineEndings`（按磁盘字节查 CR）。
   **同一缺陷在 `mainserver/src/main/dist/mainserver.sh` 也存在过**（85 行全 CRLF），
   由 `mainserver` 的 `SourceHygieneTest` 同口径守着。
5. **脚本只做"定位根 + 拼 classpath + 转发参数"**：参数解析与默认值全在 Java 里。
   两边各写一份必然漂移（这里补了默认端口、那边没补，行为就不一样了）。

**构建环境上的两个坑**（不是本模块的问题，但会挡住打包）：

- **`junit` 版本**：父 pom 钉 **4.12**，`Assert.assertThrows` 是 **4.13** 才有的。
  在 IDE 里"能编译"是因为本模块原来没声明 junit、版本由传递依赖决定恰好命中 4.13.2；
  `mvn package` 用 4.12 → 测试编译失败。已修：本模块显式声明 junit（继承 4.12），
  需要 `assertThrows` 的地方用测试树里的 `Throws` 助手（签名与 JUnit 4.13 一致）。
  **推论（比这一条更值钱）**：**别用"手工拼 classpath 跑用例全绿"去证明"用 Maven 也能过"** ——
  两者解析出的依赖版本可能不同。实测就是这么漏掉 `上游基础框架工程` 的编译失败的。
- **Maven `settings.xml` 的 `localRepository` 混进了不可见字符 U+202A**：
  现象 `Could not create local repository at <cwd>\?G:\...\repository`；
  `-Dmaven.repo.local=` 在命令行上不生效，用 `MAVEN_OPTS` 环境变量可以。
  根治是重新手打那一行路径。

**离线构建的额外限制**：`业务服工程` 的 `generate-sources` 用 `maven-scm-plugin` 从 SVN
检出 proto 源码，离线必然失败；若目标服正在运行、`target/generated-sources/proto` 被占用，
还会报 `Cannot remove ...`。所以**完整 `mvn package` 要在有网络、目标服未运行的环境上做**。
本模块的 assembly 描述已用"指向真实产物的临时工程"单独验证过（布局与可执行位都核对过）。

