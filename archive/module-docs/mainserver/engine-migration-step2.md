# 自有引擎接管传输（T05 第②步）：扩展 / 协议层的缺口清单

> **2026-11-17 更新：本文描述的迁移已完成，旧引擎依赖已全部删除。**
> 外部引擎构件不再出现在依赖树里；`compat/` 只剩自有实现与「未安装」哨兵；
> `CopyAndClearList` 已由自有 `util/CopyAndClearList` 取代。本文保留为当时的缺口分析与实测记录。
>
> **2026-11-24 补记**：下文中出现的 `MessageSerializable` 与 `util` 包里的多数工具类
> （`TimeHelper` / `OptionalWrapper` / `WeightedRandomBox` 等）已在零引用清理中删除。
> 它们只属于这份历史清单，当前源码里没有这些类型 —— 按名字搜不到是正常的。

> 这份清单补的是 `archive/module-docs/mainserver/engine-capability-map.md` **没覆盖的一层**：那份只核了
> `ServerEngine` 的 24 个成员，而真正要改的是**扩展与协议层**（谁处理请求、谁发响应、谁把任务串起来）。
> 结论：**大部分是 1:1 换名，真正的缺口只有 2 个**（`SessionRequestExecutor` 的语义、`CopyAndClearList`）。

## 一、现状（实测：grep 全模块 266 个源文件）

| 项 | 数量 |
|---|---|
| 外部引擎包的 `import` 行数 | **118** |
| 其中不同的外部类型 | **22** |
| `@ListenXtRequest` 处理函数 | **4**（都在 `UserExtension`：`0_0` 登录 / `0_1` 登录 / `0_2` 身份认证 / `0_3` 用户行为） |
| 用外部 `com.legacy.protocol.message.Message` 的文件 | **5**（`ResultConst`、`UserExtension`、`UserHandler`、`MessageSerializable`、`MessageUtil`） |

## 二、映射表（外部 → 自有）

| 外部类型 | 使用点 | 自有等价物 | 结论 |
|---|---|---|---|
| `ServerEngine` | 32 | `api.ServerContext`（+ `engine` 的 `GameServerEngine` 持有实例） | 已由能力归属表逐项核过（10 直接复用 / 4 改口径 / 7 应用侧 / 1 不支持 / 1 消失） |
| `api.transport.Session` | 19 | `api.session.Session` | **换名** |
| `api.transport.SessionIdentifier` | 8 | `api.session.SessionIdentifier` | **换名** |
| `event.AdminRequestEvent` | 17 | `api.session.AdminRequestEvent` | **换名** |
| `api.handler.AdminResultCode` | 16 | `engine` 的 `handler.admin.AdminResultCode`（在运行时模块，不在 api） | **换名**（本模块已依赖 `engine`） |
| `util.CopyAndClearList` | 4 | **无** | **缺口 ②**，见 §3.2 |
| 外部引擎实例 | 3 | `engine` 的 `GameServerEngine` | 组合根持有实例（能力表 §3.7） |
| `extension.Extension` | 2 | `api.extension.Extension` | **换名** + `init/destroy` 已是抽象方法 |
| `extension.ExtensionObserver` | 1 | `api.extension.ExtensionObserver` | **换名** |
| `event.SessionCloseEvent` / `SessionIdleEvent` / `api.event.SessionCommonEvent` | 2 / 1 / 1 | `api.session.*` 同名 | **换名** |
| `event.MSEventBusProvider.MSEventBusIdentifiers` | 2 | `api.event.EventBus` | **换名** |
| `api.transport.message.MsgSeqGenerator` | 1 | `api.session.MsgSeqGenerator` | **换名** |
| `MSLogger` | 1（`UserHandler`） | `api.log.EngineLogger` | **换名** |
| `api.handler.xt.listen.ListenXtRequest` | 1（4 处用） | `api.extension.request.pb.ListenCmdPbRequest` | **换名**，见 §四 |
| `threadpool.AbstractRequestExecutor` | 1（`MyRequestExecutor`） | `api.SessionRequestExecutor` | **缺口 ①**：不是缺方法，是**两套串行化机制**，见 §3.1 |
| `api.monitor.IMonitorFacade` / `config.HistogramMonitorConfig` | 2 / 1 | 应用侧（能力表 §3.5） | 不迁 |
| `config.MSConfig` / `api.config.MSSystemPropertyKeys` | 1 / 1（**仅测试样例**） | 测试样例自己写死路径即可 | 不进产品代码 |
| `ServerObserver` | 2 | `api.observer.ServerObserver` | **已完成**（`InfrastructureBootstrap` + 两个适配器，见能力表 §5.1） |

## 三、两个真缺口

### 3.1 真正的冲突不是「方法少」，而是**两套串行化机制**

先看 `MyRequestExecutor` 到底做了什么（实测代码）：

| 覆写 | 实际行为 |
|---|---|
| `addTask(int, …)` | **直接抛 `UnsupportedOperationException`** —— 没人用 |
| `addTask(Object, …)` | **直接抛 `UnsupportedOperationException`** —— 没人用 |
| `addTask(Session, …)` | 转发给 **userjob 客户端**（`postJob(... createJob(taskType, runnable, canDrop))`），失败只打 warn |
| `addSessionCommonEventTask(...)` | `SessionCloseEvent` → `closeJobSession(...)`；其它 → 走上面的 `addTask(Session, …)` |
| `_executeOnce()` / `_rollbackOnce()` | 拉起/销毁 userjob 那一套（`userJobManagementService` 等） |

也就是说：**`MyRequestExecutor` 不是「引擎的请求执行器」，它是「引擎请求 → userjob 串行化」的转接层**。
而自有引擎的 `SessionRequestLane` 是**另一套**串行化（按 `sessionIdKey` 的 actor 车道，分
`submit` / `submitDroppable` 两条）。

所以换引擎时真正要回答的问题是：

> **串行化由谁负责 —— 保留 userjob（把自有引擎的 lane 当纯投递），还是把业务挪到 lane（退出 userjob）？**

这正是仓库文档里反复强调的那条：「同一个用户的状态不能被两条线程同时改，而两边都以为自己是串行的」。
两套并存 = 一个用户可能同时在 userjob 队列和 actor lane 里被处理。

| 方案 | 做法 | 代价 |
|---|---|---|
| **A 保留 userjob**（推荐先做） | 自有引擎收到请求后仍投递给 userjob；`SessionRequestLane` 只用于「必须在本进程内串行」的少量场景 | 没退出 T06 的 userjob 依赖；但改动最小、可回归 |
| B 迁到 lane | 把 userjob 的 `postJob` 语义（`canDrop` / `taskType` / 会话关闭时 `closeJobSession`）在 lane 上重建 | 要重新实现「满队列丢弃」「关服前最后一个 job」等语义；`UserWorkerService`/`RMI` 那套一起退 |

**判据**：`canDrop=true` 的调用点有多少、丢了会不会影响业务正确性；`closeJobSession` 的
「关服前把最后一个 job 跑完」有没有替代。这两条没答之前，不要动第 5 步。

### 3.2 `CopyAndClearList` 无等价

用在 `ShardingDbTableWriter`（4 处），实际用到的 API 只有 4 个：
构造 `(initCapacity, shrinkSize)`、`add` / `addAll`、`getCopyListAndClear()`（写入线程搬空缓冲）。

**但它不能「顺手重写」**，三个约束叠在一起：
1. 仓库约定**模块内禁止 `synchronized`** —— 要用显式锁或并发结构；
2. 它跑在**日志写入热路径**上（每个参数一次 `add`），锁竞争会直接拖慢打点；
3. `getCopyListAndClear()` 的语义是「拷贝 + 清空必须原子」，否则**丢元素** ——
   这个类历史上就出过 `expected:<80000> but was:<79450>` 的丢元素问题。

所以它需要**自己的一个切片**：先写一个带压测的用例（N 线程 `add` + 一个线程 `getCopyListAndClear`，
断言「搬出去的元素 + 缓冲里剩下的 = 写入总数」，一条不少），再替换。
**不要在别的改动里顺手换掉它** —— 那条历史上的丢元素 bug 就是这么来的。

## 四、好消息：请求分发是 1:1 的

自有引擎的 `ListenCmdPbRequest` 支持的签名与 mainserver 现在用的**完全一致**：

```java
// 外部：handleLoginTest(String cmd, Message requestMsg, Session session)
// 自有：方法参数 (String cmd, Message msg, Session 或 SessionIdentifier)
```

而且语义也接得上：方法最后一个参数写 `Session` = 不要求已登录（登录命令必须这样），
写 `SessionIdentifier` = 要求已登录；登录成功要显式调
`ServerContext.completeLogin(sessionIdentifier)` 把会话置为已验证 —— 这正对应外部引擎的
`session.setValidated()`。

另外自有侧已有 `protobuf-support` 的 `ProtobufMappingPool`，对应外部的 `proto_mapping` 加载
（与 `archive/module-docs/mainserver/proto-codegen.md` 是同一件事的两面）。

 ### 4.1 `Message` 的读方法同名，**handler 方法体不用改**（2026-10-30 实测）

这是决定工作量的关键一条。现在 4 个 handler 的方法体里只做这些事：

```java
String account = requestMsg.getString("account");
int zoneId = requestMsg.getInt("zoneId");
boolean reconnect = requestMsg.hasValue("clientVersion") ? ... : ...;
```

而 `com.zyd.game.protobuf.support.Message`（自有侧）提供的方法**同名同义**：

```
boolean hasValue(String) / getBool(String) / getInt(String) / getLong(String) / getString(String)
putBool / putInt / putLong / putString ...
```

所以改的是**三处、不是方法体**：
1. 注解 `@ListenXtRequest` → `@ListenCmdPbRequest`；
2. 参数类型 `com.legacy.protocol.message.Message` → `com.zyd.game.protobuf.support.Message`；
3. 响应构造 `MessageUtil.create()` → `engine-api` 的同名工具，发送
   `ServerEngine.instance.sendXtPBResponse(...)` → `sendCmdPbResponse(...)`（或 `Extension` 自带的同名方法）。

判据：**改完编译通过就说明方法体没被动过** —— 这一条把「扩展桥」从「重写」降级成「换签名」。

## 五、建议执行顺序（每步都要跑现有探针当回归）

**先纠正一个错**（2026-10-30 实测后）：本表最初写的「第 2 步：`Session`/`SessionIdentifier` 纯机械换名」
**做不了** —— 那些类型是**外部引擎递给我们的**（`AbstractRequestExecutor.addTask(Session)`、
`@ListenXtRequest` 的参数、`Extension` 的钩子），引擎没换之前改了编译不过。
所以**没有「先换名、再换引擎」这条路**：换名是换引擎的**结果**，不是前置。

正确的切法只能按**能力**切（一次把某条路径的引擎 + 类型一起换掉），并且**传输的切换是一次性的**
（一个进程一个端口，两套引擎不能同时监听）。据此：

| 步 | 做什么 | 为什么是这个顺序 | 验收 |
|---|---|---|---|
| **A** | ~~写 `engine.yaml` … 用探针起一次 `GameServerEngine`~~ **已完成 2026-10-30**（`dev/OwnEngineBootstrapProbe`，配方与踩坑见 §5.1 / §5.4） | 这是唯一能「不动业务代码」就验证桥接的方式；起不来时原因集中在配置/生命周期，不掺业务 | ✅ 日志 `<InfrastructureBootstrap> 基础设施初始化完成` + `PORT_OK 60221` + `基础设施销毁完成` |
| **B** | `UserExtension` 换 `@ListenCmdPbRequest` + `protobuf-support Message` + `completeLogin`（§4.1：方法体不动） | 必须在 A 之后：A 证明引擎能跑，B 才能验证「请求真的进来了」 | `XtLifecycleProbe`（登录/重连）、`XtConcurrencyProbe` |
| **C** | `AdminExtension` 同 B | 与 B 独立，可并行 | `AdminHandler_InitRobotTest` 等 |
| **D** | 测试样例从外部引擎实例切成 `GameServerEngine`（一次性） | 到这一步业务侧已能处理自有引擎的请求，切换才有意义 | 全套探针 + `XtStartupFailureProbe` |
| **E** | 之后才谈 userjob → lane（`userjob-to-lane.md` 第 1 片） | lane 由引擎 `REQUEST_LANE` 启动，D 之前调不到 | 见该文档 |

**为什么不能一次换**：B/C 改「请求怎么进」、E 改「任务怎么排」。一次全改，出问题时分不清
是「引擎换了」还是「扩展语义变了」—— 这正是当初选择分层迁移的理由。

**A 步的现实风险**：`GameServerEngine` 起基础设施时会走 `InfrastructureBootstrap`，
而里面有若干静态单例（`MyResourceRoot`、`ConfigInitialManager`、`ZoneManager`）在外部引擎下
**已经初始化过**（同一 JVM）。所以 A 必须**单独起一个 JVM**（探针进程），不能挂在现有测试样例里跑。

### 5.1 A 步的可执行配方（2026-10-30 探明，同日按实测补全）

自有引擎的配置是 `./config/` 下的 **5 个 yaml**（`engine.yaml` / `observer.yaml` / `transport.yaml` /
`handler.yaml` / `extension.yaml`），目录由 `-Dcom.zyd.game.engine.configPath` 指定。
A 步要写的 yaml 只有两个：

```yaml
# <configDir>/engine.yaml —— 只覆盖端口
tcpServerPort: 60221          # 别用 60201（测试样例的端口，可能正在被占）
```

```yaml
# <configDir>/observer.yaml —— 挂上已就绪的桥
serverObserver:
  className: "com.zyd.game.gameserver.EngineServerObserver"
```

**但系统属性不是三个，是六个**（2026-10-30 实测补全，原配方少了后三个，少一个都起不来）：

```
-Dcom.zyd.game.engine.configPath=<configDir>
-Dcom.zyd.game.engine.workspaceConfigPath=<configDir>/workspace.yaml  # 引擎把 port.txt/pid.txt 写到它的父目录
-Dcom.zyd.game.engine.protoDescSetPath=<proto>/proto_desc_set          # 默认 handler 里有 CmdPb，硬校验
-Dcom.zyd.game.engine.protoMappingPath=<proto>/proto_mapping
-Dcom.zyd.game.mainserver.configPath=<configDir>                  # 基础设施（A0 的 AppConfig）
-Dcom.zyd.game.mainserver.workspaceConfigPath=<configDir>
```

两条「直觉会漏」的：

- **`workspaceConfigPath` 需要显式指定**：引擎把 `port.txt` / `pid.txt` 写到它的**父目录**（默认 `./config/`）。
  当前实现会自动创建该目录，只有路径无法创建或没有写权限时才在 `GUARD` 阶段失败；这类异常与端口冲突无关。
  仍应指向一个**不存在**的文件：它存在时会被当作「旧版单文件覆盖」读进去。
- **proto 路径也不是可选的**：默认 handler 配置里就有 CmdPb（`type=2` …），
  `CmdPbMessageHandler` 构造时硬校验这两个属性。原配方写「没有扩展就不需要 proto」是错的。

成功判据（探针 `dev/OwnEngineBootstrapProbe` 的输出）：
1. 日志里出现 `<InfrastructureBootstrap> 基础设施初始化完成` —— 说明 9 段在**自有引擎**的
   `LifecycleStage.OBSERVER` 下跑通了；
2. 探针打印 `BOUND_PORT` + `PORT_OK`（端口能 TCP 连上）；
3. `shutdown()` 后日志出现 `<InfrastructureBootstrap> 基础设施销毁完成`，且探针打印 `SHUTDOWN_TERMINATED true`。

**这一步不验证业务**（没有扩展就没有 xt 处理），只验证「桥 + 基础设施 + 传输」在自有引擎下成立。
它一旦成立，B/C/D 才是纯业务改动。

### 5.2 A 步的真实阻塞：基础设施自己就在读外部引擎的配置门面（2026-10-30 实测）

写完配方才发现，A 步**现在跑不起来**，原因不在引擎、在基础设施：

```
MyResourceRoot:10-15  ServerEngine.instance.getConfigValueByKey("Resource_AppScopes" / "Resource_Driver" /
                      "Resource_URL" / "Resource_User" / "Resource_Password" / "Resource_CipherPwd")
```

`ServerEngine.instance` 是**外部引擎的静态门面**，自有引擎下没人安装它 → 拿不到配置。
全模块 `getConfigValueByKey` 共 **15 处**：

| 文件 | 键 |
|---|---|
| `MyResourceRoot` | `Resource_AppScopes` / `Resource_Driver` / `Resource_URL` / `Resource_User` / `Resource_Password` / `Resource_CipherPwd` |
| `MSWorkspaceConfigInitial` | `TimeMillisOffsetGMT` |
| `RMIProvider` | `RMIHost` / `RMIPort` |
| `MyRequestExecutor` | `UserJobClientWorkerChoiceStrategy`（2 处） |
| `UserManager` | `OfflineUserCacheExpiredTimeMS` / `OfflineUserCacheSize` |
| `UserService` | `EnableAntiAddiction` |

外部侧的实现路径（`javap` 实测）：`ServerEngine.getConfigValueByKey` →
`MSConfig.getConfigValueByKey` → `keyValueConfig.getValueByKey`，而 `MSConfig` 从
`<configPath>/msConfig.xml` 与 `<configPath>/msWorkspaceConfig.xml` 的 `<KeyValueBatch>` 里加载
（文件名来自 `com.zyd.game.mainserver.workspaceConfigPath` 等系统属性）。

**所以 A 步之前必须先做一步：应用侧自己的配置读取。**
做法（不要凭猜）：

1. 写 `AppConfig`：解析那两个 XML 的 `<KeyValueBatch>` 子元素为键值；
2. **等价性用测的、不是用想的**：对每个键断言 `AppConfig.get(k)` 与外部侧解析器读出来的值相等；
3. 等价之后再把调用点换掉，跑模块用例 + 两个端到端探针。

**为什么不能跳过这一步直接改引擎**：`MyResourceRoot` 是基础设施第一段，它拿不到配置就
`ConfigInitialManager` 整条链都起不来 —— 现象会是「自有引擎启动失败」，而真正原因在配置读取，
排查方向会被引到引擎上。

### 5.3 A0 已完成（2026-10-30）：`AppConfig` + 逐键等价验证

**落地**：新增 `config/AppConfig`（不依赖任何引擎，只用 JDK 的 DOM），
`MyResourceRoot`(6) / `MSWorkspaceConfigInitial`(1) / `RMIProvider`(2) / `UserManager`(2) /
`UserConst`(1) / `ReloadManager`(1) / `ServerEngineConfig`(1，模块内无调用点) /
`MyRequestExecutor`(1 个键 + 8 处 `getConfigIntValueByKey`) 全部改走它；
`UserService` 那段注释掉的读取也改成 `AppConfig`（避免重新启用时引用已不存在的门面）。

> **2026-11-18 补充**：上面清单里的 `ReloadManager` 已于 2026-11-18 随 `reload` 包整体删除
> （`kureload` / `kumisc` 一起退出，见 `archive/plans/done/dependency-exit.md` 第 1 节与第 6 节）。
> A0 那次「改走 `AppConfig`」的结论不受影响 —— 它当时改的是配置读取入口，与 reload 机制是两件事。

**计数更正**：原文写「15 处」，逐行核对是 **16 处 `getConfigValueByKey`**（`MyRequestExecutor`
对同一个键读了两遍）**+ 8 处 `getConfigIntValueByKey`**（读同一张表，原文没算），
对应 **15 个不同的键**（`EnableAntiAddiction` 那段整段注释掉了）。

**语义怎么对齐的**（`javap` 反编译 `MSConfig` / `KeyValueBatchConfig` / `XmlHelper`，逐条核对）：

| 行为 | 外部侧 | `AppConfig` |
|---|---|---|
| 读哪两个文件 | `<configPath>/msConfig.xml`、`<configPath>/msWorkspaceConfig.xml`，目录来自 `com.zyd.game.mainserver.configPath` / `...workspaceConfigPath`，默认 `./config/` | 同（2026-12-03 起属性名已从旧前缀改为 `com.zyd.game.mainserver.*`，部署脚本与探针已同步） |
| 两份怎么合并 | `mergeXmlRoot(workspace, config)`：把 workspace 的子元素**追加**到 msConfig 之后 | 先收 msConfig、再收 workspace |
| 收哪些元素 | 根下**所有** `<KeyValueBatch>` 里 `isTextOnly()` 为真的子元素 | 同：空元素、CDATA、带注释的元素都收；有子元素 / `ProcessingInstruction` / 实体引用才跳过（2026-10-30 R00 订正：原文写成「空 / 带注释的都跳过」是错的） |
| 值怎么取 | `Element.getTextTrim()`：拼接 TEXT/CDATA（注释贡献空串），再用 `StringTokenizer` 把**内部**连续空白压成一个空格并去首尾 | 同（`textOnlyValue` + `trimLikeDom4j`） |
| 重复键 | **先出现的为准**，后出现的只记 `warn` | 同（同一句 warn 文案） |
| 读接口 | `getValueByKey` 缺键 → `null`；`getIntValueByKey(k, d)` 缺键 → `d`、值非法 → `NumberFormatException`；`getBooleanValueByKey(k, d)` 缺键 → `d`、空串 → `false` | `get` / `getInt` / `getLong` / `getBoolean`，语义相同（2026-10-30 R00 订正：`getBoolean` 原先「空白值退回默认值」，与外部侧不一致，已改） |

**等价性判据换成 `MSConfig` 而不是引擎门面**（这里改了原计划）：门面
`ServerEngine.getConfigValueByKey` 只是转发给 `MSConfig.getConfigValueByKey`（`javap` 实测），
而门面要求引擎先启动（真实 MySQL / Redis / 端口）。2026-10-30 实测 `new MSConfig().execute()`
**可以脱离引擎直接读生产配置**，于是 `AppConfigEquivalenceTest` 用「同一份文件 + 外部侧解析器」
逐键比对，**不需要外部依赖**，因此进了默认构建（配置里新增的键也会被自动纳入比对，
键集合是从两个 XML 的 `<KeyValueBatch>` 段扫出来的，不是手抄的）。

**证据**：
- `AppConfigTest` 8 条（两份文件合并 / 优先级 / 多 `KeyValueBatch` / 非纯文本跳过 / 类型化默认值 /
  换目录必须重读 / 缺文件与坏 XML 启动期失败 / reload 失败保留旧快照 / 快照在 reload 前不跟随磁盘）；
- `AppConfigEquivalenceTest` 1 条（生产配置逐键与 `MSConfig` 一致 + 13 个必填键非空）；
- 敏感性验证两次（1:1）：① 把合并顺序反过来 → `AppConfigTest.mergesBothFilesAndKeepsFirstOccurrence`
  红（`expected:<fromConfig> but was:<fromWorkspace>`）；② 只读 `msConfig.xml` → 等价性用例红
  （`键 Host ... expected:<192.168.60.166> but was:<null>`）；
- 模块用例 **51 / 2 跳过 / BUILD SUCCESS**（原 44 + 新增 7）；
- 端到端（真实库，`platform-results/2026-10-30_app-config/`）：`XtLifecycleProbe` → `LIFECYCLE_OK`
  （P1 登录 / P3 重登同一 userId / P5 当天记录 `onlineSeconds=2`）；
  `XtConcurrencyProbe` → `CONCURRENCY_OK`（A–E 全部成立，`distinctUserIds=1`）。

**2026-10-30 R00 补的边界（上面 6 条语义当时只覆盖了生产配置里出现过的形态）**：

| 边界 | 外部侧实际行为（dom4j 2.1.4 源码） | 当时的 `AppConfig` | 现在 |
|---|---|---|---|
| 空元素 `<A></A>` | `isTextOnly()` 为 true、`getTextTrim()` 为 `""` → **键存在、值为空串** | 跳过（等于「没配」） | 与外部侧一致 |
| 注释 `<A><!--x-->3</A>` | `Comment` 实现 `CharacterData` → isTextOnly true，但 `getText()` 不给它贡献文本 → `"3"` | 跳过 | 与外部侧一致 |
| CDATA `<A><![CDATA[ x ]]></A>` | 算纯文本，文本拼进来 | 已收，但只 trim | 与外部侧一致（含归一化） |
| 内部空白 `<A>a   b</A>` | `getTextTrim()` 用 `StringTokenizer` 压成一个空格 → `a b` | `a   b`（只 trim 首尾） | 与外部侧一致 |
| 非法数字 | `Integer.parseInt` 抛 `NumberFormatException` | 同 | 同（补了用例） |
| 快照切换 | — | reload 整体替换、失败保留旧快照（已实现但没测） | 补了 2 条用例 |

判据：`AppConfigEdgeCaseEquivalenceTest` 把边界段**追加到生产配置的副本**里，让外部侧
`MSConfig` 自己读一遍，再与 `AppConfig` 逐键比对 —— 不是手抄结论。敏感性（1:1）：
① 把空元素重新判成「跳过」→ 该用例与 `AppConfigTest` 共 3 处红（`expected:<> but was:<null>`，
连带 `getBoolean("Blank")` 变成默认值）；② 把归一化换回 `trim()` → 2 处红
（`expected:<cdata []value> but was:<cdata [ ]value>`）。

**一个容易踩的点（已处理）**：快照是进程级的，而测试样例会在同一个 JVM 里换配置目录。
`DevMinimalServer` 现在在设完系统属性、启动引擎之前调用 `AppConfig.reload()`；
不这么做的话第二个测试样例读到的是第一个测试样例的值，现象是「配置改了没生效」而构建全绿。
`AppConfigTest.reloadPicksUpChangedConfigDirectory` 就是这条的守卫。

### 5.4 A 步已完成（2026-10-30）：自有引擎起得来、9 段跑通、端口可连

**探针**：`dev/OwnEngineBootstrapProbe`（独立 JVM）。它把临时目录准备成一份可用配置
（复制两个 XML、写 `engine.yaml` / `observer.yaml` / `log4j2.xml` / IP 名单）、设六个系统属性、
`AppConfig.reload()`、`new GameServerEngine().start()`、验证端口可连、再优雅关闭。

**结果**（`platform-results/2026-10-30_step2-A/07-own-engine-bootstrap.log`，退出码 0）：

```
<InfrastructureBootstrap> 基础设施初始化开始
<ConfigInitialManager> init … （9 段逐条，全部成功）
<InfrastructureBootstrap> 基础设施初始化完成
<MainServerGlobalZoneManageListener> create zone. zone=Zone[zoneId=18 …] / zoneId=19
TRANSPORT TCPNettyEngine=60221      PORT_OK 60221
<InfrastructureBootstrap> 基础设施销毁开始 / 关服排空: total=0 … / 基础设施销毁完成
SHUTDOWN_TERMINATED true            OWN_ENGINE_BOOTSTRAP_OK
```

区服 18/19 被认成「本机」（`create zone` 出现）是**顺带的强证据**：它说明
`LocalEndpoint.hostPort()` 与库里的 `HostPort4MainServer` 逐字匹配上了 —— 也就是
「谁属于我」这条判断在自有引擎下仍然成立。

**走这一步实际踩到 5 个阻塞点**（都是「基础设施读外部引擎静态门面」，只是门面不同）：

| # | 阻塞点 | 现象 | 处置 |
|---|---|---|---|
| 1 | 启动命令写 `port.txt`/`pid.txt`（当时为 `AvoidMultipleStartup`，现为 `RuntimeStatusFileCommand`） | 历史现象：`FileNotFoundException: .\config\port.txt`（GUARD 阶段） | 设 `com.zyd.game.engine.workspaceConfigPath`（父目录即写入目录）；当前实现会自动创建目录，写权限不足仍会失败 |
| 2 | `RMIProvider` 的字段初始化 `new CompositeStatInvokeBehavior()` | `ExceptionInInitializerError` ← `IllegalArgumentException`（要求 `MonitorSingletonHolder` 已注入） | **R00 收尾**：改到 `initial()` 里做，判定走 `MonitorStack.isAssembled()`（三件组件都在才算装配）；未装配 → `null` + 一次 WARN，装配了却构造失败 → 照常抛（启动失败） |
| 3 | `RedisProvider` 的 `getOperatorMonitor()` | 基础设施第 3 段 NPE | **R00 收尾**：同样走 `MonitorStack`，从 `MonitorSingletonHolder` 取同一个 `IOperatorMonitor`（不经外部引擎门面）；未装配 → 不注册 Redis 命令监控 + 一次 WARN |
| 4 | `MainServerGlobalZoneManageListener` 的 `getHost()`/`getTCPServerPort()` | `ZoneManager` 静态初始化 `ExceptionInInitializerError` | 新增 `zone/LocalEndpoint`（读 `AppConfig` 的 `Host` / `TCPSeverPort`，缺端口用外部侧默认 61234） |
| 5 | `ZoneManager.heartBeat()` 的 `getHost()`/`getTCPServerPort()` | 每轮一条 `<ZoneManager> heart beat error!`（NPE） | 同上，改走 `LocalEndpoint` |

**降级都留了可见痕迹**：2 与 3 各打一条 WARN 并说明「什么受影响、什么不受影响」，
不是静默吞掉；4/5 是换成等价取值，不是降级。

**回归**（外部引擎路径没被改坏）：模块用例 **51 / 2 跳过 / BUILD SUCCESS**；
`XtLifecycleProbe` → `LIFECYCLE_OK`；`XtConcurrencyProbe` → `CONCURRENCY_OK`；
两份日志里**没有**「外部监控栈未装配」的 WARN，也没有 `heart beat error`
（说明外部引擎下监控与心跳都还是原样）。

**这条证据的边界（2026-10-30 R00 订正，原文写得过强）**：A 步证明的是
<b>「启动 → 基础设施 9 段 → 传输监听 → 受控关闭」这条冒烟链路在自有引擎下成立</b>，
以及「区服归属判断（`Host:TCPSeverPort` 与库里 `HostPort4MainServer` 逐字比较）在自有引擎下仍成立」。
它<b>不</b>证明：

- 业务链路（登录 / 重连 / 顶号 / 保存 / 事件 / 管理命令）—— 那要等 B/C/D 步；
- <b>所有失败路径的回收</b>：观察者在 init 里抛异常时不会被引擎回滚（引擎只回滚自己 initialized 列表里的组件），
  这条由 `InfrastructureBootstrap` 自己的账本负责，实测见
  `mainserver/docs/lifecycle-and-concurrency.md` §8.4；
- 「没有观察者也不会误报成功」—— 上一版探针只看端口与 `SHUTDOWN_TERMINATED`，
  而<b>没有观察者时引擎照样能起来、端口也通</b>。R00 加了 `INFRA_INIT_COMPLETED` 判据并实测，
  见 §5.5。

**一个环境事实（不是本次改动引入）**：本机 Netty 落到 **NIO**，日志写的是
`epoll=false：已回退 NIO。原因：java.lang.ExceptionInInitializerError`。
引擎日志模板里那句「常见原因是 `netty.epoll.classifier` 与目标架构不一致」是<b>Linux 上的常见原因</b>，
在本机不适用：<b>Windows 根本没有 epoll</b>（`netty-transport-native-epoll` 的原生库是 Linux 专用），
拿不到是正常平台差异，不是 classifier 配错。判据是 `Epoll.unavailabilityCause()` 的异常类型
（Windows 上是原生库加载失败的 `ExceptionInInitializerError`），不是日志模板里的那句「常见原因」。
后果一样：这台机器上的吞吐/延迟数字**不能与 epoll 环境比较**，也不该拿来推断 Linux 上的表现。

### 5.5 R00 收尾（2026-10-30）：临时适配从「吞异常」改成「状态判定 + 账本」

A 步是为了先跑通链路而做的临时处置，其中三处不能留到 B 步：

**① 监控降级：判状态，不判异常**

原写法是 `catch (Throwable)` → 当成「外部监控缺席」。问题不是「降级错了」，而是<b>降级的判据错了</b>：
装配了却构造失败（版本不匹配、指标名冲突）也会被读成「本来就没有监控」，服务照常起来、指标悄悄没了。

现在：`monitor/MonitorStack` 读 `MonitorSingletonHolder` 的<b>当前状态</b>
（`kuMonitorFacade` + histogram key exchanger + `operatorMonitor` 三件同时非空才算装配，
这正是 `StatInvokeBehaviorAdapterToKuMonitor` 构造函数的硬前置），
`RMIProvider` / `RedisProvider` 先问它，未装配才降级；已装配时构造/取值失败照常抛。

判据来源：`DefaultMonitorInject.inject` 一次性写入这三个字段（反编译核实），
未装配时是同一个 EMPTY 常量、三件全 `null`。守卫：`MonitorStackTest` 3 条
（真值表 8 种组合）。敏感性：把判定改成 `return true` → 2 条红。

**② 探针退出路径：先受控关闭，再退出**

原 `main` 在 try 内 `System.exit(3)`，而 `System.exit` 不展开栈帧 —— `finally` 里的
`engine.shutdown()` 从未执行，「失败路径也做受控关闭」其实没有证据。
现在：try 内只记退出码，`finally` 无条件 `shutdown + await`，出了 try/finally 再 `System.exit(exitCode)`。

四类场景的实测（`platform-results/2026-10-30_R00/10–13`，每个场景一个独立 JVM）：

| 场景 | 触发方式 | 退出码 | 关键输出 |
|---|---|---|---|
| 成功 | 默认参数 | **0** | `INFRA_INIT_COMPLETED 1` / `PORT_OK 60221` / `SHUTDOWN_TERMINATED true` / `INFRA_DESTROY_COMPLETED 1` |
| 未装配观察者 | `--observer-class=none`（不写 `observer.yaml`） | **3** | 引擎 `ENGINE_RUNNING true`、`PORT_OK`，但 `INFRA_INIT_COMPLETED 0` → 明确判失败 |
| 端口失败 | 先占住 60221 | **3** | `BindException: Address already in use` → 未进入运行状态；`SHUTDOWN_TERMINATED true`（受控关闭仍执行） |
| 部分初始化失败 | `RMIPort` 改成 `abc` | **3** | 配置链第 9 小步 `NumberFormatException` → 逆序回收 8 小步（含 `HikariCPConnPool - Shutdown completed`）→ `INFRA_INIT_FAILED 1` |

第二行是这次最该记住的一条：<b>没有观察者时引擎照样能起来、端口也通</b>，
所以「端口可连 + 进程能退」不能当作「桥接成立」。判据改成读
`InfrastructureBootstrap.completedInitCount()`（由桥自己执行时累加），并额外要求
`INFRA_DESTROY_COMPLETED >= 1`。

**③ 部分初始化的账本：谁开的谁收**

`InfrastructureBootstrap` 现在持有「已开步骤」的栈（<b>先记账再执行</b>），
`init()` 失败时逆序回收再抛出；`destroy()` 走同一条路径，账本为空时直接跳过（不去碰没建起来的单例）。
为什么不能指望引擎：见 `mainserver/docs/lifecycle-and-concurrency.md` §8.4（观察者不会进入 initialized 列表）。
守卫：`InfrastructureBootstrapRollbackTest` 5 条；敏感性：去掉失败分支的 `rollback()` → 2 条红。

**证据位置**：`platform-results/2026-10-30_R00/`（`01`/`07` 用例日志、`03–06` 四次敏感性、`10–13` 四个探针场景、
`00-before/` 改动前源码快照与 `MANIFEST.tsv`）。

### 5.6 B 步的机制验证已完成（2026-10-30，B-pilot）：登录链路在自有引擎上真的跑通了

**做了什么**：新增两个 dev 专用类（**不改任何业务类**）：
- `dev/DevOwnEngineLoginExtension`：自有引擎的扩展，覆盖 5 条机制（见下）；
- `dev/OwnEngineLoginProbe`：独立 JVM 起自有引擎 + 一条真实 TCP 连接，跑「登录 → 业务命令 → 断线」。

**为什么先做「机制」而不是直接改 `UserExtension`**：`UserExtension` 现在还挂在外部引擎的
`<ExtensionFactory>` 上，把它改成自有 `Extension` 基类之后外部引擎就加载不了它 ——
那会把现有唯一能跑通的端到端链路（`XtLifecycleProbe`/`XtConcurrencyProbe`）一起弄断。
先把自有引擎侧的机制跑通、留下可对照的判据，再谈业务迁移。

**五条机制与实测判据**（`platform-results/2026-10-30_T05-B/05-own-engine-login/probe.log`，退出码 0）：

```text
LOGIN_RESPONSE resultConst=1 resultMsg=success userId=1700999001   ← PB 请求按字段名读 + 回包
VALIDATED_AT_LOGIN true                                            ← completeLogin 置已验证
BEHAVIOR_CALLS 1                                                   ← 业务命令(0_3)登录后到得了
CLOSE_EVENTS 1 REASON remote_closed                                ← SessionCloseEvent 被投递
INFRA_INIT_COMPLETED 1 / INFRA_DESTROY_COMPLETED 1 / SHUTDOWN_TERMINATED true
```

**敏感性（1:1）**：把 `completeLogin` 注释掉 → 探针退出码 3，且
`VALIDATED_AT_LOGIN false` + `BEHAVIOR_CALLS 0`（业务命令被拒）—— 两条判据同时红，
说明它们真的在测「会话已验证」这条链，而不是恒真。还原 + 重新编译后退出码 0
（`06-sensitivity-no-completeLogin/`、`08-after-restore/`）。

**这一步踩到 3 个坑（都会在 D 步重现，先记下来）**：

| # | 坑 | 现象 | 做法 |
|---|---|---|---|
| 1 | 扩展的构造签名必须是 **`(int id)`** | `NoSuchMethodException: <init>(int)`，引擎只打一条 `create extension error` 后**继续启动** | `extension.yaml` 里那句注释「无参构造」是错的；写 `public XxxExtension(int id) { super(id); }` |
| 2 | `Extension` 把 `ServerContext` 做成**私有字段、无访问器** | 登录处理调不到 `completeLogin` → 会话永远不被置已验证 → 业务命令全被拒（现象是「所有命令超时」） | 覆写 `setServerContext` 只**保存**引用（不主动调用它）；根因在 engine-api，建议后续补 `protected ServerContext serverContext()` |
| 3 | 响应帧长度 = **含**类型字节 | 客户端按「不含类型」算载荷长度 → 多等 1 字节 → `Read timed out`，而服务端日志显示「已发出」 | 载荷长度 = `byteNum - 2 - cmdLen`（`-1` 类型、`-1` cmdLen 前缀）。**D 步换测试样例时，所有手写客户端都要按这条改** |

**还没做的（B2）**：把 `UserExtension`/`UserHandler`/`User`/`AbstractLoginRegistrar`
的类型从外部侧换成 engine-api（`Session`/`SessionIdentifier`/`Message`/`Extension`），
并解决 `User extends 外部 SessionIdentifier` 与 userjob 串行化（§3.1）这两处真正的耦合。
判据不变：`XtLifecycleProbe`（登录/重连/保存）与 `XtConcurrencyProbe` 在自有引擎上全绿。

### 5.7 B2-a 已完成（2026-10-30）：会话身份双实现 + 外部会话适配器

**做法选择（比"先 `User` 双实现 → 再 `UserHandler` → 最后 `UserExtension` 双版本"更省一层）**：
不新造"应用侧会话接口"，而是让业务代码<b>直接依赖目标 API</b>（`engine-api` 的 `Session`），
只在**外部引擎的入口**包一层适配器。理由：`engine-api` 的 `Session` 本来就是外部那套的同形替代
（13 个方法一一对应），再抽一层等于给同一件事造两套抽象，T06 时还要删两次。

**本轮落地（两处，都不改业务行为）**：

| 改动 | 内容 | 为什么现在做 |
|---|---|---|
| `User` 双身份 | `User` 同时 `extends` 外部与自有的 `SessionIdentifier`；自有那份用**默认方法**按 `sessionIdKey` 比较 | 外部引擎的 `sendXtPBResponse(cmd,msg,外部 SessionIdentifier...)` 与自有引擎的 `sendCmdPbResponse(...,自有 SessionIdentifier...)` **都要**收 `User`，两套没有继承关系 → 只能同时实现。两个 `identifierEquals` 是重载 |
| `compat/LegacySessionAdapter` | 把外部 `Session` 适配成 `engine-api` `Session`（逐方法转发，序号生成器双向桥接） | 外部引擎入口（`@ListenXtRequest`）要把会话交给已迁移到 engine-api 类型的业务方法。自有引擎路径**不经过**它 |

**判据**：`LegacySessionAdapterTest` 6 条（逐条断言"转发到哪个方法"，防 `isWillClose` 被转发成
`isClosed` 这类能编译但语义错的退化）+ `UserSessionIdentityTest` 3 条（两个重载各自可达）。
敏感性 1:1：把默认 `identifierEquals` 改成恒 `true` → `UserSessionIdentityTest` 1 条红；
还原后 **71 用例 / 2 跳过** 全绿；外部路径 `XtLifecycleProbe` → `LIFECYCLE_OK`（`User` 是热路径，
这一步必须回归）。

**B2-b 的前置缺口（不是本模块能补的）**：业务踢人有 8 处 `ServerEngine.instance.closeSessionAsyn(session, reason, delayMs)`
（`AbstractFakeUserRegisterJobSessionManager`×2、`AbstractLoginRegistrar`、`UserAddictionKickOutType`、
`UserExtension`、`UserHandler`、以及 `UserService` 的两处远程任务），而 **engine-api 没有关闭会话的入口**
（`Session` 只有 `isClosed`/`isWillClose`，`ServerContext` 也没有 `close`）。`SessionCloseReason` 只是一组常量。
所以 B2-b 必须先给 `engine-api` 补一个「按会话 + 原因 + 延迟关闭」的方法（`ServerContext` 上最合适），
<b>而 `engine-api` 当前有另一个会话在改</b>（文件 mtime 晚于本轮），本轮<b>不</b>并发修改它。
判据：补完后 `closeSessionAsyn` 的 8 个调用点全部改走新入口，且外部引擎实现里转发到 `closeSessionAsyn`
（保持行为一致）。

### 5.8 踢人链路已验证（2026-10-30，B2-b 的能力预演）——顺带纠正 §5.7 的一条结论

**纠正**：§5.7 说「B2-b 必须先给 engine-api 补关闭入口」——<b>不准确</b>。关闭能力在**运行时模块**里
是 public 的：`GameServerEngine.getTransportManager().closeSessionAsyn(标识, reason, delayMs)`
（`TransportManager` 还有 `getSession(标识)`）。所以 B2-b 有两种落地方式，不必先动 engine-api：
① 业务侧持有一个「关闭会话」端口，自有实现直接调 `TransportManager`；② 以后再把入口上提到 `ServerContext`。
本轮把能力先验穿，出口怎么定留到 B2-b。

**探针扩展**（`DevOwnEngineLoginExtension` 的 `0_3` 处理器 + `OwnEngineLoginProbe`），
在自有引擎上跑通完整踢人链（`platform-results/2026-10-30_T05-B/13-own-engine-kick/`，退出码 0）：

```text
KICK_FRAME byteNum=9 type=2 cmd=0_3 payload=08001000      ← 用业务 User 当收件人回的包
BEHAVIOR_CALLS 1 BEHAVIOR_REJECTED 0
KICK_CLOSED_BY_SERVER true                                 ← 延迟关闭生效（读到 EOF）
CLOSE_EVENTS 1 REASON probe_kick                           ← 关闭原因原样进 SessionCloseEvent
```

**这一步又踩到两个引擎侧事实（都会影响 B2-b，已写进交接文件坑清单）**：

| # | 事实 | 后果 | 做法 |
|---|---|---|---|
| 1 | `@ListenCmdPbRequest` 方法最后参数写 **`SessionIdentifier` 会收到 `null`**：`CmdPbRequestListener` 调的是 `recipient.getPropValue(lastParameterType)`，而没人往会话里放过这个属性 | 业务方法一用就 NPE；而 `ListenCmdPbRequest` 的 javadoc 恰恰推荐「其余业务命令用 `SessionIdentifier`」 | 临时：参数写 `Session` 并在方法内自己校验 `isValidated()`（本轮探针就这么做的，`BEHAVIOR_REJECTED` 计数守住）。根治：分发器对 `SessionIdentifier` 传会话本身 —— 属另一会话的改动范围 |
| 2 | 会话身份比较是 **编号 + 注册时间**（`SessionImpl.identifierEquals`，防编号回收重用） | 任何当「收件人 / 关闭目标」用的 `User` 必须带会话的 `registerTimeNS`，否则**静默丢弃**（发送和关闭都不报错） | `UserImpl` 本来就把 `getRegisterTimeNS()` 转发给当前会话，所以没问题；但**接口默认方法必须也带这一项**（本轮 B2-a 的默认实现一开始只比编号，已修正并有 1:1 敏感性） |

### 5.9 B2-b1 已完成（2026-10-30）：关闭会话的端口

**做了什么**：`compat/SessionCloser`（窄接口）+ 两个实现：
- `LegacySessionCloser`（`ofServerEngine()`）→ 外部门面；把 `LegacySessionAdapter` 拆成 delegate、
  或把「双身份 `User`」按外部类型传下去；**转不了就抛异常并指名类型**（静默跳过等于「踢不掉人且无日志」）；
- `EngineSessionCloser`（`of(TransportManager)`）→ `TransportManager.closeSessionAsyn`。

两者都通过一个函数式依赖注入「真正去关」的动作，用例才能断言「传下去的是哪一个对象、原因与延迟有没有原样带上」。
**业务调用点本轮未改**（8 处仍是 `ServerEngine.instance.closeSessionAsyn`），所以行为零变化。

**判据**：`SessionCloserTest` 4 条（拆适配器 / 双身份 `User` / 转不了要响亮失败 / 引擎侧原样透传）；
敏感性 1:1：删掉「拆适配器」那一步 → 1 条红（error，适配器被当成外部标识）。全量 **75 用例 / 2 跳过**。

**B2-b2 的真实范围（本轮实测，不是估计）**：`import ...api.transport.Session` 的文件共 **19 个** ——
`UserHandler`、`UserExtension`、`UserImpl`、`UserService`、`MyRequestExecutor`、
`LoginSessionHandle`、`DefaultJobSessionIdentifier`、`AbstractLoginRegistrar`、
`AbstractFakeUserRegisterJobSessionManager`、`ISessionCloseListener`、`MyMsgSeqGenerator`，
以及 **9 个 `AdminHandler*`**（它们都收 `AdminRequestEvent`，里面带外部会话）。

建议顺序（每步都能编译、都能跑探针）：
1. `UserHandler` + `LoginSessionHandle`（登录链核心，6 处 `Session` 参数）→ 外部入口用
   `LegacySessionAdapter` 包一层；`closeSessionAsyn` 走 §5.9 的端口；
2. `UserExtension`（4 个 handler + 6 个静态发送方法）→ 它同时是外部引擎的扩展，**必须**保留一份外部实现本，
   直到 D 步切换；做法是让发送方法收 `engine-api SessionIdentifier`（`User` 双身份正好能传）；
3. `UserService` / `AbstractLoginRegistrar` / `MyRequestExecutor`（userjob 那条链，属 T05-E）；
4. `AdminHandler*` 9 个（与 C 步一起做，它们只用到 `AdminRequestEvent.session`）。

判据不变：`XtLifecycleProbe`（登录/重连/保存）+ `XtConcurrencyProbe` 在自有引擎上全绿。

### 5.10 B2-b2 第一步（2026-10-30）：`UserHandler` 的关闭出口走端口，双向转换收成一个入口

**做了什么**（行为零变化，外部路径仍全绿）：
- 新增 `compat/LegacySessions`：四个方向的转换**只此一处** ——
  `of(外部会话/标识) → 自有`、`toLegacy(标识)`、`toLegacySession(会话)`；
  转不了**抛异常并指名类型**（静默 return 就是"踢不掉人且无日志"）。
- 新增 `compat/LegacyIdentifierAdapter`（外部标识 → 自有标识），与 `LegacySessionAdapter` 配对。
- `UserHandler`：加 `SessionCloser` 字段（默认 `LegacySessionCloser.ofServerEngine()`，
  启动期可用 `setSessionCloser` 换一次，二次替换抛异常），把 3 处
  `ServerEngine.instance.closeSessionAsyn(...)` 改成 `sessionCloser.closeSessionAsyn(LegacySessions.of(...), ...)`。

**判据**：`SessionCloserTest` 7 条（含两个往返：`toLegacy(of(x)) == x`、双身份 `User` 不被再包一层）；
敏感性 1:1：去掉「拆会话适配器」那一步 → 2 条 error。全量 **78 用例 / 2 跳过**；
外部路径 `XtLifecycleProbe` → `LIFECYCLE_OK`（`kickOutSession` 就在这条链上）。

**为什么 B2-b2 不再继续往下拆（本轮实测的结论，会改执行顺序）**：
1. **签名迁移是 19 文件级联**，且不是"改完一处编译一处"：`kickOutSession`/`sendLoginFailResponse`/
   `sendLoginOKResponse`/`sendKickOutNotify` 的调用方分布在 `AbstractLoginRegistrar`、
   `UserService`、`UserAddictionKickOutType`，`handle*FakeLogin` 的调用方在 `UserService`；
   只改 `UserHandler` 必然同时改它们，中间态无法编译。
2. **更关键：把类型全换掉也不会得到"自有引擎能登录"**。登录链的核心是
   `UserHandler.handleLogin → MyRequestExecutor.getUserJobClient().registerUserJobSession(...)`，
   而 userjob 是外部的整套（`IUserJobClient` / `ServerEngine.instance`）。
   类型迁移只解决"参数是什么类型"，不解决"谁来串行执行注册"。
3. 所以真正能让自有引擎跑通登录的是 **T05-E 的第一片**：用引擎的 lane
   （`SessionRequestLane`）替代 userjob 的「会话任务串行化」，让 `RealUserLoginRegistrar`
   在 lane 上直接执行；userjob 的其余 5 类能力（会话注册 / 机器位置 / 假用户本地消费 / 运维监控 / RMI 注册）
   按 `archive/module-docs/mainserver/userjob-to-lane.md` 逐片处理。

**建议顺序（据此调整）**：E 第一片（lane 串行化）→ 再回到 B2-b2（19 文件类型迁移）→ C（admin）→ D（测试样例切换）。
判据不变：`XtLifecycleProbe` + `XtConcurrencyProbe` 在自有引擎上全绿。

### 5.11 T05-E 第一片的前置已验证（2026-10-30）：lane 确实按会话串行

**问题**：userjob 在本模块提供 6 类能力（会话任务串行化 / 会话注册 / 机器位置 / 假用户本地消费 /
运维监控 / RMI 注册）。其中「会话任务串行化」可以由引擎的 lane 替代 —— 但**先要证明 lane 真的串行**，
否则换过去就是把「两套串行化」换成「一套假串行化」，而这类错误不会报错，只会偶发地改坏用户状态。

**做法**（`DevOwnEngineLoginExtension.onLoginTest`）：登录成功后，往<b>同一条会话</b>的 lane 提交 20 个任务，
每个任务 sleep 2ms（不制造重叠窗口的话「最大并发 = 1」可能只是碰巧），记录：同时在跑的最大值、执行顺序、
执行线程。判据：20 个全部完成、**最大并发 = 1**、顺序 = 提交顺序、**不是 IO 线程**。

**实测**（`platform-results/2026-10-30_T05-E/05-final/`，退出码 0）：

```text
LANE_TASKS 20 MAX_IN_FLIGHT 1 ORDER_OK true THREAD VirtualThread[#57]/runnable@ForkJoinPool-1-worker-1
```

三条附带结论：
- 任务跑在**虚拟线程**上（`actor-virtual` 的车道），不是 Netty 的 IO 线程 —— 业务里做阻塞操作不会卡住读写；
- 从**监听方法内部**再往同一条 lane 提交不会死锁（`submit` 只入队）；
- 顺序是 FIFO，与「同一会话严格串行」的语义一致。

**敏感性 1:1**：`-Dprobe.lane.usePool=true` 把同样的任务提交到普通 4 线程池 →
`MAX_IN_FLIGHT 4 ORDER_OK false`，探针退出码 3（`03-sensitivity-not-serialized/`）。
说明「最大并发 = 1 / FIFO」这两条判据不是恒真的。

**它不证明什么（E 第一片还剩的活）**：lane 串行只是必要条件。要真正去掉 userjob，还需要：
1. 一个 **lane 上的注册驱动**：按 userjob 现在的顺序调 `beforeRegisterValidate(attachObject)` →
   `register(...)` → 失败时 `sendLoginFailResponse` + 关会话（`AbstractLoginRegistrar` 已有这些方法，
   只是现在由 userjob 驱动）；
2. 替换 `MyRequestExecutor.getUserJobClient()` 的三处用途（`registerUserJobSession`、`sendJob2UserGlobal`、
   `afterExtensionsInit/beforeFunctionDestroy`）；
3. 会话关闭时的 `closeJobSession` 语义（「关服前把最后一个 job 跑完」）要在 lane 上重建；
4. 机器位置 / 假用户本地消费 / 运维监控 / RMI 注册这 4 类按 `archive/module-docs/mainserver/userjob-to-lane.md` 逐片处理。

### 5.12 T05-E 第一片（2026-10-30）：注册流程搬到 lane 上驱动

**先回答「注册流程是否必要」——是，而且它就是登录业务本体**：`AbstractRegisterJobSessionManager.doRegister`
里做的是取/建 User、顶号判定、`setValidated`、生成序号种子、写在线/登录记录、派发 `UserLoginEvent`、
`incAccountLogin`、发登录成功回包 —— 这些全在本模块。userjob 只负责<b>编排</b>：
`beforeRegisterValidate` → （旧会话顶号通知）→ `doRegister` → 失败走 `onRegisterFailedInvokeLocally`。
所以搬到 lane 上驱动是必需的，不是可选优化。

**两处改动**：

| 改动 | 内容 | 为什么这样切 |
|---|---|---|
| `AbstractLoginRegistrar` | `doRegister(IJobSession, String)` 改为<b>纯委托</b>到新的 `doRegisterLocal(AttachObject2JobSession, String)`，业务主体一行未改 | 去掉对 userjob 会话句柄 `IJobSession` 的依赖。否则 lane 驱动要为了调一个方法去实现 `IJobSession` / `LocalJobSessionKey` / `IJobSessionKey` 三个外部接口 —— 那是 T06 要删的东西 |
| 新增 `user/LocalRegisterDriver` | `registerOnLane(lane, sessionIdKey, attach, manager)` / `registerLocally(attach, manager)`：校验 → 失败回调 / 成功 `doRegisterLocal` | 把 userjob 的「编排」补回来。失败路径<b>必须</b>走 `onRegisterFailedInvokeLocally`（它负责回包 + 关会话），漏掉的话客户端等到超时、服务端没有错误日志 |

**与 userjob 编排的两处刻意差异（都写进类注释）**：
1. **不做** `notifyOldJobSessionWillBeKickOut`：那是「旧会话在<b>另一台机器</b>」时通知对端踢人；
   单进程本地路径的顶号由 `UserManager.login(user)` 返回 false → `LOGIN_BE_PREEMPTED` 处理。
   跨机顶号属 E 的远程命令片。
2. `preMachineLocationInfo` 传**空串**：它只影响 `takeOfflineUser` 的「同机复用/换机销毁」判定，
   传空串更保守（倾向销毁而不是误用别机的对象）。接回机器位置能力时再传真实值。

**判据**：`LocalRegisterDriverTest` 3 条（校验失败必须回调 / 校验抛异常按失败处理 /
不认识的管理器要响亮失败）；敏感性 1:1：删掉失败回调 → 1 条红。**81 用例 / 2 跳过**；
外部路径 `XtLifecycleProbe` → `LIFECYCLE_OK`（`doRegister` 是登录主路径，必须回归）；
最后用 `mvn clean test` 重编译 321 个源文件后复跑，确认不是陈旧 class。

**还没接线**：`UserHandler.handleLogin` 仍走 `MyRequestExecutor.getUserJobClient().registerUserJobSession(...)`。
下一步是加一个显式开关（`-Dmainserver.login.driver=lane`）让自有引擎路径走
`LocalRegisterDriver.registerOnLane(...)`，再用自有引擎跑 `XtLifecycleProbe`。

### 5.13 登录回包改成 engine-api 口径（2026-10-30）

**改动**：`UserExtension.sendLoginFailResponse` / `sendLoginOKResponse` 的会话参数从外部 `Session`
换成 engine-api `SessionIdentifier`，在**发送点**用 `LegacySessions.toLegacy(...)` 转回外部口径
（外部引擎仍走 `ServerEngine.instance`）。4 处调用点（`AbstractLoginRegistrar` ×2、
`UserHandler` ×1、`UserExtension` 自己的 `0_0` 分支 ×1）用 `LegacySessions.of(...)` 包一层。

**为什么现在做**：登录链要能跑在自有引擎上，回包是链尾；如果它仍然只认外部会话，
那么前面所有迁移（`SessionCloser`、`LocalRegisterDriver`）都白做 —— 登录成功的那一刻会类型不匹配。
而且这两个方法只有 2 个定义 + 4 个调用点，是整条级联里**最便宜**的一段，先做它风险最低。

**判据**：**81 用例 / 2 跳过**全绿；外部路径 `XtLifecycleProbe` → `LIFECYCLE_OK`
（这次回归就是这条改动的 1:1 检查：转换错了的话登录回包发不出去，探针在 P1 就会失败）。
往返正确性由 `SessionCloserTest.sessionRoundTripKeepsTheSameLegacyInstance` 守着（已做 1:1 敏感性）。

**还剩的会话口径（下一步）**：`LoginSessionHandle` 的字段、`doRegisterLocal` 里的
`session.isWillClose()/setValidated()/setRqstSeqGenerator(...)`，以及 `handleLogin` 构造 attach 的地方。
其中序号生成器有个类型交叉：`MyMsgSeqGenerator` 继承的是**外部**的 `MsgSeqGenerator`，
自有引擎的 `setRqstSeqGenerator` 要自有那一种 —— 而该机制**未接线**（生成器恒返回 0），
所以自有引擎侧**不装**生成器，并在注释里写明这个差异。

### 5.14 会话口径收尾 + lane 开关（2026-10-30）

**这一批把「登录链内部的会话类型」统一到 engine-api**，外部引擎只在边界上包一层：

| 改动 | 内容 |
|---|---|
| `LoginSessionHandle` | 同时持有「外部视图」（userjob 契约）与「自有视图」（业务用）；新增 `of(engine Session)` 按来源选构造 |
| `AbstractRegisterJobSessionManager.doRegisterLocal` | 用 `attach.engineSession()`；`notifyLoginFailAndCloseSession`/`afterLoginSuc` 改成 engine-api 会话；关会话走 `UserHandler.sessionCloser()`；序号生成器**只在外部会话上装**（机制未接线，见上） |
| `UserImpl` | 新增 `login(engine Session, …)` 重载 + 内部标识的 `update(engine SessionIdentifier)` 重载（外部那个保留） |
| `UserHandler` | `handleNormalLogin`/`handleGlobalFakeLogin`/`handleLocalFakeLogin`/`handleLogin` 的会话参数换成 engine-api；新增 `useLaneLoginDriver(SessionRequestExecutor)`（**安装一次**，装了就按 lane 驱动） |
| `UserExtension` / `UserService` | 4 处外部调用点用 `LegacySessions.of(...)` 包一层 |

**踩到的坑（会再犯，已进交接文件）**：`handleLogin` 一开始用 `new DefaultAttachObject2JobSession(session)`
构造 attach，而外部路径传进来的 `session` 是 **`LegacySessionAdapter`** → 命中「自有引擎」那个构造 →
`getAttachObject()` 返回适配器而不是外部会话 → **userjob 内部拿到陌生类型，登录直接失败**
（`P1_LOGIN resultConst=119 登陆异常`，日志里只有一句 `handle login error.session=LegacySessionAdapter[...]`）。
修法：`DefaultAttachObject2JobSession.of(session)` —— 适配器就拆回 delegate 走外部构造。
**判据**：外部路径 `XtLifecycleProbe` → `LIFECYCLE_OK`（这一条只有真跑登录才能发现，单元测试看不出来）。

**lane 开关的状态**：`UserHandler.useLaneLoginDriver(...)` 已就位，**默认仍是 userjob**（外部引擎不调它），
所以 81 用例 + `LIFECYCLE_OK` 全绿。**尚未有人安装 lane**：等自有引擎的扩展在 `init()` 里调
`UserHandler.instance.useLaneLoginDriver(serverContext.sessionRequestExecutor())` 之后，
自有引擎的登录才会走 `LocalRegisterDriver`。那一步需要把 `UserExtension` 搬到自有引擎（B2-b2 的剩余部分）。

### 5.15 登录回包也走端口（2026-10-30）

**问题**：`UserExtension.sendLoginFailResponse/sendLoginOKResponse` 直接调
`ServerEngine.instance.sendXtPBResponse(...)` —— 自有引擎下门面的 `inner` 是 null，
于是<b>登录成功的那一刻</b>才 NPE（前面所有步骤都跑完了）。这是迁移里报错离原因最远的位置。

**做法**：新增 `compat/LoginResponseSender`（`send(cmd, 外部 Message, engine SessionIdentifier)`）+
两个实现：
- `LegacyLoginResponseSender.ofServerEngine()` —— 转发外部门面（标识用 `LegacySessions.toLegacy` 转回）；
- `EngineLoginResponseSender.of(ServerContext)` —— 把外部消息的字段<b>按名字</b>搬到 `protobuf-support`
  的消息上，再交给 `ServerContext#sendCmdPbResponse`（引擎按 cmd 查下行类型并组帧）。

`UserHandler` 加 `setLoginResponseSender(...)`（启动期一次）+ 包内 `loginResponseSender()`；
`UserExtension` 的两处发送改成走它。**默认仍是外部实现**，所以行为零变化。

**已知差异（刻意接受，写在实现类注释里）**：外部消息的 `entrySet()` 含「未设置」字段（取默认值），
搬过来等于显式写默认值；proto3 序列化时默认值不上线，字节一致；但若将来有字段依赖
`hasValue` 区分「写了默认值 / 没写」，这里会丢这个区别。

**判据**：**81 用例 / 2 跳过**；外部路径 `XtLifecycleProbe` → `LIFECYCLE_OK`（回包是登录链的最后一环，
它错了 P1 就红）。

**自有引擎扩展还差的三处（下一步）**：
1. `AbstractLoginRegistrar` 的静态关闭钩子（`closeJobSession` / `doCloseIOSession` /
   `handleSessionCloseListenerRelate` / `handleUserRelate`）只认外部 `Session` —— 需要 engine-api 版本；
2. `UserHandler.handleIdCardAuth` / `handlerUserBehavior` 的消息参数是外部 `Message`（`0_2`/`0_3` 用）；
3. `HostPortConfig` / `UserAddictionKickOutScheduler` 等初始化链在自有引擎下的装配（与外部 `UserExtension.init` 同构）。

> 上面三处在 **§5.16 已全部处理**，并且自有引擎上的真实登录链已跑通。

### 5.16 自有引擎扩展接管登录链（2026-10-30，T05-D）——三处缺口全部关闭

**结果**：`EngineUserExtension`（自有引擎）装上后，`0_0` → `UserHandler` → lane 上的
`LocalRegisterDriver` → `doRegisterLocal` → 真库建号 → 断线清理 → 重连复用同一 `userId`，
退出码 0。证据 `platform-results/2026-10-30_T05-D/25-own-engine-business/run4.log`；
**87 用例 / 2 跳过**；外部路径 `XtLifecycleProbe` 仍 `LIFECYCLE_OK`。

#### 5.16.1 结构：把「两边都要用的东西」从中立位置抽出来

新增/改动的分工（关键判据是「T06 删掉外部扩展时，业务侧能不能不用动」）：

| 类型 | 位置 | 职责 | 为什么不能留在 `UserExtension` 里 |
|---|---|---|---|
| `UserResponses` | `user/`（包内） | 登录成功/失败回包、两类踢人通知的<b>字段清单</b>与发送 | 调用方是<b>业务</b>（`AbstractLoginRegistrar`、`UserHandler`、`UserAddictionKickOutType`），不是扩展；留在外部扩展里会让自有扩展也去 import 它 |
| `UserModuleLifecycle` | `user/`（包内） | 7 段初始化 / 逆序销毁 | 两个扩展各写一遍必然漂移，漂移现象是「某个引擎上偶发 NPE / 定时任务报错」，会被读成引擎问题 |
| `EngineUserExtension` | `user/` | 自有引擎入口：装 3 个端口 + 翻译 4 条命令 + 会话关闭 | — |
| `UserExtension` | `user/` | 外部引擎入口：只剩翻译（`init/destroy` 委托 `UserModuleLifecycle`） | — |

> **2026-11-09 已拆分（本节其余内容仍是当时的事实记录）**：那个扩展后来还要起战区模块与跨服网关，
> 属引擎级装配，于是迁到 `com.zyd.game.gameserver.runtime.EngineRuntimeExtension`；
> `user` 侧只剩 `UserRuntime`（装端口 / init / destroy / 会话关闭）与 `UserCommandListeners`
> （四条命令，由扩展用 `addListeners` 注册）。部署里的 `extension.yaml` className 已同步改。

`EngineUserExtension.init()` 的顺序是<b>先装端口、再初始化模块</b>：
`setSessionCloser(EngineSessionCloser.of(engine.getTransportManager()))` →
`setPbResponseSender(EnginePbResponseSender.of(serverContext))` →
`useLaneLoginDriver(serverContext.sessionRequestExecutor())` → `UserModuleLifecycle.init()`。
反过来的话，`UserHandler.init()` 注册的定时任务可能在端口装好之前就用到默认的外部实现。

#### 5.16.2 端口改名：`LoginResponseSender` → `PbResponseSender`

踢人通知（`0_A`/`0_B`）与登录回包是**同一个动作**（按 cmd 给某个会话发一条 PB），
原先只有登录在用所以叫 `LoginResponseSender`；踢人也要走它之后那个名字会误导人去找
「第二个端口」，而两套几乎相同的端口必然漂移。于是改名并把
`sendKickOutNotify`/`sendKickOut4AddictionNotify` 的参数换成 engine-api 标识。
顺带把两处「业务里直接调外部门面关会话」改走 `SessionCloser`：
`UserAddictionKickOutType`（防沉迷踢人，在登录主路径上）、
`AbstractFakeUserRegisterJobSessionManager`（假用户会话收尾）。

#### 5.16.3 三处缺口的实际处置

1. **关闭钩子改 engine-api**：`doCloseIOSession` / `handleSessionCloseListenerRelate` /
   `handleUserRelate` 的参数换成 engine-api `Session`；外部扩展在调用点用
   `LegacySessions.of(event.session)` 包一层。**刻意不写两个重载** —— 两份实现必然有一份漏掉
   「按值摘除」的守卫，而漏掉的现象是「迟到的旧会话关闭把已重新登录的用户标成离线」。
   连带把包内的 `ISessionCloseListener` 参数也换成 engine-api（本模块零实现者，
   收外部 `Session` 会让自有引擎那条路径只能静默跳过）。`closeJobSession`
   （「关服前把最后一个 job 跑完」）仍是外部专属，属 E 的后续片。
2. **`0_2`/`0_3` 不再收外部 `Message`**：`handleIdCardAuth` 改成返回
   `UserHandler.IdCardAuthResult`（`resultConst` + 可空的 `isAdult`），
   `handlerUserBehavior` 改成返回 `ResultConst`；两个扩展各自往自己的消息类型里写字段。
   这样「往消息里写哪个字段」回到协议层，「业务判定什么」留在业务层。
   `isAdult` 用 `Boolean` 而不是 `boolean`，是为了不把「没写过」变成「写了 false」。
3. **初始化链装配**：`UserModuleLifecycle`（7 段）+ 端口安装（见 §5.16.1）。
   初始化链本身在自有引擎下不需要改 —— 它依赖的是 `ZoneService` / `EventBus` / `SchedulerManager`，
   都由 `InfrastructureBootstrap`（OBSERVER 阶段，早于 EXTENSION）拉起。

#### 5.16.4 真跑起来才发现的两个耦合（单元测试看不到）

| 现象 | 根因 | 处置 |
|---|---|---|
| `resultConst=2003`，日志只有 `beforeRegisterValidate error` + `ClassCastException: TCPSessionImpl cannot be cast to mixedserver…Session` | `UserLoginParam.registerValidate` 无条件 `new DefaultJobSessionIdentifier(userId, attach.getAttachObject())`；自有引擎下 `getAttachObject()` 返回的是引擎会话 | 只在 `getAttachObject()` 确实是外部会话时才构造；自有引擎返回 `null`（lane 按 `sessionIdKey` 串行，这个标识只被 userjob 读） |
| `resultConst=2003`，`doRegister occur error` + `NPE: MyRequestExecutor.userJobManagementService is null` | `UserManager.takeOfflineUser` 向 userjob 要 `getMachineLocationInfo()` 判断「同机复用」 | 直接取 `HostPortConfig.getHostPort4RequestExecutor()`。**等价性不是推断**：`javap` 反编译 `UserJobClient.getMachineLocationInfo()` = `return config.machineIdentifier`，而 `MyRequestExecutor.buildUserJobClientConfig` 传的 `machineIdentifier` 就是同一个 `Host:Port` |

两条是同一类：**外部引擎把上下文递给我们**（方法签名兼容，运行时对象是另一个类型 / 另一个服务的实例）。
判据只能是真跑一遍。

#### 5.16.5 判据与敏感性

探针 `dev/OwnEngineLoginProbe --flow=business`（默认 `--flow=mechanism` 保留 B-pilot 那套）：

| 判据 | 值 | 为什么不能换成别的 |
|---|---|---|
| `BUSINESS_LOGIN resultConst=1 userId>0` | `userId=17000520` | 真实建号/取号，不是探针写死的 id |
| `LANE_REGISTER_RUNS >= 1` | `1` → 重连后 `2` | **`resultConst=1` 不能区分 lane 与 userjob**：只要将来 userjob 在自有引擎下也被初始化，两条路都会成功。计数在「任务真正开始执行」时 +1，所以「装了但 lane 没起来」也报 0 |
| `RELOGIN_SAME_USER true` | `17000520 / 17000520` | 注销没跑的话用户还在在线表 → 第二次登录必然 `2006 被抢先登录` |
| `doCloseIOSession` 前后 `prop={User=…}` → `prop={}` | 见 `run4.log` | 「按值摘除 + 清属性」跑过的直接证据 |

敏感性（都做过 1:1 还原 + 真重编译后重跑）：
- **不装 lane 驱动** → `resultConst=119`、退出码 3（`26-sensitivity-no-lane/`）；
- **`HostPortConfig` 改回外部门面** → `HostPortConfigTest` 3/3 红，报 `this.inner is null`
  （`29`/`30`）—— 这条用例跑在<b>没有启动引擎</b>的默认构建里，走门面必然 NPE；
- **`EnginePbResponseSender` 不搬字段** → `PbResponseSenderTest` 1 条红
  （`expected:<probe_kick> but was:<null>`，`31`/`32`）。

#### 5.16.6 仍然没做的（不是漏改）

- `closeJobSession` 的「关服前把最后一个 job 跑完」语义仍是 userjob 专属（E 后续片）；
- 跨机顶号（`notifyOldJobSessionWillBeKickOut`）仍是外部专属（远程命令片）；
- `MyMsgSeqGenerator` 只装在外部会话上（自有引擎的生成器类型不同，且该机制未接线）；
- `B2-b2` 剩下的类型迁移（`UserService`、`MyRequestExecutor`、`DefaultJobSessionIdentifier`、
  9 个 `AdminHandler*` 等）按 §5.10 的结论排在 C/D 之后。

### 5.17 管理通道（admin）搬到自有引擎（2026-10-31，T05-C）

**结果**：14 条管理命令两个引擎共用同一份实现。自有引擎上 `print_info` 回 `resultCode=1` 且正文是
真数据（`sessionRegisteredCount:1`）、未知命令回 `UNSUPPORTED(15)`；**外部路径同样验过**
（这条是重点 —— 改的是生产今天在用的那条路，而它此前没有任何探针覆盖）。
证据 `platform-results/2026-10-31_T05-C/`；模块用例 **94 / 2 跳过**。

#### 5.17.1 结构

| 类型 | 位置 | 职责 | 为什么不能留在扩展里 |
|---|---|---|---|
| `compat/AdminSupport` | 接口 | 回包 + 5 个运行计数 | 两个扩展都要用；且「换引擎时这两件事同时换」，拆成两个端口会得到四份样板 |
| `AdminCommandDispatcher` | `admin`（包内） | 14 条命令表 + 分发 + 两条失败路径 | 各写一份的代价不是代码量，而是**两条路径的兜底会漂移** |
| `AdminHandler` | 抽象类 | 只依赖 engine-api 事件；回包走端口 | — |
| `AdminExtension` | 外部入口 | 只剩「外部事件 → engine-api 事件」翻译 | — |
| `EngineAdminExtension` | 自有入口 | 装能力 → 建表 → 订阅 | — |

`EngineAdminExtension.init()` 的顺序是**先装能力、再建表**（反过来的话，`init` 期间若有应答会走外部门面 → NPE）。

#### 5.17.2 两个关键判断

1. **`AdminResultCode` 换成自有那份**：`com.zyd.game.engine.handler.admin.AdminResultCode` 与外部的
   外部引擎的 `AdminResultCode` **逐值相同**（SUCCESS=1 … EXCEPTION=19，
   两边源码都核对过），所以业务侧换 import 不动线上字节。
2. **回包不走 `PbResponseSender`**：管理应答的帧里**没有 cmd 前缀**（载荷是
   `[4 字节结果码][4 字节长度][描述]`），而 `sendCmdPbResponse` 会去查「cmd → 下行消息类名」——
   管理通道根本没有那张表。

#### 5.17.3 「取不到的计数」怎么表达

`print_info` 有 5 项来自引擎，逐项核对后只有 2 项在自有引擎上有等价物：

| 项 | 外部侧 | 自有侧 | 说明 |
|---|---|---|---|
| `sessionRegisteredCount` | `SessionManager` | `TransportManager` | 语义一致 |
| `sessionCloseCount` | `SessionManager` | `TransportManager` | **待关闭积压**，不是「已关闭数」 |
| `sessionNewCount` | 硬编码 `return 0` | **无** → `-1(n/a)` | 外部侧那个 0 也是假数据 |
| `runtimeTransportUseDirectMemory` / `Max` | `PlatformDependent.usedDirectMemory()/maxDirectMemory()` | **无** → `-1(n/a)` | 这是 JVM 级 Netty 指标；自有引擎没有访问器，业务直接 import Netty 会引入未声明的直接依赖 |
| `jobWorkersLoad` | userjob worker 负载 | **无** → `n/a` | 自有引擎的任务由会话 lane 承担，没有 worker 池 |

**判据**：用 `-1`/`n/a` 而不是 `0`。0 是合法读数（「当前没有新会话」），用它表示「没有这项统计」
会让人把「没测」读成「测得 0」。控制台里负数带 `(n/a)` 后缀，因为运维不会去翻代码确认 `-1` 是什么约定。

#### 5.17.4 判据与敏感性

| 判据 | 自有引擎 | 外部引擎 |
|---|---|---|
| `print_info` 回 `resultCode=1` 且正文有 `userOnlineCount` | ✓ | ✓ |
| `sessionRegisteredCount >= 1`（这条 admin 会话自己也注册了 → 读的是实时计数不是常量） | `1` | `1` |
| 未知命令回 `UNSUPPORTED(15)` | ✓ | ✓ |
| 退出码 | 0（`OWN_ENGINE_LOGIN_OK`） | 0（`XT_ADMIN_OK`） |

敏感性（都做过 1:1 还原 + 真重编译后重跑）：
- **不装 `EngineAdminSupport`** → 探针 `Read timed out`、退出码 3，日志里
  `NPE: IServerEngine.getNewSessionCount() ... this.inner is null`（`31`）；
- **未知命令不回包** → 探针 `Read timed out`、退出码 3（`33`）；同缺陷的用例级证据是
  `AdminDispatchTest.unknownCommandRepliesUnsupported` 红（`34`）—— 这正是「GM 工具一直转圈」的现场。

#### 5.17.5 顺带补的外部侧覆盖（此前是空白）

`DevMinimalServer.startFullStack(...)` 新增 `withAdmin` 开关：打开时补上三个 admin 配置键 +
`type=1` 处理器 + `AdminExtension`。**默认关** —— 外部的 `AdminMessageHandler` 在构造期就
`Pattern.compile(getConfigValueByKey("AdminAcccessibleIPRegex"))`，缺键即 NPE，而绝大多数测试样例不需要管理通道；
默认关意味着现有测试样例的配置与线程数与改造前**逐字相同**（判据：`36-external-lifecycle-after` 仍 `LIFECYCLE_OK`）。

新增探针 `dev/XtAdminProbe` + 共用的手写客户端 `dev/AdminClient`（两个探针发同一种帧，
各写一份会让帧格式漂移，而漂移的现象是「服务端不回包」而两边日志都正常）。
帧格式是**反编译核对**的：自有 `AdminRequest_PB` 与外部 `AdminPBRequest_FromPB` 逐行相同，
`AdminResponse` 与 `AdminPBResponse_ToPB` 也逐行相同 —— 所以同一个客户端能打两个引擎。

#### 5.17.6 仍然没做的

- `AdminHandler_Shell` / `CheatUser` / `DestructControl` 等命令的**业务**本身仍依赖 userjob 或已移除的玩法系统
  （它们要么回 `UNSUPPORTED`，要么只读本地状态），不在本次范围；
- `getNewSessionCount` / 直接内存两项要么等引擎补访问器（属引擎模块），要么就一直是 `-1`；
- `B2-b2` 剩下的类型迁移（`UserService`、`MyRequestExecutor` 等）按 §5.10 排在 D 之后。

### 5.18 生产入口可切自有引擎（2026-11-02，D 步）

**结果**：生产入口能起整套服务 —— 真实登录（`userId=17000540`）、管理命令、
受控关服、基础设施逆序回收全部跑通，退出码 0；外部引擎（当时的缺省）仍是改造前那条路，逐字未改。
证据 `platform-results/2026-11-02_T05-D2/`；模块用例 **104 / 2 跳过**。

#### 5.18.1 为什么做成开关而不是直接换掉

任务书 §T05 写明「切换默认运行入口前取得确认，提供可恢复的旧部署/配置版本」。所以这里只做到
**「可切、且切了能跑」**：外部引擎（当时的缺省）/ 自有引擎，两条路径同构
（建引擎 → 挂 JVM 关闭钩子 → `start()`），差别只在「谁来驱动传输、扩展与生命周期」。
当时的 `ServerLauncherTest` 把缺省值固定在外部引擎 —— 把「改默认」变成一次必须显式改用例的动作。

**两条路径的装配差异**（最容易漏的地方）：

| | 外部引擎 | 自有引擎 |
|---|---|---|
| 引擎配置 | `msConfig.xml` 的 `<ServerObserver>` / `<ExtensionFactory>` / `<ProtocolConfig>` | 5 个 yaml，由 `-Dcom.zyd.game.engine.configPath` 指向 |
| 业务配置 | 同一份 `msConfig.xml` | **仍是那两份 XML**（`AppConfig` 读） |
| 门面 | 外部引擎的静态门面是业务的前提 | **不调**；还在碰门面的几处见 §5.18.3 |

也就是说自有引擎下「引擎配置」与「业务配置」是**两套文件**，缺任何一套都起不来。

#### 5.18.2 判据与一个「查得太早」的坑

判据（`dev/ServerLauncherProbe`，走的是生产入口而不是自己 `new` 引擎）：
`LAUNCHER_OWN` / `PORT_READY` / `LAUNCHER_LOGIN resultConst=1` / `LAUNCHER_ADMIN resultCode=1` /
`LAUNCHER_SHUTDOWN resultCode=1` / `PORT_CLOSED` / `INFRA_INIT_COMPLETED>=1` / `INFRA_DESTROY_COMPLETED>=1`。

**第一次跑是失败的**：端口一关就判 `INFRA_DESTROY_COMPLETED`，得到 0。原因不是引擎没回收，
而是关服顺序是「传输 → 扩展 → 观察者」的逆序，基础设施在端口关闭**之后**还要 2–6 秒；
更糟的是紧接着的 `System.exit` 会把正在跑的回收**截断**（日志里留下
`Unable to register Log4j shutdown hook because JVM is shutting down`）。
修法是轮询等 `completedDestroyCount() >= 1`，**不是放宽判据**。
判据一句话：**「关服后判回收」必须等，而 `System.exit` 会截断还没跑完的回收**。

#### 5.18.3 入口切换前要清掉的最后几处外部门面调用

| 位置 | 处置 |
|---|---|
| `DefineUtil.getFullPath/getFolderFullPath` | **已改**：读应用侧配置（系统属性 → `AppConfig` → `./other_conf/`），与外部侧 `PathHelper.getSystemProperty(KEY, default)` 同序。守卫 `DefineUtilPathTest` 4 条 |
| `AdminHandler_PrintInfo` 的 5 项计数 | 已改走 `AdminSupport`（§5.17） |
| `MyDestruct` | **零引用**（`AdminHandler_DestructControl` 直接用 `DestructService`），它的 `ServerEngine.instance.shutdown()` 永远不会执行 → 属 S02 的删除候选。**2026-11-18 已删**：`AdminHandler_DestructControl` 与 `DestructService` 一起删除（全仓零回调注册 = 触发后什么也不做），`MyDestruct` 也随之不存在 |
| `MySimpleStatInvokeBehavior` / `MyComplexStatInvokeBehavior` / `RuntimeStat*` / `UserJobClientMonitorPointsImpl` | 零引用或只在外部监控栈里注册 → S02 候选 |
| `AbstractRegisterJobSessionManager.getMixServerSessionMayNull`、`MyRequestExecutor`、`UserService.browFakeSession` | userjob / 假用户专属，自有引擎路径不经过 |
| `ServerEngineMonitorFacade` | 吞异常 + 一次性 WARN（有意） |

#### 5.18.4 敏感性

- **`DefineUtil` 改回外部门面** → `DefineUtilPathTest` 3/4 红（`this.inner is null`）；
  第 4 条（系统属性优先）仍绿是对的 —— 它在碰到门面之前就返回了。
- **`DEFAULT_ENGINE` 改成 `"own"`** → 当时的 `ServerLauncherTest` 3/6 红（`expected:<mixed> but was:<own>`）；
  该用例已随引擎选择参数一起删除。

#### 5.18.5 后续（已完成）

- **缺省入口已于 2026-11-16 切换**，随后外部引擎路径整体退出，入口收敛为单一引擎；
  回滚是「用旧部署」，见 `own-engine-deployment.md` §6。
- **外部入口没有专门探针**：它的方法体是改造前的原文，而那三条调用正是 `DevMinimalServer` /
  `XtLifecycleProbe` / `XtAdminProbe` 每天在跑的。
- 自有引擎的 `extension.yaml` 目前只装 user + admin 两个扩展；玩法扩展（`zz.*`）迁入时要逐个评估。

#### 5.18.6 E 第 1 片的收尾结论（2026-11-02）

「关服前把最后一个 job 跑完」这条语义的调用链
（`IRequestExecutor.addSessionCommonEventTask` → `closeJobSession` → `setWillRemoveAndSetTheLastJob`）
在本模块**零调用方** —— 它从未接线，不是迁移时丢掉的。该语义由 lane 的 FIFO +
邮箱保留 30 分钟满足，关服落库由 `UserDrainOnShutdown` 兜底。
`closeJobSession` 现在在没有 userjob 的进程里抛带处置建议的 `IllegalStateException`
（守卫 `CloseJobSessionGuardTest`），而不是让一条栈里全是 userjob 内部类的 NPE 冒出来。
详见 `archive/module-docs/mainserver/userjob-to-lane.md` §2.4。

### 5.18.7 S02 第一批清理（2026-11-02）

删掉 8 个**零外部引用**、且直接持有外部门面/外部监控类型的类：
`MyDestruct`、`RuntimeStatsReportService`(V2)、`RuntimeStatReporterJob`、`Log4j2StatHelper`、
`MySimpleStatInvokeBehavior`、`MyComplexStatInvokeBehavior`、`rmi/RMIClientGroup`；
顺带删掉 `RMIProvider` 里一条未使用的 import。用例 110/2 全绿，四条端到端探针全绿。
证据 `platform-results/2026-11-02_S02-cleanup/`（含 8 个文件的 `00-before` 快照 + SHA256）。

**判据**：大小写敏感 grep 全 `src`（含 test），排除定义文件本身后引用数必须是 0，
或只被同批要删的类引用。**只 grep 定义不算数** —— 这些类都是 `public`，看起来像对外 API（坑 85 同型）。

**没删的三类**（有引用或属对外契约）：
- `ServerEngineMonitorFacade`：`META-INF/services` 的 `IMonitorFacade` 实现，外部侧 `DbConnectorMonitor` 靠它避免 NPE；
- `MyRequestExecutor` / `UserService` 的 job 路由 / `UserJobClientMonitorPointsImpl`：取决于跨进程任务路由的决定；
- `RemoteZoneEventService` / `RemoteZoneEventRMIServiceImpl`：**对外 RMI 出口**，零本地调用方但不能按零引用删。

### 5.18.8 自有引擎的部署件（2026-11-02）

`mainserver/docs/own-engine-deployment.md`：五个 yaml 模板（真实键名）、七个 `-D`、四条启动判据、
回滚（同一份二进制 + 一个参数）、已知差异表。目的只有一个 —— **把「切默认」的成本从「一次迁移」
降到「改一行」**，这样它随时可以被拍板，而不需要先做一轮工程。

### 5.19 登录驱动与 userjob 类型解耦（2026-11-02，T06-A）

**结果**：`LocalRegisterDriver`（lane 上的注册编排）与 `UserHandler`（登录入口）
**零 `pjc5.userjob` import**；外部路径行为零变化。
`import com.legacy.game.pjc5.userjob*` 总量 **14 文件 / 33 处 → 12 文件 / 29 处**。
证据 `platform-results/2026-11-02_T06-A/`；模块用例 **112 / 2 跳过**。

**做法**：`LocalRegisterDriver` 对管理器的依赖只有三个方法，把它们抽成自有接口
`user/LoginRegisterPlan`（+ `Validation` 结果类型），`AbstractLoginRegistrar`
**同时实现**自有接口与外部的 `RegisterJobSessionManager`（三个新方法纯委托）。

| 改动 | 为什么 |
|---|---|
| `LocalRegisterDriver` 参数换成 `LoginSessionHandle` + `LoginRegisterPlan` | 驱动只该知道「校验 / 失败回调 / 注册」三件事，不该知道 userjob 的类型体系 |
| 删掉 `instanceof AbstractRegisterJobSessionManager` 的运行期检查 | 类型系统取代了它；留着只会测一个不存在的分支 |
| `UserHandler.handleLogin` 参数换成公共父类 | 两条分支的公共父类存在，就没必要让「登录入口」整体依赖外部的接口 |

**为什么不是「重写一套登录编排」**：复制一份业务逻辑到自有类，就会有**两份**取用户/顶号/回包的代码，
它们必然在某个细节上漂移（例如某一侧忘了「按值摘除」的守卫）。抽接口只加一层类型，业务主体一行未改。

**判据**：`LocalRegisterDriverTest` 的替身实现的是自有契约 —— 「自有引擎的登录链不依赖 userjob」
是**可编译的约束**，不是文档里的一句话。敏感性：删掉失败分支的 `plan.onRejected(...)` →
用例红（`14-sensitivity-no-reject.log`）。

**剩余耦合点**：
1. `LoginSessionHandle` 仍实现外部的 `AttachObject2JobSession`（外部路径需要）；
2. `UserLoginParam.registerValidate` 仍返回外部的 `BeforeRegisterValidateResult`（转换收敛在一处）。

### 5.18.9 S02 第二批清理：删掉 `expr/conditional` 整包（2026-11-02）

8 个文件删除，三条判据齐了才动手：

1. **本模块零引用**：只有包内自引 + `PackageInfoCoverageTest.PENDING` 一条（已同步删除，
   守卫的「登记表不能指向已不存在的包」正好抓这类漂移）；
2. **原版里的唯一使用者是 `zz.thing.expr.ThingExprOpProvider`**（`server/pjc5-mainserver` 实测）——
   `zz.thing` 属玩法、未迁入，所以它在迁移时就已经是孤儿；
3. **生产配置里没有任何 `random(` / `mutex(` / `minGuarantee(` / `period(` / `zonePeriod(`**。

顺带收益：`com.legacy.common.utils.eval`（外部的表达式引擎）在本模块**只被这个包用** ——
删掉之后整包不再被引用。快照在 `platform-results/2026-11-02_S02-cleanup/10-before-expr/`（含 SHA256）。

**「删后遇未知函数必须明确失败」这条仍然成立**：将来谁要接表达式，拿到的是外部表达式引擎的
「未知函数」报错，而不是 null —— 本模块不再提供一个看起来能用、实际没人注册的函数表。

### 5.18.10 三条「缺陷候选」的订正（2026-11-02）
C01 曾把三处登记为「缺陷候选」。逐条与 `server/pjc5-mainserver`（原版）比对后**全部订正为「原版即如此」**：

| 项 | 原判断 | 实测 |
|---|---|---|
| `UserMarkHandler.isAssistAccount` | 恒 `false` | **原判断正确**：`UserMarkHandler.isAssistAccount(user)` 就是 `return false;` 一行（`server/pjc5-mainserver` 同）。**订正过一次又改回来**（2026-11-02）：我先看到 `UserMarkConfig.isAssistAccount(...)` 有真实规则逻辑就写成「不是恒 false」，但那个方法**零调用方** —— 被 `UserData:200` 调的是 handler 那行占位实现。教训：**「同名方法」要看清是谁在调谁** |
| `UserService.isEnableAntiAddiction()` | 零调用、恒 false | **原版就是 `return false;`**，注释掉的实现读 `EnableAntiAddiction`，注释原话「默认不开启，目前只有版署版才要加防沉迷」→ **产品决定**。要开启时恢复注释即可（本模块那份已改读 `AppConfig`） |
| `UserService.isCheatUser()` | 零调用 → 封禁不生效 | **原版同样零调用**（只有定义）→ 原版既有行为，不是迁移丢的。封禁真实入口在 GM 侧（加 id + 立即踢人） |

**共同结论**：三处都是**原版既有的「未实现/产品关闭」状态**，不是迁移丢失。
真正的死代码是 `UserMarkConfig` / `UserMarkConfigReader` / `UserMarkDefine` 这一条（配置从未加载、
真实判定逻辑零调用），它与 `define` 包的收窄绑在一起（S02 候选）。

### 5.18.11 S02 第三批：`UserMark` 配置链 + `define` 整包（2026-11-02）

**先纠自己一个错**：§5.18.10 的第一版订正写成「`isAssistAccount` 不是恒 false，它委托 `UserMarkConfig`」——
**错的**。被 `UserData:200` 调用的是 `UserMarkHandler.isAssistAccount(user)`，它就是 `return false;` 一行
（原版同样如此）。`UserMarkConfig.isAssistAccount(...)` 有真实规则逻辑但**零调用方**。
教训：**「同名方法」要看清是谁在调谁**，否则会把「空实现」误判成「有实现但没接线」。

顺着这条线，整条配置链是闭环死代码（`UserMarkConfig` ← `UserMarkConfigReader` ← 只有注释掉的 `init()`；
`UserMarkDefine` ← `UserMarkConfig`），而 `define` 包的包外引用只有那两个类 —— 于是**一起删**：

| 删除 | 数量 |
|---|---|
| `UserMarkConfig` / `UserMarkConfigReader` / `UserMarkDefine` | 3 |
| `define` 整包（`ConfigReader`/`KeyValueConfig`/`DefineUtil`/`Define`/`ReloadUtil` 等） | 15 |
| `DefineUtilPathTest`（T05-D2 为 `DefineUtil` 写的 4 条） | 1 个用例 |

**保留**：`UserMarkHandler`（`needUpdateUserMark` 在用户加载路径上 live）+ `UserMarkDao` +
`isAssistAccount` 空实现（补了 javadoc：原版就是空实现，要真实现需要「配置来源 / 规则接入 / 判定口径」三步，
都是产品决定）。

**连带效果**：T05-D2 为 `DefineUtil` 做的「改读 `AppConfig`」随类删除而作废 ——
那处 `ServerEngine.instance.getOtherConfigPath()` 调用点从代码里彻底消失。
`PackageInfoCoverageTest.PENDING` 只剩 1 项（`rmi`）。
快照：`platform-results/2026-11-02_S02-cleanup/20-before-usermark-define/`（19 文件 + 用例，含 SHA256）。

### 5.18.12 S02 第四批：`container` 整包（2026-11-02）

4 个类 + `package-info`（`Container` / `AndContainer` / `AndContainers` / `OrContainer`）：
本模块与原版**按类名查都是零引用**。它自己的 `package-info` 写着「`user`、`expr.conditional` 都用得上」——
**两个都没用**，那句是愿望不是事实。

**顺带一条判据**：包文档里写「谁会用」时，应当写「**谁在用**」（可 grep 的类名），
否则过期之后没人能判断该删还是该留 —— 这次就是靠「按类名查引用」才敢删。

快照：`platform-results/2026-11-02_S02-cleanup/30-before-container/`。

### 5.18.13 包文档满覆盖 + 一个既有缺陷（2026-11-02）

`rmi/package-info` 补上之后，`PackageInfoCoverageTest` 输出 **`packages=23 documented=23 pending=0`**
（登记表清空）。写之前把三个类读完，得到三条此前没记录的事实：

1. **RMI 注册跟着区服生命周期走**（`registerForAllZone` 挂 `SimpleZoneListener`），
   serviceIdentifier 按 `zoneId` / `zoneUnitId` 分片 —— 不是启动时一次性 bind；
2. **生命周期是硬约束**：未初始化/已销毁时 `register`/`unregister` 抛 `IllegalStateException`
   （「区服销毁后还在回调」会响亮失败，而不是留一个解不开的绑定）；
3. `destory()` 的拼写是 `ConfigInitial` 的接口方法名，**不是笔误**（改名要连接口一起改）。

**顺带修的既有缺陷**：`RemoteZoneEventRMIServiceImpl.dispatchEvent` 的「事件类型与线程类型不匹配」分支
只设 `PARAM_ERROR` 而**没有 `return`**，紧接着的 `switch` 会做错误强转（`ClassCastException`），
客户端拿不到 `PARAM_ERROR`。原版（`server/pjc5-mainserver`）同样缺这一行。
补了 `return remoteResult;`。

**这条修复没有运行期证据**，因为 `RemoteZoneEventService.init()` 在本仓库零调用方（RPC01 结论）——
服务从未注册、该分支不可达。判据只有代码层面，所以记在 `package-info` 里而不是当成「已验证」。

## 六、这份清单的边界

- 只统计了 `com.zyd.game.mainserver.*` 与外部的 `Message`；`com.legacy.game.pjc5.*`
  （userjob、misc、DTO）是另一条链，属 T06，不在本文档范围。
- 「自有等价物」只核了**类型存在性**与**方法签名**，没有核行为差异（例如会话超时策略、
  空闲回收、序号生成规则）；这些要在第 3–5 步的实际回归里发现。
