# Actor 框架改造任务编排（2026-12-09）

> **这份文档是什么**：可执行的任务清单。回答「按什么顺序做、每步改哪些文件、怎么验收」。
> **设计理由不在这里**，全部在 **`archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`**（下称「设计文档」）。
> 两份文档的分工：设计文档解释「为什么」，本文档只写「做什么」。
>
> **状态（2026-12-12 回写）**：T01–T21 已基本落地 —— 代码在 commit `21ca6d0`（actor 术语
> module→type、引入 lane/scope）与 `0b8931a`（ZoneResource→ZoneUnit + ZoneScopeHandle）。
> 实测数字、缺口与偏差见 `platform-results/2026-12-12_actor-lane-baseline/baseline-and-acceptance.md`；
> 实现与本文档不一致的地方列在该文件第 4、6 节（`ActorLane` 已演进为可 `define` 的 final class 等）。
> **逐条完成状态见 §1 总览表的「状态」列**（2026-12-12 逐项核对后填写）；正文仍是「按什么顺序做、
> 每步改哪些文件」的编排，正文里不再重复标记。

---

## 0. 怎么用这份文档

### 0.1 与设计文档的对应关系

| 任务阶段 | 设计文档章节 |
|---|---|
| Phase 0 重命名 | §10 |
| Phase 1 `ActorLane` | §4.1.1、§4.3 |
| Phase 2 `ActorType` | §4.1.2、§4.1.3、§4.1.4、§4.1.5 |
| Phase 3 permit 上移 | §4.4、§9.2 |
| Phase 4 `ActorScope` | §4.5 |
| Phase 5 业务迁移 | §5、§9.1、§9.5 |
| Phase 6 观测与文档 | §4.6、§4.7 |
| Phase 7 验收 | §7 |

### 0.2 执行前硬约束（每个任务都适用）

1. **环境**（每次新开 PowerShell）：
   ```powershell
   $env:JAVA_HOME = 'C:\Users\dell\.jdks\ms-25.0.4.1'
   $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
   ```
2. **`actor-virtual` 与 `actor-pool` 必须同批同步**：`ActorParityWithVirtualTest` 会拦住单边改动。差异表内文件（`ActorRuntimeConfig` / `ActorRuntimeConfigParser` / `ModuleActorEntry` / `package-info` / `internal/ActorRuntime` / `ActorRuntimeFactory` / `ActorRuntimeDefaults` / `ActorMailbox` / `ActorControlPlane` / `ActorRuntimeObservability`）必须**定点合并**，不许整份覆盖。
3. **不保留兼容层**：不写 `@Deprecated` 别名，不保留旧 XML 节点解析。
4. **中间态不发布**：T03–T04 必须同一提交；T05–T10 同一提交；T11–T14 同一提交。允许中间态编译不过，但每个 Phase 结束必须可编译、可运行。
5. **每步编译一次**：判据是退出码 0，不是「看着没报错」。改完 `actor-virtual` 必须 `install`（否则下游跑旧 jar）。
6. **禁止脚本批量改源码**：改名用 IDE Rename Refactoring；`ZoneResource → ZoneUnit` 见 T02。
7. **测试基线**：`actor-virtual` 两个 surefire execution 相加；`mainserver` 当前 957/0/27。

### 0.3 任务依赖图

```
T01 基线
 └─ T02 ZoneResource→ZoneUnit（独立，可与后续并行，但建议先做）
     └─ T03 ActorLane（main）
         └─ T04 配置 <Lane>/<Type>
             └─ T05 入口类改名
                 └─ T06 ActorKey 字段改名
                     └─ T07 internal 改名
                         └─ T08 构造器改 cap
                             └─ T09 预算校验
                                 └─ T10 扩容改 window
                                     └─ T11 ActorScope + Index
                                         └─ T12 scopeOf 钩子
                                             └─ T13 closeScope/openScope
                                                 └─ T14 防复活
                                                     └─ T15 6 个入口迁移
                                                         └─ T16 ZoneScopeHandle
                                                             └─ T17 排空接 closeScope
                                                                 └─ T18 观测
                                                                     └─ T19 文档
                                                                         └─ T20 全量验收
                                                                             └─ T21 敏感性验证
```

**可并行**：T02 与 T03 之后的代码改动无交集（T02 只改 `zone` 包，T03+ 改 `actor` 包）；但 T15 依赖 T02 的 `ZoneUnit` 命名。

---

## 1. 任务总览

| ID | 阶段 | 任务 | 依赖 | 主要模块 | 规模 | 状态（2026-12-12） |
|---|---|---|---|---|---|---|
| T01 | P0 | 基线快照 | — | 全部 | 只读 | **补记**：改造前原始值未留档 |
| T02 | P0 | `ZoneResource` → `ZoneUnit` | T01 | mainserver/misc/server-rpc/ops | 70+ 文件 / 564 处 | 已完成 |
| T03 | P1 | 新增 `ActorLane`，删 `ActorRuntimeProfile` | T01 | actor × 2 | 30 文件 / 模块 | 已完成 |
| T04 | P1 | 配置改 `<Lane>` / `<Type>` | T03 | actor × 2 + engine | 3 XML + 2 解析器 | 已完成（4 份 main/resources XML） |
| T05 | P2 | `ModuleActorEntry` → `ActorTypeEntry` | T04 | actor × 2 + 6 入口 | 30 文件 / 模块 | 已完成 |
| T06 | P2 | `ActorKey` 字段改名 | T05 | actor × 2 + 业务 | 20 文件 / 模块 | 已完成 |
| T07 | P2 | internal 改名（Registry/Gate/Reporter/Stats） | T06 | actor × 2 | 12 文件 / 模块 | 已完成（测试类与生产 API 均已改名，见验收文件 §6.3） |
| T08 | P3 | 构造器改 `cap`，删 `MODULE_PERMIT_FROM_CONFIG` | T07 | actor × 2 + 6 入口 | 30 文件 / 模块 | 已完成 |
| T09 | P3 | 预算校验改 `Σ(cap) <= window` | T08 | actor × 2 | 3 文件 / 模块 | 已完成 |
| T10 | P3 | 扩容改 lane window + `windowMax` | T09 | actor × 2 | 5 文件 / 模块 | 已完成 |
| T11 | P4 | 新增 `ActorScope` + `ActorScopeIndex` | T10 | actor × 2 | 2 新文件 / 模块 | 已完成 |
| T12 | P4 | `scopeOf` 钩子 + `TypeBinding.scopeResolver` | T11 | actor × 2 | 4 文件 / 模块 | 已完成 |
| T13 | P4 | `closeScope` / `openScope` | T12 | actor × 2 | 5 文件 / 模块 | 已完成（补 `closeScopeReportsTimeout`） |
| T14 | P4 | 防复活（closing 拒绝创建） | T13 | actor × 2 | 2 文件 / 模块 | 已完成 |
| T15 | P5 | 6 个入口迁移 + `scopeOf` 实现 | T14 + T02 | mainserver/engine/crossserver/windowbench/engine-demo | 8 文件 | 已完成 |
| T16 | P5 | `ZoneScopeHandle` 托管 `ZoneResource` | T15 | mainserver | 5 文件 | 已完成 |
| T17 | P5 | 排空接 `closeScope` | T16 | mainserver/ops | 3 文件 | 已完成（补交接顺序断言） |
| T18 | P6 | 观测（lane window + cap + scope） | T17 | actor × 2 + mainserver | 5 文件 | 已完成 |
| T19 | P6 | 文档同步 | T18 | docs | 7 文件 | 已完成 |
| T20 | P7 | 全量验收 | T19 | 全部 | 只读 | 已完成（全模块 0 失败 + 8 份 javadoc） |
| T21 | P7 | 敏感性验证（12 条） | T20 | actor × 2 | 只读+注入 | 已完成（12 条注入留档） |

**状态口径**：`已完成` = 代码/配置落地且本轮实测核对通过；`补记` = 当时没留档、事后补的数字（不等于
改造前原始基线）；`部分` = 已达成的部分有实测证据、剩余部分受阻于外部因素。逐条证据与实测数字见
`platform-results/2026-12-12_actor-lane-baseline/baseline-and-acceptance.md`。

**规模说明**：actor 模块的「30 文件/模块」含 main + 测试；「20 文件/模块」同理。两个模块必须同批。

---

## 2. Phase 0：基线与重命名

### T01 基线快照

> **状态：补记**（2026-12-12）。改造<b>前</b>的原始基线当时没留档；`platform-results/2026-12-12_actor-lane-baseline/`
> 记录的是改造<b>后</b>的数字，只能作后续对比用，不要再把它当本任务的原始基线。

| 项 | 内容 |
|---|---|
| 目标 | 记录改造前数字，后续每阶段对比 |
| 依赖 | — |
| 涉及文件 | 无（只读） |
| 规模 | 约 15 分钟 |

**步骤**：

```powershell
Set-Location G:\c5001D_JDK21\game-platform
mvn -B -pl actor-virtual,actor-pool test
mvn -B -pl mainserver test
mvn -B -pl ops-toolkit test
```

**记录到** `platform-results/<日期>-actor-lane-baseline/`：

| 模块 | 用例数 | 失败 | 跳过 |
|---|---|---|---|
| actor-virtual | （两个 execution 相加） | | |
| actor-pool | | | |
| mainserver | 957（预期） | 0 | 27 |
| ops-toolkit | 87（预期） | 0 | |

**验收**：三份 `target/surefire-reports/` 的数字已抄进结果文件。

---

### T02 `ZoneResource` → `ZoneUnit`

| 项 | 内容 |
|---|---|
| 目标 | 类名统一到 `unit`，与 `UnitPlacement` / `unitId` / `game_unit_lease` 一致 |
| 依赖 | T01 |
| 涉及文件 | 70+ Java + 文档（清单见设计文档 §10.2） |
| 规模 | 564 处标识符 |

**改动顺序**（每步编译一次）：

| 步 | 动作 | 文件 |
|---|---|---|
| 1 | `ZoneResourceDefinition` → `ZoneUnitDefinition` | `misc/src/main/java/com/zyd/game/misc/zone/ZoneResourceDefinition.java` |
| 2 | `ZoneResourceConfig` → `ZoneUnitConfig` | `mainserver/.../zone/config/ZoneResourceConfig.java` |
| 3 | `ZoneResource` → `ZoneUnit` | `mainserver/.../zone/ZoneResource.java` |
| 4 | `getZoneResourceId()` → `getZoneUnitId()` | 19 文件 |
| 5 | `ZoneResourceId` → `ZoneUnitId`（参数/局部变量） | 25 文件 |
| 6 | `zoneResource` → `zoneUnit`（字段/变量） | 6 文件 |
| 7 | DB 定义与 SQL（`db/schema/05`、`06`、`92`，`db/test-fixtures/95`、`97`）+ Java 里的 SQL 字符串与 JDBC 列标签 + 文档（`docs` 55 处、`db` 19 处） | 见 §10.2 |

**不改**（写进代码注释，避免后人误改）：

- `resourceDb` / `ResourceDbInitializer` / 库名 `resource`
- `misc.zone.ZoneDefinition`
- `ZoneResourcePropKey`（常量**值**是持久化 key，改类名无收益）
- `GlobalZoneResource` 等已删除的旧类型（只在 javadoc 的 `{@code}` 里被提到）

**2026-12-10 修订**：本节原先写「DB 表 `ZoneResource`、列 `ZoneResourceId` / `NodeId` 不改（外部契约）」。
用户推翻该条 —— 那三张表由 `game-platform/db/schema/05`、`06` **自己建**，不存在改别人仓库的问题；
而保留「Java 叫 `ZoneUnit`、DB 叫 `ZoneResource`」的代价是每读一行代码都要靠记忆对齐两个名字。
现已统一改名为表 `zoneunit`、列 `ZoneUnitId`，已有库执行
`db/history/2026-12-10/99-rename-zone-resource-to-zone-unit.sql`。理由见设计文档 §10.4。

**验收**：

```powershell
mvn -B -pl misc,mainserver,server-rpc,ops-toolkit test-compile
Get-ChildItem -Recurse -File game-platform -Include *.java,*.sql,*.md |
  Where-Object { $_.FullName -notmatch '\\target\\' } |
  Select-String 'ZoneResource|zoneresource|zoneResource' -CaseSensitive
```

预期：编译 0 错误；四处（Java / SQL / 当前状态文档）残留 0。
**只跑编译不够**：SQL 字符串与列标签是运行期契约，编译永远不报错（本轮实测自伤一次），
必须靠上面的 grep 与真实库用例（`ZoneHotReloadWithRealDatabaseTest` / `JdbcZoneDirectorySourceTest`）验证。

**风险**：触碰 70+ 文件，必须避开并行 agent 改动。若并行改动未收尾，T02 延后到 Phase 5 之前完成即可（T15 依赖它）。

---

## 3. Phase 1：`ActorLane`

### T03 新增 `ActorLane`，删除 `ActorRuntimeProfile`

| 项 | 内容 |
|---|---|
| 目标 | 执行资源维度从「硬编码两档」改为「三个固定 lane」 |
| 依赖 | T01 |
| 涉及文件 | 见下方清单 |
| 规模 | 30 文件 / 模块（main + test） |

**新增**：

- `actor-virtual/src/main/java/com/zyd/game/actor/ActorLane.java`（`CRITICAL` / `NORMAL` / `BEST_EFFORT`）
- `actor-pool/src/main/java/com/zyd/game/actor/pool/ActorLane.java`（同步）

**删除**：

- `ActorRuntimeProfile.java`（两模块）

**映射**（全仓一次性替换）：

| 旧 | 新 |
|---|---|
| `ActorRuntimeProfile.GLOBAL` | `ActorLane.NORMAL` |
| `ActorRuntimeProfile.SWORN` | `ActorLane.CRITICAL` |
| `ActorRuntimeProfile`（类型） | `ActorLane` |

**main 文件清单**（`actor-virtual`，`actor-pool` 同结构）：

| 文件 | 改动 |
|---|---|
| `ActorRuntimeConfig.java` | 字段/方法签名 `ActorRuntimeProfile` → `ActorLane`；`profileConfig` → `laneConfig`；`RuntimeProfileConfig` → `LaneConfig` |
| `ActorRuntimeConfigParser.java` | 解析目标类型改 `ActorLane`；节点名仍读 `Global`/`Sworn`（T04 再换） |
| `ActorRuntimeMonitor.java` | `snapshot(ActorLane)` |
| `ActorRuntimeStats.java` | `profile()` → `lane()` |
| `ModuleActorEntry.java` | 构造器参数 `ActorLane` |
| `StatefulModuleActorEntry.java` | 同上 |
| `ActorPermitExpansion.java` | 参数 `ActorLane` |
| `internal/ActorManager.java` | `Map<ActorLane, ActorRuntime>`、`runtime(ActorLane)`、`registerModule(..., ActorLane, ...)` |
| `internal/ActorRuntime.java` | `profile` 字段 → `lane`；`create(ActorLane, ...)` |
| `internal/ActorRuntimeFactory.java` | `createRuntime(ActorLane)`、`effectiveWindowFactor(LaneConfig)` |
| `internal/ActorRuntimeDefaults.java` | 按 lane 的默认值 |
| `internal/ActorRuntimeObservability.java` | `profile()` → `lane()` |
| `internal/ActorRuntimeObservabilityPort.java` | 同上 |
| `internal/ActorControlPlane.java` | lane 参数 |
| `internal/ModuleRegistry.java` | `ModuleBinding(ActorLane, ...)`、`permitsOf(ActorLane)` |
| `internal/ModulePermitGate.java` | lane 参数 |
| `internal/ModulePermitReporter.java` | lane 参数 |
| `module-info.java` | `exports` 不变（包没变），删 `ActorRuntimeProfile` 相关引用 |
| `package-info.java` | 公开面清单 `ActorRuntimeProfile` → `ActorLane` |

**测试文件清单**（23 个，两模块同构）：

`ActorEntryTestAccess`、`ActorPublicApiSurfaceTest`、`ActorRuntimeConfigTest`、`ActorRuntimeSmokeTest`、`ActorSubmitRetryTest`、`TypePermitNearMissWarnTest`、`internal/ActorLifecyclePolicyTest`、`internal/ActorMailboxBackpressureTest`、`internal/ActorManagerRoutingTest`、`internal/ActorManagerRuntimeRebuildTest`、`internal/ActorTypeContractTest`、`internal/ActorTypeRebindGuardTest`、`internal/ActorTypeRegistryConcurrencyTest`、`internal/ActorTypeUnregisterTest`、`internal/ActorPassivationSemanticsTest`、`internal/ActorRecyclerActivationTest`、`internal/ActorRuntimeMaintenanceTest`、`internal/ActorRuntimeTestSupport`、`internal/ActorRuntimeWindowSizingTest`、`internal/ActorSubjectOnlineTransitionTest`、`internal/ActorThroughputBench`、`internal/TypePermitExpansionTest`、`internal/TypePermitReporterTest`

**特别注意**：

- `ActorPublicApiSurfaceTest` 的冻结清单：`ActorRuntimeProfile` → `ActorLane`，**不许加跳过分支**。
- `ActorParityWithVirtualTest` 的 `MAIN_DIFFERENCES` / `TEST_DIFFERENCES`：文件名没变，不需要改表；但 `MIN_IDENTICAL_MAIN = 40` 要复核是否仍满足。
- `ActorRuntimeWindowSizingTest` 里的 `SwornWindowEntry`：`SWORN` → `CRITICAL`，断言值同步。

**验收**：

```powershell
mvn -B -pl actor-virtual test
mvn -B -pl actor-pool test -Dtest=ActorParityWithVirtualTest
mvn -B -pl actor-virtual,actor-pool install -DskipTests
```

预期：用例数与 T01 基线一致（只是改名，行为不变）；parity 绿。

---

### T04 配置改 `<Lane>` / `<Type>`

| 项 | 内容 |
|---|---|
| 目标 | 配置从「按类型分配额度」改为「按 lane 分配窗口 + 可选 type cap」 |
| 依赖 | T03 |
| 涉及文件 | 2 个解析器 + 3 个 XML + 解析测试 |
| 规模 | 7 文件 |

**XML 新形态**（三份都要改）：

- `engine/src/main/resources/actor/actor_runtime.xml`
- `actor-virtual/src/test/resources/actor/actor_runtime.xml`
- `actor-pool/src/test/resources/actor-pool/actor_runtime.xml`

```xml
<ActorRuntimeConfig>
    <Common readyQueueCapacity="65536"/>
    <Lane name="CRITICAL" window="64" maxMessagesPerSchedule="24" mailboxCapacity="4096"/>
    <Lane name="NORMAL" windowFactor="32" maxMessagesPerSchedule="24"/>
    <Lane name="BEST_EFFORT" window="32" maxMessagesPerSchedule="12"/>
</ActorRuntimeConfig>
```

**解析器改动**（`ActorRuntimeConfigParser`）：

| 改动 | 位置 |
|---|---|
| `allowedAttributes`：删 `Global` / `Sworn` / `Module`，加 `Lane` / `Type` | `allowedAttributes()` |
| 新增 lane 名白名单校验（未知名字启动失败 + 候选名） | 新方法 `validateLaneName` |
| `window` 与 `windowFactor` 二选一校验 | 新方法 `validateWindowSource` |
| `<Type>` 只允许 `name` / `cap` | `allowedAttributes()` |
| `Σ(type cap) <= lane window` | `ActorRuntimeConfig` 构造期或 `TypeRegistry` 登记期 |

**`ActorRuntimeConfig` 公开方法改动**：

| 旧 | 新 |
|---|---|
| `moduleMaxConcurrentTasks()` | `laneWindow(ActorLane)` |
| `moduleMaxConcurrentTasks(String)` | `typeCap(String)` → `OptionalInt` |
| `modulePermitSource(String)` | `typePermitSource(String)` |
| `modulePermitOverrides()` | `typePermitOverrides()` |
| `profileConfig(profile)` | `laneConfig(lane)` |

**验收**：

```powershell
mvn -B -pl actor-virtual,actor-pool test -Dtest=ActorRuntimeConfigTest,ActorRuntimeConfigUnknownKeyTest
mvn -B -pl engine test
```

预期：解析测试全绿；新增 4 条「必须启动失败」用例（lane 名未知、window/windowFactor 都缺、cap 总和超 window、`<Type>` 未匹配）。

---

## 4. Phase 2：`ActorType`

### T05 `ModuleActorEntry` → `ActorTypeEntry`

| 项 | 内容 |
|---|---|
| 目标 | 入口模板改名，去掉「module」这个误导词 |
| 依赖 | T04 |
| 涉及文件 | 2 个入口类 + 6 个业务入口 + 23 个测试 + `package-info` |
| 规模 | 30 文件 / 模块 |

**改名**：

| 旧 | 新 |
|---|---|
| `ModuleActorEntry.java` | `ActorTypeEntry.java` |
| `StatefulModuleActorEntry.java` | `StatefulActorTypeEntry.java` |
| `shutdownModule()` | `shutdownType()` |
| `ensureRegistered()` | 不变 |

**业务入口同步**（6 个）：

- `mainserver/.../user/UserActorRuntime.java`
- `mainserver/.../zone/ZoneFeatureActorRuntime.java`
- `engine/.../session/SessionRequestLane.java`
- `crossserver/.../CrossActorDispatcher.java`
- `windowbench/.../BenchDriverEntry.java`
- `engine-demo/.../actor/UserOnlineLifecycleEntry.java`

**注意**：`ActorPublicApiSurfaceTest` 冻结清单同步（`ModuleActorEntry` → `ActorTypeEntry`、`StatefulModuleActorEntry` → `StatefulActorTypeEntry`）。

**验收**：

```powershell
mvn -B -pl actor-virtual,actor-pool test
mvn -B -pl engine,mainserver,crossserver,windowbench,engine-demo test-compile
```

---

### T06 `ActorKey` 字段改名

| 项 | 内容 |
|---|---|
| 目标 | `module` → `actorType`、`type` → `variant`；编码格式不变（仍三段） |
| 依赖 | T05 |
| 涉及文件 | `ActorKey.java` + 调用点（main 61 处 `.module()`） |
| 规模 | 20 文件 / 模块 |

**改动**：

| 旧 | 新 |
|---|---|
| `ActorKey.of(module, type, id)` | `ActorKey.of(actorType, variant, id)` |
| `module()` | `actorType()` |
| `type()` | `variant()` |
| `decode` 的三段校验 | 不变 |

**javadoc 必须写**（设计文档 §4.1.4）：

- `actorType` 决定路由、lane、cap、生命周期；
- `variant` 是字符串数据分区，**不参与**路由/lane/cap 决策；
- `variant` 不能含 `:`。

**验收**：

```powershell
mvn -B -pl actor-virtual,actor-pool test -Dtest=ActorKeyTest
```

预期：`ActorKeyTest` 的编码/解码断言不变（仍三段），只有字段名变了。

---

### T07 internal 改名

| 项 | 内容 |
|---|---|
| 目标 | 内部类名去掉「Module」 |
| 依赖 | T06 |
| 涉及文件 | 12 文件 / 模块 |
| 规模 | 12 文件 / 模块 |

| 旧 | 新 |
|---|---|
| `internal/ModuleRegistry.java` | `internal/TypeRegistry.java` |
| `ModuleRegistry.ModuleBinding` | `TypeRegistry.TypeBinding` |
| `internal/ModulePermitGate.java` | `internal/TypePermitGate.java` |
| `internal/ModulePermitReporter.java` | `internal/TypePermitReporter.java` |
| `ModulePermitStats.java` | `TypePermitStats.java` |
| `ActorManager.modulePermit(...)` | `ActorManager.typePermit(...)` |
| `ActorManager.moduleOf(actorId)` | `ActorManager.actorTypeOf(actorId)` |
| `registerModule` / `unregisterModule` | `registerType` / `unregisterType` |

**注意**：`ActorParityWithVirtualTest` 的差异表**文件名**要同步（`ModuleActorEntry.java` 已改，`TypeRegistry` / `TypePermitGate` / `ModulePermitReporter` 也要改表项）。

**验收**：

```powershell
mvn -B -pl actor-virtual,actor-pool test -Dtest=ActorParityWithVirtualTest
```

---

## 5. Phase 3：permit 上移

### T08 构造器改 `cap`，删除 `MODULE_PERMIT_FROM_CONFIG`

| 项 | 内容 |
|---|---|
| 目标 | 不声明 cap 就走 lane 共享（新增类型零配置） |
| 依赖 | T07 |
| 涉及文件 | `ActorTypeEntry` + 6 入口 + 23 测试 |
| 规模 | 30 文件 / 模块 |

**构造器新签名**：

```java
protected ActorTypeEntry(String actorType, ActorLane lane)
protected ActorTypeEntry(String actorType, ActorLane lane, int cap)
protected ActorTypeEntry(String actorType, ActorLane lane, Class<?> actorTypeClass)
protected ActorTypeEntry(String actorType, ActorLane lane, Class<?> actorTypeClass, int cap)
```

**删除**：

- `MODULE_PERMIT_FROM_CONFIG`
- `resolvePermit` / `nearMissConfiguredModule` / `WARNED_NEAR_MISS_MODULE`（笔误告警改到 T09 的启动期汇总）

**6 个入口的改法**：

| 入口 | 旧 | 新 |
|---|---|---|
| `UserActorRuntime` | `super(MODULE, MODULE_PERMIT_FROM_CONFIG)` | `super("user", ActorLane.NORMAL)` |
| `ZoneFeatureActorRuntime` | 同上 | `super("zone_feature", ActorLane.NORMAL)` |
| `SessionRequestLane` | 同上 | `super("session", ActorLane.NORMAL)` |
| `CrossActorDispatcher` | `super(purpose, MODULE_PERMIT_FROM_CONFIG)` | `super("cross_activity", ActorLane.NORMAL)` |
| `BenchDriverEntry` | `super(MODULE, plan.profile(), MODULE_PERMIT_FROM_CONFIG)` | `super("windowbench", ActorLane.BEST_EFFORT)` |
| `UserOnlineLifecycleEntry` | `super(MODULE, MODULE_PERMIT)` | `super("demo_user_online", ActorLane.NORMAL, 8)` |

**验收**：

```powershell
mvn -B -pl actor-virtual,actor-pool test
```

新增用例 `newTypeNeedsNoConfig`：声明一个不传 cap 的类型，断言能创建 actor 且不触发预算校验。

---

### T09 预算校验改 `Σ(cap) <= window`

| 项 | 内容 |
|---|---|
| 目标 | 只有显式 cap 才参与求和，未声明的不占额度 |
| 依赖 | T08 |
| 涉及文件 | `TypeRegistry`（原 `TypeRegistry`）、`ActorRuntimeConfig` |
| 规模 | 3 文件 / 模块 |

**改动**：

- `TypeRegistry.requirePermitFitsBudget`：改为 `Σ(有 cap 的 type) <= laneWindow(lane)`；
- `<Type name>` 未匹配任何已登记类型 → 启动期失败（不是 WARN）；
- 新增 `unmatchedTypes()` 汇总，在 `ActorRuntimeConfig` 加载后首次登记完成时校验。

**验收**：新增用例 `typeCapsMustFitLaneBudget`（注入去掉校验 → 必红）、`typeWithoutEntryFailsFast`。

---

### T10 扩容改 lane window + `windowMax`

| 项 | 内容 |
|---|---|
| 目标 | `ActorPermitExpansion` 扩的是 lane 的 window，且有硬上限 |
| 依赖 | T09 |
| 涉及文件 | `ActorPermitExpansion`、`ActorPermitExpansionPolicy`、`ActorPermitExpansionListener`、`ActorRuntime`、`ActorControlPlane` |
| 规模 | 5 文件 / 模块 |

**改动**：

- 扩容目标从「type permit」改为「lane window」（`Semaphore.release(n)`）；
- 新增 `windowMax`（默认 `window × 4`），超过只告警不扩容；
- **type cap 不支持扩容**（javadoc 写明）。

**验收**：新增用例 `windowExpansionStopsAtWindowMax`。

---

## 6. Phase 4：`ActorScope`

### T11 新增 `ActorScope` + `ActorScopeIndex`

| 项 | 内容 |
|---|---|
| 目标 | 提供「归属域」与「scope → actorIds」索引 |
| 依赖 | T10 |
| 涉及文件 | 2 新文件 / 模块 |
| 规模 | 2 新文件 / 模块 |

**新增**：

- `ActorScope.java`（`record ActorScope(String kind, long id)`，校验 kind 非空、不含 `:`）
- `internal/ActorScopeIndex.java`：
  - `register(actorId, scope)` / `unregister(actorId)`
  - `snapshot(scope)` / `size()` / `describe()`
  - `markClosing` / `isClosing` / `clearClosing`
  - 内部 `ConcurrentHashMap`，无锁

**javadoc 必须写**：`kind=unit` 的 `id` 就是 `ZoneUnitId`（设计文档 §9.3）。

**验收**：新增 `ActorScopeTest`（kind 校验）+ `ActorScopeIndexTest`（注册/摘除/快照/索引清理）。

---

### T12 `scopeOf` 钩子 + `TypeBinding.scopeResolver`

| 项 | 内容 |
|---|---|
| 目标 | 业务在入口类声明归属域，框架在创建时解析一次 |
| 依赖 | T11 |
| 涉及文件 | `ActorTypeEntry`、`TypeRegistry`、`ActorRuntime`、`ActorManager` |
| 规模 | 4 文件 / 模块 |

**改动**：

```java
// ActorTypeEntry
protected ActorScope scopeOf(ActorKey actorKey) { return null; }
```

- 构造器登记时传 `this::scopeOf`（方法引用，不取值）；
- `TypeBinding` 增加 `Function<ActorKey, ActorScope> scopeResolver`；
- `ActorRuntime` 的 `mailboxMap.computeIfAbsent` 成功分支调 `scopeIndex.register(actorId, scope)`；
- **只在创建时解析一次**，之后不再查询。

**验收**：`scopeOfIsResolvedOnceAtCreate`（每次提交都查 → 必红）。

---

### T13 `closeScope` / `openScope`

| 项 | 内容 |
|---|---|
| 目标 | 按归属域批量关闭 actor |
| 依赖 | T12 |
| 涉及文件 | `ActorManager`、`ActorMailboxInventory`、`ActorTypeEntry`、`ActorScopeIndex`、`ActorRuntime` |
| 规模 | 5 文件 / 模块 |

**新增 API**：

```java
// ActorManager
public CompletableFuture<Integer> closeScope(ActorScope scope, ActorShutdownDisposition disposition, long timeoutMs)
public void openScope(ActorScope scope)

// ActorTypeEntry
protected final CompletableFuture<Integer> closeScopeOf(ActorScope scope, long timeoutMs)

// ActorMailboxInventory
int removeMailboxesOfIds(Collection<String> actorIds, long timeoutMs)
```

**步骤**（写进 javadoc）：

1. `markClosing(scope)`；
2. 对每个 actor 投递 Stop，等全部完成；
3. `removeMailboxesOfIds`；
4. `unregister` 每个 actor；
5. `clearClosing(scope)`。

**失败语义**：超时的不摘除，返回已摘除数 + WARN，**绝不静默返回成功**。

**验收**：`closeScopeRemovesAllActorsOfScope`、`closeScopeKeepsIndexCleanAfterRemoval`、`closeScopeReportsTimeout`。

---

### T14 防复活

| 项 | 内容 |
|---|---|
| 目标 | closing 期间拒绝创建该 scope 的 actor |
| 依赖 | T13 |
| 涉及文件 | `ActorRuntime`、`ActorManager` |
| 规模 | 2 文件 / 模块 |

**改动**：`mailboxMap.computeIfAbsent` 前检查 `scopeIndex.isClosing(scope)`，命中则抛 `RejectedExecutionException`（指名 scope + actorId）。

**验收**：`closeScopeRejectsNewActorWhileClosing`。

---

## 7. Phase 5：业务迁移

### T15 6 个入口迁移 + `scopeOf` 实现

| 项 | 内容 |
|---|---|
| 目标 | 按设计文档 §5 改 actorId 与 lane |
| 依赖 | T14 + T02 |
| 涉及文件 | 8 文件 |
| 规模 | 8 文件 |

| 文件 | 改动 |
|---|---|
| `mainserver/.../user/UserActorRuntime.java` | `ActorKey.of("user", "main", userId)`；`scopeOf` 返回 `new ActorScope("unit", unitIdOf(userId))` |
| `mainserver/.../zone/ZoneFeatureActorRuntime.java` | `ActorKey.of("zone_feature", feature, unitId)` |
| `engine/.../session/SessionRequestLane.java` | `ActorKey.of("session", "request", sessionKey)`；lane=`NORMAL` |
| `crossserver/.../CrossActorDispatcher.java` | `ActorKey.of("cross_activity", purpose, groupIndex)`；**actorType 固定** |
| `windowbench/.../BenchDriverEntry.java` | `ActorKey.of("windowbench", "load", id)`；lane=`BEST_EFFORT` |
| `engine-demo/.../UserOnlineLifecycleEntry.java` | `ActorKey.of("demo_user_online", "user", userId)` |
| `windowbench/.../ModuleAdvisor.java` | `.module()` → `.actorType()`；推荐值按 lane |
| `windowbench/.../cli/SingleRunMain.java` | 同上 |

**注意**：`scopeOf` 的 `unitIdOf(userId)` 必须是**非阻塞本地查询**（javadoc 约束，创建路径上不能查库）。

**验收**：

```powershell
mvn -B -pl mainserver,engine,crossserver,windowbench,engine-demo test
```

---

### T16 `ZoneScopeHandle` 托管 `ZoneResource`

| 项 | 内容 |
|---|---|
| 目标 | 切主后旧引用不可用 |
| 依赖 | T15 |
| 涉及文件 | 新增 `ZoneScopeHandle` + `Zone` + `ZoneOpenDayScheduler` + `getZoneResource()` 调用点 |
| 规模 | 5 文件 |

**新增**：`mainserver/.../zone/placement/ZoneScopeHandle.java`（设计文档 §4.5.5）。

**接入**：

| 位置 | 改动 |
|---|---|
| `Zone.zoneResource` | 改持有 `ZoneScopeHandle`，委托走 `handle.resource()` |
| `ZoneOpenDayScheduler.NotifyZoneOpenDaysChangeTask` | 持有 `handle` |
| `getZoneResource()` 的 4 处调用 | 改 `getScopeHandle()` |

**注意**：复用 `ZoneUnit.isClosed()`，**不要**用 `Zone.isClosed()`（语义不同）。

**验收**：新增 `ZoneScopeHandleTest`（close 后 `resource()` 抛 `IllegalStateException`；幂等）。

---

### T17 排空接 `closeScope`

| 项 | 内容 |
|---|---|
| 目标 | FLUSHED 之后关闭 handle 与 scope |
| 依赖 | T16 |
| 涉及文件 | `DrainCoordinator`、`PlacementSwitchover`、`EngineRuntimeExtension` |
| 规模 | 3 文件 |

**改动**（顺序铁律）：

```
DRAINING → 踢人 → 等 0 在线 → 刷库（FLUSHED）
        → handle.close() + closeScope(ActorScope("unit", unitId))
        → 切 epoch
```

**验收**：`DrainCoordinatorTest` 新增「FLUSHED 后才调 closeScope」断言；`PlacementSwitchoverTest` 参数解析不变。

---

## 8. Phase 6：观测与文档

### T18 观测

| 项 | 内容 |
|---|---|
| 目标 | lane window / type cap / scope 大小可读 |
| 依赖 | T17 |
| 涉及文件 | `TypePermitReporter`、`ActorRuntimeStats`、`ActorScopeIndex`、`AdminHandler_PlacementInfo`、`PlacementReport` |
| 规模 | 5 文件 |

**改动**：

- `TypePermitReporter` 周期上报：lane 名、window、在途、denied；有 cap 的 type 额外报 cap/已用/denied；
- `ActorScopeIndex.describe()`：scope 数、总 actor 数、top 5；
- `placement_info` 增加 scope 统计。

**验收**：`placement_info` 输出含 scope 段；`TypePermitReporterTest` 绿。

---

### T19 文档同步

| 项 | 内容 |
|---|---|
| 目标 | 使用手册与开发文档与新配置一致 |
| 依赖 | T18 |
| 涉及文件 | 7 文件 |
| 规模 | 7 文件 |

| 文件 | 改什么 |
|---|---|
| `docs/reference/user-guide.md` | 配置键表（`<Lane>` / `<Type>`）、GM 命令、窗口取值表 |
| `docs/reference/development-index.md` | 索引行（若标题变化） |
| `archive/plans/done/actor-improvement-and-config-simplification-plan-2026-12-04.md` | 加一行「配置形态已被 `actor-lane-and-scope-refactor-2026-12-09.md` 取代」 |
| `actor-virtual/copilot-instructions.md` | 删 `ActorRuntimeProfile` / `<Global>` / `<Sworn>` / `<Module>` 相关段落，指向设计文档 |
| `actor-pool/copilot-instructions.md` | 同上 |
| `actor-virtual/actor-key-rules.md` | `module` → `actorType`、`type` → `variant`；`variant` 语义 |
| `archive/module-docs/actor-virtual/actor-stateful-design.md` | 只改与本改造冲突的段落（`ActorScope` 的历史删除记录要加一句「2026-12-09 因归属切换重新引入」） |

**验收**：文档里 `grep 'ActorRuntimeProfile|<Global>|<Sworn>|<Module'` 只剩「历史/已取代」说明。

---

## 9. Phase 7：验收

### T20 全量验收

> **状态：已完成**（2026-12-12 20:46 实测）。actor-virtual **216**、actor-pool **226**、engine **384**、
> mainserver **1112**（0 失败 / 0 错误 / 30 跳过）、crossserver **71**、engine-demo **17**、
> windowbench **333**、ops-toolkit **88** —— 全部 0 失败。八个模块的 `*-javadoc.jar` 均已生成
> （`javadoc:jar` 逐个 BUILD SUCCESS）。
> <br>唯一未走通的是**全量 `install`**：离线仓库缺 `maven-assembly-plugin` 的三个依赖，
> crossserver 的 `dist` 执行失败 —— 属环境限制，与代码无关。

| 项 | 内容 |
|---|---|
| 目标 | 全部模块绿 + javadoc 真执行 |
| 依赖 | T19 |
| 涉及文件 | 无 |
| 规模 | 约 40 分钟 |

```powershell
Set-Location G:\c5001D_JDK21\game-platform

# 1) 两模块（含 parity）
mvn -B -pl actor-virtual,actor-pool test

# 2) 下游
mvn -B -pl engine,mainserver,crossserver,windowbench,engine-demo test

# 3) ops
mvn -B -pl ops-toolkit test

# 4) javadoc（必须 clean，确认 javadoc:jar 真的执行）
mvn -B -pl actor-virtual,actor-pool,engine,mainserver,crossserver,windowbench,engine-demo,ops-toolkit clean install -DskipTests
```

**预期**：

| 模块 | 用例数 |
|---|---|
| actor-virtual | ≥ T01 基线 + 新增（约 +12） |
| actor-pool | 与 virtual 对齐 |
| mainserver | ≥ 957 |
| ops-toolkit | ≥ 87 |

**判据**：第 4 条日志里每个模块都有 `javadoc:jar` 输出行；只看 `BUILD SUCCESS` 不算。

---

### T21 敏感性验证（12 条）

| # | 用例 | 注入的缺陷 | 期望 |
|---|---|---|---|
| 1 | `newTypeNeedsNoConfig` | 不声明 cap 也走 typePermit | 红 |
| 2 | `typeCapsMustFitLaneBudget` | 去掉预算校验 | 红 |
| 3 | `unknownLaneNameFailsFast` | 未知 lane 回落 NORMAL | 红 |
| 4 | `typeWithoutEntryFailsFast` | `<Type>` 未匹配只 WARN | 红 |
| 5 | `criticalLaneRejectsDiscardable` | 去掉 disposition 校验 | 红 |
| 6 | `closeScopeRemovesAllActorsOfScope` | 只摘第一个 | 红 |
| 7 | `closeScopeRejectsNewActorWhileClosing` | 去掉 closing 检查 | 红 |
| 8 | `closeScopeKeepsIndexCleanAfterRemoval` | 摘除不调 `unregister` | 红 |
| 9 | `scopeOfIsResolvedOnceAtCreate` | 每次提交都查 | 红 |
| 10 | `actorTypeRenameDoesNotChangeEncoding` | 改 `SEPARATOR` 或段数 | 红 |
| 11 | `laneIsNotConfigurable` | 让 `<Type lane>` 生效 | 红 |
| 12 | `parityMaintainedAfterRename` | 只改 virtual 不改 pool | 红 |

**执行要求**：每条都做「注入 → 红 → 还原 → 绿」，还原后确认发生了重新编译（看得到 `Compiling N source files`）。

> **状态（2026-12-12 补记）**：12 条已全部做过注入验证，逐条的注入点、红时的断言原文与批次归因见
> `platform-results/2026-12-12_actor-lane-baseline/baseline-and-acceptance.md` §5.2。

---

## 附录 A：按任务汇总的文件清单

### A.1 `actor-virtual` main（`actor-pool` 同结构，包名 `com.zyd.game.actor.pool`）

| 任务 | 文件 |
|---|---|
| T03 | 新增 `ActorLane`；删 `ActorRuntimeProfile`；改 `ActorRuntimeConfig`、`ActorRuntimeConfigParser`、`ActorRuntimeMonitor`、`ActorRuntimeStats`、`ModuleActorEntry`、`StatefulModuleActorEntry`、`ActorPermitExpansion`、`module-info`、`package-info` |
| T03 | internal：`ActorManager`、`ActorRuntime`、`ActorRuntimeFactory`、`ActorRuntimeDefaults`、`ActorRuntimeObservability`、`ActorRuntimeObservabilityPort`、`ActorControlPlane`、`TypeRegistry`、`TypePermitGate`、`ModulePermitReporter` |
| T04 | `ActorRuntimeConfig`、`ActorRuntimeConfigParser`（两模块）+ 3 个 XML |
| T05 | `ModuleActorEntry` → `ActorTypeEntry`、`StatefulModuleActorEntry` → `StatefulActorTypeEntry`、`package-info` |
| T06 | `ActorKey` |
| T07 | `TypeRegistry` → `TypeRegistry`、`TypePermitGate` → `TypePermitGate`、`ModulePermitReporter` → `TypePermitReporter`、`ModulePermitStats` → `TypePermitStats`、`ActorManager` |
| T08 | `ActorTypeEntry`、`StatefulActorTypeEntry` |
| T09 | `TypeRegistry`、`ActorRuntimeConfig` |
| T10 | `ActorPermitExpansion`、`ActorPermitExpansionPolicy`、`ActorPermitExpansionListener`、`ActorRuntime`、`ActorControlPlane` |
| T11 | 新增 `ActorScope`、`internal/ActorScopeIndex` |
| T12 | `ActorTypeEntry`、`TypeRegistry`、`ActorRuntime`、`ActorManager` |
| T13 | `ActorManager`、`ActorMailboxInventory`、`ActorTypeEntry`、`ActorScopeIndex`、`ActorRuntime` |
| T14 | `ActorRuntime`、`ActorManager` |
| T18 | `TypePermitReporter`、`ActorRuntimeStats`、`ActorScopeIndex` |

### A.2 业务侧

| 任务 | 文件 |
|---|---|
| T05/T08/T15 | `mainserver/.../user/UserActorRuntime.java` |
| T05/T08/T15 | `mainserver/.../zone/ZoneFeatureActorRuntime.java` |
| T05/T08/T15 | `engine/.../session/SessionRequestLane.java` |
| T05/T08/T15 | `crossserver/.../CrossActorDispatcher.java` |
| T05/T08/T15 | `windowbench/.../BenchDriverEntry.java` |
| T05/T08/T15 | `engine-demo/.../actor/UserOnlineLifecycleEntry.java` |
| T15 | `windowbench/.../ModuleAdvisor.java`、`windowbench/.../cli/SingleRunMain.java` |
| T16 | 新增 `mainserver/.../zone/placement/ZoneScopeHandle.java`；改 `Zone.java`、`ZoneOpenDayScheduler.java` |
| T17 | `mainserver/.../zone/placement/DrainCoordinator.java`、`ops-toolkit/.../PlacementSwitchover.java`、`mainserver/.../runtime/EngineRuntimeExtension.java` |
| T18 | `mainserver/.../admin/AdminHandler_PlacementInfo.java`、`mainserver/.../zone/placement/PlacementReport.java` |

### A.3 配置与文档

| 任务 | 文件 |
|---|---|
| T04 | `engine/src/main/resources/actor/actor_runtime.xml`、`actor-virtual/src/test/resources/actor/actor_runtime.xml`、`actor-pool/src/test/resources/actor-pool/actor_runtime.xml` |
| T19 | `docs/reference/user-guide.md`、`docs/reference/development-index.md`、`archive/plans/done/actor-improvement-and-config-simplification-plan-2026-12-04.md`、`actor-virtual/copilot-instructions.md`、`actor-pool/copilot-instructions.md`、`actor-virtual/actor-key-rules.md`、`archive/module-docs/actor-virtual/actor-stateful-design.md` |

---

## 附录 B：每阶段结束的最小验收命令

| 阶段 | 命令 | 预期 |
|---|---|---|
| T02 后 | `mvn -B -pl misc,mainserver,server-rpc,ops-toolkit test-compile` | 0 错误 |
| T03 后 | `mvn -B -pl actor-virtual,actor-pool test` | 与基线一致 |
| T04 后 | `mvn -B -pl actor-virtual,actor-pool,engine test` | 全绿 |
| T05–T07 后 | `mvn -B -pl actor-virtual,actor-pool test -Dtest=ActorParityWithVirtualTest` | 绿 |
| T08–T10 后 | `mvn -B -pl actor-virtual,actor-pool test` | 全绿 + 新增用例 |
| T11–T14 后 | 同上 | 全绿 + 6 条 scope 用例 |
| T15 后 | `mvn -B -pl engine,mainserver,crossserver,windowbench,engine-demo test` | 全绿 |
| T16–T17 后 | `mvn -B -pl mainserver,ops-toolkit test` | 全绿 |
| T18–T19 后 | `mvn -B -pl mainserver,ops-toolkit test` + 文档 grep | 全绿 + 残留为 0 |
| T20 后 | 见 T20 | 全绿 + javadoc 真执行 |
