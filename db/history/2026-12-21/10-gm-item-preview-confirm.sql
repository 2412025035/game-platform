-- =====================================================================
-- gm_item_command 物品发放预览与二次确认字段（2026-12-21）
--
-- 在部署前先应用 db/schema/13-platform_gm.schema.sql 建立基础表；
-- 本脚本只对已有 gm_item_command 幂等补列，不改旧行、不制造预览记录。
--
-- 执行：
--   mysql -h127.0.0.1 -P3306 -uroot -p platform_gm < db/history/2026-12-21/10-gm-item-preview-confirm.sql
-- 校验：
--   SHOW COLUMNS FROM gm_item_command;
-- =====================================================================

-- Status is VARCHAR, so this metadata update does not rewrite or reinterpret historical rows.
ALTER TABLE `gm_item_command`
  MODIFY COLUMN `Status` VARCHAR(16) NOT NULL
  COMMENT 'PREVIEW / ACCEPTED / PROCESSING / COMMITTED / REJECTED / UNKNOWN / EXPIRED / CANCELLED；COMMITTED=游戏服成功定案（在线为内存口径、不代表已刷库，MAILED=邮件已入库）';

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_command'
      AND COLUMN_NAME = 'DeliveryPath') = 0,
  'ALTER TABLE `gm_item_command` ADD COLUMN `DeliveryPath` VARCHAR(16) NULL COMMENT ''确认时固定的投递路径：INVENTORY / MAIL；旧命令为 NULL'' AFTER `UpdatedAtMs`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_command'
      AND COLUMN_NAME = 'PreviewDigest') = 0,
  'ALTER TABLE `gm_item_command` ADD COLUMN `PreviewDigest` CHAR(64) NULL COMMENT ''绑定载荷、预览、上下文与过期时刻的 sha256'' AFTER `DeliveryPath`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_command'
      AND COLUMN_NAME = 'PreviewResult') = 0,
  'ALTER TABLE `gm_item_command` ADD COLUMN `PreviewResult` TEXT NULL COMMENT ''预览逐项结果摘要（展示/审计）'' AFTER `PreviewDigest`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_command'
      AND COLUMN_NAME = 'PreviewContext') = 0,
  'ALTER TABLE `gm_item_command` ADD COLUMN `PreviewContext` VARCHAR(256) NULL COMMENT ''预览时所有者上下文：deliveryPath|cacheInstanceId|revision|definitionDigest'' AFTER `PreviewResult`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_command'
      AND COLUMN_NAME = 'PreviewExpiresAtMs') = 0,
  'ALTER TABLE `gm_item_command` ADD COLUMN `PreviewExpiresAtMs` BIGINT NULL COMMENT ''预览过期时刻；超过后不能确认'' AFTER `PreviewContext`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_command'
      AND COLUMN_NAME = 'ConfirmedAtMs') = 0,
  'ALTER TABLE `gm_item_command` ADD COLUMN `ConfirmedAtMs` BIGINT NULL COMMENT ''二次确认时刻；旧命令为 NULL'' AFTER `PreviewExpiresAtMs`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
