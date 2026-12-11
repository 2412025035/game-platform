# actor-pool 模块约定（`com.zyd.game.actor.pool`，线程池版）

> **2026-12-10 已变更（配置形态以本节为准）**：`actor/actor_runtime.xml` 只剩 `<Common>` / `<Lane>` / `<Type>` 三种节点；
> 执行资源按 lane 分配（`ActorLane`：`CRITICAL` / `NORMAL` / `BEST_EFFORT`，每档窗口独立），
> lane 属性为 `window` / `windowFactor`（**二选一**）以及 `maxMessagesPerSchedule` / `mailboxCapacity` / `lifecycle`；
> `ActorRuntimeProfile`、`<Global>` / `<Sworn>` / `<Module>`、`maxConcurrentTasks` 均已删除，写出来会按未知节点/属性 **启动期失败**；
> 类型只在实测热点上显式声明 `cap`（同一 lane 内 `Σ(cap) ≤ 窗口`），新增 actor 类型零配置。
> 本文下文出现的旧名字 / 旧节点属于历史描述，以本节与 `game-platform/docs/actor-lane-and-scope-refactor-2026-12-09.md` 为准。
>
> **2026-12-10 已落地**：`ActorRuntimeProfile` → `ActorLane`（`CRITICAL` / `NORMAL` / `BEST_EFFORT`）、
> `ModuleActorEntry` → `ActorTypeEntry`、permit 从类型上移到 lane、新增 `ActorScope` + `closeScope`。
> **不保留兼容层**，且 **必须与 `actor-virtual` 同一批次同步改**（`ActorParityWithVirtualTest` 会拦住单边改动）。
> 当前形态与 `actor-virtual` 逐项对齐；线程池版额外保留 `Common.sharedWorkerPoolSize` /
> `sharedWorkerQueueCapacity` 两个键（窗口按池大小封顶）。完整清单见
> **`game-platform/docs/actor-lane-and-scope-refactor-2026-12-09.md`**。
> 本文档下文仍出现旧类型名 / 旧 XML 节点的段落属于历史描述，以本节为准。
本文件登记 `actor-pool`（线程池版 Actor 运行时）的 **局部约定与踩过的坑**。
跨模块通用的规则见仓库根 `.github/copilot-instructions.md`；两边都涉及同一件事时只写一处、另一处指过来。

## 一、定位：与 `actor-virtual` 是同一套设计的两份执行载体

| | `actor-virtual` | `actor-pool`（本模块） |
|---|---|---|
| artifact | `com.zyd.game:actor-virtual` | `com.zyd.game:actor-pool` |
| 包 | `com.zyd.game.actor`（实现 `…actor.internal`） | `com.zyd.game.actor.pool`（实现 `…actor.pool.internal`） |
| mailbox 执行载体 | 虚拟线程（阻塞时让出 carrier） | **固定大小的共享平台线程池** |
| 配置资源 | `actor/actor_runtime.xml` | `actor-pool/actor_runtime.xml` |
| 日志器名 | `com.zyd.game.actor.default` | `com.zyd.game.actor.pool.default` |
| 观测开关 | `com.zyd.game.actor.observe` | `com.zyd.game.actor.pool.observe` |
| 用例 | 157 条 | 166 条（2026-10-24 复核；各含 5 条告警限流 + 8 条 `ActorKeyTest`） |
| 包结构 | 导出包 27 public + `internal` 23（全 public） | 导出包 27 public + `internal` 23（全 public）；**不拆子包的判据见 `actor-virtual` 文档 §四·五** |

**两个模块互不依赖、也不可互换**：`ActorKey` / `ModuleActorEntry` / `ManagedActor` 在两边是不同类型，
一个进程同时装两套时各自独立注册、各自 `ActorRuntimeControl.shutdownGracefully()`。
**不要**为了"复用"让其中一个依赖另一个 —— 那会把"执行载体的选择"变成"类加载顺序的选择"。

## 二、三条本模块独有的规则（改代码前必读）

1. **窗口被池大小封顶**：`window = min(核数 × windowFactor, Common.sharedWorkerPoolSize)`，
   被封顶时打 WARN（带请求值与池大小）。要更高并发必须**同时**抬高 `sharedWorkerPoolSize`；
   只调 `windowFactor` 会被静默截断到池大小 —— 现象是"窗口调大了吞吐不变"。
   代码位置：`ActorRuntimeFactory#capToWorkerPool`。
2. **工作池有界 + CallerRunsPolicy**：池与队列都满时由 dispatcher 线程执行 mailbox，
   所以 `ActorRuntime.runMailbox` 里有"我在 dispatcher 线程上就只跑一个时间片"的保护。
   去掉它 → 单个热点 actor 会把 dispatcher 一直占住 → ready 队列里的其它 actor 被饿死
   （现象是"某些 actor 的延迟突然变成秒级，而 CPU 不高"）。
3. **控制面定时池只有 2 个线程**：watchdog + 周期扫描 + 事件触发的立即扫描共用它。
   减到 1 会让"立即扫描"排队，表现是"事件通道配了却没提前扫"（`ActorRecycleTriggerChannelTest` 守这条）。

## 三、同步 `actor-virtual` 的改动时：哪些文件能直接拷，哪些必须手工合并

两个模块 51 个类里，**只有 10 个文件有差异**（`ActorParityWithVirtualTest` 逐个登记了理由）：
`ActorControlPlane` / `ActorRuntime` / `ActorRuntimeConfig` / `ActorRuntimeConfigParser` /
`ActorRuntimeDefaults` / `ActorRuntimeFactory` / `package-info`
（实质差异：线程池相关 + 整份入口文档；解析器多读并校验 `Common.sharedWorkerPoolSize` /
`sharedWorkerQueueCapacity`），
外加 3 个只有一句 javadoc 措辞不同（`ActorMailbox` / `ModuleActorEntry` /
`ActorRuntimeObservability`，把"虚拟线程"换成"工作线程"）。

**做法**（2026-10-21 迁移时实际用的流程）：
1. 其余 40 个类**直接以 `actor-virtual` 的版本为准**（只改包名）—— 它们本来就是同一份代码，
   手工维护两份必然漂移；
2. 上面 5 个类**以本模块为准**，把 V1 的新增部分挑过来；
3. 挑完编译一次，**用编译器的报错反推可见性**：本模块的 `internal` 包与 V1 一样，
   跨包使用需要 `public`（V1 的 `module-info.java` 里写了这条代价）。

**判据（可执行，别靠眼睛）**：`ActorParityWithVirtualTest` 把"哪些文件允许不同"写成两张表
（主源码 `MAIN_DIFFERENCES` / 测试源码 `TEST_DIFFERENCES`）+ 一张"只在 pool 存在"的表，
并各断言三件事：
① 两边文件集合一致（多出来的必须登记）；② **归一化后仍不同的文件集合等于登记清单**
（新增分叉必须写理由，已同步回去的登记必须删掉）；③ 归一化后逐字相同的文件数
主源码 **≥ 40**、测试源码 **≥ 29**（防止把大批文件都声明成"有意分叉"）。
归一化只抹三样东西：`.pool.internal` → `.internal`、`.pool` → 空、`actor-pool/` → `actor/`。

**改完任一边都跑它**：`mvn -B -o test -Dtest=ActorParityWithVirtualTest`。
实测（2026-10-21，敏感性验证 1:1，两条都做过）：在对端 `ActorTask.java` 里插一行注释 →
失败并点名 `[ActorTask.java]`；在对端 `internal/ModulePermitGateTest.java` 插一行注释 →
失败并点名 `[internal/ModulePermitGateTest.java]`；删掉后恢复绿。

**当前登记**：
- 主源码 **9 个有意分叉**：`ActorRuntimeConfig` / `ActorControlPlane` / `ActorRuntime` /
  `ActorRuntimeDefaults` / `ActorRuntimeFactory`（线程池语义）+ `ActorMailbox` / `ModuleActorEntry` /
  `ActorRuntimeObservability`（各一句 javadoc 措辞）+ `package-info`（整份重写）；
- 测试源码 **3 个有意分叉**：`ActorPublicApiSurfaceTest`（按各自 module-info 改写）/
  `ActorRuntimeConfigTestAccess`（多两个池专属校验）/ `ActorRuntimeWindowSizingTest`（多测封顶）。
  原先另有 3 项（`ActorManagerRoutingTest` / `ActorPassivationSemanticsTest` / `ActorModuleRebindGuardTest`）
  是"池版更严"的写法，**2026-10-21 已回迁给 `actor-virtual`**，现在两边逐字相同（见 §三·一）；
- 测试源码 **2 个只在 pool 存在**：`ActorThreadPoolExecutionTest`（池独有规则）、本守卫自身。
- **文档**（源码树里的 `.md`，第 4 条断言 `sourceTreeDocsMustBeRegistered`）：
  `actor-key-rules.md` 登记为"有意不同"（池版正文前多一段本包独有规则 + 两行"工具脚本/容量测试工程"改成"本包未提供"）；
  `actor-stateful-design.md` 登记为"只在 `actor-virtual`"（198KB 的虚拟线程版实测记录，本包刻意不复制、只在规则文档里指过来）。

**2026-10-21 的同步结果**（用户要求"把适宜的修改从 virtual 同步到 pool，线程池实现不动"）：
从 V1 补齐了 5 个用例类（`ActorRuntimeConfigTest` / `ActorRuntimeSmokeTest` / `ModulePermitGateTest` /
`ActorObservationTest` / `ActorMailboxBackpressureTest`，共 **17 条**），
并把 `Throws` 的 javadoc、`ActorRuntimeFactory` 的一处 `{@link}` 措辞、测试里的 import 顺序对齐。

### 三·一、反方向（pool → virtual）的 4 项已回迁（2026-10-21 起，2026-11-13 补第 4 项）

这 4 项都**与执行载体无关**，是"池版先踩到、但两边都成立"的写法，因此回迁给 `actor-virtual`：

| 项 | 池版原写法 | 为什么两边都该这样 |
|---|---|---|
| `ActorPassivationSemanticsTest` | 先 `waitUntil(destroyCalls >= iterations)` 再断言"恰好一次"，并留 200ms 观察期 | `onDestroy` 是投递到执行器**异步**执行的，虚拟线程同样异步 —— 原来"派发返回后立刻断言"是构造上的竞态（V1 实测 8 次运行 0 次失败，只是概率低）。等待 + 观察期反而**加强**了"多调用一次"的检出 |
| `ActorManagerRoutingTest` | 走 `ActorRuntimeFactory.resolveWindow`（生产 javadoc 声明的唯一入口） | 原写法自己拼 `resolveMaxConcurrentTasks`，只拿得到 `Common` 级倍数与默认下界；一旦某档位配了 `windowFactor` / `minWindowFactor` 覆盖，用例算出的窗口就和实际不一致 |
| `ActorModuleRebindGuardTest` | `discarded += …` + 以 `orphanMailboxCount() > 0` 为循环条件 | 原写法以"本次返回 0"为条件、且丢掉部分成功的计数；新写法与 API 契约（"未成功的稍后可再调一次"）一致，并把根因（shutdownModule 的 20ms 补投落在 passivation 退避边界上）写进注释 |
| `ActorScheduleFailureTest`（2026-11-13） | 读并发许可前先 `assertPermitsReturnedTo(4)`（`waitUntil` 轮询到 4，20 秒上限） | `permits.release()` 在 `runMailbox` 的 `finally` 里，**消息执行完、future 已完成之后**才跑 —— 所以"future 已完成"不等于"许可已还"，立刻读会读到少一个的中间态。实测：全聚合满载构建里 `expected:<4> but was:<3>`，而单独跑该用例 4/4 全绿。等待不削弱断言：真泄漏永远回不到 4，20 秒后照样失败并打印当时的实际值（敏感性验证：把目标改成 3 → 20.21 秒后失败） |

**判据**：差异是否由"执行载体"引起。是 → 留在 `TEST_DIFFERENCES`（例如 `ActorRuntimeWindowSizingTest` 的封顶用例、
`ActorRuntimeConfigTestAccess` 的两个池专属校验）；不是 → 两边必须逐字相同，`ActorParityWithVirtualTest` 会强制这一点。
**主源码没有可同步的项** —— 逐文件比对后，5 个差异文件全是执行载体差异，其余 42 个已经逐字相同。

### 三·二、**不要整份覆盖本模块的副本**（2026-10-26 实测踩到，差点把有意差异抹掉）

**触发**：把 `actor-virtual` 的改动同步过来时，图省事用"读 virtual 全文 → 只换包名 → 写回 pool"整份覆盖。

**后果**：`ModuleActorEntry.java` 在本模块**本来就有一处已登记的有意差异** ——
javadoc 里"会长期占用窗口与**工作线程**"（虚拟线程版是"与 **carrier**"），
因为它描述的是本模块的执行载体。整份覆盖把这句话改回了 carrier，于是两边变成逐字相同。
`ActorParityWithVirtualTest` 抓到了，但它的报错是
**"清单里登记为'有意分叉'、实际已经一致 —— 请从清单里删掉"** ——
**照着做就等于把有意差异正式抹掉**，而且以后没人会再发现。

**做法**：
1. 同步**整份文件**之前，先看它是否在 `MAIN_DIFFERENCES` / `TEST_DIFFERENCES` 里；
   在清单里 → **只做定点替换**（像本轮改 javadoc 那样：断言命中 1 处，再替换），不要整份写。
2. 看到 parity 报"登记为有意分叉、实际已一致"时，**先问"是我把它改一致了，还是登记真的过时了"**：
   `git diff` 不可用（本仓库不是 git）时，用"归一化后逐行比对"把差异行打出来 ——
   本轮就是这么定位到第 38 行的。
3. 修完再跑 parity，绿了才算同步完成。

## 四、用例：192 条，两个 surefire execution

运行：`cd game-platform/actor-pool && mvn -B -o test`

- `default-test`：137 条（观测面保持生产默认：关）
- `observation-enabled-test`：15 条（`ModulePermitReporterTest`，带 `-Dcom.zyd.game.actor.pool.observe=true`）

**为什么必须分两个 JVM**：与 `actor-virtual` 完全相同 —— `ModulePermitGateTest` 守"观测关着时热路径不写原子量"，
而 `ModulePermitReporterTest` 的断言在观测关闭时恒为 0。`ActorObservation.ENABLED` 是 `static final`，
"在用例里现设属性"无效（谁先初始化谁说了算）。**看到这两类里任何一类整类失败，先查是不是被合到一个 JVM 了。**

用例清单与 `actor-virtual` 一一对应（多三条本模块独有的守卫，见下），
其余清单不在这里重复 —— 见 `game-platform/actor-virtual/copilot-instructions.md` §六·三。

**本模块独有的三条守卫**：
- `ActorParityWithVirtualTest`（3 条）：与 `actor-virtual` 的差异清单（见 §三）—— 这是"两份实现不许悄悄分叉"的唯一机制；
- `ActorPublicApiSurfaceTest`（4 条）：公开面冻结（30 个 public 顶层类型）、`module-info` 只导出
  `com.zyd.game.actor.pool`、导出包的公开成员不得出现 `internal` 类型；
- `internal/ActorThreadPoolExecutionTest`（5 条）：池大小封顶窗口、CallerRunsPolicy 下不饿死其它 actor、
  `sharedWorkerPoolSize` / `sharedWorkerQueueCapacity` 的校验。

**敏感性验证（1:1，实测）**：给 `module-info` 加一行 `exports com.zyd.game.actor.pool.internal;`
→ `ActorPublicApiSurfaceTest` 失败；在对端 `ActorTask.java` 插一行注释 → `ActorParityWithVirtualTest` 失败。

**测试侧桥**（与 V1 同名同职责，各一份）：`ActorEntryTestAccess` / `ActorRuntimeConfigTestAccess` / `Throws`。
本模块的 `ActorRuntimeConfigTestAccess` 多两个方法（`validateSharedWorkerPoolSize` /
`validateSharedWorkerQueueCapacity`），因为这两个键是线程池版独有的。

### 四·一、全量构建时两个"等 30 秒"的用例会**假红**（2026-11-20 实测）

**现象**：`mvn -o install`（13 模块全量）跑到本模块时
`ActorStatefulTest.shouldSerializeStateMutationWithoutBusinessLocks`（`assertTrue(finished.await(30, SECONDS))` 超时，
用例耗时 35.19s）与 `ActorShutdownPassivationTest.shouldPassivateAfterBusyWorkWhenShutdownStartsWhileActorIsBusy`
（`expected:<1> but was:<0>`）失败；单跑这两个类 12/0/0 全绿，重跑全量即绿。

**触发条件**：全量构建时 `engine` 的端到端用例与 `windowbench` 的压测用例同时在跑，CPU 被压满。
与 `actor-virtual` 的同一现象（见那边的 §六·五）同源：**等待类断言在满载机器上不可靠**。

**做法**：看到这两条红先单跑确认，再重跑全量；**不要**调大 `await(30s)` 或把 passivation 的等待改成"多等一会儿" ——
那样会让「串行化被破坏、消息真的卡住」这种真缺陷也变成假绿。
证据：`platform-results/2026-11-20_reload-broadcast-2proc/full-build-attempt1-flaky-actor-pool.log`（红）
与同目录 `full-build.log`（绿）。

## 五、配置：`actor-pool/actor_runtime.xml` 本模块自带默认值，消费方可覆盖（2026-12-10 变更）

与 `actor-virtual` 同一个设计：配置放在 `src/main/resources/actor-pool/actor_runtime.xml`
（随模块发布），模块用例与消费方读同一份；消费方在自己模块里放一份即可覆盖。
「哪份生效」由启动日志给出：一份时 INFO（`config source: <url>`），多于一份时 WARN 并列出全部副本
（第一份生效）。默认值里**不写** `Type`（它必须对应已登记类型，否则消费方一启动就失败）。

比 V1 多两个键（都在 `<Common>` 下）：
- `sharedWorkerPoolSize`：共享工作线程池大小，**也是窗口的封顶值**；
- `sharedWorkerQueueCapacity`：工作池的有界队列容量（满了走 CallerRunsPolicy）。

### 五·一、**未知节点 / 未知属性一律启动期失败**（2026-11-10，消费方契约变化）

**触发条件**：消费方的 `actor-pool/actor_runtime.xml` 里写了引擎不认识的键 —— 拼错一个字母
（`sharedWorkerPoolSise`）、把档位键写到 `<Common>` 上（`maxConcurrentTasks` 而不是
`moduleMaxConcurrentTasks`）、节点名拼错（`<Commom>`）、或写了两个 `<Global>`。

**以前的行为**：DOM 的 `getAttribute` 对不存在的键返回**空串**，解析器把它读成"没配"并回退默认值 ——
**启动成功、日志干净、行为与"故意不配"完全一样**。

**为什么池版比虚拟线程版更需要这条守卫**（这是两边**不能照抄**的地方）：

| 拼错的键 | `actor-virtual` 的后果 | `actor-pool` 的后果 |
|---|---|---|
| `windowFactor` | 窗口 = 核数 × 默认倍数 → 1 核机器上额度 256 > 窗口 → **启动失败**（响亮） | 窗口 = `min(核数 × 默认倍数, sharedWorkerPoolSize)`，被**封顶键吸收差异** → 静默按更小的窗口跑 |
| `sharedWorkerPoolSize` | 无此键 | 回退默认 512 → 窗口被 512 封顶，**不报错、不 WARN**（因为"没超过池大小"）→ 吞吐被静默限制住 |
| `sharedWorkerQueueCapacity` | 无此键 | 回退默认 → 反压行为与预期不同 |

一句话：虚拟线程版拼错常常**自己就炸**；池版多一个封顶键，会把差异吸收成"能跑但更慢" ——
而这正是仓库文档反复强调的最难查的那类故障（不报错，只是慢）。

**现在的行为**：`ActorRuntimeConfigParser.validateStructure` 在 `requireChild` **之前**跑，
抛出的异常带最接近的合法名，例如
`Unknown attribute windowFctor on <Common>, known=[...] (did you mean windowFactor?)`。
`xmlns` / `xmlns:*` 被豁免（文档元数据，不是配置项）。

**为什么用"启动失败"而不是"WARN"**：WARN 会被忽略，守卫就退化成一条没人看的日志。
这与本模块既有约定一致 —— 带着"以为配了其实没生效"的配置启动，排查成本远高于启动失败。
唯一的例外仍是 `lifecycle` / `recycleTrigger` 写了不认识的枚举名（回退 + WARN）：
那至少还有一条痕迹，而属性名写错连痕迹都没有。

**守卫**：`ActorRuntimeConfigUnknownKeyTest`（**13 条**）：与虚拟线程版的 **11 条逐条对应**
（覆盖属性拼错、档位属性拼错、无接近名时不猜、节点拼错、重复节点、根节点属性、
`xmlns` 豁免、`<Common>` 上写档位键、多 `<Module>` 合法、白名单冻结、报错文本确定性），
**多 2 条**池版独有键的拼错（`sharedWorkerPoolSize` / `sharedWorkerQueueCapacity`）。
白名单冻结表含那 2 个键。
敏感性验证：注释掉 `validateStructure(root)` → 13 条里 **10 条红**（1:1）；
把 `sortedNames` 改成不排序 → `errorMessageIsDeterministic` 单独红（1:1）。

**报错文本必须确定**：白名单用 `Set.of(...)`，它的迭代顺序**每个 JVM 启动都不同**，
直接用 `Set.toString()` 会让同一条错误在两次启动里打出两段不同文本（对着日志 diff 会以为配置变了）。
所以 `known=[...]` 与 `did you mean X` 都走 `sortedNames()`；平局按"更短优先、其次字典序"挑。

**失效条件**：消费方若确实需要"允许未知键"（例如同一份文件被两个版本的框架共用），
那就该显式加一个开关并在文档里写明代价，**不要**把守卫改成静默 WARN。

### 五·二、`<Module name>` 写错 → **登记期 WARN**（2026-11-10）

与虚拟线程版**同一条判据、逐字相同**（`nearMissConfiguredModule` 是纯函数，
`ModuleActorEntry.resolvePermit` 在登记期无条件调一次）。池版独有的两点判断：

1. **为什么池版同样需要**：池版窗口被 `sharedWorkerPoolSize` 封顶，但那是"档位窗口"，
   与"某个模块的额度来自配置还是默认"**无关** —— `<Module>` 覆盖不生效这件事两边一模一样。
2. **为什么不因封顶改口径**：封顶影响的是窗口上界，而本判据看的是
   `source` 是 `override(<Module>)` 还是 `default(Common)`，两者不相交。

**为什么这是最隐蔽的一类**：覆盖不生效、额度仍用 `Common.moduleMaxConcurrentTasks`，
启动日志 `source=default(Common)` 与"故意没配"**逐字一样**。
原本那条 `ModulePermitReporter.warnUnmatchedModulesOnce()` 只跑在周期上报里，
被 `ActorObservation.ENABLED` 门控、**默认关闭** → 默认部署下完全静默。

**三条门控**（同时满足才 WARN，所以不会变成噪声）：要求配置决定 / 配置里无同名 /
配置里有一条只差一点。**不升级成启动失败**：名字接近只是"很可能"，而"只给部分模块配额度"是合法用法。

**残留缺口（已知）**：配置的模块名与任何已登记模块都**不像**时（`shop_module` vs `shop`），
本判据不命中，仍只有被门控的周期告警能发现。

**守卫**：`ModulePermitNearMissWarnTest`（**11 条**，与虚拟线程版逐字相同、只改包名）。
敏感性验证同虚拟线程版（1:1）。

## 六、与 engine 的关系

`engine` **只依赖 `actor-virtual`**（`game-platform/engine/pom.xml`）。本模块目前**没有生产消费方**：
它是被保留下来的第二实现，供"需要固定平台线程数"的场景切换。要接进来时：
1. 消费方 pom 加 `com.zyd.game:actor-pool`；
2. 业务侧把 `import com.zyd.game.actor.*` 换成 `com.zyd.game.actor.pool.*`（两套 API 同名不同型，不能混用）；
3. 日志配置加 `com.zyd.game.actor.pool.default` 一条（漏了会让本模块日志静默落到 root）。

## 七、构建

```
cd game-platform/actor-pool
$env:JAVA_HOME="<user-home>\.jdks\ms-25.0.4.1"
mvn -B install
```

- 在聚合构建里（`game-platform/pom.xml` 的 `<modules>`，紧跟在 `actor-virtual` 之后），
  `cd game-platform && mvn -B install` 会一起构建。
- 与 `actor-virtual` 一样只依赖 `slf4j-api`（编译期）+ `java.xml`（解析配置）；
  **不要**给它加任何自有模块依赖。
