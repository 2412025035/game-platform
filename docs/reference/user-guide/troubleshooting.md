# 使用手册 §7–§8：排障与已知边界

> **来源（2026-12-29 重组）**：原 `docs/reference/user-guide.md` §7–§8，正文原样迁移，小节号沿用。
> 入口与目录见 `docs/reference/user-guide.md`。

## 7. 排障（症状 → 原因 → 动作）

| 症状 | 最可能的原因 | 动作 |
|---|---|---|
| 启动失败，且**上方一行日志都没有** | 没有 SLF4J 绑定 | 把 log4j2 三件套（或 `slf4j-simple`）放进 classpath |
| 写 `port.txt` / `pid.txt` 失败 | `workspaceConfigPath` 的父目录无法创建，或当前用户没有写权限 | 看异常中的工作区路径；修正 `-Dcom.zyd.game.engine.workspaceConfigPath=<dir>/workspace.yaml` 或目录权限。这不是端口冲突 |
| 启动报缺 proto 描述符/映射 | 两个 proto 系统属性没配 | 配 `protoDescSetPath` / `protoMappingPath` |
| 改了配置但没生效 | 改的不是引擎在读的那份 | 看启动日志里的 `configPath`；注意"工作区目录同名文件"会覆盖 |
| `tcpServerPort` 改了没用 | 配了 `transportEngines`，端口由端点决定 | 改端点的 `port`（日志里会有告警指名这一点） |
| 设了 `-Dcom.zyd.game.configDir` 但启动失败 | 目录里缺 `manifest.jsonl`、产物被手改过（sha256 不符）、缺表、或某条不满足业务规则 | 按消息里的文件 / 期望与实际哈希 / 列名处理；产物重新导一次，**清单与产物一起拷**（见 3.5） |
| `reload_tables` 回 `17` | 产物校验没过（哈希 / 缺表 / 业务规则），或 zip 解压失败、路径不存在 | 正文直接写着原因；**旧配置保持不变**。先用 `reload_tables check <路径>` 单独校验 |
| `reload_tables … persist` 成功但重启后回退了 | 没加 `persist`，或本进程的 `-Dcom.zyd.game.configDir` 指向别处 | 应答里会写「已落盘并生效（目录 …）」；没写 `persist` 时明确回「未落盘，重启会回到磁盘上的那一份」 |
| 启动报端口重复 / 端口非法 | 两个端点同端口，或端点没写 `port` | 按报错里的"第几项"改 |
| 配了 TLS，日志却写 `(明文)` | `tls` 块没落在该端点下（缩进/层级错） | 对照 3.3 的缩进；配错键会启动期失败，不会静默 |
| 浏览器连不上 | 裸 UDP / KCP 浏览器不支持 | H5 用 WebSocket（`wss://`） |
| UDP/KCP 上所有请求都超时 | 没认领 / 认领失败 | 查认领应答码（5.3）；确认"登录用的 TCP 还连着" |
| 认领返回 `2`（EXPIRED） | 凭证过期（默认 5s），而客户端一轮重试预算超过了它 | 按 `claimTimeoutMS ≥ 重试次数 × 单次等待上限` 调大（默认形状 → 10s），或重新登录 |
| 认领返回 `1`（BAD_TOKEN） | 凭证不是这条可靠通道签发的 / 用错了通道 | 认领必须发生在**将要承载流量的那条数据通道**上 |
| UDP 大消息收不到、小消息正常 | 超过 `maxDatagramBytes`（内核截断，静默） | 调大 `maxDatagramBytes`（或让客户端别发那么大） |
| KCP 加密后认领永远超时 | 两端 `aead` 配置不一致（key / keyId / perSessionKeys） | 两端逐项对齐；看启动日志里的 `加密=…` 那半句 |
| 每会话密钥下认领超时 | 客户端没换钥匙 / 换晚了 / 服务端没开 `perSessionKeys` | 见 5.4 的四步 |
| 压测吞吐忽高忽低 | 没做重复（`--repeat=1`）或机器有负载 | `--repeat=3` 看极差；关掉同机其它负载 |
| `errors>0` 且 note 里有超时 | 端口/地址不对，或引擎没起 | 先看 `windows.tsv` 的 `note` 列首例原因 |
| GM 命令回了 `15` | 命令字拼错，或该命令在业务命令表里不存在 | 发 `print_admin` 看当前全部命令；`reload_proto` / `shutdown` 这类由**引擎**直接处理，不在那张表里 |
| GM 通道完全没回包（客户端一直转圈） | 没装 `EngineAdminExtension`，或装了两次 | 启动日志应有 `<EngineAdminExtension> 管理通道已就绪，共 N 条命令`；装两次会记 `extension init error` 并跳过建表 |
| GM 连上就被断开 | 来源 IP 不在 `admin.accessibleIpRegex` 里（回 `11` 后关会话） | 按部署拓扑改正则；本机调试用 `^127\.0\.0\.1$` |
| `reload_config` 回 `17` | 两张表里至少一张重读失败（库连不上 / 表被改坏） | 正文直接写着是哪一张 + 原因 + 两个缓存状态；旧快照保持不变，业务不受影响 |
| `reload_proto` 回 `17` | 有处理器重载失败（`.ds` 或映射表坏了） | 正文是 `handlers=N failures=M [type=…: 根因]`；按 type 去查那个处理器的 proto 路径 |
| `reload_config broadcast` 回 `17` 且正文有 `broadcast=disabled` | 本进程没配 `-Dcom.zyd.game.peer.reloadBroadcastConfigPath`（或配了但文件里没有 `peers`） | 这是**如实回报**（本地刷新已生效，只是没扇出）。要广播就补 `peers`；叶子节点（只被通知）忽略即可 |
| `reload_config broadcast` 回 `17` 且逐台明细里有 `FAIL` | 那一台连不上 / 口令不对（`BAD_TOKEN`）/ 对端刷新失败 | 按明细里那台的原因处理，然后**只补那几台**（重发整批会把已刷的服再刷一遍） |
| `kick_out_user <id>` 回 `offline=1` 而玩家其实在线 | 目标单元归本节点（本地优先没踢到），或本进程还没配 nodeId / `nodeconfig` 为空（只问本地），或解析失败时 `peers` 兜底问了一遍都不在 | 先看启动日志里「按用户投递只问本地」的原因；单服部署这是正确结论（只有这一台） |
| `kick_out_user <id>` 回 `noRoute=1` 且 `reason=NO_ROUTE` | **路由解析失败**：`detail` 里的 `UNKNOWN_LOCATION` = 区号在拓扑里查不到所属单元（且没配 `peers` 兜底）；`nodeId=0`/`未登记` = `ZoneUnit.NodeId` 没回填；`在 nodeconfig 里查不到 peerHostPort` = 节点目录缺行 | 按 `detail` 补库（`ZoneUnit.NodeId` / `nodeconfig`）后重发。这是数据问题，**重发原命令不会变好** |
| `kick_out_user` 逐用户 `reason=FAILED` | 至少一台候选没给结论（连不上 / 超时 / 口令不对 / 对方仍在执行） | 看 `detail` 里的 peer；用应答里的 `requestId` 搜对端日志，区分「没发出」与「执行了但应答丢了」 |
| 对端回 `BAD_TOKEN` | 两端 `token` 不一致，或发起方没配 | 对齐 `-Dcom.zyd.game.peer.userCallConfigPath` 里的 `token`；这是拒绝，**不等于**人不在线 |
| 对端明细是 `ok … unchanged` | 对端加载到的内容与你一样（同一个版本） | 这是**正常结论**，不是失败：它没有重读、也没有踢人。要确认对端真的换了内容，看它的日志 `<PeerReloadOperation> … 已刷新（本进程 fingerprint A → B）` |
| 发起方回 `ok=0 failed=1` 且原因是 `transport=UNAVAILABLE` | 对端进程不在 / 端口不对 / 对端刚关服 | 先确认对端在监听（`event=peer.service.started`），再确认 `peers` 里的端口是**互调端口**而不是游戏端口 |
| 日志出现 `dangling>0` 的 WARN | 协议删了消息、映射表没跟着改（两个池的重载语义相反：描述符整体替换、映射累积） | 补映射或删映射后重新 `reload_proto`；**不会自动清理**，别指望它自己好 |
| 配置握手（cmd `90_1_0`）回 `status=disabled` | 本服没配 `-Dcom.zyd.game.gameplayConfig.dbProperties`（默认部署） | 这是**如实回报**：本服没有玩法配置。要启用就配库，不是故障 |
| 配置握手回 `status=notInitialized` | 配置链还没起来（握手来得太早，或单测里没跑配置链） | 看启动日志 `ConfigCaches 配置缓存已就绪`；客户端稍后重试即可，别把它当成 `disabled` |
| 配置握手连不上 / 服务端报 `NOT EXIST cmd2Msg mapping! cmd=0_0` | 引擎的 `-D…protoDescSetPath` / `-D…protoMappingPath` 没指向 `game-platform/proto` 根（或用了没 `install` 的旧 engine jar） | 两个路径都指向 `game-platform/proto`（或 `;` 追加各协议面目录）、**一次性**加载；改 engine 后先 `mvn install` 再跑（探针用的是本地仓库里的 jar） |

---

## 8. 已知边界（别指望它们）

- **Windows（开发）与 Linux（生产）的数字不可比**：传输实现由 Netty 可用性决定 ——
  Linux 用 epoll（原生），Windows 用 NIO。启动日志的 `<TransportEventLoopGroups> …（epoll=true/false …）`
  那一行就是判据，`false` 时会带原因（**Linux 上这一条是 WARN**，上线后 grep `WARN.*epoll` 应零命中）。
  压测留底的 `meta.txt` 里也写了 `传输实现=…`。
  跨环境只能比"形状"（随连接数/在途/端点数的趋势），不能比绝对值。
- **Linux 上线的第一步不是起引擎，是自检**（不需要 Linux 开发机，也不需要先起引擎）：
  ```bash
  java -cp "<engine + engine-demo + 依赖>" com.zyd.game.engine.demo.CheckPlatform
  ```
  它会说清"跑 epoll 还是 NIO、为什么、classpath 里的原生库是哪个架构、要不要改 classifier"，
  **Linux 上跑不上 epoll 时退出码是 1** —— 部署脚本可以直接据此拦下来。
- **只有 Linux 才有的三样能力**：`SO_REUSEPORT`（同端口多 Channel）、UDP GSO/GRO、`recvmmsg` ——
  **2026-10-27 已实现**（`udp.reusePort` / `kcp.reusePort` / `udp.gro`），并在 WSL 上实测：
  两个 UDP 端点绑同一端口成功、`UdpTransportRoundTripTest` 16 条在 epoll 上全绿。
  **配置了却跑不上 epoll 会启动失败**（不会静默忽略）。细节见
  `engine/docs/config-and-transport/cross-platform.md` §二十三·二。
  仍然成立的一句：**"Windows 上调出来的单线程上限"不是 Linux 的上限**（epoll + 批处理会更高）。
- **单机回环测不出广域网的代价**。回环不丢包、不排队、RTT≈0；KCP 的补帧代价 ≈ 一个 RTT，
  所以在回环上 KCP 与裸 UDP 的差别只有"确认/窗口/定时器"的固定开销（实测慢约 30%）。
  要弱网结论：用 `--loss` 注入丢包（本仓库已做），或在内核层做延迟（Windows 上要第三方工具）。
- **KCP 端点的吞吐上限是"一个线程"**（2026-10-20 实测）：单端口 KCP 在本机约 **22~25k 往返/秒**，
  且**与连接数、在途条数无关**（`--conns=1 --in-flight=16` 就是 24 700，`--conns=32` 仍 22 279）。
  机制：KCP 端点只绑一个 `DatagramChannel`，而 KCP 状态只能在它的 EventLoop 上访问 ——
  入站、重传、响应写出全在一个 worker 线程（32 条连接的认领日志全部来自 `Nio--WorkerEventLoop--0`）。
  **要更高吞吐需配多个 KCP 端点**（各自独立 EventLoop）；会话处理 offload 未做。
  选型含义：**KCP 适合帧同步，不适合高并发请求-响应**（后者用 TCP 或裸 UDP）。
  **多端点实测有效**（2026-10-20）：请求-响应 1→2→4 端点 = 21.9k → 40.2k → 63.4k 往返/秒
  （同机共享 CPU，倍数是 1.83×/2.90×，应读作"至少"）；**推送 单端点 ~61k 帧/秒**，
  2 端点就撑住 100 连接 × 800Hz（p50 639us）。
  **容量换算：20Hz 帧同步下单端点约 3 000 客户端、4 端点约 12 000**；
  但**别用饱和吞吐当运营值**（单端点 800Hz 时 p50 已 69ms、p99 3.3s）。
  压测端用 `--kcp-endpoints=N` 量扩容比（暂不支持与 `--loss` 同用）。
- **分进程 ≠ 分机器**。`--engine=external` + `RunEngine` 解决了"两边抢同一批 CPU"，
  但没有跨机器的网络路径。没有第二台机器时，这是能做到的最好近似。
- **裸 UDP 没有加密**。KCP 有 AEAD；裸 UDP 只有认领凭证（防伪造源地址），内容仍是明文。
- **KCP 的 AEAD 不做重放窗口**（靠 KCP 自己的 sn 去重）；一次性边界由认领凭证负责。
- **每会话密钥只在 TLS 可靠通道下才真正加固**：明文 TCP 上凭证可能被旁观，
  但旁观者仍需 PSK 才能派生。
- **`claimTimeoutMS` 默认 5s 在 ≥20% 丢包下偏紧**（实测 20% 丢包会出现 `EXPIRED`、多一轮重新登录）；
  但**判据不是"网络延迟"，而是"客户端一轮认领的重试预算"**：
  `claimTimeoutMS ≥ 认领重试次数 × 单次等待上限`（默认 3 × 3s = 9s → 配 **10s**）。
  实测 10s 与 30s 效果逐项相同 —— **别默认配 30s**，配大了会让"伪造源地址的人"
  能占更久的未认领会话（它同时是安全参数）。
- **fleet 模式只压真实 上游工程 业务服**，对着自有引擎跑不通（没有那些业务处理器）。
- **`fastResend` 只在"一条消息跨多个分段"时才有可测效果**：64B 载荷（单分段）下 0/2/5 完全相同，
  因为快速重传靠"后到的 ACK 跳过某个分段"触发，而串行请求-响应同一时刻只有一个分段在途。
  把载荷放大到跨分段（`--payload=4000 --kcp-mtu=1400` = 3 段/条）后差异立刻出现：
  5% 丢包下 `fastResend=2` 比 `0` **+15% 吞吐、p99 低 19%**；10% 丢包下 **+22% / −24%**；
  而 `5` 反而更差（重传放大，−21%）。**默认 2 就是最优，别关也别往大调。**
- **本仓库不是 git 仓库**：改动只在工作区，没有回滚点 —— 改配置/代码前自己备份。

---
