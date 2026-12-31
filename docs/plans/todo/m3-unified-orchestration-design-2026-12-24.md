# M3 施工设计：统一编排、发布状态机与按组熔断

> 日期：2026-12-24。
> 状态：**已评审确认（2026-12-27）；部分实施：§4.2 服务端 `release_group` 维度统计（§9）、§3 统一发布状态机（GM 侧，§10）与 M1 控制面 `game_unit_lease` 排空/切主（见 M1 文档 §9）已落地；M2 路由快照、发布状态机到 M1 控制面的自动编排、§4.3 自动熔断与 §4.4 GM 发布面板页面未实施**。
> 评审记录（2026-12-27）：已评审确认，按推荐口径实施。确认项：继续统一编排（M1/M2 接入、§4.3 自动熔断只做停扩量+回滚、§4.4 GM 面板、P99 直方图桶、控制面表入库、看板一键回滚）；承接原 M1 遗留（控制面 API 鉴权、强切审批流）与原 S1 遗留（M1 自动熔断）；不合并两张 lease 表、不重写 `CrossServerHost.onDrain`、不改线格式与游戏规则、回滚不自动清数据。
> 总纲：`docs/plans/todo/canary-release-master-plan-2026-12-24.md` §5、§8。
> 目标形态：`docs/plans/todo/process-group-canary-design-2026-12-24.md` §3、§7。
> 前置：M1（`archive/plans/done/m1-control-plane-drain-design-2026-12-24.md`）已落地；M2（`archive/plans/done/m2-dynamic-route-snapshot-design-2026-12-24.md`）**已收口（2026-12-31）**。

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

> 实施进度：状态机、持久化、审计与 GM 接口已按本节在 GM 侧落地（2026-12-27），见 §10；
> 每次切换单元/分片复用 M1 时序与 `JdbcShardLeaseStore` digest 的数据面编排尚未接入。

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

## 9. 实施记录：服务端 release_group 维度统计（2026-12-27）

本轮只落地 §4.2「服务端 `release_group` 维度统计」相关闭环（指标标签 → 监控看板/告警 → GM 看板聚合），
不涉及 §3 统一发布状态机、§4.3 控制面自动熔断与 §5 控制面编排。

### 9.1 指标侧（mainserver）

- `MetricsConfig`：新增可选 `releaseGroup` 字段与配置键
  `-Dcom.zyd.game.metrics.releaseGroup` / XML `MetricsReleaseGroup`；空串 = 不输出标签（旧 series 不变），
  非空时必须匹配 `[A-Za-z0-9_.-]{1,32}`（与登录/客户端/GM 组名口径一致），非法值启动期失败并指名配置项。
  进程启动时固定，同进程换组需重启（符合「进程组 × 区服单元」边界）。
- `MetricsRuntime`：配置了 `releaseGroup` 时在 `application` 之外追加 `release_group` 公共标签（业务指标与 JVM 指标全覆盖）；
  启动日志带 `release_group=...`；新增 `releaseGroup()` 读取口。
- 测试：`MetricsConfigTest` 增补默认空、系统属性裁剪、非法值拒绝；`MetricsHttpServerTest` 验证默认不输出标签、
  配置后业务/JVM 指标均带 `release_group`。

### 9.2 监控与告警（deploy/monitoring）

- `targets/game-server.yml`：默认 target 增加 `cluster: local` 与 `release_group: default`，并给出同机多组
  （独立 metrics 端口 + 独立 `release_group`）的示例；抓取侧标签为主，进程侧同名标签会被 Prometheus 重命名为
  `exported_release_group`。
- `prometheus.yml` 注释说明 `release_group` 来源；`README.md` 新增 §2.1「服务端 release_group 维度」。
- `alert-rules.yml` 新增 `game-server-release-group` 规则组：按组全部不可达（`min by (release_group)(up)==0`）、
  背压拒绝比例 > 5%、RPC 失败比例 > 5%、配置刷新失败 > 0。
- 新增 `grafana/dashboards/game-server-release-groups.json`：按 `release_group` 对比存活、会话、入站帧、
  拒绝比例、平均请求耗时、RPC 调用/失败、配置刷新失败、堆使用率、进程运行时长。

### 9.3 GM 灰度看板聚合（serverReleaseGroups）

- `CanaryDashboardProperties` 新增 `gm.canary.prometheus-url`（默认空，不阻塞启动）。
- 新增 `ServerReleaseMetricsFetcher` 与 `PrometheusServerReleaseMetricsFetcher`：通过 Prometheus
  `/api/v1/query` 按 `release_group` 聚合 `count/sum by (release_group)`、会话、窗口 `increase` 的入站帧/拒绝/
  RPC 调用/失败/配置刷新失败与平均请求耗时（`rate(sum)/rate(count)`，无直方图桶，**不是 P99**）；
  未配置/超时/非 2xx/`status!=success` 一律降级为空列表 + 错误说明，不抛异常；缺失标签的序列归入 `unknown`。
- `CanaryDashboardService`：`serverReleaseGroups` 由占位替换为真实 `ServerReleaseSection`
  （`enabled/error/groups/note`），`ServerReleaseGroupStats` 含实例存活、会话、窗口计数、拒绝率、RPC 失败率与平均耗时；
  Prometheus 异常时该区块降级不影响看板其余区块。
- `rollbackActions` 的 server 维度仍为不可执行：服务端按组统计已接入，但一键回滚需 M1 控制面/发布编排。
- `gm-web` `CanaryDashboardView.vue` 增加服务端发布组表格（中英文文案同步），非 `GM_OPERATOR` 不显示写操作。
- 测试：新增 `PrometheusServerReleaseMetricsFetcherTest`（5 条：向量解析/未知标签/错误状态/本地 HTTP stub 聚合与窗口传参/未配置与 HTTP 500 降级）；
  `CanaryDashboardControllerTest` 增补服务端区块汇总与异常降级（共 7 条）。

### 9.4 验证与剩余

- 验证：mainserver `MetricsConfigTest` + `MetricsHttpServerTest` 14 条通过；gm `PrometheusServerReleaseMetricsFetcherTest` +
  `CanaryDashboardControllerTest` + `AssetReleaseStoreTest` + `GmApplicationTest` 48 条通过；gm-web `vite build` 通过。
- 剩余未实施：§3 统一发布状态机与 `PREPARE→CANARY→STEP→PROMOTE→DONE/ROLLBACK`；§4.3 自动熔断闭环
  （当前仅看板 + 告警，不自动停扩量/回滚）；§5 控制面编排与 GM 发布控制面板；P99（当前关键请求只有 Timer 的
  sum/count 平均值，未补 histogram 桶）；`release_group` 运行时切换（当前启动固定）。

## 10. 实施记录：统一发布状态机（2026-12-27）

本轮落地 §3 的状态机内核、持久化、审计与 GM 接口（§6 的 `ReleaseStateMachineTest` / `GmReleaseControllerTest`）。
**未接入数据面编排**：M1 的 `game_unit_lease` 排空/切主与 `JdbcShardLeaseStore` 的 digest 交接尚未落地，
状态机只决定「应切哪些目标」并记录逻辑代次与审计，不伪造数据面已切换；§4.3 自动熔断与 §4.4 GM 页面仍待做。

### 10.1 模块与持久化（gm `com.zyd.game.gm.release`）

- 迁移内核 `ReleaseStateMachine`（纯函数）：`PREPARE → CANARY → STEP(5%→25%→50%) → PROMOTE → DONE`，
  `CANARY/STEP/PROMOTE → ABORT`，`PREPARE/CANARY/STEP/PROMOTE/ABORT → ROLLBACK`；`DONE` / `ROLLBACK` 为终态；
  非法跃迁抛 `ReleaseTransitionException`，服务层映射为 `409 ILLEGAL_TRANSITION`。
- 档位：`stepIndex` 0=未扩量、1/2/3=5%/25%/50%、4=全量（100%）。`CANARY` 切前 `min(2, 目标数)` 个目标
  （口径 1 内部服 + 1 小服）；`STEP` 目标数 = `max(已切数, ceil(total × percent%))`（至少 1），逐档不回落；
  `PROMOTE` 要求已完成 50% 档（`409 STEP_LADDER_NOT_COMPLETE`）并切全量；STEP 在最后一档再调用返回
  `409 STEP_EXHAUSTED`。
- 回滚：按已切顺序的**逆序**逐目标写审计（单元逆序后分片逆序），每个目标逻辑代次 +1，
  回滚后清空已切清单；`ABORT`/`ROLLBACK`/紧急强切要求 `reason` 非空（`400 REASON_REQUIRED`）。
- 紧急强切 `FORCE_HANDOFF`（§4.4）：仅在 `CANARY/STEP/PROMOTE` 允许，必须 `confirm=true`
  （`400 CONFIRM_REQUIRED`）+ 必填 reason；记一条 `FORCE_HANDOFF` 审计并 +1 逻辑代次，
  目标若在已登记清单且未切则计入已切清单。
- 持久化 `FileReleaseStore`：`{root}/releases.json`（全部发布状态，临时文件原子替换）+
  `{root}/release-audit.jsonl`（只追加审计流水）。字段对齐 §4.1 的 `release_state` / `release_audit`
  （`releaseId / unitOrShard / fromOwner / toOwner / fromEpoch / toEpoch / action / operator / reason / ts`），
  重启后可续跑；当前 M1 控制面服务未落地，先落在 GM 本地持久目录，后续迁到控制面库表时状态机不变。
- 审计：每个动作写汇总行（`unitOrShard="*"`），目标切换/回滚再写逐目标明细
  （`unit:<id>` / `shard:<purpose/version/group>`），`fromOwner/toOwner` 区分旧组（`previousGroup`，缺省 `default`）
  与新 `releaseGroup`；`operator` 只来自认证会话。

### 10.2 GM 接口与权限

- 接口（`ReleaseController`，`/api/gm/release`）：

| 方法 | 路径 | 角色 | 作用 |
|---|---|---|---|
| GET | `/api/gm/release` | `GM_VIEWER` | 发布列表 |
| GET | `/api/gm/release/{id}` | `GM_VIEWER` | 详情 + `stepPercent` + `allowedActions` + 审计流水 |
| POST | `/api/gm/release` | `GM_OPERATOR` | 创建发布（进入 `PREPARE`，可同时登记 `targetUnits` / `targetShards`） |
| POST | `/api/gm/release/{id}/targets` | `GM_OPERATOR` | 仅 `PREPARE` 可登记/覆盖目标清单 |
| POST | `/api/gm/release/{id}/canary` | `GM_OPERATOR` | `PREPARE → CANARY` |
| POST | `/api/gm/release/{id}/step` | `GM_OPERATOR` | `CANARY → STEP` / 下一档 |
| POST | `/api/gm/release/{id}/promote` | `GM_OPERATOR` | `STEP → PROMOTE`（全量） |
| POST | `/api/gm/release/{id}/complete` | `GM_OPERATOR` | `PROMOTE → DONE` |
| POST | `/api/gm/release/{id}/abort` | `GM_OPERATOR` | 停止扩量（reason 必填） |
| POST | `/api/gm/release/{id}/rollback` | `GM_OPERATOR` | 逆序指回旧组（reason 必填） |
| POST | `/api/gm/release/{id}/force-handoff` | `GM_OPERATOR` | 紧急强切（`confirm=true` + reason 必填） |

- 权限：`GmSecurityConfig` 在 `/api/**` 只读规则之前显式声明
  `POST /api/gm/release/** → GM_OPERATOR`；读走 `GM_VIEWER`；匿名 401 / 只读 403。
- 配置：`gm.release.enabled=false` 默认关闭（关闭时路径 404），开启后 `gm.release.root` 必填
  （环境变量 `GM_RELEASE_ENABLED` / `GM_RELEASE_ROOT`）；`application.yml` 已补注释模板。
- 校验：组名 `[A-Za-z0-9_.-]{1,32}`、单元 id 正整数并去重、分片 `[A-Za-z0-9_.:/-]{1,128}` 并去重；
  同 `releaseGroup` 仍有未结束发布时拒绝（`409 DUPLICATE_RELEASE_GROUP`）；`releaseGroup != previousGroup`。

### 10.3 测试与验证

- `ReleaseStateMachineTest`（10 条）：全路径 `PREPARE→CANARY→STEP×3→PROMOTE→DONE` 与档位目标数、
  各阶段非法跃迁拒绝、`STEP_EXHAUSTED` / `STEP_LADDER_NOT_COMPLETE`、`ABORT→ROLLBACK` 逆序与审计字段、
  `PREPARE` 直接取消、目标登记与去重、跨 store 实例重启续跑、紧急强切二次确认/原因/操作者。
- `GmReleaseControllerTest`（5 条）：会话操作员写入审计、匿名拒绝、ABORT/ROLLBACK 必填原因、
  紧急强切确认与原因、缺发布/缺请求体。
- `GmApplicationTest` 增补 1 条：发布接口未认证 401、只读 403、默认关闭时操作员 404（GET/POST）。
- 全量 `gm` 回归：514 条 / 0 失败 / 0 错误 / 42 跳过（DB 集成用例按约定跳过）；本轮新增 16 条通过。

### 10.4 剩余

- 数据面编排：M1 控制面（`control-plane` `/control/units/**` 与 `PlacementLeaseStore`）已落地；
  仍需把 `startCanary/step/promote/rollback` 自动驱动 `begin-drain → FLUSHED → complete-handoff(epoch+1)`，
  并接入 M2 路由快照及 `JdbcShardLeaseStore` 的 `MIGRATING → reportFlushed(digest) → ACTIVE`。
- §4.3 自动熔断（按 `release_group` 指标自动停扩量/回滚；当前仅看板 + 告警，不自动动作）。
- §4.4 GM 发布控制面板页面（后端接口与 `allowedActions` 已就绪，gm-web 页面未做）。
- 控制面表迁移：`release_state` / `release_audit` 入库（当前为 GM 本地文件，字段已对齐）。
- 服务端维度一键回滚接入灰度看板 `rollbackActions`（当前仍为 `executable=false`，需先完成控制面编排）。
