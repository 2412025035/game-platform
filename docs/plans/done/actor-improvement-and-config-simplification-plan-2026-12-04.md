# Actor 基础设施改进与配置精简实施规划（方案 B）

> **⚠️ 配置形态已被取代（2026-12-09）**：本规划的 Phase 1（并发正确性）/ Phase 3（调度公平性）/ Phase 4（观测）仍有效，但 **Phase 2 定下的配置形态（`<Common>` / `<Global>` / `<Sworn>` / `<Module>` 节点、`ActorRuntimeProfile` 档位、permit 绑在 actor 类型上）已被 `docs/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` 取代**：执行资源改按 `ActorLane`（`CRITICAL` / `NORMAL` / `BEST_EFFORT`）分配，permit 从类型上移到 lane，节点改为 `<Lane>` / `<Type>`。**照本文档写配置会直接启动失败**（未知节点/旧键不静默兜底），配置以新文档与随包 `actor/actor_runtime.xml` 为准。

> **生成日期**：2026-12-04  
> **适用范围**：`game-platform/actor-virtual`、`game-platform/actor-pool`、`game-platform/engine`、`game-platform/windowbench`  
> **目标读者**：接手执行本规划的 AI 代理或开发者（自包含，可直接按阶段逐项开工）

---

## 0. 执行前必读硬约束（踩坑清单，违反必返工）

1. **JDK 与构建环境**（每次新开 PowerShell 必须先执行）：
   ```powershell
   $env:JAVA_HOME = 'C:\Users\dell\.jdks\ms-25.0.4.1'
   $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
   ```
   仓库构建根在 `G:\c5001D_JDK21\game-platform`。改完 `actor-virtual` 后必须 `mvn -B -o -pl actor-virtual install`（不能只 `test`），否则 `engine` / `windowbench` 仍引用本地仓旧 jar。
2. **双模块强对齐铁律（`actor-virtual` ↔ `actor-pool`）**：
   - `game-platform/actor-pool` 的 `ActorParityWithVirtualTest` 强制断言两模块归一化后的文件集合与差异表一致。
   - **不要整份覆盖 `MAIN_DIFFERENCES` / `TEST_DIFFERENCES` 里的文件**（详见 `game-platform/actor-pool/copilot-instructions.md` §三·二），清单内文件必须做定点合并，清单外文件同步后必须归一化逐字一致。
   - 任何阶段结束都必须跑通：`mvn -B -o -pl actor-pool test -Dtest=ActorParityWithVirtualTest`。
3. **代码风格硬约束**：
   - 模块内**严禁 `synchronized`**，一律用 `ReentrantLock` 或无锁原子操作，并在注释中写明互斥路径与不变量。
   - `.java` 注释内**禁止 Markdown**（用 `<b>`、`{@code ...}`、`{@link ...}`、`<ul><li>`、`<p>`）；中文字符串与注释内**不用 ASCII `"`**，改用 `「」`。
   - 涉及 javadoc 改动时，判据不能只用增量 `mvn install`，必须清目标模块 `target` 或 `mvn -B -o -pl <mod> clean install` 确认 `javadoc:jar` 真正执行且 0 报错。
   - **JUnit 版本为 4.12**：禁止使用 JUnit 4.13+ 的 `Assert.assertThrows`，统一用测试包内的 `Throws` 助手。
   - **不要用 PowerShell `Get-Content` + `Set-Content` 回写源码**（会带 UTF-8 BOM 或毁掉 UTF-8 中文）。
4. **敏感性验证**：每条新增的防回归用例，写完后应确认「去掉修复代码 → 该用例必红；恢复修复代码 → 全绿」（注意还原源码后确认触发了重新编译，见根 `copilot-instructions.md` §五）。
5. **两个 surefire execution**：`actor-virtual` 和 `actor-pool` 各有 `default-test`（观测关）和 `observation-enabled-test`（观测开）两个独立 JVM execution；全量跑用 `mvn -B -o -pl actor-virtual,actor-pool test`，不要混在一个 JVM 里断言 `ActorObservation.ENABLED`。

---

## 1. 阶段总览与执行顺序

建议严格按 **Phase 1 → Phase 2 → Phase 3 → Phase 4** 顺序推进。每个 Phase 独立可编译、独立全绿验收，避免把正确性修复、配置模型破坏性重构、调度算法改造混在同一批改动里。

| 阶段 | 主题 | 优先级 | 风险 | 涉及模块 |
|---|---|---|---|---|
| **Phase 1** | 5 项并发与状态正确性修复（零配置/公开 API 变更） | P0 | 低 | `actor-virtual`、`actor-pool` |
| **Phase 2** | 配置模型彻底精简（**方案 B**：31 项缩至核心 6~7 项） | P1 | 中（触碰白名单/预算守卫/基准生成器） | `actor-virtual`、`actor-pool`、`engine`、`windowbench` |
| **Phase 3** | 调度公平性与性能改造（per-module 等待队列 + `canSelfContinueNow` 只读化） | P1 | 中（需压测留底验证无回退） | `actor-virtual`、`actor-pool` |
| **Phase 4** | 观测准确性修正、工程细节与文档收尾 | P2 | 低 | `actor-virtual`、`actor-pool`、`game-platform/docs` |

---

## 2. Phase 1（P0）：并发与状态正确性修复

### 任务 1.1：修复 `PendingPassivation` 后紧跟业务消息时 `stateSavedByPassivation` 漏清零
- **根因位置**：
  - `actor-virtual/.../internal/ActorMailbox.java`：`drainOneScheduleSlice()`（约 864–885 行）与 `PendingPassivation.run()`（约 1090–1110 行）。
- **缺陷复现时序**：
  1. 回收/关服/卸载向空闲邮箱入队 `PendingPassivation`；
  2. `PendingPassivation` 执行前，业务提交 `M1`，`offer()` 清 `stateSavedByPassivation=false`，队列变为 `[PendingPassivation, M1]`；
  3. 虚拟线程先消费 `PendingPassivation`，保存了 `M1` **之前**的状态并置 `stateSavedByPassivation = true`；
  4. 接着消费 `M1`（同时间片或下一时间片），`M1` 修改了内存状态，但 `drainOneScheduleSlice` 只清了 `passivationApproved` 和 `passivationRequested`，**漏清 `stateSavedByPassivation`**（跨时间片时 `passivationApproved` 已被 `finalizePassivation` 清掉，连 `if` 都进不去）；
  5. 随后的关服/模块卸载看到 `stateSavedByPassivation == true`，跳过补投并直接 `canRemoveQuietly()` 摘除，导致 `M1` 的变更静默丢失。
- **修改设计**：
  1. 在 `drainOneScheduleSlice()` 中，只要 `!(pending instanceof PendingPassivation)`（无论 `passivationApproved` 当前是否为 `true`）：
     ```java
     if (!(pending instanceof PendingPassivation)) {
         stateSavedByPassivation = false;
         if (passivationApproved) {
             passivationApproved = false;
             passivationRequested = false;
         }
     }
     ```
  2. 在 `PendingPassivation.run()` 中 `outcome == PassivationOutcome.DESTROY` 分支：在置位前检查 `!queue.isEmpty()`（或 `hasPending()`）；若队列中已有等待执行的业务消息，只复位 `passivationRequested = false; passivationFailures = 0;`，**不置 `passivationApproved = true` 也不置 `stateSavedByPassivation = true`**（双重保险：既不会误批准销毁，也不会误标已保存）。
- **新增 1:1 用例**（放在 `ActorPassivationSemanticsTest` 与 `ActorShutdownPassivationTest`，并同步至 `actor-pool`）：
  - 用例 A：构造 `[PendingPassivation, M1]`（分别覆盖 `maxMessagesPerSchedule >= 2` 同时间片与 `maxMessagesPerSchedule == 1` 跨时间片），断言 `M1` 执行后 `stateSavedByPassivation` 为 `false`，且随后 `shutdownModule()` / `shutdownGracefully()` 必须再次调用 `onPassivate()` 落库 `M1` 后的最新状态。

### 任务 1.2：修复 `shutdownGracefully` 等待条件漏检「未保存状态」
- **根因位置**：
  - `ActorRuntime.java`：`shutdownGracefully(long timeoutMs)`（约 1185–1208 行）。
  - `ActorMailboxInventory.java`：`hasMustConsumePendingWork()`（约 250–260 行）与 `requestPassivation(...)`。
- **缺陷复现时序**：
  1. `shutdownGracefully` 首轮 `requestShutdownPassivation(pendingPassivation)` 时，某有状态邮箱 `M` 正处于 `running == true`（执行完最后一条消息正要退出），首轮投递返回 `false`；
  2. 进入 `while (mailboxInventory.hasMustConsumePendingWork() && System.nanoTime() < deadline)` 前瞬间 `M` 执行完毕、队列清空、`mustConsumeInFlight == 0`；
  3. `hasMustConsumePendingWork()` 返回 `false`，直接跳过 `while` 循环；
  4. 循环外最后一行 `requestShutdownPassivation(pendingPassivation)` 刚把 `PendingPassivation` 放进队列，下一行立刻 `forceShutdown()` 把它 fail 掉，`onPassivate()` 根本未执行。（同样地，处于 `passivationRetryAtMillis` 退避期但无其它在途消息时也会提前退出循环。）
- **修改设计**：
  1. 在 `ActorMailbox` 增加包内判定方法 `boolean needsShutdownPassivation()`：
     ```java
     boolean needsShutdownPassivation() {
         return !retired && hasActor() && !stateSavedByPassivation;
     }
     ```
  2. 在 `ActorMailboxInventory` 增加 `boolean hasPendingShutdownPassivation(List<ActorMailbox> holders)`：遍历 `holders`，只要任一邮箱 `mailbox.needsShutdownPassivation()` 即返回 `true`。
  3. `ActorRuntime.shutdownGracefully` 的等待条件改为：
     ```java
     while ((mailboxInventory.hasMustConsumePendingWork()
             || mailboxInventory.hasPendingShutdownPassivation(pendingPassivation))
             && System.nanoTime() < deadline) {
         LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ActorRuntimeDefaults.GRACEFUL_SHUTDOWN_POLL_MS));
         requestShutdownPassivation(pendingPassivation);
         if (Thread.interrupted()) {
             Thread.currentThread().interrupt();
             break;
         }
     }
     forceShutdown();
     ```
     （移除 `forceShutdown()` 前无等待意义的补投；在超时前每 20ms 轮询都会补投并等待它执行完成。）
- **新增 1:1 用例**（放在 `ActorShutdownPassivationTest`）：
  - 用例 B：让有状态 actor 执行一条 `DISCARD_ON_SHUTDOWN` 或短耗时任务，控制 `shutdownGracefully` 在任务运行期间启动并在首轮 `requestShutdownPassivation` 之后瞬间结束，断言关服在超时前必须完成 `onPassivate()` 才收敛。
  - 用例 C：首次 `onPassivate()` 返回 `RETRY_LATER`（使用较短测试退避或验证退避逻辑，注意不拖慢单测），断言只要未超时且无其它消息，关服不会提前跳过重试。

### 任务 1.3：修复 `forceShutdown()` 与在途 `submit()` 竞态导致 `CompletableFuture` 永久悬挂
- **根因位置**：
  - `ActorMailbox.java`：`offer()`（约 607–627 行）与 `failPendingForClosedRuntime()`（约 900–906 行）。
  - `ActorRuntime.java`：`forceShutdown()`（约 1255–1280 行）。
- **缺陷复现时序**：
  1. 提交线程越过 `ActorRuntime.closed()` 检查后挂起；
  2. `forceShutdown()` 置 `active=false`、`readyMailboxes.clear()`、遍历 `mailboxMap.values()` 调 `failPendingForClosedRuntime()`（未置 `retired`，且原本在 `readyMailboxes` 里的邮箱 `running` 仍为 `true`）；
  3. 慢提交线程恢复，进入 `mailbox.offer(msg2)` 成功入队；`requestSchedule` 看到 `running == true` 直接 return；
  4. `msg2` 永不被消费也永不被 fail，`CompletableFuture` 永久悬挂。
- **修改设计**：
  1. 在 `ActorMailbox.OfferResult` 增加 `CLOSED`（或在 `offer` 内在 `submitLock` 保护下检查 `!owner.acceptingMessages()`）：
     - `offer()` 在 `submitLock.lock()` 内最先检查：
       - 若 `!owner.acceptingMessages()`，直接返回 `OfferResult.CLOSED`（不入队、不加拒绝计数或按关闭处理：有返回值路径 `future.completeExceptionally(closedException)`，无返回值路径抛 `closedRejection`）。
       - 若 `retired`，返回 `OfferResult.RETIRED`。
  2. 在 `ActorMailbox` 新增 `failAndRetireForClosedRuntime()`（或强化 `forceShutdown` 对残留邮箱的处理）：在 `submitLock` 内设 `retired = true`（注意：不调用 `onMailboxRetired` 亦可或调用均安全，因为 `recycler` 已 cancel）、清队列并 fail 所有残留项、复位 `running` / `inReadyQueue` / `overflowQueued` / `overflowLevel`。
  3. 如此构成严格互斥不变量：**`offer()` 持 `submitLock` 检查 `accepting && !retired`，`forceShutdown()` 先置 `accepting=false` + `active=false` 再逐个持 `submitLock` 置 `retired=true` 并排空 fail**——任何越过外层 `closed()` 的提交，要么在 `forceShutdown` 持锁前入队（必被 `forceShutdown` fail），要么在之后拿到锁（必见 `!accepting` 或 `retired` 直接快速失败），彻底消除悬挂窗口。
- **新增 1:1 用例**（放在 `ActorRuntimeShutdownTest`）：
  - 多线程并发提交大量 `CompletableFuture` 消息的同时调用 `shutdownGracefully(100)`，等待所有提交线程结束后，对全部返回的 `CompletableFuture` 调用 `get(5, SECONDS)`，断言 100% 在有限时间内正常完成或抛预期异常，零超时悬挂。

### 任务 1.4：修复 `TypeRegistry` 登记/注销无锁竞态与卸载期间跨档位预算串味
- **根因位置**：
  - `ModuleRegistry.java`：`registerModule`（111–134 行）、`unregisterModule`（143–162 行）、`permitsOf`（342–350 行）。
  - `ActorManager.java`：`unregisterModule`（188–193 行）。
- **修改设计**：
  1. 在 `TypeRegistry` 中，`registerModule` 和 `unregisterModule` 全程加 `modulePermitRegistrationLock`（与类 javadoc 声明的并发约定一致）。注意：`orphanGuard.requireNoOrphanMailboxes(...)` 只是读 `ConcurrentHashMap`，无阻塞、不回入 `TypeRegistry` 锁，无死锁风险。
  2. 在 `TypeRegistry` 中为许可条目保存其登记时的 `ActorRuntimeProfile`（例如将 `modulePermits` 的值类型包装为 `record RegisteredPermit(ActorRuntimeProfile profile, ModulePermitGate gate)`，或在 `TypePermitGate` 增加不可变元数据，优先选 `TypeRegistry` 内部 `record` 不污染 `TypePermitGate`）。
  3. `permitsOf(ActorRuntimeProfile profile)` 直接按 `RegisteredPermit.profile() == profile` 过滤，不再去查可能已被删除的 `moduleBindings` 并错误回退到 `ActorRuntimeProfile.GLOBAL`！
- **新增 1:1 用例**（放在 `ActorTypeContractTest` / `ActorTypeUnregisterTest`）：
  - 用例 D：多线程用两个不同入口类同时对同一 `module` 调 `registerModule`，断言恰好一个成功、另一个抛 `IllegalStateException`，不会互相覆盖。
  - 用例 E：在 `SWORN` 档位登记一个高额度模块并在其卸载等待邮箱摘除期间，在 `GLOBAL` 档位登记模块（额度之和接近 `GLOBAL` 窗口），断言 `GLOBAL` 登记不会因把正在卸载的 `SWORN` 额度误算进 `GLOBAL` 而失败。

### 任务 1.5：修复 `ActorMailbox.retired` 锁外读数据竞争
- **根因位置**：`ActorMailbox.java:137`（`private boolean retired;`）、`1020`（`isRetired()`）。
- **修改设计**：改为 `private volatile boolean retired;` 并更新字段注释（写只在 `submitLock` 内，读允许 `isRetired()` 无锁调用）。

### Phase 1 同步与验收命令
1. 将上述改动同步到 `game-platform/actor-pool`（`ActorMailbox`、`ActorRuntime` 定点合并；`ActorMailboxInventory`、`TypeRegistry` 及纯新增测试直接同步并替换包名）。
2. 执行验证：
   ```powershell
   cd G:\c5001D_JDK21\game-platform
   mvn -B -o -pl actor-virtual,actor-pool clean install
   mvn -B -o -pl engine test -Dtest=ActorRuntimeBudgetTest
   ```
   判据：两模块全量用例（含 `ActorParityWithVirtualTest` 与 `observation-enabled-test`）+ `javadoc:jar` 全部 0 失败。

---

## 3. Phase 2（P1）：配置模型彻底精简（方案 B）

> **⚠️ 本节（含 §3.1–§3.4）作废，仅作历史记录（2026-12-14 标注）**：这里写下的 `<Common>` / `<Global>` / `<Sworn>` / `<Module>` 节点、`ActorRuntimeProfile` 档位与「permit 绑在 actor 类型上」已被 `docs/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` 取代（执行资源按 `ActorLane` 分配，节点改为 `<Lane>` / `<Type>`）。**不要照本节写配置**，现行配置以 lane/type 文档与随包 `actor/actor_runtime.xml` 为准；本节保留只为说明当初为什么这样定。

### 3.1 设计目标与核心原则
把 `actor_runtime.xml` 从 **31 个属性 + 3 个强制节点** 精简到 **核心 6~7 个业务旋钮 + 全部节点可选**，同时坚持项目既有的两条安全红线：
- **红线 1（未知键 fail-fast 不放松）**：拼错节点名、拼错属性名、重复必需/唯一节点、非法值依然在加载期直接抛异常，并给出 `did you mean`。
- **红线 2（预算校验不放松）**：同一档位 `Σ(模块额度) <= 窗口` 依然在登记期校验，防止模块互饿死；但通过「窗口自动兜底机制」减少无意义的手工反推。

### 3.2 新旧配置模型精确对照（方案 B 终态）

#### A. XML 结构与可选性变化
- **根节点**：`<ActorRuntimeConfig>`（不允许任何未知属性，保留 `xmlns*` 放行）。
- **所有子节点全部变为可选**（最多出现 1 次；重复出现仍报 `Duplicate node`）：
  - `<Common .../>`：可省略，省略时全部属性走 `SharedConfig` 默认值。
  - `<Global .../>`：可省略，省略时走 `Global` 默认档位配置。
  - `<Sworn .../>`：可省略，省略时走 `Sworn` 默认档位配置（**不再逼迫不使用 `SWORN` 档位的服务强写一个 `<Sworn/>` 节点！**）。
  - `<Module name="..." maxConcurrentTasks="..."/>`：可选，可出现 0~N 次，同名重复仍启动期失败。
- **文件存在性策略**：**保留「classpath 必须存在 `actor/actor_runtime.xml`」**（防漏打包/路径配错导致静默走默认），但文件内容极简到只需写偏离默认值的几行即可，例如空壳 `<ActorRuntimeConfig/>` 也是合法配置。

#### B. `ALLOWED_ATTRIBUTES` 白名单瘦身对照

| 节点 | 精简前属性 | 精简后属性（`actor-virtual`） | `actor-pool` 额外属性 |
|---|---|---|---|
| `ActorRuntimeConfig` | `()` | `()` | 无 |
| `Common` | `readyQueueCapacity`, `moduleMaxConcurrentTasks`, `windowFactor` | **`readyQueueCapacity`**, **`moduleMaxConcurrentTasks`**, **`windowFactor`**（3 个全可选，均有默认值） | + **`sharedWorkerPoolSize`**, **`sharedWorkerQueueCapacity`** |
| `Global` / `Sworn` | **14 个**：`maxConcurrentTasks`, `windowFactor`, `minWindowFactor`, `maxMessagesPerSchedule`, `mailboxCapacity`, `lifecycle`, `mailboxRecyclerCheckMs`, `recycleTrigger`, `recycleCountTriggerThreshold`, `recycleCountTriggerMinGrowth`, `recycleCountTriggerCooldownMs`, `recyclePressurePermitUsagePercent`, `recyclePressureReadyQueueUsagePercent`, `recyclePressureTriggerCooldownMs` | **5 个**：**`maxConcurrentTasks`**, **`windowFactor`**, **`maxMessagesPerSchedule`**, **`mailboxCapacity`**, **`lifecycle`** | 同左（5 个） |
| `Module` | `name`, `maxConcurrentTasks` | **`name`**, **`maxConcurrentTasks`** | 同左（2 个） |

**共砍掉 9 × 2 = 18 个 Profile 配置属性**：
1. 砍掉 `minWindowFactor`（每个档位 1 个）：
   - 原来需要同时配 `windowFactor` 和 `minWindowFactor` 才生效，心智负担极重。
   - **新推导规则**：
     - 显式 `maxConcurrentTasks > 0` → 直接使用显式值（`actor-pool` 仍按 `sharedWorkerPoolSize` 封顶并打 WARN）；
     - 自动推导（`maxConcurrentTasks <= 0`）：
       - 若档位显式配了 `windowFactor > 0` → 直接按 `cores × profileWindowFactor`（不再被 32 强制抬回，允许 CPU 密集档位只配 `windowFactor="1"` 就生效！）；
       - 若档位未配 `windowFactor` → 按 `cores × max(Common.windowFactor, ActorRuntimeDefaults.MIN_AUTO_WINDOW_FACTOR)`（保留 Common 兜底保护 IO 型默认体验）。
2. 砍掉 8 个回收微调属性（每个档位 8 个）：
   - `mailboxRecyclerCheckMs`
   - `recycleTrigger`
   - `recycleCountTriggerThreshold` / `recycleCountTriggerMinGrowth` / `recycleCountTriggerCooldownMs`
   - `recyclePressurePermitUsagePercent` / `recyclePressureReadyQueueUsagePercent` / `recyclePressureTriggerCooldownMs`
   - **收回框架内部常量**（`ActorRuntimeDefaults`）：
     - 扫描周期固定 `30_000L` ms；
     - 内置统一策略：`HYBRID_ALL`（周期 30s + 数量阈值 10000 / 增量 500 / 冷却 180s + 压力 90% / 80% / 冷却 10s；或 `Sworn` 与 `Global` 用同一套合理内建默认，差异靠 `mailboxCapacity` 即可）。
     - **关键保障**：`ActorRuntimeMailboxRecycler` 已有 `recyclableMailboxCount == 0` 零开销空转短路 + 200ms 时间预算分段扫描 + 300s 自适应批量，收回后既不影响性能也不失去事件触发响应。
     - **单测不受影响**：`ActorRuntimeSettings`（`internal` 包）仍保留 `mailboxRecyclerCheckMs` 与 `ActorRecycleTriggerPolicy` 参数，`ActorRecycleTriggerChannelTest` / `ActorRecycleTriggerStateTest` / `ActorRuntimeMaintenanceTest` 等全部内部测试继续完整覆盖回收三条通道逻辑！

#### C. 公开 API 变更检查（必须显式处理）
- `ActorRecycleTriggerPreset`：全仓核查结果显示，除 `actor-virtual` 和 `actor-pool` 自身外，**没有任何外部 Java 模块（`engine` / `mainserver` / `windowbench` / `engine-demo`）引用该枚举**。
  - **处置**：将其从公开导出包移入 `internal` 包（`com.zyd.game.actor.internal.ActorRecycleTriggerPreset` / `com.zyd.game.actor.pool.internal.ActorRecycleTriggerPreset`），同步从两模块的 `ActorPublicApiSurfaceTest.FROZEN_PUBLIC_TYPES` 与 `package-info.java` 移除，使对外 API 更聚焦。
- `ActorRuntimeConfig.RuntimeProfileConfig`：移除上述 9 个已删属性的字段与 getter（`minWindowFactorOverride()`、`mailboxRecyclerCheckMs()`、`recycleTriggerPreset()`、`recycleCountTrigger*()`、`recyclePressure*()`），删去 `ActorRuntimeConfig.validateMinWindowFactor` 及其测试桥方法。
- `ActorRuntimeConfig.SharedConfig`：移除不再由 XML 驱动的 8 个 `DEFAULT_RECYCLE_*` / `DEFAULT_MAILBOX_RECYCLER_CHECK_MS` 常量，移入 `ActorRuntimeDefaults` 作为内置默认策略常量。

#### D. 精简后的 `game-platform/engine/src/main/resources/actor/actor_runtime.xml` 目标形态
```xml
<?xml version="1.0" encoding="UTF-8"?>
<ActorRuntimeConfig>
    <!-- Common：readyQueueCapacity 默认 65536；窗口与模块额度保留实测值 -->
    <Common moduleMaxConcurrentTasks="256"
            windowFactor="384"/>

    <!-- Global：仅覆写与默认不同的时间片（mailboxCapacity 默认 2048，lifecycle 默认 ALWAYS_ALIVE） -->
    <Global maxMessagesPerSchedule="24"/>
</ActorRuntimeConfig>
```
（从 140+ 行 XML 缩减到 **4~5 行有效配置**，`<Sworn>` 缺省走框架默认，无需再为未使用的档位复制粘贴 12 个属性。）

### 3.3 全仓受影响文件精确清单

1. **`game-platform/actor-virtual`**（以及对应同步 **`game-platform/actor-pool`**）：
   - `ActorRecycleTriggerPreset.java`：移入 `internal/` 包（更新相关 `import`）。
   - `ActorRuntimeConfig.java`、`ActorRuntimeConfigParser.java`：
     - `<Common>` / `<Global>` / `<Sworn>` 改为可选（`optionalChild` 替代 `requireChild`，仍校验未知节点与重复节点）；
     - 缩减 `ALLOWED_ATTRIBUTES` 与 `RuntimeProfileConfig`；
     - 移除 `validateMinWindowFactor`。
   - `ActorRuntimeDefaults.java`、`ActorRuntimeFactory.java`：
     - 内建默认 `ActorRecycleTriggerPolicy` 与 `30_000L` 扫描周期；
     - 更新 `resolveWindow`（档位显式 `windowFactor > 0` 直接生效不再被 32 强制抬回；仅继承 Common 时应用 `MIN_AUTO_WINDOW_FACTOR`）。
   - `package-info.java`：同步更新公开 API 清单与配置说明。
   - 测试更新：
     - `ActorPublicApiSurfaceTest.java`（更新 `FROZEN_PUBLIC_TYPES`，移除 `ActorRecycleTriggerPreset`）；
     - `ActorRuntimeConfigUnknownKeyTest.java`（更新 `allowedAttributeTableIsFrozen()` 期望表；新增「省略 `<Common>` / `<Global>` / `<Sworn>` 均合法」「写已删除旧键如 `recycleTrigger` 仍 fail-fast 报错」用例；注意 `errorMessageIsDeterministic()` 需确认挑的节点键数足够验证排序）；
     - `ActorRuntimeConfigTest.java`、`ActorRuntimeConfigTestAccess.java`、`ActorRuntimeWindowSizingTest.java`（同步移除 `minWindowFactor` 与旧回收属性断言，新增「档位显式 `windowFactor=1` 直接生效不被 32 抬回」「空 `<ActorRuntimeConfig/>` 走全默认」用例）；
     - `src/test/resources/actor/actor_runtime.xml` 与 `actor-pool/src/test/resources/actor-pool/actor_runtime.xml`（瘦身为极简写法）。
2. **`game-platform/engine`**：
   - `src/main/resources/actor/actor_runtime.xml`：瘦身为目标极简格式（保留关键取值依据注释）。
   - `src/test/java/com/zyd/game/engine/ActorRuntimeBudgetTest.java`：支持 `<Common>` 缺省（回退默认值）与新 `windowFactor` 逻辑；核实 1 核 / 2 核预算校验继续通过。
3. **`game-platform/windowbench`**：
   - `src/main/java/com/zyd/game/windowbench/BenchExecutor.java`：清理 `profileXml(...)` 里硬拼的 8 个已删除回收属性（只保留 `maxConcurrentTasks`、`maxMessagesPerSchedule`、`mailboxCapacity`、`lifecycle`），并同步检查 `BenchExecutorConfigTest`。

### 3.4 Phase 2 验收命令
```powershell
cd G:\c5001D_JDK21\game-platform
mvn -B -o -pl actor-virtual,actor-pool,engine,windowbench clean install
```
**判据**：
- `actor-virtual` / `actor-pool` 全部测试（含 `ActorParityWithVirtualTest`、`ActorPublicApiSurfaceTest`、`ActorRuntimeConfigUnknownKeyTest`）全绿；
- `engine` 的 `ActorRuntimeBudgetTest` 及全量单测全绿；
- `windowbench` 的 `BenchExecutorConfigTest` 及全量单测全绿；
- 确认 `javadoc:jar` 无 broken `{@link}`（尤其检查指向 `ActorRecycleTriggerPreset` 或已删方法的旧 `@link`）。

---

## 4. Phase 3（P1）：调度公平性与性能改造

### 任务 3.1：用 Per-Module 等待队列替代 `dispatchLoop` 的 `parkNanos(1ms)`
- **根因位置**：
  - `ActorRuntime.java:960-971`（`dispatchLoop` 中 `!mailbox.tryAcquireModulePermit()` 分支）。
  - `ModulePermitGate.java`、`ActorMailbox.java`。
- **问题本质**：模块 A 额度打满且有 N 个邮箱在 `readyMailboxes` 排队时，单线程 dispatcher 每出队一个模块 A 邮箱就无条件 `LockSupport.parkNanos(1ms)`，导致同 runtime 下额度充足的模块 B 被连坐延迟 `N ms`，且整个 runtime 派发速率上限跌至 ~1000 邮箱/秒。
- **修改设计（推荐：Per-Module 等待队列 + 归还唤醒）** —— 以下为立项时的草案，实际落地与草案有两处差异：等待队列**不按消息级别排**（level 维度已整体删除，见文末附录），弹出方法名是 `releaseAndPollWaiter()`。读这段时以附录为准。
  1. 在 `TypePermitGate` 中增加一个等待队列（注意优先队列/双端队列语义：用 `ConcurrentLinkedDeque<ActorMailbox>` 或 `ReentrantLock` 保护的 `ArrayDeque<ActorMailbox>`；考虑到只在 **模块额度打满的慢路径**才触碰，且与 `Semaphore` 的 acquire/release 存在竞态，需设计精确防丢唤醒协议！）。
  2. **防丢唤醒（lost-wakeup）关键不变量**：
     - 当 `tryAcquire()` 失败时，不能「先判断无许可 → 入等待队列」，因为期间另一个执行线程可能刚执行完 `release()` 且看到等待队列为空，导致新入队的邮箱永久沉睡！
     - **推荐用同一把轻锁或双重检查（Double-Check）解决**：
       - 在 `TypePermitGate` 内部（或专用 `tryAcquireOrPark(ActorMailbox)` + `releaseAndPollWaiter()`；
         - **快路径（99.9% 无竞争）**：先无锁 `if (semaphore.tryAcquire()) { updatePeak(); return true; }`（完全保持现有热路径性能，零锁开销！）；
         - **慢路径（额度打满）**：加 `waitLock`（`ReentrantLock`）→ 再试一次 `semaphore.tryAcquire()`（防丢失刚刚发生的 release！）→ 仍失败则按级别（CRITICAL 放队头 / NON_CRITICAL 放队尾）将 `mailbox` 入等待队列（并用 `mailbox` 上的状态防重复入等待队列）→ 释放 `waitLock` → 返回 `false`；
         - **归还路径 `release()`**：`semaphore.release()` → 先无锁检查 `waiterCount.get() == 0`（99.9% 快路径直接返回，零锁开销！）→ 若 `waiterCount > 0`，加 `waitLock` 取出一个等待邮箱（`pollFirst`），解锁后对其调用 `re-schedule`（重新入 `readyMailboxes`）。
     - **注意与关闭/丢弃/活跃度判定的联动**：
       - 在 `ActorMailbox` 上新增 `inModuleWaitQueue`（`AtomicBoolean`）：
         - `isBusy()` **必须包含 `inModuleWaitQueue.get()`**，防止在模块等待队列中的邮箱被回收线程误判空闲而摘除，或被关服排空判定漏掉；
         - 邮箱进入模块等待队列时保持 `running == true`（或先 `markIdle()` 再在弹出时 `requestScheduleForRetry()`：若先 `markIdle()`，则在等待队列里的新消息提交会通过 `offer()` 触发 `requestSchedule()` 再次入 `readyMailboxes`，可能导致同一个邮箱同时在 `readyMailboxes` 和 `moduleWaitQueue`！所以**更稳妥的做法是：保持 `inModuleWaitQueue=true` 且 `running=true` 不变**，弹出时由持有者先 `clearModuleWaitQueued()` 再 `owner.scheduleMailbox(mailbox, mailbox.peekNextLevel())`）；
         - `forceShutdown()` 时，遍历所有邮箱调 `failPendingForClosedRuntime()` 并清理；弹出时发现 `!owner.isActive()` 直接 `markIdle()` + `failPendingForClosedRuntime()`。
  3. **检查 `actor-pool` 兼容性**：`TypePermitGate` 在两模块原本逐字一致，本改动同样适用于 `actor-pool`，可直接同步！

### 任务 3.2：修复 `canSelfContinueNow()` 模块内饿死 + 消除 AQS 缓存行乒乓
- **根因位置**：`ActorRuntime.java:1126-1135, 1156-1168`。
- **修改设计**：
  1. 在 `TypePermitGate` 增加无锁只读方法：
     ```java
     public boolean hasSparePermit() {
         return semaphore.availablePermits() > 0 && waiterCount.get() == 0;
     }
     ```
  2. 在 `ActorMailbox` 增加：`boolean hasSpareModulePermit() { return modulePermit == null || modulePermit.hasSparePermit(); }`。
  3. `ActorRuntime.canSelfContinueNow(ActorMailbox mailbox)` 改为纯只读探测：
     ```java
     private boolean canSelfContinueNow(ActorMailbox mailbox) {
         if (!active.get()) {
             return false;
         }
         return permits.availablePermits() > 0 && mailbox.hasSpareModulePermit();
     }
     ```
  4. **注意 `actor-pool` 特殊保护**：`actor-pool` 的 `ActorRuntime.runMailbox` 中有「当前线程是 dispatcher 线程时只跑一个时间片（不自续跑）」的保护，同步时务必保留该判断在 `canSelfContinueNow` 之前！

### Phase 3 回归用例与基准留底
1. **新增 1:1 用例**（同步至 `actor-pool`）：
   - 用例 F（跨模块零连坐）：同一 runtime 窗口=64，模块 A 额度=1、模块 B 额度=16。向模块 A 的 50 个不同 actor 投递耗时 200ms 的任务使其打满并排队，同时向模块 B 投递 20 条短任务，断言模块 B 全部任务在 `< 50ms` 内完成（旧实现至少会被 50 次 1ms park 拖慢，且验证不会空转打满 CPU）。
   - 用例 G（同模块防饿死）：全局窗口=64，模块 A 额度=1，时间片=4。先给热点 actor-1 灌入 40 条任务，再给同模块 actor-2 投递 1 条任务，断言 actor-2 会在 actor-1 全部 40 条完成**之前**得到执行（证明自续跑在模块额度满时正确让出）。
   - 用例 H（防丢唤醒压测）：模块额度=2，16 线程并发对 64 个 actor 高频投递 10000 条任务，断言全部 10000 条在有限时间内 100% 完成，零卡死、零许可泄漏。
2. **吞吐基准留底**（按根约定 §四落盘至 `G:\c5001D_JDK21\platform-results\2026-12-XX_actor-scheduler-fairness\`）：
   - 改造前后分别运行 `ActorThroughputBench`（`spread`、`single` 各 3 轮），对比吞吐与延迟，确保无明显性能回退。
3. **验证命令**：
   ```powershell
   cd G:\c5001D_JDK21\game-platform
   mvn -B -o -pl actor-virtual,actor-pool clean install
   ```

---

## 5. Phase 4（P2）：观测准确度、工程细节与文档收尾

### 任务 4.1：修正 `ActorRuntimeMailboxRecycler` 两处小瑕疵
- `ActorRuntimeMailboxRecycler.java:591`：将 `scannedMailboxes.add(batchEnd - scanCursor)` 移到 `for` 循环之后改为 `scannedMailboxes.add(index - scanCursor)`，避免触发 200ms 时间预算提前中断时下一轮重复计数。
- `ActorRuntimeMailboxRecycler.java:497`：`cancel()` 中在 `scheduled.cancel(true)` 后补上 `future = null;`（与字段注释保持一致）。
- 同步至 `actor-pool`，补充单测断言时间预算中断后 `scannedMailboxes` 等于实际检查条数。

### 任务 4.2：虚拟线程命名与 ClassLoader 兜底
- `actor-virtual/.../internal/ActorControlPlane.java:36`：
  - 将 `Executors.newVirtualThreadPerTaskExecutor()` 改为：
    ```java
    public static final ExecutorService VIRTUAL_THREAD_EXECUTOR =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("actor-vt").factory());
    ```
  - **为什么用固定名 `"actor-vt"` 而不用 `name("actor-vt-", 1)`**：前者不维护全局 `AtomicLong` 自增计数，避免高吞吐下跨核原子写竞争，同时在线程 dump 和日志 `%t` 中已能清晰区分归属。
- `ActorRuntimeConfig.java:141`（两模块同步）：
  - 读取资源流时若 `Thread.currentThread().getContextClassLoader()` 为 `null` 或找不到资源，回退到 `ActorRuntimeConfig.class.getClassLoader().getResourceAsStream(...)`。

### 任务 4.3（可选实验项，先量后改）：评估 `ActorMailbox` 队列替换
- **前提**：只有在前三阶段全部收尾、且需要优化 10 万级 actor 堆内存或提交延迟时才做；**不得拍脑袋直接合入**。
- **方案**：将 `LinkedBlockingQueue`（每邮箱 2 把 `ReentrantLock` + 2 个 `Condition`，且 `offer` 存在 `submitLock` + `putLock` 双重加锁）尝试替换为受 `submitLock` 保护的有界 `ArrayDeque`（`drainOneScheduleSlice` 一次加锁批量取出最多 `maxMessagesPerSchedule` 条到局部数组/列表后解锁执行）。
- **判据**：跑 `ActorThroughputBench`（`spread`、`single`、`manager` 各 3 轮）+ 10 万空邮箱内存快照对比；若吞吐持平或提升且内存显著下降则保留，若吞吐明显负向则回滚并记录负结果注释（遵循本模块既有风格）。

### 任务 4.4：文档与约定同步（不可遗漏）
改完上述阶段后，必须同步更新以下文档，防止文档漂移：
1. `game-platform/docs/reference/user-guide.md`：更新 `actor_runtime.xml` 配置示例与配置键说明表（反映方案 B 精简后的 6~7 个键及节点可选性）。
2. `game-platform/actor-virtual/copilot-instructions.md` & `game-platform/actor-pool/copilot-instructions.md`：更新公开 API 数量、`ALLOWED_ATTRIBUTES`、以及 `ActorParityWithVirtualTest` 当前登记摘要。
3. `game-platform/actor-virtual/src/main/java/com/zyd/game/actor/actor-key-rules.md` & `actor-pool/.../actor-key-rules.md`：更新「模块许可满时由 1ms park 改为 per-module 等待队列唤醒」与新配置规则说明。

---

## 6. 最终全量验收清单

执行 AI 完成全部阶段后，逐条核对以下判据，全部通过方可视为交付完成：

- [x] `actor-virtual` 与 `actor-pool` 均通过 `mvn -B -o -pl actor-virtual,actor-pool clean install`（确认 `default-test`、`observation-enabled-test`、`javadoc:jar` 全部执行且 0 失败）。**2026-12-13 最终源码以非离线等价命令 `mvn -B -pl actor-virtual,actor-pool,engine,windowbench clean install` 复跑成功**：virtual 216、pool 226，两个 surefire execution 与 javadoc 均执行；此前离线验收已通过。
- [x] `ActorParityWithVirtualTest` 通过，无未登记分叉、无已同步但残留的过时登记。
- [x] `ActorPublicApiSurfaceTest` 与 `ActorRuntimeConfigUnknownKeyTest` 在两模块均通过。
- [x] `engine` 与 `windowbench` 通过 `mvn -B -o -pl engine,windowbench clean install`（特别确认 `ActorRuntimeBudgetTest` 与 `BenchExecutorConfigTest` 通过）。**2026-12-13 最终联合 `clean install` 复跑成功**：engine 384（0 失败、2 跳过）、windowbench 323 + 10（0 失败、10 跳过），上述两个重点用例分别为 1 条、7 条全绿，javadoc 生成。
- [x] 至少执行一次全聚合验证 `mvn -B -o test`（或 `install`），确认下游 `mainserver` / `engine-demo` 无编译或测试回归。**2026-12-13 18:56 最终 `mvn -B test` BUILD SUCCESS，24 个 reactor 项目全部通过**：mainserver **1140**（0 失败、30 跳过）、engine-demo **17**、server-rpc **254**、ops-toolkit **88**、crossserver **71**、GM **282**、loginserver **84** 等；全 reactor 汇总约 **3814 条，0 失败、0 错误、133 跳过**。过程中曾受并行邮件 WIP 的编译、路由守卫、测试 ID 编码及 GM `dist` 哈希不一致影响，均已在最终运行前解决；历史双 JVM 超时仍作为独立稳定性风险留档。详见末尾「最终验收补记」与 `platform-results/2026-12-13_actor-plan-acceptance/README.md`。
- [x] Phase 3 的 `ActorThroughputBench` 改造前后对比数据已落盘至 `platform-results/`。本次落盘 `platform-results/2026-12-13_actor-plan-acceptance/`；基线为 `6d2bc2c`，不是仅队列替换前的单变量基线。
- [x] 新增 `.java` 注释与代码不含 `synchronized`、不含 Markdown 语法、中文不含 ASCII 引号。按本批 Actor 改动的新增行扫描：无代码级 `synchronized`、无 Markdown 注释；6 处中文叙述 ASCII 引号已改为全角，XML/Java 示例中的代码字面量保留。

---

## 附录：Phase 1 执行记录（2026-12-04，已完成）

状态：**Phase 1 全部 5 项任务已落地并通过验收**（Phase 2~4 未开始）。

改动文件（`ctor-virtual` 与 `ctor-pool` 已同步）：
- `internal/ActorMailbox.java`：1.1（消费者无条件清 stateSavedByPassivation；PendingPassivation 持锁复核队列空）、1.3（`OfferResult.CLOSED` + `offer` 锁内复核 accepting、`ailAndRetireForClosedRuntime()`）、1.5（`
etired` 改 volatile）、新增 1.2 所需 `
eedsShutdownPassivation()`。
- `internal/ActorMailboxInventory.java`：新增 `hasPendingShutdownPassivation(List)`（1.2）。
- `internal/ActorRuntime.java`：`shutdownGracefully` 收敛条件加入未落库状态（1.2）；`orceShutdown` 改调 `ailAndRetireForClosedRuntime()`（1.3）。
- `internal/ModuleRegistry.java`：`
egisterModule`/`unregisterModule` 全程持 `modulePermitRegistrationLock`；许可条目改 `RegisteredPermit(profile, gate)`，`permitsOf` 按登记档位过滤（1.4）。
- 新增测试：`ActorTypeRegistryConcurrencyTest`（1.4）；`ActorPassivationSemanticsTest` 增 1.1 用例；`ActorShutdownPassivationTest` 增 1.2 两用例；`ActorRuntimeShutdownTest` 增 1.3 确定性悬挂用例；`ActorRuntimeTestSupport` 增 `setPassivationBackoffAt`。

验收命令与结果（EXIT=0）：
- `mvn -B -o -pl actor-virtual,actor-pool clean install`：actor-virtual 172+15 用例、actor-pool 183+15 用例全绿；`ActorParityWithVirtualTest` 4 条全绿；两模块 `javadoc:jar` 真正生成。
- `mvn -B -o -pl engine test -Dtest=ActorRuntimeBudgetTest`：全绿。

敏感性验证（1:1，均先红后绿）：
- 1.1：还原 drainOneScheduleSlice + PendingPassivation → `shouldNotMarkStateSavedWhenBusinessMessageFollowsPassivation` 失败。
- 1.2：还原旧 while 条件 → `shouldWaitForUnsavedStatefulActorEvenWhenFirstPassivationRequestIsBlocked` 失败。
- 1.3：还原旧 forceShutdown + 去掉 offer 的 accepting 复核 → `shouldFailInFlightSubmitsRacingWithShutdownInsteadOfHanging` 抛 TimeoutException。
- 1.4：还原 permitsOf 反查绑定 → `unregisteringModuleKeepsItsProfileForBudgetAccounting` 抛 budget exceeded。
---

## 附录：Phase 2 执行记录（2026-12-04，已完成）

状态：**配置面精简已落地**（节点可选 + Profile 5 旋钮 + 回收/下界收回框架内置）。

用户在本阶段明确：pool 与 virtual 保持设计思想一致即可，各自可追求最优，不必逐字照搬。
据此本阶段采用"低风险精简"口径（见下方偏差），未强推全部计划项。

改动文件（两模块同步）：
- `ActorRuntimeConfigParser`：`profileAttributes()` 收敛为 5 个（maxConcurrentTasks / windowFactor /
  maxMessagesPerSchedule / mailboxCapacity / lifecycle）；`
equireChild` 改 `optionalChild`；
  `
eadProfileConfig` 对缺省节点回退内置默认；移除 `
eadRecycleTriggerPreset`；
  （pool 版保留 `sharedWorkerPoolSize` / `sharedWorkerQueueCapacity` 的读取）。
- `engine/src/main/resources/actor/actor_runtime.xml`：140+ 行压缩为
  `<Common moduleMaxConcurrentTasks="256" windowFactor="384"/>` + `<Global maxMessagesPerSchedule="24"/>`，
  取值依据保留在注释里（无连续双减号）。
- `windowbench/BenchExecutor.profileXml`：不再拼 8 个已移除的回收键。
- `ctor-pool/src/test/resources/actor-pool/actor_runtime.xml`：同步精简。
- 测试：`ActorRuntimeConfigUnknownKeyTest` 白名单期望表更新；`ActorRuntimeConfigTest` 用
  `optionalNodesFallBackToBuiltInDefaults` + `duplicateOptionalNodeStillFailsFast` 取代
  `missingRequiredNodeFailsFast`；`ActorLifecyclePolicyTest` 删除已移除的 recycleTrigger 解析用例。

验收命令与结果（EXIT=0）：
- `mvn -B -o -pl actor-virtual,actor-pool install`：actor-virtual 172+15、actor-pool 183+15 全绿；
  `ActorParityWithVirtualTest` 4 条全绿；两模块 `javadoc:jar` 生成。
- `mvn -B -o -pl engine,windowbench test`：engine 与 windowbench 全绿（含 `ActorRuntimeBudgetTest`
  与 `BenchExecutorConfigTest`）。

### 与计划的两点偏差（有意为之，请后续执行者知悉）
1. **`RuntimeProfileConfig` 的字段/getter 与 `alidateMinWindowFactor` 方法保留**，只是不再从 XML 取值
   （一律用 `SharedConfig` 内置默认）。这样"配置面"缩小，而内部契约与既有用例无需重写；
   `ActorRecycleTriggerPreset` 仍留在导出包（未移入 internal），避免额外改动 module-info 与冻结面。
2. **逐档位 `windowFactor` 仍受代码 IO 下界（32）约束**（`
esolveWindow` 未改）。
   理由：这会改变已有窗口推导语义；CPU 密集型档位请显式写 `maxConcurrentTasks`。
   若后续确需"档位 windowFactor 直接生效不被 32 抬回"，另开一小步改 `ActorRuntimeFactory.resolveWindow` 并补用例。
---

## 附录：Phase 3 执行记录（2026-12-04，代码已完成；基准留底待补）

状态：调度公平性改造**代码与回归用例已完成并全绿**；ActorThroughputBench 前后对比尚未执行（见末尾）。

### 3.1 用模块等待队列替代 parkNanos(1ms)
- ModulePermitGate 新增 waitLock + ArrayDeque<ActorMailbox> waiters + waiterCount：
  - 	ryAcquireOrPark(mailbox, level)：快路径 	ryAcquire；失败则**锁内二次 tryAcquire** 后才入队
    （CRITICAL 入队头、其余入队尾）。锁内二次检查是**防丢唤醒**的关键：release 若发生在首次失败与入队之间，
    这里一定能拿到许可；拿不到才入队，而之后的 release 必然看得到它。
  - 
eleaseAndPollWaiter()：semaphore.release() 后弹出并返回一个等待者（由 ActorMailbox.releaseModulePermit
    唤醒并重新入 ready 队列）。
  - 
emoveWaiter() / hasSparePermit()。
- ActorMailbox 新增 inModuleWaitQueue（计入 isBusy()）、cquireModulePermitOrPark()、
  wakeFromModuleWaitQueue()、hasSpareModulePermit()；
eleaseModulePermit() 改为"归还并唤醒一个"；
  markRetired() / ailAndRetireForClosedRuntime() 都会把邮箱从等待队列移除。
- ActorRuntime.dispatchLoop：拿不到模块许可时不再 markIdle + park(1ms) + requestScheduleForRetry，
  改为 cquireModulePermitOrPark() 失败即 continue（已登记等待队列、不占窗口、不空转）。

### 3.2 canSelfContinueNow 只读化
- 旧：permits.tryAcquire()+release() 探测（两次原子写 + 只看窗口）。
- 新：permits.availablePermits() > 0 && mailbox.hasSpareModulePermit()（零写、且模块无等待者时让出）。

### 回归用例（两模块同步）
- 新增 internal/ActorTypePermitWaitQueueTest（2 条）：
  1. 模块额度=1、窗口富余时，热点 actor 不得靠自续跑独吞，兄弟 actor 必须在其跑完前执行；
  2. 64 actor × 50 消息、模块额度=2：全部完成（丢唤醒会超时）。
- 敏感性验证（1:1）：把 canSelfContinueNow 临时改回"只看窗口" → 用例 1 失败并报
  A2 执行时 A1 已完成 50/50 条；恢复后绿。

### 验收（EXIT=0）
- mvn -B -o -pl actor-virtual,actor-pool install：actor-virtual **174+15**、actor-pool **185+15** 全绿；
  ActorParityWithVirtualTest 全绿；两模块 javadoc:jar 生成。

### 吞吐基准留底（已完成）
ActorThroughputBench（spread/single，3s×2 次短跑，observe=false）：
- spread 中位 1370991/s（极差 10.2%），高于文档基线 1179948/s；
- single 中位 1908451/s（极差 1.1%），与基线 1980478/s 相差 -3.6%（基线极差 9.2%，在噪声内）。
- 判定：等待队列改造未造成吞吐回退。
- 留底：platform-results/2026-12-07_actor-scheduler-fairness/（README + 两份原始日志）。
- 局限：未与"改动前代码"同次交替跑；基线取自 actor-virtual/copilot-instructions.md 四·八 历史实测。
---

## 附录：Phase 4 执行记录（2026-12-07，已完成的项）

状态：4.1 / 4.2 完成并全绿；4.3（邮箱队列替换实验）按规划**未做**（明确为"先量后改、默认不做"）。

- 4.1 `ActorRuntimeMailboxRecycler`：
  - `scannedMailboxes` 改为按 `index - start` 在循环后累加（时间预算中途打断时不再重复计入未扫条目）；
  - `cancel()` 补 `future = null`（与字段注释"它同时是是否已启动的判据"一致）。
- 4.2：
  - `ActorControlPlane.VIRTUAL_THREAD_EXECUTOR` 改用 `Thread.ofVirtual().name("actor-vt").factory()`
    （固定名、不自增，便于线程 dump；避免全局序号原子竞争）。
  - `ActorRuntimeConfig.loadFromXml` 抽出 `openConfigStream`：上下文类加载器为 null 时回退本类加载器，
    避免启动期 NPE 掩盖"配置文件没找到"。
- 文档：`actor-virtual` / `actor-pool` 的 `copilot-instructions.md` 顶部各加一条 2026-12-07 更新提示
  （节点可选、5 个档位旋钮、等待队列）。

验收：`mvn -B -o -pl actor-virtual,actor-pool install`：actor-virtual 174+15、actor-pool 185+15 全绿；
parity 全绿；javadoc 生成。
---

## 附录：Phase 4.3 邮箱队列替换（2026-12-07，已保留）

原判定是"先量后改、默认不做"；本轮在用户指认 `LinkedBlockingQueue` 后执行了实验，结果为**正向**，已保留。

- 改动：`ActorMailbox.queue` 改为 `ArrayDeque<PendingItem>`，全部访问在 `submitLock` 内；
  入队 `enqueueLocked` 显式容量判定（保持有界背压）；消费端 `takeSliceBatch` 每片取一批后解锁执行；
  关服/丢弃先持锁取出、出锁 fail（不在锁内跑用户回调）。
- 基准（3s×2，中位）：
  - spread 1 370 991 → 1 354 071 /s（-1.2%，噪声内）；
  - single 1 908 451 → 2 289 696 /s（**+20%**）。
- 全量用例：actor-virtual 174+15、actor-pool 185+15 全绿；parity 全绿。
- 留底：`platform-results/2026-12-07_actor-mailbox-arrays-deque/`。
- 附带修正：公平性用例改为"等 A2 真正进入等待队列（`ModulePermitGate.hasWaiters()`）再放行 A1"，
  消除全量并发下的偶发误判（此前 pool 偶发报 50/50，根因是用例时序而非产品缺陷）。
---

## 附录：Critical 系列 API 清理（2026-12-07）

用户裁定：A 方案 + 完整清理（不留 Deprecated）。本阶段完成“用户可见 API”的清理：

- 取消跨 actor 插队：`scheduleMailbox` 一律 `offerLast`；模块等待队列一律 `addLast`。
  根因是“默认全部 CRITICAL ⇒ 每次调度插 ready 队列头 ⇒ 实际 LIFO”，已消除。
- `ModuleActorEntry`：删除 `submitCritical/submitNonCritical/invokeCritical/invokeNonCritical`、
  `defaultMessageLevel/criticalShutdownDisposition/nonCriticalShutdownDisposition`；
  仅保留 `submit` / `submitDroppable` / `invoke` / `invokeDroppable` + `defaultShutdownDisposition`。
- `StatefulModuleActorEntry`：删除四种 Critical/NonCritical 变体；保留
  `submitActor` / `submitActorDroppable` / `invokeActor` / `invokeActorDroppable`。
- `engine-api.SessionRequestExecutor`：`submitCritical`→`submit`、`trySubmitCritical`→`trySubmit`；
  `engine.SessionRequestLane`：`submitCritical`→`submit`、`submitNonCritical`→`submitDroppable`、
  `trySubmitCritical`→`trySubmit`（含 `GameServerEngine` 实现）。
- 全仓方法名迁移共 181 处（java+md）；`mainserver`（User/Zone）、`windowbench`、`engine-demo` 调用点同步。

验收（EXIT=0）：
- actor-virtual 174+15、actor-pool 185+15 全绿；`ActorParityWithVirtualTest` 全绿。
- engine-api / engine / engine-demo / windowbench 测试全绿（engine 4m12s、windowbench 345+10）。
- mainserver 相关用例（UserActorRuntime/ZoneFeature/UserSerialDispatch/UserLaneDispatch）19 条全绿。

随后完成第二刀：把 `ActorMessageLevel` 类型本身删掉（不留“只剩一个常量”的空壳）。

- 删除两模块的 `ActorMessageLevel.java`；`ActorTask` / `ActorMessage` 不再有 `level()`，
  只保留 `shutdownDisposition()` —— 也就是说“消息级别”这个维度整体不存在了。
- 内部签名同步收窄：`PendingItem` 与四个 record（`PendingMessage/PendingTask/PendingActorAction/PendingActorQuery`）
  去 level；`ModulePermitGate.tryAcquireOrPark(ActorMailbox)`、
  `ActorMailbox.offer(item, kind)` / `requestSchedule()` / `warnMailboxFull(kind)` 去 level；
  `ActorMailbox` 删除 `overflowLevel` / `promoteOverflowToCritical` / `resetOverflowLevel` / `peekNextLevel`。
- `ActorPublicApiSurfaceTest` 冻结表随之 27→26 个类型；两模块 `package-info` 的“经常用到的 API”
  改为 14 个（`submit/submitDroppable/invoke/invokeDroppable` 与 stateful 四个 + 关闭语义两个）。
- `engine.TracePropagationTest` 两个方法名同步（`submit…` / `droppableSubmission…`）。

为什么不保留一个“只剩一种取值”的枚举：留着的唯一作用是让调用方以为还能选，
而实际上任何取值都等价 —— 这正是本轮要删掉的那种“名字与语义不符”的东西。

验收（EXIT=0）：actor-virtual 174+15、actor-pool 185+15；engine-api / engine / engine-demo / windowbench；
`mainserver` 相关用例 19 条。javadoc（`mvn install` 的 `javadoc:jar`）无指向已删类型的 `@link` 引用。

## 附录：背压可选有界重试（2026-12-07）

用户裁定（原话要点）：① 不静默吞；② 增加**有界重试**，由开发者自己选择；③ CRITICAL 那套已整体删除（见上一节）。

落地形态（**默认行为不变**：不重试）：

- 新公开类型 `ActorSubmitRetry`（不可变）：`NONE` / `of(maxRetries, baseBackoff)`；
  退避 `base × 2^(i-1)`，最多放大到 `base × 8`；`maxRetries > 100`、`base > 1s` 直接拒绝
  （那是阻塞式背压，应自己排队或走 MQ）。
- 入口：`ModuleActorEntry#submit(ActorKey, Runnable, ActorSubmitRetry)`、
  `StatefulModuleActorEntry#submitActor(ActorKey, ActorAction, ActorSubmitRetry)`。
  `invoke*` 刻意不给重试重载：它的失败已由 future 表达，重试请用 `whenComplete` 再提交。
- **只重试「邮箱满」**：新增包内例外 `MailboxFullException extends RejectedExecutionException`，
  4 个提交方法里 6 处 FULL 分支改用它；runtime 已关闭、邮箱持续被回收照旧立刻抛。
  用类型而不是 `getMessage()` 判断，是为了不让文案改动把重试静默关掉。
- 循环只有一份：`internal/SubmitRetryLoop`（`ActorManager` 委托它）。单独成类的理由是**可测** ——
  经真实 runtime 造满队列去验「试了几次」既慢又依赖调度时序。
- 重试耗尽抛的是**最后一次那个异常实例**（类型与消息逐字相同），调用点已有 `catch` 分支不用改；
  中断会提前结束重试且保留中断标志（否则"要求停下"会被翻译成"再试几次"）。

验收（EXIT=0）：virtual `ActorSubmitRetryTest` 5 条 + `SubmitRetryLoopTest` 5 条，pool 同 10 条；
三条敏感性验证 1:1（`>=`→`>` → 次数断言红；catch 换成宽类型 → "不该重试"红；入口不传 retry → 端到端耗时断言红）。

## 附录：观测驱动扩容 + GM 只读通知（2026-12-08）

用户裁定（原话要点）：观测驱动扩容可以，但要给出**明确的扩容信息**；也可以跟 GM 联动（写库表示何时扩过容），
**但从 GM 改额度是不合适的** —— 所以联动只有"往外送事实"这一个方向。

落地形态（默认行为不变：`NONE` = 不扩容）：

- 新公开类型三个：
  - `ActorPermitExpansionPolicy`：`NONE` / `of(maxPermits)`；步长 `+50%`（至少 +1），到顶原样返回（**绝不缩**）。
    为什么 +50% 不是翻倍：64 起跳翻倍直接到 128，一次过冲就可能吃掉大半个窗口。
  - `ActorPermitExpansion`（record）：`module / profile / fromPermit / toPermit / deniedInWindow / maxPermits`。
  - `ActorPermitExpansionListener`（函数式接口）：由 `ActorRuntimeMonitor.setPermitExpansionListener` 注册。
- 打开方式：模块覆写 `ModuleActorEntry#modulePermitExpansionPolicy()`。
  传的是**供给器**（`this::modulePermitExpansionPolicy`）而不是值：构造器登记时子类字段还没初始化。
- 判据与执行：`ModulePermitReporter` 每周期算 `denied` 增量，`> 0` 才尝试扩容；
  `ModuleRegistry.tryExpandPermit` 在**登记锁内**做两次夹取（`maxPermits` + `Σ额度 <= 窗口` 的余量），
  因此扩容与登记共用同一条不变量，不会双双通过校验。
- 可见性：扩容打一行 `<ActorTypePermit> EXPANDED module=…, permit=64->96, maxPermits=…, deniedInWindow=N`；
  监听器抛异常只降级成 WARN，不会让上报线程退出（观测不能因为 GM 侧故障一起消失）。

验收（EXIT=0）：virtual `ActorPermitExpansionPolicyTest` 5 条 + `TypePermitExpansionTest` 7 条，pool 同 12 条；
三条敏感性验证 1:1（去掉窗口夹取 → 夹取断言红；去掉上限判断 → 到顶断言红；增量改回累计值 → 重复上报断言红）。

**GM 落库**（未做，留给下一批）：`ActorPermitExpansionListener` 的实现要写一张 **APPEND-ONLY** 表，
落库走 `game-platform/db/schema/10-*.sql` + `PlatformWriteModes` 登记 + `docs/reference/database-schema.md` 清单，
且必须异步/批量（回调在上报线程上）。GM 侧只读展示，不做任何反向修改。

## 附录：GM 联动落库（2026-12-08，本批完成）

上一节只做到「actor 侧能自动扩容 + 有回调出口」，GM 还看不到。本批把事实落库并开放只读查询。

**写入侧（游戏服）**
- 表：`platform_gm.actor_permit_expansion_log`（`db/schema/13-platform_gm.schema.sql`，只增不改；
  保留期按 `Idx_Time` 归档）。写模式在 `PlatformWriteModes` 登记为 **APPEND-ONLY**，
  `StorageModeCoverageTest` 双向守门 + golden 断言。
- `misc/observation/permit`：`PermitExpansionEvent`（中性 record，misc 不认识 actor）、
  `PermitExpansionEventStore` + `JdbcPermitExpansionEventStore`（批量 INSERT）、
  `PermitExpansionEventWriter`（**有界队列 + 专用线程 + 整批重试且保序 + 丢弃计数**）。
- `mainserver/observation/ActorPermitExpansionLogConfig`：读 `-Dcom.zyd.game.permitExpansionLogConfigPath`，
  建自己的池（不复用玩家分片池）、注册 `ActorRuntimeMonitor.setPermitExpansionListener(...)`；
  未配置时**不落库**，配错（缺 url / 未知键）**启动失败**。
- 接线：`PermitExpansionLogExtension.init()` 装配（不依赖其它运行时，yaml 中排在业务模块之间）、`destroy()` 里关闭。

**读取侧（GM，只读）**
- `gm/actorpermit`：`GET /api/gm/actor-permits/expansions`，参数规范化在
  `PermitExpansionEventQuery#of`（limit 夹紧、跨度 31 天上限、offset 非负），越界回 400。
- 复用 `gmAuditDataSource`（同库、少一个池）；`gm.audit.enabled=false` 时接口不存在（404 表示没开库）。

**为什么不给 GM 写权限**：扩容判据（`denied`）只有运行 actor 的进程里有；
允许 GM 改额度会让「人工值」与「自动值」两个写者互相覆盖，且改动无法追溯到某次观测。

**证据归档**：`platform-results/2026-12-09_actor-backpressure-and-permit-expansion/`
（逐条用例 TSV + 模块汇总 + 自包含 `report.html` + 七次运行日志 + 夹具库结构 `schema-check.txt`；
本批无基准，故不放吞吐数字。其中 5 条是**真实库**用例 —— 本机 MySQL 5.7.44 上建
`platform_test_permit`、执行 `13-platform_gm.schema.sql`，验证列顺序/类型往返/中文模块名/分页/过滤，
以及 writer 从入队到落库整条链路；敏感性：`FromPermit`/`ToPermit` 对调 → 1:1 红）。

验收（EXIT=0）：misc 376 条（新增 writer 5 条 + query 4 条，含 3 条敏感性验证：
同步写 append → 阻塞断言红；失败即丢 → 重试用例红；新行插到待重试之前 → 顺序断言红）；
mainserver 957 条（含 `StorageModeCoverageTest` 双向覆盖 + golden）；GM 174 条（新增控制器 6 条）；
misc 的 `javadoc:jar` 通过。

---

## 附录：规划收尾（2026-12-13）

状态：**本规划已收尾**。Phase 1 / 3 / 4 的主体沿用前文执行记录，未重复改动；Phase 2 不恢复旧节点，
而是按 `actor-lane-and-scope-refactor-2026-12-09.md` 的 `<Common>/<Lane>/<Type>` 模型补齐剩余迁移。
本批的实施清单见 `docs/plans/done/actor-improvement-completion_plan.md`。

实际补齐：

- `LaneConfig` 删除 `minWindowFactor`、`mailboxRecyclerCheckMs` 与 8 个回收触发字段；
  窗口统一为显式 `window` 或 `核数 × windowFactor`，不再有隐藏 32 倍下界。
  回收扫描周期（30s）与 `HYBRID_ALL` 阈值收回 `ActorRuntimeDefaults`，内部测试仍可直接构造触发策略。
- `ActorRecycleTriggerPreset` 移入 `internal`，公开顶层类型 30 → 29；javadoc 与 parity 均通过。
- `<Type cap>` 以前只解析、不装配；现改为代码显式 cap 优先、否则使用 XML cap、都没有则共享 lane。
  实际来源记录为 `code(<constructor>)` / `config(<Type>)`，代码与 XML 冲突会 WARN。
- 引擎启动收尾调用 `requireConfiguredTypesRegistered()`，未匹配 `<Type>` 直接失败并回滚，不再只 WARN。
- `windowbench` 不再生成旧 `Common.moduleMaxConcurrentTasks` / `<Module>` / `<Global>` / `<Sworn>`；
  目标 lane 使用精确 window，其他已登记 lane 生成合法窗口来源；驱动入口与采样统一使用 `--profile`。
  `advise` 的输出改为 `<Type name cap>`。`advise --targets` 自己的 `<Modules>/<Module>` 输入格式保留。

验证（2026-12-13 实测）：

- `mvn -B -pl actor-virtual,actor-pool clean install`：EXIT=0。新增 1 条旧键 fail-fast 守卫后，
  最终源码又执行 `mvn -B -pl actor-virtual,actor-pool clean verify`：EXIT=0，
  virtual **216**（201 + 15）、pool **226**（211 + 15），均 0 失败；parity、公开 API 冻结通过，
  两模块 `*-javadoc.jar` 均实际生成。
- `mvn -B -pl engine,windowbench test`：EXIT=0；engine 全绿；windowbench 默认 execution
  **323** 条（0 失败、10 跳过）+ codec **10** 条全绿。
- `engine-api`、`engine-demo`、`crossserver`、`ops-toolkit` 的 `test-compile` 通过。
- `mvn -B -pl mainserver -am clean test-compile -DskipTests`：EXIT=0，434 个主源文件与 187 个测试源文件
  连同当前源码依赖真实重编通过。单独构建 mainserver 时若引用旧的本地仓 jar，会出现
  `UserResolveOutcome` / `VersionedValue` 等无关符号缺失，必须用 `-am` 连同当前工作树依赖构建。
- 敏感性：临时让 XML cap 选择恒为 0 → `typeCapResolutionUsesConfigOnlyWhenCodeDoesNotDeclareIt`
  红（expected 7, actual 0）；恢复 32 倍下界 → 小倍数窗口用例红（expected 8, actual 256）；
  恢复实现并重编后均转绿。
- 最终源码重新 `install` 时，Windows 上的本地仓 `actor-virtual-1.0.0.jar` 被其他进程锁定，
  Maven 无法用临时文件替换它；因此最终验收以 `clean verify` 与 `-am` reactor 编译为准。
  关闭占用该 jar 的进程后再执行 `mvn -pl actor-virtual,actor-pool install -DskipTests` 即可刷新本地仓。
- 构建环境：父 POM 的 `maven-compiler-plugin` 从 3.13.0 升到 **3.15.0**。3.13.0 的
  `ModuleInfoTransformer` 内置 ASM 不识别 JDK 25（major 69），`clean` 重编必失败；3.15.0 可正常执行。

未做：原 Phase 4.3 的队列替换此前已完成并保留；本批配置/工具迁移没有主动改调度算法或邮箱队列，
也没有把历史附录中的旧窗口数字改写成当前实测。

### 最终验收补记（2026-12-13 14:00）

- 联合 `mvn -B -pl actor-virtual,actor-pool,engine,windowbench clean install` **EXIT=0**：
  actor-virtual 201 + 15、actor-pool 211 + 15、engine 384、windowbench 323 + 10；
  `ActorRuntimeBudgetTest`、`BenchExecutorConfigTest`、parity、公开 API、未知键与 javadoc 均通过。
- 收尾时发现 `ActorPassivationSemanticsTest` 的首次 passivation 请求存在测试时序窗口：
  初始化任务的 latch 在任务体内归零，而 `running` 尚未完成时间片收尾，生产接口此时按语义返回 `false`
  让调用方稍后重试。两模块已把该首次请求改为最多 10 秒的同样重试；没有放宽后续状态断言。
  定向复跑与最终两套完整套件均通过。
- 吞吐与内存已补测并落盘 `platform-results/2026-12-13_actor-plan-acceptance/`。
  同次交替测量的 spread/single/manager 受机器与并行工作影响波动很大，**只能记为未见稳定回退，
  不能记为性能提升**。10 万空邮箱两次测量均为：`LinkedBlockingQueue` 59,167,904 B →
  `ArrayDeque` 49,521,408 B，整实例堆增量减少 16.3%。
- **全聚合项仍未达到零失败**：14:20 左右再次执行 `mvn -B test` 时，`misc` 已越过此前的
  `JdbcMailBroadcastStore` 类型错误，`server-rpc` **251 条全绿**（本轮双 JVM 战区用例通过）；
  `mainserver` **1136 条中仅 1 条失败、30 跳过**：`ShardRoutingExplicitnessTest` 指出新增
  `MailBroadcastConfig.java` 的 `UserDAO.selectUserData(...)` 未显式传路由。该失败仍属并行邮件广播 WIP，
  与 Actor 无关；reactor 因此在 mainserver 停止，后续 ops/GM/登录未在该轮执行。
  此前 `server-rpc` 双 JVM 用例在全量 reactor 下的超时记录继续保留为独立稳定性风险。
  因此当时将 §6 第 5 项保留未勾选；该项已在 18:56 全聚合通过后补勾，见下节。
- 同日并行提交 `22e7c33` 收录了上述 passivation 测试时序修正及其他账号/邮件改动；
  本任务没有创建提交。最终工作树仍有其他并行 WIP，测试数字均按执行时间与当时源码状态区分。

### 全聚合通过（2026-12-13 18:56）

- 为清除最后一个路由守卫失败，`MailBroadcastConfig.registerTimeMs` 的
  `UserDAO.selectUserData(userId)` 改为显式传入 `UserDAO.userDataCatalog()`，行为不变。
- 执行 `gm-web/frontend` 既有 `npm run build`，重新生成与并行邮件前端源码一致的 `dist`；
  `GmWebBundleTest` 4 条随后全绿。并行邮件任务还修正了 `BroadcastMailboxServiceTest`
  的玩家 ID（`18_000_001` 实际属于 1 服，18 服应为 `180_000_001`）。
- 最终 `mvn -B test`：**BUILD SUCCESS，24 个 reactor 项目，20 分 42 秒**。
  各模块汇总均为 0 失败、0 错误；主要数字为 actor 201+15 / 211+15、engine 384、
  misc 406、server-rpc 254、mainserver 1140、ops 88、sql-console 64、proto-gen 24、
  crossserver 71、engine-demo 17、windowbench 323+10、gm-web 4、GM 282、loginserver 84。
  **§6 七项验收现已全部勾选。**
