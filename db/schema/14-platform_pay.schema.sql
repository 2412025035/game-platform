-- =====================================================================
-- 支付入口（platform_pay）：订单账本 + 回调审计
--
-- 谁拥有这个库：对外支付入口进程（paymentserver）。它只做
--   「收回调 → 验签 → 幂等落账 → 投递发货命令 → 对账」，
-- **不改玩家资产**：发货由 mainserver（用户所有者）在用户 lane 上执行，
-- 经 server-rpc 契约 user.pay.deliver。
--
-- 为什么单独一个库（不并进 platform_gm / user_z*）：
--   1) 它持密钥与证书，只该授权给支付进程（权限隔离，见
--      archive/plans/done/cross-server-sharding-design-2026-12-07.md）；
--   2) 订单的保留期、备份粒度与 GM 审计 / 玩家资产都不同；
--   3) 支付进程不得配置 user_z* 写账号。
--
-- 设计要点：
--   1) pay_order 同时是**发货 outbox**：回调事务只写这张表，后台 worker 读它推进。
--      不引入消息中间件 —— 换 MQ 也不能替代业务幂等（archive/plans/done/reliable-delivery-design-2026-11-24.md）。
--   2) 唯一键 (OrderId 主键, ThirdOrderId) 是「同一回调重复推送只落一行」的判据；
--      并发重复推送靠 INSERT 撞唯一键识别，不靠先查后插。
--   3) DeliverCommandId 在建单时冻结（pay:<OrderId> 或 pay:<OrderId>:<步骤>），
--      重试必须复用：换 id 等于允许重复发货。
--   4) State 的每次迁移都是条件 UPDATE（CAS），不读后写；见 archive/plans/done/payment-callback-plan.md §5.3。
--   5) 金额一律「分」（BIGINT），不出现浮点。
--   6) 时间用 BIGINT 毫秒：与 user_item.UpdatedAtMs / gm_audit_log 同一口径，不受时区影响。
--
-- 表名全小写、列名驼峰（db/README.md 的强制规则）。
-- 幂等：本文件可以重复执行。
-- =====================================================================

-- 库由 00-server.create-databases.sql 建；本文件只建表，不切库
-- （目标库由执行器按文件名里的 target 决定，见 db/README.md）。

CREATE TABLE IF NOT EXISTS `pay_order` (
  `OrderId`          VARCHAR(64)   NOT NULL COMMENT '我方订单号（主键）；发货命令身份由它推导',
  `ThirdOrderId`     VARCHAR(128)  NULL COMMENT '渠道订单号；未支付前为 NULL，支付后唯一',
  `AccountId`        BIGINT        NULL COMMENT '下单账号；回调时未知则为 NULL',
  `UserId`           BIGINT        NOT NULL COMMENT '收货用户',
  `ZoneId`           INT           NOT NULL COMMENT '收货用户所在区服',
  `ProductId`        VARCHAR(64)   NOT NULL COMMENT '商品定义 id（下单/回调时冻结）',
  `AmountCent`       BIGINT        NOT NULL COMMENT '支付金额（分）',
  `Currency`         VARCHAR(8)    NOT NULL DEFAULT 'CNY' COMMENT '币种',
  `Channel`          VARCHAR(32)   NOT NULL COMMENT '支付渠道标识',
  `DeliverVia`       VARCHAR(16)   NOT NULL COMMENT 'INVENTORY / MAIL（建单时冻结，重试不得改）',
  `ItemsText`        TEXT          NOT NULL COMMENT '规范化发货内容 type:defineId:amount;...（冻结）',
  `PayloadDigest`    CHAR(64)      NOT NULL COMMENT '发货载荷摘要（sha256 hex）：同键不同内容据此拒绝',
  `State`            VARCHAR(16)   NOT NULL COMMENT 'CREATED / DELIVERING / DELIVERED / REJECTED / UNKNOWN / REFUNDING / REFUNDED',
  `DeliverCommandId` VARCHAR(64)   NOT NULL COMMENT '发货命令身份（pay:<OrderId>[:<步骤>]），建单时冻结',
  `PaidTimeMs`       BIGINT        NULL COMMENT '渠道给出的支付时刻；NULL = 未知',
  `ChannelAckAtMs`   BIGINT        NULL COMMENT '已回渠道成功的时刻',
  `DeliverTimeMs`    BIGINT        NULL COMMENT '发货定案时刻',
  `LastRetryTimeMs`  BIGINT        NULL COMMENT '最近一次投递/对账尝试时刻（退避按它算）',
  `RetryCount`       INT           NOT NULL DEFAULT 0 COMMENT '已尝试次数',
  `ResultCode`       VARCHAR(32)   NULL COMMENT '最近一次发货结论码',
  `ResultDetail`     VARCHAR(512)  NULL COMMENT '人读说明；不含凭据与完整载荷',
  `CreatedAtMs`      BIGINT        NOT NULL COMMENT '落账时刻',
  `UpdatedAtMs`      BIGINT        NOT NULL COMMENT '最后一次状态变化时刻',
  PRIMARY KEY (`OrderId`),
  UNIQUE KEY `Uk_ThirdOrder` (`ThirdOrderId`),
  KEY `Idx_State_Retry` (`State`, `LastRetryTimeMs`),
  KEY `Idx_User_Time` (`UserId`, `CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='支付订单账本 + 发货 outbox：一行一单，状态由条件 UPDATE 推进';

-- ---------------------------------------------------------------------
-- 回调审计：每次回调一行，只增不改。
--
-- 为什么**不存原始报文**：报文里有签名、渠道凭据片段与玩家信息，落库等于复制一份敏感数据；
-- 需要复现时由渠道凭 ThirdOrderId 重新查询。这里只留「收到过、签名结果、结论、摘要」。
-- 为什么 SignOk 也记失败的回调：连续 BAD_SIGN 是伪造/配置错误的信号，只记成功会把它丢掉。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `pay_callback_log` (
  `Id`            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '自增主键',
  `Channel`       VARCHAR(32)   NOT NULL COMMENT '支付渠道',
  `OrderId`       VARCHAR(64)   NULL COMMENT '解析出的我方订单号；解析失败为 NULL',
  `ThirdOrderId`  VARCHAR(128)  NULL COMMENT '渠道订单号',
  `SignOk`        TINYINT(1)    NOT NULL COMMENT '1 = 验签通过',
  `Outcome`       VARCHAR(24)   NOT NULL COMMENT 'ACCEPTED / DUPLICATE / BAD_SIGN / BAD_AMOUNT / BAD_PAYLOAD / REJECTED / NOT_PAID',
  `BodyDigest`    CHAR(64)      NOT NULL COMMENT '原始报文摘要（sha256 hex）；原文不存',
  `ClientIp`      VARCHAR(64)   NOT NULL COMMENT '对端地址（反向代理后是代理地址）',
  `ReceivedAtMs`  BIGINT        NOT NULL COMMENT '收到时刻',
  PRIMARY KEY (`Id`),
  KEY `Idx_Order` (`OrderId`),
  KEY `Idx_Time` (`ReceivedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='支付回调审计：每次回调一行，只增不改，不存原文';
