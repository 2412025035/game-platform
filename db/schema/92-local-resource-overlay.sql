-- =====================================================================
-- 92-local-resource-overlay.sql —— 资源库的「本地取值」
--
-- 分工：`05-resource-schema.sql` 建结构（交付物），本文件只灌**本地开发**用的值。
-- 文件名排在最末（`92-` > `90-`），所以它在全部建表脚本之后执行，可以假设表已存在。
--
-- 本文件**不含任何 DDL**（2026-12-02，Stage 5 A5）：
--   * 旧 `HostPort4MainServer` / `HostPort4MainApp` 已从结构里删除（A1：归属改看 NodeId）；
--   * 旧 `UserDbRegexNames` / `UserIdRanges` 已从结构里删除（A2：玩家库按 `user_z<区号>` 推导）；
--   * `NodeId` / `UserDbAlias` 直接写在 `05-` 的 CREATE 里。
-- 以前那种「先删列再插数据」的顺序补丁不再需要 —— 结构只有一处。
--
-- 全部语句可重复执行（`ON DUPLICATE KEY UPDATE`），且**只依赖 05- 建出来的表**：
-- 不再假设外部迁移链灌过基线数据（A5 之前这里是一串 `UPDATE ... WHERE AliasName=...`，
-- 表是空的时候一条都不命中，而现象是「服务起来了、连不上库」）。
--
-- 口令：`PhysicalDbSource` 的账号由 `LocalResourceDbInitializer` 从**仓库外** properties 填入，
-- 本文件只写占位符。仓库里不出现任何口令（规则 §八）。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 1) 连接池与库组（`ResourceDbConfigLoader` 读这三类键）
--    * `availableDbGroups` 决定哪些库组可用；
--    * `db` 作用域给出 URL 模板 / 驱动 / 账号级别；
--    * `connPool` 作用域给出建池实现（本工程固定 `own` = data-support 的 HikariCP 装配）。
--    `driver` 留空：交给 JDBC 4 按 URL 自动发现（本机 classpath 上是 MariaDB Connector/J）。
--    URL 必须带 `permitMysqlScheme=true`，否则 MariaDB 3.x 拒收 `jdbc:mysql:` 前缀。
-- ---------------------------------------------------------------------
INSERT INTO `resourceconf` (`ConfType`, `ConfScopes`, `AppScopes`, `ConfKey`, `ConfValue`, `Description`) VALUES
  ('dbGroup', '%', '%', 'availableDbGroups',
   'resource,config,account,user,userlog,zone,zonelog,warzone,channel,battle,gm,gmlog,stat,sdk,userzone',
   '可用的库组（逗号分隔；与 logicdbsource 的 GroupName 对应）'),
  ('dbGroup', '%', '%', 'dbGroupClassName',
   'com.zyd.game.gameserver.db.runtime.SingleDbGroup',
   '库组算法：本地每个库组只登记一个库，用 SingleDbGroup（按类名后缀分派，见 DbSelector）'),
  ('db', '%', '%', 'driver', '', 'JDBC 驱动类名；空 = 由 JDBC 4 自动发现'),
  ('db', '%', '%', 'url',
   'jdbc:mysql://${IP}:${Port}/?useSSL=false&allowPublicKeyRetrieval=true&permitMysqlScheme=true&characterEncoding=utf8&serverTimezone=UTC',
   '连接串模板；${IP}/${Port} 由 PhysicalDbSource 替换'),
  ('db', '%', '%', 'accountLevel', '2', '使用哪一档账号（1..3）'),
  ('db', '%', '%', 'cipherPwd', 'false', 'PhysicalDbSource 里的口令是否加密'),
  ('db', '%', '%', 'enableMasterSlave', 'false', '本地不做主从'),
  ('db', '%', '%', 'enableJdbcMonitor', 'false', 'P6Spy 监控；本地关闭（jar 不在 classpath）'),
  ('db', '%', '%', 'enableDbMonitor', 'false', 'SQL 监控；本地关闭'),
  ('connPool', '%/%/%', '%', 'connPoolClassName', 'own', '建池实现；`own` = data-support 的 HikariCP 装配'),
  ('connPool', '%/%/%', '%', 'connPoolProperties', 'connPool', '这一行的值本身是 confType 名（再查一次取属性）')
ON DUPLICATE KEY UPDATE `ConfValue` = VALUES(`ConfValue`), `Description` = VALUES(`Description`);

-- ---------------------------------------------------------------------
-- 2) 物理库（本机 MySQL）与逻辑库（别名 → 库组 → 物理库）
--    `AccountLevel*` 先写占位：初始化工具会用仓库外 properties 覆盖成真实账号。
-- ---------------------------------------------------------------------
INSERT INTO `physicaldbsource` (`Name`, `IP`, `Port`, `AccountLevel1`, `AccountLevel2`, `AccountLevel3`)
VALUES ('rds001', '127.0.0.1', 3306, 'PLACEHOLDER/PLACEHOLDER', 'PLACEHOLDER/PLACEHOLDER', 'PLACEHOLDER/PLACEHOLDER')
ON DUPLICATE KEY UPDATE `IP` = VALUES(`IP`), `Port` = VALUES(`Port`);

INSERT INTO `logicdbsource` (`AliasName`, `RealName`, `GroupName`, `PhysicalDbs`) VALUES
  ('resource',    'resource', 'resource', 'rds001'),
  ('config',      'config',   'config',   'rds001'),
  ('account_0_0', 'account',  'account',  'rds001'),
  ('user_0_0',    'user',     'user',     'rds001'),
  -- user_z18 单独一组：本地所有库组都用 SingleDbGroup（只允许一个库），
  -- 而 18 服的玩家分片库 user_z18 与 user_0_0 是两个库。按别名仍可解析
  -- （DbManager.getDb("user_z18") 走全量别名表，不依赖组归属）。
  ('user_z18',    'user_z18', 'userzone', 'rds001'),
  ('userlog_0_0', 'userlog',  'userlog',  'rds001'),
  ('zone_0',      'zone',     'zone',     'rds001'),
  ('zonelog_0',   'zonelog',  'zonelog',  'rds001'),
  ('warzone',     'warzone',  'warzone',  'rds001'),
  ('channel',     'channel',  'channel',  'rds001'),
  ('battle',      'battle',   'battle',   'rds001'),
  ('gm',          'gm',       'gm',       'rds001'),
  ('gmlog',       'gmlog',    'gmlog',    'rds001'),
  ('stat',        'stat',     'stat',     'rds001'),
  ('sdk_0',       'sdk_0',    'sdk',      'rds001')
ON DUPLICATE KEY UPDATE
  `RealName` = VALUES(`RealName`), `GroupName` = VALUES(`GroupName`), `PhysicalDbs` = VALUES(`PhysicalDbs`);

-- 这几个库在 `90-external-schema-mirror.sql` 里没有（那份只覆盖 platform 读写的表），
-- 但基线配置把它们放进了 availableDbGroups。空库即可：真的被查询时会以
-- 「表不存在」响亮失败，而不是静默拿到错的数据。
CREATE DATABASE IF NOT EXISTS `gm`     DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `gmlog`  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `battle` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `stat`   DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `sdk_0`  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;

-- 本地玩家分片库（2026-12-03 加）：玩家资产（user_item / user_item_ledger /
-- user_item_command / gm_mail）只落这里，结构由 20-player-schema.sql 给出。
-- 不再建 platform_item / platform_mail —— 那是按功能拆库，与「玩家数据按 userId 归属」冲突。
-- 18 服默认命名就是 user_z18（见 UserDbRouteTable#defaultAlias），这里把它显式登记成逻辑库，
-- 让 zone-prefix 路由在本地真的走得通（而不是只在单测里存在）。
CREATE DATABASE IF NOT EXISTS `user_z18` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;

-- ---------------------------------------------------------------------
-- 3) Redis：本机只起一个实例，六个用途别名都指向它
--    `Urls` 只支持单地址（RedisConfigLoader 对多地址直接抛）。
--    `redisresourceconf` 必须给全连接池参数，缺一个就启动期失败（那是期望的响亮失败）。
-- ---------------------------------------------------------------------
INSERT INTO `redissource` (`AliasName`, `Urls`, `IsUsing`) VALUES
  ('session', '127.0.0.1:6379', 1),
  ('counter', '127.0.0.1:6379', 1),
  ('cache',   '127.0.0.1:6379', 1),
  ('rank',    '127.0.0.1:6379', 1),
  ('map',     '127.0.0.1:6379', 1),
  ('battle',  '127.0.0.1:6379', 1)
ON DUPLICATE KEY UPDATE `Urls` = VALUES(`Urls`), `IsUsing` = VALUES(`IsUsing`);

INSERT INTO `redisresourceconf` (`ConfType`, `ConfScopes`, `AppScopes`, `ConfKey`, `ConfValue`, `Description`) VALUES
  ('redisSource', '%', '%', 'Source', 'session,counter,cache,rank,map,battle', '可使用的节点类型'),
  ('connPool', '%/%', '%', 'MaxTotal', '100', '连接池最大值'),
  ('connPool', '%/%', '%', 'MaxIdle', '600', '最大空闲时间（秒）'),
  ('connPool', '%/%', '%', 'MaxWaitMillis', '8000', '取连接等待超时（毫秒）'),
  ('connPool', '%/%', '%', 'ConnectionTimeout', '4000', '建连超时（毫秒）'),
  ('connPool', '%/%', '%', 'SoTimeout', '4000', '读写超时（毫秒）'),
  ('connPool', '%/%', '%', 'IsTestOnBorrow', 'false', '取连接时测活'),
  ('connPool', '%/%', '%', 'IsStartReadFromSlave', 'false', '当前实现不支持从库读')
ON DUPLICATE KEY UPDATE `ConfValue` = VALUES(`ConfValue`), `Description` = VALUES(`Description`);

-- ---------------------------------------------------------------------
-- 4) 节点目录与本地区服
--    本机只有一个节点（nodeId=1）。`TcpHostPort` 要与 msWorkspaceConfig.xml 的
--    `Host` + `TCPSeverPort` 一致，客户端才连得上；`PeerHostPort` 是进程间互调端口，
--    两者必须分开（混用会把客户端流量引到互调端点）。
-- ---------------------------------------------------------------------
INSERT INTO `nodeconfig` (`NodeId`, `TcpHostPort`, `PeerHostPort`, `Description`)
VALUES (1, '127.0.0.1:61234', '127.0.0.1:61235', '本地开发节点')
ON DUPLICATE KEY UPDATE
  `TcpHostPort` = VALUES(`TcpHostPort`),
  `PeerHostPort` = VALUES(`PeerHostPort`),
  `Description` = VALUES(`Description`);

-- 合服单元 18：区服库 `zone`、归属节点 1、六个 Redis 用途。
-- `NodeId` 直接写 1（结构里已有这一列，不需要再回填）。
INSERT INTO `zoneresource` (`ZoneResourceId`, `NodeId`, `ZoneDbName`, `RedisNodeNames`, `Description`)
VALUES (18, 1, 'zone', 'session,counter,cache,rank,map,battle', '本地开发用合服单元')
ON DUPLICATE KEY UPDATE
  `NodeId` = VALUES(`NodeId`),
  `ZoneDbName` = VALUES(`ZoneDbName`),
  `RedisNodeNames` = VALUES(`RedisNodeNames`),
  `Description` = VALUES(`Description`);

-- 区服 18：一个「已开服、长期有效」的配置。
-- 时间列不能用默认值糊过去（`DisplayStart/End`、`RunStart/End` 参与「区服是否可进」的判定）。
-- `UserDbAlias = 'user_z18'`：玩家资产（物品 / 邮箱）落这个分片库。
-- 填的是 **LogicDbSource 的 AliasName**，不是 RealName —— `DbManager` 按别名取库。
-- 18 服的默认命名就是 user_z18；这里显式写出来，避免「默认推导」与「本地实际库名」两套说法。
-- 注意：`user_0_0`（RealName=user）仍是外部玩家库，存 userdata / account2zone 等外部表；
-- 玩家资产表**不要**建到 `user` 里（那是借来的库，见 .github/copilot-instructions.md §八）。
INSERT INTO `zoneconfig`
  (`ZoneId`, `Name`, `ZoneDisplayId`, `ZoneResourceId`, `OpenDateTime`, `IsUsing`,
   `EnableLimitRegister`, `CurRegisterCount`, `CurRechargeUserCount`, `CurAllRechargeUserCount`,
   `MaxRegisterCount`, `MaxOnlineCount`,
   `DisplayStartDateTime`, `DisplayEndDateTime`, `RunStartDateTime`, `RunEndDateTime`,
   `StateExpression`, `MarkExpression`, `Tags`, `BatchId`, `UserDbAlias`)
VALUES
  (18, 'local-18', 18, 18, '2020-01-01 00:00:00', 1,
   0, 0, 0, 0, 1000000, 100000,
   '2020-01-01 00:00:00', '2099-12-31 23:59:59', '2020-01-01 00:00:00', '2099-12-31 23:59:59',
   '', '', '', 0, 'user_z18')
ON DUPLICATE KEY UPDATE
  `ZoneResourceId` = VALUES(`ZoneResourceId`),
  `IsUsing` = VALUES(`IsUsing`),
  `DisplayStartDateTime` = VALUES(`DisplayStartDateTime`),
  `DisplayEndDateTime` = VALUES(`DisplayEndDateTime`),
  `RunStartDateTime` = VALUES(`RunStartDateTime`),
  `RunEndDateTime` = VALUES(`RunEndDateTime`),
  `UserDbAlias` = VALUES(`UserDbAlias`);

-- ---------------------------------------------------------------------
-- 5) 发号器
--    玩家 id 已改由 `zone_user_seq`（资源库，见 05-resource-schema.sql）按
--    originZoneId * 10_000_000 + seq 发放，旧的 `user4zone18`（6 位号）已退役，
--    这里不再种它的行 —— 留着会让「谁在给玩家发号」有两种说法。
-- ---------------------------------------------------------------------
INSERT INTO `idgenerator` (`Name`, `InitId`, `MaxId`, `Step`, `NextId`, `Description`)
VALUES ('AccountIdGenerator', 1000, 10000000, 10, 1000, 'AccountId 生成器（本地）')
ON DUPLICATE KEY UPDATE `Description` = VALUES(`Description`);

-- ---------------------------------------------------------------------
-- 6) 公共配置
--    `CommonConfigCache` 对「没有默认值」的键是**严格**的：读不到就抛
--    `<CommonConfigCache> 配置里没有键「X」`，登录直接回 `resultConst=2003`。
--    这里只补 `CommonConfigKeys` 里被代码真正读取的键，值取「不启用任何可选功能」的中性值。
--    键名必须逐字节一致（大小写混用是既有事实，不要「顺手统一」）。
-- ---------------------------------------------------------------------
INSERT INTO `commonconfig` (`Name`, `Value`) VALUES
  ('envName', 'dev'),
  ('enableMemoryDb', 'false'),
  ('mainServerEventMonitorSampleInternal', '-1'),
  ('needPreventAddictionPackageIds', ''),
  ('IdCardValidatorURL', ''),
  ('IdCardValidatorAppCode', ''),
  ('UseIdCardValidator', 'false'),
  ('gameId', '1'),
  ('defaultEnv', '1'),
  ('defaultPackageVersion', '1.0'),
  ('EnableAddictionManager', 'false'),
  ('wechatClientVersion', ''),
  ('disableLoginZone', ''),
  ('enableLimitLogin', 'false'),
  ('accountIdWhiteList', ''),
  ('ipWhiteList', '')
ON DUPLICATE KEY UPDATE `Value` = VALUES(`Value`);
