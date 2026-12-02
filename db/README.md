# platform/db —— 建表 SQL 的专门目录

> **规则（2026-11-03 用户定）**：`platform` 相关的建表 SQL **一律放本目录**，不要写进 Markdown。
> 改表 = 改这里的 `.sql` + 改 `../docs/database-schema.md` 的清单，两处必须同时改。
> 规则原文见 `.github/copilot-instructions.md` §八。

## 目录结构（2026-12-02 起）

```
platform/db/
├── schema/                    当前环境建库需要的 SQL（唯一执行入口）
│   ├── 00-create-databases.sql
│   ├── 10-platform-warzone.sql
│   ├── ...
│   └── 92-local-resource-overlay.sql
├── test-fixtures/             真实库用例的夹具（只建 platform_test_* 库，不参与建库）
│   ├── 95-test-fixture-zone-directory.sql
│   ├── 96-test-fixture-config-cache.sql
│   └── 97-test-fixture-zone-runtime.sql
└── history/                   已退役脚本，只留档、不执行
    └── 2026-11-25/            子目录名 = 脚本所属日期（不是归档日期）
        └── 98-item-commit-experiment.sql
```

- **`schema/`**：当前环境跑起来需要的 SQL —— 交付物 DDL + 本地镜像/覆盖。新增或改表就改这里；
  执行顺序是文件名前缀（`00-` → `10-` → `15-` → `90-` → `92-`）。
- **`test-fixtures/`**：只被真实库用例执行的夹具（`platform_test_*` 库）。它们**不参与建库**，
  也**不随发行包交付**；结构必须跟着被测代码读取的列走，所以留在仓库里维护。
- **`history/<日期>/`**：已经出了结论、不再需要执行的脚本。按**脚本所属日期**分目录，只作历史对照；
  **任何自动化流程都不执行它**，需要复跑时手工指定绝对路径。
- **判断标准**：清空一个库后，只执行 `schema/*.sql` 就能建出当前结构 —— 需要它才能建出来的留在 `schema/`；
  只在测试里建 `platform_test_*` 库的进 `test-fixtures/`；已经不需要它也能建出当前结构的进 `history/`。
  开发初期没有线上历史包袱，退役脚本直接归档，不做「兼容保留」。

## 目录约定

| 文件 | 内容 | 性质 |
|---|---|---|
| `schema/00-create-databases.sql` | `platform` 自己的库（`platform_warzone` / `platform_config` / `platform_item` / `platform_gm` / `platform_mail` / `platform_zone`，`utf8mb4` + `utf8mb4_bin`） | **交付物** |
| `schema/10-platform-warzone.sql` | `platform` 自己的表：`warzone_revision` / `warzone_publication` / `warzone_publication_zone` / `warzone_publication_resource` / `warzone_rule` / `warzone_rule_group` | **交付物**；实现见 `../server-rpc` 的 `com.zyd.game.rpc.warzone.store`（`JdbcWarZoneStore` / `JdbcWarZoneRuleSource`） |
| `schema/11-platform-config.sql` | `platform` 自己的表：`gameplay_config_version`（每族一行的当前版本）/ `gameplay_config`（每族每版本的键值）/ `config_param`（运营参数 base 表）/ `config_override`（运营参数热改覆盖表，撤销不删行） | **交付物**；玩法配置实现见 `../misc` 的 `com.zyd.game.misc.gameplayconfig`，运营参数实现见 `com.zyd.game.misc.configparam` 与 `../gm` 的 `com.zyd.game.gm.configparam` |
| `schema/12-platform-item.sql` | `platform` 自己的表：`user_item`（**权威余额**，每个用户每个物品一行）+ `user_item_ledger`（**审计流水**，只追加、不汇总、不清理）+ `user_item_command`（**命令记录**，判重与结果，按时间清理） | **交付物**；实现见 `../mainserver` 的 `com.zyd.game.gameserver.user.item`（余额 `JdbcItemStore`，流水 `JdbcItemAuditStore`，判重 `JdbcItemCommandRecordStore`，ITEM01 已从 `misc` 迁入：写侧归游戏服，`misc` 只留共享模型）。只用单条 SQL，不用显式事务；**要不要审计由 `ItemDefine.storage` 声明**（余额始终在 `user_item`）；判重不能看流水 —— 纯余额形态在流水里没有行 |
| `schema/13-platform-gm.sql` | `platform` 自己的表：`gm_audit_log`（GM 每条请求一行的操作审计，只增不改）+ `gm_item_command`（GM 物品发放命令受理/派发状态机） | **交付物**；实现见 `../gm` 的 `com.zyd.game.gm.audit.JdbcAuditStore` 与 `com.zyd.game.gm.user.JdbcGmItemCommandStore`。GM 只连这个库，不碰玩家数据 |
| `schema/14-platform-mail.sql` | `platform` 自己的表：`gm_mail`（GM 发信写入，玩家在游戏内读/领取；邮件本身不存库，领取时才写 `user_item`） | **交付物**；实现见 `../misc` 的 `com.zyd.game.misc.mail.JdbcMailboxStore` 与 `../gm` 的 `com.zyd.game.gm.mail`。**不与 `user_item` 同事务** —— 邮件把「发」和「领」拆成两次独立动作。过期清理走离线 CLI `com.zyd.game.misc.mail.retention.MailRetentionMain`（按 `Idx_Expire`，默认 dry-run） |
| `schema/15-platform-zone-seq.sql` | `platform` 自己的表：`zone_user_seq`（每区一行的玩家 id 区内序号发号器，按号段批发） | **交付物**；实现见 `../mainserver` 的 `com.zyd.game.gameserver.id.ZoneUserSeqGenerator`。**序号必须在插入玩家行之前确定**，所以不能用 `AUTO_INCREMENT`；崩溃只浪费未用完的号段，不会重复发号 |
| `schema/16-platform-zone-node.sql` | 资源库：`nodeconfig`（节点目录）+ `zoneresource.NodeId`（归属列）+ 本地节点/回填。旧 `ZoneConfig.HostPort4*` 两列的删除在 `92-` 里（顺序原因，见文件头） | **本地开发用，不是交付物**（作用于外部资源库）；归属实现见 `../mainserver` 的 `com.zyd.game.gameserver.zone.LocalZoneMatcher#byNodeId` 与 `NodeDirectory` |
| `schema/90-external-schema-mirror.sql` | 外部工程各库中 **`platform` 代码实际读写的表**的当前结构镜像（库名已去掉 `pjc5` 前缀） | **本地开发用，不是交付物**（版权归原作者；权威来源 `server/db/**`） |
| `schema/92-local-resource-overlay.sql` | **资源库的本地化覆盖**：把物理库 / 逻辑库 / Redis / 连接池实现指向本机，并给出本地区服与合服单元 | **本地开发用，不是交付物**；唯一「本地怎么配」的出处。执行者见 `../mainserver/.../dev/LocalResourceDbInitializer` |
| `test-fixtures/95-test-fixture-zone-directory.sql` | 测试库 `platform_test_zone` 的 `ZoneConfig` / `ZoneResource`（**只含 `JdbcZoneDirectorySource` 读取的列**，不是镜像） | **只在真实库用例里用**；用例只在自己建的库里增删行，不碰 `resource` |
| `test-fixtures/96-test-fixture-config-cache.sql` | 测试库 `platform_test_config` 的 `CommonConfig` / `PackageStateConfig`（配置缓存用例用，只含被读取的列） | **只在真实库用例里用**（`JdbcConfigRowSourceTest`）；不碰 `resource` |
| `test-fixtures/97-test-fixture-zone-runtime.sql` | 测试库 `platform_test_zone_runtime` 的 `ZoneConfig`（**全列，含 `HostPort4<用途>` 动态列**）/ `ZoneConfigLegacy`（缺两列，验旧库兼容）/ `ZoneResource` / `ZoneMergeRecord` | **只在真实库用例里用**（`ZoneConfigRowTest`）；不碰 `resource` |
| `history/2026-11-25/98-item-commit-experiment.sql` | 测试库 `platform_item` 的实验表 `exp_item_plain` / `exp_item_guarded` / `exp_command` / `exp_ledger` / `exp_snapshot`：比较「两语句无事务 / 单语句多行 / 单语句带命令守卫 / 显式事务」四种提交方案 | **已退役，不是交付物**；结论已写进 `../docs/reliable-delivery-design-2026-11-24.md` §3.2.1，跑法见 `../mainserver` 的 `com.zyd.game.gameserver.dev.ItemCommitExperiment`（需要复跑时手工指定该绝对路径） |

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

**推荐：一条命令建好整个本地库**（含资源库 —— 它不在本目录，靠迁移链建）：

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
cd platform
mvn -B -o -q -pl mainserver dependency:build-classpath -Dmdep.outputFile=target\cp.txt -Dmdep.includeScope=test
$env:JAVA_HOME\bin\java.exe @..\platform-results\2026-11-17_local-resource-db\init-args.txt
```

它做六件事：`resource_struct.sql` → `resource_data.sql` → 32 个 `pjc5_resource.sql` →
`schema/92-local-resource-overlay.sql` → 用仓库外 properties 填 `PhysicalDbSource` 账号 →
`schema/` 下除 `92-` 外的全部建表脚本（`00-` / `10-`~`15-` / `90-`）。**口令只从仓库外的 properties 读**，本目录里没有、也不该有口令。
`init-args.txt` 里的 `--platform-db-dir` 指向 `platform/db/schema`（**不是** `platform/db`）。
细节与实测见 `platform-results/2026-11-17_local-resource-db/README.md`。

**只想手工跑本目录的脚本**（不建资源库）：

```powershell
$mysql = 'G:\mysql-5.7.44-winx64\bin\mysql.exe'
$cnf   = "$env:LOCALAPPDATA\mysql-client.cnf"     # 仓库之外，见 ../docs/database-schema.md §5
foreach ($f in Get-ChildItem 'G:\c5001D_JDK21\platform\db\schema' -Filter '*.sql' | Sort-Object Name) {
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" < `"$($f.FullName)`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$($f.Name)" }
}
```

文件名前缀就是执行顺序：`00` 建库 → `10` platform 自己的表 → `90` 本地镜像 →
`92` 资源库覆盖层（需要资源库已存在）。除 `92` 外都是幂等的（`CREATE ... IF NOT EXISTS`），
可以重复跑；`92` 全部是 `UPDATE` / `INSERT ... ON DUPLICATE KEY UPDATE`，也可以重复跑。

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
