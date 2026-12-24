# 奖励邮件：把 GM 直发改成「写邮件 + 玩家领取」（2026-11-27）

**状态：🚧 实施中（2026-12-13 已完成主体收口与全服模板编码；2026-12-23 真实 MySQL 5.7 DDL/迁移、并发发号与双分片已验收，多 JVM 与 GM HTTP→RPC→领取端到端待补）。**

> **2026-12-23 验收**：真实 MySQL 5.7.44 上 `13-platform_gm.schema.sql` / `20-user_z.schema.sql`
> 各连续两遍退出码 0；新增 `db/history/2026-12-23/10-mail-seq-init.sql`（已有库按
> `GREATEST(NextMailId, MAX(MailId)+1)` 幂等初始化序号，只前进不调低）；旧结构模拟迁移与
> 并发发号通过（`MailIdsTest` 4 条、邮件真库 43 条 0 失败）。**双分片**：新增
> `DualShardMailRealDbTest` 3 条，在两个真实分片库验证普通邮件/广播懒状态/广播领取均按
> 收件人区号前缀路由且互不污染；mainserver 邮件测试包 31 条 0 失败。证据
> `platform-results/2026-12-23_mail-real-db/`。

> **2026-12-13 修订（当前施工口径）**：
> 1. 指定少数玩家改走 GM → mainserver `user.mail.send` RPC，**不写 outbox**；`user_mail_outbox` 只承接历史待投递行。
> 2. 全服/原始区/合服单元邮件采用 `platform_gm.mail_broadcast` + `mail_broadcast_zone` 模板，**不按玩家复制**；玩家已读/领取懒写入 `user_z*.mail_broadcast_state`。
> 3. 广播在玩家协议中使用负数虚拟 `mailId = -broadcastId`；是否包含未来角色由 `IncludeFuture` 决定，UNIT 范围在创建时冻结原始区。
> 4. 普通邮件改用 `user_mail_seq` 持久发号，删除后不回退；`ClaimCommandId` 保存领取命令身份，旧行回退 `mail:<userId>:<mailId>`。
> 5. 普通已投递邮件不撤回；PENDING 历史行可撤。广播用 `TERMINATED` 停止新领取，不追回已领物品。
> 6. 以下旧段落中的 `platform_mail`、`AUTO_INCREMENT`、`MAX+1`、`mail:<MailId>`、满 100 拒收、已投递未领取可撤均为**历史方案**，不再作为实现依据。
>
> **2026-12-03 修订（历史）**：邮件改属**玩家分片** —— `user_mail` 与 `user_item` 同库
> （`user_z<originZoneId>`，DDL 在 `db/schema/20-user_z.schema.sql`），GM 只写
> `platform_gm.user_mail_outbox`，由离线投递器 `MailOutboxDeliverMain` 按 `userId` 落到分片。
> `platform_mail` 库已删除，`MailId` 也不再用 `AUTO_INCREMENT`（由 `LocalIdGenerator` 在应用侧生成）。
>
> **2026-12-04 改名**：表名 `gm_mail` → `user_mail`（outbox `gm_mail_outbox` → `user_mail_outbox`）。
> 理由：本表是**玩家的邮箱**；`gm_mail` 应留给「GM 下发的条件邮件」（玩家达到条件才可领）。
> 下文出现的 `gm_mail` 都是**当时的表名**，不代表当前结构。
> 结构以 `db/schema/20-user_z.schema.sql` 与 `docs/reference/database-schema.md` §4.6f/§4.6h 为准。

**已完成（2026-11-30）**：
- DDL：`game-platform/db/schema/14-platform-mail.sql`（`gm_mail`）+ `00-server.create-databases.sql` 加 `platform_mail` 库；
  本机 MySQL 5.7 两遍退出码 0，15 列齐全。
- 共享层 `misc.mail`：`MailType`（SYSTEM / ACTIVITY / COMPENSATION）、
  `MailAttachment` / `MailAttachments`（`type:defineId:amount;…` 与 `gm_item_command.ItemsText` 同格式）、
  `Mail`（`claimableAt` 唯一判据）、`MailDraft`、`MailboxStore` + `JdbcMailboxStore`。
- 游戏服 `MailboxService`（列表 / 已读 / 领取）：**先发物品、后标记已领取**，
  命令身份 `mail:<MailId>`，判重由 `user_item_command` 闭合。
- 用例：`misc` 的 `MailModelTest` 10 条 + `JdbcMailboxStoreTest` 7 条（真库，含 8 线程并发领取只成功一次）；
  `mainserver` 的 `MailboxServiceTest` 7 条（真库：幂等、崩溃自愈、并发、过期、别人的邮件、无附件公告）。
- 顺带修掉一个真实缺陷：`LAST_INSERT_ID()` 是连接级状态，`Jdbc` 每次调用借新连接 →
  新增 `Jdbc.insertAndReturnId(...)`（同连接内 INSERT + 取自增），已写进根规则。

**未完成**：GM 侧写邮件接口与页面、`game-platform/proto` 邮件消息 + 游戏服 handler、`database-schema.md` 清单更新。

**为什么当初待定**：这条线已经拓展得比原规划大得多，而原规划（配置表迁移链、跨表业务校验、
枚举别名、可视化、发布落库）本身还没做完。邮件系统要新开一个库、一套领取链路和一组业务规则，
现在推广会让两边的进度都变慢。

**重启条件**（满足任一条再回到本文）：

1. 原配置规划里的待办清空或进入收尾（见交接文件「待办」）；
2. 真实需求要求「奖励不能立即到账」或「必须由玩家确认领取」；
3. 需要发「大批量、可撤回、有有效期」的奖励 —— 这几种用直发做不出来。

**本文只作设计留档**：不改代码、不建表、不进 `database-schema.md` 的现行表清单。
建表 SQL 落地时放 `game-platform/db/schema/`，本文不维护第二份 DDL。

## 1. 为什么改

GM 直发（`user.item.grant`）要**当场改玩家库存**，于是「钱动了」与「这条命令做过了」
必须同时成立 —— 而它们是两条 SQL，中间有一个崩溃窗口（详见
`reliable-delivery-design-2026-11-24.md` §3.2 与 §3.2.5）。

邮件把这件事拆成两次独立动作：

| 动作 | 谁做 | 改动什么 | 原子性 |
|---|---|---|---|
| 写邮件 | GM → 游戏服 | 只插一行 `gm_mail` | **单行 INSERT，天然原子** |
| 领取 | 玩家 → 游戏服 | 走已有的发放路径（判重 + 写闸门） | 已有保证 |

**关键差别**：GM 不再碰库存，所以不存在「库存与命令结果共同提交」这个跨表边界。
GM 侧要回答的问题从「发到了没有」变成「邮件写进去没有」，而后者是单条语句。

## 2. 与 GM 直发的分工

- **默认走邮件**：活动奖励、补偿、运营发放、批量发放；
- **仍走直发**（`user.item.grant`）：必须立即到账、玩家没有「领取」这一步的场景，
  例如客服在线补偿、追扣（负数）、跨服结算；
- 直发那条路径的原子边界仍按 `reliable-delivery-design` 的四个方案待定
  （2026-11-27 讨论过：D 事务 / A PENDING 意图行 / B 流水当幂等键 / C 保持现状）。

## 3. 数据形状

**库**：新建 `platform_mail`（**不与 `platform_item` 合并**）。
理由：邮件有独立的保留期与清理策略 —— 过期邮件要按时间删除/归档，而
`user_item` 是权威资产，**永远不能按时间清**。两套生命周期放一个库只会让清理脚本危险。

**表**：`gm_mail`（一条发送 = 一行）。

| 字段 | 类型 | 说明 |
|---|---|---|
| `MailId` | BIGINT AUTO_INCREMENT | 主键；**领取时的命令身份由它派生**（`mail:<MailId>`） |
| `UserId` | BIGINT | 收件人 |
| `Title` / `Body` | VARCHAR | 标题与正文（正文纯文本，不渲染 HTML） |
| `Attachments` | TEXT | **规范化文本** `type:defineId:amount;...`（与 `gm_item_command.ItemsText` 同款） |
| `Operator` | VARCHAR(64) | 谁发的（GM 认证会话产生，不接受请求体里的身份） |
| `Reason` | VARCHAR(32) | 变更原因（`ItemChangeReason` 常量） |
| `CreatedAtMs` / `ExpireAtMs` | BIGINT | 发送时刻 / 过期时刻 |
| `ClaimedAtMs` | BIGINT NULL | 领取时刻；NULL = 未领 |

**附件必须放在同一行**（文本列），不能用「邮件表 + 附件子表」：
两张表就是两条语句，刚绕开的原子边界又回来了。

## 4. 领取时序（先发后标记）

```
1. 生成稳定命令身份：commandId = "mail:" + MailId
2. UserItemWriteGate.call(userId, () -> service.grant(
        ItemChangeContext.of(userId, MAIL_CLAIM, commandId, items)))
3. 成功后：UPDATE gm_mail SET ClaimedAtMs = ? WHERE MailId = ? AND ClaimedAtMs IS NULL
   （条件里还要带 ExpireAtMs > now —— 过期不允许领）
```

**为什么先发后标记，而不是先抢占再发**：

| 顺序 | 崩在中间的后果 | 处置 |
|---|---|---|
| 先标记 → 再发 | 邮件显示已领、物品没到 | 要补偿（把标记改回去）或人工补发 |
| **先发 → 再标记** | 邮件显示未领、物品已到 | **玩家再点一次即可自愈**：判重命中 → 重放原结果 → 补上标记 |

「先发后标记」之所以安全，是因为命令身份来自邮件（`mail:<MailId>` 永远不变），
所以重复领取一定被 `user_item_command` 判重挡成「重放」。**并发重复点击**也安全：
两次都会调发放，一次真正执行、一次重放，然后两次都把标记写上（幂等 UPDATE）。

## 5. 与写缓存的关系（2026-11-27 用户定）

> **2026-12-03 更新**：邮件本身仍是立即写（`gm_mail`，跨进程可见）；但**领取**现在跨两种模式 ——
> 物品余额是快照，邮件标记是立即写，所以必须先 `flushOwner(userId)` 再 `store.claim`
> （见 `docs/reference/storage-modes.md` §5）。

**邮件插入可以走异步 / 缓存，不需要同步刷库。**

理由：每条邮件都是**独立的新记录**，不是一条需要判重的命令。

- 缓存没刷就崩 → 最多丢一封邮件；
- GM 侧看到的是「未确认/失败」，重发会生成**新的** `MailId`；
- 因为新邮件是新记录，不存在「同一条命令被应用两次」的问题。

对比：GM **直发**（`user.item.grant`）自 2026-11-30 起**也走游戏服自己的刷库节奏**，
不再在回 `COMMITTED` 前同步刷库 —— 两者在「落盘时机」上已经没有区别，
区别只剩「邮件是新记录、直发是命令」这一层幂等语义。

**可选的小改进**（成本一条 INSERT）：若希望 GM 页面不出现「显示已发送、其实丢了」，
可以在回复前把这一封刷一次。不刷也能接受，这是用户 2026-11-27 明确的选择。

## 6. 与现有组件的关系

| 组件 | 在邮件链路里的角色 |
|---|---|
| `UserItemService.grant` | 领取时的实际发放口（**不变**） |
| `UserItemWriteGate` | 领取时的串行化（在线 Actor / 离线锁，**不变**） |
| `user_item_command` | 判重；命令身份 = `mail:<MailId>`，所以重试永不重复发放 |
| `ItemChangeReason` | 需要新增 `MAIL_CLAIM`（实现时加，只增不改） |
| `gm_item_command` | 只服务「直发」这条例外路径（不变） |
| `gm_audit_log` | 仍然记「谁调了发邮件接口」；与邮件表是两件事（审计是证据，邮件是业务数据） |

## 7. 待确认的规则（实现前必须定）

| 规则 | 建议默认 | 不定会怎样 |
|---|---|---|
| 过期 | 30 天；过期即不可领，**不自动补发** | 清理任务与「过期前提醒」都要依赖它 |
| 撤回 | 只允许撤回**未领取**的邮件（一条条件 UPDATE） | 撤回已领取的邮件等于扣款，是另一条命令 |
| 附件上限 | 单项数 ≤ 100（与协议 `MAX_ITEMS` 一致）、单封总量上限另定 | 邮件行大小与领取耗时 |
| 邮箱上限 | 每人 N 封（建议 100）；满了**拒绝发送**并回明确原因 | 静默丢邮件比发不出去更糟 |
| 批量发送 | 每人一封（N 行），不做「一行群发」 | 一行群发会让「谁领了」无法记录 |
| 领取时机 | 只允许**在线**领取（走 Actor） | 离线领取要另设路径（登录时自动领？） |
| 已读/未读 | 先不做，但表要能加（`ReadAtMs`） | 加列是 DDL 变更，先想清楚 |
| 邮件类型 | 系统 / 活动 / 补偿（影响能否删除、能否撤回） | 页面分类与权限 |

## 8. 验收判据（实现时用）

1. ~~同一封邮件并发领取 8 次 → 物品只加一次，8 次都返回成功（重放）~~
   **（2026-11-30 实测修正）**：8 次里 **1 次 `CLAIMED`、7 次 `NOT_CLAIMABLE`，物品只加一次**。
   原因：领取必须在用户串行上下文（Actor / 写闸门）里跑，串行之后第二次就已经看到
   「已领取」，直接返回 `NOT_CLAIMABLE` —— 比"7 次重放成功"更诚实（玩家会被告知已经领过）。
   同时实测：**若绕过串行上下文**并发调 `UserItemService.grant`（同一 `commandId`），
   `JdbcItemCommandRecordStore` 会抛「命令记录被写入了两次」—— 那是它刻意保留的
   并发暴露机制，不是缺陷。所以「并发安全」的前提是串行化，不是判重能替代的。
2. 领取过程中杀掉进程（发完、标记前）→ 重启后再领 → 判重命中、物品不重复；
3. 过期邮件不可领取（条件 UPDATE 与发放前都拦）；
4. 邮箱满时发送失败并回明确原因（不静默丢）；
5. 邮件行的附件文本被手工改坏 → 领取时报错并指出是哪一段（与 `gm_item_command` 同款）；
6. 缓存未刷时崩溃 → 邮件丢失可接受（用户 2026-11-27 定），但 GM 侧不能显示「已发送」。
