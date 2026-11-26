# platform —— 自有引擎与压测工具

本目录是**作者自有、长期维护**的模块（`server/` 下的 `上游*` 不属于本工程，最终会被移除）。

## 仓库布局（两个仓库，不是一个）

| 仓库 | 可见性 | 内容 |
|---|---|---|
| `platform/`（本仓库） | 公开 | 源码、构建、许可文件、文档、建库脚本 |
| `platform-results/`（**平级目录，独立仓库**） | **私有** | 一次运行一个目录的**留底**：日志、结果表、当时的配置副本、结论 |

**为什么拆开**：`platform-results/` 里是原始运行产物（含内网地址、当时的配置副本、旧源码快照），
不适合随源码公开；而源码侧只需要「能指着它说证据在哪」。

**引用写法**：文档与 javadoc 里一律写 `platform-results/<时间戳>-<主题>/`（不带 `../`），
因为它相对的是「仓库的平级目录」而不是某个文件的位置 —— 写 `../` 会随文档所在深度变化。
`windowbench/results/` 是**另一回事**（压测工具自己的输出目录，运行时生成），不要混。

| 模块 | 是什么 | 什么时候看它 |
|---|---|---|
| `base-util` | 最底层的通用工具（`com.zyd.game:base-util`，包 `com.zyd.game.base.util`）：字符串判空、MD5、前置校验、**结构化日志的形状**（`Logs` / `LogSink` / `LogLevel`，只定义事件名与字段，不输出）。**零第三方依赖**，只用 JDK | 要判空/摘要/参数校验；想知道「日志为什么是 event + 字段，而不是拼字符串」 |
| `protobuf-support` | 协议层（`com.zyd.game:protobuf-support`，包 `com.zyd.game.protobuf.support`）：描述符池、cmd 映射池、动态 protobuf 消息、JSON 载荷 | 要理解"cmd 怎么变成一条消息"；为什么不再依赖 `protobuf3-wrapper` |
| `proto/`（目录，**不是** Maven 模块） | 自有 `.proto` 的**单一出处**（`warzone.proto` / `peer.proto`）；产出的 `.ds` 仍放在消费模块的 `src/main/resources/` 里入库。仓库根的 `proto/` 是外部工程的检出，与本目录无关 | 要改服务器间协议；想知道「`.proto` 为什么不放在 `server-rpc` 里」 |
| `misc` | **领域公共库**（`com.zyd.game:misc`，包 `com.zyd.game.misc`）：区服目录、战区规则与预览、不可变已发布快照、发布/查询契约、周期发布、刷新与就绪判定（`warzone.sync`）、**跨角色共享的线上契约常量**（`key`：Redis key 拼装与前缀；`consts`：配置库键名、表达式构建器类型号、防沉迷口径）、**配置缓存**（`config`：`CommonConfig` / `PackageStateConfig` 的只读快照 + 周期刷新；只认 `ConfigRowSource` 端口，**连接由组合根注入、本模块不持有连接**），以及**时间参数**（`time`：`TimeParam` / `TimeParamKey` / `TimeParamProvider`，表达式求值需要的上下文时间点），以及**玩法配置的版本与内容**（`gameplayconfig`：`GameplayConfigStore` 只读、`GameplayConfigPublisher` 整族换版；版本号由存储分配，客户端只比版本）。依赖数据层 `data-support`（读写配置表与对象存储），**不认识** engine / actor / mainserver。**不启引擎、不读时钟** | 要知道"活动分组怎么算""节点怎么知道有新版本""为什么某个活动被 NOT_READY 拦住""配置键/Redis 前缀到底叫什么""配置缓存多久刷新一次""时间表达式要哪些上下文时间""客户端怎么判断玩法配置要不要重新拉" |
| `rpc-core` | 跨进程调用的**传输底座**（`com.zyd.game:rpc-core`，包 `com.zyd.game.rpc.core`）：`.ds` → 描述符、方法构造、起服务（含拦截器）、连通道与 deadline。**零业务消息** | 要加一个新的服务器间协议面；排查 gRPC 握手/超时 |
| `server-rpc` | **服务器间互调协议面**（`com.zyd.game:server-rpc`，包 `com.zyd.game.rpc.warzone`）：战区的查询与发布（`warzone.proto` 唯一权威，Java 侧不生成 message 类）；另有 `com.zyd.game.rpc.warzone.store` 的**真实数据源**（`JdbcWarZoneStore` 发布记录、`JdbcWarZoneRuleSource` 每期规则三态、`JdbcZoneDirectorySource` 资源库→区服目录，表结构见 `db/`），以及 `publish/` 的**发布角色组合根** `WarZonePublishRole` 与**常驻进程入口** `WarZonePublishProcess`（读 properties → 装配 → 等信号关闭）与 `consumer/` 的**三个消费者角色**；另有 `com.zyd.game.rpc.peer` 的**通用互调层**（操作名 + 上下文 + 字节负载，不含业务字段）与 `com.zyd.game.rpc.crossserver` 的**跨服 = 通用互调 + 可插拔路由**（`CrossServerRouter` / `WarZoneCrossServerRouter` / `CrossServerProcess`：钉死战区版本、按路由分发、把结果带回 mainserver）。**只对内**，明文默认；**不声明 JDBC 驱动**（GPL，由部署方提供） | 要跨进程查/发战区；要起发布角色或游戏服/跨服/GM 的查询侧；改协议前先读它自己的 `README.md`（`.ds` 必须一起重生成） |
| `data-support` | **数据访问层**（`com.zyd.game:data-support`，模块名 `com.zyd.game.data`）：JDBC 薄封装（`com.zyd.game.jdbc`：连接、参数绑定、结果映射、事务回调）、连接池装配与驱动体检（`com.zyd.game.jdbc.pool`：`HikariPools` + `DriverPreflight`）、Redis 客户端（`com.zyd.game.redis`：节点表 / 单分片池 / 六条命令 / 跨进程锁）。依赖 HikariCP / commons-beanutils / Jedis / slf4j，**不依赖任何外部构件**。核心行为：驱动类名缺失或加载不到时不强制指定（JDBC 4 自动发现），但没有驱动认领 URL 前缀时当场失败；Redis 只支持单实例，多地址启动期失败。**不认识任何配置来源**（资源库 / XML / 命令行），连接与节点规格由调用方传入。2026-11-19 由 `jdbc-support` / `jdbc-pool` / `redis-support` 合并 —— 三者都是数据层操作，拆开会让每个消费方声明三行依赖 | 要写存储适配器、配连接池、接 Redis；想知道「事务为什么必须用回调拿 `Tx`」「换驱动只换 jar」「Redis 超时为什么和配置不一样」 |
| `actor-virtual` | 底层 Actor 运行时（`com.zyd.game:actor-virtual`，包 `com.zyd.game.actor`）—— **虚拟线程版**。谁都可以依赖它，它不依赖谁 | 要理解"请求怎么被串行化" |
| `actor-pool` | 同一套 Actor 运行时的**线程池版**（`com.zyd.game:actor-pool`，包 `com.zyd.game.actor.pool`）：只有 mailbox 的执行载体不同（固定平台线程池，窗口被池大小封顶） | 需要固定平台线程数、不想让 actor 占虚拟线程时 |
| `engine-api` | 契约层：消息模型与抽象、会话/传输/处理器抽象、扩展点、日志出口 | 要写扩展、处理器、客户端 |
| `engine` | 引擎本体：传输（TCP / WebSocket / UDP / KCP）、会话、配置、请求链路 | 要部署、改配置、排障 |
| `engine-demo` | 示例扩展 + **可单独起引擎的入口** `RunEngine` | 要在本机起一个引擎进程 |
| `mainserver` | 游戏服**基础架构层**（`com.zyd.game:mainserver`，包 `com.zyd.game.gameserver`）：配置/常量/日志/调度/监控/DAO/Redis/ID/计数器/对象存储/热更/事件总线/在线用户/区服。**不含任何玩法业务**；入口 `ServerLauncher` **只有自有引擎**（`platform/engine`）：外部引擎路径已于 2026-11-16 下线，
`--engine=mixed` 会被明确拒绝；回滚是「用旧部署」（原 jar + `msadmin.bat`，未改动）。
外部构件的清单与替换顺序见该模块自己的 `docs/external-dependencies.md`；部署见 `mainserver/docs/own-engine-deployment.md`（§6 讲回滚与外部路径的退出进度）；**战区消费侧**（`warzone` 包：把发布快照拉进本地缓存，由引擎级组合根 `runtime.EngineRuntimeExtension` 起停（跨服调用见 `crossserver.CrossServerGateway`，同样默认关闭），默认关闭）见同一文档 §4.1 | 要建一个新的游戏服；想知道还差哪些替换才能独立交付；想试自有引擎部署 |
| `windowbench` | 压测工具（承载量、Actor 窗口、自有引擎基准） | 要量"能扛多少" |
| `gm` | **GM 管理端**（`com.zyd.game:gm`，包 `com.zyd.game.gm`）：独立进程，Spring Boot 4.2 + JDK 25。管操作员身份、权限范围、工具页面、预览审批与操作记录；**没有用户库存的写权限**（写侧在 `mainserver`，见 `docs/platform-refactor-plan.md` 13.1 / 13.4）。**它不继承本父 pom**（Boot 4.2 要求 slf4j 2.x，与本父 pom 钉的 1.7.36 混搭会在启动期崩），代价与守卫见 `gm/pom.xml` 顶部注释 | 要加管理页面、操作审批、审计；想知道「GM 为什么不叫 mainserver 的一个 handler」 |

---

## 1. 我要做什么 → 看哪份文档

| 我要… | 看 |
|---|---|
| **把引擎跑起来 / 接客户端 / 改配置 / 排障 / 压测** | **`docs/user-guide.md`（使用手册，先看这份）** |
| 改引擎内部（结构、生命周期、并发约定） | `engine/copilot-instructions.md` → `engine/docs/01..06` |
| 改压测工具 | `windowbench/copilot-instructions.md` → `windowbench/docs/01..05` |
| 改 Actor 运行时（虚拟线程版） | `actor-virtual/copilot-instructions.md` |
| 改 Actor 运行时（线程池版） | `actor-pool/copilot-instructions.md` |
| 改游戏服基础架构 / 查外部依赖的替换顺序 | `mainserver/docs/external-dependencies.md`（迁移边界 + 78 个外部包的优先级） |
| 改战区规则 / 发布 / 节点刷新 | `misc/src/main/java/com/zyd/game/misc/warzone/sync/package-info.java`（拉取与就绪判定）+ `server-rpc/README.md`（协议面与 `.ds` 重生成） |
| **改服务器间协议（`.proto`）** | **`proto/README.md`**（`.proto` 的单一出处与重生成命令）+ 消费模块自己的 README（`.ds` 必须一起重生成） |
| **建库 / 查表结构 / 初始化数据库** | 建表 SQL 在 **`db/`**（`00-` 建库 / `10-` platform 自己的表 / `90-` 外部工程本地镜像）；清单、库组、初始化与校验步骤在 **`docs/database-schema.md`** |
| 规划自有 GM 模块（尚未新增） | `docs\platform-refactor-plan.md` §13：独立管理应用、权限/审计、RPC 与分阶段交付 |
| 物品共享模型、用户归属与可靠写入 | `docs\generic-item-system-2026-11-24.md`；`misc` 共享定义/值对象，游戏服拥有库存，GM/跨服不直写；投递语义见 `docs\reliable-delivery-design-2026-11-24.md` |
| **把 mainserver 部署到自有引擎上（`--engine=own`）** | `mainserver/docs/own-engine-deployment.md`（五个 yaml + 七个 `-D` + 判据 + 回滚） |
| **起一个生产 mainserver 进程** | `mainserver/src/main/dist/mainserver.bat` / `.sh`（部署根布局、环境变量、`--engine=` 与 `MS_ENGINE` 都写在脚本头部；说明见 `own-engine-deployment.md` §5） |
| **把缺省运行入口切到自有引擎（T05）** | `mainserver/docs/own-engine-switch-checklist.md`（切换前 6 条验证 + 两处改动 + 一行回滚） |
| 知道第三方代码从哪来、什么许可 | `THIRD-PARTY-LICENSES.md`（本目录下；KCP 是 MIT 移植） |
| 要分发、要合规审查 | `LICENSE`（AGPL-3.0 全文）+ `NOTICE`（归属声明）+ `COMMERCIAL-LICENSE.md`（何时要付费）+ `CLA.md`（贡献者）+ `THIRD-PARTY-LICENSES.md`（都在本目录） |

---

## 0. 许可：AGPL-3.0 + 商业授权（双许可）

> **范围：只有本目录（`platform/`）适用这套许可。** 仓库根下其它目录（`server/` 等）是为参考
> 而放入的第三方代码，版权归各自作者，**不受本许可约束**。所以许可文件都放在本目录里，
> 而不是仓库根。

**目标：个人/小团队免费，企业付费。** Apache-2.0 做不到这件事——它一旦授权出去就收不回来。
所以换成**双许可**：

| | AGPL-3.0（默认，免费） | 商业授权（付费） |
|---|---|---|
| 能否闭源 | ❌ | ✅ |
| 通过网络提供服务时 | ❌ 必须向用户提供对应源码（第 13 条） | ✅ 无义务 |
| 谁适合 | 个人、研究、开源项目、能接受开源义务的团队 | 商业产品、需保密的私有改造 |

**为什么是 AGPL 而不是 GPL**：本项目的形态是**服务端引擎**——企业把它部署在自己机器上、
通过**网络**给玩家服务。GPL 的触发条件是"分发"，SaaS 不分发，等于白送；
AGPL 第 13 条把"通过网络提供服务"也算进来，这才有客观的付费触发条件。

**为什么仍然算开源**：AGPL-3.0 是 OSI 认证许可，可以正当称"开源"；PolyForm / BSL 那类
只能叫 source-available，很多渠道与社区直接排斥。

**代价（写下来，避免后来者以为没权衡）**：很多企业法务直接禁用 AGPL，这部分客户会**流失**
而不是转化成付费客户；个人用户改了代码并对外提供服务同样要开源；社区贡献会变少。

**四条硬约束**（改依赖 / 收贡献前必读）：

| 约束 | 说明 / 典型陷阱 |
|---|---|
| 依赖必须与 **AGPL-3.0** 兼容 | Apache-2.0 / MIT / BSD-3-Clause 可以；**GPL-2.0-only 不行**（这正是当初必须删掉 GPL-2.0 的 MySQL 驱动的原因） |
| 新增依赖前确认它有 `<licenses>` | **没有声明许可证 = 默认保留所有权利 = 不可再分发**。已删掉的 `上游通用库:*` 与 `com.上游.protocol:*` 就是这一类 |
| **外部贡献必须签 `CLA.md`** | 双许可的前提是"版权人能把同一份代码按商业条款再授权"。一旦有人按 AGPL 贡献而没签 CLA，那段代码就**永远**不能用于商业授权（DCO 不够） |
| JDBC 驱动**默认打包 MariaDB**，MySQL 驱动仍由部署方自备 | 默认带 `org.mariadb.jdbc:mariadb-java-client`（**LGPL-2.1**，两种授权下都能随包分发）。MySQL Connector/J 是 GPL-2.0 + FOSS 例外 —— 以 AGPL 分发时 8.0.x 的 Universal FOSS Exception 覆盖得住，但它**明确不覆盖「与非 FOSS 软件一起分发」**，即商业授权版不能带。换回 MySQL 原生驱动 = 放 jar + 改两处驱动类名（`Resource_Driver` 与 resource 库 `ResourceConf.Driver`），URL 不用动。详见 `docs/user-guide.md` §驱动 |

`<licenses>` 只写在父 `pom.xml` 一处（Maven 继承给全部 13 个模块，改一处不会漂移），
里面同时列了 AGPL-3.0 与"Commercial License (by request)"两条。

> **分发时这几份要一起给**：`LICENSE` + `NOTICE` + `COMMERCIAL-LICENSE.md`
> （+ `THIRD-PARTY-LICENSES.md`）。AGPL-3.0 第 4/5 条要求接收方拿到许可证副本；
> MIT 要求保留 KCP 的版权与许可声明。

> **部署成对外服务时**（这是 AGPL 与其它开源许可最大的差别）：AGPL-3.0 第 13 条要求
> 你向**通过网络与它交互的用户**提供**对应源码**（含你的修改）。做不到，就需要商业授权。


> **文档的分工**（别混）：`docs/user-guide.md` 是**使用**手册（怎么用、看到什么现象改什么）；
> 各模块的 `copilot-instructions.md` + `docs/` 是**开发**文档（为什么这样实现、不变量、踩过的坑）；
> 源码里的 javadoc 是**就近**说明（某个类/方法的边界）。三者不重复：同一件事只写一处。

---

## 2. 构建（一条命令）

**前置**：JDK 25（父 pom 的 `maven.compiler.release` 是 25）。

```bash
cd platform
mvn -B install
```

实际构建顺序（Maven 按模块间依赖拓扑排序；`<modules>` 的声明顺序只是初始顺序）：
`base-util → data-support → misc → rpc-core → server-rpc → protobuf-support → actor-virtual → actor-pool → engine-api → engine → engine-demo → mainserver → windowbench → gm`。

> **不再需要先构建仓库根的 `server/`**（2026-11-23 实测）：外部构件（`com.cokutau.*`）已于
> 2026-11-17/19 全部退出，`platform/` 的聚合构建只依赖公共库（HikariCP / Jedis / log4j / Netty / gRPC 等）。
> 把 `platform/` 源码复制到**没有 `server/` 兄弟目录**的位置跑 `mvn -o install` → BUILD SUCCESS，
> 证据见 `platform-results/2026-11-23_t07-no-server/`。
> `server/` 现在只是**参考代码**（不属于本工程、也不在 AGPL 范围内）。
>
> **唯一的例外是 `windowbench` 的 9 个用例类**：它们要读外部业务服工程生成的
> `target/generated-sources/proto_desc_set`（不在任何 jar 里）。纯 `platform/` 检出时这些类
> **显式跳过**（`Assume`，报告里记为 skipped）；要用完整验证时
> `-Dwindowbench.proto.descSet=<目录>` 指过去。见 `windowbench/docs/05-build-and-parity.md`。

> **改 `actor-virtual` / `actor-pool` 之后必须重装 `engine`**：`engine` 依赖的是本地仓库里的
> `com.zyd.game:actor-virtual` jar，不是源码。只重建 `engine` 的话跑的是旧 jar ——
> 现象是"改了没生效"，而构建输出全是 SUCCESS。
> `cd platform && mvn -B install` 会按顺序处理，所以用聚合构建就不会踩到。
> （`engine` 只依赖 `actor-virtual`；`actor-pool` 目前没有生产消费方。）

---

## 3. 最短的上手路径

```bash
# ① 先看到数字（零前置：压测工具自己写配置、自己起引擎）
cd windowbench
mvn -q test-compile
mvn -q dependency:build-classpath -Dmdep.outputFile=cp.txt
java -cp "target/test-classes;target/classes;$(Get-Content cp.txt -Raw)" `
     com.zyd.game.windowbench.tools.RunOwnEngineBaseline `
     --mode=pingpong --transport=tcp --conns=4 --duration=5 --warmup=2 --repeat=3

# ② 起一个自己的引擎进程
cd ../engine-demo
mvn -q dependency:build-classpath -Dmdep.outputFile=cp.txt
java -Dcom.zyd.game.engine.configPath=<配置目录> `
     -Dcom.zyd.game.engine.workspaceConfigPath=<配置目录>/workspace.yaml `
     -Dcom.zyd.game.engine.protoDescSetPath=<proto 目录> `
     -Dcom.zyd.game.engine.protoMappingPath=<proto 目录> `
     -cp "target/classes;$(Get-Content cp.txt -Raw)" `
     com.zyd.game.engine.demo.RunEngine
```

细节（配置键表、认领协议、排障表、已知边界）全在 **`docs/user-guide.md`**。
第 ① 步跑出来的 `platform-results/<时间戳>-.../engine-config/` 是**实测能跑起来**的配置，
可以直接拷走当模板。

---

## 4. 三条最容易踩的坑

1. **日志绑定必须由运行方提供**（引擎只用 SLF4J 门面）。没有绑定时的现象是
   "引擎启动失败，但上方一行日志都没有" —— 因为失败消息本身也被 NOP logger 吞掉了。
   `engine-demo` 已自带 log4j2，并由 `LoggingBindingTest` 守着（含"依赖被降成 test 作用域"这种
   "测试绿、运行时炸"的退化）。
2. **配置路径只来自系统属性**，不从 classpath 猜。改了不生效时先看启动日志里打出来的 `configPath`。
3. **UDP / KCP 是两条通道**：可靠通道（TCP/WS）登录拿凭证 → 数据通道认领。
   不做认领，数据通道上连心跳都收不到（引擎整包丢弃）。
