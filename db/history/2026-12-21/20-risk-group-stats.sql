-- =====================================================================
-- 风控按组统计：risk_* 补 RiskGroup 列（2026-12-21）
--
-- 背景：P5 灰度按 canary group 分流，看板需要按组显示拒绝数 / 误伤申诉数。
-- 旧行统一归 default 组（NOT NULL DEFAULT 'default'），不改历史数据语义。
-- 幂等：每条先查 information_schema，缺了才 ALTER；重跑安全。
--
-- 执行：
--   mysql -h127.0.0.1 -P3306 -uroot -p platform_gm < db/history/2026-12-21/20-risk-group-stats.sql
-- 校验：
--   SHOW COLUMNS FROM risk_review;
--   SHOW COLUMNS FROM risk_action;
--   SHOW COLUMNS FROM risk_appeal;
--   SHOW COLUMNS FROM risk_login_deny;
-- =====================================================================

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'risk_review'
      AND COLUMN_NAME = 'RiskGroup') = 0,
  'ALTER TABLE `risk_review` ADD COLUMN `RiskGroup` VARCHAR(32) NOT NULL DEFAULT ''default'' COMMENT ''灰度/规则分组；旧行默认组，按组统计与隔离用'' AFTER `ReviewId`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'risk_review'
      AND INDEX_NAME = 'Idx_Group_Time') = 0,
  'ALTER TABLE `risk_review` ADD KEY `Idx_Group_Time` (`RiskGroup`, `CreatedAtMs`)',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'risk_action'
      AND COLUMN_NAME = 'RiskGroup') = 0,
  'ALTER TABLE `risk_action` ADD COLUMN `RiskGroup` VARCHAR(32) NOT NULL DEFAULT ''default'' COMMENT ''灰度/规则分组；按组统计拒绝数用'' AFTER `ActionId`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'risk_action'
      AND INDEX_NAME = 'Idx_Group_Action_Time') = 0,
  'ALTER TABLE `risk_action` ADD KEY `Idx_Group_Action_Time` (`RiskGroup`, `Action`, `CreatedAtMs`)',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'risk_appeal'
      AND COLUMN_NAME = 'RiskGroup') = 0,
  'ALTER TABLE `risk_appeal` ADD COLUMN `RiskGroup` VARCHAR(32) NOT NULL DEFAULT ''default'' COMMENT ''灰度/规则分组；按组统计误伤申诉数用'' AFTER `AppealId`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'risk_appeal'
      AND INDEX_NAME = 'Idx_Group_Status_Time') = 0,
  'ALTER TABLE `risk_appeal` ADD KEY `Idx_Group_Status_Time` (`RiskGroup`, `Status`, `CreatedAtMs`)',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'risk_login_deny'
      AND COLUMN_NAME = 'RiskGroup') = 0,
  'ALTER TABLE `risk_login_deny` ADD COLUMN `RiskGroup` VARCHAR(32) NOT NULL DEFAULT ''default'' COMMENT ''灰度/规则分组；按组统计拒绝数用'' AFTER `DenyId`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'risk_login_deny'
      AND INDEX_NAME = 'Idx_Group') = 0,
  'ALTER TABLE `risk_login_deny` ADD KEY `Idx_Group` (`RiskGroup`)',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
