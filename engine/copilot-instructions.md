# engine 模块约定（`com.zyd.game.engine`）

本文件登记 engine 模块的**局部约定与踩过的坑**。跨模块通用规则不在本文件重复；
两边都涉及同一件事时只写一处、另一处指过来。

> **2026-10-17 拆分**：本文件只保留“入口 + 必读不变量 + 构建命令”。细节按下面的索引读
> `docs/` 下的主题文件 —— 拆分前单文件已 118KB，继续追加会让“读一遍再动手”变得不现实。
> **正文逐字保留、章节号不变**（§一、§二十·八 …），所以原文里的交叉引用继续有效。
> **文档状态（2026-12-29）**：本表各文件均为现行；正文中已落地/已删除/历史实测段落已在原处标注，与代码冲突时以代码与最新状态为准；模块文档总览见 `docs/reference/development-index.md` §1.1。

## 文档索引（按“你要改什么”查）

| 文件 | 覆盖的章节 | 状态 | 什么时候读 |
|---|---|---|---|
| `engine/docs/01-build-and-test.md` | §七 | 现行（用例条数以 Maven 汇总为准） | 跑用例、看用例各自守什么、做敏感性验证 |
| `engine/docs/02-architecture.md`（入口） | §二、§三、§四 | 现行（含历史改名/已删除说明；§十三/§十五/§二十一在 `engine/docs/architecture/`） | 改请求链路（哪些走 actor）、生命周期、包结构、`engine-api` 契约层、监听器签名 |
| `engine/docs/03-config-and-transport.md`（入口） | §五、§六、§十六 | 现行（传输各章拆到 `engine/docs/config-and-transport/`：`tls` / `udp-session` / `udp-claim` / `kcp` / `kcp-aead` / `cross-platform`） | 改配置、TLS、裸 UDP、KCP/AEAD（含每会话密钥） |
| `engine/docs/04-protocol-and-logging.md` | §十一、§十七、§十八 | 现行 | 改 PB 协议层（两个轴 + 注册表）、日志链路字段、多引擎同时服务 |
| `engine/docs/05-pitfalls.md` | §九、§十、§十二、§十四 | 现行（含历史踩坑记录） | 并发原语、Netty 依赖、JPMS、包名/旧名残留 |
| `engine/docs/06-backlog.md` | §八 | 现行（待决事项短登记；历史详情见 `archive/module-docs/engine/backlog-history-2026-12-29.md`） | 看待决事项与已知缺口 |
| `engine/docs/07-frame-compression.md`（入口） | §一–§四、§八–§十一 | 现行设计（S1/S2/S3 已落地）；§五–§六拆到 `engine/docs/frame-compression/security-and-config.md`，§七拆到 `tuning.md` | **要在链路上做帧压缩之前必读**：线格式（103 压缩外层）、解压上限与炸弹防线、双端契约清单 |
| `archive/module-docs/engine/udp-session-claim-2026-10-19.md` | §1–§9 | 已归档历史设计（D1–D9 全部落地） | 查 UDP/KCP 认领协议形状与决策记录 |
| **本文件** | §一 | 现行入口 | 构建/验证命令 + 下面这十条不变量 |

## 必读不变量（改代码前先过一遍；细节见对应章节）

1. **改 actor 后必须重装 engine**：engine 依赖本地仓库里的 `com.zyd.game:actor-virtual` jar，
   只重建 engine 会让用例跑旧 actor（构建全绿、改动不生效）。见 §二。
2. **禁 `synchronized`**：需要互斥用 `ReentrantLock`/CAS，并在注释里写清“与哪条路径互斥、
   不变量由谁保证”。见 §九。
3. **event loop 组是进程内共享的**：`acquire()/release()` 引用计数；**关自己 ≠ 关组**；
   bind 失败也必须 `release()`。见 §四、§十八。
4. **配置“配了必须生效”**：会改变行为的东西（TLS 证书、`tls` 配在 UDP/KCP 上、KCP AEAD 的 key）
   **启动期失败**；不会改变行为的东西（`tcpServerPort` 被端点覆盖）只告警。见 §十六、§十九、§二十二。
5. **加密一律默认关闭，且绝不静默退回明文**：不写 `tls`/`kcp.aead` = 明文；写了就必须生效。见 §十九、§二十二·七。
6. **一条消息 = 一条帧**：TCP/WS 用会话级累积器；裸 UDP **不跨数据报累积**（D8）；
   KCP 一条消息一条帧。分帧实现只有一份（`AbstractInboundHandler.dispatchFrames`）。见 §二十、§二十二。
7. **认领是 UDP/KCP 的唯一入口**：未认领会话只放行认领帧，其余整条丢弃并计数；
   凭证由可靠通道（TCP/WS）的业务登录签发。见 §二十、§二十二。
8. **`writeOutByteBuf` 返回 true = 所有权已转移**：TCP/UDP 交给 Netty 释放；KCP 复制后
   **自己 release**（漏了每响应一次泄漏一块 direct buffer，实测被 `ResourceLeakDetector` 抓到）。见 §二十二·二。
9. **日志链路字段是契约**：`traceId` / `sessionKey` / `msgType` 改名=让收集端静默取空；
   五条跳线（入站、引擎→actor、定时任务、事件、扩展）都要带上下文。见 §十七。
10. **失败必须可见**：启动期失败要**点名端点与键**；运行期失败要么抛、要么计数 + 日志，
    不许静默吞掉再继续。见 §十六、§二十、§二十二。

## 一、构建与验证（本机实测）

- **JDK 25（LTS）**：编译目标由**自有父 pom `game-platform/pom.xml`** 的 `maven.compiler.release` 属性
  **统一下发**（值为 25），engine 的 pom 里**不写**这一项 —— 四个自有模块必须同一个字节码版本，
  写在各模块里就会出现"改了一个忘了另一个"，而且**不报错**，只在查字节码时才发现。
  **例外**：外部的 `server/pom.xml` 下的 4 个用 Spring 的模块
  （`上游某模块`、`上游某模块`、`上游某模块`、`上游某模块`）
  在各自 pom 里把 release 覆盖成 **11** —— Spring Boot 2.3.4 内部 shaded 的 ASM（来自 spring-core 5.2.9）
  只认到 Java 13 字节码，实测 major 61(17)/65(21)/69(25) 一律抛
  `Unsupported class file major version N`；这条 ASM 路径同时作用在编译期
  （`repackage` 的 `MainClassFinder` 扫 main 方法）与运行期（组件扫描、CGLIB 代理）。
  engine **不含 Spring，不在例外里**，保持 25。
  本机 JDK 在 `<user-home>\.jdks\ms-25.0.4.1`（实测 `javac 25.0.4.1`）；系统 `JAVA_HOME` 指向 JDK 11，
  **直接跑 `mvn` 会用错 JDK**，必须先 `$env:JAVA_HOME="<user-home>\.jdks\ms-25.0.4.1"`。
  产物字节码版本应为 **69**（major）；若看到 70，说明是上一轮 JDK 26 的陈旧产物，见下方"改 JDK 后必须清产物"。
- **不要在模块 pom 里再写 `source`/`target`**：与父 pom 的 `release` 同时存在时 javac 只用 `release`，
  前者被**静默忽略**，留着会让人误判产物版本（`上游基础框架工程` 曾写 `source/target=26`，已删除）。
- **改 JDK 版本后必须清产物再构建**：`target/classes`、`target/test-classes` 里的 `.class`
  只要比 `.java` 新，Maven 就**不会重编译**，于是旧版本字节码被沿用。实测踩到（2026-xx）：
  从 26 降到 25 后，`上游某模块` 的 `target/test-classes/AppTest.class` 仍是 major 70，
  surefire 跑在 Java 25 上直接报
  `class file version 70.0 ... only recognizes class file versions up to 69.0`，
  报错指向测试类、看不出是陈旧产物。
  做法：删 `server/*/target/classes` 与 `target/test-classes`（**不要整个 `mvn clean`**：
  `target/generated-sources/` 下的 SCM checkout 一旦被删，就要重新 checkout，
  在 Windows 上会因 `.svn/pristine` 只读属性失败）。
  判据：构建前扫一遍"有没有 major>69 的 class"。
- **Maven 本地仓库不在 `~/.m2`**：`G:\apache-maven-3.9.9\conf\settings.xml` 里配了
  `G:\apache-maven-3.9.9\repository`。
  **2026-10-10 已修**：该行（第 54 行）原本在值首有一个不可见的 **U+202A（左到右嵌入）**，
  导致命令行 `mvn` 报 `Could not create local repository at ...\?G:\apache-maven-3.9.9\repository`；
  删掉那一个字符后，**不带 `-s` 直接 `mvn` 已实测可用**（`settings.localRepository` 解析为
  `G:\apache-maven-3.9.9\repository`）。历史绕过办法是 `mvn -s <自建 settings.xml>`，
  继续用也不会错，但不再必需。
- **构建入口是 `game-platform/pom.xml`**：`cd game-platform && mvn install`（或历史写法
  `mvn -s <settings> install`）一条命令按 actor → engine → engine-demo（裸引擎与工具模块）→ windowbench 的顺序
  构建四个模块。只构建 engine 时用 `mvn -pl engine`
  （**注意**：engine 依赖的是**本地仓库里的** actor jar，改了 actor 必须重装，见根文件 §五）。
- **`failOnError=false` 会把"产物过期"变成静默问题，不要用**。
  触发条件：发布类插件（本模块是 `maven-javadoc-plugin`）执行失败，而配置里写了 `failOnError=false`。
  后果：构建照样 `BUILD SUCCESS`，但**那个 jar 不再重新生成**，于是本地仓库/发布出去的
  `engine-1.0.0-javadoc.jar` 一直是上一次成功的旧内容。实测（2026-10-06）：`jar`/`sources`/`pom`
  都已更新到当天，`javadoc.jar` 还停在 09-23；拿到它的人会以为文档与代码一致。
  真正的失败原因被吞掉了：`MavenReportException: Error while creating archive: Exit code: 1`。
  做法：插件升到 `maven-javadoc-plugin:3.12.0`（旧版 2.10.1 是 2015 年的，驱动不了 JDK 25 的 javadoc），
  **去掉 `failOnError=false`**。UTF-8 与 `release` 由 `game-platform/pom.xml` 的 `pluginManagement` 统一下发
  （`<release>${maven.compiler.release}</release>`），模块里只声明"要发 javadoc"，不重复写版本与配置。
  改完立刻暴露出一处真实缺陷：`util/CopyAndClearList.java` 的 `{@link #copyAndClear()}` 是悬空引用
  （实际方法名是 `getCopyListAndClear()`），已修。当前 javadoc 有 **0 error / 100 warning**
  （warning 全是泛型参数缺 `@param <R>` 之类，不影响构建）。
  若将来 javadoc 报错挡住构建：修文档，或显式评估后加 doclint 配置，
  **不要退回 `failOnError=false`** —— 那等于把"文档过期"重新变成静默问题。
- **只跑一部分用例**：`mvn -pl engine-api,engine test -Dtest=A,B` —— **用逗号**（surefire 3.2.5
  **不认** `+`，写成 `A+B` 会报 `No tests matching pattern`）。单条用例用 `-Dtest=类#方法`。
  跨模块跑时必须**把 engine-api 一起放进 `-pl`**：engine 依赖的是本地仓库里的 engine-api jar，
  只写 `-pl engine` 会拿到旧 jar（实测：新增的 `SessionCloseReason.RELIABLE_SESSION_CLOSED`
  在旧 jar 里没有 → 编译期"找不到符号"；而**字符串常量会被 javac 内联**，
  所以有时它又"看起来没事"）。
  reactor 里有模块没有匹配的用例时，忽略它要写**带前缀**的
  `-Dsurefire.failIfNoSpecifiedTests=false`（不带前缀的 `-DfailIfNoSpecifiedTests=false` 会被
  **静默忽略**，然后以 `No tests matching pattern` 失败）。
- **手工 javac 验证**（比 Maven 快，且能在某个依赖尚未就绪时单独验证）：
  classpath 取 pom 声明的版本 —— Netty 的 **7 个显式模块**（`netty-common` / `netty-buffer` /
  `netty-transport` / **`netty-codec-base`**（4.2 起真正的 codec 类在这里；`netty-codec` 只剩空壳） /
  `netty-codec-http` / `netty-handler` +
  `netty-transport-native-epoll` 的 `linux-x86_64` classifier，统一 `4.2.22.Final`，见 §十；
  **没有 `netty-all` 了**）、`org/slf4j/slf4j-api/2.0.20`、`org/dom4j/dom4j/2.1.4`、
  `org/yaml/snakeyaml/2.7`、`com/zyd/game/protobuf-support/1.0.0/protobuf-support-1.0.0.jar`（协议层，自有）、
  `com/上游/common/utils/1.0.126`，另需
  **`com/zyd/game/actor/1.0.0/actor-1.0.0.jar`**（本模块已依赖它，漏了会满屏
  "找不到符号 `com.zyd.game.actor.*`"）与 `protobuf-java/4.36.2`、`gson/2.8.9`、
  `commons-lang3/3.8.1`（后三者是**传递依赖**，engine 的 pom 没显式声明，手工拼 classpath 时容易漏）。
  2026-10-26 起 `protobuf3-wrapper` / `message-api` 已删除（无许可证 + 私有仓库），
  协议层由自有模块 `com.zyd.game:proto` 提供（它依赖 protobuf-java 与 protobuf-java-util）。
  长 classpath 用 `javac @argfile`。


---

## 拆分前的完整章节 → 文件对照（便于按 §号直接跳转）

| § | 文件 |
|---|---|
| §一 构建与验证 | 本文件 |
| §二 actor 独立模块 / §三 请求链路 / §四 启动关闭顺序 | `engine/docs/02-architecture.md`（入口） |
| §十三 包结构 / §十五 engine-api 契约层 / §二十一 监听器签名 | `engine/docs/architecture/packages.md`、`contracts.md` |
| §五 配置文件 / §六 配置缺口 / §16 配置接线 | `engine/docs/03-config-and-transport.md`（入口） |
| §十九 TLS / §二十 UDP / §二十二 KCP+AEAD / §二十三 跨平台 | `engine/docs/config-and-transport/tls.md`、`udp-session.md`、`udp-claim.md`、`kcp.md`、`kcp-aead.md`、`cross-platform.md` |
| §七 测试清单 | `engine/docs/01-build-and-test.md` |
| §八 未完成/待决 | `engine/docs/06-backlog.md` |
| §九 并发原语 / §十 Netty / §十二 JPMS / §十四 包名 | `engine/docs/05-pitfalls.md` |
| §十一 PB 协议层 / §十七 日志链路 / §十八 多引擎 | `engine/docs/04-protocol-and-logging.md` |