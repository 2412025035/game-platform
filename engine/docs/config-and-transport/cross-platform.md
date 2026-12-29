# engine 文档 §二十三：跨平台（Windows 开发 / Linux 生产）

> **来源（2026-12-29 重组）**：原 `engine/docs/03-config-and-transport.md` §二十三，正文原样迁移，小节号沿用。
> 入口与目录见 `engine/docs/03-config-and-transport.md`；跨文件引用仍按原小节号在入口目录里定位。

## 二十三、跨平台：Windows 开发 / Linux 生产（2026-10-20）

**结论先说**：代码是跨平台的（传输实现由 Netty 的可用性决定，配置与线上格式完全相同），
但**两边的性能数字不可比**，而且"Linux 上没跑上 epoll"这件事**必须能看出来**。

**部署前自检（不需要起引擎，也不需要 Linux 开发机）**：
```bash
java -cp "<engine + engine-demo + 依赖>" com.zyd.game.engine.demo.CheckPlatform
```
它会打印：OS/架构/JVM、`Epoll.isAvailable()` 与**不可用原因**、
**classpath 里到底带了哪些 epoll 原生库**（扫 jar 的 `META-INF/native/`，文件名直接写着架构）、
本机架构与原生库是否匹配、UDP 的 `SO_RCVBUF`/`SO_SNDBUF` 默认值。
**退出码**：`0` = 本机可以按预期跑；`1` = **Linux 上 epoll 不可用**（部署脚本可以据此拒绝上线）。
实测（Windows 开发机）：报 `NIO`、列出 `libnetty_transport_native_epoll_x86_64.so`、退出码 0。

### 二十三·一、传输实现是怎么选的
`TransportEventLoopGroups.acquire()` 用 `Epoll.isAvailable()` 决定：

| 平台 | 实现 | 线程名 | 备注 |
|---|---|---|---|
| Linux（x86_64，原生库在 classpath） | `MultiThreadIoEventLoopGroup` + `EpollIoHandler.newFactory()` + `EpollDatagramChannel` / `EpollServerSocketChannel` | `Epoll--WorkerEventLoop-N` | 生产目标 |
| Windows / macOS / Linux 缺原生库 | `MultiThreadIoEventLoopGroup` + `NioIoHandler.newFactory()` + `NioDatagramChannel` / `NioServerSocketChannel` | `Nio--WorkerEventLoop-N` | 开发机常态 |

> 2026-12-02：netty 4.2 里 `EpollEventLoopGroup` / `NioEventLoopGroup` 已标记 `@Deprecated`
> （它们只是 `MultiThreadIoEventLoopGroup` 的薄包装），所以改用后者 + `IoHandler` 工厂。
> 行为不变：同一组 `MultiThreadIoEventLoopGroup`、同样的线程名、同样的 `Epoll.isAvailable()` 判定。

**启动日志第一行必须核对**（2026-10-20 起带原因，且**Linux 上是 WARN**）：

```
<TransportEventLoopGroups> 创建共享 event loop 组：1 boss + 4 worker 线程（epoll=true：Linux 原生传输）
<TransportEventLoopGroups> 创建共享 event loop 组：1 boss + 4 worker 线程（epoll=false：已回退 NIO。原因：java.lang.ExceptionInInitializerError）。Windows 上这是正常的；Linux 上出现它说明 epoll 原生库没加载上 …
```

**Linux 上这条是 WARN 而不是 INFO**：Windows 没有 epoll 是正常的，而 Linux 上没有 epoll
意味着"生产环境静默降级成 NIO"。级别差异就是判据 —— 上线后 grep `WARN.*epoll` 应当**零命中**。

**为什么必须看它**：原生库不在 classpath 时**不会报错**，只是静默退回 NIO ——
表现是"功能都对、吞吐和连接数悄悄变差"，属于最难发现的一类回归。
**Linux 上出现 `epoll=false` 的第一嫌疑是 classifier**：`game-platform/pom.xml` 里
`<netty.epoll.classifier>linux-x86_64</netty.epoll.classifier>`，若生产是 **aarch64**
（ARM 服务器 / Apple Silicon 上的 Linux 容器）就必须换成 `linux-aarch_64`，
否则永远跑 NIO。**守它的用例**：`TransportEventLoopGroupsTest.epollSelectionFollowsNettyAvailability`
（断言 `isEpoll() == Epoll.isAvailable()`，两种平台上都成立）。

### 二十三·二、只在 Linux 上可用的能力（**2026-10-27 已实现，WSL 实测通过**）

> **状态（用户 2026-10-27 拍板：要做）**：下面三项**已实现**，并在 **WSL(Ubuntu, kernel 6.18)**
> 上做了实测。判据与证据见本节的表格与"实测记录"。
> **为什么先在 Windows 上开发、在 WSL 上验**：本仓库的日常验证环境是 Windows（没有 epoll），
> 所以"只在 Linux 上生效"的能力必须有一条**能在 Windows 上跑的守卫**（配置层 + 没有 epoll 时
> 必须启动失败）加一条**只能在 Linux 上跑的守卫**（真的绑上、真的收到包）。

| 能力 | 配置键 | 实现落点 | 验证 |
|---|---|---|---|
| `SO_REUSEPORT`（同端口多 `DatagramChannel`） | `udp.reusePort` / `kcp.reusePort` | `NettyDatagramTransportEngine.bind()` 里 `bootstrap.option(EpollChannelOption.SO_REUSEPORT, true)`（**必须在 bind 之前**） | **端到端**：`UdpReusePortBindTest`（两个 UDP 端点同端口都绑成功 + 数据报被收到）；敏感性：去掉那个 option → 第二个 bind `error(-98) Address already in use` |
| UDP GSO / GRO | `udp.gro` | 同上，`EpollChannelOption.UDP_GRO` | **选项层**：WSL 探针实测 `isUdpGro=true`；**正确性层**：`UdpGroDatagramCountTest`（20 个背靠背数据报仍是 20 条，不丢不合并）；敏感性：把计数挪进"每会话只报一次" → `expected:<20> but was:<1>`（正是"聚合结果被当成一个数据报"的失败签名） |
| `recvmmsg` / `sendmmsg` | 无需配置 | Netty 的 epoll 传输在支持的平台上自己就用 | 随 epoll 生效（WSL 上 `Epoll.isAvailable=true`，`UdpTransportRoundTripTest` 16 条全绿） |

**"配了必须生效"的红线**（与 TLS 同一条判据）：这三个键只在 epoll 上有效，**配了却跑不上 epoll
就启动失败**并点名端点与键（`NettyDatagramTransportEngine#requireEpollFor`）。
静默忽略的后果是"我开了 reusePort"变成一句假前提，而表现只是"还是只有一个线程在收"。

**同端口与端口冲突校验的配合**：默认两个端点不能配同一端口；只有**同端口的所有端点**都写了
`reusePort: true` 才放行（只写一个的话第二个 bind 仍然失败，而那时报错指向网络层）。
校验抽成了纯函数 `TransportManager#checkPorts`，所以"放行/拒绝"在 **Windows 上也能断言**
（`DatagramSocketOptionTest` 里 5 条）。

**实测记录（WSL Ubuntu，kernel 6.18.54.1-microsoft-standard-WSL2，12 核）**：

```
Epoll.isAvailable = true
SO_REUSEPORT: two channels bound on 127.0.0.1:39312 -> OK      ← Netty 探针
UDP_GRO: option accepted, isUdpGro=true                        ← Netty 探针
<TransportEventLoopGroups> ... （epoll=true：Linux 原生传输）    ← 引擎自身
<UdpNettyEngine> listening on /127.0.0.1:56764 (明文)           ← 两个端点，同一个端口
<UdpNettyEngine> listening on /127.0.0.1:56764 (明文)
UdpReusePortBindTest: Tests run: 1, Failures: 0                ← 端到端
DatagramSocketOptionTest: 8 run / 0 fail / 3 skipped           ← 3 条"没有 epoll"的反例在 Linux 上按设计跳过
UdpGroDatagramCountTest:  1 run / 0 fail                       ← 20 个背靠背数据报仍是 20 条（不丢不合并）
UdpTransportRoundTripTest: 16 run / 0 fail                     ← 裸 UDP 全链路在 epoll 上跑通
```

**没验的部分（写清楚，别当成已验证）**：
- `UDP_GRO` 的**"内核真的发生了聚合"**没有验 —— 聚合只在"同一批到达"时触发，回环上还未必走
  NAPI/GRO，用例无法稳定地把它逼出来（强行断言就是造一条飘用例）。
  已经验的是**安全的那一半**：开了之后 20 个背靠背数据报仍是 20 条，**不丢、不合并**
  （`UdpGroDatagramCountTest`）。要验聚合本身得在真网卡上抓包或看 `udp_gro` 统计，属于压测环境的事。
- `SO_REUSEPORT` 的**分流均衡性**（内核按四元组把流量摊到各 Channel 的均匀程度）没有量；
  要量它得在 Linux 上跑压测，属于 `windowbench` 的活。
- KCP 端点没有 `gro`：状态机按数据报边界推进，聚合路径未实测，**不给它开口子**。

**强制传输实现（系统属性 `com.zyd.game.engine.transport.impl`，2026-10-27 加）**：
`auto`（默认，有 epoll 就用）/ `nio`（即使有 epoll 也强制 NIO，**对照组**）/ `epoll`（必须有 epoll，
取不到就**启动期失败**）。
**为什么需要它**：要回答"epoll 比 NIO 快多少"，必须<b>同一内核、同一网络栈</b>下只换实现 ——
否则量到的是两台机器/两套虚拟化的差别（实测踩到：Windows/NIO 35 197 往返/秒 vs WSL2/epoll 27 161，
那组数字不能相减）。windowbench 侧对应 `--transport-impl=`。
判据：`nio` 与"取不到 epoll 的降级"必须<b>在日志里分得开</b> —— 前者是 INFO 且写明"这是对照组，
不是降级"，后者在 Linux 上是 WARN。第一版没区分，`--transport-impl=nio` 的输出与真降级一字不差。

**怎么在 WSL 上复现（实测可用的最小步骤，不需要 root）**：

> **⚠️ WSL 的定位（用户 2026-10-27 拍板）：只验正确性，不量性能。**
> WSL 用来在 Windows 上确认 epoll 模式**跑得通**（代码路径、选项生效、日志、用例全绿）；
> **它无法正确测算 Linux 上的性能** —— 同机实测：Windows 原生 35 197 往返/秒，
> 而 WSL2 里无论 NIO 还是 epoll 都只有 26.6k~27.5k（瓶颈是 Hyper-V + virtio 的虚拟网络栈）。
> 所以 WSL 上的吞吐/延迟**不能**当 Linux 基线、**不能**用来比 epoll 与 NIO、**不能**与外部 Linux 数字对照。
> 性能结论只能在原生 Linux 上量。证据与推导：`windowbench/results/2026-10-27_wsl-epoll-correctness/meta.txt`。
```bash
# 1) 装 JDK 25 到用户目录（GitHub 直连不通，用清华镜像）
curl -L -o /tmp/jdk25.tar.gz \
  https://mirrors.tuna.tsinghua.edu.cn/Adoptium/25/jdk/x64/linux/OpenJDK25U-jdk_x64_linux_hotspot_25.0.5_8.tar.gz
mkdir -p ~/jdk25 && tar xzf /tmp/jdk25.tar.gz -C ~/jdk25 --strip-components=1

# 2) 用 Windows 侧的本地仓库跑用例（路径经 /mnt/g 挂载；-o 离线）
export JAVA_HOME=~/jdk25
export PATH=$JAVA_HOME/bin:$PATH
cd /mnt/g/<repo>/platform
mvn -B -o -Dmaven.repo.local=/mnt/g/apache-maven-3.9.9/repository \
    -pl engine test -Dtest='UdpReusePortBindTest,DatagramSocketOptionTest,UdpTransportRoundTripTest'
```

判据：日志里要能看到 `epoll=true：Linux 原生传输` 与**两行同一个端口的**
`<UdpNettyEngine> listening on /127.0.0.1:<port>`。看不到 `epoll=true` 就说明原生库没起来，
那一次的 `reusePort` 结论不成立（`UdpReusePortBindTest` 会自己跳过）。

Windows 上这三样都没有，所以**"在 Windows 上调出来的单线程上限"不能当成 Linux 的上限**，
反过来也一样：Linux 的 epoll + 这些批处理能力会让单线程上限更高。

### 二十三·三、平台无关但容易踩的四处

1. **文件名大小写**：Linux 区分大小写。配置文件名必须与代码里的常量**逐字符一致**
   （`engine.yaml` / `transport.yaml` / `handler.yaml` / `extension.yaml` / `observer.yaml`），
   Windows 上写 `Engine.yaml` 也能读到，Linux 上直接读不到 —— 而"读不到"走的是默认值，
   表现是"配置没生效"。
2. **路径分隔符**：生产代码统一用 `File.separator`（`EngineConfig` / `StatusFileWriter` / `IPListConfig`），
   配置里写 `/` 也能用（JDK 在 Windows 上接受 `/`）。**不要在配置或脚本里写死 `\`**。
3. **文件编码**：本仓库的源文件是 UTF-8 无 BOM；Linux 上的工具链对 BOM 更敏感
   （`javac` 会报"非法字符 '\ufeff'"）。改文件时不要用会加 BOM 的方式回写。
4. **行尾**：只有测试里的 HTTP 报文用 `\r\n`（协议要求），其余不受影响。

### 二十三·四、跨环境的数字怎么比

`windowbench` 的 `meta.txt` 与报告头部从 2026-10-20 起都会写一行 **`传输实现=epoll…/NIO（epoll 不可用：…）`**
（见 `RunOwnEngineBaseline.transportImplLabel()`，用反射探测，不给本模块加 Netty epoll 的模块依赖）。

**判据**：只有在**同一种传输实现**下的两组数字才可以比。
Windows(NIO) 与 Linux(epoll) 之间只能比"形状"（随连接数/在途/端点数的趋势），不能比绝对值。
