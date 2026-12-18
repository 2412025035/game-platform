# Actor 框架改造：Lane / ActorType / Scope（2026-12-09）

> **状态**：**已落地（T01–T19、T21，2026-12-12 核对）**。旧形态（`ActorRuntimeProfile`、`<Global>` / `<Sworn>` / `<Module>`）已从代码与随包发布的 `actor/actor_runtime.xml` 中删除，无兼容层；收尾项 T19 文档同步、T21 12 条敏感性注入验证均已完成并留档。**T20 全量验收为部分完成**：actor 两模块 216 / 226 与下游 `test-compile` 全绿，mainserver / ops-toolkit 受并行 WIP 牵连未能复现绿灯 —— 实测数字与逐条状态见 `platform-results/2026-12-12_actor-lane-baseline/baseline-and-acceptance.md`，执行状态见任务编排文档 §1「状态」列。
> **执行**：任务编排（T01–T21、精确文件清单、每阶段验收命令）见 **`docs/plans/done/actor-lane-and-scope-refactor-tasks-2026-12-09.md`**。
> **适用范围**：`game-platform/actor-virtual`、`game-platform/actor-pool`（必须同步）、`game-platform/engine`、`game-platform/mainserver`、`game-platform/crossserver`、`game-platform/windowbench`、`game-platform/engine-demo`。
> **目标读者**：直接照此开工的开发者或 AI 代理。本文档自包含，不需要回看会话记录。
> **破坏性**：**不保留任何兼容层**。旧类、旧配置键、旧节点名一次性删除，不做 `@Deprecated` 别名。

---

## 0. 这份文档是什么

### 0.1 与既有文档的边界

| 文档 | 解决什么 | 与本文档的关系 |
|---|---|---|
| `actor-key-rules.md` | `ActorKey` 编码契约、模块登记契约、生命周期策略 | 本文档改其**命名与语义分层**，编码格式不变 |
| `actor-stateful-design.md` | 有状态 actor 设计、主体离线回收、2026-09-24 删除 `ActorScope` 的决策记录 | 本文档**重新引入 `ActorScope`**，理由见附录 B |
| `actor-improvement-and-config-simplification-plan-2026-12-04.md` | 并发正确性修复（Phase 1）、配置旋钮精简到 5 个（Phase 2）、调度公平性（Phase 3）、观测（Phase 4） | **前置已完成**。本文档在「5 个旋钮」的基础上，把旋钮的**归属**从档位改成 lane，并把 permit 从类型上移到 lane |
| `cross-server-sharding-design-2026-12-07.md` | 跨服分片、`ZoneResource` 归属 | 本文档的 `ActorScope` 是它的**销毁出口** |
| `database-schema.md` §4.6i | `game_unit_lease` 表 | 归属切换的持久化载体，本文档不重复 |

**一句话**：2026-12-04 那份文档解决「配置项太多」，本文档解决「配置项挂错了维度」——**执行资源不该按 actor 类型分配，该按服务等级分配**。

### 0.2 一句话结论

把现在混在一个 `module` 概念里的三件事拆成三层正交概念：

1. **ActorType**（原 `module`）—— 这是什么 actor。决定工厂、生命周期、路由、诊断。
2. **ActorLane**（原 `ActorRuntimeProfile`）—— 它在哪个资源池跑。决定窗口、并发上限、可丢/不可丢。
3. **ActorScope**（新增）—— 它属于谁、什么时候该一起死。决定批量销毁。

**新增一个 actor 类型时，只需要声明它属于哪个 lane，不写任何配置。**

### 0.3 执行前硬约束（违反必返工）

1. **JDK 与构建环境**（每次新开 PowerShell）：
   ```powershell
   $env:JAVA_HOME = 'C:\Users\dell\.jdks\ms-25.0.4.1'
   $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
   ```
2. **`actor-virtual` ↔ `actor-pool` 必须同步**：`ActorParityWithVirtualTest` 断言两模块归一化后的文件集合与差异登记表一致（`MIN_IDENTICAL_MAIN = 40`、`MIN_IDENTICAL_TEST = 29`）。
   - 差异表里**已登记**的文件必须**定点合并**，不许整份覆盖：`ActorRuntimeConfig.java`、`ActorRuntimeConfigParser.java`、`ModuleActorEntry.java`、`package-info.java`、`internal/ActorRuntime.java`、`internal/ActorRuntimeFactory.java`、`internal/ActorRuntimeDefaults.java`、`internal/ActorMailbox.java`、`internal/ActorControlPlane.java`、`internal/ActorRuntimeObservability.java`。
   - 差异表**外**的文件必须两边逐字一致。
   - 每步结束跑 `mvn -B -pl actor-pool test -Dtest=ActorParityWithVirtualTest`。
3. **公开 API 冻结用例**：`ActorPublicApiSurfaceTest.publicTypeSurfaceIsFrozen` 里有一份类型名清单（现含 `ActorRuntimeProfile` / `ModuleActorEntry` / `StatefulModuleActorEntry`）。改名必须同步这份清单，**不许加跳过分支**。
4. **代码风格**：模块内禁止 `synchronized`（用 `ReentrantLock`）；`.java` 注释禁止 Markdown；中文字符串与注释不用 ASCII 双引号（用「」）；JUnit 4.12（禁用 `assertThrows`）。
5. **javadoc 判据**：涉及 javadoc 的改动不能只用增量 `mvn install`，必须 `mvn -B -pl <模块> clean install` 或空本地仓库全量，确认 `javadoc:jar` 真的执行且 0 报错。
6. **敏感性验证**：每条新增守卫用例都要做一次「去掉修复 → 必红；恢复 → 必绿」，且还原后确认发生了重新编译（看得到 `Compiling N source files`）。

---

## 1. 本轮讨论结论汇总

这一节把讨论中定下来的结论逐条固定，避免后面按记忆走样。每条都带**理由**，因为「结论 + 理由」才能在新情况下判断是否仍然成立。

### 1.1 `game-platform` 不需要 `pjc5-userjob` 同构模块

**结论**：不新建。

`pjc5-userjob` 的职责是：按用户维度执行作业、跨进程投递、维护「用户在哪台机器」的位置表、按用户加锁。它的核心是**离线作业的跨进程调度**，而不是在线玩家的归属。

`game-platform` 已有的替代：

| userjob 能力 | game-platform 现有实现 |
|---|---|
| 用户维度串行执行 | `UserSerialDispatch` / `UserActorRuntime` |
| 跨进程投递 | peer RPC `user.call.kickOut` / `user.item.*` |
| 用户位置表 | `ZoneUserCallRouter` 从拓扑推导，无需落库 |
| 关服排空 | `UserDrainOnShutdown` |
| 作业执行器 | `SessionRequestLane` |

而且 `pjc5-userjob` 的「转运站持久化」在配置里是 `ENABLE_STORE_JOBS=false`，从未启用 —— 它最有价值的那部分本来就是死的。

**判据**：新增模块的唯一理由是「现有实现无法在不引入循环依赖的前提下满足需求」。这里现有实现已满足，所以不新建。

### 1.2 归属的原子是合服单元，不是用户

**结论**：`ZoneResourceId`（合服单元）是归属切换的最小单位。`userId` 只用于反解它属于哪个单元，绝不作为归属决策的输入。

理由：

- 按用户切会产生「同一单元的用户分散在两个进程」，单元内的共享状态（排行、军团、跨服匹配）立刻不一致；
- 单元是运维可枚举的（几十到几百个），用户是海量的（百万级），按用户切没有可操作性；
- `zoneconfig` 里已有「这个单元归哪个节点」的字段，服级别决定归属是现成能力，不需要新概念。

**已落地**：P0（只读归属快照 + 路由 + `placement_info`）、P1a（登录闸/写闸）、P1b（`game_unit_lease` 表 + 租约源）、P1c（排空协调器 + `PlacementSwitchover`）。

### 1.3 为什么要定期续租

> **状态**：设计已定，**续租循环尚未实现**（`game_unit_lease` 表与读写已落地，`LeaseExpireAtMs=0` 当前视为「不设租约」）。

**结论**：租约是「有期限的所有权」，必须续期；不续期就无法区分「进程活着但卡住」和「进程死了」。

四个必须处理的场景：

1. **进程崩溃**：控制面无法主动通知一个已经死的进程，只能靠租约到期发现；
2. **旧主 Full GC / 长时间停顿**：进程没死，但几百毫秒到几秒内无法处理请求。如果所有权没有期限，控制面会一直以为它还活着；
3. **网络分区**：控制面与节点之间、节点与数据库之间都可能断。断开的节点必须能**自己**判断「我可能已经失去所有权」，而不是等一个永远到不了的通知；
4. **控制面主动切走**：运维要把单元迁走，必须有一个「新主可以合法接管」的时刻，这个时刻由租约到期或显式释放定义。

**两条安全间隔**：

- 本地自裁：`TTL - 提前量` 之后停止接受新工作（默认 15s TTL / 2s 提前量）；
- 控制面宽限：`TTL + grace` 之后才允许新主接管（默认 10s 宽限）。

两者之间留出的窗口，就是「旧主已经不敢干活、新主还没开始干活」的安全空档。

**续租失败 ≠ 立刻自裁**：网络抖一次就自裁会让系统在弱网下反复切主。正确做法是「续租失败继续重试，直到本地 TTL 到期才自裁」；但**条件更新返回 0 行 = 明确知道自己已失权 = 立即自裁**（这不是猜测，是事实）。

**epoch 的作用**：挡迟到的写包。旧主在自裁前发出的写请求可能在新主接管后才到达数据库，`epoch` 让这些写被拒绝，而不是覆盖新主的数据。

**代价**：控制面成为**持续依赖**。控制面不可用时，租约无法续期，所有节点最终都会自裁。这是有意的取舍——宁可全体停摆，也不要两个主同时写。

### 1.4 自动接管的边界

> **状态**：设计已定，**未实现**（默认关闭）。

**结论**：自动接管**默认关闭**，只对「节点失活」生效，且必须有护栏。

区分两类切换：

| 类型 | 触发 | 是否自动 | 理由 |
|---|---|---|---|
| 计划内切换 | 运维发命令 | 手动（`PlacementSwitchover`） | 需要人确认时机，且要排空 |
| 故障接管 | 租约到期 | 可自动，默认关闭 | 无人值守时有用，但会延续错误 |

故障接管的护栏（缺一不可）：

- `maxAutoFailovers`：同一单元在时间窗内最多自动切换 N 次，超过就隔离（`quarantine`）并告警；
- `cooldown`：两次自动切换之间必须间隔；
- 容量检查：目标节点剩余容量不足时不接管，宁可停服也不要把整个集群拖垮；
- 审计：每次自动接管写一条记录（谁、何时、从哪到哪、原因）。

**为什么默认关闭**：崩溃往往意味着「这个单元的代码或数据有问题」。自动把它搬到新节点，很可能在新节点上再次崩溃，而且把故障面从一个节点扩大到两个。默认关闭 + 人工确认，是更保守也更正确的默认值。

### 1.5 开发环境的多人干扰

**结论**：开发环境必须**显式登记节点**，不能靠「谁先启动谁拿到」。

问题：如果归属是自动分配的，多人同时开发时，A 的机器可能在某次重启后拿到 B 正在调试的单元，B 的断点就跑到 A 的机器上去了。

做法：

- 开发环境的 `game_unit_lease` 不启用自动分配，单元归属由本地配置固定（`ZoneResource.NodeId` 写死）；
- 每个开发者用自己的 `nodeId` 段，互不重叠；
- 自动接管在开发环境**硬关闭**（不是配置默认关闭，是代码里按 profile 判断直接拒绝）。

### 1.6 `ZoneResource` 被业务引用

**结论**：`ZoneResource` 引用本身不是问题，问题是**引用的生命周期没有归属**。

用户提出的真实场景：业务代码里持有 `ZoneResource` 的引用（直接引用比每次按 id 查方便得多），切主后本进程不再持有该单元，但引用还在，继续用它就是错的。

三条可行方案（按彻底程度排序）：

1. **引用由 scope 托管**：业务不直接持有 `ZoneResource`，持有 `ZoneScopeHandle`。`closeScope` 时 handle 全部失效，任何访问抛 `IllegalStateException`。代价是业务要改一行取引用的方式。
2. **引用加失效标记**：`ZoneResource` 带 `isClosed()` 标记，每次使用前检查。
3. **不解决，靠约定**：只在切主路径上人工检查所有引用点。代价是不可靠，不推荐。

**本期采用方案 1（完整托管 `ZoneResource`）**：`ZoneScopeHandle` 包住 `ZoneResource`，`closeScope` 时 `handle.close()` 置位，之后任何访问抛。`ZoneResource` 已有 `close()` / `isClosed()`（CAS 置位，语义正是「本进程不再持有该单元」），不需要新状态。注意 `Zone.isClosed()` 是「在线用户已清空」，**不能**用作失效判断。实测接入点只有 2 处长期持有（`Zone.zoneResource`、`ZoneOpenDayScheduler` 的 job），成本可控。细节见 §9.5。

### 1.7 Actor 销毁：需要按归属域批量关闭

**结论**：框架必须提供「关闭属于某个归属域的所有 actor」的公开 API，且不能要求业务逐个注册。

现状：框架只有 `shutdownModule()`（按类型卸载）与空闲回收，没有按主体/归属域关闭的能力。

用户明确否定了「给每个 actor 打标记然后逐个注册」的做法——标记会漏、注册会忘，且新增 actor 类型时没人记得去注册。

**采用的设计**：`ActorTypeEntry.scopeOf(ActorKey)` 钩子 + 运行时索引。

- 业务在入口类里声明「这个 actor 属于哪个 scope」，一行；
- 框架在 actor 创建/摘除时自动维护 `scope → actorIds` 索引；
- `closeScope(scope)` 一次关闭该 scope 下所有 actor。

**为什么不用「从 key 推导」**：用户明确指出「通过 key 自动推导属于哪个归属域不合适」。理由成立——`ActorKey.id` 是 `long`，而 `(unitId, guildId)` 是复合信息，推导规则会随业务变化，且推导失败时无法报错（只能猜）。显式钩子让「属于谁」成为**声明**而不是**推断**。

### 1.8 军团设计

**结论**：

- **默认**：一个 `UserActor` + 若干组件（`UserGuildComponent` 等），不拆 `UserGuildActor`；
- **`GuildActor` 是独立聚合根**：军团有自己的生命周期、成员列表、申请队列，跨用户操作（申请/审批/踢人）需要串行化，独立 actor 是正确建模；
- **`UserGuildActor` 只在满足以下任一条件时才拆**：
  - 实测到该 actor 成为热点（单用户军团操作排队明显）；
  - 需要独立的 passivation 策略（例如军团数据大、想更早换出）；
  - 有独立的团队/发布边界；
  - 需要跨进程（军团在中心服，用户在游戏服）。

**为什么「按模块控制承载量」对用户无意义**：用户说的是对的——对玩家而言，不管是 `UserActor` 卡还是 `GuildActor` 卡，体感都是「游戏卡」。per-type 额度对**单用户延迟**没有帮助，它的价值在**爆炸半径控制、公平性、可观测性**。这三件事用 lane 做比用 type 做更有效（见 §3.2）。

### 1.9 `module` 是什么层级

**结论**：`module` 是**进程内逻辑 actor 域**，是 `actorId` 的第一段。它**不是** Maven 模块、不是 JPMS 模块、不是 Java 包。

它是进程级全局的（一张登记表），承载：路由（按第一段找 runtime）、额度（按第一段分组）、生命周期策略、类型断言。

正因为它是「进程内全局」，所以它才适合做**资源分配的键**——但这也正是问题所在（见 §2.2）。

### 1.10 现状的三个缺陷（用户最后一条反馈）

| 缺陷 | 表现 | 根因 |
|---|---|---|
| **不能保护关键模块** | 调大某个类型的 permit 只能让它多占，不能保证关键路径不被挤 | 所有类型共享同一个窗口，保护靠「调数字」而不是「结构隔离」 |
| **新增类型配置多** | 每加一个 actor 类型，都要决定额度、写 `<Module>`、算预算 | 额度绑在类型上，而类型的数量是随业务增长的 |
| **命名迷惑** | `module` 实际是「类型」，`profile` 实际是「资源池」，`ms_` 前缀是历史遗留 | 三个概念挤在一个词里 |

---

## 2. 现状精确诊断

### 2.1 执行资源维度只有两个硬编码档位

`ActorRuntimeProfile`（全文 24 行）只有两个值：

```java
public enum ActorRuntimeProfile { GLOBAL, SWORN }
```

- 一个档位 = 一个 `ActorRuntime` 实例 = 一个独立窗口 + 一个独立线程/调度器；
- 新增档位必须**改代码**（枚举值 + XML 节点 + 解析分支 + 工厂分支）；
- `SWORN` 这个名字是业务词（「宣誓」），不是资源语义。

**后果**：想给「登录/会话」这类关键路径一个独立资源池，只能用 `SWORN`——但这个池子的语义是「热点业务」，不是「关键路径」。两者的策略不同（前者要限流，后者要保证不丢）。

### 2.2 `module` 实际是 actor 类型

现实证据（生产代码里只有 6 个入口）：

| 入口类 | module 名 | type 名 |
|---|---|---|
| `UserActorRuntime` | `ms_user` | `user` |
| `ZoneFeatureActorRuntime` | `ms_zone_feature` | `<feature>`（动态） |
| `SessionRequestLane` | `ms_session` | `session` |
| `CrossActorDispatcher` | `<purpose>`（动态） | `shard` |
| `BenchDriverEntry` | `windowbench` | `load` |
| `UserOnlineLifecycleEntry` | `demo_user_online` | `user` |

**`module` 和 `type` 语义重叠**：`ms_user:user:<id>` 里 `ms_user` 和 `user` 说的是同一件事。`ms_` 前缀还是被 §十四·一 明令禁止的历史产品名前缀。

`CrossActorDispatcher` 的 javadoc 把问题说得最清楚：

> 为什么按 `purpose` 一个 module：模块级并发额度是按 module 配置的……一个热点活动占满额度时不应该连带另一个活动排队，所以按 purpose 分模块，额度可以分别调。

**这就是「每新增一个 actor 类型都要配置」的根源**：为了拿到独立额度，不得不把每个 `purpose` 都做成一个 module。而 `purpose` 是运行期才知道的（活动 id），于是 `module` 名变成了动态字符串——登记表随活动数量增长。

### 2.3 额度绑定在类型上，新增类型必须决定额度

现状链路：

```
ModuleActorEntry 构造器
  → resolvePermit(module, maxConcurrentTasks)
      → 代码显式数字 > <Module name=... maxConcurrentTasks=...> > Common.moduleMaxConcurrentTasks
  → ActorManager.modulePermit(module, request)
      → ModuleRegistry.requirePermitFitsBudget: Σ(同档位额度) <= 窗口，否则登记期抛异常
```

**问题**：`Σ(额度) <= 窗口` 是一条**加法预算**。每新增一个类型，要么它不占额度（走共享），要么它占额度（挤占别人）。而「不占额度」在现状下**没有表达方式**——`MODULE_PERMIT_FROM_CONFIG` 只是「从配置读」，读到的仍是 `Common.moduleMaxConcurrentTasks`（一个正数）。

也就是说：**现状下每个类型都必然占一份额度**。这就是「新增类型必须配置」的机制性原因。

### 2.4 没有按归属域关闭的公开 API

现有能力：

| API | 粒度 | 用途 |
|---|---|---|
| `ModuleActorEntry.shutdownModule()` | 按类型 | 模块卸载 |
| `ActorRuntime.shutdownGracefully(timeout)` | 整个 runtime | 进程关闭 |
| `ActorMailboxInventory.removeMailboxesOfModule(module, timeout)` | 按类型 | 模块卸载实现 |
| `ActorSubjectOfflinePolicy` + `isSubjectRecyclable` | 按主体（单个） | 空闲回收 |

**缺失**：`closeScope(scope)` —— 按归属域批量关闭。

`ActorMailboxInventory` 已经有 `Map<String, ActorMailbox> mailboxMap` 与 `removeMailboxesOfModule`，新增「按 id 集合移除」是**增量**而不是重写。

### 2.5 命名三重冗余

| 现在的名字 | 实际语义 | 问题 |
|---|---|---|
| `ActorRuntimeProfile` | 执行资源池 | 「profile」在别处指配置档位，混淆 |
| `GLOBAL` / `SWORN` | 通用池 / 热点池 | `SWORN` 是业务词 |
| `ModuleActorEntry` | actor 类型入口 | 「module」不是模块化系统的 module |
| `ActorKey.module()` | actor 类型 | 同上 |
| `ActorKey.type()` | 类型内的变体 | 与 module 重叠 |
| `moduleMaxConcurrentTasks` | 类型的并发额度 | 名字说「模块」，实际是「类型」 |
| `ms_` 前缀 | 无 | 历史产品名，§十四·一 禁止 |

---

## 3. 目标模型：三层正交

### 3.1 ActorType（原 module）

**定义**：一种 actor 的声明单元。对应一个入口类（`ActorTypeEntry` 的子类）。

**决定**：

- actor 工厂（`actorFactoryOf`）
- 生命周期策略默认值（`mailboxLifecyclePolicyOf`）
- 邮箱参数默认值（`mailboxCapacityOf`）
- 归属域钩子（`scopeOf`）
- 诊断名（`actorId` 第一段）
- **所属 lane**

**不决定**：并发额度（默认由 lane 提供；只有显式声明 cap 的热点类型才有自己的额度）。

**约束**（保留现状）：

- 一个 `actorType` 只能由一个入口类登记（否则工厂被覆盖，`StatefulActorTypeEntry` 的类型断言不可信）；
- 入口必须是具名类，不能是匿名类/lambda；
- `actorType` 不含 `:`。

### 3.2 ActorLane

**定义**：一个独立的执行资源池。一个 lane = 一个 `ActorRuntime` 实例 = 一个窗口 + 一套调度器。

**三个 lane，语义固定**：

> **2026-12-10 变更**：lane 的**集合**现在可由下游代码扩展（`ActorLane.define(name, LanePolicy)`），
> 但**语义仍然只由代码决定**（配置不能改可丢性）。内置仍是下表三个；新增 lane 需要
> 「代码 define + 配置补一段 `<Lane>`」两件事同时做，缺一边都是启动期失败。
> 详见 `game-platform/actor-virtual/copilot-instructions.md` §三·二 与 `ActorLane` 的 javadoc。

| lane | 语义 | 消息可丢性 | 背压策略 | 典型成员 |
|---|---|---|---|---|
| `CRITICAL` | 关键路径，丢了就是事故 | **不可丢**（`MUST_CONSUME`） | 阻塞等待，不拒绝 | 登录、会话、支付、归属切换 |
| `NORMAL` | 常规业务 | 按消息声明 | 有界拒绝（邮箱满抛 `RejectedExecutionException`） | 用户、军团、区服功能 |
| `BEST_EFFORT` | 可丢/可重建 | **可丢**（`DISCARDABLE`） | 直接丢弃 | 压测驱动、统计采样、日志聚合 |

**为什么是三个而不是更多**：

- 每个 lane 一个独立 runtime，lane 越多，线程/调度器越多，内存与上下文切换成本线性上升；
- 三个覆盖了「不能丢 / 按需 / 可以丢」三种策略，第四种没有独立语义；
- 需要更多隔离时，用 lane 内的 type cap，而不是新开 lane。

**关键路径保护靠结构隔离，不靠调数字**：

- `CRITICAL` 有独立窗口，`NORMAL` 的热点吃不满它；
- `CRITICAL` 拒绝 `DISCARDABLE` 消息（提交期校验，直接抛），从机制上保证「关键消息不会因为某个标记写错而被丢」；
- `CRITICAL` 的背压是「等」而不是「拒」，因为拒绝关键请求比等待更糟。

### 3.3 ActorScope

**定义**：归属域。`(kind, id)` 二元组。

```java
public record ActorScope(String kind, long id) { }
```

**kind 的取值**（字符串，不是枚举——新增归属维度不该改框架）：

| kind | id | 用途 |
|---|---|---|
| `unit` | `ZoneResourceId` | 合服单元。切主时关闭该单元全部 actor |
| `guild` | `guildId` | 军团。军团解散时关闭 |
| `user` | `userId` | 用户。登出/换进程时关闭 |

**约束**：

- 一个 actor 最多属于一个 scope（声明式，创建时确定，之后不可变）；
- `scopeOf` 返回 `null` 表示不参与归属域（默认）；
- scope 只在**创建时**解析一次，之后不再查询（避免业务状态变化导致索引与声明不一致）。

**与 `ActorSubjectOfflinePolicy` 的关系**：后者是「单个主体是否可回收」，前者是「一个归属域下所有 actor 一起关闭」。两者正交：一个 actor 可以既有空闲回收策略，又属于某个 scope。

### 3.4 三者的组合规则

```
ActorKey.actorType  →  查登记表  →  ActorTypeEntry  →  lane（代码声明）
                                     ↓
                                  scopeOf(key)  →  ActorScope（或 null）
lane  →  LaneRuntime（window + 可选的 TypePermitGate）
ActorScope  →  ScopeIndex（scope → actorIds）
```

**三条硬规则**：

1. **lane 只能由代码声明，配置不能改**。理由：lane 决定可丢/不可丢语义。如果运维能把 `CRITICAL` 的类型挪进 `BEST_EFFORT`，关键消息就会被静默丢弃——这是语义破坏，不是调参。配置只能调**容量**（cap），不能调**语义**（lane）。
2. **cap 可以代码声明，也可以配置覆盖**；代码声明优先（沿用既有「代码写死的数字优先于配置」约定，避免「配置改了没生效」的幽灵）。
3. **scope 只能由代码声明**（`scopeOf` 钩子）。理由同 1：归属域决定销毁边界，不能由配置在运行期改变。

### 3.5 一张表：谁决定什么

| 决策 | 由谁决定 | 能否配置覆盖 |
|---|---|---|
| actor 属于哪个类型 | `ActorKey.actorType` + 入口类登记 | 否 |
| actor 属于哪个 lane | 入口类构造器 | **否** |
| lane 的窗口大小 | `<Lane window>` / `<Lane windowFactor>` | 是 |
| 类型的 cap | 入口类构造器 / `<Type cap>` | 是（代码优先） |
| actor 属于哪个 scope | `ActorTypeEntry.scopeOf` | **否** |
| 消息可丢性默认值 | lane | 消息级可覆盖（`CRITICAL` 除外） |
| 邮箱容量 | 入口类 / `<Lane mailboxCapacity>` | 是 |

---

## 4. 完整改造清单（不保留兼容）

> **执行原则**：一次性切换，不留 `@Deprecated` 别名、不保留旧 XML 节点解析、不保留旧方法重载。所有调用点在同一次改动里改完。
> 但**执行顺序**要保证每一步都能编译（见 §6）。

### 4.1 类型改名与新增

#### 4.1.1 新增 `ActorLane`

**新文件**：`game-platform/actor-virtual/src/main/java/com/zyd/game/actor/ActorLane.java`

```java
public enum ActorLane {
    /** 关键路径：不可丢消息，背压为等待。 */
    CRITICAL,
    /** 常规业务：按消息声明可丢性，背压为有界拒绝。 */
    NORMAL,
    /** 可丢/可重建：默认丢弃。 */
    BEST_EFFORT
}
```

javadoc 必须写清：每个 lane 对应一个独立 `ActorRuntime`；lane 决定 `ActorShutdownDisposition` 默认值；`CRITICAL` 拒绝 `DISCARDABLE` 消息。

**删除**：`ActorRuntimeProfile.java`（整个文件）。

**映射**（业务侧一次性改完，不保留旧枚举）：

| 旧 | 新 |
|---|---|
| `ActorRuntimeProfile.GLOBAL` | `ActorLane.NORMAL` |
| `ActorRuntimeProfile.SWORN` | `ActorLane.CRITICAL` |
| （无） | `ActorLane.BEST_EFFORT` |

#### 4.1.2 `ModuleActorEntry` → `ActorTypeEntry`

**改名文件**：`ModuleActorEntry.java` → `ActorTypeEntry.java`（`actor-pool` 同步）

**构造器签名（新）**：

```java
/** 不声明类型 cap：并发由 lane 提供。这是绝大多数类型的写法。 */
protected ActorTypeEntry(String actorType, ActorLane lane)

/** 声明类型 cap：只给实测热点用。cap 是「该类型在该 lane 内同时执行的消息数上限」。 */
protected ActorTypeEntry(String actorType, ActorLane lane, int cap)

/** 有状态入口的对应重载。 */
protected ActorTypeEntry(String actorType, ActorLane lane, Class<?> actorTypeClass)
protected ActorTypeEntry(String actorType, ActorLane lane, Class<?> actorTypeClass, int cap)
```

**删除**：

- `MODULE_PERMIT_FROM_CONFIG`（哨兵不再需要：不传 cap 就是 lane 共享）；
- 构造器里的 `resolvePermit` / `nearMissConfiguredModule` / `WARNED_NEAR_MISS_MODULE`（类型名不再用于额度查找，笔误告警改为「配置里的 `<Type name>` 没有对应类型」的启动期告警，见 §4.5）；
- `module` 字段 → `actorType` 字段。

**新增钩子**：

```java
/**
 * 本类型 actor 的归属域。返回 null 表示不参与归属域批量关闭。
 * <p>
 * 只在 actor 创建时调用一次，结果不可变。实现必须是非阻塞的纯查询
 * （在邮箱创建路径上同步执行，查库/RPC 会拖住创建）。
 */
protected ActorScope scopeOf(ActorKey actorKey) {
    return null;
}
```

**改名方法**：

| 旧 | 新 |
|---|---|
| `shutdownModule()` | `shutdownType()` |
| `requireActorType(key, expectedType)` | 保留（名字已经对了） |

#### 4.1.3 `StatefulModuleActorEntry` → `StatefulActorTypeEntry`

同 `actor-pool` 同步改名。构造器参数 `ActorRuntimeProfile` → `ActorLane`。

#### 4.1.4 `ActorKey` 语义

**保留三段编码**（`actorType:variant:id`），只改字段名与 javadoc 语义。保留理由见 §9.4（`variant` 承载 `feature` / `purpose` 这类动态字符串二级分类）。

| 旧 | 新 | 说明 |
|---|---|---|
| `ActorKey.of(module, type, id)` | `ActorKey.of(actorType, variant, id)` | 编码格式不变（仍三段） |
| `module()` | `actorType()` | 决定路由、lane、cap、生命周期 |
| `type()` | `variant()` | 类型内的字符串二级分类（`feature` / `purpose` / 固定值 `main`）；不参与路由与额度 |
| `SEPARATOR` | 保留 | |

**`variant` 的边界（必须写进 javadoc）**：

- 它是**字符串分类**，不能含 `:`；
- **不参与**路由（路由只看 `actorType`）、**不参与** lane 与 cap 决策；
- 参与日志定位与诊断；
- 之所以不用它做资源决策：`variant` 是动态的（活动 id、feature 名），按动态值分资源就是「新增类型必须配置」的老问题。

**业务侧迁移**：`ms_user:user:<id>` → `user:main:<id>`（见 §5 对照表）。

#### 4.1.5 permit 相关改名

| 旧 | 新 |
|---|---|
| `TypePermitGate` | `TypePermitGate`（只用于声明了 cap 的类型） |
| `ModulePermitStats` | `TypePermitStats` |
| `ModulePermitReporter` | `TypePermitReporter`（同时上报 lane window） |
| `ActorManager.modulePermit(...)` | `ActorManager.typePermit(actorType, cap)`（lane 无 gate，见 §4.4.2） |
| `ActorRuntimeStats.profile()` | `ActorRuntimeStats.lane()` |
| `ActorManager.moduleOf(actorId)` | `ActorManager.actorTypeOf(actorId)` |
| `registerModule` / `unregisterModule` | `registerType` / `unregisterType` |
| `ModuleRegistry.ModuleBinding` | `TypeRegistry.TypeBinding`（含 `lane` + `scopeResolver`） |
| `ActorRuntimeProfile`（全仓） | `ActorLane` |

### 4.2 删除清单（逐项）

| 删除项 | 位置 | 替代 |
|---|---|---|
| `ActorRuntimeProfile` 枚举 | `actor-virtual` + `actor-pool` | `ActorLane` |
| `<Global>` / `<Sworn>` 节点 | `actor_runtime.xml` 与解析器 | `<Lane name="..."/>` |
| `<Module>` 节点 | 同上 | `<Type name="..."/>` |
| `<Common moduleMaxConcurrentTasks>` | 同上 | `<Lane window>`（显式窗口） |
| `ActorRuntimeConfig.moduleMaxConcurrentTasks()` | `ActorRuntimeConfig` | `laneWindow(ActorLane)` |
| `ActorRuntimeConfig.moduleMaxConcurrentTasks(String)` | 同上 | `typeCap(String)`（返回 `OptionalInt`，未声明即空） |
| `ActorRuntimeConfig.modulePermitSource(String)` | 同上 | `typePermitSource(String)` |
| `ActorRuntimeConfig.modulePermitOverrides()` | 同上 | `typePermitOverrides()` |
| `ActorRuntimeConfig.profileConfig(profile)` | 同上 | `laneConfig(lane)` |
| `ActorRuntimeConfig.RuntimeProfileConfig` | 同上 | `LaneConfig` |
| `MODULE_PERMIT_FROM_CONFIG` | `ActorTypeEntry` | 不传 cap 即可 |
| `nearMissConfiguredModule` 与 `WARNED_NEAR_MISS_MODULE` | `ActorTypeEntry` | 启动期 `unmatchedTypes` 告警（§4.5） |
| `ms_` 前缀的 actorType | 业务侧 | 去前缀（§5） |

**不删除**（继续保留，但参数类型改为 `ActorLane`）：

- `ActorRuntimeMonitor.snapshot(lane)`
- `ActorRuntimeControl` 的运行时控制
- `ActorPermitExpansion` / `ActorPermitExpansionPolicy`（改为只作用于 lane gate，见 §4.6）
- `ActorLifecyclePolicy` / `ActorSubjectOfflinePolicy` / `isSubjectRecyclable`

### 4.3 配置 schema 新形态

**新文件形态**（`game-platform/engine/src/main/resources/actor/actor_runtime.xml`）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<ActorRuntimeConfig>
    <Common readyQueueCapacity="65536"/>

    <!-- 关键路径：不可丢。窗口显式给定，不随部署机核数变化。 -->
    <Lane name="CRITICAL"
          window="64"
          maxMessagesPerSchedule="24"
          mailboxCapacity="4096"/>

    <!-- 常规业务：窗口按核数自动推导（12 核 = 12 × 32 = 384）。 -->
    <Lane name="NORMAL"
          windowFactor="32"
          maxMessagesPerSchedule="24"/>

    <!-- 可丢/可重建：压测、采样。 -->
    <Lane name="BEST_EFFORT"
          window="32"
          maxMessagesPerSchedule="12"/>

    <!-- 没有 <Type>：user 走 NORMAL lane 共享。只有实测热点才写 <Type cap="..."/>。 -->
</ActorRuntimeConfig>
```

**规则**：

- `<Lane>` 的 `name` 必须是 `CRITICAL` / `NORMAL` / `BEST_EFFORT` 之一，未知名字启动期失败并给出候选名；
- 每个 lane 必须**恰好写一个**窗口来源：`window`（显式值）或 `windowFactor`（按核数自动推导）。两个都写、或都不写，都是启动期失败。
  理由：两者同时存在就必须定义优先级，而「哪个赢」在运维看来永远是谜；二选一让「这个 lane 的容量从哪来」是确定的。
- `window` 是「同时执行消息数上限」，与现状 `<Global maxConcurrentTasks>` 同义。它**不是**某个类型的额度——这一点是现状最大的命名坑（两个不同的东西都叫 `maxConcurrentTasks`）。
- `<Type>` 只允许两个属性：`name`、`cap`；`lane` **不允许**出现在配置里（§3.4 规则 1）；
- `<Type name>` 必须能在启动后对应到一个已登记的类型，否则启动期失败（不是 WARN——配置项没有对应实体，一定是笔误或代码删了没清配置）；
- 允许的 lane 属性：`window`、`windowFactor`、`maxMessagesPerSchedule`、`mailboxCapacity`、`lifecycle`（沿用 2026-12-04 Phase 2 的 5 个旋钮）。

**配置校验（新增/改写）**：

| 校验 | 失败时机 | 错误消息要求 |
|---|---|---|
| lane 名未知 | 解析期 | 列出候选名（编辑距离最近 3 个） |
| `window` 与 `windowFactor` 同时出现或都缺 | 解析期 | 指名 lane，并说明「二选一」 |
| `window < 1` 或 `windowFactor < 1` | 解析期 | 指名 lane + 实际值 |
| `Σ(有 cap 的 type) > 该 lane 的 window` | 登记期 | 列出该 lane 全部 cap 与总和、超出的量、建议值 |
| `<Type name>` 无对应类型 | 启动完成后首次汇总 | 列出全部未匹配的 type 名 |
| `CRITICAL` 类型声明了 `DISCARDABLE` 消息 | 提交期（首次） | 指名 actorType + 消息类型 |

**预算校验的新口径**：

```
对每个 lane：
  Σ(该 lane 下显式声明 cap 的 type) <= 该 lane 的 window
```

没声明 cap 的类型**不参与求和**——它们共享 lane 的剩余容量。这就是「新增类型零配置」的机制保证。

### 4.4 permit 模型

#### 4.4.1 lane 只有 window，没有 lane 级 gate

一个 lane = 一个 `ActorRuntime` = 一个 window（同时执行消息数上限）。**window 本身就是 lane 级的并发上限**，所以不需要再叠一层 lane 级 permit gate。

改造后只有两层：

```
提交消息
  → typeGate.acquire()（仅当该 type 声明了 cap）
  → runtime 的 window（ActorRuntime 内部现有机制，不变）
  → 执行
```

#### 4.4.2 为什么删掉 lane 级 gate（而不是把 `TypePermitGate` 升格）

实测数据：现状 `Common.moduleMaxConcurrentTasks=256`，而 window 在本机（12 核、`windowFactor=384`）是 `12 × 384 = 4608`。也就是说 **permit 上限（256）远小于 window（4608），permit 几乎从不生效**——真正限流的是 window。

`TypePermitGate` 的价值是「单类型上限」（防止一个热点类型吃满 window），这正是 `Type.cap` 要做的事。再给 lane 叠一层 gate，只是把 window 重说一遍，没有增加任何约束，却多一次信号量往返和一个需要扩容的额度。

**注意**：`Type.cap` 的 gate 必须保留现状 `TypePermitGate` 的**等待队列**实现（2026-12-07 Phase 3 的改动）——cap 值可能很小（例如 192），「拿不到就回队尾重投」会造成台阶式塌方。所以改名而不重写。

#### 4.4.3 默认路径零 gate

绝大多数类型不声明 cap，提交路径只有 window（现有机制，零新增开销）。这与「新增类型零配置」是同一件事的两面。

#### 4.4.4 扩容作用于 lane 的 window

`ActorPermitExpansionPolicy` 改为扩**该 lane 的 window**（`Semaphore.release(n)`）。理由：window 是 lane 的唯一上限，扩容它才有意义。

**必须有硬上限** `windowMax`（默认 `window × 4`）：没有上限的自动扩容等于把过载保护永久拆掉——一旦某次 denied 计数被误读，window 会被推到无限大，之后再也挡不住过载。超过 `windowMax` 只告警、不扩容。

**type cap 不支持扩容**：cap 是「热点限流」，扩容它等于取消限流。需要更多容量的类型，正确做法是调大 cap（配置）或换 lane（改代码）。

### 4.5 Scope 索引与 `closeScope`

#### 4.5.1 新增 `ActorScope`

`game-platform/actor-virtual/src/main/java/com/zyd/game/actor/ActorScope.java`：

```java
public record ActorScope(String kind, long id) {
    public ActorScope {
        if (kind == null || kind.isBlank()) {
            throw new IllegalArgumentException("scope kind must not be blank");
        }
        if (kind.indexOf(':') >= 0) {
            throw new IllegalArgumentException("scope kind must not contain ':'");
        }
    }
}
```

#### 4.5.2 新增 `ActorScopeIndex`（内部）

`game-platform/actor-virtual/src/main/java/com/zyd/game/actor/internal/ActorScopeIndex.java`

职责：

- `register(String actorId, ActorScope scope)`：在邮箱创建成功后调用；
- `unregister(String actorId)`：在邮箱摘除时调用（**所有**摘除路径）；
- `snapshot(ActorScope scope)`：返回该 scope 下的 actorId 快照；
- `markClosing(ActorScope)` / `isClosing(ActorScope)` / `clearClosing(ActorScope)`：防复活；
- `size()` / `describe()`：诊断。

**实现要点**：

- 内部两张表：`Map<ActorScope, Set<String>> byScope` 与 `Map<String, ActorScope> byActor`；
- 用 `ConcurrentHashMap` + `ConcurrentHashMap.newKeySet()`，不加锁；
- `markClosing` 用一个 `Set<ActorScope> closing`；
- **单点维护**：`register` 只在 `ActorRuntime` 的 `mailboxMap.computeIfAbsent` 成功分支调用一次；`unregister` 只在 `ActorMailboxInventory` 的移除方法里调用。**任何新增的摘除路径都必须经过 `ActorMailboxInventory`**——这条要写进 javadoc 并在 §7.3 有守卫用例。

#### 4.5.3 `scopeOf` 的解析路径

`TypeRegistry.TypeBinding` 增加一个字段：

```java
record TypeBinding(ActorLane lane,
                   ActorMailboxConfigResolver resolver,
                   Function<ActorKey, ActorScope> scopeResolver,
                   Class<?> entryType) { }
```

`ActorTypeEntry` 构造器登记时传 `this::scopeOf`（方法引用，不是取值——子类字段此刻还没初始化，与现状 `resolveMailboxConfig` 同理）。

创建邮箱时：

```java
ActorKey key = ActorKey.decode(actorId);
ActorScope scope = binding.scopeResolver().apply(key);
if (scope != null) {
    scopeIndex.register(actorId, scope);
}
```

#### 4.5.4 公开 API

在 `ActorManager` 与 `ActorTypeEntry` 上加：

```java
/**
 * 关闭某个归属域下的全部 actor。
 * <p>
 * 语义：
 * 1. 先把该 scope 标记为 closing —— 之后创建该 scope 的 actor 会被拒绝（防复活）；
 * 2. 向每个 actor 投递一条 Stop 消息，等待全部完成；
 * 3. 摘除邮箱；
 * 4. 清除 closing 标记。
 * <p>
 * 失败语义：超时的 actor 不摘除，返回已摘除数量并记 WARN；
 * 调用方（排空协调器）决定是否继续。绝不静默返回「成功」。
 *
 * @param scope      归属域
 * @param disposition 关闭时残留消息的处理方式
 * @param timeoutMs  等待每个 actor 完成 Stop 的上限
 * @return 实际摘除的 actor 数量
 */
public CompletableFuture<Integer> closeScope(ActorScope scope,
                                             ActorShutdownDisposition disposition,
                                             long timeoutMs)

/** 清除 closing 标记，允许该 scope 重新创建 actor（切回本机时调用）。 */
public void openScope(ActorScope scope)
```

`ActorTypeEntry` 侧提供便捷方法（按自己登记的类型查）：

```java
protected final CompletableFuture<Integer> closeScopeOf(ActorScope scope, long timeoutMs)
```

#### 4.5.5 业务侧：`ZoneScopeHandle` 托管 `ZoneResource`

`ZoneScopeHandle` 托管的是 **`ZoneResource`**（合服单元），不是 `Zone`（单个区服视图）。理由与两个 `isClosed()` 的语义差异见 §9.5。

```java
/** 业务持有合服单元的句柄。closeScope 后所有访问抛 IllegalStateException。 */
public final class ZoneScopeHandle {
    private final int unitId;
    private final ZoneResource resource;

    /** 每次取用都检查；关闭后抛，避免切主后继续读写旧单元。 */
    public ZoneResource resource() {
        if (resource.isClosed()) {
            throw new IllegalStateException("zone unit handed over: " + unitId);
        }
        return resource;
    }

    public int unitId() { return unitId; }

    /** 由 closeScope 调用；幂等。 */
    void close() { resource.close(); }
}
```

复用 `ZoneResource` 已有的 `close()` / `isClosed()`（`AtomicBoolean` CAS 置位），不新增状态。

**接入点（实测只有 2 处长期持有）**：

| 位置 | 改法 |
|---|---|
| `Zone.zoneResource` | 改持有 `ZoneScopeHandle`，委托方法走 `handle.resource()` |
| `ZoneOpenDayScheduler.NotifyZoneOpenDaysChangeTask` | 改为持有 `handle`（job 注销时释放） |
| `getZoneResource()` 的 4 处调用 | 改走 `Zone.getScopeHandle()` |

`DrainCoordinator` 在 `FLUSHED` 之后、`PlacementSwitchover` 在切换完成后：先 `handle.close()`，再 `closeScope(ActorScope("unit", unitId))`。

**顺序铁律**（与 §八·二 的 `DurabilityBarrier` 一致）：

```
DRAINING → 踢人 → 等 0 在线 → 刷库（FLUSHED） → handle.close() + closeScope → 切 epoch
```

**不能**先 `closeScope` 再刷库：actor 关闭后刷库拿不到内存状态，等于丢数据。

### 4.6 观测

新增/改写：

| 观测项 | 位置 | 内容 |
|---|---|---|
| lane 窗口与占用 | `TypePermitReporter` 周期上报（原 `ModulePermitReporter` 扩展） | lane 名、window、在途消息数、denied 次数 |
| type cap 占用 | 同上（仅对有 cap 的类型） | type 名、cap、已用、denied 次数 |
| scope 大小 | `ActorScopeIndex.describe()` | scope 数、总 actor 数、最大 scope 的 top 5 |
| `closeScope` 结果 | 每次调用记 INFO | scope、请求数、成功数、超时数、耗时 |

**判据**：`denied > 0` 且 lane 占用贴顶 → 调大 lane；`denied = 0` 且占用低 → 可调小；`denied > 0` 但 lane 占用低 → 查 type cap 是不是太小。

### 4.7 错误与告警

| 场景 | 级别 | 要求 |
|---|---|---|
| lane 名未知 | 启动失败 | 列候选名 |
| 缺 lane 容量 | 启动失败 | 指名 lane |
| type cap 总和超 lane | 启动失败 | 列全部 cap、总和、超出量 |
| `<Type>` 无对应类型 | 启动失败 | 列全部未匹配 |
| `CRITICAL` 收到 `DISCARDABLE` | 提交期抛异常 | 指名 actorType + 消息类 |
| `closeScope` 超时 | WARN | scope、超时 actor 数、剩余 id 前 10 个 |
| scope 已 closing 时创建 actor | 拒绝（抛 `RejectedExecutionException`） | 指名 scope + actorId |

---

## 5. 业务侧迁移对照表

**原则**：去掉 `ms_` 前缀，把冗余的 module/type 收敛成「actorType = 领域，variant = 子用途」。

| 入口类 | 现 `ActorKey.of(module, type, id)` | 新 | lane |
|---|---|---|---|
| `UserActorRuntime` | `ms_user:user:<userId>` | `user:main:<userId>` | `NORMAL` |
| `ZoneFeatureActorRuntime` | `ms_zone_feature:<feature>:<unitId>` | `zone_feature:<feature>:<unitId>` | `NORMAL` |
| `SessionRequestLane` | `ms_session:session:<sessionKey>` | `session:request:<sessionKey>` | `NORMAL`（**不是 CRITICAL**，见 §9.1：它承载全部会话请求） |
| `CrossActorDispatcher` | `<purpose>:shard:<groupIndex>` | `cross_activity:<purpose>:<groupIndex>` | `NORMAL` |
| `BenchDriverEntry` | `windowbench:load:<id>` | `windowbench:load:<id>`（不变） | `BEST_EFFORT` |
| `UserOnlineLifecycleEntry` | `demo_user_online:user:<userId>` | `demo_user_online:user:<userId>`（不变） | `NORMAL` |

**`CrossActorDispatcher` 的改法**（这是本次改造最直接的收益）：

- 旧：每个 `purpose` 一个 module（`ActorKey.of(purpose, "shard", groupIndex)`），为了拿到独立额度；
- 新：`actorType` 固定为 `cross_activity`，`purpose` 放 `variant`（`ActorKey.of("cross_activity", purpose, groupIndex)`）。额度由 `NORMAL` lane 提供，**新增活动零配置**。
- 如果某个活动确实是热点，给它写 `<Type name="cross_activity" cap="...">`——但 cap 是**整个 actorType** 的，不是 per-purpose 的。**这是有意的**：per-purpose 额度正是「新增类型必须配置」的来源。要 per-purpose 隔离，正确做法是把它拆成独立 `actorType`（`cross_activity_hot`），而不是回到 per-purpose module。

**`UserActorRuntime` 的 scope 声明**：

```java
@Override
protected ActorScope scopeOf(ActorKey key) {
    return new ActorScope("unit", zoneOf(key.id()));
}
```

`zoneOf(userId)` 是现成的「用户反解单元」查询（`unitIdOfUserAnywhere`）。**必须是非阻塞本地查询**（javadoc 约束），不能在创建路径上查库。

**`GuildActor`（未来）的 scope 声明**：

```java
@Override
protected ActorScope scopeOf(ActorKey key) {
    return new ActorScope("guild", key.id());
}
```

---

## 6. 执行顺序（每步可编译）

**一个批次内完成**（不保留兼容），但内部按下面顺序，保证每步 `mvn -B -pl <模块> test-compile` 通过。

### Step 0：基线

```powershell
mvn -B -pl actor-virtual,actor-pool test
mvn -B -pl mainserver test
```

记录基线数字（现状：`actor-virtual` 144 + `actor-pool` 对应用例；`mainserver` 957/0/27）。

### Step 1：引入 `ActorLane`，删除 `ActorRuntimeProfile`

- 新增 `ActorLane`；
- 全仓 `ActorRuntimeProfile` → `ActorLane`（`GLOBAL`→`NORMAL`、`SWORN`→`CRITICAL`）；
- 删除 `ActorRuntimeProfile.java`；
- `actor-virtual` 与 `actor-pool` **同步**；
- 更新 `ActorPublicApiSurfaceTest` 的冻结清单（`ActorRuntimeProfile` → `ActorLane`）。

**这一步行为完全不变**（只是改名），验收：两模块全量绿 + parity 绿。

### Step 2：`ModuleActorEntry` → `ActorTypeEntry`

- 改名文件与类；
- `MODULE_PERMIT_FROM_CONFIG` 删除，构造器改为「不传 cap = lane 共享」；
- `StatefulModuleActorEntry` → `StatefulActorTypeEntry`；
- 全仓 6 个生产入口 + 测试内的入口类改名；
- `shutdownModule` → `shutdownType`；
- 更新冻结清单。

**这一步行为仍然不变**（`MODULE_PERMIT_FROM_CONFIG` 的语义暂时等价于「lane 共享」，要等 Step 3 的 lane gate 就位才成立）。

> **中间态不发布**：本文档按「同一次改造、内部按步推进」处理。Step 2 与 Step 3 必须在同一个提交里完成，不允许把 Step 2 单独发布——否则「不传 cap」会退化成「额度为 0」（该类型全部消息永久阻塞）。这也是为什么**不保留兼容层**：兼容层要长期维护两条 permit 路径，而这次改造的目标正是把两条路径收敛成一条。

### Step 3：permit 从 type 上移到 lane

- **不新增** `LanePermitGate`：lane 的 window 本身就是 lane 级上限（见 §4.4.2）；
- 新增可选的 `TypePermitGate`（仅当类型声明 cap），复用现有 `TypePermitGate` 的等待队列实现；
- `ActorManager.typePermit(actorType, cap)`；
- 预算校验改为 `Σ(type cap) <= lane window`；
- `ActorPermitExpansionPolicy` 改为扩 lane 的 window，带 `windowMax` 硬上限（默认 `window × 4`）；
- `TypePermitGate` / `ModulePermitStats` / `ModulePermitReporter` 改名为 `TypePermitGate` / `TypePermitStats` / `TypePermitReporter`。

**验收**：新增一个不声明 cap 的测试类型，断言「零配置即可工作」；再断言「cap 总和超 lane 时登记期抛异常」。

### Step 4：配置解析新形态

- `ActorRuntimeConfigParser` 的 `allowedAttributes` 改为 `Common` / `Lane` / `Type`；
- 删除 `Global` / `Sworn` / `Module` 分支；
- `ActorRuntimeConfig` 的字段与公开方法改为 lane/type 口径；
- 三个 XML 文件（`engine` 主配置、`actor-virtual` 测试配置、`actor-pool` 测试配置）改写成新形态；
- 新增校验：lane 名、缺容量、cap 总和、`<Type>` 未匹配。

**验收**：`ActorRuntimeConfigTest` / `ActorRuntimeConfigUnknownKeyTest` 全绿；新增 4 条「必须启动失败」的用例。

### Step 5：Scope 索引与 `closeScope`

- 新增 `ActorScope`、`ActorScopeIndex`；
- `TypeRegistry.TypeBinding` 加 `scopeResolver`；
- `ActorTypeEntry.scopeOf` 钩子；
- `ActorManager.closeScope` / `openScope`；
- `ActorMailboxInventory.removeMailboxesOfIds(Collection<String>, long)`；
- 防复活：closing 时创建被拒绝。

**验收**：新增 6 条用例（见 §7.3）。

### Step 6：业务侧迁移

- 6 个生产入口按 §5 改；
- `UserActorRuntime` 实现 `scopeOf`；
- `DrainCoordinator` 在 `FLUSHED` 后调用 `closeScope`；
- `PlacementSwitchover` 切换后调用 `openScope`（新主）/ `closeScope`（旧主）；
- `ZoneScopeHandle` 落地并托管 `ZoneResource`；`Zone` / `ZoneOpenDayScheduler` / `getZoneResource()` 改走 handle；`DrainCoordinator` / `PlacementSwitchover` 在刷库之后调用 `handle.close()` 再 `closeScope`。

**验收**：`mainserver` 全量绿；`ops-toolkit` 全量绿；`crossserver` / `windowbench` / `engine-demo` 全量绿。

### Step 7：观测与文档

- `TypePermitReporter` 上报 lane window + type cap + scope 大小；
- `placement_info` 增加 scope 统计（actor 数、closing 状态）；
- 更新：`game-platform/docs/reference/user-guide.md`（配置键表、GM 命令）、`game-platform/docs/reference/development-index.md`、`game-platform/actor-virtual/copilot-instructions.md`、`game-platform/actor-pool/copilot-instructions.md`、`actor-key-rules.md`、`package-info.java`。

### Step 8：全量验收

见 §7.1。

---

## 7. 验收判据

### 7.1 命令

```powershell
# 1) 两模块全量（含 parity）
mvn -B -pl actor-virtual,actor-pool test

# 2) 下游模块
mvn -B -pl engine,mainserver,crossserver,windowbench,engine-demo test

# 3) ops
mvn -B -pl ops-toolkit test

# 4) javadoc（必须 clean，确认真的生成了 javadoc）
mvn -B -pl actor-virtual,actor-pool,engine,mainserver,crossserver,windowbench,engine-demo,ops-toolkit clean install -DskipTests
```

**判据**：第 4 条日志里必须看得到每个模块的 `javadoc:jar` 输出行；只看 `BUILD SUCCESS` 不算证据（增量构建会跳过 javadoc）。

### 7.2 预期数字

| 模块 | 基线 | 改造后 |
|---|---|---|
| `actor-virtual` | 144（两个 execution 相加） | ≥ 144 + 新增 |
| `actor-pool` | parity + 对应用例 | 与 virtual 对齐 |
| `mainserver` | 957 / 0 / 27 | ≥ 957（新增用例后增加） |
| `ops-toolkit` | 87 / 0 | ≥ 87 |

**注意**：抓用例数时按 `[INFO] Building <module>` 行做锚点，不要按 `Tests run:` 行序对模块（没有用例的模块不打印汇总行，会整体错位）。

### 7.3 敏感性验证清单（每条都必须做 1:1 验证）

| # | 守卫用例 | 注入的缺陷 | 期望 |
|---|---|---|---|
| 1 | `newTypeNeedsNoConfig` | 让不声明 cap 的类型也走 `typePermit` | 红（类型创建失败或 denied > 0） |
| 2 | `typeCapsMustFitLaneBudget` | 去掉预算校验 | 红（超预算不抛） |
| 3 | `unknownLaneNameFailsFast` | 未知 lane 名回落 NORMAL | 红（不抛） |
| 4 | `typeWithoutEntryFailsFast` | `<Type>` 未匹配只 WARN | 红（不抛） |
| 5 | `criticalLaneRejectsDiscardable` | 去掉 `CRITICAL` 的 disposition 校验 | 红（丢弃成功） |
| 6 | `closeScopeRemovesAllActorsOfScope` | `closeScope` 只摘第一个 | 红（数量不符） |
| 7 | `closeScopeRejectsNewActorWhileClosing` | 去掉 closing 检查 | 红（新 actor 创建成功） |
| 8 | `closeScopeKeepsIndexCleanAfterRemoval` | 摘除时不调 `unregister` | 红（索引残留） |
| 9 | `scopeOfIsResolvedOnceAtCreate` | 每次提交都查 `scopeOf` | 红（调用次数不符） |
| 10 | `actorTypeRenameDoesNotChangeEncoding` | 改 `SEPARATOR` 或段数 | 红（decode 失败） |
| 11 | `laneIsNotConfigurable` | 让 `<Type lane>` 生效 | 红（配置改 lane 成功） |
| 12 | `parityMaintainedAfterRename` | 只改 `actor-virtual` 不改 `actor-pool` | 红（parity 失败） |

### 7.4 手工验收（可选但推荐）

1. 启动 `RunEngine`，确认启动日志打印**每个已登记 lane** 的窗口（内置三个，加上下游自定义的）；
2. 执行 `placement_info`，确认 scope 统计出现；
3. 用 `PlacementSwitchover --dry-run` 走一遍，确认 DRAINING → FLUSHED → closeScope 的顺序正确。

---

## 8. 风险与边界

### 8.1 lane 数量必须克制

**硬约束**：lane 数量 ≤ 4。理由：每个 lane 一个独立 runtime（窗口 + 调度器 + 邮箱池），lane 越多，空闲资源越多、上下文切换越频繁。

**失效条件**：如果实测发现某个 lane 长期占用 < 10% 且没有排队，应该合并而不是新增。

### 8.2 `CRITICAL` 不放长耗时操作

`CRITICAL` 的背压是「等」，所以一个长耗时任务会阻塞整个关键路径。**约束**：`CRITICAL` lane 上的消息必须能在几毫秒内完成；任何 IO/远程调用都要异步化后投递到 `NORMAL`。

**判据**：`CRITICAL` lane 的 `maxMessagesPerSchedule` 要小（默认 24），让单个 actor 尽快让出。

### 8.3 跨 lane 不阻塞等待

`ModuleActorEntry` 的 javadoc 已有这条禁忌（不要在消息体里 `invoke(...).get()`）。跨 lane 更危险：`CRITICAL` 等 `NORMAL`，而 `NORMAL` 可能正在等 `CRITICAL` 的某个资源。

**约束**：跨 lane 一律用 `thenAccept` / `thenRun` 异步链，不阻塞。

### 8.4 scope 不可变

`scopeOf` 只在创建时调用一次。如果业务需要「actor 从一个 scope 迁到另一个」，正确做法是**销毁重建**，不是改 scope。

**理由**：可变 scope 会让索引与声明不一致，而索引是 `closeScope` 的唯一依据——不一致意味着漏关或多关。

### 8.5 防复活只在 `closing` 期间

`closeScope` 完成后会清除 `closing` 标记。之后同 scope 的 actor 可以重新创建——这是有意的（单元切回本机时需要重建 actor）。如果业务需要「永久禁止」，由业务侧自己维护一个「已切走」集合，框架不代管。

### 8.6 索引内存

`ActorScopeIndex` 为每个 actor 存两条记录（`scope→ids`、`actor→scope`）。按现状规模（单进程万级 actor）内存可忽略。**失效条件**：如果单进程 actor 数进入十万级，需要改成「只存 `actor→scope`，`closeScope` 时全表扫描」——代价是 `closeScope` 变慢，但内存减半。

### 8.7 与 `ActorSubjectOfflinePolicy` 的交互

一个 actor 可能同时：
- 有 `ActorSubjectOfflinePolicy`（空闲可回收）；
- 属于某个 scope（切主时强制关闭）。

两者的优先级：**`closeScope` 优先**。`closeScope` 不等空闲，直接投递 Stop。

---

## 9. 决策记录（2026-12-09 已定）

| # | 决策 | 结论 | 依据 |
|---|---|---|---|
| 1 | `CRITICAL` 收哪些类型 | **空 lane**：只建池，不放类型。第一个进入者必须是资损或控制面路径 | §9.1 |
| 2 | 各 lane 窗口取值 | `CRITICAL window=64`、`NORMAL windowFactor=32`、`BEST_EFFORT window=32`；`user` 不设 cap | §9.2（含 12 核实测） |
| 3 | scope kind 命名 | `unit` / `guild` / `user`；类名 `ZoneResource` → `ZoneUnit` 同期执行（§10） | §9.3 |
| 4 | `variant` 段 | **保留三段**：`variant` 承载字符串二级分类（`feature` / `purpose`）；删除需要发明 `feature → long` 编码方案 | §9.4 |
| 5 | `ZoneResource` 托管 | **本期落地**：`ZoneScopeHandle` 托管 `ZoneResource`（不是 `Zone`） | §9.5 |

### 9.1 `CRITICAL` 收哪些类型

**先澄清 `placement` 是什么**：`placement` 指「合服单元的归属」——哪个进程持有哪个 `ZoneResource`。已落地的代码在 `zone/placement/` 包：

| 类 | 作用 |
|---|---|
| `PlacementRuntime` | 归属快照 + 决策（`ALLOW` / `MIGRATING` / `NOT_OWNER`） |
| `DrainCoordinator` | 排空：踢人 → 等 0 在线 → 刷库 → 上报 `FLUSHED` |
| `PlacementSwitchover`（ops） | 手工切主命令 |

**它目前不是 actor 类型**：`DrainCoordinator` 是 1 秒 tick 的定时任务，`placement_info` 是管理命令。所以「把 placement 放进 CRITICAL」当前没有对应的 actor。

**现有 actor 类型与关键性**：

| 类型 | 承载 | 量级 | 丢了会怎样 | 能进 CRITICAL 吗 |
|---|---|---|---|---|
| `session`（`SessionRequestLane`） | **全部**会话请求串行化 | 最大 | 请求无响应 | **不能**：量太大，进去会让背压失效 |
| `user`（`UserActorRuntime`） | 用户状态与操作 | 大（每在线用户 1 个） | 操作丢失，可重试 | 不能：量大 |
| `zone_feature` | 区服功能（排行等） | 中 | 功能数据不一致 | 不能：可补偿 |
| `cross_activity` | 跨服活动 | 小 | 活动数据不一致 | 不必：低频且可补偿 |
| `windowbench` / `demo_user_online` | 压测/演示 | 小 | 无 | 不必：可丢 |

**结论：现在没有任何现成类型适合 CRITICAL。** 所以三个候选的区别是「谁进入这个池」：

| 候选 | 进入 CRITICAL 的类型 | 收益 | 代价 |
|---|---|---|---|
| ①（**采用**） | 无（空 lane） | 验证 lane 机制；不引入错误语义 | 一个 runtime 空转（成本：几十 KB + 一个调度器） |
| ② | 未来新建的 `placement` actor | 切主消息不丢、不被业务挤 | 要把 `DrainCoordinator` 改成 actor；切主一天几次，tick 已够 |
| ③ | `placement` + `payment` | 覆盖资损路径 | `payment` 不存在，属于为未来设计 |

**为什么选 ①**：②③ 都需要先新建 actor 类型，而现在没有需求驱动。空 lane 的成本可以忽略（虚拟线程 runtime 没有常驻线程池），先把它建好，等真正的关键路径 actor 出现时直接声明 `lane=CRITICAL` 即可。

**进入判据（三条同时满足才放）**：量占比 < 5%、延迟敏感、丢了是事故（资损 / 数据不一致 / 无法补偿）。

### 9.2 各 lane 窗口取值

**实测（2026-12-09，本机 12 核 / JDK 25 / 空消息体）**

命令：

```powershell
java -cp "actor-virtual\target\classes;actor-virtual\target\test-classes;<slf4j>" `
  com.zyd.game.actor.internal.ActorThroughputBench `
  --mode=spread --actors=512 --drivers=4 --seconds=3 --repeat=3 --window=<W>
```

| window | 中位吞吐 | 相对峰值 |
|---|---|---|
| 4 | 0.89 M/s | **-25%**（窗口不足，CPU 用不满） |
| 8 | 1.28 M/s | 峰值 |
| 12 | 1.13 M/s | 噪声内 |
| 16 | 1.18 M/s | 噪声内 |
| 32 | 1.08 M/s | 噪声内 |
| 64~2048 | 1.07~1.41 M/s | 平坦 |

**读法**：`window >= 8`（约 0.67 × 核数）就达到峰值吞吐；再往上加不提升吞吐，只增加排队与内存占用。**window 不是吞吐旋钮，是过载保护线。**

**为什么不能直接用这张表定生产值**：bench 的消息体是空的，真实消息体有内存读写与少量 DB/Redis IO。IO 等待期间虚拟线程会 park，需要更多 window 来保持 CPU 饱和。所以生产值要在峰值倍数上留余量。

**取值（已定）**

| lane | 值 | 12 核时 | 理由 |
|---|---|---|---|
| `CRITICAL` | `window="64"` 显式 | 64 | 关键路径量小；固定值保证行为不随部署机变化 |
| `NORMAL` | `windowFactor="32"` | 384 | 峰值的 32 倍，覆盖 IO 抖动；大机器自动放大 |
| `BEST_EFFORT` | `window="32"` 显式 | 32 | 可丢消息不值得占 CPU，小窗口 + 快丢 |

`user` **不设 cap**：它是 NORMAL 的主体业务，应该能用满 lane。cap 只留给「热点但非主体」的类型。

**按核数快速选**：`NORMAL window = 核数 × 32`

| 核数 | 1 | 2 | 4 | 8 | 12 | 16 | 32 |
|---|---|---|---|---|---|---|---|
| NORMAL window | 32 | 64 | 128 | 256 | 384 | 512 | 1024 |

（`windowFactor=32` 就是这个表；不用手算，配置写 `windowFactor="32"` 即可。）

**上线后的判据（比公式更可靠）**

| 观测 | 含义 | 动作 |
|---|---|---|
| `denied > 0` 且 window 占用贴顶 | window 不够 | 调大 `windowFactor`（每次 +8） |
| `denied = 0` 且占用 < 50% | window 偏大 | 可调小，但收益只是内存 |
| `denied > 0` 但 window 占用低 | 瓶颈在 type cap 或下游 | 查 cap 与下游延迟，不要动 window |
| 延迟高、`denied = 0`、占用贴顶 | 下游到顶 | 查 DB/Redis/跨服，window 不是原因 |

**约束**：每个 lane 的 `window >= Σ(该 lane 的 cap)`，否则启动失败（§4.3 校验表）。

### 9.3 scope kind 命名

**`guild` 是什么**：军团/公会——游戏里玩家的组织。它是 `ActorScope` 的第二个维度：军团解散时，要把该军团下所有 actor（`GuildActor`、成员的「个人军团状态」actor）一起关闭。`user` 维度用于登出/换进程时关闭该用户的全部 actor。

**三个词的实际含义**：

| 词 | 现状指什么 | 代码证据 |
|---|---|---|
| `Zone` | **单个区服** | `Zone.getZoneId()`、`ZoneConfig` |
| `ZoneResource` | **合服单元**（多个区的集合） | javadoc 第一行：「一个合服单元（`ZoneResource`）的运行时对象」 |
| `unit` | 合服单元 | `UnitPlacement`、`unitId`、`unitIdToNodeId()`、DB 表 `game_unit_lease` |

**命名决策**：统一到 **`unit`**，`kind` 取值 `unit` / `guild` / `user`。

理由：

1. `ZoneResource` 自己的 javadoc 就说它是「合服单元」——`Resource` 是技术词（资源对象），不是业务实体名；
2. `Zone` 已经被「单个区」占用，**不能**用 `zone` 表示合服单元（这是候选 ② 最致命的问题：`zone` 会被读成单个区）；
3. DB 表 `game_unit_lease`、`UnitPlacement`、`unitId` 已经在用 `unit`——`kind=unit` 是「让数据跟数据一致」；
4. 类的重命名（`ZoneResource` → `ZoneUnit`）**已同意执行**，但作为独立任务放在 Actor 改造之前（纯机械改名，见 §10），因为它会触碰 70+ 文件，必须避开并行改动。

**本期落地**：`ActorScope` 的 javadoc 写明「`kind=unit` 的 `id` 就是 `ZoneUnitId`」；`ZoneResource` → `ZoneUnit` 的重命名清单与判据见 §10。

### 9.4 `variant` 段：保留

**决策**：**保留三段** `actorType:variant:id`，`variant` 的语义定为「同一个入口类下的字符串数据分区」。

#### 9.4.1 最直白的解释

**一句话**：`variant` 是「同一个入口类下的不同数据分区」。之所以需要它，是因为 `ActorKey` 只有一个 `long id`，而有些业务需要**两个维度**才能定位一个 actor。

**真实例子（`ZoneFeatureActorRuntime`）**：一个 `(unitId, feature)` 一个 actor。

```java
zone_feature:boss:70     // 单元 70 的世界 Boss
zone_feature:rank:70     // 单元 70 的排行榜
zone_feature:boss:71     // 单元 71 的世界 Boss
```

| 段 | 值 | 回答的问题 |
|---|---|---|
| `actorType` | `zone_feature` | 用**哪个入口类**（工厂、lane、cap、生命周期） |
| `variant` | `boss` / `rank` | 同一个入口类下的**哪种功能** |
| `id` | `70` / `71` | 哪个**单元** |

**如果删掉 `variant`**：

```java
zone_feature:70     // 单元 70 的所有功能挤进同一个 actor
```

后果：世界 Boss 结算跑 500ms 时，排行榜、拍卖行全部排队等 500ms。这正是 `ZoneFeatureActorRuntime` javadoc 里写的「必须按 feature 拆，而不是一个单元一条队列」。

**类比数据库复合主键**：

| | 数据库 | ActorKey |
|---|---|---|
| 复合键 | `(unitId, feature)` | `(actorType, variant, id)` |
| 字符串列 | `feature` | `variant` |
| 数字列 | `unitId` | `id` |

数据库里 `(70, 'boss')` 与 `(70, 'rank')` 是两行；ActorKey 里 `zone_feature:boss:70` 与 `zone_feature:rank:70` 是两个 actor（两个邮箱、两条串行队列）。

**为什么不用 `zone_feature_boss` 当 `actorType`**：`actorType` 决定 lane、cap、生命周期。如果每个 feature 一个 actorType，`zone_feature` 整体的 cap 就配不了（要配几十个 `<Type>`），而且 feature 是业务动态增加的（新玩法 = 新 feature），actorType 会随玩法数量膨胀。`actorType` 应该按「共享资源的粒度」划分，不该按「数据分区」划分。

**那 `user:main:10086` 的 `main` 是什么**：固定占位值。`user` 不需要分区，但编码统一三段，所以填 `main`。代价是多 5 个字符，收益是所有 actorId 都是三段、`decode` 规则唯一。

#### 9.4.2 为什么删除不可行

最初判断「`variant` 没有功能作用」只看 `SessionRequestLane`（固定 `session`）和 `CrossActorDispatcher`（固定 `shard`），确实是纯诊断信息。但 `ZoneFeatureActorRuntime` 的 `feature` 是**动态字符串**：

```java
// 一个 (unitId, feature) 一个 actor；feature 不能为空
// 世界 Boss / 排行榜 / 拍卖行 各是一个 feature
return ActorKey.of(MODULE, feature, unitId);
```

删掉 `variant` 后 `feature` 没有位置，只能：

| 替代 | 代价 |
|---|---|
| `feature → int` 注册表 | 新状态、新失败模式（注册表不一致、重启后 code 漂移、多进程不一致） |
| `feature.hashCode()` | 碰撞会静默把两个功能合并到同一 actor，且不同 JVM 版本哈希可能不同 |
| 拼进 `actorType` | 回到「动态 module」，正是这次要消灭的 |

**三种都比保留 `variant` 更糟**，所以补充考虑破坏面后，决策是**保留**。

**`variant` 的正确用法（这次要改的）**：

| 类型 | 旧 | 新 | `variant` 承载 |
|---|---|---|---|
| `UserActorRuntime` | `ms_user:user:<id>` | `user:main:<id>` | 固定 `main`（消除 module/type 冗余） |
| `ZoneFeatureActorRuntime` | `ms_zone_feature:<feature>:<unitId>` | `zone_feature:<feature>:<unitId>` | 动态 `feature`（世界 Boss / 排行榜 / 拍卖行） |
| `SessionRequestLane` | `ms_session:session:<key>` | `session:request:<key>` | 固定 `request` |
| `CrossActorDispatcher` | `<purpose>:shard:<idx>` | `cross_activity:<purpose>:<idx>` | 动态 `purpose`（活动类型）——**修掉「每个 purpose 一个 module」** |
| `BenchDriverEntry` | `windowbench:load:<id>` | `windowbench:load:<id>`（不变） | 固定 `load` |
| `UserOnlineLifecycleEntry` | `demo_user_online:user:<userId>` | `demo_user_online:user:<userId>`（不变） | 固定 `user` |

**`CrossActorDispatcher` 的收益（这次改造最直接的一处）**：旧实现「每个 `purpose` 一个 module」，因为 module 是额度键。新实现 `actorType` 固定为 `cross_activity`，`purpose` 放 `variant`——额度由 lane 提供，新增活动**零配置**。热点活动要隔离时，写 `<Type name="cross_activity" cap="...">`（整个类型的 cap），或把它拆成独立 `actorType`，而不是回到 per-purpose module。

**约束（写进 `ActorKey` 的 javadoc）**：`variant` 是**字符串**，不能含 `:`；它是「类型内的分类」，不参与路由（路由只看 `actorType`），但参与日志定位与诊断。**不要**把 `variant` 用于额度或 lane 决策——那些只看 `actorType`。

### 9.5 `ZoneResource` 托管：本期落地

**先澄清两个类的分工**：

| 类 | 是什么 | 生命周期 | 谁持有 |
|---|---|---|---|
| `Zone` | **单个区服**的视图（`getZoneId`、`login`/`logout` 委托） | 随区服加载/卸载 | `ZoneManager` |
| `ZoneResource` | **合服单元**的运行时对象（配置快照、库/Redis 连接、在线表） | 随单元加载/卸载 | `ZoneManager` + `Zone` |

**`ZoneScopeHandle` 控制的是 `ZoneResource`，不是 `Zone`**：业务真正长期引用的是 `ZoneResource`（它持有连接与在线表），`Zone` 只是一个按 `zoneId` 过滤的视图。所以托管的对象是 `ZoneResource`。

**已有能力**：`ZoneResource` 自带 `close()` / `isClosed()`（`AtomicBoolean` CAS 置位），语义是「本进程不再持有该单元」，正是我们要的失效标记。

**陷阱：两个 `isClosed()` 语义不同**

| 方法 | 语义 | 能用作失效判断吗 |
|---|---|---|
| `Zone.isClosed()` | 本区登录的在线用户已清空（`getOnlineUserCount() <= 0`） | **不能**：空区服恒为 true |
| `ZoneResource.isClosed()` | 本进程已不再持有该单元（CAS 置位） | **能** |

**决策：本期落地 `ZoneScopeHandle`，托管 `ZoneResource`**

```java
/** 业务持有合服单元的句柄。closeScope 后所有访问抛 IllegalStateException。 */
public final class ZoneScopeHandle {
    private final int unitId;
    private final ZoneResource resource;

    /** 每次取用都检查；关闭后抛，避免切主后继续读写旧单元。 */
    public ZoneResource resource() {
        if (resource.isClosed()) {
            throw new IllegalStateException("zone unit handed over: " + unitId);
        }
        return resource;
    }

    public int unitId() { return unitId; }

    /** 由 closeScope 调用；幂等。 */
    void close() { resource.close(); }
}
```

**接入点（实测只有 2 处长期持有）**：

| 位置 | 改法 |
|---|---|
| `Zone.zoneResource` | 改持有 `ZoneScopeHandle`，委托方法走 `handle.resource()` |
| `ZoneOpenDayScheduler.NotifyZoneOpenDaysChangeTask` | 改为持有 `handle`（job 注销时释放） |
| `getZoneResource()` 的 4 处调用 | 改走 `Zone.getScopeHandle()` |

**与 `closeScope` 的配合**：`ActorScope("unit", unitId)` 与 `ZoneScopeHandle` 是同一个归属域的两个出口——`closeScope` 关 actor，`handle.close()` 关 `ZoneResource`。两者必须在同一步完成：

```
DRAINING → 踢人 → 等 0 在线 → 刷库（FLUSHED）
        → handle.close()（置 ZoneResource.isClosed）
        → closeScope(ActorScope("unit", unitId))
        → 切 epoch
```

**不能**先关 actor 再刷库：actor 关闭后刷库拿不到内存状态，等于丢数据。

---

## 10. `ZoneResource` → `ZoneUnit` 重命名（独立任务）

### 10.1 为什么单独做，且为什么先做

`ZoneResource` 的 javadoc 第一行就是「一个合服单元（`ZoneResource`）的运行时对象」——名字与语义不符。统一到 `ZoneUnit` 之后：

- `ActorScope("unit", ...)` 与类名一致，不用再解释「unit 就是 ZoneResourceId」；
- `UnitPlacement`、`unitId`、`game_unit_lease`、`ZoneUnit` 四个地方说的是同一个词。

**建议在 Actor 改造之前做**（Step 0.5）：纯机械改名、行为零变化，且能让 actor 改造的代码与 javadoc 直接写 `ZoneUnit`，避免文档二次修改。

**前提**：执行时不能有并行 agent 正在改同一批文件（当前仓库有 crossserver / mail / observation / actor permit 的并行改动）。重命名会触碰 70+ 文件，与并行改动冲突的代价很高。

### 10.2 范围（2026-12-09 实测，区分大小写）

| 标识符 | 命中 | 文件 | 分布 |
|---|---|---|---|
| `ZoneResource`（类名） | 262 | 70 | mainserver 171 / docs 55 / db 19 / server-rpc 14 / misc 2 / ops 1 |
| `zoneResource`（字段/变量） | 36 | 6 | mainserver |
| `ZoneResourceConfig` | 143 | 32 | mainserver / db / docs |
| `ZoneResourceId`（方法/参数名） | 73 | 25 | mainserver / server-rpc / db |
| `getZoneResourceId()` | 50 | 19 | mainserver / server-rpc |
| `ZoneResourceDefinition`（misc） | 46 | 14 | misc / mainserver(test) |

### 10.3 改名映射

| 旧 | 新 | 备注 |
|---|---|---|
| `ZoneResource`（类） | `ZoneUnit` | 文件名同步 |
| `ZoneResourceConfig` | `ZoneUnitConfig` | 读的 DB 表同步改名 `zoneunit`（2026-12-10，见 §10.4） |
| `ZoneResourceDefinition` | `ZoneUnitDefinition` | misc 模块的目录定义 |
| `ZoneResourceId`（方法/参数名） | `ZoneUnitId` | 不是类型，是命名 |
| `getZoneResourceId()` | `getZoneUnitId()` | 调用点同步 |
| `zoneResource`（字段/变量） | `zoneUnit` | IDE 重构会改局部变量；字段要单独确认 |
| `resourceId`（`ZoneUnitDefinition` 的字段） | `unitId` | **需单独确认**：可能与其他 `resourceId` 撞名，先 grep 再改 |

### 10.4 不参与改名（重要边界）

**2026-12-10 修订**：本节原先写的是「DB 表 `ZoneResource` / 列 `ZoneResourceId` 不参与改名（外部契约）」。
用户当场推翻了这一条，理由如下（这一条现在是**已执行**的决定，不是待讨论项）：

- **「外部契约」这个理由不成立**：`zoneconfig` / `zoneresource` / `zonemergerecord` 这三张表由
  `game-platform/db/schema/05-resource.schema.sql` **自己建**（2026-12-02 起不再依赖 `server/db/**` 的迁移链），
  改名只影响本工程与部署方，不存在「改别人的仓库」。
- **留下不一致的代价比改名高**：改完 Java 侧之后，同一行代码里出现
  `zone.getZoneUnit().getZoneUnitId()` 配 `rs.getInt("ZoneResourceId")`，
  读的人必须先证明「这两个名字指同一列」，而证明依据只存在于某个人的记忆里。
  这种「靠记忆对齐」的命名在下次改结构时必然出错（实例：2026-12-10 机械改名时
  `\bZoneResource\b` 把 SQL 字符串一起改成了 `ZoneUnit`，编译不报错、运行时才炸 ——
  正是因为代码里没有任何地方能区分「Java 名」与「DB 名」）。
- **一次性成本可控**：已有库执行 `db/history/2026-12-10/99-rename-zone-resource-to-zone-unit.sql`
  （`RENAME TABLE` + `CHANGE COLUMN`，每步有 `information_schema` 守卫，可重复执行）。

**仍然不参与改名**（这些是真正与「合服单元」无关的东西）：

| 项 | 原因 |
|---|---|
| `resourceDb` / `ResourceDbInitializer` / 库名 `resource` | 指「资源库连接」，里面还有 `resourceconf` / `logicdbsource` 等与合服单元无关的表 |
| `misc.zone.ZoneDefinition` | 单个区的定义，不是合服单元 |
| `ZoneResourcePropKey`（140 常量） | 属性 key 的**字符串值**是持久化标识（Redis/DB 里已存在的 key），改类名无收益、改常量值会丢数据 |
| `GlobalZoneResource` 等已删除的旧类型（只在 javadoc 的 `{@code}` 里被提到） | 描述的是已删代码的历史形态，改成新名等于伪造历史 |

**结果**：Java 侧与 DB 侧统一叫 `ZoneUnit` / `ZoneUnitId`（表 `zoneunit`），
`game_unit_lease` / `UnitPlacement` / `unitId` / `ActorScope("unit", ...)` 说的是同一个词。
判据：`Get-ChildItem -Recurse game-platform -Include *.java,*.sql,*.md | Select-String 'ZoneResource|zoneresource'`
在 `target/`、`results/` 与历史快照文档之外应为 0。

### 10.5 执行方式：禁止 `Get-Content` + `Set-Content` / sed

**2026-12-10 实际执行**：用 IDE Rename 改不动的批量改名（`ZoneResourceId` 52 处、`ZoneResource` 77 处、
`zoneResourceId` 90 处跨 40+ 文件）改用了一个一次性 Java 工具（严格 UTF-8 解码 + 正则替换 +
**命中数断言**，`expected < 0` 时只干跑不写盘），每次替换前先干跑拿到总数，替换时断言实际命中等于预期，
不相等就抛。理由：IDE Rename 一次只处理一个符号，而这个改名要同时覆盖驼峰 / 全大写 / `get` 前缀三种形态，
漏一种就留下半改状态（仓库约定「改名必须同时处理大小写变体」）。

**仍然禁止** `Get-Content` + `Set-Content` 与 sed 批量替换：仓库里已有两次实测事故
（UTF-8 中文被 `Get-Content` 按 ANSI 解码后写回、嵌套数组把 `s`→`e` 做成了字符级替换）。

**这个工具唯一的失效模式**（本轮踩到，代价是一次编译期看不出的自伤）：
`\bZoneResource\b` **分不清「Java 类名」与「SQL 字符串里的表名 / JDBC 列标签」**。
第一次跑完编译全绿，因为 `SELECT * FROM ZoneUnit` 只是一个字符串；运行时才炸。
所以改名之后必须单独核对 SQL 与列标签，不能只看编译通过 —— 判据见 §10.4 末尾那条 grep。

### 10.6 顺序与判据

| 步 | 动作 | 判据 |
|---|---|---|
| 1 | `ZoneResourceDefinition` → `ZoneUnitDefinition`（misc，无下游） | `mvn -B -pl misc test-compile` 退出码 0 |
| 2 | `ZoneResourceConfig` → `ZoneUnitConfig` | `mvn -B -pl mainserver test-compile` 退出码 0 |
| 3 | `ZoneResource` → `ZoneUnit`（核心类，IDE 改所有引用） | 同上 |
| 4 | `getZoneResourceId()` → `getZoneUnitId()` | 同上 |
| 5 | `ZoneResourceId` → `ZoneUnitId`（参数/局部变量） | 同上 |
| 6 | `zoneResource` → `zoneUnit`（字段/变量） | 同上 |
| 7 | 文档（docs 55 处、db 注释 19 处） | 按 UTF-8 严格解码验收，`0xFFFD` 计数为 0 |

**最终判据**（2026-12-10 修订：DB 侧也改名，所以四处都应为 0）：

```powershell
# Java / SQL / 当前状态文档都应为 0（target/ 与历史快照文档除外）
Get-ChildItem -Recurse -File game-platform -Include *.java,*.sql,*.md |
  Where-Object { $_.FullName -notmatch '\\target\\' -and $_.FullName -notmatch '\\results\\' } |
  Select-String 'ZoneResource|zoneresource|zoneResource' -CaseSensitive
# 全量
mvn -B -pl mainserver,misc,server-rpc,ops-toolkit test
mvn -B -pl mainserver,misc,server-rpc,ops-toolkit clean install -DskipTests   # 含 javadoc
```

### 10.7 与 Actor 改造的先后

**先重命名，再 Actor 改造**。理由：

- 重命名是纯机械改名，行为零变化，出问题容易定位；
- Actor 改造要写 `ActorScope("unit", ...)` 与 `ZoneScopeHandle` 的 javadoc，先改能让它们直接引用 `ZoneUnit`；
- 反过来先做 Actor 改造，则文档与代码里会同时出现 `ZoneResource` 与 `ZoneUnit`，增加一轮返工。

---

## 附录 A：术语表

| 术语 | 定义 | 不是什么 |
|---|---|---|
| **ActorType** | 一种 actor 的声明单元，对应一个入口类 | 不是 Maven 模块、不是 JPMS 模块、不是 Java 包 |
| **ActorLane** | 执行资源池，一个 lane = 一个独立 runtime | 不是配置档位、不是线程池别名 |
| **ActorScope** | 归属域 `(kind, id)`，用于批量关闭 | 不是用户会话、不是权限范围 |
| **variant** | 同一 actorType 下的字符串数据分区（如 `feature`、`purpose`） | 不是资源分组、不参与 lane/cap 决策 |
| **cap** | 某个 type 在 lane 内的并发上限 | 不是 lane 容量 |
| **窗口** | 一个 lane 同时在执行的消息数上限 | 不是队列容量（队列是 `readyQueueCapacity`） |
| **permit** | 执行许可，acquire 后才能跑一条消息 | 不是消息本身 |

## 附录 B：`ActorScope` 为什么这次可以回来

2026-09-24 删除 `ActorScope` / `ActorLifecycleRules` / `ActorSubjectAlive` 的理由是：

> 它们服务的是「跨模块复用同一维度规则」这个**还没有使用者**的能力。

当时的判断是对的：没有真实调用方，多一个注册表就多一份要维护的状态。

**这次不同**：归属切换（P0–P1c）已经落地，`DrainCoordinator` 与 `PlacementSwitchover` 需要「切主后关闭该单元全部 actor」这个动作。这是**真实使用者**，而且：

- 逐个注册标记会漏（用户明确指出）；
- 从 key 推导不可靠（用户明确指出）；
- 显式 `scopeOf` 钩子 + 索引，是「声明式 + 零维护」的最小形态。

**但不要顺手把 `ActorSubjectAlive` 也带回来**：主体在线表仍然没有使用者（在线判断由 `UserService` 提供，且必须非阻塞本地查询）。本文档只引入 `ActorScope` + 索引，不引入在线表。

## 附录 C：与 2026-12-04 文档的边界（避免两份漂移）

| 问题 | 2026-12-04 文档 | 本文档 |
|---|---|---|
| 配置项太多 | Phase 2 已精简到 5 个旋钮 | 不重复，只在「旋钮归属」上改 |
| 并发正确性 | Phase 1 已修 | 不涉及 |
| 调度公平性 | Phase 3 已改 | 不涉及 |
| 关键模块保护 | 未解决 | **本文档 §3.2** |
| 新增类型零配置 | 未解决 | **本文档 §4.4** |
| 命名迷惑 | 未解决 | **本文档 §4.1 / §4.2** |
| 按归属域批量关闭 | 未解决 | **本文档 §4.5** |

**维护规则**：本文档落地后，2026-12-04 文档里的配置示例与 lane/type 相关的段落要加一行「已被 `actor-lane-and-scope-refactor-2026-12-09.md` 取代」，避免两份文档给出不同的配置形态。同一件事只写一处。
