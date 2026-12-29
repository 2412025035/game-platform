# 使用手册 §6：压测怎么用（RunOwnEngineBaseline）

> **来源（2026-12-29 重组）**：原 `docs/reference/user-guide.md` §6，正文原样迁移，小节号沿用。
> 入口与目录见 `docs/reference/user-guide.md`。

## 6. 压测怎么用（`RunOwnEngineBaseline`）

### 6.1 三种模式，数字**不可混比**

| 模式 | 负载 | 主要指标 | 别拿它和谁比 |
|---|---|---|---|
| `pingpong` | 一请求一响应（心跳载荷） | 往返/秒 + RTT | 不要和 `lane` 比（`lane` 每条都过一次泳道） |
| `lane` | 一请求一响应，**过 `SessionRequestLane`** | 往返/秒 + RTT | 同上；它量的是"泳道值多少钱" |
| `broadcast` | 服务端按 `--frame-rate` 推帧，客户端只收 | 帧/秒 + 丢帧率 + 单向帧延迟 | **不要**和往返/秒比（完全不同口径） |

`broadcast` 还有两种语义（`--semantics`）：
`state` = 状态同步（最新优先、不补帧，丢了就丢了）；
`frame` = 帧同步（可靠有序、缺帧发 NACK 补发）。

### 6.2 常用命令

```bash
# 进程内，TCP，4 连接，3 次重复（做基线建议 repeat>=3）
... --mode=pingpong --transport=tcp --conns=4 --duration=5 --warmup=2 --repeat=3

# 逐档位扫描
... --mode=pingpong --transport=tcp --sweep=8,32,128 --duration=10

# 进程外（引擎已在别处跑着）
... --engine=external --host=127.0.0.1 --port=58052 --claim-port=58053 --transport=udp ...

# 注入丢包（只对 udp / kcp 有意义；--loss=0 是"代理开销"对照组）
... --mode=pingpong --transport=udp --loss=5 --conns=4 --duration=10

# 广播 + 帧同步语义 + 10% 丢包
... --mode=broadcast --transport=kcp --semantics=frame --frame-rate=20 --loss=10 --conns=4

# KCP 加密（不给 key 就是明文）
... --transport=kcp --kcp-aead-key=<64个hex> --kcp-aead-key-id=7
# 每会话密钥（必须与 key 一起用）
... --transport=kcp --kcp-aead-key=<64个hex> --kcp-aead-per-session=true

# 帧压缩三组对照（a/b/c 只差压缩参数，其余必须完全一致才有可比性）
... --mode=lane --sweep=8 --duration=5 --warmup=1 --payload=1024                              # a 基线
... --mode=lane --sweep=8 --duration=5 --warmup=1 --payload=1024 --server-compression=true    # b 灰度第一步
... --mode=lane --sweep=8 --duration=5 --warmup=1 --payload=1024 --server-compression=true --compress-min-bytes=512  # c 两端全开
```

> 压缩的判据在 `conclusion.txt` 的 `帧压缩实测` / `服务端指标` 两行，**b 组要求 `ok=0`、
> c 组要求 `ok>0` 且 `fail=0`、明文 CmdPb 归零**。三组的读法与三个读法陷阱见
> `windowbench/docs/04-own-engine-baseline.md` 十一·四。

### 6.3 选项表

| 选项 | 默认 | 说明 |
|---|---|---|
| `--mode=pingpong\|lane\|broadcast` | `pingpong` | 负载模式 |
| `--transport=tcp\|udp\|kcp` | `tcp` | 链路 |
| `--engine=in-process\|external` | `in-process` | 被测端位置 |
| `--host` / `--port` | `127.0.0.1` / 进程内自选 | `external` 时 `--port` **必填** |
| `--claim-port` | 进程内自选 | UDP/KCP 的**可靠通道**端口；`external` 时必填 |
| `--claim-timeout-ms` | 不给 = 引擎默认 5000 | 写进引擎配置的 `claimTimeoutMS`（仅 udp/kcp）。弱网建议 10000 |
| `--kcp-mtu` / `--kcp-interval` / `--kcp-fast-resend` / `--kcp-nodelay` | 不给 = 引擎默认 | 仅 `--transport=kcp`。工具**解析一次、两处共用**（客户端与引擎配置同源）；给了非 kcp 链路会直接失败 |
| `--in-flight` | `1` | 每条连接**同时**保持几条请求在途（仅 tcp/kcp）。>1 时吞吐不再被 `1/RTT` 钉住，p99 含排队时间；`windows.tsv` 的 note 列会写 `in-flight=N` |
| `--kcp-endpoints` | `1` | 写 N 个 KCP 端点并按 `connIndex % N` 分散（仅 kcp）。每个端点 = 一个独立 EventLoop 线程，是"单端点上限 ≈ 一个线程"的配置级解法；暂不支持与 `--loss` 同用 |
| `--conns` / `--sweep` | `32` | 单档连接数 / 多档扫描 |
| `--duration` / `--warmup` / `--repeat` | `10` / `2` / `1` | 每档测量秒数 / 预热秒数 / 重复次数 |
| `--payload` | `64` | 载荷字节数 |
| `--inByteNumLimit` | `65536` | 引擎上行帧长上限（UDP 接收缓冲 = 4 + 它） |
| `--timeout` | `3000` | 单次往返超时（毫秒） |
| `--loss` | 不给 = 不起代理 | 双向丢包率（%）；出现即起代理，`0` 是代理开销对照组 |
| `--semantics=state\|frame` | `state` | 仅 `broadcast` |
| `--frame-rate` | `20` | 仅 `broadcast`，服务端推帧 Hz |
| `--kcp-aead-key` / `--kcp-aead-key-id` | 不给 = 明文 | 仅 `--transport=kcp` |
| `--kcp-aead-per-session` | `false` | 仅 kcp + 有 key；客户端侧开关 |
| `--compress-min-bytes` | `0`（关闭） | **上行**帧压缩阈值：内层体 ≥ 它且压完更小才发 `103`。默认 0 = 关闭 → 上行字节与历史留底逐字节一致；`broadcast` 模式无意义（直接报错） |
| `--server-compression` | `false` | **服务端**出站压缩（写进端点级 `compression`）。灰度第一步就只开它，客户端不动 |
| `--server-compression-level` / `--server-compression-min-bytes` / `--server-compression-max-bytes` | 引擎默认（1 / 512 / 65536） | 服务端压缩三参数；**只在 `--server-compression=true` 时可用**，给了却没开开关直接报错 |

### 6.4 结果文件怎么读

一次运行 = 一个目录 `platform-results/<时间戳>-<模式>-<链路>/`：

| 文件 | 内容 |
|---|---|
| `meta.txt` | 时间、**完整命令行**（密钥已脱敏为 `****`）、机器、JVM、被测端位置 |
| `report.txt` / `report.html` | 完整控制台输出 / 自包含 HTML（列注解取自 `MetricGlossary`，**推荐看它**） |
| `windows.tsv` | 每个连接档位每次重复一行（pingpong / lane） |
| `broadcast.tsv` | 每个窗口一行（broadcast，**与 windows.tsv 分开**） |
| `steps.tsv` / `results.tsv` | 分步与汇总（机器可读） |
| `conclusion.txt` | 结论 + **适用前提** |
| `engine-config/` | 这一轮真实用过的引擎配置 + proto 测试样例 |

跨运行汇总：`platform-results/windows-history.tsv` / `broadcast-history.tsv`（`transport` 列区分
`tcp` / `udp` / `kcp` / `kcp+aead` / `kcp+aead-session`）。

**三个最容易读错的地方**：

1. **先看离散度，再看差异**：同一档位 `--repeat` 之间的极差，就是这台机器能分辨的最小差异；
   两个配置的差异小于它，就不能说"改参数有效"。
2. **`errors>0` 的档位不能当承载量**（失败被算成"没完成"，吞吐被低估）；
   UDP 上 `errors` 是**丢包计数**（链路特性，不代表服务端故障），KCP 上才是"重传也救不回来"。
3. **`engineSessions=-1`** 表示读不到引擎内部计数（`--engine=external` 的正常现象），不是 0。

**吞吐的分母是"配置的测量时长"，不含建连/认领**（2026-10-20 起）：每条连接在"自己准备好之后"
才跑满 `--duration`，所以准备动作（UDP/KCP 的认领、丢包时的重试）不计入分母。
`report.txt` 里会打一行 `认领：成功 N / 失败 M；EXPIRED E 次；平均 R 轮 / F 帧；窗口外耗时 Xms`——
**`平均轮次` 与 `EXPIRED` 是调 `claimTimeoutMS` 的因变量**（"成功/失败"看不出差别，重试总能救回来）。

**`--in-flight=1` 的吞吐是"模型下限"，不是引擎上限**（2026-10-20 实测）：串行"发一条等一条"
把每条连接的吞吐钉在 `1/RTT`。同一台机器、4 连接、64B 载荷：

| 在途 | TCP | KCP |
|---|---|---|
| 1 | 71 241 往返/秒 | 24 082 |
| 16 | **245 998**（×3.5，p50 55→319us） | 24 752（**几乎不涨**，p50 162→2 559us） |

两条推论：① 要回答"引擎能扛多少"必须给 `--in-flight>1`；② **KCP 上加在途只买到延迟、
买不到吞吐**（换 `interval=20` 也一样），所以别指望用它压高并发请求-响应。
另外**流水线能藏住重传**：串行 KCP + 5% 丢包只有 1.1k，在途 16 + 5% 丢包是 27.5k
（比串行无丢包还高，代价是 p99 36.9ms）—— **丢包的代价取决于并发度**。

**为什么 KCP 加在途无效（已坐实，容量规划必读）**：KCP 端点**只绑一个 `DatagramChannel`**，
而 KCP 状态只能在它的 EventLoop 上访问 —— 入站、重传推进、响应写出全在**一个 worker 线程**上。
实测：`--conns=1 --in-flight=16` 就是 24 700 往返/秒，`--conns=32` 仍是 22 279（延迟 607us → 21 503us）；
32 条连接的认领日志**全部来自 `[Nio--WorkerEventLoop--0]`**；JFR 8 秒只采到约 134 个 CPU 样本
（不是算力不足，是单线程串行）。**要更高吞吐只有两条路**：① 配**多个 KCP 端点**（各自独立
EventLoop，配置级）；② 会话处理 offload 到线程池（引擎侧改造，未做）。
→ **KCP 适合帧同步，不适合高并发请求-响应**（后者走 TCP 或裸 UDP）。

---
