# actor-virtual 模块约定（artifact `com.zyd.game:actor-virtual`，包 `com.zyd.game.actor`）

> **文档状态（2026-12-29）**：本文件与同包 `actor-key-rules.md`（两版共享的规则正文）以顶部 2026-12-10 变更块为现行口径，正文旧名称 / 旧节点为历史描述；`actor-stateful-design.md` 已归档至 `archive/module-docs/actor-virtual/actor-stateful-design.md`（只读历史记录）。模块文档总览见 `docs/reference/development-index.md` §1.1。
>
> **2026-12-10 已变更（配置形态以本节为准）**：`actor/actor_runtime.xml` 只剩 `<Common>` / `<Lane>` / `<Type>` 三种节点；
> 执行资源按 lane 分配（`ActorLane`：`CRITICAL` / `NORMAL` / `BEST_EFFORT`，每档窗口独立），
> lane 属性为 `window` / `windowFactor`（**二选一**）以及 `maxMessagesPerSchedule` / `mailboxCapacity` / `lifecycle`；
> `ActorRuntimeProfile`、`<Global>` / `<Sworn>` / `<Module>`、`maxConcurrentTasks` 均已删除，写出来会按未知节点/属性 **启动期失败**；
> 类型只在实测热点上显式声明 `cap`（同一 lane 内 `Σ(显式 cap) ≤ 窗口`）。代码构造器 cap 优先，
> 未写代码 cap 时 `<Type cap>` 生效；两者都没有才共享 lane，新增无 cap 类型仍为零配置。
> 窗口公式是 `window` 逐字值或 `核数 × windowFactor`，**没有隐藏的 32 倍下界**；
> 未匹配的 `<Type>` 在引擎启动收尾直接失败。
> 本文下文出现的旧名字 / 旧节点属于历史描述，以本节与 `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` 为准。
>
> **2026-12-10 已落地**：执行资源维度已从「按 actor 类型分档位」改为「按服务等级分 lane」——
> `ActorLane`（内置 `CRITICAL` / `NORMAL` / `BEST_EFFORT`，并已改为可扩展登记表：下游可通过
> `ActorLane.define(name, LanePolicy)` 追加自定义 lane，详见 §三·二）；
> `module` 改名为 `actorType`（只是类型，不再承载额度），`type` 改名为 `variant`，
> permit 从类型上移到 lane（**新增 actor 类型零配置**），并新增 `ActorScope` + `closeScope` 用于
> 按归属域（合服单元）批量关闭 actor。默认 `actor/actor_runtime.xml` 已移至 `src/main/resources`
> 随模块发布（详见 §三）。**不保留兼容层**（旧档位枚举与旧 XML 节点已一次性删除）。
> 当前形态：`ActorTypeEntry(actorType, lane[, cap])`、`ActorLane` + `LanePolicy`、`TypeRegistry`、
> `TypePermitGate`、`TypePermitReporter`、`TypePermitStats`、`ActorScopeIndex`；
> 配置为 `<Common readyQueueCapacity>` + 每个已登记 lane 一个 `<Lane name window|windowFactor ...>` + 可选 `<Type name cap>`。
> 完整清单、配置新形态与 12 条敏感性验证见
> **`archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`**。
本文件登记 `actor-virtual`（ **虚拟线程版** Actor 运行时）的 **局部约定与踩过的坑**。
跨模块通用的规则见仓库根 `.github/copilot-instructions.md`；两边都涉及同一件事时只写一处、另一处指过来。

> **2026-10-21 改名**：模块目录 `game-platform/actor` → `game-platform/actor-virtual`，
> artifact `com.zyd.game:actor` → `com.zyd.game:actor-virtual`。
> **包名与模块名没变**（仍是 `com.zyd.game.actor` / `module com.zyd.game.actor`），
> 所以消费方的 `import` 与 `requires` 都不受影响，只有 pom 里的 artifactId 变了。
> 改名是为了和同级的线程池版 **`game-platform/actor-pool`**（包 `com.zyd.game.actor.pool`）对称：
> 两个都是长期维护的实现，用"actor + 后缀"而不是"actor = 默认、另一个是变体"。
> 两者**互不依赖、也不可互换**，详见 `game-platform/actor-pool/copilot-instructions.md`。

## 一、定位与构建

**定位**：Actor 运行时。模块额度、按 key 串行、邮箱回收、生命周期策略、观测面。
设计目标是"谁都可以依赖它，**它不依赖谁**"——所以它的编译期依赖只有 `slf4j-api` 一个，
**不要**给它加任何上层引擎的依赖（这正是它从 engine 里抽出来的原因）。

**构建**（2026-10-20 更正）：

```
cd game-platform/actor-virtual
$env:JAVA_HOME="<user-home>\.jdks\ms-25.0.4.1"
mvn -B install
```

- 目标 **JDK 25（LTS）**，与 engine 对齐（字节码 major 69）。
- 本机 `JAVA_HOME` 指向 JDK 11，**直接跑 `mvn` 会用错 JDK**（表现是"release 25 不支持"
  或者更糟：构建通过但产物是 11）。
- **不再需要 `-s <自建 settings.xml>`**：`G:\apache-maven-3.9.9\conf\settings.xml` 里那个
  不可见的 U+202A **已于 2026-10-10 删除**，现在直接 `mvn` 可用
  （本地仓库解析为 `G:\apache-maven-3.9.9\repository`）。
  本节此前写的 `-s $env:TEMP\_mvn_settings.xml` 是历史做法，照抄不会错但没必要。
- **本模块已经在聚合构建里**（`game-platform/pom.xml` 的 `<modules>` 第一个就是 actor）。
  所以 `cd game-platform && mvn -B install` 会先构建它；单独构建只在"只改了 actor、想快速验证"时才用 ——
  但注意 engine 依赖的是**本地仓库里的** actor jar，所以改完 actor **必须** `install`
  （只 `test` 的话 engine 那边跑的还是旧 jar）。


## 二、日志出口是 `ActorLog`，不是消费方的日志类

**事实**：本模块的日志一律走 `ActorLog.defaultLog`（唯一出口）。
抽出之前这些类用的是 engine 的 `com.zyd.game.engine.EngineLogger`（该类 2026-10-10 随 engine
包重排移到 `com.zyd.game.engine.log.EngineLogger`，类名与用法未变），
那等于让底层包反向依赖上层引擎 —— 所以迁移时统一换成了本模块自己的出口。

**日志名（改日志配置前必读）**：`ActorLog.defaultLog` 的名字是
**`com.zyd.game.actor.default`**（`本类所在包名 + ".default"`），
而抽出之前是 `com.zyd.game.engine.default`。

**后果**：日志配置（log4j2.xml / logback.xml）是按**日志器名**匹配的。
消费方若只在配置里覆盖 `com.zyd.game.engine`，actor 的日志会
**静默落到 root 的默认级别**上 —— 表现为"抽出去之后 actor 的日志不见了 / 变多了"，
而配置文件里看起来一切正常。做法：消费方配置里加一条
`com.zyd.game.actor` 的 logger 规则。

**判据**：改完日志配置后，确认 actor 的一行日志（例如 runtime 启动时的额度上报）
出现在**预期的那一路**输出里，而不是"没报错就算过了"。

## 三、`actor/actor_runtime.xml`：本模块**自带默认值**，消费方可覆盖（2026-12-10 变更）

**事实**：`ActorRuntimeConfig` 用
`Thread.currentThread().getContextClassLoader().getResourceAsStream("actor/actor_runtime.xml")`
按**固定 classpath 路径**加载；结构为 `Common`（可选）+ **每个已登记 lane 一个** `Lane` + 可选 `Type`。

**2026-12-10 的变更（推翻本节原先的「本模块不带」）**：配置现在放在
`src/main/resources/actor/actor_runtime.xml`，随本模块发布。原先的理由是「同名资源只有一个能生效，
本模块放一份默认值会让『哪份生效』取决于 jar 顺序」—— 这个风险仍在，但处理方式改了：

- 模块用例与消费方读的是**同一份文件**，不会再出现「测试那份单独维护、与发布的悄悄分叉」；
- 消费方在自己模块的 `src/main/resources` 放一份即可覆盖，这是有意的用法；
- **「哪份生效」变成启动日志里的一行事实**：`ActorRuntimeConfig` 加载前会用
  `ClassLoader.getResources(...)` 枚举全部副本，一份时打 INFO（`config source: <url>`），
  多于一份时打 WARN 并列出全部 URL（第一份生效，其余被遮蔽）。

**代价**：消费方忘了放配置不会再多一个「找不到文件」的快速失败 —— 现在拿到的是模块默认值。
所以**消费方必须确认自己的那份真的生效**（看上面那行日志），这是本次变更带来的唯一新增义务。

**默认值里不许放测试专用内容**：`Type` 必须对应一个已登记类型，否则消费方一启动就会因
「未匹配的 `<Type>`」失败。因此默认值里一条 `Type` 都不写，用例断言「默认配置的 `<Type>` 为空」。

### 三·二、下游新增 lane：三件套 + 两个顺序陷阱（2026-12-10）

lane 的**集合**可扩展（`ActorLane.define`），**语义**仍只由代码决定（见 `LanePolicy`）。

**三件套，缺一不可**：

1. **代码登记**（必须早于任何 Actor* 类被触碰，通常放在入口类的静态初始化块）：
   ```java
   static { ActorLane.define("MAIL", LanePolicy.normal()); }
   ```
2. **配置补一段**（每个已登记 lane 都必须有，缺了就是启动失败）：
   `<Lane name="MAIL" window="16" maxMessagesPerSchedule="24"/>`
3. **类型声明用那个常量**：`new ActorTypeEntry<>("mail", ActorLane.MAIL)`。

**陷阱一：登记晚于配置加载**。`ActorRuntimeConfig` 是静态单例，首次被触碰就加载配置并**冻结**
登记表；此后 `define` 抛异常（消息会指明「移到入口类静态初始化块」）。
**陷阱二：`ActorLane` 与 `LaneRegistry` 的静态初始化重入**。内置三个常量必须由 `ActorLane`
**自己创建**再 `register`，不能让常量走 `define`：否则「配置先加载 → `freeze` → `define` → 创建
`ActorLane` → 常量又 `define` 同名 lane」会创建出**第二个实例并覆盖**表里的条目，
而 `ActorLane` 按身份比较，表现为 `actor lane not configured: CRITICAL`。
2026-12-10 在 `actor-pool` 上实测踩到（虚拟线程版只是恰好先初始化过本类才没暴露）。

**名字约束**：`[A-Z][A-Z0-9_]*` 且 ≤ 16 字符。上限来自 `actor_permit_expansion_log.Profile`
（`VARCHAR(16)`，存的就是 lane 名），超长会在运行期写扩容审计时才失败。

### 三·一、**未知节点 / 未知属性一律启动期失败**（2026-11-10，2026-12-10 随 lane 配置更新）

**触发条件**：消费方的 XML 里写了引擎不认识的键 —— 属性名拼错（`windowFctor="32"`）、
节点名拼错（`<Commom>`）、把 `<Lane>` 键写到 `<Common>` 上、写了已废除的旧节点或旧属性、或写了两个 `<Common>`。

**以前的行为**：DOM 的 `getAttribute("windowFactor")` 对不存在的键返回**空串**，
`getIntAttr` 把空串当"没配"回退默认值。于是"文件里写着 32、引擎用着默认值"，
而**日志里没有任何一行**能区分"故意不配"与"名字拼错"。

**现在的行为**：`ActorRuntimeConfigParser.validateStructure` 在读取节点**之前**跑
（顺序很重要：先报"`<Commom>` 是不是想写 `<Common>`"比先报"Missing node"有用得多），
抛出的异常带最接近的合法名：
`Unknown attribute windowFctor on <Lane>, known=[...] (did you mean windowFactor?)`。
`suggestion()` 有两条判据：**候选名以它结尾**（覆盖"少写前缀"这一类，要求长度 ≥ 8）
与**编辑距离**（阈值随名字长度放宽）。两条都不命中就**不给提示**，宁可不说也不误导。
`xmlns` / `xmlns:*` 被豁免（文档元数据，不是配置项）。

**为什么是"失败"而不是"WARN"**：枚举名写错（`lifecycle`）回退时至少还有
一条 WARN 留痕；属性名写错**连痕迹都没有**。而 WARN 会被忽略，守卫就退化成一条没人看的日志。
另外，`<Type name cap>` 若没有对应已登记类型，同样在启动校验（`ActorRuntimeControl.requireConfiguredTypesRegistered`）
**直接失败**（2026-12-10 起不再只靠登记期 near-miss WARN，旧 `TypePermitNearMissWarnTest` 已删除）。

**守卫**：`ActorRuntimeConfigUnknownKeyTest`（**11 条**）逐条钉住"它真的会抛"，
并**冻结属性白名单**（新增/删除一个键必须在 diff 里看得见）。
敏感性验证：注释掉 `validateStructure(root)` → 11 条里 **8 条红**（1:1）；
把 `sortedNames` 改成不排序 → `errorMessageIsDeterministic` 单独红（1:1）。

**报错文本必须确定**：白名单用 `Set.of(...)`，它的迭代顺序**每个 JVM 启动都不同**，
直接用 `Set.toString()` 会让同一条错误在两次启动里打出两段不同文本（对着日志 diff 会以为配置变了）。
所以 `known=[...]` 与 `did you mean X` 都走 `sortedNames()`；平局按"更短优先、其次字典序"挑。

**与 `actor-pool` 的差异（不要照抄）**：池版的 `<Common>` 多两个键
（`sharedWorkerPoolSize` / `sharedWorkerQueueCapacity`），且窗口 = `min(核数 × windowFactor, 池大小)`
—— 多出来的封顶键会把"拼错"的差异**吸收成"能跑但更慢"**，所以池版更需要这条守卫。
用例 **11 → 13 逐条对应**，只多池版独有那 2 条；两边的白名单表**各自冻结**、不共享。
详见 `game-platform/actor-pool/copilot-instructions.md` §五·一。


## 四、包结构：已按 JPMS 拆成"导出包 + internal 包"（2026-10-10 落地）

**现状**：两个包 —— `com.zyd.game.actor`（**导出**，31 个 public 顶层类型）+
`com.zyd.game.actor.internal`（**不导出**，28 个类型，在那里必须是 `public`）。
`module-info.java` 只写 `exports com.zyd.game.actor;`。

**这条结论是 2026-10-10 改的**：本节原先写"**不要拆**，唯一值得拆的时机是引入 JPMS"，
并给出实测数字（50 个类、27 public / 23 包内可见、CORE ↔ 其余四组双向依赖 153/46/26/19/14 行）。
本轮把 JPMS 补上了，于是按当时写下的条件执行拆分 —— 下面是**拆分后重新量的数字**，
两者不要混用。

### 四·一、拆分的机制前提（为什么以前不能拆）

**子目录在 Java 里就是子包，而"包内可见"的作用域是"同一个包"。**
`package a.b.c` 的源文件必须落在 `a/b/c/` 下，而 `a.b.c` **不是** `a.b`。
所以把文件挪进子目录**不是"目录组织"，而是移动可见性边界** —— 挪完立刻编译报"不可访问"。
没有 JPMS 时，跨包访问只有一条路：把成员变 `public`，而那等于泄漏成对外 API。
有 JPMS 之后多了一条路：**类型 `public` 但所在包不导出**（模块外读不到）。

### 四·二、实测代价（数字可复核，2026-10-10）

| 项目 | 实测 |
|---|---|
| 移入 `.internal` 的类型 | **23**（原先全部是包内可见；移入后必须 `public`，否则跨包用不了） |
| `.internal` 内部放宽的成员 | **80+ 处**（原先包内可见，现在要跨包调用） |
| **导出面增长（不可逆）** | **20 处**：`ActorRuntimeConfig` 2 个方法（`profileConfig` / `resolveLifecyclePolicy`）+ 其嵌套类型 `RuntimeProfileConfig` 及 14 个访问器 + `ManagedActor` 的 3 个生命周期钩子（`onCreate` / `onPassivate` / `onDestroy`，`protected` → `public`） |

**导出面增长是这次拆分真正的代价**，也是它唯一不可逆的部分：
前两行只影响模块内部（包不导出，外部看不到），后一行改变了对外 API。

**其中 3 个钩子值得单独记一笔**：`ManagedActor` 的钩子由 `protected` 变 `public` 之后，
子类若仍按 `protected` 覆写会**编译不过**（Java 不允许覆写时收窄可见性）。
本仓库内没有任何子类覆写它们（实测 grep 无 `@Override`），所以构建不受影响；
但**将来的消费方**必须按 `public` 覆写。这是 JPMS 逼出来的取舍，不是设计选择。

### 四·三、为什么"环"不再是问题

JPMS 禁止的是**模块**环，不是**包**环。上面那张双向依赖表（CORE ↔ CONF/OBS/PEND）
在同一个 `.internal` 包内依然是双向的 —— 无所谓，它们在同一个包、同一个模块里。

### 四·四、边界现在有机制保底（不再只靠文档）

- **机制**：`module-info.java` 的 `exports`。实测外部模块
  `import com.zyd.game.actor.internal.ActorManager` 会得到
  `error: package com.zyd.game.actor.internal is not visible`。
- **机制管不住的**：导出包里的 public 类型集合（把内部类挪回导出包、或新增 public 类，
  模块系统都不拦）。所以那 30 个类型仍由 `ActorPublicApiSurfaceTest` 冻结（见 §五），
  并由它新增的一条用例守住"module-info 只导出 `com.zyd.game.actor`、`.internal` 里确实有类"
  （敏感性验证：临时加一行 `exports ...internal;` → 该用例 1:1 失败）。

**要"可读性"仍可先看 `package-info.java`**（177 行导航：对外 API 清单、内部实现按"谁拥有什么"
分组、以及一张"常见改动 → 从哪里下手"的对照表）—— 拆包解决的是**强制**，不是导航。

### 四·五、2026-10-24 复核：**维持"不拆"**（判据与数据）

**实测（2026-12-25 复核为 31 / 28）**：导出包 **31 个 public 顶层类型**；`internal` **28 个类型（全部 public）**，
其中仍有约 **91 处包内可见成员**（`ActorMailbox` 40、`ActorRuntime` 20 最多）。

**为什么不再往子包拆**：
1. **买不到封装**：23 个类型已是 `public`，换子包只改目录，模块外照样不可见；
2. **代价是再放宽约 91 处成员**：包内可见成员跨子包用必须 `public`，而那是模块内**唯一**由编译器
   强制的边界（`ActorMailbox` 的 40 个成员今天只有 runtime / recycler / inventory 能碰）；
3. **也不会变无环**：JPMS 禁的是模块环，不是包环；internal 现在本来就有环；
4. **真正的可读性成本是文件大小**：`ActorRuntime` 1353 行 / `ActorMailbox` 1091 行 /
   `ActorRuntimeConfig` 826 行 —— 该继续做的是**拆类**（已拆出 inventory / recycler / observability），不是拆包。

**重新考虑的判据**：`internal` 超过约 **30 个类型**，或出现**第 5 个独立域**且与核心是单向依赖。
届时**第一个该拆 `internal.pending`**（`PendingItem` + 4 个实现；自包含、只有 3 处包内可见成员）。
分组草案见交接文件 `HANDOFF-platform-refactor.md` §0.62.2。

### 四·六、拆类示范：`ActorRuntimeConfig` 拆出解析器（2026-11-04）
**做法**：把"XML → 模型"的解析（默认值回退、加载期校验、XXE 加固）搬到包内可见的
`ActorRuntimeConfigParser`，`ActorRuntimeConfig` 只留不可变模型与访问器
（826 → 525 行，解析器 380 行）。**拆的是类，不是包** —— 这条是"文件太大就拆类"的样板。

**判据（可复用）**：两类代码的**读者**与**调用时机**不同 —— 解析只在启动期跑一次、
读它的人要翻 DOM 细节；模型被运行期反复查询。

**代价与取舍**（拆的时候必须一起做）：
- 同包内的可见性放宽 3 处：`ActorRuntimeConfig` 构造器、`RuntimeProfileConfig` 构造器、
  `SharedConfig`（含 19 个默认值常量）—— 都仍是**包内可见**，`ActorPublicApiSurfaceTest` 的公开面不变；
- `parse` / `validate*` 在 `ActorRuntimeConfig` 上保留**门面方法**：用例（`ActorRuntimeConfigTestAccess`、
  `ActorRuntimeConfigTest`、`ActorRuntimeXmlResourceTest`）的调用点一个字都不用改；
- 默认值与哨兵值**不搬**（仍留在 `SharedConfig`）：解析器与模型共用同一份，复制必然漂移。

### 四·七、拆类示范二：`ActorManager` 拆出 `TypeRegistry`（2026-11-10）

**做法**：把"模块登记表 + 额度表 + 预算校验 + 注销守卫"搬到 `TypeRegistry`
（`moduleBindings` / `modulePermits` / `retiredModules` / `modulePermitRegistrationLock` 四件状态一起搬），
`ActorManager` 只剩"按 module 路由到 runtime + 转发提交 + 观测快照组装"
（**723 → 536 行**，`TypeRegistry` 约 400 行）。

**判据（与四·六同一条）**：两类代码的**读者与调用时机**不同 ——
"额度为什么没生效 / 为什么不让重绑" 与 "消息怎么被路由到哪个 runtime" 是两个问题。

**拆的时候必须一起做的三件事**（与四·六同构）：
1. **两条需要 runtime 信息的路由改成回调**：`TypeRegistry.OrphanGuard`（遗留邮箱守卫）与
   `TypeRegistry.WindowResolver`（按 lane 取窗口）。这样登记表**不认识 `ActorRuntime`**，
   而"校验用的窗口"仍与 runtime 实际窗口同源（由 `ActorManager` 提供同一个 `windowOf`）；
2. **观测快照仍由 `ActorManager` 组装**：`TypeRegistry.permitEntries()` 只给出
   `(actorType, lane, gate)` 三元组，`denied` 计数要问 runtime，所以留在外面；
3. **`ActorManager` 保留门面方法**（`registerType` / `unregisterType` / `typePermit` /
   `releaseTypePermit` / `resetTypePermitPeaks` / `registeredTypes`）：用例与入口类的调用点统一走门面。

**结果**：`ActorManager` 与虚拟线程版逐字相同（不在 `MAIN_DIFFERENCES` 里），
`TypeRegistry` 也逐字相同 —— 说明这次拆分没有引入模块间分叉。

### 四·八、**先量后改**：拆分的准入判据 + 吞吐基准（2026-11-10）

> **用户 2026-11-10 的边界（先读这条）**：「优先考虑性能更高的实现方式，**也不要盲目进行拆分**」，
> 并要求「兼顾性能与可读性」。所以下面这条判据不是建议，是**准入条件**。

**拆分的准入判据（两条都要满足才动）**：
1. **只允许拆冷路径**。判定方法：问"这段代码每次消息经过吗"。
   启动期解析（`ActorRuntimeConfigParser`）、类型登记/cap 校验（`TypeRegistry`）都是冷路径 ——
   前者只在类初始化跑一次，后者只在 `ActorTypeEntry` 构造与首次访问时跑；
2. **拆分不能新增热路径间接层**。本模块两次拆分后 `ActorManager` 的每次提交仍然是
   "一次 `ConcurrentHashMap.get` 拿绑定 + 一次 `compute` 拿 runtime"，与拆分前**逐操作相同** ——
   `TypeRegistry.bindingOf` 就是原来的 `typeBindings.get`，只是换了持有者。

**反例（本次明确不做的）**：`ActorRuntime` / `ActorMailbox` 都不拆 ——
它们的方法在每消息路径上，拆出去只会多一层调用与一个"谁拥有状态"的追问。

#### 吞吐基准：`ActorThroughputBench`（测试树，诊断用 `main`）

五个模式各自回答一个问题（细节见类注释）：
`direct`（harness 地板）/ `vt`（只留"每任务一个虚拟线程"）/ `spread`（完整框架、256 actor）/
`single`（完整框架、单 actor 高争用）/ `manager`（真实业务入口 `ActorManager.submit`）。

**实测（12 核 / Windows / JDK 25 / 空消息体 / 5s × 3~5 次取中位）**：

| 模式 | 中位吞吐 | 极差 | 读法 |
|---|---|---|---|
| `direct` | **28 662 966** /s | 52.4% | 地板 |
| `vt` | **4 600 164** /s | 10.9% | 只加"每任务一个虚拟线程"就掉到地板的 16% |
| `spread` | **1 179 948** /s | 3.5% | 完整框架 = `vt` 的 26% |
| `single` | **1 980 478** /s | 9.2% | 单 actor 更快 → 瓶颈是"每时间片一次调度"，不是提交争用 |
| `manager` | 1 006 383 /s | 20.7% | 极差过大（每消息 2 次分配 → GC），只作量级参考 |

留底：`game-platform/windowbench/results/2026-11-10_actor-throughput-decomposition/`。

**结论（可指导动作）**：
- **虚拟线程派发是最大的单项成本**（28.7M → 4.6M）；
- 框架自身记账再占 3.9 倍（4.6M → 1.18M），但**两处微优化实测都没有收益**
  （`runtimes.compute` 改 `get` 快路径、删 `runningSlices` 集合）→ 已回滚，负结果写在代码注释里；
- **"长驻 worker"这个改造已被实测否决**（见下）—— 对虚拟线程版是负收益；
- **不要再用"JFR 采样占比"当优化依据**：采样按 CPU 时间分布，而这两条改动
  在样本里占比不小却量不出吞吐差异（本次实测教训）。

#### "长驻 worker 会不会更快"：**不会，实测慢一半**（2026-11-10 追加）

同一负载形状（4 驱动 × 8 在途 = 32 并发、空消息体、5s × 5 次取中位）：

| 模式 | 中位吞吐 | 相对 `vt` |
|---|---|---|
| `vt`（每任务一个虚拟线程） | **4 449 795** /s | — |
| `vtworker`（32 个**常驻虚拟线程** + 有界队列） | 2 329 243 /s | **−48%** |
| `ptworker`（32 个**常驻平台线程** + 有界队列） | 2 210 592 /s | **−50%** |

**为什么常驻反而慢**：每任务一个虚拟线程时，JDK 的虚拟线程调度器直接把它交给 carrier 跑；
而"常驻 worker + `LinkedBlockingQueue`"把每个任务都变成"入队 → 唤醒 → 出队"，
队列是全局锁、worker 每取一个任务就 park/unpark 一次 ——
**等于用一次上下文切换换掉一次虚拟线程启动**。

**推论（重要）**：`vt`(4.45M) 与 `spread`(1.18M) 之间那 3.8 倍**不是**虚拟线程创建成本，
而是框架自身的记账 + 多出来的一次线程跳转（驱动线程 → dispatcher → 执行线程）。
所以"改执行模型"这条路**关闭**；要动只能动"跳数与每片记账"，
而两次单点微优化已证明收益在噪声内。

**顺带回答一个常见直觉**：线程池版（常驻平台线程）**不比** per-task 虚拟线程快（2.21M vs 4.45M）；
它存在的理由是**资源可预测**（有界平台线程 + 窗口封顶），不是吞吐。

留底：`platform-results/2026-11-10_actor-throughput-decomposition/worker-vs-per-task.tsv`。

#### `vt` 与 `direct` 为什么差 5 倍：**虚拟线程投递是每次 +173ns 的固定成本**（2026-11-10）

给消息体加固定工作量（`--body-spins=`，用不可消除的乘加循环），看差值是否随工作量变化：

| 自旋次数 | `direct` 每任务 | `vt` 每任务 | 差值 |
|---|---|---|---|
| 0 | 39.0 ns | 212.0 ns | **+173 ns** |
| 1 000 | 47.7 ns | 220.8 ns | **+173 ns** |
| 10 000 | 196.4 ns | 268.8 ns | +72 ns（两者都撞 CPU 上限，差值被压缩） |

**判据**：差值在"消息体几乎为零"和"消息体 ~150ns"两档都是 173ns →
**这是固定成本，不是按比例变慢**。空消息体时它是 39ns 的 4.4 倍，所以看起来"差 5 倍"；
真实消息体（一次 DB/Redis 往返 ~10µs）下只占 1.7%。

**这 173ns 花在哪**（逐项）：`VirtualThread` + `Continuation` 对象分配、
提交到虚拟线程调度器（CAS 进工作队列）、唤醒 carrier（跨线程可见性 + 可能的上下文切换）、
mount/unmount continuation、VT 终止与完成通知。

**这条同时解释了"常驻 worker 为什么更慢"**：队列 + park/unpark 是<b>另一种</b>付同样的
"交给别的线程"成本的方式，而且更贵（实测 +200ns 以上）。

留底：`platform-results/2026-11-10_actor-throughput-decomposition/vt-fixed-overhead.tsv`。

#### 为什么不能把 `direct` 当优化目标（2026-11-10，回答"企业为什么不用 direct"）

**`direct` 在基准里是什么**：驱动线程在自己的栈上把消息体跑完 —— 也就是<b>调用方线程直接执行业务</b>，
没有队列、没有串行保证、没有背压、没有生命周期管理。它不是"更快的一种 actor 实现"，
而是<b>把 actor 该做的事全部去掉</b>。

**企业里"直接执行"确实存在，但都带前提**：
- **无共享状态的请求-响应服务**：Spring MVC 的"每请求一线程"本质就是 direct ——
  前提是每个请求不碰别的请求的状态；
- **单线程事件循环**（Redis / Node.js / 部分游戏逻辑服）：所有业务在同一线程串行跑，
  天然无锁 —— 这是"direct + 全局串行"，代价是<b>吃不到多核</b>（除分片）；
- **分片**（Redis Cluster / Kafka partition）：每个分片内部是 direct，跨分片靠路由。

**游戏服为什么不行**：状态是<b>有状态且跨玩家交互</b>的 ——
同一队伍的多个玩家、同一地图的多个实体要互相看见。direct 下这些对象会被多个线程同时改，
要么业务自己加锁（争用 + 死锁 + 状态不一致），要么全局串行（吃不到多核）。
actor 的"同一 actorId 串行、跨 actor 并行"正是为这个形状设计的。

**本仓库里的现成证据**：业务跑在 IO 线程上会饿死同一条 EventLoop 上的其它连接 ——
KCP 那两次"合批"负收益（§0.33 / §0.34，p50 从 69ms 涨到 1.6s）就是同一机制的镜像。
`direct` 在真实服务里等价于"在 Netty EventLoop 上跑业务"，那是明确禁止的。

**所以正确的比较不是"39ns vs 212ns"，而是**：
`39ns + 业务自己实现的串行/背压/生命周期` vs `212ns + 框架托管`。
前者在空消息体上赢，在有状态业务里要付锁与一致性的代价 —— 而且这些代价通常不是纳秒级。

**顺带一个可复用的读数**：`single`（单 actor，1.98M）比 `spread`（256 actor，1.18M）更快，
说明"分片 + 每片串行"是这类框架里性价比最高的形状 —— 这也是企业里
"单线程事件循环 + 分片"能打赢"通用线程池"的原因。

#### `single` 与 `spread` 的具体区别：**每消息一次调度事件 vs 多消息共享一次**（2026-11-10）

两个模式<b>只有 actorId 的取法不同</b>（`single` 恒为 `bench:task:0`，`spread` 按轮次在 N 个 actor 间轮转），
其余（驱动数、在途上限、消息体、窗口）完全一致。区别因此完全来自<b>消息在邮箱里的分布</b>：

| 模式 | 邮箱里通常有几条 | 一个时间片吃掉几条 | 调度事件数 |
|---|---|---|---|
| `spread`（256 actor / 32 在途） | 0~1 条 | 1 条 | **≈ 每条消息一次** |
| `single`（1 actor / 32 在途） | 最多 32 条 | 最多 64 条（`maxMessagesPerSchedule`） | **≈ 每 32 条消息一次** |

**A) 固定 4 驱动 / 32 在途，只改 actor 数**：

| actor 数 | 1 | 4 | 16 | 64 | 256 |
|---|---|---|---|---|---|
| 吞吐 | 1 697 521 | 1 645 203 | 1 429 629 | 1 039 788 | **998 857** |

actor 越少越快 —— 正是"排队 → 一次时间片吃掉多条"的摊薄效应。

**B) 固定 256 actor，只改驱动数（在途 = 驱动 × 8）**：

| 驱动/在途 | 1/8 | 2/16 | 4/32 | 8/64 |
|---|---|---|---|---|
| 吞吐 | 543 404 | 977 200 | 1 207 160 | **1 306 745** |

加到 32 在途后不再涨 → **撞到单线程 dispatcher 的天花板（约 1.3M 调度事件/秒）**。

**结论**：两者的差别是<b>调度事件的摊薄倍数</b>，不是"并发度"：
- `spread`：每消息一次调度事件 → 上限 = **dispatcher 单线程**（≈1.3M/s），加在途只能填满它；
- `single`：32 条共享一次调度事件 → dispatcher 不再是瓶颈 → 上限变成
  **单个 actor 的串行执行速度**（≈2.0M/s，全在一个 carrier 上）。

**这条对生产有直接含义**：真实游戏服是"每玩家一个 actor、每轮 1 条在途"= `spread` 形状，
所以它的上限就是 dispatcher 单线程 —— 与 KCP 端点"一个 EventLoop 线程"是同一类结构限制。
要突破只能**增加 dispatcher 数量**（多端点/多 runtime 分片），不是加窗口或加在途。

留底：`platform-results/2026-11-10_actor-throughput-decomposition/spread-vs-single-actors.tsv`、
`spread-drivers-sweep.tsv`。

#### 容量换算：dispatcher 单线程能承接多少玩家（2026-11-10 实测 + 换算）

**实测上限**（`spread` / 256 actor / 8 驱动 / 64 在途 / 5s × 5 次）：
**1 337 304 调度事件/秒**（极差 10.9%）。给消息体加约 200ns 后仍是 1 309 489/s（−2%，噪声内）→
证实瓶颈在 dispatcher 本身。

**两个约束，取先到的那个**：
1. **dispatcher**：每消息一次调度事件 → 上限 ≈ **1.33M 事件/秒**；
2. **窗口 ÷ 单条耗时**（默认窗口 = 核数 × 32 = 384）：`1ms → 384k/s`、`5ms → 77k/s`、`10ms → 38k/s`。

**玩家数换算**（每玩家每轮 1 条在途 = `spread` 形状）：

| 每玩家消息率 | 饱和（100%） | 运营值（60%，p99 才稳） |
|---|---|---|
| 1 Hz（点一下才发一次） | 133 万 | **80 万** |
| 5 Hz | 26.7 万 | 16 万 |
| 10 Hz | 13.4 万 | 8 万 |
| 20 Hz（帧同步上行） | 6.7 万 | **4 万** |
| 50 Hz | 2.7 万 | 1.6 万 |

**20Hz 下按消息体耗时的真实容量**（窗口先撞）：

| 消息体 | 窗口上限 | 瓶颈 | 20Hz 玩家数 |
|---|---|---|---|
| 100 µs | 3.84M/s | dispatcher | 6.7 万 |
| 500 µs | 768k/s | 窗口 | 3.8 万 |
| 1 ms | 384k/s | 窗口 | 1.9 万 |
| 5 ms | 77k/s | 窗口 | 3 800 |
| 10 ms | 38k/s | 窗口 | 1 900 |

**三条使用前提（读这些数之前必须知道）**：
- **不要用饱和值当运营值**：本仓库已有先例（KCP 单端点 800Hz 时 p50 69ms、p99 3.3s）。
  上表的"60%"是经验值，真实取值要在自己业务上量 p99；
- **dispatcher 上限不随核数增长**（它是单线程）：96 核机器上单个 runtime 仍是 ~1.3M。
  扩容只能**增加 runtime 数量**（每个 lane 一个 dispatcher；当前内置 `CRITICAL` / `NORMAL` / `BEST_EFFORT` 3 个，下游还可通过 `ActorLane.define` 追加）；
- 这些数是<b>空消息体 + 回环</b>下测的，且是"每消息一次调度事件"的形状。
  批量/推送场景（`single` 形状）上限更高（≈2.0M/s），但那条路要求"同一 actor 高在途"。

留底：`platform-results/2026-11-10_actor-throughput-decomposition/dispatcher-capacity-players.tsv`、
`window-vs-dispatcher.tsv`。

#### 帧同步（推送形状）的容量：**瓶颈在传输，不在 actor 调度**（2026-11-10）

帧同步每秒的消息数 = **玩家数 × 帧率**（每玩家一条），三层约束按"谁先撞"排序：

| 层 | 实测上限 | 来源 |
|---|---|---|
| **传输（KCP）** | **单端点 ~61 000 帧/秒** | windowbench broadcast 实测（交接文件 §0.32） |
| actor 调度 | 1 337 304 调度事件/秒 | 本目录 `decomposition`（2026-11-10） |
| 窗口 ÷ 单条耗时 | 384 ÷ 耗时（默认窗口 384） | Little's law |

**换算**（每玩家 1 条在途、帧共享、消息体 <100µs）：

| 帧率 | actor 层（饱和 / 60%） | KCP 单端点 | KCP 4 端点（实测 ×2.9） |
|---|---|---|---|
| 20 Hz | 66 865 / **40 119** | 3 050 | **12 200** |
| 30 Hz | 44 577 / 26 746 | 2 033 | 8 133 |
| 60 Hz | 22 288 / 13 373 | 1 016 | 4 066 |

**结论：帧同步的瓶颈是传输层，不是 actor 调度** —— 20Hz 下 actor 层还能接 6.7 万，
而一个 KCP 端点只推得动 3 千。单机扩容靠**多 KCP 端点**（4 端点 → 1.2 万），
调窗口或加在途都没用。

**三条前提（读这些数之前必须知道）**：
- **帧必须共享**（同一帧广播给所有人）；若每玩家各序列化一次，瓶颈立刻变成 CPU/GC；
- 上表是"每玩家一个 actor 各推一条"的形状。若按**房间**推（房间 actor 内部扇出到成员），
  actor 事件数 = 房间数 × 帧率（可忽略），瓶颈只剩传输；
- 运营值取 60%：帧同步对 p99/抖动敏感，饱和时 p99 会翻几倍（KCP 单端点 800Hz 实测 p50 69ms、p99 3.3s）。

**"每玩家一条"与"房间扇出"的具体差别（这是选型的关键，别混用）**：
"一条" = **一次邮箱提交 = 一次调度事件**。

<pre>{@code
// A) 每玩家一个 actor 各推一条：N 个玩家 = N 次提交 = N 次调度事件
for (Player p : room.players()) {
    PlayerEntry.submit(p.key(), a -> a.send(frame));      // 循环里提交
}

// B) 房间 actor 一次提交、内部扇出：N 个玩家 = 1 次提交 = 1 次调度事件
RoomEntry.submit(room.key(), r -> r.broadcast(frame));    // 扇出发生在同一个时间片里
}</pre>

以 **1 万玩家 / 100 人一房 / 20Hz** 算：A = **20 万事件/秒**（占 dispatcher 上限的 15%，
且随玩家数线性增长）；B = **2 000 事件/秒**（0.15%）。

| | A 每玩家 actor | B 房间 actor 扇出 |
|---|---|---|
| 调度事件 | 玩家数 × 帧率 | 房间数 × 帧率 |
| 隔离 | 单个玩家慢不拖累别人 | 同房间共用一个时间片（同房间本来就串行，可接受） |
| 序列化 | 每玩家各一次（除非共享缓冲） | 一次，共享缓冲 |
| 适合 | 玩家维度逻辑（背包、任务） | **房间维度逻辑（帧同步、AOI）** |

**本仓库的现成做法就是 B**：`OwnEngineBroadcastExtension.tick()` 由**一个定时任务**按帧率触发，
再调一次批量接口 `sendCmdPbResponse(cmd, frame, recipients)` 扇出给全部订阅者 ——
不是"每个玩家 actor 各推一条"。新写推送逻辑时应照这个形状，
除非该消息确实是"给某一个玩家的"（那种才用玩家 actor）。

#### 单播与批量共存：**批量不经过 actor 提交，直接走引擎的扇出出口**（2026-11-10）

两种消息天然走两条路，**不需要**给 actor 加"批量提交"API：

| 消息类型 | 走哪里 | 说明 |
|---|---|---|
| 只属于某个玩家（背包、任务、个人状态） | `PlayerEntry.submit(playerKey, ...)` | 玩家 actor 串行保证；dispatcher 事件 = 该玩家的消息数 |
| 内容相同、发给一批人（帧同步、AOI） | `TransportManager.sendResponse(response, recipients)` | **一次序列化**、按引擎分组扇出；不占 dispatcher |

**批量的三种"发出位置"，代价完全不同（选错就是几十倍差距）**：

| 发出位置 | dispatcher 事件 | 占用的执行资源 | 适用 |
|---|---|---|---|
| **定时器线程**（`scheduleAtFixedRate`） | **0** | 1 个控制面线程 | 纯推送、不需要读 actor 状态（本仓库广播扩展） |
| **房间 actor 的消息体** | 房间数 × 帧率 | 一个窗口许可 + 一个时间片 | 扇出前要读房间状态（成员表 / AOI） |
| 每玩家 actor 各一条 | **玩家数 × 帧率** | 玩家数 × 时间片 | 只有"内容因人而异"时才这样；纯广播是浪费 |

**必须提前定下来的一件事：同一会话的写入顺序**。
若"帧"从定时器/房间 actor 发出、"单播"从玩家 actor 发出，两者是<b>不同线程</b>，
到达 Netty 的先后不确定 —— 对"帧 + 该玩家的输入确认"这种有顺序要求的组合是隐患。
两条处置（选一条并写进文档）：
1. **把该玩家的所有写出都收敛到同一个上下文**（例如房间 actor 内扇出时一并处理单播）；
2. **显式接受乱序**，并保证协议本身对乱序安全（例如帧带序号、单播带自己的序号）。

**扇出的逐人成本（2026-11-10 实测，取代原先的"按 ~1µs/人 估"）**：

`FanOutCostReport`（engine 测试树，本进程起 TCP 引擎 + 200 个带排空线程的客户端）量的是
**调用方线程上 `sendResponse` 的返回耗时**（序列化 + 分组查表 + 逐人 `writeAndFlush` 入队），
不含内核发送 —— 这正是"房间 actor 的时间片被占用多少"。

| 收件人数 | 每帧(us) | 每人(us) |
|---|---|---|
| 1 | 5.94 | 5.942（= 整个固定开销，无意义） |
| 10 | 7.94 | 0.794 |
| 50 | 11.79 | 0.236 |
| 100 | 27.26 | 0.273 |
| 200 | 42.35 | 0.212 |

**拟合：每帧 ≈ 固定开销 + 人数 × 0.18~0.19us**（两次运行斜率 0.193 / 0.183）。
固定开销 3~6us 且**会抖**（含"首次 writeAndFlush 调度"这类一次性动作），所以只引用斜率。
参考档：只序列化一次（`getData` + `release`，不含任何写出）= 0.87~1.10us/帧。

**换算**：`1 / 0.19us` = 5.18M 人·帧/秒 → 20Hz 约 **25.9 万玩家/核**，
比 dispatcher 上限（1.34M 事件/秒 → 20Hz 6.7 万）还高 4 倍 ——
**扇出从来不是第一个瓶颈**。100 人房 20Hz 只占 0.045% 单核，200 人房 0.083%。

**所以"房间人数 ≤100~200"的判据不是扇出 CPU，而是出口带宽与可观测性**：
200 人 × 68 字节 × 20Hz ≈ 272 KB/s/房，1 Gbps 出口约 3 700 个这样的房间。
把这条写在这里，是为了避免下次有人拿"扇出慢"当成限制人数的理由去优化一个不存在的热点。

**两个会读出假数据的坑**（第一版都踩了，别重复）：
- 每档只预热 200 帧、单轮测量 → 100 人档测出 102.21us 反而**高于** 200 人档 68.93us。
  做法：先对所有档各扫 3 遍预热，再每档取 N 轮**最小值**（`--rounds=5`）。
- 序列化参考档只预热 100 次 → 测出 29.40us/帧，那是**解释执行**的成本（64 次 `writeByte` 走接口分派）。
  做法：预热给到 20 000 次，才得到 0.87~1.10us。

**那 0.18~0.19us/人 里，"按引擎分组"占多少（2026-10-26 实测，补上 §0.71 的缺口）**：

`TransportManager.sendResponse` 为了让"每个引擎只序列化一次"，会先对**每个引擎 × 每个收件人**
做一次 `getSessionImpl`，把名单按属主切开。这一段原本只有一个"2~5us 里占多少不知道"的缺口，
现在量出来了（`FanOutCostReport` 新增两档，结果归档在
`game-platform/windowbench/results/2026-10-26_fanout-grouping/`）：

| 收件人数 | 分组(us/帧) | 每人(ns) | 其中查表(ns/人) | 其中建名单(ns/人) |
|---|---|---|---|---|
| 50 | 1.13 | 22.6 | 12.2 | 10.4 |
| 100 | 2.46 | 24.6 | 14.8 | 9.8 |
| 200 | 6.16 | 30.8 | 16.8 | 14.0 |

- **分组 ≈ 25~31 ns/人**（1 引擎），只占逐人成本的 **约 15%**；200 人一帧 6.2us，
  占整帧（67.9us）的 **约 9%**。
- 剩下 ~85% 在 `sendResponseToSession`（再查一次表 + 写 `ByteBuf` + 入队 + 引用计数）。
- 引擎数 1→2（收件人全在 0 号上）：分组 6.16 → 7.41us（+20%），**不是**线性放大 ——
  多出来的那 N 次查表是**未命中**，而"命中的那份名单"只建一次。
- **判据**：优化序列化（占固定开销 1/3 不到）或优化分组（占逐人 15%）都改变不了扇出成本；
  真要动只能动 `sendResponseToSession`。

**这一档必须用"隔离测量"，不能用"两个 arm 相减"**：本批先做了端到端相减（含分组 vs 预分组），
结果非单调（`--engines=1` 时 50 人档差值 3.19us、100 人 10.40us、200 人 15.23us；
`--engines=2` 时 50 人 17.21us **大于** 100 人 17.54us 的差距）。原因是 200 条真实 TCP 连接的
写缓冲随轮次抖动，把两次计时之差淹掉了。做法：**先看差值是否单调，不单调就不要引用**；
判据改用"把那段循环原样跑一遍、不序列化不写出"的隔离档（同一份工具里两档都在，
输出里分别叫「分组开销对照」与「分组循环单独计时」）。

留底：`platform-results/2026-11-10_actor-throughput-decomposition/frame-sync-capacity.tsv` 与
`fanout-cost.tsv`（含前提、复现命令、易误读说明，见同目录 `meta.txt`）。
分组那一档的留底：`platform-results/2026-10-26_fanout-grouping/`（`grouping-engines1.tsv` /
`grouping-engines2.tsv` / `meta.txt`，含"三张表各自量什么"与"为什么不能用相减"）。

## 五、公开 API 边界靠用例冻结，不靠人记得

**问题**：`package-info.java` 写了"对外 API（业务只用这三样）"，
但**没有任何机制阻止**一个内部类型被随手写成 `public` ——
而"内部实现泄漏成对外 API"一旦发生，就再也收不回来了（下游可能已经用上）。

**做法**：`ActorPublicApiSurfaceTest` 断言 `com.zyd.game.actor` 包下
`public` 顶层类型的集合**恰好等于**一份显式清单。新增/删除 `public` 类型必须同步改那份清单，
于是"不小心漏成 public"会在构建期失败，而不是等到下游依赖了才发现。

**判据**：想给某个内部类加 `public` 时，会先被用例挡住并要求你**显式决定** ——
要么它确实是对外 API（那就加进清单并写进 `package-info`），要么保持包内可见。

### 五·一、"用户在线就不回收"怎么接（**框架不认识"维度"，接线在业务侧**，2026-10-26）

需求形状："用户在线时，用户维度的 actor 不希望被回收；服务器维度的按自己的规则回收。"

**框架不提供"维度"这个概念**：按维度注册规则 + 在线表那套机制实现过又整体拆掉了
（6 个概念 / 722 行 / 业务侧零使用，见 `archive/module-docs/actor-virtual/actor-stateful-design.md` §25.7）。
现在只留两个口子：`ActorTypeEntry#mailboxLifecyclePolicyOf(ActorKey)` 决定策略，
`ActorTypeEntry#isSubjectRecyclable(long)` 回答"这个主体能不能收"。

**可抄的完整示例**：`game-platform/engine-demo/src/main/java/com/zyd/game/engine/demo/actor/UserOnlineLifecycleEntry.java`
（配 `UserOnlineQuery`）。放在 engine-demo 是有意的 —— 它是消费方示例的位置，
且证明这套接线**只用公开类型**就能编过（`com.zyd.game.actor.internal` 没被导出）；
业务侧的真实接线见 `mainserver`。

```java
@Override
protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
    if (!VARIANT_USER.equals(actorKey.variant()) || actorKey.id() == SERVER_OWNER_ID) {
        return ActorLifecyclePolicy.ALWAYS_ALIVE;      // 非用户维度 / 全服对象：常驻
    }
    return ActorSubjectOfflinePolicy.of("user-online", actorKey.id(), this::isSubjectRecyclable);
}

@Override
protected boolean isSubjectRecyclable(long subjectId) {
    return !onlineQuery.isOnline(subjectId);           // 在线 → 不可回收
}
```

**两个会静默失效的坑**（都不报错，只能靠接线时注意）：

| 坑 | 后果 | 判据 |
|---|---|---|
| `actorKey.id()` 不是主体 id（userId） | `isSubjectRecyclable` 恒 false → **永不回收**，内存只涨不降 | 接线前确认 `ActorKey` 第三段就是 userId；不是就先改 key 设计 |
| 只配 lane 默认 `IDLE_*`、不写覆写 | `IDLE_*` 是"空闲多久就回收"，**完全不看在线状态** → 在线用户照样被收 | 本模块自己的 `SessionRequestLane` 用 `IDLE_30_MIN`，因为它是**无状态**通道；有状态用户 actor 不能照抄 |

**为什么维度只能由业务声明**：`ActorKey` 的 `variant` 段是业务变体不是维度，且存在
"同 actorType 同 variant、只有 id 语义不同"（`A:prop:123` 用户属性 vs `A:prop:0` 全服属性）——
字符串段推不出来，所以只能业务在 `mailboxLifecyclePolicyOf` 里分支。

**守卫**：`ActorSubjectOnlineTransitionTest`（1 条，端到端）——
同 module 同 type 两个主体，一开始离线的那个被收（**对照，证明扫描真的在跑**），
在线的跨 3 个扫描周期仍在，**标为离线后必须被收**（这一条才证明判据是活的）。
两条 1:1 敏感性验证：判据改成恒 `true` → "在线时不得被回收"红；
改成恒 `false` → "离线主体的 actor 必须被回收"红（对照那条先挂，说明它不空转）。
示例侧的 `UserOnlineLifecycleEntryTest`（3 条）另做一次同样注入（恒 `true` → 2 条红）。

## 六、用例（**217 条** = `default-test` 202 + `observation-enabled-test` 15；2026-12-25 全量复核）

运行：`cd game-platform/actor-virtual && mvn -B -o test`

**为什么变成 144**：2026-10-21 删掉 `server/上游基础框架工程` 的 `misc.actor` 包、上游工程 改为依赖本模块，
它下面 25 个用例类（**123 条**）随之迁到这里。迁移不是"拷文件"，见下面三节。

> **与线程池版（`game-platform/actor-pool`）的关系**：本模块是**源**，那边是**同步出来的副本**。
> "哪些文件允许不同"由 `game-platform/actor-pool` 的 `ActorParityWithVirtualTest` 守（可执行断言，
> **主源码 9 项 + 测试源码 5 项 + 文档 1 项 + pool 独有 2 个文件 / 本模块独有 1 个文件**，另有逐字相同文件数下限）。
> **改本模块的实现或用例后要跑一次那边的那条用例**，否则"改了 V1 忘了同步 V2"不会被任何人发现。
> 规则写在 `game-platform/actor-pool/copilot-instructions.md` §三。

### 六·一、两个 surefire execution（不分成两个 JVM 就一定有一批用例挂）

`game-platform/actor-virtual/pom.xml` 里 surefire 配了两个 execution：

| execution | 跑什么 | 系统属性 |
|---|---|---|
| `default-test` | 其余全部用例 | **不设**（观测面保持生产默认：关） |
| `observation-enabled-test` | 只有 `TypePermitReporterTest` | `com.zyd.game.actor.observe=true` |

原因是一条**真实矛盾**：`TypePermitGateTest#peakStaysZeroWhileObservationIsDisabled` 守的是
"观测关着时热路径上连原子写都不做"，而 `TypePermitReporterTest` 的 15 条断言（denied / peak /
inFlight）在观测关闭时**恒为 0** —— 同一个 JVM 里这两批不可能同时成立。
`ActorObservation.ENABLED` 是 `static final`（类初始化时读一次），所以"在用例里现设系统属性"
不管用（谁先初始化谁说了算，取决于执行顺序）。判据：**只要看到 `peakStaysZero...` 或
`TypePermitReporterTest` 整类失败，先看是不是有人把这两批合到一个 JVM 里了。**

### 六·二、三个测试侧桥（生产可见性一个字都没放宽）

迁移来的用例原本与实现**同包**，直接调了包内可见/`protected` 的成员。本模块把它们分进未导出的
`internal` 包，而用例要驱动 `internal` 里的 `ActorRuntime` / `ActorManager`，只能待在 `internal` 包 ——
一个测试类只有一个 package，所以用测试侧的薄桥：

| 桥（都在 `src/test/java/com/zyd/game/actor/`） | 代替什么 | 为什么不是"改成 public" |
|---|---|---|
| `ActorEntryTestAccess` | `ActorTypeEntry#resolveMailboxConfig(String)`（包内可见）、`#invoke`（protected）、`StatefulActorTypeEntry#invokeActor`（protected） | 前者一改就把"邮箱配置怎么算"变成对外 API；后两个是刻意的 protected（只有类型入口自己能发起关键调用） |
| `ActorRuntimeConfigTestAccess` | `ActorRuntimeConfig#parse` / `#validateWindowFactor`（都包内可见） | `ActorPublicApiSurfaceTest` 存在的意义就是逼人显式决定公开面；为测试放宽生产可见性正是它要挡的 |
| `Throws` | JUnit 4.13 的 `assertThrows` | 父 pom 钉 junit **4.12**（本模块与 上游工程 都是），4.13 的 API 在 `mvn` 下测试编译阶段就失败 |

**失效条件**：若哪天把 `internal` 包也导出（不该发生，`ActorPublicApiSurfaceTest` 会拦），
或者把这些成员改成 public，这两个桥就该删掉 —— 它们只是"包边界 vs 测试可达性"的临时解法。

### 六·三、用例清单

| 用例 | 条数 | 守什么 |
|---|---|---|
| `ActorKeyTest` | 9 | 结构化 key：`of`/`encode`/`decode` 互逆、非法分隔符与空段校验 |
| `ActorLaneRegistryTest` | 12 | lane 登记表：内置三个、自定义 `define` 与策略冲突/幂等、名字规则与 ≤16 字符、冻结后拒绝与可操作提示、配置与登记集合等号 |
| `ActorPermitExpansionPolicyTest` | 5 | 额度自动扩容策略：步长、上限与边界值 |
| `ActorPublicApiSurfaceTest` | 4 | ① 公开 API 边界冻结（含 `LanePolicy`，见 §五）；② module-info 只导出 `com.zyd.game.actor`（见 §四·四）；③ **导出包的公开成员不得出现 internal 类型** |
| `ActorRuntimeConfigTest` | 12 | 配置解析、cap 选择优先级与来源、lane 窗口来源、`<Type>` 非法/重复必败、默认配置单例加载 |
| `ActorRuntimeConfigUnknownKeyTest` | 12 | 未知节点/属性启动期必败、就近拼写提示、属性白名单冻结与确定性报错 |
| `ActorRuntimeSmokeTest` | 2 | 同 key 串行 + FIFO、跨 key 并行（真 runtime，不碰 engine） |
| `ActorRuntimeXmlResourceTest` | 2 | classpath 上那份 `actor/actor_runtime.xml`：注释里不得出现 `--`、必须能真正解析且覆盖表自洽 |
| `ActorSubmitRetryTest` | 5 | 有界提交重试：值语义、仅对邮箱满重试、退避与端到端接线 |
| `internal/ActorLifecyclePolicyTest` | 9 | 生命周期策略：按 id/主体分离、入口覆盖档位默认、从 XML 解析 preset（非法名回退并 WARN） |
| `internal/ActorMailboxBackpressureTest` | 1 | **背压不变量**：有限次提交内一定会被拒、被接受的每一条都按 FIFO 执行完（见 §九·二） |
| `internal/ActorMailboxFullWarnRateTest` | 5 | 邮箱满告警限流：同一 actor 不刷屏 |
| `internal/ActorManagerRoutingTest` | 7 | 按 lane 路由到各自 runtime、邮箱容量按 lane 取 |
| `internal/ActorManagerRuntimeRebuildTest` | 1 | runtime 被关闭后能重建（热重载路径） |
| `internal/ActorObservationTest` | 4 | **观测开关判据**：只有字面量 `true` 才开；属性名 `com.zyd.game.actor.observe` 冻结 + 旧名兜底 |
| `internal/ActorPassivationSemanticsTest` | 4 | 并发下 `onDestroy` 恰好一次（先等计数到位 + 200ms 观察期，见 §六·四）、失败按退避重试、有新消息时重新变回"需要保存" |
| `internal/ActorRecycleIdleGuardTest` | 5 | **空转短路**：没有邮箱要求回收时，扫描节拍/压力探针/数量触发三条路径都不做工作 |
| `internal/ActorRecycleTriggerChannelTest` | 9 | 三条触发通道（周期/数量/压力）各自计数、立即扫描不等节拍 |
| `internal/ActorRecycleTriggerStateTest` | 8 | 触发状态机：压力/数量各自"每周期只许一个赢家"、冷却窗口内只触发一次 |
| `internal/ActorRecyclerActivationTest` | 2 | 回收线程的启动条件（策略需要回收才启动） |
| `internal/ActorRuntimeMaintenanceTest` | 9 | 维护面读数（邮箱数、拒绝计数）与 monitor 快照一致 |
| `internal/ActorRuntimeOverflowTest` | 1 | ready 队列溢出时消息不丢、顺序不乱（溢出槽） |
| `internal/ActorRuntimeRecycleRaceTest` | 2 | 激进回收下同 actor 仍串行、退休邮箱拒绝提交 |
| `internal/ActorRuntimeShutdownTest` | 5 | 关闭语义：必须消费的排空、可丢弃的丢弃、关闭后提交快速失败、索引清空、try-with-resources |
| `internal/ActorRuntimeWindowSizingTest` | 9 | 窗口推导：显式 window、核数×倍数、无隐藏下界、异常核数/倍数防御、runtime 实际装配与非法倍数失败 |
| `internal/ActorScheduleFailureTest` | 3 | 执行器提交失败：短暂失败后消息仍送达、连续失败后快速失败不悬挂 |
| `internal/ActorScopeAndCapTest` | 10 | 归属域与 cap 预算：Σ(显式 cap) ≤ 窗口、cap 来源优先级、未匹配 `<Type>` 启动失败 |
| `internal/ActorShutdownPassivationTest` | 5 | 关服时把状态 actor 落库、残余 actor 收到 `onDestroy` |
| `internal/ActorStatefulTest` | 9 | 有状态 actor：恰好创建一次、无需业务锁串行、passivation→销毁、新消息取消销毁、onCreate 失败可恢复、查询逃逸后仍完成 |
| `internal/ActorSubjectOnlineTransitionTest` | 1 | 主体在线状态切换与离线回收判据接线 |
| `internal/ActorTypeContractTest` | 5 | 模块入口契约：同 module 可重复绑定同类型入口、拒绝跨类型接管、`ActorKey` 类型段校验 |
| `internal/ActorTypePermitIsolationTest` | 2 | 模块额度隔离：一个模块等额度时不能饿死别的模块、单模块并发仍有上限 |
| `internal/ActorTypePermitWaitQueueTest` | 2 | 类型 cap 等待队列：拿不到许可不入 ready 队列空转、释放后按序唤醒 |
| `internal/ActorTypeRebindGuardTest` | 4 | **D2**：遗留邮箱挡住重绑（报错含数量/样例/处理建议）、显式丢弃后可重绑且拿到新实例、干净卸载可直接重绑 |
| `internal/ActorTypeRegistryConcurrencyTest` | 2 | 类型登记表的并发安全与后注册者不覆盖首次 cap |
| `internal/ActorTypeUnregisterTest` | 3 | 卸载后摘邮箱并停止路由、可重绑、passivation 失败时保留邮箱 |
| `internal/ActorWindowExpansionTest` | 3 | 观测驱动的 lane 窗口扩容：上限、增量、外部监听器通知 |
| `internal/SubmitRetryLoopTest` | 5 | 重试循环算术、上限与中断处理 |
| `internal/TypePermitGateTest` | 4 | **额度语义**：用尽即拒、释放后可再用、跨线程抢不超过额度、观测关闭时 `peakInFlight()` 恒为 0（见 §九·一） |
| `internal/TypePermitReporterTest` | 15 | **额度上报**（需观测开启，见 §六·一）：denied 精确计数、peak 跨真实邮箱执行、按模块产出报表 |

另有 4 个非用例文件（`ActorEntryTestAccess` / `ActorRuntimeConfigTestAccess` / `Throws` / `internal/ActorRecyclePressureBench`；其中 `ActorRecyclePressureBench` 是 `main` 入口的压测工具），surefire 不会收集。



### 六·四、三条"池版先踩到、已回迁到本模块"的写法（2026-10-21）

这三条都**与执行载体无关**，所以两边必须一致（`actor-pool` 的 `ActorParityWithVirtualTest` 会强制这一点）：

1. **`ActorPassivationSemanticsTest` 先等 `onDestroy` 计数到位，再断言"恰好一次"**。
   `onDestroy` 是投递到执行器**异步**执行的，虚拟线程同样异步 —— 原来"两个派发线程返回后立刻断言"
   是构造上的竞态（本机实测 8 次运行 0 次失败，只是概率低）。现在等 `waitUntil(...)` 再加 **200ms 观察期**：
   前者消除"太早断言"，后者才能抓住"多调用一次"。
   **敏感性验证（1:1）**：在 actor 的 `onDestroy` 里对**最后一轮**额外延迟 50ms 再 `+1` ——
   旧写法 **3/3 通过（假阴性）**，新写法失败 `expected:<200> but was:<201>`。
2. **`ActorManagerRoutingTest` 走 `ActorRuntimeFactory.resolveWindow`**（生产 javadoc 声明的唯一入口），
   不再自己拼 `resolveMaxConcurrentTasks` —— 后者只拿得到 `Common` 级倍数与默认下界，
   一旦某 lane 配了自己的 `windowFactor`，用例算出的窗口就必须与该 lane 的实际配置一致。
3. **`ActorTypeRebindGuardTest` 的丢弃循环**：`discarded += …` 且以 `orphanMailboxCount() > 0` 为条件
   （原写法以"本次返回 0"为条件，会丢掉部分成功的计数）。

约定：
- junit 用 **4.12**，**不要用 4.13+ 的 API**（`assertThrows` / `ThrowingRunnable`）——需要时用 `Throws`；
- surefire 显式钉 **3.2.5**；
- 用例**不要**调用 `ActorRuntimeControl.shutdownGracefully()`：那会把**进程级** runtime
  永久关掉，导致同一 JVM 里后续用例全挂（要隔离就放到单独的 runtime 实例上）；
- 新增"防回归"用例要做**敏感性验证**（临时还原缺陷确认用例真的失败）；
  注意**还原源码 ≠ 还原 class** —— 用 `Copy-Item` 还原会保留旧时间戳，
  使 `.class` 比 `.java` 新、Maven 跳过重编译，从而得到**假结论**（详见根文件 §五）。

### 六·五、全量构建时 `ActorStatefulTest` 会**假红**（2026-11-20 实测）

**现象**：`mvn -o install` 跑到 `actor-virtual` 时，
`ActorStatefulTest.shouldSerializeStateMutationWithoutBusinessLocks` 失败，用例耗时 **30.15s**，
失败点是 `assertTrue(finished.await(30, TimeUnit.SECONDS))`。

**触发条件**：13 模块全量构建（`windowbench` 的压测用例与 `engine` 的端到端用例同时在跑），CPU 被压满；
用例本身是「4 线程各投 500 条 `incrementSlowly()` 消息，等 30 秒收工」。

**判据**：**单跑该用例是不是绿**。
实测 `mvn -o -pl actor-virtual test -Dtest=ActorStatefulTest` → 9/0/0（两个 execution 都绿），
随后全量重跑 → 13 模块 BUILD SUCCESS。

**做法**：看到这条红先单跑确认，再重跑全量；**不要**把 `await(30s)` 调大或去掉 ——
那样会让「串行化被破坏、消息真的卡住」这种真缺陷也变成假绿。
证据：`platform-results/2026-11-20_reload-broadcast/full-build-attempt1-flaky-actor.log`（红）与 `full-build.log`（绿）。

## 七、与 engine 的关系（待办）

- engine 已经改为**依赖本模块**，不再内嵌 actor 源码副本；engine 提供自己的
  `actor/actor_runtime.xml`（见 §三）。
- `ActorRuntimeControl` 是本模块相对上游新增的类：`ActorManager` 是包内可见、
  `shutdown()` 也是包内可见，于是"关服时关闭 runtime"在包外**没有入口**。
  本类暴露 `shutdownGracefully()` 与 `requireConfiguredTypesRegistered()` 两个方法作为公开门面。
- 上游还有一份**线程池版**（`actor_v2`），**没有**被抽进本模块。
  本模块只有虚拟线程版。若将来要合入，注意两者的窗口/额度旋钮不同
  （线程池版的旋钮是 `Common.sharedWorkerPoolSize` + `windowFactor`）。

### 七·一、推荐的落位：**房间 actor + 玩家 actor + 双通道**（2026-11-10 用户拍板的架构）

用户 2026-11-10 明确的架构：**可靠消息走 TCP 长连接、密集的帧/状态同步走 UDP 或 KCP，
整体仍是 actor 模型，但区分房间 actor 与玩家 actor**。这与 engine 已有的双通道设计一致
（见 `engine/docs/03-config-and-transport.md` §二十～二十二、`udp-session-claim.md`），
**不需要改引擎**，需要的是业务侧的落位规则。

**通道 ↔ actor 的对应（每条消息只有一个属主）**：

| 入站来源 | 交给谁 | 理由 |
|---|---|---|
| TCP/WS（背包、任务、充值等可靠操作） | **玩家 actor** | 玩家维度状态；串行保证在玩家内部 |
| UDP / KCP（帧输入、状态同步等密集操作） | **房间 actor** | 房间维度状态（成员、AOI）；同一房间必须单线程串行 |
| 出站：给单个玩家的可靠消息 | 玩家 actor → TCP 会话 | 与入站同一串行上下文 |
| 出站：帧/状态广播 | 房间 actor → `TransportManager.sendResponse(resp, recipients)` | **一次序列化扇出**，不占 dispatcher |

**三条必须遵守的规则（违反任何一条都会变成难查的乱序/丢状态）**：

1. **一个会话只有一个写者**。同一玩家的 TCP 会话只由玩家 actor 写；
   同一玩家的 UDP/KCP 会话只由房间 actor 写（扇出时写）。
   两个 actor 同时写同一个会话 → 到达顺序由调度决定，帧与业务消息会乱序。
   若某条可靠消息必须与帧严格有序，把它也收敛到房间 actor 发出，或让协议自带序号。
2. **UDP/KCP 会话必须与可靠会话绑定**（engine 已实现：认领票据由 TCP 登录签发，
   见 `udp-session-claim.md` 的 D1–D9）。业务侧只需保证"加入房间时把 udp 会话 id 交给房间 actor"，
   离开/断线时注销；否则伪造源地址即可注入帧。
3. **房间 actor 的消息体长度 = 房间人数 × 每次写出的成本**。100 人房间每帧一次扇出约 100µs
   （按每次会话查表 ~1µs 估）；1000 人房间会到 1ms 级，占住一个窗口许可。
   **建议房间人数设上限（100~200）**，把"大世界"拆成多个房间 actor，而不是把房间做大。

**容量口径（本模块实测 + engine 已有实测）**：

| 约束 | 上限 | 换算 |
|---|---|---|
| actor dispatcher（单线程） | 1 337 304 事件/秒 | 房间数 × 帧率 + 玩家可靠消息数 之和 |
| KCP 推送（单端点） | ~61 000 帧/秒 | 20Hz → 约 3 000 玩家/端点；4 端点 ≈ 12 000 |
| 玩家 actor 内存 | 约 1KB/actor | 10 万在线 ≈ 100MB 额外常驻 |

**读法**：房间扇出（房间数 × 帧率）几乎不占 dispatcher（100 房间 × 20Hz = 2 000/s，0.15%），
所以"帧同步"的瓶颈在 **KCP 端点数**；而"玩家可靠消息"才吃 dispatcher 与窗口 ——
两类消息的扩容手段不同，不要混着调。

**引擎侧这条链已核实（2026-11-10）**：
`TransportManager.sendResponse(resp, recipients)` → 按引擎分组 →
`AbstractTransportEngine.sendResponse` 只调一次 `Response.getData(recipients.length)` →
`Response.getData` **序列化一次 + 按人数 retain**（`engine-api` 的 `ResponseFanOutTest` 三条守住，
含"扇出不能改变内容"）。所以"一帧发 100 人"确实是 1 次序列化 + 100 次 release，
不是 100 次序列化 —— 这是帧同步容量成立的前提。

## 八、javadoc：校验口径与既有文档债（2026-10-10 实测）

**校验口径**（父 pom 的 javadoc 插件配置，见 `game-platform/pom.xml`）：
显式写了 `<doclint>all,-missing</doclint>` 与 `<quiet>false</quiet>`。

- **`quiet=false` 的原因**：实测 `mvn install`（生命周期里的 `javadoc:jar`）会打出 doclint 告警，
  而单独跑 `mvn javadoc:jar` 时**看不到**（插件 `jar` goal 的 quiet 默认值与 `javadoc` goal 不同）——
  "有时看不到"等于没有校验。
- **`-missing` 的原因（有意的范围决定）**：加上 `missing` 组时全仓 **1309 条**告警，构成是
  `no comment` 546 / `no @return` 363 / `no @param` 303 / `no @throws` ~40 / 默认构造与无主描述 ~50。
  这些全是"文档写得全不全"，不是"文档对不对"。批量补只会产出"复述代码"的注释，
  而根文件的约定是注释写为什么、不复述代码在做什么。
  关掉 `missing` 之后，真正会被判错的仍然守着：**reference**（`{@link}` 指向不存在的类型）、
  **html**（标签不配对）、**syntax**、**accessibility**，且这几类错误会让构建失败。
- **顺带修掉的一类真实缺陷**：`empty <p> tag` —— `<p>` 紧接标题（`<h2>`）时是个空段落，
  全仓 18 处（10 个文件），已删掉那些冗余 `<p>`。

**判据**：`mvn -o -pl <模块> javadoc:jar` 的告警条数（当前 **0**，实测 4 个模块）。
要重新收紧时把 `-missing` 去掉，并按模块逐个补文档 —— 那是一项独立任务，不是一次格式化。

## 九、两条"读数会骗人"的地方（2026-10-20 补用例时实测确认）

### 九·一、观测关闭时 `peakInFlight()` 恒为 0

`TypePermitGate.tryAcquire()` 里那次峰值原子写被 `if (ActorObservation.ENABLED)` 包着 ——
**观测没开就不做**（热路径省一次原子写）。所以：

- `inFlight()` **永远准**（它只是算 `max - availablePermits`）；
- `peakInFlight()` / `peakAndReset()` 在观测关闭时**恒为 0**，而 **0 正好会被读成"这个模块从没忙过"** ——
  于是"额度配多少"的判断会建立在"没采集"上。

**判据**：引用 `peak`/`denied` 做调参之前，先确认 `-Dcom.zyd.game.actor.observe=true` 是开着的
（**2026-10-27 起只有这一个名字**：`windowbench.actor.observe` 那个旧前缀兜底名已删除。
删除理由不是"图省事"：兜底名是上游产品的名字，而"什么时候能删"永远等不到答案；
删之前已确认全仓没有调用方在读旧名（当轮全量用例验证）。
`ActorObservationTest.propertyNamesAreFrozenRuntimeContracts` 现在断言的是**旧名必须失效** ——
若哪天有人为了"兼容"把兜底加回来，那条断言会失败，因为那等于让
"我写了新名=false 却被旧名打开"这种反直觉情况重新出现。
`modulePermitReportMillis` 同理，本模块只有 `com.zyd.game.actor.modulePermitReportMillis` 一个名字（`actor-pool` 对应 `com.zyd.game.actor.pool.modulePermitReportMillis`））;
`TypePermitGateTest.peakStaysZeroWhileObservationIsDisabled` 把这条写成了断言，
免得下一个人把它当 bug 去"修"。

**为什么这条没被测成"开着的分支"**：`ActorObservation.ENABLED` 是**类初始化时**读一次的
`static final`，同一 JVM 里改系统属性无效（要先 `-D` 再启动）。要覆盖它得另起子进程，
我把这个限制写在用例注释里，而不是写一个"看起来测了其实没测"的用例。

### 九·二、"容量"与"实际能塞几条"不是一一对应（溢出槽）

我第一版背压用例断言"容量 1 → 第 3 条必被拒"，**实测第 3 条被接受了**。
原因是邮箱满时还有一条**溢出槽**路径（`ActorMailbox.tryMarkOverflowQueued` /
`ActorRuntime.overflowQueueDepth()`）—— 刻意留一个"至少别丢这一条"的位置，不是缺陷。

**所以背压用例守的是不变量而不是容量**：① 有限次提交内一定会被拒；② 被接受的按 FIFO 执行完。
写新用例时不要按"容量 = N 就必然在第 N+1 条拒绝"去断言，那条等式不成立。
