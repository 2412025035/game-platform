# 现行架构与权威归属（2026-12-29）

> 本文只给「现行事实与权威来源」，不复制各设计正文；详细实现见文末链接。规则见 `docs/rules.md`。

## 1. 进程与权威

| 关注点 | 现行权威 | 说明 |
|---|---|---|
| 玩家归属 / 区服数据 | `game_unit_lease` + 资源库 `ZoneUnit.NodeId`（静态目录，M2 后仅由控制面快照取代） | M1 控制面排空/切主已落地；M2 实施后控制面快照为唯一权威，静态目录删除 |
| 控制面归属操作 | `control-plane` `PlacementControlController` + `misc.warzone.lease.PlacementControlService` | M1 已落地；**当前无认证**，`operator` 取 body / `X-Operator`；M3 必须改为认证主体 |
| 跨服分片控制 | `server-rpc` `JdbcShardLeaseStore`（`cross_shard_lease`） | 已有完整控制侧，`SELECT ... FOR UPDATE` + digest；与 `game_unit_lease` 不合并表，由 M3 同一发布状态机编排 |
| 登录选服 | `loginserver` `ResourceZoneDirectory` / `ZoneRoute` / `LoginController` | 当前 3 字段 `(zoneId, zoneUnitId, peer)`，读静态目录；M2 改为读版本化控制面快照并加 `minClientAsset`/`minClientVersion`/`HELD` |
| 房间 / 匹配承载 | `crossserver` `RoomUnit` / `MatchUnit`（purpose 中性 `room`/`match`） | 通用房间改造 P1–P6 已验收；`RoomManager` + `GamePlugins` 单一装配；语义化 RPC 带 `leaseEpoch` |
|  emperor 玩法装配 | `games/doudizhu-room`（含纯规则与 `DoudizhuPlugin`） | `games/doudizhu` 已并入删除；统一经 `GamePlugins` 注册 |
| 游戏服基础架构 | `mainserver` + 自有 `engine` | 无「选引擎」参数；`Extension` 按 yaml 逆序销毁；`ServerLauncher` 为唯一入口 |
| 客户端加载 | `client`（Vue + PixiJS）+ 固定引导页 / SW build 桶 | 方案 A（R0–R4 + A0–A6）已端到端生效；方案 B 外壳拆分未启动 |
| GM / 风控 | `gm`（Spring Boot）+ `gm-web` | 按组风控决策/快照已落地（P0–P5）；P6 边缘游戏网关待排期；发布接口 `GM_OPERATOR` 写 / `GM_VIEWER` 读 |

## 2. 一次跨服对局的真实链路（路径 A）

```
2_1 匹配 → mainserver.module.match.MatchFlowService → Redis ZSET 匹配队列 (misc.match.MatchQueueRedis)
  → match.found fanout → room.create(RoomCreateRequest) → crossserver.room.RoomUnit（RoomManager + RoomExecutor）
  → room.enter{leaseEpoch}（唯一进房入口；room.enterByTicket / linkMode 为待删死路径）
  → room.leave / room.ready / room.nextRound / room.gameCommand（均带 leaseEpoch，通用层不解析 3_*）
  → GameHandler 处理玩法命令 → 结算回写
```

- `room.command`、`DEFAULT_ROOM_TYPE`、`ddz-*` purpose、`games/doudizhu` 已一次性删除，不做兼容垫片。
- 协议变更走 S3 门禁（待实施）：字段号冻结、只追加、永不复用；内部 RPC 原子切换。
- `control_plane_unit_route` 表与 `HELD` 数据面字段**尚未落地**（当前代码无此表/字段）。

## 3. 测试与部署基线

- 默认 `mvn test` 连本机真库；缺配置 / 缺驱动 / 连库失败直接失败，不再 `Assume` 静默跳过；写入统一 `platform_test_*` 隔离库。
- 根目录全量回归已通过（2026-12-29，计数以 `scripts/verification-baseline.json` 为准）；三游戏服 + 控制面 + 真库/Redis 的跨服 P1/P2 真多进程验收已通过（2026-12-29），当前无 P0 WIP，下一入口为 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md`（见 `docs/current/active-work.md`）。
- 真实依赖证据报告：`archive/reports/cross-match-load-2026-12-27.md`、`archive/reports/cross-node-chaos-2026-12-27.md`；验收口径见 `docs/current/verification.md`。

## 4. 按需下钻

| 要做什么 | 打开 |
|---|---|
| 房间框架演化与历史设计 | `docs/plans/todo/room-framework-design-2026-12-17.md` |
| 通用房间改造的落地契约与验收 | `archive/plans/done/room-refactor-plan-2026-12-27.md` |
| 跨服匹配代码路径与历史审计 | `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md`（§12.5 已知限制、§12 实施记录；§8–§11 已归档至 `archive/module-docs/crossserver/cross-server-matchmaking-audit-and-plans-2026-12.md`） |
| 模块清单与「改什么读哪里」 | `docs/reference/development-index.md` |
| 数据库结构与初始化 | `docs/reference/database-schema.md`（入口；表清单按库在 `docs/reference/database/`） |
| 配置体系 / 运营参数 | `docs/reference/config-strategy.md`（入口 + 决策总表；分主题正文在 `docs/reference/config-strategy/`） |
| 使用 / 部署 / 排障手册 | `docs/reference/user-guide.md`（入口；正文在 `docs/reference/user-guide/`） |
