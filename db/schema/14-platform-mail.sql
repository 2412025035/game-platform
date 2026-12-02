-- 奖励邮件（platform_mail）：GM 写邮件 → 玩家在游戏内读 / 领取。
--
-- 为什么要有这张表（2026-11-30 用户定：GM 发放默认改走邮件）：
--   GM 直发（`user.item.grant`）要当场改库存，于是「钱动了」与「这条命令做过了」
--   必须同时成立 —— 那是两条 SQL，中间有崩溃窗口（见 reliable-delivery-design 与
--   misc.item.reconcile 的对账工具）。邮件把这件事拆成两次独立动作：
--     写邮件 = 只插一行（单行 INSERT 天然原子）；
--     领取   = 走已有的发放路径（判重 + 写闸门），命令身份由 MailId 派生（mail:<MailId>）。
--   于是 GM 侧要回答的问题从「发到了没有」变成「邮件写进去没有」，后者是一条语句。
--
-- 与 platform_item 的关系：**本表不存库存**。附件只是「待领清单」，
-- 真正加物品发生在领取时（写 user_item）。两表不在同一事务里，也不需要 ——
-- 领取的判重靠 user_item_command 的 mail:<MailId> 键。
--
-- 与 gm_item_command 的分工：直发仍是那条例外路径（立即到账 / 追扣负数 / 跨服结算），
-- 它的受理状态机不变；本表只服务「写邮件 + 玩家领取」。
--
-- 时间列一律 BIGINT 毫秒（与 user_item / gm_audit_log 同一口径），不受时区影响。
--
-- **MailId 不用 AUTO_INCREMENT（2026-11-30 用户定）**：需要「插入后立刻拿回 id」的表
-- 就没法走定时批量刷库（批量的前提是不等单行返回值）；而且 `LAST_INSERT_ID()` 是
-- 连接级状态，用连接池时极易拿到 0（实测踩到）。所以 id 由**写入方在应用侧生成**
-- （`misc.id.LocalIdGenerator`：41 位毫秒 + 10 位节点号 + 12 位序列），
-- 领取时的命令身份 `mail:<MailId>` 也能提前算出来。
-- 单写者（每个环境一个 GM 进程）足够；多写者时改用号段发号或 Redis INCRBY 预取。
--
-- 已有旧版表（带 AUTO_INCREMENT）的本地/联调库执行一次：
--   ALTER TABLE `gm_mail` MODIFY `MailId` BIGINT NOT NULL;
-- 已有旧版表补清理索引（MySQL 5.7 没有 ADD INDEX IF NOT EXISTS；执行前先查
-- information_schema.statistics 里是否已有 Idx_Expire）：
--   ALTER TABLE `gm_mail` ADD INDEX `Idx_Expire` (`ExpireAtMs`);

USE `platform_mail`;

CREATE TABLE IF NOT EXISTS `gm_mail` (
  `MailId`       BIGINT       NOT NULL COMMENT '邮件身份（应用侧生成，非自增）；领取命令身份由它派生（mail:<MailId>）',
  `UserId`       BIGINT       NOT NULL COMMENT '收件人',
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
  `ClaimCommandId` VARCHAR(64) NULL COMMENT '领取时使用的命令身份（mail:<MailId>）；便于与 user_item_command 对照',
  PRIMARY KEY (`MailId`),
  KEY `Idx_User_Expire` (`UserId`, `ExpireAtMs`),
  KEY `Idx_User_Claimed` (`UserId`, `ClaimedAtMs`),
  KEY `Idx_Type_Time` (`MailType`, `CreatedAtMs`),
  KEY `Idx_Expire` (`ExpireAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='奖励邮件（玩家业务数据；库存仍在 user_item）';

-- ---------------------------------------------------------------------------
-- 读法与约束（改表前必读）
--
-- 1) 「未领取」必须同时满足：`ClaimedAtMs IS NULL`、`WithdrawnAtMs IS NULL`、`ExpireAtMs > now`。
--    三者任一不满足就不能领 —— 只在代码里判而不同时用条件 UPDATE 拦，
--    会出现「两次并发领取都通过了检查、各加一次物品」。
--
-- 2) 邮箱上限（每人未领取邮件数）是**业务约束而不是唯一键**：MySQL 5.7 没有部分索引，
--    无法用索引表达「只统计未领取」。做法是发送前 COUNT 一次并在同一事务/单语句里判断；
--    并发下允许轻微超出（上限不是安全边界，只是体验保护）。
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
