-- =====================================================================
-- account.schema.sql —— account 库的结构（外部工程；本地开发用，不是本工程交付物）
--
-- 为什么在这里：本地要跑**真实登录 / 合并 / 计数**，这些表必须存在。
-- 权威来源：G:\c5001D_JDK21\server\db\<yyyyMMdd_HHmmss>\pjc5_<family>.sql
--           （本文件是「初始 CREATE + 全部 ALTER」合并后的结果，只覆盖 game-platform 代码实际读写的表）
-- 生产环境：不执行本文件，由外部迁移链维护（见 docs/reference/database-schema.md §5）。
-- 大小写：迁移链建小写表名，代码写 UserData / Account；Linux 必须 lower_case_table_names=1。
-- 本文件**不含 USE**：目标库由执行器按文件名里的 target 选择（见 db/README.md）。
-- =====================================================================

-- ---------------------------------------------------------------------
-- account（库组 ACCOUNT）
-- 出处：20200218_183816 + 20201201_212244(PackageId -> VARCHAR(50))
--       + 20250527_173212(Wechat* 四列)
-- ---------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `account` (
  `AccountId`          BIGINT(20) NOT NULL DEFAULT '0',
  `PackageId`          VARCHAR(50) NULL DEFAULT NULL,
  `LoginType`          INT(11) NULL DEFAULT NULL,
  `ChannelId`          INT(11) NULL DEFAULT NULL,
  `ThirdAccount`       VARCHAR(50) NULL DEFAULT NULL COLLATE utf8mb4_bin,
  `ThirdUserName`      VARCHAR(100) NULL DEFAULT NULL COLLATE utf8mb4_bin,
  `FacilityId`         VARCHAR(500) NULL DEFAULT NULL COLLATE utf8mb4_bin,
  `WechatAppId`        VARCHAR(50) NULL DEFAULT NULL,
  `WechatOpenId`       VARCHAR(50) NULL DEFAULT NULL,
  `WechatUnionId`      VARCHAR(50) NULL DEFAULT NULL,
  `WechatReferrerInfo` VARCHAR(1000) NULL DEFAULT NULL,
  `ActiveTime`         DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`AccountId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS `accountdata` (
  `AccountId`        BIGINT(20) UNSIGNED NOT NULL,
  `RegisterTime`     DATETIME NULL DEFAULT NULL,
  `LatestLoginTime`  DATETIME NULL DEFAULT NULL,
  `LatestLogoutTime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`AccountId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `account2zone` (
  `AccountId` BIGINT(20) UNSIGNED NOT NULL,
  `ZoneId`    INT(10) UNSIGNED NOT NULL,
  `UserId`    BIGINT(20) UNSIGNED NOT NULL,
  PRIMARY KEY (`AccountId`, `ZoneId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 出处：20201029_152800。现有 AccountDAO 的 AES_ENCRYPT 只作用于 Name；IdCard 明文存储。
CREATE TABLE IF NOT EXISTS `accountidcard` (
  `AccountId` BIGINT(20) NOT NULL,
  `Name`      VARCHAR(30) NOT NULL,
  `IdCard`    VARCHAR(50) NOT NULL,
  PRIMARY KEY (`AccountId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `accountonlinerecord` (
  `AccountId`     BIGINT(20) UNSIGNED NOT NULL,
  `Date`          DATE NOT NULL,
  `UserId`        BIGINT(20) UNSIGNED NOT NULL,
  `OnlineSeconds` INT(10) UNSIGNED NOT NULL,
  `LoginCount`    INT(10) UNSIGNED NOT NULL DEFAULT '0',
  PRIMARY KEY (`AccountId`, `Date`, `UserId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 出处：20200219_184053
CREATE TABLE IF NOT EXISTS `c_accountcounter` (
  `AccountId`      BIGINT(20) NOT NULL,
  `Key`            VARCHAR(200) NOT NULL COLLATE utf8mb4_bin,
  `Counter`        BIGINT(20) NOT NULL,
  `ExpireDatetime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`AccountId`, `Key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
