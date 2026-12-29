# 有状态 Actor 设计说明

> **历史归档（2026-12-29）**：本文已从 `actor-virtual/src/main/java/com/zyd/game/actor/` 移入 `archive/module-docs/actor-virtual/`，只读保留。现行契约与配置以 `actor-virtual/src/main/java/com/zyd/game/actor/actor-key-rules.md` 与 `actor-virtual/copilot-instructions.md` 为准；本文是约 197 KB 的设计与历史实测记录，§1–§10 为初始设计、§11 起为实现/排障/实测记录，章节号保持稳定以兼容 Javadoc 引用，不是默认阅读材料。
>
> **2026-12-10 变更**：入口类改为 `ActorTypeEntry` / `StatefulActorTypeEntry`，构造器为
> `(actorType, lane[, cap])`；`ActorRuntimeProfile` 已删除，改为 `ActorLane`；
> 归属域由 `scopeOf(ActorKey)` 声明，`closeScope` 按归属域批量关闭。
> 本文下文出现的 `ModuleActorEntry` / `GLOBAL` / `SWORN` / `<Module>`、32 倍窗口下界、
> `minWindowFactor` 与回收 XML 微调键均属于历史实测记录，不是现行配置规则。
> 现行窗口为显式 `window` 或 `核数 × windowFactor`，无隐藏下界；回收参数为框架内建默认。
> 以本节、`actor-virtual/src/main/java/com/zyd/game/actor/actor-key-rules.md` 与 `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` 为准。
>
> 目标：让 actor **自己持有内部属性**，业务向它投递操作消息，由它修改自身状态；状态是否可丢
> **完全由业务继承的 Actor 类决定**，框架不预设持久化策略。
>
> 状态：**已实现**（Phase 1 + Phase 2）。实现要点与本文的差异见文末「实现记录」。

## 1. 现状与差距

| 维度   | 经典有状态 Actor（目标）   | 无状态邮箱（改造前）                                                           |
|------|-------------------|----------------------------------------------------------------------|
| 内部属性 | Actor 自己持有，消息体直接改 | mailbox 只有队列 + `running` / `inReadyQueue` / `overflowQueued` / 活跃时间戳 |
| 状态位置 | 随 Actor 生灭        | DB 或业务侧 `Map<actorId, State>`                                        |
| 创建时机 | Actor 实例化时        | 无（业务侧 `computeIfAbsent`）                                             |
| 销毁时机 | 回收时随实例消失          | mailbox 回收**不影响**业务状态                                                |
| 回收回调 | 必需（处理状态）          | 无此能力，且当时也无意义                                                         |

框架原本已具备、无需改动的能力：**同一 actorId 串行执行**（跨 actor 并行）、有界邮箱背压、时间片、
ready 队列优先级、两阶段关闭、生命周期与回收触发分层、GLOBAL/SWORN 档位隔离。
串行性使"消息体内改状态无需加锁"这一红利在改造前就能用，只是状态挂在业务侧。

改造前的写法（能跑，但有 3 个缺口）：

```java
private static final Map<Long, SwornTeamState> STATES = new ConcurrentHashMap<>();

SwornTeamActorGateway.dispatchTeam(teamId, () ->{
SwornTeamState state = STATES.computeIfAbsent(teamId, k -> loadFromDb(k));
    state.addMember(userId);
});
```

1. **两套生命周期**：mailbox 被回收后，`STATES` 条目仍在 → 内存双份持有 + 脏数据被遗忘；
2. **状态访问靠显式查找**：无法像经典 Actor 那样直接摸到自己的字段，容易漏掉初始化路径；
3. **创建时机不可控**：放消息体内会挡在第一条消息上；放"创建邮箱时"会因
   `acquireMailbox` 的"先 create 再 putIfAbsent"产生**被丢弃的多余实例**（可能带业务副作用）。

## 2. 核心设计

### 2.1 状态容器：业务继承的 Actor 基类

```java
/**
 * 框架托管的有状态 actor 基类。
 * <p>
 * 内部属性直接写成子类字段；只有该 actor 自己的消息体与 passivation 回调能访问它们。
 * <p>
 * 状态可丢性由子类决定（见 onPassivate）：
 * - 什么都不重写              → 状态可丢（默认，零额外开销）
 * - 只重写 onDestroy          → 状态可丢，但要释放不可复用资源
 * - onPassivate 返回 DESTROY  → 先落库/快照，成功后销毁
 * - onPassivate 返回 RETRY_LATER → 落库失败，保留 actor 稍后重试
 */
public abstract class ManagedActor {
    /** 首次收到消息前调用一次，用于初始化内部属性。 */
    protected void onCreate() {
    }

    /** 判定 + 处理保留逻辑；在 actor 自己的串行上下文中执行。 */
    protected PassivationOutcome onPassivate() {
        return PassivationOutcome.DESTROY;
    }

    /** 最终摘除后调用，用于释放句柄/注销监听等不可复用资源。 */
    protected void onDestroy() {
    }
}

/** passivation 结果。 */
public enum PassivationOutcome {
    /** 状态已处理完毕，允许销毁。 */
    DESTROY,
    /** 暂不销毁（如落库失败），保留 actor，稍后重试。 */
    RETRY_LATER
}
```

**关键点：`onPassivate()` 在 actor 自己的串行上下文里执行**，所以业务在里面改状态、落库都不需要加锁，
也不会阻塞任何框架线程。

### 2.2 状态的生命周期

```
首次消息 → 懒创建（onCreate，exactly-once）
              ↓
        正常消息处理（串行；业务直接改内部属性）
              ↓ 回收扫描命中（空闲/离线）
      ┌───────┴────────────────────────┐
   状态可丢（默认）                状态需保留
      ↓                                ↓
 直接摘除 + onDestroy         投递内部 PASSIVATE 消息
                                       ↓ actor 串行执行 onPassivate()
                                 DESTROY      → 请求最终摘除 → 摘除 + onDestroy
                                 RETRY_LATER  → 保留，退避后重试
```

### 2.3 状态存放在 mailbox 内部（而不是业务侧 Map）

理由：**生命周期天然统一** —— 回收即销毁，不存在两套生命周期需要同步。

- 字段形态：`private ManagedActor state;`（可为 null 表示该 actor 无状态，零开销）
- 创建时机：**首次执行消息时懒创建**（`drainOneScheduleSlice` 中，跑第一条消息之前）
    - mailbox 执行是串行的（`running` 标记保证同一时刻只有一个线程在跑）→ **天然 exactly-once**，不需要加锁；
    - 不会像"创建邮箱时预创建"那样产生被 `putIfAbsent` 丢弃的多余实例；
    - 创建失败（`onCreate` 抛异常）：该消息异常完成，状态保持未创建，下条消息重试创建（并计数告警）。

### 2.4 消息投递形态（新增重载，保持向后兼容）

```java
// 现有（无状态用法，完全不变）
submit(key, () ->{...});

invoke(key, () ->result);

// 新增：状态由框架注入，业务只写"Actor 的行为"
submit(key, (SwornTeamActor team) ->team.

addMember(userId));

invoke(key, (SwornTeamActor team) ->team.

memberCount());
```

- 新接口：`ActorAction<A extends ManagedActor> { void run(A actor); }`、
  `ActorQuery<A extends ManagedActor, R> { R apply(A actor); }`；
- 实现方式：内部包装成现有 `ActorTask` / `ActorMessage`，运行时把 mailbox 里的 state 传入
  （无需改动调度、优先级、背压、关闭语义）；
- `ModuleActorEntry` 新增工厂钩子：

```java
/** 返回 null（默认）表示该模块使用无状态 actor，零额外开销。 */
protected ManagedActor createActor(ActorKey actorKey) {
    return null;
}
```

- `ActorMailboxConfig` 增加 `actorFactory` 字段，沿用既有机制："**只在 actor 首次创建邮箱时解析一次**"。

## 3. 可丢性由业务决定：钩子组合与框架行为

| 业务重写情况                        | 语义          | 框架行为                                  |
|-------------------------------|-------------|---------------------------------------|
| 都不重写                          | 状态可丢        | 回收命中 → 直接摘除（复用现有 `recycleIfEligible`） |
| 只重写 `onDestroy`               | 状态可丢 + 释放资源 | 摘除后在**专用线程**回调 `onDestroy`            |
| `onPassivate` → `DESTROY`     | 先落库再销毁      | 投递 PASSIVATE 消息 → actor 串行落库 → 请求最终摘除 |
| `onPassivate` → `RETRY_LATER` | 落库失败要重试     | 保留 actor，退避后重投 passivate（上限后告警）       |

这套设计的优点：

- 框架**不预设持久化策略**，同一框架内"临时态 actor"（战斗房间）与"需保留 actor"（玩家背包）可共存；
- **默认零成本**：不需要持久化的模块什么都不用写，也不付出额外开销；
- 无配置地狱：用**继承 + 重写**表达策略，而不是一堆开关。

## 4. 与回收的衔接（复用已验证的正确性机制）

回收路径改造的原则：**回收线程只做 O(1) 的"请求 passivation"，绝不做业务 IO**。

1. 现有 `recycleIfEligible(actorId, mailbox, now)`（在 `mailbox.submitLock` 内做"判定 + 摘除"）保持不变，
   作为**最终摘除**的唯一入口 —— 竞态正确性沿用已修好并有用例覆盖的机制；
2. 回收扫描命中时：
    - 不需要 passivation（默认）→ 走现有路径，直接摘除；
    - 需要 passivation → **不摘除**，置 `passivationRequested` 标记并投递一条内部 PASSIVATE 消息（O(1)），
      并跳过后续扫描重复投递；
3. PASSIVATE 消息在 actor 串行上下文执行 `onPassivate()`；
4. `DESTROY` → 请求最终摘除：仍走 `recycleIfEligible`（锁内复核 + `retired` + `remove(map)`）；
   若此时队列又非空（见第 5 节）→ 取消销毁，回到正常消费；
5. `RETRY_LATER` → 清除 `passivationRequested`，退避后由扫描重投。

PASSIVATE 消息的属性：`ActorShutdownDisposition.MUST_CONSUME`（消息级别已删除，只有关闭语义），
不受业务可丢弃语义影响。

## 5. 必须写清的语义边界

1. **passivation 期间又有新消息 → 取消销毁**（对应 Akka 的"`postStop` 前收到消息就继续活着"）：
   避免"刚好来了消息 + 状态被误销毁"导致丢消息。最终摘除在 `submitLock` 内复核队列是否为空即可判定。
2. **关闭期语义**：runtime 关闭时不再**新发起** passivation；已入队的 PASSIVATE 消息按 `MUST_CONSUME`
   在关闭窗口内排空，超时后强制收敛 —— 此时状态可能丢失，业务需知晓。
   （可选增强：关闭前对"需保留"的 actor 主动触发一轮 passivation。）
3. **重试必须有退避**，否则每个扫描周期都重投 → 空转与日志风暴。
4. **连续失败上限**：达到上限后默认仍不强制销毁（避免丢数据），只告警；是否强制销毁留作配置项。
5. **状态逃逸 = 并发 bug**（见第 6 节铁律）。

## 6. 使用铁律（不遵守必然出并发 bug）

1. **状态不得逃逸出 actor**：不要从 `invoke` 返回 actor 自身或可变内部状态，要返回不可变快照/DTO；
   不要把 `this` 注册给外部 listener / 事件总线。
   → 可选低成本护栏：`invoke` 返回时用 `==` 检查返回值是否就是 actor 实例，命中则记错误日志。
2. **异步回调里禁止直接改状态**：
   `invoke(key, (A a) -> a.x()).thenAccept(v -> a.setState(v))` 里的 lambda **不在 actor 上下文**执行，
   必须改成重新投递一条消息进去改。
3. **消息体内不要阻塞等待其他 actor 的 `invoke(...).get()`**（会占用并发窗口、互相饿死），
   需要二次投递用 `thenAccept/thenRun` 异步回调。
4. **不要用 `ManagedActor` 的字段保存跨 actor 共享的数据**，那些应该走独立服务/缓存。

## 7. 明确不做（边界）

- 不做事件溯源 / 消息重放（Akka Persistence 级别）；
- 不做跨进程 actor 唯一性（同一 actorId 在多进程各有 mailbox）；
- 不做父子监督树（supervision）与 `Become/Unbecome` 行为切换；
- 不做持久化邮箱（进程崩溃仍会丢未处理消息）。

## 8. 改动面与风险（预估）

新增：

- `ManagedActor`、`PassivationOutcome`、`ActorAction<A>`、`ActorQuery<A,R>`、状态工厂接口。

修改：

- `ActorMailbox`：新增 state 字段、懒创建、PASSIVATE 内部消息类型、`passivationRequested` 标记；
- `ActorMailboxConfig`：新增 `actorFactory`；
- `ModuleActorEntry`：新增 `createActor` 钩子 + 带状态的 `submit/invoke` 重载；
- `ActorRuntime`：回收判定命中后的"投递 passivation 而非直接摘除"分支。

风险点：

- **回收路径是本模块最微妙的部分**（刚修过"提交/回收竞态"与"溢出滞留"两个真 bug），
  改造必须与现有 30 个用例共同回归，并新增针对 passivation 的用例。

需要新增的用例（预计 8~12 个）：创建时机与 exactly-once、状态串行访问（同 actor 不并发改状态）、
`DESTROY` 路径、`RETRY_LATER` 重试与退避、passivation 期间新消息取消销毁、
关闭期 PASSIVATE 排空、`onCreate` 抛异常的恢复、状态逃逸护栏、无状态 actor 零开销回归。

## 9. 分阶段建议

- **Phase 1（最小闭环）**：托管状态 + 懒创建 + 串行访问 + 状态可丢（`onCreate` / `onDestroy`）。
  不引入 passivation，风险最低，可立即替换现有 `Map<actorId, State>` 写法。
- **Phase 2**：passivation（`onPassivate` + `RETRY_LATER` 退避 + 最终摘除复用现有机制）。
- **Phase 3（可选）**：关闭前主动 passivation 一轮、监督树、事件溯源。

## 10. 决策清单（实现前需确认）

| 项                | 建议默认                 | 备选                  |
|------------------|----------------------|---------------------|
| 状态存放位置           | mailbox 内部（已采用）      | 业务侧 Map（不推荐：两套生命周期） |
| 创建时机             | 首次执行消息时懒创建（已采用）      | 创建邮箱时预创建（会产生被丢弃实例）  |
| 默认可丢性            | 可丢：不重写任何钩子（已采用）      | —                   |
| passivation 执行线程 | actor 串行上下文（已采用）     | 专用线程（会破坏串行保护，不推荐）   |
| 最终摘除入口           | 复用提交锁内的统一摘除（已采用）     | 另开路径（风险高）           |
| 重试上限后行为          | 指数退避 + 告警，不强制销毁（已采用） | 强制销毁（未实现）           |
| 无状态 actor        | 完全零开销（已采用）           | —                   |

## 11. 实现记录（与本文的差异）

已落地的 API：

| 类型                                          | 作用                                                             |
|---------------------------------------------|----------------------------------------------------------------|
| `ManagedActor`                              | 业务 actor 基类：`onCreate()` / `onPassivate()` / `onDestroy()`     |
| `PassivationOutcome`                        | `DESTROY`（允许回收，默认）/ `RETRY_LATER`（保留并重试）                       |
| `ActorAction<A>` / `ActorQuery<A,R>`        | 带状态的操作/查询消息体，actor 实例由框架注入                                     |
| `ActorFactory<A>`                           | 惰性创建业务 actor 实例（`create(actorId)`）                             |
| `StatefulModuleActorEntry<A>`               | 有状态模块入口：构造传类型令牌 `A.class` + `createActor(ActorKey)` + 类型化的提交方法 |
| `ModuleActorEntry#actorFactoryOf`           | 无状态/有状态的分界钩子；返回 null = 无状态（零开销）                                |
| `ActorMailboxConfig#actorFactory`           | 沿用"首次创建邮箱时解析一次"的既有机制                                           |
| `ActorRuntime#submitAction` / `submitQuery` | 运行时侧的有状态提交入口                                                   |

与本文设计不同的两点（更保守）：

1. **判定"是否需要 passivation"用"是否已持有 actor 实例"**（`actor != null`），而不是
   反射判断 `onPassivate` 是否被重写：尚未处理过消息的 actor 没有状态可保存，直接摘除即可，
   默认（不重写钩子）也完全零业务代码开销。
2. **"新消息取消销毁"采用两道互补保护**（而不是单一标记）：
    - 提交路径在 `offer`（提交锁内）作废 `passivationApproved` —— 最早时机；
    - 执行线程消费到新的业务消息时清除批准标记 —— 覆盖"提交早于收尾"的竞态；
    - 另外 `canRecycle` 的空闲/离线条件会因 `touch()` 刷新活跃时间而自然失败。

   注：单测无法确定性地区分这三者（都指向"状态存活"这一可观察契约），因此它们是纵深防御，
   而非"某一条用例专门覆盖"的逻辑。

3. **passivation 不刷新活跃时间**（`PendingItem#refreshesActivity()` 返回 false）：
   否则刚批准销毁就会因"空闲未达阈值"而无法摘除，形成"批准 → 摘不到 → 再 passivation"的循环
   （该缺陷在开发过程中被用例捕获，见 `shouldPassivateThenRemoveAndNotifyDestroy`）。

4. **创建失败会向上传播真实原因**：`ensureActor` 抛出带 cause 的 `IllegalStateException`，
   查询型消息的 future 因此能拿到原始异常（便于定位 `onCreate` 失败等原因）。

5. **类型安全的落点（后续补齐）**：`StatefulModuleActorEntry<A>` 桥接 `ActorAction<A>` 到框架内部的
   `ActorAction<ManagedActor>` 时，原来用裸强转 + `@SuppressWarnings("unchecked")`，注释声称
   "同一 module 只注册唯一的 `createActor`，所以安全"——但当时**代码并不校验这条前提**：
   同 module 二次登记会静默覆盖 actor 工厂，未登记 module 会静默回退到全局档位。现已改成：
   构造传 `Class<A>` 类型令牌（创建时校验产出类型）、`ActorManager#registerModule` 按入口类 fail-fast、
   未登记 module 提交直接失败、入口用 `requireActorType` 自检 type 段。
   桥接改用 `Class#cast` 后，本类已无 unchecked 转换（`-Xlint:all` 下无告警）。

6. **失败日志带 `actorId`**：`PendingItem#run/fail` 增加 actorId 参数，runtime 的失败/丢弃日志
   不再只有 level（否则线上的类型失配、`onCreate` 失败都定位不到具体 actor）。

未实现（本文档 7.3 / 9.3 列出的可选项）：关闭前主动批量 passivation、监督树、事件溯源、
跨进程唯一性、重试超过上限后的强制销毁。

## 12. 模块重构记录（本轮：拆分 / 改设计 / 删除）

用户明确"这是全新模块，不考虑兼容旧代码"，因此按证据把不合理处一次改到位。

### 拆分

| 原状                                                      | 现状                                                                                                                   | 依据                                                |
|---------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------|---------------------------------------------------|
| `ActorRuntime` **2157 行**，内含调度 + 邮箱 + 待处理项 + 常量 + 共享控制面 | 拆成 `ActorRuntime`（调度，1028 行）、`ActorMailbox`（邮箱，634 行）、`PendingItem`+4 个实现、`ActorControlPlane`、`ActorRuntimeDefaults` | 一个类同时承担"跨 actor 调度"与"单 actor 串行/背压"两种不变量，阅读时必须来回跳 |
| 邮箱是运行时的**非静态内部类**，直接读写运行时字段                             | 顶层类 + `IndexRemoval` 回调；运行时只通过具名方法（`tryMarkEnqueued`/`markIdle`/`tryRemove`/`hasPending`…）读写邮箱状态                     | 原来 8 个可变字段在同一个类里"随便碰"，改动容易破坏串行/回收不变式              |

### 改设计

| 问题                                              | 改法                                                                                                  |
|-------------------------------------------------|-----------------------------------------------------------------------------------------------------|
| `createConfigured(...)` **13 个参数**（且是测试专用的"后门"） | 引入不可变参数集 `ActorRuntimeSettings`（7 字段，含策略对象），删掉 13 参方法；生产装配在 `ActorRuntimeFactory`，单测构造参数集           |
| 触发策略构造散落 7 个阈值参数到调用方                            | 收敛为 `ActorRecycleTriggerPolicy.of(...)`（策略构造只属于策略类）                                                 |
| 4 个提交方法各有一份"取邮箱 → 入队 → 退休重试"循环                  | 统一为 `ActorRuntime#submitToMailbox(...)`；关闭异常按路径区分（void 抛 `RejectedExecutionException`，有返回值写 future） |
| 级别/关闭语义归一化在运行时与邮箱各有一份（共 4 处）                    | 收敛到 `ActorShutdownDisposition.normalize`                            |
| `ActorRuntime` 是 `public`，但包外**零引用**            | 降为包内可见；`ActorManager` 的原始 actorId 提交方法同样降级（业务应走模块入口）                                                |
| 缺少包级说明，读者不知道哪些是对外 API                           | 新增 `package-info.java`（对外 API / 内部实现 / 三条铁律）+ `actor-key-rules.md` §0 包结构                           |

### 删除

- `ActorRuntime.createConfigured`（13 参，测试后门）；
- `ActorRuntimeDefaults` 中 7 个只被上述 13 参路径使用的回收阈值常量（已由配置层的默认值 + `ActorRecycleTriggerPolicy.of`
  承担）；
- `ActorRuntime` 的 6 个已失效 import 与 2 个归一化静态方法；
- 邮箱上重复的 `completePending` 间接层（`PendingMessage.run` 直接完成 future）。

### 保留（有意不拆）

- `ActorRuntimeConfig`（587 行）：配置加载 + 读取 + 校验内聚在一个对象里，且大量是字段文档；
  拆分会把 `SharedConfig`/`RuntimeProfileConfig` 两个嵌套配置模型变成跨文件引用，收益不抵改动面。
- `ActorLifecyclePolicy`（361 行）：策略模型 + 模板工厂，职责单一。

### 验证

- `javac -Xlint:all`：misc/global/mainserver 三个源集**本包 0 真实告警**
  （唯一 `this-escape` 在未改动的 `SwornWarZoneManager`；`[path]` 警告来自本机 .m2 里缺失的传递依赖）。
- 用例：`上游基础框架工程` **44 项**、mainserver **22 项** 全绿；重构期间新增的 5 项（`ActorTypeContractTest`）覆盖模块契约。
- 结构化重构过程中被用例抓到的**真回归**：`submit(actorId, ActorTask)` 在 runtime 关闭后由
  `RejectedExecutionException` 变成 `IllegalStateException`（`ActorRuntimeShutdownTest#shouldRejectSubmitAfterShutdown`
  失败），
  已按"void 抛拒绝异常、有返回值写 future"的两套语义修正 —— 这正是保留用例的价值。

## 13. 缺陷排查与修复（本轮）

排查方式：先写**探针用例**证明缺陷存在（跑失败=证据），再修，再确认用例转绿且全量不回归。

### 已修（有测试锁定）

| # | 缺陷                                                                                                                           | 影响                                                                                                                                | 修法与证据                                                                                                                                                                                                                |
|---|------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 1 | **关服不给有状态 actor passivation**：`shutdownGracefully` 只做"停止接收 → 丢弃可丢弃 → 排空 → 强制收敛"，`forceShutdown` 还把在途 passivation 直接 `fail` 掉 | 默认策略 `ALWAYS_ALIVE` 下回收器永不发起 passivation，于是 `onPassivate` **从不执行** → 业务待落库状态在进程退出时静默丢失（`UserSwornTeamActor` 的结余积分正是这种形态）          | `shutdownGracefully` 新增"关服 passivation"阶段：对仍持有 actor 的邮箱投递一次（**不看生命周期策略** —— 关服问的是"有没有状态要保存"），等待期反复补投（首投时可能正忙），收敛时对残留 actor 回调 `onDestroy`。探针 `ActorShutdownPassivationTest`（2 项）修复前 `expected:<1> but was:<0>`，修复后绿 |
| 2 | **per-actor 生命周期策略被静默忽略**：`shouldStartRecyclerThread()` 只看 runtime 默认策略与触发策略                                                 | 业务在入口里覆写 `mailboxLifecyclePolicyOf` 指定 `IDLE_*`，当默认是 `ALWAYS_ALIVE` 且触发策略无数量/压力通道时，回收线程根本不启动 → 邮箱永不回收，"按 actor 定制回收"这个对外 API 形同虚设 | 回收线程支持**按需启动**（`ensureRecyclerRunning`）：创建邮箱时若该邮箱自己要求回收则启动。探针 `ActorRecyclerActivationTest`（2 项：覆盖生效 + 对照组零开销）修复前失败，修复后绿                                                                                             |
| 3 | **关闭等待的判定窗口**：`hasMustConsumePendingWork` 只看"队列非空"                                                                           | 执行线程已把消息 `poll` 出队、尚未登记"必须消费"计数的一瞬间队列为空 → 关闭流程误判已排空并提前收敛（那条消息还在跑，但没人等它）                                                           | 判定改用 `ActorMailbox#isBusy()`（运行中/在 ready/在溢出/有积压，与回收判定同一口径），并顺手把重复表达式收敛为该单个方法                                                                                                                                        |
| 4 | **数量触发的语义与文档不符**：实现是"冷却到点 **或** 增长达标"，文档写"两次触发之间的最小冷却时间"                                                                     | 排查时会按错误文档理解限流行为（以为 120s 内最多扫一次）                                                                                                   | 文档与 XML 注释改为准确描述（冷却 = 兜底节拍；触发后计数刷新，仍受增长门槛限制），并在 `ActorRecycleTriggerState` 写明这是刻意的 OR 语义                                                                                                                             |
| 5 | **userId 探针解析口径不一致**：`userIdLivenessProbe` 按最后一个 `:` 截字符串，框架其它地方用 `ActorKey.decode` 的严格三段格式                                  | 非标准 actorId 上两套口径可能给出不同结论（一个判离线、一个判无法解析）                                                                                          | 统一改用 `ActorKey.decode`（解析失败仍视为存活，避免误删）。〔2026-09-23：该适配方法与 `whileOnline` 一起删除，改为 `ActorMailbox` 在判定侧直接 decode（解析失败**不回收** + WARN），见 §25.5〕                                                                                                                                                                               |
| 6 | 我自己上一轮引入的坏味道：`submitToMailbox` 用**传入的方法名字符串**决定"抛异常还是写 future"（`retiredIsFatal(kind)`）                                       | 隐式约定，改方法名会静默改行为                                                                                                                   | 收尾动作交回调用方：本方法只重试并返回（`null` = 重试耗尽），无返回值路径用 `Boolean` 承接；删掉字符串分支与 `ACCEPTED` 哨兵                                                                                                                                       |

附带删除的死代码：`ActorRuntimeSettings.minimal(...)`（无人调用）、`ActorMailbox#capacity()`（反射只读字段，方法多余）、
`ActorLifecyclePolicy#tryParseActorTailId`（被 `ActorKey.decode` 取代）。

### 已确认但**未修**（设计取舍或需要决策，如实列出）

> **2026-10-26 复核：原表 5 条里 3 条已经不再成立**（代码后来改了，表没跟上）。
> 逐条对照见下，**留着对照是因为"当初为什么算未修"本身有信息量**；
> 判据：这张表如果与代码不符，会让人去做一件已经做过的事。

| # | 现象 | 判断 | 2026-10-26 复核 |
|---|------|------|-----------------|
| 1 | `forceShutdown` 不清理 `mailboxMap` | 邮箱与其队列在 runtime 对象被 GC 前保留。关闭后不再接受提交，因此只是短暂驻留；若要支持"关闭后可重启"再考虑清理 | **已不成立**：`ActorRuntime#forceShutdown` 末尾就 `mailboxMap.clear()`（第 1299 行），并写明竞态安全性（提交侧先过 `closed()` 检查；越过的会 `putIfAbsent` 一个新邮箱，随后被立即失败，代价只是多一个待 GC 对象）。注释里给了量级：2 万 actor 约 4~6MB |
| 2 | runtime **不可重启**：`active`/`shutdownStarted` 永久置位 | 当前没有"重新初始化"需求；如将来有，需要显式 `restart()` 语义（并明确 mailboxMap 与 actor 状态如何处理） | **仍成立**，但语义已经定死为"**重建而不是重启**"：`ActorManager` 发现映射里的 runtime 已关闭会**重建一个新实例接管**（见其类注释），重建后邮箱与 actor 状态为空 —— 所以不需要 `restart()`，也不要加 |
| 3 | `dispatchLoop` 里"提交虚拟线程失败 → 重新入队"在**执行器已关闭**但 runtime 未关闭时可能反复重试 | 只会在 JVM 关闭阶段出现，且 `forceShutdown` 会先置 `active=false` 让循环退出；暂不加复杂度 | **已不成立**：`ActorRuntime#onScheduleFailure` 已有**放弃分支** —— 连续失败达到 `ActorRuntimeDefaults.SCHEDULE_FAILURE_TOLERANCE` 就 `failPendingForClosedRuntime()` + ERROR 日志（"give up scheduling mailbox (executor unavailable)"）。用例 `ActorScheduleFailureTest`（3 条）守着 |
| 4 | 模块登记表没有注销能力（`registerModule` 只增不减） | 一个进程一套模块名，正常使用不构成问题；面向的是"动态卸载模块"这种尚未存在的需求 | **已不成立**：`ActorManager#unregisterModule(String, Class<?>)`（第 181 行）与 `discardTypeMailboxes(String)`（第 257 行）都在，登记表是 `TypeRegistry`、存量邮箱盘点在 `ActorMailboxInventory`。用例 `ActorTypeUnregisterTest`（3 条）+ `ActorTypeRebindGuardTest`（4 条，含"卸载后禁止重新绑定，直到显式丢弃存量邮箱"） |
| 5 | `ActorRuntimeConfig` 未拆分 | 配置加载 + 读取 + 校验内聚，拆分会把嵌套配置模型变成跨文件引用；收益不抵改动面（详见 §12） | **仍成立**。行数从写这条时的 587 变成 **525**（其它重构顺带瘦了），结论不变 |

### 本轮全量验证

- `上游基础框架工程` **48 项**（新增 `ActorShutdownPassivationTest` 2 项、`ActorRecyclerActivationTest` 2 项）全绿；
  mainserver **22 项**全绿；三个源集 `-Xlint:all` 本包 **0 告警**。

## 14. 未修项的处理（本轮：按决策逐项落地）

上一轮列出的"已确认但不修"五项，按决策处理如下（`ActorRuntimeConfig` 判定为**不是缺陷**，保持不拆）。

### 14.1 `forceShutdown` 清理邮箱索引（方案 A，已修）

`forceShutdown` 末尾 `mailboxMap.clear()`。安全性：提交侧先过 `closed()`；已越过该检查的提交会
`putIfAbsent` 一个新邮箱并随即被 `active=false` 判定清空（消息立即失败，不悬挂），代价只是一个待 GC 的邮箱。
收益：关闭后不再保留 N 个空邮箱（2 万 actor ≈ 4~6MB），也避免"关闭过又重启"场景把旧壳带进新周期。
用例：`ActorRuntimeShutdownTest#shouldClearMailboxIndexOnShutdown`（清空 + 关闭后提交仍干净失败）。

### 14.2 runtime 关闭后由 Manager 重建实例（方案 B，已修）

`ActorRuntime#isShutdown()` 新增；`ActorManager#runtime(profile)` 改为 `runtimes.compute(...)`：
映射里的实例已关闭时**新建一个接管**，而不是尝试复位（关闭是终态：`dispatcherExecutor.shutdownNow()` 不可逆）。

- 业务侧无感（提交照常成功）；
- 重建后邮箱与 actor 实例为空，有状态 actor 的状态由关闭流程的 passivation 负责落库（依赖前面已修的关服 passivation）；
- `compute` 保证并发调用只创建一个实例。
  用例：`ActorManagerRuntimeRebuildTest`（关闭 GLOBAL 档位 → 提交 → 断言映射里换成了新实例且消息正常执行）。

### 14.3 dispatcher 提交失败的两条路径（3a + 3b，均已修）

|                               | 原状                                                                                                                  | 现状                                                                                                     |
|-------------------------------|---------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------|
| **3b：抛 `Error`**              | `catch (RuntimeException)` 捕不到 → 上抛到外层 `catch (Throwable)` 只记日志 → **并发许可永久泄漏 + 邮箱 `running` 永远为 true**（消息不执行、也永不回收） | 改为 `catch (Throwable)`：归还许可、`markIdle`、按连续失败次数决定重试或放弃                                                  |
| **3a：持续抛 `RuntimeException`** | 无条件重新入队 → ready 队列始终非空 → `pollFirst` 立即返回 → 高频自旋，消息既不执行也不失败                                                         | 新增 `scheduleFailureStreak`（成功即清零）：连续失败达到 `SCHEDULE_FAILURE_TOLERANCE=8` 时不再自旋，改为让该邮箱待处理消息**快速失败** + 告警 |

为了让这条路径可测，给 runtime 加了**正当的依赖注入接缝**：mailbox 执行器从静态常量变成字段，
`ActorRuntime#createWithMailboxExecutor(settings, executor)` 供单测注入失败执行器（原先我试图用反射替换
`dispatcherExecutor`，但那是"跑 dispatcher 线程"的执行器，不是执行 mailbox 的那个 —— 用例失败暴露了这个误判）。
用例：`ActorScheduleFailureTest`（3 项：持续拒绝 / 抛 Error / 偶发两次后自愈）；
敏感性验证：把 `catch (Throwable)` 还原成 `catch (RuntimeException)` → **只有 Error 那条失败**（1:1）。

### 14.4 模块注销（一次做全，已修）

`ModuleActorEntry#shutdownModule()` → `ActorManager#unregisterModule(module, entryType)`，三件事一起做：

1. **先移除绑定**：此刻起该 module 的新提交在 `runtimeFor` 处以 "module not registered" 立即失败
   —— 这是"存量队列只会变空"的前提，也是卸载能收敛的关键；
2. **再摘除存量邮箱**：`ActorRuntime#removeMailboxesOfType(module, timeout)`：投递一次 passivation →
   等待空闲与 passivation 完成（超时即停）→ **策略不参与**的强制摘除（`tryRemove(..., ignoreLifecyclePolicy=true)`）；
3. **最后回收模块许可**：`modulePermits.remove(module)`。

安全性（两条边界都有用例锁定）：

- **卸载不会成为丢数据的理由**：强制摘除仍要求"状态已保存" —— 邮箱为空闲 **且**（无 actor 或
  `stateSavedByPassivation`）。后者是为本次新增的**粘性标记**：`passivationApproved` 会被
  `finalizePassivation` 立刻消费掉，无法用于"之后才发生的摘除判定"；任何新业务消息入队都会把它清掉
  （新消息可能带来未保存的新状态）。passivation 失败（`RETRY_LATER`）的邮箱因此**保留** + 告警。
- **注销后同名 module 可重新绑定另一个入口类**（模块重建路径），这是"移除绑定"带来的自然能力。

排查过程中还修正了一个**同类窗口缺陷**：原先"需要 passivation 的候选集合"取的是"当前已有 actor 实例的邮箱"，
于是**邮箱已建、首条消息尚未执行**（actor 还没被创建）的邮箱会漏掉 passivation —— 这在卸载场景被用例抓到
（邮箱状态 dump 显示 `stateSavedByPassivation=false` 且无 actor 交付），在关服场景同样存在。
现在统一改为取 `ActorMailbox#mayHoldState()`（= 绑定了 actor 工厂）的邮箱，并在等待循环里**每轮补投**。

用例：`ActorTypeUnregisterTest`（3 项：摘除 + 停止路由 + passivation/onDestroy；passivation 失败则保留；
注销后可换入口类重绑）。测试支撑新增 `describeMailbox(...)`：把邮箱内部标记一次打全，
让"为什么摘不掉"直接出现在断言消息里。

### 14.5 `ActorRuntimeConfig`（587 行）——不是缺陷，不拆

判定依据：它是"配置对象 + 加载 + 校验"的内聚单元；真正撑起行数的是逐字段文档（去掉文档约 300 行），
而文档正是该类最有价值的部分。拆 loader 会把 `SharedConfig`/`RuntimeProfileConfig` 变成跨文件嵌套引用，
收益不抵改动面。

### 本轮验证

- `上游基础框架工程` **56 项**（新增：关服索引清理 1、runtime 重建 1、调度失败 3、模块注销 3 = 8 项）全绿；
  mainserver **22 项**全绿；
- 三个源集 `-Xlint:all`：misc / global **0 告警**，mainserver 仅 1 条预存在的 `this-escape`（未改动的类）；
- 敏感性验证：3b 的守卫还原后仅对应用例失败（1:1）。

## 15. 缺陷排查第二轮（D1–D6，全部已修）

第一轮修的是"机制性"缺陷（关服 passivation、策略覆盖、调度失败、模块注销）；
这一轮集中排查**有状态链路的边角**，其中 D2 用探针实证、D3 用敏感性验证确认用例有效。

| #      | 缺陷                                                                                                                                      | 证据 / 根因                                                                                    | 修法                                                                                                                                                                             |
|--------|-----------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **D1** | 文档与实现矛盾：`ActorFactory`/`createActor` 的 javadoc 写"返回 null = 按无状态处理"，实现却 `throw new IllegalStateException("actor factory returned null")` | 两处 javadoc vs `ActorRuntime#ensureActor`                                                   | 修**文档**（保留 fail-fast）：明确"返回 null 是配置错误"；"按无状态"是**模块级**决策（由 `actorFactoryOf` 返回 null 表达），避免业务以为能按 key 静默降级                                                                      |
| **D2** | 模块**重绑**会复用上一周期的 actor 实例（跨周期状态串味）                                                                                                      | 探针：卸载时 passivation 失败 → 邮箱保留（按设计不丢状态）→ 换入口类重绑 → 提交同一 actorId → `createdActors` 仍为 1（拿到旧实例） | 新增 `retiredModules` 记录 + 重绑时 `requireNoOrphanMailboxes`（**fail-fast**，报错含 `orphanCount`、样例 actorId、处理建议）；配套显式逃生口 `ActorManager#discardTypeMailboxes(module)`（危险动作，确认状态可弃时使用） |
| **D3** | `detachActor()` 是"读-置 null"两步且无锁，摘除路径有三条（回收/关服/卸载）+ `ConcurrentHashMap` 遍历弱一致 → **同一实例的 `onDestroy` 可能被调用两次**                           | 并发派发销毁回调的回归用例                                                                              | `detachActor()` 在 `submitLock` 内完成（恰好一次）；用例：200 轮 × 2 线程并发派发，断言 onDestroy 总数 == 200。**敏感性验证**：还原无锁版本 → 该用例 1:1 失败                                                              |
| **D4** | sworn 接入缺口：`SwornUserActorModule` 的 `addHistoryScore/addChestScore/snapshot` **生产代码零调用**（只有单测与 javadoc），即"actor 建好了但没人投递"               | 全仓库 grep                                                                                   | `SwornEventHandler#finishTask` 的历史/宝箱积分改为投递给 actor（每日/每周仍同步写，因为承担每日上限判定）；并给 actor 加**时间窗即时落库**（`FLUSH_INTERVAL_MILLIS=5s`）—— 读路径仍是 DB，不设时间窗会让增量直到回收/关服才可见                      |
| **D5** | 卸载用的"一次性标记"`shutdownPassivationRequested` 永不清除 → passivation 失败后：① 卸载自身不再重试（只等到超时）；② **吞掉随后关服的那次机会**（该 actor 的最终状态不再尝试保存）               | 代码路径                                                                                       | 去掉"一次性"语义，改为"**在途 + 退避节流**"：`requestShutdownPassivation` 尊重 `passivationRetryAtMillis`（现有 5s→2min 退避），`RETRY_LATER` 后标记自然可再次投递；用例验证"失败后有重试机会、且退避窗口内不重复"                        |
| **D6** | 关服补投列表用 `removeIf` 收缩：某邮箱"已保存成功"后被移出列表 → 之后又有新消息到达时**再也没人评估它**（那条消息的状态不保存）                                                              | 代码路径                                                                                       | 每轮对**全部候选**尝试（只剔除已摘除的），"是否需要再保存"由邮箱自己按 `stateSavedByPassivation && !isBusy()` 判断；用例验证"新消息到达后必须能再次投递"                                                                           |

### 本轮验证

- `上游基础框架工程` **62 项**（新增 6 项：重绑守卫 3、passivation 语义 3）全绿；mainserver **22 项**全绿；
- `-Xlint:all`：misc/global **0 告警**，mainserver 仅 1 条预存在的 `this-escape`；
- 敏感性验证：D3 的锁还原后仅对应用例失败（1:1）。

### 仍需业务决策（不在本轮范围内）

- D4 之外，**宝箱余额的读路径**仍是 DB：actor 的时间窗把滞后压到 ≤5s；若要"零滞后"，
  需要把读路径也改成 actor-aware（查询 actor 快照 + DB 合并），那是一次业务侧改造。
- `SwornTeamActorModule` 的队伍维度 actor 目前只有 `planQuit` 一个真实用途（详见 §13）。

## 16. 第三轮排查（E1–E4）+ 注释规范落地

### 16.1 注释规范：`.java` 里不再使用 Markdown

问题：IDE 与评审界面不渲染 Markdown，`**加粗**`、反引号、`|` 表格在 `.java` 里只是噪声。
处理：

- 写了转换脚本（只处理注释片段、跳过字符串字面量），把 `**x**` → `<b>x</b>`、
  反引号 → `{@code …}`（内容含 `{`/`}` 时只去反引号，避免破坏 `{@code}` 的语法）；
- 覆盖范围：`misc/actor` 共 13 个文件 60 处加粗 + 1 处反引号；顺带清理本轮改到的
  `mainserver/zz/sworn_friendship` 共 9 个文件 45 处加粗；
- 复查口径：注释片段内 `**`、反引号、`#` 标题、`|` 表格、`---`、`~~`、代码围栏**全部为 0**
  （`SwornDao` 里 44 个反引号是 SQL 标识符引用，属于代码字符串，不在清理范围）；
  `<b>` 与 `</b>` 完全配对；编译与用例不受影响。
- 规则写入 `.github/copilot-instructions.md`（仓库级约定：Markdown 只允许出现在 `.md` 文件里），
  并在 `actor-key-rules.md` §0 加了模块内的提醒。

### 16.2 本轮发现的缺陷（全部已修）

| #      | 缺陷                                                                                                      | 影响                                                                     | 修法                                                                                                                                                       |
|--------|---------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------|
| **E1** | `ActorManager#discardTypeMailboxes` 缺前置校验：可以对**仍在绑定中**的 module 调用                                     | 该 API 故意跳过"状态已保存"检查，误调用会直接丢掉活跃 actor 的状态（静默丢数据）                        | 加护栏：module 仍绑定时直接抛 `IllegalStateException`（报错说明原因与处理方式）；javadoc 明确"只对已注销模块有意义"、"可能部分成功，需重试"。用例：`shouldRefuseDiscardingMailboxesOfBoundModule`（并断言邮箱未被误删） |
| **E2** | `UserSwornTeamActor` 时间窗落库失败时**不推进时间窗**                                                                 | 依赖故障期间，其后每条消息都会立刻再试一次落库 → 每条一次失败 DB 调用 + 一条 error 日志（DB/日志压力，且掩盖真实失败率） | 失败也推进 `lastFlushAtMillis`（由 5s 时间窗节流），真正兜底仍交给 passivation                                                                                                |
| **E3** | `SwornEventHandler#finishTask` 把积分结算改成投递 actor 后，投递失败会**抛出**并打断结算                                       | 原同步 DAO 写不会抛；改造后"模块未注册 / 运行关闭 / 邮箱满"会变成异常冒泡到事件总线 → 玩家白做任务              | try/catch 后**退回同步落库**（`SwornDao.batchIncrUserScore`），失败路径不丢积分                                                                                            |
| **E4** | `ActorRuntime` 里 `countMailboxesOfType` / `sampleMailboxIdsOfType` / `mailboxesWithPrefix` 三处重复遍历逻辑 | 维护成本（改一个漏一个）                                                           | 统一走 `mailboxesWithPrefix`，另外两个改成基于它的组合                                                                                                                   |

顺带修正了 E3 修复过程中我自己引入的一个**双写风险**：原先在 `SwornEventHandler` 里分两次投递
（history、chest），若第一条成功、第二条失败，兜底写库会把 history 再写一遍（积分多发）。
现在新增 `SwornUserActorModule#addScore(userId, historyDelta, chestDelta)` ——
**一次结算一条消息**，投递失败是原子的，兜底写库因此安全。

### 16.3 本轮验证

- `上游基础框架工程` **63 项**（新增 E1 用例 1 项）全绿；mainserver **22 项**全绿；
- 三源集 `-Xlint:all`：misc/global **0 告警**，mainserver 仅 1 条预存在的 `this-escape`；
- 注释规范复查：注释片段内 Markdown 标记全为 0（脚本+人工抽查）。

## 17. 第四轮：注释↔代码一致性审计 + AutoCloseable 结论

### 17.1 审计方法（机械 + 人工）

1. **悬空引用扫描**：抽取全部 `{@link ...}`，逐个解析类型/成员是否存在（含嵌套类型）；
   结论：**0 处悬空**；外部类型引用（JDK/`OfferResult` 等嵌套）人工确认。
2. **成员级引用扫描**：注释里出现 `Type#member` 形式的，逐个在对应文件里查成员名；
   结论：**0 处指向不存在的成员**。
3. **数值型断言核对**：把注释里的数字与常量逐一比对（`IDLE_5_MIN/30_MIN`、
   `ActorOfflineRecyclePreset` 的 30/120/300/600 秒〔该枚举已于 2026-09-23 删除，
   改用 `ActorLifecyclePolicy.subjectOffline(name, Duration)`，见 §25.3 / §25.5〕、passivation 退避 5s→2min、
   触发阈值下限 1000ms、容忍次数 8、时间窗 5s、关闭 15s、时间片/容量等）——全部一致。
4. **机制性描述核对**：重点看"由谁调用/在哪个线程/几步骤"这类描述（最容易在重构后失真）。

### 17.2 本审计发现并修掉的 5 处不一致

| # | 位置                                                      | 问题                                                                   | 修法                                                                                                                                                            |
|---|---------------------------------------------------------|----------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 1 | `ActorMailbox#requestShutdownPassivation` javadoc       | 仍写"本次关服尚未投递过（**每个邮箱最多一次**）"，而 D5 修复早已把一次性标记改成"在途 + 退避节流 + 新消息重新武装"   | 重写为按判定顺序编号的完整说明（7 条），并点明"新消息会重新武装"这一关键点                                                                                                                       |
| 2 | `ActorManager` 类声明                                      | 声明为 `public`，却被 `package-info` 描述为"内部实现"；且包外**零引用**（会诱导业务绕过模块契约直接提交） | 收窄为包内可见（类、`INSTANCE`、`registerModule`/`unregisterModule`/`discardTypeMailboxes`/`modulePermit`/`submit`/`shutdown` 全部去 public），并在类 javadoc 写明"为什么不是 public" |
| 3 | `ActorRuntime#close()` 的 javadoc 示例                     | 示例调用 `ActorRuntimeSettings.minimal(4, 64)` —— 该方法已在去死代码时删除           | 改为用 `ActorRuntimeSettings` 参数集的真实用法，避免示例指向不存在的 API                                                                                                            |
| 4 | `ActorRuntime` 类 javadoc + `shutdownGracefully` javadoc | 关闭步骤描述漏掉最关键的"给有状态 actor 最后一次 passivation"，且写成"四步"实际是五步               | 两条都补齐为五步（停止接收 → 丢弃可丢弃 → passivation → 排空必须消费 → 强制收敛：onDestroy + 清索引）                                                                                          |
| 5 | `ManagedActor` 钩子表 + `ActorRuntimeDefaults`             | "回收时直接销毁…（默认，零开销）"不准确（有状态模块仍会走一次 passivation 消息）；"超过本阈值"与 `>=` 不符    | 改为"框架投递一次 passivation、默认实现直接 DESTROY，业务无需写代码；真正零开销的是无状态模块"；"超过"→"达到"                                                                                          |

### 17.3 `AutoCloseable` 是否合适：结论与落地

**结论：合适，但要写清使用禁忌；生产代码不应把 runtime 放进 try-with-resources。**

- 它**确实是资源持有者**（1 个 dispatcher 平台线程 + watchdog/回收 2 个定时任务 + 一组邮箱），
  实现 `AutoCloseable` 让"单测/短生命周期"场景能靠语言机制保证释放；
- 选 `AutoCloseable` 而不是 `Closeable`：后者是 IO 语义（`close` 抛 `IOException`），本类不碰 IO；
- 本类 `close()` **不声明受检异常**（比接口更窄，这是推荐做法）→ try-with-resources 无需 catch；
- 幂等（`shutdownStarted` 的 CAS 保证重复调用无副作用），符合 `AutoCloseable` 的"可重复调用"预期；
- **禁忌**：① 它是进程级长生命周期资源（每档位一个），随方法作用域关闭等于停玩法；
  ② `close()` 会阻塞到默认超时（等待"必须消费"排空），在请求线程里不可控 ——
  生产应显式 `shutdownGracefully(自己的超时)`；③ 关闭不可逆（要恢复得让 `ActorManager` 重建实例）。

落地：`close()` 的 javadoc 写清上述语义 + 正确示例；新增用例
`ActorRuntimeShutdownTest#shouldSupportTryWithResourcesForShortLivedRuntime`
（块内可用 → 离开作用域自动关闭 → 关闭后提交快速失败）。

### 17.4 本轮验证

- `上游基础框架工程` **64 项**（新增 try-with-resources 用例 1 项）全绿；mainserver **22 项**全绿；
- 三源集 `-Xlint:all`：misc/global **0 告警**，mainserver 仅 1 条预存在 `this-escape`；
- `ActorManager` 收窄后全仓库编译通过（包外确实零引用）。

## 18. 第五轮：控制面与可观测性缺陷（F1–F8，全部已修）

本轮起点是"继续排查"，共 8 项，均给出实证或明确取舍后才动手。用户逐项指定了方案。

### 18.1 F1 模块许可占窗口 → 热点模块饿死其它模块（**已用探针实证**）

- **根因**：模块许可原先在邮箱的执行循环里 `acquire`（发生在 dispatcher 已取到窗口许可之后）。
  当时的收敛机制（`moduleWindowDivisor = 2`）允许热点模块有"窗口/2 个在跑 + 窗口/2 个在等"，
  把整个窗口占满，其它模块的消息**只能等热点模块的慢消息结束**。
  （该收敛机制已于 2026-09-21 删除，换成预算校验，见 §24；本节的修复与它无关，仍然有效。）
- **实证**：窗口 2、每模块许可 1 的探针场景下，修复前另一个模块的首条消息延迟 **848ms**，修复后 **1ms**。
- **修法**：dispatcher 改为**先 `tryAcquireTypePermit()`（非阻塞）再取窗口许可**；拿不到就
  `markIdle()` + 退让 `MODULE_PERMIT_RETRY_PARK_MS`(1ms) + `requestScheduleForRetry()`（**恒入队尾**，
  否则会变成"出队→抢不到→插回队头"的自旋）。许可在 `runMailbox` 收尾与 `onScheduleFailure` 里归还。
- **语义变化（需知悉）**：**模块许可的粒度变成"一整片"**，不再是"单条消息"。同一模块的两个邮箱
  不再交替执行同一片里的不同消息 —— 对单 actor 的串行语义没有任何影响（跨 actor 本来就没有顺序保证）。
- 回归用例：`ActorTypePermitIsolationTest`（① 不饿死其它模块；② 模块额度仍然生效，峰值 = 1）。

### 18.2 F2 主体在线判断在共享回收线程上同步执行（**不做"每次判断加线程/超时"**）

- 事实：回收线程只有 2 个、服务所有 runtime；判断若做 DB/RPC，会把所有档位的回收一起拖死。
- **为什么不加线程/超时**：那等于"每个 actor 每轮扫描"都多一次任务提交（2 万 actor / 30s ≈ **667 次/秒**），
  代价远大于收益 —— 这正是用户点出的"太多线程去做回收没有意义"。
- **落地三件套**：
  1. **测量 + 限流告警**：邮箱侧 try/finally 测量判断耗时，回调
     `ActorRuntime#onProbeCompleted`；超过 `PROBE_SLOW_WARN_MS`(50ms) 打 WARN
     （带 actorId 与 policy 名），同一 runtime 每 `PROBE_SLOW_WARN_INTERVAL_MS`(60s) 最多一条；
  2. **扫描时间预算**（见 F4）：单次扫描最多占用回收线程 `RECYCLE_SCAN_TIME_BUDGET_MS`(200ms)；
  3. **文档约束**：约束原先挂在"主体在线判断"上（`ActorSubjectAlive#register` 与
       `subjectOffline` 的 javadoc），2026-09-24 随该策略移除 ——
       恢复时要一并恢复这条约束：**任何在回收线程上同步执行的业务回调都必须是非阻塞的本地查询**。
       〔原表述：`ActorOfflineRecyclePreset` javadoc 明确写"判断在共享回收线程同步执行，**禁止 DB/RPC**"〕

### 18.3 F3 消息级别归一化静默降级 → 该维度已整体删除（改由 FIFO + 关闭语义表达）

- 缺陷（当时）：原先 null 归一成 `NON_CRITICAL`，而 `ActorTask`/`ActorMessage` 的接口默认是 `CRITICAL`
  —— 同一份"未显式指定"的语义出现两种结果，且 null 这种**明显是写错了**的情况被静默降级。
- 当时的修法：`normalize(null)` 返回 `CRITICAL`，与接口默认对齐。
  **2026-12-07 起整个级别维度已删除**（`ActorMessageLevel` 连类型一起去掉），这条历史缺陷随之消失；
  同一套归一化思路保留在关闭语义上 —— `ActorShutdownDisposition` 的 null 仍取保守值 `MUST_CONSUME`
  （宁可多消费，不可静默丢）。

### 18.4 F4 回收扫描"全量一轮"随 actor 数线性变长 → 批量自适应 + 时间预算

- 缺陷：批量固定 1024 时，一轮 = `ceil(N / 1024) × 周期`。2 万常驻 actor + 30s 周期 ⇒ **10 分钟一轮**，
  于是"空闲 5 分钟回收"实际变成 15 分钟 —— 回收延迟失去上界。
- 修法：`ActorRuntime#resolveScanBatch(actorCount, intervalMs, configuredBatch)`：
  ```
  批量 = clamp( max(下限, ceil(N × interval / 目标一轮时长)), 1, max(1, N) )
  目标一轮时长 = RECYCLE_SCAN_TARGET_FULL_PASS_MS = 300_000ms
  ```
  再加**单次扫描时间预算** `RECYCLE_SCAN_TIME_BUDGET_MS`(200ms)：扫到预算就停，光标留在原处，
  下个周期继续（分段扫描天然可中断）。两者一个管"延迟上界"、一个管"不拖死控制面线程"。
- 数量级：2 万 actor / 300s 周期 → 批量自动抬到 2 万（一轮跑完，300s ≤ 300s）；
  2 万 actor / 1s 周期 → 批量 67 ⇒ 但下限 1024 生效 ⇒ 20 轮 × 1s = 20s。
- 回归用例：`ActorRuntimeMaintenanceTest`（下限行为 + 封顶到 N + **全量一轮 ≤ 目标时长的属性断言**
  （N ∈ {1,100,5k,20k,100k} × 周期 ∈ {1s,30s,300s}）+ 大批量确实被放大）。

### 18.5 F5 慢消息不可见（把窗口许可吃光却零日志）→ 时间片计时 + 限流告警

- 缺陷：一条 `while(true)`/无超时的阻塞消息会**永久占住一个窗口许可**；十几天这样的 actor
  就能把整个 runtime 打死，而且**没有任何日志**。
- 修法：`runMailbox` 首尾调 `markSliceStarted()/markSliceFinished()`，邮箱加入 runtime 的
  `runningSlices` 集合；dispatcher 看门狗每秒调用 `warnSlowSlices()`，对
  `runningSlices`（≤ 窗口大小，**绝不遍历 mailboxMap**）里超过 `SLOW_SLICE_WARN_MS`(5s) 的邮箱按
  actorId 打 WARN，同一 actor 每 `SLOW_SLICE_WARN_INTERVAL_MS`(60s) 最多一条。
- **只告警不中断**：中断虚拟线程会把业务写操作打断在半途，比"卡住"更难排查。
- 度量口径：计时覆盖**一次 mailbox 执行**（一个时间片，含"许可富余时的自续跑"），
  因此告警语义是"这个 actor 的执行体长时间不返回"，正是排障需要的信息。

### 18.6 F6 跨天刷新快照并发重复计算 → 单线程闸门（方案 2：读路径刷新加闸门）

- 缺陷：多个线程同时发现"跨天了"就会**同时**各自算一遍全量快照，白烧 CPU（游戏服不可变快照 + 原子发布）。
- 修法：`SwornTeamSnapshotIndex` 加 `AtomicBoolean dailyRefreshGate`：抢到闸门的线程负责刷新，
  抢不到的线程**先用旧快照继续服务**（读路径不能阻塞），刷新完成后发布新快照。

### 18.7 F7 运行态不可观测 → `ActorRuntimeStats` + `ActorRuntimeMonitor`

- 缺陷：邮箱数、队列深度、背压拒绝次数、passivation 失败次数只存在于内部字段，
  线上无法回答"背压是否发生、回收是否生效、执行器是否不可用"，排障只能翻日志。
- 修法：`ActorRuntime` 增加 `profile` 字段与 `rejectedSubmissions` / `scheduleFailures` /
  `passivationFailures` 三个计数（邮箱侧在 `offer` 失败与 `onPassivationRetryLater` 时回调 owner 累加），
  并提供 `stats()`；对外只读门面 `ActorRuntimeMonitor.snapshot()` / `snapshot(profile)`
  返回**纯数据记录** `ActorRuntimeStats`（不持有任何内部引用，读快照不会造成状态逃逸）。
- **权限边界 = 代码可见性边界**：`ActorManager` 是包内实现（不放 public，避免业务绕过模块契约直接提交），
  而监控只需要"看"不需要"改"，因此把只读能力单独放在 public 门面上。
- 回归用例：`ActorRuntimeMaintenanceTest`（邮箱数经 monitor 可见且与 runtime 映射一致、
  邮箱满时 `rejectedSubmissions` 必须 +1、快照元素非 null 且档位唯一）。

### 18.8 F8 适配层多余 → 删 `ActorMessageAdapters`，接口直接继承 JDK 函数式接口

- 缺陷：`ActorTask`/`ActorMessage` 每次提交都要被包一层"携带元数据的适配对象"，
  纯属多一次分配 + 一层间接，且适配层本身是第三个需要维护的"提交路径变体"。
- 修法：`ActorTask extends Runnable`、`ActorMessage<R> extends Supplier<R>`（`get()` 默认转 `execute()`）；
  `PendingTask` 持 `Runnable`、`PendingMessage` 持 `Supplier`；`ActorMessageAdapters` **删除**。
  `ModuleActorEntry`/`ActorManager`/`ActorRuntime`/`ActorMailbox` 增加"显式 level + disposition"提交重载，
  入口处就把默认值解析成显式值后直接构造 `Pending*`。

### 18.9 本轮验证

- `上游基础框架工程` **73 项**（新增 `ActorRuntimeMaintenanceTest` 7 项 + `ActorTypePermitIsolationTest` 2 项）全绿；
  mainserver **22 项**全绿；
- 三源集 `-Xlint:all`：misc/global **0 告警**，mainserver 仅 1 条预存在 `this-escape`；
- F1 有**修复前后对照的实测数字**（848ms → 1ms），F4 有**属性断言**（全量一轮 ≤ 目标时长）。

## 19. 第六轮：并发窗口口径（IO 型业务，核数不是基准）

### 19.1 问题：窗口按"核数 × 2"推导，对 IO 型业务小了一个数量级

窗口的含义是"**同时在推进多少条消息**"，不是"同时占多少 CPU"。业务消息以 DB/Redis/RPC 等待为主，
因此正确口径是 Little's Law：`窗口 ≈ 目标吞吐 × 单条消息等待时长` —— **核数在这个公式里不出现**。

按"核数 × 2"推导时，生产 8 核机器只有 16 个窗口。实测（12 核、2000 条消息、每条模拟 10ms IO）：

| 窗口 | 耗时 | 吞吐 |
|---|---|---|
| 16 | 1498ms | 1335 msg/s |
| 32 | 798ms | 2506 msg/s |
| 64 | 447ms | 4474 msg/s |
| 256 | 115ms | **17391 msg/s** |
| 1024 | 113ms | 17699 msg/s（已饱和） |

窗口 16 → 256 提升 **13 倍**。被抬高的只是"同时在等 IO 的条数"，不是"同时占 CPU 的条数"
（后者由 carrier 池 `jdk.virtualThreadScheduler.parallelism` 决定，默认 = 核数）。

### 19.2 第二个（更紧的）闸门：模块额度

实测（12 核、3000 条消息、每条 10ms IO、模块额度固定 8）：

| 窗口 | 模块额度 | 吞吐 |
|---|---|---|
| 32 | 8 | 707 msg/s |
| 256 | 8 | 697 msg/s |
| 1024 | 8 | 702 msg/s |

**把窗口提到 1024 也毫无提升** —— 模块额度是独立闸门，单模块吞吐被限制在 `额度 / 单条等待时长`。
所以窗口与模块额度必须一起放大。旧配置 `moduleMaxConcurrentTasks=16` 在 8 核上被
`moduleWindowDivisor=2` 收敛成 8，正是这个数把单模块钉在 ~700 msg/s。

> 注（2026-09-21）：`moduleWindowDivisor` 已删除，收敛机制换成"预算校验"（见 §24）。
> 本节保留当时的数据与推理，因为"额度是独立闸门"这个结论与收敛机制无关，仍然成立。

### 19.3 落地

代码侧（`ActorRuntimeDefaults` + `ActorRuntimeFactory`）：

- 新增 `MIN_AUTO_WINDOW_FACTOR = 32`（IO 下界）：自动推导用
  `availableProcessors × max(windowFactor, 32)`。
  它是**下界不是封顶** —— 配置倍数更大时按配置走；配置倍数更小时按 32 生效并打 info 日志，
  避免"配了 2 却得到 256"这种不可见偏差。
- **显式 `maxConcurrentTasks > 0` 的路径完全不变**（不受核数、倍数、下界影响）——
  CPU 密集型档位与定向压测靠这条路径把窗口压小。

配置侧（`resources/actor/actor_runtime.xml`）：`windowFactor` 2 → 32、`moduleMaxConcurrentTasks` 16 → 128。

| 机器 | 窗口（每档位） | 单模块上限 `min(128, 窗口/2)` |
|---|---|---|
| 4 核 | 128 | 64（128 > 64，会打一次收敛告警 —— 说明该机器上窗口确实绑住了） |
| **8 核（生产）** | **256** | **128（本值正好等于上限，不打告警）** |
| 16 核 | 512 | 128 |
| 32 核 | 1024 | 128 |

`moduleMaxConcurrentTasks` 取 128 而不是 256 的原因：它会被 `窗口/2` 收敛，
配大了在每个模块启动时都打一条 WARN，属于纯噪声。

### 19.4 放大窗口的两个前提（写进配置注释与规则文档）

1. **下游连接池必须能承接同等在途请求**，否则排队位置只是从 actor 挪到连接池，
   还失去 `ActorRuntimeStats#rejectedSubmissions()` 这个背压信号；
2. **不要跟着放大 `maxMessagesPerSchedule`** —— 它决定"一个 actor 一次能连续占用多少窗口名额"，
   窗口 256 时保持 24 可以让热点 actor 及时让位。

### 19.5 回归用例

`ActorRuntimeWindowSizingTest`（10 项）新增/改写：

- `shouldApplyIoFloorWhenConfiguredFactorIsSmaller`：倍数 < 32 时按 32 生效；= 32 时结果一致；> 32 时按配置走（下界只兜底不封顶）；
- `shouldHonorConfiguredWindowFactor`：**高于下界**时完全按配置值生效；
- `shouldAlwaysProduceUsableWindow`：核数 0/负数按 1、倍数非法按 1，之后仍受下界保护（不产出 0 窗口）；
- `shouldHonorExplicitConfiguredWindow`：显式 1 必须保持 1（CPU 密集型压窗口）；
- `shouldReadWindowFactorFromConfig` / `shouldApplyAutoSizedWindowToRealRuntime`：XML 值为 32，且真实 runtime 窗口 ≥ `核数 × 32`。

### 19.6 配套脚本：`actor-window-tune.ps1`

放在本包目录下（与 `actor-key-rules.md` 同级），用于手动试窗口而不必手工改 XML：

```
actor-window-tune.ps1 show
actor-window-tune.ps1 set <windowFactor> <moduleMaxConcurrentTasks> [divisor]
actor-window-tune.ps1 setprofile <Global|Sworn> <maxConcurrentTasks>
actor-window-tune.ps1 bench [window] [modulePermit] [messages] [ioMillis]
actor-window-tune.ps1 restore
```

三个实现要点（都是踩过的坑）：

- **必须是 `.ps1` 而不是 `.cmd`**：该 XML 是 UTF-8 + 中文注释，cmd 的 `for /f` + `echo`
  会用控制台代码页重写文件（实测中文注释变乱码），而 `call` + 延迟展开还会吃掉文本里的 `!`
  —— 把注释起始标记 `<!--` 写成 `<--`，**直接让 XML 变成非法文档**；
- **`.ps1` 必须带 UTF-8 BOM**：否则 Windows PowerShell 5.1 按 ANSI(GBK) 读取，中文乱码并撑破字符串字面量；
- **原始副本放在脚本同级目录**（`actor_runtime.xml.pristine`），不放 `resources/`，否则会被 Maven 当资源打进 jar。

脚本每次改写后都会重新解析 XML 自检（失败即抛错不写入），并同步一份到 `target\classes` 免得重跑 Maven。

### 19.7 本轮验证

- `上游基础框架工程` **74 项**全绿；mainserver **22 项**全绿；
- 三源集 `-Xlint:all`：misc/global **0 告警**，mainserver 仅 1 条预存在 `this-escape`；
- XML 改写的完整性由脚本自检 + 人工核对（中文注释保留、`<!--` 完好、可被 `[xml]` 解析；
  `show` / `set` / `setprofile` / `restore` / `bench` 五个子命令均实测通过，`restore` 往返回到原值）。

## 20. 第七轮：逐档位窗口推导参数

### 20.1 需求

窗口推导此前只有一份全局参数（`Common.windowFactor` + 代码常量下界 32），
所有档位共用。但各档位的 IO 特征本就不同（热点玩法档位以 DB 往返为主，另一个档位可能以本地计算为主），
共用一个倍数会逼着某一方按绝对值把窗口写死，而写死又丢掉"换机器自动适配"。

本轮把推导参数**逐档位化**，两个都支持覆盖：

| 参数 | 位置 | 不填 | 填 |
|---|---|---|---|
| `windowFactor` | `<Global>` / `<Sworn>` | 继承 `Common.windowFactor` | 用本档位的倍数 |
| `minWindowFactor` | `<Global>` / `<Sworn>` | 继承 `ActorRuntimeDefaults.MIN_AUTO_WINDOW_FACTOR`（32） | 用本档位的下界 |

推导公式不变：`窗口 = 核数 × max(windowFactor, minWindowFactor)`；
显式 `maxConcurrentTasks > 0` 仍然优先于一切。

### 20.2 为什么下界也要可覆盖（而不是只开放倍数）

只开放倍数会留一个陷阱：把某档位 `windowFactor` 调到 1 想得到"窗口 = 核数"，
结果被继承来的下界 32 抬回"核数 × 32"。所以：

- 下界同样开放覆盖，**推导始终取 `max(倍数, 下界)`**，不做隐式联动 ——
  想压成"窗口 = 核数"就写 `windowFactor="1" minWindowFactor="1"`（两个属性，但零隐藏语义）；
- 下界生效（即 `下界 > 倍数`）时打一条 WARN，把"为什么窗口比我配的大"直接说清。

### 20.3 窗口推导收敛到唯一入口

新增 `ActorRuntimeFactory#resolveWindow(profileConfig, cores)`，并让**两处**调用都走它：

- `createRuntime`：创建 runtime 时的窗口；
- `ActorManager#modulePermitCap`：模块额度收敛用的窗口。

以前这两处各自拼参数（前者用 `Common.windowFactor`，后者也拼一遍），逐档位化之后一旦分叉，
就会出现"模块额度按另一个窗口收敛、甚至大于实际窗口"的静默不一致。现在它们必然一致。

顺带把 `resolveMaxConcurrentTasks` 变回**纯函数**（不再打日志），日志只在 `resolveWindow` 打一次 ——
一行里给出 `autoSized / windowFactor / minWindowFactor / 两个 override 原值 / 核数 / 最终窗口`。

### 20.4 端到端实证

用新增的脚本子命令 `setfactor Sworn 8 1`，12 核机器上探针实测（读的是 runtime 私有字段）：

```
profile  auto?  overrideW overrideM effFactor effFloor  window
GLOBAL   yes    0         0         32        32        384      ← 继承 Common
SWORN    yes    8         1         8         1         96       ← 逐档位覆盖，Global 不受影响
```

随后 `restore` 回到 `0/0`（两边都继承）。这条路径也是本轮唯一需要"真读 XML"才能验证的部分，
纯函数部分由用例覆盖。

### 20.5 回归用例（`ActorRuntimeWindowSizingTest`，+3 项）

- `shouldInheritWindowParametersWhenProfileDoesNotOverride`：档位不填时分别继承 `Common.windowFactor` 与代码默认下界（对两个档位都断言）；
- `shouldUsePerProfileOverrideWhenConfigured`：覆盖值参与 `max(倍数, 下界)` ——
  覆盖 8 + 继承下界 32 → 被抬起；覆盖 8 + 下界 1 → 8；下界高于倍数时按倍数侧不变；显式窗口仍优先于一切；
- `shouldRejectInvalidMinWindowFactor`：下界 0/负数在加载期快速失败。

### 20.6 脚本新增命令

```
actor-window-tune.ps1 setfactor <Global|Sworn> <windowFactor> [minWindowFactor]
```
`setfactor Sworn 64` = 只放大 Sworn；`setfactor Sworn 1 1` = 只把 Sworn 压成"窗口 = 核数"；
`setfactor Sworn 0 0` = 恢复继承。

**本次踩的坑**：脚本原先用 `IndexOf("<Sworn ")` 定位节点，
而 XML 注释里正好写了 `<Sworn ... windowFactor="64" .../>` 这个示例 ——
于是 `show` 报出了从未配置过的覆盖值，`setfactor` 更会去改注释而不是真节点。
修法：**把注释等长遮蔽后再定位**（长度不变 → 偏移量仍对应原文本），并用 `[xml]` 解析做写入前自检。
另一个坑：档位起始标签是自闭合的（`... "10000"/>`），属性必须插在 `/` 之前 ——
现在是紧接着元素名插入，而不是在标签尾追加。

### 20.7 本轮验证

- `上游基础框架工程` **77 项**全绿；mainserver **22 项**全绿；
- 三源集 `-Xlint:all`：misc/global **0 告警**，mainserver 仅 1 条预存在 `this-escape`；
- 逐档位覆盖走的是"改 XML → 探针实测"的真实路径（见 §20.4），不是只跑纯函数。

## 21. 窗口容量基准工程（Java，`ActorWindowBench`）

### 21.1 为什么要有它

"窗口该配多大"取决于两个只有本机能测出来的量：**一条消息要占窗口多久**（DB/RPC 往返 + CPU 段）
与**目标吞吐**。靠猜或照抄别人的倍数都会偏。本工程把这件事变成四条命令。

位置（都在 `上游基础框架工程的 misc/actor/`，命名不以 `Test` 结尾，**不会**被 surefire 收集）：

| 文件 | 职责 |
|---|---|
| `ActorWindowBench.java` | CLI 入口：`sweep` / `single` / `calibrate` / `moduleGate`，诊断与结论输出 |
| `ActorBenchScenario.java` | 不可变场景描述（负载 + 框架配置）+ Little's Law 换算 + 内置模拟负载 |
| `ActorBenchHarness.java` | 建独立 runtime、灌负载、三点计时（提交/开始/完成）、CPU 采样 |
| `ActorBenchResult.java` | 分位数与表格式/摘要式渲染 |

### 21.2 四个命令

```
bench sweep      [--windows=16,32,64,128,256,512] 窗口扫描 + 推荐值
bench single     [--window=256 ...]               单窗口完整指标
bench moduleGate [--window=512 --permits=1,2,4,...] 固定窗口只改模块额度
bench calibrate  [--targetQps=20000]              由目标吞吐反推窗口
```

选项：`--messages --actors --io(ms) --cpu(us) --cpuPercent --modulePermit --schedule --mailbox --readyQueue --timeout`
（也可用 `actor-window-tune.ps1 bench <模式> <选项...>` 直接跑）。

### 21.3 三类延迟必须分开看（这是工程的核心设计）

只记"提交时间"和"完成时间"会把排队算进服务时长，进而把窗口系统性放大。所以每次消息记三个时间戳：

| 指标 | 含义 | 用途 |
|---|---|---|
| `svcP50us` / `svcP99us` | 消息体自身耗时 | **Little's Law 的输入**（`窗口 = 吞吐 × 服务时长`） |
| `queueP99ms` | 提交 → 消息体开始 | **窗口够不够的直接证据**：窗口偏小时它显著抬升而服务时长不变 |
| `e2eP99ms` | 提交 → 完成 | 业务真正感知的延迟 |

另有 `peakInFlight`（应等于窗口）与进程 CPU 峰值（判断是否 CPU/carrier 饱和）。

### 21.4 三条诊断规则（避免"只看吞吐数字下结论"）

实测中发现并补上的，每一条都对应一个会被误读的坑：

1. **平台期判定**：最大窗口的吞吐仍比前一个大 5% 以上 → 结论改为"测试范围不够，请扩大 `--windows`"，
   并明说"此时的推荐窗口只是已测范围内最小的那个，**不代表够用**"。
   没有这条时，脚本会自信地推荐"已测的最大窗口"，用户以为够了。
2. **actor 数限制判定**：`peakInFlight < window` → 提示"本次被 actor 数限制，窗口没被压满，
   该窗口的吞吐数字偏低"，并给出建议的 `--actors`。生产上同样成立：
   同时活跃 actor 少于窗口时，窗口配多大都用不上。
3. **CPU 饱和判定**：峰值 ≥ 90% → 加大窗口不会再涨吞吐，只会抬高 P99；
   **且必须同时满足"已到平台期"**才会输出"瓶颈不在 CPU" —— 否则吞吐还在爬升时这条会误导。

### 21.5 实测样例（12 核，`--io=10`）

窗口扫描（`--messages=20000 --actors=600`）：

```
window   cpu%   throughput   svcP50us  svcP99us queueP99ms  e2eP50ms  e2eP99ms  peakInFl
64         10         5295      11010     12049       3609      1737      3620        64
128         6        10654      11006     12090       1832       878      1844       128
256         7        17723      11011     12047       1086       448      1098       256
512         6        27111      11001     12064        696       215       707       512
-> 是否到平台期: 否（曲线仍在上升）-> 提示扩大 --windows
```

`svcP50us ≈ 11010` 正好是 `10ms IO + 约 1ms 框架开销`，`peakInFlight` 精确等于窗口 ——
说明测量口径是对的，吞吐 ≈ `窗口 / 服务时长`（Little's Law 成立）。

模块额度闸门（窗口固定 512，只改 `modulePermit`）：

```
modulePermit=1   ->     87 msg/s   peakInFl=1
modulePermit=8   ->    698 msg/s   peakInFl=8
modulePermit=32  ->   2757 msg/s   peakInFl=32
modulePermit=无  ->  44113 msg/s   peakInFl=500
```

吞吐与额度**严格线性**，且 `peakInFlight` 被额度钉住 —— 这就是"窗口提到 1024 也没用"的机制实证。

标定（`--targetQps=20000`，服务时长自动实测 11.01ms）：

```
推荐窗口 = ceil(20000 x 0.01101 x 1.2) = 265
```

### 21.6 接入真实业务代码

模拟负载只能标定"框架开销 + 假设的下游延迟"。要量真实业务，用
`ActorBenchScenario.Body` 替换消息体（`withBody(...)`）：

```java
scenario.withBody(() -> userDao.loadSwornTeam(teamId));   // 真实 DB 调用
```

框架侧负责三次计时，业务不需要自己埋点。量出的 `svcP50us` 就是真实服务时长，
再传给 `calibrateWindow(targetQps, serviceMs, safetyPercent)` 换算窗口。

### 21.7 实现细节（决定结果可信度）

- **每场景独立 runtime**：`ActorRuntime.create(settings)` 不走 `ActorManager`，
  扫描窗口时场景之间没有共享状态（模块登记表、邮箱映射都不串）；
- **生命周期固定 `ALWAYS_ALIVE` + 固定周期触发**：不启动回收线程，避免回收扫描与控制面线程
  争抢 CPU 污染吞吐；
- **开环灌入 + 三点计时**：一次性提交全部消息再等完成（饱和测试），排队如实计入；
- **被拒绝的消息也要 `countDown`**：否则发生背压时等待会永久阻塞；
- **CPU 采样先"预热"再开线程**：`getProcessCpuLoad()` 首次调用必然返回 -1，
  不预热的话跑得短的场景一个有效样本都拿不到（报告里会显示 `n/a`）。

### 21.8 本轮验证

- `上游基础框架工程` **77 项**全绿（基准类命名不以 `Test` 结尾，不进 surefire）；mainserver **22 项**全绿；
- `-Xlint:all`：mainserver 三源集与**测试源集**均为 **0 真实告警**（mainserver 仅 1 条预存在 `this-escape`）；
- 四个模式（`sweep` / `single` / `calibrate` / `moduleGate`）均实测跑通，
  输出见 §21.5；`actor-window-tune.ps1 bench <模式> <选项>` 透传亦实测通过；
- 脚本侧修掉两个易用性缺陷：模式名打错时**明确报错**（原先静默退化成 sweep，
  用户会以为跑的是别的模式）；`stdout`/`stderr` 都显式设 UTF-8
  （只设 stdout 时中文错误信息在 GBK 控制台下是乱码）。

## 22. 第八轮：真实 Sworn 负载实测 + 容量基线

### 22.1 被测对象

`SwornUserActorModule -> UserSwornTeamActor`（玩家维度积分 actor），
所有 actor 同属一个 module、跑在 SWORN 档位。适配器：
`原版压测工具的 loads/SwornUserActorLoad`。

**为什么是"写 + 回读"两条消息**：`addScore` 返回 `void`，提交方拿不到完成信号；
所以每条消息投两条到**同一 actor**（`addScore` + `snapshot`），用第二条的 future 当完成信号
（同 actor 串行 ⇒ 第二条完成蕴含第一条完成）。这也是模块文档推荐的写法。

### 22.2 实测结论（12 核，只读模式）

| 阶段 | 结果 |
|---|---|
| 窗口阶梯 64/128/256/512 | 311k / **331k** / 330k / 320k msg/s，**平台期在 128** |
| 模块额度 4/8/16/32/64/128/无 | 100k / 147k / 213k / **214k** / 226k / 215k / 216k，**平台期在 16~32** |
| 长时间稳态（1000 万条） | 1.28M msg/s |
| 复测 | 1.25M msg/s（无退化） |
| 单 actor 背压（8 actors / 5 万条） | 221k msg/s，rejected=0 |

**核心结论：Sworn 的纯内存路径极快（30 万+ msg/s），窗口与模块额度都不是它的瓶颈。**
真正的成本在每 5 秒一次的时间窗落库（`FLUSH_INTERVAL_MILLIS`）。

**一个必须知道的测量陷阱**：该路径约 100 万 msg/s，**200 万条只跑约 2 秒**，
根本没跨过 5 秒落库窗 —— 想测落库代价，消息数必须到千万级（或显式放慢负载）。
这条已写进场景文件的注释。

### 22.3 配置决策：窗口与模块额度**维持不变**

对比模拟负载测出的窗口饱和曲线（单条 10ms IO、实测服务时长 11ms）：

| window | 16 | 64 | 128 | **256** | 1024 |
|---|---|---|---|---|---|
| 吞吐（msg/s） | 1335 | 4474 | 10654 | **17391** | 17699 |
| 相对峰值 | 8% | 25% | 60% | **98.3%** | 100% |

- **不能调小**：128 只有峰值的 60%，要拿到约 1.7 万 msg/s 就必须 256；
- **不必调大**：256 → 1024 只多 1.8%，再加窗口只是白占并发、抬高 P99。

生产 8 核下 `windowFactor=32` 正好给到 **256/档位**，落在饱和拐点上 —— 维持。

模块额度同理：Sworn 实测只需约 32，当前上限 `min(128, 窗口/2)=128` 是需求的 4 倍，
但它是**上限而非预分配**，不浪费资源；改成 32 反而可能损失约 5%（64 时最高）—— 维持。

### 22.4 已确认但**不改**：actor 永不回收

**结论：维持 `lifecycle="ALWAYS_ALIVE"`（ALWAYS_ALIVE），由业务决定何时引入回收策略。**

证据链：

1. 生产 XML 两个档位都是 `lifecycle="ALWAYS_ALIVE"`；
2. `0` → `ALWAYS_ALIVE` → `RecycleMode.DISABLED`（`isRecycleEnabled()` 为 false）；
3. 全仓库 grep：**没有任何业务模块覆写 `mailboxLifecyclePolicyOf`** ——
   `SwornUserActorModule` / `SwornTeamActorModule` 只覆写了 `createActor` 与 `mailboxCapacityOf`。

后果（如实记录，供将来决策）：

- **内存随 actor 数单调增长**：actor 创建后到进程重启才释放。实测常驻 actor ≈628 字节，
  加 mailbox 与 actor 实例约 1KB/人 → 10 万玩家约 100MB；
- **回收扫描在空转**（2026-09-23 已消除代价，见下）：触发策略 `HYBRID_ALL` 含压力通道，
  扫描照常发起，但每个邮箱的 `canRecycle` 第一行就因策略禁用返回 false ——
  周期性全量扫描永远找不到可回收对象；
- **数据不会丢**：`UserSwornTeamActor` 每 5 秒在消息体内落库一次，未落库增量由 passivation 兜底，
  所以"不回收"的代价是内存与无效扫描，**不是数据丢失**。

**2026-09-23 补记：空转的代价已经付不出来了（行为不变，开销归零）**。
上面那条"扫描在空转"曾经有两处真实开销，现在都由回收器的
**空转保护**（"要求回收的邮箱数"为 0 时直接返回）消掉：

1. 每个扫描节拍拍一次 `mailboxMap.keySet()` 快照（10 万 actor ≈ 80 万字节引用数组）；
2. **每次提交**在 `onResourcePressure()` 里取时间 + 算两个百分比（两次除法 + 若干 volatile 读），
   只为了决定"要不要扫描一个永远扫不出东西的集合"。

**判据（线上可复核）**：`ActorRuntimeMonitor.snapshot().recycle()` 的读数 ——
本配置下的画像是 `recyclableMailboxes=0` 且 `scannedMailboxes` 不涨。
**读法**：这两个数不动是<b>预期行为</b>（回收面没启用），不是"回收坏了"；
详见 `ActorRecycleStats` 的两张判据表（回收面状态 + 三条触发通道的计数）。
**回归**：`ActorRecycleIdleGuardTest`（4 项，含三条 1:1 敏感性验证 —— 分别去掉三处短路，
对应用例各自失败）；触发通道本身另有 `ActorRecycleTriggerChannelTest`（7 项，见 §25.6）。

**不擅自改的原因**：改 `lifecycle` 会让玩家 actor 空闲后走 passivation
（**真实写库**）然后销毁、下次访问重建。这在数据语义上是一致的（`onCreate` 不读库），
但"空闲多久算空闲"是业务决策（5 分钟还是 30 分钟），直接决定玩家 actor 的重建频率。
按约定"是否回收由业务决定"（`ModuleActorEntry#mailboxLifecyclePolicyOf`），
框架侧不替业务做这个选择。

将来要做时，两条路：

| 方案 | 做法 | 代价 |
|---|---|---|
| 档位级默认 | `<Sworn lifecycle="IDLE_30_MIN"/>` | 影响该档位**所有** actor |
| 业务级精确（当前唯一可用的细粒度方式） | 覆写 `mailboxLifecyclePolicyOf` 返回具体策略（可读 `type()` / `id()` 自己分维度） | 规则散在业务代码里，且**全仓库零覆写**（见 §25.2.1） |
| 维度级（**待定**） | 曾经是"`scopeOf` 声明维度 + `ActorLifecycleRules.register` + `ActorSubjectAlive` 在线表"，2026-09-24 整体移除 | 需要业务提供**主体在线表**（**必须非阻塞本地查询**）；恢复方式见 **§25.7** |

> 维度是"生命周期挂在谁身上"（用户 / 服），**不能从 actorId 推断**（同 module 同 type 靠 id 区分的场景），
> 所以现在由入口类在覆写里自己判断；"按维度统一注册"这套机制是待定事项，见 **§25.7**。

### 22.5 本轮验证

- `上游基础框架工程` **77 项**全绿；mainserver **22 项**全绿；
- `-Xlint:all`：misc/global **0 告警**，mainserver 仅 1 条预存在 `this-escape`；
- 真实 Sworn 场景（6 阶段 41 步）完整跑通，15 行测量归档、断言全通过、退出码 0；
- 断言失败路径自检通过（精确报出 run/window/实际值/期望值、未中断、退出码 2）。

---

## 23. 参照表：passivation 的 5 个标记与 5 条路径（2026-09-21）

**为什么单独列这张表**：这 5 个标记被 5 条路径共享，而它们的**先后顺序本身就是正确性**。
代码里每个字段各自都有注释，但"谁在什么条件下作废谁"只有把它们放在一起才看得出来。
（这也是为什么 `ActorMailbox` **不按职责拆类** —— 见 §23.4。）

### 23.1 五个标记

| 标记 | 类型 | 谁写 | 谁读 | 含义 |
|---|---|---|---|---|
| `passivationRequested` | volatile boolean | 回收/关闭线程（在 `submitLock` 内） | 执行线程 | 已投递过 passivation，避免重复投递 |
| `passivationRetryAtMillis` | volatile long | 执行线程 | 回收/关闭线程 | `RETRY_LATER` 后的退避门槛，未到点不重投 |
| `passivationFailures` | int（仅执行线程） | 执行线程 | 执行线程 | 连续失败次数，决定退避与告警节奏 |
| `passivationApproved` | volatile boolean | 执行线程（批准）/ **提交线程（作废）** | 调度收尾、执行线程 | "批准本次销毁"的**瞬时**标记 |
| `stateSavedByPassivation` | volatile boolean | 执行线程（成功后置位） | 回收、关闭 | **粘性**标记：状态已落库，之后仍可判定 |

**两者最容易混**：`passivationApproved` 是"这次可以销毁了"，会被立刻消费掉；
`stateSavedByPassivation` 是"这个 actor 的状态已经存过了"，需要在之后仍然答得出。

### 23.2 五条路径怎么碰它们

| 路径 | 位置 | 动作 | 为什么是这个时机 |
|---|---|---|---|
| **提交** | `offer()` | **同时作废**两个标记 | 来了新消息 = 有新状态要保存 → 不能销毁。这是最早的作废时机 |
| **执行** | `drainOneScheduleSlice` / `runPending` | 批准后若又消费到**业务**消息 → **取消销毁** | 否则这些状态变更会在收尾摘除时被无声丢弃 |
| **执行** | `finalizePassivation()` | 置 `passivationApproved = false` | 瞬时标记被消费一次即失效 |
| **执行** | passivation 成功 / `onPassivationRetryLater()` | 置 `stateSavedByPassivation = true` / 退避重试 | 成功是粘性的；失败要退避，不能热循环 |
| **回收** | `canRemoveQuietly()` | 读 `stateSavedByPassivation` | 无 actor（无状态）或已存过 → 可摘除 |
| **关闭 / 卸载** | `requestShutdownPassivation()` | 读两个标记 | 已存过且不忙 → 该邮箱已达成目标 |
| **调度收尾** | `isPassivationApproved()`（runtime 读） | 读 `passivationApproved` | 批准后尝试最终摘除 |

**另有一个不属于这 5 个、但同样是"路径共享"的标记**：`retired`（"已从索引摘除"）。
它有三个写点（回收扫描 / 模块卸载 / 强制丢弃），2026-09-23 起统一走
`ActorMailbox#markRetired()` —— 那一个方法里同时做两件事：置 `retired`、通知 runtime
（回收面的"要求回收的邮箱数"靠这次通知维护）。
**新增摘除路径必须走它**：漏掉通知的后果是那个计数偏大（多扫几轮，无害），
而如果有人只补通知不补标记，后果才是提交落进已摘除的邮箱 —— 两者绑在一起，
读代码的人就只有一个地方要看。

### 23.3 三条不能改错的顺序规则

1. **提交必须同时作废两个标记**：`offer()` 里把 `passivationApproved` 与 `stateSavedByPassivation` 一起清掉。
   只清前者的后果是：邮箱被摘除后新提交的消息被当成"已保存"而丢弃。
2. **执行路径要再检查一次**：`passivationApproved` 置位后 drain 可能又消费到业务消息 ——
   此时必须取消销毁，因为那些状态变更还没落库。
3. **状态没保存成功就不摘除**：`stateSavedByPassivation` 为 false 时 `canRemoveQuietly` 必须返回 false，
   剩下的邮箱保留并记警告 —— 卸载与关服都不能成为丢数据的理由。

### 23.4 为什么这些标记不搬进一个协作者

2026-09-21 评估过把 5 个标记与相关方法抽成 `MailboxPassivation`。**结论是不做**，理由可验证：

它们被 **5 条路径**触碰（上表），抽出去之后 ——

- 协作者的方法仍被这 5 处调用，**耦合一点没少**；
- 但"哪个线程可以置这个标记、相对其它标记的先后顺序"这条**不变量被拆到两个文件里**，
  验证时要来回跳 —— 比一个长文件更难读；
- 与 `ActorMailboxInventory` / `ActorRuntimeMailboxRecycler` 那两次拆分的区别正在这里：
  那两块各自只碰 **一张**共享结构（`mailboxMap`），所以拆完不变量仍然完整地留在一边。

**判据（下次遇到同类判断时直接用）**：
要拆的代码如果只碰**一张**共享结构 → 可以拆；
如果它的状态被**多条路径**共享、而正确性来自"路径之间的顺序" → 拆分只会把不变量切碎。

---

## 24. 第九轮：模块额度改为"预算校验"（2026-09-21，**删除 `moduleWindowDivisor`**）

### 24.1 旧设计的问题（用户原话："这个字段现在让我很迷惑"）

旧语义是"额度会被窗口收敛"：实际生效值 = `min(配置值, max(1, 窗口 / Common.moduleWindowDivisor))`。
五个问题，都可验证：

1. **配的值不等于生效的值**。`BenchRunner` 之所以要在结果行里额外打印"被测模块的额度快照"，
   就是因为只写"我配了 64"无法解释吞吐 —— 一个需要额外字段来解释的配置语义本身就是坏语义。
2. **`moduleWindowDivisor` 在稳态下是惰性的**。`MIN_AUTO_WINDOW_FACTOR = 32` 使窗口 ≥ `核数 × 32`
   （12 核 = 384），单模块上限 ≥ 192；而实测额度拐点在 128（见 windowbench §二·四·一），
   所以 12 核机器上 `divisor = 2` 从来没生效过。一个"从不生效但看起来很重要"的参数，
   只会让人把结论归因到它身上。
3. **它不能保证它想保证的东西**。它的意图是"单个热点模块吃不满整窗"，
   但真正保证这一点的应该是"额度之和 ≤ 窗口"，而不是"单模块 ≤ 窗口/2"。
   两个模块各占窗口/2 仍然可以占满整窗。
4. **失败是静默的**。被收敛只打一条告警，配置与代码的矛盾要读日志才发现。
5. **收敛发生在注册期，依赖"先登记档位再取许可"这个顺序**（旧 `ModuleActorEntry` 的隐式前提）。

### 24.2 新语义：额度原样生效 + 注册期预算校验

- 模块额度**按配置值原样生效**，不再有任何收敛/截断。
- 唯一约束：**同一档位 `Σ(各模块 permit) ≤ 窗口`**，超了在注册期直接抛 `IllegalStateException`，
  异常信息里列出每个模块的额度与窗口值（可定位）。
- 单模块上限 = 窗口本身：允许占满，但占满就等于挤掉同档位其它模块的额度 —— 这是配置者自己做的取舍，
  框架不再替他偷偷打折。
- 保证链条（为什么 `Σ ≤ 窗口` 就够）：**一个邮箱在执行时恰好持有 1 个模块 permit + 1 个窗口 permit**
  （`canSelfContinueNow` 只做探测，不额外占）。所以在 `Σ(permit) ≤ 窗口` 的前提下，
  模块 B 想执行时，窗口里至少有 `窗口 - Σ(其它模块已用)` ≥ `permit_B` 个位置可拿 ——
  模块 A 无论多忙都挡不住 B。

### 24.3 实现要点（三处必须一起看）

| 位置 | 做法 | 为什么 |
|---|---|---|
| `ActorManager` | `requirePermitFitsBudget()` 在注册期校验；`permitsOf()` 统计同档位已登记额度 | 校验必须在**登记之后**统计，否则漏掉自己 |
| `ActorManager` | `modulePermitRegistrationLock`（`ReentrantLock`，不用 `synchronized`） | `computeIfAbsent` 只锁一个桶，两个模块可能同时通过校验 |
| `ActorRuntimeConfig` | 删除字段、解析、校验、getter，以及 `SharedConfig` 的两个常量 | 字段留着会被误认为仍然生效 |
| `actor_runtime.xml` | 删除 `moduleWindowDivisor` | 配置与代码不能矛盾 |

**迁移**：删掉 XML 里的 `moduleWindowDivisor`（留着会被忽略）。若原来靠收敛"压住"某个热点模块，
现在要显式把它压小，并确认同档位其余模块的额度之和仍装得下窗口。

### 24.4 连带修掉的两个潜在缺陷

- **压测临时配置会超预算**：`BenchExecutor` 生成的临时 XML 原先给 driver 模块与 target 模块都写
  `Integer.MAX_VALUE`，在新语义下会直接注册失败。改为 driver = 1、target = `窗口 - 1`。
  回归用例：`BenchExecutorConfigTest`（含"临时配置不得再出现 `moduleWindowDivisor`"）。
- **`BenchLog.init()` 装不上异步 appender**：若 log4j2 已被自动配置（例如某适配器的静态
  `BenchLog.of(...)` 先跑），`Configurator.initialize` 不会重新生效。改为 `Configurator.reconfigure`。

### 24.5 `ModuleAdvisor` 的口径同步

建议工具里的"单模块上限"从 `窗口 / divisor` 改成 **`窗口本身`**。
这里有一个值得记的坑：上限原先在 `adviseOne()`（算建议额度）和 `Report.perModuleLimit()`（生成提醒）
**各写了一份** `Math.max(1, window)`，改一处不改另一处时报告会自相矛盾，而且**不会编译报错**。
现已收敛到唯一的 `ModuleAdvisor.perModuleLimitOf(window)`。

**敏感性验证**（防回归用例有效性的证据）：把 `perModuleLimitOf` 改回 `窗口 / 2`，
`ModuleAdvisorTest` 中 5 条用例 1:1 失败 ——
`demandAbovePerModuleLimitIsReported`、`recommendationIsCappedByPerModuleLimitAndReported`、
`allocationKeepsMinimumPermitAndReportsCuts`、`totalAboveWindowIsReported`、
`xmlSnippetUsesCutValuesAndSaysSo`；恢复后 194 条全绿。

---

## 25. 第十轮：回收面的三处改动 + 维度化回收方案（2026-09-23）

本章分两半：**25.1 是已实施并验证的**（改的是回收面自身的三处问题），
**25.2 是"实施过、次日又整体移除"的维度化回收方案** —— 现在它是**待定事项**，
结论与恢复方式见 **§25.7**（本节保留问题分析：为什么维度不能从 actorId 推断、
为什么判据必须是主体在线状态，这些结论仍然成立）。

### 25.1 已实施：编码可见化 / 精简扫描周期 / 空转保护

#### 25.1.1 策略编码写错曾经是"静默把回收关掉"

**问题**：`ActorLifecyclePolicyPreset.fromCode(int)` 对未知编码回退到 `ALWAYS_ALIVE`
（= 永不回收），而"不回收"的表现是**内存随 actor 数单调增长**（实测约 1KB/actor），
既不报错也不打日志 —— 一次手误与"故意配成永久保活"在日志上完全一样。
`ActorRecycleTriggerPreset.fromCode` 同理（回退成混合触发）。

**做法**：

- 两个枚举各加 `isKnownCode(int)` 与 `knownCodes()`（清单由 `values()` 现场生成，不手写 ——
  手写的清单在新增档位时必然漂移，而这条文本是排障时唯一的对照表）；
- `ActorRuntimeConfig` 新增 `readLifecyclePolicyCode` / `readRecycleTriggerPresetCode`：
  未知编码打 **WARN**，带上档位名、原始编码、合法清单、最终生效档位；
- **回退保留**，不升级成抛异常：编码写错不会让 runtime 停摆，把它变成"服务起不来"
  等于让一个配置笔误成为一次可用性事故。但回退必须可见。

**判据**：启动日志里搜 `unknown lifecycle`（当时的触发侧是 `unknown recycleTriggerPresetCode`，
2026-09-24 起改为 `unknown recycleTrigger`，见本节末尾后记）。
**回归**：`ActorLifecyclePolicyPresetTest`（5 项），其中一条是端到端链路
（XML 写 `99` → 解析出的默认策略是 `ALWAYS_ALIVE`）—— 因为 `fromCode` 的用例
证明不了 `ActorRuntimeConfig` 真的把它用在了默认策略上。

**2026-09-24 后记（编码表已删除，本节保留的是"回退必须可见"这条结论）**：
整型编码表（`code()` / `fromCode` / `isKnownCode` / `knownCodes`）连同
`ActorLifecyclePolicyPreset` 一起删掉了，`lifecycle` 与 `recycleTrigger` 现在都写**枚举名**。
理由：编码表要求读配置的人手里有一份对照表，而枚举名自解释；更要紧的是**改名时编译器能发现漏改**，
字符串编码改名时不会（本轮就踩到 `ActorMailboxRecycler` → `ActorRuntimeMailboxRecycler`
只改了代码引用、argfile 与字面量里还是旧名）。现在两处的"不认识的名字"判据是：
搜 `unknown lifecycle` / `unknown recycleTrigger`，WARN 里带合法清单（`Arrays.toString(values())`）。

#### 25.1.2 删掉 `checkIntervalMillis`：它是"配了但永远不生效"

**问题**：策略模型里带着一个"建议扫描周期"。但**一个 runtime 只有一个回收线程**，
而生命周期策略是**按 actor 可覆盖**的（`ModuleActorEntry#mailboxLifecyclePolicyOf`）——
所以那个周期只对"runtime 默认策略"那一处生效（`ActorRuntimeFactory.resolveRecyclerCheckMs`），
对任何 per-actor 覆写都是**死值**。业务写
`offlineDelayUserPreset(USER_OFFLINE_GRACE_300S, ...)` 会以为"每 30 秒检查一次"，
实际周期由档位配置决定。

更直接的证据：生产 XML 的 `checkIntervalMillis="60000"` **一直是废配置** ——
`lifecycle="ALWAYS_ALIVE"` → `ALWAYS_ALIVE` → `isRecycleEnabled()` 为 false
→ `resolveRecyclerCheckMs` 直接走 30s 兜底，那个 60000 从来没被读过。

**做法**：删除 `ActorLifecyclePolicy#checkIntervalMillis`（字段 + 访问器 + 6 个工厂参数）、
`ActorOfflineRecyclePreset#checkIntervalSeconds`、`ActorRuntimeConfig` 的
`checkIntervalMillis` 属性/字段/默认值、XML 属性，以及 windowbench 生成的临时 XML 里的同名属性。
**扫描周期现在只有一个来源**：`*.mailboxRecyclerCheckMs`（`>0` 用配置值，`<=0` 用代码兜底 30s）。

**代价（要如实知道）**：删掉之后"把档位改成 `IDLE_*`"不会自动把扫描周期变稀，
需要更稀就显式配 `mailboxRecyclerCheckMs`。

#### 25.1.3 空转保护：没有任何邮箱要求回收时，一次都不扫

**问题**：触发策略含数量/压力通道时回收线程**一定**会启动，而
"默认 `ALWAYS_ALIVE` + `HYBRID_ALL`"（= 生产配置）下它**永远扫不出东西**，代价却照付：

1. 每个扫描节拍拍一次 `mailboxMap.keySet()` 快照（10 万 actor ≈ 80 万字节引用数组）；
2. **每次提交**在 `ActorRuntimeMailboxRecycler#onResourcePressure()` 里取当前时间 + 算两个百分比
   （两次除法 + 若干 volatile 读），只为了决定"要不要扫描一个永远扫不出东西的集合"。

**做法**：回收器维护**精确**的"要求回收的邮箱数"（`recyclableMailboxCount`），
三处入口在它为 0 时**一次 volatile 读**后返回：扫描节拍 `recycleOnce`、
提交热路径 `onResourcePressure`、创建路径 `onActorCreated`。

两条维护规则是刻意的：

- 只登记 `mailbox.wantsRecycling()` 为 true 的邮箱（`ALWAYS_ALIVE` 的不算，否则短路失效）；
- 递减**下限夹在 0**：误差只可能"多算"（多扫一轮，无害），不会"少算"
  （那会让可回收的 actor 永远扫不到，表现为内存只涨不降 —— 那才是事故）。

**摘除路径只有一个出口**：`ActorMailbox#markRetired()`（置 `retired` + 通知 runtime）。
它把"置标记"和"通知"绑在一起，是为了让"新增一条摘除路径"不会只做其中一件
（§23.2 末尾有说明）。

**顺带补上判据**（否则"不会造成压力"这句话无法复核）：`ActorRuntimeStats` 新增
`ActorRecycleStats(recyclableMailboxes, scannedMailboxes, recycledMailboxes)`，
三种组合的读法写在它的 javadoc 表里 —— 其中 `recyclableMailboxes=0` 且
`scannedMailboxes` 不涨是**预期行为**（回收面没启用），不是"回收坏了"。
（该记录 2026-09-24 从 `ActorRuntimeStats` 的内部类型拆成顶层文件，见 §25.9。）

**验证（实跑）**：

| 项 | 结果 |
|---|---|
| `java @junit-misc-actor.txt` | `OK (110 tests)`（原 98 → 110） |
| `javadoc @javadoc-misc-args.txt`（doclint） | exit 0、0 输出 |
| `-Xlint:all`（actor 包） | 0 条新增告警（5 条 `dangling-doc-comments` 为预存在的双 javadoc） |
| **敏感性验证** | 基线 GREEN(5) → 分别去掉三处短路，各自**恰好 1 条**对应用例失败 |

**踩到的两个坑**（已回写 `上游基础框架工程的 copilot-instructions.md` §九）：

1. `target/classes/actor/actor_runtime.xml` 是 9/21 的**旧副本**（`javac` 不拷资源）。
   不同步的话 `ActorRuntimeXmlResourceTest` 校验的是旧文件 —— 本次改动等于没被验证。
2. 敏感性验证脚本中途抛异常没恢复源文件，下一轮脚本把**已被改过的文件**当基线读进来
   还报 `restored=True`，于是"验证"实际测的是另一个补丁，结论全错却看起来一切正常。
   改成"先备份 → 跑 → 从备份恢复 → 断言内容一致 → 先跑基线"才拿到可信的 1:1 结果。

### 25.2 按"维度"决定回收规则（2026-09-23 实施 → **2026-09-24 整体移除**，现为待定事项）

> **2026-09-24 更新：本节描述的"维度 + 按维度注册规则 + 按维度注册在线表"已整体移除**
> （`ActorScope` / `ActorLifecycleRules` / `ActorSubjectAlive` 三个类型删除），
> 原因与"恢复时怎么做"见 **§25.7**（维度/在线判断转为待定事项）。
> 本节保留的是**问题分析**（为什么维度不能从 actorId 推断、为什么判据必须是主体在线状态），
> 这些结论仍然成立，恢复时要接着用。
>
> **2026-12-09 补充**：`ActorScope` 已因「归属切换要按合服单元批量关闭 actor」重新引入，
> 但语义与本节不同 —— 现在是 `record ActorScope(String kind, long id)`（`unit` / `guild` / `user`），
> 只用于 `closeScope` 的归属域索引，**不承载回收规则、也不维护在线表**。
> 回收规则仍由 `mailboxLifecyclePolicyOf` / `isSubjectRecyclable` 表达。
> 见 `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md` §4.5。

**需求原话**：将来会区分"用户维度的 Actor"与"服务器维度的 Actor" ——
**用户在线时，用户维度的 Actor 不希望被回收**；服务器维度或其它维度按各自的规则回收。
"现在的空闲几分钟"不符合这个想法。

#### 25.2.1 为什么"按维度回收"以前表达不出来，以及为什么维度**不能从 actorId 推断**

`ActorKey` = `module:type:id`。最初的想法是"维度取 `type` 段"，但**这个想法是错的**，
实测场景直接把它推翻了：

- `type` 段表达的是**业务类型**（`user` / `team` / `prop`），不是"生命周期挂在谁身上"；
- 同一个 module 下可以同时有两种维度的 actor（`sworn_global:user:123` 与 `sworn_global:team:456`）；
- 更关键的是**同 module 同 type、只有 id 语义不同**：`A:prop:123` 是"用户 123 的属性"、
  `A:prop:0` 是"全服属性" —— 这种情况从字符串段**根本推不出来**。

所以在引入维度机制之前，回收策略只有两个入口，都落不到"维度"上：

| 入口 | 粒度 | 当时现状 |
|---|---|---|
| `actor_runtime.xml` 的 `lifecycle` | **档位**（Global / Sworn） | 一个档位一个策略，影响该档位所有 actor |
| `ModuleActorEntry#mailboxLifecyclePolicyOf(actorKey)` | **模块**（可精确到单个 actorId） | 全仓库 grep：**零覆写** |

要表达"用户维度在线不回收、服维度不回收（或按别的规则）"，只能让每个模块
自己写 `mailboxLifecyclePolicyOf`，把规则散在业务代码里；而事实是没人写。

#### 25.2.2 方案 A（已实施）：维度**声明** + 按维度注册规则

维度是**声明**出来的（与 `UserPropKey` 每个条目显式写下 `autoRemoveWhileLogout` 同一个思路：
不让框架去分析 key 长什么样）：

```java
// ① 入口类声明"本模块某 actor 属于哪个维度"（可读 module/type/id，按需判断）
@Override
protected ActorScope scopeOf(ActorKey actorKey) {
    // 按 type：最常见
    return SwornActorKey.TYPE_USER.equals(actorKey.type()) ? ActorScope.USER : ActorScope.SERVER;
    // 或按 id 语义：同 module 同 type 也能分开（系统对象 id 固定为 0）
    // return actorKey.id() == SYSTEM_OWNER_ID ? ActorScope.SERVER : ActorScope.USER;
}

// ② 该维度的主体在线表（进程级，启动期一次；主体 id = actorId 第三段）
ActorSubjectAlive.register(ActorScope.USER, userId -> UserService.instance.isOnline(userId));

// ③ 按维度统一注册回收规则（同一维度的规则只写一处，跨模块复用）
ActorLifecycleRules.register(ActorScope.USER,
        ActorLifecyclePolicy.subjectOffline("user-online", Duration.ofMinutes(5)));
ActorLifecycleRules.register(ActorScope.SERVER, ActorLifecyclePolicy.ALWAYS_ALIVE);
```

**优先级**（`ModuleActorEntry#mailboxLifecyclePolicyOf` 是前两层的实现，
`ActorRuntime#chooseMailboxPolicy` 是第 3 层）：

```
1) 显式策略：业务覆写 ModuleActorEntry#mailboxLifecyclePolicyOf（或直接构造 ActorMailboxConfig）
2) 维度规则：scopeOf 声明维度 → ActorLifecycleRules 按维度命中
3) 档位默认：actor_runtime.xml 的 lifecycle
```

第 3 层与引入本机制之前完全一致，所以"没注册任何维度规则"时行为不变（不会静默改变现有部署）。

**实施要点（五条，都有用例守着）**：

1. **维度是枚举而不是字符串**（`ActorScope`）：拼错维度名会编译失败 ——
   这一条直接消除了上一版"用 `type` 字符串当键"时最危险的那个坑（写错只会静默失效）。
   新增维度是框架级改动（加枚举常量），不允许业务自己发明字符串维度。
2. **三类"配了但没生效"都有 WARN**（每个 `module:type` / 每个维度只打一次）：
   维度未声明（`scopeOf` 默认返回 `null`）、该维度没人注册规则、
   规则是 `subjectOffline` 但该维度没注册在线表（`ActorSubjectAlive`，见 §25.5）。
   三者都回退到档位默认（行为不变），但必须留下痕迹。
3. **未声明维度的默认值刻意不是 `SERVER`**：否则"忘记声明"与"故意声明为服维度"无法区分，
   而"忘记声明"的表现恰好是"内存只涨不降"（§22.4 如实记录的那条）。
4. **解析点只有一个**。此前第 3 层被算了两遍：`ModuleActorEntry#mailboxLifecyclePolicyOf`
   的默认实现自己取一次档位默认，`ActorRuntime.chooseMailboxPolicy` 再兜底一次 ——
   两处一旦分叉就会出现"模块以为拿到的是档位默认、runtime 以为是显式指定"这类静默不一致。
   现在入口的默认实现只在"按维度命中"时返回值，未命中一律返回 `null`（= 未指定），
   "未指定"的含义只在 `chooseMailboxPolicy` 定义。
   连带删掉了 `ActorRuntimeConfig#defaultLifecyclePolicy(profile)`（唯一调用方就是那个默认实现）。
5. **`ModuleActorEntry#resolveMailboxConfig` 由 private 放宽到包内可见**：
   它是本模块提供给 `ActorManager` 的 `ActorMailboxConfigResolver`，
   用例需要把<b>真实入口解析链</b>接到一个短扫描周期的 runtime 上，
   才能断言"维度声明 → 策略 → 真的被摘除"这条链（否则只能断言解析结果）。
   **踩到的坑**：第一版用例走入口的 `submit`，提交经 `ActorManager` 落到 XML 配置的 runtime 上
   （扫描周期 30s）—— 6 条用例全失败，看起来像"维度没生效"，实际是**测错了 runtime**。
   只会静默落到档位默认 —— 所以注册过任何维度之后，未命中的 type 会打一条 WARN
   （带实际出现的 module:type 与已注册维度清单），每个 module:type / 每个维度只打一次。
   判据：日志里搜 `actor scope not declared` 与 `no lifecycle rule registered for actor scope`。
   这正是 §25.1.1 同一个坑的预防。
3. **重复注册直接抛异常**（后者覆盖前者会让"代码里明明写了两个值"变成谜题，
   与 `<Module>` 额度重复声明的处理一致）。
4. **生效范围 = 注册之后创建的邮箱**（策略在首次创建邮箱时绑定，运行期不热切换）。

**回归**：`ActorLifecycleRulesTest`（9 项；2026-09-23 增补主体在线表两条，
见 §25.5）。用例把<b>两种维度的 actor 放在同一个 runtime 里对比</b>，
这样"回收线程有没有启动"这个无关变量被同时覆盖；断言的是"哪些 actor 被摘除"（行为），
而不是内部字段。其中两条专门守"维度不能从 actorId 推断"这件事：
`shouldSeparateScopesByActorIdWithinSameModuleAndType`（同 module 同 type，靠 id 区分）、
`shouldSeparateScopesByActorTypeWithinSameModule`（同 module 靠 type 区分）。
**敏感性验证**（三处，各自 1:1）：

| 临时改动 | 结果 |
|---|---|
| 基线（不动） | GREEN(7) |
| 生产：忽略 `scopeOf` 的声明（默认实现直接返回 null） | RED，4 条维度用例失败 |
| 生产：忽略显式策略（`chooseMailboxPolicy` 只看档位默认） | RED，含 `shouldLetExplicitPolicyOverrideScopeRule` |
| 用例：把 `scopeOf` 退化成恒定 `USER` | RED，含核心用例（证明它真能区分两种维度，而不是"两个都不回收"就通过） |

#### 25.2.3 方案 B（**已实施**）：主体在线表（`ActorSubjectAlive`）

**关键事实**：回收判据必须是**主体**的在线状态，不是"actor 自己是否存活"。
两者的区别不是措辞：**用户本身也是一个 actor** —— 拿 actor 的存活去决定"别的 actor 该不该回收"，
在"要回收用户 actor"这件事上自相矛盾（等于用被回收对象的状态去决定回收）。
所以判据来自**外部事实**：由心跳 / 会话生命周期兜底维护的在线状态。

```java
// 启动期注册一次（必须是非阻塞的本地查询）
ActorSubjectAlive.register(ActorScope.USER, userId -> UserService.instance.isOnline(userId));
```

**主体是谁**：`ActorKey.decode(actorId).id()`（三段式 `module:type:id` 的第三段），
对 USER 维度即 `userId`。同一个主体的多个 actor 共享同一条在线表，与 actor 数量无关。

**前提（不成立则该维度不要用 `subjectOffline`）**：在线表必须能在**本进程内**判断。
跨进程只能走 RPC，而判断**直接在共享回收线程上同步执行**（§18.2），一次 RPC 会拖住所有档位的回收。
**已确认**：玩家在线最终由 session 生命周期决定（同进程），所以 sworn / 用户属性这些场景成立。

**短暂离线怎么容忍**：不是"延迟判定离线"，而是 `subjectOffline` 的 `offlineGrace` ——
离线不满缓冲期就恢复在线 → 计时清零（用例 `shouldRestartGraceWindowAfterSubjectComesBackOnline` 守着）。
`Duration.ZERO` 也是合法取值（离线即回收），适用于主体状态另有可靠兜底的场景。

**还留着的待定项**：`UserPropKey` 的语义是"用户退出时移除"，而这里仍是**扫描驱动**
（最快"一个扫描周期 + 缓冲"才摘除），不是登出事件驱动。若要"登出即回收"，
需要加事件驱动入口（§25.2.4 的"显式请求回收"）。

#### 25.2.4 方案 C（待决）："服务器维度按规则回收"需要新的规则类型

现在只有两种模式（空闲回收 `IdleTimeout` / 主体离线回收 `SubjectOffline`），都**与"存活时长"无关**。
服务器维度的 actor（房间、战场、副本）更贴切的规则是"到点结束"或"按容量淘汰"：

| 新规则 | 语义 | 实现代价 | 要注意的读法 |
|---|---|---|---|
| `maxLifetime(Duration)` | 从创建起满 T 后回收 | 小：`ActorMailbox` 加一个 `createdAtMillis`，`canRecycle` 加一个分支 | **不是"到点立刻消失"**：`canRecycle` 在邮箱忙时返回 false，所以实际是"到点后**一旦空闲**就回收" —— 与 `IDLE_*` 的延迟上界问题同类（见 `RECYCLE_SCAN_TARGET_FULL_PASS_MS`） |
| `subjectOffline(name, grace)` | 主体离线回收（`grace=0` 即"离线即回收"） | **已实施**（§25.5） | 在线表必须是**非阻塞的本地查询**（同上）；离线缓冲是"容忍弱网抖动"的唯一手段 |
| 容量型 `maxActors(N)` | 超过 N 时淘汰"最久未活动的" | **中～大**：见下 | 淘汰是**先落库再销毁**（走 passivation），所以"超容量"会先表现为 passivation 排队，不是立刻降下来 |
| 显式请求 `ActorRuntime.requestRecycle(actorId)` | 业务自己决定何时回收 | 小 | 语义是"请求"，不是"立即摘除"（仍要过 passivation） |

**容量型为什么代价最大（这条要提前知道，否则会低估）**：
现有回收扫描是**流式**的 —— 快照 + 游标 + 时间预算，逐个判定"这个能不能回收"，
它表达不了"全局选出最久未用的 K 个"。要做到精确 LRU 有两条路，都不便宜：

- 维护按 `lastActiveMillis` 排序的索引（堆/时间轮）：**每次活动都要更新索引**，
  而 `lastActiveMillis` 目前在提交热路径上只做一次原子写 —— 加索引会把热路径成本抬上去；
- 或者接受"近似"：超容量时做一次全量扫描、选出最久未活动的 K 个。
  O(N) 只在**超容量时**发生（不是每轮），且可以复用现有时间预算的分段扫描；
  代价是"选出的 K 个"可能不是全局最久未用的（分片/分段导致）。

**建议**：容量型是唯一能限制住"默认永久保活下内存单调增长"（§22.4 如实记录的那条）的机制，
但它应该**最后做**，且先只做"告警"（`mailboxCount > N` 就打 WARN）观察一段时间，
有了真实分布再决定要不要精确 LRU。

#### 25.2.5 前提、风险与"不做"的部分

- **前提 1（已确认成立）**：主体在线表必须是本进程内的非阻塞查询（§25.2.3）。
  不成立 → 该维度**不要**用 `subjectOffline`（跨进程判断会拖死共享回收线程，§18.2）。
- **前提 2**：维度是枚举（`ActorScope`），拼错维度名会编译失败；
  剩下的静默失效风险是"声明了维度但没注册规则 / 没注册在线表"，
  **已实施**：三条 WARN 覆盖（§25.2.2 实施要点 2）。
- **风险**：`IdleTimeout` 的"空闲"语义与 `SubjectOffline` 的"主体在线"语义同时存在时，
  同一个维度的优先级必须写死 —— **已实施**：注册表里一个维度只允许一个策略，重复注册直接失败
  （与 `<Module>` 额度重复声明的处理一致，见 §24.3）。
- **明确不做**：不引入"多规则叠加/组合"（AND/OR 条件表达式）。
  回收判定的可解释性比表达力重要：线上出问题时，人必须能一眼说出"这个 actor 为什么没被回收"。

#### 25.2.6 决策状态

| # | 问题 | 结论 |
|---|---|---|
| 1 | "维度"从哪里取？ | **已定：由入口类显式声明**（`ModuleActorEntry#scopeOf`）—— **不能**从 actorId 推断（同 module 同 type 靠 id 区分的场景推不出来，见 §25.2.1）。最初试过"取 `ActorKey.type()`"，被实测场景推翻 |
| 2 | 在线表在哪个进程维护？ | **已定：必须与 actor 同进程**（`ActorSubjectAlive` 是进程级静态表，判断必须是非阻塞的本地查询）。已确认玩家在线由 session 生命周期决定 → 同进程成立（见 §25.2.3） |
| 3 | 档位默认策略要不要改？ | **已定：保持 `ALWAYS_ALIVE`**。第 3 层不变 → "没注册维度的 actor"行为与今天一致；要回收就按维度注册 |
| 4 | 先做哪一块？ | **已做：方案 A + B**（§25.2.2 / §25.2.3 / §25.5）。〔**2026-09-24：A + B 已整体移除**，改为"枚举档位 + 参数化实例"，维度/在线判断转为待定 —— 见 §25.7〕**待决**：C（容量型先只告警，见 §25.2.4） |

### 25.3 同轮完成：回收策略代码的结构精简（2026-09-23）

A 方案要新增一层策略解析，顺手把"策略模型"本身收敛了一遍。四处改动，都是**删除**：

| # | 改动 | 删掉了什么 | 为什么 |
|---|---|---|---|
| 1 | `ActorLifecyclePolicy` 由"一个类 + 模式标记"改为 **sealed interface + 3 个 record**（`AlwaysAlive` / `IdleTimeout` / `SubjectOffline`〔当时叫 `WhileOnline`，见 §25.5〕） | `RecycleMode` 枚举、两个 `isXxxRecycleEnabled()` 模式谓词、三个"仅某模式有效"的字段、每个访问器上的"仅某某模式有效"注释 | 旧写法每个实例都带另两种模式用不到的字段（三个里总有两个是死值），判定侧要先问"我是哪个模式"。改完：字段只在用得上它的模式里，判定用模式匹配穷尽 —— **新增模式必然编译报错**（`switch` 不写 `default`） |
| 2 | 工厂参数一律用 `java.time.Duration` | 毫秒/秒/分钟三种入参的 6 个工厂（`idleTimeout`=毫秒、`offlineDelayTemplate`=秒、`template`=分钟…）、单位常量 `MILLIS_PER_SECOND` / `MILLIS_PER_MINUTE`、`ActorOfflineRecyclePreset`（一个只包了一个 long 的枚举） | 单位靠方法名记住是事故温床（"把 5 分钟写成 5 毫秒"）。现在策略工厂只剩两个：`idleTimeout(name, Duration)`、`subjectOffline(name, Duration)`（+ 一个显式绑定在线判断的重载） |
| 3 | 档位时长收进枚举 | `ActorLifecyclePolicy` 的 `IDLE_5_MIN`/`IDLE_30_MIN`/`IDLE_2_HOUR` 常量、`SharedPolicies` 内部类、`ActorRuntimeConfig` 的 `switch` | 同一件事（档位名、时长、映射）此前写在三个文件里，改一个数值要同时改三处且没有编译期检查。现在数字在 `ActorLifecyclePolicyPreset`，`toPolicy(Duration)` 是唯一映射入口 |
| 4 | 策略解析收敛到一个方法 | `ActorRuntimeConfig#defaultLifecyclePolicy(profile)`（唯一调用方是 `ModuleActorEntry` 的默认实现）、`ModuleActorEntry` 默认实现里的档位默认查询 | 第 3 层（档位默认）此前被算了两遍。现在 `mailboxLifecyclePolicyOf` 默认返回 `null` = 未指定，"未指定"的含义只在 `ActorRuntime#chooseMailboxPolicy` 定义 |

**连带更新**：`ActorMailbox` 的判定改为模式匹配（`canRecycle` 的 `switch` 穷尽三个模式，
`isOfflineDelayRecycleDue` 更名 `isOfflineGraceRecycleDue` 并接收 `WhileOnline`；
§25.5 又更名为 `isSubjectOfflineRecycleDue` 并接收 `SubjectOffline`）；
`ActorMailboxConfig` 的 `lifecyclePolicy` 参数语义从"null = 用 runtime 默认"改为
"null = 未指定"（由解析点决定）；`ActorOfflineRecyclePreset.java` 删除（连带从两个
argfile 里删掉登记，新增 `ActorLifecycleRules.java` 的登记 —— argfile 是显式文件清单，
**删文件必须同步删登记行**，否则编译报"找不到文件"）。

**验证（实跑）**：

| 项 | 结果 |
|---|---|
| `java @junit-misc-actor.txt` | `OK (118 tests)`（**当时**；§25.5 之后为 130） |
| `javadoc @javadoc-misc-args.txt`（doclint） | exit 0、0 输出 |
| `javac @javac-main-args.txt`（windowbench） | exit 0（`BenchDriverEntry` 覆写返回 `ALWAYS_ALIVE`，不受影响） |
| 敏感性验证（A 方案的优先级） | 去掉维度层 → 3 条维度用例失败；去掉显式层 → 恰好 1 条失败；基线 GREEN(6) |

**踩到的坑（脚本改文件时的两个，值得记）**：用 `[regex]::Replace($t, $pat, $rep, 1)` 想"只替换一次"，
第四个参数被当成 `RegexOptions`（1 = IgnoreCase），于是**替换了全部匹配** —— 表现为
同一个 import 被插了两遍；所以批量改文件后必须**数一遍**（`Select-String` 计数）再编译。

### 25.5 同轮完成：判据从"actor 存活"改为"主体在线"（2026-09-23）

> **2026-09-24 更新：`subjectOffline` 策略与在线表已移除**（连同 `ActorSubjectAlive`），
> 接入方式转为待定事项，见 **§25.7**。本节保留的是**论证**：
> 为什么判据必须是"主体是否在线"而不是"actor 自己是否存活"—— 这条结论仍然成立。

#### 25.5.1 为什么必须改（用户提出的概念问题）

上一版用 `ActorLifecyclePolicy.whileOnline(name, livenessProbe, grace)` + `ActorLivenessProbe.isAlive(actorId)`
表达"用户在线就不回收"，判据是**这个 actor 自己是否存活**。这个判据在**要回收用户 actor 这件事上自相矛盾**：
用户本身也是一个 actor —— 等于"用被回收对象的状态去决定回收"。

改法：判据换成**该 actor 绑定的主体（用户）是否在线** —— 一个外部事实，
由心跳 / 会话生命周期兜底维护，与 actor 自己活不活无关。

#### 25.5.2 改了什么

| # | 改动 | 为什么 |
|---|---|---|
| 1 | 新增 `ActorSubjectAlive`（主体在线表，进程级注册表） | 在线表按维度注册一次；主体 id = `ActorKey.decode(actorId).id()`（用户维度即 `userId`），同一主体的多个 actor 共享一条在线表，与 actor 数量无关 |
| 2 | `ActorLifecyclePolicy.whileOnline(name, probe, grace)` → `subjectOffline(name, grace)`；record `WhileOnline` → `SubjectOffline` | 语义从"问 actor"变成"问主体"。在线表由框架在创建邮箱时接上，业务不必自己拼适配器 |
| 3 | 删除 `ActorLivenessProbe`（含两个 argfile 的登记行）与 `userIdLivenessProbe` 适配方法 | 那个接口的入参是 actorId，正是"判据错位"的来源；`subjectOffline` 的入参直接是主体 id（`LongPredicate`），少一层转换就少一处口径不一致 |
| 4 | 新增重载 `subjectOffline(name, subjectAliveById, grace)` | 显式绑定在线判断（单测、或某个 actor 需要更细粒度判据）；**优先于**注册表，且**不依赖**注册表 |
| 5 | `offlineGrace` 允许 `Duration.ZERO`（= 离线即回收） | 原来要求 > 0，把"主体状态另有可靠兜底"这种正常配置判成了非法 |
| 6 | `ActorMailbox.isOfflineGraceRecycleDue` → `isSubjectOfflineRecycleDue`，判定用 `subjectAliveById.test(ActorKey.decode(actorId).id())` | 判定侧只做一次本地查询；actorId 解析失败**不回收**（回收不可逆，宁可漏收）+ 一条 WARN |
| 7 | `ModuleActorEntry#mailboxLifecyclePolicyOf` 默认实现改为 `ActorSubjectAlive.resolve(scope, ActorLifecycleRules.policyFor(scope))` | 接线点放在**创建邮箱时**（冷路径）："该维度没注册在线表"这种配置问题在那里判一次并留痕，扫描路径每轮都不必处理 |
| 8 | `ActorSubjectAlive.resolve` 未注册在线表时返回 `null`（回退档位默认）+ WARN | 不猜"在线"也不猜"离线"。若猜"永远在线"，现象是**内存只涨不降且没有任何日志** |

`ActorSubjectAlive.resolve` 里"自带在线判断 → 直接返回、不查注册表"这一条**不是冗余**：
少了它，一个自带在线判断的策略在"该维度没注册在线表"时会返回 `null` 并打一条误导性 WARN，
于是它被降级成档位默认 —— 明明是自给自足的配置，却表现为"配了没生效"。

#### 25.5.3 回归与敏感性验证（实跑）

| 项 | 结果 |
|---|---|
| `java @junit-misc-actor.txt` | `OK (130 tests)`（本轮前 119：+6 `ActorSubjectAliveTest`、`ActorRuntimeOfflineRecycleTest` 2→5、`ActorLifecycleRulesTest` 7→9） |
| `javadoc @javadoc-misc-args.txt`（doclint） | exit 0、0 输出（顺带修掉 6 处 `<p>` 空段落告警） |
| `javac @javac-main-args.txt`（windowbench） | exit 0 |
| `javac -Xlint:all`（临时去掉 argfile 里的 `-nowarn`） | 与基线一致（6 条 `dangling-doc-comments`，其中 5 条在 actor 包，均非本轮引入） |

敏感性验证（8 处临时缺陷，各自 1:1 对应用例失败后恢复）：

| 临时改动 | 对应用例 | 结果 |
|---|---|---|
| 在线分支不清零离线计时 | `ActorRuntimeOfflineRecycleTest.shouldRestartGraceWindowAfterSubjectComesBackOnline` | RED |
| 缓冲 0 判为非法（`< 0` → `<= 0`） | `...shouldRecycleImmediatelyWhenGraceIsZero` | RED |
| 未注册在线表返回策略而非 `null` | `ActorLifecycleRulesTest.shouldFallbackToProfileDefaultWhenSubjectAliveNotRegistered` | RED |
| 入口不接在线表 | `...shouldRecycleUserScopeActorAfterSubjectGoesOffline` | RED |
| actorId 不可解析时判为可回收 | `...shouldKeepMailboxWhenActorIdIsNotParsable` | RED |
| 在线表不接到策略上 | `ActorSubjectAliveTest.shouldAttachRegisteredProbeToSubjectOfflinePolicy` | RED |
| 自带在线判断仍去查注册表 | `...shouldPreferExplicitProbeOverRegistry` | RED |
| 重复注册静默覆盖 | `...shouldRejectDuplicateAndInvalidRegistration` | RED |

#### 25.5.4 踩到的两个坑（都会让"验证"变成假象）

1. **只测"离线 → 在线 → 一直在线"测不出"计时没清零"**：主体一直在线时判定在"在线分支"就返回了，
   陈旧的计时值根本不会被读到 —— 第一版用例因此**对缺陷无感**（敏感性验证报 `BAD 用例仍然通过`）。
   改成**两段离线**才有效：第二段离线的第一个扫描节拍就会用上陈旧的计时值
   （正确实现此时只累计了 0.5s < 缓冲 3s；缺陷实现已累计 5s ≥ 缓冲 → 立刻回收）。
2. **敏感性脚本恢复源码后必须重新编译**：`finally` 里只恢复了 `.java`，`target/classes` 里还是缺陷版，
   于是全量用例出现一条"看起来像真缺陷"的失败
   （`shouldPreferExplicitProbeOverRegistry`：`expected same:<...> was not:<null>`）。
   判据：**改完源文件先编译、再看用例结论**；恢复之后同样要重编译，否则下一个结论建立在旧 class 上。

### 25.6 同轮完成：回收**触发通道**的三处修正（2026-09-24）

#### 25.6.1 问题：两条"事件通道"在生产配置下等于没配

触发策略有三条通道（周期节拍 / actor 数量增长 / 资源压力），但原实现里后两条只做
`signalPending.set(true)`，而信号**只在下一个扫描节拍被消费**：

| # | 问题 | 证据（改前） |
|---|---|---|
| 1 | 事件触发的实际语义是"最多提前 0 秒"：响应延迟完全由扫描周期决定（生产 `mailboxRecyclerCheckMs="-1"` → 30s）。而全量混合模式（生产 `recycleTrigger="HYBRID_ALL"`）下 `shouldTriggerOnTick()` **恒为 true** → `shouldTrigger = eventTriggered \|\| true` 恒真 → 信号对"要不要扫"没有任何影响，两条通道成了纯装饰 | `ActorRecycleTriggerPolicy#shouldTriggerOnTick` 的 switch；`recycleOnce` 里的 `eventTriggered \|\| tickTriggered` |
| 2 | 能力判定在**昂贵读数之后**：`onResourcePressure()` 先算两个百分比（`readyQueueUsagePercent()` 要取 `LinkedBlockingDeque` 的锁：`size()` + `remainingCapacity()` 各一次），再去问策略"压力通道启用了吗" —— 通道没启用时这笔钱白付，且**每次提交**都付 | `onResourcePressure` 的语句顺序；`ActorRuntime#readyQueueUsagePercent` |
| 3 | 三条通道各请求了几次扫描**无法观测**：只有 recyclable/scanned/recycled 三个数，于是"配了数量/压力通道却一直是 0 次"这个最常见的静默失效无法回答 | `ActorRecycleStats` 原字段 |

#### 25.6.2 改了什么

| # | 改动 | 为什么这样改 |
|---|---|---|
| 1 | 事件命中后 `requestImmediateScan()`：置信号 + 往控制面定时池投一个 0 延迟任务 | 让"压力吃紧"真的能立刻扫，而不是等 30s。约束三条：只有策略判定命中才投（受冷却约束，下限 1s）；只保留一个在途任务（`immediateScanScheduled`）；与周期扫描共用**扫描互斥**（`scanning`）—— 控制面定时池只有 2 个线程，而 `scanSnapshot` + `scanCursor` 的推进要求单线程 |
| 2 | 两个能力判定**前移**到最前，并在构造期缓存成 `countTriggerSupported` / `pressureTriggerSupported` | 提交热路径上从"两次除法 + 两次 deque 锁"降到一次布尔读；`neededFor` / `shouldStartAtConstruction` 也用同一份缓存（避免两处各算一遍） |
| 3 | `ActorRecycleStats` 增加 `triggeredByTick` / `triggeredByCount` / `triggeredByPressure`，判据表写进 javadoc | "哪条通道在动作"必须能自证。`triggeredByTick` 只由周期任务累加（`recycleOnce(boolean periodic)`），否则立即扫描会冒充节拍，"周期通道在不在跑"会读错 |
| 4 | 投递被拒（控制面已关闭）时退回"下个节拍"并记 debug 日志 | 关服期间提交路径不该抛异常；失败路径仍要可见 |

**没有改的**（刻意的）：压力判据仍是"许可使用率 / ready 队列占用率"。
它在 IO 型业务下长期贴顶（"忙"不等于"这些 actor 该回收"），改判据需要先有观测数据 ——
现在有了（`triggeredByPressure` 与 `recycledMailboxes` 一起看），下一步再动。

#### 25.6.3 验证（实跑）

| 项 | 结果 |
|---|---|
| `java @junit-misc-actor.txt` | `OK (137 tests)`（新增 `ActorRecycleTriggerChannelTest` 7 项） |
| `javadoc @javadoc-misc-args.txt`（doclint） | exit 0、0 输出（期间踩到 `<p>` 紧跟 `<table>` 报"空段落"，见 §九·八） |
| `javac @javac-main-args.txt`（windowbench） | exit 0 |
| `javac -Xlint:all`（临时去掉 `-nowarn`） | 与基线一致（6 条 `dangling-doc-comments`，其中 5 条在 actor 包） |

敏感性验证（6 处临时缺陷，各自 1:1）：

| 临时改动 | 对应用例 | 结果 |
|---|---|---|
| 事件触发只置信号（不投立即任务） | `shouldScanImmediatelyWhenPressureTriggeredInsteadOfWaitingForTick` | RED |
| 压力能力判定后移 | `shouldNotReadResourceUsageWhenPressureChannelDisabled` | RED |
| 数量能力判定后移 | `shouldNotReadActorCountWhenCountChannelDisabled` | RED |
| 压力触发不计数 | `shouldCountPressureTriggerAndNotMistakeItForTick` | RED |
| 周期触发不计数 | `shouldCountTickTrigger` | RED |
| 立即扫描冒充周期节拍（去掉 `periodic &&`） | `shouldCountPressureTriggerAndNotMistakeItForTick` | RED |

用例设计上的两个要点（否则用例守不住东西）：
"事件触发必须立刻扫"用**纯压力触发 + 30s 扫描周期**构造 —— 周期通道一次都不会触发，
所以"5s 内释放"只可能来自事件通道；"立即扫描不得冒充节拍"用**全量混合 + 30s 周期**构造 ——
第一个节拍在 30s 之后，用例窗口内出现的任何 tick 计数都只可能来自缺陷。
"读了几次"用假 `Port` 与计数用的 `Map` 直接数（`permitReads` / `queueReads` / `sizeReads`），
并配"通道启用时必须真的读"的对照组 —— 只有前者时，"判定压根没接线"也会绿。

### 25.7 收敛：生命周期策略改为"枚举档位 + 参数化实例"，主体离线判据留空给业务（2026-09-24）

#### 25.7.1 背景：这一层曾经有 6 个概念、722 行、业务侧零使用

用户的原话是"太复杂、太抽象、太不可读"，要求"策略要用枚举管理（不然策略一多太难管理）"、
并且"维度先作为待定事项，等想好如何判断维度是否在线之后再接入"。量化现状：

| 项 | 改前 | 改后 |
|---|---|---|
| 表达"谁能被回收"要认识的概念 | **6 个**（策略接口 + 3 个 record + 档位编码枚举 + 维度枚举 + 规则注册表 + 在线表 + 两个覆写点） | **3 个**（`ActorLifecyclePolicy` 接口 + `ActorLifecyclePreset` 枚举 + `ActorIdleTimeoutPolicy`） |
| 一次"该用哪个策略"要过的层 | 3 层（显式覆写 → 维度规则 → 档位默认） | 2 层（显式覆写 → 档位默认） |
| "用户在线不回收"要跨的表 | 2 张（规则表 + 在线表），漏注册任一张只表现为"回退 + WARN" | 移除（待定） |
| 进程级静态状态 | 2 个注册表 + 3 个 WARN 去重集合 + 2 个 `clearForTests` | **0** |
| 相关文件行数 | 722 行（5 个文件） | ~250 行（3 个文件） |
| 业务代码使用 | 0 处 | 0 处 |

#### 25.7.2 改成了什么

| # | 改动 | 为什么 |
|---|---|---|
| 1 | `ActorLifecyclePolicy` 变成**纯接口**（只留 `canRecycle` / `name` / `isRecycleEnabled` / `needsLastActiveMillis` 与 `ALWAYS_ALIVE` 别名） | 拆文件：接口只放约定与语义边界，实现各自成文件（用户明确要求"不要过多使用内部类，有拆的必要就拆"） |
| 2 | 新增 `ActorLifecyclePreset`（**枚举**：`ALWAYS_ALIVE` / `IDLE_5_MIN` / `IDLE_30_MIN` / `IDLE_2_HOUR`），时长与判定都写在枚举里 | 用户要求"策略用枚举管理"：清单可见（`values()`）、代码里写错编译期报错、加档位只改一行 |
| 3 | 新增 `ActorIdleTimeoutPolicy`（record：业务自定义时长） | 枚举装不下"每个业务各不相同的时长"；两者是同一接口的两种实现，可以放进同一个字段 |
| 3b | 新增 `ActorSubjectOfflinePolicy`（record：`name` + `subjectId` + 业务判据）+ `ModuleActorEntry#isSubjectRecyclable(long)`（**留空方法**） | 保留"维度控制 + 主体离线回收"的能力，但判据完全归业务（框架不维护在线表、不维护缓冲计时）—— 见 §25.7.3 |
| 4 | **判定逻辑搬进策略**：`ActorMailbox.canRecycle` 只做"忙不忙"过滤 + 委派 | 旧写法把判定写在邮箱的 `switch` 里，"加策略"要同时改两处 |
| 5 | XML 由 `lifecycle="ALWAYS_ALIVE"` + `idleTimeoutMillis` 改为 `lifecycle="ALWAYS_ALIVE"`（**枚举名**），`idleTimeoutMillis` 删除 | 少一层"编码 → 档位 → 策略"的映射；档位时长只有枚举里那一份，配置里不再有第二个"自定义时长"入口 |
| 6 | 删除 `ActorLifecyclePolicyPreset`（编码表）、`ActorScope`、`ActorLifecycleRules`、`ActorSubjectAlive` | 见上表：它们服务的是"跨模块复用同一维度规则"这个**还没有使用者**的能力 |
| 7 | 删除 `ModuleActorEntry#scopeOf`，`mailboxLifecyclePolicyOf` 默认返回 `null` | 优先级链回到 2 层；"维度"由业务在自己的覆写里按 `type()` / `id()` 判断（框架不提供这个概念） |
| 8 | 删除随在线表而来的死代码：`ActorRuntime#onProbeCompleted`、`PROBE_SLOW_WARN_MS` / `PROBE_SLOW_WARN_INTERVAL_MS`、`ActorMailbox` 的 `offlineSinceMillis` / `trackOfflineSinceMillis` | 没有"业务回调在回收线程上执行"这件事了，测量它没有意义；离线计时只有主体离线策略会读 |

#### 25.7.3 维度控制与"主体离线判据"的落点（2026-09-24 定稿）

**维度控制能力保留**，但**框架不提供"维度"这个概念**：入口类在自己的覆写里按
`actorKey.type()` / `actorKey.id()` 判断，想怎么分就怎么分（这正是"维度控制"的落点）。
为什么不能从 actorId 推断：`type` 是业务类型不是维度，而且会出现"同 module 同 type、
只有 id 语义不同"（`A:prop:123` 用户属性 vs `A:prop:0` 全服属性）。

**主体离线回收的判据由业务实现，框架只留一个空方法**：

```java
// 入口类：维度控制 + 判据接线都在这一处
@Override
protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
    return actorKey.id() == SYSTEM_OWNER_ID
            ? ActorLifecyclePolicy.ALWAYS_ALIVE
            : ActorSubjectOfflinePolicy.of("user-offline-5min", actorKey.id(), this::isSubjectRecyclable);
}

/** 留空方法（默认 false = 不回收）：业务在这里写"该主体现在能不能被回收"。 */
@Override
protected boolean isSubjectRecyclable(long subjectId) {
    return userService.offlineDuration(subjectId) >= Duration.ofMinutes(5);   // 缓冲期也在判据里表达
}
```

| 决定 | 理由 |
|---|---|
| **框架不维护在线表**（不做 `ActorSubjectAlive` 那类注册表） | 它要 1 个注册表 + 1 个 WARN 去重集合 + `clearForTests` + 一个"没注册就回退"的分支，而业务侧零使用；判据本来就是业务事实（心跳 / 会话 / 登出时间戳），放在业务里更直白 |
| **框架不维护"离线缓冲计时"** | 缓冲期的语义是"离线多久算离线"，只有业务知道（例如 `offlineDuration >= 5min`）；框架维护计时器就得引入状态对象 + 判定签名加参数 |
| **留空方法默认返回 `false`（不回收）** | 安全侧：宁可漏收，不误删在线用户的数据。且"没实现"不会静默生效 —— 判据必须由业务显式接进 `mailboxLifecyclePolicyOf` 才会被用到 |
| **判据随策略实例传入**（`ActorSubjectOfflinePolicy` 自带 `subjectId`） | 判定接口只有"当前时间 / 最后活动时间"两个入参，而主体 id 是业务知识；代价是每个 actor 一个策略实例（一次分配），换来框架侧零状态 |
| **三条约束写进 `ActorSubjectOfflinePolicy` 的类注释** | ①必须非阻塞本地查询（在共享回收线程上同步执行，查库/RPC 会拖住所有档位）；②判据是"主体"的，不是"actor 自己是否存活"（用户本身也是 actor）；③返回 true 只是"允许回收"，不是"立刻消失" |

**如果将来要做"按维度统一注册规则"**（跨模块复用同一维度的策略），代价与挂载点见 §25.2 的
问题分析：需要"维度"这个键 + "配了但没生效"的可见性；挂载点仍是
`ModuleActorEntry#mailboxLifecyclePolicyOf`，**不需要改邮箱**。

#### 25.7.4 验证（实跑）

| 项 | 结果 |
|---|---|
| `java @junit-misc-actor.txt` | `OK (119 tests)`（删 4 个类共 27 项、新增 `ActorLifecyclePolicyTest` 9 项） |
| `javadoc @javadoc-misc-args.txt`（doclint） | exit 0、0 输出（期间又踩了一次"`<p>` 紧跟 `<h2>` 报空段落"，见 §九·八） |
| `javac @javac-main-args.txt`（windowbench） | exit 0（生成串改为 `lifecycle="ALWAYS_ALIVE"`） |
| `javac -Xlint:all` | 与基线一致 |

敏感性验证（6 处临时缺陷，各自 1:1）：

| 临时改动 | 对应用例 | 结果 |
|---|---|---|
| 永久保活也判为可回收（去掉 `isRecycleEnabled()` 前置） | `presetDecidesByItsOwnIdleTimeout` | RED |
| 永久保活也维护活动时间戳 | `presetDecidesByItsOwnIdleTimeout` | RED |
| 配置不认枚举名（一律回退） | `configResolvesLifecycleByPresetName` | RED |
| 入口不按 id 区分策略 | `shouldSeparatePoliciesByActorIdWithinSameModuleAndType` | RED |
| 档位默认压过入口覆写 | `shouldLetEntryOverrideProfileDefault` | RED |
| 入口默认返回 `ALWAYS_ALIVE` | `shouldFallBackToProfileDefaultWhenEntryDoesNotDeclarePolicy` | RED |
| 主体策略忽略业务谓词（一律可回收） | `subjectOfflinePolicyDecidesOnlyByBusinessPredicate` | RED |
| 留空方法默认改为"可回收" | `shouldNotRecycleWhenSubjectHookLeftEmpty` | RED |
| 主体策略也要求维护活动时间戳 | `subjectOfflinePolicyDecidesOnlyByBusinessPredicate` | RED |

其中"按 id 区分"那条是**测试侧**敏感性（把入口的判定退化成恒定策略），
它证明用例真能区分两种 actor，而不是"两个都不回收"也能通过。

#### 25.7.5 这次改动同时说明的一件事

**"为将来准备的能力"也是要付成本的**：那 4 个类型（编码表 / 维度 / 规则表 / 在线表）服务的是
"跨模块复用同一维度规则"，而它 0 使用者 —— 代价却是 6 个概念、2 个进程级静态状态，
以及"每条用例都要记得 `clearForTests`"这种持续摩擦。所以现在的做法是：
**先留接口与枚举（恢复只要加一个实现类），把"维度 / 在线判断"写进本节作为待定事项。**

### 25.8 收尾：触发预设去编码 + 内部类型拆成顶层文件（2026-09-24）

#### 25.8.1 触发预设也改成枚举名

上一节把 `lifecycle` 改成枚举名之后，**触发侧还剩一张整型编码表**
（`recycleTriggerPresetCode`：0..4），两侧口径不一致 —— 同一个 XML 里
一处写名字、一处写数字，读的人必须先查表。

**做法**：`ActorRecycleTriggerPreset` 去掉 `code()` / `fromCode(int)` / `isKnownCode(int)` /
`knownCodes()`，XML 改 `recycleTrigger="HYBRID_ALL"`；
`ActorRuntimeConfig.readRecycleTriggerPresetCode` 重写为
`readRecycleTriggerPreset(Element)` —— 遍历 `values()` 匹配枚举名，
未命中则 WARN（带档位名、原始名、`Arrays.toString(values())`、生效值）+ 回退
`SharedConfig.DEFAULT_RECYCLE_TRIGGER_PRESET`（`HYBRID_INTERVAL_AND_COUNT`）。

**为什么值得改**（不只是好看）：整型编码**改名时编译器发现不了**。
本轮就踩过一次同类问题：IDE 把 `ActorMailboxRecycler` 改成 `ActorRuntimeMailboxRecycler`
只改了代码引用，argfile 登记行 / `{@code 旧名}` / 字符串字面量里还是旧名，
表现为"编译通过、用例全绿、但配置指向一个不存在的类"。枚举名至少能在
"读配置 + 报 WARN 带合法清单"这一步自证。

**改的地方**（一个都不能漏，否则是"配了但没生效"）：
`ActorRecycleTriggerPreset`（枚举）、`ActorRuntimeConfig`（属性名常量 `RECYCLE_TRIGGER_ATTR` +
解析方法 + `ProfileConfig` 字段/构造参数/取值器）、`ActorRuntimeFactory.resolveRecycleTriggerPreset`、
`src/main/resources/actor/actor_runtime.xml`（注释块 + 两个 profile 的属性）、
windowbench `BenchExecutor` 的生成串（`FIXED_INTERVAL_ONLY`）、
`target/classes/actor/actor_runtime.xml`（javac 不拷资源，**必须手动复制**）。

#### 25.8.2 内部类型拆成顶层文件

用户的要求是"不要过多使用内部类，有拆的必要就应该拆"。拆了三个：

| 原位置 | 现在 | 为什么拆 |
|---|---|---|
| `ActorRuntimeStats.RecycleStats` | `ActorRecycleStats`（顶层 public record） | 它的读者与判据表和 `ActorRuntimeStats` 不同（一个看背压与执行器，一个看回收是否真在动）；嵌在里面时 30 行判据表被埋在字段列表中间 |
| `ActorRuntimeMailboxRecycler.Port` | `ActorRuntimeMailboxRecyclerPort`（包级接口） | 实现方（`ActorRuntime`）与使用方（回收器、测试的假实现）在**不同文件**里，嵌套只让 `X.Y` 限定名散落到每处 javadoc 与测试 |
| `ActorMailboxInventory.Port` | `ActorMailboxInventoryPort`（包级接口） | 同上 |

拆完的可见性不变：两个 `*Port` 仍是**包级**接口（只给框架与同包用例用），
`ActorRecycleStats` 是 `public`（它是观测出口的一部分，业务侧要读）。
新增顶层文件后**必须同步两个 argfile**（`javac-misc-args.txt` / `javadoc-misc-args.txt`），
否则"编译通过"只是因为那个文件根本没被编译进去。

**与"触发通道"的契约也一起收进了枚举**（同日稍后，见 §25.9.3）：`*Port` 只负责
"把读数取出来"，"这条通道到底开没开"由 `ActorRecycleTriggerPreset` 的
`usesTickChannel()` / `usesCountChannel()` / `usesPressureChannel()` 回答，
策略侧不再有第二份 switch。

#### 25.8.3 顺手修掉的一个真缺陷

`ActorSubjectOfflinePolicy#needsLastActiveMillis()` 返回的是 `true` —— 与它自己的
javadoc（"本策略不读最后活动时间，所以邮箱连提交热路径上那次原子写都可以省掉"）矛盾。
后果是**每个主体离线策略的邮箱都白付一次原子写**，而且"省掉那次写"这个收益在
用例里被断言成 `false`、代码返回 `true` → `subjectOfflinePolicyDecidesOnlyByBusinessPredicate` 失败。
改成 `false` 后全绿。

**这条值得记**：上一轮"改完 `ActorRuntimeConfig` 还剩 4 处未清理"时**没有编译**，
于是这个失败被留到了下一轮才暴露 —— 判据仍然是"**改完源文件先编译再看结论**"。

#### 25.8.4 验证（实跑）

| 项 | 结果 |
|---|---|
| `javac @javac-misc-args.txt`（618 行清单） | exit 0 |
| `javac @javac-misc-test-args.txt` | exit 0 |
| `java @junit-misc-actor.txt` | `OK (119 tests)` |
| `javadoc @javadoc-misc-args.txt`（doclint） | exit 0、0 输出 |
| `javac @javac-main-args.txt`（windowbench） | exit 0 |
| `javac -Xlint:all` | 与基线一致（**当时** 6 条 `dangling-doc-comments`，5 条在 actor 包；本轮已清到 **1 条、actor 包内 0**，见 §25.9.2） |

**敏感性验证**：把 `readRecycleTriggerPreset` 里的
`if (preset.name().equals(name))` 改成 `if (false)`（= 不认识任何名字），
`configResolvesTriggerByPresetName` 类用例必须 RED；恢复后重新编译再跑全量。

### 25.9 收尾二：doclint 门禁收紧 + 触发通道口径收敛 + 死注释清理（2026-09-24）

起点是"还有哪些值得改进的地方"（用户明确：`actor_v2` 是平行代码，**不考虑**）。逐条如下。

#### 25.9.1 P0：doclint 门禁加 `-private`，立刻暴露 5 处断链

`javadoc` **默认只检查 public/protected**，而 actor 包的设计注释大头在
**package-private 类**里（`ActorRuntime` / `ActorMailbox` / `ActorRuntimeDefaults` /
`ActorRuntimeMailboxRecycler`）—— 门禁一直在给 `EXIT=0 LINES=0` 的**假绿**。
argfile 里插入 `-private` 后立刻报 5 条，全部修掉：

| 位置 | 错在哪 |
|---|---|
| `ActorRuntimeDefaults.java` | `{@link ActorRuntime#resolveScanBatch(int,long,int)}` —— 方法已搬到 `ActorRuntimeMailboxRecycler` |
| `ActorMailbox.java` | `{@link ActorRuntime#hasMustConsumePendingWork()}` —— 已搬到 `ActorMailboxInventory` |
| `ActorRuntimeFactory.java` | `{@link ActorManager#modulePermitCap(ActorRuntimeProfile)}` —— 该方法**不存在**（现为 `#windowOf(...)`） |
| `ModulePermitReporter.java`（2 条） | `<ul>` 里挂了裸文本 + 多余的 `</li>`（同一句话重复了一遍） |

**这条最值得记**：5 条断链全是"改名 / 搬方法"留下的，编译器一条都不报，
而"门禁绿"当时被当成"javadoc 没问题"。判据改成"**带 `-private` 时 `EXIT=0 LINES=0`**"。

#### 25.9.2 P1：清掉 5 条孤儿注释，全仓 `dangling-doc-comments` 6 → 1

`-Xlint:dangling-doc-comments` 的"基线豁免"会失效（旧条目和新条目在输出里长得一样，
于是"新增一条孤儿注释"没人发现）。本轮把 actor 包内的清到 0：

| 位置 | 孤儿注释是什么 |
|---|---|
| `ActorRuntime.java` | `resolveScanBatch` 的整段 javadoc（方法已搬走） |
| `ActorRuntime.java` | `requestShutdownPassivation` 两段 javadoc 叠在一起 |
| `ActorRuntime.java` | `tryRemoveMailbox` 的旧 javadoc —— **句子被截断**（"两条路径都必须经过同一把" 后面没了）+ 悬空 `@return` |
| `ActorRuntime.java` | `stats()` 的 javadoc 挂在了别的成员上方（已装回 `stats()`） |
| `ActorManager.java` | 描述**已删除的 `moduleWindowDivisor`** 的注释（现语义是"窗口本身 + 预算校验"，见 §24） |

现基线：**1 条**（`monitor\DbConnectorMonitor.java:15`，actor 包外、预存在）。
**判据：actor 包内必须为 0**，一旦出现就是本轮改动引入的。

#### 25.9.3 P2：触发通道开关收敛进枚举（去掉 3 个 switch）

原先 `ActorRecycleTriggerPolicy` 对**同一个枚举**有 3 个独立 switch
（`shouldTriggerOnTick` / `supportsCountTrigger` / `supportsResourcePressureTrigger`），
加一个预设要同时改三处，而漏改一处的表现是**静默的**（例如漏在 `supportsCountTrigger` 里，
新预设的数量通道永远不触发，日志上没有任何痕迹）。

现在 `ActorRecycleTriggerPreset` 的 3 个布尔是**构造参数**，并对外提供
`usesTickChannel()` / `usesCountChannel()` / `usesPressureChannel()`；策略侧只做委派。
**加预设时编译器会逼着写全三个通道。**

#### 25.9.4 P3：统一"通道是否启用"的口径（`countThreshold = 0`）

`ActorRecycleTriggerState#tryMarkCountTriggered` 把 `threshold <= 0` 当作"关闭该通道"
（字段注释也这么写），而 `supportsCountTrigger()` 原先只看 preset →
生产默认 `HYBRID_ALL` + `recycleCountTriggerThreshold = 0` 时，
**启动判定认为"数量通道启用"、实际判定永远返回 false**，两套口径。

改法：`supportsCountTrigger() = preset.usesCountChannel() && countThreshold > 0`。

**压力侧刻意不加阈值条件**：压力阈值的 `100` 不是"关闭"而是"只在完全饱和时触发"
（`permitUsagePercent >= 100` 确实会发生），所以压力通道的"关掉"只能由 preset 表达。
两条通道的口径**故意不一样**，改的时候不要"顺手统一"。

#### 25.9.5 P5：三处小清理

| 项 | 改了什么 |
|---|---|
| P5-1 | `SharedConfig.DEFAULT_LIFECYCLE` 复用 `ActorRuntimeDefaults.LIFECYCLE_POLICY`（原先同一个默认值有两份声明）；"默认编码"措辞改"默认预设" |
| P5-2 | `ActorRuntimeMailboxRecycler` 的注释仍写"生命周期策略与**存活探针**的异常"（探针已删）→ 去掉探针 |
| P5-3 | `forceShutdown()` 对 `mailboxMap.values()` **遍历两遍**（两遍之间无状态变化）→ 合成一趟 |

#### 25.9.6 验证（实跑）与敏感性

| 项 | 结果 |
|---|---|
| `javac @javac-misc-args.txt` | exit 0 |
| `javac @javac-misc-test-args.txt` | exit 0 |
| `java @junit-misc-actor.txt` | **连跑 3 次 = `OK (122)` / `OK (122)` / 1 失败**（失败项每次不同，见下） |
| `javadoc @javadoc-misc-args.txt`（**含 `-private`**） | **EXIT=0 LINES=0** |
| `javac @javac-main-args.txt`（windowbench） | exit 0 |
| `javac -Xlint:all` | `dangling-doc-comments` **1 条**（`monitor\DbConnectorMonitor.java:15`，actor 包外，预存在） |

**⚠️ 单次"全绿"不能当证据**：连跑 3 次里挂的那 1 次，**每次不是同一条** ——
`ActorTypeRebindGuardTest`（2 条，依赖 `ActorManager.INSTANCE` 的进程级全局绑定状态）
与 `ActorRecycleIdleGuardTest#shouldScanAndRecycleWhenMailboxAsksForRecycling`（秒级固定等待）。
两者都**不是本轮改动引入**（成因写在各自类注释里）。
**判据**：结构性/并发改动后连跑 2–3 次；单条失败先重跑，不复发记为飘用例（**记下用例名**），
同一用例连续复现才当回归。

敏感性验证（各自**恰好 1 条 RED**，恢复后重新编译再跑全量）：

| 临时缺陷 | 对应用例 | 结果 |
|---|---|---|
| `readRecycleTriggerPreset` 的 `if (preset.name().equals(name))` → `if (false)` | `configResolvesTriggerByPresetName` | RED ×1 |
| `supportsCountTrigger()` → `return preset.usesCountChannel();`（还原 P3 缺陷） | `countChannelIsOffWhenThresholdIsZero` | RED ×1 |
| `RESOURCE_PRESSURE_ONLY(false,false,true)` → `(false,true,true)`（还原 P2 缺陷：把数量通道也标成启用） | `presetChannelsAreTheSingleSourceOfTruth` | RED ×1 |

⚠️ 第 1 条踩到一个坑：用 `[regex]::Replace($t,$pat,$rep,1)` 想只改触发侧那一处，
**第 4 个参数是 `RegexOptions`（1 = IgnoreCase），不是"只替换一次"**，于是
`readLifecyclePreset` 里一模一样的写法被一起改了 → **两条用例同时红**。
**判据是"只有目标用例红"**：动手前先 `Select-String` 数一遍匹配次数。

#### 25.9.7 其余待办（第 1 项已在 §25.10 完成）

1. ~~**飘用例的根因修复**~~ **已完成（2026-09-24，见 §25.10）**：
   固定等待改成"等条件成立"、清理改成"重试 + 断言无残留"。
   §25.10 里同时记了一条反例（"拖慢 actor 创建"复现不出旧失败），不要照抄它的结论。
2. **压力判据与"该不该回收"无关**（已记在 `ActorRecycleStats` 的判据表里）：
   压力通道用瞬时资源占用，而 IO 型业务下窗口长期贴顶（"忙" ≠ "这些 actor 该回收"）。
   **改之前先拿数据**：看 `triggeredByPressure` 在涨而 `recycledMailboxes` 不涨是否成立。
3. **`ActorRuntime` 约 1300 行 / `ActorMailbox` 约 1015 行**：是否还有可拆的协作面
   （关闭流程？观测装配？）—— 需先读清再决定，本轮没动。
4. **P4（`actor_v2` 死代码）用户明确"不考虑"**，记录在案后不再提：它仍是全仓零引用、
   在 `javac-misc-args.txt` 里（每次编译都编、贡献 1 条 lint）、不在 `javadoc-misc-args.txt` 里，
   内部还留着本轮已从 `actor` 包删掉的 `ActorLifecyclePolicyPreset` / `ActorLivenessProbe` /
   `recycleTriggerPresetCode`。

### 25.10 飘用例的根因处理（2026-09-24）

§25.9.6 记下"连跑 3 次里 1 次挂、每次挂的不是同一条"，本轮把它按根因修掉。

**改了什么**

| 用例 | 改动 |
|---|---|
| `ActorTypeRebindGuardTest`（4 条） | 4 处 `sleepMillisUninterruptibly(200L)` → `awaitActorAndMailboxReady(actorId, createdActors)`：等"actor 已创建**且**邮箱已进索引"（上限 20s），等不到就失败且信息能区分"没建起来"与"行为错" |
| `ActorTypeRebindGuardTest`（另两处） | `waitUntil(createdActors >= 2, 20L)` 的返回值原先被丢弃 → 补 `assertTrue`（否则失败时只看到 `expected:<2> but was:<1>`，读不出是"没等到"） |
| `ActorTypeRebindGuardTest#tearDown` | 丢弃改成**重试到清空**（≤20 次 × 50ms），并**断言** `countMailboxesOfType(MODULE) == 0` |
| `ActorRecycleIdleGuardTest#shouldScanAndRecycleWhenMailboxAsksForRecycling` | 删掉两处**中间快照**断言（"此刻恰好 32 个邮箱"、"可回收计数恰好 32"），改为等**结论**：`mailboxes.isEmpty() && recycledMailboxes >= ACTOR_COUNT`（15s），随后断言 `scannedMailboxes > 0`、`recyclableMailboxes == 0` |

**为什么"中间快照"必然飘**：邮箱一进索引就算"要求回收"（`onMailboxCreated` 只看 `wantsRecycling()`，
而该用例用的是 1ms 空闲策略），扫描线程是 1s 节拍 —— 只要"提交循环 + 断言"这一段被拖慢到
跨过一个节拍，就会有邮箱在断言前被摘除。**这种断言断言的是机器速度，不是被测行为。**

**敏感性验证（实跑）**

| 临时缺陷 | 结果 |
|---|---|
| 提交循环中途插 `sleepMillisUninterruptibly(1500L)`（模拟慢机器）+ **还原旧的中间快照断言** | **RED ×1**：`shouldScanAndRecycleWhenMailboxAsksForRecycling`，`AssertionError: 预热后邮箱应全部就位` |
| 同一停顿 + 新的结论性断言 | **GREEN**（`OK (5 tests)`） |
| `tearDown` 不做丢弃（模拟"清理没生效 / 丢弃只部分成功"） | **RED ×7**（4 条用例共 7 次失败），报错点名 `用例结束时不得留下本 module 的邮箱 expected:<0> but was:<1>` —— 与实测到的"**两条一起挂**"签名一致（污染会级联到后续用例） |
| 恢复 + 重新编译（单类） | `OK (4 tests)` / `OK (5 tests)` |

**一条反例要如实记下**：想用"把 `createActor` 拖慢到 500ms"来复现 `ActorTypeRebindGuardTest`
的固定等待，**没有复现**（旧代码照样绿）—— 因为 `shutdownModule` 会等邮箱空闲，
而 actor 创建发生在消息执行期间，等下去 actor 自然已经存在。所以那 4 处固定等待的替换是
**防御性**的（等真正的先决条件、失败信息可读），**不是**实测到的飘因；
实测到的飘因是**清理失效导致的跨用例污染**（`retiredModules` + `requireNoOrphanMailboxes` 是
进程级全局状态，前一个用例留下的遗留邮箱会让下一个用例在构造函数里就失败）。

**判据（可复用）**：修飘用例时"改完绿了"不构成证据 —— 要么构造出**确定性**的时序缺陷
（拖慢某一步 / 插入停顿 / 让清理失效）证明旧写法必红、新写法仍绿；要么如实说明这次只是
"换成了等条件"，不要声称复现过（否则下次会把"没验证"当成"验证过了"）。

### 25.11 第十一轮：回收"压力通道"的实测（P3 的"改之前先拿数据"，2026-09-24）

**要回答的问题**：`ActorRecycleStats` 的判据表里写着"triggeredByPressure 在涨而
recycledMailboxes 不涨 = 压力判据与'该不该回收'无关"。这条此前只有推理，没有数字，
所以本轮做成可复跑的实测：**它在什么负载形状下触发、触发了有没有用、代价有多大、收益是多少**。

**实测台**：`上游基础框架工程的 ActorRecyclePressureBench`
（模块内 `main`，命名不以 `Test` 结尾 → 不被 surefire 收集；已登记进 `javac-misc-test-args.txt`）。
8 个场景每个只改一个变量；**每个场景重复 3 次取中位数**，且轮次在外、场景在内
（让 JIT / 机器状态的变化平摊到所有场景 —— 第一轮单次运行时，同一配置跑两次差过 27%）。

```
java -Dstdout.encoding=UTF-8 -cp <classpath> \
     ActorRecyclePressureBench \
     --seconds=10 --window=64 --actors=128 --io=10 --repeat=3 --out=results
```

留底：`platform-results/2026-09-24_182022-recycle-pressure/`（meta.txt / results.tsv / report.txt /
conclusion.txt）+ 跨运行汇总 `platform-results/history.tsv`。

**实测数据（12 核；窗口 64、128 actor、10ms 模拟 IO、节拍 1s；中位数 of 3）**

| 场景 | 形状 | 吞吐 msg/s | spread% | pressure | tick | scanned | recycled | 回收延迟 ms |
|---|---|---|---|---|---|---|---|---|
| A | 无候选（= 生产画像 `ALWAYS_ALIVE`） | 5700 | 1.41 | 0 | 0 | 0 | 0 | – |
| B | 候选都忙 + 只有节拍 | 5653 | 1.08 | 0 | 10 | 1280 | 0 | – |
| B2 | 与 B 相同（用来量散布） | 5670 | 0.17 | 0 | 10 | 1280 | 0 | – |
| C | 候选都忙 + 混合触发但几乎不触发（100/100 + 冷却 1h） | 5679 | 1.47 | 1 | 10 | 1347 | 0 | – |
| D | 候选都忙 + **生产参数**（85/75 + 冷却 10s） | 5683 | 0.20 | 2 | 10 | 1479 | 0 | – |
| E | 同 D 但冷却取下限 1s | 5676 | 0.45 | 10 | 10 | 2492 | 0 | – |
| F | 混合（56 忙 + 8 空闲候选）+ 压力 + 节拍 30s | 2849 | 0.51 | 2 | 0 | 105 | 8 | **10045** |
| G | 同 F 但只有节拍 30s | 2854 | 0.15 | 0 | 1 | 64 | 8 | **30038** |

**三条结论（每条都能指导动作）**

1. **判据表那条成立，但只在"候选都忙"的形状下成立**：D 里 `pressure=2`、`scanned=1479`、
   **`recycled=0`** —— 触发与扫描都在动，回收数为 0。原因是"要求回收"（`wantsRecycling()`）
   ≠"现在空闲"（`canRecycle`）：压力通道扫的正是那些要求回收但此刻都在跑的邮箱，
   这一形状下它只把扫描游标往前推。E（冷却 10s→1s）把触发次数从 2 提到 10、扫描量从 1479
   提到 2492 —— **触发频率与扫描量由冷却决定，与"该不该回收"无关**。
2. **热路径代价在本机测不出**：B→C（只差"每次提交算两个百分比"）= +0.45%，
   C→D（再让压力真的触发）= +0.07%，都**小于重复运行的散布（0.17%~1.47%）**。
   所以**不要**拿单次运行的差去声称它有多大代价（第一轮单次实测里同一配置差过 27%）。
   结构性代价是**读代码**读出来的：候选存在时每次提交调 `permitUsagePercent()`
   （读 AQS 状态）与 `readyQueueUsagePercent()`（`LinkedBlockingDeque` 的 `size()` +
   `remainingCapacity()`，**各取一次锁**）；生产默认（`ALWAYS_ALIVE`）下
   `recyclableMailboxCount == 0` 短路，连这两次调用都没有。
3. **收益上界 = `min(压力冷却, 扫描节拍) − 空闲门槛`**：混合负载下 F 用 10045ms 收回 8 个空闲候选，
   G 用 30038ms —— 提前 **19.99s** ≈ 30s 节拍 − 10s 冷却。压力通道**不能**越过"空闲门槛"，
   也**不能**加速一轮全量扫描；它只是把"下一个节拍才扫"提前成"下一个压力命中就扫"。

**决策（2026-09-24，用户拍板）：保持现状** —— 只把数据与判据留在文档里（本节 +
`copilot-instructions.md` §十 + `actor-key-rules.md` 的触发策略一节 + `ActorRecycleStats` 的判据表）。
**理由**：生产默认 `lifecycle="ALWAYS_ALIVE"` 时 `recyclableMailboxCount == 0` 空转短路，
代价与收益都是 0；启用 per-actor 空闲回收后代价在吞吐上测不出（<1.5% 散布），
收益则被"min(冷却, 节拍) − 空闲门槛"卡住。**重新评估的触发条件**：业务真的启用
per-actor 空闲回收、且在意"空闲后多久被收" —— 那时先调小 `mailboxRecyclerCheckMs`。

**当时给出的判断（留档，供将来重新评估时对照）**

- 压力通道**不是**"配了没用"：混合负载下确实提前回收（本轮实测 20s）。
- 但它**不是"让回收更准"的判据**：它表达的是"系统忙"，而"系统忙"与"某些 actor 空闲"
  只是**弱相关** —— 忙碌形状下白触发（D），空闲形状下不触发（G 的 `pressure=0`）。
- 若目标是"空闲 actor 尽快被收"，**更直接的做法是把节拍调小**（`mailboxRecyclerCheckMs`，
  例如 30s → 10s）：收益与负载形状无关（空闲后 ≤ 一个节拍必被扫到），代价是周期扫描次数按比例增加
  （**只有存在候选时才真的扫**，每次受 200ms 时间预算与批量自适应约束）；
  而压力通道的收益依赖"恰好处于混合形状"，调阈值/冷却只影响代价。
- 若要把压力通道换成"能指导回收"的判据，方向就是判据表里那条：
  **改用"回收候选占比 / 邮箱数上限"**（有候选空闲才值得扫），而不是瞬时资源占用。

**方法学上踩到的一个坑（已写进 `copilot-instructions.md`）**：不要给这两个百分比调用做 ns/op
微基准 —— JIT 会把循环不变量提出去，量出来的数比 harness 底噪还小
（控制项 `() -> 1` = 8ns，而 `deque.size() + deque.remainingCapacity()` = 6ns）。

**适用前提**：模拟 IO（`Thread.sleep`）、进程内单 runtime、单机 12 核；吞吐是"中位数 + 散布"，
散布就是本机这一次运行的噪声底，不能跨机器/跨负载形状照搬。

### 25.12 第十二轮：`ActorRuntime` / `ActorMailbox` 该不该再拆（P3-2，**读清后结论：不拆**）

**怎么判的（可复现，两步）**

1. 用 §四 的判据：要拆的代码如果只碰**一张**共享结构 → 可以拆；
   如果它的状态被**多条路径**共享、而正确性来自"路径之间的顺序" → 拆分只会把不变量切碎。
2. 机械统计两件事：**代码行数**（不是总行数），以及**每个候选字段被几个方法引用、这些方法跨几个关注点**
   （做法：先按大括号配平切出每个方法的行范围，再统计字段名在范围内的出现次数；
   注意多行签名的方法要按配平后的范围算，否则跨度会被高估 —— 第一次用"下一处 `) {`"估跨度时，
   `submit` 被算成 107 行，实际只有 20 行）。

**结构数据（实测）**

| 类 | 总行数 | **代码行** | 注释行（占比） | 方法数 | 平均每个方法 | 最长方法 |
|---|---|---|---|---|---|---|
| `ActorRuntime` | 1340 | **688** | 586（44%） | 60 | 约 11 行代码 | 50 行（`dispatchLoop`） |
| `ActorMailbox` | 1082 | **543** | 475（44%） | 52 | 约 10 行代码 | 39 行（`requestShutdownPassivation`） |

（对照：已拆出去的 `ActorRuntimeMailboxRecycler` 注释占比 52%、代码 275 行 —— 拆出去的类注释占比更高。）

**结论一：这两个类的问题不是"行数"，也不是"长方法"。** 1340 行里只有 688 行代码（44% 是注释，
本项目刻意为之），最长方法 50 行。以"压缩行数"为目标的拆分从方向上就是错的（§四 已记：
拆完总行数是**涨**的，涨的全是"为什么这么拆"的文档）。

**结论二：按判据逐个候选过一遍（字段 → 方法引用数是实测的）**

| 候选簇 | 字段共享实测 | 判定 |
|---|---|---|
| **观测面** → `ActorRuntimeObservability`：`rejectedSubmissions` / `scheduleFailures` / `passivationFailures` / `typePermitDenied` / `recycledMailboxes` + `stats()` 组装 + `warnSlowSlices()` + 模块许可被拒统计 | 5 个计数器各只被 **1~2 个方法**引用；`stats()` 只读；`warnSlowSlices()` 只读遍历 `runningSlices` | **唯一够格的候选**。但 Port 要 8 个成员（`profile` / `mailboxCount` / `readyQueueDepth` / `overflowQueueDepth` / `runningSliceCount` / `runningSlices` / `recycleStats` / `isShutdown`）—— **正好压在 §四 的"超过 ~8 个成员就要重新想"上**；搬走约 150 行代码（含注释约 200 行） |
| **关闭面** → `ActorRuntimeShutdown`：`accepting` / `active` / `shutdownStarted` / `mustConsumeInFlight` | `active` 被 **11 个方法**引用，横跨派发自愈 / 提交 / 执行 / 回收 / 关停 5 个关注点 | **不拆**：与 `MailboxPassivation` 同类（§23.4）—— 拆分就是把"阶段顺序"这条不变量切到两个文件里 |
| **调度 / 窗口面**：`permits` / `readyMailboxes` / `overflowMailboxes` / `maxConcurrentTasks` / `runningSlices` | `permits` 被 6 个方法引用（派发 / 执行 / 自续 / 观测）；两条队列各被 5~7 个 | **不拆**：它就是 runtime 的本体（`package-info` 把它定位成"编排者"） |
| **dispatcher 自愈面**：`dispatcherExecutor` / `dispatcherThreadRef` / `dispatcherFutureRef` / `dispatcherSubmitting` / `dispatcherWatchdogFuture` / `scheduleFailureStreak` | 这些字段本身只被 2~4 个方法引用，但那些方法**同时**引用 `active` 与两条队列 | **不拆**：要跨类共享关闭状态 + 队列，**两条**共享结构（> §四 的"一张"） |
| `ActorMailbox` → 慢片计时（`sliceStartedAtMillis` / `slowSliceWarnedAtMillis`） | 只被 4 个方法引用（干净小岛） | **不值**：2 字段约 50 行，形成不了独立职责 |
| `ActorMailbox` → 模块许可（`modulePermit`） | 2 个方法，纯委派给 `TypePermitGate` | **不值**：1 字段 2 方法的转发类 |
| `ActorMailbox` → passivation 标记 | `actor` 被 **20 个方法**、`retired` 被 **15 个**、`submitLock` 被 **11 个**、`queue` 被 **10 个**引用 | **不拆**：§23.4 已判过（5 标记 × 5 路径） |

**结论三（本轮决定）：不拆。** 将来若一定要动，按成本从低到高：

1. **零风险**：把观测面在 `ActorRuntime` 内**显式成块**（注释分节），并维护 `package-info.java` 的
   "常见改动 → 从哪里下手"表（这张表已经维护着，新增协作者必须同步）；
2. **低风险**：把观测面拆成 `ActorRuntimeObservability`（8 成员 Port，搬约 200 行含注释）——
   收益是边界清晰，代价是多一层间接；**要做就得一起决定是否接受 8 这个账单**；
3. **不建议**：关闭面 / 调度面 / dispatcher 自愈面，以及 `ActorMailbox` 的任何拆分 —— 判据都指向
   "会把不变量切碎"。

**判据（下次遇到同类问题直接用）**：先数两件事 —— ①**代码行**（不是总行数）；
②候选字段被**几个方法**引用、这些方法是否跨关注点。**跨关注点引用数 ≥ 5 的字段所在的簇，不要拆。**

### 25.13 第十三轮：观测面拆成 `ActorRuntimeObservability`（**已实施**，2026-09-28）

§25.12 的结论是"不拆，除非将来一定要动；若动，低风险选项是把观测面拆出去"。
本轮按用户要求**实施了那个低风险选项**（其余候选仍按 §25.12 的结论不动）。

**账单：Port 7 个成员**（模块约定：超过 ~8 个就要重新想）

| 成员 | 为什么需要 |
|---|---|
| `profile()` | 快照里标识来源 |
| `mailboxCount()` / `readyQueueDepth()` / `overflowQueueDepth()` | 三个不同结构的深度；合并只能靠"只服务观测的值对象"，账单从"3 个可读方法"变成"1 个方法 + 1 个新类型"，更绕 |
| `runningSlices()` | **一个方法同时服务两个需求**：`snapshot()` 要 size、`warnSlowSlices()` 要遍历（返回活视图，不复制） |
| `recycleStats()` | 由 runtime 组装（它同时持有回收器读数与 `recycledMailboxes`）；否则观测面要认识回收器 |
| `isShutdown()` | 快照里标注"计数是关闭前的累计值" |

**`recycledMailboxes` 刻意留在 runtime**（不在观测面）：它是**回收面状态**而不是观测计数 ——
"因生命周期策略判定通过而摘除"与回收器读数一起构成 `ActorRecycleStats`。搬走会让
"谁拥有回收面状态"出现两个答案。这是"按职责拆"而不是"按文件长度拆"的具体体现。

**实施代价（只有一处）**：`ActorRuntime#isShutdown()` 要从包内可见放宽到 `public` ——
接口方法不能收窄可见性（与 `tryRemoveMailbox` 那两处同理，本类仍是包内可见）。
其余调用点**一个都不用改**：`stats()` 与 `typePermitDenied(String)` 保留为转发
（用例、`ActorManager`、`ActorRuntimeMonitor` 的视角不变），`ActorMailbox` 仍只认识 `owner`。

**行数（实测）**

| 文件 | 总行数 | 代码行 | 注释行 | 方法数 |
|---|---|---|---|---|
| `ActorRuntime`（拆前 → 拆后） | 1340 → **1324** | 688 → **666** | 588 | 60 → 64 |
| `ActorRuntimeObservability`（新增） | 218 | 77 | 130（60%） | 8 |
| `ActorRuntimeObservabilityPort`（新增） | 76 | 11 | 57 | 0 |

**拆分暴露的覆盖缺口（本轮最有价值的产出）**：拆分把"本类字段直写"变成"转发到协作者"，
而**转发丢了不报错** —— 现象是快照里计数恒 0，而失败明明在发生（线上才看得出来）。
逐条查覆盖时发现 **三个 runtime 级计数此前零用例**：

| 缺口 | 补的断言/用例 |
|---|---|
| `scheduleFailures` | `ActorScheduleFailureTest` 两条用例各补一条断言（执行器持续拒绝 / 抛 Error） |
| `passivationFailures` | `ActorPassivationSemanticsTest#shouldRetryFailedPassivationInsteadOfGivingUpOnce` 补增量断言 |
| 慢时间片告警（`warnSlowSlices`） | `ActorRuntimeMaintenanceTest` 新增 `shouldWarnWhenSliceRunsLongerThanThreshold`（用邮箱上的**限流标记**当证据，不抓日志 —— 异步 appender 会让用例变飘） |

**敏感性验证（4 处，各自实跑）**

| 注入的临时缺陷 | 期望 | 实测 |
|---|---|---|
| A：`snapshot()` 里 `rejectedSubmissions` 与 `scheduleFailures` **字段错位**（编译器不报，类型都是 `long` —— 最危险的静默缺陷） | 背压用例 RED ×1 | ✅ `shouldCountRejectedSubmissionsWhenMailboxIsFull`，`expected:<1> but was:<0>`（`Tests run: 8, Failures: 1`） |
| B：删掉 `onScheduleFailure` 的转发 | 两条断言 RED | ✅ `Tests run: 3, Failures: 2`（正是补了断言的两条） |
| C：删掉看门狗里的 `warnSlowSlices` 转发 | 慢片用例 RED ×1 | ✅ `Tests run: 8, Failures: 1` |
| D：删掉 `onPassivationFailure` 的转发 | passivation 用例 RED ×1 | ✅ `Tests run: 3, Failures: 1`（**加固前是 2 条**，见下） |

**D 顺带修掉一个用例卫生问题**：第一次注入 D 时，除了目标用例，还连带
`shouldRearmFinalPassivationAfterNewWorkArrives` 一起红 —— 看起来像"缺陷影响了两条"。
真因是目标用例提前失败后，它的**卸载线程仍在跑**（`shutdownModule` 会摘邮箱、注销模块），
而本类用例共享 GLOBAL runtime → 污染下一条。修法：把 `unloader.join` 放进 `finally`
（断言失败也要收干净），之后重跑 D 变成**恰好 1 条 RED**。
**判据**：敏感性验证出现"多条红"时，先问"是不是前一条失败后留下了在跑的线程/未清的状态"，
不要先怀疑被测代码 —— 这与 §25.10 的"清理失效导致跨用例污染"是同一类。

**同步项（一个都不能漏）**：两个 argfile（`javac-misc-args.txt` / `javadoc-misc-args.txt`）各加 2 行；
`package-info.java`（协作者列表改成"三个协作者" + 观测面分工 + "常见改动"表加一行
"加/改运行态计数或快照字段 → `ActorRuntimeObservability`"）；`ActorObservation` 的
**观测点登记表**（`ActorRuntime#recordTypePermitDenied` → `ActorRuntimeObservability#...`，
并写明"两类观测"的区别：受总开关控制的"为定模块额度临时加的" vs 常驻运行态画像）。

**验证（实跑）**：`javac` main/test exit 0 · `javadoc -private` **EXIT=0 LINES=0** ·
`java @junit-misc-actor.txt` **连跑 2 次 `OK (123 tests)`**（122 + 新增慢片用例 1 条）。

### 25.14 第十四轮：48 个 .java（51 个文件）要不要按功能拆子包（**结论：不拆**，2026-09-28）

**触发**：包下文件已到 51 个，读代码时"找不到文件"。§四 早就写过"不要拆子包"，
但那是 44 个文件时的结论 —— 本轮用**当前数字**重新评估，并给出可替代方案。

**实测 1：组间代码级引用（行计，按 7 个功能组）**

| 组 | 文件数 | 组间引用（出 → 入） |
|---|---|---|
| API 业务接口 | 15 | →API 134、→CORE 8、→OBS 3、→CONF 2、→STRAT 2 |
| STRAT 策略 | 7 | →STRAT 15（**不依赖任何其它组**） |
| CORE 核心 | 4 | →API 153、→CORE 48、→CONF 26、→OBS 19、→PEND 14、→COLLAB 10、→STRAT 6 |
| COLLAB 协作者 | 6 | →CORE 46、→CONF 9、→API 8、→COLLAB 6、→OBS 4、→STRAT 3 |
| CONF 配置 | 4 | →STRAT 25、→CONF 14、→API 3、→CORE 2 |
| OBS 观测 | 7 | →OBS 16、→CORE 6、→API 3、→CONF 1 |
| PEND 队列元素 | 5 | →API 41、→CORE 7、→PEND 4 |

**CORE 与其余每一组都是双向**（153/8、10/46、26/2、19/6、14/7）→ 任何子包划分都会形成
**包级循环**；而本工程**没有 JPMS**（`module-info.java` = 0），没有"跨包选择性授权"这个工具。

**实测 2：拆包要放宽多少可见性**

48 个 .java 里 **23 个是包内可见**（内部实现）。逐个统计"被其它文件引用"的结果是
**23 / 23 全部被引用**（引用最多的：`ActorRuntime` 10 个文件 33 行、`ActorMailbox` 7 个文件 64 行、
`ActorRuntimeDefaults` 9 个文件 31 行、`TypePermitGate` 5 个文件 13 行、
`PendingItem` 5 个文件 12 行、`ActorManager` 4 个文件 14 行）。
**拆包 = 这 23 个类型全部变 `public`**，也就是"内部实现泄漏成对外 API"，
与 `ActorRuntimeMonitor` 类注释里那条设计（"权限边界与代码可见性边界一致"）直接冲突。

**实测 3：跨模块破坏面**

`import *` 共 **29 处 / 12 个文件 / 4 个模块**
（业务服工程、跨服工程、原版压测工具、上游基础框架工程 自身），
涉及 `ModuleActorEntry` / `StatefulModuleActorEntry` / `ManagedActor` / `PassivationOutcome` /
`ActorKey` / `ActorRuntimeProfile` / `ActorRuntimeConfig` / `ActorLifecyclePolicy` /
`ActorRuntimeMonitor` / `ActorRuntimeStats` / `ModulePermitStats`。
搬动 public API 就要改这些 import；而"public API 留原地、内部实现搬走"正是实测 2 要付的代价。

**唯一单向的组（策略组）为什么也不该搬**：它不依赖任何其它组（`STRAT→*` = 0），
看似最干净的候选。但组内两类混在一起：
- `ActorRecycleTriggerPolicy` / `ActorRecycleTriggerState` / `ActorRecycleTriggerPreset` 是**内部实现**
  （`of(...)` 是包内静态工厂，`ActorRuntimeFactory` 用它）→ 搬出去必须放宽可见性；
- `ActorLifecyclePolicy` / `ActorLifecyclePreset` / `ActorIdleTimeoutPolicy` / `ActorSubjectOfflinePolicy`
  是**业务 public API**（业务 `new ActorIdleTimeoutPolicy(...)`、实现 `isSubjectRecyclable`）→
  搬出去会改 29 处跨模块 import 中的一部分。
  两者必须一起搬（否则策略组内部又出现跨包引用），于是"既放宽可见性、又破坏业务 import"。

**结论与落地**：**不拆子包**。可读性在**文档层**解决 ——
`package-info.java` 新增"**文件目录（48 个 .java，按功能分组）**"：7 组、每组一句话职责 + 全部文件
（`{@link}` 形式便于跳转），并写明"与已有'常见改动 → 从哪里下手'表的分工"：
那张表回答"**改什么看哪里**"，这张目录回答"**文件在哪**"。
**判据（可复核）**：目录覆盖全部 .java 且无重复 —— 本轮实测 48 个文件 / `{@link}` 去重 48 / 差集为空。

**顺带记录的噪声**：本轮试过用正则统计"public 类里的 package-private 成员"，
结果 40 个里有假阳性（接口方法在源码里不写 `public`、枚举常量同理），**数字不可用**，
所以不作为论据。**判据**：统计"可见性"这类事必须能区分接口/枚举/类的上下文，
正则做不到就换成类型级统计（如本轮的"类型被几个文件引用"），别把噪声当证据。

### 25.15 按"对外可见 / 对内可见"拆子包的**改动清单**（未实施，2026-09-28）

§25.14 的结论是"不拆"，但用户提出一个**不同的拆法**：不改对外 API 的包路径，
只把"对内可见"的类型搬进子包。这与我评估过的"拆 API 组"不同，代价小得多，
所以本轮把它做成可执行的清单（**先给清单，不实施**）。

**目标结构**

| 包 | 内容 | 文件数 |
|---|---|---|
| `com.zyd.game.actor`（不变） | 25 个 `public` 类型：业务 API + 配置 + 观测出口 + 策略 + 快照数据 | 25 |
| `internal`（新增） | 23 个 `package-private` 类型：runtime / mailbox / manager / 协作者 / 队列元素 / 内部策略运行态 | 23 |

**收益（实测）**：跨模块 `import` **0 处改动**（业务只看 `actor` 包，29 处 import 全部不动）——
这是本方案相对"拆 API 组"的关键优势。

**改动项 1：必须放宽为 `public` 的类型（4 个）** —— 判据是"被 `actor` 包的文件引用"

| 类型 | 谁引用它（`actor` 包内） | 备注 |
|---|---|---|
| `ActorManager` | `ModuleActorEntry`、`StatefulModuleActorEntry`、`ActorRuntimeMonitor` | **破坏设计边界**，见下 |
| `TypePermitGate` | `ActorMailboxConfig`、`ModuleActorEntry` | 它是 `ActorMailboxConfig`（public record）的**组件类型** → 必须 public 才能在 API 签名里出现 |
| `ModulePermitReporter` | `ModuleActorEntry` | 周期上报 |
| `ActorRuntimeDefaults` | `ActorRuntimeConfig` | 常量表 |

其余 19 个对内类型**只被同包（`internal`）引用** → 可见性不变（这是本方案省下来的部分）。

**改动项 2：必须放宽的 `package-private` 成员**

(a) 被 `actor` 包调用的对内成员（实测命中 11 个，其中 2 个是接口方法的假阳性）：

| 成员 | 所在类型 | 调用方（`actor` 包） |
|---|---|---|
| `registerModule` / `unregisterModule` / `modulePermit` / `modulePermitStats` / `submitActorAction` | `ActorManager` | `ModuleActorEntry`、`StatefulModuleActorEntry`、`ActorRuntimeMonitor` |
| `submit` / `stats` | `ActorRuntime` | `ModuleActorEntry`、`ActorRuntimeMonitor` |
| `maxConcurrentTasks` | `TypePermitGate` | `ModuleActorEntry` |
| `startIfNeeded` | `ModulePermitReporter` | `ModuleActorEntry` |
| ~~`run`（`PendingItem`）、`profile`（`ActorRuntimeObservabilityPort`）~~ | — | 假阳性：接口方法在源码里不写 `public` |

(b) 被 `internal` 包调用的对外成员（反向）：

| 成员 | 所在类型 | 调用方（`internal` 包） |
|---|---|---|
| `resolveLifecyclePolicy` / `profileConfig` | `ActorRuntimeConfig` | `ActorRuntimeFactory`、`ActorManager` |
| `resolveMailboxConfig` | `ModuleActorEntry` | `ActorManager` |

**改动项 3：测试怎么办（这是本方案真正的成本所在）**

实测：测试调用了对内类型的 **59 个 `package-private` 成员**，横跨 **23 / 24 个测试文件**。
两个子选项，**必须二选一，且都有代价**：

| 子选项 | 做法 | 代价 |
|---|---|---|
| **T1 测试留在 `actor` 包** | 测试文件不动包，只加 import（实测 23 个文件、66 条） | 那 **59 个成员要放宽为 `public`** —— 包括 `ActorRuntime#submit/stats/setMailboxConfigResolver`、`ActorManager#registerModule/unregisterModule/modulePermit`、`ModulePermitGate#tryAcquire/peakInFlight/peakAndReset`、`ActorRuntimeMailboxRecycler#onActorCreated/onResourcePressure/recyclableMailboxCount`、`ActorRuntimeObservability#snapshot` 等。**这些是"内部实现"，变 public 就是泄漏成 API**；且与既有做法冲突（`ActorRuntimeTestSupport` 类注释写明"为了让生产代码保持原有可见性（不因测试放宽封装），这里集中放置反射入口"） |
| **T2 测试跟着搬**（对内测试进 `actor.internal`） | 不用放宽那 59 个 | ① 测试文件要**分两处**；② 共享支撑 `ActorRuntimeTestSupport`（`package-private`，被 23 个文件用）**跨包** → 要么变 public，要么拆两份；③ 配置类测试（`ActorRuntimeConfigModuleOverrideTest` / `ActorRuntimeXmlResourceTest`）要用 `actor` 包的包内成员（`parse` / `validateWindowFactor` / `validateMinWindowFactor` / `validateModuleOverridePermit`）→ 要么放宽、要么这两个文件留在 `actor` 包；④ 仍要加 66（测试→对内）+ 108（测试→对外，因不再同包）条 import |

**改动项 4：import 与工程文件（实测数字）**

| 项 | 数量 |
|---|---|
| `internal` 文件 → 引用 `actor` 的 public 类型 | 17 个文件、**71 条**新增 import（`ActorManager` 15、`ActorRuntime` 14、`ActorMailbox` 10、…） |
| `actor` 文件 → 引用 `internal` 类型 | 5 个文件、**7 条**新增 import |
| 测试文件 → 引用 `internal` 类型 | 23 个文件、**66 条**新增 import |
| 测试文件 → 引用 `actor` 的 public 类型（T2 才有） | 24 个文件、**108 条** |
| 跨模块 import（4 个模块 / 12 个文件 / 29 处） | **0**（对外 API 不动） |
| argfile（`javac-misc-args.txt` / `javadoc-misc-args.txt`） | 23 行路径要改（`...\actor\X.java` → `...\actor\internal\X.java`） |
| `package-info.java` | 要写两份（`actor` 与 `actor.internal`），"文件目录"表要按包重排 |

**改动项 5：会被破坏的三条边界（必须让用户知情）**

1. **"业务不能绕过模块契约"**：`ActorManager` 现在包内可见，`ActorRuntimeMonitor` 的类注释写明这是刻意的
   （"不声明 public，避免业务绕过模块契约直接提交"）。变 public 后，业务可以直接
   `ActorManager.INSTANCE.registerModule(...)` / 取 `ActorRuntime` 直接 `submit`，
   **绕过模块额度、actorId 类型校验、key 校验** —— 而这些是编译期拦住的，之后只能靠文档约束。
   **可验证判据**：拆包前写一段"业务误用"代码（直接调 `ActorManager.INSTANCE`）→ 编译失败；
   拆包后同一段代码 → 编译通过（这就是边界破坏的客观证据）。
2. **"不因测试放宽封装"**：T1 会把它推翻（59 个成员变 public）；T2 则引入"测试分两包 + 支撑类跨包"。
3. **"依赖方向单一"**：拆完会形成 `actor ↔ actor.internal` **双向依赖**。
   注意 Java **允许**包级循环（编译不报错，不像 JPMS），所以这条是**设计代价**而不是编译问题 ——
   与 §四 写的"必然形成包级循环"要这样理解，别当成"编不过"。

**验证步骤（拆完必须全做）**

1. `javac @javac-misc-args.txt` / `@javac-misc-test-args.txt` → exit 0；
2. `javadoc @javadoc-misc-args.txt`（含 `-private`）→ **EXIT=0 LINES=0**；
3. `java @junit-misc-actor.txt` → **连跑 2 次** `OK (123 tests)`（单次绿不算，见 §25.10）；
4. 上面那条"业务误用"编译判据（拆前失败 / 拆后通过）—— 用来**量化边界破坏**，不要省；
5. `package-info` 两份、argfile、`copilot-instructions.md` §四（把"不要拆子包"改成"对内/对外二分法的代价清单"）。

**建议（不改代码的结论）**

- 若目标是"业务只看一个包" → **本方案没有收益**：业务现在也只看 `actor` 包（29 处 import 已经在用它）。
- 若目标是"读代码时知道哪些是内部实现" → 已有更便宜的手段：
  `package-info` 的**文件目录**（§25.14 已加）+ 类型命名（`*Port` / `Pending*` / `*Policy` 已自成体系）。
- **"最小子集"也不成立（2026-09-28 实测更正）**：曾以为 `Pending*`（5 个队列元素）是
  "纯内部、无对外引用、无测试直接依赖"的干净子集 —— **实测不成立**：`ActorMailbox` 留在
  `actor` 包，而它 `LinkedBlockingQueue<PendingItem>` 作字段类型、`offer(PendingItem, ...)` /
  `runPending(PendingItem)` 作方法签名、`new PendingTask/PendingMessage/PendingActorAction/
  PendingActorQuery(...)` 构造队列元素、内部类 `PendingPassivation implements PendingItem`。
  所以搬走这 5 个文件**必须把它们全部变成 `public`**（测试侧确实零引用，但那只省了测试那一半）。
  净效果：**5 个内部类型变对外 API，而文件数不变**（只是换了目录）+ 22 条 import
  （`ActorMailbox` 5 条 + 5 个文件 17 条）+ argfile 5 行 + `actor ↔ actor.internal` 双向依赖
  → **负收益**（与"减少暴露"的目标相反）。
  **判据（可复核）**：搬任何"内部"类型之前，先 grep 它在**留在原包**的文件里的出现 ——
  只要出现在字段类型 / 方法签名 / `new` 表达式里，搬走就必须放宽为 `public`。

#### 25.15.1 附：`protected` 能不能替代 `public` 来保住边界（**不能**，2026-09-28 实测）

拆子包时最容易想到的折中是"内部类型搬进子包、成员改 `protected`" ——
听起来既能跨包用、又只对"自己人"开放。**Java 语义直接否定它**，用两个最小实验验证：

实验 1（`exp.p.A` 有 `pub()` / `prot()` / `pkg()` 三种成员）：

| 调用方 | `pub()` | `prot()` | `pkg()` |
|---|---|---|---|
| 同包（`exp.p`） | ✅ | ✅ | ✅ |
| 子包（`exp.p.sub`，非子类） | ✅ | ❌ 编译错误 | ❌ 编译错误 |
| 跨包非子类（`exp.q.B`） | ✅ | ❌ "是 protected 访问控制" | ❌ "不是公开的" |
| 跨包子类（`exp.q.C extends A`） | ✅ | ✅ | ❌ |

三条结论：

1. **`protected` = 同包 + 任何包的子类**。我们的跨包调用是"使用"不是"继承"
   （`ActorMailbox` 用 `PendingItem`、`ActorRuntimeFactory` 用 `ActorRuntimeConfig#profileConfig`）
   → `protected` 一律编译错误。
2. **子包不是同一个包**：把文件挪进 `actor/internal/` 后，原来靠同包可访问的成员**全部失效**
   （实验里 `exp.p.sub` 访问父包包内成员直接报错）。所以"只挪文件、不改包声明"不成立，
   "挪文件 + 保持包内可见"也不成立。
3. **`protected` 比 `package-private` 更宽**（多放行"任何包的子类"）→ 它不是更严格的边界，
   用它等于**扩大**暴露面。

**那"跨包可见、包外不可见"到底怎么做**：Java 里只有 **JPMS**
（`module-info.java` + `exports a.b to a.c;`）能编译期强制做到。本工程 `module-info.java` 数量 = 0，
上 JPMS 要把 4 个模块一起模块化、还要处理依赖 jar 的**自动模块**（自动模块不能参与 `exports ... to`）
—— 为一个目录组织付这个代价不值得。

**根本原因（写在这里，避免下次再讨论一遍）**：本模块的封装完全依赖 `package-private`，
而 `package-private` 的作用域**只能靠同包**。所以 §四 的"在同包内拆"不是习惯，是 Java 语义决定的：
**子包 = 另一个包 = 封装失效**。

**如果只是想让业务"看不到"内部类型**（零代码代价的做法）：
- 保留现状（内部类型集中在本包，`package-info` 写明"哪些是内部实现、不要直接用"）；
- IDE 层面组织：IntelliJ 的**自定义 Scope / 分组**（例如把 `*Port`、`Pending*` 收进一个虚拟组）
  —— 只是项目视图的呈现，不动代码、不动可见性。

#### 25.15.2 方案 3"把核心也搬进 actor.internal"的评估（2026-09-28，**未实施**）

用户的方案：不只搬"队列元素"这类小东西，而是把 `ActorRuntime` / `ActorMailbox` / `ActorManager`
等核心一起搬进 `actor.internal`，目标是"内部类型不再泄漏"。

**必须先纠正一个认知**：**搬进子包 ≠ 不泄漏**。泄漏与否由**可见性**决定，不由包名决定。
只要留在 `actor` 包的对外 API 跨包使用某个内部类型，它就必须 `public`（`protected` 已证伪，见 §25.15.1）。

**收益（实测）**：**19 / 23** 个内部类型可以保持 `package-private` → 真正不泄漏。
注意 `Pending*`（5 个）在这个方案下**不需要** public —— 因为使用它们的 `ActorMailbox` 也搬进了
`actor.internal`（同包）；这正是"只搬 Pending*"做不到的事（§25.15 的负收益）。

**但 4 个仍然泄漏，且包含最该保护的那个**（判据：被 `actor` 包的 public 类型引用）：

| 仍要 `public` 的类型 | 谁引用它（`actor` 包） | 严重性 |
|---|---|---|
| **`ActorManager`** | `ModuleActorEntry`、`StatefulModuleActorEntry`、`ActorRuntimeMonitor` | 🔴 破坏"业务不能绕过模块契约直接提交"（`ActorRuntimeMonitor:9` 写明的设计边界）。业务将能直接 `registerModule` / 取 runtime `submit`，**绕过模块额度、actorId 类型校验** |
| **`TypePermitGate`** | `ActorMailboxConfig`（**public record 的组件类型**）、`ModuleActorEntry` | 🔴 它在 public API 的**签名**里 → 不改 `ActorMailboxConfig` 结构就无法绕开 |
| `ModulePermitReporter` | `ModuleActorEntry` | 🟡 周期上报 |
| `ActorRuntimeDefaults` | `ActorRuntimeConfig` | 🟡 常量表 |

**代价清单（实测数字）**

| 项 | 数量 |
|---|---|
| 类型放宽为 public | 4（上表） |
| main 侧成员放宽 | 9（`ActorManager#registerModule/unregisterModule/modulePermit/modulePermitStats/submitActorAction`、`ActorRuntime#submit/stats`、`ModulePermitGate#maxConcurrentTasks`、`ModulePermitReporter#startIfNeeded`） |
| 反向成员放宽 | 3（`ActorRuntimeConfig#profileConfig` / `#resolveLifecyclePolicy`、`ModuleActorEntry#resolveMailboxConfig`） |
| **测试侧（最大一块）** | T1：放宽 **59 个**内部成员（跨 23 个文件）；T2：测试分两包，但实测 **4 / 25 个测试文件同时需要两边的包内成员**（`ActorLifecyclePolicyTest`、`ActorManagerRoutingTest`、`ActorRuntimeConfigModuleOverrideTest`、`ActorRuntimeWindowSizingTest`）→ 这些文件**无论放哪个包都必须放宽另一边**，最小放宽约 10 个成员 + 测试支撑 `ActorRuntimeTestSupport` 变 public（它被 23 个文件用） |
| import | internal→actor **71 条**、actor→internal **7 条**、测试→internal **66 条**（T2 再 +108 条测试→actor） |
| argfile | 23 行路径改动；`package-info` 写两份 |
| 依赖方向 | 新增 `actor ↔ actor.internal` **双向依赖**（Java 允许包级循环，这是设计代价不是编译问题） |

**要"连 ActorManager 也不泄漏"只有两条路，都更贵**

1. **依赖倒置 + 运行时装配**：`actor` 包只依赖 public 接口（如 `ActorModuleGateway`），实现留在
   `actor.internal` 并通过 `ServiceLoader` / `Class.forName("...actor.internal.ActorManager")` 注册回来
   （字符串不构成编译期依赖）。代价：**框架核心路径引入运行时加载 + 启动顺序 + 丢失编译期检查**
   —— 与本项目"能编译期查的就编译期查、fail-fast"的风格直接冲突。
2. **JPMS**（唯一**编译期强制**的手段 —— 但**不是**"代码零改动"，我 2026-09-28 早先那句话是错的，
   在此更正）：`exports` 的粒度是**包**。所以要挡住内部类型，**必须先把它们拆进另一个包**
   （`actor.internal`，即 §25.15 的**全部代价照付**）；只加 `module-info.java` 而不拆包**无效** ——
   导出 `actor` 包会把内部类型一起导出。拆完之后：`exports com.zyd.game.actor;`
   且**不导出** `actor.internal` → 其它模块**编译期就无法引用**它（即使类型是 `public`）。
   <p>
   <b>这一点的意义</b>：**只有"拆子包 + JPMS"叠加，才能保住上表那 4 个仍然泄漏的类型（含 `ActorManager`）**
   —— 它们可以是 `public`（跨包给 `actor` 包用），但对外部模块不可见。这是唯一真正达成
   "内部类型不泄漏"的组合，代价 = 拆子包的代价 + 下面这些构建/启动代价。
   <p>
   **本工程实测的 JPMS 代价**（2026-09-28）：
   - ✅ **硬门槛过了**：工程内部 **26 个模块、依赖图无循环**（JPMS 禁止模块循环，比包级循环严格）；
   - ❌ **依赖几乎全是"无 `Automatic-Module-Name` 的自动模块"**：抽样 8 个（`log4j-core` / `utils` /
     `上游某模块` / 上游若干构件 / `dbconnector` / `mysql-connector-java` / `log4j-api`），
     只有 `log4j-api` 是显式模块，其余 7 个的模块名**由 jar 文件名推导**（`utils` / `upstream.rmi.dto` /
     `mysql.connector.java` …）→ **改 jar 名就变**。要么给这些库加 `Automatic-Module-Name` 清单属性
     （要动它们的构建），要么在 `module-info.java` 里写死不稳定的名字；
   - ❌ **本工程的手工验证门禁要重写**：现在是 `javac @javac-misc-args.txt` / `java @junit-misc-actor.txt`
     （纯 classpath 形态），模块化后要改成 `--module-path` + `--patch-module` + `--add-modules` /
     `--add-reads`，否则跑不起来 —— 那套门禁是本项目验证的核心，改造成本实打实；
   - ❌ **测试反射**：`ActorRuntimeTestSupport` 大量 `setAccessible(true)` 访问内部 private 成员，
     模块化后要么把测试 `--patch-module` 进同一模块（推荐，手工 argfile 下要多一个参数），
     要么 `--add-opens`；
   - ⚠️ **资源加载**：`actor_runtime.xml` 走 `getResourceAsStream`，模块化后要确认它在模块内的可见性
     （`Module#getResourceAsStream` 对非导出包有额外限制）；
   - ⚠️ **"最小形态"可先验证**：只给 `上游基础框架工程` 加 `module-info.java`、把它与依赖树放 module path，
     使用方（`业务服工程` 等）**可以留在 classpath** —— unnamed module 读不到未导出的包，
     所以"业务看不到 `actor.internal`"这个目标**不需要 26 个模块全部模块化**。
     "整体模块化"是更彻底的版本（26 个模块都写 `exports`/`requires`，模块名稳定、不用猜自动模块名）。
   代价（实测本工程的形态）：
   - 要让 `exports` 真正生效，**上游基础框架工程 必须作为模块被加载**（在 module path 上）；
     如果它以 jar 形式落在使用方的 **classpath** 上，它会被当成**自动模块**，而**自动模块导出所有包**
     → `internal` 照样可见，白做。所以 4 个模块 + 启动器要一起协调（module path / `--add-modules`）。
   - 依赖 jar（log4j2 等）若是**自动模块**，名字由 jar 文件名推导 → `requires` 要写对；
     自动模块不能参与 `exports ... to`。
   - **本工程的验证门禁要重写**：现在全部是 `javac @argfile` / `java @argfile`（classpath 形态），
     模块化后要改成 `--module-path` / `--add-modules` / `--patch-module`，否则跑不起来。

**决策（2026-09-28，用户拍板）：保持现状** —— 不拆子包，封装完整保留在 `package-private`；
"文件多、找不到"由 §25.14 的 `package-info` 文件目录解决。**重新评估的触发条件**：
① 出现"业务真的误用了内部类型"的实际案例（那时说明文档约束不够，需要编译期手段 → 上 JPMS）；
② 或工程决定整体模块化（那时 `exports` 顺带把这件事做掉，边际成本接近零）。

**结论**：方案 3 的收益是"19 个内部类型不泄漏"，但**最该保护的 4 个仍然泄漏**（含 `ActorManager`
这条业务契约边界、以及 `TypePermitGate` 这个在 public 签名里的类型）；
而代价包含"测试侧 59 个成员放宽或 4 个文件的两难"+"71/7/66/108 条 import"+"双向依赖"。
**它花的代价与它保住的边界不成比例**。若目标是"编译期强制不泄漏"，正解是 JPMS（代码零改动，
但构建/启动/门禁要动）；若只是"读代码知道哪些是内部"，正解是 §25.14 的 `package-info` 文件目录。