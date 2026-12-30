# game-platform/db —— 建表 SQL 的专门目录

> **规则（2026-11-03 用户定）**：`game-platform` 相关的建表 SQL **一律放本目录**，不要写进 Markdown。
> 改表 = 改这里的 `.sql` + 改 `docs/reference/database-schema.md` 的清单，两处必须同时改。
> **LLM 导航（2026-12-29）**：目录结构/命名（目标库写文件名，脚本不写 `USE`）→ 分片库 DDL 执行 → 命名/大小写规则与实测 → 执行顺序（一键建库 / 手工）→ 写这里的 SQL 规则。


> **LLM 导航（2026-12-29 重组，LLM 先读）**：本文件是入口（目录结构/命名/大小写/写这里 SQL 的规则）；目录约定与执行顺序拆到 `db/docs/`，小节标题沿用原文。
>
> | 章节 | 文档 | 内容 |
> |---|---|---|
> | 目录结构、命名、大小写、写这里的 SQL | 本文件 | 文件命名（目标库写文件名）、表名小写列名驼峰、写 SQL 规则 |
> | 目录约定 | `db/docs/directory-conventions.md` | 一级目录与文件用途约定 |
> | 执行顺序 | `db/docs/execution-order.md` | 一键建库与手工执行的顺序 |



## 目录结构（2026-12-02 起）

```
game-platform/db/
├── schema/                    当前环境建库需要的 SQL（唯一执行入口）
│   ├── 00-server.create-databases.sql  只建库（不切库）
│   ├── 05-resource.schema.sql          资源库（resource）的最终结构（16 张表）
│   ├── 06-resource.schema.sql          资源库的运行期归属/租约（game_unit_lease / control_plane_unit_route）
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
`com.zyd.game.gameserver.ops.ddl.DdlBatchMain`（见 `docs/reference/user-guide/tasks-ops.md` §4.4）：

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

## 写这里的 SQL 时

- 当前需要的脚本写 `schema/`；**退役的脚本移到 `history/<日期>/`**，不要留在 `schema/` 里靠注释区分；
- 只写 **DDL**；`UPDATE` / `DELETE` / 数据初始化**不要**放这里（会重复执行、会改已有数据）；
- 口令、连接串里的账号、密文**一律不进仓库**（用 `--defaults-extra-file`，见文档 §5）；
- 表结构改动的**理由**写在 `docs/reference/database-schema.md`（为什么这么设计、失效条件），
  不要把长篇说明写入 `.sql` 注释 —— 但每条「不这么写会静默出错」的约束要留在建表语句旁边。
