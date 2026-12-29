# server-rpc §7–§9：发布角色、消费者角色与真实数据源

> **来源（2026-12-29 重组）**：原 `server-rpc/README.md` §7–§9，正文原样迁移，小节号沿用。
> 入口与目录见 `server-rpc/README.md`。

## 7. 发布角色（组合根）

`com.zyd.game.rpc.warzone.publish.WarZonePublishRole` 把「存储 + 发布服务 + 调度 + 协议面 + 日志出口」装起来，
它是**唯一**一个同时认识这几层的类；判定在 `misc`、SQL 在 `store`、节拍在 `PeriodicPublishDriver`。

```java
WarZonePublishRole role = new WarZonePublishRole(
        dataSource,                                                     // 连接池（驱动由部署方提供）
        new WarZonePublishRole.Config("ranking", ZoneOffset.UTC, 1, 3 * DAY, DAY, 60_000L, 9527),
        (purpose, periodKey) -> RuleLookup.found(ruleFromConfigStore(purpose, periodKey)),
        () -> zoneDirectory.load(),
        new Slf4jLogSink());                                            // 或任意 LogSink 实现
role.start();   // 返回实际监听端口；grpcPort=0 时返回 -1（只跑调度，不对外服务）
role.close();   // 先停调度再关服务端，逆序
```

- **启动顺序**：先起 gRPC 再启动调度。反过来的话首轮发布成功后可能立刻有客户端来查，而服务端还没在监听。
- **关闭顺序**：停调度 → 关 gRPC → **不关** `DataSource`（调用方建的由调用方关）。
- **幂等**：`start()` 可重复调用；`close()` 可重复调用。重复 tick 靠存储的幂等分支（同期同摘要直接返回已有版本），
  用例钉住的是「同一期只能有一条发布记录」而不是「版本号等于 1」—— 提前量大于周期时多个未来期会同时进入窗口，这是合法的。
- **`Config` 的校验**：`prepareByMs < leadTimeMs`（否则允许发布的时间窗为空，任务永远在截止后才被允许执行）、
  `periodDays > 0`、`tickIntervalMs > 0`、`0 <= grpcPort <= 65535`。
- **观测**：`tickCount()` / `failedTickCount()` 给监控抓；结构化事件见 `LogSinkTickSink`
  （`warzone.tick` / `warzone.tick.alerts` / `warzone.tick.failed`）与角色自身两条
  （`warzone.role.started` / `warzone.role.stopped`）。

`Slf4jLogSink` 是现成的日志出口（一行 `event=... k=v ...`，logger 名固定为 `com.zyd.game.structured`）。
**没有绑定时它会静默落到 NOP**（slf4j 1.7 只打一行警告）—— 「日志没出来」先查运行方有没有放绑定。
常驻进程在启动期就会判掉这件事（见 §7.1）。

### 7.1 常驻进程入口（`WarZonePublishProcess`，2026-11-05）

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 `
     -cp "<server-rpc.jar + 依赖 + MySQL 驱动 + 日志绑定>" `
     com.zyd.game.rpc.warzone.publish.WarZonePublishProcess --config=<properties 文件>
```

参数：

| 参数 | 含义 |
|---|---|
| `--config=<path>` | **必需**。配置文件（UTF-8；中文注释按 UTF-8 读） |
| `--seconds=<n>` | 跑 n 秒后自行关闭（冒烟 / 自动化）；0 或缺省 = 常驻，等 SIGTERM / Ctrl+C |
| `--help` | 打印用法 |

配置键（未知键一律报错，避免拼错的键静默落到默认值）：

| 键 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `purpose` | 是 | — | 用途（一个进程一个用途） |
| `zone` | 是 | — | 周期对齐的**固定偏移**：`UTC` / `Z` / `+08:00` / `-05:30`。不接受 `Asia/Shanghai`：周期边界不能随夏令时变化 |
| `periodDays` | 是 | — | 周期长度（天） |
| `leadTimeMs` | 是 | — | 提前量（毫秒）：生效前多久允许发布 |
| `prepareByMs` | 是 | — | 准备截止（毫秒）：必须**小于** `leadTimeMs`，否则允许发布的时间窗为空 |
| `url` / `user` / `password` | 是 | — | 发布库（`platform_warzone`）。`password` 键必须在，值可以为空 |
| `driver` | 否 | `com.mysql.cj.jdbc.Driver` | 驱动类名（驱动 jar 不进本工程） |
| `directory.url` | 是 | — | **资源库**（`ZoneConfig` + `ZoneUnit`）；与发布库是两个 schema |
| `directory.user` / `directory.password` / `directory.driver` | 否 | 跟随发布库 | 资源库账号 |
| `tickIntervalMs` | 否 | `60000` | 调度间隔（用户 2026-11-04 拍板 60 秒） |
| `grpcPort` | 否 | `0` | `0` = 只跑调度、不对外提供服务；>0 = 同时提供查询/发布服务 |

退出码：`0` = 正常关闭；`2` = 用法或配置错误（缺键、值非法、文件不存在）；`1` = 启动失败
（无日志绑定 / 驱动缺失 / 连不上库 / 端口占用）。

给脚本解析的两行（属于仓库约定的「协议/数据通道」例外）：

```text
[WarZonePublish] READY purpose=ranking grpcPort=9527 tickIntervalMs=60000
[WarZonePublish] STOPPED purpose=ranking tickCount=6 failedTickCount=0
```

`READY` 的含义是「gRPC 已在监听 + 调度已启动」，**不是**「首轮已经发布完成」——
首轮 tick 是异步的，自动化要查版本请轮询 `latest`（用例就是这么做的），不要看到 `READY` 就断言版本存在。

启动期三个硬检查（**都拒绝启动，不折成「跑起来但什么都看不到」**）：

1. **没有 slf4j 绑定** → 退出 1。本进程唯一的观测出口是结构化日志；没有绑定时 tick 日志与告警全进 NOP。
2. **驱动类不在 classpath** → 退出 1，报出类名。
3. **两个库各探一次连接** → 连不上就退出，而不是每 60 秒打一条 `warzone.tick.failed`。

关闭顺序由 `WarZonePublishRole` 保证：**先停调度、再关 gRPC**。信号路径与 `--seconds` 到点走同一个出口，
`close()` 只执行一次（`AtomicBoolean` + 角色自身幂等）。

**一个已知行为（不是缺陷）**：进程在**周期中途**第一次启动时，当前周期会记 `FAILED`
（`BASIS_TIME_INVALID`：周期的计算基准早于目录快照的创建时间），下一个周期正常发布；
`warzone.tick.alerts` 会带上这条告警。这是 `WarZonePartitionCalculator` 的有意校验 ——
不能拿「此刻才读到的目录」去回算一个在目录存在之前就已经开始的周期。稳态下（目录早于周期）不会出现。

### 7.2 人工发布（`--manual-publish`）

自动调度不该发、但人要发的场景（活动临时开、内容修正）走同一个可执行文件的一次性模式：
**不启动调度、不监听端口**，写完就退出。

```powershell
java -cp "<server-rpc + 依赖 + MySQL 驱动>" `
     com.zyd.game.rpc.warzone.publish.WarZonePublishProcess `
     --config=<properties 文件> --manual-publish --operator=gm-001 `
     [--from-ms=<ms>] [--to-ms=<ms>] [--expected-revision=<n>] [--force]
```

| 参数 | 说明 |
|---|---|
| `--manual-publish` | 开人工模式（必需，否则其它人工参数会被拒） |
| `--operator=<名>` | **必需**。操作来源（账号/工单号），进发布记录；空字符串会被拒 —— 编一个来源比空着更糟 |
| `--from-ms` | 生效起点；缺省 = **当前周期**的起点 |
| `--to-ms` | 生效终点（不含）；`-1` = 直到下一个版本；缺省 = 该周期的终点 |
| `--expected-revision` | 乐观锁令牌；缺省 = 读当前修订号 |
| `--force` | 明确强改（同期重发 / 生效期内替换），会在记录里留 `Forced=1` |

退出码与输出行（给脚本解析）：

| 退出码 | 输出行 | 含义 |
|---|---|---|
| `0` | `MANUAL_PUBLISHED version=… revision=… operator=… digest=…` | 写入了新版本 |
| `0` | `MANUAL_IDEMPOTENT version=…` | 内容与当前版本相同，**没有**产生新版本（重复执行同一条命令是正常的） |
| `3` | `MANUAL_CONFLICT …（重读修订号再试；同期重发或生效期内替换要加 --force）` | 冲突：修订号变了 / 未声明的强改 |
| `1` | `MANUAL_REJECTED …`（规则缺失 / 本期登记为不开 / 计算失败）或 `MANUAL_FAILED …` | 拒绝或执行失败 |

三条语义与自动路径**完全一致**（共用 `StoreBackedPublicationService`）：

- **不绕乐观锁**：`--expected-revision` 不给就读当前值；猜 0 在已有发布时必然冲突；
- **不绕「本期不开」**：规则是 `NOT_SCHEDULED` 时人工发布被拒（要开就改规则，让记录里能看出是谁改的）；
- **强改必须显式**：不带 `--force` 的同期重发会被存储拒绝；带了 `--force` 仍要求**新起点晚于上一版**
  （否则同一时刻会有两个答案），所以强改通常要同时给一个更晚的 `--from-ms`。

**已知限制（与 §7.1 同一个 `BASIS_TIME_INVALID`）**：目录快照是进程启动时读的，
所以**当前周期**在「进程刚起、周期已经开始」时不能被回算 —— 人工发布当前期会得到
`MANUAL_REJECTED … BASIS_TIME_INVALID`，消息里会提示用 `--from-ms=<下一期起点>` 发布下一期。
要不要允许人工补发当前期是待拍板的设计问题（它会改 `WarZonePartitionCalculator` 的基准规则）。

**为什么不给发布进程加一个管理通道**：新开一个网络管理口要先定「谁有权限、怎么鉴权、审计落到哪」；
一次性命令行由**操作系统级访问权**（能读到配置与库口令的人）授权，操作者必须显式给 `--operator`。
将来做管理通道时，它调的还是这几个方法。

证据：`platform-results/2026-11-05_warzone-publish-process/`（真进程 + 真库 + 真端口，7 条进程用例、
4 次 1:1 敏感性验证）。

## 8. 消费者三个角色（组合根）

`com.zyd.game.rpc.warzone.consumer` 里三个类，回答的是**同一个协议的三种用法**。
它们的差别不在「怎么调客户端」，而在「需要什么保证」：

| 角色 | 需要什么 | 做法 | 关键判据 |
|---|---|---|---|
| `WarZoneGameServerRole` | 持续可用的本地副本 | 周期拉 `latest` 进 `WarZoneNodeCache`，业务只读本地 | 稳态下不产生额外 RPC；刷新失败不停摆 |
| `WarZoneCrossServerRole` | 一个固定的版本 | 启动时拉一次，之后拒绝任何别的版本 | 版本不符**抛**，不自动跟随 |
| `WarZoneGmRole` | 看得见的状态 | 直接把状态码折成 `Optional`；发布带 `expectedRevision` | 「没发布」是空值不是异常 |

```java
// 游戏服：起角色 → 就绪后只查本地
WarZoneGameServerRole game = new WarZoneGameServerRole(queryClient,
        new WarZoneGameServerRole.Config("ranking", 30_000L), new Slf4jLogSink());
game.start();                                        // 同步拉一轮 + 起周期刷新
if (game.readiness(now).ready()) {
    WarZoneRef ref = game.warZoneOf(now, zoneId);    // 本地，不走网络
}

// 跨服：固定版本，消息入口校验版本
WarZoneCrossServerRole cross = WarZoneCrossServerRole.pin(queryClient, "ranking", 17L, logSink);
cross.verifyVersion(message.snapshotVersion());      // 不符抛 IllegalStateException
WarZoneCrossServerRole.Route route = cross.route(zoneId);   // 带 snapshotVersion

// GM：查 → 预览差异 → 用读到的修订号提交
WarZoneGmRole gm = new WarZoneGmRole(queryClient, publishClient, "ranking", logSink);
long revision = gm.currentRevision();
WarZoneDiff preview = gm.previewDiff(plan);          // 页面上先给操作者看
gm.publishManual(operator, plan, fromMs, toMs, revision, force);
```

**「只拉 latest」不够，这一点有运行证据（2026-11-04）**：`latest` 可能是**还没生效**的未来版本。
只拉它的话，本地就只有一份未来版本，业务问「现在」会得到 `NOT_PUBLISHED` ——
一个**在提前量窗口里重启**的游戏服会答不出「现在」，表现为活动起不来而没人知道原因。
所以 `refresh()` 拉完 `latest` 后若此刻仍没有覆盖版本，会补拉「此刻生效的那一份」
（事件 `warzone.game.backfill`）。稳态下不产生额外 RPC。
敏感性验证：去掉这一步 → `gameServerRoleShouldPreloadTheNextPeriodBeforeItTakesEffect` 报
`WarZoneNotPublishedException`，其余 10 条全绿（1:1）。

**为什么不共享 `misc` 测试树里的那三个测试样例**（`GameServerWarZoneView` / `CrossServerWarZoneView` /
`GmWarZoneConsole`）：那三个跑在 `WarZoneQuery` 上，用来证明「同一份已发布版本、三种访问方式给出同一份答案」
这件事与传输无关。产品侧共享它们会让那条证明退化成「同一份代码自己证明自己」。
两边都不共享是**故意的**，见 `misc/src/test/.../consumer/package-info.java`。

### 8.1 跨服的装配与生命周期（`WarZoneCrossServerModule`）

`WarZoneCrossServerRole` 只做「按版本查一次 → 之后只在内存里路由」，它**不持有连接**。
`WarZoneCrossServerModule` 补上另一半：谁创建客户端、钉版本失败时谁关它、关闭时先关谁。

```java
WarZoneCrossServerModule module = WarZoneCrossServerModule.pin(
        new WarZoneCrossServerModule.Config("ranking", "10.0.0.5", 9527, 17L, 5_000L),
        new Slf4jLogSink());
module.verifyVersion(message.snapshotVersion());   // 不符抛 IllegalStateException（不自动跟随）
WarZoneCrossServerRole.Route route = module.route(zoneId);   // 带 snapshotVersion
module.close();                                    // 只关通道；固定的快照仍然可用
```

- **两种失败必须分开**：版本不存在 / 用途从未发布 → `IllegalStateException`（配置错，改版本号）；
  连不上发布服务 → 传输异常原样抛（链路问题，查网络）。折成同一种会让运维去改一个本来正确的版本号。
- **`close()` 之后快照仍可用**：跨服关服时可能还有在途消息要路由；把「连接」与「数据」分开，
  关服不会让正在结算的那批消息突然找不到战区。
- **为什么放在 `server-rpc` 而不是某个进程模块**：跨服进程目前还不存在。等进程形态定了，
  进程只需解析自己的配置再调 `pin`；反过来写进某个具体进程，将来那个进程一变就要搬一遍。
  用例 5 条（真 loopback）：钉版本 + 归属、拒绝缺失版本、两种失败不混淆、关通道后仍可路由、配置校验。

**新增的两条协议方法**（GM 需要，此前只有存储层有、没有协议面）：

- `ListWarZoneSnapshots(purpose, from_ms, to_ms)` —— 「区间内发过哪些版本」。
  空列表是正常结论；`to_ms <= from_ms` 是 `INVALID_ARGUMENT`。
- `GetWarZoneRevision(purpose)` —— 当前修订号（乐观锁令牌）。没有它，跨进程的 GM 只能靠
  「先发一次、吃一次 conflict、从结果里抄回修订号」拿到它，每次开页面都多一次必然失败的写入。

## 9. 真实数据源：让发布角色能真跑起来（2026-11-04）

组合根 `WarZonePublishRole` 有四个注入，此前**两个只有测试替身**（`WarZoneRuleSource` 与
`Supplier<ZoneDirectorySnapshot>`），所以「装配起来」和「真能跑」之间还差这一层。现在四个都是真的：

| 注入 | 实现 | 读哪 |
|---|---|---|
| `DataSource` | 部署方提供（驱动不进 pom） | `platform_warzone` |
| `WarZoneRuleSource` | `store/JdbcWarZoneRuleSource` | `platform_warzone.warzone_rule` + `warzone_rule_group` |
| `Supplier<ZoneDirectorySnapshot>` | `store/JdbcZoneDirectorySource` | 资源库 `ZoneConfig` + `ZoneUnit` |
| `LogSink` | `publish/Sl4jLogSink` | — |

**规则的三态必须从库里能区分**（`RuleLookup`）：行不存在 = `Missing`（**告警**：没人安排这一期）；
`RuleType='NOT_SCHEDULED'` = `NotScheduled`（**不告警**：循环时间类活动、本期停开都是合法安排）。
把「不开」写成一行而不是「不建行」，是因为空白的语义在库里看不出来 ——
区分不出来就只能二选一：漏配时静默，或停开时误告警。

**配置错误一律响亮失败**，不折成 `Missing`：`RuleType` 拼错、`OPEN_TIME_GROUPED` 少填
`RemainderPolicy`、`EXPLICIT` 一行分组都没有 —— 折成 `Missing` 会变成「下一轮继续安静地不发布」。
报错带 `Purpose` / `PeriodKey` / 具体列名。

**目录版本是内容哈希，不是时间戳也不是自增**（`JdbcZoneDirectorySource`）：
`WarZoneDigest` 把 `directoryVersion` 算进摘要，而摘要决定「同一期重发是不是幂等命中」。
取时间戳 → 每轮 tick 都是新摘要，同一期会发出很多版本；取自增 → 重启归零会把两份不同内容说成同一版本。
取内容哈希的语义正好是我们要的：内容不变 → 版本不变 → 摘要不变 → 幂等命中。
代价写在明处：**它只能判等，不能判新旧**（不再单调递增）。
区服**改名不参与**版本 —— 改名不该让战区重新发布。

**状态只映射三态，不猜 `MAINTENANCE`**：资源库没有「维护中」这一列，能读的只有 `IsUsing` 与运行起止时间。
`IsUsing=0` / 运行起点在未来 / 运行终点已过 → `CLOSED`，其余 → `OPEN`。
猜 `MAINTENANCE` 的后果是「维护中的服被悄悄排进战区」，而战区一旦发布就影响结算 ——
要支持它得在资源库加一列，不是在这里加分支。

**空目录直接抛 `ZoneDirectoryException`**：空快照发布出去就是「所有服都不在任何战区」，
从外部看只是「战区没了」，查不出是连错库还是表被清过。

证据：真实库 13 条（规则 8 / 目录 5）+ 三次 1:1 敏感性，见 `platform-results/2026-11-04_warzone-sources/`。
