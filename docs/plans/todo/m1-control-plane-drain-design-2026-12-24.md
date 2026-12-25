# M1 施工设计：控制面接管写权与按单元排空

> 日期：2026-12-24。
> 状态：**施工设计，待评审；未实施**。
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
