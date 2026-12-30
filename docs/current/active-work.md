# 当前施工队列与唯一恢复入口（2026-12-30）

> 完整索引与状态表：`docs/plans/plan-active.md`。本文只给**下一步做什么**，不复制索引全部行。
> 完整性硬口径：`docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §1、§3。

## P0：当前 WIP（最多 2 条）

| 优先级 | 文档 | 状态 | 下一步（恢复入口） |
|---|---|---|---|
| P1（守门步骤 2） | `docs/plans/todo/m2-dynamic-route-snapshot-design-2026-12-24.md` | 🚧 进行中（2026-12-30）：`control_plane_unit_route` 表 + 控制面同事务写路由（路由写失败整事务回滚）；`ZoneRoute` 全字段替换与显式不可用态；`ControlPlaneRouteStore`/`JdbcControlPlaneRouteStore` 合并快照 + 启动期就绪断言；TTL/HELD/非 ACTIVE fail-closed；`/zones` 追加 `routeVersion/releaseGroup/minClient*` 与 `UPDATE_REQUIRED`；`/choose` 403 `CLIENT_VERSION_TOO_OLD` 与 503 `SERVICE_HELD`；loginserver 定向测试 85/0/0/0 通过 | 收尾：客户端请求带入 `clientAssetBuild` + 部署侧引导层 `Cache-Control: no-cache`；补全 L2 全量回归与 §4.1 静态守卫逐条核对；写收口证据并更新守门 §3 步骤 2 状态 |

- 守门 §3 步骤 0（外部测试基线）与步骤 1（S3 协议门禁 + 死路径清理）已完成——2026-12-30 收口 `archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md`，证据 `archive/reports/s3-protocol-gate-2026-12-30.md`（L2 5223/0/0/2，`scripts/verification-baseline.json` 已校准）。
- `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md`：P1/P2 三服真多进程验收已于 2026-12-29 通过（`ThreeGameServerMatchE2ETest` 1/0/0/0）；剩余 A6-3b 强制解散与路径 B 转「挂起/触发」，见 `docs/plans/plan-active.md` §三。
- `archive/plans/done/llm-context-cleanup-2026-12-29.md`：阶段 1–4 已完成并收口（证据 `archive/reports/llm-context-cleanup-2026-12-29.md`）；多会话协作按 worktree/分支隔离。

已收口：`archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md`（2026-12-30，证据 `archive/reports/s3-protocol-gate-2026-12-30.md`）；`archive/plans/done/llm-context-cleanup-2026-12-29.md` 阶段 1–4（2026-12-29，全量计数以 `scripts/verification-baseline.json` 为准）；`archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md` 工作项 1–6（2026-12-29，旧口径 5180/0/0/26，见 `archive/reports/external-integration-regression-2026-12-29.md`）；`archive/plans/done/room-refactor-plan-2026-12-27.md` P1–P6（2026-12-28）。

## P1：线性依赖链（禁止跳序 / 禁止并行抢跑）

| 顺序 | 文档 | 完成闸门（摘要） |
|---|---|---|
| 1（守门） | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` | §2 兼容项逐条清零，§4 静态与真依赖守卫全绿；步骤 0/1 已收口，**步骤 2（M2）为下一入口** |
| 2（已收口） | `archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md` | ✅ 2026-12-30：`proto/baseline/field-numbers.txt` + `ProtoValidator.validateBaseline` + 号段表登记 + `--check`/`/api/check` 共用；`enterByTicket`/`linkMode`/`RiskSnapshot` v1 同批删除（证据 `archive/reports/s3-protocol-gate-2026-12-30.md`） |
| 3（已收口） | `archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md` | ✅ 2026-12-29：真库/真 Redis 回归 5180/0/0/26（DB 0 静默跳过，旧口径见 `archive/reports/external-integration-regression-2026-12-29.md`）；当前默认全量基线见 `scripts/verification-baseline.json`；`real-db-tests` / `Assume` 红线清零归守门文档 §4 |
| 4（下一入口） | `docs/plans/todo/m2-dynamic-route-snapshot-design-2026-12-24.md` | `control_plane_unit_route` 与 `game_unit_lease` 同事务；`ZoneRoute` 全字段替换（含启动断言就绪）；`HELD`/TTL fail-closed；静态目录源删除 |
| 5 | `docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md` | 控制面认证 + `operator` 主体唯一；单一审批；状态机与审计只落库；一键回滚可执行；`release_group` 必填；按组 broadcast 隔离 |
| 6 | `docs/plans/todo/failure-recovery-mode-design-2026-12-27.md` | R1 `HELD` 快速拒绝（复用 M2/M3）→ R2 UNIT 接管 → R3 进程恢复 → R4 自动回切 → R5 混沌；策略失败 fail-closed |
| 7 | `docs/plans/todo/in-game-canary-layering-design-2026-12-24.md` | `LayerRouter` 替换 `CanaryRouter`；G5 `RULE_POOL` 只走 M2 控制面进程组；删除 C1/S4 |

长期主线：`docs/plans/todo/platform-refactor-plan.md`（placement/排空边界、C02/S02、T08）。

## 施工前必读

1. `docs/current/decisions.md`：确认要改的方向是否已有裁决，避免按过期设计施工。
2. `docs/current/verification.md`：确认验证命令、静态守卫与收口证据格式（协议门禁：`node scripts/check-proto-gate.mjs`）。
3. 需要历史背景时再按 `docs/current/architecture.md` §4 下钻；**不默认通读 `docs/plans/` 与已冻结的历史登记表**。
