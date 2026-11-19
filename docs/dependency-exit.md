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

## 1. 已经退掉的十二个（2026-11-19）

前三个在源码里**零引用**，属「声明了但没人用」的历史遗留；中间四个是真正的类型/实现替换；
`objectstorage` 是**能力保留、实现换掉**（见该行说明）。退完后 `LAUNCHER_OK` 仍然通过。

| 构件 | 原来是谁带进来的 | 怎么退的 | 为什么安全 |
|---|---|---|---|
| `com.cokutau.common:kurmi` 1.0.32 | mainserver 直接声明 | 删掉该依赖 | 远程对象（RMI）那套已整体删除，源码零引用 |
| `com.cokutau.common:kudao` 1.0.37 | mainserver 直接声明 | 删掉该依赖 | 源码零引用（数据访问走自有 `jdbc-support`） |
| `com.cokutau.game:jdbcmonitor` 1.0.2 | `dbconnector` 传递 | 在 `kumisc` 上加 `<exclusion>`（**必须写在 kumisc 上**：它用版本范围声明 dbconnector，写在 dbconnector 上的排除不生效） | 只在 `enableJdbcMonitor=true` 时被反射用上；**p6spy 是开发期的 SQL 排查工具，不是运行期能力**，共享/生产配置保持 `false`。**2026-11-19 起** `DbMonitorPreflight` 会在启动期硬失败并指名库组/库，不再依赖「默认关」 |
| `com.cokutau.protocol:message-api` 1.0.9 | mainserver 直接声明 | 删掉该依赖 | 只有 `Message` 一个类型，换成自有的 `com.zyd.game.protobuf.support.Message`（同名同语义，含 `entrySet` / `putAll` / `putValue`） |
| `com.cokutau.protocol:protobuf3-wrapper` 1.1.6 | mainserver 直接声明 | 删掉该依赖 | 只有 `ProtobufMessage.create()` 一处调用，换成自有 `Message.create()` |
| `com.cokutau.common:objectstorage` 1.0.2 | mainserver 直接声明 | 删掉依赖；**能力换成自有实现，放在公共层 `misc.objectstorage`** | 原实现的 5 个 getter 零调用方，但**能力本身要保留**（存整块序列化对象很方便），且**跨服/发布进程也会用** —— 放 `mainserver` 会让别人各写一份、序列化格式不兼容。自有实现：JDK 序列化 + `(id, Key)` 主键 + `ExpireDatetime` 惰性过期；`setObjectIfNotExists` 用单条 `INSERT IGNORE` 判影响行数，**不用显式事务**；只认 `DataSource`（连接由组合根给，本模块不建池） |
| `com.cokutau.common:idcard` 1.0.11 | mainserver 直接声明 | 删掉依赖；新建自有 `user/idcard` 包（`IdCardUtil` / `IdCardValidator` / `ValidateResult` / `HttpIdCardValidator`） | 格式校验与成年判定是纯函数（GB11643-1999 校验位 + 严格日期解析），实名核验是 HTTP 实现、协议与原服务商一致。**收益：登录链路上不再有「无许可证声明」的构件** |
| `com.cokutau.counter:counterfacade` 1.0.27 | mainserver 直接声明 | 删掉依赖；自有 `counter` 包（`Counter` 端口 + `DbCounter`） | 自增是**单条 SQL**（`INSERT ... ON DUPLICATE KEY UPDATE Counter = IF(过期,0,Counter) + VALUES(Counter)`），过期即归零；从启动链摘掉改惰性（原先 `AccountDAO` 类初始化就取计数器，与 `initial()` 的先后取决于类加载顺序） |
| `com.cokutau.common:kumisc` 1.3.51 | mainserver 直接声明 | ID 生成 → 自有 `id` 包；`DestructService` → 删；`ReloadCommonStrategy` → 删 | 自毁倒计时**零回调注册**（触发后什么也不做）；reload v1 的**表驱动自动重载从未启动**（`ReloadManager.initial()` 没被调用），只剩手动 GM 命令。两者都删掉，理由见 §6 |
| `com.cokutau.common:kureload` 1.1.4 | mainserver 直接声明 | 随 reload 框架一起删 | 它的全部用处就是给 `ReloadManager` 做「tag → 可执行体」的注册表（含 `@KuReload` 注解反射） |
| `com.cokutau.nosql:redismoudle` 1.0.35 | mainserver 直接声明 | 删掉依赖；自有 `redis` 包（`RedisNode` / `JedisRedisNode` / `RedisManager` / `RedisConfigLoader`），底层直接用 Jedis 2.7.2（MIT） | 配置来源不变（`RedisSource` 表 + `redisresourceconf`，**2026-11-19 起由自有 `ScopedConf` 读**），节点表与连接池改成自有。**连带收益**：`mysql-connector-java 8.0.16`（GPL-2.0）不再经它传递进 mainserver 的运行期 classpath。证据：`platform-results/2026-11-18_redis-own-client/`（`LAUNCHER_OK`，6 个节点全部建池成功） |
| `com.cokutau.common:dbconnector` 1.2.25 | mainserver 直接声明 | **编译作用域删掉**；自有 `db` 包（`conf` / `crypto` / `config` / `group` / `runtime` / `DbNames`）。它同时带进来的 `com.cokutau.common.resource`（`ResourceRoot` / `ResourceConf`）一起换掉 | 主源码树**零** `dbconnector` 引用（判据：`mainserver/src/main` 下 `Select-String dbconnector` 只命中注释里的历史叙述与配置值字符串）。**为什么还留 `test` 作用域**：三条 parity 用例（`ScopedConfParityTest` / `ResourceDbConfigLoaderTest` / `DbSelectorParityTest`）的参照物就是外部实现，删掉参照物就只剩自己和自己比；test 作用域不进产物，所以「无 licenses → 不可再分发」这条发行阻断已解除。还债方式见 `docs/dbconnector-exit-plan.md` §13 |

**协议层这两个退掉的连带收益**：`compat/EnginePbResponseSender` 里那层
「外部消息 → 自有消息」的逐字段拷贝**删掉了** —— 两边现在同一套类型，拷贝没有意义，
而且原来那层拷贝会把「未设置字段取默认值」也搬过去（proto3 下字节相同，但语义上多了一次改写）。

**`jdbcmonitor` 的代价（必须知道）**：一起带进来的 `p6spy` 也没了。若有人把 `enableJdbcMonitor`
打开，外部实现会把驱动换成 `com.p6spy.engine.spy.P6SpyDriver`、URL 换成 `jdbc:p6spy:...`，
而这两个构件都不在 classpath —— 此时 `jdbc-pool` 的 `HikariPools.checkUrlServable` 会在
**建池期**抛「没有任何驱动能处理这个 URL」，不会静默降级。要用这个功能就把两者加回来。

**结果**：`com.cokutau.*` 从 **14 → 3**（编译作用域只剩 `utils` / `kumonitor-core`，以及 `utils` 传递的
`container-runtime` 一类；`mvn -pl mainserver dependency:tree -Dscope=compile` 实测）；
`mainserver` **412/0/0/1 跳过**用例绿（带真实库属性）+ javadoc 0 error / 0 warning。

## 2. 还剩 2 个：谁在用、换什么

「引用」= `platform/**/*.java` 里对该包 `import` 与使用点的行数（2026-11-18 实测，
总命中 275 行 / 122 个文件）。

| # | 构件 | 引用（文件/行） | 用到的类 | 替换目标 | 难度 |
|---|---|---|---|---|---|
| 0 | `com.cokutau.common:utils` 1.0.126 | 65 / 108 | 29 个：`Ku*Util`（字符串/数字/日期/集合/加密/前置校验）、`FIFOCache`+`RemoveReason`、`KuEventBus`+`KuSubscribe(r)`、`IOperatorMonitor`+`HistogramMonitorKey`+`MonitorSingletonHolder`、`IKuScheduleManagement`+`KuSchedule*`、`SubstitutableText`+`SubstituteContext`、`KuThreadFactory` | `base-util`（判空/摘要/前置校验**已就位**）+ `engine` 的监控出口 + `mainserver/scheduler`（自有调度已有雏形） | **高**（面最宽，得拆成 5 个子项：工具/缓存/事件总线/监控/调度） |
| 1 | `com.cokutau.common:kumonitor-core` 1.0.3 | 2 / 3 | 只有 `KuMonitorFacade` | `engine` 的监控出口 —— **但它出现在 `utils` 的 `MonitorSingletonHolderInfo` 里**，随 `utils` 一起换 | 中（与 `utils` 绑定） |

**读法**：难度低 ≠ 立刻可做。剩下的两个都在启动链上，**每换一个都要跑一遍端到端探针**
（`ServerLauncherProbe` → `LAUNCHER_OK`）。

> **2026-11-19 更正**：`dbconnector` 已从本表移出 —— 生产代码零引用，
> **编译作用域**只剩 `utils` 与 `kumonitor-core` 两个（`mvn -pl mainserver dependency:tree
> -Dscope=compile` 实测）。它现在留在 **`test` 作用域**，唯一原因是三条 parity 用例
> （`ScopedConfParityTest` / `ResourceDbConfigLoaderTest` / `DbSelectorParityTest`）
> 的参照物就是外部实现；那是「换实现后行为没变」的可执行证据，删掉参照物就只剩自己和自己比。
> 判据与还债方式见 `docs/dbconnector-exit-plan.md` §13。
>
> **2026-11-18 更正**：本节原来还列了一行 `protobuf3-wrapper`（「低」）与一行 `redismoudle`（「中」），
> 两者都已在 §1 里退掉 —— 同一份清单里不能既写「已退」又写「还剩」。
> 判据：§1 的十一个 + 本节两行 + 已移出的 `dbconnector` = 原来的 14 个。

## 3. 建议顺序（2026-11-19 更新：前四步已完成）

1. ~~`counterfacade`~~ —— **已完成**（§1：自有 `counter` 包，`Counter` + `DbCounter`）；
2. ~~`kumisc` + `kureload`~~ —— **已完成**（§1：ID 生成换自有 `id` 包，`DestructService` 与 reload v1
   直接删；「热更」以后怎么做见 §6）；
3. ~~`redismoudle`~~ —— **已完成**（§1：自有 `redis` 包 + Jedis 2.7.2 直连）；
4. ~~`dbconnector`~~ —— **已完成**（自有 `db` 包：`conf` / `crypto` / `config` / `group` / `runtime`；
   见 `docs/dbconnector-exit-plan.md` §13）；
5. **`utils` + `kumonitor-core` 一起换**（`KuMonitorFacade` 出现在 `utils` 的
   `MonitorSingletonHolderInfo` 里），拆成 5 个子项：工具 → 缓存 → 事件总线 → 监控 → 调度。

## 4. 判据

- `mvn -B -o -pl mainserver dependency:list -DincludeScope=runtime` 里 `com.cokutau` 条数逐步下降；
- 每退一个都要：全量用例绿（**当前基线 `mainserver` 341/0/7**，2026-11-18 实测，默认构建不传 `-Dplatform.db.properties`）+ 端到端 `LAUNCHER_OK`；
- 全部退完后，`THIRD-PARTY-LICENSES.md` 里不应再有「无许可证声明」的构件。

## 5. 注意：`server/` 不在本工程范围内

`server/db/**` 的迁移脚本、`server/pjc5-*` 的参考实现都在**另一个仓库**（不属于本工程），
它们的许可证与本工程无关。本文件只统计 `platform/` 自己的依赖树。

## 6. 热更待重新设计

> §1 里 `kumisc` / `kureload` 两行写的「理由见 §6」指的就是这一节。2026-11-18 定：**先删、后设计**，
> 不要在没想清楚之前把旧机制换个名字加回来。

### 6.1 删掉的是什么（2026-11-18）

| 被删的 | 原来的作用 | 为什么能删 |
|---|---|---|
| `com.cokutau.common:kureload` 1.1.4 | `@KuReload` 注解扫描 + `KuReloadable` / `ReloadKey` / 「tag → 可执行体」注册表 | 它的全部用处就是给 `ReloadManager` 做注册表；没有它 reload v1 一条也跑不起来。且该构件没有 `<licenses>` 声明 |
| `kumisc` 的 `ReloadCommonStrategy` | reload v1 的重载策略实现 | 同上，与 `kureload` 拆不开 |
| `mainserver/.../reload/`（`ReloadManager` / `ReloadTag`） | 重载的注册与执行 | **表驱动自动重载从未启动**：`ReloadManager.initial()` 全仓零调用，只剩 GM 命令手动触发 |
| GM 命令 `reload` / `print_reload` | 手动触发一次重载 | 实现已删；命令留着只会回 `UNSUPPORTED` |
| `kumisc` 的 `DestructService` + GM 命令 `destruct_control` | 自毁倒计时（守护线程等到截止时间→触发回调，不可逆） | 全仓**零回调注册**：触发后什么也不做 |

移除顺序有守卫：`ClientEntryPointsTest` 先删命令、再删实现 —— 反过来会先红。

### 6.2 现在还有什么（不是「热更没了」，是只剩两条自有路径）

| 机制 | 周期 | 位置 | 刷什么 |
|---|---|---|---|
| 配置缓存刷新 | **30 秒**（固定延迟） | `config/ConfigCaches` + `misc.config.ReloadScheduler` | `CommonConfig` / `PackageStateConfig` 两张表，读完整体换快照 |
| 区服热更 | **60 秒**（固定延迟） | `zone/GlobalZoneManager#startReloadZoneScheduler`（`ZoneManager` 里传 60） | 区服列表：配置一致的保留同一实例，变了的重建 |
| 启动期配置快照 | 一次 | `config/AppConfig#reload()` | `<KeyValueBatch>` 文件配置，**只在启动期**调用 |

**没有的**：GM 侧「立即重载」入口（已随 v1 删除）、文件级热更（proto 描述符 / 常量 / 脚本）、
跨进程通知（一个服改了配置让别的服也刷）。

### 6.3 重新设计前必须先回答的五个问题

1. **触发源**：只有周期轮询，还是要有 GM/HTTP 手动触发？手动触发必须落成「命令表加一行 + 实现」，
   不能只把旧命令名恢复 —— 旧实现依赖的 `kureload` 已经不在 classpath 里了。
2. **范围**：配置缓存（已有 30 秒）、区服（已有 60 秒）、常量/枚举（现在要重启）、proto 描述符（现在要重启）
   —— 哪些**必须**做到不重启生效？没有清单就会做出一套「能热但没人用」的机制。
3. **失败语义**：一轮刷新失败是「保持旧值 + WARN + 下一轮继续」（现有做法），还是要暴露成可查询状态？
   `CommonConfigCache#lastReloadFailure()` 已经是现成的雏形。
4. **可观测性**：怎么证明「热更在跑」？现有两个信号是 `GlobalZoneManager#getLoadRoundCount()`
   与启动日志 `<ConfigCaches> 配置缓存已就绪：commonConfigKeys=…, periodSeconds=…`；
   **配置缓存本身没有轮数计数** —— 这正是 v1 的教训：跑没跑看不出来，于是没人敢信。
5. **跨进程**：多开时改了配置，是各服各自轮询（现状），还是要一条广播？`server-rpc` 已有通道。

### 6.4 红线

- **不要为了「先有个命令」把 `kureload` 加回来**：它没有 `<licenses>` 声明，加回来等于把发行包
  重新变成「不可分发」（§0 的硬阻断）。
- 新设计必须能回答「这条不变量由谁保证」（周期任务不重叠、失败后旧值仍可读），
  并留下**可断言**的信号（轮数 / 失败计数 / 就绪日志），否则会重复 v1 的问题。
- 改动落在 `mainserver/config`、`mainserver/zone` 与 `misc/config` 三处时，
  对应的 `package-info` 与本文第 6.2 节要一起更新（三处各写一份必然漂移）。



