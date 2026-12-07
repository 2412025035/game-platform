# engine 文档：待决事项

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§一、§二十·八 …）保持不变，便于原文里的交叉引用继续有效。

## 八、已知未完成 / 待决事项

1. ~~**`ThreadUsageTracker` 的口径**~~ **已于 2026-11-10 收尾（仓库侧）**：
   输出改成三行结构 —— ① `平台线程规模（这是线程数，不是并发上限）：JVM 当前平台线程 N 个…`；
   ② 每个登记组件一行；③ 指路到真正的并发读数（`ActorRuntimeMonitor.snapshot()` /
   `modulePermitSnapshot()`、`TransportManager` 的连接数与 EventLoop 线程数），并说明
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
     都必须在 `platform/**` 的源码里有调用点（1:1 敏感性验证：加一个没人用的常量 → 用例点名它）。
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
    方案、证据与落地顺序见 `platform/engine/docs/udp-session-claim.md`；本文的结论摘要与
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
    - 纯 ACK 的 flush 目前依赖 10ms 定时器（`FLUSH_AFTER_INPUT=false` 的设计见 §二十二·九），
      去掉周期性 tick 会让"只收不发"的连接把 ACK 延迟到下一次有数据要发；
    - `KcpClock.nowMs()` 是 32 位毫秒（49 天回绕），时间轮的到期比较必须统一走 `diff` ——
      直接比大小会在回绕点把"刚到期"判成"很久以前"。
    **守卫**：`KcpTickerTest`（4 条纯函数：空闲不挂、有 todo 挂 now+interval、interval 下限、回绕安全）；
    既有 `KcpTransportRoundTripTest` / `KcpAeadTransportRoundTripTest` /
    `KcpPerSessionKeyTransportRoundTripTest`（12 条）+ `KcpDeadLinkTest` 全绿。
    **剩余**：用 `windowbench` 的 KCP 场景对比"空闲 1 万连接"的 CPU 占用与 p99 RTT（本机无稳定压测条件，未做）；
    并保证 `KcpTransportRoundTripTest` / `KcpAeadTransportRoundTripTest` /
    `KcpPerSessionKeyTransportRoundTripTest` 全绿。

13. **"会话 → 引擎"全局路由索引未落地（P1-4 的部分交付，2026-12-07 记录）**：
    已交付：① **单收件人快路径**（`TransportManager.sendResponse`，请求-响应占绝大多数）；
    ② **单引擎快路径**（不分配"按引擎分组"的临时 `ArrayList`）；
    ③ **`null` 收件人在 `getData` 之前过滤**（`AbstractTransportEngine`）—— 这是一个真实的
    引用计数泄漏：`getData(n)` 按人数 retain，而发送循环跳过 `null` 槽位，被跳过的那一份
    没有任何人释放。守卫：`TransportNullRecipientTest`（1:1：关掉过滤 → `expected:<1> but was:<2>`）。
    **未交付**：`ConcurrentHashMap<sessionId, engine>` 形式的全局索引。阻塞点：
    - 需要**会话生命周期钩子**（`SessionManager.addSessionImpl` / `onSessionClosed`）；
      而 `session` 包不能反向依赖 `transport` 包（`PackageStructureTest` 禁止新增双向边），
      只能新增一个 `session` 包内的监听接口、由 `AbstractTransportEngine` 注入实现 ——
      新增了一层跨包回调，回调里还要处理"索引与真表不一致"（会话 id 会被回收重用）。
    - 收益边界：真实部署的端点数通常是 2~4，单收件人快路径已是"引擎数次 `ConcurrentHashMap` 查表"。
    **判据（落地时）**：`MultiTransportServeTest` 增加"引擎数 ≥ 5"的路由断言；
    并保证 `TransportNullRecipientTest`、`TransportManagerSendResponseTest` 全绿。
14. **P2-4 的"强类型 PB 分发"与"可选帧压缩"未落地（2026-12-07 记录）**：
    已交付：`MonotonicMsgSeqGenerator`（会话级单调递增序号，让 `WITH_SEQ` 的校验**可以真的打开**；
    它是"值必须递增"，不单独提供防重放 —— 防重放还需要两端约定会话级随机起点，见其类注释）。
    **未交付一：强类型 PB 分发**。现状是所有 CmdPb 都走 `DynamicMessage`（`protobuf-support`
    的描述符池反射构造），高频 cmd 有装箱与反射开销。落地方案（按风险从低到高）：
    ① 在 `CmdPbRequestListener` 之前加一个"按 cmd 查静态 `Parser<? extends MessageLite>`"的注册表
    （引擎实例级，默认空 → 行为与现在逐字节一致）；
    ② 命中的 cmd 走 `parser.parseFrom(bytes, off, len)`，未命中回落动态实现；
    ③ 判据：`CmdPbWireFormatTest` + `EngineWireCompatibilityTest` 在"不注册"时必须逐字节不变，
    注册后同一请求的解码结果与动态实现等价（字段值逐一相等）。
    **未交付二：帧压缩**。必须默认关闭、且关闭时**线上字节与现在完全一致**。可选方案：
    在 `MessageTypes` 之外新增一个"压缩外层"类型（不改现有 1 字节类型语义），
    由端点配置 `transportEngines[].compression` 决定是否启用；**不要**往现有帧头塞标志位
    （那会改所有客户端的解析路径，且默认关闭时也要多读一个字节）。
    判据：默认配置下 `CmdPbEndToEndRoundTripTest` / `UdpTransportRoundTripTest` 的字节断言不变。

15. **P2-3 的"内部组件去引擎耦合"只完成了最小切片（2026-12-07 记录）**：
    已交付：`NewSessionHandler` 改为只依赖 `EngineConfig`（用例 `NewSessionHandlerTest` 证明它
    可以在不 `new GameServerEngine()` 的前提下单测）。
    **未交付**：`SessionManager` / `SessionScheduler` / `AbstractInboundHandler` /
    `CmdPbMessageHandler` / `AdminMessageHandler` 仍直接持有 `GameServerEngine`。
    建议按"依赖的东西"分批抽：
    - `SessionScheduler`：只需要线程名与线程追踪（`ThreadUsageTracker` 的登记）→ 注入两个值；
    - `SessionManager`：配置只读 + 事件总线 + 指标 + 传输层路由 → 抽一个 `SessionRuntimeView`（engine 内部接口）；
    - 处理器族：`ServerContext` 已经够用，剩下的是"关会话 / 重载资源 / 读 admin 配置"三个能力，
      可各自作为窄接口注入。
    约束：`PackageStructureTest` 禁止新增跨包双向边；每抽一个就跑一次全量用例，
    **不要一次抽完**（回滚成本会很高）。