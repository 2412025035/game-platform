-- =====================================================================
-- 本地资源库的「本地化覆盖」（**只在本地开发/联调时用，不是交付物**）
--
-- 前一步由 dev/LocalResourceDbInitializer 做完了两件事：
--   1. 建出 `resource` 库，并按 `server/db/**` 的迁移链建表 + 灌入原工程的基线数据
--      （`20200217_182115/resource_struct.sql` + `resource_data.sql` + 全部 `pjc5_resource.sql`）；
--   2. 把 `PhysicalDbSource` 的账号密码填成本机账号（来自仓库外的 properties，**不写在这里**）。
--
-- 本文件只做「把外部工程的配置指向本机」这一件事，因此**全部是 UPDATE / INSERT ... ON DUPLICATE KEY UPDATE**，
-- 可以重复执行（这是 `db/README.md`「只写 DDL」那条约定的例外：本文件不是建表脚本，
-- 而是本地覆盖层；放在这里是为了让「本地怎么起来」只有一处出处）。
--
-- 为什么需要它：基线数据指向的是外部环境的物理库与 Redis，库名也带着外部工程的前缀。
-- 本地要能独立跑，就必须把「物理库 / 逻辑库 / Redis /
-- 连接池实现」四项都换成本机。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1) 连接池类名 / 池名（**2026-11-19 起不参与建池**）
--    建池固定走 `DbManager` + `jdbc-pool`（HikariCP），`connPoolClassName` 这一列没有读者了。
--    这里仍然写一次，是因为本地库是从基线数据灌出来的：留着外部类名会让人以为
--    「还要去改它才生效」。写成自有名字只是为了读起来一致 —— 改不改都不影响行为。
-- ---------------------------------------------------------------------
UPDATE `resourceconf` SET `ConfValue` = 'com.zyd.game.gameserver.db.runtime.DbManager'
 WHERE `ConfType` = 'connPool' AND `ConfKey` = 'connPoolClassName';

UPDATE `resourceconf` SET `ConfValue` = 'own'
 WHERE `ConfType` = 'connPool' AND `ConfKey` = 'poolName';

-- ---------------------------------------------------------------------
-- 2) 驱动列留空 + URL 带 permitMysqlScheme
--    驱动列留空 = 完全交给 JDBC 4 自动发现（本地 classpath 上是 MariaDB Connector/J）。
--    2026-11-19 起即使留空以外的值写错也不会失败：`HikariPools.applyDriverIfUsable`
--    在加载不到时不指定驱动、只记 WARN。留空仍然是最干净的状态。
--    URL 必须带 permitMysqlScheme=true，否则 MariaDB 3.x 拒收 jdbc:mysql: 前缀，
--    HikariPools#checkUrlServable 会当场失败。
-- ---------------------------------------------------------------------
UPDATE `resourceconf` SET `ConfValue` = ''
 WHERE `ConfType` = 'db' AND `ConfKey` = 'driver';

UPDATE `resourceconf` SET `ConfValue` = CONCAT(`ConfValue`, '&permitMysqlScheme=true')
 WHERE `ConfType` = 'db' AND `ConfKey` = 'url' AND `ConfValue` NOT LIKE '%permitMysqlScheme%';

-- ---------------------------------------------------------------------
-- 3) 关掉 JDBC 监控（P6Spy）
--    基线数据里 mainserver 是 true。打开后外部 MasterSlaveConnPool 会把驱动换成
--    `com.p6spy.engine.spy.P6SpyDriver`、URL 换成 `jdbc:p6spy:...`，而 P6Spy 需要自己的
--    spy.properties 才工作 —— 本地联调不需要它，关掉以减少一个变量。
--
--    **p6spy 是开发期的 SQL 排查工具**（打印真正执行的 SQL 与耗时），不是运行期能力：
--    共享 / 生产配置里这一项应保持 `false`；只有本机排查时才临时把 jar 加进 classpath
--    （`jdbcmonitor` / `p6spy` 都没有 licenses 声明，不能进发行包）。
--    判据（2026-11-19 起）：自有实现在启动期会硬失败并指名库组/库（`DbMonitorPreflight`），
--    所以这行如果还是 true，本地起服务会直接起不来 —— 那是期望的响亮失败，不是回归。
-- ---------------------------------------------------------------------
UPDATE `resourceconf` SET `ConfValue` = 'false'
 WHERE `ConfType` = 'db' AND `ConfKey` = 'enableJdbcMonitor';

-- ---------------------------------------------------------------------
-- 4) 物理库指向本机（账号密码由初始化工具从仓库外的 properties 填入，见第 7 步说明）
-- ---------------------------------------------------------------------
UPDATE `physicaldbsource` SET `IP` = '127.0.0.1', `Port` = 3306 WHERE `Name` = 'rds001';

-- ---------------------------------------------------------------------
-- 5) 逻辑库名换成 `schema/90-external-schema-mirror.sql` 建出来的本地库名
--    基线里是带前缀的库名（迁移脚本里的原始写法）。本地镜像已去掉前缀，这里一一对应。
--    `RealName` 是**物理库名**，`GroupName` 是库组名（代码里按库组取连接，不要改）。
-- ---------------------------------------------------------------------
UPDATE `logicdbsource` SET `RealName` = 'account'  WHERE `AliasName` = 'account_0_0';
UPDATE `logicdbsource` SET `RealName` = 'config'   WHERE `AliasName` = 'config';
UPDATE `logicdbsource` SET `RealName` = 'resource' WHERE `AliasName` = 'resource';
UPDATE `logicdbsource` SET `RealName` = 'userlog'  WHERE `AliasName` = 'userlog_0_0';
UPDATE `logicdbsource` SET `RealName` = 'user'     WHERE `AliasName` = 'user_0_0';
UPDATE `logicdbsource` SET `RealName` = 'zonelog'  WHERE `AliasName` = 'zonelog_0';
UPDATE `logicdbsource` SET `RealName` = 'zone'     WHERE `AliasName` = 'zone_0';
UPDATE `logicdbsource` SET `RealName` = 'warzone'  WHERE `AliasName` = 'warzone';
UPDATE `logicdbsource` SET `RealName` = 'channel'  WHERE `AliasName` = 'channel';
UPDATE `logicdbsource` SET `RealName` = 'battle'   WHERE `AliasName` = 'battle';
UPDATE `logicdbsource` SET `RealName` = 'gm'       WHERE `AliasName` = 'gm';
UPDATE `logicdbsource` SET `RealName` = 'gmlog'    WHERE `AliasName` = 'gmlog';
UPDATE `logicdbsource` SET `RealName` = 'stat'     WHERE `AliasName` = 'stat';
UPDATE `logicdbsource` SET `RealName` = 'sdk_0'    WHERE `AliasName` = 'sdk_0';

-- 这些库在 `90-external-schema-mirror.sql` 里没有（那份只覆盖 platform 代码读写的 19 张表），
-- 但基线配置把它们的库组放进了 availableDbGroups。空库即可：真的被查询时会以
-- 「表不存在」响亮失败，而不是静默拿到错的数据。
CREATE DATABASE IF NOT EXISTS `gm`     DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `gmlog`  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `battle` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `stat`   DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `sdk_0`  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;

-- ---------------------------------------------------------------------
-- 6) Redis 指向本机
--    基线指向外部环境的六个实例。本机只起一个（`C:\Users\dell\tools\redis`，
--    127.0.0.1:6379），六个别名都指向它 —— 别名是「按用途分库」的约定，本地不需要真分片。
--    `Urls` 支持 `主,从` 形式；这里只给一个，即单实例。
-- ---------------------------------------------------------------------
UPDATE `redissource` SET `Urls` = '127.0.0.1:6379';

-- ---------------------------------------------------------------------
-- 7) 本地区服与合服单元
--    基线数据里没有 ZoneConfig / ZoneResource（那是运营数据，靠 GM 后台写）。
--    本地给一个最小可用集合：单元 18 只含区服 18。
--    `RedisNodeNames` 的每项前缀即「用途」（session / counter / …），必须与 redissource 的别名一致。
--
--    **2026-12-02 起归属不再看 `ZoneConfig.HostPort4MainServer`**：改由
--    `ZoneResource.NodeId` 决定（`schema/16-platform-zone-node.sql` 加列），地址在
--    `nodeconfig` 表（`NodeDirectory`）。所以下面两列在这里被删掉 —— 留着它们只会让人
--    以为「改这一列能让区服挂到本机」，而代码根本不读。
--
--    为什么删列写在本文件而不是 `16-`：本文件（覆盖层）总是**第一个**执行，而两列是
--    `NOT NULL` 无默认值 —— 若先由 `16-` 删列、再回来执行本文件的 INSERT，就会因为
--    「列不存在」失败。放在这里，先删列再插数据，顺序上永远自洽；外部工程移除后这两列
--    本来就不存在，删除语句退化为 no-op（幂等，不依赖 SUPER / CREATE ROUTINE）。
-- ---------------------------------------------------------------------
SET @has_hp_main := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'zoneconfig' AND COLUMN_NAME = 'HostPort4MainServer');
SET @ddl := IF(@has_hp_main > 0, 'ALTER TABLE `zoneconfig` DROP COLUMN `HostPort4MainServer`', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_hp_app := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'zoneconfig' AND COLUMN_NAME = 'HostPort4MainApp');
SET @ddl := IF(@has_hp_app > 0, 'ALTER TABLE `zoneconfig` DROP COLUMN `HostPort4MainApp`', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

INSERT INTO `zoneresource`
  (`ZoneResourceId`, `ZoneDbName`, `UserDbRegexNames`, `UserIdRanges`, `RedisNodeNames`, `Description`)
VALUES
  (18, 'zone', 'user', '0-123456789101112', 'session,counter,cache,rank,map,battle', '本地开发用合服单元')
ON DUPLICATE KEY UPDATE
  `ZoneDbName` = VALUES(`ZoneDbName`),
  `UserDbRegexNames` = VALUES(`UserDbRegexNames`),
  `UserIdRanges` = VALUES(`UserIdRanges`),
  `RedisNodeNames` = VALUES(`RedisNodeNames`),
  `Description` = VALUES(`Description`);

-- `ZoneConfig` 的 NOT NULL 列很多，且时间列不能用默认值糊过去（`DisplayStart/End`、
-- `RunStart/End` 参与「区服是否可进」的判定）。这里给一个「已开服、长期有效」的配置。
--
-- `CurRechargeUserCount` / `CurAllRechargeUserCount` 是后续 `ALTER` 加的列（无默认值），
-- 必须显式给值，否则报 `Field 'CurRechargeUserCount' doesn't have a default value`。
INSERT INTO `zoneconfig`
  (`ZoneId`, `Name`, `ZoneDisplayId`, `ZoneResourceId`, `OpenDateTime`, `IsUsing`,
   `EnableLimitRegister`, `CurRegisterCount`, `CurRechargeUserCount`, `CurAllRechargeUserCount`,
   `MaxRegisterCount`, `MaxOnlineCount`,
   `DisplayStartDateTime`, `DisplayEndDateTime`, `RunStartDateTime`, `RunEndDateTime`,
   `StateExpression`, `MarkExpression`, `Tags`, `BatchId`)
VALUES
  (18, 'local-18', 18, 18, '2020-01-01 00:00:00', 1,
   0, 0, 0, 0, 1000000, 100000,
   '2020-01-01 00:00:00', '2099-12-31 23:59:59', '2020-01-01 00:00:00', '2099-12-31 23:59:59',
   '', '', '', 0)
ON DUPLICATE KEY UPDATE
  `ZoneResourceId` = VALUES(`ZoneResourceId`),
  `IsUsing` = VALUES(`IsUsing`),
  `DisplayStartDateTime` = VALUES(`DisplayStartDateTime`),
  `DisplayEndDateTime` = VALUES(`DisplayEndDateTime`),
  `RunStartDateTime` = VALUES(`RunStartDateTime`),
  `RunEndDateTime` = VALUES(`RunEndDateTime`);

-- ---------------------------------------------------------------------
-- 8) 用户 ID 生成器
--    `IdGeneratorW` 是「按区服分段」的加权生成器，名字约定 `user4zone<N>`。
--    基线只有 `user4zone1`；本地区服是 18，补一个。
--    段区间要与 `dbGroup/user/availableIdRanges`（0-123456789101112）不冲突。
-- ---------------------------------------------------------------------
INSERT INTO `idgeneratorw` (`Name`, `InitId`, `MaxId`, `Step`, `Weight`, `NextId`, `Description`)
VALUES ('user4zone18', 180001, 189999, 10, 100, 180011, 'UserId生成器，user段，用于18服')
ON DUPLICATE KEY UPDATE
  `Step` = VALUES(`Step`),
  `Weight` = VALUES(`Weight`),
  `Description` = VALUES(`Description`);

-- ---------------------------------------------------------------------
-- 9) 账号 ID 生成器
--    基线 `AccountIdGenerator` 的 NextId 是 21；本地从 1000 起，避免与既有账号撞。
-- ---------------------------------------------------------------------
INSERT INTO `idgenerator` (`Name`, `InitId`, `MaxId`, `Step`, `NextId`, `Description`)
VALUES ('AccountIdGenerator', 1000, 10000000, 10, 1000, 'AccountId生成器（本地）')
ON DUPLICATE KEY UPDATE `Description` = VALUES(`Description`);

-- ---------------------------------------------------------------------
-- 10) 环境名
--     `CommonConfig.envName` 参与若干「dev / 生产」分支（例如是否放宽校验）。
-- ---------------------------------------------------------------------
INSERT INTO `commonconfig` (`Name`, `Value`) VALUES ('envName', 'dev')
ON DUPLICATE KEY UPDATE `Value` = VALUES(`Value`);

-- ---------------------------------------------------------------------
-- 11) 登录链路必需的业务配置
--     `CommonConfigCache` 对「没有默认值」的键是**严格**的：读不到就抛
--     `<CommonConfigCache> 配置里没有键「X」`，登录直接回 `resultConst=2003`。
--     完整环境里该表有几十行，这里只补 `CommonConfigKeys` 里被代码真正读取的 15 个键，
--     值取「不启用任何可选功能」的中性值 —— 本地联调要的是能登录，不是模拟运营策略。
--     键名必须逐字节一致（大小写混用是线上既有事实，不要「顺手统一」）。
-- ---------------------------------------------------------------------
INSERT INTO `commonconfig` (`Name`, `Value`) VALUES
  ('enableMemoryDb', 'false'),
  ('mainServerEventMonitorSampleInternal', '-1'),
  ('needPreventAddictionPackageIds', ''),
  ('IdCardValidatorURL', ''),
  ('IdCardValidatorAppCode', ''),
  ('UseIdCardValidator', 'false'),
  ('gameId', '1'),
  ('defaultEnv', '1'),
  ('defaultPackageVersion', '1.0'),
  ('EnableAddictionManager', 'false'),
  ('wechatClientVersion', ''),
  ('disableLoginZone', ''),
  ('enableLimitLogin', 'false'),
  ('accountIdWhiteList', ''),
  ('ipWhiteList', '')
ON DUPLICATE KEY UPDATE `Value` = VALUES(`Value`);
