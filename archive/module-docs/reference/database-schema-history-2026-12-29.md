# 数据库结构与初始化：历史迁移链、旧运营参数表与测试环境实测记录

> **归档说明（2026-12-29）**：从 `docs/reference/database-schema.md` 迁出的历史章节与已失效实测记录（保留原章节号）；只读历史，不作现行口径。现行数据库文档见原文件，测试口径见 `docs/current/verification.md`。

### 5.3 历史做法：按外部迁移链建（`server/db/**`，2026-12-02 起不再推荐）

> **本节的迁移链做法已退役**：资源库结构改由 `schema/05-resource.schema.sql` 给出（§5.0），
> 外部链不再参与建库。下面这段保留作历史参考 —— 只有在「需要对照外部工程的原始结构」时才用，
> 且**不要**把按它建出来的库直接交给当前代码（缺 `NodeId` / `UserDbAlias`，多出已删除的旧列）。

镜像文件（`90-`）只是「当前结构」的快照，**生产不要用它**，要按迁移链逐版本应用：

```powershell
$dbRoot = 'G:\c5001D_JDK21\server\db'
# 目录名是 yyyyMMdd_HHmmss，字符串排序即时间顺序；文件名 pjc5_<family>.sql 决定目标库
# （**文件名是外部工程的真名，保留 pjc5**；目标库名已按本项目约定去掉前缀，见 §3.1）
Get-ChildItem $dbRoot -Directory | Sort-Object Name | ForEach-Object {
  Get-ChildItem $_.FullName -Filter '*.sql' | ForEach-Object {
    $db = switch -Regex ($_.Name) {
      'pjc5_user\.sql'     { 'user' }
      'pjc5_account\.sql'  { 'account' }
      'pjc5_channel\.sql'  { 'channel' }
      'pjc5_zone\.sql'     { 'zone' }
      'pjc5_config\.sql'   { 'config' }
      'pjc5_warzone\.sql'  { 'warzone' }
      'pjc5_resource\.sql' { 'resource' }
      default              { $null }
    }
    if ($db) {
      & cmd /c "`"$mysql`" --defaults-extra-file=`"$cnf`" --database=$db < `"$($_.FullName)`""
    }
  }
}
```

## 原 §7.1 内的历史测试环境记录（2026-11-27 ～ 2026-12-28）

**校验**（真实库，2026-12-28 起默认启用）：

```powershell
mvn -B -pl misc test
```

默认由 Surefire 注入本机开发配置；显式 `-Dplatform.db.properties=<properties>` 可覆盖。它会自己建测试库 `platform_test_gameplayconfig`（执行的就是 `db/schema/11-platform_config.schema.sql`，
`USE` 换成测试库），**不会**碰生产库。判据：`JdbcGameplayConfigStoreTest` 7 条 +
`GameplayConfigDigestDiffTest` 7 条全绿（2026-11-20 实测 `OK (14 tests)`）。

**`-Dplatform.db.properties` 指向哪个库，取决于模块怎么用那个 URL**（2026-11-27 实测踩到）：

- **自己换库名**的用例（`mainserver` 的物品表、`misc` 的玩法配置、`server-rpc` 的测试库）
  只要账号能建库，URL 指向哪个库都行 —— 它们会把库名换成 `platform_test_*` 再执行建表脚本；
- **原样使用**的用例（`server-rpc` 的 `TestDatabases.platform()`：战区的 `warzone_rule*` /
  `warzone_publication*`）**必须让 URL 直接指向 `platform_warzone`**（2026-12-10 起这条要求已由
  自动换库名消化，见下）。指向 `platform_config` 时的
  报错是「Table 'platform_config.warzone_rule' doesn't exist」，看起来像「没建表」，
  实际是 properties 文件拿错了。

**2026-12-10 起：`server-rpc` 的这条要求取消了，一个配置来源就够**。四条改动：

1. **可以读现成的配置文件**：`-Dplatform.db.config=<application.yml>` 直接吃 `gm` 的那份配置
   （`gm/src/main/resources/application.yml`，部署目录里是 `conf/application.yml`），从中取
   `gm.audit.jdbc.*` / `gm.params.jdbc.*` / `gm.config-tables.jdbc.*` 的 `url/username/password`， **把库名换成
   `platform_warzone`** —— 因为那份配置写的是 `platform_gm`，而服务器地址与账号是同一套。
   支持 `${ENV:默认值}` 占位符；源码树里 `gm.version: @project.version@` 这种 Maven 过滤标记会先被加引号
   （否则 YAML 解析直接抛 `found character '@'`）。配置里 `driver` 留空时落成
   `org.mariadb.jdbc.Driver`（起子进程的用例要把这份 properties 抄给子进程，子进程对空 driver
   的默认值是仓库不带的 MySQL 驱动，会报「JDBC 驱动不在 classpath」）；
2. `TestDatabases.platform()` 在**没有**显式给 `-Dwarzone.db.properties` 时，会把 URL 的库名换成
   `platform_warzone`（`withDatabase`）—— 于是 `%TEMP%\platform.db.properties` 既能喂
   `mainserver` / `misc`（它们自己换库名），也能喂 `server-rpc`。显式给了专用属性时仍原样使用（老脚本不变）；
3. **表结构自动补齐**（`ensureWarzoneSchema`）：四张关键表（`warzone_rule` / `warzone_publication` /
   `cross_placement_revision` / `cross_shard_lease`）缺任意一张就建库并执行
   `db/schema/10-platform_warzone.schema.sql`（幂等 DDL，含 `PREPARE` 补列块）。
   原因：真库是逐步加表的，库早就建过但缺新加的 `cross_*` 表时报的是「Table 'cross_shard_lease'
   doesn't exist」，看起来像代码写错 —— 2026-12-10 实测踩到，15 条新用例全红在缺表上；
4. **库名防呆**：缺表且目标库名既不含 `warzone` 也不含 `test` 时**抛错并指名 URL**，
   而不是默默去 `user_z18` 这类库里建 `cross_*` 表。这同时把 2026-11-30 那个真实事故
   （专用属性误指 `platform_config`）从「23 条各自报 doesn't exist」变成**一条指名问题的错误**。

三级优先级（前面的赢了就用它）：`-Dwarzone.db.properties`（原样）→ `-Dplatform.db.properties`
（换库名）→ `-Dplatform.db.config`（读现成 YAML，换库名）。

> **口径更新（2026-12-28）**：默认构建由 Surefire 注入 `platform.db.properties`（指向
> `gm/gm-db.properties`），不再是“都不给 = 跳过”；缺配置 / 驱动 / 连库直接失败。战区测试库
> 统一换成隔离库 `platform_test_warzone`（自动补表），不再写业务库 `platform_warzone`。

实测（2026-12-10）：

```powershell
# 完全不给 properties，直接吃仓库里现成的 gm 配置（IDE / 部署机最省事的一种）
mvn -o -pl server-rpc clean install "-Dplatform.db.config=$PWD\gm\src\main\resources\application.yml"
#  → 253 条全绿、0 skipped（含 15 条承载/租约真库用例、TestDatabasesTest 5 条、起真进程的用例）

# 单份 properties（指向 platform_config）也一样
mvn -o -pl server-rpc clean install -Dplatform.db.properties=%TEMP%\platform.db.properties
#  → 247 条全绿、0 skipped（当时还没有 TestDatabasesTest）
```

另一个方向也验过：把 URL 指到一个**空库**（`platform_test_warzone_auto`，先 `DROP DATABASE`）→
自动建库 + 建 12 张表（含 `RangeConfig` / `SourceRuleNote` 两列）后 34 条全绿；
1:1 敏感性：去掉库名改写 → 三个真库类在 `@BeforeClass` 全红。

**开关仍在：`-Dwarzone.db.properties`（2026-11-30 引入）保留为可选覆盖**（未设时回退到
`platform.db.properties`）。原因见上：同一个属性名曾被两个模块按**不同库**使用，
现在这个矛盾由「自动换库名 + 自动补表」消化掉了，专用属性只用于「我想精确指定另一个库」。

**2026-12-10 起推荐：直接读现成的配置文件**（IDE / 部署机都不必再维护 properties）：

```powershell
mvn -o install -Preal-db-tests `
  -Dplatform.db.config=$PWD\gm\src\main\resources\application.yml `
  -Dgm.db.properties=%TEMP%\gm-db.properties
```

`gm` 自己的真实库用例仍走 `-Dgm.db.properties`（它连 `platform_gm`，与 `platform_warzone` 不是同一件事），
其中 `JdbcAuditStoreTest` / `JdbcGmItemCommandStoreTest` 认 `-Dgm.db.properties`，
而 `GmParamPublishDbTest` / `GmConfigTableSnapshotDbTest` 仍只认 `-Dplatform.db.properties`
（2026-12-10 实测：只给 `-Dplatform.db.config` 时它们 9 条被跳过 —— 不是失败，是没拿到连接）。
想一条命令把 gm 的真库用例也带上，就同时给两个键：

```powershell
mvn -o install -Preal-db-tests `
  -Dplatform.db.config=$PWD\gm\src\main\resources\application.yml `
  -Dplatform.db.properties=%TEMP%\platform.db.properties `
  -Dgm.db.properties=%TEMP%\gm-db.properties
```

`-Dwarzone.db.properties` / `-Dplatform.db.properties` 两种写法仍然可用：前者表示「战区库放在另一台
服务器 / 另一个账号」，后者是「已有脚本只传一个键」。

**另一种做法：一个库装全部 schema，properties 指向同一个库**（2026-12-09 实测）。
适合「只想一条命令跑完全部真库用例、又不想维护三份文件」的验证场景（不要用于生产）：

```powershell
# 建一个空库，然后按文件名顺序应用 schema（00 只建库，单独执行；其余都落到这个库）
#   05-resource → 06-resource → 10-platform_warzone → 11-platform_config
#   → 13-platform_gm → 14-platform_pay → 20-user_z → 92-resource.local-overlay
# 实测：7 个脚本退出码全 0，得到 42 张表；warzone_rule* / config_snapshot / cross_shard_lease 都在。
# 跑全量（未给 warzone.db.properties 时 server-rpc 回退到 platform.db.properties，所以一个键就够）：
mvn -o clean install -Preal-db-tests `
  -Dplatform.db.properties=%TEMP%\verifyall.db.properties `
  -Dgm.db.properties=%TEMP%\verifyall.db.properties
```

实测（2026-12-09）：全量 **3443 条用例**，`server-rpc` 232 条全绿、`mainserver` 1025 条全绿；
只给 `-Dplatform.db.properties` 时 `gm` 有 **11 条审计用例被跳过**（`JdbcAuditStoreTest` 认
`gm.db.properties`），补上 `-Dgm.db.properties` 后单独跑 `-pl gm` 是 **200 条 / 0 跳过**。
留底 `platform-results/2026-12-09_config-snapshot-db-verify/`。

**两条代价**（都实测过）：

- **warzone 真库用例会写行、不幂等**：`JdbcPlacementStoreTest` 断言「第一条 placement 的 Version 是 1」，
  在同一个库上第二次跑会读到残留（实测 `expected:<1> but was:<7>`）。合并库只用于一次性验证，
  重跑前先重建库；
- 合并库只有一套 `lower_case_table_names` 与库级 collation，「分库部署」本身（每个库各自的
  collation）测不出来 —— 生产前仍要用三份 properties 各指各的库跑一次。

> **历史记录（2026-12-28 已失效）**：以下“`-Preal-db-tests` 不能省 / 缺省跳过”为旧口径记录。
> 现行口径见 §5.5：`misc` 的 MariaDB Connector/J 默认进入测试作用域，默认 `mvn test` 直接连
> 本机真库，缺配置 / 驱动直接失败。

**`-Preal-db-tests` 不能省**（2026-11-30 实测，历史）：`misc` 的 `pom.xml` 把 JDBC 驱动放在该 profile 的
测试作用域里（MySQL Connector/J 是 GPL-2.0，不能进默认依赖）。省掉它时 `misc` 是 **268 条 / 6 skipped**，加上才是 **291 条 /
0 skipped** —— 差的 23 条正是真库断言，
而「跳过」在报告里看着和「通过」几乎一样。

实测（2026-11-30，一条命令）：`server-rpc` 由「207 条 / 23 errors」变为 **207 条 / 0 失败 / 0 跳过**
（此前 `WarZonePublishRoleTest` 与 `JdbcWarZoneStoreTest` 各自读旧属性，一个被静默跳过、
一个连错库），全量 17/17 `BUILD SUCCESS`。 **这属于「跳过看起来像通过」的典型形态**：真库断言一条没跑，报告却是绿的。

### 7.2 `platform_config` 的运营参数两张表（2026-11-27；2026-12-10 起由 `app_config` 取代）

> **状态（2026-12-10）**：本节描述的旧表 `config_param` / `config_override` 已定退出，
> 通用配置改由 `app_config`（ENV / BIZ）承载，列与写者见 **§4.6j**，分层边界见
> `docs/reference/config-strategy.md` §9.3。下面的记录保留为历史。

DDL：`game-platform/db/schema/11-platform_config.schema.sql` 末尾（表结构与四条硬规则见 §4.6e）。
状态说明，避免下一个人误以为已经能用：

- **已做**：
    - DDL（本机 MySQL 5.7.44 连跑两遍退出码 0，幂等）+ 本文件与 `docs/reference/config-strategy.md` §9 的口径对齐；
    - **导出侧写 base**：`config-export` 的 `ParamPublishMain` 生成只写 `config_param` 的增量 SQL，
      并报告被 GM 覆盖遮蔽的键（`docs/reference/config-strategy.md` §10 有用法、实测与三条边界）；
    - **读取侧**（2026-11-27）：`misc` 的 `com.zyd.game.misc.configparam` ——
      `ConfigParamStore`（只读）+ `JdbcConfigParamStore`（两条查询：本环境全部 base、本环境
      `IsActive=1` 且未到期的覆盖）+ `ConfigParamMerger`（`override ?? base` 合并，纯函数）。 **16 条用例**（合并规则 7 + 真库
      9，真库实测 2026-11-27 全绿）。
      四条规则：覆盖优先、到期即失效（判据 `ExpireAtMs > now`，不看 `IsActive`）、
      只有覆盖没有 base 的键也保留（GM 的动作必须立刻生效）、同一键两条生效覆盖直接抛。
- **未做**：任何真正的消费方 —— 游戏服还没读这些参数。
- **已完成（2026-11-27）**：GM 侧的读写接口 —— `game-platform/gm` 的 `com.zyd.game.gm.configparam`
  （`GET /api/gm/config-params` 要 `GM_VIEWER`；`PUT` / `DELETE` 要 `GM_OPERATOR`），
  写要过 `gm.params.hotfix-keys` 白名单、到期时刻默认 24 小时且上限 30 天、撤销不看白名单且不删行。 **默认关闭**（
  `gm.params.enabled=false`，关着时接口 404）。用例 18 条（服务层 11 + 控制器 7），
  另加 `GmApplicationTest` 2 条（关闭时 404、只读角色不能 PUT/DELETE）。
  界面：GM 管理端第 5 个页面「运营参数」。
  写侧实现在 `misc` 的 `configparam.publish`（`ConfigParamOverrideWriter`，7 条真库用例）。
- **游戏服侧已接（2026-11-27；2026-11-30 移到活动模块）**：`mainserver` 的
  `com.zyd.game.gameserver.module.activity.config` 新增
  `GameParamDb`（连接配置，`-Dcom.zyd.game.params.dbProperties`，**默认不启用**、配了就必须生效、
  显式加载 `driver` 并指名类名）/ `GameParams`（不可变快照 + 类型化取值）/ `GameParamCache`
  （启动加载 + 30 秒周期刷新 + **失败保留旧快照** + 状态串）。挂进 `ActivityConfigCaches`：
  `print_info` 多了 `activityConfig: gameplayConfig[...] params[env=… keys=N rounds=… failures=…]` 一行，
  `reload_config` 的应答里带上活动配置的刷新摘要。 **20 条用例**（`GameParamsTest` 8 + `GameParamCacheTest` 4 +
  `GameParamDbTest` 8）。
  两次 1:1 敏感性：失败时清空快照 → `failedReloadKeepsThePreviousSnapshot` 红；
  类型不对静默退回默认值 → `badNumberIsLoud` 红。
  真库探针实测：`status=env=dev keys=2 rounds=1 failures=0`、`openCost=200`、`enabled=true`、
  缺失键走默认值 42；再插一条 GM 覆盖（180）后重跑 → `openCost=180`（`override ?? base` 生效）。
- **仍未做**：还没有任何**业务决策**读这些参数（现在只有 `reload_config` 状态与运维排查在用）。
  下一个真实消费点需要一个产品决定（例如「GM 每日发放上限」或「物品写缓存刷库间隔」）。
