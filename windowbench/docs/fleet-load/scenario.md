# windowbench 文档 §二·七–§二·八：玩家行为编排与多玩家交互

> **来源（2026-12-29 重组）**：原 `windowbench/docs/02-fleet-load.md` §二·七–§二·八，正文原样迁移，小节号沿用。
> 入口与目录见 `windowbench/docs/02-fleet-load.md`。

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
