-- =====================================================================
-- platform 自己拥有的库：建库语句
--
-- 规则：platform 自己的库表，建表 SQL 一律放 platform/db/（见 README.md 与
-- .github/copilot-instructions.md §八）。外部工程的各业务库（user / account / …）不在这里建，
-- 它们由 server/db/** 的迁移链维护（见 ../docs/database-schema.md §5）。
--
-- 字符集为什么是 utf8mb4 + utf8mb4_bin：
--   utf8mb4 覆盖 emoji（玩家昵称会带）；bin 让字符串比较按字节，
--   与内容摘要（misc 的 WarZoneDigest，按字节算）保持同一口径 ——
--   用 ci 校对规则会让「大小写不同」的两份内容算出同一个摘要。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

CREATE DATABASE IF NOT EXISTS `platform_warzone`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;
