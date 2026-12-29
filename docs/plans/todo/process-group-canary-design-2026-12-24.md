# 控制面统一归属：服务端灰度设计（进程组目标形态）

> 日期：2026-12-24。
> 状态：**目标形态设计，已评审确认（2026-12-27）；分阶段实施（M1 已落地，M2/M3 待做）**。
> 评审记录（2026-12-27）：已评审确认，按推荐口径实施。确认项（§9 落地选型）：控制面独立轻量服务（不并入 gm）；权威库复用 `game_unit_lease`（M1 零 DDL，不新建库）；快照由 loginserver 定时按版本拉取（不做主动推送）；排空采用有界超时 + 踢人重连仅用于紧急回滚；`game_unit_lease` 与 `cross_shard_lease` 暂不合并表。
> 总纲：`docs/plans/todo/canary-release-master-plan-2026-12-24.md`（§2 策略选择器、§8 代码核查）。
> 关联：`docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md`（B1/B2/C1/C2）、`docs/plans/todo/in-game-canary-layering-design-2026-12-24.md`（`RULE_POOL` 前置）。

## 1. 目标形态一句话

**把「谁在哪个代次持有哪个区服单元、该单元跑哪个 release_group、客户端最低版本是什么」收拢到一个控制面，作为唯一权威；游戏服与登录网关退化为只执行路由快照与 `ownerEpoch` 栅栏的数据面。**

由此得到服务端灰度能力：
- 隔离边界是**进程组 × 区服单元**（一局三人天然同版本，不按账号哈希）；
- 放量是**声明式按区服渐进**（1 内部服 → 1 小服 → 5% → 25% → 50% → 100%）；
- 回滚是**控制面把归属与代次指回旧组**（秒级、可审计、不迁数据）。

## 2. 为什么需要控制面（当前三处权威的代价）

代码核查确认存在三处事实上的归属来源，但**控制侧成熟度不同**：游戏服单元归属只有手工 CLI、无服务化控制面；跨服分片已有 `JdbcShardLeaseStore` 控制侧（`SELECT ... FOR UPDATE`、`StateDigest`/`PreviousNodeId`），只是与游戏服单元尚未纳入同一发布状态机与观测口径（详见 `m3-unified-orchestration-design-2026-12-24.md` §2）。

| 位置 | 真实形态 | 问题 |
|---|---|---|
| `db/schema/05-resource.schema.sql:179-186,203-210` | `ZoneUnit.NodeId` + `nodeconfig` 静态配置；`ZoneRoute(zoneId, zoneUnitId, peer)`（`ZoneRoute.java:4-25`）无 group/epoch/version | 登录网关只读静态目录，**不读任何 lease**；切换要改资源库 + 游戏服重载 |
| `db/schema/06-resource.schema.sql:21-31` | `game_unit_lease`：`ZoneUnitId → OwnerNodeId(Integer)/OwnerEpoch/State/LeaseExpireAtMs`；无行 = 按静态 NodeId ACTIVE/epoch=1 | 当前**没有控制面写状态**，靠运维执行 `PlacementSwitchover`；`DrainCoordinator.java:277-280` 明确 flush 是全局的 |
| `db/schema/10-platform_warzone.schema.sql:245-259,280-294` | `cross_shard_lease`：`(Purpose,SnapshotVersion,GroupIndex) → OwnerNodeId(VARCHAR)/OwnerEpoch/State/TargetNodeId/StateDigest/PreviousNodeId` | 已有完整控制侧（`server-rpc/.../JdbcShardLeaseStore.java:23-80`、`gm/warzone/package-info.java:25`），与游戏服单元**尚未统一到同一发布状态机、审计与 `release_group` 观测**；`CrossServerHost.onDrain` 七步已实测，数据面仍由节点自驱执行 |

再叠加观测缺口：`MetricsRuntime.java:28-32` 公共标签只有 `application=game-server`，`release_group` 代码零实现；自建 Timer 无直方图桶算不了 P99。

**结论**：继续在静态目录上堆手工流程，只能做「物理隔离」，做不到「可控灰度」；必须引入控制面，且以**演进收敛**而非推翻重写的方式落地。

## 3. 控制面架构

```
                       ┌──────────────────────────────────────────────┐
                       │  控制面（唯一权威，不承载玩家流量）              │
                       │                                              │
  GM / 发布流水线 ─────►│ ① release_group 注册表                        │
                       │    groupId / buildDigest / configVersion /    │
                       │    minClientAsset / minClientVersion / state  │
                       │                                              │
                       │ ② unit_assignment 归属表（唯一写者）           │
                       │    zoneUnitId → releaseGroup + ownerPeer +    │
                       │    ownerEpoch + state + leaseExpireAtMs       │
                       │                                              │
                       │ ③ 发布状态机                                  │
                       │    prepare → canary(1→5→25→50%) → promote    │
                       │              ↘ rollback / abort              │
                       │                                              │
                       │ ④ 排空编排器                                  │
                       │    fence → drain → flush(unit) → digest →    │
                       │    epoch+1 → switch → verify                 │
                       │                                              │
                       │ ⑤ 路由快照发布（versioned snapshot）           │
                       └───────┬─────────────────────┬────────────────┘
                               │ 快照 + epoch         │ 指标/熔断
                    ┌──────────▼──────────┐   ┌───────▼────────┐
                    │ 数据面：loginserver  │   │ Prometheus /   │
                    │ 路由快照本地缓存     │   │ 按 release_group│
                    │ 版本化，过期 fail-closed│  │ 看板与熔断     │
                    └──────────┬──────────┘   └────────────────┘
                               │ ZoneRoute(zoneId, zoneUnitId, peer,
                               │   releaseGroup, ownerEpoch, minClientVersion)
                    ┌──────────▼──────────────────────────────────┐
                    │ 数据面：游戏服进程组（旧组 / 新组并存）         │
                    │ 只认 ownerEpoch + 本地 fence；不自行决定归属    │
                    │ PlacementRuntime + DRAIN_BARRIER + onDrain    │
                    └──────────────────────────────────────────────┘
```

### 3.1 唯一权威的边界

- **控制面独占写入**：`game_unit_lease` 与 `cross_shard_lease` 的状态迁移、`OwnerEpoch` 递增全部由控制面签发；游戏服与跨服节点只读并在本地执行 fence，不再自驱切主。
- **不强行合并两张表**：两者主键域不同（合服单元 vs 跨服分片），M1–M3 阶段先统一「写者 + 发布状态机 + epoch 签发 + 排空编排」， schema 可保持独立；是否合并为单表留到 M4 之后按运维需要决定。
- **控制面不在热路径**：登录与游戏服只读本地缓存的路由快照（带版本号与 TTL）；控制面宕机时快照可短时续用，超过 TTL **fail-closed**，绝不静默回落到默认 peer。
- **控制面不存玩家数据、不做规则裁决**：只管归属、版本门槛、发布状态与排空协调。

### 3.2 数据面契约变更

| 组件 | 现状 | 目标 |
|---|---|---|
| `ZoneRoute.java:4-25` | `(zoneId, zoneUnitId, peer)` | 追加 `releaseGroup`、`ownerEpoch`、`minClientVersion`、`routeVersion`；保留旧构造器兼容存量调用 |
| `ResourceZoneDirectory.java:29-110` | 60s 刷新资源库静态目录，失败保留旧值 | 增加 `ControlPlaneRouteSnapshot`：按版本拉取/订阅，失败在 TTL 内用旧值，超 TTL 返回不可用；保留 `allRoutesHavePeers()` 就绪检查 |
| `PlacementRuntime` / `LoginPlacementGate` | 缺行保持自裁已修（2026-12-22）；`decisionOf` 对无自裁记录缺行仍返回 `UNKNOWN→放行` | 区分「静态模式未启用」「快照未就绪」「权威删除单元」；动态模式下缺失归属 **fail-closed** |
| `DrainCoordinator.java:277-280` | `FlushAction.flush()` 全局刷库 | 改为 `flush(unitId)` 按单元刷；保留 `UserItemWriteGate.DRAIN_BARRIER` 等待在途写 |
| `CrossServerHost.onDrain`（`229-279`） | 节点自驱七步 + `StateDigest`/`PreviousNodeId` | 状态迁移由控制面授权；七步顺序与对账回退机制不变 |

## 4. 发布与回滚流程（带 epoch 栅栏）

### 4.1 准备阶段
1. 新 `release_group` 以独立目录/配置/端口启动（复用 `mainserver/docs/own-engine-deployment.md` §6（回滚约束）），上报 `buildDigest` 与健康状态。
2. 控制面登记 `releaseGroup`：`minClientAsset` / `minClientVersion`、配置版本、指标标签。
3. 检查兼容约束（§6）与按组观测就绪；未就绪禁止进入 canary。

### 4.2 单档放量（原子交接）
```
CP: 目标 unit 标记 DRAINING，冻结新登录进入旧组（fence）
旧组: DRAIN_BARRIER 拒新写 → 等在线对局自然结束 / evictAll（有界超时）
      → per-unit flush(unitId) → 计算 stateDigest → reportFlushed
CP: 校验 FLUSHED 与 digest（失败 → 停 MIGRATING，不下发切换，下轮重试）
CP: 原子写 unit_assignment：ownerGroup=新组, ownerPeer=新组peer,
    ownerEpoch=旧epoch+1, state=ACTIVE；写审计流水
CP: 发布新版本路由快照 → loginserver 刷新 → 新登录落新组
新组: 装载 unit、校验 digest → 开始接客
旧组: 快照过期 / 本地 fence 生效，彻底停止该 unit 的写与登录
```
**在线玩家**：不强制踢人；存量对局结束后重连按新路由落到新组（与 `onDrain` 七步一致）。

### 4.3 回滚
- **常规回滚**：控制面把目标 unit 的 `ownerGroup/ownerPeer` 指回旧组，`ownerEpoch` 再 +1，发布新快照；旧部署仍在，秒级生效。
- **故障强制回滚**：允许踢在线玩家重连；仅当 §6 兼容约束成立时才安全，否则「回滚 + 只读/停服对账」。
- **交接对账失败**：复用 `cross_shard_lease.PreviousNodeId` 的回退语义，控制面回退到原持有者并再次 +1 epoch。
- **熔断联动**：按 `release_group` 的错误率/崩溃/结算对账/P99 超阈值 → 控制面自动停止扩量，并（按策略）自动回滚一档。

## 5. 兼容约束（新旧组共存期硬要求）

| 维度 | 约束 |
|---|---|
| 存储 Schema | 只增列/兼容默认值；「扩展 → 双写兼容 → 迁移 → 收缩」，不做破坏性改表 |
| RPC / proto | 字段号与 cmd 冻结、只增不删；沿用 `ShardedCrossServerRouter` 的 `purpose/版本/ownerEpoch` 校验与 `NOT_OWNER` fence |
| cmd 协议 | 三步切换：双版本接收端先全量 → 发送端切换 → 清理（见 `proto/README.md`） |
| Redis 键与队列 | 同键空间编码兼容；改编码带版本前缀并双读 |
| 客户端版本 | 新组 unit 的 `minClientAsset`/`minClientVersion` 在登录期拦截旧客户端并提示更新；与 W1 资源组对齐 |
| 广播隔离 | `ReloadBroadcast.java:18,211-232` 取 `nodeconfig` 全表，多组并存时会互收 `reload_config`，需按 `release_group` 过滤 |

## 6. 观测与熔断

按 `MetricsRuntime.java:28-32` 既有设计（公共标签只挂 `application`，多服由 Prometheus `instance` 区分），**优先在抓取侧标签加入 `release_group`**（见 `deploy/monitoring/targets/game-server.yml` 与 M3 施工设计 §4.2），仅在需要进程内动态切组时才扩展 `MetricsRuntime` 公共标签；Grafana 看板按组对比：

| 指标 | 熔断建议 |
|---|---|
| 进程崩溃 / OOM | > 0 立即停止扩量并回滚 |
| 登录失败率、`NOT_OWNER` 异常率 | 显著高于旧组 → 停扩量 |
| 房间异常结束率 / 结算失败率 / 对账差异 | > 0 立即回滚 |
| P99 消息延迟（补直方图桶）、CPU/内存、DB/Redis 错误率 | 相对旧组超阈值 → 停扩量 |
| 排空耗时、`FLUSHED` 失败、digest 不一致 | 超时或不一致 → 停止后续切换并回退 |

## 7. 从现有代码演进的四阶段（不推翻重写）

| 阶段 | 内容 | 验收 | 回滚方式 |
|---|---|---|---|
| **M0（零代码，今天可做）** | `canary:<组>` 区服标签 + 手工调整 `ZoneUnit.NodeId`/`nodeconfig`，独立部署新进程组实现物理隔离 | 新旧组同时在线、两组永不混桌；放量只走 1 内部服 → 1 小服 → 少量区服 | 改回 `NodeId`/`nodeconfig` |
| **M1（控制面接管写权）** | 建控制面服务，**成为 `game_unit_lease` 唯一写者**；`DrainCoordinator.flush` 改按单元；`LoginPlacementGate`/`PlacementRuntime` 区分「未启用/未就绪/权威删除」 | `FLUSHED` 后无残留写；缺失归属 fail-closed；无控制面自驱切主 | 控制面停止写行 → 退回静态 `NodeId` 语义 |
| **M2（动态路由快照）** | 控制面发布 versioned 路由快照；loginserver 改读快照，`ZoneRoute` 扩展 `releaseGroup/ownerEpoch/minClientVersion`；登录期版本门槛生效 | 改一次归属全链路 60s 内一致；控制面失联超 TTL fail-closed；旧客户端被挡在新组门外 | 快照切回静态目录源 |
| **M3（统一编排与自动化）** | `cross_shard_lease` 已有控制侧纳入同一控制面发布状态机（共享 `release_group`、epoch 签发与审计；不重建、不合表），`MetricsRuntime` 保持只挂 `application`、优先在抓取侧加 `release_group` 标签 + 补 P99 直方图；加 GM 控制面板与按组熔断 | 声明式按区服渐进 1→5→25→50→100%，含一次自动熔断与强制回滚演练；`release_group` 看板一页可见 | 状态机回退一档；紧急时切回 M2 静态源 |

> M1–M3 **不重写游戏服规则、不改协议线格式**；`game_unit_lease` 无行即静态归属的设计（`06-resource.schema.sql:13-14`）天然保证每一阶段可独立回退。

## 8. 与客户端 / 游戏内分层的关系

- 控制面 `releaseGroup.minClientAsset` 与 W1 资源组在登录期对齐；A0–A6 打通后，客户端按 build 桶加载，不会旧壳进新规则服。
- 游戏内分层 `scope=RULE_POOL` 的 `prerequisite` = **本控制面 M2 就绪**；C1 匹配池加 group 仅作「同服内按账号细分」的备选，非必要不做。
- 推荐放量顺序：**客户端资源 → 控制面进程组规则 → 游戏内参数/入口**。

## 9. 待评审的落地选型（不阻塞目标形态）

| 议题 | 推荐 | 备选 |
|---|---|---|
| 控制面部署位置 | 独立轻量服务（不承载玩家流量） | 并入 `gm`（省运维，但把发布控制与运营后台耦合） |
| 权威库 | 复用资源库的 `game_unit_lease`（M1 零 DDL） | 新建 `control_plane` 库（更干净，需跨库事务/双写） |
| 快照分发 | loginserver 定时按版本拉取（复用现有 60s 缓存刷新） | 控制面主动推送（更快，需保证顺序与断线重连） |
| 排空超时策略 | 有界超时 + 踢人重连仅用于紧急回滚 | 无限等待（会导致灰度卡死） |
