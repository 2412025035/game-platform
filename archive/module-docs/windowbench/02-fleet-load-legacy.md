> **已归档（2026-12-29）**：这是原 `windowbench/docs/02-fleet-load.md` 的历史版本，保留 Sworn 业务压测时期的实测记录与排障经过。原文档中的 Sworn 业务代码、场景与脚本已从 `windowbench` 移除，现行手册见 `windowbench/docs/02-fleet-load.md`。本文只读参考，不可按原文复跑。

# windowbench 文档：舰队负载、Actor 额度与脚本

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§二·四、§十一·二·三 …）保持不变，便于原文里的交叉引用继续有效。

> **2026-12-10 变更**：`<Module>` 节点与「模块额度」概念已被 lane 模型取代（执行资源按
> `ActorLane`：`CRITICAL` / `NORMAL` / `BEST_EFFORT` 分配窗口，热点类型改用 `<Type name="..." cap="..."/>`）。
> 本节及下文讲 `<Module>` / `ModuleActorEntry.MODULE_PERMIT_FROM_CONFIG` 的内容属于**历史描述**，
> 新配置形态见 `../../docs/reference/user-guide.md` §3.5b 与 `../../archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`。
## 二·四、按模块分配 Actor 额度（`<Module>` + `advise`）

> Actor 框架**本体**的改动 / 用例约定（邮箱回收与断言的竞态、注释与代码矛盾、
> 怎么判读偶发失败）在 `server/上游基础框架工程的 copilot-instructions.md`。本节只讲**这个工具侧**
> 怎么取值、怎么用 `advise`、怎么观测。两处不重复。

**为什么需要**：`Common.moduleMaxConcurrentTasks` 是**所有模块共用的一个值**。
改动前的实际状态是：本机服 `=128`，而三个业务模块（`SwornTeamActorModule` /
`SwornUserActorModule` / `SwornGlobalActorGateway`）全都读同一个数 —— 于是"给不同模块分配不同额度"
这件事**根本没有配置面**，唯一能做的就是把所有人一起调大/调小。
而模块之间的到达率与单条服务时长可以差一个数量级（高频极短的积分账 vs 低频含 DB 往返的队伍实体），
用同一个数字配它们，结果必然是"有的模块在排队、有的模块在浪费额度"。

**配置面（框架侧，`上游基础框架工程`）**：

- `actor_runtime.xml` 支持可选的 `<Module name="..." maxConcurrentTasks="N"/>`（可多个），
  作为根节点的子元素；没写的模块继续用 `Common.moduleMaxConcurrentTasks`。
  `N < 1`、缺 `name`、同名重复都在**加载期直接失败**（静默忽略等于"以为配了其实没配"）。
- **生效条件**：模块必须以"按配置解析"的方式声明额度，即构造器传
  `ModuleActorEntry.MODULE_PERMIT_FROM_CONFIG`（`-1`，0 仍保留"非法"的含义）。
  这是有意的优先级：**代码里写死的数字优先于配置** —— 那是模块作者"我知道它要多少"的声明，
  被配置悄悄改掉会变成"配置改了没生效"的幽灵，排查成本极高。
- 三个业务模块已改成读配置（`USE_CONFIGURED_MODULE_PERMIT = MODULE_PERMIT_FROM_CONFIG`）。
  改完必须重新构建服务端并重启才生效（这是服务端行为改动，不是压测端）。
- **可观测**：每个模块注册时打一行
  `<ModuleActorEntry> module permit ready, module=..., requested=..., effective=..., source=...`。
  `source=override(<Module>)` 表示覆盖生效。**`effective` 恒等于 `requested`**（额度原样生效，
  2026-09-21 起不再被窗口收敛）；同档位额度之和超过窗口时注册期直接抛异常，
  并打 `<ActorManager> module permit budget exceeded on profile ...` 列出每个模块的额度。
  想批量看模块额度用 `ActorRuntimeMonitor.typePermitSnapshot()`（含 `inFlight`/`usagePercent`）。
  **这行日志是"按模块分配"唯一的现场证据**：`effective != requested` 现在只可能来自代码里写死的额度，
  不再可能来自窗口。

**取值从哪来（这是 `<Module>` 唯一容易做错的一步）**：额度写小了会让该模块吞吐被**静默固定**
（不报错，只是慢）；写大了白占窗口。所以**不要照抄任何示例数字**，必须来自下面两条路之一。

1. **线上观测（推荐，不需要猜 λ）**：框架现在会周期性打印每个模块的额度使用情况
   （`ModulePermitReporter`，默认 60 秒一行，`-Dcom.zyd.game.actor.modulePermitReportMillis=0` 关闭，
   给毫秒数改周期；随模块登记自动启动，主服/跨服/压测端都覆盖）：
   ```
   <ActorTypePermit> module=sworn_user, profile=SWORN, permit=128, inFlight=3, peak=200, usage=2%, denied=0（本周期）
   <ActorTypePermit> module=sworn_team, profile=SWORN, permit=64, inFlight=64, peak=64, usage=100%, denied=812（本周期）  ← 本周期被额度挡回去 812 次：额度不够
   ```
   判据分两半，**缺一不可**：

   - **额度不够** → 看 **`denied`**（本周期被额度挡回去的次数）：`denied > 0` 持续出现就是不够，加大。
     `denied` 是**精确**信号（只在 `tryAcquireTypePermit()` 失败时 +1，热路径零开销）。
     **但 `denied > 0` 只是"曾经被挡过"，不足以单独支持"加大"** ——
     还必须同时看到**吞吐仍随额度上升**。2026-09-21 实测：三个模块在额度放到窗口上限（512）时
     `denied` 仍是 19 / 2 / 29（从未归零），而吞吐已经到顶（再加无收益）。
     两者不一致时**以吞吐为准**，`denied` 用来解释"为什么还没到平台期"。
     详见 §二·四·一 与 `platform-results/2026-09-21_1712-module-permit-analysis/README.md`。
   - **额度有富余、可以调小** → 看 **`peak`**（本周期最高在管数，`TypePermitGate` 记录，
     上报后清零）：`denied` 恒 0 且 `peak >= 1` 且 `peak * 2 <= permit` 才支持调小。
   - `denied` 恒 0 但 `usage` 贴顶 → **先确认吞吐是否已到平台期**（也可能下游到顶了，加额度只会让排队更长）。

   **为什么"调小"必须用 `peak` 而不是 `inFlight`**（2026-09-29 实测）：
   `inFlight` 是**瞬时采样**，而 `ModulePermitReporter` 默认 60 秒才采一次，业务消息耗时在**微秒**级 ——
   两者差一个数量级，于是"有流量"与"采到非零"之间几乎不相交。同一次进程内运行里
   实测 `inFlight=3` 而 **`peak=200`**：按瞬时值会把 200 的并发需求读成 3（差 66 倍）。
   在那之前还踩过一次更直接的：`sworn-write` 让 5 个玩家建队/退队 37 轮、服务端真的
   创建出了 `UserSwornTeamActor`，而当分钟的 `inFlight` 仍是 0 —— 当时的误判方向是
   "脚本没打到模块"，实际是**采样点落空**。`usage` 同样分不清"这个模块只是忙"和"它被额度限制住了"。
   （这段的实现与并发约定在 `server/上游基础框架工程的 copilot-instructions.md` §四，两处不重复。）

   **`peak=0` 不能解释成"额度配大了"**：它有两种来源 —— "真没流量"与"有流量但从不并发"，
   只有后者支持调小。所以上报里的调小建议带 `peak >= 1` 前置条件；看到 `peak=0` 先问
   "这个模块这一轮到底有没有被压过"。
   `denied` 是**精确**信号（只在 `tryAcquireTypePermit()` 失败时 +1，热路径零开销）；
   `usage` 是采样值，分不清"这个模块只是忙"和"它被额度限制住了" —— 这就是过去
   `typePermitSnapshot()` 虽然实现了却定不出值的原因（而且**生产代码里零调用**，
   观测出口只存在于压测工程里）。
   模块名写错时覆盖会静默失效，所以框架会把"配了但没有任何模块登记"的名字**告警一次**。

2. **压测推算（需要每模块的 λ，来自业务埋点或线上统计）**：`advise` 扫额度拐点 + Little's Law。
   注意 `advise` **不猜 λ**：清单里没给 λ 时它只能跑内置模拟负载，
   那种数字只反映框架调度能力（`platform-results/2026-09-20_113303-advise/` 就是这种，
   模块名是 `hot`/`mid`/`cold`），**不能用于真实业务模块**。

**产出端（压测工程侧）**：`ClasspathLauncher single advise --targets=<模块清单.xml>`

- 清单（`targets/example-modules.xml`）写每个模块的 `name`、目标 `qps`（或 `weight`）、
  驱动它的 `adapterClass`/`adapterSource`；`permits`/`window`/`safety` 可全局给也可单模块覆盖。
- 每个模块独立扫额度，然后按两条证据取**较大者**算出"需求额度"：
  1. 实测拐点 = 吞吐达峰值 95% 的最小额度（与 `BenchResult.conclude` 同一口径）；
  2. 理论需求 = `λ × S × (1 + 安全余量)`（Little's Law，与 `BenchResult.calibrateWindow` 同一算式）。
- 需求受"单模块上限 = **窗口本身**"约束（2026-09-21 起框架不再按分母收敛额度，
  单模块可以占满整窗），被截断时会在依据里写明。
- **窗口内的分配由工具算**（不再是"人工保证"）：
  ① 先保每个模块的最低可用额度（= 拐点，低于它一定排队）；
  ② 余量按需求比例分；③ 窗口连保底都装不下时，按保障优先级依次满足
  （优先保障 = 排队主导 → 常规 → 可压缩 = CPU 饱和/服务时长主导）。
  第 ③ 条就是"哪些模块可以接受少一点资源"的可执行答案，依据是"额度对它的吞吐影响最小"，
  而不是"哪个模块更重要"。分配结果分三态：无标注（拿到全部需求）/ `已削余量`（不会排队）/
  `会排队`（必须提高窗口，结论里给出所需 windowFactor）。
- **三个约束必须分开看**（混为一谈会去调一个调不动的东西）：
  1. **窗口容量**：`Σ λᵢ × Sᵢ ≤ 窗口` —— 这才是"窗口够不够"的判据；越界就一定互相挤占。
  2. **单模块上限**：`λᵢ × Sᵢ ≤ 窗口` —— 越界时**给满额度也会排队**，与窗口余量无关
     （这个约束是实跑三模块场景时发现的：某模块需求 258 > 上限 256）。
     注意：单模块上限是整窗，但**同一窗口下 `Σ(permit) ≤ 窗口` 是硬约束**（超了服务端注册即失败），
     所以给某个模块接近整窗的额度，就等于挤掉同窗其它模块 —— 这是取舍，不是免费的。
  3. **额度分配**：`Σ 分配额度 ≤ 窗口` —— 只能削，削到拐点以下就掉容量。
  注意"额度之和 ≤ 窗口"**不代表**窗口够用（额度是各模块并发上限）；反过来窗口余量很大
  也可能有模块在排队。
- 输出：建议表（λ / S / 并发需求 / 需求额度 / 分配额度并排）+ 分配明细 +
  三段式全局检查 + 逐模块提醒 + 可直接粘贴的 `<Module>` 片段（写分配后的值）。
- **它不猜 λ、也不自动改配置**：λ 必须来自业务埋点/线上统计；改生产配置要评审留痕。
- **已知局限（会写在结论的前提里）**：分配是按规则算出来的，**没有实测过模块同时跑时的互相挤占**；
  而且挤占一旦发生，实际 S 会因 CPU/下游争用而变大 —— 所以余量不要吃干净。

**"同一个上限"只允许有一个定义（2026-09-21 踩到，值得推广）**：

"单模块上限"原先在 `ModuleAdvisor` 里写了**两份**：`adviseOne()` 用它截断建议额度，
`Report.perModuleLimit()` 用它生成全局提醒。改口径时只改了一份 ——
结果是**报告自己和自己矛盾**（提醒里说上限 512，实际按 256 截断），
而且**编译器一句话都不会说**（两份都是合法的 `Math.max(1, window)`）。
当时的敏感性验证也印证了这一点：只改 `Report.perModuleLimit()` 时，194 条用例里**只有 2 条失败**
（断言 `perModuleLimit()` 的那两条），另外 3 条按截断值断言的用例照样通过 —— 缺陷被漏过了。

现收敛到唯一的 `ModuleAdvisor.perModuleLimitOf(window)`，两处都调它。
**推广规则**：一个数值口径如果同时决定"算出来的值"和"报告里说的话"，
就必须只有一处定义；否则两者漂移是静默的，而报告正是被人用来做决策的东西。
判据可以写成一条用例：**把该口径改成任意错误值，所有依赖它的用例都应当失败** ——
如果只有一部分失败，说明还有一份定义没被覆盖。

**`moduleGate` 必须知道闸门加在哪个模块上（2026-09-29 修复）**：

`moduleGate` 靠子进程临时 XML 里的一条 `<Module name="..." maxConcurrentTasks="..."/>` 扫额度，
所以"写哪个模块名"决定这次扫描有没有意义。它原先**固定写驱动模块** `windowbench` ——
对内置模拟负载是对的（负载确实投进那个模块），但配了 `--adapterClass` 时真实负载走的是
**适配器自己声明的业务模块**，于是额度完全没被扫到、曲线是平的，
工具却照旧打印"最后那个值就是该负载需要的额度"。

实测（`--adapterClass=...SwornUserActorLoad`）：permits = 32 / 64 / 无 三档吞吐
792,876 / 890,976 / 812,161（差异在噪声量级），在途峰值 6 / 3 / 1 也不随额度单调变化。

现在的行为（`PlanFactory.gateModule`）：

- 给了 `--targetModule=<模块名>` → 用它；
- 没配适配器（内置模拟负载）→ 仍用 `windowbench`（原语义不变）；
- **配了适配器却没给 `--targetModule` → 直接失败**，错误里给出选项名、适配器名、后果与替代方案。

不自动推导的原因：适配器跑在**子进程**里，父进程要问它"你驱动哪个模块"就得先把它加载起来
（`AdapterSource` 甚至要现编译）。为省一个参数而引入"父进程加载业务类"这条路径，
失败方式更隐蔽 —— 而猜错一个模块名会产出"看起来正常的错数字"，失败只让人多打一个参数。

判据：**曲线平（三档吞吐不变）时，先确认被测模块对不对，再怀疑别的原因。**

**XML 语法坑（踩过）**：模块清单/场景文件的**注释里不能出现连续两个减号** ——
在注释里写命令行选项（`--targets=...`）会让整个文件解析失败
（`The string "--" is not permitted within comments.`）。
`CliFailure` 现在会把这类错误提示成"注释里有连续两个减号 / 标签未闭合 / 中文引号"，
但这个坑最好直接避开。

---

## 二·四·一、三个模块的额度曲线实测：`<Module>` 与 `windowFactor` 该怎么定（2026-09-21）

**触发条件**：要给 `actor_runtime.xml` 写 `<Module>`，或者想调 `windowFactor`，
或者看到 `denied > 0` 就准备加大额度。

**完整报告**：`platform-results/2026-09-21_1712-module-permit-analysis/README.md`
（含原始表 `permit-curve.tsv`、运行元信息 `meta.txt`、局限清单、复现步骤）。
下面只留结论与判据。

### 实测曲线（窗口固定 512，`--actors=2000`，`-Dcom.zyd.game.actor.observe=true`）

**稳态（`--messages=35000000`，每档跑 20~60 秒）—— 用这一份：**

| permit | sworn_team 吞吐 msg/s | denied |
|---|---|---|
| 16 | 594,707 | 34,236 |
| 64 | 1,787,428 | 8,912 |
| **128** | **1,939,692** | 2,462 |
| 512 | 1,766,581 | 420 |

**拐点在 16 与 64 之间，128 是实测最高点**；512 不再上升（±10% 噪声内）。

**⚠ 不要用默认的 `--messages=200000` 测额度**：那个运行只有约 0.55 秒，
测到的是 **JIT 预热**。同一配置下 20 万条 → **361,284 msg/s**，4000 万条 → **1,740,840 msg/s**，
**差 4.8 倍**。初版报告就是因为这个把"拐点"错判成额度 16。
短跑的曲线平滑稳定、看起来完全正常，**唯一能识破的办法是问"跑够久了吗"**。
（现在 `BenchResult#warmupDominated()` 会在墙钟 < 5 秒时直接打警告，`moduleGate` 会就地提示。）

### 结论一：`<Module>` 不要写

稳态下 128 就是最高点，再大没有收益。
生产默认的 `Common.moduleMaxConcurrentTasks=128` **正好在拐点上**。

### 结论二：`windowFactor=86`（窗口 1032）当前"不生效"，不是"配错了"

窗口解析（`ActorRuntimeFactory.resolveMaxConcurrentTasks`，`ActorRuntimeFactory.java:140`）：

```
窗口 = (该档位 maxConcurrentTasks > 0) ? 该档位显式值
                                      : 核数 × max(Common.windowFactor, MIN_AUTO_WINDOW_FACTOR=32)
单模块额度 = 请求值原样生效（2026-09-21 起不再有收敛分母）
约束：同一档位 Σ(各模块额度) ≤ 窗口，超了注册期抛异常
```

生产：两档位都 `maxConcurrentTasks="0"`、`windowFactor=86`，12 核
→ 窗口 `12 × max(86,32) = 1032`；三个模块都是 128，`Σ = 384 ≤ 1032`，合法。

**关键推论（算出来的）**：下界 32 参与取 max，所以**无论 `windowFactor` 配成多少，
窗口都 ≥ `12 × 32 = 384`**，而三个模块额度之和只有 384 —— 正好等于下界窗口。
所以 `windowFactor` 在 12 核机器上对当前这套额度**完全不生效**：
改成 1 / 86 / 1000，行为一模一样（唯一变化是窗口本身的大小，而当前没有任何模块用得到窗口的后 648 个位置）。

**但要注意它与旧设计的区别**：旧设计里"不生效"的原因是单模块上限 516 > 128；
现在的原因是 `Σ(permit) = 384 ≤ 窗口`。**后者会被额度调整打破** ——
一旦把某个模块调到 400（`Σ = 656 > 384`），`windowFactor` 就从"不生效"变成"注册失败"。
所以这个旋钮不是永远惰性的，它的失效条件是"额度之和仍装得进下界窗口"。

**谁和谁共享一个窗口**（`discover` 全仓扫描 + 服务端启动日志）：

| 进程 | 该档位上的模块 | 额度之和 | 窗口 | 余量 |
|---|---|---|---|---|
| mainserver | `sworn_team` + `sworn_user` | 256 | 1032 | 4.0× |
| zone-server | `sworn_global` | 128 | 1032 | 8.1× |

**全仓只有 3 个业务 Actor 模块**（`discover` 扫出 5 个 `ModuleActorEntry` 子类，
另 2 个是基类 `StatefulModuleActorEntry` 与压测驱动 `BenchDriverEntry`）——
所以"Σ 要覆盖全部已登记模块"这个 Σ **在主服上只有 2 项**，不是"还有很多没量"。
线程转储还显示 **`actor-dispatcher-1`（GLOBAL 档位）cpu=0.00ms 完全空转** →
生产里没有业务模块用 GLOBAL 档位，**GLOBAL 的窗口 1032 整个是空的**。

### 结论三：真正的上限是"每个 runtime 一个 dispatcher 线程"（实测 ≈ 190 万 msg/s）

`ActorRuntime.java:69` = `new ThreadPoolExecutor(1, 1, …)`，`dispatchLoop()` 注释写明
**"仅 dispatcher 线程负责调度"**。每个可运行邮箱的调度是串行的：
出队 → 取模块额度 → **取窗口许可（窗口满时在此阻塞）** →
`VIRTUAL_THREAD_EXECUTOR.execute(...)`（**每个时间片起一个虚拟线程**）→
该片内最多 `maxMessagesPerSchedule=24` 条（`ActorMailbox.drainOneScheduleSlice()`，
`runMailbox` 每次只调它一次）。

**实测（稳态运行中线程转储 + CPU 采样）**：

```
"actor-dispatcher-1" cpu=0.00ms     elapsed=16.17s   TIMED_WAITING   ← GLOBAL，空转
"actor-dispatcher-2" cpu=13812.50ms elapsed=15.27s   runnable        ← SWORN，约 91% of 一个核
进程平均 CPU = 51.7% of 12 cores（约 6.2 核）
```

**换算自洽**：1,939,692 ÷ 24 = 80,820 次调度/秒 → **12.4 µs/次**；
满负荷 1/12.4µs × 24 ≈ **190 万 msg/s**，实测 194 万 = 它的 102%。

**所以额度/窗口都是"分配"参数，dispatcher 才是"总量"上限** —— 调大分配不能突破总量。
要抬这个天花板只有两条路（都超出"调配置"）：

| 手段 | 代价 |
|---|---|
| 调大 `maxMessagesPerSchedule`（现 24） | 每次调度搬的**不是**消息，而是"调度一个邮箱"；调大它让**被调度的那个邮箱在自己的时间片里消费更多条消息**，于是同样次数的调度带出更多吞吐（摊薄 dispatcher 的固定成本） | 单个 actor 一次连续占窗口更久 → **尾延迟与公平性变差**（`actor_runtime.xml` 明确警告不要等比放大） |
| 给热点模块单独开一个档位 | 每档位各有 dispatcher 与窗口；但要改代码（`ActorRuntimeProfile` 是枚举 + 加 XML 节点） |

**CPU 也会成为上限**：1.94M msg/s 用掉约 6.2 核 → 12 核理论约 3.5M msg/s。

### 判据：`denied > 0` 不足以支持"加大"

稳态下 `denied` **从未归零**（16→34,236；64→8,912；128→2,462；512→420），
而吞吐在 128 就到顶。所以判据要**两条一起看**：
`denied > 0` **且** 吞吐仍随额度上升 → 才加大。两者冲突时**以吞吐为准**。
只看 `denied` 会得出"要加到 1024 以上"，而实测 512 已经不涨了。

### 用之前必须知道的偏置方向

本报告量的是"**框架容量上限**"，不是生产值，且偏置方向是**低估额度需求**：

- `sworn_team` 战区默认 **0**（`SwornTeamActor.currentInfo()` 在读模型之前返回 null），
  所以**不含**读模型查询 / 落库 / RMI / 跨服通知；
- `sworn_user` 用 `WINDOWBENCH_SKIP_WRITE=true`（只发 `snapshot`，**不写库**）；
- 生产里 `planQuit` 面对的是**有成员的队伍**，单条消息更重 → 同样 λ 下需要**更多**额度。

**拿它调小额度是危险的。** 另外本机离散度约 ±10%，**不要引用单点**；
还撞到过一次并发 Maven 构建把 `target/classes` 短暂清空（子进程 `NoClassDefFoundError`），
重编译后重跑即恢复。

---

## 二·六、要压到 Actor 必须用**写型**脚本（`sworn-write`）

**触发条件**：想用压测给 `sworn_user` / `sworn_team` / `sworn_global` 收集额度数据，
或者看到上报里这三个模块 `peak=0` 而以为"它们不需要额度"。

**后果**（2026-09-29 定案）：`sworn-ready` / `sworn-read` 的稳态是
`80_0` / `80_4` / `80_16` 三条**读**命令，它们走 `SwornHandler.getSwornInfo` /
`SwornTeamInfos` 这类读模型，**一条消息都不会进 Actor**。实测 2026-09-28 23:29 的
10 玩家一轮里，服务端日志中 `sworn` 只匹配到上报器自己的行，没有任何模块活动 ——
所以"读型稳态"再怎么调参数也拿不到模块额度数据。

**三个模块的真实触发点（都是写操作）**：

| 模块 | 唯一/主要入口 | 命令 |
|---|---|---|
| `sworn_global` | 跨服 `SwornGlobalActorGateway.dispatchUser` / `dispatchTeam` | `80_2` 建队、`80_7` 退队 |
| `sworn_team` | `SwornTeamActorModule.planQuit` | `80_7` 退队 |
| `sworn_user` | `SwornEventHandler.finishTask` → `SwornUserActorModule.addScore` | `8_0_1` 购买 → `9_1` 完成任务 |

**做法**：用 `--script=sworn-write`（`fleet.script.SwornWriteScript`）：

```
java @target\arg-fleet.txt --script=sworn-write --players=200 --duration=180
```

- 登录时：后门养成 → 建队 → **商店买 1 件** → **完成结义任务** → 退队（一次性写突发）；
- 稳态：**建队 / 退队循环**（`quitSwornTeam` 无次数限制、无消耗，是唯一能持续循环的写路径）。

**为什么是"买 1 件 + 完成任务"这两步**：`9_1` 只完成**进度已满**的任务项
（否则 `PROGRESS_NOT_FULL`），所以必须先用玩法动作把进度填满。选的是
`normal_task.xml` 的「好友结义任务」（`TaskType type=46`，类型号来自
`sworn.xml` 的 `积分任务类型=46`）里代价最低的任务项
`<TaskItem id="3" title="普通或商店购买1次" totalProgress="1"/>` —— 买一次就满。
`shopId=1` 是「普通商店」（`refreshable_shop.xml`，门槛只要 `majestyLevelLimit(4)`，
后门把主公等级拉满后必然开门；另一个 `shopId=2` 是刷新商店，要 `userLevel(61,71)`）。

**已知约束（写报告时必须写明）**：任务项 `finishTimesLimit="1"`，所以
**`sworn_user` 每人每周期只能被触发一次** —— 这是这条业务路径的**固有到达率**，
不是脚本缺陷。想让它出现更大瞬时并发，做法是**加大 `--players`**，而不是拉长时长。
因此 `sworn-write` 与 `sworn-ready` 的吞吐**不可直接比较**，要比就比同一脚本不同玩家数之间的曲线。

**证据**：2026-09-29 09:45:57 一轮（5 玩家）的服务端 debug 命令计数 ——
`8_0_0`=5、`8_0_1`=5、`9_1`=5、`80_2`=37、`80_7`=37，且 09:46:06 出现
`<UserSwornTeamActor> created, userId=17000451..17000455` —— 说明 `9_1` 真的走到了
`addScore` 并创建了玩家维度 actor。

**高玩家数必须放大 `--stagger`（踩过）**：`sworn-write` 的登录阶段比 `sworn-ready` 重得多 ——
它要连做"后门养成（`999_0`+`999_4`）→ 建队 → 商店读+买 → 完成任务 → 退队 → 等退队生效"，
其中两处是 200ms 级的有界等待。实测 50 玩家配 `--stagger=3`（全部在 150ms 内涌入）的结果是：
`0_0` 收到 60 次但只有 40 个登录成功 —— 10 个 10 秒超时，它们的**重试**又被服务端回
`2006 被抢先登录`（第一次其实已经在服务端登上了）；登录成功的 40 个又全部卡在
"建队后等了 10 次仍回 176005"。整轮 19.2 秒就结束，**一个 Actor 都没碰到**。

所以：**20 玩家以内用 `--stagger=200` 起步**，往上加玩家时同步加错峰时间。
判据是报告里的 `登录成功/失败` 与 `实际耗时`：只要出现登录失败或耗时远小于配置时长，
这一轮的吞吐与延迟都不代表稳态，别拿去当承载量。

**2026-09-22 实测的档位边界（本机 12 核、压测端与游戏服同机）**：
`sworn-write --sweep=10,30,100 --stagger=100`（`target\fleet-write-sweep.txt`）——
**10 档 clean（47.3 请求/秒）、30 档 clean（96.7 请求/秒）、100 档 DEGRADED(前提)**：
100 档峰值在线只有 **20/100**，`2006 被抢先登录` + `2056 登录繁忙` + `cmd=999_0`/`cmd=0_0` 超时，
**`--stagger=100` 仍然挡不住**（100 × 100ms = 10 秒登录坡，坡内仍被拒）。
⇒ 那一轮的**边界是 30 玩家**（2026-09-22 的条件：无账号池 + `TCPMaxConnLimitPerIP=100`）。
**这个边界已经被打破**：加了账号池、`--qualify` 养成、并把每 IP 连接上限放宽到
`1000000000` 之后，2026-09-23 实测 **128 个号在 `gate=8` 与 `gate=24` 下都 128/128 上线、
0 超时、0 断连**（`target\_lw1/_lw2.txt`）。
⚠ 那条老结论的成因**不是**"登录风暴挡不住"，而是**每 IP 连接上限恰好是 100**
（旧数据里"登录成功恰好 100"就是它）—— 详见 §二·九·一。
要继续往上加玩家，仍然要先解决登录风暴（账号池化复用、或 `--stagger` 放大到 300~500ms），
**不是**去调窗口/额度（那两条解决不了前提问题）。

**同轮观测面数据（重要，别读成"128 配大了"）**：三个模块 `denied` **全程 0**，
`peak` 最大只有 `sworn_team 4` / `sworn_user 2` / `sworn_global 13`。
`peak` 是 10 秒采样的**下界**，但即使当成真值也与 `permit=128` 差约 10 倍 ——
结论是**本机的合成流量推不到 128 附近**，**不是**"额度配大了"。
要拿 `<Module>` 的定值，需要**独立压测机 + 足够账号池**。

**环境硬约束：本机主服连的是远端共享跨服，结义建队路径在本环境<b>无法端到端压测</b>**：

`80_2` 被受理后由 `SwornHandler.createSwornInfo` 调
`SwornGloRMIService.processUserCreateSwornTeamAsync`。本机主服解析出的节点是
**远端** `<host>:50411`（本机是 127.0.0.1 / 172.26.96.1），
而那台共享跨服的版本里没有这个方法，于是服务端 error 日志出现：

```
<ProxiedRemoteObject> Can't find method! method=MethodSign[processUserCreateSwornTeamAsync(long,java.lang.String,int)]!
  rmiNode=RMINode[host=<host>, port=50411, name=zone-server]
```

**判据**：看服务端 error 日志里有没有这条 `Can't find method`，
**不是**"等久一点会不会好"。有 → 建队不落地（`80_2` 回成功但 `80_0` 一直回 `176005`），
`sworn_user` / `sworn_team` **一条消息都压不到**。

**为什么本地无解（2026-09-29 查证）**：节点地址不是来自本地配置 ——
`SwornMSRMIClientGroup` 用 `DbStethoscope(db, 服务标识)` 从**数据库**查节点，
而 `msWorkspaceConfig.xml` 里的 `RMIHost/RMIPort` 只是<b>本机主服自己</b>的注册地址
（别人来调它用的），不是查找目标。整个主服 config 目录里没有任何覆盖节点的地方。
改数据库那行会同时影响共享环境里的其他人，所以**这是环境拓扑问题，不是本工程能修的**。

**这个阻塞是间歇的**：2026-09-29 11:22 一轮（5 玩家）建队成功并创建出了
`UserSwornTeamActor`，而 12:50 / 13:44 两轮全部失败 —— 取决于发现挑中哪台。
所以"上一轮能跑"**不能**作为"这一轮也能跑"的依据，每轮都要看服务端 error 日志确认。

**结论：这个环境有<b>两种状态</b>，压测端与报告必须能分辨，而不是把其中一种当成"缺陷"**：

- **远端那台在跑时**（它是共享环境里别人起的唯一服，本机无法把本地代码部署上去）：
  建队不落地，`sworn_user` / `sworn_team` **一条消息都压不到**。
  这是环境拓扑问题，**本地无解** —— 节点地址来自数据库的 stethoscope 表
  （`SwornMSRMIClientGroup` 用 `DbStethoscope(db, 服务标识)`），
  而 `msWorkspaceConfig.xml` 里的 `RMIHost/RMIPort` 只是<b>本机主服自己</b>的注册地址
  （别人来调它用的），不是查找目标；整个主服 config 目录里没有任何覆盖节点的地方。
  改数据库那行会同时影响共享环境里的其他人。
- **远端那台不在时**：本机跨服被选中，建队正常落地，`sworn-write` 能压到三个模块。

所以用法是：**跑之前先看服务端 error 日志有没有 `Can't find method`**；
报告里的失败原因现在会直接给出这条判据（见下），不用再去翻日志猜。

完整诊断（含 2026-09-18 当时踩过的五层）见
`platform-results/2026-09-18_124700-sworn-create-team-condition/conclusion.txt`。

**报告侧已经改成能自己指认这个成因**（2026-09-29）：`awaitTeamUsable` 用尽重试时，
异常消息里直接写"若所有玩家都这样，先看服务端 error 日志有没有
`Can't find method ... processUserCreateSwornTeamAsync` —— 那说明主服 RMI 连到了远端跨服"。
同时**账号不再进异常消息**（只进日志）：`FleetMetrics` 用原因文本做去重键，
消息里带 account 会让 20 个玩家刷出 20 条一模一样的行，把样本上限占满。
`FleetMetrics.normalizeForDedup` 再兜一层（把 `account=`/`userId=` 换成占位符），
让"报告可读"不依赖每个脚本作者都记得那条约定。

### 跨服被远端占着时的替代路径：**进程内适配器**（2026-09-21 补）

> **`--adapterClass` 现在有可用的目标了（2026-10-10 更新）**。
> 下表两个适配器（`loads.SwornTeamActorLoad` / `loads.SwornGlobalActorLoad`）
> **已随 上游工程 依赖一起删除**，本模块里连 `loads` 包都不存在 —— 但**内置模拟负载本身**
> 现在可以被点名：`--adapterClass=com.zyd.game.windowbench.load.SyntheticLoad`
> （它的计划由 SPI 的 `prepare(plan)` 注入，见 `load/SyntheticLoad` 的无参构造说明）。
> 那时量到的额度属于**驱动模块** `windowbench`，用途是验证"适配器装载 → 提交 → 许可 → 邮箱"
> 整条链路本身是通的；要量**业务模块**的额度仍需自带适配器。
> 由 `load/SyntheticLoadAdapterEntryTest`（3 条）守住：无参构造必须是 public、
> 真实 `AdapterLoader` 能实例化它、`prepare` 之前 `submit` 必须明确报错。
> <p>
> 另外两点仍然成立：`AdapterSkeleton` 是**生成器**（产出源码文本）不是实现；
> 照抄下面那批**原版**命令行（点名 `loads.Sworn*ActorLoad`）仍会以
> `IllegalStateException: 找不到适配器类 …` 失败，那些实测数字也仍是**原版**量到的。

**触发条件**：服务端 error 日志出现 `Can't find method ... processUserCreateSwornTeamAsync`
（即上一条那个环境硬约束），于是 `sworn_team` / `sworn_global` 一条消息都压不到，
`moduleGate` 也就扫不出额度拐点。

**做法**：绕开 RMI 与跨服，**直接调本进程内的模块入口**。两个适配器已随工程提供：

| 模块 | 适配器 | 走的路径 |
|---|---|---|
| `sworn_team` | `loads.SwornTeamActorLoad` | `SwornTeamActorModule.planQuit(...)`（生产 `handlerQuitSwornTeam` 用的就是它） |
| `sworn_global` | `loads.SwornGlobalActorLoad` | `SwornGlobalActorGateway.dispatchTeam/dispatchUser` |

```
java @target\gate-team-args.txt      # = moduleGate --adapterClass=…SwornTeamActorLoad   --targetModule=sworn_team
java @target\gate-global-args.txt    # = moduleGate --adapterClass=…SwornGlobalActorLoad --targetModule=sworn_global
```
两个 argfile 都是照 `target\launcher-args.txt` 改的，**已带 `-Dcom.zyd.game.actor.observe=true`**
（`windowbench.*` 会被 `BenchExecutor` 转发给子进程，见 §七）。

**实测（2026-09-21，12 核，窗口 512，`--actors=2000 --messages=200000`）**：

| permit | `sworn_team` 吞吐 / denied | `sworn_global` 吞吐 / denied |
|---|---|---|
| 1 | 53,876 / 2,361 | 58,827 / 2,245 |
| 4 | 159,506 / 784 | 181,566 / 711 |
| 16 | 309,234 / 346 | 330,204 / 240 |
| 64 | 317,946 / 190 | 323,423 / 75 |
| 512（= 窗口上限，测试配置给了整窗额度） | 361,284 / 19 | 376,232 / 2 |

**这一轮最重要的结论：吞吐到平台期 ≠ 额度够（别只看吞吐曲线）**。
16→64 吞吐只涨 3%，按曲线会判"16 就够"；但同一档 `denied=190`，即额度**仍在拦**。
两个判据相反时以 `denied` 为准 —— 吞吐平台期可能只是 CPU 到了（那一档 cpu% 已 51→72）。
本例里直到窗口上限 512 都还有 `denied`（19 / 2），所以**这套合成负载的额度需求 ≥ 512**，
曲线给不出这个答案。

**同理别看 `usage`**：它是收尾时刻的瞬时采样，收尾时在途必然接近 0 ——
实测每一档 `usage=0%` 而 `peak=permit`（512 档 `usage=0%, peak=512`）。
只看 `usage` 会把"额度一直占满"读成"额度有富余"。

**三条必须一起看的限定（否则这些数字会被误用）**：

1. **`warZoneId` 默认 0，这是刻意的**：`SwornTeamActor.currentInfo()` 在 `warZoneId == 0` 时
   **在读模型之前**返回 null。不这么做就跑不了 —— `SwornTeamInfos` 的静态初始化会调
   `SwornDao.getAllSwornTeamInfo` 全表加载，基准进程没有数据源，会抛
   `ExceptionInInitializerError`（实测 `SwornDao.java:228` NPE → `Could not initialize class SwornTeamInfos`），
   **每条消息都失败**。代价是这条路<b>不含</b>读模型查询、落库、RMI 与跨服通知，
   所以量到的是真实额度需求的**下界**（把它当上界用会把额度配小）。
   要连库跑完整路径：`WINDOWBENCH_WAR_ZONE_ID=1`，那时基准进程必须能连库。
2. **本适配器不写任何数据**（`onPassivate` 是 `ManagedActor` 默认的 `DESTROY`，战区 0 下也不读库），
   可以随便跑，不需要测试账号。
3. **窗口 512 是测试配置**（临时配置给被测模块 `窗口 - 1` 的额度），所以额度能一直用到窗口上限。
   生产上如果同一窗口还有别的模块，`Σ(permit) ≤ 窗口` 会把可用额度压下来；
   但**"额度给到 512 才不再被拒"这个结论本身与生产无关**：它说明这套合成负载的需求就在 512 附近，
   生产上要么把窗口开够（`windowFactor` 至少让它装得下需求），要么接受 `denied`。
   （合成负载的到达率是人为的，不能直接当生产需求；要生产值还是得跑 `sworn-write` 舰队。）

**`moduleGate` 现在会就地打出判据**（2026-09-21 补，`SingleRunMain#moduleGate`）：
每档结果下面多一行 `被测模块 module=…, permit=…, source=…, inFlight=…, peak=…, denied=…`。
**为什么必须加这一行**：这个命令的全部目的就是"某个模块该配多少额度"，而判据里
`denied`（唯一"确定不够"的证据）与 `peak`（区间高水位）**都不在 `row()` 里** ——
只打吞吐与 `peakRun` 的话，读的人只能靠"吞吐涨不动了"去猜，
而那正是"平台期在窗口还是在下游"分不清的那个坑。`source` 同样必要：
它区分 `permit=N` 是"特意配的"（`override(<Module>)`）还是"没配过、继承 Common"（`default(Common)`）。

**证据**：`platform-results/2026-09-21_*-moduleGate/`（`results.tsv` + `report.txt` + `report.html`）；
`BenchResultTest#targetModulePermitSummarySurvivesRoundTrip` /
`#targetModulePermitSummaryIsEmptyWhenAbsent`（守"这一段能穿过父子编解码、缺失时返回空串而不是 null"）。

---

## 二·七、玩家行为编排：原语库 + XML（`--scenario`）

**要解决什么**：内置脚本（`sworn-read` / `sworn-ready` / `sworn-write` / `idle`）覆盖的是
"已经定型的几种负载"。想改一条命令的参数、换顺序、多补一串轻读、多等一会儿时，
改 Java → 重新编译 → 重新跑这条链太慢，而且每改一次都多一份"和上一版怎么比"的麻烦。

**做法**：把"一个虚拟玩家能做的事"拆成**原语（命令）**，用 XML 把它们排起来。

```
java @target\fleet-scenario-stub.txt        # 对着替身跑一遍（无需游戏服）
java @target\fleet-list-commands.txt        # 列出全部原语（清单来自注册表，不会与实现漂移）
```

- 包：`com.zyd.game.windowbench.fleet.cmd`
- 接口：`Command`（`execute` / `describe` / `commands`），组合原语 `SequenceCommand` / `RepeatCommand` / `SleepCommand`
- 注册表：`CommandRegistry`（`builtin()` 汇总；`register` 重名直接报错；`seal()` 把"启动阶段注册"变成可检查的事实）
- 通用原语：`SendCommand`（`send`）
- 业务原语示例：`SwornCommands`（`sworn-prepare` / `sworn-create-team` / `sworn-await-usable` /
  `sworn-quit-team` / `sworn-await-gone` / `sworn-burst`）
- 加载器：`PlayerScriptXml`（根节点 `<player-script>`，两段 `<setup>` / `<steady>`）
- 示例：`src\main\resources\windowbench\scenarios\sworn-read.xml`
- 公共 XML 读入口：`com.zyd.game.windowbench.SecureXml`（XXE 策略 + DOM 遍历**只有一份**；
  `scenario` 包与 `fleet.cmd` 包都用它）

**加一个新模块的原语 = 加一个类 + 一行 `register`**，不改任何执行器。
`SwornCommands` 就是照抄的模板（`Simple` record：描述 + 涉及的 cmd + 要调的方法）。

### 一、业务原语必须**复用**已验证的逻辑，不能重写

`sworn-create-team` 只是 `SwornTeamOps.createTeam`（`fleet.sworn`）的一层壳。**不要在 XML 层重写一遍** ——
那些方法里沉淀的是踩出来的事实（队名有**两条**拒绝路径 `50005` 与 `113`；建队后必须等状态落地；
`176004` 只清一次残留）。重写的后果是"XML 版与 Java 版行为不一样"，而两版都会跑通，
于是同一个模块的两份数字再也无法互相解释。

### 二、轮询等待必须走 `exchangeSetup`，**不能**走 `exchange`（2026-09-22 改）

**触发条件**：脚本里出现"连着发同一条请求、等某个状态落地"（`awaitTeamUsable` / `awaitTeamGone` /
`send` 的 `retryOn` 探测）。

**后果**（改之前的实测失真）：`exchange` 会把每一次轮询记成一次**业务请求 + 传输成功**。
于是一条返回 `176005`（"你还没在队里"，正是等待期间该看到的东西）的轮询会被算成**成功请求**。
两处同时失真：吞吐被等待次数抬高（**等得越久数字越好看**），业务成功率被这些"必然发生"的
失败垫高。`sworn-write` 稳态每轮要建队/退队各一次，等待轮询占该脚本请求数的**一半以上**，
所以这不是小数点级别。

**做法**：`VirtualPlayer.exchangeSetup(cmd, fill)` —— 走 `Counting.SETUP`，
不计业务也不计登录，**不校验返回码**（由调用方判定）。
超时/断连/协议错**照样**记失败分类并抛出（那是连接真有问题，不是"还没等到"）。
`SendCommand` 的重试口径是"**N 次探测（不计）+ 1 次收尾（必计）**"：
一条 `<send>` 恰好贡献 1 条业务请求，与有没有重试无关。

**判据**：`PlayerFleetTest#shouldRunFleetAgainstStubServer` 里每玩家的请求数常量
（`iterations * 3 + 1`，**不是 +2**）、`#burstAddsLightReadsToEveryRoundIncludingTheLast`
（`1 + iterations * (3 + burst)`）；`CommandScenarioTest#retryProbesAreNotCountedButTheFinalRequestIs`
（线上 4 条请求 / 业务 1 条）。

### 三、加载期就要报错，且必须列出可用项

拼错的元素名或属性名在静默忽略时表现为"这一轮压的东西不是我以为的"，而报告上一切正常。
所以：未知元素 → 报错 + 列出**注册表里**的全部原语；未知属性 → 报错 + 列出该元素的可用属性；
缺 `<steady>` / 段重复 / `retries` 没配 `retryOn` → 全部在**还没连服务端**时报错。
`<param>` 不给 `type` 且值不是整数 → 报错并提示补 `type="string"`（**不静默回退成字符串**）。

### 四、XML 注释里不能有连续两个减号（**又踩了一次**）

写示例命令时最容易踩（`--scenario=...`）。**实测 2026-09-22**：示例编排文件第一版注释里写了
`--scenario`，`PlayerScriptXmlTest#shippedExampleScenarioParsesAndMirrorsTheBuiltInScript` 直接
报 `The string "--" is not permitted within comments.`。做法：注释里的选项名一律不写前导减号，
把命令行示例放 README 或 `.md`。细节见 §二·四 与 §六·四。

### 五、报告文本里的 `%n` 只对 `String.format` 有效

**实测 2026-09-22**：`FleetRun` 的爬坡段建议有两处把 `%n` 写进了 `out.append("...")`
（不是 `String.format`），于是报告里原样打出 `…请把 --rampUp 调到这个值左右%n`。
**做法**：`append` 的字符串用 `\n`；只有 `String.format` 的格式串才用 `%n`。
**判据**：报告里出现 `%n` 就是漏改。

### 六、编排脚本的"轻请求突发"不由 `--burst` 控制

`--scenario` 的突发写在 XML 里（`<sworn-burst times="N"/>`），所以计划里那一行不能照配置值
打"无（0）"——那会与上面「稳态步骤」里明写的"补发 10 条轻读"自相矛盾。
`FleetMain#burstLine` 负责这件事，`FleetMainTest#burstLinePointsAtTheScenarioInsteadOfClaimingZero` 守住。

### 七、`--scenario` 与 `--script` 的关系

`--scenario` 加载编排并**注册进 `Scripts`**（于是 `PlayerFleet`、计划、报告、留底走的是
与内置脚本完全相同的一条路径），并把 `config.script` 指到场景名上。
同时给 `--script` 时**显式 `--script` 优先**（编排照样加载注册，只是这一轮不用它）。
场景名与内置脚本重名会**直接报错**（静默覆盖会让人以为在压内置脚本）。

### 八、已知飘用例：`PlayerFleetTest#loginStaggerShouldActuallySpreadPlayers`

断言"登录爬坡时间 ≥ 180ms（含错峰）"。**2026-09-22 实测**在机器有负载时得到 **173ms**
（同一份代码紧接着复跑两次都通过）。判读方式：**先复跑**；两次以上复跑都失败才当回归。
修的方向是放宽阈值或改成"相对错峰间隔的比例"，但那会削弱它的判别力，所以暂时保留原阈值。

**证据**：`platform-results/2026-09-22_180509-fleet/`（XML 编排跑替身，30/30 在线、业务成功率 100%、
125801.5 请求/秒）与 `platform-results/2026-09-22_181117-fleet/`（内置 `sworn-read` 跑替身，
125613.7 请求/秒）；`OK (240 tests)`；doclint 输出 0 行。

**第二个飘的方法（2026-10-16 发现，2026-10-19 定位并修掉）：`PlayerFleetTest#idleScriptShouldHoldConnectionsWithoutSpinning`**
—— 失败在 `PlayerFleetTest.java:220`，断言是**登录延迟样本数**：
`登录延迟样本数应为玩家数（爬坡段 + 稳态段）expected:<10> but was:<9>`。

**根因不是"分段切分点丢了一条"，而是并发写同一份直方图丢样本。**
`LatencyHistogram` 的设计是"每个玩家各写各的、最后合并"（它的类注释写着"采集路径不加锁"），
`record` 里的 `counts[i]++` / `total++` 都不是原子的；而**登录延迟是全舰队唯一"多个玩家线程
直接写共享直方图"的路径**（`FleetMetrics.loginOk`，业务延迟各写各的、结束时才合并）。
所以"少一条"是竞态，不是分段逻辑。

**修法**：`FleetMetrics.loginOk` 全程持 `ReentrantLock loginLock`（登录每个玩家只发生一次，
整场 10~1000 次，不在热路径上；用 `ReentrantLock` 而非 `synchronized` 是本仓库约定）。

**敏感性实测（1:1）**：把锁去掉后，8 线程 × 2 万次并发登录只记下 **98 338 / 160 000** 条样本
（丢 38%），守卫用例 `FleetMetricsTest.concurrentLoginSamplesAreNotLost` 直接失败；
加回锁后 **160 000 / 160 000** 通过。

**判读方式变更**：这条断言以前要"先复跑"（约 1/3 失败率，隔离复跑实测 通过/通过/失败）；
现在它是确定性的 —— 再看到它失败就是真回归（例如有人把锁去掉，或把登录延迟改回共享直方图直写）。

**顺带一条判据（本轮实测）**：全量构建里 windowbench 是 **308 条**（跳过 1），
其中 `PlayerFleetTest` 13 条 —— 看到"308 / 1 失败"时先看是不是这一个方法，
**不要**先去查 UDP 或传输层（本轮的失败只出现在它上面）。

### 九、示例 XML 被用例按**源码路径**读取 —— 改完必须重跑用例

**触发条件**：改动 `src\main\resources\windowbench\scenarios\*.xml`。

**为什么**：用例**不是**从 classpath 读的，而是直接读源码路径 ——
`PlayerScriptXmlTest.java:426` 与 `CrossPlayerScenarioTest.java:41` 都用
`Path.of("src", "main", "resources", "windowbench", "scenarios", "sworn-team-pair.xml")`。

**后果**：改完 XML 只跑"冒烟"（用替身 / 打真实服）**不能**证明用例还过 ——
`PlayerScriptXmlTest` 会断言脚本名，`CrossPlayerScenarioTest` 还会对这个文件做
字符串替换（`.replace("name=\"sworn-team-pair\"", ...)`）生成多档位版本；
改了 XML 里的一段结构，可能把那些替换与断言一起改坏。

**做法**：改完 `scenarios\*.xml`，**跑一次 `java @target\junit-args.txt`**。

**这两个 XML 必须保留（2026-10-10 补）**：清理"与已删业务适配器相关"的资源时很容易顺手删掉
`scenarios\sworn-{read,team-pair}.xml` —— 它们看起来像 `Sworn*` 业务残留，实际是**走协议驱动
远端**的玩家脚本（`PlayerScriptXmlTest.java:308` / `:426`、`CrossPlayerScenarioTest.java:48`
都按源码路径读它们），与已删的 `loads.Sworn*ActorLoad` 没有依赖关系。
**后果**：实测一度删错 → 读取它们的用例失败 → 回滚。
**判据**：删任何 `scenarios\*.xml` 之前先 grep 文件名（`sworn-read.xml` 至少被 2 个用例引用）。

**判据（2026-09-23 实测）**：把 `sworn-team-pair.xml` 的 `<steady>` 里 `80_16` 用
`<when role="leader">` 包起来之后重跑全量 —— **`OK (261 tests)`**。
之所以没坏，是因为"守卫内的 cmd 仍进计划"（见 §二·八 的机制表），
断言取的是计划里的 cmd 集合而不是 DOM 结构。**但这是巧合，不是保证** —— 所以这条要守住。

---

## 二·八、多玩家交互：A 建队 → B 加入（跨玩家会合点 + 角色守卫）

**要解决什么**：内置脚本里每个玩家都是<b>独立</b>的（互不可见），所以表达不了
"A 先建队、B 再加入"这种交互。而结义这个业务本身就是<b>2 人</b>的
（服务端 `SwornConstant.MAX_TEAM_PEOPLE_NUM = 2`）—— 不表达交互就压不到它的主路径。

**跑法**

```
java @target\fleet-pair-stub.txt     # 有状态替身，不需要游戏服；结果里能看见"每队几人"
```

示例编排：`src\main\resources\windowbench\scenarios\sworn-team-pair.xml`。

### 一、协议事实（`SwornHandler` 的守卫链，压测端必须照着写）

**"加入"有两条路，只有一条压测端可控**

| | 邀请路径 | **申请路径（用这条）** |
|---|---|---|
| 步骤 | A `80_16` 拿推荐 → A `80_14` 邀请 → B `80_9` 同意 | B `80_15{requestTeamId}` → A `80_13` 拉申请 → A `80_8{requestUserId}` |
| 跨玩家必须传什么 | **B 的 userId** | **A 的 teamId** |
| 可控吗 | ❌ `80_16` 的推荐列表由服务端规则给，压测端指定不了具体是谁 | ✅ teamId 从 A 的 `80_0` 读得到 |

**三条会让编排走偏的细节**

1. **`80_2` 的响应里没有 teamId**（只有 `resultConst` + `changeSetId`）；`swornTeamId` 在
   **`80_0 GetSwornResp.swornTeamId`**（int64）里 ⇒ 队长建完队要**再读一次 `80_0`**，
   而且必须用 `storeLong` 而不是 `store`（`store` 走 `getInt`，读 int64 会**静默截断**，
   截断后的队号看起来仍然"像个正常数字"）。
2. **`80_13` 的 `requestRecordList` 是 repeated 字段，不能用 `hasValue` 判"在不在"** ——
   protobuf 的 `hasField` 只对 singular 字段合法，对它调用会直接抛
   `IllegalArgumentException: hasField() can only be called on non-repeated fields.`
   （**不是返回 false**）。实测踩到：它把整个玩家带走，报告里是一条看不懂的
   `IllegalArgumentException`，与"队友还没申请"完全不像。正确读法是
   `getList(...).isEmpty()`。**注意**这与 `80_16` 那处不冲突：那里判的是
   `resultConst`（singular），`hasValue` 合法。
3. **`80_8` 的成功路径是异步的**（`processUserAcceptRequestAsync`），响应只代表受理；
   而且远端拿不到时回 **`176001 PLEASE_TRY_LATE`（可重试）**。所以队员侧要
   `retryOn="176005"` 等自己真的进队，队长侧要对 `176001` 重试。

**四条守卫会打到压测端（不处理就会伪装成"服务端坏了"）**

- **队员也必须满足结义门槛**：`80_15` 的第一条守卫就是 `hadOpen(SWORN_FRIENDSHIP)` → `176012`。
  所以两个角色都要养成（`sworn-prepare` 或事先 `--qualify`）。
- **只有队长能拉申请/同意**：`80_13`/`80_8` 都查 `teamMasterId` → 否则 `176007`。
- **A、B 必须同战区**（`176003 WAR_ZONE_NOT_EQUAL`）。
- **队员若已有 2 人队会被 `176004` 拒**（只有 1 人队放行）⇒ 队员必须先
  `sworn-quit-team-if-any` 清掉自己的残留队。

### 二、机制：三样东西

| 原语 | 作用 |
|---|---|
| `<group size="N"/>` | 声明分组：`index / N` 是组号，组内第 1 人是 `leader`、其余是 `member` |
| `<when role="leader\|member">…</when>` | 角色守卫：子命令只在匹配的角色上执行 |
| `<publish channel= value= [key=]/>` / `<take channel= into= timeoutMs=/>` | 跨玩家会合点（**唯一**的跨玩家数据通道） |

- **`${index}` / `${group}` / `${role}`** 是新的内置变量；序号由
  `VirtualPlayer.index()` 提供（`PlayerFleet` 在 `runOnePlayer` 里传下去）。
- **角色由序号推出**（不是"谁先登录谁当队长"）：序号是确定的，所以同一份编排跑两遍
  配对完全一样 —— 这是容量结论可复现的前提。
- **`key` 决定配对模型**：`key="${group}"`（默认）是**确定性配对**；
  写死成别的值就是**抢单**（同一套实现，见 `Rendezvous` 的类注释）。
- **`<take>` 的 `timeoutMs` 必填**：取用方等的是"另一个玩家跑到某一步"，
  而那个玩家可能永远跑不到。给默认值会掩盖这件事，无限等则会让整轮**静默卡死**
  （这个工程在"无上界等待"上吃过亏）。
- **`<publish>` / `<take>` / `<when>` 都不发协议请求**，所以不进吞吐与成功率 ——
  它们是编排机制，不是玩家行为。同理 `80_13` 的轮询走 `exchangeSetup`（不计指标）。

### 三、判定：等超时是"前提问题"，不是容量问题

- 报告新增 `── 多玩家交互 ──` 块：`会合点 : teamId —— 发布 3 / 取走 3 / 等超时 0`。
- **判据只看「等超时」**（精确信号，与额度判定只看 `denied` 同一口径）：
  `发布 > 取走` 本身不是错（发布方可能先跑完而取用方还在等）。
- `waitedOut > 0` ⇒ `setupDegraded()` ⇒ **不是容量问题**，处理方向相反
  （先让每一组都配上对，再看承载量）。
- 落单的组（玩家数不是组大小的整数倍）**不算错**，但 `CommandScenario.onRunStarted`
  会在计划里点名，否则"发布 2 / 取走 1"会被读成"有玩家掉队"。
- **`--sweep` 会复用同一份编排对象**，所以每轮开始要 `rendezvous.resetCounters()`
  （不清就会把三档累加，报告上"发布 90"其实每档只有 30）。
  队列**不清**是刻意的：清队列会让"上一档遗留的值"变成"下一档的假成功"。

### 四、`--sweep` 与"脚本对象被复用"：报告必须在构造时快照

**触发条件**：`--scenario`（编排脚本）+ `--sweep`（多档位扫描）。

**后果**（改之前）：`--sweep` 的多个档位**共用同一份编排对象**
（`PlayerFleet` 只按名字取脚本），而每档开跑时会 `resetCounters()`。
`FleetRun` 若在**渲染时**才回查会合点计数，就会：
- 第一档的报告显示**第二档**的发布数（数字与它自己那一轮无关）；
- 第一档的 `rendezvousWaitedOut()` 被第二档的重置**抹成 false** ——
  于是"第一档配对失败"这个前提问题**静默消失**，
  而 `CapacityReport` 正是在**全部档位跑完之后**才用这些对象下结论的。

**做法**：`FleetRun` 在**构造时**把会合点状态快照成不可变列表，之后一律读快照
（`FleetRun#rendezvousStats()`）。同一口径的先例是稳态窗口终点
（`windowEndedAt` 必须在收尾等待**之后立刻**取）——**凡是"活对象上的可变状态"，
报告都要在边界那一刻取值**。

**判据**：`CrossPlayerScenarioTest#sweepTiersDoNotLeakRendezvousCountsIntoEarlierReports`
（跑两档，第二档跑完后断言第一档的快照还是它自己的数）。
**敏感性验证 1:1**：把 `FleetRun` 改回"渲染时回查"，该用例报
`第一档的发布数不能因为第二档跑过而变化 expected:<1> but was:<2>`。

### 五、验证

- `RendezvousTest`（9 条）：**key 不串**（第 1 组取不到第 0 组的值 —— 串组时每条请求都会成功，
  是最难查的一类）、有界等待、计数、重置不清队列、积压视图。
- `CrossPlayerScenarioTest`（5 条）：闭环真的发生（**从替身的状态断言"B 的队号变成 A 的队号"**，
  而不是断言返回码 —— 后者在"B 申请了别的队"时也会通过）、
  配对按序号确定且两遍一致、等超时判成前提问题而不是容量问题、
  落单队长发布不算失败、**多档位不串档**。
- `PlayerScriptXmlTest` 扩展：`<group>` 解析与校验、未知角色报错、
  守卫内的 cmd 仍进计划、`timeoutMs` 必填。
- 端到端（`java @target\fleet-pair-stub.txt`）：6 玩家 → **3 个队、每队 2 人**
  （替身打印 `成员数分布 {2=3}`）、会合点 发布 3 / 取走 3 / 等超时 0、
  业务成功率 100%、超时/断连 0/0、判定干净。
- `OK (261 tests)`；doclint 输出 0 行。

**证据**：`platform-results/2026-09-22_225958-fleet/`。

**两条敏感性验证（1:1 命中，都实际跑过）**

| 改动 | 临时还原成 | 用例报出 |
|---|---|---|
| 会合点快照 | 渲染时回查脚本 | `第一档的发布数… expected:<1> but was:<2>` |
| 轮询走 `exchangeSetup` | `awaitTeamUsable` 改回 `exchange` | `shouldRunFleetAgainstStubServer expected:<320> but was:<340>`、`burstAdds… expected:<51> but was:<54>` |

第二条同时钉住了 §二·七 里那条记账口径：**建队后的"确认可读"轮询算准备阶段，不算业务请求**。

### 六、正式服实测（2026-09-23）：`80_16` 是**队长专属**，稳态段必须按角色分流

**触发条件**：多玩家编排里，`<steady>` 段对**两个角色发同一条** `80_16`（可邀请成员推荐列表）。

**后果**（实测数字）：3 个 `member` 全部在稳态第一轮拿到 `176007`（`USER_NOT_TEAM_MASTER`）
而掉队。报告表现为：

```
稳态段 : 起点在线 3/6
判定   : 不干净……中途退出 3 个玩家
失败原因（去重，最多 1 条）: 业务返回非成功码: cmd=80_16, resultConst=176007
```

**这行失败原因完全指不出方向** —— 读的人会去查"服务端为什么拒绝"，而真相是
**编排让非队长发了队长专属请求**。会合点那一块反而是干净的（发布 3 / 取走 3 / 等超时 0），
所以"跨玩家配对成功"与"角色权限分错"可以同时成立 —— 只看会合点判不出来。

**服务端事实**（`SwornHandler.getRecommendSwornUsers`，`SwornHandler.java:796`）：

```java
if (swornTeamInfo.getTeamMasterId() != user.getId()) {
    SwornResultConst.USER_NOT_TEAM_MASTER.putResultConstToMessage(response);
    return;
}
```

同一条守卫也出现在 `80_13`（拉申请列表，`:562`/`:618`）与 `80_8`（同意加入，`:662`）。
**判据**：写多玩家编排时，凡是"队长才能做"的请求（拉申请 / 同意 / 拉推荐列表），
都要用 `<when role="leader">` 包起来；只读自己状态的（`80_0`）与榜类（`80_4`）两人都发。

**做法**：`scenarios\sworn-team-pair.xml` 的 `<steady>` 改成
`80_0` + `80_4` 两人都发、`80_16` 只在 `leader` 上发。**代价**：两个角色的请求密度不再相等
（队长每轮 3 条、队员 2 条）—— 这是业务事实，**不要**为了让数字对齐而给队员补假请求。

**验证（正式服，`--players=6 --rampUp=30 --duration=30`）**

| | 改之前 | 改之后 |
|---|---|---|
| 稳态起点在线 | 3 / 6 | **6 / 6** |
| 业务成功率 | 99.728% | **100.000%** |
| 失败原因 | `cmd=80_16, resultConst=176007` × 3 | 无 |
| 会合点 | 发布 3 / 取走 3 / 等超时 0 | 发布 3 / 取走 3 / 等超时 0 |
| 判定 | 不干净（中途退出 3） | **干净** |

**留底**：`platform-results/2026-09-23_110612-fleet/`（改前）、`platform-results/2026-09-23_111159-fleet/`（改后）。

**顺带验证到的一件事**：`createTeam` 对 `176004` 的"退掉残留再试一次"在正式服真的生效 ——
30 档 `sworn-read`（`platform-results/2026-09-23_105738-fleet/`）里 30 个号全是上一轮留下的 1 人队，
第一发 `80_2` 全部回 `176004`，清理重试后**全部成功**（峰值在线 30/30、无掉队）。
注意**它仍被计成 30 次业务失败**（`业务成功率 99.852%`）—— 这个数是"账号池复用"的产物，
不是服务端拒绝；读这个报告时不要把它当容量信号。

---

## 二·九、舰队压测的五个开关 + 一个环境天花板

**为什么单列一节**：实测下来，"看起来是服务端到顶"的原因里，**大部分其实是这几个开关没配对** ——
账号池的一次性状态、窗口口径没分段、密度提不上去、前提没养成、以及一个完全静默的
每 IP 连接上限。先看总表，再按需读下面每一条。

| 开关 / 事实 | 解决什么 | 代价 / 陷阱 | 判据 |
|---|---|---|---|
| `--accountPool` + `--accountCooldownMs` | 账号复用（不再每轮造新号） | 账号带**一次性状态**（每日一次进度、残留队伍） | 取不到号 → 报告里"取不到账号" |
| `--maxConcurrentLogins` | 登录风暴（同时几百条建连） | **换来单次登录延迟**（8→24：p95 3.4s→6.6s）；吞吐只 +50~70% | **10 秒内登录数**（`idle` 实测 69~72 → 103~123），见下 |
| `--rampUp` | 把"登录爬坡"与"稳态承载"分开出数 | 口径变化 ⇒ **跨轮次比较前必须对齐** | 报告里"起点在线 x/y" |
| `--burst` | 请求密度（串行客户端唯一能提密度的办法） | 只压读模型，**不进 Actor 模块** | 单玩家密度（请求/秒） |
| `--qualify` | 把"等前提生效"挪到压测之前 | 养成要时间（60 个号 45 秒） | 压测里 `176012` 应为 0 |
| `TCPMaxConnLimitPerIP` | **不是开关，是天花板** | 超限**完全静默**（日志里一个字都没有） | 峰值在线"恰好"等于某个整数 |

### 一、账号池：三件不同的事，不要混成一句"错峰登录"

**机制（三件是独立的）**

1. **固定号复用**：`--accountPool=<file>` + `accounts\swpool.tsv`。池是 **LRU 发放**，
   归还后要过 `--accountCooldownMs`（默认 30000ms）才能再发；
2. **登录在途闸门**：`--maxConcurrentLogins`（默认 8）限的是"同时几个登录在途"；
3. **登录错峰**：`--stagger` 是"每 N 毫秒放行一个玩家"。

**后果（会踩到的）**

- **闸门换来单次登录延迟**：30 玩家 / 8 并发实测平均 2.36s。**这是设计代价，不是缺陷**。
- **抬闸门换来的是"吞吐 +50~70%、单次登录延迟约翻倍"，不是"登录失败"（2026-09-23 重测）**：
  旧结论"8 → 24 登录延迟 2.9s→5.9s、登录失败 0→26、超时/断连 6/21→35/75"是在
  `TCPMaxConnLimitPerIP=100` **还在**的时候测的，**已被证伪** —— 那时"登录成功恰好 100"
  就是那个上限（第 101 个连接根本建不起来），失败与超时是**连不上**，不是登录闸门的问题。
  上限放宽到 `1000000000` 后重测（128 个号、`sworn-write`、错峰 100ms、时长 30s）：
  两种闸门都 **128/128 登录成功、0 超时、0 断连**；`gate=24` 唯一还成立的代价是
  **单次登录延迟约翻倍**（p95 3408ms → 6554ms）。
- **登录吞吐确实随在途并发上升，但是递减收益**（专门用 `idle` 量：错峰 30ms、爬坡 10s，
  这样"在途上限"才是唯一约束；错峰 100ms + 爬坡 20s 时 128 个号在爬坡段内就全上完了，
  登录延迟指标会被截断成 0，**量不出差别**）：

  | 闸门 | 10 秒内登录数（两轮） | 登录 p50（两轮） | 失败 |
  |---|---|---|---|
  | 8 | 72 / 69 | 1048 / 1114 ms | 0 |
  | 24 | 123 / 103 | 1835 / 1769 ms | 0 |

  ⇒ **`8` 不是"在防一个 8 的硬上限"，它把登录吞吐钉在 ~7/s**。要快速爬坡大档位（128/300+）
  就抬到 24（10 秒内多上 50 个号）；但 `gate=24` 的登录 p95 已到 6.5s，而请求超时是 10s，
  **不建议再往上抬**。只要"单次登录延迟"这个指标干净就保持 8。
- **账号带一次性状态**（复用号会撞）：`sworn-write` 每轮消耗"当天没用过"的号
  （`8_0_1` 购买挂在 `finishTimesLimit="1"` 的任务项上，否则回 `8004 REACH_BUY_TIMES_LIMIT`）；
  `sworn-read` / `sworn-ready` 建队后不退队，复用号会撞 `176004 USER_ALREADY_IN_TEAM`。
- **档间污染**：同一进程连跑 `--sweep` 会被上一档的余波干扰（实测 30 档从 clean 变崩）。
  要**逐档独立进程**，或**档间加冷却**（实测 35s 够）。

**做法**：档位能不能往上加**只看 `denied`**（精确信号），`peak` 只当**下界**。

**证据**：`AccountPoolTest`、`PlayerFleetLoginStormTest`；隔离实验（单独跑 30 档 clean
⇒ 30 档的崩是**档间污染**，不是账号池缺陷）。
闸门重测的原始输出留在 `target\_lg1/_lg2.txt`（idle，错峰 100ms）、
`target\_lb1.._lb4.txt`（idle，错峰 30ms，**量吞吐用这一组**）、
`target\_lw1/_lw2.txt`（`sworn-write`，与旧结论同配置）。

### 二、`--rampUp`：把"登录爬坡"与"稳态承载"分成两段出数

**触发条件**：任何一轮压测。缺省是 **auto = 登录错峰 × 玩家数**。

**后果（不分段的代价）**：原口径"稳态窗口从进程启动起算"，于是登录慢的档位里
窗口大部分时间在等人上线 —— 报出来的吞吐只覆盖实际跑起来的那部分，
而读者会把它当成"全部玩家同时在线的吞吐"（128 档实测因此只有约 100 个在窗口内上线）。

**做法**

- ① 爬坡段 = 启动 → `--rampUp` 秒；② 稳态段 = 之后 `--duration` 秒，
  **期间继续登录的新人照常计入**（不排除）；
- **报告里的数按段读**：承载量看**稳态段**（吞吐、p50/p95/p99、超时/断连）；
  登录铺得开吗看**爬坡段** + 稳态段的"起点在线"；这一轮算不算干净看**全程**口径；
- ⚠ **口径变了**：同一 60 档旧口径 202.3 请求/秒、新口径 282.3 ——
  **跨轮次比较前必须先对齐口径**；
- ⚠ **auto 对大规模太短**（128 档 auto=12.8s 只登上 37 人）⇒ 报告会按
  **本轮观测到的登录速率**外推建议值（`rampUp × players / 起点在线`）。
  **不要用经验常数**：实测 20s 只上了 43/60，而旧公式建议"调到 12 秒"（比现状还短）。

**已知边界效应（会看到，不是缺陷）**：稳态段可能出现"成功数 > 请求数"（实测差 2~3 条）。
原因：`attempts` 与 `successes` 是两个独立 `LongAdder`，快照不是原子的 ——
"边界前发出、边界后收到响应"的请求会分别落进两段。**全程口径不受影响**，报告会就地说明。

**证据**：`FleetConfigTest.rampUpDefaultsToStaggerTimesPlayers` /
`explicitZeroRampUpIsDistinguishableFromAuto` / `negativeRampUpIsRejected`、
`FleetRunTest.throughputCountsOnlyTheSteadySegment` / `loginSamplesSplitAcrossSegmentsWithoutLoss`；
**敏感性验证 2 处，各 1:1**（吞吐口径 / 登录分桶）。

### 三、`--burst`：串行客户端提密度的唯一办法

**触发条件**：想提高请求密度（单玩家每秒发几条）。

**后果（口径别搞错）**：对**串行**客户端（一条请求结束才发下一条，这是本项目定的真实形态），
**"重复整轮"提不了密度** —— 密度 = `1 / Σ(每轮各条请求的延迟)`，
重复整轮只是把 Σ 翻倍、轮数减半，密度不变。
要提密度只有两条路：**加玩家数**（线性）或**在重请求之后跟一串轻请求**。

**做法**：`--burst=<n>` 在每轮末尾（**含最后一轮**）连续补 n 条 `80_0`（轻读）。

- **只支持读型脚本**（`SUPPORTS_BURST = {sworn-read, sworn-ready}`）：轻读要求玩家**在队里**，
  而 `sworn-write` 每轮以退队收尾 ⇒ 退队后发 `80_0` 必然回 `176005`。
  用错脚本在**开跑前**报错并说明原因，而不是跑出一堆业务拒绝让人去查脚本；
- 实测（60 玩家）：单玩家密度 **1.92 → 7.38 请求/秒（3.8 倍）**，稳态吞吐 115.5 → 443.0；
- ⚠ **它提的是"请求密度与 handler 压力"，一条消息都不进 Actor 模块**
  （`80_0` / `80_4` / `80_16` 走读模型）。别把"请求数上去了"读成"模块被压得更狠了"；
- ⚠ **p95 反而变快不是"服务端变快了"**：突发加的是轻请求（p50 4ms），
  把重请求（`80_4` p95 约 500ms）的占比摊薄了 —— 这正是"提的是密度、不是单条延迟"的体现。

**证据**：`PlayerFleetTest.burstAddsLightReadsToEveryRoundIncludingTheLast`；**敏感性验证 1:1**。

### 四、`--qualify`：把"等前提生效"挪到压测之前

**触发条件**：脚本要在登录后立刻用某个业务（例如结义建队），而后门/前置数据的效果
在服务端有**可见性延迟**。

**后果（不做的代价）**：后门（`999_0` / `999_4`）的**响应回来了**，但服务端的
**业务开放判定**还没看到它 ⇒ `80_2` 回 `176012 BUSINESS_NOT_OPEN` ⇒ 玩家中途退出。
实测 60 玩家档稳定掉 13~21 人，**每一轮都被判"前提类退化"**，
放大到 200/300 只会得到一堆不能用的数字。

**做法**：`--qualify=<n>` 一次性把账号养成到"前提已生效、且当前不在队里"，
之后压测用**不走后门**的 `sworn-read`。命令要放在 `resolveTarget` **之后**
（它要真的连服务端）。
<p>
"等前提生效"这件事**只有一处实现**：`SwornTeamOps.awaitBusinessOpen(player[, budgetMillis])`。
`--qualify` 传 60 秒（一次性准备，宁可慢），压测运行期用默认值
（`OPEN_WAIT_BUDGET_MILLIS`，当前 10 秒）。**不要**在别处再内联一段 `176012` 重试循环 ——
那样"预算"就有两份，而两份必然漂移。报错文案与判定细节见 §六·一·二·一。

**做这一步时踩到的三个坑（都会重犯，务必照做）**

1. **清理退队必须等落地**：只发不等待等于没清（退队是异步 RMI 回调，`swornTeamId` 要归零）——
   实测第一次 **0/60** 全失败，加 `awaitTeamGone` 后 **59/60**；
2. **队名有两条拒绝路径**：`50005`（本服屏蔽词库）与 **`113 UNSUPPORT`（微信文本检查，
   `WechatTextCheckService.validText` 在 `suggest != "pass"` 时返回）**。
   只认一条会把"这个名字不行"当成"服务端不支持建队"——
   实测 `swpool-000045` **每次都**拿 113（确定性复现）；
3. **养成必须按"发放顺序"取号**（`AccountPool.acquireOrder`）：池是 LRU，
   按名取前 n 个与"接下来会发的号"**交集为 0**，养了等于没养（`176012` 一个都没少）。

**证据**：同一配置养成前 / 后 —— 稳态起点在线 42/60 → **60/60**、
业务成功率 97.865% → **100.000%**、中途退出 21 → **0**、
稳态吞吐 443.0 → **492.6 请求/秒**、判定"不干净（前提类）" → **干净**。

### 五、`TCPMaxConnLimitPerIP`：一个**完全静默**的环境天花板

**触发条件**：压测端与游戏服**同一个 IP**（本机压测就是这样：两边都是 `127.0.0.1`）。

**后果**：`server/业务服的 src/main/config/msConfig.xml` 的
`<TCPMaxConnLimitPerIP>100</TCPMaxConnLimitPerIP>`（line 10）生效时，
**服务端 info/error 日志里一个字都没有**，`denied=0`，`peak` 最大只有 2。
现象是**峰值在线"恰好"卡在一个整数**：实测 200 / 300 档都恰好只登上 100 个玩家，
`--rampUp` 给 120s / 150s 都一样。它会被误读成"服务端到顶"或"压测端到顶"。

**做法**

- **判据**：峰值在线恰好等于某个整数、而 `denied=0`、error 日志 0 条 ⇒ **先查这条配置**；
- 要放大规模只能放宽它（例如 1000；总上限 `TCPTotalMaxConnLimit=10000` 远在范围内），
  然后**重启主服**；
- ⚠ 这属于**测试环境临时放宽**：必须记成"测试环境放宽"、**不能当生产建议**
  （这条配置本身是防单 IP 连接洪水的）；放宽后重跑，并把"放宽前后的同一档位"一起留底，
  结论里写清"本机压测端与主服同 IP，因此放宽的是本机 IP 的上限"。

**证据**：`msConfig.xml` line 7 / line 10；放宽到 `1000000000` 后 500 档实测
登录 500/0、峰值在线 436/500、稳态 **1187.7 请求/秒**、业务成功率 100%、
超时/断连 0/0、`denied=0`、error 日志 0 条。

**顺带修掉的一个真缺陷（与天花板无关，独立保留）**：`WebSocketTransport.open()` 原来
用 `syncUninterruptibly()` 等建连与 WS 握手 —— **没有超时**。而登录许可只覆盖
"建连 + 登录"，所以一个"TCP 连上了但握手永远不完成"的连接会把许可**永久**占住
（8 个就够堵死整场压测）。更直接的证据：**`FleetConfig.loginTimeout`（默认 15s）
被声明、被解析、被 copy、有访问器，但全仓没有任何地方使用它** —— 它正是缺的那个上界。
回归用例 `WebSocketTransportTest.handshakeTimeoutFailsFastInsteadOfHangingForever`
（黑洞服务端：接受 TCP 但一个字节都不回）；**敏感性验证 1:1**（还原成无上界写法后
该用例挂到测试超时 60s 才失败，且只有它失败）。

---

## 二·十、包结构：四层，单向依赖（2026-09-23 拆包）

`com.zyd.game.windowbench.fleet` 原来一个包里塞了 27 个文件（引擎 + 业务 + 脚本），
可读性差。现在按关注点分成四层，**依赖方向严格单向**：

> **每层的"定位 / 依赖方向 / 并发约定 / 边界"现在写在各自的 `package-info.java` 里**
> （2026-10-26 补，11 个包全覆盖），由 `PackageDocumentationTest` 守着 ——
> 新增包忘了写包文档会直接失败。本节保留的是**为什么这样分层**的取舍与代价，
> 不再重复"哪个类放哪个包"。

| 包 | 放什么 | 允许依赖 |
|---|---|---|
| `fleet` | 引擎：`VirtualPlayer` / `PlayerFleet` / `FleetConfig` / `FleetMetrics` / `FleetRun` / `CapacityReport` / `AccountPool` / `ZoneResolver` / `Scripts`（只有表）/ `PlayerScript`（接口） | **不认识任何具体业务与脚本**，只依赖本包 |
| `fleet.sworn` | 结义领域：`SwornProtocol`（协议事实）/ `SwornTeamOps` / `SwornShopOps` / `SwornReadPath` / `TeamNameGenerator` / `Backdoor` / `AccountQualifier` | `fleet` |
| `fleet.script` | 内置脚本 5 个 + 注册入口 `BuiltinScripts.install()` | `fleet` + `fleet.sworn` |
| `fleet.cmd` | 编排原语（XML 标签 → 业务动作） | `fleet` + `fleet.sworn` |

**为什么要拆**：引擎侧一旦"认识某个具体脚本"，加一个脚本就要动引擎，
而"这一轮压的是什么"在引擎里也不再可见。拆完之后
"加一个脚本 = 加一个文件 + 一行 register"，"加一个业务动作 = 加一个类"。

### 一、三条必须守住的规则（破了就出包级循环）

1. **`fleet` 不得引用上面三层**（连 javadoc 的 link 标签也不要，见第 3 条）。
   所以 `FleetConfig` 的默认脚本名是<b>字面量</b> {@code "idle"}、
   `SUPPORTS_BURST` 是<b>字面量</b> {@code {"sworn-read","sworn-ready"}}，
   而 `Scripts` 里<b>没有</b> `Scripts.IDLE` 这类常量。
2. **`fleet.sworn` 不得引用 `fleet.script` / `fleet.cmd`**（那两个在它上面）。
3. **下层不得用 Javadoc 的 link 标签指向上层**，一律写成代码字面量
   （例如 `{@code SwornReadScript}`）。判据不是"我觉得"，而是
   **doclint 输出必须是 0 行**：跨包未导入的 link 会被 doclint 直接报成
   `error: reference not found`。把上层类写成全限定名的 link 虽然能骗过 doclint，
   但等于把反向依赖写进文档 —— 同样不要做。

### 二、拆包带出来的四处"看不见的耦合"（都已修）

拆包的价值恰恰在于它**逼你把归属想清楚** —— 下面四处原来能编译，只是因为同包：

| 原来 | 问题 | 现在 |
|---|---|---|
| `PlayerFleet` 自己调 `Scripts.byName(config.script())` | 引擎藏着一次注册表查找；忘了 `install()` 会在这里炸 | 构造函数显式收 `PlayerScript`，由 `FleetMain` 传 |
| `PlayerFleet` 调 `SwornReadPath.burstLightReads(...)` | 引擎认识"结义轻读"这个具体业务 | `PlayerScript` 加 `burst()` / `burstDescription()`，脚本自己覆写 |
| `FleetRun` / `FleetMain` 的报告里硬编码 `SwornProtocol.CMD_INFO` | 同上，而且报告文案与实际行为会各写一份 | 取 `script.burstDescription()`（只有一份定义） |
| `SwornProtocol` 的返回码 / `SwornShopOps` / `TeamNameGenerator.ALPHABET` 是包级私有 | 同包时看不见；跨包使用点全编译不过 | 改 `public` —— 它们本来就是"协议事实"，藏起来只会逼使用方各抄一份常量 |

### 三、`BuiltinScripts.install()` 是**显式**的，忘了会怎样

注册表在 {@code fleet}、脚本在 {@code fleet.script}，所以"装脚本"必须有人做一次：
`FleetMain.run()` 的第一件事就是 {@code BuiltinScripts.install()}
（必须在 `--list-scripts` 与 `FleetConfig` 加载**之前**）。

- **忘了调的表现**：`script 不存在: 'idle'，可用: （空）` ——
  看到"可用: （空）"就是这里，不是脚本名写错了。
- 用例里也要调（`PlayerFleetTest` / `FleetConfigTest` / `FleetRunTest` / `BackdoorScriptTest` /
  `CommandScenarioTest` / `CrossPlayerScenarioTest` / `FleetMainTest` / `PlayerFleetLoginStormTest`
  各有一个 static 初始化块）。**新加用例时照抄那一块**。
- `install()` 幂等：注册的是同一批实例，而 `Scripts.register` 只把
  "同名但不同实例"当冲突。

### 四、`SUPPORTS_BURST` 与脚本声明必须一致（有用例守住）

`--burst` 的白名单是配置层的**字面量**表（配置层不能引用 `fleet.script`），
而"支不支持突发"的真正事实在脚本侧（`burstDescription()` 非空即支持）。
两处各写一份必然漂移，且两个方向都是坏消息：

- 白名单**多**了：配置校验放行，跑到 `PlayerScript#burst` 的默认实现上直接抛，压到一半才炸；
- 白名单**少**了：能力明明有却被拦在门外，现象是"这个开关对某个脚本不生效"。

所以 `FleetConfigTest#burstWhitelistMatchesScriptsThatDeclareBurst` 断言的是
**集合相等**（不是包含），同时守住两个方向。

### 五、拆包后必须重跑的验证（判据）

1. `javac` main / test 双 `exit 0`（**新文件要手工登记进 `target\javac-main-args.txt`**，
   忘了的表现是"找不到符号"而文件明明在；移动文件还要把旧路径删掉，
   否则 javac 报"文件不存在"）；
2. 全量用例 `OK (N tests)`；
3. **doclint 输出 0 行**（用的是 `target\javadoc-args2.txt`，**不是** `javadoc-args.txt`）；
4. 替身上两个冒烟：`java @target\fleet-scenario-stub.txt`（30 档干净）与
   `java @target\fleet-pair-stub.txt`（3 队、发布 3 / 取走 3 / 等超时 0）；
5. `--list-scripts` 5 个、`--list-commands` 14 条。

**2026-09-23 实测**：以上五项全绿（`OK (100 tests)` + `OK (268 tests)`；doclint exit 0 / 0 行；
替身上 30 档干净、多玩家 3 队且会合点 `发布 3 / 取走 3 / 等超时 0`）。
吞吐这类数字每轮都不同，**不要拿它当判据** —— 判据是"干净"与"计数自洽"。

---

