# 帧压缩设计（backlog 第 14b 条）

> 状态：**S1 / S2 / S3 全部落地（2026-12-09）**。默认关闭时线上字节与今天<b>逐字节一致</b>。
>
> - **已实现（S1，服务端入站解压）**：`engine-api` 的 `MessageTypes.COMPRESSED_ENVELOPE = 103`、
>   `engine` 的 `transport.CompressedEnvelope`（解包 + 全部拒绝规则）、
>   `AbstractInboundHandler.processOneMessage` 的解包分支、`EngineMetrics.onCompressedFrame(...)`。
>   守卫：`CompressedEnvelopeTest`（10 条：往返/空体/单层/上限/声明不符/截断/损坏/炸弹）+
>   `CmdPbEndToEndRoundTripTest#compressedRequestIsUnwrappedAndAnswered`（真 socket，压缩请求 → 明文响应）。
>   1:1 敏感性验证：把 {@code processOneMessage} 的解包分支关掉 → 端到端用例红
>   （类型 103 无处理器 → 连接被关 → `连接在读完 4 字节之前就关了（已读 0）`）。
> - **已实现（S2，压测端出站压缩 + 对称解包）**：`windowbench` 的
>   `MessageCodec.encodeMaybeCompressed(...)`（默认关闭；`worthCompressing` 是纯函数判据
>   `compressed + 5 < inner`）与 `Decoder` 的 103 解包（拒绝规则与服务端逐条对齐）。
>   守卫：`MessageCodecCompressionTest`（21 条：关闭时逐字节一致、阈值、头开销回落、
>   序号帧、线格式逐字节、单层/声明不符/超上限/损坏/混合流、`maybeCompress` 与 `unwrap` 的返回同一数组语义）。
>   1:1 敏感性：把 `+ 5` 去掉 → `worthCompressingCountsTheFiveByteHeader` 红；
>   把"关闭短路"删掉 → `compressionOffIsByteIdenticalToLegacy` 红。
>   **已接入压测主循环（2026-12-10）**：`RunOwnEngineBaseline --compress-min-bytes=<n>`（默认 0 = 关闭）
>   → `GameServerConnection.compressionMinBodyBytes(n)` → `MessageCodec.encodeMaybeCompressed`，
>   TCP / UDP / KCP 三条链路共用 `compressIfEnabled` 一份判据（认领帧 101 永不压）。
>   端到端对照三组（a 两侧全关 / b 服务端开客户端关 / c 两端全开）与判据见
>   `windowbench/docs/04-own-engine-baseline.md` 十一·四。
> - **已实现（S3，服务端出站压缩：响应跟随请求）**：
>   - 配置：`transportEngines[].compression`（`enabled` / `level` / `minBodyBytes` / `maxCompressBytes`），
>     `CompressionConfig` 在 **`transport.compression` 子包**（不是 `transport` 根包 —— 放根包会形成
>     `config <-> transport` 双向边，`PackageStructureTest` 直接失败；子包与 tls/udp/kcp 同构）；
>     取值非法由 `TransportManager` 在**建引擎之前**抛出；
>   - 判定：`SessionImpl.peerSupportsCompression()`（**单向锁存**，收到过 103 就置位），
>     `AbstractTransportEngine.sendResponse` 只在"单收件人 + 端点启用 + 该会话发过 103"时压缩；
>     广播不压（N 个收件人里只要有一个不支持，整份响应必须是明文）；
>   - 回落：`ResponseFrameCompressor.worthCompressing(compressed, body)` = `compressed + 5 < body`
>     （纯函数，边界可单测），不划算就发原帧；`maxCompressBytes` 保护 EventLoop。
>   守卫：`ResponseFrameCompressorTest`（11 条）+ `CmdPbEndToEndRoundTripTest#compressedSessionGetsCompressedResponseAndPlainSessionDoesNot`
>   （真 socket，两条连接对照：只发明文 → 明文响应；发过压缩 → 103 响应且解开后与明文响应**逐字节相同**）。
>   1:1 敏感性：把 `peerSupportsCompression()` 判断删掉 → 明文连接收到 `expected:<2> but was:<103>`；
>   把判据里的 `+ HEADER_BYTES` 去掉 → `worthCompressingCountsTheFiveByteHeader` 红。
>
> **尚未实现（明确记录，不是遗漏，且理由要看清）**：
> - **`strict`（原设计：解压失败就关会话）→ 已改为"连续失败 10 次才关"**（2026-12-10，
>   `SessionImpl.MAX_CONSECUTIVE_DECOMPRESS_FAILURES` + `recordDecompressFailure`/`resetDecompressFailures`）。
>   原设计一刀切是**错的**：一次失败就关会把"偶发单帧损坏"升级成"玩家掉线"。
>   但现在也不是"永不关"——客户端系统性 bug 会让每一帧都失败，"只丢帧"的表现是
>   **请求永远没响应**（玩家看到卡住、一直重试，服务端只有一串 WARN），比掉线更难发现。
>   判据是**连续**：解压成功就清零，所以"偶尔坏一帧"的客户端永远不会被关。
>   守卫：`DecompressFailureCountingTest`（4 条：逐次累加、成功清零、达阈值可观测、好坏交替不触发）。
>   1:1 敏感性：把清零的 `set(0)` 删掉（改成累计）→ 2 条红。
> - **`requireCompressedRequests`（强制要求压缩请求）→ 不做，但目标改用指标达成**（2026-12-10）。
>   原方案的硬伤：它不能对**所有**帧生效 —— 心跳才 6 字节，压缩后按 `+5` 判据**必然回落明文**，
>   一旦被强制拒绝就是"心跳失败 → 空闲踢出 → **玩家规律性掉线**"
>   （认领帧 101/102 反而不受影响，它们在通用分帧之前就被处理了）。
>   比硬伤更重要的是**目标与手段错位**：它想要的是"知道还有多少流量没走压缩"，却用"丢弃"去实现。
>   现在改为 **`EngineMetrics.onCleartextCmdPbRequest(msgType)`**（只对 CmdPb 族 2/4 计数）：
>   <ul>
>     <li>行为零变化（不拒绝任何帧），因此没有任何配置错误能打死端点；</li>
>     <li>与 `onCompressedFrame` 一起读就是灰度进度：`cleartext` 趋于 0 = 全部客户端已升级；</li>
>     <li>它同时是"压缩到底省不省"的<b>唯一现场读数</b> —— 没有这个数就启用压缩，
>         等于为没证明的收益背安全与维护成本。</li>
>   </ul>
>   守卫：`CleartextCmdPbMetricTest`（3 条真 socket：明文 CmdPb 计数、压缩帧不计入、心跳不计入）。
>   1:1 敏感性：`isCmdPbType` 改成恒 true → 心跳与压缩两条红（`expected:<1> but was:<2>` /
>   `expected:<0> but was:<1>`）；改成恒 false → 明文计数红（`expected:<2> but was:<0>`）。
> - **压测主循环已接入 `minBodyBytes`（2026-12-10，原"没接出来"的缺口已补）**：
>   `RunOwnEngineBaseline --compress-min-bytes=<n>` 默认 **0 = 关闭**，所以 base 线（历史留底）
>   与改造前**逐字节一致**；`--server-compression=true` 才是服务端出站压缩。
>   两者**必须分两组对照跑**（见 `windowbench/docs/04-own-engine-baseline.md` 十一·四），
>   否则"服务端压了"与"客户端压了"的收益会混在一个数字里，谁都说不清。
>   1:1 敏感性：把 `GameServerConnection` 的默认阈值 `0` 改成 `512` → `defaultKeepsUplinkByteIdenticalToLegacy` 红（`expected.length=4105 actual.length=44`）；把 `compressionYamlLines()` 的关闭守卫删掉 → `compressionSectionIsAbsentWhenServerCompressionIsOff` 红。还原后两文件 SHA256 与留底一致，`clean install` = 383 + 10，0 失败。
> - 解压上限是常量 1 MB（`CompressedEnvelope.DEFAULT_MAX_PLAIN_BYTES`），不是配置键
>   （可配 = 部署时少配一个键、保护静默失效）。
> - **没有能力协商**：规则是"你发过 103 就得能收 103"。外部客户端必须两种都能解析。
> - **KCP 重连后 latch 归零**：会话按"源地址 + conv"重建，所以同一条客户端会"有时压有时不压"。
>   功能正确（客户端两种都得会解），但压测数字会漂。
>
> 下面是完整设计（含未实现部分），改动前先读完第一节到第九节
> （第七节是「开不开 / 怎么调」的决策指南，第八节是上线顺序）。

## 一、目的与非目标

**目的**：在**带宽**是瓶颈的链路上少发字节。典型受益场景按顺序：

1. **UDP / KCP**：数据报有 MTU 上限，压缩能直接降低"一个大包被 KCP 分片成 N 段"的概率
   （分片越多，丢一段就要重传整包）；
2. **广播/多收件人**：同一份响应发给 N 个人，压缩一次省 N 次；
3. **文本类载荷**（JSON 格式的 CmdPb）：冗余最高，收益最大。

**非目标**（明确不做，避免把它当万能药）：

- 不做"全局压缩流"（`Deflater` 跨帧共享窗口）：UDP/KCP 会丢包与乱序，跨帧状态一旦错位就是永久解不开；
- 不改现有 1 字节消息类型的语义（见第二节）；
- 不指望降低**延迟**：压缩是 CPU 换带宽，小包上反而更慢（所以有阈值与"不可压就回落"）；
- 不压缩 TLS 已加密且本身不可压的载荷（判定见第四节"是否值得压"）。

## 二、硬约束（来自现有契约，改之前必须认）

| 约束 | 出处 / 原因 |
|---|---|
| 消息类型是 **1 字节**，`0~4` 与 `100+` 已占用；**业务类型不得取 100+** | `engine-api` 的 `MessageTypes` 注释；处理器表按下标 = 类型号建，写 101 会白撑 97 个空槽 |
| **不要往现有帧头塞标志位** | 那会改所有客户端的解析路径；且默认关闭时也要多读一个字节 |
| 帧格式 `[4字节长度][1字节类型][消息体]`，长度按"消息体字节数"算 | `MessageTypes` / 各 `Abstract*Request` 的解析实现 |
| 默认必须**不加密也能跑**、默认**不压缩也能跑** | 仓库约定：加密与压缩类能力一律默认关闭，缺键不许起不来 |
| 一旦配了就必须生效，**不许静默退回明文/不压缩** | 同上（静默退回等于"以为省了带宽、其实没省"） |

## 三、线格式：新增一个"压缩外层"类型

新增消息类型 **`103 = COMPRESSED_ENVELOPE`**（`100+` 是引擎自留段，见 `MessageTypes` 注释）。

```
[4字节长度 = 5 + compressedLen][1字节类型 = 103][1字节内层类型][4字节解压后长度][compressedLen 字节 Deflate]
```

| 字段 | 宽度 | 说明 |
|---|---|---|
| 长度 | 4 | 只算"类型之后"的字节：`1 + 4 + compressedLen` |
| 类型 | 1 | 恒为 103 |
| 内层类型 | 1 | 原样的消息类型（例如 2 = 无序号 CmdPb、4 = 带序号 CmdPb、100 = BENCH）。**只允许单层**：内层若是 103 一律拒绝，防"压缩套压缩"被用来放大解压开销 |
| 解压后长度 | 4 | 内层消息体的原始字节数，用于**预分配 + 校验**（必须与实际解出长度相等） |
| 压缩数据 | n | `Deflater`（nowrap=false、level 按配置）压缩的内层消息体 |

**开销**：比未压缩帧多 **5 字节**（1 类型 + 1 内层类型 + 4 解压后长度 − 1 原类型）。
所以"压了是否更小"必须**实测判断**（第四节），默认阈值 `minBodyBytes = 512`
（2026-12-09 按实测从 128 上调：64 B 档压完 0.84x 回落，见第六节）。

**未压缩路径完全不变**：发送端在"未启用 / 未达阈值 / 压了没变小"三种情况下发的就是今天的帧，
接收端按原路径处理 —— 这也是"默认关闭时逐字节一致"的实现方式。

## 四、发送端规则（每条都对应一个判据）

1. **未启用**（端点没配 `compression`）→ 走原路径，一个字节都不多。
2. **消息体 < `minBodyBytes`** → 不压（小包上压缩头开销 > 收益）。
3. **压一次，只有 `compressedLen + 5 < bodyLen` 才发压缩帧**，否则发原帧。
   注意判据用 `+5`（多出来的头）而不是 `compressedLen < bodyLen` —— 用后者会出现"压完更大还照发"。
4. **缓冲区**：`Deflater` 实例**每线程一个**（`ThreadLocal`），`deflate` 前 `reset()`；
   不复用 `Deflater` 的输出数组跨调用（Netty 的 `ByteBuf` 生命周期更难对）。
5. **不许在 EventLoop 上做超大规模的同步压缩**：单帧 > `maxCompressBytes`（默认 64 KB）时**不压**，
   直接发原帧 —— 这一条防的是"一个 2 MB 的响应把 EventLoop 卡住 10ms+"。
   （真要压大包，应由业务自己分片，而不是让传输层猜。）

## 五、安全边界（每一条都对应一条用例）

1. 只接受**一层**（内层类型 = 103 → 拒绝并计数）。
2. `解压后长度` 必须 **≤ 1 MB**（`CompressedEnvelope.DEFAULT_MAX_PLAIN_BYTES`），否则拒绝 ——
   这是**解压炸弹**的第一道防线（几 KB 的 Deflate 可以解出 GB 级数据）。
   <b>它是常量、不是配置项</b>：可配就等于"部署时少配一个键、保护静默失效"。
3. **边解边校验**：解出的累计长度一旦超过声明值立即停止并拒绝，不等解完再比。
   `Inflater.inflate` 返回 0 且未结束 = 数据被截断 → 拒绝。
4. 被拒的处置分两档（2026-12-10 起，原设计是一个 `strict` 开关）：
   - <b>偶发单帧</b>：丢帧 + 计数 + WARN，<b>不关会话</b> —— 一次失败就把玩家踢下线是错的；
   - <b>连续 10 次</b>（`SessionImpl.MAX_CONSECUTIVE_DECOMPRESS_FAILURES`）：判为"对端实现与协议不符"，
     按 `ILLEGAL_REQUEST` 关会话。理由：客户端系统性 bug 会让<b>每一帧</b>都失败，
     "只丢帧"的表现是<b>请求永远没响应</b>（玩家卡住、一直重试），比掉线更难发现。
     计数在解压<b>成功</b>时清零，所以"偶尔坏一帧"的客户端永远不会被关。
   `ILLEGAL_REQUEST` 是现成的原因，不需要新增（它的语义就是"对端发了非法请求"）。
5. 解压失败**绝不**回退成"把压缩数据当明文解析"（那样会把一个解析错误变成一条垃圾业务消息）。

### 五·一、解压预算：两道（2026-12-09 加、2026-12-10 补进程级）

**问题**：入站单帧上限默认 8 KB（`tcpInByteNumLimit`），而解压上限是 1 MB —— **128 倍放大**。
实测 inflate 约 **1 GB/s**（64 KB ≈ 52 µs），所以单帧解 1 MB 只花 ~1 ms，
但攻击者每秒发几百帧就能把 EventLoop 占满。单帧上限挡不住"量"。

**第一道：每会话**（`SessionImpl.tryChargeInflate`）—— 防"一个连接打满 EventLoop"。
- 在 **inflate 之前**扣（`CompressedEnvelope.peekDeclaredLength` 只读 5 字节头部、不解压）；
- 上限 `INFLATE_BUDGET_BYTES_PER_SECOND = 8 MB/秒/会话`；
- 依据：把单会话成本钉在 ~8 ms/秒（单核 1% 以内），而正常玩法上行是几十 KB/秒，留两个数量级余量。

**第二道：进程级**（`ProcessInflateBudget`，2026-12-10 补）—— 防"开 N 个连接线性放大"。
- 为什么必须有：8 MB/秒 × **125 个连接** ≈ 1 GB/秒 = **打满一个核**；只有会话预算时这条完全绕得开；
- 上限 `DEFAULT_BYTES_PER_SECOND = 64 MB/秒` ≈ 单核 **6.4%**（默认 4 个 IO worker 摊开是每人 1.6%）；
- 静态单例：预算的对象是"整个 JVM 的 CPU"，多引擎实例烧的是同一个核，计数必须共享。

**两道都过才解压，顺序是"先会话、后进程"**：会话被拒时不该消耗全局额度 ——
否则一个坏连接狂发压缩帧能把进程额度吃光，让正常玩家的压缩帧一起被丢（把单点攻击放大成全局故障）。
先扣小的那个（8 MB vs 64 MB）也能更早短路。

超预算的处置都是**丢这一帧 + WARN，不关会话**（与"格式错丢帧"一致）：
被丢的是<b>请求</b>，客户端感知为超时并重试；连接本身的业务不受影响。

**已知的 DoS 权衡（写清楚，别当成没这回事）**：
进程额度耗尽时**所有**会话都解不了压缩帧，包括正常玩家 —— 攻击者可以让"本秒内所有压缩请求一起被丢"。
这是刻意的取舍：另一种选择是让 CPU 打满，而那会让**所有**流量（含未压缩的）一起卡死，代价更大。
要彻底解决需要按来源 IP 分桶，那超出传输层职责。
`ProcessInflateBudget.bytesInCurrentWindow()` 是**申请量**（含被拒的），不要当成"实际解压了多少"。

守卫：`CompressedFrameBudgetTest`（5 条：窥视语义、会话预算边界、正常流量 3.2 MB 不被拒、按会话隔离）
与 `ProcessInflateBudgetTest`（5 条：默认值、超限拒绝、窗口重置、200 会话合力只能放行 64 MB、脏输入不占额度）。
1:1 敏感性：`tryAcquire` 改成恒 `true` → 3 条红；窗口重置删掉 → `windowResetsAfterOneSecond` 红。

## 六、配置（默认关闭，键放在端点里）

**已实现（S3）**：键名与默认值如下，由 `TransportManager` 在**建引擎之前**校验
（`level` 越界 / `minBodyBytes` 为负 / `maxCompressBytes <= 0` → 启动失败并点名端点）。

```yaml
transportEngines:
  - name: kcp
    protocol: KCP
    port: 7000
    compression:            # 整段不写 = 关闭（默认）
      enabled: true         # 出站压缩开关
      level: 1              # Deflater 0..9；默认 1（见下表的实测依据，6 在 protobuf 上多花 4.3 倍 CPU 只多 7% 压缩率）
      minBodyBytes: 512     # 小于它不压（默认 512，见下表：更小的包"省下的字节"太贵）
      maxCompressBytes: 65536   # 大于它不压（保护 EventLoop）
```

**默认值来自实测。两张表，按可信度取用**：

### 表 A：**真实线格式帧**（2026-12-10，最可信 —— 帧头 `[int32 len][byte type]` 照原样，
解压走生产的 `CompressedEnvelope.unwrap`，level=1，单线程、预热后取 9 轮中位）

| 载荷 | 帧字节 | 压缩后 | 压缩比 | 省字节 | deflate | inflate | **ns/省下字节** | 判据 |
|---|---|---|---|---|---|---|---|---|
| 小 CmdPb（64 B，id+坐标） | 64 | 70 | **0.84x** | −11 | 5 447 ns | 753 ns | **n/a（压不动）** | **回落** |
| 中 CmdPb（512 B，名字/等级） | 509 | 255 | 1.98x | 249 | 10 042 ns | 4 299 ns | 40.3 | 压 |
| 大 CmdPb（4 KB，列表类） | 4 087 | 1 777 | 2.30x | 2 305 | 58 775 ns | 17 284 ns | 25.5 | 压 |
| JSON（1 KB） | 1 029 | 76 | **13.47x** | 948 | 6 333 ns | 1 855 ns | **6.7** | 压 |
| JSON（8 KB） | 8 197 | 146 | **56.11x** | 8 046 | 15 013 ns | 10 279 ns | **1.9** | 压 |
| **随机/已压缩（4 KB）** | 4 101 | 4 107 | **1.00x** | −11 | 58 830 ns | 5 814 ns | **n/a（白花）** | **回落** |
| **随机/已压缩（8 KB）** | 8 197 | 8 203 | **1.00x** | −11 | **100 623 ns** | 12 560 ns | **n/a（白花）** | **回落** |

日志：`platform-results/2026-12-10_kcp-timer-ab/compression-yield-real-frame.log`。

### 表 B：裸 body（2026-12-09，早期测量，只作参考 —— 不含帧头，小包的比值偏乐观）

| 载荷 | 大小 | 压缩比 | deflate | ns / 节省字节 |
|---|---|---|---|---|
| protobuf 风格 | 124 B | 1.23x | 6.5 µs | ≈283 |
| protobuf 风格 | 510 B | 1.58x | 14.2 µs | ≈76 |
| protobuf 风格 | 4 KB | 1.89x | 220 µs | ≈30 |
| 文本型（JSON 风格） | 4 KB | 43.6x | 19 µs | ≈0.11 |

### 从表 A 得到的四条结论

1. **小 CmdPb 压不动**（0.84x，还多 5 字节头）→ 默认 `minBodyBytes=512` 正好把它挡在门外。
2. **512 B 是"刚好值得"的门槛**（40 ns/省下字节）；4 KB 降到 25.5；JSON 1 KB 只要 6.7。
   所以收益几乎完全取决于**载荷类型**，而传输层看不出类型 —— 阈值只能取保守侧。
3. **JSON 是碾压式收益**（13–56x，2–7 ns/字节）。若某部署用 JSON 载荷（`isProtobufInput=false`），
   压缩几乎必然划算。
4. **"压了更低效"有两种形态，都有实测数字**：
   - **压不动**：随机/已加密/已压缩内容压缩比 1.00x，判据会回落发明文，但 **deflate 的 CPU 已经花掉** ——
     4 KB 白花 58.8 µs、**8 KB 白花 100.6 µs**。`minBodyBytes` 只看大小、**看不出熵**，
     所以这条只能靠"默认关闭 + 运维知道自己在压什么"来防。
     （粗算：若 1% 的响应是这类 8 KB 数据、每秒 1000 响应，约 1 ms/秒 ≈ 0.1% 单核；50% 则是 5%。）
   - **压得动但不值得**：64 B 的 protobuf 省 11 字节要花 5.4 µs。

`level` 的实测（同一份代码，64 KB）：文本型 level 1 = 120x / 0.13 ms、level 6 = 238x / 0.27 ms；
protobuf level 1 = 1.92x / 1.07 ms、level 6 = 2.07x / 4.61 ms、level 9 = 2.06x / **27.9 ms**。
压缩跑在 EventLoop 上，CPU 是更稀缺的一侧，所以默认 **1**。

`Deflater` 复用的实测收益只有 **3–4%**（510 B: 14.2 → 14.9 µs），
因为 zlib 的流创建远小于压缩本身 —— 所以代码里**没有**做 ThreadLocal 缓存（少一处状态管理）。

判据（写进 `ConfigWiringGuard` 那类用例的统一口径）：
**配了就必须生效** —— `enabled: true` 时若 `Deflater` 初始化失败（例如 JVM 被裁剪掉 `java.util.zip`），
必须在**启动期**抛并点名端点与键，不允许"悄悄不压"。

## 七、调参与"开不开"：决策指南（2026-12-10）

> 这一节回答两个问题：**我该不该开压缩**、**开了以后那几个数字怎么调**。
> 它不给"最佳值"（因为取决于你的链路），给的是**看什么、看到多少、改成什么**。

### 七·一、先算平衡点：省带宽 vs 花 CPU

把两边换成同一个单位 —— **省下的字节按"传输时间"折算**，和 CPU 时间直接比：

```
盈亏平衡带宽 B* = 省下的字节数 / 压缩消耗的 CPU 时间
```

**当服务器出口的有效带宽 < B\*** 时，省下的传输时间 > 花掉的 CPU 时间，这笔才赚。
（数据来自 `platform-results/2026-12-10_kcp-timer-ab/compression-yield-real-frame.log`）

| 载荷 | 省字节 | deflate | **B\*** | 判读 |
|---|---|---|---|---|
| JSON 8 KB | 8 046 | 15.0 µs | **4.3 Gbps** | 几乎所有链路都赚 |
| JSON 1 KB | 948 | 6.3 µs | **1.2 Gbps** | 千兆满线以下都赚 |
| 大 CmdPb 4 KB | 2 305 | 58.8 µs | **314 Mbps** | 广域/跨区赚；内网万兆亏 |
| 中 CmdPb 512 B | 249 | 10.0 µs | **199 Mbps** | 只有慢链路才赚 |
| 小 CmdPb 64 B | −11 | 5.4 µs | **不存在** | 永远亏（已被 `minBodyBytes=512` 挡住） |
| 随机/已压缩 8 KB | −11 | 100.6 µs | **不存在** | 永远亏，且白花 100 µs |

**三条读法**：包越大越赚（4 KB 是 25.5 ns/字节、512 B 是 40.3）、JSON 几乎没有争议（B\* = 4.3 Gbps）、
纯小 protobuf 主路径没有平衡点。

### 七·二、决策矩阵：两个条件同时成立才开

判定要过**两道闸门**，缺一个就白花 CPU：

**闸门一（容量）**：`B*` 是"压缩在时间账上是否划算"的门槛 ——
**只有链路容量 C < B\* 时，省下的传输时间才大于花掉的 CPU 时间**（七·一）。
C ≥ B\* 时无论利用率多高都**不开**：10 Gbps 链路压 4 KB protobuf（`B*`=314 Mbps）
是拿 0.59 核/万 QPS 去换一个本来不缺的带宽。

**闸门二（瓶颈）**：即使 C < B\*，若利用率很低，省下的字节只是让链路更空，
**不产生任何收益**，而 CPU 照花 —— 所以利用率 < 30% 时也不开。

两道闸门都过了，才按载荷类型决定：

| 载荷类型 | `B*` | 容量闸门（C < B\*?） | 利用率闸门 | 结论 |
|---|---|---|---|---|
| **JSON 8 KB** | 4.3 Gbps | 几乎总成立 | ≥ 30% | **开**（争议最小） |
| **JSON 1 KB** | 1.2 Gbps | 千兆及以下成立 | ≥ 30% | **开** |
| **大 protobuf 4 KB** | 314 Mbps | 仅广域/跨区/慢链路 | ≥ 30% | 容量与利用率都过关才开 |
| **中 protobuf 512 B** | 199 Mbps | 仅 < 200 Mbps 链路 | ≥ 50% | 窄带专线才开 |
| **小 protobuf < 512 B** | **不存在** | 永不成立 | — | **不开**（判据必回落，白花 CPU） |
| **已压缩内容**（图片/加密 blob） | **不存在** | 永不成立 | — | **不开**（先降载荷，别压） |

**三个可复核的对照**（同一份 `B*` 数据，不同链路给出相反结论）：

| 链路容量 | 利用率 | 大 protobuf（`B*`=314 Mbps） | 为什么 |
|---|---|---|---|
| 8 Mbps 家宽 | 80% | **开** | C=8 ≪ 314，省下的时间远超 CPU |
| 1 Gbps 机房 | 50% | 不开 | C=1000 > 314，闸门一就挡住 |
| 10 Gbps 内网 | 80% | 不开 | 带宽不缺，压缩纯消耗 CPU |

**CPU 余量**怎么估：4 KB 档每 1000 个响应 ≈ **58.8 ms CPU**；每秒 1 万响应 ≈ **0.59 核**。
若进程 CPU 已 > 70%，先解决 CPU 再谈压缩。

**为什么不能只用利用率判断**（这条是本节最容易读错的地方）：利用率是相对值，
它回答"链路紧不紧张"，不回答"这个带宽值不值得用 CPU 换"。8 Mbps 家宽跑 80% 值得压，
10 Gbps 内网跑 80% 不值得 —— 两者利用率相同，结论相反。

### 七·三、四个参数各管什么、该调成多少

| 参数 | 管什么 | 默认 | **什么时候改** |
|---|---|---|---|
| `enabled` | 总开关 | `false` | 按七·二矩阵 |
| `minBodyBytes` | 多小的包不压 | **512** | 观测到"1.3–2x 的压缩比都来自 512 B–1 KB"→ **上调到 1024**（那些包不值得） |
| `level` | CPU / 压缩率 | **1** | **基本不用改**。实测 level 6 在 protobuf 上多花 4.3 倍 CPU 只多 7% 压缩率；level 9 多花 26 倍换 0 |
| `maxCompressBytes` | 单包上限（护 EventLoop） | **65536** | 只有确认"大包也要压"才调高，且要同时评估 EventLoop 抖动（同步 deflate 1 MB ≈ 1 ms 阻塞） |

**建议的起始配置**（决定开之后）：

```yaml
transportEngines:
  - className: ...
    port: 7000
    compression:
      enabled: true
      level: 1
      minBodyBytes: 512
      maxCompressBytes: 65536
```

### 七·四、开了之后怎么验证（三步）

| 步 | 看什么 | 判据 | 动作 |
|---|---|---|---|
| 1 | `EngineMetrics.onCompressedFrame(ok, wireBytes, plainBytes)` 累计的 **`plainBytes / wireBytes`** | **< 1.3x** | 压不动 → **关掉** |
| | | 1.3–2x | 只有出口紧张时保留 |
| | | **> 3x** | 明确划算 → 保留 |
| 2 | **进程 CPU 增量** | 每 1000 响应 > 100 ms | 查是不是"压不动的大包白花"（看 `onCompressedFrame(false)` 计数） |
| 3 | **出口字节曲线**：`EngineMetrics.onOutboundBytes` 累计值（或网卡出口） | 开压缩后**没降** | 说明压不动，别再投入；把 `minBodyBytes` 调高或关掉 |

`onCompressedFrame(false)` 是"压完发现更大所以回落"的计数 —— 它**不为 0 就说明有白花**，
而白花的大小可以按七·一表里"随机 8 KB = 100 µs"估。

**在压测端把这三个数跑出来**（2026-12-10 接通，判据已落进 `conclusion.txt`）：

```
--server-compression=true                    # 只开服务端出站压缩（b 组）
--server-compression=true --compress-min-bytes=512   # 两端全开（c 组）
--compress-min-bytes=512                     # 只开客户端上行（服务端只解压不压，用来单独量上行收益）
```

`conclusion.txt` 里 `帧压缩实测` 一行给出上行/下行被压成 103 的帧数比，`服务端指标（EngineMetrics 探针）`
一行给出 `onCompressedFrame` 的 ok/fail、`onCleartextCmdPbRequest` 与 `onOutboundBytes` 累计值 ——
七·四表里第 1、3 步要的数都在这一行里。三组对照的完整读法与留底见
`windowbench/docs/04-own-engine-baseline.md` 十一·四。

### 七·五、**不要**这么配（实测过的三种错法）

| 配置 | 症状 | 原因 |
|---|---|---|
| `minBodyBytes: 0` | CPU 飙升、带宽几乎不变 | 小包也压：64 B 压完还多 5 字节头 |
| `level: 9` | CPU 涨 3–30 倍，压缩率不变 | level 对 protobuf 几乎无效（2.07x vs 2.06x） |
| `maxCompressBytes: 1048576` | EventLoop 偶发长尾 | 1 MB 同步 deflate ≈ 1 ms，且在 IO 线程上 |

### 七·六、不确定时的最稳做法

**先不开，只观测一周。** `onCleartextCmdPbRequest`（明文 CmdPb 计数）与
`onOutboundBytes`（出站字节，七·七）已经在跑，它们和网卡出口曲线一起看，就能回答"该不该开" ——
但**先把闸门一算掉**：

1. 记下链路容量 C（云控制台的出口带宽上限，或专线承诺速率），
2. 用七·一表里对应载荷的 `B*` 和它比：**C ≥ B\* 就到此为止，后面三条都不用看**。

C < B\* 之后再看利用率：

- 利用率 < 30% → **不压也是一种正确配置**（CPU 省下来给业务）；
- 利用率 > 70% + `cleartext` 在下降（客户端在升级）→ 该开；
- 利用率 > 70% 但 `cleartext` 不动（客户端不升级）→ 换思路（减小载荷、改协议、加带宽），别指望压缩。

### 七·七、观测：`onOutboundBytes` 已补（2026-12-10）

**原来的缺口**：`onOutboundFrame(msgType, recipients)` 只有收件人数，没有字节数，于是
"出口利用率"只能从网卡/云监控读，"压缩省了多少带宽"只能从 `onCompressedFrame` 反推
**入站**侧 —— 而压缩的收益恰好在**出站**。

**现在已补**：`EngineMetrics.onOutboundBytes(int bytes)`，在
`SessionManager.sendResponseToSession` 里、`writeOutByteBuf` **之前**取
`byteBuf.readableBytes()` 上报。口径三条（都写进了接口 javadoc）：

1. **一帧一次**（一个收件人一次；广播 N 人 = N 次）。与 `onOutboundFrame` 的
   "每次响应一次"口径不同，**两者不能相加**。
2. **整帧字节** = 长度前缀(4) + 类型(1) + 体；**压缩生效时是压缩后的值** —— 这正是要比的数字。
3. **不含** TCP/IP 头、KCP 分片/重传、AEAD 的 nonce+tag。所以它与网卡计数有差距（差距 = 下层开销）；
   要算"链路利用率"用网卡/云监控，要算"压缩省了百分之几"则它是对的（前后两帧的下层开销相同）。
   已关闭的会话（这帧没写出去）与 UDP/KCP ACK 不在其中。

**这样就能直接算利用率**：

```
出口利用率 ≈ Σ(onOutboundBytes) / 采样秒数 / 链路容量 C
压缩省下的比例 = 1 − Σ(压缩后字节) / Σ(同批明文等价字节)
```

第二个式子的分子分母**分别**在 `compression.enabled` 开/关两段窗口里取（同一时段、同一负载），
不要试图从一次运行里拆 —— `PeerSupportsCompression` 是单向锁存的，一条连接不会来回切。

**仍然没有的**：`onOutboundBytes` 不区分类型（要按类型拆就自己加标签），
也不含下层开销 —— 需要的话在采集端用"网卡字节 − 本指标"反推 KCP/AEAD 的放大比例。

**可直接跑的样例（2026-12-11）**：`engine-demo` 里的
`com.zyd.game.engine.demo.metrics.RateLoggingMetrics` 把上面两条式子做成了代码 ——
回调里只做 `AtomicLong` 累加（零分配、不拼串、不抛异常），另起一个 daemon 线程每秒打印
「出口 / 压缩 / 灰度」三行；`RunEngine --metrics` 打开，**默认不注册**（未注册时仍是 `NOOP`，
热路径零开销，基线与未接监控时逐字节可比）。它的压缩比口径与
`windowbench/docs/04-own-engine-baseline.md` 一致：**窗口内没有压缩帧时打 `n/a`**，不是 `0.00x`
（「没有压缩帧」与「压缩没效果（`1.00x`）」是两件事，混写会让人去查一个不存在的问题）。

## 八、双端改造清单与上线顺序（这条最重要）

设计上让**服务端可以先上线，而且上线后行为完全不变**，办法是 **响应跟随请求**：

> 只有在"**请求是压缩帧**"时，服务端才对这条响应启用压缩；请求是明文 → 响应也是明文。

这样上线顺序被钉死成三步，任何一步都不会造成"连不上"：

| 步骤 | 改什么 | 上线后可观测的现象 | 回滚方式 |
|---|---|---|---|
| **S1：服务端只加解压** | engine：识别 103、解压、按内层类型分派；`enabled` 仍可 false（只解压不压缩） | 客户端不发压缩帧 → 线上字节与今天一致；`decompressFailures=0` | 无行为变化，无需回滚 |
| **S2：客户端开始发压缩** | 客户端（`windowbench` 的 `PbCodec` + 外部客户端）：请求超过阈值时发 103 | 服务端 `compressedRequests` 计数上升；带宽下降；`decompressFailures` 必须为 0 | 客户端开关一关即回到明文 |
| **S3：服务端出站压缩** | 端点 `compression.enabled: true`（**已实现**） | 发过 103 的连接收到压缩响应；只发明文的仍是明文 | 改配置重启 |

**外部客户端要交付的契约**（给客户端团队的最小清单，照抄即可实现）：

1. 发：消息体 ≥ 阈值时，把 `[原类型][消息体]` 压成 103 帧（第三节的布局）；
2. 收：遇到 103 → 先解压，再按"内层类型"走原有解析；解压后长度必须等于声明值；
3. 上限：解压后 ≤ 1 MB（否则丢弃整帧）；不解压套压缩；
4. 开关：能一键关掉出站压缩（灰度回滚用）。

**为什么不选"服务端先压缩、客户端后支持"**：那是唯一会造成"连不上"的顺序（客户端见到 103 会当未知类型）。
响应跟随请求把这条路堵死了。

## 九、测试计划与实际落地的用例（每条都能失败）

| 计划里的用例 | 实际落地的名字 | 守什么 |
|---|---|---|
| `FrameCompressionCodecTest` | `CompressedEnvelopeTest`(10) | 往返/空体/单层/上限/声明不符/截断/损坏/炸弹 |
| — | `CompressedFrameBudgetTest`(5) | `peekDeclaredLength` 语义、会话预算边界、正常流量不被拒 |
| — | `ProcessInflateBudgetTest`(5) | 进程级上限、窗口重置、200 会话合力只能放行 64 MB |
| — | `CleartextCmdPbMetricTest`(3) | 灰度判据：明文 CmdPb 计数、压缩帧与心跳不计入 |
| — | `DecompressFailureCountingTest`(4) | 逐次累加、**成功清零**（"连续"的语义）、达阈值可观测、好坏交替不触发 |
| — | `ResponseFrameCompressorTest`(11) | `+5` 判据、上下界、已是 103 不套、配置校验 |
| `CompressedWireInteropTest`(windowbench) | `MessageCodecCompressionTest`(21) | 关闭时逐字节一致、线格式逐字节、单层/超上限/损坏、`maybeCompress`/`unwrap` 的"原数组"语义 |
| — | `GameServerConnectionTest` 的 2 条（2026-12-10 加） | 默认（不调 setter）上行与 `encode` **逐字节一致**；给了阈值后确实发 103 且往返成功 |
| — | `RunOwnEngineBaselineOptionsTest` 的 13 条 | 开关参数校验、`compression` 段只在开启时写、TCP 只写一个端点、认领帧永不压、`parseBody` 先解包再判类型 |
| 端到端 | `CmdPbEndToEndRoundTripTest` 的 2 条（该类共 3 条，另 1 条是明文基线） | 压缩请求→解密响应、响应跟随请求（双连接对照） |
| `TransportCompressionConfigTest` | 并入 `ResponseFrameCompressorTest#configValidationFailsFastWithActionableMessage` | 非法 level / minBodyBytes / maxCompressBytes 的点名消息 |
| 出站字节观测（七·七） | `EngineMetricsWiringTest#outboundBytesMatchWireBytes` | `onOutboundBytes` 累计值必须 **等于客户端在线上实收的整帧长度**（差一个字节就算红） |

**已做过的敏感性验证（1:1，都实测过）**：
① `worthCompressing` 去掉 `+5` → 边界用例红；
② 关掉 `processOneMessage` 的解包分支 → 端到端红（103 无处理器 → 连接被关）；
③ 去掉 `peerSupportsCompression()` 判断 → 明文连接收到 `expected:<2> but was:<103>`；
④ `tryAcquire` 恒返回 `true` → 进程预算 3 条红；窗口重置删掉 → `windowResetsAfterOneSecond` 红。
⑤ 把"解压成功清零"的 `set(0)` 删掉（改成累计）→ `DecompressFailureCountingTest` 2 条红。
⑥ 把 `onOutboundBytes` 的 `readableBytes()` 改成 `readableBytes() - 5`（漏掉帧头）→
   `outboundBytesMatchWireBytes` 红（`metric=1, wire=6`）—— 这条证明"少算 4 字节"会被抓住，
   而不只是"有没有调"。还原后先删 `target/classes` 再跑，避免复用旧 class 得到假绿。

**教训（都踩过）**：判据一旦依赖真实 Deflate 比例就<b>撞不出边界</b>（第一次注入没红），
必须抽成纯函数（`worthCompressing`）才能 1:1；端到端用例的响应体必须够大，
否则 `+5` 回落会让"该压却没压"永远观察不到（第一次端到端也因此没红）。

## 十、风险与失效条件

| 风险 | 处理 |
|---|---|
| CPU 反被吃满（小包多、阈值配低） | `minBodyBytes` 默认 **512**（2026-12-09 按实测从 128 上调，见第六节的 ns/节省字节）；`maxCompressBytes` 默认 64 KB；<b>解压</b>侧另有会话 + 进程两道预算（五·一） |
| **压不动却白花 CPU**（随机/已加密/已压缩内容） | 判据会回落到明文，但 deflate 已经花掉（64 KB 白花 1.43 ms）。`minBodyBytes` **看不出熵**，只能靠"默认关闭 + 运维知道自己在压什么" |
| 多连接合力打满 CPU | 进程级预算 64 MB/秒（约单核 6.4%），见五·一 |
| 解压炸弹 | 上限 + 边解边校验 + 单层限制（第五节） |
| 一对客户端实现有 bug | 偶发：丢帧 + WARN（不关会话）；**连续 10 次**：按 `ILLEGAL_REQUEST` 关会话（请求永远无响应比掉线更难发现） |
| 压缩率不及预期（PB 二进制小包） | 由 `+5` 判据自动回落，不产生额外字节 |
| EventLoop 被大包同步压缩卡住 | `maxCompressBytes` 上限，超过直接不压 |

**失效条件**：若将来在传输层统一启用了 TLS 且客户端普遍走 TLS，压缩仍有价值（TLS 不压缩应用数据），
但**顺序**要先压后加（先压缩再加密）；若将来改用 HTTP/2 或 QUIC 这类自带压缩/拥塞控制的协议，
本设计应作废，改用协议自带的机制。

## 十一、工作量估计（按上面三步拆分）

| 步骤 | 内容 | 规模 |
|---|---|---|
| S1 | `CompressedEnvelope` 编解码 + 入站分派 + 上限校验 + 4 组用例 | engine 侧约 400 行（含用例），不动协议其它部分 |
| S2 | 客户端 `PbCodec` 的对称实现 + 互调用例 | windowbench 侧约 150 行 + 外部客户端各自实现 |
| S3 | 配置键 + 启动期校验 + 出站压缩（**已完成**）；`strict` 改为连续失败阈值（**已完成**）；`requireCompressedRequests` 改用 `onCleartextCmdPbRequest` 指标（**已完成**） | 约 100 行 |

**建议**：只做 S1 就能先落地（行为零变化、可测、可回滚），S2 需要客户端团队排期。
