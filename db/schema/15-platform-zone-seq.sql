-- =====================================================================
-- 区服级应用侧发号：玩家 id 的区内序号（2026-12-02 加）
--
-- 为什么要有这张表
--   玩家 id = originZoneId * 10_000_000 + seq（见 ZoneUserIdCodec）。
--   序号必须在「插入玩家行之前」就确定 —— 它既是 user_z<zoneId> 路由的输入，也要写进跨服消息，
--   所以不能用 AUTO_INCREMENT（那要求先插入再回读 id）。
--
-- 为什么不是一张全局表
--   每个区号一行，互不干扰：一个区用满 9_999_999 个号不会影响别的区，
--   也不会出现「一个区的号段被别人拖慢」。
--
-- 并发与崩溃语义（实现见 id/ZoneUserSeqGenerator）
--   每进程按 step（默认 1000）批发一段，用条件更新
--   UPDATE zone_user_seq SET next_seq = ? WHERE zone_id = ? AND next_seq = ?
--   抢占号段；影响 0 行说明被别的进程先抢到，重读重试。
--   断电/崩溃只浪费当前未用完的那一段，绝不会重复发号。
--
-- 字符集：表里只有整数，字符集对功能没有影响；沿用 platform 各库的 utf8mb4/bin，
-- 避免同一实例上出现多种默认字符集（mysqldump 与比对工具会因此产生噪音）。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

USE `platform_zone`;

CREATE TABLE IF NOT EXISTS `zone_user_seq` (
    `zone_id`  INT UNSIGNED    NOT NULL COMMENT '原始区号（合服后不变）',
    `next_seq` BIGINT UNSIGNED NOT NULL COMMENT '下一个可发的区内序号；已批发出去但未用完的段不再回写',
    PRIMARY KEY (`zone_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 校验（建完就跑）：
--   SELECT COUNT(*) FROM information_schema.tables
--    WHERE table_schema = 'platform_zone' AND table_name = 'zone_user_seq';   -- 期望 1
--   SELECT zone_id, next_seq FROM platform_zone.zone_user_seq ORDER BY zone_id; -- 新库应为空集
