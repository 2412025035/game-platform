# 任务书 §10：服务器间通信（gRPC 候选）

> 本文件是 `platform-refactor-plan.md` 的 §10 分卷。**章节编号与原文档保持一致**。
> 总览与索引见 `platform-refactor-plan.md`。
>
> **状态（2026-12-29）**：§10.1–§10.5 为通信契约与边界设计（现行）；RPC01–RPC05 已完成，实施与实验记录已归档。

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
字段演进以 `archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md` 为唯一口径：
已发布字段号冻结（`proto/baseline/field-numbers.txt` 做基线，`ProtoGenMain --check` 校验），
只追加、不删字段、不改号 / 改名 / 改类型、永不复用；不重用业务错误码。不同版本对端的行为通过协议测试确认。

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

> 历史实验记录（RPC02 五组 loopback 结论、2026-11-02 最低可行组合与 2026-12-01/25 版本更新块）已迁至 `archive/module-docs/platform-refactor/10-rpc-history-2026-11.md` §10.6.1。现行依赖版本：gRPC 1.86.0 / protobuf 4.36.2 / netty 4.2.22.Final（2026-12-25 起，见 `docs/current/decisions.md`）。

### 10.7 分步替换与验收（已完成，记录已归档）

> RPC01–RPC05 已完成（旧 RMI/userjob 已退出；现行契约与实现见 `server-rpc/README.md`、`crossserver/README.md`、`archive/plans/done/rpc04-task-contract-design-2026-11-23.md`）。
> 原分步表、§10.7.1 RPC03 协议面实现/敏感性记录与完成记录已迁至 `archive/module-docs/platform-refactor/10-rpc-history-2026-11.md`；只读历史。仍需注意的字段演进口径见 `archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md`。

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
