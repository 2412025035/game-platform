# 使用手册 §5 + 接入监控：客户端接入（线上契约）与 EngineMetrics

> **来源（2026-12-29 重组）**：原 `docs/reference/user-guide.md` §5 与「接入监控」小节，正文原样迁移，小节号沿用。
> 入口与目录见 `docs/reference/user-guide.md`。

## 5. 客户端接入（线上契约）

### 5.1 帧格式（三种传输共用）

```
+----------------+----------+------------------+
| 4 字节长度(大端) | 1 字节类型 |      消息体       |
+----------------+----------+------------------+
长度 = 类型 + 消息体 的字节数（不含这 4 字节本身）
```

| 类型 | 含义 | 消息体 |
|---|---|---|
| `1` | ADMIN | 管理命令（admin 通道，需配凭据） |
| `2` | CmdPb（无序号） | protobuf 字节，cmd 由映射 xml 决定 |
| `3` | PING_PONG | 默认 protobuf；`requestMsgInputType != 0` 时是 JSON `{"clientTimestamp":<double>}` |
| `4` | CmdPb（带序号） | 与 `enableXtPBResponseWithSeq` 配套 |

心跳响应会**回显** `clientTimestamp`，并带上 `serverTimestamp`（毫秒）。

### 5.2 三种传输的分帧差异（最容易踩的地方）

| 传输 | 分帧 | 一条消息能不能跨包 | 会话身份 |
|---|---|---|---|
| TCP / WebSocket | 长度前缀 | **能**（内核按字节流拼） | 连接本身 |
| 裸 UDP | 长度前缀，但**一条消息必须落在一个数据报内** | **不能**；出现半截帧 → **丢弃该数据报并计数**（不关会话） | **源地址**（host:port） |
| KCP | 一次 `send` 正好一帧（KCP 负责可靠有序，不负责帮你分帧） | 不能（一条 KCP 消息 = 一条帧） | **（源地址, conv）** |

KCP 的 `conv` 是 **32 位非零整数，由客户端自己选**：同一客户端进程内不重复即可
（服务端按"源地址 + conv"区分会话）。

### 5.3 UDP / KCP 的认领（必须做）

```
① 客户端在【可靠通道】(TCP/WS) 上完成业务登录
② 服务端在登录响应里给出 16 字节凭证（由你的业务代码从 ServerContext 取）
③ 客户端在【数据通道】上发的第一条消息 = 认领帧：
   [4字节长度=18][101][版本=1][16字节凭证]        共 22 字节，独占一个数据报 / 一条 KCP 消息
④ 服务端回：[4字节长度=2][102][结果码]            共 6 字节
   0=OK  1=BAD_TOKEN  2=EXPIRED  3=ALREADY_USED  4=BAD_VERSION
```

- **未认领的会话只放行认领帧**，其他一律丢弃（连心跳都不通）。
- `2=EXPIRED` 说明凭证过期（TTL = `udp/kcp.claimTimeoutMS`，默认 5s）→ **重新登录**，不要重放同一张票。
- `3=ALREADY_USED` 在"重试"场景里通常等于成功（上一次的应答丢了）。
- 可靠通道断开 → 它签发的凭证作废，对应的数据通道会话一起关闭。所以**登录用的 TCP 要一直连着**。

### 5.4 开了每会话密钥（`perSessionKeys`）时客户端要做什么

1. 从登录响应拿到 16 字节凭证；
2. 用同一套算法派生会话密钥：
   `PRK = HMAC-SHA256(PSK, 凭证)`，`OKM = HMAC-SHA256(PRK, "kcp-aead-v1" || 0x01)`，
   keyId 也由同一规则派生（细节见 `game-platform/engine/docs/config-and-transport/kcp-aead.md` §二十二·八）；
3. **在发出第一个数据报之前**把 KCP 连接的密钥换掉
   （换晚了 = 首个数据报用 PSK 加密，而服务端只认派生钥匙 → 认领永远超时）；
4. 换钥匙前把"用旧钥匙加密的在途数据报"收干净，否则旧钥匙的 ACK 会被当成"解不开"。

> 参考实现：`game-platform/windowbench/src/test/java/.../tools/RunOwnEngineBaseline.java`
> 里的 `claimSession`（登录 → 派生 → `rekey` → 发认领帧）。

### 5.5 压缩帧（可选，类型 `103`；两端均已支持，默认关闭）

服务端从 2026-12-09 起能接收压缩帧（S1）；压测端从 2026-12-10 起把开关接到了主循环
（`RunOwnEngineBaseline --compress-min-bytes=<n>`，默认 0 = 关闭，见 §6.3）。
**这不是必选项**：客户端不发 `103` 时行为与之前完全一致。想省带宽时按下面实现：

```
请求（客户端 → 服务端）：把原本的"类型 + 消息体"整体压缩，套一层 103：
+----------------+-------+----------+--------------+------------------+
| 4 字节长度(大端) | 103   | 内层类型   | 解压后长度(4)  | Deflate 压缩数据   |
+----------------+-------+----------+--------------+------------------+
长度 = 1(103) + 1(内层类型) + 4(解压后长度) + 压缩数据长度（不含这 4 字节本身）
```

规则（每条都有服务端用例，写错会被丢帧）：

1. **只允许一层**：内层类型不能又是 `103`；
2. `解压后长度` 必须**等于**真实解出的字节数（多了少了都视为格式错）；
3. 解压后上限 **1 MB**（超过即丢帧）；
4. 压缩数据必须是标准 zlib/Deflate 流（`java.util.zip.Deflater` 默认参数）；
5. 消息体太小时别压（头开销 5 字节）——建议 ≥ 128 字节才考虑。

**服务端默认只解压、不压缩**（出站字节与改造前一致），所以客户端**必须**能解析未压缩的响应帧。
客户端侧的解包参考实现见 `game-platform/windowbench/src/main/java/.../client/MessageCodec`
（`TYPE_COMPRESSED_ENVELOPE` 与 `Decoder#next` 的 103 分支，拒绝规则与服务端逐条对齐）。

> 被拒的压缩帧是**丢这一帧**（不关会话），服务端计数在 `EngineMetrics.onCompressedFrame(false, ...)`。
> 若你看到连接还在但请求没反应，先查这个计数与 `WARN` 日志里的 `frameBytes`。

### 5.6 让服务端也压缩响应（可选，维护端开开关）

要在某个端点上启用出站压缩：

```yaml
transportEngines:
  - className: com.zyd.game.engine.transport.kcp.KcpNettyEngine
    port: 7000
    compression:
      enabled: true
      level: 1                 # 默认 1；6 在 protobuf 上多花 4.3 倍 CPU 只多 7% 压缩率
      minBodyBytes: 512        # 默认 512；更小的包"省下的字节"太贵（见 07 号文档的实测表）
      maxCompressBytes: 65536  # 大于它不压（同步压缩会占 EventLoop）
```

启用后仍遵守**响应跟随请求**：

| 客户端行为 | 收到的响应 |
|---|---|
| 只发明文 | **明文**（与不开压缩逐字节一致） |
| 发过任意一条压缩请求 | 之后一律 `103`（单向锁存；解压后与明文响应逐字节相同） |

两条限制都是刻意的：
- **广播不压**：一次响应发给 N 个人时，只要有一个会话没发过压缩帧，整份响应发明文 ——
  "每个收件人看到同样的字节"比省那点带宽重要；
- **小响应不压**：压完更大就回落（判据 `compressed + 5 < body`）。

取值写错（`level` 不在 0..9、`minBodyBytes` 为负、`maxCompressBytes <= 0`）是**启动期失败**，
错误消息会点名是哪个端点的哪一项。

**该不该开、数字怎么调**（一句话版，完整推导见 `engine/docs/07-frame-compression.md` 七节）：

1. 先看**出口链路容量** C：把响应载荷套进 `B*`（盈亏平衡带宽，JSON 8 KB = 4.3 Gbps、
   protobuf 4 KB = 314 Mbps、512 B = 199 Mbps、小于 512 B 不存在）。**C ≥ `B*` 就到此为止，
   不要开** —— 带宽不缺，压缩只花 CPU。
2. C < `B*` 时再看**出口利用率**：< 30% 也不开（省下的带宽换不来任何东西）。
3. 开了之后看两个数：`onCompressedFrame` 的 `plainBytes / wireBytes` **< 1.3x 就关掉**；
   `onCompressedFrame(false)`（压完更大而回落）**不为 0 就说明有白花**。
4. 四个参数里**只动 `minBodyBytes`**；`level` 保持 1（level 6 多花 4.3 倍 CPU 只多 7% 压缩率，
   level 9 多花 26 倍换 0）。

"出口利用率"用 `EngineMetrics.onOutboundBytes`（整帧字节，压缩后即压缩值；
一帧一次、含 5 字节帧头、不含 TCP/KCP/AEAD 开销）累计后除以链路容量 —— 不必只依赖网卡计数。

---

## 接入监控（可选，`EngineMetrics`）

`engine-api` 提供 `com.zyd.game.engine.api.metrics.EngineMetrics`（全部 default 方法，未注册时是 `NOOP`）。
在 `engine.start()` 之前注册即可拿到：入站帧 / 出站响应计数、**出站字节数**、请求分发耗时与成功标记、
背压拒绝数、会话开/关数，以及压缩相关的 `onCompressedFrame` / `onCleartextCmdPbRequest`。

```java
engine.setMetrics(new EngineMetrics() {
    @Override public void onRequestRejected() { rejectedCounter.increment(); }
    @Override public void onOutboundBytes(int bytes) { outboundBytes.addAndGet(bytes); }
});
```

`onOutboundBytes` 的口径（详细版见 `engine/docs/07-frame-compression.md` 七·七）：
**一帧一次**（广播 N 人 = N 次，与 `onOutboundFrame` 的"每次响应一次"不同，**两者不能相加**）、
含 5 字节帧头（长度前缀 + 类型）、压缩生效时即压缩后的值、
**不含** TCP/IP 头 / KCP 分片与重传 / AEAD 的 nonce+tag。

**只算一项就够时，用这个判断要不要自己做更细的埋点**：出站字节 ÷ 采样秒数 ÷ 链路容量 = 出口利用率。
要按消息类型拆，就在采集端用 `onOutboundFrame` 的 `msgType`（只有类型没有字节）与这里的总量配合，
或者自己实现一个带标签的版本 —— 引擎侧的接口刻意只给总量（热路径上不加 map 查找）。

约束（这些方法在热路径上被调用）：实现里不要阻塞、不要抛异常、不要拼接字符串；
线程由引擎侧决定（Netty EventLoop / 会话调度线程），实现必须线程安全。
业务耗时**不在** `onRequestHandled` 里（异步处理器只把任务入队就返回），请在业务侧自行埋点。

### 可运行样例：`RateLoggingMetrics`（在 `engine-demo`）

不想从零写实现时，直接抄 `com.zyd.game.engine.demo.metrics.RateLoggingMetrics`：
回调里只做 `AtomicLong` 累加（零分配、不拼串、不抛异常），秒级速率与压缩比交给一个独立
daemon 线程（`engine-metrics-rate`）打印。**它不自行注册**，注册由启动参数决定 —— 默认关闭时
引擎侧仍是 `NOOP`，热路径上没有计数器、探针与分支判断，基线与未接监控时逐字节可比。

```bash
# 命令与 §2「路径 B」完全相同，只是多一个 --metrics；不带它 = 不注册（默认零开销）
java -Dcom.zyd.game.engine.configPath=/path/to/config \
     -Dcom.zyd.game.engine.workspaceConfigPath=/path/to/config/workspace.yaml \
     -Dcom.zyd.game.engine.protoDescSetPath=/path/to/config/proto \
     -Dcom.zyd.game.engine.protoMappingPath=/path/to/config/proto \
     -cp "target/classes;$(Get-Content cp.txt -Raw)" \
     com.zyd.game.engine.demo.RunEngine --metrics --seconds=30
```

启动时会多打一行 `[RunEngine] 指标：已注册 RateLoggingMetrics（...）` —— 它回答
「这次到底注册没注册」；没有这一行就说明指标没生效，别去日志里找 `[metrics]`。

`--metrics` 打出三行，分别回答三个问题：

| 行 | 读数 | 回答的问题 |
|---|---|---|
| 出口 | `out=... B/s` | 出口利用率（`onOutboundBytes` 口径，见上） |
| 压缩 | `ok=... fail=...` 与 `压缩比=...` | 压缩有没有效果、压缩帧有没有被拒 |
| 灰度 | `明文 CmdPb=...` 与 `背压拒绝=...` | 客户端升级到哪一步、吞吐有没有被额度钉死 |

压缩比 = 窗口内明文 ÷ 压缩后字节，只算成功解压的帧（`ok=false` 没有可信的明文长度）。
**窗口内一帧压缩帧都没有时打 `n/a` 而不是 `0.00x`** ——「没有压缩帧」与「压缩没效果」是两件事
（后者会打 `1.00x`），混写会让人去查一个不存在的问题。

换成自己的实现时，保留「回调只累加 + 另起线程格式化」这个分层即可；导出到 Prometheus、
按 `msgType` 拆标签、耗时直方图都是采集端的事，引擎侧不提供（接口刻意只给总量）。
