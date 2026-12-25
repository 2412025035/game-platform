# M3 施工设计：统一编排、发布状态机与按组熔断

> 日期：2026-12-24。
> 状态：**施工设计，待评审；未实施**。
> 总纲：`docs/plans/todo/canary-release-master-plan-2026-12-24.md` §5、§8。
> 目标形态：`docs/plans/todo/process-group-canary-design-2026-12-24.md` §3、§7。
> 前置：M1（`m1-control-plane-drain-design-2026-12-24.md`）、M2（`m2-dynamic-route-snapshot-design-2026-12-24.md`）已落地。

## 1. M3 的目标与非目标

**目标**：把 M1 的 `game_unit_lease` 单元归属与已有的跨服控制面（`cross_shard_lease` / `JdbcShardLeaseStore`）纳入**同一发布状态机、同一审计与同一 `release_group` 观测/熔断闭环**，提供声明式按区服渐进放量与一键回滚。

**非目标**：
- 不合并 `game_unit_lease` 与 `cross_shard_lease` 两张表（主键域不同，见 §2）；
- 不重建 `CrossServerHost.onDrain` 七步排空（已实测固化）；
- 不改协议线格式、不重写游戏服规则。

## 2. 现有代码事实（重要修正）

核查后确认「跨服侧完全没有控制面」的说法**不准确**，真实分工是：

| 侧 | 控制面现状 | 数据面现状 |
|---|---|---|
| 游戏服单元 `game_unit_lease` | **无服务化控制面**：只有 `ops-toolkit/.../PlacementSwitchover.java` 手工 CLI（M1 补齐） | `LeaseAwarePlacementSource` / `PlacementRuntime` / `DrainCoordinator` |
| 跨服分片 `cross_shard_lease` | **已有完整控制侧**：`server-rpc/.../JdbcShardLeaseStore.java:23-80` 用 `SELECT ... FOR UPDATE` 串行化，`cross_placement_group` 决定指派，`StateDigest` / `PreviousNodeId` 支持对账与回退；`gm/.../warzone/package-info.java:25` 明确「GM 侧不会出现第二份状态」 | `crossserver/.../LeaseRegistry.java:17`（本地视图，不权威）、`CrossShardCoordinator`、`CrossServerHost.onDrain`（`229-279` 七步） |

**因此 M3 的本质**：不是给跨服再造控制面，而是让**同一个控制面服务**同时协调两类归属、共享 `release_group` 与发布状态机、并把指标统一到 `release_group` 维度。

## 3. 统一发布状态机

```
                  ┌───────────────────────────────────────────────┐
                  │  Release（一次发布 = 一个 release_group）        │
                  │  id / build / configVersion / minClient* /      │
                  │  targetUnits[] / targetShards[] / state         │
                  └──────────────────┬────────────────────────────┘
                                     │
    PREPARE ──► CANARY ──► STEP(5%→25%→50%) ──► PROMOTE ──► DONE
       │          │              │                  │
       │          └──► ABORT ◄───┴──────────────────┘
       │                 │  （熔断 / 人工停扩量）
       └──► ROLLBACK ◄────┘  （按已发布单元逆序切回旧组）
```

| 状态 | 含义 | 允许动作 |
|---|---|---|
| `PREPARE` | 新进程组已启动、兼容性检查与观测就绪已确认 | 登记单元清单、进入 `CANARY` |
| `CANARY` | 1 内部服 + 1 小服已切到新组 | 观测达标 → `STEP`；异常 → `ROLLBACK` |
| `STEP` | 按档位扩展（5%→25%→50%→100%，按活跃度分层抽样，避开大 R 集中服） | 逐单元重复 M1 时序；每档重新评估 |
| `PROMOTE` | 全量单元在新组，旧组保持待命一段观察窗 | `DONE` 或 `ROLLBACK` |
| `DONE` | 发布完成；旧组进入可下线窗口 | 保留旧部署至观察窗结束 |
| `ROLLBACK` / `ABORT` | 停止扩量并把已切单元指回旧组（epoch+1） | 全程写审计流水 |

**每次切换一个单元**复用 M1 的标准时序：`begin-drain → DRAINING → flush(unit) → FLUSHED → complete-handoff（epoch+1）+ 版本化路由快照 routeVersion+1`。跨服分片则复用 `JdbcShardLeaseStore` 的 `MIGRATING → reportFlushed(key, epoch, digest) → 新主校验 digest → ACTIVE`，两者由同一 Release 状态机编排，不互相改写对方的状态列。

## 4. 四项具体改动

### 4.1 控制面统一编排器（复用 M1 服务 + `JdbcShardLeaseStore`）

- 控制面服务在 M1 的 `PlacementLeaseStore` 之外，注入 `ShardLeaseStore`（`server-rpc` 已有接口），用同一个 `release_group` 标记两类切换的目标版本。
- `cross_shard_lease` **不新增字段**：通过目标节点的部署组（`cross_node_registry` 的 `NodeId` 归属哪个 `release_group`）建立关联；`StateDigest` / `PreviousNodeId` 沿用既有对账与回退语义。
- 发布状态机持久化到控制面表 `release_state`（`id / groupId / state / stepIndex / targetUnitsJson / targetShardsJson / operator / ts`），重启后可续跑或安全中止；**不把状态藏在进程内存**。
- 所有写操作同一审计表 `release_audit`（结合 M1 的 `audit_log`），字段含 `releaseId / unitOrShard / fromOwner / toOwner / fromEpoch / toEpoch / action / operator / reason / ts`。

### 4.2 `release_group` 指标标签与按组看板

当前事实：`MetricsRuntime.java:28-32,57` 公共标签**只有 `application=game-server`**，注释明确「多服由 Prometheus 的 `instance` 区分，不把 nodeId/zoneId 做成标签，后续在抓取配置加 cluster/zone 标签，不改指标代码」；`deploy/monitoring/targets/game-server.yml:9-11` 只有静态 `env/zone`；看板按 `instance` 聚合。

**M3 采用「抓取侧标签优先」以尊重现有设计意图**：
- `deploy/monitoring/targets/game-server.yml` 每个 target 增加 `release_group` 与 `cluster` 标签（file_sd 自动重读，30s 生效，零代码改动）；
- 若需要进程内动态切换组标签（同进程换组），才在 `MetricsConfig` / `MetricsRuntime` 增加可选 `releaseGroup` 公共标签（默认空，不破坏现有 series）；
- 补 P99：现有自建 Timer 无直方图桶（`deploy/monitoring/README.md:69`），为关键消息路径补 Micrometer `Timer` + histogram，或在 Prometheus 侧用 `histogram_quantile` 聚合已有 bucket；
- 新增 Grafana 看板：按 `release_group` 对比旧组 vs 新组的错误率、崩溃/OOM、`NOT_OWNER`、房间异常结束率、结算失败率、对账差异、P99 延迟、排空耗时、`FLUSHED` 失败次数。

### 4.3 自动熔断闭环

控制面消费 Prometheus（或 GM 聚合指标）按 `release_group` 评估：

| 指标 | 阈值建议 | 动作 |
|---|---|---|
| 进程崩溃 / OOM | > 0 | 立即停止扩量 + 自动 `ROLLBACK` 本档 |
| 结算失败 / 对账差异 | > 0 | 立即 `ROLLBACK` + 只读/停服对账 |
| 登录失败率、`NOT_OWNER` 异常率 | 显著高于旧组（如 > 旧组 + 2× 且样本足够） | 停止扩量，人工确认 |
| 房间异常结束率、P99 延迟、DB/Redis 错误率 | 相对旧组超阈值 | 停止扩量 |
| 排空超时、`FLUSHED` 失败、digest 不一致 | 任一次 | 停止后续切换，按 M1 失败语义保持 fence |

熔断动作**只停止扩量 + 路由切回旧组，不自动清数据**；自动回滚需满足 §5 兼容约束，否则降级为「停止扩量 + 告警，人工对账」。

### 4.4 GM 控制面板（与既有 GM 页面共存）

- 在 GM 增加「服务端发布」视图：展示 Release 状态机当前档位、新旧 `release_group` 对比指标、已切/待切单元清单、审计流水、一键「停止扩量 / 回滚上一档 / 紧急强切」。
- 与 `AssetReleaseView.vue`（客户端资源矩阵）并列，两者同属"发布控制"但操作对象不同；**权限收口**：`GmSecurityConfig.java:49-51,273-274` 之前暴露了 `/api/gm/asset-release/promote` 落在 `ROLE_VIEWER` 的问题，M3 的发布接口与客户端 promote 统一要求 `GM_OPERATOR` 且写审计。
- 紧急强切（`FORCE_HANDOFF`）需二次确认 + 必填 reason + 操作者审计，与 M1 的 CLI 紧急入口口径一致。

## 5. 兼容约束（新旧组共存期硬要求）

沿用 `process-group-canary-design` §5，并强调 M3 的自动化前提：

| 维度 | 约束 |
|---|---|
| 存储 Schema | 只增列/兼容默认值；「扩展 → 双写兼容 → 迁移 → 收缩」 |
| RPC / proto | 字段号与 cmd 冻结；沿用 `ShardedCrossServerRouter` 的 `purpose/版本/ownerEpoch` 校验与 `NOT_OWNER` fence |
| cmd 协议 | 双版本接收端先全量 → 发送端切换 → 清理 |
| Redis 键与队列 | 同键空间编码兼容；改编码带版本前缀并双读 |
| 客户端版本 | M2 的 `minClientAsset` / `minClientVersion` 在登录期生效；**A0–A6 未落地前不启用 `minClientAsset`** |
| 广播隔离 | `ReloadBroadcast.java:18,211-232` 按 `nodeconfig` 全表广播 `reload_config`，多组并存需按 `release_group` 过滤 |

## 6. 测试清单（确定性）

| 用例 | 验证 |
|---|---|
| `ReleaseStateMachineTest`（新） | `PREPARE→CANARY→STEP→PROMOTE→DONE` 与 `ABORT/ROLLBACK` 全路径；非法跃迁拒绝 |
| `ControlPlaneOrchestratorTest`（新） | 单单元切换复用 M1 时序；失败保持 fence、不上报 `FLUSHED`；跨服分片走 `JdbcShardLeaseStore` 的 digest 语义 |
| `ReleaseMetricsTest` / 看板校验 | `release_group` 标签按组区分；熔断阈值触发停扩量与回滚（不自动清数据） |
| `GmReleaseControllerTest`（新） | 权限要求 `GM_OPERATOR`；审计流水完整 |
| 回归 | M1/M2 全部用例 + `mainserver` / `crossserver` / `loginserver` 全量回归 |

## 7. 风险与边界

1. **两套归属仍非单表**：M3 统一的是**写者、状态机、审计、观测**，不是 schema；`game_unit_lease` 与 `cross_shard_lease` 的主键域不同，合并表只会制造跨库事务，收益低。
2. **熔断数据来源**：指标采集有 scrape 延迟（默认 file_sd 30s + scrape 周期），自动熔断不能替代 M1 的 epoch 栅栏；熔断只做"停止扩量 + 回滚"，数据一致性仍由 epoch/digest 保证。
3. **`release_group` 标签与端口**：同机多组并存时每个进程组必须有独立 metrics 端口（`own-engine-deployment.md:659-685`），否则 Prometheus target 冲突导致标签错挂。
4. **默认不自动清数据**：所有回滚路径都不迁数据、不删表；对账不一致时停服/只读，由人工确认。

## 8. 验收标准

- 声明式按区服渐进 1 内部服 → 1 小服 → 5% → 25% → 50% → 100%，每一步都有按 `release_group` 的指标证据；
- 含一次自动熔断演练（超阈值停扩量 + 回滚上一档）与一次强制回滚演练；
- `game_unit_lease` 与 `cross_shard_lease` 的切换都可在同一个 GM 页面看到状态、审计与对账结果；
- GM 发布接口与客户端 promote 接口均要求 `GM_OPERATOR`，无 `ROLE_VIEWER` 越权；
- 全部相关单测与相关模块回归全绿。
