# windowbench 文档：留底、指标与生产配置

> **2026-12-29 重写**：原文中绑定具体业务服的历史故障取证与修复记录已归档到
> `archive/module-docs/windowbench/03-results-and-config-legacy.md`，本文只保留现行口径与通用排障方法。
> 章节号（§三、§四、§五、§六·三·一 …）保持不变，便于其它文档里的交叉引用继续有效。


> **LLM 导航（2026-12-29 重组，LLM 先读）**：本文件是入口（§三 结果留底、§四 测量口径 + 目录）；其余章节拆到 `windowbench/docs/results-and-config/`，小节号沿用原文。
>
> | 章节 | 文档 | 内容 |
> |---|---|---|
> | §三–§四 | 本文件 | 结果必须落盘留底、测量口径 |
> | §五–§六 | `windowbench/docs/results-and-config/config-diff.md` | 测试配置与生产的差异、临时放宽服务端配置的备份/还原 |
> | §六·一–§六·四 | `windowbench/docs/results-and-config/ops-gotchas.md` | 日志与配置取证、名称生成、BOM 编码、发行包 |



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
   `windowbench/docs/fleet-load/switches.md` §二·九）。不要拿未分段的旧结果与分段后结果直接比较。

---
