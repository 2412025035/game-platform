# Actor 规划收尾与 Lane/Type 配置迁移实施计划

> **执行状态（2026-12-13 14:00）**：本计划的代码、配置迁移、模块验收与性能/内存留底均已完成。
> 最终 `mvn -B -pl actor-virtual,actor-pool,engine,windowbench clean install` 成功：
> virtual 216 / pool 226 / engine 384 / windowbench 323+10，含两个 surefire execution、parity、
> 公开 API、未知键与 javadoc；engine-demo 17 条单独复跑通过。
> **唯一未勾选项是原规划 §6 的全聚合零失败**：14:20 的 `mvn -B test` 已越过 misc 邮件编译错误，
> server-rpc 251 条全绿，但 mainserver 1136 条中 `ShardRoutingExplicitnessTest` 失败 1 条
> （并行邮件广播 `MailBroadcastConfig` 未显式传路由），reactor 随后停止。
> mainserver 1097 条全绿是更早邮件 WIP 合入前的结果；此前双 JVM 超时已留档为独立风险。
> 实测数字、吞吐/内存结论与例外边界见 `docs/actor-improvement-and-config-simplification-plan-2026-12-04.md`
> 末尾「最终验收补记」及 `platform-results/2026-12-13_actor-plan-acceptance/README.md`。

## 1. 目标与结论

收尾 `docs/actor-improvement-and-config-simplification-plan-2026-12-04.md`，但**不机械执行原文**：

- Phase 1 的 5 项并发/状态修复、Phase 3 的等待队列与只读窗口探测、Phase 4.1/4.2/4.3 均已有落地记录和现行代码，不重写。
- Phase 2 的旧配置形态已被 `docs/actor-lane-and-scope-refactor-2026-12-09.md` 取代。**不恢复** `<Global>` / `<Sworn>` / `<Module>`、`Common.moduleMaxConcurrentTasks`、逐类型预算或旧的空配置语义。
- 本轮真正剩余的是：旧配置模型的内部残留、`<Type cap>` 未实际装配、启动期未匹配类型校验未接入，以及 `windowbench` 和部分文档仍按旧模型工作。
- 原 Phase 2 的「空 `<ActorRuntimeConfig/>` 合法」不再执行。现行规则是：每个已登记 lane 必须有一条 `<Lane>`，且 `window` / `windowFactor` 恰好写一个；自定义 lane 仍须代码登记与配置声明成对出现。

完成标准：两个 actor 模块及 parity/public API/javadoc 验收通过；`<Type cap>` 从 XML 到实际 `TypePermitGate` 生效；未匹配 `<Type>` 在启动收尾时失败；`windowbench` 生成当前 schema 的临时配置并能完成一次子进程压测；相关文档不再指导使用旧键。

## 2. 仓库调研结论

### 2.1 已完成且应保留

- `ActorMailbox` 的 passivation 状态清理、关闭竞态与 `volatile retired`，`ActorMailboxInventory` 的未保存状态检查，`TypeRegistry` 登记锁和按登记 lane 保存 cap 的逻辑均已存在。
- `TypePermitGate` 已有锁内二次检查的等待队列，`canSelfContinueNow` 已改为只读可用许可与等待者检查。
- `ActorRuntimeMailboxRecycler` 的扫描计数和 `cancel()`、虚拟线程命名、上下文类加载器兜底、`ArrayDeque` 邮箱队列均已存在。
- 现行 XML 白名单已经是：
  - `Common`: `readyQueueCapacity`；`actor-pool` 另含 `sharedWorkerPoolSize` / `sharedWorkerQueueCapacity`。
  - `Lane`: `name` / `window` / `windowFactor` / `maxMessagesPerSchedule` / `mailboxCapacity` / `lifecycle`。
  - `Type`: `name` / `cap`。
- `engine`、`actor-virtual`、`actor-pool` 的随包 XML 已是 `<Lane>` / `<Type>` 形态。

### 2.2 仍需处理的功能缺口

1. **配置模型保留已删除的旧旋钮。**  
   `ActorRuntimeConfig.LaneConfig` 仍保存 `minWindowFactor`、`mailboxRecyclerCheckMs`、8 个回收触发参数及对应 getter；`SharedConfig` 仍保存对应默认值。解析器只填固定值，形成“配置面已删、内部模型仍背一份”的死状态。

2. **窗口推导仍有隐藏的 32 倍 IO 下界。**  
   `ActorRuntimeFactory.effectiveMinWindowFactor()` 默认返回 1，但 3 参 `resolveMaxConcurrentTasks(...)` 仍使用 `MIN_AUTO_WINDOW_FACTOR=32`；4 参方法、旧告警和窗口测试也仍按旧下界书写。公开文档已写“核数 × 倍数”，代码与测试口径不一致。

3. **`<Type cap>` 只被解析，没有在入口登记时生效。**  
   `ActorTypeEntry` 仅在构造器 `cap > 0` 时调用 `typePermit(...)`，没有读取 `ActorRuntimeConfig.typeCap(actorType)`。因此“代码不传 cap、XML 写 cap”不会创建许可，`typePermitSource("config(<Type>)")` 与实际运行可能不一致。

4. **未匹配 `<Type>` 的严格校验没有接入生产启动链。**  
   `TypeRegistry.requireConfiguredTypesRegistered(...)` 已存在且有单测，但 `ActorManager` 的对应方法没有被 `GameServerEngine` 调用；引擎仍调用旧的 `auditConfiguredModules()`，其行为是周期/告警式检查。配置笔误仍可能只留下 WARN。

5. **`windowbench` 的临时 XML 仍是旧格式。**  
   `BenchExecutor.configXml(...)` 仍生成 `Common.moduleMaxConcurrentTasks`、`<Module maxConcurrentTasks>`、`<Global>/<Sworn>`，当前解析器会直接拒绝。`BenchExecutorConfigTest` 仍断言这些旧节点存在，无法证明生成配置可启动。

6. **压测 lane 已发生语义漂移。**  
   `BenchDriverEntry` 固定使用 `BEST_EFFORT`，但 `BenchRunner` 的采样和 runtime 快照仍取 `plan.profile()`（默认 `NORMAL`）。内置负载可能在一个 lane 执行，却报告另一个 lane 的窗口和邮箱数据。

7. **建议器仍输出无法粘贴的旧片段。**  
   `ModuleAdvisor.xmlSnippet()` 仍输出 `<Module ... maxConcurrentTasks>`；`SingleRunMain` 仍提示 `MIN_AUTO_WINDOW_FACTOR=32` 和旧 `maxConcurrentTasks` 修法；观测 javadoc、`SessionRequestLane`、`CrossActorDispatcher`、`GameServerEngine` 中仍有旧配置说明。

### 2.3 工作树约束

当前工作树有大量与本任务并行的未提交修改、重命名和新文件。实施时只做本计划列出的定点修改，不 reset、不 clean、不覆盖他人文件，不创建提交。若遇到同一文件已有并行改动，先读取最新内容再定点合并。

## 3. 涉及文件与模块

### 3.1 `actor-virtual` 与 `actor-pool`（同批同步）

- `ActorRuntimeConfig.java`：收敛 `LaneConfig`、删除旧回收/下界字段与默认常量；明确 `<Type cap>` 的读取和来源。
- `ActorRuntimeConfigParser.java`：同步构造参数与注释，保持未知键 fail-fast。
- `internal/ActorRuntimeDefaults.java`：接收回收扫描周期和触发策略的内建常量；删除无用的 `MODULE_PERMIT_RETRY_PARK_MS` 与旧窗口下界。
- `internal/ActorRuntimeFactory.java`：简化窗口公式，改用内建回收策略。
- `internal/ActorRecycleTriggerPreset.java`：移入 `internal` 包并更新 import。
- `internal/ActorRecycleTriggerPolicy.java`、`TypeRegistry.java`、`ActorManager.java`、`ActorTypeEntry.java`：cap 装配、来源与严格启动校验。
- `ActorRuntimeControl.java`、`ActorRuntimeMonitor.java`、`TypePermitStats.java`、`TypePermitReporter.java`：把旧 module/profile 配置说明改为 actorType/lane；保留确有持久化或日志解析兼容要求的事件名/列名。
- `package-info.java`、两模块各自的 `ActorPublicApiSurfaceTest.java`、`ActorRuntimeWindowSizingTest.java`、`ActorRuntimeConfigTest.java`、`ActorRuntimeConfigUnknownKeyTest.java`、`ActorScopeAndCapTest.java`、`TypePermitReporterTest.java` 等相关测试。
- `actor-pool` 的 `ActorRuntimeConfig` / `ActorRuntimeFactory` / `ActorRuntimeDefaults` 属 parity 已登记差异文件，必须定点合并，禁止整份覆盖。

### 3.2 `engine`

- `GameServerEngine.java`：启动收尾调用严格的 `<Type>` 已登记校验，更新旧审计文案；启动失败仍走现有回滚与状态处理。
- `SessionRequestLane.java` 及相关测试注释。
- `ActorTypeConfigAuditWiringTest.java`：按最终启动校验路径更新断言。
- `ActorRuntimeBudgetTest.java`：核对简化后的窗口公式与 lane cap 预算。

### 3.3 `windowbench`

- `BenchExecutor.java`：生成现行 `<Common>/<Lane>/<Type>`；目标 lane 使用精确 `window`，其余已登记 lane 生成合法窗口来源。
- `BenchDriverEntry.java`：使用 `plan.profile()` 对应的 lane，不再固定 `BEST_EFFORT`。
- `BenchRunner.java`：统一执行、采样和快照 lane；必要时核对实际 cap 与请求 cap，避免代码 cap 优先时产出错误扫描结论。
- `BenchPlan.java`、`PlanFactory.java`、`BenchResult.java`、`ModuleAdvisor.java`、`ModuleTargets.java`、`Options.java`、`cli/SingleRunMain.java`、`cli/FleetMain.java`、`MetricGlossary.java`：更新旧窗口/额度语义、输出片段和提示。
- `BenchExecutorConfigTest.java`、`ModuleAdvisorTest.java`、`BenchResultTest.java` 及受影响的计划/场景测试。
- **保留** `advise --targets` 自己的 `<Modules>/<Module>` 清单格式和现有 CLI 参数名 `--profile` / `--modulePermit` / `--targetModule`，它们是压测工具输入格式，不是 `actor_runtime.xml` schema；只更新其含义说明，避免无谓破坏现有脚本。

### 3.4 文档

- `docs/user-guide.md`：补 cap 优先级、未匹配 `<Type>` 启动失败、无隐藏 32 倍下界。
- `actor-virtual/copilot-instructions.md`、`actor-pool/copilot-instructions.md`：公开类型数量、窗口公式、测试清单、parity 当前差异。
- 两份 `actor-key-rules.md`（pool 为定点同步）：配置 cap 生效路径、代码 cap 优先、等待队列现状。
- `docs/actor-improvement-and-config-simplification-plan-2026-12-04.md` 与 `docs/plan-status.md`：只在验证完成后回写真实收尾状态；历史附录不伪装成当时已执行。
- `docs/actor-lane-and-scope-refactor-tasks-2026-12-09.md`：仅更新与本批直接相关的实现偏差/验证证据；不把受阻于其他 WIP 的 T20 标记为全部完成。

## 4. 依赖有序的实施步骤

### 步骤 1：建立可复现的局部基线

1. 使用当前可用的 JDK 25 与 Maven；不照抄旧文档中已不存在的 `C:\Users\dell\.jdks\...` 或 `G:\...` 路径。
2. 先运行两个 actor 模块的定向测试与 parity，确认当前工作树起点。若已有与本任务无关的红测，记录类名和失败信息，后续单独区分。
3. 改动 `actor-virtual` 后需要被下游使用时执行 `install`，避免 `engine` / `windowbench` 引用本地仓旧 jar。

### 步骤 2：清理 LaneConfig 与窗口推导

1. `LaneConfig` 只保留显式窗口、窗口倍数、时间片、邮箱容量、生命周期五项配置数据。建议将前两个访问器命名为 `explicitWindow()` / `windowFactor()`，消除 `maxConcurrentTasks` 在“lane 窗口”和“类型 cap”之间的歧义；`ActorRuntimeSettings` 中表示实际 runtime 窗口的字段可保留原名。
2. 删除 `minWindowFactor`、8 个回收参数及 getter，删除 `SharedConfig` 中对应默认常量。
3. 窗口公式统一为：显式 `window > 0` 时逐字使用；否则 `max(1, cores) × max(1, windowFactor)`。删除隐藏 IO 下界、4 参重载和“下界覆盖倍数”告警。
4. `actor-pool` 在公式结果后继续执行 `min(requested, sharedWorkerPoolSize)`，保留封顶 WARN。
5. 更新窗口测试：`windowFactor=1/2` 不得再被抬到 32；非法/缺失倍数按 1 防御；显式窗口与池封顶行为不变。生产 `NORMAL windowFactor=32` 的实际值不变。

### 步骤 3：把回收内建策略收回框架常量

1. 在 `ActorRuntimeDefaults` 显式定义 30 秒扫描周期与统一触发策略。按原规划采用 `HYBRID_ALL`：数量阈值 10000、最小增长 500、冷却 180 秒；压力阈值 90% / 80%、冷却 10 秒。
2. 保留 `ActorRuntimeSettings` 和 `ActorRecycleTriggerPolicy` 的全部内部测试入口，现有回收通道/状态测试继续直接构造不同策略，不通过 XML 打开这些参数。
3. 将 `ActorRecycleTriggerPreset` 移入 `internal`，更新所有 main/test import、`package-info` 链接和公开 API 冻结清单（30 → 29）。它不再是导出包 API。
4. 保留“可回收邮箱数为 0 时扫描与压力探测短路”的现有实现和测试。若启用 `HYBRID_ALL` 后出现与空转/按需启动有关的回归，只回退默认策略选择并记录原因，不恢复 XML 配置面。

### 步骤 4：让 `<Type cap>` 真正生效并严格校验

1. `ActorTypeEntry` 登记类型后按以下优先级取得 cap：
   - 构造器显式 `cap > 0`：使用代码值，并标记来源 `code(<constructor>)`；
   - 否则若 `ActorRuntimeConfig.typeCap(actorType)` 有值：使用 XML cap，来源 `config(<Type>)`；
   - 否则不创建 gate，共享 lane，来源 `lane`。
2. 代码 cap 与 XML cap 同时存在且不同，保留代码优先级并打 WARN，避免“配置改了没生效”无痕迹。
3. `TypeRegistry.RegisteredCap` 保存实际来源，`ActorManager.typePermitStats()` 直接读取该来源，不再仅凭 XML 是否存在来推断。重复登记同一类型时沿用已有 gate 和首次来源。
4. 在 `ActorRuntimeControl` / `ActorManager` 增加严格的 `requireConfiguredTypesRegistered()` 门面，委托现有 `TypeRegistry` 校验。`GameServerEngine` 在命令链完成、扩展入口登记结束后调用；未匹配类型必须使本次启动失败并走现有回滚，不得只 WARN。
5. 保留周期上报中的差集诊断，但文案改为 `<Type>`；旧 `auditConfiguredModules()` 若已无调用方则删除，不保留废弃别名。
6. 新增/更新用例：XML cap 创建实际 gate；无代码 cap、无 XML cap 仍零配置共享；代码 cap 优先；预算仍按 lane 内显式 cap 求和；未匹配类型报错。对“配置 cap 未应用”和“未匹配校验未接入”分别做一次注入红/恢复绿。

### 步骤 5：修复 `windowbench` 配置生成与采样

1. `configXml(BenchPlan)` 按 `ActorLane.registered()` 生成完整配置：
   - `Common` 只写 `readyQueueCapacity`；
   - 目标 lane 写 `window=<plan.window>`、既有时间片/邮箱/生命周期属性；
   - 其他 lane 写当前实际窗口或合法 `windowFactor`，确保每个 lane 都有且只有一个窗口来源；
   - `modulePermit > 0` 时才为 `effectiveTargetModule()` 输出 `<Type name="..." cap="...">`；`0` 表示不生成 Type、共享 lane；
   - 不再给驱动类型预留/强扣 1 个旧 module permit，目标 cap 可以等于完整窗口。
2. `BenchDriverEntry` 的 lane 改为 `plan.profile()`；`BenchRunner` 的 `Sampler`、runtime stats 均使用同一个 lane。保留真实业务适配器与 `--profile` 不一致时的 `profileMismatchSuspected` 警告。
3. 对显式代码 cap 的业务类型，基准不能靠 XML 覆盖。子进程在运行后核对目标类型的实际 `TypePermitStats.maxConcurrentTasks()` 与本次请求值；不一致时明确失败并提示移除代码 cap 或改测对应固定值，避免输出看似正常的假扫描曲线。
4. 更新 `BenchExecutorConfigTest`：断言不存在旧节点/旧键、三个内置 lane 均合法、无界时无 `<Type>`、有界时 cap 正确且不超过目标窗口；并增加一次真实子进程 smoke，而不是只做字符串断言。
5. `ModuleAdvisor.xmlSnippet()` 改为逐类型输出 `<Type name="..." cap="..."/>`；报告说明“贴入这些行的类型才参与 cap 预算，未列出的类型共享 lane 且不参与求和”。保留 `advise --targets` 的输入 schema。
6. 删除 `SingleRunMain` / `FleetMain` / `MetricGlossary` 中 32 倍下界、`GLOBAL/SWORN`、`Common.moduleMaxConcurrentTasks`、`override(<Module>)` 等现行错误提示。结果 TSV 的历史 `profile` 列名可以保留，但中文/英文释义改为 lane，并注明旧值映射。

### 步骤 6：清理注释与文档漂移

1. 全仓排除 `target/`、`.git/` 和明确标注“历史/已取代”的文档，搜索：
   `ActorRuntimeProfile`、`<Global>`、`<Sworn>`、`<Module maxConcurrentTasks`、`Common.moduleMaxConcurrentTasks`、`minWindowFactor`、`recycleTrigger=`、`MIN_AUTO_WINDOW_FACTOR`、`override(<Module>)`、`default(Common)`。
2. 源码注释按现行模型修正；基准输入清单 `<Module>` 与数据库历史列名不在误删范围内。
3. 更新公开 API 数量、窗口公式、测试数量和 parity 登记；若移动 `ActorRecycleTriggerPreset` 后 parity 清单无新增分叉，不修改差异表。
4. 最后再回写原规划和 `plan-status.md`：区分“当时已完成”“被新设计取代”“本次收尾补齐”，不要把 2026-12-04 的旧验收数字改写成当前数字。

## 5. 依赖与注意事项

- `actor-virtual` 与 `actor-pool` 无相互 Maven 依赖，但源码同步测试是硬约束；任何一边的 main/test 改动都要同步并跑 parity。
- 两个 surefire execution 必须分别在独立 JVM 中运行，不能合并后断言 `ActorObservation.ENABLED`。
- 模块内禁止 `synchronized`；新增互斥继续使用 `ReentrantLock` / CAS。Java 注释不用 Markdown，中文注释和字符串不用 ASCII 双引号，JUnit 保持 4.12。
- 不用 PowerShell `Get-Content` + `Set-Content` 回写 UTF-8 源码；使用定点编辑。
- `<Type>` 的代码优先规则与“新增类型零配置”不冲突：不传 cap 且无配置时仍共享 lane；只有代码或 XML 明确给 cap 才创建 gate。
- 旧 XML 键继续 fail-fast，不为旧基准生成器或旧配置增加兼容解析。
- 日志事件名、GM 查询参数和数据库中的 `Module` / `Profile` 列若属于既有事实记录协议，可保留名称，但注释必须说明它们现在分别承载 actorType/lane；本轮不做数据库迁移。

## 6. 验证计划

1. **actor 两模块全量与 javadoc**

   ```powershell
   mvn -B -pl actor-virtual,actor-pool clean install
   ```

   确认 `default-test`、`observation-enabled-test`、`ActorParityWithVirtualTest`、`ActorPublicApiSurfaceTest`、配置未知键测试均执行且通过；日志中确有 `javadoc:jar`，无指向已移动/删除类型的 broken link。需要离线时在依赖已缓存的前提下加 `-o`。

2. **engine 定向验收**

   ```powershell
   mvn -B -pl engine test -Dtest=ActorRuntimeBudgetTest,ActorTypeConfigAuditWiringTest
   mvn -B -pl engine test
   ```

   验证预算、启动接线和引擎全量回归。

3. **windowbench 验收**

   ```powershell
   mvn -B -pl windowbench clean test
   ```

   特别运行 `BenchExecutorConfigTest`、`ModuleAdvisorTest`、`BenchResultTest`，并执行一次小规模真实 `single`/`sweep` 子进程 smoke：临时 XML 被解析、目标 lane 有邮箱与 running 数据、有界/无界两种配置均能完成。

4. **下游编译与测试**

   对 `engine-api`、`engine-demo`、`crossserver`、`mainserver`、`ops-toolkit` 至少执行 `test-compile`；若工作树 WIP 已具备条件，再跑相关模块测试和一次全聚合 `mvn -B test`。若失败来自未完成的并行改动，保留证据并明确标注“本批相关模块绿、全聚合被无关 WIP 阻塞”，不得声称全量验收完成。

5. **敏感性验证**

   对每个新增守卫执行“去掉修复 → 用例红 → 恢复 → 用例绿”，恢复后确认 Maven 重新编译了相关源文件。至少覆盖：XML cap 装配、未匹配 Type 启动校验、`windowFactor=1` 不被 32 下界抬起、windowbench 旧节点不再出现。

## 7. 风险与处理

- **并行 WIP 导致下游编译失败**：不回滚他人改动；先用 actor 两模块、engine 定向测试和 windowbench 证明本批，再记录全聚合的具体阻塞文件。
- **回收默认策略变化带来时序回归**：空转短路保持不变；优先依据失败用例判断是否为真实行为变化，必要时保留原 `HYBRID_INTERVAL_AND_COUNT` 的实际默认并只做常量整理，不通过调大等待超时掩盖问题。
- **代码 cap 与配置 cap 双来源混淆**：代码优先、启动 WARN、观测记录实际来源；windowbench 对不一致直接失败。
- **清理公开类型影响外部仓库**：移动 `ActorRecycleTriggerPreset` 是原规划已批准的 API 收窄；本仓库全量搜索确认无外部业务引用，仍通过全聚合编译检查遗漏。
- **大范围改名扩大冲突**：本轮只改必要的配置访问器和 windowbench 内部/文案，不批量重命名 benchmark 的输入 XML、CLI 参数、历史结果列或数据库字段。
