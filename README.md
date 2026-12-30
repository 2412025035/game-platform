# game-platform

**自研、可独立交付、可渐进接入的游戏服务端底座。**

覆盖 Actor 运行时、网络引擎、动态协议、服务器间 RPC、数据访问、游戏服基础架构、
登录网关、独立跨服宿主，以及配置与协议工具链、压测工具和 GM 管理端。

根 POM 聚合 24 个顶层模块（其中 `tools` 与 `games` 是聚合 POM），`tools` 下另有 3 个工具模块、
`games` 下另有 1 个玩法插件模块（纯规则与房间适配合一），共 28 个被聚合模块（不含根 POM 自身）。`gm` 与 `loginserver` 使用 Spring Boot 父 POM，
但同样纳入聚合构建。
项目只依赖许可证明确的公开第三方库，不依赖私有仓库构件；Luban、`protoc` 等外部工具
只在重新生成配置或协议产物时需要。

## 设计理念

- **分层单向依赖**：底层模块不依赖上层。Actor 运行时只依赖 SLF4J，通用工具零第三方依赖，
  因此可以被独立复用。
- **契约先行**：协议、配置字段、版本号各自只有一个权威出处。自有 `.proto` 集中在 `proto/`，
  Java 侧使用动态消息，不生成消息类；内容表结构与校验写在 Luban 定义中，Excel 只填数据。
- **默认安全，配置必须生效**：传输加密默认关闭；一旦配置 TLS 或 KCP AEAD，缺少证书或密钥
  就启动失败并指出具体端点与配置项，不静默退回明文。
- **失败要响亮**：关键配置缺失、区服目录为空、驱动无法认领 JDBC URL、租约参数矛盾等问题
  在启动期明确报错，不把故障推迟到首次玩家请求。
- **观测驱动，显式额度**：Actor 按类型、lane 与 scope 组织执行资源，通过观测数据调整额度；
  同一会话或用户的请求在串行上下文中执行，并发边界尽量不依赖散落的锁。
- **生命周期可验证**：扩展按配置顺序启动、按严格逆序关闭；先停止接收与迁移流量，再排空，
  最后关闭下游。关键顺序有自动化测试和真实进程验证。
- **状态所有权清晰**：账号、用户与玩家资产由 `mainserver` 持有；登录网关和 GM 通过内部契约
  请求，不直接写玩家分片库；跨服宿主不直连玩家分片库。

## 技术特性

- **双 Actor 运行时**：虚拟线程版与固定线程池版共享额度、按 key 串行、邮箱回收、生命周期、
  lane/scope 和观测设计，可按部署环境选择。
- **多传输与统一帧格式**：TCP、WebSocket、裸 UDP、KCP 可在同一进程同时服务；UDP/KCP 支持
  AEAD 与每会话密钥，数据通道必须先经可靠通道登录并认领。
- **动态 protobuf**：由描述符集和 cmd 映射在运行时构造、解析消息；修改协议无需生成 Java 消息类。
- **阶段化生命周期与模块化扩展**：用户、Peer、物品、邮箱、区服放置、战区、跨服网关等能力
  由独立 Extension 装配，生产配置与运维探针共用同一套顺序约束。
- **配置工具链**：Luban 生成类型安全的内容表 Java 类、JSON 与 sha256 清单；服务端整份校验后
  原子替换快照。运营参数与 GM 覆盖写数据库，可按白名单热更。
- **RPC 与跨服分片**：gRPC 传输底座、通用 Peer 互调、账号/实名契约、战区发布与查询；
  独立 `crossserver` 按租约装载逻辑战区单元，支持多期共存、归属/代次校验、切主、排空和回源。
- **数据访问**：自有 JDBC 薄封装、HikariCP 连接池、驱动体检、分片路由与 Redis 客户端；
  支持懒建池、物品命令判重、流水/账本和邮件 outbox 等持久化机制。
- **登录网关**：`loginserver` 在 `/login/{envId}/*` 下提供渠道鉴权、区服列表/路由、角色摘要、选服、实名和会话签发；
  单进程可服务多个环境（每环境独立目录、会话 Redis 逻辑库、账号对端、渠道与包体缓存，配置可按块继承/覆盖）；
  使用短时 `loginTicket` / 一次性 `idCardTicket`，支持合服重定向、按区服 owner 路由、
  原子会话轮换与撤销、进程内限流、`packageId` 包体标签过滤、区服注册人数上限（累计计数 + 建号幂等预留）及健康检查；
  登录准入、人机校验与灰度分流作为扩展接入相邻规划。
- **运维工具**：资源库初始化、开服检查、只读探针、批量 DDL、邮件投递、区服切换、注册计数对账
  （`ZoneRegisterReconcileMain`，默认 dry-run）等 CLI；
  删档重建统一走 `RecreateServerMain`，必须携带与计划一致的确认令牌。
- **压测与 GM**：`windowbench` 支持 pingpong、lane、broadcast 等模式及 tcp/udp/kcp 链路；
  `gm` / `gm-web` 提供独立 API 进程与静态管理站点，覆盖物品、邮件、参数、内容表、审计和战区等工作台。

## 模块

| 模块 | 说明 |
|---|---|
| `base-util` | 通用工具：字符串、MD5、前置校验、结构化日志模型；零第三方依赖 |
| `config-tables` | Luban 生成的内容表类、装载器、清单校验、不可变快照与配置问题模型；供 `mainserver` 和导表工具共用 |
| `tools/config-export` | 导表与运营参数工具：驱动 Luban、生成清单、本地 config-studio 页面、参数快照与发布 SQL；不进服务端运行时 |
| `tools/sql-console` | 本机离线 SQL 控制台：执行 SQL、查看结果、导出 CSV，并复用 `ops-toolkit` 的批量 DDL 发现与执行逻辑 |
| `tools/proto-gen` | 协议产物生成与校验：由 `.proto` 注释标签生成描述符集和 cmd 映射，提供命令行与本地页面 |
| `games/doudizhu-room` | 斗地主游戏插件：`com.zyd.game.doudizhu` 纯规则（牌、牌型识别与比较、合法出牌、叫分与计分）与 `DoudizhuPlugin` / `DoudizhuHandler` / `DdzRound` 房间适配；通过 `GamePlugin` SPI 同时供游戏服与跨服房间装配 |
| `ops-toolkit` | 随发布件交付的人工运维工具：开服/删档重建、资源库初始化、探针、批量 DDL、邮件 outbox 投递、放置与协议验证 |
| `protobuf-support` | 描述符池、cmd 映射、动态 protobuf 消息与 JSON 载荷 |
| `misc` | 跨进程共享的领域契约：区服目录、合服单元、战区规则与快照、配置缓存、时间参数、Redis key、物品/邮件共享模型 |
| `risk` | 风控规则与信号（纯计算 + 存储契约）：档位、证据合并、拒绝键、快照；游戏服、登录网关与 GM 共用 |
| `rpc-core` | gRPC 传输底座：描述符加载、服务与通道、拦截器、超时控制；不含业务消息 |
| `server-rpc` | 服务器间契约与实现：通用 Peer 互调、账号/用户/实名、战区查询发布、跨服路由与存储 |
| `crossserver` | 独立跨服进程宿主：租约与分片装载、归属/代次/版本校验、多期共存、交接排空、实时/邮件/通知回源通道 |
| `data-support` | JDBC、HikariCP 连接池、驱动体检、Redis 节点与分布式锁等数据访问基础能力 |
| `actor-virtual` | Actor 运行时虚拟线程版 |
| `actor-pool` | 同一 Actor 运行时的固定线程池版 |
| `engine-api` | 引擎契约：消息、会话、传输、处理器、扩展点与日志出口 |
| `engine` | 引擎本体：TCP/WebSocket/UDP/KCP、会话、编解码、配置、请求链路与生命周期 |
| `engine-demo` | 裸引擎入口 `RunEngine` + 部署自检工具箱 `CheckPlatform`（看业务接线去 `mainserver`） |
| `mainserver` | 游戏服组合根：配置、调度、监控、DAO、Redis、ID、在线用户、区服放置，以及用户、物品、邮件和 Peer 等通用服务 |
| `loginserver` | 登录网关（Spring Boot 4.2 独立进程）：渠道鉴权、选服、实名、会话票据与 Redis 位置写入；不依赖 `mainserver`，不直连玩家分片库 |
| `paymentserver` | 支付回调入口（独立进程）：收回调、验签、幂等落账、投递发货与对账 |
| `windowbench` | 独立压测交付件：承载量、Actor 窗口、引擎基准与 fleet 模式 |
| `gm` | GM 管理端后端：认证授权、审计、物品/邮件/配置/战区等 API；不直接写玩家物品库 |
| `gm-web` | GM 前端：Vue + Element Plus 静态站点；`frontend/` 为源码，`dist/` 为随仓库提交的构建产物 |

`tools/` 只聚合**离线工具**；`games/` 聚合**游戏插件模块**（每个游戏一个 jar：纯规则包 + `GamePlugin`
房型/处理器适配，游戏服与跨服共用；插件不依赖具体部署单元）。`ops-toolkit` 虽也是工具，但随生产发布件交付并由人工执行，因此与
`mainserver` 同级。`windowbench` 是独立压测交付件，也保留在顶层。

`games/` 是 Maven 聚合，子模块的 parent 仍直接指向根 POM（与 `tools/` 同一约定）：
`-pl games` 只选择聚合 POM，不会展开子模块，单独构建斗地主插件用 `mvn -pl games/doudizhu-room -am test`。

`proto/` 是自有 `.proto` 的唯一出处；`db/schema/` 是本仓库建库、建表和本地初始化脚本的集中位置，
`db/history/` 保存退役脚本；`export/luban/` 是当前内容表工程，生成物位于 `common_conf/server/`。

只构建离线工具链及其依赖：

```bash
mvn -pl tools/config-export,tools/sql-console,tools/proto-gen -am install
```

`-pl tools` 只选择聚合 POM，不会自动展开并构建三个子模块。构建运维工具及其依赖：

```bash
mvn -pl ops-toolkit -am package
```

## 当前状态与边界

核心底座、游戏服基础架构、登录网关、跨服宿主和 GM 主链路均已落地。验证范围已从早期的编译与
单元测试，扩展到多 JVM 进程、真实 Redis/MySQL、gRPC 环回、跨服交接和实际进程关闭顺序；
但不同模块的成熟度不同，**测试通过不等于所有生产拓扑和业务流程都已验收**。

截至 2026-12-26，需要特别注意：

- **登录网关与 `mainserver` 必须同批发布**：当前账号/用户解析只保留一个最终契约，不兼容旧格式。
- 登录网关已支持 `/login/{envId}/*` 多环境（按环境隔离会话 Redis 逻辑库/目录/账号/渠道，允许配置继承复用）
  与 `packageId` 必填的包体标签过滤（`Allowed/Hidden/DenyZoneTags`），并已在真实 MySQL 5.7 + Redis
  隔离环境通过多环境/包体 E2E；注册人数上限（`07-resource` 计数/预留表、`ZoneRegisterLimiter`、
  对账工具 `ZoneRegisterReconcileMain`、`/zones` FULL 与 `ZONE_REGISTER_LIMIT`）已实现，并通过真实
  MySQL 用例以及真实 `mainserver` + 网关进程链路 E2E（顺序建号/满员拒绝/已有角色登录/主服重启/并发不超发）；
  真实双 `mainserver` 选服、动态 placement owner 路由，以及迁移排空后的双节点重连尚未完成端到端验收。
  封号/改密事件撤销、风控准入、灰度分流与动态 owner 归属相邻规划，见登录规划 §9。
- 部署前必须核对生产 `accountidcard.Name` 的列类型、字符集与现有 `AES_ENCRYPT` 写入方式是否兼容；
  隔离验收中曾需要临时修改列类型，该临时变更**不是**已交付的数据库迁移。
- 物品的跨重启持久化修订/条件读写、余额与命令/流水的同一事务边界、GM 预览审批仍有待办；
  邮件投递/广播与可靠写入仍在持续完善。支付回调目前只有规划草案，尚未实施。
- 外部指标后端尚未接入，当前主要是进程内聚合、观测日志与 GM 查询。
- 跨服 P1–P4 的基础设施和核心场景已完成自动化验收，但完整生产网络、跨机部署与故障演练
  不在已验收范围内。

各规划和设计文档按完成情况汇总在 [archive/plans/plan-done.md](archive/plans/plan-done.md) 与 [docs/plans/plan-active.md](docs/plans/plan-active.md)，完整状态、测试证据与已知不一致登记在 [archive/history/plan-status.md](archive/history/plan-status.md)。

## 快速开始

### 环境要求

- JDK 25
- Maven（使用支持 JDK 25 与 maven-compiler-plugin 3.15.0 的较新版本）
- 需要完整游戏服流程时：MySQL 5.7 / MariaDB、Redis，以及 `db/schema/` 对应的库表
- 可选：Luban（重新导内容表）、`protoc`（重新生成协议产物）、Node.js（修改 `gm-web` 或 config-studio 前端）

### 构建全部模块

```bash
cd game-platform
mvn -B install
```

只构建指定模块及其上游依赖，例如登录网关：

```bash
mvn -pl loginserver -am package
```

默认执行测试；仅编译或打包可加 `-DskipTests`，但它不能替代模块的验收结果。
`windowbench` 的少量外部协议描述符用例在纯源码检出中会跳过，完整验证方式见其模块文档。

### 跑一个进程内基准（无需准备数据库或配置）

```powershell
cd windowbench
mvn -q test-compile
mvn -q dependency:build-classpath "-Dmdep.outputFile=cp.txt"
java -cp "target/test-classes;target/classes;$(Get-Content cp.txt -Raw)" `
     com.zyd.game.windowbench.tools.RunOwnEngineBaseline `
     --mode=pingpong --transport=tcp --conns=4 --duration=5 --warmup=2 --repeat=3
```

bash / Git Bash 下将 classpath 分隔符改为 `:`，并使用 `$(cat cp.txt)`。
结果写入 `windowbench/results/<时间戳>-<模式>-<链路>/`，其中包含该轮实际使用的引擎配置。
更多模式、`--in-flight`、弱网与外部引擎接法见 [docs/reference/user-guide.md](docs/reference/user-guide.md)。

### 启动裸引擎

`engine-demo` 是零外部依赖的裸引擎入口（`RunEngine`）与部署自检工具箱（`CheckPlatform`）：
业务侧怎么真实接引擎看 `mainserver`，起裸引擎 / 自检 / 做压测对端看这里。

```powershell
.\scripts\dev-run.bat engine-demo     # Linux / Git Bash：./scripts/dev-run.sh engine-demo
```

脚本编译 `engine-demo` 及其依赖，并把仓库内的引擎配置（`classpath:config/`，即 `engine`
模块自带的 5 个默认 yaml）和 `proto/` 路径显式传给 `RunEngine`。`RunEngine` 自己也有一组
同样的开发默认值，所以手工 `java` 启动时这 4 个 `-D` 可以省略（显式 `-D` 永远优先）：

```bash
cd engine-demo
mvn -q -pl engine-demo -am install -DskipTests
mvn -q dependency:build-classpath -Dmdep.outputFile=cp.txt
java -cp "target/classes;$(Get-Content cp.txt -Raw)" com.zyd.game.engine.demo.RunEngine
```

`--metrics`（注册样例指标）、`--seconds=<n>`（到点自行关闭）跟在目标名之后，
例如 `.\scripts\dev-run.bat engine-demo --metrics --seconds=30`。

默认配置指向 `classpath:config/`；要读外部配置目录时显式传
`-Dcom.zyd.game.engine.configPath=<目录>`（`workspaceConfigPath` 同理）。
自有协议可将两个 proto 属性直接指向仓库的 `proto/` 根（目录会递归扫描）；
外部部署通常分别指向 `proto_desc_set/` 与 `proto_mapping/`。

引擎只使用 SLF4J 门面，运行方必须提供日志绑定；`engine-demo` 已自带 Log4j2 绑定。
配置路径只来自系统属性，不会从 classpath 猜测。完整接入与排障步骤见
[docs/reference/user-guide.md](docs/reference/user-guide.md)。

### 启动服务（源码树，零参数）

```powershell
.\scripts\dev-run.bat mainserver     # Windows：mainserver / crossserver / loginserver / gm ...
```

```bash
./scripts/dev-run.sh crossserver    # Linux / macOS / Git Bash，目标相同
```

不带目标运行会列出全部目标：`mainserver`、`crossserver`、`loginserver`、`gm`、
`warzone-publish`、`rpc-crossserver`、`engine-demo`、`windowbench`、`config-studio`、
`proto-gen-web`、`sql-console`。

脚本只做三件事：`mvn compile`、生成依赖 classpath（缓存在 `target/dev-run/`）、
`java -cp "<各模块 target\classes>;<依赖>" <主类>`。各入口自带配置默认值：

- `mainserver`：`ServerLauncher` 未显式传 `-D` 时使用模块自带的
  `classpath:mainserver-config/`（引擎 5 个 yaml + 业务 2 个 XML），proto 路径从
  `msConfig.xml` 的 `ProtoDescSetPath` / `ProtoMappingPath` 读取（指向仓库 `proto/`）。
  完整启动仍需要可用的资源库、Redis、业务库表。
- `crossserver`：未给 `--config` 时读当前目录的 `config/crossserver.properties`，
  例如 `.\scripts\dev-run.bat crossserver --config=crossserver\src\main\dist\config\crossserver.properties`。
- `engine-demo`：零参数即可起（脚本传入仓库内配置与 `proto/`；`RunEngine` 自身也有一组
  同样的开发默认值），见下一节。
- `loginserver` / `gm`：Spring Boot 进程，参数即 Spring 配置（例如 GM 的操作员表必须给，
  否则拒绝启动；见 [gm/README.md](gm/README.md)）。

生产/部署布局用 `mainserver/src/main/dist/` 与 `crossserver/src/main/dist/` 下的启动脚本
（配置放部署根的 `config/`，脚本自己拼 `-D` 与 classpath）。各参数的完整说明见
[mainserver/docs/own-engine-deployment.md](mainserver/docs/own-engine-deployment.md)、
[crossserver/README.md](crossserver/README.md)。

### 启动登录网关

先构建：

```bash
mvn -pl loginserver -am package
```

可运行 `loginserver/target/loginserver-1.0.0.jar`，或使用部署包
`loginserver-1.0.0-deploy.zip` 中的 `bin/login.bat` / `login.sh`。部署包会从
`conf/application.yml` 读取额外配置；也可以直接运行 jar 并传入：

```bash
java -jar loginserver/target/loginserver-1.0.0.jar \
  --spring.config.additional-location=file:/path/to/application.yml
```

最低配置要求：

- `login.redis`：与游戏服共享的 `session` 节点；启动时检查连通性。
- 区服目录：配置 `login.resource.url` 等资源库只读连接，或提供非空的 `login.zones`。
- 启动期会逐环境校验配置：`login.redis` 必须可连通、区服目录非空、`login.account.peer` 与
  `login.channel.platforms` 必须配置；任一环境配置/连接/首次加载失败都会拒绝启动。
  同一 Redis 实例被多个环境复用时，必须通过 `login.environments[].redis.database` 使用不同逻辑库。
- 对外暴露时必须显式修改绑定地址并置于 TLS 反向代理之后；只有受信代理才能启用
  `trust-forwarded-for`。

默认监听 `127.0.0.1:17100`（`LOGIN_PORT`），健康检查为 `GET /actuator/health`。
HTTP 接口为 `POST /login/{envId}/auth`、`/login/{envId}/zones`、`/login/{envId}/roles`、
`/login/{envId}/choose`、`/login/{envId}/authIdCard`；启用防刷人机校验时另有
`POST /login/{envId}/challenge`。未配置 `login.environments` 时默认只服务环境 `1`；
非法 `envId` 返回 400 `INVALID_ENV_ID`，未配置环境返回 404 `ENV_NOT_FOUND`；旧 `/login/*` 路径已移除。
配置样例见 [loginserver/src/main/dist/conf/application.yml.example](loginserver/src/main/dist/conf/application.yml.example)，
当前契约、错误码和验收边界见 [archive/plans/done/login-gateway-plan.md](archive/plans/done/login-gateway-plan.md)。

### 启动独立跨服进程

`crossserver` 通过 properties 指定节点、玩法、gRPC 端口、控制面和租约参数。
源码树用 `.\scripts\dev-run.bat crossserver`（或 `./scripts/dev-run.sh crossserver`）；
发行包用 `crossserver.bat` / `crossserver.sh`（配置在 `config/crossserver.properties`）。
手写命令时 classpath 必须含跨服 class、玩法 jar、依赖与日志绑定：

```powershell
java -cp "<crossserver + 玩法 jar + 依赖 + 日志绑定>" `
     com.zyd.game.crossserver.CrossServerBootstrap
```

玩法通过 `ServiceLoader` 实现 `CrossFeatureModule` 接入。完整配置键、回源地址、退出码和
多进程验证方式见 [crossserver/README.md](crossserver/README.md)。

### 启动导表页面（config-studio）

源码树：

```powershell
cd tools\config-export
.\start-config-studio.cmd
```

脚本会自行查找 JDK 25+ 与 Maven、构建所需模块（默认跳过测试），然后打开
<http://127.0.0.1:8765/>。Luban 工程根默认定位到 `game-platform/export`，本仓库实际工程位于
`export/luban`；导出产物写入 `common_conf/server`。重新导出默认读取
`tools/config-export/luban.properties` 定位本机 Luban 工具（首次可运行
`powershell -ExecutionPolicy Bypass -File scripts\setup-luban.ps1` 下载校验到 gitignore 的
`.tools/luban/v5.1.0`），也可用 `LUBAN_EXE` / `LUBAN_HOME` 或 `--luban=<路径>` 覆盖。

常用参数：`-Port 9000`、`-Root <工程根>`、`-NoBrowser`、`-SkipBuild`、`-WithTests`。
如需使用页面上的「发布到开发环境」，通过附加参数 `--publish-dir=<目录>` 或环境变量
`CONFIG_STUDIO_PUBLISH_DIR` 指定发布目录；未配置时该操作会明确报错，不会自行猜测目标。

不装 Maven 的使用者可构建发行包：

```bash
mvn -pl tools/config-export -am package
```

解压 `tools/config-export/target/config-export-1.0.0-deploy.zip` 后，运行
`bin/start-config-studio.cmd`，只需要 JDK 25+。其他离线工具的入口见
`tools/sql-console/start-sql-console.cmd`、`tools/proto-gen/proto-gen.cmd` 及各自 README。

## 文档

| 文档                                                                                                    | 内容                                                                                     |
|---------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------|
| [docs/reference/user-guide.md](docs/reference/user-guide.md)                                            | 使用手册：配置、客户端接入、数据库、运维操作、排障与压测                                 |
| [docs/reference/development-index.md](docs/reference/development-index.md)                              | 开发索引：模块详细定位，以及“改什么读哪份文档”                                           |
| [archive/plans/plan-done.md](archive/plans/plan-done.md) / [docs/plans/plan-active.md](docs/plans/plan-active.md) | 已完成的规划 / 未完成的规划（每份文档一行；状态索引见 [docs/README.md](docs/README.md)） |
| [archive/history/plan-status.md](archive/history/plan-status.md)                                              | 规划/设计文档状态总表（历史登记）、验收证据与已知不一致                                  |
| [docs/reference/config-strategy.md](docs/reference/config-strategy.md)                                  | 内容表、运营参数与常量的分层和配置流程                                                   |
| [export/luban/README.md](export/luban/README.md)                                                        | Luban 工程结构、工作簿、模板与导出命令                                                   |
| [proto/README.md](proto/README.md)                                                                      | 自有协议目录规则、cmd 标签、描述符生成与运行时加载                                       |
| [docs/reference/database-schema.md](docs/reference/database-schema.md)                                  | 库组、表清单、初始化流程与校验入口                                                       |
| [docs/reference/storage-modes.md](docs/reference/storage-modes.md)                                      | 存储模式、落库顺序、outbox 与崩溃窗口等不变量                                            |
| [mainserver/docs/own-engine-deployment.md](mainserver/docs/own-engine-deployment.md)                    | `mainserver` 配置、部署目录、启动判据与回滚                                              |
| [archive/plans/done/login-gateway-plan.md](archive/plans/done/login-gateway-plan.md)                          | 登录 HTTP 契约、会话/票据、与 mainserver 的 RPC 契约、配置与已知限制                     |
| [crossserver/README.md](crossserver/README.md)                                                          | 跨服宿主配置、玩法接入、租约交接与回源通道                                               |
| [gm/README.md](gm/README.md) / [gm-web/README.md](gm-web/README.md)                                     | GM 后端功能边界、部署与前端构建方式                                                      |
| [client/README.md](client/README.md)                                                                    | 斗地主 H5 客户端（Vue 3 + PixiJS）：协议 SDK、同构规则包、牌桌渲染与本地运行方式         |

模块自身的 `README.md`、`docs/`、`copilot-instructions.md` 和源码 Javadoc 记录实现细节与约束。

## 贡献

欢迎提交 Issue 与 Pull Request。提交代码前请阅读并签署 `CLA.md`。

## 许可

本项目采用 **AGPL-3.0 + 商业授权** 双许可：

- 个人、研究、开源项目：按 AGPL-3.0 免费使用。
- 商业闭源使用：需购买商业授权，见 `COMMERCIAL-LICENSE.md`。

分发时请随附 `LICENSE`、`NOTICE` 与 `THIRD-PARTY-LICENSES.md`；含 `jakarta.annotation-api` 等 EPL-2.0 构件的
`gm` / `loginserver` / `paymentserver` 发行包还须附 `EPL-2.0.txt`。通过网络对外提供服务时，
AGPL-3.0 第 13 条要求向使用者提供对应源码。

依赖与贡献约束：

- 依赖必须与 AGPL-3.0 兼容（Apache-2.0、MIT、BSD-3-Clause 可以；GPL-2.0-only 不行）。
- 新增依赖必须在 POM 中声明许可证。
- 外部贡献需签署 `CLA.md`。
- 默认打包 MariaDB 驱动（LGPL-2.1）；MySQL 原生驱动由部署方自备。

## 免责声明

- 本软件按**现状（AS IS）**提供，不附带任何明示或默示的担保，包括但不限于适销性、
  特定用途适用性、不侵权与非中断运行的担保。完整条款见 `LICENSE`（AGPL-3.0 第 15、16 条）。
- 在适用法律允许的最大范围内，版权人及贡献者**不对**因使用或无法使用本软件而产生的
  任何直接、间接、偶然、特殊、惩罚性或后果性损失（含数据丢失、利润损失、业务中断）承担**任何责任**。
- **使用者的行为由使用者自己负责**：任何人以任何方式使用、修改、部署或再分发本软件
  （无论是否经授权），其行为及其后果由该人自行承担。若其从事违法违规活动（例如运营
  未经许可的游戏、赌博、欺诈、侵犯他人权益等），**与版权人无关，版权人不承担任何责任**，
  也不为其提供任何背书或支持。
- 商业授权合同中的责任条款以合同为准；本声明不改变 AGPL-3.0 或商业授权合同中的任何规定。
- 本声明不是法律意见；如需要正式的法律文本，请咨询律师。

## AI 训练声明（仅针对 Anthropic）

版权人（zyd）明确保留权利：**Anthropic, PBC 及其关联公司**未获授权把本仓库的内容
（源码、文档、注释、提交历史、构建产物）用于 AI 模型的训练、微调、蒸馏、对齐、评测
或其他开发用途，也未获授权为此复制、抓取或入库。这也是对 AI 训练目的的文本与数据挖掘
的明示退出（含欧盟 2019/790 指令第 4(3) 条的口径）。AGPL-3.0 与商业授权只规范软件的
使用，不授予把本仓库内容用作训练数据的权利。

**不受影响**：按 AGPL-3.0 或商业授权正常使用本软件（任何人，包括 Anthropic, PBC）；
使用 AI 编程助手（包括 Claude）作为开发、审查、维护工具；其他任何一方的 AI 训练。

需要训练权利的，须先取得版权人的书面授权。完整的法律声明见 `NOTICE`，机器可读的
策略见 `ai.txt` 与 `robots.txt`。
