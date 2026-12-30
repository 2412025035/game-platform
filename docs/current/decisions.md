# 现行技术决策与口径冲突裁决（2026-12-29）

> 规则见 `docs/rules.md`；历史取代关系见 `docs/plans/plan-active.md`「已被取代 / 仅作历史的设计」。
> 本表只列**现行裁决**；冲突时以本表为准，旧文就地保留作历史。

| 议题 | 现行裁决 | 权威出处 | 已废止 / 历史口径 |
|---|---|---|---|
| 完整性（最高优先） | 目标语义成为唯一语义：无双代码、无旧语义静默回落、无「为旧调用方保留」的构造器/标志/入口、无隐式默认；只允许三种带终点迁移机制 | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §1 | 永久兼容开关、默认回旧路径、无删除工单的双读双写 |
| 房间 / 匹配承载 | `RoomType` + `GamePlugin` SPI；`RoomUnit`/`MatchUnit` purpose 中性 `room`/`match`；语义化 RPC 全带 `leaseEpoch`；`games/doudizhu` 并入 `games/doudizhu-room`；不做兼容垫片 | `archive/plans/done/room-refactor-plan-2026-12-27.md` | `room.command` 透传、`DEFAULT_ROOM_TYPE="doudizhu"`、`ddz-*` purpose、`games/doudizhu` 模块 |
| 跨服匹配真实入口 | 路径 A `room.enter{leaseEpoch}` 唯一；`enterByTicket`/`linkMode` 与票据链路已于 2026-12-30 删除 | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.7 | A5-L 不下发客户端的票据闭环与路径 B 占位 |
| 灰度策略选择器 | 一致性边界是唯一判据；按层分桶独立；无按组观测与可执行一键回滚不放 5% | `docs/plans/todo/canary-release-master-plan-2026-12-24.md` §1–§3、§5 | 用灰度掩盖逻辑 bug 或以灰度替代数据迁移 |
| 服务端玩法规则 | 首选控制面统一归属的进程组灰度（M0–M3），**C1 同服按账号分池删除、不做** | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.5 | `canary-release-scope-and-upgrade-plan-2026-12-24.md` C1/S4 备选 |
| 路由权威 | M2 上线后控制面版本化快照为唯一权威，静态 `ZoneUnit.NodeId` 目录导入后删除；TTL/`HELD`/`state!=ACTIVE` 一律 fail-closed | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.1 | `ZoneRoute` 3 参构造 + `USE_DEFAULT_PEER=null`、快照失效回落静态 peer |
| 控制面安全 | 控制面与 GM 发布接口统一认证，`operator` 只来自认证主体；`force`/`HOLD`/`system:auto-failover` 走同一审批与审计 | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.2 | `PlacementControlController` body/`X-Operator` 自报操作者、只绑回环即免鉴权 |
| 归属缺行语义 | 写闸、登录闸、`PlacementRuntime.decisionOf` 对缺行/过期/`UNKNOWN` 一律 `NOT_OWNER` fail-closed | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.2 | M1 `UNKNOWN→放行` 与「回滚到 M0 静态口径」 |
| 协议演进 | 在当前唯一 `.proto` 上生成基线；删字段/改号/改类型/复用已发布号即拒绝；内部 RPC 原子切换，不建双版本接收端 | `archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md` + `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.4 | `platform-refactor-plan-10-rpc.md` §10.2「删除字段保留编号/名称」 |
| 测试与外部依赖 | 默认 `mvn test` 连本机真库与真 Redis（Redis 地址默认读资源库 `redissource` 的 `session` 节点，`-Dplatform.redis.endpoint=host:port` 可覆盖；读取失败直接失败不跳过）；Luban 默认读 `tools/config-export/luban.properties`（`--luban` / `LUBAN_EXE` / `LUBAN_HOME` 仍优先）；重型验收（三服 E2E / 压测 / 混沌）不随默认全量执行，显式 `-Dtest` 运行且缺 Redis 参数即失败；其余平台/工具条件跳过须登记在 `scripts/verification-baseline.json` 的 `skipAllowlist`（类 → 期望跳过数 + 原因），未登记或数量变化即红 | `docs/current/verification.md` §1 + `archive/plans/done/llm-context-cleanup-2026-12-29.md` §2.2 + `scripts/verification-baseline.json` | 旧口径：重型/Redis 用例在默认全量里 `Assume` 跳过；`-Preal-db-tests` 才启真库 |
| 风控快照 | 唯一文本编码（只认 `entity=` 行，玩家维度为 `entity=u:<id>`）；v1 `level=` 行双写双读已于 2026-12-30 删除；账号-渠道唯一权威 `account2channel`；按组 fail-closed 或降级到更严格本地额度 | `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.8 | `RiskSnapshot` v1/v2 双文本、`account` 行渠道兼容列 |
| 客户端加载 | 方案 A（固定引导页 + SW build 桶）已端到端生效；方案 B 外壳拆分按触发条件启动 | `archive/plans/done/a0-a6-client-loading-design-2026-12-24.md` | 「W1 仅已落地、加载链路未接」（2026-12-24 历史评估） |
| 依赖版本 | gRPC 1.86.0 / protobuf 4.36.2 / netty 4.2.22.Final；外部 `com.legacy.*` 0 条 | `archive/plans/done/dependency-consolidation-plan-2026-12-24.md` §7.1、`archive/plans/done/dependency-exit.md` | `archive/module-docs/platform-refactor/10-rpc-history-2026-11.md` §10.6.1（2026-12-01/25 版本更新块） |

## 历史登记与收口口径

- 已完成清单与证据：`archive/plans/plan-done.md`；未完成登记：`docs/plans/plan-active.md`。
- 历史状态总表已于 2026-12-28 **冻结为只读历史快照**（见 `docs/README.md`），不再逐文档维护；若发现状态冲突，以上表与两份索引为准。
- 已被取代章节的原始出处登记在 `docs/plans/plan-active.md`「已被取代 / 仅作历史的设计」；原文件就地保留，不删除历史。
