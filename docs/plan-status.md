# 规划与设计文档状态总览

> **用途**：一眼看出 `docs/` 下每份规划 / 设计文档的当前状态，不用逐个打开。
> **最后核对**：2026-12-13（本次复核 `login-gateway-plan.md` 对应行；其余沿用 2026-12-12 核对结果，进度细节以各文档自身为准）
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
| `actor-lane-and-scope-refactor-2026-12-09.md` | 设计 | ✅ 已完成（T01–T21，2026-12-12） | 全模块实测 0 失败（actor 216/226、mainserver 1081、engine 384、crossserver 71、windowbench 329、engine-demo 17、ops 88），8 份 `*-javadoc.jar` 已生成；T21 12 条注入留档见 `platform-results/2026-12-12_actor-lane-baseline/` |
| `actor-lane-and-scope-refactor-tasks-2026-12-09.md` | 任务编排 | ✅ 已完成（T01–T21） | 头部已回写「已落地」；**逐条状态见 §1 总览表「状态」列**（T01 补记，其余已完成）。测试类 `Module*`→`Type*` 改名（17 个文件 + pom + copilot-instructions）已完成；**生产 API 的 `Module` 命名**（约 20 符号 / 135 处）作为独立项未做，不影响本任务收口 |
| `actor-improvement-and-config-simplification-plan-2026-12-04.md` | 实施规划 | ✅ 已收尾（原 Phase 2 以新模型落地） | Phase 1 / 3 / 4 主体早已完成；2026-12-13 清完旧配置模型残留、接通 `<Type cap>` 与未匹配启动校验、迁移 windowbench。配置以 lane/type 新模型为准，见 `.trae/documents/actor-improvement-completion_plan.md` 与原文档末尾收尾记录 |
| `generic-item-system-2026-11-24.md` | 设计 | 🚧 进行中（**ITEM02 读侧补强、ITEM03 余额缓存整批原子已验收**；持久化修订/提交边界、重启判重窗口、ITEM04 预览/审批待做） | ITEM01 已完成；ITEM02 / 03 / 04 部分完成。已交付查询 RPC、幂等发放、GM 受理、崩溃对账、同用户兑换及内部 `user.item.exchange`（未接 GM / 具体玩法）。**2026-12-12 验收**：①读侧 `source=owner`、`online`、`userExists`、`revisionScope=cache` 已展示到 GM，前端构建与 `GmWebBundleTest` 4 条通过；②`SnapshotItemStore.applyDeltas` 将一条命令的跨类型余额变化一次发布，失败不留前项、版本不推进，物品面回归 185 条 mainserver 用例 0 失败（11 条环境跳过，`SnapshotItemStoreTest` 6 条）。**边界**：ITEM02 的跨重启持久化修订及条件读写未做；ITEM03 仅余额缓存整批原子，余额与命令/流水仍非同一持久化事务，重启判重窗口按既有裁决保留；ITEM04 预览/审批未做。D1–D5 与 2026-12-11 四项裁决详见文档 §4.3、§7 |
| `mail-delivery-design-2026-11-27.md` | 设计 | 🚧 进行中 | 2026-11-30 决定实施；2026-12-03 修订为玩家分片 + outbox 投递 |
| `reliable-delivery-design-2026-11-24.md` | 设计 | 🚧 进行中 | GM 侧受理状态机已实现；游戏服侧提交边界后续更新 |
| `rpc04-task-contract-design-2026-11-23.md` | 设计草案 | 📝 草案 | 只定契约与判据，尚未写代码 |
| `zone-model-and-rpc-design-2026-10-30.md` | 设计 | 📚 参考 | M01 + W01 + RPC01 的设计交付物，含「建议 / 待确认」项 |
| `dbconnector-exit-plan.md` | 施工计划 | ✅ 已完成（S1–S5，2026-11-19） | `dbconnector` 已完全退出（含 test 作用域）：主源码零引用、`dependency:tree` 无该构件、三条 parity 改成 golden 向量（§15）；端到端 `LAUNCHER_OK`（§14）。进度总表仍以 `dependency-exit.md` 为准 |
| `dependency-exit.md` | 进度 | 🚧 进行中 | **外部依赖退出的当前状态唯一出处**（2026-11-18 起）；`com.legacy.*` 已归零，§6 热更三阶段（刷新 → 踢人 → 客户端握手 / 跨进程广播 / 失败计数接指标）全部收口（§6.8，2026-12-12）；仍未做的是外部指标后端（现为进程内聚合 + GM `print_info`） |
| `login-gateway-plan.md` | 规划 | 🚧 进行中（P6 已完成，后续项未做） | 2026-12-13 完成安全与契约闭环：选服改用 `loginTicket`、实名改用一次性 `idCardTicket`，RPC v2 返回实名状态/created/有效区服与地址，修复合服响应、原子会话轮换、在线管理员踢人撤销与账号/角色主体行恢复；收尾补齐流式重复 JSON 字段拒绝、实名长度校验，并避免归属迁移排空误撤 token。隔离 Docker + 真实 Redis/MySQL + mainserver 跑通 HTTP→`0_1`、合服 17→18、普通重连/轮换/管理员踢人、实名和真实资源库只读用例；最终网关 77 条（75 通过、2 跳过），mainserver 全量 1085 条（1056 通过、29 跳过、0 失败）。仍未做：`envId`、标签/注册上限/上次登录、跨节点选服、离线踢人；迁移双节点重连未实测；`accountidcard.Name` 的加密列类型需部署前核对（详见文档顶部风险） |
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

1. `actor-improvement-and-config-simplification-plan-2026-12-04.md` 的 Phase 2 配置形态章节仅作历史记录；
   现行配置以其顶部警告指向的 lane/type 文档与随包 XML 为准（2026-12-13 已补收尾记录）。
2. `generic-item-system-2026-11-24.md` 与 `reliable-delivery-design-2026-11-24.md` 的写路径
   描述已被 2026-12-03 的修订覆盖，阅读时以各自开头的横幅与 `storage-modes.md` 为准。