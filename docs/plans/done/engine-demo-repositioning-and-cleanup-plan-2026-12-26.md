# `engine-demo` 定位收敛与死示例清理规划

> 日期：2026-12-26。
> 状态：**已实施并收口（2026-12-26）**；实施记录见文末 §7。
> 目标模块：`engine-demo`（源）；联动模块：`engine`、`engine-api`、`actor-virtual`、`actor-pool`、`windowbench`。
> 前置事实：`engine-demo/pom.xml`、`engine-demo/src/main/java/module-info.java`、`mainserver/src/main/java/com/zyd/game/gameserver/ServerLauncher.java`、`windowbench/docs/04-own-engine-baseline.md` §130–150、`docs/plans/done/classification-and-dependencies-2026-10-30.md` §2.1。

## 1. 要解决的问题

`engine-demo` 当前登记的定位是「示例扩展 + 可单独起引擎的入口 `RunEngine`」（`README.md:77`、`docs/reference/development-index.md:28`）。但仓库演进到 2026-12 后，这个定位的前半句已经失真：

1. **看「业务侧怎么接引擎」不需要看 `engine-demo`**。`mainserver` 已有 15 个 `extends Extension`、`4` 个 `extends ActorTypeEntry`、`MicrometerEngineMetrics`（`EngineMetrics` 生产实现）和完整进程入口 `ServerLauncher`；它们是真实接线，且随全量测试回归。`engine-demo` 的 `DemoExtension` / `DemoMessageHandler` 既不在任何 `yaml` 里登记，也没有任何 Java 代码引用（全仓 `.yaml`/`.yml`/`.xml`/`.properties` 检索零命中），属于上游迁入后留下的**死示例**。
2. **后半句仍然不可替代**。`ServerLauncher` 起引擎前必须过 `InfrastructureBootstrap`，需要资源库、Redis、业务库表与两套配置（5 个 yaml + 2 个 XML）；而 `RunEngine` 只 `new GameServerEngine(); start()`，零参数、无外部依赖，固定输出 `[RunEngine] READY <引擎类名>=<端口>` 供脚本解析。`windowbench --engine=external` 分进程/分机压测、`scripts/dev-run.bat|sh engine-demo`、`docs/reference/user-guide.md` 路径 B 均以此契约工作。
3. **模块内还混着与引擎无关的运维/联调工具**（`CheckPlatform`、`CommentStyleReport`、最小客户端），导致「示例」这个标签既不能概括它，也会误导新读者去读死代码。

**本规划的目标**不是删除 `engine-demo`，而是把它的定位从「示例扩展」改成「**裸引擎入口 + 部署自检工具箱**」，删掉零引用的死示例，并把文档口径一次性对齐。

## 2. 目标与非目标

**目标**：
- 明确「看实现 → `mainserver`；起裸引擎 / 部署自检 / 压测对端 → `engine-demo`」的单一口径；
- 删除 11 个零引用的死示例文件与对应的 `module-info` `opens`/`exports`，消除 JPMS 里为死类开设的反射口子；
- 完整保留裸引擎入口、日志绑定守卫、部署自检、`EngineMetrics` 样例与 actor 在线回收示例，并同步所有引用文档。

**非目标**：
- 不删除 `engine-demo` 模块，不改 `RunEngine` 的命令行契约与 `[RunEngine] READY` 输出协议；
- 不改 `engine` 的公开扩展点签名（`MessageHandlerBase` 的 `(byte, boolean, GameServerEngine)` 构造契约是反射扩展点，见 `engine/docs/06-backlog.md:469-480`）；
- 不迁 `client/*` 与 `CommentStyleReport`（列入 P4 单独评估，避免主线扩大回归面）；
- 不改任何 `mainserver` 业务代码、协议或配置。

## 3. 现状盘点与分类

`engine-demo` 主源码 **26 个 `.java` + 1 个 `log4j2.xml`**，测试 **4 个用例类 / 17 条**（`RateLoggingMetricsTest` 8、`LoggingBindingTest` 3、`UserOnlineLifecycleEntryTest` 3、`CheckPlatformTest` 3；与 `docs/history/plan-status.md` 的「engine-demo 17」一致）。按真实消费者分类：

| 类别 | 文件 | 消费者 / 证据 | 处置 |
|---|---|---|---|
| **A · 裸引擎入口与自检（保留并作为主定位）** | `demo/RunEngine.java`、`demo/CheckPlatform.java`、`demo/metrics/{RateLoggingMetrics,package-info}.java`、`src/main/resources/log4j2.xml`；测试 `LoggingBindingTest`、`CheckPlatformTest`、`RateLoggingMetricsTest` | `scripts/dev-run.bat:21,84`、`scripts/dev-run.sh:22,60`、`docs/reference/user-guide.md:67-92,1961,2046`、`windowbench/docs/04-own-engine-baseline.md:131-149`；`engine/src/main/java/.../TransportEventLoopGroups.java:215` 的降级告警直接指名 `CheckPlatform`；`engine/docs/07-frame-compression.md:424` 指向 `RateLoggingMetrics` | **保留**；`RunEngine --metrics` 是 `EngineMetrics` NOOP 零开销前提的显式开关，不得改为自注册 |
| **B · 外部接线示例（保留）** | `demo/actor/{UserOnlineLifecycleEntry,UserOnlineQuery,package-info}.java`、测试 `UserOnlineLifecycleEntryTest` | `actor-virtual/copilot-instructions.md:641,676`、`actor-virtual` 与 `actor-pool` 的 `ActorTypeEntry.java:393`、`ActorLifecyclePolicy.java:41`、`ActorSubjectOnlineTransitionTest.java:37` 均直接引用；`mainserver` 目前无等价的用户在线回收接线（`RoomActorRuntime` 只覆写 `mailboxLifecyclePolicyOf`） | **保留**；定位为「业务侧接线示例」，不放进清理范围 |
| **C · 死示例（删除）** | `demo/handler/{DemoMessageHandler,BenchmarkMessageHandler}.java`、`demo/extension/{DemoExtension,DemoSubExtension}.java`、`message/demo/{DemoMessageCreator,DemoMsgSeqGenerator,DemoRequest,DemoResponse}.java`、`message/benchmark/{BenchmarkMessageCreator,BenchmarkRequest,BenchmarkResponse}.java`（共 **11** 个文件） | 全仓 `.yaml/.yml/.xml/.properties` 零引用；全仓 `import` 仅模块内互引；4 个测试类均不触及它们。`engine/src/main/resources/config/*.yaml` 中亦无登记（仅有 `engine/docs/05-pitfalls.md:165` 提到的历史注释） | **P1 删除**，同步 `module-info.java` 的 4 条 `exports` 与 2 条 `opens` |
| **D · 联调客户端（保留，P4 评估）** | `client/{SimpleTcpBinaryClient,SimpleWebSocketClient}.java`、`client/admin/{Admin}.java`、`client/admin/admin/TcpBinaryAdmin.java`、`client/admin/websocket/WebSocketAdmin.java`（6 个文件） | 零 Java 代码消费者，但被 `engine-api/.../MyByteBuffer.java:37`、`engine/docs/04-protocol-and-logging.md:96`、`windowbench/README.md:581`、`windowbench/docs/01-principles-and-modes.md:61,101`、`windowbench/src/main/java/.../MessageCodec.java:31,58,429` 当作协议讲解参照；gson 依赖因 `SimpleWebSocketClient` 存在 | **主线保留**；P4 单独评估是否迁 `tools/` |
| **E · 离线工具（保留，P4 评估）** | `demo/tools/CommentStyleReport.java` | 仅类注释里的命令行用法，与引擎运行无关 | **主线保留**；P4 单独评估是否迁 `tools/` |

## 4. 分阶段施工

### P0 · 口径定稿与评审（本次交付）

- 评审本规划，确认 A/B 保留、C 删除、D/E 不进主线；
- 评审通过后把本文件在 `docs/plans/plan-todo.md` 与 `docs/history/plan-status.md` 登记为 📝 草案（按 `.trae/rules/plan-status-registration.md`）。

### P1 · 删除死示例与收窄 JPMS（核心改动）

1. 删除 §3 表 C 类 11 个文件。
2. `engine-demo/src/main/java/module-info.java` 同步删去：
   - `exports com.zyd.game.engine.demo.extension;`
   - `exports com.zyd.game.engine.demo.handler;`
   - `opens com.zyd.game.engine.demo.handler to com.zyd.game.engine;`
   - `opens com.zyd.game.engine.demo.extension to com.zyd.game.engine;`
   - 同时删除 `exports com.zyd.game.engine.message.demo;` / `exports com.zyd.game.engine.message.benchmark;` 与文件头「为什么有 opens」中指向示例类的表述；
   - 保留 `exports com.zyd.game.engine.demo.actor;`（B 类）与 `exports com.zyd.game.engine.demo.metrics;`（A 类）。
3. 用 `jdeps` 复核剩余 `requires` 与 `engine-demo/pom.xml` 依赖：`RunEngine` → `engine`，`CheckPlatform` → `io.netty.transport.classes.epoll`，`SimpleWebSocketClient` → `com.google.gson`，`RateLoggingMetrics` → `org.slf4j`。若无新增/失效依赖，`pom.xml` 不动（特别是 `log4j-slf4j2-impl` + `log4j-core` 两个 runtime 依赖与 `LoggingBindingTest` 必须原样保留）。
4. 同步 `engine/docs/05-pitfalls.md`：
   - §十二·二（145–153）：把「`engine-demo` 的 module-info 里 `opens` 两个包」改为通用规则——**被反射方自身声明 opens；当前仓库的示例类已删除，故 `engine-demo` 不再有 opens；若将来在新模块按类名反射实例化非 public 类，仍须由该模块自己 opens**；
   - §十二·三（156–169）：JPMS split package 的历史事实与改名结论保留，仅把「示例类的现行位置」标注为历史；
   - §十二·一/§十二·四涉及 `engine-demo` 的表述只改现行口径，不改历史实测记录。
5. 同步 `engine/docs/06-backlog.md:470`：反射构造契约的论证继续成立，把「`DemoMessageHandler` / `BenchmarkMessageHandler` 就按这个签名被反射构造」改为「该签名是公开反射扩展点，原 `engine-demo` 示例类已在 2026-12 清理，外部实现仍按此签名构造；`mainserver` 侧由 `ExtensionManager` 与各 `Extension` 承担实际接线」。`engine/docs/06-backlog.md.bak` 是历史备份，不动。
6. 同步 `engine/docs/02-architecture.md:221`：把「调用点共 6 处（... engine-demo 的 `Demo`+`Benchmark` 各 1）」更新为删后实测数，并注明历史调用点已清理。

**P1 验收**：
- `mvn -B -o -pl engine-demo -am test`：**17 条 / 0 失败**（4 个测试类与 C 类无依赖，数量不变）；
- `mvn -B -o -pl engine -am test` 中 `PackageStructureTest` 全绿（它校验 `module-info` 的 `exports` 与源码包严格一致，见 `engine/docs/02-architecture.md:221`）；
- 全仓检索 `DemoMessageHandler|BenchmarkMessageHandler|DemoExtension|DemoSubExtension|DemoRequest|BenchmarkRequest`，`src/main` 与 `*.yaml` 零命中（历史文档段落允许注明「已删除」）。

### P2 · 文档口径统一

把「示例扩展」的现行口径统一改成「裸引擎入口 + 部署自检工具箱」，并补一张「看什么去哪看」的对照表（见 §1）：

| 文件 | 现行口径要改的点 |
|---|---|
| `README.md:77,169-194,209-225` | 模块表描述；「启动独立引擎示例」保留 `RunEngine` 用法与 `--metrics`/`--seconds`，标题改为「启动裸引擎」；目标列表保留 `engine-demo` |
| `docs/reference/development-index.md:28` | 「示例扩展 + 可单独起引擎的入口」→「裸引擎入口 `RunEngine` + 部署自检 `CheckPlatform`；看业务接线去 `mainserver`」 |
| `docs/reference/user-guide.md:67-92,1961,1986,2046-2063` | 路径 B、`CheckPlatform`、`RateLoggingMetrics` 全部保留，仅把「`engine-demo` 里的示例」措辞改为「`engine-demo` 的裸引擎入口 / 样例指标」 |
| `engine/docs/03-config-and-transport.md:966`、`engine/docs/04-protocol-and-logging.md:96`、`engine/docs/07-frame-compression.md:424`、`engine/copilot-instructions.md:80`、`engine/docs/05-pitfalls.md:219,223,344,366` | `CheckPlatform` / `RateLoggingMetrics` / `SimpleWebSocketClient` / 构建顺序中仍有效的引用原样保留；仅把「示例模块」措辞改为「裸引擎与工具模块」，历史实测段落不动 |
| `actor-virtual/copilot-instructions.md:641`、`actor-virtual`/`actor-pool` 的 `ActorTypeEntry.java:393`、`ActorLifecyclePolicy.java:41` | B 类示例保留，可补一句「业务接线主实现见 `mainserver`」，不改路径 |
| `windowbench/README.md:581`、`windowbench/docs/01-principles-and-modes.md`、`windowbench/docs/04-own-engine-baseline.md:131-149,328,519-525`、`windowbench/src/test/.../RunOwnEngineBaseline.java:124,1388,1865` | `RunEngine` 入口与 `[RunEngine] READY` 契约一字不改；只把「示例模块」措辞改为「裸引擎模块」 |
| `pom.xml:90,125,168,231,440,638,755` | 模块清单与历史注释中 `engine-demo` 仍存在，无需改；仅把 §638 等现行说明里的「示例」措辞与 P0 口径对齐 |
| `engine/src/test/java/.../PackageStructureTest.java:72,82,343` | `SCOPES` 保留 `engine-demo`；注释里的「示例」措辞同步为「裸引擎入口模块」 |

**P2 验收**：`docs/reference/development-index.md`、`README.md` 与 `engine-demo` 各自 `package-info` 的定位描述一致；「示例扩展」在现行文档中不再指向已删类。

### P3 · 运行期与全量回归

| 验证项 | 命令 / 判据 |
|---|---|
| 裸引擎零参数启动 | `.\scripts\dev-run.bat engine-demo --metrics --seconds=3`（Linux：`./scripts/dev-run.sh ...`）；出现 `[RunEngine] READY <引擎类名>=<端口>`、`[RunEngine] 指标：已注册 RateLoggingMetrics`、`引擎已终止：true` |
| 日志绑定守卫 | `mvn -B -o -pl engine-demo test -Dtest=LoggingBindingTest` 3/3；`log4j2.xml` 与 runtime 绑定未动 |
| 部署自检 | `java -cp "<engine-demo + 依赖>" com.zyd.game.engine.demo.CheckPlatform`；Linux 无 epoll 时退出码 1，其余 0 |
| 压测对端连通 | `RunEngine` 常驻 + `windowbench` `--engine=external --mode=pingpong --transport=tcp --conns=2 --duration=3`，`errors=0`（按 `windowbench/docs/04-own-engine-baseline.md:144` 口径，仅证明通路，不作容量结论） |
| 全聚合回归 | `mvn -B -o test`；以 2026-12-25 的 **29 模块 BUILD SUCCESS**（`docs/history/plan-status.md` 依赖收敛收口基线）为对照，0 失败 |

### P4 · 独立的后续评估（不在本次施工范围）

- `client/*` 6 个最小联调客户端：若迁往 `tools/`，需同步 `engine-api/.../MyByteBuffer.java:37` 与 `windowbench` 的 5 处协议讲解引用，并复核 `engine-demo/pom.xml` 的 gson 依赖与 `module-info` 的 `requires com.google.gson` 是否可一并移除；
- `demo/tools/CommentStyleReport.java`：与引擎无关的离线统计工具，更适合 `tools/`；迁移成本低但收益仅为目录整洁，单独评审。

## 5. 风险与边界

1. **不能顺手删 `RateLoggingMetrics` 或改 `--metrics` 默认值**。`RunEngine.java:32-44` 明确写了：样例若自注册 `EngineMetrics`，会改变引擎默认零开销（`NOOP`）行为，导致帧压缩 T1 的基线无法复现。
2. **不能削弱 `LoggingBindingTest`**。它除了断言运行期绑定还**读 `engine-demo/pom.xml`** 防绑定被降成 `test` 作用域（`LoggingBindingTest.java:40-48`）；丢了它，`RunEngine` 会退化成「启动失败、上方无日志」。
3. **`CheckPlatform` 的类名是对外契约**。`engine` 的 `TransportEventLoopGroups.java:215` 把它写进降级告警文案，`docs/reference/user-guide.md:1961` 给出命令行；若将来迁移，必须同步这两处，否则告警指向不存在的类。
4. **`UserOnlineLifecycleEntry` 暂不可替代**。`actor-virtual`/`actor-pool` 文档与测试共 4 处以上直接引用它作为「只用公开类型完成业务接线」的编译证据；`mainserver` 当前没有等价的用户在线回收实现，因此 B 类必须留在 `engine-demo`。
5. **历史文档不重写**。`engine/docs/05-pitfalls.md` 中 JPMS 改名、日志器前缀变更、`docs/plans/done/classification-and-dependencies-2026-10-30.md:55` 的「engine-demo 24 文件」都是当时的实测快照，保留作演化历史；只在现行口径处加「已清理」标注。
6. **回归面控制**：P1 只删 C 类 11 个文件 + `module-info` 4 条 `exports`/2 条 `opens`，不碰 `pom.xml` 主依赖、不碰 4 个测试类、不碰 `windowbench` 的 `RunEngine` 契约；一旦 `PackageStructureTest` 或 `LoggingBindingTest` 变红，按单步回滚。

## 6. 验收标准汇总

- C 类 11 个文件删除，`module-info` 与之严格一致，`PackageStructureTest` 全绿；
- `engine-demo` 17 条测试 0 失败；`RunEngine` 裸跑输出 `[RunEngine] READY`，`CheckPlatform` 退出码可判定；
- `windowbench --engine=external` 与 `RunEngine` 连通且 `errors=0`；
- 全聚合 `mvn -B -o test` 0 失败；
- `README.md`、`docs/reference/development-index.md`、`engine/docs/` 与 `windowbench/docs/` 的现行口径全部指向「裸引擎入口 / 自检工具箱」，且明确「看实现去 `mainserver`」；
- 按 `.trae/rules/plan-status-registration.md` 在 `docs/history/plan-status.md` 登记实施日期与验收证据，并同步 `docs/plans/plan-todo.md` / `docs/plans/plan-done.md`；收口时把本文件移入 `docs/plans/done/`。

## 7. 实施记录（2026-12-26）

- **P1**：删除 C 类 11 个 `.java`（4 个空包一并移除）；`engine-demo/src/main/java/module-info.java` 删除 4 条 `exports` 与 2 条 `opens` 并重写文件头；同步 `engine-demo/package-info.java`、`demo/actor/package-info.java`、`engine-demo/pom.xml` 描述，以及 `engine/docs/02-architecture.md`、`05-pitfalls.md`、`06-backlog.md` 与 `engine/src/main/java/module-info.java` 的现行口径。
- **P2**：`README.md`、`docs/reference/development-index.md`（新增「看什么去哪看」对照表）、`engine/copilot-instructions.md`、`actor-virtual`/`actor-pool` 接线示例注释、`windowbench/docs/04-own-engine-baseline.md` 与根 `pom.xml` 口径对齐；`RunEngine` 契约、`LoggingBindingTest`、`RateLoggingMetrics`、`CheckPlatform` 与 B/D/E 类文件不动。
- **P3 验收**：
  - `mvn -B -o -pl engine-demo -am test`：`engine-demo` 17/17、`engine` `PackageStructureTest` 6/6，BUILD SUCCESS；`jdeps --module-path <deps> -s target/classes` 确认 `requires` 清单与改动前一致（无新增/失效依赖）。
  - `RunEngine --metrics --seconds=3`：`[RunEngine] READY TCPNettyEngine=61234`、`[RunEngine] 指标：已注册 RateLoggingMetrics`、`[RunEngine] 引擎已终止：true`。
  - `CheckPlatform`：Windows 11 预期 NIO，退出码 0（Linux 无 epoll 时退出码 1 的契约未改）。
  - `windowbench --engine=external --host=127.0.0.1 --port=<READY 端口> --mode=pingpong --transport=tcp --conns=2 --duration=3 --warmup=1`：失败=0（11380 往返/秒；按 §3 口径仅证明通路，不作容量结论）。
  - 全聚合 `mvn -B -o test`（29 reactor）与 `-Dmaven.test.failure.ignore=true` 全量收集：仅 2 条既有基线用例失败并在干净 HEAD 复跑证实**同样失败**、与本次清理无关 —— `actor-pool/ActorStatefulTest.shouldSerializeStateMutationWithoutBusinessLocks`（`MailboxFullException`）与 `gm-web/GmWebBundleTest.源码哈希与构建时一致`（前端 dist 哈希漂移）；其余 0 失败。
- **状态**：本文档移入 `docs/plans/done/`，并同步 `docs/plans/plan-todo.md`、`docs/plans/plan-done.md` 与 `docs/history/plan-status.md`。P4 `client/*` 与 `CommentStyleReport` 迁移仍留独立评估。