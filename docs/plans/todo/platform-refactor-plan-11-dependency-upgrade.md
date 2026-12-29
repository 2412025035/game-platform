# 任务书 §11：第三方依赖版本治理与分批升级（DEP01–DEP03）

> 本文件是 `platform-refactor-plan.md` 的 §11 分卷。**章节编号与原文档保持一致**。
> 当前外部依赖退出的进度以 `dependency-exit.md` 为准；总览与索引见 `platform-refactor-plan.md`。

## 11. 第三方依赖版本治理与分批升级（DEP01–DEP03）

### 11.1 已确认的方向与范围

用户已确认：**先纳入总体规划，现有版本不必锁死，评估兼容性后分批升级**。
因此，现有 POM、旧文档里「版本不能动」的表述首先视作某次验证的兼容基线；
确认它保护的具体约束仍然成立，再决定保留、升级或替换，不把历史版本当永久设计要求。

这不是要求全部追最新，也不是本次就批量改 POM。具体版本在 DEP01 查阅官方发布说明、
支持策略和许可证后提出；未查证的维护状态不能凭版本号新旧推断。
范围是 game-platform 的构建与运行依赖；不顺便升级 server 工程、JDK 目标、
MySQL/Redis 服务实例，或更改 JDBC 驱动由部署方提供的发行策略。

| 依赖类别 | 处理方向 |
|---|---|
| 来源与授权明确、仍需使用的公共第三方库 | 评估升级到受维护、满足当前 JDK/API/部署环境的稳定版本 |
| 将被移除的旧项目私有构件、旧 RMI/userjob/DTO | 默认按 T06/RPC05 退出，不为短期过渡投入整套版本升级；确有必要时单列临时升级理由与删除条件 |
| 源码/授权/维护来源不清的构件 | 先核实或替换；有新版本不代表许可问题消失 |
| 无真实消费者的依赖 | 优先确认可移除，不把「更新它的版本」当改造进度 |
| Maven 插件、测试工具、代码生成器 | 同样可升级，但要校验实际编译/测试/代码生成是否仍执行，不能只看 BUILD SUCCESS |

### 11.2 按耦合组规划，不按文件逐个改数字

| 升级组 | 优先级与关联任务 | 主要兼容点 |
|---|---|---|
| Protobuf、protoc、gRPC Java 生成器与 gRPC 模块 | 优先服务 RPC02，解除新通信接入的版本阻塞 | 生成代码/runtime 支持组合、DynamicMessage、描述符、JSON、旧 DTO、玩家协议字节向量 |
| 引擎 Netty、原生传输/TLS 相关构件 | 结合传输实际需求与维护/修复需求评估 | 完整模块集、平台 classifier、ByteBuf 所有权、连接关闭、TCP/WS/UDP/KCP；不要重新引入 netty-all |
| SLF4J、Log4j2 与桥接/绑定 | 同步考虑运行期日志链和应用监控改造 | API/绑定配套、重复绑定、异步日志、配置格式、trace 字段；不能升级后静默变成 NOP logger |
| Gson、Guava、YAML/XML 解析等工具库 | 按实际使用方与维护需求分批 | 配置默认值、反射访问、解析规则和序列化结果；不因为源码编译通过就认定行为等价 |
| 连接池、JDBC 驱动、Redis 客户端 | 与 T06 的存储适配器替换协调 | 驱动许可、数据库版本支持、超时、事务、连接回收、路由与读写一致性；不连带修改服务端数据系统版本 |
| 编译、测试、打包、Javadoc、代码生成插件 | 为可复现构建和所选 JDK 服务 | 注解处理、测试发现/跳过数、生成目录、doclint、发行清单；不要一次升级所有插件掩盖失败来源 |

同组不意味着所有构件必须使用相同版本号，而是这些构件必须作为一个可兼容组合验证；
例如 Netty 模块集需要统一协调版本，gRPC 与 protoc 则各自固定在受支持的配套组合。
具体组合不能用「取最大的版本号」来推导。

默认优先级：已确认的安全/维护风险与改造阻塞 → 正在迁移的能力所需升级 → 一般维护升级。
不把没有调用的库排在正在阻塞 gRPC/独立构建的依赖之前。

### 11.3 每批升级的交付步骤

| 任务 | 工作 | 验收 |
|---|---|---|
| **DEP01：清单与兼容矩阵** | 记录声明/实际解析版本、直接或传递来源、消费者、官方支持状态、许可证、候选版本、破坏性变化与回退边界 | 每项有升级/保留/替换/删除结论；目标版本有官方依据，没有仅按发布时间排序 |
| **DEP02：小批升级** | 固定升级前源码与依赖证据；一次一组修改父层版本及必要调用点，跑该组的兼容验证，再覆盖实际消费模块 | 编译和运行均使用新构件；协议/数据/默认值变化被识别；结构性影响按规则跑全量，失败可归因 |
| **DEP03：发行复核** | 随 T07 在独立构建目录与 Maven 仓库复现，核对打包内容、有效版本和许可/来源清单 | 不靠用户现有缓存或 classpath 碰巧命中；文档中的版本与发行产物一致 |

#### 11.3.1 protobuf 升级的实测结论（2026-11-02，DEP02 第一组）

证据 `platform-results/2026-11-02_DEP02/` 与 `.../2026-11-02_RPC02/`。**结论：目标版本是 3.21.12，不是 3.25.x。**

**为什么不是最新的 3.25.3 —— JPMS 模块名被删了**：

| protobuf-java | `Automatic-Module-Name` | 后果 |
|---|---|---|
| 3.10.0（现基线） | `com.google.protobuf` | 正常 |
| 3.21.12 | `com.google.protobuf` | 正常 |
| 3.22.5 / 3.23.4 / 3.24.4 / 3.25.x | **无**（只有 `Bundle-SymbolicName`） | `protobuf-support` 的 `module-info.java` 里 `requires com.google.protobuf;` **编译失败**（模块名退化为文件名推导的 `protobuf.java`） |
| 4.28.3 | `com.google.protobuf` | 恢复，但属大版本升级 |

**实测**：把 `protobuf-support` 的源码与用例原样复制到隔离工程、只改 protobuf 版本 ——
**3.25.3 编译失败**（`找不到模块: com.google.protobuf`）；**3.21.12 编译通过、32 个用例全绿**
（含 `ProtobufMessageTest` 14 条字节级用例、`ProtobufJsonTest` 6 条 JSON 用例）。

**与 gRPC 的组合**：`gRPC 1.62.2 + protobuf 3.21.12 + netty 4.1.139` → loopback 调用通过
（RPC02 案例 06）。gRPC 1.62.2 自己声明 3.25.3，但 3.21.12 也满足它的最低要求。

**因此 DEP02 的第一批改动是两行**（`game-platform/pom.xml` 的 `protobuf-java` 与 `protobuf-java-util`：
`3.10.0` → `3.21.12`），加上 **protoc 同步换成 3.21.12**（只在需要生成代码时才用到，
见 `archive/module-docs/mainserver/proto-codegen.md`）。

**已落地（2026-11-02）**，落地时多出两件事（详见 `platform-results/2026-11-02_DEP02/landing.md`）：

1. **gson 的 JPMS 模块名变了**：`protobuf-java-util` 传递的 gson 从 2.8.5 变成 2.8.9，
   而 **gson 从 2.8.6 起自带 `module-info.class`**，模块名从「按文件名推导的 `gson`」
   变成「显式声明的 `com.google.gson`」→ engine 的 `requires gson;` 报 **「找不到模块: gson」**
   （报错点在 module-info，与「依赖没下下来」极像）。
   处置：父 pom 显式钉 `gson:2.8.9`（= protobuf-java-util 3.21.12 声明的那版）、
   engine / engine-demo **显式声明** gson（它们确实在用 `JsonObject`/`JsonParser`）、
   `module-info` 改用 `com.google.gson`。敏感性 1:1：改回 `requires gson;` → 同一行报错。
2. **`LegacyXtNamingTest` 把证据目录也算进了扫描范围**：`platform-results/**` 里 T05-D 的
   `00-before` 源码快照（故意保留旧名字）被抓住 2 处，导致聚合构建自 2026-10-30 起一直是红的
   （那段没人跑全量）。修法：扫描范围排除 `game-platform/results`（证据与一次性实验不是模块源码）。

**落地判据与结果**：`mvn -B -o install`（11 个模块）→ **BUILD SUCCESS，退出码 0**；
**1278 用例 / 0 失败 / 5 跳过**；线格式守卫 `CmdPbWireFormatTest`(8) / `PbCodecTest`(13) /
`EngineWireCompatibilityTest`(4) / `ProtobufDescriptorPoolTest`(6) 全绿。
「用例确实跑在 3.21.12 上」的证据是日志里 JVM 的 `sun.misc.Unsafe` 警告行明确写着
`protobuf-java-3.21.12.jar`（运行期类来源，不是依赖声明）。

**protoc 未换**：现有生成物由 protoc 3.10.0 产出，跑在 3.21.12 运行库上是被支持的方向
（运行库 ≥ 生成代码版本，同主版本）。需要重新生成时用 protoc 3.21.12 ——
`archive/module-docs/mainserver/proto-codegen.md` 里「必须用 protoc 3.10.0」那句已过期，本次已就地订正。

**gson 未升级**：2.8.9 是 protobuf-java-util 3.21.12 声明的那版；升 2.10.1 要单独验
`JsonParser` 的 API 变化，不混在这一批。

升级记录至少包括：原版本、目标版本、理由、依赖路径、影响模块、命令/真实退出码、
运行类来源或依赖解析证据、回退方式、尚未覆盖的边界。
基准/容量比较另按 T08 留底；不以简单启动时间推断整个系统性能改善。

**失败不能用这些方式绕过**：同时塞两份运行库、关闭 doclint/测试、
改用手工 classpath 跑旧 jar、吞掉新异常、把空实现作为兼容、无依据地放宽断言。
确有行为变化时按独立迁移任务说明；升级本身不授权改变线上协议、数据格式或默认业务行为。

#### C01 + S01 + DEP01 完成记录（2026-10-30）

交付：`archive/plans/done/classification-and-dependencies-2026-10-30.md`；证据目录
`platform-results/2026-10-30_C01-S01-DEP01/`（`00-dependency-tree.txt`、`01-duplicate-packages.tsv`、
`02-propkey-usage.tsv`、`03-maven-metadata-facts.md`）。**本轮未改代码与 POM**。

四条最该记住的结论：

1. **同包重复类又出现一组**：`org.dom4j` 由 `dom4j 2.1.4`（engine 带来）与 `dom4j 1.6.1`
   （`utils` 传递）**同时提供**，classpath 上 2.1.4 在前。与 `netty-all` 同类风险，
   已登记；随 T06 移除 `utils` 后消失，**在此之前不要新增 1.x API 调用**。
2. **`RuntimeStatsReportService` / `V2` / `RuntimeStatReporterJob` / `Log4j2StatHelper`
   四个类零外部引用**（无 SPI、无 `<className>` 配置），`MySimpleStatInvokeBehavior` /
   `MyComplexStatInvokeBehavior` 同样零引用 → S02 删除；保留 `ServerEngineMonitorFacade`（SPI）。
3. **`expr.conditional` 整个包未接线**（`ConditionalExprFuncProvider` 无人实例化、
   `ConditionalExpression` 零引用）→ 删除候选，但删前要确认外部配置没用那些函数名，
   且删后遇到这类配置必须**明确失败**而不是返回 null。
4. **三个「看起来在工作、其实没生效」的功能**：`UserMarkHandler.isAssistAccount` 恒 `false`、
   `UserService.isEnableAntiAddiction()` 零调用方且恒 `false`、`UserService.isCheatUser()` 零调用方
   （作弊名单能加不能生效）。这三条不是清理候选而是**缺陷候选**，已进 §5 待核查。
   **2026-11-09 核查结论**（写进该文档 §5 第 3/4 行）：① `isAssistAccount` **不是迁移引入的**
   （原版就是 `return false`，配置链零调用方），保持空实现；② `isEnableAntiAddiction()` **不是缺陷**
   （字段在 `isForbiddenByAddiction` / `getIncomeDamageRate4Addiction` 里被用），顺带查清**两把独立开关**
   —— 踢人调度读公共配置 `EnableAddictionManager`、业务闸门硬编码 `false`；
   **用户 2026-11-10 拍板「入口保留、暂不实现」** → 两处 javadoc 写明「实现时先统一开关」，
   **不加告警、不改行为**；③ `isCheatUser()` **写而不读**（GM 能加，本模块无消费点）→ 要产品确认是否在入口拦。

依赖方向：`protobuf 3.10.0 → 3.25.9`（解 gRPC 阻塞）与 `slf4j/log4j2 成组升级`排最前；
Netty 4.1.139 是 4.1.x 最后一个版本，升 4.2 属小版本升级、影响面大，排最后。

回退也要恢复成一套一致组合：POM、生成代码、编译产物和必要配置一起核对；
涉及持久化格式变化时单独给出数据迁移/回滚方案，不能声称改回版本号就能恢复。

