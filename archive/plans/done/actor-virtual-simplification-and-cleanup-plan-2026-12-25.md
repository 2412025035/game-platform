# `actor-virtual` 精简与修正设计（含 `actor-pool` 对账）

> 日期：2026-12-25。
> 状态：**设计与实施记录；已实施并验证**。
> 目标模块：`actor-virtual`（源）；同步模块：`actor-pool`（副本，由 `ActorParityWithVirtualTest` 强制对账）。
> 配套交付：`archive/plans/done/actor-virtual-cleanup-implementation-plan-2026-12-26.md`
> （把本轮已实施改造整理成独立的规划文档，含目标、范围、改动清单、对账与验收口径）。
> 适用口径：`actor-virtual/copilot-instructions.md` 顶部 2026-12-10 变更说明、`actor-key-rules.md` 顶部说明、
> `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`。

## 1. 背景与边界

`actor-virtual` 是虚拟线程版 Actor 运行时的**源模块**，`actor-pool` 是共享平台线程池版的同步副本。两边的归一化逐字比对由
`actor-pool/src/test/java/com/zyd/game/actor/pool/ActorParityWithVirtualTest.java` 守卫：

- 主源码允许差异 **9 项**（控制面/执行载体与包信息），测试源码差异 **5 项**，文档差异 **1 项**（`actor-key-rules.md`），另有
  `actor-pool` 独有 **2** 个文件、`actor-virtual` 独有 **1** 个文件（`actor-stateful-design.md`）；其余文件要求归一化后字节一致。
- 因此，**任何对非差异文件的修改都必须同步到 `actor-pool`**，否则 parity 守卫失败。

本次改造只做**精简与修正**，不做行为/性能/公开 API 变更：

- 不增删公开顶层类型（`ActorPublicApiSurfaceTest` 冻结 **31** 个导出 public 顶层类型）；
- 不改配置结构、线程模型、锁语义、surefire 双 execution 与系统属性契约；
- 不改 `actor-stateful-design.md`（198KB 历史实测正文，仅保留在 `actor-virtual`）；
- 保留所有不被当前代码引用的历史设计段落（如 `actor-key-rules.md` 正文与 `actor-stateful-design.md`），仅在**现行口径章节 /
  当前类注释**内修正；历史段落靠顶部变更说明标注为历史描述。

## 2. 现状核查基线

| 项目                                                  | 文档原声称                                                                                        | 实测                                                                                                                            |
|-------------------------------------------------------|---------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------|
| 用例总数                                              | 216（`default-test` 201 + `observation-enabled-test` 15）                                         | **217**（`default-test` 202 + `observation-enabled-test` 15）                                                                   |
| 用例清单                                              | 29 行 / 153 条                                                                                    | **40 个用例类 / 217 条**（与 surefire XML 一致；另 1 个 `@Test` 标注落在测试支撑类 `ActorRuntimeTestSupport`，surefire 不收集） |
| 主源码文件数（`package-info.java`）                   | 53 个 `.java`                                                                                     | **62 个 `.java`**（导出包 34 个文件含 31 个 public 顶层类型；`internal` 28 个类型，全 public 但不导出）                         |
| 导出 public 顶层类型（`copilot-instructions.md` §四） | 29 个 / `internal` 26 或 27 个                                                                    | **31 个**导出 public 顶层类型（与 `ActorPublicApiSurfaceTest` 一致）；**28 个** `internal` 顶层类型                             |
| `ActorRuntimeControl` 公开方法                        | 1 个                                                                                              | **2 个**：`shutdownGracefully()`、`requireConfiguredTypesRegistered()`                                                          |
| `copilot-instructions.md` 节序                        | `## 九` 出现在 `## 七` 前                                                                         | 调整为 `六 → 七 → 八 → 九`                                                                                                      |
| `actor-key-rules.md` §0 工具表                        | 列 `actor-window-tune.ps1`、`actor_runtime.xml.pristine`、`ActorWindowBench`、`#shutdownModule()` | 这些工具/方法均已删除，现为 `ActorTypeEntry#shutdownType()`                                                                     |

> 用例计数口径：以 Maven surefire XML 为准（217 = 202 + 15，40 个用例类）。源码内 `@Test` 静态扫描为 218，差异来自测试支撑类
> `internal/ActorRuntimeTestSupport.java` 上的一个 `@Test` 注解（文件名不匹配 `*Test`，surefire 不收集），故清单按 40
> 个用例类逐条登记，合计 217 条。

## 3. 待精简/修正项清单

### 3.1 `copilot-instructions.md`

1. **§六 标题与计数**：`216 条 = 201 + 15` → `217 条 = 202 + 15`，核对日期更新为 2026-12-25。
2. **§六·三 用例清单**：补齐遗漏的 11 个用例类，并修正有误条目，使表内 40 行合计 **217** 条：
    - 补齐 11 个遗漏类：`ActorKeyTest`(9)、`ActorPermitExpansionPolicyTest`(5)、`ActorRuntimeConfigUnknownKeyTest`(12)、
      `ActorSubmitRetryTest`(5)、`internal/ActorMailboxFullWarnRateTest`(5)、`internal/ActorScopeAndCapTest`(10)、
      `internal/ActorSubjectOnlineTransitionTest`(1)、`internal/ActorTypePermitWaitQueueTest`(2)、
      `internal/ActorTypeRegistryConcurrencyTest`(2)、`internal/ActorWindowExpansionTest`(3)、
      `internal/SubmitRetryLoopTest`(5)。
    - 修正 5 处条数：`internal/ActorLifecyclePolicyTest` 10→9、`internal/ActorPassivationSemanticsTest` 3→4、
      `internal/ActorRuntimeMaintenanceTest` 8→9、`internal/ActorRuntimeShutdownTest` 4→5、
      `internal/ActorShutdownPassivationTest` 2→5。逐条以 surefire XML 为准，表内 40 行合计 **217** 条。
    - 修正乱码行 `ActorPublicApiSurfaceTest` 的中文描述（原文件该行是 GBK/UTF-8 混合导致的乱码文本）。
    - 修正表尾口径：原写「另有 `internal/ActorRecyclePressureBench`（不是用例）」，实际测试源集里另有 4 个非用例工具/支撑文件（
      `ActorEntryTestAccess`、`ActorRuntimeConfigTestAccess`、`Throws`、`internal/ActorRecyclePressureBench`）。
3. **§六·三 对账说明**：当前写「主源码 9 项 + 测试源码 3 项 + 2 个 pool 独有文件」为旧数，更新为实测的「主源码 9 项 + 测试源码
   5 项 + 文档 1 项 + 两边各 2 / 1 个独有文件」。
4. **§九 节序**：把 `## 九、两条"读数会骗人"的地方` 移到 `## 八、javadoc…` 之后，保证 `六 → 七 → 八 → 九`。
5. **§九·一 属性名笔误**：「`modulePermitReportMillis` 同理，只有 `com.zyd.game.actor.pool.modulePermitReportMillis` 一个名字」中
   `com.zyd.game.actor.pool.*` 是 `actor-pool` 的名字，本模块实际是 `com.zyd.game.actor.modulePermitReportMillis`
   。改为本模块名并注明对侧。
6. **§三·一 类名笔误**：两处 `TypeRegistry.requireConfiguredTypesRegistered` 应为
   `ActorRuntimeControl.requireConfiguredTypesRegistered`（实现在 `TypeRegistry`，对外入口在 `ActorRuntimeControl`）。

### 3.2 `actor-key-rules.md`（§0 现行口径表）

1. 删除「工具脚本」行（`actor-window-tune.ps1` + `actor_runtime.xml.pristine`，均已删除）。
2. 删除「容量测试工程」行（`ActorWindowBench` 及 `ActorBench*`，均已删除）。
3. 「业务动作」行 `#shutdownModule()` → `#shutdownType()`，并补充 `#closeScope(...)`（`ActorRuntimeControl.closeScope`
   ）作为批量关闭入口；说明 JPMS 下 `internal` 里的类虽是 `public`，但**不导出**，业务不可引用。
4. 「内部实现」行：`ActorControlPlane` 只属于 `actor-pool`，本模块无此类；改为 `internal` 包描述（28 个 `public` 类型，JPMS
   不导出，`ActorManager` 包内可见）。
5. §0 中「窗口该配多大要实测：用 `ActorWindowBench sweep`（见 §21）」——§21 与工具已删除，改为指向 `windowbench`
   实测口径（不引用已删除工具）。

### 3.3 `package-info.java`

1. 文件数「53 个 `.java`」→「62 个 `.java`」（导出包 34 个文件 / **31** 个 public 顶层类型 + `internal` 28 个类型），与
   `ActorPublicApiSurfaceTest` 冻结的 31 个 public 顶层类型对齐。
2. `ActorRuntimeControl` 方法数「1 个」→「2 个」，列出 `shutdownGracefully()` 与 `requireConfiguredTypesRegistered()`。
3. `copilot-instructions.md` §四 与 `actor-pool/copilot-instructions.md` §四 中的「29 / 26 / 27」同步更正为 **31 / 28**（含
   `internal` 类型数）。
4. `actor-pool/copilot-instructions.md` §一、§四 用例数 `216 (201+15)` / `226 (211+15)` → **217 (202+15)** / **227 (
   212+15)**。

### 3.4 当前生产类注释中的旧术语（只改现行类注释，不动历史设计文档）

| 文件                                 | 旧术语                                                                                                        | 改为                                                                                                                                                                                                             |
|--------------------------------------|---------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `internal/ActorObservation.java`     | `<Module>`、`com.zyd.game.actor.modulePermitReportMillis` 的描述中把周期属性写成 `modulePermitReportMillis=0` | `<Type name="..." cap="..."/>`、明确周期属性全名 `com.zyd.game.actor.modulePermitReportMillis`；「模块许可」→「类型 cap 许可」                                                                                   |
| `internal/TypePermitReporter.java`   | `<Module>`、模块额度措辞、`<ActorTypePermit> module permit report failed`                                     | `<Type ... cap="..."/>`、类型 cap 措辞；保留日志前缀 `<ActorTypePermit>`（已冻结）并把失败日志措辞改为 `type permit report failed`                                                                               |
| `internal/ActorManager.java`         | `<Module>`、`modulePermitOverrides()`、`moduleWindowDivisor`、`module` 形参/日志、历史收敛说明                | `<Type ... cap="..."/>`、`configuredTypes()`、`cap` 预算校验说明、保留已有 `actorType` 命名；不触碰方法签名（`discardTypeMailboxes(String module, ...)` 是 internal 包 API，但参数名可保持或统一为 `actorType`） |
| `ActorRuntimeConfig.java`            | 「`maxConcurrentTasks`，这是最大的命名坑」                                                                    | 保留旧名作为历史命名坑说明，并补一句代码字段已收敛为 `window` / `cap`                                                                                                                                            |
| `internal/ActorRuntime.java`         | 「并发窗口 `maxConcurrentTasks`」                                                                             | 「并发窗口 `window`」（字段/访问器同步收敛）                                                                                                                                                                     |
| `internal/ActorRuntimeSettings.java` | `@param maxConcurrentTasks`                                                                                   | `@param window`（record 分量同步收敛）                                                                                                                                                                           |

### 3.5 代码精简：`TypePermitReporter` 冗余的未匹配 `<Type>` 周期 WARN

**事实**：`GameServerEngine.java:238` 在启动收尾已调用 `ActorRuntimeControl.requireConfiguredTypesRegistered()`，对配置里未登记的
`<Type>` **直接启动失败**。而 `TypePermitReporter` 仍在每次上报里调 `warnUnmatchedTypesOnce()` →
`auditConfiguredTypesOnce()`，维护一个 `WARNED_UNMATCHED` 静态 Set，对同样的未匹配名字仅补一条 WARN。

**结论**：这是同一件事的第二套（且更晚、更弱）的诊断路径，属于可精简的死逻辑：

- 删除 `WARNED_UNMATCHED`、`warnUnmatchedTypesOnce()`、`auditConfiguredTypesOnce()` 及 `reportOnce()` 中的调用；
- **保留** `unmatchedConfiguredTypes(Set, Set)` 纯函数及其单测
  `TypePermitReporterTest#unmatchedConfiguredTypesAreDetected`（它是可测核心，且
  `TypeRegistry.requireConfiguredTypesRegistered` 有独立启动失败测试）；
- 删除 `reportOnce()` 的 javadoc 中「并对配了但没登记的 `<Type>` 各告警一次」一句；
- 同步到 `actor-pool` 同名类。

> 这一项**不改变**外部行为：启动期严格失败仍由 `ActorRuntimeControl` 保证，周期 WARN 在正常运行中永远不会触发（能跑到上报阶段的进程已通过启动校验）。

### 3.6 命名评估：`maxConcurrentTasks` → `cap`（结论：**改，按统一口径做完整重命名**）

用户 2026-12-25 指出「如果命名改动有价值，也是可以做的」。评估结论是**有价值且可做**，理由：

- 配置语义 2026-12-10 已迁到 `<Lane window|windowFactor>` + `<Type cap>`，`maxConcurrentTasks` 是已删除的旧 XML
  属性名；现在代码里它同时承担两种不同概念：**lane 的并发窗口**（`ActorRuntimeSettings` / `ActorRuntime`）与**单个
  `actorType` 的 cap 额度**（`TypePermitGate` / `TypePermitStats`）。同一名字指两个概念，是文档中明确记载的「最大的命名坑」。
- 影响面可控：本模块 16 个 `.java`、62 处；对侧 14 个 `.java`、60 处；仓内其他模块无直接调用该标识符（仅 `windowbench` 3 处
  `.maxConcurrentTasks()` 调用需同步，另文档中的历史口径不动）。
- 不触及公开 exporting 边界（`ActorPublicApiSurfaceTest` 冻结的是顶层类型集合，不是 record 分量名），但 `TypePermitStats`
  是导出 record，改分量名**属于公开 API 变动**，因此同步改 `windowbench` 调用方，并保留日志键 `cap=`（已经是 `cap`）。

统一命名方案（两个概念分别命名，不再共用旧名）：

| 场景                                                                                                                                                  | 旧名                   | 新名                                  |
|-------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------|---------------------------------------|
| lane 窗口（`ActorRuntimeSettings`、`ActorRuntime`、测试支撑）                                                                                         | `maxConcurrentTasks`   | `window`                              |
| 类型 cap（`TypePermitGate` 字段/访问器/构造参数、`TypePermitStats` 分量、`ActorManager` javadoc 与 `TypeRegistry` / `TypePermitReporter` 对其的调用） | `maxConcurrentTasks`   | `cap`                                 |
| 测试辅助方法 `ActorRuntimeTestSupport.maxConcurrentTasksOf`（反射读 `ActorRuntime` 私有字段）                                                         | `maxConcurrentTasksOf` | `windowOf`；反射字段名同步改 `window` |
| 日志/报表文本键                                                                                                                                       | `cap=` 等              | **不变**（避免破坏已有监控解析）      |

执行时两边逐文件同步重命名，再跑 `windowbench` 编译/测试确认调用方无残留。

## 4. 实施顺序与验收

1. 写本设计文档并登记到 `docs/plans/plan-active.md`。
2. 修 `actor-virtual`：§3.1–§3.6 全部项（先文档，再注释，最后 `TypePermitReporter` 精简与命名收敛）。
3. 逐项同步到 `actor-pool`（除 `actor-stateful-design.md` 与 parity 允许差异清单内的文件按规则处理）：
    - `copilot-instructions.md`：由 `actor-pool` 自己的版本按相同口径修正（不直接拷贝，因两者内容不同）；
    - `actor-key-rules.md`、`package-info.java`、`ActorObservation.java`、`TypePermitReporter.java`、`ActorManager.java`、
      `ActorRuntimeConfig.java`、`ActorRuntime.java`、`ActorRuntimeSettings.java`、`TypePermitGate.java`、
      `TypePermitStats.java`、`TypeRegistry.java` 及测试源文件：按 parity 规则同步（允许差异的 `package-info.java`、
      `ActorRuntimeConfig.java`、`ActorRuntime.java` 按模块语义改写对应段落；其余归一化一致）。
    - `windowbench` 中 3 处 `TypePermitStats#maxConcurrentTasks()` 调用同步改 `#cap()`。
4. 验收命令（均须全绿）：
    - `cd actor-virtual && mvn -B -o test`（217 条：202 + 15）
    - `cd actor-pool && mvn -B -o test`（227 条：212 + 15，含 `ActorParityWithVirtualTest`）
    - `cd windowbench && mvn -B -o test`（同步 `TypePermitStats#cap()` 后确认调用方）
    - `mvn -B -o javadoc:jar`（0 warning，验证注释修复不引入 javadoc 问题）
    - 对账 `ActorParityWithVirtualTest` 的差异集合与实测一致。

### 4·一、实际执行记录（2026-12-25）

- §3.1–§3.6 全部落地：`copilot-instructions.md` 节序调整为 `六 → 七 → 八 → 九`、计数 217 条 / 40 个用例类、导出 public 顶层类型
  31 个 / `internal` 28 个；`actor-key-rules.md` §0 移除已删除工具并修正 `#shutdownType()`；`package-info.java` 文件数 62
  与 `ActorRuntimeControl` 两方法准确列出。
- `TypePermitReporter` 删除 `WARNED_UNMATCHED` / `warnUnmatchedTypesOnce()` / `auditConfiguredTypesOnce()` 与
  `reportOnce()` 中的调用；保留 `unmatchedConfiguredTypes(...)` 纯函数及其测试。
- `maxConcurrentTasks` 按 §3.6 拆分：lane 窗口侧 → `window`（含 `ActorRuntimeTestSupport.windowOf`），类型 cap 侧 → `cap`（含
  `TypePermitStats` 分量与 `TypePermitGate#cap()`），历史注释与配置白名单注释中保留旧名作为演化记录。
- 两个模块与 `windowbench` 同步完成，parity 差异集合仍严格等于守卫登记的 9 / 5 / 1 / 2 / 1 项。
- 验证全绿：`actor-virtual` 202 + 15 = **217**；`actor-pool` 212 + 15 = **227**（`ActorParityWithVirtualTest` 5/5）；
  `mvn -B -o -pl actor-virtual,actor-pool,windowbench -am test` 全 reactor 5 模块 BUILD SUCCESS；
  `mvn -B -o -pl actor-virtual,actor-pool javadoc:jar` 0 warning。

## 5. 明确不做

- 不调整 `ActorRuntime` / `ActorMailbox` 的类大小或拆包（见 `copilot-instructions.md` §四·五、§四·八：先量后改，维持不拆）；
- 不改 surefire 双 execution 与 `ActorObservation.ENABLED` 的 `static final` 零开销设计；
- 不重命名本轮已收敛的 `window` / `cap` 之外的其他 internal 方法签名（避免超出 §3.6 的连锁改动）；
- 不清理 `actor-stateful-design.md` 的历史正文（它是演化记录，顶部已标注现行口径）。
