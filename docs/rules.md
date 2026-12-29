# 文档规划与状态维护规则

> 本文件是 `docs/` 规划体系的**规则单一出处**；目录入口见 `docs/README.md`，默认阅读层见 `docs/current/README.md`。
> 适用于 `docs/current/`、`docs/plans/`、`docs/reference/`、`archive/plans/`、`archive/module-docs/`、`archive/reports/`、`archive/history/` 与各模块 `docs/` 下的规划/设计/参考文档。

## 1. 目录职责

| 路径 | 放什么 | 入口 / 索引 |
|---|---|---|
| `docs/current/` | **现行口径导航与裁决层（默认阅读，~17 KB）**：架构权威、当前施工、决策裁决、验证守卫 | `docs/current/README.md` |
| `docs/plans/todo/` | 在进行、草案、定稿待实施、挂起/触发、或作为基准/总纲的规划与设计文档（**每份文档一行**） | `docs/plans/plan-active.md` |
| `archive/plans/done/` | 已交付并验收的一次性规划、设计、施工计划、任务编排、盘点、基线、交接单 | `archive/plans/plan-done.md` |
| `archive/module-docs/` | 模块内已结束的迁移/盘点/实验等历史开发文档（只读，不作现行口径；每份在 README 登记） | `archive/module-docs/README.md` |
| `docs/reference/` | 长期参考 / 使用手册，持续维护 | `docs/reference/development-index.md`、`docs/reference/user-guide.md` |
| `archive/reports/` | 压测、混沌、验收等一次性证据报告（不是规划文档） | 按报告文件名直接引用 |
| `archive/history/` | 历史登记表与演化记录，**2026-12-28 起只读冻结**（不再逐文档维护，不作施工依据） | `archive/history/plan-status.md` |

模块本地文档（如 `engine/docs/`、`mainserver/docs/`、`windowbench/docs/`）归属对应模块，现行为主的开发手册留在模块内；跨模块引用的规划/设计文档统一放 `docs/plans/`。模块文档须有明确状态（现行 / 现行含历史章节 / 已归档），汇总见 `docs/reference/development-index.md` §1.1；模块内历史记录按 §2 第 7 条归档。

## 2. 文档生命周期

1. **草案（📝）**：新增规划 / 设计文档放 `docs/plans/todo/`，在 `docs/plans/plan-active.md` 登记一行（类型、状态、下一步、最近活动）。
2. **设计定稿（📐）**：评审确认但尚未实施；在文档头部记录评审日期与确认项。
3. **施工中 / 进行中（🚧）**：阶段完成时更新文档头部的进度章节（如 §6.1），同步 `plan-active.md` 的状态与恢复入口；不把分阶段文档提前移入 `done/`。
4. **挂起 / 触发（⏸）**：有前置决策或触发条件，暂不占施工位；在 `plan-active.md` 写明触发条件。
5. **基准 / 总纲 / 交接（📦）**：只作为口径依据或上下文交接，不单独立项施工；在 `plan-active.md` 标明作用与现行出处。
6. **收口（✅）**：文档声明的目标全部交付并验收后，移入 `archive/plans/done/`，行从 `plan-active.md` 搬到 `plan-done.md`，写明完成日期与验收证据（测试数量、0 失败、产物路径等）。
7. **模块历史文档（历史）**：模块 `docs/` 或源码旁正文已声明为历史记录的开发文档（旧引擎迁移、T0x 盘点、已结束实验等）移入 `archive/module-docs/<module>/`，在 `archive/module-docs/README.md` 登记并更新全仓引用；现行开发手册仍留在模块内。

**完成判据**：文档声明的目标已交付并验收才算完成；分阶段文档只在全部阶段收口后进入 `plan-done.md`，中途状态留在 `plan-active.md`。未登记的完成不算收口。

## 3. 状态标记

| 标记 | 含义 | 允许出现的索引 |
|---|---|---|
| `🚧 进行中 / 施工中` | 已开工且有阶段完成 | `plan-active.md` |
| `📐 设计定稿` | 已评审确认但未实施 | `plan-active.md` |
| `📝 草案` | 仅规划 / 设计，尚未实施 | `plan-active.md` |
| `⏸ 挂起 / 触发` | 有前置决策或触发条件 | `plan-active.md` |
| `📦 基准 / 总纲 / 交接` | 不单独立项施工 | `plan-active.md` |
| `✅ 已交付` | 目标已交付并验收 | **仅** `plan-done.md`、`archive/history/plan-status.md` |

每份文档头部仍是最新出处的第一来源；索引表不复制设计细节，只写「状态 + 下一步 / 恢复入口 / 验收判据锚点」。

## 4. 收口三步（缺一不可）

1. **验收并写证据**：在文档头声明「已完成并验收」，把验收证据写入文档内验收章节或 `archive/reports/`（单一出处，不复制长摘要到索引）。
2. **执行归档**：优先用 `node scripts/archive-completed-doc.mjs <doc.md> --type="..." --date=YYYY-MM-DD --evidence=<路径>`（可先 `--dry-run`）；脚本自动完成「移动文件 `docs/plans/todo/` → `archive/plans/done/`、`docs/plans/plan-active.md` 删行、`archive/plans/plan-done.md` 追加一行**薄索引**、全仓路径改写、跑双校验」。手工收口须执行等价的四步且不得放宽校验。
3. **同步现行层**：涉及现行裁决或施工队列时更新 `docs/current/`；`archive/history/plan-status.md` 自 2026-12-28 起只读冻结、不再追加逐文档行。

**薄索引口径（2026-12-29 起）**：`archive/plans/plan-done.md` 固定 4 列 `文档 | 类型 | 完成日期 | 证据入口`，每行只写路径指针（≤ 250 B），**禁止复制测试计数、命令、参数、故障注入细节**；2026-12-29 前的存量长摘要已一次性迁至 `archive/reports/plan-done-evidence-legacy-2026-12-29.md`。

完成后以 `node scripts/check-doc-links.mjs` 与 `node scripts/check-doc-layering.mjs`（见 §6）确认无新增断链、索引与目录一致、归档隔离未被破坏。

## 5. 路径与链接规则

- **跨目录引用一律写仓库根完整路径**：`docs/plans/todo/<name>.md`、`archive/plans/done/<name>.md`、`archive/module-docs/<module>/<name>.md`、`docs/reference/<name>.md`、`mainserver/docs/<name>.md`、`engine/docs/<name>.md`、`windowbench/docs/<name>.md`。不要只写文件名。
- **路径一律用正斜杠 `/`，禁止反斜杠 `\`**；校验器会拒绝 `docs\...`、`archive\...` 与 `<module>\docs\...` 形式。
- **模块本地文件**（模块内 `copilot-instructions.md` 与模块 `docs/` 内部）可以使用模块相对路径 `docs/01-...md`；但该路径**不得出现在跨模块引用或仓库根文档中**。
- **历史快照不修改、不校验其内部路径**：`platform-results/` 下保存的是当时工作区的完整副本（含同名 `docs/`），其内部的文档链接指向快照内自身文件；`archive/history/plan-status.md` 已冻结（哈希守卫）。两者均不参与路径存在性检查与路径改写。
- **已被取代的内容**不删除原文：在原文档就地标注「已被 X 取代」与现行出处，并在 `docs/plans/plan-active.md`「已被取代 / 仅作历史的设计」登记章节级取代。

## 6. 自动化校验

`scripts/check-doc-links.mjs` 与 `scripts/check-doc-layering.mjs` 校验以下内容（退出码非 0 表示失败）：

1. **索引覆盖**：`docs/plans/todo/`、`archive/plans/done/` 与 `archive/module-docs/`（`README.md` 除外）下的每份 `.md` 都在 `plan-active.md` / `plan-done.md` / `archive/module-docs/README.md` 出现；索引中引用的文件路径存在，无悬空路径。
2. **仓库根文档引用**：活动源码树中的 `docs/...`、`archive/...`、`mainserver/docs/...`、`engine/docs/...`、`windowbench/docs/...` 形式路径存在（排除 `platform-results/`、`archive/history/`、`.idea/`、`.workbuddy/`、`target/`、`node_modules/`）；反斜杠形式的文档路径直接报错。
3. **规则与入口一致性**：`docs/README.md`、`docs/current/README.md`、`docs/plans/plan-active.md`、`archive/plans/plan-done.md`、`archive/module-docs/README.md`、`archive/history/plan-status.md` 均指向 `docs/rules.md`，且不引用已删除的 `.trae/rules/plan-status-registration.md`。
4. **现行层体量守卫**：`docs/current/` 总计不超过 40 KB、单文件不超过 12 KB，且不得引用 `archive/history/`（保持默认阅读上下文精简，历史不作为施工依据）。
5. **目录分层与归档隔离**（2026-12-28 固化）：`docs/` 下不得再出现 `plans/done/`、`history/`、`reports/`、`plans/plan-done.md`；`archive/` 下五份归档入口（含 `archive/module-docs/README.md`）必须存在；全仓不得出现指向旧路径的引用（含源码注释与 SQL 注释）；`archive/history/plan-status.md` 只读冻结，哈希变化即失败。
6. **薄索引体量**（2026-12-29 固化）：`archive/plans/plan-done.md` 每行 ≤ 250 B、总计 ≤ 64 KB，禁止在「证据入口」列写验收叙述；超出即失败。

存量断链可分批修复；**新增断链一律不允许合入**。
