# engine 文档：架构、请求链路与包结构

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§一、§二十·八 …）保持不变，便于原文里的交叉引用继续有效。
> **定位（2026-12-29 重组，LLM 先读）**：本文件是入口（§二 actor 独立模块、§三 请求链路、§四 启停顺序 + 目录）；包结构与契约层拆到 `engine/docs/architecture/`，小节号沿用原文。
>
> | 章节 | 文档 | 内容 |
> |---|---|---|
> | §二–§四 | 本文件 | actor 运行时独立模块、请求处理链路、启动/关闭顺序 |
> | §十三 | `engine/docs/architecture/packages.md` | 包结构：按功能分层（含契约层拆到 `engine-api`） |
> | §十五、§二十一 | `engine/docs/architecture/contracts.md` | `engine-api` 契约层、扩展监听器签名与"已验证"防线 |


## 二、actor 运行时**已抽成独立模块** `com.zyd.game:actor-virtual`（本模块不再有 actor 源码）

**现状（2026-10-06 改造）**：engine **不再内嵌** actor 源码，改为依赖独立模块
`com.zyd.game:actor-virtual:1.0.0`（源码在 `game-platform/actor-virtual`，包名 `com.zyd.game.actor`）。
engine 侧只剩两个引用点：`session/SessionRequestLane`（继承 `ActorTypeEntry`）与
`session/SessionRequestLaneCommand`（调 `ActorRuntimeControl.shutdownGracefully()`）。

**为什么必须抽出去**：它原本是本模块里的一份源码副本，并且**反过来 import 了本模块的
`EngineLogger`** —— 底层包依赖上层，这个包就永远无法被别的项目复用。
抽出后 actor 只依赖 slf4j；它自己的日志出口是 `com.zyd.game.actor.ActorLog`。

**日志名变了（改日志配置时注意）**：actor 的日志器名从
`com.zyd.game.engine.default` 变成 **`com.zyd.game.actor.default`**。
日志配置按**日志器名**匹配，应用的配置必须覆盖 `com.zyd.game.actor`，
否则 actor 的日志会**静默落到 root 的默认级别**上（配置文件里看起来一切正常）。

**`actor/actor_runtime.xml` 由 engine 覆盖默认配置**（路径 `src/main/resources/actor/actor_runtime.xml`）：
2026-12-10 起 `actor-virtual` 自带一份默认配置，engine 这份通过排在 classpath 前面覆盖它；
启动日志会打印实际生效的 URL，并在发现多份副本时打 WARN 列出全部路径。
结构为 `<Common>`（可选）+ **每个已登记 lane 一个** `<Lane>`（`window` / `windowFactor` 二选一）+ 可选 `<Type name cap>`，
缺已登记 lane 或出现未知节点/属性均在启动期直接抛异常。

**actor 侧的全部约定**（日志出口、配置归属、为什么 50 个类只放一个包、
公开 API 冻结用例、它自己的用例清单）见 **`game-platform/actor-virtual/copilot-instructions.md`** ——
只写一处，本文件不重复。

**改动 actor 时**：`cd game-platform/actor-virtual && mvn -s <settings> install`，然后**重新装 engine**
（engine 依赖的是本地仓库里的 actor jar，不重装就还在用旧版）。
这条踩过一次：改了 actor 却只重建 engine，用例跑的是旧 actor。

## 三、请求处理链路：哪些走 actor，哪些不走

| 处理器 | 执行位置 | 理由 |
|---|---|---|
| `CmdPbWithSeqMessageHandler` / `CmdPbWithoutSeqMessageHandler` | `SessionRequestLane`（actor，按 sessionIdKey 串行） | 业务消息，需要同会话串行 |
| `AdminMessageHandler` | `SessionRequestLane`（同上） | 会写会话状态（`setValidated()`）、会关会话，必须与同会话业务消息串行 |
| `PingPongMessageHandler` | Netty IO 线程（同步） | 心跳：无共享状态可竞争，投递只增加入队+调度开销、还会让 RTT 抖动 |

`AdminMessageHandler` 现在继承 `MessageAsynHandler`，而 `MessageAsynHandler.handleRequest` 是 `final`，
所以**结构上无法绕过 lane 自行处理**（这条不变量已用反射断言验证过）。
历史：它曾经把命令投到自己的专用单线程，与同会话业务消息可并发；
该线程、`ConfigConst.ADMIN_REQUEST_HANDLE_THREAD_SHUTDOWN_AWATI_TIMEOUT_MS`
以及 `ThreadUsageTracker` 里的对应记录都已删除。

`SessionRequestLane` 是**无状态** `ActorTypeEntry`（`actorFactoryOf` 返回 null，回收零开销），
不是 `StatefulActorTypeEntry` —— 分片只提供"串行上下文"，没有 per-session 状态要持久化。

**2026-12-10 改造后**：`SessionRequestLane` 声明在 `ActorLane.NORMAL` 上、**不设类型级 cap**，
直接共享 `NORMAL` lane 的窗口（`windowFactor=32`，12 核下为 384）；旧的 `MODULE_PERMIT_FROM_CONFIG`、
`Common.moduleMaxConcurrentTasks` 与 `ModulePermitGate` 均已移除（改为 `TypePermitGate`，
只有显式声明 `<Type name cap>` 的热点类型才受类型级限流）。下文保留的 2026-10-12 实测数据与
「额度低于稳态并发会台阶式塌方」结论仍适用于任何配置了 `<Type cap>` 的热点类型。

**调参判据（不要猜数字）**：用 VM 选项 `-Dcom.zyd.game.actor.observe=true` 打开观测
（**放 VM 选项，不是程序实参**），框架每 60 秒打一行各模块额度使用情况，看 `denied`：
持续 `>0` 就加大；恒为 0 且 `peak` 低说明有富余；恒为 0 且用量贴顶先确认吞吐是否已到平台期。
`peak=0` 是"本周期未观察到额度获取"，属于数据不足，**不能**读成"额度配大了"。
也可直接读 `ActorRuntimeMonitor.typePermitSnapshot()`。
**注意观测默认关**：关着时 `denied`/`peak` **恒为 0**，而"没采集"与"没发生"读数一样 ——
读这两个数之前先确认观测是打开的（自有基准已在 `main` 里自己打开）。

**窗口与额度的预算校验**：同一档位 `Σ(模块额度) <= 窗口`，违反时**模块登记期直接抛异常**
（不静默降级）。窗口 = `核数 × max(windowFactor, 32)`（32 是代码里的每核下界）。
**当前 `windowFactor=384`、额度 `256`**（原为 64 / 48）：额度抬到 256 之后窗口必须 ≥ 256，
而 1 核机器上窗口 = `1 × windowFactor`，所以 `windowFactor` 也得跟着抬 ——
这正是把它一起从 64 改成 384 的原因。**只抬额度不抬窗口时，1~3 核机器窗口只有 64/128/192 < 256，
启动即失败**（报 `module permit exceeds runtime window`）。
取 384 而不是 256 是为了留 128 的余量，避免"Σ 恰好等于窗口"时下一个模块一登记就失败
（改动前的比例也是 4:3：额度 48 / 窗口 64）。

**实测：额度低于稳态并发时不是"平台期"，而是台阶式塌方（2026-10-12）**。
lane 负载（每条请求都过泳道，见 `game-platform/windowbench/copilot-instructions.md` §十一·一）实测：

| conns | 吞吐中位（往返/秒） | `denied`（累计） | p50 |
|---|---|---|---|
| 48（= 原额度 48） | 158 508 | 0 | 271~287us |
| 64（> 原额度） | 37 331（**−76%**） | 30s 内 +2.3 万 | 1151us |
| 96 | 33 910 | 每 30s +2 万 | 1215us |

把额度临时改成 **256** 后，同一档位 64 → **174 606**、96 → **164 184**，`denied` 归零
（1:1 敏感性验证：只改这一个值，症状出现/消失）。
**改完之后（配置已落盘、无影子文件）复跑同一档位**：64 → **159 330**、96 → **162 654**，
`denied` 归零、0 失败，日志里额度显示 `256(default(Common))`
（留底 `game-platform/windowbench/results/2026-10-13_091527-own-engine-lane/`）。
所以"额度 48"是那道坎，不是 CPU 到顶。

原因在 `ModulePermitGate.tryAcquire()`：它是**非阻塞**的，失败方的契约是"回队尾轮转"
（见该类的 `@return` 说明）。于是超额请求变成**反复重投**，代价远大于"排队等一个许可"。
**判据：额度必须 ≥ 稳态并发（数量级上就是"同时在飞的请求数"，基准里≈连接数），
否则吞吐会以台阶方式掉下去，而不是平缓饱和。**

**为什么 48 从来不是"经验证的额度"**：它来自旧配置的
`<RequestHandleWorkersNum>48</RequestHandleWorkersNum>` —— 那是旧 `MultiWorkers` 的**线程数**，
旧实现里超额请求在 worker 队列里**排队**。换成信号量后"额度"这个数字沿用，
但背压机制从"排队"变成了"重投"，所以两个 48 不是同一个东西。
**推论（比这个数字更值钱）**：把"并发上限"从一个机制搬到另一个机制时，
**不能只搬数字** —— 要连着"超额时会发生什么"一起搬。

**这条不变量的守卫**：`ActorRuntimeBudgetTest`（1 条，2026-10-12 新增）读发布配置，
按 1 核与 2 核各算一次窗口并断言 `额度 ≤ 窗口`、`Σ(额度) ≤ 窗口`。
为什么必须有它：**这个错误在 12 核开发机上永远不报**（窗口 12 × 384 很大），
只有小核数机器启动才炸。**1:1 敏感性验证**：把 `windowFactor` 单独还原成 64（额度仍 256）
→ 该用例失败；把注释里加一个 `--` → `XmlWellFormednessTest` 失败、该用例也因解析失败而 error。

## 四、启动/关闭顺序（改动这块前先读）

**顺序的唯一来源是 `LifecycleStage`**（`com.zyd.game.engine.core.LifecycleStage`）：
每个命令用 `Command.stage()` 声明阶段，`ListCommand` 按枚举顺序排序执行、**严格逆序**回滚。
装配代码里 `addCommand` 的书写位置**不影响**行为（这一点有 7 条用例守着，见 §七）。

当前顺序：`LOGGING → PRESENTATION → CONFIG → GUARD → OBSERVER → EXTENSION → REQUEST_LANE → HANDLER → TRANSPORT → OBSERVABILITY`

所以关闭顺序（逆序）是：
`ThreadUsageTracker → transportManager → messageHandlerFactory → SessionRequestLaneCommand → extensionManager → ...`

即"**先停收（传输层）→ 再排空（actor）→ 最后关下游（扩展/DB/RMI）**"。
顺序反了会有两种坏结果：排空时下游已关（消息体访问 DB 直接失败），
或下游关闭时 actor 仍在跑（关服 passivation 写不进去）。

**代价（必须知道）**：`SessionRequestLaneCommand` 执行后 actor runtime 进入**不可逆**关闭态，
后续组件（如 `extensionManager`）的 `_rollbackOnce` 里**不能再向 actor 提交**，提交会失败。
若某个扩展需要在自身 rollback 里通过 actor 落库，必须把它挪到本命令之前关闭。

**新增命令时**：`Command.stage()` 是抽象的，直接继承 `Command` 会被编译期逼着声明阶段。
**但继承 `ListCommand` 的命令要小心** —— `ListCommand.stage()` 有默认实现（`COMPOSITE`，
意思是"我是一条链、自身不占阶段"），子类忘了覆盖也能编译通过，后果是它排到所有阶段之后启动
（现象：传输层在所有东西都起来之后才监听，而链上其它命令顺序看起来完全正常）。
`CommandStageDeclarationTest` 就是守这个的（源码扫描 + 反射双重验证）。

**一个实例只能启动一次**：`GameServerEngine` 的命令链在**构造期**装配一次，
且 `StartAttemptGate` 保证第二次 `start()` 抛 `IllegalStateException`。
这不是保守 —— 改之前第二次 `start()` 是**静默半启动**：新建的 `EngineLogger`/`StartupBanner` 会重新跑，
而长期持有的组件（配置/扩展/传输层）被 `Command` 的 CAS 拦住，`isRunning` 却照样置 true，
结果是"日志显示启动成功，但没有端口在监听"。要看实际顺序可调 `GameServerEngine.resolvedLifecycleOrder()`。

另外：`ActorRuntimeControl.shutdownGracefully()` 关闭的是**进程级**所有档位 runtime（含 `SWORN`），
不只是 engine 自己的模块 —— 因为 `GameServerEngine` 就是服务器本体的生命周期。方法是幂等的。
