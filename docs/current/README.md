# 现行工程入口（默认阅读层）

> 更新日期：2026-12-28。规则见 `docs/rules.md`；完整索引见 `docs/plans/plan-active.md`、`archive/plans/plan-done.md`。
> **给大模型与接手的人**：默认只读本目录 5 份文件（含本文件，守卫上限 40 KB）即可进入正确施工上下文；`docs/plans/`、`docs/reference/` 与模块 `docs/` 只在被本目录显式引用时打开。
> 本目录是**现行口径的导航与裁决层**，不复制设计正文，不替代验收报告。

| 文件 | 作用 | 何时打开 |
|---|---|---|
| `docs/current/architecture.md` | 现行系统架构与权威归属（一页半） | 需要知道「谁拥有状态、谁决定路由、进程怎么接」 |
| `docs/current/active-work.md` | 当前施工队列、依赖链与唯一恢复入口 | 要开始任何改造、想知道下一步做什么 |
| `docs/current/decisions.md` | 现行技术决策与口径冲突裁决表 | 文档之间说法冲突、要判断「以谁为准」 |
| `docs/current/verification.md` | 真库/真 Redis 回归入口、反兼容守卫、证据要求 | 要验证改动、收口或写 PR |

## 阅读纪律

1. **先读本目录，再按需下钻**：不要一上来通读 `docs/plans/todo/` 或 `archive/`（已完成规划与历史证据已移出 `docs/`，且登记表已冻结）。
2. **现行出处优先**：文件头部与 `docs/current/decisions.md` 冲突时以 `docs/current/decisions.md` 为准；历史快照与验收证据仅证明「当时做过什么」。
3. **完整性硬口径**：所有以终态为目标的改造按 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §1 执行；不做兼容垫片、不留双代码、不靠静默回落。
4. **默认不读模块大文档**：`docs/reference/user-guide.md`、`docs/reference/database-schema.md`、`docs/reference/config-strategy.md` 与模块 `docs/` 是按需参考，不是入口。
