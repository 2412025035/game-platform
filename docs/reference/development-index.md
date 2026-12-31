# 开发索引（改什么 → 读哪里）

> 这份文档面向**要改这套代码的人**：每个模块的详细定位、每个改动方向的入口文档、文档分工。
> 只想把它跑起来 / 接客户端 / 改配置 / 排障 / 压测，看 `docs/reference/user-guide.md`（入口 + 目录；正文拆在 `docs/reference/user-guide/`）；
> 想了解工程定位、设计理念与技术亮点，看 `../README.md`。

## 1. 模块详细清单（是什么 + 什么时候看它）

| 模块 | 是什么 | 什么时候看它 |
|---|---|---|
| `base-util` | 最底层的通用工具（`com.zyd.game:base-util`，包 `com.zyd.game.base.util`）：字符串判空、MD5、前置校验、**结构化日志的形状**（`Logs` / `LogSink` / `LogLevel`，只定义事件名与字段，不输出）。**零第三方依赖**，只用 JDK | 要判空/摘要/参数校验；想知道「日志为什么是 event + 字段，而不是拼字符串」 |
| `config-tables` | **内容表生成代码与只读装载**（`com.zyd.game:config-tables`，包 `com.zyd.game.config.gen` / `.runtime` / `.problem`）：Luban 导出的强类型表（`gen`，禁止手改）、清单校验与装载（`runtime`：`ConfigManifest` / `ConfigTablesLoader` / `LoadedTable`）、一条配置问题（`problem.ConfigProblem`）。只依赖 `gson`，**不依赖** POI / 引擎 / 数据库 —— 所以能在启动链的连库之前装载 | 要加/改内容表；排查「配置加载失败」「哈希不符」「热更没生效」 |
| `config-schema` | **（已删除，2026-12-08）** 旧的描述符契约（`FieldSpec` / `SheetDescriptor` / `TypeDescriptor` / `TypeText` / `DescriptorParser`）随旧导表路径一起下线。唯一还需要的一条配置问题（`ConfigProblem`）已下沉到 `config-tables` 的 `com.zyd.game.config.problem`，导出与装载两侧共用 |
| `tools/config-export` | **导表工具**（`com.zyd.game:config-export`）：**Luban** 导出（`LubanExportMain` 调外部 Luban + 生成 `manifest.jsonl`）；`LubanStudioService` 供页面调用；运营参数工具 `ParamSnapshotMain`（Excel→`params.jsonl`）与 `ParamPublishMain`（→增量 SQL）。POI 只服务运营参数表读取，**不再有任何描述符/JSONL 导出代码**。**任何服务端模块都不得依赖它** | 要跑一次导出、发布运营参数、看校验报告 |
| `tools/sql-console` | **离线 SQL 控制台**（`com.zyd.game:sql-console`，包 `com.zyd.game.sql.console`）：本机 `127.0.0.1` 起一个页面（JDK `HttpServer` + 手写 HTML/JS，不调 node），连 MySQL / MariaDB 执行 SQL、看结果、导出 CSV；连接配置与历史在 `~/.zyd-sql-console/`。默认驱动 MariaDB Connector/J（LGPL-2.1），换 MySQL 原生驱动只往 `lib/` 放 jar 并在连接里填驱动类名。**另含「批量改结构」**：复用 `ops-toolkit` 的 `DdlScope` / `DdlTargetDiscovery` / `DdlExecutor`（与 `DdlBatchMain` 同一份代码，分片范围连资源库发现多实例）；代价是发行包约 70 个 jar / 26 MB。**只绑回环地址、不做认证**（理由见包注释） | 要临时查一张表、跑一条修正语句、把结果导出成 Excel 能打开的 CSV；要在页面上先看计划再批量改分片库结构 |
| `tools/proto-gen` | **协议产物生成**（`com.zyd.game:proto-gen`，包 `com.zyd.game.tools.protogen`）：读 `proto/` 下 `.proto` 的注释标签（`@req` / `@req-oneway` / `@resp` / `@push`，文件头 `@mapping` / `@ds-out`），校验成对关系与跨文件 cmd 重号，调 protoc 产出 `.ds` 与 `mapping/*.xml`；`--check` 只校验不写盘。**另带启动脚本**（`proto-gen.cmd` / `proto-gen-web.cmd`，本地界面默认 `127.0.0.1:8767`，与命令行共用同一套规则与退出码）。**不在 Maven 构建期执行**：离线构建不能有 protoc 前置，产物仍入库 | 改完 `.proto` 要重生成产物；想知道「cmd 为什么写在注释里」；`--check` 报不一致 |
| `ops-toolkit` | **运维 / 验证脚本**（`com.zyd.game:ops-toolkit`，包 `com.zyd.game.gameserver.ops`）：探针（启动/登录/基础设施/资源库）、离线 DDL（`ops.ddl`：分片库 `user_z*` / `zone_u*` 与单库 `resource` / `platform_*`）、资源库初始化、手写协议客户端。**随发布件交付，但不参与启动、只由人工执行**；`mainserver` 不依赖它。固定路径写进工作目录 `ops.properties`（模板 `ops.properties.example`），命令行只写本次不同的参数 | 要在生产上补一次表结构、跑一次只读核对、验证登录/管理通道 |
| `protobuf-support` | 协议层（`com.zyd.game:protobuf-support`，包 `com.zyd.game.protobuf.support`）：描述符池、cmd 映射池、动态 protobuf 消息、JSON 载荷 | 要理解「cmd 怎么变成一条消息」；为什么不再依赖外部协议封装 |
| `proto/`（目录，**不是** Maven 模块） | 全工程 `.proto` / `.ds` / `mapping/*.xml` 的**单一出处**；引擎、发行包、`windowbench` 与运维探针一律只认当前仓库的 `proto/` | 要改协议定义或排查协议加载 |
| `misc` | **领域公共库**（`com.zyd.game:misc`，包 `com.zyd.game.misc`）：区服目录、战区规则与预览、不可变已发布快照、发布/查询契约、周期发布、刷新与就绪判定（`warzone.sync`）、**跨角色共享的线上契约常量**（`key`：Redis key 拼装与前缀；`consts`：配置库键名、表达式构建器类型号、防沉迷口径）、**配置缓存**（`config`：`CommonConfig` / `PackageStateConfig` 的只读快照 + 周期刷新；只认 `ConfigRowSource` 端口，**连接由组合根注入、本模块不持有连接**）、**时间参数**（`time`：`TimeParam` / `TimeParamKey` / `TimeParamProvider`，表达式求值需要的上下文时间点）
，以及**玩法配置的版本与内容**（`gameplayconfig`：`GameplayConfigStore` 只读、`GameplayConfigPublisher` 整族换版；版本号由存储分配，客户端只比版本）。依赖数据层 `data-support`（读写配置表与对象存储），**不认识** engine / actor / mainserver。**不启引擎、不读时钟** | 要知道「活动分组怎么算」「节点怎么知道有新版本」「为什么某个活动被 NOT_READY 拦住」「配置键/Redis 前缀到底叫什么」「配置缓存多久刷新一次」「时间表达式要哪些上下文时间」「客户端怎么判断玩法配置要不要重新拉」 
| `rpc-core` | 跨进程调用的**传输底座**（`com.zyd.game:rpc-core`，包 `com.zyd.game.rpc.core`）：`.ds` → 描述符、方法构造、起服务（含拦截器）、连通道与 deadline。**零业务消息** | 要加一个新的服务器间协议面；排查 gRPC 握手/超时 |
| `server-rpc` | **服务器间互调协议面**（`com.zyd.game:server-rpc`，包 `com.zyd.game.rpc.warzone`）：战区的查询与发布（`warzone.proto` 唯一权威，Java 侧不生成 message 类）；另有 `com.zyd.game.rpc.warzone.store` 的**真实数据源**（`JdbcWarZoneStore` 发布记录、`JdbcWarZoneRuleSource` 每期规则三态、`JdbcZoneDirectorySource` 资源库→区服目录，表结构见 `db/schema/`），以及 `publish/` 的**发布角色组合根** `WarZonePublishRole` 与**常驻进程入口** `WarZonePublishProcess`（读 properties → 装配 → 等信号关闭）与 `consumer/` 的**三个消费者角色**；另有 `com.zyd.game.rpc.peer` 的**通用互调层**（操作名 + 上下文 + 字节负载，不含业务字段）与 `com.zyd.game.rpc.crossserver` 的**跨服 = 通用互调 + 可插拔路由**（`CrossServerRouter` / `WarZoneCrossServerRouter` / `CrossServerProcess`：固定战区版本、按路由分发、把结果带回 mainserver）。**只对内**，明文默认；**不声明 JDBC 驱动**（GPL，由部署方提供） | 要跨进程查/发战区；要起发布角色或游戏服/跨服/GM 的查询侧；改协议前先读它自己的 `README.md`（`.ds` 必须一起重生成） |
| `data-support` | **数据访问层**（`com.zyd.game:data-support`，模块名 `com.zyd.game.data`）：JDBC 薄封装（`com.zyd.game.jdbc`：连接、参数绑定、结果映射、事务回调）、连接池装配与驱动体检（`com.zyd.game.jdbc.pool`：`HikariPools` + `DriverPreflight`）、Redis 客户端（`com.zyd.game.redis`：节点表 / 单分片池 / 六条命令 / 跨进程锁）。依赖 HikariCP / Jedis / slf4j，**不依赖任何外部构件**。核心行为：驱动类名缺失或加载不到时不强制指定（JDBC 4 自动发现），但没有驱动认领 URL 前缀时当场失败；Redis 只支持单实例，多地址启动期失败。**不认识任何配置来源**（资源库 / XML / 命令行），连接与节点规格由调用方传入。2026-11-19 由 `jdbc-support` / `jdbc-pool` / `redis-support` 合并 —— 三者都是数据层操作，拆分会让每个消费方声明三行依赖 | 要写存储适配器、配连接池、接 Redis；想知道「事务为什么必须用回调拿 `Tx`」「换驱动只换 jar」「Redis 超时为什么和配置不一样」 |
| `actor-virtual` | 底层 Actor 运行时（`com.zyd.game:actor-virtual`，包 `com.zyd.game.actor`）—— **虚拟线程版**。谁都可以依赖它，它不依赖谁 | 要理解「请求怎么被串行化」 |
| `actor-pool` | 同一套 Actor 运行时的**线程池版**（`com.zyd.game:actor-pool`，包 `com.zyd.game.actor.pool`）：只有 mailbox 的执行载体不同（固定平台线程池，窗口被池大小封顶） | 需要固定平台线程数、不想让 actor 占虚拟线程时 |
| `engine-api` | 契约层：消息模型与抽象、会话/传输/处理器抽象、扩展点、日志出口 | 要写扩展、处理器、客户端 |
| `engine` | 引擎本体：传输（TCP / WebSocket / UDP / KCP）、会话、配置、请求链路 | 要部署、改配置、排障 |
| `engine-demo` | 裸引擎入口 `RunEngine` + 部署自检 `CheckPlatform`；看业务接线去 `mainserver` | 要在无外部依赖下起一个引擎进程、做部署自检或作压测对端 |
| `mainserver` | 游戏服**组合根**（`com.zyd.game:mainserver`，包 `com.zyd.game.gameserver`）：配置/常量/日志/调度/监控/DAO/Redis/ID/计数器/对象存储/热更/事件总线/在线用户/区服，以及**游戏服内的玩法命令入口与通用玩法模块装配**（如 `module.room` / `module.match` / `game.doudizhu`）；**不放玩法纯规则与跨进程可复用的玩法插件**（规则在 `misc` / `games/doudizhu-room`，`GameHandler` 由 `GamePlugins` 注册到 `RoomManager`）。玩法入口与 `extension.yaml` 是刻意保留的显式装配点，不做 `ServiceLoader` 自动发现或拓扑排序；入口 `ServerLauncher` **只有自有引擎**（`game-platform/engine`），没有「选引擎」参数；回滚 = 重新部署上一版发布件（无引擎选择参数）。外部构件已全部退出（见 `archive/plans/done/dependency-exit.md`）；历史盘点见 `archive/module-docs/mainserver/external-dependencies.md`；部署见 `mainserver/docs/own-engine-deployment.md`（§6 回滚约束；外部引擎退出与验收历史见 `archive/module-docs/mainserver/external-dependencies.md`、`archive/module-docs/mainserver/external-engine-exit-and-acceptance-2026-11.md`）；**战区消费侧**（`warzone` 包：把发布快照拉进本地缓存，由 `warzone.WarZoneExtension` 起停；跨服调用见 `crossserver.CrossServerGatewayExtension`，同样默认关闭），默认关闭）见同一文档 §4.1 | 要建一个新的游戏服；想知道还差哪些替换才能独立交付；想试自有引擎部署 |
| `windowbench` | 压测工具（承载量、Actor 窗口、自有引擎基准） | 要量「能扛多少」 |
| `gm` | **GM 管理端后端**（`com.zyd.game:gm`，包 `com.zyd.game.gm`）：独立进程、**纯 API**，Spring Boot 4.2 + JDK 25。管操作员身份、权限范围、预览审批与操作记录；**没有用户库存的写权限**（写侧在 `mainserver`，见 `docs/plans/todo/platform-refactor-plan-13-gm-and-item.md` 13.1 / 13.4）。页面不在本模块（见 `gm-web`），`/` 与 `/assets/**` 不再由它托管；跨域来源由 `gm.security.cors.allowed-origins` 显式放行。**战区工作台**（`warzone` 包：查版本 / 承载看板 / 发布承载方案 / 手工切主，走控制面 gRPC 不直连库）默认关闭（`gm.warzone.enabled`），页面待 `gm-web` 补。部署脚本与模板统一在模块根的 `gm/tools/`（`bin/` 启动与 `gm-tool` 部署工具、`conf/` 模板、`nginx/` 样例），`mvn package` 产出部署包 `target/gm-1.0.0-deploy.zip`（映射成包里的 `bin/`、`conf/`、`web/`、`nginx/`；部署工具 `GmDeploy` 提供 `init/hash/check`，守卫 `DeployKitTest` + `GmDeployTest`）。**它不继承本父 pom**（历史上是因为 Boot 4.2 的 slf4j 2.x 与本父 pom 的 1.7.36 混搭会在启动期崩；2026-12-01 父 pom 已升到 slf4j 2.0.20 + log4j2 2.26.1，障碍消失，但仍保持 Boot 父 pom —— 版本治理单一来源 + 回归要重做启动验证），代价与守卫见 `gm/pom.xml` 顶部注释 | 要加管理接口、操作审批、审计；想知道「GM 为什么不叫 mainserver 的一个 handler」 |
| `gm-web` | **GM 管理端前端**（`com.zyd.game:gm-web`）：独立部署的静态站点（Vue 3.5.48 + Element Plus 2.14.10，Vite 8）。`frontend/` 是源码，产物由 `frontend-maven-plugin` 在 Maven `generate-resources` 阶段生成到 `target/dist/`（不进仓库），再打包为 jar；运行时后端地址在 `config.js`。`GmWebBundleTest` 守住产物进入 jar 根且与生成目录一致 | 要改 GM 页面、登录表单、前端部署方式 |

**`tools/` 是聚合层**：装**离线**工具（导表工具、离线 SQL 控制台、协议产物生成工具）—— 它们在开发机 / 构建机上跑完就退出，
不随发布件到线上。`ops-toolkit` 不在 `tools/` 下：它随发布件交付到生产环境
（只是不参与启动、人工执行），所以与 `mainserver` 同级。新增离线工具放 `tools/`；
只构建离线工具链用 `mvn -pl tools/config-export,tools/sql-console,tools/proto-gen install`
（`-pl tools` 只构建聚合 pom，**不含**子模块）；构建线上运维脚本用 `mvn -pl ops-toolkit install`。
`windowbench` 也是工具，但它是独立交付件，仍留在顶层。

**「看什么去哪看」对照（引擎相关）**：

| 想看什么 | 去哪看 |
|---|---|
| 业务侧怎么真实接引擎（`Extension` / `ActorTypeEntry` / `EngineMetrics` 生产实现 / 进程入口） | `mainserver`（`ServerLauncher`、`MicrometerEngineMetrics` 与各 Extension） |
| 零外部依赖起一个裸引擎、`[RunEngine] READY` 契约、部署自检、样例指标 | `engine-demo`（`RunEngine` / `CheckPlatform` / `RateLoggingMetrics`） |
| 用户在线回收这类**业务侧接线示例**（只用公开类型） | `engine-demo` 的 `demo.actor` |
| 引擎内部实现、扩展点反射契约与踩坑 | `engine`（`engine/docs/`、`copilot-instructions.md`） |
| 压测对端与 `--engine=external` 连通方式 | `windowbench` + `engine-demo` 的 `RunEngine` |

### 1.1 模块文档状态（2026-12-29）

| 模块 | 现行开发入口 | 状态说明 | 已归档历史 |
|---|---|---|---|
| `engine` | `engine/copilot-instructions.md` → `engine/docs/01..07`、`06-backlog.md` | 现行；`01..07` 为 2026-10-17 拆分；2026-12-29 将 02/03/07 的大章节拆到子目录（`architecture/`、`config-and-transport/`、`frame-compression/`，入口保留现行汇总与目录） | `archive/module-docs/engine/udp-session-claim-2026-10-19.md`（UDP 认领设计稿）、`archive/module-docs/engine/backlog-history-2026-12-29.md`（06-backlog 完整历史版） |
| `mainserver` | `mainserver/docs/README.md` → `own-engine-deployment.md`、`result-codes.md`、`lifecycle-and-concurrency.md` | 现行；`lifecycle-and-concurrency.md` 保留现行规则，T04 验证证据已归档；`own-engine-deployment.md` 为入口（部署与判据；§4 可选 `-D` 拆到 `own-engine-deployment/`），外部引擎退出与验收记录已归档 | 10 份见 `archive/module-docs/mainserver/`（含 `lifecycle-concurrency-verification-2026-10.md`、`external-engine-exit-and-acceptance-2026-11.md`） |
| `windowbench` | `windowbench/copilot-instructions.md` → `windowbench/docs/01..05` | 现行；`02`/`03` 已于 2026-12-29 重写为通用手册并各拆子目录（`fleet-load/`、`results-and-config/`）；`README.md` 为入口（§0–§1，其余在 `windowbench/readme/`）；`04` 保留 §八/§十一 intro/§十一·四，`05` 保留 §七/§九（§十已归档） | `archive/module-docs/windowbench/02-fleet-load-legacy.md`、`archive/module-docs/windowbench/03-results-and-config-legacy.md`、`archive/module-docs/windowbench/06-kcp-timer-ab.md`、`archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md`、`archive/module-docs/windowbench/build-and-parity-history-2026-12-29.md` |
| `actor-virtual` / `actor-pool` | 各模块 `copilot-instructions.md`、`actor-virtual` 的 `actor-key-rules.md`（规则正文）、`actor-pool` 同包差异说明 | 现行；两份 `copilot-instructions.md` 已于 2026-12-29 精简为现行规则与踩坑记录（配置形态 `<Common>` / `<Lane>` / `<Type>`）；`actor-key-rules.md` 以 `actor-virtual` 为唯一正文，`actor-pool` 只保留差异并指向正文 | `archive/module-docs/actor-virtual/actor-stateful-design.md`（197 KB 历史设计与实测记录，保留 § 号供 Javadoc 引用）、`archive/module-docs/actor-virtual/actor-runtime-history.md`（从指令文档迁出的实测/基准/同步历史）、`archive/module-docs/actor-virtual/actor-key-rules-history-2026-12-29.md`（历史接入案例、已删维度概念与压力通道实测决策） |
| 其余模块 | `server-rpc/README.md`（入口 + `server-rpc/docs/` roles-and-data / crossserver-process）、`gm/README.md`（入口 + `gm/docs/` status-and-deploy / frontend-and-config）、`db/README.md`（入口 + `db/docs/` directory-conventions / execution-order）、`crossserver/README.md`、`proto/README.md`、`export/README.md`、`gm-web/README.md` 等 | 现行模块手册 | — |

> 状态口径：**现行** = 按文档施工；**含历史章节** = 头部变更块/代码为现行口径，正文历史段仅作背景；**已归档** = `archive/module-docs/` 只读参考（索引见 `archive/module-docs/README.md`）。长期参考文档另见 `docs/reference/user-guide.md`（+ `user-guide/`）、`database-schema.md`（+ `database/`）、`config-strategy.md`（+ `config-strategy/`）、`storage-modes.md`。

## 2. 我要做什么 → 看哪份文档

| 我要… | 看 |
|---|---|
| **想知道某份规划 / 设计文档做完了没有** | **`archive/plans/plan-done.md`（已完成）/ `docs/plans/plan-active.md`（未完成）**；完整状态与证据见 `archive/history/plan-status.md` |
| **把引擎跑起来 / 接客户端 / 改配置 / 排障 / 压测** | **`docs/reference/user-guide.md`（使用手册入口 + 目录，先看这份；正文按主题在 `docs/reference/user-guide/`）** |
| 改引擎内部（结构、生命周期、并发约定） | `engine/copilot-instructions.md` → `engine/docs/01..07` |
| 改压测工具 | `windowbench/copilot-instructions.md` → `windowbench/docs/01..05` |
| 改 Actor 运行时（虚拟线程版） | `actor-virtual/copilot-instructions.md` |
| 改 Actor 运行时（线程池版） | `actor-pool/copilot-instructions.md` |
| 改游戏服基础架构 / 查外部依赖退出 | `mainserver/docs/own-engine-deployment.md`、`mainserver/docs/lifecycle-and-concurrency.md`；外部依赖退出进度与证据见 `archive/plans/done/dependency-exit.md`；历史盘点（迁移边界 + 78 个外部包的优先级）见 `archive/module-docs/mainserver/external-dependencies.md` |
| **查 / 新增业务结果码（`resultConst` 线上契约）** | **`mainserver/docs/result-codes.md`**（46 个码、连续区间、已移除 id 表、`ValidateResult` 映射、管理通道另一套码） |
| 改战区规则 / 发布 / 节点刷新 | `misc/src/main/java/com/zyd/game/misc/warzone/sync/package-info.java`（拉取与就绪判定）+ `server-rpc/README.md`（协议面与 `.ds` 重生成） |
| **独立跨服服务器架构与两层自动分片（物理承载 + 逻辑战区 + 租约切主 + 实时/邮件双通道）** | **`archive/plans/done/cross-server-sharding-design-2026-12-07.md`**（定稿架构、规则调整数据语义、GM 工作台、P1~P4 实施任务书与执行 AI 防踩坑清单） |
| **合服单元归属 / 路由 / 登录与写闸 / 排空（P0 只读 + P1a 闸门 + P1b 租约源 + P1c 排空）** | `mainserver/src/main/java/com/zyd/game/gameserver/zone/placement/package-info.java`（快照/来源/状态/决策/排空/计数）+ `db/schema/06-resource.schema.sql`（`game_unit_lease`）+ `docs/reference/user-guide/tasks-gm-admin.md` §4.2 的 `placement_info` |
| **改 Actor 框架（执行资源分 lane / 下游扩展自定义 lane / 新增 actor 类型 / 按归属域批量关闭 actor）** | **模块约定**：`actor-virtual/copilot-instructions.md`（§三 默认配置与覆盖日志、§三·二 `ActorLane.define` + `LanePolicy` 扩展三件套与静态初始化重入坑）与 `actor-pool/copilot-instructions.md`；**设计**：`archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`（ActorType / ActorLane / ActorScope 三层正交、配置新形态、`ZoneResource→ZoneUnit` 清单）；**执行记录**：`archive/plans/done/actor-lane-and-scope-refactor-tasks-2026-12-09.md` |
| **跑一台独立跨服进程 / 接一个跨服玩法 / 排查 NOT_OWNER 与租约失效** | **`crossserver/README.md`**（配置键、`CrossFeatureModule` 接入、`WarZoneUnit` 回调语义、回源三通道端口） |
| **改 GM 战区工作台（看承载看板 / 发布承载方案 / 手工切主）** | `gm/src/main/java/com/zyd/game/gm/warzone/package-info.java`（接口契约、身份来源、状态码口径）+ `gm-web/frontend/src/views/WarZoneView.vue`（页面；Maven 构建期自动重建产物）+ `archive/plans/done/cross-server-sharding-design-2026-12-07.md` §11（P4 进度与结论）+ `docs/reference/database-schema.md` §4.6c（每个接口落到哪张表）；**默认关闭** `gm.warzone.enabled` |
| **改服务器间协议（`.proto`）** | **`proto/README.md`**（`.proto` 的单一出处与重生成命令）+ 消费模块自己的 README（`.ds` 必须一起重生成） |
| **建库 / 查表结构 / 初始化数据库** | 建表 SQL 在 **`db/schema/`**（`00-` 建库 / `10-` game-platform 自己的表 / `90-` 外部工程本地镜像；退役脚本在 `db/history/<日期>/`）；库组、初始化、校验与改表流程在 **`docs/reference/database-schema.md`**（入口）；每张表的清单按库在 **`docs/reference/database/`**（`platform-warzone.md` / `platform-config.md` / `platform-gm.md` / `platform-pay.md` / `user-shard-item.md` / `user-shard-mail.md` / `resource.md` / `external-tables.md`） |
| **在生产上补一次表结构 / 跑只读核对 / 验证登录或管理通道** | `ops-toolkit/`（`ops.properties.example` + 各入口的 `--help`）；DDL 的范围与退出码见 `docs/reference/user-guide/tasks-ops.md` §4.4 |
| **临时查库 / 跑一条 SQL / 把结果导出 CSV / 在页面上批量改分片库结构** | `tools/sql-console/`（`start-sql-console.cmd` 双击即用；发行包见其 `src/main/dist/README.md`）；使用手册 `docs/reference/user-guide/tasks-ops.md` §4.5 |
| 改 GM 页面 / 登录 / 前端部署 | `gm-web/README.md`（构建、`config.js`、同源与跨域两种接法、产物守卫） |
| **改界面语言 / 新增一条界面文案** | 四个可视化模块各自一份字典，互不共享：`gm-web/frontend/src/i18n.js`、`tools/config-export/frontend/src/i18n.js`、`tools/sql-console/src/main/resources/console/assets/sql-console-i18n.js`、`tools/proto-gen/src/main/resources/proto-gen/index.html`（内联）。默认中文，`zh` / `en` 必须同时补 key；前两个的产物由 Maven 构建期自动重建 |
| GM 的规划与边界（权限/审计/RPC/分阶段交付） | `docs/plans/todo/platform-refactor-plan-13-gm-and-item.md`（原任务书 §13） |
| 物品共享模型、用户归属与可靠写入 | `archive/plans/done/generic-item-system-2026-11-24.md`；`misc` 共享定义/值对象，游戏服拥有库存，GM/跨服不直写；投递语义见 `archive/plans/done/reliable-delivery-design-2026-11-24.md` |
| **决定某张表能不能延迟刷 / 新增一张需要缓存的表 / 改落库顺序** | **`docs/reference/storage-modes.md`**（三种写模式、决策树、不变量、outbox、崩溃窗口、新增表的步骤） |
| **加/改策划配置表（物品、武将、掉落…），或决定某份配置该放文件还是数据库** | **`docs/reference/config-strategy.md`**（入口 + 目录：三层分法 §2、Excel 表头 §4、拆分 §5、校验 §8、运营参数 §9、产物 §12；正文分主题在 `docs/reference/config-strategy/`）+ **`export/luban/README.md`**（Luban 工程结构、加表流程、导出命令）；服务端怎么接：`-Dcom.zyd.game.configDir`，见 `mainserver/docs/own-engine-deployment.md` §4.4 |
| **运营参数：改一个值 / 一键发布一份 `params.jsonl` / 排查「推了没生效」** | `docs/reference/user-guide/config-game.md` §3.5a（导出与发布三条路径）+ `docs/reference/user-guide/tasks-gm-web.md` §4.3（GM 接口与配置键）+ `docs/reference/database/platform-config.md` §4.6e（三张表与各自的写者）+ `misc` 的 `com.zyd.game.misc.configparam.publish` 包注释（两个写入器的分工） |
| **GM 可改的通用配置该放哪层（环境 / 业务 / 活动运行参数）、哪些项不能进库** | **`docs/reference/config-strategy/ops-params.md` §9.3**（ENV / BIZ 两类 Scope 的定稿：生效方式、`RestartRequired`、`ValueType`、禁止进库清单、版本行轮询）。这是唯一出处，`docs/reference/database/platform-config.md` §4.6e 只指过来 |
| **GM 上传「导出后的表」整表替换活动参数表** | `docs/reference/user-guide/tasks-gm-web.md` §4.3 的「读表刷库」+ `gm` 的 `com.zyd.game.gm.tablerefresh` 包注释（表名=文件名、列严格匹配、一表一事务） |
| **部署 mainserver（自有引擎）** | `mainserver/docs/own-engine-deployment.md`（五个 yaml + 七个 `-D` + 判据 + 回滚） |
| **接 Prometheus / 配告警 / 看看板** | `deploy/monitoring/README.md`（抓取、规则口径、compose profile）+ `mainserver/docs/own-engine-deployment/option-flags-ops.md` §4.8（指标出口与安全红线） |
| **起一个生产 mainserver 进程** | `mainserver/src/main/dist/mainserver.bat` / `.sh`（部署根布局、环境变量都写在脚本头部；说明见 `mainserver/docs/own-engine-deployment.md` §5） |
| 知道第三方代码从哪来、什么许可 | `THIRD-PARTY-LICENSES.md`（本目录下；KCP 是 MIT 移植） |
| 要分发、要合规审查 | `LICENSE`（AGPL-3.0 全文）+ `NOTICE`（归属声明）+ `COMMERCIAL-LICENSE.md`（何时要付费）+ `CLA.md`（贡献者）+ `THIRD-PARTY-LICENSES.md` + 含 EPL 构件时的 `EPL-2.0.txt`（都在本目录） |

## 3. 文档分工（别混）

- `docs/reference/user-guide.md`（入口 + 目录，正文在 `docs/reference/user-guide/`）：**使用**手册 —— 怎么用、看到什么现象改什么。
- 各模块 `copilot-instructions.md` + `docs/`：**开发**文档 —— 为什么这样实现、不变量、踩过的坑。
- `archive/module-docs/`：模块内已结束的历史开发记录 —— 只读参考，不作现行口径（见 `archive/module-docs/README.md`）。
- 源码 javadoc：**就近**说明 —— 某个类/方法的边界。

三者不重复：同一件事只写一处。

## 4. 构建与验证注意

- **聚合构建**：`cd game-platform && mvn -B install`（JDK 25）。Maven 按模块依赖拓扑排序，
  `<modules>` 的声明顺序只是初始顺序。
- **改 `actor-virtual` / `actor-pool` 后必须重装 `engine`**：`engine` 依赖本地仓库里的
  `com.zyd.game:actor-virtual` jar，不是源码。只重建 `engine` 会继续跑旧 jar ——
  现象是「改了没生效」，而构建输出全是 SUCCESS。用聚合构建即可避免。
- **`windowbench` 的 8 个契约用例类只认当前仓库的 `proto/`**（已入库，正常检出全执行），
  不再依赖外部工程 `target/generated-sources/proto_desc_set`。见 `windowbench/docs/05-build-and-parity.md`。
- **不需要先构建仓库根的 `server/`**（2026-11-23 实测）：外部私有构件已于 2026-11-17/19 全部退出，
  把 `game-platform/` 复制到没有 `server/` 兄弟目录的位置跑 `mvn -o install` 仍 BUILD SUCCESS，
  证据见 `platform-results/2026-11-23_t07-no-server/`。`server/` 只是参考代码。
