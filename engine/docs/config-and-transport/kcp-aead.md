# engine 文档 §二十二·七–二十二·九：KCP 上的 AEAD、每会话密钥与多分段

> **来源（2026-12-29 重组）**：原 `engine/docs/03-config-and-transport.md` §二十二·七–§二十二·九，正文原样迁移，小节号沿用。
> 入口与目录见 `engine/docs/03-config-and-transport.md`；跨文件引用仍按原小节号在入口目录里定位。

### 二十二·七、AEAD over KCP（2026-10-17，默认关闭）

**配置**：`transportEngines[].kcp.aead`（`key` = 32 字节 hex / 64 字符，`keyId` 默认 1）。
不写 = 明文。**写了就必须生效**：缺 key / hex 非法 / 长度错 / keyId 非正数 → 启动期失败并点名
`kcp.aead.key` —— 与 TLS 同一条红线（绝不静默退回明文）。

**实现**：`transport/kcp/KcpAead.java`（AES-256-GCM，JDK 自带）。

- **加密在“数据报”层**，不是消息层：KCP 的 ACK/重传/窗口都按分段算，若先解密才能确认，
  传输层与业务层就耦合了。加密/解密对 KCP 完全透明，所以明文与加密的可靠性行为一致
  （这是“两种模式可对比”的前提）。
- **线上格式**：`[1字节版本][4字节keyId][12字节nonce][密文][16字节tag]`，
  AAD = 版本 + keyId + nonce。**conv 在密文里**：先按 keyId 选钥匙、解密，再按明文里的 conv
  找会话 —— 将来换成每会话密钥时格式不用改。
- **nonce 唯一性是 GCM 的红线**：每条会话一个 `Outbound` = 8 字节随机前缀 + 4 字节递增计数器
  （2^32 个数据报，耗尽换前缀）。**不要**改成“每包 SecureRandom”（热路径熵读取比 AES-NI 还贵）。
- **重放不做窗口**：KCP 自己按 sn 去重/丢旧包；身份与一次性边界由认领凭证负责。
- **MTU 预算**：每个数据报多 33 字节，所以启用 AEAD 时 `kcp.mtu <= 1467`
  （`mtu + 33 <= 1500`）——越界启动期失败。接收缓冲也按 `mtu + 33` 设
  （少算它 = 每个加密数据报都被内核截断，Netty 不报错）。

**计数（排查“加密配错了”的唯一线索）**：`KcpSessionManager.droppedUndecryptableDatagrams()`。
它与 `droppedMalformedMessages` **分开**：后者是客户端组包问题，前者几乎只有三种原因
（密钥/keyId 不一致、明文客户端连了加密端点、有人在乱发）。合成一个数会让“加密配错”
表现成“网络坏了”。解不开时**还找不到会话**（conv 在密文里），所以 WARN 按端点限流。

**实测（2026-10-17，回环，4 连接，3 次重复取中位）**：

| 场景 | 吞吐中位 | p50 | p99 | 失败 |
|---|---|---|---|---|
| KCP 明文 | **18 540 往返/秒**（极差 16 713~19 207） | 195~206us | 479~671us | 0 |
| KCP + AEAD | **15 949 往返/秒**（极差 13 573~16 942） | 221~247us | 511~959us | 0 |

**读法**：加密的代价约 **14% 吞吐 + 25~40us p50**（AES-GCM + 一次复制 + 33 字节）。
broadcast + 10% 丢包、加密后仍是 **200 帧/秒、0 丢帧、p99 34.8ms**（与明文 43ms 同量级，
差异在单次运行的极差内）。**结论：AEAD 没有改变 KCP 的可靠性行为，只加了固定成本。**

**踩过的坑（已修，重要）**：**客户端也必须有 KCP 时钟**。第一版压测端在等响应时一直阻塞在
`socket.receive(整个 timeout)`，KCP 的 `update` 只在“收到包/发帧”时调用 —— 于是**丢掉的请求
永远不会重传**，一次丢包就变成“整条连接超时”。AEAD 的“篡改一个数据报”用例把它暴露出来
（服务端丢弃篡改包，客户端不重传 → 5 秒超时）。修法：等待期间用短超时（10ms）轮询并调用
`update + flush`；只有**总截止时间**到了才算超时。这条同样适用于任何 KCP 客户端。
### 二十二·八、每会话密钥（`kcp.aead.perSessionKeys`，2026-10-17）

**配置**：`kcp.aead.perSessionKeys: true`（**必须同时配 `key`** —— PSK 是派生的根）。
默认 `false` = 所有会话共用 PSK。

**算法（两端必须逐字节一致，改它等于改协议）**：
```
PRK   = HMAC-SHA256(PSK, 登录凭证 16 字节)
OKM   = HMAC-SHA256(PRK, "kcp-aead-v1" || 0x01)      // 32 字节会话密钥
keyId = 前 4 字节(HMAC-SHA256(PRK, "keyid:" + n)) & 0x7FFFFFFF
        取第一个非 0 且不等于 PSK keyId 的值
```
实现：`transport/kcp/KcpSessionKeys.java`；服务端登记表：`KcpSessionKeyRegistry`（引擎级）。

**生命周期**：
- 业务登录（`completeLogin`）签发 16 字节凭证时，服务端顺带派生并登记密钥
  （`TransportManager.getKcpSessionKeyRegistry()`，多个端点不同 PSK 时一条凭证派生多把）；
- 客户端用同一张凭证 + 同一个 PSK 算出同一把钥匙（压测端/将来 SDK 都调 `KcpSessionKeys.derive`）；
- **可靠会话关闭**时由 `KcpSessionManager.onReliableSessionClosed` 摘掉（与认领凭证同一时点）；
  兜底：容量 10 万条（满了淘汰最老）、最大存活 24 小时（事件丢了也不会只增不减）。

**keyId 冲突**：keyId 是派生的 31 位值，10 万会话按生日问题约有 2 次冲突。
**不能覆盖**：同一个 keyId 允许挂多条密钥，入站路径逐个尝试解密；出站用“解开入站数据报的那把钥匙”
（`KcpSessionImpl.setAeadKey`），所以不会用错钥匙。

**安全边界（别高估）**：
- PSK 仍是根：客户端必须持有它才能派生。它是“PSK 的加固版”，不是“完全不用 PSK”。
- 凭证走可靠通道：**TLS 下凭证不可窥探**；明文 TCP 下凭证可能被旁观，但旁观者仍需 PSK 才能派生。
- PSK 保留为兜底（未登录前的首包、老客户端），所以开启每会话密钥是**向后兼容**的。

**测试**：`KcpSessionKeysTest`（6：两端一致 / 不同凭证 / 不同 PSK / keyId 不等于 PSK / 长度错 / 确定性）、
`KcpPerSessionKeyTransportRoundTripTest`（3：登录派生 → 认领 + 心跳走会话密钥；可靠会话关闭 → 密钥被摘；
错误派生密钥 → 无响应且计数增长）。

**客户端切换密钥的坑（实测）**：切钥匙前要把**用旧钥匙加密的在途数据报**收干净
（测试里的 `drainPending`）。否则旧钥匙的 KCP ACK 会在切钥匙后被当成“解不开”的数据报。
真实客户端要么先排空，要么在过渡期同时接受新旧两把钥匙。

**怎么确认它在生效（别只看配置）**：这条开关的数据路径与全局 PSK **完全相同**（同一把 AES-GCM、
同一份线上格式、同样的 33 字节开销），所以**吞吐上看不出差别** —— 只能靠两处证据：
- 启动日志：`<KcpNettyEngine> KCP 按需推进已启用（… 加密=AEAD/AES-256-GCM（keyId=7，每会话密钥：
  PSK 只作 HKDF 的根，业务数据报用登录时派生的那把））`；配了但没写 `perSessionKeys` 时是
  `全局 PSK`。**少了这半句就分不清这一轮用的是哪种口径**（2026-10-19 补上）。
- 压测端：`--kcp-aead-per-session=true`（必须与 `--kcp-aead-key` 一起用），
  留底目录与历史表写成 `kcp+aead-session`，`engine-config/transport.yaml` 里有
  `perSessionKeys: true` —— 三处都能自证。
- **实测（2026-10-19，回环，4 连接 × 5s，repeat=1，两次）**：**16 188 / 15 585 往返/秒**
  （p50 215~219us、p99 607~639us）、失败 0、认领 4/4 成功 —— 与全局 PSK 的 15 949（3 次中位）
  在同一档，符合“只换了钥匙、没换路径”。
  认领能成功本身就是证据：客户端从登录凭证派生出钥匙后才发第一个数据报，
  而服务端只有登记过派生钥匙才解得开（派生 keyId ≠ PSK keyId，用 PSK 解会直接失败）。
### 二十二·九、一个数据报里装几个分段（2026-10-23 实测：决定「`KcpOutput` 合并」这条待办的前提）

**为什么量它**：交接文件里登记过一条待办「`KcpOutput` 从『每段一次』改成『按包缓冲』，直接抬高
单线程上限」，但同一份文件里也记着**两次合批实验都是负收益**（单端点推送 61k → 37k → 55k 帧/秒）。
在动手改之前必须先回答一个事实问题：**现在每个数据报到底装了几段？**

**怎么量的**：`com.zyd.game.engine.transport.kcp.tools.KcpDatagramPackingReport`（engine 测试树，
只读测量、不改生产代码）。它起真实引擎，在客户端侧按 KCP 头（24 字节）逐段解析**服务端→客户端**的
每个数据报，统计「数据报数 / 分段数 / PUSH 与 ACK 的构成」。参数取引擎默认（`mtu=1400` /
`interval=10` / `fastResend=2` / `nc=1` / `wnd=128/128`），报文是 5 字节心跳帧。
留底：`game-platform/windowbench/results/2026-10-23_124639-kcp-datagram-packing/`。

| 场景 | 消息数 | 数据报 | 分段 | PUSH | ACK | 数据报/消息 | 平均段/报 |
|---|---|---|---|---|---|---|---|
| A 引擎 pingpong 串行（一次一条、等响应） | 200 | **400** | 400 | 200 | 200 | **2.00** | 1.00 |
| B 引擎突发 50 条（不等响应） | 50 | **100** | 100 | 50 | 50 | **2.00** | 1.00 |
| C 裸 KCP：10 条消息**一次 flush** | 10 | 1 | **10** | 10 | 0 | 0.10 | 10.00 |
| D 裸 KCP：收 10 报后**只 flush 一次** | 10 | 1 | **10** | 0 | 10 | 0.10 | 10.00 |

**读法（这条比数字重要）**：

1. **（2026-10-23 改前）现状是「一个数据报一个分段」**，但原因**不是** `KcpOutput` 按段回调 —— `Kcp.flush()`
   本来就会把待发的分段攒到 `mtu` 再回调。真正的原因是**每个 flush 时只有一条待发消息**：
   引擎的 `writeOutByteBuf` 每条消息投递一个「send + flush」任务，所以攒不到东西。
   **这张表是改前的口径**；改后见下面第 3 条（A/B 变成 1.00 报/消息、2 段/报）。
2. **（改前）请求-响应是 2 个数据报，不是 1 个**：`KcpInboundHandler` 在 `input` 之后**立刻 flush**
   （把 ACK 单独发出去），业务响应随后在自己的任务里再 flush 一次。A/B 的 400/100 就是这么来的
   —— 每个数据报恰好 1 段，PUSH 与 ACK **完全没有搭同一班车**。
3. **协议层完全能合并**：C/D 证明「10 条消息 / 10 个 ACK」可以装进**一个**数据报
   （`mtu=1400`、5 字节消息时理论上限约 48 段；压测端 64B 帧约 15 段）。
   所以「合并能省 syscall」这句话在协议层是成立的，**缺的是让多条消息在同一个 flush 里碰头**。

**对那条待办的影响**：

- 「把 `KcpOutput` 改成按包缓冲」**单独做没有收益** —— 它已经是按包回调，问题在调用时机；
- 想真正合并，只能让**同一会话的多条消息落在同一次 flush**（跨消息攒），而这正是
  §0.33 / §0.34 两次实测**负收益**的做法（入站读与出站在同一条 EventLoop 上，长任务读不到 ACK
  → 对端判定丢包 → 重传放大）；
- **已落地（2026-10-23）的低风险变体**：**入站产生的 ACK 不再立刻 flush**，搭下一次出站的班车
  （业务响应或 10ms 定时器）。实测 **2.00 报/消息 → 1.00 报/消息**（每报 2 段：PUSH + ACK），
  即每个请求-响应在服务端少一个数据报（约 52 字节线上开销 + 一次 syscall）。
  **吞吐测不出差异**：4 连接 × 5s × 3 次重复，延后 **22 242** / 立刻 **21 845** 往返/秒，
  差异在重复极差（±5%~19%）内；`--in-flight=16` 同档（22 284 vs 21 420）。
  代价是纯 ACK 场景确认最多晚一个 `kcp.interval`（默认 10ms；RTO 最小值 100ms，留有余量）。
  **2026-12-27 收口**：A/B 结论已定，临时退回开关已随 P2 D7 删除，现固定为「不立刻 flush」。留底：`platform-results/2026-10-23_124639-kcp-datagram-packing/`
  （`packing.tsv` / `packing-defer.tsv` / `ack-piggyback-comparison.tsv`）。

**复现**：

```powershell
$env:JAVA_HOME='<user-home>\.jdks\ms-25.0.4.1'; $env:PATH="$env:JAVA_HOME\bin;$env:PATH"
cd <repo>\platform
mvn -B -o -pl engine test-compile
mvn -B -o -q -pl engine dependency:build-classpath "-Dmdep.outputFile=$env:TEMP\engine-cp.txt" "-Dmdep.includeScope=test"
$java = Join-Path $env:JAVA_HOME 'bin\java.exe'
$deps = (Get-Content $env:TEMP\engine-cp.txt -Raw).Trim()
& $java '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp "engine\target\test-classes;engine\target\classes;$deps" `
  com.zyd.game.engine.transport.kcp.tools.KcpDatagramPackingReport '--pingpong=200' '--burst=50'
```

**前提与失效条件**：数字来自 Windows + NIO 回环（`epoll=false`）。本次量的是「数据报里装几段」，
与 epoll/NIO 无关；但**如果将来改了 flush 时机**，这张表必须重跑 —— 它正是「改动有没有生效」的判据。
