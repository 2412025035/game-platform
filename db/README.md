# platform/db —— 建表 SQL 的专门目录

> **规则（2026-11-03 用户定）**：`platform` 相关的建表 SQL **一律放本目录**，不要写进 Markdown。
> 改表 = 改这里的 `.sql` + 改 `../docs/database-schema.md` 的清单，两处必须同时改。
> 规则原文见 `.github/copilot-instructions.md` §八。

## 目录结构（2026-12-02 起）

```
platform/db/
├── schema/                    当前环境建库需要的 SQL（唯一执行入口）
│   ├── 00-create-databases.sql        platform 自己的库
│   ├── 05-resource-schema.sql         资源库（resource）的最终结构（16 张表）
│   ├── 10-platform-warzone.sql
│   ├── ...
│   ├── 20-player-schema.sql           玩家分片结构（不含 USE，应用到每个 user_z*）
│   ├── 90-external-schema-mirror.sql  外部业务库的本地镜像（user / account / …）
│   └── 92-local-resource-overlay.sql  本地取值（最后执行）
├── test-fixtures/             真实库用例的夹具（只建 platform_test_* 库，不参与建库）
│   ├── 95-test-fixture-zone-directory.sql
│   ├── 96-test-fixture-config-cache.sql
│   └── 97-test-fixture-zone-runtime.sql
└── history/                   已退役脚本，只留档、不执行
    └── 2026-11-25/            子目录名 = 脚本所属日期（不是归档日期）
        └── 98-item-commit-experiment.sql
```

- **`schema/`**：当前环境跑起来需要的 SQL —— 交付物 DDL + 本地镜像/取值。新增或改表就改这里；
  执行顺序是文件名前缀（`00-` → `05-` → `10-` → `13-` → `90-` → `92-`）。
  **`20-player-schema.sql` 是例外**：它不带 `USE`，要落到**每一个** `user_z<originZoneId>`（本地是 `user_z18`），
  由 `LocalResourceDbInitializer` 在资源库脚本之后单独应用 —— 混进「资源库那一遍」会把它建进 `resource`。
  **结构只写一处**：`05-` 是资源库的最终 `CREATE`，不再有「`16-`/`17-` 打补丁 + `92-` 先删列」那种顺序依赖。
- **`test-fixtures/`**：只被真实库用例执行的夹具（`platform_test_*` 库）。它们**不参与建库**，
  也**不随发行包交付**；结构必须跟着被测代码读取的列走，所以留在仓库里维护。
- **`history/<日期>/`**：已经出了结论、不再需要执行的脚本。按**脚本所属日期**分目录，只作历史对照；
  **任何自动化流程都不执行它**，需要复跑时手工指定绝对路径。
- **判断标准**：清空一个库后，只执行 `schema/*.sql` 就能建出当前结构 —— 需要它才能建出来的留在 `schema/`；
  只在测试里建 `platform_test_*` 库的进 `test-fixtures/`；已经不需要它也能建出当前结构的进 `history/`。

### 分片库（`user_z*` / `zone_u*`）与单库（`resource` / `platform_*`）的 DDL 怎么执行

玩家库与单元库会随开服 / 合服不断增加，且可能分散在不同实例上 —— 用离线工具
`com.zyd.game.gameserver.ops.ddl.DdlBatchMain`（见 `../docs/user-guide.md` §4.4）：

- **分片库**（`--scope=user|zone|all`）：实例与账号来自资源库（`LogicDbSource` / `PhysicalDbSource`），
  库名来自实例上的 `SHOW DATABASES`；
- **单库**（`--scope=resource|config|gm|warzone`）：库名固定（`resource` /
  `platform_config` / …），实例来自 `--credentials`；一个 scope 对应一个库，脚本与 scope 必须对得上；
- 只执行**幂等**脚本，单库失败即停并列出「剩余未执行」（修好后整批重跑）；
- `--dry-run` 先看计划；口令只从仓库外 properties 读（`ops.properties` 的 `dbProperties` 可省掉参数）；
- **不要**把分片库的建表语句写进本目录的 `10-`~`15-`：那些是 `platform` 自己的库
  （`platform_*`），分片库由部署方按同一份脚本在各 `user_z*` / `zone_u*` 上执行。
  开发初期没有线上历史包袱，退役脚本直接归档，不做「兼容保留」。

## 目录约定

| 文件 | 内容 | 性质 |
|---|---|---|
| `schema/00-create-databases.sql` | `platform` 自己的库（`platform_warzone` / `platform_config` / `platform_gm`，`utf8mb4` + `utf8mb4_bin`）。**玩家数据不在这里建库**：物品与邮箱属于玩家资产，落每个 `user_z<originZoneId>`（见 `20-`） | **交付物** |
| `schema/10-platform-warzone.sql` | `platform` 自己的表：`warzone_revision` / `warzone_publication` / `warzone_publication_zone` / `warzone_publication_resource` / `warzone_rule` / `warzone_rule_group` | **交付物**；实现见 `../server-rpc` 的 `com.zyd.game.rpc.warzone.store`（`JdbcWarZoneStore` / `JdbcWarZoneRuleSource`） |
| `schema/11-platform-config.sql` | `platform` 自己的表：`gameplay_config_version`（每族一行的当前版本）/ `gameplay_config`（每族每版本的键值）/ `config_param`（运营参数 base 表）/ `config_override`（运营参数热改覆盖表，撤销不删行） | **交付物**；玩法配置实现见 `../misc` 的 `com.zyd.game.misc.gameplayconfig`，运营参数实现见 `com.zyd.game.misc.configparam` 与 `../gm` 的 `com.zyd.game.gm.configparam` |
| `schema/05-resource-schema.sql` | 资源库（`resource`）的**最终结构**：`resourceconf` / `logicdbsource` / `physicaldbsource` / `redissource` / `redisresourceconf` / `commonconfig` / `packagestateconfig` / `idgenerator` / `idgeneratorw` / `zoneconfig` / `zoneresource` / `zonemergerecord` / `nodeconfig` / `zonestate` / `zoneplatformstate` / `zone_user_seq`（共 16 张） | **交付物**（2026-12-02 起不再依赖 `server/db/**`）；`zoneconfig` 原生带 `UserDbAlias`、不含 `HostPort4*`；`zoneresource` 原生带 `NodeId`、不含 `UserIdRanges`/`UserDbRegexNames`。`zone_user_seq` 是玩家 id 区内序号的发号器（`ZoneUserSeqGenerator`），序号必须在插入玩家行之前确定，所以不能用 `AUTO_INCREMENT` |
| `schema/13-platform-gm.sql` | `platform` 自己的表：`gm_audit_log`（GM 每条请求一行的操作审计，只增不改）+ `gm_item_command`（GM 物品发放命令受理/派发状态机）+ `gm_mail_outbox`（邮件 outbox：GM 只写这里，由投递器落到玩家分片） | **交付物**；实现见 `../gm` 的 `com.zyd.game.gm.audit.JdbcAuditStore`、`com.zyd.game.gm.user.JdbcGmItemCommandStore` 与 `../misc` 的 `com.zyd.game.misc.mail.outbox.JdbcGmMailOutboxStore`。GM 只连这个库，不碰玩家数据 |
| `schema/20-player-schema.sql` | **玩家分片结构**（不含 `USE`）：`user_item`（**权威余额**）+ `user_item_ledger`（**审计流水**，只追加）+ `user_item_command`（**命令记录**，判重与结果）+ `gm_mail`（奖励邮件）。由 `DdlBatchMain --scope=user` 应用到每个 `user_z*`；本地由 `LocalResourceDbInitializer` 应用到 `--player-db`（默认 `user_z18`） | **交付物**；物品实现见 `../mainserver` 的 `com.zyd.game.gameserver.user.item`，邮件见 `../misc` 的 `com.zyd.game.misc.mail`。**为什么和玩家同库**：玩家登录 / 领奖只连一个库；按功能拆库会让「物品在 A 库、邮件在 B 库」，而 GM 只有一个连接时邮件必然投不到 |
| `schema/90-external-schema-mirror.sql` | 外部工程各库中 **`platform` 代码实际读写的表**的当前结构镜像（库名已去掉 `pjc5` 前缀） | **本地开发用，不是交付物**（版权归原作者；权威来源 `server/db/**`，只作历史参考） |
| `schema/92-local-resource-overlay.sql` | **资源库的本地取值**（无 DDL）：连接池 / 库组 / 物理库 / 逻辑库 / Redis / 节点目录 / 本地区服 18 / 发号器 / 公共配置 | **本地开发用，不是交付物**；唯一「本地怎么配」的出处。执行者见 `../ops-toolkit/.../ops/LocalResourceDbInitializer` |
| `test-fixtures/95-test-fixture-zone-directory.sql` | 测试库 `platform_test_zone` 的 `ZoneConfig` / `ZoneResource`（**只含 `JdbcZoneDirectorySource` 读取的列**，不是镜像） | **只在真实库用例里用**；用例只在自己建的库里增删行，不碰 `resource` |
| `test-fixtures/96-test-fixture-config-cache.sql` | 测试库 `platform_test_config` 的 `CommonConfig` / `PackageStateConfig`（配置缓存用例用，只含被读取的列） | **只在真实库用例里用**（`JdbcConfigRowSourceTest`）；不碰 `resource` |
| `test-fixtures/97-test-fixture-zone-runtime.sql` | 测试库 `platform_test_zone_runtime` 的 `ZoneConfig`（**全列，含 `UserDbAlias`**）/ `ZoneConfigLegacy`（缺三列，验旧库兼容）/ `ZoneResource`（含 `NodeId`）/ `ZoneMergeRecord`；另有幂等迁移块补列/删旧列（旧夹具库也能直接用） | **只在真实库用例里用**（`ZoneConfigRowTest`）；不碰 `resource` |
| `history/2026-11-25/98-item-commit-experiment.sql` | 测试库 `platform_item` 的实验表 `exp_item_plain` / `exp_item_guarded` / `exp_command` / `exp_ledger` / `exp_snapshot`：比较「两语句无事务 / 单语句多行 / 单语句带命令守卫 / 显式事务」四种提交方案 | **已退役，不是交付物**；结论已写进 `../docs/reliable-delivery-design-2026-11-24.md` §3.2.1，跑法见 `../ops-toolkit` 的 `com.zyd.game.gameserver.ops.ItemCommitExperiment`（需要复跑时手工指定该绝对路径） |

**为什么外部工程那份也放这里、但标注「不是交付物」**：本地要跑起来必须有这些表，而
`server/db/**` 是 883 个版本目录的迁移链（初始 `CREATE` + 若干 `ALTER`），直接照着建会缺列
（实例：`userdata` 的 `IdCard` / `LatestDeviceInfo` / `SdkUserId` 都是后加的）。镜像文件是
「合并后的当前结构」，只服务于本地联调；**分发时不要带上它**。

## 命名（2026-11-03 用户定）

- **物理库名不带 `pjc5`**，也不加别的项目前缀：`user` / `account` / `channel` / `zone` / `config` /
  `warzone` / `userlog` / `zonelog` / `resource`；
- `platform` 自己的库叫 `platform_warzone`（与外部的 `warzone` 区分）；
- **表名沿用原名**（`userdata` / `account` / `c_counter` …）：它们本来就没有 `pjc5`，且被 SQL 字符串写死；
- **迁移链文件名仍是 `pjc5_<family>.sql`**：那是外部工程仓库里的真名，只用于「哪个文件对应哪个库」，
  改它等于改别人的仓库。

库组常量（`DbNames.USER` 等）不变 —— 代码按库组取连接，物理库名由部署方在 `db` 定义里映射，
所以改库名不需要改 Java 代码。

## 执行顺序

**推荐：一条命令建好整个本地库**（含资源库）：

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
cd platform
mvn -B -o -q -pl ops-toolkit dependency:build-classpath -Dmdep.outputFile=target\cp.txt -Dmdep.includeScope=test
$cp = "ops-toolkit\target\classes;$(Get-Content ops-toolkit\target\cp.txt -Raw)"
& "$env:JAVA_HOME\bin\java.exe" '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp $cp `
  com.zyd.game.gameserver.ops.LocalResourceDbInitializer `
  --db-properties=C:\secure\platform-db.properties --platform-db-dir=db --recreate
```

> 固定路径可以写进工作目录的 `ops.properties`（模板 `ops-toolkit/ops.properties.example`），
> 之后 `--db-properties` / `--platform-db-dir` 都可以不写。`ops-toolkit` 是**运维工具模块**：
> 随发布件交付，但不参与启动、只由人工执行（见 `ops-toolkit/pom.xml`）。

它做三件事（2026-12-02 起，不再依赖外部迁移链）：按文件名顺序执行 `schema/*.sql`
（`00-` / `05-` / `10-` / `11-` / `13-` / `90-` / `92-`）→ 把 `20-player-schema.sql` 应用到
`--player-db`（默认 `user_z18`）→ 用仓库外 properties 填 `PhysicalDbSource` 账号 →
校验 16 张资源库表、4 张玩家表（`user_item` / `user_item_ledger` / `user_item_command` / `gm_mail`）
与关键列（`VERIFY_OK`）。**口令只从仓库外的 properties 读**，本目录里没有、也不该有口令。
`--platform-db-dir` 可以指向 `platform/db` 或 `platform/db/schema`（两者都认）。
细节与实测见 `../docs/database-schema.md` §5.0。

**只想手工跑本目录的脚本**（不经过 Java 工具；`05-` 会建资源库）：

```powershell
$mysql = 'G:\mysql-5.7.44-winx64\bin\mysql.exe'
$cnf   = "$env:LOCALAPPDATA\mysql-client.cnf"     # 仓库之外，见 ../docs/database-schema.md §5
foreach ($f in Get-ChildItem 'G:\c5001D_JDK21\platform\db\schema' -Filter '*.sql' | Sort-Object Name) {
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" < `"$($f.FullName)`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$($f.Name)" }
}
```

文件名前缀就是执行顺序：`00` 建库 → `05` 资源库结构 → `10`/`11`/`13` platform 自己的表 →
`90` 本地镜像 → `92` 资源库覆盖层（需要资源库已存在）。除 `92` 外都是幂等的（`CREATE ... IF NOT EXISTS`），
可以重复跑；`92` 全部是 `UPDATE` / `INSERT ... ON DUPLICATE KEY UPDATE`，也可以重复跑。

**`20-player-schema.sql` 不在上面的循环里**：它不带 `USE`，必须落到每个玩家分片库
（本地是 `user_z18`）。手工执行时逐个库应用，例如：

```powershell
& cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" user_z18 < `"G:\c5001D_JDK21\platform\db\schema\20-player-schema.sql`""
```

漏掉这一步的表现不是报错，而是「玩家登录正常、物品与邮件表不存在」—— 所以 `LocalResourceDbInitializer`
把它做成了必做步骤并纳入 `VERIFY_OK`。

`test-fixtures/` **不在上面的循环里**：`95/96/97` 只建独立的 `platform_test_*` 库，
由真实库用例自己执行（`JdbcZoneDirectorySourceTest` / `JdbcConfigRowSourceTest` / `ZoneConfigRowTest`），
与 `resource` 无关 —— 不要把它们当成资源库的结构镜像，也不要放进建库脚本。

**已验证（2026-11-03，改名后重跑；当时 `schema/` 还只有 `00-` / `10-` / `90-` 三个文件）**：三个文件在本机 MySQL 5.7.44 上依次执行，退出码均为 0，
建出 9 个库 / 22 张表（`user` 6 / `account` 6 / `channel` 2 / `zone` 2 / `config` 2 / `warzone` 1 /
`userlog` 1 / `zonelog` 1 / `platform_warzone` 1）；`userdata` 的
`IdCard` / `LatestDeviceInfo` / `SdkUserId` / `PackageId(varchar 50)` 齐全。
日志：`platform-results/2026-11-03_DB-schema/02-renamed-and-verified.log`。

> 执行时发现一处**原迁移脚本建不出来**：`business_open_record` 把可空列放进主键
> （MySQL `ERROR 1171`）。`90-` 里已补成 `NOT NULL` 并注明差异，见 `../docs/database-schema.md` §6。

## 写这里的 SQL 时

- 当前需要的脚本写 `schema/`；**退役的脚本移到 `history/<日期>/`**，不要留在 `schema/` 里靠注释区分；
- 只写 **DDL**；`UPDATE` / `DELETE` / 数据初始化**不要**放这里（会重复执行、会改已有数据）；
- 口令、连接串里的账号、密文**一律不进仓库**（用 `--defaults-extra-file`，见文档 §5）；
- 表结构改动的**理由**写在 `../docs/database-schema.md`（为什么这么设计、失效条件），
  不要把长篇说明写入 `.sql` 注释 —— 但每条「不这么写会静默出错」的约束要留在建表语句旁边。
