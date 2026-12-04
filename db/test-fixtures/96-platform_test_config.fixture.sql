-- =====================================================================
-- **仅用于本地 / CI 的真实库用例**：配置缓存（`misc.config`）的夹具结构
--
-- 被测代码：`JdbcConfigRowSource`（唯一碰 JDBC 的类）+
--           `CommonConfigCache` / `PackageStateConfigCache` 的 reload 与查询。
-- 用例：`com.zyd.game.misc.config.JdbcConfigRowSourceTest`
--
-- 这不是「外部工程结构的镜像」，也**不要**在生产执行。它只建出配置缓存实际读的
-- 两列 / 十列，用来验证「库里的行 → 缓存里的键值」这条映射（含 `IsUsing` 的 tinyint 语义）。
--
-- 权威结构在外部工程的迁移链里：`server/db/20200217_182115/resource_struct.sql`
-- （`CommonConfig` 与 `packagestateconfig` 两张表），差异必须知道：
--   * 真实 `PackageStateConfig` 的 `PackageId` 后来被 `ALTER` 成 `varchar(50)`
--     （`server/db/20211019_150724/pjc5_resource.sql`），本夹具直接采用改后形态；
--   * 真实表名在 Linux 上区分大小写，代码里的 SQL 写的是 `PackageStateConfig` /
--     `CommonConfig` —— 夹具与代码保持同一大小写，否则「本地全绿、线上表不存在」。
--
-- 库名固定为 `platform_test_config`：用例只在自己建的库里增删行，
-- **不会**碰 `resource` 库（那台库在部署环境里是真数据，一行 DELETE 就能让全部配置消失）。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

CREATE DATABASE IF NOT EXISTS `platform_test_config`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- 库由用例自己建（见 platform_test_* 的 CREATE DATABASE）；本文件只建表，不切库。

CREATE TABLE IF NOT EXISTS `CommonConfig` (
  `Name` varchar(100) NOT NULL,
  `Value` varchar(100) DEFAULT NULL,
  PRIMARY KEY (`Name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `PackageStateConfig` (
  `EnvId` int(11) NOT NULL,
  `PackageId` varchar(50) NOT NULL DEFAULT '',
  `Version` varchar(50) NOT NULL,
  `AllowedZoneTags` varchar(200) NOT NULL DEFAULT '',
  `HiddenZoneTags` varchar(100) NOT NULL DEFAULT '',
  `DenyZoneTags` varchar(100) NOT NULL DEFAULT '',
  `AllowedNoticeTags` varchar(200) NOT NULL DEFAULT '',
  `HiddenNoticeTags` varchar(100) NOT NULL DEFAULT '',
  `DenyNoticeTags` varchar(100) NOT NULL DEFAULT '',
  `IsUsing` tinyint(4) NOT NULL,
  PRIMARY KEY (`EnvId`,`PackageId`,`Version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
