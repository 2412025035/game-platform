-- 通用物品系统的持有表（platform 自有库）。
--
-- 设计要点：
--   1) 主键是 (UserId, ItemType, DefineId)：一个用户一个定义只有一行，
--      并发发放靠 ON DUPLICATE KEY UPDATE 的原子加法，不需要应用层锁；
--   2) Amount 用 BIGINT：参考实现用 int，但道具上限与大 R 补偿都可能超过 21 亿；
--   3) 没有外键、没有触发器：定义来自配置而不是本库，跨库外键不可用；
--   4) 引擎与排序规则跟随 00-create-databases.sql 的库定义。
--
-- 读写方：misc 的 com.zyd.game.misc.item.JdbcItemStore（单条 SQL，不用显式事务）。

USE `platform_item`;

CREATE TABLE IF NOT EXISTS `user_item` (
  `UserId`      BIGINT      NOT NULL COMMENT '用户 id',
  `ItemType`    VARCHAR(16) NOT NULL COMMENT '种类：currency（货币）/ prop（道具），见 ItemType.storageName',
  `DefineId`    INT         NOT NULL COMMENT '定义 id（来自配置表，本库不存定义）',
  `Amount`      BIGINT      NOT NULL DEFAULT 0 COMMENT '持有量，>= 0',
  `UpdatedAtMs` BIGINT      NOT NULL COMMENT '最后一次变更的毫秒时间戳',
  PRIMARY KEY (`UserId`, `ItemType`, `DefineId`),
  KEY `Idx_Type_Define` (`ItemType`, `DefineId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='通用物品持有';

-- ---------------------------------------------------------------------------
-- 审计流水（2026-11-26 用户定案：**余额表是权威，流水只做审计**）
--
-- 关系（不要再按「流水聚合出余额」去理解）：
--   `user_item`  = 权威余额（所有物品都在这张表里）；
--   `user_item_ledger` = 每次变更的账（**只给需要审计的物品记**，由 ItemDefine.storage 声明）。
--   两者不一致时**不自动裁决** —— 以谁为准由写这段代码的人按业务判断，文档里写清楚。
--
-- 为什么流水要单独保留、不做「压缩」：
--   流水是账。它回答的是「这条命令当时改了什么、为什么、谁批的」，这个问题不会随时间失效。
--   把流水汇总成快照再把旧行删掉，等于把「可查的账」换成「一个数」—— 余额表已经有一个数了，
--   不需要第二个。所以本表只追加，不汇总、不清理（保留期若要定，是另一件事）。
--
-- 写入顺序与失败窗口（没有事务，见 .github/copilot-instructions.md §八）：
--   1) 先查本表判重（同 commandId 同载荷 = 已生效，跳过余额写入）；
--   2) 再写余额（权威，单条语句逐项）；
--   3) 最后追加本表（一条多行 INSERT）。
--   第 2 步之后、第 3 步之前失败 → 余额已改、审计缺失（账少一条，钱没少）。
--   反过来先写流水再写余额的窗口是「账有、钱没到」，重试会被流水挡住 → **漏发**。
--   两者都不理想；选「账少一条」是因为它可被发现（对账），而漏发无法自愈。
--   真正的闭合手段是用户 2026-11-26 定的性能方向：**优先写缓存 + 定时批量刷库**，
--   在串行上下文/缓存层里做判重与合并（尚未实现）。
--
-- 为什么带 PayloadDigest：
--   「同键同内容返回原结果、同键不同内容明确拒绝」需要能比较内容。
--   只靠唯一键只能知道「这个键用过」，分不清重放与「换了内容复用同一个 id」——
--   后者是真正的缺陷（一条历史命令的资产结果被另一份意图顶替）。
--
-- 为什么 Delta 允许为负：
--   Bug 追扣直接扣成负数就是欠款语义（用户 2026-11-25 拍板）。
--   代价是读取方必须能处理负值，且每条负向命令都要能解释（Reason 列）。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_item_ledger` (
  `Seq`           BIGINT      NOT NULL AUTO_INCREMENT COMMENT '全局递增；审计与对账用，不做水位',
  `CommandId`     VARCHAR(64) NOT NULL COMMENT '命令幂等键（持久业务标识，不是一次 RPC 的 traceId）',
  `UserId`        BIGINT      NOT NULL COMMENT '用户 id',
  `ItemType`      VARCHAR(16) NOT NULL COMMENT '种类：currency / prop',
  `DefineId`      INT         NOT NULL COMMENT '定义 id',
  `Delta`         BIGINT      NOT NULL COMMENT '增量，可正可负（负 = 扣减，欠款语义）',
  `PayloadDigest` CHAR(64)    NOT NULL COMMENT '命令载荷摘要（sha256 小写十六进制）：同键不同载荷必须被拒绝',
  `Reason`        VARCHAR(64) NOT NULL COMMENT '变更原因（ItemChangeReason）；负数必须能解释',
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
--   两者都由写缓存批量刷库；写入顺序是 余额 → 本表 → 流水（见 ItemWriteBuffer 的注释）。
--
-- 保留期：本表按时间清理（保留窗口必须覆盖允许的重试窗口，见 reliable-delivery-design §3.3）。
--   清理之后旧命令会被当成新命令 —— 所以清理窗口不是「随便设一个」。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_item_command` (
  `CommandId`     VARCHAR(64) NOT NULL COMMENT '命令幂等键',
  `UserId`        BIGINT      NOT NULL COMMENT '目标用户',
  `PayloadDigest` CHAR(64)    NOT NULL COMMENT '载荷摘要：同键不同载荷必须被拒绝',
  `Result`        VARCHAR(32) NOT NULL COMMENT '结论（ItemResult 名）；同键同载荷重试返回它',
  `CreatedAtMs`   BIGINT      NOT NULL COMMENT '受理时刻（毫秒）；保留期按它清理',
  PRIMARY KEY (`CommandId`),
  KEY `Idx_User_Created` (`UserId`, `CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='物品命令记录（判重与结果；按时间清理）';
