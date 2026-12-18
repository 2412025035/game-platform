-- =====================================================================
-- warzone.schema.sql —— warzone 库的结构（外部工程；本地开发用，不是本工程交付物）
--
-- 为什么在这里：本地要跑**真实登录 / 合并 / 计数**，这些表必须存在。
-- 权威来源：G:\c5001D_JDK21\server\db\<yyyyMMdd_HHmmss>\pjc5_<family>.sql
--           （本文件是「初始 CREATE + 全部 ALTER」合并后的结果，只覆盖 game-platform 代码实际读写的表）
-- 生产环境：不执行本文件，由外部迁移链维护（见 docs/reference/database-schema.md §5）。
-- 大小写：迁移链建小写表名，代码写 UserData / Account；Linux 必须 lower_case_table_names=1。
-- 本文件**不含 USE**：目标库由执行器按文件名里的 target 选择（见 db/README.md）。
-- =====================================================================

-- ---------------------------------------------------------------------
-- warzone（库组 WARZONE）
-- 注意：这个库是外部工程的战区玩法数据，与本工程 misc.warzone（活动分组）无关。
-- 出处：20201218_135500
-- ---------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `c_warzonecounter` (
  `WarZoneId`      BIGINT(20) NOT NULL,
  `Key`            VARCHAR(200) NOT NULL COLLATE utf8_bin,
  `Counter`        BIGINT(20) NOT NULL,
  `ExpireDatetime` DATETIME NULL DEFAULT NULL,
  PRIMARY KEY (`WarZoneId`, `Key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8 COLLATE=utf8_general_ci;
