-- =====================================================================
-- platform 自己的表：战区发布记录（RPC03 剩余项 ②/③）
--
-- 四张表：
--   warzone_revision            每个用途一行的「版本分配 + 并发串行化」定位行
--   warzone_publication         每次成功发布一行（不可变：操作来源 + 差异 + 生效区间）
--   warzone_publication_zone    版本内的服归属（按 zoneId 反查走索引）
--   warzone_publication_resource 版本内每个战区涉及的合服单元
--
-- 六张表（2026-11-04 加后两张）：
--   warzone_rule                每一期「发不发、按什么规则排」的登记行（三态：EXPLICIT / OPEN_TIME_GROUPED / NOT_SCHEDULED）
--   warzone_rule_group          EXPLICIT 类型的手排分组（一个服一行）
--
-- 状态：**前四张已接线**（`JdbcWarZoneStore`，真实库 10 条用例）；后两张 2026-11-04 接线
-- （`JdbcWarZoneRuleSource`）。表结构已经定下来是因为它约束了实现：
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

-- ---------------------------------------------------------------------
-- 规则登记：每一期「发不发、按什么规则排」
--
-- 为什么需要这张表：`PeriodicPublisher` 每一轮都要回答「这一期该发吗」，
-- 而答案有**三种**，混成两种就会把运营的正常安排当成故障：
--   EXPLICIT          手排：分组由 warzone_rule_group 给出（活动是运营定的，算不出来）
--   OPEN_TIME_GROUPED 按开服天数自动分组（参数全在这张表里）
--   NOT_SCHEDULED     **本期明确不开** —— 合法情况（循环时间类活动、本期停开），
--                     不是「配置缺失」，所以不能报警；行不存在才是 `Missing`（该告警）。
-- 判定口径见 `misc` 的 `RuleLookup`：`Found` / `NotScheduled` / `Missing`。
--
-- 为什么把「不开」做成一行而不是「不建行」：**空白的语义是「还没人填」还是「确定不填」，
-- 从表里看不出来**。做成显式一行之后，「漏配」与「有意不开」在库里可区分，
-- 前者能告警、后者能静默跳过 —— 这正是 2026-11-04 用户拍板的口径。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `warzone_rule` (
  `Purpose`          VARCHAR(32)     NOT NULL COMMENT '用途（ranking / cross_event …）',
  `PeriodKey`        VARCHAR(32)     NOT NULL COMMENT '周期标识，例如 2026-11-03（与发布记录同口径）',
  `RuleType`         VARCHAR(24)     NOT NULL COMMENT 'EXPLICIT / OPEN_TIME_GROUPED / NOT_SCHEDULED',
  `RuleVersion`      BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '规则版本（进 digest）：同一期改了内容必须 +1，否则幂等判定会把新内容当成重发',
  `GroupSize`        INT             NULL COMMENT 'OPEN_TIME_GROUPED：每组几个合服单元',
  `MinOpenDays`      INT             NULL COMMENT 'OPEN_TIME_GROUPED：开服满几天才可入选',
  `RemainderPolicy`  VARCHAR(16)     NULL COMMENT 'OPEN_TIME_GROUPED：REJECT（末组不足即拒绝）/ DROP（排除并逐个标出）',
  `IncludedStatuses` VARCHAR(64)     NULL COMMENT 'OPEN_TIME_GROUPED：逗号分隔的 ZoneStatus（OPEN / CLOSED / MAINTENANCE），空 = 不选任何服',
  `Note`             VARCHAR(255)    NULL COMMENT '人读的说明：NOT_SCHEDULED 的「为什么不开」、或这期规则是谁为什么改的',
  `UpdatedBy`        VARCHAR(64)     NOT NULL DEFAULT '' COMMENT '最后改这一行的人（账号/工单号）；空串表示不知道，不编造',
  `UpdatedAtMs`      BIGINT          NOT NULL DEFAULT 0 COMMENT '最后修改时刻',
  PRIMARY KEY (`Purpose`, `PeriodKey`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='战区规则登记：每期一行，三态（手排 / 按开服天数 / 明确不开）';

-- ---------------------------------------------------------------------
-- 手排分组：EXPLICIT 类型的成员
--
-- 为什么用 `Position` 而不是「按 ZoneId 排序还原」：手排的**组内顺序**是运营排的
-- （种子/顺位可能按它取），用 ZoneId 排序会把顺序改掉而没人发现。
-- 主键含 `Position` 也顺手挡住「同一组同一个位置填了两个服」。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `warzone_rule_group` (
  `Purpose`          VARCHAR(32)     NOT NULL,
  `PeriodKey`        VARCHAR(32)     NOT NULL,
  `GroupIndex`       INT             NOT NULL COMMENT '组序号，从 0 开始',
  `Position`         INT             NOT NULL COMMENT '组内顺位，从 0 开始',
  `ZoneId`           INT             NOT NULL,
  PRIMARY KEY (`Purpose`, `PeriodKey`, `GroupIndex`, `Position`),
  KEY `Idx_Rule_Zone` (`Purpose`, `PeriodKey`, `ZoneId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='EXPLICIT 规则的手排分组（一个服一行）';
