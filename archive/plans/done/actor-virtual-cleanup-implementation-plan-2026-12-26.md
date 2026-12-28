# `actor-virtual` 精简与修正规划（含 `actor-pool` 同步与 `windowbench` 对账）

> 日期：2026-12-26（实施与验证于 2026-12-25 完成）。
> 状态：**独立规划文档；规划项已全部实施并验证**。
> 源模块：`actor-virtual`（虚拟线程版）；同步模块：`actor-pool`（共享平台线程池版）；调用方核对：`windowbench`。
> 关联文档：`archive/plans/done/actor-virtual-simplification-and-cleanup-plan-2026-12-25.md`（审计与设计记录）、
> `archive/plans/plan-done.md`（已完成清单）、`archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`（现行配置与命名口径）。

## 1. 目标与定位

把 2026-12-10「lane / actorType 重构」之后残留的**文档失真、旧术语、冗余代码与命名歧义**一次性收口，使两份执行载体（
`actor-virtual` 与 `actor-pool`）在现行口径下重新对齐，并让 `windowbench` 的调用与最新公开 record 分量一致。

本文档是**可独立阅读的施工规划**：包含目标、现状基线、任务分解、同步规则、验收口径与回退方式；实施记录见 §7。原文
`actor-virtual-simplification-and-cleanup-plan-2026-12-25.md` 侧重问题发现与设计推导，本文档侧重「要做什么、按什么顺序做、怎样算通过」。

## 2. 边界与不变量

### 2.1 结构性边界

`actor-pool` 是 `actor-virtual` 的 parity 同步副本，由
`actor-pool/src/test/java/com/zyd/game/actor/pool/ActorParityWithVirtualTest.java` 强制对账。归一化规则为：

1. `com.zyd.game.actor.pool.internal` → `com.zyd.game.actor.internal`
2. `com.zyd.game.actor.pool` → `com.zyd.game.actor`
3. `actor-pool/actor_runtime.xml` → `actor/actor_runtime.xml`

允许差异清单（归一化后不必相同，但必须登记理由）：

| 类别                  | 数量 | 文件                                                                                                                                                                                                                                                                                                 |
|-----------------------|------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 主源码                | 9    | `internal/ActorControlPlane.java`、`internal/ActorRuntime.java`、`internal/ActorRuntimeDefaults.java`、`internal/ActorRuntimeFactory.java`、`ActorRuntimeConfig.java`、`ActorRuntimeConfigParser.java`、`internal/ActorMailbox.java`、`internal/ActorRuntimeObservability.java`、`package-info.java` |
| 测试源码              | 5    | `ActorPublicApiSurfaceTest.java`、`ActorRuntimeConfigTestAccess.java`、`internal/ActorRuntimeWindowSizingTest.java`、`internal/ActorThroughputBench.java`、`ActorRuntimeConfigUnknownKeyTest.java`                                                                                                   |
| 文档                  | 1    | `actor-key-rules.md`                                                                                                                                                                                                                                                                                 |
| 仅 `actor-pool` 有    | 2    | `ActorParityWithVirtualTest.java`、`internal/ActorThreadPoolExecutionTest.java`                                                                                                                                                                                                                      |
| 仅 `actor-virtual` 有 | 1    | `actor-stateful-design.md`                                                                                                                                                                                                                                                                           |

其余所有 `.java` 文件在归一化后必须**逐字一致**。因此本规划中任何非差异文件的修改都必须双向同步。

### 2.2 明确不改

- 不增删公开顶层类型：`ActorPublicApiSurfaceTest` 冻结 **31** 个导出 public 顶层类型；导出包 34 个 `.java`，`internal` 28
  个类型（全 `public` 但 JPMS 不导出）。
- 不改配置结构（`<Lane window|windowFactor>` + `<Type cap>`）、线程模型、锁语义。
- 不改 surefire 双 execution 与 `ActorObservation.ENABLED` 的 `static final` 零开销设计。
- 不动 `actor-stateful-design.md`（198KB 历史实测正文），不动 `actor-key-rules.md` 中已标注为「历史描述」的正文段落。
- 不拆 `ActorRuntime` / `ActorMailbox` 类，不拆包。

## 3. 现状核查基线

| 项目                           | 文档原声称                                                                                        | 实测（规划基线）                                                                                                                            |
|--------------------------------|---------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------|
| `actor-virtual` 用例数         | 216（201 + 15）                                                                                   | **217**（`default-test` 202 + `observation-enabled-test` 15），40 个用例类                                                                  |
| `actor-pool` 用例数            | 226（211 + 15）                                                                                   | **227**（`default-test` 212 + `observation-enabled-test` 15），42 个用例类                                                                  |
| 用例清单                       | 29 行 / 153 条                                                                                    | 40 行 / 217 条；另有 4 个非用例源（`ActorEntryTestAccess`、`ActorRuntimeConfigTestAccess`、`Throws`、`internal/ActorRecyclePressureBench`） |
| 主源码 `.java` 数              | 53                                                                                                | **62**（导出包 34 + `internal` 28）                                                                                                         |
| 导出 public 顶层类型           | 29 / `internal` 26 或 27                                                                          | **31** / `internal` **28**                                                                                                                  |
| `ActorRuntimeControl` 公开方法 | 1                                                                                                 | **2**：`shutdownGracefully()`、`requireConfiguredTypesRegistered()`                                                                         |
| `copilot-instructions.md` 节序 | `## 九` 排在 `## 七` 前                                                                           | 调整为 `六 → 七 → 八 → 九`                                                                                                                  |
| `actor-key-rules.md` §0 工具表 | 列 `actor-window-tune.ps1`、`actor_runtime.xml.pristine`、`ActorWindowBench`、`#shutdownModule()` | 工具与方法均已删除，现行方法为 `ActorTypeEntry#shutdownType()`                                                                              |

> 计数口径：以 Maven surefire XML 为准。源码内 `@Test` 静态扫描为 218，差异来自测试支撑类
> `internal/ActorRuntimeTestSupport.java` 上的一个 `@Test` 注解（文件名不匹配 `*Test`，surefire 不收集）。

## 4. 任务分解与验收标准

### T1. 文档计数、节序与笔误修正

| 文件                                    | 任务                                                                                                                                                                                                                                                                                                                                                                                                                                    | 验收标准                                                                         |
|-----------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------|
| `actor-virtual/copilot-instructions.md` | §六 计数 216→217、日期更新；§六·三 补齐 11 个遗漏用例类、修正 5 处条数、修正乱码描述与表尾非用例口径；§六·三 对账说明改为「主 9 + 测 5 + 文档 1 + 独有 2/1」；`## 九` 移至 `## 八` 后；§九·一 属性名笔误改本模块全名 `com.zyd.game.actor.modulePermitReportMillis` 并注明对侧；§三·一 两处 `TypeRegistry.requireConfiguredTypesRegistered` 改为 `ActorRuntimeControl.requireConfiguredTypesRegistered`；§四 公开类型数 29/26/27 → 31/28 | 表内 40 行合计 217；章节顺序 `六 → 七 → 八 → 九`；无 `<Module>` 残留和属性名串台 |
| `actor-pool/copilot-instructions.md`    | §一、§四 用例数 216(201+15)/226(211+15) → 217(202+15)/227(212+15)；公开面 29 → 31；启动校验入口类名修正                                                                                                                                                                                                                                                                                                                                 | 与 surefire XML 及 `ActorPublicApiSurfaceTest` 一致                              |
| 两侧 `package-info.java`                | 文件数 53 → 62（导出包 34 含 31 public 顶层类型 + `internal` 28）；`ActorRuntimeControl` 方法数 1 → 2，列出两个方法                                                                                                                                                                                                                                                                                                                     | `javadoc:jar` 0 warning，文件数/方法数与源码一致                                 |
| 两侧 `actor-key-rules.md`               | §0 删除已删除工具的两行；「内部实现」行改为 JPMS 不导出的 `internal` 包描述；`#shutdownModule()` → `#shutdownType()` 并补 `ActorRuntimeControl.closeScope(...)`；§0 中 `ActorWindowBench sweep（见 §21）` 改为 `windowbench` 实测口径；`actor-pool` 保留其三条独有规则说明                                                                                                                                                              | parity 文档差异集合仍仅为 `actor-key-rules.md` 一项；无已删除工具/方法的现行引用 |

### T2. 生产类注释现行术语修正

仅改**当前类注释**，不动历史设计文档。两侧同步：

- `internal/ActorObservation.java`：`<Module>` → `<Type name="..." cap="..."/>`；明确周期属性全名；「模块许可」→「类型 cap
  许可」；每模块/每类型措辞统一。
- `internal/TypePermitReporter.java`：`<Module>` → `<Type ... cap="..."/>`；模块额度 → 类型 cap；失败日志
  `<ActorTypePermit> type permit report failed`（保留已冻结前缀 `<ActorTypePermit>`）。
- `internal/ActorManager.java`：`<Module>`、`modulePermitOverrides()`、`moduleWindowDivisor` 等旧口径改为
  `configuredTypes()` + cap 预算校验说明；保留既有 `actorType` 方法参数命名。
- `ActorRuntimeConfig.java`、`ActorRuntimeConfigParser.java`：保留 `maxConcurrentTasks` 作为「历史命名坑」的演化记录，并补一句代码字段已收敛为
  `window` / `cap`。
- `TypePermitStats.java`：javadoc 中「模块」口径改为 `actorType` / 类型 cap。

验收标准：生产源码中 `modulePermitOverrides`、`moduleWindowDivisor`、`<Module>`、`shutdownModule` 的出现次数为 0（仅历史注释中允许
`maxConcurrentTasks` 作为旧名说明出现）。

### T3. 代码精简：删除冗余的未匹配 `<Type>` 周期 WARN

**依据**：`GameServerEngine.java` 在启动收尾调用 `ActorRuntimeControl.requireConfiguredTypesRegistered()`，对配置里未登记的
`<Type>` 直接启动失败。`TypePermitReporter` 的 `WARNED_UNMATCHED` + `warnUnmatchedTypesOnce()` +
`auditConfiguredTypesOnce()` 是同一件事的第二套、更晚且更弱的诊断路径，正常运行中永远不会触发。

**任务**：

- 删除 `WARNED_UNMATCHED`、`warnUnmatchedTypesOnce()`、`auditConfiguredTypesOnce()` 以及 `reportOnce()` 中的调用与对应
  javadoc 描述；删除不再使用的 import。
- **保留** `unmatchedConfiguredTypes(Set, Set)` 纯函数及其单测。
- 两侧 `internal/TypePermitReporter.java` 同步。

验收标准：两侧 `TypePermitReporterTest` 全绿（15/15），无 `WARNED_UNMATCHED` / `auditConfiguredTypesOnce` 残留；启动期严格失败测试仍绿。

### T4. 命名收敛：`maxConcurrentTasks` → 按概念拆分

**依据**：2026-12-10 后配置语义已是 `<Lane window|windowFactor>` + `<Type cap>`，而代码里 `maxConcurrentTasks` 同时指
**lane 的并发窗口**与**单个 actorType 的 cap 额度**，同一名字指两个不同概念。

统一命名表（两侧同步）：

| 场景                                                                                                                                                             | 旧名                                                    | 新名                            |
|------------------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------|---------------------------------|
| lane 窗口（`ActorRuntimeSettings`、`ActorRuntime`、测试支撑）                                                                                                    | `maxConcurrentTasks`                                    | `window`                        |
| 类型 cap（`TypePermitGate` 字段/构造器/访问器、`TypePermitStats` 分量、`ActorManager` javadoc 与 `TypeRegistry` / `TypePermitReporter` / `ActorTypeEntry` 调用） | `maxConcurrentTasks`                                    | `cap`                           |
| 反射读窗口的测试辅助（`ActorRuntimeTestSupport`）                                                                                                                | `maxConcurrentTasksOf`（反射字段 `maxConcurrentTasks`） | `windowOf`（反射字段 `window`） |
| 日志/报表文本键                                                                                                                                                  | `cap=` 等                                               | **不变**（保护监控解析）        |

调用方同步：`windowbench` 中 `BenchRunner.java`（2 处）与 `RunOwnEngineBaseline.java`（1 处）的
`TypePermitStats#maxConcurrentTasks()` → `#cap()`；`MetricGlossary.java` 与 `BenchExecutorConfigTest.java`
中的历史/配置字符串保持不动。

验收标准：两侧源码中除 `ActorRuntimeConfig.java`、`ActorRuntimeConfigParser.java` 的历史说明外，无 `maxConcurrentTasks`
标识符；`windowbench` 编译与测试通过；无公开顶层类型增删。

### T5. Parity 同步与全量验收

同步规则：

1. 非差异文件：从 `actor-virtual` 按归一化规则改写包名与配置路径后同步到 `actor-pool`，并校验
   `normalize(pool) == normalize(virtual)`。
2. 允许差异文件：按模块语义逐项应用同类改动，不直接覆盖（尤其 `ActorRuntime.java`、`ActorRuntimeConfig.java`、
   `ActorRuntimeConfigParser.java`、`package-info.java`、`actor-key-rules.md`、两个 `copilot-instructions.md`）。
3. `actor-pool` 独有测试 `internal/ActorRuntimeWindowSizingTest.java` 同步 `windowOf` 更名。

验收命令（全部须全绿）：

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
cd G:\game-platform
mvn -B -o -pl actor-virtual,actor-pool,windowbench -am test
mvn -B -o -pl actor-virtual,actor-pool javadoc:jar
```

通过判据：

- `actor-virtual`：202 + 15 = **217** 条，0 失败 / 0 错误；
- `actor-pool`：212 + 15 = **227** 条，0 失败 / 0 错误，其中 `ActorParityWithVirtualTest` **5/5**；
- `engine-api` / `engine` / `windowbench` 全 reactor BUILD SUCCESS（含调用方核对）；
- `javadoc:jar` 两侧 0 warning；
- `ActorParityWithVirtualTest` 的实际差异集合与 §2.1 登记一致（9 / 5 / 1 / 2 / 1）。

## 5. 风险与回退

| 风险                                                     | 缓解                                                                                                                            |
|----------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------|
| `TypePermitStats` 是导出 record，改分量名为公开 API 变动 | 同步 `windowbench` 调用方；跑 `-pl windowbench -am test` 验证；保留 `summary()` 中 `cap=` 文本键不变                            |
| 只允许差异文件同步漏项，触发 parity 失败                 | 先按 `normalize()` 脚本做全树差异扫描，确认未登记差异为空，再跑 `ActorParityWithVirtualTest`                                    |
| 删除周期 WARN 后担心未匹配 `<Type>` 无人提示             | 启动期 `ActorRuntimeControl.requireConfiguredTypesRegistered()` 仍直接失败，且 `unmatchedConfiguredTypes(...)` 纯函数与测试保留 |
| 注释改写破坏 javadoc 链接                                | `mvn -B -o -pl actor-virtual,actor-pool javadoc:jar` 0 warning 作为硬门槛                                                       |

回退方式：本轮改动均为本地未提交修改，按模块 `git diff` 回滚即可；若只回退其中一侧会立刻被 `ActorParityWithVirtualTest`
拦下，因此回退必须成对进行。

## 6. 后续可选项（本轮不做）

- `ActorRuntime` / `ActorMailbox` 的类大小与拆包评估：先量后改，维持当前「不拆」结论。
- `ActorRuntimeTestSupport` 上遗留的 1 个 `@Test` 注解（surefire 不收集）是否迁出测试支撑类：属于测试结构整理，本轮不动。
- `windowbench` 文档（README / `MetricGlossary`）中的 `maxConcurrentTasks` 历史口径：属于压测工程历史术语，本轮仅改实际调用处。

## 7. 实施记录（2026-12-25 完成，2026-12-26 成文）

- T1–T5 全部完成；两侧文档计数、节序、属性名与类名笔误已修正；`TypePermitReporter` 冗余周期 WARN 已删除；`maxConcurrentTasks`
  已按 `window` / `cap` 完整收敛。
- 验证结果：`actor-virtual` **217**、`actor-pool` **227**（parity 5/5）、
  `mvn -B -o -pl actor-virtual,actor-pool,windowbench -am test` 5 模块 BUILD SUCCESS、
  `mvn -B -o -pl actor-virtual,actor-pool javadoc:jar` 0 warning。
- 最终工作树以 `git status --short` 核对：仅涉及 `actor-virtual`、`actor-pool`、`windowbench` 与 `docs/plans/`
  下的对应文件，parity 差异集合未扩大。
