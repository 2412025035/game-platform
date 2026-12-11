# Actor 模块规则（Key / 并发 / 模式约定）—— 线程池版（`actor-pool`）

> **2026-12-10 已变更**：执行资源维度改为 lane（`ActorLane`：`CRITICAL` / `NORMAL` / `BEST_EFFORT`）；
> `module` → `actorType`、`type` → `variant`（编码仍是三段 `actorType:variant:id`）；
> `ModuleActorEntry` → `ActorTypeEntry`；permit 从类型上移到 lane，只有显式声明 `cap` 的热点类型才有
> `TypePermitGate`；新增 `ActorScope` / `closeScope`。本文下文仍出现旧名字的段落属于历史描述，
> 以本节与 `game-platform/docs/actor-lane-and-scope-refactor-2026-12-09.md` 为准。
>
> 本文与 `com.zyd.game.actor.pool` 同目录，说明该模块的对外约定：
> 结构化 key、runtime 档位与路由、并发窗口与模块额度、并发控制手段、消息提交与执行边界、回收策略。
>
> **本包是 `com.zyd.game.actor`（虚拟线程版）的线程池版**：规则、策略、回收、观测、
> 有状态 actor 全部与那边一致，唯一差异是 mailbox 的执行载体（共享平台线程池 vs 虚拟线程）。
> 由此产生三条本包独有的规则，读下文前先读这三条：
>
> 1. **窗口被池大小封顶**：`实际窗口 = min(核数 × max(windowFactor, minWindowFactor), Common.sharedWorkerPoolSize)`，
>    被封顶时打 WARN。要真正放大并发必须同时抬高 `sharedWorkerPoolSize`。
> 2. **工作池有界 + `CallerRunsPolicy`**：池与队列都满时由该 runtime 的 dispatcher 线程执行 mailbox，
>    所以 `ActorRuntime#runMailbox` 里有"我在 dispatcher 线程上就只跑一个时间片"的保护 ——
>    去掉它，单个热点 actor 会饿死 ready 队列里的其它 actor。
> 3. **控制面定时池 2 个线程**：watchdog + 周期扫描 + 事件触发的立即扫描共用它。
>    减到 1 会让立即扫描排队，表现是"事件通道配了却没提前扫"。
>
> **本文里的实测数字全部来自虚拟线程版**（12 核等）。它们的**含义**在本包里不变，
> 但**取值**受 `sharedWorkerPoolSize` 约束 —— 引用前先确认池大小够。
> 有状态 actor 的设计说明 `actor-stateful-design.md` 仍在 `actor` 包目录下（不复制一份，避免两份漂移）。

## 0. 包结构（哪些是对外 API）

> 注释约定（全仓库通用，见 `.github/copilot-instructions.md`）：`.java` 注释里**不允许 Markdown**
> —— 加粗用 `<b>…</b>`、行内代码用 `{@code …}`、列表用 `<ul><li>` 或每行 `- `；
> 不要用 `**`、反引号、`#` 标题、`|` 表格、`---` 分隔线。Markdown 只允许出现在 `.md` 文件里。
> 原因：IDE 与评审界面不渲染 Markdown，标记只会变成噪声。

| 类别         | 类型                                                                                                                                                                                                     | 说明                                                       |
|------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------|
| **对外 API** | `ActorTypeEntry` / `StatefulActorTypeEntry` / `ManagedActor`                                                                                                                                       | 业务唯一需要接触的三个类型（类型入口模板 + 有状态 actor 基类）                     |
| 对外 API（只读） | `ActorRuntimeConfig` / `ActorLane` / `ActorScope` / `ActorLifecyclePolicy` / `ActorMailboxConfig`                                                                                                           | 入口类构造时会用到（声明 lane、归属域、覆写邮箱参数/生命周期策略）                            |
| 对外 API（观测） | `ActorRuntimeMonitor` / `ActorRuntimeStats`                                                                                                                                                             | 只读：定时采样运行态（邮箱数、队列深度、背压/调度/passivation 计数），不能改任何状态 |
| 工具脚本       | 无（`actor-window-tune.ps1` 与 `ActorWindowBench` 属于**虚拟线程版**，本包未提供）                                                                                                                                          | 本包调窗口/额度的旋钮是 `Common.sharedWorkerPoolSize` + `windowFactor`；先用观测面（`-Dcom.zyd.game.actor.pool.observe=true`）拿数据再改 |
| 容量测试工程   | 无（虚拟线程版的 `src/test/.../actor/ActorWindowBench` 不适用于本包：它的口径建立在"窗口不占平台线程"上）                                                                                                          | 本包要量窗口，直接用观测面的 `peak` / `denied` 判据（见下文"模块额度"） |
| **内部实现**   | `ActorRuntime` / `ActorMailbox` / `ActorManager` / `PendingItem`+实现 / `ActorRuntimeSettings` / `ActorRuntimeDefaults` / `ActorControlPlane` / `ActorRecycleTriggerPolicy` / `ActorRecycleTriggerState` | 包内可见（default），**改动不保证兼容**，业务不要直接引用                       |
| 业务动作       | `ModuleActorEntry#ensureRegistered()`（显式/重复登记，幂等）/ `#shutdownModule()`（卸载：注销 + 摘除邮箱）                                                                                                                   | 启动/下线路径显式调用，不依赖"谁先碰到入口类"；具体模块类常再包一层 `bootstrap()` 便于业务调用 |

职责划分（原来全部堆在 `ActorRuntime` 一个类里，现已拆分）：

```
ActorManager        按 actorId 的 actorType 路由到 lane 的 runtime；类型登记 + 类型级 cap
  └ ActorRuntime    跨 actor 调度：提交路径 / ready 队列 / 并发窗口 / dispatcher / 回收扫描 / 关闭
      └ ActorMailbox  单 actor 邮箱：本地有界队列 / 串行状态 / 背压 / passivation 状态
PendingItem(+4 实现)  队列元素多态（无状态任务/消息、有状态操作/查询）
ActorRuntimeSettings  不可变参数集（原 13 参构造方法的替代）
```

两处成对的钩子（改动前是"注释里的约定"，现在是代码里的边界）：

- 邮箱需要调度/摘除时回调运行时（`ActorRuntime#scheduleMailbox` / `ActorRuntime#tryRemoveMailbox`）；
- 运行时要读写邮箱的调度状态时走具名方法（`tryMarkEnqueued` / `markIdle` / `tryRemove` …），不直接碰字段。

- 业务代码不要直接拼接原始 actor id 字符串。
- 使用 `ActorKey` 或领域 key 工厂（例如 `SwornActorKey.team(...)`）。
- `ActorManager` 是唯一负责把 key 编码为 runtime 字符串 id 的入口。
- 如果编码格式调整，只修改 key 对象和 manager。
- `ActorKey` 提供 `actorType()/variant()/id()/encode()/decode()`：
    - `actorType/variant` 不允许包含分隔符 `:`，非法时 `of(...)` 直接抛 `IllegalArgumentException`
    - `variant` 是类型内的字符串数据分区（`feature` / `purpose` / 固定值 `main`），**不参与**路由、lane、cap 决策
    - `decode` 只接受严格的三段格式，保证与 `encode` 互逆
- 模型定位（与游戏界 Actor 模式的对应关系）：
    - 本模块采用的是**邮箱式 Actor**（mailbox / 串行消息泵），而不是 Erlang/Akka 那种完整 Actor 运行时：
      actor 无生命周期方法（没有 `preStart/postStop`）、消息不可在 actor 内部改变目标、系统消息（回收）按 actor 粒度处理
    - **串行范围 = 单个 actor 的消息体**：消息体执行期间该 actor 不会并发执行其它消息体，
      等价于"每个 actor 一把逻辑锁"，业务侧因此不再需要为单个 actor 的状态加锁
    - **状态放在哪里**：两种模式都支持 ——
      **无状态**：actor 自身不持有状态对象，状态由业务侧按 actorId 管理（例如缓存/DB），框架只保证"同一 actorId
      的访问被串行化"；
      **有状态（推荐）**：业务继承 `ManagedActor`，状态就是它的字段，由框架托管生命周期（见下）
    - **停机 = 区域事件**：关闭 runtime 属于"区域级"生命周期事件（类比游戏服务器合服/地图关闭），
      语义见 `ActorShutdownDisposition` 与 `ActorManager#shutdown()`
    - **不提供的保证**（业务需自理）：消息持久化/重放、跨进程投递、投递顺序的因果一致性、
      消息体异常的副作用回滚
- 有状态 Actor（推荐用法）：
    - 业务继承 `ManagedActor`，**内部属性直接写成字段**；框架保证只有该 actor 自己的串行上下文
      （消息体、passivation 回调）能访问它们 → 改内部属性**不需要加锁**
    - 模块入口继承 `StatefulModuleActorEntry<A>`，构造传**类型令牌** `A.class`，实现 `createActor(ActorKey)`；
      提交用 `submitActor*` / `invokeActor*`，actor 实例由框架注入（编译期保证就是 `A`，业务侧无需强转）：
      `submitActor(key, team -> team.addMember(userId))`
    - **一个 module 只能有一个入口类、一种 actor 类型**（= 入口的 `A`）。这不是风格偏好：
      泛型在运行期被擦除，框架无法自行判断 `A`，只能靠这条契约保证注入实例的类型。现已**强制校验**：
        - 登记时记下入口类 `getClass()`，同名 module 被**另一个入口类**登记会直接抛 `IllegalStateException`
          （同一入口类重复登记是允许的，语义相同）；
        - 入口的 `createActor` 第一行应调用 `requireActorType(actorKey, TYPE_X)` 自检 key 的 type 段，
          避免"带错身份的 key 继续往下跑"；
        - 因此**不要再**把 `A` 填成 `ManagedActor` 再到处 `(具体类型) actor` 强转，
          也不要在一个 module 里按 `type` 分派多种 actor（要多种就拆多个 module）；
        - 入口必须是**具名类**（匿名类/lambda 每次实例化都是不同的 Class，会被判成冲突）。
    - 状态"可丢性"由业务重写钩子决定（框架不预设持久化策略）：
        - 什么都不重写 → 状态可丢（回收直接销毁，零业务代码执行）
        - 重写 `onDestroy` → 状态可丢，但要释放句柄/注销监听等不可复用资源
        - `onPassivate` 返回 `DESTROY` → 回收前先落库/快照，成功后销毁
        - `onPassivate` 返回 `RETRY_LATER` → 保留 actor，按退避（5s 起、上限 2min）重试，只告警不强制销毁
    - 生命周期：**首次处理消息时懒创建**（`onCreate` exactly-once，失败则该消息失败、下条消息重建）；
      回收时若已持有状态则先走 passivation，摘除后回调 `onDestroy`
    - 铁律（违反必然出并发 bug）：
        - **状态不得逃逸**：不要从 `invokeActor*` 返回 actor 自身或可变内部状态，要返回不可变快照/DTO
          （框架会检测并记录错误日志）；不要把 `this` 注册给外部监听器
        - **异步回调里禁止直接改内部属性**：`thenAccept(...)` 的 lambda 不在 actor 上下文，必须重新投递消息
        - 消息体内不要阻塞等待其他 actor 的结果
    - 实际接入案例（可直接参照）：
        - `业务服工程` 的 `UserSwornTeamActor`（内部属性 = 该玩家的待落库结义积分增量）
            + `SwornUserActorModule`（模块入口，`StatefulModuleActorEntry<UserSwornTeamActor>`）
            + `SwornTeamActorModule`（`StatefulModuleActorEntry<SwornTeamActor>`，队伍实体）
        - 该案例展示：`onCreate` 初始化、消息改内部属性、`onPassivate` 批量落库失败则
          `RETRY_LATER`（只抵扣本次已落库量）、`onDestroy` 收尾；并明确标注落库是
          **at-least-once**（累加型写操作重试可能重复累加）
    - **actor 的身份维度必须与"状态的归属"一致**：
        - 判定依据是**持久化主键 / 数据归属**，不是"业务上跟谁相关"
        - 反例：结义积分写的是 `c_usercounter`（主键 UserId），却把 actor 建成
          `sworn:team:<teamId>` —— 会把同队所有玩家的增量写入同一个 mailbox（热点 +
          串行范围远大于必要），粒度与落库粒度不匹配
        - 正解：`sworn:user:<userId>`，一个玩家一个 actor，与持久化维度对齐
        - 模块级约束见上文"一个 module 只能有一个入口类、一种 actor 类型"
- actor runtime 档位（`ActorRuntimeProfile`）：
    - `GLOBAL`：对应 `<Global .../>`
    - `SWORN`：对应 `<Sworn .../>`，热点模块使用独立 runtime，避免占满全局并发
    - 模块通过 `ModuleActorEntry` 构造函数声明档位：
      `super(module, ActorRuntimeProfile.SWORN, maxConcurrentTasks)`
    - `ActorManager` 按 actorId 的 module 前缀把提交路由到对应 runtime；**未登记的 module 提交时直接失败**
      （`IllegalStateException`，含 module 与 actorId），不再静默回退到全局档位 ——
      回退会让档位、模块许可、邮箱参数（含有状态 actor 工厂）一起退化成默认值，且很难定位
    - 模块登记由 `ModuleActorEntry` 构造完成；**启动路径应显式调用入口的 `bootstrap()`**
      （内部走 `ensureRegistered()`，幂等），不要依赖"谁先碰到入口类"这种隐式时机
    - runtime 实例按需创建，未使用的档位不会启动调度与回收线程
    - runtime 参数由不可变参数集 `ActorRuntimeSettings` 承载（**不再有 13 参构造方法**）：
      生产路径由 `ActorRuntimeFactory` 从配置装配，单测直接构造参数集
    - 回收触发策略的构造收敛到 `ActorRecycleTriggerPolicy.of(...)`（原先调用方要各自摊开 7 个阈值参数）
- 模块级并发许可：
    - 通过 `ActorManager#modulePermit(module, maxConcurrentTasks)` 获取，同一 module 在全进程共享
    - 额度必须 `>= 1`；传入 `0` 或负数直接抛 `IllegalArgumentException`，不做静默兜底
      （额度为 0 会让该模块所有消息永久阻塞，并持续占用 runtime 并发许可）
    - **额度按配置值原样生效，不再被窗口"收敛"**（2026-09-21 起）：唯一约束是同一档位
      `Σ(各模块额度) <= 窗口`，超了在注册期直接抛 `IllegalStateException` 并列出每个模块的额度；
      单模块上限就是窗口本身（允许占满，但占满就等于挤掉同档位其它模块）
    - 为什么不再收敛：收敛是"悄悄改掉你配的值"，出问题时报告里写的和实际生效的不是一个数；
      改成预算校验后，"配了 2000 实际只有 512"这类幽灵不可能再出现（要么生效，要么启动失败）
    - **额度本身是一道独立闸门，不能只提窗口不提它**：额度 = 8 时单模块吞吐被限制在
      `额度 / 单条等待时长`（10ms 往返 → 约 700 msg/s），此时把窗口配到 1024 也毫无提升
      （实测窗口 32 / 256 / 1024 三个值均为 ~700 msg/s）。因此 `Common.moduleMaxConcurrentTasks` 必须与窗口一起放大
    - 默认档位：窗口 = `核数 × max(windowFactor, 32)`；`Common.moduleMaxConcurrentTasks` 决定各模块额度，
      其和必须装进窗口
    - `ModuleActorEntry` 构造时先登记档位、再取许可
    - 同一 module 被不同额度重复注册时保留首次额度并打印告警，不再出现“后注册者静默覆盖”
    - **许可的粒度是"一整片"（一次 `runMailbox`），不是"单条消息"**：dispatcher 在取到窗口许可
      **之前**先非阻塞地拿模块许可；拿不到就登记到该模块的等待队列，由许可释放方唤醒（不再 park 1ms、
      也不回 ready 队列空转）。因此"等模块许可的邮箱不占窗口"，且不会连坐同 runtime 的其它模块。
    - 语义影响：同一模块的两个邮箱不再交替执行同一片里的不同消息；单 actor 的串行语义不受影响
      （跨 actor 本来就没有顺序保证）。回归用例 `ActorModulePermitIsolationTest`。
- 只保留一维：**关闭语义**（不再有"消息级别/优先级"）：
    - `submit(...)` / `invoke(...)`：`ActorShutdownDisposition.MUST_CONSUME`（默认，关服排空）
    - `submitDroppable(...)` / `invokeDroppable(...)`：`ActorShutdownDisposition.DISCARD_ON_SHUTDOWN`（可丢）
- 跨 Actor 调度规则：
    - 一律 FIFO（`offerLast`）；原先"关键消息插 ready 队列头"已删除 ——
      它默认对所有消息生效，反而让 ready 队列退化成 LIFO，制造饥饿
    - 同一 Actor 内仍保持串行执行顺序
- 失败日志（可观测性）：
    - runtime 侧的失败/丢弃日志一律带 `actorId`，例如
      `<ActorRuntime> actor action failure, actorId=sworn_team:team:1001`；
- 类型归一化的唯一落点：
    - `ActorShutdownDisposition.normalize(...)`（null → MUST_CONSUME，关闭时宁可多消费一次）
- 运行态观测（只读出口，不需要改任何东西）：
    - `ActorRuntimeMonitor.snapshot()` → `List<ActorRuntimeStats>`；`snapshot(profile)` → 单个档位或 `null`
    - `ActorRuntimeStats` 是**纯数据 record**：档位、邮箱数、ready/溢出队列深度、正在执行的时间片数、
      以及三个累计计数 `rejectedSubmissions` / `scheduleFailures` / `passivationFailures`，外加 `shutdown`
    - `summary()` 给出一行日志文本，适合定时任务里"只有异常才打"：
      定时采样 → `rejectedSubmissions() > 0 || passivationFailures() > 0` 就 WARN
    - 权限边界 = 代码可见性边界：`ActorManager` 保持包内可见（防止业务绕过模块契约直接提交），
      只读能力单独放在 public 门面上
- 慢消息可见性（一条消息卡住会永久吃掉一个窗口许可，因此必须看得见）：
    - 一次 mailbox 执行（一个时间片，含"许可富余时的自续跑"）超过 `SLOW_SLICE_WARN_MS`(5s) 即按 actorId 打 WARN
    - 同一 actor 每 `SLOW_SLICE_WARN_INTERVAL_MS`(60s) 最多一条，避免慢消息把日志刷爆
    - **只告警不中断**：中断执行线程会把业务写操作打断在半途，比"卡住"更难排查
    - 判定只看"正在执行"的邮箱集合（≤ 窗口大小），**绝不遍历全部邮箱**（2 万 actor 就是每秒 2 万次判定）
- Actor 生命周期策略（创建 runtime 时生效）：
    - 配置写法（2026-09-24 起）：`lifecycle="<枚举名>"`，取值是
      `ActorLifecyclePreset` 的常量名 —— `ALWAYS_ALIVE`（默认）/ `IDLE_5_MIN` / `IDLE_30_MIN` / `IDLE_2_HOUR`
    - **未知名字会回退成 `ALWAYS_ALIVE` 并打 WARN**（带原始名字、合法清单、最终生效值）：
      回退保留是有意的（配错不该让服务起不来），但"回收被静默关掉"事后查不到，
      所以必须留下痕迹。判据：启动日志里搜 `unknown lifecycle`。
      `recycleTrigger` 同理（搜 `unknown recycleTrigger`）。
    - **档位时长只写在枚举里**：`ActorLifecyclePreset.IDLE_30_MIN` 自带 `Duration.ofMinutes(30)`，
      判定也写在枚举里（`canRecycle`）。改数值只改一处，配置里**没有**第二个"自定义时长"入口
      （原来的 `idleTimeoutMillis` 已删除）
    - 三种实现（各自一个文件，不再用内部类）：
        - `ActorLifecyclePolicy`（接口）—— 约定：`canRecycle` / `name` / `isRecycleEnabled` /
          `needsLastActiveMillis`，以及 `ALWAYS_ALIVE` 别名
        - `ActorLifecyclePreset`（**枚举**）—— 档位；判定与时长都在枚举里
        - `ActorIdleTimeoutPolicy`（record）—— 业务自定义时长：
          `new ActorIdleTimeoutPolicy("team-idle-45min", Duration.ofMinutes(45))`
    - **判定逻辑在策略里**：`ActorMailbox.canRecycle` 只做"忙不忙"过滤 + 委派 ——
      加一种策略不需要改邮箱（旧写法把判定写在邮箱的 `switch` 里，要改两处）
    - 作用域节点：
        - 全局 runtime：`<Global .../>`
        - sworn runtime：`<Sworn .../>`
- **按 actor 定制回收规则**（`ModuleActorEntry#mailboxLifecyclePolicyOf`）：
    - **优先级只有两层**：显式覆写 → 档位默认（`ActorRuntime#chooseMailboxPolicy` 是唯一兜底点）；
      覆写返回 `null` = 不表态（走档位默认），返回 `ALWAYS_ALIVE` = 明确不回收
    - **"维度"由业务自己判断**（框架不提供这个概念，2026-09-24 起）：
      覆写里读 `actorKey.type()` / `actorKey.id()` 自己分。为什么不能从 actorId 推断：
        - `module:type:id` 的 `type` 段表达的是**业务类型**，不是维度；
        - 同一个 module 下可以同时存在两种维度的 actor（`sworn_global:user:123` 与
          `sworn_global:team:456`）；
        - 更麻烦的是**同 module 同 type、只有 id 语义不同**：`A:prop:123` 是用户 123 的属性、
          `A:prop:0` 是全服属性 —— 从字符串段**根本推不出来**。
      ```java
      // 例：同 module 同 type，按 id 语义区分（系统对象 id 固定为 0）
      @Override
      protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
          return actorKey.id() == SYSTEM_OWNER_ID
                  ? ActorLifecyclePolicy.ALWAYS_ALIVE
                  : ActorLifecyclePreset.IDLE_30_MIN;
      }
      ```
    - **待定事项（2026-09-24）**：曾经有"维度枚举 + 按维度注册规则 + 主体在线表"
      （`ActorScope` / `ActorLifecycleRules` / `ActorSubjectAlive`），已整体删除 ——
      它们服务的是"跨模块复用同一维度规则"这个**还没有使用者**的能力，代价是 6 个概念 +
      2 个进程级静态状态。恢复方式（"如何判断主体是否在线"定了之后）见
      `actor-stateful-design.md` §25.7；挂载点就是本方法，**不需要改邮箱**
    - 生效范围：策略在 actor **首次创建邮箱**时绑定，运行期不热切换
- Actor 运行时参数读取方式：
    - 不再通过 JVM `-D` 系统属性读取
    - 统一从 classpath XML 加载：`actor-pool/actor_runtime.xml`
    - 配置入口：`ActorRuntimeConfig`
    - **共享工作线程池（本包独有，两个参数都在 `Common` 上）**：
        - `sharedWorkerPoolSize`：全进程共享的平台线程数。**它就是本包的并发总量上限**，
          也是窗口的封顶值（`ActorRuntimeFactory#capToWorkerPool`）。
          每个正在执行的 mailbox 占住一个线程，所以窗口配得比它大不会带来更多并发，
          只会把 mailbox 堆在池队列里（延迟涨、窗口语义失真）
        - `sharedWorkerQueueCapacity`：池的有界队列容量。池与队列都满时由
          `CallerRunsPolicy` 交给提交方（该 runtime 的 dispatcher）执行 —— 这是有意的
          （丢任务比排队更糟），代价是 dispatcher 会短暂停止调度其它 actor，所以不要配得过小
        - 池是**所有档位共享**的：严格的关系是 `Σ(各档位窗口) <= sharedWorkerPoolSize`。
          配置侧无法自动校验（档位是懒创建的），改这两个参数时自己算一遍 ——
          启动日志里每个档位都会打一行 `window resolved`（含 `workerPoolSize`）
    - runtime 并发窗口 `maxConcurrentTasks`：
        - **默认自动推导**：不填或设 `0` 时按 `availableProcessors × max(档位 windowFactor, 档位 minWindowFactor)` 计算
          （JVM 已考虑容器 CPU 配额，换机器不需要改配置）
        - **口径是 Little's Law，不是核数**：`窗口 ≈ 目标吞吐 × 单条消息等待时长`。
          业务消息以 DB/Redis/RPC 等待为主（非 CPU 密集），核数在这里不出现 ——
          按"核数 × 2"推导会让 8 核机器只有 16 个窗口，10ms 往返下吞吐上限约 1335 msg/s（实测）
        - **推导参数逐档位可覆盖**（`<Global>` / `<Sworn>` 各自可写，不填即继承）：
            - `windowFactor`：不填继承 `Common.windowFactor`（当前 32）
            - `minWindowFactor`：不填继承 `ActorRuntimeDefaults.MIN_AUTO_WINDOW_FACTOR`（32）
            - 推导始终取 `max(倍数, 下界)`，**不做隐式联动**：想压成"窗口 = 核数"要同时写
              `windowFactor="1" minWindowFactor="1"`；下界生效时会打 WARN
            - 动机：各档位 IO 特征不同，共用一个倍数会逼某一方按绝对值写死窗口，而写死就丢掉"换机器自动适配"
        - **倍数可配**：`Common.windowFactor`（当前 32），必须 `>= 1`；非法值在配置加载期直接失败
        - **IO 下界兜底**：`ActorRuntimeDefaults.MIN_AUTO_WINDOW_FACTOR = 32`。
          配置倍数小于它时按 32 生效（避免"配了 2 却得到 256"这种不可见偏差）；
          倍数大于它时完全按配置走（下界只兜底、不封顶）
        - **可显式覆盖**：设 `> 0` 时强制使用该值，**不受核数、倍数与下界影响** ——
          CPU 密集型档位或定向压测用这条路径把窗口压小。
          **但本包里它同样会被池大小封顶**（见下一条）：写死一个大于池大小的窗口不会报错，只会打 WARN
        - 语义边界：窗口是"可同时运行的 mailbox 上限"。**本包里一个正在运行的 mailbox 占住一个平台线程**，
          所以窗口还要被 `Common.sharedWorkerPoolSize` 封顶
          （`ActorRuntimeFactory#capToWorkerPool`，被封顶时打 WARN）；
          虚拟线程版没有这一步（那边阻塞会让出 carrier，窗口不占平台线程）
        - **窗口推导的唯一入口**是 `ActorRuntimeFactory#resolveWindow(profileConfig, cores)`：
          runtime 创建与模块额度收敛都必须走它，否则两者会按不同窗口算出不一致的结果
        - 窗口放大后的两个前提：① 下游连接池必须能承接同等在途请求（否则排队只是从 actor 挪到池里，
          还失去 `ActorRuntimeStats#rejectedSubmissions()` 这个背压信号）；② 不要跟着放大
          `maxMessagesPerSchedule`，否则热点 actor 会长时间霸占窗口名额
        - 校验口径：`ActorRuntimeFactory.resolveMaxConcurrentTasks(configured, cores, windowFactor, minWindowFactor)`
        - 每个档位（Global / Sworn）各自持有一个独立窗口，在途总量 = Σ 各档位窗口
        - 实测参考（12 核、2000 条消息、每条模拟 10ms IO）：
          窗口 16 → 1335 msg/s；32 → 2506；64 → 4474；256 → 17391；1024 → 17699（已饱和）
        - 逐档位覆盖的实测：`Common=32`、`Sworn.windowFactor=8 / minWindowFactor=1`、
          12 核 → Global 384（继承）、Sworn 96（覆盖），互不影响
        - **当前值的实测依据（12 核，模拟负载单条 10ms IO、服务时长 11ms）**：
          窗口 16/64/128/256/1024 → 1335/4474/10654/**17391**/17699 msg/s ——
          **256 已到峰值 98.3%**，128 只有 60%，再往上只多 1.8%。
          所以 8 核下 `windowFactor=32`（→256）正落在饱和拐点：**不能调小、不必调大**。
        - **Sworn 的真实需求更低**：实测其纯内存路径 30 万+ msg/s，
          窗口平台期在 128、模块额度平台期在 16~32（详见 `actor-stateful-design.md` §22）
        - **已确认不改**：actor 永不回收（两个档位都是 `ALWAYS_ALIVE`，且无业务模块覆写策略）
          —— 代价是内存随 actor 数增长 + 回收扫描空转，但**不丢数据**（每 5s 在消息体内落库）。
          要引入时用档位级 `lifecycle` 或业务侧覆写 `mailboxLifecyclePolicyOf`；
          "空闲多久算空闲"是业务决策，框架不替业务选。
        - **窗口该配多大要实测**：虚拟线程版用 `ActorWindowBench sweep` 量"窗口 - 吞吐"曲线与平台点；
          本包没有那个工具（口径不同），改用观测面的 `peak` / `denied` 判据
          （`-Dcom.zyd.game.actor.pool.observe=true`，判据表见上文"模块额度"）。三条经验规则通用：
            1) 吞吐仍随窗口线性上升 = 还没到平台，窗口不够（先抬 `sharedWorkerPoolSize` 再重测）；
            2) 吞吐到平台且 CPU 不高 = 瓶颈在下游容量或模块额度；
            3) `peakInFlight < 窗口` = 被"同时活跃 actor 数"限制，窗口配多大都用不上
    - 时间片 `maxMessagesPerSchedule`：单次调度最多消费多少条消息；
      越小越公平（单个 actor 占位时间越短）、尾延迟越稳，建议 `16~32`，
      **不宜随窗口等比放大**（它决定"一个 actor 一次能连续占用多少个窗口名额"）
    - 单 Actor 邮箱容量：`*.mailboxCapacity`（Global/Sworn 分开配置）
        - 队列实现是 `ArrayDeque` + `submitLock`（显式容量判定 + 批量消费；已不是 `LinkedBlockingQueue`）
        - 入队满时（有界背压，绝不无界缓冲）：
            - `ActorMessage` / `ActorQuery`：`future.completeExceptionally(RejectedExecutionException)`
            - `ActorTask` / `ActorAction`：直接抛 `RejectedExecutionException`
        - **可选：有界重试**（`ActorSubmitRetry`，默认 `ActorSubmitRetry.NONE` = 不重试）
            - 入口是 `ModuleActorEntry#submit(ActorKey, Runnable, ActorSubmitRetry)` 与
              `StatefulModuleActorEntry#submitActor(ActorKey, ActorAction, ActorSubmitRetry)`；
              `invoke*` 没有重试重载（失败已由 future 表达，重试请在 `whenComplete` 里再提交）
            - **只对「邮箱满」重试**（内部认 `MailboxFullException`）；runtime 已关闭、邮箱持续被回收立刻抛
            - 退避 `base × 2^(i-1)`，最多放大到 `base × 8`：`of(2, 20ms)` ⇒ 最坏 20+40=60ms
            - 等待发生在**调用方线程**（`parkNanos`），所以只在"一条都不能少、晚几十毫秒无所谓"的写路径用；
              不要在 Netty IO 线程上开大额度；`maxRetries > 100`、`base > 1s` 会被直接拒绝（那是阻塞式背压，该自己排队或走 MQ）
            - 重试耗尽抛的是原来那个异常（类型与消息逐字相同），调用点已有的 `catch` 分支不用改
            - 判据：`ActorSubmitRetryTest`（值语义 + 端到端接线）与 `SubmitRetryLoopTest`（循环算术/中断）
        - **可选：观测驱动扩容**（`ActorPermitExpansionPolicy`，默认 `NONE` = 不扩容）
            - 打开方式：覆写 `ModuleActorEntry#modulePermitExpansionPolicy()`，返回 `ActorPermitExpansionPolicy.of(maxPermits)`
            - 判据只有一条：周期上报时 `denied` 的**本周期增量** > 0；
              `usage` 是采样值，用它判会把"只是忙"放大成扩容（判据词典见 `ModulePermitReporter`）
            - 步长：每次 `+50%`（至少 +1），一个上报周期（默认 60s）最多扩一次
            - 两条夹取，更小者生效：模块自己的 `maxPermits`，与该档位 `Σ(额度) <= 窗口` 的余量。
              被窗口夹住 = 窗口已经分完 → 该抬窗口，不是继续调这个模块的数
            - 扩容会打一行 `<ActorModulePermit> EXPANDED module=..., permit=64->96, maxPermits=..., deniedInWindow=N`；
              要联动 GM 就注册 `ActorRuntimeMonitor.setPermitExpansionListener(...)`
              （**只外送既成事实**：扩容判据只有进程内有，让 GM 反向改额度会造成两个写者互相覆盖）
            - 判据：`ActorPermitExpansionPolicyTest`（步长/上限）+ `ModulePermitExpansionTest`（预算夹取/增量/通知）
    - 继承类可自由覆写单 actor 容量：
        - `ModuleActorEntry#mailboxCapacityOf(ActorKey actorKey)`
        - 返回 `>0` 时按该容量创建邮箱；返回 `<=0` 时使用 runtime 默认容量
- 生命周期与触发策略的边界：
    - `ActorLifecyclePolicy`（actor 级）：定义“这个 actor 是否可回收”
    - `ActorRecycleTriggerPolicy`（runtime 级）：定义“什么时候发起一次扫描”
- 回收扫描触发策略（runtime 级）：
    - 预设枚举：`ActorRecycleTriggerPreset`
        - `FIXED_INTERVAL_ONLY`
        - `COUNT_THRESHOLD_COOLDOWN`
        - `HYBRID_INTERVAL_AND_COUNT`
        - `RESOURCE_PRESSURE_ONLY`
        - `HYBRID_ALL`
    - XML 写法：`recycleTrigger="<枚举名>"`
        - `FIXED_INTERVAL_ONLY` / `COUNT_THRESHOLD_COOLDOWN` / `HYBRID_INTERVAL_AND_COUNT` /
          `RESOURCE_PRESSURE_ONLY` / `HYBRID_ALL`（不认识的名字 → 回退 `HYBRID_INTERVAL_AND_COUNT` + WARN）
    - **哪条通道开不开，写在 `ActorRecycleTriggerPreset` 里，不要写成策略里的 switch**（2026-09-24）：
      枚举的 3 个构造参数（tick / count / pressure）+ `usesTickChannel()` / `usesCountChannel()` /
      `usesPressureChannel()` 是**唯一一份**声明，`ActorRecycleTriggerPolicy` 只做委派。
      加一个预设时编译器会逼着写全三个通道；改之前同一个枚举被三个 switch 各判一遍，
      漏改一处的表现是**静默的**（新预设的数量通道永远不触发，日志上没有任何痕迹）
    - 通道"启用"的判据（**两条通道故意不一样，不要顺手统一**）：
        - 数量通道 = `usesCountChannel()` **且** `recycleCountTriggerThreshold > 0`：
          `0` 在 `ActorRecycleTriggerState#tryMarkCountTriggered` 里就是"关闭该通道"，
          而生产默认阈值恰好是 0 —— 只看 preset 会出现"启动判定认为启用、实际判定永不触发"的两套口径
        - 压力通道 = 只看 preset：压力阈值的 `100` **不是"关闭"而是"只在完全饱和时触发"**
          （`permitUsagePercent >= 100` 确实会发生），所以它的"关掉"只能由 preset 表达
    - **压力通道的实测口径与决策**（2026-09-24，实测台 `ActorRecyclePressureBench`，
      数据在 `platform-results/2026-09-24_182022-recycle-pressure/`，分析见 `actor-stateful-design.md` §25.11）：
        - 它表达的是"系统忙"，与"某些 actor 空闲"只是**弱相关**：
          候选都忙时 `pressure=2 / scanned=1479 / recycled=0`（生产参数、12 核、窗口 64、中位数 of 3）；
          混合负载（56 忙 + 8 空闲候选）下它把回收从 30038ms 提前到 10045ms
        - **收益上界 = `min(压力冷却, 扫描节拍) − 空闲门槛`**：它不能越过空闲门槛，
          也不能加速一轮全量扫描，只能让扫描更早开始
        - **调冷却/阈值只影响代价，不影响收益**（冷却 10s→1s：`pressure` 2→10，`recycled` 仍为 0）
        - **决策（2026-09-24）：保持现状**。理由：生产默认 `lifecycle="ALWAYS_ALIVE"` 时
          `recyclableMailboxCount == 0` 空转短路，代价与收益都是 0；启用 per-actor 空闲回收后
          代价在吞吐上测不出（<1.5% 散布），收益则如上式所限。
          **重新评估的触发条件**：业务真的启用 per-actor 空闲回收，且在意"空闲后多久被收" ——
          那时先调小 `mailboxRecyclerCheckMs`（收益与负载形状无关），再考虑换判据
          （方向是"回收候选占比 / 邮箱数上限"，不是加大冷却）
    - 数量型参数（仅 COUNT/HYBRID 生效）：
        - `recycleCountTriggerThreshold`
        - `recycleCountTriggerMinGrowth`
        - `recycleCountTriggerCooldownMs`：**兜底节拍**，不是两次触发之间的硬下限 ——
          距上次触发已过该时长，**或**新增 actor 达到 `MinGrowth`，满足其一即触发
          （触发后计数被刷新，因此仍受增长门槛限制；突发涌入大量 actor 时不会错过扫描时机）
- 回收线程的启动时机：
    - 构造期：默认生命周期策略启用回收，或触发策略含数量/压力通道 → 立即启动；
    - 运行期**按需启动**：某个邮箱自己的生命周期策略要求回收（维度规则命中，或入口覆写
      `mailboxLifecyclePolicyOf` 返回了可回收策略）时也会启动
      —— 否则"按 actor 定制回收"这个对外 API 在默认策略（`ALWAYS_ALIVE`）下会静默失效（邮箱永不回收）；
    - 都不满足时不创建定时任务（零额外开销）
- 回收空转保护：**没有任何邮箱要求回收时，一次扫描都不做**（2026-09-23）：
    - 机制：回收器维护"要求回收的邮箱数"（精确计数，由 runtime 在邮箱入索引 / 摘除时喂进去）。
      它为 0 时，提交热路径的压力探测与扫描节拍都在**一次 volatile 读**之后返回；
      计数的下限夹在 0 —— 误差只可能"多算"（多扫一轮，无害），不会"少算"（那会让可回收的 actor 永远扫不到）
    - 为什么需要：触发策略含数量/压力通道时回收线程一定会启动，而"默认 `ALWAYS_ALIVE` + `HYBRID_ALL`"
      （= 生产配置）下它**永远扫不出东西**。没有这条保护时，每个扫描节拍要拍一次
      `mailboxMap.keySet()` 快照（10 万 actor ≈ 80 万字节的引用数组），
      而**每次提交**都要取时间 + 算两个百分比（两次除法 + 若干 volatile 读）
    - 判据（`ActorRuntimeMonitor.snapshot()` 的 `recycle` 读数）：
        - `recyclableMailboxes=0` 且 `scannedMailboxes` 不涨 → 回收面没启用，内存随 actor 数增长是**预期行为**
        - `recyclableMailboxes>0`、`scannedMailboxes` 在涨、`recycledMailboxes` 不涨 → 扫描在跑但没人满足条件
        - `recycledMailboxes` 在涨而 `mailboxCount` 仍升 → 创建速率 ≥ 回收速率（不是回收没生效）
        - `triggeredByCount == 0` → 数量通道一次都没命中（阈值/增长门槛太高，或该通道没启用）
        - `triggeredByPressure` 涨而 `recycledMailboxes` 不涨 → 压力判据与"该不该回收"无关
          （它用的是**瞬时资源占用**，而 IO 型业务下窗口长期贴顶："忙"不等于"这些 actor 该回收"）
        - 三个触发计数都为 0 而 `recyclableMailboxes > 0` → **触发通道没在工作**（回收线程没启动/信号没送到）
- 触发通道与响应延迟（2026-09-24 改）：
    - 三条通道：周期节拍、数量增长、资源压力。**数量/压力命中后会立刻发起一次扫描**，
      不再只置信号等下个节拍（旧行为下它们的实际语义是"最多提前 0 秒"，
      且 `HYBRID_ALL` 下 `shouldTriggerOnTick()` 恒为 true → 两条通道对"要不要扫"毫无影响，等于装饰）
    - 立即扫描的三条约束：只有策略判定命中才投（受各自冷却约束，下限 1s）；只保留**一个在途任务**；
      与周期扫描共用**扫描互斥**（控制面定时池只有 2 个线程，并发扫描会让"快照 + 游标"的推进出错）
    - 能力判定（该通道是否启用）在**昂贵读数之前**：压力通道要算的两个百分比里，
      `readyQueueUsagePercent()` 会取 `LinkedBlockingDeque` 的锁（`size()` + `remainingCapacity()` 各一次），
      而这一步原先无条件执行 —— 等于"回收判定去抢派发队列的锁"
    - 响应上界：事件通道 ≈ 立即；周期通道 ≤ `mailboxRecyclerCheckMs`。
      但"某个 actor 刚变得可回收"到"被扫到"还受**一轮全量**约束（约 90–300s，见下面的批量自适应）
- 扫描周期只有一个来源：`*.mailboxRecyclerCheckMs`（`>0` 用配置值，`<=0` 用代码兜底 30s）：
    - 为什么不再从"生命周期策略建议的周期"推导（2026-09-23 删掉）：一个 runtime 只有**一个**回收线程，
      而生命周期策略是**按 actor 可覆盖**的 —— 策略里的周期对任何 per-actor 覆写都是死值，
      属于"配了但永远不生效"。删掉之后，"改成 `IDLE_*` 档位"不会自动把扫描周期变稀，
      需要更稀就显式配 `mailboxRecyclerCheckMs`
- 扫描节奏：**批量自适应 + 单次时间预算**（两者一个管"延迟上界"、一个管"不拖死控制面线程"）：
    - 自适应批量：`ActorRuntime#resolveScanBatch(N, 周期, 下限)`
        - 公式：`批量 = clamp(max(下限, ceil(N × 周期 / 目标一轮时长)), 1, max(1, N))`
        - 目标一轮时长 `RECYCLE_SCAN_TARGET_FULL_PASS_MS` = **300_000ms**（框架常量，不可配）
        - 目的：让"全量一轮 = ceil(N / 批量) × 周期"**有时长上界**。批量固定时它随 N 线性增长 ——
          2 万常驻 actor + 30s 周期 ⇒ 一轮 10 分钟，于是"空闲 5 分钟回收"实际变成 15 分钟（回收延迟失去上界）
        - 数量级参考：2 万 actor / 300s 周期 → 批量抬到 2 万（一轮跑完）；2 万 actor / 1s 周期 → 批量 1024（下限）
        - 不变量有用例锁定：`ActorRuntimeMaintenanceTest` 对 N ∈ {1, 100, 5k, 20k, 100k} × 周期 ∈ {1s, 30s, 300s}
          断言 `ceil(N/批量) × 周期 <= 300s`
    - 时间预算：`RECYCLE_SCAN_TIME_BUDGET_MS` = **200ms**，扫到预算就停，**光标留在原处**，下个周期继续
        （分段扫描天然可中断；控制面只有 2 个线程服务所有 runtime，一次扫描占太久会拖慢所有档位的回收与看门狗）
    - 两者都不改变回收**语义**，只改变"多久轮一遍"和"单次占多久"
- 关闭语义（`ActorRuntime#shutdownGracefully`）：
    - 停止接收 → 丢弃"可丢弃"消息 → **给有状态 actor 最后一次 passivation** → 排空"必须消费"的消息 → 强制收敛；
    - **关服 passivation 不看生命周期策略**：回收扫描问"该不该回收"，关服问"有没有状态要保存"。
      默认 `ALWAYS_ALIVE` 下回收器永远不会发起 passivation，关服若不发起，业务状态就静默丢失；
    - passivation 候选集合按 `ActorMailbox#mayHoldState()`（绑定了 actor 工厂）取，并在等待期**每轮补投** ——
      只看"当前已有 actor 实例"会漏掉"邮箱已建、首条消息尚未执行"（actor 稍后才创建）的邮箱；
    - 每个有状态邮箱最多投递一次关服 passivation（失败不重投：进程即将退出）；
    - 收敛时对残留 actor 回调一次 `onDestroy`（语义是"通知"而非"保存"，见 `ManagedActor#onDestroy`），
      随后**清空邮箱索引**（关闭后不再接受提交，邮箱只是空壳）；
    - 排空判定用 `ActorMailbox#isBusy()` 而非"队列非空"：执行线程已 `poll` 出队、尚未登记
      "必须消费"计数的那一瞬间队列是空的，只看队列会让关闭流程误判已排空而提前收敛
- 关闭后的 runtime：**不可复用，但 Manager 会重建**
    - `ActorRuntime#isShutdown()` 暴露终态；`ActorManager` 发现档位上的实例已关闭时会新建一个接管（业务无感）；
    - 重建后邮箱与 actor 实例为空，有状态 actor 的状态依赖关闭流程的 passivation 落库
- 调度失败（执行器不可用时）的处理：
    - 归还并发许可 + 复位调度标记，**捕获 `Throwable` 而非仅 `RuntimeException`**：
      提交到工作线程池失败（或 CallerRunsPolicy 回退时任务自身抛 Error）可能抛 `Error`，
      漏掉会留下"许可永久泄漏 + 邮箱 running 永远为 true"的持久损伤；
    - 连续失败达 `SCHEDULE_FAILURE_TOLERANCE`（8 次）后不再重新入队，改为让该邮箱待处理消息快速失败 + 告警
      （否则 ready 队列始终非空 → `pollFirst` 立即返回 → 高频自旋，消息既不执行也不失败）
- 模块卸载（`ModuleActorEntry#shutdownModule()`）：
    - 三件事一起做：先移除绑定（此后该 module 的新提交立刻以 "module not registered" 失败）→
      再摘除存量邮箱（投递一次 passivation、等待、超时即停）→ 最后回收模块许可；
    - 摘除时**生命周期策略不参与**，但"状态未保存成功"仍会拒绝摘除：邮箱必须空闲
      **且**（无 actor 或 `stateSavedByPassivation`）—— 卸载不能成为丢数据的理由；
    - 注销后同名 module 可以重新绑定另一个入口类（模块重建路径），但**必须没有遗留邮箱**：
      否则新周期提交同一 actorId 会命中旧邮箱、拿到旧 actor 实例（跨周期状态串味）。
      框架会 fail-fast 报错（含遗留数量与样例 actorId）；确认状态可弃时用
      `ActorManager#discardModuleMailboxes(module)` 显式丢弃；
    - passivation 失败会**重试**（受 `passivationRetryAtMillis` 退避节流），不会"只给一次机会"，
      也不会把随后的关服 passivation 机会提前消耗掉；
    - `onDestroy` 保证"恰好一次"（`detachActor` 在提交锁内完成）—— 摘除路径有三条且索引遍历弱一致，
      无锁实现会让同一实例的回调跑两次
    - 压力型参数（仅 PRESSURE/HYBRID_ALL 生效）：
        - `recyclePressurePermitUsagePercent`
        - `recyclePressureReadyQueueUsagePercent`
        - `recyclePressureTriggerCooldownMs`
- mailbox 生命周期与容量通过入口继承钩子提供：
    - `ModuleActorEntry#mailboxLifecyclePolicyOf(ActorKey actorKey)`
    - `ModuleActorEntry#mailboxCapacityOf(ActorKey actorKey)`
    - 默认值取自该模块所绑定档位的配置段（`Global` 或 `Sworn`）
    - runtime 仅在该 actor 首次创建邮箱时读取这两个值；后续提交不再调整
    - 覆写生命周期策略后**回收线程会按需启动**（见下文"回收线程的启动时机"），不需要额外配置
- 提交与执行的边界（业务侧必须遵守）：
    - 提交方法只负责“入队 + 请求调度”，不等待执行结果；
    - **禁止在消息体里阻塞等待其它 actor 的 `invoke*` 结果**（例如 `.get()`）：会长期占用并发窗口，
      互相等待时还会互相饿死；需要二次投递请用 `thenAccept/thenRun` 异步回调；
    - 禁止在消息体里做长耗时阻塞操作，必要时拆成多条消息；
    - **卡住的消息会被看门狗点名**：一次 mailbox 执行超过 5s 就按 actorId 打 WARN（60s 限流），
      这是可见化而不是超时中断 —— 框架不会替你打断业务代码；
    - 消息体抛异常不会杀死 actor（异常记日志、future 异常完成，后续消息继续执行），
      但**已产生的副作用不会回滚**，业务需自行保证幂等或补偿
    - `ActorTask` / `ActorMessage` 本身就是 `Runnable` / `Supplier`，框架内部**没有适配层**：
      模块入口在提交前把关闭语义（`ActorShutdownDisposition`）解析成显式值，直接构造内部待处理项
      （消息级别这个维度已整体删除，不存在"提交时选优先级"）。因此不要在业务侧再造"包装一个任务对象"的中间层
- 回收与提交的并发边界：
    - 提交（入队 + 请求调度）与回收（可回收判定 + 从映射摘除）互斥
    - 提交时若邮箱刚被回收，会自动重新获取邮箱后重试，不会出现同一 actor 两个邮箱并行执行
- 并发控制约定（模块内禁止使用 `synchronized` 语句，JDK 21 / 26 一致）：
    - 确实需要互斥时才用显式锁：`ReentrantLock`，当前只有 mailbox 提交与回收判定之间使用，
      锁粒度为**单个 mailbox**（不同 actor 完全不冲突）；加解锁一律写在 `lock()/try{...}finally{unlock()}` 中
    - 纯状态标记一律无锁：`ActorRecycleTriggerState` 用不可变快照 + `AtomicReference/AtomicLong` CAS，
      抢不到触发资格就直接跳过，不阻塞
    - 邮箱队列由 `ArrayDeque` + `submitLock` 保护（批量消费，见"单邮箱吞吐"一节）；模块等待队列由 `ArrayDeque` + `waitLock` 保护；
      ready 队列与模块并发许可由 LinkedBlockingDeque / Semaphore 承担，都属于容器自身的并发实现，不额外叠加业务锁
    - 锁顺序固定：`mailbox.submitLock` -> ready 队列内部锁，不存在反向获取，不会死锁
    - 热路径只做必要的事：活跃时间戳（`lastActiveMillis` / `offlineSinceMillis`）按生命周期策略短路维护，
      非对应策略不做任何原子写与时钟读取；`canRecycle` 的活跃分支仍无条件清理离线计时，
      回收判定自身的正确性不依赖提交路径
    - 原因：`synchronized` 在 JDK 21~23 上会让阻塞中的虚拟线程 **pin 住 carrier**
      （JDK 24 JEP 491 才解除），显式锁 / CAS 基于 `LockSupport`，不会 pin。
      **本包（线程池版）没有 pin 这个问题**（平台线程阻塞就是阻塞），
      但已经改成显式锁的代码<b>照旧保留</b> —— 语义等价、可读性不差，没有回退的理由
- ready 队列溢出：
    - 邮箱先进入溢出队列，由 dispatcher 以 O(1) 方式回填；不依赖 mailbox 总数门槛，消息不会滞留或丢失
- 主体离线回收策略（`ActorSubjectOfflinePolicy`，2026-09-24 定稿形状）：
    - 语义：**"该主体（用户）现在能不能被回收"由业务回答**；框架只负责"每次扫描问一次"，
      **不维护在线表、也不维护离线缓冲计时**
    - 判据落点（**留空方法**）：`ModuleActorEntry#isSubjectRecyclable(long subjectId)`，
      默认 `false` = 不回收（安全侧：宁可漏收，不误删在线用户的数据）
    - 接线（维度控制也在这里）：
      ```java
      @Override
      protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
          return actorKey.id() == SYSTEM_OWNER_ID
                  ? ActorLifecyclePolicy.ALWAYS_ALIVE
                  : ActorSubjectOfflinePolicy.of("user-offline-5min", actorKey.id(), this::isSubjectRecyclable);
      }

      @Override
      protected boolean isSubjectRecyclable(long subjectId) {
          return userService.offlineDuration(subjectId) >= Duration.ofMinutes(5);   // 缓冲期在判据里表达
      }
      ```
    - **为什么判据必须在业务侧**：它是业务事实（心跳 / 会话生命周期 / 登出时间戳），
      框架从 actorId 推断不出来；曾经试过"框架维护按维度注册的在线表 + 缓冲计时"，
      代价是 3 个类型 + 2 个进程级静态状态而业务侧零使用（见 `actor-stateful-design.md` §25.7）
    - **判据的三条约束**（写在 `ActorSubjectOfflinePolicy` 的类注释里）：
        1. 必须是**非阻塞的本地查询** —— 它在共享回收线程上同步执行（控制面定时池只有 2 个线程服务所有
           runtime），一次查库 / RPC 会拖住所有档位的回收与看门狗；
        2. 判据是"**主体**能不能回收"，不是"这个 actor 自己是否存活"
           （**用户本身也是一个 actor**：拿 actor 存活决定"别的 actor 该不该回收"自相矛盾）；
        3. 返回 true 只是"**允许**回收"，不是"立刻消失"（邮箱忙 / 需 passivation 都会延后）。
    - 判据随策略实例传入（`ActorSubjectOfflinePolicy` 自带 `subjectId`）：
      每个 actor 一个策略实例（在覆写里创建，一次分配、之后只读），换来框架侧零状态
    - `needsLastActiveMillis()` 返回 false：本策略不读"最后活动时间"，提交热路径上那次原子写可以省掉
