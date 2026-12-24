# 跨服匹配与对局承载规划（Cross-Server Matchmaking）

状态：**📝 草案（2026-12-21）**。本文只确定目标、边界、阶段与验收判据，不代表已授权实施。
上游设计：`room-framework-design-2026-12-17.md` §14 决策 0（两条入口路径）、
`cross-server-sharding-design-2026-12-07.md`（租约 / 代次 / 回源三通道）、
`reliable-delivery-design-2026-11-24.md`（落账幂等）；第一款落地玩法为斗地主。

## 0. 一页摘要

**问题**：区服分治解决的是玩家归属与数据所有权；但斗地主这类棋牌必须把不同区服的玩家凑到同一桌。
当前斗地主是**进程内本地房**（`RoomManager` 按 `roomId.hashCode()` 串行、状态只在内存），
`crossserver` 有租约 / 代次 / 回源底座但**没有房间抽象、没有匹配器、没有外网入口**，两者接不起来。

**目标**：引入一个**无状态跨服匹配器**和两个可互换的房间承载实现（本服 / 跨服），
让「跨服匹配 → 分配房间实例 → 对局 → 结算回源」成为通用能力，斗地主作为第一个接入玩法。

**一句话边界**：
- 匹配器只做**仲裁**：选分片、分配 `roomId`、签发票据；不持有对局状态。
- 房间实例是**单一权威**：跑在一个跨服分片 actor 上，受租约 / 代次 / 版本 Fence 保护。
- 结算只产出**事实**：跨服不写玩家库；玩家所属游戏服按幂等键落账。

**非目标**（本轮不做）：
- 不做跨机房低延迟专线、不做匹配评分 / 段位算法（先 FIFO + 房型过滤）。
- 不做跨服外网网关（路径 B 只留接口与票据格式，不实现前置网关）。
- 不做房间状态持久化 / 跨重启恢复（沿用房间框架 v1 决策）。
- 不做观战、录像、聊天、锦标赛。

## 1. 现状盘点与设计依据

| 现状 | 证据 | 结论 |
|---|---|---|
| 斗地主是本地房 | `mainserver/module/room/runtime/RoomManager.java` 按 `roomId.hashCode()` 串行；`DoudizhuHandler` 把回合态放进 `Room.pluginState` | 不同服玩家进不了同一局 |
| 入房只校验登录态与 `roomId` | `RoomCommandListeners.java` 的 `2_1` 处理 | 无 zone 概念、无匹配入口 |
| 没有匹配器 | `module/room/` 下无 `match/` 包，`2_0~2_4` 为建房 / 加入 / 离开 / 准备 / 再来一局 | 快速匹配需要从零做 |
| 跨服有承载底座 | `crossserver`：`ShardedCrossServerRouter` 校验 purpose/版本/租约/代次；`PeerGameServerGateway` 三通道回源 | 可复用，但不是房间 |
| 跨服没有房间 | `crossserver` 无 Room/RoomManager；README 明确「不提供外网入口、不认识会话」 | 需要新增玩法模块 |
| 边界正确 | `crossserver/pom.xml` 生产依赖只含 `base-util/misc/actor-virtual/rpc-core/server-rpc`；**不依赖 mainserver** | 这条红线不能破 |
| 入口路径已定 | `room-framework-design` §14 决策 0：服务端在 `JoinRoom` 应答里决定 A/B；路径 B 用一次性房间票据 | 本规划延续，不重新决策 |
| `RoomHost` 位置有冲突 | `RoomHost` 接口在 `mainserver/.../module/room/runtime/`，而 crossserver 不能依赖 mainserver | 必须先把 SPI 下沉 |

## 2. 目标架构

### 2.1 三种进程角色

```
玩家 ──WS──> 游戏服(玩家归属) ──内网 RPC──> 跨服匹配器(无状态) ──分配──> 跨服房间分片(有状态)
                    ▲                                                        │
                    └──────────────── 结算 / 事件回源（邮件 / RPC 入队 / 推流）────┘
```

| 角色 | 进程 | 职责 | 不做什么 |
|---|---|---|---|
| 游戏服 | `mainserver` | 登录态 / 风控 / 命令入口 / 结算落账 | 不持有跨服对局状态 |
| 匹配器 | `crossserver`（独立 purpose，无状态单元） | 收匹配意图 → 凑桌 → 选分片 → 分配 `roomId` → 签票据 | 不跑房间、不碰玩家库 |
| 房间分片 | `crossserver`（有状态单元） | 房间 actor、回合、计时、推送投影、产出结算事实 | 不写玩家库、不认识会话 |

匹配器与房间分片可以是同一进程内的不同 `purpose`，也可以分开部署；接口不绑定拓扑。

### 2.2 四个权威（贯穿全文的不变量）

| 权威 | 归属 | 约束 |
|---|---|---|
| 玩家归属 | 登录网关 + 游戏服 | 决定数据所有权、风控、结算落账目标 |
| 房间实例 | 跨服分片（租约 + `ownerEpoch` Fence） | 同一时刻只有一个 actor；`NOT_OWNER` 必须拒绝服务 |
| 对局结果 | 跨服房间产生 `roundId + summary` | 只产出事实；不写任何玩家库 |
| 结算落账 | 玩家所属游戏服 | 幂等键绑定 `roundId + userId + 业务身份`，夺权后再写 |

### 2.3 两条入口路径（沿用已定决策）

- **路径 A（默认，本规划实现）**：客户端 → 游戏服 → 内网 RPC → 跨服房间 actor。
  游戏服是命令代理：验登录态 / 风控后转发，转发消息带 `userId/roomId/leaseEpoch`。
- **路径 B（本规划只定契约，不实现网关）**：游戏服在匹配成功应答里签发一次性房间票据
  （`userId/roomId/leaseEpoch/expireAt/rating` 摘要，Redis `GETDEL` 消费），
  客户端带票据直连跨服前置网关，网关只验票并映射到房间 actor，不碰账号体系。
  房间层只收 `GameCommand`，不感知走 A 还是 B。
- 切换幂等：切换后一律全量同步；房间用**连接代次**丢弃旧连接迟到消息。

## 3. 分层与模块调整

### 3.1 SPI 下沉（前置改造，必须最先做）

`RoomManager` 已有四个端口：`RoomExecutor`（`submit(String,Runnable)`）、
`LinksFactory`（`create(String,RoomType)`）、`SettlementPort`（`settled(String,int,RoomType,SettlementOutcome)`）、
`TimerScheduler.Factory`（`create(String)`）。但承载接口 `RoomHost` 在 `mainserver` 包里，
且工厂方法依赖引擎 `ServerContext`（`localLinks`）。跨服拿不到这些，无法复用房间运行时。

**改造**：在 `misc/room/spi`（或等价中立包）定义承载端口：
- `RoomExecutor` / `RoomLinks` / `TimerScheduler.Factory` / `SettlementPort` 的**接口声明**；
- `RoomHost` 退化为「用四个端口装配一个房间运行时」的纯工厂（不引用 `ServerContext`）；
- `mainserver` 保留 `localExecutor/localTimers/localLinks/loggingSettlementPort` 这些**本地实现工厂**；
- `crossserver` 提供 `remoteLinks`（走回源网关）、`actorExecutor`（走跨服 actor）、
  `distributedTimers`（到期投回同一 actor）、`forwardingSettlementPort`（产出结算事实）。

`room/core` 已在 `misc`，这一步把「运行时边界」也移过去，是跨服承载的前提。

### 3.2 新增模块归属

| 能力 | 放置 | 理由 |
|---|---|---|
| 匹配规则（FIFO / 房型过滤 / 凑桌） | `misc/match/core`（纯计算，注入 `Clock`） | 与 `room/core` 同级，可单测、可被两端复用 |
| 匹配器单元（RPC 入口 + 分片选择 + 票据签发） | `crossserver` 新 `CrossFeatureModule`（`purpose="ddz-match"`） | 无状态、可随跨服集群扩缩 |
| 跨服房间单元 | `crossserver` 新 `CrossFeatureModule`（`purpose="ddz-room"`） | 复用 `misc/room/core` + 下沉后的 SPI |
| 斗地主规则 | `games/doudizhu`（已存在，纯计算） | 不动 |
| 斗地主房间插件 | `mainserver/module/doudizhu`（已存在）→ **新建 `games/doudizhu-room` 模块（2026-12-22 拍板）** | 插件要被跨服房间单元复用，不能留在 mainserver 私包 |
| 客户端 | `client/`（已存在） | 不改技术栈，只加匹配入口 UI |

**P0 决策（2026-12-22 拍板）**：

1. **插件归属：`games/doudizhu-room`（独立模块）**。`DoudizhuHandler` / `DdzRound`
   迁过去；规则层 `games/doudizhu` 保持零依赖纯计算。`DoudizhuExtension`（组合根）与
   `DoudizhuListeners`（命令入口，依赖 User / Session / risk）留在 `mainserver`，本来就不该迁移。
   依赖事实：`DdzRound` 只依赖 `java.util` + 规则层；`DoudizhuHandler` 只多依赖
   `misc.room.core` 与 `protobuf-support`，都不属于 mainserver。
2. **匹配队列：Redis ZSET 全局共享（直接落地，不走本地内存过渡）**。跨服凑桌要求队列
   对多个游戏服共享；本地内存队列永远凑不齐不同区服的玩家。匹配器仍保持无状态，
   队列状态在 Redis（member = 匹配意图，score = 入队时间；按房型 / 评分区间分桶）。

### 3.3 协议号段

沿用 `proto/README.md` 的分配：`2_*` 通用房间 / 匹配，`3_*` 斗地主专属。

| cmd | 方向 | 用途 | 状态 |
|---|---|---|---|
| `2_0` | 上行 | 建房 | 已有 |
| `2_1` | 上行 | 加入 / 重连（幂等） | 已有，扩展携带匹配票据 |
| `2_2` | 上行 | 离开 | 已有 |
| `2_3` | 上行 | 准备 / 取消 | 已有 |
| `2_4` | 上行 | 再来一局投票 | 已有 |
| `2_5` | 上行 | 快速匹配（`MatchReq`，含 `roomType/rating/op=join`） | **新增** |
| `2_6` | 上行 | 取消匹配（`MatchCancelReq`） | **新增** |
| `2_100` | 推送 | 房间状态（扩展 `route/endpoint` 字段） | 扩展 |
| `2_101` | 推送 | 结算 | 已有 |
| `2_102` | 推送 | 房间解散（`RoomDismissedNotify`） | **已有，勿占用** |
| `2_103` | 推送 | 匹配结果（`MatchResultNotify`，含 `roomId/route/linkMode/票据`） | **新增（原规划误写 2_102）** |
| `2_104` | 推送 | 匹配等待中 / 取消确认（`MatchAckNotify`） | **新增** |
| `2_200` | 推送 | 房间错误 | 已有 |

> **号段修正（2026-12-22）**：初稿把匹配结果写成 `2_102`，但 `2_102` 已被
> `RoomDismissedNotify` 占用；且一个 cmd 只能映射一条上行 message（proto-gen 的
> `ProtoValidator.putUnique` 会把两个 `2_5` 判为重复）。因此改为 `2_5` 入队 / `2_6` 取消两条 cmd、
> `2_103` 匹配结果 / `2_104` 匹配确认。实施前先跑 `proto-gen --check` 确认无冲突。

`MatchRequest` 携带 `roomType/rating/zoneId`；`MatchResult` 由服务端下发 `linkMode=A|B`，客户端不能自选。

## 4. 实施阶段

### P0：决策与接口冻结 ✅（2026-12-22 完成）
- 拍板 `DoudizhuHandler/DdzRound` → `games/doudizhu-room`；Extension/Listeners 留 mainserver。
- 拍板匹配队列 → Redis ZSET 全局共享，匹配器保持无状态。
- **已落地**：新建 `games/doudizhu-room` 模块（`doudizhu-room` jar，10 条用例），
  `DoudizhuHandler` / `DdzRound` / `DdzRoundTest` 从 mainserver 迁入；保留 Java 包名
  `com.zyd.game.gameserver.module.doudizhu`，所以 proto 描述符、客户端解码、集成测试都不用改。
  `DoudizhuExtension` / `DoudizhuListeners` / `package-info` 留在 mainserver。
  `mainserver` 全量 1350 条用例绿。
- 冻结匹配请求 / 票据 / 路由 / 结算事实的 proto 结构（见 §3.3 号段）。
- 冻结 SPI 下沉后的包路径，确保 `crossserver` 生产依赖里不出现 mainserver。
- **验收**：§2.2 四权威表与 §3.1 SPI 清单评审通过；无新增跨层依赖。

### P1：无状态匹配器 + Redis ZSET 全局队列 🚧（纯计算 + 队列存储已完成 2026-12-22）
- `misc/match/core`：匹配凑桌纯计算（按 `roomType` + `rating` 窗口分桶、FIFO 出队、凑 3 人）。
- **已落地**：`misc.match.MatchIntent` / `Matchmaker`（房型过滤 + 评分窗口 + FIFO，5 条用例）、
  `MatchQueueStore` / `RedisMatchQueueStore`（ZSET 入队 / 取消 / 快照 / 移除，7 条用例）。
  ZSET 命令以 default 方法加到 `RedisNode`（`JedisRedisNode` 真实覆盖），
  key 形状 `match:<roomType>:<bucket>`，member = `userId|zoneId|rating|time|roomType`。
  去重由「先 ZRANGE 找旧 member 再 ZREM」实现，当前假定单匹配器 actor 串行；
  多 matcher 部署前需改成 Lua 原子脚本（P5）。
- Redis ZSET（按房型 / 评分区间分桶）保存匹配意图；匹配器无状态消费并裁决。
- `crossserver`：`purpose="ddz-match"` 单元，接收 `match.join/match.cancel` RPC，
  凑齐后选分片（复用现有 `PlacementSnapshot` 路由），分配 `roomId`，回告游戏服。
  **一次性房间票据属于 P4**，P1 的 `MatchResultNotify` 只带 `roomId + route + linkMode`，不带票据。
- `mainserver`：`2_5` 命令入口，把匹配意图通过 `CrossServerRouterGateway.call(purpose,zoneId,op,ctx,payload)` 送出；
  收到结果后写入会话映射，客户端通过 `2_1` 进入房间。
- **验收**：三台模拟游戏服（不同 zoneId）各发一个匹配请求，收到同一 `roomId` 与路由；
  取消匹配幂等；匹配器进程重启不丢状态（因为它本来无状态，队列在调用方或外部存储）。

> **匹配器的无状态指「不持有队列 / 房间实例」**：队列状态在 Redis ZSET（2026-12-22 拍板），
> 房间实例在跨服分片 actor。匹配器进程可随时重启，凑桌进度不丢。
> 这是本规划最容易被误读的点，实施时不得把队列塞回匹配器内存。
>
> **2026-12-22 进度**：纯计算层与 Redis 队列存储都已落地并全链路回归通过
> （15 模块 clean test 全绿）。ZSET 命令用 default 方法加到 `RedisNode`，
> `JedisRedisNode` 覆盖为真实命令（真 Redis 用例验证），测试替身无需改动就能继续编译。
> P1 剩余：`crossserver` 的 `ddz-match` purpose / RPC 契约 / mainserver `2_5` 命令入口 / 票据签发。

### P2：SPI 下沉 + 跨服房间承载（路径 A 闭环）
- 下沉 `RoomExecutor/LinksFactory/SettlementPort/TimerScheduler.Factory` 到中立包；
  `mainserver` 保留本地工厂，`crossserver` 实现跨服版本。
- `crossserver`：`purpose="ddz-room"` 单元，用 `RoomManager` + `DoudizhuHandler`（或迁移后的插件）
  承载房间；入站校验 purpose / 版本 / 租约 / `ownerEpoch`。
- `RoomPushLinks` 的跨服实现走 `PeerGameServerGateway`：在线实时推、离线邮件、通知降级。
- **验收**：三个不同 zoneId 的客户端经各自游戏服连入同一跨服房间，完成一局斗地主；
  强制切主后旧实例收到 `NOT_OWNER` 并停止服务，新实例接管；断线重连恢复座位。

### P3：结算回源与幂等 ✅（2026-12-23 落地）
- 跨服结算端口产出 `SettlementFact(roundId, roomId, participants, summary, scoreDelta)`，
  通过 RPC / 邮件回源到各玩家所属游戏服。
- 游戏服按 `(roundId, userId)` 幂等键落战绩 / 积分，夺权后再写（沿用 `reliable-delivery` 约束）。
- **验收**：同一 `roundId` 重投 5 次，玩家积分只变一次；跨服切主期间结算重复投递不双写。
- **落地**：
  - `misc`：`SettlementFact`（含 `Participant`）；`RoomManager.SettlementPort` 改为收事实。
  - `server-rpc`：`SettlementContract` / `SettlementApplyRequest` / `SettlementApplyReply` /
    `SettlementApplyCodec` / `SettlementWire` / `SettlementCalls`（操作名 `user.settlement.apply`）。
  - `crossserver`：`SettlementForwardingPort` 按座位拆成一人一份，经通道 B 投递；
    Fence 后停止，未知区服跳过（绝不兜底），失败只记日志不折成成功。
  - `mainserver`：`user_settlement` 表（主键 `(RoundId, UserId)`）、`SettlementRecordStore` /
    `JdbcSettlementRecordStore` / `SettlementService`（先记身份再加分）/ `SettlementRuntime` /
    `PeerSettlementApplyOperation`；`PlatformWriteModes` 登记该表为 IMMEDIATE。
  - 用例：`SettlementApplyCodecTest`、`SettlementForwardingPortTest`、`SettlementServiceTest`、
    `JdbcSettlementRecordStoreTest`、`PeerSettlementApplyOperationTest`。

### P4：路径 B 契约 ✅（2026-12-24 落地；不实现网关）
- 定义一次性房间票据 proto（`userId/roomId/leaseEpoch/expireAt/nonce/ratingDigest`），
  签发方游戏服、消费方跨服入口，用 Redis `GETDEL` 防重放（复用 `TicketRedisStore` 思路）。
- `MatchResult.linkMode` 字段预留；网关实现与灰度规则列为后续独立规划。
- **验收**：票据签发 → 消费 → 重放被拒的单元用例；`linkMode` 字段不会改变房间核心行为。
- **落地**：
  - `proto/com/zyd/game/crossserver/ticket/room_ticket.proto`（字段号 1–6 冻结、无 cmd 标签，
    只产出 `.ds` 供 `ProtobufDescriptorPool` 动态读值，不生成 Java 类）；
  - `misc/key/RoomTicketKeys`：`roomticket:<nonce>` 键空间，与登录票据隔离；
  - `crossserver/ticket`：`RoomTicket`（字段校验 + protobuf 编解码）、`RoomTicketStore`
    （签发写 `SETEX` + 消费 `GETDEL` + 毫秒级过期 + 四态拒绝理由）、`package-info`；
  - `RoomTicketStoreTest`（10 条）、`RoomTicketContractTest`（3 条）、
    `RoomProtoContractTest` 补 `MatchResultNotify` 字段断言。

### P5：加固与运维 ⏸️（2026-12-24 暂停；先做网关与灰度发布的大刀阔斧改造）
- 指标：匹配等待时长、凑桌成功率、房间数 / actor 数、切主次数、结算重投次数。
- GM 工作台：查看匹配队列 / 房间分片占用 / 强制解散（仅控制面，不进热路径）。
- **验收**：压测报告（并发匹配 1000 人）、混沌测试（杀跨服节点后租约过期接管）、GM 操作审计记录。
- **暂停原因**：用户决定先对网关与灰度发布做整体改造；路径 B 网关实现与灰度规则也并入该改造，
  不在本规划里单独推进。P5 的指标与 GM 工作台待该改造落地后再排期。

## 5. 风险与开放问题

| 风险 / 问题 | 处置 |
|---|---|
| `DoudizhuHandler/DdzRound` 留在 mainserver，跨服无法复用 | **已决策（2026-12-22）**：迁到 `games/doudizhu-room` 独立模块；Extension/Listeners 留在 mainserver |
| 匹配队列落点 | **已决策（2026-12-22）**：Redis ZSET 全局共享，不设本地内存过渡；已落地 |
| 跨服不认识会话，如何校验「这个 userId 有权进这个房间」 | 路径 A 由游戏服代理校验；路径 B 用一次性房间票据；房间入口只认票据摘要与代次 |
| 切主 / 合服时房间断裂 | 沿用租约 `ownerEpoch` Fence + DRAIN → FLUSHED 交接；房间不跨重启恢复，断裂即结算/解散需产品定策略 |
| 跨服回源延迟影响结算体验 | 结算走邮箱通道异步，先回「对局结束」事实；积分落账可稍后 |
| `RoomHost` 下沉波及现有本地房 | 下沉只搬接口声明，本地实现 factory 原样保留；全量回归 `mainserver` 用例 |

## 6. 验收总表

| 阶段 | 核心验收 | 判据 |
|---|---|---|
| P0 | 接口冻结 | SPI 与 proto 评审通过；无跨层依赖 |
| P1 | 跨服匹配三服凑桌 | 3 个 zoneId 收到同一 `roomId`；取消幂等 |
| P2 | 跨服房间一局 | 三端完成一局；切主 Fence 生效；重连恢复 |
| P3 | 结算幂等 | 重投 5 次只落账一次 |
| P4 | 票据防重放 | 一次消费成功、二次拒绝 |
| P5 | 压测 + 混沌 | 1000 人并发匹配；节点故障后租约接管 |

## 7. 与现有规划的关系

- 本文是 `room-framework-design-2026-12-17.md` 的**跨服扩展分册**，不改动其 §14 已定决策。
- 不替代 `doudizhu-h5-plan-2026-12-17.md`：客户端 M3/M4 与本规划 P2/P3 可并行，
  但 M3 的「快速匹配入口」需等 P1 协议冻结后接入。
- 不替代 `cross-server-sharding-design-2026-12-07.md`：本文只用其租约 / 代次 / 回源能力，不改底座。
- 完成后回填 `docs/plans/plan-todo.md` 与 `docs/history/plan-status.md`。
