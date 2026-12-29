# engine 文档 §十九：传输加密（TLS）

> **来源（2026-12-29 重组）**：原 `engine/docs/03-config-and-transport.md` §十九，正文原样迁移，小节号沿用。
> 入口与目录见 `engine/docs/03-config-and-transport.md`；跨文件引用仍按原小节号在入口目录里定位。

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
