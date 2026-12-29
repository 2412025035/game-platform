# §11 第三方依赖升级：protobuf 升级实测与 DEP01 盘点记录（2026-10-30 ～ 11-02）

> **归档说明（2026-12-29）**：从 `docs/plans/todo/platform-refactor-plan-11-dependency-upgrade.md` 迁出的 §11.3.1（protobuf 3.21.12 升级实测与 JPMS 模块名发现）与 C01+S01+DEP01 盘点记录；只读历史，不作现行口径。现行依赖版本见 `docs/current/decisions.md`（2026-12-25：gRPC 1.86.0 / protobuf 4.36.2 / netty 4.2.22.Final）。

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
