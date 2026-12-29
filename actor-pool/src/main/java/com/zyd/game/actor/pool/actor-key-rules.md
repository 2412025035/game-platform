# Actor 模块规则（线程池版 `actor-pool`）—— 差异说明

> **规则正文（唯一出处）**：`actor-virtual/src/main/java/com/zyd/game/actor/actor-key-rules.md`。
> 本页只列 `actor-pool` 相对正文的差异；未列出的结构化 key、lane/类型 cap、邮箱、回收、观测、
> 有状态 actor 等规则全部以正文为准。
> 2026-12-10 的执行资源模型变更（`<Common>` / `<Lane>` / `<Type>`，`ActorLane`：
> `CRITICAL` / `NORMAL` / `BEST_EFFORT`）同样适用于本包；本包配置文件路径为
> `actor-pool/actor_runtime.xml`，其余节点与正文一致。
>
> 本文与 `com.zyd.game.actor.pool` 同目录；有状态设计历史记录见
> `archive/module-docs/actor-virtual/actor-stateful-design.md`（只读归档，本包不复制）。

**本包是 `com.zyd.game.actor`（虚拟线程版）的线程池版**：规则、策略、回收、观测、
有状态 actor 全部与正文一致，唯一差异是 mailbox 的执行载体（共享平台线程池 vs 虚拟线程）。
由此产生三条本包独有的规则，读正文前先读这三条：

1. **窗口被池大小封顶**：`实际窗口 = min(核数 × windowFactor, Common.sharedWorkerPoolSize)`，
   被封顶时打 WARN。要真正放大并发必须同时抬高 `sharedWorkerPoolSize`。
2. **工作池有界 + `CallerRunsPolicy`**：池与队列都满时由该 runtime 的 dispatcher 线程执行 mailbox，
   所以 `ActorRuntime#runMailbox` 里有"我在 dispatcher 线程上就只跑一个时间片"的保护 ——
   去掉它，单个热点 actor 会饿死 ready 队列里的其它 actor。
3. **控制面定时池 2 个线程**：watchdog + 周期扫描 + 事件触发的立即扫描共用它。
   减到 1 会让立即扫描排队，表现是"事件通道配了却没提前扫"。

## 1. 配置与观测差异

- **共享工作线程池（本包独有，两个参数都在 `Common` 上）**：
    - `sharedWorkerPoolSize`：全进程共享的平台线程数。**它就是本包的并发总量上限**，
      也是窗口的封顶值（`ActorRuntimeFactory#capToWorkerPool`）。
      每个正在执行的 mailbox 占住一个线程，所以窗口配得比它大不会带来更多并发，
      只会把 mailbox 堆在池队列里（延迟涨、窗口语义失真）。
    - `sharedWorkerQueueCapacity`：池的有界队列容量。池与队列都满时由
      `CallerRunsPolicy` 交给提交方（该 runtime 的 dispatcher）执行 —— 这是有意的
      （丢任务比排队更糟），代价是 dispatcher 会短暂停止调度其它 actor，所以不要配得过小。
    - 池是**所有 lane 共享**的：严格的关系是 `Σ(各 lane 窗口) <= sharedWorkerPoolSize`。
      启动日志里每个 lane 都会打一行 `window resolved`（含 `workerPoolSize`）。
- **lane 窗口**：`window` 与 `windowFactor` 仍恰好二选一（同时写或都不写在解析期直接失败）；
  **两条路径在本包里都会被 `Common.sharedWorkerPoolSize` 封顶**（被封顶时打 WARN）。
  窗口推导的唯一入口仍是 `ActorRuntimeFactory#resolveWindow(laneConfig, cores)`。
- **窗口放大后的上限**：`ActorPermitExpansionPolicy` 的扩容上限取策略 `maxPermits` 与
  `lane 配置窗口 × 4` 的较小者，并且**同时受 `sharedWorkerPoolSize` 封顶**。
- **观测开关**：本包用 `-Dcom.zyd.game.actor.pool.observe=true`（对应正文/虚拟线程版的
  `com.zyd.game.actor.observe`）；上报周期键也带 `.pool.` 前缀：
  `com.zyd.game.actor.pool.modulePermitReportMillis`。
- **窗口该配多大要实测**：本包用观测面的 `peak` / `denied` 判据。三条经验规则通用：
    1) 吞吐仍随窗口线性上升 = 还没到平台，窗口不够（先抬 `sharedWorkerPoolSize` 再重测）；
    2) 吞吐到平台且 CPU 不高 = 瓶颈在下游容量或类型 cap；
    3) `peakInFlight < 窗口` = 被"同时活跃 actor 数"限制，窗口配多大都用不上。
- **工具**：本仓库没有虚拟线程版的历史 `ActorWindowBench` / `actor-window-tune.ps1`；
  本包调窗口/额度直接用 `Common.sharedWorkerPoolSize` + `windowFactor` 和观测面。

## 2. 运行语义差异

- **慢消息告警**：正文"中断虚拟线程会打断业务写操作"在本包对应"中断执行线程"。
- **调度失败（执行器不可用时）**：本包除了归还并发许可 + 复位调度标记并捕获 `Throwable` 外，
  还要覆盖"提交到工作线程池失败（或 `CallerRunsPolicy` 回退时任务自身抛 `Error`）"；
  漏掉会留下"许可永久泄漏 + 邮箱 running 永远为 true"的持久损伤。
- **`synchronized` 与 pin**：正文提到 JDK 21~23 阻塞虚拟线程会 pin 住 carrier；
  **本包（线程池版）没有 pin 问题**（平台线程阻塞就是阻塞），已经改成显式锁的代码照旧保留
  （语义等价、可读性不差，没有回退理由）。
- **实测数字**：正文里的实测数字全部来自虚拟线程版（12 核等）。它们的**含义**在本包里不变，
  但**取值**受 `sharedWorkerPoolSize` 约束 —— 引用前先确认池大小够。
  正文说"窗口不是虚拟线程总数上限 / 阻塞让出 carrier"等针对虚拟线程的解释不适用于本包：
  本包每个正在执行的 mailbox 占住一个平台线程，窗口上限由池大小决定。
- **包结构/API**：对外 API（`ActorTypeEntry` / `StatefulActorTypeEntry` / `ManagedActor` 等）
  与正文 §0 一致；`com.zyd.game.actor.pool.internal` 同样在 JPMS 下不导出。
  具体类以本包源码为准。
