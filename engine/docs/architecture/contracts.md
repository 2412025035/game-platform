# engine 文档 §十五、§二十一：engine-api 契约层与扩展监听器签名防线

> **来源（2026-12-29 重组）**：原 `engine/docs/02-architecture.md` §十五、§二十一，正文原样迁移，小节号沿用。
> 入口与目录见 `engine/docs/02-architecture.md`。

## 十五、`engine-api` 契约层：拆法、判据与边界（2026-10-13，R1 Stage 1 + Stage 2）

**触发条件**：往 `engine-api` 加类 / 改契约层的公开签名 / 判断"这个类该在哪个模块"。

**为什么要拆**：过去"只想写一个业务扩展"也必须依赖整个运行时（Netty 传输、HTTP 编解码、
YAML 配置解析）。拆出契约层后，扩展编译期只需要 `engine-api`。

**两个模块**：

| 模块 | 模块名 | 内容 |
|---|---|---|
| `engine-api` | `com.zyd.game.engine.api` | 契约：`ServerContext`、`Command`/`LifecycleStage`、`Extension` 基类与注解、处理器抽象、会话抽象与事件、观察者接口、消息模型与两个线格式轴、事件总线、日志出口、异常、字节缓冲、常量 |
| `engine` | `com.zyd.game.engine` | 组合根与全部实现：`GameServerEngine`、配置读取、传输（Netty）、会话实现、请求泳道（actor）、处理器工厂与具体处理器、扩展管理器与分发器、消息编解码实现 |

**依赖方向**：`engine --requires transitive--> engine-api`（单向）。
契约层**不得**依赖运行时 —— 这是拆模块的核心不变量。

**边界判据（改任一侧前必读）**：一个类能不能进 api，只看一条 ——
**它是否引用引擎运行时**（`GameServerEngine` / `SessionImpl` / `TransportManager` / `EngineConfig` ...）。
引用了就不行；需要"服务器上下文"时用 `api.ServerContext`（由 `GameServerEngine` 实现）。

**`ServerContext` 是窄面**（方法集由"消费方真正需要什么"倒推）：
`sendCmdPbResponse(...)` / `sendResponse(...)` / `enableXtPBResponseWithSeq()` /
`registerXtListeners(Object)` / `eventBuses()` / `sessionRequestExecutor()`。
**刻意不放**：`getConfig()` / `getTransportManager()` / `shutdown()` 等 —— 需要时再加，不加"可能有用"的。
`SessionRequestExecutor` 是把"按会话串行投递"从 actor 里抽象出来（否则契约层要依赖 `actor` 模块）。

**关键取舍（与计划的偏差，都是被事实逼出来的）**：
1. **`Command` + `LifecycleStage` 必须进 api**：`Extension extends Command`，
   否则消费方编译扩展时看不到父类。
2. **`MsgSeqGenerator` 必须进 api**：`Session.setRqstSeqGenerator(MsgSeqGenerator)` 是 `Session`
   的公开签名，`Session` 要搬它就得一起搬（默认实现 `DefaultMsgSeqGenerator` 留运行时）。
3. **`ISessionManager` 留运行时**：它的方法签名直接出现 `SessionImpl`（Netty 实现），
   属于运行时内部接口，不是契约。
4. **`ServerObserver` 的四个钩子从 `protected` 放宽到 `public`**：调用方
   `ServerObserverManager` 与本类不同包，`protected` 对它不可见。子类覆写时也必须写 `public`。
5. **`AdminRequest` 构造器 `protected`、`AdminResponse` 构造器 `public`**：实现类
   （`AdminRequest_PB` / `AdminMessageCreator`）搬到了另一个模块。
6. **`api` 新增一个自有模块依赖**：`com.zyd.game:proto`（`ServerContext` 签名里的 `Message`、
   `CmdPayloadFormat` / `CmdPbRequest` 里的 `ProtobufMessage`）。
   这是"消息模型本身就是 protobuf 的"这一既成事实的延续，不是遗漏。
   （2026-10-26 之前这里写的是两个第三方依赖 `message.api` / `protobuf3.wrapper`：
   那两个构件没有声明许可证、且只发布在私有仓库，已由自有模块 proto 取代。）
7. **具体处理器不保留 `GameServerEngine` 字段**（2026-12-11 更新，原文写的是"保留"）：
   契约基类持有 `ServerContext`；`CmdPb*` / `Admin` 处理器只在
   `(byte, boolean, GameServerEngine)` 这个**反射入口构造器**里把引擎上用到的那几样能力取出来
   （配置、分发器、`Consumer<SessionIdentifier>` 关会话动作），再委托给包级窄构造器，
   自身不留 `engine` 字段。反射入口签名因此不能改，否则 `MessageHandlerFactory` 找不到构造器。

**搬包时必踩的三件事（都在本轮踩到并修掉）**：
1. **跨模块 `{@link}` 会让 `maven-javadoc-plugin` 直接 BUILD FAILURE**
   （`error: reference not found`），而**编译早已通过** —— 不要以为"编译过了就没事"。
   做法：跨模块引用一律写 `{@code}` + 注明"在 engine 运行时模块"。
   本轮共修 10 处（`MsgSeqGenerator` / `Session` / `CmdRequest` / `CmdPbRequest` / `CmdWireMode` /
   `CmdRequestListener` / `CmdRequestType` / `ListenCmdPbRequest` / `CmdPbRequestListener` / `ServerObserver`）。
   补充（2026-12-11）：**同模块跨包**同样会失败 —— `handler.cmd` 里写 `{@link MessageHandlerFactory}`
   而没 import 时也是 `reference not found`，改成全限定名即可（不要为 javadoc 加一条未使用的 import）。
2. **同包内的 `unqualified` 引用不会被打包改名脚本命中** —— 搬走 `Session` 后，
   `engine.session` 里 7 个文件 + 1 个测试用的是不带包名的 `Session`，要**补 import**。
   症状是 `找不到符号` / `不是抽象的, 并且未覆盖抽象方法`（后者是"父类没解析到"的连带反应）。
3. **搬空一个包后必须删掉它的 `package-info.java`（连同目录）并同步 `exports`** ——
   `extension.request.pb` 搬空后只剩 `package-info.java`，
   `PackageStructureTest.moduleDescriptorExportsExactlyTheSourcePackages` 立刻失败
   （它把"只有 package-info 的目录"也算作一个包）。

**守卫用例**（engine-api 的 `PackageStructureTest`，6 条）：
每个包有 `package-info.java`；`exports` 与源码包一致；**源码里不 import 运行时类型**；
**`module-info` 不 `requires` 运行时模块**；**`pom.xml` 不依赖 `com.zyd.game:engine`**；
契约层里继承 `Command` 的具体类必须声明 `LifecycleStage`。
**可证伪性**：往 `engine-api/pom.xml` 加一条 `<artifactId>engine</artifactId>` →
`modulePomNeverDependsOnTheRuntimeModule` 立刻失败（**1:1 敏感性验证已做**，还原后清
`target/classes`、`target/test-classes` 再重编译）。
补充事实：不声明依赖时，`import com.zyd.game.engine.*` 会**直接编译失败** ——
编译器是第一道防线，本用例是第二道（挡"为了省事把运行时加进来"）。

**验证**：`mvn -B install` = BUILD SUCCESS · **6 模块**全 SUCCESS ·
**422 用例全绿**（actor 12 + engine-api **18** + engine **103** + windowbench **289**，跳过 1）·
两个模块的 `javadoc:jar` 都通过（doclint 无告警）。

**本次顺带修掉一个阻塞构建的陈旧产物**：`engine-api` 的
`api/message/AbstractMessageCreator.java` 首字节多了一个 `-`（`-package ...`），
报错是"需要类、接口、注解、枚举或记录，或者字段"指向第 1/3/4 行。
判据：**首字节异常这类损坏用字节检查**（`[IO.File]::ReadAllBytes` 看第 1 个非 BOM 字节），
不要靠控制台渲染判断。

---

## 二十一、扩展监听器的签名与"已验证"防线（2026-10-15 发现缺口；D9 已处置，签名规则现行）

**触发条件**：写/改 `@ListenCmdPbRequest` 的监听方法、或想用"未登录不许发业务消息"这条防线时。

### 二十一·一、这条防线的开关是**方法签名**，而且每个方法各自决定

`CmdPbRequestListener` 的构造期判据（`CmdPbRequestListener:44`）：

```
sessionMustBeValidated = (方法最后一个参数的类型 != Session.class)
```

它是**实例字段**，而每个 cmd 一个 listener 实例 → **两种签名可以混用**，这是设计的关键前提：

| 方法的角色 | 最后一个参数 | 含义 |
|---|---|---|
| **必须在"未验证状态"下被处理**的 cmd（**登录**、UDP 认领） | `Session` | 不要求已验证 |
| 其余业务 cmd | `SessionIdentifier`（推荐签名） | **要求已验证** |

**为什么登录方法必须用 `Session`（这条是永久性质，不是历史遗留）**：登录请求本身在
**未验证**会话上到达；若登录方法用 `SessionIdentifier`，防线① 会把**登录请求自己**拒掉。

### 二十一·二、而 TCP/WS 会话**永远不会** `validated` → 防线① 收不到任何消息

| 事实 | 位置 |
|---|---|
| `setValidated()` 的**唯一调用点是 admin 登录**（全仓仅此一处） | `AdminMessageHandler:121` |
| 所以按推荐签名（`SessionIdentifier`）写的业务方法**永远被拒** | 推论 |
| **证据**：全仓两个监听器**都**改成 `Session` 关掉它，注释写明"验证要过登录流程" | `OwnEngineLaneExtension:62`、`CmdPbEndToEndExtension:66` |

**这条缺口的表现是"改错不报错"**：业务按文档写了推荐签名 → 客户端**所有业务消息都超时**，
而服务端只有一条 WARN（`CmdPbRequestListener:54` 的 `session must be validated`）。

### 二十一·三、`ListenCmdPbRequest` 的 javadoc **是错的**（待纠错）

`ListenCmdPbRequest:19` 写的是"被标注的方法**必须**符合签名：(String, Message, SessionIdentifier)"，
而它**自己的示例**用的是 `Session`（`ListenCmdPbRequest:14`），且**按它写就登录不了**。
→ 纠错内容与 D9 的处置写在 `archive/module-docs/engine/udp-session-claim-2026-10-19.md` §7 的 D9。

### 二十一·四、处置（D9 已拍板，**API 与文档纠错已落地**）

- **加 API（已落地）**：`ServerContext.completeLogin(SessionIdentifier)` —— 语义是"这条可靠会话
  已完成业务登录"，内部做两件事（`setValidated()` + 签发 UDP 凭证，未配 UDP 端点返回 `null`）。
  **只公开这一个**方法：不单独公开"只签发"，否则业务能在未登录时签发凭证。
  收益：业务少一次可漏的调用，且**"登录成功"成为引擎可观测事件** —— 在线已登录数、
  重复登录踢旧会话、以及**将来 AEAD 密钥下发**都挂这里（本文 §十九·八 已经写着
  "之后改成'登录成功后在 TLS 通道上下发会话密钥'"，那句话本身就假设了引擎知道登录成功）。
- **纠错文档（已落地）**：`ListenCmdPbRequest` 的 javadoc 改成"两种签名 + 各自含义 + 示例"。
  **但那个示例本身写不出可编译的代码**（2026-10-16 实测发现）：示例是
  `server.completeLogin(session)`，而 `Extension` 里的 `server` 字段是 **`private` 且没有访问器**
  —— 也就是说"`completeLogin` 只能在业务侧调用"，而业务侧（扩展）今天拿不到 `ServerContext`。
  两条路：① 给 `Extension` 加一个 `protected ServerContext server()`（契约层改动，
  但语义上最顺 —— `ServerContext` 就是"业务可见的能力集合"）；② 扩展自己覆写
  `public void setServerContext(ServerContext)`（它是 public）把上下文存下来（**基准的
  `tools/OwnEngineClaimExtension` 走的就是这条**，见 windowbench 文档 §十一·四）。
  **②不改契约层但是绕**；要动契约层就选 ①。**在这之前，"示例照抄"是编译不过的。**
- **实现要点（改这块前先看）**：
  - `completeLogin` 的两步都走"先按标识查出会话"（`SessionIdentifier` 上没有
    `setValidated()`），所以它调 `TransportManager.getSession(...)`；**查不到就返回 `null`
    并打 WARN**（正常竞态，不是错误）—— 不打日志的话，"业务调了却没生效"没有任何线索。
  - **"未配 UDP 端点 → 返回 `null`"不是特例，而是"没有登记表"的自然结果**：
    登记表只在 `TransportManager._beforeExecuteOnce()` 里、且只有配了 UDP 端点时才建。
    守卫：`UdpClaimWiringTest.tcpOnlyEngineHasNoClaimRegistry`。
  - **`udp.claimTimeoutMS` 同时是"凭证有效期"与"未认领会话的回收超时"**，只有一个键 ——
    分成两个键必然有人只配一个，而漏配的那个不会有任何报错。
- **不在本轮**：`setValidated()` 是否该从 `Session` 接口上收回（现在业务能对**任意**会话置位）
  —— 在 `CmdPbRequestListener` 的调用路径上业务拿到的是**当前请求的会话**，所以没有越权问题；
  要不要收紧是另一件事。

### 二十一·五、独立于上述的既有问题（只登记，不在本轮修）

**`X-Real-IP` 无任何校验、无开关地被当作 `getIP()`**（`WebSocketSessionImpl:22`）。
引擎**直连暴露**（不经会覆写该头的反代）时，客户端可设 `X-Real-IP: 127.0.0.1` →
**通过 IP 白名单**、**绕过每 IP 连接数上限**（`checkSession` 用的就是 `session.getIP()`）。
修复方向是"要么显式配'信任上游代理'、要么直连时忽略该头"，属于"加密默认关闭"那类
**默认值决策**。
