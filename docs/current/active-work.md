# 当前施工队列与唯一恢复入口（2026-12-29）

> 完整索引与状态表：`docs/plans/plan-active.md`。本文只给**下一步做什么**，不复制索引全部行。
> 完整性硬口径：`docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §1、§3。

## P0：当前 WIP（最多 2 条）

当前无进行中的 P0 WIP。下一施工入口为下方 P1 线性链第 1 项 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md`（守门，不得跳序并行）。

- `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md`：P1/P2 三服真多进程验收已于 2026-12-29 通过（`ThreeGameServerMatchE2ETest` 1/0/0/0，证据 `archive/reports/llm-context-cleanup-2026-12-29.md` §2.2）；剩余 A6-3b 强制解散与路径 B 转「挂起/触发」，见 `docs/plans/plan-active.md` §三。
- `archive/plans/done/llm-context-cleanup-2026-12-29.md`：阶段 1–4 已完成并收口（证据 `archive/reports/llm-context-cleanup-2026-12-29.md`）；多会话协作按 worktree/分支隔离。

已收口：`archive/plans/done/llm-context-cleanup-2026-12-29.md` 阶段 1–4（2026-12-29，全量计数以 `scripts/verification-baseline.json` 为准）；`archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md` 工作项 1–6（2026-12-29，旧口径 5180/0/0/26，见 `archive/reports/external-integration-regression-2026-12-29.md`）；`archive/plans/done/room-refactor-plan-2026-12-27.md` P1–P6（2026-12-28）。

## P1：线性依赖链（禁止跳序 / 禁止并行抢跑）

| 顺序 | 文档 | 完成闸门（摘要） |
|---|---|---|
| 1（守门） | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` | §2 兼容项逐条清零，§4 静态与真依赖守卫全绿 |
| 2 | `docs/plans/todo/s3-protocol-evolution-gate-design-2026-12-25.md` | 在当前唯一 `.proto` 上生成基线；删/改号/改类型/复用在命令行与 `/api/check` 均被拒 |
| 3（已收口） | `archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md` | ✅ 2026-12-29：真库/真 Redis 回归 5180/0/0/26（DB 0 静默跳过，旧口径见 `archive/reports/external-integration-regression-2026-12-29.md`）；当前默认全量基线见 `scripts/verification-baseline.json`；`real-db-tests` / `Assume` 红线清零归守门文档 §4 |
| 4 | `docs/plans/todo/m2-dynamic-route-snapshot-design-2026-12-24.md` | `control_plane_unit_route` 与 `game_unit_lease` 同事务；`ZoneRoute` 全字段替换；启动断言就绪；`HELD`/TTL fail-closed；静态目录源删除 |
| 5 | `docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md` | 控制面认证 + `operator` 主体唯一；单一审批；状态机与审计只落库；一键回滚可执行；`release_group` 必填；按组 broadcast 隔离 |
| 6 | `docs/plans/todo/failure-recovery-mode-design-2026-12-27.md` | R1 `HELD` 快速拒绝（复用 M2/M3）→ R2 UNIT 接管 → R3 进程恢复 → R4 自动回切 → R5 混沌；策略失败 fail-closed |
| 7 | `docs/plans/todo/in-game-canary-layering-design-2026-12-24.md` | `LayerRouter` 替换 `CanaryRouter`；G5 `RULE_POOL` 只走 M2 控制面进程组；删除 C1/S4 |

长期主线：`docs/plans/todo/platform-refactor-plan.md`（placement/排空边界、C02/S02、T08）。

## 施工前必读

1. `docs/current/decisions.md`：确认要改的方向是否已有裁决，避免按过期设计施工。
2. `docs/current/verification.md`：确认验证命令、静态守卫与收口证据格式。
3. 需要历史背景时再按 `docs/current/architecture.md` §4 下钻；**不默认通读 `docs/plans/` 与已冻结的历史登记表**。
