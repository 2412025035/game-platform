# actor-pool 模块约定（`com.zyd.game.actor.pool`，线程池版）

> **文档状态（2026-12-29）**：现行局部约定与踩坑记录。配置形态与 `actor-virtual` 相同（`<Common>` / `<Lane>` / `<Type>`，按 lane 分配，**不保留兼容层**，两版必须同批次同步改）。规则正文唯一出处是 `actor-virtual` 同包的 `actor-key-rules.md`，本模块同包 `actor-key-rules.md` 只保留线程池版差异说明；历史细节与同步经过见 `archive/module-docs/actor-virtual/actor-runtime-history.md`（只读）。模块文档总览见 `docs/reference/development-index.md` §1.1。
> 与 `actor-virtual`（虚拟线程版，包 `com.zyd.game.actor`）是同一设计的两份执行载体，跨模块通用规则见 `docs/current/architecture.md` 与 `docs/rules.md`。

## 一、定位：与 `actor-virtual` 是同一套设计的两份执行载体

| | `actor-virtual` | `actor-pool`（本模块） |
|---|---|---|
| artifact | `com.zyd.game:actor-virtual` | `com.zyd.game:actor-pool` |
| 包 | `com.zyd.game.actor`（实现 `…actor.internal`） | `com.zyd.game.actor.pool`（实现 `…actor.pool.internal`） |
| mailbox 执行载体 | 虚拟线程（阻塞时让出 carrier） | **固定大小的共享平台线程池** |
| 配置资源 | `actor/actor_runtime.xml` | `actor-pool/actor_runtime.xml` |
| 日志器名 | `com.zyd.game.actor.default` | `com.zyd.game.actor.pool.default` |
| 观测开关 | `com.zyd.game.actor.observe` | `com.zyd.game.actor.pool.observe` |
| 用例 | 217 条（202 + 15） | 227 条（212 + 15，2026-12-25 复核） |
| 包结构 | 导出包 public + `internal`（全 public） | 同左；**不拆子包的判据见 `actor-virtual/copilot-instructions.md` §四** |

**两个模块互不依赖、也不可互换**：`ActorKey` / `ActorTypeEntry` / `ActorLane` / `ManagedActor` 在两边是不同类型；一个进程同时装两套时各自独立注册、各自 `ActorRuntimeControl.shutdownGracefully()`。**不要**让其中一个依赖另一个 —— 那会把"执行载体的选择"变成"类加载顺序的选择"。

## 二、三条本模块独有的规则（改代码前必读）

1. **窗口被池大小封顶**：`window = min(核数 × windowFactor, Common.sharedWorkerPoolSize)`，被封顶时打 WARN（带请求值与池大小）。要更高并发必须**同时**抬高 `sharedWorkerPoolSize`；只调 `windowFactor` 会被静默截断（现象：窗口调大了吞吐不变）。代码位置：`ActorRuntimeFactory#capToWorkerPool`。
2. **工作池有界 + CallerRunsPolicy**：池与队列都满时由 dispatcher 线程执行 mailbox，所以 `ActorRuntime.runMailbox` 有"我在 dispatcher 线程上就只跑一个时间片"的保护。去掉它 → 单个热点 actor 占住 dispatcher → 其它 actor 被饿死（现象：某些 actor 延迟突然变秒级，而 CPU 不高）。
3. **控制面定时池只有 2 个线程**：watchdog + 周期扫描 + 事件触发的立即扫描共用它。减到 1 会让"立即扫描"排队，表现是"事件通道配了却没提前扫"（`ActorRecycleTriggerChannelTest` 守这条）。

## 三、同步 `actor-virtual` 的改动时：哪些能直接拷，哪些必须手工合并

**差异清单以 `ActorParityWithVirtualTest` 为唯一来源**（`MAIN_DIFFERENCES` / `TEST_DIFFERENCES` / `TEST_ONLY_IN_POOL` / `DOC_DIFFERENCES`），不要在本文件复制清单（容易过期）。已知的有意差异包括：线程池语义（`ActorControlPlane` / `ActorRuntime` / `ActorRuntimeDefaults` / `ActorRuntimeFactory` / `ActorRuntimeConfig` / `ActorRuntimeConfigParser`）、各一句 javadoc 措辞（`ActorMailbox` / `ActorRuntimeObservability` 等）、整份重写的入口文档 `package-info.java`、以及各自模块的公开面/配置类测试。

**做法**：

1. 不在差异清单里的文件**以 `actor-virtual` 为准**（只替换包名）；它们本来就是同一份代码。
2. 在差异清单里的文件**只做定点修改**，禁止整份覆盖 —— 整份覆盖会抹掉已登记的有意差异，而 parity 的报错（"登记为有意分叉、实际已一致"）会诱导你删掉登记，等于正式抹掉差异。
3. 改完任一边后两边都跑 parity：`mvn -B -pl actor-pool -am -Dtest=ActorParityWithVirtualTest test`（或全量 `node scripts/run-mvn-quiet.mjs test`）。

**判据（可执行，别靠眼睛）**：parity 把池版包名归一化（`.pool.internal` → `.internal`、`.pool` → 空、`actor-pool/` → `actor/`）后逐文件双向比对，断言：① 两边文件集合一致（多出来的必须登记）；② 归一化后仍不同的文件集合等于登记清单；③ 归一化后逐字相同的文件数有下限（防止把大批文件都声明为"有意分叉"）。

**源码树文档**（第 4 条断言）：`actor-key-rules.md` 登记为有意不同（池版只保留线程池差异说明并指向 `actor-virtual` 正文）；`actor-stateful-design.md` 已归档到 `archive/module-docs/actor-virtual/actor-stateful-design.md`，源码树当前没有只在 `actor-virtual` 存在的 `.md`（`DOC_ONLY_IN_VIRTUAL` 为空）。

历史回迁与同步经过见 `archive/module-docs/actor-virtual/actor-runtime-history.md` §七。

## 四、用例：227 条，两个 surefire execution（2026-12-25 复核）

运行：`mvn -B -pl actor-pool test`（或 `node scripts/run-mvn-quiet.mjs -pl actor-pool -am test`）。

- `default-test`：212 条（观测面保持生产默认关；含 `ActorLaneRegistryTest` 12 条与 parity 5 条）
- `observation-enabled-test`：15 条（`TypePermitReporterTest`，带 `-Dcom.zyd.game.actor.pool.observe=true`）

**为什么必须分两个 JVM**：与 `actor-virtual` 完全相同（见其文档 §六·一）—— `ActorObservation.ENABLED` 是 `static final`，同一 JVM 改属性无效；两类用例看到整类失败先查是否被合到一个 JVM。

**本模块独有的三条守卫**：

- `ActorParityWithVirtualTest`（3 条）：与 `actor-virtual` 的差异清单与文件集合守卫（见 §三）；
- `ActorPublicApiSurfaceTest`（4 条）：公开面冻结、`module-info` 只导出 `com.zyd.game.actor.pool`、导出包公开成员不得出现 `internal` 类型；
- `internal/ActorThreadPoolExecutionTest`（5 条）：池大小封顶窗口、CallerRunsPolicy 下不饿死其它 actor、`sharedWorkerPoolSize` / `sharedWorkerQueueCapacity` 的校验。

**测试侧桥**：`ActorEntryTestAccess` / `ActorRuntimeConfigTestAccess` / `Throws`（各一份）；本模块的 `ActorRuntimeConfigTestAccess` 多两个方法（`validateSharedWorkerPoolSize` / `validateSharedWorkerQueueCapacity`）。

**全量构建假红**：全量构建 CPU 被打满时，等待类断言（如 `ActorStatefulTest` / `ActorShutdownPassivationTest`）可能超时假红。判据：单跑是否为绿；做法：先单跑确认再重跑全量，**不要**调大 `await(30s)` 或放宽等待。详见历史文档 §七。

## 五、配置：`actor-pool/actor_runtime.xml` 本模块自带默认值，消费方可覆盖

与 `actor-virtual` 同一个设计：配置放在 `src/main/resources/actor-pool/actor_runtime.xml`（随模块发布），消费方放同名文件即可覆盖；「哪份生效」由启动日志给出（一份 INFO `config source: <url>`，多份 WARN 并列出全部副本，第一份生效）。默认值里**不写** `Type`。

比虚拟线程版多两个键（都在 `<Common>` 下）：

- `sharedWorkerPoolSize`：共享工作线程池大小，**也是窗口的封顶值**；
- `sharedWorkerQueueCapacity`：工作池的有界队列容量（满了走 CallerRunsPolicy）。

下游新增自定义 lane 的三件套（`ActorLane.define` + 配置补 `<Lane>` + 类型构造器传常量）与静态初始化重入坑，与虚拟线程版完全相同，见 `actor-virtual/copilot-instructions.md` §三·二。

### 五·一、**未知节点 / 未知属性一律启动期失败**

`ActorRuntimeConfigParser.validateStructure` 在读取节点前运行，抛出的异常带最接近的合法名（同虚拟线程版）；`xmlns` / `xmlns:*` 豁免；`<Type>` 无对应已登记类型同样启动失败。

**为什么池版比虚拟线程版更需要这条守卫**：

| 拼错的键 | `actor-virtual` 的后果 | `actor-pool` 的后果 |
|---|---|---|
| `windowFactor` | 窗口来源缺失或拼错 → 启动失败（响亮） | 被 `sharedWorkerPoolSize` 封顶差异吸收 → 容易静默按更小窗口跑 |
| `sharedWorkerPoolSize` | 无此键 | 回退默认 512 → 窗口被 512 封顶，不报错、不 WARN |
| `sharedWorkerQueueCapacity` | 无此键 | 回退默认 → 反压行为与预期不同 |

选择"启动失败"而非 WARN：WARN 会被忽略，而带着"以为配了其实没生效"的配置启动排查成本更高。守卫 `ActorRuntimeConfigUnknownKeyTest` 与虚拟线程版逐条对应，并多出池版独有两键；两边的属性白名单表**各自冻结、不共享**。

## 六、与 engine 的关系

`engine` **只依赖 `actor-virtual`**。本模块目前**没有生产消费方**：它是被保留下来的第二实现，供"需要固定平台线程数"的场景切换。要接进来时：

1. 消费方 pom 加 `com.zyd.game:actor-pool`；
2. 业务侧把 `import com.zyd.game.actor.*` 换成 `com.zyd.game.actor.pool.*`（两套 API 同名不同型，不能混用）；
3. 日志配置加 `com.zyd.game.actor.pool.default` 一条（漏了会让本模块日志静默落到 root）。

## 七、构建

- 目标 JDK 25（与 `actor-virtual` 相同）；本机默认 `JAVA_HOME` 可能指向 JDK 11，推荐 `node scripts/run-mvn-quiet.mjs ...` 或显式设置 `JAVA_HOME`。
- 在聚合构建里（紧跟 `actor-virtual` 之后），`cd game-platform && mvn -B install` 会一起构建。
- 编译期只依赖 `slf4j-api` + `java.xml`；**不要**给它加任何自有模块依赖。
