-- =====================================================================
-- gm_item_command 前后库存修订号观测字段（2026-12-22）
--
-- 在部署前先应用 db/schema/13-platform_gm.schema.sql 建立基础表，或先执行 2026-12-21 的
-- 10-gm-item-preview-confirm.sql 补预览字段；本脚本只对已有 gm_item_command 幂等补列，
-- 不改旧行（旧命令两列为 NULL，表示修订未知）。
--
-- 执行：
--   mysql -h127.0.0.1 -P3306 -uroot -p platform_gm < db/history/2026-12-22/10-gm-item-revision-observability.sql
-- 校验：
--   SHOW COLUMNS FROM gm_item_command;
-- =====================================================================

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_command'
      AND COLUMN_NAME = 'RevisionBefore') = 0,
  'ALTER TABLE `gm_item_command` ADD COLUMN `RevisionBefore` BIGINT NULL COMMENT ''预览时所有者缓存修订号（来自 previewContext）；旧命令为 NULL'' AFTER `ConfirmedAtMs`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_command'
      AND COLUMN_NAME = 'RevisionAfter') = 0,
  'ALTER TABLE `gm_item_command` ADD COLUMN `RevisionAfter` BIGINT NULL COMMENT ''发放成功后所有者缓存修订号（来自发放应答）；离线/拒绝/未定案为 NULL'' AFTER `RevisionBefore`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
