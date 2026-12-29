# engine 文档 §二十·七–§二十·十：UDP 会话认领（D1–D9）

> **来源（2026-12-29 重组）**：原 `engine/docs/03-config-and-transport.md` §二十·七–§二十·十，正文原样迁移，小节号沿用。
> 入口与目录见 `engine/docs/03-config-and-transport.md`；跨文件引用仍按原小节号在入口目录里定位。

### 二十·七、会话认领：**D1–D9 全部落地**（2026-10-16 接线，2026-10-19 补完 D8）

**触发条件**：准备让 UDP 承载"用户操作的状态同步 / 帧同步"（可靠操作如充值、任务领取仍走 TCP/WS），
或准备给 UDP 会话做鉴权时。

**设计方案（定稿）在 `archive/module-docs/engine/udp-session-claim-2026-10-19.md`** —— 本文只登记结论与现状：

- **缺的不是"验证概念"，而是"置位路径"**：`Session.setValidated()` / `isValidated()` **早就存在**；
  两道防线**已在**——① `CmdPbRequestListener` 拒绝未验证会话的业务请求；
  ② `SessionIdlePolicy` 的 `VALIDATE_TIMEOUT` 自动回收未验证会话。
  唯一的置位点是 admin 通道登录（`AdminMessageHandler:121`），而 UDP 会话是**另一个对象** →
  永远不被置位。所以认领机制只需给 UDP 会话一条安全的置位路径。
- **协议形状（两步）**：可靠通道登录响应里带凭证 → UDP **首包**认领
  （`[4字节长度][UDP_CLAIM=101][1字节版本][16字节 token]` = 正好 22 字节、**独占一个数据报**）；
  应答 `[4][UDP_CLAIM_ACK=102][结果码]` = 6 字节（**必须小于认领帧 → 负放大**）。
- **九条决策**（D1–D9）的结论、证据与理由都在那份文档的 §7；其中 **D8 / D9 是追这份设计时查出的、
  独立于认领的既有问题**，分别登记在 §二十·八 与 §二十一。

**本轮（2026-10-15）已实现的部分**（有代码、有用例、有 1:1 敏感性验证）：

| 已实现 | 位置 | 守它的用例 |
|---|---|---|
| 协议常量 `UDP_CLAIM=101` / `UDP_CLAIM_ACK=102`（内部段，**不进** `EMessageHandler` 那张表） | `MessageTypes` | `UdpClaimRegistryTest.claimFrameShapeIs...` |
| **登录上报**：`ServerContext.completeLogin(SessionIdentifier)` → 置已验证 + 签发凭证（未配 UDP 返回 `null`） | `GameServerEngine.completeLogin` | `UdpTransportRoundTripTest.completeLoginValidates...`、`UdpClaimWiringTest.completeLoginWithout...` |
| **凭证登记表**：16 字节随机、一次性（CAS）、短时效、按签发会话归属、超阈值扫过期 | `UdpClaimRegistry`（新） | `UdpClaimRegistryTest`（12 条） |
| **`udp.claimTimeoutMS`**（默认 5000，非正数启动期失败）；登记表 TTL 取所有 UDP 端点最小值 | `UdpConfig` / `UdpNettyEngine.resolveClaimTimeoutMS` / `TransportManager.createUdpClaimRegistry` | `UdpClaimWiringTest`（7 条） |
| **认领帧守卫**：类型 101/102 的数据报在通用分帧**之前**被识别并丢弃 | `UdpInboundHandler.peekMessageType` | `UdpTransportRoundTripTest`（第一批时的那条已被第二批的"校验与应答"取代） |
| **`ListenCmdPbRequest` 的 javadoc 纠错**（两种签名 + 各自含义） | `engine-api` | 见 §二十一 |

**第二批（2026-10-16）已实现的部分**：

| 已实现 | 位置 | 守它的用例 |
|---|---|---|
| **认领帧/应答帧的字节形状集中在协议层**（`isClaimType` / `isClaimFrame` / `tokenOf` / `versionOf` / `ackFrame` / `resultCode`）；`VERSION=1`、`ACK_FRAME_BYTES=6` | `UdpClaimProtocol`（新，`transport.udp`） | `UdpClaimProtocolTest`（9 条，纯逻辑） |
| **认领的校验与应答**：形状不对 → 丢弃不关会话；版本 != 1 → `BAD_VERSION`（**不消费凭证**）；否则调 `UdpClaimRegistry.claim` → 成功则 `setValidated()` + 记录归属 + 回 `OK`，失败只回结果码 | `UdpInboundHandler.handleClaimDatagram` / `replyClaimResult` | `UdpTransportRoundTripTest`（6 条：成功 / `BAD_TOKEN` / `ALREADY_USED` / `BAD_VERSION` / 形状不对 / 未认领被丢） |
| **未认领会话的业务消息整包丢弃**（不喂累积器、不进 actor、**不回应答**、**不关会话**）+ 计数（`droppedUnclaimedDatagrams()`）+ 每会话只打第一条 WARN | `UdpInboundHandler.channelRead0` / `UdpSessionManager.recordDroppedUnclaimedDatagram` / `UdpSessionImpl.markUnclaimedDropReported` | `UdpTransportRoundTripTest.businessDatagramOnAnUnclaimedSessionIsDropped` |
| **归属记在会话上**（D5 的输入）：`UdpSessionImpl.claimedReliableSession`（**会话对象本身**，不是 id）+ 访问器 | `UdpSessionImpl` | 同上（成功那条断言归属 = 签发凭证的那条会话） |
| **D4：未认领会话按 `udp.claimTimeoutMS` 回收**，且**逐端点生效**（同引擎的 TCP 仍按 `session.validateTimeoutMS`） | `SessionManager.validateTimeoutMS()`（新钩子）/ `UdpSessionManager` 覆写 / `UdpNettyEngine` 构造传值 | `UdpUnclaimedSessionReclaimTest`（2 条：回收 + 已认领不被回收） |

**第三批（2026-10-16，D5）已实现的部分**（详细机制与理由见 **§二十·十**）：

| 已实现 | 位置 | 守它的用例 |
|---|---|---|
| **签发会话关闭 → 票失效**：`claim` 现判"签发它的会话还在不在"，不在了回 `EXPIRED` 并摘表 | `UdpClaimRegistry.claim` / `setReliableSessionLiveness` | `UdpClaimRegistryTest`（3 条新增）+ `UdpSessionBindingTest.aTicketIssuedByAClosedReliableSessionCanNoLongerBeClaimed` |
| **判据注入**（唯一一处接线）：`getSession(identifier) != null` | `TransportManager.wireClaimLiveness` | 同上（不接线 → 认领成功，用例失败） |
| **事件路径**：订阅 `SessionCloseEvent` → 连带关掉绑定它的 UDP 会话（`RELIABLE_SESSION_CLOSED`） | `UdpSessionManager.onReliableSessionClosed`（`@Subscribe`，在 `_executeOnce` 里注册） | `UdpSessionBindingTest.reliableSessionClosingClosesTheBoundUdpSession` |
| **使用前校验**（不变量兜底）：已认领会话的业务数据报先查归属还在不在 → 丢包 + 计数（`droppedOrphanedDatagrams()`）+ 关会话 | `UdpInboundHandler.isReliableSessionAlive` | `UdpSessionBindingTest.businessDatagramIsDroppedWhenTheEventHasNotRunYet` |
| **反向索引**（可靠会话 id → 本端点的 UDP 会话）+ 改绑时先摘旧键 + `onSessionClosed` 清索引 | `UdpSessionManager` | `UdpSessionBindingTest`（改绑那条 + 不做反向那条） |
| **新的关闭原因** `RELIABLE_SESSION_CLOSED` | `SessionCloseReason`（engine-api） | 上面两条（日志/事件里能看出"为什么关"） |

**"未认领会话只放行认领帧"这条规则是严格的（连心跳也丢）**，这是刻意的：认领是 UDP 的
**唯一入口**，一个规则无例外。理由：若放行心跳，"忘了认领"的失败模式会变成
"**心跳正常、业务全被丢**"—— 那比"什么都不通"难查得多。
**代价是实的**：所有"用 UDP 但没认领"的代码（基准 + 三处用例）都必须同批改成认领。

**原"还没做"的两项均已闭环**（2026-10-26 核对代码后改）：
① ~~D8 的累积器改造~~ ✅ **已完成（2026-10-19，见 §二十·八）**；
② ~~**D7 的另一半**：`--engine=external` 的 UDP 基准需要 `--claim-port`~~ ✅ **已实现**
（`RunOwnEngineBaseline` 对 udp/kcp + `EXTERNAL` 且未给端口直接抛参数错误并点名 `--claim-port`，
`RunOwnEngineBaselineOptionsTest` 里 udp / kcp 各 1 条守住）。

**D5 带来的连带约束（改测试/工具前必读）**：票必须绑到引擎里**真实存在**的会话上 ——
"编造一个 `SessionIdentifier` 去领票"现在会拿到 `EXPIRED`（登记表会拿绑定去问
"这条可靠会话还在不在"），就算硬写进去，那条 UDP 会话的**第一个业务数据报**也会被丢弃并关掉。
windowbench 的 `client/UdpTransportTest.claim(...)` 已改成"先发一个形状不完整的数据报把服务端
会话建出来、拿它的句柄去领票"（见 windowbench 文档 §十一·二·一）。

### 二十·八、**伪造源地址可以踢掉任意玩家的 UDP 会话**（2026-10-15 新发现，**已于 2026-10-19 修掉**）

**触发条件**：UDP 端点对外服务、且攻击者能伪造源地址（UDP 不需要握手，**离路伪造就够**，
不用看到任何响应）。

**两条路径都能被触发**：

| # | 路径 | 位置 |
|---|---|---|
| ① | 伪造源地址发一个**帧长非法**的数据报 → `IllegalInByteNumException` → catch 里关会话 | `AbstractInboundHandler:142` 抛 → `UdpInboundHandler:75` |
| ② | 伪造源地址发任意数据报 → **污染受害者的累积器** → 受害者**下一个合法**数据报变成"半截帧" → 关会话 | `AbstractInboundHandler:137` → `UdpInboundHandler:83` |

**后果**：一条坏数据报（或几个字节）就能把任意在线玩家的 UDP 会话踢掉，而受害者与攻击者
都看不到明显异常。**认领机制不缓解这一条**（它发生在认领之前/之外）。

**✅ 已修（2026-10-19，D8 选项 ②）**：**UDP 的"累积器"就是数据报本身** ——
`AbstractInboundHandler.dispatchFramesOnly` 用 `new MyByteBuffer(packet.content())` 零拷贝 wrap，
**不跨数据报累积**；半截帧与长度前缀非法一律**丢弃这个数据报 + 计数**（`droppedMalformedDatagrams()`），
**不关会话**。理由：既然已经拍板"一个数据报必须落在帧边界上"，那么**用跨数据报的持久累积器
本身就是矛盾**。

改后的事实（实测）：
- **路径 ② 不可能发生**：字节不跨数据报留存 → 污染无从谈起；
- **路径 ① 不再关会话**：catch 里只计数（`UdpInboundHandler` 的 catch 分支），
  于是"一条坏包踢人"的两条路径都消失；
- **一处结构性收益**：`feedAndDispatch` 拆成"喂字节"+"切帧派发"，而**切帧派发仍只有一份实现**
  （私有 `dispatchFrames`，TCP/WS 与 UDP 共用）；
- **代价（必须知道）**：`SessionCloseReason.UDP_PARTIAL_DATAGRAM` **不再由引擎产生**
  （常量保留：它是契约层取值，且将来叠 KCP 后仍可能需要单独区分）。
  排查"为什么某条消息没被处理"要看 `droppedMalformedDatagrams()` 计数，而不是找关闭日志。

**敏感性验证（1:1，实测）**：
- `dispatchFramesOnly` 换回 `feedAndDispatch` → `aPartialDatagramIsDroppedWithoutClosingTheSession`
  失败（半截帧吞掉了下一个完整帧）；
- 再把半截帧分支改回 `closeSessionAsync(..., UDP_PARTIAL_DATAGRAM, 0)`（= 还原旧实现的整对行为）
  → `forgedBadBytesCannotTakeDownTheVictimSession` 也失败；
- catch 改回 `closeSessionAsync(..., READ_EXCEPTION, 0)` →
  `anIllegalLengthPrefixIsDroppedWithoutClosingTheSession` 失败。
- **坑（实测）**：只还原累积器、不还原"关会话"时，`forgedBadBytes...` **会通过** ——
  脏字节恰好拼出了一个"看起来合法"的帧，ping 处理器照常回包。也就是说污染的危害不是
  "一定没响应"，而是**响应来自错误的数据**（比没响应难查得多）。
  **所以做敏感性验证时必须还原"整对行为"，并且不要用"有没有回包"当唯一判据**。

**备选（最小改动，未采用）**：未认领会话的入站问题一律"丢弃 + 计数，不关会话"；
已认领会话保留关会话但加"窗口内累计 N 次"阈值 —— 缺点是已认领会话仍留一条可被伪造触发的
关会话路径。

### 二十·九、认领落地后要改的口径

- 本文 §二十·六 的"不抗源地址伪造"已经改成指向 §二十·八 的准确说法；**认领的校验已于
  2026-10-16 接线**，所以这里补上那句话：**伪造者只能占"未认领"会话，占不到别人的身份** ——
  没有有效 token 的 UDP 会话过不了业务防线（连心跳都被整包丢弃），
  而 `ALREADY_USED` / `BAD_VERSION` 明确拒绝意味着**重放与版本降级都不成立**。
  **D5 之后还多一条**：**伪造者拿不到"别人的身份"这条不变量现在有兜底** ——
  即使它在"可靠通道已断"的窗口里认领成功，那条会话的第一个业务数据报就会被丢并关掉
  （§二十·十）。**D8（2026-10-19）之后"踢人"路径也消失了**：坏数据报只丢它自己
  （§二十·八）。**但"伪造源地址占用未认领会话表"仍然存在**（那是 UDP 的无连接本性，
  缓解是短 `claimTimeoutMS` + 连接数上限，不是"彻底防住"）。
- **"窃听 / 篡改业务消息"仍然要 AEAD**（认领**不替代**加密，两者叠加）。

### 二十·十、可靠会话 ↔ UDP 会话的绑定与"使用前校验"（D5，2026-10-16 已落地）

**触发条件**：改"UDP 会话归属"相关的任何一行（`UdpSessionManager` 的绑定/订阅、
`UdpInboundHandler` 的入站分支、`UdpClaimRegistry` 的 `claim`、`TransportManager` 的启动接线），
或者要给 UDP 会话加"另一条通道的依赖"。

**要守的不变量**：**可靠通道（TCP/WS）一断，它对应的 UDP 会话就不能再通过业务消息**。
UDP 没有自己的登录 —— 可靠通道才是玩家的**身份来源**。

**两层，缺一不可**（判据：事件走 `SessionRequestLane.submitDroppable`，注释写着
"会话事件可重算，**关服时允许丢弃**"）：

| 层 | 落点 | 作用 | 缺了会怎样 |
|---|---|---|---|
| **事件**（加速） | `UdpSessionManager.onReliableSessionClosed`（`@Subscribe`，在 `_executeOnce` 里 `registerByReflection` 注册） | O(1) 找到绑定它的 UDP 会话并 `closeSessionAsync(..., RELIABLE_SESSION_CLOSED)` | 离线玩家的 UDP 会话一直占着，直到空闲踢出或它下次发数据报（**资源问题，不是漏洞**） |
| **使用前校验**（不变量） | `UdpInboundHandler.isReliableSessionAlive`（每个**已认领**会话的业务数据报都查一次） | 归属不在 → **丢包 + 计数 + 关会话** | **fail-open**：玩家已离线、UDP 会话仍能发业务消息 |

**判据与落点（改之前先看这几条）**：

- **"还在不在" = `TransportManager.getSession(identifier) != null`**（会话表是唯一真相；
  它顺带做 `identifierEquals`（id **加**注册时间）→ 会话 id 被回收重用不会被误判成"还活着"）。
  **绑定里存的是会话对象**（`UdpSessionImpl.claimedReliableSession`）而不是 id —— 只存 id
  就构造不出一个能匹配上的标识符。
- **`claim` 现判"签发它的会话还在不在"**（`UdpClaimRegistry.setReliableSessionLiveness`，
  判据由 `TransportManager.wireClaimLiveness` 注入）：不在了回 `EXPIRED` 并摘票。
  **为什么不用"事件里作废票"**（原计划）：事件会丢；而且按"事件里删掉票"做，客户端看到的是
  `BAD_TOKEN`（那个码的语义是"客户端实现有 bug"），会把客户端带偏。**代价**：判据忘了注入
  = 检查静默消失（fail-open），所以注入点只有一处、并由 `UdpSessionBindingTest` 守住。
- **反向索引**（`UdpSessionManager.sessionByReliableSessionKey`）是**按 id** 的，
  所以"同一条可靠会话在同一端点上认领了多条 UDP 会话"时只保留最近绑定的那条 ——
  事件这条加速路径会漏掉其余几条，**不变量不受影响**（使用前校验会拦截）。
  改绑（重新认领到新的可靠会话）时必须**先摘旧键**，否则旧会话关闭会把正在服务的会话误关。
- **不做反向**：UDP 会话消失（空闲踢出 / 半截帧 / 换端口）不影响可靠会话 —— 玩家不该因此掉线。
- **关闭要幂等**：会话可能已经被别的路径关掉（空闲踢出 / 使用前校验），所以事件处理里先
  `isUsable(...)` 过滤 —— 不去依赖 `closeSessionAsync` 内部"已经是 willClose 就早退"那条实现细节
  （那是另一层的保证）。
- **对使用方的要求（容易被忽略）**：**签发凭证的那条可靠通道必须活到 UDP 会话结束**。
  它不再是"登录完就可以关"的一次性动作 —— 每个已认领的业务数据报都会现查归属。
  基准工具因此把登录用的 `TcpLink` 交给 `UdpLink` 持有（见 windowbench 文档 §十一·二·一）；
  "登录完就关"的实测代价是 29 653 → **998 往返/秒**。

**用例与怎么测"事件被丢"这件事**（`transport/udp/UdpSessionBindingTest`，5 条）：

- 拓扑是**两个 UDP 端点**：一个演可靠通道、一个演实时通道。**为什么不用 TCP**：
  测试树里拿不到 TCP 会话的句柄（`TcpSessionManager` 没有"按对端地址查会话"这样的方法）。
  用两个端点反而更严格 —— 绑定**跨引擎**，"按标识符跨引擎查会话"这条路真的被走到了。
- **复现"事件还没跑"**：会话事件与消息走**同一条 actor 通道**（`SessionRequestLane` 用的就是
  `sessionIdKey`），所以先往可靠会话的通道上塞一个阻塞任务、再关它 ——
  会话正常关闭并摘表，而事件排在阻塞任务后面。**阻塞任务必须在 `finally` 里放行**
  （那条通道是进程级的，留着会阻塞后续用例）；断言前再用 `awaitLaneBarrier` 等一个同通道的
  屏障任务，确保"事件已经处理过"（否则断言会跑在事件之前 → 缺陷测不出来，
  这一条是实测踩到的：第一版没加屏障，注入"不摘旧键"竟然通过）。

**敏感性验证（1:1，全部实测）**：见 §二十·五 的四行（去掉订阅 / 去掉使用前校验 /
不接线判据 / 去掉"先摘旧键"），以及 §七 的 `UdpClaimRegistryTest` 那一行。

**连带约束（改测试或压测工具前必读）**：票必须绑到**真实存在**的会话上 ——
编造标识符领票会拿 `EXPIRED`。windowbench 的 `client/UdpTransportTest.claim(...)`
已改成"先建服务端会话、拿它的句柄去领票"。

**第二条连带约束（2026-10-19 实测踩到，代价是整轮基准数字失真）**：**签发凭证的那条可靠通道
必须活到 UDP 会话结束**。它不再是"登录完就可以关"的一次性动作 —— 使用前校验会在
**每个已认领的业务数据报**上现查归属，所以登录后立刻关 TCP 的后果是"第一条业务包就被判
归属已不在"（丢包 + 关会话），而客户端只看到超时。
实测：UDP 基准从 29 653 掉到 **998 往返/秒**、`失败=2`（每连接一次）；
引擎日志的判据是 `认领它的可靠会话 sessionId=N 已经不在`。
修法与完整命令见 `game-platform/windowbench/copilot-instructions.md` §十一·二·一。

---
