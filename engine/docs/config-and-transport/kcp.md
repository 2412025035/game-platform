# engine 文档 §二十二（intro–二十二·六）：KCP 帧同步通道

> **来源（2026-12-29 重组）**：原 `engine/docs/03-config-and-transport.md` §二十二 intro 与 §二十二·一–§二十二·六，正文原样迁移，小节号沿用。
> 入口与目录见 `engine/docs/03-config-and-transport.md`；跨文件引用仍按原小节号在入口目录里定位。

## 二十二、KCP（可靠有序的 UDP）：帧同步通道（2026-10-17）

**用户拍板的语义**：**状态同步不要求一致性**（用裸 UDP 的"最新优先"，丢了就丢了）；
**帧同步要求一致性**（用 KCP 的可靠有序）。两条通道**同时存在**，各绑各的端口。

### 二十二·一、落地清单

| 文件 | 作用 |
|---|---|
| `transport/kcp/internal/Kcp.java` | **vendored** 的 KCP 算法（`ikcp.c` 的 Java 移植，MIT，来源/提交号写在类注释与 `game-platform/THIRD-PARTY-LICENSES.md`）。**不是契约**，本包不导出 |
| `transport/kcp/KcpConnection.java` | 稳定门面（引擎与压测端共用）：`send` / `receive` / `input` / `update` / `flush` |
| `transport/kcp/KcpParameters.java` | 已校验参数（默认 nodelay=1 / interval=10 / fastResend=2 / nc=1 / mtu=1400 / wnd=128/128 / claimTimeoutMS=5000）；越界**启动期失败** |
| `transport/kcp/KcpConfig.java` | `transport.yaml` 的 `transportEngines[].kcp` 块 |
| `transport/kcp/KcpNettyEngine.java` | 端点引擎：一条 `DatagramChannel` + `KcpTicker`（**按会话按需推进**）+ 1s 安全网（死链检测/补挂，不推进） |
| `transport/kcp/KcpSessionManager.java` | 会话表 **（对端地址, conv）→ 会话**；认领绑定与 D5 的两层（事件 + 使用前校验）与裸 UDP 同构 |
| `transport/kcp/KcpSessionImpl.java` | 会话；`writeOutByteBuf` = **复制 + 投递到 EventLoop**（KCP 状态单线程） |
| `transport/kcp/KcpInboundHandler.java` | 入站：读 conv → 找/建会话 → `update` + `input` → 排空消息 → 每条消息当一条帧派发；认领帧就地处置 |
| `NettyDatagramTransportEngine#afterBind` | **新增钩子**：KCP 在这里起定时器（`TransportEventLoopGroups` 是包内可见类型，`transport.kcp` 写不出 `bind` 的签名） |
| `TransportManager` | `kcp` 块只对 KCP 端点有效；`tls` 配在 KCP 端点 → **启动期失败**；认领登记表把 KCP 端点也算进"UDP 家族"（TTL 取最小值） |
| `SessionCloseReason.KCP_DEAD_LINK` | 死链（重传次数达到上限）单独一个原因值 |

### 二十二·二、四条不变量（改这块之前先看）

1. **一条消息 = 一条引擎帧**：客户端每次 `KcpConnection.send` 必须正好是一条
   `[4字节长度][1字节类型][消息体]`。KCP 负责可靠有序与分段，**不负责**帮你分帧。
   服务端用 `AbstractInboundHandler.dispatchFramesOnly` 派发一条消息 —— 与裸 UDP 同一条路径，
   所以"什么算一帧"只有一份实现。
2. **会话键是（源地址, conv）**，不是源地址：客户端重连换 conv，旧连接在超时窗口里不能吞掉
   新连接的数据报。守卫：`KcpTransportRoundTripTest.twoConversationsFromTheSamePeerAreIndependent`。
3. **KCP 状态只在端点 Channel 的 EventLoop 上碰**：入站、定时器、业务发送都投递到那里。
   业务线程的 `writeOutByteBuf` 只做"复制 + `eventLoop().execute`"。
   **不要**为了省一次投递在 `Kcp` 里加锁 —— 它本来就不是线程安全的。
4. **`writeOutByteBuf` 返回 true = 所有权已转移**：TCP/UDP 把缓冲交给 Netty（写完释放），
   KCP 是复制后**自己 `release()`**。漏了这一行不会报错，只会每响应一次泄漏一块 direct buffer
   —— 实测（2026-10-17，4 连接 × 5 秒）被 `ResourceLeakDetector` 报 LEAK，堆栈指向
   `Response.getData`。守卫：`KcpTransportRoundTripTest.writingAResponseReleasesTheBufferItCopies`。

### 二十二·三、时间与定时器

- **时间戳是 32 位毫秒、允许回绕**：`KcpClock.nowMs()` = `nanoTime / 1e6` 截成 int。
  不用 `currentTimeMillis`（墙钟会往回跳，RTT 采样与重传判定会错乱）。
  先后比较一律走 `Kcp.diff`（= int 减法），**不要直接比大小**。
- **推进是"按会话按需"的（2026-12-07，backlog 第 12 条）**：`KcpTicker` 只在会话
  **有待办**（`Kcp.pendingOutput()`：待发数据 / 待确认数据 / 待回 ACK / 窗口探测）时
  才挂一个 `now + kcp.interval` 的任务；什么都没待办的空闲会话<b>不挂定时器</b>。
  入站/出站后会立即补挂，所以 ACK 与重传的延迟不劣于改造前的 10ms 全量扫描
  （ACK 仍然"搭响应便车"，见 §二十二·九）。
- **1 秒安全网**：`KcpNettyEngine` 保留一个 1s 周期任务，只做「死链检测 + 给漏挂的会话补任务」，
  **不推进** KCP。对端彻底静默时 `channelRead0` 不会再来，死链只能靠它发现。
  唤醒次数：空闲场景从"每会话每 10ms"降到"每 1s 一次遍历"（约 1/100）。
  **实测代价（2026-12-08，1 万条空闲连接、JDK 25、单线程、预热后取中位数）**：
  一次全量 `pendingOutput + check` 扫描 ≈ **2.0 ms**（最差 4.9 ms）——
  旧设计 100 次/秒 = **≈单核 20%（最差 49%）**，新设计只有 1 次/秒 = **≈0.2%（最差 0.5%）**。
  引用时的前提：只算扫描本身（真实 tick 还要 flush 与写出口，生产开销只高不低）、
  单线程合成测量（最差值含 GC 抖动）、1 万空闲连接不能外推到"1 万条都在跑业务"。
  守卫：`KcpTickerTest`（纯函数：空闲不挂、有 todo 挂 `now+interval`、回绕安全的 `delta`）。
- **定时器必须显式取消**：`KcpNettyEngine._rollbackOnce` 先 `cancel` 再走父类。
  EventLoop 组是进程内共享的，不取消的话每次"启动 → 关闭"都会留下一个永不结束的任务
  （反复重启会累积，而且它还会遍历已经清空的会话表）。
- **定时器/推进任务跑在 Channel 的 EventLoop 上**：与入站同一线程，这是不变量 3 的实现方式。

### 二十二·四、认领（与裸 UDP 共用）

- 凭证由可靠通道（TCP/WS）的业务登录签发（`ServerContext.completeLogin`），
  客户端把 **22 字节认领帧作为第一条 KCP 消息**发出；应答（6 字节 `UDP_CLAIM_ACK`）
  也是一条独立消息。字节形状与结果码复用 `UdpClaimProtocol`（KCP 侧不重写一份）。
- 未认领的会话：业务消息**整条丢弃 + 计数**（不回应答、不关会话）—— 与裸 UDP 同一条判据。
- 使用前校验（D5）：已认领会话的每条消息都现查"归属可靠会话还在不在"；
  事件只是加速层（`submitDroppable` 关服时允许丢弃）。

**认领窗口该配多少（`udp.claimTimeoutMS` / `kcp.claimTimeoutMS`，默认 5000ms）**：
**由客户端的重试预算决定，不是由网络延迟决定**（2026-10-20 实测，16 连接 / UDP pingpong /
`--timeout=3000`，所以客户端一轮认领的预算是 3 次 × 3s = 9s）：

| 丢包 | `claimTimeoutMS` | `EXPIRED` | 平均轮次 | 平均认领帧 |
|---|---|---|---|---|
| 10% | 5000 | 0 | 1.00 | 1.06 |
| **20%** | **5000** | **6** | **1.44** | **2.94** |
| 20% | 10000 | 0 | 1.06 | 1.44 |
| 20% | 30000 | 0 | 1.06 | 1.44 |

判据：**`claimTimeoutMS ≥ 认领重试次数 × 单次等待上限`**（默认形状 → 9s → 配 **10s**）。
够用之后再配大**没有额外收益**（10s 与 30s 逐项相同），而配大了会让"伪造源地址的人"
能占更久的未认领会话 —— 所以别默认配 30s。
注意 `EXPIRED` 不等于"认领失败"（重试能救回来），它的代价是**多一轮重新登录**；
所以判据看"平均轮次 / 平均认领帧"，不是看"成功/失败"。
完整表格、读法与两个"准备动作污染测量"的缺陷（窗口起点、吞吐分母）见
`archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md` 十一·二·四。

### 二十二·五、实测（2026-10-17，回环，4 连接）

> **KCP 端点的吞吐上限 = 一个 EventLoop 线程**（2026-10-20 实测坐实，**容量规划必读**）：
> 单端口 KCP 在本机回环上的上限约 **22~25k 往返/秒**，且**与连接数、在途条数无关** ——
> `--conns=1 --in-flight=16` 就已经是 24 700，`--conns=32` 还是 22 279（延迟则从 607us 涨到 21 503us）。
> **证据**：32 条连接 × 2 窗口的 **64 条认领日志全部来自 `[Nio--WorkerEventLoop--0]`**；
> 机制是"KCP 端点只绑一个 `DatagramChannel`，而 KCP 状态只能在它的 EventLoop 上访问"，
> 所以入站 / 重传推进 / 响应写出全在**一个** worker 线程上。
> 对照：TCP 是每连接一个 Channel，4 个 worker 能分担 —— 同样 4 连接 `--in-flight=16` 达 **245 998**。
> JFR（8s）只采到约 134 个 CPU 样本 → **不是算力不足，是单线程串行**。
> **要更高吞吐只有两条路**：① 配**多个 KCP 端点**（不同端口，各自独立 EventLoop，配置级、立刻可用）；
> ② 把会话处理 offload 到独立线程池（**未做**，且与"KCP 状态只在 EventLoop 上访问"冲突，需先设计）。
> **选型含义**：KCP 适合帧同步（服务端推、客户端收），不适合高并发请求-响应。
> 完整数据与三组证据见 `archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md` 十一·二·六。
>
> **两条上限要分开记（2026-10-20 实测）**：
> <ul>
>   <li><b>请求-响应</b>：单端点 ~22k 往返/秒；<b>多端点能扩容</b>（2 端点 40.2k、4 端点 63.4k，
>       因为压测端与被测端同机共享 CPU，实测倍数是 1.83×/2.90×，应读作"至少"）；</li>
>   <li><b>服务端推送</b>（帧同步的真实形状，每条只有一个 sendto）：<b>单端点 ~61k 帧/秒</b>，
>       2 端点即可撑住 100 连接 × 800Hz = 80k 帧/秒（p50 639us）。
>       <b>容量换算：20Hz 下单端点约 3 000 客户端、4 端点约 12 000。</b></li>
>   <li><b>不要用饱和吞吐当运营值</b>：单端点 800Hz 时 p50 已 69ms、p99 3.3s（在排队），
>       运营值应取"p99 还稳得住"的那一档。</li>
> </ul>
> 多端点配置：`transportEngines` 里写多个 `KcpNettyEngine`（不同端口，各自独立 EventLoop），
> 客户端按玩家/房间取模分散。压测端用 `--kcp-endpoints=N` 可以直接量扩容比。

> **参数曲线（`mtu` / `interval` / `fastResend`）另有一组实测**，见
> `archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md` 十一·二·五。一句话结论：
> **`interval` 只在丢包时值钱**（无丢包时 10/20/50 差异小于重复极差；5% 丢包下 50ms 让吞吐砍半、
> p99 从 49ms 涨到 139ms），**默认 10 不要动**；**`fastResend` 默认 2 就是最优** ——
> 但它只在"一条消息跨多个分段"时可测（单分段下 0/2/5 完全相同），跨分段实测：
> 5% 丢包下 2 比 0 高 15% 吞吐、p99 低 19%，10% 丢包下高 22% / 低 24%，而 5 反而更差（重传放大）；
> `mtu` 不是吞吐旋钮（它是路径 MTU 与 AEAD 约束）。

| 场景 | 结果 | 判据 |
|---|---|---|
| pingpong `--transport=kcp` | **18 004 往返/秒**、p50 200us、p99 511us、失败 0 | 同一轮 `--transport=udp` 是 26 467（KCP 多了确认/重传/窗口） |
| broadcast `--transport=kcp --semantics=frame`、0% 丢包 | 200.5 帧/秒、丢帧 0、p99 1.2ms | 与裸 UDP 的 `frame` 语义在无丢包时等价 |
| broadcast `--transport=kcp`、**10% 丢包** | **199.5 帧/秒、丢帧 0、p99 43ms** | 对照裸 UDP + 应用层补帧：148 帧/秒、丢帧 9.37%、p99 23.6ms |

**读法（比数字更重要）**：KCP 把丢包**全部补回来**（丢帧 0），代价是 p99 约为应用层补帧的
**2 倍**（43ms vs 23.6ms）—— KCP 的 RTO/重传节奏比"应用层快速 NACK"更保守。
所以选型不是"KCP 一定更好"，而是：**要"一帧不丢"选 KCP；要"最快看到最新状态"选裸 UDP**。
数字只对回环 + 应用层丢包代理成立；真机上补帧税约多一个 RTT。

### 二十二·六、踩过的坑（都实测过）

1. **Maven 因文件时间戳"未来"而跳过重编译**（2026-10-17，本机时钟回拨到 10-17，
   而旧产物是 10-19）：`engine-api` 的源码改了，但 `SessionCloseReason.class` 比源码新 →
   `mvn install` 不重编译、jar 也不重建 → engine 编译报"找不到符号 KCP_DEAD_LINK"，
   而 `target/classes` 里明明有。**做法**：删 `target/classes` **和** `target/*.jar`、
   本地仓库里的同名 jar，再构建；确认日志里有 `Compiling N source files`。
2. **`.internal` 包按约定不导出**：`PackageStructureTest` 现在允许（并要求）`*.internal`
   不导出 —— 判据是"vendored 算法不能成为公开契约"。把它加进 `exports` 会让用例失败。
3. **`PackageStructureTest` 的 exports 断言从"全部导出"变成"全部导出除了 `.internal`"**：
   新增包时先想清楚它是契约还是内部实现。
