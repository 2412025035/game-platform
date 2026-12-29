# 使用手册 §3.1–§3.4、§3.6：配置来源、engine/transport/handler 与额度扩容落库

> **来源（2026-12-29 重组）**：原 `docs/reference/user-guide.md` §3.1–§3.4、§3.6，正文原样迁移，小节号沿用。
> 入口与目录见 `docs/reference/user-guide.md`。

## 3. 配置速查

### 3.1 五个文件谁管什么（以及覆盖顺序）

| 文件 | 管什么 |
|---|---|
| `engine.yaml` | 网络、会话、打印、IP 黑白名单 |
| `transport.yaml` | 传输端点列表（TCP / WebSocket / UDP / KCP，含 TLS 与各自的子块） |
| `handler.yaml` | 处理器表的**载荷格式**、管理通道（admin） |
| `extension.yaml` | 扩展表 + 扩展观察者 |
| `observer.yaml` | 服务端观察者（生命周期钩子） |

**加载顺序**（后者按键覆盖前者，**键出现才生效**）：

1. 配置目录（`configPath`）下的这 5 个文件；
2. **工作区目录**（`workspaceConfigPath` 的父目录）下的**同名**文件 —— 只想覆盖端口就放一个只写 `tcpServerPort` 的 `engine.yaml`；
3. `workspace.yaml`（旧版单文件覆盖，仍生效但会告警，建议改用第 2 种）。

把某段写到"不属于它"的文件里**仍然会生效**，但会打一条告警指名该挪到哪个文件。

### 3.2 `engine.yaml` 键表

| 键 | 默认 | 说明 |
|---|---|---|
| `host` | `0.0.0.0` | 监听地址 |
| `tcpServerPort` | — | **只在没配 `transportEngines` 时**生效；配了端点列表后这个键不生效（会告警） |
| `tcpInByteNumLimit` | — | 单个上行帧长度上限；UDP 的接收缓冲默认 = `4 + 它` |
| `tcpMaxConnLimitPerIP` | — | 单 IP 连接上限 |
| `tcpTotalMaxConnLimit` | — | 总连接上限 |
| `ioWorkerThreads` | `0` | 共享 event loop 组的 worker 线程数：`0` = 内置默认（4，改造前行为）、正数 = 指定、负数 = 启动期失败。**只在组首次创建时生效**（进程级共享） |
| `shutdownDrainTimeoutMS` | `0` | 优雅停服宽限期（毫秒）：`0` = 立即停服；正数 = 先停监听、等在途请求排空（最多这么久）再回滚。观察者可覆写 `onServerDraining()` 广播停服公告 |
| `enableXtPBResponseWithSeq` | `false` | 响应是否带序号（与客户端约定一致才行） |
| `ipWhiteFile` / `ipBlockFile` | 不配 = 空名单 | 相对**工作区目录**；每行一个 IP，段写 `192.168.1.1-3`（不是 `1.1-1.3`） |
| `session.validateTimeoutMS` | — | 登录校验窗口 |
| `session.idleStartTimeS` / `idleEventPeriodMS` / `idleKickoutTimeS` | — | 空闲检测三段（UDP/KCP 的会话回收**也走这套**，没有专属键） |
| `print.output` / `print.pingPongOutput` | — | 只影响 debug 日志 |

### 3.3 `transport.yaml`：端点与子块

```yaml
transportEngines:
  - className: "com.zyd.game.engine.transport.tcp.TCPNettyEngine"          # 可省略 = TCP
    port: 61234
  - className: "com.zyd.game.engine.transport.websocket.WebSocketNettyEngine"
    port: 61235
  - className: "com.zyd.game.engine.transport.udp.UdpNettyEngine"
    port: 61236
    udp:
      maxDatagramBytes: 1400
      claimTimeoutMS: 5000
  - className: "com.zyd.game.engine.transport.kcp.KcpNettyEngine"
    port: 61237
    kcp:
      mtu: 1400
      interval: 10
      aead:
        key: "…64 个 hex 字符…"
        keyId: 7
        perSessionKeys: true
```

**端点表的两条硬约束**（都在启动期校验）：

- `port` **必填**，不会回落到 `tcpServerPort`；`0` = OS 分配（本地调试常用）。
- 端口不能重复（一个端口只能绑一个引擎）；重复会指名是第几项。

**`tls` 子块**（TCP / WebSocket 端点才认；配在 UDP / KCP 上**启动期失败**）：

| 键 | 默认 | 说明 |
|---|---|---|
| `certFile` | — | 证书链（PEM），必填 |
| `keyFile` | — | 私钥（PEM，**必须是 PKCS#8**：`-----BEGIN PRIVATE KEY-----`） |
| `keyPassword` | 不写 = 私钥未加密 | |
| `clientAuth` | `none` | `none` / `optional` / `require`（mTLS） |
| `trustCertFile` | — | 签发客户端证书的 CA；`clientAuth != none` 时**必填** |

PKCS#1 私钥先转换：`openssl pkcs8 -topk8 -nocrypt -in old.key -out server.key`

**`udp` 子块**（只对 UDP 端点有意义；配在别的端点上启动期失败）：

| 键 | 默认 | 说明 |
|---|---|---|
| `maxDatagramBytes` | `4 + tcpInByteNumLimit` | 单个数据报接收上限。配小了**静默截断**大消息，建议公网 1200~1400 |
| `claimTimeoutMS` | `5000` | 认领凭证有效期 **同时**是未认领会话的回收超时。**配多少由客户端的重试预算决定**：`≥ 认领重试次数 × 单次等待上限`（默认 3×3s=9s → 配 **10000**）。实测 20% 丢包下 5s 会出现 `EXPIRED`（多一轮重新登录），10s 与 30s 都是 0 次 —— 够用后再配大没有收益，反而延长"伪造源地址可占用的未认领会话" |

**`kcp` 子块**（只对 KCP 端点有意义）：

| 键 | 默认 | 范围 | 说明 |
|---|---|---|---|
| `mtu` | `1400` | `[50,1500]` | 单个 KCP 分段上限，同时决定接收缓冲；开 AEAD 时须 `mtu + 33 <= 1500`（即 ≤1467） |
| `nodelay` | `1` | `0/1/2` | 0=普通（RTO 下限 100ms）、1=无延迟（30ms）、2=更激进 |
| `interval` | `10` | `[10,5000]` | 内部刷新间隔（毫秒） |
| `fastResend` | `2` | `0`=关闭 | 快速重传阈值 |
| `noCongestionControl` | `1` | `0/1` | 帧同步通常关掉拥塞控制 |
| `sndWnd` / `rcvWnd` | `128/128` | `rcvWnd >= 128` | 窗口（分段数） |
| `claimTimeoutMS` | `5000` | 正数 | 与 `udp.claimTimeoutMS` 同语义 |

**`kcp.aead` 子块**（默认关闭；写了就必须生效）：

| 键 | 默认 | 说明 |
|---|---|---|
| `key` | — | **32 字节密钥的 hex（64 字符）**，不要 `0x`、不要空格 |
| `keyId` | `1` | 线上明文头里的密钥标识，正整数 |
| `perSessionKeys` | `false` | `true` = 每条会话用「PSK + 登录凭证」派生的密钥（客户端必须做同样的事） |

线上格式：`[1字节版本][4字节keyId][12字节nonce][密文][16字节 GCM tag]`，**每个数据报多 33 字节**。

### 3.4 `handler.yaml` / `extension.yaml` / `observer.yaml`

`handler.yaml`：

```yaml
messageHandlerFactory:
  handlers:
    - type: 3                  # 1=ADMIN 2=CmdPb(无序号) 3=PING_PONG 4=CmdPb(带序号)
      requestMsgInputType: 1   # 0=protobuf，非 0=JSON

admin:                         # 两个通道各自独立，且都 fail-closed（没配齐 = 禁用）
  accessibleIpRegex: '^127\.0\.0\.1$'
  user: 'gm'
  password: 'change-me'
  superUserMd5: ''             # 比对的是 MD5 十六进制串（小写），不是明文
  superPasswordMd5: ''
```

- **不要写 `clazz`**：处理器类由代码里的枚举决定，配了会打 WARN 且不生效。
- 带反斜杠的正则请用**单引号**（YAML 双引号里 `\.` 是非法转义，会直接报 `Failed to load yaml config`）。

`extension.yaml` / `observer.yaml`：都是"按类名反射创建（无参构造）"，类名写错 = 启动期失败并带 id 与类名。

```yaml
extensionFactory:
  observer:
    className: "com.example.MyExtensionObserver"
  extensions:
    - id: -1
      className: "com.example.extension.AdminExtension"
```

```yaml
serverObserver:
  className: "com.example.MyServerObserver"
```

### 3.6 actor 额度扩容落库（`com.zyd.game.permitExpansionLogConfigPath`，可选）

actor 支持**观测驱动的 lane 窗口自动扩容**（类型覆写 `ActorTypeEntry#modulePermitExpansionPolicy()` 才生效；
判据是本周期被 cap 挡回去的次数 `denied > 0`，步长 +50%，上限取「策略里写的 `maxPermits`」与
「当前窗口 × 4」的较小者）。**每次扩容是一行事实记录**，GM 只读展示。

落库不是自动的：要让 GM 看到，游戏服必须配这个系统属性。**不设 = 不落库**（本地开发常见）。

| 项 | 内容 |
|---|---|
| 系统属性 | `-Dcom.zyd.game.permitExpansionLogConfigPath=<文件>`；**不设 = 不落库**（GM 里查不到扩容记录，调度与扩容本身照常工作） |
| 文件内容 | `url` **必填**（指向 `platform_gm`，见 `db/schema/13-platform_gm.schema.sql`）；`user` / `password` / `driver` 可选；`nodeId` 可选（写进 `NodeId` 列，用来区分是哪台扩的容）。配了但文件不存在、缺 `url`、键名写错（例如 `urlz`）= **启动失败**（写库静默不生效比不写更难查） |
| 写什么 | `platform_gm.actor_permit_expansion_log`：`OccurredAtMs` / `NodeId` / `Module` / `Profile` / `FromPermit` / `ToPermit` / `DeniedInWindow` / `MaxPermits`，**只增不改**。**列名沿用旧表结构**：2026-12-10 起 `Module` 与 `Profile` 两列都写 **lane 名**，`FromPermit` / `ToPermit` 是**窗口前后值**，`MaxPermits` 是窗口上限（改列名要迁移既有数据，本期不动表） |
| 判据 | 启动日志 `<ActorPermitExpansionLog> 扩容事件落库已启用，table=actor_permit_expansion_log, nodeId=…`；扩容时日志还有一行 `<ActorTypePermit> EXPANDED lane=…, window=384->576, windowMax=…, deniedInWindow=…` |
| GM 只读 | GM 界面「额度扩容」页，或 `GET /api/gm/actor-permits/expansions?module=&fromMs=&toMs=&limit=&offset=`（默认最近 24 小时、每页 50 行；时间跨度上限 31 天，越界回 400）。**GM 不能改额度**：扩容判据只有游戏进程里有，让 GM 写会让「人工值」与「自动值」互相覆盖 |
| 丢了怎么办 | 写不进去（队列满 / 库不可用）时**丢弃并计数**，绝不阻塞上报线程；丢弃会以限流 WARN 打在 `actor-permit-expansion-log` 线程上。所以「GM 里少了一条扩容」可能是真没扩，也可能是落库被丢——看这条 WARN 能区分 |
