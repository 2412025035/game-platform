# engine 文档 §二十（intro–二十·六）：UDP 会话模型、分帧与踩坑

> **来源（2026-12-29 重组）**：原 `engine/docs/03-config-and-transport.md` §二十 intro 与 §二十·一–§二十·六，正文原样迁移，小节号沿用。
> 入口与目录见 `engine/docs/03-config-and-transport.md`；跨文件引用仍按原小节号在入口目录里定位。

## 二十、UDP（裸 UDP）：会话模型、分帧约定与三个"改错不报错"的点（2026-10-15）

**触发条件**：改 `transport/udp` 包、改 `TransportEndpoint` / `TransportManager` 的端点装配、
或准备在 UDP 上叠 KCP / AEAD。

### 二十·一、配置形状（`transport.yaml` 的一个端点）
```yaml
transportEngines:
  - className: "com.zyd.game.engine.transport.udp.UdpNettyEngine"
    port: 61236
    udp:
      maxDatagramBytes: 1400      # 不写 = 自动 = 4 + engine.yaml 的 tcpInByteNumLimit
      claimTimeoutMS: 5000        # 不写 = 5000；「登录后必须在多久内完成 UDP 认领」
```

- **`udp` 块只对 UDP 端点有意义**：配在 TCP / WebSocket 端点上 → **启动期失败**并指名第几项 +
  两个类名。判据：两个端点的配置形状一模一样（都是 `className` + `port` + 一个可选块），
  静默忽略就是本仓库反复强调的"配了不生效"。
- **`tls` 块只对 TCP / WebSocket 端点有意义**：配在 UDP 端点上 → **启动期失败**（见 §十九·四 第 4 条）。
  **这一条比上一条更危险**：`udp` 块被忽略只是"参数没生效"，而 `tls` 块被忽略是
  "**以为加密、其实明文**"。
- **`tcpServerPort` 在配了 `transportEngines` 之后不生效 → 启动期告警**（2026-10-19 加）。
  判据与做法：`TransportManager.describeUnusedTcpServerPort(...)` 是**纯函数**（返回提示文本或
  `null`），由 `createTransportEngines` 在解析到端点列表后调一次并 `WARN`。
  **为什么只告警不失败**：它可能只是模板/基准配置里的占位值，而"因为一个不生效的键拒绝启动"
  会让升级变成一次事故。**判据一句话**：**会改变行为的东西失败，不会改变行为的东西告警**
  （对照：`tls` 配在 UDP 上会退回明文 → 失败）。
  <br>**与"未知键 → 启动失败"（§三，2026-10-26）的区别**：这里 `tcpServerPort` 是<b>已知键</b>，
  只是被 `transportEngines` 抢了生效权；§三 管的是"这个键根本没人读"。前者是"两个合法配置打架"，
  按上面的判据告警；后者是配置错误，直接失败。
- **`maxDatagramBytes` 小于自动值 → 启动期失败**（点名 `udp.maxDatagramBytes` 与 `tcpInByteNumLimit`）。
  自动值 = `4 + tcpInByteNumLimit`（一个合法最大帧的形状是 `[4字节长度][1字节类型][消息体]`）。
- **自动值跟着 `tcpInByteNumLimit` 走，而随包模板里那个键是 65536** → "自动"等于每次读分配 64KB。
  公网部署应显式配到接近路径 MTU（1200~1400）。这是"不截断"与"不浪费"的取舍，
  校验只挡住"会截断"的那一侧（那侧是静默失败，必须挡）。
- **`claimTimeoutMS` 非正数 → 启动期失败**（点名端点与这个键）：它同时是"认领凭证的有效期"与
  "未认领会话的回收超时"，静默按 5000 跑会让这条安全参数看起来生效了、实际宽了 5 秒。
  **它的读取点是 `TransportManager.createUdpClaimRegistry`（引擎级，取所有 UDP 端点的最小值）** ——
  判据是"凭证活得比未认领会话的窗口更久没有意义"。见 §二十·七。
- **`tls` 块不能配在 UDP 端点上 → 启动期失败**（2026-10-19）：TLS 只在 TCP/WS 上生效
  （`NettyDatagramTransportEngine` 从不插 `SslHandler`），配在这里就是"以为加密、其实明文"。
  详见 §十九·四 第 4 条。
- **嵌套键不登记进 `EngineConfigFile`**：归属随顶层键 `transportEngines` 走（与 `tls` 同一规则），
  所以 `EngineConfigFileTest` 不用改（实测）。

### 二十·二、会话模型（与 TCP 的根本差别）

- **一个对端地址 = 一个会话**，一条 `DatagramChannel` 服务**全部**对端 →
  `UdpSessionManager` 维护 `InetSocketAddress → UdpSessionImpl`（`SessionManager` 那张表按
  `sessionIdKey` 索引，UDP 的入站数据报只带源地址，所以多这一张）。
- **`UdpSessionImpl.closeTransport()` 必须什么都不做**（返回已完成的 future）。真去关 Channel 会把
  同一端点上所有玩家一起断掉，现象是"随机掉线"。
- **会话回收复用 TCP 那套空闲检测**（`session.idleStartTimeS` / `idleKickoutTimeS`），
  没有 UDP 专属配置键：裸 UDP 没有"断开"信号，会话消失只发生在关闭路径上。
- **`onSessionClosed` 必须是条件删除 `remove(key, value)`**：无条件 `remove(key)` 会把同一地址
  刚建好的**新**会话一起删掉（现象：重连后每个数据报都建新会话，会话表里同一地址堆多个）。
- **IP 由构造参数显式传入**，不能走 `ChannelIpHelper`（那是 Channel 的**本地**地址 = 服务器自己），
  否则 IP 白/黑名单与每 IP 限流全部形同虚设，且不报错。
- **复用 `checkSession`**：UDP 的"连接数"= 当前有会话的对端地址数；被拒时丢弃该数据报
  （UDP 没有"拒绝连接"能回给对端）。`openSession` 先占位再检查，被拒就撤回占位 → 不漏计数。

### 二十·三、分帧约定：一个数据报必须落在帧边界上，且**不跨数据报累积**（2026-10-19 改）

一个数据报可以装 1..N 条**完整**帧；`AbstractInboundHandler.dispatchFramesOnly(...)` 返回的
"剩下没能成帧的字节数"就是判据（`0` = 帧对齐，`> 0` = 半截帧）。半截帧 / 长度前缀非法 →
**丢弃这个数据报 + 计数**（`UdpSessionManager.droppedMalformedDatagrams()`），
**不关会话**。

**为什么不能像 TCP 那样等下一个数据报补齐**：裸 UDP 会丢包，丢一个数据报会让之后所有字节错位，
现象是"偶发解析出乱七八糟的消息"而不是报错。所以客户端必须保证"一条消息不跨数据报"。

**为什么"不关会话"是安全要求而不是宽容**（D8，见 §二十·八）：UDP 的会话由**源地址**决定、
源地址**可以伪造** —— 所以"一条坏数据报 → 关会话"就等于**任何人一条包就能踢掉任意在线玩家**。
改成"累积器就是数据报本身"之后，坏字节不跨数据报留存，"丢弃这个数据报"就是完整的处置
（会话没有任何残留状态），于是两条踢人路径同时消失。

**两条入口，一个实现**：`AbstractInboundHandler` 里 `feedAndDispatch`（喂进会话级累积器 →
TCP/WS）与 `dispatchFramesOnly`（wrap 数据报本身 → UDP）都调同一个私有 `dispatchFrames`，
所以"什么算一帧、长度非法怎么判、帧怎么交给处理器"只有一份。

### 二十·四、三个坑（都实测踩到 / 都是"改错不报错"）

1. **接收缓冲必须显式设**（`FixedRecvByteBufAllocator(maxDatagramBytes)`）：
   Netty 的 `DatagramChannel` 默认只收 **2048** 字节，超出部分被内核**静默截断**、Netty 不报错。
   表现不是"报错"，而是"发大消息的对端被当成半截帧**丢弃**"（D8 之前是"被关掉"），
   排查方向会跑到分帧逻辑上去。
2. **`DatagramChannel` 不是 `ServerChannel`**：`ServerBootstrap.bind()` 必然失败。
   所以"怎么绑"抽成 `AbstractTransportEngine#bind(...)` 的两个实现
   （`NettyServerTransportEngine` / `NettyDatagramTransportEngine`），共享 event loop 的
   引用计数仍**只有一份**（在 `AbstractTransportEngine._executeOnce`）。
   UDP 只用 worker 组（没有 accept 阶段），boss 组对它无用。
   **`NettyDatagramTransportEngine` 为什么在 `transport` 包而不是 `transport.udp`**：
   `TransportEventLoopGroups` 是包内可见类型，`transport.udp` 里的子类连类型名都写不出来
   （实测 javac：`在不可访问的类或接口中定义`），所以"怎么绑"这条实现必须留在 `transport` 包。
3. **`closeSessionAsync` 是异步的，"正在关闭"这一段不能把会话交出去**（本轮新踩到，已修）：
   它**立刻**置 `willClose`，但摘表要等会话处理任务的下一轮（**最长 500ms**，
   `SESSION_PROCESS_TASK_SCHEDULER_PERIOD_MS`）。只看 `isClosed()` 的话，对端在这段窗口里
   重发同一个数据报会被交给那条已 `willClose` 的会话 —— **D8 之前**还会喂进那个已经错位的累积器
   （半截帧场景）或喂进已 `release()` 的累积器（`IllegalReferenceCountException`，
   报错指向 Netty 引用计数，看不出是会话表没清理）。**D8 之后**累积器不再跨数据报留存，
   那条"喂进错位累积器"的路径已经不存在，但"把正在关闭的会话交出去"仍然是错的
   （它的 `inByteBuffer` 会在关闭时被 `release()`，喂进去同样是引用计数异常）。
   修法：`UdpSessionManager.isUsable` = `!isClosed() && !isWillClose()`；
   `openSession` 遇到"不可用的占位者"用 `replace(key, expected, new)` **条件替换**
   （无条件 `put` 会踩到别处刚建好的新会话）。

### 二十·五、守卫与敏感性验证（1:1，全部实测）

| 用例 | 条数 | 注入的缺陷 | 结果 |
|---|---|---|---|
| `transport/udp/UdpTransportRoundTripTest` | 9 | 去掉 `FixedRecvByteBufAllocator` | `datagramLargerThan2048BytesIsNotTruncated` 失败（收包超时） |
| 同上 | | `UdpSessionImpl.closeTransport()` → `channel.close()` | `twoDifferentPeersGetTwoSessions` 失败（关一个会话把端点关掉） |
| 同上 | | `isUsable` 去掉 `isWillClose` 一半 | `aSessionThatIsClosingIsNeverHandedOutAgain` 失败（`expected null, but was:<UdpSessionImpl[...]>`） |
| 同上 | | `onSessionClosed` 改无条件 `remove(key)` | 同上最后两条断言失败（`expected same:<sessionId=2> but was:<null>`） |
| `transport/TransportEngineSelectionTest` | +2（共 13） | `TransportManager` 不把 `entry.getUdp()` 传进端点 | `udpMaxDatagramBytesIsWiredIntoTheEngine` 失败（4099 本该被拒却通过） |
| `transport/MultiTransportServeTest` | 1（三条传输共存） | 共享组改成"每引擎一组"（§十八 的注入，本轮未重跑） | 三条 `assertSame` 失败 |
| `transport/udp/UdpTransportRoundTripTest` | 9 | 去掉 `UdpInboundHandler` 里"窥探类型并丢弃认领帧"那段守卫 | `aClaimFrameIsDroppedInsteadOfClosingTheSession` 失败（类型 101 落到处理器表 → 抛 `IllegalRequestTypeException` → 会话被关） |
| 同上 | | `GameServerEngine.completeLogin` 去掉 `session.setValidated()` | `completeLoginValidatesTheSessionAndIssuesAClaimableTicket` 失败 |
| `transport/udp/UdpClaimRegistryTest` | 12 | `Ticket.used` 的 `compareAndSet` 改成"先读再写" | `onlyOneOfManyConcurrentClaimsOfTheSameTokenSucceeds` 失败（多个线程同时读到 false，于是都拿到 `OK`） |
| 同上 | 15 | `claim` 去掉"签发会话还在不在"的判据 | `aTicketWhoseReliableSessionIsGoneIsRejectedWithExpired` 失败（`expected:<EXPIRED> but was:<OK>`） |
| `transport/udp/UdpSessionBindingTest` | 5 | `UdpSessionManager.onReliableSessionClosed` 去掉 `@Subscribe` | `reliableSessionClosingClosesTheBoundUdpSession` 失败（`awaitClosed("绑定它的 UDP 会话")` 超时） |
| 同上 | | `UdpInboundHandler` 里"归属不在 → 丢包 + 关会话"改成 `if (false)` | `businessDatagramIsDroppedWhenTheEventHasNotRunYet` 失败（收到 5 字节心跳响应） |
| 同上 | | `TransportManager.wireClaimLiveness` 不接线 | `aTicketIssuedByAClosedReliableSessionCanNoLongerBeClaimed` 失败（`expected:<2> but was:<0>`） |
| 同上 | | `UdpSessionManager.bindToReliableSession` 去掉"先摘旧键" | `rebindingToANewReliableSessionKeepsTheSessionUsable` 失败 |
| `transport/UdpClaimWiringTest` | 7 | `createUdpClaimRegistry` 改成"总是 new 一个" | `tcpOnlyEngineHasNoClaimRegistry` 失败 |
| 同上 | | `resolveClaimTimeoutMS` 里非正数不再抛（回落默认值） | `nonPositiveClaimTimeoutIsRejectedAtStartup` 失败 |
| `transport/udp/UdpTransportRoundTripTest` | 16 | **D8**：`dispatchFramesOnly` 换回 `feedAndDispatch`（跨数据报累积） | `aPartialDatagramIsDroppedWithoutClosingTheSession` 失败（半截帧吞掉下一个完整帧 → 收包超时） |
| 同上 | | **D8**：再加回"半截帧 → `closeSessionAsync(UDP_PARTIAL_DATAGRAM)`"（= 还原旧实现整对行为） | `forgedBadBytesCannotTakeDownTheVictimSession` 失败（会话被第一条坏包关掉） |
| 同上 | | **D8**：catch 改回 `closeSessionAsync(READ_EXCEPTION)` | `anIllegalLengthPrefixIsDroppedWithoutClosingTheSession` 失败 |
| 同上 | | **D8 的假通过陷阱**：只还原累积器、**不**还原"关会话" | `forgedBadBytes...` **通过**（脏字节恰好拼出一个"合法"帧）—— 所以做这条验证必须还原整对行为 |

**写这类用例的两个硬要求**（本轮踩到，不加就会"假通过"）：

- **必须等异步关闭真正完成**再断言"关掉之后端点还能不能服务"：`closeSessionAsync` 是异步的，
  不等就是"关之前测的"，注入"关会话误关共享 Channel"照样通过。用例里用 `awaitClosed(...)`
  （轮询 `isClosed()`，上限 5s）。
- **客户端要显式绑 `127.0.0.1`**：服务端按数据报的**源地址**索引会话，而通配绑定的 socket
  用 `getLocalSocketAddress()` 拿到的是 `0.0.0.0:port`，与内核按路由选出的源地址不是同一个地址，
  于是按 peer 查会话恒为 `null`（用例会以"第一个数据报必须建出会话"失败）。

### 二十·六、已知边界（别高估）

- **吞吐天花板 = 一个 EventLoop 线程**（2026-10-15 实测，windowbench 的 `--transport=udp`）：
  一条 DatagramChannel 固定绑在**一个** EventLoop 线程上（Netty 的保证），所以一个 UDP 端点的
  全部入站处理与响应写出都在那一个线程里 —— 32 / 64 个对端也挤在同一个线程。
  实测（回环、心跳、载荷 64B、每档 2s 预热 + 10s × 3 次重复）：单连接 22k 往返/秒（p50 40us，
  与 TCP 的 25k / 36us 基本持平）；32 连接 **45.8k 到顶**（p50 700us）；
  64 连接 **不涨反降 44.6k**（p50 1 407us）—— 而 TCP 靠 4 个 worker 线程到 187k。
  **判据**：45k ≈ 187k ÷ 4 个 worker = 47k。**要更高吞吐只能加端点**（多端口；将来可用
  `SO_REUSEPORT` 把多条 DatagramChannel 绑同一端口）。数字与读法只写在 windowbench 的
  `copilot-instructions.md` §十一·二，这里只登记结论。
- **丢包下的行为（实测，见 windowbench 的 `copilot-instructions.md` §十一·三）**：
  串行"一请求一响应"的客户端在 5% 丢包下吞吐会掉**两个数量级**（实测 45 796 → 89 往返/秒）——
  因为无重传 → 每次丢包要**等满客户端的超时**（3s）。**这不是引擎慢**，而是"无重传"在
  串行模型下的必然结果。真实用途（帧同步 / 状态同步）是"不等响应、按帧继续发"，
  所以**评估 UDP 端点的容量必须用那个模型**（见同处 §十一·三）。
- **无可靠性**：不重传、不排序、无拥塞控制，也没有 KCP 那层（可靠有序的帧同步用
  `transport.kcp.KcpNettyEngine`，是另一条独立端点，见 §二十二）。
- **不抗源地址伪造**：会话由源地址决定，伪造源地址可以占会话表（将来加握手/AEAD 才谈得上缓解）。
  **"伪造源地址还能踢掉任意玩家的会话"这条已在 D8 修掉**（2026-10-19，见 §二十·八）：
  UDP 的累积器改成数据报本身，坏数据报只丢它自己、**不关会话**。
  认领落地后又改善了另一件事：伪造者只能占"**未认领**会话"，占不到别人的**身份**
  （§二十·七 / §二十·十）。**仍然存在的是"占会话表"本身** —— 那是无连接本性，
  缓解是短 `claimTimeoutMS` + 连接数上限。
- **被拒绝的对端每个数据报都会重新走一次 `checkSession`**，于是 `NewSessionHandler` 的 WARN
  按数据报频率重复（TCP 上同一个问题表现为"每次重连一条"）。要治就加"带 TTL 且容量有上限"的
  缓存（不能只加 TTL：伪造源地址的洪泛会让表无限增长）。
- **浏览器连不上**：H5 的实时通道只能走 WebSocket（`wss`）；浏览器侧唯一的 UDP 是
  WebTransport/QUIC（未开工）。
- **加密默认关闭**：裸 UDP 是明文；将来的 AEAD over KCP 同样默认关闭（全仓约定）。
- **每个用例起一个引擎约 4 秒**（共享 event loop 组的关闭静默期），与 TCP 侧同价 ——
  不是 UDP 引入的：`BindAddressTest` 里那条单引擎用例同样是 4.4s（实测）。
