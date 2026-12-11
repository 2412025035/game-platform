# windowbench 文档：模式、线格式与测量口径

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§二·四、§十一·二·三 …）保持不变，便于原文里的交叉引用继续有效。

## 二、三个模式，三个入口，不要互相混
本工程有三个**互相独立**的运行模式。新增功能时先想清楚它属于哪一个，
**不要把编排逻辑写入单次模式，也不要让单次模式承担流程**。

| | 单次命令模式 | 场景编排模式 | **舰队压测模式** |
|---|---|---|---|
| 入口（CLI） | `cli.SingleRunMain` | `cli.ScenarioMain` | `cli.FleetMain` |
| 入口（IDE） | `tools.RunSingle` | `tools.RunScenario` | `tools.RunFleet` |
| 参数形态 | 命令行选项 | 场景脚本文件（XML） | 配置文件（XML）+ 命令行覆盖 |
| **是否连游戏服** | 否（进程内 Actor） | 否（进程内 Actor） | **是（WebSocket/TCP 长连接）** |
| 回答的问题 | 现在这个负载、这个窗口能跑多少 | 整场评估怎么做（有序、有依赖、有判定） | **整服能承载多少玩家** |
| 报告 | 单次运行的结论 | 多步汇总 + 断言明细 | 承载量结论 + 调参建议 |

三者的关系：前两个测的是**模块级能力**（Actor 框架能跑多少并发任务），
舰队压测测的是**端到端能力**（一个玩家从建连、登录到持续操作能不能跑通并且维持住）。
模块级是必要条件、端到端是充分条件，**两者不能互相替代**：
"Actor 能跑 10000 并发"不代表"能承载 10000 个在线玩家"（还有网关、序列化、DB、网络）。

**可以共用的只有执行层**，且必须共用（各写一份必然漂移）：

- `BenchExecutor` —— 跑一个窗口（fork 子进程、解析结果）
- `PlanFactory` —— 从选项表构造 `BenchPlan`（**同一套键名与默认值**）
- `Options` —— 参数解析与取值
- `RunRecorder` —— 结果留底（舰队压测用 `recordRow` 写独立表）
- `PbCodec` / `MessageCodec` / `Transport` —— 只属于舰队压测，不要反向依赖

**不允许的做法**：在 `SingleRunMain` 里加 `if (command.equals(...))` 分支去跑场景或压测；
在 `ScenarioRunner` 里复制一份"构造计划"的逻辑。前者让模式重新纠缠，
后者会让同一份负载参数在两个入口下得出不同结果 —— 这是最难排查的一类偏差。

**两个测试模式（Actor 窗口 / 舰队）刻意不共用代码**：它们的被测对象、生命周期、
失败语义完全不同（进程内单例 vs 网络连接），强行抽象只会得到一个什么都不像的中间层。
共用的只有上面列的通用工具。

---

## 二·一、与游戏服通信的硬事实（改代码前必读）

下面每一条都是**从协议源头/实测核对出来的**，不是推断（所以刻意不写"共 N 条"——
加了条目就得改标题，迟早漂）。写错任何一条都会表现为"连上了但收不到响应/登录被拒"，
而排查方向会被带到完全无关的地方。

### 1. 业务载荷是 **Protobuf，不是 JSON**

权威依据是 `proto_mapping.xml`（由 `protobuf-mapping` 插件从 `.proto` 生成）：

```xml
<File file="user/user_messages.proto" package="app.cs.user">
  <req  cmd="0_0" message="TestLoginRequest"  />
  <resp cmd="0_0" message="TestLoginResponse" />
</File>
```

所以 **cmd ↔ 消息类名必须从映射里查**，字段名必须用 `.proto` 里定义的名字
（见 `PbCodec`）。不要从某个方法签名反推：
`SimpleWebSocketClient.write4Xt(byte, String cmd, String jsonStr)` 里的 `jsonStr`
是**旧代 JSON 协议**（`message-api` 的老分支），与 `xt/pb` 那条线无关。

⚠ 反例（我踩过）：看到 `write4Xt(..., String jsonStr)` 就以为协议是 JSON。
那条路径只在 `旧引擎 jar（2.1.2）` 的旧 API 里，生产用的是
`旧引擎 API jar（2.2.83）` + `protobuf3-wrapper`。

### 2. 载体层必须可替换（现在恰好是 WebSocket）

框架自身就分成 `transport/tcp`、`transport/udp`、`transport/websocket` 三层，
上面共用同一个消息层。压测端照这个结构切：

```
transport 名字 → TransportSelector → TransportFactory → Transport（只认 byte[]）
                                                              ↓
                                     MessageCodec（长度前缀 + msgType + cmd）—— 与载体无关
                                                              ↓
                                     PbCodec(Protobuf) + VirtualPlayer + PlayerFleet
```

**新增一种连接协议**：实现 `Transport` + `TransportFactory`，在 `TransportSelector`
加一个分支，并在 `windowbench/fleet.xml` 的 `transport` 属性里写上新名字。
虚拟玩家、脚本、指标、报告**一行都不用改**。

**同一种载体换加密与否，连分支都不用加**：`WebSocketTransport.Factory.withSslContext(SslContext)`
之后 `wss://` 就能压（2026-10-14 晚补）。约定与引擎侧一致 ——
**加密默认关闭**（不给上下文就是明文 `ws`），而"地址写 `wss://` 却没给上下文"（或反过来）
**直接失败**，不会静默压一条明文链路；自签证书的测试服用
`Factory.insecureClientContext()`（名字里的 `insecure` 是刻意的：它接受任何证书，
只能压自己搭的测试服）。守卫 `client/WebSocketTransportTlsTest`（4 条，其中一条断言
"明文 HTTP 101 必须在 TLS 层被拒"—— 那是唯一能抓住 `SslHandler` 插错位置的判据）。

### 3. 帧格式（每个字节都有出处）

```
[int32 length(大端, = 其后字节数)][byte msgType][byte cmdLen(固定 1)][cmd ASCII][PB 载荷]
```

- `msgType = 2`（`EXTENSION_WITHOUT_SEQ` / 旧代 `EXTENSION_PROTOBUF_WITHOUT_SEQ`，**取值相同**）
- `cmd` 是十六进制风格但**大小写敏感**：`0_A`（踢下线）≠ `0_a`
- **粘包/半包都必须自己处理**：服务端的 `SimpleWebSocketClient.channelRead0`
  只读一次长度和类型就把剩下全当一条消息，一个 WS 帧里有多条时会错位 ——
  这正是压测端不能直接复用它、必须自己实现 `MessageCodec.Decoder` 的原因
- **这套字节布局与 engine 是"同一份契约、两处独立实现"**（2026-10-10 核过：逐字段一致，
  且 engine 侧 `CmdPbCodecs` / `CmdPbMessageMapping` 是**包内可见**的服务端内部件，
  windowbench 也不依赖 engine）。**两条轴都已被用例钉住**：
  - **帧格式轴**：无序号（`msgType=2`）与带序号（`msgType=4`，序号 4 字节插在类型与 cmd 长度之间）
    都实现，并与 engine 真实的 `CmdPbWithoutSeqMessageCreator` / `CmdPbWithSeqMessageCreator` 对过字节
    （`EngineWireCompatibilityTest` 4 条）；
  - **载荷格式轴**（Protobuf / JSON）：**本层不需要任何代码** —— 两种格式的 cmd 前缀宽度都是 1
    （engine 的 `XT_PB_…` 与 `XT_JSON_…` 两个常量当前取值相同），而载荷在本层是不透明字节，
    所以"发 JSON"只是调用方把 JSON 字节当 payload 传进来。
  见 §八；完整证据见 `game-platform/engine/copilot-instructions.md` §十一·一 —— 只写一处。

### 4. 一条连接一个虚拟玩家

生产里一个会话对应一条连接，共用连接测不出"多玩家并发"。
压测端共用的是 **Netty `EventLoopGroup`**（`WebSocketTransport.Factory`），
**不是** Channel。gameclient 那种"每条连接建一个 `NioEventLoopGroup`"的做法
在几百条连接规模就会线程爆炸 —— 那时测的是压测端自己有多糟。

### 5. 目标地址与 zoneId 不能手工抄（`auto`）

`host` / `port` / `zoneId` 的权威来源分别是
`业务服的 src/main/config/msWorkspaceConfig.xml`（`Host` + `TCPSeverPort`）
与 resource 库的 `ZoneConfig.HostPort4MainServer`。所以 `fleet.xml` 默认三样都写 `auto`：

```
transport 名字 → TransportSelector → …（见第 2 条）
FleetMain.resolveTarget → ServerWorkspace（读 xml）+ ZoneResolver（查 resource 库）
```

**为什么必须如此**：zoneId 猜错的表现是"连上了、握手成功、然后登录被业务拒绝"，
与"服务端承载不够"完全同形。实测证据：`zoneId="1001"` 时 2 个玩家 4 次登录全失败
（0 成功、峰值在线 0、判定 DEGRADED）；改成 `auto` 解析出 zone 18 后，
同样 20 个玩家登录 20/20、峰值在线 20/20、判定 clean。
本机 `127.0.0.1:60201` 上挂的是 zone **18 / 19**，1001 不在表里。

**显式值永远优先**（`withTarget` / `withZoneId` 会清掉 auto 标记），
所以替身服务器（端口随机）与远程服不受影响 —— `RunFleetAgainstStub` 显式传 `--host/--port/--zone`。
`auto` 的代价是要能连上 resource 库；读不到会明确抛错并给出显式参数的绕行办法，
**不允许静默猜一个值**。排查用 `FleetMain --list-zones`。

### 6. 一次失败只计一次，且必须留下原因

失败在两处会被看到：发生的现场（`VirtualPlayer.exchangeRaw` / `exchangeExpect`、
登录路径）与玩家线程的兜底 `catch`（`PlayerFleet.runOnePlayer`）。
**只允许现场那层计数**，兜底 `catch` 只补记"没有别处会记"的 `OTHER`。
否则同一次失败被算两遍：实测 30 个玩家各 1 次业务拒绝，报告里是
"业务 30 + 其它失败 30"，看着像两类独立问题。

原因一律进 `FleetMetrics.recordFailureCause`（去重、上限 20 条）并在 `FleetRun.render()`
里打印。业务拒绝记的是**去掉账号**的摘要（`cmd` + `resultConst`）：
账号每轮每人都不同，带着它去重等于不去重，20 条样本会被只差账号的同一句话占满。
本轮实测就靠这一段直接读出 `cmd=80_0, resultConst=176012`
（`SwornResultConst.BUSINESS_NOT_OPEN`，即这台服结义模块未开放），
不必再去翻服务端代码。

---

## 二·二、舰队压测的测量口径

> 口径相关的开关（`--rampUp` 分段、`--burst` 密度）与"看起来像服务端到顶、其实不是"的
> 几类原因（账号池、`--qualify`、`TCPMaxConnLimitPerIP`）见 **§二·九** ——
> 读本节之前先确认那一轮用的是哪套口径。

### 承载量怎么判定

**主判据是"是否干净"（`FleetRun.isClean()`），不是吞吐拐点**，而"干净"分两层，两层都满足才算：

| 层 | 判据 | 不满足时该做什么 |
|---|---|---|
| 容量层（`capacityDegraded()`） | 无超时 + 无断连 + 无协议错 + 无登录失败 + 无玩家掉队 | 调窗口 / 调配置 / 加机器，或把玩家数往下收 |
| 前提层（`setupDegraded()`） | 峰值在线 = 配置玩家数 + 跑满稳态时长 + 无玩家中途退出 | **不是容量问题**：对齐脚本与业务前提，加减玩家都没用 |

为什么不用吞吐拐点：它取决于数据量、连接分布、GC 时机，同一档位跑两次能差 20%；
而"有没有超时/掉线"是二值的、可复现的，且直接对应玩家能不能玩 ——
承不住的时候体验是"点不动"，不是"慢一点"。

**为什么必须把前提层也算进"干净"**：这条是踩出来的。脚本第一条请求被业务拒绝后
玩家线程直接退出，于是出现过"10 个玩家 2.0 秒跑完配置 10 秒的轮次、峰值在线 4/10、
每人只发出 1 条请求"却判 clean 的报告 —— 那份报告什么都没测出来，还会进历史表。
两层原因必须分开报（`FleetRun.degradationSummary()`）：都写"不干净"的话，
人会在窗口和配置上调半天，而真正要改的是脚本或业务前提。

- **实测边界** = 最大的干净档位（`CapacityReport.cleanBoundary()`）
- **退化起点** = 最小的不干净档位（`CapacityReport.degradationOnset()`）
- **建议承载量** = 实测边界 × 安全系数 0.7
- 逐档扫描时：前提类退化**立刻停**（加玩家不会改善它），容量类至少再测一档

用 `--sweep=30,120,480` 逐档位扫描，`CapacityReport` 会自动夹出边界并给出结论。
**边界没夹住**（全干净或全不干净）时结论是不完整的，必须在结论里说出来。

### 计量上的几条要求

1. **登录不计入业务请求数/吞吐**。登录有独立的计数与延迟直方图。
   混在一起会让 `idle` 脚本的"吞吐"看起来不是 0，也会把最重的那次请求的延迟
   掺进业务延迟的分位数里，两边都看不清。
2. **延迟分位数来自定长桶直方图**（`LatencyHistogram`）：256 微秒以内精确，
   更大值相对误差 ≤ 6.25%。**内存固定**，不能改成"存所有样本再排序" ——
   几百万样本会把堆打满，那时压出来的数字是 OOM 前的最后一个。
3. **采集路径不加锁**：计数用 `LongAdder`，延迟用**每个玩家私有的直方图**
   最后合并（`FleetMetrics.mergeLatency`）。加锁会让测量本身成为瓶颈，
   测出来的是压测端的锁吞吐。
4. **每个玩家一个虚拟线程**。玩家是"发一条等一条"的阻塞节奏，虚拟线程最自然；
   几千个平台线程光栈就要几 GB，会把承载量测成"压测机能开多少线程"。
   要排除虚拟线程的影响时用 `threads` 配置退回固定线程池。
5. **错峰登录必须真的错峰**：`loginStaggerMs`。几百个玩家同一瞬间建连，
   测的是"接受连接的队列长度"，不是稳态承载量。两种模式都有用但**不能混着看**。
   判据用 `PlayerFleet.loginSpanMillis()` 的**实测**爬坡时间。
6. **空转保护**：脚本一轮没发出任何请求时（例如 `idle`）必须让步，
   否则几十个玩家会把 CPU 占满，让压测机上的其它玩家和它们的测量一起失真。

### 失败必须分类

`FleetMetrics.FailureKind`：`TIMEOUT` / `DISCONNECTED` / `PROTOCOL` / `BUSINESS` / `OTHER`。
混成一个"失败数"等于没测：超时说明服务端处理不过来或 cmd 写错，
断连说明被过载保护/踢人，业务码非成功说明逻辑拒绝 —— 三种的处理方式完全不同。

**失败原因的去重键必须"跨玩家稳定"**（2026-09-29 实测踩到）：`FleetMetrics` 用**原因文本**做去重键，
所以异常消息里**不能带易变数据**（账号、时间戳、序号）。带上的后果是每个玩家都算一条新原因：
`sworn-write` 20 玩家一轮，同一成因（建队后一直回 `176005`）被记成 **20 条一模一样的行**，
把 `MAX_FAILURE_SAMPLES`(20) 的样本上限占满，而真正要看的"哪个 cmd / 哪种成因"反而被淹没。

做法：
- 脚本抛异常时**账号只进日志**（`LOG.warn` 里逐玩家可见），消息里不带；
- `FleetMetrics.normalizeForDedup` 再兜一层，把 `account=`/`userId=` 换成占位符 ——
  让"报告可读"不依赖每个脚本作者都记得上面那条。
- 用例：`FleetMetricsTest#failureCauseDedupIgnoresPerPlayerAccount`（敏感性验证 1:1）与
  `#failureCauseDedupKeepsDistinctCausesApart`（防止规范化把不同成因误并）。

判据：**看到报告里同一段文字重复出现很多次，先怀疑去重键里混进了易变数据**，
而不是"这个失败很频繁"。

---

## 二·三、舰队压测的验证方式：替身服务器

`StubGameServer`（test 源码）是**真的 WebSocket 服务端 + 真的协议帧 + 真的 Protobuf**，
只是业务应答由用例指定。它的价值：

- `LoopbackTransport` 只能验证上层状态机，验证不了"字节穿过 WebSocket 之后有没有变"；
- `tools/RunFleetAgainstStub` 让它**不依赖任何外部设施**就能跑通全链路并留下结果，
  避免"跑不起来所以没跑"；
- 它也是压测脚本的**演练场**：先用它确认脚本编排无误，再指向真实服 ——
  这样"脚本写错了"和"服务器扛不住"不会混成一个问题。

⚠ 它的业务耗时是几百微秒，**跑出来的吞吐不代表真实承载量**。
真实承载量必须在真实游戏服上测。

---

## 二·五、配置文件一律用 XML

本工程所有的**配置与编排文件**都用 XML，不要引入别的格式（JSON / YAML / 自定义行式语法）：

| 文件 | 用途 |
|---|---|
| `actor_runtime.xml`（框架参数；**由消费方提供** —— 生产侧在 `game-platform/engine/src/main/resources/actor/`，两个 actor 模块只带 test 副本） | 框架运行参数 |
| `scenarios/*.xml` | 压测场景编排 |
| `src/main/resources/windowbench/fleet.xml` | 舰队压测配置（目标地址、玩家数、脚本、错峰） |

场景文件原先是 `*.scenario` 后缀，现已**统一改成 `*.xml`**：内容本来就是 XML，
自定义后缀只让人误以为是一门自制语法（实测被问过"为什么文件格式还是 .scenario"），
extension 也拿不到确定的 IDE XML 支持（靠内容嗅探是碰运气）。

⚠ 改名时别用"全文替换 `.scenario` → `.xml`"：**包名 `windowbench.scenario.X`
与字段访问 `this.scenario` 都含有 `.scenario`**，会被一起改坏（实测踩到：包名变成
`windowbench.xml`、`this.scenario` 变成 `this.xml`）。要改就按"文件名 + 明确的路径字符串 +
文档里的路径"逐处改，改完编译一遍兜底。

**不要在文档/注释里贴带 `--` 的命令行示例进 XML 注释**（见下面第 1 条），
命令示例放 README 与本文件。舰队配置的属性覆盖入口是 `FleetConfig.withXxx()`，
命令行覆盖在 `FleetMain.applyOverrides`。

理由：项目已有 `javax.xml` 能力（**不需要新依赖**）；XML 有标准的结构与转义校验，
写错会立刻报出位置，而自定义格式只能靠自己的错误处理、容易静默曲解；IDE 有结构高亮与折叠。

写 XML 的两个坑（都踩过）：

1. **XML 注释里不能出现 `--`**。所以注释里不要贴 `--file=...`、`--io=10` 这类命令行示例，
   会直接报"XML 注释中不能包含 --"。命令示例放 README，别放注释。
   **这条写在这里，我还是又踩了一次（2026-09-20）**：给 `actor_runtime.xml` 写 `<Module>` 说明时
   在注释里写了 `--targets=<清单.xml>`。后果比想象的严重，值得完整记下来：
   - 报错来自 SAX，且**只在有人真的读这份配置时**才出现。压测路径不读它
     （子进程用自己生成的临时配置、父进程不加载 `ActorRuntimeConfig`），
     所以放宽心的跑了 1 个多小时；直到 IDE 构建把资源拷进 `target/classes`、
     `game-platform/actor-virtual` 的用例与**正在跑的游戏服**同时去读它时才爆。
   - 用例的表现是"30 条全挂"：首条报 `SAXParseException`，其余是
     `NoClassDefFoundError: ActorRuntimeConfig$SharedConfig` 的连锁失败 ——
     **真正的错因被淹没在连锁里**。
   - 服的表现是"进程还活着但 Sworn 的 Actor 模块没注册"
     （`SwornTeamActorModule.<clinit>` → `StatefulActorEntry.<init>` 挂在配置加载上），
     看起来像"业务坏了"而不是"配置坏了"。
   - **已加防回归用例**：`ActorRuntimeXmlResourceTest`（`game-platform/actor-virtual` 与
     `game-platform/actor-pool` 各一份）——
     一条检查 classpath 上那份配置的注释里没有 `--`（**报出行号**），
     一条检查它能真正解析出来。敏感性验证过：把 `--targets=` 写回去 → 两条都失败且消息直指原因。
   教训：**写在文档里的坑，要同时写成一条能被工具执行的检查**，否则它只是在提醒我下次再犯。
2. **属性里的 `<` 要转义成 `&lt;`**。因此断言不用运算符，改用语义明确的
   `max` / `min` / `equals`（见 `Scenario` 的 javadoc）。

解析用户提供的 XML 时**必须禁用外部实体**（XXE）：
禁用 DOCTYPE 即可从根上断掉"读本地文件 / 发外部请求"（见 `Scenario#newSecureBuilder`）。

---

