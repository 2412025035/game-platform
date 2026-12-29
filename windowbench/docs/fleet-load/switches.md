# windowbench 文档 §二·九–§二·十：舰队压测开关与包结构

> **来源（2026-12-29 重组）**：原 `windowbench/docs/02-fleet-load.md` §二·九–§二·十，正文原样迁移，小节号沿用。
> 入口与目录见 `windowbench/docs/02-fleet-load.md`。

## 二·九、舰队压测的关键开关与环境天花板

**为什么单列一节**：实测下来，"看起来是服务端到顶"的原因里，大部分其实是这几个开关没配对或环境
天花板在生效。先看总表，再按需读下面每一条。

| 开关 / 事实 | 解决什么 | 代价 / 陷阱 | 判据 |
|---|---|---|---|
| `--accountPool` + `--accountCooldownMs` + `--provision` | 账号复用（不再每轮造新号） | 账号可能带一次性/残留状态；池文件要预先补号 | 取不到号 → 报告里"取不到账号" |
| `--maxConcurrentLogins` + `--loginRetryCooldownMs` | 登录风暴（同时大量建连/登录） | 换来单次登录延迟；重试冷却不足会自我顶号 | 登录失败率 / 10 秒内登录数 |
| `--stagger` | 登录错峰的起点间隔 | 只控起点，不控在途并发 | 实测爬坡时间与峰值在线 |
| `--rampUp` | 把登录爬坡与稳态承载分开出数 | 口径变化，跨轮次比较前必须对齐 | 报告里"稳态起点在线 x/y" |
| `TCPMaxConnLimitPerIP` | **环境天花板，不是工具开关** | 超限完全静默（日志里一个字都没有） | 峰值在线"恰好"等于某个整数 |

### 一、账号池：三件不同的事，不要混成一句"错峰登录"

1. **固定号复用**：`--accountPool=<file>`（样本 `windowbench/accounts/pool.tsv`）。池是 **LRU 发放**，
   归还后要过 `--accountCooldownMs`（默认 30000ms）才能再发；`--provision=<n>` 只把池补足到 n 个号
   然后退出，不压测。
2. **登录在途闸门**：`--maxConcurrentLogins`（默认 8，0 = 不限）限的是"同时几个登录在途"；
   `--loginRetryCooldownMs`（默认 5000）避免登录超时后立刻重试把已登录上的号顶下线。
3. **登录错峰**：`--stagger` 是"每 N 毫秒放行一个玩家"。

**后果（会踩到的）**：

- **闸门换来单次登录延迟**：30 玩家 / 8 并发实测平均约 2.36s，这是设计代价。抬到 24 后吞吐明显
  提升（10 秒内登录数 69~72 → 103~123），但单次登录 p95 从约 3.4s 升到约 6.6s；
  请求超时是 10 秒，不建议再往上抬。只要单次登录延迟干净就保持 8。
- **登录超时重试可能顶号**：第一次其实已在服务端成功，立刻重试会回 `2006`；靠冷却期与账号池
  "同号不并发发放"共同消除。
- **账号可能带一次性状态**：任务/购买类操作每天或每轮次数有限、脚本建的队伍不退等，复用号会撞
  业务拒绝。报告里这类业务失败是"账号复用"的产物，读的时候不要当容量信号；关注目标路径是否需要
  每轮清理/一次性前置。
- **档间污染**：同一进程连跑 `--sweep` 会被上一档余波干扰（上一轮的会话还没清、账号还在冷却）。
  高玩家数档位推荐逐档独立进程，或档间加冷却；实测 35s 冷却通常够。
- **取号与归还并发**：`AccountPool` 用一把 `ReentrantLock` 串行化"选号 + 占用 + 落盘"，同一账号
  同一时刻只发给一个玩家；落盘失败直接抛错，不吞。

**证据**：`AccountPoolTest`、`PlayerFleetLoginStormTest`。

### 二、`--rampUp`：把"登录爬坡"与"稳态承载"分成两段出数

**触发条件**：任何一轮压测。缺省是 **auto = 登录错峰 × 玩家数**；显式 `--rampUp=0` 表示不分段。

**后果（不分段的代价）**：原口径"稳态窗口从进程启动起算"，登录慢的档位里窗口大部分时间在等人
上线 —— 吞吐只覆盖实际跑起来的那部分，读者却当成"全部玩家同时在线的吞吐"。

**做法**：

- ① 爬坡段 = 启动 → `--rampUp` 秒；② 稳态段 = 之后 `--duration` 秒，**期间继续登录的新人照常计入**；
- 报告按段读数：承载量看**稳态段**（吞吐、p50/p95/p99、超时/断连）；登录铺得开吗看**爬坡段** +
  稳态段的"起点在线"；这一轮算不算干净看**全程**口径；
- ⚠ 口径变了：跨轮次比较前必须先对齐是否分段与 `rampUp`；
- ⚠ auto 对大规模可能太短；报告会按本轮观测到的登录速率外推建议值
  （`rampUp × players / 起点在线`），不要用经验常数。

**已知边界效应（会看到，不是缺陷）**：稳态段可能出现"成功数 > 请求数"（实测差 2~3 条）。
`attempts` 与 `successes` 是两个独立 `LongAdder`，快照不是原子的——边界前发出、边界后收到的响应
会分别落进两段。全程口径不受影响，报告会就地说明。

**证据**：`FleetConfigTest`（`rampUpDefaultsToStaggerTimesPlayers` / `explicitZeroRampUpIsDistinguishableFromAuto` /
`negativeRampUpIsRejected`）、`FleetRunTest`（`throughputCountsOnlyTheSteadySegment` /
`loginSamplesSplitAcrossSegmentsWithoutLoss`）。

### 三、每轮节奏与并发形态

- `--think=<ms>` 是每轮脚本之间的间隔；容量上限测试填 0，不要用 sleep 假装业务延迟。
- `--threads=0`（默认）每个玩家一个虚拟线程；非 0 退回固定平台线程池，用于排除虚拟线程自身干扰。
- `--reconnect=true/false` 与 `--maxReconnectAttempts` 控制断连重试；断连/重连次数本身是关键指标。
- 单玩家请求密度只能靠**加玩家数**或在脚本/XML 里增加每轮请求数；串行客户端"重复整轮"不会提高
  单玩家密度（每轮耗时同步翻倍），且任何新增请求都应确认它确实进入目标处理路径（见 §二·六）。

### 四、`TCPMaxConnLimitPerIP`：一个**完全静默**的环境天花板

**触发条件**：压测端与游戏服同一个 IP（本机压测常见：两边都是 `127.0.0.1`）。

**后果**：服务端 `msConfig.xml` 的 `<TCPMaxConnLimitPerIP>` 生效时，info/error 日志里一个字都没有，
`denied=0`。现象是**峰值在线"恰好"卡在一个整数**（例如 100），加大 `--rampUp` 也不会变。
它会被误读成"服务端到顶"或"压测端到顶"。

**做法**：

- **判据**：峰值在线恰好等于某个整数、`denied=0`、error 日志 0 条 ⇒ 先查这条配置；
- 要放大规模只能放宽它（总上限 `TCPTotalMaxConnLimit` 需在范围内）并重启主服；
- ⚠ 这属于**测试环境临时放宽**：必须按 §六 备份/留底/还原，不能当生产建议；结论里写清
  "压测端与主服同 IP，因此放宽的是本机 IP 的上限"，并保留放宽前后同一档位的对比。

**顺带**：`WebSocketTransport.open()` 的建连与握手有 `loginTimeout` 上界；黑洞服务端会快速失败
而不是永久占住登录许可。回归用例 `WebSocketTransportTest#handshakeTimeoutFailsFastInsteadOfHangingForever`。

### 五、连接与目标地址

- `host` / `port` / `zoneId` 默认 `auto` 时从服务端配置与 resource 库解析（见 docs/01 §二·一·5）；
  显式值永远优先。独立压测机与游戏服分离时要三个值全显式给出，不依赖 `auto`。
- 压测机自身也是被测对象的一部分：虚拟线程调度、Netty 事件循环、直方图与计数都吃 CPU。
  测服务端上限时尽量分机；客户端指标看不到服务端余量，要同时看服务端观测。

---

## 二·十、包结构：分层与单向依赖

`com.zyd.game.windowbench.fleet` 按关注点分成三层，**依赖方向严格单向**：

> 每层的"定位 / 依赖方向 / 并发约定 / 边界"写在各自的 `package-info.java` 里
> （当前 10 个包全覆盖），由 `PackageDocumentationTest` 守着 —— 新增包忘了写包文档会直接失败。

| 包 | 放什么 | 允许依赖 |
|---|---|---|
| `fleet` | 引擎：`VirtualPlayer` / `PlayerFleet` / `FleetConfig` / `FleetMetrics` / `FleetRun` / `CapacityReport` / `AccountPool` / `ZoneResolver` / `Scripts`（只有表）/ `PlayerScript`（接口） | **不认识任何具体业务与脚本**，只依赖本包 |
| `fleet.script` | 内置脚本（目前只有 `idle`）+ 注册入口 `BuiltinScripts.install()` | `fleet` |
| `fleet.cmd` | 通用编排原语（XML 标签 → 通用动作）与 `CommandScenario` | `fleet` |

**为什么要拆**：引擎侧一旦"认识某个具体脚本/业务常量"，加一个脚本就要动引擎，而且"这一轮压的是什么"
在引擎里不再可见。拆完之后：加脚本 = 加一个实现 + 一行 `Scripts.register`，加原语 = 加一个 `Command`
实现 + 一行 `CommandRegistry.register`，业务协议由使用方实现 `PlayerScript` 或适配器接入。

### 一、三条必须守住的规则（破了就出包级循环）

1. **`fleet` 不得引用 `fleet.script` / `fleet.cmd`**（连 javadoc 的 link 标签也不要）。
   所以 `FleetConfig` 的默认脚本名是<b>字面量</b> {@code "idle"}，而 `Scripts` 里
   <b>没有</b> `Scripts.IDLE` 这类常量。
2. **`fleet.script` / `fleet.cmd` 不得引用 `cli` / `scenario` / `load` 等上层**。
3. **下层不得用 Javadoc 的 link 标签指向上层**，一律写成代码字面量（例如 `{@code IdleScript}`）。
   判据不是"我觉得"，而是 **doclint 输出必须是 0 行**：跨包未导入的 link 会被 doclint 直接报成
   `error: reference not found`。把上层类写成全限定名的 link 虽然能骗过 doclint，但等于把反向依赖
   写进文档 —— 同样不要做。

### 二、拆包带出来的"看不见的耦合"

拆包的价值在于逼你把归属想清楚。原来能编译只是因为同包，典型例子：

| 原来 | 问题 | 现在 |
|---|---|---|
| `PlayerFleet` 自己调 `Scripts.byName(config.script())` | 引擎藏着一次注册表查找；忘了 `install()` 会在这里炸 | 构造函数显式收 `PlayerScript`，由 `FleetMain` 传 |
| `PlayerFleet` 认识某个具体业务的"轻请求突发" | 引擎认识具体业务；一旦业务脚本或专用开关移除，引擎里会留下残骸 | 只保留通用 `PlayerScript` / 原语；节奏由脚本/XML 自己表达 |
| `FleetRun` / `FleetMain` 报告里硬编码具体业务 cmd 常量 | 报告文案与实际行为各写一份，改脚本后报告撒谎 | 取 `script.description()`，只有一份定义 |
| 业务常量包级私有 | 跨包使用点全编译不过 | 需要复用时由业务侧提供公开 API，不逼使用方抄常量 |

### 三、`BuiltinScripts.install()` 是**显式**的，忘了会怎样

注册表在 `fleet`、脚本在 `fleet.script`，所以"装脚本"必须有人做一次：`FleetMain.run()` 的第一件事
就是 `BuiltinScripts.install()`（必须在 `--list-scripts` 与 `FleetConfig` 加载**之前**）。

- **忘了调的表现**：`script 不存在: 'idle'，可用: （空）` —— 看到"可用: （空）"就是这里，
  不是脚本名写错了。
- 用例里也要调（`PlayerFleetTest` / `FleetConfigTest` / `FleetRunTest` / `CommandScenarioTest` /
  `CrossPlayerScenarioTest` / `FleetMainTest` / `PlayerFleetLoginStormTest` 各有 static 初始化块）。
  新加用例时照抄那一块。
- `install()` 幂等：注册的是同一批实例，而 `Scripts.register` 只把"同名但不同实例"当冲突。

### 四、拆包后必须重跑的验证（判据）

1. `mvn -pl windowbench -am install -DskipTests` 后 `mvn -pl windowbench test` 全绿；
2. **doclint 输出 0 行**（见 docs/03 §五）；
3. 替身冒烟：`java @target\fleet-scenario-stub.txt`（若有）与 `tools/RunFleetAgainstStub`；
4. `--list-scripts` 含 `idle`、`--list-commands` 6 条（`send/repeat/sleep/when/publish/take`）。

吞吐这类数字每轮都不同，**不要拿它当判据** —— 判据是"干净"与"计数自洽"。
