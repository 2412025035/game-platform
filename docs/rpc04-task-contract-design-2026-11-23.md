# RPC04 跨进程任务契约：设计草案（2026-11-23）

> 任务书 `platform-refactor-plan.md` 的 RPC04 原文是：「用户/区服有类型命令替换 RMI 事件与
> SerializableRunnable」。本文先把**现状核对**做完，再给出契约设计与迁移顺序。
> **本文只定契约与判据，不写代码**（第 1 步）。

## 1. 结论先说

1. **RPC04 的原始前提已经不成立**：`UserSerializableRunnable`、`MyRequestExecutor`、
   `DefaultLocalJobConsumeService`、`closeJobSession` 在 `game-platform/**` 的 `.java` 里
   **代码引用为 0**（只剩历史注释与 package-info 的说明）。也就是说：**当前没有任何远程用户任务**。
2. 现有任务投递全是**进程内**：`UserSerialDispatch.post(userId, work)` 的链路是
   「该用户的 actor（首选）→ 该会话的 lane（回落）→ 返回失败码」。
3. **但跨进程任务是确定要有的**（用户 2026-11-23：「一定会有跨进程任务」）——
   所以 RPC04 不是「前提消失」，而是「**契约要随第一个真实调用方一起落地**」：
   不先造通用队列，先定**第一条场景**，再按 §3 的形状与四条语义实现。
4. 将来跨进程一律走 `server-rpc` 的 `peer` 契约：**操作名 + context + 有类型的 bytes 载荷**，
   四种状态（`OK` / `REJECTED` / `UNSUPPORTED` / `FAILED`）已经能把「对端拒绝」与「对端坏了」分开。
5. 剩下的可做项还包括**进程内的整理**（收敛 `runIfOnline*` 重载、把 `LocalUserJob` 换成具名任务），
   风险低、与协议无关（见 §4）。

## 2. 现状核对（可复核）

| 类型 / 方法 | 代码引用 | 说明 |
|---|---|---|
| `UserSerializableRunnable` | **0** | 只在 `user/job/package-info.java` 的历史说明里出现 |
| `MyRequestExecutor` | **0** | 只在 `UserHandler` / `UserLaneDispatch` / `UserModuleLifecycle` 的注释里出现 |
| `DefaultLocalJobConsumeService` | **0** | 只在 `user/job/package-info.java` 里出现 |
| `closeJobSession` | **0** | 已随 userjob 路径删除（§2.4.3 的第 3 步不再需要「改判定」） |
| `RemoteZoneEvent*` | **0** | 同上 |

仍在用（**全部进程内**）：

| 入口 | 位置 | 调用点 |
|---|---|---|
| `UserSerialDispatch.post(userId, Runnable)` | `user/UserSerialDispatch.java` | `UserService.runIfOnline*` 的唯一出口 |
| `UserService.runIfOnlineInCurrentProcess` / `InZoneResource` / `InZone` | `user/UserService.java:392-402` | 无直接调用点（供外部调用） |
| `UserService.runIfOnline(Long, Function, Consumer)` / `runIfOnlineOrOffline` | `user/UserService.java:404-431` | `ZoneOpenDayScheduler:70`（开服天数变化） |
| `UserService.runIfOnline(Long, Consumer<User>)` / `(Long, LocalUserJob)` | `user/UserService.java:436-447` | `UserOnlineRecord:69`（在线记录） |
| `LocalUserJob` + `LocalUserJob4User` + `SimpleCannotDropLocalUserJob` | `user/job/` | 只被上面两个 `runIfOnline` 重载使用 |

**投递语义（现状）**：`UserSerialDispatch.post` 返回 `SUCCESS` 只代表**已入队**（不保证已执行）；
actor 与 lane 都不可用时返回 `EXCEPTION` 并打 WARN（不静默丢弃）。失败后的处置由调用方决定
（`runIfOnlineOrOffline` 会把「投不出去」交给 `offlineExecutor`）。

## 3. 契约设计（跨进程任务已确认需要）

### 3.1 形状：操作名 + 有类型载荷，**不传代码**

沿用 `server-rpc` 已有的 `peer` 契约（`proto/com/zyd/game/rpc/peer/peer.proto` + `peer.contract` 包）：

- 操作名由 `@PeerContract` 前缀 + 方法名生成（`CrossServerContracts` 与 `PeerRemotes` 同一套规则）；
- 载荷是 `PeerMethodCodec` 编出来的字节，**不含任何 Java 类型信息**；
- 对端回 `REJECTED` 时 `reason` 是**机器可读**的原因码（例如 `USER_OFFLINE` / `VERSION_MISMATCH`），
  `message` 才是给人看的。

**明确不做**：不恢复 RMI、不传 `Serializable`/`Runnable`、不做「发送任意代码」的通用通道。

### 3.2 四条必须回答的语义（缺一条就会在运维时误判）

| 问题 | 决定 | 判据 |
|---|---|---|
| **幂等 / 去重** | 请求带 `requestId`，接收方按容量 64 的 FIFO 去重（与 `PeerReloadOperation` 同一套） | 同一 `requestId` 重发，对端回 `duplicate` 且**不重复执行** |
| **投递语义** | 默认 **at-most-once**；调用方负责「没成功就重试」，重试靠 `requestId` 去重 | 不承诺 exactly-once；文档里写清「超时 ≠ 未执行」 |
| **目标在线性** | 接收方**必须**回答「这个用户此刻在不在我这」：不在 → `REJECTED reason=USER_OFFLINE`（**不要**静默 `OK`） | 调用方能区分「对端没这个用户」与「对端执行了」 |
| **超时** | 超时只说明「没拿到应答」，不说明「没执行」 | 判据与广播一致：对端日志里有该 `requestId` = 已执行；没有 = 请求没到（重发安全） |

### 3.3 路由：**策略可替换**，默认按战区；按用户投递由「用户 → 战区」推导

用户 2026-11-23 的两条约束：
**① 跨服规则要能通过策略实现**（不写死）；**② 按用户投递也需要**。

**跨服（按战区）**：已有策略接口 `CrossServerRouter` + 默认实现 `WarZoneCrossServerRouter`
（按战区把调用路由到对应分片）。**新增规则只实现 `CrossServerRouter`，不改协议层**。

**按用户投递**：新增一个同形状的策略接口（建议名 `UserCallRouter`），输入是 `userId`（可选带
`zoneId`），输出是**目标服地址**；默认实现按「userId → zoneId → 战区 → 服」推导 ——
**不引入第二套「用户位置」状态**（那正是旧 userjob 的机器位置表，已被删除）。
若调用方已经知道目标服（例如 GM 直接指定），则跳过推导、直接用给定地址。

两条判据：

1. **策略只决定「发到哪」**，不决定「发什么」；载荷是业务操作自己的有类型消息；
2. **路由失败要显式**：目标服解析不出来 → `REJECTED reason=NO_ROUTE`（不要退回本进程执行 ——
   那会让「跨服任务」变成「本服任务」而没人发现）。

### 3.4 投递语义：**at-most-once + `requestId` 幂等重试**（持久化待定）

用户 2026-11-23：**持久化能力可以待定**。所以第一版：

- 调用方生成 `requestId`，接收方按容量 64 的 FIFO 去重（与 `PeerReloadOperation` 同一套）；
- 超时/失败由调用方决定是否重试；重试必须**复用同一个 `requestId`**；
- **不承诺**「重启不丢」：进程重启后未投出的任务就丢了（这与当前进程内 `UserSerialDispatch`
  的语义一致 —— 它也只保证「已入队」）。

**将来若要持久化（至少一次）**，改动面要提前说清：① `requestId` 要落盘（去重表要能重启恢复）；
② 发送侧要有队列表 + 重放器；③ 「已执行但应答丢失」必须靠接收方的去重表回答 —— 那三件事
都是独立工程，不在第一版里做。

### 3.5 什么时候才值得启用

同时满足三条才做：

1. 有**真实调用方**（例如跨服的开服天数通知、跨服活动开启）；
2. 调用方**能接受** at-most-once + 幂等重试（否则要先有持久化队列，那是另一个量级的工程）；
3. 该动作在**对端**执行才有意义（不需要回传大对象）。

只满足「想统一一下」不构成理由 —— 现在的进程内链路已经能回答「投没投出去」。

## 4. 迁移顺序（进程内整理，低风险，可先做）

1. **收敛重载**：把 `UserService` 的 5 个 `runIfOnline*` 收成 1-2 个
   （`InZone` / `InZoneResource` / `InCurrentProcess` 的差异只是 `onlineUserGetter` 的来源）；
2. **去掉 `LocalUserJob` 抽象**：两个调用点（`UserOnlineRecord`、`ZoneOpenDayScheduler`）
   改成具名方法（例如 `postOnlineRecordSave(userId)` / `notifyZoneOpenDaysChanged(userId)`），
   这样「投递失败怎么处理」写在调用点，而不是藏在 `LocalUserJob4User` 里；
3. **更新登记表**：`mainserver/docs/external-dependencies.md` §2.4.3 的六步表逐条标注
   「已完成 / 已失效（userjob 路径已删）」，避免下一个人按过期的步骤做事。

这三步都不动协议、不动投递语义，判据是「全量构建 + 登录/在线记录/开服天数三条路径的用例全绿」。

## 5. 已确认与下一步

**已确认（用户 2026-11-23）**：

1. **一定会有跨进程任务** —— RPC04 要真做；
2. **两类都要**：跨服（按战区）与**按用户投递**；
3. **路由规则必须可通过策略实现**（不写死）—— 跨服用 `CrossServerRouter`，按用户用同形状的策略
   （见 §3.3）；默认规则是「按战区」；
4. **持久化待定** —— 第一版按 §3.4 的 **at-most-once + `requestId` 幂等重试**；
   落盘/重放属于独立工程，等有明确「重启不丢」的需求再做。

**下一步（按此顺序）**：

1. 选**第一条真实业务操作**（它决定载荷与路由维度）；
2. 按 §3 的形状写契约 + 一个真实调用方 + 判据（去重 / 超时≠未执行 / `USER_OFFLINE` 或 `NO_ROUTE`
   显式拒绝）；
3. 再按 §4 做进程内整理（收敛 `runIfOnline*`、去掉 `LocalUserJob`）。

**第一条操作的候选**（都能从现有代码里找到对应场景）：

| 候选 | 路由维度 | 现有进程内实现 |
|---|---|---|
| 开服天数变化通知 | 战区 | `ZoneOpenDayScheduler` → `runIfOnline(...)` |
| 活动开启 / 战区变更通知 | 战区 | 无（新场景） |
| GM 踢人 / 强制刷新 | 按用户 | `kick_out_user` 现在只作用于本进程 |
| 发奖 / 补偿 | 按用户 | 无（新场景） |

## 6. 第一条契约（已落地：`server-rpc` 的 `usercall` 包，2026-11-23）

按用户选择，第一条操作是 **GM 踢人（按用户投递）**。本步只落**契约面**（编解码 + 去重），
处理器与路由在下一步。

| 项 | 值 |
|---|---|
| 契约 | `com.zyd.game.rpc.usercall.UserCallContract`，`@PeerContract("user.call")` → 操作名 `user.call.kickOut` |
| 请求 | `KickOutRequest(long userId, String prompt, String requestId)`；`prompt` ≤ 200 字符、`requestId` ≤ 64 字符、`userId > 0` |
| 响应 | `KickOutReply(boolean kicked, String reason)`；`reason` ∈ {`OK`, `USER_OFFLINE`, `DUPLICATE`} 或自定义大写原因 |
| 线格式 | 手写二进制，版本 1：请求 `[ver][userId:long][promptLen][prompt][requestIdLen][requestId]`，响应 `[ver][kicked:byte][reasonLen][reason]` |
| 去重 | `RequestIdDedup`：容量 64 的 FIFO，{@code firstSeen(id)} = 第一次见才执行 |

**两条硬约束（已写成用例）**：

1. **长度必须在分配之前校验**：伪造的 `0x7fffffff` 长度会让对端分配 2GB（`OutOfMemoryError`
   不在异常处理范围内）。用例用「略超上限」与「`Integer.MAX_VALUE`」两条分别覆盖
   （前者做敏感性验证，后者不打爆测试 JVM）；
2. **尾部多余字节必须拒绝**：那说明两端版本不一致；静默忽略会让新字段永远读成默认值。

**下一步**：`mainserver` 侧注册处理器（踢人 + 去重 + `USER_OFFLINE` 显式返回）+ 路由策略
（`UserCallRouter`）+ GM `kick_out_user` 接入跨进程 + 探针判据。

**2026-11-24 追加：入站处理器已落地** —— `mainserver/.../peer/PeerKickOutOperation`：

- 实现 `UserCallContract`，经 `PeerOperations.registerContract(...)` 登记（操作名由契约生成，
  用例断言它等于 `user.call.kickOut`）；
- 口径：**先去重再执行**（命中 → `DUPLICATE` 且不执行）→ 踢本进程在线用户 → `OK`；
  用户不在本进程 → `USER_OFFLINE`（**不抛异常**，否则调用方会把它当「对端坏了」重试）；
- 接线：`EngineRuntimeExtension.startPeerService()` 在 `PeerService.startIfConfigured` **之前**
  调 `registerUserCallOperations()`（服务定义在启动时固定）；目标用 lambda 在**调用时**取
  `UserService.instance`，避免启动早期的类初始化顺序变成隐性前置；
- 用例 `PeerKickOutOperationTest`（4 条）走完整「契约 → 绑定 → 编解码」链路；
  敏感性：绕过去重 → `duplicateRequestIdIsNotExecutedTwice` 红。

## 7. 与已有实现的对应关系

| 关注点 | 已有实现 | 复用方式 |
|---|---|---|
| 有类型操作 + 状态码 | `server-rpc` 的 `peer.contract`（`@PeerContract` / `PeerMethodCodec` / `PeerResult`） | 直接复用 |
| 去重 | `PeerReloadOperation` 的 64 容量 FIFO | 复制同一模式 |
| 进程内按用户串行 | `UserSerialDispatch`（actor → lane） | 直接复用 |
| 跨服路由 | `CrossServerRouter` / `WarZoneCrossServerRouter` | 直接复用 |
| 「超时 ≠ 未执行」 | `docs/dependency-exit.md` §6.7c（广播实测） | 判据照抄 |

## 8. 出站、配置与 GM 接线（2026-11-24 落地）

本次把第一条链路从「契约 + 入站 + 投递器」补到「能被 GM 真正用起来」，并修掉一处会让
「没踢成」被报成「踢成功」的语义缺陷。

### 8.1 先修语义：去重表记的是结论，不是「见过」

**缺陷**：原实现 `firstSeen(requestId)` 在<b>执行前</b>就记下 id，重试一律回 `DUPLICATE`；
而出站投递器把 `DUPLICATE` 当成「已执行 → 成功」。于是：

> 第一次用户不在线（回 `USER_OFFLINE`）→ 重试回 `DUPLICATE` → 调用方报踢人成功，人还在线。

**修复**：

| 位置 | 改动 |
|---|---|
| `RequestIdDedup` | `tryBegin`（占位）→ 执行 → `complete(id, 结论)`；`completedOutcome` 取已有结论 |
| `PeerKickOutOperation` | 已完成 → **重放第一次的结论**（`OK` / `USER_OFFLINE`）；执行中才回 `DUPLICATE`；执行抛异常记 `EXECUTION_FAILED` 并原样抛出（结果未知，不自动重放） |
| `UserCallDispatcher` | `DUPLICATE` **不再**算成功；它进失败明细，提示「对方仍在执行、尚未定案」 |
| `KickOutReply` | 新增 `EXECUTION_FAILED`（机器可读）；`DUPLICATE` 的语义收窄为「执行中」 |

**判据**：`server-rpc` 的 `RequestIdDedupTest` 6→9 条；mainserver 的
`PeerKickOutOperationTest` 6→7 条（新增「离线重试仍是 USER_OFFLINE」「异常后不重放执行」「口令校验」），
`UserCallDispatcherTest` 7 条。两次 1:1 注入：把 `DUPLICATE` 改回成功 → 只红
`inProgressDuplicateIsNotReportedAsKicked`；把 requestId 改成整批共用 → 只红 `requestIdIsDerivedPerUser`。

### 8.2 配置：`UserCallConfig`

`-Dcom.zyd.game.peer.userCallConfigPath=<文件>`，键三个：

| 键 | 语义 |
|---|---|
| `peers` | 候选对端 `host:port`，**顺序 = 询问顺序**；空 = 只问本地 |
| `deadlineMs` | **每台**的单次超时（缺省 2000；不提供无限等） |
| `token` | 配了则入站校验、出站携带；空 = 不校验（内网信任） |

- **默认关闭**：不设属性 = 只问本地。未配置也会装一个
  `UserCallDispatcher.localOnly(...)`，让显式 user id 在任何部署下走同一条「本地优先」路径；
- **配了就必须生效**：未知键、非法端口、非正超时一次报出全部问题；配置坏了由
  `startPeerService` 记 ERROR 并**不登记入站**（失败方向是「拒绝远程踢人」，不是静默放开）。

### 8.3 出站与 GM 接线

| 位置 | 内容 |
|---|---|
| `UserCallDispatcher.grpcCaller(config)` | 每台新建 `PeerCallClient`、用完关闭（与广播同取舍）；`REJECTED`（如 `BAD_TOKEN`）与传输故障都**抛**，不能被折成「不在线」 |
| `UserCallRuntime` | 进程级持有者（与 `ReloadBroadcastRuntime` 同款）；启动装、关闭拆 |
| `EngineRuntimeExtension` | `startPeerService` 里读配置 → 登记入站（带 token）→ 装投递器；`stopPeerService` 里拆 |
| `AdminHandler_KickOutUser` | `*`/`all` **保持本地语义**；显式 id 走投递器，逐用户回 `kicked/reason/detail/requestId`；有 `failed` 时结果码 `17` |

**`requestId` 按用户派生**（`<命令id>/<userId>`）：去重表只按 id 判重，一批共用一个 id 会让
第二个用户在同一台对端被判成 `DUPLICATE` 而不执行。

### 8.4 两进程端到端（2026-11-24 13:47 完成）

`ServerLauncherProbe` 增加 `--flow=target`（只登录、等人来踢、收到关闭后走 `shutdown`）与
`--account` / `--kick-user` / `--kick-offline-user`。实测两个 JVM（A 发起、B 目标，
B 的 `userCall` 只配 `token` 当叶子）：

- A：`kicked=true reason=OK detail=127.0.0.1:16043`，`LAUNCHER_PEER_KICK ok=true`；
- A：踢一个不在任何进程的 id → `total=1 kicked=0 offline=1 failed=0` + `USER_OFFLINE`，结果码 `1`；
- B：同一条 `requestId` 的日志 `已踢下线：userId=…`，随后 `LAUNCHER_TARGET_KICK_CLOSED true`；
- 两边 `LAUNCHER_OK`。

证据：`platform-results/2026-11-24_rpc04-outbound/`（`01`–`08` 为用例与构建日志；
**两进程现场输出当时没有落盘，事后无法恢复**，这条结论目前只有下方叙述，重跑才能复核）。
这次验证踩到一条 Windows 坑：60441 被某进程的**出站连接**当成源端口占用，
表现是 `BindException: Address already in use` 而 `Get-NetTCPConnection -State Listen` 看不到任何人；
探针端口改用 16041–16043 后正常。

### 8.5 按用户位置推导路由（2026-11-24 15:44 完成）

**事实来源是既有的**：登录时写进 Redis 的 `sloc_<userId> = zoneResourceId_zoneId_hostPort`，
注销时删除。**不新建位置表**；只新增部署拓扑 `zonePeers=zoneId=host:port`。
（注意：值里的 `hostPort` 来自 `msConfig.xml` 的配置值，不是互调端口，所以路由**只用 zoneId**。）

| 位置 | 内容 |
|---|---|
| `UserLocationLookup` / `RedisUserLocationLookup` | 读 `sloc_`，只认「两段都是正整数」的值；查不到 / Redis 异常 → 空（不猜） |
| `ZoneUserCallRouter` | 查到位置 → 只问 `zonePeers[zoneId]`；查不到 → 退回 `peers`；知道区没配对端 → `NO_ROUTE` |
| `UserCallDispatcher` | 新增 `NO_ROUTE` 结论；路由异常**不**去问任何对端 |
| `UserCallConfig` | 新增 `zonePeers`（一个区只能配一台；重复/非法一次报出） |
| `AdminHandler_KickOutUser` | 汇总增加 `noRoute=N`；有 `noRoute` 时结果码 `17` |

**判据**：`ZoneUserCallRouterTest`(4) + `RedisUserLocationLookupTest`(4) + `UserCallConfigTest`(3 新增)
+ `UserCallDispatcherTest`(1 新增) + `AdminHandler_KickOutUserTest`(1 新增)；一次 1:1 注入
（已知区未配对端改为退回候选 → 只红 `knownZoneWithoutPeerIsNoRoute`）。

**两进程实测**（A 只配 `zonePeers=18=…`，`peers` 为空）：
A 读 `sloc_180021` → zone 18 → `127.0.0.1:16043` → `kicked=true detail=127.0.0.1:16043`；
B 侧 `已踢下线` + `LAUNCHER_TARGET_KICK_CLOSED true`；离线 id → `noRoute=1` + 结果码 `17`。
**`peers` 为空是这条证据的关键**：不走位置查询只可能回 `USER_OFFLINE`。
证据：`platform-results/2026-11-24_rpc04-outbound/06-route-tests.log` 与 `07-sensitivity-route.log`；
两进程现场同上（未落盘）。

**本片的坑**：B 的 `--hold-seconds=120` 在两次工具调用之间就到期了，A 查位置时它已下线并删了
`sloc_`，于是被判成 `UNKNOWN_LOCATION` —— 看起来像读取坏了，其实是目标不在线。跨调用编排要给足
保持时间（本次 300 秒），或两个进程放同一次调用里启动。

### 8.6 仍未做

1. **不可丢操作**（发奖/补偿）：必须先有持久化与业务幂等，见
   `platform-refactor-plan-12-extension-roadmap.md` §12.2。
2. **真实客户端**：配置握手的 cmd 与载荷已冻结，接入时只换外壳。
3. **更细的路由维度**（按战区分组）：换一个 `UserCallRouter` 实现即可，协议与投递器不动。
