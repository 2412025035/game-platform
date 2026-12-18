-- =====================================================================
-- channel.schema.sql —— channel 库的结构（外部工程；本地开发用，不是本工程交付物）
--
-- 为什么在这里：本地要跑**真实登录 / 合并 / 计数**，这些表必须存在。
-- 权威来源：G:\c5001D_JDK21\server\db\<yyyyMMdd_HHmmss>\pjc5_<family>.sql
--           （本文件是「初始 CREATE + 全部 ALTER」合并后的结果，只覆盖 game-platform 代码实际读写的表）
-- 生产环境：不执行本文件，由外部迁移链维护（见 docs/reference/database-schema.md §5）。
-- 大小写：迁移链建小写表名，代码写 UserData / Account；Linux 必须 lower_case_table_names=1。
-- 本文件**不含 USE**：目标库由执行器按文件名里的 target 选择（见 db/README.md）。
-- =====================================================================

-- ---------------------------------------------------------------------
-- channel（库组 CHANNEL）
-- ChannelDAO 的 SQL 是 Channel2Account%s（按渠道分表）；新增渠道要同时建表。
-- 出处：20201028_201534（0）、20201201_212244（1）
-- ---------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `channel2account0` (
  `ChannelId`     INT(11) NOT NULL,
  `ThirdAccount`  VARCHAR(50) NOT NULL COLLATE utf8mb4_bin,
  `ThirdUserName` VARCHAR(100) NULL DEFAULT NULL COLLATE utf8mb4_bin,
  `AccountId`     BIGINT(20) NULL DEFAULT NULL,
  `ActiveTime`    DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`ChannelId`, `ThirdAccount`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `channel2account1` (
  `ChannelId`     INT(11) NOT NULL,
  `ThirdAccount`  VARCHAR(50) NOT NULL COLLATE utf8mb4_bin,
  `ThirdUserName` VARCHAR(100) NULL DEFAULT NULL COLLATE utf8mb4_bin,
  `AccountId`     BIGINT(20) NULL DEFAULT NULL,
  `ActiveTime`    DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`ChannelId`, `ThirdAccount`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
