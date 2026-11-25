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
