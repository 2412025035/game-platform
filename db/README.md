# game-platform/db —— 建表 SQL 的专门目录

> **规则（2026-11-03 用户定）**：`game-platform` 相关的建表 SQL **一律放本目录**，不要写进 Markdown。
> 改表 = 改这里的 `.sql` + 改 `../docs/reference/database-schema.md` 的清单，两处必须同时改。
> 规则原文见 `.github/copilot-instructions.md` §八。

## 目录结构（2026-12-02 起）

```
game-platform/db/
├── schema/                    当前环境建库需要的 SQL（唯一执行入口）
│   ├── 00-server.create-databases.sql  只建库（不切库）
│   ├── 05-resource.schema.sql          资源库（resource）的最终结构（16 张表）
│   ├── 06-resource.schema.sql          资源库的运行期归属/租约（game_unit_lease）
│   ├── 07-resource.schema.sql          资源库的注册人数上限（zone_register_counter / zone_register_reservation）
│   ├── 10-platform_warzone.schema.sql
│   ├── 11-platform_config.schema.sql
│   ├── 13-platform_gm.schema.sql
│   ├── 20-user_z.schema.sql            玩家分片结构（分片：每个 user_z* 执行一遍）
│   ├── 90-external/                    外部库结构（一个库一个文件，本地开发用）
│   │   ├── user.schema.sql
│   │   ├── account.schema.sql
│   │   ├── channel.schema.sql
│   │   ├── zone.schema.sql
│   │   ├── config.schema.sql
│   │   └── warzone.schema.sql
│   └── 92-resource.local-overlay.sql   资源库的本地取值（最后执行）
├── test-fixtures/             真实库用例的夹具（只建 platform_test_* 库，不参与建库）
│   ├── 95-platform_test_zone.fixture.sql
│   ├── 96-platform_test_config.fixture.sql
│   ├── 97-platform_test_zone_runtime.fixture.sql
│   ├── 99-platform_test_login.fixture.sql
│   └── 100-platform_test_register.fixture.sql
└── history/                   已退役脚本，只留档、不执行
    └── 2026-11-25/            子目录名 = 脚本所属日期（不是归档日期）
        └── 98-item-commit-experiment.sql
```

### 命名：目标库写在文件名里（2026-12-04 定）

**脚本里不再写 `USE`**：库由执行器按文件名决定。格式：

```
[NN-]<target>.<kind>.sql
```

| 段         | 含义                                                                                                                                 |
|------------|--------------------------------------------------------------------------------------------------------------------------------------|
| `<NN>`     | 可选，两位序号 = 执行顺序（`00-` → `05-` → … → `92-`）。`90-external/` 里一个库一个文件、彼此无先后依赖，所以不带序号                |
| `<target>` | 目标库。`server` = 不切库（只建库）；`user_z` / `zone_u` = **分片**（每个 `user_z<数字>` / `zone_u<数字>` 执行一遍）；其余是真实库名 |
| `<kind>`   | 闭集：`create-databases` / `schema` / `local-overlay` / `fixture`（写错当场失败）                                                    |

为什么不用 `USE`：执行器先 `setCatalog(目标库)` 再逐条执行。脚本里一条 `USE` 会把连接切走，
后续语句落到另一个库上，而报告写的还是原库 —— 不报错、结构全错。所以
`DdlBatchMain` / `sql-console` 现在对**任何** `USE` 都直接拒绝，脚本目标与 `--scope` 对不上也拒绝。

- **`schema/`**：当前环境跑起来需要的 SQL —— 交付物 DDL + 本地取值 + 外部库结构。新增或改表就改这里。
  **`20-user_z.schema.sql`** 要落到**每一个** `user_z<originZoneId>`（本地是 `user_z18`），
  由 `LocalResourceDbInitializer` 单独应用；`DdlBatchMain --scope=user` 会把它应用到全部玩家分片。 **`90-external/`**
  是外部库（`user` / `account` / …）的结构：本地要跑**真实登录 / 合并 / 计数**，
  这些表必须存在；生产由外部迁移链维护，**不是交付物**。 **建库只有一处**：`00-server.create-databases.sql`；其余脚本只建表，不建库、不切库。
- **`test-fixtures/`**：只被真实库用例执行的夹具（`platform_test_*` 库）。它们**不参与建库**，
  也**不随发行包交付**；结构必须跟着被测代码读取的列走，所以留在仓库里维护。
- **`history/<日期>/`**：已经出了结论、不再需要执行的脚本。按**脚本所属日期**分目录，只作历史对照；
  **任何自动化流程都不执行它**，需要复跑时手工指定绝对路径。
- **判断标准**：清空一个库后，只执行 `schema/` 下目标为该库的脚本就能建出当前结构 —— 需要它才能建出来的留在 `schema/`；
  只在测试里建 `platform_test_*` 库的进 `test-fixtures/`；已经不需要它也能建出当前结构的进 `history/`。

### 分片库（`user_z*` / `zone_u*`）与单库（`resource` / `platform_*`）的 DDL 怎么执行

玩家库与单元库会随开服 / 合服不断增加，且可能分散在不同实例上 —— 用离线工具
`com.zyd.game.gameserver.ops.ddl.DdlBatchMain`（见 `../docs/reference/user-guide.md` §4.4）：

- **分片库**（`--scope=user|zone|all`）：实例与账号来自资源库（`LogicDbSource` / `PhysicalDbSource`），
  库名来自实例上的 `SHOW DATABASES`；**只执行目标段匹配的脚本**
  （`--scope=all` 时 `user_z` 脚本不会跑到 `zone_u*` 上）；
- **单库**（`--scope=resource|config|gm|warzone`）：库名固定（`resource` /
  `platform_config` / …），实例来自 `--credentials`；只执行目标段等于该库的脚本
  （可以直接 `--sql=db/schema`，工具会挑出匹配的那几个；一个都不匹配时失败并列出目标）；
- 只执行**幂等**脚本，单库失败即停并列出「剩余未执行」（修好后整批重跑）；
- `--dry-run` 先看计划；口令只从仓库外 properties 读（`ops.properties` 的 `dbProperties` 可省掉参数）；
- **脚本里不写 `USE`**：目标库来自文件名，写 `USE` 一律被拒绝（见上面的命名约定）。
  开发初期没有线上历史包袱，退役脚本直接归档，不做「兼容保留」。

## 目录约定

| 文件                                                          | 内容                                                                                                                                                                                                                                                                                                                                                                            | 性质                                                                                                                                                                                                                                                                                                                                                |
|---------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `schema/00-server.create-databases.sql`                       | 只建库：`resource` + `platform_warzone` / `platform_config` / `platform_gm`（`utf8mb4`；game-platform 库 `utf8mb4_bin`）。**玩家数据不在这里建库**：物品与邮箱属于玩家资产，落每个 `user_z<originZoneId>`（见 `20-`）。本地专用的非交付物库（外部库 / 空库 / `user_z18` / `zone_u18`）由 `LocalResourceDbInitializer` 建                                                        | **交付物**                                                                                                                                                                                                                                                                                                                                          |
| `schema/10-platform_warzone.schema.sql`                       | `game-platform` 自己的表：**内层** `warzone_revision` / `warzone_publication` / `warzone_publication_zone` / `warzone_publication_resource` / `warzone_rule` / `warzone_rule_group`；**外层承载分片** `cross_node_registry` / `cross_placement_policy` / `cross_placement_revision` / `cross_placement_publication` / `cross_placement_group` / `cross_shard_lease`（共 12 张） | **交付物**；实现见 `../server-rpc` 的 `com.zyd.game.rpc.warzone.store`（`JdbcWarZoneStore` / `JdbcWarZoneRuleSource` / `JdbcCrossNodeStore` / `JdbcPlacementPolicyStore` / `JdbcPlacementStore` / `JdbcShardLeaseStore`）                                                                                                                           |
| `schema/11-platform_config.schema.sql`                        | `game-platform` 自己的表：`gameplay_config_version`（每族一行的当前版本）/ `gameplay_config`（每族每版本的键值）/ `config_param`（运营参数 base 表）/ `config_override`（运营参数 GM 覆盖表，长期生效、只能显式撤销）/ `config_param_publish`（GM 一键发布的记录，每次一行）/ `config_snapshot`（内容表快照发布）                                                               | **交付物**；玩法配置实现见 `../misc` 的 `com.zyd.game.misc.gameplayconfig`，运营参数实现见 `com.zyd.game.misc.configparam` 与 `../gm` 的 `com.zyd.game.gm.configparam`                                                                                                                                                                              |
| `schema/05-resource.schema.sql`                               | 资源库（`resource`）的**最终结构**：`resourceconf` / `logicdbsource` / `physicaldbsource` / `redissource` / `redisresourceconf` / `commonconfig` / `packagestateconfig` / `idgenerator` / `idgeneratorw` / `zoneconfig` / `zoneunit` / `zonemergerecord` / `nodeconfig` / `zonestate` / `zoneplatformstate` / `zone_user_seq`（共 16 张）                                       | **交付物**（2026-12-02 起不再依赖 `server/db/**`）；`zoneconfig` 原生带 `UserDbAlias`、不含 `HostPort4*`；`zoneunit` 原生带 `NodeId`、不含 `UserIdRanges`/`UserDbRegexNames`。`zone_user_seq` 是玩家 id 区内序号的发号器（`ZoneUserSeqGenerator`），序号必须在插入玩家行之前确定，所以不能用 `AUTO_INCREMENT`                                       |
| `schema/06-resource.schema.sql`                               | 资源库的**运行期归属/租约**：`game_unit_lease`（`ZoneUnitId` / `OwnerNodeId` / `OwnerEpoch` / `State` / `LeaseExpireAtMs` / `UpdatedAtMs`）。**一行一个合服单元，不按用户**；没有行 = 按 `ZoneUnit.NodeId` 静态归属                                                                                                                                                             | **交付物**；读口见 `mainserver` 的 `zone/placement/DbPlacementLeaseReader` + `LeaseAwarePlacementSource`，排空见 `DrainCoordinator`。游戏服只做 `DRAINING→FLUSHED` 的条件更新（`JdbcPlacementLeaseWriter`）；改 owner/epoch 属控制面                                                                                                                |
| `schema/07-resource.schema.sql`                               | 资源库的**注册人数上限**：`zone_register_counter`（按合服单元归集的历史累计注册数，删除角色不释放、合服累加、迁移携带）与 `zone_register_reservation`（建号幂等键 `(AccountId, ZoneUnitId)` 与 `PENDING→RESERVED→CONFIRMED` 预留状态机）                                                                                                                                        | **交付物**；唯一写入者是 `mainserver` 的 `user.resolveOrCreate` 新建路径（`ZoneRegisterLimiter`），网关只读计数生成 `/zones` 满员快照；合服累加/欠账修复/超时残留清理由 `ZoneRegisterReconciler` 与 `ops-toolkit` 的 `ZoneRegisterReconcileMain` 完成（默认 dry-run）                                                                               |
| `schema/13-platform_gm.schema.sql`                            | `game-platform` 自己的表：`gm_audit_log`（GM 每条请求一行的操作审计，只增不改）+ `gm_item_command`（GM 物品发放命令受理/派发状态机）+ `user_mail_outbox`（邮件 outbox：GM 只写这里，由投递器落到玩家分片）+ `actor_permit_expansion_log`（actor 额度扩容记录：游戏服写、GM 只读，只增不改）                                                                                     | **交付物**；实现见 `../gm` 的 `com.zyd.game.gm.audit.JdbcAuditStore`、`com.zyd.game.gm.user.JdbcGmItemCommandStore`、`../misc` 的 `com.zyd.game.misc.mail.outbox.JdbcGmMailOutboxStore` 与 `../misc` 的 `com.zyd.game.misc.observation.permit.PermitExpansionEventWriter`（读侧 `JdbcPermitExpansionEventQueryStore`）。GM 只连这个库，不碰玩家数据 |
| `schema/20-user_z.schema.sql`                                 | **玩家分片结构**：`user_item`（**权威余额**）+ `user_item_ledger`（**审计流水**，只追加）+ `user_item_command`（**命令记录**，判重与结果）+ `user_mail`（玩家邮箱）。由 `DdlBatchMain --scope=user` 应用到每个 `user_z*`；本地由 `LocalResourceDbInitializer` 应用到 `--player-db`（默认 `user_z18`）                                                                           | **交付物**；物品实现见 `../mainserver` 的 `com.zyd.game.gameserver.user.item`，邮件见 `../misc` 的 `com.zyd.game.misc.mail`。**为什么和玩家同库**：玩家登录 / 领奖只连一个库；按功能拆库会让「物品在 A 库、邮件在 B 库」，而 GM 只有一个连接时邮件必然投不到                                                                                        |
| `schema/90-external/*.schema.sql`                             | 外部库中 **`game-platform` 代码实际读写的表**（`user` 6 张 / `account` 6 张 / `channel` 2 张 / `zone` 2 张 / `config` 2 张 / `warzone` 1 张）。本地要跑**真实登录 / 合并 / 计数**，这些表必须存在                                                                                                                                                                               | **本地开发用，不是交付物**（版权归原作者；权威来源 `server/db/**`）。已删掉 `business_open_record`（唯一引用它的查询零调用方）与两张单日日志表（写入方按天自动建表）                                                                                                                                                                                |
| `schema/92-resource.local-overlay.sql`                        | **资源库的本地取值**（无 DDL）：连接池 / 库组（**算法按生产契约分组** —— `user`/`account`/`userlog` 分段+哈希、`zone`/`zonelog`/`sdk` 按 id 单库，只把参数调成本地单库能跑的形状；原因见 `../docs/plans/done/dbconnector-exit-plan.md` §15.5）/ 物理库 / 逻辑库 / Redis / 节点目录 / 本地区服 18 / 发号器 / 公共配置                                                            | **本地开发用，不是交付物**；唯一「本地怎么配」的出处。执行者见 `../ops-toolkit/.../ops/LocalResourceDbInitializer`                                                                                                                                                                                                                                  |
| `test-fixtures/95-platform_test_zone.fixture.sql`             | 测试库 `platform_test_zone` 的 `zoneconfig` / `zoneunit`（**只含 `JdbcZoneDirectorySource` 读取的列**，不是镜像）                                                                                                                                                                                                                                                               | **只在真实库用例里用**；用例只在自己建的库里增删行，不碰 `resource`                                                                                                                                                                                                                                                                                 |
| `test-fixtures/96-platform_test_config.fixture.sql`           | 测试库 `platform_test_config` 的 `commonconfig` / `packagestateconfig`（配置缓存用例用，只含被读取的列）                                                                                                                                                                                                                                                                        | **只在真实库用例里用**（`JdbcConfigRowSourceTest`）；不碰 `resource`                                                                                                                                                                                                                                                                                |
| `test-fixtures/97-platform_test_zone_runtime.fixture.sql`     | 测试库 `platform_test_zone_runtime` 的 `nodeconfig` / `zoneconfig`（**全列，含 `UserDbAlias`**）/ `zoneconfiglegacy`（缺三列，验旧库兼容）/ `zoneunit`（含 `NodeId`）/ `zonemergerecord` / `zonestate`；另有幂等迁移块补列/删旧列（旧夹具库也能直接用）                                                                                                                         | **只在真实库用例里用**（`ZoneConfigRowTest` / `ZoneHotReloadWithRealDatabaseTest`）；不碰 `resource`                                                                                                                                                                                                                                                |
| `test-fixtures/99-platform_test_login.fixture.sql`            | 测试库 `platform_test_login` 的 `nodeconfig` / `zoneunit` / `zoneconfig`（4 个标签夹具服 101–104） / `zonemergerecord` / `commonconfig`（`defaultPackageVersion=2.0`） / `packagestateconfig`（包 1001 的 2.0/1.0 行、`IsUsing=0` 行、环境 2 行）                                                                                                                               | **只在真实库用例里用**（`LoginMultiEnvRealDbAndRedisE2ETest`）；用例幂等重建自己夹具库的行，不触碰 `resource`；Redis 使用专用逻辑库 14/15 并 `FLUSHDB`                                                                                                                                                                                              |
| `test-fixtures/100-platform_test_register.fixture.sql`        | 测试库 `platform_test_register` 的 `zone_register_counter` / `zone_register_reservation`（结构同 `07-resource`）以及 `zoneconfig` / `zoneunit` / `zonemergerecord` 的最小列子集（对账用例构造合服/上限场景用）                                                                                                                                                                  | **只在真实库用例里用**（`ZoneRegisterLimiterRealDbTest` / `ZoneRegisterReconcilerRealDbTest`）；不碰 `resource`                                                                                                                                                                                                                                     |
| `history/2026-11-25/98-item-commit-experiment.sql`            | 测试库 `platform_item` 的实验表 `exp_item_plain` / `exp_item_guarded` / `exp_command` / `exp_ledger` / `exp_snapshot`：比较「两语句无事务 / 单语句多行 / 单语句带命令守卫 / 显式事务」四种提交方案                                                                                                                                                                              | **已退役，不是交付物**；结论已写进 `../docs/plans/done/reliable-delivery-design-2026-11-24.md` §3.2.1，跑法见 `../ops-toolkit` 的 `com.zyd.game.gameserver.ops.ItemCommitExperiment`（需要复跑时手工指定该绝对路径）                                                                                                                                |
| `history/2026-12-10/99-rename-zone-resource-to-zone-unit.sql` | 一次性迁移：资源库的表 `zoneresource`（或 `ZoneResource`）→ `zoneunit`、列 `ZoneResourceId` → `ZoneUnitId`（`zoneunit` / `zoneconfig` / `game_unit_lease` 三处）                                                                                                                                                                                                                | **不是交付物，不参与建库**；只给「2026-12-10 之前建好的库」用一次。新库直接用 `schema/05`、`06`（已是新名）。每步有 `information_schema` 守卫，可重复执行                                                                                                                                                                                           |

**为什么外部库结构也放这里、但标注「不是交付物」**：本地要跑真实登录 / 合并 / 计数就必须有这些表，而
`server/db/**` 是 883 个版本目录的迁移链（初始 `CREATE` + 若干 `ALTER`），直接照着建会缺列
（实例：`userdata` 的 `IdCard` / `LatestDeviceInfo` / `SdkUserId` 都是后加的）。`90-external/` 是
「合并后的当前结构」，只服务于本地联调；**分发时不要带上它**。

## 命名（2026-11-03 用户定）

- **物理库名不带 `pjc5`**，也不加别的项目前缀：`user` / `account` / `channel` / `zone` / `config` /
  `warzone` / `userlog` / `zonelog` / `resource`；
- `game-platform` 自己的库叫 `platform_warzone`（与外部的 `warzone` 区分）；
- **表名沿用原名**（`userdata` / `account` / `c_counter` …）：它们本来就没有 `pjc5`，且被 SQL 字符串写死；
- **迁移链文件名仍是 `pjc5_<family>.sql`**：那是外部工程仓库里的真名，只用于「哪个文件对应哪个库」，
  改它等于改别人的仓库。

库组常量（`DbNames.USER` 等）不变 —— 代码按库组取连接，物理库名由部署方在 `db` 定义里映射，
所以改库名不需要改 Java 代码。

## 大小写：表名一律小写，列名保持驼峰（2026-12-10 定）

> **规则**：`CREATE TABLE` / `FROM` / `INTO` / `UPDATE` / `TABLE` / `REPLACE` / `JOIN` 后面引用的
> **表名一律全小写**（`[a-z][a-z0-9_]*`）；**列名保持驼峰**（`ZoneUnitId`）。
> 不允许依赖「本机大小写不敏感」这个偶然事实。

### 为什么表名必须小写，而列名可以不改

MySQL 的 `lower_case_table_names`（下称 `lctn`）三种取值行为不同：

| `lctn` | 平台                          | 存表名                 | 比较表名 |
|--------|-------------------------------|------------------------|----------|
| `1`    | Windows 默认                  | **折叠成小写存进字典** | 不敏感   |
| `0`    | Linux 默认                    | 按原样存               | **敏感** |
| `2`    | macOS（大小写不敏感文件系统） | 按原样存               | 不敏感   |

三条推论，每条都能被复核：

1. **Windows 上驼峰从来不是真实名字**：`lctn=1` 会把 `CREATE TABLE ZoneUnit` 存成 `zoneunit`。
   所以「SQL 里写驼峰在 Windows 能用」只是因为查询名被折叠，字典里一直是小写。
2. **只有小写能过 Windows → Linux 的迁移**：库迁过去时字典里存的已经是小写，任何驼峰查询在
   `lctn=0` 上都会 `Table ... doesn't exist`；反过来小写在 `0/1/2` 三种模式下都能命中。
3. **`lctn` 改不了**：MySQL 8.0 初始化后不允许再改（5.7 也要 dump/restore 重建），
   所以不能靠「Linux 上配成 1」绕过去。

**列名不用改**：MySQL 的列名**永远大小写不敏感**，`ZoneUnitId` 在任何平台上都没有风险，
改名只是噪音（会牵动列标签 `getInt("ZoneUnitId")` 与大量 SQL 别名）。

### 第二类陷阱：按名字查元数据也是敏感的

`SHOW TABLES LIKE 'Xxx'` 与 `information_schema.TABLES.TABLE_NAME = 'Xxx'` 在 `lctn=0` 下 **同样大小写敏感**
。驼峰字面量会让「表存在性检查」误判成「表不存在」，而失败形态是 **静默跳过**（例如合服记录被当成没这张表），比直接报错更难查。落地做法：助手函数入口
（`ZoneLoader.tableExists`）用 `TableNames.requireLowerSnakeCase` 直接拒绝驼峰，让它当场失败。

### 实测证据（2026-12-10）

改之前，真实库用例 `ZoneConfigRowTest` / `ZoneHotReloadWithRealDatabaseTest` / `ZoneLoaderTest`
共 **19 条全红**，报 `Table 'platform_test_zone_runtime.zoneunit' doesn't exist` ——
SQL 写的是 `DELETE FROM ZoneUnit`，而夹具建的是 `zoneunit`。
把 27 个文件的 140 处驼峰表名改成小写后 **19 条全绿**。

### 判据（可复核，全部为 0）

```powershell
# 1) SQL 里引用的表名是否还有驼峰（含 Java 字符串与 db/**/*.sql）
#    守卫用例：mainserver 的 SqlTableNameCaseTest（两条）
mvn -pl mainserver test "-Dtest=SqlTableNameCaseTest"
```

守卫用例从 `db/schema` + `db/test-fixtures` 的 `CREATE TABLE` 收集表名清单
（新增表不用改用例）；`db/history` 不参与 —— 退役脚本按当时的名字保留是历史证据。

敏感性（1:1，已做）：把 `SELECT * FROM zoneunit` 写成 `SELECT * FROM ZoneUnit` → 红；还原 → 绿。
把 `tableExists` 的入参从 `"zonemergerecord"` 改成 `"ZoneMergeRecord"` → 红；还原 → 绿。

## 执行顺序

**推荐：一条命令建好整个本地库**（含资源库）：

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
cd game-platform
mvn -B -o -q -pl ops-toolkit dependency:build-classpath -Dmdep.outputFile=target\cp.txt -Dmdep.includeScope=test
$cp = "ops-toolkit\target\classes;$(Get-Content ops-toolkit\target\cp.txt -Raw)"
& "$env:JAVA_HOME\bin\java.exe" '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp $cp `
  com.zyd.game.gameserver.ops.LocalResourceDbInitializer `
  --db-properties=C:\secure\platform-db.properties --platform-db-dir=db
```

> 本工具只做基础初始化，**不删库、不接受 `--recreate`**。需要删档重建时用
> `RecreateServerMain --scope=zone|player|all`：先不带 `--confirm` 运行获取计划与令牌，
> 再把令牌逐字复制到 `--confirm=<token>`。日常一键流程也可以用 `scripts/init-local-db.ps1`。

> 固定路径可以写进工作目录的 `ops.properties`（模板 `ops-toolkit/ops.properties.example`），
> 之后 `--db-properties` / `--platform-db-dir` 都可以不写。`ops-toolkit` 是**运维工具模块**：
> 随发布件交付，但不参与启动、只由人工执行（见 `ops-toolkit/pom.xml`）。

它做四件事（2026-12-02 起，不再依赖外部迁移链）：按相对路径顺序执行 `schema/` 下的脚本
（目标库由文件名决定；`00-` 只建库）→ 把 `20-user_z.schema.sql` 应用到
`--player-db`（默认 `user_z18`）→ 建本地专用库（8 个外部库 / 5 个空库 / `zone_u18`）→
用仓库外 properties 填 `PhysicalDbSource` 账号并校验 16 张资源库表、4 张玩家表
（`user_item` / `user_item_ledger` / `user_item_command` / `user_mail`）与关键列（`VERIFY_OK`）。 **口令只从仓库外的
properties 读**，本目录里没有、也不该有口令。
`--platform-db-dir` 可以指向 `game-platform/db` 或 `game-platform/db/schema`（两者都认）。
细节与实测见 `../docs/reference/database-schema.md` §5.0。

**只想手工跑本目录的脚本**（不经过 Java 工具）：按文件名的目标段选库，**不要**在脚本里写 `USE`：

```powershell
$mysql = 'G:\mysql-5.7.44-winx64\bin\mysql.exe'
$cnf   = "$env:LOCALAPPDATA\mysql-client.cnf"     # 仓库之外，见 ../docs/reference/database-schema.md §5
$schema = 'G:\c5001D_JDK21\game-platform\db\schema'
# 00- 只建库：不选库执行
& cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" < `"$schema\00-server.create-databases.sql`""
# 单库脚本：文件名第 2 段就是目标库
foreach ($f in @('05-resource.schema.sql','06-resource.schema.sql','07-resource.schema.sql','10-platform_warzone.schema.sql',
                 '11-platform_config.schema.sql','13-platform_gm.schema.sql',
                 '92-resource.local-overlay.sql')) {
  $db = ($f -split '-')[1].Split('.')[0]
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" --database=$db < `"$schema\$f`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$f" }
}
# 外部库结构（90-external/）
foreach ($f in Get-ChildItem "$schema\90-external" -Filter '*.sql' | Sort-Object Name) {
  $db = $f.Name.Split('.')[0]
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" --database=$db < `"$($f.FullName)`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$($f.Name)" }
}
```

序号就是执行顺序：`00` 建库 → `05` 资源库结构 → `10`/`11`/`13` game-platform 自己的表 →
`90-external/` 外部库结构 → `92` 资源库覆盖层。除 `92` 外都是幂等的（`CREATE ... IF NOT EXISTS`），
可以重复跑；`92` 全部是 `UPDATE` / `INSERT ... ON DUPLICATE KEY UPDATE`，也可以重复跑。

**`20-user_z.schema.sql` 不在上面的循环里**：它是分片脚本，必须落到每个玩家分片库
（本地是 `user_z18`）。手工执行时逐个库应用，例如：

```powershell
& cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" user_z18 < `"G:\c5001D_JDK21\game-platform\db\schema\20-user_z.schema.sql`""
```

漏掉这一步的表现不是报错，而是「玩家登录正常、物品与邮件表不存在」—— 所以 `LocalResourceDbInitializer`
把它做成了必做步骤并纳入 `VERIFY_OK`。

`test-fixtures/` **不在上面的循环里**：`95/96/97` 只建独立的 `platform_test_*` 库，
由真实库用例自己执行（`JdbcZoneDirectorySourceTest` / `JdbcConfigRowSourceTest` / `ZoneConfigRowTest`），
与 `resource` 无关 —— 不要把它们当成资源库的结构镜像，也不要放进建库脚本。 **已验证（2026-11-03，改名后重跑；当时 `schema/`
还只有 `00-` / `10-` / `90-` 三个文件）**：三个文件在本机 MySQL 5.7.44 上依次执行，退出码均为 0，
建出 9 个库 / 22 张表（`user` 6 / `account` 6 / `channel` 2 / `zone` 2 / `config` 2 / `warzone` 1 /
`userlog` 1 / `zonelog` 1 / `platform_warzone` 1）；`userdata` 的
`IdCard` / `LatestDeviceInfo` / `SdkUserId` / `PackageId(varchar 50)` 齐全。
日志：`platform-results/2026-11-03_DB-schema/02-renamed-and-verified.log`。

> 执行时发现一处**原迁移脚本建不出来**：`business_open_record` 把可空列放进主键
> （MySQL `ERROR 1171`）。`90-` 里已补成 `NOT NULL` 并注明差异，见 `../docs/reference/database-schema.md` §6。

## 写这里的 SQL 时

- 当前需要的脚本写 `schema/`；**退役的脚本移到 `history/<日期>/`**，不要留在 `schema/` 里靠注释区分；
- 只写 **DDL**；`UPDATE` / `DELETE` / 数据初始化**不要**放这里（会重复执行、会改已有数据）；
- 口令、连接串里的账号、密文**一律不进仓库**（用 `--defaults-extra-file`，见文档 §5）；
- 表结构改动的**理由**写在 `../docs/reference/database-schema.md`（为什么这么设计、失效条件），
  不要把长篇说明写入 `.sql` 注释 —— 但每条「不这么写会静默出错」的约束要留在建表语句旁边。
