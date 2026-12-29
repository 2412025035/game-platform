# docs/ 目录说明

`docs/` 仅保留**现行与长期有效**文档；已完成规划与历史证据已迁至仓库根 `archive/`，避免默认文档扫描重复读取：

| 目录 | 放什么 | 入口 |
|---|---|---|
| `current/` | **现行口径导航与裁决层（默认阅读）**：架构权威、当前施工、决策裁决、验证守卫 | **`docs/current/README.md`**（大模型与接手人默认只读本目录，5 份，守卫上限 40 KB） |
| `plans/todo/` | 仍在进行、只有草案、或部分完成的规划 / 设计文档 | `plans/plan-active.md` |
| `reference/` | 长期参考 / 使用手册，持续维护 | `reference/development-index.md`（改什么 → 读哪里）、`reference/user-guide.md`（入口；正文在 `reference/user-guide/`）、`reference/database-schema.md`（入口；表清单在 `reference/database/`）、`reference/config-strategy.md`（入口；分主题正文在 `reference/config-strategy/`） |

已完成与历史材料位于 `archive/`（非 `docs/` 树，不参与默认 docs 检索）：

| 目录 | 放什么 | 入口 |
|---|---|---|
| `archive/plans/done/` | 已交付并验收的一次性任务文档（规划、设计、施工计划、任务编排、盘点、基线） | `archive/plans/plan-done.md` |
| `archive/module-docs/` | 模块内已结束的迁移/盘点/实验等历史开发文档（只读，不作现行口径） | `archive/module-docs/README.md` |
| `archive/reports/` | 压测、混沌等一次性证据报告 | 按报告文件名直接引用 |
| `archive/history/` | 历史登记与演化记录，**只读冻结** | `archive/history/plan-status.md`（2026-12-28 起冻结，不作施工依据） |

## 约定

- **规则单一出处**：`docs/rules.md`（目录职责、文档生命周期、状态口径、收口三步、路径与链接规则、自动化校验）。
- **默认阅读入口**：`docs/current/README.md`；只在被现行层显式引用时下钻 `plans/`、`reference/` 与模块 `docs/`。不要默认通读 `archive/history/plan-status.md`。
- 新增规划 / 设计文档放 `plans/todo/`，并在 `plans/plan-active.md` 登记一行；同时检查是否需更新 `docs/current/decisions.md`。
- 完成时把文档移到 `archive/plans/done/`，行从 `plans/plan-active.md` 搬到 `archive/plans/plan-done.md`，写明完成日期与验收证据。
- 新增长期参考文档放 `reference/`，并更新 `reference/development-index.md`。
- 已被取代的设计不删除：保留在原处并在文档头部写明「已被 X 取代」，需要时再移入 `archive/`。
- 文档之间互相引用时写相对仓库根的完整路径（如 `archive/plans/done/login-gateway-plan.md`），不要只写文件名；路径分隔符统一用 `/`，禁止反斜杠。
- **LLM 适读**：新增/修改文档按 `docs/rules.md` §7（定位/导航头、> 16 KB 分节、> 50 KB 拆「入口 + 同名子目录」、历史迁 `archive/` 留指针、旧名标注）；形态由 `scripts/check-llm-doc-shape.mjs`（已含在 `check-guards`）检查。
- 校验：`node scripts/check-guards.mjs`（含 `check-doc-links`、`check-doc-layering`、`check-db-doc-coverage`、`check-llm-doc-shape`：索引覆盖、路径、规则入口、`docs/current/` 体积、归档隔离、数据库表覆盖、LLM 文档形态）。
