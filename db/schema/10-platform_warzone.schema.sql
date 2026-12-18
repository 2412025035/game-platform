-- =====================================================================
-- game-platform 自己的表：战区发布记录（RPC03 剩余项 ②/③）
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

-- 库由 00-server.create-databases.sql 建；本文件只建表，不切库
-- （目标库由执行器按文件名里的 target 决定，见 db/README.md）。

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
-- 2026-12-07 加两种规则类型（跨服两层分片的内层）：
--   ZONE_RANGE_GROUPED  按 zoneId 闭区间分段（`RangeConfig` 给区间，顺序即组号）
--   SINGLETON_GLOBAL    全服唯一逻辑域（组号恒 0），供全服唯一权威核心服使用
--
-- 为什么把「不开」做成一行而不是「不建行」：**空白的语义是「还没人填」还是「确定不填」，
-- 从表里看不出来**。做成显式一行之后，「漏配」与「有意不开」在库里可区分，
-- 前者能告警、后者能静默跳过 —— 这正是 2026-11-04 用户拍板的口径。
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `warzone_rule` (
  `Purpose`          VARCHAR(32)     NOT NULL COMMENT '用途（ranking / cross_event …）',
  `PeriodKey`        VARCHAR(32)     NOT NULL COMMENT '周期标识，例如 2026-11-03（与发布记录同口径）',
  `RuleType`         VARCHAR(24)     NOT NULL COMMENT 'EXPLICIT / OPEN_TIME_GROUPED / ZONE_RANGE_GROUPED / SINGLETON_GLOBAL / NOT_SCHEDULED',
  `RuleVersion`      BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '规则版本（进 digest）：同一期改了内容必须 +1，否则幂等判定会把新内容当成重发',
  `GroupSize`        INT             NULL COMMENT 'OPEN_TIME_GROUPED：每组几个合服单元',
  `MinOpenDays`      INT             NULL COMMENT 'OPEN_TIME_GROUPED：开服满几天才可入选',
  `RemainderPolicy`  VARCHAR(16)     NULL COMMENT 'OPEN_TIME_GROUPED：REJECT（末组不足即拒绝）/ ACCEPT（保留为较小的末组）/ DROP（排除并逐个标出）',
  `IncludedStatuses` VARCHAR(64)     NULL COMMENT 'OPEN_TIME_GROUPED：逗号分隔的 ZoneStatus（OPEN / CLOSED / MAINTENANCE），空 = 不选任何服',
  `Note`             VARCHAR(255)    NULL COMMENT '人读的说明：NOT_SCHEDULED 的「为什么不开」、或这期规则是谁为什么改的',
  `RangeConfig`      VARCHAR(1000)   NULL COMMENT 'ZONE_RANGE_GROUPED：min-max,min-max（闭区间，顺序即组号）',
  `AllowMergeUnitSplit` TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 = 允许把同一合服单元拆到不同战区（仅当该用途不共享写入时）；0 = 拆开即拒绝',
  `SourceRuleNote`   VARCHAR(255)    NULL COMMENT 'GM 由哪条规则生成后微调；直接手填时为空',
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

-- =====================================================================
-- 物理承载分片（2026-12-07，跨服两层分片设计的第 2 层）
--
-- 六张表回答「每个逻辑战区由哪台跨服进程承载」以及「谁在什么时候拥有它」：
--   cross_node_registry            跨服节点目录（地址 / 池 / 能力 / 代次）
--   cross_placement_policy         每个用途一份承载策略（自动铺排 + 可选指定）
--   cross_placement_revision       版本分配与并发串行化定位行（按 (Purpose, SnapshotVersion)）
--   cross_placement_publication    每次成功发布一行（不可变）
--   cross_placement_group          版本内每个逻辑战区的承载落点与代次
--   cross_shard_lease              运行期租约 / 迁移状态机 / 防脑裂栅栏令牌
--
-- 三条实现约束（写错会静默出错，不是风格问题）：
--   1. `OwnerEpoch` 是**栅栏令牌**，所有权每次变化必须严格 +1；业务侧的写 SQL 要带
--      `AND OwnerEpoch <= ?` 之类的条件，才能拒绝旧主迟到的写包。
--   2. 承载表的主键**不带 NodeId**：逻辑战区从一台机器搬到另一台时，数据按
--      `(Purpose, SnapshotVersion, GroupIndex)` 就能重新加载，不需要改结构、不需要搬库。
--   3. `NodePools` / `EnabledPurposes` 用逗号分隔而不是子表：节点表只有个位数到几十行，
--      按池筛选在内存里做；拆子表会让「注册一次要写三张表」而收益为零。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

CREATE TABLE IF NOT EXISTS `cross_node_registry` (
  `NodeId`           VARCHAR(64)     NOT NULL COMMENT '稳定标识（例如 cross-1 / cross-core-1）；换机不改它',
  `Role`             VARCHAR(16)     NOT NULL COMMENT 'PRIMARY 参与自动分片 / STANDBY 只做接管',
  `Status`           VARCHAR(16)     NOT NULL COMMENT 'UP / DRAINING / DOWN',
  `NodePools`        VARCHAR(255)    NOT NULL DEFAULT '' COMMENT '逗号分隔的资源池（例如 default,core）',
  `EnabledPurposes`  VARCHAR(512)    NOT NULL DEFAULT '' COMMENT '逗号分隔的已启用玩法用途',
  `Weight`           INT             NOT NULL DEFAULT 1 COMMENT '自动均衡权重，必须为正',
  `Host`             VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '对外 gRPC 地址',
  `Port`             INT             NOT NULL DEFAULT 0 COMMENT '对外 gRPC 端口',
  `Generation`       BIGINT          NOT NULL DEFAULT 1 COMMENT '进程代次：每次重启递增，用于识别上一代通道',
  `HeartbeatAtMs`    BIGINT          NOT NULL DEFAULT 0 COMMENT '最后一次心跳时刻',
  `UpdatedAtMs`      BIGINT          NOT NULL DEFAULT 0,
  PRIMARY KEY (`NodeId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='跨服节点目录：地址与能力，不进分片摘要';

CREATE TABLE IF NOT EXISTS `cross_placement_policy` (
  `Purpose`             VARCHAR(32)  NOT NULL,
  `PolicyVersion`       BIGINT       NOT NULL DEFAULT 1 COMMENT '策略版本（进摘要）：内容改了必须 +1',
  `NodePool`            VARCHAR(64)  NOT NULL DEFAULT 'default' COMMENT '主资源池',
  `StandbyPool`         VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '备用资源池；空串 = 同池内找备',
  `AutoStrategy`        VARCHAR(24)  NOT NULL DEFAULT 'CONTIGUOUS_PACK' COMMENT 'CONTIGUOUS_PACK / WEIGHTED_BALANCE',
  `MaxZonesPerNode`     INT          NOT NULL DEFAULT 0 COMMENT '每台最多承载区服数；0 = 不限',
  `MaxGroupsPerNode`    INT          NOT NULL DEFAULT 0 COMMENT '每台最多承载逻辑战区数；0 = 不限',
  `StickyPrev`          TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 = 自动均衡时尽量沿用上期归属',
  `PinOverrides`        TEXT         NULL COMMENT '显式指定；格式见 docs/reference/database-schema.md §4.6c',
  `UpdatedBy`           VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '最后改这一行的人；空串表示不知道',
  `UpdatedAtMs`         BIGINT       NOT NULL DEFAULT 0,
  PRIMARY KEY (`Purpose`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='每个用途一份承载分片策略（默认全自动，可加显式指定）';

CREATE TABLE IF NOT EXISTS `cross_placement_revision` (
  `Purpose`          VARCHAR(32)     NOT NULL,
  `SnapshotVersion`  BIGINT UNSIGNED NOT NULL COMMENT '绑定的战区快照版本',
  `Revision`         BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '乐观锁修订号',
  `PlacementVersion` BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '已分配的最大承载方案版本',
  `UpdatedAtMs`      BIGINT          NOT NULL DEFAULT 0,
  PRIMARY KEY (`Purpose`, `SnapshotVersion`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='承载方案：版本分配与并发串行化的定位行';

CREATE TABLE IF NOT EXISTS `cross_placement_publication` (
  `Purpose`          VARCHAR(32)     NOT NULL,
  `SnapshotVersion`  BIGINT UNSIGNED NOT NULL,
  `PlacementVersion` BIGINT UNSIGNED NOT NULL,
  `PolicyVersion`    BIGINT UNSIGNED NOT NULL,
  `Digest`           CHAR(64)        NOT NULL,
  `Operator`         VARCHAR(64)     NULL,
  `DiffSummary`      TEXT            NULL,
  `Forced`           TINYINT(1)      NOT NULL DEFAULT 0,
  `PublishedAtMs`    BIGINT          NOT NULL,
  PRIMARY KEY (`Purpose`, `SnapshotVersion`, `PlacementVersion`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='承载方案发布记录：每次成功发布一行，不可变';

CREATE TABLE IF NOT EXISTS `cross_placement_group` (
  `Purpose`          VARCHAR(32)     NOT NULL,
  `SnapshotVersion`  BIGINT UNSIGNED NOT NULL,
  `PlacementVersion` BIGINT UNSIGNED NOT NULL,
  `GroupIndex`       INT             NOT NULL,
  `OwnerNodeId`      VARCHAR(64)     NOT NULL,
  `OwnerEpoch`       BIGINT UNSIGNED NOT NULL COMMENT '栅栏令牌：换主必须 +1',
  PRIMARY KEY (`Purpose`, `SnapshotVersion`, `PlacementVersion`, `GroupIndex`),
  KEY `Idx_Owner` (`OwnerNodeId`, `Purpose`, `SnapshotVersion`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='承载方案内的组归属（主键不带 NodeId：换机不改结构）';

CREATE TABLE IF NOT EXISTS `cross_shard_lease` (
  `Purpose`          VARCHAR(32)     NOT NULL,
  `SnapshotVersion`  BIGINT UNSIGNED NOT NULL,
  `GroupIndex`       INT             NOT NULL,
  `OwnerNodeId`      VARCHAR(64)     NOT NULL,
  `OwnerEpoch`       BIGINT UNSIGNED NOT NULL,
  `State`            VARCHAR(16)     NOT NULL COMMENT 'ACTIVE / MIGRATING / RELEASED',
  `TargetNodeId`     VARCHAR(64)     NULL COMMENT 'MIGRATING 时的目标节点',
  `LeaseExpireAtMs`  BIGINT          NOT NULL COMMENT '租约到期时刻',
  `UpdatedAtMs`      BIGINT          NOT NULL,
  PRIMARY KEY (`Purpose`, `SnapshotVersion`, `GroupIndex`),
  KEY `Idx_Expire` (`LeaseExpireAtMs`),
  KEY `Idx_Node` (`OwnerNodeId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='运行期租约：所有权、迁移状态与防脑裂代次';

-- ---------------------------------------------------------------------
-- 规则表补列：区间规则与「这条规则从哪来」
--
-- `RangeConfig` 只给 ZONE_RANGE_GROUPED 用，格式 `min-max,min-max`（闭区间、顺序即组号）。
-- 不用 JSON 列：读侧只需要拆逗号与减号，引入一个 JSON 解析依赖换不到任何东西；
-- 而格式错了会在解析时响亮失败，不会静默变成空划分。
--
-- 为什么要幂等补列：`CREATE TABLE IF NOT EXISTS` 对已存在的表不会补列，
-- 而生产库的 `warzone_rule` 已经建过。MySQL 5.7 没有 `ADD COLUMN IF NOT EXISTS`，
-- 所以用 information_schema 判断后 PREPARE 一条 DDL（与 test-fixtures 的迁移块同一套做法）。
-- ---------------------------------------------------------------------
SET @has_range_config := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'warzone_rule' AND COLUMN_NAME = 'RangeConfig');
SET @ddl := IF(@has_range_config = 0,
  'ALTER TABLE `warzone_rule` ADD COLUMN `RangeConfig` VARCHAR(1000) NULL COMMENT ''ZONE_RANGE_GROUPED：min-max,min-max（闭区间，顺序即组号）''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;


-- ---------------------------------------------------------------------
-- 租约表的交接对账列（2026-12-10 加，P3）：
--   StateDigest    原主刷库完成时算出的状态摘要；新主装载后必须用它校验，一致才接客
--   PreviousNodeId 交接前的持有者；对账不通过时用它回退（回退后代次再 +1）
-- 两列都只在「当次交接」有意义：换主/回退时清空。
-- ---------------------------------------------------------------------
SET @has_state_digest := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'cross_shard_lease' AND COLUMN_NAME = 'StateDigest');
SET @ddl := IF(@has_state_digest = 0,
  'ALTER TABLE cross_shard_lease ADD COLUMN StateDigest VARCHAR(128) NULL COMMENT ''交接对账摘要（原主刷库时算出，新主据此校验）''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_previous_node := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'cross_shard_lease' AND COLUMN_NAME = 'PreviousNodeId');
SET @ddl := IF(@has_previous_node = 0,
  'ALTER TABLE cross_shard_lease ADD COLUMN PreviousNodeId VARCHAR(64) NULL COMMENT ''交接前的持有者：对账不通过时回退给它''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 2026-12-14：合服单元是否允许按用途拆分（默认 0 = 拒绝，保持跨服设计的硬不变量）。
SET @has_allow_split := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'warzone_rule' AND COLUMN_NAME = 'AllowMergeUnitSplit');
SET @ddl := IF(@has_allow_split = 0,
  'ALTER TABLE `warzone_rule` ADD COLUMN `AllowMergeUnitSplit` TINYINT(1) NOT NULL DEFAULT 0 COMMENT ''1 = 允许把同一合服单元拆到不同战区''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @has_source_rule_note := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'warzone_rule' AND COLUMN_NAME = 'SourceRuleNote');
SET @ddl := IF(@has_source_rule_note = 0,
  'ALTER TABLE `warzone_rule` ADD COLUMN `SourceRuleNote` VARCHAR(255) NULL COMMENT ''GM 由哪条规则生成后微调；直接手填时为空''', 'DO 0');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
