-- =====================================================================
-- 05-resource.schema.sql —— 资源库（`resource`）的最终结构
--
-- 背景（2026-12-02，Stage 5 A5）：此前 `resource` 库靠外部工程的迁移链
-- （`server/db/**`：`resource_struct.sql` + 30 多个增量脚本）建出来，再由
-- `16-` / `17-` / `92-` 打补丁。那套链子有三个问题：
--   1. 结构 = 「初始 CREATE + 一串 ALTER」，没人把两半合起来读；
--   2. 增量脚本里有外部环境的库名与数据，`game-platform` 独立出去后不该依赖它；
--   3. 每次改列都要在 `92-` 里「先删列再插数据」，顺序一错就建不起来。
-- 现在这里给出**一份最终 CREATE**：`game-platform` 只读写的 16 张表，结构就是当前形态。
--
-- 与外部链的**有意差异**（都是 Stage 5 已落地的决定）：
--   * `zoneconfig`：**没有** `HostPort4<用途>`（归属改由 `ZoneUnit.NodeId` 决定，A1）；
--     新增 `UserDbAlias`（玩家库别名覆写，A2）；
--   * `zoneunit`：**没有** `UserDbRegexNames` / `UserIdRanges`（旧区间分片已删除，A2）；
--     新增 `NodeId`（归属列，A1）；
--   * `zonemergerecord`：去掉外部链里没人读的 `FixOpenDate`；补上 `EnableActivity`
--     （代码会读它，缺列时按 true 兜底 —— 显式给列比依赖兜底更清楚）；
--   * `zonestate` / `zoneplatformstate`：引擎从 `MEMORY` 改为 `InnoDB`。
--     `MEMORY` 的唯一效果是「重启即清空」，而这两张表的内容都是心跳/在线数，
--     读取时按 `LatestHit > NOW()-15s` / `RecordDateTime` 过滤，陈旧行不会被误用；
--     换成 InnoDB 之后可以像别的表一样观察与备份，代价可以忽略。
--
-- 字符集：utf8mb4（与外部链一致）。校对规则用 `utf8mb4_general_ci`：
--   资源库里的字符串是库名 / 账号 / 键名，不存在「大小写不同算不同内容」的语义。
--
-- 幂等：全部 `CREATE TABLE IF NOT EXISTS`，可以重复执行。
-- =====================================================================

-- 库由 00-server.create-databases.sql 建；本文件只建表，不切库
-- （目标库由执行器按文件名里的 target 决定，见 db/README.md）。

-- ---------------------------------------------------------------------
-- 1) 连接配置：资源库 / 库组 / 物理库 / 逻辑库
-- ---------------------------------------------------------------------

-- 资源库配置（`ScopedConf` 读它）：ConfType / ConfScopes / AppScopes / ConfKey / ConfValue
CREATE TABLE IF NOT EXISTS `resourceconf` (
  `ConfType`    VARCHAR(20)  NOT NULL,
  `ConfScopes`  VARCHAR(50)  NOT NULL,
  `AppScopes`   VARCHAR(20)  NOT NULL,
  `ConfKey`     VARCHAR(250) NOT NULL,
  `ConfValue`   VARCHAR(1000) NOT NULL,
  `Description` VARCHAR(100) NOT NULL DEFAULT '',
  PRIMARY KEY (`ConfType`, `ConfScopes`, `AppScopes`, `ConfKey`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='连接池 / 库组 / JDBC 配置（按作用域与 AppScopes 分层）';

-- 物理库：一台 MySQL 实例 + 三档账号（`user/password`，可加密）
CREATE TABLE IF NOT EXISTS `physicaldbsource` (
  `Name`         VARCHAR(50)  NOT NULL,
  `IP`           VARCHAR(500) NOT NULL,
  `Port`         SMALLINT     NOT NULL,
  `AccountLevel1` VARCHAR(100) NOT NULL,
  `AccountLevel2` VARCHAR(100) NOT NULL,
  `AccountLevel3` VARCHAR(100) NOT NULL,
  PRIMARY KEY (`Name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='物理库（实例地址 + 三档账号）';

-- 逻辑库：代码里用的别名 → 物理库名 + 所属库组 + 落在哪些物理库上
CREATE TABLE IF NOT EXISTS `logicdbsource` (
  `AliasName`   VARCHAR(50)  NOT NULL,
  `RealName`    VARCHAR(50)  NOT NULL,
  `GroupName`   VARCHAR(50)  NOT NULL,
  `PhysicalDbs` VARCHAR(500) NOT NULL,
  PRIMARY KEY (`AliasName`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='逻辑库（别名 → 物理库名 / 库组 / 物理库列表）';

-- ---------------------------------------------------------------------
-- 2) Redis：节点地址 + 连接池参数
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `redissource` (
  `AliasName` VARCHAR(50)  NOT NULL,
  `Urls`      VARCHAR(200) NOT NULL COMMENT '单实例 host:port 或 host:port/db（可选逻辑库编号，默认 0；当前实现不支持多地址）',
  `IsUsing`   TINYINT(3)   NOT NULL,
  PRIMARY KEY (`AliasName`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='Redis 节点（按用途命名：session / counter / cache / rank / map / battle）';

CREATE TABLE IF NOT EXISTS `redisresourceconf` (
  `ConfType`    VARCHAR(20)   NOT NULL,
  `ConfScopes`  VARCHAR(50)   NOT NULL,
  `AppScopes`   VARCHAR(20)   NOT NULL,
  `ConfKey`     VARCHAR(250)  NOT NULL,
  `ConfValue`   VARCHAR(1000) DEFAULT NULL,
  `Description` VARCHAR(100)  NOT NULL DEFAULT '',
  PRIMARY KEY (`ConfType`, `ConfScopes`, `AppScopes`, `ConfKey`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='Redis 配置（可用节点类型 + 连接池参数）';

-- ---------------------------------------------------------------------
-- 3) 游戏服配置缓存（只读）
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `commonconfig` (
  `Name`  VARCHAR(100) NOT NULL,
  `Value` VARCHAR(100) DEFAULT NULL,
  PRIMARY KEY (`Name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='公共配置（键值）';

CREATE TABLE IF NOT EXISTS `packagestateconfig` (
  `EnvId`            INT          NOT NULL,
  `PackageId`        VARCHAR(50)  NOT NULL DEFAULT '',
  `Version`          VARCHAR(50)  NOT NULL,
  `AllowedZoneTags`  VARCHAR(200) NOT NULL DEFAULT '',
  `HiddenZoneTags`   VARCHAR(100) NOT NULL DEFAULT '',
  `DenyZoneTags`     VARCHAR(100) NOT NULL DEFAULT '',
  `AllowedNoticeTags` VARCHAR(200) NOT NULL DEFAULT '',
  `HiddenNoticeTags` VARCHAR(100) NOT NULL DEFAULT '',
  `DenyNoticeTags`   VARCHAR(100) NOT NULL DEFAULT '',
  `IsUsing`          TINYINT(4)   NOT NULL,
  PRIMARY KEY (`EnvId`, `PackageId`, `Version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='包状态配置（环境 × 包 × 版本）';

-- ---------------------------------------------------------------------
-- 4) 发号器
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `idgenerator` (
  `Name`        VARCHAR(100)     NOT NULL,
  `InitId`      BIGINT UNSIGNED  NOT NULL,
  `MaxId`       BIGINT UNSIGNED  NOT NULL,
  `Step`        BIGINT UNSIGNED  NOT NULL,
  `NextId`      BIGINT UNSIGNED  NOT NULL,
  `Description` VARCHAR(100)     NOT NULL,
  PRIMARY KEY (`Name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='单段发号器';

CREATE TABLE IF NOT EXISTS `idgeneratorw` (
  `Name`        VARCHAR(100)    NOT NULL,
  `InitId`      BIGINT UNSIGNED NOT NULL,
  `MaxId`       BIGINT UNSIGNED NOT NULL,
  `Step`        BIGINT UNSIGNED NOT NULL,
  `Weight`      FLOAT UNSIGNED  NOT NULL,
  `NextId`      BIGINT UNSIGNED NOT NULL,
  `Description` VARCHAR(100)    NOT NULL,
  PRIMARY KEY (`Name`, `InitId`, `MaxId`),
  UNIQUE KEY `Index_NameInitId` (`Name`, `InitId`),
  UNIQUE KEY `Index_NameMaxId` (`Name`, `MaxId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='加权多段发号器';

-- ---------------------------------------------------------------------
-- 5) 区服 / 合服单元 / 节点目录 / 心跳
-- ---------------------------------------------------------------------

-- 区服定义。归属列不在这里：改由 `ZoneUnit.NodeId` 决定（一个单元一个节点）。
CREATE TABLE IF NOT EXISTS `zoneconfig` (
  `ZoneId`                 INT UNSIGNED NOT NULL,
  `Name`                   VARCHAR(20)  NOT NULL,
  `ZoneDisplayId`          INT UNSIGNED NOT NULL DEFAULT 0,
  `ZoneUnitId`             INT UNSIGNED NOT NULL,
  `OpenDateTime`           DATETIME     NOT NULL DEFAULT '2016-01-01 00:00:00',
  `IsUsing`                TINYINT(3) UNSIGNED NOT NULL,
  `EnableLimitRegister`    TINYINT(3) UNSIGNED NOT NULL DEFAULT 0,
  `CurRegisterCount`       INT UNSIGNED NOT NULL,
  `CurRechargeUserCount`   INT UNSIGNED NOT NULL,
  `CurAllRechargeUserCount` INT UNSIGNED NOT NULL DEFAULT 0,
  `MaxRegisterCount`       INT UNSIGNED NOT NULL,
  `MaxOnlineCount`         INT UNSIGNED NOT NULL,
  `DisplayStartDateTime`   DATETIME     NOT NULL,
  `DisplayEndDateTime`     DATETIME     NOT NULL,
  `RunStartDateTime`       DATETIME     NOT NULL,
  `RunEndDateTime`         DATETIME     NOT NULL,
  `StateExpression`        VARCHAR(1000) NOT NULL,
  `MarkExpression`         VARCHAR(1000) NOT NULL,
  `Tags`                   VARCHAR(100) NOT NULL DEFAULT '',
  `BatchId`                INT          NOT NULL,
  `UserDbAlias`            VARCHAR(64)  NULL DEFAULT NULL
    COMMENT '显式覆写的玩家库别名；NULL = 按 user_z<ZoneId> 推导',
  PRIMARY KEY (`ZoneId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='区服定义（一个区服一行；归属看所属单元的 NodeId）';

-- 合服单元。`NodeId` 是归属的唯一依据：一个单元只可能属于一个节点。
CREATE TABLE IF NOT EXISTS `zoneunit` (
  `ZoneUnitId`     INT UNSIGNED NOT NULL,
  `NodeId`         INT          NOT NULL DEFAULT 0 COMMENT '归属节点；0 = 未回填（永不属于任何节点）',
  `ZoneDbName`     VARCHAR(50)  NOT NULL,
  `RedisNodeNames` VARCHAR(500) NOT NULL,
  `Description`    VARCHAR(1000) NOT NULL,
  PRIMARY KEY (`ZoneUnitId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='合服单元（单单元永不拆进程）';

-- 合服记录（老区号 → 目标单元）。`EnableActivity` 决定活动是否沿用老区开服时间。
CREATE TABLE IF NOT EXISTS `zonemergerecord` (
  `TaskIdentifier` VARCHAR(50)  NOT NULL,
  `RecordDateTime` DATETIME     NOT NULL,
  `FromZoneRIds`   VARCHAR(5000) NOT NULL,
  `ToZoneRId`      INT UNSIGNED NOT NULL,
  `ToZoneIds`      VARCHAR(5000) NOT NULL,
  `FromZoneIds`    VARCHAR(5000) NOT NULL,
  `EnableActivity` TINYINT UNSIGNED NOT NULL DEFAULT 1,
  PRIMARY KEY (`TaskIdentifier`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='合服记录（按 RecordDateTime 升序应用）';

-- 节点目录：nodeId → 对外地址（客户端 TCP / 进程间互调分开）
CREATE TABLE IF NOT EXISTS `nodeconfig` (
  `NodeId`       INT          NOT NULL,
  `TcpHostPort`  VARCHAR(64)  NOT NULL,
  `PeerHostPort` VARCHAR(64)  NOT NULL,
  `Description`  VARCHAR(200) NULL DEFAULT NULL,
  PRIMARY KEY (`NodeId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='节点目录（客户端端口与互调端口必须分开）';

-- 区服心跳（主键含 ImageId：同一区服可以有多份镜像）
CREATE TABLE IF NOT EXISTS `zonestate` (
  `ZoneId`       INT UNSIGNED NOT NULL,
  `ImageId`      INT UNSIGNED NOT NULL,
  `Host`         VARCHAR(50)  NOT NULL,
  `Port`         SMALLINT UNSIGNED NOT NULL,
  `CurUserCount` INT UNSIGNED NOT NULL,
  `MaxUserCount` INT UNSIGNED NOT NULL,
  `LatestHit`    DATETIME     NOT NULL,
  PRIMARY KEY (`ZoneId`, `ImageId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='区服心跳（读取方按 LatestHit 过滤陈旧行）';

-- 每区服每渠道在线数（REPLACE 写入）
CREATE TABLE IF NOT EXISTS `zoneplatformstate` (
  `ZoneId`         INT UNSIGNED NOT NULL,
  `PlatformId`     INT UNSIGNED NOT NULL,
  `RecordDateTime` DATETIME     NOT NULL,
  `UserCount`      INT UNSIGNED NOT NULL,
  PRIMARY KEY (`ZoneId`, `PlatformId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='区服 × 渠道在线数（REPLACE 写入）';

-- ---------------------------------------------------------------------
-- 6) 玩家 id 的区内序号（每原始区号一行）
--
-- 玩家 id = originZoneId * 10_000_000 + seq（见 `ZoneUserIdCodec`）。序号必须在
-- 「插入玩家行之前」确定（它既是 user_z<zoneId> 路由的输入，也要写进跨服消息），
-- 所以不能用 AUTO_INCREMENT（那要求先插入再回读 id）。
--
-- **为什么在 resource 库，而不是单独一个 platform_zone 库**（2026-12-03 修订）：
-- 发号器在登录热路径上，多一个「必须配对的连接」就多一个能让登录直接失败的原因；
-- 而 resource 库在启动链最前面就已连上（`DbManager` 的 `resource` 别名），
-- 发号又是低频写（每 1000 个号一次 UPDATE）。原先分库的理由（生命周期不同）不足以
-- 抵消这条链路上的可用性代价。
--
-- 并发与崩溃语义（实现见 `id/ZoneUserSeqGenerator`）：每进程按 step（默认 1000）批发一段，
-- 用 `UPDATE ... WHERE zone_id = ? AND next_seq = ?` 抢占；影响 0 行说明被别人先抢到，
-- 重读重试。断电/崩溃只浪费当前未用完的那一段，绝不重复发号。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `zone_user_seq` (
  `zone_id`  INT UNSIGNED    NOT NULL COMMENT '原始区号（合服后不变）',
  `next_seq` BIGINT UNSIGNED NOT NULL COMMENT '下一个可发的区内序号；已批出去但没用完的段不再回写',
  PRIMARY KEY (`zone_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
  COMMENT='玩家 id 区内序号发号器（号段批发 + CAS）';
