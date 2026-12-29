# engine 待决事项与历史处理记录（2026-10 ～ 2026-12）

> **归档说明（2026-12-29）**：原 `engine/docs/06-backlog.md` §八 的完整版本（含每条的实测、判据、敏感性验证与修复经过，条目号 1–16 不变）；只读历史，不作现行口径。现行精简登记见 `engine/docs/06-backlog.md`。

# engine 文档：待决事项

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§一、§二十·八 …）保持不变，便于原文里的交叉引用继续有效。
> **定位（2026-12-29 整理，LLM 先读）**：待决事项与已落地记录（按条目号查；已落地/已拍板条目保留决策记录）。

## 八、已知未完成 / 待决事项

1. ~~**`ThreadUsageTracker` 的口径**~~ **已于 2026-11-10 收尾（仓库侧）**：
   输出改成三行结构 —— ① `平台线程规模（这是线程数，不是并发上限）：JVM 当前平台线程 N 个…`；
   ② 每个登记组件一行；③ 指路到真正的并发读数（`ActorRuntimeMonitor.snapshot()` /
   `typePermitSnapshot()`、`TransportManager` 的连接数与 EventLoop 线程数），并说明
   "actor 的执行体是虚拟线程，不占平台线程"。
   读不到的 JVM 平台线程数打印"（读不到）"而不是 0（0 会被当成真实值）。
   守卫：`ThreadUsageTrackerTest`（6 条，纯函数断言措辞与条数；注入"去掉不是并发上限"→ 2 条失败）。
   **剩余**：下游 `业务服工程` 的 `MyRequestExecutor` 仍注册在这里 —— 那属于 上游工程 模块
   （本仓库不再投入），且它确实是"每请求占一个平台线程"，注册本身没错。
2. **反序列化位置变化（行为差异，需知悉）**：`AdminMessageHandler` 改为
   `MessageAsynHandler` 后，反序列化从 IO 线程移进了 lane。后果：畸形 admin 包从
   "IO 线程抛异常 → `exceptionCaught` 关会话"变成"lane 内被捕获并记日志、会话不关"，
   与 CmdPb 异步处理器一致。
3. ~~**`AdminMessageHandler.isSuperAdministrator(AdminRequest, Session)` 的 `session` 形参未使用**；
   `ConfigConst` 里另有若干常量全仓零引用。~~ **已于 2026-11-23 收尾**：
   - 形参已经不存在（方法签名只剩 `AdminRequest`）；
   - `ConfigConst` 删掉 8 个零引用常量（旧读循环 / 旧轮询状态检测的遗留：
     `MAX_READ/WRITE_TIMES_PER_SESSION_ONCE`、`TCP_REQUEST_TMP_BUFFER_SIZE`、
     `NEW_CONN_BUFFER_*`、`ADMIN_RESPONSE_BYTE_BUFFER_INIT_LENGTH`、
     `SESSION_STATE_CHECK_SCHEDULER_*`）；
   - **新增守卫** `ConfigConstNoDeadEntriesTest`：`ConfigConst` 的每个 public static 常量
     都必须在 `game-platform/**` 的源码里有调用点（1:1 敏感性验证：加一个没人用的常量 → 用例点名它）。
     注意该用例的注释里**不能写具体常量名当例子** —— 扫描会把注释也算成引用（实测踩到一次）。
   ~~`getTCPChannelWriteWorkersNum()` / `getTCPChannelWriteQueueLength()` /
   `enablePrintValidInput()` / `enablePrintDropInput()`~~ **已于 2026-10-13 删除**：
   这四个访问器**零调用点**，而对应的键（`tcpChannelWriteWorkersNum` / `tcpChannelWriteQueueLength` /
   `print.validInput` / `print.dropInput`）**就写在随包发布的 `engine.yaml` 里** ——
   又是"配了不生效"。前两个属于**已被删除**的写线程池（请求链路早已换成 actor 泳道），
   后两个属于已被 trace 级别日志取代的打印开关。
   处置：删字段 + 删访问器 + 删 `EngineConfigFile` 归属 + 删模板里的行（四处一起改，
   否则 `EngineConfigFileTest` 会失败）。**新增守卫**：`config/ConfigWiringGuardTest`
   —— "`EngineConfig` 的每个公开访问器都必须有调用点"（1:1 敏感性验证：加一个没人读的
   `getProbeUnread()` → 用例报出它）。
   ~~`getTransportEngineClassName()`~~ **已接线（2026-10-13，R2 的一半）**：过去
   `TransportManager.createTransportEngine()` **硬编码** `new TCPNettyEngine(server)`，
   配置里的 `transportEngine.className` 是**死配置**（示例写着 `WebSocketNettyEngine`，
   看起来正常但那条路径不可达）。现在按类名反射创建：未配置 → TCP（默认），
   配了 → 那个类，配错 → **启动期抛异常并报出类名与根因**（不静默回退）。
   守卫：`TransportEngineSelectionTest`（10 条，含"从 `transport.yaml` 配进去的列表真的被创建成那两个引擎、各带自己的端口"）。
   **顺带修掉一个它暴露的真实地雷**：`AttributeKey.newInstance(name)` 在 Netty 里
   **每个 JVM 每个名字只能调一次**，而 `TCPNettyEngine` 与 `WebSocketBinaryFrameHandler`
   过去都把键建在**实例**字段上、名字都叫 `"session"` —— 于是
   "同一 JVM 建第二个 TCP 引擎"抛 `'session' is already in use`（这直接推翻引擎文档里
   "重启请新建 GameServerEngine 实例"那条建议），且 TCP 与 WebSocket 无法在同一 JVM 共存
   （而"配置选 WebSocket"正是本轮才打通的）。修法：两个键改成 `static final` 且名字区分
   （`tcpSession` / `webSocketSession`）；守卫是同一条用例的第二段。
4. ~~**`SessionManager` 里两处小遗留**~~ **已于 2026-10-13 清理**：
   `removeSessionImpl` 去掉没人用的返回值（唯一调用点已持有那个 `SessionImpl`）；
   `sendResponseToSession` 里算出后未使用的 `int byteNum = byteBuf.readableBytes();` 删掉。
5. **已删除的单例门面（A2，别再加回来）**：`ServerEngine`（单例门面）、`IServerEngine`（接口）、
   `DefaultServerEngine`（适配器）三个类已删除。删的依据是"零引用"：
   `ServerEngine.instance` 全仓只有它自己的 javadoc 提到，`IServerEngine` 是**包内可见**接口，
   包外根本用不上。留着它们有两个实际坏处：
   (a) `ServerEngine.instance.setServerEngine(...)` 是一个全局可改的注入点，
   任何人一行代码就能把整个引擎的委托目标换掉；
   (b) `DefaultServerEngine.getNewSessionCount()` 硬编码 `return 0` —— 一个会撒谎的 API。
   **若将来确实需要"面向能力的窄接口"**（让扩展只依赖它用到的那几个方法，而不是整个
   `GameServerEngine`），正确做法是**先定消费方**：`Extension`、`MessageHandler`、
   `AbstractInboundHandler`、`AbstractTransportEngine`、`SessionManager`、`CmdUtil` 这些类
   各自需要什么，就从那里反推接口（大致会分成 发送响应 / 会话访问 / 配置只读 / 运行统计 / 生命周期
   五组），而不是先造一个"引擎的全部能力"接口再让所有类都依赖它。
   当前全部消费方都直接持有 `GameServerEngine`，所以这次只删死代码、不动签名。

6. **命令链在构造期装配，而配置在 `CONFIG` 阶段才绑定 —— 装配代码里读配置值会 NPE**
   （2026-10-12 实测踩到，已修）。触发：为了断 `core <-> config` 把
   `new AvoidMultipleStartup(config)` 改成按值注入，顺手写成
   `new AvoidMultipleStartup(config.getTCPSeverPort(), config.getWorkspaceConfigPath())`。
   后果：`EngineConfig.engineConfig` 只有它的 `_executeOnce()` 跑过之后才非 null，
   而 `GameServerEngine.buildLifecycle()` 在**构造函数**里执行 —— 于是
   `new GameServerEngine()` 直接抛
   `NullPointerException: Cannot invoke EngineConfigYaml.getTcpServerPort() because this.engineConfig is null`。
   **症状具有误导性**：堆栈指向 `GameServerEngine.buildLifecycle`，看起来像"命令链装配写错了"，
   而不是"读了一个还没加载的配置"；而且它只在**构造**引擎时暴露（本仓库此前全仓没有
   `new GameServerEngine()` 的调用点，所以编译与既有用例都不会发现）。
   做法：**装配代码里只传"取值器"，不传值** ——
   `new AvoidMultipleStartup(config::getTCPSeverPort, config::getWorkspaceConfigPath)`，
   取值推迟到 `_executeOnce()`（`GUARD` 排在 `CONFIG` 之后，此时配置已就绪），
   语义与"直接持有 `EngineConfig`"完全一致。
   判据：**任何在 `GameServerEngine` 构造期执行的代码都不许调用 `config.getXxx()`**；
   需要配置值的命令一律传 `Supplier`/`IntSupplier` 或在自己的 `_executeOnce()` 里取。
   守护用例：`observer/ServerObserverManagerTest` 的 4 条都要先 `new GameServerEngine()` ——
   构造期 NPE 会让它们全部报错（实测：修之前 4 条全 error）。
7. **生命周期扩展点已合并成一个（C，2026-10-12，改对外 API + 配置语义）**：
   过去有两个并列的扩展点 —— `ServerObserver`（配置化、链内钩子 `onServerInit`/`onServerDestroy`）
   与 `MixServerListener` + `MixServerListenerGroup`（代码注册、链外钩子
   `beforeServerStart`/`afterServerStop`）。现在 `ServerObserver` 是**唯一**类型，
   **四个钩子**覆盖两个时点；`MixServerListener` / `MixServerListenerGroup` /
   `DefaultServerObserver` 三个类已删除（最后一个能删是因为钩子有了空实现，"没配"就是"不登记"）。
   **改名/合并代价**：`GameServerEngine.addMixServerListener` → `addServerObserver`；
   过去按 `protected void onServerInit()` 覆写的子类仍编译通过，但**不再强制实现**。
   **顺带修掉一个老问题**：启动失败时 `beforeServerStart` 已发过、`afterServerStop` 却永不执行
   （`isRunning` 保持 false → `shutdown()` 直接返回）→ 现在 `start()` 的 catch 里也调它，成对。
   **时点表与判据**写在 `observer/ServerObserver.java` 的类注释与
   `observer/package-info.java`（唯一权威版本，本文件不重复）。
8. **两个"未配置就 NPE"的启动阻塞（2026-10-12 实测发现并修复）** ——
   它们让**任何配置都启动不了**引擎，而全仓没有任何地方 `new GameServerEngine()`，
   所以"362 条用例全绿"完全没有覆盖到这件事。**判据：用例全绿 ≠ 引擎能启动。**

   | 位置 | 触发 | 处置 |
   |---|---|---|
   | `ExtensionManager.createExtensionObserverInstance` | `extensionFactory.observer` 没配 → `Class.forName(null)` → NPE（`EXTENSION` 阶段，链回滚） | 未配置时回退 `new DefaultExtensionObserver()`（`ExtensionFactoryConfig` 的字段注释本来就写着"未配置时用默认空操作观察者"——代码与自己的文档矛盾） |
   | `AdminMessageHandler` 构造器 | `AdminAcccessibleIPRegex` **全仓无配置来源** → `Pattern.compile(null)` → NPE（`HANDLER` 阶段） | 未配齐 `admin.accessibleIpRegex`/`admin.user`/`admin.password` 时**禁用普通 admin**（回 `UNACCESSIBLE_IP` + 描述 `ADMIN_NOT_CONFIGURED`，构造期打 WARN），而不是"放开所有" |

   为什么第二个当时无法用配置绕开：处理器表由 `EMessageHandler` 枚举决定
   （`ADMIN` **一定会**被构造）。
   **2026-10-13 定稿：不放开这个口子。** 曾经试过把 `handler.yaml` 的 `clazz` 做成"真的生效"
   （内置默认表 + YAML 覆盖/追加，含"加一族不必改枚举"），**当天按"配置越少越好"回退**：
   那是"理论上能换实现"的旋钮，实际没人换，代价却是实的 ——
   覆盖内置 type 1/2/4 后，运行时的强转（`getAdminMessageHandler()` /
   `getCmdPbWithSeqMessageHandler()`）会在**取处理器时**炸，而配置面看起来完全正常。
   现在的形状：**表由代码决定**，YAML 只能覆盖 `requestMsgInputType`（windowbench 真在用）；
   `clazz` 配了不生效，但会**打 WARN 指名 type**（"配了不生效必须可见"），模板里已删掉它。
   守卫：`handler/MessageHandlerFactoryConfigTest`（5 条，含"配了 clazz 仍用内置类"）。
   **仍存在的一半**：没有"禁用某个 type"的开关，所以 `ADMIN` 一定会被构造 —— 这是刻意的，
   加 `enabled` 又是一个没人拧的旋钮。

   **第三个同类阻塞（2026-10-14，处置方向<b>相反</b>）**：CmdPb 族的 proto 资源路径
   （`com.zyd.game.engine.protoDescSetPath` / `protoMappingPath`）没配时，
   `ProtobufDescriptorPool.loadFiles(null)` → `new File(null)` → NPE（`HANDLER` 阶段），
   而且它是在 `MessageHandlerFactory` 的**反射创建**里抛的，被包成
   `InvocationTargetException` —— 那个异常的 `getMessage()` 是 **null**，控制台上只有一句
   没有内容的异常。这次的处置是**启动期失败并点名缺哪个键**（而不是"未配置也要能过"）：
   这两个路径是 CmdPb 的**前置条件**（启动脚本本来就要注入，见 windowbench 的
   `RunOwnEngineBaseline`），静默跳过会让服务端起得来、却处理不了任何 CmdPb 请求 —— 那比
   "起不来"难查得多。顺带把反射包装拆分（`createInstance` 里 catch `InvocationTargetException`
   并带上"哪个 type / 哪个处理器类 + 根因"）。
   守卫：`handler/CmdPbProtoPathRequiredTest`（3 条，见 §七）。
   **正面证据**：配齐路径之后这条链路真的能用 —— `transport/CmdPbEndToEndRoundTripTest`
   用一份自建测试样例（`CmdWireFixture`）发一条真实 CmdPb 请求并逐字节断言响应。

9. ~~**`AdminMessageHandler` 有一条硬编码凭据的 superAdmin 通道**~~ **已于 2026-10-13 修掉
   （用户拍板 fail-closed）**：
   过去 `isSuperAdministrator` 比对「旧实现的 MD5(user/password)」与**写死在源码里的两个 MD5**，
   命中即 `setSuperAdministrator(true)`，**绕过 IP 白名单与配置文件里的账号密码**，
   并且可以执行 `shutdown` / `stop` / `reload_*`。
   **更糟的是与之配套的另一半**：普通 admin 的三个键（`AdminAcccessibleIPRegex` / `AdminUser` /
   `AdminPassword`）走 `EngineConfig.getConfigValueByKey` 的字符串 switch，而那个 switch 里
   **没有这三个 case** → 永远返回 `null` → 普通 admin **永远不可用**。
   合起来是"**后门永远可用、正门永远不可用**"。
   **处置**：新增 `admin` 配置段（归 `handler.yaml`，可被同名工作区文件覆盖）：
   `accessibleIpRegex` / `user` / `password`（普通 admin）与 `superUserMd5` / `superPasswordMd5`
   （superAdmin，比对 **MD5 十六进制串**，不是明文）。**两个通道都 fail-closed**：
   没配齐 = 该通道禁用（不是"放开所有"，与普通 admin 既有判据一致）。源码里已无任何凭据。
   **守卫**：`handler/admin/AdminMessageHandlerTest`（6 条）—— 未配置 → 两通道都禁用；
   配了 → 只有完全匹配的凭据通过；只配一半 → 整条通道禁用；两通道互相独立；空串等价于没配。
   **1:1 敏感性验证**：把 `matchesSuperCredentials` 的"未配置 → false"改成"未配置 → true"
   → `unconfiguredDisablesBothChannels` 失败。
   **同批修掉**：`EngineConfig.getConfigValueByKey` / `getStringFromEngineConfig` 这对字符串 switch
   **整体删除** —— 它漏 case 不报错、不告警，只静默返回 null，是这一串缺陷的共同根因
   （漏了 `Admin*` 三个 + `Proto*` 两个）。现在配置读取点一律是类型安全 getter
   （`EngineConfigYaml` 加字段 → `EngineConfig` 加 getter → `ConfigWiringGuardTest` 守"必须有调用点"）。
   **`ProtoDescSetPath` / `ProtoMappingPath`** 也一并接线（`handler.yaml` 提供 YAML 默认值，
   同名系统属性仍优先）—— 此前它们同样恒为 null，YAML 里写了无效。
10. **IP 黑白名单曾"配了也没用"（2026-10-12 实测发现并修复）**：
    `EngineConfig` 建 `IPListConfig` 时传的是 `getConfigValueByKey("IPWhiteFile")`，
    而那个 switch 里写的是 `return null`，`EngineConfigYaml` 里也没有对应字段 ——
    于是它永远去读文件 `<工作区>/null`：**白名单/黑名单一律为空集合**，
    只在启动日志里留一条 `ip file not exist …\null` 的 WARN。
    **判据**：这是安全相关的功能静默失效（配了不生效、也不报错），属于最难查的一类。
    **处置**：新增 `EngineConfigYaml.ipWhiteFile` / `ipBlockFile`（归 `engine.yaml`，由
    `EngineConfigFileTest` 强制登记归属），`EngineConfig` 改读它们，switch 的两个 case 也改成返回字段值；
    同时让 `IPListConfig` 区分"没配"（空集合、不打日志）与"配了但文件不存在"（打 WARN）。
    **证据/用例**：`config/IPListConfigWiringTest`（2 条）—— 配了白名单时单条 IP 与**按八位组的段**
    （`192.168.1.1-3`）都命中、黑名单独立生效、没配时两个名单都为空。
    **敏感性验证 1:1**：把 `EngineConfig` 那两行改回 `getConfigValueByKey(...)` + switch 返回 `null`
    → `configuredWhiteListIsActuallyLoaded` 失败。
    **顺带踩到的语法坑**：段是**按八位组**写的，`192.168.1.1-192.168.1.3` 会被判成非法 IP
    （`split("\\.")` 出 7 段）并打 WARN —— 我第一版测试就写错了，是**测试错**不是代码错。
11. **UDP 会话认领：设计已定稿（九条决策已拍板）；四批已全部落地（2026-10-15 / 10-16 / 10-19）**：
    方案、证据与落地顺序见 `archive/module-docs/engine/udp-session-claim-2026-10-19.md`；本文的结论摘要与
    "已实现 / 还没做"的清单见 §二十·七，D5 的机制见 §二十·十。
    **已落地**：`ServerContext.completeLogin`（= §二十一 的 D9）、`UdpClaimRegistry`
    （16 字节一次性凭证 + TTL + 签发会话没了即失效）、`udp.claimTimeoutMS`（默认 5000，
    非正数启动期失败）、认领帧守卫与校验/应答（类型 101/102 在分帧之前被处置）、
    未认领会话的回收超时（D4）、**绑定与"使用前校验"（D5）**、`ListenCmdPbRequest` 的 javadoc 纠错。
    **其中两条追设计时查出的既有问题各自独立登记**：§二十·八（**伪造源地址可踢掉任意玩家的
    UDP 会话**，两条路径都能被触发，认领不缓解这一条）与 §二十一（**防线① 曾形同虚设** ——
    D9 已把置位路径补上，但业务侧"登录方法用 `Session` 签名"这条约定仍需遵守）。

    **原"还没做"的两项均已闭环（2026-10-26 核对代码后改）**：
    - **D8 的累积器改造** —— 已完成（2026-10-19，第四批）。`AbstractInboundHandler.dispatchFramesOnly`
      是"不累积"那条入口，`UdpInboundHandler` 两条丢弃路径（半截帧 / 非法长度前缀）只丢那个数据报、
      不关会话；`UdpTransportRoundTripTest`（16 条）里 3 条专守 D8 的行为。
    - **`--engine=external` 的 UDP 基准要显式给 `--claim-port`** —— 已实现并**在参数校验期失败**：
      `RunOwnEngineBaseline` 对 `usesClaim()` 的链路（udp/kcp）+ `EXTERNAL` + 没给端口直接抛
      `IllegalArgumentException` 并点名 `--claim-port`；`RunOwnEngineBaselineOptionsTest` 里
      `externalUdpWithoutClaimPortIsRejected` / `externalKcpWithoutClaimPortIsRejected` 各 1 条守住
      （该类 javadoc 记了 1:1 敏感性验证：删掉那段校验 → 第 5 条失败）。

    **为什么把这条改掉**：原措辞会让接手的人以为 D8 还要做一遍 —— 文档与代码矛盾时，
    代价是重复劳动，而不是"少读一段"。同理，原句"这三件事（认领 / D8 / D9）是独立的，
    可以分开做"已作废：**三件都已做完**，再照它排期就是白做。

12. **KCP 定时器：已从 10ms 全量扫描改为按会话按需调度（2026-12-07 落地）**：
    P1-2 已交付两项安全改动 —— ① **死链在定时器上检测**：`KcpNettyEngine.afterBind` 的每轮推进后
    检查 `isDead()`，命中就按 `KCP_DEAD_LINK` 关会话（改造前只在 `channelRead0` 里查，而"对端彻底静默"
    时根本不会进 `channelRead0`，死链会占着会话表直到空闲踢出）；② **明文入站数据报复用读缓冲**：
    `Kcp.input` 会把每个分段复制进 `KcpSegment.data`，所以省掉每个数据报一次 `new byte[readable]`
    不会改变语义。
    **落地方式**：给 vendored `Kcp` 加 `pendingOutput()`（待发/待确认/待回 ACK/窗口探测），
    `KcpTicker` 只在「有 todo」时挂 `now + kcp.interval`，没有 todo 就不挂；入站/出站后立即补挂
    （ACK 延迟不劣于改造前的 10ms 扫描，仍搭响应便车）。下面三点是落地时必须处理的约束：
    - `Kcp.check(current)` 在 `updated == 0`（没有任何待发/待确认/待 ACK）时返回 `current`，
      直接拿它当"下次到期时间"会在空闲连接上忙等（delay=0）。要落地必须先在 vendored 的
      `Kcp` 上暴露"是否有待 flush 的东西"（例如 `boolean pendingFlush()`），否则时间轮会在空闲连接上空转；
    - 纯 ACK 的 flush 目前依赖 10ms 定时器（不立刻 flush 的设计见 §二十二·九），
      去掉周期性 tick 会让"只收不发"的连接把 ACK 延迟到下一次有数据要发；
    - `KcpClock.nowMs()` 是 32 位毫秒（49 天回绕），时间轮的到期比较必须统一走 `diff` ——
      直接比大小会在回绕点把"刚到期"判成"很久以前"。
    **守卫**：`KcpTickerTest`（4 条纯函数：空闲不挂、有 todo 挂 now+interval、interval 下限、回绕安全）；
    既有 `KcpTransportRoundTripTest` / `KcpAeadTransportRoundTripTest` /
    `KcpPerSessionKeyTransportRoundTripTest`（12 条）+ `KcpDeadLinkTest` 全绿。
    **剩余判据已拆成两部分，各有覆盖（2026-12-10）**：
    - **CPU（空闲场景）**：`windowbench` 的 `pingpong/lane` 都在持续发请求、`broadcast` 是服务端推，
      **没有"只连接不发送"的模式**，所以"1 万空闲连接的 CPU"**用端到端压测测不到**。
      改用受控的元件级测量（下表）；
    - **延迟（有流量场景）**：A/B 时用 `-Dcom.zyd.game.engine.kcp.timerMode=full-scan`（默认 `scheduled`）
      把 KCP 推回改造前的"每 interval 全量 tick"，于是能做"同一份代码、同一台机器、只切一个属性"的 A/B。
      **2026-12-27 收口（P2 D7）**：结论已定，`full-scan` 分支与开关已从 `KcpNettyEngine` /
      一键脚本 `windowbench/bench/kcp-timer-ab.sh`，操作手册与**读法/局限**见
      `archive/module-docs/windowbench/06-kcp-timer-ab.md`。
      **已实测（2026-12-10，Windows 10 + WSL2 NAT，200 连接，每轮 errors=0）**：
      吞吐 A 22 414.6 / 22 268.2 vs B 23 184.9 / 21 695.3（差 0.4%，小于同臂极差）、
      p50 3 839 vs 3 839/3 967 µs、**p90/p99 四轮完全相同**（34 815 / 86 015 µs —— 该指标在当前配置下
      被量化到 KCP tick 档位，分辨不出细微差异）。→ **延迟未劣化**；"更省 CPU"由上面的元件级测量证明。
      **两条环境事实**：① 2000 连接在 WSL 上失败率 71–86%（认领 `EXPIRED` + 建连 3.2s），数据不可用，
      所以降到 200；② 本机是 **Win10 19045，`networkingMode=mirrored` 不可用**（实测回落 NAT），
      因此**绝对数值不可外推到生产**，只给相对结论。
      留底：`platform-results/2026-12-10_kcp-timer-ab/`。

    **元件级测量（CPU 侧）**：N=10 000 个空闲 `Kcp` 实例，JDK 25.0.4.1，单线程，预热 200 轮后测 10 轮取中位数。

    | 项 | 结果 |
    |---|---|
    | `Kcp.pendingOutput()` | 15–272 ns/连接 |
    | `Kcp.check(now)` | 35–217 ns/连接 |
    | 一次全量扫描（pending + check） | 中位数 **2.02 ms**，最差 4.89 ms |
    | 旧设计（100 次/秒） | 中位数 **≈202 ms CPU/秒（单核 20%）**，最差 489 ms（49%） |
    | 新设计（1 次/秒安全网） | 中位数 **≈2.0 ms CPU/秒（单核 0.2%）**，最差 0.5% |

    **前提（引用这组数必须一起说）**：① 只算 `pendingOutput`/`check` 本身，
    真实 tick 还要做 flush 与写出口，所以生产开销**只高不低**；② 单线程、无 GC 调优的合成测量，
    最差值包含 GC/JIT 抖动，所以用中位数与最差两个数一起读；③ 1 万是"空闲连接"规模，
    不能把结论外推到"1 万条都在跑业务请求"。
    **复现方式**：在 `transport.kcp` 包下建一个临时用例，`new Kcp(i)` × N（每个约 4.3 KB 组包缓冲，
    1 万个约 43 MB 堆），预热后计时"全量 pending + check"并取中位数 —— 本轮就是这么做的
    （日志 `kcp-scan-cost2.log`），没有引入新的常驻工具。

13. **"会话 → 引擎"全局路由索引：已落地（2026-12-07）**：
    已交付：① **单收件人快路径**（`TransportManager.sendResponse`，请求-响应占绝大多数）；
    ② **单引擎快路径**（不分配"按引擎分组"的临时 `ArrayList`）；
    ③ **`null` 收件人在 `getData` 之前过滤**（`AbstractTransportEngine`）—— 这是一个真实的
    引用计数泄漏：`getData(n)` 按人数 retain，而发送循环跳过 `null` 槽位，被跳过的那一份
    没有任何人释放。守卫：`TransportNullRecipientTest`（1:1：关掉过滤 → `expected:<1> but was:<2>`）；
    ④ **全局索引**：`TransportManager.ownerBySessionId`（`Integer → Owner`，`Owner` = 引擎 + **那个
    具体的会话对象**）。
    **接线方式**（原本的阻塞点是包依赖，现在按"接口放 session 包、实现由 transport 注入"解开）：
    `session.SessionOwnershipListener`（`session` 包内的接口 + `NOOP`）→
    `ISessionManager.setOwnershipListener`（`default` 空实现，兼容其它实现）→
    `SessionManager` 在 `addSessionImpl` 末尾与 `closeSession` 的成功分支末尾回调 →
    `AbstractTransportEngine` 构造期注册匿名实现，转调 `TransportManager.indexSession/unindexSession`。
    包依赖方向没变：`session` 不 import `transport`，`PackageStructureTest` 不需要新增登记边。
    **两条正确性约束**（都不是可选的）：
    - **摘索引必须按"同一个会话对象"删**：`SessionImpl` 的 id 来自静态自增计数器，会话关闭后可被
      后续会话拿到同一个值（`getRegisterTimeNS` 才是真正的区分项）。若按 key 直接 `remove`，
      **旧会话迟到的关闭通知会把新会话的索引删掉** —— 后果只是退回慢路径，但"索引是对的"这个事实就没法观察了。
      `Owner` 因此**不覆写 `equals`**，`remove(key, owner)` 退化为引用比较。
    - **命中后仍要校验一次**：`findOwner` 命中索引后调 `getSessionImpl(identifier)`（值语义：id + 注册时间），
      失败就 `remove(key, indexed)` 并落到慢路径。防的是"会话已关但监听没跑到"和"id 刚被重用"。
      慢路径扫到属主后**回写索引**（自愈），所以正常热路径不会反复走慢路径。
    **判据**：`TransportOwnerIndexTest`（3 条：索引命中、只摘同一实例、陈旧索引被清除）；
    `MultiTransportServeTest` 的端点从 3 增到 **5**（新增两个 TCP 端点 + 第 4/5 端点回包断言）；
    `TransportNullRecipientTest`、`TransportManagerSendResponseTest` 全绿。
    **敏感性验证的坑（第一版用例是假绿）**：初版 `unindexRemovesOnlyTheSameSessionInstance` 用两个
    **自然构造**的会话对比，它们的 id 必然不同，于是"按 key 删"和"按同一对象删"表现完全一样 ——
    注入缺陷后仍 3/3 全绿，等于没测。正确做法是造出 **id 重用**：匿名子类覆写 `getSessionIdKey()`
    返回同一个固定 id（`getSessionIdKey` 不是 `final`，不需要反射改 final 字段）。改成这样后注入缺陷
    立刻红：`expected same:<SessionImpl[sessionId=3 ...]> was not:<null>`。**教训**：
    "敏感性验证不过"时先在用例里找原因，别急着重写生产代码。
    **收益边界**（选型时的前提，别把它当普适结论）：真实部署端点通常是 2~4 个，改造前单收件人已经是
    "引擎数次 `ConcurrentHashMap` 查表"；索引把热路径压到**一次查表 + 一次校验**，是为端点数变多
    与"按会话关闭/查询"这类非响应路径留的余量，不是吞吐瓶颈的救命开关。
    **失效条件**：若将来会话表本身改成分片/无锁结构并支持 O(1) 按 id 定位，这层索引就只剩
    "会话在哪个引擎上"这一个信息，届时可考虑并入会话表。
14. **P2-4 的"强类型 PB 分发"判定不做、"可选帧压缩"等前置条件（2026-12-07 复核）**：
    已交付：`MonotonicMsgSeqGenerator`（会话级单调递增序号，让 `WITH_SEQ` 的校验**可以真的打开**；
    它是"值必须递增"，不单独提供防重放 —— 防重放还需要两端约定会话级随机起点，见其类注释）。
    **未交付一：强类型 PB 分发 —— 复核后判定"不做"，理由是实测与事实（2026-12-07）**：
    - **没有对象可登记**：`ProtobufMappingPool` 只给"消息全限定名"，业务消息在运行期由
      描述符池动态构造；全仓（`game-platform/` + `server/`）除 `FileDescriptorSet.parseFrom`（读 `.ds` 自身）
      之外**没有任何生成的 PB 类、也没有任何静态 `Parser`**。原方案"按 cmd 查静态
      `Parser<? extends MessageLite>`"在本仓库找不到注册对象。
    - **即使登记了也不会更快**：对外契约交给业务的是 `ProtobufMessage`（`getInt` / `putXxx` /
      `entrySet` …）。要让静态解析结果满足它，就得写一层 adapter，每次取字段仍要
      `Descriptor.findFieldByName` + `Message.getField`，与 `DynamicMessage.getField` 同级 ——
      省下的只有 builder 分配。
    - **实测成本**（26 字节消息，`test.proto.Outer` 夹具，JDK 25.0.4.1 / protobuf 3.10.0，
      单线程 200k 次 × 5 轮，预热 5 万次；数字取 5 轮区间）：
      - `ProtobufMessage.create(name, bytes, off, len)` + `getInt`：**0.27–0.56 µs/条**
        （未预热的首轮 0.4–1.2 µs，所以引用这个数必须说明"已预热"）；
      - `DynamicMessage.parseFrom(descriptor, bytes)` + `getField`：0.26–0.39 µs/条 ——
        比 `newBuilder + mergeFrom + 包装` 快约 20–30%，但那是**不可变**消息，
        而请求对象现在允许业务 `putXxx`；
      - 已构建消息上单次 `getInt`：70–106 ns。
    - **判据**：按每秒 3 000~10 000 条 CmdPb 入站计，0.3–0.6 µs/条占**单核 0.1%~0.6%**；
      为一个非瓶颈再加一条"可选解码路径"，代价是"两条路径行为可能不一致"，不划算。

    **失效条件**：若单机 CmdPb 入站速率常态超过 **5 万条/秒**（此时上表折算 ≈1.5%~3% 单核，
    且与 GC/分配叠加），应先做 baseline 压测再决定；那时的第一选择是"请求走不可变 `parseFrom` +
    只读视图"（已测有 20–30% 收益），而不是静态 Parser 注册表。
    **未交付二：帧压缩**。必须默认关闭、且关闭时**线上字节与现在完全一致**。可选方案：
    在 `MessageTypes` 之外新增一个"压缩外层"类型（不改现有 1 字节类型语义），
    由端点配置 `transportEngines[].compression` 决定是否启用；**不要**往现有帧头塞标志位
    （那会改所有客户端的解析路径，且默认关闭时也要多读一个字节）。
    判据：默认配置下 `CmdPbEndToEndRoundTripTest` / `UdpTransportRoundTripTest` 的字节断言不变。
    **前置条件（2026-12-07 复核）：这条是协议变更，不是引擎内部重构** ——
    启用压缩要求**对端也实现**（`windowbench` 的 `PbCodec` 与所有外部客户端）。
    只改服务端的结果是"开了压缩就连不上"，而默认关闭时它又完全等于没做。
    因此排期前必须先定：谁来改客户端、灰度期怎么判定"对端已支持"。
    这也是它一直没动的真实原因，不是工作量。
    **设计稿与 S1（2026-12-08 设计 / 2026-12-09 落地 S1）：`engine/docs/07-frame-compression.md`**。
    它把上面那句"必须先定"变成了三步可执行顺序
    （核心机制是**响应跟随请求**：只有收到压缩帧才压缩回包，于是"服务端先上线"不会造成连不上）：
    S1 服务端只加解压（行为零变化，可先落地）→ S2 客户端开始发压缩 → S3 服务端可选强制。
    **S1 已落地**（`MessageTypes.COMPRESSED_ENVELOPE = 103` + `transport.CompressedEnvelope` +
    `AbstractInboundHandler.processOneMessage` 的解包分支 + `EngineMetrics.onCompressedFrame`）：
    守卫是 `CompressedEnvelopeTest`（10 条，含解压炸弹/单层/声明不符/截断/损坏）与
    `CmdPbEndToEndRoundTripTest#compressedRequestIsUnwrappedAndAnswered`（真 socket：压缩请求 → 明文响应）；
    1:1 敏感性验证：关掉解包分支 → 端到端用例红（类型 103 无处理器 → 连接被关）。
    **S2 也已落地**（压测端）：`windowbench` 的 `MessageCodec.encodeMaybeCompressed(...)` + `Decoder` 的
    103 解包，默认关闭（`minBodyBytes <= 0` 时与旧路径逐字节一致）；守卫 `MessageCodecCompressionTest`（21 条，
    含线格式逐字节、头开销回落、单层/超上限/声明不符/损坏、`maybeCompress`/`unwrap` 的原数组语义）。
    **压测主循环已接上这个开关**（2026-12-10）：`--compress-min-bytes=<n>`（默认 0 = 关闭）→
    `GameServerConnection.compressionMinBodyBytes(n)` → `MessageCodec.encodeMaybeCompressed`；
    压测端回帧走 `RunOwnEngineBaseline.compressIfEnabled`（TCP/UDP/KCP 共用一份判据，认领帧永不压）；
    端到端三组对照（a 两侧全关 / b 服务端开 / c 两端全开）的判据与实测见
    `windowbench/docs/04-own-engine-baseline.md` 十一·四。
    **S3 也已落地**（服务端出站压缩）：端点配置 `transportEngines[].compression`
    （`CompressionConfig` 在 `transport.compression` 子包 —— 放根包会造出 `config <-> transport` 双向边）、
    `SessionImpl.peerSupportsCompression()` 单向锁存 + `AbstractTransportEngine.sendResponse` 的
    "单收件人 + 端点启用 + 该会话发过 103" 三条件、`ResponseFrameCompressor.worthCompressing` 回落判据。
    守卫 `ResponseFrameCompressorTest`(11) 与
    `CmdPbEndToEndRoundTripTest#compressedSessionGetsCompressedResponseAndPlainSessionDoesNot`
    （真 socket 两条连接对照，解开后与明文响应逐字节相同）。
    **解压预算两道**（2026-12-10 补齐第二道）：会话级 `SessionImpl.tryChargeInflate`（8 MB/秒）
    + **进程级 `ProcessInflateBudget`**（64 MB/秒 ≈ 单核 6.4%）。
    只有会话级时，8 MB/秒 × 125 个连接 ≈ 1 GB/秒 = 打满一个核 —— 那条完全绕得开，所以进程级是必须的。
    守卫 `CompressedFrameBudgetTest`(5) + `ProcessInflateBudgetTest`(5，含"200 会话合力只能放行 64 MB"）。
    **已知 DoS 权衡**：进程额度耗尽时所有会话都解不了压缩帧（含正常玩家）——
    这是"丢压缩请求"与"CPU 打满导致所有流量卡死"之间的取舍，已写进 `ProcessInflateBudget` 类注释。
    **解压失败处置**（2026-12-10，原 `strict` 开关的替代）：偶发丢帧 + WARN；
    **连续 10 次**按 `ILLEGAL_REQUEST` 关会话（`SessionImpl.MAX_CONSECUTIVE_DECOMPRESS_FAILURES`）。
    一次就关是错的（把偶发损坏变成掉线）；永不关也是错的（系统性 bug 时"请求永远无响应"比掉线更难发现）。
    计数在**成功时清零**，所以"偶尔坏一帧"的客户端不会被关。守卫 `DecompressFailureCountingTest`(4)。
    **`requireCompressedRequests` 仍然不做**，理由与文档最初写的不同：它不能对**所有**帧生效 ——
    心跳（3）只有 6 字节左右，压缩后按 `+5` 判据必然回落明文 → 被强制拒绝 → 心跳失败 → 玩家规律性掉线。
    正确形态只能是"只对 CmdPb 族（2/4）"，而它的收益（确保带宽收益不被忘记开压缩的客户端吃掉）
    小于"多一个能打死服务器的开关"的风险。
    **2026-12-09 晚的数据复核**（用户追问"会不会更容易崩/更慢"）：实测了压缩比与 CPU，
    据此把两个默认值改成数据支持的取值，并补了一条安全边界：
    - `level: 6 → 1`（protobuf 64 KB：level 6 多花 4.3 倍 CPU 只多 7% 压缩率；level 9 多花 26 倍换 0）；
    - `minBodyBytes: 128 → 512`（124 B 的 protobuf 是 283 ns/省下字节，510 B 是 76，差 3.7 倍）；
    - **每会话解压预算** `SessionImpl.tryChargeInflate`（8 MB/秒，在 inflate 之前按声明长度扣），
      依据：入站单帧上限 8 KB 与解压上限 1 MB 之间是 128 倍放大，inflate ~1 GB/s，单帧 1 MB 只花 ~1 ms，
      但每秒几百帧就能占满 EventLoop。守卫 `CompressedFrameBudgetTest`（5 条）。
    **"压缩比不压缩更低效"确实存在**：随机/已压缩内容压缩比 1.00x（会回落到明文，
    但 64 KB 白花 1.43 ms deflate；`minBodyBytes` 看不出熵）；protobuf 的小包则"省得少、花得多"。
    **未解决**：`minBodyBytes` 看不出熵（已压缩内容白花 deflate；64 KB 约 1.43 ms），只能在"知道自己在压什么"的前提下用。
    客户端契约见 `docs/reference/user-guide.md` 五·五 / 五·六。
    **`requireCompressedRequests` 改用指标**（2026-12-10）：`EngineMetrics.onCleartextCmdPbRequest(msgType)`
    只对 CmdPb 族（2/4）计数明文请求。行为零变化（不拒绝任何帧），所以配错也打不死端点；
    与 `onCompressedFrame` 一起读就是灰度进度（cleartext 趋于 0 = 全部升级），
    也是"压缩到底省不省"的唯一现场读数。守卫 `CleartextCmdPbMetricTest`(3 条真 socket)。
    原方案被否的硬伤：不能对所有帧生效 —— 心跳 6 字节压完必然回落明文，强制拒绝会让玩家规律性掉线。

    **压缩收益已用"真实线格式帧"实测（2026-12-10）**，不再只有裸 body 的早期数据：
    - 小 CmdPb（64 B）**0.84x 压不动**（多 5 字节头），白花 5.4 µs → 被 `minBodyBytes=512` 挡住；
    - 中 CmdPb（512 B）1.98x / 40 ns·每省下字节；大 CmdPb（4 KB）2.30x / 25.5；
    - **JSON 碾压式收益**：1 KB 13.47x / 6.7 ns；8 KB 56.11x / 1.9 ns；
    - **随机/已压缩内容 1.00x**：判据回落发明文，但 deflate 已花掉 —— 4 KB 58.8 µs、**8 KB 100.6 µs**。
      这是 `minBodyBytes` 看不出熵导致的固有白花（1% 流量 → ≈0.1% 单核；50% → 5%）。
    日志：`platform-results/2026-12-10_kcp-timer-ab/compression-yield-real-frame.log`。
    **结论**：收益几乎完全取决于载荷类型 —— JSON 部署几乎必然划算，纯小 protobuf 主路径基本无收益。
    **端到端跑不出有意义结论**（回环瓶颈是 CPU 不是带宽），所以只在元件级测，见
    `engine/docs/07-frame-compression.md` 六节的表 A。
    **怎么决定开不开、参数怎么调：`engine/docs/07-frame-compression.md` 七节**（2026-12-10 补）。
    那里把上面这些数字折算成一条**盈亏平衡带宽 `B*` = 省下的字节 / deflate 时间**，
    判据是"链路容量 C < B\*"且"利用率 ≥ 30%"，两道闸门都过才开；给了四参数的取值理由、
    三步验证与三种实测过的错法。**这一条到七节为止，不要在这里重算**（同一份数字写两处必然漂移）。
    已知缺口（**2026-12-10 已补**）：`EngineMetrics.onOutboundBytes(int bytes)` 在
    `SessionManager.sendResponseToSession` 的写出前上报整帧字节（压缩后即压缩值），
    因此"出口利用率"和"压缩省了百分之几"现在都能从指标直接算，不必只依赖网卡。
    口径（一帧一次 / 含 5 字节帧头 / 不含 TCP-KCP-AEAD 开销）写在接口 javadoc 与七·七。
    守卫 `EngineMetricsWiringTest#outboundBytesMatchWireBytes`（断言 == 客户端实收帧长，
    1:1 敏感性：把 `readableBytes()` 改成 `-5` → 红）。

15. **P2-3 的"内部组件去引擎耦合"分批推进中（2026-12-07）**：
    已交付：
    - `NewSessionHandler` 改为只依赖 `EngineConfig`（用例 `NewSessionHandlerTest` 证明它
      可以在不 `new GameServerEngine()` 的前提下单测）；
    - `SessionScheduler` 改为只依赖 `ThreadUsageTracker`（2026-12-07）。它要的东西只有
      "线程名 + 记账"两样（线程名是类常量），改造前却持着整个 `GameServerEngine`；
      用例 `SessionSchedulerTest`（2 条：启动后能跑一次性任务 / 回滚后拒绝新任务）
      直接 `new SessionScheduler(new ThreadUsageTracker())`，不拉起引擎与传输层。
      **敏感性验证**：把构造函数改回收 `GameServerEngine`，该用例连编译都过不去 ——
      这正是"不依赖引擎"这个约束的可执行形态。
    - `SessionManager` / `SessionIdlePolicy` 改为只依赖 `session.SessionRuntimeView`（2026-12-07）。
      那个视图只有四项：`getConfig()` / `getThreadTrack()` / `getEventBusProvider()` / `metrics()` ——
      它们就是 `SessionManager` 里 `server.` 的**全部**使用点（`grep 'server\.'` 只有 5 行）。
      `GameServerEngine` 直接 `implements SessionRuntimeView`（四个访问器签名本就一致），
      所以生产路径没有新增适配对象、也没有新增包依赖边（`session → config / core / api` 都已存在）。
      顺带去掉 `EventBusProvider` 那个**存了不读**的 `GameServerEngine` 字段
      （`@SuppressWarnings("unused")`，全仓零读取点），构造器改为无参。
      用例 `SessionManagerWiringTest`（4 条，全部不需要引擎）：
      会话表的**值语义**（sessionId 相同但注册时间不同必须查不到 —— id 会被回收重用）、
      归属监听在入表**之后**触发、重复 sessionId 抛异常且**不再通知一次**、`null` 监听回落 NOOP。
      **敏感性验证**（两处注入，命中不同用例）：删掉 `onSessionAdded` → 2 条红
      （`ownershipListenerSeesNewSession`、`duplicateSessionIdFailsWithoutNotifyingIndexAgain`）；
      把 `getSessionImpl` 改成只比 sessionId → `sessionTableUsesValueSemantics` 红。
      **这条用例覆盖不到什么**：`closeSession()` 会把 `SessionCloseEvent` 投进会话 actor 通道，
      需要 `ActorManager` 已登记模块，所以关闭路径仍未进入本用例 —— 它由
      `TransportOwnerIndexTest` / `MultiTransportServeTest` 守。
    - `AdminMessageHandler` 改为只依赖 `handler.admin.AdminRuntimeView`（2026-12-08，第四片）。
      视图只有五项：`getConfig()` / `getSessionCommonEventBus()` / `closeSession(...)` /
      `reloadResources()` / `shutdown()` —— 正是它 `engine.` 的全部命中。
      **为什么不让引擎 `implements` 这个视图**：`closeSession` / `reloadResources` 在引擎上是
      `getTransportManager().closeSessionAsyn(...)` / `getMessageHandlerFactory().reload()` 两段取链，
      接口照抄会把 `transport`、`handler` 的具体类型带进来，也等于往引擎门面加公开方法（`getSessionCommonEventBus()`
      之类一旦公开就是对外契约）。所以接口只声明**动作**，取链集中在静态工厂 `AdminRuntimeView.of(engine)`。
      **反射契约必须留住**：`MessageHandlerFactory.createInstance` 按
      `(byte, boolean, GameServerEngine)` 查构造器（对所有处理器统一），所以 3 参构造器保留，只做
      "把引擎包成视图"这一件事，真正的实现落在包内的 4 参构造器
      `(byte, boolean, ServerContext, AdminRuntimeView)`。
      用例 `AdminMessageHandlerTest`（原有 6 条）不再 `new GameServerEngine()`：配置仍是真的
      （临时 YAML 目录 + `config.execute()`），其余五项用假视图 + `ServerContext` 代理。
      **敏感性验证**（1:1）：把 `matchesSuperCredentials` 的 `!superAdminConfigured` 判断去掉
      （恢复 fail-open）→ `unconfiguredDisablesBothChannels`、`halfConfiguredSuperAdminIsDisabled` 红；
      还原后 6/6 绿。
    - `CmdPbMessageHandler`（及两个子类）改为只依赖注入的窄能力（2026-12-11，第五片）。
      基类原先持有 `GameServerEngine` 字段，但三个处理器里真正用到引擎的只有
      `CmdPbWithSeqMessageHandler` 的**一处**：序号不匹配时 `getTransportManager().closeSessionAsyn(...)`。
      现在字段换成一个动作 `Consumer<SessionIdentifier> closeIllegalSession`，proto 批次去重状态
      `ProtoResourceLoadState` 也改为构造参数显式注入。
      **为什么不另建接口**：能收窄的只有"关会话"这一个动作，`Consumer` 就是最窄形态；
      再包一层 `CmdRuntimeView` 只是多一个类、多一条 import，不减少任何耦合（审计时试过这条路）。
      反射契约照旧：3 参构造器 `(byte, boolean, GameServerEngine)` 保留，只在里面把
      "引擎 → 两项能力"的取链做完（一行 lambda），真正的实现落在包内 6 参构造器
      `(byte, boolean, ServerContext, CmdRequestDispatcher, ProtoResourceLoadState, Consumer<SessionIdentifier>)`
      —— 与第四片 `AdminMessageHandler` 同一手法。
      用例 `CmdPbHandlerEngineDecouplingTest`（3 条，不起引擎、不起线程、不 sleep）：
      ① 两个子类的 3 参反射入口仍能取到（`getDeclaredConstructor(byte, boolean, GameServerEngine)`）；
      ② 三个类连同基类的**整条继承链**上都没有 `GameServerEngine` 类型字段；
      ③ 6 参窄构造器能在**只有 `ServerContext` 代理**时构造成功，且注入的关闭动作真的接到了字段上。
      **敏感性验证**（两处注入，命中不同用例）：把基类引擎字段加回来 →
      `handlersDoNotRetainEngineField` 红；让子类窄构造器把 `ServerContext` 强转回引擎 →
      `narrowConstructorBuildsHandlersWithoutEngine` 红（`ClassCastException`）；还原后 3/3 绿。
      **`AbstractInboundHandler` 不做（同批审计结论）**：它的 `server.` 命中 8 处**全部**是静态方法
      入参（`dispatchFrames` / `processOneMessage`），没有实例字段可换；要收窄只能改静态方法签名，
      那会连带改 4 个传输子类（TCP / WebSocket / KCP / UDP）的调用点，UDP/KCP 的派发路径跟着变 ——
      收益为零、回归面最大，故不动。
    **约束（每一片都适用）**：`PackageStructureTest` 禁止新增**双向**跨包边（单向新增可以，但要在代码注释里说明理由）；每抽一个就跑一次全量用例，**不要一次抽完**（回滚成本会很高）。
    **为什么到此为止（2026-12-08 复核，证据）**：再往下抽需要改**处理器的构造契约**
    `(byte, boolean, GameServerEngine)` —— 它是跨模块的公开扩展点，不是内部细节：
    `game-platform/engine-demo` 原 `DemoMessageHandler` / `BenchmarkMessageHandler` 就按这个签名被
    `MessageHandlerFactory.createInstance` 反射构造（那两个示例类已于 2026-12 清理）；
    该签名是**公开反射扩展点**，`MessageHandlerFactoryConfig` 仍允许在 YAML 里按类名登记外部处理器，
    `mainserver` 侧由 `ExtensionManager` 与各 `Extension` 承担实际接线。改它 = 破坏外部实现（且失败形态是启动期
    `NoSuchMethodException`，对使用方是"升级后起不来"）。
    `MessageHandlerFactory` 自己也只有 3 处用到引擎（`getConfig().getMessageHandlerFactoryYaml()`、
    `protoResourceLoadState().beginBatch()` ×2），但把这三处抽掉**仍然**要在建处理器时传引擎 ——
    用例还是起引擎，**拿不到可验证的收益**。
    所以这条线在"不破坏公开扩展点"的前提下已经走完：`NewSessionHandler` / `SessionScheduler` /
    `SessionManager` / `AdminMessageHandler` / `CmdPbMessageHandler` 五片已收窄；
    `AbstractInboundHandler` 已审计判定不做（见上）。剩余一处 `MessageHandlerFactory` 的引擎引用
    **由反射契约决定** —— 它建处理器时必须传引擎，抽掉那 3 处用法后用例仍然要起引擎，拿不到可验证收益。
    **若将来一定要动**：先给 `MessageHandler` 加一个**新的**工厂方法/接口
    （例如 `HandlerFactory` 接口，旧构造器保留一个版本周期），再逐步迁移 —— 不要直接改签名。

16. **D5 序号体系冻结为"未接线的扩展点"（2026-12-27）**：
    `MonotonicMsgSeqGenerator` 已交付且不删除，但业务登录处**没有**接线
    `Session.setRqstSeqGenerator` / `setRspnSeqGenerator`，响应序号协议也未启用。
    按 `archive/plans/done/engine-hot-path-gc-and-simplification-plan-2026-12-26.md` 的决策，
    本轮冻结为"未接线的扩展点"，不改协议、不动两端约定；将来若要真正启用序号校验，
    需先完成业务登录接线与客户端协议约定，再单独排期。
