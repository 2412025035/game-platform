-- 物品命令「原子提交 / 持久幂等」对照实验的表（2026-11-25）。
--
-- 性质：**实验夹具，不是交付物**。与 95/96/97 同类，只在本地或联调库执行，
-- 用来比较几种提交方案的真实行为；生产表结构等 ITEM03 结论确定后再写进
-- schema/12-platform-item.sql（那才是交付物）。
--
-- 为什么必须用真库而不是 H2：这三个问题（单语句多行是否原子、ON DUPLICATE KEY UPDATE
-- 里能否做条件累加、显式事务回滚后行锁与自增的表现）全部是 MySQL 5.7 的实现细节。
-- 用内存库测出来的结论放到生产上会直接失效。
--
-- 表名一律带 exp_ 前缀：一眼能看出不是业务表，误配到生产时也容易发现。

USE `platform_item`;

-- 方案 A/B 用：只存持有量，没有命令痕迹。
CREATE TABLE IF NOT EXISTS `exp_item_plain` (
  `UserId`   BIGINT NOT NULL,
  `DefineId` INT    NOT NULL,
  `Amount`   BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (`UserId`, `DefineId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='实验：无幂等痕迹的持有量';

-- 方案 C 用：每行记「最近一次生效的命令」，靠它挡同一命令的重复累加。
-- 注意这个设计只记得住「最近一次」，历史命令重放挡不住 —— 那正是实验要量出来的缺陷。
CREATE TABLE IF NOT EXISTS `exp_item_guarded` (
  `UserId`        BIGINT      NOT NULL,
  `DefineId`      INT         NOT NULL,
  `Amount`        BIGINT      NOT NULL DEFAULT 0,
  `LastCommandId` VARCHAR(64) NOT NULL,
  PRIMARY KEY (`UserId`, `DefineId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='实验：用最近一次命令 id 挡重复';

-- 方案 A/D 用：命令表（幂等键 + 载荷摘要 + 结论）。
-- 唯一键是 CommandId 而不是 (UserId, CommandId)：调用方的命令 id 本身就应当全局唯一，
-- 这样「同一个 id 换了用户」也能被发现，而不是各自记一笔。
CREATE TABLE IF NOT EXISTS `exp_command` (
  `CommandId`     VARCHAR(64) NOT NULL,
  `UserId`        BIGINT      NOT NULL,
  `PayloadDigest` CHAR(64)    NOT NULL,
  `State`         VARCHAR(16) NOT NULL,
  `AppliedAtMs`   BIGINT      NOT NULL,
  PRIMARY KEY (`CommandId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='实验：命令幂等表';

-- 方案 E/F 用：追加流水。命令幂等键进**唯一键**，所以一次命令的多行写入是单条语句，
-- 重放会撞唯一键 —— 不需要额外的命令表，也不需要事务。
CREATE TABLE IF NOT EXISTS `exp_ledger` (
  `Seq`       BIGINT      NOT NULL AUTO_INCREMENT COMMENT '全局递增，用作快照水位',
  `CommandId` VARCHAR(64) NOT NULL,
  `UserId`    BIGINT      NOT NULL,
  `DefineId`  INT         NOT NULL,
  `Delta`     BIGINT      NOT NULL,
  PRIMARY KEY (`Seq`),
  UNIQUE KEY `Uk_Command_Define` (`CommandId`, `DefineId`),
  KEY `Idx_User_Define_Seq` (`UserId`, `DefineId`, `Seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='实验：追加流水（写=单条多行语句）';

-- 方案 F 用：压缩后的快照。唯一键含水位，所以同一水位重复写入是幂等的。
CREATE TABLE IF NOT EXISTS `exp_snapshot` (
  `UserId`   BIGINT NOT NULL,
  `DefineId` INT    NOT NULL,
  `UpToSeq`  BIGINT NOT NULL COMMENT '这份快照已包含到哪个流水 Seq（含）',
  `Amount`   BIGINT NOT NULL,
  PRIMARY KEY (`UserId`, `DefineId`, `UpToSeq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='实验：流水压缩快照';
