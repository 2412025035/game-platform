# 跨服匹配规划：2026-12-26 代码审计、施工拆分与 A5/A6 计划草案（已归档）

> **归档说明（2026-12-29）**：从 `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` 迁出的历史快照 §8–§11（保留原章节号）；只读历史，不作现行口径。现行状态见原计划文档头部、§6 验收总表、§12 实施记录（含 §12.5 已知限制）与 `archive/plans/done/room-refactor-plan-2026-12-27.md`。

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

### 未完成 / 待联调（历史状态；真多进程验收已于 2026-12-29 通过，见文件头与 §12.5）

- ~~真多进程（三台游戏服 + 跨服 + 控制面 + Redis）的端到端验收：本轮测试是进程内模拟 + 真协议编解码 + 真网关语义；
  未起真实 mainserver 进程与真 Redis 验证 `matchQueue.redis.*` 建池后的全链路。~~ ✅ 2026-12-29 已通过 `ThreeGameServerMatchE2ETest` 验收。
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
