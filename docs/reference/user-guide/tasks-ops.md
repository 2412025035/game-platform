# 使用手册 §4 引子、§4.1、§4.4、§4.5：战区发布进程与离线运维工具

> **来源（2026-12-29 重组）**：原 `docs/reference/user-guide.md` §4 引子、§4.1、§4.4、§4.5，正文原样迁移，小节号沿用。
> 入口与目录见 `docs/reference/user-guide.md`。

## 4. 常见任务

| 我要… | 怎么做 | 怎么确认生效 |
|---|---|---|
| 换端口 | 改 `transportEngines[].port`（或没配端点时的 `tcpServerPort`） | 启动日志 `listening on …:<端口>` |
| 同时开多条传输 | 在 `transportEngines` 里加多项（各绑各的端口） | 启动日志每个端点一行；`READY` 行每个引擎一行 |
| 回退到单个 TCP | 删掉 `transport.yaml` 里的 `transportEngines` 段 | 启动日志只剩一个 `TCPNettyEngine` |
| 开 TLS | 在端点里加 `tls:` 块（`certFile` + `keyFile`） | 日志里该端点写 `(TLS)`；用明文客户端连会握手失败 |
| 开 mTLS | `tls.clientAuth: require` + `trustCertFile` | 无客户端证书的握手失败 |
| 开 UDP | 加 `UdpNettyEngine` 端点；客户端**必须**先认领（§5.3） | 日志 `<UdpInboundHandler> UDP 会话认领成功（…）` |
| 开 KCP | 加 `KcpNettyEngine` 端点；客户端**必须**先认领 | 日志 `<KcpInboundHandler> … KCP 会话认领成功（sessionId=…）` |
| 给 KCP 加密 | 加 `kcp.aead.key`（+ 可选 `keyId`） | 启动日志 `加密=AEAD/AES-256-GCM（keyId=…，全局 PSK）` |
| 每会话密钥 | `kcp.aead.perSessionKeys: true`（客户端同步开） | 启动日志 `…（keyId=…，每会话密钥：PSK 只作 HKDF 的根…）` |
| 心跳走 JSON | `handler.yaml` 里 `type: 3` → `requestMsgInputType: 1` | 客户端发 protobuf 心跳会解不开（反之亦然） |
| 放大帧长上限 | `tcpInByteNumLimit`（UDP 还要同步 `maxDatagramBytes`） | 发一条接近上限的消息，看是否还能收到 |
| 只覆盖端口不改原文件 | 工作区目录放一个只写端口的 `engine.yaml` / `transport.yaml` | 启动日志里的端口是新值 |

### 4.1 起一个战区发布进程（`server-rpc`）

发布角色的常驻入口是 `com.zyd.game.rpc.warzone.publish.WarZonePublishProcess`（一个 `main`）：
读一份 properties → 装配存储 / 规则 / 区服目录 / 调度 / gRPC → 等信号关闭。

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 `
     -cp "<server-rpc + 依赖 + MySQL 驱动 + 日志绑定>" `
     com.zyd.game.rpc.warzone.publish.WarZonePublishProcess --config=<properties 文件>
```

- **键表、退出码、`--seconds` 冒烟用法、关闭顺序**：`server-rpc/docs/roles-and-data.md` §7.1（唯一出处）。
- **人工发布**（活动临时开 / 内容修正）：同一个可执行文件加 `--manual-publish --operator=<账号或工单号>`
  （可选 `--from-ms` / `--to-ms` / `--expected-revision` / `--force`），写完即退出；
  退出码 `0` = 写入或幂等命中，`3` = 冲突（重读修订号或加 `--force`），`1` = 被拒/失败。
  细节与已知限制见 `server-rpc/docs/roles-and-data.md` §7.2。
- 判据：stdout 出现 `[WarZonePublish] READY purpose=… grpcPort=…`；Ctrl+C（或 `--seconds` 到点）后出现
  `[WarZonePublish] STOPPED purpose=… tickCount=… failedTickCount=0`。
- 三个启动期硬检查：**没有 slf4j 绑定 / 驱动不在 classpath / 两个库连不上** 一律拒绝启动（退出码 1）——
  不会出现「进程在跑，但日志、告警、失败一条都看不到」。

**游戏服侧怎么接**（消费这些快照）：加
`-Dcom.zyd.game.warzone.gameConfigPath=<warzone-game.properties>`（不设 = 不启用战区模块），
键表与判据见 `mainserver/docs/own-engine-deployment/option-flags-routing.md` §4.1。
判据：启动日志出现 `event=warzone.game.module.started ... ready=true`；`ready=false` 时进程仍然可用，
但业务起活动前必须先问 `readiness(now)`。

**运维怎么看战区状态**：管理通道命令 `warzone_status`（只读）。未启用时明确回 `warzone.enabled:false`；
远端查询失败回 `EXCEPTION` 并带原因 —— 网络故障不会被显示成「还没发布」。

**跨服进程**：`com.zyd.game.rpc.crossserver.CrossServerProcess`（形态类似 mainserver，但不对接游戏用户）：
固定一个战区版本，处理来自 mainserver 的跨服请求，按路由交给处理器后带回结果。
协议分两层 —— **通用互调**（`peer.proto`：操作名 + 上下文 + 字节负载，不含业务字段；方向无关）
与**可插拔路由**（`CrossServerRouter`：当前是按战区，将来可按渠道 / 战场 / 自定义键）。
配置键、退出码与结论表见 `server-rpc/docs/crossserver-process.md` §10（通用互调层见 §10.1）。

**游戏服侧怎么发跨服调用**：加 `-Dcom.zyd.game.crossserver.clientConfigPath=<crossserver-client.properties>`
（不设 = 不启用，只打一行 INFO）。键表：`purpose`（必填，须与跨服进程一致）/ `host` / `port`（必填）/
`deadlineMs`（默认 5000）。业务侧按用途从 `CrossServerRuntime.current(purpose)` 取到网关，再用
`CrossServerGateway.call(version, zoneId, operation, payload)`；
**它不做自动重试**（跨服操作可能不幂等），传输故障照常抛，业务结论走返回的 `Status`。

**按承载方案路由的新形态**：加 `-Dcom.zyd.game.crossserver.routerConfigPath=<crossserver-router.properties>`
（不设 = 不启用；与上面那条可并存）。键：`control.host` / `control.port`（必填）、`purposes`（必填，逗号分隔）、
`deadlineMs`（默认 5000）、`refreshIntervalMs`（默认 30000）。它在本地按
「(purpose, zoneId) → 逻辑战区 → 承载节点」路由，扩缩容/切主不用改本机配置；
刷新失败保留上一份路由表，收到 `NOT_OWNER` 只限频刷新、不自动重发。调用面见
`mainserver` 的 `CrossServerRouterGateway` 与 `crossserver/README.md` §8。

**游戏服怎么被调（入站方向）**：加 `-Dcom.zyd.game.peer.serviceConfigPath=<peer-service.properties>`
（不设 = 不接受互调调用），键只有一个：`listenPort`（必填；`0` = 系统分配，只用于用例与本地调试）。
业务操作在引擎初始化期间用 `PeerOperations.registerContract(契约接口, 本地实现, codec 表)` 登记
（契约就是接口，操作名 = `@PeerContract` 前缀 + 方法名；也可以直接 `register(名字, 处理器)`）——
服务启动后登记会抛（晚登记不会生效，对端只会看到 `UNSUPPORTED`）。
排障：向该端口发 `peer.info`，返回 `operations=…;port=…`（实际生效的操作与端口）。
契约层与调用方写法见 `server-rpc/docs/crossserver-process.md` §10.2。

---

### 4.4 给分片库与单库批量执行 DDL（离线工具 `DdlBatchMain`）

玩家库（`user_z<zoneId>`）与单元库（`zone_u<unitId>`）会随开服 / 合服不断增加，而且可能分布在
不同云 MySQL 实例上；资源库与 `platform_*` 单库也需要同一套幂等脚本。给它们加列 / 建表用离线工具，
**不要手工逐个库执行**：

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
cd game-platform
mvn -B -o -q -pl ops-toolkit dependency:build-classpath -Dmdep.outputFile=target\cp.txt -Dmdep.includeScope=test
$cp = "ops-toolkit\target\classes;$(Get-Content ops-toolkit\target\cp.txt -Raw)"
# 口令只放仓库外的 properties（键：url / user / password，可选 driver）
& "$env:JAVA_HOME\bin\java.exe" '-Dstdout.encoding=UTF-8' '-Dstderr.encoding=UTF-8' -cp $cp `
  com.zyd.game.gameserver.ops.ddl.DdlBatchMain `
  --credentials=C:\secure\resource-db.properties `
  --sql=db\schema\11-platform_config.schema.sql `
  --scope=config --dry-run
```

- **单库例子**（上面这条）：`--scope=config` 对应 `platform_config`，而脚本文件名
  `11-platform_config.schema.sql` 的目标段就是 `platform_config` —— 工具只执行目标匹配的脚本。
  **分片库**用 `--scope=user|zone|all`，脚本文件名目标段必须是 `user_z` / `zone_u`
  （如 `20-user_z.schema.sql`），`--scope=all` 时玩家脚本只会在 `user_z*` 上执行、不会跑到 `zone_u*`。
  可以直接把整个目录交给它：`--sql=db/schema --scope=user` 只会挑出 `20-user_z.schema.sql`；
  一个都不匹配时失败并列出每个脚本的目标。
- **脚本里不要写 `USE`**：目标库只由 `--scope` 与文件名的目标段决定。任何 `USE` 都会被拒绝
  （包括「与目标库相同」的那条）—— 脚本自己切库会让「报告写 A、实际改 B」且不报错。

- **库清单从哪来**：分片范围（`--scope=user|zone|all`）的实例（地址 + 账号）来自资源库
  `LogicDbSource` / `PhysicalDbSource`；`--credentials` 的 `url` 必须指向**资源库**
  （工具从它读这三张表）；库名来自每个实例的 `SHOW DATABASES`（`user_z<数字>` / `zone_u<数字>`，
  **完整匹配** —— `user_z7_backup` 这类备份库不会被改）。
  单库范围（`--scope=resource|config|gm|warzone`）的库名固定（`resource` /
  `platform_config` / `platform_gm` / `platform_warzone`），
  实例来自 `--credentials`；**工具只执行目标段与 scope 匹配的脚本**
  （`--scope=config` + `13-platform_gm.schema.sql` 会得到「没有脚本匹配」的报错，不会跑错库）。
  未在资源库登记的分片库不会被执行（服务端本来也用不了它）。
- **参数可以更少**：把 `--credentials` 的路径写进工作目录 `ops.properties` 的 `dbProperties`
  （模板 `ops-toolkit/ops.properties.example`），命令行就只剩 `--sql` 与 `--scope`。
- **脚本必须幂等**：`CREATE TABLE IF NOT EXISTS` / 先查 `information_schema` 再 `PREPARE`。
  工具**不提供**事务回滚（MySQL 的 DDL 隐式提交）；`/*! ... */` 可执行注释会被<b>拒绝</b>
  （当注释丢掉等于静默少执行一条语句）。
- **失败即停**：报告里写「已成功 / 失败库 + 原始错误（含第几条语句）/ 剩余未执行」，
  修好后**整批重跑**即可（已成功的库再跑一遍是空操作）。报告默认写 `ddl-batch-report.txt`。
- **退出码**：`0` 全部成功（或 dry-run 打印了计划）；`2` 参数/配置错误或**计划为空**
  （没有匹配的库 —— 静默成功会被读成「已经建好」）；`1` 执行失败。
- 驱动不进本模块依赖（MySQL Connector/J 是 GPL-2.0）：把驱动 jar 放进 classpath 即可；
  MariaDB Connector/J 需要在 URL 上加 `permitMysqlScheme=true`。

### 4.5 临时查库 / 跑一条 SQL / 导出 CSV（离线工具 `sql-console`）

要「看一眼某张表」「跑一条修正语句」「把结果导成 Excel 能打开的 CSV」时，用 `tools/sql-console`：
本机起一个页面，连 MySQL / MariaDB 执行 SQL。**它不随游戏服上线**，也不改任何配置。

```powershell
# 源码树（第一次会先用 Maven 构建，之后秒起）
cd game-platform\tools\sql-console
.\start-sql-console.cmd                 # 浏览器自动打开 http://127.0.0.1:8766/
.\start-sql-console.cmd -Port 9000 -NoBrowser
```

- **发行包**（不装 Maven / 不碰源码）：`mvn -pl :sql-console package` 产出
  `tools/sql-console/target/sql-console-1.0.0-deploy.zip`，解压后双击 `bin\start-sql-console.cmd`。
  包内说明见 `src/main/dist/README.md`。
- **URL 怎么写**：默认驱动是 MariaDB Connector/J（LGPL-2.1）——
  `jdbc:mariadb://host:3306/db`；连 MySQL 服务器用 `jdbc:mysql://host:3306/db?permitMysqlScheme=true`。
  换 MySQL 原生驱动：把 jar 放进 `lib\`，在连接的「驱动类名」里填 `com.mysql.cj.jdbc.Driver`，
  URL 不用改。
- **执行语义**：输入框按 `;` 切成多条语句逐条执行（引号里 / 注释里的分号不切）；
  **一条失败就停**，页面指出「第几条失败、错误是什么」；同一个连接是常驻会话，
  `SET` 的会话变量与 `START TRANSACTION` 之后的未提交事务会保留到断开为止。
- **页面预览**：每个结果集最多取回 `-MaxRows` 行（默认 **10000**，超出标记「已截断」）；
  页面分批渲染（先 200 行，点「再显示 500 行」继续追加）—— 一次把上万行铺进 DOM 会把页面卡死。
- **导出 CSV**：点「导出全部 CSV」会**重新执行那条查询**并流式写出全部行（不受 `-MaxRows` 限制，
  服务端不保留结果集，内存只随一行增长）。所以：导出的是「导出那一刻」的数据；只支持查询语句
  （`UPDATE` / `DELETE` 不提供导出 —— 重放会第二次改数据）；中途失败时 CSV 末尾会有一行
  `# 导出中断：...`。文件带 UTF-8 BOM，Excel 打开中文不乱码。
- **配置与历史**：默认在 `%USERPROFILE%\.zyd-sql-console\`（`profiles.json` / `history.json`，
  历史保留最近 300 条）。**勾了「记住口令」的连接，口令明文存在 `profiles.json`**（与
  ops-toolkit 的 credentials properties 同一种做法）；不勾则只在进程内存里。用 `-State <目录>` 改位置。
- **界面语言**：顶栏右侧可切中文 / English（默认中文，选择存在浏览器 `localStorage`
  的 `sql-console.locale`）；静态文案走 `data-i18n`，动态文案走 `sql-console-i18n.js` 的 `t()`。
- **只绑 `127.0.0.1`、不做认证**：页面能对配置里的任意连接执行任意 SQL（含 `DROP`）。
  不要改成对外监听、也不要把端口转发出去；需要远程使用时走受控隧道并在前面加认证。
- **批量改结构（跨分片库）**：工具栏「批量 DDL…」里选 scope（`user` / `zone` / `all` 是分片库；
  `resource` / `config` / `gm` / `warzone` 是单库），先「预览计划」看清要动哪些库，再执行。
  **分片范围的连接必须指向资源库**（实例与库名从 `LogicDbSource` / `PhysicalDbSource` 发现，
  与 §4.4 的 `DdlBatchMain` 是同一份代码）；单库范围连目标实例即可。脚本必须幂等、
  **分片范围不能写 `USE`**；单库失败即停，修好后整批重跑（已成功的库再跑是空操作）。
- **它不该做的事**：批量建表 / 加列也可以直接用 §4.4 的 `DdlBatchMain`（命令行、报告落盘、
  适合流水线）；控制台的批量 DDL 适合「先看一眼计划、再点执行」的场景。

---
