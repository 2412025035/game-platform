# 玩家分片库 `user_z<N>`：物品、结算与风控信号（`20-user_z.schema.sql`）

> **来源（2026-12-29 重组）**：原 `docs/reference/database-schema.md` §4.6c、§4.6h；正文原样迁移，小节号沿用原文；§4.6n 为同日按 DDL 补入的 `user_settlement` / `risk_signal_log`。
> 入口见 `docs/reference/database-schema.md`；同库的邮箱表见 `docs/reference/database/user-shard-mail.md`。DDL 唯一出处：`db/schema/20-user_z.schema.sql`。

### 4.6c 玩家分片库的 `user_item` / `user_item_ledger` / `user_item_command`（2026-11-24 加；2026-12-03 改属玩家分片）

通用物品原型的表。**余额表是权威，流水表只做审计，命令表做判重**（2026-11-26 用户定案）：
`user_item` 回答「现在有多少」，`user_item_ledger` 回答「这条命令当时改了什么、为什么」，
`user_item_command` 回答「这条命令做过没有、结果是什么」。 **2026-12-15 注：已接入 mainserver**（`itemStore` 扩展装配
`SnapshotItemStore` + `UserItemService`，
GM 经 `user.item.grant` / `snapshot` / `exchange` 互调访问，见 `rpc04-task-contract-design-2026-11-23.md` §9.2）。
用户库存的权威写入应归属于游戏服，不因数据在独立库就允许 GM 或跨服直接更新。

| 表                  | 用途                                                                                                                                                                                                                                         | 写模式与当前代码                                                                                                                                                                                                                                                                                                                                                                                            |
|---------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `user_item`         | **权威余额**：每个用户每个物品一行（数量 + 最后变更时间）                                                                                                                                                                                    | **SNAPSHOT**：缓存即权威，读只读缓存，定时整行绝对值写回。代码 `ItemSnapshot` / `ItemSnapshotSource` / `SnapshotItemStore`（`SnapshotStore` 提供版本与脏标记）                                                                                                                                                                                                                                              |
| `user_item_ledger`  | **审计流水**：唯一键 `(CommandId, ItemType, DefineId)`，`Delta` 可正可负，带 `PayloadDigest` 与 `Reason`；另有溢出五列 `Requested` / `Granted` / `Overflow` / `Policy` / `Remainder`（`Delta = 0` 也允许，只要 `Overflow > 0` 有事实要解释） | **APPEND_ONLY**：入队后批量 INSERT，`ON DUPLICATE KEY UPDATE` 幂等。代码 `LedgerRow` / `LedgerJournalSink` / `JournalItemAuditStore`；**只追加、不汇总、不压缩、不清理**；哪些物品要记由 `ItemDefine.storage = ledger` 声明。溢出（截断 / 拒收 / 折算余数 / 转邮件）**与形态无关**一律出行：命令里有审计物品时与普通行按（类型, 定义 id）合并成一行，一个审计物品都没有时走 `ItemAuditStore.recordOverflow` |
| `user_item_command` | **命令记录（判重与结果）**：主键 `CommandId`，存请求载荷摘要、结果码、记录生成时间、操作者 `Operator` 与原因 `Reason`（2026-12-22 加，负余额/追缴可凭命令 + 原因 + 操作员解释）；不存结果详情                                                | **APPEND_ONLY**：同上。代码 `CommandRow` / `CommandJournalSink` / `JournalItemCommandRecordStore`（判重读「内存 + 库」）；**按时间清理**，保留窗口必须覆盖「客户端/上游会重试的那段时间」。清理工具 `com.zyd.game.misc.item.retention.ItemCommandRetentionMain`（离线 CLI，默认 dry-run，可按 `Idx_Created` 归档后再删）                                                                                    |

DDL 出处：`game-platform/db/schema/20-user_z.schema.sql`（应用到每个 `user_z<originZoneId>`，**脚本不含 `USE`**；
本地由 `LocalResourceDbInitializer` 应用到 `user_z18`）。
写模式由 `com.zyd.game.misc.storage.PlatformWriteModes` 统一声明（启动期登记，`StorageModeCoverageTest` 守着
「schema 里每张平台表都已登记」）。

当前结构的能力与边界：

- **玩家库分片由 `UserDbRouteTable` 决定（2026-12-04 起）**：物品库配置写
  `routingMode=zone-prefix` 时，三张表都按 `userId` 落到
  `user_z<originZoneId>`（表随库走 —— **每个玩家库都要建这三张表**）。
  部署步骤见 `mainserver/docs/own-engine-deployment/option-flags-content.md` §4.4a；
  证据 `ItemShardRoutingViaResourceDbTest`、`ItemShardRoutingTest`。 **`dbGroup=<库组名>` 模式已于 2026-12-04 退出**
  ：配了会在启动期失败并指名改用
  `routingMode=zone-prefix`（静默忽略会让部署方以为还在按库组分片）；

- **余额是快照（2026-12-03）**：读与写都只碰缓存（首次访问从库加载整份状态），
  刷库按 `item.flushIntervalMs`（默认 1 秒）把整行**绝对值**写回。
  所以**没有** `UPDATE ... WHERE Amount >= ?` 这条数据库条件更新 ——
  扣减的原子性改由「同一用户只有一个写者」保证（`UserItemWriteGate` / 用户 Actor），
  这是正确性前提，不是优化。写绝对值让重试幂等（不需要「已写组回并」）；
- **落库顺序是 快照 → 命令记录 → 流水**：命令记录早于余额落库的崩溃窗口是
  「重试被判重挡下、而余额还在内存」→ **静默少发**；余额早于命令记录则是重复发放
  （已接受的代价，可由对账发现）。顺序由组合根的 `OrderedFlushTarget` 保证；
- **跨模式提交**：邮件领取（`user_mail` 是立即写）必须先调 `durabilityBarrier.flushOwner(userId)`
  把余额刷进库，再标「已领取」。否则崩溃窗口是「邮件已领、物品在内存里丢了」，
  没有任何记录可重放（用例 `claimPersistsItemsBeforeMarkingClaimed`）；
- **队列满时溢出到本地 outbox**：`-Dcom.zyd.game.itemOutboxDir`（默认工作目录下的 `item-outbox`），
  库恢复后自动回放、成功一段删一段。它是本地持久卷上的最后一级缓冲，不是长期存储；
- **流水不是余额**：读路径只读缓存。不要用流水算余额，也不要「压缩」流水；
- **判重看命令表，不看流水**（2026-11-26 补）：流水只覆盖 `storage = ledger` 的物品，
  纯余额形态（`storage = balance`）在流水里一行都没有 —— 用流水判重会漏掉这类命令。
  因此判重依据是 `user_item_command`：同 `commandId` 同载荷 = 做过 → 返回原结果并跳过余额写入；
  同键不同载荷 → `ItemCommandConflictException`；
- **上限只能写前算**（读余额 + 本次增量）：**同一进程内**由 `UserItemWriteGate` 串行化后
  可以守住（2026-11-27 实测：8 线程 × 25 次对同一用户发上限 100 的物品 → 成功 **100**、
  余额 100、命令记录 100；去掉串行化同一用例得到 **104**）；**跨进程**同时写同一用户仍可被打破
  （切服/移交要先夺权）。
  闸门的路径是：在线投给该用户自己的 Actor，离线按 userId 加锁（256 片 `ReentrantLock`）；
  在线但 Actor 收不下（邮箱满/关闭中）时报「忙」而**不**就地执行 —— 就地执行会与排在
  Actor 里的写并发。闸门超时抛 `ItemWriteUnknownException`（结果未知，按原 `commandId` 重查）；
- **`ItemType` 是存储契约**：`currency`（货币）/ `prop`（道具）；改名需要数据迁移；
- **定义不在持有表里**：当前有 `ItemCatalogFile` 文件加载器，没有 `item_define` 表。
- **快照 + 追加日志（2026-12-03 已接运行期）**：余额走 `SnapshotStore`（缓存权威、
  定时整行绝对值写回）；命令记录与流水走 `AppendOnlyJournal`（入队后批量 INSERT、幂等、
  队列满溢出到本地 outbox）。`ItemStoreExtension` 按间隔批量刷（通用抽象 `misc.writebehind`：
  固定 200ms 节拍 + 运营参数 `item.flushIntervalMs`，默认 1000ms、可热改），
  关服时 8 秒预算内重试排空，仍失败则把内存里的待落库内容落盘 `item-flush-spill.jsonl`
  并在下次启动补写；outbox 段文件留在磁盘上，库恢复后自动回放。
  代价是**进程崩溃会丢「间隔 + 节拍」内的余额变更**（默认 1.2 秒）；正常关服不丢。 **GM 发放也走这个节奏**：`user.item.grant`
  不回「已落库」，`COMMITTED` 的含义是
  「已在内存中生效」；需要落库的跨模式步骤（邮件领取）用 `flushOwner` 定向刷。
  配置发布与版本语义见物品设计，不在这里重复维护。

物品系统的目标边界与原子持久化实验见 `generic-item-system-2026-11-24.md` §1、§5；
可靠命令见 `reliable-delivery-design-2026-11-24.md`。 **2026-12-15 注：本节早先写的「本次只是规划，没有更改现有
DDL」已过期** ——
三张表已落在 `db/schema/20-user_z.schema.sql`，表结构以该文件与本清单 §4.6c 为准。
未来的新修订/幂等结构必须在存储方案通过后同时更新 SQL 与本清单，不把原型的逐项增减
宣称为已具备可靠发放；也不在 GM 中直接装配这份仓储作为捷径。

### 4.6h 四张玩家资产表的生产归属（2026-12-02；2026-12-03 收敛为「只有分片」）

| 表                  | DDL 出处                      | 归属                   |
|---------------------|-------------------------------|------------------------|
| `user_item`         | `schema/20-user_z.schema.sql` | `user_z<originZoneId>` |
| `user_item_ledger`  | 同上                          | `user_z<originZoneId>` |
| `user_item_command` | 同上                          | `user_z<originZoneId>` |
| `user_mail`         | 同上                          | `user_z<originZoneId>` |

- **`user_mail` 不是 `gm_mail`**（2026-12-04 用户定）：本表是**玩家的邮箱**（键 `UserId`、读的人是玩家、
  领取写同一玩家的 `user_item`）。`gm_mail` 这个名字留给另一种东西 —— **GM 下发的条件邮件**
  （玩家达到某个条件时才可领取），那种表以「条件」为键。两个名字混用会让后来者以为邮箱在 GM 库，
  于是把「GM 受理」与「玩家资产」又搅在一起。GM 受理的那一侧叫 `platform_gm.user_mail_outbox`；
- **四张表的键不同，别一律按 id 查**：`user_item` 主键 `(UserId, ItemType, DefineId)`；
  `user_item_command` 主键 `CommandId`（全局，查询必须带 `UserId`）；
  `user_mail` 主键 `(UserId, MailId)` —— **`MailId` 只是该用户内的序号**，
  由投递器按用户 `MAX+1` 分配，投递幂等键是 `(UserId, OutboxId)`；
- **单元分片 `zone_u<unitId>` 目前只建库、无表**（2026-12-04 用户定：**按实际需要再设计表**，
  现在只需要「有这么一个库」）：它将来放**区服级共享资产**（具体是哪些表由需求决定，现在不预设）。
  本地已建空库 `zone_u18` 并登记 `logicdbsource`（组 `zoneunit`），
  `DdlBatchMain --scope=zone` 与文件名目标段 `zone_u` 都已就绪 —— 表设计出来后
  写一个 `NN-zone_u.schema.sql` 就能按分片下发，不需要改工具；
  切换 `zoneunit.ZoneDbName` 时只改 `'zone'` → `'zone_u18'` 一列（`ZoneDbRouter` 只认这一列，不猜库名）；

- **没有「单库模式」了**（2026-12-03 用户定）：原先 `platform_item` / `platform_mail` 是本地单库开发的占位，
  现在 `00-server.create-databases.sql` 不再建这两个库，`DdlScope` 也不再提供 `item` / `mail` 单库 scope。
  理由：按功能拆库（item 一个库、mail 一个库）与「玩家数据按 userId 归属」直接冲突 ——
  同一玩家的资产被拆到两个库，分片路由就得多维护两套，而两套必然漂移；
- **部署**：同一份 `20-user_z.schema.sql` 在每个 `user_z*` 上执行一遍（`DdlBatchMain --scope=user`）。
  脚本**不含 `USE`**：`DdlBatchMain` 对分片范围会直接拒绝含 `USE` 的脚本
  （否则脚本里的 `USE` 会把连接改道，报告写 `user_z7`、实际改的是别的库且不报错）；
- **路由唯一真源**：`gameserver/zone/config/UserDbRouteTable`（挂在 `ZoneTopologySnapshot` 上），
  经 `gameserver/db/shard/ZoneUserShardRouter` 把 `userId` 解成 `user_z<originZoneId>.<table>`。
  四张表**必须共用同一个路由**：各写一套的结果是「读 A 库、写 B 库」，两边日志都正常；
- **判重与查询必须带 `userId`**：`ItemCommandRecordStore.find(userId, commandId)`、
  `MailboxStore.find(userId, mailId)`、`MailboxStore.withdraw(userId, mailId, nowMs)`。
  没有 `userId` 的实现只能广播扫全库（`ShardedMailboxStore` 对旧方法**直接抛**）；
- **合服零迁移**：7 服玩家永远落 `user_z7`（`originZoneId` 是 id 的前缀，不随合服改变）。

### 4.6n 玩家分片库的 `user_settlement` / `risk_signal_log`（2026-12-23 / 2026-12-16 加；2026-12-29 补入清单）

| 表 | 用途 | 谁在用 |
|---|---|---|
| `user_settlement` | 跨服结算入账记录（P3，2026-12-23 加）：身份是 `(RoundId, UserId)`，一局一玩家只有一条；跨服重投、切主后重复投递、RPC 超时重试都带同一个 `roundId`，判「这局这个人算过了吗」只看本表。**先写本表（判重）再加分**：崩溃留下「有记录、分没加」可被对账发现，反过来不可自愈。`UserId` 是分片键（与物品/邮箱同源）；按时间清理（`Idx_Applied`），保留窗口须覆盖重试窗口 | `mainserver` 的 `com.zyd.game.gameserver.user.settlement.SettlementRecordStore`（`find(userId, roundId)`） |
| `risk_signal_log` | 风控行为信号（2026-12-16 加）：一条 = 谁、何时、哪条指令、间隔多少、结论如何（`ResultCode` = ALLOWED / GATE_REJECTED / THROTTLED / WHITELISTED）；**不记业务内容**（物品 / 坐标 / 聊天 / 完整 payload 一律不进）。主键 `(UserId, ServerTsMs, Seq, Cmd)`：重试与 outbox 回放命中同键即空操作（`ON DUPLICATE KEY UPDATE`），不用自增主键；`IntervalMs` = 与上一条同 `(UserId, Cmd)` 的间隔（-1 = 本进程内首条）；只按时间清理（`Idx_ServerTs`） | `mainserver` 的 `com.zyd.game.gameserver.risk.RiskSignalJournalSink`（APPEND_ONLY：有界队列 + 本地 outbox + 定时批量写，不阻塞玩家请求） |
