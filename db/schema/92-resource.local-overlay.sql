-- =====================================================================
-- 92-resource.local-overlay.sql —— 资源库的「本地取值」
--
-- 分工：`05-resource.schema.sql` 建结构（交付物），本文件只灌**本地开发**用的值。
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
--    * `connPool` 作用域给出建池实现（本工程固定 `own` = data-support 的 HikariCP 装配）。--    `driver` 留空：交给 JDBC 4 按 URL 自动发现（本机 classpath 上是 MariaDB Connector/J）。
--    URL 必须带 `permitMysqlScheme=true`，否则 MariaDB 3.x 拒收 `jdbc:mysql:` 前缀。
-- ---------------------------------------------------------------------
INSERT INTO `resourceconf` (`ConfType`, `ConfScopes`, `AppScopes`, `ConfKey`, `ConfValue`, `Description`) VALUES
  ('dbGroup', '%', '%', 'availableDbGroups',
   'resource,config,account,user,userlog,zone,zonelog,warzone,channel,battle,gm,gmlog,stat,sdk,userzone,zoneunit',
   '可用的库组（逗号分隔；与 logicdbsource 的 GroupName 对应）'),
  -- 默认库组算法不在这里写：没配时用 ResourceDbConfigLoader.DEFAULT_DB_GROUP_CLASS
  -- （同为 SingleDbGroup，按类名后缀分派，见 DbSelector）。
  -- 下面六个组**不改**生产契约的算法，只把参数调成本地单库能跑的形状：
  --   * user / account / userlog 生产上是 IdSegmentHashDbGroup（先分段再哈希）。
  --     本地只登记一个库（user_0_0 这类 `组名_index_hash` 命名），所以把 hashDivisor 设成 1：
  --     hash 恒为 0，全部 id 都落 _0_0；availableIdRanges 覆盖本地用到的 id（1..999999）。
  --   * zone / zonelog / sdk 生产上是 IdSingleDbGroup（按 id 选一个库），本地库名 zone_0 正好是
  --     `组名_index`，index=0，所以 id=1 能选到。
  -- 为什么不在本地一律改成 SingleDbGroup：`ResourceDbConfigLoaderTest` 断言「user 组必须是
  -- IdSegmentHashDbGroup、zone 组必须是 IdSingleDbGroup」——那是**生产契约**（部署方资源库的形态），
  -- 本地基线把它改掉等于把那条守卫作废（2026-12-03 实测：改成 SingleDbGroup 后该用例立刻红）。
  ('dbGroup', 'user', '%', 'dbGroupClassName',
   'com.zyd.game.gameserver.db.runtime.IdSegmentHashDbGroup', '生产契约；本地参数见下面三行'),
  ('dbGroup', 'user', '%', 'segmentedStep', '1000000', '每段 100 万个 id'),
  ('dbGroup', 'user', '%', 'hashDivisor', '1', '本地只有一个库 → hash 恒为 0'),
  ('dbGroup', 'user', '%', 'availableIdRanges', '1-999999', '本地测试 id 都在这段里'),
  ('dbGroup', 'account', '%', 'dbGroupClassName',
   'com.zyd.game.gameserver.db.runtime.IdSegmentHashDbGroup', '生产契约；本地参数同 user 组'),
  ('dbGroup', 'account', '%', 'segmentedStep', '1000000', '每段 100 万个 id'),
  ('dbGroup', 'account', '%', 'hashDivisor', '1', '本地只有一个库 → hash 恒为 0'),
  ('dbGroup', 'account', '%', 'availableIdRanges', '1-999999', '本地测试 id 都在这段里'),
  ('dbGroup', 'userlog', '%', 'dbGroupClassName',
   'com.zyd.game.gameserver.db.runtime.IdSegmentHashDbGroup', '生产契约；本地参数同 user 组'),
  -- userlog 不能用 user 组那套参数：分片键是**按区号编码的玩家 id**
  -- （originZoneId * 10_000_000 + seq，18 服从 180000001 起），远超 1-999999 的区段，
  -- 若照抄 user 组，本地 18 服的玩家日志会因「分片键不在可用区段内」被整条丢弃。
  -- 本地只有一个库 userlog_0_0，所以把分段拉大到覆盖全部合法 id：
  -- index = id / segmentedStep = 0、hash = id % segmentedStep % 1 = 0，恒落 userlog_0_0。
  ('dbGroup', 'userlog', '%', 'segmentedStep', '1000000000', '本地单库：所有 id 都归到分段 0'),
  ('dbGroup', 'userlog', '%', 'hashDivisor', '1', '本地只有一个库 → hash 恒为 0'),
  ('dbGroup', 'userlog', '%', 'availableIdRanges', '1-999999999',
   '覆盖 zone*1e7+seq 的玩家 id（最大区号 9 亿时仍小于 1e10）'),
  ('dbGroup', 'zone', '%', 'dbGroupClassName',
   'com.zyd.game.gameserver.db.runtime.IdSingleDbGroup', '生产契约；库名 zone_0 → index=0'),
  ('dbGroup', 'zonelog', '%', 'dbGroupClassName',
   'com.zyd.game.gameserver.db.runtime.IdSingleDbGroup', '生产契约；库名 zonelog_0 → index=0'),
  ('dbGroup', 'sdk', '%', 'dbGroupClassName',
   'com.zyd.game.gameserver.db.runtime.IdSingleDbGroup', '生产契约；库名 sdk_0 → index=0'),
  ('db', '%', '%', 'driver', '', 'JDBC 驱动类名；空 = 由 JDBC 4 自动发现'),
  ('db', '%', '%', 'url',
   'jdbc:mysql://${IP}:${Port}/?useSSL=false&allowPublicKeyRetrieval=true&permitMysqlScheme=true&characterEncoding=utf8&serverTimezone=UTC',
   '连接串模板；${IP}/${Port} 由 PhysicalDbSource 替换'),
  ('db', '%', '%', 'accountLevel', '2', '使用哪一档账号（1..3）'),
  ('db', '%', '%', 'cipherPwd', 'false', 'PhysicalDbSource 里的口令是否加密'),
  -- 保留这一行是刻意的：enableMasterSlave 的代码缺省值是 true，删掉它反而会写成"开着主从"。
  -- 它读进 DbSpec 后无人消费，但值是部署事实（每个库只配一个池）。
  ('db', '%', '%', 'enableMasterSlave', 'false', '本地不做主从（缺省是 true，所以显式写 false）'),
  ('db', '%', '%', 'enableJdbcMonitor', 'false', 'P6Spy 监控；本地关闭（jar 不在 classpath）'),
  -- connPoolClassName 不参与建池，但会被读进 ConnPoolSpec.className 并出现在诊断输出里；
  -- 写 own 表示自有装配（不写会退回缺省的外部类名 C3P0ConnPool，反而误导）。
  ('connPool', '%/%/%', '%', 'connPoolClassName', 'own', '仅记录：建池固定走 DbManager + HikariCP'),
  -- connPoolProperties 的值是一个配置类型名：真正的池属性去那一段取。写成 connPool 表示「就在本段」。
  -- 它和上一行都不是池参数，ResourceDbConfigLoader 读配置时会取走，不会传给 HikariPools。
  ('connPool', '%/%/%', '%', 'connPoolProperties', 'connPool', '池属性所在的配置类型（缺省即 connPool）'),
  -- 下面四个是**真正的 Hikari 属性名**（HikariConfig 的 setter 名，由 HikariPools 按 setter 写入）。
  -- HikariPools 现在会拒绝没有对应 setter 的键：写成 maxPoolSize 这类拼写错误会启动期失败，
  -- 而不是静默按默认值跑。本地单机一个池足够，取值故意保守。
  ('connPool', '%/%/%', '%', 'maximumPoolSize', '10', '池内最大连接数（Hikari maximumPoolSize）'),
  ('connPool', '%/%/%', '%', 'minimumIdle', '2', '最小空闲连接数（Hikari minimumIdle）'),
  ('connPool', '%/%/%', '%', 'connectionTimeout', '10000', '取连接超时，毫秒（Hikari connectionTimeout）'),
  ('connPool', '%/%/%', '%', 'idleTimeout', '600000', '空闲连接回收，毫秒（Hikari idleTimeout）')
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
  -- user_z18 单独一组：`user` 组是 IdSegmentHashDbGroup，库名必须是 `组名_index_hash`
  -- （DbSelector#segmentHashMap 按 `_` 切分后把后两段解析成整数），而 18 服的玩家库叫
  -- user_z18（区号前缀，见 UserDbRouteTable#defaultAlias），两种命名放不进同一组。
  -- 按别名仍可解析：DbManager.getDb("user_z18") 走全量别名表，不依赖组归属。
  ('user_z18',    'user_z18', 'userzone', 'rds001'),
  -- 单元分片库（2026-12-04 加）：`zone_u<unitId>`，**当前无表** —— 只建库保留。
  -- 表按实际需要再设计（现在只需要「有这么一个库」）：将来放区服级共享资产。
  -- 表设计出来后写一个 `NN-zone_u.schema.sql`，用 `DdlBatchMain --scope=zone` 下发即可。
  -- 与 user_z18 同理：`zone` 组是 IdSingleDbGroup（库名必须是 `组名_index`，如 zone_0），
  -- 而单元分片的命名是 zone_u18，放不进同一组，所以单独一个组 `zoneunit`。
  ('zone_u18',    'zone_u18', 'zoneunit', 'rds001'),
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

-- 本地开发用的**非交付物**库（gm / gmlog / battle / stat / sdk_0 / user_z18 / zone_u18，
-- 以及 8 个外部库 user / account / channel / zone / config / warzone / userlog / zonelog）
-- **不在这里建**：它们不是交付物，由 `LocalResourceDbInitializer` 在本地建（见 db/README.md）。
-- 本文件因此是纯 DML（无 DDL）—— 和它「本地取值」的定位一致。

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
-- **`ZoneDbName` 暂时仍是外部库 `zone`**：单元分片库 `zone_u18` 已建好但还没有表
-- （见上面「本地单元分片库（预留）」）。等区服级共享资产的表落地时，把这里的
-- 'zone' 改成 'zone_u18' 即可 —— `ZoneDbRouter` 只认这一列，不猜库名。
INSERT INTO `zoneunit` (`ZoneUnitId`, `NodeId`, `ZoneDbName`, `RedisNodeNames`, `Description`)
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
  (`ZoneId`, `Name`, `ZoneDisplayId`, `ZoneUnitId`, `OpenDateTime`, `IsUsing`,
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
  `ZoneUnitId` = VALUES(`ZoneUnitId`),
  `IsUsing` = VALUES(`IsUsing`),
  `DisplayStartDateTime` = VALUES(`DisplayStartDateTime`),
  `DisplayEndDateTime` = VALUES(`DisplayEndDateTime`),
  `RunStartDateTime` = VALUES(`RunStartDateTime`),
  `RunEndDateTime` = VALUES(`RunEndDateTime`),
  `UserDbAlias` = VALUES(`UserDbAlias`);

-- ---------------------------------------------------------------------
-- 5) 发号器
--    玩家 id 已改由 `zone_user_seq`（资源库，见 05-resource.schema.sql）按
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
  ('enableMemoryDb', 'false'),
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

-- ---------------------------------------------------------------------
-- M2 终态动态路由快照：本地开发单元 18 的初始归属与路由（一次性导入初始归属）。
-- 登录网关启动要求 game_unit_lease + control_plane_unit_route 有行且 RouteVersion > 0，
-- 不存在静态目录回落；生产由控制面 import-static 写入，本文件只给本地开发取值。
-- ---------------------------------------------------------------------
INSERT INTO `game_unit_lease` (`ZoneUnitId`, `OwnerNodeId`, `OwnerEpoch`, `State`, `LeaseExpireAtMs`, `UpdatedAtMs`)
VALUES (18, 1, 1, 'ACTIVE', 0, 0)
ON DUPLICATE KEY UPDATE
  `OwnerNodeId` = VALUES(`OwnerNodeId`),
  `OwnerEpoch` = VALUES(`OwnerEpoch`),
  `State` = VALUES(`State`),
  `LeaseExpireAtMs` = VALUES(`LeaseExpireAtMs`),
  `UpdatedAtMs` = VALUES(`UpdatedAtMs`);

INSERT INTO `control_plane_unit_route`
  (`ZoneUnitId`, `ReleaseGroup`, `PeerHostPort`, `MinClientAsset`, `MinClientVersion`, `Held`,
   `RouteVersion`, `TtlMs`, `UpdatedAtMs`)
VALUES (18, 'default', '127.0.0.1:61235', 'b-shell-0', '', 0, 1, 180000, 0)
ON DUPLICATE KEY UPDATE
  `ReleaseGroup` = VALUES(`ReleaseGroup`),
  `PeerHostPort` = VALUES(`PeerHostPort`),
  `MinClientAsset` = VALUES(`MinClientAsset`),
  `MinClientVersion` = VALUES(`MinClientVersion`),
  `Held` = VALUES(`Held`),
  `RouteVersion` = VALUES(`RouteVersion`),
  `TtlMs` = VALUES(`TtlMs`),
  `UpdatedAtMs` = VALUES(`UpdatedAtMs`);