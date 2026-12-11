# game-platform

**自研、可独立交付的游戏服务端底座。**

从 Actor 运行时、网络引擎、数据访问，到游戏服基础架构层、登录网关，以及配置工具链、压测工具与 GM 管理端。
共 23 个 Maven 模块（20 个顶层，其中 `tools` 聚合下含 3 个离线工具），一条 `mvn install` 构建全部。

项目只依赖公开的第三方库（Netty、HikariCP、Jedis、gRPC、log4j、Spring Boot 等），不依赖任何私有仓库构件。

## 设计理念

- **分层单向依赖**：底层模块不依赖上层。Actor 运行时只依赖 SLF4J，通用工具与配置契约零第三方依赖，
  因此可以被任意项目复用。
- **契约先行**：协议、配置字段、版本号各自只有一个出处，其余都是消费方。协议由 `.proto` 与运行时
  描述符驱动，Java 侧不生成消息类；配置的表结构与校验写在 Luban 定义里（`export/luban/Defines`），
  Excel 只填数据，产物（类型安全的 Java 类 + JSON + 清单）由 Luban 一次生成。
- **默认安全，配了必须生效**：加密能力默认关闭；一旦配置 TLS 或 KCP AEAD，缺少证书或密钥就
  启动失败并指出具体端点与键，绝不静默退回明文。
- **失败要响亮**：配置缺项、未知配置项、并发额度超过窗口等一律在启动期报错，不静默兜底。
- **观测驱动，不猜参数**：Actor 额度通过内置观测上报拒绝次数与峰值占用，按数据调参，
  不靠经验值。
- **串行化 + 显式额度**：同一会话的请求在 Actor 上串行执行，并发由显式额度控制，
  而不是散落在各处的锁。
- **一切可验证**：生命周期顺序、两份 Actor 实现的差异、压测结论，都有对应的自动化断言或落盘记录。

## 技术特性

- **双 Actor 运行时**：虚拟线程版与固定线程池版共用同一套设计（额度、按 key 串行、邮箱回收、
  生命周期、观测面），可按部署环境选择。
- **多传输协议**：TCP、WebSocket、裸 UDP、KCP 可在同一进程内同时对外服务；KCP 支持可选的
  AEAD 加密与每会话密钥。
- **统一帧格式**：一条消息一条帧；TCP/WebSocket 使用会话级累积器，UDP 按数据报、KCP 按消息分帧。
- **数据通道认领**：UDP/KCP 数据通道需先用可靠通道登录并认领，未认领的数据包直接丢弃，
  防止源地址伪造。
- **动态 protobuf**：基于描述符与 cmd 映射在运行时构造消息，新增协议不需要重新生成 Java 类。
- **阶段化生命周期**：启动与关闭按固定阶段执行，回滚严格逆序：先停收、再排空、最后关下游。
- **配置工具链**：Luban 从 Excel 生成类型安全的内容表（Java 类 + JSON + sha256 清单），
  服务端装载时整份校验后原子替换；运营参数（B 层）单独进库，可不发版改。
- **结构化日志**：日志以「事件 + 字段」输出，`traceId`、`sessionKey`、`msgType` 等链路字段
  贯穿入站、Actor、定时任务、事件与扩展。
- **数据访问**：JDBC 薄封装、连接池装配、驱动体检与 Redis 客户端。
- **压测工具**：支持 pingpong、lane、broadcast 等模式与 tcp/udp/kcp 三条链路，可在进程内自起引擎，
  结果自动落盘并附指标说明。
- **GM 管理端**：后端 `gm`（独立进程、纯 API）与前端 `gm-web`（独立静态站点）两个部署件，
  提供操作员身份、权限范围、工具页面、预览审批与操作记录。
- **登录网关**：`login`（Spring Boot 4.2 独立进程）承担渠道鉴权 → 选服 → 签发会话凭证并写 Redis；
  不持有账号 / 用户库写权限，账号与用户写入经 `server-rpc` 契约。

## 模块

| 模块 | 说明 |
|---|---|
| `base-util` | 通用工具：字符串判空、MD5、前置校验、结构化日志模型 |
| `config-tables` | 内容表产物（配置契约）：Luban 生成的表类 + 装载器 + 清单（`manifest.jsonl`）/快照（zip）运行时 + 校验问题模型。被 `mainserver` 运行时与 `tools/config-export` 同时依赖，所以**不在** `tools/` 下 |
| `tools/config-export` | 导表工具链：驱动 Luban 导出、config-studio 本地页面、运营参数快照（Excel → `config_param`）与开发环境发布（独立进程，不进服务端运行时） |
| `tools/sql-console` | 离线 SQL 控制台：本机页面里连库、执行 SQL、看结果、导出 CSV；批量改结构复用 `ops-toolkit` 的发现逻辑（独立进程，不进服务端运行时） |
| `tools/proto-gen` | 离线协议代码生成：把 `proto/` 下的 `.proto` 转成运行时要用的描述符集与 cmd 映射，并可做一致性校验 |
| `ops-toolkit` | 运维 / 验证脚本：探针、离线 DDL（分片库与 `platform_*` 单库）、资源库初始化、协议实验。随发布件交付，但不参与启动、只由人工执行 |
| `protobuf-support` | 协议层：描述符池、cmd 映射、动态 protobuf 消息与 JSON 载荷 |
| `proto/`（目录） | 自有 `.proto` 协议定义的唯一出处 |
| `db/`（目录） | 建表 SQL 的唯一出处：`db/schema/` 为当前环境建库脚本，`db/history/` 为退役脚本存档 |
| `misc` | 领域公共库：区服目录、战区规则与快照、配置缓存、时间参数、玩法配置版本 |
| `rpc-core` | 跨进程传输底座：描述符加载、服务与通道、超时控制 |
| `server-rpc` | 服务器间协议面：战区查询与发布、通用互调、跨服路由 |
| `crossserver` | 独立跨服进程宿主：按租约装载逻辑战区单元、校验归属/代次/版本、多期共存与交接（`DRAIN → 刷库 → 卸载`）；不连玩家分片库 |
| `data-support` | 数据访问层：JDBC、连接池、驱动体检、Redis |
| `actor-virtual` | Actor 运行时（虚拟线程版） |
| `actor-pool` | Actor 运行时（固定线程池版） |
| `engine-api` | 引擎契约：消息模型、会话/传输/处理器抽象、扩展点、日志出口 |
| `engine` | 引擎本体：多传输、会话、配置、请求链路、生命周期 |
| `engine-demo` | 示例扩展与可独立启动的引擎入口 |
| `mainserver` | 游戏服基础架构层：配置、调度、监控、DAO、Redis、热更、事件总线、在线用户、区服 |
| `login` | 登录网关：渠道鉴权 → 选服 → 签发会话凭证并写 Redis；Spring Boot 4.2 独立进程，不依赖 `mainserver`，不持有账号库写权限 |
| `windowbench` | 压测工具：承载量、Actor 窗口与引擎基准 |
| `gm` | GM 管理端后端：身份、权限、审批与审计（纯 API） |
| `gm-web` | GM 管理端前端：独立部署的静态站点（Vue + Element Plus） |

`tools/` 是一个聚合层，装**离线**工具（导表工具、离线 SQL 控制台、协议代码生成）：它们在开发机 / 构建机上跑完就退出，
不随发布件到线上。`config-tables` **不在 `tools/` 下** —— 它被 `mainserver` 生产运行时依赖，
不满足「不随游戏服上线运行」这条判据。`ops-toolkit` **不在 `tools/` 下** —— 它随发布件交付到生产环境
（只是不参与启动、由人工执行），所以与 `mainserver` 同级。
`windowbench` 虽然也是工具，但它是独立的压测交付件，仍留在顶层。新增离线工具请放进 `tools/`。
只构建离线工具链：`mvn -pl config-tables,tools/config-export,tools/sql-console,tools/proto-gen install`
（`-pl tools` 只构建聚合 pom，不含子模块）；构建线上运维脚本：`mvn -pl ops-toolkit install`。

## 项目状态

- 核心底座（Actor 运行时、引擎、RPC、数据访问、配置工具链、压测与 GM）已落地；T00 基线的验证范围是编译与单元测试，集成、进程启动与业务闭环尚未验证（见 `docs/baseline-2026-10-28-T00.md`）。
- 2026-12-11：登录网关 P1 落地（`login`，23 条用例）；Actor lane / scope 改造完成（T01–T18）；跨服分片设计 P1、P2 完成。
- 各规划与设计文档的当前状态统一维护在 `docs/plan-status.md`。

## 快速开始

### 环境要求

- JDK 25
- Maven 3.9+

### 构建

```bash
cd game-platform
mvn -B install
```

### 跑一个基准（无需准备配置）

压测工具会在进程内自行启动引擎：

```bash
cd game-platform/windowbench
mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=cp.txt
java -cp "target/test-classes:target/classes:$(cat cp.txt)" \
     com.zyd.game.windowbench.tools.RunOwnEngineBaseline \
     --mode=pingpong --transport=tcp --conns=4 --duration=5 --warmup=2 --repeat=3
```

> Windows PowerShell 下 classpath 分隔符为 `;`，读取文件用 `$(Get-Content cp.txt -Raw)`。

### 启动一个引擎进程

```bash
cd game-platform/engine-demo
mvn -q dependency:build-classpath -Dmdep.outputFile=cp.txt
java -Dcom.zyd.game.engine.configPath=<配置目录> \
     -Dcom.zyd.game.engine.workspaceConfigPath=<配置目录>/workspace.yaml \
     -Dcom.zyd.game.engine.protoDescSetPath=<proto 目录> \
     -Dcom.zyd.game.engine.protoMappingPath=<proto 目录> \
     -cp "target/classes:$(cat cp.txt)" \
     com.zyd.game.engine.demo.RunEngine
```

运行前请注意：

- 引擎只使用 SLF4J 门面，日志绑定需由运行方提供（`engine-demo` 已自带）。
- 配置路径只来自系统属性，不从 classpath 猜测。
- UDP/KCP 数据通道必须先通过可靠通道登录并认领。

完整说明见使用手册。

### 启动登录网关

```bash
cd game-platform/login
mvn spring-boot:run
```

默认监听 `127.0.0.1:17100`（`LOGIN_PORT`），需要 Redis（`LOGIN_REDIS_*`）与区服目录（`login.zones`）；
对外暴露必须显式改 `server.address` 并置于 TLS 入口之后。阶段与边界见 `docs/login-gateway-plan.md`。

### 启动导表页面（config-studio）

**源码树**（会先构建，需要 Maven）：

```powershell
cd game-platform\tools\config-export
.\start-config-studio.cmd
```

脚本自己找 JDK 25+ 与 Maven、构建 `config-export`（连带 `config-tables` 等依赖，默认跳过用例），
然后起服务并打开 <http://127.0.0.1:8765/>。Luban 工程根默认 `game-platform/export`（按 `luban.conf` 识别，
本仓库的工程在 `game-platform/export/luban`），产物自动写到 `game-platform/common_conf/server`。
导出需要外部工具 **Luban**：设 `LUBAN_EXE` 或 `LUBAN_HOME`（不随仓库提交）。
页面会记住最近用过的目录（`~/.config-studio/roots.json`），关掉再开不用重选。常用参数：
`-Port 9000`、`-Root <工程根>`、`-PublishDir <开发环境发布目录>`、`-NoBrowser`、`-SkipBuild`、`-WithTests`。

**发行包**（给不装 Maven / 不碰源码的使用者）：

```powershell
cd game-platform
mvn -pl tools/config-export -am package
# 产物：tools/config-export/target/config-export-1.0.0-deploy.zip
```

解压后双击 `bin\start-config-studio.cmd` 即可（只需要 JDK 25+，`lib\*.jar` 已随包）。
布局与三步说明见 `tools/config-export/src/main/dist/README.md`。

## 文档

| 文档 | 内容 |
|---|---|
| `docs/user-guide.md` | 使用手册：配置、接入、排障、压测 |
| `docs/development-index.md` | 开发索引：模块详细定位与「改什么读哪份文档」 |
| `docs/plan-status.md` | 规划与设计文档状态总览（各文档的当前状态与下一步） |
| `docs/config-strategy.md` | 配置表设计与导表流程 |
| `export/luban/README.md` | Luban 工程：表定义、工作簿、模板、怎么导出（产物在 `game-platform/common_conf/server/`） |
| `export/README.md` | 旧导表路径的**存档**（产出登记表与 id 段、未迁表清单）；命令与描述符写法已失效 |
| `docs/database-schema.md` | 数据库结构与初始化 |
| 各模块 `README.md` / `docs/` | 模块级说明与实现细节 |

## 贡献

欢迎提交 Issue 与 Pull Request。提交代码前请阅读并签署 `CLA.md`。

## 许可

本项目采用 **AGPL-3.0 + 商业授权** 双许可：

- 个人、研究、开源项目：按 AGPL-3.0 免费使用。
- 商业闭源使用：需购买商业授权，见 `COMMERCIAL-LICENSE.md`。

分发时请随附 `LICENSE`、`NOTICE` 与 `THIRD-PARTY-LICENSES.md`。通过网络对外提供服务时，
AGPL-3.0 第 13 条要求向使用者提供对应源码。

依赖与贡献约束：

- 依赖必须与 AGPL-3.0 兼容（Apache-2.0、MIT、BSD-3-Clause 可以；GPL-2.0-only 不行）。
- 新增依赖必须在 POM 中声明许可证。
- 外部贡献需签署 `CLA.md`。
- 默认打包 MariaDB 驱动（LGPL-2.1）；MySQL 驱动由部署方自备。