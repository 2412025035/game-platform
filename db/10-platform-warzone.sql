-- =====================================================================
-- platform 自己的表：战区发布记录（RPC03 剩余项 ②/③）
--
-- 四张表：
--   warzone_revision            每个用途一行的「版本分配 + 并发串行化」定位行
--   warzone_publication         每次成功发布一行（不可变：操作来源 + 差异 + 生效区间）
--   warzone_publication_zone    版本内的服归属（按 zoneId 反查走索引）
--   warzone_publication_resource 版本内每个战区涉及的合服单元
--
-- 状态：**草案，尚未接线**。表结构已经定下来是因为它约束了实现：
--   * 版本号由存储分配（不是 JVM 计数器）；
--   * 「先判幂等、再判乐观锁」需要 Digest 与 Revision 同时可读；
--   * 发布记录要能回答「谁改的、改了什么、结果如何」（任务书 §8.4）。
--
-- 三条实现约束（写错会静默出错，不是风格问题）：
--   1. 分配版本号必须在事务内：SELECT MAX(SnapshotVersion) ... FOR UPDATE，
--      或独立序列表。JVM 自增重启归零，会让两份不同内容自称同一版本。
--   2. 判定顺序：当前最新版本的 (PeriodKey, Digest) 与请求一致 -> 幂等命中，
--      直接返回已有版本号，**不写**；否则才比较 Revision（乐观锁）。
--      写反了，「响应已提交但响应丢失」的重试会一直冲突。
--   3. 生效区间衔接只写一处：用 misc 的 EffectiveWindows，
--      不要在这张表的写入里再算一遍（上一版本的 EffectiveToMs 落到新版本起点）。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

-- 单独执行本文件时也要能跑（不依赖 00- 是否先执行过）
CREATE DATABASE IF NOT EXISTS `platform_warzone`
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_bin;

USE `platform_warzone`;

CREATE TABLE IF NOT EXISTS `warzone_publication` (
  `Purpose`          VARCHAR(32)     NOT NULL COMMENT '用途（ranking / cross_event …）',
  `Revision`         BIGINT UNSIGNED NOT NULL COMMENT '乐观锁修订号：每次成功发布 +1',
  `SnapshotVersion`  BIGINT UNSIGNED NOT NULL COMMENT '版本号，由存储分配',
  `PeriodKey`        VARCHAR(32)     NOT NULL COMMENT '周期，例如 2026-11-03',
  `Digest`           CHAR(64)        NOT NULL COMMENT '内容摘要，与 misc 的 WarZoneDigest 同口径',
  `DirectoryVersion` BIGINT UNSIGNED NOT NULL COMMENT '计算所依据的目录版本',
  `RuleVersion`      BIGINT UNSIGNED NOT NULL COMMENT '计算所依据的规则版本',
  `EffectiveFromMs`  BIGINT          NOT NULL COMMENT '生效起点（含）',
  `EffectiveToMs`    BIGINT          NOT NULL DEFAULT -1 COMMENT '生效终点（不含）；-1 = 直到下一个版本',
  `Operator`         VARCHAR(64)     NULL COMMENT '操作来源（账号/工单号/PeriodicPublisher.SYSTEM_OPERATOR）；空串表示不知道，不编造',
  `DiffSummary`      TEXT            NULL COMMENT '变化说明：由存储实现在写入时算（misc.WarZoneDiff），首个版本为空',
  `PublishedAtMs`    BIGINT          NOT NULL COMMENT '写入时刻',
  `Forced`           TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '1 = 显式 FORCE 的强改（同期重发 / 期内替换）',
  PRIMARY KEY (`Purpose`, `Revision`),
  UNIQUE KEY `Uk_Purpose_Version` (`Purpose`, `SnapshotVersion`),
  KEY `Idx_Purpose_From` (`Purpose`, `EffectiveFromMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='战区发布记录：每次成功发布一行，不可变';

-- ---------------------------------------------------------------------
-- 版本分配 / 串行化用的单行（每个用途一行）
--
-- 为什么需要它：`SELECT MAX(SnapshotVersion) FROM warzone_publication WHERE Purpose=? FOR UPDATE`
-- 在**还没有任何行**时锁不到东西（间隙锁在不同隔离级别/索引形态下行为不同，不能当保证）。
-- 所以先用一个「每个用途恰好一行」的定位行把并发串起来：
--   INSERT IGNORE -> SELECT ... FOR UPDATE -> 分配版本 -> 写记录 -> UPDATE 本行
-- 整段必须在**同一个事务**里，否则「读到的当前修订号」与「写入时的最新」之间会插进别人。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `warzone_revision` (
  `Purpose`          VARCHAR(32)     NOT NULL,
  `Revision`         BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '已提交的最大修订号',
  `SnapshotVersion`  BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '已分配的最大版本号',
  `UpdatedAtMs`      BIGINT          NOT NULL DEFAULT 0,
  PRIMARY KEY (`Purpose`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='战区发布：版本分配与并发串行化的定位行';

-- ---------------------------------------------------------------------
-- 成员：一个版本里每个战区包含哪些服 / 哪些合服单元
--
-- 为什么不塞进 `warzone_publication` 一个 JSON 列：查询要按 zoneId 反查（`WarZoneRoute`），
-- 而 JSON 列上的反查在 5.7 上没有可用索引 —— 每次路由都全表扫，且规模随版本数线性增长。
-- 两张子表各自以 (Purpose, SnapshotVersion, GroupIndex, ...) 为主键，反查与按版本读取都是索引命中。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `warzone_publication_zone` (
  `Purpose`          VARCHAR(32)     NOT NULL,
  `SnapshotVersion`  BIGINT UNSIGNED NOT NULL,
  `GroupIndex`       INT             NOT NULL,
  `ZoneId`           INT             NOT NULL,
  PRIMARY KEY (`Purpose`, `SnapshotVersion`, `GroupIndex`, `ZoneId`),
  KEY `Idx_Purpose_Version_Zone` (`Purpose`, `SnapshotVersion`, `ZoneId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='版本内的服归属（成员）';

CREATE TABLE IF NOT EXISTS `warzone_publication_resource` (
  `Purpose`          VARCHAR(32)     NOT NULL,
  `SnapshotVersion`  BIGINT UNSIGNED NOT NULL,
  `GroupIndex`       INT             NOT NULL,
  `ResourceId`       INT             NOT NULL,
  PRIMARY KEY (`Purpose`, `SnapshotVersion`, `GroupIndex`, `ResourceId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='版本内每个战区涉及的合服单元';
