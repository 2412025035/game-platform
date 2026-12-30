-- =====================================================================
-- **仅用于本地 / CI 的真实库用例**：登录网关多环境与包体可见性 E2E 的夹具
--
-- 被测代码：`ResourceZoneLoader`（目录）、`PackageVisibility`（包体过滤）、
--           `LoginEnvironmentFactory`（多环境装配、资源库模式）、`LoginGatewayController`。
-- 用例：`com.zyd.game.loginserver.e2e.LoginMultiEnvRealDbAndRedisE2ETest`
--
-- 与 95-/96-/97- 的区别：
--   * 目录与配置必须在同一个库（`loginserver` 只持有一个资源库连接，且包体过滤与目录来自同库）；
--   * 夹具固定四类区服与包状态行，让 E2E 能精确断言：
--       101 `vip`                → ALLOW（Allowed 命中）
--       102 `vip#deny-vip`       → DENY（Deny 优先）
--       103 `vip|hidden-vip`     → HIDDEN（列表隐藏、允许直选）
--       104 `other`              → DENY（Allowed 非空未命中）
--   * `CommonConfig.defaultPackageVersion = 2.0`，且 1.0 行故意配成全部拒绝：
--     若网关没从库读版本而退回默认 `1.0`，`/zones` 会返回 0 个区服而被用例抓到。
--
-- 库名固定为 `platform_test_login`：用例只在自己建的库里清/灌数据，
-- **不会**碰 `resource` 库（部署环境里那是真数据）。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

CREATE DATABASE IF NOT EXISTS `platform_test_login`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_general_ci;

-- 库由用例先建库再连过来执行；本文件只建表，不写 USE。

CREATE TABLE IF NOT EXISTS `nodeconfig` (
  `NodeId`       INT          NOT NULL,
  `TcpHostPort`  VARCHAR(64)  NOT NULL,
  `PeerHostPort` VARCHAR(64)  NOT NULL,
  `Description`  VARCHAR(200) NULL DEFAULT NULL,
  PRIMARY KEY (`NodeId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `zoneunit` (
  `ZoneUnitId`     INT UNSIGNED NOT NULL,
  `NodeId`         INT          NOT NULL DEFAULT 0,
  `ZoneDbName`     VARCHAR(50)  NOT NULL,
  `RedisNodeNames` VARCHAR(500) NOT NULL,
  `Description`    VARCHAR(1000) NOT NULL,
  PRIMARY KEY (`ZoneUnitId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `zoneconfig` (
  `ZoneId`                  INT UNSIGNED NOT NULL,
  `Name`                    VARCHAR(20)  NOT NULL,
  `ZoneDisplayId`           INT UNSIGNED NOT NULL DEFAULT 0,
  `ZoneUnitId`              INT UNSIGNED NOT NULL,
  `OpenDateTime`            DATETIME     NOT NULL DEFAULT '2016-01-01 00:00:00',
  `IsUsing`                 TINYINT(3) UNSIGNED NOT NULL,
  `EnableLimitRegister`     TINYINT(3) UNSIGNED NOT NULL DEFAULT 0,
  `CurRegisterCount`        INT UNSIGNED NOT NULL,
  `CurRechargeUserCount`    INT UNSIGNED NOT NULL,
  `CurAllRechargeUserCount` INT UNSIGNED NOT NULL DEFAULT 0,
  `MaxRegisterCount`        INT UNSIGNED NOT NULL,
  `MaxOnlineCount`          INT UNSIGNED NOT NULL,
  `DisplayStartDateTime`    DATETIME     NOT NULL,
  `DisplayEndDateTime`      DATETIME     NOT NULL,
  `RunStartDateTime`        DATETIME     NOT NULL,
  `RunEndDateTime`          DATETIME     NOT NULL,
  `StateExpression`         VARCHAR(1000) NOT NULL,
  `MarkExpression`          VARCHAR(1000) NOT NULL,
  `Tags`                    VARCHAR(100) NOT NULL DEFAULT '',
  `BatchId`                 INT          NOT NULL,
  `UserDbAlias`             VARCHAR(64)  NULL DEFAULT NULL,
  PRIMARY KEY (`ZoneId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `zonemergerecord` (
  `TaskIdentifier` VARCHAR(50)   NOT NULL,
  `RecordDateTime` DATETIME      NOT NULL,
  `FromZoneRIds`   VARCHAR(5000) NOT NULL,
  `ToZoneRId`      INT UNSIGNED  NOT NULL,
  `ToZoneIds`      VARCHAR(5000) NOT NULL,
  `FromZoneIds`    VARCHAR(5000) NOT NULL,
  `EnableActivity` TINYINT UNSIGNED NOT NULL DEFAULT 1,
  PRIMARY KEY (`TaskIdentifier`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `commonconfig` (
  `Name`  VARCHAR(100) NOT NULL,
  `Value` VARCHAR(100) DEFAULT NULL,
  PRIMARY KEY (`Name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `zone_register_counter` (
  `ZoneUnitId`    INT UNSIGNED     NOT NULL,
  `RegisterCount` BIGINT UNSIGNED  NOT NULL DEFAULT 0,
  `UpdatedAtMs`   BIGINT           NOT NULL DEFAULT 0,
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

CREATE TABLE IF NOT EXISTS `packagestateconfig` (
  `EnvId`             INT          NOT NULL,
  `PackageId`         VARCHAR(50)  NOT NULL DEFAULT '',
  `Version`           VARCHAR(50)  NOT NULL,
  `AllowedZoneTags`   VARCHAR(200) NOT NULL DEFAULT '',
  `HiddenZoneTags`    VARCHAR(100) NOT NULL DEFAULT '',
  `DenyZoneTags`      VARCHAR(100) NOT NULL DEFAULT '',
  `AllowedNoticeTags` VARCHAR(200) NOT NULL DEFAULT '',
  `HiddenNoticeTags`  VARCHAR(100) NOT NULL DEFAULT '',
  `DenyNoticeTags`    VARCHAR(100) NOT NULL DEFAULT '',
  `IsUsing`           TINYINT(4)   NOT NULL,
  PRIMARY KEY (`EnvId`, `PackageId`, `Version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

INSERT INTO `nodeconfig` (`NodeId`, `TcpHostPort`, `PeerHostPort`, `Description`) VALUES
  (1, '127.0.0.1:61234', '127.0.0.1:61245', 'login e2e fixture node')
ON DUPLICATE KEY UPDATE
  `TcpHostPort` = VALUES(`TcpHostPort`),
  `PeerHostPort` = VALUES(`PeerHostPort`),
  `Description` = VALUES(`Description`);

INSERT INTO `zoneunit` (`ZoneUnitId`, `NodeId`, `ZoneDbName`, `RedisNodeNames`, `Description`) VALUES
  (101, 1, 'zone', 'session', 'login e2e unit 101'),
  (102, 1, 'zone', 'session', 'login e2e unit 102'),
  (103, 1, 'zone', 'session', 'login e2e unit 103'),
  (104, 1, 'zone', 'session', 'login e2e unit 104'),
  (105, 1, 'zone', 'session', 'login e2e unit 105 (register full)')
ON DUPLICATE KEY UPDATE
  `NodeId` = VALUES(`NodeId`),
  `ZoneDbName` = VALUES(`ZoneDbName`),
  `RedisNodeNames` = VALUES(`RedisNodeNames`),
  `Description` = VALUES(`Description`);

INSERT INTO `zoneconfig`
  (`ZoneId`, `Name`, `ZoneDisplayId`, `ZoneUnitId`, `OpenDateTime`, `IsUsing`,
   `EnableLimitRegister`, `CurRegisterCount`, `CurRechargeUserCount`, `CurAllRechargeUserCount`,
   `MaxRegisterCount`, `MaxOnlineCount`,
   `DisplayStartDateTime`, `DisplayEndDateTime`, `RunStartDateTime`, `RunEndDateTime`,
   `StateExpression`, `MarkExpression`, `Tags`, `BatchId`, `UserDbAlias`)
VALUES
  (101, 'allow-101', 101, 101, '2020-01-01 00:00:00', 1,
   0, 0, 0, 0, 1000000, 100000,
   '2020-01-01 00:00:00', '2099-12-31 23:59:59', '2020-01-01 00:00:00', '2099-12-31 23:59:59',
   '', '', 'vip', 0, NULL),
  (102, 'deny-102', 102, 102, '2020-01-01 00:00:00', 1,
   0, 0, 0, 0, 1000000, 100000,
   '2020-01-01 00:00:00', '2099-12-31 23:59:59', '2020-01-01 00:00:00', '2099-12-31 23:59:59',
   '', '', 'vip#deny-vip', 0, NULL),
  (103, 'hidden-103', 103, 103, '2020-01-01 00:00:00', 1,
   0, 0, 0, 0, 1000000, 100000,
   '2020-01-01 00:00:00', '2099-12-31 23:59:59', '2020-01-01 00:00:00', '2099-12-31 23:59:59',
   '', '', 'vip|hidden-vip', 0, NULL),
  (104, 'other-104', 104, 104, '2020-01-01 00:00:00', 1,
   0, 0, 0, 0, 1000000, 100000,
   '2020-01-01 00:00:00', '2099-12-31 23:59:59', '2020-01-01 00:00:00', '2099-12-31 23:59:59',
   '', '', 'other', 0, NULL),
  -- 105：Allowed 命中（vip）且注册人数达到上限 → /zones 展示 FULL / selectable=false。
  (105, 'full-105', 105, 105, '2020-01-01 00:00:00', 1,
   1, 5, 0, 0, 5, 100000,
   '2020-01-01 00:00:00', '2099-12-31 23:59:59', '2020-01-01 00:00:00', '2099-12-31 23:59:59',
   '', '', 'vip', 0, NULL)
ON DUPLICATE KEY UPDATE
  `ZoneUnitId` = VALUES(`ZoneUnitId`),
  `IsUsing` = VALUES(`IsUsing`),
  `EnableLimitRegister` = VALUES(`EnableLimitRegister`),
  `MaxRegisterCount` = VALUES(`MaxRegisterCount`),
  `DisplayStartDateTime` = VALUES(`DisplayStartDateTime`),
  `DisplayEndDateTime` = VALUES(`DisplayEndDateTime`),
  `RunStartDateTime` = VALUES(`RunStartDateTime`),
  `RunEndDateTime` = VALUES(`RunEndDateTime`),
  `Tags` = VALUES(`Tags`),
  `UserDbAlias` = VALUES(`UserDbAlias`);

DELETE FROM `zonemergerecord` WHERE `TaskIdentifier` LIKE 'login-e2e-%';
DELETE FROM `zone_register_reservation`;

INSERT INTO `zone_register_counter` (`ZoneUnitId`, `RegisterCount`, `UpdatedAtMs`) VALUES
  (101, 0, 0),
  (102, 0, 0),
  (103, 0, 0),
  (104, 0, 0),
  (105, 5, 0)
ON DUPLICATE KEY UPDATE
  `RegisterCount` = VALUES(`RegisterCount`),
  `UpdatedAtMs` = VALUES(`UpdatedAtMs`);

INSERT INTO `commonconfig` (`Name`, `Value`) VALUES
  ('defaultEnv', '1'),
  ('defaultPackageVersion', '2.0')
ON DUPLICATE KEY UPDATE `Value` = VALUES(`Value`);

INSERT INTO `packagestateconfig`
  (`EnvId`, `PackageId`, `Version`, `AllowedZoneTags`, `HiddenZoneTags`, `DenyZoneTags`,
   `AllowedNoticeTags`, `HiddenNoticeTags`, `DenyNoticeTags`, `IsUsing`)
VALUES
  -- 主用例：版本 2.0，Allowed/Deny/Hidden 三类规则均已配置。
  (1, '1001', '2.0', 'vip', 'hidden-vip', 'deny-vip', '', '', '', 1),
  -- 版本陷阱：若网关退回默认 1.0，会命中本行并拒绝全部区服（用于证明版本取自 DB）。
  (1, '1001', '1.0', '', '', 'vip,other', '', '', '', 1),
  -- IsUsing=0：PackageStateConfigCache 不收录，网关应按未找到处理（fail-open + 告警审计）。
  (1, '1002', '2.0', 'vip', 'hidden-vip', 'deny-vip', '', '', '', 0),
  -- 环境 2：规则为空 = 全部区服允许（但仍走过滤分支），用于验证按环境维度命中不同行。
  (2, '1001', '2.0', '', '', '', '', '', '', 1)
ON DUPLICATE KEY UPDATE
  `AllowedZoneTags` = VALUES(`AllowedZoneTags`),
  `HiddenZoneTags` = VALUES(`HiddenZoneTags`),
  `DenyZoneTags` = VALUES(`DenyZoneTags`),
  `AllowedNoticeTags` = VALUES(`AllowedNoticeTags`),
  `HiddenNoticeTags` = VALUES(`HiddenNoticeTags`),
  `DenyNoticeTags` = VALUES(`DenyNoticeTags`),
  `IsUsing` = VALUES(`IsUsing`);

-- ---------------------------------------------------------------------
-- M2 终态动态路由快照：登录网关只读 game_unit_lease + control_plane_unit_route 的合并结果，
-- 不再读静态 ZoneUnit.NodeId / nodeconfig.PeerHostPort。TTL 180s = 刷新周期 60s 的 3 倍。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `game_unit_lease` (
  `ZoneUnitId`      INT             NOT NULL,
  `OwnerNodeId`     INT             NOT NULL,
  `OwnerEpoch`      BIGINT UNSIGNED NOT NULL DEFAULT 1,
  `State`           VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE',
  `LeaseExpireAtMs` BIGINT          NOT NULL DEFAULT 0,
  `UpdatedAtMs`     BIGINT          NOT NULL DEFAULT 0,
  PRIMARY KEY (`ZoneUnitId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS `control_plane_unit_route` (
  `ZoneUnitId`       INT             NOT NULL,
  `ReleaseGroup`     VARCHAR(64)     NOT NULL,
  `PeerHostPort`     VARCHAR(64)     NOT NULL,
  `MinClientAsset`   VARCHAR(128)    NOT NULL,
  `MinClientVersion` VARCHAR(64)     NOT NULL DEFAULT '',
  `Held`             TINYINT(1)      NOT NULL DEFAULT 0,
  `RouteVersion`     BIGINT UNSIGNED NOT NULL DEFAULT 1,
  `TtlMs`            BIGINT          NOT NULL DEFAULT 180000,
  `UpdatedAtMs`      BIGINT          NOT NULL DEFAULT 0,
  PRIMARY KEY (`ZoneUnitId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

INSERT INTO `game_unit_lease`
  (`ZoneUnitId`, `OwnerNodeId`, `OwnerEpoch`, `State`, `LeaseExpireAtMs`, `UpdatedAtMs`)
VALUES
  (101, 1, 1, 'ACTIVE', 0, 0),
  (102, 1, 1, 'ACTIVE', 0, 0),
  (103, 1, 1, 'ACTIVE', 0, 0),
  (104, 1, 1, 'ACTIVE', 0, 0),
  (105, 1, 1, 'ACTIVE', 0, 0)
ON DUPLICATE KEY UPDATE
  `OwnerNodeId` = VALUES(`OwnerNodeId`),
  `OwnerEpoch` = VALUES(`OwnerEpoch`),
  `State` = VALUES(`State`),
  `LeaseExpireAtMs` = VALUES(`LeaseExpireAtMs`),
  `UpdatedAtMs` = VALUES(`UpdatedAtMs`);

INSERT INTO `control_plane_unit_route`
  (`ZoneUnitId`, `ReleaseGroup`, `PeerHostPort`, `MinClientAsset`, `MinClientVersion`, `Held`,
   `RouteVersion`, `TtlMs`, `UpdatedAtMs`)
VALUES
  (101, 'default', '127.0.0.1:61245', 'b-shell-0', '', 0, 1, 180000, 0),
  (102, 'default', '127.0.0.1:61245', 'b-shell-0', '', 0, 1, 180000, 0),
  (103, 'default', '127.0.0.1:61245', 'b-shell-0', '', 0, 1, 180000, 0),
  (104, 'default', '127.0.0.1:61245', 'b-shell-0', '', 0, 1, 180000, 0),
  (105, 'default', '127.0.0.1:61245', 'b-shell-0', '', 0, 1, 180000, 0)
ON DUPLICATE KEY UPDATE
  `ReleaseGroup` = VALUES(`ReleaseGroup`),
  `PeerHostPort` = VALUES(`PeerHostPort`),
  `MinClientAsset` = VALUES(`MinClientAsset`),
  `MinClientVersion` = VALUES(`MinClientVersion`),
  `Held` = VALUES(`Held`),
  `RouteVersion` = VALUES(`RouteVersion`),
  `TtlMs` = VALUES(`TtlMs`),
  `UpdatedAtMs` = VALUES(`UpdatedAtMs`);