# platform_config 库表（`11-platform_config.schema.sql`）

> **来源（2026-12-29 重组）**：原 `docs/reference/database-schema.md` §4.6b、§4.6e、§4.6f、§4.6j、§7.1、§7.2；正文原样迁移，小节号沿用原文。
> 入口见 `docs/reference/database-schema.md`。DDL 唯一出处：`db/schema/11-platform_config.schema.sql`。

### 4.6b `platform_config`（**`game-platform` 自己的库**，2026-11-20 加）

玩法配置的「版本登记 + 内容」。目的是让客户端只比版本，不必每次登录都拉全量：
客户端存 `(族, 版本)`，登录时报上来，一致就不下发内容。

| 表                        | 用途                                                               | 谁在用                                                               |
|---------------------------|--------------------------------------------------------------------|----------------------------------------------------------------------|
| `gameplay_config_version` | 每族一行：当前生效版本 + 内容摘要 + 谁改的 + 改了什么              | `JdbcGameplayConfigStore`（读）/ `JdbcGameplayConfigPublisher`（写） |
| `gameplay_config`         | 每族每版本一套键值（`Family` / `Version` / `ConfigKey` / `Value`） | 同上                                                                 |

DDL 出处：`game-platform/db/schema/11-platform_config.schema.sql`（**建库语句在 `00-server.create-databases.sql`**）。
四条设计约束写在该文件的注释里，这里只列判据：

- **版本与内容同库同事务**：分开提交会出现「版本涨了、内容还是旧的」，客户端会认为自己是新的、永远不再拉；
- **版本号由存储分配**（`SELECT ... FOR UPDATE` 后 +1），不靠 JVM 计数器；
- **幂等优先**：内容摘要与当前版本相同就<b>不写库、不涨版本号</b>（顺序写反了，重试会把版本号一路涨上去）；
- **空族一律拒绝**：发布一个空族等于把玩法配置清空，而它的表现是「线上玩法突然什么都不给」。

旧版本的行<b>不删</b>：客户端可能还在用旧版本，回滚也不用重新导入；代价是表随发布次数增长，
清理按 `PublishedAtMs` 归档，属运维动作（不在写入路径上做删除）。

读侧在 `misc` 的 `com.zyd.game.misc.gameplayconfig`（`GameplayConfigStore`，游戏服/GM/跨服/战斗服共用），
写侧是同一个包里的 `GameplayConfigPublisher`（受控发布角色用，**游戏服不要调**）。

### 4.6e `platform_config` 的运营参数三张表（2026-11-27 加；2026-12-09 加发布记录；2026-12-10 删掉到期）

运营参数（活动开关、消耗、概率这类「策划随时要改、又不能发版」的键）按**写入路径**分表，
每条路径一个写者：

| 表                     | 写者                                | 用途                                                                              |
|------------------------|-------------------------------------|-----------------------------------------------------------------------------------|
| `config_param`         | **导出流程 或 GM 一键发布**（见下） | base 值；带批次号 `Version` 与 `UpdatedAtMs`                                      |
| `config_override`      | **只有 GM**                         | 长期覆盖；带 `Operator` / `Reason` / `CreatedAtMs`，撤销 = `IsActive=0`（不删行） |
| `config_param_publish` | **只有 GM 一键发布**                | 每次发布一行：批次号、来源、sha256、解析/写入行数、操作员、原因                   |

生效值 = `override ?? base`，读取侧两条查询在内存合并（`CommonConfigCache` 已是「读快照 + 失败保留旧值」）。

**`config_param` 为什么现在有两个写者**（2026-12-09 用户定）：线上救火不想再走
「导出 → 生成增量 SQL → 人工执行 → 通知」四步，于是 GM 也能写 base。
两条路都遵守同一套规则：**只写变化行**（值没变的不碰 `UpdatedAtMs`）、批次号整批一个、
`config_override` 一行都不碰。GM 那条额外在**同一个事务**里写 `config_param_publish` ——
没有这条记录，事后无法回答「这批是导出写的，还是 GM 从哪个文件推的」。 **这也是这张表存在的唯一理由**：`config_param`
本身没有「谁改的」列，只留最后写者会丢历史。

**为什么覆盖不再有到期时刻（2026-12-10 删 `ExpireAtMs`）**：设计「临时覆盖」时以为
「到期自动失效」能防「忘了撤销」，实际带来的是更难查的问题 ——
同一个键可能同时存在「还没到期的旧覆盖」与「刚写的新覆盖」，谁是当前值要靠时间判断，
出事时第一反应是查时间而不是查人；「到期了」与「撤销了」在日志里也看不出区别，追责链断掉。
现在覆盖**一律长期生效，只有显式撤销才结束**；代价（忘了撤销）由两处兜：
GM 列表显示「写入时刻 · 已生效多久」（`overrideAtMs` / `overrideAgeMs`），
以及校验 SQL 第 2 条（把所有生效覆盖按写入时刻列出来）。 **升级注意**：旧库里 `IsActive=1` 且原本「即将到期」的覆盖会变成永久生效，升级后请跑一次那条
SQL 逐个确认。

**为什么不是一张表加「来源」列**：两个写者的生命周期不同 —— base 是整批覆盖，override 是单点、可撤销。
混在一起之后「这一行为什么是这个值」只能靠列的组合去猜，猜错的表现就是「我导了库怎么没生效」。

五条硬规则（工具与库脚本强制）：① `config_param` 只由那两条路径写，`config_override` 只由 GM 写；
② GM 改覆盖只能改白名单里的键（`gm.params.hotfix-keys`）；
③ override 只有两种状态：生效（`IsActive=1`）与已撤销（`IsActive=0`），**没有「自然到期」**；
④ 发布时必须报告被遮蔽的键；⑤ GM 发布默认 dry-run，且路径模式只允许配置里列出的根目录。

> **2026-12-10 定稿：这三张表要退场。** `config_override` 删除、`config_param` 并入
> `app_config` 的 `Scope='BIZ'`，GM 可改的通用配置按 **ENV / BIZ 两类 Scope** 划分
> （ENV 启动期读、可能要重启；BIZ 周期刷新）。分层、硬边界（哪些项**不能**进库）、
> 类型校验与版本行轮询见 **`docs/reference/config-strategy/ops-params.md` §9.3** —— 那是唯一出处，本节不重复。
> 现状与目标的差异只在「表」这一层：读侧 `override ?? base` 的合并、遮蔽报告都会随之一并消失。

已知边界：**同一 `(Env, TableName, ParamKey)` 同时最多一条 `IsActive=1`**，而 MySQL 5.7 没有部分索引
—— 这条由 GM 的写入路径保证（新增前先把旧的置 0），越界用 DDL 文件末尾的校验 SQL 第 1 条查出来
（应为 0 行）。

**实测**（2026-12-10，本机 MySQL 5.7.44）：`schema/11-platform_config.schema.sql` 连跑两遍退出码都是 0
（幂等）；`config_override` 删列后是 **8 列**，`Information_schema.COLUMNS` 里查不到 `ExpireAtMs`
（`JdbcConfigParamStoreTest.schemaHasNoExpireColumn` 守着）。
`misc` 的 `ConfigParamMergerTest`（8 条）、`JdbcConfigParamStoreTest`（10 条真库）、
`JdbcConfigParamOverrideWriterTest`（8 条真库）与 `gm` 的 `GmConfigParamServiceTest`、
`GmParamPublishDbTest`（4 条真库）全绿。

**实测**（2026-12-09，加 `config_param_publish` 之后）：`misc` 的
`JdbcConfigParamBaseWriterTest`（8 条真库）与 `gm` 的 `GmParamPublishDbTest`（4 条真库）
在新建的 `platform_test_configparambase` / `platform_test_gm_parampublish` 上全绿；
覆盖了「`config_param.Version` 与 `config_param_publish.BatchVersion` 是同一个数」、
「未变化的行 `UpdatedAtMs` 不被刷新」、「第二次发同一份文件不产生新批次也不写记录」。
敏感性验证：把「只写变化行」改成整批写，`secondPublishOnlyTouchesTheRowsThatChanged` 立刻红。

### 4.6f `platform_config` 的内容表快照表（2026-12-08 加，DDL 在 `schema/11-platform_config.schema.sql`）

内容表（Luban 产物）要「上传 → 立刻生效」，而 GM 与游戏服之间没有共享文件系统，
所以库里存一份**不可变快照**，游戏服按 `SnapshotId` 取内容：

| 表                | 写者                           | 用途                                                                 |
|-------------------|--------------------------------|----------------------------------------------------------------------|
| `config_snapshot` | **只有 GM**（上传 / 切换生效） | 一行一份快照（zip）+ 生效指针 `IsActive`；`(Env, SnapshotId)` 是主键 |

**行不可变**：`SnapshotId` 就是清单哈希，同一主键的内容必然相同，所以「回滚」= 把 `IsActive` 指回旧行，
不是改内容。上传走 `ON DUPLICATE KEY UPDATE` 只更新审计字段（`Operator` / `Reason`）。

**生效切换是一条 SQL**：`UPDATE config_snapshot SET IsActive = (SnapshotId = ?) WHERE Env = ?`
—— 同时把目标置 1、同环境其它行置 0。拆成「先清空再置 1」会在两步之间没有生效版本，
而那期间重启的游戏服会读不到配置。

**为什么不用自增 Id**：没人需要行号，而 `SnapshotId` 本身就是业务身份（与游戏服日志里的
`snapshot=` 同值），直接做联合主键更简单，也避免「要回读自增 id」这种必须同步写入的形态。

**热更链路**：GM 上传（写本表）→ GM「切换生效并通知」→ 对端 `reload.config` 带 `tablesSnapshotId`
→ 游戏服按 id 读本表 → 解包 → 校验 → 原子替换。逐台结论由 GM 展示（一台失败不影响其余台）。

写模式登记：`PlatformWriteModes` 里是 **IMMEDIATE**（GM 切完，游戏服立刻要能读到）。

**校验 SQL**（部署后跑；第 1 条必须返回 0 行，第 2 条只在「该环境一份生效快照都没有」时返回行）：

```sql
-- 1) 同一环境多个生效快照 —— 有人绕过了应用侧的单条条件 UPDATE
SELECT Env, COUNT(*) AS ActiveRows FROM config_snapshot
 WHERE IsActive = 1 GROUP BY Env HAVING COUNT(*) > 1;

-- 2) 有快照但一份都没生效的环境（只在首次上传前、或有人手工清过指针时出现）
SELECT s.Env, COUNT(*) AS RowsWithoutActive FROM config_snapshot s
 WHERE NOT EXISTS (SELECT 1 FROM config_snapshot a WHERE a.Env = s.Env AND a.IsActive = 1)
 GROUP BY s.Env;

-- 3) 当前生效的是哪一份（与游戏服启动日志的 snapshot= 核对）
SELECT Env, SnapshotId, Bytes, Operator, CreatedAtMs FROM config_snapshot WHERE IsActive = 1;
```

**实测**（2026-12-09，本机 MySQL 5.7.44）：`JdbcConfigSnapshotStoreTest`（10 条）覆盖
「切换把同环境其它行置 0」「重复上传同 id 只更新审计字段」「列表按上传时刻倒序」；
`ConfigSnapshotDbEndToEndTest`（4 条）走「上传 → 切换 → 游戏服按 id 读库 → 解包 → 校验 → 装载」全链路；
`GmConfigTableSnapshotDbTest`（5 条）验证 GM 上传写库与 apply 逐台结论。
敏感性验证：把 ACTIVE 那句 SQL 改成「先 `UPDATE ... SET IsActive=0 WHERE Env=?` 再置 1」，
`JdbcConfigSnapshotStoreTest` 的切换用例立刻红（两步之间没有任何生效行）。

### 4.6j `platform_config` 的通用配置三张表（`app_config` / `app_config_version` / `app_config_publish`，2026-12-10 加）

GM 可改的「通用配置」：ENV（环境配置，启动期读、可能要重启）与 BIZ（业务通用，周期刷新）
放**同一张表**、用 `Scope` 区分。分层定义与硬边界（哪些项**不能**进库）见
`docs/reference/config-strategy/ops-params.md` §9.3；DDL 的唯一出处是 `db/schema/11-platform_config.schema.sql`
（`app_config` 从 224 行起、版本行 243 行起、发布记录 253 行起），本节只列列与写者。

**`app_config`（唯一一张通用配置表）**

| 列                | 含义                                                                               |
|-------------------|------------------------------------------------------------------------------------|
| `Env`             | 环境（dev/test/prod）；主键第一列                                                  |
| `Scope`           | `ENV` / `BIZ`；决定「什么时候生效」                                                |
| `GroupName`       | 命名空间（`debug` / `item` / `activity` …）；**空串 = 全局**，GM 路径里用 `_` 表示 |
| `AppKey`          | 键                                                                                 |
| `AppValue`        | 值（字符串；类型由 `ValueType` 声明）                                              |
| `ValueType`       | `STRING` / `INT` / `LONG` / `BOOL`；写入时按它校验（`DEBUG=tru` 直接拒）           |
| `RestartRequired` | `1` = 改了必须重启才生效（ENV 类常见；BIZ 恒为 0）                                 |
| `UpdatedBy`       | 谁改的（GM 账号或 `export`）                                                       |
| `Reason`          | 为什么改（工单号/说明）                                                            |
| `UpdatedAtMs`     | 写入时刻（epoch 毫秒）                                                             |
| `Version`         | 批次号：整批发布一个号；单键改也分配一个号                                         |

主键 `(Env, Scope, GroupName, AppKey)`。

| 表                   | 写者                                                                | 用途                                         |
|----------------------|---------------------------------------------------------------------|----------------------------------------------|
| `app_config`         | **GM 通用配置接口**（`/api/gm/app-config` 的 PUT/DELETE）或导出流程 | 值本身；**没有覆盖层**，这一行就是生效值     |
| `app_config_version` | 同上（与 `app_config` 的写**同一事务**）                            | 版本行：每 `Env` 一行，`Version` 单调递增    |
| `app_config_publish` | 同上                                                                | 变更记录（只追加）：整批发布与单键改各写一行 |

**版本行机制（为什么能省掉 30 秒全表读）**：写侧在同一个事务里 `Version = max(now, old+1)`
（`SELECT ... FOR UPDATE` 分配，不会回退），读侧每 30 秒只 `SELECT Version FROM app_config_version`， **变了才拉全表**
。常态成本从「~20 KB / 30 秒」降到「1 行 / 30 秒」；版本号同时是对账依据：
GM 应答带 `configVersion=N`，游戏服 reload 后回报自己的 `loadedVersion`，对不上就是没刷到。
周期还加了 jitter，避免同批部署的进程同一毫秒打库。

**为什么单键改也写一行 `app_config_publish`**：`app_config` 只留最后写者（`UpdatedBy` 会被下一个人覆盖），
没有发布记录就无法回答「这个键是哪一批、从哪个来源改的」。单键改写 `Source='gm:single'`，
`BatchVersion` 等于该行 `app_config.Version`，于是「谁在哪一批改的」始终是一条链。
`Digest` 是该键内容的 sha256（整批发布时是整份文件的）。

**与 `table_reload_log` 的分工**：两者都是 GM 写的审计流水，但记的粒度不同 ——

|            | `table_reload_log`                                  | `app_config_publish`                                               |
|------------|-----------------------------------------------------|--------------------------------------------------------------------|
| 回答的问题 | **刷了哪张表**（活动参数宽表整表替换）              | **哪批改了哪些键**（通用配置）                                     |
| 一行对应   | 一次上传中的一张表                                  | 一个批次（整批发布或一次单键改）                                   |
| 目标       | 任意白名单活动参数表（`gm.table-reload.tables`）    | 固定三张 `app_config*` 表                                          |
| 内容变化   | `RowsWritten` / `RowsDeleted`（整表替换，含 prune） | `RowsParsed` / `RowsWritten` / `RowsDeleted` + `Source` / `Digest` |

同一个动作（GM 改了一个运营值）只会在其中一个留痕：改活动宽表走 `/api/gm/table-reload`，
改通用键走 `/api/gm/app-config`。

**实测**（2026-12-10）：`JdbcAppConfigStoreTest`（10 条真库，`misc`）覆盖版本单调、
upsert 不新增行、删不存在的键不 bump 版本、非法类型被拒、Scope 隔离、
publish 整表替换 + `RowsWritten`/`RowsDeleted`；`GmAppConfigServiceTest`（12 条，`gm`）覆盖
白名单 403、类型 400、BIZ 忽略 `restartRequired`、写后读回、删不存在 404。
`mainserver` 的 `AppConfigParamStoreTest`（4 条）与 `GameParamCacheTest`（新增 4 条，共 8 条）
覆盖「只取 BIZ」、全局项映射成 `global`、版本没变不拉全表。

### 7.1 `platform_config`（玩法配置的版本登记 + 内容，2026-11-20）

DDL：`game-platform/db/schema/11-platform_config.schema.sql`（建库语句在 `00-server.create-databases.sql`）。表结构与清单见
§4.6b。
实现：`game-platform/misc` 的 `com.zyd.game.misc.gameplayconfig` ——
`JdbcGameplayConfigStore`（只读，游戏服 / GM / 跨服 / 战斗服共用）与
`JdbcGameplayConfigPublisher`（写，受控发布角色用）。

四条实现约束（写错不会报错，只会让版本号与内容对不上）：

1. **版本与内容同一次事务提交**。分开提交会出现「版本已经涨了、内容还是旧的」，
   而客户端只比版本号 —— 它会认为自己是新的，**永远**不再拉内容。
2. **版本号在事务内分配**：`SELECT Version ... FOR UPDATE` 之后 +1。JVM 计数器重启归零，
   会让两份不同内容自称同一版本。
3. **先判幂等、再分配版本号**：内容摘要（`GameplayConfigDigest`）与当前版本相同就 **不写库、不涨版本号**
   。顺序写反了，「写库成功但应答丢失」的重试会把版本号一路涨上去，
   每涨一次所有客户端都要白拉一遍。
4. **空族一律拒绝**（`IllegalArgumentException`，消息里说清为什么）。发布一个空族等于把这一族清空，
   而它的表现是「线上玩法突然什么都不给」——那通常是发布脚本读错了文件。

**`INSERT IGNORE` 那个坑在这里的处置**（同 §7 末尾那条实测）：本表把「保证版本行存在」
做成**事务外的单条 upsert**（`ON DUPLICATE KEY UPDATE Version = Version`），
锁在语句结束即释放，随后的 `FOR UPDATE` 只做排他锁、不做锁升级 ——
既不会死锁，也不会像 `INSERT IGNORE` 那样把共享锁带进事务。用例
`concurrentPublishOfSameFamilyGetsDistinctVersions`（4 个线程并发发布同族）守着这条。

**校验**（真实库）：默认 `mvn -B -pl misc test` 等连本机真库、写入隔离库 `platform_test_*`（口径见 §5.5 与 `docs/current/verification.md`）；2026-11～12 的历史属性/旧 profile 实测记录见 `archive/module-docs/reference/database-schema-history-2026-12-29.md`。

**游戏服侧怎么接**（2026-11-20；2026-11-30 移到活动模块 `module.activity.config`）：
`mainserver` 的 `GameplayConfigCache` 只缓存<b>每族的当前版本</b>
（内容按需按版本号读库），随 `reload_config` 与 30 秒周期一起刷新；GM `config_version` 可查。
启用方式是 `-Dcom.zyd.game.gameplayConfig.dbProperties=<仓库外的 properties>`（**不设 = 不启用**，
`reload_config` / `config_version` 会明确写 `disabled`）。键名与校验见 `GameplayConfigDb`
（配了就必须生效：缺键/拼错一律启动期失败）。

### 7.2 旧运营参数两张表（已退出，历史）

> 2026-12-10 起由 §4.6j 的 `app_config` 取代；旧表定义与实现实测记录见 `archive/module-docs/reference/database-schema-history-2026-12-29.md`。
