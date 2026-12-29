# mainserver 的外部依赖登记表



> **当前进度以 `archive/plans/done/dependency-exit.md` 为准**（2026-11-18 起）。
> 本文是 2026-10-28 的盘点与历史细节；「还剩哪些、换什么、什么顺序」看那份。

> **2026-11-19 更新：`dbconnector` 已完全退出（含 test 作用域）。**
> 三条 parity 用例改成 golden 向量（`mainserver/src/test/resources/golden/*.tsv`），
> `mvn test` 不再需要外部构件；`dependency:tree` 里 `com.legacy.*` 只剩
> `utils` + `kumonitor-core`。详见 `archive/plans/done/dbconnector-exit-plan.md` §15。
>
> **2026-11-17 更新：pjc5 依赖已全部退出。**
> userjob / RMI（第 ③ 步）与 dbconnector SPI（第 ④ 步）都已删除：
> `mainserver/src/main/java` 的 `com.legacy.game.pjc5.*` import **0 行**，
> `dependency:tree` 里 **0 个 `pjc5-*`**。本表 A–F 六类的代码都已不存在；
> 保留原文是为了留下「当时依赖了什么、为什么这么退」的证据。
> 外部引擎本体与 `utils` / `kumisc` / `kumonitor` 等也已全部退出（2026-11-17），
> 依赖树里不再有外部构件；退出过程见 `own-engine-deployment.md` §6.4。

本模块（`game-platform/mainserver`，包 `com.zyd.game.gameserver`）是 2026-10-28 从
`server/pjc5-mainserver`（外部的、无许可证的 pjc5 主服务器）迁入的**基础架构层**。





这份文档回答一个问题：**这个模块里还有多少东西不是我们自己的，按什么顺序换掉。**





判据（用户 2026-10-28 拍板）：先带着外部依赖把架构跑起来，**逐包登记、逐包替换**。


一次性换掉二十多个构件，等于在没有基线的状态下大改 266 个源文件（268 个 java 文件，


含 2 个 `package-info`）—— 出问题时无法区分「迁移引入」与「替换引入」。所以替换是一条独立的线，每换掉一个就


删掉 `pom.xml` 里对应的依赖块，构建会立刻告诉你还差什么。





## 一、迁移边界





| 项 | 数量 | 说明 |


|---|---|---|


| 源工程 java 文件 | 7949 | 61.6 万行 |


| 其中 `zz` 包（业务） | 7239 | 养成/活动/战斗/任务，**全部不迁** |


| 迁入本模块 | **268** | 268 个 java 文件 = 266 个源文件 + 2 个 `package-info`（`gameserver`、`gameserver.scheduler`）。根包 5 个类（4 个 `My*` + `ServerLauncher`）+ 20 个架构子包 + `event` 根与 `event/user`、`event/zone` |


| 未迁（具体系统） | 32 | `postoffice` 14 / `protobuf` 1 / `stat` 9 / `warzoneseason` 8 |


| 未迁（业务事件） | 413 | `event/<子系统>` |


| 未迁（直接依赖 `zz` 的架构文件） | 3 | `MyExtensionObserver` / `MyServerObserver` / `event/WishLotteryGrandPrizeEvent`，见下。源工程里 import `zz` 的架构文件共 **9 个**：这 3 个没迁，另外 6 个迁入后删掉了业务调用点（§1.2） |





### 1.1 三个没迁的架构文件





它们只做「把业务系统接到框架上」这件事，业务系统本身没迁，留着也无法编译：





- `MyExtensionObserver` —— 注册 `zz.business_addition` / `zz.fix_material` / `zz.holiday` / `zz.rebate`


- `MyServerObserver` —— 注册 `zz.behavior` / `zz.ip2location` / `zz.item_drop` / `zz.refresh_time` / `zz.thing`


- `event/WishLotteryGrandPrizeEvent` —— 引用 `zz.thing.Thing`





原文件仍在 `server/pjc5-mainserver`。接回对应玩法时按原名复制并改包名即可。





### 1.2 迁了但砍掉业务调用点的文件（6 个）





这些文件本身是架构（会话管理、在线记录、战区策略工厂、GM 命令），


但内部有几行调用玩法系统。处理方式是**就地删除并标注 `业务接入点`**，


而不是留一个空实现 —— 空实现会让「看起来在打点、其实什么都没做」这种问题


只在数据侧才暴露。





| 文件 | 砍掉什么 | 后果（接回时要处理） |


|---|---|---|


| `user/AbstractRegisterJobSessionManager` | 登录后 `zz.behavior.MajestyBehavior` / `zz.majesty.MajestyService` / `zz.stat.StatService` / `CKTDataCollectService` 四条上报 | 登录不再产生行为打点与统计。`AccountDAO.incAccountLogin` 的 DB 累加**保留**（去掉它会让「首次登录」判断一直为真） |


| `user/UserHandler` | 登出后同样四条；登录时的 `zz.army.ArmyService.getArmyId` 记 0 | `UserOnlineRecord.ArmyId` 恒为 0 |


| `user/UserOnlineRecordDAO` | `zz.majesty.MajestyService.getMajestyGlobally` 取军团 id，记 0 | 同上 |


| `user/UserAddictionChecker` | 未使用的 `zz.holiday.HolidayService` import（死引用） | 无 |


| `zone/MyWarZoneStrategyFactory` | **整张策略表**：迁入时删掉 7 个玩法 tag / 6 个创建器（军团战 / 3v3 / 军团排行 / 元宝转盘 / 心愿抽奖 / 烤肉宴 v1 与 v2）；2026-10-28 用户决定**留空实现**，连同 17 个通用 tag 一起不再登记 | 现在 `getRegisterWarZoneTags()` 返回空集合、`createWarZoneStrategy()` 恒返回 `null`：任何战区 tag 都**不会创建策略**（不是「走通用策略」）。依据：`WarZoneUpdater.update()` 只遍历已登记 tag（`javap` 核对全运行期 classpath，只有 2 个类引用该方法）。后果是战区匹配不创建策略；启动期 `ZoneManager` 会核对「配置了但没登记」并打一条 warn（`WarZoneStrategyCoverage`），热更新增的 tag 不核对；接回时必须同时补登记与用例（`MyWarZoneStrategyFactoryTest`） |


| `admin/AdminHandler_InitRobot` | 整个 `zz.heroteam.robot.RobotService` | 命令保留，明确回 `UNSUPPORTED` + 说明。删掉命令会让运维脚本得到「未知命令」，分不清「没实现」和「打错了」 |





`MyWarZoneStrategyFactory` 的登记表有 `MyWarZoneStrategyFactoryTest` 守着（含「未登记 tag 返回 null」）。


**`AdminHandler_InitRobot` 的 `UNSUPPORTED` 目前没有行为用例** —— `MigrationBoundaryTest` 只对源码做


import 正则匹配，它守的是「不许 import `zz`」，不是命令行为（2026-10-28 T00 更正；行为用例属 T01）。


接回玩法时这些用例会失败 —— 这是有意的：删掉的登记必须由人来决定要不要恢复。





## 二、外部依赖清单（按替换优先级）





实测：**78 个外部的包、507 处 import、分布在 160 个文件里**（2026-10-28 扫描；T00 复核：


包数与 import 数一致，"267 个文件"是错的 —— 含外部 import 的文件是 160 个）。


下表的「包数/import 数」是同一口径下的实测值，用来判断替换的工作量与影响面。





### 2.1 第一优先级：引擎本体（换掉它才是这次迁移的目的）





| 构件 | 版本 | 包数 | import | 替换目标 |


|---|---|---|---|---|


| `com.legacy.game:mixedserver-main` | 2.2.83 | 13 | 112 | `game-platform/engine`（`GameServerEngine` + `TransportManager`） |





**为什么排第一**：只要它还在，本模块跑的就是外部的引擎，`game-platform/engine` 在这个模块里


没有生效。而「换引擎」不是改 import —— T00 实测本模块用到 `ServerEngine` 的 **24 个成员**


（31 个文件），逐项归属（复用 / 改名 / 应用侧 / 不支持 / 消失）见


`archive/module-docs/mainserver/engine-capability-map.md`。这里只放结论：





| 结论 | 成员数 | 说明 |


|---|---|---|


| 直接复用 | 10 | 发送、会话查找/关闭、在线数、地址、关服、会话执行器 —— engine-api / engine 已有等价能力 |


| 复用但要改口径 | 4 | `getCloseSessionCount` 实际是「待关闭积压」、`getNewSessionCount` 外部**硬编码 0**、直接内存是 **JVM 级**（不是「本引擎传输」） |


| 属于应用侧 | 7 | 配置查键、其他配置目录、监控 facade / 直方图 / operatorMonitor |


| 不支持 | 1 | `browFakeSession`（给 userjob 造「假会话」） |


| 迁移后消失 | 1 | 外部引擎的静态门面设置（改由组合根持有实例） |





所以这一步的真实内容不是「先补齐 7 个 API」，而是：**把 10 个改成走 `ServerContext` /


`TransportManager`、把 7 个留在应用侧、把 4 个先定义口径再谈复用**。


T03 核对后**必须新增的 engine-api 成员是 0 个**（判据见该表 §四）。





#### 2.1.1 netty 两套实现同进程：已消除（2026-10-29）





原来有**三条**传递路径把 `netty-all 4.1.39.Final` 带进运行期 classpath：





```


mixedserver-main ──────────────┐


mixedserver-pb-protocol ───────┼─→ io.netty:netty-all:4.1.39.Final


mixedserver-json-protocol ─→ json-wrapper:1.0.3 ─┘


```





与 `game-platform/engine` 带的 `netty-* 4.1.139.Final`（11 个具体模块）并存时，


重复类 **1805** 个，另有 **859** 个类只有 4.1.39 提供。三条实测证据说明它是**死重量**：





| # | 证据 | 结果 |


|---|---|---|


| 1 | classpath 顺序（`dependency:build-classpath` 的输出顺序即优先级） | 11 个 `netty-*` 4.1.139 全在 `netty-all` **之前**，共享类一律由 4.1.139 提供 |


| 2 | 运行期 `-verbose:class`（真实登录 + 8 连接并发 + 顶号 + 排空） | 加载的 **508** 个 `io.netty.*` 类**全部**来自 4.1.139，`netty-all` 一个都没被加载 |


| 3 | 静态：扫 97 个非 netty jar 的常量池，找那 859 个「只有 4.1.39 才有」的类 | 命中 **0** 次 |





处置：在上面三处依赖上都加 `<exclusion>io.netty:netty-all</exclusion>`，classpath 从 108 条降到 **107** 条，


`netty-all` 消失。排除后：模块用例 **40 / 2 跳过**、生命周期探针、并发探针（含排空）全部通过。





**为什么这次能下结论，而 T00 只写「首要风险」**：T00 看到的是「两个 jar 都在 classpath 上」，


于是把「可能混用」写成了风险；这次补了**顺序**（谁赢）、**运行期实际加载**（谁被用）、


**静态引用**（谁需要它）三样，才能说「没人需要它」。





**两个容易读错的点**（旧注释里都有）：


- 那 859 个类里多数是 4.1.39 时代的**内部类**（`Recycler$WeakOrderQueue`、`SingleThreadEventExecutor$5`…），


  不是「4.1.39 独有的功能」；`Recycler` 本类在 4.1.139 里是有的。


- 「混用会抛 `NoSuchFieldError`」是**推断**，不是观测；实际风险是「若某条路径用到 4.1.39 独有的类，


  会以 `NoClassDefFoundError` 暴露」——**响亮地失败**，不是静默错乱。





**失效条件**：KCP / websocket / http2 / ssl 等 4.1.139 模块集之外的 codec 若被真正用到，


会立刻报 `NoClassDefFoundError`；那时补对应 netty 模块，**不要**把排除去掉。





### 2.2 第二优先级：pjc5 公共领域模型





| 构件 | 版本 | 包数 | import | 替换目标 |


|---|---|---|---|---|


| `com.legacy.game:pjc5-misc` | 1.0.0 | 11 | 95 | 逐包吸收进 `game-platform/base-util` |





只有 4 个包是真正被依赖的，替换时按包做，不要整块重写：





- `misc.constant`（18）—— 公共常量（`ResultConst` / `CounterKeys` / `WarZoneTags` / `AddictionConst` …）


- `misc.config`（25）—— 公共配置缓存（`CommonConfigKeys` / `CommonConfigCache`）


- `misc.timev2`（9）—— 时间参数求值（`TimeParam` / `TimeParamKey` / `TimeParamProvider`）


- `misc.zone.global`（21）—— 全局区服（`GlobalZone` / `GlobalZoneResource` / `GlobalZoneService` …）





另有 `misc.zone.cross_zone_matching`（6）/ `misc.zone`（5）/ `misc.playstate`（5）/


`misc.util`（2）/ `misc.monitor`（2）/ `misc.zone.event`（1）/ `misc.annotation`（1）零星使用。





#### 2.2.1 pjc5 退出的实测顺序（2026-11-11，**顺序是死的，不是偏好**）





全仓 `game-platform/`（排除 `target/` 与 `platform-results/` 快照）对 `com.legacy.game.pjc5.*` 的引用：


**168 处 / 59 个文件**。按构件归属拆分：





| 构件 | 引用数 | 主要符号 | 谁能先动 |


|---|---|---|---|


| `pjc5-userjob-*`（4 个构件） | **31** | `IUserJobClient` / `RegisterJobSessionManager` / `ILocalJobConsumerService` / `SerializableSession` 等 | **必须最先**（RPC04，见 §2.4.3） |


| `pjc5-rmi-dto` | **25** | `RMIProvider` / `RemoteZoneEvent*` / `RMINames` / `ISerializableJob` / `SerializableRunnable` | 与 userjob 同批（RPC04） |


| `pjc5-misc` → `misc.zone`（含 `global` / `cross_zone_matching` / `event`） | **38** | `GlobalZone*` / `ZoneConfig` / `ZoneLoader` / `WarZoneStrategyFactory` | 最大一块，需先把区服模型吸收进 `game-platform`（`server-rpc` 已有 `zone` 模型可复用） |


| `pjc5-misc` → `misc.constant` | **27** | `ResultConst`(14) / `CounterKeys`(7) / `AddictionConst`(4) / `ExprBuilderKeys` / `RedisNames` | **被 userjob 挡住**（见下） |


| `pjc5-misc` → `misc.config` | **24** | `CommonConfigCache` / `CommonConfigKeys` / `PackageStateConfig(Cache)` / `HeartbeatDbManager` / `TagsConfig` | **已完成 2026-11-12**（除 `HeartbeatDbManager`：它返回外部的 `Db`，要等 RMI 那一层退出） |


| `pjc5-misc` → `misc.timev2` | **9** | `TimeParam` / `TimeParamKey` / `TimeParamProvider` | 被 `User` / `Zone` 依赖，随 `misc.zone` 一起 |


| `pjc5-misc` → `misc.playstate` | **5** | `PlayStateService` / `OwnerPlayStates` / `PlayState` | 小，可独立 |


| `pjc5-misc` → `misc.monitor` | **4** | `IMonitorFacade` | 小，可独立 |


| `pjc5-misc` → `misc.util` | **2** | `HolidayUtil` / `TimeScope` | **`TimeScope` 已完成 2026-11-12**（并入自有 `constant.TimeScope`，并加守卫用例 `SingleTimeImplementationTest`）；`HolidayUtil` 随防沉迷 |


| `pjc5-base` → `schedulermonitor`、`pjc5-battle-dto` | **2** | `SchedulerMonitorHelper` / `BattleResultInfo` | 各 1 处，独立 |





**实测：`misc.constant.ResultConst` 去不掉，因为它被 userjob 写进了接口签名。**


`ResultConst extends com.legacy.game.pjc5.misc.constant.ResultConst`，试着去掉 `extends`


（改成自包含：自有 `id` 字段 + `isSuccess/isUnsuccess/noSuccess` + 重复 id 检测）→


**21 处编译错误，全部落在 userjob 边界**：





- `RegisterJobSessionManager#onRegisterFailedInvokeLocally(ResultConst, int)`（3 个子类各报一次）


- `BeforeRegisterValidateResult.failed(ResultConst, …)`（`AbstractLoginRegistrar` 7 处、`UserLoginParam` 1 处）


- `LocalConsumerResult`（`UserWorkerService`）、`MyRequestExecutor` 2 处





所以**顺序**是：`userjob + rmi.dto`（RPC04）→ `misc.constant` → `misc.config` / `misc.zone` / `misc.timev2` → 剩下的小包。


**不要**为了「先去掉继承」在那 21 处写 id 双向转换：那些转换点在 userjob 退出时会全部删掉，


现在做等于白做，而且会让「同一个结果码在两个类型之间来回转换」变成新的排查噪音。


自包含的写法与这次实测的错误清单留在 `platform-results/2026-11-10_user-split/README.md`，届时照抄即可。





**副作用（值得知道）**：因为继承了外部的类，`id` / `getId` / `isSuccess` 由外部的构件定义 ——


在 IDE 里只要那个 jar 没挂进模块，就会报「无法解析 'ResultConst' 中的方法 'super' / 'getId'」，


看起来像我们自己写错了；`mvn` 侧是绿的（见交接文件坑 146）。





#### 2.2.2 减面原则：**替换或重实现，不靠删代码**（2026-11-11，用户拍板）



**原则**（用户 2026-11-11 明确）：**能够替换的替换掉，不能够的自己重新实现，而不是引入依赖。**

三条推论，都是踩过的：



1. **不要用「删掉零调用方的功能」来减面**。2026-11-11 试过一次并**已全部回退**：把「全局假人登录」

   整条链（`UserService#runJobGlobal` / `#fakeUserGlobalLogin` / `UserHandler#handleGlobalFakeLogin` /

   `GlobalFakeUserRegisterJobSessionManager` / `FakeUserGlobalRegisterListener` /

   `MyRequestExecutor#sendJob2UserGlobal` / `UserSerializableRunnable`）当死代码删了，

   理由是「链头两个方法零调用方」。**零调用方 ≠ 该删** —— 那是「跨进程任务投递」的能力入口；

   正确做法是把 `SerializableRunnable` / `RegisterJobSessionManager` 这些**外部的类型用自己的实现换掉**，

   能力保留、依赖消失。

2. **删 pom 里的直接声明 ≠ 减面**（实测）：删掉 `pjc5-battle-dto` 的直接声明后，

   `dependency:tree` 显示它仍从 `pjc5-rmi-dto -> pjc5-heroteam-dto` 传递进来。

   同理 `pjc5-heroteam-dto`（2026-11-10 那次）。要真减面只有两条路：换掉带它进来的那个构件，

   或者吸收完它的所有包。

3. **抄外部常量必须能被断言**：自己重实现常量类时用反射逐字段比对自有版与外部实现

   （`LegacyConstantParityTest`）。抄错一个字符的表现是「线上已有的 Redis 键读不到」，

   不是编译错误。



**已完成的重新实现（2026-11-11）**



| 外部的 | 自有的 | 变化 | 校验 |

|---|---|---|---|

| `misc.constant.ExprBuilderKeys`（55 个 `String`） | `com.zyd.game.misc.consts.ExprBuilderKeys` | 原先 `extends` 外部类，现为自有 55 个常量 | `LegacyConstantParityTest#exprBuilderKeysMatchLegacy` |
| `misc.constant.RedisNames`（6 个 `String`） | `com.zyd.game.misc.key.RedisNames` | 同上 | `#redisNamesMatchLegacy` |
| `misc.constant.AddictionConst`（10 个常量） | `com.zyd.game.misc.consts.AddictionConst`（新建） | 4 个文件的 import 切换 | `#addictionConstMatchLegacy` |
| `misc.constant.KeyBuilder` | `com.zyd.game.misc.key.KeyBuilder` | 原文件就是抄外部实现的（还依赖 `KuArrayUtil`/`KuStringUtil` + 一个调试 `main()`），改成**自包含**：不引外部工具、去掉 `main`、补 `key()` | `#keyBuilderSemanticsMatchLegacy`（3 种构造 × 4 种入参形状） |
| `misc.constant.CounterKeys`（外部实现 ~60 个前缀） | `com.zyd.game.misc.key.CounterKeys` | 只收录本模块用到的 **5 个**前缀（`TEST_ACCOUNT=0` / `ADDICTION=2` / `USER_MARK=64` / `USER_FIRST_LOGIN=153` / `USER_TOTAL_ONLINE_SECONDS=244`，值用反射调外部实现 `key()` 取出，不是手抄）；6 个文件的 import 切换 | `#counterKeysMatchLegacy`（每个前缀比 `key()` + 4 种入参形状） |
| `misc.config.CommonConfigKeys`（外部实现 50+ 个键） | `com.zyd.game.misc.consts.CommonConfigKeys` | 只收录本模块用到的 **14 个**键（值反射调外部实现 `getKey()` 取出）；8 个文件的 import 切换 | `#commonConfigKeysMatchLegacy`（逐键比 `getKey()`） |

**2026-11-12：这六个类全部搬到 `game-platform/misc`（用户拍板「公共代码抽离」，模块名沿用 MISC）。**
理由：它们是**跨角色共享的线上契约**（游戏服写、GM/统计读），放在某一个服的包里，别的角色只能复制
（必然漂移）或反向依赖（依赖方向坏掉）。落点：

| 包 | 内容 | 为什么分两个包 |
|---|---|---|
| `com.zyd.game.misc.key` | `KeyBuilder` / `RedisNames` / `CounterKeys` | "怎么拼 + 第一段叫什么"，改一个字符就换键 |
| `com.zyd.game.misc.consts` | `CommonConfigKeys` / `ExprBuilderKeys` / `AddictionConst` | "外部真相"（配置库键名 / 配置表类型号 / 政策口径） |

两个包都只用 `java.base`，所以 `misc` 模块"没有 `requires`"这条约束**仍然成立**
（`MiscClasspathIsolationTest` 仍绿）。依赖方向：`mainserver -> misc`（无环，`misc` 不认识任何服）。
`misc` 自己的守卫（不依赖外部构件、长期有效）：`KeyBuilderTest`（4 条语义）+ `ConstsShapeTest`
（4 条形状：非空、无前后空白、无重复值）。

**计数器前缀这一组为什么必须比 `buildKey` 而不只比前缀**：前缀相同、拼接方式不同，
写进去的仍是两个不同的键（`2_dot_xxx` vs `2dotxxx` 肉眼都像对的），而两条日志都不报错。



**判据**：6 条比对用例绿（日志 `platform-results/2026-11-10_user-split/20-*`、`24-*`、`28-*`），并做过三次 1:1 敏感性 ——
把 `RedisNames.COUNTER` 改成 `"counter1"` 后失败并回显 `expected:<counter[]> but was:<counter[1]>`（`21-*`）；
把 `CounterKeys.USER_MARK` 的前缀从 `"64"` 改成 `"65"` 后失败并回显
`CounterKeys.USER_MARK 的 key() 不一致 expected:<6[4]> but was:<6[5]>`（`25-*`）；
把 `CommonConfigKeys.GAME_ID` 的键从 `"gameId"` 改成 `"gameID"` 后失败并回显
`<CommonConfigKeys>.GAME_ID 的 getKey() 与外部实现不一致 expected:<gameI[d]> but was:<gameI[D]>`（`29-*`）。
`mainserver` 用例 **203 / 0 失败 / 2 跳过**（`22-*`、`26-*`、`30-*`）；
搬到 `game-platform/misc` 后 `misc` **131 / 0**、全聚合 14 个模块 **BUILD SUCCESS**（`32-*`/`34-*`），
`misc` 自己的两条形状守卫也做过 1:1 敏感性（改分隔符 / 给键名加尾部空格 → 3 条红，`33-*`）。


**这条用例什么时候删**：外部的 `pjc5-misc` 离开依赖树时它会因 `Class.forName` 失败而红 —— 那是预期的，

把用例一起删。**不要**改成「找不到就跳过」，那样在还依赖外部构件的阶段抄错也测不出来。



**减面度量的口径**：只数 `mainserver/src/main/java` 里的 `import com.legacy.game.pjc5...` 行

（之前的「168 处」把注释与用例字符串也算进去了，会误导）。2026-11-12 进度：
**148 行 / 50 文件 → 135 行 / 45 文件**；另有 4 处非 import 的全限定引用
（`ResultConst extends`、`UserResponses` 的入参类型、2 处外部 `UserResultConst`）—— 全部属 `ResultConst` 那一组。
以后报进度用这个口径。

**`misc.config` 的「数据访问」那半：已完成（2026-11-12）**

自有实现：`game-platform/misc/src/main/java/com/zyd/game/misc/config/`（7 个类型 + package-info）。
它**不认识数据库**：只认 `ConfigRowSource`（数据来源端口）与 `ReloadScheduler`（调度端口），
真正碰 JDBC 的只有 `JdbcConfigRowSource` 一个类（走自有数据层 `data-support` 的 `com.zyd.game.jdbc`）。
游戏服侧的接线是 `gameserver/config/ConfigCaches`（组合根：连库 + 建缓存 + 生命周期）与
`SchedulerReloadAdapter`（把 `IKuScheduleManagement` 适配成端口）。

| 外部的 | 自有的 | 关键语义（改了就"配了没生效"且不报错） |
|---|---|---|
| `CommonConfigCache`（`KeyValueCache` / `KeyValueWrapper`） | `misc.config.CommonConfigCache` | 无默认值的 `getValueAsString` 键缺失时**抛**；`getValueAsInt` 走 `parseInt(trim())`；`getValueAsBoolean` **只认 `"true"`**（`"1"` / `"yes"` 都是 false） |
| `PackageStateConfigCache` | `misc.config.PackageStateConfigCache` | 只有 `IsUsing=1` 的行进缓存；**列顺序是契约**（`SELECT_ALL_SQL` 与 `fromRow` 必须同步改）；主键 `envId_packageId_version` |
| `PackageStateConfig` | `misc.config.PackageStateConfig` | 不可变值对象；`buildKey(envId, packageId, version)`；**`IsUsing` 是 `tinyint`，字符串是 `"1"`** —— 不能用 `Boolean.parseBoolean`（见下） |
| `TagsConfig` | `misc.config.TagsConfig` | 分隔符 `"#"`、空项忽略、保持书写顺序、三个集合不可变、按内容 `equals` |
| `HeartbeatDbManager` | **仍外部** | 它返回外部的 `Db`，消费方是外部的 `KuRMIFacade`；要等 RMI 那一层退出 |

**连库路径**（外部的 `Db` / `DbManager` 没有 `DataSource` / `Connection` 访问器，`javap` 实测）：
`new DbResource(MyResourceRoot.root).reload()` → 找 `groupName="resource"` → `DbInfo.masterSlaveInfo`
→ `connPoolInfos[0]`（**主库**，从库有复制延迟）→ `new DriverManagerDataSource(url, user, password)`。
口令是外部 loader **已解密**的明文，只交给 `DriverManagerDataSource`（它的 `toString()` 打码），不进日志。

**失败语义**：`ConfigCaches.initial` 重复调用抛（进程级单例）；未初始化时取用抛并指名"先跑
`ConfigCacheInitial`"；任一缓存 reload 失败会**停掉已启动的那个再向上抛** ——
否则调度器上会留一条每 30 秒失败一次的周期任务，关服时还会因为"另一个没初始化"再报一次错。

**实测契约**（反编译取得）：`CommonConfig` 表 `Name varchar(100) PK` / `Value varchar(100)`；
`PackageStateConfig` 列序 `EnvId, PackageId, Version, AllowedZoneTags, HiddenZoneTags, DenyZoneTags,
AllowedNoticeTags, HiddenNoticeTags, DenyNoticeTags, IsUsing`；库组 `resource`；刷新间隔 30 秒。
旧版列布局（没有 `AllowedZoneTags` 列）**不支持**：当前线上结构是 2021 年 `ALTER` 之后的 10 列，
静默兼容只会让"标签读串"更难发现。

**这一层逼出的一条真实缺陷（2026-11-12）**：`IsUsing` 是 `tinyint(4)`，
JDBC 取字符串是 `"1"`，而 `Boolean.parseBoolean("1")` 是 **false** —— 第一版会让**所有行都进不了缓存**
（外部实现用 `rs.getBoolean`，对 1 返回 true）。表现是"包状态配置配了没生效"、没有任何报错。
修法：`parseUsing` 把 `"1"` / `"true"`（忽略大小写）认成 true。

**判据**：`CommonConfigCacheTest` 13 条 + `PackageStateConfigCacheTest` 13 条（**不需要库**：
假 `ConfigRowSource` 喂固定行）+ `JdbcConfigRowSourceTest` 4 条（**真实库**，测试库
`platform_test_config`，见 `game-platform/db/test-fixtures/96-platform_test_config.fixture.sql`；
2026-12-28 起默认真库执行，不再跳过，缺配置 / 驱动 / 连库直接失败）。
`misc` **158 / 0 / 1 跳过**。两次 1:1 敏感性：`parseUsing` 改回 `Boolean.parseBoolean` → 8 红 1 错；
`SELECT_ALL_SQL` 调换 `HiddenZoneTags` / `DenyZoneTags` → 真实库用例恰好 1 条红
（`expected:<[d]> but was:<[h]>`）。证据 `platform-results/2026-11-12_config-cache/`。

之后：`misc.zone`（38 处，最大一块）→ `misc.timev2`（9 处，随 `misc.zone`）→
`misc.playstate` / `misc.monitor` / `misc.util` / `schedulermonitor` → `rmi.dto` / `userjob.*`。


### 2.3 第三优先级：通用工具与数据访问





| 构件 | 版本 | 包数 | import | 替换目标 |


|---|---|---|---|---|


| `com.legacy.common:utils` | 1.0.126 | 11 | 136 | `game-platform/base-util`（现只有 `Digests` / `Preconditions` / `Strings`，差得最多） |


| `com.legacy.common:dbconnector` | 1.4.9（**实际生效 1.2.25**，见 §5.2） | 2 | 42 | 自有数据访问层 |


| `com.legacy.nosql:redismoudle` | 1.0.35 | 3 | 10 | 自有 Redis 客户端封装 |


| `com.legacy.common:kurmi` | 1.0.32 | 4 | 14 | 自有跨进程/RMI 通道 |


| `com.legacy.common:kumisc` | 1.3.51 | 3 | 9 | 拆分：`id` 生成、`destruct` 生命周期、`reload.v1` |


| `com.legacy.counter:counterfacade` | 1.0.27 | 2 | 6 | 自有计数器 |


| `com.legacy.common:kureload` | 1.1.4 | 2 | 5 | 自有热更（配置重载） |


| `com.legacy.common:objectstorage` | 1.0.2 | 2 | 4 | 自有对象存储 |


| `com.legacy.common:idcard` | 1.0.11 | 1 | 8 | 实名/防沉迷接入（外部服务，换的是封装而不是服务） |


| `com.legacy.common:kumonitor-core` | 1.0.3 | 2 | 3 | 自有指标上报 |


| `com.legacy.common:kudao` | 1.0.37 | 1 | 1 | 自有 DAO 工具 |





**注意 `utils` 的连带代价**：`game-platform/engine` 当初就是为了甩掉它才不依赖 `utils` 的


（它会拖进 `kumonitor` / `container-runtime` / `fastjson`）。本模块把它拖回来是


「先跑起来」的代价，不是长期方案 —— 这也是为什么它排在第三而不是第一：


先换引擎，再换 `utils`，两次改动各自可归因。





### 2.4 第四优先级：pjc5 业务 DTO 与用户任务链





| 构件 | 版本 | 包数 | import | 替换目标 |


|---|---|---|---|---|


| `com.legacy.game:pjc5-userjob-*`（4 个） | 1.0.0 | 6 | 28 | 自有用户任务框架 |


| `com.legacy.game:pjc5-rmi-dto` | 1.0.0 | 5 | 26 | 自有跨服 DTO |


| `com.legacy.game:pjc5-battle-dto` | 1.0.0 | 1 | 1 | 自有战斗 DTO |

| ~~com.legacy.game:pjc5-heroteam-dto~~ | 1.0.0 | 2 | **0** | **2026-11-10 已从 pom 移除直接声明**：本模块零 import；但它由 pjc5-rmi-dto 传递带入，依赖树里仍在（mvn dependency:tree 实测），所以**许可面不变**，要真正移除必须先换 pjc5-rmi-dto |


| `com.legacy.game:base-schedulermonitor` | 1.0.0 | 1 | 1 | 自有调度监控 |





这一批最接近业务，但 `user` / `zone` / `scheduler` 三个包都直接依赖它们


（`RegisterJobSessionManager` 是登录链路的核心），所以先随架构一起进来。





#### 2.4.1 拆成两类：一类是「接口」，一类是「能力」（2026-11-02 实测）





把 `import com.legacy.game.pjc5.userjob*` 的 14 个文件按「为什么还在用」分成两类 ——


这两类的处置完全不同，混在一起会得出「userjob 不能退」的错结论：





| 类别 | 文件（import 数） | 现状 | 归宿 |


|---|---|---|---|


| **A. 登录编排的接口**（`RegisterJobSessionManager` / `AttachObject2JobSession` / `BeforeRegisterValidateResult` / `LocalJobSessionIdentifier` / `SerializableSession`） | `AbstractLoginRegistrar`(2)、`UserLoginParam`(3)、`UserLoginParam4Fake`(2)、`LocalRegisterDriver`(3)、`LoginSessionHandle`(1)、`DefaultJobSessionIdentifier`(3)、`UserHandler`(1)、`UserConstTextIdHelper`(1)、3 个 `*RegisterJobSessionManager` | **登录主路径仍在用**；但**驱动**已经换成 `LocalRegisterDriver`（引擎 lane） | **先抽自有契约**（见 §2.4.2），再随 T06 换掉这 5 个类型 |


| **B. userjob 客户端能力**（job 路由 / 假用户 / 本地消费 / worker 调整 / 监控点 / RMI 注册） | `MyRequestExecutor`(11)、`DefaultLocalJobConsumeService`(1+1)、`LocalUserSerializableJobGroup4LocalConsume`(2+1)、`UserSerializableRunnable`(1)、`UserWorkerService`(1)、`UserJobClientMonitorPointsImpl`(1)、`DefaultUserJobClientRMIRegisterFacade`(1) | **本模块零业务调用方**：`UserHandler.handleLocal/GlobalFakeLogin` 零调用方、`UserService.runJobGlobal` 零调用方；`DefaultLocalJobConsumeService` 只在 `MyRequestExecutor` 构造里创建（自有引擎不实例化它） | **RPC04**（gRPC 有类型命令替换 `SerializableRunnable` 与 RMI 事件，见任务书 §10.7） |





**判据（可复现）**：`Select-String -Pattern 'import com\.legacy\.game\.pjc5\.userjob'` 按文件分组；


B 类每一项再查调用点（不是查定义）。**「零调用方」只用于 B 类** —— A 类是登录主路径，天天在跑。





**为什么 B 类不按零引用直接删**：它持有的是「跨进程任务投递」这项**能力**的入口。


能力本身要不要保留是产品问题（本模块当前没有使用方），但入口一旦删掉，


将来接 RPC04 时要重新设计一遍「任务怎么表达、怎么寻址」。所以先登记，随 RPC04 一起替换。





#### 2.4.2 A 类的退出路径：先抽自有契约（**已完成 2026-11-02**）





`LocalRegisterDriver`（lane 上的注册编排）对管理器的依赖**只有三个方法**：





```


beforeRegisterValidate(attach) → 结果（成功 / 失败码 + 提示文本）


onRegisterFailedInvokeLocally(attach, resultConst, failTextUId)


doRegisterLocal(attach, preMachineLocationInfo)


```





所以引入了一个三方法的自有接口 `user/LoginRegisterPlan`（+ 自带的 `Validation` 结果类型），


`AbstractLoginRegistrar` **同时实现**自有接口与外部的 `RegisterJobSessionManager`：





| 改动 | 结果 |


|---|---|


| `LocalRegisterDriver` 参数改成 `LoginSessionHandle` + `LoginRegisterPlan` | **零 userjob import**；原先的 `instanceof AbstractRegisterJobSessionManager` 运行期检查被类型系统取代 |


| `UserHandler.handleLogin` 参数改成公共父类 `AbstractLoginRegistrar` | **零 userjob import**（userjob 分支做一次类型使用） |


| `AbstractRegisterJobSessionManager.validate/onRejected/register` | 三个委托方法，业务主体一行未改 |


| `import com.legacy.game.pjc5.userjob*` 总量 | **14 文件 / 33 处 → 12 文件 / 29 处** |





**判据**：`LocalRegisterDriverTest` 的替身实现的是自有契约（不 import userjob）——


也就是说「自有引擎的登录链不依赖 userjob」这条结论是**可编译的约束**，不是文档里的一句话。


证据 `platform-results/2026-11-02_T06-A/`（四条端到端 + 一条敏感性 + `clean test` 112/2）。





**剩余耦合点：已全部解除（2026-11-16 / 2026-11-23）**：



1. `LoginSessionHandle` 不再实现任何外部接口（2026-11-16），2026-11-23 又改掉了外部概念名（原 `DefaultAttachObject2JobSession`）；



2. `UserLoginParam.registerValidate` 的返回类型已是自有的 `LoginRegisterPlan.Validation`（外部 `BeforeRegisterValidateResult` 已从代码中消失）。





#### 2.4.3 B 类（userjob 客户端能力）的退出顺序（2026-11-09 登记）

**状态（2026-12-13 核对）**：下表是 2026-11-09 登记的施工顺序，**已全部走完或失效，不要再按它施工**；原表保留作历史记录。逐条：

| 步 | 现状 | 依据 |
|---|---|---|
| 1 | 已完成 | `server-rpc` 的 `peer.contract`（`@PeerContract` / `PeerMethodCodec`）已用于 9 个契约接口的 9 个入站处理器，见 `archive/plans/done/rpc04-task-contract-design-2026-11-23.md` §9.2 |
| 2 | 已完成（2026-12-13） | `UserService.runIfOnline*` 只剩 `runIfOnlineInZoneUnit`，投递走 `UserSerialDispatch`；表中另外两条路径（假人登录、`RemoteZoneEventRMIServiceImpl`）已随外部引擎删除 |
| 3 | 已失效 | `closeJobSession` 的代码引用为 0：userjob 路径已删，没有「最后一个 job」可挂 |
| 4 | 已完成（2026-11-16） | `DefaultLocalJobConsumeService` / `fakeUser*` / 假人登录四件套均已删除，见 `own-engine-deployment.md`「第 ③ 步实际删了什么」 |
| 5 | 已完成（2026-11-16） | `MyRequestExecutor` 的代码引用为 0，只剩注释 |
| 6 | 已完成 | Java 源码里对 `com.legacy.game.pjc5.*` 的 import 为 0（只有边界用例里的字符串字面量提到它，用来断言它不再被引用） |

B 类现在**只保留入口、不再往上加功能**（代码里已标「等 RPC04」：


`MyRequestExecutor` 类注释、`UserService.runJobGlobal` / `fakeUser*`、`DefaultLocalJobConsumeService`）。


退出必须按这个顺序，换序会先断掉一条还在用的路径：





| 步 | 做什么 | 为什么必须在这个位置 |


|---|---|---|


| 1 | 用 RPC04 的契约层定义「任务投递」的接口（`server-rpc` 的 `peer.contract`：接口 + `PeerMethodCodec`） | 它替换的是 `SerializableRunnable` 与 RMI 事件；没有新契约就删不掉旧入口 |


| 2 | 把 `UserService.runIfOnline*` 的投递实现换成新契约（**唯一还在被业务调用的入口**：`ZoneOpenDayScheduler`、`AbstractFakeUserRegisterJobSessionManager`、外部引擎的 `RemoteZoneEventRMIServiceImpl`） | 这一步之前删 userjob，等于让「开服天数变化通知」等三条路径直接断掉 |


| 3 | 改 `AbstractRegisterJobSessionManager.closeJobSession`：它现在靠 `isUserJobClientAvailable()` 判定要不要挂最后一个 job | 删掉 userjob 之后该判定恒 `false`，语义要换成「引擎 lane 上挂」；不改就是静默丢最后一个 job |


| 4 | 删 `DefaultLocalJobConsumeService` + `UserService.fakeUser*` + `UserHandler.handleLocal/GlobalFakeLogin` | 这一步之后它们已经零调用方（2026-11-09 核对） |


| 5 | 删 `MyRequestExecutor` 的 job 路由与 userjob 装配（`_executeOnce` 里的 client / sender / receiveder 三件套） | 它是最后一块 import；前面每一步都依赖它 |


| 6 | 随 T06 去掉 `pjc5-userjob-*` / `pjc5-rmi-dto` 依赖 | 最后一步才可能编译通过 |





**缺陷（已修 2026-11-09）**：第 2 步之前，`runIfOnline` 在**自有引擎**上会 NPE ——


`MyRequestExecutor.sendJob2UserLocally` 直接用 `userJobManagementService`，而自有引擎不实例化


`MyRequestExecutor`（该字段为 `null`），也没有 `isUserJobClientAvailable()` 判定。


触发条件：`ZoneOpenDayScheduler` 检测到开服天数变化**且**此刻有在线玩家（`UserOnlineRecord`


每分钟那条调度的注册已在 `UserHandler` 里被注释掉，所以只剩这一处）。


表现：每 3 秒一条调度异常，客户端收不到 `ZoneOpenDaysChangeEvent` —— 从外部看只是「开服天数没更新」。





**修法与取舍**：选**走引擎 lane**（不是「当前线程直跑」）。直跑会把任务插到同一会话正在执行的消息处理


中间，而任务改的正是同一个 `User` 的状态 —— 那是把「一条调度异常」换成「偶发数据错乱」，更糟。


实现：`UserService.runIfOnline*` 按 `UserHandler.instance.laneExecutorOrNull()` 二选一 ——


有 lane（自有引擎）走 `UserLaneDispatch.post`（`submit`，只入队）；没有（外部引擎）仍走


`sendJob2UserLocally`，**行为零变化**。投递被拒（邮箱满 / runtime 已关闭）时记 WARN 并返回


`ResultConst.EXCEPTION`，不重试（会把一次满邮箱变成堵死的调度线程）。


判据：`UserLaneDispatchTest` 2 条（只入队不直跑 / 被拒返回失败码）+ 一次 1:1 敏感性


（改成直跑 → 2 条同时红）。证据 `platform-results/2026-11-09_peer-routing-refactor/15-*`、`16-*`。





**注意**：这一步只是把「自有引擎那条路」修通，**没有**改变第 2 步（换 RPC04 契约）的必要性 ——


lane 是**进程内**的投递，跨进程投递仍然要 RPC04。





### 2.5 协议层





| 构件 | 版本 | 包数 | import | 替换目标 |


|---|---|---|---|---|


| `com.legacy.protocol:message-api` | 1.0.9 | 1 | 5 | `game-platform/protobuf-support`（`com.zyd.game.protobuf.support`） |


| `com.legacy.protocol:protobuf3-wrapper` | 1.1.6 | 1 | 1 | 同上 |





**2026-11-10 复核：这一步的真正阻塞不是「编解码不一致」，而是外部引擎本身要用它。**





沿调用链查下来（`EnginePbResponseSender`）：





```


外部 Message（com.legacy.protocol.message.Message）


  → 逐字段拷进自有 HashMessage（com.zyd.game.protobuf.support.Message.create()）


  → ServerContext#sendCmdPbResponse → 引擎按 cmd 查下行类型并组帧


```





也就是说**自有引擎路径上，外部 `Message` 从不被序列化** —— 它只是个字段容器，拷完就丢。


`HashMessage` 的 `writeTo()` 抛 `UnsupportedOperationException`（它没有描述符，故意不硬造字节）


在这里**完全不影响**，因为组帧是引擎按 cmd 做的。





真正需要 `protobuf3-wrapper` 的是**外部引擎**：`mixedserver-2.2.82` 与 `mixedserver-pb-protocol`


的 pom 都声明了它（当时 `mainserver` 缺省仍用外部引擎）。所以：





| 路径 | 需要 message-api / protobuf3-wrapper 吗 |


|---|---|


| 自有引擎 | **不需要序列化能力**；代码里那 6 处 import 只是为了构造字段容器 |


| 外部引擎（当时的缺省） | **需要**：回包由外部的协议层序列化 |





**结论（当时）**：这两个构件不能先于「切到自有引擎 + 删除外部引擎」移除。


之前记的「替换目标是 `protobuf-support`」方向没错（`com.zyd.game.protobuf.support.ProtobufMessage`


就是描述符驱动、可序列化的对应物），但**顺序错了** —— 它排在 D 步与 mixedserver 退出之后，


不是一件可以单独做的替换。判据：`mainserver` 不再 import `com.legacy.protocol.*`


且外部引擎构件已退出依赖树。





（顺带纠正一个容易踩的点：`com.zyd.game.protobuf.support.Message.create()` 返回的 `HashMessage`


**不可序列化**。谁把它当成「和外部 `Message` 一样能发」来用，只会在 `writeTo` 时拿到


`UnsupportedOperationException`；要发就建 `ProtobufMessage.create(消息全限定名)`。）








**这两个版本号不能动**：1.1.6 的 jar 里没有 `com.legacy.protocol.Message`


（那在 `message-api` 的另一个包名下），而 1.0.12 自带它却没有


`ProtobufMappingPool.getCmdsByMappingType`。两版都提供


`com.legacy.protocol.protobuf_wrapper`，同 JVM 下「同一个类由两个 jar 提供」，


生效的那份由 classpath 顺序决定 —— 现象是「两端编解码对不上」，而两边 pom 都看起来正常。


完整理由与证据见 `game-platform/pom.xml` 的注释。





2026-10-28 T00 实测：当前组合（1.0.9 + 1.1.6）在运行期 classpath 上**没有重复类**


（`com/legacy/*` 的重复项为 0）。上面描述的是「选错版本」的风险，不是当前状态。





## 三、许可风险（必须先读）





**本模块目前依赖 20 多个"没有声明许可证"的构件**，这是本迁移最大的一处代价，


也是 `game-platform/` 原本刻意避免的情况：





- `game-platform/THIRD-PARTY-LICENSES.md` 明确记着：`base-util` 与 `protobuf-support`


  就是为了取代 `utils` / `dbconnector` / `protobuf3-wrapper` / `message-api`


  这几个**没有声明许可证**的构件才重写的；


- 2026-10-26 还专门从 `windowbench` 去掉了 `dbconnector`（它会传递引入 GPL-2.0 的 mysql 驱动）；


- 而 `mainserver` 现在把它们**又都引了回来**，另外还有 `mixedserver-main` /


  `pjc5-misc` / `pjc5-rmi-dto` / `pjc5-userjob-*` 等同样没有许可证的构件。





2026-10-28 T00 补的可复核证据：





- 抽样的 19 个外部构件，本地仓库里的 pom **全部没有 `<licenses>` 段**；


- `utils` / `mixedserver-main` / `pjc5-misc` / `protobuf3-wrapper` 的 jar 内


  **没有 LICENSE / NOTICE / COPYING 条目**；`server/` 根目录也没有 LICENSE 文件；


- MySQL 驱动（GPL-2.0 + FOSS 例外）**已经在运行期 classpath 上**


  （`mysql-connector-java 8.0.16`，经 `redismoudle` 传递）。这与


  `game-platform/THIRD-PARTY-LICENSES.md` 的「本工程刻意不打包」不是同一口径：


  平台自有模块确实没有打包，但本模块的运行期依赖里带着它。





判据（**分发前必须满足**）：





1. **`mainserver` 目前不可对外分发**。`game-platform/` 整体是 AGPL-3.0 + 商业双许可，


   而依赖一个「许可证未知」的构件，等于让拿到产物的人承担一份无法声明的义务；


2. 要分发就得先完成 §2.1–§2.4 的替换，或者把这 20 多个构件的许可证逐个核实并登记进


   `game-platform/THIRD-PARTY-LICENSES.md`（**"未知"不是"没有"**，私有仓库里的 jar


   也可能带许可证文件，只是没写进 pom）；


3. 这条不影响本机开发与内部验证 —— 它影响的是「能不能把产物给出去」。





**这条必须写在最显眼的位置**：迁移的目的是"让架构能跑"，不是"让架构能发"。


两者混淆的后果是分发之后才发现许可问题，而那时撤回成本极高。





## 四、已知的其它代价





1. **本模块没有 `module-info.java`**。`game-platform/` 其它模块都有，这里暂时没有：


   外部的 20 多个构件里有相当一部分没有 `Automatic-Module-Name`，模块名由**jar 文件名去掉版本**


   推导（改版本号不会改名字，会改名字的是换 artifact 名），而且这些构件之间还有 split package 的风险。


   等 §2.1–§2.4 换完再补，否则是在给临时依赖写永久契约。


2. **同一进程里两套传输实现，而且版本不同**。2026-10-28 T00 实测：`mixedserver-main` 直连


   `netty-all 4.1.39.Final`，`game-platform/engine` 带的是 `netty-* 4.1.139.Final`；运行期 classpath 上


   两者并存，重复类 **1805 个**，另有 **859 个**类只有 `netty-all 4.1.39` 提供


   （含 `io.netty.util.Recycler` 的内部类，混用会抛 `NoSuchFieldError`）。


   换引擎时这是首要风险点，必须先对齐 netty 版本再动代码。


3. **构建前置**：`pjc5-misc` 由 `server/pom.xml` 聚合构建，所以本模块构建前


   本地仓库里必须有它（`mvn -o` 不会去下载）。这是「game-platform 依赖 server」的实质耦合，


   也是 §2.2 要优先替换的原因之一。





## 五、本轮基线（2026-10-28 T00）





完整记录见 `archive/plans/done/baseline-2026-10-28-T00.md`，原始证据在


`platform-results/2026-10-28_T00-baseline/`。这里只放与本模块直接相关的结论。





### 5.1 构建与用例





| 命令（工作目录 `game-platform`） | 退出码 | 结果 |


|---|---|---|


| `mvn -B -o -pl mainserver test` | 0 | 编译 281 个主源文件；**32 个用例**（2 个跳过：两个需要外部依赖的集成用例） |


| `mvn -B -o install` | 1 | 第一次失败：`actor-virtual` 8 个 `NoClassDefFound`。原因是外部进程在构建期间删掉了 `game-platform/*/target`（非代码缺陷，同命令重跑即全绿） |


| `mvn -B -o install`（重跑） | 0 | 当时 1073 个用例、0 失败、3 跳过 |


| `mvn -B -o install`（2026-10-29 最新） | 0 | **1101 个用例、0 失败、5 跳过**；其中 mainserver 32 个（2 跳过）。日志 `103-aggregate-install.log` |





**登录 / 断线 / 重连 / 注销保存 / 关服排空**：已经用**手工探针**在真实 DB + Redis 上跑通


（`dev/XtLoginProbe`、`dev/XtLifecycleProbe`，见 `archive/module-docs/mainserver/integration-environment.md` §6.6–§6.8），


但它们不是用例（需要外部依赖，进 `src/test` 会让无服务环境整批失败）。


**并发保存**仍无证据。


逐项行为与断言见 `archive/module-docs/mainserver/migration-behaviour.md`，启动链路见 `archive/module-docs/mainserver/runtime-closure.md`，


生命周期与锁见 `mainserver/docs/lifecycle-and-concurrency.md`，引擎能力归属见 `archive/module-docs/mainserver/engine-capability-map.md`。





注意口径：上表的结论对应 `platform-results/2026-10-28_T00-baseline/07-snapshot-manifest.tsv` 那份快照。


之后另一个写入者开始改 `engine` / `engine-api`（`event` 包 `Ku*` → `Event*` 重命名），


当前工作树未验证 —— 重跑前先确认没有别的 Maven 在跑。





### 5.2 实际依赖与 pom 的偏差





| 项 | pom / 文档写的 | 实际解析 | 影响 |


|---|---|---|---|


| `dbconnector` | 1.4.9 | **1.2.25**（`kumisc` 的版本范围 `[1.2.0,1.3.0)` 抢走） | 改 pom 里的数字不起作用 |


| Netty | 两套实现 | `netty-all 4.1.39` + `netty-* 4.1.139` 并存，重复类 1805 | T05 的首要风险 |


| `dom4j` | 未提及 | 1.6.1 与 2.1.4 并存，重复类 180 | 以哪一份为准未验证 |


| `protobuf_wrapper` | 「同一个类由两个 jar 提供」 | 当前**无**重复类 | 表述已改为「选错版本的风险」 |


| `kumonitor-regular` | 未提及 | 1.0.6-**SNAPSHOT** | 换机器或清缓存后可能解析不到 |


| 自有模块 | pom 依赖 `engine-api` + `engine` | **0 处 import** | 两个自有依赖目前只是「为替换留的位」 |








