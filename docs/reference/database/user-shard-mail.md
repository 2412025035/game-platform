# 玩家分片库 `user_z<N>`：邮箱（`20-user_z.schema.sql`）

> **来源（2026-12-29 重组）**：原 `docs/reference/database-schema.md` §4.6g；正文原样迁移，小节号沿用原文。
> 入口见 `docs/reference/database-schema.md`；同库的物品/结算表见 `docs/reference/database/user-shard-item.md`。DDL 唯一出处：`db/schema/20-user_z.schema.sql`。

### 4.6g 玩家分片库的 `user_mail`（2026-11-30 加；2026-12-03 改属玩家分片，DDL 在 `schema/20-user_z.schema.sql`）

奖励邮件：**GM 受理 → mainserver `user.mail.send` RPC 直投到收件人分片 → 玩家在游戏内读 / 领取**。
GM 不再当场改库存，所以「钱动了」与「命令做过了」不再是两条必须同时成立的 SQL —— 写邮件是**单行 INSERT**，
领取时才走已有的发放路径（命令身份持久化在 `ClaimCommandId`，旧行回退 `mail:<userId>:<mailId>`，
判重由 `user_item_command` 闭合）。全服/区服广播是 `platform_gm.mail_broadcast` 一份模板 + 玩家懒状态
（见本节末尾与 §4.6g 的广播条目），历史 `user_mail_outbox` 只承接升级前的 PENDING 行。

**为什么邮件属于玩家资产**（2026-12-03 修订）：邮件的键是 `UserId`，读的人是玩家，
附件领取时写的是同一个玩家的 `user_item`。把它单独放一个库，会让「同一玩家的资产分布在两个库」；
而分片模式下 GM 又只有一个连接 —— 写一处、玩家从另一处读，邮件必然收不到。
所以 `user_mail` 与 `user_item` 同库（同 `user_z<originZoneId>`）。指定玩家的新邮件走
GM → mainserver `user.mail.send` RPC；入口节点本机路由表查不到收件人区号时，由
`PeerMailSendForwarder` 按 `ZoneUserCallRouter` 转发到归属节点（仍是同一契约，「本机能解析则本地投递」）；
历史 `platform_gm.user_mail_outbox` 积压仍由 `MailOutboxDeliverMain` 投递。

| 表                     | 位置                   | 用途                                                                                        | 当前代码                                                                                                                               |
|------------------------|------------------------|---------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------|
| `user_mail`            | `user_z<originZoneId>` | 一封邮件一行：类型、标题/正文、规范化附件文本、发送人、原因、发送/过期/已读/已领/撤回时刻   | `misc` 的 `com.zyd.game.misc.mail.JdbcMailboxStore`（写 + 读 + 状态迁移）；游戏服侧 `com.zyd.game.gameserver.user.mail.MailboxService` |
| `user_mail_outbox`     | `platform_gm`          | **历史/兼容通道**的投递受理：正文 + 状态 + 重试计数。2026-12-13 起新的指定玩家 RPC 不再写它 | `JdbcGmMailOutboxStore` / `MailOutboxDeliverMain`                                                                                      |
| `mail_broadcast`       | `platform_gm`          | 全服/区服邮件的**一份模板**、幂等键、是否包含未来角色、ACTIVE/TERMINATED                    | `JdbcMailBroadcastStore`；GM 写、mainserver 只读                                                                                       |
| `mail_broadcast_zone`  | `platform_gm`          | 模板创建时冻结的原始区集合；ALL 无行，ZONE 一行，UNIT 为解析后的全部原始区                  | 同上                                                                                                                                   |
| `user_mail_seq`        | `user_z<originZoneId>` | 每用户持久 `NextMailId`，CAS 取号，删除邮件不回退                                           | `MailIds`                                                                                                                              |
| `mail_broadcast_state` | `user_z<originZoneId>` | 玩家对广播的懒状态：已读、已领、稳定领取命令 id；无行 = 未读未领                            | `JdbcBroadcastStateStore` / `ShardedBroadcastStateStore`                                                                               |

`user_mail` 的几条边界（读这张表之前先看）：

- **不是玩家库存**：附件只是「待领清单」，真正加物品在领取时写 `user_item`。
  两表不在一个事务里，也不需要 —— 领取的判重靠 `user_item_command` 的 `ClaimCommandId`（旧行回退
  `mail:<userId>:<mailId>`）；
- **主键是 `(UserId, MailId)`，`MailId` 是该用户邮箱内的持久序号**（2026-12-13 修订）：
  由 `MailIds` 对 `user_mail_seq` 做 CAS 取号；首次用现有 `MAX(MailId)+1` 初始化，之后只增不减。 **不要再改回 `MAX+1`**
  ：邮件删除后最大值会回退，旧领取命令键可能撞上新邮件。
  `ClaimCommandId` 保存领取命令身份；旧行 NULL 时回退 `mail:<userId>:<mailId>`；
- **投递幂等键是 `(UserId, OutboxId)`**：`OutboxId` 是 GM 受理行的 id
  （`platform_gm.user_mail_outbox.OutboxId`）。没有它，「插入成功、还没标 outbox 就崩溃」
  会重发一封新 id 的邮件；有了唯一键，重投命中重复键 → 视为已投递；
- **跨服投递的幂等键是 `(UserId, SourceCommandId)`**（2026-12-08 加，P4-2）：
  `SourceCommandId` 是外部投递方给的确定性键（如 `cross:<purpose>:<period>:<biz>:<userId>`），
  由 `user_mail` 增列 + 唯一键 `Uk_User_SourceCmd` 承担。**NULL 在唯一索引里彼此不相等**，
  所以 GM 邮件（走 `OutboxId`）与老数据不受影响。
  实现口径与 `OutboxId` 一致：**先按幂等键查一次 → 普通 INSERT → 异常后再查一次**，
  用后一次查的结果区分「并发同键（幂等命中）」与「发号/主键冲突（重试）」—— **不要**改成 `ON DUPLICATE KEY UPDATE`
  ，那会把后者静默吞成「已投递」，邮件就丢了。
  实现：`JdbcMailboxStore#deliverIfAbsent` + `MailIds`；
  GM RPC 的键为 `gm:<requestKey>:<userId>`，显式过期时间参与同键载荷比较；
  跨服默认 `expireAtMs=0` 重试会重新推算有效期，不比较该时间；
  入站操作：`user.mail.deliver`（`mainserver` 的 `PeerMailDeliverOperation`）。
- **跨服实时动作（砍价、即时扣费）不走邮件**：它们直接调 `user.item.grant`
  （已有 `commandId` 持久判重，见 §4.6g），语义是「当场定案」，与「信送到、玩家再领」不同；
- **投递侧不要用 `ON DUPLICATE KEY UPDATE` 吞重复键**：这里有两类重复
  （`(UserId, OutboxId)` = 幂等命中，`(UserId, MailId)` = 两个投递器抢到同一个 `MAX+1` 的错误），
  吞掉后者会让第二封邮件静默丢失却记成 DELIVERED。投递器先按 `OutboxId` 查一次幂等，
  再用普通 INSERT —— 抢号冲突以重复键异常响亮失败、按可重试处理；
- **三个时间戳彼此独立**：`ReadAtMs`（看过没有）、`ClaimedAtMs`（领过没有）、
  `WithdrawnAtMs`（撤回没有）。「已读」不等于「已领取」，「已领取」也不等于「已读」，
  合成一个状态列会让这三种问题互相冒充；
- **能否领取 = 三者全空 + 未过期**（`Mail.claimableAt`）。库里再用条件 UPDATE 兜一次
  （并发时只有一方成功）。两处口径必须一致，否则会出现「界面说能领、点下去报错」；
- **领取顺序是先发物品、后标记**：反过来崩溃会「邮件显示已领、物品没到账」，不可自愈；
  先发后标记崩溃后玩家再点一次，命令判重挡住重复发放、然后标记，可自愈；
- **邮箱上限是懒删除**（2026-12-04 用户定）：每人最多 500 封（投递器 `--mailbox-limit`）。
  投递成功后按发送时间最早删「**附件已领取 / 无附件**」的邮件，直到回到上限内； **未领取的附件邮件一封都不删** ——
  删了等于吞掉玩家还没拿到的东西，全是这类时超过上限也照旧保存。
  上限是体验保护，不是安全边界；**拒收新邮件才是错的**（玩家会永远收不到补偿）。
  为什么先投递再删：先删会让「插入失败」变成白删老邮件；
- **能按时间清理**（与 `user_item` 最大的区别）：过期邮件由离线 CLI
  `com.zyd.game.misc.mail.retention.MailRetentionMain` 按 `Idx_Expire` 批量归档/删除
  （默认 dry-run，`--archive-dir` 先写 TSV 再删）。**建表脚本本身不做清理**。
  为什么需要单独的 `Idx_Expire`：`Idx_User_Expire` 的前缀是 `UserId`，全表按 `ExpireAtMs`
  过滤用不上它（MySQL 5.7 没有 index skip scan），表一大每批 DELETE 都要扫全索引。
  三种类型的默认过期：`SYSTEM` 30 天、`ACTIVITY` 7 天、`COMPENSATION` 30 天；
- **普通邮件撤回只允许 outbox `PENDING`**，且 `SYSTEM` 不允许撤回；已投递普通邮件不提供撤回。
  旧投递器中的 `DELIVERED + WithdrawnAtMs` 同步只用于兼容历史数据。
  广播模板由 GM 调 `TERMINATED` **停止新领取**，不追回已领物品；停止后在过期前仍显示为失效。
- **全服广播不是 N 行邮件**：`mail_broadcast` 只有一份内容，`mail_broadcast_zone` 冻结原始区；
  玩家列表按 `userId` 原始区 + 注册时间（`IncludeFuture=false` 时）过滤，
  已读/领取才写 `mail_broadcast_state`。协议用负数 `mailId=-BroadcastId` 区分；
  领取命令为 `broadcast:<broadcastId>:<userId>`，同样走串行闸门、`grant → flushOwner → claim state`。
  模板库读取失败必须显式降级为 `mailBroadcastUnavailable`，不能假装“没有广播”。

**谁来连这个库**（三个执行点、三套配置键，别配混）：

| 进程          | 配置键                                                                                                                          | 干什么                                                                 |
|---------------|---------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------|
| `gm`          | `gm.mail.jdbc.url/user/password`；广播 ZONE/UNIT 另用 `gm.mail.resource-jdbc.*`（可从 platform_gm URL 推导 resource）           | 指定玩家 RPC、广播创建/停止、历史 outbox 查询/撤回；不持有玩家分片凭据 |
| `ops-toolkit` | `MailOutboxDeliverMain --gm-db=<properties> --resource-db=<properties>`（缺省 dry-run）                                         | 只投递历史 outbox；新的 RPC 邮件不经此队列                             |
| `mainserver`  | `-Dcom.zyd.game.mailStoreConfigPath`；广播读侧 `-Dcom.zyd.game.mailBroadcastConfigPath`（缺省从 Resource_URL 推导 platform_gm） | 普通邮件 + 广播列表/已读/领取；注册时间走角色主数据现行路由            |

**2026-12-13 发布迁移约束**：先执行 `13-platform_gm.schema.sql` 与每个 `user_z*` 的
`20-user_z.schema.sql`，补 `user_mail.ClaimCommandId`、`user_mail_seq`、`mail_broadcast_state`
及广播模板表。初始化 `user_mail_seq` 时必须确认没有旧版 `MAX+1` 写入端仍在运行：
新用户首次初始化为 `COALESCE(MAX(user_mail.MailId),0)+1`；对已有序号行只能核对并取
`GREATEST(NextMailId, MAX(MailId)+1)`，**绝不允许调低**。已有库的序号初始化/校正脚本：
`db/history/2026-12-23/10-mail-seq-init.sql`（按 `user_z*` 逐库执行，幂等，只前进）。
新旧写入端混用会增加主键冲突与重复领取风险；RPC 入站与 GM/mainserver 需同批发布。

**2026-12-23 真实 MySQL 5.7.44 验收**：`13-platform_gm.schema.sql`（`platform_gm`）与
`20-user_z.schema.sql`（`user_z18`）各连续执行两遍均退出码 0；模拟旧结构（无
`ClaimCommandId`/`SourceCommandId`/新表）执行 schema 后自动补列建表（16 列，旧行
`ClaimCommandId` 为 NULL 走回退），再执行 `10-mail-seq-init.sql` 得到
`MAX(MailId)+1`，重跑时已有序号行的更高值保持不变、偏低值被抬到 `MAX+1`，校验 SQL 0 行。
并发发号 `MailIdsTest` 4 条（8 线程 × 10 次 80 个唯一号、删除最高邮件不回退、首次从
`MAX+1` 起步、已有序号不被调低）与邮件模块真库启用模式 43 条 0 失败（顺带修正保留清理
扫描按接口约定改为 `MailId` 升序）。**双分片**：`DualShardMailRealDbTest` 3 条用两个真实
分片库（`platform_test_mail_shard_a/b`）+ `ZoneUserShardRouter` 验证普通邮件投递/发号/领取
只落收件人分片、广播懒状态只在操作者分片建行、广播领取物品与命令只落本人分片；mainserver
邮件测试包 31 条 0 失败。证据：`platform-results/2026-12-23_mail-real-db/`。 **2026-12-23 单节点 GM HTTP→RPC→领取 E2E
已通过**（真实 mainserver + 真实 GM；
证据 `platform-results/2026-12-23_mail-e2e/`：直投 OK → 同键 DUPLICATE → 同键异载荷 SOURCE_CONFLICT
→ 玩家列表 → 领取 CLAIMED → 重复领取 NOT_CLAIMABLE）。**2026-12-26 多节点转发**：
`PeerMailSendForwarder` 在入口节点本地路由表查不到收件人区号时按 `ZoneUserCallRouter` 转发到归属节点
（路由失败 `REJECTED`，转发/归属节点执行失败回 `FAILED` 由 GM 记 `UNKNOWN` 按原 `requestKey` 重试）；
`PeerMailSendForwarderTest` 12 条（含真实 gRPC loopback 双节点）、`PeerMailSendOperationTest` 5 条、
`PeerExtensionMailForwarderTest` 3 条（2026-12-26 补 GAP-1..6：空候选落本地、对端拒绝/不支持映射 `PEER_REJECTED`
、多候选按序切换与全失败、非法 peer、装配退化、入参 `BAD_REQUEST`）；单测 20 条，邮件包 + 转发/真库 53 条 0 失败 0 跳过。
**2026-12-26 真实库转发补强**：新增 `ForwardedMailRealDbTest` 2 条——真实 gRPC 入口节点 A（本机无收件人区号路由、
本地投递计数为 0）→ 转发到归属节点 B（生产 `ShardedMailboxStore` + `ZoneUserShardRouter` 写真实 MySQL 分片
`platform_test_mail_forward`），覆盖字段/序号、`DUPLICATE`、`SOURCE_CONFLICT`（含异 `expireAtMs`）、可领取、
错误 token 不落行；带真库配置复跑 mainserver 真库用例全集 **181 条 / 0 失败 / 1 跳过**（跳过项为需独立
`-Dplatform.resource.db.properties` 的 `ResourceDbConfigLoaderTest`），证据 `platform-results/2026-12-26_mail-forwarding/`
（用例明细 `TEST-CASES.md`、待补清单 `TEST-CASE-GAPS.md` 已全部勾选，日志 `mainserver-real-db-tests-after-gap.log`）。
**2026-12-26 收口**：邮件设计与实施计划移入 `archive/plans/done/`；可选加测「真实双 mainserver 进程启动式转发 E2E」未做
（同一链路已由真实 gRPC 双节点 + 真实 MySQL 用例覆盖）。

`mainserver` 侧**另外要求物品写服务可用**（`-Dcom.zyd.game.itemStoreConfigPath` + JSONL 配置）——
领取要发物品，缺它邮箱装配不上（启动日志写原因，三条命令回 `status=mailDisabled`）。
侧别细节见 `docs/reference/user-guide/config-engine.md` §3.6 与 `mainserver/docs/own-engine-deployment/option-flags-ops.md` §4.5。

**实测**（2026-11-30 建表 / 2026-12-03 迁移到玩家分片 / 2026-12-04 改复合主键 + `OutboxId`，
本机 MySQL 5.7.44）：`schema/20-user_z.schema.sql` 在 `user_z18` 上连跑两遍退出码都是 0（幂等），
`user_mail` 共 16 列（新增 `OutboxId`），主键 `(UserId, MailId)`、唯一键 `(UserId, OutboxId)`。
旧表（单列主键）的改法见 `20-user_z.schema.sql` 头部的三条 `ALTER`；本地需要删档重建时用
`RecreateServerMain --scope=player --confirm=<计划令牌>`（只删玩家分片及本区服发号/登记行）。
清理索引 `Idx_Expire (ExpireAtMs)` 新库由建表脚本自带，已有库需执行一次
`ALTER TABLE user_mail ADD INDEX Idx_Expire (ExpireAtMs)`
（MySQL 5.7 没有 `ADD INDEX IF NOT EXISTS`，执行前先查 `information_schema.statistics`）。
