# windowbench 手册 §2–§6、§8：单次命令、负载与场景编排、用窗口改配置

> **来源（2026-12-29 重组）**：原 `windowbench/README.md` §2–§6、§8，正文原样迁移，小节号沿用。
> 入口与目录见 `windowbench/README.md`；细节文档在 `windowbench/docs/01..05`，历史实验/旧版手册见 `archive/module-docs/windowbench/`。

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

## 8. 用测出来的窗口改配置

1. `sweep` / `calibrate` 给出推荐窗口；按 `windowFactor = ceil(窗口 / 核数)` 换算（命令会打印换算结果）。
2. **当前配置形态（2026-12-10 起）**：`actor/actor_runtime.xml` 只剩 `<Common>` / `<Lane>` / `<Type>`：
   - `<Common readyQueueCapacity="..."/>`（`actor-pool` 另支持 `sharedWorkerPoolSize` / `sharedWorkerQueueCapacity`）；
   - `<Lane name="NORMAL" windowFactor="32"/>`：`window` 与 `windowFactor` 恰好写一个，没有隐藏 32 倍下界；
   - 只给实测热点声明 `<Type name="..." cap="..."/>`，同一 lane 上 `Σ(显式 cap) ≤ 该 lane 窗口`；
   - 未知节点或属性（例如旧配置里的按模块额度字段）会在启动期直接失败，不会静默忽略。
   完整白名单、默认值与校验见 `docs/reference/user-guide/config-game.md` §3.5b 与 `actor-virtual` 的 `actor-key-rules.md`。
3. **观测与判据**：用 `-Dcom.zyd.game.actor.observe=true` 开启观测；按 `<Type>` 上报的 `denied`（本周期被 cap 挡回次数）判断 cap 是否偏小，`peak` / `denied` 在观测关闭时恒为 0（不代表没压力）。上报周期可用 `-Dcom.zyd.game.actor.modulePermitReportMillis=<毫秒>` 调整。
4. **`advise` 批量评估**：输入清单见 `windowbench/targets/example-modules.xml`（工具按历史习惯把被测 actorType 称为“模块”，输入 XML 仍写 `<Module>`）；输出可直接粘贴进 `actor_runtime.xml` 的 `<Type name="..." cap="..."/>` 片段，写的是分配后额度。它只做单模块独立实测，未计入模块间窗口挤占，“建议额度之和 ≤ 目标窗口”仍需人工满足。
5. **改配置前确认前提**：下游连接池能承接同等在途请求；不要把 `maxMessagesPerSchedule` 跟着放大；CPU / 下游瓶颈先量再决定。窗口、cap 与 `peak` / `denied` 的完整读法见 `windowbench/copilot-instructions.md` → `windowbench/docs/02-fleet-load.md`（现行 lane / `<Type cap>` 模型）与 `actor-virtual` 的 `actor-key-rules.md`。


---
