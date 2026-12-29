# 跨服匹配计划：文档头历史状态块（2026-12-26 ～ 2026-12-29）

> **归档说明（2026-12-29）**：从 `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` 头部迁出的历史状态与施工记录；只读历史，不作现行口径。现行状态以原计划文档头部（2026-12-29 现状块）与 `docs/plans/plan-active.md` 为准。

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
> **仍未做**：A6-3b 强制解散（管理面 + 产品语义待定）；路径 B 网关与票据签名/下发客户端。
> **已验收（2026-12-29）**：「三台真游戏服进程 + 真库/Redis/控制面」的多进程 P1/P2 联调由 `ThreeGameServerMatchE2ETest` 真库/Redis 实跑通过
> （1 运行 / 0 失败 / 0 错误 / 0 跳过；证据 `archive/reports/llm-context-cleanup-2026-12-29.md` §2.2）。
>
> **2026-12-28 房间改造收口（先看这里）**：`archive/plans/done/room-refactor-plan-2026-12-27.md` P1–P6 已全部完成并验收：
> `room.command` 已删除，语义化 RPC（`room.leave/ready/nextRound/gameCommand`，请求带 `leaseEpoch`）已接线；
> 跨服已通用化为 `crossserver.room.RoomModule/RoomUnit` 与 `crossserver.match.MatchModule/MatchUnit`（purpose `room`/`match`），
> 插件 SPI 由 `GamePlugins` 在游戏服与跨服组合根装配，`games/doudizhu` 已并入 `games/doudizhu-room` 并删除。
> 正文 §8/§10/§12.8 中出现的旧类名/旧 purpose/旧协议为 2026-12-26–27 历史审计快照，现行口径以上述 done 文档与源码为准；
> 上述多进程验收已于 2026-12-29 通过（见本文件头部与 §6）。
> **A6-3a 只读查询（2026-12-27）**：GM 新增 `GET /api/gm/crossserver/match/queues` 与 `.../queues/entries`（默认关闭，
> 只发 `SCAN`/`ZCARD`/`ZRANGE`；配置 `gm.crossserver.*`；gm-web 增「跨服队列」页，详见 §12.6）。
> **已知技术债（2026-12-27 复核；§12.8 第 1 条已随房间改造 P4 代码落地，其余仍待重构，正文为历史审计快照）**：`room.command` 原始 `cmd` 透传已替换为语义化 RPC（`room.leave/ready/nextRound/gameCommand`），
> `RoomContract` / `RoomCalls` / `DdzRoomUnit` / `RoomCommandListeners` / `DoudizhuListeners` 按现行契约接线；
> 剩余 `DdzRoomUnit` 通用化、插件 SPI 接线、`games/doudizhu` 合并与 P6 清理由该方案 P4–P6 收尾。
>
> **2026-12-29 三服真多进程验收（已通过，先看这里）**：
> 1. **跨服推送断点已修**：`GamePlugin` 增 `pushCommands()`（`DoudizhuPlugin` 声明 `3_3/3_100/3_101/3_102/3_200`），
>    `PeerRoomPushOperation` 按插件登记 `room.game:<cmd>` 入站，`Room.join` 重连时一律重放 `2_100`。
> 2. **验收脚手架与用例**：`GameServerMatchFlowProbe`（游戏服子进程走生产网关/编解码）、`ThreeGameServerMatchE2ETest`
>    （三游戏服 + room 主备 + match 主 + 真 `WarZonePublishProcess` + 真库/Redis）与 `ChildProcess` 命令通道落地；
>    覆盖 P1 取消幂等/匹配器重启/同 `roomId` 与路由、P2 三端一局/重连/强制切主 Fence/`NOT_OWNER` 刷新/新主接管。
> 3. **实跑结果**：显式真库/Redis 运行 1 运行 / 0 失败 / 0 错误 / 0 跳过，BUILD SUCCESS；
>    证据 `archive/reports/llm-context-cleanup-2026-12-29.md` §2.2（日志 `platform-results/mvn/2026-12-29T05-32-45-302Z-mvn.log`）。
> 4. **收口**：P1/P2 验收通过；计划转 ⏸ 挂起/触发（剩 A6-3b 强制解散与路径 B），见 `docs/plans/plan-active.md` §三。
