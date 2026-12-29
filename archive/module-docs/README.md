# 模块历史文档归档

> 存放原位于模块 `docs/` 或源码旁、正文已声明为历史记录的开发文档；**只读参考，不作现行口径或施工依据**。
> 现行开发入口仍以 `docs/reference/development-index.md` 与各模块 `copilot-instructions.md` / `docs/` 为准。
> 归档规则见 `docs/rules.md` §2；新增历史模块文档请移入 `archive/module-docs/<module>/` 并在本表登记。

## 一览

| 文档 | 原目录 | 说明 |
|---|---|---|
| `archive/module-docs/mainserver/engine-capability-map.md` | `mainserver/docs/` | T03 能力归属盘点；旧引擎已退出，保留当时依据 |
| `archive/module-docs/mainserver/engine-migration-step2.md` | `mainserver/docs/` | T05 第②步缺口清单与实测记录 |
| `archive/module-docs/mainserver/external-dependencies.md` | `mainserver/docs/` | 2026-10-28 外部依赖盘点与退出顺序；当前进度以 `archive/plans/done/dependency-exit.md` 为准 |
| `archive/module-docs/mainserver/integration-environment.md` | `mainserver/docs/` | 历史集成验证环境与安全约束实测 |
| `archive/module-docs/mainserver/migration-behaviour.md` | `mainserver/docs/` | T01 迁移行为盘点记录 |
| `archive/module-docs/mainserver/proto-codegen.md` | `mainserver/docs/` | 2026-10-29/11-02 proto 代码生成链可行性验证；当前已被 `proto/` 与 `tools/proto-gen` 取代 |
| `archive/module-docs/mainserver/runtime-closure.md` | `mainserver/docs/` | T02 最小运行闭环记录 |
| `archive/module-docs/mainserver/userjob-to-lane.md` | `mainserver/docs/` | userjob → actor lane 拆解历史；RPC04 已走 `server-rpc` gRPC |
| `archive/module-docs/windowbench/02-fleet-load-legacy.md` | `windowbench/docs/` | Sworn 业务压测时期的舰队负载手册历史版（实测曲线、脚本编排与排障记录）；现行手册见 `windowbench/docs/02-fleet-load.md` |
| `archive/module-docs/windowbench/03-results-and-config-legacy.md` | `windowbench/docs/` | Sworn 业务压测时期的结果与配置手册历史版（业务故障取证与修复记录）；现行手册见 `windowbench/docs/03-results-and-config.md` |
| `archive/module-docs/windowbench/06-kcp-timer-ab.md` | `windowbench/docs/` | KCP 定时器 A/B 历史实验；`timerMode` 开关与 `full-scan` 分支已于 2026-12-27 删除 |
| `archive/module-docs/actor-virtual/actor-stateful-design.md` | `actor-virtual/src/main/java/com/zyd/game/actor/` | 有状态 Actor 设计、回收/维度方案与 2026-09 各轮实测记录；现行规则见 `actor-virtual` 的 `actor-key-rules.md`，保留 § 号供 Javadoc 引用 |
| `archive/module-docs/actor-virtual/actor-runtime-history.md` | `actor-virtual/copilot-instructions.md`、`actor-pool/copilot-instructions.md`（迁出章节） | 2026-12-29 从两份模块约定迁出的历史实测、吞吐/容量基准、拆分复核、同步经过与落位测算；只读，现行规则见各模块 `copilot-instructions.md` |
| `archive/module-docs/crossserver/cross-server-matchmaking-header-history-2026-12-29.md` | `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md`（头部历史块） | 2026-12-26～29 跨服计划头部的审计/实施/验收状态块；只读历史，现行状态见原计划文档头部与 `docs/plans/plan-active.md` |
| `archive/module-docs/client/h5-client-tech-stack-plan-2026-12-17.md` | `docs/plans/todo/` | 2026-12-17 H5 技术栈选型讨论；现状已按 Vue 3 + Vite + PixiJS 落地，不再作为施工计划 |
| `archive/module-docs/reference/config-strategy-history-2026-12-29.md` | `docs/reference/config-strategy.md` | 2026-12-29 迁出：历史版本说明与原 §13–§15（旧描述符/JSONL 实现状态、实现设计、待办）；只读，现行见原文档与 `export/luban/README.md` |
| `archive/module-docs/reference/database-schema-history-2026-12-29.md` | `docs/reference/database-schema.md` | 2026-12-29 迁出：外部迁移链历史做法、原 §7.1 测试环境实测记录与原 §7.2 旧运营参数表；只读，现行见原文档与 `docs/current/verification.md` |
| `archive/module-docs/engine/udp-session-claim-2026-10-19.md` | `engine/docs/` | 2026-10-15～19 UDP 会话认领设计稿与 D1–D9 决策记录（全部已落地）；现行 UDP/KCP 说明见 `engine/docs/03-config-and-transport.md` §二十/§二十二 |
| `archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md` | `windowbench/docs/04-own-engine-baseline.md`（§十一·一～§十一·三） | 2026-10 自有引擎压测 lane/UDP/broadcast/KCP/认领窗口/在途/丢包等实测与回退记录（保留原章节号）；现行用法见原文档 §十一 intro、§十一·四 与 `docs/reference/user-guide.md` §6 |
| `archive/module-docs/windowbench/build-and-parity-history-2026-12-29.md` | `windowbench/docs/05-build-and-parity.md`（§十） | 旧压测工程差异记录（2026-10-27 起不再由用例守）；只读历史 |
| `archive/module-docs/engine/pitfalls-rename-history-2026-10.md` | `engine/docs/05-pitfalls.md`（§十四） | 2026-10-12～27 包名/类名前缀改名历史、踩坑与验证记录（保留原小节号）；现行命名规则摘要见原文档 §十四 |
| `archive/module-docs/mainserver/lifecycle-concurrency-verification-2026-10.md` | `mainserver/docs/lifecycle-and-concurrency.md`（§六、§7.1–§7.4、§八） | T04 改动清单、并发保存端到端验证、测试后门并发建号与启动失败回收四档实测（保留原章节号）；现行规则见原文档 §一–§五、§7.5–§7.6、§九 |
| `archive/module-docs/mainserver/external-engine-exit-and-acceptance-2026-11.md` | `mainserver/docs/own-engine-deployment.md`（原 §6.4、§9） | 外部引擎路径退出进度、第 ③–⑥ 步删除清单与判据、2026-11～12 部署/发行验收清单（保留原章节号）；现行部署见原文档 |
| `archive/module-docs/crossserver/cross-server-matchmaking-audit-and-plans-2026-12.md` | `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md`（§8–§11） | 2026-12-26/27 代码审计、施工拆分、A2–A4 实施记录与 A5/A6 计划草案（保留原章节号）；只读历史，现行见原计划文档头部/§6/§12 |
| `archive/module-docs/platform-refactor/plan-history-2026-10.md` | `docs/plans/todo/platform-refactor-plan.md`（原 §1–§2、§4、§5–§7） | 原总纲目标、2026-10-30 事实核对、R00/T00–T07 已完成任务细则、协作/验证规则与开场提示词（保留原章节号）；只读历史，不作现行口径 |
| `archive/module-docs/platform-refactor/08-misc-warzone-records-2026-11.md` | `docs/plans/todo/platform-refactor-plan-08-misc-warzone.md`（§8.6–§8.9） | 2026-11-02～03 M02/W02/W03/RPC03 刷新的完成记录、敏感性验证与实现细节；只读历史，不作现行口径 |
| `archive/module-docs/platform-refactor/10-rpc-history-2026-11.md` | `docs/plans/todo/platform-refactor-plan-10-rpc.md`（§10.6.1、§10.7、后附完成记录） | RPC02 兼容实验、RPC01–RPC05 分步实施/敏感性记录、M01+W01+RPC01/T05-B/B2-a 完成记录；只读历史，不作现行口径 |
| `archive/module-docs/platform-refactor/11-dependency-upgrade-history-2026-11.md` | `docs/plans/todo/platform-refactor-plan-11-dependency-upgrade.md`（§11.3.1） | protobuf 3.21.12 升级实测与 JPMS 模块名发现、C01+S01+DEP01 盘点记录；只读历史，不作现行口径 |
| `archive/module-docs/platform-refactor/13-gm-item-history-2026-11.md` | `docs/plans/todo/platform-refactor-plan-13-gm-and-item.md`（§13.7） | 2026-11-24～27 GM01/ITEM01–GM04 阶段进度与验收记录；只读历史，不作现行口径 |
| `archive/module-docs/engine/backlog-history-2026-12-29.md` | `engine/docs/06-backlog.md`（§八 完整版） | 2026-10～12 engine 待决事项/修复经过、实测数据与敏感性验证（条目号 1–16 不变）；只读历史，现行短登记见原文档 |
| `archive/module-docs/actor-virtual/actor-key-rules-history-2026-12-29.md` | `actor-virtual/src/main/java/com/zyd/game/actor/actor-key-rules.md` | 历史接入案例（`UserSwornTeamActor` 等）、已删除的维度枚举/主体在线表待定事项、压力通道 2026-09-24 实测与决策记录（原文）；现行规则见同文件 §1–§6 |
