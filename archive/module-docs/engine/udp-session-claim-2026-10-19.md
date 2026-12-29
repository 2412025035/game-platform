# 设计：UDP 会话认领（UDP session claim）

> **归档说明（2026-12-29）**：2026-10-15～10-19 设计稿，九条决策（D1–D9）与四批落地已全部完成（UDP 会话认领现状见 `engine/docs/03-config-and-transport.md` §二十 / §二十二）；只读历史设计，不作现行口径。

> **状态：九条决策（§7）已全部落地并验证（2026-10-15 / 10-16 / 10-19）。**
> **已落地**：`ServerContext.completeLogin`（登录上报，D1+D9）、`UdpClaimRegistry`
> （16 字节一次性凭证 + TTL + 签发会话没了即失效）、`udp.claimTimeoutMS`（默认 5000，
> 非正数启动期失败）、认领帧的校验与应答（D2/D3）、未认领会话回收（D4）、
> 绑定与"使用前校验"（D5）、基准的"测试登录 + 认领"（D7）、
> **累积器改造（D8：UDP 的累积器就是数据报本身）**、`ListenCmdPbRequest` 的 javadoc 纠错。
> **还没做**：无 —— 原列在这里的「`--engine=external` 的 UDP 基准要显式给 `--claim-port`」
> 已于 2026-10-26 核对为**已实现**（`RunOwnEngineBaseline` 在参数校验期抛错并点名该选项，
> `RunOwnEngineBaselineOptionsTest` 的 udp / kcp 各 1 条守住）。
> **进度与实测证据见 §8。**
> **背景**：UDP 要承载「用户操作的状态同步 + 帧同步」；可靠操作（充值、任务领取）走 TCP 或 WS；
> 两条通道**同时存在**（同一玩家的"可靠通道 + 实时通道"）。

---

## 1. 现状：缺口到底缺在哪

### 1.1 引擎已有两道防线，缺的是"置位路径"

| 事实 | 位置 |
|---|---|
| 会话的"已验证"标记**早就存在** | `Session.setValidated()` / `isValidated()` |
| 防线①：未验证会话的 CmdPb 业务请求被拒 | `CmdPbRequestListener:53`（`sessionMustBeValidated && !isValidated()`） |
| 防线②：未验证会话在 `validateTimeoutMS` 后自动回收 | `SessionIdlePolicy:88` → `VALIDATE_TIMEOUT` |
| **唯一的置位点：admin 通道登录** | `AdminMessageHandler:121`（全仓仅此一处） |

UDP 会话由数据报的**源地址**建立（`UdpSessionManager.openSession`），从不经过任何置位路径 →
它既过不了防线①（业务请求被拒），又占着资源直到防线②生效。

**所以本设计要做的事只有一件：给 UDP 会话一条安全的置位路径。**

### 1.2 而且防线① 在真实业务里**形同虚设**（2026-10-15 追 D7 时发现）

| 事实 | 位置 |
|---|---|
| **文档推荐的签名**是 `(String, Message, SessionIdentifier)` → 要求已验证 | `CmdRequestType:28` |
| 而 `setValidated()` 的唯一调用点是 admin 登录 | `AdminMessageHandler:121` |
| 所以 **TCP / WS 会话永远不会 `validated`** → 任何"要求已验证"的监听方法**永远收不到消息** | 推论 |
| **证据**：全仓两个监听器**都**改成 `Session` 来关掉它，注释写明理由 | `OwnEngineLaneExtension:62`、`CmdPbEndToEndExtension:66` |

**这条防线的开关是 per-method 的**：`CmdPbRequestListener:44` 的 `sessionMustBeValidated`
是**实例字段**，而每个 cmd 一个 listener 实例 —— 所以**两种签名可以混用**。这是本设计的关键前提：

> **必须在"未验证状态"下被处理的 cmd（登录、UDP 认领）→ 签名用 `Session`；
> 其余业务 cmd → 用 `SessionIdentifier`。**

**为什么登录方法必须用 `Session`（这条是永久性质，不是历史遗留）**：登录请求本身在**未验证**
会话上到达；若登录方法用 `SessionIdentifier`，防线① 会把**登录请求自己**拒掉。

**`ListenCmdPbRequest:19` 现在写的是错的**：它写"必须符合签名：(String, Message, SessionIdentifier)"，
而它**自己的示例**用的是 `Session`，且按它写就登录不了。→ 见 §8 的纠错项。

---

## 2. 目标与不变量

- **G1 一次性**：凭证用过即废（防重放）。
- **G2 短时效**：过期即失效（明文 UDP 上凭证可能被窃听 → 缩短它的价值窗口）。
- **G3 零额外往返**：认领就是 UDP 的**首包**，不引入"先握手再通信"。
- **G4 不改变会话模型**：仍然"一个对端地址 = 一个会话"，认领只是给它一个身份。
- **I1** 未认领的 UDP 会话**不能**通过任何业务消息。
- **I2** 未认领的 UDP 会话**不会**长期占资源（`udp.claimTimeoutMS`，默认 5s）。
- **I3** 认领成功后，UDP 会话与可靠通道会话**双向可查**：会话上存归属
  （`UdpSessionImpl.claimedReliableSession`），`UdpSessionManager` 里存反向索引
  （可靠会话 id → 本端点的 UDP 会话）。**已知局限**：反向索引按 id 索引，
  所以同一条可靠会话在**同一端点**上认领了多条 UDP 会话时只保留最近绑定的那条 ——
  事件那条"加速"路径会漏掉其余几条，而不变量（I4）不受影响。
- **I4** 可靠通道断线后，其 UDP 会话**不能**再通过业务消息（由 §4.1 的"使用前校验"保证）。
- **I5** 签发它的可靠会话已经关闭的票，**认领不上**（`claim` 现判，回 `EXPIRED`）。

---

## 3. 协议形状

### 3.1 两步：可靠通道发凭证 → UDP 首包认领

```
[可靠通道 TCP/WS]  登录请求 ──► 登录响应（含凭证；放在哪个字段由业务决定）
[UDP]              认领帧（UDP_CLAIM）──► 认领应答（结果码）
[UDP]              此后才是业务消息（状态同步 / 帧同步）
```

**为什么凭证由可靠通道下发**：① 那条通道**已经**是登录过的、有身份认证的通道，凭证搭它的
顺风车，不需要第二套认证流程；② 明文 UDP 上传账号口令等于把口令暴露在可窃听的链路上；
③ 业务不必为 UDP 再写一遍登录逻辑。

**为什么"放哪个字段"由业务决定**：引擎不该知道业务的登录协议形状（"引擎提供机制、
业务决定协议"）。引擎提供签发入口，业务把返回的凭证写入自己的登录响应。

### 3.2 认领帧：22 字节，**独占一个数据报**

```
[4字节长度][1字节类型 = UDP_CLAIM(101)][1字节版本][16字节 token]
```

- 整个数据报**必须正好 22 字节**（4 + 1 + 1 + 16）；
- 版本字节是给将来留的（例如加 AEAD 握手材料时能平滑演进）；
- **为什么要求独占数据报**：服务端只需窥探"数据报长度 + 第 5 字节"就能判断它是不是认领帧，
  **不必先把字节喂进累积器**（见 §3.4 与 D2）。这也避免"一个数据报里先认领再夹业务消息"
  这种难审计的形状。

### 3.3 应答帧：6 字节

```
[4字节长度][1字节类型 = UDP_CLAIM_ACK(102)][1字节结果码]
```

结果码：`OK`(0) / `BAD_TOKEN`(1) / `EXPIRED`(2) / `ALREADY_USED`(3) / `BAD_VERSION`(4)。

**取值一经上线就是协议契约**（客户端按它区分"重新申请"与"客户端实现有 bug"），
映射写在 `UdpClaimProtocol.resultCode` 一处，并由 `UdpClaimProtocolTest` 钉住
（含"两两不同"这条 —— 撞车会让客户端把原因读错，例如把 `BAD_VERSION` 读成 `BAD_TOKEN`
就会去重新申请凭证，于是永远认领不上）。

**硬约束：应答（6 字节）必须小于认领帧（22 字节）** → 反射放大系数 = 应答/请求 < 1（**负放大**），
伪造者拿它刷不了流量。反过来若应答比请求大，这就成了一个反射放大器。

**为什么失败也要回**：客户端需要区分"凭证过期"（→ 重新申请）与"网络不通"（→ 重试）。
**为什么成功也要回**：否则"认领被拒"与"网络不通"的表现**完全一样**（都是业务消息超时），
客户端只能一律重新登录或死循环重试。

**为什么区分 `EXPIRED` / `ALREADY_USED` 不泄漏**：token 是 128 位随机，攻击者本来就猜不到，
所以区分不给可用信息；而对合法客户端是实用的（`EXPIRED` → 重新申请；`BAD_TOKEN` → 多半是
客户端实现有 bug）。结果码占 1 字节 → 扩展够用。

**应答不加密** → 结果码**只能是一个枚举**，不能带"这个 token 属于谁"之类的信息；
成功应答也**不带任何协商参数**（要带就留给 AEAD 阶段）。

### 3.4 服务端流程

**实现状态（2026-10-16，第二批之后）**：下面第 1、2、3 条**全部已落地**
（`UdpInboundHandler`）—— 第 3 条的"使用前校验"见 §4.1 与 §7 的 D5。

1. 数据报到达 → `UdpInboundHandler` → `sessionFor(peer)`，没有就 `openSession`（**现状不变**）。
2. **会话未认领**时：
   - 数据报**类型是 101/102**（`UdpClaimProtocol.isClaimType`）→ 走认领路径，**永远不进分帧**：
     - 不是"正好 22 字节 + 第 5 字节是 `UDP_CLAIM`"（含客户端发 102）→ **丢弃 + WARN，不回应答、
       不关会话**；
     - 版本 != `UdpClaimProtocol.VERSION` → 回 `BAD_VERSION`（**不消费凭证**）；
     - 否则 `UdpClaimRegistry.claim(token)`：成功 → `setValidated()` + 记录归属
       （`UdpSessionImpl.claimedReliableSession`，并建反向索引）→ 回 `OK`；
       失败 → 只回结果码，**不关会话**（客户端可能只是拿了过期凭证）。
       **注意**：`claim` 会先判"签发这张票的可靠会话还在不在"，不在了直接回 `EXPIRED`
       （见 §7 的 D5）—— 于是"离线期间拿旧票认领"这条路径在认领这一步就被挡住。
     - **为什么 101/102 一律走这条路**：类型落到处理器表会抛 `IllegalRequestTypeException`，
       被入站的 catch 接住 → **关掉会话**（"客户端发一个认领帧"会变成"客户端被踢"）。
   - 类型**不是**认领帧 → **整包丢弃 + 计数，不回应答**（不喂累积器、不进会话 actor、不关会话）。
     - **为什么必须"整包丢弃"而不是"过滤掉那一帧"**：`AbstractInboundHandler.feedAndDispatch`
       的**第一步**就是 `inByteBuffer.put(byteBuf)`（`:137`），**无条件**把字节喂进会话状态。
       所以"走通用分帧"就等于让**未认证的输入**影响会话状态 —— 而污染累积器还能**踢掉**
       这个会话（见 §5 的 D8）。
     - **为什么不回应答**：回了就是给**任意伪造源地址**回一个包（免费的回包触发器）。
     - **为什么连心跳也丢**（不放行任何例外）：见 D2 的"严格"口径 ——
       失败模式必须是"什么都不通"，而不是"心跳正常、业务全被丢"。
     - **可见性**：计数（`UdpSessionManager.droppedUnclaimedDatagrams()`）+ **每个会话只打第一条**
       WARN（未认领的客户端在跑循环，按帧打会刷屏）。
3. **会话已认领**时：先做 §4.1 的"使用前校验"（**已落地**）—— 绑定的可靠会话不在了就
   **丢包 + 计数 + 关这条 UDP 会话**（`SessionCloseReason.RELIABLE_SESSION_CLOSED`）；
   通过后走 `feedAndDispatch`。

### 3.5 绑定与生命周期

- **绑定**：认领成功时记两处 —— 会话上的 `UdpSessionImpl.claimedReliableSession`（归属）
  与 `UdpSessionManager` 里的**反向索引**（可靠会话 id → 本端点的 UDP 会话）。
  **为什么反向索引不放在两个 `SessionManager` 里互相引用**：每个传输引擎各有自己的
  `SessionManager`（`TCPNettyEngine:45` / `UdpNettyEngine:55`），互相引用会把依赖方向搞乱；
  而"哪条 UDP 会话绑到了我"天然属于 UDP 端点自己的会话管理器。
  **为什么要索引而不是扫表**：会话数是万级，而关闭事件在掉线风暴里是每会话一条 ——
  扫表会退化成 O(n²)。
- **可靠通道关闭** → 关对应的 UDP 会话，并让"该会话签发且尚未使用"的票**立刻**失效（D5）。
- **UDP 会话先消失**（空闲踢人 / 换源端口）→ 可靠通道**不受影响**，
  玩家可以**再领一张票**重新认领（同一个源端口上也可以重新认领，此时是**改绑**）。
  **注意**：D8 之后"坏数据报"**不再**让 UDP 会话消失 —— 它只丢那一个数据报（见 §7 D8）。- **一个玩家可领多张票**（每次登录 / 重连各一张）；**一张票只能认领一次**；
  **一个 UDP 会话只被一张票认领**（再次认领会改绑到新的可靠会话）。
- **票的清理**：按 TTL 过期；已用 / 过期的条目要能被回收（否则是一张只增不减的表）；
  签发它的可靠会话关闭时，未用的票在**认领那一刻**被判失效（见 D5 的实现说明）。

---

## 4. 接线点

| 类 | 改动 | 为什么是它 |
|---|---|---|
| `MessageTypes`（engine-api） | 加 `UDP_CLAIM = 101`、`UDP_CLAIM_ACK = 102` | 协议契约只在一处定义；101 跟着 `BENCH_MARK = 100` 的**内部段**，避开业务类型号 |
| `ServerContext`（engine-api） | 加 `byte[] completeLogin(SessionIdentifier)` | D1 + D9：一次调用做两件事（置已验证 + 签发凭证）；未配 UDP 返回 `null` |
| `UdpClaimRegistry`（**新**，engine `transport/udp`） | `issue(...)` / `claim(token)` / TTL 清理 / 判"签发会话还在不在"（判据由传输层注入） | 凭证的**唯一**真相；放 `udp` 包因为它只服务 UDP 端点 |
| `UdpSessionManager` | 覆写 `validateTimeoutMS()`（D4）；认领成功时建绑定（会话上的归属 + 反向索引）；订阅 `SessionCloseEvent` 连带关会话；`onSessionClosed` 清索引 | 会话表是它的职责（也是会话消失的唯一出口） |
| `SessionManager` | 加 `protected long validateTimeoutMS()`（默认取配置），`checkSessionState` 用它建策略 | D4：让 UDP 端点用自己的未认领超时，且**不暴露**包内可见的 `SessionIdlePolicy` |
| `UdpInboundHandler` | 未认领时只放行 22 字节认领帧（**已落地**）；已认领时先做"使用前校验"（**已落地**）；累积器改成**数据报本身**（D8，**已落地**） | 它已经是"源地址 → 会话"的唯一入口 |
| `UdpClaimProtocol`（**新**，engine `transport/udp`） | 认领帧/应答帧的**字节形状**：`isClaimType` / `isClaimFrame` / `tokenOf` / `versionOf` / `ackFrame` / `resultCode` | 形状原先散在 `UdpClaimRegistry` 与 `UdpInboundHandler` 两处，接线时会出现**两份形状判断**（必然漂移） |
| `UdpConfig` | 加 `claimTimeoutMS`（默认 5000，必须 > 0） | 未认领会话的资源上限必须可配 |
| `SessionIdlePolicy` | **算法与可见性都不动**；只加一个**包内**重载用于传入超时值 | 防线② 已存在，别再造一套 |
| `TransportManager` | 建登记表时把"这条可靠会话还在不在"的判据注入进去（`wireClaimLiveness`） | 只有它同时知道"有哪些引擎"与"怎么跨引擎查会话" |
| 业务侧（登录处理器） | 登录成功时调 `completeLogin(...)`，把返回的凭证放进登录响应 | 引擎不碰业务协议 |
| 压测端 | `UdpTransport` 支持认领；基准加一个"测试登录"cmd（D7） | 否则压测跑不出"已认领的 UDP"这条路 |

**不需要新键**："未认领会话数上限" —— `checkSession` 的连接数上限
（`tcpMaxConnLimitPerIP` / `tcpTotalMaxConnLimit`）**已经覆盖**它。

### 4.1 "使用前校验"（D5 的不变量兜底，**已落地**）

处理**已认领** UDP 会话的入站消息前，校验绑定的可靠会话是否还在：

```
绑定里存的是"会话标识符"（对象本身） → 拿它问 TransportManager.getSession(identifier)
若查不到（会话已关 / 从未存在） → 丢包 + 计数 + 关这个 UDP 会话
```

**为什么判据是"还在会话表里"而不是"会话对象上的关闭标记"**：会话表是"这条会话还能不能用"的
**唯一**真相（`SessionManager.closeSession()` 里"置关闭标记"与"摘表"发生在同一次调用里，
两者之间只有几条指令），而且 `getSession` 顺带做了 `identifierEquals`（id **加**注册时间）
—— 会话 id 被回收重用时不会被误判成"还活着"。

**为什么不"认领时解析一次属主引擎、之后只查那一个引擎"（原计划）**：
端点数量是个位数（TCP/WS/UDP 各一），`getSession` 的代价是每引擎一次 `ConcurrentHashMap`
查表（几十纳秒）；而存"属主引擎"要多一个跨层 API（`AbstractTransportEngine.getSessionManager()`
是 `protected`）与一处会失效的引用（端点增删 / 引擎重建）。**判据**：这条校验在
**每个已认领的业务数据报**上跑，所以它必须便宜；实测它便宜。

**为什么不能只靠 `SessionCloseEvent`**：`EventBusProvider:73` 的分发走
`SessionRequestLane.submitDroppable`，注释明确写着"会话事件可重算，**关服时允许丢弃**"。
丢掉的后果不是"少关一个会话"，而是**玩家已离线、而 UDP 会话仍然 `validated` 且能发业务消息**
—— 正是 D5 要避免的"离线玩家的操作还能到达业务"。

**判据一句话：事件只是加速清理，不变量由"使用前校验"保证。**
两层各自的守卫见 engine 文档 §二十·十 与用例 `UdpSessionBindingTest`。

---

## 5. 安全分析

**能防**：

- **伪造操作**：没有有效 token 的 UDP 会话过不了业务防线（I1）；
- **重放**：token 一次性 + TTL；
- **凭证被窃听后的长期滥用**：TTL 短 + 一次性 → 窃听者拿到也只有一个很短的窗口。

**不能防**（必须在文档与部署说明里写清）：

- **源地址伪造占用"未认领会话"**：这是 UDP 的无连接本性。缓解是短 `claimTimeoutMS` +
  连接数上限，**不是**"彻底防住"。
- ~~**源地址伪造踢掉任意会话（新发现 D8）**~~ → **已修（2026-10-19）**：累积器改成数据报本身，
  坏数据报只丢它自己、**不关会话**（见 §7 D8 与 §8）。原先的两条路径（帧长非法、
  污染累积器）现在分别是"丢一个数据报"与"不可能发生"。
- **窃听 / 篡改业务消息**：明文 UDP 上 token 可被窃听、业务消息可被篡改 → 要 **AEAD**，
  **认领不替代它**。
- **同一玩家多开 / 多设备**：票是"门票"，同一玩家可领多张 → 限制在业务层做。

**独立于本设计的既有问题（F9，只登记不修）**：`X-Real-IP` **无任何校验、无开关**地被当作
`getIP()`（`WebSocketSessionImpl:22`）。引擎**直连暴露**时客户端可设 `X-Real-IP: 127.0.0.1` →
**通过 IP 白名单**、**绕过每 IP 连接数上限**（`checkSession` 用的就是 `session.getIP()`）。

---

## 6. 备选方案与取舍

| 方案 | 做法 | 取舍 |
|---|---|---|
| **A 凭证认领**（采用） | 可靠通道下发凭证，UDP 首包认领 | 不引入第二套认证流程；可一次性 + 短时效；与"业务决定协议"的分层一致 |
| B UDP 首包带账号 + 口令 | UDP 首包直接登录 | ✗ 明文链路传口令；每次重连都要重传；与"可靠通道已经登录过"重复 |
| C 首包带"可靠会话 id + HMAC(协商密钥)" | 客户端用登录时协商的密钥签名 | 与 A 等价但更复杂（密钥管理）；**等 AEAD 那一层再做更自然** |
| D 不认领（UDP 只做匿名实时同步） | 谁都能发 | ✗ 与"用户操作走 UDP"直接冲突（无法鉴权、无法关联账号） |

---

## 7. 决策记录（全部已拍板，2026-10-15）

### D1 凭证下发方式

**结论**：业务**主动调**；参数 `SessionIdentifier`；返回 `byte[]`（16 字节）；未配 UDP 端点返回
`null`；凭证字段放**登录响应**。

- **为什么参数是 `SessionIdentifier` 而不是 `Session`**：`getIP()` 已经在 `SessionIdentifier`
  上（`SessionIdentifier:20`），且它更符合"轻量级引用"的定位。
- **为什么返回 `byte[]` 而不是 `String`（hex）**：引擎给的就是**要上线的 16 字节**。若返回
  `String`，业务要编码、客户端要解码，**任何一处编错（长度不对）→ 认领帧不是 22 字节 →
  服务端整包丢弃 → 客户端只看到超时**，排查方向会跑到网络上。让"引擎给的东西"与"线上字节"
  完全一致，就没有可编错的地方。
- **为什么未配 UDP 返回 `null`**：业务代码不必到处判断"配了没配"。
- **"忘了接线"的可见性**：不能用"某个会话没签发"当判据（**不是每个玩家都会用 UDP**）。
  判据是"**配了 UDP 端点、但运行一段时间内一次都没签发过 → 告警**"（= 业务忘了接线）。
- **必须知道的后果**：认领一旦开启，**UDP 通道对所有客户端都是"必须认领"**，
  没有"老客户端仍可裸用 UDP"的灰度空间 —— 否则等于没做。所以这是"客户端与服务端必须一起上"。

### D2 认领帧走不走消息处理器工厂

**结论：不走（选项 A）** —— 在 `UdpInboundHandler` 窥探 22 字节认领帧，自己处理。
`UDP_CLAIM = 101` 只作标记，**不进 `EMessageHandler`**。

**决定性证据（这不是权衡，是"做不到"）**：`feedAndDispatch` 的顺序是死的 ——
`AbstractInboundHandler:137` **无条件**先 `inByteBuffer.put(byteBuf)`，`:142` 才校验帧长，
`:174` 才看类型。所以**走工厂 = 字节必然先进会话累积器** → 无法满足"整包丢弃"（I1）。
要满足就得**同时**再加一次窥探 → "窥探 + 工厂"两套，**严格劣于 A**。

顺带纠正一个**不是理由的理由**：选项 B 会把处理器数组从 5 撑到 102（97 个 null）——
**这根本不是成本**（102 个引用 ≈ 800 字节，查找仍是 O(1)）。B 的真实成本是另外四条：
① 字节先进累积器（上面那条）；② `EMessageHandler` 的 javadoc 把它定义为"协议中的消息类型
字段"的契约表，把**会话层**的东西写进去会让"消息类型"同时表示两件事；③ 认领处理会落进
**会话 actor 邮箱** → "未认证输入消耗已认证资源"；④ `handler.yaml` 的 `requestMsgInputType`
对 22 字节二进制帧**没有合适取值**（0=protobuf／非 0=JSON）→ 要写自定义 creator。

**A 的代价只有一条**：多一条"22 字节固定形状"的窄解析路径 → **必须配一条守住形状的用例**
（否则两边漂移）。

### D3 认领应答

**结论**：**要应答**（成功/失败都回，带结果码）；应答 6 字节 < 认领帧 22 字节（负放大）；
未认领会话收到**非认领**数据报 → **静默丢弃 + 计数，绝不回应答**；结果码区分
`EXPIRED` / `ALREADY_USED`；失败的认领**不关会话**。

- **"要不要应答"不影响业务消息的时延**（认领是"发完就不管"），所以代价只有"多一个 6 字节的包"。
- 未认领会话的**非认领**数据报**不回应答**，理由与上面相反：回了就是给任意伪造源地址
  回一个包（免费的回包触发器）。
- 计数必须**可观测**（"被丢弃的未认领数据报数"），否则"客户端一直超时"排查不到是
  "没认领"还是"网络坏"。

### D4 未认领会话的回收超时

**结论**：**新增 `udp.claimTimeoutMS`（默认 5000）**，落地方式是
**`SessionManager` 加 `protected long validateTimeoutMS()`**（默认取配置），
**`UdpSessionManager` 覆写它**；`SessionIdlePolicy` 的**算法与可见性都不动**、`Session` 模型不动、
**不加定时器**。

- **为什么不能复用 `validateTimeoutMS`**：它现在有**三个不同的值** —— 代码默认 **10000**
  （`EngineConfigYaml:133`）、模板 **60000**（`config/engine.yaml:43`）、基准 **3600000**
  （`RunOwnEngineBaseline:1252`）。复用等于"UDP 未认领窗口跟着一个语义完全不同的键走"，
  而基准那份是**1 小时**。
- **为什么"UDP 侧另起计时"不可行**：`checkSessionState()` 与 `getProcessSessionJob()` 都是
  `private`，子类覆写不了；要么把它改开、要么多一个定时器。
- **为什么覆写点只能返回 `long`（这条差点是坑）**：`SessionIdlePolicy` 是**包内可见**的
  `final class`，`UdpSessionManager`（在 `transport.udp`）**连类型名都写不出来**
  （与 `TransportEventLoopGroups` 同一个坑）。所以只能由基类在 `session` 包内去建策略。
- **为什么 (c) 语义上也最对**：`UdpSessionManager` 是**每端点一个** → "这个端点的未认领超时"
  天然属于它；且它**只影响"未认领"那一条分支**（已认领会话走空闲踢出，共用）。
- **取值 5s 的前提**：正常路径是"登录响应到达 → 客户端**立刻**发认领帧"，1 个 RTT
  （公网 < 300ms），5s 有 ~16 倍余量。**若客户端在登录后才建立 UDP 通道、中间夹了资源加载，
  5s 会偏紧** → 调大到 10~30s，代价是伪造者能占更久。**默认值与前提必须一起写。**
- **不需要"未认领会话数上限"这个新键**：`checkSession` 已覆盖。

### D5 可靠通道断线时 UDP 会话

**结论**：**跟着关**，用**两层**实现 —— ① 订阅 `SessionCloseEvent` 加速清理；
② **入站处理前校验**绑定的可靠会话是否还在（不变量兜底）。**立刻关**、**不做反向**、
关闭**幂等**；可靠会话关闭时**同时作废它签发且未使用的票**。

- **实现路径是现成的**：`SessionCloseEvent` 已在 `sessionCommonEventBus` 上、每条关闭路径都
  post（`SessionManager:231`）；订阅用 `registerByReflection` 扫 `@Subscribe`
  （`EventBus:46`）；跨引擎查会话用 **`TransportManager.getSession(SessionIdentifier)`**
  （已是 public，`TransportManager:295`）。**不用改 `SessionManager` 家族。**
- **为什么不能只靠事件**：事件分发走 `submitDroppable`，**关服时允许丢弃**
  （`EventBusProvider:73`）→ 会 fail-open（离线玩家仍能发业务消息）。
- **为什么不做反向**：UDP 是实时通道，它消失不该让玩家掉线；玩家重新申请一张票即可。
- **为什么关闭要幂等**：关服时 `TransportManager` 逆序关各引擎，UDP 会话可能已经不在 →
  用条件删除 / 忽略（与 `onSessionClosed` 的 `remove(key, value)` 同一处置）。
- **为什么要作废未用的票**：否则"离线期间拿旧票认领"能换到一条"看起来已验证"的 UDP 会话
  （虽然它的第一个业务数据报就会被丢，但客户端只会看到消息静默丢失、不知道要重新登录）。
  **这条落地时改了实现方式**（2026-10-16 实现时定的）：
  **不做"事件里作废票"，而是在 `claim` 时现判"签发它的会话还在不在"** ——
  判据（`Predicate<SessionIdentifier>`）由 `TransportManager` 在启动期注入
  （`UdpClaimRegistry.setReliableSessionLiveness`）。理由：
  <ul>
  <li><b>事件会丢</b>（上面那条），"票作废"这件事本身不该依赖一条允许丢弃的通道；</li>
  <li><b>O(1)</b>：事件里作废要扫一遍票表（票表 ≈ 签发速率 × TTL），而现判只是一次查表；</li>
  <li><b>结果码更准</b>：现判可以回 `EXPIRED`（客户端据此重新登录）。若按"事件里删掉票"做，
  客户端看到的是 `BAD_TOKEN` —— 而那个码的语义是"客户端实现有 bug"，会把客户端带偏。</li>
  </ul>
  **代价**：登记表多了一个"外部注入的判据"，忘了注入 = 检查静默消失（fail-open）。
  所以注入点只有一处，并由 `UdpSessionBindingTest` 端到端守住（1:1 敏感性验证）。
- **TTL 仍然是兜底**：即使判据因为某种原因没注入，票最多活一个 TTL（默认 5 秒）。
- **对客户端/压测端的要求（落地后才暴露出来）**：**签发凭证的那条可靠通道必须活到 UDP 会话结束**。
  这不是"登录完就可以关"的一次性动作 —— 每个已认领的业务数据报都会现查归属，
  所以登录后立刻关 TCP 的表现是"第一条业务包就被判归属已不在"（客户端只看到超时）。
  基准工具实测：29 653 → **998 往返/秒**、`失败=2`（每连接一次）。
  修法是让登录连接与被测 UDP 连接同生共死（`UdpLink.keepReliableLink`），
  与真实客户端同形（玩家登录后 TCP 一直连着）。

### D6 凭证是否绑源 IP

**结论：不绑（选项 ①）**。理由不是"收益小"，而是**当前代码下绑了会错**。

| 通道 | `getIP()` 来源 | 是否截断 | 可伪造？ |
|---|---|---|---|
| TCP | `ChannelIpHelper.getNettyChannelIP` → `checkIPString` | **是**（`>15` 字符截断，`ChannelIpHelper:36`） | 否 |
| WebSocket | **`X-Real-IP` 请求头**（为空才回落 Channel） | 否 | **是**（`WebSocketSessionImpl:22`，无校验、无开关） |
| UDP | `peer.getAddress().getHostAddress()`（`UdpSessionImpl:52`） | 否（完整） | 否 |

于是"绑 IP"会出现：**IPv4 + TCP** 通过 ✓；**IPv6 + TCP** 可靠侧被截断到 15 字符、UDP 侧是完整
45 字符 → **永远不相等 → 100% 误拒**；**WebSocket** 可靠侧是客户端自己写的头 → **绑了等于没绑**。

**要做对的前置条件**（三处互相独立的改动，**超出本版范围**）：① `checkIPString` 的截断行为
（其 javadoc 明确写"改它会改日志内容，需单独决策"）；② WebSocket 的 `X-Real-IP` 语义；
③ 契约层暴露完整远端地址。

### D7 基准现有的两处绕行怎么处置

**结论**：拆两半 —— **D7-a（被迫）** UDP 基准必须走"申请凭证 + 认领"；
**D7-b 选 ①** 删掉绕行（`OwnEngineLaneExtension` 改回 `SessionIdentifier`、
删掉 `validateTimeoutMS: 3600000`）。

- **D7-a 为什么是被迫的**：D2 的规则下，未认领会话的业务消息被**整包丢弃**，
  且**不能靠配置绕过**（`claimTimeoutMS` 调多大都没用；要绕过就得加"未认领也放行"的旋钮，
  那正是仓库反对的"静默放宽安全"）。
- **D7-b 为什么增量成本≈0**：UDP 侧本来就要加一个"申请凭证"的 cmd，而 `completeLogin`
  **同时**返回凭证 → **同一个"测试登录"cmd 就把 UDP 的凭证与 TCP 的已验证一起解决**。
  已验证会话走的是 `idleKickoutTimeS`（基准写 72000s）→ `validateTimeoutMS` 可以删。
- **诚实说明**：让基准走认领的**性能收益 ≈ 0**（认领是**一次性**的，每条会话一个包，对稳态
  吞吐没有可测影响）。它的价值是"**证明这条路在生产配置下真的能跑通**"。

### D8 源地址伪造可用一条坏数据报踢掉受害者会话（新发现）

**结论：按选项 ② 做** —— **UDP 的累积器就是数据报本身**（`new MyByteBuffer(packet.content())`
是零拷贝 wrap），**不跨数据报累积**；"半截帧"只需**丢弃这个数据报 + 计数**，不再关会话。

**✅ 已落地（2026-10-19）**：
- `AbstractInboundHandler` 拆成 `feedAndDispatch`（喂进会话级累积器 → TCP/WS）与
  `dispatchFramesOnly`（wrap 数据报本身 → UDP），两者共用私有 `dispatchFrames`
  —— **切帧派发仍只有一份实现**（符合"分帧只有一份"的既有意图）。
- `UdpInboundHandler`：半截帧与长度前缀非法都只**丢弃该数据报 + 计数**
  （`UdpSessionManager.droppedMalformedDatagrams()`），**不关会话**。
- `SessionCloseReason.UDP_PARTIAL_DATAGRAM` **不再由引擎产生**（常量保留：契约层取值，
  且将来叠 KCP 后仍可能需要单独区分）。

- **为什么这是"让架构与已有约定一致"**：既然已经拍板"一个数据报必须落在帧边界上"，
  那么**用跨数据报的持久累积器本身就是矛盾**。
- **改后**：污染**不可能**（字节不跨数据报留存）；踢人路径消失；D2 的"整包丢弃"从"必须"
  变成"自然"。
- **实测的坑（做敏感性验证时必读）**：只还原累积器、不还原"半截帧关会话"时，
  "坏包不能踢人"那条用例**会通过** —— 脏字节恰好拼出一个"看起来合法"的帧，处理器照常回包。
  **污染的危害不是"一定没响应"，而是"响应来自错误的数据"**。所以验证必须还原**整对行为**。
- **备选（最小改动，未采用）**：未认领会话的入站问题一律"丢弃 + 计数，不关会话"；
  已认领会话保留关会话但加"窗口内累计 N 次"阈值。缺点是已认领会话仍留一条可被伪造触发的
  关会话路径。

### D9 业务登录成功要不要上报给引擎（新发现）

**结论：③** —— ① 加 `ServerContext.completeLogin(SessionIdentifier)`（置已验证 + 签发 UDP 凭证，
未配 UDP 返回 `null`；**只公开这一个**方法，不单独公开"只签发"，否则业务能在未登录时签发凭证）；
② **纠错文档**。

- **关键推理**：即使加了 API，**登录 cmd 仍然必须用 `Session` 签名** —— 登录请求本身在未验证
  会话上到达，用 `SessionIdentifier` 会被防线① 拒掉。所以"必须在未验证状态下被处理的 cmd 用
  `Session`、其余用 `SessionIdentifier`"是**永久性质**（见 §1.2）。
- **所以文档那一半是纠错**：`ListenCmdPbRequest:19` 的"必须符合签名
  `(String, Message, SessionIdentifier)`"是**错的**（它自己的示例用的是 `Session`）。
- **收益**：业务少一次可漏的调用；**"登录成功"成为引擎可观测事件** —— 在线已登录数、
  重复登录踢旧会话、以及**将来 AEAD 密钥下发**都挂这里（引擎文档
  `copilot-instructions.md:1509` 已经写着"之后改成'**登录成功后在 TLS 通道上下发会话密钥**'"
  —— 那句话本身就假设了引擎知道登录成功）。

### F9 `X-Real-IP` 无校验被当作 `getIP()`（独立于认领的既有问题）

**结论：只登记，不在本轮修。** 引擎直连暴露时客户端可设 `X-Real-IP: 127.0.0.1` → 通过 IP
白名单、绕过每 IP 连接数上限。修复方向是"要么显式配'信任上游代理'、要么直连时忽略该头"，
属于"加密默认关闭"那类**默认值决策**。

---

## 8. 落地顺序与验证

**进度（2026-10-19 第四批：D8）**：第 1–10 项**全部完成**（九条决策 D1–D9 全部落地）。
只剩 D7 的另一半（`--engine=external` 的 UDP 基准要显式给 `--claim-port`）。
全量实测：`cd game-platform && mvn -B install` → engine **188 用例全绿**
（actor 12 + engine-api 18 + engine 188 + windowbench 308，跳过 1；
windowbench 里唯一的失败是**既有的飘用例** `PlayerFleetTest#idleScriptShouldHoldConnectionsWithoutSpinning`，
隔离复跑 3 次 = 通过/通过/失败，见 `game-platform/windowbench/copilot-instructions.md` §二·七·八）。

| # | 内容 | 状态 |
|---|---|---|
| 1 | `UdpClaimRegistry` + 用例 | ✅ 完成（`UdpClaimRegistryTest` 15 条：一次性 / TTL / 并发 CAS / 清理 / 归属 / **签发会话没了票失效** / 判据未注入时放行 / 注入 null 报错） |
| 2 | 认领帧的**校验与应答** + 用例 | ✅ 完成（`UdpClaimProtocol` + `UdpClaimProtocolTest` 9 条 + `UdpTransportRoundTripTest` 6 条：成功 / `BAD_TOKEN` / `ALREADY_USED` / `BAD_VERSION` / 形状不对 / 未认领被丢） |
| 3 | **D8 的累积器改造 + 用例** | ✅ 完成（`AbstractInboundHandler.dispatchFramesOnly` + `UdpInboundHandler` 两条丢弃路径；`UdpTransportRoundTripTest` 3 条：半截帧只丢自己 / 非法长度前缀只丢自己 / 坏包不能踢人） |
| 4 | `SessionManager.validateTimeoutMS()` 可覆写 + 用例 | ✅ 完成（`UdpUnclaimedSessionReclaimTest` 2 条：未认领按 `claimTimeoutMS` 回收、**同引擎的 TCP 仍按 `validateTimeoutMS`**、已认领不被这个窗口回收） |
| 5 | `completeLogin` + 用例 | ✅ 完成（`UdpTransportRoundTripTest`、`UdpClaimWiringTest`） |
| 6 | 端到端用例（登录 → 认领 → 业务通行 等） | ✅ 完成（`UdpTransportRoundTripTest.claimingWithALoginTicketValidatesTheSessionAndLetsBusinessThrough`；真实拓扑的 TCP 登录 → UDP 认领由**基准**的 `--transport=udp` 端到端跑通，见 `game-platform/windowbench/copilot-instructions.md` §十一·四） |
| 7 | 1:1 敏感性验证 | ✅ 全部实测：第一批 5 条、第二批 7 条、第三批（D5）5 条、**第四批（D8）3 条**（见下） |
| 8 | 文档 | ✅ 完成（engine 文档 §二十·七/八/九/**十**、§二十一·四、§七 计数与敏感性清单、`transport.yaml` 模板） |
| 9 | 基准的"测试登录 + 认领"（D7） | ✅ 完成（`--transport=udp` 的配置改成 **TCP 可靠通道 + UDP 被测端点**两个端点；每条连接先经 TCP 做一次测试登录拿凭证、再在 UDP 上认领。实测：`--mode=pingpong --transport=udp` 与 `--mode=lane --transport=udp` 都跑通、errors=0） |
| 10 | **D5：绑定 + 使用前校验 + 票随签发会话失效** | ✅ 完成（`UdpSessionBindingTest` 5 条：事件连带关 / 事件没跑时的使用前校验 / 不做反向 / 票失效 / 改绑；`UdpSessionManager` 的反向索引与订阅、`TransportManager.wireClaimLiveness`） |

**本批（D8，2026-10-19）已实测的 3 条 1:1 敏感性验证**（每条都先确认看到了
`Compiling 116 source files`，且**还原后先删 `target/classes` / `target/test-classes`**）：

| 注入的缺陷 | 失败的用例 |
|---|---|
| `dispatchFramesOnly` 换回 `feedAndDispatch`（= 还原跨数据报累积） | `UdpTransportRoundTripTest.aPartialDatagramIsDroppedWithoutClosingTheSession`（半截帧吞掉下一个完整帧 → 收包超时） |
| 再加回"半截帧 → `closeSessionAsync(UDP_PARTIAL_DATAGRAM)`"（= 还原旧实现的整对行为） | `forgedBadBytesCannotTakeDownTheVictimSession`（会话被第一条坏包关掉） |
| catch 改回 `closeSessionAsync(READ_EXCEPTION)` | `anIllegalLengthPrefixIsDroppedWithoutClosingTheSession` |

> **坑（实测）**：只还原累积器、**不**还原"半截帧关会话"时，`forgedBadBytes...` **会通过** ——
> 脏字节恰好拼出一个"看起来合法"的帧，处理器照常回包。**污染的危害不是"一定没响应"，
> 而是"响应来自错误的数据"**。所以做这条验证必须还原**整对行为**，且不要用"有没有回包"
> 当唯一判据（用例的判据是"会话身份 + 仍 validated"）。

**本批（D5）已实测的 5 条 1:1 敏感性验证**（每条都先确认看到了
`Compiling 116 source files`，且**还原后先删 `target/classes` / `target/test-classes`**）：

| 注入的缺陷 | 失败的用例 |
|---|---|
| `UdpSessionManager.onReliableSessionClosed` 去掉 `@Subscribe`（不订阅） | `UdpSessionBindingTest.reliableSessionClosingClosesTheBoundUdpSession`（`awaitClosed("绑定它的 UDP 会话")` 超时） |
| `UdpInboundHandler` 里"归属不在 → 丢包 + 关会话"改成 `if (false)` | `businessDatagramIsDroppedWhenTheEventHasNotRunYet`（收到 5 字节心跳响应） |
| `TransportManager.wireClaimLiveness` 不接线 | `aTicketIssuedByAClosedReliableSessionCanNoLongerBeClaimed`（`expected:<2> but was:<0>`） |
| `UdpSessionManager.bindToReliableSession` 去掉"先摘旧键" | `rebindingToANewReliableSessionKeepsTheSessionUsable`（改绑后的会话被旧归属误关） |
| `UdpClaimRegistry.claim` 去掉 `reliableSessionLiveness.test(...)` | `UdpClaimRegistryTest.aTicketWhoseReliableSessionIsGoneIsRejectedWithExpired`（`expected:<EXPIRED> but was:<OK>`） |

**第二批的 7 条**（`UdpClaimRegistry.claim` 恒返回 OK / 未认领整包丢弃改 `if (false)` /
去掉版本比较 / `validateTimeoutMS()` 覆写回落 `super` / `TOKEN_OFFSET` 由 `+2` 改成 `+1` /
`isClaimFrame` 去掉长度判断 / `resultCode(BAD_VERSION)` 改成 1）见
`game-platform/engine/copilot-instructions.md` §二十·七。

**剩余项的顺序与判据**：

1. **`--engine=external` 的 UDP 基准**需要显式给 `--claim-port`（引擎已经在跑，
   工具挑不了那个 TCP 端口）。
2. **注意 D5 带来的连带约束**：票必须绑到引擎里**真实存在**的会话上，所以任何"编造一个
   `SessionIdentifier` 去领票"的测试/工具都会失败（`EXPIRED`）。
   windowbench 的 `client/UdpTransportTest.claim(...)` 已改成"先建服务端会话、拿它的句柄去领票"。
3. **注意 D8 带来的口径变化**：UDP 上"坏数据报"不再关会话，所以
   **"客户端掉线了"与"客户端发的包被丢了"在服务端是两件不同的事** ——
   排查"某条消息没被处理"要看 `droppedMalformedDatagrams()`（§二十·八），
   不要找 `udp_partial_datagram` 的关闭日志（它已经不再由引擎产生）。
4. **下一步的方向（未开工，需要先定语义）**：帧同步 / 状态同步的负载模型（`--mode=broadcast`）
   与 KCP 选型 —— 前置是"这两者各要可靠有序还是最新优先"（§9）。

---

## 9. 明确不在本文范围

- **AEAD 加密**：认领**不替代**加密，两者是**叠加**的（凭证在明文链路上传输仍是可窃听的）。
- **KCP 选型**：它的前置是"先定帧同步 / 状态同步各自要哪种语义"（可靠有序 vs 最新优先）。
- **帧同步 / 状态同步的业务协议**：引擎只提供"已认领的 UDP 会话"这个前提。
- **UDP 端点的横向扩展**（一个端点 = 一个 EventLoop 线程，实测天花板约 45k 往返/秒）。
- **D6 的前置条件**（`getIP()` 的三种来源统一）与 **F9** 的修复。
