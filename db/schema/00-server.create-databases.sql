-- =====================================================================
-- game-platform 自己拥有的库：建库语句
--
-- 规则：game-platform 自己的库表，建表 SQL 一律放 game-platform/db/schema/（见 README.md 与
-- .github/copilot-instructions.md §八）。外部工程的各业务库（user / account / …）不在这里建，
-- 它们由 server/db/** 的迁移链维护（见 ../docs/reference/database-schema.md §5）。
--
-- 字符集为什么是 utf8mb4 + utf8mb4_bin：
--   utf8mb4 覆盖 emoji（玩家昵称会带）；bin 让字符串比较按字节，
--   与内容摘要（misc 的 WarZoneDigest，按字节算）保持同一口径 ——
--   用 ci 校对规则会让「大小写不同」的两份内容算出同一个摘要。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

-- 资源库（2026-12-02 起由 05-resource.schema.sql 建表）：目录 / 配置 / 发号 / 区服拓扑的唯一真源。
-- **建库只在这里**：其余脚本只建表、不建库、不切库（目标库由执行器按文件名里的 target 选择）。
CREATE DATABASE IF NOT EXISTS `resource`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_general_ci;

CREATE DATABASE IF NOT EXISTS `platform_warzone`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- 玩法配置（2026-11-20 加）：版本登记与内容同库，理由见 11-platform_config.schema.sql 的头部注释。
-- 与 platform_warzone 分开是因为它们的生命周期不同：战区数据随活动迭代，玩法配置随版本发布，
-- 备份/回滚的粒度也不同。
CREATE DATABASE IF NOT EXISTS `platform_config`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- GM 管理端（2026-11-25 加）：见 13-platform_gm.schema.sql。
-- 单独一个库：它存的是「谁在什么时候做了什么」这类证据，
-- 与玩家数据和版本化配置的生命周期、保留期、备份策略都不同；
-- 把证据和业务数据放一个库，备份一次就会把两者绑在一起。
CREATE DATABASE IF NOT EXISTS `platform_gm`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- 支付入口（2026-12-14 加）：见 14-platform_pay.schema.sql。
-- 单独一个库：它持支付密钥，只授权给 paymentserver，且不得包含玩家资产。
CREATE DATABASE IF NOT EXISTS `platform_pay`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

-- 玩家数据（物品 / 流水 / 命令记录 / 邮箱）**不在这里建库**（2026-12-03 修订）。
--
-- 它们按 userId 归属，必须落玩家分片库 user_z<originZoneId>，结构见 20-user_z.schema.sql。
-- 之前把它们拆成 platform_item / platform_mail 两个「功能库」是错的：
--   * 同一玩家的资产被拆到两个库，领取/备份/迁移都要跨库协调；
--   * 分片模式下 GM 只有一个连接，写一处、玩家从另一处读，邮件必然收不到；
--   * 单库占位与分片结构并存，等于两套模型同时维护。
-- 本地开发只需要一个玩家分片库（user_z18），由 92-resource.local-overlay.sql 建库、
-- LocalResourceDbInitializer 把 20-user_z.schema.sql 应用上去。
