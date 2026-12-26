# 应用 / 引擎能力归属表（T03，只设计）

> **2026-11-17 更新：旧引擎已退出，本文的归属结论已落地。**
> 表中「外部引擎」那一列对应的实现与依赖都已删除；当前只有自有引擎 + `compat/` 的端口实现。
> 逐项进度见 `own-engine-deployment.md` §6.4。本文保留为当时的能力盘点依据。

日期：2026-10-28
任务：`game-platform/docs/plans/todo/platform-refactor-plan.md` §T03
核对基线：T00 快照（`platform-results/2026-10-28_T00-baseline/07-snapshot-manifest.tsv`）+
2026-10-28 11:00–11:40 的 `engine-api` / `engine` 源码（期间另一写入者正在做 `Ku*` → `Event*`
重命名，本表只用与重命名无关的成员，结论不受影响）。

**本表只批准设计，不批准任何新增接口。** 第四节列出的候选新增在满足「有真实调用者 +
边界测试设计」之前一律不落地。

## 一、结论摘要

mainserver 实际用到外部引擎 `ServerEngine` 的 **24 个成员**（31 个文件，T00 实测）。按归属分六类：

| 分类 | 成员数 | 处置 |
|---|---|---|
| 可直接复用（engine-api / engine 已有等价能力） | 10 | 改调用点，不改引擎 |
| 可复用但**口径必须重新定义** | 4 | 改名/改语义后再复用，禁止照搬 |
| 属于**应用侧**（不该进 engine） | 7 | mainserver 自己实现或持有 |
| **不支持**（引擎不提供，也不该提供） | 1 | 应用侧替代方案，或随对应模块一起替换 |
| 迁移后**消失** | 1 | 组合根持有实例，不再有全局静态门面 |
| 暂不新增（待有读取方） | 1 | 观察，不设计接口 |

三条最容易踩的结论，先写在这里：

1. **`getConfigValueByKey` 的 15 处调用读的全是应用键**（`Resource_*` 数据库、`RMIHost/RMIPort`、
   `TimeMillisOffsetGMT`、`OfflineUserCache*`、`EnableAntiAddiction`、`UserJobClientWorkerChoiceStrategy`）。
   引擎侧已有类型化 getter（`EngineConfig`），**不恢复字符串查键**。
2. **`sendAdminResponse` 不需要新 API**：engine-api 已有 `AdminResponse`
   （`setResultCode` / `setResultDescription`）+ `ServerContext.sendResponse(Response, SessionIdentifier...)`，
   组合即可。判据是「方法不同名」不构成新增理由。
3. **外部的两个统计是坏的**：`getNewSessionCount()` 在 `DefaultServerEngine` 里**直接 `return 0`**；
   `getCloseSessionCount()` 返回的是 `sessionCloseTaskBuffer.size() + delayCloseSessionQueue.size()`，
   即**待关闭积压**，不是「累计关闭数」。直接照搬会把两个假指标带进新引擎。

## 二、能力表（24 个成员）

图例：**复用** = 现有能力等价；**改名** = 能力在但口径/名字要改；**应用侧** = 不该进引擎；
**不支持** = 引擎不提供；**消失** = 迁移后不再需要；**观察** = 暂不设计。

| # | 成员（调用处） | 真实需求 | 现有可复用能力 | 目标归属 | 并发 / 失败语义 | 验证方法 | 结论 |
|---|---|---|---|---|---|---|---|
| 1 | `sendXtPBResponse`(4) | 给会话回扩展 PB 响应 | `ServerContext.sendCmdPbResponse(cmd, Message, Collection<? extends SessionIdentifier>)`；`Extension.sendCmdPbResponse` | engine-api | 只入队不阻塞；接收者为空不报错 | engine-demo 已有固定向量；mainserver 侧要等 T06 协议迁移后才有真实调用 | **复用**（需把 `com.legacy.protocol.Message` 换成 `com.zyd.game.protobuf.support.Message`） |
| 2 | `sendAdminResponse`(4) | 管理命令回包 | `new AdminResponse().setResultCode(..).setResultDescription(..)` + `sendResponse(..)` | engine-api | 会话已关闭时丢弃、不抛；发送异常由引擎记日志 | 单测断言 `AdminResponse` 字段；集成走 admin 通道回包 | **复用（组合）**，不新增 API |
| 3 | `getSession`(1) | 按标识取会话 | `GameServerEngine.getSession` / `TransportManager.getSession` | engine | 不存在返回 `null`（启动前、已关闭、竞态都算「不存在」） | 边界用例：启动前 / 关闭后 / 关闭中 | **复用** |
| 4 | `closeSessionAsyn`(8) | 延迟关闭会话 | `TransportManager.closeSessionAsyn(identifier, reason, delayMS)` | engine | 只入队；重复关闭幂等；`delayMS` 需与外部实现对齐 | 用例：重复关闭、关闭中再关闭、`delayMS=0` | **复用**（先对齐 `delayMS` 语义） |
| 5 | `browFakeSession`(2) | 给 userjob 客户端造「假会话」承载身份 | 引擎无 | 应用侧 | 外部返回 `FakeSessionImpl`，不参与真实传输 | 若保留 userjob，mainserver 内自建假标识并断言不触达传输 | **不支持**（引擎不提供；应用侧替代或随 userjob 一起替换） |
| 6 | `getRegisteredSessionCount`(3) | 当前在线会话数 | `TransportManager.getRegisteredSessionCount()`（= `registeredSessionMap.size()`） | engine | 瞬时值；多传输引擎时需明确「全部引擎之和」 | 用例：连接前后计数变化 | **复用** |
| 7 | `getCloseSessionCount`(3) | 想表达「关闭了多少会话」 | 外部实现 = **待关闭积压**（`sessionCloseTaskBuffer` + `delayCloseSessionQueue`） | engine（改名） | 若引擎提供必须叫 `getPendingCloseCount()`；累计关闭数要另加计数器 | 用例：制造延迟关闭 → 积压 > 0；累计值单独断言 | **改名**（现名会把「积压」读成「累计」） |
| 8 | `getNewSessionCount`(3) | 想表达「新建了多少连接」 | 外部 = **硬编码 0**（`DefaultServerEngine` 里 `return 0`） | engine（新增计数器）或删掉该统计 | 累计值在「连接被接受」时 +1；被拒连接不计；不可用时要报「不可用」而不是 0 | 用例：连 N 次 → 计数 = N；超限被拒 → 不增 | **改名/重定义**（现在是假数据） |
| 9 | `getTransportUsedDirectMemory`(3) | 「传输占用的直接内存」 | `PlatformDependent.usedDirectMemory()` = **JVM 级**瞬时值 | engine（改名 `getJvmDirectMemoryUsed`） | 采样值；取不到时返回 -1（不返回 0） | 用例：非负、且不超过 `maxDirectMemory` | **改名**（不是「本引擎传输占用」） |
| 10 | `getTransportMaxDirectMemory`(3) | 直接内存上限 | `PlatformDependent.maxDirectMemory()` | 同上 | 同上 | 同上 | **改名** |
| 11 | `getMonitorFacade`(11) | 计数/直方图上报 | engine **无**；`utils` 的 `IMonitorFacade` 属外部类型 | 应用侧 | 指标后端不可用时不得影响业务（异步 + 丢弃计数） | 应用侧适配器单测（假后端）+ 关停用例 | **应用侧** |
| 12 | `getKuMonitorFacade`(4) | kumonitor 专用上报 | 无 | 应用侧 | 同上 | 同上 | **应用侧** |
| 13 | `getOperatorMonitor`(3) | 运维监控注入 | 无 | 应用侧 | 同上 | 同上 | **应用侧** |
| 14 | `getMultiWorkersMonitorPoints`(1) | 请求线程池监控点 | engine 有 `ThreadUsageTracker`（只写：`addThreadUseRecord`） | 待定 | 需要「读」能力才有扩展理由 | 若要加：先有真实读取方 + 用例 | **观察**（暂不新增） |
| 15 | `getHistogramMonitorConfig`(1) / `exchangeHistogramKey`(1) | 直方图桶配置与键映射 | 无 | 应用侧 | — | — | **应用侧** |
| 16 | `getConfigValueByKey`(15) | 读应用配置 | 引擎无通用查键（也不该有）；`EngineConfig` 是类型化入口 | **应用侧** | 缺键 → **启动期失败并指名键**，不静默给默认值 | 用例：删键启动 → 报错信息含键名 | **应用侧**（见 §3.1） |
| 17 | `getOtherConfigPath`(2) | 其他配置目录（lua / 业务配置） | `EngineConfig.getWorkspaceConfigPath()` 有；`OtherConfigPath` 无 | 应用侧配置项 | 目录缺失 → 启动期失败 | 用例：目录缺失报错 | **应用侧** |
| 18 | `getHost`(3) / `getTCPServerPort`(3) | 对外声明自身地址 | `EngineConfig.getHost()` / `getTCPSeverPort()` | **应用侧**（2026-10-30 改）：`zone/LocalEndpoint` 读 `AppConfig` 的 `Host` / `TCPSeverPort` | **注意**：TCP 实际绑定 0.0.0.0（T02 实测），`Host` 只是「对外声明的地址」；它还要与库里的 `HostPort4MainServer` **逐字比较**决定区服归属，所以取值必须与外部侧一致（不能换成引擎绑定端口） | 用例：`create zone` 出现（A 步实测 zone 18/19 被认成本机） |
| 19 | `getThreadTrack`(1) | 给 userjob 客户端一个线程计数 sink | `ThreadUsageTracker.addThreadUseRecord(name, n)` | engine | 只写不读；重复登记会累加 | 用例：同名登记两次不重复计数 | **复用** |
| 20 | 外部引擎的静态门面设置(2) | 让静态门面指向实例 | 无（engine 刻意不做全局单例） | **组合根** | 由 mainserver 组合根持有 `GameServerEngine` 并注入 `ServerContext` | 编译期断言：mainserver 不再出现 `ServerEngine.instance` | **消失** |
| 21 | `shutdown`(1) | 受控关服 | `GameServerEngine.shutdown()` + `awaitServerShutdown(timeout, unit)` | engine | 非阻塞 + 可等待；超时必须可见 | 用例：关服后端口释放、重复 shutdown 幂等 | **复用** |
| 22 | `addTask2RequestWorker`(2) | 投任务到会话串行执行器 | `ServerContext.sessionRequestExecutor()` | engine-api | 只入队不阻塞；`canDrop` 语义要写清 | 用例：同会话串行、跨会话并行 | **复用** |

> 表里是 22 行，因为 `getHost`/`getTCPServerPort` 合并一行、`getHistogramMonitorConfig`/`exchangeHistogramKey`
> 合并一行；成员总数仍是 24。

## 三、争议项逐条说明

### 3.1 `getConfigValueByKey`：全部是应用键（证据）

15 个键（`Select-String` 实测；**代码里是 16 处调用** —— `MyRequestExecutor` 对
`UserJobClientWorkerChoiceStrategy` 读了两遍，另有 8 处 `getConfigIntValueByKey` 读同一张表，
2026-10-30 逐行核对时更正）：

| 键 | 调用点 | 性质 |
|---|---|---|
| `Resource_AppScopes` / `Resource_Driver` / `Resource_URL` / `Resource_User` / `Resource_Password` / `Resource_CipherPwd` | 当时为 `MyResourceRoot.java:10-15`；2026-12-14 改名为 `ResourceRoot` | 数据库连接 |
| `TimeMillisOffsetGMT` | `config/MSWorkspaceConfigInitial.java:16` | 时区 |
| `RMIHost` / `RMIPort` | `rmi/RMIProvider.java:52-53` | 跨进程 |
| `UserJobClientWorkerChoiceStrategy` | `user/MyRequestExecutor.java:84-85` | 用户任务 |
| `OfflineUserCacheExpiredTimeMS` / `OfflineUserCacheSize` | `user/UserManager.java:36-37` | 应用缓存 |
| `EnableBackdoor` | `user/UserConst.java:83`（`ENABLE_BACK_DOOR`） | 测试后门开关 |
| `ReloadKey` | `reload/ReloadManager.java:26` | 热更标识 —— **2026-11-18 随 `reload` 包整体删除**（见 `docs/plans/done/dependency-exit.md` 第 6 节） |
| `EnableAntiAddiction` | `user/UserService.java:86`（**整段已注释**，`initEnableAntiAddiction()` 恒 `false`） | 业务开关 |

**没有任何一个是引擎键**。所以：mainserver 建自己的配置读取；引擎配置继续用 `EngineConfig` 的具名 getter。
把 `getConfigValueByKey` 加进 engine-api 只会让「配置键拼错」重新变成运行期才发现的错误。

**落地结果（2026-10-30，A0 已完成）**：新增 `config/AppConfig`（键值读取，不依赖任何引擎），
16 处调用点 + 8 处 `getConfigIntValueByKey` 全部改走它。**没有按本节原来建议的「类型化配置 +
缺键启动期失败」一步到位**，理由有两条：

1. A0 的判据是**行为等价**，不是改进。`UserJobClient*` 那几个键在代码里本来就有默认值
   （`48` / `2000` / `rotation` …），改成「缺键即启动失败」会改变现有部署的行为；
   而 `OfflineUserCache*` / `Resource_*` 本来就是缺键即 NPE / `NumberFormatException`，
   两种口径混在一张表里，先统一成「与外部侧一致的键值读取」才能做逐键等价验证。
2. 类型化外观（`MainServerConfig`）仍然值得做，但它应当在**换完引擎之后**加在 `AppConfig` 之上 ——
   现在加，等于给一套马上要被替换的调用点再包一层。

证据：`config/AppConfigTest`（6 条语义守卫）、`config/AppConfigEquivalenceTest`
（用外部侧 `MSConfig` 逐键比对生产配置）、端到端 `XtLifecycleProbe` / `XtConcurrencyProbe`
（`platform-results/2026-10-30_app-config/`）。

### 3.2 `sendAdminResponse`：组合，不新增

```java
// 目标写法（engine-api 现有能力）
serverContext.sendResponse(new AdminResponse()
        .setResultCode(AdminResultCode.UNSUPPORTED)
        .setResultDescription("InitRobot 未实现：…"), sessionIdentifier);
```

不需要 `sendAdminResponse(code, desc, session)` 这样的新方法：它只是上面两行的别名，
而别名一旦发布就要长期兼容。

### 3.3 会话统计：三个数字里两个是坏的

| 指标 | 外部实现 | 读法 | 处置 |
|---|---|---|---|
| 在线会话数 | `registeredSessionMap.size()` | 当前值，可用 | 复用 |
| 关闭会话数 | `sessionCloseTaskBuffer.size() + delayCloseSessionQueue.size()` | **当前积压**，不是累计 | 改名 `getPendingCloseCount()` |
| 新建连接数 | `return 0` | **假数据**（永远是 0） | 要么在「连接被接受」处加计数器，要么删掉这项统计 |

判据来自 `DefaultServerEngine.java` 与 `SessionManager.java` 的源码（外部构件的 sources jar，
2026-10-28 核对）。**这也是 T02 那条「以真实请求确认就绪」的延伸：端口能连上不代表指标是真的。**

### 3.4 直接内存：JVM 级，不是「本引擎」

`AbstractTransportEngine.usedDirectMemory()` = `io.netty.util.internal.PlatformDependent.usedDirectMemory()`，
是整个进程的 Netty 直接内存池；`maxDirectMemory()` 同理。外部的方法名 `getTransport*` 会让人以为是
「这个传输引擎自己的占用」。迁移时改名为 `getJvmDirectMemoryUsed/Max`，并明确：
① 采样值不是精确值；② 取不到时返回 -1（不是 0）。

### 3.5 监控 facade / 直方图：不把外部类型泄漏进 engine-api

engine 目前**没有**监控 facade（只有 `ThreadUsageTracker` 与 `StatusFileWriter`）。
`IMonitorFacade` / `HistogramMonitorKey` / `KuMonitorFacade` 都是 `utils` / `kumonitor` 的类型。
一旦写进 engine-api，engine-api 就永久依赖这两个「没有声明许可证」的构件 —— 与 T00 的授权结论冲突。

处置：mainserver 自己持有指标后端，并在应用侧包一层适配器（`MyRequestExecutor` 里已经有这种适配器的雏形：
它把 `ServerEngine.instance.getMonitorFacade()` 包成 userjob 需要的 `IMonitorFacade`）。
引擎只提供**事实**（计数、队列长度、线程登记），不提供 facade。

### 3.6 `browFakeSession`：引擎不该提供

它的用途是给 userjob 客户端造一个不参与真实传输的会话对象，用来承载身份。
这种「假会话」如果进 engine-api，等于把「非真实会话」变成契约的一部分 ——
任何消费方都可能拿它去发消息，而引擎无法拒绝。
处置：若 userjob 链路保留，mainserver 内自建假标识；若 userjob 被替换（T06），此需求一起消失。

### 3.7 启停与扩展装配：组合根持有实例

engine-api 已有 `ServerObserver`（`beforeServerStart` / `onServerInit` / `onServerDestroy` /
`afterServerStop` 四个钩子）与 `Extension` / `ExtensionObserver`，且 `GameServerEngine` 提供
`addServerObserver` 与 `LifecycleStage` 的确定性顺序。mainserver 的组合根应当：
① 创建 `GameServerEngine`；② 注册观察者；③ 把 `ServerContext` 注入扩展；④ 关服时调 `shutdown()`。

**不新增**「可随时替换委托的全局单例」。外部的 `ServerEngine.instance.setServerEngine(inner)`
正是这种反例：任何代码都能在运行期把门面换掉，而调用方看不出自己拿到的是谁。

### 3.8 DB / Redis / RMI / 区服配置：应用层

`Resource_*`（DB）、`redis` 相关、`RMIHost/RMIPort`、`ZoneDAO` 都属于应用组合根。
引擎不需要知道数据库地址，也不该提供 `getDbGroup` 之类的入口 —— 那会把「换数据库」变成「换引擎」。

### 3.9 监控门面：外部栈缺席时**降级**，不是等价替换（2026-10-30 实测）

A 步（自有引擎起基础设施）实测出两处**必须**外部监控栈才能构造的代码 ——
它们不在 §3.5 讨论的「facade 要不要进 engine-api」范围内，而是「初始化就要用到它」：

| 调用点 | 外部侧要求 | 缺席时的现象 | 处置（R00 收尾后） |
|---|---|---|---|
| `RMIProvider.initial()` 的 `new CompositeStatInvokeBehavior()` | `MonitorSingletonHolder` 已注入（`KuMonitorFacade` + histogram key exchanger 非空），否则 `IllegalArgumentException` | 原先是字段初始化 → `ExceptionInInitializerError`，整个 `RMIProvider` 起不来（基础设施第 9 段） | 先问 `MonitorStack.isAssembled()`；未装配 → `null` + 一条 WARN，RMI 注册走「空监控列表」；已装配 → 照常构造，失败就抛 |
| `RedisProvider.initial()` 的 Redis 命令指标 | 需要 `IOperatorMonitor`（外部引擎里就是 `MonitorManager.monitorCounter`） | 原先是问 `ServerEngine.instance.getOperatorMonitor()` → 自有引擎下 NPE（基础设施第 3 段） | 同样先问 `MonitorStack`，再从 `MonitorSingletonHolder` 取同一个对象；未装配 → 不注册 + 一条 WARN |

**判据从「异常」改成「状态」（2026-10-30 R00）**：两处原先是 `catch (Throwable)` ——
它把「外部栈没装配」和「装配了但构造/取值出错」混成一件事。后者的表现是
**服务照常起来、指标悄悄没有**，从外部完全看不出来。现在统一走
`monitor/MonitorStack`：读 `MonitorSingletonHolder` 的当前状态，
三件（facade / histogram key exchanger / operatorMonitor）同时非空才算装配 ——
这正是 `StatInvokeBehaviorAdapterToKuMonitor` 构造函数的硬前置，不是猜出来的阈值。
未装配才降级；已装配时任何失败都向上抛，让启动失败并指名是哪个指标。

**为什么是从 `MonitorSingletonHolder` 取 `IOperatorMonitor` 而不是继续问引擎门面**：
两者是同一个对象（`MonitorManager` 构造时把 `this::getOperatorMonitor` 交给注入上下文），
但门面在自有引擎下没有 `inner`，问它就是 NPE —— 换一条等价取值路径，行为不变、失败面变小。

守卫：`MonitorStackTest`（真值表 8 种组合 + 真实 holder 的一致性不变量）。
敏感性（1:1）：把判定改成 `return true` → 2 条红。

**为什么是降级而不是实现一个空 `IOperatorMonitor`**：那个接口继承 5 个父接口、
光 `increaseCounter` 就有 16 个重载（`javap` 数过），还有 `structuredMonitor` /
`histogramMonitor` / `gaugeMonitor` 三个返回对象要一并空实现。而这两处指标在换引擎后
本来就要整体消失（T06 移除外部监控栈），**为即将删除的能力写 40 行空实现不划算**。
判据：降级必须**可见**（一条 WARN 说明「什么受影响、什么不受影响」），且**不影响业务**
（RMI 注册/调用、Redis 读写都不变）。

**还缺的一块（留给 T06）**：`ServerEngine.instance.getThreadTrack()` / `getMonitorFacade()` /
`exchangeHistogramKey()` 仍在 `MyRequestExecutor`（业务路径，B/C 步会碰到）与
`ServerEngineMonitorFacade`（已按「吞异常 + 一次 WARN」处理）里被调用。
换引擎到 D 步时这些要一起换成应用侧实现（或同样降级），**不要**指望引擎提供外部类型的 facade（§3.5）。

## 四、候选新增（本轮结论：0 项）

本轮核对后**没有**必须新增的 engine-api 成员。若后续确需新增，必须同时给出：

1. **真实调用者**（文件:行，且不是「将来可能有用」）；
2. **边界测试设计**（启动前 / 关闭后 / 竞态 / 参数非法各自期望什么）；
3. **否决条件**（什么情况下不新增，改用应用侧组合）。

示例（暂不采纳，仅示范格式）：若将来要做「累计新建连接数」，调用者是
`monitor/RuntimeStatReporterJob`，边界测试 = 连 N 次计数为 N、超限被拒不增、关服后不增，
否决条件 = 如果监控后端最终改成「只上报当前值」，则不加计数器。

## 五、临时适配层的边界与删除条件

T05 过渡期允许在 **mainserver 内部**放一层适配器（把 `ServerContext` 适配成现在调用的
`ServerEngine.instance.*` 形状），但必须满足：

- 位置：只在 `com.zyd.game.gameserver` 内，不进 engine-api、不进 engine；
- 命名与注释：类名带 `Transitional`，javadoc 写明「T05 完成后删除」；
- 删除条件：T05 验收通过（mainserver 不再有 `ServerEngine.instance` 引用）+ 全仓 `grep` 无残留；
- 禁止：把它做成新的全局单例（那等于换个名字复活旧门面）。

### 5.1 已落地：生命周期桥（T05 第一刀，2026-10-29）

**问题**：`MyServerObserver` 继承的是<b>外部引擎</b>的 `ServerObserver`，而 9 段基础设施顺序是
**本工程的知识**。原来顺序写在观察者里，换引擎时只能整段重写 —— 而顺序错了不会编译失败，
只会表现为「某一步拿到 null 然后 NPE」。

**做法**（三个类，责任分明）：

| 类 | 职责 | 依赖 |
|---|---|---|
| `InfrastructureBootstrap` | 只放顺序：init（资源库 → 配置链 → 事件监控 → 区服）、destroy（排空 → 严格逆序） | **与引擎无关** |
| `MyServerObserver` | 外部引擎的适配器：`protected onServerInit/onServerDestroy` → bootstrap | 外部 `ServerObserver` |
| `EngineServerObserver` | 自有引擎的适配器：`public onServerInit/onServerDestroy` → bootstrap | `engine-api` 的 `ServerObserver` |

两个适配器都只有「钩子 → bootstrap」两行，顺序只写一处。`EngineServerObserver` **现在没有调用方**
（自有引擎还没接管传输），由用例保证它与外部那条映射一致。

**为什么只实现链内那对钩子**：自有引擎的链内那对排在 `LifecycleStage.OBSERVER`（配置已加载、
扩展与传输尚未启动），正好满足「基础设施要先于扩展」；链外的 `beforeServerStart` 在配置加载**之前**，
拿不到端口等配置值，基础设施不能放那里。

**回归**（重构前后行为必须一致）：模块用例 **44 / 2 跳过**；`XtLifecycleProbe` 2/2；
`XtConcurrencyProbe --drain-live` 全绿（含排空）；`XtStartupFailureProbe --mode=rmi` 仍正确回滚。

**敏感性验证（1:1）**：把 `EngineServerObserver.onServerInit` 改成调 `destroy` →
`EngineLifecycleBridgeTest` 2/4 红（`expected:<[init, destroy]> but was:<[destroy, destroy]>`）；
还原 + 重新编译后全绿。

**下一步**（这一刀之后的自然顺序）：
1. 让自有引擎在测试样例里接管传输（`GameServerEngine` + `engine.yaml`），`EngineServerObserver` 接上；
2. 然后才谈 24 个 `ServerEngine` 成员逐项换 —— 顺序不能反：传输没换之前，
   `ServerContext` / `TransportManager` 没有运行实例，改了也调不到。

## 六、待确认（需要用户拍板，本表不预设）

| 项 | 选项 | 影响 |
|---|---|---|
| 指标后端 | 保留 kumonitor / 换 Prometheus 客户端 / 只保留日志 | 决定 §3.5 适配器怎么写；也决定授权面（kumonitor 无许可证声明） |
| 「累计新建连接」是否需要 | 需要 → 引擎加计数器；不需要 → 删掉该统计项 | 决定 §3.3 的处置 |
| `browFakeSession` 的替代 | 自建假标识 / 随 userjob 一起替换 | 决定 T06 用户任务链的范围 |
