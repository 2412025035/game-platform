# windowbench 文档：留底、指标与生产配置

> **2026-12-29 重写**：原文中绑定具体业务服的历史故障取证与修复记录已归档到
> `archive/module-docs/windowbench/03-results-and-config-legacy.md`，本文只保留现行口径与通用排障方法。
> 章节号（§三、§四、§五、§六·三·一 …）保持不变，便于其它文档里的交叉引用继续有效。

## 三、结果必须落盘留底

任何基准/压测的执行都要写文件，不能只打印到控制台。理由：结论要能回看、能对比、
能作为配置决策的依据；控制台输出会随会话消失。

一次运行 = 一个目录（结果根目录下的 `<时间戳>-<命令>/`；默认根为 `windowbench/results/`，
可通过 `--out` / `--results` / `fleet.xml` 的 `<results directory="..."/>` 改写），至少包含：

| 文件 | 内容 | 为什么单独一份 |
|---|---|---|
| `meta.txt` | 时间、完整命令与参数、工作目录、核数、JVM/OS、虚拟线程并行度、**日志设施状态、控制台编码** | 换机器/换版本的差异只能从这里看出来 |
| `report.txt` | 完整控制台输出（含子进程） | 复盘现场 |
| `report.html` | **给人看的自包含报告**（Vue 渲染，需启用 JS；中/英双语 + 明暗主题）：概览卡片 + 逐列注解的结果表 + 结论 + 适用前提 + 指标词典 + 跨运行趋势 | 只给列名与数字，读的人只能靠猜；指标解释必须写在报告里 |
| `results.tsv` | **每次测量一行**（机器可读，带表头） | 能直接排序、画曲线、跨次合并 |
| `steps.tsv` | 流程事件：阶段、停顿、`run` 开始、断言通过/失败（带表头） | 与 `results.tsv` 分开，否则数字表没法直接用 |
| `conclusion.txt` | 结论 + 断言明细 + **适用前提与已知局限** | 数字脱离前提就会被误用 |
| `fleet.tsv` | 舰队压测每个档位一行（仅舰队模式）：玩家数、吞吐、分位延迟、超时、断连、判定 | 列含义与 Actor 窗口表不同 |
| `capacity.tsv` | 承载量结论（仅舰队 `--sweep`）：实测边界、退化起点、建议承载量 | 扫描结论单独可读 |
| `moduleAdvice.tsv` | 模块额度建议（仅 `advise`）：模块、目标 QPS、理论额度、实测拐点、建议额度等 | 建议需要留底评审 |

另外维护跨运行汇总（在结果根目录下）：
- `history.tsv` —— Actor 窗口/场景类结果（`results.tsv` 的同构累积）
- `fleet-history.tsv` —— 舰队压测每轮一行
- `capacity-history.tsv` —— 每次扫描的承载量结论

**趋势类表必须带上"测的是什么负载"**：`history.tsv` 的 `profile`（lane，取
`NORMAL` / `CRITICAL` / `BEST_EFFORT` 或自定义 lane）与 `adapter`（真实适配器类名 /
`内置模拟负载`）两列是**必需**的，由 `PlanFactory.profileName()` / `adapterName()` 统一产出
（命令行与场景编排共用，别各写一份）。同样是窗口 512、actor 2000，不同 lane 或不同适配器/负载的
数字不可比；少了这两列，跨运行的表就分不清行与行的差别（负载身份过去只写在 per-run 的 `meta.txt` 里）。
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
- **异步日志会在退出时丢最后几条**：`shutdownTimeout` 设成非 0，并且 `RunRecorder.close()`
  在恢复流之前调 `BenchLog.drain(500)` —— 否则日志会出现在收尾行之后或直接消失。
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

6. **"成功率"必须分清传输层还是业务层**（实测踩到）：舰队报告一度同时输出
   `请求总数 110（成功 110）`、`成功率 100.000%`、`协议错 / 业务 : 0 / 100` ——
   三个数放在一起是矛盾的，读的人会得出"这一轮跑得很好"的**反向结论**。
   根因：`VirtualPlayer.exchangeRaw` 在"传输 + 解码成功"时就记了一次成功，而业务返回码是在
   `exchangeExpect` 里才校验的，于是被拒的请求**同时**进了 `successes` 和 `businessErrors`。
   现在两个口径分开写：
   - `transportSuccessRate()` —— 收到成功响应 / 请求总数，只说明网络与编解码没问题；
   - `businessSuccessRate()` —— 业务码被接受 / 请求总数（`1 − 全部失败数 / 请求总数`），
     **判承载量看这个**。
   同一轮实测对照：传输成功率 `100.000%`，业务成功率 `9.091%` —— 后者才是"每个玩家第一条
   业务就被拒、整轮负载没成立"的真相。回归用例 `FleetMetricsTest`。
   推广规则：**任何一个"率"，都要能回答"分子扣掉了哪些失败"**；答不上来就说明口径没定义清楚。

7. **分段口径必须写清**：舰队报告把爬坡段与稳态段分开；吞吐/延迟用稳态段，登录铺开看爬坡段，
   整轮判定看全程（见 `windowbench/docs/01-principles-and-modes.md` §二·二 与
   `windowbench/docs/02-fleet-load.md` §二·九）。不要拿未分段的旧结果与分段后结果直接比较。

---

## 五、测试配置与生产的差异（必须在报告里说明）

### Actor 窗口 / 场景编排模式

- 每一步都 fork **独立 JVM**：`ActorRuntimeConfig` 是进程级单例，换窗口只能换进程；
- lane 窗口与类型 cap 的测试配置会临时覆盖目标 lane / actorType 的额度（测试窗口下给目标类型足够
  预算），因此 `sweep` / `moduleGate` 测的是框架调度容量，**不等于**生产上多类型共用同 lane 窗口的
  实际并发；评估生产效果要结合 `advise` 的分配结果与线上观测；
- 模拟负载的"服务时长"是基准自造的 IO/CPU，不含真实下游（DB/Redis）容量；
- 真实业务负载会**写真实数据**，必须用测试账号/测试库，并在报告里写明。

### 舰队压测模式

- **替身服务器 vs 真实服**：替身服务器回一条只要几百微秒，跑出来的吞吐**不代表真实承载量**，
  只用来确认工具链与编排是对的；
- **压测端也是被测对象的一部分**：虚拟线程调度、Netty 事件循环、直方图与计数都吃 CPU。
  压测机与游戏服同机时会互相影响 —— 要测服务端上限时尽量分机；
- **客户端指标看不到服务端余量**：要知道"还能不能再加"必须同时看服务端的
  `ActorRuntimeMonitor` 快照（CPU/内存/邮箱水位）。客户端指标只能告诉你"玩家有没有受影响"；
- **`loginSpanMillis` 暴露压测端自己的连接上限**：如果峰值在线达不到配置的玩家数，
  说明是压测端先到顶了，此时任何"承载量"结论都不成立；
- **账号必须每轮唯一**（`accountPrefix` + 运行戳 + 序号）或使用账号池固定号复用；账号重复会被服务端
  当成"已在同线"而拒绝登录，表现是"登录全失败"，很容易被误读成服务端承载不够。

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
（组件真名是 `peakRunning`）、`FleetConfig` 里跨包 `{@link FleetMain}` 没写全限定名、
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
- `sourceFilesAreUtf8`：所有源文件必须是合法 UTF-8，且**不带 BOM**。
  **实测踩过**：用 PowerShell 的 `Add-Content` 往 Java 源文件追加一行（它按控制台代码页写），
  文件立刻不再是合法 UTF-8 —— 而且**照样能编译**（乱码落在字符串字面量里），
  只是报告的中文全变成问号。这类缺陷只有在"读回来按 UTF-8 严格解码"时才暴露。
  BOM 本身是合法 UTF-8，必须单独查前三个字节。

两条都做过敏感性验证（1:1）：临时加一处 `System.out.println` → 第 1 条失败且只失败这一条；
把某个源文件按 GBK 追加字节 → 第 2 条失败并**报出文件名**。验证完即还原。

额度建议的关键不变量（如"窗口不够时按负载性质决定谁被削"、"同一个上限只有一处定义"）同样由
`ModuleAdvisorTest` / `ModuleTargetsTest` 等用例守住；改动模块额度算法时若只有部分断言失败，
要检查是否还有一份口径定义没被覆盖。

**单位陷阱（踩过，值得记）**：`ModuleAdvisor` 里 `serviceSecondsOf()` 返回**秒**，
而 `Advice.serviceMillis` 是**毫秒**；局部变量原来叫 `serviceMs` 却装的是秒。
加"并发需求 = λ × S"时直接把它当毫秒用，需求算出来小 1000 倍
（5ms 的服务时长被当成 0.005ms），4 条用例同时失败。已把变量改名为 `serviceSeconds`，
并让 `Advice` 的字段名带单位（`serviceMillis`）。教训：**跨单位传递时，变量名与字段名都要带单位**。

---

## 六、临时放宽服务端配置来压测：必须备份、留底、还原

**先看这一条**：如果门槛能用**测试数据/账号准备**（升级、推主线、清残留状态等）满足，
就不要改共享配置。数据准备只改测试账号、不碰共享配置、不用重启、不用还原。下面的四步流程
只在"没有别的办法"时才用（例如某个门槛没有对应的准备手段、或要压的正是"门槛生效时"的行为）。

**什么时候会遇到**：压测脚本依赖的业务在目标服上没开放、或有等级/条件门槛、或名称触发校验。
典型返回码只是线索，具体含义与门槛位置以目标业务配置为准：

- 业务未开放 → 查 `business.xml` 里该 `BusinessType` 的 `levelOpenId` / `chapterOpenId`；
- 模块级条件不满足 → 查模块自己的 KV/XML 配置；
- 名称被拒 → 查屏蔽词库或文本检查配置。

**查门槛时别把 define id 当数值**（踩过）：`business.xml` 里类似
`<Business id="..." levelOpenId="56" chapterOpenId="61"/>` 的 `56`/`61` 是 **define 的 id**，
真实条件要去同一份文件里查那两个 define（例如
`<LevelOpen id="56" majestyLevel="12"/>`、`<ChapterOpen id="61" mainFbProgress="1#3"/>`）。
一度把 56 记成"等级要 56"写进了留底，所以这里明确写出来。

**这些文件是共享玩法配置，不是压测开关** —— 任何重新构建/发布并用到它的环境都会受影响。
所以改动必须走固定四步（都做过一遍，照抄即可）：

1. **先定位限制在哪**，别猜：按业务配置和实现确认是哪个条件、服务端实际读的是哪个文件
   （配置路径常由启动参数 + 工作目录叠加决定，不能只看源码里的相对路径）。
2. **改前备份两处**：就地 `配置文件.YYYYMMDD-bak` + 留底目录
   `<结果根目录>/<时间戳>-<改动名>/<配置文件>.orig`；并做校验：逐行 diff 只应有一行不同、XML 能解析。
3. **留底写清五件事**：改了什么、为什么、依据（文件:行）、影响面、**还原命令**；
   验证判据与实测结果写进同一个目录的 `conclusion.txt`。
4. **改完必须重启游戏服**（配置是启动时加载的单例），**测完必须还原并再重启**。
5. **还原同样要留底**：逐字节校验（哈希比对就地备份与留底原件三方一致）、记录还原时间与结论，
   并**回改原记录**里"当前未还原"这类会过期的表述 —— 否则下一个人读到的状态是错的。

**⚠ 还原"做了"不等于"生效了"**（实测踩到）：配置是启动时加载的单例，仓库里没有重载入口。
还原当天如果有一个进程是在配置被放宽**之后**启动的，它内存里仍是放宽后的值。
所以：还原后必须重启，且**不要**为了"让还原生效"去杀别人的调试会话（那是破坏现场；正确做法是记录状态、
由人决定何时重启）。判断"当前跑着的服加载的是哪一版"最省事的办法：看进程启动时间与配置文件的修改时间谁更晚。

## 六·一、日志与配置取证：业务拒绝在 `debug`，服务端异常才在 `error`

**什么时候会遇到**：脚本报告里写着"失败原因"，去服务端找 `error` 日志却一条都没有，
于是怀疑"日志没打/服务没连上/看错环境"。

**判据**：服务端日志通道通常分工如下 —— **业务返回码只进 `debug`，永远不进 `error`；
只有抛异常才进 `error`**：

| 要找的东西 | 去哪找 | 匹配串 |
|---|---|---|
| 业务返回码 | `debug/debug` | `resultConst":<码>` |
| 请求/响应明细 | `debug/debug` | 对应 `cmd=...` 的请求/响应行 |
| 服务端异常（NPE 等） | `error/error` | 异常类名 / 业务类方法名 |
| 登录、启动、模块登记 | `info/info` | 模块/额度登记等 |

**三个读法坑**：
1. `error` / `warn` / `info` / `debug` 这几个**当前**日志文件**没有 `.log` 后缀**，
   当天不会有按日期命名的当前文件（滚动时被换下去的旧文件才带日期）。
2. 用裸数字搜 `warn` 会命中无关字段（如某条 id）；必须带上下文（`resultConst":<码>`）。
3. 正在被服务进程独占写入的文件可能无法整文件读取；用支持共享读的工具（如 `Get-Content` /
   `Select-String`）或先拷贝再读。

**"请求数 − 响应数 = 异常数"这个判据很好用**：
在 `debug` 里数某 cmd 的请求行与响应行，缺口就是"服务端抛异常、一个字节都没回"的请求数 ——
客户端会表现为**等满超时才失败**。注意响应类名可能随协议层重构变化，匹配串要按当时版本取。
同样的思路也适用于配置与回调问题取证：先确认"调用点是否存在 / 进程是否加载了修复版 class /
日志设施是否真的在写"，再下结论；不要把确定性缺陷伪装成"等久一点就好"或依赖无日志推断成功。

## 六·二、名称生成：字母表必须避开词库，且盐要扩散到每一位

**什么时候会遇到**：压测脚本要生成会被服务端校验的名称（建队、改名、起昵称）。

要记住两条通用教训（都踩过）：

1. **字母表与词库冲突**：随机拼出的名称可能命中屏蔽词/敏感词库，拒绝率可能高达百分之十几；
   并且服务端的匹配可能大小写不敏感、还有长度/边界细节。不要靠"多试几次"兜底 —— 应选一个
   与词库逐条穷举零冲突的字母表，并用"读真实词库做性质断言"的用例守住（词库新增条目时用例失败
   并列出冲突词），而不是手写黑名单。
2. **盐没有扩散到每一位**：如果生成算法把 salt 只作用在名字前几位，后缀对所有 salt 完全相同；
   恰好命中敏感后缀时，重试多少次都换不出可用名字。做法是每一位先做充分混合（如 splitmix64），
   并用"多个 salt 下每一位都出现多种字符"的性质用例守住。

这些是纯算法性质，不依赖具体业务：把字母表合法性、生成结果不命中词库、salt 影响每一位写成单测，
比在压测报告里看到一堆业务拒绝再回头猜原因便宜得多。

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

### 六·三·一、`@argfile` 里**引号内的反斜杠是转义字符**

**什么时候会遇到**：写一个新的 `javac @xxx-args.txt`（例如只想编译**一个**源文件来验证改动，
而不是走全量 `javac-main-args.txt`），并且路径用引号包起来。

**后果**：`-cp "<repo>\server\..."` 里的 `\c`、`\s` 会被当成转义序列吃掉，
javac 拿到的是一串**根本不存在的路径**，于是报**满屏**"程序包 com.上游.xxx 不存在"、
"找不到符号" —— 看起来像"依赖全丢了/源码坏了"，其实是 argfile 的写法错。
实测：同一个 argfile，加引号 → 412 行错误；去掉引号 → `exit=0`、0 行输出。

**做法**：
- argfile 里的路径**一律不加引号**（本模块现有的 `javac-*-args.txt` 全都是这个写法）；
- 代价是**带空格的路径没法写** —— 所以从别处（例如运行中进程的命令行）抄 classpath 时，
  先把含空格的条目剔掉（例如 IDE 自带的 `idea_rt.jar` 编译期用不到）；
- 反例判据：如果一次"只编译一个文件"的验证出现**几十上百行**"程序包不存在"，
  先怀疑 argfile 写法，不要先怀疑代码。

**2026-10-15 又踩了一次（同一条坑，但现象完全不同）**：`java @args.txt` 里给 `-cp` 的值加引号 ——
`-cp "target\test-classes;target\classes;G:\apache-maven-3.9.9\repository\..."` 里的 `\a`
被当成转义序列吃掉（变成 `G:apache-maven-3.9.9\...`），于是 java 报
`错误: 找不到或无法加载主类 ...`（`ClassNotFoundException`）—— 看起来像"类没编译 / classpath 没拼对"，
其实是引号。实测对照（同一份 argfile、只改引号）：值带引号（`-cp` 同行或分行都一样）→ 找不到主类；
**值不带引号（`-cp` 与值分两行）→ 正常跑起来**。
判据：`java @argfile` 报"找不到主类"而 `Test-Path target\test-classes\...\Foo.class` 是 True 时，
先看 argfile 里的引号，**不要**先去怀疑编译或依赖。

**顺带一条有用的做法**：验证服务端产品代码改动能编译，不必跑 maven ——
从**运行中的服务进程**取 classpath 即可：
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
解压后脚本可执行、`fleet --dry-run` 正常、proto 按发行根定位成功。

**什么时候会遇到**：不在 IDE 里用，而是 `mvn -Pdist package` 打成包拷到别的机器（通常是 Linux）上跑。

**做法**：产出 `target/` 下的 `windowbench-1.0.0-dist/`（目录）+ `.tar.gz` + `.zip`。布局：
`bin/`（本模块 class）+ `lib/`（全部依赖）+ `proto/`（PB 产物）+ `scenarios/`、`targets/`
+ `config/` + `windowbench.sh`/`.bat`。详细用法见 README §10。

**五条必须记住的**：

1. **proto 产物要随包发出，并且运行时能自己找到**。
   原版里它们由外部业务服工程的 `generate-sources` 生成；本副本没有那个生成步骤，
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
  两者解析出的依赖版本可能不同。
- **Maven `settings.xml` 的 `localRepository` 混进了不可见字符 U+202A**：
  现象 `Could not create local repository at <cwd>\?G:\...\repository`；
  `-Dmaven.repo.local=` 在命令行上不生效，用 `MAVEN_OPTS` 环境变量可以。
  根治是重新手打那一行路径。

**离线构建的额外限制**：外部业务服工程的 `generate-sources` 若需从版本库检出 proto 源码，
离线必然失败；若目标服正在运行、`target/generated-sources/proto` 被占用，还会报 `Cannot remove ...`。
所以完整 `mvn package` 要在有网络、目标服未运行的环境上做，或使用已生成的产物目录与 `-DprotoDescSetDirectory` /
`-DprotoMappingDirectory` 指向。
