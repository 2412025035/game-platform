# mainserver 部署手册 §4.5–§4.8：玩家邮箱、额度扩容落库、XML 键、Prometheus 指标

> **来源（2026-12-29 重组）**：原 `mainserver/docs/own-engine-deployment.md` §4.5–§4.8，正文原样迁移，小节号沿用。
> 入口与目录见 `mainserver/docs/own-engine-deployment.md`。

### 4.5 第十二个 `-D`（可选）：玩家邮箱（`com.zyd.game.mailStoreConfigPath`，2026-11-30）

GM 发信只写 `platform_gm`.`user_mail_outbox` 一行，**不碰库存、也不持有玩家分片凭据**；
离线投递器 `MailOutboxDeliverMain` 按 `userId → 原始区号 → user_z*` 把它落到玩家分片
（`user_z<originZoneId>.user_mail`）；玩家点「领取」时游戏服才加物品
（命令身份 `mail:<userId>:<mailId>`，由 `user_item_command` 判重）。协议在
`game-platform/proto/com/zyd/game/gameserver/user/mail/mail.proto`（cmd `90_2_0/1/2` = 列表 / 标记已读 / 领取），
表结构见 `game-platform/db/schema/20-user_z.schema.sql`（玩家分片）与 `schema/13-platform_gm.schema.sql`（outbox），
清单见 `docs/reference/database/user-shard-mail.md` §4.6g。

**投递是运维步骤，不会自动发生**：GM 写完 outbox 后，邮件仍在 GM 库里。要用
`com.zyd.game.gameserver.ops.mail.MailOutboxDeliverMain --gm-db=… --resource-db=… --apply`
（缺省 dry-run）才会落到分片；**每人邮箱上限（默认 500 封）是懒删除**：投递成功后按发送时间
最早删「附件已领取 / 无附件」的邮件，未领取的附件邮件不删（全是这类时超过上限也照旧保存）；
「投递前已过期」同样在投递器里判。
跑法与退出码见 `docs/reference/user-guide/config-game.md` §3.7。

**两个执行点，领取必须跨过去**（本节最容易被忽略的一条）：引擎把入站命令分发到
**会话 lane**（`MessageAsynHandler#handleRequest` → `SessionRequestLane`），而 GM 直发走
**用户 Actor**（`UserItemWriteGate`）。「会话串行 ≠ 用户串行」—— 两者同时改同一个用户的余额
就会破上限或让命令记录重复。所以：

- 列表 / 标记已读就在会话 lane 上做（只读或单条条件 UPDATE）；
- **领取**经 `MailboxService.SerialRunner` 投到该用户的串行上下文，与 GM 直发排同一个队。
  实现在是 `MailboxService.defaultSerialRunner()`：Actor 可用 → 投递并等结果；不可用 → 就地执行。

**为什么不能无条件「投递并等待」**：`UserSerialDispatch` 的回落那一级是**会话 lane 本身** ——
从 lane 内部再投给它并等待，后投出的任务要等当前任务返回才可能执行，于是**自我阻塞到超时**。
所以 `UserSerialDispatch.actorAvailable()` 把那个判定透出来，让调用方选「投」还是「就地跑」。
判据：`MailboxServiceTest.claimRunsInUserSerialContext`（去掉闸门 → 红）。

**领取顺序是「先发物品、后标记已领取」**：反过来在「标记成功、发放前崩溃」时会变成
「邮件显示已领、物品从没到账」且不可自愈；现在这个顺序下重试被命令判重挡下，结果自愈。
超时（等 Actor 超 1.5 秒）回 `outcome=CLAIM_UNKNOWN`，让客户端按同一封邮件重试 —— 不能折成
`CLAIMED`（可能还没发），也不能折成 `NOT_CLAIMABLE`（玩家会以为奖励飞了）。

**未启用时的形态**：没配邮箱库（或物品写服务不可用）时三条命令照样注册，回
`status=mailDisabled`，启动日志 `邮箱未启用：<缺什么>`。刻意不让它启动失败：
邮箱只是资产的入口之一，起不来不该拖住登录、战区、跨服与 GM 直发。

**读的代价与积压无关（2026-11-30 改）**：待落库是两层索引 `(用户, 类型) → (定义 → 增量)`，
`read` 只碰该用户那一层。实测（JDK 25，本机，纯内存）：10 万条待落库时一次读 **0.1 µs**；
改之前是**扁平 map + 全量遍历**，同样条件下 **2.35 ms**（1 万条 116 µs、1 千条 5.3 µs）——
而扣减路径每次都要读，所以积压越多、每笔物品操作越慢。
写入走 `compute`、换出走 `remove`：两者对同一组互斥，避免「拿到内层 map 之后被摘除」而丢掉增量。

**回溯用的日志**（都在 `MainLogger`，前缀 `<Flush>` / `<ItemStoreExtension>`）：

| 场景 | 级别 | 内容 |
|---|---|---|
| 每轮刷了东西 | INFO | `item 刷库 N 条（balance=… command=… audit=…）耗时 M ms` |
| 刷库失败 | WARN | `item 刷库失败（第 K 次连续失败，待落库 N 条，耗时 M ms）：原因` |
| 失败后恢复 | INFO | `item 刷库恢复：期间失败 K 次，本次写入 N 条，耗时 M ms` |
| 积压超过 3 秒 | WARN（每 3 秒一条） | `item 有待落库内容积压 Nms：M 条（崩溃会丢这些；库可能不可用，或间隔配得比写入慢）` |
| 间隔被改 | INFO | `item 刷库间隔 1000ms → 3000ms（崩溃最多丢 3000ms 内的变更）` |
| 配置值不合法 | WARN（同一坏值只记一次） | `运营参数 item.flushIntervalMs=abc 不是整数，按默认值 1000 毫秒执行` |
| 关服排空成功 | INFO | `关服排空完成：K 轮，全部已落库` |
| 关服排空失败 | ERROR | `关服排空失败（K 轮后仍有 N 条未落库：原因），已落盘 N 条到 <绝对路径>（下次启动自动补写）` |
| **刷库卡住** | ERROR（每分钟最多一条，由独立的看门狗任务打） | `刷库这一轮已经跑了 N ms 还没结束（阈值 10000ms）。调度是 WithFixedDelay：上一轮不结束就不会有下一轮，积压告警也在这一轮里、同样不会报。待落库 M 条仍在内存里（崩溃会丢）…` |
| 启动补写 | WARN / ERROR | 补上则 WARN（含条数），补不上则 ERROR（含未知模块、失败模块、文件路径，并明确「处理完前不要手工删它」） |

**`print_info` 里多一行 `flush:`**：`item[intervalMs=1000 pending=0 flushes=120 failures=0
lastTookMs=8 lastFlushAtMS=…]`；`reload_config` 的应答末尾也会追加 ` flush[…]`。

**判据**：启动日志 `<ItemStoreExtension> write-behind 已启用：节拍 200ms、模块 [item]`；
没配物品库时整段不出现（`flush:disabled`）。

**GM 发放不再同步刷库（2026-11-30 用户定）**：`user.item.grant` 与游戏内写入走**同一个节奏**
（游戏服的 write-behind 周期任务），没有「回 `COMMITTED` 前先落盘」的旁路。
判据：`UserItemRuntime` 上没有 `flushNow()`、`PeerItemGrantOperation.bind` 没有第 4 个参数
（两条都有用例用反射钉住，防止被顺手加回来）。

代价与它被什么覆盖：`COMMITTED` 的含义是「**已在内存中生效**」，不是「已写库」——
进程崩溃最多丢「刷库间隔 + 节拍」（默认 1.2 秒）内的变更，**正常关服不丢**（排空 + 落盘兜底）。
那个崩溃窗口由「崩溃窗口对账脚本」（待办）覆盖，不靠同步刷库。

**为什么撤掉同步刷**：它让 GM 与游戏内出现两条写路径，而两条路径的「什么时候刷、失败怎么算」
语义必须各自解释；换来的只是把 1.2 秒的窗口缩到 0，且只在 GM 这一条路上。用户判断：
一个节奏比一个更小的窗口更重要。

**一份写缓存只能有一个周期任务**（2026-11-30 加固）：注册点只有 `ItemStoreExtension`
一处，且注册前拒绝「已经有了」；`FlushRuntime.install` 重复安装抛；
运行期自检 `tickGapMs`（真实 tick 间隔）——明显小于节拍（`TICK_MS/2`）就 WARN
「疑似有第二个周期任务在驱动同一份写缓存」，`print_info` 的 `flush:` 里也能看到这个数。

**「上一次刷库没结束，下一次又开始了」不会发生**：调度用 `WithFixedDelay`
（`SimpleScheduleManagement` → `scheduleWithFixedDelay`），语义是「上一轮**结束后**再等一个节拍」，
所以同一任务的两轮永不重叠。一次刷库耗时超过间隔时，实际节奏退化成
`max(间隔, 刷库耗时) + 节拍` —— 这是天然的背压，不会堆积任务。

代价是**卡住就停**：一次刷库卡在 JDBC 上（网络断了但 socket timeout 没配）等于整条周期任务停了，
而积压告警本身就在那一轮里、也不会再报。所以另起一条**看门狗任务**（5 秒一次、只读状态、
不刷库）：`FlushRegistry.stalled()` 发现这一轮已跑超过 10 秒就打 ERROR（每分钟最多一条），
`print_info` 的 `flush:` 里同时出现 `tickRunningMs=`。处置是运维查库或重启
（重启前先看兜底文件，因为内存里的条目会丢）。

**判据**：启动日志 `<ConfigTablesInitial> 已装载内容表（snapshot=xxxxxxxxxxxx，currency 188 行、stuff 15 行，目录 …）`；
没配时是 `<ConfigTablesInitial> com.zyd.game.configDir 未配置，本进程不加载内容表配置`。
清单里少一张表（例如只拷了 `item_tbcurrency.json`）也是启动失败 —— 两张表都要在。

**热更**（不重启换一份产物）：

```
reload_tables <目录或 zip>            只换内存（重启回退）
reload_tables <目录或 zip> persist    换内存 + 落盘到本进程的配置目录
reload_tables check <目录或 zip>      只校验
```

校验全部通过才安装，失败保留旧配置。

**产物怎么来**（在开发机上）：

```powershell
cd game-platform
java -cp "tools\config-export\target\classes;<依赖>" com.zyd.game.config.export.LubanExportMain `
     --luban="<Luban.exe>" --conf="export\luban\luban.conf" --out="common_conf\server"
```

完整参数与加表流程见 `game-platform/export/luban/README.md`。产物目录是 `game-platform/common_conf/server`，
部署时整目录拷到 `<deploy>\config\content`。

### 4.6 第十三个 `-D`（可选）：actor 额度扩容落库（`com.zyd.game.permitExpansionLogConfigPath`，2026-12-08）

actor 的模块额度可以**按运行观测自动扩容**（模块覆写 `modulePermitExpansionPolicy()` 才生效；
判据是本周期被额度挡回去的次数 `denied > 0`）。每次扩容写一行 `platform_gm.actor_permit_expansion_log`，
**GM 只读**：`GET /api/gm/actor-permits/expansions`。

**不设这个 `-D` = 不落库**（扩容本身照常工作，只是 GM 里查不到记录）。配了就必须有效：
文件不存在、缺 `url`、键名写错 → **启动失败**（静默不落库比不落库更难查）。

**2026-12-12 起也可以不写 `-D`**：在 `msConfig.xml` 里配 `PermitExpansionLogEnabled=true` 即可
（默认关）。此时 `url` 未配就按 `Resource_URL` 推导 `platform_gm`（同实例、只换库名），
账号/口令沿用 `Resource_*`，节点 id 回落 `NodeId` —— 本地开发零参数。推导不出来会明确失败，
不会静默不落库。显式 `-D` 仍然优先，properties 形态如下：

```properties
# actor-permit-expansion.properties
url=jdbc:mysql://127.0.0.1:3306/platform_gm?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC
user=<部署方提供的用户>
password=<部署方提供>
nodeId=zone-1
```

**为什么单独一个池**：这张表在运营库（`platform_gm`），而物品 / 邮箱在玩家分片；
混用会让「GM 库连不上」波及玩家资产写入，而这条链路的全部价值只是观测。

**写入边界**（排障时要知道）：写库在专用线程上批量进行，队列满或库长期不可用就**丢弃并计数**，
绝不阻塞 actor 的周期上报线程。所以「GM 里少了一条扩容记录」有两种可能 —— 真没扩，
或落库被丢；后者会打限流 WARN（日志器线程名 `actor-permit-expansion-log`）。

配置键细节见 `docs/reference/user-guide/config-engine.md` §3.6，表结构见 `docs/reference/database/platform-gm.md` §4.6d。

### 4.7 可选模块的 XML 键（`msConfig.xml`，2026-12-12）

不写任何 `-D` 时，这些键替代对应的属性（显式 `-D` 永远优先）。默认全部注释掉 = 不启用：

| XML 键 | 替代的 `-D` | 说明 |
|---|---|---|
| `ItemStoreConfigPath` | `com.zyd.game.itemStoreConfigPath` | 指向物品库 properties 文件 |
| `MailStoreConfigPath` | `com.zyd.game.mailStoreConfigPath` | 指向邮箱库 properties 文件 |
| `PeerServiceListenPort` | `com.zyd.game.peer.serviceConfigPath` 里的 `listenPort` | 互调服务端监听端口（0 = 系统分配） |
| `PeerUserCallPeers` / `PeerUserCallDeadlineMs` / `PeerUserCallToken` | `com.zyd.game.peer.userCallConfigPath` | 按用户投递的兜底候选 / 超时 / 口令 |
| `PeerReloadBroadcastPeers` / `PeerReloadBroadcastDeadlineMs` / `PeerReloadBroadcastToken` | `com.zyd.game.peer.reloadBroadcastConfigPath` | 配置刷新广播 |
| `PermitExpansionLogEnabled`（+ `PermitExpansionLogUrl` / `User` / `Password` / `NodeId`） | `com.zyd.game.permitExpansionLogConfigPath` | 扩容落库；`url` 缺省按 `Resource_URL` 推导 `platform_gm` |

写法示例：

```xml
<KeyValueBatch>
  <PeerServiceListenPort>60210</PeerServiceListenPort>
  <PeerUserCallDeadlineMs>2000</PeerUserCallDeadlineMs>
  <PermitExpansionLogEnabled>true</PermitExpansionLogEnabled>
</KeyValueBatch>
```

**不启用就不写**：这些键都没有默认值，缺键 = 模块不启用（与「不配 = 不提供」的既有口径一致）。
配了就必须有效：值非法会让对应模块在启动期失败并指名键名。

### 4.8 Prometheus 指标出口（可选，2026-12-17）

主服可以直接被 Prometheus 抓取，**不是** Spring Boot Actuator：进程内置一个只服务
`GET /metrics` 的 JDK HTTP 服务，输出 Prometheus 文本（Micrometer 1.18.0 +
`micrometer-registry-prometheus`）。

默认**关闭**。两种等价配置方式（`-D` 优先于 XML）：

| 配置 | `-D` | `msConfig.xml` 键 |
|---|---|---|
| 端口（必填才启用；`0` = 系统分配，仅测试） | `com.zyd.game.metrics.port` | `MetricsPort` |
| 绑定地址（默认 `127.0.0.1`） | `com.zyd.game.metrics.bindAddress` | `MetricsBindAddress` |
| 发布组标签（可选，空 = 不输出；`[A-Za-z0-9_.-]{1,32}`） | `com.zyd.game.metrics.releaseGroup` | `MetricsReleaseGroup` |

XML 示例：

```xml
<KeyValueBatch>
  <MetricsPort>9100</MetricsPort>
  <!-- 只在需要跨机抓取时改成内网地址，并用防火墙限定来源 -->
  <MetricsBindAddress>127.0.0.1</MetricsBindAddress>
  <!-- M3：进程组发布组标签；默认不配 = 不输出 release_group，保持旧 series 不变 -->
  <MetricsReleaseGroup>canary-a</MetricsReleaseGroup>
</KeyValueBatch>
```

`release_group` 说明（M3 §4.2）：配置后该进程导出的全部指标（业务指标 + JVM 指标）都带
`release_group="<组名>"`；组名非法会在启动期失败并指名配置项。该值在启动时固定，同进程换组需重启。
生产部署优先在 Prometheus 抓取侧标签（`deploy/monitoring/targets/game-server.yml`）声明
`release_group`；若进程侧与抓取侧同时配置，Prometheus 以抓取侧为准（进程侧会重命名为
`exported_release_group`），因此两处应保持一致。

启动成功日志：

```
<MetricsRuntime> Prometheus 指标出口已启动：http://127.0.0.1:9100/metrics（release_group=canary-a，抓取前自动同步自有计数序列）
```

抓取示例：

```powershell
Invoke-WebRequest -UseBasicParsing http://127.0.0.1:9100/metrics
```

**安全红线**：该端点没有鉴权，会暴露在线会话、调度作业、RPC 方法与内部配置刷新情况。
默认只绑回环地址；跨机抓取时绑**内网网卡**，用安全组/防火墙只允许 Prometheus 来源，
**绝不能直接暴露公网**。同一台机器多开主服时，每个进程必须用不同端口。

主要指标（完整命名以代码 `monitor/LegacySeriesBridge.java` 与
`MicrometerEngineMetrics.java` 为准）：

| 指标 | 用途 |
|---|---|
| `game_engine_sessions_active` | 当前活跃会话（Gauge；持续为负说明开关路径不平衡） |
| `game_engine_inbound_frames_total{msg_type}` / `..._bytes_total` | 入站帧与流量 |
| `game_engine_request_duration_seconds{msg_type,success}` | 请求分发耗时（count/sum，不含异步业务执行） |
| `game_engine_requests_rejected_total` | 背压拒绝；非 0 先查会话邮箱额度与下游变慢 |
| `game_engine_compressed_frames_total{result}` | 压缩帧接受/拒绝；拒绝非 0 说明对端实现有问题 |
| `game_engine_cleartext_cmdpb_requests_total` | 未压缩 CmdPb 请求，用于看客户端升级率 |
| `game_scheduler_submitted_total{job}` / `..._finished_total` | 各作业提交/完成速率与堆积 |
| `game_scheduler_running_seconds_total` / `..._async_delay_seconds_total` | 调度耗时与异步延迟 |
| `game_rpc_calls_total{service,method}` / `game_rpc_call_failures_total{status}` | 跨进程调用量与失败状态码 |
| `game_config_reload_rounds_total{cache}` | 配置刷新轮数；长期不涨 = 周期任务停了 |
| `game_config_reload_failures_total{cache}` | 配置刷新累计失败（直接读缓存） |
| `jvm_memory_used_bytes` / `jvm_gc_*` / `jvm_threads_live_threads` | JVM 标准指标 |

**怎么确认不是「端点活着但没数据」**：登录/心跳后 `game_engine_inbound_frames_total`
与 `game_engine_request_duration_seconds_count` 应增长；`reload_config` 后
`game_config_reload_rounds_total{cache="common"}` 应增加。GM `print_info` 的
`counters.*` / `rpc.*` 行保持原样，可与 Prometheus 读数交叉核对。

Prometheus 抓取配置示例（每台主服一个 target）：

```yaml
scrape_configs:
  - job_name: game-server
    metrics_path: /metrics
    static_configs:
      - targets: ["10.0.0.11:9100", "10.0.0.12:9100"]
```

本次只交付端点与指标；Grafana 看板、告警规则与服务发现属于后续部署工作。

**部署侧配置（2026-12-18 已落地一部分）**：仓库根的 `deploy/monitoring/` 提供了 Prometheus 抓取配置、
主服告警规则、Alertmanager 路由与 Grafana 总览看板，`docker-compose.yml` 里是 `monitoring` profile
（`docker compose --profile monitoring up -d`）。**仍未做**：真实的通知渠道、服务发现（静态 target 起步）、
生产环境的 Prometheus/Grafana 部署。说明与告警口径见 `deploy/monitoring/README.md`。
