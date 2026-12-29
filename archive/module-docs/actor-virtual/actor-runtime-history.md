# Actor 运行时指令文档历史材料（actor-virtual / actor-pool）

> **历史归档（2026-12-29）**：本文收录原 `actor-virtual/copilot-instructions.md` 与 `actor-pool/copilot-instructions.md` 中带日期的实测过程、吞吐/容量基准、拆分复核、旧版事故经过与同步历史；2026-12-29 迁出以保持现行指令文档精简。
> **只读参考，不作现行口径或施工依据**。现行规则见 `actor-virtual/copilot-instructions.md`、`actor-virtual/src/main/java/com/zyd/game/actor/actor-key-rules.md` 与 `actor-pool/copilot-instructions.md`；有状态 Actor 设计与实测见 `archive/module-docs/actor-virtual/actor-stateful-design.md`。
> 以下章节保留原编号与原文，部分旧名称/旧节点属于历史描述。

## 一、命名与目录改名背景（原 actor-virtual 文件头，2026-10-21）

> **2026-10-21 改名**：模块目录 `game-platform/actor` → `game-platform/actor-virtual`，
> artifact `com.zyd.game:actor` → `com.zyd.game:actor-virtual`。
> **包名与模块名没变**（仍是 `com.zyd.game.actor` / `module com.zyd.game.actor`），
> 所以消费方的 `import` 与 `requires` 都不受影响，只有 pom 里的 artifactId 变了。
> 改名是为了和同级的线程池版 **`game-platform/actor-pool`**（包 `com.zyd.game.actor.pool`）对称：
> 两个都是长期维护的实现，用"actor + 后缀"而不是"actor = 默认、另一个是变体"。
> 两者**互不依赖、也不可互换**，详见 `game-platform/actor-pool/copilot-instructions.md`。

---

## 二、包结构拆分的历史依据与实测（原 actor-virtual §四·一～§四·八）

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


---

## 三、用例迁移背景（原 actor-virtual §六 开头）

**为什么变成 144**：2026-10-21 删掉 `server/上游基础框架工程` 的 `misc.actor` 包、上游工程 改为依赖本模块，
它下面 25 个用例类（**123 条**）随之迁到这里。迁移不是"拷文件"，见下面三节。

---

## 四、测试写法与事故经过（原 actor-virtual §六·四、§六·五）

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


---

## 五、engine 落位与容量测算（原 actor-virtual §七·一）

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


---

## 六、javadoc 校验口径与存量细节（原 actor-virtual §八）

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


---

## 七、actor-pool 同步历史与细节片段（原 actor-pool §三·一、§三·二、§四·一、§五·一）

### 同步历史（原 §三·一）

### 三·一、反方向（pool → virtual）的 4 项已回迁（2026-10-21 起，2026-11-13 补第 4 项）

这 4 项都**与执行载体无关**，是"池版先踩到、但两边都成立"的写法，因此回迁给 `actor-virtual`：

| 项 | 池版原写法 | 为什么两边都该这样 |
|---|---|---|
| `ActorPassivationSemanticsTest` | 先 `waitUntil(destroyCalls >= iterations)` 再断言"恰好一次"，并留 200ms 观察期 | `onDestroy` 是投递到执行器**异步**执行的，虚拟线程同样异步 —— 原来"派发返回后立刻断言"是构造上的竞态（V1 实测 8 次运行 0 次失败，只是概率低）。等待 + 观察期反而**加强**了"多调用一次"的检出 |
| `ActorManagerRoutingTest` | 走 `ActorRuntimeFactory.resolveWindow`（生产 javadoc 声明的唯一入口） | 原写法自己拼 `resolveMaxConcurrentTasks`，只拿得到 `Common` 级倍数；一旦某 lane 配了自己的 `windowFactor`，用例算出的窗口就和实际不一致 |
| `ActorTypeRebindGuardTest` | `discarded += …` + 以 `orphanMailboxCount() > 0` 为循环条件 | 原写法以"本次返回 0"为条件、且丢掉部分成功的计数；新写法与 API 契约（"未成功的稍后可再调一次"）一致，并把根因（shutdownModule 的 20ms 补投落在 passivation 退避边界上）写进注释 |
| `ActorScheduleFailureTest`（2026-11-13） | 读并发许可前先 `assertPermitsReturnedTo(4)`（`waitUntil` 轮询到 4，20 秒上限） | `permits.release()` 在 `runMailbox` 的 `finally` 里，**消息执行完、future 已完成之后**才跑 —— 所以"future 已完成"不等于"许可已还"，立刻读会读到少一个的中间态。实测：全聚合满载构建里 `expected:<4> but was:<3>`，而单独跑该用例 4/4 全绿。等待不削弱断言：真泄漏永远回不到 4，20 秒后照样失败并打印当时的实际值（敏感性验证：把目标改成 3 → 20.21 秒后失败） |

**判据**：差异是否由"执行载体"引起。是 → 留在 `TEST_DIFFERENCES`（例如 `ActorRuntimeWindowSizingTest` 的封顶用例、
`ActorRuntimeConfigTestAccess` 的两个池专属校验）；不是 → 两边必须逐字相同，`ActorParityWithVirtualTest` 会强制这一点。
**主源码没有可同步的项** —— 逐文件比对后，5 个差异文件全是执行载体差异，其余 42 个已经逐字相同。

---

### 不要整份覆盖副本（原 §三·二）

### 三·二、**不要整份覆盖本模块的副本**（2026-10-26 实测踩到，差点把有意差异抹掉）

**触发**：把 `actor-virtual` 的改动同步过来时，图省事用"读 virtual 全文 → 只换包名 → 写回 pool"整份覆盖。

**后果**：`ActorTypeEntry.java` 在本模块**本来就有一处已登记的有意差异** ——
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

---

### 全量构建假红（原 §四·一）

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

---

### 未知节点/属性守卫细节（原 §五·一）

### 五·一、**未知节点 / 未知属性一律启动期失败**（2026-11-10，2026-12-10 随 lane 配置更新）

**触发条件**：消费方的 `actor-pool/actor_runtime.xml` 里写了引擎不认识的键 —— 拼错一个字母
（`sharedWorkerPoolSise`）、把 `<Lane>` 键写到 `<Common>` 上、节点名拼错（`<Commom>`）、或写了两个 `<Common>`。

**以前的行为**：DOM 的 `getAttribute` 对不存在的键返回**空串**，解析器把它读成"没配"并回退默认值 ——
**启动成功、日志干净、行为与"故意不配"完全一样**。

**为什么池版比虚拟线程版更需要这条守卫**（这是两边**不能照抄**的地方）：

| 拼错的键 | `actor-virtual` 的后果 | `actor-pool` 的后果 |
|---|---|---|
| `windowFactor` | 窗口来源缺失或拼错 → **启动失败**（响亮） | 窗口 = `min(核数 × windowFactor, sharedWorkerPoolSize)`，被**封顶键吸收差异** → 容易静默按更小的窗口跑 |
| `sharedWorkerPoolSize` | 无此键 | 回退默认 512 → 窗口被 512 封顶，**不报错、不 WARN**（因为"没超过池大小"）→ 吞吐被静默限制住 |
| `sharedWorkerQueueCapacity` | 无此键 | 回退默认 → 反压行为与预期不同 |

一句话：虚拟线程版拼错常常**自己就炸**；池版多一个封顶键，会把差异吸收成"能跑但更慢" ——
而这正是仓库文档反复强调的最难查的那类故障（不报错，只是慢）。

**现在的行为**：`ActorRuntimeConfigParser.validateStructure` 在读取节点**之前**跑，
抛出的异常带最接近的合法名，例如
`Unknown attribute windowFctor on <Lane>, known=[...] (did you mean windowFactor?)`。
`xmlns` / `xmlns:*` 被豁免（文档元数据，不是配置项）。

**为什么用"启动失败"而不是"WARN"**：WARN 会被忽略，守卫就退化成一条没人看的日志。
这与本模块既有约定一致 —— 带着"以为配了其实没生效"的配置启动，排查成本远高于启动失败。
唯一的例外仍是 `lifecycle` 写了不认识的枚举名（回退 + WARN）：
那至少还有一条痕迹，而属性名写错连痕迹都没有。
另外，`<Type name cap>` 若没有对应已登记类型，同样在启动校验（`ActorRuntimeControl.requireConfiguredTypesRegistered`）
**直接失败**（2026-12-10 起不再只靠登记期 near-miss WARN，旧 `TypePermitNearMissWarnTest` 已删除）。

**守卫**：`ActorRuntimeConfigUnknownKeyTest`（**13 条**）：与虚拟线程版的 **11 条逐条对应**
（覆盖属性拼错、lane 属性拼错、无接近名时不猜、节点拼错、重复节点、根节点属性、
`xmlns` 豁免、`<Common>` 上写 lane 键、多 `<Type>` 合法、白名单冻结、报错文本确定性），
**多 2 条**池版独有键的拼错（`sharedWorkerPoolSize` / `sharedWorkerQueueCapacity`）。
白名单冻结表含那 2 个键。
敏感性验证：注释掉 `validateStructure(root)` → 13 条里 **10 条红**（1:1）；
把 `sortedNames` 改成不排序 → `errorMessageIsDeterministic` 单独红（1:1）。

**报错文本必须确定**：白名单用 `Set.of(...)`，它的迭代顺序**每个 JVM 启动都不同**，
直接用 `Set.toString()` 会让同一条错误在两次启动里打出两段不同文本（对着日志 diff 会以为配置变了）。
所以 `known=[...]` 与 `did you mean X` 都走 `sortedNames()`；平局按"更短优先、其次字典序"挑。

**失效条件**：消费方若确实需要"允许未知键"（例如同一份文件被两个版本的框架共用），
那就该显式加一个开关并在文档里写明代价，**不要**把守卫改成静默 WARN。

