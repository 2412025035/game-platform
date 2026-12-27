# docs/ 目录说明

`docs/` 按用途和完成状态分层，根目录不再放文档（本文件与规则文件除外）：

| 目录 | 放什么 | 入口 |
|---|---|---|
| `plans/todo/` | 仍在进行、只有草案、或部分完成的规划 / 设计文档 | **`plans/plan-active.md`** |
| `plans/done/` | 已交付并验收的一次性任务文档（规划、设计、施工计划、任务编排、盘点、基线） | **`plans/plan-done.md`** |
| `reference/` | 长期参考 / 使用手册，持续维护 | `reference/development-index.md`（改什么 → 读哪里）、`reference/user-guide.md` |
| `history/` | 历史登记与演化记录，只读 | `history/plan-status.md`（规划状态总表，保留作历史） |
| `reports/` | 压测、混沌等一次性证据报告 | 按报告文件名直接引用 |

## 约定

- **规则单一出处**：`docs/rules.md`（目录职责、文档生命周期、状态口径、收口三步、路径与链接规则、自动化校验）。
- 新增规划 / 设计文档放 `plans/todo/`，并在 `plans/plan-active.md` 登记一行。
- 完成时把文档移到 `plans/done/`，行从 `plans/plan-active.md` 搬到 `plans/plan-done.md`，写明完成日期与验收证据。
- 新增长期参考文档放 `reference/`，并更新 `reference/development-index.md`。
- 已被取代的设计不删除：保留在原处并在文档头部写明「已被 X 取代」，需要时再移入 `history/`。
- 文档之间互相引用时写相对仓库根的完整路径（如 `docs/plans/done/login-gateway-plan.md`），
  不要只写文件名。
- 校验：`node scripts/check-doc-links.mjs`（索引覆盖、仓库根文档路径、规则入口）。
