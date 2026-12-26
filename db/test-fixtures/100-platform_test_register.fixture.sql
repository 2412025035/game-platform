-- =====================================================================
-- **仅用于本地 / CI 的真实库用例**：注册人数上限计数/预留表的夹具
--
-- 被测代码：`ZoneRegisterLimiter`（`user.resolveOrCreate` 新建路径的计数与幂等）、
-- `ZoneRegisterReconciler`（合服累加/欠账补齐/残留清理）
-- 用例：`com.zyd.game.gameserver.user.login.ZoneRegisterLimiterRealDbTest`、
-- `com.zyd.game.gameserver.user.login.ZoneRegisterReconcilerRealDbTest`
--
-- `zone_register_counter` / `zone_register_reservation` 结构必须与
-- `db/schema/07-resource.schema.sql` 一致；后三张是 `zoneconfig/zoneunit/zonemergerecord`
-- 的**最小子集**（只含对账用到的列），供对账用例在独立库里构造合服/上限场景。
-- 库名固定 `platform_test_register`，用例只在自己建的库里清/灌数据，不碰 `resource`。
-- 幂等：本文件可以重复执行。
-- =====================================================================

CREATE DATABASE IF NOT EXISTS `platform_test_register`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `zone_register_counter` (
  `ZoneUnitId`    INT UNSIGNED    NOT NULL,
  `RegisterCount` BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `UpdatedAtMs`   BIGINT          NOT NULL DEFAULT 0,
  PRIMARY KEY (`ZoneUnitId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `zone_register_reservation` (
  `AccountId`    BIGINT UNSIGNED  NOT NULL,
  `ZoneUnitId`   INT UNSIGNED     NOT NULL,
  `ZoneId`       INT UNSIGNED     NOT NULL,
  `State`        TINYINT UNSIGNED NOT NULL DEFAULT 0,
  `Token`        VARCHAR(64)      NOT NULL,
  `ReservedAtMs` BIGINT           NOT NULL DEFAULT 0,
  `UpdatedAtMs`  BIGINT           NOT NULL DEFAULT 0,
  PRIMARY KEY (`AccountId`, `ZoneUnitId`),
  KEY `Idx_State_ReservedAt` (`State`, `ReservedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 以下三张为对账用例所需的最小列子集（与 05-resource.schema.sql 同名同类型）。
CREATE TABLE IF NOT EXISTS `zoneunit` (
  `ZoneUnitId`     INT UNSIGNED NOT NULL,
  `NodeId`         INT          NOT NULL DEFAULT 0,
  `ZoneDbName`     VARCHAR(50)  NOT NULL DEFAULT '',
  `RedisNodeNames` VARCHAR(500) NOT NULL DEFAULT '',
  `Description`    VARCHAR(1000) NOT NULL DEFAULT '',
  PRIMARY KEY (`ZoneUnitId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `zoneconfig` (
  `ZoneId`              INT UNSIGNED NOT NULL,
  `ZoneUnitId`          INT UNSIGNED NOT NULL,
  `EnableLimitRegister` TINYINT(3) UNSIGNED NOT NULL DEFAULT 0,
  `CurRegisterCount`    INT UNSIGNED NOT NULL DEFAULT 0,
  `MaxRegisterCount`    INT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (`ZoneId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `zonemergerecord` (
  `TaskIdentifier` VARCHAR(50)   NOT NULL,
  `RecordDateTime` DATETIME      NOT NULL,
  `FromZoneRIds`   VARCHAR(5000) NOT NULL,
  `ToZoneRId`      INT UNSIGNED  NOT NULL,
  PRIMARY KEY (`TaskIdentifier`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;
