-- =====================================================================
-- platform 自己拥有的库：建库语句
--
-- 规则：platform 自己的库表，建表 SQL 一律放 platform/db/schema/（见 README.md 与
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

-- 玩法配置（2026-11-20 加）：版本登记与内容同库，理由见 11-platform-config.sql 的头部注释。
-- 与 platform_warzone 分开是因为它们的生命周期不同：战区数据随活动迭代，玩法配置随版本发布，
-- 备份/回滚的粒度也不同。
CREATE DATABASE IF NOT EXISTS `platform_config`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- 通用物品系统的持有表（2026-11-24 加）：见 12-platform-item.sql。
-- 单独一个库而不是塞进 platform_config：物品是<b>高频写入</b>的玩家数据，
-- 与「随版本发布、低频写」的玩法配置混在一个库里，备份/回滚/权限都会互相牵制。
CREATE DATABASE IF NOT EXISTS `platform_item`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- GM 管理端（2026-11-25 加）：见 13-platform-gm.sql。
-- 单独一个库：它存的是「谁在什么时候做了什么」这类证据，
-- 与玩家数据（platform_item）和版本化配置（platform_config）的生命周期、保留期、
-- 备份策略都不同；把证据和业务数据放一个库，备份一次就会把两者绑在一起。
CREATE DATABASE IF NOT EXISTS `platform_gm`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- 奖励邮件（2026-11-30 加）：见 14-platform-mail.sql。
-- **不再塞进 platform_item**：邮件有独立的保留期与清理策略（过期邮件要按时间删/归档），
-- 而 user_item 是权威资产、永远不能按时间清。两套生命周期放一个库，会让清理脚本很危险。
-- 也不放进 platform_gm：邮件是<b>玩家的业务数据</b>（玩家要读、要领），
-- 而 platform_gm 存的是 GM 侧证据（审计、命令受理），保留期与访问方都不同。
CREATE DATABASE IF NOT EXISTS `platform_mail`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- 区服级应用侧发号（2026-12-02 加）：见 15-platform-zone-seq.sql。
-- 单独一个库：它是「号段分配」这类运行期状态，既不是玩家资产（platform_item）、
-- 也不是 GM 证据（platform_gm）；与谁混在一起都会让备份/回滚的粒度错位。
CREATE DATABASE IF NOT EXISTS `platform_zone`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;
