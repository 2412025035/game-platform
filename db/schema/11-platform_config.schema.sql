-- =====================================================================
-- game-platform 自己的表：玩法配置的「版本登记 + 内容」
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
-- **状态（2026-12-10 定稿，待实现）：本段的三张表要退场。**
--   config_override 删除；config_param 并入 app_config 的 Scope='BIZ'。
--   GM 可改的通用配置按 ENV / BIZ 两类 Scope 划分（ENV 启动期读、可能要重启；BIZ 周期刷新），
--   硬边界（哪些项不能进库）、ValueType 校验与版本行轮询见 docs/reference/config-strategy.md §9.3。
--   **不要再往这三张表加列/加键**；新需求等 app_config 落地后按 Scope 加。
--
-- 为什么两张表而不是一张表加「来源」列：
--   写者不同 = 生命周期不同。base 由导出流程整批覆盖（带批次号），
--   override 由 GM 单点设置（带操作员、原因、写入时刻）。
--   混在一张表里，「这一行为什么是这个值」只能靠列的组合去猜，
--   而猜错的表现就是「我导了库怎么没生效」。
--
-- 四条硬规则（工具强制，不靠自觉）：
--   1. config_param 由导出流程写，或由 GM 的「一键发布」显式写（2026-12-09 加；
--      两条路都只写变化行，且 GM 那条在同一事务里写 config_param_publish）；
--   2. GM 只能改白名单里的键（gm.params.hotfix-keys），没配的拒绝并说明「该键由导出管，需发版」；
--   3. override 没有到期时刻（2026-12-10 删掉 ExpireAtMs）：写进去就一直生效，
--      直到显式撤销（IsActive 置 0）。到期自动失效被删的理由见 ConfigParamOverride 的类注释
--      —— 它带来的「同一个键两条覆盖靠时间分辨」比它解决的「忘了撤销」更难查；
--   4. 发布时必须报告「本次改动的键里，有几个当前被 override 遮蔽」。
--
-- 升级注意（2026-12-10）：旧库里 IsActive=1 且原本「即将到期」的覆盖，删列后会变成「永久生效」。
--   升级后请用文件末尾校验 SQL 的第 2 条把当前所有生效覆盖列出来逐个确认，不需要的显式撤销。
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
  `CreatedAtMs` BIGINT       NOT NULL DEFAULT 0 COMMENT '创建时刻（epoch 毫秒）；GM 列表按它显示「已生效多久」',
  `IsActive`    TINYINT      NOT NULL DEFAULT 1 COMMENT '1 = 生效；0 = 已撤销（没有「自然到期」这一种，2026-12-10 起）',
  PRIMARY KEY (`Id`),
  KEY `idx_override_lookup` (`Env`, `TableName`, `ParamKey`, `IsActive`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='运营参数的 GM 覆盖：只由 GM 写，长期生效（只能显式撤销）';

-- 幂等删列（2026-12-10）：覆盖不再有到期时刻。MySQL 5.7 没有 ADD/DROP COLUMN IF EXISTS，
-- 所以先查 information_schema 再决定要不要执行 —— 与 10-platform_warzone.schema.sql 的补列同一套写法。
-- 为什么要真删而不是「留着不写」：留着的列会让人以为到期机制还在，下一个人会照着旧注释去实现
-- 「到期自动失效」，而读取侧已经不认它了 —— 那种漂移的现场是「覆盖到期了却还在生效」。
SET @drop_expire := (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'config_override'
              AND COLUMN_NAME = 'ExpireAtMs'),
    'ALTER TABLE `config_override` DROP COLUMN `ExpireAtMs`',
    'DO 0')
);
PREPARE stmt_drop_expire FROM @drop_expire;
EXECUTE stmt_drop_expire;
DEALLOCATE PREPARE stmt_drop_expire;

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
CREATE TABLE IF NOT EXISTS `config_param_publish` (  `Env`         VARCHAR(16)  NOT NULL COMMENT '环境（dev/test/prod）',
  `BatchVersion` BIGINT      NOT NULL COMMENT '本次发布的批次号：等于写进 config_param.Version 的值（GM 取 max(now, 现有最大+1)）',
  `Source`      VARCHAR(255) NOT NULL COMMENT '来源：上传的文件名，或 GM 主机上的绝对路径',
  `Digest`      CHAR(64)     NOT NULL COMMENT '快照内容的 sha256：同一份文件重复发布会得到同一个值',
  `RowsParsed`  INT          NOT NULL COMMENT '解析出的行数（含未变化行）',
  `RowsWritten` INT          NOT NULL COMMENT '实际写库行数（只写变化行，未变化的不碰 UpdatedAtMs）',
  `RowsDeleted` INT          NOT NULL DEFAULT 0 COMMENT '整表替换时删掉的行数：文件里没有、库里却有的键（2026-12-10 加）',
  `Operator`    VARCHAR(64)  NOT NULL COMMENT '操作员（GM 账号）',
  `Reason`      VARCHAR(255) NOT NULL DEFAULT '' COMMENT '为什么发布（工单号/说明）',
  `CreatedAtMs` BIGINT       NOT NULL DEFAULT 0 COMMENT '发布时刻（epoch 毫秒）',
  PRIMARY KEY (`Env`, `BatchVersion`),
  KEY `idx_config_param_publish_time` (`Env`, `CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='运营参数发布记录：GM 一键发布每次一行（导出流程不写这张表）';

-- 幂等补列（2026-12-10）：整表替换要记「删了几行」。MySQL 5.7 没有 ADD COLUMN IF NOT EXISTS，
-- 所以先查 information_schema（与 10-platform_warzone.schema.sql 的补列同一套写法）。
SET @add_rows_deleted := (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'config_param_publish'
              AND COLUMN_NAME = 'RowsDeleted'),
    'DO 0',
    'ALTER TABLE `config_param_publish` ADD COLUMN `RowsDeleted` INT NOT NULL DEFAULT 0 COMMENT ''整表替换时删掉的行数'' AFTER `RowsWritten`')
);
PREPARE stmt_add_rows_deleted FROM @add_rows_deleted;
EXECUTE stmt_add_rows_deleted;
DEALLOCATE PREPARE stmt_add_rows_deleted;

-- 读表刷库记录（2026-12-10）：GM 上传「导出后的表」（JSON 数组 + manifest）→ 整表替换目标库的表。
-- 为什么记录在 platform_config 而不是目标库：目标库由部署方维护、结构不归平台管；
-- 而「谁在什么时候把哪份文件刷进了哪张表、多少行」是平台侧的追责信息，与运营参数发布记录同库更便于对账。
CREATE TABLE IF NOT EXISTS `table_reload_log` (
  `Id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增 id：只追加的审计流水，没人按它引用业务对象',
  `Env`         VARCHAR(16)  NOT NULL COMMENT '环境（dev/test/prod）',
  `TargetTable` VARCHAR(64)  NOT NULL COMMENT '被刷新的物理表名（= 上传文件名去掉扩展名）',
  `Source`      VARCHAR(255) NOT NULL COMMENT '来源：一次上传的文件名，或 GM 主机路径',
  `Digest`      CHAR(64)     NOT NULL COMMENT '该表数据文件的 sha256',
  `RowsWritten` INT          NOT NULL COMMENT '写入行数',
  `RowsDeleted` INT          NOT NULL COMMENT '整表替换前删掉的行数（= 旧行数）',
  `Operator`    VARCHAR(64)  NOT NULL COMMENT '操作员（GM 账号）',
  `Reason`      VARCHAR(255) NOT NULL DEFAULT '' COMMENT '为什么刷（工单号/说明）',
  `CreatedAtMs` BIGINT       NOT NULL DEFAULT 0 COMMENT '刷库时刻（epoch 毫秒）',
  PRIMARY KEY (`Id`),
  KEY `idx_table_reload_time` (`Env`, `CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='读表刷库记录：GM 每次上传的每张表一行（只追加）';

-- =====================================================================
-- GM 可改的「通用配置」（2026-12-10 加）：ENV / BIZ 两类 Scope 放同一张表
--
-- 为什么两类放一张表：结构完全一样，差别只在「什么时候生效、要不要重启」——
-- 那是 Scope + RestartRequired 两列能表达的属性。拆两张表的唯一后果是多一个
-- 「这个键该放哪张」的判断点，而那正是 config_param / config_override 并存时的病根。
--
-- 分层与硬边界的唯一出处：docs/reference/config-strategy.md §9.3（必读，改这里之前先看）。
--   活动运行参数（一活动可多张宽表）→ 走 /api/gm/table-reload 整表替换，不进本表；
--   凡「连库之前就要用」的项（日志初始级别、连接串、口令、超时、端口）一律不进库。
--
-- 为什么有 ValueType：DEBUG=tru 被 Boolean.parseBoolean 静默变成 false，
--   表现为「以为开了、其实没开」。写入时按它校验并拒绝。
--
-- 为什么有 RestartRequired：ENV 类里「改了要重启」与「改了立刻生效」混在一起，
--   靠代码猜必然出现「点了保存以为生效了」。GM 页面要把它显示出来。
--
-- 幂等：CREATE TABLE IF NOT EXISTS，可以重复执行。
-- =====================================================================

CREATE TABLE IF NOT EXISTS `app_config` (
  `Env`             VARCHAR(16)  NOT NULL COMMENT '环境（dev/test/prod）',
  `Scope`           VARCHAR(8)   NOT NULL COMMENT 'ENV = 环境配置（启动期读，可能要重启）；BIZ = 业务通用（周期刷新）',
  `GroupName`       VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '命名空间：debug / item / activity …；空串 = 全局',
  `AppKey`          VARCHAR(128) NOT NULL COMMENT '键',
  `AppValue`        TEXT         NOT NULL COMMENT '值（字符串；类型由 ValueType 声明）',
  `ValueType`       VARCHAR(16)  NOT NULL DEFAULT 'STRING' COMMENT 'STRING/INT/LONG/BOOL：写入时按它校验',
  `RestartRequired` TINYINT      NOT NULL DEFAULT 0 COMMENT '1 = 改了必须重启才生效（ENV 类常见）',
  `UpdatedBy`       VARCHAR(64)  NOT NULL COMMENT '谁改的（GM 账号或 export）',
  `Reason`          VARCHAR(255) NOT NULL DEFAULT '' COMMENT '为什么改（工单号/说明）',
  `UpdatedAtMs`     BIGINT       NOT NULL DEFAULT 0 COMMENT '写入时刻（epoch 毫秒）',
  `Version`         BIGINT       NOT NULL DEFAULT 0 COMMENT '批次号：整批发布一个号；单键改也分配一个号',
  PRIMARY KEY (`Env`, `Scope`, `GroupName`, `AppKey`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='GM 可改的通用配置：ENV（环境）/ BIZ（业务），结构与边界见 config-strategy §9.3';

-- 版本行：让「周期刷新」从「每 30 秒读全表」降到「每 30 秒读一行」。
-- 写侧在同一个事务里 Version = Version + 1；读侧变了才拉全量。
-- 附带收益：版本号可以直接对账（GM 应答带 configVersion=N，游戏服 reload 后回报自己的版本号）。
CREATE TABLE IF NOT EXISTS `app_config_version` (
  `Env`         VARCHAR(16) NOT NULL COMMENT '环境',
  `Version`     BIGINT      NOT NULL DEFAULT 0 COMMENT '单调递增；每次写 app_config 都 +1（同一事务）',
  `UpdatedAtMs` BIGINT      NOT NULL DEFAULT 0 COMMENT '最近一次 +1 的时刻',
  PRIMARY KEY (`Env`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='通用配置的版本行：轮询只读这一行，变了才拉全量';

-- 整批发布记录（谁/从哪个文件/哪一批/写了几行删了几行）。
-- 单键改也写一行（Source='gm:single'），这样「谁在哪一批改的」始终是一条链。
CREATE TABLE IF NOT EXISTS `app_config_publish` (
  `Env`          VARCHAR(16)  NOT NULL COMMENT '环境',
  `BatchVersion` BIGINT       NOT NULL COMMENT '批次号：等于写进 app_config.Version 的值',
  `Source`       VARCHAR(255) NOT NULL COMMENT '来源：上传文件名 / GM 主机路径 / gm:single',
  `Digest`       CHAR(64)     NOT NULL COMMENT '内容 sha256（单键改时是该键内容的摘要，便于对账）',
  `RowsParsed`   INT          NOT NULL DEFAULT 0 COMMENT '解析出的行数（单键改为 1）',
  `RowsWritten`  INT          NOT NULL DEFAULT 0 COMMENT '写入行数',
  `RowsDeleted`  INT          NOT NULL DEFAULT 0 COMMENT '删除行数（整表替换时清掉的旧键）',
  `Operator`     VARCHAR(64)  NOT NULL COMMENT '操作员',
  `Reason`       VARCHAR(255) NOT NULL DEFAULT '' COMMENT '为什么改',
  `CreatedAtMs`  BIGINT       NOT NULL DEFAULT 0 COMMENT '时刻（epoch 毫秒）',
  PRIMARY KEY (`Env`, `BatchVersion`),
  KEY `idx_app_config_publish_time` (`Env`, `CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin
  COMMENT='通用配置的变更记录：整批发布与单键改都写一行（只追加）';

-- 校验 SQL（部署后跑一次；第 1 条应为 0 行）--   1) 同一键出现多条生效覆盖 —— 说明 GM 写入路径漏了「先把旧的置 0」：
--      SELECT Env, TableName, ParamKey, COUNT(*) AS ActiveCount
--        FROM config_override WHERE IsActive = 1
--       GROUP BY Env, TableName, ParamKey HAVING COUNT(*) > 1;
--   2) 当前所有生效覆盖 —— 覆盖不会自动到期（2026-12-10 起），「忘了撤销」是唯一的残留风险，
--      所以升级/换班时跑这一条，把「从没被撤销、活了很久」的几条挑出来确认：
--      SELECT Id, Env, TableName, ParamKey, ParamValue, Operator, Reason, CreatedAtMs,
--             TIMESTAMPDIFF(DAY, FROM_UNIXTIME(CreatedAtMs / 1000), NOW()) AS AgeDays
--        FROM config_override WHERE IsActive = 1
--       ORDER BY CreatedAtMs;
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
