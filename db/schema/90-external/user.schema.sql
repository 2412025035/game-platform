-- =====================================================================
-- user.schema.sql —— user 库的结构（外部工程；本地开发用，不是本工程交付物）
--
-- 为什么在这里：本地要跑**真实登录 / 合并 / 计数**，这些表必须存在。
-- 权威来源：G:\c5001D_JDK21\server\db\<yyyyMMdd_HHmmss>\pjc5_<family>.sql
--           （本文件是「初始 CREATE + 全部 ALTER」合并后的结果，只覆盖 game-platform 代码实际读写的表）
-- 生产环境：不执行本文件，由外部迁移链维护（见 docs/reference/database-schema.md §5）。
-- 大小写：迁移链建小写表名，代码写 UserData / Account；Linux 必须 lower_case_table_names=1。
-- 本文件**不含 USE**：目标库由执行器按文件名里的 target 选择（见 db/README.md）。
-- 已移除 business_open_record：只被一个零调用方的查询引用，本地登录链路用不到。
-- =====================================================================

-- ---------------------------------------------------------------------
-- user（库组 USER）
-- 出处：20200220_184517 + 20201029_143500(IdCard) + 20210424_195322(LatestDeviceInfo)
--       + 20211019_150724(PackageId -> VARCHAR(50)) + 20260511_183107(SdkUserId)
-- ---------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `userdata` (
  `UserId`            BIGINT(20) UNSIGNED NOT NULL,
  `AccountId`         BIGINT(20) UNSIGNED NOT NULL DEFAULT '0',
  `ZoneId`            INT(10) UNSIGNED NOT NULL DEFAULT '0',
  `PlatformId`        INT(10) UNSIGNED NOT NULL DEFAULT '0',
  `PackageId`         VARCHAR(50) NOT NULL DEFAULT '0',
  `LoginType`         INT(10) UNSIGNED NOT NULL DEFAULT '0',
  `ChannelId`         INT(10) UNSIGNED NOT NULL DEFAULT '0',
  `ThirdAccount`      VARCHAR(50) NULL DEFAULT NULL,
  `ThirdUserName`     VARCHAR(50) NULL DEFAULT NULL,
  `RegisterTime`      DATETIME NULL DEFAULT NULL,
  `LatestLoginTime`   DATETIME NULL DEFAULT NULL,
  `LatestLogoutTime`  DATETIME NULL DEFAULT NULL,
  `LatestDeviceInfo`  VARCHAR(50) NULL DEFAULT NULL,
  `AddictionSeconds`  INT(10) UNSIGNED NULL DEFAULT '0',
  `IsAdult`           TINYINT(3) UNSIGNED NULL DEFAULT '0',
  `IsAssistAccount`   TINYINT(3) UNSIGNED NULL DEFAULT '0',
  `IdCard`            VARCHAR(30) NULL DEFAULT NULL,
  `SdkUserId`         VARCHAR(100) NOT NULL DEFAULT '',
  PRIMARY KEY (`UserId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 角色名来源：外部工程的 majesty 主体表还有大量养成列；本文件只建 game-platform
-- 代码实际读取的最小列集。user.listRoles 按 UserId 批量读 Nickname，不能用
-- ThirdUserName（那是渠道账号昵称，不是游戏角色名）。生产由外部迁移链维护完整表。
CREATE TABLE IF NOT EXISTS `majesty` (
  `UserId`   BIGINT(20) UNSIGNED NOT NULL,
  `Nickname` VARCHAR(18) NOT NULL,
  PRIMARY KEY (`UserId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 出处：20200220_184517
-- 在线时长记录（登录 / 下线时写）
CREATE TABLE IF NOT EXISTS `useronlinerecord` (
  `UserId`        BIGINT(20) UNSIGNED NOT NULL,
  `Date`          DATE NOT NULL,
  `OnlineSeconds` INT(10) UNSIGNED NOT NULL,
  `LoginCount`    INT(10) UNSIGNED NOT NULL DEFAULT '0',
  `armyId`        BIGINT(20) NULL DEFAULT NULL,
  PRIMARY KEY (`UserId`, `Date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 出处：20200220_184517
-- 玩家的「游玩状态」（如防沉迷时长、限时活动状态）。登录校验会读它：
-- `SELECT *,NOW() NowTime FROM UserPlayState WHERE UserId=?`。
-- 早先这份镜像漏了这张表，症状是登录直接回 `resultConst=2003 登陆异常`，
-- 而真正的错在日志里：`Table 'user.userplaystate' doesn't exist`（2026-11-17 本地联调实测）。
CREATE TABLE IF NOT EXISTS `userplaystate` (
  `UserId`    BIGINT(20) UNSIGNED NOT NULL,
  `PlayState` SMALLINT(5) UNSIGNED NOT NULL,
  `IsForever` TINYINT(3) UNSIGNED NOT NULL,
  `StartTime` DATETIME NOT NULL,
  `EndTime`   DATETIME NOT NULL,
  PRIMARY KEY (`UserId`, `PlayState`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 出处：20200220_184517
CREATE TABLE IF NOT EXISTS `userloginrecord` (
  `UserId`      BIGINT(20) UNSIGNED NOT NULL,
  `LoginIndex`  INT(10) UNSIGNED NOT NULL,
  `LoginRecord` BIGINT(20) NOT NULL,
  PRIMARY KEY (`UserId`, `LoginIndex`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 出处：20200219_184053
CREATE TABLE IF NOT EXISTS `c_usercounter` (
  `UserId`         BIGINT(20) NOT NULL,
  `Key`            VARCHAR(200) NOT NULL COLLATE utf8mb4_bin,
  `Counter`        BIGINT(20) NOT NULL,
  `ExpireDatetime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`UserId`, `Key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 出处：20200219_184053
CREATE TABLE IF NOT EXISTS `os_userobjectstorage` (
  `UserId`         BIGINT(20) NOT NULL,
  `Key`            VARCHAR(200) NOT NULL COLLATE utf8mb4_bin,
  `Data`           BLOB NULL,
  `ExpireDatetime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`UserId`, `Key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
