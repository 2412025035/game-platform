# 可靠投递：第一阶段设计（2026-11-24）

> 依据：`platform-refactor-plan.md` §12.2。本文只做**场景选定与边界核对**，不建表、不改代码。
> 目标是把「不可丢」这件事从形容词变成可验收的判据，再决定要不要落持久化投递链。

## 1. 现状核对（可复核）

| 写入路径 | 当前语义 | 崩溃/失败时 | 依据 |
|---|---|---|---|
| 日在线秒数（`UserOnlineRecord` / `AccountOnlineRecord`） | 尽力而为：失败入进程内队列，最多再试 2 次，队列 1024 用户，30s 冷却 | **进程崩溃即丢**；库长期不可用时 3 次后丢弃并 WARN | `UserOnlineSaveRetryQueue` 类注释；`mainserver/docs/lifecycle-and-concurrency.md` §9.3 |
| 累计在线秒数（`updateOnUserLogout`） | 同步一次写 | 失败即丢（不影响日在线秒数那条） | 同上 §9 |
| 用户登录位置（Redis `sloc_` / `sploc_`） | 登录主链同步写，**失败即登录失败** | 不会「登录成功但位置丢」 | `SessionHelper.registerUserLocation` 类注释 |
| GM 踢人（`user.call.kickOut`） | at-most-once + 内存去重（64 条 FIFO）+ 结论重放 | 进程重启后去重表清空 | `RequestIdDedup` 类注释 |
| 玩家登录位置以外的账号/用户数据 | 单条 `INSERT ... ON DUPLICATE KEY UPDATE` | 由调用方决定是否重试 | `UserDAO` / `AccountDAO` 的 SQL 常量 |

**结论**：目前**没有任何**「已受理即保证最终有结果」的写入路径。所有写入都是
「尽力而为 + 失败可见」。这正是 §12.2 要补的缺口，也是为什么不能把当前踢人机制
直接推广到财产类操作。

## 2. 三条候选场景

| 场景 | 是否逐笔 | 原子性边界 | 现有实现 | 作为第一条的难度 |
|---|---|---|---|---|
| **A. 补偿/发奖**（GM 或运营给一批 userId 发东西） | 是（每笔独立） | 业务表一条 upsert 就能同时落「余额/道具」与「幂等键」 | **无**（`admin` 包下没有任何奖励发放代码） | 中：需要业务方定义奖励落库表与幂等键来源 |
| **B. 在线秒数可靠化** | 否（绝对值快照覆盖） | 两张表（用户维度 + 账号维度）**不是同一条 SQL** | 已有进程内队列 | 中偏高：要改既有语义，且两张表无法单条 SQL 原子落库 |
| **C. 跨服活动开启通知** | 否（通知） | 无业务状态，幂等性取决于活动实现 | RPC04 通道已有 | 低，但**不是**「不可丢业务状态」，做它证明不了财产类能力 |

**推荐 A**。理由：

1. 只有它同时满足「逐笔」「单条 SQL 可原子」「失败代价是真实财产」三条；
2. B 的两张表天然跨语句，会第一次就撞上「游戏服不引入显式事务」这条硬约束，
   而结论大概率是「改成一条 SQL 或放弃」，先做 A 能避免把边界问题混进传输问题；
3. C 只是通知，做完之后「重启不丢」这件事仍然是未验证状态。

## 3. A 的第一阶段：需要先定三件事（**待拍板**）

| # | 要定什么 | 为什么不能替他定 | 建议默认 |
|---|---|---|---|
| 1 | **发什么、写到哪张表** | 奖励内容决定表结构与原子性形状；本工程当前没有任何奖励表 | 新增 `platform` 自有库表（例如 `platform_delivery` 下的 `player_reward`），不放外部 `pjc5_*` 库 |
| 2 | **幂等键的来源** | 「谁点的、点了哪一批、第几个目标」决定重试能否复用同一个键 | 调用方生成 `requestId`，按目标派生 `<requestId>/<userId>`（与 GM 踢人同一口径） |
| 3 | **确认点在哪** | 「已受理」「处理中」「已入库」三者必须能被外部观察到，否则运维只能猜 | 「业务表那条 upsert 成功」才算完成；在此之前一律回「处理中/未知」，不报成功 |

另外两项**建议直接沿用**现有约定，不必单独拍板：

- **不引入消息中间件**：先用 `data-support` 的 `Jdbc` + 一张投递记录表；积压实测不满足时再选型。
- **游戏服不加显式事务**：业务落库与幂等判据必须是**同一条 SQL**（`INSERT ... ON DUPLICATE KEY UPDATE`
  或带幂等键唯一索引的条件更新）。做不到就停下来重新设计，不用「两步写 + 补偿」硬凑。

## 4. 预期形状（草案，未执行）

### 4.1 表（草案，落地时进 `platform/db/12-platform-delivery.sql`）

```sql
-- 业务表：一笔奖励就是一行，幂等键建唯一索引
CREATE TABLE IF NOT EXISTS `player_reward` (
  `IdempotencyKey` VARCHAR(160) NOT NULL,
  `UserId`         BIGINT      NOT NULL,
  `RewardCode`     VARCHAR(64) NOT NULL,
  `Amount`         INT         NOT NULL,
  `Operator`       VARCHAR(64) NOT NULL,
  `CreatedAtMs`    BIGINT      NOT NULL,
  PRIMARY KEY (`IdempotencyKey`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 投递记录：只记录「受理过什么」，不是业务状态
CREATE TABLE IF NOT EXISTS `delivery_record` (
  `RequestId`    VARCHAR(96)  NOT NULL,
  `Operation`    VARCHAR(64)  NOT NULL,
  `TargetUserId` BIGINT       NOT NULL,
  `PayloadDigest` CHAR(32)    NOT NULL,
  `State`        VARCHAR(16)  NOT NULL,  -- ACCEPTED / SUCCEEDED / FAILED / EXPIRED
  `Attempts`     INT          NOT NULL,
  `LastError`    VARCHAR(255) NULL,
  `UpdatedAtMs`  BIGINT       NOT NULL,
  PRIMARY KEY (`RequestId`),
  KEY `Idx_State_Updated` (`State`, `UpdatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

两条设计约束：

- **`player_reward` 的幂等键是业务判据**，`delivery_record` 只是运维视图。
  只有前者能回答「这笔到底发没发」；后者丢了不影响正确性。
- **`PayloadDigest`** 用来挡住「同键不同内容」：同 `requestId` 换了金额必须拒绝，
  而不是把旧结果当新结果返回。

### 4.2 完成判据（单条 SQL）

```sql
INSERT INTO `player_reward`(`IdempotencyKey`,`UserId`,`RewardCode`,`Amount`,`Operator`,`CreatedAtMs`)
VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE `IdempotencyKey` = `IdempotencyKey`;
```

- `affectedRows = 1` → **本次真的插入**（完成）；
- `affectedRows = 0` → **之前已经发过**（幂等重放，也算完成，但结论是 `duplicate`）；
- 语句失败 → **未完成**，结果未知，由调用方决定是否用同一键重试。

这里不需要事务：一条语句要么生效要么没生效。

## 5. 验收判据（落地时必须逐条有证据）

| # | 注入/场景 | 期望 |
|---|---|---|
| 1 | 同一幂等键连发两次 | 只有一行；第二次结论 `duplicate`，**不报失败** |
| 2 | 同 `requestId` 换金额 | 显式拒绝（`DIGEST_MISMATCH`），不静默按旧结果返回 |
| 3 | 写库抛异常 | 受理状态停在 `ACCEPTED`/`FAILED` 且 `LastError` 有原因；**不报成功** |
| 4 | 进程在「受理后、写库前」被杀 | 重启后记录仍是 `ACCEPTED`，可被重放器认领 |
| 5 | 进程在「写库成功、更新记录前」被杀 | 重放时命中业务表幂等键 → `duplicate`，**不会发两次** |
| 6 | 重放器重复认领同一记录 | 靠状态条件更新（`WHERE State='ACCEPTED'`）只有一个成功 |
| 7 | 记录过期（超过保留期） | 显式 `EXPIRED`，可查询、可人工处理，不静默删除 |

第 4/5 条是这套设计的核心：**业务表幂等键决定正确性，投递记录只决定可运维性**。

## 6. 观测

沿用现有出口（`EngineCounterSink` → `print_info` 的 `counters.*`），至少四个序列：

`Delivery|accepted` / `Delivery|duplicate` / `Delivery|failed` / `Delivery|replayed`。

不做：单独的指标后端、Prometheus 导出、消息队列积压面板。

## 7. 明确不做

- 不建通用远程任务队列（RPC04 的结论仍然有效：契约随真实调用方落地）；
- 不承诺端到端 exactly-once，只承诺「财产副作用至多一次 + 已受理必有可见结果」；
- 不给所有写入加持久化（在线秒数那种快照语义继续用有界重试）；
- 不引入 Kafka/RabbitMQ（先证明存储轮询不够用）。

## 8. 与既有文档的关系

| 文档 | 关系 |
|---|---|
| `platform-refactor-plan.md` §12.2 | 上游规划；本文是它的第一阶段产出 |
| `docs/rpc04-task-contract-design-2026-11-23.md` §3.4 | 传输侧语义（at-most-once + requestId 去重）；本文补的是**存储侧**语义 |
| `docs/database-schema.md` §八规则 | 落地时建表 SQL 进 `platform/db/12-*.sql`，清单同步到那份文件 |
| `mainserver/docs/lifecycle-and-concurrency.md` §9.3 | 现有「尽力而为」队列的边界，不要把它当成可靠投递 |
