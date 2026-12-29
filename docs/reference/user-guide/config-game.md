# 使用手册 §3.5–§3.5b、§3.7：内容表配置、运营参数、actor 运行时与玩家邮箱

> **来源（2026-12-29 重组）**：原 `docs/reference/user-guide.md` §3.5、§3.5a、§3.5b、§3.7，正文原样迁移，小节号沿用。
> 入口与目录见 `docs/reference/user-guide.md`。

### 3.5 游戏服的内容表配置（来源可配：`configSource`）

`mainserver` 的货币、材料等配置由 **Luban** 生成「内容表产物」，启动时装载一次 ——
与上面引擎的 5 个 yaml 无关。Luban 工程在 `game-platform/export/luban/`。

**来源有两种，默认从库读**（2026-12-08）：

| 来源 | 怎么开 | 说明 |
|---|---|---|
| **`db`（默认）** | 什么都不写，或 `-Dcom.zyd.game.configSource=db` | 启动时读 `platform_config.config_snapshot` 里该环境的**生效快照**（GM 上传并切换的那一份），解包到本地缓存后装载 |
| `file` | `-Dcom.zyd.game.configSource=file` + `-Dcom.zyd.game.configDir=<目录>` | 读本地目录（`item_tb*.json` + `manifest.jsonl`） |

**优先级**：显式 `configSource` > 只写了 `configDir`（视为 `file`）> 默认 `db`。

**本地开发零参数**（2026-12-11）：`db` 模式的快照库连接由 `msWorkspaceConfig.xml` 的
`Resource_URL` 推导（同实例、库名换成 `platform_config`），账号/口令沿用 `Resource_*`，
环境名取该文件的 `Config_Env`（内置配置为 `dev`）。所以 IDE 里直接启动即可，不必加任何 `-D`。

| 项 | 内容 |
|---|---|
| 从库读需要的属性 | 默认自动推导；要连**别的实例/环境**时用 `-Dcom.zyd.game.configEnv=dev|test|prod`、`-Dcom.zyd.game.configSnapshotJdbcUrl/User/Password` 覆盖；缓存目录 `-Dcom.zyd.game.configSnapshotCacheDir`（默认 `%USERPROFILE%\.game-platform\config-cache`，与启动目录无关） |
| 目录内容（`file` 模式） | `item_tb<表名>.json` + `manifest.jsonl`（sha256 + 字节数），必须一起部署；当前是 `item_tbcurrency.json`（188 行）+ `item_tbstuff.json`（15 行） |
| 产物从哪来 | `game-platform/export/luban/` 的 Excel → `LubanExportMain` 导出（见 `export/luban/README.md`） |
| 配了但不对 | 启动失败并指名**缺哪个属性 / 文件 / 期望与实际哈希 / 缺哪张表 / 业务规则第几条**（不跳过坏行；**不静默退回文件**） |
| 判据（库模式） | `<ConfigTablesInitial> 已从库装载内容表（snapshot=xxxxxxxxxxxx，currency 188 行、stuff 15 行，快照 <64位>，缓存 …）` |
| 判据（文件模式） | `<ConfigTablesInitial> 已装载内容表（snapshot=…，目录 …）` |
| 热更（库模式） | GM 页面「内容表」→ 上传 → **切换生效并通知**（GM 调对端的 `reload.config`，带 `tablesSnapshotId`） |
| 热更（文件模式） | 管理命令 `reload_tables <目录或 zip> [persist]`；`check` 只校验。详见 §4.2 |

**热更语义是「换一份快照」**：两条路径都先校验整份产物（哈希 + 字段 + 跨表规则），
通过后才原子替换内存里的表；任何一步失败都**保留旧配置**。

> **热更边界（2026-12-10 明确）**：内容表热更目前只覆盖**清单里列出的表**
> （当前 `currency` / `stuff` 两张，在 `manifest.jsonl` 里），其余策划配置还没纳入内容表产物
> —— 改它们仍要发版。而且它只对**按库加载的进程**生效（`configSource=db`，默认）；
> `configSource=file` 的进程收到 `reload.config` 带 `tablesSnapshotId` 会明确回
> `UNSUPPORTED_TABLES`，那条路径要在目标服执行 `reload_tables <目录> persist`。
> GM 上传应答与页面顶部横幅都会把这条边界写出来（`scopeNote`），
> 免得把「上传成功」读成「所有策划配置都热更了」。

> **升级提示**：默认改成 `db` 之后，已有部署如果只靠 `-Dcom.zyd.game.configDir` 读文件，
> 行为不变（`configDir` 隐含 `file`）。既没配 `configDir` 也没配快照库的进程会**启动失败并指名缺哪个键**
> —— 这是有意的：不能静默退回「不加载配置」。

装载后这两张表就是**物品定义的来源**：货币的「物品上限」→ 持有上限（0 或没配 = 不限）；
材料没有持有上限列（它的「堆叠上限」是背包格子怎么装），所以按不限处理。
物品**写**服务还要另配物品库（`-Dcom.zyd.game.itemStoreConfigPath`，或在 `msConfig.xml` 配
`ItemStoreConfigPath`；生产固定按区号前缀落 `user_z<originZoneId>`，`url` 可省）。
**`routingMode` 与 `dbGroup` 都已退出**（2026-12-12 / 2026-12-04）：配了会在启动期失败
（静默忽略会让部署方以为还在按旧模式分片）。
两者都在才装配，
缺哪个启动日志会写「物品写服务不可用：缺什么」。装配成功后互调操作 `user.item.grant` 才登记
（命令身份由调用方生成并携带，服务端只校验与判重）；没装配时该操作不存在，
对端拿到的是 `UNSUPPORTED` 而不是「被业务拒绝」。
装配后余额走**快照**（缓存权威：读与写都只碰缓存，定时把整行绝对值写回库），
命令记录与流水走**只追加日志**（入队后批量写、靠唯一键幂等）。按间隔批量刷库 ——
**进程崩溃会丢「间隔 + 节拍」内的余额变更**（默认 1.2 秒）；
**正常关服不会丢**：关服时在 8 秒预算内反复重试排空，仍不行就把内存里的待落库内容落盘到工作目录的
`item-flush-spill.jsonl`，下次启动自动补写（补写成功才删文件）。
日志队列满（库长时间不可用）时溢出到本地 outbox：`-Dcom.zyd.game.itemOutboxDir`
（默认工作目录下的 `item-outbox`），库恢复后自动回放、成功一段删一段 ——
它必须放在本地持久卷上（容器重建会丢、不要放 NFS 共享）。写模式、落库顺序
（快照 → 命令记录 → 流水）与「哪些表能延迟刷」见 `docs/reference/storage-modes.md`。

刷库节奏是通用抽象（`misc.writebehind`）：固定 200ms 节拍 + 每个模块自己的间隔
（运营参数 **`<模块>.flushIntervalMs`**，物品是 `item.flushIntervalMs`，默认 1000、允许 200~10000 毫秒），
**可热改**：改库后最多 30 秒、或在目标服敲 `reload_config` 立刻生效，不用重启。
新增模块只需实现 `FlushTarget`，节奏、失败告警、关服兜底都是共享的。
细节、日志口径与 `print_info` 的 `flush:` 行见 `mainserver/docs/own-engine-deployment.md`。

**崩溃窗口只读对账（离线 CLI，2026-11-30 新增）**：异常崩溃或巡检时比对 GM 库的 `gm_item_command` 与游戏服的 `user_item_command`/`user_item_ledger`，只读不改库，报告落盘为 `reconcile.tsv` + `summary.txt`（退出码 `0`=全部对齐、`1`=发现缺失/未决/异常、`2`=参数或连接错误）：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <misc+data-support+驱动 classpath> `
  com.zyd.game.misc.item.reconcile.ItemCrashWindowReconcileMain `
  --gm-db=gm-db.properties `
  --item-db=item-db.properties `
  --window-minutes=60 `
  --out=reconcile-out
```

（也支持 `--since-ms=<ms> --until-ms=<ms>` 显式指定闭区间时间戳；只允许对 `retrySafeWithSameId=true` 的命令按**原 `commandId`** 重试，对 `ANOMALY_LEDGER_WITHOUT_COMMAND` / `MISMATCH_*` 严禁盲目重试。）

**它查不出的一件事：崩溃后的重复发放（2026-12-11 裁决口径）**。判重依据 `user_item_command`
走「只追加 + 定时刷库」，刷库前进程崩溃会丢掉那一段判重依据。崩溃后同一个 `commandId` 重放
**不撞唯一键、也不留冲突记录** —— 所以对账 CLI 结构上**发现不了**这类重复：它比对的是
「有命令但没结果」那类缺失 / 未决 / 异常，而重复发放的表现恰恰是「处处对得上，只是余额多了」。
因此：

- **非正常停机之后**（OOM、`kill -9`、断电，而不是正常 `stop`）在对该服恢复发放之前，
  必须做一次人工比对：按 `commandId` / 时间窗把业务侧记录（工单、`gm_item_command` 的受理时刻与操作员）
  与 `user_item` 当前余额逐条对齐，差额就是疑似重复发放的累计量，把它写进事故记录；
- **客服补发前先比对余额与业务记录**：玩家报「没收到」时，先看 `user_item` 余额是否已到位
  （读值已含在途变更），再看 `user_item_command` 里有没有该 `commandId`。两者都在 ⇒ **不补发**，
  改查客户端 / 邮件领取路径；只有「记录有、余额没到」才补发；
- 补发**沿用原 `commandId`**（能重试的走 `/retry`），绝不新开 id —— 新 id 会把重复发放变成
  两笔各自合法的账，事后无法区分是有意补发还是崩溃重放。

正常 `stop` 关服会走关服兜底刷库，不产生这个窗口。**「重启」和「崩溃」必须分开对待**，
是本步骤的前提：把两者混为一谈，就等于默认「重启一定丢判重依据」，会对正常运维做无谓的比对。

产物怎么生成、为什么只校验业务需要的字段，见
`mainserver/docs/own-engine-deployment/option-flags-content.md` §4.4 与 `docs/reference/config-strategy/editing.md` §8.2。

**邮件保留清理（离线 CLI，2026-12-02 新增）**：`user_mail` 里过期很久的邮件由运维按保留期清理。
默认是 **dry-run**（只统计、不删任何行），确认后加 `--apply`；给 `--archive-dir` 时
会把待删行先写成 TSV 再删（崩在中间也不会「行没了、记录也没有」）。
只删「到期时刻 <= 现在 − 保留天数」的行，保留天数必须 >= 1。
**要逐分片库跑**（`user_mail` 在 `user_z<originZoneId>` 里，`--db` 一次只连一个库）：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <misc+data-support+驱动 classpath> `
  com.zyd.game.misc.mail.retention.MailRetentionMain `
  --db=mail-db.properties `
  --older-than-days=30 `
  --archive-dir=mail-archive `
  --apply
```

（`--limit` 控制每批条数，默认 1000；`--user-id` 只清某个用户；`--now-ms` 用于演练/复现。
退出码 `0`=成功（删 0 行也是成功）、`2`=参数/配置/执行错误。已有库要先补
`Idx_Expire (ExpireAtMs)` 索引，步骤见 `docs/reference/database/user-shard-mail.md` §4.6g。
classpath 里没有 SLF4J 绑定时会打印一条 `No SLF4J providers were found` 的 NOP 警告，不影响结果。）

**物品命令记录保留清理（离线 CLI，2026-12-13 新增）**：`user_item_command` 是判重的唯一依据，
过保留期的行由运维清理。**保留天数必须覆盖允许的重试/离线恢复窗口**
（见 `reliable-delivery-design-2026-11-24.md` §3.3）：记录一删，旧命令就会被当成新命令重复执行。
默认 **dry-run**，确认后加 `--apply`；给 `--archive-dir` 时先写 TSV 再删。
只删「受理时刻 <= 现在 − 保留天数」的行，保留天数必须 >= 1。**逐分片库跑**：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <misc+data-support+驱动 classpath> `
  com.zyd.game.misc.item.retention.ItemCommandRetentionMain `
  --db=item-db.properties `
  --older-than-days=30 `
  --archive-dir=item-command-archive `
  --apply
```

（参数与退出码约定同邮件清理；已有库要先补 `Idx_Created (CreatedAtMs)` 索引，
否则每批 DELETE 都要扫全表。）

### 3.5a 运营参数（B 层：进库、可不发版改）

内容表（3.5）随发布包走文件；**运营参数走数据库**，因为它们要「不发版也能改」
（活动开关、概率、上限这类）。两者的**唯一真相都是 Excel**，区别只在投递方式。

**1）维护与导出快照**

工作簿：`game-platform/export/param/运营参数表.xlsx`（列：`表` / `键` / `值` / `说明`）。
「表」是逻辑表名（如 `activity`），「键」表内唯一；按**列名**定位，插列不会错位。

```powershell
java -cp "tools\config-export\target\classes;<依赖>" com.zyd.game.config.export.ParamSnapshotMain `
     --xlsx="export\param\运营参数表.xlsx" --out="export\param\params.jsonl"
```

产物 `params.jsonl` 按 `(表, 键)` 升序，**两次导出逐字节相同**（便于 diff）。
`--check` 只校验不写文件。

**2）生成增量 SQL（不直连库）**

```powershell
java -cp "<同上>" com.zyd.game.config.export.ParamPublishMain `
     --env=dev --version=<批次号> --current="export\param\params.jsonl" `
     --previous=<上一次的快照，可选> --overrides=<GM 覆盖快照，可选> `
     --out="out\param-publish.sql"
```

只写变化行。执行：`mysql --database=platform_config < out\param-publish.sql`。

> **2026-12-10 起运营参数的载体是 `app_config` 单表**（`Scope='BIZ'`，没有覆盖层），
> 分层与边界见 `docs/reference/config-strategy/ops-params.md` §9.3、表结构见 `docs/reference/database/platform-config.md` §4.6j。
> 导出侧工具（`ParamPublishMain`）**目前仍按旧表生成 SQL**；切表之前新部署请改用
> GM 的通用配置接口（下一条）。旧流程保留在下面，作为现状记录。

**3）不重启改单个值**

由 GM 的通用配置接口直接改 `app_config` 里的一行（`PUT /api/gm/app-config/{scope}/{group}/{key}`，
白名单 `gm.app-config.writable-keys`；**空 = 一个都不许改**）。游戏服按 `Scope` 决定生效方式：
`BIZ` 30 秒周期刷新（版本行变了才拉全量）+ 发布后通知即时生效；`ENV` 启动期读，
标了 `restartRequired` 的键改了要重启。白名单之外的键 GM 改不了 —— 「哪些能热改」是策划的决定。

**没有覆盖层了**：GM 改的就是生效值，不再是「改一个优先读的覆盖」。要回退就再改一次值，
每次改动都在 `app_config_publish` 留一行（谁 / 为什么 / 哪一批）。
删掉 `config_override` 的理由：同一个键会有「新旧两条覆盖靠时间分辨」的问题，
出事时第一反应是查时间而不是查人；而且「这一行为什么是这个值」要靠列的组合去猜。
活动自己的运行参数（一活动多张宽表）不走这里，走 `/api/gm/table-reload` 整表替换。

**4）一键发布（GM 读文件 → 写 base → 通知服务器刷新，2026-12-09 加）**

上面第 2 步是「生成 SQL 再人工执行」；救火时更常用的是让 GM 直接把**已经导出好的**
`params.jsonl` 推上去。接口与键见 §4.3 的「运营参数一键发布」。

与第 2 步的关系：**同一条语义、两个入口** —— 都只写变化行；
区别是 GM 这条会在同一个事务里写 `app_config_publish`（谁、从哪个文件、哪一批），
然后逐台调 `reload.config`（`params=true`）让游戏服立刻重读参数。
默认 **dry-run**：先看差量与被覆盖遮蔽的键，确认后再发一次 `dryRun=false`。

### 3.5b actor 运行时配置（`actor/actor_runtime.xml`，随包发布）

文件在 classpath 的 `actor/actor_runtime.xml`（`actor-pool` 为 `actor-pool/actor_runtime.xml`），
**启动时加载一次、运行期只读**；结构错误或语义非法都**直接启动失败**（不静默兜底）。

- **模块自带默认值 + 消费方覆盖**（2026-12-10 变更）：`actor-virtual` / `actor-pool` 在各自
  `src/main/resources` 下自带一份合法默认值（不含 `<Type>`）；业务模块（如 `engine` / `crossserver`）
  在自己的 `src/main/resources` 放同名文件即可覆盖。
- **哪份生效看启动日志**：加载前会枚举 classpath 上全部副本 —— 1 份打 INFO
  （`<ActorRuntimeConfig> config source: <url>`），多于 1 份打 WARN 并列出全部 URL（第一份生效，其余被遮蔽）。

```xml
<ActorRuntimeConfig>
    <Common readyQueueCapacity="65536"/>
    <Lane name="CRITICAL"    window="64"       maxMessagesPerSchedule="24" mailboxCapacity="4096"/>
    <Lane name="NORMAL"      windowFactor="32" maxMessagesPerSchedule="24"/>
    <Lane name="BEST_EFFORT" window="32"       maxMessagesPerSchedule="12"/>
    <!-- 只给实测热点声明类型级 cap；不写 = 共享该 lane 的窗口（新增 actor 类型零配置） -->
    <!-- <Type name="sworn_team" cap="64"/> -->
</ActorRuntimeConfig>
```

| 节点 | 允许的属性（白名单；写别的属性启动失败） | 说明 |
|---|---|---|
| `<Common>` | `readyQueueCapacity` | 跨 lane 待调度队列的背压闸门（默认 65536） |
| `<Lane>` | `name` / `window` / `windowFactor` / `maxMessagesPerSchedule` / `mailboxCapacity` / `lifecycle` | 每个执行资源档位一条。**必须与代码里登记的 lane 一一对应**（少一条 = 该 lane 窗口 0、消息永久阻塞；多一条 = 白占一个调度器），且 `window` 与 `windowFactor` **恰好写一个** |
| `<Type>` | `name` / `cap` | 只给实测热点；同一 lane 上 `Σ(显式 cap) ≤ 该 lane 的窗口`，超了在登记期失败并列出每个类型的 cap。**代码构造器显式 cap 优先于这里的配置**，两者不同会打 WARN；代码和 XML 都没给 cap 的类型共享 lane，不参与求和 |

> 注：`actor-pool`（线程池版）的 `<Common>` 还接受 `sharedWorkerPoolSize` / `sharedWorkerQueueCapacity`（共享工作池）；
> 游戏服使用的 `actor-virtual` 只有 `readyQueueCapacity` 一个属性。

**lane 语义由代码决定，配置只给容量（2026-12-10 开放下游扩展）**：

- `<Type>` 只有 `name` / `cap` 两个属性，没有 `lane`；lane 只能在代码里（`ActorTypeEntry` 构造器）声明 ——
  写 `lane="..."` 会按未知属性启动失败。
- 除了内置的 `CRITICAL` / `NORMAL` / `BEST_EFFORT`，应用可以追加自己的 lane（三件套缺一不可）：
  1. 在入口类静态初始化块里调用 `ActorLane.define("MAIL", LanePolicy.normal())`（必须早于任何 `Actor*` 类触发配置加载，
     否则登记表已冻结会直接抛异常；名字必须 `[A-Z][A-Z0-9_]*` 且 ≤ 16 字符，受审计表 `Profile VARCHAR(16)` 约束）；
  2. 在 `actor_runtime.xml` 里补一段 `<Lane name="MAIL" window="..."/>`；
  3. 声明 `ActorTypeEntry` 时传入该 `ActorLane` 常量。
  lane 的可丢性语义写在 `LanePolicy` 里（`critical()` / `normal()` / `bestEffort()` / `of(...)`），配置不能改。

**随包默认取值**（`actor-virtual` 与 `engine` 的 `src/main/resources/actor/actor_runtime.xml`）：

| lane | 窗口来源 | 12 核时的窗口 | 用在哪 |
|---|---|---|---|
| `CRITICAL` | `window=64`（固定值） | 64 | 关键路径（登录/会话），不随部署机变化 |
| `NORMAL` | `windowFactor=32` | 384 | 常规业务，大机器自动放大 |
| `BEST_EFFORT` | `window=32`（固定值） | 32 | 可丢/可重建：小窗口 + 快丢 |

- 窗口公式：写 `window` 逐字生效；写 `windowFactor` 则 **窗口 = 核数 × 倍数**（倍数 < 1 启动失败），没有额外的隐藏下界。
- `<Type name>` 必须对应已登记的 actorType：引擎在命令链与扩展入口全部登记完成后严格校验，未匹配项会使启动失败并走回滚，而不是只打 WARN。
- 启动日志有一行 `<ActorRuntimeFactory> window resolved, autoSized=…, windowFactor=…, resolved=N`
  ——「配置里写的」与「实际生效的」同源，怀疑窗口没生效先搜这一行。
- 时间片 / 邮箱容量 / 生命周期等参数的语义见 `actor-virtual` 的 `actor-key-rules.md`；
  设计依据与窗口实测见 `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`。

### 3.7 玩家邮箱（`com.zyd.game.mailStoreConfigPath`，可选）

奖励邮件的**读侧**在游戏服。2026-12-13 起两条发送通道并存：

- **指定少量玩家**：GM 直接调用 mainserver `user.mail.send`，不写 outbox；请求必须带稳定
  `requestKey` 和绝对 `expireAtMs`。超时/断连返回逐人 `UNKNOWN`，可能已经投递，重试必须沿用原键、
  原内容和原过期时间，不能换键。
- **多节点**：GM 只配一个 `gm.item.peer.host:port` 入口。入口进程自己承载该玩家（本机
  `UserDbRouteTable` 能查到库别名）时本地投递；否则由 `PeerMailSendForwarder` 按
  `ZoneUserCallRouter`（`userId → 区号 → 单元 → nodeId → peerHostPort`）把原请求转发到归属节点。
  路由解析失败回 `REJECTED`（如 `NO_ROUTE`）；转发传输失败或归属节点执行失败回 `FAILED`，
  GM 记为 `UNKNOWN` 并按原 `requestKey` 重试（`sourceCommandId` 持久判重）。未配本进程节点 id
  时不做转发，退化为仅本地投递。
- **全服/原始区/合服单元**：只在 `platform_gm.mail_broadcast` 保存一份模板和冻结区集合，
  不按玩家复制；玩家已读/领取才懒写 `mail_broadcast_state`。
- **历史 outbox**：`user_mail_outbox` + `MailOutboxDeliverMain` 只承接升级前的 PENDING 行。

玩家点「领取」时才真正把物品加进库存。
**默认不配 = 玩家侧邮箱不可用**，三条命令都回 `status=mailDisabled`（不是「命令不存在」，那看起来像配置错误）。

| 项 | 内容 |
|---|---|
| 系统属性 | `-Dcom.zyd.game.mailStoreConfigPath=<文件>`，或 `msConfig.xml` 的 `MailStoreConfigPath`；**不设 = 不启用邮箱** |
| 文件内容 | 生产固定按区号前缀落 `user_z<originZoneId>`，`url` 可省（路由与实例地址来自资源库）；单库（测试）模式 `url` 必填。`user` / `password` / `driver` 可选（与物品库同一份解析口径）；配了但文件不存在、缺 `url`（单库）、写了已退出的 `routingMode` = **启动失败** |
| 还要什么 | 物品写服务必须可用（物品库 `-Dcom.zyd.game.itemStoreConfigPath` + JSONL 配置）——领取要发物品，缺它邮箱装配不上，启动日志写原因 |
| 判据 | 启动日志 `<MailboxExtension> 邮箱已启用（玩家侧 cmd 90_2_0 / 90_2_1 / 90_2_2 …）` |

**历史 outbox 投递（仅升级前积压）**：由离线 CLI 按 `userId → 原始区号 → user_z*`
落到分片，默认 **dry-run**（不写任何一行）：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <ops-toolkit classpath> `
  com.zyd.game.gameserver.ops.mail.MailOutboxDeliverMain `
  --gm-db=gm-db.properties `
  --resource-db=resource-db.properties `
  --apply
```

| 参数 | 说明 |
|---|---|
| `--gm-db` | `platform_gm` 连接配置（outbox） |
| `--resource-db` | 资源库连接配置（`zoneconfig` / `logicdbsource` / `physicaldbsource`） |
| `--limit` | 每轮上限，默认 200 |
| `--mailbox-limit` | 每人邮件总数上限，默认 500。**超了按发送时间最早删「附件已领取 / 无附件」的邮件**；未领取的附件邮件不删（全是这类时超过上限也照旧保存） |
| `--shard-driver` | 分片驱动类名；缺省取 `--resource-db` 的 `driver`（含 `mariadb` 用 `jdbc:mariadb:`，否则 `jdbc:mysql:` + `permitMysqlScheme=true`） |
| `--apply` | 真正执行；缺省 dry-run |
| `--now-ms` | 覆盖当前时刻（演练 / 复现） |

退出码 `0`=成功（含 dry-run）/ `2`=参数或配置错误 / `1`=执行失败，或 `--apply` 时本轮产生了永久失败
（投递前已过期 / 收件人 id 解不出区号）。**永久失败不会自己好**：需要人工处理
（确认收件人 id / 延长过期时间后重发）。邮箱超上限**不是**失败：投递成功后按上限懒删除，
删不动（全是未领取的附件邮件）也照旧保存。连接或 SQL 报错只算「待重试」，行保持
`PENDING`，下一轮自动再试。

**为什么是离线 CLI**：投递要同时连 GM 库与全部玩家分片。放进游戏服等于游戏服持有 GM 证据库连接；
放进 GM 进程等于 GM 持有全部分片凭据。做成「运维显式跑一次」的进程，凭据只在这次执行期间存在。

**客户端契约**（定义在 `game-platform/proto/com/zyd/game/gameserver/user/mail/mail.proto`，`.ds` 与映射表同目录）：

| cmd | 上行 | 下行 | 说明 |
|---|---|---|---|
| `90_2_0` | `MailListRequest{limit}` | `MailListResponse{mails,unclaimed,status}` | 返回未撤回、未过期的邮件（已领取的仍返回）；`limit<=0` 用服务端默认 50 |
| `90_2_1` | `MailReadRequest{mailIds}` | `MailReadResponse{updated,unclaimed,status}` | 只记**首次**已读时间，重复标记幂等 |
| `90_2_2` | `MailClaimRequest{mailId}` | `MailClaimResponse{outcome,granted,status}` | `outcome` ∈ `CLAIMED` / `NOT_CLAIMABLE` / `NOT_FOUND` / `GRANT_REJECTED` |

`MailEntry.mailId` 对普通邮件为正数，对广播为负数 `-broadcastId`；客户端必须按有符号 64 位整数
原样回传，不能拒绝负数或按无符号数解析。广播的 `IncludeFuture=false` 时只对创建时已注册角色可见；
`TERMINATED` 只停止新领取，不追回已领物品。广播模板库故障会在列表 `status` 中带
`mailBroadcastUnavailable`，此时普通邮件仍返回，不能把该状态误解为“没有全服邮件”。

三条都要在**登录后**（会话已验证）才有效。领取（普通与广播）在用户串行上下文中执行，
与 GM 物品写共用同一道闸门；列表/已读在会话 lane 上执行。

**领取的两种崩溃窗口**：服务端是「先发物品、后标记已领取」。反过来（先标记）在标记成功、
发放前崩溃会变成「邮件显示已领、物品从没到账」且**不可自愈**；现在这个顺序下重试会被
`user_item_command` 的 `mail:<userId>:<mailId>` 判重挡掉，物品不会重复、结果自愈。
代价：极端情况下玩家会看到一次「CLAIMED 但 granted 为空」（物品早已到账），这是正确行为。

GM 侧的发信/撤回/查询接口见 `gm/README.md`（`/api/gm/mails`，默认关闭）。
表结构、三条时间戳（已读 / 已领取 / 已撤回）为什么独立、以及清理口径见
`docs/reference/database/user-shard-mail.md` §4.6g。

---
