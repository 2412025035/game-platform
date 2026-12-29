# 模块历史文档归档

> 存放原位于模块 `docs/` 或源码旁、正文已声明为历史记录的开发文档；**只读参考，不作现行口径或施工依据**。
> 现行开发入口仍以 `docs/reference/development-index.md` 与各模块 `copilot-instructions.md` / `docs/` 为准。
> 归档规则见 `docs/rules.md` §2；新增历史模块文档请移入 `archive/module-docs/<module>/` 并在本表登记。

## 一览

|  |  | Sworn 业务压测时期的舰队负载手册历史版（实测曲线、脚本编排与排障记录）；现行手册见  |
|  |  | Sworn 业务压测时期的结果与配置手册历史版（业务故障取证与修复记录）；现行手册见  |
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

