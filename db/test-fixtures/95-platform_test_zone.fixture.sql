-- =====================================================================
-- **仅用于本地/CI 的真实库用例**：`JdbcZoneDirectorySourceTest` 的夹具结构
--
-- 这不是「外部工程结构的镜像」，也**不要**在生产执行。它只建出
-- `JdbcZoneDirectorySource` 实际读取的那几个列，用来验证「资源库 → ZoneDirectorySnapshot」
-- 这条映射（含三态状态映射与内容哈希版本）。
--
-- 权威结构在外部工程的迁移链里：`server/db/20200217_182115/resource_struct.sql`。
-- 差异必须知道：
--   * 真实 `ZoneConfig` 还有 `ZoneDisplayId` / `EnableLimitRegister` / `CurRegisterCount` /
--     `MaxRegisterCount` / `MaxOnlineCount` / `DisplayStartDateTime` / `DisplayEndDateTime` /
--     `StateExpression` / `MarkExpression` / `Tags` / `BatchId`，以及**动态列** `HostPort4<用途>`
--     （按用途一列，列名不固定 —— 这是它没法被忠实镜像的原因）；
--   * 真实 `ZoneResource` 还有 `UserDbRegexNames` / `UserIdRanges` / `RedisNodeNames`。
-- 本夹具只保留 `JdbcZoneDirectorySource` 的 SELECT 列表里的列；少列不会让被测代码「多读到东西」，
-- 而多写出来的列会让读者误以为这就是真实结构。
--
-- 库名固定为 `platform_test_zone`：用例只在自己建的库里增删行，
-- **不会**碰 `resource` 库（那台库在部署环境里是真数据）。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

CREATE DATABASE IF NOT EXISTS `platform_test_zone`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- 库由用例自己建（见 platform_test_* 的 CREATE DATABASE）；本文件只建表，不切库。

CREATE TABLE IF NOT EXISTS `ZoneConfig` (
  `ZoneId`           INT          NOT NULL COMMENT '区服 id（主键）',
  `Name`             VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '区服名（不参与目录版本：改名不该让战区重发）',
  `ZoneResourceId`   INT          NOT NULL DEFAULT 0 COMMENT '合服单元 id（同单元的服共享资源）',
  `OpenDateTime`     DATETIME     NULL COMMENT '开服时间（算「开服满几天」的基准）',
  `IsUsing`          TINYINT      NOT NULL DEFAULT 1 COMMENT '0 = 停用（映射成 CLOSED）',
  `RunStartDateTime` DATETIME     NULL COMMENT '运行起点；在未来 = 还没开服（映射成 CLOSED）',
  `RunEndDateTime`   DATETIME     NULL COMMENT '运行终点；已过 = 已关服（映射成 CLOSED）',
  PRIMARY KEY (`ZoneId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='夹具：资源库 ZoneConfig 的读取子集';

CREATE TABLE IF NOT EXISTS `ZoneResource` (
  `ZoneResourceId` INT         NOT NULL COMMENT '合服单元 id',
  `ZoneDbName`     VARCHAR(64) NULL COMMENT '该单元的区服库名；当作隔离域（不同库 = 不同隔离域）',
  PRIMARY KEY (`ZoneResourceId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='夹具：资源库 ZoneResource 的读取子集';
