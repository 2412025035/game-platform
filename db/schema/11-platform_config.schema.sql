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

-- 库由 00-server.create-databases.sql 建；本文件只建表，不切库。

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

-- =====================================================================
-- 运营参数：base 与 override 分表，各自只有一个写者
--
-- 为什么两张表而不是一张表加「来源」列：
--   写者不同 = 生命周期不同。base 由导出流程整批覆盖（带批次号），
--   override 由 GM 单点设置（带操作员、原因、到期时刻）。
--   混在一张表里，「这一行为什么是这个值」只能靠列的组合去猜，
--   而猜错的表现就是「我导了库怎么没生效」。
--
-- 四条硬规则（工具强制，不靠自觉）：
--   1. config_param 只由导出流程写；GM 对它只读；
--   2. GM 只能改 schema 标了 hotfix=true 的键，没标的拒绝并说明「该键由导出管，需发版」；
--   3. override 必须有到期时刻（默认 24 小时）或显式撤销（IsActive 置 0）；
--   4. 导出时必须报告「本次改动的键里，有几个当前被 override 遮蔽」。
--
-- 生效值 = override ?? base，读取侧两条查询在内存合并。
--
-- 同一 (Env, TableName, ParamKey) 同时最多一条 IsActive=1：
--   MySQL 5.7 没有部分索引，这条由 GM 的写入路径保证（新增前先把旧的置 0），
--   越界了用文件末尾的校验 SQL 查出来。
--
-- 幂等：本文件可以重复执行。
-- =====================================================================

CREATE TABLE IF NOT EXISTS `config_param` (
  `Env`         VARCHAR(16)  NOT NULL COMMENT '环境（dev/test/prod）；同一条键在不同环境是不同行',
  `TableName`   VARCHAR(64)  NOT NULL COMMENT '所属配置表（逻辑名，与描述符里的 Sheet/@table 一致）',
  `ParamKey`    VARCHAR(128) NOT NULL COMMENT '参数键（表内唯一）',
  `ParamValue`  TEXT         NOT NULL COMMENT '值（一律字符串；类型由读取方解释，存储层不猜）',
  `Version`     BIGINT       NOT NULL DEFAULT 0 COMMENT '导出批次号：由导出流程整批分配，不按行自增（按行自增会让「同一批」无法识别）',
  `UpdatedAtMs` BIGINT       NOT NULL DEFAULT 0 COMMENT '写入时刻（epoch 毫秒）',
  PRIMARY KEY (`Env`, `TableName`, `ParamKey`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='运营参数的 base 值：只由导出流程写（GM 只读）';

CREATE TABLE IF NOT EXISTS `config_override` (
  `Id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '覆盖项 id；撤销 = 置 IsActive=0，不删行（删了就没法回答「谁在什么时候改过」）',
  `Env`         VARCHAR(16)  NOT NULL COMMENT '环境',
  `TableName`   VARCHAR(64)  NOT NULL COMMENT '所属配置表',
  `ParamKey`    VARCHAR(128) NOT NULL COMMENT '参数键',
  `ParamValue`  TEXT         NOT NULL COMMENT '覆盖值',
  `Operator`    VARCHAR(64)  NOT NULL COMMENT '操作员（GM 账号）',
  `Reason`      VARCHAR(255) NOT NULL DEFAULT '' COMMENT '为什么改（工单号/说明）；允许空串，但不鼓励',
  `CreatedAtMs` BIGINT       NOT NULL DEFAULT 0 COMMENT '创建时刻（epoch 毫秒）',
  `ExpireAtMs`  BIGINT       NOT NULL COMMENT '到期时刻（epoch 毫秒）；不给默认值 —— 「永不到期」必须是显式写下的数，不能是漏填',
  `IsActive`    TINYINT      NOT NULL DEFAULT 1 COMMENT '1 = 生效；0 = 已撤销或已到期',
  PRIMARY KEY (`Id`),
  KEY `idx_override_lookup` (`Env`, `TableName`, `ParamKey`, `IsActive`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='运营参数的 GM 覆盖：只由 GM 写，必须有到期时刻';

-- 内容表快照发布（2026-12-08）：GM 上传一份产物 → 一行不可变记录；「生效」= 把 IsActive 指到它。
-- 主键用业务身份 (Env, SnapshotId)，不设自增 Id：没人需要行号，而 SnapshotId 本身就是清单哈希。
CREATE TABLE IF NOT EXISTS `config_snapshot` (
  `Env`          VARCHAR(16)  NOT NULL COMMENT '环境（dev/test/prod）；同一快照只属于一个环境',
  `SnapshotId`   CHAR(64)     NOT NULL COMMENT '产物清单的 sha256（与游戏服日志里的 snapshot= 同值）',
  `Content`      LONGBLOB     NOT NULL COMMENT '快照内容（zip：manifest.jsonl + 各表 json）',
  `Bytes`        INT          NOT NULL COMMENT '内容字节数',
  `Operator`     VARCHAR(64)  NOT NULL COMMENT '上传者（GM 账号）',
  `Reason`       VARCHAR(255) NOT NULL DEFAULT '' COMMENT '上传原因/工单号（允许空串，但不鼓励）',
  `CreatedAtMs`  BIGINT       NOT NULL DEFAULT 0 COMMENT '上传时刻（epoch 毫秒）',
  `IsActive`     TINYINT      NOT NULL DEFAULT 0 COMMENT '1 = 当前生效；同一个 Env 只应有一行为 1（切换靠应用侧单条条件 UPDATE）',
  PRIMARY KEY (`Env`, `SnapshotId`),
  KEY `idx_config_snapshot_active` (`Env`, `IsActive`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='内容表快照发布：行不可变，生效由 IsActive 指针决定（回滚 = 指回旧行）';

-- 运营参数的 GM 一键发布记录（2026-12-09）：每成功发布一次一行。
-- 为什么需要它：config_param 本身没有「谁改的」列（它的写者原本只有导出流程），
-- 而 GM 现在也能写 base —— 没有这张表就无法回答「这批是导出写的还是 GM 从哪个文件推的」。
-- 记在独立表而不是给 config_param 加列：同一行会被导出与 GM 反复覆盖，
-- 只留「最后写者」会丢掉历史；而这里每次发布一行，历史自然保留。
CREATE TABLE IF NOT EXISTS `config_param_publish` (
  `Env`         VARCHAR(16)  NOT NULL COMMENT '环境（dev/test/prod）',
  `BatchVersion` BIGINT      NOT NULL COMMENT '本次发布的批次号：等于写进 config_param.Version 的值（GM 取 max(now, 现有最大+1)）',
  `Source`      VARCHAR(255) NOT NULL COMMENT '来源：上传的文件名，或 GM 主机上的绝对路径',
  `Digest`      CHAR(64)     NOT NULL COMMENT '快照内容的 sha256：同一份文件重复发布会得到同一个值',
  `RowsParsed`  INT          NOT NULL COMMENT '解析出的行数（含未变化行）',
  `RowsWritten` INT          NOT NULL COMMENT '实际写库行数（只写变化行，未变化的不碰 UpdatedAtMs）',
  `Operator`    VARCHAR(64)  NOT NULL COMMENT '操作员（GM 账号）',
  `Reason`      VARCHAR(255) NOT NULL DEFAULT '' COMMENT '为什么发布（工单号/说明）',
  `CreatedAtMs` BIGINT       NOT NULL DEFAULT 0 COMMENT '发布时刻（epoch 毫秒）',
  PRIMARY KEY (`Env`, `BatchVersion`),
  KEY `idx_config_param_publish_time` (`Env`, `CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='运营参数发布记录：GM 一键发布每次一行（导出流程不写这张表）';

-- 校验 SQL（部署后跑一次；两条都应为 0 行）
--   1) 同一键出现多条生效覆盖 —— 说明 GM 写入路径漏了「先把旧的置 0」：
--      SELECT Env, TableName, ParamKey, COUNT(*) AS ActiveCount
--        FROM config_override WHERE IsActive = 1
--       GROUP BY Env, TableName, ParamKey HAVING COUNT(*) > 1;
--   2) 已过期但仍标生效 —— 说明到期清理没跑（读取侧应按 ExpireAtMs 判定，不依赖这一列）：
--      SELECT Id, Env, TableName, ParamKey, ExpireAtMs
--        FROM config_override WHERE IsActive = 1 AND ExpireAtMs <= UNIX_TIMESTAMP() * 1000;
--   3) 同一环境出现多个生效快照 —— 说明有人绕过了应用侧的单条条件 UPDATE（手工改库最容易踩）：
--      SELECT Env, COUNT(*) AS ActiveRows FROM config_snapshot
--       WHERE IsActive = 1 GROUP BY Env HAVING COUNT(*) > 1;
--      有快照的环境恰好 1 行；没有快照的环境不出现。
--   4) 当前生效的是哪一份（与游戏服启动日志的 snapshot= 核对）：
--      SELECT Env, SnapshotId, Bytes, Operator, CreatedAtMs FROM config_snapshot WHERE IsActive = 1;
--   5) 有发布记录但 base 里找不到那个批次 —— 说明写入没有全部提交（或有人手工删过行）：
--      SELECT p.Env, p.BatchVersion, p.RowsWritten FROM config_param_publish p
--       WHERE NOT EXISTS (SELECT 1 FROM config_param c
--                          WHERE c.Env = p.Env AND c.Version = p.BatchVersion);
