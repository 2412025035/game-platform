# 外部依赖退出：当前进度与替换路径

> **这份是当前状态的唯一出处**（2026-11-18 起）。`mainserver/docs/external-dependencies.md`
> 是 2026-10-28 的盘点（含大量历史细节），进度以本文件为准。

## 0. 为什么这件事是硬阻断

`platform/` 的目标许可是 **AGPL-3.0 + 商业双许可**（见 `README.md` §0）。双许可的前提是
「版权人能把同一份代码按商业条款再授权」，而**没有 `<licenses>` 声明的构件等于「保留所有权利」**
—— 既不能按 AGPL 分发，也不能按商业条款分发。所以只要产物里还有这类构件，
**发行包就不可对外分发**，这与代码写得好不好无关。

判定方式（可复核）：逐个打开构件 pom 找 `<licenses>`。2026-11-18 实测
`mainserver` 运行期依赖 110 个，其中 `com.cokutau.*` 共 **14 个，全部没有 `<licenses>`**。

## 1. 已经退掉的八个（2026-11-18）

前三个在源码里**零引用**，属「声明了但没人用」的历史遗留；中间四个是真正的类型/实现替换；
`objectstorage` 是**能力保留、实现换掉**（见该行说明）。退完后 `LAUNCHER_OK` 仍然通过。

| 构件 | 原来是谁带进来的 | 怎么退的 | 为什么安全 |
|---|---|---|---|
| `com.cokutau.common:kurmi` 1.0.32 | mainserver 直接声明 | 删掉该依赖 | 远程对象（RMI）那套已整体删除，源码零引用 |
| `com.cokutau.common:kudao` 1.0.37 | mainserver 直接声明 | 删掉该依赖 | 源码零引用（数据访问走自有 `jdbc-support`） |
| `com.cokutau.game:jdbcmonitor` 1.0.2 | `dbconnector` 传递 | 在 `kumisc` 上加 `<exclusion>`（**必须写在 kumisc 上**：它用版本范围声明 dbconnector，写在 dbconnector 上的排除不生效） | 只在 `enableJdbcMonitor=true` 时被反射用上，本工程默认关 |
| `com.cokutau.protocol:message-api` 1.0.9 | mainserver 直接声明 | 删掉该依赖 | 只有 `Message` 一个类型，换成自有的 `com.zyd.game.protobuf.support.Message`（同名同语义，含 `entrySet` / `putAll` / `putValue`） |
| `com.cokutau.protocol:protobuf3-wrapper` 1.1.6 | mainserver 直接声明 | 删掉该依赖 | 只有 `ProtobufMessage.create()` 一处调用，换成自有 `Message.create()` |
| `com.cokutau.common:objectstorage` 1.0.2 | mainserver 直接声明 | 删掉依赖；**能力换成自有实现，放在公共层 `misc.objectstorage`** | 原实现的 5 个 getter 零调用方，但**能力本身要保留**（存整块序列化对象很方便），且**跨服/发布进程也会用** —— 放 `mainserver` 会让别人各写一份、序列化格式不兼容。自有实现：JDK 序列化 + `(id, Key)` 主键 + `ExpireDatetime` 惰性过期；`setObjectIfNotExists` 用单条 `INSERT IGNORE` 判影响行数，**不用显式事务**；只认 `DataSource`（连接由组合根给，本模块不建池） |
| `com.cokutau.common:idcard` 1.0.11 | mainserver 直接声明 | 删掉依赖；新建自有 `user/idcard` 包（`IdCardUtil` / `IdCardValidator` / `ValidateResult` / `HttpIdCardValidator`） | 格式校验与成年判定是纯函数（GB11643-1999 校验位 + 严格日期解析），实名核验是 HTTP 实现、协议与原服务商一致。**收益：登录链路上不再有「无许可证声明」的构件** |
| `com.cokutau.counter:counterfacade` 1.0.27 | mainserver 直接声明 | 删掉依赖；自有 `counter` 包（`Counter` 端口 + `DbCounter`） | 自增是**单条 SQL**（`INSERT ... ON DUPLICATE KEY UPDATE Counter = IF(过期,0,Counter) + VALUES(Counter)`），过期即归零；从启动链摘掉改惰性（原先 `AccountDAO` 类初始化就取计数器，与 `initial()` 的先后取决于类加载顺序） |

**协议层这两个退掉的连带收益**：`compat/EnginePbResponseSender` 里那层
「外部消息 → 自有消息」的逐字段拷贝**删掉了** —— 两边现在同一套类型，拷贝没有意义，
而且原来那层拷贝会把「未设置字段取默认值」也搬过去（proto3 下字节相同，但语义上多了一次改写）。

**`jdbcmonitor` 的代价（必须知道）**：一起带进来的 `p6spy` 也没了。若有人把 `enableJdbcMonitor`
打开，外部实现会把驱动换成 `com.p6spy.engine.spy.P6SpyDriver`、URL 换成 `jdbc:p6spy:...`，
而这两个构件都不在 classpath —— 此时 `jdbc-pool` 的 `HikariPools.checkUrlServable` 会在
**建池期**抛「没有任何驱动能处理这个 URL」，不会静默降级。要用这个功能就把两者加回来。

**结果**：`com.cokutau.*` 从 **14 → 6**；`mainserver` 340/0/6 用例绿（含真实库用例）+ 端到端 `LAUNCHER_OK`。

## 2. 还剩 6 个：谁在用、换什么

「引用」= `platform/**/*.java` 里对该包 `import` 与使用点的行数（2026-11-18 实测，
总命中 275 行 / 122 个文件）。

| # | 构件 | 引用（文件/行） | 用到的类 | 替换目标 | 难度 |
|---|---|---|---|---|---|
| 0 | `com.cokutau.common:utils` 1.0.126 | 65 / 108 | 29 个：`Ku*Util`（字符串/数字/日期/集合/加密/前置校验）、`FIFOCache`+`RemoveReason`、`KuEventBus`+`KuSubscribe(r)`、`IOperatorMonitor`+`HistogramMonitorKey`+`MonitorSingletonHolder`、`IKuScheduleManagement`+`KuSchedule*`、`SubstitutableText`+`SubstituteContext`、`KuThreadFactory` | `base-util`（判空/摘要/前置校验**已就位**）+ `engine` 的监控出口 + `mainserver/scheduler`（自有调度已有雏形） | **高**（面最宽，得拆成 5 个子项：工具/缓存/事件总线/监控/调度） |
| 1 | `com.cokutau.common:dbconnector` 1.2.25 | 42 / 89 | 13 个：`Db` / `DbCommands` / `DbGroup` / `DbManager` / `DbNames` / `DbResource` / `DbGroupInfo` / `DbInfo` / `ConnPoolInfo` / `ConnPool` / `RowVisitor` / `ResultSetConvertor` / `SimpleDb` | `jdbc-support`（查询/映射/事务回调**已就位**）+ `jdbc-pool`（建池**已就位**）；**缺的是「配置树装配」**（`DbResource` → `DbGroup` → `DbInfo` → `ConnPoolInfo`） | **中高**：连接池与查询已自有，剩下「把资源库里的库组配置装成运行期对象」这一层 |
| 2 | `com.cokutau.nosql:redismoudle` 1.0.35 | 15 / 23 | 7 个：`RedisManager` / `RedisNode` / `RedisNodeConfig` / `MasterAndSlaveConfig` / `RedisManagerInitProvider(ByResouceConf)` / `ExternalRedisMonitor` | 自有：jedis 直连 + 自有节点配置读取（`RedisSource` 表结构已知） | **中** |
| 3 | `com.cokutau.common:kumisc` 1.3.51 | 4 / 7 | `IdGenerator` / `IdGeneratorManager` / `DbIdGenerator` / `DbWeightedIdGenerator` / `DestructService` / `ReloadCommonStrategy` | 自有 ID 生成（`IdGenerator` / `IdGeneratorW` 两张表结构已知，可用单条 `UPDATE ... SET NextId = NextId + Step` 取号） | 中 |
| 4 | `com.cokutau.common:kureload` 1.1.4 | 3 / 4 | `KuReload` / `KuReloadable` / `ReloadKey` | 自有热更（`ConfigCaches` 已有周期刷新）—— **但 `ReloadManager` 建在 `kumisc` 的 `ReloadCommonStrategy` 上**，两者要一起换 | 中（与 `kumisc` 绑定） |
| 5 | `com.cokutau.common:kumonitor-core` 1.0.3 | 2 / 3 | 只有 `KuMonitorFacade` | `engine` 的监控出口 —— **但它出现在 `utils` 的 `MonitorSingletonHolderInfo` 里**，随 `utils` 一起换 | 中（与 `utils` 绑定） |
| 11 | `com.cokutau.protocol:protobuf3-wrapper` 1.1.6 | 1 / 1 | 只有 `ProtobufMessage` | `protobuf-support` | 低 |

**读法**：难度低 ≠ 立刻可做。低难度那 7 个加起来只有 22 行引用，但**每换一个都要跑一遍
端到端探针**（`ServerLauncherProbe` → `LAUNCHER_OK`），因为它们都在启动链上。

## 3. 建议顺序

1. **`counterfacade`（4 文件 / 6 行）**：`CounterProvider` + 3 个 DAO 在用，自有实现直接打 `c_*counter` 表；
2. **`kumisc` + `kureload` 一起换**：`ReloadManager` 建在 `kumisc` 的 `ReloadCommonStrategy` 上，
   ID 生成也在 `kumisc` —— 两者拆不开，一起做反而更省；
3. **`redismoudle`**：节点配置读取已有明确来源（`RedisSource` 表）；
4. **`dbconnector` 的配置树**：最厚的一层，但连接池与查询已经自有，只剩装配；
5. **`utils` + `kumonitor-core` 一起换**（`KuMonitorFacade` 出现在 `utils` 的
   `MonitorSingletonHolderInfo` 里），拆成 5 个子项：工具 → 缓存 → 事件总线 → 监控 → 调度。

## 4. 判据

- `mvn -B -o -pl mainserver dependency:list -DincludeScope=runtime` 里 `com.cokutau` 条数逐步下降；
- 每退一个都要：全量用例绿（`mainserver` 328/0/4 为基线）+ 端到端 `LAUNCHER_OK`；
- 全部退完后，`THIRD-PARTY-LICENSES.md` 里不应再有「无许可证声明」的构件。

## 5. 注意：`server/` 不在本工程范围内

`server/db/**` 的迁移脚本、`server/pjc5-*` 的参考实现都在**另一个仓库**（不属于本工程），
它们的许可证与本工程无关。本文件只统计 `platform/` 自己的依赖树。


