# 通用房间制框架设计（Room Framework）

状态：**🚧 设计（2026-12-17；R0–R3 已落地，R4 进行中，进度见 §13）**。本文只确定设计与不变量。
2026-12-27 复核修正：§4.1 的房间 Actor 现状与匹配 Actor 落点、§12 的目录结构已按实际代码更新。
后续完整改造方案（去斗地主化 / RoomType 驱动 / 语义化房间 RPC / `RoomExecutor` future 化）见
`archive/plans/done/room-refactor-plan-2026-12-27.md`。
第一款落地游戏见 `doudizhu-h5-plan-2026-12-17.md`，客户端选型见 `archive/module-docs/client/h5-client-tech-stack-plan-2026-12-17.md`。

## 0. 一页摘要

**背景**：斗地主、棋牌、麻将等桌游共享同一套骨架：房间、座位、准备、开局、回合超时、
断线重连、托管、结算、再来一局。若每款游戏各写一遍，协议、并发和重连逻辑会重复且不一致。

**目标**：做一套**通用房间框架**，游戏规则以 `GameHandler` 插件接入：

1. 框架负责：房间生命周期、座位、匹配、超时、重连、托管、结算下发、推送视图投影。
2. 插件负责：发牌、回合推进、牌型校验、胜负与计分。
3. 房间内所有状态变更由**房间 actor 串行化**；跨线程只投递消息，不碰房间状态。
4. 所有下行推送按**观察者投影**生成（每人看到的不一样，隐藏手牌等私有信息）。
5. 纯逻辑核心（状态机 / 座位 / 计时代数）不依赖引擎，可用假时钟单测。

**非目标**（v1）：

- 不做观战、录像回放、跨服房间、房间持久化（进程重启房间丢失）。
- 不做聊天以外的社交；不做锦标赛 / 赛季。
- 不做 AI 对手（托管只调用插件给出的默认合法操作）。

**关键决策**（已定，理由见 §14）：

- 房间进程内内存态，结算结果落库；房间不跨重启恢复。
- 框架级协议与游戏级协议**分段**：房间生命周期走通用段，游戏命令走各游戏自己的段。
- 超时用「代数令牌」防陈旧定时器。
- 一个游戏 = 一个 `GameHandler` 实现 + 一份自己的 proto + 一个监听器类。

## 1. 职责边界（分层）

```
proto/.../gameserver/module/room/room.proto      通用房间协议（2_*）
proto/.../gameserver/module/<game>/<game>.proto  游戏专属协议（如斗地主 90_4_*）
        │ proto-gen
        ▼
mainserver/.../module/room/
  ├─ RoomCommandListeners   通用命令入口：解析参数 → 投递到 RoomManager，不碰房间状态
  ├─ RoomExtension          启动期注册监听器、订阅会话关闭、装配 RoomManager / 匹配器
  ├─ core/                  纯 Java：Room / Seat / 状态机 / GameHandler SPI / 视图投影（不依赖引擎）
  └─ runtime/
      ├─ RoomManager        房间表、房号分配、容量控制、空闲回收、玩家→房间索引
      ├─ RoomActorRuntime   房间 actor 类型（ActorTypeEntry）
      └─ match/             匹配队列 actor
mainserver/.../module/<game>/                    游戏插件（如 doudizhu）
  ├─ <Game>Handler implements GameHandler
  └─ <Game>CommandListeners                       游戏命令入口（转发到房间 actor）
```

**决策（2026-12-17）**：`room/core` 放在 **`misc`**（`com.zyd.game.misc.room.core`），因为跨服房间是
可预期的需求，而 `crossserver` 已依赖 `misc`。进程相关的实现（推送、actor 承载、`RoomManager`）
留在各消费模块（mainserver / crossserver）各自装配。

| 层                        | 职责                                  | 不得依赖                                 |
|---------------------------|---------------------------------------|------------------------------------------|
| `misc/room/core`          | 状态机、座位、计时代数、视图投影、SPI | 引擎、网络、数据库、时钟（注入 `Clock`） |
| `mainserver/room/runtime` | actor 承载、房间表、匹配              | 具体游戏规则                             |
| `<game>` 插件             | 规则、牌型、计分、专属协议            | 其它游戏的类；不得直接写库或发网络       |
| 命令监听器                | 参数解析、权限 / 登录校验、投递       | 不得直接改房间或用户状态                 |

## 2. 领域模型

### 2.1 核心对象

- `Room`：房号、`RoomType`、座位数组、阶段、局数、计时代数、插件上下文。
- `Seat`：座位号、`userId`、座位状态（`EMPTY / OCCUPIED / READY / OFFLINE / TRUSTEE`）、
  进出时间、离线起始时间。
- `RoomType`：游戏类型、最少 / 最多人数、底分、最大局数、各类超时秒数、托管阈值（配置表）。
- `RoomPhase`：见 2.2。
- `GameHandler`：规则插件（见 §3）。

### 2.2 房间状态机

| 阶段         | 允许的玩家操作           | 自动迁移条件                    | 下一阶段                             |
|--------------|--------------------------|---------------------------------|--------------------------------------|
| `WAITING`    | 加入、离开、房主改配置   | 座位满员且全部准备              | `STARTING`                           |
| `STARTING`   | （不可操作，投递已排队） | 插件 `onStart` 返回成功         | `PLAYING`                            |
| `PLAYING`    | 游戏命令（插件定义）     | 插件判定本局结束                | `SETTLEMENT`                         |
| `SETTLEMENT` | 再来一局投票、离开       | 全员同意或倒计时结束 / 人数不足 | `STARTING` / `WAITING` / `DISMISSED` |
| `DISMISSED`  | 无                       | 回收                            | （销毁 actor）                       |

不变量：

1. **同一时刻只有一个阶段**；阶段迁移只能发生在房间里执行的任务中（actor 串行）。
2. `PLAYING` 时座位不得被新玩家占用；离开只能标记离场并交给插件 `onPlayerExit`。
3. 阶段迁移必须由 `Room.transition(expected, next)` 守卫，非法迁移记 ERROR 且不改变状态。
4. 每局开始时局数 +1；超过 `RoomType.maxRounds` 后结算完回 `WAITING` 或解散。
5. 任何玩家可见的状态变化都要生成新的**状态版本号** `stateVersion`，推送带版本，客户端丢弃旧版本。
6. 隐藏信息（手牌、底牌）绝不进入别人的投影（见 §5.3）。

### 2.3 座位与玩家索引

- 座位固定 `0..maxSeats-1`，`0` 号为房主位；房主离开时顺延给下一个在线座位。
- `RoomManager` 维护 `userId → roomId` 索引：一个玩家同一时刻只能在一个房间
  （进入新房间前必须先离开旧房间，重连除外）。
- 离线座位保留 `offlineGraceSeconds`（默认 60s），超时转托管；连续托管到本局结束才释放座位。

## 3. GameHandler 插件接口

```java
public interface GameHandler {
    String gameType();

    /** 开局：发牌、初始化局面；失败返回原因（房间回 WAITING）。 */
    StartResult onStart(GameContext ctx);

    /** 玩家游戏命令（已通过登录 / 房间 / 轮次的基础校验）。 */
    void onCommand(GameContext ctx, long userId, GameCommand cmd);

    /** 玩家断线（座位已标记 OFFLINE，插件可暂停或继续倒计时）。 */
    void onPlayerOffline(GameContext ctx, long userId);

    /** 玩家重连（框架会先下发全量视图）。 */
    void onPlayerOnline(GameContext ctx, long userId);

    /** 玩家离场：必须在当前局面里安全移除（或由插件决定托管到局末）。 */
    void onPlayerExit(GameContext ctx, long userId);

    /** 计时器到期（框架已校验代数，插件只处理当前回合）。 */
    void onTimeout(GameContext ctx, TimeoutKind kind);

    /** 托管时替该座位给出默认合法操作；无法操作时返回空（框架代发「过」）。 */
    Optional<GameCommand> trusteeMove(GameContext ctx, long userId);

    /** 本局的观察者视图（含私有信息的投影规则由插件负责）。 */
    GameView viewFor(GameContext ctx, long userId);

    /** 结算：产出每个座位的分数变化与战绩摘要；框架负责落库与下发。 */
    SettlementOutcome settle(GameContext ctx);

    /** 房间回收前的清理（取消内部任务）。 */
    void onDestroy(GameContext ctx);
}
```

`GameContext` 由框架提供，插件只能通过它做事：

| 方法                                             | 语义                                         |
|--------------------------------------------------|----------------------------------------------|
| `send(long userId, String cmd, Message msg)`     | 向在线座位推送（框架负责线程跳转与离线跳过） |
| `broadcast(String cmd, Message msg)`             | 向所有在座玩家推送                           |
| `armTimer(long millis, TimeoutKind kind)`        | 武装一次性计时器（自动递增代数）             |
| `cancelTimer()`                                  | 取消当前计时器（代数 +1）                    |
| `transition(RoomPhase expected, RoomPhase next)` | 受守卫的阶段迁移                             |
| `seats()` / `seatOf(userId)`                     | 只读座位快照                                 |
| `stateVersion()`                                 | 当前版本号                                   |
| `random()`                                       | 服务端安全随机源（禁用自己的 `Math.random`） |

插件约定：

- **不阻塞**：不得做 IO、睡眠、等待；房间 actor 的 mailbox 是全局排队点。
- **不发网络、不写库**：推送和结算都经 `GameContext` / 结算端口。
- **不持有线程**：需要周期逻辑用 `armTimer`。
- **无状态泄漏**：一局结束后清理局面，下一局从 `onStart` 重新初始化。

## 4. 并发与生命周期

### 4.1 actor 模型

- 房间 actor 类型（实际实现：`mainserver` 的 `RoomActorRuntime extends ActorTypeEntry`）：
  `super("room", ActorLane.NORMAL)`；key 为 `ActorKey.of("room", "main", roomId.hashCode())`（房号哈希，碰撞只共享队列不变错）；
  生命周期 `ActorLifecyclePreset.ALWAYS_ALIVE`（房间状态权威在 actor 内存里，不能让空闲回收丢掉对局）；
  **一个房间一个 actor**：同一 `roomId` 严格串行、不同房间并行。
- 跨服房间：`crossserver` 的 `crossserver.room.RoomUnit` 把房间任务经 `CrossActorDispatcher` 投到**组级**分片 Actor
  （`ActorKey.of("cross_activity", purpose, groupIndex)`）；同一组内所有房间共享该串行队列。
  宿主把 `room.*` 处理也投到同一分片 Actor，因此 `RoomUnit` 在 Actor 线程内检测到后内联执行，避免再投同一 Actor 自锁。
- 匹配：`crossserver` 的 `crossserver.match.MatchUnit`（purpose `match`）同样经 `CrossActorDispatcher` 的组级 Actor 串行裁决；
  队列状态在 Redis ZSET（按组隔离键），不依赖本地内存 actor 跨重启存活。
- 投递语义：`RoomExecutor.submit(roomId, task)` 由生产实现（`RoomActorRuntime` / 分片 Actor）负责串行排队；
  邮箱满或运行时关闭时执行器抛 `RejectedExecutionException`，`RoomManager` 包装为
  `IllegalStateException("房间忙，任务被拒: <roomId>")`，调用方（监听器）回 `ROOM_BUSY` 错误码，不得静默丢弃。
  需要结果的 `join/leave/ready/command` 用 `CompletableFuture` 在任务完成时兑现；调用方在 Actor 上下文之外可安全等待。

### 4.2 计时器代数（防陈旧定时器）

```
armTimer()  → generation = G+1，向 scheduler 注册 Once 任务(G)
取消 / 重新武装 → generation = G+1
调度线程到期 → 只投递 TimerFired(G) 回房间 actor
actor 收到    → G != 当前代数 ? 丢弃 : 交给插件 onTimeout
```

不变量：**调度线程永不直接修改房间状态**，只做一次 `submit`。

### 4.3 关键时序

加入 → 准备 → 开局：

```
客户端 JoinRoom(roomId) ─► 会话 lane ─► RoomManager.submit(roomId, Join(user))
RoomActor: 校验座位/容量/阶段 → 占座 → stateVersion++ → 向全房推送 SeatChanged
客户端 Ready ────────────► 同上 → 全部准备 → transition(STARTING)
RoomActor: handler.onStart → transition(PLAYING) → armTimer → 推送 RoomStateNotify(每人投影)
```

出牌：

```
客户端 Play(cards) ─► 游戏监听器(90_4_*) ─► submit(roomId, GameCmd(user, play))
RoomActor: 轮次校验 → handler.onCommand → 合法?
   是 → 更新局面 → cancelTimer → armTimer(下家) → 推送 PlayedNotify(每人投影)
   否 → 只给该玩家回 ErrorNotify（不广播，不改变局面）
```

超时 / 托管：

```
scheduler 到期 → submit(roomId, TimerFired(G))
RoomActor: 代数匹配 → handler.onTimeout → 若是托管座位: handler.trusteeMove
           → 执行默认操作或代发「过」→ 推进到下家
```

断线重连：

```
会话关闭事件 → RoomManager.onUserOffline(userId) → submit(room, Offline(user))
RoomActor: seat=OFFLINE → handler.onPlayerOffline → armTimer(offlineGrace)
客户端重新登录 → JoinRoom(roomId)（幂等）→ submit(room, Rejoin(user))
RoomActor: 座位存在且是本人 → seat=OCCUPIED → 取消离线计时 → handler.onPlayerOnline
           → 推送 RoomStateNotify（全量，含游戏视图）
```

重连**只走全量同步**，不做增量补发：增量一旦丢一条就永久错位。

## 5. 协议设计

### 5.1 通用房间协议（`2_*`）

**号段分配原则：不吝啬，一个大功能占一个第一段。** cmd 一旦发布就冻结（改号 = 改线格式），
所以第一段按业务面整体划给一个功能，段内再按功能细分：

| 第一段   | 归属                                                   | 状态                  |
|----------|--------------------------------------------------------|-----------------------|
| `0_*`    | 既有客户端登录 / 用户命令（`0_0/0_1/0_2/0_3/0_A/0_B`） | 已用，冻结            |
| `1_*`    | 大厅 / 会话周边（房间列表、玩家资料入口）              | 预留 / 本设计按需使用 |
| `2_*`    | 通用房间框架                                           | 本设计                |
| `3_*`    | 斗地主                                                 | 斗地主计划            |
| `4_*`    | 预留：第二款棋牌                                       | 未分配                |
| `5_*`    | 预留：好友 / 邀请 / 聊天等社交                         | 未分配                |
| `6_*`    | 预留：观战 / 回放 / 战绩                               | 未分配                |
| `7_*`    | 预留：赛事 / 活动                                      | 未分配                |
| `8_*`    | 预留：GM / 调试                                        | 未分配                |
| `9_*`    | 预留：内部试验                                         | 未分配                |
| `90_1_*` | 配置握手（历史号段）                                   | 已用，冻结            |
| `90_2_*` | 邮箱（历史号段）                                       | 已用，冻结            |

历史号段 `90_1_*` / `90_2_*` 已存在，保持不动；新功能一律使用 `1_*`–`89_*` 的第一段。

段内约定（每段 0–999）：

| id 区间   | 用途                                        |
|-----------|---------------------------------------------|
| `0–99`    | 上行请求（`@req` / `@resp` 成对，同一 cmd） |
| `100–199` | 下行推送（`@push`）                         |
| `200–299` | 通知与错误明细                              |
| `300–899` | 预留给该业务面后续扩展                      |
| `900–999` | 调试 / GM / 内部试验，不对外发布            |

通用房间协议占用（2026-12-26 按 `proto/.../room/room.proto` 与 `proto/README.md` 校正）：

| cmd     | 方向     | 消息                  | 说明                                                                                                      |
|---------|----------|-----------------------|-----------------------------------------------------------------------------------------------------------|
| `2_0`   | req/resp | `CreateRoomReq/Resp`  | 建房：`roomType`；回 `roomId`、`seat`                                                                     |
| `2_1`   | req/resp | `JoinRoomReq/Resp`    | 加入 / 重连（幂等）：`roomId`；状态随后由 `2_100` 全量下发                                                |
| `2_2`   | req/resp | `LeaveRoomReq/Resp`   | 离开房间                                                                                                  |
| `2_3`   | req/resp | `ReadyReq/Resp`       | 准备 / 取消准备                                                                                           |
| `2_4`   | req/resp | `NextRoundReq/Resp`   | 再来一局投票                                                                                              |
| `2_5`   | req/resp | `MatchReq/Resp`       | 快速匹配（`roomType`、`rating`；跨服 Redis ZSET 队列）                                                    |
| `2_6`   | req/resp | `MatchCancelReq/Resp` | 取消匹配（幂等）                                                                                          |
| `2_100` | push     | `RoomStateNotify`     | 全量视图（重连 / 开局）：房间元信息、座位、阶段、`deadlineMs`、`stateVersion`、`gameView`（字节，见 5.3） |
| `2_101` | push     | `SettlementNotify`    | 本局结算：每人分数变化、局数                                                                              |
| `2_102` | push     | `RoomDismissedNotify` | 房间解散原因                                                                                              |
| `2_103` | push     | `MatchResultNotify`   | 匹配结果：`roomId`、`roomType`、`linkMode`、`route`、`userIds`                                            |
| `2_104` | push     | `MatchAckNotify`      | 匹配确认：`roomType`、`status`、`position`                                                                |
| `2_200` | push     | `RoomErrorNotify`     | 错误码（沿用 `resultConst` 约定）                                                                         |

### 5.2 游戏专属协议

每个游戏独占一个第一段（见 5.1 的号段表），由游戏监听器注册并转发到房间 actor：

- 斗地主 `3_*`：上行 `3_0` 叫分、`3_1` 出牌、`3_2` 过牌……；
  下行 push `3_100` 发牌（仅自己手牌）、`3_101` 轮到谁、`3_102` 某玩家出牌……

框架不认识这些消息，只按 `roomId` 路由；游戏监听器从 `JoinRoom` 之后绑定的会话属性里取 `roomId`。

### 5.3 观察者投影

- 每个下行推送都按**接收者**生成：`handler.viewFor(ctx, userId)`。
- `RoomStateNotify.gameView` 是游戏自定义 protobuf 消息的字节（每款游戏在自己的 proto 里定义
  `XxxView`），客户端按 `gameType` 解码。这是框架里唯一的「不透明载荷」，只用于同步。
- 广播时禁止复用同一个 `Message` 实例：必须逐座位编码（斗地主若把三份手牌发成同一份，就是事故）。
- 单元测试必须覆盖「农民 A 的投影里不含农民 B 的手牌与底牌」。

## 6. 匹配

- 每个 `(zoneUnit, roomType)` 一个匹配队列 actor；入队、超时、配对只在 actor 内串行。
- 配对规则 v1：等人数（先来先配）；有段位后可在队列里排序。
- 配对成功 → 向 `RoomManager` 建房 → 给每个玩家分配座位 → 推送 `RoomStateNotify`。
- 建房失败（容量满）→ 玩家回队列并收到 `ROOM_CAPACITY_FULL`。
- 排队超时（默认 60s）→ 出队并通知客户端可取消重试。
- 玩家断线 / 离开大厅 → 从队列移除（会话关闭事件里处理）。

## 7. 断线、托管与重连

| 场景                     | 处理                                                             |
|--------------------------|------------------------------------------------------------------|
| 短暂断线（< grace）      | 座位 `OFFLINE` 保留，游戏计时继续，轮到他时按托管默认操作        |
| 超过 grace               | 座位转 `TRUSTEE`，本局内不再等待                                 |
| 重连                     | `JoinRoom(roomId)` 幂等恢复，全量 `RoomStateNotify`，清除托管    |
| 本局结束后托管玩家未回来 | 释放座位，通知全房                                               |
| 主动离开                 | `LeaveRoom`：游戏中交给插件 `onPlayerExit`，插件可拒不离开只托管 |
| 房间全员离线             | 保留到本局结束或 `emptyRoomReclaimSeconds` 后回收                |

**实现（2026-12-26）**：离线宽限与空房回收各自使用独立计时槽位（代数令牌），断线不再覆盖
对局倒计时（§7「游戏计时继续」）；宽限按最早到期座位重新武装，到期只把应到期的座位转
`TRUSTEE`；`TRUSTEE` 座位在 `endRound` 下发结算**之后**释放（结算事实仍含该座位）；
所有在座座位都离线 / 托管时武装 `emptyReclaim`（默认 300s，房型 `timeouts` 可配），
任一座位重连即取消，到期 `dismiss("emptyReclaim")`；座位释放同步清理 `RoomManager`
的 `userId → roomId` 索引。

## 8. 结算与持久化

- 插件 `settle()` 返回 `SettlementOutcome`：`Map<seat, scoreDelta>` + 摘要 + 可选战绩详情。
- 框架下发 `SettlementNotify`，并通过**结算端口**（组合根注入的实现）落库：
    - 积分 / 货币变化：走现有用户物品写入路径（`UserItemService.grant` 一类），
      新增 `ItemChangeReason`，**不在房间 actor 里开事务、连库**。
    - 对局战绩：写后路径 / outbox，一张 `room_battle_record`（局号、房间类型、参与者、结果、时间）。
- 结算写入失败：记录错误指标，房间照常进入 `SETTLEMENT`；不因落库失败卡住房间，
  由对账（按房号 + 局号幂等）补偿。结算端口必须**幂等**。

## 9. 配置

| 配置                                | 内容                                                                                     | 生效方式              |
|-------------------------------------|------------------------------------------------------------------------------------------|-----------------------|
| 房间类型表（`ConfigTableProvider`） | `roomType`、`gameType`、人数上下限、底分、最大局数、各类超时、托管阈值、是否允许中途加入 | 下一局 / 下次建房生效 |
| 玩法配置族（`GameplayConfigCache`） | 游戏规则参数（如叫分范围、倍数上限）                                                     | 由配置握手推给客户端  |

运行中改配置不改变已开局的对局：房间在 `onStart` 时复制一份 `RoomType` 快照。

## 10. 可观测性与风控

- 指标（Micrometer）：`room.active`、`room.created`、`room.dismissed`、`game.started`、
  `game.settled`、`game.duration`、`cmd.rejected`（按错误码）、`trustee.activated`、`timer.stale_dropped`。
  **已落地（2026-12-26）**：`misc` 的 `RoomMetrics` 端口（未装配 = `NOOP`）+ `mainserver` 的
  `MicrometerRoomMetrics`（`RoomExtension` 在 `MetricsRuntime.current()` 非空时接入并绑定
  `room.active` Gauge）；`crossserver` 的房间单元暂用 `NOOP`。
- 日志：沿用 event + 字段（`Logs`），关键事件 `room.join` / `room.start` / `room.settle` / `room.reclaim`。
- 风控：通用监听器类级 `@CommandClass(CommandType.GAMEPLAY)`，建房 / 匹配 / 出牌命令分别可被
  `ThrottleService` 限流；异常频率（秒出牌、连点）作为 `RiskSignal` 上报。

## 11. 测试策略

| 层          | 方式                                                                                 |
|-------------|--------------------------------------------------------------------------------------|
| `room/core` | 假 `Clock` 单测：状态机合法 / 非法迁移、计时代数、座位保留与托管、投影脱敏、匹配配对 |
| 插件规则    | 纯逻辑单测 + golden 向量（对局脚本 → 期望结果），可与客户端 TS 规则共用向量          |
| actor 集成  | 起真实运行时，三个虚拟会话打完一局；并发建房 / 断线 / 重连混沌测试                   |
| 压测        | 多房间并发（`windowbench` 或独立脚本），观察 mailbox 排队与 `timer.stale_dropped`    |
| 协议        | proto-gen `--check`；ds / mapping 产物入库校验                                       |

## 12. 目录与命令段登记

```
misc/src/main/java/com/zyd/game/misc/room/
  core/     (Room, Seat, SeatState, RoomPhase, RoomType, GameHandler, GameContext, GameView,
             GameCommand, TimerScheduler, RoomLinks, SettlementOutcome, StartResult, JoinResult,
             RoomCommands, RoomResultConst, RoomMetrics)
  runtime/  (RoomManager —— 房号表/玩家索引/执行器端口 RoomExecutor、LinksFactory、
             SettlementPort、TimerScheduler.Factory)

mainserver/src/main/java/com/zyd/game/gameserver/module/room/
  RoomExtension.java / RoomCommandListeners.java / RoomPushLinks.java / RoomTimerScheduler.java
  runtime/  (RoomActorRuntime —— 房间 actor 类型；RoomHost 本地装配工厂；RoomRuntime；
             RoomTimerScheduler；RoomPushLinks 在 room 包下)
mainserver/src/main/java/com/zyd/game/gameserver/module/doudizhu/   ← 监听器/扩展（规则插件已独立）
games/doudizhu-room/ 斗地主插件：纯规则（com.zyd.game.doudizhu）+ 房间适配（DoudizhuPlugin、DoudizhuHandler、DdzRound、DoudizhuCommands）
crossserver/src/main/java/com/zyd/game/crossserver/
  match/MatchUnit、MatchModule（match）；room/RoomUnit、RoomModule（room）
server-rpc/src/main/java/com/zyd/game/rpc/match/  房间/匹配契约（RoomCalls、CrossResultCodes 等）
proto/com/zyd/game/gameserver/module/room/room.proto                2_*
proto/com/zyd/game/gameserver/module/doudizhu/doudizhu.proto        3_*
```

号段登记：一个大功能一个第一段（`0_*` 登录、`1_*` 大厅、`2_*` 房间、`3_*` 斗地主、`4_*`–`9_*` 预留、
`90_1_*` / `90_2_*` 为历史号段），详见 §5.1。

开工时需同步：

- `proto/README.md` 的 cmd 登记表；
- `CommandClassificationCoverageTest.LISTENER_CLASSES`；
- `mainserver-config/extension.yaml`；
- `mainserver/docs/result-codes.md`（房间错误码区间）。

## 13. 里程碑

### R0 纯逻辑核心

`room/core`：状态机、座位、计时代数、投影接口、SPI + 假时钟单测。

**验收**：核心用例全绿；非法迁移被守卫拒绝；代数陈旧任务被丢弃。

**状态：✅ 已完成（2026-12-17）**。落地于 `misc/.../misc/room/core/`，
`RoomTest` 19 条通过（JDK 25，`mvn -o -pl misc test -Dtest=RoomTest`）。

### R1 通用服务端

`room.proto` + 产物入库；`RoomCommandListeners`、`RoomManager`、`RoomActorRuntime`、
匹配器；用一个「计数小游戏」`GameHandler` 跑通 建房 → 匹配 → 开局 → 超时 → 结算 → 再来一局 → 重连。

**验收**：三个真实会话（本机多开）完成上述全流程；重连后视图与轮次一致；
断线超过 grace 转托管。

**状态：✅ 已完成（2026-12-17 主链路；2026-12-26 收尾）**。匹配队列 / 跨服承载 / 结算回源**底座代码**按
`cross-server-matchmaking-plan-2026-12-21.md` 落地（P1 Redis ZSET 队列、P2 跨服房间单元、
P3 结算端口 `SettlementForwardingPort` → `user.settlement.apply`、P4 票据契约）； **2026-12-26 代码审计**：跨服匹配 P1/P2
的生产闭环未接线（模块未注册、purpose 撞名、凑桌不建房/不推 `2_103`），
详见该规划 §8/§9；
本设计 R1 剩余项于 2026-12-26 补齐：房间空闲回收（`emptyReclaim`）、离线宽限独立计时槽位、
`TRUSTEE` 座位局末释放、座位释放清理玩家索引；结算落库端口默认 `loggingSettlementPort`，
由具体游戏 / 跨服注入。用例：`misc` 的 `RoomTest` 28 条 + `RoomManagerTest` 17 条 +
`RoomMetricsTest` 4 条；`mainserver` 的 `RoomLifecycleIntegrationTest` 3 条、
`RoomPushLinksTest` 5 条、`RoomTimerSchedulerTest` 3 条、`RoomProtoContractTest` 5 条。

### R2 斗地主插件

接入斗地主规则引擎（见斗地主计划 M0）：`DoudizhuHandler` + `90_4_*` 协议 + 计分。

**验收**：完整斗地主对局；牌型非法只回错误不广播；结算分数正确。

**状态：✅ 服务端已完成（2026-12-20；插件 2026-12-22 迁入 `games/doudizhu-room`）**。
规则层 `doudizhu` 36 条；插件 `DdzRoundTest` 10 条；`mainserver` 的
`DoudizhuRoomIntegrationTest` 6 条、`DoudizhuProtoContractTest` 4 条。

### R3 客户端

Vue 大厅 + 房间页；PixiJS 牌桌只消费框架的 `RoomStateNotify` 与游戏 push。

**验收**：三标签页对战一局；断线重连恢复。

**状态：✅ 初版已完成（2026-12-20）**。工程在 `client/`（Vue 3 大厅 + PixiJS 牌桌 +
protobufjs 协议 SDK + 热更外壳），`vitest` 通过、`vue-tsc --noEmit` 与 `vite build` 通过； **尚未做**：三个真实标签页与真实服务端的联调验收（需先起
MySQL / 服务端）。

### R4 加固

指标、压测、混沌重连、配置热更、结算对账。

**验收**：压测报告；指标看板；结算幂等对账通过。

**状态：🚧 进行中（2026-12-26 起）**。已落地：房间指标端口 `RoomMetrics` +
`MicrometerRoomMetrics`（§10 九个指标，`MicrometerRoomMetricsTest` 5 条）。
剩余：压测（多房间并发 / mailbox 排队观察）、混沌重连、配置热更（房型表 / 玩法配置）、
结算对账（按 `roundId + userId` 的补偿扫描）。

## 14. 决策记录

**已定**：

0. **跨服房间的入口路径（2026-12-17 讨论）**：同时支持两条路径，由**服务端**在 `JoinRoom` 应答里决定，客户端不能自选。
    - 路径 A（默认，回合制）：`客户端 --WS--> 游戏服 --内网 RPC--> 跨服房间 actor`；
    - 路径 B（低延迟 / 跨机房）：游戏服鉴权后签发一次性**房间票据**（绑定 `userId/roomId/租约代次/过期时间`），
      客户端带票据直连**跨服外网前置网关**（只验票，不碰账号体系），由网关转发到房间 actor。
    - 房间层不感知路径（只收 `GameCommand`）；路径差异只在中继层。路径 B 下游戏服不在链路上，
      所以风控/限流必须在网关或房间入口同样生效。
    - 切换可逆且幂等：切换后一律全量同步；房间用**连接代次**丢弃旧连接的迟到消息。
    - 默认走 A；当 `relay.rtt` 超阈值或跨机房时按 `roomType` 灰度到 B。
    - R1 只落地接口 `RoomHost`，A 路径的本地实现先行；B 路径加一个远程实现即可，不改监听器与房间核心。

1. 房间为进程内内存态，不跨重启恢复（v1）。（恢复需要房间快照与重放，收益低、复杂高。）
2. 框架级生命周期协议与游戏专属协议分段（`90_3_*` / 游戏自己的段）。
3. 超时计时器带代数令牌，调度线程只投递不修改状态。
4. 推送逐观察者投影；`gameView` 是唯一的字节载荷，只用于同步。
5. `room/core` 纯 Java、注入 `Clock`，可脱离引擎测试。
6. 结算幂等、由端口落库，房间 actor 不碰数据库。

**待定**：

- **房间归属与跨服房间**（2026-12-17 讨论并决策）：`room/core` 已下沉到 `misc`
  （`com.zyd.game.misc.room.core`），因为跨服房间基本确定会有，且 `crossserver` 已依赖 `misc`；
  进程相关实现（推送、actor 承载）留在各消费模块。更关键的是**单一权威实例**：跨服房间必须与
  现有租约 / Fence 机制（战区单元租约、`NOT_OWNER`）对齐，避免合服 / 切主时出现两个房间实例。
- 房间是否需要在合服 / 单元迁移时批量关闭的完整策略（`scopeOf` 已留口）。
- 观战与聊天何时加入。
- 积分是房间内计数还是直接走货币物品。
- 客户端是否需要房间断线自动重连的退避策略（框架侧只保证幂等 `JoinRoom`）。
