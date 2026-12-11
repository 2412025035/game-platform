# engine 文档：配置、TLS、UDP、KCP/AEAD

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），正文与原文逐字一致，只加了这一行说明。
> 章节号（§一、§二十·八 …）保持不变，便于原文里的交叉引用继续有效。

## 五、配置：**5 个文件**按子系统拆分，各自可被同名工作区文件覆盖（2026-10-12）
 
**文件划分**（`config/EngineConfigFile.java` 是"哪个文件拥有哪些顶层键"的唯一来源）：

| 文件 | 管什么 |
|---|---|
| `engine.yaml` | 基础：`host`（**监听地址**，未配 = 通配）/ `tcpServerPort`（**只在 `transportEngines` 为空时用**）/ `tcpInByteNumLimit` / `tcpMaxConnLimitPerIP` / `tcpTotalMaxConnLimit` / `ioWorkerThreads`（**共享 event loop 组的 worker 线程数**，0 = 内置默认 4，只在首次创建时生效）/ `shutdownDrainTimeoutMS`（**优雅停服宽限期**，0 = 立即停服）/ `enableXtPBResponseWithSeq` / `ipWhiteFile` / `ipBlockFile` / `session` / `print` |
| `observer.yaml` | `serverObserver` |
| `transport.yaml` | `transportEngines`（**监听端点列表**：每项 `className` + `port`，可同时启用多个 —— 例如 TCP 与 WebSocket 各绑一个端口） |
| `handler.yaml` | `messageHandlerFactory`（**只覆盖载荷格式**，处理器表由代码决定）/ `admin`（管理通道，两个通道各自 fail-closed） |
| `extension.yaml` | `extensionFactory` |

**加载顺序**（后者覆盖前者，按**键**覆盖：键出现才生效）：
1. 默认值（`EngineConfigYaml` 字段初值）；
2. 配置目录（`com.zyd.game.engine.configPath`，默认 `./config/`）里的 5 个文件；
3. **工作区目录里的同名文件**（目录 = `com.zyd.game.engine.workspaceConfigPath` 的父目录）
   —— 想只覆盖端口，就放一个只写 `tcpServerPort` 的 `<工作区>/engine.yaml`；
4. `workspace.yaml`（**旧版单文件覆盖，保留**）—— 生效时打 WARN 建议改成分文件覆盖。

**为什么合并顺序不影响结果**：5 个文件的顶层键两两不交（`EngineConfigFile` 构造时若发现重复登记直接抛
`IllegalStateException`），所以先合并谁都不改变最终值。
**反过来，把某段写进不属于它的文件 = 启动失败**（2026-10-26 由"仍生效 + 告警"改）——
报错同时点名放错的文件、那个键、以及它该去的文件。判据：归属表是"读配置的人一眼看出边界"的
唯一依据，允许放错就只剩文档里的约定，而下一个人照自己那份文件改，改的是另一份的内容。

**合并规则只有一句话：只有"出现"的键才覆盖。** 判定依据是"键是否出现"，**不是**"值是否等于代码默认值"
—— 旧实现用 `src.getTcpServerPort() != 61234` 这种判断，后果是"把端口显式写回 61234 反而会被覆盖"。
实现见 `YamlHelper.deepMerge` + `bind`，用例见 `YamlHelperTest`。

**失败语义**：文件不存在 = "这一层没配"（返回 null，回退默认值）；文件存在但解析失败 = **抛异常**。
旧实现把两者都吞成 null，于是"配置写错"和"没写配置"行为完全一样。

**未知键 → 启动失败**（2026-10-26 由"告警但能启动"改为失败，用户拍板：不再考虑旧部署的兼容）。
判据：配置里出现 POJO 上没有的键，只有两种可能 —— **拼错了**，或者**放错了组件**。
两者都是配置错误，而"告警"在真实部署里等价于没有（日志淹没之后，症状是"改了配置没反应"，
排查方向会被引到"代码没生效"上）。与 actor 侧口径一致：`ActorRuntimeConfigParser`
对未知节点/属性也是启动失败，并给出该层的合法名清单。

**这条校验是逐层递归的**（原来只比顶层 `keySet()`，嵌套键拼错**零提示**）：

| 层 | 报出的路径形状 | 例 |
|---|---|---|
| 顶层 | `key` | `tcpServerProt` |
| 嵌套映射 | `父.键` | `session.idleKickoutTimeSS` |
| 列表元素 | `键[下标].子键` | `transportEngines[0].prot` |
| 列表元素里的嵌套映射 | `键[下标].子.键` | `transportEngines[0].tls.certFiel` |

**为什么必须递归**（这两类笔误原来完全静默，而后果都不轻）：
- `transportEngines[].port` 是 `Integer` —— 漏写（= 配置错误）与显式 `0`（= 让 OS 分配临时端口）
  语义不同，笔误会让服务端起在客户端连不上的端口；
- `transportEngines[].tls.*` 写了就是要加密，笔误会让"配了证书"与"没配"在绑定结果上无法区分。

**报错给出"该层的合法键"而不是模糊匹配**：合法键清单本身就是最好的提示
（`session.idleKickoutTimeSS  合法键=[idleEventPeriodMS, idleKickoutTimeS, idleStartTimeS, validateTimeoutMS]`），
而模糊匹配在嵌套层容易指错方向。

**不往 `Map` 字段里下钻**：那些键由用户定义，硬比对会把每个用户键都报成"未知"。
实现见 `YamlHelper.unknownKeys`（抽成纯函数，因为测试树没有日志捕获设施，只能断言返回值）。
用例：`util/YamlHelperUnknownKeyTest`（6 条，3 条做过 1:1 敏感性验证：把递归去掉 →
`nestedMapTypoIsReportedWithPath` / `listElementTypoIsReportedWithIndex` /
`secondLevelNestedTypoIsReported` 三条红，其余三条仍绿）+
`util/YamlHelperTest.unknownKeyFailsBindingWithTheKeyAndLegalNames`（断言"真的抛"，
敏感性验证：把 `failOnUnknownKeys` 改成直接返回 → 它单独红）。

**放错文件同样启动失败**（同一天改）：`transportEngines` 写进 `engine.yaml` 会在合并之前就被拒，
报错同时点名"放错的文件 / 那个键 / 它该去的文件"。用例
`config/EngineConfigFileTest.foreignKeyInTheWrongFileFailsStartup`（敏感性验证：
把 `failOnForeignKeys` 的抛改成 `continue` → 它单独红）。

**`EngineConfigYaml` 的 setter 只被 SnakeYAML 反射调用**，Java 代码里看不到调用点，
IDE 会把它们标成"从未使用"（约 25 条警告）—— **那是误报，不要删**：删掉某个 setter
之后对应配置项会静默退回字段默认值。类注释里已写明这条约定。

**拆分的守卫用例**：`config/EngineConfigFileTest`（5 条，都做过 1:1 敏感性验证）——
① `EngineConfigYaml` 的每个字段必须被**恰好一个**文件拥有（加字段忘了登记归属 → 报出字段名）；
② 随包发布的 5 个模板里不得出现"别人的键"；③ 同名工作区文件能覆盖（把工作区读取改回配置目录 →
`expected:<2222> but was:<1111>`）；④ `workspace.yaml`（旧版单文件覆盖）仍生效；
⑤ **放错文件 → 启动失败**（2026-10-26 由"仍生效"改；断言报错同时点名放错的文件 / 键 / 该去的文件）。

**旧版 key 兼容层已整体拆除（2026-10-13，见 §八·9）**：这里曾有一段
`EngineConfig.getConfigValueByKey(String)` + `getStringFromEngineConfig` 的字符串 switch ——
它只认识自己 case 里列出的少数 key，其它一律返回 `null`，**不报错、不告警**。
它是"配了不生效"这一串缺陷的共同根因（漏了 `Admin*` 三个 + `Proto*` 两个，
`IPWhiteFile`/`IPBlockFile` 两个 case 还硬编码 `return null`，详见 §八·10）。
现在配置读取点一律是**类型安全 getter**：`EngineConfigYaml` 加字段 → `EngineConfig` 加 getter →
`ConfigWiringGuardTest` 守"必须有调用点"。
判据：**读配置只允许走 getter，不要再为了"兼容旧 key"加一层字符串 switch** ——
那种层漏 case 是静默的，正是它制造了 §八·9 / §八·10 那两个缺陷。

## 六、配置面的两个已知缺口（XML→YAML 迁移掉的东西）

1. **处理器表不来自 YAML，而来自 `EMessageHandler` 枚举**（2026-10-12 实测修正，原说法"默认列表没了→一个处理器都不创建"是**错的**）。
   现状：`MessageHandlerFactoryConfig` 遍历 `EMessageHandler.values()` 建表，
   **4 个处理器（ADMIN=1 / CMD_PB_WITHOUT_SEQ=2 / PING_PONG=3 / CMD_PB_WITH_SEQ=4）无论如何都会被创建**；
   YAML 的 `messageHandlerFactory.handlers` **只提供 `requestMsgInputType` 覆盖值**
   （`0` = protobuf，非 `0` = JSON），**写在那里的 `clazz:` 完全不起作用**。
   实测证据：`handler.yaml` 里只写 `type: 3 / requestMsgInputType: 1`，引擎启动后
   `AdminMessageHandler` 与两个 CmdPb 处理器**照样被构造**（`AdminMessageHandler` 的构造期 NPE
   正是因此无法用配置绕开，见 §八·8）。
   后果与判据：想"关掉某个处理器"**改 YAML 没用**，只能改枚举（或让它的构造/初始化在未配置时安全）；
   `handler.yaml` 的示例里留着 `clazz:` 会误导人 —— 新增/调整处理器前先读
   `MessageHandlerFactoryConfig` 的类注释。
2. **`RequestHandleWorkersNum` 等旧键读不到**（已在改造中换成 actor 模块额度解决）。
   同类问题还有上一条 §五 末尾列的 5 个 key。

判据：**engine.yaml 只描述"引擎自己能配的东西"，而代码需要的 key 必须都能在
`EngineConfigYaml` 里找到字段** —— 找不到就是缺口，不是"用默认值保底"。

## 十六、"配置接线"类缺陷：判据与查法（2026-10-13，R2 + R3 + R4 的共同主题）

**触发条件**：新增/修改配置项，或怀疑"改了配置没生效"。

**先判"这个键该不该存在"（2026-10-13 补，来自用户反馈"太多可配置的东西反倒会成为阻碍"）**：
一个键要先证明自己配得上，满足任一条才加 ——
① 值**因部署而异**（端口、路径、凭据、容量、开关）；② 代码里**无法**决定（依赖运行环境）。
不满足就是**负债**：增加理解成本、扩大测试面，而且**看起来能改**（下一个人会去改它）。
所以默认动作是 **"删掉这个键，把决定留在代码里"**，而不是"让这个键生效"。
本节的 5 次事故里有 **2 次**正是"把死键做成活键"，而更省的做法是删掉它
（`clazz`、`ProtoDescSetPath`/`ProtoMappingPath` —— 见 §八·8 与下表第 5 行）。

**这个仓库已经踩过六次同一类缺陷**（都是"配了不生效、也不报错"）：

| # | 配置项 | 症状 | 处置 | 守卫 |
|---|---|---|---|---|
| 1 | `ipWhiteFile` / `ipBlockFile` | 永远去读文件 `<工作区>/null`，白/黑名单恒为空（**安全功能静默失效**） | `EngineConfigYaml` 加字段，`EngineConfig` 改读字段 | `config/IPListConfigWiringTest`（2 条） |
| 2 | `transportEngine.className` | `TransportManager` 硬编码 `TCPNettyEngine`，WebSocket 路径不可达 | 改成按类名反射创建（未配置 → TCP），配错**当场抛异常并报类名与根因** | `transport/TransportEngineSelectionTest`（当时 7 条；2026-10-14 列表化后 10 条 + `MultiTransportServeTest`；2026-10-14 晚加 `tls` 接线 1 条 → 11 条） |
| 3 | `handler.yaml` 的 `clazz` | 处理器类一律取 `EMessageHandler` 枚举，模板里列的 `clazz` 被**忽略** | 改成"内置默认表 + YAML 覆盖/追加" | `handler/MessageHandlerFactoryConfigTest`（7 条） |
| 4 | `tcpChannelWriteWorkersNum` / `tcpChannelWriteQueueLength` / `print.validInput` / `print.dropInput` | 四个键**写在随包发布的 `engine.yaml` 里**，但 `EngineConfig` 的访问器零调用点（前两个属于已删除的写线程池，后两个被 trace 级日志取代） | **删掉**（字段 + 访问器 + 归属 + 模板行，四处一起） | `config/ConfigWiringGuardTest`（1 条，守"每个访问器都有调用点"） |
| 5 | `AdminAcccessibleIPRegex` / `AdminUser` / `AdminPassword` / `ProtoDescSetPath` / `ProtoMappingPath` | 五个键走 `EngineConfig.getConfigValueByKey` 的**字符串 switch**，而 switch 里没有这五个 case → 恒返回 `null`。后果：普通 admin **永远不可用**（同时源码里另有一条硬编码凭据的后门可用） | 前三个：加 `EngineConfigYaml` 字段（`admin` 段，归 `handler.yaml`）；后两个：**删掉**（路径只来自系统属性 —— 它指向构建产物，不是每个部署想调就能调的旋钮）。同时**删掉整个字符串 switch 兼容层** | `handler/admin/AdminMessageHandlerTest`（6 条）+ `ConfigWiringGuardTest`（守访问器有调用点） |
| 6 | `host` / `otherConfigPath` | `host` 配了不生效 —— 传输层绑的是 `new InetSocketAddress(port)`（**通配地址**），把它改成 `127.0.0.1` 的人以为"只监听本机"，实际仍对所有网卡开放（**安全相关**）；`otherConfigPath` 全仓无人使用（连读取它的访问器都没有调用点） | `host`：**接线**（`resolveBindAddress(config.getHost(), port)`；未配置 → 通配，与旧行为一致）；`otherConfigPath`：**删掉**（字段 + 访问器 + 归属 + 模板行 + 那个系统属性键） | `transport/BindAddressTest`（4 条，含"真的绑到那块网卡"的端到端断言） |

**判据（写新配置项时逐条自查）**：
1. **谁读它**：能指到具体的读点（`grep` 得到调用方）吗？指不到就是死配置。
2. **默认值在哪**：未配置时的行为必须**写在一处**（代码里的常量，或模板注释），且两处必须一致。
3. **配错怎么办**：**当场失败**并带上定位信息（键名、值、期望类型）。
   **不允许**静默回退到默认实现 —— 那会把"配置写错"伪装成"跑起来是默认实现"。
4. **有没有守卫**：必须有"配了 → 真的生效"的用例（只测"解析函数"不够，
   要能从配置文件一路走到实际对象；本仓库的模板是 `IPListConfigWiringTest`：
   写临时配置文件 → 加载 → 断言行为）。
5. **模板与代码是否一致**：模板里出现的键，代码必须真的读它。**模板是最容易骗人的地方** ——
   第 3 次是"模板列了 `clazz`、代码却不读"，第 4 次是"模板列了四个键、访问器零调用点"。
6. **有没有"没人读"的自动检查**：`config/ConfigWiringGuardTest` 会报出
   `EngineConfig` 里零调用点的公开访问器 —— 新增配置项忘了接线，构建期就失败。

**1:1 敏感性验证的统一做法**（三次都这么做）：把"读配置"那一行改回硬编码/常量
（或让解析忽略配置值）→ 跑对应的 wiring 用例 → **必须失败且失败信息指名期望值** →
还原（`[IO.File]::WriteAllText` 刷新 mtime）→ **删 `target/classes`、`target/test-classes`** →
重编译复跑全绿。

**失败路径必须可见的写法**（R2 的实例）：`TransportManager.createTransportEngine` 的 catch 里
**把根因也带出来** —— 只报"构造签名不对"会掩盖真正的根因（本轮真实踩到：Netty 的
`'session' is already in use` 被包在 `InvocationTargetException` 里，第一版消息把它说成
"需要一个公开的 (GameServerEngine) 构造器"，方向全错）。

---

## 十九、传输加密（TLS）：逐端点、默认关闭、失败可见（2026-10-14 晚）

**触发条件**：改 `transport.yaml` 的 `tls` 段、改 `transport/tls` 包、新增第三种传输引擎、
或要给 H5 开 `wss`。

### 十九·一、配置形状（`transport.yaml` 的每个端点各一段）

```yaml
transportEngines:
  - port: 61234                                    # 明文（默认，不写 tls 块）
  - className: "com.zyd.game.engine.transport.websocket.WebSocketNettyEngine"
    port: 61235
    tls:
      certFile: "conf/certs/server.crt"            # PEM 证书链，必填
      keyFile: "conf/certs/server.key"             # PEM PKCS#8 私钥，必填
      keyPassword: "..."                           # 可选；不写 = 私钥未加密
      clientAuth: require                          # none(默认) / optional / require
      trustCertFile: "conf/certs/client-ca.crt"    # clientAuth != none 时必填
```

- **块存在即启用**，没有 `enabled` 开关。少一个旋钮的收益是"配置只有一种解释"。
- **没有"配了 TLS 实际跑明文"这条路径**：`certFile`/`keyFile` 缺失、不存在、不可读
  → **启动期**抛 `IllegalStateException`，消息里带**端点标识**（`transportEngines[0]`）、
  **键名**、**绝对路径**。这是 TLS 的红线 —— 静默退回明文等于"以为加密了、其实在传凭据"，
  而端口开着、请求也能回，从外部完全看不出来。
- 证书是 **PEM 两个文件**（证书链 + PKCS#8 私钥）。手上是 PKCS#1
  （`-----BEGIN RSA PRIVATE KEY-----`）时先转：
  `openssl pkcs8 -topk8 -nocrypt -in old.key -out server.key`。
  反过来（keystore → PEM）才是麻烦的那一步，所以配置面选 PEM。

### 十九·二、加密一律默认关闭（2026-10-14 用户拍板，全仓适用）

不写 `tls` 块 = 明文；`clientAuth` 不写 = `none`（**不做** mTLS）；将来 UDP 的 AEAD 同理。
**判据**：默认值必须是"不加密也能跑" —— 否则升级一次部署就会因为"少配一个键"而起不来
（本仓库已经两次踩到"未配置就 NPE"的启动失败，见 §八·8）。

### 十九·三、代码落点（改这块之前先看这张表）

| 位置 | 职责 | 改动时的连带影响 |
|---|---|---|
| `transport/TransportEndpoint` | 一个端点的规格：`label` + `port` + `tls`（**null = 明文**） | 引擎**不再反查配置**；将来 UDP/KCP 的 per-endpoint 参数也放这里 |
| `AbstractTransportEngine(server, sessionManager, logTag, endpoint, alpnProtocols)` | 端点规格是构造参数；TLS 上下文在**构造期**建好 | `TCPNettyEngine` / `WebSocketNettyEngine` 的构造签名、`TransportManager` 的反射与错误消息、`BindAddressTest` |
| `transport/tls/TlsConfig` | `tls` 段的 YAML 形状（在 `transport.tls` 而不是 `config`：按"子系统自己的那一段归子系统"的既有做法） | 新增键 → `config` 包多一条单向依赖；**不必**登记进 `EngineConfigFile`（`tls` 是 `transportEngines` 的嵌套键，归属随顶层键） |
| `transport/tls/TlsContextFactory` | **唯一入口** `createIfEnabled(TlsConfig, label, alpn)`；`null` → `null`（明文）；其余全部启动期失败 | 新增校验就加在这里，别在 initializer 里各写一遍 |
| `transport/tls/TlsPipeline` | `addIfEnabled(channel, context)` = 判空 + `addFirst` | 两条通道共用；位置错了会让明文响应被 HTTP 编解码器处理（= TLS 被绕过） |
| `TcpChannelInitializer` / `WebSocketChannelInitializer` | 在装配子管线时**先**调 `TlsPipeline.addIfEnabled` | 会话仍在建管线时就建（握手是异步的），与改造前明文行为一致 |

ALPN：裸 TCP **不声明**（`TlsContextFactory.NO_ALPN`），`wss` 声明 `http/1.1`
（`ALPN_HTTP_1_1`，且"没匹配上"取 `ACCEPT` —— 不声明 ALPN 的 JDK 客户端也能连）。
放在代码里而不是配置里：它属于**协议**知识，让运维去配只会多一个配错的机会。

### 十九·四、四条"错了不报错"的硬约束

1. **TLS 上下文必须在引擎构造期建好**。`TransportManager` 创建引擎发生在绑端口之前，
   所以证书路径写错时"一个端口都还没绑"就失败了。放到第一次连接时建，表现是
   "服务端起来了、客户端连不上"，而日志里只有一句握手失败。
2. **`SslHandler` 必须在管线最前面**（`addFirst`）。插到 HTTP 编解码器之后时，
   **明文**响应会被 `HttpClientCodec` 解析并交给握手器 —— TLS 就这么被绕过了。
   注意 `addLast` 作为**第一次**调用等价于 `addFirst`（实测踩到：这样注入"缺陷"根本注入不进去）。
3. **mTLS 开了就必须给 `trustCertFile`**。不给 `trustManager` 时 Netty 会用默认信任库，
   那等于"信任一堆与本服务无关的公共 CA" —— 是配置错误，不是宽松一点的默认值。
4. **`tls` 块配在 UDP 端点上 → 启动期失败**（2026-10-19 加）。
   **触发条件**：给 `className` 是 `UdpNettyEngine` 的端点写了 `tls` 段。
   **后果（为什么这条必须失败而不是告警）**：`AbstractTransportEngine` 的构造器会**照常建出**
   `SslContext`（所以证书写错也会报错，看起来一切正常），但
   `NettyDatagramTransportEngine` **从不**把 `SslHandler` 插进管线 —— 这条端点实际跑的是
   **明文**。从外部完全看不出来（端口开着、包也能收发），而部署的人以为它加密了。
   这正是"以为加密了、其实在传凭据"那条红线。
   **做法**：删掉那个 `tls` 块（用防火墙/专线保护，或等 AEAD over KCP 那一层），
   或把端点换成 TCP / WebSocket。
   **守卫**：`TransportEngineSelectionTest.tlsBlockOnAUdpEndpointFailsVisibly`
   （1:1 敏感性验证：删掉那段判断 → 引擎被正常创建，明文端点静默起来）。
   **写这条用例的坑（实测）**：测试样例必须用**真实可用的证书**（`TlsTestFixture.serverCert()`）——
   否则先抛的是 `TlsContextFactory` 的"文件不存在"，即使守卫被删掉用例也会失败，
   判据就失效了（看起来"验证过了"，其实验的是另一条路径）。

### 十九·五、H5（浏览器）的证书故事 —— 配之前必读

- 页面在 HTTPS 下时 `ws://` 会被浏览器的 **mixed-content** 规则拦掉 → **H5 必须 `wss://`**
  （就是 WebSocket 端点 + `tls` 块，管线只多一个 `SslHandler`，其余逐字节相同）。
- **自签证书在浏览器里直接失败**：WebSocket 的证书校验不给"继续访问"的机会。
  所以自签只给**原生客户端 / JDK 客户端 / 压测工具**用；生产必须是
  **受信任 CA 签发、且域名匹配**的证书（域名不匹配同样直接失败）。
- **浏览器不能开原始 UDP** → **KCP 服务不了 H5**。H5 的低延迟通道只有
  WebSocket（TLS）或将来的 WebTransport(HTTP/3 over QUIC)；KCP 的价值在原生端。
- 要把 PEM 装进 JSSE 客户端（例如自测脚本）：
  `keytool -importcert -alias server -file server.crt -keystore trust.p12 -storetype PKCS12 -storepass changeit`。

### 十九·六、测试样例：`transport/tls/TlsTestFixture`

用例期用 `keytool` 现场生成一对自签证书（服务端 CN=localhost + SAN，客户端 CN=test-client），
再把 PKCS12 里的私钥导出成 PKCS#8 PEM —— 也就是配置里那两个键指向的文件。
- **为什么现场生成**：密钥材料进版本库就永久留在历史里；而且"用例的证书过期了"是这类用例
  最常见的失效方式，现场生成可以把有效期写死在代码里（`VALIDITY_DAYS`）。
- **为什么用 keytool**：JDK 没有公开的"签发 X.509"API（`sun.security.x509` 未导出）。
  只借它做"生成密钥对 + 自签证书"这一步，其余都在 Java 里做，所以不依赖 `openssl`、
  也不解析 keytool 的输出文本。
- **客户端为什么用 JSSE `SSLSocket`**：独立实现才能证明"标准 TLS 客户端连得上"，
  也就更接近浏览器 —— Netty-to-Netty 时两边可能共享同一处错误理解，
  "自己和自己握手成功"什么都证明不了。
- **客户端证书自己就是信任锚**（自签），所以 mTLS 用例不必造一条"CA → 签发 → 导入"的链。

### 十九·七、守卫与敏感性验证（1:1，全部实测）

| 用例 | 条数 | 注入的缺陷 | 结果 |
|---|---|---|---|
| `transport/tls/TlsContextFactoryTest` | 10 | `createIfEnabled` 对"配了但没填证书"返回 `null`（静默退回明文） | 6 条失败 |
| 同上 | | `resolveClientAuth("require")` → `NONE` | `clientAuthValuesAreParsed` 失败 |
| `transport/tls/TlsTransportRoundTripTest` | 7 | `TlsPipeline.addIfEnabled` 直接 return（不插 `SslHandler`） | 4 条失败（TLS TCP / `wss` 报 `SSLHandshakeException: Remote host terminated the handshake`、明文客户端反而升级成功、mTLS 正例报错），**明文那条仍通过** |
| 同上 | | `resolveClientAuth("require")` → `NONE` | `mtlsWithoutClientCertificateIsRejected` 失败（本该连不上却拿到了回包） |
| `transport/TransportEngineSelectionTest` | 11 | `TransportManager` 把 `entry.getTls()` 换成 `null`（`tls` 没接线） | `tlsBlockIsWiredIntoTheEngine` 失败 + 上一条 4 条失败 |
| 同上 | 15 | **删掉"`tls` 块 + UDP 端点 → 抛"** 那段判断（2026-10-19） | `tlsBlockOnAUdpEndpointFailsVisibly` 失败（引擎被正常创建，**明文端点静默起来了**） |

### 十九·八、已知边界（别高估）

- **证书不热重载**：`SslContext` 在引擎构造期建一次，换证书要重启（与其它配置一致）。
- **mTLS 只到"信任根"粒度**：没有按客户端证书做鉴权/授权（谁是谁），
  也没有 OCSP / CRL 吊销检查。要做"按证书识别运维机"是另一件事。
- **压测端的 `Factory.insecureClientContext()` 是危险 API**（接受任何证书），
  名字里带 `insecure` 就是为了评审时一眼认出来；只能压自己搭的测试服。
- **UDP 已有"裸 UDP"这一版，KCP 还没有**（见 §二十）：裸 UDP 的会话模型、分帧约定与三个
  实测坑都在那里。KCP 明文 → KCP + AEAD（AES-GCM，connId/nonce 进 AAD、接收端滑动窗口防重放）
  是下一步；密钥先走配置里的 PSK，之后改成"登录成功后在 TLS 通道上下发会话密钥"。
## 二十、UDP（裸 UDP）：会话模型、分帧约定与三个"改错不报错"的点（2026-10-15）

**触发条件**：改 `transport/udp` 包、改 `TransportEndpoint` / `TransportManager` 的端点装配、
或准备在 UDP 上叠 KCP / AEAD。

### 二十·一、配置形状（`transport.yaml` 的一个端点）
```yaml
transportEngines:
  - className: "com.zyd.game.engine.transport.udp.UdpNettyEngine"
    port: 61236
    udp:
      maxDatagramBytes: 1400      # 不写 = 自动 = 4 + engine.yaml 的 tcpInByteNumLimit
      claimTimeoutMS: 5000        # 不写 = 5000；「登录后必须在多久内完成 UDP 认领」
```

- **`udp` 块只对 UDP 端点有意义**：配在 TCP / WebSocket 端点上 → **启动期失败**并指名第几项 +
  两个类名。判据：两个端点的配置形状一模一样（都是 `className` + `port` + 一个可选块），
  静默忽略就是本仓库反复强调的"配了不生效"。
- **`tls` 块只对 TCP / WebSocket 端点有意义**：配在 UDP 端点上 → **启动期失败**（见 §十九·四 第 4 条）。
  **这一条比上一条更危险**：`udp` 块被忽略只是"参数没生效"，而 `tls` 块被忽略是
  "**以为加密、其实明文**"。
- **`tcpServerPort` 在配了 `transportEngines` 之后不生效 → 启动期告警**（2026-10-19 加）。
  判据与做法：`TransportManager.describeUnusedTcpServerPort(...)` 是**纯函数**（返回提示文本或
  `null`），由 `createTransportEngines` 在解析到端点列表后调一次并 `WARN`。
  **为什么只告警不失败**：它可能只是模板/基准配置里的占位值，而"因为一个不生效的键拒绝启动"
  会让升级变成一次事故。**判据一句话**：**会改变行为的东西失败，不会改变行为的东西告警**
  （对照：`tls` 配在 UDP 上会退回明文 → 失败）。
  <br>**与"未知键 → 启动失败"（§三，2026-10-26）的区别**：这里 `tcpServerPort` 是<b>已知键</b>，
  只是被 `transportEngines` 抢了生效权；§三 管的是"这个键根本没人读"。前者是"两个合法配置打架"，
  按上面的判据告警；后者是配置错误，直接失败。
- **`maxDatagramBytes` 小于自动值 → 启动期失败**（点名 `udp.maxDatagramBytes` 与 `tcpInByteNumLimit`）。
  自动值 = `4 + tcpInByteNumLimit`（一个合法最大帧的形状是 `[4字节长度][1字节类型][消息体]`）。
- **自动值跟着 `tcpInByteNumLimit` 走，而随包模板里那个键是 65536** → "自动"等于每次读分配 64KB。
  公网部署应显式配到接近路径 MTU（1200~1400）。这是"不截断"与"不浪费"的取舍，
  校验只挡住"会截断"的那一侧（那侧是静默失败，必须挡）。
- **`claimTimeoutMS` 非正数 → 启动期失败**（点名端点与这个键）：它同时是"认领凭证的有效期"与
  "未认领会话的回收超时"，静默按 5000 跑会让这条安全参数看起来生效了、实际宽了 5 秒。
  **它的读取点是 `TransportManager.createUdpClaimRegistry`（引擎级，取所有 UDP 端点的最小值）** ——
  判据是"凭证活得比未认领会话的窗口更久没有意义"。见 §二十·七。
- **`tls` 块不能配在 UDP 端点上 → 启动期失败**（2026-10-19）：TLS 只在 TCP/WS 上生效
  （`NettyDatagramTransportEngine` 从不插 `SslHandler`），配在这里就是"以为加密、其实明文"。
  详见 §十九·四 第 4 条。
- **嵌套键不登记进 `EngineConfigFile`**：归属随顶层键 `transportEngines` 走（与 `tls` 同一规则），
  所以 `EngineConfigFileTest` 不用改（实测）。

### 二十·二、会话模型（与 TCP 的根本差别）

- **一个对端地址 = 一个会话**，一条 `DatagramChannel` 服务**全部**对端 →
  `UdpSessionManager` 维护 `InetSocketAddress → UdpSessionImpl`（`SessionManager` 那张表按
  `sessionIdKey` 索引，UDP 的入站数据报只带源地址，所以多这一张）。
- **`UdpSessionImpl.closeTransport()` 必须什么都不做**（返回已完成的 future）。真去关 Channel 会把
  同一端点上所有玩家一起断掉，现象是"随机掉线"。
- **会话回收复用 TCP 那套空闲检测**（`session.idleStartTimeS` / `idleKickoutTimeS`），
  没有 UDP 专属配置键：裸 UDP 没有"断开"信号，会话消失只发生在关闭路径上。
- **`onSessionClosed` 必须是条件删除 `remove(key, value)`**：无条件 `remove(key)` 会把同一地址
  刚建好的**新**会话一起删掉（现象：重连后每个数据报都建新会话，会话表里同一地址堆多个）。
- **IP 由构造参数显式传入**，不能走 `ChannelIpHelper`（那是 Channel 的**本地**地址 = 服务器自己），
  否则 IP 白/黑名单与每 IP 限流全部形同虚设，且不报错。
- **复用 `checkSession`**：UDP 的"连接数"= 当前有会话的对端地址数；被拒时丢弃该数据报
  （UDP 没有"拒绝连接"能回给对端）。`openSession` 先占位再检查，被拒就撤回占位 → 不漏计数。

### 二十·三、分帧约定：一个数据报必须落在帧边界上，且**不跨数据报累积**（2026-10-19 改）

一个数据报可以装 1..N 条**完整**帧；`AbstractInboundHandler.dispatchFramesOnly(...)` 返回的
"剩下没能成帧的字节数"就是判据（`0` = 帧对齐，`> 0` = 半截帧）。半截帧 / 长度前缀非法 →
**丢弃这个数据报 + 计数**（`UdpSessionManager.droppedMalformedDatagrams()`），
**不关会话**。

**为什么不能像 TCP 那样等下一个数据报补齐**：裸 UDP 会丢包，丢一个数据报会让之后所有字节错位，
现象是"偶发解析出乱七八糟的消息"而不是报错。所以客户端必须保证"一条消息不跨数据报"。

**为什么"不关会话"是安全要求而不是宽容**（D8，见 §二十·八）：UDP 的会话由**源地址**决定、
源地址**可以伪造** —— 所以"一条坏数据报 → 关会话"就等于**任何人一条包就能踢掉任意在线玩家**。
改成"累积器就是数据报本身"之后，坏字节不跨数据报留存，"丢弃这个数据报"就是完整的处置
（会话没有任何残留状态），于是两条踢人路径同时消失。

**两条入口，一个实现**：`AbstractInboundHandler` 里 `feedAndDispatch`（喂进会话级累积器 →
TCP/WS）与 `dispatchFramesOnly`（wrap 数据报本身 → UDP）都调同一个私有 `dispatchFrames`，
所以"什么算一帧、长度非法怎么判、帧怎么交给处理器"只有一份。

### 二十·四、三个坑（都实测踩到 / 都是"改错不报错"）

1. **接收缓冲必须显式设**（`FixedRecvByteBufAllocator(maxDatagramBytes)`）：
   Netty 的 `DatagramChannel` 默认只收 **2048** 字节，超出部分被内核**静默截断**、Netty 不报错。
   表现不是"报错"，而是"发大消息的对端被当成半截帧**丢弃**"（D8 之前是"被关掉"），
   排查方向会跑到分帧逻辑上去。
2. **`DatagramChannel` 不是 `ServerChannel`**：`ServerBootstrap.bind()` 必然失败。
   所以"怎么绑"抽成 `AbstractTransportEngine#bind(...)` 的两个实现
   （`NettyServerTransportEngine` / `NettyDatagramTransportEngine`），共享 event loop 的
   引用计数仍**只有一份**（在 `AbstractTransportEngine._executeOnce`）。
   UDP 只用 worker 组（没有 accept 阶段），boss 组对它无用。
   **`NettyDatagramTransportEngine` 为什么在 `transport` 包而不是 `transport.udp`**：
   `TransportEventLoopGroups` 是包内可见类型，`transport.udp` 里的子类连类型名都写不出来
   （实测 javac：`在不可访问的类或接口中定义`），所以"怎么绑"这条实现必须留在 `transport` 包。
3. **`closeSessionAsync` 是异步的，"正在关闭"这一段不能把会话交出去**（本轮新踩到，已修）：
   它**立刻**置 `willClose`，但摘表要等会话处理任务的下一轮（**最长 500ms**，
   `SESSION_PROCESS_TASK_SCHEDULER_PERIOD_MS`）。只看 `isClosed()` 的话，对端在这段窗口里
   重发同一个数据报会被交给那条已 `willClose` 的会话 —— **D8 之前**还会喂进那个已经错位的累积器
   （半截帧场景）或喂进已 `release()` 的累积器（`IllegalReferenceCountException`，
   报错指向 Netty 引用计数，看不出是会话表没清理）。**D8 之后**累积器不再跨数据报留存，
   那条"喂进错位累积器"的路径已经不存在，但"把正在关闭的会话交出去"仍然是错的
   （它的 `inByteBuffer` 会在关闭时被 `release()`，喂进去同样是引用计数异常）。
   修法：`UdpSessionManager.isUsable` = `!isClosed() && !isWillClose()`；
   `openSession` 遇到"不可用的占位者"用 `replace(key, expected, new)` **条件替换**
   （无条件 `put` 会踩到别处刚建好的新会话）。

### 二十·五、守卫与敏感性验证（1:1，全部实测）

| 用例 | 条数 | 注入的缺陷 | 结果 |
|---|---|---|---|
| `transport/udp/UdpTransportRoundTripTest` | 9 | 去掉 `FixedRecvByteBufAllocator` | `datagramLargerThan2048BytesIsNotTruncated` 失败（收包超时） |
| 同上 | | `UdpSessionImpl.closeTransport()` → `channel.close()` | `twoDifferentPeersGetTwoSessions` 失败（关一个会话把端点关掉） |
| 同上 | | `isUsable` 去掉 `isWillClose` 一半 | `aSessionThatIsClosingIsNeverHandedOutAgain` 失败（`expected null, but was:<UdpSessionImpl[...]>`） |
| 同上 | | `onSessionClosed` 改无条件 `remove(key)` | 同上最后两条断言失败（`expected same:<sessionId=2> but was:<null>`） |
| `transport/TransportEngineSelectionTest` | +2（共 13） | `TransportManager` 不把 `entry.getUdp()` 传进端点 | `udpMaxDatagramBytesIsWiredIntoTheEngine` 失败（4099 本该被拒却通过） |
| `transport/MultiTransportServeTest` | 1（三条传输共存） | 共享组改成"每引擎一组"（§十八 的注入，本轮未重跑） | 三条 `assertSame` 失败 |
| `transport/udp/UdpTransportRoundTripTest` | 9 | 去掉 `UdpInboundHandler` 里"窥探类型并丢弃认领帧"那段守卫 | `aClaimFrameIsDroppedInsteadOfClosingTheSession` 失败（类型 101 落到处理器表 → 抛 `IllegalRequestTypeException` → 会话被关） |
| 同上 | | `GameServerEngine.completeLogin` 去掉 `session.setValidated()` | `completeLoginValidatesTheSessionAndIssuesAClaimableTicket` 失败 |
| `transport/udp/UdpClaimRegistryTest` | 12 | `Ticket.used` 的 `compareAndSet` 改成"先读再写" | `onlyOneOfManyConcurrentClaimsOfTheSameTokenSucceeds` 失败（多个线程同时读到 false，于是都拿到 `OK`） |
| 同上 | 15 | `claim` 去掉"签发会话还在不在"的判据 | `aTicketWhoseReliableSessionIsGoneIsRejectedWithExpired` 失败（`expected:<EXPIRED> but was:<OK>`） |
| `transport/udp/UdpSessionBindingTest` | 5 | `UdpSessionManager.onReliableSessionClosed` 去掉 `@Subscribe` | `reliableSessionClosingClosesTheBoundUdpSession` 失败（`awaitClosed("绑定它的 UDP 会话")` 超时） |
| 同上 | | `UdpInboundHandler` 里"归属不在 → 丢包 + 关会话"改成 `if (false)` | `businessDatagramIsDroppedWhenTheEventHasNotRunYet` 失败（收到 5 字节心跳响应） |
| 同上 | | `TransportManager.wireClaimLiveness` 不接线 | `aTicketIssuedByAClosedReliableSessionCanNoLongerBeClaimed` 失败（`expected:<2> but was:<0>`） |
| 同上 | | `UdpSessionManager.bindToReliableSession` 去掉"先摘旧键" | `rebindingToANewReliableSessionKeepsTheSessionUsable` 失败 |
| `transport/UdpClaimWiringTest` | 7 | `createUdpClaimRegistry` 改成"总是 new 一个" | `tcpOnlyEngineHasNoClaimRegistry` 失败 |
| 同上 | | `resolveClaimTimeoutMS` 里非正数不再抛（回落默认值） | `nonPositiveClaimTimeoutIsRejectedAtStartup` 失败 |
| `transport/udp/UdpTransportRoundTripTest` | 16 | **D8**：`dispatchFramesOnly` 换回 `feedAndDispatch`（跨数据报累积） | `aPartialDatagramIsDroppedWithoutClosingTheSession` 失败（半截帧吞掉下一个完整帧 → 收包超时） |
| 同上 | | **D8**：再加回"半截帧 → `closeSessionAsync(UDP_PARTIAL_DATAGRAM)`"（= 还原旧实现整对行为） | `forgedBadBytesCannotTakeDownTheVictimSession` 失败（会话被第一条坏包关掉） |
| 同上 | | **D8**：catch 改回 `closeSessionAsync(READ_EXCEPTION)` | `anIllegalLengthPrefixIsDroppedWithoutClosingTheSession` 失败 |
| 同上 | | **D8 的假通过陷阱**：只还原累积器、**不**还原"关会话" | `forgedBadBytes...` **通过**（脏字节恰好拼出一个"合法"帧）—— 所以做这条验证必须还原整对行为 |

**写这类用例的两个硬要求**（本轮踩到，不加就会"假通过"）：

- **必须等异步关闭真正完成**再断言"关掉之后端点还能不能服务"：`closeSessionAsync` 是异步的，
  不等就是"关之前测的"，注入"关会话误关共享 Channel"照样通过。用例里用 `awaitClosed(...)`
  （轮询 `isClosed()`，上限 5s）。
- **客户端要显式绑 `127.0.0.1`**：服务端按数据报的**源地址**索引会话，而通配绑定的 socket
  用 `getLocalSocketAddress()` 拿到的是 `0.0.0.0:port`，与内核按路由选出的源地址不是同一个地址，
  于是按 peer 查会话恒为 `null`（用例会以"第一个数据报必须建出会话"失败）。

### 二十·六、已知边界（别高估）

- **吞吐天花板 = 一个 EventLoop 线程**（2026-10-15 实测，windowbench 的 `--transport=udp`）：
  一条 DatagramChannel 固定绑在**一个** EventLoop 线程上（Netty 的保证），所以一个 UDP 端点的
  全部入站处理与响应写出都在那一个线程里 —— 32 / 64 个对端也挤在同一个线程。
  实测（回环、心跳、载荷 64B、每档 2s 预热 + 10s × 3 次重复）：单连接 22k 往返/秒（p50 40us，
  与 TCP 的 25k / 36us 基本持平）；32 连接 **45.8k 到顶**（p50 700us）；
  64 连接 **不涨反降 44.6k**（p50 1 407us）—— 而 TCP 靠 4 个 worker 线程到 187k。
  **判据**：45k ≈ 187k ÷ 4 个 worker = 47k。**要更高吞吐只能加端点**（多端口；将来可用
  `SO_REUSEPORT` 把多条 DatagramChannel 绑同一端口）。数字与读法只写在 windowbench 的
  `copilot-instructions.md` §十一·二，这里只登记结论。
- **丢包下的行为（实测，见 windowbench 的 `copilot-instructions.md` §十一·三）**：
  串行"一请求一响应"的客户端在 5% 丢包下吞吐会掉**两个数量级**（实测 45 796 → 89 往返/秒）——
  因为无重传 → 每次丢包要**等满客户端的超时**（3s）。**这不是引擎慢**，而是"无重传"在
  串行模型下的必然结果。真实用途（帧同步 / 状态同步）是"不等响应、按帧继续发"，
  所以**评估 UDP 端点的容量必须用那个模型**（见同处 §十一·三）。
- **无可靠性**：不重传、不排序、无拥塞控制，也没有 KCP 那层（可靠有序的帧同步用
  `transport.kcp.KcpNettyEngine`，是另一条独立端点，见 §二十二）。
- **不抗源地址伪造**：会话由源地址决定，伪造源地址可以占会话表（将来加握手/AEAD 才谈得上缓解）。
  **"伪造源地址还能踢掉任意玩家的会话"这条已在 D8 修掉**（2026-10-19，见 §二十·八）：
  UDP 的累积器改成数据报本身，坏数据报只丢它自己、**不关会话**。
  认领落地后又改善了另一件事：伪造者只能占"**未认领**会话"，占不到别人的**身份**
  （§二十·七 / §二十·十）。**仍然存在的是"占会话表"本身** —— 那是无连接本性，
  缓解是短 `claimTimeoutMS` + 连接数上限。
- **被拒绝的对端每个数据报都会重新走一次 `checkSession`**，于是 `NewSessionHandler` 的 WARN
  按数据报频率重复（TCP 上同一个问题表现为"每次重连一条"）。要治就加"带 TTL 且容量有上限"的
  缓存（不能只加 TTL：伪造源地址的洪泛会让表无限增长）。
- **浏览器连不上**：H5 的实时通道只能走 WebSocket（`wss`）；浏览器侧唯一的 UDP 是
  WebTransport/QUIC（未开工）。
- **加密默认关闭**：裸 UDP 是明文；将来的 AEAD over KCP 同样默认关闭（全仓约定）。
- **每个用例起一个引擎约 4 秒**（共享 event loop 组的关闭静默期），与 TCP 侧同价 ——
  不是 UDP 引入的：`BindAddressTest` 里那条单引擎用例同样是 4.4s（实测）。

### 二十·七、会话认领：**D1–D9 全部落地**（2026-10-16 接线，2026-10-19 补完 D8）

**触发条件**：准备让 UDP 承载"用户操作的状态同步 / 帧同步"（可靠操作如充值、任务领取仍走 TCP/WS），
或准备给 UDP 会话做鉴权时。

**设计方案（定稿）在 `game-platform/engine/docs/udp-session-claim.md`** —— 本文只登记结论与现状：

- **缺的不是"验证概念"，而是"置位路径"**：`Session.setValidated()` / `isValidated()` **早就存在**；
  两道防线**已在**——① `CmdPbRequestListener` 拒绝未验证会话的业务请求；
  ② `SessionIdlePolicy` 的 `VALIDATE_TIMEOUT` 自动回收未验证会话。
  唯一的置位点是 admin 通道登录（`AdminMessageHandler:121`），而 UDP 会话是**另一个对象** →
  永远不被置位。所以认领机制只需给 UDP 会话一条安全的置位路径。
- **协议形状（两步）**：可靠通道登录响应里带凭证 → UDP **首包**认领
  （`[4字节长度][UDP_CLAIM=101][1字节版本][16字节 token]` = 正好 22 字节、**独占一个数据报**）；
  应答 `[4][UDP_CLAIM_ACK=102][结果码]` = 6 字节（**必须小于认领帧 → 负放大**）。
- **九条决策**（D1–D9）的结论、证据与理由都在那份文档的 §7；其中 **D8 / D9 是追这份设计时查出的、
  独立于认领的既有问题**，分别登记在 §二十·八 与 §二十一。

**本轮（2026-10-15）已实现的部分**（有代码、有用例、有 1:1 敏感性验证）：

| 已实现 | 位置 | 守它的用例 |
|---|---|---|
| 协议常量 `UDP_CLAIM=101` / `UDP_CLAIM_ACK=102`（内部段，**不进** `EMessageHandler` 那张表） | `MessageTypes` | `UdpClaimRegistryTest.claimFrameShapeIs...` |
| **登录上报**：`ServerContext.completeLogin(SessionIdentifier)` → 置已验证 + 签发凭证（未配 UDP 返回 `null`） | `GameServerEngine.completeLogin` | `UdpTransportRoundTripTest.completeLoginValidates...`、`UdpClaimWiringTest.completeLoginWithout...` |
| **凭证登记表**：16 字节随机、一次性（CAS）、短时效、按签发会话归属、超阈值扫过期 | `UdpClaimRegistry`（新） | `UdpClaimRegistryTest`（12 条） |
| **`udp.claimTimeoutMS`**（默认 5000，非正数启动期失败）；登记表 TTL 取所有 UDP 端点最小值 | `UdpConfig` / `UdpNettyEngine.resolveClaimTimeoutMS` / `TransportManager.createUdpClaimRegistry` | `UdpClaimWiringTest`（7 条） |
| **认领帧守卫**：类型 101/102 的数据报在通用分帧**之前**被识别并丢弃 | `UdpInboundHandler.peekMessageType` | `UdpTransportRoundTripTest`（第一批时的那条已被第二批的"校验与应答"取代） |
| **`ListenCmdPbRequest` 的 javadoc 纠错**（两种签名 + 各自含义） | `engine-api` | 见 §二十一 |

**第二批（2026-10-16）已实现的部分**：

| 已实现 | 位置 | 守它的用例 |
|---|---|---|
| **认领帧/应答帧的字节形状集中在协议层**（`isClaimType` / `isClaimFrame` / `tokenOf` / `versionOf` / `ackFrame` / `resultCode`）；`VERSION=1`、`ACK_FRAME_BYTES=6` | `UdpClaimProtocol`（新，`transport.udp`） | `UdpClaimProtocolTest`（9 条，纯逻辑） |
| **认领的校验与应答**：形状不对 → 丢弃不关会话；版本 != 1 → `BAD_VERSION`（**不消费凭证**）；否则调 `UdpClaimRegistry.claim` → 成功则 `setValidated()` + 记录归属 + 回 `OK`，失败只回结果码 | `UdpInboundHandler.handleClaimDatagram` / `replyClaimResult` | `UdpTransportRoundTripTest`（6 条：成功 / `BAD_TOKEN` / `ALREADY_USED` / `BAD_VERSION` / 形状不对 / 未认领被丢） |
| **未认领会话的业务消息整包丢弃**（不喂累积器、不进 actor、**不回应答**、**不关会话**）+ 计数（`droppedUnclaimedDatagrams()`）+ 每会话只打第一条 WARN | `UdpInboundHandler.channelRead0` / `UdpSessionManager.recordDroppedUnclaimedDatagram` / `UdpSessionImpl.markUnclaimedDropReported` | `UdpTransportRoundTripTest.businessDatagramOnAnUnclaimedSessionIsDropped` |
| **归属记在会话上**（D5 的输入）：`UdpSessionImpl.claimedReliableSession`（**会话对象本身**，不是 id）+ 访问器 | `UdpSessionImpl` | 同上（成功那条断言归属 = 签发凭证的那条会话） |
| **D4：未认领会话按 `udp.claimTimeoutMS` 回收**，且**逐端点生效**（同引擎的 TCP 仍按 `session.validateTimeoutMS`） | `SessionManager.validateTimeoutMS()`（新钩子）/ `UdpSessionManager` 覆写 / `UdpNettyEngine` 构造传值 | `UdpUnclaimedSessionReclaimTest`（2 条：回收 + 已认领不被回收） |

**第三批（2026-10-16，D5）已实现的部分**（详细机制与理由见 **§二十·十**）：

| 已实现 | 位置 | 守它的用例 |
|---|---|---|
| **签发会话关闭 → 票失效**：`claim` 现判"签发它的会话还在不在"，不在了回 `EXPIRED` 并摘表 | `UdpClaimRegistry.claim` / `setReliableSessionLiveness` | `UdpClaimRegistryTest`（3 条新增）+ `UdpSessionBindingTest.aTicketIssuedByAClosedReliableSessionCanNoLongerBeClaimed` |
| **判据注入**（唯一一处接线）：`getSession(identifier) != null` | `TransportManager.wireClaimLiveness` | 同上（不接线 → 认领成功，用例失败） |
| **事件路径**：订阅 `SessionCloseEvent` → 连带关掉绑定它的 UDP 会话（`RELIABLE_SESSION_CLOSED`） | `UdpSessionManager.onReliableSessionClosed`（`@Subscribe`，在 `_executeOnce` 里注册） | `UdpSessionBindingTest.reliableSessionClosingClosesTheBoundUdpSession` |
| **使用前校验**（不变量兜底）：已认领会话的业务数据报先查归属还在不在 → 丢包 + 计数（`droppedOrphanedDatagrams()`）+ 关会话 | `UdpInboundHandler.isReliableSessionAlive` | `UdpSessionBindingTest.businessDatagramIsDroppedWhenTheEventHasNotRunYet` |
| **反向索引**（可靠会话 id → 本端点的 UDP 会话）+ 改绑时先摘旧键 + `onSessionClosed` 清索引 | `UdpSessionManager` | `UdpSessionBindingTest`（改绑那条 + 不做反向那条） |
| **新的关闭原因** `RELIABLE_SESSION_CLOSED` | `SessionCloseReason`（engine-api） | 上面两条（日志/事件里能看出"为什么关"） |

**"未认领会话只放行认领帧"这条规则是严格的（连心跳也丢）**，这是刻意的：认领是 UDP 的
**唯一入口**，一个规则无例外。理由：若放行心跳，"忘了认领"的失败模式会变成
"**心跳正常、业务全被丢**"—— 那比"什么都不通"难查得多。
**代价是实的**：所有"用 UDP 但没认领"的代码（基准 + 三处用例）都必须同批改成认领。

**原"还没做"的两项均已闭环**（2026-10-26 核对代码后改）：
① ~~D8 的累积器改造~~ ✅ **已完成（2026-10-19，见 §二十·八）**；
② ~~**D7 的另一半**：`--engine=external` 的 UDP 基准需要 `--claim-port`~~ ✅ **已实现**
（`RunOwnEngineBaseline` 对 udp/kcp + `EXTERNAL` 且未给端口直接抛参数错误并点名 `--claim-port`，
`RunOwnEngineBaselineOptionsTest` 里 udp / kcp 各 1 条守住）。

**D5 带来的连带约束（改测试/工具前必读）**：票必须绑到引擎里**真实存在**的会话上 ——
"编造一个 `SessionIdentifier` 去领票"现在会拿到 `EXPIRED`（登记表会拿绑定去问
"这条可靠会话还在不在"），就算硬写进去，那条 UDP 会话的**第一个业务数据报**也会被丢弃并关掉。
windowbench 的 `client/UdpTransportTest.claim(...)` 已改成"先发一个形状不完整的数据报把服务端
会话建出来、拿它的句柄去领票"（见 windowbench 文档 §十一·二·一）。

### 二十·八、**伪造源地址可以踢掉任意玩家的 UDP 会话**（2026-10-15 新发现，**已于 2026-10-19 修掉**）

**触发条件**：UDP 端点对外服务、且攻击者能伪造源地址（UDP 不需要握手，**离路伪造就够**，
不用看到任何响应）。

**两条路径都能被触发**：

| # | 路径 | 位置 |
|---|---|---|
| ① | 伪造源地址发一个**帧长非法**的数据报 → `IllegalInByteNumException` → catch 里关会话 | `AbstractInboundHandler:142` 抛 → `UdpInboundHandler:75` |
| ② | 伪造源地址发任意数据报 → **污染受害者的累积器** → 受害者**下一个合法**数据报变成"半截帧" → 关会话 | `AbstractInboundHandler:137` → `UdpInboundHandler:83` |

**后果**：一条坏数据报（或几个字节）就能把任意在线玩家的 UDP 会话踢掉，而受害者与攻击者
都看不到明显异常。**认领机制不缓解这一条**（它发生在认领之前/之外）。

**✅ 已修（2026-10-19，D8 选项 ②）**：**UDP 的"累积器"就是数据报本身** ——
`AbstractInboundHandler.dispatchFramesOnly` 用 `new MyByteBuffer(packet.content())` 零拷贝 wrap，
**不跨数据报累积**；半截帧与长度前缀非法一律**丢弃这个数据报 + 计数**（`droppedMalformedDatagrams()`），
**不关会话**。理由：既然已经拍板"一个数据报必须落在帧边界上"，那么**用跨数据报的持久累积器
本身就是矛盾**。

改后的事实（实测）：
- **路径 ② 不可能发生**：字节不跨数据报留存 → 污染无从谈起；
- **路径 ① 不再关会话**：catch 里只计数（`UdpInboundHandler` 的 catch 分支），
  于是"一条坏包踢人"的两条路径都消失；
- **一处结构性收益**：`feedAndDispatch` 拆成"喂字节"+"切帧派发"，而**切帧派发仍只有一份实现**
  （私有 `dispatchFrames`，TCP/WS 与 UDP 共用）；
- **代价（必须知道）**：`SessionCloseReason.UDP_PARTIAL_DATAGRAM` **不再由引擎产生**
  （常量保留：它是契约层取值，且将来叠 KCP 后仍可能需要单独区分）。
  排查"为什么某条消息没被处理"要看 `droppedMalformedDatagrams()` 计数，而不是找关闭日志。

**敏感性验证（1:1，实测）**：
- `dispatchFramesOnly` 换回 `feedAndDispatch` → `aPartialDatagramIsDroppedWithoutClosingTheSession`
  失败（半截帧吞掉了下一个完整帧）；
- 再把半截帧分支改回 `closeSessionAsync(..., UDP_PARTIAL_DATAGRAM, 0)`（= 还原旧实现的整对行为）
  → `forgedBadBytesCannotTakeDownTheVictimSession` 也失败；
- catch 改回 `closeSessionAsync(..., READ_EXCEPTION, 0)` →
  `anIllegalLengthPrefixIsDroppedWithoutClosingTheSession` 失败。
- **坑（实测）**：只还原累积器、不还原"关会话"时，`forgedBadBytes...` **会通过** ——
  脏字节恰好拼出了一个"看起来合法"的帧，ping 处理器照常回包。也就是说污染的危害不是
  "一定没响应"，而是**响应来自错误的数据**（比没响应难查得多）。
  **所以做敏感性验证时必须还原"整对行为"，并且不要用"有没有回包"当唯一判据**。

**备选（最小改动，未采用）**：未认领会话的入站问题一律"丢弃 + 计数，不关会话"；
已认领会话保留关会话但加"窗口内累计 N 次"阈值 —— 缺点是已认领会话仍留一条可被伪造触发的
关会话路径。

### 二十·九、认领落地后要改的口径

- 本文 §二十·六 的"不抗源地址伪造"已经改成指向 §二十·八 的准确说法；**认领的校验已于
  2026-10-16 接线**，所以这里补上那句话：**伪造者只能占"未认领"会话，占不到别人的身份** ——
  没有有效 token 的 UDP 会话过不了业务防线（连心跳都被整包丢弃），
  而 `ALREADY_USED` / `BAD_VERSION` 明确拒绝意味着**重放与版本降级都不成立**。
  **D5 之后还多一条**：**伪造者拿不到"别人的身份"这条不变量现在有兜底** ——
  即使它在"可靠通道已断"的窗口里认领成功，那条会话的第一个业务数据报就会被丢并关掉
  （§二十·十）。**D8（2026-10-19）之后"踢人"路径也消失了**：坏数据报只丢它自己
  （§二十·八）。**但"伪造源地址占用未认领会话表"仍然存在**（那是 UDP 的无连接本性，
  缓解是短 `claimTimeoutMS` + 连接数上限，不是"彻底防住"）。
- **"窃听 / 篡改业务消息"仍然要 AEAD**（认领**不替代**加密，两者叠加）。

### 二十·十、可靠会话 ↔ UDP 会话的绑定与"使用前校验"（D5，2026-10-16 已落地）

**触发条件**：改"UDP 会话归属"相关的任何一行（`UdpSessionManager` 的绑定/订阅、
`UdpInboundHandler` 的入站分支、`UdpClaimRegistry` 的 `claim`、`TransportManager` 的启动接线），
或者要给 UDP 会话加"另一条通道的依赖"。

**要守的不变量**：**可靠通道（TCP/WS）一断，它对应的 UDP 会话就不能再通过业务消息**。
UDP 没有自己的登录 —— 可靠通道才是玩家的**身份来源**。

**两层，缺一不可**（判据：事件走 `SessionRequestLane.submitDroppable`，注释写着
"会话事件可重算，**关服时允许丢弃**"）：

| 层 | 落点 | 作用 | 缺了会怎样 |
|---|---|---|---|
| **事件**（加速） | `UdpSessionManager.onReliableSessionClosed`（`@Subscribe`，在 `_executeOnce` 里 `registerByReflection` 注册） | O(1) 找到绑定它的 UDP 会话并 `closeSessionAsync(..., RELIABLE_SESSION_CLOSED)` | 离线玩家的 UDP 会话一直占着，直到空闲踢出或它下次发数据报（**资源问题，不是漏洞**） |
| **使用前校验**（不变量） | `UdpInboundHandler.isReliableSessionAlive`（每个**已认领**会话的业务数据报都查一次） | 归属不在 → **丢包 + 计数 + 关会话** | **fail-open**：玩家已离线、UDP 会话仍能发业务消息 |

**判据与落点（改之前先看这几条）**：

- **"还在不在" = `TransportManager.getSession(identifier) != null`**（会话表是唯一真相；
  它顺带做 `identifierEquals`（id **加**注册时间）→ 会话 id 被回收重用不会被误判成"还活着"）。
  **绑定里存的是会话对象**（`UdpSessionImpl.claimedReliableSession`）而不是 id —— 只存 id
  就构造不出一个能匹配上的标识符。
- **`claim` 现判"签发它的会话还在不在"**（`UdpClaimRegistry.setReliableSessionLiveness`，
  判据由 `TransportManager.wireClaimLiveness` 注入）：不在了回 `EXPIRED` 并摘票。
  **为什么不用"事件里作废票"**（原计划）：事件会丢；而且按"事件里删掉票"做，客户端看到的是
  `BAD_TOKEN`（那个码的语义是"客户端实现有 bug"），会把客户端带偏。**代价**：判据忘了注入
  = 检查静默消失（fail-open），所以注入点只有一处、并由 `UdpSessionBindingTest` 守住。
- **反向索引**（`UdpSessionManager.sessionByReliableSessionKey`）是**按 id** 的，
  所以"同一条可靠会话在同一端点上认领了多条 UDP 会话"时只保留最近绑定的那条 ——
  事件这条加速路径会漏掉其余几条，**不变量不受影响**（使用前校验会拦截）。
  改绑（重新认领到新的可靠会话）时必须**先摘旧键**，否则旧会话关闭会把正在服务的会话误关。
- **不做反向**：UDP 会话消失（空闲踢出 / 半截帧 / 换端口）不影响可靠会话 —— 玩家不该因此掉线。
- **关闭要幂等**：会话可能已经被别的路径关掉（空闲踢出 / 使用前校验），所以事件处理里先
  `isUsable(...)` 过滤 —— 不去依赖 `closeSessionAsync` 内部"已经是 willClose 就早退"那条实现细节
  （那是另一层的保证）。
- **对使用方的要求（容易被忽略）**：**签发凭证的那条可靠通道必须活到 UDP 会话结束**。
  它不再是"登录完就可以关"的一次性动作 —— 每个已认领的业务数据报都会现查归属。
  基准工具因此把登录用的 `TcpLink` 交给 `UdpLink` 持有（见 windowbench 文档 §十一·二·一）；
  "登录完就关"的实测代价是 29 653 → **998 往返/秒**。

**用例与怎么测"事件被丢"这件事**（`transport/udp/UdpSessionBindingTest`，5 条）：

- 拓扑是**两个 UDP 端点**：一个演可靠通道、一个演实时通道。**为什么不用 TCP**：
  测试树里拿不到 TCP 会话的句柄（`TcpSessionManager` 没有"按对端地址查会话"这样的方法）。
  用两个端点反而更严格 —— 绑定**跨引擎**，"按标识符跨引擎查会话"这条路真的被走到了。
- **复现"事件还没跑"**：会话事件与消息走**同一条 actor 通道**（`SessionRequestLane` 用的就是
  `sessionIdKey`），所以先往可靠会话的通道上塞一个阻塞任务、再关它 ——
  会话正常关闭并摘表，而事件排在阻塞任务后面。**阻塞任务必须在 `finally` 里放行**
  （那条通道是进程级的，留着会阻塞后续用例）；断言前再用 `awaitLaneBarrier` 等一个同通道的
  屏障任务，确保"事件已经处理过"（否则断言会跑在事件之前 → 缺陷测不出来，
  这一条是实测踩到的：第一版没加屏障，注入"不摘旧键"竟然通过）。

**敏感性验证（1:1，全部实测）**：见 §二十·五 的四行（去掉订阅 / 去掉使用前校验 /
不接线判据 / 去掉"先摘旧键"），以及 §七 的 `UdpClaimRegistryTest` 那一行。

**连带约束（改测试或压测工具前必读）**：票必须绑到**真实存在**的会话上 ——
编造标识符领票会拿 `EXPIRED`。windowbench 的 `client/UdpTransportTest.claim(...)`
已改成"先建服务端会话、拿它的句柄去领票"。

**第二条连带约束（2026-10-19 实测踩到，代价是整轮基准数字失真）**：**签发凭证的那条可靠通道
必须活到 UDP 会话结束**。它不再是"登录完就可以关"的一次性动作 —— 使用前校验会在
**每个已认领的业务数据报**上现查归属，所以登录后立刻关 TCP 的后果是"第一条业务包就被判
归属已不在"（丢包 + 关会话），而客户端只看到超时。
实测：UDP 基准从 29 653 掉到 **998 往返/秒**、`失败=2`（每连接一次）；
引擎日志的判据是 `认领它的可靠会话 sessionId=N 已经不在`。
修法与完整命令见 `game-platform/windowbench/copilot-instructions.md` §十一·二·一。

---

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
`game-platform/windowbench/docs/04-own-engine-baseline.md` 十一·二·四。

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
> 完整数据与三组证据见 `game-platform/windowbench/docs/04-own-engine-baseline.md` 十一·二·六。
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
> `game-platform/windowbench/docs/04-own-engine-baseline.md` 十一·二·五。一句话结论：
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
### 二十二·七、AEAD over KCP（2026-10-17，默认关闭）

**配置**：`transportEngines[].kcp.aead`（`key` = 32 字节 hex / 64 字符，`keyId` 默认 1）。
不写 = 明文。**写了就必须生效**：缺 key / hex 非法 / 长度错 / keyId 非正数 → 启动期失败并点名
`kcp.aead.key` —— 与 TLS 同一条红线（绝不静默退回明文）。

**实现**：`transport/kcp/KcpAead.java`（AES-256-GCM，JDK 自带）。

- **加密在“数据报”层**，不是消息层：KCP 的 ACK/重传/窗口都按分段算，若先解密才能确认，
  传输层与业务层就耦合了。加密/解密对 KCP 完全透明，所以明文与加密的可靠性行为一致
  （这是“两种模式可对比”的前提）。
- **线上格式**：`[1字节版本][4字节keyId][12字节nonce][密文][16字节tag]`，
  AAD = 版本 + keyId + nonce。**conv 在密文里**：先按 keyId 选钥匙、解密，再按明文里的 conv
  找会话 —— 将来换成每会话密钥时格式不用改。
- **nonce 唯一性是 GCM 的红线**：每条会话一个 `Outbound` = 8 字节随机前缀 + 4 字节递增计数器
  （2^32 个数据报，耗尽换前缀）。**不要**改成“每包 SecureRandom”（热路径熵读取比 AES-NI 还贵）。
- **重放不做窗口**：KCP 自己按 sn 去重/丢旧包；身份与一次性边界由认领凭证负责。
- **MTU 预算**：每个数据报多 33 字节，所以启用 AEAD 时 `kcp.mtu <= 1467`
  （`mtu + 33 <= 1500`）——越界启动期失败。接收缓冲也按 `mtu + 33` 设
  （少算它 = 每个加密数据报都被内核截断，Netty 不报错）。

**计数（排查“加密配错了”的唯一线索）**：`KcpSessionManager.droppedUndecryptableDatagrams()`。
它与 `droppedMalformedMessages` **分开**：后者是客户端组包问题，前者几乎只有三种原因
（密钥/keyId 不一致、明文客户端连了加密端点、有人在乱发）。合成一个数会让“加密配错”
表现成“网络坏了”。解不开时**还找不到会话**（conv 在密文里），所以 WARN 按端点限流。

**实测（2026-10-17，回环，4 连接，3 次重复取中位）**：

| 场景 | 吞吐中位 | p50 | p99 | 失败 |
|---|---|---|---|---|
| KCP 明文 | **18 540 往返/秒**（极差 16 713~19 207） | 195~206us | 479~671us | 0 |
| KCP + AEAD | **15 949 往返/秒**（极差 13 573~16 942） | 221~247us | 511~959us | 0 |

**读法**：加密的代价约 **14% 吞吐 + 25~40us p50**（AES-GCM + 一次复制 + 33 字节）。
broadcast + 10% 丢包、加密后仍是 **200 帧/秒、0 丢帧、p99 34.8ms**（与明文 43ms 同量级，
差异在单次运行的极差内）。**结论：AEAD 没有改变 KCP 的可靠性行为，只加了固定成本。**

**踩过的坑（已修，重要）**：**客户端也必须有 KCP 时钟**。第一版压测端在等响应时一直阻塞在
`socket.receive(整个 timeout)`，KCP 的 `update` 只在“收到包/发帧”时调用 —— 于是**丢掉的请求
永远不会重传**，一次丢包就变成“整条连接超时”。AEAD 的“篡改一个数据报”用例把它暴露出来
（服务端丢弃篡改包，客户端不重传 → 5 秒超时）。修法：等待期间用短超时（10ms）轮询并调用
`update + flush`；只有**总截止时间**到了才算超时。这条同样适用于任何 KCP 客户端。
### 二十二·八、每会话密钥（`kcp.aead.perSessionKeys`，2026-10-17）

**配置**：`kcp.aead.perSessionKeys: true`（**必须同时配 `key`** —— PSK 是派生的根）。
默认 `false` = 所有会话共用 PSK。

**算法（两端必须逐字节一致，改它等于改协议）**：
```
PRK   = HMAC-SHA256(PSK, 登录凭证 16 字节)
OKM   = HMAC-SHA256(PRK, "kcp-aead-v1" || 0x01)      // 32 字节会话密钥
keyId = 前 4 字节(HMAC-SHA256(PRK, "keyid:" + n)) & 0x7FFFFFFF
        取第一个非 0 且不等于 PSK keyId 的值
```
实现：`transport/kcp/KcpSessionKeys.java`；服务端登记表：`KcpSessionKeyRegistry`（引擎级）。

**生命周期**：
- 业务登录（`completeLogin`）签发 16 字节凭证时，服务端顺带派生并登记密钥
  （`TransportManager.getKcpSessionKeyRegistry()`，多个端点不同 PSK 时一条凭证派生多把）；
- 客户端用同一张凭证 + 同一个 PSK 算出同一把钥匙（压测端/将来 SDK 都调 `KcpSessionKeys.derive`）；
- **可靠会话关闭**时由 `KcpSessionManager.onReliableSessionClosed` 摘掉（与认领凭证同一时点）；
  兜底：容量 10 万条（满了淘汰最老）、最大存活 24 小时（事件丢了也不会只增不减）。

**keyId 冲突**：keyId 是派生的 31 位值，10 万会话按生日问题约有 2 次冲突。
**不能覆盖**：同一个 keyId 允许挂多条密钥，入站路径逐个尝试解密；出站用“解开入站数据报的那把钥匙”
（`KcpSessionImpl.setAeadKey`），所以不会用错钥匙。

**安全边界（别高估）**：
- PSK 仍是根：客户端必须持有它才能派生。它是“PSK 的加固版”，不是“完全不用 PSK”。
- 凭证走可靠通道：**TLS 下凭证不可窥探**；明文 TCP 下凭证可能被旁观，但旁观者仍需 PSK 才能派生。
- PSK 保留为兜底（未登录前的首包、老客户端），所以开启每会话密钥是**向后兼容**的。

**测试**：`KcpSessionKeysTest`（6：两端一致 / 不同凭证 / 不同 PSK / keyId 不等于 PSK / 长度错 / 确定性）、
`KcpPerSessionKeyTransportRoundTripTest`（3：登录派生 → 认领 + 心跳走会话密钥；可靠会话关闭 → 密钥被摘；
错误派生密钥 → 无响应且计数增长）。

**客户端切换密钥的坑（实测）**：切钥匙前要把**用旧钥匙加密的在途数据报**收干净
（测试里的 `drainPending`）。否则旧钥匙的 KCP ACK 会在切钥匙后被当成“解不开”的数据报。
真实客户端要么先排空，要么在过渡期同时接受新旧两把钥匙。

**怎么确认它在生效（别只看配置）**：这条开关的数据路径与全局 PSK **完全相同**（同一把 AES-GCM、
同一份线上格式、同样的 33 字节开销），所以**吞吐上看不出差别** —— 只能靠两处证据：
- 启动日志：`<KcpNettyEngine> KCP 按需推进已启用（… 加密=AEAD/AES-256-GCM（keyId=7，每会话密钥：
  PSK 只作 HKDF 的根，业务数据报用登录时派生的那把））`；配了但没写 `perSessionKeys` 时是
  `全局 PSK`。**少了这半句就分不清这一轮用的是哪种口径**（2026-10-19 补上）。
- 压测端：`--kcp-aead-per-session=true`（必须与 `--kcp-aead-key` 一起用），
  留底目录与历史表写成 `kcp+aead-session`，`engine-config/transport.yaml` 里有
  `perSessionKeys: true` —— 三处都能自证。
- **实测（2026-10-19，回环，4 连接 × 5s，repeat=1，两次）**：**16 188 / 15 585 往返/秒**
  （p50 215~219us、p99 607~639us）、失败 0、认领 4/4 成功 —— 与全局 PSK 的 15 949（3 次中位）
  在同一档，符合“只换了钥匙、没换路径”。
  认领能成功本身就是证据：客户端从登录凭证派生出钥匙后才发第一个数据报，
  而服务端只有登记过派生钥匙才解得开（派生 keyId ≠ PSK keyId，用 PSK 解会直接失败）。
### 二十二·九、一个数据报里装几个分段（2026-10-23 实测：决定「`KcpOutput` 合并」这条待办的前提）

**为什么量它**：交接文件里登记过一条待办「`KcpOutput` 从『每段一次』改成『按包缓冲』，直接抬高
单线程上限」，但同一份文件里也记着**两次合批实验都是负收益**（单端点推送 61k → 37k → 55k 帧/秒）。
在动手改之前必须先回答一个事实问题：**现在每个数据报到底装了几段？**

**怎么量的**：`com.zyd.game.engine.transport.kcp.tools.KcpDatagramPackingReport`（engine 测试树，
只读测量、不改生产代码）。它起真实引擎，在客户端侧按 KCP 头（24 字节）逐段解析**服务端→客户端**的
每个数据报，统计「数据报数 / 分段数 / PUSH 与 ACK 的构成」。参数取引擎默认（`mtu=1400` /
`interval=10` / `fastResend=2` / `nc=1` / `wnd=128/128`），报文是 5 字节心跳帧。
留底：`game-platform/windowbench/results/2026-10-23_124639-kcp-datagram-packing/`。

| 场景 | 消息数 | 数据报 | 分段 | PUSH | ACK | 数据报/消息 | 平均段/报 |
|---|---|---|---|---|---|---|---|
| A 引擎 pingpong 串行（一次一条、等响应） | 200 | **400** | 400 | 200 | 200 | **2.00** | 1.00 |
| B 引擎突发 50 条（不等响应） | 50 | **100** | 100 | 50 | 50 | **2.00** | 1.00 |
| C 裸 KCP：10 条消息**一次 flush** | 10 | 1 | **10** | 10 | 0 | 0.10 | 10.00 |
| D 裸 KCP：收 10 报后**只 flush 一次** | 10 | 1 | **10** | 0 | 10 | 0.10 | 10.00 |

**读法（这条比数字重要）**：

1. **（2026-10-23 改前）现状是「一个数据报一个分段」**，但原因**不是** `KcpOutput` 按段回调 —— `Kcp.flush()`
   本来就会把待发的分段攒到 `mtu` 再回调。真正的原因是**每个 flush 时只有一条待发消息**：
   引擎的 `writeOutByteBuf` 每条消息投递一个「send + flush」任务，所以攒不到东西。
   **这张表是改前的口径**；改后见下面第 3 条（A/B 变成 1.00 报/消息、2 段/报）。
2. **（改前）请求-响应是 2 个数据报，不是 1 个**：`KcpInboundHandler` 在 `input` 之后**立刻 flush**
   （把 ACK 单独发出去），业务响应随后在自己的任务里再 flush 一次。A/B 的 400/100 就是这么来的
   —— 每个数据报恰好 1 段，PUSH 与 ACK **完全没有搭同一班车**。
3. **协议层完全能合并**：C/D 证明「10 条消息 / 10 个 ACK」可以装进**一个**数据报
   （`mtu=1400`、5 字节消息时理论上限约 48 段；压测端 64B 帧约 15 段）。
   所以「合并能省 syscall」这句话在协议层是成立的，**缺的是让多条消息在同一个 flush 里碰头**。

**对那条待办的影响**：

- 「把 `KcpOutput` 改成按包缓冲」**单独做没有收益** —— 它已经是按包回调，问题在调用时机；
- 想真正合并，只能让**同一会话的多条消息落在同一次 flush**（跨消息攒），而这正是
  §0.33 / §0.34 两次实测**负收益**的做法（入站读与出站在同一条 EventLoop 上，长任务读不到 ACK
  → 对端判定丢包 → 重传放大）；
- **已落地（2026-10-23）的低风险变体**：**入站产生的 ACK 不再立刻 flush**，搭下一次出站的班车
  （业务响应或 10ms 定时器）。实测 **2.00 报/消息 → 1.00 报/消息**（每报 2 段：PUSH + ACK），
  即每个请求-响应在服务端少一个数据报（约 52 字节线上开销 + 一次 syscall）。
  **吞吐测不出差异**：4 连接 × 5s × 3 次重复，延后 **22 242** / 立刻 **21 845** 往返/秒，
  差异在重复极差（±5%~19%）内；`--in-flight=16` 同档（22 284 vs 21 420）。
  代价是纯 ACK 场景确认最多晚一个 `kcp.interval`（默认 10ms；RTO 最小值 100ms，留有余量）。
  **退回原行为**：`-Dcom.zyd.game.engine.kcp.flushAfterInput=true`（开关只影响 ACK 何时出门，
  不改协议语义）。留底：`platform-results/2026-10-23_124639-kcp-datagram-packing/`
  （`packing.tsv` / `packing-defer.tsv` / `ack-piggyback-comparison.tsv`）。

**复现**：

```powershell
$env:JAVA_HOME='<user-home>\.jdks\ms-25.0.4.1'; $env:PATH="$env:JAVA_HOME\bin;$env:PATH"
cd <repo>\platform
mvn -B -o -pl engine test-compile
mvn -B -o -q -pl engine dependency:build-classpath "-Dmdep.outputFile=$env:TEMP\engine-cp.txt" "-Dmdep.includeScope=test"
$java = Join-Path $env:JAVA_HOME 'bin\java.exe'
$deps = (Get-Content $env:TEMP\engine-cp.txt -Raw).Trim()
& $java '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp "engine\target\test-classes;engine\target\classes;$deps" `
  com.zyd.game.engine.transport.kcp.tools.KcpDatagramPackingReport '--pingpong=200' '--burst=50'
```

**前提与失效条件**：数字来自 Windows + NIO 回环（`epoll=false`）。本次量的是「数据报里装几段」，
与 epoll/NIO 无关；但**如果将来改了 flush 时机**，这张表必须重跑 —— 它正是「改动有没有生效」的判据。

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