# 仓库 LLM 上下文与噪声清理规划

> 日期：2026-12-29。
> 状态：✅ 已交付（2026-12-29 阶段 1–4 完成并验收；验收证据见 `archive/reports/llm-context-cleanup-2026-12-29.md`；改动待提交）。
> 目的：降低工程中拖累大模型与协作效率的噪声：脏工作区、矛盾索引、过期巨型指令文档、不可靠的验证反馈。
> 规则入口：`docs/rules.md`；归档索引：`archive/plans/plan-done.md`。

## 1. 背景与已核实事实（2026-12-29 实测）

- **乱码杂物已入库**：仓库根目录 11 个 0 字节乱码文件（`0`、`=`、`Actor`、`上限`、`怎么判读偶发失败）在` 等，由 shell 引号/重定向事故产生）被 `64ed6e1` 一并提交；同一事故还让 `archive/module-docs/README.md` 顶部残留两行空表格行。
- **构建产物已退出索引**：`gm-web/dist` 与 `tools/config-export/src/main/resources/studio/` 已从索引删除并写入 `.gitignore`（`64ed6e1`），`git ls-files` 无残留。
- **文档分层已生效**：`node scripts/check-doc-links.mjs` 与 `node scripts/check-doc-layering.mjs` 均通过；`docs/current/` 5 份共约 20 KB，默认阅读层可控。
- **指令文档偏重**：4 份模块 `copilot-instructions.md` 合计约 115 KB，其中 `actor-virtual/copilot-instructions.md` 为 69 KB / 928 行，正文混有大量 2026-10～11 的实测过程、吞吐基准与旧名称描述。
- **索引与入口矛盾**：`docs/plans/plan-active.md` 中 `cross-server-matchmaking-plan` 同时出现在「当前施工」（P0-1）与「挂起」两处；`docs/current/README.md` 写「4 份约 17 KB」与 `docs/README.md` 的「5 份约 20 KB」不一致；`open-server-init-handoff` 仍标「可归档至 archive/history/」（该目录已只读冻结）。
- **跳过机制口径冲突**：清理前全量基线 5180 运行 / 26 跳过；`Assume.*` 约 25 处（平台差异如 Windows 无 epoll、外部工具如 `LUBAN_EXE`、真 Redis 参数等），与 `docs/current/verification.md`「0 无理由 Assume 跳过」及 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §3 的一刀切 `Assume.assume` 红线冲突。重型验收 `ThreeGameServerMatchE2ETest` 在默认全量里会因缺 `-Dtest.redis.host/port` 静默跳过。
- **降噪脚本有效但有局限**：`scripts/run-mvn-quiet.mjs` 的全量日志落盘、退出码透传、基线守卫都有效；基线数值 `5180,26` 写死、`spawnSync` 结束后才写日志、`indexOf` 匹配模块存在隐患。

## 2. 决策记录

### 2.1 actor 历史段落：独立归档文档，不并入 `actor-stateful-design.md`

- **目标**：在 `archive/module-docs/actor-virtual/` 下新建 `actor-runtime-history.md`，把 `actor-virtual/copilot-instructions.md` 与 `actor-pool/copilot-instructions.md` 中带日期的实测过程、吞吐基准、拆分复核与历史改名背景（§四·二～四·八、§九 等）原文迁出；顶部标注只读历史与迁出来源，现行指令文档保留当前规则、API、守卫与操作步骤，并留一行指针；在 `archive/module-docs/README.md` 登记一行。
- **已落地（2026-12-29）**：已创建 `archive/module-docs/actor-virtual/actor-runtime-history.md`（48.7 KB，含两模块历史片段）并登记；两份 `copilot-instructions.md` 收敛为现行规则（21.9 KB + 10.0 KB，合计约 31.9 KB ≤ 40 KB 目标）；`docs/reference/development-index.md` 模块状态同步更新。
- **理由**：
  1. 主题内聚：`actor-stateful-design.md` 是有状态 Actor 设计与排障记录，不应混入通用运行时的测量流水账；
  2. 归档文件不在源码树内，`ActorParityWithVirtualTest` 的 `DOC_DIFFERENCES` / `DOC_ONLY_IN_VIRTUAL` 只需在迁移后重跑确认，不因归档文件本身改期望表；
  3. 遵守「历史不删除原文」（`docs/rules.md` §2）。
- **配套注意**：迁移前搜索全仓指向被迁章节锚点的引用（含 Javadoc 与模块文档）并改写为新文档路径或现行章节；目标 actor 两份指令合计由约 91 KB 降到 ≤ 40 KB。

### 2.2 测试跳过与重型用例：双层治理

| 层级 | 范围 | 规则 |
|---|---|---|
| 重型验收用例 | `ThreeGameServerMatchE2ETest`、`CrossMatchLoadTest`、`CrossServerNodeChaosTest` | 从默认全量 `mvn test` 排除（根 POM Surefire 排除清单，不新增裁剪 profile，仍遵守「收窄只靠 `-pl` / `-Dtest`」）；删除 Redis 相关 `Assume`，缺 `-Dtest.redis.host/port` 立即失败并打印完整命令；由 `docs/current/verification.md` 的专项命令显式运行，证据落 `archive/reports/` |
| 平台/工具条件跳过 | Windows 无 epoll、缺 `LUBAN_EXE`、缺 MySQL 驱动、golden 重生成开关等 | 保留条件跳过，但改为白名单登记：基线文件记录「测试类 → 期望跳过数 + 原因」，`run-mvn-quiet.mjs` 逐类核对，未登记跳过或数量变化即失败，并输出逐类跳过清单 |
| 工具型入口 | `GoldenRegenerator`（不匹配默认 Surefire 命名，只能 `-Dtest=GoldenRegenerator` 显式运行） | 保留「未显式开关不执行」守卫，列入白名单例外 |

- 理由：一刀切「缺参数即失败」会让 Windows/Linux 平台差异与外部工具用例在每次全量回归里报红，不可持续；而一刀切「允许 Assume 跳过」又会让 P0 三服验收在全量绿的情况下静默漏跑。双层规则把「环境条件」与「重型验收入口」分开，二者都不再产生假绿或假红。
- 默认基线随重型用例移出重算，同步更新 `docs/current/verification.md`、`docs/current/decisions.md`「测试与外部依赖」行与 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §3/§4 的相应措辞（阶段 3 一并落地，避免文档与代码先行不一致）。
- 落地结果（2026-12-29）：默认全量基线重算为 **5176 运行 / 21 跳过**（16 个条件跳过类，逐类原因见 `scripts/verification-baseline.json`）；三类重型用例默认排除且 0 `Assume`，缺 Redis 参数 fail-fast，显式真 Redis 运行全部通过，证据见 `archive/reports/llm-context-cleanup-2026-12-29.md`。

## 3. 阶段与验收

| 阶段 | 范围 | 状态 | 验收 |
|---|---|---|---|
| 1 | 删除根目录 11 个乱码空文件；修复 `archive/module-docs/README.md` 残损表格；建立本文档并登记 `docs/plans/plan-active.md` / `docs/current/active-work.md` | ✅ 2026-12-29（改动落盘待提交） | 根目录无零字节杂物，`git status` 显示 11 个删除；提交后 `git ls-files` 无残留；文档双校验通过 |
| 2 | 文档与指令收敛：落地 2.1；删除 plan-active 中跨服匹配的挂起重复行；修正 README 计数；收口「可归档」悬空项；同步本地 `.trae` 规则与 `.workbuddy` 备忘 | ✅ 2026-12-29（改动落盘待提交） | 已落地：actor 历史文档归档并登记，actor 两份指令合计约 31.9 KB（目标 ≤ 40 KB），`ActorParityWithVirtualTest` 通过；plan-active 中跨服匹配只保留 P0-1 一行；`docs/current/` 计数统一为 5 份约 20 KB；`open-server-init-handoff-2026-12-12.md` 已收口至 `archive/plans/done/`；`.trae` / `.workbuddy` 规则与命令口径同步；文档双校验通过 |
| 3 | 验证链路加固：落地 2.2；`run-mvn-quiet.mjs` 基线外置、流式写日志、去掉 `indexOf`、失败时输出全部失败类名；重算全量基线；修复 `archive-completed-doc.mjs` 全仓路径改写会写回 plan-active 已删行的顺序问题（阶段 2 收口实测发现，本次已手工清理残留行） | ✅ 2026-12-29（改动落盘待提交） | 已落地：全量回归 `BUILD SUCCESS`（29 执行块 / 5176 运行 / 0 失败 / 0 错误 / 21 跳过，`baseline: 通过`，逐类跳过全部在白名单）；三类重型用例默认排除、缺 Redis 参数 exit 1、显式真 Redis 均通过（2/2/1 条，0 失败 0 错误）；`run-mvn-quiet.mjs` 流式日志与外置基线改造生效；`archive-completed-doc.mjs` 跳过活动索引与冻结表，`plan-active.md` 无已归档残留行；期间修复 `64ed6e1` 遗留的 2 个重连状态过时测试，以及 `MailIdsTest` 并发重试上限、E2E 脚手架 `ByteString`/`auto` 参数、`CrossServerHost.onFence` 槽保留与跨代次房号命名空间；证据见 `archive/reports/llm-context-cleanup-2026-12-29.md` |
| 4 | 可选：清理 `target/`（约 959 MB）、可重建 `h5-dist` 等；按 worktree/分支隔离多会话，避免共用脏工作区 | ✅ 2026-12-29（产物已清理；worktree 隔离为协作约定） | 已删除全部 Maven `target/`（961 MB）、`h5-dist/`（9 MB）、`client/dist/`（4.6 MB）及两处残留嵌套 `target` 目录，仓库占用 1503 MB → 530 MB（减少约 973 MB）；保留 `platform-results/` 证据日志与 `client/node_modules/`；worktree 隔离为后续多会话协作约定（无仓库内自动校验） |

## 4. 明确不做

- 不处理跨模块包名复用与插件间接调用链（架构议题，改动面大、收益慢）。
- 不删除历史文档，只归档。
- 不新增 Maven 裁剪 profile；不恢复 `gm-web/dist` 等构建产物入库。

## 5. 风险与回滚

- 文档改动由 `check-doc-links` / `check-doc-layering` 双校验兜底；actor 指令迁移后重跑 `ActorParityWithVirtualTest`。
- 提交前避免 `git add -A` 带入杂物（本轮 11 个 0 字节文件即因此进入 `64ed6e1`）：按路径核对暂存区，先跑 `git status --short` 再提交。
