-- =====================================================================
-- platform 自己的表：玩法配置的「版本登记 + 内容」
--
-- 两张表：
--   gameplay_config_version   每族一行：当前生效版本 + 谁改的 + 改了什么（客户端按这一行比对）
--   gameplay_config           每族每版本一套键值（不删旧版本的行，见下）
--
-- 为什么版本号与内容在同一个库、同一次事务里：
--   客户端只存 (Family, Version)，登录时把版本报上来，后端一致就**不下发内容**。
--   一旦版本与内容能分开提交，就会出现「版本已经涨了、内容还是旧的」——那种状态下
--   客户端会认为自己是新的，**永远**不会再拉；而服务端日志一切正常。
--
-- 为什么保留旧版本的行：
--   1. 客户端可能还在用旧版本（灰度、玩家没重启），回滚也不用重新导入；
--   2. 「这次发布改了什么」靠新旧两版对比算出来，删了旧版就只能靠人记。
--   代价是表会随发布次数增长；清理策略是运维的事（按 PublishedAtMs 归档），
--   不在写入路径上做删除 —— 写入路径上多一条 DELETE 就多一个「删错就回不去」的机会。
--
-- 三条实现约束（写错会静默出错，不是风格问题）：
--   1. 分配版本号必须在事务内：SELECT Version ... FOR UPDATE 后 +1。
--      JVM 自增重启归零，会让两份不同内容自称同一版本。
--   2. 判定顺序：先比内容摘要，摘要相同就**不写、不涨版本**（幂等命中），
--      否则才分配新版本号。写反了，「响应已提交但响应丢失」的重试会把版本号一路涨上去，
--      每涨一次所有客户端都要白拉一遍。
--   3. 空族一律拒绝（发布一个空族等于把玩法配置清空），判据在代码里
--      （GameplayConfigPublisher），不放在 SQL 里 —— 它需要回一条人能读的原因。
--
-- 列名为什么是 ConfigKey 而不是 Key：KEY 是 MySQL 保留字，SQL 里必须反引号，
-- 漏一次就是语法错误；改名比"记得加反引号"可靠。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

USE `platform_config`;

CREATE TABLE IF NOT EXISTS `gameplay_config_version` (
  `Family`        VARCHAR(64)     NOT NULL COMMENT '配置族（玩法配置的逻辑名，客户端按它比对版本）',
  `Version`       BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '当前生效版本，由存储分配：每次成功发布 +1；0 = 从未发布',
  `Digest`        CHAR(64)        NOT NULL DEFAULT '' COMMENT '该版本内容摘要（按 ConfigKey 升序拼 键\t值\n 后取 SHA-256 小写十六进制）',
  `RowCount`      INT             NOT NULL DEFAULT 0 COMMENT '该版本的条目数；空族在写入前就被拒绝，所以它不会是「发布了但 0 条」',
  `Operator`      VARCHAR(64)     NOT NULL DEFAULT '' COMMENT '谁改的（账号/工单号）；空串表示不知道，不编造',
  `DiffSummary`   VARCHAR(512)    NOT NULL DEFAULT '' COMMENT '改了什么（人读）：+新增 -删除 ~修改 与最多 5 个键名',
  `PublishedAtMs` BIGINT          NOT NULL DEFAULT 0 COMMENT '写入时刻（epoch 毫秒）',
  PRIMARY KEY (`Family`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='玩法配置的当前版本（每族一行）；历史版本的内容仍在 gameplay_config';

CREATE TABLE IF NOT EXISTS `gameplay_config` (
  `Family`  VARCHAR(64)     NOT NULL COMMENT '配置族',
  `Version` BIGINT UNSIGNED NOT NULL COMMENT '所属版本（旧版本的行不删，见文件头「为什么保留」）',
  `ConfigKey` VARCHAR(191)  NOT NULL COMMENT '键（191 = utf8mb4 下仍能进索引的安全长度）',
  `Value`   TEXT            NOT NULL COMMENT '值（一律字符串；类型由读取方解释，存储层不猜）',
  PRIMARY KEY (`Family`, `Version`, `ConfigKey`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='玩法配置内容（每族每版本一套）；当前生效版本见 gameplay_config_version';
