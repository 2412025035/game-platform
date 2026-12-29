# engine 踩坑记录：包名与类名前缀改名历史（2026-10-12 ～ 2026-10-27）

> **归档说明（2026-12-29）**：从 `engine/docs/05-pitfalls.md` §十四 迁出的改名过程、踩坑与验证记录（保留原小节编号 十四 / 十四·一 / 十四·二）；只读历史。现行命名规则摘要见原文档 §十四。

## 十四、包名统一成 `com.zyd.game.engine`（2026-10-12，2026-10-27 补完）

**触发条件**：读 `module-info.java` 时最刺眼的一处 —— 模块名是 `com.zyd.game.engine`、
artifactId 是 `engine`、文档里全叫「引擎」，**只有包名还留着上游那套的名字**（actor 与 windowbench
都是自洽的：模块名与包名前缀一致）。engine-demo 同理（模块 `com.zyd.game.engine.demo`）。

**做法分两轮**，因为两轮的判据不同：

| | 2026-10-12 | 2026-10-27 | 为什么 |
|---|---|---|---|
| 包名（`package` / `import` / 目录） | **改** → `com.zyd.game.engine.*` | — | 只决定「源码里 import 怎么写」；漏改会编译失败（好抓） |
| 线程名 / 事件总线 id / `MS*` 类名前缀 | **改**（见 §十四·一） | — | 名字不解释自己，每天增加阅读成本 |
| 日志器名前缀（`EngineLogger.LOGGER_NAME_PREFIX`） | 保留旧前缀 | **改** → `com.zyd.game.engine` | 当时判据是「消费方 log4j2 按名匹配，改了日志静默落到 root」；实际全仓只有 `engine-demo/log4j2.xml` 与文档引用，跟着改即可 —— **判据从「有没有外部消费方」变成「有没有跟着一起改的清单」** |
| 4 个系统属性键（`SystemPropertyKeys` 的值） | 保留旧前缀 | **改** → `com.zyd.game.engine.*` | 同上：启动脚本要一起改，改完在 `docs/reference/user-guide.md` 里只留一套写法 |
| `setServerContext(...)` 方法名、`Init Engine Logger fail!` 文案 | 概念名 | **改** | 旧名带的是上游产品名，留着它等于把上游名字写进对外 API |

**规模（实测）**：754 处引用 / 195 个文件（engine 658、engine-demo 68、windowbench 18、
actor 6 处**纯 javadoc**、`.idea/workspace.xml` 4 处 IDE 状态）；3 个源码目录改名。
**没有真实部署受影响** —— 引擎此前连入口都没有（唯一启动过它的是 §十一 的基准），
这也是「现在改最便宜」的理由。

**两条实测踩到的坑**：
1. **`package` 声明不会被「按 import 改」的规则命中**（重排时也踩过）：必须同时改包声明与目录名，
   否则报 `类 X 是公共的, 应在名为 <新包>.X 的文件中声明`。
2. **包名被拼成路径字面量时不会被点号形式的替换命中**（本轮唯一漏改）：
   `CommandStageDeclarationTest.SOURCE_ROOT = "src/main/java/<旧前缀>"` ——
   斜杠形式，编译不报错，只在运行时报「源目录不存在或为空，用例失效」。
   **判据**：改名必须同时查**点号形式与斜杠形式**，这条现在由守卫用例强制。

**守卫**：`PackageStructureTest.noSourceStillReferencesTheOldPackageName` ——
扫 main+test 源码，点号形式与斜杠形式都查，**白名单为空**（旧前缀没有任何合法残留）。
**敏感性验证 1:1**：在 `Command.java` 里插一行 `// com/zyd/game/<旧前缀>` →
用例报出「`main/java/.../Command.java` 里出现了旧包名的路径写法」。

**2026-10-14 修正（这条守卫自己就踩了它要防的坑）**：它原来用
`sourceRoot.getParent().getParent()` 定位模块目录，而源码根是 `<module>/src/main/java`，
两次 `getParent()` 得到的是 `src` —— 于是 `testRoot` **恒不存在**、`Files.isDirectory` 判否后
**静默跳过**，test 源码从未被扫过。现在改为按 `pom.xml` 定位（`findModuleDir()`）。
随之要跳过用例**自己**（它必须写出旧包名的两种字面量才能搜它们，否则恒失败）。
判据：**源码扫描类用例里凡是"找不到就跳过"的分支都要能报出来**，
否则它守的东西会在某次路径变动后静默失效。

**验证**：`mvn -B install` = BUILD SUCCESS · 5 模块全 SUCCESS · **365 用例全绿**
（actor 12 + engine 69 + windowbench 284，跳过 1）· doclint 0 告警；
**并重跑了 §十一 的基准**（同一份负载）：8/32/128 连接 → 75.6k / 133.2k / 129.8k 往返/秒、
0 失败，与改名前的 71.3k / 123.2k / 114.7k 同量级、同一形状（峰值仍在 32 连接）——
证明改名没有把端到端弄坏。两次留底都在 `windowbench/results/`，`windows-history.tsv` 里可直接对比。

**失效条件**：等引擎真的要对外发布、且日志器名/属性键也需要统一口径时，
再按"加别名 + 弃用告警 + 一个过渡期"的方式改那两类字符串，不要直接改。

### 十四·二、外部的协议族前缀 `Xt*` → 按"它是什么"命名成 `Cmd*` / `CmdPb*`（2026-10-20）

**触发条件**：`handler/xt`、`message/xt`、`api/message/xt` 三个包与 38 个类型都带着 `Xt` 前缀，
而**这个前缀在仓库里没有任何文档含义** —— 它和已经清掉的 `MS` 前缀同类，
是外部那套产品的协议族名。比 `MS` 更糟的是：`MS` 至少能猜出是两个英文词的缩写，`Xt` 连猜都猜不出。

**我为什么按 `Cmd` 命名**（读代码才知道，不是猜的）：这一族类型的本质是
**「带命令字（cmd）的消息」** —— `CmdRequest`/`CmdResponse` 是在 `Request`/`Response` 上加 cmd；
`CmdPbRequest`/`CmdPbResponse` 是 cmd + **protobuf 载荷**的实现，而**载荷还有 JSON 这一种**
（`CmdPayloadFormat` 就是那个轴）。所以不能按载荷命名成 `Pb*` —— 那会让 JSON 那条路名不副实。

| 现名 | 新名 |
|---|---|
| `XtRequest` / `XtResponse` | `CmdRequest` / `CmdResponse` |
| `XtPBRequest` / `XtPBResponse` | `CmdPbRequest` / `CmdPbResponse` |
| `XtPBMessageHandler`（+With/WithoutSeq） | `CmdPbMessageHandler`（+With/WithoutSeq） |
| `XtPayloadFormat` / `XtWireMode` | `CmdPayloadFormat` / `CmdWireMode` |
| `XtRequestType` / `XtRequestListener` / `XtRequestDispatcher` | `CmdRequestType` / `CmdRequestListener` / `CmdRequestDispatcher` |
| `XtPBMessageMapping` / `XtPBCodecs` | `CmdPbMessageMapping` / `CmdPbCodecs` |
| `XtUtil` / `sendXtPBResponse` | `CmdResponseSender` / `sendCmdPbResponse` |
| 包 `handler/xt`、`message/xt`、`api/message/xt` | `handler/cmd`、`message/cmd`、`api/message/cmd` |

**冻结的一处（这条最重要）**：YAML 键 **`enableXtPBResponseWithSeq` 不改**。
它是部署配置的键，改了会**静默失效**（读不到就走默认值 `false`，表现是"响应突然不带序号"）。
所以 `EngineConfigYaml` 的字段与 Bean 访问器、`EngineConfigFile` 的键登记、`engine.yaml` 的注释
全部保留旧名 —— 判据仍是"**谁在读它**"（见上一节）。Java 方法名 `enableXtPBResponseWithSeq()`
改成了 `enableCmdPbResponseWithSeq()`，两者是不同层的东西。

**规模（实测）**：84 个 `.java` 文件、419 处 `XtPB` + 658 处 `Xt`、5 个目录改名、32 个文件改名；
文档 11 个文件、202 处。**一次全量替换 + 分模块编译**即可，编译错误会把漏网的都点出来。

**踩到的两个坑**：
1. **`isEnableXtPBResponseWithSeq` 这类"大写 E"变体不会被小写开头的整串替换命中** ——
   我第一遍只换了 `enable...`，getter/setter 仍是新名，于是编译报
   `找不到符号: 方法 isEnableXtPBResponseWithSeq()`。判据：**改名后必须再 grep 一次大小写变体**
   （与上一节 `MS*` 那条同一个坑，第二次踩）。
2. **用例会抓住自己**：`LegacyXtNamingTest` 的 javadoc 里我写了旧类型名当例子，于是它先失败。
   我没有加"跳过自己"的分支（那会让"这个文件里真的写了旧名字"永远查不出来），
   而是把例子改成不带该字面量的写法。

**守卫**：`engine/src/test/java/com/zyd/game/engine/LegacyXtNamingTest` ——
扫 `game-platform/` 下所有 `.java`，白名单**只有**冻结的 YAML 键；白名单那条若消失也会失败
（提醒"键被改了、线上配置会静默失效"）。**敏感性验证 1:1**：在 `Version.java` 里插一行带旧前缀的注释
→ 用例报出 `Version.java:2`；删掉 → 通过（本轮实测两次）。

**另外**：`windowbench` 的 `Backdoor.java` 里保留了一个**上游方法名**（`sendXtResponse`）作为注释：
它说明"这条命令号是照着服务端哪个方法复刻的"。注释里的历史名不算违规（判据见
`PackageStructureTest` 的 `noOwnSourceKeepsTheLegacyProductNamePrefix` javadoc），
所以没有跟着改名 —— 改了反而看不出对应关系。

### 十四·一、`MS*` 类名前缀 → 按"它是什么"命名（2026-10-14）

**触发条件**：包名早就改成 `com.zyd.game.engine` 了，但**类名**还留着一批 `MS*`（两个英文词的缩写）前缀。
看 `MSConfig` 既猜不出它是什么，也猜不出它跟同包的 `EngineConfig` 是什么关系 ——
**名字不解释自己就是噪声**。上一轮（§十四）把这一栏判成"不改（纯观感、改动量巨大）"，
**那个判断是错的**：实测只有 8 个类、约 250 处引用，机械替换即可，成本远低于它每天制造的阅读成本。

| 现名 | 新名 | 依据 |
|---|---|---|
| `MSConfig`（配置组件：加载 5 个 YAML + 合并 + 取值） | `EngineConfig` | 它就是引擎配置 |
| `EngineConfig`（YAML POJO） | `EngineConfigYaml` | **跟本仓库既有约定**：`MessageHandlerFactoryConfigYaml` / `ExtensionFactoryConfigYaml` 都带 `Yaml` |
| `MSSystemPropertyKeys` | `SystemPropertyKeys` | 就是系统属性键（**值**冻结，见上表） |
| `MSLogger` | `EngineLogger` | 引擎的日志出口（`LOGGER_NAME_PREFIX` **值**冻结，见上表） |
| `MSEventBusProvider` | `EventBusProvider` | 事件总线提供者 |
| `MSEventBusIdentifiers`（嵌套类） | `EventBusIdentifiers` | 同上 |
| `MSThreadTrack` | `ThreadUsageTracker` | 按组件记录平台线程数 |
| `MSHelper` | `ChannelIpHelper` | 只剩"从 Netty Channel 取客户端 IP"（`checkIPString` 只在内部用） |
| `MSLogo` | `StartupBanner` | 启动/关闭横幅 |

**两个会静默做错的坑**：

1. **改名的先后顺序有意义**。`EngineConfig` 这个名字要先被 POJO 让出来（→ `EngineConfigYaml`），
   `MSConfig` 才能改成 `EngineConfig`；反序会让第二步把刚生成的 `EngineConfig` 再替换一遍。
   顺带一条好消息：`\bEngineConfig\b` 的**词边界**保证 `EngineConfigFile` 不被误伤（下一位是 `F`）。
2. **驼峰/下划线变体不会被整词替换命中**。`MS_CONFIG_SOURCE`、
   `everyMsConfigAccessorIsReadSomewhere`、局部变量 `msConfigSource` 在替换后仍是旧名 ——
   编译不报错、用例照样绿，只是读的人又被误导一次（本轮实测漏了 3 处）。
   **判据**：改名后要再 grep 一遍**大小写不敏感的 `ms` 词根 + 各种命名变体**，不要只 grep 整词。

**"改类名、冻结字符串"这条线怎么划**：判据是**谁在读它**，不是"看起来像不像名字"。

| | 谁在读 | 改不改 |
|---|---|---|
| 类名 / 文件名 | 编译器、IDE、读代码的人 | **改** |
| 线程名（`MS-ShutdownThread` / `MS-SessionScheduler`） | **没有人**（本轮核实） | **改** → `engine-shutdown` / `engine-session-scheduler` |
| 事件总线 id（`MS-SessionCommonEventBus`） | **没有人**（本轮核实） | **改** → `engine-session-common-event-bus` |
| 日志器名前缀、4 个系统属性键 | 消费方的 log4j2/logback 配置、启动脚本 | 2026-10-14 判**不改**（当时有外部消费方）；2026-10-27 全仓只有 `engine-demo/log4j2.xml` 与文档引用，**一起改**成 `com.zyd.game.engine.*` |

**后两栏"没有人读"是查出来的，不是猜的**（这条是 2026-10-14 改的，此前我把它们和日志器名
一起判成"对外可观测标识"，**判错了**）：

- **事件总线 id**：`EventBusProvider.EventBusIdentifiers.SESSION_COMMON` 是
  `new EventBus(id, dispatcher)` 的入参，而 `EventBus` 是**平台自己的类**
  （`com.zyd.game.engine.api.event.EventBus`），它把 id 存进 `private final String id`
  就再没读过 —— 无 getter、无"按名字找总线"的注册表；订阅是按 **bus 对象**登记的
  （`registerByReflection` 只读方法参数类型）。所以这个字符串连"运维 grep"的价值都没有。
  **旁证**：全仓搜该字面量只命中它自己的声明处。
- **线程名**：全仓没有任何按线程名匹配的地方（`ThreadUsageTracker` 记的是同一个字符串，
  见下条坑），改名的代价只是"历史 jstack 截图里的名字对不上"。

**顺带踩到的坑（线程名与记账名必须同源）**：`SessionScheduler` 原本把 `"MS-SessionScheduler"`
写成**两处字面量** —— 一处给 `new Thread(r, ...)`，一处给 `ThreadUsageTracker.addThreadUseRecord(...)`。
两者一旦漂移，现象是"启动日志说有一个调度线程、jstack 里找不到它"，而且不报错。
**处置**：钉成一个 `public static final String THREAD_NAME`，javadoc 里写明它就是记账名。

**守卫**：`PackageStructureTest.noOwnSourceKeepsTheLegacyProductNamePrefix` ——
① 文件名与类型声明（`class|interface|enum|record`）不得以 `MS` + 大写字母开头；
② **字符串字面量**不得以 `MS-` 开头（注释里提到历史名不算违规，那是"它当时叫什么"的事实）。
覆盖**全部 5 个自有模块**的 main+test（actor / engine / engine-api / engine-demo / windowbench）——
`MSLogger` 就在 engine-api，只查 engine 会漏掉它。另有"扫到的源文件数 ≥ 350"的自检，
防止某次路径变动后静默扫空。
**敏感性验证 1:1（两条都做过）**：
① 新建 `engine/src/test/java/.../MSProbe.java` → 报出"文件名本身带 MS 前缀"与"类型声明 MSProbe"
（删掉后 `Compiling 24 source files`，确认不是跑旧 class）；
② 在 **actor** 里新建一个含 `static final String NAME = "MS-Probe";` 的类 →
报出 `actor/src/main/java/.../ThreadNameProbe.java：字符串字面量 "MS-Probe"`
（同时证明覆盖范围真的跨模块，不是只扫 engine）。

**验证**：`mvn -B install` = BUILD SUCCESS · **6 模块**全 SUCCESS ·
**422 用例全绿**（actor 12 + engine-api **18** + engine **103** + windowbench 289，跳过 1）。

**失效条件**：无 —— 这条是永久命名规则（外部的产品名不该出现在自有代码的类型名与运行时字符串里）。
唯一要跟着更新的是覆盖范围：**新增自有模块时，把它的源码根加进 `PackageStructureTest.SCOPES`**。

---
