-- =====================================================================
-- user_item_command 增加 Operator / Reason（2026-12-22）
--
-- 目的：负余额/追缴（RECLAIM）命令在游戏服侧也能凭 CommandId 查到原因与操作员证据。
-- 只对已有 user_item_command 幂等补可空列，不改旧行（旧行为 NULL，由代码按空串处理）。
-- 需在每个玩家分片库（user_z* / user_*）分别执行。
--
-- 校验：
--   SHOW COLUMNS FROM user_item_command;
-- =====================================================================

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_item_command'
      AND COLUMN_NAME = 'Operator') = 0,
  'ALTER TABLE `user_item_command` ADD COLUMN `Operator` VARCHAR(64) NULL COMMENT ''操作员标识（GM 认证会话产生；非 GM/旧记录为 NULL）—— 负余额/追缴可解释证据'' AFTER `CreatedAtMs`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(
  (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user_item_command'
      AND COLUMN_NAME = 'Reason') = 0,
  'ALTER TABLE `user_item_command` ADD COLUMN `Reason` VARCHAR(32) NULL COMMENT ''变更原因（ItemChangeReason 常量；旧记录为 NULL）'' AFTER `Operator`',
  'DO 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
