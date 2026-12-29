# 部署 mainserver（自有引擎）

本文回答一件事：**把 `mainserver` 跑在 `game-platform/engine` 上需要准备什么**。
它不解释「为什么这么设计」（见 `archive/module-docs/mainserver/engine-migration-step2.md`），只给「照着做就能跑」的清单。

> **LLM 阅读导航（2026-12-29 重组，LLM 先读）**：本文件是入口（§1–§3 准备/布局/最小配置、§5 启动判据、§6 回滚约束、§7 已知差异、§8 入口唯一）；原 §4（可选 `-D`，最长）按主题拆到 `mainserver/docs/own-engine-deployment/`，小节号沿用。
> | 章节 | 文档 | 内容 |
> |---|---|---|
> | §1–§3、§5–§8 | 本文件 | 准备、目录布局、五个 yaml、启动判据、回滚、差异、入口唯一 |
> | §4 intro、§4.1–§4.3、§4.2b | `mainserver/docs/own-engine-deployment/option-flags-routing.md` | 战区模块、跨服网关、多路网关、互调服务端 |
> | §4.4、§4.4a | `mainserver/docs/own-engine-deployment/option-flags-content.md` | 内容表配置、把物品挂到玩家库组 |
> | §4.5–§4.8 | `mainserver/docs/own-engine-deployment/option-flags-ops.md` | 玩家邮箱、actor 额度扩容落库、可选模块 XML 键、Prometheus 指标出口 |
> 历史记录（外部引擎退出进度与验收清单）已迁至 `archive/module-docs/mainserver/external-engine-exit-and-acceptance-2026-11.md`。
> 历史记录（外部引擎退出进度与验收清单）已迁至 `archive/module-docs/mainserver/external-engine-exit-and-acceptance-2026-11.md`。

**现状**：只有自有引擎，没有「选引擎」参数；`ServerLauncher` 忽略命令行参数。
回滚是「部署上一版发布件」，不是加参数 —— 见 §6。


## 1. 需要准备什么

自有引擎下「引擎配置」与「业务配置」是**两套文件**，缺任何一套都起不来：

| 类别 | 文件 | 谁读 |
|---|---|---|
| 引擎配置 | `engine.yaml` / `observer.yaml` / `extension.yaml` / `handler.yaml`（+ 可选 `transport.yaml`） | `game-platform/engine`（`-Dcom.zyd.game.engine.configPath`） |
| 业务配置 | `msConfig.xml` + `msWorkspaceConfig.xml` | 本模块 `config/AppConfig`（`-Dcom.zyd.game.mainserver.configPath`） |
| 协议描述符 | `proto_desc_set/` + `proto_mapping/` | 引擎的 PB 处理器（两个 `-D`） |
| 日志 | `log4j2.xml` | log4j2（`-Dlog4j.configurationFile`） |

**业务那两份 XML 用现有部署的原文件**（不要重写）—— 自有引擎只是换了个「谁来驱动传输」，
配置键（`Host` / `TCPSeverPort` / `OfflineUserCacheSize` / `ProtoDescSetPath` …）完全没变。

**模块自带一套默认配置（2026-12-03 起）**：两套文件都放在
`src/main/resources/mainserver-config/`（引擎 5 个 yaml + 业务 2 个 XML + `log4j2.xml` 在
`resources` 根），所以 **IDE 里零参数就能起**（`ServerLauncher` 只在未显式 `-D` 时补
`classpath:mainserver-config/`）。部署仍用 `-D` 指向外部目录 —— 显式 `-D` 优先，行为不变。

### 1.1 JDBC 驱动：默认 MariaDB，可换 MySQL 原生（2026-11-17）

本模块默认随包带 **MariaDB Connector/J（LGPL-2.1）**。它连 MySQL 服务器可用
（实测 MySQL 5.7.44，`DriverManager` 与 HikariCP 2.7.2 两条路径都通过）。

**驱动类名出现在两处，切换时两处都要改**：

| 位置 | 作用 | 默认（MariaDB） | 换 MySQL |
|---|---|---|---|
| `msWorkspaceConfig.xml` 的 `Resource_Driver` | 连 resource 库（读 `ResourceConf`） | `org.mariadb.jdbc.Driver` | `com.mysql.cj.jdbc.Driver` |
| resource 库 `ResourceConf` 表的 `Driver` 列 | 连每个业务库（gmlog / stat / user …） | `org.mariadb.jdbc.Driver` | `com.mysql.cj.jdbc.Driver` |

只改第一处的现象：基础设施第 1 段失败，日志为
`Failed to load driver class com.mysql.cj.jdbc.Driver from HikariConfig class classloader`。

**URL 要带 `permitMysqlScheme=true`**（MariaDB 3.x 才接受 `jdbc:mysql://` 前缀；
MySQL 驱动会忽略这个未知参数，所以切回 MySQL 时 URL 不用改）：

```
jdbc:mysql://<host>:3306/<db>?permitMysqlScheme=true
```

换回 MySQL 原生驱动：把 `mysql-connector-j-*.jar` 放进发行根 `lib/`，改上面两处类名，重启。
理由与实测矩阵见 `docs/reference/user-guide/start.md` 的「路径 C 的数据库：`--zone=auto` 用的 JDBC 驱动」小节。

## 2. 目录布局

**发行包由 `mvn -pl mainserver -am -DskipTests package` 产出**（assembly id `dist`）：
`mainserver/target/mainserver-1.0.0-dist/{mainserver/, .tar.gz, .zip}`。解压后的部署目录：

```
<deploy>/
  mainserver.bat / mainserver.sh   # 启动脚本：按部署根拼好 -cp 与全部 -D
  bin/                             # 本模块 classes（脚本里 -cp "bin;lib\*" 直接读目录；含 log4j2.component.properties 全异步配置）
  lib/                             # 运行期依赖 jar（含 com.lmax:disruptor，AsyncLogger 必需）
  config/                          # 脚本把业务与引擎两套配置目录都指向这里
    engine.yaml                    # 引擎：端口、会话超时、打印开关
    observer.yaml                  # 引擎：挂 InfrastructureBootstrap（本模块的 EngineServerObserver）
    extension.yaml                 # 引擎：UserExtension + Admin + 各业务模块 Extension（完整清单见 §3.3）
    handler.yaml                   # 引擎：管理通道凭据（不写 = 普通 admin 关闭）
    transport.yaml                 # 可选：多端点（默认不写）
    log4j2.xml / log4j2-prod.xml
    workspace.yaml                 # 不要创建这个文件！见 §4 的第 2 条
    msConfig.xml                   # 业务：随包默认值按环境替换
    msWorkspaceConfig.xml          # 业务：随包默认值按环境替换
    ip_white.txt / ip_block.txt    # 可选（业务按需放这里）
    port.txt / pid.txt             # 运行期自动写入的工作区状态文件
  proto/
    proto_desc_set/                # 自家协议描述符（*.ds）
    proto_mapping/                 # 自家协议映射（*.xml）
  LICENSE / NOTICE / COMMERCIAL-LICENSE.md / THIRD-PARTY-LICENSES.md
  LGPL-2.1.txt / THIRD-PARTY-SOURCES.md   # MariaDB 驱动 LGPL 合规全文与源码/替换说明
  third-party-sources/mariadb-java-client-3.5.11-sources.jar
```

> 随包 `config/` 是默认配置模板（本地默认 `EnableBackdoor=false`），部署前必须替换其中的地址、账号与口令；
> 手动部署若不用脚本默认布局，可用 `MS_HOME` / `MS_WORKSPACE` / `MS_ENGINE_CONFIG` / `MS_PROTO_ROOT` 显式指定。

## 3. 五个 yaml 的最小内容

### 3.1 `engine.yaml`

```yaml
host: "0.0.0.0"
tcpServerPort: 60201          # 见下面「端口这条」：要与 msWorkspaceConfig.xml 的 TCPSeverPort 一致
tcpInByteNumLimit: 65536
tcpTotalMaxConnLimit: 10000
tcpMaxConnLimitPerIP: 1000
session:
  validateTimeoutMS: 60000
  idleStartTimeS: 7200
  idleEventPeriodMS: 60000
  idleKickoutTimeS: 10800
print:
  output: false
  pingPongOutput: false
```

> **端口这条要说清「哪两个一致」**（2026-11-13 实测纠正，此前本文写错了）：
> 归属判断读的是 `LocalEndpoint.hostPort()`，也就是 **`msWorkspaceConfig.xml` 的
> `Host` + `TCPSeverPort`**，<b>不是</b> `engine.yaml` 的 `tcpServerPort`。
> 实测：`engine.yaml` 写 `60242`、库里 `HostPort4MainServer` 是 `192.168.60.166:60201`，
> 区服照常成为本机区服（因为 XML 里写的就是 60201）。所以是**两对**约束：
>
> | 必须一致 | 不一致的表现 |
> |---|---|
> | `msWorkspaceConfig.xml` 的 `Host`+`TCPSeverPort` ↔ 库里 `HostPort4MainServer` | 一个区服都不属于本机 → 登录回 `PARAM_ERROR(101)`。**启动第一屏会有 WARN 指名这两个取值**（见 §5） |
> | `engine.yaml` 的 `tcpServerPort` ↔ `msWorkspaceConfig.xml` 的 `TCPSeverPort` | 心跳写进 `ZoneState` 与 Redis 的地址 ≠ 实际监听地址 → 别的进程/客户端按登记的地址连不上，而本进程日志看起来一切正常 |
>
> 判据：启动日志里那行 `区服加载完成 hostPort=…`（见 §5）打的就是**归属判断实际用的地址**。

### 3.2 `observer.yaml`

```yaml
serverObserver:
  className: "com.zyd.game.gameserver.EngineServerObserver"
```

不写这一段引擎**照样能起来、端口也通**，只是基础设施一次都不会初始化 —— 登录时才会炸，
而且日志里看起来一切正常。判据：启动日志里要有 `基础设施初始化完成`。

### 3.3 `extension.yaml`

```yaml
extensionFactory:
  extensions:
    - id: 0
      className: "com.zyd.game.gameserver.user.UserExtension"
    - id: 1
      className: "com.zyd.game.gameserver.admin.EngineAdminExtension"
    - id: 2
      className: "com.zyd.game.gameserver.warzone.WarZoneExtension"
    - id: 3
      className: "com.zyd.game.gameserver.crossserver.CrossServerGatewayExtension"
    - id: 4
      className: "com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayExtension"
    - id: 5
      className: "com.zyd.game.gameserver.user.item.ItemStoreExtension"
    - id: 6
      className: "com.zyd.game.gameserver.zone.placement.PlacementExtension"
    - id: 7
      className: "com.zyd.game.gameserver.observation.PermitExpansionLogExtension"
    - id: 8
      className: "com.zyd.game.gameserver.user.mail.MailboxExtension"
    - id: 11
      className: "com.zyd.game.gameserver.module.room.RoomExtension"
    - id: 9
      className: "com.zyd.game.gameserver.peer.PeerExtension"
    - id: 10
      className: "com.zyd.game.gameserver.risk.RiskSignalExtension"
    - id: 12
      className: "com.zyd.game.gameserver.module.doudizhu.DoudizhuExtension"
```

> **顺序即 init 顺序，destroy 严格逆序**（id 只用于身份 / 去重）。不要随意把 ItemStore 排到
> Mailbox / Peer 之后，不要把 Placement 排到 Peer 之后，也不要把 Room 排到 Peer 之后
> （Peer 启动会冻结互调操作表，`RoomExtension` 晚登记会报 `peer service already started` 并丢失
> 跨服房间下行操作）；`DoudizhuExtension` 必须在 `RoomExtension` 之后。原因见随包 `extension.yaml` 顶部注释。

> **构造签名必须是 `(int id)`**。引擎的 `extension.yaml` 注释里写「无参构造」是**错的** ——
> `ExtensionManager` 用的是 `getDeclaredConstructor(int.class)`，写错只打一条
> `create extension error` 然后**继续启动**（现象：服务起来了、请求没人处理）。

### 3.4 `handler.yaml`（管理通道）

```yaml
admin:
  accessibleIpRegex: '^127\.0\.0\.1$|^10\.0\.0\..*$'
  user: 'gm'
  password: 'change-me'
  # superAdmin 通道（可选）：配的是 MD5 十六进制串，不是明文
  # superUserMd5: ''
  # superPasswordMd5: ''
```

两个通道各自 **fail-closed**：没配齐 = 该通道禁用（不是「放开所有」）。
正则用**单引号** —— YAML 双引号里 `\.` 是非法转义，会直接报 `Failed to load yaml config`。

### 3.5 `transport.yaml`

不写即可（默认走 `engine.yaml` 的 `tcpServerPort`）。要多端点（TCP + UDP/KCP）时见
`docs/reference/user-guide/config-engine.md` §3.3。

## 4. 可选 `-D` 与模块开关（已拆到子文档）

> 原 §4（§4.1–§4.8）已按主题迁出，小节号沿用：
> - §4 intro、§4.1 战区模块、§4.2 跨服网关、§4.2b 多路跨服网关、§4.3 互调服务端 → `mainserver/docs/own-engine-deployment/option-flags-routing.md`
> - §4.4 内容表、§4.4a 把物品挂到玩家库组 → `mainserver/docs/own-engine-deployment/option-flags-content.md`
> - §4.5 玩家邮箱、§4.6 actor 额度扩容落库、§4.7 可选模块 XML 键、§4.8 Prometheus 指标出口 → `mainserver/docs/own-engine-deployment/option-flags-ops.md`

## 5. 启动与判据

**用 `mainserver/src/main/dist/mainserver.bat`（Linux 用 `mainserver.sh`）启动**，它把下面那串
`-D` 与 `-cp` 都拼好了；手写 `java @argfile` 只在排查时才需要（见 §5.3）。

```powershell
# 部署根布局见脚本头部与 platform-results/2026-11-16_launcher-script/README.md §1
mainserver.bat
```

脚本认的环境变量：`JAVA_HOME`（必须是 JDK 25）/ `MS_HOME` / `MS_WORKSPACE` /
`MS_ENGINE_CONFIG` / `MS_PROTO_ROOT` / `MS_JAVA_OPTS`。

**成功的五条判据**（缺一条都别当「起来了」）：

| 判据 | 期望 |
|---|---|
| 启动日志 | 有 `基础设施初始化完成`、`<UserExtension> user 端口已安装`、`<EngineAdminExtension> 管理通道已就绪，共 16 条命令` |
| 失败退出 | 引擎启动失败（如缺驱动 / 数据库连不上 / 端口占用）时进程退出码为 `1`，并先完成基础设施回滚 |
| 区服 | 有 `区服加载完成 hostPort=… 本机区服=N 个 [..] 库里区服=M 个`，且 **N 与你预期一致**（N=0 时同一行会追加诊断并升为 WARN，见 §5.1） |
| 端口 | 配置的 `tcpServerPort` 可连 |
| 登录 | 真实客户端登录回 `resultConst=1` 且 `userId>0` |
| 管理 | `print_info` 回 `resultCode=1`、正文里有 `userOnlineCount` |

### 5.1 区服那行怎么读

```
<ZoneManager> 区服加载完成 hostPort=192.168.60.166:60201 本机区服=2 个 [18, 19]
本机合服单元=2 个 [18, 19] 库里区服=37 个 库里合服单元=37 个 心跳周期=5000ms
```

- **本机 vs 库里两组计数都要看**：只有本机计数时，「库里 0 个」与「库里有 37 个但都不属于本机」
  看不出区别，而这正是最常见的两种误配；
- `hostPort` 是**归属判断实际用的地址**（来自 `msWorkspaceConfig.xml`，不是 `engine.yaml`）；
- 本机 0 个时同一行会带上诊断并升为 WARN，三种原因分开说：
  库里没有 `IsUsing` 行 / 区服都还没到运行期（**正常**，开服前部署）/ 运行中的区服但
  `HostPort4MainServer` 都不等于本机（**配错了**，会把库里现有的全部取值列出来给你比对）；
- 心跳周期按库里配置，`5000ms` 是本环境的取值。

> 这行是 2026-11-13 加的：此前成功路径**一行日志都没有**，于是上面三种原因在日志里长得一样，
> 后两种只有登录时才暴露（回 `PARAM_ERROR(101)`，日志干净）。证据见
> `platform-results/2026-11-13_zone-startup-summary/`。

### 5.2 想确认「热更真的在跑」时

热更周期 60 秒，**配置没变时成功的一轮不打任何日志**（这是对的，否则每 60 秒一条噪音）。
要确认它跑没跑，用开发探针保持一段时间再关服：

```powershell
# args.txt 里加一行
--hold-seconds=75
```

判据是两行：`ZONE_LOAD_ROUNDS_GAINED 1`（轮数涨了）与 `ZONE_IDENTITY_STABLE true`
（配置没变时**同一个 `Zone` 实例被保留** —— 重建会让在线用户与服级变量全部丢失，
而日志里只有成对的 create/destroy，很容易被当成正常刷新）。
`ZoneRuntimeCoordinator#getLoadRoundCount()` 只统计**成功**的轮次：
`轮数不涨 + 有 ERROR` = 每轮都失败，`轮数不涨 + 没 ERROR` = 调度器根本没跑。

### 5.3 手写 `java @argfile`（只在排查时用）

脚本不在手边、或要精确控制某个参数时：

```powershell
java '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' @argfile
# argfile 内容（一行一个参数，**路径用正斜杠**：引号内反斜杠是转义）
#   -cp
#   <classpath>
#   -Dcom.zyd.game.engine.configPath=...
#   ...
#   com.zyd.game.gameserver.ServerLauncher
```

classpath 用
`mvn -o -pl mainserver dependency:build-classpath -Dmdep.outputFile=cp.txt -Dmdep.pathSeparator=;`
现生成，并**把本仓库各模块的 `target/classes` 前置** —— 否则会命中本地仓库里上次 install 的旧 jar
（现象是 `NoClassDefFoundError` 指向一个早已搬走的包）。

自有引擎下 `print_info` 的 `sessionNewCount` / 两个直接内存项会显示 `-1(n/a)`、
`jobWorkersLoad` 显示 `n/a` —— 这是**「没有这项统计」**，不是 0（见 §7）。

## 6. 回滚

- **只有自有引擎**：外部引擎路径已于 2026-11-16 下线移除；没有「切回外部引擎」的参数或开关，历史引擎选择参数会被忽略。
- **回滚 = 用上一版部署件重新部署**（不靠改参数、不改业务配置）。
- `msConfig.xml` / `msWorkspaceConfig.xml` 是业务配置（区服/端口/DB/Redis 都从这里读），自有引擎下仍要用，**不要改也不要删**。

### 6.4 外部引擎退出进度与验收记录（已归档）

> 外部引擎下线前的回滚实测、第 ③–⑥ 步删除清单与判据、原 §9 部署/发行验收清单已迁至 `archive/module-docs/mainserver/external-engine-exit-and-acceptance-2026-11.md`；只读历史。现行状态：外部引擎已移除，对 `com.legacy.game.pjc5` 依赖为 0。

## 7. 已知差异（自有引擎已是缺省，这些差异就是**现在的默认行为**）

| 项 | 外部引擎 | 自有引擎 | 影响 |
|---|---|---|---|
| RMI / Redis 命令指标 | 有 | **关闭**（一条 WARN） | 只是没有那几项指标，RMI 注册与 Redis 读写不受影响 |
| `sessionNewCount` | 恒 0（外部侧也是硬编码） | `-1(n/a)` | 两个都不是实测值 |
| 直接内存用量 | `PlatformDependent` 读数 | `-1(n/a)` | 引擎没有访问器；补它要动 engine 模块 |
| `adjust_request_worker_size` | 生效 | `EXECUTE_FAIL` + 说明「启动期配置」 | worker 数在自有引擎里是 `handler.yaml` 的启动期配置 |
| 假用户 / 本地消费 / 跨进程任务投递 | 有（userjob） | **没有** | 本模块这两个入口当前**零业务调用方**；将来要跨进程协调按任务书 §10 的 gRPC（RPC04）做 |
| `MyDestruct`（自毁机制） | 有 | 已删除 | 它原本**零引用**，`destruct_control` 管理命令直接用 `DestructService`，行为不变 |

## 8. 入口只有一个引擎（2026-11-16 起）

任务书 §T05 的切换已于 2026-11-16 完成，随后外部引擎路径整体退出。当前状态：

- **依据**：真实进程端到端跑通（登录 / 管理 / 关服 / 区服加载 / 心跳 / 一轮热更，
  `platform-results/2026-11-13_zone-startup-summary/`）；热更「改配置 → 重建」有真实库用例
  （`platform-results/2026-11-16_zone-hotreload/`）；缺 yaml 时启动期会抛一条指名文件与回滚方式的说明；
- **回滚**：重新部署上一版发布件，不是在本二进制上加参数（§6）；
- **守卫**：启动前检查 `engine.yaml` 是否存在，缺了直接抛并指名文件（`ServerLauncherEngineConfigTest`）。

**启动前会先查 `engine.yaml` 在不在**（2026-11-13 加）：缺了它引擎不会当场报错，
而是退到默认目录 `./config/` 继续跑，最后以「端口」相关的报错失败（见 §4 第 2 条）。
现在启动期直接抛一条说明，指名缺的文件、清单位置与回滚方式 —— 这条信息是唯一的线索。
用例 `ServerLauncherEngineConfigTest` 9 条钉住它。

## 9. 验收记录（已归档）

> 2026-11 ～ 2026-12-26 的部署/发行验收证据清单已迁至 `archive/module-docs/mainserver/external-engine-exit-and-acceptance-2026-11.md`；只读历史。
