# platform/db —— 建表 SQL 的专门目录

> **规则（2026-11-03 用户定）**：`platform` 相关的建表 SQL **一律放本目录**，不要写进 Markdown。
> 改表 = 改这里的 `.sql` + 改 `../docs/database-schema.md` 的清单，两处必须同时改。
> 规则原文见 `.github/copilot-instructions.md` §八。

## 目录约定

| 文件 | 内容 | 性质 |
|---|---|---|
| `00-create-databases.sql` | `platform` 自己的库（`platform_warzone` / `platform_config` / `platform_item` / `platform_gm`，`utf8mb4` + `utf8mb4_bin`） | **交付物** |
| `10-platform-warzone.sql` | `platform` 自己的表：`warzone_revision` / `warzone_publication` / `warzone_publication_zone` / `warzone_publication_resource` / `warzone_rule` / `warzone_rule_group` | **交付物**；实现见 `../server-rpc` 的 `com.zyd.game.rpc.warzone.store`（`JdbcWarZoneStore` / `JdbcWarZoneRuleSource`） |
| `11-platform-config.sql` | `platform` 自己的表：`gameplay_config_version`（每族一行的当前版本）/ `gameplay_config`（每族每版本的键值）/ `config_param`（运营参数 base 表）/ `config_override`（运营参数热改覆盖表，撤销不删行） | **交付物**；玩法配置实现见 `../misc` 的 `com.zyd.game.misc.gameplayconfig`，运营参数实现见 `com.zyd.game.misc.configparam` 与 `../gm` 的 `com.zyd.game.gm.configparam` |
| `12-platform-item.sql` | `platform` 自己的表：`user_item`（**权威余额**，每个用户每个物品一行）+ `user_item_ledger`（**审计流水**，只追加、不汇总、不清理）+ `user_item_command`（**命令记录**，判重与结果，按时间清理） | **交付物**；实现见 `../mainserver` 的 `com.zyd.game.gameserver.user.item`（余额 `JdbcItemStore`，流水 `JdbcItemAuditStore`，判重 `JdbcItemCommandRecordStore`，ITEM01 已从 `misc` 迁入：写侧归游戏服，`misc` 只留共享模型）。只用单条 SQL，不用显式事务；**要不要审计由 `ItemDefine.storage` 声明**（余额始终在 `user_item`）；判重不能看流水 —— 纯余额形态在流水里没有行 |
| `13-platform-gm.sql` | `platform` 自己的表：`gm_audit_log`（GM 每条请求一行的操作审计，只增不改）+ `gm_item_command`（GM 物品发放命令受理/派发状态机） | **交付物**；实现见 `../gm` 的 `com.zyd.game.gm.audit.JdbcAuditStore` 与 `com.zyd.game.gm.user.JdbcGmItemCommandStore`。GM 只连这个库，不碰玩家数据 |
| `90-external-schema-mirror.sql` | 外部工程各库中 **`platform` 代码实际读写的表**的当前结构镜像（库名已去掉 `pjc5` 前缀） | **本地开发用，不是交付物**（版权归原作者；权威来源 `server/db/**`） |
| `92-local-resource-overlay.sql` | **资源库的本地化覆盖**：把物理库 / 逻辑库 / Redis / 连接池实现指向本机，并给出本地区服与合服单元 | **本地开发用，不是交付物**；唯一「本地怎么配」的出处。执行者见 `../mainserver/.../dev/LocalResourceDbInitializer` |
| `95-test-fixture-zone-directory.sql` | 测试库 `platform_test_zone` 的 `ZoneConfig` / `ZoneResource`（**只含 `JdbcZoneDirectorySource` 读取的列**，不是镜像） | **只在真实库用例里用**；用例只在自己建的库里增删行，不碰 `resource` |
| `96-test-fixture-config-cache.sql` | 测试库 `platform_test_config` 的 `CommonConfig` / `PackageStateConfig`（配置缓存用例用，只含被读取的列） | **只在真实库用例里用**（`JdbcConfigRowSourceTest`）；不碰 `resource` |
| `97-test-fixture-zone-runtime.sql` | 测试库 `platform_test_zone_runtime` 的 `ZoneConfig`（**全列，含 `HostPort4<用途>` 动态列**）/ `ZoneConfigLegacy`（缺两列，验旧库兼容）/ `ZoneResource` / `ZoneMergeRecord` | **只在真实库用例里用**（`ZoneConfigRowTest`）；不碰 `resource` |
| `98-item-commit-experiment.sql` | 测试库 `platform_item` 的三张实验表 `exp_item_plain` / `exp_item_guarded` / `exp_command`：比较「两语句无事务 / 单语句多行 / 单语句带命令守卫 / 显式事务」四种提交方案 | **只在本地或联调库用，不是交付物**；跑法见 `../mainserver` 的 `com.zyd.game.gameserver.dev.ItemCommitExperiment`，结论见 `../docs/reliable-delivery-design-2026-11-24.md` §3.2.1 |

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
`92-local-resource-overlay.sql` → 用仓库外 properties 填 `PhysicalDbSource` 账号 →
本目录的 `00-` / `10-` / `90-`。**口令只从仓库外的 properties 读**，本目录里没有、也不该有口令。
细节与实测见 `platform-results/2026-11-17_local-resource-db/README.md`。

**只想手工跑本目录的脚本**（不建资源库）：

```powershell
$mysql = 'G:\mysql-5.7.44-winx64\bin\mysql.exe'
$cnf   = "$env:LOCALAPPDATA\mysql-client.cnf"     # 仓库之外，见 ../docs/database-schema.md §5
foreach ($f in Get-ChildItem 'G:\c5001D_JDK21\platform\db' -Filter '*.sql' | Sort-Object Name) {
  & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" < `"$($f.FullName)`""
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$($f.Name)" }
}
```

文件名前缀就是执行顺序：`00` 建库 → `10` platform 自己的表 → `90` 本地镜像 →
`92` 资源库覆盖层（需要资源库已存在）→ `95/96/97` 测试样例。
除 `92` 外都是幂等的（`CREATE ... IF NOT EXISTS`），可以重复跑；`92` 全部是
`UPDATE` / `INSERT ... ON DUPLICATE KEY UPDATE`，也可以重复跑。

`95-` 只有在要跑真实库用例时才需要（`JdbcZoneDirectorySourceTest` 会自己执行它）。
它建的是**独立测试库** `platform_test_zone`，与 `resource` 无关 —— 不要把它当成资源库的结构镜像。

**已验证（2026-11-03，改名后重跑）**：三个文件在本机 MySQL 5.7.44 上依次执行，退出码均为 0，
建出 9 个库 / 22 张表（`user` 6 / `account` 6 / `channel` 2 / `zone` 2 / `config` 2 / `warzone` 1 /
`userlog` 1 / `zonelog` 1 / `platform_warzone` 1）；`userdata` 的
`IdCard` / `LatestDeviceInfo` / `SdkUserId` / `PackageId(varchar 50)` 齐全。
日志：`platform-results/2026-11-03_DB-schema/02-renamed-and-verified.log`。

> 执行时发现一处**原迁移脚本建不出来**：`business_open_record` 把可空列放进主键
> （MySQL `ERROR 1171`）。`90-` 里已补成 `NOT NULL` 并注明差异，见 `../docs/database-schema.md` §6。

## 写这里的 SQL 时

- 只写 **DDL**；`UPDATE` / `DELETE` / 数据初始化**不要**放这里（会重复执行、会改已有数据）；
- 口令、连接串里的账号、密文**一律不进仓库**（用 `--defaults-extra-file`，见文档 §5）；
- 表结构改动的**理由**写在 `../docs/database-schema.md`（为什么这么设计、失效条件），
  不要把长篇说明写入 `.sql` 注释 —— 但每条「不这么写会静默出错」的约束要留在建表语句旁边。
