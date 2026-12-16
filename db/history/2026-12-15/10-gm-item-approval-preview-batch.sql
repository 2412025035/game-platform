-- =====================================================================
-- gm_item_approval 补 C4/C5 两列（2026-12-15）
--
-- 背景：C4（定义版本纳入派发核对）在审批行上冻结预览上下文，
--       C5（批次审批）给同一次批量决定的行写同一个 BatchId。
--       db/schema/13-platform_gm.schema.sql 的建表语句已经有这两列，
--       但它只在「新建表」时生效 —— 已经存在的表要靠这段脚本补。
--
-- 幂等：每条都先查 information_schema，缺了才 ALTER。重跑是安全的。
--
-- 执行：
--   mysql -h127.0.0.1 -P3306 -uroot -p platform_gm < db/history/2026-12-15/10-gm-item-approval-preview-batch.sql
-- 校验（期望 12 列 + Idx_Batch）：
--   SHOW COLUMNS FROM gm_item_approval;
--   SHOW INDEX FROM gm_item_approval WHERE Key_name = 'Idx_Batch';
-- 之后真库用例：
--   mvn -o -pl gm -am test -Dgm.db.properties=<绝对路径>\gm-db.properties
-- =====================================================================

-- §1 PreviewContext（C4）：审批时冻结的预览上下文；null = 未预览 / 免审批。
SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_approval'
      AND COLUMN_NAME = 'PreviewContext') = 0,
  'ALTER TABLE `gm_item_approval` ADD COLUMN `PreviewContext` VARCHAR(256) NULL COMMENT ''审批时冻结的预览上下文（C4）：deliveryPath|cacheInstanceId|revision|definitionDigest；null = 未预览/免审批'' AFTER `RuleSnapshot`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- §2 BatchId（C5）：同一次批量审批写下的行共用；null = 单条。
SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_approval'
      AND COLUMN_NAME = 'BatchId') = 0,
  'ALTER TABLE `gm_item_approval` ADD COLUMN `BatchId` VARCHAR(64) NULL COMMENT ''批次号：同一次批量审批写下的行共用；null = 单条（C5）'' AFTER `Reason`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- §3 Idx_Batch：按批次号回查一整个批次的证据行。
SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gm_item_approval'
      AND INDEX_NAME = 'Idx_Batch') = 0,
  'ALTER TABLE `gm_item_approval` ADD KEY `Idx_Batch` (`BatchId`)',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
