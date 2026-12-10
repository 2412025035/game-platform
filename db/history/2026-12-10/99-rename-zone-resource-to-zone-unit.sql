-- 一次性迁移：资源库里的「合服单元」表与列改名（2026-12-10）。
--
-- 触发条件：库是 2026-12-10 之前用 schema/05、06 建的 —— 表叫 `zoneresource`（或 `ZoneResource`），
-- 列叫 `ZoneResourceId`。
-- 后果（不执行）：代码按新名 `zoneunit` / `ZoneUnitId` 读写，旧库报「表不存在」或「列不存在」；
-- 而重跑 schema/*.sql 只会 `CREATE TABLE IF NOT EXISTS zoneunit` 建出一张新的空表，
-- 旧表里的配置不会自己搬过去 —— 看起来「建库成功」，实际一个区服都加载不出来，
-- 报错点还会落在「区服引用的合服单元不存在」这种像是配置写错的位置上。
-- 判据：执行后 `SHOW COLUMNS FROM zoneunit` 第一列是 `ZoneUnitId`，且
-- `SELECT COUNT(*) FROM zoneunit` 与改名前的 `SELECT COUNT(*) FROM zoneresource` 相同。
--
-- 不参与建库（自动化流程不执行 history/）：新建库直接用 schema/05、06 的当前定义，
-- 那里已经是 `zoneunit` / `ZoneUnitId`。
--
-- 表名大小写：本仓库历史上小写（`zoneresource`，见 05）与驼峰（`ZoneResource`，见夹具）混用。
-- Linux 上 lower_case_table_names=0 时二者是两个不同的表，所以下面两种形态都处理。
-- 每一步都有 information_schema 守卫，可重复执行（第二次全部落到 DO 0）。

-- ---------------------------------------------------------------------
-- 1) 表名：zoneresource / ZoneResource → zoneunit
-- ---------------------------------------------------------------------

SET @db := DATABASE();

SET @old_lower := (SELECT COUNT(*) FROM information_schema.TABLES
                    WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'zoneresource');
SET @old_camel := (SELECT COUNT(*) FROM information_schema.TABLES
                    WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'ZoneResource');
SET @new_exists := (SELECT COUNT(*) FROM information_schema.TABLES
                     WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'zoneunit');

SET @ddl := IF(@old_lower > 0 AND @new_exists = 0,
               'RENAME TABLE `zoneresource` TO `zoneunit`', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @new_exists := (SELECT COUNT(*) FROM information_schema.TABLES
                     WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'zoneunit');
SET @ddl := IF(@old_camel > 0 AND @new_exists = 0,
               'RENAME TABLE `ZoneResource` TO `zoneunit`', 'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------------
-- 2) 列名：ZoneResourceId → ZoneUnitId
--
-- 逐表显式写出类型（`CHANGE COLUMN` 要求重述完整定义）：
--   zoneunit        INT UNSIGNED NOT NULL（主键）
--   zoneconfig      INT UNSIGNED NOT NULL
--   game_unit_lease INT NOT NULL
-- 三处的定义分别来自 schema/05 与 schema/06，改那两处时要同步这里。
-- ---------------------------------------------------------------------

SET @has := (SELECT COUNT(*) FROM information_schema.COLUMNS
              WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'zoneunit' AND COLUMN_NAME = 'ZoneResourceId');
SET @ddl := IF(@has > 0,
               'ALTER TABLE `zoneunit` CHANGE COLUMN `ZoneResourceId` `ZoneUnitId` INT UNSIGNED NOT NULL',
               'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @has := (SELECT COUNT(*) FROM information_schema.COLUMNS
              WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'zoneconfig' AND COLUMN_NAME = 'ZoneResourceId');
SET @ddl := IF(@has > 0,
               'ALTER TABLE `zoneconfig` CHANGE COLUMN `ZoneResourceId` `ZoneUnitId` INT UNSIGNED NOT NULL',
               'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @has := (SELECT COUNT(*) FROM information_schema.COLUMNS
              WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'game_unit_lease' AND COLUMN_NAME = 'ZoneResourceId');
SET @ddl := IF(@has > 0,
               'ALTER TABLE `game_unit_lease` CHANGE COLUMN `ZoneResourceId` `ZoneUnitId` INT NOT NULL',
               'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ---------------------------------------------------------------------
-- 3) 自检：两个 should_be_zero 都应为 0
-- ---------------------------------------------------------------------

SELECT 'leftover_table_zoneresource' AS check_name, COUNT(*) AS should_be_zero
  FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = @db AND TABLE_NAME IN ('zoneresource', 'ZoneResource')
UNION ALL
SELECT 'leftover_column_ZoneResourceId', COUNT(*)
  FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = @db AND COLUMN_NAME = 'ZoneResourceId';
