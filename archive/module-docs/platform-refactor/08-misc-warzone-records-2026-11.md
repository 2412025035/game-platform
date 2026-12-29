# §8 Misc 与通用战区：M02/W02/W03/RPC03 完成记录（2026-11-02 ～ 11-03）

> **归档说明（2026-12-29）**：从 `docs/plans/todo/platform-refactor-plan-08-misc-warzone.md` 迁出的M02、W02、W03 与 RPC03 刷新/预加载的完成记录、实测与验收细节（保留原章节号）；只读历史，不作现行口径。现行入口见 `docs/plans/todo/platform-refactor-plan-08-misc-warzone.md` 对应章节与 `docs/plans/plan-active.md`。

### 8.6 M02 完成记录（2026-11-02）

交付：`game-platform/misc` 模块（模块名 `com.zyd.game.misc`，已加入 `game-platform/pom.xml` 的 `<modules>`）。
**零第三方依赖**（主代码只 `java.base`，测试只 junit 4.12），`mvn -B -o -pl misc install` 通过
（含 doclint）。证据：`platform-results/2026-11-02_M02/`（`misc-tests.log` + `sensitivity.md`）。

**落地内容**（按 §8.2 的职责表逐行对应）：

| §8.2 职责 | 实现 | 关键决定 |
|---|---|---|
| 只读区服目录 | `zone.ZoneDefinition`、`zone.ZoneDirectorySnapshot`、`zone.ZoneResourceDefinition` | 构造期三条不变量（zoneId 唯一 / 单元引用存在且唯一 / 单元非空）；未知 id **抛**而不是返回 null |
| 战区规则与预览 | `warzone.WarZoneRule`（sealed，两种策略）、`warzone.WarZonePartitionCalculator`、`warzone.PartitionPlan` | 以**合服单元**为原子成员：拆单元「算不出来」，不靠校验补 |
| 不可变已发布结果 | `warzone.WarZoneSnapshot`、`warzone.WarZone`、`warzone.WarZoneRef` | 带 `periodKey`、生效区间、`digestMatches()`；成员跨战区重复即拒绝 |
| 查询 | `warzone.WarZoneQuery`、`warzone.WarZoneNotPublishedException` | 时间全部显式传；无结果**抛**，不返回空战区列表 |
| 发布 | `warzone.publish.WarZonePublicationService`、`WarZoneRepository`、`PublishResult`、`EffectiveWindows` | 版本号由**存储**分配；冲突带当前修订号；衔接规则只写一处 |

**用例 61 条 / 0 失败**，覆盖 §8.5 验收清单里的 9 项（确定性排序、多用途、合服归一、
重复/遗漏、未到开服条件、末组不足、自动重复执行=幂等、未来版本提前读取、活动跨版本保持原成员、
无结果明确不可用）。**未覆盖**：时区与跨日边界（第一版无时区概念，周期是字符串）、
节点错过通知与时钟偏差（属 W03/RPC03，需要真实多进程）。

**§8.2 的 classpath 验收做成了可执行断言**：`MiscClasspathIsolationTest` 断言
mainserver / engine / netty / log4j / protobuf / kafka / redis / mysql 驱动在本模块的运行期
classpath 上**都找不到**，且纯计算不新增非守护线程。这比读 pom 强：pom 只能证明「没声明」，
证明不了「没有从别处传递进来」。

**本次修正的三处契约缺口**（都是「声明了但不成立」，不是风格问题）：

1. **预览摘要与发布摘要不是一个口径**：旧实现给快照另算一套规范文本，把 `periodKey` 的位置
   换成了 `snapshotVersion` → GM 的差异预览永远显示「内容全变了」，而没有任何链路报错。
   现在 `WarZoneDigest` 只有一处 `canonical`，`WarZoneSnapshot.of` 直接沿用 `plan.digest()`。
2. **`ValidationCode.MISSING_ZONE` 声明了却从不产生**：显式名单里漏写一个 OPEN 服，
   发布成功、活动开始、该服玩家看不到活动，报错发生在玩家侧而不是发布侧。现在会拒绝，
   并把「目录里 OPEN 却没被收走」逐条列出。代价：**故意不排某个 OPEN 服只能通过目录状态表达**，
   按用途排除留到 W01 的规则扩展。
3. **`toSnapshot(plan, from, to)` 自相矛盾**：`WarZoneSnapshot` 要求 `snapshotVersion > 0`，
   而版本号由仓储分配 —— 收快照等于逼调用方自己编版本。改成仓储收 `PartitionPlan`，
   由实现调用 `WarZoneSnapshot.of` 分配版本与摘要。

**敏感性验证 4 次（均 1:1，见 `platform-results/2026-11-02_M02/sensitivity.md`）**：
摘要口径注入 → 5 条红；`MISSING_ZONE` 注入 → 2 条红；`EffectiveWindows` 守卫注入 → 3 条红；
classpath 守卫注入（把 `java.lang.String` 放进禁止表）→ 1 条红。每次还原后逐字节比对一致并重跑全绿。

**未做（下一步的输入）**：
- 没有真实存储适配器（MySQL / Redis / 文件）。`InMemoryWarZoneStore` 是契约的参考实现，
  同时充当 §8.2 要求的「不连库的查询测试样例」；真实适配器落地时**必须**沿用
  `EffectiveWindows` 与「版本由存储分配」两条，不要各自实现一遍。
- 尚未有任何模块依赖 `misc`：游戏服 / 跨服 / GM 的接入属 W02/W03 + RPC03。
- 自动周期任务（按周期、时区、提前量补齐未来版本）未实现 —— 它需要真实时钟与调度器，
  属 W03；本模块刻意不出现 `System.currentTimeMillis()`。

### 8.7 W02 增量：三消费者测试样例与变化说明（2026-11-02）

同日追加，用例总数 61 → **83**（`WarZoneDiffTest` 8 + `ConsumerParityTest` 14），
四次敏感性验证均 1:1，证据同目录 `sensitivity.md` §5。

**补了两处契约缺口**：

1. **`WarZoneQuery` 少了「按版本取快照」** → 加 `Optional<WarZoneSnapshot> versionFor(purpose, snapshotVersion)`。
   没有它，跨服/延迟启动的活动只能「先取最新再比版本号」，两次调用之间若有新发布就会拿到另一个版本
   却不自知（§8.5「不能因为启动晚了而选中新周期」）。
2. **「变化说明」原先不存在** → 新增 `warzone.WarZoneDiff`（新增/移除/换组 + `summary()`）。
   §8.3 要求预览产出「结果和变化说明」，§8.4 要求发布记录「记录差异和操作来源」；
   若由 GM 页面自己算，记录里的差异与预览看到的差异就是两套算法。`WarZoneDiff` 是唯一实现，
   并明确把「换组」与「移除 + 新增」分开 —— 算错的话事后追责看到的记录会与页面完全不同。

**三类角色测试样例**（`misc/src/test/.../consumer/`，按 §8.2「先提供独立消费样例，不为通过测试伪造产品」）：

| 测试样例 | 拿快照的方式 | 必须成立的行为 |
|---|---|---|
| `GameServerWarZoneView` | `load(atMs)` 取一次，之后只查本地那份 | 加载后**不跟随**新版本；未加载时**拒绝**回答（`IllegalStateException`，不是返回 null） |
| `CrossServerWarZoneView` | 构造时**固定** `snapshotVersion` | `route()` 把版本号带回；`verifyVersion()` 拒绝错版本；版本不存在时**不退化**成「用最新」 |
| `GmWarZoneConsole` | 允许看最新/此刻生效/历史 | 「未发布」是 `Optional.empty`（不是异常）；能区分「最新」与「此刻生效」；人工发布返回「操作来源 + 差异 + 结果」 |

`ConsumerParityTest` 钉住 §8.2 的验收：「同一版本在三个消费者中得到相同的成员、反向索引和内容摘要」——
三者对每个 zoneId 的 `WarZoneRef` 与 `digest()` 必须逐条相等。这条之所以值得单独断言：
三者真正的差别只在「怎么拿到快照」，所以任何不一致都只能来自那一步。

**仍然未做**：真实存储适配器、真实刷新通道（游戏服的「发布后怎么通知」属 RPC03）、
自动周期任务、跨进程一致性（节点错过通知 / 时钟偏差）。测试样例刻意不实现这些 ——
它们需要真实部署角色，现在做等于用测试形状固定一个还没定的方案。

### 8.8 W03 增量：周期发布（2026-11-02）

同日追加，用例总数 83 → **101**（`PublicationScheduleTest` 9 + `PeriodicPublisherTest` 9），
两次敏感性验证均 1:1，证据同目录 `sensitivity.md` §6。

| 类型 | 职责 |
|---|---|
| `publish.PublicationSchedule` | 周期边界（对齐本地零点）、显式时区、提前量、准备截止；`PeriodWindow.basisMs()` 固定取**生效起点** |
| `publish.WarZoneRuleSource` | 按「用途 + 周期」取规则；拿不到返回 `null`，**不退回上一周期的规则** |
| `publish.PeriodicPublisher` | `tick(nowMs)`：检查当前周期与下一个周期，补齐已发布版本 |
| `publish.TickReport` | 每个周期的处置（`PUBLISHED`/`ALREADY_PUBLISHED`/`NOT_DUE`/`NO_RULE`/`CONFLICT`/`FAILED`）+ `alerts()` |

**三条设计判断**（都不是随手选的）：

1. **「自动不覆盖人工」不用来源字段，用周期命中**：该周期的时间窗里只要已有任何已发布版本
   （人工或自动），本轮记 `ALREADY_PUBLISHED` 跳过。理由：「谁发的」是发布记录的事，
   调度只需要知道「这个周期已经有版本」。这样仓储契约不必为调度多一个字段 ——
   而多出来的字段正是「没写对 → 自动覆盖了人工」的典型来源。
2. **基准时间取周期生效起点**，不取 tick 时刻：这就是 §8.4 那句「提前一天准备时，用运行时刻会把
   『活动开始时已满足开服天数』的服错误排除」的落地点。用例用「开服时间恰好差 2 小时」的边界
   把两种口径区分开（按 now 算 2 天→排除；按生效起点算 3 天→包含）。
3. **一个周期失败不中断整轮 tick**：规则校验失败记 `FAILED` + 原因，另一个周期照常发布。
   这不是吞异常 —— `TickReport.alerts()` 会把「已过准备截止仍无版本」的项挑出来；
   而整轮抛异常会让「明天要用」的那个周期也跟着不发。

**仍未做**（W03 的剩余部分，都需要先定部署角色）：

- 谁按分钟调 `tick(nowMs)`（Quartz / ScheduledExecutorService / 外部 cron），
  以及「唯一写入资格」的部署形态。本模块只保证「重复 tick 不产生第二个生效版本」。
- ~~刷新通道~~ **已完成 2026-11-03**，见 §8.9。
- 发布记录持久化：~~未定~~ **已完成 2026-11-04**（契约加 `operator`，`DiffSummary` 由存储实现算），
  见 §10.7.1；`GmWarZoneConsole.ManualPublish` 仍是「把材料交给调用方」的形态。

### 8.9 刷新与预加载（2026-11-03，RPC03 剩余项）

交付：`misc/warzone/sync`（拉取 + 就绪判定）+ 协议面 `GetWarZoneSnapshotRequest.latest`。
用例 `misc` 120 / `server-rpc` 30（`WarZoneRefreshEndToEndTest` 5 条走真实 loopback）；
四次敏感性验证 1:1。证据 `platform-results/2026-11-03_RPC03-refresh/`。

| 类型 | 职责 |
|---|---|
| `sync.WarZoneSnapshotSource` | 快照来源（进程内查询 / gRPC 客户端 / 固定列表）。**只有「有 / 没有」，传输故障必须抛** |
| `sync.QuerySnapshotSource` | 进程内来源（用 `WarZoneQuery` 实现） |
| `sync.WarZoneSync` | 「拉一次」：把最新版本（可含未来版本）拉进缓存并报告结论；不决定多久拉一次 |
| `sync.WarZoneNodeCache` | 本地缓存：版本单调、摘要自洽、同版本不覆盖、开区间在下一期到达时落成具体终点 |
| `sync.Readiness` / `SyncReport` | 就绪结论（五种状态）与拉取结论（`UPDATED`/`UNCHANGED`/`NOTHING_PUBLISHED`/`FAILED`） |

**四条设计判断**（都不是随手选的）：

1. **拉取优先，不做服务端推送**：发布角色与查询角色可能是两个进程（§8.4 建议一个受控发布角色，
   可装在 GM / 管理进程）。推送只覆盖「查询服务就是发布进程」这一种部署，其余部署照样要回落 ——
   于是出现两套语义，而「节点错过通知」正是 §8.5 要防的。推送将来只能作为「让拉取更快发生」的优化，
   不改变 `WarZoneSync.pull` 这个调用面。
2. **`latest` 是协议面新增的必要语义**：按时刻查（`at_ms`）在版本生效前查不到它，
   拿它做刷新会让节点永远比发布晚一个周期。放进 `oneof at` 与另两个分支互斥，
   而不是加一个 `bool include_future` 之类的开关（那会允许「同时给两个时刻」这种无意义组合）。
3. **开区间必须由缓存落成具体终点**：快照是在「下一期发布之前」取回来的，`effectiveToMs` 还是 `-1`。
   下一期到达后不衔接，旧版本在缓存里就是「永远有效」——表现为「预加载了但切换没发生」，
   而 readiness 还报 `READY`（不报错但用错版本，最坏的一种）。
4. **传输故障与「没发布」分开报告**：`FAILED` 与 `NOTHING_PUBLISHED` 的处置不同（告警 + 重拉 / 等）。
   折成空会让节点带着旧数据继续跑，而没有任何地方报错。

**顺带修掉一个真实缺陷**：`.proto` 加了字段但没重生成 `warzone.ds` 时，编译通过、
大部分用例也通过，运行期按字段名取描述符才抛「描述符里没有字段」。本轮把 `.ds` 重生成
（protoc 26.1，2222 字节，同一条命令重跑字节一致）并写进 `server-rpc/README.md` §4。

**仍未做**：Redis 存储适配器（三个消费者角色已于 2026-11-04 落地，见 §10.7.1）。

**同日追加：双 JVM 回归**。`WarZoneDualJvmProbe`（`server` / `publish` / `read` / `hold` 四个角色）+
`WarZoneDualJvmTest`（3 条）：`ProcessBuilder` 起独立 JVM、真实端口，进程间用「一行一条结论」的 stdout 协议。
钉住三件同进程 loopback 测不到的事：两个进程各自解析 `.ds`、服务端被杀后客户端拿到 `FAILED`
（而不是折成「没发布」）、同端口重启后客户端重新同步到同一份权威摘要。
断线场景用「子进程打印 `WAIT_KILL` 后等父进程发一行」对齐时序，不靠 sleep。
两次注入 1:1，`server-rpc` 用例 30 → **33**。
