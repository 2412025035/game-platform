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
>   守卫：`MessageCodecCompressionTest`（12 条：关闭时逐字节一致、阈值、头开销回落、
>   序号帧、线格式逐字节、单层/声明不符/超上限/损坏/混合流）。
>   1:1 敏感性：把 `+ 5` 去掉 → `worthCompressingCountsTheFiveByteHeader` 红；
>   把"关闭短路"删掉 → `compressionOffIsByteIdenticalToLegacy` 红。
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
> **尚未实现（明确记录，不是遗漏）**：
> - `requireCompressedRequests`（服务端强制要求压缩请求）与 `strict`（解压失败关会话）：**刻意不做** ——
>   前者只对"全员升级的内网客户端"有意义，一旦配错就是全体连不上；后者会把"客户端小 bug"
>   放大成"玩家掉线"。两者都需要灰度数据支撑，等真实部署提出需求再加。
> - 压测主循环没有把 `encodeMaybeCompressed` 的 `minBodyBytes` 接出来（base 线必须默认不变）；
>   要开压缩需在调用点显式传 `> 0`。
> - 解压上限仍是常量 1 MB（`CompressedEnvelope.DEFAULT_MAX_PLAIN_BYTES`），没有做成配置键。
>
> 下面是完整设计（含未实现部分），改动前先读完第一节到第七节。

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
所以"压了是否更小"必须**实测判断**（第四节），默认阈值 `minBodyBytes = 128`。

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
2. `解压后长度` 必须 **≤ `maxDecompressedBytes`**（默认 1 MB），否则拒绝（这是**解压炸弹**的唯一防线：
   1 万字节的 Deflate 可以解出 1 GB）。
3. **边解边校验**：解出的累计长度一旦超过声明值立即停止并拒绝，不等解完再比。
   `Inflater.inflate` 返回 0 且未结束 = 数据被截断 → 拒绝。
4. 拒绝是**关会话**（`SessionCloseReason.ILLEGAL_*`，新增一个原因）还是**丢帧计数**：
   默认**丢帧 + 计数器 + WARN 日志**，因为压缩帧格式错说明对端实现有问题，关会话会让"客户端小 bug → 玩家掉线"；
   由端点配置 `compression.strict = true` 时可改为关会话（内网自研客户端建议开）。
5. 解压失败**绝不**回退成"把压缩数据当明文解析"（那样会把一个解析错误变成一条垃圾业务消息）。

### 五·一、每会话解压预算（2026-12-09 补，实测依据）

**问题**：入站单帧上限默认 8 KB（`tcpInByteNumLimit`），而解压上限是 1 MB —— **128 倍放大**。
实测 inflate 约 **1 GB/s**（64 KB ≈ 52 µs），所以单帧解 1 MB 只花 ~1 ms，
但攻击者每秒发几百帧就能把 EventLoop 占满。单帧上限挡不住"量"。

**做法**：`SessionImpl.tryChargeInflate(declared)` 在 **inflate 之前**扣预算
（`CompressedEnvelope.peekDeclaredLength` 只读 5 字节头部、不解压），
上限 `INFLATE_BUDGET_BYTES_PER_SECOND = 8 MB/秒/会话`。超预算 → **丢这一帧** + WARN，
不关会话（与"格式错丢帧"同一处置）。

**为什么是 8 MB/秒**：把单会话 inflate 成本钉在 ~8 ms/秒（单核 1% 以内），
而正常玩法一秒的上行总量是几十 KB 量级 —— 留了两个数量级的余量（`CompressedFrameBudgetTest`
有一条"50 帧 × 64 KB = 3.2 MB 不得被拒"的用例，就是这个余量的判据）。

**已知不足**：预算是**按会话**的，分布式压测/肉鸡可以靠开很多会话线性放大。
要彻底封住需要进程级总量预算（或反向代理层的速率限制），当前没做 —— 记在这里，别当成已解决。

## 五·二、接收端拒绝规则汇总

1. 只接受**一层**（内层类型 = 103 → 拒绝并计数）。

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

**默认值来自实测（2026-12-09，单线程预热后，JDK 25）**：

| 载荷 | 大小 | 压缩比 | deflate | ns / 节省字节 |
|---|---|---|---|---|
| protobuf 风格 | 124 B | 1.23x | 6.5 µs | ≈283 |
| protobuf 风格 | 249 B | 1.48x | 10.4 µs | ≈282 |
| protobuf 风格 | 510 B | 1.58x | 14.2 µs | ≈76 |
| protobuf 风格 | 4 KB | 1.89x | 220 µs | ≈30 |
| protobuf 风格 | 64 KB | 2.07x | 4.61 ms | ≈3.5 |
| 文本型（JSON 风格） | 4 KB | 43.6x | 19 µs | ≈0.11 |
| **随机/已压缩** | 4 KB | **1.00x（回落）** | 70 µs | **白花** |
| **随机/已压缩** | 64 KB | **1.00x（回落）** | **1.43 ms** | **白花** |

**"压缩比不压缩更低效"是真实存在的**，有两种形态：
1. **压不动**（随机字节 / 已加密 / 已压缩的图片 base64）：压缩比 0.74–1.00x，判据会回落到明文，
   但 **deflate 的 CPU 已经花掉了** —— 64 KB 白花 1.43 ms。`minBodyBytes` 只看大小、**看不出熵**，
   所以这条只能靠"默认关闭 + 运维知道自己在压什么"来防。
2. **压得动但不值得**：124 B 的 protobuf 省 23 字节要花 6.5 µs。带宽是不是瓶颈决定了这笔买卖划不划算 ——
   所以默认值取保守侧（`minBodyBytes = 512`），并且**默认关闭**。

`level` 的实测（同一份代码，64 KB）：文本型 level 1 = 120x / 0.13 ms、level 6 = 238x / 0.27 ms；
protobuf level 1 = 1.92x / 1.07 ms、level 6 = 2.07x / 4.61 ms、level 9 = 2.06x / **27.9 ms**。
压缩跑在 EventLoop 上，CPU 是更稀缺的一侧，所以默认 **1**。

`Deflater` 复用的实测收益只有 **3–4%**（510 B: 14.2 → 14.9 µs），
因为 zlib 的流创建远小于压缩本身 —— 所以代码里**没有**做 ThreadLocal 缓存（少一处状态管理）。

判据（写进 `ConfigWiringGuard` 那类用例的统一口径）：
**配了就必须生效** —— `enabled: true` 时若 `Deflater` 初始化失败（例如 JVM 被裁剪掉 `java.util.zip`），
必须在**启动期**抛并点名端点与键，不允许"悄悄不压"。

## 七、双端改造清单与上线顺序（这条最重要）

设计上让**服务端可以先上线，而且上线后行为完全不变**，办法是 **响应跟随请求**：

> 只有在"**请求是压缩帧**"时，服务端才对这条响应启用压缩；请求是明文 → 响应也是明文。

这样上线顺序被钉死成三步，任何一步都不会造成"连不上"：

| 步骤 | 改什么 | 上线后可观测的现象 | 回滚方式 |
|---|---|---|---|
| **S1：服务端只加解压** | engine：识别 103、解压、按内层类型分派；`enabled` 仍可 false（只解压不压缩） | 客户端不发压缩帧 → 线上字节与今天一致；`decompressFailures=0` | 无行为变化，无需回滚 |
| **S2：客户端开始发压缩** | 客户端（`windowbench` 的 `PbCodec` + 外部客户端）：请求超过阈值时发 103 | 服务端 `compressedRequests` 计数上升；带宽下降；`decompressFailures` 必须为 0 | 客户端开关一关即回到明文 |
| **S3：服务端强制（可选）** | 端点 `requireCompressedRequests: true` | 明文请求被拒（**只对已经全员升级的内网/自研客户端开**） | 改配置重启 |

**外部客户端要交付的契约**（给客户端团队的最小清单，照抄即可实现）：

1. 发：消息体 ≥ 阈值时，把 `[原类型][消息体]` 压成 103 帧（第三节的布局）；
2. 收：遇到 103 → 先解压，再按"内层类型"走原有解析；解压后长度必须等于声明值；
3. 上限：解压后 ≤ 1 MB（否则丢弃整帧）；不解压套压缩；
4. 开关：能一键关掉出站压缩（灰度回滚用）。

**为什么不选"服务端先压缩、客户端后支持"**：那是唯一会造成"连不上"的顺序（客户端见到 103 会当未知类型）。
响应跟随请求把这条路堵死了。

## 八、测试计划（每条都要能失败）

| 用例 | 守什么 |
|---|---|
| `FrameCompressionCodecTest`（新，engine） | 往返：体长 {0,1,127,128,1024,64KB} 压→解一致；`+5` 判据（压完更大 → 发原帧）；不可压载荷（随机字节）回落 |
| 同上 | 拒绝：内层类型 103、声明长度 > 上限、声明长度 ≠ 实际、截断、非法 Deflate 流 |
| 同上 | **解压炸弹**：10 KB 压出 100 MB 的样本 → 必须在上限处停止（断言用时 < 50 ms，防"先解完再比"） |
| `CmdPbEndToEndRoundTripTest` / `UdpTransportRoundTripTest`（既有） | 默认配置下**线上字节逐字节不变**（这条不许改断言） |
| `CompressedWireInteropTest`（新，windowbench） | 两端都启用时 CmdPb/KCP 往返一致；一端不启用时仍能通（明文） |
| `TransportCompressionConfigTest`（新） | 配了必须生效、缺键默认关闭、非法 level 启动期失败并点名端点 |

**敏感性验证**（落地时必须做，写进用例 javadoc）：
① 把"压完更大也照发"的判据改成 `compressedLen < bodyLen` → 小包用例红；
② 把解压上限判断放到解完之后 → 炸弹用例超时/内存红；
③ 把响应跟随请求改成"服务端一律压缩" → 明文客户端互调用例红。

## 九、风险与失效条件

| 风险 | 处理 |
|---|---|
| CPU 反被吃满（小包多、阈值配低） | `minBodyBytes` 默认 128；`maxCompressBytes` 默认 64 KB；上线后看 `compressedBytes / uncompressedBytes` 与 CPU |
| 解压炸弹 | 上限 + 边解边校验 + 单层限制（第五节） |
| 一对客户端实现有 bug | 默认"丢帧 + 计数 + WARN"，`strict` 才关会话 |
| 压缩率不及预期（PB 二进制小包） | 由 `+5` 判据自动回落，不产生额外字节 |
| EventLoop 被大包同步压缩卡住 | `maxCompressBytes` 上限，超过直接不压 |

**失效条件**：若将来在传输层统一启用了 TLS 且客户端普遍走 TLS，压缩仍有价值（TLS 不压缩应用数据），
但**顺序**要先压后加（先压缩再加密）；若将来改用 HTTP/2 或 QUIC 这类自带压缩/拥塞控制的协议，
本设计应作废，改用协议自带的机制。

## 十、工作量估计（按上面三步拆分）

| 步骤 | 内容 | 规模 |
|---|---|---|
| S1 | `CompressedEnvelope` 编解码 + 入站分派 + 上限校验 + 4 组用例 | engine 侧约 400 行（含用例），不动协议其它部分 |
| S2 | 客户端 `PbCodec` 的对称实现 + 互调用例 | windowbench 侧约 150 行 + 外部客户端各自实现 |
| S3 | 配置键 + 启动期校验 + `requireCompressedRequests` | 约 100 行 |

**建议**：只做 S1 就能先落地（行为零变化、可测、可回滚），S2 需要客户端团队排期。
