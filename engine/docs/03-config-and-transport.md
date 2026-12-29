# engine 文档：配置、TLS、UDP、KCP/AEAD

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），章节号（§一、§二十·八 …）保持不变。
> **定位（2026-12-29 重组，LLM 先读）**：本文件是入口（§五 配置、§六 配置缺口、§十六 配置接线判据 + 目录）；传输主题正文拆到 `engine/docs/config-and-transport/`，小节号沿用原文。
>
> | 章节 | 文档 | 内容 |
> |---|---|---|
> | §五、§六、§十六 | 本文件 | 配置五文件与覆盖顺序、配置面已知缺口、"配置接线"缺陷判据与查法 |
> | §十九 | `engine/docs/config-and-transport/tls.md` | TLS：逐端点配置、默认关闭、代码落点、硬约束、H5 证书、守卫与边界 |
> | §二十（intro–二十·六） | `engine/docs/config-and-transport/udp-session.md` | UDP 会话模型、配置形状、分帧约定、三个坑、守卫、已知边界 |
> | §二十·七–二十·十 | `engine/docs/config-and-transport/udp-claim.md` | UDP 会话认领（D1–D9）、伪造源地址修复、落地后口径、可靠↔UDP 绑定 |
> | §二十二（intro–二十二·六） | `engine/docs/config-and-transport/kcp.md` | KCP 落地清单、四条不变量、时间与定时器、认领、实测、踩坑 |
> | §二十二·七–二十二·九 | `engine/docs/config-and-transport/kcp-aead.md` | AEAD over KCP、每会话密钥、一个数据报多分段实测 |
> | §二十三 | `engine/docs/config-and-transport/cross-platform.md` | 跨平台：Windows 开发 / Linux 生产、传输实现选择、平台相关能力 |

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
