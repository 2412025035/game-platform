# 斗地主 H5 棋牌游戏实施计划

状态：**🚧 进行中（M0 规则、R2 服务端插件、M2 客户端初版完成 2026-12-20；M3 大厅/M4 加固挂起，与 `archive/plans/done/room-refactor-plan-2026-12-27.md` P5 同步推进）**。本文确定目标、方案与验收判据；M3/M4 需按 `room-refactor-plan` P5 的恢复施工进度授权后实施。
通用房间框架（房间 / 座位 / 超时 / 重连 / 匹配）见 `room-framework-design-2026-12-17.md`，本文只负责斗地主规则与插件。
选型背景见 `archive/module-docs/client/h5-client-tech-stack-plan-2026-12-17.md`。

## 0. 一页摘要

**目标**：实现第一款真实棋牌交互游戏 —— **斗地主**，形态为**房间制多人对战**，
客户端渲染层用 **PixiJS**，大厅页面复用现有 Vue 3 + Vite 栈。

**为什么先做斗地主**：它是完整纵切面最好的样板 —— 有房间、有回合、有牌型校验、
有倒计时、有结算，一条链路就能验证「协议 → 房间 actor → 规则引擎 → 客户端渲染」全部环节。

**范围**：3 人一桌（1 地主 + 2 农民），标准 54 张牌斗地主规则，房间创建 / 匹配 / 准备 /
叫分 / 出牌 / 结算 / 重连 / 托管。

**非目标**（本阶段不做）：

- 不做充值、筹码兑换、排行榜赛季等经济系统（结算只做积分 / 战绩）。
- 不做观战、录像回放、聊天以外的社交系统。
- 不做 AI 出牌机器人（托管只做简单合法出牌）。
- 不做竞技场匹配算法（先按房间号 / 快速匹配）。

## 1. 现有基础设施盘点

本仓库已有可直接复用的能力（来自代码与文档核对）：

| 能力 | 现有实现 | 本计划的用法 |
|---|---|---|
| 自定义协议面 | `proto/` 目录 + `tools/proto-gen`（`@req` / `@resp` / `@push` 注释标签，生成 `.ds` 与 `mapping/*.xml`） | 新增 `doudizhu.proto`，产物入库 |
| 客户端命令入口 | `@ListenCmdPbRequest` 监听方法，由 `Extension.addListeners` 注册（范例 `UserCommandListeners` / `ConfigHandshakeListeners`） | 新增 `DoudizhuListeners` |
| 自留 cmd 段 | 第一段按业务面分配（`0_*` 登录、`90_1_*` 配置握手、`90_2_*` 邮箱） | 斗地主独占 `3_*`，段内 `0–99` 上行、`100–199` 推送（见房间框架 §5.1 号段表），并登记进 `proto/README.md` |
| 协议产物装载 | `msConfig.xml` 的 `ProtoDescSetPath` / `ProtoMappingPath` 指向 `game-platform/proto` 递归扫描 | 产物放在 `proto/.../doudizhu/ds/` 与 `mapping/` 下即可，无需额外装配 |
| 命令分类覆盖守卫 | `CommandClassificationCoverageTest` 的 `LISTENER_CLASSES` 手工清单 | 新监听器类必须加入 |
| 扩展装配 | `mainserver-config/extension.yaml` 的 `extensionFactory.extensions`（顺序即初始化顺序） | 新增 `DoudizhuExtension` 条目 |
| 会话串行化 | `UserSerialDispatch` / 会话 lane（同一会话命令串行执行） | 房间内指令在房间 actor 上串行 |
| Actor 运行时 | `actor-virtual`（虚拟线程） / `actor-pool`（线程池），lane / scope 模型 | 每个房间一个 actor |
| 在线用户与推送 | `com.zyd.game.gameserver.user`（`User` / `UserRuntime`），推送范例 `KickOutNotify` | 房间事件推给在线玩家 |
| 风控与限流 | `risk` 模块：`@CommandClass` / `CommandType`、`ThrottleService`、`RiskCommandRegistry` | 出牌 / 建房命令声明类别并限流 |
| 配置热更 | 玩法配置库 + `GameplayConfigCache` + 配置握手（`90_1_0`） | 斗地主规则参数（超时秒数、叫分范围）走配置 |
| 前端参考 | `gm-web/frontend`（Vue 3.5 + Element Plus + Vite） | 大厅 / 房间列表页面 |
| 服务端监控 | Micrometer + `/metrics`（`monitor` 包） | 房间数、对局数、异常计数 |

## 2. 游戏设计

### 2.1 规则概要（标准斗地主）

- 牌：54 张（含大小王）。每人 17 张，底牌 3 张归地主。
- 叫分：每人依次叫 1 / 2 / 3 分或不叫，最高分者当地主并获得底牌；全不叫则重发。
- 出牌牌型：单张、对子、三张、三带一、三带二、顺子（≥5 张连续单）、连对（≥3 对连续）、
  飞机（连续三张，可带单 / 带对）、四带二（两单 / 两对）、炸弹、王炸。
- 压牌：同牌型且同张数、点数更大；炸弹压一切非炸弹；王炸最大。
- 胜负：地主先出完 → 地主胜；任一农民先出完 → 农民胜。
- 计分：叫分 × 炸弹倍数，地主 / 农民分别结算。

### 2.2 房间生命周期

```
创建 / 匹配 ──► 等待（3 人齐）──► 准备 ──► 发牌 ──► 叫分
   ▲                                                   │
   │        ┌──────── 出牌循环（每人倒计时）──────────┘
   │        ▼
   └── 解散 ◄── 结算 ──► 再来一局 / 离开房间
```

- 状态机：`WAITING → READY → DEALING → BIDDING → PLAYING → SETTLEMENT → (下一局 | 解散)`
- 每阶段有超时：叫分超时自动不叫；出牌超时自动「过」或托管出最小合法牌。
- 断线：保留座位 N 秒，重连恢复；超时托管。

### 2.3 服务端权威原则

- 洗牌、发牌、牌型校验、胜负判定**全部在服务端**。
- 客户端只收到**自己的手牌** + 其他玩家的牌数 + 桌面上的出牌。
- 客户端不信任任何来自前端的点数 / 牌型，全部服务端重算。

## 3. 架构设计

### 3.1 分层

```
proto/com/zyd/game/gameserver/module/doudizhu/doudizhu.proto   （协议单一出处）
        │  proto-gen
        ▼
mainserver/.../module/doudizhu/
  ├─ DoudizhuListeners       命令入口（3_*，只做参数解析与转发）
  ├─ DoudizhuExtension       启动期注册监听器与房间管理器
  ├─ room/
  │   ├─ RoomActor           每个房间一个 actor：串行处理加入/准备/叫分/出牌/超时
  │   ├─ RoomState           房间状态机
  │   ├─ RoomManager         建房、房号、匹配、回收空闲房间
  │   └─ Seat                 座位、玩家、托管、断线保留
  ├─ rule/
  │   ├─ Card / Deck         牌与洗牌（服务端随机源）
  │   ├─ CardPattern         牌型识别
  │   ├─ PlayValidator       压牌校验
  │   └─ GameScorer          计分
  └─ config/                规则参数（超时、倍数上限）

客户端（独立工程，后续落地）
  ├─ shared-sdk/            WebSocket、协议编解码（protobufjs）、登录、大厅
  ├─ hall/                  Vue 3 大厅与房间列表
  └─ doudizhu-client/       PixiJS 牌桌、手牌、动画、倒计时
```

### 3.2 房间 actor 模型

- `RoomManager` 按房号持有 `RoomActor`；房间空闲超过阈值后回收。
- 房间 actor 按现有 Actor 运行时扩展点实现（实证：仓库目前**没有**现成的房间/对局 actor，
  需新增）。参考 `ZoneFeatureActorRuntime`（每个 (unit, feature) 一个 actor 的最佳模板）：
  - 继承 `ActorTypeEntry`，构造声明 lane：`super("doudizhu", ActorLane.NORMAL)`；
  - `ActorKey.of("doudizhu", "<roomType>", roomId)`（三段式 `actorType:variant:id`）；
  - 重写 `scopeOf` 返回 `ActorScope("unit", unitId)`，便于合服/单元迁移时批量关闭；
  - 通过 `submit(key, task)` 投递，mailbox 满或运行时关闭时抛 `RejectedExecutionException`（需处理）。
  - 若房间流量不能与登录/会话流量竞争，再单独定义 lane（需三件套：`ActorLane.define` + XML `<Lane>` + 构造传入）。
- 房间内所有状态变更只经过 actor 的 mailbox，天然串行，无需锁。
- 匹配队列建议由单独的 actor 持有（如 `doudizhu:match:<queueId>`），配对串行化后再建房。
- 玩家命令从会话 lane 投递到房间 actor；房间事件推回在线玩家：
  `UserSerialDispatch.postIfStillOnline(userId, UserService.instance.getOnlineUserGetterGlobally(), user -> UserHandler.pbResponseSender().send(cmd, msg, user))`
  —— 不要跨 actor 直接操作 `User`。
- 倒计时：`SchedulerManager.Schedulor.register(new JobContext(...))` 注册一次性任务，
  到期后**重新投递回房间 actor** 再改状态（不要在调度线程里直接改房间状态）；
  参考 `ZoneOpenDayScheduler`（持有 Future、destroy 时取消）与 `UserAddictionKickOutType`（一次性超时）。
- 配置：仿 `ActivityConfigCaches` / `ActivityConfigInitial`（进程级缓存单例 + 启动链）与
  `ItemConfigTables`（`ConfigTableProvider`，在 `ConfigInitialManager` 注册一行）。

### 3.3 协议设计（草案，`3_*` 专属段；通用房间命令见房间框架 `2_*`）

| cmd | 方向 | 消息 | 说明 |
|---|---|---|---|
| `3_0` | req/resp | `BidReq/Resp` | 叫分（0–3） |
| `3_1` | req/resp | `PlayReq/Resp` | 出牌（牌 id 列表） |
| `3_2` | req/resp | `PassReq/Resp` | 过牌 |
| `3_3` | req/resp | `HintReq/Resp` | 请求提示（合法出牌候选） |
| `3_100` | push | `DealNotify` | 发牌（仅含自己的手牌） |
| `3_101` | push | `TurnNotify` | 轮到谁、倒计时、当前要压的牌型 |
| `3_102` | push | `PlayedNotify` | 某玩家出牌 / 过牌 |
| `3_103` | push | `TrusteeNotify` | 托管状态变化 |
| `3_200` | push | `PlayErrorNotify` | 牌型 / 轮次错误码 |

房间创建 / 加入 / 准备 / 离开 / 结算走通用房间协议（`2_*`），不在本段重复定义。
字段号一旦发布即冻结（沿用仓库协议约定：字段号等于线格式）。

字段号一旦发布即冻结（沿用仓库协议约定：字段号等于线格式）。

### 3.4 客户端（PixiJS）

- 牌桌：PixiJS 渲染手牌扇形、出牌区、玩家头像、倒计时环。
- 交互：选牌 / 提示 / 出牌 / 过牌按钮；牌型不合法的本地提示（服务端仍会校验）。
- 状态：只做展示，所有权威状态来自 `RoomStateNotify` 与增量 push。
- 大厅：Vue 3 页面负责登录、房间列表、创建 / 加入，进入牌桌后交给 PixiJS。

## 4. 里程碑

### M0 规则引擎（纯逻辑 + 单测）

- `Card` / `Deck` / `CardPattern` / `PlayValidator` / `GameScorer` 全部为纯 Java 无引擎依赖。
- 单测覆盖：每种牌型的识别与比较、炸弹 / 王炸优先级、顺子边界（含 2 与王不能进顺子）、
  计分倍数、不可能牌型的拒绝。
- 用 golden 向量文件（对局脚本 → 期望结果）做回归，客户端 TS 版规则可共用同一批向量。

**验收**：`mvn -pl mainserver test` 中规则用例全绿；随机对局模拟 1 万局无非法状态。

**状态：M0 规则层已完成（2026-12-20）**。规则并入 `games/doudizhu-room` 的纯规则包 `com.zyd.game.doudizhu`：
`Card` / `Deck` / `PatternType` / `CardPattern` / `PlayValidator` / `GameScorer`，36 条用例通过
（`mvn -o -pl games/doudizhu-room -am test`）。**尚未做**：随机对局 1 万局的无非法状态模拟（需要先有完整对局驱动器，
随房间插件一起补）；golden 向量文件也随客户端同构校验一起做。

### M1 协议与房间服务端

- `doudizhu.proto` + proto-gen 产物入库；`DoudizhuListeners` 注册进 `DoudizhuExtension`。
- `RoomManager` + `RoomActor` + 状态机跑通：创建 → 三人加入 → 准备 → 发牌 → 叫分 → 出牌 → 结算。
- 倒计时与托管；断线重连下发 `RoomStateNotify`。
- 命令声明 `@CommandClass(CommandType.GAMEPLAY)`，接入 `ThrottleService` 限流。

**验收**：三个真实会话（本机多开）打完一整局；重连后手牌与轮次一致；
非法出牌被服务端拒绝并回错误码；单元测试覆盖状态机合法 / 非法迁移。

### M2 PixiJS 客户端

- 牌桌渲染、选牌交互、倒计时、结算弹窗。
- 与 M1 服务端联调，完成一整局可视化对战。

**验收**：浏览器中三名玩家（三个标签页）打完一整局，无丢包错位。

**状态：初版已完成（2026-12-20）**。工程在 `client/`（Vite + TS + Vue 3 + PixiJS 8 + protobufjs）：
- 共享协议 SDK：引擎帧编解码（长度前缀 + CmdPb 带/不带序号）、protobufjs 动态解析 `proto/` 原文、
  WebSocket 分帧/心跳/指数退避重连（重连后重放登录与幂等进房）。
- 纯 TS 规则包：牌型识别、压牌比较、出牌校验、启发式提示，与服务端 `doudizhu` 模块同构，
  用同一批向量测试（`client/test/rules.test.ts`）。
- PixiJS 牌桌：手牌扇形（选中上移）、出牌区、底牌、对手张数、轮次提示；DOM 覆盖层放按钮、
  倒计时、结算弹窗。
- Vue 大厅：WebSocket 地址、sessionId 登录、建房/加入。
- 验证：`vitest` 31 条通过、`vue-tsc --noEmit` 严格检查通过、`vite build` 通过。
- **尚未做**：三个真实标签页与真实服务端的联调验收（需要先跑起 MySQL 与服务端）、正式登录网关（HTTP 换票）。

### M3 大厅与房间 UI

- Vue 3 登录、房间列表、创建 / 快速匹配、进入牌桌。
- 与现有 `gm-web` 前端栈保持一致。

**验收**：从大厅登录到进入牌桌全链路可用。

### M4 加固

- 风控埋点（异常出牌频率、连点）、服务端指标（房间数 / 对局数 / 平均时长）。
- 压力测试（多房间并发），确认 actor 串行没有热点。
- 配置热更：超时秒数、倍数上限走玩法配置。

**验收**：指标可见；并发房间压测报告；配置改动不需要重启。

## 5. 风险与待定问题

1. **合规风险（棋牌品类）**：棋牌类内容在国内审核严格。本计划只做娱乐对局与积分，
   **不得**出现可兑现的筹码 / 赌博元素；上线前需另行评估版号与实名 / 防沉迷流程
   （登录链路已有实名与防沉迷能力）。
2. **发牌公平性**：服务端随机源必须使用安全随机（`SecureRandom` 或等价），禁止客户端参与洗牌。
3. **反作弊**：只下发玩家自己的手牌；出牌由服务端校验；记录可疑行为给 risk 模块。
4. **断线重连**：以 `RoomStateNotify` 全量同步为唯一恢复路径，避免增量丢失导致状态错位。
5. **Actor 定时器接入点**：倒计时用 scheduler 一次性 job 到期后投递回房间 actor（已定方向），
   实现时按 `actor-virtual/copilot-instructions.md` 的 lane 约定确认细节。
6. **协议段冲突**：第一段按业务面分配（`0_*` 登录、`90_1_*` 配置握手、`90_2_*` 邮箱），
   斗地主用 `3_*`。开工前用 proto-gen `--check` 确认无重号，并在 `proto/README.md` 的 cmd 登记表中登记。
7. **前端工程位置**：客户端是新建独立工程还是放在仓库内新目录（如 `client/`），实施前定。

## 6. 首个任务建议

从 **M0 规则引擎** 开始：它零依赖、可单测、可 headless 模拟，是「AI 写代码 → 自动验证」闭环
最完整的一块，也是后续服务端与客户端共用的唯一真相。
