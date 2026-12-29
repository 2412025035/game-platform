# 外部依赖退出：当前进度与替换路径

> **这份是当前状态的唯一出处**（2026-11-18 起）。`archive/module-docs/mainserver/external-dependencies.md`
> 是 2026-10-28 的盘点（含大量历史细节），进度以本文件为准。
>
> **状态（2026-12-26 收口归档）**：外部依赖已全部退出（`com.legacy.*` 14 → 0，2026-11-19），
> 本文件 §4 的收口判据已于 2026-12-26 实测通过（见 §7），文档从 `docs/plans/todo/` 移入
> `archive/plans/done/`；下文作为退出过程、替换对照与热更重新设计的最终状态出处保留。

## 0. 为什么这件事是硬阻断

`game-platform/` 的目标许可是 **AGPL-3.0 + 商业双许可**（见 `README.md` 的「许可」一节）。双许可的前提是
「版权人能把同一份代码按商业条款再授权」，而**没有 `<licenses>` 声明的构件等于「保留所有权利」**
—— 既不能按 AGPL 分发，也不能按商业条款分发。所以只要产物里还有这类构件，
**发行包就不可对外分发**，这与代码写得好不好无关。

判定方式（可复核）：逐个打开构件 pom 找 `<licenses>`。2026-11-18 实测
`mainserver` 运行期依赖 110 个，其中 `com.legacy.*` 共 **14 个，全部没有 `<licenses>`**。

## 1. 已经退掉的十二个（2026-11-19）

前三个在源码里**零引用**，属「声明了但没人用」的历史遗留；中间四个是真正的类型/实现替换；
`objectstorage` 是**能力保留、实现换掉**（见该行说明）。退完后 `LAUNCHER_OK` 仍然通过。

| 构件 | 原来是谁带进来的 | 怎么退的 | 为什么安全 |
|---|---|---|---|
| `com.legacy.common:kurmi` 1.0.32 | mainserver 直接声明 | 删掉该依赖 | 远程对象（RMI）那套已整体删除，源码零引用 |
| `com.legacy.common:kudao` 1.0.37 | mainserver 直接声明 | 删掉该依赖 | 源码零引用（数据访问走自有 `data-support`） |
| `com.legacy.game:jdbcmonitor` 1.0.2 | `dbconnector` 传递 | 在 `kumisc` 上加 `<exclusion>`（**必须写在 kumisc 上**：它用版本范围声明 dbconnector，写在 dbconnector 上的排除不生效） | 只在 `enableJdbcMonitor=true` 时被反射用上；**p6spy 是开发期的 SQL 排查工具，不是运行期能力**，共享/生产配置保持 `false`。**2026-11-19 起** `DbMonitorPreflight` 会在启动期硬失败并指名库组/库，不再依赖「默认关」 |
| `com.legacy.protocol:message-api` 1.0.9 | mainserver 直接声明 | 删掉该依赖 | 只有 `Message` 一个类型，换成自有的 `com.zyd.game.protobuf.support.Message`（同名同语义，含 `entrySet` / `putAll` / `putValue`） |
| `com.legacy.protocol:protobuf3-wrapper` 1.1.6 | mainserver 直接声明 | 删掉该依赖 | 只有 `ProtobufMessage.create()` 一处调用，换成自有 `Message.create()` |
| `com.legacy.common:objectstorage` 1.0.2 | mainserver 直接声明 | 删掉依赖；**能力换成自有实现，放在公共层 `misc.objectstorage`** | 原实现的 5 个 getter 零调用方，但**能力本身要保留**（存整块序列化对象很方便），且**跨服/发布进程也会用** —— 放 `mainserver` 会让别人各写一份、序列化格式不兼容。自有实现：JDK 序列化 + `(id, Key)` 主键 + `ExpireDatetime` 惰性过期；`setObjectIfNotExists` 用单条 `INSERT IGNORE` 判影响行数，**不用显式事务**；只认 `DataSource`（连接由组合根给，本模块不建池） |
| `com.legacy.common:idcard` 1.0.11 | mainserver 直接声明 | 删掉依赖；新建自有 `user/idcard` 包（`IdCardUtil` / `IdCardValidator` / `ValidateResult` / `HttpIdCardValidator`） | 格式校验与成年判定是纯函数（GB11643-1999 校验位 + 严格日期解析），实名核验是 HTTP 实现、协议与原服务商一致。**收益：登录链路上不再有「无许可证声明」的构件** |
| `com.legacy.counter:counterfacade` 1.0.27 | mainserver 直接声明 | 删掉依赖；自有 `counter` 包（`Counter` 端口 + `DbCounter`） | 自增是**单条 SQL**（`INSERT ... ON DUPLICATE KEY UPDATE Counter = IF(过期,0,Counter) + VALUES(Counter)`），过期即归零；从启动链摘掉改惰性（原先 `AccountDAO` 类初始化就取计数器，与 `initial()` 的先后取决于类加载顺序） |
| `com.legacy.common:kumisc` 1.3.51 | mainserver 直接声明 | ID 生成 → 自有 `id` 包；`DestructService` → 删；`ReloadCommonStrategy` → 删 | 自毁倒计时**零回调注册**（触发后什么也不做）；reload v1 的**表驱动自动重载从未启动**（`ReloadManager.initial()` 没被调用），只剩手动 GM 命令。两者都删掉，理由见 §6 |
| `com.legacy.common:kureload` 1.1.4 | mainserver 直接声明 | 随 reload 框架一起删 | 它的全部用处就是给 `ReloadManager` 做「tag → 可执行体」的注册表（含 `@KuReload` 注解反射） |
| `com.legacy.nosql:redismoudle` 1.0.35 | mainserver 直接声明 | 删掉依赖；自有客户端层（**2026-11-19 并入数据层 `game-platform/data-support`**，包 `com.zyd.game.redis`：`RedisNode` / `JedisRedisNode` / `RedisManager` / `RedisLock`），配置读取留在 mainserver（`redis.RedisConfigLoader`）；底层直接用 Jedis 2.7.2（MIT） | 配置来源不变（`RedisSource` 表 + `redisresourceconf`，**2026-11-19 起由自有 `ScopedConf` 读**），节点表与连接池改成自有。**连带收益**：`mysql-connector-java 8.0.16`（GPL-2.0）不再经它传递进 mainserver 的运行期 classpath。证据：`platform-results/2026-11-18_redis-own-client/`（`LAUNCHER_OK`，6 个节点全部建池成功） |
| `com.legacy.common:dbconnector` 1.2.25 | mainserver 直接声明 | **编译与 test 作用域都已删除**；自有 `db` 包（`conf` / `crypto` / `config` / `group` / `runtime` / `DbNames`）。它同时带进来的 `com.legacy.common.resource`（`ResourceRoot` / `ResourceConf`）一起换掉 | 主源码树**零** `dbconnector` 引用（判据：`mainserver/src/main` 下 `Select-String dbconnector` 只命中注释里的历史叙述与配置值字符串）。三条 parity 用例的参照物已改成 **golden 向量**（`src/test/resources/golden/*.tsv`），所以 `mvn test` 也不再需要这个构件；生成方式与失效条件见 `archive/plans/done/dbconnector-exit-plan.md` §15 |

**协议层这两个退掉的连带收益**：`compat/EnginePbResponseSender` 里那层
「外部消息 → 自有消息」的逐字段拷贝**删掉了** —— 两边现在同一套类型，拷贝没有意义，
而且原来那层拷贝会把「未设置字段取默认值」也搬过去（proto3 下字节相同，但语义上多了一次改写）。

**`jdbcmonitor` 的代价（必须知道）**：一起带进来的 `p6spy` 也没了。若有人把 `enableJdbcMonitor`
打开，外部实现会把驱动换成 `com.p6spy.engine.spy.P6SpyDriver`、URL 换成 `jdbc:p6spy:...`，
而这两个构件都不在 classpath —— 此时 `data-support` 的 `HikariPools.checkUrlServable` 会在
**建池期**抛「没有任何驱动能处理这个 URL」，不会静默降级。要用这个功能就把两者加回来。

**结果**：`com.legacy.*` 从 **14 → 0**（2026-11-19：`utils` 与 `kumonitor-core` 也已退出，
`mvn -pl mainserver dependency:tree` 实测无任何 `com.legacy` 构件）；
`mainserver` **405/0/0/0** 用例绿（带真实库属性）+ javadoc 0 error / 0 warning。

## 2. 最后两个（`utils` / `kumonitor-core`）已于 2026-11-19 退出

原来这一节列的是「还剩 2 个：谁在用、换什么」。现在两个都没了，保留替换对照：

| 外部能力 | 原类型 | 自有替代（位置） | 语义要点 |
|---|---|---|---|
| 字符串工具 | `KuStringUtil`（继承 commons-lang3） | `base-util` 的 `Strings`（`split` / `join` / `split2List` / `splitToLongs` / `splitToInts` / `equals`） | `split` 按字符集合、相邻分隔符折叠、不 trim；`split2List` 按正则且保留空项；`splitToLongs` 跳过非法项 |
| 日期工具 | `KuDateUtil` | `base-util` 的 `Dates`（`toDate` / `todayDate` / `formatYMD` / `formatYMDHMS` / `parseYMD` / `parseYMDHMS`） | 模式串与「按天取整」口径集中一处；解析失败返回 `null`，年份 1000–9999 之外也返回 `null` |
| 集合 / 数字 / 前置校验 | `KuCollectionUtil` / `KuNumberUtil` / `KuPreconditionUtil` | `base-util` 的 `Collects` / `Numbers` / `Preconditions`（后者原本就有） | `Numbers.toLongOrZero` 名字里写明「失败返回 0」 |
| DES 加解密 | `KuCryptUtil.decrypt(byte[],byte[])` | `base-util` 的 `DesCrypt` | DES/ECB/PKCS5，密钥由调用方给（web Cookie 的 `E_KEY`） |
| 文本模板 | `SubstitutableText` + `SubstituteContext` | `base-util` 的 `Templates.render(text, map)` | 只做 `${name}` 替换；**缺失原样保留**（静默替换成空会建出名字为空的表） |
| 线程工厂 | `KuThreadFactory` | `base-util` 的 `Threads.namedFactory` | 线程名 `前缀-N`，非守护 |
| FIFO 缓存 | `FIFOCache` / `RemoveReason` / `RemoveCallback` | `base-util` 的 `FifoCache` / `RemoveReason` / `RemoveCallback` | 三条淘汰路径（过期 / 容量挤出 / 显式移除）回调原因分开；内部 `ReentrantLock` |
| 事件总线 | `KuEventBus` / `KuSubscribe` / 反射注册 | `mainserver` 的 `event.LocalEventBus` + `@Subscribe` | 只保留同步分发 + 反射注册；优先级降序、同优先级按类名方法名排序；单个处理器异常不中断分发 |
| 调度器 | `IKuScheduleManagement` / `KuJobContext` / `KuScheduleType` / `MonitoredKuScheduleManagement` / `KuScheduleMonitor(Context)` | `mainserver` 的 `ScheduleManagement` / `JobContext` / `ScheduleType` / `SimpleScheduleManagement` / `MonitoredScheduleManagement` / `ScheduleMonitor` / `ScheduleMonitorContext` | `ScheduledThreadPoolExecutor`；监控四钩子包在任务体外（异常路径也计时）；5 参 `JobContext` 的 jobType 为 `null`（按类名生成监控键） |
| 监控栈 | `MonitorSingletonHolder` / `IOperatorMonitor` / `HistogramMonitorKey` / `KuMonitorFacade` | **删除**（`MonitorStack` 与其用例一并删除） | 外部监控栈在自有引擎下从未装配；唯一使用者是「它装没装」这个判定本身 |

**读法**：难度低 ≠ 立刻可做。这些都在启动链上，**每换一个都要跑一遍端到端探针**
（`ServerLauncherProbe` → `LAUNCHER_OK`）。本次最后一次全量构建 + 探针见
`platform-results/2026-11-19_dbconnector-own/`（同一套证据目录，探针在 `utils` 退出后复跑）。

> **2026-11-19 更正（第二次）**：`dbconnector` 已**完全退出** —— 生产代码零引用，
> 三条 parity 用例的参照物改成 golden 向量（`mainserver/src/test/resources/golden/*.tsv`），
> **test 作用域的 `<dependency>` 也已删除**。现在本表只剩 `utils` 与 `kumonitor-core` 两个，
> 判据：`mvn -pl mainserver dependency:tree` 里 `com.legacy.*` 只有这两条。
> 见 `archive/plans/done/dbconnector-exit-plan.md` §15。
>
> **2026-11-18 更正**：本节原来还列了一行 `protobuf3-wrapper`（「低」）与一行 `redismoudle`（「中」），
> 两者都已在 §1 里退掉 —— 同一份清单里不能既写「已退」又写「还剩」。
> 判据：§1 的十一个 + 本节两行 + 已移出的 `dbconnector` = 原来的 14 个。

## 3. 建议顺序（2026-11-19 更新：五步全部完成）

1. ~~`counterfacade`~~ —— **已完成**（§1：自有 `counter` 包，`Counter` + `DbCounter`）；
2. ~~`kumisc` + `kureload`~~ —— **已完成**（§1：ID 生成换自有 `id` 包，`DestructService` 与 reload v1
   直接删；「热更」以后怎么做见 §6）；
3. ~~`redismoudle`~~ —— **已完成**（§1：自有 `redis` 包 + Jedis 直连；客户端在 2026-11-30 由 2.7.2 升到 5.2.0）；
4. ~~`dbconnector`~~ —— **已完成（含 test 作用域）**：自有 `db` 包（`conf` / `crypto` / `config` / `group` / `runtime`），
   三条 parity 用例改成 golden 向量后**连 test 依赖也删掉了**（见 `archive/plans/done/dbconnector-exit-plan.md` §13–§15）；
5. ~~`utils` + `kumonitor-core`~~ —— **已完成（2026-11-19）**：工具/缓存/事件总线/调度/监控
   全部换成自有实现（`base-util` + `mainserver` 的 `event` / `scheduler` / `monitor`），
   外部监控栈的「装没装」判定（`MonitorStack`）随它一起删除。对照表见 §2。

## 4. 判据

- `mvn -B -o -pl mainserver dependency:list -DincludeScope=runtime` 里 `com.legacy` 条数逐步下降；
- 每退一个都要：全量用例绿 + 端到端 `LAUNCHER_OK`；
  （2026-11-18 的旧基线 341/0/7 只覆盖当时已有的用例；2026-12-12 的基线 `mainserver` 983 用例 / 28 跳过 / 1 红
  指的是另一任务遗留的 `PackageInfoCoverageTest`（`user.account` 包缺 `package-info`），该 `package-info` 已补齐；
  **2026-12-26 收口实测 `mainserver` 1400 用例 / 0 失败 / 0 错误 / 37 跳过** —— 见 §7）；
- 全部退完后，`THIRD-PARTY-LICENSES.md` 里不应再有「无许可证声明」的构件 —— **2026-12-26 复核通过**（运行期闭包 118 个构件
  全部带声明许可；`mariadb-java-client` 的 LGPL-2.1-or-later 是发布前法务确认项，另记于 T07 文档）。

## 5. 注意：`server/` 不在本工程范围内

`server/db/**` 的迁移脚本、`server/pjc5-*` 的参考实现都在**另一个仓库**（不属于本工程），
它们的许可证与本工程无关。本文件只统计 `game-platform/` 自己的依赖树。

## 6. 热更待重新设计

> §1 里 `kumisc` / `kureload` 两行写的「理由见 §6」指的就是这一节。2026-11-18 定：**先删、后设计**，
> 不要在没想清楚之前把旧机制换个名字加回来。

### 6.1 删掉的是什么（2026-11-18）

| 被删的 | 原来的作用 | 为什么能删 |
|---|---|---|
| `com.legacy.common:kureload` 1.1.4 | `@KuReload` 注解扫描 + `KuReloadable` / `ReloadKey` / 「tag → 可执行体」注册表 | 它的全部用处就是给 `ReloadManager` 做注册表；没有它 reload v1 一条也跑不起来。且该构件没有 `<licenses>` 声明 |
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

**没有的**：跨进程通知（一个服改了配置让别的服也刷）。
**已有的两条手动入口**：GM `reload_config`（2026-11-19 新增，见 §6.5）—— 只重读两张配置表，
不是旧 `reload` 的「重载所有注册对象」；引擎 admin `reload_proto`（`AdminMessageHandler`）——
重载全部处理器的资源，CmdPb 族真正干活的是描述符池与 cmd 映射池（见 §6.6）。

> **更正（2026-11-20）**：本节曾写「没有文件级热更（proto 描述符 / 常量 / 脚本）」，那是**错的**。
> proto 描述符与 cmd 映射的重载路径一直存在：`reload_proto` → `MessageHandlerFactory.reload()` →
> `CmdPbMessageHandler.reloadResource()` → 两个池各自 `loadFiles`。真正缺的不是"重载"，
> 是**重载的结果没人看得见**（应答恒为 `SUCCESS`）与**两个池语义相反带来的不一致没人报**。
> 常量/枚举仍要重启（编译进 class），见 §6.6 的清单。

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
  重新变成「不可分发」（README「许可」一节的硬阻断）。
- 新设计必须能回答「这条不变量由谁保证」（周期任务不重叠、失败后旧值仍可读），
  并留下**可断言**的信号（轮数 / 失败计数 / 就绪日志），否则会重复 v1 的问题。
- 改动落在 `mainserver/config`、`mainserver/zone` 与 `misc/config` 三处时，
  对应的 `package-info` 与本文第 6.2 节要一起更新（三处各写一份必然漂移）。

### 6.5 第一阶段已落地（2026-11-19）：先把「看得见」补上

按 §6.3 的五个问题，先做了不依赖新协议的那一半 —— **周期刷新 + 手动刷新 + 可观测性**，
常量 / proto 描述符 / 跨进程广播明确<b>不在本阶段</b>。

| 问题 | 本阶段的答案 |
|---|---|
| 触发源 | **周期轮询（30 秒）+ GM `reload_config`**。手动触发是「命令表一行 + 实现」：`AdminHandler_ReloadConfig`，调 `ConfigCaches.reloadNow()` 与 `ActivityConfigCaches.reloadNow()`，与周期刷新走同一条路径 |
| 范围 | **两张配置表**（`CommonConfig` / `PackageStateConfig`）与区服热更（已有 60 秒）。常量/枚举与 proto 描述符<b>仍要重启</b> —— 没有清单就不做，避免「能热但没人用」 |
| 失败语义 | 保持旧快照（`misc.config` 既有语义）+ **失败计数** + `lastReloadFailure`；手动刷新时失败回 `EXECUTE_FAIL`，正文带「哪一张失败 + 原因 + 两个缓存的状态」 |
| 可观测性 | 两个缓存各加 `rounds` / `failures` / `lastFinishedAtMS` / `lastFailure`（`status()` 一行串）；GM `print_info` 新增 `configReload:` 一行；**失败计数变化时由状态上报任务打一条 WARN**（只在变化时打，不刷屏）。**判据**：`rounds` 不涨 = 周期任务停了；`failures` 涨 = 一直在失败 |
| 跨进程 | **不做**：各服各自轮询（现状）。要广播时走 `server-rpc`，属下一阶段 |

**不变量由谁保证**：
- 周期任务不重叠：`CommonConfigCache` / `PackageStateConfigCache` 的 `ReentrantLock`（手动刷新与周期刷新共用）；
- 失败后旧值仍可读：`reload()` 只在成功时整体替换 `volatile snapshot`，失败分支不动它；
- 计数准确：`reloadCount` 在<b>进入</b> `reload()` 时 +1（失败也算一轮），`reloadFailureCount` 只在失败分支 +1。

**判据（实测）**：`misc` **172/0/0/1 跳过**（新增两条计数器用例）、`mainserver` **405/0/0/0**；
GM 命令表 13 条（`ClientEntryPointsTest` 覆盖）；探针 `print_info` 的应答里能看到 `configReload:` 行。

**下一阶段**：见 §6.6（proto 热更的清单 + 「让它说真话」已落地）；仍未做的是跨进程广播
与「把 `failures` 接到监控出口」（目前只在计数变化时打 WARN，没有指标后端）。

### 6.6 第二阶段（2026-11-20）：先出清单，再让已经能热的东西说真话

§6.3 的问题 2 要的是一份**清单**，不是一套机制 —— 没有清单就会做出一套「能热但没人用」的东西。
逐项结论与依据：

| 项 | 现状 | 结论 | 依据 |
|---|---|---|---|
| `CommonConfig` / `PackageStateConfig` 两张表 | 30 秒周期 + GM `reload_config` | **已热**（第一阶段） | §6.5 |
| 区服列表 | 60 秒周期 | **已热** | `GlobalZoneManager#startReloadZoneScheduler`（`ZoneManager` 传 60） |
| proto 描述符 + cmd 映射 | 引擎 admin `reload_proto` → `MessageHandlerFactory.reload()` → `CmdPbMessageHandler.reloadResource()` | **已热**，本次补两处（见下） | `AdminMessageHandler#handleReloadProto` |
| `<KeyValueBatch>`（`msConfig.xml` / `msWorkspaceConfig.xml`） | `AppConfig.reload()` 只在启动期与用例里调 | **不做** | 见下 |
| 常量 / 枚举 | `static final`，编译进 class | **不做** | 见下 |
| 跨进程广播（一个服改了让别的服也刷） | 各服各自轮询 | **不做**（下一阶段，走 `server-rpc`） | §6.3 问题 5 |

**本次补的两处**（都不是"加一条热更机制"，而是"让已经能热的东西说真话"）：

1. **重载失败可见**。`MessageHandlerFactory.reload()` 由 `void` 改为返回
   `ResourceReloadReport`（参与个数 + 失败明细），`reload_proto` 按 `isSuccess()` 回
   `SUCCESS` / `EXECUTE_FAIL`，正文即 `handlers=N failures=M [type=…: 根因]`。
   改动前应答**恒为** `SUCCESS`：协议文件坏了、一条都没装上，GM 看到的仍是 `SUCCESS`，
   只能翻日志；而日志里那两条 `reload requestHandler type=N suc!` 也分不清「重载成功」
   与「这个处理器本来就没有资源要重载」（基类 `MessageHandler.reloadResource()` 是空实现）。
   一个处理器失败**不会**让其余处理器不重载（与 `ProtobufDescriptorPool`「单个 .ds 解析失败只记日志」
   同一条取舍），失败只是被**收集**而不是被吞掉。
2. **一致性自检**。`ProtoResourceConsistency.check()` 数「映射表里有多少条 cmd 指向不存在的消息」。
   根因是两个池的重载语义**相反**：描述符池整体替换、映射池累积（`ProtobufMappingPool` 类注释已写明）。
   协议里删掉一个消息后重载，映射仍指着它，而**两个池都报"加载成功"**；症状要等第一条该 cmd 的请求
   进来才出现（cmd 查得到类名、建消息报 type not exist），排查方向通常会被引到"协议版本不对"。
   `CmdPbMessageHandler.reloadResource()` 在重载后立刻调它，`dangling>0` 打一条 WARN
   （条数 + 前 5 条样例 + 处置办法）。
   **只告警不清理**：自动删掉会让「映射表比协议旧」这个部署错误被悄悄修好，下次改协议仍然踩同一脚。

**为什么 `AppConfig` 不做热更**：它的快照本身可以整体替换（`volatile` 指向不可变 Map，
装载失败时旧快照不动），但**读它派生的消费者**（`HostPortConfig`、资源库连接、传输端口……）
都在启动期缓存了结果。运行时换快照只会得到「一半生效」—— 那种状态比「必须重启」难查得多。
所以结论是：改 `msConfig.xml` 仍需重启，`AppConfig.reload()` 保持「启动期 / 测试样例」用途
（类注释里那条「只允许在启动期、没有并发读时调用」的约束不变）。

**为什么常量/枚举不做热更**：它们是 `static final`、编译进 class 文件；不重启只能靠类重载
（换 ClassLoader），而本工程到处是进程级单例（配置缓存、连接池、Actor 运行时、两个 proto 池），
类重载会让同一类型出现两份，`instanceof` 与单例判等立刻失效。代价远大于收益。
失效条件：若哪天真的需要「改常量不重启」，正确做法是把那个常量搬进 `CommonConfig` 表
（已有热更路径），而不是做类重载。

**判据（实测 2026-11-20）**：
- `protobuf-support` **33/0/0/0**：新增 `ProtoResourceConsistencyTest` —— 测试样例装好后 `dangling=0`；
  再追加一份指向 `test.proto.Gone` 的映射后 `dangling=2`（同一份 XML 里 req / resp 各一条），
  样例带方向与 cmd。
- `engine` **273/0/0/2 跳过**：新增 `MessageHandlerFactoryReloadReportTest` 3 条
  （全部成功 / 一个失败其余照旧重载且摘要带 type 与根因 / 处理器表未建时返回空报告）；
  `CmdPbProtoPathRequiredTest` 的「配齐路径 → 重载安全」现在断言 `report.isSuccess()`
  与 `handlers=N`（N>0），不再只断言"没抛异常"。
- **敏感性验证（1:1）**：把 `failures.add(...)` 注释掉 →
  `oneFailureIsCollectedAndOthersStillReload` 报 `expected:<1> but was:<0>`；
  把一致性判断改成 `if (true)` → `ProtoResourceConsistencyTest` 报 1 条失败。两处均已还原并重编重跑。
- **端到端（探针，2026-11-20）**：`OwnEngineLoginProbe --flow=admin` 里连发两次 `reload_proto`，
  两次都是 `resultCode=1 desc=handlers=4 failures=0`，且两次的 `handlers` 相同 ——
  说明重载把两个池整体换掉之后仍然可用（第一次没有留下半装状态）。
  服务端日志同步显示 4 个处理器逐个 `reload requestHandler type=1..4 suc!`；
  **没有** `dangling>0` 的 WARN（一致性自检读到 0 条）。整轮判据 `OWN_ENGINE_LOGIN_OK`。
  同一轮里 `reload_config` 之后 `print_info` 的 `configReload:common[rounds=]` 从 1 涨到 2。
  留底：`platform-results/2026-11-20_hot-reload-proto/`（README + 两次探针日志 + argfile，含复跑命令与「怎么读」）。

**仍未做（下一阶段）**：
1. **跨进程广播** —— **已落地（2026-11-20 / 2026-11-23）**：见 §6.7b（星形扇出 + 内容指纹 + `requestId` 去重）
   与 §6.7c（逐台结论 + `deadlineMs` 取值 + 对端冻结/被杀/重启的实测）。本节原写「仍未做」，已被后两节取代。
2. **把 `failures` 接到监控出口** —— **已落地（2026-12-12）**：见 §6.8。原句里的「`EngineCounterSink` 是空实现」
   也已过期：它 2026-11-23 起就是进程内聚合实现（`print_info` 的 `counters.*` 行读它），
   缺的只是「配置刷新没往里打点」这一处接线，本次补上。

### 6.8 第三阶段（2026-12-12）：把配置刷新的 `failures` 接到指标出口

§6.6 剩下的那半条：状态上报任务原先只有「失败计数变化时打一条 WARN」这一个信号 ——
那是**日志**，翻不出「累计失败多少次」，也接不进采集端。

| 改动 | 位置 |
|---|---|
| 新增 `ReloadFailureReporter`：记住上次看到的数，只把**差额**推给 `EngineCounterSink` | `mainserver/.../config/ReloadFailureReporter.java`（新） |
| 状态上报任务改为「先推指标、再按变化量打日志」 | `ConfigCaches#reportReloadFailures` |
| 序列名 | `counters.ConfigReload\|common\|failures` / `counters.ConfigReload\|packageState\|failures`（`print_info` 里直接可见） |

**四条取舍**（每条都对应一个会被静默放过的错法）：

1. **只推增量，不推绝对值**：出口只能累加（没有 set 语义），推绝对值会让读数每轮翻倍，
   表现为「一直在失败」。所以 reporter 自己记住上次的数，只推差额。
2. **负增量不推**：缓存的计数只增不减（没有重置路径）。真出现下降说明有人重建了缓存，
   那时出口里已有历史读数，**减去它**会让读数倒退 —— 倒退看起来像采集端坏了，比「偏大」更难解释。
   下降只回报给调用方去打一条 INFO 线索，不动出口。
3. **两个缓存各一条序列**：合并成一条就答不了「哪一张表在失败」——而两张表在同一库组、失败原因却可能不同。
4. **键里不能有 `|`**：出口用它拼序列名，键里带分隔符会与别的序列撞名（`EngineCounterSink` 类注释已写明）。

**判据（实测 2026-12-12）**：
- 用例 `ReloadFailureReporterTest` **5/0/0/0**：首次推两条各自序列、第二次只推差额（`1` 而非 `3`）、
  只有失败的那一张表出序列、计数下降只回报不推、键路径不含分隔符。
- 敏感性验证（1:1，3 次注入，每次只红对应断言）：推绝对值 → `secondReportPushesOnlyTheDelta` 红
  （`expected:<1>` 变 `was:<3>`）；去掉 `> last` 判断 → `counterResetIsReportedButNotPushed` 红（调用数 2 变 3）；
  把 `packageState` 的序列名改成 `common` → 三条带序列名的断言一起红（合并序列这种错法不会被静默放过）。
  三次均已还原并重编重跑。
- `mainserver` 全量 `mvn -B -o -pl mainserver test`：**983 用例 / 28 跳过 / 1 红**，
  且那 1 红是 `PackageInfoCoverageTest` 指着 `com.zyd.game.gameserver.user.account`（2026-12-11 另一个任务
  新增的包缺 `package-info.java`），与本次改动无关 —— 本次只动了 `config` 包，该包已有 `package-info`。

**后续更新（2026-12-17）：Prometheus 出口已落地**。主服引入 Micrometer 1.18.0 +
`micrometer-registry-prometheus`，配置 `metrics.port` 后由 JDK HttpServer 暴露 `GET /metrics`
（默认关闭、默认绑 `127.0.0.1`）。`EngineCounterSink` / `RpcMetrics` 保留原采集面与 GM 输出，
由 `LegacySeriesBridge` 在抓取时映射为带标签指标；`EngineMetrics` 由新的
`MicrometerEngineMetrics` 接入生产（此前只有 demo/探针实现），配置缓存轮数也直接暴露。
配置与指标清单见 `mainserver/docs/own-engine-deployment.md` §4.8，施工计划见
`archive/plans/done/prometheus-metrics_plan.md`。

> **监控的部署与告警不归本文件**（2026-12-18 移出）：抓取、告警规则、看板、通知渠道属于运维部署，
> 见 `deploy/monitoring/README.md`。本文件只关心「指标出口是否存在」，那一项已交付。

**补记：`reload_proto` 不需要往 `AdminSupport` 加方法（2026-11-20 更正一条旧结论）**
GM 工具发的是**引擎 admin 通道**（`AdminRequest`），而 `reload_proto` 由
`AdminMessageHandler#_handleRequest` 的 `switch` **直接处理、不投事件总线**
（`shutdown` / `stop` / `reload_ip_block_file` / `reload_ip_white_file` 四条同理）。
所以它根本不经过 `AdminCommandDispatcher`，也不需要往 `AdminSupport` 端口加方法 ——
探针（走的就是这条通道）已经敲通，见上面那条端到端判据。
当初判成「敲不到」的原因是把「命令表里没有它」当成了「通道里没有它」；
判据应该是**从客户端发一条看应答**，而不是读服务端的命令注册表。

### 6.7 热更的完整链路（2026-11-20 用户定）：刷新 → 踢人 → 重连拿新版本

用户把链路定成三步，本片落地了前两步，第三步（客户端拿新版本）还缺握手协议：

| 步 | 做什么 | 现状 |
|---|---|---|
| 1 | **通知进程获取新配置、刷新进程内缓存** | **已做**：`reload_config`（两张表）+ 30 秒周期；`reload_proto`（协议资源） |
| 2 | **让在线用户退出游戏**，重连时才会去拿新版本 | **已做**：`reload_config kick` —— 刷新成功后把在线用户全部踢下线（`config_updated` + 「游戏配置已更新，请重新登录获取最新内容。」） |
| 3 | 客户端重连时**带上自己缓存的版本**，服务端比对后才下发新内容 | **已做（2026-11-23）**：协议放本工程自有协议面（`game-platform/proto/config_handshake/config_handshake.proto`，cmd `90_1_0`，包 `platform.cs.config`），服务端 `ConfigHandshakeListeners`，mock 客户端 `ConfigHandshakeClient`；端到端探针已跑通（见 §6.7a） |

**为什么第 3 步当初只做了服务端侧**（历史，已被 §6.7a 取代）：新增一条客户端命令原本要改外部工程的
`.proto` 并重新生成 `.ds`（`proto_desc_set` / `proto_mapping`），那不是本仓库的产物。
当时的判断是「在协议定下来之前，先把『服务端认为的版本是多少』变成可查的（`config_version`）」——
这一步做对了：它让客诉「我拿到的是旧配置」在协议落地之前就能拆成「客户端没更新 / 服务端没刷 / 发布没生效」。
最终的做法是**把协议定义挪进本工程**（`game-platform/proto/`），而不是等外部工程排期。

**为什么第 2 步必须存在**（而不是「刷了缓存就行」）：玩家对象里的属性是从旧配置派生的
（缓存表、派生值、战斗参数……）。只刷新进程缓存而不踢人，会让同一条会话里同时存在
「旧派生值」与「新配置」——这种状态既不能靠日志发现，也不能靠重连修复，只能靠重启。

**第 1、2 步的顺序是硬要求**：先刷新、再踢人。反过来的话玩家重连进来时进程里还是旧配置，
这次发布等于没生效，而运维看到的是「命令成功了、人也掉了」，于是他会再发一次，
把刚重连回来的人又踢一遍。刷新失败时**不踢**（回 `EXECUTE_FAIL` 并说明原因）。

**为什么 `kick` 不是默认行为**：30 秒周期刷新走同一条缓存路径，若「刷新即踢人」，
就会每 30 秒把全服踢一次。踢人只能由人显式触发。

**被配置更新踢下线的人，用户对象不再复用**（`setUnreusable()`，与管理员踢人同一条）：
对象里的状态是按旧配置算出来的，放进离线缓存被下次登录复用就会带着旧派生值上线。
对照 `kickOutUser4ZoneDestroy`：那是受控关服、配置没变，所以刻意保留复用。

**判据（实测 2026-11-20）**：
- 用例 `AdminHandler_ReloadConfigTest` 7 条：不带参数只刷新不踢、带 `kick` 先刷新后踢、
  参数大小写与空格容错、**刷新失败不踢**、踢人失败仍回刷新摘要、其它参数不触发踢人、
  一条命令只回一条应答。
- 敏感性验证（1:1）：在刷新失败的 `catch` 里加一次 `kickAllOnlineUsers()` →
  只有 `reloadFailureMustNotKick` 红；还原后 7 条全绿。
- 端到端（`ServerLauncherProbe`，2026-11-20）：登录保持连接 → `reload_config` 轮数 1→2 →
  `reload_config kick` 回 `commonKeys=23 … kicked=1` → `LAUNCHER_KICK_CLOSED true` → `LAUNCHER_OK`。
  服务端日志同步：`kickOutPrompt=游戏配置已更新，请重新登录获取最新内容。 closeReason=config_updated`，
  客户端收到 `CmdPbWithoutSeqResponse[cmd=0_A, msg=reason: "游戏配置已更新…"]`，
  随后 `closing session … reason=config_updated` / `session closed … isSuc=true`。
  留底：`platform-results/2026-11-20_hot-reload-kick/`。
- 玩法配置进缓存后同一条探针再跑两遍（2026-11-20）：
  - **配了库**（`-Dcom.zyd.game.gameplayConfig.dbProperties=…`）：启动日志
    `gameplayFamilies=1`；`reload_config` 回 `gameplayFamilies=1`；
    `config_version` 回 `gameplayConfig=families=1` + `family=probe_reward version=1 rows=2 operator=probe`；
    `reload_config kick` 仍 `kicked=1` 且 `LAUNCHER_KICK_CLOSED true`；`LAUNCHER_OK`。
  - **没配库**（默认部署）：`gameplayFamilies=disabled`、`gameplayConfig=disabled（没有配置 …）`，
    其余判据不变 —— 证明「没启用」不会把启动或刷新搞挂。
  留底：`platform-results/2026-11-20_gameplay-config-cache/`。

#### 6.7a 客户端握手（2026-11-23）：把协议定义挪进本工程，不再等外部 `.proto`

用户 2026-11-23 拍板：**协议定义放 `game-platform/proto/`**（自有协议面，不碰外部工程），**mock 客户端自己写**。
于是「热更第 3 步」从「卡在外部工程排期」变成一次普通的协议落地。

| 文件 | 内容 |
|---|---|
| `game-platform/proto/config_handshake/config_handshake.proto`（新） | `ConfigVersionEntry` / `ConfigHandshakeRequest` / `ConfigEntry` / `ConfigFamilyPayload` / `ConfigHandshakeResponse`，包 `platform.cs.config` |
| `game-platform/proto/config_handshake/ds/config_handshake.ds`（新，构建产物入库） | `protoc` 26.1 生成；重跑字节不变（SHA256 `15BEAC6F…`） |
| `game-platform/proto/config_handshake/mapping/config_handshake.xml`（新） | cmd `90_1_0` → req/resp；外部映射里 `90_*` 为 0 条（实测），属于本工程自留段 |
| `engine/.../handler/cmd/CmdPbMessageHandler.java` | 两个 `-D` 支持 `;` 多路径；**必须一次性 `loadFiles`**（描述符池整体替换） |
| `mainserver/.../module/activity/config/GameplayConfigCache.java` | `snapshot(family)` → `ContentSnapshot(version, entries)`：版本与内容同源 |
| `mainserver/.../config/ConfigHandshakeListeners.java`（新） | `@ListenCmdPbRequest("90_1_0")`；四条比对规则 + `disabled` / `notInitialized` 两个状态串 |
| `ops-toolkit/.../ops/ConfigHandshakeClient.java`（新） | mock 客户端：自己从 `.ds` 建 `FileDescriptor`（不能用进程级描述符池，否则同 JVM 时会冲掉外部描述符） |
| `ops-toolkit/.../ops/OwnEngineWorkDir.java` | `applySystemProperties(workDir, protoRoot, extraProtoDir)`：把 `<extra>/ds`、`<extra>/mapping` 追加到两个 `-D` |
| `ops-toolkit/.../ops/ServerLauncherProbe.java` | `--extra-proto=`、`--handshake-ds=`；判据 `LAUNCHER_CONFIG_HANDSHAKE_FIRST/SECOND`（没配玩法配置库时打 `_DISABLED`） |

**四条比对规则**（少一条就会出现「客户端永远拿不到新内容」或「每次白拉一整族」）：

1. 客户端报了、服务端有、版本相同 → 进 `consistent`，不下发内容，**也不读库**（一致是常态）；
2. 客户端报了、服务端有、版本不同 → 整族下发服务端当前版本（整族，不做差量）；
3. 客户端报了、**服务端没有这一族** → 下发 `version=0` 的空内容，让客户端清缓存；
4. 客户端**没报**、服务端有 → 也下发（新增一族时老客户端才收得到）。

**为什么版本号必须与内容同源**：下发用的是 `snapshot(family)` 的一次读取。若先取版本、再读内容，
两次之间正好发布，就会把**新内容标成旧版本号** —— 客户端按版本号缓存，标错的表现是
「它以为自己是最新的，永远不再拉」，而服务端日志一切正常。

**判据（2026-11-23 实测）**：

- 用例 21 条全绿：`CmdPbSplitPathsTest`(6) / `ConfigHandshakeListenersTest`(7) / `GameplayConfigCacheTest`(8)；
  6 次 1:1 注入各只红对应断言（分隔符改逗号 → 4 条红；不忽略空段 → 2 条红；
  去掉规则 3 / 规则 4 / 版本比对恒真 / 恒假 / `snapshot` 按错版本读 / 不判「未发布」 → 各只红对应用例）。
- 端到端（`ServerLauncherProbe` + `probe_reward` 一族）：
  `LAUNCHER_CONFIG_HANDSHAKE_FIRST status=families=1 consistent=0 payloads=1 … payloads={probe_reward=9}`；
  第二次（上报 9）`LAUNCHER_CONFIG_HANDSHAKE_SECOND status=families=1 consistent=1 payloads=0 consistent=[probe_reward]`；
  第三次（上报**过时**的 8）`LAUNCHER_CONFIG_HANDSHAKE_THIRD … payloads={probe_reward=9} reported={probe_reward=8}`
  —— 这一条是规则 2 的端到端判据，与第二次互为反面；
  最后 `LAUNCHER_OK`。
- 真发布一轮（2026-11-23 12:24）：独立进程 `GameplayConfigPublishProbe` 把 `probe_reward` 从 v9 发到 v10
  （`reward.daily` 200 → 250），新起探针拿到 v10，客户端报 v9 → 收到 v10 的**新内容**
  （`reward.daily=250`）。证明「版本变了内容也变了」，不是版本号空转。
- 规则 3 端到端（2026-11-23 12:37）：临时族 `probe_ghost` 发布后，在探针 hold 期间删掉它的两行，
  等一轮 30 秒刷新把缓存丢掉，独立客户端报 `probe_ghost=1` → 回
  `status=families=2 … payloads={probe_ghost=0, probe_reward=10}`、
  `HANDSHAKE_PAYLOAD family=probe_ghost version=0 entries={}`。
  即「服务端已经没有这一族 → 让客户端清缓存」，且同批的 `probe_reward` 不受影响。

**踩到的两个坑**（都已解决）：

- **映射 XML 被写坏**：一次写文件把某个中文字符截断、**吃掉了紧跟的 `"`**，报错是
  「`<` 是无效的特性字符 第16行」—— 看起来像 XML 结构错，其实是字符被截断。
- **只 `compile` 了 engine 没 `install`**：探针 classpath 用的是本地仓库里的 `engine-1.0.0.jar`，
  于是跑的还是不支持 `;` 多路径的旧 jar —— 整串 `a;b` 被当成一个路径，两个池都空，
  症状是 `NOT EXIST cmd2Msg mapping! cmd=0_0`。改 engine 后必须 `mvn install` 再跑探针。

#### 6.7b 跨进程广播（2026-11-20）：让「刷新了配置」这件事走出本进程

多服部署下，一个服改完配置、其余服不知道 —— 各自的 30 秒周期会让集群在**最多 30 秒**里
跑着两套配置，而两边日志都正常。广播就是把「我刷新了」显式告诉其余服。

**三条设计（用户 2026-11-20 拍板）**：

1. **广播的产物是「版本变化」，不是「重载」**：接收方按版本比对、只在新版本时重读。
   **已落地**（2026-11-20）：版本用**内容指纹**表达（见下），接收方比对后决定要不要重读、要不要踢人；
   与「客户端握手按版本号比对」是同一思路的两处应用（客户端那一步 2026-11-23 已落地，见 §6.7a）。
2. **星形扇出**：只有发起方扇出，接收方只刷新、**不再转发** —— 结构上不可能成环，
   不需要跳数上限，也不需要「谁是上游」这种状态。代价是发起方要知道全部对端。
3. **`requestId` 去重**：重试与运维连点会让同一次广播被投递两次，不去重的后果是
   **把人踢两遍**（第二遍踢的是刚重连回来的玩家），而日志里一切正常。去重表容量 64、溢出丢最旧。

**实现（`mainserver/.../peer/` 四个新类 + 一处接线）**：

| 类 | 职责 |
|---|---|
| `ReloadBroadcastConfig` | 独立 properties（`peers` / `deadlineMs` / `token`）；不设 `-Dcom.zyd.game.peer.reloadBroadcastConfigPath` = 不启用；配了就必须生效（一次报全部问题）；**`peers` 可空 = 叶子节点（只收不发）** |
| `ReloadBroadcast` | 出站扇出；`PeerCaller` 接口把 gRPC 换掉以便用例；`Outcome` 逐台结论 + `summary()` / `detail()`；不重试；每次广播**现取**配置指纹 |
| `PeerReloadOperation` | 入站操作 `reload.config`：口令 → `requestId` → 去重 → **指纹比对** → 刷新 → `kick=true` 时再踢；**不转发** |
| `ReloadBroadcastRuntime` | 进程级持有者（`install` / `current` / `uninstall`），理由同 `CrossServerRuntime`：GM 处理器拿不到扩展实例 |
| `ConfigFingerprint`（`config` 包） | 把三份已加载快照压成一行 `common=… packageState=… gameplay=…`（每段 SHA-256 前 16 hex） |
| `PeerExtension` | `init()` 里**先登记操作再起服务**（服务定义在启动时固定，之后登记只会让对端看到 `UNSUPPORTED`）；`destroy()` 里先 `UserCallRuntime` / `ReloadBroadcastRuntime.uninstall()` 再关服务 |

**版本比对为什么用「内容指纹」而不是「版本号」**：两张既有配置表（`CommonConfig` / `PackageStateConfig`）
**没有版本列**，玩法配置虽有版本但只覆盖它自己。用版本号只能覆盖三分之一，剩下两张表改了
广播会认为「没变」而**永远不刷**。内容指纹把三份都覆盖：发起方刚重读过，它的快照就是库里的当前内容；
接收方快照与之**逐字节相同** ⇒ 不需要再读，结论是确定的，不需要时间戳或「谁先谁后」。
拼接前**逐项排序**（`Map` 迭代顺序与 `TagsConfig` 的 `Set` 顺序跨进程不保证一致）——
不排序的表现是「内容一样、指纹不同」，于是每次广播都重读，而没有任何报错。

**为什么入站登记不能以 `peers` 非空为前提**（2026-11-20 实测踩到）：星形扇出里绝大多数节点是叶子，
它们没有理由配 `peers`。第一版实现把「有 peers」当成「接受入站」的前提，于是叶子节点的
`operations` 只有 `peer.info`，发起方拿到 `UNSUPPORTED` —— 那个响应与「根本没写这个操作」长得一样。
现在「配了文件 = 参与广播网络」，`peers` 只决定要不要扇出。

**GM 入口**：`reload_config broadcast`（可与 `kick` 组合）。顺序是
**本地刷新 → 扇出 → 本地踢人**；刷新失败就不扇出（本地都没刷上却让对端刷了，
集群会长期不一致，而两边日志都写着成功）。任一步失败都把已完成的部分回出去。

**为什么版本比对只作用在接收方**：发起方是本机的显式运维动作（人就在这台服上），
`reload_config kick` 的语义一直是「刷了就踢」；接收方是**被动通知**，没有人在那台服上做决定，
所以它按内容决定要不要动作。这个不对称是有意的。

#### 6.7c 逐台结论与超时（2026-11-23 实测，WSL + `tc netem`）

跨主机验证之后又补了两件真跨机才会遇到的问题（环境与日志见
`platform-results/2026-11-23_broadcast-timeout-and-perpeer/`）：

**① 一台失败不拖垮整批**：A 配两台对端（一台活着、一台没人监听），
`peers=2 ok=1 failed=1`，明细逐台给出原因。运维据此**只补那几台**，不必整批重发。

**② `deadlineMs` 必须覆盖握手，不是一次 RTT**：`grpcCaller` 每次广播新建连接，
单次调用要付 TCP 握手 + HTTP/2 settings + 一次请求响应 ≈ **3–5 个 RTT**。实测：

| 链路延迟 | `deadlineMs` | 结果 |
|---|---|---|
| 0 | 2000 | ok |
| 400ms | 2000 | **失败**（1.97s，卡在握手后） |
| 400ms | 8000 | ok |
| 2500ms | 5000 | **失败**（4.97s，握手还没走完） |

含义：默认 2000 只适合 RTT ≲ 100ms 的内网；跨机按 `≥ 8 × RTT` 估。
**不要**为跨机把默认值调大 —— 内网里 2 秒足够，调大只会让「真挂了的对端」拖慢整批。

**③ 「FAIL」不等于「没执行」**：400ms 延迟 + 2 秒 deadline 那一轮，A 报
`FAIL … DEADLINE_EXCEEDED`，而 B 的日志里**同一条 `requestId`** 是 `内容未变，跳过刷新` ——
对端做完了、应答没在 deadline 内回来。这正是 `requestId` 去重的理由：带同一个 id 重试只会回
`duplicate`，不会把配置刷两遍、人踢两遍。（当前 GM 命令每次生成新 id，所以「整批重发」仍会再刷一次 ——
逐台结论就是为了避免整批重发。）

**④ 对端冻结 / 被杀 / 重启（2026-11-23 补测，`platform-results/2026-11-23_broadcast-peer-death/`）**：

| 对端状态 | 发起方看到的 |
|---|---|
| `kill -STOP`（冻结，端口仍 LISTEN） | `DEADLINE_EXCEEDED`（到点）；恢复后**对端日志里一条都没有** —— 请求根本没发出去（gRPC 连服务端 SETTINGS 都收不到） |
| `kill -9`（进程消失，端口关闭） | 同样 `DEADLINE_EXCEEDED` —— **与「链路慢」不可区分**（Windows→WSL 的 NAT 对未监听端口不回 RST） |
| 重启后 | 下一次广播 `ok=1 unchanged` —— **自动收敛**，接收方不落盘任何广播状态 |

所以判据只有两条：**同一批里其它对端是否成功** + **对端日志里有没有这条 `requestId`**。

**三条红线**：

- **接收方绝不转发**：这是防环的全部实现。要加「中转」必须先加跳数上限。
- **`token` 默认不配、配了必须校验**：互调层本身没有鉴权（`PeerCallServer` 无拦截器，内网信任），
  `token` 是唯一收窄手段。不配是为了不让升级卡住，生产多服部署建议配。
- **一台失败不等于整体失败**：逐台给结论。折成一个布尔值，运维只能整批重试 ——
  而那会把已刷新的服再刷一遍。

**判据（实测 2026-11-20）**：

- 用例 52 条：`ReloadBroadcastConfigTest` 11（缺键/未知键/`host:port` 形式/端口越界/去重/
  `deadlineMs` 正整数/一次报全/未配置为空/文件缺失带路径/**没有 peers = 叶子节点合法**/
  **写了 peers 却无有效项要报错**）、
  `ReloadBroadcastTest` 8（逐台结论、一次广播同一 `requestId` 且两次不同、`kick` 透传、
  口令配了才带、清单为空不发请求、**指纹随广播带出且每次现取**）、
  `PeerReloadOperationTest` 12（默认不踢、先刷新再踢、口令三态、缺 `requestId`、
  重复 `requestId` 不刷不踢、不同 id 各刷一次、刷新失败不踢、`Target` 只有三个方法=不转发、
  **指纹相同 → 不刷不踢**、**指纹不同 → 刷**、**没带指纹 → 一律刷**）、
  `ConfigFingerprintTest` 7（顺序无关、值/版本/using/标签变化都要变、`disabled` ≠ 空、
  纯函数、每段 16 hex）、
  `AdminHandler_ReloadConfigTest` 14（未配置回 `17` + `disabled`、**叶子节点也回 `disabled`**、
  逐台结论进应答、单台失败仍回刷新摘要、`kick+broadcast` 顺序与 `kick` 透传、参数大小写、
  **`unchanged` 是正常结论回 `SUCCESS`**）。
- 敏感性验证（1:1，10 次注入，每次只红对应断言）：
  去掉去重 → `duplicateRequestIdMustNotReloadOrKickAgain`；
  入站改成先踢后刷 → `shouldKickAfterReloadWhenAsked` + `reloadFailureMustNotKick`；
  未配置广播当成功 → `broadcastWithoutConfigurationMustSayDisabled`；
  本地踢人提到扇出之前 → `kickAndBroadcastShouldRunReloadThenBroadcastThenLocalKick`；
  `requestId` 写成常量 → `shouldUseOneRequestIdPerBroadcastAndADifferentOneNextTime`；
  去掉端口越界校验 → `shouldRejectMalformedPeersNamingTheOffendingEntry`；
  `broadcastToPeers(kick→false)` → `kickAndBroadcastShouldRunReloadThenBroadcastThenLocalKick`；
  **去掉指纹比对 → `shouldSkipReloadAndKickWhenTheFingerprintMatches`**；
  **指纹不排序 → `shouldIgnoreInsertionOrder`**；
  **指纹构造时取一次 → `shouldReadTheFingerprintPerBroadcastInsteadOfOnceAtConstruction`**；
  **去掉叶子节点分支 → `leafNodeMustReportDisabledInsteadOfPretendingToBroadcast`**。
- 端到端（`ServerLauncherProbe`，2026-11-20）：
  - **不配广播**（默认部署）：`reload_config broadcast` 回 `17`，正文是
    `commonKeys=23 … broadcast=disabled（本进程没配置广播，只刷了自己；要广播请设 …）` ——
    本地刷新照常生效，只是没扇出；`LAUNCHER_OK`。
  - **配了广播（同一进程自指）**：启动日志 `配置刷新广播已启用：peers=1（发起方：会扇出）`、
    `event=peer.service.started … operations=peer.info,reload.config`；
    两次 `reload_config broadcast` 都 `ok=1 failed=0`，逐台明细是 `ok 127.0.0.1:39601 unchanged …`；`LAUNCHER_OK`。
  - **两个进程（本机，真跨进程）**：B 是叶子（`peers=0`、`token` 必填、`operations=peer.info,reload.config`），
    A 是发起方（`peers=127.0.0.1:39602`）。在 B 启动后发布一版新的玩法配置（`version 7 → 8`），
    再让 A `reload_config broadcast`：
    - A：`peers=1 ok=1 failed=0`，明细里带 B 回的刷新摘要；
    - B 的日志：`<PeerReloadOperation> reload.config requestId=… 已刷新：…（本进程 fingerprint
      … gameplay=e53825e88049500f → gameplay=bb800e6f0a570743）` —— **版本变了才重读**；
    - A 的第二次广播：`ok=1 failed=0` + `ok 127.0.0.1:39602 unchanged …`，B 的日志是
      `内容未变，跳过刷新` —— **内容没变不重读、不踢人**；
    - B 的 `config_version` 最后是 `family=probe_reward version=8`，`LAUNCHER_OK`。
  - **跨主机（Windows ↔ WSL2，2026-11-20 追加）**：A 在 Windows、B 在 WSL2（独立 IP `172.25.204.174`、
    独立 TCP 栈），**两边共享同一个 MySQL 与同一个 Redis**（都在 WSL 里；Windows 上的库与缓存一行没动）。
    A 广播到 `172.25.204.174:39602` → `peers=1 ok=1 failed=0`；B 的日志
    `已刷新：…（本进程 fingerprint … gameplay=bb800e6f0a570743 → cc9bf6d066bb7c37）`（版本 8 → 9）；
    第二次广播 `unchanged` + B `内容未变，跳过刷新`；B 的 `config_version` 到 `version=9`；两边 `LAUNCHER_OK`。
    **局限**：同一台物理机（共享时钟/CPU/磁盘），默认 RTT≈0.1ms。慢网与超时**已用 `tc netem` 补测**，
    见 §6.7c（逐台结论 + `deadlineMs` 取值 + 「FAIL 不等于没执行」）。
  留底：`platform-results/2026-11-20_reload-broadcast/`（单进程两条路径）、
  `platform-results/2026-11-20_reload-broadcast-2proc/`（两进程，同机）、
  `platform-results/2026-11-20_reload-broadcast-wsl/`（**跨主机**：环境搭建步骤、9 条坑、复跑时序）。

## 7. 收口（2026-12-26 归档）

本文件是外部依赖退出的长期进度表。§4 的收口判据于 2026-12-26 实测通过，文档由 `docs/plans/todo/` 移入
`archive/plans/done/`：外部依赖全部退出（`com.legacy.*` 14 → 0，§1–§3）、热更重新设计三阶段与指标出口
（§6.5–§6.8）均为已完成状态；监控部署 / 看板 / 告警不属本文件范围（见 `deploy/monitoring/README.md`）。

**收口判据实测**（留底 `platform-results/2026-12-26_dependency-exit-closure/`）：

| 判据 | 命令 / 来源 | 结果 |
|---|---|---|
| 运行期依赖树无 `com.legacy.*` | `mvn -B -o -pl mainserver dependency:list -DincludeScope=runtime` | `com.legacy` 命中 **0**，BUILD SUCCESS（`mainserver-runtime-deps.log`） |
| `mainserver` 全量用例绿 | `mvn -B -o -pl mainserver test`（默认构建，不传 `-Dplatform.db.properties`） | **1400 用例 / 0 失败 / 0 错误 / 37 跳过**，BUILD SUCCESS（`mainserver-test.log`）；§4 提到的 `PackageInfoCoverageTest` 已补齐 `user.account` 的 `package-info`，现 2/0/0/0 |
| 许可清单无「无许可证声明」构件 | 复核 `THIRD-PARTY-LICENSES.md` §5.2 / §5.5 | 运行期闭包 118 个构件全部有声明许可（分布见 §5.2），无「无许可证声明」条目；`mariadb-java-client` 的 LGPL-2.1-or-later 是发布前法务确认项（记于 T07 文档），不属「无许可声明」 |

**读法**：§1 中各条退出当时的用例数字（如 405/0/0/0）是彼时基线，保留作历史；当前全量基线以本节 2026-12-26 实测为准。