# game-platform 内容分类与依赖盘点（C01 + S01 + DEP01，2026-10-30）

任务书 §4.1 第 2 行、§9、§11 的交付物。**本轮只做盘点与结论，不改代码、不改 POM。**
删除/改名/合并的执行属于 S02 / C02 / DEP02；本文件给出「具体到调用点」的依据与判据。

## 0. 这份文档回答什么

| 问题 | 在哪一节 |
|---|---|
| game-platform 九个模块各自是什么、哪些内容该删/改名/合并/保留/迁移 | §2 |
| §9.2 列的七类「意义不明功能」到底有没有在用、谁在用 | §3 |
| 依赖现在**实际解析**成什么版本、有没有同包重复、每个依赖该升级/保留/替换/删除 | §4 |
| 哪些结论还缺证据、缺什么、怎么补 | §5 |

**不回答**：具体怎么删（S02）、升级后的兼容验证（DEP02）、发行清单（DEP03/T07）。

## 1. 方法与证据

```powershell
# 依赖解析（声明 → 实际）
mvn -B -o -pl mainserver dependency:tree            # → 00-dependency-tree.txt
# 运行期 classpath（107 jar）
mvn -B -o -pl mainserver dependency:build-classpath "-Dmdep.outputFile=target\cp.txt"
# 同包重复类扫描（按 jar 条目统计包名）
#   → 01-duplicate-packages.tsv
# 属性键逐个统计代码引用
#   → 02-propkey-usage.tsv
```

**三个限制，读结论前先看**：

1. **`mainserver` 只是原产品的一个切片**。仓库里没有玩法服、跨服、GM 等模块，所以
   「本仓库零引用」**不等于**「线上没人用」。凡是持久化键、配置键、管理命令，零引用只能作为
   「待核查」的起点（§5）。
2. **本机 Maven 走 `-o`（离线）**，本地仓库只有当前使用的版本；DEP02 需要联网解析新版本，
   并且要重新说明「离线构建」的边界。
3. 引用统计是**文本级**（`Select-String` / `regex`），不含反射与 `ServiceLoader` 的字符串。
   凡结论依赖「没有反射」的，§3 里都单独核了 `<className>` / `ServiceLoader` / `META-INF/services`。

## 2. C01：模块与内容分类

### 2.1 九个模块（规模按 `src/main/java` 的 `.java` 文件数）

> 文件数是 **2026-10-30 11:5x 的实测快照**。`actor-virtual` / `actor-pool` / `engine-api` / `engine`
> 有另一个会话在改（mtime 晚于本次统计），数量会变 —— 分类结论不依赖这些数字。

| 模块 | 文件 | 定位 | 结论 |
|---|---|---|---|
| `base-util` | 5 | 最底层工具（字符串/MD5/前置校验），零第三方依赖 | **保留**（已取代无许可证的 `com.legacy.common:utils`，但 mainserver 又把它引回来了，见 §4） |
| `protobuf-support` | 19 | 协议层：描述符池 / cmd 映射池 / 动态消息 / JSON 载荷 | **保留**；⚠ 任务书与根规则文件里写的是 `game-platform/proto` + `com.zyd.game.proto`，**实际目录是 `protobuf-support`、包名是 `com.zyd.game.protobuf.support`** —— 文档漂移，按源码为准 |
| `actor-virtual` | 54 | 虚拟线程版 Actor | **保留** |
| `actor-pool` | 54 | 线程池版 Actor（与上者同设计、不同执行载体，**互不依赖也不可互换**） | **保留**；T07 决定是否只留一套 |
| `engine-api` | 68 | 引擎对外契约（含帧头 `CmdWireMode` / `CmdPayloadFormat`） | **保留**（字节契约，改前必读模块文档） |
| `engine` | 132 | 自有引擎实现 | **保留**（主目标） |
| `engine-demo` | 24 | 示例 handler/extension + 独立入口 `RunEngine` | **保留**（压测端与被测端分进程要用） |
| `mainserver` | 310 | 从上游迁入的基础架构层（外部构件在此模块内） | **迁移中**：外部构件退出（T06）、业务链路迁到自有引擎（T05-B/C/D） |
| `windowbench` | 102 | 压测工具（自有副本） | **保留** |

### 2.2 分类口径（先定判据，再下结论）

| 类别 | 判据 | 谁能判 |
|---|---|---|
| **删除** | ① 代码内零引用；② 无反射/SPI/配置按类名加载；③ 不是持久化键/协议常量/错误码 | 源码可判（本文件） |
| **改名** | 职责已稳定；改名会波及配置键/公开 API 的**另做兼容**；必须同时覆盖驼峰、全大写、`is` 前缀三种形态 | 需一次全仓检索（S02） |
| **合并** | 两份实现做同一件事，且只有一份被使用 | 源码可判（§3.1） |
| **保留** | 有真实消费者，或属于契约（协议/持久化/配置/错误码） | 源码 + 数据可判 |
| **迁移** | 有用，但属于玩法/领域，不该留在公共基础层 | 需业务确认边界（§5） |
| **待核查** | 缺数据或外部模块证据 | 见 §5 |

### 2.3 `mainserver` 25 个包

| 包 | 文件 | 职责（实测） | 分类 |
|---|---|---|---|
| （根包） | 9 | `MyServerObserver` / `EngineServerObserver` / `InfrastructureBootstrap` / `MyResourceRoot` / `MyRequestExecutor` / `MySimpleStatInvokeBehavior` / `MyComplexStatInvokeBehavior` / `ServerLauncher` / `MyDestruct` | **改名 + 删除**：4 个 `My*` 是内部历史命名（S02 改名）；`MySimpleStatInvokeBehavior` / `MyComplexStatInvokeBehavior` / `MyDestruct` 零引用（§3.1、§3.5）→ 删除 |
| `admin` | 18 | 14 个管理命令 + 分发（`AdminExtension`） | **保留**（`shell` 属高风险，§3.5）；`InitRobot` 已明确 `UNSUPPORTED` |
| `annotation` | 4 | 注解 | 保留 |
| `config` | 8 | `AppConfig`（应用侧配置）+ 9 段配置链的装配 | 保留（R00 已收尾） |
| `constant` | 23 | `UserPropKey`(254 常量) / `ZoneResourcePropKey`(140) / 错误码等 | **待核查**（§3.7）：不能按零引用删，键是持久化标识 |
| `container` | 5 | And/Or 条件容器 | 保留（`expr.conditional` 用它，见 §3.3） |
| `counter` | 2 | `CounterProvider`（配置链第 4 段） | 保留 |
| `dao` | 3 | 用户/在线记录 DAO | 保留 |
| `define` | 15 | 配置定义/目录/加载/重载指示（~1400 行） | **待核查 + 收窄**（§3.2）：包外只有 `user/UserMarkConfig*` 在用 |
| `dev` | 12 | 探针与测试辅助（`XtLoginProbe` 等） | 保留（验证工具）；**不得进发行包**（T07） |
| `event` / `event.user` / `event.zone` | 12/5/2 | 事件总线与采样监控 | 保留（`MyEventBusSampleIntervalSupplier` 零引用，§3.6） |
| `expr.conditional` | 8 | 条件表达式函数（概率/保底/周期/互斥） | **删除候选**（§3.3）：`ConditionalExprFuncProvider` 无人实例化、`ConditionalExpression` 零引用 |
| `id` | 2 | ID 生成 | 保留 |
| `log` | 15 | 异步日志写入（配置链第 8 段） | 保留 |
| `monitor` | 7 | 监控门面 + 统计上报 | **删除 4 个 + 保留 3 个**（§3.1）：`RuntimeStatsReportService`/`V2`/`RuntimeStatReporterJob`/`Log4j2StatHelper` 无消费者；保留 `ServerEngineMonitorFacade`（SPI）、`MonitorStack`、`package-info` |
| `objectstorage` | 2 | `ObjectStorageProvider`（第 5 段） | **保留但登记「无业务消费」**（§3.6）：`getZoneDbObjectStorage()` 等 6 个方法零调用 |
| `redis` | 4 | `RedisProvider`（第 3 段） | 保留（R00 已改成状态判定） |
| `reload` | 4 | `ReloadManager` / `ReloadTag` | ~~保留~~ → **2026-11-18 整体删除**（`kureload` / `kumisc` 一起退出；见 `archive/plans/done/dependency-exit.md` 第 1 节与第 6 节） |
| `rmi` | 5 | `RMIProvider` + 两个 `StatInvokeBehavior` 实现 + `RemoteZoneEvent*` + `RMIClientGroup` | 保留 `RMIProvider`（T06 退出）；删两个 `StatInvokeBehavior` 实现与 `RMIClientGroup`（均零引用，后者与外部的 `RemoteZoneEventRMIClientGroup` 重复）；`RemoteZoneEventService` 的 `init()`/`dispatchEvent` **本仓库零调用方** → 属待核查（见 `zone-model-and-rpc-design-2026-10-30.md` §3.1） |
| `scheduler` | 9 | 调度（第 6 段） | 保留 |
| `user` | 80 | 用户/会话/在线表/离线缓存/userjob 客户端 | **保留 + 分批迁移**（T05-B/C/D）；`UserMark*` 与防沉迷见 §3.4 |
| `util` | 36 | 通用工具 | 保留；逐项迁往 `base-util` 属 S02 |
| `zone` | 20 | 区服/战区（第 7 段） | 保留；战区算法属 W01–W03 |

### 2.4 旧内容清单（可执行判据，供 S02 建守卫）

| 内容 | 实测规模 | 判据 | 处置 |
|---|---|---|---|
| 猫图 ASCII（`/\__/\`） | `mainserver` **36 个文件**（`engine` 侧实测 **0**） | 注释里的装饰画 | 删除（噪声） |
| `My*` 前缀类 | **10 个**（+1 用例） | `My` + 名词 | 4 个零引用直接删；其余 6 个（`MyResourceRoot`/`MyServerObserver`/`MyRequestExecutor`/`MyMsgSeqGenerator`/`MyEventMonitorReporter`/`MyWarZoneStrategyFactory`）在 S02 用 IDE 改名（`ResourceRootBridge` 等），**配置里按类名引用的要先做兼容**（`msConfig.xml` 的 `<ServerObserver className>` 就是） |
| `getZoneResouceId` 拼写错误 | **7 处** | 少一个 `r` | 改名（IDE），同时确认没有反射/配置引用 |
| `CBZZ` / `HLG` 等玩法缩写 | 9 / 5 处 | 无含义的领域标识 | 随所属玩法一起判定（§3.7），**不单独改名为 Generic** |
| `UserPropKey` / `ZoneResourcePropKey` | 254 / 140 常量；**372 个零代码引用** | 见 `02-propkey-usage.tsv` | 待核查（§3.7） |
| `ArmyId` 写 0 的兼容行为 | 1 处（`UserDAO`） | 兼容旧表 | **保留并登记**；删列/改语义另立迁移方案 |
| 外部构件的版权/许可声明 | 19 个构件无 `<licenses>` | `THIRD-PARTY-LICENSES.md` | **不得当噪声删除**；`mainserver` 产物在替换完成前不可分发 |

## 3. S01：七类候选逐项核查

每项按任务书要求记录：**谁用 → 何时触发 → 保持什么状态 → 谁负责销毁 → 失败后果 → 结论 → 验收**。

### 3.1 统计上报与旧 RMI 指标适配（重复实现）

| 项 | 结论依据 |
|---|---|
| 谁用 | `RuntimeStatsReportService.INSTANCE`：**零外部引用**（全仓仅自身）；`RuntimeStatsReportServiceV2.INSTANCE`：**零外部引用**；`RuntimeStatReporterJob`：只被 `RuntimeStatsReportService` 的构造器用；`Log4j2StatHelper`：只被上面两个用；`MySimpleStatInvokeBehavior`：只被 `RMIProvider` 一个**未使用的 import** 引用；`MyComplexStatInvokeBehavior`：零引用 |
| 何时触发 | `RuntimeStatsReportService.init()` 会向 `SchedulerManager.Schedulor` 注册一个 **1 分钟固定延迟**任务（`RuntimeStatReporterJob`）—— 但**没有人调用 `init()`**，所以从不触发；`V2` 同理 |
| 保持什么状态 | 一个 `Future<?> future`（未 `init` 时为 null）；无持久状态 |
| 谁负责销毁 | 两个类都**有** `destroy()`（`future.cancel(false)`），但同样没人调用 —— 因为 `init()` 就没被调用过 |
| 失败后果 | 无（不运行就没有失败面） |
| 结论 | **删除 4 个类**（`RuntimeStatsReportService`、`RuntimeStatsReportServiceV2`、`RuntimeStatReporterJob`、`Log4j2StatHelper`）+ **删除 2 个零引用实现**（`MySimpleStatInvokeBehavior`、`MyComplexStatInvokeBehavior`）+ **删除 `rmi/RMIClientGroup`**（零引用，与外部的 `RemoteZoneEventRMIClientGroup` 重复）+ 清 `RMIProvider` 的未使用 import。**保留** `ServerEngineMonitorFacade`（`ServiceLoader` 注册的 `IMonitorFacade`，`SchedulerFactory` 在用）与 `MonitorStack`（R00 新增） |
| 反射/SPI 核查 | `META-INF/services` 只有 `IMonitorFacade` 一条；两个统计类没有 `<className>` 配置引用 |
| 验收 | 删除后 `mvn -B -o -pl mainserver test` 62 绿；`MigrationBoundaryTest` / `PackageInfoCoverageTest` 绿；`grep -r RuntimeStatsReportService` 无残留；`monitor` 包 `package-info` 同步改写 |
| 风险 | 「有人靠反射按类名调它」的可能是**已被证伪**的（无 SPI/无配置键）；但删除前仍应 `grep` 一次运维脚本目录（`server/` 之外的本机脚本不在仓库里，属外部风险） |

### 3.2 `define` 与 `reload`

> **2026-11-18 更新：本节 `reload` 那一半的结论已被推翻。** `reload` 包整体删除 ——
> `ReloadManager` / `ReloadCommonStrategy` / `@KuReload` / `ReloadKey` 全删，GM 命令 `reload` /
> `print_reload` 一起删。原因：表驱动自动重载**从未启动**（`ReloadManager.initial()` 全仓零调用），
> 只剩手动命令；而 `kureload` 没有 `<licenses>` 声明（发行阻断）。`define` 那一半已按本节结论执行
> （2026-11-02 删除）。重做计划见 `archive/plans/done/dependency-exit.md` 第 6 节「热更待重新设计」。

| 项 | 结论依据 |
|---|---|
| 谁用 | `define`：包外**只有** `user/UserMarkConfig`（`extends ConfigReader`、用 `KeyValueConfig`）；`ReloadIndicateDefineCatalog` / `ReloadIndicateDefineRefCatalog` / `DefineUtil` / `XmlDefineLoader` 只在包内互引。`reload`：`DbConfigInitial`、`RedisProvider` 各自 `ReloadManager.instance().register(this)` → **live** |
| 何时触发 | `define`：仅当 `UserMarkConfigReader.INSTANCE.init()` 被调用 —— 而它在 `UserExtension.init()` 里**被注释掉了**（第 41、58 行）→ 整条链当前不触发。`reload`：管理命令 `reload` / `print_reload` 与 `@KuReload` 注解 |
| 保持什么状态 | `define`：配置目录/定义缓存（内存）；`reload`：`ReloadKey` 与重载策略 |
| 谁负责销毁 | `reload` 无销毁需求（内存策略对象）；`define` 无销毁入口 |
| 失败后果 | `define`：配置读不到时抛异常（当前不触发）；`reload`：重载失败会记录日志并保持旧值 |
| 结论 | `reload`：**保留**。`define`：**待核查 + 收窄**——先决定 `UserMark` 是否保留（§3.4）；若 `UserMark` 保留，把 `ConfigReader`/`KeyValueConfig` 抽成最小集，其余 13 个文件按零引用删除；若 `UserMark` 删除，整个 `define` 包删除。**注意**：`ConfigReader` 的构造器里调 `ReloadUtil.addToReloadManager(...)`，也就是「保留 `ConfigReader`」等于保留一条指向 `reload` 的活链路 —— 抽最小集时这条要一起看，别只留下类名 |
| 验收 | 二选一之后：`mvn test` 绿 + `grep` 无残留 + `PackageInfoCoverageTest` 的 `PENDING` 里 `define` 那条更新 |

### 3.3 `expr.conditional`（概率/保底/用户计数表达式）

| 项 | 结论依据 |
|---|---|
| 谁用 | `ConditionalExprFuncProvider`（唯一注册入口）：**无人实例化**；`ConditionalExpression`：**零引用**；其余 6 个函数类只在包内互引 |
| 何时触发 | 从不（没有 provider 就没有表达式函数表） |
| 保持什么状态 | 无 |
| 谁负责销毁 | 无 |
| 失败后果 | **危险的不是删掉，而是留着**：如果外部配置写了 `minGuarantee(...)` 这类函数名，解析时会走「未知函数」分支（取决于外部 `utils` 的表达式引擎行为），而不是明确报错 |
| 结论 | **已删除（2026-11-02，S02）**。删除前核对了三件事：① 本模块零引用（只有包内自引 + `PackageInfoCoverageTest.PENDING` 一条）；② **原版里它只是 `zz.thing.expr.ThingExprOpProvider` 的基类**（`server/pjc5-mainserver` 实测），而 `zz.thing` 属玩法、未迁入 —— 也就是说它的唯一使用者在迁移时就被去掉了；③ 生产配置目录里没有任何 `random(` / `mutex(` / `minGuarantee(` / `period(` / `zonePeriod(` 出现。顺带收益：`com.legacy.common.utils.eval`（外部的表达式引擎）在本模块**只被这个包用**，删掉即整包不再引用 |
| 验收 | 8 个文件删除（快照在 `platform-results/2026-11-02_S02-cleanup/10-before-expr/`，含 SHA256）+ `PackageInfoCoverageTest.PENDING` 同步去掉那一项（守卫会抓「登记了但包不存在」）+ `mvn clean test` 112/2 + 两条端到端探针。**「删后遇未知函数要明确失败」这条仍成立**：将来谁要接表达式，拿到的是外部表达式引擎的「未知函数」报错，而不是 null |

### 3.4 `UserMark*` / 实名防沉迷 / 机器人 / 作弊名单

| 子项 | 谁用 | 结论 |
|---|---|---|
| `UserMarkHandler.needUpdateUserMark` | `UserData:199`（**用户加载路径**）→ `UserMarkDao.needUpdate`（查库） | **live，保留** |
| `UserMarkHandler.isAssistAccount` | `UserData:200` | **恒 `return false`**（方法体就一行，**原版同样如此** —— `server/pjc5-mainserver` 的 `UserMarkHandler` 也是这一行）。也就是说「小号判定」在原版就是**未实现的占位**，不是迁移丢的。注意别被 `UserMarkConfig.isAssistAccount(...)` 骗到：那个方法有真实规则逻辑，但**没有任何调用方** |
| `UserMarkConfig` / `UserMarkConfigReader` / `UserMarkDefine` | `UserMarkConfigReader.getConfig()` **零调用方**；`UserMarkConfigReader.init()` 在 `UserModuleLifecycle` 里是注释状态 | **整条链是死代码**：配置从未加载、真实判定逻辑从未被调用。要它生效需要三步（接线 reader → handler 改调 `UserMarkConfig` → 提供 `usermark.xml`），属产品/玩法配置，**需产品确认规则文件来源**（S02 候选） |
| 防沉迷 `UserService.isEnableAntiAddiction` | `UserService` 内部两处（`247`/`259`）；`initEnableAntiAddiction()` 恒 `false`（原实现整段注释） | **订正（2026-11-02）：原版就是这样**（`server/pjc5-mainserver` 同一行 `return false;`，注释里读的是 `ServerEngine.instance.getConfigValueByKey("EnableAntiAddiction")`，注释原话「默认不开启，目前只有版署版才要加防沉迷」）。**这是产品决定，不是迁移丢失**。要开启时把注释恢复即可 —— 本模块那份已改成读 `AppConfig`，可直接用 |
| 机器人 `AdminHandler_InitRobot` | `AdminExtension` 注册 | **保留**（形状正确：明确回 `UNSUPPORTED` 并指名缺 `zz.heroteam.robot`，`AdminHandler_InitRobotTest` 守着） |
| 作弊名单 `UserService.isCheatUser` | **零调用方**（`addCheatUserIds`/`clearCheatUserIds` 只被 `AdminHandler_CheatUser` 调） | **订正（2026-11-02）：原版同样零调用**（`server/pjc5-mainserver` 也只有定义）。所以「能加不能生效」是**原版既有行为**，不是迁移丢的。封禁的真实入口在 GM 侧（加 id + 立即踢人）；是否要在登录路径拦截需要产品确认，**本模块不擅自加** |
| 实名 `idcard`（外部构件） | `UserDAO`/`UserData` 的 `idCard`/`sdkUserId` 字段 | 保留（字段是持久化契约）；构件替换属 T06 |

### 3.5 `AdminHandler_Shell` 与动态改 worker

| 项 | 结论依据 |
|---|---|
| 谁用 | `AdminExtension.init()` 注册 `shell` / `adjust_request_worker_size` 两个命令；命令由 GM 客户端/脚本发 `AdminRequestEvent` |
| 何时触发 | 运维手工执行；`shell` 直接 `ProcessBuilder` 起进程并把输出回给客户端 |
| 保持什么状态 | `shell`：子进程（`StreamGobblerThread` 两条线程）；`adjust_request_worker_size`：请求线程池参数 |
| 谁负责销毁 | `AdminHandler.destroy()`（`AdminExtension.destroy` 逐个调） |
| 失败后果 | `shell`：命令注入 = 任意代码执行；`adjust_request_worker_size`：改错会让吞吐下降而不报错 |
| 结论 | **保留，但登记为高风险**：① 需要外部消费方证据（谁在用什么脚本）；② 必须有权限入口（当前只靠「能连 admin 端口」）；③ 建议在文档里写明「仅内网/运维网可达」。**不在本轮删**（任务书：不是「没在游戏流程里调用」就可删除） |
| 验收 | 文档登记 + （S02 时）一条守卫：`shell` 命令在非白名单来源上被拒 |

### 3.6 日志写入 / 计数器 / 对象存储 / 定时任务

| 子项 | 状态 | 结论 |
|---|---|---|
| `log`（`DbAsynWriterManager` 等 15 文件） | 配置链第 8 段，**live** | 保留；「保存是否可丢」的语义已在 `lifecycle-and-concurrency.md` 登记 |
| `counter`（`CounterProvider`） | 第 4 段，**live** | 保留 |
| `objectstorage`（`ObjectStorageProvider`） | 第 5 段初始化 **live**，但 `getZoneDbObjectStorage()`/`getUserDbObjectStorage()`/`getConfigDbObjectStorage()`/`getWarZoneDbObjectStorage()`/`getBattleDbObjectStorage()` **零调用** | **保留但登记「无业务消费」**：留着是因为它属于 9 段配置链（去掉要改顺序与失败语义）；若确认不需要，随 T06 一并移除 |
| `scheduler`（9 文件） | 第 6 段，**live**（区服重载、心跳、事件采样都用它） | 保留 |
| `event` 的 `MyEventBusSampleIntervalSupplier` | **零引用**（`EventBus` 用的是 `MyEventMonitorReporter`） | 删除候选（S02） |

### 3.7 `User` / `Zone` / `ZoneResource` 属性容器

| 项 | 结论依据 |
|---|---|
| 规模 | `UserPropKey` 254 常量（1026 行）、`ZoneResourcePropKey` 140 常量；两者合计 **372 个常量在本仓库零代码引用**（`02-propkey-usage.tsv`） |
| 谁用 | `UserPropKey.` 74 处、`ZoneResourcePropKey.` 12 处（`mainserver` 内） |
| 何时触发 | 用户/区服数据加载与保存（`UserData`、DAO） |
| 保持什么状态 | **键名是持久化标识**（属性表按 key 存），也可能被外部玩法模块按名字取 |
| 谁负责销毁 | 属性容器随用户对象回收；有 `setRemoveCallback` 语义的地方见 §0 规则文件 |
| 失败后果 | 删掉一个仍在数据里的键 → 老数据读不出来（静默丢属性）；改名 → 同上 |
| 结论 | **不能按「零引用」删除**（本仓库只是切片）。分两步：① **迁移**：把玩法键从公共基础层移到 Misc/玩法模块（M01/M02 之后）；② **裁剪**：只保留本仓库真正读写的键 + 有数据证据的键。判据是「库里属性表出现过哪些 key」+ 外部模块清单 |
| 验收 | 迁移后：`UserPropKey` 只剩基础层语义；一条守卫用例扫描「枚举里新增的键必须在某个消费者清单里登记」 |

## 4. DEP01：依赖矩阵

### 4.1 声明 vs 实际解析（`mainserver`）

| 构件 | 声明 | **实际解析** | 差异说明 |
|---|---|---|---|
| `com.legacy.common:dbconnector` | 1.4.9 | **1.2.25** | `kumisc 1.3.51` 用范围 `[1.2.0,1.3.0)` 声明，Maven 解析成 1.2.25 并标 `omitted for conflict`。**改声明数字不起作用**（pom 注释已登记，2026-10-28 T00 实测） |
| `dom4j` | 未在 mainserver 声明 | **2.1.4（engine 带来）+ 1.6.1（`utils` 带来）** | 见 §4.2 |
| `io.netty:*` | 经 engine 传递 | 4.1.139.Final ×7 模块 + epoll classifier | `netty-all` 已被三处 exclusion 排除（T05 首要风险已消除） |
| `com.google.protobuf:protobuf-java` | 父 pom 3.10.0 | 3.10.0 | 与 `protoc 3.10.0` 配套（生成物兼容） |
| `com.zaxxer:HikariCP` | 2.7.2（本地仓库唯一） | 2.7.2 | `dbconnector` 声明 `provided` 且期望 4.0.3 |

### 4.2 同包重复类扫描（`01-duplicate-packages.tsv`，107 jar / 1068 包 / 18 个重复包）

| 包 | 提供者 | 判定 |
|---|---|---|
| `org.apache.poi.*`（4 个包） | `poi-3.11` + `poi-ooxml-3.11` | **同版本**，是 POI 自己的拆分方式 → 无害 |
| `org.dom4j.*`（14 个包） | `dom4j-2.1.4` + `dom4j-1.6.1` | **两个大版本同时在场** → 真风险 |

**dom4j 双版本的具体情况**：`org.dom4j:dom4j:2.1.4` 来自 `com.zyd.game:engine`（父 pom 管理），
`dom4j:dom4j:1.6.1` 由 `com.legacy.common:utils:1.0.126` 传递。classpath 顺序上 **2.1.4 在前**
（index 8 vs 27），所以重叠类解析到 2.1.4，只在 1.6.1 里存在的类仍会从 1.6.1 加载 ——
**同一个 `org.dom4j` 包由两个不兼容的 API 世代共同提供**。

- 现状：`mainserver` 的端到端探针（真实库）全绿，说明当前路径没踩到差异；
- 但这是**未登记的风险**（与 `netty-all` 那次同类），且 `AppConfig` 现在也用 dom4j 之外的 JDK DOM，
  `engine` 用 2.1.4 解析 yaml/xml；
- 结论：**T06 移除 `utils` 后自动消失**；在那之前，**不要**给 `utils` 之外的模块加 dom4j 1.x API 调用。
  DEP02 若要升 dom4j（2.1.4 → 2.2.0），必须先排除 1.6.1，否则「升级」只是换了先命中的那份。

### 4.3 逐个依赖的结论

| 构件 | 现版本 | 来源 | 消费者 | 许可 | 官方最新（§见 `03-maven-metadata-facts.md`） | 结论 | 目标版本与依据 | 兼容风险 / 回退 |
|---|---|---|---|---|---|---|---|---|
| `io.netty:*`（7 模块） | 4.1.139.Final | 父 pom | engine / engine-demo / windowbench | Apache-2.0 | **4.1.x 止于 4.1.139**，之后是 4.2.x | **保留** | 无（4.1 线已到头） | 升 4.2 属小版本升级：`ByteBuf` 所有权、epoll classifier、`netty-transport-native-*` 模块拆分都要重验；回退=改父 pom 一处 |
| `protobuf-java` / `-util` | 3.10.0 → **3.21.12**（已升级） | 父 pom | protobuf-support / engine-api / engine | BSD-3-Clause | 3.x 止于 3.25.9；4.x 到 4.36.2 | **已升级（DEP02 第一批，2026-11-02）** | ~~3.25.9~~ → **3.21.12**：3.22–3.25 删了 `Automatic-Module-Name`，会让 `module-info` 编译失败（见 §11.3.1） | 生成物必须与运行库配套（`archive/module-docs/mainserver/proto-codegen.md` 已实测 26.1 生成物在 3.10.0 上编译不过）；回退=父 pom + protoc 一起回退 |
| `slf4j-api` + `log4j-slf4j-impl` | 1.7.36 + 2.17.2 | 父 pom | 全部模块 | MIT / Apache-2.0 | slf4j 2.0.20；log4j-core 2.26.1 | **成组升级（DEP02 第二批）** | slf4j **2.0.20** + `log4j-slf4j2-impl` + log4j-core **2.26.1** | 1.7→2.0 要换绑定构件；换错会**静默变 NOP logger**（engine-demo 的 `LoggingBindingTest` 就是守这个的）；回退=父 pom 三行 |
| `junit` | 4.12 | 父 pom | 全部模块（test） | EPL-1.0 | **4.13.2** | **升级（低风险）** | **4.13.2** | 父 pom 里「不要用 4.13+ API」那条限制随之解除（但要一并删掉那条注释，否则下一个人仍不敢用） |
| `org.dom4j:dom4j` | 2.1.4 | engine | engine（XML/YAML 配置解析） | BSD 风格 | **2.2.0** | **暂缓** | 先排除 1.6.1（§4.2），再评估 2.2.0 | 2.2.0 变更点未查；回退=父 pom |
| `snakeyaml` | 2.2 | engine | engine（yaml 配置） | Apache-2.0 | **2.7** | **可升（低风险，DEP02 第三批）** | **2.7** | 解析规则/默认值需回归 `EngineConfig` 用例；回退=父 pom |
| `HikariCP` | 2.7.2 | mainserver | `dbconnector` 的 `HikariCPConnPool` | Apache-2.0 | **7.1.0** | **待 T06** | 不单独升：`dbconnector` 期望 4.0.3 的 API；换连接池属存储适配器替换 | 升到 4.x/5.x 需先确认 `dbconnector` 的调用面；回退=改回 2.7.2（本地仓库已有） |
| `commons-lang3 3.3.2` / `commons-io 2.4` / `commons-codec 1.10` / `commons-collections 3.2.1` | 传递 | `utils` 等外部构件 | 外部代码 | Apache-2.0 | 未查 | **随 T06 退出** | — | `commons-collections 3.2.1` 有已知反序列化风险，但**只被外部代码用**；不单独升级 |
| `fastjson 1.2.72` | 传递 | `utils` | 外部代码 | Apache-2.0 | 未查 | **随 T06 退出** | — | 同上 |
| `poi 3.11` / `micrometer 1.10.5` / `zip4j 2.6.4` | 传递 | `kumisc` / `utils` | 外部代码 | Apache-2.0 | 未查 | **随 T06 退出** | — | 同上 |
| `mysql-connector-java 8.0.16` | 传递 | `redismoudle` | 运行期 | **GPL-2.0 + FOSS 例外** | — | **不得随产物分发** | 部署方自备（已有策略） | 见 `THIRD-PARTY-LICENSES.md` |
| 19 个 `com.legacy.*` 外部构件 | 见 pom | 直接声明 | mainserver | **未声明** | — | **T06 退出** | — | 产物在替换前不可对外分发 |
| Maven 插件（compiler/surefire/jar/source/javadoc） | 见父 pom | 父 pom | 全部 | — | 未查 | **DEP03 随 T07 一起看** | — | 一次只升一类，别让失败来源混在一起 |

### 4.4 DEP02 批次建议（顺序按任务书默认优先级）

| 批次 | 组 | 为什么排这里 | 前置 |
|---|---|---|---|
| 1 | ~~**protobuf 3.10.0 → 3.25.9**~~ → **实际是 3.21.12（2026-11-02 已落地）** | 它挡着 gRPC（RPC02）。**本行的 3.25.9 已被证伪**：3.22–3.25 删掉了 `Automatic-Module-Name`，`protobuf-support` 的 `module-info` 会编译失败 | 已跑：`mvn -B -o install` 聚合 1278 用例全绿 + 线格式四条守卫全绿；见 `platform-refactor-plan-11-dependency-upgrade.md` §11.3.1 与 `platform-results/2026-11-02_DEP02/landing.md` |
| 2 | **slf4j 1.7.36 → 2.0.20 + log4j2 2.17.2 → 2.26.1** | 与运行期日志链/监控改造耦合；2.17.2 之后的修复值得拿 | `LoggingBindingTest` 必须在；换绑定后确认不是 NOP logger |
| 3 | **junit 4.12 → 4.13.2 + snakeyaml 2.2 → 2.7** | 低风险维护升级，能顺手解除父 pom 里那条 API 限制 | 聚合全量用例跑一遍（2026-10-28 实测 1101 条，之后有新增） |
| 4 | Netty 4.1.139 → 4.2.x | 4.1.x 序列到 4.1.139 为止（Central metadata 之后就是 4.2.0.Alpha1），但 4.2 是**小版本**升级，影响面大 | 先读 4.2 的 breaking changes；`TransportManager`/epoll classifier/UDP/KCP 全套回归 + windowbench 对比 |
| — | HikariCP、dom4j 2.2.0、外部构件的传递依赖 | 都取决于 T06/存储适配器替换 | 不单独排期 |

## 5. 待核查（每项写清「缺什么证据、怎么取」）

| # | 项 | 缺什么 | 怎么取 | 阻塞谁 |
|---|---|---|---|---|
| 1 | `UserPropKey`/`ZoneResourcePropKey` 的 372 个零引用常量 | 库里属性表实际出现过的 key；外部玩法模块的引用清单 | `SELECT DISTINCT PropKey FROM <属性表>`（真实库只读）；向外部模块负责人要枚举引用清单 | S02 裁剪 |
| 2 | `UserMark` 是否保留 | `UserMarkBatch` 是否出现在生产配置；`needUpdateUserMark` 的真实数据来源 | 看生产 `config` 目录 + 库里 `UserMark` 表 | `define` 包去留（§3.2） |
| 3 | 防沉迷 | **用户 2026-11-10 拍板：入口保留、暂不实现**（「防止登录这种设计要留足入口管线」）。现状两把独立开关：踢人调度读公共配置 `EnableAddictionManager`（默认关，管线通但默认不启用）；业务闸门 `UserService.enableAntiAddiction` 硬编码 `false`（`isForbiddenByAddiction` / `getIncomeDamageRate4Addiction` 恒「不限制」）。两处 javadoc 已写明「保留但不实现 + 实现时先统一开关」 | 实现时（版署版）再定：是否限制收入/伤害、踢人算不算限制；**先统一成一把开关**再补判据 | 交付清单 |
| 4 | 作弊名单 | 是否有登录拦截需求。**2026-11-09 核查**：`AdminHandler_CheatUser` 能增 / 删 / 清 / 列，但 `UserService.isCheatUser` 在本模块**零调用**（消费点不在这里 —— 本模块没有战斗逻辑，名单大概是给别的进程用的） | 产品确认：登录或进入玩法时是否要拦作弊名单？要 → 接线；不要 → 删命令（否则 GM 加了没有任何效果） | §3.4 |
| 5 | `expr.conditional` 的函数名是否被外部配置使用 | 生产配置/配置表里的表达式文本 | `grep -r "minGuarantee\|period(" <配置目录>`；DB 配置表 `LIKE` 查询 | §3.3 删除 |
| 6 | `shell` / `adjust_request_worker_size` 的消费方与权限 | 运维脚本清单、admin 端口暴露范围 | 运维确认 | §3.5 保留理由 |
| 7 | `ObjectStorageProvider` 的 6 个 getter 是否被外部用 | 外部模块清单 | 同上 | §3.6 |
| 8 | 各依赖的发布说明与 JDK 基线（netty 4.2、HikariCP 5+/7、dom4j 2.2.0） | 官方 release notes | 各自 GitHub Releases / 官网（本轮只查了 Central 版本清单） | DEP02 批次 4 |

## 6. 与后续任务的接口

- **S02**：按 §2.4 + §3.1/§3.3/§3.6 的「删除」项执行；每项都要 1:1 敏感性验证（删掉→用例红）。
- **C02**：`My*` 改名、`getZoneResouceId` 改名；**先**在 S02 删干净，再改名，避免改完又删。
- **DEP02**：按 §4.4 的批次；每批固定「升级前源码 + 依赖树」证据，回退方式写在提交说明里。
- **T06**：`utils` 退出时连带解决 §4.2 的 dom4j 双版本；`mainserver` 产物在此之前不可分发。
- **T07**：`dev` 包（探针/测试辅助）不得进发行包；`THIRD-PARTY-LICENSES.md` 的 19 个构件条目随替换更新。
