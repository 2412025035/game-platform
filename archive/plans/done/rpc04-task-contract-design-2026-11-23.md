# RPC04 跨进程任务契约：设计草案（2026-11-23）

> 任务书 `platform-refactor-plan.md` 的 RPC04 原文是：「用户/区服有类型命令替换 RMI 事件与
> SerializableRunnable」。本文先把**现状核对**做完，再给出契约设计与迁移顺序。
>
> **状态（2026-12-13）**：本文档的施工项已**全部完成**。第一条链路（GM 跨进程踢人）于 2026-11-23/24 落地，
> 见 §6–§8；§9 列出的后续施工项（文档对账、进程内整理、通用按用户调用、口令校验收敛、去重表边界、操作登记）
> 于 2026-12-13 完成，各项的记录与验证结果见 §8.7–§8.9 与 §9.3。§1–§8 中与代码不符的表述已就地修正，
> 被取代的旧实现在原位置标明「已被取代」，不另起互相矛盾的章节。
> 以后新增按用户操作，按 §8.8 的四步接入，不需要再改本文档的设计。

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

以下为 **2026-12-13 清理之后的状态**（全仓检索，含测试）。

| 入口 | 位置 | 调用点 |
|---|---|---|
| `UserSerialDispatch.post(userId, Runnable)` | `user/UserSerialDispatch.java:49` | 进程内投递的唯一出口 |
| `UserSerialDispatch.postIfStillOnline(userId, getter, Consumer)` | `user/UserSerialDispatch.java:84` | 下面这个方法的实现：执行时再确认玩家仍在线，已下线则什么都不做 |
| `UserService.runIfOnlineInZoneUnit(Long, ZoneUnit, Consumer)` | `user/UserService.java:442` | `ZoneOpenDayScheduler:124`（开服天数变化） |

`runIfOnline*` 现在只剩这 1 个 public 方法。收敛前的另外 6 个（`runIfOnlineInCurrentProcess` / `runIfOnlineInZone` /
三参 `runIfOnline` / `runIfOnlineOrOffline` / `runIfOnline(Long, LocalUserJob)` / `runIfOnline(Long, Consumer)`）与
`LocalUserJob` 一组三个类已删除；`runIfOnline(Long, Consumer)` 唯一的调用者是一个从未注册的定时任务
（`createJobContextForTotalOnlineSecond`）及其零订阅者的事件，也一并删除。删除依据与验收见 §9.3 的 P1。

**投递语义（现状）**：`UserSerialDispatch.post` 返回 `SUCCESS` 只代表**已入队**（不保证已执行）；
actor 与 lane 都不可用时返回 `EXCEPTION` 并打 WARN（不静默丢弃）。失败后的处置由调用方决定
（`runIfOnlineInZoneUnit` 投不出去时只记一条 WARN：开服天数下一次变化时会再通知）。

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
| **幂等 / 去重** | 请求带 `requestId`，接收方按容量 64 的 FIFO 去重；表里记的是**结论**而不是「见过」，并绑定**请求内容的指纹**：`begin(requestId, 指纹)` 一次判定并占位 → 执行 → `complete(requestId, 指纹, 结论)`（首版是 `firstSeen`，2026-11-24 改为记结论，2026-12-13 加内容绑定，见 §8.1 与 §8.7） | 同一 `requestId`、同一内容重发，对端**不重复执行**，并回与第一次相同的结论（`OK` / `USER_OFFLINE` / `EXECUTION_FAILED`）；第一次仍在执行中回 `DUPLICATE`；同一 `requestId` 换了内容回 `REQUEST_ID_CONFLICT`，不执行也不重放 |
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

- 调用方生成 `requestId`，接收方按容量 64 的 FIFO 去重；表里记的是**结论**而不是「见过」
  （`tryBegin` → 执行 → `complete`，见 §8.1）；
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

1. **收敛重载**：把 `UserService` 的 7 个 public `runIfOnline*` 收成 1 个（`runIfOnlineInZoneUnit`）—— **已完成 2026-12-13**，见 §9.3 的 P1；
2. **去掉 `LocalUserJob` 抽象** —— **已完成 2026-12-13**，见 §9.3 的 P1。原文的两个调用点（`UserOnlineRecord`、`ZoneOpenDayScheduler`）
   改成具名方法（例如 `postOnlineRecordSave(userId)` / `notifyZoneOpenDaysChanged(userId)`），
   这样「投递失败怎么处理」写在调用点，而不是藏在 `LocalUserJob4User` 里；
3. **更新登记表**：`archive/module-docs/mainserver/external-dependencies.md` §2.4.3 的六步表逐条标注
   「已完成 / 已失效（userjob 路径已删）」，避免下一个人按过期的步骤做事 —— **已完成 2026-12-13**：
   该表上方已加逐条状态（第 1、2、4、5、6 步已完成，第 3 步已失效）。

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
| 去重 | `RequestIdDedup`：容量 64 的 FIFO；首版是 `firstSeen(id)`（第一次见才执行），2026-11-24 改为「先占位、执行后记结论」，见 §8.1 |

**两条硬约束（已写成用例）**：

1. **长度必须在分配之前校验**：伪造的 `0x7fffffff` 长度会让对端分配 2GB（`OutOfMemoryError`
   不在异常处理范围内）。用例用「略超上限」与「`Integer.MAX_VALUE`」两条分别覆盖
   （前者做敏感性验证，后者不打爆测试 JVM）；
2. **尾部多余字节必须拒绝**：那说明两端版本不一致；静默忽略会让新字段永远读成默认值。

**下一步**：`mainserver` 侧注册处理器（踢人 + 去重 + `USER_OFFLINE` 显式返回）+ 路由策略
（`UserCallRouter`）+ GM `kick_out_user` 接入跨进程 + 探针判据。

**2026-11-24 追加：入站处理器已落地** —— `mainserver/.../peer/PeerKickOutOperation`：

- 实现 `UserCallContract`，经 `PeerOperations.register(...)` 逐操作登记（操作名由契约生成，
  用例断言它等于 `user.call.kickOut`）；
- 口径（首版）：**先去重再执行**（命中 → `DUPLICATE` 且不执行；后被 §8.1 的「重放第一次的结论」取代）→ 踢本进程在线用户 → `OK`；
  用户不在本进程 → `USER_OFFLINE`（**不抛异常**，否则调用方会把它当「对端坏了」重试）；
- 接线：落地时在 `EngineRuntimeExtension.startPeerService()`（现已迁到 `PeerExtension.init()`），在 `PeerService.startIfConfigured` **之前**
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
| 「超时 ≠ 未执行」 | `archive/plans/done/dependency-exit.md` §6.7c（广播实测） | 判据照抄 |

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
| `peers` | 候选对端 `host:port`，**顺序 = 询问顺序**；2026-12-02 起只在解析不出玩家位置时才按它询问（即 `fallbackPeers`），空 = 解析不出位置时回 `UNKNOWN_LOCATION` |
| `deadlineMs` | **每台**的单次超时（缺省 2000；不提供无限等） |
| `token` | 配了则入站校验、出站携带；空 = 不校验（内网信任） |

- **默认只问本地**：本进程没有节点 id、或 `nodeconfig` 为空时只问本地（单服部署的常态）；
  两者都有时，即使不设属性也会按拓扑自动路由（2026-12-02 起，见 §8.5）。未配置也会装一个
  `UserCallDispatcher.localOnly(...)`，让显式 user id 在任何部署下走同一条「本地优先」路径；
- **配了就必须生效**：未知键、非法端口、非正超时一次报出全部问题；配置坏了由
  `startPeerService` 记 ERROR 并**不登记入站**（失败方向是「拒绝远程踢人」，不是静默放开）。

### 8.3 出站与 GM 接线

| 位置 | 内容 |
|---|---|
| `UserCallDispatcher.grpcCaller(config)` | 每台新建 `PeerCallClient`、用完关闭（与广播同取舍）；`REJECTED`（如 `BAD_TOKEN`）与传输故障都**抛**，不能被折成「不在线」 |
| `UserCallRuntime` | 进程级持有者（与 `ReloadBroadcastRuntime` 同款）；启动装、关闭拆 |
| `PeerExtension`（落地时在 `EngineRuntimeExtension.startPeerService`，2026-12 迁入独立扩展） | `init()` 里读配置 → 登记入站（带 token）→ 装投递器；`destroy()` 里拆 |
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

证据：`platform-results/2026-11-24_rpc04-outbound/`（`01`–`08` 为用例与构建日志）。
两进程现场输出为 `07-two-proc-a-initiator.log` 与 `08-two-proc-b-target.log`。
**2026-12-13 核对**：A 侧第 124 行 `LAUNCHER_PEER_KICK userId=180021 ok=true`、第 249 行 `LAUNCHER_OK`；
B 侧第 152 行 `LAUNCHER_TARGET_KICK_CLOSED true`、第 207 行 `LAUNCHER_OK`。
（当时记的「两进程现场没有落盘、无法复核」已不成立。）
这次验证踩到一条 Windows 坑：60441 被某进程的**出站连接**当成源端口占用，
表现是 `BindException: Address already in use` 而 `Get-NetTCPConnection -State Listen` 看不到任何人；
探针端口改用 16041–16043 后正常。

### 8.5 按用户位置推导路由（2026-11-24 首版；2026-12-02 起被拓扑推导取代）

**当前实现（2026-12-13 核对代码，以此为准）**：`peer.ZoneUserCallRouter` 不再读 Redis，
也不需要手工配置「区 → 机器」。推导链是 **`userId → 原始区号 → 合服单元 → nodeId → nodeconfig.peerHostPort`**，
四步各有唯一来源（玩家 id 的十进制区号前缀、拓扑快照、`ZoneUnit.NodeId`、`nodeconfig`）。

| 位置 | 当前内容 |
|---|---|
| `ZoneUserCallRouter` | 解析出唯一节点 → 只问那一台；命中本机节点 → 返回空列表（只问本地，不通过网络调自己） |
| 同上，归属快照优先 | 有 `PlacementSnapshot` 时按它给的 `ownerNodeId` 路由；单元已栅栏 / 无主 → `NOT_OWNER`，**不**回落到静态 `ZoneUnit.NodeId` |
| 同上，三种失败 | `NO_ROUTE`（知道单元，但拿不到该节点的互调地址）、`UNKNOWN_LOCATION`（id 非法 / 区号未登记 / 快照不可用，且没有候选清单）、`NOT_OWNER` |
| `UserCallConfig` | 只剩三个键：`peers`（现为解析不出位置时的 `fallbackPeers`）、`deadlineMs`、`token`；`zonePeers` 已删除 |
| `PeerExtension.installUserCall` | 没有节点 id 或 `nodeconfig` 为空 → 只装「只问本地」的投递器；否则自动推导 |
| `UserCallDispatcher` / `AdminHandler_KickOutUser` | 路由异常**不**去问任何对端；汇总里增加 `noRoute=N`，有 `noRoute` 时结果码 `17` |

证据：`11-zone-routing-a-initiator.log` 第 125–139 行、`12-zone-routing-b-target.log` 第 106 行
（2026-12-13 核对：`kicked=1 … detail=127.0.0.1:16043`；离线 id → `noRoute=1`、结果码 `17`；
B 侧 `LAUNCHER_TARGET_KICK_CLOSED true`）。

**首版实现（2026-11-24，已被取代，仅作历史记录）**：

**事实来源是既有的**：登录时写进 Redis 的 `sloc_<userId> = zoneResourceId_zoneId_hostPort`，
注销时删除。**不新建位置表**；只新增部署拓扑 `zonePeers=zoneId=host:port`。
（注意：值里的 `hostPort` 来自 `msConfig.xml` 的配置值，不是互调端口，所以路由**只用 zoneId**。）

| 位置 | 首版内容（现状） |
|---|---|
| `UserLocationLookup` / `RedisUserLocationLookup` | 读 `sloc_`，只认「两段都是正整数」的值；查不到 / Redis 异常 → 空（不猜）。**两个类现已删除** |
| `ZoneUserCallRouter` | 查到位置 → 只问 `zonePeers[zoneId]`；查不到 → 退回 `peers`；知道区没配对端 → `NO_ROUTE` |
| `UserCallDispatcher` | 新增 `NO_ROUTE` 结论；路由异常**不**去问任何对端 |
| `UserCallConfig` | 新增 `zonePeers`（一个区只能配一台；重复/非法一次报出）。**键现已删除** |
| `AdminHandler_KickOutUser` | 汇总增加 `noRoute=N`；有 `noRoute` 时结果码 `17` |

**判据**：`ZoneUserCallRouterTest`(4) + `RedisUserLocationLookupTest`(4) + `UserCallConfigTest`(3 新增)
+ `UserCallDispatcherTest`(1 新增) + `AdminHandler_KickOutUserTest`(1 新增)；一次 1:1 注入
（已知区未配对端改为退回候选 → 只红 `knownZoneWithoutPeerIsNoRoute`）。

**两进程实测**（A 只配 `zonePeers=18=…`，`peers` 为空）：
A 读 `sloc_180021` → zone 18 → `127.0.0.1:16043` → `kicked=true detail=127.0.0.1:16043`；
B 侧 `已踢下线` + `LAUNCHER_TARGET_KICK_CLOSED true`；离线 id → `noRoute=1` + 结果码 `17`。
**`peers` 为空是这条证据的关键**：不走位置查询只可能回 `USER_OFFLINE`。
证据：`platform-results/2026-11-24_rpc04-outbound/06-route-tests.log` 与 `07-sensitivity-route.log`；
两进程现场为同目录的 `11-zone-routing-a-initiator.log` 与 `12-zone-routing-b-target.log`（核对结果见本节开头）。

**本片的坑**：B 的 `--hold-seconds=120` 在两次工具调用之间就到期了，A 查位置时它已下线并删了
`sloc_`，于是被判成 `UNKNOWN_LOCATION` —— 看起来像读取坏了，其实是目标不在线。跨调用编排要给足
保持时间（本次 300 秒），或两个进程放同一次调用里启动。

### 8.6 不在本文施工范围内的三项

这三项不是 RPC04 的待办：第 1 项有专门的文档，第 3 项目前没有需求，第 2 项在接入时处理。

1. **不可丢操作**（发奖/补偿）：必须先有持久化与业务幂等，见
   `platform-refactor-plan-12-extension-roadmap.md` §12.2。
2. **真实客户端**：配置握手的 cmd 与载荷已冻结，接入时只换外壳。
3. **更细的路由维度**（按战区分组）：换一个 `UserCallRouter` 实现即可，协议与投递器不动。

### 8.7 去重表绑定请求内容（2026-12-13 完成）

**缺陷**：去重表只按 `requestId` 判重，不记录请求内容。调用方如果给两个**不同**的请求配了同一个 id
（例如一批操作共用一个 id、只改了目标用户），第二个请求会被当成第一个的重试：不执行，并把**第一个的结论**
回给它 —— 「用户 A 不在线」被回给了用户 B 的请求。`platform-refactor-plan-12` 开头的「共同前置」把这一点
列为不能用于财产操作的原因之一。

**修复**（取代 §8.1 的 `tryBegin` / `completedOutcome` 两步接口；**线格式不变**，指纹在接收方由解码后的字段算出）：

| 位置 | 改动 |
|---|---|
| `RequestIdDedup` | 每条记录同时存「请求内容的指纹」；`begin(requestId, 指纹)` 在同一次加锁内判定并占位，返回 `EXECUTE` / `REPLAY(结论)` / `IN_PROGRESS` / `CONFLICT`；`complete(requestId, 指纹, 结论)` 记结论；新增 `evictions()` 淘汰计数 |
| `KickOutRequest` | 新增 `contentFingerprint()`（用户 + 提示） |
| `KickOutReply` | 新增原因码 `REQUEST_ID_CONFLICT`：同一 `requestId` 配了不同内容，既不执行也不重放 |
| `PeerKickOutOperation` | 改用 `begin` 的判定；发生淘汰时打一条带累计数的 WARN |

**为什么用应答里的原因码，而不是互调层的 `REJECTED`**：出站投递器的规则是「不是 `USER_OFFLINE` 的结论都算失败、
不能当成不在线」。应答级的原因码落在这条规则里，投递器不用改；调用方拿到 `REQUEST_ID_CONFLICT` 会看到失败明细，
而不是「这个人不在线」。原样重发仍会得到同样的结论，调用方需要为不同的内容换一个新的 `requestId`。

**判据**：`RequestIdDedupTest` 9 → 14 条；`PeerKickOutOperationTest` 7 → 8 条（新增「同一 `requestId` 换用户：
不执行、不重放、回 `REQUEST_ID_CONFLICT`」）。`server-rpc` 全量 251 条、`mainserver` 全量 1117 条，均 0 失败。
1:1 注入：去掉指纹比对 → 只红 `sameIdWithDifferentContentIsRejectedWhileInProgress` 与
`sameIdWithDifferentContentIsNotReplayedAfterCompletion`。

**仍未处理**（见 §9.3 的 P3）：容量 64 的窗口本身没有变大，也不落盘。

### 8.8 通用的「对某个玩家的一次调用」（2026-12-13 完成）

**需求（用户 2026-12-13）**：另一台服务器对玩家做什么，需要的是一种**类似 RPC 的通用调用**；
具体做什么由业务场景决定，平台不预设操作。

**改动前的状况**：出站投递器 `UserCallDispatcher` 从本地执行、对端调用到结论汇总，全部写死为踢人
（`LocalTarget.kickOut`、`PeerCaller` 返回 `KickOutReply`、`kickOut(...)`）。加第二个按用户操作就得再写一套。

**改动**（`mainserver` 的 `peer` 包）：

| 位置 | 内容 |
|---|---|
| `UserCall<REP>`（新接口） | 业务对「一次调用」的描述：操作名、编解码、幂等键、参数、本地执行，以及怎么读应答（「完成了」「这个进程没有该玩家」） |
| `UserCallDispatcher.call(userId, call)`（新方法） | 通用流程：请求先编码并校验 → 本地执行 → 按 `UserCallRouter` 的候选逐个问对端 → 汇总结论；结论是 `Result<REP>`：`COMPLETED` / `USER_NOT_HERE` / `NO_ROUTE` / `FAILED` |
| `UserCallDispatcher.kickOut(...)` | 保留原签名与返回形状，改为通用流程上的一个用法（`KickOutCall`）；GM `kick_out_user` 与它的用例不变 |
| `PeerCaller` | 改为通用签名：收到已编码的请求负载，返回 `PeerResult`；`grpcCaller(config)` 相应调整，口令与超时的处理不变 |

**业务接入一个按用户操作的四步**（详见 `UserCall` 的类注释）：① 在 `server-rpc` 定义契约方法与编解码；
② 在目标进程登记入站处理器，玩家不在本进程时返回「不在这里」的应答而不是抛异常；③ 实现一个 `UserCall`；
④ `UserCallRuntime.current().orElseThrow().call(userId, myCall)`。

**一处行为变化**：请求现在在本地执行**之前**就编码并校验。以前提示超长的踢人请求会先把本地的人踢掉再报错；
现在参数不合法时本地与对端都不会执行。

**判据**：`UserCallDispatcherTest` 10 → 15 条（其中 4 条用第二个、与踢人无关的假操作验证通用路径）；
`AdminHandler_KickOutUserTest` 8 条保持通过。1:1 注入：去掉「未知应答不算不在线」的判断 → 3 条用例变红
（通用路径 1 条、踢人路径 2 条）。`mainserver` 全量 1122 条中有 1 条失败（`StorageModeCoverageTest`），
它比对的是 `db/schema` 与 `misc` 的写模式登记，由同一时段仓库里别处正在进行的邮件相关改动引起，与本次改动无关。

### 8.9 口令校验收敛（2026-12-13 完成）

**改动前的状况**：7 个入站操作（踢人、账号解析、实名、用户解析、物品快照 / 发放 / 兑换）的 `bind(...)`
里各有一份相同的「口令不对就拒绝」包装代码。七份副本任何一份写错，都只在那一个操作上出问题。

**改动**（`mainserver`）：新增 `peer.TokenGuard.guard(handlers, expectedToken)`，7 处改为调用它；
配置刷新广播随后也并入（见下文）。规则没有变：

| 规则 | 说明 |
|---|---|
| 空口令 = 不校验 | `null`、空串、纯空白都原样返回处理器（与跨服互调同级别，内网信任） |
| 口令两侧空白不算 | 配置里的口令带空白时，对端按不带空白的值发来也能通过 |
| 不匹配回 `REJECTED/BAD_TOKEN` | 不是静默成功，也不是 `FAILED`（后者会让调用方当成「对端坏了」去重试） |
| 在去重与业务之前拒绝 | 错口令连去重表都不写 |

**配置刷新广播也已并入**：`reload.config`（`PeerReloadOperation`）不走契约绑定，没有「操作名 → 处理器」的表可以包装，
所以 `TokenGuard` 另外提供一个只校验单次调用的入口 `TokenGuard.require(operation, call, token)`，`guard` 内部也调用它。
配置刷新的处理流程改为调用这个入口，现有用例的调用方式没有变。

这带来一处行为变化：配置里的口令两侧带空白时，配置刷新现在也会忽略空白，与其它操作一致（以前是严格比对）。

**判据**：新增 `TokenGuardTest` 5 条（空口令不校验、错口令在业务之前拒绝、对口令放行、空白不算、
每个操作都被包到且顺序不变）；7 个操作原有的口令用例保持通过；`PeerReloadOperationTest` 新增 2 条
（口令两侧空白不算、纯空白等于没配口令）。把 `require` 里的比对改成恒通过后，有 5 条用例变红
（配置刷新 2 条、`TokenGuard` 2 条、踢人 1 条）。

**验证方式的说明**：收敛到 7 个操作时，`mainserver` 整体编译因仓库中同时进行的邮件与资源配置相关改动而失败
（报错的是 `ResourceDbConfigLoader`、`MailboxService`、`ShardedMailboxStore`，均不在本次改动内），
所以当时是把改动的 8 个主代码文件单独编译，再单独运行相关用例（11 个用例类、96 条全部通过）。

配置刷新并入之后，整体构建已恢复，`mainserver` 全量结果：1132 条，0 失败、0 错误、30 跳过。
由于本地仓库里的 `misc` 还是旧版本，单独构建 `mainserver` 会编译失败，
要用 `mvn -B -o -pl mainserver -am test` 带上游模块从源码一起构建。

## 9. 后续规划（2026-12-13 按代码核对）

> 本节是**当前有效的施工计划**；§1–§8 是历史设计与落地记录，其中与代码不符的地方列在 §9.1。
> 核对方式：全仓 `*.java` 检索 + 逐文件阅读，未运行构建与用例。

### 9.1 文档与代码不一致清单（先对账，再施工）

| # | 文档位置 | 文档说法 | 代码现状 |
|---|---|---|---|
| 1 | `plan-status.md` 本文档一行 | 📝 草案「只定契约与判据，尚未写代码」 | §6–§8 已落地：契约、入站、出站、GM 接线、路由及用例均在 |
| 2 | §2「仍在用」表 | 5 个 `runIfOnline*`，行号 392–447 | 7 个 public 方法，位于 `UserService.java:445–500` |
| 3 | §3.2 / §3.4 / §6「去重」 | `firstSeen(id)` = 第一次见才执行 | 已被 §8.1 取代：`tryBegin` → 执行 → `complete(id, 结论)`；重放第一次的结论 |
| 4 | §8.5 路由 | 读 Redis `sloc_` + 手工 `zonePeers=zoneId=host:port` | `ZoneUserCallRouter` 改为「userId → 区号 → 合服单元 → nodeId → `nodeconfig.peerHostPort`」四步推导，归属快照优先；配置里的 `peers` 现在只是解析不出位置时的 `fallbackPeers` |
| 5 | §8.3 / §8.5 原因码 | `NO_ROUTE` / `USER_OFFLINE` | 另有 `UNKNOWN_LOCATION`（不知道属于哪个单元）、`NOT_OWNER`（单元已被栅栏 / 无主） |
| 6 | §6 / §8.3 接线位置 | `EngineRuntimeExtension.startPeerService()` | 已迁到 `PeerExtension.init()`（见 `engine-runtime-extension-split-plan-2026-12-12.md`） |
| 7 | §8.4 / §8.5 证据 | 「两进程现场输出当时没有落盘」 | `platform-results/2026-11-24_rpc04-outbound/` 下已有 `07-two-proc-*`、`08-two-proc-*`、`11-zone-routing-*`、`12-zone-routing-*` 四份日志（2026-12-13 已核对，四份里都有通过标记） |
| 8 | §5「下一步」与 §8.6 | 下一条操作待选；`UserCallContract` 只需管踢人 | 互调面上按操作名前缀分 5 组，共 9 个契约接口、9 个契约处理器（另有不经契约接口的配置刷新广播 `reload.config`），见 §9.2；本文最初只登记了其中 1 个 |

处理状态（2026-12-13）：第 1–8 项已全部处理（第 8 项由 §9.2 补登），本表保留作对照。

### 9.2 已落地的互调操作一览（补登，§12.1 要求的登记项）

| 操作名 | 入站处理器（`mainserver`） | 口令 | 重发同一个幂等键 | 成功时点 | 去重方式 | 持久化 |
|---|---|---|---|---|---|---|
| `user.call.kickOut` | `peer.PeerKickOutOperation` | 校验 | 可以。同键同内容回第一次的结论；同键不同内容回 `REQUEST_ID_CONFLICT`；第一次仍在执行回 `DUPLICATE`（不算成功） | 本进程把该玩家踢下线后回 `OK`；玩家不在本进程回 `USER_OFFLINE` | 内存去重表，容量 64，先进先出；记录结论与请求指纹（§8.7） | 无，重启后表清空 |
| `user.resolveOrCreate` | `user.login.PeerUserResolveOperation` | 校验 | 可以。重复调用返回已有的同一个 `userId` | 「账号 + 区」映射行与角色数据行都写入后返回 | 数据库唯一键裁决并发建号；没有内存去重，也没有幂等键 | 数据库。映射已写、角色数据未写时，下次调用会补齐 |
| `account.resolveOrCreate` | `user.account.PeerAccountResolveOperation` | 校验 | 可以。重复调用返回同一个账号 id | 渠道映射、账号行、账号数据行都写入后返回 | 数据库主键（渠道 + 第三方账号）；没有幂等键 | 数据库。账号行缺失时，下次调用会补齐 |
| `account.authIdCard` | `user.account.PeerAuthIdCardOperation` | 校验 | 可以。已实名的账号再调用回 `ALREADY_AUTHENTICATED`，不覆盖 | 身份证写入账号表后回 `OK` | 查账号表里是否已有实名；没有幂等键 | 数据库。写入成功之前，每次重发都会再调一次第三方核验 |
| `user.item.snapshot` | `user.item.PeerItemSnapshotOperation` | 校验 | 可以，只读不写 | 返回快照即结束；读的是所有者内存或已落库的值，应答的 `source` 字段标明是哪一种 | 不需要 | 不写任何数据 |
| `user.item.grant` | `user.item.PeerItemGrantOperation` | 校验；只在物品写服务可用时登记 | 按**原 `commandId`** 重发。同键不同内容回 `REJECTED/COMMAND_CONFLICT`。`FAILED` 表示结果未知，要按原 `commandId` 重查，不能换号重发 | 玩家在线：`COMMITTED` 表示已在内存中生效，**尚未落库**，进程崩溃最多丢约 1.2 秒内的变更。玩家离线：`COMMITTED` 加 `MAILED` 表示邮件已入库，等玩家领取 | 在线：物品写服务按 `commandId` 查命令记录，内容相同就返回上次的结论，内容不同回 `COMMAND_CONFLICT`。离线：邮件表的唯一键（用户 + 来源命令号），内容不同会抛异常 | 在线：库存由游戏服按自己的节奏批量落库。离线：邮件表 |
| `user.item.exchange` | `user.item.PeerItemExchangeOperation` | 校验；只在物品写服务可用时登记 | 按**原 `exchangeId`** 重发。只扣未发（`DEDUCTED_ONLY`）时必须用同一个 `exchangeId` 重发，不会重复扣；同键不同内容回 `CONFLICT`；`NEEDS_RECONCILE` 表示要人工对账 | 扣减与发放都完成后回 `COMPLETE` | 一笔兑换对应两条命令记录（扣减、发放各一条），用 `exchangeId` 加后缀区分 | 命令记录表 |
| `user.mail.deliver` | `peer.PeerMailDeliverOperation` | **不校验**（登记时没有传口令） | 按原 `sourceCommandId` 重发；已投递过回 `DUPLICATE`，这是正常结果；同键不同内容会抛异常，调用方收到 `FAILED` | 邮件行写入后返回邮件 id | 邮件表的唯一键（用户 + 来源命令号），先查再写；处理器不做内存去重 | 邮件表 |
| `user.mail.send` | `peer.PeerMailSendOperation` | 校验 | 按原 `sourceCommandId` 重发；已投递过回重复结论；同键不同内容回 `REJECTED/SOURCE_CONFLICT` | 邮件行写入后返回邮件 id | 与 `user.mail.deliver` 相同（邮箱服务按用户 + 来源命令号查重） | 邮件表 |

登记范围（2026-12-13，逐个读处理器代码得出）：

- 上表按操作名前缀分 5 组（`user.call`、`user.mail`、`user.item`、`user`、`account`），共 9 个契约接口、9 个契约处理器。
  本文档只覆盖 `user.call.kickOut` 一行；其余见各自的专项文档（`generic-item-system-2026-11-24.md`、`login-gateway-plan.md`）。
- §12.1 要求的七项里，目标维度（按用户或按账号，见上表操作名）、权限（口令）、可否重试、成功时点、持久化要求在上表；
  载荷版本与调用顺序见下面两张表。七项都已登记。
- **`user.mail.send` 已接入启动流程**（2026-12-13 核对时还没有，之后由邮件相关的工作在 `PeerExtension` 里登记）。
  它不在本文档的施工范围内，本表只登记它的现状。
- **`user.mail.deliver` 不校验口令**：它是唯一一个登记时不带口令的写操作，邮件可以带物品附件。
  这不属于本文档的施工项：它的调用方是跨服进程，而跨服设计（`cross-server-sharding-design-2026-12-07.md` §7.2）
  只要求通道 B（实时调用）校验口令，通道 A（邮件）没有要求；跨服一侧目前也没有口令配置，调用时不发口令。
  要给它加口令，需要先在跨服设计里定下来，并在跨服模块里增加配置。在定下来之前，游戏服的口令配置不要套用到它身上，
  否则配了口令的部署里，跨服发邮件会被全部拒绝。
- 口令：踢人、账号解析、实名、用户解析、物品三类操作共用一份口令配置（`UserCallConfig.token`），
  由 `TokenGuard` 统一校验（§8.9）；`user.mail.send` 登记时自带口令参数；`user.mail.deliver` 没有（见上一条）。

载荷版本（每个编解码器的第一个字节；规则是「改字段就把版本号加一，两端同时上线」，除特别说明外不兼容旧版本）：

| 操作名 | 请求版本 | 应答版本 |
|---|---|---|
| `user.call.kickOut` | 1 | 1 |
| `user.resolveOrCreate` | 2 | 2 |
| `account.resolveOrCreate` | 2 | 2 |
| `account.authIdCard` | 1 | 1 |
| `user.item.snapshot` | 1 | 2（接收方兼容版本 1） |
| `user.item.grant` | 1 | 1 |
| `user.item.exchange` | 1 | 1 |
| `user.mail.deliver` | 1 | 1 |
| `user.mail.send` | 1 | 1 |

调用顺序（两次调用先后到达时，会不会互相插队或读到一半的结果）：

| 操作名 | 同一目标的两次调用是否排队 | 依据 |
|---|---|---|
| `user.call.kickOut` | 不排队 | 处理器直接调用踢人，不经过玩家的串行执行点；重复踢没有副作用 |
| `user.resolveOrCreate`、`account.resolveOrCreate` | 不排队 | 并发建号由数据库的唯一键裁决，谁先写入谁生效 |
| `account.authIdCard` | 不排队 | 以数据库里已有的实名为准，已实名就不覆盖 |
| `user.item.snapshot` | 不排队 | 只读。读玩家内存时取的是同一刻的完整状态；退到读落库数据时是按物品类型逐个读的，可能跨版本 |
| `user.item.grant`、`user.item.exchange` | 排队 | 同一玩家的写操作经写闸门串行：在线时交给该玩家的串行执行点，离线时按玩家加锁 |
| `user.mail.deliver`、`user.mail.send` | 不排队 | 每次调用只插入一行，行与行之间没有先后依赖 |

上面两张表是按代码现状登记的，没有新增代码。

### 9.3 施工项

#### P0 文档对账（不动代码）

**状态（2026-12-13）**：P0-1 至 P0-5 全部完成。

| 项 | 内容 | 状态与依据 |
|---|---|---|
| P0-1 | 按 §9.1 就地修正 §2 / §3.2 / §3.4 / §6 / §8（§12.5：旧状态就地改，不在文末追加互相矛盾的结论） | **已完成** |
| P0-2 | 核对 §9.1 第 7 项的四份日志后改写 §8.4 / §8.5 的证据段 | **已完成**：四份日志里都有通过标记 |
| P0-3 | §9.2 表补齐「可否重试 / 成功时点 / 去重 / 持久化」四列 | **已完成**：9 个处理器逐个读过，去重的内部实现（物品写服务、邮箱服务）也核对过；§12.1 的七项登记齐，表见 §9.2 |
| P0-4 | 完成 §4 第 3 项：`archive/module-docs/mainserver/external-dependencies.md` §2.4.3 六步表逐条标注「已完成 / 已失效」 | **已完成**：该表上方加了逐条状态 |
| P0-5 | `plan-status.md` 本文档行改为 🚧 并指向 §9 | **已完成** |

注意：`external-dependencies.md` 原先只用回车符分行，git 把整个文件当成一行，任何改动在差异里都显示为整行替换。
2026-12-13 已统一为回车换行（与仓库其它文档一致），之后可以按行编辑。

#### P1 进程内整理（§4 第 1、2 项；低风险，不动协议）

**状态：已完成（2026-12-13）**。实际改动：

| 位置 | 改动 |
|---|---|
| `UserSerialDispatch` | 新增 `postIfStillOnline(userId, onlineUserGetter, work)`：投给该用户的串行执行点，**执行时**再确认玩家仍在线，已下线则什么都不做（不抛异常） |
| `UserService` | 删除 `runIfOnlineInCurrentProcess` / `runIfOnlineInZone` / 三参 `runIfOnline` / `runIfOnlineOrOffline` / `runIfOnline(Long, LocalUserJob)`；`runIfOnline*` 只剩 2 个 public 方法（`:442`、`:459`） |
| `ZoneOpenDayScheduler:124` | 改调 `runIfOnlineInZoneUnit`，不再把裸 `Function` 传出去 |
| `user/job/` | 删除 `LocalUserJob` / `LocalUserJob4User` / `SimpleCannotDropLocalUserJob`；包说明与 `mainserver/docs/own-engine-deployment.md` 同步 |

验收：`UserSerialDispatchTest` 4 → 8 条；`mainserver` 全量 **1116 条，0 失败、0 错误、30 跳过**
（改动前基线 1112 条）。1:1 注入：去掉「仍在线才执行」的判断 → 只红
`shouldDoNothingWhenTheUserLoggedOutBeforeTheWorkRuns`。

**与原计划的两处不同**：

1. **没有给 `UserOnlineRecord` 加投递失败计数**。开工时发现：每 60 秒的在线秒数任务
   `UserOnlineRecord.createJobContextForTotalOnlineSecond()` 在 `UserHandler.init()` 里**没有注册**
   （那里的注释写明它发的事件 `UserOnlineSecondChangeEvent` 全仓零订阅者）。所以 `UserOnlineRecord:69`
   这条路径在运行时不会执行，给它加计数没有意义；该调用点原样保留。
2. **未被启用的一组代码已删除（同日稍后，用户批准）**：`createJobContextForTotalOnlineSecond()`、
   `UserOnlineSecondChangeEvent`、只剩它一个调用者的 `runIfOnline(Long, Consumer)`，以及删除
   `LocalUserJob4User` 后已无任何引用的 `UserOfflineException`。删除后 `runIfOnline*` 只剩
   `runIfOnlineInZoneUnit` 一个；`postIfStillOnline` 仍被它使用，保留。

以下为改动前的核对与取舍依据（保留作记录）。

改动前的现状（全仓检索，含测试）：

- `runIfOnline*` 共 7 个 public 方法；**有调用点的只有 2 个**：`ZoneOpenDayScheduler.java:124`（三参 `Function` 版）与 `UserOnlineRecord.java:69`（`Consumer` 版）；
- `runIfOnlineInCurrentProcess` / `runIfOnlineInZoneUnit` / `runIfOnlineInZone` / `runIfOnlineOrOffline`（直接调用）均为 **0 调用**；
- `UserOnlineRecord.java:69` **没有接返回值**：`SimpleCannotDropLocalUserJob` 名字里的「不可丢」在唯一调用点并没有被检查，失败只有 `UserSerialDispatch` 的一条 WARN；
- `LocalUserJob.canDrop()`（「可丢 / 不可丢」的标记）**全仓没有任何读取方**：原本读它的是外部引擎的 userjob（换机 / 关会话时决定待执行作业是扔掉还是先执行），该路径已于 2026-11-16 删除；
- `LocalUserJob4User.run()` 在执行时发现用户已下线会**抛 `UserOfflineException`**，主源码里没有任何地方按类型接它 —— 一个正常情况（玩家在 60 秒快照与执行之间下线）会以运行时异常的形式落进执行线程的通用异常处理。

| 项 | 内容 | 判据 |
|---|---|---|
| P1-1 | 删除 4 个零调用方法；保留 `runIfOnlineInZoneUnit(userId, zoneUnit, Consumer)` 与 `runIfOnline(userId, Consumer): ResultConst` 两个 | `UserService` 中 `runIfOnline*` 仅剩 2 个；全量构建通过 |
| P1-2 | `ZoneOpenDayScheduler:124` 改调 `runIfOnlineInZoneUnit`，不再把裸 `Function` 传出去 | 调用点不出现 `getOnlineUserGetter()` |
| P1-3 | 去掉 `LocalUserJob` / `LocalUserJob4User` / `SimpleCannotDropLocalUserJob`：`runIfOnline(Long, Consumer)` 改为经 `UserSerialDispatch.postIfStillOnline(...)` 直接投递；执行时玩家已下线则不执行 | 玩家下线时不再抛异常；`user/job/` 下不再有 `LocalUserJob*` |
| P1-4 | 同步 `user/job/package-info.java` 与 `mainserver/docs/own-engine-deployment.md` 的说明 | 包说明与实际类清单一致 |

验收：`mainserver` 全量用例 0 失败；做一次 1:1 注入（去掉「仍在线才执行」的判断 → 对应用例变红）。
（原计划里的「`UserOnlineRecord` 接住返回值并记失败计数」已取消，原因见本节开头的第 1 点。）

**`LocalUserJob` 三个类现在实际在做什么**：把一个 `Consumer<User>` 包成 `Runnable`，投给该用户的串行执行点，执行时重新取在线用户，取不到就抛异常。
包说明里写的「不可丢作业承载会话关闭后数据未落的收尾动作」对应的消费方已随 userjob 删除，`canDrop()` 无人读取，
所以**「不可丢」目前只是一句没有任何机制兑现的命名**。

**去除的收益**：

1. 去掉一个不成立的承诺：包说明警告「丢了就是数据丢失」，会让后来的人要么不敢动它，要么误以为真有保障；
2. 投递失败的处理从「藏在包装类里、调用点不看」变成「写在唯一调用点、结果被接住」；
3. 少一个接口、两个实现类、一个 `runIfOnline` 重载，以及它们在各处文档里的引用。

**去除的风险与对应做法**：

| 风险 | 说明 | 做法 |
|---|---|---|
| 执行期行为变化 | 现在用户在执行前下线会抛 `UserOfflineException`；直接写 `post` 后若不处理，会变成静默跳过 | 明确选「静默跳过」并写进注释：定时 tick 事件对已下线用户无事可做，下一周期也不会再投给他 |
| 没有用例钉住现状 | 全仓没有任何测试引用这三个类 | 先给新写法补用例（投递失败返回失败码、用户下线不抛异常），再删旧类 |
| 文档引用 | `mainserver/docs/own-engine-deployment.md`、`user/job/package-info.java` 等仍提到这三个类 | 同一次改动里一并更新 |
| 编译影响 | 仅 `UserService` 引用它们 | 全量构建即可验证 |

结论：风险低，收益主要是去掉误导性的语义；它是一次清理，除「调用点不接返回值」外不修复线上缺陷。

#### P2 按用户操作的地基

**状态（2026-12-13）**：P2-1、P2-2、P2-3 全部完成（见 §8.8、§8.9）。

用户的决定：需要的是一种**类似 RPC 的通用调用**，具体操作由业务场景决定。所以本项不再等某一条具体的操作，
而是把「加一个按用户操作要改投递器」这件事去掉 —— 现在加操作只需要实现一个 `UserCall`（见 §8.8）。

| 项 | 改动前的状况 | 状态 |
|---|---|---|
| P2-1 | `UserCallDispatcher` 的 `LocalTarget` / `PeerCaller` / `Outcome` / `kickOut(...)` 全部写死为踢人 | **已完成**：通用入口 `call(userId, UserCall)`，`kickOut` 是它的一个用法；路由与候选询问逻辑不变 |
| P2-2 | 口令校验在每个 `*Operation.register(token)` 里各写一遍（踢人、账号解析、实名、物品…） | **已完成**：收敛为 `peer.TokenGuard`，口径由 `TokenGuardTest` 守一次，见 §8.9 |
| P2-3 | `PeerKickOutOperation.register` 逐方法登记；契约多出一个方法、且其中某个操作名已被别的模块占用时，会出现「登记了一半」，而服务启动之后撤不回来 | **已完成**：新增 `PeerOperations.registerAll(操作名 → 处理器)`，先检查整组再登记；踢人操作改为用它。`PeerOperationsTest` 新增 4 条（整表登记成功、重名时一个都不登记、保留名拒绝、服务启动后拒绝）；去掉重名检查后只有「重名时一个都不登记」1 条变红 |

说明：其它入站操作仍是逐个登记。它们的契约目前都只有一个方法，两种写法的结果相同；
以后哪个契约多出方法，把登记处的循环换成 `registerAll` 即可。

验证的说明：这一步改完时，仓库里同时进行的邮件广播改动使上游 `misc` 模块编译不过
（报错的是 `JdbcMailBroadcastStore`，不在本次改动内），所以**没有**这一步之后的 `mainserver` 全量结果。
这一步是把改动的 3 个文件单独编译，再单独运行 6 个相关用例类（`PeerOperationsTest`、`PeerKickOutOperationTest`、
`TokenGuardTest`、`PeerReloadOperationTest`、`UserCallDispatcherTest`、`AdminHandler_KickOutUserTest`），
共 69 条全部通过。等上游恢复可编译后，用 `mvn -B -o -pl mainserver -am test` 重跑一次全量即可；
在此之前最近一次全量是 1132 条、0 失败（见 §8.9），它不包含这一步的改动。

**约束不变**：通用的是「怎么找到玩家所在的进程、怎么问、怎么汇总」，不是「传任意代码」。
每个操作仍然是有类型的契约方法 + 手写编解码，两端同时上线（见 §3.1 与 `platform-refactor-plan-12` §12.1）。
有副作用的操作（发奖 / 补偿）仍以 P4 的可靠投递为前置。

#### P3 去重表的三个已知边界（`platform-refactor-plan-12` 开头「共同前置」点名）

**状态（2026-12-13）**：第 1、2 行已处理（见 §8.7）；第 3 行不在本文范围。

| 边界 | 处理前的状况 | 处理 |
|---|---|---|
| 不绑定请求内容 | 同一 `requestId` 换了 `userId` 重发，会重放第一次的结论 | **已完成**：记录绑定内容指纹，同键不同内容回 `REQUEST_ID_CONFLICT`；用例已补 |
| 容量 64、FIFO 淘汰 | 被淘汰的 id 再出现会当「第一次」重新执行；**执行中的占位也会被淘汰** | **已加上报**：`evictions()` 计数，发生淘汰时处理器打 WARN。**已定（2026-12-13）：容量保持 64，不做配置项** —— 目前没有线上数据说明 64 不够；等日志里的累计淘汰数明显增长时再加配置 |
| 不落盘 | 重启后表清空 | 不在本篇做，归 `platform-refactor-plan-12` §12.2 |

**P3 的第一行是 P2 的前置**：这一点已满足，在有副作用的第二条操作上线前不必再为它等待。

#### P4 不可丢操作（发奖 / 补偿）

不在本文范围内。前置是 `reliable-delivery-design-2026-11-24.md` 与 `platform-refactor-plan-12` §12.2（持久接收、结果查询、业务幂等）。本文只保留指针，不预建队列。

#### P5 跨服（按战区）方向

**对账结果（2026-12-13）**：按战区的跨服调用已有自己的一套，不由本文的按用户投递器承载：

| 部分 | 位置 |
|---|---|
| 契约与路由接口 | `server-rpc` 的 `rpc.crossserver`（`CrossServerRouter` / `CrossServerContracts`） |
| 路由实现 | `crossserver` 模块的 `ShardedCrossServerRouter`、`server-rpc` 的 `WarZoneCrossServerRouter` |
| 游戏服侧网关 | `mainserver` 的 `crossserver.CrossServerGateway` / `CrossServerRouterGateway`，由两个扩展在启动时安装 |

游戏服的业务代码里目前**没有任何调用方**使用这套网关：`CrossServerRuntime.current(...)` 与
`CrossServerRouterRuntime` 只在 `crossserver` 包自己的扩展和用例里出现。它的设计与进度以
`cross-server-sharding-design-2026-12-07.md` 为准，本文不再重复。

所以「按战区」方向在本文里没有待施工项；有真实业务调用方时，按那份文档接入，不要在
`UserCallDispatcher` 上再加一种路由。

### 9.4 顺序与决策点

顺序（2026-12-13 更新）：P0、P1、P2、P3 的前两行、P5 的对账均已完成，**§9 的施工项已全部做完**。
P3 的第三行（去重表不落盘）与 P4（不可丢操作）按定义不在本文范围内，见各自的文档。

已定（用户 2026-12-13）：

- 过期章节**就地修正**，不保留原文另加指引 —— 已执行，见 §9.1 的处理状态；
- 去除 `LocalUserJob` 三个类 —— 已执行，见 P1 的完成记录；
- 去重表绑定请求内容（P3 第 1 行）—— 已执行，见 §8.7；
- 未启用的一组代码与无引用的 `UserOfflineException` 删除 —— 已执行，见 P1 的完成记录第 2 点；
- 「让另一个进程对某个玩家做某事」按**类似 RPC 的通用调用**提供，具体操作由业务场景决定 —— 已执行，见 §8.8。

目前没有待用户决定的事项。`user.mail.deliver` 不带口令一事已判定不属于本文档的施工项（见 §9.2）。
具体业务场景出现时，按 §8.8 的四步接入即可。

### 9.5 明确不做

- 不恢复 RMI、不传 `Serializable` / `Runnable`；
- 不建「发送任意代码」的通用通道；
- 不在去重表上叠加重试队列来冒充持久化投递；
- 不为「统一一下」而改写已经可用的进程内链路。
