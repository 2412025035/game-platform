# engine 文档：构建与用例

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§一、§二十·八 …）保持不变，便于原文里的交叉引用继续有效。
> **定位（2026-12-29 整理，LLM 先读）**：现行；§七 测试清单与验证方式（用例条数以 Maven 汇总为准）。

## 七、测试（`src/test`，234 个用例）
运行：`cd game-platform/engine && mvn -o test`（`-s` 不再必需：settings.xml 里的 U+202A 已于 2026-10-10 删除，见 §一）。

| 用例 | 守什么 |
|---|---|
| `core/LifecycleStageOrderTest`（7） | 命令链按 `LifecycleStage` 排序（与书写位置无关）、回滚严格逆序、同阶段稳定排序、钩子里补的命令也参与排序、`resolvedCommandOrder()` 是只读快照 |
| `session/SessionIdlePolicyTest`（9） | 空闲判定三条分支的优先级、事件补发与锚点结清 |
| `message/xt/CmdPbWireFormatTest`（8） | 扩展 PB 消息族 **4 种线格式的完整字节**（帧内字段顺序 / cmd 前缀 / 总长度算法），自造最小描述符集（测试样例 `CmdWireFixture`，全测试树唯一一份），见 §十一 |
| `transport/CmdPbEndToEndRoundTripTest`（1） | **端到端**：真实 socket 发一条无序号 CmdPb 请求（`type=2`）→ 泳道 → 测试扩展 → 响应帧**逐字节**断言；同连接连发两条不同值，证明响应是按这一条请求生成的（见 §十一；1:1 敏感性验证：proto 路径指向空目录 → 读响应超时；扩展回常量 → 第 2 条断言 `expected:<42> but was:<8>`） |
| `util/YamlHelperTest`（6） | "键出现才覆盖"、嵌套按键合并、**未知键 → 绑定失败并给出该层合法键**、文件缺失=未配 |
| `util/YamlHelperUnknownKeyTest`（6） | **未知键的递归检出**：顶层 / 嵌套映射 / 列表元素 / 列表元素里的嵌套映射各自能报出正确路径（`session.idleKickoutTimeSS`、`transportEngines[0].prot`、`transportEngines[0].tls.certFiel`）、合法配置不误报、`Map` 字段不下钻。见 §三 的"未知键"段（含 3 条 1:1 敏感性验证；"真的会抛"由 `YamlHelperTest` 那条守） |
| `core/CommandSingleUseTest`（4） | `Command` 的 execute/rollback 单次语义、"没执行过就回滚是空操作"、"回滚后不能再执行"（= 引擎不可重启的底层依据） |
| `PackageStructureTest`（6） | **结构守卫**：每个包有 `package-info.java`、`module-info` 的 exports 与源码一致、包依赖不得有双向边（`DECLARED_CYCLES` 已清空）、门面包只有组合根、**不得再出现旧包名前缀（点号与斜杠两种写法都查，白名单为空）**、**自有代码的类型名与字符串字面量都不得带外部的产品名前缀 `MS`（覆盖全部 5 个自有模块）** —— 见 §十三 / §十四 / §十四·一 |
| `observer/ServerObserverManagerTest`（4） | 合并后的唯一生命周期扩展点：四个钩子各自时点、配置创建的那个排在最后、链外两个钩子逆序、未配置时"不登记也不抛"、链内按观察者粒度配对、**启动失败时 `beforeServerStart` 仍配一个 `afterServerStop`**（2026-10-12 新增） |
| `UnconfiguredComponentsTest`（2） | **"未配置任何可选段落时组件仍能构造/初始化"**：守住两个"任何配置都启动不了"的阻塞（见 §八·8）；不启动整条链（那会绑端口并关掉进程级 actor runtime） |
| `config/IPListConfigWiringTest`（2） | IP 黑白名单的**配置接线**：配了 ipWhiteFile/ipBlockFile 时单条 IP 与按八位组的段都命中、两个名单互不污染、没配时为空且不去读名为 null 的文件（见 §八·10） |
| `config/EngineConfigFileTest`（5） | 配置拆分的守卫：`EngineConfigYaml` 每个字段都被恰好一个文件拥有、5 个模板不串文件、同名工作区文件能覆盖、`workspace.yaml` 仍生效、放错文件的键仍生效（2026-10-12 新增，见 §五） |
| `config/ConfigWiringGuardTest`（1） | **"配置项真的有人读"**：`EngineConfig` 的每个公开访问器都必须有**外部**调用点（源码扫描，声明文件自身的自我转发不算）—— 守住"配了不生效"这类缺陷（见 §八·3 / §十六，2026-10-13 新增；同日补上"排除声明文件"，因为 `getHost()`/`getOtherConfigPath()` 正是靠自我转发蒙混过去的） |
| `transport/BindAddressTest`（4） | **`engine.yaml` 的 `host` 真的决定监听地址**：未配置 → 通配、配了 → 回环、从配置读到、**并真的绑到那块网卡**（起一个只含传输层的 TCP 引擎、端口 0、绑完读回地址；见 §十六 第 6 行，2026-10-13 新增） |
| `transport/TransportEngineSelectionTest`（19） | **传输引擎列表由配置决定**：未配置 → 单个 TCP（端口取 `tcpServerPort`）、列表里两项 → 真的创建成那两个类**且各带自己的端口**、`className` 可省略、`port: 0` = OS 分配、**没写 port** 与**端口重复**都在启动期可见失败并指名第几项、非法类名/非引擎类都可见失败、同一 JVM 可创建多个引擎实例（守 `AttributeKey` 地雷，见 §八·3 / §十六 / §十八）、**`tls` 这一段真的被接线**（证书路径不存在 → 创建引擎时就抛，见 §十九）、**`udp` 这一段真的被接线**（`maxDatagramBytes` 4099 < 自动值 4100 → 启动期抛且点名两个键；4100 正好等于 → 通过）与 **`udp` 块配在非 UDP 端点上 → 启动期抛**（见 §二十）、**`tls` 块配在 UDP 端点上 → 启动期抛**（见 §十九·四 第 4 条）、**`tcpServerPort` 被 `transportEngines` 覆盖时的差集告警**（纯函数断言，见 §二十·一）、**KCP：`kcp.interval=5` → 启动期抛且点名键、`kcp.mtu=1200` 真的进了引擎参数**、**`kcp` 块配在非 KCP 端点上 → 抛**、**`tls` 块配在 KCP 端点上 → 抛**、**`kcp.aead` 的合法 key/keyId 真的进参数、非法 hex → 抛、启用 AEAD 时 `mtu+33>1500` → 抛**（见 §二十二） |
| `transport/tls/TlsContextFactoryTest`（10） | **TLS 配置的每条错误都是启动期可见失败**（红线：绝不允许"配了 TLS 实际跑明文"）：没配 `tls` 块 → `null`（明文）、写了块却没填证书 → 抛、缺 `keyFile` → 抛、文件不存在 → 抛且带绝对路径与端点标识、合法 PEM → 真能建出 `SslContext`、`clientAuth` 默认 `none`（不做 mTLS）/取值解析/非法值抛、开了 mTLS 却没给 `trustCertFile` → 抛、`toString` 不带口令（见 §十九） |
| `transport/tls/TlsTransportRoundTripTest`（7） | **TLS 端点真的能用（端到端，真实 socket + JSSE `SSLSocket`）**：同一 JVM 三个端点同时服务（明文 TCP / TLS TCP / `wss`）、**不写 `tls` 块的端点仍是明文**（回归）、TLS TCP 与 `wss` 各完成一次心跳往返、负例①不信任该证书 → 握手失败、负例②明文客户端连 TLS 端点 → 拿不到升级、负例③`clientAuth=require` 且不出示证书 → 连不上、正例④出示受信任的客户端证书 → 正常往返（见 §十九） |
| `transport/udp/UdpTransportRoundTripTest`（16） | **裸 UDP 端到端（真实 `java.net.DatagramSocket`）**：心跳往返、同一对端两个数据报只建 1 个会话、两个对端 = 2 个会话**且关掉其中一个的会话不影响另一个**、**半截帧 / 非法长度前缀 → 只丢那个数据报 + 计数、不关会话，且同一会话的下一个合法帧照常被服务**（D8）、**坏包不能把受害者踢下线**（三种坏数据报之后合法请求仍通）、**正在关闭的会话不会被再发出去**、**3005 字节的数据报不被截断**（1:1 守住 `FixedRecvByteBufAllocator`）、回滚后端口不再响应、**登录上报（`completeLogin`）置已验证 + 签发可认领的凭证**、**认领的校验与应答**（成功 → 会话已验证 + 记录归属 + 之后业务通行；`BAD_TOKEN`；`ALREADY_USED`（重放）；`BAD_VERSION`（且不消费凭证）；形状不对（少 1 字节 / 类型 102）→ 丢弃且**不关会话**）、**未认领会话的业务消息被整包丢弃**（无应答 + 会话仍在 + 计数 +2）。见 §二十·七 / §二十·八（含 11 条注入的实测结果） |
| `transport/udp/UdpClaimProtocolTest`（9） | **认领帧/应答帧的字节形状（纯逻辑）**：`isClaimType`（101/102 是、心跳/100/-1 不是）、`isClaimFrame` 的长度（正好 22，少 1 多 1 都不是）与类型两条边界、版本与 token 的**偏移**、**`tokenOf` 与 `UdpClaimRegistry.issue` 的往返**（这条守"两侧不一致 → 永远 BAD_TOKEN"）、应答恰好 6 字节且携带结果码、**应答严格小于认领帧**（负放大）、结果码**两两不同**且等于线上契约、`VERSION == 1`。见 §二十·七 |
| `transport/udp/UdpUnclaimedSessionReclaimTest`（2） | **D4：未认领会话的回收超时"逐端点"生效**（起一个 TCP + UDP 两个端点的引擎，`udp.claimTimeoutMS=500`、`session.validateTimeoutMS=60000`）：① 未认领的 UDP 会话在 5s 内被回收，而**同引擎的 TCP 会话仍在**（会话数 2→1，不是 0 也不是停在 2）且 UDP 对端重发能建新会话；② **已认领的 UDP 会话不被 `claimTimeoutMS` 回收**（跨 3 个窗口仍在）—— 守住"覆写只作用于未验证那一条分支"。见 §二十·七 |
| `transport/udp/UdpClaimRegistryTest`（15） | **认领凭证的纯逻辑**（不绑端口、不起 Netty）：16 字节且每次不同、认领刚签发的一定成功且报出归属会话、第二次是 `ALREADY_USED`、没签发过的/`null`/长度不对一律 `BAD_TOKEN`（不抛）、过期是 `EXPIRED` 且顺手摘表、**16 个线程并发认领同一张恰好一个成功**（1:1 守住 CAS）、超过阈值会把过期条目扫掉、`issue(null)` 抛、非正 TTL 抛、**签发它的可靠会话已经没了 → `EXPIRED` 且摘表**（判据由传输层注入）、**没注入判据时按"还在"处理**（放行）、**注入 `null` 抛**。见 §二十·七 / §二十·十 |
| `transport/udp/UdpSessionBindingTest`（5） | **D5：绑定与使用前校验（端到端，两个 UDP 端点：一个演"可靠通道"、一个演"实时通道"）**：① 可靠会话关闭 → **事件**连带关掉绑定它的 UDP 会话（且不走兜底路径，`droppedOrphanedDatagrams()` 仍为 0）；② **事件还没跑时**（往可靠会话的 actor 通道塞阻塞任务复现"关服时事件被丢弃"）业务数据报被丢 + 计数 + 关会话；③ **不做反向**：UDP 会话消失不影响可靠会话；④ 签发它的会话关闭后那张票认领不上（`EXPIRED`，守住 `wireClaimLiveness` 这唯一一处接线）；⑤ **改绑**（重新认领到新可靠会话）后旧归属关闭不误关它。见 §二十·十（含 5 条注入的实测结果） |
| `transport/UdpClaimWiringTest`（9） | **"配置 → 认领凭证登记表"这一跳**：没有 UDP 家族端点 → 登记表为 `null`、不写 `claimTimeoutMS` → 用默认 5000、配了 → 读配置、多个 UDP 端点取**最小值**、非正数 → **启动期失败并点名 `transportEngines[0]` 与这个键**、会话不存在时 `completeLogin` 返回 `null` 且不抛、传 `null` 会话也不抛、**只有 KCP 端点时也建登记表**（否则 KCP 通道永远拿不到凭证）、**UDP + KCP 混布取两者最小值**（见 §二十二）。见 §二十·七（含覆盖不到的边界说明） |
| `transport/kcp/internal/KcpTest`（7） | **KCP 算法（vendored）在模拟链路上的行为**：20% 双向丢包下 200 条消息全部按序送达且发送缓冲清空、第一个数据报整包丢掉后超时重传补回来、5000 字节大消息被分段后**合并成一条消息**（消息边界不丢）、乱序 + 重复送达仍按序交付、conv 不匹配被拒、截断数据报返回负数不抛、`check` 不超过一个 interval（见 §二十二） |
| `transport/kcp/KcpTransportRoundTripTest`（6） | **KCP 端到端（真实 `DatagramSocket`）**：认领后心跳往返、未认领业务消息被丢且认领后立即可用、3005 字节帧（3 个分段）不被截断、**同一对端地址上两个 conv = 两个独立会话**（守会话键）、回滚后端口不再响应、**`writeOutByteBuf` 必须释放它复制的缓冲**（确定性 refCnt 断言；这条是 2026-10-17 实测 LEAK 的回归守卫，见 §二十二·二 第 4 条） |
| `transport/kcp/KcpAeadTest`（13） | **AEAD 纯逻辑**：加解密往返、密文长度 = 明文 + 33、**同一连接两个数据报的 nonce 必须不同**（GCM 红线）、改密文/改明文头（keyId）→ 认证失败、换钥匙 → 失败、缺 key/hex 非法/长度错/keyId 非正数 → **启动期失败并点名 `kcp.aead.key`**、`toString` 不泄漏密钥、固定开销常量、短数据报明确失败（见 §二十二·七） |
| `transport/kcp/KcpAeadTransportRoundTripTest`（3） | **AEAD 端到端（真实 socket）**：加密端点认领 + 心跳照常；**明文客户端连加密端点 → 收不到响应且 `droppedUndecryptableDatagrams` 增长**（“密钥配错”与“网络坏”必须能区分）；**篡改一个数据报只丢它、不关会话**，同一会话下一个合法帧照常服务（见 §二十二·七） |
| `transport/kcp/KcpSessionKeysTest`（6） | **每会话密钥派生（纯逻辑）**：两端（同一 PSK + 同一凭证）算出同一把钥匙并能互相加解密、不同凭证/不同 PSK 派生不同钥匙、派生 keyId 不等于 PSK keyId、凭证长度错/
ull → 参数错误、派生确定性（见 §二十二·八） |
| `transport/kcp/KcpPerSessionKeyTransportRoundTripTest`（3） | **每会话密钥端到端**：登录派生 → 客户端算出同一把钥匙 → 认领 + 心跳都走它；可靠会话关闭 → 密钥被摘（登记表归零）；错误派生密钥 → 无响应且 `droppedUndecryptableDatagrams` 增长（见 §二十二·八） |
| `transport/MultiTransportServeTest`（1） | **三条传输同时对外服务（端到端，真实 socket）**：TCP / WebSocket / UDP 各绑不同端口，各自完成一次心跳请求-响应往返（含 WS 握手 + 掩码二进制帧、UDP 数据报；**UDP 那两次往返前都要先认领** —— 未认领的 UDP 会话会被整包丢弃，见 §二十·七），并覆盖**发响应的路由**（发给哪个引擎由会话属主决定）；**三条传输共享同一组 event loop**（`getEventLoopGroups().boss()`/`worker()` 同实例、executor 数不随引擎个数增长、**关掉一个引擎后另两个仍能回包**）；只跑"配置 → 处理器表 → 三个传输引擎"三段，不起整条命令链（见 §十八 / §二十） |
| `transport/TransportManagerSendResponseTest`（2） | **`sendResponse` 在"没有引擎"时的两种处置**：不在命令链上的实例 → 抛并指路（`engine.getTransportManager()`）；链上实例但传输层未启动 → 只告警（合法中间状态）。见 §十八 的问题 2；1:1 敏感性验证：删掉 `server.getTransportManager() != this` 判断 → 第 1 条失败（本该抛却静默返回），第 2 条仍通过 |
| `transport/TransportEventLoopGroupsTest`（5） | **共享 event loop 组的引用计数语义**：两次 `acquire()` 同实例、`release()` 一次不关组、最后一个 release 关组、归零后 acquire 拿到新实例（shutdown 过的组不能复用）、过期持有者 release 只告警不动新组（见 十八·一；1:1 敏感性验证：删掉 `if (refCount > 0) return;` → 第 2 条失败） |
| `handler/MessageHandlerFactoryConfigTest`（5） | **处理器表的形状**：表由代码（`EMessageHandler`）决定、配置只能覆盖 `requestMsgInputType`、配了 `clazz` 也不生效（仍是内置类）、未知 type 不会追加一族（见 §八·8 / §十六，2026-10-13） |
| `handler/CmdPbProtoPathRequiredTest`（3） | **CmdPb 的 proto 资源路径没配 → 启动期失败并点名缺的键**（两个都缺就列两个、只缺一个就列一个）、配齐后能启动且热重载安全；顺带守住"反射包装被拆分"（否则异常消息是 null）。见 §八·8 的"第三个同类阻塞"；1:1 敏感性验证：去掉校验调用 → 2 条报 NPE，去掉 `InvocationTargetException` 处理 → 2 条报 `InvocationTarget` |
| `handler/admin/AdminMessageHandlerTest`（6） | **管理通道的两个开关都由配置驱动且都 fail-closed**：未配置 → 两通道都禁用（源码里的硬编码凭据已移除）、配了 → 只有完全匹配的凭据通过、只配一半 → 整条禁用、两通道独立、空串等价于没配（见 §八·9 / §十六，2026-10-13 新增） |
| `handler/LaneRoutedHandlerContractTest`（4） | 结构约束：`handleRequest` 必须 final、Admin/CmdPb 必经 lane、PingPong 是显式例外 |
| `util/CopyAndClearListTest`（3） | "复制+清空"必须原子（并发生产者下不丢不重）、空批次不可变、批次是私有副本 |
| `transport/TcpFramingRoundTripTest`（3） | 粘包/断包分帧、epoll 原生库在 classpath（Netty 升级安全网，见 §十） |
| `core/StartAttemptGateTest`（3） | "一个引擎实例只能启动一次"的闸门；失败的启动同样消耗掉这次机会 |
| `session/SessionRequestLaneTest`（2） | 同 sessionIdKey 串行+FIFO、跨 key 并行（真 actor runtime） |
| `core/CommandStageDeclarationTest`（2） | 每个具体命令必须声明自己的阶段（源码扫描 + 反射双重验证）；`ListCommand` 子类必须覆盖 `stage()` |
| `transport/websocket/WebSocketUpgradeRoundTripTest`（1） | 真实 WS 握手 + 二进制帧字节级往返（Netty 升级安全网，见 §十） |
| `XmlWellFormednessTest`（1） | 全仓 XML 资源良构 + 注释里不得出现连续两个减号（见根文件 §五） |
| `session/TracePropagationTest`（3） | **日志链路跨"引擎 → actor"这一跳**：`submit` / `submitDroppable` 把提交方的 `traceId`/`sessionKey`/`msgType` 带进 actor 线程、且没有上下文的提交**不继承**上一个任务的字段（见 §十七；1:1 敏感性验证：撤掉 `wrap` → 2 条失败） |
| `ActorRuntimeBudgetTest`（1） | **发布配置 `actor/actor_runtime.xml` 的 lane 窗口与 cap 预算**：按 1 核与 2 核各算一次每个已登记 lane 的窗口，断言每个 lane 声明了窗口来源、窗口 ≥ 1，且同一 lane 上 `Σ(cap) ≤ 窗口` —— 也就是"任何核数的机器都能启动"。**它守的是一个本地看不出来的错误**：开发机 12 核窗口很大，cap 超窗在本地永远不报，只有小核数机器（CI 容器 / 1~2 核部署机）在启动期炸预算校验（2026-10-12 新增，2026-12-10 按新 lane 模型更新） |

约定：
- junit 用 **4.12**（与父 pom 的 dependencyManagement 对齐），**不要用 4.13+ 的 API**；
- surefire 显式钉 **3.2.5**（不钉会用 Maven 自带默认版本，本机离线仓库里可能没有）；
- `SessionRequestLaneTest` **刻意不调用** `ActorRuntimeControl.shutdownGracefully()` ——
  那会把进程级 runtime 永久关掉，导致同一 JVM 里后续用例全挂；
- 新增"防回归"用例要做**敏感性验证**（临时还原缺陷确认用例真的失败），
  已做过的（1:1 全部对上）：
  `ListCommand` 改回按加入顺序遍历 → `LifecycleStageOrderTest` 失败 2 条
  （`executesInStageOrderRegardlessOfInsertionOrder`、`commandsAddedByHookAreSortedToo`）；
  删掉 `TransportManager.stage()` 覆盖 → `CommandStageDeclarationTest` 2 条全失败；
  `StartAttemptGate.tryBegin()` 恒返回 true → `StartAttemptGateTest` 失败 2 条；
  响应组帧去掉"无序号就不写序号"的判断 → `CmdPbWireFormatTest` 的 2 条无序号字节断言失败；
  把 PB 载荷改成走 JSON 解析 → 该用例 2 条上行 PB 断言报错；
  删掉 `TransportEventLoopGroups.release()` 里的 `if (refCount > 0) return;`（= 第一个归还者就关组）
  → `TransportEventLoopGroupsTest` 失败 1 条（`oneReleaseKeepsTheGroupAliveForOtherHolders`）
  + `MultiTransportServeTest` 失败 1 条（"关掉一个引擎不能把共享组关掉"）；
  把 `TransportEventLoopGroups.acquire()` 改成"每次新建"（还原改造前的"每引擎一组"）
  → `TransportEventLoopGroupsTest` 失败 2 条、`MultiTransportServeTest` 失败 1 条（两条 `assertSame` 的前一条）；
  去掉 `CmdPbMessageHandler` 的 `requireProtoPathsConfigured` 调用 → `CmdPbProtoPathRequiredTest` 报 2 个 NPE；
  去掉 `MessageHandlerFactory.createInstance` 的 `InvocationTargetException` 处理 → 同两条报
  `InvocationTarget`（这正是改造前"控制台只有一句没有内容的异常"的形态）；
  把 `CmdPbEndToEndRoundTripTest` 的 proto 路径指向空目录 → 读响应超时（服务端查不到 cmd 的消息类）；
  让 `CmdPbEndToEndExtension` 回常量 → 第 2 条断言失败（`expected:<42> but was:<8>`）；
  删掉 `TransportManager.sendResponse` 里 `server.getTransportManager() != this` 的判断
  → `TransportManagerSendResponseTest` 第 1 条失败（本该抛却静默返回），第 2 条仍通过；
  让 `TlsPipeline.addIfEnabled` 直接 return（= 永远不插 `SslHandler`）
  → `TlsTransportRoundTripTest` 4 条失败（TLS TCP / `wss` 报 `SSLHandshakeException: Remote host
  terminated the handshake`、明文客户端反而升级成功、mTLS 正例报错），**明文那条仍通过**；
  让 `TlsContextFactory.createIfEnabled` 对"配了但没填证书"返回 `null`（= 静默退回明文）
  → `TlsContextFactoryTest` 6 条失败、`TlsTransportRoundTripTest` 4 条失败；
  把 `resolveClientAuth("require")` 改成返回 `NONE` → `clientAuthValuesAreParsed` 失败
  + `mtlsWithoutClientCertificateIsRejected` 失败（本该连不上却拿到了回包）；
  把 `TransportManager` 传给端点的 `entry.getTls()` 换成 `null`（= `tls` 这一段没接线）
  → `TransportEngineSelectionTest.tlsBlockIsWiredIntoTheEngine` 失败 + 上一条 4 条失败。
  **2026-10-16（UDP 认领的校验与应答）**：`UdpClaimRegistry.claim` 恒返回 `OK`
  → `UdpTransportRoundTripTest` 失败 2 条（`aForgedTicketIsRejectedWithBadToken`、
  `replayingTheSameTicketIsRejectedWithAlreadyUsed`）；
  `UdpInboundHandler` 里"未认领 → 整包丢弃"那段改成 `if (false)` →
  `businessDatagramOnAnUnclaimedSessionIsDropped` 失败；
  去掉 `handleClaimDatagram` 的版本比较 → `aClaimFrameWithAnUnsupportedVersionIsRejectedWithBadVersion` 失败；
  去掉 `UdpSessionManager.validateTimeoutMS()` 的覆写（回落 `super`）→
  `UdpUnclaimedSessionReclaimTest.unclaimedUdpSessionIsReclaimedOnItsOwnWindowWhileTcpKeepsTheConfigWindow`
  失败（轮询超时）；
  `UdpClaimProtocol.TOKEN_OFFSET` 由 `+2` 改成 `+1` →
  `UdpClaimProtocolTest.tokenOfAndTheRegistryAgreeOnTheSameBytes` 失败；
  `isClaimFrame` 去掉长度判断 → `isClaimFrameRequiresTheExactLength` 失败；
  `resultCode(BAD_VERSION)` 改成 1（与 `BAD_TOKEN` 撞车）→
  `resultCodesAreDistinctAndMatchTheWireContract` 失败。
  **2026-10-16（D5：绑定 + 使用前校验）**：`UdpSessionManager.onReliableSessionClosed`
  去掉 `@Subscribe` → `UdpSessionBindingTest.reliableSessionClosingClosesTheBoundUdpSession` 失败
  （`awaitClosed("绑定它的 UDP 会话")` 超时）；
  `UdpInboundHandler` 里"归属不在 → 丢包 + 关会话"改成 `if (false)` →
  `businessDatagramIsDroppedWhenTheEventHasNotRunYet` 失败（收到 5 字节心跳响应）；
  `TransportManager.wireClaimLiveness` 不接线 →
  `aTicketIssuedByAClosedReliableSessionCanNoLongerBeClaimed` 失败（`expected:<2> but was:<0>`）；
  `UdpSessionManager.bindToReliableSession` 去掉"先摘旧键" →
  `rebindingToANewReliableSessionKeepsTheSessionUsable` 失败；
  `UdpClaimRegistry.claim` 去掉 `reliableSessionLiveness.test(...)` →
  `UdpClaimRegistryTest.aTicketWhoseReliableSessionIsGoneIsRejectedWithExpired` 失败
  （`expected:<EXPIRED> but was:<OK>`）。
  每条都先确认看到了 `Compiling 116 source files`，且**还原后先删 `target/classes`/`target/test-classes`**。
  **2026-10-19（配置差集）**：删掉 `TransportManager.createTransportEngines` 里
  "`tls` 块 + UDP 端点 → 抛" 那段判断 → `tlsBlockOnAUdpEndpointFailsVisibly` 失败
  （引擎被正常创建，**明文端点静默起来了**；这条用例的测试样例必须用真实证书，
  否则先抛的是 `TlsContextFactory` 的"文件不存在"，判据就失效了 —— 实测踩到）。
  更早一轮已对 5 条用例做过（lane 串行、final handleRequest、空闲优先级、A3 两条合并语义）。

