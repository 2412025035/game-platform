-- =====================================================================
-- user_mail_seq 初始化 / 校正（2026-12-23）
--
-- 背景：2026-12-13 起普通邮件 MailId 改由每用户持久序号 user_mail_seq 分配，
-- 不再使用 MAX(MailId)+1。部署前必须先把已有邮件的序号推进到
-- COALESCE(MAX(MailId),0)+1，避免新版本发出的第一封邮件复用已删除/待领的旧号。
--
-- 约束（见 docs/reference/database-schema.md §4.6f）：
--   1) 每个玩家分片库（user_z*）分别执行；脚本不含 USE；
--   2) 先执行 db/schema/20-user_z.schema.sql 建出 user_mail_seq / ClaimCommandId；
--   3) 必须先停掉仍在用 MAX+1 的旧写入端（旧投递器 / 旧 mainserver），
--      新旧分配器混用会重新引入主键冲突与重复领取风险；
--   4) 只前进、绝不调低：已有序号行取 GREATEST(NextMailId, MAX(MailId)+1)；
--   5) 幂等：重跑结果不变；没有邮件的用户不需要行，首次发号时由 MailIds 懒初始化。
--
-- 执行（对每个 user_z* 库）：
--   mysql -h127.0.0.1 -P3306 -uroot -p --default-character-set=utf8mb4 user_z18
--     < db/history/2026-12-23/10-mail-seq-init.sql
-- 校验（必须返回 0 行）：
--   SELECT s.UserId, s.NextMailId, COALESCE(m.MaxMailId, 0) + 1 AS ExpectedMin
--   FROM user_mail_seq s
--   LEFT JOIN (SELECT UserId, MAX(MailId) AS MaxMailId FROM user_mail GROUP BY UserId) m
--     ON m.UserId = s.UserId
--   WHERE s.NextMailId < COALESCE(m.MaxMailId, 0) + 1;
-- =====================================================================

INSERT INTO `user_mail_seq` (`UserId`, `NextMailId`)
SELECT `UserId`, COALESCE(MAX(`MailId`), 0) + 1
FROM `user_mail`
GROUP BY `UserId`
ON DUPLICATE KEY UPDATE
  `NextMailId` = GREATEST(`NextMailId`, VALUES(`NextMailId`));
