# server-rpc §10–§10.2：跨服进程、通用互调层与契约层

> **来源（2026-12-29 重组）**：原 `server-rpc/README.md` §10–§10.2，正文原样迁移，小节号沿用。
> 入口与目录见 `server-rpc/README.md`。

## 10. 跨服进程（`CrossServerProcess`，2026-11-05；2026-11-09 改为「通用互调 + 可插拔路由」）

**形态（用户拍板）**：类似 `mainserver`，但**不对接游戏用户** —— 没有会话、没有登录。
它处理的是来自 `mainserver` 的「涉及跨服 / 跨进程」的用户请求：按固定的战区版本做路由，
交给注册的处理器执行，再把结果带回 `mainserver`。

```powershell
java -cp "<server-rpc + 依赖 + 日志绑定>" `
     com.zyd.game.rpc.crossserver.CrossServerProcess --config=<properties 文件>
```

配置键（未知键一律报错）：

| 键 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `purpose` | 是 | — | 战区用途；一个进程只服务一个用途 |
| `publishHost` / `publishPort` | 是 | — | 发布服务的 gRPC 地址（取战区快照） |
| `pinnedVersion` | 是 | — | 要固定的版本号（必须为正）。**不给默认值**：给「取最新」等于把「按版本启动」变成「按当前启动」 |
| `listenPort` | 是 | — | 本进程监听的 gRPC 端口；`0` = 系统分配（`READY` 行报实际端口） |
| `deadlineMs` | 否 | `5000` | 单次 RPC 超时 |

退出码：`0` = 正常关闭；`1` = 启动失败（无日志绑定 / 版本钉不上 / 连不上发布服务 / 端口占用）；
`2` = 用法或配置错误。协议行：`[CrossServer] READY purpose=… listenPort=… pinnedVersion=… periodKey=… digest=…`
与 `[CrossServer] STOPPED …`。

**协议分两层**（2026-11-09 用户拍板：「跨服调用是一种模式，不是一份写死的协议」）：

1. **通用互调层**（`peer.proto`，见 §10.1）：一个 `Call` 方法，信封 = **操作名 + 上下文（字符串键值对）+ 字节负载**；
   响应 = 五种状态 + 原因码 + 字节负载 + 说明 + 回填上下文。**它不含战区 / 版本 / 服号** ——
   mainserver → 跨服、跨服 → mainserver、GM → mainserver 都用这一份；
2. **跨服语义层**（`CrossServerRouter` 的实现）：从 context 里读 `purpose` / `zone_id` /
   `snapshot_version` 决定分片。语义结论（`VERSION_MISMATCH` / `NO_ROUTE`）是 `REJECTED` 的
   **原因码**，由 `CrossServerClient` 映射成带类型的 `Status`。

**五种协议结论 + 三种跨服原因码**（调用方处置不同，不能折成一种）：

| 状态 / 原因码 | 含义 | 调用方该做什么 |
|---|---|---|
| `OK` | 处理器成功 | 用返回负载 |
| `REJECTED` + `VERSION_MISMATCH` | 调用方钉的版本 ≠ 服务端固定的 | **不要自动改用服务端版本重发**（那正是「同一活动跨版本」的来源）；响应 context 带回服务端的版本 |
| `REJECTED` + `NO_ROUTE` | 该服在本版本被排除 | 合法结果，**不要重试** |
| `REJECTED` + `INVALID_ARGUMENT` | 缺 `purpose` / `zone_id`，或用途与本进程不一致 | 改配置或改请求 |
| `UNSUPPORTED` | 本进程没注册这个操作 | 部署缺件 / 操作名拼错（消息里列出已知操作） |
| `INVALID_ARGUMENT` | 请求本身不合法（空 operation） | 改代码 |
| `FAILED` | 处理器抛异常，或原因码不认识 | 看消息（带类型与原因，堆栈在服务端日志） |

**未知原因码一律归 `FAILED`，不能当 `OK`**：新加的原因码在旧客户端上会显示消息，而不是让调用方拿空负载去结算。

传输故障（`UNAVAILABLE` / `DEADLINE_EXCEEDED`）**照常抛** `StatusRuntimeException` —— 它是「没拿到结论」，
与上面这些「拿到了结论」在重试与告警上完全不同。

**业务操作怎么接（2026-11-10 起有登记点）**：业务模块自己写一个 `main` —— **先登记、再转调**
`CrossServerProcess.main(args)`（public 入口，进程参数与退出码都不变）：

```java
public static void main(String[] args) {
    // 推荐：契约层（接口即协议），一个接口方法一个操作
    CrossServerOperations.registerContract(SettleContract.class, new SettleImpl(), SettleCodec.ALL);
    // 或字节层：自己解负载，输入里带已经算好的 Route
    // CrossServerOperations.register("settle.reward", call -> ...);
    CrossServerProcess.main(args);
}
```

三种写法各有位置：
- **契约层**（推荐）：`@PeerContract` 接口 + `PeerMethodCodec`，适配由 `CrossServerContracts.adapt` 完成 ——
  调用方可以原样用 `PeerRemotes.remote(契约, 客户端, codecs)`，不需要知道对端是跨服进程；
- **字节层** `CrossServerHandler`：输入里带着**已经算好的** `CrossServerRouter.Route`（分片号 + 回填元信息 +
  领域附加对象）。处理器**不要再自己算路由** —— 两处算法一漂移就会出现「路由到这里、按另一个组的规则结算」。
  需要把 group / period 回显出来的**诊断类**操作用这条（契约层拿不到 Route，见 §10.2 的理由）；
- 内置诊断操作 `warzone.info`（返回 `zone=…;group=…;version=…;period=…`）由进程自己加，**不经过登记表**。

**登记表的三个约束**（与 `mainserver` 的 `PeerOperations` 完全同构）：
同名操作拒绝（谁生效取决于登记顺序）；端口起来之后 `seal()` → 再登记抛
（晚登记**不会生效**，对端只看到 `UNSUPPORTED`，与「根本没写这个操作」无法区分）；
关闭后 `unseal()` → 允许重启重新登记。按契约登记是**先整体校验再登记**（不留半个契约）。
`READY` 行末尾的 `operations=…` 列出实际生效的操作 —— 排障先看它。

**为什么不按配置类名反射加载**：登记是编译期就能查的事（契约、codec、实现类型）；反射加载会把
「类名写错」推迟到运行期，失败信息只剩一条 `ClassNotFoundException`。

**换一种路由规则不改协议**：换一个 `CrossServerRouter` 实现即可（按战区 / 渠道 / 战场 / 自定义键）。
`CrossServerRoutingTest` 用一条**与战区无关**的规则（按 `shard` 上下文键分组）跑完整 loopback，
证明「协议与业务处理器都不用改」。

## 10.1 通用互调层（`com.zyd.game.rpc.peer`，2026-11-09）

**为什么抽出来**：跨服只是「两个进程之间按名字调一个操作」的一个实例。方向不固定
（mainserver → 跨服、跨服 → mainserver、GM → mainserver），把业务字段（战区 / 版本 / 服号）写进协议
会让每加一种调用就要改协议 + 重生成 `.ds`。所以协议只固定**信封**，业务放 `context` 与 `payload`。

| 类型 | 作用 |
|---|---|
| `PeerCallServer` | 服务端：按 `operation` 分发；五种结论；处理器抛异常折成 `FAILED`（堆栈留服务端日志） |
| `PeerCallClient` | 客户端：发一条、解一条。**不重试、不缓存、不判断业务语义**（跨服操作可能不幂等） |
| `PeerCallHandler` / `PeerResult` | 一个操作一个实现；返回值 = 负载 + 回填给调用方的元信息 |
| `PeerCallRejectedException` | 业务拒绝：带**机器可读原因码**与可选回填上下文（与「抛异常」分开） |
| `PeerStatus` / `PeerCallReply` | 五种结论与它们的统一载体 |

**放进 `server-rpc` 而不是 `rpc-core`**：`rpc-core` 是传输底座（通道、方法描述符、起服务），
刻意保持「零业务消息」；而「互调协议面」正是本模块的定位。

## 10.2 契约层：用接口定义协议（`com.zyd.game.rpc.peer.contract`，2026-11-09）

**为什么**：§10.1 的协议面还是「操作名字符串 + 字节负载」—— 业务侧要自己拼名字、自己判状态、
自己解负载，名字拼错只能到联调才发现。契约层把它抬到接口：**两侧共享同一个接口**，
编译器保证参数个数/类型/返回类型一致。

```java
@PeerContract("warzone")            // 操作名 = warzone.getSnapshot
public interface WarZoneQueryContract {
    byte[] getSnapshot(long version);   // 返回类型由 codec 决定（可以是业务类型）
}
```

| 一侧 | 写法 |
|---|---|
| **服务端**（纯业务，不认识网络） | `class WarZoneQueryImpl implements WarZoneQueryContract { ... }`，然后 `PeerBindings.bind(契约, 实现, codecs)` 交给 `PeerCallServer`；在 `mainserver` 里是 `PeerOperations.registerContract(...)` |
| **调用方**（独立的远端实现） | `PeerRemotes.remote(契约, peerCallClient, codecs)` —— 拿到一个实现了接口的对象，每次调用走一次互调；需要重试 / 缓存 / 指标时改手写 `XxxRemote implements Xxx`，用 `PeerCalls.call(...)` |

**编解码是每个方法一段代码**（`PeerMethodCodec` 的四个方向：编码请求 / 解请求 / 编码返回 / 解返回）。
它不绑定格式：protobuf（`.ds` + `DynamicMessage`）、轻量二进制、UTF-8 字符串都可以，两侧用同一个 codec 类即可。
理由：自动推导只能覆盖基础类型，参数一旦是业务对象就得靠反射猜字段 —— 猜错的表现是「字段永远是默认值」，不报错。

**创建/绑定时就拒绝的写法**（都「编译通过、运行期才暴露」，且暴露形态误导）：

| 写法 | 为什么拒绝 |
|---|---|
| 重载方法 | 操作名 = 前缀 + 方法名，两个同名方法撞成一个，其中一个永远调不到 |
| 静态方法 | 没有「被调用的对象」，把它当远程方法只会误导 |
| `default` 方法 | 有本地实现，永远走不到网络，留在接口里会让人以为它被远程执行了 |
| 缺 / 多 codec | 缺 → 那个方法永远调不通；多 → 方法名拼错，真实方法静默走不到 |

**失败语义与手写 stub 完全一致**：`REJECTED` → `PeerCallRejectedException`（原因码原样带回）；
`UNSUPPORTED` / `INVALID_ARGUMENT` / `FAILED` → `PeerRemoteException`（带状态）；
传输故障 → `StatusRuntimeException`（没拿到结论）。
`toString` / `equals` / `hashCode` **不发 RPC**（日志与集合会随手调它们）。

**跨服进程侧怎么用**：`CrossServerContracts.adapt(契约, 实现, codecs)` 把契约实现变成
`Map<String, CrossServerHandler>`，再交给 `CrossServerRouting.wrap(router, handlers)` —— 先路由、再执行。
**路由结果不传给实现**（`Route` 决定「由哪个分片实例处理」，不是「业务要做什么」；需要的输入本来就由调用方放在参数里）。
只有要把 group / period 回显出来的诊断操作才需要 route，那类继续用字节层的 `CrossServerHandler`。

**出站怎么用**：`CrossServerClient.peer()` 给出底层 `PeerCallClient`，于是
`PeerRemotes.remote(契约, client.peer(), codecs, context)`。上下文约定：
**连接级 / 调用方级不变的元信息放 context；按调用变化的字段放方法参数**（codec 编进负载）——
把「发起服」写入固定 context，会让同一个代理不能服务多个服。
注意它**绕过战区的版本校验**（版本要由契约自己带），所以战区语义的调用仍应走 `CrossServerClient.call`。

证据：`PeerContractsTest` 8 + `PeerContractEndToEndTest` 6（真 loopback，`platform-results/2026-11-09_peer-routing-refactor/` §6）。

**关闭顺序**：先关 gRPC（不再接新调用）再关模块（释放查询通道）。反过来的话，
正在处理的请求会在路由阶段撞上一个已关闭的客户端。

**未做**见 §11（跨服业务处理器与 `mainserver` 侧接入点）。
