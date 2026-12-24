-- =====================================================================
-- 玩家分片库（user_z<originZoneId>）的最终结构
--
-- 这里放的是**按 userId 归属的玩家数据**：物品（余额 / 流水 / 命令记录）、邮箱与风控信号。
-- 它们必须和玩家在同一个库里，理由：
--   1) 玩家登录 / 领奖只连一个库；跨库协调（物品在 A 库、邮件在 B 库）只会制造
--      「两边日志都正常、数据对不上」的问题；
--   2) 备份 / 迁移 / 合服按「玩家」为单位切，而不是按「功能模块」切；
--   3) 路由唯一：userId → originZoneId（id 十进制前缀）→ user_z<originZoneId>。
--      多一个「邮件库」就多一套必须与它对齐的路由与配置。
--
-- **本文件不含 USE**：它要被部署方用 DdlBatchMain --scope=user 应用到每一个
-- user_z*（以及本地开发库 user_z18）。脚本里出现 USE 会把连接切到别的库，
-- 表现是「以为在给分片建表、实际写进了单库」——DdlBatchMain 对分片范围直接拒绝含 USE 的脚本。
--
-- 与全局库的分工（不要混）：
--   * resource           目录 / 配置 / 发号（全局只读 + 低频写）；
--   * platform_config    版本化玩法配置 + 运营参数（全局）；
--   * platform_warzone   跨区活动发布（全局）；
--   * platform_gm        GM 审计 + 发放受理状态 + 邮件 outbox（全局，**不含玩家资产**）。
--   * user_z*            本文件：玩家资产（物品 + 邮箱）。
--
-- 引擎与排序规则跟随各分片库自身的定义（部署方建库时给 utf8mb4）。
-- =====================================================================

-- ---------------------------------------------------------------------------
-- 物品持有（权威余额）
--
-- 设计要点：
--   1) 主键是 (UserId, ItemType, DefineId)：一个用户一个定义只有一行；
--      2026-12-03 起不再靠 ON DUPLICATE KEY UPDATE 做并发增量：同一用户的命令先在串行上下文中
--      修改内存快照，刷库时按主键写回整行绝对值（见 SnapshotItemStore / ItemSnapshotSource）；
--   2) Amount 用 BIGINT：参考实现用 int，但道具上限与大 R 补偿都可能超过 21 亿；
--   3) 没有外键、没有触发器：定义来自配置而不是本库，跨库外键不可用；
--   4) 读写方：mainserver 的 com.zyd.game.gameserver.user.item.SnapshotItemStore
--      （**SNAPSHOT 模式**：缓存是读写的唯一权威，按用户定时把整行绝对值写回本表；
--       不再有「UPDATE ... WHERE Amount >= ?」这种扣减原子性，改由「同一用户只有一个写者」
--       （UserItemWriteGate / 用户 Actor）保证。见 docs/reference/storage-modes.md）。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_item` (
  `UserId`      BIGINT      NOT NULL COMMENT '用户 id',
  `ItemType`    VARCHAR(16) NOT NULL COMMENT '种类：currency（货币）/ prop（道具），见 ItemType.storageName',
  `DefineId`    INT         NOT NULL COMMENT '定义 id（来自配置表，本库不存定义）',
  `Amount`      BIGINT      NOT NULL DEFAULT 0 COMMENT '持有量；现行规则正常 >= 0，仅 RECLAIM 透支可为负（历史负余额可能来自旧规则）',
  `UpdatedAtMs` BIGINT      NOT NULL COMMENT '最后一次变更的毫秒时间戳',
  PRIMARY KEY (`UserId`, `ItemType`, `DefineId`),
  KEY `Idx_Type_Define` (`ItemType`, `DefineId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='通用物品持有（玩家资产，按 userId 落分片）';

-- ---------------------------------------------------------------------------
-- 审计流水（2026-11-26 用户定案：**余额表是权威，流水只做审计**）
--
-- 关系（不要再按「流水聚合出余额」去理解）：
--   `user_item`  = 权威余额（所有物品都在这张表里）；
--   `user_item_ledger` = 每次变更的账：普通逐项行只给 ItemDefine.storage = ledger 的物品记；
--   截断 / 拒收 / 折算余数 / 转邮件等溢出事实与物品形态无关，都会追加溢出行。
--   两者不一致时**不自动改写余额**：当前口径以 user_item 为权威余额，流水只做审计；
--   差异由对账脚本列出并交人工按业务记录核实，不能用流水 SUM 直接覆盖余额。
--
-- 为什么流水要单独保留、不做「压缩」：
--   流水是账。它回答「这条命令当时改了什么、为什么」；GM 来源的操作员与审批人需凭 CommandId
--   回查 platform_gm 的 gm_item_command / gm_item_approval，本表不保存这些身份字段。
--   把流水汇总成快照再把旧行删掉，等于把「可查的账」换成「一个数」—— 余额表已经有一个数了，
--   不需要第二个。所以本表只追加，不汇总、不清理（保留期若要定，是另一件事）。
--
-- 写入顺序与失败窗口（没有事务，见 .github/copilot-instructions.md §八）：
--   **2026-12-15 注：下面的三步是 2026-11-26 的逐项写实现，已被 2026-12-03 的快照写路径取代**。
--   现状是：判重读 `user_item_command`（内存 + 库）→ 缓存在 `SnapshotItemStore` 中权威变更 →
--   定时按「余额 → 命令记录 → 流水」顺序批量落库（见 misc.storage.OrderedFlushTarget）。
--   仍然没有跨表事务；余额与命令记录不是同一持久化提交，进程崩溃会丢掉一个刷库间隔内的变更。
-- 历史记录（原逐项写）：
--   1) 先查本表判重（同 commandId 同载荷 = 已生效，跳过余额写入）；
--   2) 再写余额（权威，单条语句逐项）；
--   3) 最后追加本表（一条多行 INSERT）。
--   第 2 步之后、第 3 步之前失败 → 余额已改、审计缺失（账少一条，钱没少）。
--   反过来先写流水再写余额的窗口是「账有、钱没到」，重试会被流水挡住 → **漏发**。
--   两者都不理想；选「账少一条」是因为它可被发现（对账），而漏发无法自愈。
--   当时设想的闭合手段是「优先写缓存 + 定时批量刷库」，
--   在串行上下文/缓存层里做判重与合并 —— **2026-12-03 已按此方向实现**。
--
-- 为什么带 PayloadDigest：
--   「同键同内容返回原结果、同键不同内容明确拒绝」需要能比较内容。
--   只靠唯一键只能知道「这个键用过」，分不清重放与「换了内容复用同一个 id」——
--   后者是真正的缺陷（一条历史命令的资产结果被另一份意图顶替）。
--
-- 为什么 Delta 允许为负：
--   负 Delta 只表示扣减，不自动等于「允许欠款」。2026-12-13 起只有 Reason = RECLAIM
--   （追缴 / 追扣）允许把持有量扣成负数；CONSUME / EXCHANGE / TRANSFER 等正常消耗持有不足时
--   整条命令拒绝（NOT_ENOUGH）。读取方仍必须能处理 RECLAIM 与历史负余额；
--   每条负向命令都要能凭 CommandId + Reason 解释。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_item_ledger` (
  `Seq`           BIGINT      NOT NULL AUTO_INCREMENT COMMENT '全局递增；审计与对账用，不做水位',
  `CommandId`     VARCHAR(64) NOT NULL COMMENT '命令幂等键（持久业务标识，不是一次 RPC 的 traceId）',
  `UserId`        BIGINT      NOT NULL COMMENT '用户 id',
  `ItemType`      VARCHAR(16) NOT NULL COMMENT '种类：currency / prop',
  `DefineId`      INT         NOT NULL COMMENT '定义 id',
  `Delta`         BIGINT      NOT NULL COMMENT '增量；负 = 扣减。现行规则仅 RECLAIM 允许形成负余额（历史行可能来自旧规则），正常消耗不足会被拒绝',
  `PayloadDigest` CHAR(64)    NOT NULL COMMENT '命令载荷摘要（sha256 小写十六进制）：同键不同载荷必须被拒绝',
  `Reason`        VARCHAR(64) NOT NULL COMMENT '变更原因（ItemChangeReason）；现行规则仅 RECLAIM 允许透支，历史行可能来自旧规则',
  `OccurredAtMs`  BIGINT      NOT NULL COMMENT '变更时刻（毫秒）',
  PRIMARY KEY (`Seq`),
  UNIQUE KEY `Uk_Command_Item` (`CommandId`, `ItemType`, `DefineId`),
  KEY `Idx_User_Type_Define_Seq` (`UserId`, `ItemType`, `DefineId`, `Seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='物品审计流水（余额权威在 user_item；本表只追加）';

-- ---------------------------------------------------------------------------
-- 命令记录（判重的唯一依据，2026-11-26）
--
-- 为什么需要它：流水只给「需要审计」的物品记，所以**没有流水的物品（形态 R）没有判重依据** ——
-- 重试会重复发放。这张表补上这一环：每个已成功的命令记一行，键是 commandId。
--
-- 与流水的关系：
--   - 本表回答「这条命令做过没有、结论是什么」—— 判重与结果查询都看它；
--   - 流水回答「这条命令改了什么」—— 只有声明审计的物品才有。
--   两者都走 **APPEND-ONLY** 模式（入队 + 批量 INSERT + 唯一键幂等）；
--   落库顺序是 余额 → 本表 → 流水（见 misc.storage.OrderedFlushTarget 与 ItemFlushTarget 的注释）。
--   注意：这里的「批量」是日志的批量，不是「攒一批再算」—— 每一条命令仍然是一行独立记录。
--
-- 保留期：本表按时间清理（保留窗口必须覆盖允许的重试窗口，见 reliable-delivery-design §3.3）。
--   清理之后旧命令会被当成新命令 —— 所以清理窗口不是「随便设一个」。
--   清理工具：com.zyd.game.misc.item.retention.ItemCommandRetentionMain（离线 CLI，默认 dry-run；
--   按 Idx_Created 批量删除 CreatedAtMs 早于截止时刻的行）。
--
-- 分片注意：主键是 CommandId，但**查询必须带 UserId**（ItemCommandRecordStore.find(userId, commandId)），
--   否则分片实现只能广播扫全库。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_item_command` (
  `CommandId`     VARCHAR(64) NOT NULL COMMENT '命令幂等键',
  `UserId`        BIGINT      NOT NULL COMMENT '目标用户',
  `PayloadDigest` CHAR(64)    NOT NULL COMMENT '载荷摘要：同键不同载荷必须被拒绝',
  `Result`        VARCHAR(32) NOT NULL COMMENT '结论（ItemResult 名）；同键同载荷重试返回它',
  `CreatedAtMs`   BIGINT      NOT NULL COMMENT '命令成功执行并生成结果记录的时刻（毫秒，可能早于批量落库）；保留期按它清理',
  `Operator`      VARCHAR(64) NULL COMMENT '操作员标识（GM 认证会话产生；非 GM/旧记录为 NULL）—— 负余额/追缴可解释证据',
  `Reason`        VARCHAR(32) NULL COMMENT '变更原因（ItemChangeReason 常量；旧记录为 NULL）',
  PRIMARY KEY (`CommandId`),
  KEY `Idx_User_Created` (`UserId`, `CreatedAtMs`),
  KEY `Idx_Created` (`CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='物品命令记录（判重与结果；按时间清理）';

-- ---------------------------------------------------------------------------
-- 跨服结算入账记录（P3，2026-12-23 加）
--
-- 身份是 (RoundId, UserId)：一局一个玩家只有一条结算。跨服重投、切主后的重复投递、
-- RPC 超时重试都带同一个 roundId，判定「这局这个人算过了吗」只看本表。
--
-- 为什么不是只看累计分（c_usercounter 的 ts）：
--   累计分只能回答「现在多少」，回答不了「这一份算过没有」。重投两次与正常加两次
--   在累计分上完全一样，事后无法区分。
--
-- 写入顺序：先写本表（判重身份）再加分。崩溃时留下「有记录、分没加」——可被对账发现；
--   反过来「分加了、没记录」会让下次重投再加一次，不可自愈。
--
-- 分片：UserId 是分片键（与物品 / 邮箱同源，落同一个 user_z<originZoneId>）。
--   查询必须带 UserId（SettlementRecordStore.find(userId, roundId)），否则只能广播扫库。
-- 保留期：按时间清理（Idx_Applied），保留窗口必须覆盖允许的重试窗口。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_settlement` (
  `RoundId`      VARCHAR(128) NOT NULL COMMENT '一局身份（roomId#round）',
  `UserId`       BIGINT       NOT NULL COMMENT '玩家 id（分片键）',
  `RoomId`       VARCHAR(64)  NOT NULL COMMENT '房号（复盘）',
  `RoomTypeId`   VARCHAR(64)  NOT NULL COMMENT '房型（复盘）',
  `Seat`         INT          NOT NULL COMMENT '座位号（复盘）',
  `ScoreDelta`   BIGINT       NOT NULL COMMENT '本局分数变化（可为负）',
  `AppliedAtMs`  BIGINT       NOT NULL COMMENT '入账时刻（毫秒；保留期按它清理）',
  PRIMARY KEY (`RoundId`, `UserId`),
  KEY `Idx_User_Applied` (`UserId`, `AppliedAtMs`),
  KEY `Idx_Applied` (`AppliedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='跨服结算入账记录（按 (RoundId,UserId) 判重；按时间清理）';

-- ---------------------------------------------------------------------------
-- 奖励邮件（玩家邮箱）：GM 受理（写 platform_gm.user_mail_outbox）→ 投递器落到本表 →
-- 玩家在游戏内读 / 领取。
--
-- 为什么叫 user_mail 而不是 gm_mail（2026-12-04 用户定）：
--   本表是**玩家的邮箱** —— 键是 UserId、读的人是玩家、领取时写的是同一个玩家的 user_item。
--   gm_mail 这个名字留给另一种东西：**GM 下发的条件邮件**（玩家达到某个条件时才可领取），
--   那种表以「条件」为键，与玩家邮箱不是一回事。两个名字混用会让后来者以为这里是 GM 的库，
--   于是把「GM 受理」与「玩家资产」又搅在一起（正是本轮拆掉的错误）。
--
-- 为什么邮件属于玩家资产（2026-12-03 修订）：
--   邮件的键是 UserId，读的人是玩家，附件领取时写的是同一个玩家的 user_item。
--   把它单独放一个 platform_mail 库，会让「同一玩家的资产分布在两个库」，
--   而分片模式下 GM 又只有一个连接 —— 写一处、玩家从另一处读，邮件必然收不到。
--   所以 user_mail 与 user_item 同库（同 user_z<originZoneId>），GM 的投递由 outbox 完成
--   （见 platform_gm.user_mail_outbox 与 MailOutboxDeliverMain）。
--
-- 为什么要有这张表（2026-11-30 用户定：GM 发放默认改走邮件）：
--   GM 直发（user.item.grant）要当场改库存，于是「钱动了」与「这条命令做过了」
--   必须同时成立 —— 那是两条 SQL，中间有崩溃窗口。邮件把这件事拆成两次独立动作：
--     写邮件 = 只插一行（单行 INSERT 天然原子）；
--     领取   = 走已有的发放路径（判重 + 写闸门），命令身份由 (userId, mailId) 派生
--              （mail:<userId>:<mailId>）。
--   于是 GM 侧要回答的问题从「发到了没有」变成「邮件写进去没有」，后者是一条语句。
--
-- 与 user_item 的关系：**本表不存库存**。附件只是「待领清单」，
-- 真正加物品发生在领取时（写 user_item）。两表不在同一事务里，也不需要 ——
-- 领取的判重靠 user_item_command 的 mail:<userId>:<mailId> 键。
--
-- 时间列一律 BIGINT 毫秒（与 user_item / gm_audit_log 同一口径），不受时区影响。
--
-- **MailId 是「该用户邮箱内的序号」，不是全局 id（2026-12-04 用户定）**：
--   主键是 (UserId, MailId)，所以 MailId 只需要**在同一用户内唯一**。
--   它在投递时由投递器按用户分配（`SELECT COALESCE(MAX(MailId),0)+1 ... WHERE UserId=?`，
--   与 INSERT 写在同一条 INSERT ... SELECT 里）。
--   为什么不用全局发号器（41 位毫秒 + 节点号）：那套东西存在的唯一理由是「多个写者写同一张表」，
--   而本表的写者是投递器、且按用户串行；全局唯一换来的是「节点号必须配对」这个额外的失效点。
--   代价：领取的命令身份不能只用 mailId（两个用户都会有 mailId=1），必须带 userId ——
--   见 Mail#claimCommandId()。
--   **投递幂等键是 (UserId, OutboxId)**：OutboxId 是 GM 受理行的 id
--   （= platform_gm.user_mail_outbox.MailId）。没有它，「插入成功、还没标 outbox 就崩溃」
--   会重发一封新 id 的邮件；有了这个唯一键，重投命中重复键 → 视为已投递。
--
-- 已有旧版表（MailId 单列主键）的本地/联调库：直接重建表即可（数据还没上生产）；
-- 若要保留数据，先加列再换主键：
--   ALTER TABLE `user_mail` ADD COLUMN `OutboxId` BIGINT NULL;
--   ALTER TABLE `user_mail` DROP PRIMARY KEY, ADD PRIMARY KEY (`UserId`, `MailId`);
--   ALTER TABLE `user_mail` ADD UNIQUE KEY `Uk_User_Outbox` (`UserId`, `OutboxId`);
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_mail` (
  `UserId`       BIGINT       NOT NULL COMMENT '收件人（分片键；主键第一部分）',
  `MailId`       BIGINT       NOT NULL COMMENT '该用户邮箱内的序号（投递时 MAX+1 分配，非全局）；领取命令身份 mail:<userId>:<mailId>',
  `OutboxId`     BIGINT       NULL COMMENT 'GM 受理行 id（= platform_gm.user_mail_outbox.MailId）；投递幂等键',
  `MailType`     VARCHAR(16)  NOT NULL COMMENT 'SYSTEM / ACTIVITY / COMPENSATION（决定能否撤回与默认过期时长）',
  `Title`        VARCHAR(64)  NOT NULL COMMENT '标题（纯文本，不渲染 HTML）',
  `Body`         VARCHAR(1024) NOT NULL DEFAULT '' COMMENT '正文（纯文本）',
  `Attachments`  TEXT         NULL COMMENT '规范化文本 type:defineId:amount;...（已排序合并）；NULL/空 = 无附件',
  `Operator`     VARCHAR(64)  NOT NULL COMMENT '谁发的（GM 认证会话产生，不接受请求体里的身份）',
  `Reason`       VARCHAR(32)  NOT NULL COMMENT '变更原因（ItemChangeReason 常量，领取时写进流水）',
  `CreatedAtMs`  BIGINT       NOT NULL COMMENT '发送时刻',
  `ExpireAtMs`   BIGINT       NOT NULL COMMENT '过期时刻；过期即不可领，不自动补发',
  `ReadAtMs`     BIGINT       NULL COMMENT '首次已读时刻；NULL = 未读',
  `ClaimedAtMs`  BIGINT       NULL COMMENT '领取时刻；NULL = 未领取（这是「是否领取」的唯一判据）',
  `WithdrawnAtMs` BIGINT      NULL COMMENT '撤回时刻；NULL = 未撤回。只允许撤回未领取的邮件',
  `ClaimCommandId` VARCHAR(64) NULL COMMENT '领取命令身份（mail:<userId>:<mailId>）；便于与 user_item_command 对照',
  `SourceCommandId` VARCHAR(128) NULL COMMENT '跨服/外部投递的幂等键（如 cross:<purpose>:<period>:<biz>:<userId>）；GM 走 OutboxId',
  PRIMARY KEY (`UserId`, `MailId`),
  UNIQUE KEY `Uk_User_Outbox` (`UserId`, `OutboxId`),
  UNIQUE KEY `Uk_User_SourceCmd` (`UserId`, `SourceCommandId`),
  KEY `Idx_User_Expire` (`UserId`, `ExpireAtMs`),
  KEY `Idx_User_Claimed` (`UserId`, `ClaimedAtMs`),
  KEY `Idx_Type_Time` (`MailType`, `CreatedAtMs`),
  KEY `Idx_Expire` (`ExpireAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='奖励邮件（玩家资产；库存仍在 user_item）';

-- ---------------------------------------------------------------------------
-- 每用户持久邮件序号（2026-12-13）
--
-- MailId 曾经用 MAX(MailId)+1 分配。邮件被懒删除或过期清理后，最大值可能回退，
-- 新邮件于是复用旧 MailId；而领取命令身份是 mail:<userId>:<mailId>，只要旧命令
-- 记录还在，新邮件就可能被当成旧命令重放，甚至触发载荷冲突。
--
-- 本表只前进、不随 user_mail 删除而回退。首次访问用该用户现有 MAX(MailId)+1
-- 初始化，之后由应用侧 CAS 取号；崩溃或插入失败最多留下空洞，绝不复用。
-- 本表行不参与邮件保留清理。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_mail_seq` (
  `UserId`     BIGINT NOT NULL COMMENT '收件人（分片键）',
  `NextMailId` BIGINT NOT NULL COMMENT '下一个可分配的 MailId；只增不减',
  PRIMARY KEY (`UserId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='玩家邮箱持久发号（删除邮件不回退）';

-- ---------------------------------------------------------------------------
-- 全服/区服邮件的玩家懒状态（2026-12-13）
--
-- 模板与可见范围在 platform_gm.mail_broadcast / mail_broadcast_zone；本表只存
-- 玩家个人的已读、领取事实。没有行 = 未读、未领，因此全服发送不需要为每个
-- 玩家复制一行邮件。BroadcastId 是全局 id，不是 user_mail.MailId。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `mail_broadcast_state` (
  `UserId`         BIGINT       NOT NULL COMMENT '玩家 id（分片键）',
  `BroadcastId`    BIGINT       NOT NULL COMMENT 'platform_gm.mail_broadcast.BroadcastId',
  `ReadAtMs`       BIGINT       NULL COMMENT '首次已读时刻；NULL = 未读',
  `ClaimedAtMs`    BIGINT       NULL COMMENT '领取时刻；NULL = 未领取',
  `ClaimCommandId` VARCHAR(64)  NULL COMMENT 'broadcast:<broadcastId>:<userId>，首次状态迁移时写入',
  PRIMARY KEY (`UserId`, `BroadcastId`),
  KEY `Idx_User_Claimed` (`UserId`, `ClaimedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='全服邮件的玩家已读/领取状态（懒写入）';

-- ---------------------------------------------------------------------------
-- 读法与约束（改表前必读）
--
-- 1) 「未领取」必须同时满足：`ClaimedAtMs IS NULL`、`WithdrawnAtMs IS NULL`、`ExpireAtMs > now`。
--    三者任一不满足就不能领 —— 只在代码里判而不同时用条件 UPDATE 拦，
--    会出现「两次并发领取都通过了检查、各加一次物品」。
--
-- 2) 邮箱上限是**懒删除**，不是唯一键、也不是拒收（2026-12-04 用户定）：
--    每人最多 500 封（投递器 `--mailbox-limit`）。投递成功后按「发送时间最早」删，
--    直到回到上限内。
--    **只删附件已领取、或压根没有附件的邮件**：未领取的附件邮件一封都不删 ——
--    删了等于吞掉玩家还没拿到的东西。所以「全是未领取附件邮件」时总数超过上限也照旧保存
--    （上限是体验保护，不是安全边界）。
--    为什么不是「满了就拒收新邮件」：拒收会让玩家永远收不到补偿，而可删的老邮件本来就没有
--    保留价值。为什么先投递再删：先删会让「插入失败」变成白删老邮件。
--    分片模型下这段逻辑在**投递器**里（GM 侧只写 outbox）。
--
-- 3) 不建外键、不建触发器：UserId 指向的是玩家库的行，而玩家库在另一个库/实例上，
--    跨库外键不可用；触发器会把「领取」这种跨表业务塞进数据库，出错时无从排查。
--
-- 4) 清理由离线 CLI 做，不在任何进程里自动删：`com.zyd.game.misc.mail.retention.MailRetentionMain`
--    按 `Idx_Expire` 批量删除「过期后再保留 N 天」的行（默认 dry-run，`--archive-dir` 先归档再删）。
--    为什么需要单独的 `Idx_Expire`：`Idx_User_Expire` 的前缀是 `UserId`，全表按 `ExpireAtMs`
--    扫描用不上它（MySQL 5.7 没有 index skip scan），每批 DELETE 都要扫一遍索引，
--    表一大就退化成 O(n²)。
--    （邮件可以按时间清，这是它和 user_item 最大的区别。）
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- 幂等补列：领取命令身份（2026-12-13）
--
-- 新邮件在插入时就写 ClaimCommandId；旧邮件为 NULL，读取与领取时回退到
-- mail:<userId>:<mailId>。不能因为以后调整 id 规则而改变历史命令身份。
-- ---------------------------------------------------------------------------
SET @has_claim_command := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_mail' AND COLUMN_NAME = 'ClaimCommandId');
SET @ddl := IF(@has_claim_command = 0,
  'ALTER TABLE `user_mail` ADD COLUMN `ClaimCommandId` VARCHAR(64) NULL COMMENT ''领取命令身份；旧行为空时回退 mail:<userId>:<mailId>''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------------------
-- 幂等补列：跨服投递的持久幂等键（2026-12-08，P4-2）
--
-- 为什么需要它：跨服 → 游戏服的邮件投递没有共享事务，重试/断线重连都可能让同一封邮件到达两次。
-- 只在内存里按 commandId 去重，进程重启后该记录消失 → 重复发奖（邮件里带附件）。
-- 用唯一键 (UserId, SourceCommandId) 让「第二封」在 SQL 层就插不进去：
--   * GM 路径继续用 OutboxId（已有 Uk_User_Outbox），本列保持 NULL；
--   * NULL 在唯一索引里彼此不相等，所以老数据与 GM 邮件不受影响。
--
-- 为什么用 information_schema + PREPARE：`CREATE TABLE IF NOT EXISTS` 不会给已存在的表补列，
-- 而 MySQL 5.7 没有 `ADD COLUMN IF NOT EXISTS`。本脚本要对每个 user_z* 执行一遍，必须幂等。
-- ---------------------------------------------------------------------------
SET @has_source_command := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_mail' AND COLUMN_NAME = 'SourceCommandId');
SET @ddl := IF(@has_source_command = 0,
  'ALTER TABLE `user_mail` ADD COLUMN `SourceCommandId` VARCHAR(128) NULL COMMENT ''跨服投递幂等键''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_source_cmd_index := (SELECT COUNT(*) FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_mail' AND INDEX_NAME = 'Uk_User_SourceCmd');
SET @ddl := IF(@has_source_cmd_index = 0,
  'ALTER TABLE `user_mail` ADD UNIQUE KEY `Uk_User_SourceCmd` (`UserId`, `SourceCommandId`)', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------------------
-- 幂等补列：审计流水的溢出四数（2026-12-11 裁决 4）
--
-- 为什么加在 user_item_ledger 而不是新开一张表：
--   「应发 / 实发 / 溢出 / 策略 / 折算余数」解释的是**同一条命令对同一项**的结果，
--   而唯一键 (CommandId, ItemType, DefineId) 已经保证「一条命令对一项只有一行」。
--   新开一张表就要在同一件事上维护两个唯一键、两条写入路径、两次失败窗口 ——
--   换来的只是把同一行拆成两行。所以并进原行。
--
-- 为什么 Delta 可以为 0 之后这行仍然有意义：
--   整件拒收、或上限已满截断到 0 时，余额一个字节都没变（Delta = 0），
--   但这一行解释的是「应发 5、实发 0、溢出 5」。玩家问「该发的怎么没到」时，答案就在这行。
--
-- 老行怎么解释：补列之前的行这三列取默认 0、Policy 取空串，语义就是「这一行没有溢出」，
--   与当时的事实一致 —— 不需要回填，也不需要区分版本。
--
-- 为什么 Policy 存 configName 而不是枚举名：配置与日志用同一套字面量（clamp/mail/reject/convert），
--   对账时不用在两种写法之间翻译。
--
-- 幂等：CREATE TABLE IF NOT EXISTS 不会给已存在的表补列，MySQL 5.7 又没有
--   ADD COLUMN IF NOT EXISTS，所以逐列查 information_schema + PREPARE。
-- ---------------------------------------------------------------------------
SET @has_ledger_requested := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_item_ledger' AND COLUMN_NAME = 'Requested');
SET @ddl := IF(@has_ledger_requested = 0,
  'ALTER TABLE `user_item_ledger` ADD COLUMN `Requested` BIGINT NOT NULL DEFAULT 0 COMMENT ''应发/应扣量（原始意图）''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_ledger_granted := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_item_ledger' AND COLUMN_NAME = 'Granted');
SET @ddl := IF(@has_ledger_granted = 0,
  'ALTER TABLE `user_item_ledger` ADD COLUMN `Granted` BIGINT NOT NULL DEFAULT 0 COMMENT ''实发/实扣量（进入持有量的部分）''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_ledger_overflow := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_item_ledger' AND COLUMN_NAME = 'Overflow');
SET @ddl := IF(@has_ledger_overflow = 0,
  'ALTER TABLE `user_item_ledger` ADD COLUMN `Overflow` BIGINT NOT NULL DEFAULT 0 COMMENT ''溢出量（= Requested - Granted，按策略去向）''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_ledger_policy := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_item_ledger' AND COLUMN_NAME = 'Policy');
SET @ddl := IF(@has_ledger_policy = 0,
  'ALTER TABLE `user_item_ledger` ADD COLUMN `Policy` VARCHAR(16) NOT NULL DEFAULT '''' COMMENT ''溢出策略：clamp/mail/reject/convert；空串 = 本次没溢出''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_ledger_remainder := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_item_ledger' AND COLUMN_NAME = 'Remainder');
SET @ddl := IF(@has_ledger_remainder = 0,
  'ALTER TABLE `user_item_ledger` ADD COLUMN `Remainder` BIGINT NOT NULL DEFAULT 0 COMMENT ''折算余数（凑不满一份，按截断丢弃）''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
-- ---------------------------------------------------------------------------
-- 风控行为信号（2026-12-16）
--
-- 一条 = 「谁、何时、哪条指令、间隔多少、结论如何」，不记业务内容（物品、坐标、
-- 聊天、完整 payload 一律不进来）。脚本识别看的是间隔分布与被拦次数，不是内容；
-- 内容进来只会让量级爆炸，也有隐私与合规风险。
--
-- 为什么在玩家分片库：信号的主键第一个字段是 UserId，查询永远按玩家（「这个人
-- 最近做了什么」），与物品 / 邮箱同一条路由。放全局库就要把 userId 当普通列，
-- 分区与归档都得另建一套。
--
-- 主键 (UserId, ServerTsMs, Seq, Cmd)：采集点自然给出、同一毫秒内不会撞，
-- 所以重试与 outbox 回放命中同一个键就变成空操作（写入 ON DUPLICATE KEY UPDATE）。
-- 不用自增主键：那会让回放把一次操作记成两次，间隔分布被污染。
--
-- IntervalMs：与上一条同 (UserId, Cmd) 的间隔；-1 = 本进程内首条。
--   脚本的特征是「间隔太规律」，这一个字段就能支撑大部分规则。
--
-- ResultCode：ALLOWED / GATE_REJECTED / THROTTLED / WHITELISTED。
--
-- 清理：只按时间清（Idx_ServerTs），由离线 CLI 批量删除；明细保留期比聚合短。
-- 写方：mainserver 的 com.zyd.game.gameserver.risk.RiskSignalJournalSink（APPEND_ONLY，
--   有界队列 + 本地 outbox + 定时批量写，绝不阻塞玩家请求）。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `risk_signal_log` (
  `UserId`       BIGINT      NOT NULL COMMENT '玩家 id（分片键；主键第一部分）',
  `ServerTsMs`   BIGINT      NOT NULL COMMENT '服务端时刻（毫秒）',
  `Seq`          BIGINT      NOT NULL COMMENT '该 (UserId, Cmd) 在本进程内的序号（从 1 起）',
  `Cmd`          VARCHAR(32) NOT NULL COMMENT '指令字',
  `AccountId`    BIGINT      NOT NULL DEFAULT 0 COMMENT '账号 id；0 = 采集时拿不到（不为它查库）',
  `CommandType`  VARCHAR(16) NOT NULL DEFAULT '' COMMENT '指令粗分类（CommandType）；空串 = 未分类',
  `IntervalMs`   BIGINT      NOT NULL DEFAULT -1 COMMENT '与上一条同 (UserId, Cmd) 的间隔；-1 = 首条',
  `ResultCode`   VARCHAR(16) NOT NULL COMMENT 'ALLOWED / GATE_REJECTED / THROTTLED / WHITELISTED',
  PRIMARY KEY (`UserId`, `ServerTsMs`, `Seq`, `Cmd`),
  KEY `Idx_ServerTs` (`ServerTsMs`),
  KEY `Idx_User_Time` (`UserId`, `ServerTsMs`),
  KEY `Idx_Cmd_Time` (`Cmd`, `ServerTsMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='风控行为信号（只追加；按时间清理）';
