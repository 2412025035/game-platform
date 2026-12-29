# windowbench 文档：舰队负载、Actor 额度与脚本

> **2026-12-29 重写**：原文中绑定具体业务服与业务脚本的历史实测已归档到
> `archive/module-docs/windowbench/02-fleet-load-legacy.md`，本文只保留现行通用能力、判据与踩坑记录。
> 章节号（§二·四、§二·七·八 …）保持不变，便于代码注释与其它文档里的交叉引用继续有效。

## 二·四、按 lane 与类型 cap 分配 Actor 额度（`<Lane>` / `<Type>` + `advise`）

> 现行执行资源模型是 **lane**（`CRITICAL` / `NORMAL` / `BEST_EFFORT`，可扩展自定义 lane），
> 旧版的全局 profile 与 `<Module>` 节点均已删除；完整配置说明见 `docs/reference/user-guide.md` §3.5b
> 与 `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`。

**为什么需要按类型分配**：框架给每个 lane 一个窗口（同时可执行的消息片数），同 lane 上所有类型默认共享
这个窗口；高频极短的消息和低频含 DB/RMI 等待的消息对并发额度的需求差一个数量级。如果全部共用一个数字，
结果必然是"有的类型在排队、有的在浪费额度"。所以框架在 lane 窗口之上提供**可选的类型级 cap**：

- `actor_runtime.xml` 的 `<Lane name="..." window="N"/>` 或 `windowFactor="K"` 定义每个 lane 的窗口，
  `window` 与 `windowFactor` 恰好写一个；
- 可选 `<Type name="actorType" cap="N"/>` 只给实测热点声明 cap。**没写 cap 的类型共享该 lane 的窗口，
  不参与 cap 预算求和**；同一 lane 上所有显式 cap 之和不得超过该 lane 的窗口，超了在登记期直接失败；
- 代码构造器里显式声明的 cap 优先于 XML，二者不同会打 WARN（避免"配置改了没生效"的幽灵）；
- cap 只约束"同时执行的消息片数"，不是吞吐上限。真正决定总量的是每个 lane 一个 dispatcher 线程、
  `maxMessagesPerSchedule` 与服务时长 —— 调大 cap/window 不能突破调度器与 CPU 的总量上限。

**怎么拿数据（两种独立证据）**：

1. **线上观测（推荐）**：打开类型额度观测后，框架周期性打印每个 actorType 的 cap 使用情况：
   ```
   <ActorTypePermit> actorType=example_team, lane=CRITICAL, cap=64, inFlight=64, peak=64, usage=100%, denied=812（本周期）
   ```
   - **不够** → 看 `denied`（本周期被 cap 挡回去的精确次数）且吞吐仍随 cap 上升；只有 `denied > 0`
     不足以支持加大（可能下游或 CPU 已到顶，加大只会让排队更长）。
   - **有富余** → 看 `peak`（本周期在管高水位）：`denied=0` 且 `peak >= 1` 且 `peak * 2 <= cap`
     才支持调小。`inFlight` 是瞬时采样，稀疏采样下可能长期为 0，不能用来判断；
     `peak=0` 只说明"真没流量"或"从未并发"，同样不能当成调小依据。
   - `usage` 是收尾/瞬时采样，可能为 0 而 `peak` 已贴近 cap；不要只看 `usage`。
2. **压测推算**：用 `advise` 扫 cap 拐点，再与 Little's Law 的理论需求取较大值。

**产出端**：`ClasspathLauncher single advise --targets=<模块清单.xml>`（`--profile` 选择被测 lane，
默认 `NORMAL`）：

- 清单（示例 `windowbench/targets/example-modules.xml`）根节点 `<Modules>` 写 `totalQps`（必填，
  来自业务埋点/线上统计）、`safety`（安全余量 %）、`window`、`permits`；每个 `<Module>` 写
  `name`、`qps` 或 `weight`、驱动它的 `adapterClass` / `adapterSource`（不写 = 用内置模拟负载）。
- 每个类型独立扫 cap，然后按两条证据取**较大者**作为需求：① 实测拐点（吞吐达峰值 95% 的最小 cap）；
  ② 理论需求 `λ × S × (1 + 安全余量)`。结果同时给出 `moduleAdvice.tsv` 与可直接粘贴进
  `actor_runtime.xml` 的 `<Type name="..." cap="..."/>` 片段。
- **它不猜 λ、也不自动改配置**：λ 必须由业务方给出，改生产配置要评审留痕。
- **没有多类型混压**：建议来自单类型独立实测，没有计入类型之间的窗口挤占；报告会明确写出
  `建议 cap 之和`、`Σ λᵢ×Sᵢ` 与窗口的关系，以及"哪个类型会被削到排队"的分配结果。
- 三个约束必须分开看：① 平均并发需求之和 `Σ(λᵢ×Sᵢ) ≤ 该 lane 窗口` 才是窗口够不够的判据；
  ② 单个类型需求不能超过窗口本身；③ 同 lane 显式 cap 之和有硬上限（登记期校验），
  但 cap 之和大于窗口只说明"不能同时到各自上限"，不等于窗口不够。

**`moduleGate`**：固定窗口、只改类型 cap，用来确认瓶颈是不是 cap。`--targetModule=<actorType>`
指定闸门加在哪个类型上；配了 `--adapterClass` 却没给 `--targetModule` 会直接失败，不会把额度
加到驱动模块上给出一条平的假曲线。判据同样是报告里"被测模块"行的 `denied` / `peak`，
不是吞吐曲线或 `peakRunning`。

**同一个数值口径只允许有一处定义**：例如"单类型 cap 上限 = lane 窗口"只能在一个静态方法里算，
`advise` 的截断与报告提醒都调它；两处各写一份会在改口径时静默漂移，报告自己和自己矛盾。

---

## 二·四·一、额度曲线的实测判据（`<Type cap>` 与窗口怎么定）

**触发条件**：要给 `actor_runtime.xml` 写 `<Type cap>`、调 lane 的 `windowFactor`，或者看到
`denied > 0` 就准备加大 cap。

- **短跑测到的是 JIT 预热，不是稳态**。同一配置下 `--messages` 太小（墙钟不足 5 秒）时，
  吞吐会被低估数倍（实测 20 万条约 36 万 msg/s，4000 万条约 174 万 msg/s，差 4.8 倍）。
  `BenchResult.warmupDominated()` 在墙钟低于 5 秒时给警报；定额度请让单档跑 20~30 秒。
- **`denied > 0` 不足以支持"加大"**：实测中 `denied` 在每个 cap 档位都可能非零，而吞吐早已到平台期。
  正确判据是 `denied > 0` **且** 吞吐仍随 cap 上升（两者冲突时以吞吐为准）。
- **吞吐到平台期也不等于 cap 够**：如果吞吐不再涨但 `denied` 仍持续 >0，说明瓶颈可能已转到 CPU /
  下游 / dispatcher，先查线程与 CPU 再决定加 cap 还是分流/扩容。
- **不要用瞬时 `usage` 判断富余**：收尾时在途接近 0，实测会出现 `usage=0%` 而 `peak=cap`。
- **单类型 cap 上限就是 lane 窗口**（不存在隐式的"窗口/分母"折算）；同一 lane 上显式 cap 之和
  不能超过窗口，否则登记期直接失败。给某个类型接近整窗的 cap 会挤掉同 lane 其它类型，这是取舍。
- **真正的总量上限通常是调度与 CPU**：每个 lane 一个 dispatcher 线程，按时间片调度邮箱；
  `maxMessagesPerSchedule` 控制单时间片最多消费多少条消息，调大会改变尾延迟与公平性，
  不要和窗口等比放大。`actor_runtime.xml` 的警告是认真的。
- **偏置方向**：用合成负载量的往往是"框架容量上界"，不含真实下游（DB/RMI）等待与落库；
  拿它调小业务 cap 是危险的。压业务类型请用真实适配器或线上观测数据。

---

## 二·六、要压到 Actor 必须用写型负载

**触发条件**：想用压测给某业务 actor 收集 cap 数据，却发现上报里该类型 `peak=0` 或 `denied=0` 恒成立。

**原因**：很多"读"接口直接走读模型/缓存，一条消息都不会进有状态 actor；只有会修改状态、进入
邮箱与执行队列的写路径才能压到 actor。判断某条协议路径是否会触发 actor，不能靠猜：看服务端
命令处理链，或在服务端日志 / 观测接口里确认目标类型真的有活动。

**做法**：

- 本模块内置脚本只有 `idle`（只登录并保持连接）。业务行为用两种方式接入：
  1. 实现 `com.zyd.game.windowbench.fleet.PlayerScript`，在启动时调用 `Scripts.register(...)` 注册，
     然后用 `--script=<name>`；`onLoggedIn` 做每个玩家一次的前置动作，`run` 跑每轮稳态；
  2. 用 `--scenario=<file.xml>` 写通用原语编排（见 §二·七），无需编译新脚本。
- 业务插件/适配器用于单次/批量 Actor 基准：实现 `load.LoadSource`（或通过 SPI 的 `prepare(plan)`
  注入计划），用 `--adapterClass=<类名>` 或 `--adapterSource=<源码路径>` 直接驱动；
  `single template` / `AdapterSkeleton` 可生成骨架。`--adapterClass=com.zyd.game.windowbench.load.SyntheticLoad`
  是内置模拟负载，只用于验证"装载 → 提交 → 许可 → 邮箱"链路本身。
- **`moduleGate` / `advise` 必须知道被测 actorType**：`moduleGate` 用 `--targetModule=<actorType>` 指定，
  `advise` 在清单里用 `name` 指定。配了适配器却没指定时 `moduleGate` 直接失败，避免闸门加在
  驱动模块 `windowbench` 上；`advise` 则按清单逐个类型扫描。
- **登录阶段重的脚本必须放大 `--stagger` 并看清 `峰值在线`**：一次性前置请求多、等待长时，
  小错峰会让登录与重试互相顶号。判据见报告：只要出现登录失败、峰值在线不足或耗时远小于配置时长，
  这一轮吞吐/延迟都不代表稳态，不能拿去当承载量。
- 先用替身服务器（`tools/RunFleetAgainstStub`）或 `--dry-run` 验证脚本编排与计数自洽，再指向真实服：
  这样"脚本写错"与"服务器扛不住"不会混成一个问题。

---

## 二·七、玩家行为编排：原语库 + XML（`--scenario`）

**要解决什么**：内置脚本只覆盖定型负载。想改命令参数、换顺序、多补几次调用或等一会儿时，
改 Java → 编译 → 重跑太慢，也容易让两版实现漂移。

**做法**：把"一个虚拟玩家能做的事"拆成**原语**，用 XML 排成树：

```
java @target\fleet-scenario-stub.txt        # 对着替身跑一遍（无需游戏服）
java @target\fleet-list-commands.txt        # 列出全部原语（清单来自注册表，不会与实现漂移）
```

- 包：`com.zyd.game.windowbench.fleet.cmd`
- 接口：`Command`（`execute` / `describe` / `commands`），组合原语 `SequenceCommand` / `RepeatCommand` /
  `SleepCommand`
- 注册表：`CommandRegistry`（`builtin()` 汇总；`register` 重名直接报错；`seal()` 把"启动阶段注册"
  变成可检查的事实）
- 通用原语（`CommandRegistry.builtin()` 的全部内容，属性用 `--list-commands` 与注册表校验）：
  - `send`：发协议请求；`cmd`、`expect` / `expectValue`、`expectIfPresent`、`setup`、`retries` /
    `retryOn` / `intervalMs`、`store` / `storeLong` / `storeString`；`<param name= value= [type=int|string|long|bool]/>`
    填请求字段
  - `repeat`：`times`
  - `sleep`：`millis`（只用于等协议可见性）
  - `when`：`role="leader|member"`，角色守卫
  - `publish` / `take`：跨玩家会合点（`channel`、`value` / `into`、`key`、`timeoutMs`）
- 每玩家内置变量：`account`、`index`、`group`、`role`、`zoneId`、`round`；本玩家变量可覆盖内置名。
- 加载器：`PlayerScriptXml`（根节点 `<player-script>`，可选的 `<group size="N"/>`，两段 `<setup>` / `<steady>`）
- 公共 XML 读入口：`com.zyd.game.windowbench.SecureXml`（XXE 策略 + DOM 遍历只有一份）
- **加一个新原语 = 加一个 `Command` 实现 + 一行 `register`**，不改执行器。业务动作建议优先用
  `send` + 参数/变量表达；确实需要强类型逻辑时实现 `PlayerScript` 或适配器。

### 一、业务原语必须复用已验证的逻辑，不能重写

同一个业务动作不要既在 Java 脚本里写一份、又在 XML 里重写一遍：两版都跑通后，同一个模块的两份数字
再也无法互相解释。可复用的业务语义应沉到 `PlayerScript` / 适配器里，XML 只负责编排顺序与参数；
公共等待、重试、返回码判定只有一处实现。

### 二、轮询等待必须走 `exchangeSetup`，不能走 `exchange`

**触发条件**：脚本里出现"连着发同一条请求、等某个状态落地"（`send` 的 `retryOn` 探测、
状态轮询）。

**后果**：`exchange` 会把每一次轮询记成一次**业务请求 + 传输成功**。于是一条"状态还没生效"
的预期内轮询会被算成成功请求：吞吐被等待次数抬高（**等得越久数字越好看**），业务成功率也被垫高。

**做法**：`VirtualPlayer.exchangeSetup(cmd, fill)` 走 `Counting.SETUP`，不计业务也不计登录，
**不校验返回码**（由调用方判定）；超时/断连/协议错照样记失败分类并抛出。
`SendCommand` 的重试口径是"**N 次探测（不计）+ 1 次收尾（必计）**"：
一条带 `retryOn` 的 `<send>` 恰好贡献 1 条业务请求，与重试次数无关。
`expectIfPresent` 用于"成功路径不写返回码、失败路径才写"的响应：字段在场且不等成功值才算失败，
不能直接换成不校验的 `exchange`（会吞掉真实失败）。

**判据**：`CommandScenarioTest#retryProbesAreNotCountedButTheFinalRequestIs`（线上 4 条请求 /
业务 1 条）、`#exhaustedRetriesSurfaceTheRealResultCode`；`PlayerFleetTest#shouldRunFleetAgainstStubServer`
里每玩家请求数由脚本显式发出，不受探测次数影响。

### 三、加载期就要报错，且必须列出可用项

拼错的元素名或属性名在静默忽略时表现为"这一轮压的东西不是我以为的"，而报告上一切正常。
所以：未知元素 → 报错 + 列出**注册表里**的全部原语；未知属性 → 报错 + 列出该元素的可用属性；
缺 `<steady>` / 段重复 / `retries` 没配 `retryOn` / 多写或不认识的属性 → 全部在**还没连服务端**时报错。
`<param>` 不给 `type` 且值不是整数 → 报错并提示补 `type="string"`（**不静默回退成字符串**）。

### 四、XML 注释里不能有连续两个减号

写示例命令时最容易踩（`--scenario=...`）。**实测踩过**：编排注释里写了 `--scenario`，SAX 直接报
`The string "--" is not permitted within comments.`。做法：注释里的选项名不要写前导减号，
命令行示例放 README 或 `.md`。细节见 §二·五 与 §六·四。

### 五、报告文本里的 `%n` 只对 `String.format` 有效

**实测踩过**：`FleetRun` 的爬坡建议把 `%n` 写进了 `out.append("...")`（不是 `String.format`），
报告里原样打出 `…请把 --rampUp 调到这个值左右%n`。做法：`append` 的字符串用 `\n`；
只有 `String.format` 的格式串才用 `%n`。判据：报告里出现 `%n` 就是漏改。

### 六、编排里的重复与节奏控制

`<repeat times="N">` 负责把子命令重复 N 次；需要"等一会儿再发"时用 `<sleep millis="..."/>`，
但它只应用于等协议可见性，不要用 sleep 模拟业务耗时。每轮之间的静止间隔由 `--think=<ms>` 统一控制，
避免写进 XML 后压测强度被悄悄降低。轮次状态可用 `${round}`（从 1 起）区分首轮与后续轮。

### 七、`--scenario` 与 `--script` 的关系

`--scenario` 加载编排并**注册进 `Scripts`**（于是 `PlayerFleet`、计划、报告、留底走的是与内置脚本
完全相同的一条路径），并把 `config.script` 指到场景名上。同时给 `--script` 时**显式 `--script` 优先**
（编排照样加载注册，只是这一轮不用它）。场景名与内置/已注册脚本重名会**直接报错**（静默覆盖会让人
以为在压内置脚本）。

### 八、测试稳定性与登录延迟直方图

`PlayerFleetTest#loginStaggerShouldActuallySpreadPlayers` 断言登录爬坡时间。历史上它曾在机器有负载时
偶发略低于阈值（同一代码复跑通过），所以先复跑；连续两次以上失败才当回归。阈值保留是为了判别力，
不要为了绿而盲目放宽。

`PlayerFleetTest#idleScriptShouldHoldConnectionsWithoutSpinning` 曾出现登录延迟样本少一条：
根因是登录延迟是全舰队唯一"多个玩家线程直接写共享直方图"的路径，而 `LatencyHistogram` 的
`counts[i]++` / `total++` 不是原子的。修法是 `FleetMetrics.loginOk` 用 `ReentrantLock` 串行化登录样本
写入（登录不在热路径）；`FleetMetricsTest#concurrentLoginSamplesAreNotLost` 守卫并发样本不丢失。
现在这条用例是确定性的，再失败就是真回归。

---

## 二·八、多玩家交互：分组、角色守卫与跨玩家会合

**要解决什么**：内置脚本里每个玩家彼此独立，表达不了"A 先创建、B 再加入"这类交互。
多玩家交互能力由三个通用原语提供，不绑定任何具体业务：

**跑法**

```
java @target\fleet-pair-stub.txt     # 有状态替身，不需要游戏服；结果里能看见配对与会合统计
```

`tools/RunFleetAgainstStub` 是通用演练入口，可用 `--scenario=<file.xml>` 指定多玩家编排。

### 一、协议事实必须按真实服务端守卫链写

不同业务的创建/加入/查询协议不同，排障时先确认三件事：

1. **响应里哪个字段承载跨玩家标识**：有的创建响应只返回成功码，标识要再读一次查询接口；
   读 int64 必须用 `storeLong`（`store` 走 `getInt`，读 int64 会**静默截断**，截断后的编号看起来仍然
   "像个正常数字"）。
2. **repeated 字段不能用 `hasValue` 判"在不在"**：protobuf 的 `hasField` 只对 singular 字段合法，
   对 repeated 调用会抛 `IllegalArgumentException`（不是返回 false）。正确读法是 `getList(...).isEmpty()`。
3. **异步受理要配重试**：如果服务端创建/加入是异步 RMI 回调，响应只代表受理；用 `retryOn` 等状态
   真正落地，并区分"仍在生效"与"真拒绝"的返回码。等待循环要认所有中间态，用尽后把最后一次返回码
   带进异常消息。

常见角色/状态守卫：只有创建者/队长能做管理请求；两个角色都必须满足前置条件（各自准备；
必要时清理残留状态）；双方必须处于同一区服等。这些应在编排里显式表达，让报告指出"前提不成立"
而不是伪装成容量问题。

### 二、机制：三样东西

| 原语 | 作用 |
|---|---|
| `<group size="N"/>` | 声明分组：`index / N` 是组号，组内第 1 人是 `leader`、其余是 `member` |
| `<when role="leader\|member">…</when>` | 角色守卫：子命令只在匹配的角色上执行 |
| `<publish channel= value= [key=]/>` / `<take channel= into= timeoutMs=/>` | 跨玩家会合点（**唯一**的跨玩家数据通道） |

- 角色由序号推出（不是"谁先登录谁当队长"）：序号确定，所以同一份编排跑两遍配对完全一样 ——
  这是容量结论可复现的前提。
- `key` 决定配对模型：`key="${group}"`（默认）是**确定性配对**；写死成别的值就是**抢单**
  （同一套实现，见 `Rendezvous` 的类注释）。
- `<take>` 的 `timeoutMs` 必填（必须为正）；等待方等的是"另一个玩家跑到某一步"，而对方可能永远
  跑不到。给默认值会掩盖这件事，无限等则会让整轮**静默卡死**。
- `<publish>` / `<take>` / `<when>` 都不发协议请求，所以不进吞吐与成功率；它们是编排机制，
  不是玩家行为。

### 三、判定：等超时是"前提问题"，不是容量问题

- 报告有 `── 多玩家交互 ──` 块：`会合点 : <channel> —— 发布 N / 取走 N / 等超时 M`。
- **判据只看「等超时」**：`发布 > 取走` 本身不是错（发布方可能先跑完而取用方还在等）。
- `waitedOut > 0` ⇒ `setupDegraded()` ⇒ **不是容量问题**：先把每一组配上对，再看承载量。
- 落单的组（玩家数不是组大小的整数倍）**不算错**，但 `CommandScenario.onRunStarted` 会在计划里点名，
  否则"发布 2 / 取走 1"会被读成"有玩家掉队"。
- `--sweep` 会复用同一份编排对象，所以每轮开始要 `rendezvous.resetCounters()`（不清就会把各档累加）。
  队列**不清**是刻意的：清队列会让"上一档遗留的值"变成"下一档的假成功"。

### 四、`--sweep` 与"脚本对象被复用"：报告必须在构造时快照

**触发条件**：`--scenario`（编排脚本）+ `--sweep`（多档位扫描）。

**后果**：多个档位共用同一份编排对象，而每档开跑时会 `resetCounters()`。`FleetRun` 若在**渲染时**
才回查会合点计数，第一档报告会显示第二档的数，且 `rendezvousWaitedOut()` 被第二档重置抹成 false，
"第一档配对失败"这个前提问题会静默消失；`CapacityReport` 在全部档位跑完后才下结论。

**做法**：`FleetRun` 在**构造时**把会合点状态快照成不可变列表，之后一律读快照 `rendezvousStats()`。
同一口径的先例是稳态窗口终点（`windowEndedAt` 必须在收尾等待之后立刻取）——凡是"活对象上的可变状态"，
报告都要在边界那一刻取值。

**判据**：`CrossPlayerScenarioTest#sweepTiersDoNotLeakRendezvousCountsIntoEarlierReports`。

### 五、验证

- `RendezvousTest`（9 条）：key 不串组、有界等待、计数、重置计数不清队列、积压视图。
- `CrossPlayerScenarioTest`（状态机替身）：配对按序号确定且两遍一致、等超时判成前提问题而不是容量
  问题、落单队长发布不算失败、多档位不串档。
- `PlayerScriptXmlTest`：`<group>` 解析与校验、未知角色报错、守卫内 cmd 仍进计划、`timeoutMs` 必填。
- 端到端可用 `tools/RunFleetAgainstStub --scenario=<file.xml>` 对状态替身跑通并查看"成员数分布"与会合点。

### 六、角色专属请求必须按角色分流

**触发条件**：多玩家编排的 `<steady>` 段对两个角色发同一条只有队长/创建者能做的请求。

**后果**：非队长玩家在稳态第一轮拿到权限拒绝码而掉队。报告失败原因只说"业务返回非成功码"，
会把人引去查服务端为什么拒绝；真相是编排让非特权角色发了专属请求。会合点那一块反而可能是干净的，
所以"跨玩家配对成功"与"角色权限分错"可以同时成立。

**做法**：管理请求用 `<when role="leader">` 包起来；只读自己状态或公共榜类的请求两人都发。
不同角色的请求密度不相等是业务事实，**不要**为了让数字对齐而给队员补假请求。
先用替换数据/状态替身的回归用例锁定各角色行为，再上真实服。

---

## 二·九、舰队压测的关键开关与环境天花板

**为什么单列一节**：实测下来，"看起来是服务端到顶"的原因里，大部分其实是这几个开关没配对或环境
天花板在生效。先看总表，再按需读下面每一条。

| 开关 / 事实 | 解决什么 | 代价 / 陷阱 | 判据 |
|---|---|---|---|
| `--accountPool` + `--accountCooldownMs` + `--provision` | 账号复用（不再每轮造新号） | 账号可能带一次性/残留状态；池文件要预先补号 | 取不到号 → 报告里"取不到账号" |
| `--maxConcurrentLogins` + `--loginRetryCooldownMs` | 登录风暴（同时大量建连/登录） | 换来单次登录延迟；重试冷却不足会自我顶号 | 登录失败率 / 10 秒内登录数 |
| `--stagger` | 登录错峰的起点间隔 | 只控起点，不控在途并发 | 实测爬坡时间与峰值在线 |
| `--rampUp` | 把登录爬坡与稳态承载分开出数 | 口径变化，跨轮次比较前必须对齐 | 报告里"稳态起点在线 x/y" |
| `TCPMaxConnLimitPerIP` | **环境天花板，不是工具开关** | 超限完全静默（日志里一个字都没有） | 峰值在线"恰好"等于某个整数 |

### 一、账号池：三件不同的事，不要混成一句"错峰登录"

1. **固定号复用**：`--accountPool=<file>`（样本 `windowbench/accounts/pool.tsv`）。池是 **LRU 发放**，
   归还后要过 `--accountCooldownMs`（默认 30000ms）才能再发；`--provision=<n>` 只把池补足到 n 个号
   然后退出，不压测。
2. **登录在途闸门**：`--maxConcurrentLogins`（默认 8，0 = 不限）限的是"同时几个登录在途"；
   `--loginRetryCooldownMs`（默认 5000）避免登录超时后立刻重试把已登录上的号顶下线。
3. **登录错峰**：`--stagger` 是"每 N 毫秒放行一个玩家"。

**后果（会踩到的）**：

- **闸门换来单次登录延迟**：30 玩家 / 8 并发实测平均约 2.36s，这是设计代价。抬到 24 后吞吐明显
  提升（10 秒内登录数 69~72 → 103~123），但单次登录 p95 从约 3.4s 升到约 6.6s；
  请求超时是 10 秒，不建议再往上抬。只要单次登录延迟干净就保持 8。
- **登录超时重试可能顶号**：第一次其实已在服务端成功，立刻重试会回 `2006`；靠冷却期与账号池
  "同号不并发发放"共同消除。
- **账号可能带一次性状态**：任务/购买类操作每天或每轮次数有限、脚本建的队伍不退等，复用号会撞
  业务拒绝。报告里这类业务失败是"账号复用"的产物，读的时候不要当容量信号；关注目标路径是否需要
  每轮清理/一次性前置。
- **档间污染**：同一进程连跑 `--sweep` 会被上一档余波干扰（上一轮的会话还没清、账号还在冷却）。
  高玩家数档位推荐逐档独立进程，或档间加冷却；实测 35s 冷却通常够。
- **取号与归还并发**：`AccountPool` 用一把 `ReentrantLock` 串行化"选号 + 占用 + 落盘"，同一账号
  同一时刻只发给一个玩家；落盘失败直接抛错，不吞。

**证据**：`AccountPoolTest`、`PlayerFleetLoginStormTest`。

### 二、`--rampUp`：把"登录爬坡"与"稳态承载"分成两段出数

**触发条件**：任何一轮压测。缺省是 **auto = 登录错峰 × 玩家数**；显式 `--rampUp=0` 表示不分段。

**后果（不分段的代价）**：原口径"稳态窗口从进程启动起算"，登录慢的档位里窗口大部分时间在等人
上线 —— 吞吐只覆盖实际跑起来的那部分，读者却当成"全部玩家同时在线的吞吐"。

**做法**：

- ① 爬坡段 = 启动 → `--rampUp` 秒；② 稳态段 = 之后 `--duration` 秒，**期间继续登录的新人照常计入**；
- 报告按段读数：承载量看**稳态段**（吞吐、p50/p95/p99、超时/断连）；登录铺得开吗看**爬坡段** +
  稳态段的"起点在线"；这一轮算不算干净看**全程**口径；
- ⚠ 口径变了：跨轮次比较前必须先对齐是否分段与 `rampUp`；
- ⚠ auto 对大规模可能太短；报告会按本轮观测到的登录速率外推建议值
  （`rampUp × players / 起点在线`），不要用经验常数。

**已知边界效应（会看到，不是缺陷）**：稳态段可能出现"成功数 > 请求数"（实测差 2~3 条）。
`attempts` 与 `successes` 是两个独立 `LongAdder`，快照不是原子的——边界前发出、边界后收到的响应
会分别落进两段。全程口径不受影响，报告会就地说明。

**证据**：`FleetConfigTest`（`rampUpDefaultsToStaggerTimesPlayers` / `explicitZeroRampUpIsDistinguishableFromAuto` /
`negativeRampUpIsRejected`）、`FleetRunTest`（`throughputCountsOnlyTheSteadySegment` /
`loginSamplesSplitAcrossSegmentsWithoutLoss`）。

### 三、每轮节奏与并发形态

- `--think=<ms>` 是每轮脚本之间的间隔；容量上限测试填 0，不要用 sleep 假装业务延迟。
- `--threads=0`（默认）每个玩家一个虚拟线程；非 0 退回固定平台线程池，用于排除虚拟线程自身干扰。
- `--reconnect=true/false` 与 `--maxReconnectAttempts` 控制断连重试；断连/重连次数本身是关键指标。
- 单玩家请求密度只能靠**加玩家数**或在脚本/XML 里增加每轮请求数；串行客户端"重复整轮"不会提高
  单玩家密度（每轮耗时同步翻倍），且任何新增请求都应确认它确实进入目标处理路径（见 §二·六）。

### 四、`TCPMaxConnLimitPerIP`：一个**完全静默**的环境天花板

**触发条件**：压测端与游戏服同一个 IP（本机压测常见：两边都是 `127.0.0.1`）。

**后果**：服务端 `msConfig.xml` 的 `<TCPMaxConnLimitPerIP>` 生效时，info/error 日志里一个字都没有，
`denied=0`。现象是**峰值在线"恰好"卡在一个整数**（例如 100），加大 `--rampUp` 也不会变。
它会被误读成"服务端到顶"或"压测端到顶"。

**做法**：

- **判据**：峰值在线恰好等于某个整数、`denied=0`、error 日志 0 条 ⇒ 先查这条配置；
- 要放大规模只能放宽它（总上限 `TCPTotalMaxConnLimit` 需在范围内）并重启主服；
- ⚠ 这属于**测试环境临时放宽**：必须按 §六 备份/留底/还原，不能当生产建议；结论里写清
  "压测端与主服同 IP，因此放宽的是本机 IP 的上限"，并保留放宽前后同一档位的对比。

**顺带**：`WebSocketTransport.open()` 的建连与握手有 `loginTimeout` 上界；黑洞服务端会快速失败
而不是永久占住登录许可。回归用例 `WebSocketTransportTest#handshakeTimeoutFailsFastInsteadOfHangingForever`。

### 五、连接与目标地址

- `host` / `port` / `zoneId` 默认 `auto` 时从服务端配置与 resource 库解析（见 docs/01 §二·一·5）；
  显式值永远优先。独立压测机与游戏服分离时要三个值全显式给出，不依赖 `auto`。
- 压测机自身也是被测对象的一部分：虚拟线程调度、Netty 事件循环、直方图与计数都吃 CPU。
  测服务端上限时尽量分机；客户端指标看不到服务端余量，要同时看服务端观测。

---

## 二·十、包结构：分层与单向依赖

`com.zyd.game.windowbench.fleet` 按关注点分成三层，**依赖方向严格单向**：

> 每层的"定位 / 依赖方向 / 并发约定 / 边界"写在各自的 `package-info.java` 里
> （当前 10 个包全覆盖），由 `PackageDocumentationTest` 守着 —— 新增包忘了写包文档会直接失败。

| 包 | 放什么 | 允许依赖 |
|---|---|---|
| `fleet` | 引擎：`VirtualPlayer` / `PlayerFleet` / `FleetConfig` / `FleetMetrics` / `FleetRun` / `CapacityReport` / `AccountPool` / `ZoneResolver` / `Scripts`（只有表）/ `PlayerScript`（接口） | **不认识任何具体业务与脚本**，只依赖本包 |
| `fleet.script` | 内置脚本（目前只有 `idle`）+ 注册入口 `BuiltinScripts.install()` | `fleet` |
| `fleet.cmd` | 通用编排原语（XML 标签 → 通用动作）与 `CommandScenario` | `fleet` |

**为什么要拆**：引擎侧一旦"认识某个具体脚本/业务常量"，加一个脚本就要动引擎，而且"这一轮压的是什么"
在引擎里不再可见。拆完之后：加脚本 = 加一个实现 + 一行 `Scripts.register`，加原语 = 加一个 `Command`
实现 + 一行 `CommandRegistry.register`，业务协议由使用方实现 `PlayerScript` 或适配器接入。

### 一、三条必须守住的规则（破了就出包级循环）

1. **`fleet` 不得引用 `fleet.script` / `fleet.cmd`**（连 javadoc 的 link 标签也不要）。
   所以 `FleetConfig` 的默认脚本名是<b>字面量</b> {@code "idle"}，而 `Scripts` 里
   <b>没有</b> `Scripts.IDLE` 这类常量。
2. **`fleet.script` / `fleet.cmd` 不得引用 `cli` / `scenario` / `load` 等上层**。
3. **下层不得用 Javadoc 的 link 标签指向上层**，一律写成代码字面量（例如 `{@code IdleScript}`）。
   判据不是"我觉得"，而是 **doclint 输出必须是 0 行**：跨包未导入的 link 会被 doclint 直接报成
   `error: reference not found`。把上层类写成全限定名的 link 虽然能骗过 doclint，但等于把反向依赖
   写进文档 —— 同样不要做。

### 二、拆包带出来的"看不见的耦合"

拆包的价值在于逼你把归属想清楚。原来能编译只是因为同包，典型例子：

| 原来 | 问题 | 现在 |
|---|---|---|
| `PlayerFleet` 自己调 `Scripts.byName(config.script())` | 引擎藏着一次注册表查找；忘了 `install()` 会在这里炸 | 构造函数显式收 `PlayerScript`，由 `FleetMain` 传 |
| `PlayerFleet` 认识某个具体业务的"轻请求突发" | 引擎认识具体业务；一旦业务脚本或专用开关移除，引擎里会留下残骸 | 只保留通用 `PlayerScript` / 原语；节奏由脚本/XML 自己表达 |
| `FleetRun` / `FleetMain` 报告里硬编码具体业务 cmd 常量 | 报告文案与实际行为各写一份，改脚本后报告撒谎 | 取 `script.description()`，只有一份定义 |
| 业务常量包级私有 | 跨包使用点全编译不过 | 需要复用时由业务侧提供公开 API，不逼使用方抄常量 |

### 三、`BuiltinScripts.install()` 是**显式**的，忘了会怎样

注册表在 `fleet`、脚本在 `fleet.script`，所以"装脚本"必须有人做一次：`FleetMain.run()` 的第一件事
就是 `BuiltinScripts.install()`（必须在 `--list-scripts` 与 `FleetConfig` 加载**之前**）。

- **忘了调的表现**：`script 不存在: 'idle'，可用: （空）` —— 看到"可用: （空）"就是这里，
  不是脚本名写错了。
- 用例里也要调（`PlayerFleetTest` / `FleetConfigTest` / `FleetRunTest` / `CommandScenarioTest` /
  `CrossPlayerScenarioTest` / `FleetMainTest` / `PlayerFleetLoginStormTest` 各有 static 初始化块）。
  新加用例时照抄那一块。
- `install()` 幂等：注册的是同一批实例，而 `Scripts.register` 只把"同名但不同实例"当冲突。

### 四、拆包后必须重跑的验证（判据）

1. `mvn -pl windowbench -am install -DskipTests` 后 `mvn -pl windowbench test` 全绿；
2. **doclint 输出 0 行**（见 docs/03 §五）；
3. 替身冒烟：`java @target\fleet-scenario-stub.txt`（若有）与 `tools/RunFleetAgainstStub`；
4. `--list-scripts` 含 `idle`、`--list-commands` 6 条（`send/repeat/sleep/when/publish/take`）。

吞吐这类数字每轮都不同，**不要拿它当判据** —— 判据是"干净"与"计数自洽"。
