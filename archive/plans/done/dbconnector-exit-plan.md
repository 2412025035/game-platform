# 退出 `dbconnector`：切片计划（2026-11-19）

> 本文是 `archive/plans/done/dependency-exit.md` §2 第 1 行（`dbconnector`）的**施工计划**。
> 结论先说：这**不是**「换 13 个类」，而是把「数据库访问层」整体换成自有实现 ——
> 配置树、连接路由（含分片）、查询门面、资源库读取、口令解密。按 5 片推进，每片都要能编译、
> 能回滚、能跑全量用例 + 端到端探针。

## 0. 一句话状态

| 项 | 现状 |
|---|---|
| 依赖 | `com.legacy.common:dbconnector:1.2.25`（无 `<licenses>` 声明 → 发行阻断） |
| 规模（实测 2026-11-19） | 平台代码里 **101 处引用 / 45 个文件**，涉及 13 个类型 |
| 能否小步替换 | **不能**（见 §2 的两处硬耦合）；只能按 §4 的片整体推进 |
| 已有地基 | `data-support`（JDBC 查询/映射/事务回调 + HikariCP 建池）已就位 |
| **进度** | **S1–S5 已完成（2026-11-19）**：`db/crypto` + `db/conf` + `db/config` + `db/group` + `db/runtime`；主源码树零 `dbconnector` 引用；**连 test 作用域也已删除**（三条 parity 改成 golden 向量，见 §15）。端到端探针 `LAUNCHER_OK` + 证据落盘（见 §14）。**S5 顺带修掉一个 S3/S4 引入的行为回退**：连接池去重（14 个逻辑库共用 1 个池）与库名按借连接下发 |
| 剩余债 | **无**（`dbconnector` 已从本模块的依赖树里完全消失；下一片是 `utils` + `kumonitor-core`） |

## 1. 实测盘点（2026-11-19，`game-platform/**/*.java`）

| 类型 | 引用次数 | 说明 |
|---|---|---|
| `Db` | 27 | 查询门面（`executeCommand` / `executeQueryObject*` / `getMasterDbCommands`） |
| `DbManager` | 17 | 进程级单例：`init(DbResource)` / `getDb` / `getDbGroup` / `destroy` |
| `DbNames` | 13 | 库组别名常量（`resource` / `config` / `user` / `zone` / …） |
| `DbGroup` | 11 | 库组：`getDefaultDb` / `getDb(shardingId)` / `getDbs(regex)` |
| `ResultSetConvertor` | 10 | 单行/多行转换（继承 commons-dbutils 的 `ResultSetHandler`） |
| `DbCommands` | 5 | `Db` 的父接口 |
| `DbResource` | 4 | 资源库配置树的入口（`reload()` 之后产出 `DbGroupInfo` 集合） |
| `ConnPoolInfo` | 4 | 建池参数（className / driver / url / user / password / properties） |
| `SimpleDb` | 3 | 单连接 `Db` 实现（无池） |
| `RowVisitor` | 2 | 逐行回调 |
| `DbInfo` / `DbGroupInfo` | 2 / 2 | 配置树中间节点 |
| `ConnPool` | 1 | 连接池端口 |

**用不到的能力**（本工程 0 次调用，移植时可先不做）：`executeQueryTable`（`ArrayTable`/`Table`/`Row`）、
`getTransactionDbCommands`、`DbGroup.getDb(long)` / `getDb(Object)` / `getDbs(regex)` 的直接调用、
`DbManager.walkMonitor`、`DbManager.reload`。

## 2. 两处「不能单独切」的硬耦合（决定切片边界）

1. **`ResultSetConvertor` 的两个 `ResultSetHandler` 字段是包私有的**（`firstRow2Object` /
   `rowByRow2ObjectList`），被 `AbstractDbCommands` 直接使用。所以在 `Db` 还是外部类型时，
   **自有 `ResultSetConvertor` 传不进去**（参数类型不兼容）。
2. **`DbResource` 的构造器参数是 `com.legacy.common.resource.ResourceRoot`**，而
   `ResourceRoot` / `ResourceConf` / `PwdCryptHelper` **与 `dbconnector` 在同一个 jar 里**
   （`jar tf` 实测）。所以自有 `ResourceRoot` 也进不去 `DbResource`。

**结论**：`Db` 门面、`ResultSetConvertor`、`ResourceRoot` 三者必须与 `DbResource` 同片替换。
这也是为什么 `archive/plans/done/dependency-exit.md` 把它标成「中高」而不是「低」——难度不在行数。

## 3. 顺带要退的：`com.legacy.common.resource`（同一个 jar）

| 类 | game-platform 里的引用 | 备注 |
|---|---|---|
| `ResourceRoot` | 3 个文件（`MyResourceRoot` / `RedisConfigLoader` / `ConfigCaches`） | `createInstance(appScopes, driver, url, user, password, cipherPwd)` |
| `ResourceConf` | 1 个文件（`RedisConfigLoader`） | 按「精确行优先、通配行兜底、appScope 过滤」查 `resourceconf` 表 |
| `PwdCryptHelper` / `CryptUtil` | 0 处直接引用（**由 `dbconnector` 内部调用**） | **口令解密**：`PhysicalDbSource.AccountLevelN` 里是加密串 |
| `Scopes` / `Resource` / `IResourceConfGetter` | 0 处 | 内部使用 |

**最大的单点风险是口令解密**：算法必须与外部实现**逐字节一致**，否则现象是「连不上库 / 账号密码错」，
而错误信息看起来完全不像「解密算法不同」。

**做法（S1 的第一件事）**：写一条**解密对照用例** —— 同一段密文，外部 `PwdCryptHelper` 与自有实现
必须得到同一明文；再补一条「用解密后的口令真的能连上本机库」。这条用例不通过，S1 不许开始。

## 4. 切片（每片都能编译 + 回滚）

| 片 | 内容 | 验收标准 |
|---|---|---|
| **S1** | 自有 `resource` 包：`ResourceRoot` / `ResourceConf` / `Scopes` / `PwdCryptHelper`（+ `CryptUtil`） | 解密对照用例通过；`resourceconf` 查询对照（同一组键，外部与自有结果相同）；全量用例绿 |
| **S2** | 自有配置树：`DbResource` → `DbGroupInfo` → `DbInfo` → `ConnPoolInfo`（含 `LogicDbSource` / `PhysicalDbSource` 读取、`${IP}`/`${Port}` 替换、`accountLevel` 选账号） | **对照用例**：同一份资源库，自有树与外部 `DbResource` 的「库组 / 库 / 池参数」逐项相等（口令只比「解密后相等」，不打印） |
| **S3** | 自有运行期：`ConnPool`（建在 `data-support` 的 Hikari 上）+ `Db` / `DbCommands` / `DbGroup` / `DbManager` | 三种库组实现可用（见 §5）；`jdbc-support` 的查询/映射复用；`DbManager` 生命周期用例（init/destroy 幂等、重复 init 抛） |
| **S4** | 45 个文件的 import 切到自有包；`pom.xml` 删 `dbconnector` | `mvn -o -pl mainserver dependency:tree` 里没有 `com.legacy.common:dbconnector`；全量用例绿 |
| **S5** | 端到端 + 落盘留底 | `ServerLauncherProbe` → `LAUNCHER_OK`；真实库用例（`-Dplatform.db.properties`）绿；证据进 `platform-results/<时间戳>-dbconnector-own/` |

**顺序不能改**：S1 的解密不通过，S2 的池参数就是错的；S2 的对照不过，S3 的路由没有可信输入。

## 5. 必须实现的三种库组（实测自基线 `resource_data.sql`）

| 库组 | 实现类 | 分治策略 |
|---|---|---|
| `%`（默认）/ `memory` / `game-platform` | `SingleDbGroup` | 一个库 |
| `sdk` / `zone` / `zonelog` | `IdSingleDbGroup` | 按 id 区段选一个库 |
| `account` / `user` / `userlog` | `IdSegmentHashDbGroup` | 先分段再哈希 |

对应配置键：`dbGroupClassName` / `availableIdRanges` / `segmentedStep` / `hashDivisor`。
**这三个实现的选库算法必须写成对照用例**（同一 id → 外部实现与自有实现必须选到同一个库名），
否则「玩家数据写进了别的库」这种缺陷在生产上只会表现为「查不到数据」。

## 6. 风险登记

| 风险 | 触发条件 | 处置 |
|---|---|---|
| 口令解密不一致 | 密文算法细节（填充、编码）没对齐 | S1 的对照用例；失败现象是「账号密码错」，别去查网络 |
| 选库算法不一致 | `IdSegmentHashDbGroup` 的哈希/取模细节没对齐 | S3 的对照用例（同一 id → 同一库名） |
| `enableJdbcMonitor` 打开 | 本工程已退 `jdbcmonitor`/`p6spy` | 自有实现遇到 `enableJdbcMonitor=true` **启动期失败**并指名库组（与 `jdbc-pool` 的 `HikariPools.checkUrlServable` 同一口径） |
| 主从 | 基线 `enableMasterSlave` 默认 true，但 `connPoolInfos` 只有主库 | 先按「只连主库」实现；遇到多池配置再按 §3 的方式显式失败 |
| 事务 | 游戏服约定不开显式事务；GM/离线路径可能用 | S3 前先 `grep` `setAutoCommit` / `commit` / `rollback`（当前 `mainserver` 为 0 处） |

## 7. 现在就能做的第一件事

**S1 的解密对照用例**（不改生产代码）：
1. 从资源库取一条 `PhysicalDbSource.AccountLevelN`（本机库可用）；
2. 用外部 `PwdCryptHelper.decryptPassword(cipher, true)` 得到明文 A；
3. 把算法抄进自有实现（或先写一个空壳），断言得到同一明文；
4. 再用 A 连一次本机库，`SELECT 1`。

这条用例一旦写出来，「算法抄错」就不再是风险，而是一个能复现的红灯。

## 8. S1 第 1 步已落地（2026-11-19 01:50）

| 产物 | 内容 |
|---|---|
| `mainserver/.../db/crypto/PwdCrypt.java` | DES/ECB/PKCS5Padding + 大写十六进制；密钥是 16 个 ASCII 字符（**2026-12-03 已换成中性值**，见本节末尾）；不打印口令 |
| `mainserver/.../db/crypto/PwdCryptTest.java` | 5 条：4 组「密文 → 明文」向量、小写密文、加密回同一向量、往返、坏密文响亮失败 |

**向量（按当前密钥生成，已钉进用例）**：

```
pwd123           → A3894410AD48D3C8
Abc_9876         → 630095B9CBAC0AB3B12A7E7E7C2A1588
x                → 7862EFC854E59D14
0123456789abcdef → 96B9DBC6DC75A5D3145B0013409CB595B12A7E7E7C2A1588
```

**实测**：`mvn -o -pl mainserver test -Dtest=PwdCryptTest` → `Tests run: 5, Failures: 0, Errors: 0`。
这钉住的是「密钥 + 变换 + 编码」三件事，任何一件变了向量就对不上。

> **2026-12-03 密钥轮换**：旧密钥字面量是原公司的标识串，已换成中性值。副作用是
> **用旧密钥加密的密文解不开** —— 已有部署升级前必须用运维工具按新密钥重加密
> `PhysicalDbSource.AccountLevel1..3`（或本地临时把 `cipherPwd` 置 `false` 存明文）。
> 失败点在 `ResourceDbConfigLoader` 读资源库那一步，报错会指名库组与库别名。

**下一步（S1 剩余）**：把 `ResourceRoot` / `ResourceConf` / `Scopes` 也做成自有实现，
并用「同一组键、同一份资源库 → 同一结果」的对照用例守住（`ResourceConf` 的优先级规则
是「精确行优先、通配行兜底、appScope 过滤」，抄错的表现是「读到别人的配置」）。

## 9. S1 第 2 步已落地（2026-11-19 09:30）

| 产物 | 内容 |
|---|---|
| `mainserver/.../db/conf/Scopes.java` | 「范围」键：{@code max2self}（最宽→自身）/ {@code self2max}（自身→最宽）+ 尾部通配裁剪 |
| `mainserver/.../db/conf/ScopedConf.java` | 纯解析（不读表）：`ConfRow`（一行原始列）→ `getConfMap` / `getConfStringValue` / `getConfBooleanValue` / `getConfIntegerValue` |
| `mainserver/.../db/conf/ScopedConfParityTest.java` | 4 条：规则断言、应用范围怪癖、尾部通配、**与外部 `ResourceConf` 的逐项对照**（用 `Proxy` 造假 `Db`/`ResultSet`，不需要连库） |

**对照规模**：3 组 appScopes × 3 个 ConfType × 6 种查询范围 × 4 个 key × 2 个默认值
= **432 次** `getConfStringValue` 比较 + 54 次 `getConfMap` 比较，全部相等。

**顺带查明并修复了一个真缺陷**（用户 2026-11-19 追问「这个怪癖合理吗」后确认：不合理）：

- **外部实现的行为**：把「行 {@code ConfScopes} + 行 {@code AppScopes}」拼成一个元组再**按长度逐位**比较，
  查找时只从右往左放宽 —— 于是「{@code ConfScopes} 全通配 + {@code AppScopes} 具体」这种行
  （基线里 7 行全是这个形状）**永远命中不了**，{@code AppScopes} 这一列等于完全无效。
- **后果（实测数据）**：基线里唯一一条 {@code AppScopes=mainserver} 的行是
  `db / %/% / mainserver / enableJdbcMonitor = true`，而本项目的 `Resource_AppScopes` 就是 `mainserver`
  —— 也就是这行配置**一直是死的**。
- **本实现改成**：应用范围作为**独立过滤维度**（前缀匹配 + 行内通配匹配任意值 + 具体优先于通配），
  配置范围仍按原来的优先级规则解析。**这是有意与外部实现不同**，不是抄漏。

> **已按 ② 处理（2026-11-19）**：`DbMonitorPreflight` 在**建池之前**检查每个库的
> `enableJdbcMonitor`，缺 `p6spy` 就抛异常并**指名库组 / 库**，消息里给出两条修法；
> 已接进 `DbConfigInitial.initial()`（`DbDriverPreflight` 之后、`DbManager.init` 之前）。
> 同时把本机配置改对：`game-platform/db/schema/92-resource.local-overlay.sql` 新增 6b 段，
> 把 `enableJdbcMonitor` 置 `false`（幂等 UPDATE；本机库实测已是 `false`，`UPDATED_ROWS=0`）。
>
> **p6spy 的定位（用户 2026-11-19 补充）**：它是**开发期**的 SQL 排查工具（打印真正执行的 SQL 与耗时），
> **不是运行期能力**。所以策略是：共享 / 生产配置保持 `false`；只有本机排查时才临时把 jar 加进 classpath
> （不要进发行包）。校验的措辞与用例都按这个定位写。
>
> **现状**：那行今天仍然是「死的」（应用范围修复还没接到外部实现），所以探针照旧 `LAUNCHER_OK`；
> S4 一旦接上，若配置还是 `true`，启动会立刻失败并指出是哪一行 —— 这就是想要的信号。
> 用例：`DbMonitorPreflightTest` 4 条（关着放行 / 开着有能力放行 / 开着没能力指名库组 / 探测不抛）。

**实测**：`ScopedConfParityTest` 6/0/0（其中「与外部实现对照」只覆盖 {@code AppScopes=%} 的行，
共 4 组 appScopes × 3 类型 × 6 范围 × 4 key × 2 默认值，全部相等；应用范围那组断言的是修复后的行为）。

**S1 剩下的最后一块**：`ResourceRoot`（它持有 `Db`，与 S3 的 `Db` 门面绑在一起）——
按 §2 的耦合分析，它必须与 S2/S3 同片，不能单独做。所以下一步是 **S2（配置树）**。

## 10. S2 已落地：配置树（2026-11-19 11:30）

| 产物 | 内容 |
|---|---|
| `db/config/ConnPoolSpec` | 建池参数（className / driver / url / user / **已解密口令** / 属性）；`toString()` 不打印口令 |
| `db/config/DbSpec` | 逻辑库（aliasName / realName / 三个开关 / 连接池列表，第 0 个是主库） |
| `db/config/DbGroupSpec` | 库组（实现类名 / 组名 / 组级属性 / 成员库） |
| `db/config/ResourceDbConfigLoader` | 读 `resourceconf` + `LogicDbSource` + `PhysicalDbSource`，装配成树；口令用 `PwdCrypt` 解密；最后跑 `DbMonitorPreflight` |
| `db/config/ResourceDbConfigLoaderTest` | **与外部 `DbResource` 逐项对照**（真实资源库）：库组集合、实现类、组属性、每个库的 alias/realName/三个开关、每个池的 className/driver/url/user/**解密后口令**/属性 —— 全部相等 |

**对照怎么跑**（缺省跳过，不污染常规构建）：

```powershell
# 属性文件指向**资源库**（不是业务库），至少要有 url/user/password
mvn -o -pl mainserver test -Dtest=ResourceDbConfigLoaderTest `
    "-Dplatform.resource.db.properties=%TEMP%\resource-db.properties"
```

**与外部实现的两处有意差异**（写在加载器类注释里）：
1. **单行解析失败直接抛**（外部是 try/catch 跳过那一行并记 ERROR）—— 坏掉的那行对应的库本来就用不了，
   跳过只会把失败推到「用到它的时候」；抛出的消息带库组与库别名；
2. **加载完成后跑 `DbMonitorPreflight`**（外部没有）—— 配置说开 p6spy 而 jar 不在时，在加载期就失败。

**实测**：`ResourceDbConfigLoaderTest` 4/0/0（真实资源库）；`mainserver` **361 / 0 / 0 / 9 跳过**；
`attach-javadocs` 0 error / 0 warning。

**下一步（S3）**：建池（`data-support` 的 Hikari）+ 三种库组选库算法
（`SingleDbGroup` / `IdSingleDbGroup` / `IdSegmentHashDbGroup`）+ `Db`/`DbCommands`/`DbGroup`/`DbManager`。
S3 的验收里要加一条「同一 id → 外部实现与自有实现选到同一个库名」的对照用例。

## 11. S3 第 1 片已落地：选库算法（2026-11-19 12:10）

| 产物 | 内容 |
|---|---|
| `db/group/DbSelector` | 三种策略：`SingleDbGroup`（唯一库）/ `IdSingleDbGroup`（`index = id - 1`）/ `IdSegmentHashDbGroup`（`index = id / step`、`hash = id % step % divisor`，按 `availableIdRanges` 过滤） |
| `db/group/DbSelectorParityTest` | **与外部三种库组逐 id 对照**：12 个 id（含 0 / -1 两个异常路径）× 全部库组；另外比「库集合」与「正则过滤」 |

**怎么造外部库组（不连库）**：`DbGroupFactory.createDbConnGroup(DbGroupInfo, ArrayList<Db>)` 是包私有的，
用反射调用；`Db` 用 `SimpleDb` 占位（构造时不连库）。所以对照**不需要数据库连接**，只需要资源库里的配置。

**失败语义与外部一致**（这几条容易「顺手改好」然后改坏）：
`id <= 0` → `IllegalArgumentException`；id 不在 `availableIdRanges` → `IllegalArgumentException`；
id 合法但库没登记 → **返回 `null`**（不是抛）。`null` 是合法结果，调用方必须判空。

**实测**：`DbSelectorParityTest` 3/0/0（真实资源库）；`mainserver` **362 / 0 / 0 / 10 跳过**；
`attach-javadocs` 0 error / 0 warning。

**S3 剩余**：建池（Hikari）+ `Db`/`DbCommands`（`executeCommand` / `executeQueryObject*`）+
`DbGroup`（包一层 `DbSelector`）+ `DbManager`（`init` / `getDb` / `getDbGroup` / `destroy`）。

## 12. S3 第 2 片已落地：建池与查询门面（2026-11-19 15:40）

| 产物 | 内容 |
|---|---|
| `db/runtime/RowVisitor` | 逐行回调（`visit(ResultSet)`）；与外部同名接口同语义，但**不继承** commons-dbutils |
| `db/runtime/ResultSetConvertor` | 单行/多行转换；继承关系从「外部 `ResultSetHandler`」改成「自有抽象类 + 两个常量 `OBJECT_ARRAY` / `SINGLE_COLUMN`」—— 这正是 §2 第 1 处硬耦合的解 |
| `db/runtime/Db` | 查询门面：`executeCommand`（1 / 带参 / 批量）、`executeQuery`（1 / visitor / 带参 visitor）、`executeQueryObject`（单行 / 带参）、`executeQueryObjectList`（多行 / 带参） |
| `db/runtime/JdbcDb` | 池上的 `Db`：每方法借还连接（try-with-resources），SQL 异常一律转 `IllegalStateException` 并带上 SQL 前 200 字符 |
| `db/runtime/DbGroup` + `GroupedDbGroup` | `getDefaultDb` / `getDb(long)` 包一层 `DbSelector`；**返回 `null` 是合法结果**（沿用 §11 的失败语义） |
| `db/runtime/DbManager` | 进程级单例：`init(List<DbGroupSpec>)` 建池并登记、`getDb` / `getDbGroup` / `getDbNameList` / `getDbGroupNameList`、`destroy()` |
| `db/runtime/JdbcDbTest` | 8 条：命令/查询/带参/visitor/多行/异常路径；`@Before` 清表（**同一张表被多条用例共用，方法顺序不定**） |
| `db/runtime/DbManagerTest` | 6 条：配置树 → 建池 → 选库 → 发 SQL；`catalog` 下发；未知名字抛 `IllegalStateException`；重复 `init` 抛 |

**`catalog` 这一行是必须的**：基线 `resourceconf` 里的 `db` 类 `url` 是
`jdbc:mysql://${IP}:${Port}/?useLocalSessionState=...` —— **不带库名**（实测本机资源库该行确实以 `/?` 结尾）。
所以建池时必须把 `realName` 作为 Hikari 的 `catalog` 下发（`properties.putIfAbsent("catalog", db.realName())`），
否则连接上没有任何「当前库」。

**敏感性验证（1:1，实测）**：把 `DbManager.createDb` 的 `properties.putIfAbsent("catalog", ...)` 删掉，
`DbManagerTest.defaultDbIsSelected` 红：`expected:<resource> but was:<null>`。

**顺带纠正一个假断言**：最初这条用例写的是 `db.executeQuery("SELECT 1") == 1` —— 注入缺陷后**仍然全绿**。
原因是 `SELECT 1` **不需要任何库**，连上服务器就能返回一行，它根本测不到 `catalog`。
真正能测的是 `SELECT DATABASE()`：没下发 `catalog` 时返回 `null`。
`defaultDbCanQuery` 保留（它证明池能连上），但它的断言消息改成了「池子能连上并跑通一条 SQL」，
不再声称自己覆盖了库名。

**实测**：`JdbcDbTest` 8/0/0、`DbManagerTest` 6/0/0（真实资源库 + 真实业务库）；
`mvn -o -pl misc,mainserver install` → `misc` **170 / 0 / 0 / 1 跳过**、`mainserver` **413 / 0 / 0 / 1 跳过**；
`attach-javadocs` 0 error / 0 warning。

**下一步（S4）**：45 个文件把 `com.legacy.common.dbconnector.*` 的 import 切到 `db/runtime/*`；
`MyResourceRoot` 改自有实现（持有 `DataSource` 而非外部 `Db`）；删 `mainserver/pom.xml` 的 `dbconnector`；
确认 `com.legacy.*` 从 14 降到 4。**切换时要盯两件事**：
① `enableJdbcMonitor=true` 会真的生效（本机已是 `false`，但基线数据是 `true`）；
② `DbGroup#getDb` 可能返回 `null`，历史代码有直接解引用。

## 13. S4 已落地：主源码切完、依赖降到 test 作用域（2026-11-19 18:20）

### 13.1 补的自有类型（都不是照抄，是「换掉更好」）

| 新增 / 改动 | 为什么 |
|---|---|
| `db/DbNames` | 外部同名类的 11 个常量照抄（值一个都不能改 —— 它们是资源库里的 `GroupName` / `AliasName`）。**顺带删掉 `constant/DbNamesConst`**：那是个 `public class DbNamesConst extends DbNames {}` 的空子类，唯一作用就是「继承静态常量」，属于纯噪声；`UserDAO` 的 5 处改成 `DbNames.USER` |
| `db/conf/ScopedConf#load(Jdbc, appScopes, table)` | 配置表不止 `resourceconf` 一张（Redis 的在 `RedisResourceConf`，列名与语义相同）。原来每个消费方各写一遍 SELECT，退出外部构件时就成了两处要同步改的 SQL。表名按 `[A-Za-z0-9_]+` 校验后再拼（挡住「以后有人把配置值传进来」） |
| `db/runtime/DbManager#getInstance` | 原来叫 `instance()`，只有我自己的用例在用；外部同名方法有 43 处调用。**改名对齐外部**，43 处一行不改 |
| `DbGroup#getDb(Object)` / `GroupedDbGroup` 实现 | `AbstractDAO.getDb(S extends Comparable)` 的实参是泛型，编译期只能解析到 `getDb(Object)`。外部语义实测（`javap -c`）：`null` → NPE、非 `Number` → `IllegalArgumentException`、`Number` → `longValue()` 再走 `getDb(long)` |
| `db/runtime/ResultSetConvertor` 的 `STRING/OBJECT/INTEGER/LONG/SHORT` | 业务代码用到这四个常量；与外部同名同语义 |

### 13.2 删掉的东西（不是移植，是「不需要了」）

| 删除 | 为什么不需要 |
|---|---|
| `db/OwnConnPool` + `OwnConnPoolTest` | 它的全部存在理由就是「外部 `ConnPoolProvider` 按 `connPoolClassName` 反射创建它」。现在建池固定走 `DbManager.createDb` + `jdbc-pool`，没有反射入口了。删掉之后 `connPoolClassName` 这一列**不参与建池**（配置里写什么都不影响），这一点已写进 `ResourceDbConfigLoader` 的常量注释 |
| `db/DbDriverPreflight` 的两套提示语 → 一套 | 见该类 javadoc：两套提示存在的理由是「配置指向 OwnConnPool / 不指向它」是两个真实状态；`OwnConnPool` 删了之后只剩一种状态，两套里必然有一套是假信息 |
| `SimpleDb`（不移植） | 外部 `SimpleDb` 就是「给定 driver/url/user/password 的 `Db`」。自有 `JdbcDb` 本来就是「一个 `DataSource` + 一组查询方法」，配上 `DriverManagerDataSource` 就是同一个东西 —— 再写一个类只是把 8 个方法复制一遍。4 个用例文件改成 `new JdbcDb(name, new DriverManagerDataSource(url, user, password))`。**顺带去掉 `driver` 参数**：`DriverManagerDataSource` 按 JDBC 4 自动发现，保留一个「传了也不生效」的参数就是下一处假配置 |
| `constant/DbNamesConst` | 见上表 |
| `dao/AbstractDAO` + `dao/IBean`（2026-12-04 删除） | 两者是「一张表一个 DAO」的旧骨架，但**全仓零子类、零实现**：实际 DAO（`UserDAO` / `AccountDAO` / `UserOnlineRecordDAO` 等）都是静态工具类，直接走 `DbManager`。留着它等于给「新 DAO 该继承什么」留一个没人用的答案。它的两条边界（读主库、分片键不要混用）现在分别落在 `Db` 的 javadoc 与 `db.shard` 的 package-info 里 |

### 13.3 `MyResourceRoot` 重写

原来只有一句 `ResourceRoot.createInstance(...)`（外部构件）。现在自有：读 `Resource_*` 六项 →
`PwdCrypt` 解口令 → 建 `Jdbc` + `appScopes`。两处行为变化（都写进了类注释）：
1. **缺 `Resource_URL` / `Resource_User` 时类初始化直接抛**并指名缺哪个键 —— 不静默降级成「内存里没有配置」；
2. **`Resource_Driver` 不再读**：连接走 `DriverManagerDataSource`，驱动由 JDBC 4 按 URL 前缀发现
   （与 `data-support` 的 `HikariPools` 同一个决定）。所以这一项**配了也不生效**，`DbDriverPreflight`
   会把它作为「配置漂移」报一条 WARN。

### 13.4 三个 parity 用例：为什么保留参照物

`ScopedConfParityTest` / `ResourceDbConfigLoaderTest` / `DbSelectorParityTest` 的**参照物就是外部实现**
（配置优先级 432 次查找、配置树 4 项字段、三种选库算法 12 个 id × 全部库组）。删掉参照物，这三条守卫
就只剩「自己和自己比」——看起来还是绿的，但证明力归零。

所以 `dbconnector` **从编译作用域降到 `test` 作用域**：
- test 作用域**不进产物**，「无 `<licenses>` 声明 → 不可再分发」这条发行阻断已解除（那正是它当初被列为退出目标的唯一原因）；
- **代价（必须知道）**：`mvn test` 仍要能解析到这个构件；外部开发者拿不到时这三条会以「找不到符号」失败。
  所以它**仍然是待还的债**；
- **还债方式**（S5 之后）：把三条用例改成 golden 向量 —— 用外部实现跑一遍，把答案固化成期望值表，
  然后删掉整个 `<dependency>` 块。判据：删依赖后三条用例仍绿，且改动任何一条算法会让它们红；
- **2026-11-19 已还完**：见 §15（golden 文件在 `mainserver/src/test/resources/golden/`，
  `<dependency>` 已删除）。

### 13.5 实测

| 项 | 结果 |
|---|---|
| 主源码 `dbconnector` 引用 | **0**（`mainserver/src/main` 下 `Select-String dbconnector` 只剩注释里的历史叙述与配置值字符串） |
| 编译作用域 `com.legacy.*` | `utils:1.0.126` + `kumonitor-core:1.0.3` 两个（`dependency:tree -Dscope=compile`） |
| `mvn -o -pl misc,mainserver install` | **BUILD SUCCESS**；`misc` **170/0/0/1 跳过**、`mainserver` **412/0/0/1 跳过** |
| `attach-javadocs` | 0 error / 0 warning |

**下一步（S5）**：端到端 `ServerLauncherProbe` → `LAUNCHER_OK`（真实资源库 + 真实业务库 + Redis），
证据落 `platform-results/<时间戳>-dbconnector-own/`。**要盯的三件事**：
① `enableJdbcMonitor` 现在由自有 `ScopedConf` 判定，`AppScopes` 列真的生效了（本机库已是 `false`）；
② `DbGroup#getDb` 可能返回 `null`，历史代码有直接解引用；
③ `Resource_Driver` 不再生效，日志里那条「驱动列与 classpath 不一致」的 WARN 是预期的。

## 14. S5 已落地：端到端 + 证据落盘（2026-11-19 17:05）

### 14.1 端到端（生产入口 `ServerLauncher.launch()`）

| 判据 | 结果 |
|---|---|
| `LAUNCHER_OWN` / `PORT_READY` | true / true |
| `LAUNCHER_LOGIN` | `resultConst=1 userId=180011` |
| `LAUNCHER_ADMIN`（`print_info`） | `resultCode=1`，正文含 `userOnlineCount` |
| `LAUNCHER_SHUTDOWN` + `PORT_CLOSED` | `resultCode=1` / true |
| 基础设施生命周期 | `INFRA_INIT_COMPLETED 1` / `INFRA_INIT_FAILED 0` / `INFRA_DESTROY_COMPLETED 1` |
| 总判据 | **`LAUNCHER_OK`** |

运行期 classpath：`mvn -o -pl mainserver dependency:build-classpath -Dmdep.outputFile=target/cp-s5.txt -Dmdep.pathSeparator=; -DincludeScope=runtime`
（**属性名是 `includeScope`，不是 `mdep.includeScope`**）。实测 86 个条目，
`com.legacy.*` 只剩 `utils` + `kumonitor-core`，**`dbconnector` 不在其中**。

**这回答了 §0.7 的疑点**：之前 `cp-s5.txt` 里出现 `dbconnector` 是**属性名写错**
（`mdep.includeScope` 被忽略 → 插件按默认 `test` 作用域输出，于是 junit / dbconnector / c3p0 / dbutils 全在），
不是编译路径漏网。

### 14.2 顺带修掉一个 S3/S4 引入的行为回退：连接池去重 + 库名按借连接下发

**现象**（第一次 S5 探针）：`LAUNCHER_OK`，但启动期日志有 **60 条 `Too many connections`**；
`HikariDataSource - Starting...` 出现 **14 次**。对照 2026-11-18 的探针日志：**1 次**。

**根因**：`DbManager` 按「逻辑库」各建一个池。基线 14 个逻辑库全部指向同一个物理库 `rds001`，
池参数 `minimumIdle=20` → 启动期同时拉起 280 条连接，超过 MySQL 默认 `max_connections=200`。
外部实现不是这样：`ConnPoolProvider` 用 `Map<ConnPoolInfo, ConnPool>` **按值去重**
（`javap` 实测 `ConnPoolInfo` 重写了 `equals`/`hashCode`），14 个逻辑库共用 **1 个**池；
库名由 `ConnPoolDb#getConnection` 在**每次借连接**时 `setCatalog(realName)` 下发
（`javap -c` 实测），不是写进池配置。

**修复**：

| 改动 | 内容 |
|---|---|
| `ConnPoolSpec` | 增加 `equals`/`hashCode`（值语义 = 去重键；口令参与比较但不打印） |
| `DbManager` | 池表改为 `Map<ConnPoolSpec, HikariDataSource>`；不再往池属性里塞 `catalog`；新增 `getPoolCount()` / `getPoolCreateCount()` 诊断；启动日志带 `pools=N` |
| `JdbcDb` | 新增 `catalog` 字段与三参构造；每次 `borrow()` 后 `setCatalog`，失败先归还连接再抛 |

**判据**：

- `DbManagerTest` 新增两条：`identicalPoolSpecsShareOnePool`（`getPoolCreateCount()==1`）、
  `sharedPoolStillSelectsEachLogicalCatalog`（resource / config / user 三个库各自 `SELECT DATABASE()` 正确）；
- **敏感性验证（1:1）**：把 `createDb` 的 `pools.get(pool)` 改成 `null`（= 每个逻辑库新建池）→
  `expected:<1> but was:<14>` 红；还原后清 `target/classes` 重跑绿；
- **端到端复测**：`Starting...` 1 次、`Too many connections` 0 条、`pools=1`、`LAUNCHER_OK`。

### 14.3 `ResourceDbProbe --redis`（S5 的另一条路径）

`RedisConfigLoader` 从外部 `ResourceConf` 换成了自有 `ScopedConf`（读 `RedisResourceConf` 表），
这条路径之前只有通用 `ScopedConfParityTest` 覆盖。实测：
`REDIS nodes=6`，6 个节点（battle / cache / counter / map / rank / session）全部
`reachable=true ping=PONG`；同时 `ZONES count=1`（zoneId=18）。

### 14.4 实测汇总

| 项 | 结果 |
|---|---|
| 全量构建 | `mvn -o install`（**13 个模块**，含合并后的 `data-support`）**BUILD SUCCESS** |
| `mainserver` 用例 | **405 / 0 / 0 / 0**（2 条 Redis 用例随客户端层移到 `data-support`；三条 parity 改成 golden 后由 13 条变 11 条；`MonitorStackTest` 3 条随外部监控栈删除） |
| `data-support` 用例 | **33 / 0 / 0 / 1 跳过**（跳过的是需要真 Redis 的往返用例） |
| javadoc（`attach-javadocs`） | 0 error / 0 warning |
| 端到端 | `LAUNCHER_OK`（见 14.1）；`pools=1`、`Too many connections` 0 条 |
| 运行期 `com.legacy.*` | `utils` + `kumonitor-core` 两个（`dbconnector` 已不在运行期 classpath） |

### 14.5 证据

`platform-results/2026-11-19_dbconnector-own/`（私有仓库）：

| 文件 | 内容 |
|---|---|
| `probe-args.txt` | 探针完整 argfile（**classpath 用正斜杠**：argfile 里 `\` 是转义符，反斜杠路径会被吃掉） |
| `probe-out.log` | 修复后的探针完整输出（UTF-8）：`pools=1`、`LAUNCHER_OK` |
| `probe-out-before-pool-fix.log` | 修复前的输出（14 个池、60 条 `Too many connections`）—— 对照用 |
| `resourcedb-probe-args.txt` / `resourcedb-probe-out.log` | `ResourceDbProbe --resources --redis` 的 argfile 与输出 |
| `README.md` | 结论、读法、复现命令 |

## 15. 还债：三条 parity 改成 golden 向量，`dbconnector` 从 test 作用域也删掉（2026-11-19）

### 15.1 改了什么

| 用例 | 改前（参照物） | 改后（golden） |
|---|---|---|
| `ScopedConfParityTest` | 实时 `new ResourceConf(...)` + Proxy 假 `Db`/`ResultSet`（432 次单值 + 54 次整表） | `src/test/resources/golden/scoped-conf.tsv`：**108 个整表 + 864 个单值**，逐行比对 |
| `ResourceDbConfigLoaderTest` | 实时 `new DbResource(...)`，逐项比库组/库/池 | `golden/resource-db.tsv`：14 组 / 14 库 / 14 池的 className、realName、三个开关、url、user、属性；**不含口令**（只断言非空） |
| `DbSelectorParityTest` | 实时反射 `DbGroupFactory.createDbConnGroup` + 真实资源库 | `golden/db-selector.tsv`：BASE（基线资源库）+ **SYN（手工构造的三种形状，不依赖任何库）** |

SYN 段是这次新增的：三种库组各构造一份**多库**输入（`synsingle` 1 个库、`synzone` 4 个库按 id、
`synuser` 4 个库分段+哈希），把 `id-1` 与 `id%step%divisor` 的分支覆盖到 —— 只靠基线（每个组 1 个库）
是测不出算法细节的。

### 15.2 怎么重新生成（唯一权威做法）

**2026-12-03 起 `resource-db.tsv` / `db-selector.tsv` 的生成器留在仓库里**：
`mainserver/src/test/java/com/zyd/game/gameserver/db/config/GoldenRegenerator.java`。
它用**自有加载器**（`ResourceDbConfigLoader` + `DbSelector`）对当前基线资源库跑一遍、固化：

    mvn -o test -Dtest=GoldenRegenerator -Dgolden.regenerate=true \
        -Dplatform.resource.db.properties=<指向资源库的 properties>

默认用 `Assume` 跳过（判据是 `-Dgolden.regenerate=true`）—— 让它平时也跑，等于
「把任何漂移自动写成通过」，那 golden 就白留了。

**证明力已经变了，必须知道**：2026-11-19 时 golden 是「外部实现的答案」，
现在是「本地基线的快照」。所以它守的是<b>漂移</b>（改了加载器/基线却没人承认），
而不是「和外部一致」（外部 `DbResource` 已删，取不到那个答案了）。
`db-selector.tsv` 的 SYN 段仍是手工构造的多库形状（`synsingle` / `synzone` / `synuser`），
生成器只重写 `BASE` 段、保留其余行 —— 算法细节的覆盖靠它。

`scoped-conf.tsv` **没有**生成器（它不依赖资源库）：要重建时写一个临时用例，
同一批 `ConfRow` → `ScopedConf.fromRows` 遍历 (dataset × appScopes × type × scopes × key × default)，
输出 `MAP`/`VAL` 两种行，比对循环可直接照抄 `ScopedConfParityTest`。

### 15.3 判据（都实测）

- 删掉 `<dependency>dbconnector</dependency>` 后三条用例仍绿：**11 / 0 / 0**；
- **敏感性（1:1）**，三个算法各注入一次，三条用例分别红：
  - `ScopedConf#getConfValue` 的 `self2max()` → `max2self()`：`expected:<[3]00> but was:<[1]00>`；
  - `DbSelector` 的 `id - 1` → `id`：`synzone` 默认库 `synzone_0` → `synzone_1`；
  - `ResourceDbConfigLoader` 的 db 作用域 `[组, 别名]` → `[别名, 组]`：库组实现类 / 池字段对不上。
- 每次注入后都**删 `target/classes` 重编译**。本次第一次注入把 `SENSITIVITY` 写进了代码中间，
  编译失败、用例根本没跑 —— 差点得到「注入不生效」的假结论（判据是编译退出码，不是「测试全绿」）。

### 15.4 失效条件

- 配置解析语义变了（新增优先级维度）→ 重新生成 `scoped-conf.tsv`；
- 基线资源库（`game-platform/db/schema/90-*.sql` / `92-local-*.sql`）变了 → 用 `GoldenRegenerator`
  重新生成 `resource-db.tsv` 与 `db-selector.tsv` 的 BASE 段
  （2026-12-03 已这样重生成一次：库组算法按生产契约分组，见 §15.5）；
- 选库公式变了 → 重新生成 `db-selector.tsv`。
- 反过来：**不要为了「让它绿」去改 golden**。先确认是「实现错了」还是「基线有意改了」——
  后者要在同一个提交里说明改了什么、为什么，并顺手更新本条失效条件。

### 15.5 2026-12-03 重生成：库组算法按生产契约分组

起因：本地 overlay 曾把 `dbGroupClassName` 一律设成 `SingleDbGroup`，于是
`user` 组里同时有 `user_0_0` 与 `user_z18` 两个库 → `DbSelector#single` 抛
「SingleDbGroup 只能有一个库」，`DbManagerTest` 3 条 + `ItemShardRoutingViaResourceDbTest` 4 条红。

改法（`92-resource.local-overlay.sql`）：**算法不改生产契约，只把参数调成本地单库能跑的形状**：

| 组 | 生产算法 | 本地参数 |
|---|---|---|
| `user` / `account` / `userlog` | `IdSegmentHashDbGroup` | `segmentedStep=1000000`、`hashDivisor=1`（hash 恒 0）、`availableIdRanges=1-999999` |
| `zone` / `zonelog` / `sdk` | `IdSingleDbGroup` | 库名 `zone_0` 这类 `组名_index`，`index=0` 即 `id=1` |
| 其余（`resource`/`config`/…） | `SingleDbGroup` | 每组只登记一个库 |

`user_z18` 仍独立成 `userzone` 组：`IdSegmentHashDbGroup` 要求库名是 `组名_index_hash`
（`segmentHashMap` 把后两段解析成整数），而 `user_z18` 是区号前缀命名，两种命名放不进同一组。

**为什么不干脆本地全用 `SingleDbGroup`**：`ResourceDbConfigLoaderTest#groupClassNamesComeFromTheResourceDatabase`
断言「`user` 组必须是 `IdSegmentHashDbGroup`、`zone` 组必须是 `IdSingleDbGroup`」——
那是<b>部署方资源库的形态</b>（生产契约）。本地基线把它改掉，等于把这条守卫作废
（实测：改成 `SingleDbGroup` 后该用例立刻红）。
