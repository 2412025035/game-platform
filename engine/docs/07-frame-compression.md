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


> **LLM 导航（2026-12-29 重组，LLM 先读）**：本文件是入口（§一–§四 目的/约束/线格式/发送端规则；§八–§十一 改造清单/测试/风险/工作量 + 目录）；详细设计拆到 `engine/docs/frame-compression/`，小节号沿用原文。
>
> | 章节 | 文档 | 内容 |
> |---|---|---|
> | §一–§四、§八–§十一 | 本文件 | 目的、硬约束、线格式、发送端规则、双端改造清单、测试、风险、工作量 |
> | §五–§六 | `engine/docs/frame-compression/security-and-config.md` | 安全边界、配置键 |
> | §七 | `engine/docs/frame-compression/tuning.md` | 调参与"开不开"决策指南 |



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
