# 任务书 §10：服务器间通信（gRPC 候选）

> 本文件是 `platform-refactor-plan.md` 的 §10 分卷。**章节编号与原文档保持一致**。
> 总览与索引见 `platform-refactor-plan.md`。

## 10. 服务器间通信：gRPC 作为首选候选，按调用语义迁移

### 10.1 选型结论与范围

**建议用 gRPC 承担内部 RPC，不再扩展现有 RMI 体系。**
理由不是「RMI 在游戏里一定慢」，而是当前迁移目标更需要显式协议、异步调用、
跨角色/语言消费、版本演进，以及统一的 deadline、错误状态、流控和观测入口。
性能是否满足仍需实测，不能声称换成 gRPC 就一定比 RMI 快。

当前旧实现至少混合了四件事：

- `RMIProvider` / `DefaultUserJobClientRMIRegisterFacade`：服务注册、按区服绑定。
- `RMIClientGroup`：根据心跳库寻址、代理缓存、查找间隔与失败替身。
- `RemoteZoneEventService`：本地/远程区服事件分发。
- `UserService.runJobGlobal` / `UserSerializableRunnable`：远程执行 Java 任务，现有注释已承认可能丢任务。

gRPC 只替换调用与传输框架，后三者中的业务路由、顺序和可靠交付必须另外定义。
不传 Runnable、Consumer、Java 序列化对象图，也不把它们写入 protobuf bytes 冒充协议迁移。

| 流量类型 | 第一版建议 | 边界 |
|---|---|---|
| 战区/区服目录、节点状态、配置查询 | 异步 unary RPC | 每次有有限 deadline；结果可按版本本地缓存，不在每条玩家请求上远程查战区 |
| GM 指令、区服/用户状态变更 | 有类型的命令 RPC，接收后进入状态所属 Actor/串行入口 | 区分请求已接受与业务已完成；不是回调线程直接改状态 |
| 战区新版本通知、长期状态订阅 | 先用版本查询/拉取保证正确性，必要时增加 server streaming | 流通知是加速器，不是权威记录；断线后可以按版本恢复或全量重取 |
| 奖励、结算等不可丢跨服命令（若纳入交付） | 持久化命令记录 + 幂等消费，gRPC 可作为投递通道 | RPC 本身没有离线积压、持久化或「恰好一次」副作用保证 |
| 高频帧同步等实时数据 | 单独明确流量和延迟预算后验证，可能使用长期双向流或专门消息通道 | 不预设每帧一次 unary RPC，也不因有 gRPC 就改掉现有 TCP/KCP 玩家链路 |

GM 在这里指服务端后台；浏览器仍通过 GM 自己的管理 API 访问，不直接获得内部节点调用权限。
新内部 `.proto` 与玩家协议分开管理，不要求客户端为了替换 RMI 同时升级。

### 10.2 模块与最小协议面

暂定新增 `game-platform\server-rpc`：

- 自有内部服务的 `.proto` 是协议源头，生成代码放 Maven 的 target 生成目录，
  不依赖 server 的 assembly 产物；不用 Java 类名、反射方法名构成线上协议。
- 承担通道复用、服务器生命周期、deadline/鉴权/链路拦截、错误映射和协议编解码。
- 可以依赖 misc 做公共领域映射；misc 不依赖 gRPC，engine/engine-api 不承担内部业务 RPC。
- 用户命令的业务处理器、状态所有者、数据库事务由对应服务器提供，不写进通信基础库。

```text
游戏服 / 跨服 / GM 的应用组合根
  ├──→ misc：领域目录、战区规则、已发布快照及查询契约
  ├──→ server-rpc：gRPC 端点、客户端、内部协议与公共映射
  └──→ 自己的 Actor / 持久化 / 具体业务处理器

入站 RPC → 身份/参数/版本校验 → 有界准入 → 路由到状态所有者 → 业务结果 → RPC 响应
```

首批服务面建议围绕 `GetDirectory`、`GetWarZoneSnapshot`、`PublishWarZoneVersion` 设计；
第二批再加实际需要的用户/区服命令及结果查询，不先造一个万能 `invoke(className, method, args)`。
字段演进使用 protobuf 明确的编号和兼容规则：删除字段保留编号/名称，
不重用业务错误码；不同版本对端的行为通过协议测试确认。

### 10.3 寻址、状态归属与 Actor

**通道按节点复用，命令按业务身份路由**：

- 节点有稳定服务身份、实例代次、角色、内部地址和就绪状态。当前心跳库的地址发现能力需要适配，
  不能因为 gRPC 有 Channel 就认为服务发现已经完成。
- 无状态查询可以负载均衡；有状态命令先解析 userId、zoneId 或「用途/战区/版本」的所有者，
  再发给目标节点，不能 round-robin 到任意游戏服。
- 所有者迁移后带上代次/路由版本；旧节点必须在状态修改边界拒绝过期代次，
  仅在请求里加一个 epoch 字段而不校验，不构成防止旧主继续写入的保证。
- 一期复用现有目录/配置来源做适配，静态节点表只用于显式的开发测试样例；
  不为了换 RPC 立即新增 ZooKeeper、etcd 或一套注册中心。

gRPC 支持异步 API，但不会自动保持用户串行语义：

- 入站回调不直接修改 User/Zone，投递到对应用户/区服/战区的唯一状态所有者。
  本地直调也走同一入口，不能「远程有序，本地旁路」。
- I/O 线程与 Actor 任务不阻塞等待 blocking stub、Future.get 或 join。
  出站完成后把继续处理投回原 Actor，并核对会话/所有者/状态版本是否仍有效。
- 跨 Actor 调用避免 A 等 B、B 又等 A 的同步等待环；协议需要时显式使用命令序号/前置状态版本。
- 单条 stream 内的传输有序不等于多个 RPC、多个 stream、重连后或 Actor 处理完成顺序有序。
  需要严格顺序的链路在业务协议与队列入口上定义。
- 自定义执行器/Actor 切换时显式传播 trace 与 gRPC Context/deadline；
  Java 的默认 deadline 传播不能替代脱离当前 Context 后的接线。
- 业务执行器使用应用管理的共享资源与有界准入，不为每个连接/方法创建线程池。
  `StreamObserver` 不保证线程安全，同一输出流的写入需串行，不让多个 Actor 并发写同一个 observer。

### 10.4 失败、重试与不可丢命令

每个方法必须登记：只读/写入、deadline、可否重试、幂等键、返回成功的时点、顺序与持久化要求。

| 情况 | 契约 |
|---|---|
| 查询超时/节点不可用 | 明确返回超时/不可用；在总体时间预算内有限重试和退避，不返回假的空结果 |
| 非幂等命令 | 不配置盲目自动重试或并行竞速请求；先建立可查询结果与幂等处理 |
| 客户端超时或取消 | 不代表服务端没执行，已经产生的修改不会由 gRPC 回滚；结果可能是未知，按 commandId 查询/核对 |
| 短命令完成响应 | 明确表示内存已应用还是事务已提交，不能把「Actor 已入队」当执行成功 |
| 长命令/不可丢命令接受响应 | 若承诺跨重启不丢，必须在持久化接受后才返回 ACCEPTED，并提供状态/结果查询 |
| 重复命令 | 幂等键绑定调用身份、业务范围和载荷摘要；同键不同载荷拒绝，相同载荷返回已有结果或处理中状态 |
| 路由/战区版本错误 | 返回明确的版本冲突或过期路由，重新解析后按幂等契约处置，不私自换组执行 |
| 过载 | 有界在途数量、队列、单消息大小与等待预算；明确拒绝和计数，不无限排队再批量超时 |

gRPC 默认没有 deadline，调用方必须设置；没有应用重试策略也可能存在框架的透明重试，
所以不能把「没写 retry 配置」当成业务只会执行一次的证明。重试限额、退避和是否启用按方法登记。

如需要可靠远程任务，先做最小持久化发件记录/收件幂等记录（outbox/inbox）：
发送意图与本地业务提交、接收去重与业务提交需要在可保证的事务边界内协调；
跨存储不能伪称一个事务。重试、过期、最终失败与人工处理都有可见状态。
不直接承诺端到端 exactly-once；目标是明确投递语义与可验证的幂等副作用。
是否引入独立消息队列由离线积压、多订阅和吞吐需求决定，不在此次选型中默认增加 Kafka/RabbitMQ。

### 10.5 通道、流控、生命周期与权限

- 按目标节点复用 Channel/stub，而非每玩家、每区服、每次 RPC 创建连接。
  gRPC 使用长期 HTTP/2 连接；unary 不等于每次重新建 TCP。
- 应用侧限制在途调用与业务队列。HTTP/2/stream 流控不能替代 Actor/数据库入口的容量控制；
  已调用 onNext 不代表对端已收到或业务已经处理。
- 大快照按版本分页/分块并校验完整摘要；慢消费者限制缓冲，通知丢失时重取权威版本。
  第一版不为少量版本通知搭建全互联双向流。
- 启动时先准备业务状态所有者与必要依赖，再对外标记 RPC 就绪；健康检查通过不等于拥有某个分片。
  关闭时先撤销就绪/拒收新任务，再完成或持久化已接受任务，最后关闭通道、Actor 与存储。
  次序按资源依赖明确登记，不能存储先关、RPC 还在接写请求。
- gRPC 端口与玩家端口分离；角色权限、调用方身份、消息大小限制、来源/目标节点和 trace 都在入口校验/记录。
  GM 发布/管理方法不能仅因处于内网就允许任意节点调用；日志不打印令牌或完整敏感载荷。
- 沿用项目约定：TLS/mTLS 默认关闭；启用后证书/身份校验必须生效，配置错误启动失败，不回退明文。
  明文模式只能在经评估的隔离网络中使用，并明确其安全边界；凭据与证书由部署方提供。

### 10.6 接入现有 Protobuf/Netty 的前置实验（RPC02）

当前父 pom 统一 `protobuf-java` / `protobuf-java-util` 为 **3.10.0**，
引擎使用 **Netty 4.1.139.Final**。这些是当前值，不是 gRPC 的推荐版本，也不是升级上限。
用户已确认可按兼容性评估分批升级第三方依赖，治理规则统一见 §11。

- 选择仍受维护的 gRPC 候选版本，固定 gRPC 模块版本及 protoc/Java 生成器/runtime 兼容组合，
  在父 pom 管版本，子模块声明实际依赖；不照抄官网滚动示例的版本。
- Protobuf 官方不支持「新生成代码 + 更旧 runtime」。不能让父层把 gRPC 的需要静默压回 3.10.0，
  也不能在 classpath 放两份 protobuf jar 赌加载顺序。
- 如需升级 Protobuf，作为独立改动验证现有 DynamicMessage、描述符加载、JSON、字节固定向量和旧 DTO，
  必要时重新生成自有协议代码。不能以 gRPC Echo 通过代替现有玩家协议兼容。
- 优先评估 `grpc-netty-shaded`，它能减少与引擎 Netty 的直接版本耦合；
  **它不替你隔离 Protobuf 等所有公共依赖**。不把引擎的非 shaded EventLoopGroup 强塞给 shaded transport，
  额外 I/O 线程与内存必须量清。
- 自有 `.proto` 通过 Maven 构建生成，不依赖开发机某个全局 protoc，也不用 shell 重写生成物。
- grpc-java 自身是 Apache-2.0；仍逐项核对实际构件、传递依赖、代码生成工具与发行许可证。

#### 10.6.1 实验结论（2026-11-02 已完成，证据 `platform-results/2026-11-02_RPC02/`）

**五组真实 loopback 调用（不是推断）**：

| gRPC | protobuf | netty | 结果 |
|---|---|---|---|
| 1.25.0 | 3.10.0 | **4.1.139** | ❌ `UnsupportedOperationException: AbstractHttp2Headers.iterator` |
| 1.25.0 | 3.10.0 | 4.1.42 | ✅ |
| 1.34.1 | 3.12.0 | **4.1.139** | ❌ 同上 |
| 1.34.1 | 3.10.0 | **4.1.139** | ❌ 同上 |
| **1.62.2** | **3.25.3** | **4.1.139** | ✅ |

**三条结论**（读法与易误读点见证据 README）：

1. **protobuf 不是障碍**：`3.10.0` 配 gRPC 1.25.0 在 netty 4.1.42 上跑通。原假设「protobuf 3.10.0 挡着 gRPC」不成立。
2. **真正的门槛是「gRPC 版本 vs netty 4.1.139」**：gRPC ≤ 1.34 的 HTTP/2 headers 实现不支持 `iterator()`，
   而 netty 4.1.139 的解码器会迭代 headers → 服务端解帧抛 UOE，客户端只看到 `StatusRuntimeException: UNKNOWN`
   （**这条错误信息完全指不出根因**，是本实验最花时间的部分）。
3. **可行路径**：`gRPC 1.62.2 + protobuf 3.25.3 + netty 4.1.139`（现有 netty 不用动）。
   代价是 DEP02 必须做一次 protobuf 升级（含 protoc 同版本换，见 `archive/module-docs/mainserver/proto-codegen.md`）。

**不要选 gRPC 1.25.0「零 protobuf 冲突」那条路**：它要求把 netty 降到 4.1.42，
而 4.1.139 是本仓排除过 `netty-all` 空壳风险后定下的版本。

**顺带两条事实**：`protoc-gen-grpc-java 1.25.0` 生成的 stub 在 1.62.2 运行期可用（升级运行期不必卡生成物）；
中文/UTF-8 在 gRPC 链路逐字一致。

**仍未覆盖**：跨机/跨进程（RPC03）、TLS/认证、升级后 `protobuf-support` 的兼容（DEP02）。

> **2026-12-01 更新（DEP02 第七/八组，本节结论已被取代）**：
> 2026-12-01 时为 **gRPC 1.84.1 + protobuf 4.36.2 + netty 4.2.20**；
> **2026-12-25 起为 gRPC 1.86.0 + protobuf 4.36.2 + netty 4.2.22.Final**（Boot 模块以 `grpc-java.version=1.86.0` 覆盖 Boot BOM 的 1.84.1，见 `archive/plans/done/dependency-consolidation-plan-2026-12-24.md` §7.1）。
> 路径：1.83 起 `grpc-netty` 要求 netty 4.2（1.84.1 → 4.2.16），于是 netty 先升到 4.2.20；
> 4.2 把真正的 codec 类挪到 `netty-codec-base`（`netty-codec` 只剩空壳、模块名
> `io.netty.codec.unused`，而 `netty-codec-base` 的模块名仍是 `io.netty.codec`，
> 所以 engine 的 `module-info` 不用改，只换 artifact）；protobuf 因 3.22–3.25 没有
> `Automatic-Module-Name` 而直接升到 4.36.2。证据：server-rpc 185/0/0/6（含 loopback）、
> engine 280/0/0/2、windowbench 355/0/0、mainserver 796/0/0/4、聚合 install SUCCESS；
> **WSL 上重跑 Linux 专属用例**（`UdpReusePortBindTest` / `UdpGroDatagramCountTest` /
> `TransportEventLoopGroupsTest` / `TcpFramingRoundTripTest`）14/0/0/1，日志 `epoll=true` ——
> netty 4.2 的原生 epoll 在真实 Linux 内核上可用。

### 10.7 分步替换与验收

| 任务 | 内容 | 验收/前置 |
|---|---|---|
| **RPC01** | 盘点旧注册/寻址/区服事件/用户任务，按查询、命令、可丢事件、不可丢任务分类 | 每项都有真实消费者、调用频率来源、失败语义和旧/新协议映射；与 M01/W01、T05-E 一起定边界 |
| **RPC02** | gRPC/protoc/runtime 兼容实验与最小通信模块 | 两个独立 JVM 往返；新 RPC 与既有玩家协议在同进程共存；超时、过载和关闭可验证；不在此批改用户注册主链 |
| **RPC03** | 首先落地区服/战区查询、未来版本预加载和发布 | M02/W02/W03 提供领域实现；游戏服、跨服、GM 取到同一版本/摘要；断线恢复、发布响应丢失后重试不产生重复版本 |
| **RPC04** | 用户/区服有类型命令替换 RMI 事件与 SerializableRunnable | 与 T05-E/T06 同批处理；Actor 唯一写入、重复投递、响应丢失、离线接收、节点迁移和过期路由有对应判据。**E 第 3 片已收尾 2026-11-09**：B 类（userjob 客户端能力）三处代码标「等 RPC04」，`archive/module-docs/mainserver/external-dependencies.md` **§2.4.3** 登记六步退出顺序（先定义契约 → 换 `runIfOnline*` 实现 → 改 `closeJobSession` 判定 → 删 fakeUser 三件套 → 删 job 路由 → 去依赖）；**顺带修掉一条真实缺陷**（自有引擎上 `runIfOnline` → `sendJob2UserLocally` NPE，触发条件是开服天数变化 + 有在线玩家）：选**走引擎 lane**（`UserLaneDispatch` + `UserHandler.instance.laneExecutorOrNull()` 二选一，外部引擎行为零变化），投递被拒记 WARN + 返回 `EXCEPTION`；`UserLaneDispatchTest` 2 条 + 一次 1:1 敏感性。**边界**：lane 是进程内的，跨进程投递仍要 RPC04。**2026-11-23 现状核对（设计草案 `archive/plans/done/rpc04-task-contract-design-2026-11-23.md`）**：`UserSerializableRunnable` / `MyRequestExecutor` / `DefaultLocalJobConsumeService` / `closeJobSession` 在 `game-platform/**` 的 `.java` 里**代码引用为 0**（只剩历史注释），即**当前没有任何远程用户任务** —— 六步表里的第 3–6 步已随 userjob 路径删除而失效。**但用户 2026-11-23 确认「一定会有跨进程任务」**（且**两类都要**：跨服按战区 + 按用户投递；
**路由规则必须可通过策略实现**；**持久化待定**），所以 RPC04 要真做：**契约随第一个真实调用方落地**
（不先造通用队列），按 `server-rpc` 的 `peer` 契约加**有类型操作**，第一版语义 = **at-most-once +
`requestId` 幂等重试** + `USER_OFFLINE` / `NO_ROUTE` 显式拒绝 + 超时≠未执行；路由用策略：
跨服 `CrossServerRouter`（默认 `WarZoneCrossServerRouter`），按用户新增同形状策略（userId → zone →
战区 → 服，不引入第二套用户位置状态）。**待定**：第一条业务操作（开服天数通知 / GM 踢人 / 发奖 …）。
另有三步**进程内整理**（收敛 `runIfOnline*`、去掉 `LocalUserJob`、更新六步表）可先做，见草案 §4。**2026-12-13**：前两步已完成（`runIfOnline*` 收敛为 2 个 public 方法、`LocalUserJob` 一组三个类删除，mainserver 全量 1116 条 0 失败，见草案 §9.3 的 P1）；六步表（`archive/module-docs/mainserver/external-dependencies.md` §2.4.3）待更新。**2026-11-24 落地**：按用户投递的**出站**（`UserCallConfig` / `UserCallRuntime` / `UserCallDispatcher.grpcCaller`）、入站口令、GM `kick_out_user` 显式 id 接线已完成；去重表改为**记结论**（已完成的重试重放 `OK`/`USER_OFFLINE`，`DUPLICATE` 只剩「执行中」，不再被当成成功）。**路由已按既有 Redis 位置推导**（`zonePeers` + `sloc_`，查不到才退回 `peers`；知道区没配对端回 `NO_ROUTE`），两进程实测通过。**2026-12-02 更新（Stage 5 A3）**：改为按玩家 id 的十进制区号前缀自动推导（`userId → 区号 → 单元 → ZoneResource.NodeId → nodeconfig.PeerHostPort`），`zonePeers` 与 `sloc_` 读取已删除；本地节点短路、`NodeId=0` / 节点目录缺行报 `NO_ROUTE`。剩真实客户端接入与 §12.2 的持久化投递，见 `archive/plans/done/rpc04-task-contract-design-2026-11-23.md` §8。 |
| **RPC05** | 退出 RMI 接线、代理、注册、DTO 与相关传递依赖 | 对端迁移完成后才删除；运行来源不再落到旧 RMI；双进程/多节点故障回归通过，吞吐与延迟按 T08 留底 |

迁移期间一条状态修改命令只选一条传输路径，不双写 RMI+gRPC。
RPC 超时后不能自动改走 RMI 重发：旧调用可能已执行，会重复副作用。
可保留显式的兼容部署阶段，但回退必须说明命令格式、去重记录和数据兼容范围。
只读链路可以作有明确范围的对照验证，不能据此批准写命令双发。

#### 10.7.1 RPC03 协议面（2026-11-02 起，2026-11-03 结构定稿）

交付 `game-platform/rpc-core` + `game-platform/server-rpc` 两个模块。用例 `server-rpc` **25 条**（`rpc-core` 无用例）。
证据 `platform-results/2026-11-02_RPC03/` 与 `platform-results/2026-11-03_RPC03-merge/`。

**两条前提（用户 2026-11-03 确认，改这块前必读）**：

1. **RPC 只对内** —— 除 `mainserver`、将来的 SDK / 登录模块这类对外入口外，其余模块之间是内部互调。
   所以这里不为外部客户端保留跨语言 / 跨版本的长期兼容承诺（两侧总是同一发布版本一起上线），
   明文传输是默认。对外的那几条链路另行设计。
2. **模块不是拆分越多越好** —— 按职责不同就拆 artifact，会得到一堆只有两个类的模块。

**结构**：

| 模块 | 内容 |
|---|---|
| `rpc-core` | 传输底座：描述符加载（`.ds` → `FileDescriptor`）、`MethodDescriptor` 构造、起服务（含拦截器）、连通道与 deadline。**零业务消息** |
| `server-rpc` | 服务器间互调协议面：包 `com.zyd.game.rpc.warzone`，**战区的查询与发布在同一模块**；proto 是 `warzone.proto`（一份），两个 service（`WarZoneQueryService` / `WarZonePublishService`） |

**为什么查询与发布合在一起（以及代价）**：曾拆成 `rpc-query` / `rpc-publish` 两个 artifact，
用 classpath 保证「引了读面的进程调不到写」。既然本层只对内，而战区本来就是同一份协议 / 同一批类型 /
同一份描述符，拆分只换来一个只有两个类的 artifact + 一套重复的 pom/README/测试样例，于是合并。

**代价必须写在明处**：「唯一写入资格」（§8.4）不再由编译期保证。现在靠运行期三条：

1. **服务端只 bind 它该提供的服务** —— 没挂写服务的进程收到写调用会得到 `UNIMPLEMENTED`，
   而不是「被业务规则拒绝」；`PublishExposureTest` 钉住这条（含「被拒的调用不留任何写入」）。
2. **存储侧乐观锁 + 幂等**（`expectedRevision` + 摘要）。
3. 需要更强保证时用 `RpcServer.startWithInterceptors(...)` 加 operator 鉴权。

**两个 service 而不是一个**：这样「这个进程不提供发布」在运行期是明确的 —— 对端拿到 `UNIMPLEMENTED`，
而不是被业务规则拒绝；合并成一个 service 之后，没挂写服务的进程连读也提供不了。

**不生成 Java 类、不给构建加 protoc 前置**：`warzone.proto` 是唯一权威定义，Java 侧读 protoc 产出的
`warzone.ds`（FileDescriptorSet）构造 `FileDescriptor`，用 `DynamicMessage` 读写 —— 与 `protobuf-support`
的描述符池同一套路，`mvn -o`（离线）仍可构建。生成命令写在 `server-rpc/README.md`（**不写进 pom 注释**：
XML 注释里不能出现连续两个减号，而 protoc 的选项全是那种形状）。

**协议冻结守卫**：`WarZoneProtoTest` 把字段号、枚举名、两个服务名与三个方法名写死成断言。
改 `.proto` 忘了重生成 `.ds` 时症状是「字段永远是默认值」（运行期表现为跨周期查不到或摘要对不上），
这条用例让漂移在构建期就红。

**语义映射（不把领域结论做成 gRPC 错误）**：`NOT_PUBLISHED` / `VERSION_NOT_FOUND` / `EXCLUDED` /
乐观锁冲突都是**状态或正常返回**，是调用方要判断的结论；做成异常后调用方会写成
`catch (Exception e) { 当作没发布 }`，把网络故障也当成「没发布」。只有传输故障
（UNAVAILABLE / DEADLINE_EXCEEDED）与参数非法（`INVALID_ARGUMENT`）才抛。

**响应丢失后的重试（§10.7 的验收项）**：`PublishRetrySemanticsTest` 用 `ServerInterceptor` 真的把响应吞掉
（服务端已提交、客户端只看到 `UNAVAILABLE`），断言重试**不产生第二个版本**、拿回第一次分配的版本号。
这条逼出了契约修正：`WarZoneRepository#append` 必须**先判幂等、再判乐观锁** —— 否则重试手里还是旧修订号，
会一直冲突（详见 `misc` 的 javadoc 与交接文件坑 111）。

**敏感性验证（1:1）**：
① 字段号 9 → 10 并重生成 `.ds` → 冻结用例红；② 编解码不写生效区间 → 端到端红；
③ `NOT_PUBLISHED` 改成抛给 gRPC → 对应用例红；④ 把 `append` 的顺序改回「先乐观锁」→ 重试用例红；
⑤ 给「只挂查询服务」的服务端也挂上写服务 → `PublishExposureTest` 红。

**未做**（RPC03 剩余）：

- ~~**预加载 / 刷新通道**~~ **已完成 2026-11-03**：走**拉取**而不是服务端推送
  （`misc/warzone/sync`：`WarZoneNodeCache` / `WarZoneSync` / `Readiness` / `SyncReport`；
  协议面加 `GetWarZoneSnapshotRequest.latest`，`WarZoneQueryClient.asSource()` 把它接成本地刷新器的来源）。
  理由：发布角色与查询角色可能是两个进程，推送只覆盖「查询服务就是发布进程」这一种部署，
  其余部署照样要回落 —— 两套语义正是「节点错过通知」的来源。判据：`misc` 120 用例 / `server-rpc` 30 用例
  （`WarZoneRefreshEndToEndTest` 5 条走真实 loopback）；四次敏感性验证 1:1，见
  `platform-results/2026-11-03_RPC03-refresh/`。**顺带修掉一个真实缺陷**：`.ds` 没随 `.proto` 重生成时，
  新增字段在运行期是「描述符里没有字段」，而编译与大部分用例都不会红。
- **发布记录持久化：已完成 2026-11-04**。契约加了必填的 `operator`（`WarZoneRepository#append` /
  `WarZonePublicationService#publish`），`JdbcWarZoneStore` 原样写入 `Operator`；
  `DiffSummary` 由存储实现用 `misc.WarZoneDiff` 在写入时算（契约不传，避免两处口径漂移）；
  自动周期发布用 `PeriodicPublisher.SYSTEM_OPERATOR`。真实库用例
  `operatorAndDiffShouldBeRecorded` + 一次 1:1 敏感性。见 `platform-results/2026-11-03_RPC03-store/`。
- **业务口径修正（2026-11-04，用户确认）**：① **不是每一期都要发版本**（循环时间类 / 下一期不开都是合法）→
  `WarZoneRuleSource` 改三态 `RuleLookup`（`Found`/`NotScheduled`/`Missing`），`TickReport.Action`
  加 `NOT_SCHEDULED` 并**排除出** `alerts()`；② **允许生效期内强改但必须显式** → `PublishMode{NORMAL,FORCE}`，
  判据「同 `periodKey` 或新起点落在上一版**显式**区间内」，`NORMAL` 拒绝、`FORCE` 留痕
  （`warzone_publication.Forced`），自动路径永远 `NORMAL`；③ 协议面 `PublishWarZoneRequest.force = 8`。
  用例：misc **123** / server-rpc **33** / jdbc-support **5** / 真实库 **10**。
  **调度器落地形态已定并实现（2026-11-04）**：**常驻 + 进程内定时器 + 60 秒间隔 + 告警打 WARN + 不自动补救**。
  `server-rpc` 新增 `com.zyd.game.rpc.warzone.publish.PeriodicPublishDriver`
  （`scheduleWithFixedDelay`、立即首轮、`start()` 幂等、`tickNow()` 手动触发、成功/失败计数），
  **自己吞异常**（否则 `ScheduledExecutorService` 会静默取消后续执行 —— 敏感性 1:1 已验证）。
  日志走 `base-util` 新增的**结构化日志形状**（`Logs` / `LogSink` / `LogLevel`，零第三方依赖，
  只定义事件名与字段、不输出），`LogSinkTickSink` 固定三个事件：
  `warzone.tick`(INFO) / `warzone.tick.alerts`(WARN) / `warzone.tick.failed`(ERROR)，供监控大板聚合。
  证据 `platform-results/2026-11-04_publish-scheduler/`。
- **发布角色组合根已完成（2026-11-04）**：`com.zyd.game.rpc.warzone.publish.WarZonePublishRole` 把
  存储 + 发布服务 + 调度 + 协议面 + 日志出口装起来，是唯一同时认识这几层的类（判定在 `misc`、SQL 在 `store`、
  节拍在 `PeriodicPublishDriver`）。四条注入都换成外部依赖（`DataSource` / `WarZoneRuleSource` /
  `Supplier<ZoneDirectorySnapshot>` / `LogSink`），因此用例能用替身跑通整条链。启动顺序 **先 gRPC 再调度**
  （反过来首轮发布成功后客户端来查会撞上「还没监听」），关闭**逆序**且**不关** `DataSource`（调用方建的由调用方关）。
  **真实 `LogSink` 实现已补**：`Slf4jLogSink`（一行 `event=... k=v ...`，logger 名固定
  `com.zyd.game.structured`；先判级别再格式化，用例用「值的 `toString` 不该被调用」钉住）。
  真实库用例 `WarZonePublishRoleTest` 2 条（装配 → 首轮发布 → 查询 → 关闭；`grpcPort=0` 只跑调度），
  **一次 1:1 敏感性**（去掉 `driver.start()` → 两条都超时红），`Slf4jLogSinkTest` 3 条 + 一次 1:1。
  `server-rpc` **61 用例**（2 跳过 = 真实库两组）。**剩**：Redis 存储。
- ~~**游戏服 / 跨服 / GM 三个角色的组合根**~~ **已完成 2026-11-04**：`com.zyd.game.rpc.warzone.consumer`
  里三个类，回答的是同一协议的三种用法 —— `WarZoneGameServerRole`（周期拉 `latest` 进
  `WarZoneNodeCache`，业务只读本地）、`WarZoneCrossServerRole`（启动固定版本，之后拒绝别的版本）、
  `WarZoneGmRole`（状态码折 `Optional`，发布带读出来的 `expectedRevision`）。
  **新增两条协议方法**（GM 需要，此前只有存储层有、没有协议面）：`ListWarZoneSnapshots`（区间历史）
  与 `GetWarZoneRevision`（乐观锁令牌）；`.ds` 重生成 **2819 字节**（字节可复现）。
  **一条运行期缺陷被用例逼出来并修掉**：只拉 `latest` 会让**在提前量窗口内重启**的游戏服答不出「现在」
  （本地只有未来版本），所以 `refresh()` 拉完 `latest` 后若此刻仍无覆盖版本会补拉「此刻生效的那一份」
  （事件 `warzone.game.backfill`）；稳态下不产生额外 RPC。**1:1 敏感性**：去掉这一步 →
  `gameServerRoleShouldPreloadTheNextPeriodBeforeItTakesEffect` 报 `WarZoneNotPublishedException`，
  其余 10 条全绿。`WarZoneProtoTest` 的冻结断言在改协议时先红过一次（1:1 证明它有效）。
  用例 11 条（真实 loopback），见 `platform-results/2026-11-04_consumer-roles/`。
- ~~**规则与区服目录的真实数据源**~~ **已完成 2026-11-04**：`WarZonePublishRole` 的四个注入此前有两个
  **只有测试替身**（`WarZoneRuleSource` / `Supplier<ZoneDirectorySnapshot>`），所以「装配起来」与
  「能真跑」之间差这一层。现在：
  `store/JdbcWarZoneRuleSource`（读新表 `warzone_rule` + `warzone_rule_group`，三态
  `EXPLICIT` / `OPEN_TIME_GROUPED` / `NOT_SCHEDULED` → `RuleLookup` 三态；配置错抛异常而不是折成 `Missing`）、
  `store/JdbcZoneDirectorySource`（资源库 `ZoneConfig` + `ZoneResource` → `ZoneDirectorySnapshot`）。
  **两个设计点写进了代码注释**：① 目录版本取**内容哈希**（取时间戳会让每轮 tick 都成新摘要、
  同一期发很多版本；取自增会被重启归零），代价是它只能判等不能判新旧；② 状态只映射三态，
  **不猜 `MAINTENANCE`**（资源库没有那一列，猜错的后果是维护中的服被排进战区）。
  表结构在 `game-platform/db/schema/10-platform_warzone.schema.sql`；测试库在 `game-platform/db/test-fixtures/95-platform_test_zone.fixture.sql`
  （只含被读取的列，**不是镜像** —— 真实 `ZoneConfig` 有动态列 `HostPort4<用途>`，镜像不忠实）。
  真实库 13 条（规则 8 / 目录 5）+ **三次 1:1 敏感性**；`server-rpc` **63 用例（4 跳过 = 4 组真实库类）**，
  带库跑 **23 条全绿**。见 `platform-results/2026-11-04_warzone-sources/`。
  **剩**：四个角色的进程入口（组合根只保证装配 + 启停顺序）、Redis 存储。
- ~~**发布角色的进程入口**~~ **已完成 2026-11-05**：`publish/WarZonePublishProcess`（一个 `main`）+
  `publish/PublishProcessConfig`（键表 / 默认值 / 一次报全的校验）+ `jdbc-support` 的
  `DriverManagerDataSource`（最简、不池化，进程用）。启动顺序沿用组合根（先 gRPC 再调度），
  关闭逆序（先停调度再关 gRPC），信号路径与 `--seconds` 到点共用同一个关闭出口。
  启动期三个硬检查：无 slf4j 绑定 / 驱动缺失 / 连不上库 → 拒绝启动（退出码 1）。
  用例 **7 条**（4 条用法错误 + 1 条「无绑定拒绝启动」+ 1 条真库端到端「起 → 发布 → gRPC 可查 → 到点自关」，
  另有 1 条真实库依赖缺省跳过）；`server-rpc` **80 用例（5 跳过）**，带库跑 **32 条全绿**；
  **四次 1:1 敏感性**（绑定守卫 / `zone` 必填 / 未知键拒绝 / 显式账号真的覆盖）。
  见 `platform-results/2026-11-05_warzone-publish-process/`。**剩**：三个消费者角色的进程入口（游戏服挂引擎扩展、
  GM 挂管理通道命令）、Redis 存储。
- ~~**游戏服角色的进程入口**~~ **已完成 2026-11-05**：`mainserver` 新增
  `com.zyd.game.gameserver.warzone`（`WarZoneGameConfig` 键表 + `WarZoneGameModule` 组合根 +
  `EngineLogSink` 走引擎自己的日志出口），由 `EngineUserExtension` 的 `init()` / `destroy()` 转调
  （启动在 user 模块初始化之后、关闭在它之前）。**默认关闭**（`-Dcom.zyd.game.warzone.gameConfigPath`
  未设只打一行 INFO）；配置非法记 ERROR 但**不影响登录**（引擎对扩展 init 异常是「记错并继续」，
  抛出去既不能让进程起不来、又会让人以为问题在 user 模块）。**拉不到发布服务不算启动失败** ——
  角色继续重试，业务起活动前必须问 `readiness(now)`。`mainserver` 加 `server-rpc` 依赖（只消费查询面）。
  用例 **12 条**（配置 7 + 模块 5，真 gRPC loopback）；`mainserver` **120 用例（2 跳过）**；
  **三次 1:1 敏感性**（关闭顺序 / 启动不因发布不可达而失败 / 未知键拒绝）。
  见 `platform-results/2026-11-05_warzone-game-entry/`。**剩**：跨服 / GM 两个入口、Redis 存储。
- ~~**GM 的读路径**~~ **已完成 2026-11-05**：管理通道新增 `warzone_status`（两个引擎共用同一份实现，
  与 `print_info` 同一套路）：远端修订号 / 最新版本 / 此刻生效版本 / 本地就绪与刷新计数。
  **未启用回 `warzone.enabled:false`**（不折成「未发布」）；远端查询失败回 `EXCEPTION` 并带原因。
  状态源抽成只读接口 `WarZoneStatus`（模块实现；用例可给替身，不必起 gRPC）；
  进程级登记 `WarZoneRuntime`（只允许一个，注销按身份比对）。
  用例 **8 条**（命令 5 + 登记 3）；`mainserver` **128 用例（2 跳过）**；
  **三次 1:1 敏感性**（漏注册 / 二次登记不抛 / 故障折成成功）。见 `platform-results/2026-11-05_warzone-gm-entry/`。
  **剩**：人工发布（写路径，需要操作者身份，发布进程目前没有管理通道）、跨服入口、Redis 存储。
- ~~**GM 的写路径（人工发布）**~~ **已完成 2026-11-05**：给 `WarZonePublishProcess` 加
  `--manual-publish` 一次性模式（不启动调度、不监听端口）：`--operator`（必填，进发布记录）、
  `--from-ms` / `--to-ms`（缺省 = 当前周期）、`--expected-revision`（缺省 = 读当前）、`--force`（留痕）。
  与自动路径共用 `StoreBackedPublicationService`（乐观锁 / 幂等 / 强改判定完全一致）；
  退出码 `0` = 写入或幂等、`3` = 冲突、`1` = 被拒/失败。**不给发布进程加网络管理口**：
  一次性命令行由 OS 级访问权授权，操作者必须显式给 `--operator`；将来做管理通道时调的还是这几个方法。
  **已知限制**：目录快照是启动时读的，当前周期在「进程刚起、周期已开始」时不能回算
  （`BASIS_TIME_INVALID`，消息提示用 `--from-ms=<下一期起点>` 发下一期）——
  「要不要允许人工补发当前期」是待拍板的设计问题（会改 `WarZonePartitionCalculator` 的基准规则）。
  用例 **5 条**（4 条用法 + 1 条真库：写入带 operator → 幂等 → 同期重发冲突 → `--force` 放行）；
  `server-rpc` **84 用例（6 跳过）**，带库跑 **36 条全绿**；**一次 1:1 敏感性**（忽略 `--force`）。
  见 `platform-results/2026-11-05_warzone-manual-publish/`。**剩**：跨服入口、Redis 存储。
- ~~**跨服的装配与生命周期**~~ **已完成 2026-11-05**：`consumer/WarZoneCrossServerModule`
  （`Config` + `pin(config, sink)` + `close`）：补上角色有意不做的那一半 —— 谁创建客户端、
  钉版本失败时谁关、关闭时先关谁。**两种失败分开**（版本不存在 → `IllegalStateException`；连不上 → 传输异常原样抛）；
  **`close()` 只关通道，固定的快照仍可用**（在途结算还要用）。放在 `server-rpc` 而不是某个进程模块：
  跨服进程还不存在，进程形态定了之后只需解析配置再调 `pin`。用例 **5 条**（真 loopback）；
  `server-rpc` **89 用例（6 跳过）**；**两次 1:1 敏感性**（传输失败折成配置错 / `pinnedVersion=0` 被放行）。
  见 `platform-results/2026-11-05_warzone-crossserver-module/`。**剩**：跨服进程本身（进程形态待定）、Redis 存储。
- ~~**跨服进程**~~ **已完成 2026-11-05（用户拍板形态）**：形态「类似 mainserver 但不对接游戏用户」——
  处理来自 mainserver 的跨服/跨进程请求，按**固定的战区版本**路由，交给处理器执行，再把结果带回。
  新增 `com.zyd.game.rpc.crossserver`：`crossserver.proto` + `crossserver.ds`（**732 字节，字节可复现**）、
  `CrossServerService` / `CrossServerClient` / `CrossServerHandler` / `CrossServerProcess` + 配置。
  **六种结论分开**（OK / VERSION_MISMATCH / NO_ROUTE / UNSUPPORTED / INVALID_ARGUMENT / FAILED），
  传输故障照常抛（「没拿到结论」与「拿到结论」处置不同）。关闭顺序：先关 gRPC 再关模块。
  用例 **17 条**（协议冻结 3 / 端到端 8 / 进程 6）；`server-rpc` **106 用例（6 跳过）**；
  **两次 1:1 敏感性**（版本不符不拒 / 被排除当成功）。见 `platform-results/2026-11-05_crossserver-process/`。
  **剩**：跨服业务处理器（平台里还没有跨服业务）、`mainserver` 侧「哪类请求算跨服」的接入点。
- ~~**通用互调层 + 可插拔路由 + 引擎级组合根**~~ **已完成 2026-11-09（用户三条口径）**：
  ① 「跨服调用是一种**模式**，不是一份写死的协议」→ 新增 `com.zyd.game.rpc.peer`（`peer.proto` +
  `peer.ds`，**752 字节**，SHA256 `A3C8F233…3C7194`，字节可复现）：信封 = 操作名 + 上下文 + 字节负载，
  **不含任何业务字段**；五种结论 `OK` / `REJECTED` / `UNSUPPORTED` / `INVALID_ARGUMENT` / `FAILED`，
  传输故障照常抛。② 「方向不固定」（mainserver → 跨服 / 跨服 → mainserver / GM → mainserver）
  → 路由抽成 `CrossServerRouter` 接口（战区实现 `WarZoneCrossServerRouter`；跨服语义结论
  `VERSION_MISMATCH` / `NO_ROUTE` 是 `REJECTED` 的原因码，由 `CrossServerClient` 映射成带类型的 `Status`）。
  ③ 「引擎级组合根不该放在 `user` 包下」→ 扩展迁到 `com.zyd.game.gameserver.runtime.EngineRuntimeExtension`，
  `user` 侧只留 `UserRuntime`（装端口 / init / destroy / 会话关闭）与 `UserCommandListeners`（四条命令）；
  `mainserver` 新增 `gameserver.crossserver.CrossServerGateway`（+ `CrossServerGatewayConfig`，默认关闭）
  与 `CrossServerRuntime`（进程级登记处：业务与排障命令拿不到扩展实例，而 `ServerContext` 没有
  「按类型取扩展」；按用途分槽、同一用途只允许一个、注销按身份比对），以及**入站方向**
  `gameserver.peer`（`PeerService` + `PeerServiceConfig` + `PeerOperations`：把业务登记的操作挂到端口上，
  让跨服 / GM 能调进来；`listenPort` 必填、默认关闭；服务启动后登记会抛，避免「登记成功但永不分发」）。
  ④ **契约层**（用户口径「通过接口定义协议，需要远程调用的接口独立实现」）：
  `com.zyd.game.rpc.peer.contract` —— `@PeerContract`（操作名 = 前缀 + 方法名）、`PeerMethodCodec`（一个方法
  四个方向）、`PeerBindings.bind`（服务端）、`PeerRemotes.remote`（调用方的独立远端实现，动态代理；
  需要重试/缓存时改手写 stub + `PeerCalls.call`）、`PeerContracts`（重载 / 静态 / default / 缺注解一律拒绝）；
  `mainserver` 的 `PeerOperations.registerContract` 先整体校验再登记；跨服侧
  `CrossServerContracts.adapt(契约, 实现, codecs)` 接进 `CrossServerRouting.wrap`（先路由再执行，
  **路由结果不传给实现** —— `Route` 决定由哪个分片处理，不是业务输入；需要 route 的诊断操作继续用字节层）。
  ⑤ **跨服进程的处理器登记点**（2026-11-10）：`CrossServerOperations`（`register` / `registerContract` /
  `snapshot` / `seal`）。业务模块自己写 `main`：先登记、再转调 public 的 `CrossServerProcess.main(args)`；
  约束与 `mainserver` 的 `PeerOperations` 同构（同名拒绝 / 端口起来后 `seal()` / 关闭后 `unseal()` /
  按契约先整体校验再登记）；`READY` 行末尾加 `operations=…`（排障先看它）。
  用例：`server-rpc` **142 用例（6 跳过）**（新增 `PeerProtoTest` 5 / `CrossServerRoutingTest` 5 /
  `PeerContractsTest` 8 / `PeerContractEndToEndTest` 6 / `CrossServerContractsTest` 5 /
  `CrossServerOperationsTest` 9 + 进程级端到端 1），
  `mainserver` **170 用例（2 跳过）**（新增 `CrossServerGatewayConfigTest` 8 / `CrossServerGatewayTest` 6 /
  `CrossServerRuntimeTest` 5 / `PeerServiceConfigTest` 7 / `PeerServiceTest` 6 / `PeerOperationsTest` 8 /
  `UserLaneDispatchTest` 2）；
  `mvn -o -pl server-rpc,mainserver install` BUILD SUCCESS（含 doclint）。
  **八次 1:1 敏感性**（绕开 `router.route` → 路由 3 条红；把传输异常折成 `FAILED` 回复 → 网关 1 条红；
  去掉登记处的「同用途唯一」与「按身份注销」→ 恰好 2 条红；去掉入站操作表的 seal 与关闭时解封 → 恰好 3 条红；
  把 `REJECTED` 折成 `PeerRemoteException` → 契约拒绝那 1 条红；`registerContract` 改成逐个登记 → 原子性那 1 条红；
  跨服适配层去掉参数解码与 codec 校验 → 恰好 2 条红；跨服进程不读登记表 + 去掉 seal → 恰好 2 条红）。
  **收尾时修掉一条真实缺陷**：路由层的 `INVALID_ARGUMENT` 原因码原先没被 `CrossServerClient` 映射，
  会落进 `FAILED`（「改配置」变成「查日志」）—— 由 `shouldRejectAPurposeTheProcessDoesNotServe` 逼出。
  **剩**：跨服业务处理器、`mainserver` 侧「哪类请求算跨服、失败怎么处置」的业务口径
  （调用通路已打通：业务按用途从 `CrossServerRuntime.current(purpose)` 取网关；跨服侧的操作登记点
  已就绪 —— `CrossServerOperations`）。
- ~~**真实存储适配器**~~ **已完成 2026-11-03（MySQL / JDBC）**：新增 `game-platform/jdbc-support`
  （自有 JDBC 薄封装，零第三方依赖），`JdbcWarZoneStore`（同时实现 `WarZoneRepository` 与 `WarZoneQuery`）
  放在 **`game-platform/server-rpc` 的 `com.zyd.game.rpc.warzone.store` 包**（不再单独建模块 —— 一个类占一个模块
  是过度拆分）。真实库 10 条契约用例（含 4 线程并发分配版本、FORCE 留痕）通过；
  三次敏感性验证 1:1，其中一次暴露并修掉 `INSERT IGNORE` 锁升级导致的 **MySQL 1213 死锁**。
  **Redis 适配器未做**（当前只有 MySQL 需要）。见 `platform-results/2026-11-03_RPC03-store/`。
  注意：不引 `dbconnector`（无许可证声明、T06 在退出）、不引 MyBatis（本机 artifact 无 licenses）、
  不引 Spring JDBC（带进整个 Spring 家族）—— 驱动由部署方提供。
- ~~**双 JVM 的断线 / 重启回归**~~ **已完成 2026-11-03**：`WarZoneDualJvmProbe` + `WarZoneDualJvmTest`（3 条），
  `ProcessBuilder` 起独立 JVM、真实端口；覆盖「两个进程各自解析 `.ds`」「服务端被杀 → `FAILED` 而非没发布」
  「同端口重启 → 同一份权威摘要」。两次注入 1:1（折成没发布 → 只有断线那条红；丢 `digest` → 三条全红）。
  注意子进程 classpath 必须取 `surefire.test.class.path`（`java.class.path` 是 surefire 的 booter jar）。
- ~~三个角色的组合根都还没接~~ **已接（2026-11-04）**：见上一条与 `server-rpc/README.md` §8。
首批故障用例覆盖：服务端已提交但响应丢失、重复 commandId、Actor 排队超时、客户端取消、
节点重启/迁移、错误战区版本、慢流消费者、发送方重启、发布状态恢复与受控关闭。
容量报告至少分清 RPC 网络耗时、准入/Actor 排队、业务执行和下游存储时间；
没有测量数据前不承诺「gRPC 必定更快」或给出固定线程/连接池大小。

### 10.8 官方依据（2026-10-30 查阅）

以下依据用于接口语义与选型，不代表本工程已完成兼容实验：

- [gRPC 核心概念](https://grpc.io/docs/what-is-grpc/core-concepts/)：
  unary/streaming、单条流的顺序、两端可能对成功有不同判断、取消不会回滚已发生修改。
- [Deadlines](https://grpc.io/docs/guides/deadlines/)：
  默认不设置 deadline，应用负责停止派生工作；Java 支持在有效 Context 中传播 deadline。
- [Retry](https://grpc.io/docs/guides/retry/)：
  方法级重试策略与透明重试，不能据此推导业务恰好执行一次。
- [Flow Control](https://grpc.io/docs/guides/flow-control/) 与
  [Java StreamObserver](https://grpc.github.io/grpc-java/javadoc/io/grpc/stub/StreamObserver.html)：
  框架缓冲/流控、写入完成不等于业务完成、observer 不保证线程安全。
- [Performance Best Practices](https://grpc.io/docs/guides/performance/)：
  复用通道/stub；流式调用需有实际收益；连接并发 stream 上限可能造成客户端排队。
- [grpc-java README](https://github.com/grpc/grpc-java/blob/master/README.md) 与
  [LICENSE](https://github.com/grpc/grpc-java/blob/master/LICENSE)：
  Java 传输与生成器接入、优先评估 shaded Netty、Apache-2.0。
- [Protobuf 跨版本运行库保证](https://protobuf.dev/support/cross-version-runtime-guarantee/)：
  新生成代码不能搭配更旧运行库，不支持用同进程多份主版本 runtime 解决兼容问题。

#### M01 + W01 + RPC01 完成记录（2026-10-30）

交付：`archive/plans/done/zone-model-and-rpc-design-2026-10-30.md`。**只做设计，未建模块、未改代码、未引依赖。**

四条要点：

1. **四个概念落成可断言类型**：`ZoneDefinition`（逻辑服，身份稳定）/ `ZoneResourceDefinition`（合服单元，
   成员不可拆散）/ `WarZoneRef`（purpose + periodKey + groupIndex）/ `NodeRef`（承载节点，**不进战区规则**）。
   `Host:Port` 判本机与心跳库地址发现都退到「组合根/适配器」，`zoneResourceId` 保留字段与语义。
2. **规则做小、契约完整**：两种策略（显式名单 / 开服时间排序+组大小）+ 统一流水线 +
   **8 个校验码**（`UNKNOWN_ZONE`/`DUPLICATE_ASSIGNMENT`/`MISSING_ZONE`/`MERGE_UNIT_SPLIT`/
   `ISOLATION_VIOLATION`/`GROUP_SIZE_MISMATCH`/`EMPTY_GROUP`/`BASIS_TIME_INVALID`）。
   开服天数按 `basisMs`（建议 `effectiveAt`）判断，不按任务运行时刻。
3. **RPC01 的实测结论改变了范围判断**：本仓库运行时**真正 bind 的 RMI 服务只有一个** ——
   userjob 客户端的踢人回调（`UserJobSessionRMIServiceImpl._init()` →
   `DefaultUserJobClientRMIRegisterFacade.register()` → `RMIProvider.register()` → `KuRMIFacade.bind`，
   证据 `platform-results/2026-10-29_startup-failure/03-mode-rmi.log` 的异常栈）。
   而 `RemoteZoneEventService.init()`（`REMOTE_ZONE_EVENT` 的唯一注册点）与
   `UserService.runJobGlobal` 在本仓库**都零调用方** —— 它们是「给别的模块用的出口」。
   所以调用频率/失败率在本仓库**测不到**，按任务书标待核查（补证路径已写清：
   RMI 调用计数、心跳库服务表、外部模块负责人）。
   顺带发现我们自己的 `rmi/RMIClientGroup` 零引用（与外部的 `RemoteZoneEventRMIClientGroup` 重复）。
4. **四类流量与边界**：查询（unary + deadline + 按版本缓存）/ 命令（投递到唯一所有者，
   区分 ACCEPTED 与 COMPLETED）/ 可丢事件（心跳、状态上报）/ 不可丢任务（outbox+inbox，
   不承诺端到端 exactly-once）。一条状态修改命令只选一条传输，RPC 超时不自动改走 RMI。

6 项待确认（合服单元能否在某些用途拆分、`remainderPolicy` 默认值、发布记录存哪、
gRPC 版本组合、节点发现、调用频率）已列入该文档 §4，其中 3 项需要业务/运维拍板。

#### T05-B 机制验证完成记录（B-pilot，2026-10-30）

新增两个 **dev 专用**类（不改任何业务类）：`dev/DevOwnEngineLoginExtension`（自有引擎扩展）与
`dev/OwnEngineLoginProbe`（独立 JVM + 一条真实 TCP 连接）。证据 `platform-results/2026-10-30_T05-B/`。

**为什么先做机制而不是直接改 `UserExtension`**：后者挂在外部引擎的 `<ExtensionFactory>` 上，
改成自有 `Extension` 基类后外部引擎就加载不了它 —— 会把现有唯一跑通的端到端链路一起弄断。
先证明自有引擎侧的五条机制，再搬业务，失败时才能分清「引擎换了」还是「扩展语义变了」。

**五条机制与判据**（退出码 0）：PB 请求按字段名读 → `completeLogin` 置已验证 →
业务命令（要求已验证）到得了 → 断线收到 `SessionCloseEvent` → 受控关闭 + 基础设施回收。
敏感性 1:1：注释掉 `completeLogin` → 退出码 3，`VALIDATED_AT_LOGIN false` 且 `BEHAVIOR_CALLS 0`
（两条判据同时红）。模块用例 62 / 2 跳过仍全绿。

**三个坑（D 步会重现，已写进 `archive/module-docs/mainserver/engine-migration-step2.md` §5.6）**：
① 扩展构造签名必须是 `(int id)`（`extension.yaml` 里「无参构造」的注释是错的，写错只打一条
`create extension error` 然后**继续启动**）；② `Extension` 没暴露 `ServerContext`，登录处理调不到
`completeLogin` → 会话永不置已验证 → 业务命令全被拒（现象是「所有命令超时」）；
③ 响应帧的 4 字节长度**含**类型字节，载荷长度 = `byteNum - 2 - cmdLen`（少减 1 就多等 1 字节）。

**未做**：B2（`UserExtension`/`UserHandler`/`User` 换 engine-api 类型，解决
`User extends 外部 SessionIdentifier` 与 userjob 串行化）与 C（`AdminExtension`）/D（测试样例切换）。

#### B2-a 完成记录（2026-10-30）：会话身份双实现 + 外部会话适配器

**做法比原计划少一层**：不新造「应用侧会话接口」，让业务代码**直接依赖目标 API**（engine-api 的
`Session`），只在**外部引擎的入口**包一层适配器。理由：engine-api 的 `Session` 本就是外部那套的同形
替代（13 个方法一一对应），再抽一层等于给同一件事造两套抽象，T06 时还要删两次。

| 改动 | 内容 |
|---|---|
| `user/User` | 同时 `extends` 外部与自有的 `SessionIdentifier`；自有那份是**默认方法**（按 `sessionIdKey` 比较）。两个 `identifierEquals` 是重载 —— 外部 `sendXtPBResponse` 与自有 `sendCmdPbResponse` **都要**收 `User`，两套无继承关系，只能同时实现。T06 删外部那一半 |
| `compat/LegacySessionAdapter` | 外部 `Session` → engine-api `Session`，逐方法转发，序号生成器双向桥接；自有引擎路径不经过它 |

**判据**：`LegacySessionAdapterTest` 6 条 + `UserSessionIdentityTest` 3 条；敏感性 1:1
（默认 `identifierEquals` 改恒 `true` → 1 条红）；**71 用例 / 2 跳过**全绿；
外部路径 `XtLifecycleProbe` → `LIFECYCLE_OK`（`User` 是热路径，必须回归）。

**B2-b 的前置缺口（阻塞项）**：业务踢人有 **8 处** `ServerEngine.instance.closeSessionAsyn(session, reason, delayMs)`，
而 **engine-api 没有关闭会话的入口**（`Session` 只有 `isClosed`/`isWillClose`，`ServerContext` 无 `close`；
`SessionCloseReason` 只是常量）。所以 B2-b 需要先给 engine-api 补「按会话 + 原因 + 延迟关闭」，
而 `engine-api` 当前有另一会话在改（文件 mtime 晚于本轮）→ **本轮不并发修改**，作为下一项的前置条件。

