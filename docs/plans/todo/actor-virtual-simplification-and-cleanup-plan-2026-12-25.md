# `actor-virtual` 精简与修正设计（含 `actor-pool` 对账）

> 日期：2026-12-25。
> 状态：**设计与实施记录；已实施并验证**。
> 目标模块：`actor-virtual`（源）；同步模块：`actor-pool`（副本，由 `ActorParityWithVirtualTest` 强制对账）。
> 适用口径：`actor-virtual/copilot-instructions.md` 顶部 2026-12-10 变更说明、`actor-key-rules.md` 顶部说明、`docs/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`。

## 1. 背景与边界

`actor-virtual` 是虚拟线程版 Actor 运行时的**源模块**，`actor-pool` 是共享平台线程池版的同步副本。两边的归一化逐字比对由 `actor-pool/src/test/java/com/zyd/game/actor/pool/ActorParityWithVirtualTest.java` 守卫：

- 主源码允许差异 **9 项**（控制面/执行载体与包信息），测试源码差异 **5 项**，文档差异 **1 项**（`actor-key-rules.md`），另有 `actor-pool` 独有 **2** 个文件、`actor-virtual` 独有 **1** 个文件（`actor-stateful-design.md`）；其余文件要求归一化后字节一致。
- 因此，**任何对非差异文件的修改都必须同步到 `actor-pool`**，否则 parity 守卫失败。

本次改造只做**精简与修正**，不做行为/性能/公开 API 变更：

- 不增删公开顶层类型（`ActorPublicApiSurfaceTest` 冻结 29 个导出 public 顶层类型）；
- 不改配置结构、线程模型、锁语义、surefire 双 execution 与系统属性契约；
- 不改 `actor-stateful-design.md`（198KB 历史实测正文，仅保留在 `actor-virtual`）；
- 保留所有不被当前代码引用的历史设计段落（如 `actor-key-rules.md` 正文与 `actor-stateful-design.md`），仅在**现行口径章节 / 当前类注释**内修正；历史段落靠顶部变更说明标注为历史描述。

## 2. 现状核查基线

| 项目 | 文档原声称 | 实测 |
|---|---|---|
| 用例总数 | 216（`default-test` 201 + `observation-enabled-test` 15） | **217**（`default-test` 202 + `observation-enabled-test` 15） |
| 用例清单 | 29 行 / 153 条 | **40 个用例类 / 217 条**（与 surefire XML 一致；另 1 个 `@Test` 标注落在测试支撑类 `ActorRuntimeTestSupport`，surefire 不收集） |
| 主源码文件数（`package-info.java`） | 53 个 `.java` | **62 个 `.java`**（导出包 34 个文件含 29 个 public 顶层类型；`internal` 28 个类型，全 public 但不导出） |
| `ActorRuntimeControl` 公开方法 | 1 个 | **2 个**：`shutdownGracefully()`、`requireConfiguredTypesRegistered()` |
| `copilot-instructions.md` 节序 | `## 九` 出现在 `## 七` 前 | 调整为 `六 → 七 → 八 → 九` |
| `actor-key-rules.md` §0 工具表 | 列 `actor-window-tune.ps1`、`actor_runtime.xml.pristine`、`ActorWindowBench`、`#shutdownModule()` | 这些工具/方法均已删除，现为 `ActorTypeEntry#shutdownType()` |

> 用例计数口径：以 Maven surefire XML 为准（217 = 202 + 15，40 个用例类）。源码内 `@Test` 静态扫描为 218，差异来自测试支撑类 `internal/ActorRuntimeTestSupport.java` 上的一个 `@Test` 注解（文件名不匹配 `*Test`，surefire 不收集），故清单按 40 个用例类逐条登记，合计 217 条。

## 3. 待精简/修正项清单

### 3.1 `copilot-instructions.md`

1. **§六 标题与计数**：`216 条 = 201 + 15` → `217 条 = 202 + 15`，核对日期更新为 2026-12-25。
2. **§六·三 用例清单**：补齐遗漏的 11 个用例类，并修正有误条目，使表内 40 行合计 **217** 条：
   - 补齐 11 个遗漏类：`ActorKeyTest`(9)、`ActorPermitExpansionPolicyTest`(5)、`ActorRuntimeConfigUnknownKeyTest`(12)、`ActorSubmitRetryTest`(5)、`internal/ActorMailboxFullWarnRateTest`(5)、`internal/ActorScopeAndCapTest`(10)、`internal/ActorSubjectOnlineTransitionTest`(1)、`internal/ActorTypePermitWaitQueueTest`(2)、`internal/ActorTypeRegistryConcurrencyTest`(2)、`internal/ActorWindowExpansionTest`(3)、`internal/SubmitRetryLoopTest`(5)。
   - 修正 5 处条数：`internal/ActorLifecyclePolicyTest` 10→9、`internal/ActorPassivationSemanticsTest` 3→4、`internal/ActorRuntimeMaintenanceTest` 8→9、`internal/ActorRuntimeShutdownTest` 4→5、`internal/ActorShutdownPassivationTest` 2→5。逐条以 surefire XML 为准，表内 40 行合计 **217** 条。
   - 修正乱码行 `ActorPublicApiSurfaceTest` 的中文描述（原文件该行是 GBK/UTF-8 混合导致的乱码文本）。
   - 修正表尾口径：原写「另有 `internal/ActorRecyclePressureBench`（不是用例）」，实际测试源集里另有 4 个非用例工具/支撑文件（`ActorEntryTestAccess`、`ActorRuntimeConfigTestAccess`、`Throws`、`internal/ActorRecyclePressureBench`）。
3. **§六·三 对账说明**：当前写「主源码 9 项 + 测试源码 3 项 + 2 个 pool 独有文件」为旧数，更新为实测的「主源码 9 项 + 测试源码 5 项 + 文档 1 项 + 两边各 2 / 1 个独有文件」。
4. **§九 节序**：把 `## 九、两条"读数会骗人"的地方` 移到 `## 八、javadoc…` 之后，保证 `六 → 七 → 八 → 九`。
5. **§九·一 属性名笔误**：「`modulePermitReportMillis` 同理，只有 `com.zyd.game.actor.pool.modulePermitReportMillis` 一个名字」中 `com.zyd.game.actor.pool.*` 是 `actor-pool` 的名字，本模块实际是 `com.zyd.game.actor.modulePermitReportMillis`。改为本模块名并注明对侧。
6. **§三·一 类名笔误**：两处 `TypeRegistry.requireConfiguredTypesRegistered` 应为 `ActorRuntimeControl.requireConfiguredTypesRegistered`（实现在 `TypeRegistry`，对外入口在 `ActorRuntimeControl`）。

### 3.2 `actor-key-rules.md`（§0 现行口径表）

1. 删除「工具脚本」行（`actor-window-tune.ps1` + `actor_runtime.xml.pristine`，均已删除）。
2. 删除「容量测试工程」行（`ActorWindowBench` 及 `ActorBench*`，均已删除）。
3. 「业务动作」行 `#shutdownModule()` → `#shutdownType()`，并补充 `#closeScope(...)`（`ActorRuntimeControl.closeScope`）作为批量关闭入口；说明 JPMS 下 `internal` 里的类虽是 `public`，但**不导出**，业务不可引用。
4. 「内部实现」行：`ActorControlPlane` 只属于 `actor-pool`，本模块无此类；改为 `internal` 包描述（28 个 `public` 类型，JPMS 不导出，`ActorManager` 包内可见）。
5. §0 中「窗口该配多大要实测：用 `ActorWindowBench sweep`（见 §21）」——§21 与工具已删除，改为指向 `windowbench` 实测口径（不引用已删除工具）。

### 3.3 `package-info.java`

1. 文件数「53 个 `.java`」→「62 个 `.java`」（导出包 34 个文件 / 29 个 public 顶层类型 + `internal` 28 个类型），与 `ActorPublicApiSurfaceTest` 冻结的 29 个 public 顶层类型对齐。
2. `ActorRuntimeControl` 方法数「1 个」→「2 个」，列出 `shutdownGracefully()` 与 `requireConfiguredTypesRegistered()`。

### 3.4 当前生产类注释中的旧术语（只改现行类注释，不动历史设计文档）

| 文件 | 旧术语 | 改为 |
|---|---|---|
| `internal/ActorObservation.java` | `<Module>`、`com.zyd.game.actor.modulePermitReportMillis` 的描述中把周期属性写成 `modulePermitReportMillis=0` | `<Type name="..." cap="..."/>`、明确周期属性全名 `com.zyd.game.actor.modulePermitReportMillis`；「模块许可」→「类型 cap 许可」 |
| `internal/TypePermitReporter.java` | `<Module>`、模块额度措辞、`<ActorTypePermit> module permit report failed` | `<Type ... cap="..."/>`、类型 cap 措辞；保留日志前缀 `<ActorTypePermit>`（已冻结）并把失败日志措辞改为 `type permit report failed` |
| `internal/ActorManager.java` | `<Module>`、`modulePermitOverrides()`、`moduleWindowDivisor`、`module` 形参/日志、历史收敛说明 | `<Type ... cap="..."/>`、`configuredTypes()`、`cap` 预算校验说明、保留已有 `actorType` 命名；不触碰方法签名（`discardTypeMailboxes(String module, ...)` 是 internal 包 API，但参数名可保持或统一为 `actorType`） |
| `ActorRuntimeConfig.java` | 「`maxConcurrentTasks`，这是最大的命名坑」 | 「`window` / `windowFactor`（旧名 `maxConcurrentTasks` 已删除）」 |
| `internal/ActorRuntime.java` | 「并发窗口 `maxConcurrentTasks`」 | 「并发窗口 `window` / `windowFactor`（字段仍叫 `maxConcurrentTasks` 属内部实现）」 |
| `internal/ActorRuntimeSettings.java` | `@param maxConcurrentTasks` | 兼容字段名说明即可，避免误导为配置键 |

### 3.5 代码精简：`TypePermitReporter` 冗余的未匹配 `<Type>` 周期 WARN

**事实**：`GameServerEngine.java:238` 在启动收尾已调用 `ActorRuntimeControl.requireConfiguredTypesRegistered()`，对配置里未登记的 `<Type>` **直接启动失败**。而 `TypePermitReporter` 仍在每次上报里调 `warnUnmatchedTypesOnce()` → `auditConfiguredTypesOnce()`，维护一个 `WARNED_UNMATCHED` 静态 Set，对同样的未匹配名字仅补一条 WARN。

**结论**：这是同一件事的第二套（且更晚、更弱）的诊断路径，属于可精简的死逻辑：

- 删除 `WARNED_UNMATCHED`、`warnUnmatchedTypesOnce()`、`auditConfiguredTypesOnce()` 及 `reportOnce()` 中的调用；
- **保留** `unmatchedConfiguredTypes(Set, Set)` 纯函数及其单测 `TypePermitReporterTest#unmatchedConfiguredTypesAreDetected`（它是可测核心，且 `TypeRegistry.requireConfiguredTypesRegistered` 有独立启动失败测试）；
- 删除 `reportOnce()` 的 javadoc 中「并对配了但没登记的 `<Type>` 各告警一次」一句；
- 同步到 `actor-pool` 同名类。

> 这一项**不改变**外部行为：启动期严格失败仍由 `ActorRuntimeControl` 保证，周期 WARN 在正常运行中永远不会触发（能跑到上报阶段的进程已通过启动校验）。

## 4. 实施顺序与验收

1. 写本设计文档并登记到 `docs/plans/plan-todo.md`。
2. 修 `actor-virtual`：§3.1–§3.5 全部项（先文档，再注释，最后 `TypePermitReporter` 精简）。
3. 逐项同步到 `actor-pool`（除 `actor-stateful-design.md` 与 parity 允许差异清单内的文件按规则处理）：
   - `copilot-instructions.md`：由 `actor-pool` 自己的版本按相同口径修正（不直接拷贝，因两者内容不同）；
   - `actor-key-rules.md`、`package-info.java`、`ActorObservation.java`、`TypePermitReporter.java`、`ActorManager.java`、`ActorRuntimeConfig.java`、`ActorRuntime.java`、`ActorRuntimeSettings.java`：按 parity 规则同步（允许差异的 `package-info.java`、`ActorRuntimeConfig.java`、`ActorRuntime.java` 按模块语义改写对应段落；其余归一化一致）。
4. 验收命令（均须全绿）：
   - `cd actor-virtual && mvn -B -o test`（217 条：202 + 15）
   - `cd actor-pool && mvn -B -o test`（含 `ActorParityWithVirtualTest`）
   - `mvn -B -o javadoc:jar`（0 warning，验证注释修复不引入 javadoc 问题）
   - 对账 `ActorParityWithVirtualTest` 的差异集合与实测一致。

## 5. 明确不做

- 不调整 `ActorRuntime` / `ActorMailbox` 的类大小或拆包（见 `copilot-instructions.md` §四·五、§四·八：先量后改，维持不拆）；
- 不改 surefire 双 execution 与 `ActorObservation.ENABLED` 的 `static final` 零开销设计；
- 不重命名 `TypePermitGate#maxConcurrentTasks()` 等已冻结的 internal 方法签名（避免触及 5 个 parity 允许差异文件之外的连锁改动）；
- 不清理 `actor-stateful-design.md` 的历史正文（它是演化记录，顶部已标注现行口径）。
