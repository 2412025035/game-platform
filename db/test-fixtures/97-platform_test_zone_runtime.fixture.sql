-- =====================================================================
-- **仅用于本地 / CI 的真实库用例**：区服配置（`gameserver.zone.config`）的夹具结构
--
-- 被测代码：`ZoneConfigRow`（把 `SELECT *,NOW() AS NowDateTime FROM ZoneConfig` 读成 `ZoneConfig`）
-- 用例：`com.zyd.game.gameserver.zone.config.ZoneConfigRowTest`
--
-- 与 `95-platform_test_zone.fixture.sql` 的区别（**两张夹具不能互相替代**）：
--   * `95-` 只建 `JdbcZoneDirectorySource` 读的 7 列（战区目录用）；
--   * 本文件建**运行期区服配置**需要的全列（含 `HostPort4<用途>` 动态列、注册/在线上限、
--     展示与运行起止、`Tags`、`BatchId`），因为 `ZoneConfigRow` 要按元数据扫动态列。
--
-- 权威结构在外部工程的迁移链里：`server/db/20200217_182115/resource_struct.sql`（+ 后续 ALTER）。
-- 差异必须知道：
--   * `ZoneDisplayId` / `EnableLimitRegister` 是**后来 ALTER 加的列**，所以本文件同时建了一张
--     **没有这两列的** `ZoneConfigLegacy`，用来验证"旧库也能起来"（缺列时回落 zoneId / 不限制注册）；
--   * `HostPort4<用途>` 是**动态列**（按用途一列、列名不固定），本文件只建 `mainserver` 与 `mainapp`
--     两个用途作代表 —— 代码不能写死这两个名字。
--
-- 库名固定为 `platform_test_zone_runtime`：用例只在自己建的库里增删行，
-- **不会**碰 `resource` 库（那台库在部署环境里是真数据）。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

CREATE DATABASE IF NOT EXISTS `platform_test_zone_runtime`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- 库由用例自己建（见 platform_test_* 的 CREATE DATABASE）；本文件只建表，不切库。

-- 节点目录（Stage 5 A1 起 ZoneLoader 会 `SELECT * FROM NodeConfig`；缺表会让整轮加载失败）
CREATE TABLE IF NOT EXISTS `NodeConfig` (
  `NodeId`       INT          NOT NULL,
  `TcpHostPort`  VARCHAR(64)  NOT NULL,
  `PeerHostPort` VARCHAR(64)  NOT NULL,
  `Description`  VARCHAR(200) NULL DEFAULT NULL,
  PRIMARY KEY (`NodeId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='夹具：节点目录（客户端端口与互调端口分开）';

CREATE TABLE IF NOT EXISTS `ZoneConfig` (
  `ZoneId`              INT          NOT NULL,
  `Name`                VARCHAR(64)  NOT NULL DEFAULT '',
  `ZoneDisplayId`       INT          NOT NULL DEFAULT 0,
  `ZoneResourceId`      INT          NOT NULL DEFAULT 0,
  `OpenDateTime`        DATETIME     NULL,
  `IsUsing`             TINYINT      NOT NULL DEFAULT 1,
  `EnableLimitRegister` TINYINT      NOT NULL DEFAULT 0,
  `CurRegisterCount`    INT          NOT NULL DEFAULT 0,
  `MaxRegisterCount`    INT          NOT NULL DEFAULT 0,
  `MaxOnlineCount`      INT          NOT NULL DEFAULT 0,
  `DisplayStartDateTime` DATETIME    NULL,
  `DisplayEndDateTime`  DATETIME     NULL,
  `RunStartDateTime`    DATETIME     NULL,
  `RunEndDateTime`      DATETIME     NULL,
  `StateExpression`     VARCHAR(200) NULL,
  `MarkExpression`      VARCHAR(200) NULL,
  `Tags`                VARCHAR(200) NOT NULL DEFAULT '',
  `BatchId`             INT          NOT NULL DEFAULT 0,
  `UserDbAlias`         VARCHAR(64)  NULL DEFAULT NULL,
  `HostPort4MainServer` VARCHAR(500) NOT NULL DEFAULT '',
  `HostPort4MainApp`    VARCHAR(500) NOT NULL DEFAULT '',
  PRIMARY KEY (`ZoneId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='夹具：运行期区服配置的全列';

-- 旧库形态：没有 ZoneDisplayId / EnableLimitRegister（这两列是后来的 ALTER 加的）
CREATE TABLE IF NOT EXISTS `ZoneConfigLegacy` (
  `ZoneId`              INT          NOT NULL,
  `Name`                VARCHAR(64)  NOT NULL DEFAULT '',
  `ZoneResourceId`      INT          NOT NULL DEFAULT 0,
  `OpenDateTime`        DATETIME     NULL,
  `IsUsing`             TINYINT      NOT NULL DEFAULT 1,
  `CurRegisterCount`    INT          NOT NULL DEFAULT 0,
  `MaxRegisterCount`    INT          NOT NULL DEFAULT 0,
  `MaxOnlineCount`      INT          NOT NULL DEFAULT 0,
  `DisplayStartDateTime` DATETIME    NULL,
  `DisplayEndDateTime`  DATETIME     NULL,
  `RunStartDateTime`    DATETIME     NULL,
  `RunEndDateTime`      DATETIME     NULL,
  `StateExpression`     VARCHAR(200) NULL,
  `MarkExpression`      VARCHAR(200) NULL,
  `Tags`                VARCHAR(200) NOT NULL DEFAULT '',
  `BatchId`             INT          NOT NULL DEFAULT 0,
  `HostPort4MainServer` VARCHAR(500) NOT NULL DEFAULT '',
  PRIMARY KEY (`ZoneId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='夹具：旧库形态（缺 ZoneDisplayId / EnableLimitRegister）';

CREATE TABLE IF NOT EXISTS `ZoneResource` (
  `ZoneResourceId`  INT          NOT NULL,
  `NodeId`          INT          NOT NULL DEFAULT 0,
  `ZoneDbName`      VARCHAR(64)  NULL,
  `RedisNodeNames`  VARCHAR(500) NULL,
  PRIMARY KEY (`ZoneResourceId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='夹具：合服单元';

-- 幂等迁移：夹具库可能是旧版脚本建的（CREATE IF NOT EXISTS 不会补列）。
-- Stage 5 A1 加了 NodeId，A2 加了 UserDbAlias、删了 UserDbRegexNames / UserIdRanges。
SET @has_node_id := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ZoneResource' AND COLUMN_NAME = 'NodeId');
SET @ddl := IF(@has_node_id = 0,
  'ALTER TABLE `ZoneResource` ADD COLUMN `NodeId` INT NOT NULL DEFAULT 0', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_user_db_alias := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ZoneConfig' AND COLUMN_NAME = 'UserDbAlias');
SET @ddl := IF(@has_user_db_alias = 0,
  'ALTER TABLE `ZoneConfig` ADD COLUMN `UserDbAlias` VARCHAR(64) NULL DEFAULT NULL', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_udb_regex := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ZoneResource' AND COLUMN_NAME = 'UserDbRegexNames');
SET @ddl := IF(@has_udb_regex > 0, 'ALTER TABLE `ZoneResource` DROP COLUMN `UserDbRegexNames`', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_uid_ranges := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ZoneResource' AND COLUMN_NAME = 'UserIdRanges');
SET @ddl := IF(@has_uid_ranges > 0, 'ALTER TABLE `ZoneResource` DROP COLUMN `UserIdRanges`', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

CREATE TABLE IF NOT EXISTS `ZoneMergeRecord` (
  `TaskIdentifier`  VARCHAR(50)  NOT NULL,
  `RecordDateTime`  DATETIME     NOT NULL,
  `FromZoneRIds`    VARCHAR(5000) NOT NULL,
  `ToZoneRId`       INT UNSIGNED NOT NULL,
  `ToZoneIds`       VARCHAR(5000) NOT NULL,
  `FromZoneIds`     VARCHAR(5000) NOT NULL,
  `EnableActivity`  TINYINT UNSIGNED NOT NULL DEFAULT 1,
  PRIMARY KEY (`TaskIdentifier`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8
  COMMENT='夹具：合服记录';

-- 心跳表：主键是 (ZoneId, ImageId)，所以同一区服的多份镜像可以共存（多活/灰度）。
-- `ZoneLoader.keepHeartbeat` 用 `REPLACE` 写它，`loadZoneImageMap` 读 `LatestHit > NOW()-15s` 的那些。
CREATE TABLE IF NOT EXISTS `ZoneState` (
  `ZoneId`       INT          NOT NULL,
  `ImageId`      INT          NOT NULL,
  `Host`         VARCHAR(100) NOT NULL DEFAULT '',
  `Port`         INT          NOT NULL DEFAULT 0,
  `CurUserCount` INT          NOT NULL DEFAULT 0,
  `MaxUserCount` INT          NOT NULL DEFAULT 0,
  `LatestHit`    DATETIME     NOT NULL,
  PRIMARY KEY (`ZoneId`, `ImageId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='夹具：心跳（ZoneState）';
