# 文档规划与状态维护规则

> 本文件是 `docs/` 规划体系的**规则单一出处**；目录入口见 `docs/README.md`。
> 适用于 `docs/plans/`、`docs/reference/`、`docs/reports/`、`docs/history/` 与各模块 `docs/` 下的规划/设计/参考文档。

## 1. 目录职责

| 路径 | 放什么 | 入口 / 索引 |
|---|---|---|
| `docs/plans/todo/` | 在进行、草案、定稿待实施、挂起/触发、或作为基准/总纲的规划与设计文档（**每份文档一行**） | `docs/plans/plan-active.md` |
| `docs/plans/done/` | 已交付并验收的一次性规划、设计、施工计划、任务编排、盘点、基线、交接单 | `docs/plans/plan-done.md` |
| `docs/reference/` | 长期参考 / 使用手册，持续维护 | `docs/reference/development-index.md`、`docs/reference/user-guide.md` |
| `docs/reports/` | 压测、混沌、验收等一次性证据报告（不是规划文档） | 按报告文件名直接引用 |
| `docs/history/` | 历史登记表与演化记录，**只读** | `docs/history/plan-status.md` |

模块本地文档（如 `engine/docs/`、`mainserver/docs/`、`windowbench/docs/`）归属对应模块；跨模块引用的规划/设计文档统一放 `docs/plans/`。

## 2. 文档生命周期

1. **草案（📝）**：新增规划 / 设计文档放 `docs/plans/todo/`，在 `docs/plans/plan-active.md` 登记一行（类型、状态、下一步、最近活动）。
2. **设计定稿（📐）**：评审确认但尚未实施；在文档头部记录评审日期与确认项。
3. **施工中 / 进行中（🚧）**：阶段完成时更新文档头部的进度章节（如 §6.1），同步 `plan-active.md` 的状态与恢复入口；不把分阶段文档提前移入 `done/`。
4. **挂起 / 触发（⏸）**：有前置决策或触发条件，暂不占施工位；在 `plan-active.md` 写明触发条件。
5. **基准 / 总纲 / 交接（📦）**：只作为口径依据或上下文交接，不单独立项施工；在 `plan-active.md` 标明作用与现行出处。
6. **收口（✅）**：文档声明的目标全部交付并验收后，移入 `docs/plans/done/`，行从 `plan-active.md` 搬到 `plan-done.md`，写明完成日期与验收证据（测试数量、0 失败、产物路径等）。

**完成判据**：文档声明的目标已交付并验收才算完成；分阶段文档只在全部阶段收口后进入 `plan-done.md`，中途状态留在 `plan-active.md`。未登记的完成不算收口。

## 3. 状态标记

| 标记 | 含义 | 允许出现的索引 |
|---|---|---|
| `🚧 进行中 / 施工中` | 已开工且有阶段完成 | `plan-active.md` |
| `📐 设计定稿` | 已评审确认但未实施 | `plan-active.md` |
| `📝 草案` | 仅规划 / 设计，尚未实施 | `plan-active.md` |
| `⏸ 挂起 / 触发` | 有前置决策或触发条件 | `plan-active.md` |
| `📦 基准 / 总纲 / 交接` | 不单独立项施工 | `plan-active.md` |
| `✅ 已交付` | 目标已交付并验收 | **仅** `plan-done.md`、`docs/history/plan-status.md` |

每份文档头部仍是最新出处的第一来源；索引表不复制设计细节，只写「状态 + 下一步 / 恢复入口 / 验收判据锚点」。

## 4. 收口三步（缺一不可）

1. **移动文件**：`docs/plans/todo/<doc>.md` → `docs/plans/done/<doc>.md`。
2. **搬动索引行**：从 `docs/plans/plan-active.md` 删除该行，在 `docs/plans/plan-done.md` 新增一行，附完成日期与验收证据摘要；顶部「最后核对」刷新为本次变更摘要（历史累积记录留在 `docs/history/plan-status.md`）。
3. **同步链接与历史**：更新全仓指向该文档的路径引用（含 `todo/` → `done/`），在 `docs/history/plan-status.md` 顶部「最后核对 / 补记」追加一条简短收口记录；`docs/history/plan-status.md` 本身不再单独维护逐文档行。

完成后跑 `node scripts/check-doc-links.mjs`（见 §6）确认无新增断链、索引与目录一致。

## 5. 路径与链接规则

- **跨目录引用一律写仓库根完整路径**：`docs/plans/todo/<name>.md`、`docs/plans/done/<name>.md`、`docs/reference/<name>.md`、`mainserver/docs/<name>.md`、`engine/docs/<name>.md`、`windowbench/docs/<name>.md`。不要只写文件名。
- **模块本地文件**（模块内 `copilot-instructions.md` 与模块 `docs/` 内部）可以使用模块相对路径 `docs/01-...md`；但该路径**不得出现在跨模块引用或仓库根文档中**。
- **历史快照不修改、不引用其内部路径**：`platform-results/` 下保存的是当时工作区的完整副本（含同名 `docs/`），其内部的文档链接指向快照内自身文件，校验时排除。
- **已被取代的内容**不删除原文：在原文档就地标注「已被 X 取代」与现行出处，并在 `docs/plans/plan-active.md`「已被取代 / 仅作历史的设计」登记章节级取代。

## 6. 自动化校验

`scripts/check-doc-links.mjs` 校验以下内容（退出码非 0 表示失败）：

1. **索引覆盖**：`docs/plans/todo/` 与 `docs/plans/done/` 下的每份 `.md` 都在 `plan-active.md` / `plan-done.md` 出现；索引中引用的文件路径存在，无悬空路径。
2. **仓库根文档引用**：活动源码树中的 `docs/...`、`mainserver/docs/...`、`engine/docs/...`、`windowbench/docs/...` 形式路径存在（排除 `platform-results/`、`.idea/`、`.workbuddy/`、`target/`、`node_modules/`）。
3. **规则与入口一致性**：`docs/README.md`、`docs/plans/plan-active.md`、`docs/plans/plan-done.md`、`docs/history/plan-status.md` 均指向 `docs/rules.md`（或本规则所在位置），且不引用已删除的 `.trae/rules/plan-status-registration.md`。

存量断链可分批修复；**新增断链一律不允许合入**。
