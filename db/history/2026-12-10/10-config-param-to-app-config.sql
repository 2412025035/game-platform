-- =====================================================================
-- 旧运营参数三表 → app_config(BIZ)（2026-12-10）
--
-- 这段脚本 不在 game-platform/db/schema/ 里，任何自动化流程都不执行它 ——
-- 它要人看一遍预览结果再执行，而且执行时机与「游戏服什么时候切到新读侧」绑定。
--
-- 迁的是什么（背景，决定为什么必须迁）：
--   旧读侧是「config_param(base) + config_override(覆盖) 两层，读时 override ?? base」。
--   新读侧只有 app_config 一层，且只取 Scope='BIZ'（见 docs/reference/config-strategy.md §9.3）。
--   游戏服一起到新读侧，而表里还没有数据 —— 表现是「所有键都回默认值」，
--   日志里只有一行 keys=0。所以本脚本是切换的前置条件，不是可选的清理。
--
-- 映射规则：
--   config_param(Env, TableName, ParamKey, ParamValue)
--     → app_config(Env, Scope='BIZ', GroupName=TableName, AppKey=ParamKey,
--                  AppValue=ParamValue, ValueType='STRING', RestartRequired=0,
--                  UpdatedBy='migration:config_param', Reason='旧 config_param 迁移')
--   config_override(IsActive=1 的行)
--     → 同一个键，AppValue=覆盖值，UpdatedBy=Operator（保留真实改动人）,
--       Reason=原 Reason, UpdatedAtMs=CreatedAtMs
--   先 base 后覆盖：覆盖在同一批里后写，因此它的值赢 —— 与旧读侧的 override ?? base 等价。
--   已撤销的覆盖（IsActive=0）不迁：它们本来就不生效。
--
-- 幂等性：两条 INSERT 都带「只覆盖仍由迁移拥有的行」的守卫
--   （UpdatedBy LIKE 'migration:%'）。所以重跑不会把 GM 上线后改过的值改回去；
--   而迁移自己的行可以被重跑修正。这条守卫是有代价的：如果 GM 改过值之后你又想
--   「再迁一次把旧表的数据带过来」，改过的那些键不会被带 —— 那是对的（GM 的值更新）。
--
-- 执行步骤（一次一个环境）：
--   1) 改下面的 @env；
--   2) 先跑 §1 的预览，确认行数与「生效覆盖条数」和预期一致；
--   3) 跑 §2 的搬迁；
--   4) 跑 §3 的校验（每条都给了期望结果）；
--   5) 让游戏服切到新读侧并 reload：`reload.config(params=true)`，
--      应答里 params keys=N 应等于 §3-2 的行数；对不上就是没刷到。
--   6) 观察一个发布周期（30 秒 × 2）后再执行 §4 的 DROP（可选但推荐：留着的旧表
--      会让人以为覆盖机制还在，而这正是本次要消掉的两层结构）。
-- =====================================================================

SET @env := 'dev';
SET @now := CAST(UNIX_TIMESTAMP() * 1000 AS UNSIGNED);

-- ---------------------------------------------------------------------
-- §1 预览：先看清楚要迁多少行（这是人做决定的地方，不要跳过）
-- ---------------------------------------------------------------------

-- 1-1 旧 base 有多少行（= 迁移后 BIZ 行的下限）
SELECT 'config_param' AS src, COUNT(*) AS rows_to_migrate
  FROM `config_param` WHERE `Env` = @env;

-- 1-2 当前生效的覆盖有多少条（会盖在 base 之上；这些行的 Operator 会被保留）
SELECT 'config_override(active)' AS src, COUNT(*) AS rows_to_migrate
  FROM `config_override` WHERE `Env` = @env AND `IsActive` = 1;

-- 1-3 只在覆盖里、base 里没有的键（旧读侧能读到，迁移后仍然要有）
SELECT o.`TableName`, o.`ParamKey`, o.`ParamValue`
  FROM `config_override` o
  LEFT JOIN `config_param` b
    ON b.`Env` = o.`Env` AND b.`TableName` = o.`TableName` AND b.`ParamKey` = o.`ParamKey`
 WHERE o.`Env` = @env AND o.`IsActive` = 1 AND b.`ParamKey` IS NULL;

-- 1-4 目标表里已有哪些键（重跑时用来看「上一次迁到哪了」）
SELECT COUNT(*) AS existing_biz_rows
  FROM `app_config` WHERE `Env` = @env AND `Scope` = 'BIZ';

-- ---------------------------------------------------------------------
-- §2 搬迁
-- ---------------------------------------------------------------------

-- 2-1 把版本行 +1（先加，再读回来当批次号：这样 app_config.Version 与
--     app_config_version.Version 是同一个值，读侧按版本号对账才对得上）
INSERT INTO `app_config_version` (`Env`, `Version`, `UpdatedAtMs`)
VALUES (@env, 1, @now)
ON DUPLICATE KEY UPDATE `Version` = `Version` + 1, `UpdatedAtMs` = @now;

SET @batch := (SELECT `Version` FROM `app_config_version` WHERE `Env` = @env);

-- 2-2 base → app_config(BIZ)
INSERT INTO `app_config`
  (`Env`, `Scope`, `GroupName`, `AppKey`, `AppValue`, `ValueType`,
   `RestartRequired`, `UpdatedBy`, `Reason`, `UpdatedAtMs`, `Version`)
SELECT p.`Env`, 'BIZ', p.`TableName`, p.`ParamKey`, p.`ParamValue`, 'STRING',
       0, 'migration:config_param', '旧 config_param 迁移', @now, @batch
  FROM `config_param` p
 WHERE p.`Env` = @env
ON DUPLICATE KEY UPDATE
  `AppValue` = IF(`app_config`.`UpdatedBy` LIKE 'migration:%', VALUES(`AppValue`), `app_config`.`AppValue`),
  `UpdatedAtMs` = IF(`app_config`.`UpdatedBy` LIKE 'migration:%', VALUES(`UpdatedAtMs`), `app_config`.`UpdatedAtMs`),
  `Version` = IF(`app_config`.`UpdatedBy` LIKE 'migration:%', VALUES(`Version`), `app_config`.`Version`);

-- 2-3 生效覆盖 → 同一个键（覆盖 base 的值，保留真实操作员作为 UpdatedBy）
--     只在覆盖里、base 里没有的键也走这条路（INSERT 分支）。
--
--     注意赋值顺序：MySQL 的 ON DUPLICATE KEY UPDATE 按书写顺序求值，后面的表达式能看见
--     前面刚赋的值。所以 UpdatedBy 必须放在最后 —— 一旦它被改成真实操作员，
--     后面几条 `IF(UpdatedBy LIKE 'migration:%')` 就会判成 false，Reason/Version 全都不更新。
INSERT INTO `app_config`
  (`Env`, `Scope`, `GroupName`, `AppKey`, `AppValue`, `ValueType`,
   `RestartRequired`, `UpdatedBy`, `Reason`, `UpdatedAtMs`, `Version`)
SELECT o.`Env`, 'BIZ', o.`TableName`, o.`ParamKey`, o.`ParamValue`, 'STRING',
       0, o.`Operator`, o.`Reason`, o.`CreatedAtMs`, @batch
  FROM `config_override` o
 WHERE o.`Env` = @env AND o.`IsActive` = 1
ON DUPLICATE KEY UPDATE
  -- 迁移自己的行、或旧 base 迁过来的行（UpdatedBy='migration:...'）都可以被覆盖改写；
  -- 已经是某个真实操作员改过的行不动 —— 那是迁移之后的新决定。
  `AppValue` = IF(`app_config`.`UpdatedBy` LIKE 'migration:%', VALUES(`AppValue`), `app_config`.`AppValue`),
  `Reason` = IF(`app_config`.`UpdatedBy` LIKE 'migration:%', VALUES(`Reason`), `app_config`.`Reason`),
  `UpdatedAtMs` = IF(`app_config`.`UpdatedBy` LIKE 'migration:%', VALUES(`UpdatedAtMs`), `app_config`.`UpdatedAtMs`),
  `Version` = IF(`app_config`.`UpdatedBy` LIKE 'migration:%', VALUES(`Version`), `app_config`.`Version`),
  `UpdatedBy` = IF(`app_config`.`UpdatedBy` LIKE 'migration:%', VALUES(`UpdatedBy`), `app_config`.`UpdatedBy`);

-- 2-4 留一行发布记录（谁迁的、从哪来、写了多少）
INSERT INTO `app_config_publish`
  (`Env`, `BatchVersion`, `Source`, `Digest`, `RowsParsed`, `RowsWritten`, `RowsDeleted`,
   `Operator`, `Reason`, `CreatedAtMs`)
SELECT @env, @batch,
       'migration:config_param+config_override',
       SHA2(CONCAT('config_param:', (SELECT COUNT(*) FROM `config_param` WHERE `Env` = @env),
                   ';config_override:', (SELECT COUNT(*) FROM `config_override`
                                          WHERE `Env` = @env AND `IsActive` = 1)), 256),
       (SELECT COUNT(*) FROM `config_param` WHERE `Env` = @env),
       (SELECT COUNT(*) FROM `app_config` WHERE `Env` = @env AND `Scope` = 'BIZ'
                            AND `Version` = @batch),
       0,
       'migration',
       '旧运营参数三表并入 app_config（Scope=BIZ）',
       @now
ON DUPLICATE KEY UPDATE `CreatedAtMs` = VALUES(`CreatedAtMs`);

-- ---------------------------------------------------------------------
-- §3 校验（期望结果写在每条后面；这三条就是「迁对了」的判据）
-- ---------------------------------------------------------------------

-- 3-1 base 里的每个键在 app_config 里都有（期望 0 行）：
--     SELECT p.TableName, p.ParamKey
--       FROM config_param p
--       LEFT JOIN app_config a ON a.Env = p.Env AND a.Scope = 'BIZ'
--                             AND a.GroupName = p.TableName AND a.AppKey = p.ParamKey
--      WHERE p.Env = @env AND a.AppKey IS NULL;

-- 3-2 生效覆盖的每个键，值已经是覆盖值（期望 0 行）：
--     SELECT o.TableName, o.ParamKey, o.ParamValue
--       FROM config_override o
--       LEFT JOIN app_config a ON a.Env = o.Env AND a.Scope = 'BIZ'
--                             AND a.GroupName = o.TableName AND a.AppKey = o.ParamKey
--      WHERE o.Env = @env AND o.IsActive = 1
--        AND (a.AppKey IS NULL OR a.AppValue <> o.ParamValue);

-- 3-3 迁移后的 BIZ 行数 = base 行数 + 只在覆盖里出现的行数
--     （两个集合的并集；期望两边相等）：
--     SELECT (SELECT COUNT(*) FROM app_config WHERE Env = @env AND Scope = 'BIZ') AS migrated,
--            (SELECT COUNT(*) FROM (
--               SELECT TableName, ParamKey FROM config_param WHERE Env = @env
--               UNION
--               SELECT TableName, ParamKey FROM config_override
--                WHERE Env = @env AND IsActive = 1) u) AS expected;

-- 3-4 空 group 检查（BIZ 的 GroupName 是参数读法的「表名」，空串会被读侧改名成 global，
--     迁移不会产生空表名，但手工插过数据的库要查一下；期望 0 行）：
--     SELECT Env, AppKey, AppValue FROM app_config
--      WHERE Env = @env AND Scope = 'BIZ' AND GroupName = '';

-- ---------------------------------------------------------------------
-- §4 收尾：确认新读侧连续两个周期都读到 keys=N 之后，再删旧表
--
-- 为什么建议删：留着 config_override 会让人以为「覆盖」这套机制还在 ——
-- 下一个接手的人会照着它去实现「临时改一个值、到期自动恢复」，
-- 而读侧早就不认它了，那种漂移的现场是「改了覆盖，线上没变」。
--
-- 删之前先改名留观（万一要对比数据，改名比删掉容易回滚）：
--   RENAME TABLE `config_param` TO `zz_dropped_config_param`,
--                `config_override` TO `zz_dropped_config_override`;
-- 观察一周后再真删：
--   -- DROP TABLE IF EXISTS `config_param`;
--   -- DROP TABLE IF EXISTS `config_override`;
-- ---------------------------------------------------------------------
