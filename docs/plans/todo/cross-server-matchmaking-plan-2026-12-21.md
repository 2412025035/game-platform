# 跨服匹配与对局承载规划（Cross-Server Matchmaking）

状态：**🚧 代码闭环已接线（P1/P2/P4 及 A2–A4、A5-L、A6-1/2/4、A6-3a 已落地）；P1/P2 真多进程验收未达**（2026-12-21 草案；2026-12-26 代码审计；2026-12-27 A2–A4 / A5-L / A6-1·2·4 / A6-3a 实施）。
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
>
> **2026-12-27 实施进展（先看这里）**：A2/A3/A4 已接线并通过单测/进程内链路用例（详见 §10）；
> A5-L（票据闭环，不下发客户端）与 A6-1/2/4（Lua 原子队列 + 组隔离、跨服指标、压测与混沌报告）已落地（详见 §12）。
> 压测报告：`archive/reports/cross-match-load-2026-12-27.md`；混沌报告：`archive/reports/cross-node-chaos-2026-12-27.md`。
> **仍未做**：A6-3b 强制解散（管理面 + 产品语义待定）；路径 B 网关与票据签名/下发客户端；以及「三台真游戏服进程 + 真库/Redis/控制面」的多进程验收
> （当前压测为进程内真实单元 + 真 Redis、混沌为跨服宿主真多进程 + 真库/Redis + 控制面）。
>
> **2026-12-28 房间改造收口（先看这里）**：`archive/plans/done/room-refactor-plan-2026-12-27.md` P1–P6 已全部完成并验收：
> `room.command` 已删除，语义化 RPC（`room.leave/ready/nextRound/gameCommand`，请求带 `leaseEpoch`）已接线；
> 跨服已通用化为 `crossserver.room.RoomModule/RoomUnit` 与 `crossserver.match.MatchModule/MatchUnit`（purpose `room`/`match`），
> 插件 SPI 由 `GamePlugins` 在游戏服与跨服组合根装配，`games/doudizhu` 已并入 `games/doudizhu-room` 并删除。
> 正文 §8/§10/§12.8 中出现的旧类名/旧 purpose/旧协议为 2026-12-26–27 历史审计快照，现行口径以上述 done 文档与源码为准；
> 唯一剩余验收仍是三台真游戏服 + 真库/Redis/控制面的多进程联调（见 `plan-active.md` P0-1）。
> **A6-3a 只读查询（2026-12-27）**：GM 新增 `GET /api/gm/crossserver/match/queues` 与 `.../queues/entries`（默认关闭，
> 只发 `SCAN`/`ZCARD`/`ZRANGE`；配置 `gm.crossserver.*`；gm-web 增「跨服队列」页，详见 §12.6）。
> **已知技术债（2026-12-27 复核；§12.8 第 1 条已随房间改造 P4 代码落地，其余仍待重构，正文为历史审计快照）**：`room.command` 原始 `cmd` 透传已替换为语义化 RPC（`room.leave/ready/nextRound/gameCommand`），
> `RoomContract` / `RoomCalls` / `DdzRoomUnit` / `RoomCommandListeners` / `DoudizhuListeners` 按现行契约接线；
> 剩余 `DdzRoomUnit` 通用化、插件 SPI 接线、`games/doudizhu` 合并与 P6 清理由该方案 P4–P6 收尾。
>
> **2026-12-29 三服真多进程验收施工进展（先看这里）**：P0-1 开工，按四段推进（进度记录）——
> 1. **已修跨服推送断点**：`GamePlugin` 增 `pushCommands()`（`DoudizhuPlugin` 声明 `3_3/3_100/3_101/3_102/3_200`），
>    `PeerRoomPushOperation` 按插件登记 `room.game:<cmd>` 入站（`RoomExtension` 传入插件表），`Room.join` 重连时一律重放 `2_100`；
>    定向用例 misc 50 / mainserver 16 / crossserver 2 全绿。
> 2. **验收脚手架已落地并编译通过**：`crossserver` 测试侧新增 `GameServerMatchFlowProbe`（游戏服子进程，走生产
>    `CrossServerRouterGateway`/`PeerService`/`MatchFlowService`/真实编解码与自动出牌）、`ThreeGameServerMatchE2ETest`
>    （三游戏服 + room 主备 + match 主 + 真 `WarZonePublishProcess` + 真库/Redis，覆盖 P1 取消幂等/匹配器重启/同 `roomId` 与路由，
>    P2 三端一局/重连/强制切主 Fence/NOT_OWNER 刷新/新主接管）、`ChildProcess` stdin 命令通道、
>    `CrossServerDbTestSupport.prepareSingleGroup`（单组 `{1,2,3}` 主备）。
> 3. **待做**：用真 MySQL/Redis 实跑该用例并修运行期缺陷（Stage 3）。
> 4. **待做**：`archive/reports/` 验收证据 + 收口三步（Stage 4）。
> 当前状态：代码与编译已绿，**真库/Redis 实跑未完成，P1/P2 仍不得标为已验收**。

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
| P1   | 跨服匹配三服凑桌 | 3 个 zoneId 收到同一 `roomId`；取消幂等 | 🟡 代码闭环已接线（2026-12-27）：purpose 拆分 + 生产装配、`match.found` fanout、`room.create` 幂等建房、`2_103`/`2_104`、客户端匹配入口；单测/进程内三区服模拟通过，真进程三服待联调 |
| P2   | 跨服房间一局     | 三端完成一局；切主 Fence 生效；重连恢复 | 🟡 代码闭环已接线（2026-12-27）：`room.enter` 带 `leaseEpoch` 校验、`room.enterByTicket` 票据进房、通道 C 通知带 userId 寻址、房间指标；命令已改为语义化 RPC（`room.leave/ready/nextRound/gameCommand`，见 `archive/plans/done/room-refactor-plan-2026-12-27.md` §2.1.3；`leave/ready/nextRound` 补 `leaseEpoch` 待完成）；进程内三区服进房+准备开局/重连/切主通过，真进程闭环待联调 |
| P3   | 结算幂等         | 重投 5 次只落账一次                     | ✅ 代码与用例齐；跨服侧注入随 `DdzRoomUnit` 尚未生产接线                             |
| P4   | 票据防重放       | 一次消费成功、二次拒绝                  | ✅ 服务端闭环（2026-12-27 A5-L）：ticket 迁 `server-rpc`（`com.zyd.game.rpc.ticket`），游戏服匹配成功后 `MatchFlowService` 签发票据（不下发客户端，`linkMode` 仍 A）；跨服新增 `room.enterByTicket`（`GETDEL` 一次性消费 + 代次校验 + `TICKET_*`/`NOT_OWNER`/`ROOM_NOT_FOUND`）；`DdzRoomTicketTest` / `RoomTicketStoreTest` / `MatchFlowServiceTest` / `CrossMatchRoomFlowTest` 覆盖命中/重放/过期/旧代次/失败兜底 |
| P5   | 压测 + 混沌      | 1000 人并发匹配；节点故障后租约接管     | ✅ 部分（2026-12-27 A6-1/2/4 + A6-3a）：Lua 原子队列 + 按组隔离、跨服指标（日志 + Micrometer + 可选 `/metrics`）、`CrossMatchLoadTest`（1000 人单/双 matcher）、`CrossServerNodeChaosTest`（杀房间/匹配主节点租约接管）、两份报告；GM 只读队列查询（`/api/gm/crossserver/match/queues*` + gm-web 页面）；**A6-3b 强制解散未做** |

## 7. 与现有规划的关系

- 本文是 `room-framework-design-2026-12-17.md` 的**跨服扩展分册**，不改动其 §14 已定决策。
- 不替代 `doudizhu-h5-plan-2026-12-17.md`：客户端 M3/M4 与本规划 P2/P3 可并行，
  但 M3 的「快速匹配入口」需等 P1 协议冻结后接入。
- 不替代 `cross-server-sharding-design-2026-12-07.md`：本文只用其租约 / 代次 / 回源能力，不改底座。
- 完成后回填 `docs/plans/plan-active.md` 与 `archive/history/plan-status.md`。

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

## 10. 2026-12-27 实施记录：A2 → A3 → A4

> 本轮按 §9 的 A2→A3→A4 施工；A5/A6 与真多进程验收仍未做。

### A2 purpose 拆分 + 模块生产装配（已完成）

- `RoomCalls.PURPOSE = "ddz-room"`（`MatchCalls.PURPOSE` 保持 `"ddz-match"`），两个模块不再撞名。
- `DdzMatchModule` / `DdzRoomModule` 都有了无参构造并登记到生产 `crossserver/src/main/resources/META-INF/services/...`；
  `DdzRoomModule.createUnit` 改用宿主传入的 `ctx.gateway()` 与 `ctx.ownerEpoch()`（不再持有构造期 context）。
- `CrossServerHostConfig` 新增 `matchQueue.redis.host/port/db`；启用 `ddz-match` 却缺 host/port 在解析期直接报错；
  `CrossServerBootstrap` 在 `ServiceLoader` 前把这三项导出到系统属性，并且只装载配置 `purposes` 点名的模块
  （同一发行 jar 可给只跑匹配 / 只跑房间的节点复用；配置启用却无模块仍启动失败）。
- 测试：`CrossServerHostConfigTest` 增 4 条 Redis 配置校验；`DdzModuleWiringTest` 4 条（purpose 不等、生产 services 文件、
  Bootstrap 过滤、宿主构造期不报 purpose 冲突）。

### A3 匹配结果闭环（已完成代码与单测级验收）

- 匹配单元凑齐时生成 `matchId`，按成员区服逐个经通道 C 推 `match.found`（`MatchFoundNotice` + `MatchFoundCodec`）；
  候选先按 `ctx.zoneIds()` 过滤，保证同桌玩家路由到同一分组。
- `ddz-room` 增加 `room.create`：以 `matchId` 幂等，第一次建房分配 `roomId`，同桌三次调用拿到同一房号。
- `mainserver` 新增 `MatchFlowService`/`MatchFlowRuntime`/`PeerMatchOperation`：收 `match.found` → 幂等 `room.create`
  → 写 `userId → (roomId, roomType, route, leaseEpoch)` 绑定 → 在线推 `2_103`（`roomId/roomType/linkMode=A/route/userIds`）；
  `2_5` 回 `2_104 QUEUED{position}`、`2_6` 回 `2_104 CANCELLED`；`route` 用 `MatchResultRoute` 可解析格式。
- 客户端：大厅新增快速匹配/取消入口；`session.ts` 收到 `2_103` 后自动发 `2_1` 进房。
- 测试：`RoomExtensionsCodecTest` 7 条；`DdzMatchUnitTest` 增 fanout / 本组过滤 / 重启不丢队列；`DdzRoomUnitTest`
  增建房幂等与参数校验；`CrossMatchRoomFlowTest` 四区服模拟链路；`MatchFlowServiceTest` 7 条（含离线、失败、`2_104`、入站上下文）。

### A4 房间入口与生产链路（已完成代码与进程内链路验收）

- `RoomEnterRequest` 增 `leaseEpoch`（编解码请求版本 2，旧版本明确拒绝）；`DdzRoomUnit.enter` 代次不一致回 `NOT_OWNER`。
- 新增 `room.command`（`RoomCommandRequest/Reply/Codec`）：转发 `2_2/2_3/2_4/3_*`；`mainserver` 的 `RoomCommandListeners`
  与 `DoudizhuListeners` 在本地无房时自动走它，`room.enter` 从网关路由取 `leaseEpoch` 并在 `NOT_OWNER` 时提示稍后重试。
  > **2026-12-28 复核修正**：本段是 A4 当时的过渡接线历史记录。语义化 RPC 已在 `archive/plans/done/room-refactor-plan-2026-12-27.md` P4 落地
  > （`room.command` / `RoomCommandRequest` 已删，`RoomCalls` 提供 `room.leave / room.ready / room.nextRound / room.gameCommand`），
  > 原始 `cmd` 不再透传给跨服；「客户端直连跨服」的路径 B 若启用需另设计网关协议，不复用 `room.command`。
- 修复通道 C 寻址：`GameServerGateway.notify(zoneId, userId, event, payload)` 把 `crossserver.userId` 放进上下文，
  `CrossRoomLinks` 与匹配 fanout 都带 userId（此前只传 zone，对端 `userIdOf` 得 0 会丢弃所有 `2_100`/`2_101` 推送）。
- `DdzRoomUnit` 注入 `RoomMetrics`：生产用 `CrossRoomMetrics`（结构化日志 `crossserver.room.created` 等），
  构造可注入记录型实现；`CrossRoomLinks` 离线仍直接丢推送（不补离线邮件，重连由进房重放全量状态恢复）——按此结论保留现状。
- 测试：`CrossMatchRoomFlowTest` 增三端 `2_3` 准备开局（`RoomPhase.PLAYING` + 指标）、旧代次命令拒绝、切主新实例接管与新代次校验。

### 未完成 / 待联调

- 真多进程（三台游戏服 + 跨服 + 控制面 + Redis）的端到端验收：本轮测试是进程内模拟 + 真协议编解码 + 真网关语义；
  未起真实 mainserver 进程与真 Redis 验证 `matchQueue.redis.*` 建池后的全链路。
- 客户端只有类型检查与现有 vitest（88 条）通过；真实三标签页联调仍属 R3 遗留。
- A5 票据接线、A6 加固（Lua 队列 / 匹配指标 / GM / 压测）保持未做。

## 11. A5 / A6 施工计划草案（2026-12-27 拟；A5-L 与 A6-1/2/4 已按方案实施，见 §12；A6-3 未做）

> 依据：§8 审计 + §10 已落地部分。原则：每条可单独验收，不把未定决策（路径 B 网关、GM 管理面）夹带进来。

### 11.1 A5 票据接线（P4）

**现状约束**

- `RoomTicket` / `RoomTicketStore` / `TicketRejectReason` 在 `crossserver/ticket`，签发方却是 `mainserver`；
  `mainserver` 不依赖 `crossserver`（红线），要签发须先共享化（或改由跨服代签）。
- 票据**无签名**（类注释已声明只经回源通道）；`2_103` 无票据字段；路径 B 网关不在本规划内（已并入网关 / 灰度改造）。
- 路径 A（`2_1` → 带 `leaseEpoch` 的 `room.enter`）已是生产入口且重连复用，**不能**让路径 A 每次进房消费一次性票。
- `ddz-room` 目前完全不依赖 Redis。

**推荐范围：A5-L（票据闭环，不下发客户端，`linkMode` 仍 `A`）**

1. **共享化**：ticket 三件迁到共享模块（推荐 `misc.ticket`，`misc` 增加 `protobuf-support` 依赖与 JPMS `requires`；
   `RoomTicketKeys` 已在 `misc.key`），测试随迁。备选：留在跨服、由 `ddz-room` 新增 `room.ticket.issue` 代签——
   多一次 RPC 且票据签发受房间可用性牵连，不推荐。
2. **配置**：`CrossServerHostConfig` 新增 `ticket.redis.host/port/db`（缺省回落 `matchQueue.redis.*`）；
   两者皆无时 `ddz-room` 仍可启动，带票请求明确回 `TICKET_UNAVAILABLE`；`DdzRoomModule` 建**模块级共享** `RoomTicketStore`
   注入各单元（不按单元建池）。`mainserver` 走 `RedisManager` 新增票据节点名；未配置则只跑路径 A。
3. **签发（游戏服）**：`MatchFlowService.onMatchFound` 建房成功后为在线成员
   `issue(userId, roomId, leaseEpoch, ttlSeconds, "")`，nonce 记进 `Binding.ticketNonce`（**暂不下发** `2_103`）；
   TTL 默认 120s 可配。出票失败只记日志，不阻塞 `2_103` 与路径 A。
4. **消费（跨服）**：新增操作 `room.enterByTicket`（请求 `requestId/nonce/zoneId`，应答沿用 `RoomEnterReply` 语义）：
   `consume(nonce)`（GETDEL）→ `matches(ticket, userId, roomId, leaseEpoch)` → 比对 `ownerEpoch` → 进房占座；
   拒绝码 `TICKET_REPLAYED` / `TICKET_EXPIRED` / `TICKET_INVALID` / `TICKET_UNAVAILABLE` / `NOT_OWNER` / `ROOM_NOT_FOUND`。
   票一经消费即作废（含旧代次票，需重签），这是单次票应有语义。
5. **验收**：`RoomTicketStore` 原 10 条 + `DdzRoomUnit` 票据用例（命中 / 重放 / 过期 / 错人错房 / 无 store / 旧代次 / Redis 异常）、
   `MatchFlowServiceTest` 出票与失败兜底、`CrossMatchRoomFlowTest` 三人匹配 → 出票 → 凭票进房 → 重放拒绝；路径 A 原用例全绿。
6. **不在 A5 内**：`linkMode=B`、客户端带票、跨服外网网关与鉴权；票据给不可信客户端前必须先补 MAC 签名（`RoomTicketStore` 注释已写明）。
   若要求现在做路径 B，实际是在做网关规划，规模与 A5 不是一个量级。

估量：约 1 天；改动集中在 ticket 搬迁、`MatchFlowService`、`DdzRoomUnit`/`DdzRoomModule`、配置与用例。

### 11.2 A6 加固（P5）

拆成四个可独立排期的工作包。

#### A6-1 匹配队列 Lua 原子化（多 matcher 前置）

- **问题**：`RedisMatchQueueStore` 入队 / 取消 / 移除都是「ZRANGE 扫描 + ZREM/ZADD」两步；`DdzMatchUnit.join` 是
  enqueue → snapshot → pickTable → removeAll，两个 matcher 会选中同一桌并各自 fanout / 重复建房。
- **做法**：`RedisNode` 增加**语义化原子原语**（不暴露裸 `eval`；default 抛 `UnsupportedOperationException`，
  `JedisRedisNode` 用 Lua 实现）：`zremIfAllPresent(key, members...)`（全部存在才一起删）、
  `zaddReplacingPrefix(key, prefix, score, member)`（入队去重）。`MatchQueueStore` 增
  `boolean claim(roomType, bucket, List<StoredMatchIntent> table)`；`DdzMatchUnit.join` 改为最多重试 3 次
  `snapshot → pickTable → claim`，失败重取快照（自己已被带走就重新入队），成功才 fanout。
- **顺带修隐患**：队列键现在是全局 `match:<roomType>:<bucket>`，候选在快照（limit=64）之后才按组过滤，
  多组部署时别组排队者可能把本组候选挤出窗口。建议键按组隔离（`groupIndex` 入键，空桶短 TTL 清理）或在 Lua 内按组过滤。
- **验收**：双 `DdzMatchUnit` 共享同一原子 store 的确定性交错用例（只允许一次 fanout、一桌 3 人、队列清空）；
  `RedisMatchQueueStoreTest` 补原子语义；真 Redis 用例可选（见 A6-4 环境）。
- 估量：约 1 天。

#### A6-2 指标（匹配等待 / 成功率 / 房间数 / 切主 / 结算重投）

- **现状**：跨服只有 `CrossRoomMetrics` 结构化日志，无 Micrometer 与 HTTP 出口；`DdzMatchUnit` 无指标；
  mainserver 有 `MicrometerRoomMetrics` + `/metrics`。
- **做法（推荐）**：跨服引入 `micrometer-core`（+ Prometheus registry），沿用 mainserver `MetricsHttpServer` 思路开只读
  `GET /metrics`（配置 `metrics.port`，0=关，缺省关）；`CrossRoomMetrics` 升级为「日志 + Micrometer」双出口并做成模块级共享
  （房数 Gauge 才能跨单元汇总）。开关关闭时零开销、零新端口。
- **指标清单**：`crossserver.match.join.total{result}`、`match.cancel.total`、`match.wait.duration`（Timer，入队→成桌）、
  `match.table.total`、`match.claim.conflict`、`match.fanout.failed`；`crossserver.room.active` / `room.created` /
  `room.dismissed{reason}` / `game.started` / `game.settled` / `game.duration` / `cmd.rejected{code}`；
  `crossserver.lease.fenced`（切主）、`crossserver.unit.loaded`；`crossserver.settlement.forward{result}`（含失败 / 重投）。
- **验收**：`SimpleMeterRegistry` 单测（命名、标签基数有界、热路径不拼串）；开关关闭不影响原行为。
- 估量：约 1 天。

#### A6-3 GM 工作台（只读查询 + 强制解散 + 审计）——最重、需先定管理面

- **现状**：GM 是独立 Spring Boot（`/api/gm/**`，`gm-web` 前端，已有 `AuditStore` 与 `GmWarZone*` 样板）；
  跨服节点**没有**面向 GM 的管理入口。
- **建议拆两步**：
  - **A6-3a 只读**：GM 接 Redis 只读查询匹配队列（需配 `gm.crossserver.redis.*` 与 SCAN/ZRANGE 能力）；
    房间 / 分片占用先用既有控制面 placement 看板，不新增节点接口。
  - **A6-3b 强制解散**：跨服新增受控管理面（独立内网端口 + 白名单 / 令牌）→ 路由到组 actor →
    `DdzRoomUnit.forceDismiss(roomId, operator, reason)`；GM 加 `POST /api/gm/cross-server/rooms/{roomId}/dismiss`
    （`ROLE_OPERATOR`），写操作落 `AuditStore`，节点侧记结构化日志。
    **需产品定**：对局中房间是拒绝解散、按流局处理还是按当前结果结算；客户端应收到 `2_102 RoomDismissedNotify`。
- 估量：只读 0.5–1 天；强制解散 2–3 天（管理面 + 安全配置 + GM + gm-web + 审计）。

#### A6-4 压测 + 混沌

- **压测（1000 并发匹配）**：复用 `ChildProcess` 起真实跨服宿主 + 真 Redis + 模拟三区服客户端（走真 RPC）；
  1000 人并发 `match.join`，斗地主 3 人一桌 → 333 桌 + 1 人排队；断言无重桌、无丢人（成桌 999 + 排队 1）、
  每人 `match.found` 恰好一次、桌内同组；采集等待 p50/p95/p99 与吞吐；追加双 matcher 场景验证 A6-1（无重复桌）。
- **混沌（杀节点 → 租约过期接管）**：复用真库多进程夹具（`CrossServerDbTestSupport` + 缩短 `leaseTtlMs/renewIntervalMs/fenceLeadMs`）：
  3 人成桌进房 → `destroyForcibly` 杀主节点 → 等租约过期 → 控制面重新分配 → 新主 `ownerEpoch+1` 接管；
  断言旧实例调用回 `NOT_OWNER`、房间按「内存态不跨重启」失效并明确回 `ROOM_NOT_FOUND`、结算幂等键不重复落账；
  匹配侧杀节点后队列仍在 Redis、新主可继续成桌。断房后的玩家处置（重开 / 补偿）如涉产品规则，在报告中单列待定项。
- **环境前提**：仓里目前只有真库用例门控（`-Dwarzone.db.properties`），没有 Redis 夹具；需新增 Redis 可用性门控 / 夹具
  （缺 Redis 整类 skip，不假绿）。
- **产出**：两份报告（建议 `archive/reports/`）+ 可重复执行的用例 / 脚本。
- 估量：约 1.5–2 天（含环境）。

#### 排序建议

1. A6-1（小、消并发正确性隐患）→ A6-2（指标，给压测与混沌提供观测量）→ A6-4（出验收报告）；
2. A6-3 单列：先只读，再定强制解散语义后做写操作；
3. A5 可与第 1 步并行；若决定等网关改造一起做，则 A5 暂缓，届时补票据签名 / 网关鉴权。

### 11.3 待确认（定了再开工）

1. A5 做到哪：A5-L（推荐：票据闭环不下发客户端，`linkMode` 仍 `A`）／等网关改造一起做（含签名与网关）／暂不做？
2. A5 共享化是否同意把 ticket 三件从 `crossserver` 迁到 `misc`（需给 `misc` 加 `protobuf-support` 依赖）？
3. A6 范围：四项全做，还是先 1+2+4、GM 另排？跨服引入 `micrometer-core` 与可选 `/metrics` 端口是否可接受？
4. `RedisNode` 加语义化原子原语（Lua 实现）、匹配队列键按组隔离：是否本轮一起做？
5. GM 强制解散语义（对局中房间处理）与管理面形态（新内网端口 / 白名单 / 令牌）。
6. 压测 / 混沌运行环境：本机或测试环境的 Redis 与真库是否可用？报告放 `archive/reports/` 是否合适？

## 12. 2026-12-27 实施记录：A5-L + A6-1 / A6-2 / A6-4

> 用户裁决：A5 先做 A5-L（票据闭环，不下发客户端）；A6 先做 1+2+4（Lua 原子队列 / 指标 / 压测与混沌），A6-3 GM 不做。
> 本轮还处理了既有 `FourProcessEndToEndTest` 失败暴露的交接竞态（见 12.4）。

### 12.1 A5-L 票据闭环（已完成）

- **共享化落点改为 `server-rpc`**（`com.zyd.game.rpc.ticket`，`RoomTicket` / `RoomTicketStore` / `TicketRejectReason` 随迁，
  测试 `RoomTicketStoreTest` / `RoomTicketContractTest` 一并迁入；`server-rpc/pom.xml` 增加 `protobuf-support` 依赖）。
  未按草案放 `misc`：`MiscClasspathIsolationTest` 禁止 `misc` 运行期出现 `com.google.protobuf.Message`；
  `server-rpc` 本就是跨进程线格式共享层，mainserver 与 crossserver 两侧都能依赖。
- **配置**：`CrossServerHostConfig` 新增 `ticket.redis.host/port/db`（未配时回落 `matchQueue.redis.*`；显式只配一半报错）；
  `server-rpc` 新增 `RoomTicketRedis`（`openIfConfigured()`，缺 host/port 返回 null，不阻碍 `ddz-room` 仅跑路径 A）。
  `CrossServerBootstrap` 在模块装载前导出这三个系统属性；`crossserver.properties` 模板补注释项。
- **模块级共享**：`DdzRoomModule` 持有一份 `RoomTicketStore`，`createUnit` 注入各 `DdzRoomUnit`。
- **签发（游戏服）**：`MatchFlowService.onMatchFound` 建房成功后为在线成员 `issue(userId, roomId, leaseEpoch, ttl=120s, "")`，
  nonce 存进 `Binding.ticketNonce`；**不下发** `2_103`（客户端无感，`linkMode` 仍 `A`）；出票失败只记
  `match.ticket.issue_failed`，不阻塞绑定与 `2_103`。`RoomExtension` 装配 `RoomTicketRedis.openIfConfigured()`。
- **消费（跨服）**：新增 RPC `room.enterByTicket`（`RoomTicketEnterRequest(requestId, nonce, zoneId)` /
  `RoomTicketEnterReply(joined, seat, resultCode, roomId, leaseEpoch)` / `RoomTicketEnterCodec`；`RoomCalls` 注册方法名与操作码；
  `RoomContract` 增接口）。`DdzRoomUnit.enterByTicket`：fenced → `NOT_OWNER`；参数非法 → `INVALID_ARGUMENT`；
  无 store → `TICKET_UNAVAILABLE`；`consume` 拒绝映射 `REPLAYED/EXPIRED/BAD_TICKET/UNAVAILABLE` →
  `TICKET_REPLAYED/TICKET_EXPIRED/TICKET_INVALID/TICKET_UNAVAILABLE`；票内 `leaseEpoch` 与当前代次不符 →
  `NOT_OWNER`（票已烧，路径 A 仍可进房）；房间不存在 → `ROOM_NOT_FOUND`；成功占座并返回房号/代次；
  票据结果记 `crossserver.ticket.consumed{result}` 指标（或日志）。
- **用例**：`DdzRoomTicketTest` 11 条（命中 / 重放 / 过期 / 空与未知 nonce / 无 store / Redis 异常 / 旧代次 / 房不存在 /
  fenced 不烧票 / 指标 / `openIfConfigured` 未配返回 null）；`MatchFlowServiceTest` 增在线出票、出票失败兜底、离线不出票；
  `CrossMatchRoomFlowTest` 增「匹配 → 出票 → 三人凭票进房 → 重放拒绝」。`RoomExtensionsCodecTest` 增票据请求/应答往返。

### 12.2 A6-1 匹配队列 Lua 原子化 + 按组隔离（已完成）

- `RedisNode` 新增语义化原子原语（default 抛 `UnsupportedOperationException`）：`zremIfAllPresent(key, members...)`、
  `zremByPrefix(key, prefix)`、`zaddReplacingPrefix(key, prefix, score, member, ttlSeconds)`；`JedisRedisNode` 用 Lua 实现
  （全部存在才整桌删；按前缀删并返回删除数；前缀去重替换并刷新 TTL）。
- `MatchQueueStore` 改为按 `scope`：`enqueue(scope, intent)` / `cancel(scope, roomType, bucket, userId)` /
  `snapshot(scope, roomType, bucket, limit)` / `claim(scope, roomType, bucket, table)`；
  `RedisMatchQueueStore` 键为 `match:<scope>:<roomType>:<bucket>`（scope 空则保持旧键 `match:<roomType>:<bucket>`，含冒号报错），
  入队 `zaddReplacingPrefix(userId + "|", ..., 3600s TTL)`，取消 `zremByPrefix`，领取 `zremIfAllPresent`。
- `DdzMatchUnit` 改为最多 3 轮 `snapshot → inSameGroup → pickTable → claim`；领取失败记 `matchClaimConflict` 并重取快照；
  重试用尽且队列中已无自己（`position=0`）视为整桌已被对手带走，直接回已入桌且不重新入队；成功才 fanout 与计数。
  新增构造可注入 scope（`"g" + groupIndex`）、指标与时钟；`DdzMatchModule` 按组传 scope。
- **用例**：`RedisMatchQueueStoreTest` 重写 FakeZNode 覆盖原子语义、前缀去重不误伤、TLL 刷新、按组隔离、评分桶隔离；
  `DdzMatchUnitTest` 增组隔离、领取冲突重试不重复 fanout、胜者已带走请求方回已入桌不重排、指标计数。

### 12.3 A6-2 跨服指标（已完成）

- 新增 `CrossServerMetrics`（替代 `CrossRoomMetrics`，实现 `RoomMetrics`）：结构化日志 + Micrometer 双出口；
  事件名 `crossserver.room.created/dismissed`、`crossserver.game.started/settled`、`crossserver.cmd.rejected`、
  `crossserver.ticket.consumed`、`crossserver.match.table`、`crossserver.match.join{result}`、`crossserver.match.cancel{result}`、
  `crossserver.match.claim_conflict`、`crossserver.match.fanout_failed`、`crossserver.match.wait{duration}`、
  `crossserver.lease.fenced`、`crossserver.unit.loaded`、`crossserver.settlement.forward{result}`、
  `crossserver.room.active`（Gauge）。注意 Prometheus 导出会去掉 `created` 后缀（`crossserver.room.created` → `crossserver_room_total`），
  已在类 javadoc 与测试中写明。
- 新增 `CrossMetricsRuntime`（模块无参构造读取当前指标）与 `CrossMetricsHttpServer`（仅 `GET /metrics`，200/404/405/500）。
  `metrics.port`（默认 0=关）+ `metrics.bindAddress`（默认 127.0.0.1）；`registry==null` 时只写日志、不建 Micrometer 仪表，观测异常一律吞掉。
- `DdzRoomUnit` 注入指标并在 `onFenced` / 票据消费处记数；`SettlementForwardingPort` 记结算转发 done/failed/skipped；
  `CrossServerBootstrap` 在配置端口时建 `PrometheusMeterRegistry`、启动 HTTP 服务并 `install` 运行时指标，关闭时清理。
- **用例**：`CrossServerMetricsTest` 4 条（日志事件、RoomMetrics→Micrometer+Gauge、匹配/票据/租约/结算指标、
  registry 抛异常被吞）；`CrossMetricsHttpServerTest`（`/metrics` 内容与 404/405）。

### 12.4 A6-4 压测 + 混沌（已完成；附修复）

- **压测用例** `CrossMatchLoadTest`（真 Redis 门控 `-Dtest.redis.host/-Dtest.redis.port`，缺则跳过）：
  - 1000 人 / 48 客户端线程 / 单串行 matcher：999 人成 333 桌 + 1 人排队；`joinHandler p50≈163ms p95≈220ms p99≈266ms`，
    `matchWait p50≈1.25s p95≈2.33s p99≈2.41s max≈2.43s`；指标与结果一致。
  - 999 人 / 双串行 matcher 共享同组队列：全部成桌 333 桌、无重复、队列清空，`claimConflicts≈228`（随机波动）。
  - 报告：`archive/reports/cross-match-load-2026-12-27.md`（含口径、局限）。
- **混沌用例** `CrossServerNodeChaosTest`（真库 `-Dwarzone.db.properties` + 真 Redis，缺则跳过；控制面独立进程 + 2 跨服宿主进程）：
  - 房间主节点强杀：老房内存态不迁移（备机回 `ROOM_NOT_FOUND`）、旧代次回 `NOT_OWNER`、新代次建房并三人入座；
  - 匹配主节点强杀：队列在 Redis 存活（2 人），备机接管后第三人 `join` 立即成桌（`position=0`）且队列清空。
  - 报告：`archive/reports/cross-node-chaos-2026-12-27.md`。
- **混沌测试暴露并修复的实质问题**（影响 A4 生产链路）：
  1. `DdzRoomUnit` 的 executor/timers 在分片 actor 线程里再向同一 actor `dispatcher.call` 导致自锁（`DEADLINE_EXCEEDED`）
     → 用 `ThreadLocal<Boolean>` 标记「当前在分片 actor 上」，此上下文内联执行；
  2. 真实宿主启动未加载协议描述符 / 映射池，房间协议运行时不可用 → `CrossServerBootstrap` 新增
     `crossserver.protoDir`（默认 `proto`，装配包已带 `proto/**`），启动期加载；仅当生效 purpose 含 `ddz-room`
     且目录不存在时启动失败；
  3. 既有 `FourProcessEndToEndTest.gameServerGatewayShouldFollowPlacementAcrossSwitchover` 失败根因：新主发现新组只能靠
     `assignmentsOf` 的 30s 轮询，而控制面看门狗按「租约 TTL 15s + 宽限 10s = 25s」就会把没人续的组切回旧主；
     `CrossShardCoordinator` 的刷新间隔改为 `min(30s, 租约 TTL / 2)`（并补单测
     `newlyAssignedShardShouldBeDiscoveredBeforeWatchdogCanFailItBack`）；修复后四进程用例 19s 通过。

### 12.5 未完成 / 已知限制

- A6-3b 强制解散（独立管理面 + 路由到房间 actor + GM 接口 + 审计）未做；强制解散语义（对局中拒绝 / 流局 / 按当前结果结算）仍需产品先定。
  A6-3a 只读查询已于 2026-12-27 落地（见 §12.6）。
- 路径 B 网关 / `linkMode=B` / 客户端带票 / 票据 MAC 签名未做；票据目前只经回源通道，不下发客户端。
- 压测未覆盖跨服 gRPC 网络往返、多机带宽、长时间浸泡；混沌只覆盖单机多进程强杀（无网络分区、无进程假死、无 Redis 主从切换）。
- 仍未进行「三台真游戏服进程 + 真库/Redis/控制面」的整链路联调（A3/A4 的验收仍为进程内三/四区服模拟 + 真协议编解码；
  混沌与四进程用例覆盖的是跨服宿主/控制面多进程与强杀接管）。

### 12.6 A6-3a GM 只读查询（已完成，2026-12-27）

- **范围**：仅做只读查询（用户指令「A6-3 也一起做，先做只读查询」）；A6-3b 强制解散（管理面 / 产品语义 / 审计）未做。
- **Redis 能力**：`RedisNode` 新增只读原语 `scanKeys(pattern, limit)`（`SCAN` 游标迭代并去重，非 `KEYS`）与 `zcard(key)`，
  `JedisRedisNode` 用 Jedis 8 `scan(cursor, ScanParams)` / `zcard` 实现；`misc` 的 `RedisMatchQueueStore.decode(member)` 改公开，
  GM 复用同一成员编码解析（不复制第二份格式）。
- **GM 后端**（`com.zyd.game.gm.crossserver`）：
  - 配置 `gm.crossserver.enabled`（默认 false，关着时接口 404）、`redis.host/port/db`（启用时缺 host / 端口越界 / db 为负启动期失败）、
    `max-queues`（默认 200，上限 1000）、`max-entries`（默认 100，上限 500）；`application.yml` 补环境变量占位，`README` 补配置表。
  - `GET /api/gm/crossserver/match/queues`：`SCAN match:*` 列出队列摘要（键、scope、roomType、ratingBucket、等待人数、
    队首入队时间 / 等待时长）；扫满 `max-queues` 时 `truncated=true`；扫描后已清空的队列不展示；键解析失败的仍列出但字段为 null。
  - `GET /api/gm/crossserver/match/queues/entries?key=&limit=`：按入队顺序返回成员明细（position、userId、zoneId、rating、
    ratingBucket、enqueuedAtMs、waitMs、roomType）；非 `match:` 键 / 形状非法 / limit<=0 → 400；队列不存在或为空 → 404；
    Redis 失败 → 503（不伪装成空队列）；脏成员跳过并计 `skippedMalformed`；`truncated = waiting > fetched`。
  - 只读约束：仅 `SCAN` / `ZCARD` / `ZRANGE`，无任何写队列方法；权限沿用 `GET /api/** → GM_VIEWER`。
- **gm-web**：新增「跨服队列」页（队列列表 + 成员明细弹窗、只读提示、截断/脏数据/未启用提示、404 显示未启用）；
  `api.js` 增 `crossServerQueues` / `crossServerQueueEntries`；中英文文案；`npm run build` 重建 `dist/`。
- **用例**：`gm` 新增 15 条（`GmCrossServerServiceTest` 9：键解析 / 截断 / 空队列 / 脏数据 / limit 钳制 / 参数校验 / 配置默认值；
  `GmCrossServerControllerTest` 4：400/404/503/配置缺失 fail-fast；`RedisCrossServerQueueReaderTest` 2：SCAN/ZCARD/ZRANGE 参数与空值容错）；
  `data-support` `JedisRedisNodeTest` 增真 Redis `scanKeys`/`zcard` 用例 1 条（`-Dplatform.redis.endpoint` 门控，跳过默认不假绿）。
- **未覆盖 / 后续**：未在真实 GM 进程 + 浏览器页面做端到端点击验证（接口/服务/前端守卫与构建均通过）；
  群组/房型筛选与自动刷新未做（页面提供手动刷新）；强制解散与踢队列属 A6-3b。

### 12.7 房间单元测试改用真实 Actor 运行时（2026-12-27）

- 跨服房间单测不再用同步执行器：`DdzRoomUnitTest` / `CrossMatchRoomFlowTest` / `CrossRoomThreeZoneTest` / `DdzRoomTicketTest`
  全部改为 `TestActorExecutors.actorBacked()`（真实 `CrossActorDispatcher` 的组级 Actor 投递）；`DdzRoomUnitTest` 的 `SyncExecutor` 删除。
- 新增 `DdzRoomUnitActorRuntimeTest` 2 条：① 生产装配下在分片 Actor 线程内执行 `handle`（建房/进房）不因 `RoomManager`
  再投同一 Actor 而自锁；② 8 个外部线程并发经 `dispatcher.call(shardActor, () -> unit.handle(ENTER))`（模拟宿主投递）
  进同一房间，Actor 串行保证只剩 2 个座位（1/2）且不重复，其余回 `ROOM_FULL`。
- `misc` 的房间核心单测仍保留同步执行器（`misc` 不依赖 Actor 运行时，仅验证状态机与接线）。
- 全量 `crossserver` 167 条通过（0 失败 / 0 skip，含真库+真 Redis 压测与混沌）。

### 12.8 文档复核与已知技术债（2026-12-27 复核）

> **完整改造方案已单独成文**：`archive/plans/done/room-refactor-plan-2026-12-27.md`（通用房间去斗地主化 / `RoomType` 驱动 /
> 语义化 RPC / `RoomExecutor` future 化 / 匹配拆模块 / 斗地主插件归位 / FQN 与常量清理，明确不做兼容垫片）。
> 本段保留简短口径记录，实施细节以该方案为准。

> 本段是「先修正文档、代码重构后做」的口径记录：以下条目只改文档，未改对应实现（常量抽取与 Actor 测试改造除外）。

1. ~~**`room.command` 原始 cmd 透传（待重构）**~~ **✅ 已由 `archive/plans/done/room-refactor-plan-2026-12-27.md` P4 完成（2026-12-27）**
   - 历史现状：`mainserver` 的 `RoomCommandListeners` / `DoudizhuListeners` 收到 `2_2/2_3/2_4/3_*` 后，在本地无房时
     把客户端 `cmd` 字符串原样放进 `RoomCommandRequest` 转发；跨服 `DdzRoomUnit.command` 再按 `"2_2"/"2_3"/"2_4"`
     字符串 `switch` 分派。
   - 问题：mainserver 已经完成路由与命令解析，跨服不应再识别客户端协议命令字；两侧协议演进耦合，
     结果码还要在 mainserver 二次翻译。原样透传只有在「客户端直连跨服以降低延迟」的路径 B 才成立
     （届时跨服需自己承担鉴权/会话/命令解析）；当前路径 A 不成立。
   - 现行口径：`RoomContract` = `create / enter / enterByTicket / leave / ready / nextRound / gameCommand`；
     `METHOD_COMMAND` 与 `RoomCommandRequest/Reply/Codec` 已删除，不做兼容垫片；
     `leave/ready/nextRound` 的 `leaseEpoch` 代次校验与通用 `RoomUnit` 拆分为 P4 剩余项，见房间改造方案 §2.1.3、§6.1。
2. **公共常量抽取（已完成，2026-12-27）**
   - 新增 `server-rpc` `com.zyd.game.rpc.match.CrossResultCodes`（`OK/NOT_OWNER/ROOM_NOT_FOUND/INVALID_ARGUMENT/
     NOT_IN_ROOM/ILLEGAL_PHASE/COMMAND_FAILED/ROOM_BUSY/MATCH_STORE_UNAVAILABLE/TICKET_*`）。
   - 复用 `misc` `RoomCommands`（`LEAVE/READY/NEXT_ROUND` 等）：`DdzRoomUnit`、`RoomCommandListeners`、`RoomPushLinks`
     （`CMD_*` 改为引用 `RoomCommands.*`）不再散写字面量；`DdzMatchUnit`、`DoudizhuListeners` 的结果码改用 `CrossResultCodes`。
   - 新增 `games/doudizhu-room` `DoudizhuCommands`（`BID/PLAY/PASS/HINT` = `3_0..3_3`），`DoudizhuHandler` 与
     `DoudizhuListeners` 注解引用它。
   - 本次只旁路替换字符串为常量（值不变）；`room.command` 的字符串 `switch` 随第 1 条重构一并消失。
3. **`RoomExecutor` 与 `DdzRoomUnit` 装配（待重构，未做代码改动）**
   - 现状：`RoomExecutor` 本身只有 `submit(roomId, Runnable)`；阅读负担来自 `DdzRoomUnit` 5 个构造器、
     `executorOf`/`onShardActor`/`timers` 与业务逻辑混在一起，`RoomHost` 再提供本地静态装配。
   - 建议：拆出 `DirectRoomExecutor` / `RoomActorExecutor` / `ShardActorExecutor`、`CrossRoomTimers`，
     `DdzRoomUnit` 收敛为「1 个生产构造器 + 1 个包内测试工厂」，再按协议/业务/租约分层。
   - 异步语义：`ActorTypeEntry` 已有 `invoke -> CompletableFuture`；可把 `RoomExecutor` 升级为返回 `CompletableFuture`
     以统一异常传播（当前 `join/leave/ready` 的任务异常不会完成 future），但需保留无结果操作的 fire-and-forget `submit`。
4. **`misc` 是否依赖 Actor（决策：生产不依赖）**
   - `misc` 被 10 个模块依赖且 `module-info` 明确「不认识 engine/actor」；加生产依赖会把 actor 栈带给 GM/登录/支付/
     控制面等，破坏 `MiscClasspathIsolationTest` 守护的边界。
   - 低价值：房间状态机用同步执行器已覆盖；真实 Actor 串行/自锁已在 `crossserver`（`DdzRoomUnitActorRuntimeTest`）
     与 `mainserver`（`RoomActorRuntime` 相关）层验证。只有当 `misc` 自己直接使用 Actor API 时，才考虑 `test` scope
     依赖（并隔离配置资源）。
5. **`doudizhu` / `doudizhu-room` 是否合并（评估：当前无必要拆两个）**
   - 全仓仅 `doudizhu-room` 引用 `com.zyd.game.doudizhu.*`；`mainserver` 声明了 `doudizhu` 直接依赖但源码未使用；
     `crossserver` 只依赖 `doudizhu-room`。在没有独立纯规则消费方（模拟器/回放/工具）前，两个 Maven 模块只增加维护面；
     可合并回一个模块（规则层保持独立包、不引 protobuf/房间 SPI 的约束仍可在模块内用依赖边界守住）。
   - 若后续要做「纯规则 SDK / 服务端模拟器」再拆出独立 artifact；届时删除 mainserver 未使用的直接依赖。
6. **房间运行时文档已同步修正**：`room-framework-design-2026-12-17.md` §4.1 改为实际 `RoomActorRuntime`
   （`ActorKey.of("room","main", roomId.hashCode())`、`ALWAYS_ALIVE`、同房串行/异房并行；匹配裁决在 `crossserver`
   的 `ddz-match` 组级 Actor + Redis 队列），§12 目录改为当前实际位置（`misc/room/core`、`misc/room/runtime`、
   `mainserver/.../room/runtime`、`games/doudizhu-room`、`crossserver/.../match`）。
