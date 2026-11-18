-- =====================================================================
-- 外部工程各库表的「当前结构」镜像（**本地开发/联调用，不是交付物**）
--
-- **库名已去掉外部工程的 `pjc5` 前缀**（2026-11-03 用户定）：`user` / `account` / `channel` /
-- `zone` / `config` / `warzone` / `userlog` / `zonelog` / `resource`。
-- 迁移链的**文件名**仍然是 `pjc5_<family>.sql`（外部工程的真名），**不要跟着改** ——
-- 文件名只用于「哪个文件对应哪个库」，改它等于改别人的仓库。
-- 库组名（`DbNames.USER` 等）也不受影响：代码按库组取连接，物理库名由部署方映射。
--
-- 权威来源：G:\c5001D_JDK21\server\db\<yyyyMMdd_HHmmss>\pjc5_<family>.sql
--           （883 个版本目录，按目录名升序应用；本文件是「初始 CREATE + 全部 ALTER」
--            合并后的结果，只覆盖 platform 代码实际读写的那 19 张表）
--
-- 为什么会有这个文件：迁移链是「只增不改」的，任何一张表的当前结构 = 初始 CREATE + 若干 ALTER。
-- 只照初始 CREATE 建库会缺列（实例：userdata 的 IdCard / LatestDeviceInfo / SdkUserId 都是后加的，
-- PackageId 还被从 INT 改成 VARCHAR(50)），报错出现在「字段不存在」这种与建库无关的位置。
--
-- 版权：这些表属于外部工程，版权归各自作者；本文件只是为了本地能跑起来，
--       **不要**当作本工程的交付物分发，也不要把 server/db/** 的迁移脚本复制进来。
--
-- 用法：本地联调时一次性建出（幂等）。生产环境请按 docs/database-schema.md §5 应用整条迁移链。
--
-- 大小写：迁移链建的是小写表名（userdata / account），而代码里写的是 UserData / Account。
--        Windows 默认不区分大小写所以能跑；Linux 部署必须 lower_case_table_names=1，
--        否则报「表不存在」，而错误信息只会带表名。
-- =====================================================================

CREATE DATABASE IF NOT EXISTS `user`    DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `account` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `channel` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `zone`    DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `config`  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `warzone` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `userlog` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `zonelog` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;

-- ---------------------------------------------------------------------
-- user（库组 USER）
-- 出处：20200220_184517 + 20201029_143500(IdCard) + 20210424_195322(LatestDeviceInfo)
--       + 20211019_150724(PackageId -> VARCHAR(50)) + 20260511_183107(SdkUserId)
-- ---------------------------------------------------------------------
USE `user`;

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

-- 出处：20211207_154800
-- **与原迁移脚本的差异（必须知道）**：原脚本写的是 `UserId BIGINT` / `BusinessId INT`（可空）
-- + `PRIMARY KEY (UserId, BusinessId)`，这在任何 MySQL 上都建不出来：
--   ERROR 1171 (42000): All parts of a PRIMARY KEY must be NOT NULL
-- 说明那份迁移在本机/该版本上**从未成功执行过**（或线上是手工改过的）。
-- 这里补成 NOT NULL：代码只做 `WHERE BusinessId=? AND UserId IN (...)` 的读，
-- 补 NOT NULL 不改变任何读语义，但让重建能跑通。重建线上库前请先与真实库对一次。
CREATE TABLE IF NOT EXISTS `business_open_record` (
  `UserId`           BIGINT(20) NOT NULL,
  `BusinessId`       INT(11) NOT NULL,
  `BusinessOpenTime` BIGINT(20) NULL,
  PRIMARY KEY (`UserId`, `BusinessId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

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

-- ---------------------------------------------------------------------
-- account（库组 ACCOUNT）
-- 出处：20200218_183816 + 20201201_212244(PackageId -> VARCHAR(50))
--       + 20250527_173212(Wechat* 四列)
-- ---------------------------------------------------------------------
USE `account`;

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

-- 出处：20201029_152800（IdCard 写入时 AES_ENCRYPT，读回是密文）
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

-- ---------------------------------------------------------------------
-- channel（库组 CHANNEL）
-- ChannelDAO 的 SQL 是 Channel2Account%s（按渠道分表）；新增渠道要同时建表。
-- 出处：20201028_201534（0）、20201201_212244（1）
-- ---------------------------------------------------------------------
USE `channel`;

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

-- ---------------------------------------------------------------------
-- zone（库组 ZONE）
-- 出处：20200219_184053
-- ---------------------------------------------------------------------
USE `zone`;

CREATE TABLE IF NOT EXISTS `c_zonecounter` (
  `ZoneId`         BIGINT(20) NOT NULL,
  `Key`            VARCHAR(200) NOT NULL COLLATE utf8mb4_bin,
  `Counter`        BIGINT(20) NOT NULL,
  `ExpireDatetime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`ZoneId`, `Key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `os_zoneobjectstorage` (
  `ZoneId`         BIGINT(20) NOT NULL,
  `Key`            VARCHAR(200) NOT NULL COLLATE utf8mb4_bin,
  `Data`           BLOB NULL,
  `ExpireDatetime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`ZoneId`, `Key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- ---------------------------------------------------------------------
-- config（库组 CONFIG）
-- 出处：20200219_184053
-- ---------------------------------------------------------------------
USE `config`;

CREATE TABLE IF NOT EXISTS `c_counter` (
  `Id`             BIGINT(20) NOT NULL,
  `Key`            VARCHAR(200) NOT NULL COLLATE utf8mb4_bin,
  `Counter`        BIGINT(20) NOT NULL,
  `ExpireDatetime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`Id`, `Key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `os_objectstorage` (
  `Id`             BIGINT(20) NOT NULL,
  `Key`            VARCHAR(200) NOT NULL COLLATE utf8mb4_bin,
  `Data`           LONGBLOB NULL,
  `ExpireDatetime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`Id`, `Key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- ---------------------------------------------------------------------
-- warzone（库组 WARZONE）
-- 注意：这个库是外部工程的战区玩法数据，与本工程 misc.warzone（活动分组）无关。
-- 出处：20201218_135500
-- ---------------------------------------------------------------------
USE `warzone`;

CREATE TABLE IF NOT EXISTS `c_warzonecounter` (
  `WarZoneId`      BIGINT(20) NOT NULL,
  `Key`            VARCHAR(200) NOT NULL COLLATE utf8_bin,
  `Counter`        BIGINT(20) NOT NULL,
  `ExpireDatetime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`WarZoneId`, `Key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8 COLLATE=utf8_general_ci;

-- ---------------------------------------------------------------------
-- 运行期自动建的分表（**通常不需要预建**，由代码里的 CREATE TABLE IF NOT EXISTS 建）
-- 这里只留一份结构，便于本地核对；实际表名带日期后缀。
-- ---------------------------------------------------------------------
USE `userlog`;

CREATE TABLE IF NOT EXISTS `UserMonitorLogs20261103` (
  `UserId`    BIGINT(20) UNSIGNED NOT NULL,
  `ZoneId`    INT(10) UNSIGNED NOT NULL,
  `IP`        VARCHAR(15) NOT NULL,
  `LogTime`   DATETIME NOT NULL,
  `OpType`    INT(10) NOT NULL,
  `OpContent` VARCHAR(1000) NOT NULL,
  KEY `Index_UserId` (`UserId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

USE `zonelog`;

CREATE TABLE IF NOT EXISTS `ZonePlatformOnlineLog20261103` (
  `ZoneId`         INT(10) UNSIGNED NOT NULL,
  `PlatformId`     INT(10) UNSIGNED NOT NULL,
  `RecordDateTime` DATETIME NOT NULL,
  `UserCount`      INT(10) UNSIGNED NOT NULL,
  KEY `Index_ZoneIdAndPlatformId` (`ZoneId`, `PlatformId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8;
