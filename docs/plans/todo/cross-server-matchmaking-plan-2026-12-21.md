# 跨服匹配与对局承载规划（Cross-Server Matchmaking）

状态：**🚧 进行中（底座代码已落，生产闭环未接线）**（2026-12-21 草案；2026-12-26 代码审计回写）。
上游设计：`room-framework-design-2026-12-17.md` §14 决策 0（两条入口路径）、
`cross-server-sharding-design-2026-12-07.md`（租约 / 代次 / 回源三通道）、
`reliable-delivery-design-2026-11-24.md`（落账幂等）；第一款落地玩法为斗地主。

> **2026-12-26 审计结论（先看这里）**：P0、P3 已验收；P4 只完成契约/存储层，未接调用方。
> **P1、P2 只完成「纯计算 + Redis 队列 + RPC 契约 + 跨服单元 + 单测」的底座**：
> 跨服玩法模块没有生产 `ServiceLoader` 注册、两个模块的 purpose 撞名（都等于 `ddz-match`）、
> 凑桌后不建房也不下发 `2_103`/`2_104`、票据无签发/消费调用方。
> 因此 **P1 验收「三服收到同一 `roomId` 与路由」与 P2 验收「三区服经各自游戏服完成一局」目前都不成立**。
> 逐项证据见 §8，建议施工拆分见 §9；在 §9 的 A1–A4 完成前，不要把 P1/P2 标为已落地。
> 本次审计只改文档，未改任何代码。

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

## 1. 现状盘点与设计依据（2026-12-21 基线；2026-12-26 代码审计见 §8）

| 现状                        | 证据                                                                                                                             | 结论                     |
|-----------------------------|----------------------------------------------------------------------------------------------------------------------------------|--------------------------|
| 斗地主是本地房              | `mainserver/module/room/runtime/RoomManager.java` 按 `roomId.hashCode()` 串行；`DoudizhuHandler` 把回合态放进 `Room.pluginState` | 不同服玩家进不了同一局   |
| 入房只校验登录态与 `roomId` | `RoomCommandListeners.java` 的 `2_1` 处理                                                                                        | 无 zone 概念、无匹配入口 |
| 没有匹配器                  | `module/room/` 下无 `match/` 包，`2_0~2_4` 为建房 / 加入 / 离开 / 准备 / 再来一局                                                | 快速匹配需要从零做       |
| 跨服有承载底座              | `crossserver`：`ShardedCrossServerRouter` 校验 purpose/版本/租约/代次；`PeerGameServerGateway` 三通道回源                        | 可复用，但不是房间       |
| 跨服没有房间                | `crossserver` 无 Room/RoomManager；README 明确「不提供外网入口、不认识会话」                                                     | 需要新增玩法模块         |
| 边界正确                    | `crossserver/pom.xml` 生产依赖只含 `base-util/misc/actor-virtual/rpc-core/server-rpc`；**不依赖 mainserver**                     | 这条红线不能破           |
| 入口路径已定                | `room-framework-design` §14 决策 0：服务端在 `JoinRoom` 应答里决定 A/B；路径 B 用一次性房间票据                                  | 本规划延续，不重新决策   |
| `RoomHost` 位置有冲突       | `RoomHost` 接口在 `mainserver/.../module/room/runtime/`，而 crossserver 不能依赖 mainserver                                      | 必须先把 SPI 下沉        |

## 2. 目标架构

### 2.1 三种进程角色

```
玩家 ──WS──> 游戏服(玩家归属) ──内网 RPC──> 跨服匹配器(无状态) ──分配──> 跨服房间分片(有状态)
                    ▲                                                        │
                    └──────────────── 结算 / 事件回源（邮件 / RPC 入队 / 推流）────┘
```

| 角色     | 进程                                      | 职责                                                | 不做什么               |
|----------|-------------------------------------------|-----------------------------------------------------|------------------------|
| 游戏服   | `mainserver`                              | 登录态 / 风控 / 命令入口 / 结算落账                 | 不持有跨服对局状态     |
| 匹配器   | `crossserver`（独立 purpose，无状态单元） | 收匹配意图 → 凑桌 → 选分片 → 分配 `roomId` → 签票据 | 不跑房间、不碰玩家库   |
| 房间分片 | `crossserver`（有状态单元）               | 房间 actor、回合、计时、推送投影、产出结算事实      | 不写玩家库、不认识会话 |

匹配器与房间分片可以是同一进程内的不同 `purpose`，也可以分开部署；接口不绑定拓扑。

### 2.2 四个权威（贯穿全文的不变量）

| 权威     | 归属                                  | 约束                                                 |
|----------|---------------------------------------|------------------------------------------------------|
| 玩家归属 | 登录网关 + 游戏服                     | 决定数据所有权、风控、结算落账目标                   |
| 房间实例 | 跨服分片（租约 + `ownerEpoch` Fence） | 同一时刻只有一个 actor；`NOT_OWNER` 必须拒绝服务     |
| 对局结果 | 跨服房间产生 `roundId + summary`      | 只产出事实；不写任何玩家库                           |
| 结算落账 | 玩家所属游戏服                        | 幂等键绑定 `roundId + userId + 业务身份`，夺权后再写 |

### 2.3 两条入口路径（沿用已定决策）

- **路径 A（默认，本规划实现）**：客户端 → 游戏服 → 内网 RPC → 跨服房间 actor。
  游戏服是命令代理：验登录态 / 风控后转发，转发消息带 `userId/roomId/leaseEpoch`。
- **路径 B（本规划只定契约，不实现网关）**：游戏服在匹配成功应答里签发一次性房间票据
  （`userId/roomId/leaseEpoch/expireAt/rating` 摘要，Redis `GETDEL` 消费），
  客户端带票据直连跨服前置网关，网关只验票并映射到房间 actor，不碰账号体系。
  房间层只收 `GameCommand`，不感知走 A 还是 B。
- 切换幂等：切换后一律全量同步；房间用**连接代次**丢弃旧连接迟到消息。

## 3. 分层与模块调整

### 3.1 SPI 下沉（2026-12-23 实际落地形态与初稿不同）

初稿设想在 `misc/room/spi`（或等价中立包）定义承载端口并让 `RoomHost` 退化为不引用 `ServerContext` 的纯工厂。 **2026-12-26
审计核对的实际落地（提交 `304ae98`，2026-12-23）**：

- `RoomManager` 整体下沉到 `misc` 的 `com.zyd.game.misc.room.runtime`，四个承载端口作为它的嵌套接口保留：
  `RoomManager.RoomExecutor` / `RoomManager.LinksFactory` / `RoomManager.SettlementPort`，
  `TimerScheduler.Factory` 仍在 `com.zyd.game.misc.room.core`；
- **没有**新建 `misc/room/spi` 包；`RoomHost` 仍留在 `mainserver/.../module/room/runtime/`，
  只服务本地房（`localExecutor` / `localTimers` / `localLinks` / `loggingSettlementPort`，仍引用引擎 `ServerContext`）；
- `crossserver` 的 `DdzRoomUnit` 直接构造
  `new RoomManager(executor, linksFactory, settlementPort, timers, clock, random)`，
  注入自己的 `CrossRoomLinks` / `SettlementForwardingPort` / 分片 actor 计时器；
- `RoomManager` 另有 7 参构造可注入 `RoomMetrics`，但 `DdzRoomUnit` 仍用 6 参构造（未接指标）。

结论：跨服能复用 `RoomManager` 这一点已成立；但「统一 SPI 包 + 纯工厂 `RoomHost`」没有按初稿实施，
后续以本节实际形态为准，不要按初稿去 `misc/room/spi` 找接口。

### 3.2 新增模块归属

| 能力                                         | 放置                                                                                           | 理由                                               |
|----------------------------------------------|------------------------------------------------------------------------------------------------|----------------------------------------------------|
| 匹配规则（FIFO / 房型过滤 / 凑桌）           | `misc/match/core`（纯计算，注入 `Clock`）                                                      | 与 `room/core` 同级，可单测、可被两端复用          |
| 匹配器单元（RPC 入口 + 分片选择 + 票据签发） | `crossserver` 新 `CrossFeatureModule`（`purpose="ddz-match"`）                                 | 无状态、可随跨服集群扩缩                           |
| 跨服房间单元                                 | `crossserver` 新 `CrossFeatureModule`（`purpose="ddz-room"`）                                  | 复用 `misc/room/core` + 下沉后的 SPI               |
| 斗地主规则                                   | `games/doudizhu`（已存在，纯计算）                                                             | 不动                                               |
| 斗地主房间插件                               | `mainserver/module/doudizhu`（已存在）→ **新建 `games/doudizhu-room` 模块（2026-12-22 拍板）** | 插件要被跨服房间单元复用，不能留在 mainserver 私包 |
| 客户端                                       | `client/`（已存在）                                                                            | 不改技术栈，只加匹配入口 UI                        |

> **代码现状（2026-12-26 审计）**：`MatchCalls.PURPOSE = "ddz-match"`，而 `RoomCalls.PURPOSE = MatchCalls.PURPOSE`，
> 所以 `DdzRoomModule.purpose()` 目前也返回 `"ddz-match"`，与上表「两个 purpose」的目标冲突；
> 两个模块同时装会在 `CrossServerHost` 构造期被「两个模块声明了同一个 purpose」拒绝（见 §9 A2）。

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

| cmd     | 方向 | 用途                                                                                                               | 状态                         |
|---------|------|--------------------------------------------------------------------------------------------------------------------|------------------------------|
| `2_0`   | 上行 | 建房                                                                                                               | 已有                         |
| `2_1`   | 上行 | 加入 / 重连（幂等）                                                                                                | 已有，扩展携带匹配票据       |
| `2_2`   | 上行 | 离开                                                                                                               | 已有                         |
| `2_3`   | 上行 | 准备 / 取消                                                                                                        | 已有                         |
| `2_4`   | 上行 | 再来一局投票                                                                                                       | 已有                         |
| `2_5`   | 上行 | 快速匹配（`MatchReq`，实际字段 `roomType/rating`；初稿写的 `op=join` 未进 proto）                                  | **新增**                     |
| `2_6`   | 上行 | 取消匹配（`MatchCancelReq`，`roomType/ratingBucket`）                                                              | **新增**                     |
| `2_100` | 推送 | 房间状态（扩展 `route/endpoint` 字段）                                                                             | 扩展                         |
| `2_101` | 推送 | 结算                                                                                                               | 已有                         |
| `2_102` | 推送 | 房间解散（`RoomDismissedNotify`）                                                                                  | **已有，勿占用**             |
| `2_103` | 推送 | 匹配结果（`MatchResultNotify`，字段 `roomId/roomType/linkMode/route/userIds`；不含票据字段，票据是 P4 独立 proto） | **新增（原规划误写 2_102）** |
| `2_104` | 推送 | 匹配等待中 / 取消确认（`MatchAckNotify`，`roomType/status/position`）                                              | **新增**                     |
| `2_200` | 推送 | 房间错误                                                                                                           | 已有                         |

> **号段修正（2026-12-22）**：初稿把匹配结果写成 `2_102`，但 `2_102` 已被
> `RoomDismissedNotify` 占用；且一个 cmd 只能映射一条上行 message（proto-gen 的
> `ProtoValidator.putUnique` 会把两个 `2_5` 判为重复）。因此改为 `2_5` 入队 / `2_6` 取消两条 cmd、
> `2_103` 匹配结果 / `2_104` 匹配确认。实施前先跑 `proto-gen --check` 确认无冲突。

客户端 `MatchReq` 只携带 `roomType/rating`；`zoneId` 等由游戏服在 `match.join` RPC 中补齐
（`MatchJoinRequest` 字段：`requestId/userId/zoneId/roomType/rating/enqueuedAtMs`）。
`MatchResultNotify` 由服务端下发 `linkMode=A|B`，客户端不能自选；当前 `DdzMatchUnit` 也还没有产出 `linkMode`。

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

### P1：无状态匹配器 + Redis ZSET 全局队列 🚧（底座代码已落，验收未达；2026-12-26 审计）

- ✅ `misc/match`：`MatchIntent` / `Matchmaker`（房型过滤 + 评分窗口 + FIFO，5 条用例）、
  `MatchQueueStore` / `RedisMatchQueueStore`（ZSET 入队 / 取消 / 快照 / 移除，7 条用例）；
  ZSET 命令以 default 方法加到 `RedisNode`（`JedisRedisNode` 真实覆盖），key 形状 `match:<roomType>:<bucket>`，
  member = `userId|zoneId|rating|time|roomType`。去重为「先 ZRANGE 找旧 member 再 ZREM」，
  当前假定单匹配器 actor 串行；多 matcher 部署前需改成 Lua 原子脚本（P5）。
- ✅ `server-rpc/match`：`MatchContract`（`match.join` / `match.cancel`）+ `MatchJoinCodec` / `MatchCancelCodec`
  （`MatchCodecTest` 15 条）；`RoomContract`（`room.enter`）+ `RoomEnterCodec`（`RoomEnterCodecTest` 10 条）。
- ✅ `crossserver/match`：`DdzMatchUnit` + `DdzMatchModule`（`purpose()` 目前返回 `MatchCalls.PURPOSE` = `"ddz-match"`；
  `DdzMatchUnitTest` 10 条：入队即裁决、凑满 3 人整体移除、取消幂等、无存储拒绝）。
- ✅ `mainserver`：`2_5` / `2_6` 入口（`RoomCommandListeners.handleMatch` / `handleMatchCancel`）把意图经
  `CrossServerRouterGateway.call` 送出；`2_1` 本地无房时经 `room.enter` 进跨服房（`enterCrossRoom`）。
- ❌ 未达验收（2026-12-26 审计发现的缺口）：
    1. `DdzMatchUnit.join` 凑满只 `removeAll` 并回 `MatchJoinReply(accepted=true, position=0, "OK")`；
       回执**没有桌成员、没有选分片、没有 `roomId`、没有 `route`**（`MatchJoinReply` 只有 `accepted/position/reason`）。
    2. 凑桌成功后**没有建房**：`RoomCalls` 只有 `room.enter` 没有 `room.create`，`DdzRoomUnit.createRoom` 仅包内可见；
       服务端也没有任何代码下发 `2_103` / `2_104`（`PeerRoomPushOperation` 只登记 `2_100/2_101/2_102/2_200`）。
    3. `DdzMatchModule` / `DdzRoomModule` 缺生产接线：`crossserver/src/main/resources` 没有
       `META-INF/services/com.zyd.game.crossserver.CrossFeatureModule`（仅测试资源里登记了 `TestFeatureModule`），
       生产代码无任何 `new DdzMatchModule(...)` / `new DdzRoomModule(...)`；两者也没有 ServiceLoader 需要的无参构造
       （`DdzMatchModule(MatchQueueStore)`、`DdzRoomModule(WarZoneUnitContext)`）；`crossserver` 配置也没有 Redis/
       `MatchQueueStore` 注入键。
    4. `DdzRoomModule.purpose()` 与 `DdzMatchModule.purpose()` 同为 `"ddz-match"`（
       `RoomCalls.PURPOSE = MatchCalls.PURPOSE`），
       两个模块同时装会被 `CrossServerHost` 的重复 purpose 校验拒绝；这是 §3.2 目标与代码的直接冲突。
    5. `mainserver` 的 `2_5` 只回 `resultConst`，没有保存匹配结果/房间映射，也不下推 `2_104`（`MatchAckNotify`）与 `2_103`；
       `client/src/state/session.ts` 只有 `startMatch/cancelMatch` 与状态字段，无页面入口，收到 `2_103` 后也不触发 `2_1`。
- **验收（未变）**：三台模拟游戏服（不同 zoneId）各发一个匹配请求，收到同一 `roomId` 与路由；
  取消匹配幂等；匹配器进程重启不丢状态。
- **现状**：验收不成立（缺口 1–5）；仅单元级/编解码用例绿。

> **匹配器的无状态指「不持有队列 / 房间实例」**：队列状态在 Redis ZSET（2026-12-22 拍板），
> 房间实例在跨服分片 actor。匹配器进程可随时重启，凑桌进度不丢。
> 这是本规划最容易被误读的点，实施时不得把队列塞回匹配器内存。
>
> **2026-12-22 进度**：纯计算层与 Redis 队列存储都已落地并全链路回归通过
> （15 模块 clean test 全绿）。ZSET 命令用 default 方法加到 `RedisNode`，
> `JedisRedisNode` 覆盖为真实命令（真 Redis 用例验证），测试替身无需改动就能继续编译。
> **2026-12-23** 补落了 RPC 契约、`DdzMatchUnit`/`DdzMatchModule`、`mainserver` `2_5/2_6` 入口（提交 `304ae98`），
> 但如上方缺口所述，凑桌结果没有接到建房与 `2_103`，生产装配也未完成。

### P2：SPI 下沉 + 跨服房间承载（路径 A 闭环）🚧（单元级已落，生产闭环与验收未达；2026-12-26 审计）

- ✅ SPI 落差：实际把 `RoomManager` 整体下沉到 `misc.room.runtime`（端口为嵌套接口），`RoomHost` 仍在 `mainserver`；
  详见 §3.1。`mainserver` 保留本地工厂，`crossserver` 的 `DdzRoomUnit` 用跨服执行器/推送/结算/计时器装配。
- ✅ `crossserver/match`：`DdzRoomUnit` + `DdzRoomModule`（`purpose()` 目前实际返回 `"ddz-match"`）；
  `CrossRoomLinks` 走通道 C `room.game:<cmd>` 逐座位回源；`SettlementForwardingPort` 走通道 B 回源结算；
  `DdzRoomUnitTest` 12 条、`CrossRoomThreeZoneTest` 5 条（进程内同步执行器模拟三区服进房、推送寻址、
  重连恢复座位、旧实例 Fence 后回 `NOT_OWNER` 且停止推送）。
- ✅ `mainserver`：`2_1` 本地无房时走 `room.enter` 进跨服房；`PeerRoomPushOperation` 承接通道 C 的
  `2_100/2_101/2_102/2_200` 下行。
- ❌ 未达验收（2026-12-26 审计发现的缺口）：
    1. 模块装配同上（无 services 注册、无无参构造、无 Redis/网关装配入口），`DdzRoomModule` 还把
       `WarZoneUnitContext` 放在模块构造参数里（按 `CrossFeatureModule` 约定应在 `createUnit(context)` 取）。
    2. `room.enter` 入参 `RoomEnterRequest` 只有 `requestId/userId/zoneId/roomId/roomType`，**没有 `leaseEpoch`
       、没有票据字段**；
       `DdzRoomUnit.enter` 只检查本地 `fenced` 标志（被 Fence 回 `NOT_OWNER`）并让 `RoomManager.join` 处理，
       没有在入口校验租约代次 / 票据摘要（入站 purpose/版本/租约校验在宿主路由层，不在房间单元）。
    3. 跨服房间只能由 `DdzRoomUnit.createRoom` 在进程内创建（包内可见）；**没有匹配结果驱动的建房路径**，
       「凑桌 → 建房 → 2_103 → 2_1 进房」整条链断开。
    4. `CrossRoomThreeZoneTest` 直接在进程内 `createRoom` + `enter`，不经过 `mainserver`/真实 RPC 网关，
       未覆盖「经各自游戏服完成一局」与「新实例接管」；验证的是单元行为（表内注释亦如此说明）。
    5. 规划要求跨服 `RoomPushLinks` 走网关「在线实时推、离线邮件、通知降级」；实际 `CrossRoomLinks`
       只走通道 C 可丢通知，离线直接丢（注释明确：重连由进房重放全量状态恢复），**没有邮件/降级**。
    6. `DdzRoomUnit` 用 6 参 `RoomManager` 构造，未注入 `RoomMetrics`（跨服房间无指标）；
       `RoomCalls.PURPOSE = MatchCalls.PURPOSE`，与注释「匹配/房间分开成两个 purpose」矛盾。
- **验收（未变）**：三个不同 zoneId 的客户端经各自游戏服连入同一跨服房间，完成一局斗地主；
  强制切主后旧实例收到 `NOT_OWNER` 并停止服务，新实例接管；断线重连恢复座位。
- **现状**：仅覆盖了「进程内进房/推送寻址/重连/旧实例 Fence」的单元级行为；生产闭环与验收不成立。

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
    - **2026-12-26 审计核对**：上述类与 `user_settlement` 表（`db/schema/20-user_z.schema.sql`）存在；
      `PlatformWriteModes` 已把 `user_settlement` 登记为 IMMEDIATE；`ItemStoreExtension` 安装 `SettlementRuntime`，
      `PeerExtension` 登记 `PeerSettlementApplyOperation`。注意跨服侧 `SettlementForwardingPort` 只在
      `DdzRoomUnit` 构造中注入，而 `DdzRoomUnit` 尚未生产接线（见 §9 A4）。

### P4：路径 B 契约 ✅（2026-12-24 契约/存储落地；2026-12-26 审计：未接调用方）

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
    - **2026-12-26 审计**：`RoomTicketStore` 只在上述测试中被引用，生产代码没有签发方（游戏服）也没有消费方
      （跨服入口）；`2_103` 的 `MatchResultNotify` 字段里也没有票据。作为「路径 B 契约层」成立，
      但连路径 A 的 `room.enter` 目前也未携带/校验票据或 `leaseEpoch`（见 §8 第 7、8 行）。

### P5：加固与运维 ⏸️（2026-12-24 暂停；先做网关与灰度发布的大刀阔斧改造）

- 指标：匹配等待时长、凑桌成功率、房间数 / actor 数、切主次数、结算重投次数。
- GM 工作台：查看匹配队列 / 房间分片占用 / 强制解散（仅控制面，不进热路径）。
- **验收**：压测报告（并发匹配 1000 人）、混沌测试（杀跨服节点后租约过期接管）、GM 操作审计记录。
- **暂停原因**：用户决定先对网关与灰度发布做整体改造；路径 B 网关实现与灰度规则也并入该改造，
  不在本规划里单独推进。P5 的指标与 GM 工作台待该改造落地后再排期。
- **2026-12-26 审计补充**：P5 的条目当前均未开工证据：匹配队列仍是「ZRANGE + ZREM」两步（非 Lua 原子）；
  `RoomMetrics` 只接了本地房（`MicrometerRoomMetrics`），`DdzRoomUnit` 未注入；无匹配/房间 GM 工作台；
  无 1000 人并发压测或跨服节点故障接管报告。

## 5. 风险与开放问题

| 风险 / 问题                                              | 处置                                                                                               |
|----------------------------------------------------------|----------------------------------------------------------------------------------------------------|
| `DoudizhuHandler/DdzRound` 留在 mainserver，跨服无法复用 | **已决策（2026-12-22）**：迁到 `games/doudizhu-room` 独立模块；Extension/Listeners 留在 mainserver |
| 匹配队列落点                                             | **已决策（2026-12-22）**：Redis ZSET 全局共享，不设本地内存过渡；已落地                            |
| 跨服不认识会话，如何校验「这个 userId 有权进这个房间」   | 路径 A 由游戏服代理校验；路径 B 用一次性房间票据；房间入口只认票据摘要与代次                       |
| 切主 / 合服时房间断裂                                    | 沿用租约 `ownerEpoch` Fence + DRAIN → FLUSHED 交接；房间不跨重启恢复，断裂即结算/解散需产品定策略  |
| 跨服回源延迟影响结算体验                                 | 结算走邮箱通道异步，先回「对局结束」事实；积分落账可稍后                                           |
| `RoomHost` 下沉波及现有本地房                            | 下沉只搬接口声明，本地实现 factory 原样保留；全量回归 `mainserver` 用例                            |

## 6. 验收总表

| 阶段 | 核心验收         | 判据                                    | 现状（2026-12-26 审计）                                                              |
|------|------------------|-----------------------------------------|--------------------------------------------------------------------------------------|
| P0   | 接口冻结         | SPI 与 proto 评审通过；无跨层依赖       | ✅ 已落地（`games/doudizhu-room`、`room.proto` 号段、跨层依赖未破）                  |
| P1   | 跨服匹配三服凑桌 | 3 个 zoneId 收到同一 `roomId`；取消幂等 | ❌ 未达：凑桌回执无成员/`roomId`/路由，不建房，无 `2_103`/`2_104`，模块未生产注册    |
| P2   | 跨服房间一局     | 三端完成一局；切主 Fence 生效；重连恢复 | ⚠️ 仅单元级：进程内进房/寻址/重连/旧实例 Fence 通过；经游戏服与真实 RPC 的闭环未成立 |
| P3   | 结算幂等         | 重投 5 次只落账一次                     | ✅ 代码与用例齐；跨服侧注入随 `DdzRoomUnit` 尚未生产接线                             |
| P4   | 票据防重放       | 一次消费成功、二次拒绝                  | ✅ 契约/存储层与用例（`RoomTicketStoreTest` 10 条）；未接签发/消费调用方             |
| P5   | 压测 + 混沌      | 1000 人并发匹配；节点故障后租约接管     | ⏸️ 暂停；Lua 原子队列、指标、GM 工作台、压测/混沌均未做                               |

## 7. 与现有规划的关系

- 本文是 `room-framework-design-2026-12-17.md` 的**跨服扩展分册**，不改动其 §14 已定决策。
- 不替代 `doudizhu-h5-plan-2026-12-17.md`：客户端 M3/M4 与本规划 P2/P3 可并行，
  但 M3 的「快速匹配入口」需等 P1 协议冻结后接入。
- 不替代 `cross-server-sharding-design-2026-12-07.md`：本文只用其租约 / 代次 / 回源能力，不改底座。
- 完成后回填 `docs/plans/plan-todo.md` 与 `docs/history/plan-status.md`。

## 8. 2026-12-26 代码审计：文档声明 vs 代码事实

审计方式：逐条对照本文 P0–P5 的「落地 / 验收」声明与 `crossserver` / `mainserver` / `misc` / `server-rpc` / `proto` /
`client` 源码；
本次**未改代码、未重跑全量测试**，结论基于静态阅读（相关测试类与方法数按 `@Test` 静态计数）。

| #  | 文档声明                                                                    | 代码事实（证据）                                                                                                                                                                                                                                                                                                                                                                             | 判定                                                             |
|----|-----------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------|
| 1  | P0：`games/doudizhu-room` 建好、插件迁入、Extension/Listeners 留 mainserver | 模块内 `DdzRound` / `DoudizhuHandler` + `DdzRoundTest`；`mainserver/.../module/doudizhu/` 仅 `DoudizhuExtension` / `DoudizhuListeners` / `package-info`                                                                                                                                                                                                                                      | ✅ 成立                                                          |
| 2  | P1：`2_5` / `2_6` 命令入口已落地                                            | `RoomCommandListeners.handleMatch` / `handleMatchCancel` 存在并调用 `gateway.call`；但只回 `resultConst/resultMsg`，不写匹配映射、不推 `2_103`/`2_104`                                                                                                                                                                                                                                       | ⚠️ 仅入口壳，闭环缺失                                            |
| 3  | P1：凑齐后选分片、分配 `roomId`、回告游戏服并推 `MatchResultNotify`         | `DdzMatchUnit.join` 凑满只 `store.removeAll(...)` 后返回 `MatchJoinReply(true, 0, "OK")`；`MatchJoinReply` 仅 `accepted/position/reason`；`RoomCalls` 只有 `room.enter`、无 `room.create`；`DdzRoomUnit.createRoom` 仅包内可见；全仓无 `MATCH_RESULT`/`MATCH_ACK` 的下发代码（仅常量与客户端映射）                                                                                           | ❌ 未实现                                                        |
| 4  | P1/P2：crossserver 有 `ddz-match` / `ddz-room` 两个 purpose 的玩法模块      | `MatchCalls.PURPOSE="ddz-match"`；`RoomCalls.PURPOSE = MatchCalls.PURPOSE`，故 `DdzRoomModule.purpose()` 也是 `"ddz-match"`；两模块同时注册会被 `CrossServerHost` 重复 purpose 校验拒绝                                                                                                                                                                                                      | ❌ 冲突                                                          |
| 5  | P1/P2：玩法模块由宿主 `ServiceLoader` 装载                                  | `crossserver/src/main/resources` 无 `META-INF/services/com.zyd.game.crossserver.CrossFeatureModule`（只有 `src/test/resources/...` 指向 `TestFeatureModule`）；生产代码无 `new DdzMatchModule` / `new DdzRoomModule`；两模块无无参构造（`DdzMatchModule(MatchQueueStore)`、`DdzRoomModule(WarZoneUnitContext)`）；`CrossServerHostConfig` 无 Redis / 队列键，无法构造 `RedisMatchQueueStore` | ❌ 未接线                                                        |
| 6  | P2：入站校验 purpose / 版本 / 租约 / `ownerEpoch`                           | 宿主路由层做 purpose/版本/租约/代次校验；房间单元 `DdzRoomUnit.enter` 只判 `fenced`（回 `NOT_OWNER`）；`RoomEnterRequest` 仅 `requestId/userId/zoneId/roomId/roomType`，无 `leaseEpoch` / 票据字段                                                                                                                                                                                           | ⚠️ 部分（仅宿主层 + 本地 Fence 标志）                            |
| 7  | P2 验收：三区服经各自游戏服完成一局；切主后新实例接管；重连恢复             | `CrossRoomThreeZoneTest` 5 条在进程内用 `SyncExecutor` + 记录型网关直接 `createRoom`/`enter`，不经 `mainserver`/RPC；`DdzRoomUnitTest` 12 条覆盖进房/座位/重连/旧实例 `onFenced`；无「新实例接管」用例；`CrossRoomLinks` 离线直接丢推送，无规划所说的邮件/降级                                                                                                                               | ❌ 未达验收（仅单元级）                                          |
| 8  | P2：`RoomHost` 下沉为纯工厂、端口迁到 `misc/room/spi`                       | 实际无 `misc/room/spi` 包；`RoomManager` 下沉为 `misc.room.runtime`，端口为嵌套接口（`RoomExecutor`/`LinksFactory`/`SettlementPort`）；`RoomHost` 仍在 `mainserver` 且引用 `ServerContext`                                                                                                                                                                                                   | ⚠️ 与初稿不同（跨服复用已成立）                                  |
| 9  | P3：结算回源与幂等                                                          | `SettlementForwardingPort`（跨服，通道 B）、`server-rpc` 的 `SettlementContract` 等 6 类、`mainserver` 的 `user.settlement` 5 类、`user_settlement` 表、`PlatformWriteModes` IMMEDIATE 登记；`ItemStoreExtension` 安装 `SettlementRuntime`、`PeerExtension` 登记入站 Operation；`SettlementForwardingPortTest` 7 条已存在                                                                    | ✅ 已落地（跨服侧仅在 `DdzRoomUnit` 构造注入，随 #5 未生产接线） |
| 10 | P4：票据 proto + `GETDEL` 防重放                                            | `proto/.../room_ticket.proto` + `.ds`；`misc.key.RoomTicketKeys`；`crossserver/ticket/RoomTicket` / `RoomTicketStore`；`RoomTicketStoreTest` 10 条、`RoomTicketContractTest` 3 条；`RoomTicketStore` 在测试之外无任何调用方                                                                                                                                                                  | ✅ 契约层；❌ 未接调用方                                         |
| 11 | 客户端通过 `2_1` 进房、M3 快速匹配入口                                      | `client/src/sdk/commands.ts` 有 `2_5`/`2_6`/`2_103`/`2_104` 映射，`client/src/state/session.ts` 有 `startMatch/cancelMatch` 与 `2_103/2_104` 状态处理；无 Vue 组件调用 `startMatch`，`2_103` 后不触发 `2_1`                                                                                                                                                                                  | ⚠️ 仅 SDK/状态层                                                 |
| 12 | 附带文档/注释漂移                                                           | `misc/room/core/RoomLinks.java` javadoc 把 `2_101` 写成 `2_102`、`2_102` 写成 `2_103`（代码注释，本次未改）；`room-framework-design` §5.1 号段表为旧版（本次已按 `room.proto` 校正）；`crossserver/README.md` §7 用例数仍写旧值「71 条」（状态表已记 2026-12-26 为 126 条 / 9 skip）                                                                                                         | ⚠️ 待同步                                                        |

**审计小结**：真正缺的不是「算法」或「模型」，而是**生产装配与串联**——
① 两个模块没有可被 `CrossServerHost` 装载的入口且 purpose 撞名；
② 匹配回执不携带桌成员/房号/路由，凑桌后无人建房；
③ 跨服到游戏服的下行命令表缺 `2_103`/`2_104`；
④ 游戏服收到匹配结果后没有会话映射与推送；
⑤ 票据/租约代次没有进入 `room.enter`。
在这五项补上之前，P1、P2 的验收无法执行，P3 的跨服侧也跑不到生产路径。

## 9. 建议施工拆分（2026-12-26 拟，待确认后开工；本轮不实施）

> 原则：先让宿主能装上模块并拆开 purpose（A2），再补匹配结果闭环（A3），再补房间入口与真实链路（A4），
> 最后视网关/灰度改造裁决接不接票据（A5）。每一步都要求「单测 + 可执行验收」同时提交，不再只交单元。

| 序号 | 事项                             | 改动面（预计）                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | 完成判据                                                                                                                          |
|------|----------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------|
| A1   | 注释与文档对齐                   | `RoomLinks` javadoc 号段；`crossserver/README.md` 用例计数与 purpose 说明；本规划 §8 遗留项                                                                                                                                                                                                                                                                                                                                                                                                | 文档/注释与 `room.proto`、`proto/README.md`、实际 purpose 一致                                                                    |
| A2   | purpose 拆分 + 模块生产装配      | `RoomCalls.PURPOSE` 改为 `"ddz-room"`（`DdzRoomModule` 返回它；`DdzMatchModule` 保持 `"ddz-match"`）；`DdzRoomModule` 改为无参/工厂可构造，`createUnit(ctx)` 用传入 `ctx.gateway()`；为两模块提供 `ServiceLoader` 可实例化的装配入口（例如读取跨服配置/环境构造 `RedisMatchQueueStore`）；补 `META-INF/services/...`（生产资源）；`crossserver` 增加匹配队列 Redis 配置键与校验、`crossserver.properties` 模板补 `purposes=ddz-match,ddz-room`；补 `CrossServerBootstrap` 装载两模块的用例 | 宿主启动加载两模块不报 purpose 冲突；配置缺 Redis 时启动期明确失败（不静默）；`purposes` 与模块一一对应                           |
| A3   | 匹配结果闭环（P1 验收）          | 扩展 `MatchJoinReply` / `MatchJoinCodec`（升版本，两端同步上线）或新增 `MatchResult` RPC：凑齐时返回桌成员（userId/zoneId）、`roomId`、`route`、`linkMode`；`ddz-room` 增加建房入口（`room.create` RPC 或内部协调）并分配 `roomId`、登记 `zoneOfUser`；`mainserver` `handleMatch` 写会话/房间映射并推 `2_103`/`2_104`（`PeerRoomPushOperation` 登记新 cmd，补跨服下行）；客户端补匹配入口与收 `2_103` 后 `2_1` 进房                                                                        | 三台模拟游戏服（不同 zoneId）各发 `2_5` 后收到同一 `roomId` 与可解析路由；`2_104` 等待/取消回执；取消幂等；匹配器进程重启不丢队列 |
| A4   | 房间入口与生产链路（P2 验收）    | `RoomEnterRequest` 增 `leaseEpoch`（及票据/摘要占位，按 A5 裁决）；`DdzRoomUnit.enter` 校验代次（`NOT_OWNER` 语义）与票据摘要；把 `DdzRoomUnit` 构造注入的 `RoomMetrics` 补上（可复用 `RoomManager` 7 参构造）；明确 `CrossRoomLinks` 是否需要离线邮件/降级（如需按规划补，否则修订规划文字）；补经真实 `mainserver`/网关的三区服进房完成一局、切主新实例接管、断线重连用例                                                                                                                | 三端经各自游戏服完成一局斗地主；切主后旧实例回 `NOT_OWNER` 并停推、新实例接管；重连回原座位；指标可见                             |
| A5   | P4 票据接线（可选/并入网关改造） | 游戏服在匹配结果或 `2_103` 签发 `RoomTicketStore.issue`；跨服入口消费 `GETDEL` 并把票据摘要映射到房间；重放拒绝端到端用例；`linkMode` 下发                                                                                                                                                                                                                                                                                                                                                 | 签发 → 消费 → 重放拒绝端到端通过；路径 A 不受影响                                                                                 |
| A6   | P5 加固（保持暂停）              | 匹配队列 Lua 原子脚本（支撑多 matcher）；匹配等待/成功率/房间数/切主/结算重投指标；GM 工作台（只读查询/强制解散，审计）；1000 人并发与杀节点租约接管压测                                                                                                                                                                                                                                                                                                                                   | 压测报告、混沌报告、GM 审计记录；P5 解冻前不做                                                                                    |
