# actor-virtual 模块约定（artifact `com.zyd.game:actor-virtual`，包 `com.zyd.game.actor`）

> **文档状态（2026-12-29）**：现行局部约定与踩坑记录。配置形态以 §三 为准；历史实测、吞吐基准、拆分复核与旧版经过已迁至 `archive/module-docs/actor-virtual/actor-runtime-history.md`（只读）；有状态 Actor 历史设计见 `archive/module-docs/actor-virtual/actor-stateful-design.md`（只读）；规则正文见同包 `actor-key-rules.md`。模块文档总览见 `docs/reference/development-index.md` §1.1。
>
> **现行配置形态（2026-12-10 起）**：`actor/actor_runtime.xml` 只有 `<Common>` / `<Lane>` / `<Type>` 三种节点；执行资源按 lane 分配（内置 `CRITICAL` / `NORMAL` / `BEST_EFFORT`，可用 `ActorLane.define` 扩展），窗口为逐字 `window` 或 `核数 × windowFactor`（无隐藏下界）；类型只对实测热点显式写 `cap`（同 lane 内 `Σ(cap) ≤ 窗口`），代码 cap 优先于 `<Type cap>`；`ActorRuntimeProfile`、`<Global>` / `<Sworn>` / `<Module>`、`maxConcurrentTasks` 已删除，写入即启动期失败；未匹配的 `<Type>` 启动收尾失败。**不保留兼容层**。
>
> 与 `actor-pool`（线程池版，包 `com.zyd.game.actor.pool`）是同一设计的两份执行载体：互不依赖、不可互换，必须同一批次同步修改，约定见 `actor-pool/copilot-instructions.md`。跨模块通用规则见 `docs/current/architecture.md` 与 `docs/rules.md`。

## 一、定位与构建

**定位**：Actor 运行时。模块额度、按 key 串行、邮箱回收、生命周期策略、观测面。编译期只依赖 `slf4j-api`，**不要**引入任何上层或自有模块依赖。

- 目标 **JDK 25（LTS）**，与 engine 对齐；本机默认 `JAVA_HOME` 可能指向 JDK 11，直接跑 `mvn` 会用错 JDK。推荐用 `node scripts/run-mvn-quiet.mjs ...`（自动探测 JDK 25）或显式设置 `JAVA_HOME`。
- 本模块在聚合构建中；单独验证用 `mvn -B -pl actor-virtual -am -Dtest=<Class> test`。engine 依赖本地仓库里的 actor jar，只改本模块并要让下游看到时必须 `install`。

## 二、日志出口是 `ActorLog`，不是消费方的日志类

- 本模块日志一律走 `ActorLog.defaultLog`，日志器名 `com.zyd.game.actor.default`。
- 消费方日志配置（log4j2.xml / logback.xml）要加 `com.zyd.game.actor` 的 logger 规则，否则 actor 日志静默落到 root 默认级别（表现为日志不见 / 变多）。
- 判据：改完日志配置后，确认 actor 启动额度上报等日志出现在预期输出里，而不是"没报错就算过了"。

## 三、`actor/actor_runtime.xml`：本模块自带默认值，消费方可覆盖

**事实**：`ActorRuntimeConfig` 按 classpath 固定路径 `actor/actor_runtime.xml` 加载；结构为 `Common`（可选）+ 每个已登记 lane 一个 `Lane` + 可选 `Type`。配置放在 `src/main/resources/actor/actor_runtime.xml` 随模块发布；消费方在自身 `src/main/resources` 放同名文件即可覆盖。启动时 `ClassLoader.getResources` 枚举副本：一份打 INFO（`config source: <url>`），多份打 WARN 并列出全部 URL（第一份生效）。**消费方必须确认自己那份真的生效**；默认值里不写 `Type`（`<Type>` 必须对应已登记类型，否则消费方一启动就失败）。

### 三·二、下游新增 lane：三件套 + 两个顺序陷阱

lane 的集合可扩展（`ActorLane.define`），语义仍只由代码决定（`LanePolicy`）。

**三件套，缺一不可**：

1. **代码登记**（必须早于任何 Actor* 类被触碰，通常放入口类静态初始化块）：
   ```java
   static { ActorLane.define("MAIL", LanePolicy.normal()); }
   ```
2. **配置补一段**（每个已登记 lane 都必须有，缺了启动失败）：
   `<Lane name="MAIL" window="16" maxMessagesPerSchedule="24"/>`
3. **类型声明用那个常量**：`new ActorTypeEntry<>("mail", ActorLane.MAIL)`。

**陷阱一：登记晚于配置加载**。`ActorRuntimeConfig` 是静态单例，首次被触碰就加载配置并冻结登记表；此后 `define` 抛异常。
**陷阱二：`ActorLane` 与 `LaneRegistry` 的静态初始化重入**。内置三个常量必须由 `ActorLane` 自己创建再 `register`，不能让常量走 `define`：否则「配置先加载 → freeze → define → 创建 `ActorLane` → 常量又 define 同名 lane」会覆盖表项，而 `ActorLane` 按身份比较，表现为 `actor lane not configured: CRITICAL`。

**名字约束**：`[A-Z][A-Z0-9_]*` 且 ≤ 16 字符（`actor_permit_expansion_log.Profile` 为 `VARCHAR(16)`，超长会在运行期写扩容审计时才失败）。

### 三·一、**未知节点 / 未知属性一律启动期失败**

`ActorRuntimeConfigParser.validateStructure` 在读取节点前运行：属性名/节点名拼错、把 `<Lane>` 键写到 `<Common>`、写已删除节点或写了两个 `<Common>` 均启动失败，错误带最接近的合法名（如 `Unknown attribute windowFctor on <Lane>, known=[...] (did you mean windowFactor?)`）；`xmlns` / `xmlns:*` 豁免。`<Type>` 无对应已登记类型同样启动失败。选择失败而非 WARN：属性拼错回退默认值连日志痕迹都没有。守卫 `ActorRuntimeConfigUnknownKeyTest` 覆盖逐条抛错、属性白名单冻结与报错文本确定性（`known=[...]` 与 `did you mean X` 走 `sortedNames()`，不直接 `Set.toString()`）。

**与 `actor-pool` 的差异**：池版 `<Common>` 多 `sharedWorkerPoolSize` / `sharedWorkerQueueCapacity` 两个键，且窗口被池大小封顶；多出来的封顶键会吸收拼错差异（能跑但更慢），两边的白名单各自冻结，见 `actor-pool/copilot-instructions.md` §五·一。

## 四、包结构与拆分纪律

**现状**：`com.zyd.game.actor`（导出，31 个 public 顶层类型）+ `com.zyd.game.actor.internal`（不导出，28 个类型，全部 `public`）；`module-info.java` 只 `exports com.zyd.game.actor`。边界由 module-info exports 与 `ActorPublicApiSurfaceTest` 共同保底（见 §五）。导航先看 `package-info.java`。

**不拆子包**（2026-10-24 复核，2026-12-25 复核计数 31 / 28）：拆子包买不到封装（类型已是 `public`，模块外照样不可见），只会再放宽约 91 处包内可见成员，而且 `.internal` 本来就有包环；真正的可读性成本在文件大小，应拆类而不是拆包。仅当 `internal` 超过约 30 个类型，或出现第 5 个独立域且与核心单向依赖时重新评估（首选拆 `internal.pending`）。

**拆分纪律**：

1. 只拆**冷路径**（启动期解析、类型登记 / cap 校验等）；不拆每消息经过的热路径（`ActorRuntime` / `ActorMailbox`）。
2. 拆分不能新增热路径间接层：`ActorManager` 每次提交仍是「一次 `ConcurrentHashMap.get` + 一次 `compute`」。
3. 文件太大优先**拆类不拆包**（如 `ActorRuntimeConfig` 拆出解析器、`ActorManager` 拆出 `TypeRegistry`），并保留门面方法让调用点不变。

## 五、公开 API 边界靠用例冻结，不靠人记得

`ActorPublicApiSurfaceTest` 断言 `com.zyd.game.actor` 包下 `public` 顶层类型的集合恰好等于一份显式清单。新增/删除 `public` 类型必须同步改清单，否则构建期失败——要么它确实是对外 API（加进清单并写进 `package-info`），要么保持包内可见。

### 五·一、"用户在线就不回收"怎么接（**框架不认识"维度"，接线在业务侧**）

**框架不提供"维度"概念**：只留两个口子——`ActorTypeEntry#mailboxLifecyclePolicyOf(ActorKey)` 决定策略，`ActorTypeEntry#isSubjectRecyclable(long)` 回答"这个主体能不能收"。

**可抄的完整示例**：`engine-demo/src/main/java/com/zyd/game/engine/demo/actor/UserOnlineLifecycleEntry.java`（配 `UserOnlineQuery`）。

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

**两个会静默失效的坑**：

| 坑 | 后果 | 判据 |
|---|---|---|
| `actorKey.id()` 不是主体 id（userId） | `isSubjectRecyclable` 恒 false → 永不回收，内存只涨不降 | 接线前确认 `ActorKey` 第三段就是 userId |
| 只配 lane 默认 `IDLE_*`、不写覆写 | `IDLE_*` 完全不看在线状态 → 在线用户照样被收 | 有状态用户 actor 不能照抄无状态通道的 `IDLE_30_MIN` |

**为什么维度只能由业务声明**：`ActorKey` 的 `variant` 段是业务变体不是维度，且存在"同 actorType 同 variant、只有 id 语义不同"的情况，字符串段推不出来，只能业务在 `mailboxLifecyclePolicyOf` 里分支。守卫：`ActorSubjectOnlineTransitionTest`（端到端）与 `UserOnlineLifecycleEntryTest`。

## 六、用例（**217 条** = `default-test` 202 + `observation-enabled-test` 15；2026-12-25 复核）

运行：`mvn -B -pl actor-virtual test`（或全量 `node scripts/run-mvn-quiet.mjs test`）。

> **与线程池版（`actor-pool`）的关系**：本模块是**源**，那边是**同步出来的副本**；"哪些文件允许不同"由 `actor-pool` 的 `ActorParityWithVirtualTest` 守。**改本模块的实现或用例后要跑一次那边的那条用例**，规则见 `actor-pool/copilot-instructions.md` §三。

### 六·一、两个 surefire execution（不分成两个 JVM 就一定有一批用例挂）

本模块 surefire 配了两个 execution：`default-test`（其余全部用例，观测面关闭）与 `observation-enabled-test`（只有 `TypePermitReporterTest`，带 `com.zyd.game.actor.observe=true`）。因为 `TypePermitGateTest#peakStaysZeroWhileObservationIsDisabled` 守"观测关着时热路径不写原子量"，而 `TypePermitReporterTest` 的断言在观测关闭时恒为 0；`ActorObservation.ENABLED` 是 `static final`，同一 JVM 改属性无效。看到这两类任一整类失败，先查是否被合到一个 JVM 了。

### 六·二、三个测试侧桥（生产可见性一个字都没放宽）

| 桥（`src/test/java/com/zyd/game/actor/`） | 代替什么 | 为什么不是"改成 public" |
|---|---|---|
| `ActorEntryTestAccess` | `ActorTypeEntry#resolveMailboxConfig`、`#invoke`、`StatefulActorTypeEntry#invokeActor` | 放宽就把内部配置/受保护入口变成对外 API |
| `ActorRuntimeConfigTestAccess` | `ActorRuntimeConfig#parse` / `#validateWindowFactor` | `ActorPublicApiSurfaceTest` 就是挡"为测试放宽生产可见性" |
| `Throws` | JUnit 4.13 的 `assertThrows` | 父 pom 钉 junit 4.12，4.13 API 在测试编译期就失败 |

### 六·三、用例清单

| 用例 | 条数 | 守什么 |
|---|---|---|
| `ActorKeyTest` | 9 | 结构化 key：`of`/`encode`/`decode` 互逆、非法分隔符与空段校验 |
| `ActorLaneRegistryTest` | 12 | lane 登记表：内置三个、自定义 `define` 与策略冲突/幂等、名字规则与 ≤16 字符、冻结后拒绝与可操作提示、配置与登记集合等号 |
| `ActorPermitExpansionPolicyTest` | 5 | 额度自动扩容策略：步长、上限与边界值 |
| `ActorPublicApiSurfaceTest` | 4 | ① 公开 API 边界冻结（见 §五）；② module-info 只导出 `com.zyd.game.actor`；③ 导出包公开成员不得出现 internal 类型 |
| `ActorRuntimeConfigTest` | 12 | 配置解析、cap 选择优先级与来源、lane 窗口来源、`<Type>` 非法/重复必败、默认配置单例加载 |
| `ActorRuntimeConfigUnknownKeyTest` | 12 | 未知节点/属性启动期必败、就近拼写提示、属性白名单冻结与确定性报错 |
| `ActorRuntimeSmokeTest` | 2 | 同 key 串行 + FIFO、跨 key 并行（真 runtime，不碰 engine） |
| `ActorRuntimeXmlResourceTest` | 2 | classpath 上 `actor/actor_runtime.xml`：注释里不得出现 `--`、必须能真正解析且覆盖表自洽 |
| `ActorSubmitRetryTest` | 5 | 有界提交重试：值语义、仅对邮箱满重试、退避与端到端接线 |
| `internal/ActorLifecyclePolicyTest` | 9 | 生命周期策略：按 id/主体分离、入口覆盖档位默认、从 XML 解析 preset（非法名回退并 WARN） |
| `internal/ActorMailboxBackpressureTest` | 1 | **背压不变量**：有限次提交内一定会被拒、被接受的每一条都按 FIFO 执行完（见 §九·二） |
| `internal/ActorMailboxFullWarnRateTest` | 5 | 邮箱满告警限流：同一 actor 不刷屏 |
| `internal/ActorManagerRoutingTest` | 7 | 按 lane 路由到各自 runtime、邮箱容量按 lane 取 |
| `internal/ActorManagerRuntimeRebuildTest` | 1 | runtime 被关闭后能重建（热重载路径） |
| `internal/ActorObservationTest` | 4 | **观测开关判据**：只有字面量 `true` 才开；属性名 `com.zyd.game.actor.observe` 冻结 + 旧名兜底 |
| `internal/ActorPassivationSemanticsTest` | 4 | 并发下 `onDestroy` 恰好一次（见 §六·四）、失败按退避重试、有新消息时重新变回"需要保存" |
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

另有 4 个非用例文件（`ActorEntryTestAccess` / `ActorRuntimeConfigTestAccess` / `Throws` / `internal/ActorRecyclePressureBench`）。

### 六·四、测试写法约定（池版先踩到、两边必须一致）

以下三条与执行载体无关，两边必须一致（`ActorParityWithVirtualTest` 会强制）：

1. **`ActorPassivationSemanticsTest`**：先等 `onDestroy` 计数到位，再加 200ms 观察期断言"恰好一次"——避免**构造上的竞态**（`onDestroy` 异步执行，立刻断言会漏检"多调用一次"）。
2. **`ActorManagerRoutingTest`**：走 `ActorRuntimeFactory.resolveWindow`（生产唯一入口），不自己拼窗口。
3. **`ActorTypeRebindGuardTest`**：`discarded += …` 且以 `orphanMailboxCount() > 0` 为循环条件。

**约定**：

- junit 用 **4.12**，**不要用 4.13+ 的 API**（需要时用 `Throws`）；surefire 显式钉 **3.2.5**。
- 用例**不要**调用 `ActorRuntimeControl.shutdownGracefully()`：那会把进程级 runtime 永久关掉，导致同 JVM 后续用例全挂。
- 新增"防回归"用例要做**敏感性验证**（临时还原缺陷确认用例真的失败）；注意还原源码 ≠ 还原 class：用 `Copy-Item` 还原会保留旧时间戳，导致 Maven 跳过重编译、得到假结论。

详细经过见历史文档 §四。

### 六·五、全量构建时 `ActorStatefulTest` 会假红

全量构建 CPU 被压满时，`ActorStatefulTest` 的等待类断言可能超时假红。**判据**：单跑该用例是否为绿；**做法**：先单跑确认再重跑全量，**不要**调大 `await(30s)` 或去掉断言（否则真卡住也会变假绿）。详见历史文档 §四。

## 七、与 engine 的关系

- engine 已改为依赖本模块，并提供自己的 `actor/actor_runtime.xml`（见 §三）。
- `ActorRuntimeControl` 是公开门面：暴露 `shutdownGracefully()` 与 `requireConfiguredTypesRegistered()`（`ActorManager` 与 `shutdown()` 是包内可见）。
- 线程池版在独立模块 `actor-pool`，不被内嵌；两版互不依赖，见 `actor-pool/copilot-instructions.md`。

**房间 actor + 玩家 actor 落位要点**（2026-11-10 用户拍板；完整容量测算见历史文档 §五）：

| 入站来源 | 交给谁 |
|---|---|
| TCP/WS 可靠操作（背包、任务、充值等） | 玩家 actor |
| UDP / KCP（帧输入、状态同步等密集操作） | 房间 actor |
| 出站单播 | 玩家 actor → TCP 会话 |
| 出站帧/状态广播 | 房间 actor → `TransportManager.sendResponse(resp, recipients)` 一次序列化扇出 |

三条硬规则：**一个会话只有一个写者**（同一玩家的 TCP 会话只由玩家 actor 写，UDP/KCP 会话只由房间 actor 写）；**UDP/KCP 会话必须与可靠会话绑定**（引擎认领票据机制）；**房间人数建议上限 100~200**，把大世界拆成多个房间 actor。

## 八、javadoc：校验口径

- 父 pom 的 javadoc 插件配置：`<doclint>all,-missing</doclint>`、`<quiet>false</quiet>`（生命周期里跑 `javadoc:jar` 也能看到告警）。
- `-missing` 有意关闭：只守 `reference` / `html` / `syntax` / `accessibility`，这几类错误会让构建失败；补缺失注释属于独立任务，不是格式化。
- 判据：`mvn -o -pl <模块> javadoc:jar` 告警条数为 0。

## 九、两条"读数会骗人"的地方

### 九·一、观测关闭时 `peakInFlight()` 恒为 0

`TypePermitGate.tryAcquire()` 里的峰值原子写被 `if (ActorObservation.ENABLED)` 包着；观测关闭时 `peakInFlight()` / `peakAndReset()` 恒为 0，而 0 会被误读成"从没忙过"。引用 `peak`/`denied` 调参前先确认 `-Dcom.zyd.game.actor.observe=true`（**只有这一个名字**，旧前缀 `windowbench.actor.observe` 已删除；`ActorObservationTest.propertyNamesAreFrozenRuntimeContracts` 断言旧名必须失效）。`modulePermitReportMillis` 同理只有 `com.zyd.game.actor.modulePermitReportMillis` 一个名字。`TypePermitGateTest.peakStaysZeroWhileObservationIsDisabled` 把这条写成了断言，别把它当 bug 修。

### 九·二、"容量"与"实际能塞几条"不是一一对应（溢出槽）

邮箱满时还有一条**溢出槽**路径（`ActorMailbox.tryMarkOverflowQueued` / `ActorRuntime.overflowQueueDepth()`），刻意留一个"至少别丢这一条"的位置。写用例时不要按"容量 = N 就必然在第 N+1 条拒绝"断言；背压用例守的是不变量：① 有限次提交内一定会被拒；② 被接受的按 FIFO 执行完。

## 十、历史材料

- `archive/module-docs/actor-virtual/actor-runtime-history.md`：原指令文档迁出的实测过程、吞吐/容量基准、拆分复核、旧版经过与落位测算。
- `archive/module-docs/actor-virtual/actor-stateful-design.md`：有状态 Actor 设计与 2026-09 各轮实测，保留 § 号供 Javadoc 引用。
