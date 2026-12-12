# 规划与设计文档状态总览

> **用途**：一眼看出 `docs/` 下每份规划 / 设计文档的当前状态，不用逐个打开。
> **最后核对**：2026-12-12（各文档头部；actor lane/scope 两份文档的逐条状态本轮逐项核对过，其余进度细节以各文档自身为准）
> **维护规则**：某份文档的状态变化时（开始实施、分阶段完成、被取代、定稿），同步更新本表；
> 本表只记录「状态」，不复制设计内容。每份文档头部仍是最新出处的第一来源。

## 图例

| 标记 | 含义 |
|---|---|
| ✅ 已完成 | 文档声明的目标已交付并验收 |
| 🚧 进行中 | 已开始实施，尚有阶段未完成 |
| 📝 草案 | 只有规划 / 设计，尚未实施 |
| 📚 长期参考 | 不是一次性任务，持续维护的说明或规范 |
| ⛔ 已取代 | 内容被更新的文档取代，仅留作历史依据 |

## 一、规划与设计文档

| 文档 | 类型 | 状态 | 说明 / 下一步 |
|---|---|---|---|
| `platform-refactor-plan.md` | 总体任务书 | 🚧 进行中 | 主文件保留 §1–§7；§8–§13 已拆分为同名分卷（`platform-refactor-plan-08…13`，编号不变） |
| `cross-server-sharding-design-2026-12-07.md` | 架构设计 + 实施蓝图 | 🚧 进行中 | 设计定稿；P1、P2 已完成，P3 / P4 见 §10 状态块 |
| `actor-lane-and-scope-refactor-2026-12-09.md` | 设计 | 🚧 进行中（T20 未收口） | 设计与代码已落地（T01–T19、T21）；**T20 全量验收部分完成** —— actor 两模块 216 / 226 与下游 `test-compile` 全绿，mainserver / ops-toolkit 受并行 WIP 牵连无法复现绿灯，故不标 ✅ |
| `actor-lane-and-scope-refactor-tasks-2026-12-09.md` | 任务编排 | 🚧 进行中（T20 未收口 + 生产 API 命名残留） | 头部已回写「已落地」；**逐条状态见 §1 总览表「状态」列**（T01 补记、T20 部分、其余已完成）。测试类 `Module*`→`Type*` 改名（17 个文件 + pom + copilot-instructions）已完成；剩余：T20 复跑、**生产 API 的 `Module` 命名**（约 20 个符号 / 135 处引用，跨 actor × 2 + engine + windowbench） |
| `actor-improvement-and-config-simplification-plan-2026-12-04.md` | 实施规划 | 🚧 部分有效 | Phase 1 / 3 / 4 仍有效；Phase 2 的配置形态已被 lane 改造取代 |
| `generic-item-system-2026-11-24.md` | 设计 | 🚧 进行中 | ITEM01 已完成；ITEM02 / 03 / 04 部分完成（查询 RPC、幂等发放、并发上限实测、GM 受理状态机、崩溃窗口对账、同用户兑换及内部 RPC `user.item.exchange` 已交付（未接 GM / 具体玩法）；持久化修订号（现有 revision 仅为进程内 cache 版本）、跨项原子、预览 / 审批流未做；online / userExists / owner 来源标识已补，见文档 §7「验收判据现状」）；**四项待裁决点已于 2026-12-11 定案**（重启重发窗口接受人工兜底、GM 离线发放走邮件、溢出默认转邮件且 clamp / reject 必须留记录、GM 按区服细分按 userId 前缀判定）；写路径为快照 + 只追加日志（见 `storage-modes.md`）。**落地进度（2026-12-11）**：D4（GM 按区服细分）已完成（`misc.ZoneUserIdCodec` + `scope.zoneIds` + 受理 / 重试 / 邮件三处校验）；D5（人工兜底运维步骤）已写入手册；D1（离线发放走邮件）已完成（`PeerItemGrantOperation` 受理时判在线：离线只写 `user_mail`、`user_item` 零写入，应答 `COMMITTED + MAILED`）；D2（溢出策略接入运行期）已完成（`CurrencyItemSource` 解析真实策略、`UserItemService` 统一走 `ItemGrantPlanner`、`clamp`/`reject`/`convert` 各一条真库溢出记录用例）；D3（溢出留记录）已完成（与物品形态无关：有审计物品时溢出行与普通行按（类型, 定义 id）合并成一行，无审计物品时走 `recordOverflow`，新增 LEDGER 溢出合并真库用例） |
| `mail-delivery-design-2026-11-27.md` | 设计 | 🚧 进行中 | 2026-11-30 决定实施；2026-12-03 修订为玩家分片 + outbox 投递 |
| `reliable-delivery-design-2026-11-24.md` | 设计 | 🚧 进行中 | GM 侧受理状态机已实现；游戏服侧提交边界后续更新 |
| `rpc04-task-contract-design-2026-11-23.md` | 设计草案 | 📝 草案 | 只定契约与判据，尚未写代码 |
| `zone-model-and-rpc-design-2026-10-30.md` | 设计 | 📚 参考 | M01 + W01 + RPC01 的设计交付物，含「建议 / 待确认」项 |
| `dbconnector-exit-plan.md` | 施工计划 | ✅ 已完成（S1–S5，2026-11-19） | `dbconnector` 已完全退出（含 test 作用域）：主源码零引用、`dependency:tree` 无该构件、三条 parity 改成 golden 向量（§15）；端到端 `LAUNCHER_OK`（§14）。进度总表仍以 `dependency-exit.md` 为准 |
| `dependency-exit.md` | 进度 | 🚧 进行中 | **外部依赖退出的当前状态唯一出处**（2026-11-18 起）；`com.legacy.*` 已归零，§6 热更三阶段（刷新 → 踢人 → 客户端握手 / 跨进程广播 / 失败计数接指标）全部收口（§6.8，2026-12-12）；仍未做的是外部指标后端（现为进程内聚合 + GM `print_info`） |
| `login-gateway-plan.md` | 规划 | 🚧 进行中 | P1–P5 均已落地，真实渠道校验器（HTTP 验签）、真实资源库只读集成用例、环回端到端联调已完成（`loginserver` 58 条用例，2 条真实库用例缺省跳过）；剩：真实 Redis + 真实分片库的部署联调。2026-12-11 清理生产代码残留的 3 处监视器锁（`ResourceZoneDirectory` 刷新互斥、`TokenBucketRateLimiter` 桶表互斥，改用 `ReentrantLock`），全仓 `SourceHygieneTest` 恢复通过 |
| `payment-callback-plan.md` | 规划 | 📝 草案 | 未实施；下一步 P0（冻结订单状态机与 `user.pay.deliver` 契约） |
| `baseline-2026-10-28-T00.md` | 基线记录 | ✅ 已完成（T00） | 编译与单测有证据；集成 / 进程启动 / 业务闭环未验证 |
| `classification-and-dependencies-2026-10-30.md` | 盘点 | ✅ 已完成（C01 + S01 + DEP01） | 只做盘点与结论，不改代码 |

## 二、长期参考文档（非一次性任务）

| 文档 | 用途 |
|---|---|
| `user-guide.md` | 使用手册：跑起来、接客户端、改配置、排障、压测 |
| `development-index.md` | 开发索引：改什么 → 读哪里 |
| `database-schema.md` | 数据库结构索引与初始化流程（建表 SQL 在 `db/schema/`） |
| `config-strategy.md` | 内容表 / 运营参数 / 常量的配置方案 |
| `storage-modes.md` | 三种写模式与落库顺序的不变量 |
| `dependency-exit.md` | 兼作长期进度表（见上） |

## 三、已知的文档不一致（待处理）

1. `actor-improvement-and-config-simplification-plan-2026-12-04.md` 的配置形态章节已被取代，
   照它写配置会启动失败（文档自身已加警告）。
2. `generic-item-system-2026-11-24.md` 与 `reliable-delivery-design-2026-11-24.md` 的写路径
   描述已被 2026-12-03 的修订覆盖，阅读时以各自开头的横幅与 `storage-modes.md` 为准。