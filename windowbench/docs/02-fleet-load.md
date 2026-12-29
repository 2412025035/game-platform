# windowbench 文档：舰队负载、Actor 额度与脚本

> **2026-12-29 重写**：原文中绑定具体业务服与业务脚本的历史实测已归档到
> `archive/module-docs/windowbench/02-fleet-load-legacy.md`，本文只保留现行通用能力、判据与踩坑记录。
> 章节号（§二·四、§二·七·八 …）保持不变，便于代码注释与其它文档里的交叉引用继续有效。


> **LLM 导航（2026-12-29 重组，LLM 先读）**：本文件是入口（§二·四 额度分配、§二·四·一 额度曲线、§二·六 写型负载 + 目录）；其余章节拆到 `windowbench/docs/fleet-load/`，小节号沿用原文。
>
> | 章节 | 文档 | 内容 |
> |---|---|---|
> | §二·四、§二·四·一、§二·六 | 本文件 | 按 lane/类型 cap 分配额度、额度曲线判据、写型负载 |
> | §二·七、§二·八 | `windowbench/docs/fleet-load/scenario.md` | 玩家行为编排（原语库 + XML `--scenario`）、多玩家交互（分组/角色守卫/跨玩家会合） |
> | §二·九、§二·十 | `windowbench/docs/fleet-load/switches.md` | 舰队压测关键开关与环境天花板、包结构分层 |


## 二·四、按 lane 与类型 cap 分配 Actor 额度（`<Lane>` / `<Type>` + `advise`）

> 现行执行资源模型是 **lane**（`CRITICAL` / `NORMAL` / `BEST_EFFORT`，可扩展自定义 lane），
> 旧版的全局 profile 与 `<Module>` 节点均已删除；完整配置说明见 `docs/reference/user-guide/config-game.md` §3.5b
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
