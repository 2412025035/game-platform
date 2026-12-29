# 开服脚本职责拆分：交接单（2026-12-12）

> 给接手的会话/IDE 用。读完这一份就能继续，不需要回看聊天记录。
> 目标读者：下一个要动 `ops-toolkit` 里开服相关脚本的人。
> **状态：✅ 已交付（2026-12-12 完成；P0 / P1 / P2 与 §5 验收全部实测通过，验收清单见 §5）。**

## 1. 背景与已经定下的结论

原始诉求（用户原话）：

> 这个脚本不是重建，而是基础初始化，不能运行一下就把库全删掉。
> 应该区分出一个删档删库重建类似的脚本。而且需要更加严格的控制。

由此定下三条不可回退的结论：

1. **`OpenServerMain` 只做基础初始化**：把「空/半满实例」补全成「游戏服能启动」，**一条库都不删**；
2. **删档删库重建是另一个脚本** `RecreateServerMain`：要求显式 `--scope`、逐字复制的 `--confirm` 令牌，
   不给令牌只打印计划；
3. **「不破坏」是硬约束，不是约定**：不能静默覆盖、不能静默跳过、不能执行破坏性语句。

## 2. 已完成（`OpenServerMain` 改造完毕，编译通过）

文件：`ops-toolkit/src/main/java/com/zyd/game/gameserver/ops/OpenServerMain.java`

| # | 改动 | 位置 |
|---|---|---|
| 1 | 删除 `--recreate` 参数与 `dropManagedDatabases` 方法；步骤从 11 步缩到 10 步 | `Options`（L1118 起）、`run`（L497） |
| 2 | 类注释新增「这个脚本一条库都不删」章节，说明删档归 `RecreateServerMain` | L64–L77 |
| 3 | 语句级闸门 `DESTRUCTIVE_STATEMENT`：语句以 `DROP`/`TRUNCATE`/`DELETE`/`RENAME` 开头即整体失败 | 正则 L204，校验 `assertNonDestructive`（L684） |
| 4 | 闸门已接进三处执行点：结构脚本、玩家分片脚本、本地取值脚本 | `applySchemaScripts`（L602）、`applyPlayerSchema`（L651）、`applySeed`（L701） |
| 5 | 归属冲突检查 `assertZoneStateCompatible`：玩家库别名/单元/节点与已有登记不一致就失败（要改得加 `--force-zone`） | L743 |
| 6 | 关服状态即失败：已存在区服 `IsUsing=0` 时不再「打警告继续」，直接失败 | 校验 L1061、步骤 6 钩子 |
| 7 | 不静默跳过：缺内容表产物 / 缺本地取值脚本时**失败**，确实要跳过得显式 `--no-snapshot` / `--no-seed` | `publishSnapshot`（L983）、`applySeed`（L701） |
| 8 | 结论行区分：`--no-snapshot` 时输出 `OPEN_OK_NO_SNAPSHOT` + 警告，不伪装成全绿 | `run` 末尾 |
| 9 | 常量与工具方法改为包内可见，供 `RecreateServerMain` 复用：`RESOURCE_DB`(L117)、`LOCAL_EXTERNAL_DBS`(L159)、`LOCAL_EMPTY_DBS`(L167)、`run(Options)`(L497)、`exec`(L394)、`hostOf`/`portOf`/`isLocalHost`/`requireLocal`/`loadProperties`/`require` | 见左 |
| 10 | 注释里的步骤号全部对齐到 10 步制（`第 4/5/7/8 步` 等） | 全文 |

编译验证命令与结果：

```powershell
mvn -q -o -pl ops-toolkit -am -DskipTests compile   # 退出码 0
```

## 3. 未完成（按优先级）

> **执行状态（2026-12-12）**：P0 / P1 / P2 均已完成，§5 验收项全部实测通过；以下保留原始交接规格作为设计记录。实现上的补充：全量脚本破坏性预检提前到建连前，`scope=all` 的 `zone_u<unitId>` 在重建前恢复。旧入口 `LocalResourceDbInitializer --recreate` 的无令牌 DROP 分支也已移除：显式传入会以退出码 2 拒绝并指向 `RecreateServerMain`，该类现在只建不删并复用同一份库名清单与破坏性语句闸门。

### P0 · 实现 `RecreateServerMain`（尚不存在）

`OpenServerMain` 的 javadoc 已经 `{@link RecreateServerMain}`，但**这个类还没写**。
所以 `mvn -pl ops-toolkit javadoc:javadoc` / 发布构建会报 `reference not found`。
要么先建类，要么临时把这七处 `@link` 改成纯文本（L65、L115、L157、L165、L199、L495、L681；L282/L483/L691/L756 是纯文本，不受影响）。

**建议的实现规格**（按此实现，别自由发挥）：

包：`com.zyd.game.gameserver.ops`，与 `OpenServerMain` 同包（要复用它的包内常量与方法）。

参数（全部显式，无「猜」的默认值）：

| 参数 | 语义 | 约束 |
|---|---|---|
| `--db-properties=` | 同 `OpenServerMain` | 必填或走 `OpsEnv` |
| `--scope=zone\|player\|all` | 删哪一层 | **必填，无默认** |
| `--confirm=<token>` | 令牌，必须与脚本算出的字符串**逐字相同** | 不给 → 只打印计划，退出码 2 |
| `--dry-run` | 打印计划与令牌 | 不连库 |
| `--no-reinit` | 只删，不跑 `OpenServerMain.run` | 可选 |
| `--allow-remote` | 允许非本机 | 默认拒绝（同 `requireLocal`） |
| `--zone-id` / `--player-db` / `--unit-id` / `--node-id` / `--zone-db` | 与 `OpenServerMain` 同名同义 | 复用 `Options.parse` 的校验规则 |

`--scope` 的含义（**白名单，不允许用户传库名**）：

- `zone`：删 `resource`、`platform_warzone`、`platform_config`、`platform_gm`，删本区服的行
  （`zoneconfig` / `zone_user_seq` / `logicdbsource` 里的 `playerDb`）；
- `player`：只删 `playerDb`（`user_z<id>`）+ 该区服的 `zoneconfig` / `zone_user_seq` 行；
- `all`：`zone` + `player` + `LOCAL_EXTERNAL_DBS` + `LOCAL_EMPTY_DBS` + `zone_u<id>`（**复用这两份清单，别抄一份**）。

令牌规则（这是「严格控制」的核心）：

```text
token = "recreate:" + scope + ":zone=" + zoneId + ":dbs=" + 逗号连接的待删库名 + ":rows=" + 待删行摘要
```

- 计划里打印 `confirm=<token>`，用户必须复制粘贴到 `--confirm=`；
- 比较用 `equals`（**不要** `equalsIgnoreCase`，也**不要**接受前缀匹配、通配、`--force` 替代）；
- 令牌不匹配 → 打印计划 + 退出码 2，**一条 SQL 都不执行**。

执行顺序（每一步打印到 `System.out`，与其它 ops 工具同一约定）：

```text
1. 计划（含 token）
2. 令牌校验（不通过就退出）
3. 置 IsUsing=0（先掐入口，再删；避免「进程还在跑、库已经没了」）
4. DROP DATABASE（按 scope 白名单，逐个打印）
5. DELETE 区服行（zoneconfig / zone_user_seq / logicdbsource）
6. （默认）调用 new OpenServerMain().run(options) 重建并校验
7. 报告 RECREATE_OK / RECREATE_DRY_RUN
```

**必须有的自检**：

- 待删库名必须来自白名单 + 参数派生，**不允许**出现用户直接给的库名；
- `--scope=player` 时若 `playerDb` 等于 `resource` 直接拒绝；
- 删库前用 `information_schema.SCHEMATA` 确认库存在，不存在就打印 `absent` 而不是报错（幂等）；
- 口令只作为 `PreparedStatement` 参数，不进 SQL 文本、不进报告。

### P1 · 收敛 `scripts/init-local-db.ps1`

`scripts/init-local-db.ps1` 是另一套并行实现，`-Recreate` 会把 19 个库
一次性 `DROP`（L212–L233），而且自己抄了一份库名清单与 DDL 执行顺序（L235–L252）。
这正是用户说的「跑一下就把库全删掉」的风险源，且两边清单迟早不一致。

建议：**删掉脚本里的建库/建表/删库逻辑**，只保留 `docker compose up` + 等健康检查，
然后调用 Java 工具（正常初始化调 `OpenServerMain`，要删档调 `RecreateServerMain --scope --confirm`）。

### P2 · 本地实测（18 服）

前置：docker MySQL `127.0.0.1:3306`（容器 `zyd-game-mysql`），连接配置见
`ops-toolkit\target\open-server-test-db.properties`（构建产物，不在版本库；丢了就按
`url=jdbc:mysql://127.0.0.1:3306/resource?permitMysqlScheme=true` + `driver=org.mariadb.jdbc.Driver` 重建）。

运行（**注意 classpath 顺序**，见 §4 的坑）：

```powershell
mvn -B -o -q -pl ops-toolkit -am -DskipTests compile
mvn -B -o -q -pl ops-toolkit dependency:build-classpath -Dmdep.outputFile=target\cp.txt -Dmdep.includeScope=test
$cp = @(
  'ops-toolkit\target\classes','mainserver\target\classes','engine\target\classes',
  'engine-api\target\classes','misc\target\classes','data-support\target\classes',
  'protobuf-support\target\classes','config-tables\target\classes'
) -join ';'
$cp = "$cp;$(Get-Content ops-toolkit\target\cp.txt -Raw)"
& java '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp $cp `
  com.zyd.game.gameserver.ops.OpenServerMain `
  --db-properties=ops-toolkit\target\open-server-test-db.properties --zone-id=18 --dry-run
```

## 4. 环境坑（踩过，别再踩）

- **classpath 必须把各模块 `target/classes` 放在 jar 之前**。否则会加载到旧的 `mainserver` jar，
  现象是 `NoSuchMethodError`，报错点与真实原因无关。
- `ops-toolkit` 不声明 JDBC 驱动（`mariadb-java-client` 是 `runtime`），驱动由部署方 classpath 提供；
  `--db-properties` 里的 `driver=` 键是可选的，写了就要保证在 classpath 里。
- `target/open-server-test-db.properties` 里有明文口令，**只能留在构建产物目录**，不要拷进仓库。

## 5. 验收清单（改完逐条勾）

- [x] `OpenServerMain` 源码里搜 `DROP`，只应出现在 `DESTRUCTIVE_STATEMENT` 正则和注释里；
- [x] `--dry-run` 输出含 `mode=base-init（不删库）`，退出码 0，且没有连库；
- [x] 18 服跑通：输出 `OPEN_OK`、`VERIFY_OK`；
- [x] **连跑两次**：第二次不报错，`zoneconfig` 行打印「已存在：保留运营状态」，行数不变（幂等）；
- [x] 把某区服 `IsUsing` 手工改成 0 再跑：**失败**（不是警告），提示加 `--force-zone`；
- [x] 把 `zoneconfig.UserDbAlias` 改成别的库名再跑：**失败**，提示归属冲突；
- [x] 故意在某个 schema 脚本里加一条 `DROP TABLE`：**整体失败**且一条语句都没执行；
- [x] `RecreateServerMain` 不给 `--confirm`：退出码 2，只打印计划，库与行数不变；
- [x] `RecreateServerMain` 给错令牌：同上，退出码 2；
- [x] `RecreateServerMain --scope=zone --confirm=<正确令牌>`：删完自动重建并 `VERIFY_OK`。

## 6. 不要做的事（硬约束）

- **不要**给 `OpenServerMain` 加回任何删库/清表开关（哪怕叫 `--reset`、`--clean`、`--fresh`）；
- **不要**把 `DESTRUCTIVE_STATEMENT` 的匹配从「语句开头」放宽成「包含」——
  `ALTER TABLE … DROP COLUMN` 是 `DdlBatchMain` 的活，放宽会把结构演进也拦掉；
- **不要**把归属冲突/关服状态降级成 warning；
- **不要**在 `RecreateServerMain` 里接受用户直接传库名（只能 `--scope` + 参数派生 + 白名单）；
- **不要**让两个脚本各维护一份库名清单：`RESOURCE_DB` / `LOCAL_EXTERNAL_DBS` / `LOCAL_EMPTY_DBS` 只有一份。