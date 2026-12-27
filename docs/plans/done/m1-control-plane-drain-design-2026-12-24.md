# M1 施工设计：控制面接管写权与按单元排空

> 日期：2026-12-24。
> 状态：**已实施（2026-12-27）：控制面服务 `control-plane` + `game_unit_lease` 条件更新/审计、数据面动态模式 fail-closed 与按单元刷库、CLI 收敛已落地，见 §9**。
> 总纲：`docs/plans/todo/canary-release-master-plan-2026-12-24.md` §5、§8。
> 目标形态：`docs/plans/todo/process-group-canary-design-2026-12-24.md` §3、§7。
> 前置事实：`mainserver/.../zone/placement/*`、`ops-toolkit/.../PlacementSwitchover.java`、`db/schema/06-resource.schema.sql`。

## 1. M1 的目标与非目标

**目标**：让控制面成为 `game_unit_lease` 的唯一写者，数据面（游戏服）只保留「上报 `FLUSHED`」与「执行 fence」，并让排空按单元进行、归属缺失在动态模式下 fail-closed。

**非目标**（留到 M2/M3）：
- 不让登录网关读动态归属（M2）；
- 不扩展 `ZoneRoute` 的 `releaseGroup`/`minClientVersion`（M2）；
- 不把 `cross_shard_lease` 纳入同一控制面（M3）；
- 不改协议线格式、不改玩法规则。

## 2. 现有代码事实（施工基线）

| 组件 | 现状 | M1 的改动 |
|---|---|---|
| `db/schema/06-resource.schema.sql:21-31` | `game_unit_lease(ZoneUnitId, OwnerNodeId, OwnerEpoch, State, LeaseExpireAtMs, UpdatedAtMs)`；**无行 = 静态归属**（`ZoneUnit.NodeId` ACTIVE/epoch=1） | M1 **零 DDL**；复用「无行 = 静态」语义作为回滚开关 |
| `ops-toolkit/.../PlacementSwitchover.java:55-70,120-160` | 已实现 `MARK_DRAINING`（`ACTIVE→DRAINING` 带 epoch 条件）、`COMPLETE_HANDOFF`（`FLUSHED→ACTIVE` 且 epoch+1）、`FORCE_HANDOFF` | 收敛为控制面服务的内部状态机；保留 CLI 作为紧急回退入口 |
| `mainserver/.../PlacementLeaseWriter.java`、`JdbcPlacementLeaseWriter.java:23-45` | 游戏服写 `DRAINING→FLUSHED`（条件 `ZoneUnitId + OwnerEpoch + State='DRAINING'`） | **保留**。这是唯一允许数据面写的动作（上报刷完，不决定归属） |
| `mainserver/.../LeaseAwarePlacementSource.java`、`DbPlacementLeaseReader.java` | 读 `game_unit_lease` 覆盖静态 `ZoneUnit.NodeId`；表不存在回落静态 | 增加「动态模式」标识，供闸门区分静态/动态 |
| `mainserver/.../PlacementRuntime.java:360-394` | `decisionOf` 对缺行/UNKNOWN 回 `UNKNOWN`，写闸/登录闸放行；`resolveLocalFences` 缺行保持自裁（2026-12-22 已修） | 动态模式下 `decisionOf` 对缺行回 `NOT_OWNER`（fail-closed）；静态模式维持 `UNKNOWN→放行` |
| `mainserver/.../LoginPlacementGate.java:44-60` | `UNKNOWN→ALLOW` | 依赖 `decisionOf`，自动获得 fail-closed；`UserItemWriteGate` 同 |
| `mainserver/.../DrainCoordinator.java:52-55,277-280` | `FlushAction.flush()` 无参；明确注释「flush 是全局的」 | 改为 `flush(int unitId)` 按单元；`PlacementExtension.java:159-168` 传 lambda |
| `mainserver/.../PlacementExtension.java:159-168` | `FlushAction` 包 `UserItemWriteGate.runInDrainBarrier(...)` + `FlushRuntime` 全局 drain + `drainOnlineUsersForShutdown` | 保留 `DRAIN_BARRIER`，把刷库动作改成按单元；若底层仍只有全局刷，需提供单元过滤实现 |

## 3. 控制面服务形态（M1 最小版）

**形态选择**：独立轻量服务 `control-plane`（不承载玩家流量），权威库复用资源库的 `game_unit_lease`（M1 零 DDL）。若评审选择「并入 GM」，需保证与 GM 共享同一条件更新事务且控制面不可用不影响 GM 只读查询。

### 3.1 写权划分（硬约束）

| 动作 | M0（现状） | M1（目标） |
|---|---|---|
| `ACTIVE → DRAINING` | `PlacementSwitchover` CLI（运维手工） | **仅控制面** |
| `DRAINING → FLUSHED` | 游戏服 `JdbcPlacementLeaseWriter` | 游戏服（唯一允许的 data-plane 写，条件更新） |
| `FLUSHED → ACTIVE`（owner 切换、epoch+1） | `PlacementSwitchover` CLI | **仅控制面** |
| `FORCE_HANDOFF`（紧急强切） | CLI | **仅控制面**（需审批审计） |
| 无行 → 初始 ACTIVE 行 | 手工 SQL | **仅控制面**（导入静态 `ZoneUnit.NodeId` 快照） |

> 任一次所有权变化必须 `OwnerEpoch = OwnerEpoch + 1`；所有写操作都带 `WHERE OwnerEpoch = ?` 条件，冲突即失败、不覆盖。

### 3.2 控制面 API（M1 最小集）

```
POST /control/units/{unitId}/begin-drain
  body: { expectedEpoch, reason, operator }
  条件更新 ACTIVE→DRAINING；写 audit_log

GET  /control/units/{unitId}
  返回 { unitId, ownerNodeId, ownerEpoch, state, leaseExpireAtMs, version }

POST /control/units/{unitId}/complete-handoff
  body: { targetOwnerNodeId, expectedEpoch, stateDigest? }
  条件更新 FLUSHED→ACTIVE 且 epoch+1；写 audit_log

POST /control/units/{unitId}/rollback
  body: { targetOwnerNodeId (= 原 owner), expectedEpoch, reason, operator }
  等价于 complete-handoff 指回旧组，epoch+1；写 audit_log

POST /control/units/{unitId}/force-handoff   [需审批]
  跳过 DRAINING/FLUSHED，epoch+1；仅在故障回滚时使用
```

每次状态迁移写 `audit_log`（`unitId / from / to / expectedEpoch / newEpoch / operator / reason / ts`），作为 M3 熔断与一键回滚的审计基础。

## 4. 四项具体代码改动

### 4.1 `PlacementSnapshot` / `LeaseAwarePlacementSource`：增加「动态模式」标识

- `PlacementSnapshot` 增加 `boolean dynamicMode`（或由 `source.name()` 判定 + 显式布尔）：
  - `StaticPlacementSource` → `dynamicMode=false`；
  - `LeaseAwarePlacementSource` 在 `game_unit_lease` **表存在且已写入至少一行**后 → `dynamicMode=true`。
- 保留「表不存在回落静态」的现有行为（`LeaseAwarePlacementSourceTest` 的 4 条口径不变）。
- 目的：让 `decisionOf` 能区分「没启用归属表的静态部署」与「启用了归属表但单元缺行」。

### 4.2 `PlacementRuntime.decisionOf`：动态模式 fail-closed

```
if (isLocallyFenced(unitId)) return NOT_OWNER;
UnitPlacement p = snapshot.placementOf(unitId).orElse(null);
if (p == null || localNodeId <= 0 || p.state() == UNKNOWN)
    return snapshot.dynamicMode() ? NOT_OWNER : UNKNOWN;   // 唯一新语义
...
```
- `LoginPlacementGate`、`UserItemWriteGate` 均消费 `decisionOf`，**无需各自改判定**，自动获得 fail-closed。
- `resolveLocalFences` 的「缺行保持自裁」保持不变（已由 `PlacementRuntimeTest` 覆盖）。
- **回滚保障**：控制面停止写 `game_unit_lease` 行（或删行）后退回 `static` 来源，`dynamicMode=false`，行为与 M0 一致。

### 4.3 `DrainCoordinator.FlushAction.flush()` → `flush(int unitId)`

- 接口签名改 `void flush(int unitId) throws Exception`；更新测试 fake 与 `PlacementExtension.java:159-168`。
- `PlacementExtension` 的实现先按单元过滤 `UnitView`：仅对 `unitId` 的在线用户走正常下线链；`FlushRuntime` / `FlushRegistry.drainOnShutdown` 若仅提供全局接口，M1 提供一个**带单元过滤的适配层**（先查该单元的用户集合，按该集合逐个 drain），避免为其他单元的在线玩家触发全服刷库。
- `UserItemWriteGate.runInDrainBarrier` **保持不变**（公平读写锁等待在途写并阻塞新写）。
- 验收：`FLUSHED` 后目标单元无残留写、非目标单元业务不中断。

### 4.4 `PlacementSwitchover` 收敛为控制面入口

- 把 `PlacementSwitchover` 中 `SELECT_LEASE / MARK_DRAINING / COMPLETE_HANDOFF / FORCE_HANDOFF` 四条 SQL 抽成可复用的 `PlacementLeaseStore`（控制面服务与 CLI 共用）。
- CLI 保留为**紧急回退入口**（控制面不可用时），默认强制要求 `--reason`，并在审计日志记录操作者。
- 所有控制面写操作复用 `WHERE OwnerEpoch = ?` 条件更新，冲突返回明确错误码 `EPOCH_CONFLICT`。

## 5. 发布一档的标准时序（M1）

```
控制面: begin-drain(unit=U, expectedEpoch=E, reason=release-r1)
        → game_unit_lease: State='DRAINING'（epoch 不变）
数据面: PlacementRuntime 2s 内看到 DRAINING
        → LoginPlacementGate / UserItemWriteGate 拒新登录、新写
        → DrainCoordinator: evictAll → DRAIN_BARRIER → flush(U) → markFlushed(U, E)
控制面: 轮询到 State='FLUSHED' → complete-handoff(targetOwner=N2, expectedEpoch=E)
        → OwnerNodeId=N2, OwnerEpoch=E+1, State='ACTIVE'
        → 写审计流水
数据面: 旧主本地 fence（交接后立刻）；新主 2s 内看到 ACTIVE 并 reloadZonesNow()
```
**超时/失败**：`evictTimeoutMs=10s`（`DrainCoordinator.Config.defaults()`）、`FLUSH_DRAIN_BUDGET_MS=8s`（`PlacementExtension.java:39-45`）；超时保持 `FAILED`，**不上报 `FLUSHED`**，由控制面决定取消或紧急强切。

**回滚**：`POST /control/units/{U}/rollback` 指回原 owner，epoch+1；若新组已产生旧组不认识的数据，先按 `process-group-canary-design` §5 兼容约束检查，必要时只读/停服对账。

## 6. 测试清单（确定性，不靠 sleep）

| 用例 | 验证 |
|---|---|
| `PlacementRuntimeTest` 增补：动态模式缺行 fail-closed | `decisionOf` 回 `NOT_OWNER`，`LoginPlacementGate` 回 `NOT_OWNER` |
| `PlacementRuntimeTest` 增补：静态模式缺行仍 `UNKNOWN→放行` | M0 行为不回归 |
| `PlacementRuntimeTest` 增补：动态模式本地自裁 + 缺行保持自裁 | 2026-12-22 修复不回归 |
| `DrainCoordinatorTest` 改 `flush(int unitId)` | 仅刷新目标单元；`FLUSHED` 后无在途写（屏障注入） |
| `PlacementLeaseStoreTest`（新） | `begin-drain`/`complete-handoff`/`rollback` 条件更新与 `EPOCH_CONFLICT`；审计流水 |
| `PlacementSwitchoverTest` | 保留 CLI 紧急入口的参数口径 |
| `LeaseAwarePlacementSourceTest` | 表不存在回落静态、动态模式标记 |

## 7. 风险与边界

1. **按单元 flush 的底层能力**：`FlushRegistry.drainOnShutdown` 当前是全局的（`DrainCoordinator.java:277-280` 注释可证）；M1 必须实现单元过滤，否则「按单元排空」只是接口改名。这是 M1 最大的实现工作量。
2. **控制面可用性**：M1 控制面不在登录热路径（游戏服每 2s 轮询 `game_unit_lease`）；控制面宕机期间已运行的 `game_unit_lease` 状态继续生效，仅不能发起新切换。
3. **租约续期**：`game_unit_lease.LeaseExpireAtMs` 当前为 0（不设租约），`PlacementSwitchover.java:63` 注释也明确「接入租约续期后改为 now + ttl」；M1 暂不启用续期/超时自裁，避免在多组并存时引入误判，留到 M3 统一编排时评估。
4. **写权硬约束**：数据面唯一允许的写是 `DRAINING→FLUSHED`；若发现任何游戏服代码直接改 `OwnerNodeId`/`OwnerEpoch`/`State='ACTIVE'`，视为破坏控制面权威，禁止合入。

## 8. 验收标准

- 新旧组同时在线、某一 `zoneUnit` 切主前后**无双写**、无丢结算；
- `FLUSHED` 后目标单元无残留写，非目标单元不受排空影响；
- 动态模式下 `game_unit_lease` 缺行 → 游戏服拒绝登录/写（fail-closed）；静态模式不变；
- 控制面停止写行后全链路回到 M0 静态语义，可独立回滚；
- 全部相关单测与 `mainserver` 回归通过；控制面 API 的条件更新并发冲突有确定性用例。

## 9. 实施记录（2026-12-27）

### 9.1 控制面服务（新模块 `control-plane`）

- 新增独立 Spring Boot 模块 `control-plane`（根 `pom.xml` 已登记），只暴露 `/control/units/**`，默认绑定
  `127.0.0.1:17100`（`CONTROL_PLANE_PORT` / `CONTROL_PLANE_BIND_ADDRESS`）。权威库复用资源库
  `game_unit_lease`（**M1 零 DDL**）；配置 `controlplane.db-url/db-user/db-password/db-driver`
  （环境变量 `CONTROL_PLANE_DB_*`，`db-url` 缺失启动失败）与 `controlplane.audit-file`
  （默认 `placement-audit.jsonl`）。
- 接口（均支持 `operator` 取请求体或 `X-Operator` 头）：

| 方法 | 路径 | 请求体 | 语义 |
|---|---|---|---|
| GET | `/control/units` | — | 列出全部租约行 |
| GET | `/control/units/{unitId}` | — | 读单行归属（无行 404 `NOT_FOUND`） |
| POST | `/control/units/{unitId}/begin-drain` | `{expectedEpoch, reason, operator}` | `ACTIVE → DRAINING`（条件 epoch） |
| POST | `/control/units/{unitId}/complete-handoff` | `{targetOwnerNodeId, expectedEpoch, reason?, operator}` | `FLUSHED → ACTIVE`（owner=target，epoch+1） |
| POST | `/control/units/{unitId}/rollback` | `{targetOwnerNodeId, expectedEpoch, reason, operator}` | `FLUSHED → ACTIVE`（指回旧 owner，epoch+1） |
| POST | `/control/units/{unitId}/force-handoff` | `{targetOwnerNodeId, expectedEpoch, reason, operator, confirm}` | 紧急强切：跳过 FLUSHED（`confirm=true` + reason 必填） |
| POST | `/control/units/import-static` | `{units:[{unitId,ownerNodeId}], reason, operator}` | 导入静态 NodeId 为初始 ACTIVE 行（已存在不覆盖） |

  错误码：`NOT_FOUND` 404、`EPOCH_CONFLICT` / `STATE_CONFLICT` 409、`BAD_INPUT` / `CONFIRM_REQUIRED` 400，
  响应体 `{code, message}`。

### 9.2 共用租约仓储与审计（misc `com.zyd.game.misc.warzone.lease`）

- `PlacementLeaseStore` 接口 + `JdbcPlacementLeaseStore`：`begin-drain / complete-handoff / rollback /
  force-handoff` 全部带 `WHERE OwnerEpoch = expectedEpoch` 条件更新；影响 0 行时回读当前行区分
  `EPOCH_CONFLICT` / `STATE_CONFLICT` / `NOT_FOUND`；`import-static` 幂等（已有行跳过）。
- `PlacementControlService`：统一校验 `operator` / `reason` / 目标节点 / `confirm=true`，控制面 HTTP 与
  ops-toolkit CLI 共用，保证两条入口审计口径一致。
- 审计 `PlacementAuditLog` / `FilePlacementAuditLog`：JSONL 只追加（`placement-audit.jsonl`），字段
  `atMs / unitId / action / fromState / toState / fromOwnerNodeId / toOwnerNodeId / fromOwnerEpoch /
  toOwnerEpoch / operator / reason / source`；动作 `IMPORT_STATIC / BEGIN_DRAIN / COMPLETE_HANDOFF /
  ROLLBACK / FORCE_HANDOFF`。因 M1 零 DDL，审计先落文件而非数据库表。

### 9.3 数据面四项改动（mainserver）

1. **动态模式**：`PlacementSnapshot` 增 `dynamicMode`（保留 4 参兼容构造）；`LeaseAwarePlacementSource`
   在 `game_unit_lease` 表存在且至少一行时置 `true`，表不存在或零行保持 `false`；`StaticPlacementSource`
   恒 `false`。
2. **动态模式 fail-closed**：`PlacementRuntime.decisionOf` 对「缺行 / `localNodeId<=0` / `UNKNOWN`」在
   `dynamicMode=true` 时返回 `NOT_OWNER`；静态模式仍返回 `UNKNOWN`（`LoginPlacementGate` 与
   `UserItemWriteGate` 通过 `decisionOf` 自动生效，M0 回滚语义不变）。
3. **按单元刷库**：`DrainCoordinator.FlushAction` 改为 `flush(int unitId)`；`PlacementExtension` 在
   `UserItemWriteGate.runInDrainBarrier` 内：
   - `FlushRegistry.flushUnitNow(module, unitId, belongsToUnit)` 逐模块刷；`ItemFlushTarget`（实现
     `UnitFlushTarget`）按 `SnapshotStore.flushWhere` / `AppendOnlyJournal.flushWhere` 只写该单元用户的
     余额快照、命令记录与流水；不支持过滤的模块回退全局刷以保持观测/重试语义；
   - `UserService.drainOnlineUsersForUnit(unitId, timeoutMs)` 只保存该单元在线用户，不再调用全局
     `drainOnlineUsersForShutdown`（关服路径仍全局）。
   - `FlushRegistry` / `AppendOnlyJournal` 增加刷库锁，串行化周期 tick、关服排空与切主按单元刷。
4. **CLI 收敛**（`ops-toolkit/.../PlacementSwitchover`）：不再自己拼 SQL，改调 `PlacementControlService`；
   非 dry-run 强制 `--reason`，新增 `--operator`（默认系统用户）与 `--audit-file`（默认
   `placement-audit.jsonl`），写审计 `source=cli`；保留 `--force` 紧急回退入口（自动 `confirm=true`），
   新增 `--rollback`（`FLUSHED` 下指回 `--target`）；`--force` 与 `--rollback` 互斥。

### 9.4 测试与验证

- `misc`：`PlacementLeaseStoreTest`（5 条：条件更新与审计字段、并发式冲突/`EPOCH_CONFLICT`、
  回滚/强切 epoch 推进与服务层校验、`import-static` 幂等与拒 0 owner、审计 JSONL 转义）；
  `SnapshotStoreTest` 增补 `flushWhere` 只刷匹配 key；`AppendOnlyJournalTest` 增补 `flushWhere`
  只刷匹配行且其余保留。
- `mainserver`：`PlacementRuntimeTest` 增补动态模式缺行/UNKNOWN/非本机 owner/未知本机节点 fail-closed；
  `LeaseAwarePlacementSourceTest` 增补动态模式标记（有行 true、表不存在 false、空表 false）；
  `DrainCoordinatorTest` 改 `flush(unitId)` 并增补「仅刷排空单元且带各自 unitId」。
- `ops-toolkit`：`PlacementSwitchoverTest` 8 条（`--reason` 必填、`--operator/--audit-file` 默认值、
  `--rollback`、`--force`/`--rollback` 互斥）。
- `control-plane`：`PlacementControlControllerTest` 3 条（drain→complete→rollback 全流程、epoch 冲突 409 /
  缺行 404、force 二次确认与 `X-Operator` 回退、缺 operator 400）。
- 本轮四模块定向用例：misc 38 / mainserver 29 / ops-toolkit 8 / control-plane 3 全部通过。

### 9.5 尚未做

- 控制面 API 鉴权（当前默认只绑定回环地址，由内网/网关控制访问；M2/控制面接入统一鉴权时补）。
- 强制切主审批流（`confirm=true` 二次确认 + 必填 reason + 审计；审批单据留到 M3 控制面编排）。
- 控制面触发 M3 发布状态机的自动推进（`/api/gm/release` 仍需人工调用 M1 控制面 API 完成单单元切主）。
- M2 版本化路由快照与登录网关动态归属；跨服 `cross_shard_lease` 纳入统一编排（M3）。
