# 使用手册（面向使用者）

> **这份文档写给谁**：要用这套引擎的人 ——
> ① 集成方（写客户端、连引擎）；② 运维（部署、改配置、排障）；③ 压测（量承载量）。
>
> **不写给谁**：改引擎内部的人。内部实现、取舍理由、并发约定在
> `game-platform/engine/docs/`（引擎）与 `game-platform/windowbench/docs/`（压测工具）里；
> 本手册只讲「怎么用 + 为什么这样用 + 看到这个现象该改什么」。
>
> 文中所有命令都在本仓库实测过（2026-10-20，Windows / JDK 25 / 回环）。
> 路径以仓库根 `<repo>` 为例，换成你自己的路径即可。

---

## 0. 先看这一页：六条硬事实

这六条是"不知道就会卡住"的部分，其余都可以按需查。

| # | 事实 | 不知道的后果 |
|---|---|---|
| 1 | **引擎只用 SLF4J 门面，日志绑定由你提供** | 启动失败，而且失败原因被 NOP logger 吞掉：只看到"引擎启动失败"，上方一行日志都没有 |
| 2 | **配置路径优先取系统属性**；`mainserver` 未传 `-D` 时自动补模块自带的 `classpath:mainserver-config/`（显式 `-D` 仍然优先） | 改了外部 `config/engine.yaml` 却不生效 —— 因为你没传 `-D`，进程读的是模块自带那份 |
| 3 | **配了就必须生效**：`tls` / `kcp.aead` / `perSessionKeys` 缺键一律**启动期失败** | 不会有"以为加密了、其实明文"这条路径，但会"少配一个键就起不来" |
| 4 | **UDP / KCP 是两条通道**：可靠通道（TCP/WS）登录发凭证 → 数据通道认领 | 不做认领，数据通道上连心跳都收不到（引擎整包丢弃） |
| 5 | **帧格式 `[4字节长度][1字节类型][消息体]`**（长度 = 类型+消息体，大端） | 长度算错 → 半截帧 → 数据报被丢弃并计数 |
| 6 | **浏览器连不上裸 UDP / KCP**（H5 只能走 WebSocket/wss） | 把"支持 H5"当成选 UDP 的理由，做完发现前端用不了 |

---

## 1. 三条上手路径

### 路径 A：先看到数字（一条命令，不需要准备任何东西）

压测工具会**自己写配置、自己生成 proto 测试样例、自己在进程内起引擎**，所以这条路径零前置。

```bash
cd game-platform/windowbench
mvn -q test-compile                                    # 只需要编译一次
mvn -q dependency:build-classpath -Dmdep.outputFile=cp.txt

# PowerShell
java -cp "target/test-classes;target/classes;$(Get-Content cp.txt -Raw)" `
     com.zyd.game.windowbench.tools.RunOwnEngineBaseline `
     --mode=pingpong --transport=tcp --conns=4 --duration=5 --warmup=2 --repeat=3

# bash / Git Bash
java -cp "target/test-classes:target/classes:$(cat cp.txt)" \
     com.zyd.game.windowbench.tools.RunOwnEngineBaseline \
     --mode=pingpong --transport=tcp --conns=4 --duration=5 --warmup=2 --repeat=3
```

**你会看到**（实测，4 连接 / 3 次重复）：

```
  conns=4 → 吞吐中位 56414 次往返/秒（极差 …），p50 …us，p99 …us，失败=0
留底完成：.../windowbench/results/2026-10-20_xxxxxx-own-engine-pingpong-tcp
```

> **这个 5.6 万是"串行模型"的数字，不是引擎上限**：默认 `--in-flight=1`（发一条等一条），
> 吞吐被物理钉在 `1/RTT`。同一台机器加 `--in-flight=16` 能到 **24.6 万**（详见 §6.4）。

**结果在哪**：`game-platform/windowbench/results/<时间戳>-<模式>-<链路>/`，其中
`engine-config/` 是这一轮**真实用过**的引擎配置 —— 可以直接拷走当你自己的配置模板（见 §2.2）。

### 路径 B：要一个自己的引擎进程（推荐给要接客户端的人）

用 `engine-demo` 里的 `RunEngine`（它就是"单独起一个引擎"的入口），然后让压测端连它：

```bash
# 1) 编译 + 取 classpath（一次性）
cd game-platform
mvn -q -pl engine-demo -am install -DskipTests
cd engine-demo
mvn -q dependency:build-classpath -Dmdep.outputFile=cp.txt

# 2) 起引擎（下面 4 个 -D 的含义见 §2.3）
java -Dcom.zyd.game.engine.configPath=/path/to/config \
     -Dcom.zyd.game.engine.workspaceConfigPath=/path/to/config/workspace.yaml \
     -Dcom.zyd.game.engine.protoDescSetPath=/path/to/config/proto \
     -Dcom.zyd.game.engine.protoMappingPath=/path/to/config/proto \
     -cp "target/classes;$(Get-Content cp.txt -Raw)" \
     com.zyd.game.engine.demo.RunEngine
```

**你会看到**（实测）：

```
[RunEngine] READY TCPNettyEngine=58052
[RunEngine] 引擎已启动（配置目录见上方）。Ctrl+C 优雅关闭。
```

`READY` 行是**给脚本解析的**：`[RunEngine] READY <引擎类名>=<实际端口>`。
配置里把 `port` 写成 `0`（让 OS 分配）时，只有这一行能告诉你端口是多少。

```bash
# 3) 让压测端连它（--engine=external 表示"引擎已在别处跑着"）
cd game-platform/windowbench
java -cp "target/test-classes;target/classes;$(Get-Content cp.txt -Raw)" \
     com.zyd.game.windowbench.tools.RunOwnEngineBaseline \
     --engine=external --host=127.0.0.1 --port=58052 \
     --mode=pingpong --conns=2 --duration=3 --warmup=1
```

实测输出：`22366 次往返/秒，p50=70us，p99=415us，失败=0`。

> **这是"分不了机器"时的替代方案**：压测端与被测端在**两个 JVM**里（各自堆、各自线程），
> 数字不再被"两边抢同一批 CPU"污染；但网络仍是回环（不丢包、不排队、RTT≈0），
> 所以**看不到广域网的代价**。要模拟弱网请用 `--loss`（§6.2）。

### 路径 C：压真实业务服

`windowbench` 的 **fleet（舰队）模式**压的是真实 上游工程 语义的游戏服（登录、业务码都是那套）。
对着本仓库的自有引擎**跑不通**（自有引擎没有那些业务处理器），所以：

```bash
cd game-platform/windowbench
java -cp "..." com.zyd.game.windowbench.cli.FleetMain \
     --host=10.0.0.5 --port=9100 --zone=1 --players=100 --script=idle --duration=30
```

选项表见 `windowbench/README.md`，脚本、额度与编排语义见 `windowbench/docs/02-fleet-load.md`。
只想确认"工具链本身是对的"时，用 `RunFleetAgainstStub`（自带替身服务器，不依赖任何外部设施）。

#### 路径 C 的数据库：`--zone=auto` 用的 JDBC 驱动

`--zone=auto` 会去 `resource` 库的 `ZoneConfig` 表查「这台服服务哪些 zone」（连接信息来自
`msWorkspaceConfig.xml` 的 `Resource_URL` / `Resource_User` / `Resource_Password`）。

**默认驱动是 MariaDB Connector/J（LGPL-2.1），随包分发**（2026-11-17 起）。
MySQL Connector/J 仍然支持，但要**由部署方自备**（它是 GPL-2.0，不能被商业授权版携带）。

| 项 | 结论 |
|---|---|
| 默认带什么 | `org.mariadb.jdbc:mariadb-java-client`（LGPL-2.1，与 AGPL-3.0 兼容）。发行包的 `lib/` 里就有它 |
| 为什么默认不是 MySQL 驱动 | MySQL Connector/J 是 **GPL-2.0 + FOSS 例外**。以 AGPL 分发时 8.0.x 的 Universal FOSS Exception 覆盖得住，但那条例外**明确不覆盖「与非 FOSS 软件一起分发」**——即商业授权版不能带它 |
| 换回 MySQL 原生驱动 | 把 `mysql-connector-j-*.jar` 放进 `<发行根>/lib/`，再把**两处**驱动类名改成 `com.mysql.cj.jdbc.Driver`（见下一节「驱动类名出现在两处」）。URL 不用动 |
| 本机/IDE 怎么跑通 | 默认即可（驱动已打包）；要用 MySQL 驱动就 `mvn -Pmysql-driver ...`（见 `windowbench/pom.xml` 里该 profile 的注释） |
| 忘了放驱动会怎样 | 直接报 **「classpath 上没有能处理该 URL 的 JDBC 驱动」**，并给出上面两条办法。**不会**说成「网络/密码问题」（这条由 `ZoneResolverDriverTest` 守着） |
| 不想碰数据库 | 显式给 `--zone=<id>`，完全跳过自动解析 |
| 口令是密文怎么办 | `Resource_CipherPwd=true` 时口令是 DES 密文，需要 `-Dwindowbench.workspace.cipherKey=<密钥>`；**本工具不再内置密钥**（那是目标系统的密钥），不传就明确报错。也可以把配置改成明文（`Resource_CipherPwd=false`） |

**驱动怎么选（2026-11-19 起，比上一版简单）**：连接**不再依赖任何一处配置里的驱动名** ——
文件里的 `Resource_Driver` **不再被读**（自有 `ResourceRoot` 用 `DriverManagerDataSource`），
表里的 `ResourceConf.Driver` 只当**建议值**：加载得到就照它指定，加载不到就**不指定**并交给
JDBC 4 按 URL 前缀自动发现（同时记一条 WARN）。

| 位置 | 现在的作用 | 改错了会怎样 |
|---|---|---|
| `msWorkspaceConfig.xml` 的 `Resource_Driver` | **不生效**（保留只为兼容旧配置） | 什么也不会发生；`DbDriverPreflight` 会把「驱动列与 classpath 不一致」报成一条 WARN |
| resource 库 `ResourceConf` 表的 `Driver` 列 | **建议值**：能加载就指定，加载不到就自动发现 | 加载不到时只多一条 WARN，连接照样建得起来 |

所以**换驱动 = 只换 jar**，配置两处都不用改（2026-11-17 实测：classpath 上只有 MariaDB 驱动也能连
MySQL 5.7.44，`getDriverName()` 显示 `MariaDB Connector/J`）。

**唯一仍然必须有人认领 URL 的情形是 JDBC 监控**：`enableJdbcMonitor=true` 时旧实现会把驱动换成
`com.p6spy.engine.spy.P6SpyDriver`、URL 换成 `jdbc:p6spy:...`，而 `p6spy` 已随 `jdbcmonitor` 退出。
本工程现在的处置是**启动期硬失败并指名库组/库**（`DbMonitorPreflight`，在建池之前），
而不是「池建成功、每次取连接才 `No suitable driver`」。
注意：`p6spy` 是**开发期**的 SQL 排查工具，不是运行期能力 —— 共享 / 生产配置保持 `false`。

### 连接池：自有装配（`data-support` + `db.runtime`）

连接池与数据库访问层**全是自有的**（2026-11-19 起不再依赖外部 `dbconnector`）：

| 层 | 位置 | 是什么 |
|---|---|---|
| 装配逻辑 | `game-platform/data-support`（`com.zyd.game:data-support`，包 `com.zyd.game.jdbc.pool`） | `HikariPools` 建池 + `DriverPreflight` 体检。**不依赖任何外部构件**，游戏服 / 跨服 / 压测都能用 |
| 配置树 | `mainserver` 的 `db.config` / `db.conf` / `db.crypto` | 读资源库三张表 → 不可变配置树；口令解密；配置优先级解析 |
| 建池与门面 | `mainserver` 的 `db.runtime` | `DbManager` 按配置树建池、`DbGroup` 按分片键选库、`Db` 发 SQL |

**多个逻辑库共用一个连接池（2026-11-19 修正）**：`DbManager` 按 `ConnPoolSpec` 的**值**去重
（与外部 `ConnPoolProvider` 按 `ConnPoolInfo` 去重同语义）。基线里 14 个逻辑库全部指向同一个物理库，
所以只建 **1 个**池；库名在**每次借连接**时 `setCatalog` 下发（不是写进池配置 —— 池是共用的，
写进去就变成「谁最后建池谁决定库名」）。判据：启动日志里
`<DbManager> 库组已就绪：groups=[...] dbs=[...] pools=1`；若 `pools` 等于库数，
说明去重失效（实测启动期 14 × `minimumIdle=20` = 280 条连接，超过 MySQL 默认
`max_connections=200`，日志 60 条 `Too many connections`）。

**配置里有两行不是池参数**：`ResourceConf` 里 `ConfType='connPool'` 段的 `connPoolClassName` 和
`connPoolProperties`。

- `connPoolClassName`（历史上指向外部 `HikariCPConnPool` 或本工程曾经的 `OwnConnPool`）只是「配置里
  写的是哪个连接池实现」的记录。建池固定走 `DbManager` + `data-support` 的 `HikariPools`，**改它不会有
  任何效果**；`OwnConnPool` 这个类也已删除。
- `connPoolProperties` 的值是一个配置类型名（缺省就是 `connPool`），表示「去哪一段取池参数」。

这两行由 `ResourceDbConfigLoader` 读配置时取走，不会传给建池层。`HikariPools` 只认 Hikari 的属性名、
**没有任何白名单**：`connPool` 段里其余的键写错（例如把 `maximumPoolSize` 写成 `maxPoolSize`）会在
启动期失败，而不是静默按默认值跑。以后要在 `connPool` 段里加「不是池参数」的键，在
`ResourceDbConfigLoader` 里照这两个键的样子取走。

**驱动那一列的三态行为**（`HikariPools.applyDriverIfUsable`，2026-11-17 实测）：

| 资源库 `ResourceConf.Driver` | 行为 |
|---|---|
| 空 / NULL | **不指定**驱动，走 JDBC 4 按 URL 自动发现 |
| 非空且 classpath 上能加载 | 照旧指定（尊重显式配置） |
| 非空但 classpath 上加载不到 | **不指定**并记一条 WARN（「改为按 URL 自动发现」）—— 这就是「换驱动只换 jar」 |

**宽容的边界：URL 必须有人认领**。上面第 3 条只对「有别的驱动能处理这个 URL」有效。
反例是 **JDBC 监控开关**：`enableJdbcMonitor=true` 时旧实现会把驱动固定成
`com.p6spy.engine.spy.P6SpyDriver`、URL 换成 `jdbc:p6spy:...`；**P6Spy 不在 classpath 时
没有任何驱动认领那个前缀**。本工程的处置是启动期硬失败并指名库组/库（见下一节），
所以不会出现「池建成功、每次取连接才 `No suitable driver`」。

**配套：业务库 URL 要带 `permitMysqlScheme=true`**。`ConfType='db'`、`ConfKey='url'` 那一行是
URL 模板（含 `${IP}` / `${Port}` 占位）。classpath 上只有 MariaDB 驱动时，模板不带这个参数会让
`checkUrlServable` 当场失败（这是正确行为：没人认领 `jdbc:mysql:` 前缀）。MySQL 驱动忽略该参数，
所以加上它对「换回 MySQL」零影响：

```sql
UPDATE ResourceConf SET ConfValue = CONCAT(ConfValue, '&permitMysqlScheme=true')
 WHERE ConfType = 'db' AND ConfKey = 'url' AND ConfValue NOT LIKE '%permitMysqlScheme%';
```

**启动期两道体检（已内置，顺序不能换）**：`DbConfigInitial` 读一次配置树，然后

1. `DbDriverPreflight.report(groups)` → `data-support` 的 `DriverPreflight`：把「驱动列在当前 classpath
   上加载不到」的库一次性列出来，并说明「这些连接仍会建立，剩下的只是配置漂移」。
   判据：日志里出现 `<DriverPreflight> 有 N 个驱动类在当前 classpath 上加载不到`；
2. `DbMonitorPreflight`（在 `ResourceDbConfigLoader` 末尾，仍早于建池）：`enableJdbcMonitor=true`
   就**直接失败**并指名库组 / 库 —— 因为 `jdbcmonitor` / `p6spy` 已退出，这个开关**没有任何实现**。
   判据：错误信息里带库组名与库别名，而不是「没有任何驱动能处理这个 URL」。

**还没做的**：三条 parity 用例仍以外部 `dbconnector` 作参照物（所以它留在 `test` 作用域）。
计划是改成 golden 向量后彻底删掉，见 `archive/plans/done/dbconnector-exit-plan.md` §13.4。

**URL 写法（两边通用）**：保留 `jdbc:mysql://` 前缀，但**必须带 `permitMysqlScheme=true`**：

```
jdbc:mysql://<host>:3306/<db>?permitMysqlScheme=true
```

- MariaDB 3.x 驱动：不带这个参数会拒收 `jdbc:mysql:` 前缀（报 `No suitable driver found`）；
- MySQL 8 驱动：**忽略**这个未知参数（同一 URL 实测两边都能连），所以切回 MySQL 时 URL 不用改。

也可以用 `jdbc:mariadb://<host>:3306/<db>`，但那样切回 MySQL 就要改 URL —— 不推荐。

**兼容性实测（2026-11-17，MySQL 5.7.44）**：

| 组合 | 结果 |
|---|---|
| `org.mariadb.jdbc.Driver` + `jdbc:mysql://...?permitMysqlScheme=true`（`DriverManager`） | 通过，自报 `MySQL 5.7.44` |
| 同上，走 **HikariCP 2.7.2**（本工程实际用的池） | 通过，`SELECT VERSION()` → `5.7.44` |
| `org.mariadb.jdbc.Driver` + `jdbc:mysql://...`（**不带** permitMysqlScheme） | 失败：`No suitable driver found` |
| `com.mysql.cj.jdbc.Driver` + 同一 URL（带 permitMysqlScheme） | 通过（未知参数被忽略） |

**选哪个驱动**（你自己的业务侧也要用库时，同样适用）：

| 驱动 | 许可 | 取舍 |
|---|---|---|
| `org.mariadb.jdbc:mariadb-java-client` | **LGPL-2.1** | 与 MySQL 服务器线协议兼容；与 AGPL-3.0 兼容，两种授权下都能随包分发。**默认选它**。代价：极少数 MySQL 专属特性/认证插件要自己验证 |
| `com.mysql:mysql-connector-j`（8.0.31 起的新坐标；旧坐标 `mysql:mysql-connector-java`） | GPL-2.0 + FOSS 例外 | 官方、兼容性最好。**不要打进你的发行包**；作为使用方自备的运行时依赖，GPL 义务落在部署方，这是最干净的用法 |

**连接池**：用 **HikariCP**（`com.zaxxer:HikariCP`，Apache-2.0），不要用 c3p0
（LGPL-2.1 / EPL-1.0 双许可）—— 后者是上一版外部的 `dbconnector` 带进来的，已经随它一起删掉了。
池是**你的业务侧**的选择，`game-platform` 不替你决定：本工程的库只依赖 `java.sql`，
所以换池不需要改本工程的任何代码。

### Redis：自有客户端（`data-support` 的 `redis` 包 + `redis` 装配层）

Redis 客户端**全是自有的**（2026-11-18 退出外部 `redismoudle`；2026-11-19 客户端层抽到公共模块）：

| 层 | 位置 | 是什么 |
|---|---|---|
| 客户端 | `game-platform/data-support`（`com.zyd.game:data-support`，包 `com.zyd.game.redis`） | 节点表（`RedisManager`）、连接池（`JedisRedisNode`）、六条命令（`RedisNode`）、跨进程锁（`RedisLock`）。只认 `RedisNodeSpec`，**不认识配置来源**，别的角色也能用 |
| 配置读取 | `mainserver` 的 `redis.RedisConfigLoader` | 读 `RedisSource` + `redisresourceconf`（按用途 / 节点名查池参数）。多地址与 `IsStartReadFromSlave=true` **启动期失败** |
| 生命周期 | `mainserver` 的 `redis.RedisProvider` | 启动建池、关服关闭；把「用途 → 节点」暴露给区服 |

**必须知道的三件事**：

- 只实现六条命令（`get/set/del/incr/expire/mset`）。要加就在 `RedisNode` 上加，
  **不要**在调用点自己借连接（那会让连接泄漏与超时口径各写一份）；
- 只支持**单实例**：`Urls` 配多个地址会启动期失败 —— 悄悄只连第一个会让键落到别的分片、
  读不到旧数据，而现象只是「缓存不命中 / 锁不住」；
- 日志器名随模块搬家变了：`RedisManager` 现在用 `com.zyd.game.redis.RedisManager`
  （原 `com.zyd.game.gameserver.log.default`）。按旧日志器名调级别的 log4j2 配置要同步改。

---

## 2. 起一个引擎（详细）

### 2.1 你需要准备什么

| 东西 | 必需 | 说明 |
|---|---|---|
| JDK 25 | ✅ | 编译目标是 25（父 pom 的 `maven.compiler.release`） |
| `base-util` + `protobuf-support` + `engine` + `engine-api` + `actor-virtual` jar | ✅ | `mvn -pl engine-demo -am install` 会装进本地仓库。`base-util` 是最底层的工具包（零第三方依赖），`proto` 是协议层（描述符池 / cmd 映射 / 动态消息），`engine` 依赖它们 |
| **SLF4J 绑定** | ✅ | 例如 log4j2（`log4j-api` + `log4j-core` + `log4j-slf4j2-impl`；slf4j 2.x 用这个绑定，旧的 `log4j-slf4j-impl` 会被静默忽略）。`engine-demo` 已自带，见 §2.5 |
| 配置目录 | ✅ | 至少 `engine.yaml`；多端点要 `transport.yaml`；心跳用 JSON 要 `handler.yaml` |
| proto 描述符集 + cmd 映射 | ✅ | `protoDescSetPath` / `protoMappingPath`，**没配就是启动期失败** |
| 工作区目录 | ✅ | 存 `port.txt` / `pid.txt`（运行状态，不做实例互斥），由 `workspaceConfigPath` 的父目录决定；不存在时会自动创建 |

### 2.2 最小配置示例（可以直接抄）

`config/engine.yaml`：

```yaml
# 监听地址（不写 = 0.0.0.0）
host: "0.0.0.0"
# 只有在没配 transport.yaml 的 transportEngines 时才用这个端口；写 0 = OS 分配
tcpServerPort: 61234
# 单个上行帧的长度上限（字节）
tcpInByteNumLimit: 65536
tcpMaxConnLimitPerIP: 1000000000
tcpTotalMaxConnLimit: 10000
# Netty IO（worker）线程数：0 = 内置默认（4，保持改造前行为）；正数才是指定值；负数启动期失败。
# 组是进程级共享的，只在首次创建时生效（同一进程里改它需要重启）。
ioWorkerThreads: 0
# 优雅停服宽限期（毫秒）：0 = 立即停服；正数 = 先停监听并等在途请求排空（最多这么久）再关闭。
# 观察者可覆写 onServerDraining() 在这一步广播停服公告。
shutdownDrainTimeoutMS: 0

session:
  validateTimeoutMS: 60000     # 登录校验窗口
  idleStartTimeS: 7200         # 空闲多久开始发空闲事件
  idleEventPeriodMS: 60000     # 空闲事件的周期
  idleKickoutTimeS: 10800      # 空闲多久踢掉

print:
  output: true                 # 每条响应的 debug 日志
  pingPongOutput: false        # 心跳的 debug 日志（压测时务必 false）
```

`config/handler.yaml`（只在你需要"心跳用 JSON"时才需要；默认是 protobuf）：

```yaml
messageHandlerFactory:
  handlers:
    - type: 3
      requestMsgInputType: 1     # 0=protobuf，非 0=JSON
```

> **更省事的做法**：随便跑一次路径 A，把 `platform-results/<时间戳>-.../engine-config/` 整个目录拷走 ——
> 里面有 `engine.yaml` / `transport.yaml` / `handler.yaml` / `proto/`，是**实测能跑起来**的那一份。

### 2.3 系统属性（引擎只认这四个 + 一个日志配置）

| 系统属性 | 默认 | 作用 | 配错的后果 |
|---|---|---|---|
| `com.zyd.game.engine.configPath` | `./config/` | 配置目录 | 读不到就是全默认值（可能起在 61234） |
| `com.zyd.game.engine.workspaceConfigPath` | `./config/workspace.yaml` | **它的父目录 = 工作区目录**：同名文件覆盖配置目录、`port.txt`/`pid.txt` 写在这里（目录会自动创建） | 路径无法创建/写入，或 `workspace.yaml` 作为旧版单文件覆盖存在时，启动失败 |
| `com.zyd.game.engine.protoDescSetPath` | 无 | protobuf 描述符集（`.ds` 文件或目录） | **没配 = 启动期失败** |
| `com.zyd.game.engine.protoMappingPath` | 无 | cmd ↔ 消息类的映射 xml（或目录） | **没配 = 启动期失败** |
| `log4j.configurationFile` | classpath 里的 `log4j2.xml` | 日志配置 | 配了但文件不存在 → log4j2 报错并退回默认（只有 ERROR） |

### 2.4 启动日志怎么读

```
09:42:44.582 INFO  [main] com.zyd.game.engine.default - <TCPNettyEngine> listening on /[0:0:0:0:0:0:0:0]:50809 (明文)
[RunEngine] READY TCPNettyEngine=50809
```

- `listening on ... (明文)` / `(TLS)`：这是**每个端点实际绑到的地址**。写了 `tls` 块就会是 `(TLS)`；
  如果这里是 `(明文)` 而你配了 TLS —— 说明那段没落在**这个端点**上（见 §3.3）。
- **`<TransportEventLoopGroups> … （epoll=true/false …）`**：这一行决定"跑的是 Linux 原生传输还是 NIO"。
  **Windows 上 `epoll=false` 是正常的**；**Linux 上出现 `epoll=false` 必须查** ——
  说明 epoll 原生库没加载上（最常见原因：`netty.epoll.classifier` 是 `linux-x86_64`
  而生产是 aarch64），此时功能正常但吞吐/延迟都更差，且**不会报错**。
- `READY` 行：脚本用它拿端口。
- 启动期失败一定伴随 `ERROR ... server start error.` + 堆栈，**先看堆栈第一行的异常类型**（§7 有对照表）。

**关闭**：`Ctrl+C`（走 shutdown hook 优雅关闭），或启动时给 `--seconds=<n>` 到点自关。
关闭日志顺序固定：`shutting down actor runtime` → `before/after extensions destroy` → `shutdown over!`。

### 2.5 日志绑定（必须自己提供）

引擎**只用 SLF4J 门面**，绑定由运行方给。没有绑定的现象：

```
[RunEngine] 引擎启动失败（见上方日志）：本次不监听任何端口，退出码 1。
```

而"上方日志"是**空的** —— 因为 `EngineLogger.ensureInit()` 抛出的
`Init Engine Logger fail!` 本身也要经过那个（NOP）日志器。

`engine-demo` 已经自带 log4j2 绑定与 `log4j2.xml`（控制台、INFO 级、Netty 压到 WARN）。
**你自己部署时**至少要把这三样放进 classpath：

```
log4j-api-2.26.1.jar  log4j-core-2.26.1.jar  log4j-slf4j2-impl-2.26.1.jar
```

或者用 `slf4j-simple`（更小，但链路字段 `traceId` / `sessionKey` / `msgType` 取不到 ——
它的 MDC 是空实现，启动时会打一条 WARN 提示你）。

> **日志器名是契约**：`com.zyd.game.engine.default` / `.shutdown` / `.monitor`。
> 你写 `log4j2.xml` 时按这三个名字配 logger，**不要**按包名猜（`com.zyd.game.engine.*` 是错的）。

---

## 3. 配置速查

### 3.1 五个文件谁管什么（以及覆盖顺序）

| 文件 | 管什么 |
|---|---|
| `engine.yaml` | 网络、会话、打印、IP 黑白名单 |
| `transport.yaml` | 传输端点列表（TCP / WebSocket / UDP / KCP，含 TLS 与各自的子块） |
| `handler.yaml` | 处理器表的**载荷格式**、管理通道（admin） |
| `extension.yaml` | 扩展表 + 扩展观察者 |
| `observer.yaml` | 服务端观察者（生命周期钩子） |

**加载顺序**（后者按键覆盖前者，**键出现才生效**）：

1. 配置目录（`configPath`）下的这 5 个文件；
2. **工作区目录**（`workspaceConfigPath` 的父目录）下的**同名**文件 —— 只想覆盖端口就放一个只写 `tcpServerPort` 的 `engine.yaml`；
3. `workspace.yaml`（旧版单文件覆盖，仍生效但会告警，建议改用第 2 种）。

把某段写到"不属于它"的文件里**仍然会生效**，但会打一条告警指名该挪到哪个文件。

### 3.2 `engine.yaml` 键表

| 键 | 默认 | 说明 |
|---|---|---|
| `host` | `0.0.0.0` | 监听地址 |
| `tcpServerPort` | — | **只在没配 `transportEngines` 时**生效；配了端点列表后这个键不生效（会告警） |
| `tcpInByteNumLimit` | — | 单个上行帧长度上限；UDP 的接收缓冲默认 = `4 + 它` |
| `tcpMaxConnLimitPerIP` | — | 单 IP 连接上限 |
| `tcpTotalMaxConnLimit` | — | 总连接上限 |
| `ioWorkerThreads` | `0` | 共享 event loop 组的 worker 线程数：`0` = 内置默认（4，改造前行为）、正数 = 指定、负数 = 启动期失败。**只在组首次创建时生效**（进程级共享） |
| `shutdownDrainTimeoutMS` | `0` | 优雅停服宽限期（毫秒）：`0` = 立即停服；正数 = 先停监听、等在途请求排空（最多这么久）再回滚。观察者可覆写 `onServerDraining()` 广播停服公告 |
| `enableXtPBResponseWithSeq` | `false` | 响应是否带序号（与客户端约定一致才行） |
| `ipWhiteFile` / `ipBlockFile` | 不配 = 空名单 | 相对**工作区目录**；每行一个 IP，段写 `192.168.1.1-3`（不是 `1.1-1.3`） |
| `session.validateTimeoutMS` | — | 登录校验窗口 |
| `session.idleStartTimeS` / `idleEventPeriodMS` / `idleKickoutTimeS` | — | 空闲检测三段（UDP/KCP 的会话回收**也走这套**，没有专属键） |
| `print.output` / `print.pingPongOutput` | — | 只影响 debug 日志 |

### 3.3 `transport.yaml`：端点与子块

```yaml
transportEngines:
  - className: "com.zyd.game.engine.transport.tcp.TCPNettyEngine"          # 可省略 = TCP
    port: 61234
  - className: "com.zyd.game.engine.transport.websocket.WebSocketNettyEngine"
    port: 61235
  - className: "com.zyd.game.engine.transport.udp.UdpNettyEngine"
    port: 61236
    udp:
      maxDatagramBytes: 1400
      claimTimeoutMS: 5000
  - className: "com.zyd.game.engine.transport.kcp.KcpNettyEngine"
    port: 61237
    kcp:
      mtu: 1400
      interval: 10
      aead:
        key: "…64 个 hex 字符…"
        keyId: 7
        perSessionKeys: true
```

**端点表的两条硬约束**（都在启动期校验）：

- `port` **必填**，不会回落到 `tcpServerPort`；`0` = OS 分配（本地调试常用）。
- 端口不能重复（一个端口只能绑一个引擎）；重复会指名是第几项。

**`tls` 子块**（TCP / WebSocket 端点才认；配在 UDP / KCP 上**启动期失败**）：

| 键 | 默认 | 说明 |
|---|---|---|
| `certFile` | — | 证书链（PEM），必填 |
| `keyFile` | — | 私钥（PEM，**必须是 PKCS#8**：`-----BEGIN PRIVATE KEY-----`） |
| `keyPassword` | 不写 = 私钥未加密 | |
| `clientAuth` | `none` | `none` / `optional` / `require`（mTLS） |
| `trustCertFile` | — | 签发客户端证书的 CA；`clientAuth != none` 时**必填** |

PKCS#1 私钥先转换：`openssl pkcs8 -topk8 -nocrypt -in old.key -out server.key`

**`udp` 子块**（只对 UDP 端点有意义；配在别的端点上启动期失败）：

| 键 | 默认 | 说明 |
|---|---|---|
| `maxDatagramBytes` | `4 + tcpInByteNumLimit` | 单个数据报接收上限。配小了**静默截断**大消息，建议公网 1200~1400 |
| `claimTimeoutMS` | `5000` | 认领凭证有效期 **同时**是未认领会话的回收超时。**配多少由客户端的重试预算决定**：`≥ 认领重试次数 × 单次等待上限`（默认 3×3s=9s → 配 **10000**）。实测 20% 丢包下 5s 会出现 `EXPIRED`（多一轮重新登录），10s 与 30s 都是 0 次 —— 够用后再配大没有收益，反而延长"伪造源地址可占用的未认领会话" |

**`kcp` 子块**（只对 KCP 端点有意义）：

| 键 | 默认 | 范围 | 说明 |
|---|---|---|---|
| `mtu` | `1400` | `[50,1500]` | 单个 KCP 分段上限，同时决定接收缓冲；开 AEAD 时须 `mtu + 33 <= 1500`（即 ≤1467） |
| `nodelay` | `1` | `0/1/2` | 0=普通（RTO 下限 100ms）、1=无延迟（30ms）、2=更激进 |
| `interval` | `10` | `[10,5000]` | 内部刷新间隔（毫秒） |
| `fastResend` | `2` | `0`=关闭 | 快速重传阈值 |
| `noCongestionControl` | `1` | `0/1` | 帧同步通常关掉拥塞控制 |
| `sndWnd` / `rcvWnd` | `128/128` | `rcvWnd >= 128` | 窗口（分段数） |
| `claimTimeoutMS` | `5000` | 正数 | 与 `udp.claimTimeoutMS` 同语义 |

**`kcp.aead` 子块**（默认关闭；写了就必须生效）：

| 键 | 默认 | 说明 |
|---|---|---|
| `key` | — | **32 字节密钥的 hex（64 字符）**，不要 `0x`、不要空格 |
| `keyId` | `1` | 线上明文头里的密钥标识，正整数 |
| `perSessionKeys` | `false` | `true` = 每条会话用「PSK + 登录凭证」派生的密钥（客户端必须做同样的事） |

线上格式：`[1字节版本][4字节keyId][12字节nonce][密文][16字节 GCM tag]`，**每个数据报多 33 字节**。

### 3.4 `handler.yaml` / `extension.yaml` / `observer.yaml`

`handler.yaml`：

```yaml
messageHandlerFactory:
  handlers:
    - type: 3                  # 1=ADMIN 2=CmdPb(无序号) 3=PING_PONG 4=CmdPb(带序号)
      requestMsgInputType: 1   # 0=protobuf，非 0=JSON

admin:                         # 两个通道各自独立，且都 fail-closed（没配齐 = 禁用）
  accessibleIpRegex: '^127\.0\.0\.1$'
  user: 'gm'
  password: 'change-me'
  superUserMd5: ''             # 比对的是 MD5 十六进制串（小写），不是明文
  superPasswordMd5: ''
```

- **不要写 `clazz`**：处理器类由代码里的枚举决定，配了会打 WARN 且不生效。
- 带反斜杠的正则请用**单引号**（YAML 双引号里 `\.` 是非法转义，会直接报 `Failed to load yaml config`）。

`extension.yaml` / `observer.yaml`：都是"按类名反射创建（无参构造）"，类名写错 = 启动期失败并带 id 与类名。

```yaml
extensionFactory:
  observer:
    className: "com.example.MyExtensionObserver"
  extensions:
    - id: -1
      className: "com.example.extension.AdminExtension"
```

```yaml
serverObserver:
  className: "com.example.MyServerObserver"
```

### 3.5 游戏服的内容表配置（来源可配：`configSource`）

`mainserver` 的货币、材料等配置由 **Luban** 生成「内容表产物」，启动时装载一次 ——
与上面引擎的 5 个 yaml 无关。Luban 工程在 `game-platform/export/luban/`。

**来源有两种，默认从库读**（2026-12-08）：

| 来源 | 怎么开 | 说明 |
|---|---|---|
| **`db`（默认）** | 什么都不写，或 `-Dcom.zyd.game.configSource=db` | 启动时读 `platform_config.config_snapshot` 里该环境的**生效快照**（GM 上传并切换的那一份），解包到本地缓存后装载 |
| `file` | `-Dcom.zyd.game.configSource=file` + `-Dcom.zyd.game.configDir=<目录>` | 读本地目录（`item_tb*.json` + `manifest.jsonl`） |

**优先级**：显式 `configSource` > 只写了 `configDir`（视为 `file`）> 默认 `db`。

**本地开发零参数**（2026-12-11）：`db` 模式的快照库连接由 `msWorkspaceConfig.xml` 的
`Resource_URL` 推导（同实例、库名换成 `platform_config`），账号/口令沿用 `Resource_*`，
环境名取该文件的 `Config_Env`（内置配置为 `dev`）。所以 IDE 里直接启动即可，不必加任何 `-D`。

| 项 | 内容 |
|---|---|
| 从库读需要的属性 | 默认自动推导；要连**别的实例/环境**时用 `-Dcom.zyd.game.configEnv=dev|test|prod`、`-Dcom.zyd.game.configSnapshotJdbcUrl/User/Password` 覆盖；缓存目录 `-Dcom.zyd.game.configSnapshotCacheDir`（默认 `%USERPROFILE%\.game-platform\config-cache`，与启动目录无关） |
| 目录内容（`file` 模式） | `item_tb<表名>.json` + `manifest.jsonl`（sha256 + 字节数），必须一起部署；当前是 `item_tbcurrency.json`（188 行）+ `item_tbstuff.json`（15 行） |
| 产物从哪来 | `game-platform/export/luban/` 的 Excel → `LubanExportMain` 导出（见 `export/luban/README.md`） |
| 配了但不对 | 启动失败并指名**缺哪个属性 / 文件 / 期望与实际哈希 / 缺哪张表 / 业务规则第几条**（不跳过坏行；**不静默退回文件**） |
| 判据（库模式） | `<ConfigTablesInitial> 已从库装载内容表（snapshot=xxxxxxxxxxxx，currency 188 行、stuff 15 行，快照 <64位>，缓存 …）` |
| 判据（文件模式） | `<ConfigTablesInitial> 已装载内容表（snapshot=…，目录 …）` |
| 热更（库模式） | GM 页面「内容表」→ 上传 → **切换生效并通知**（GM 调对端的 `reload.config`，带 `tablesSnapshotId`） |
| 热更（文件模式） | 管理命令 `reload_tables <目录或 zip> [persist]`；`check` 只校验。详见 §4.2 |

**热更语义是「换一份快照」**：两条路径都先校验整份产物（哈希 + 字段 + 跨表规则），
通过后才原子替换内存里的表；任何一步失败都**保留旧配置**。

> **热更边界（2026-12-10 明确）**：内容表热更目前只覆盖**清单里列出的表**
> （当前 `currency` / `stuff` 两张，在 `manifest.jsonl` 里），其余策划配置还没纳入内容表产物
> —— 改它们仍要发版。而且它只对**按库加载的进程**生效（`configSource=db`，默认）；
> `configSource=file` 的进程收到 `reload.config` 带 `tablesSnapshotId` 会明确回
> `UNSUPPORTED_TABLES`，那条路径要在目标服执行 `reload_tables <目录> persist`。
> GM 上传应答与页面顶部横幅都会把这条边界写出来（`scopeNote`），
> 免得把「上传成功」读成「所有策划配置都热更了」。

> **升级提示**：默认改成 `db` 之后，已有部署如果只靠 `-Dcom.zyd.game.configDir` 读文件，
> 行为不变（`configDir` 隐含 `file`）。既没配 `configDir` 也没配快照库的进程会**启动失败并指名缺哪个键**
> —— 这是有意的：不能静默退回「不加载配置」。

装载后这两张表就是**物品定义的来源**：货币的「物品上限」→ 持有上限（0 或没配 = 不限）；
材料没有持有上限列（它的「堆叠上限」是背包格子怎么装），所以按不限处理。
物品**写**服务还要另配物品库（`-Dcom.zyd.game.itemStoreConfigPath`，或在 `msConfig.xml` 配
`ItemStoreConfigPath`；生产固定按区号前缀落 `user_z<originZoneId>`，`url` 可省）。
**`routingMode` 与 `dbGroup` 都已退出**（2026-12-12 / 2026-12-04）：配了会在启动期失败
（静默忽略会让部署方以为还在按旧模式分片）。
两者都在才装配，
缺哪个启动日志会写「物品写服务不可用：缺什么」。装配成功后互调操作 `user.item.grant` 才登记
（命令身份由调用方生成并携带，服务端只校验与判重）；没装配时该操作不存在，
对端拿到的是 `UNSUPPORTED` 而不是「被业务拒绝」。
装配后余额走**快照**（缓存权威：读与写都只碰缓存，定时把整行绝对值写回库），
命令记录与流水走**只追加日志**（入队后批量写、靠唯一键幂等）。按间隔批量刷库 ——
**进程崩溃会丢「间隔 + 节拍」内的余额变更**（默认 1.2 秒）；
**正常关服不会丢**：关服时在 8 秒预算内反复重试排空，仍不行就把内存里的待落库内容落盘到工作目录的
`item-flush-spill.jsonl`，下次启动自动补写（补写成功才删文件）。
日志队列满（库长时间不可用）时溢出到本地 outbox：`-Dcom.zyd.game.itemOutboxDir`
（默认工作目录下的 `item-outbox`），库恢复后自动回放、成功一段删一段 ——
它必须放在本地持久卷上（容器重建会丢、不要放 NFS 共享）。写模式、落库顺序
（快照 → 命令记录 → 流水）与「哪些表能延迟刷」见 `docs/reference/storage-modes.md`。

刷库节奏是通用抽象（`misc.writebehind`）：固定 200ms 节拍 + 每个模块自己的间隔
（运营参数 **`<模块>.flushIntervalMs`**，物品是 `item.flushIntervalMs`，默认 1000、允许 200~10000 毫秒），
**可热改**：改库后最多 30 秒、或在目标服敲 `reload_config` 立刻生效，不用重启。
新增模块只需实现 `FlushTarget`，节奏、失败告警、关服兜底都是共享的。
细节、日志口径与 `print_info` 的 `flush:` 行见 `mainserver/docs/own-engine-deployment.md`。

**崩溃窗口只读对账（离线 CLI，2026-11-30 新增）**：异常崩溃或巡检时比对 GM 库的 `gm_item_command` 与游戏服的 `user_item_command`/`user_item_ledger`，只读不改库，报告落盘为 `reconcile.tsv` + `summary.txt`（退出码 `0`=全部对齐、`1`=发现缺失/未决/异常、`2`=参数或连接错误）：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <misc+data-support+驱动 classpath> `
  com.zyd.game.misc.item.reconcile.ItemCrashWindowReconcileMain `
  --gm-db=gm-db.properties `
  --item-db=item-db.properties `
  --window-minutes=60 `
  --out=reconcile-out
```

（也支持 `--since-ms=<ms> --until-ms=<ms>` 显式指定闭区间时间戳；只允许对 `retrySafeWithSameId=true` 的命令按**原 `commandId`** 重试，对 `ANOMALY_LEDGER_WITHOUT_COMMAND` / `MISMATCH_*` 严禁盲目重试。）

**它查不出的一件事：崩溃后的重复发放（2026-12-11 裁决口径）**。判重依据 `user_item_command`
走「只追加 + 定时刷库」，刷库前进程崩溃会丢掉那一段判重依据。崩溃后同一个 `commandId` 重放
**不撞唯一键、也不留冲突记录** —— 所以对账 CLI 结构上**发现不了**这类重复：它比对的是
「有命令但没结果」那类缺失 / 未决 / 异常，而重复发放的表现恰恰是「处处对得上，只是余额多了」。
因此：

- **非正常停机之后**（OOM、`kill -9`、断电，而不是正常 `stop`）在对该服恢复发放之前，
  必须做一次人工比对：按 `commandId` / 时间窗把业务侧记录（工单、`gm_item_command` 的受理时刻与操作员）
  与 `user_item` 当前余额逐条对齐，差额就是疑似重复发放的累计量，把它写进事故记录；
- **客服补发前先比对余额与业务记录**：玩家报「没收到」时，先看 `user_item` 余额是否已到位
  （读值已含在途变更），再看 `user_item_command` 里有没有该 `commandId`。两者都在 ⇒ **不补发**，
  改查客户端 / 邮件领取路径；只有「记录有、余额没到」才补发；
- 补发**沿用原 `commandId`**（能重试的走 `/retry`），绝不新开 id —— 新 id 会把重复发放变成
  两笔各自合法的账，事后无法区分是有意补发还是崩溃重放。

正常 `stop` 关服会走关服兜底刷库，不产生这个窗口。**「重启」和「崩溃」必须分开对待**，
是本步骤的前提：把两者混为一谈，就等于默认「重启一定丢判重依据」，会对正常运维做无谓的比对。

产物怎么生成、为什么只校验业务需要的字段，见
`mainserver/docs/own-engine-deployment.md` §4.4 与 `docs/reference/config-strategy.md` §8.2。

**邮件保留清理（离线 CLI，2026-12-02 新增）**：`user_mail` 里过期很久的邮件由运维按保留期清理。
默认是 **dry-run**（只统计、不删任何行），确认后加 `--apply`；给 `--archive-dir` 时
会把待删行先写成 TSV 再删（崩在中间也不会「行没了、记录也没有」）。
只删「到期时刻 <= 现在 − 保留天数」的行，保留天数必须 >= 1。
**要逐分片库跑**（`user_mail` 在 `user_z<originZoneId>` 里，`--db` 一次只连一个库）：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <misc+data-support+驱动 classpath> `
  com.zyd.game.misc.mail.retention.MailRetentionMain `
  --db=mail-db.properties `
  --older-than-days=30 `
  --archive-dir=mail-archive `
  --apply
```

（`--limit` 控制每批条数，默认 1000；`--user-id` 只清某个用户；`--now-ms` 用于演练/复现。
退出码 `0`=成功（删 0 行也是成功）、`2`=参数/配置/执行错误。已有库要先补
`Idx_Expire (ExpireAtMs)` 索引，步骤见 `docs/reference/database-schema.md` §4.6f。
classpath 里没有 SLF4J 绑定时会打印一条 `No SLF4J providers were found` 的 NOP 警告，不影响结果。）

**物品命令记录保留清理（离线 CLI，2026-12-13 新增）**：`user_item_command` 是判重的唯一依据，
过保留期的行由运维清理。**保留天数必须覆盖允许的重试/离线恢复窗口**
（见 `reliable-delivery-design-2026-11-24.md` §3.3）：记录一删，旧命令就会被当成新命令重复执行。
默认 **dry-run**，确认后加 `--apply`；给 `--archive-dir` 时先写 TSV 再删。
只删「受理时刻 <= 现在 − 保留天数」的行，保留天数必须 >= 1。**逐分片库跑**：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <misc+data-support+驱动 classpath> `
  com.zyd.game.misc.item.retention.ItemCommandRetentionMain `
  --db=item-db.properties `
  --older-than-days=30 `
  --archive-dir=item-command-archive `
  --apply
```

（参数与退出码约定同邮件清理；已有库要先补 `Idx_Created (CreatedAtMs)` 索引，
否则每批 DELETE 都要扫全表。）

### 3.5a 运营参数（B 层：进库、可不发版改）

内容表（3.5）随发布包走文件；**运营参数走数据库**，因为它们要「不发版也能改」
（活动开关、概率、上限这类）。两者的**唯一真相都是 Excel**，区别只在投递方式。

**1）维护与导出快照**

工作簿：`game-platform/export/param/运营参数表.xlsx`（列：`表` / `键` / `值` / `说明`）。
「表」是逻辑表名（如 `activity`），「键」表内唯一；按**列名**定位，插列不会错位。

```powershell
java -cp "tools\config-export\target\classes;<依赖>" com.zyd.game.config.export.ParamSnapshotMain `
     --xlsx="export\param\运营参数表.xlsx" --out="export\param\params.jsonl"
```

产物 `params.jsonl` 按 `(表, 键)` 升序，**两次导出逐字节相同**（便于 diff）。
`--check` 只校验不写文件。

**2）生成增量 SQL（不直连库）**

```powershell
java -cp "<同上>" com.zyd.game.config.export.ParamPublishMain `
     --env=dev --version=<批次号> --current="export\param\params.jsonl" `
     --previous=<上一次的快照，可选> --overrides=<GM 覆盖快照，可选> `
     --out="out\param-publish.sql"
```

只写变化行。执行：`mysql --database=platform_config < out\param-publish.sql`。

> **2026-12-10 起运营参数的载体是 `app_config` 单表**（`Scope='BIZ'`，没有覆盖层），
> 分层与边界见 `docs/reference/config-strategy.md` §9.3、表结构见 `docs/reference/database-schema.md` §4.6j。
> 导出侧工具（`ParamPublishMain`）**目前仍按旧表生成 SQL**；切表之前新部署请改用
> GM 的通用配置接口（下一条）。旧流程保留在下面，作为现状记录。

**3）不重启改单个值**

由 GM 的通用配置接口直接改 `app_config` 里的一行（`PUT /api/gm/app-config/{scope}/{group}/{key}`，
白名单 `gm.app-config.writable-keys`；**空 = 一个都不许改**）。游戏服按 `Scope` 决定生效方式：
`BIZ` 30 秒周期刷新（版本行变了才拉全量）+ 发布后通知即时生效；`ENV` 启动期读，
标了 `restartRequired` 的键改了要重启。白名单之外的键 GM 改不了 —— 「哪些能热改」是策划的决定。

**没有覆盖层了**：GM 改的就是生效值，不再是「改一个优先读的覆盖」。要回退就再改一次值，
每次改动都在 `app_config_publish` 留一行（谁 / 为什么 / 哪一批）。
删掉 `config_override` 的理由：同一个键会有「新旧两条覆盖靠时间分辨」的问题，
出事时第一反应是查时间而不是查人；而且「这一行为什么是这个值」要靠列的组合去猜。
活动自己的运行参数（一活动多张宽表）不走这里，走 `/api/gm/table-reload` 整表替换。

**4）一键发布（GM 读文件 → 写 base → 通知服务器刷新，2026-12-09 加）**

上面第 2 步是「生成 SQL 再人工执行」；救火时更常用的是让 GM 直接把**已经导出好的**
`params.jsonl` 推上去。接口与键见 §4.3 的「运营参数一键发布」。

与第 2 步的关系：**同一条语义、两个入口** —— 都只写变化行；
区别是 GM 这条会在同一个事务里写 `app_config_publish`（谁、从哪个文件、哪一批），
然后逐台调 `reload.config`（`params=true`）让游戏服立刻重读参数。
默认 **dry-run**：先看差量与被覆盖遮蔽的键，确认后再发一次 `dryRun=false`。

### 3.5b actor 运行时配置（`actor/actor_runtime.xml`，随包发布）

文件在 classpath 的 `actor/actor_runtime.xml`（`actor-pool` 为 `actor-pool/actor_runtime.xml`），
**启动时加载一次、运行期只读**；结构错误或语义非法都**直接启动失败**（不静默兜底）。

- **模块自带默认值 + 消费方覆盖**（2026-12-10 变更）：`actor-virtual` / `actor-pool` 在各自
  `src/main/resources` 下自带一份合法默认值（不含 `<Type>`）；业务模块（如 `engine` / `crossserver`）
  在自己的 `src/main/resources` 放同名文件即可覆盖。
- **哪份生效看启动日志**：加载前会枚举 classpath 上全部副本 —— 1 份打 INFO
  （`<ActorRuntimeConfig> config source: <url>`），多于 1 份打 WARN 并列出全部 URL（第一份生效，其余被遮蔽）。

```xml
<ActorRuntimeConfig>
    <Common readyQueueCapacity="65536"/>
    <Lane name="CRITICAL"    window="64"       maxMessagesPerSchedule="24" mailboxCapacity="4096"/>
    <Lane name="NORMAL"      windowFactor="32" maxMessagesPerSchedule="24"/>
    <Lane name="BEST_EFFORT" window="32"       maxMessagesPerSchedule="12"/>
    <!-- 只给实测热点声明类型级 cap；不写 = 共享该 lane 的窗口（新增 actor 类型零配置） -->
    <!-- <Type name="sworn_team" cap="64"/> -->
</ActorRuntimeConfig>
```

| 节点 | 允许的属性（白名单；写别的属性启动失败） | 说明 |
|---|---|---|
| `<Common>` | `readyQueueCapacity` | 跨 lane 待调度队列的背压闸门（默认 65536） |
| `<Lane>` | `name` / `window` / `windowFactor` / `maxMessagesPerSchedule` / `mailboxCapacity` / `lifecycle` | 每个执行资源档位一条。**必须与代码里登记的 lane 一一对应**（少一条 = 该 lane 窗口 0、消息永久阻塞；多一条 = 白占一个调度器），且 `window` 与 `windowFactor` **恰好写一个** |
| `<Type>` | `name` / `cap` | 只给实测热点；同一 lane 上 `Σ(显式 cap) ≤ 该 lane 的窗口`，超了在登记期失败并列出每个类型的 cap。**代码构造器显式 cap 优先于这里的配置**，两者不同会打 WARN；代码和 XML 都没给 cap 的类型共享 lane，不参与求和 |

> 注：`actor-pool`（线程池版）的 `<Common>` 还接受 `sharedWorkerPoolSize` / `sharedWorkerQueueCapacity`（共享工作池）；
> 游戏服使用的 `actor-virtual` 只有 `readyQueueCapacity` 一个属性。

**lane 语义由代码决定，配置只给容量（2026-12-10 开放下游扩展）**：

- `<Type>` 只有 `name` / `cap` 两个属性，没有 `lane`；lane 只能在代码里（`ActorTypeEntry` 构造器）声明 ——
  写 `lane="..."` 会按未知属性启动失败。
- 除了内置的 `CRITICAL` / `NORMAL` / `BEST_EFFORT`，应用可以追加自己的 lane（三件套缺一不可）：
  1. 在入口类静态初始化块里调用 `ActorLane.define("MAIL", LanePolicy.normal())`（必须早于任何 `Actor*` 类触发配置加载，
     否则登记表已冻结会直接抛异常；名字必须 `[A-Z][A-Z0-9_]*` 且 ≤ 16 字符，受审计表 `Profile VARCHAR(16)` 约束）；
  2. 在 `actor_runtime.xml` 里补一段 `<Lane name="MAIL" window="..."/>`；
  3. 声明 `ActorTypeEntry` 时传入该 `ActorLane` 常量。
  lane 的可丢性语义写在 `LanePolicy` 里（`critical()` / `normal()` / `bestEffort()` / `of(...)`），配置不能改。

**随包默认取值**（`actor-virtual` 与 `engine` 的 `src/main/resources/actor/actor_runtime.xml`）：

| lane | 窗口来源 | 12 核时的窗口 | 用在哪 |
|---|---|---|---|
| `CRITICAL` | `window=64`（固定值） | 64 | 关键路径（登录/会话），不随部署机变化 |
| `NORMAL` | `windowFactor=32` | 384 | 常规业务，大机器自动放大 |
| `BEST_EFFORT` | `window=32`（固定值） | 32 | 可丢/可重建：小窗口 + 快丢 |

- 窗口公式：写 `window` 逐字生效；写 `windowFactor` 则 **窗口 = 核数 × 倍数**（倍数 < 1 启动失败），没有额外的隐藏下界。
- `<Type name>` 必须对应已登记的 actorType：引擎在命令链与扩展入口全部登记完成后严格校验，未匹配项会使启动失败并走回滚，而不是只打 WARN。
- 启动日志有一行 `<ActorRuntimeFactory> window resolved, autoSized=…, windowFactor=…, resolved=N`
  ——「配置里写的」与「实际生效的」同源，怀疑窗口没生效先搜这一行。
- 时间片 / 邮箱容量 / 生命周期等参数的语义见 `actor-virtual` 的 `actor-key-rules.md`；
  设计依据与窗口实测见 `archive/plans/done/actor-lane-and-scope-refactor-2026-12-09.md`。
### 3.6 actor 额度扩容落库（`com.zyd.game.permitExpansionLogConfigPath`，可选）

actor 支持**观测驱动的 lane 窗口自动扩容**（类型覆写 `ActorTypeEntry#modulePermitExpansionPolicy()` 才生效；
判据是本周期被 cap 挡回去的次数 `denied > 0`，步长 +50%，上限取「策略里写的 `maxPermits`」与
「当前窗口 × 4」的较小者）。**每次扩容是一行事实记录**，GM 只读展示。

落库不是自动的：要让 GM 看到，游戏服必须配这个系统属性。**不设 = 不落库**（本地开发常见）。

| 项 | 内容 |
|---|---|
| 系统属性 | `-Dcom.zyd.game.permitExpansionLogConfigPath=<文件>`；**不设 = 不落库**（GM 里查不到扩容记录，调度与扩容本身照常工作） |
| 文件内容 | `url` **必填**（指向 `platform_gm`，见 `db/schema/13-platform_gm.schema.sql`）；`user` / `password` / `driver` 可选；`nodeId` 可选（写进 `NodeId` 列，用来区分是哪台扩的容）。配了但文件不存在、缺 `url`、键名写错（例如 `urlz`）= **启动失败**（写库静默不生效比不写更难查） |
| 写什么 | `platform_gm.actor_permit_expansion_log`：`OccurredAtMs` / `NodeId` / `Module` / `Profile` / `FromPermit` / `ToPermit` / `DeniedInWindow` / `MaxPermits`，**只增不改**。**列名沿用旧表结构**：2026-12-10 起 `Module` 与 `Profile` 两列都写 **lane 名**，`FromPermit` / `ToPermit` 是**窗口前后值**，`MaxPermits` 是窗口上限（改列名要迁移既有数据，本期不动表） |
| 判据 | 启动日志 `<ActorPermitExpansionLog> 扩容事件落库已启用，table=actor_permit_expansion_log, nodeId=…`；扩容时日志还有一行 `<ActorTypePermit> EXPANDED lane=…, window=384->576, windowMax=…, deniedInWindow=…` |
| GM 只读 | GM 界面「额度扩容」页，或 `GET /api/gm/actor-permits/expansions?module=&fromMs=&toMs=&limit=&offset=`（默认最近 24 小时、每页 50 行；时间跨度上限 31 天，越界回 400）。**GM 不能改额度**：扩容判据只有游戏进程里有，让 GM 写会让「人工值」与「自动值」互相覆盖 |
| 丢了怎么办 | 写不进去（队列满 / 库不可用）时**丢弃并计数**，绝不阻塞上报线程；丢弃会以限流 WARN 打在 `actor-permit-expansion-log` 线程上。所以「GM 里少了一条扩容」可能是真没扩，也可能是落库被丢——看这条 WARN 能区分 |

### 3.7 玩家邮箱（`com.zyd.game.mailStoreConfigPath`，可选）

奖励邮件的**读侧**在游戏服。2026-12-13 起两条发送通道并存：

- **指定少量玩家**：GM 直接调用 mainserver `user.mail.send`，不写 outbox；请求必须带稳定
  `requestKey` 和绝对 `expireAtMs`。超时/断连返回逐人 `UNKNOWN`，可能已经投递，重试必须沿用原键、
  原内容和原过期时间，不能换键。
- **多节点**：GM 只配一个 `gm.item.peer.host:port` 入口。入口进程自己承载该玩家（本机
  `UserDbRouteTable` 能查到库别名）时本地投递；否则由 `PeerMailSendForwarder` 按
  `ZoneUserCallRouter`（`userId → 区号 → 单元 → nodeId → peerHostPort`）把原请求转发到归属节点。
  路由解析失败回 `REJECTED`（如 `NO_ROUTE`）；转发传输失败或归属节点执行失败回 `FAILED`，
  GM 记为 `UNKNOWN` 并按原 `requestKey` 重试（`sourceCommandId` 持久判重）。未配本进程节点 id
  时不做转发，退化为仅本地投递。
- **全服/原始区/合服单元**：只在 `platform_gm.mail_broadcast` 保存一份模板和冻结区集合，
  不按玩家复制；玩家已读/领取才懒写 `mail_broadcast_state`。
- **历史 outbox**：`user_mail_outbox` + `MailOutboxDeliverMain` 只承接升级前的 PENDING 行。

玩家点「领取」时才真正把物品加进库存。
**默认不配 = 玩家侧邮箱不可用**，三条命令都回 `status=mailDisabled`（不是「命令不存在」，那看起来像配置错误）。

| 项 | 内容 |
|---|---|
| 系统属性 | `-Dcom.zyd.game.mailStoreConfigPath=<文件>`，或 `msConfig.xml` 的 `MailStoreConfigPath`；**不设 = 不启用邮箱** |
| 文件内容 | 生产固定按区号前缀落 `user_z<originZoneId>`，`url` 可省（路由与实例地址来自资源库）；单库（测试）模式 `url` 必填。`user` / `password` / `driver` 可选（与物品库同一份解析口径）；配了但文件不存在、缺 `url`（单库）、写了已退出的 `routingMode` = **启动失败** |
| 还要什么 | 物品写服务必须可用（物品库 `-Dcom.zyd.game.itemStoreConfigPath` + JSONL 配置）——领取要发物品，缺它邮箱装配不上，启动日志写原因 |
| 判据 | 启动日志 `<MailboxExtension> 邮箱已启用（玩家侧 cmd 90_2_0 / 90_2_1 / 90_2_2 …）` |

**历史 outbox 投递（仅升级前积压）**：由离线 CLI 按 `userId → 原始区号 → user_z*`
落到分片，默认 **dry-run**（不写任何一行）：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <ops-toolkit classpath> `
  com.zyd.game.gameserver.ops.mail.MailOutboxDeliverMain `
  --gm-db=gm-db.properties `
  --resource-db=resource-db.properties `
  --apply
```

| 参数 | 说明 |
|---|---|
| `--gm-db` | `platform_gm` 连接配置（outbox） |
| `--resource-db` | 资源库连接配置（`zoneconfig` / `logicdbsource` / `physicaldbsource`） |
| `--limit` | 每轮上限，默认 200 |
| `--mailbox-limit` | 每人邮件总数上限，默认 500。**超了按发送时间最早删「附件已领取 / 无附件」的邮件**；未领取的附件邮件不删（全是这类时超过上限也照旧保存） |
| `--shard-driver` | 分片驱动类名；缺省取 `--resource-db` 的 `driver`（含 `mariadb` 用 `jdbc:mariadb:`，否则 `jdbc:mysql:` + `permitMysqlScheme=true`） |
| `--apply` | 真正执行；缺省 dry-run |
| `--now-ms` | 覆盖当前时刻（演练 / 复现） |

退出码 `0`=成功（含 dry-run）/ `2`=参数或配置错误 / `1`=执行失败，或 `--apply` 时本轮产生了永久失败
（投递前已过期 / 收件人 id 解不出区号）。**永久失败不会自己好**：需要人工处理
（确认收件人 id / 延长过期时间后重发）。邮箱超上限**不是**失败：投递成功后按上限懒删除，
删不动（全是未领取的附件邮件）也照旧保存。连接或 SQL 报错只算「待重试」，行保持
`PENDING`，下一轮自动再试。

**为什么是离线 CLI**：投递要同时连 GM 库与全部玩家分片。放进游戏服等于游戏服持有 GM 证据库连接；
放进 GM 进程等于 GM 持有全部分片凭据。做成「运维显式跑一次」的进程，凭据只在这次执行期间存在。

**客户端契约**（定义在 `game-platform/proto/com/zyd/game/gameserver/user/mail/mail.proto`，`.ds` 与映射表同目录）：

| cmd | 上行 | 下行 | 说明 |
|---|---|---|---|
| `90_2_0` | `MailListRequest{limit}` | `MailListResponse{mails,unclaimed,status}` | 返回未撤回、未过期的邮件（已领取的仍返回）；`limit<=0` 用服务端默认 50 |
| `90_2_1` | `MailReadRequest{mailIds}` | `MailReadResponse{updated,unclaimed,status}` | 只记**首次**已读时间，重复标记幂等 |
| `90_2_2` | `MailClaimRequest{mailId}` | `MailClaimResponse{outcome,granted,status}` | `outcome` ∈ `CLAIMED` / `NOT_CLAIMABLE` / `NOT_FOUND` / `GRANT_REJECTED` |

`MailEntry.mailId` 对普通邮件为正数，对广播为负数 `-broadcastId`；客户端必须按有符号 64 位整数
原样回传，不能拒绝负数或按无符号数解析。广播的 `IncludeFuture=false` 时只对创建时已注册角色可见；
`TERMINATED` 只停止新领取，不追回已领物品。广播模板库故障会在列表 `status` 中带
`mailBroadcastUnavailable`，此时普通邮件仍返回，不能把该状态误解为“没有全服邮件”。

三条都要在**登录后**（会话已验证）才有效。领取（普通与广播）在用户串行上下文中执行，
与 GM 物品写共用同一道闸门；列表/已读在会话 lane 上执行。

**领取的两种崩溃窗口**：服务端是「先发物品、后标记已领取」。反过来（先标记）在标记成功、
发放前崩溃会变成「邮件显示已领、物品从没到账」且**不可自愈**；现在这个顺序下重试会被
`user_item_command` 的 `mail:<userId>:<mailId>` 判重挡掉，物品不会重复、结果自愈。
代价：极端情况下玩家会看到一次「CLAIMED 但 granted 为空」（物品早已到账），这是正确行为。

GM 侧的发信/撤回/查询接口见 `gm/README.md`（`/api/gm/mails`，默认关闭）。
表结构、三条时间戳（已读 / 已领取 / 已撤回）为什么独立、以及清理口径见
`docs/reference/database-schema.md` §4.6f。

---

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

- **键表、退出码、`--seconds` 冒烟用法、关闭顺序**：`server-rpc/README.md` §7.1（唯一出处）。
- **人工发布**（活动临时开 / 内容修正）：同一个可执行文件加 `--manual-publish --operator=<账号或工单号>`
  （可选 `--from-ms` / `--to-ms` / `--expected-revision` / `--force`），写完即退出；
  退出码 `0` = 写入或幂等命中，`3` = 冲突（重读修订号或加 `--force`），`1` = 被拒/失败。
  细节与已知限制见 `server-rpc/README.md` §7.2。
- 判据：stdout 出现 `[WarZonePublish] READY purpose=… grpcPort=…`；Ctrl+C（或 `--seconds` 到点）后出现
  `[WarZonePublish] STOPPED purpose=… tickCount=… failedTickCount=0`。
- 三个启动期硬检查：**没有 slf4j 绑定 / 驱动不在 classpath / 两个库连不上** 一律拒绝启动（退出码 1）——
  不会出现「进程在跑，但日志、告警、失败一条都看不到」。

**游戏服侧怎么接**（消费这些快照）：加
`-Dcom.zyd.game.warzone.gameConfigPath=<warzone-game.properties>`（不设 = 不启用战区模块），
键表与判据见 `mainserver/docs/own-engine-deployment.md` §4.1。
判据：启动日志出现 `event=warzone.game.module.started ... ready=true`；`ready=false` 时进程仍然可用，
但业务起活动前必须先问 `readiness(now)`。

**运维怎么看战区状态**：管理通道命令 `warzone_status`（只读）。未启用时明确回 `warzone.enabled:false`；
远端查询失败回 `EXCEPTION` 并带原因 —— 网络故障不会被显示成「还没发布」。

**跨服进程**：`com.zyd.game.rpc.crossserver.CrossServerProcess`（形态类似 mainserver，但不对接游戏用户）：
固定一个战区版本，处理来自 mainserver 的跨服请求，按路由交给处理器后带回结果。
协议分两层 —— **通用互调**（`peer.proto`：操作名 + 上下文 + 字节负载，不含业务字段；方向无关）
与**可插拔路由**（`CrossServerRouter`：当前是按战区，将来可按渠道 / 战场 / 自定义键）。
配置键、退出码与结论表见 `server-rpc/README.md` §10（通用互调层见 §10.1）。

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
契约层与调用方写法见 `server-rpc/README.md` §10.2。

---

### 4.2 GM / 管理命令（admin 通道）

**先开通道**：`handler.yaml` 的 `admin` 块（键表见 §3.4）。没配齐就是**禁用**（fail-closed），
启动日志会出现一条 `<AdminMessageHandler> admin.superUserMd5 / admin.superPasswordMd5 未配齐…已禁用` ——
这条 WARN 不影响普通 admin，只影响 superAdmin 通道。

**帧格式**（唯一权威出处是 `mainserver` 的 `AdminClient` 类注释，那里逐字段写清了长度前缀）：
请求 `[4 字节总长][1 字节类型=1][1 字节 len][user][1 字节 len][password][2 字节 len][cmd][4 字节参数个数][每条 4 字节 len + 内容]`；
应答 `[4 字节总长][1 字节类型][4 字节结果码][4 字节 len][描述]`。**总长不含那 4 字节长度本身、含类型字节**。

**结果码**（`AdminResultCode`，两套引擎取值相同，是线上契约）：
`1` 成功 / `11` IP 不允许 / `12` 用户不存在 / `13` 密码不对 / `14` 未知命令 /
`15` 不支持 / `16` 参数有误 / `17` 执行失败 / `18` 执行错误 / `19` 异常。

**命令分两类，走的是同一个通道**：

| 谁处理 | 命令 | 说明 |
|---|---|---|
| **引擎**（`AdminMessageHandler` 的 `switch`，**不投事件总线**） | `shutdown`、`stop`、`reload_ip_block_file`、`reload_ip_white_file`、`reload_proto` | 这几条**不在**业务命令表里，但客户端发过来就能用 |
| **业务**（`AdminCommandDispatcher`，16 条） | `print_admin`、`kick_out_user`、`print_user`、`print_offlineUser`、`remove_offline_user`、`cheat_user`、`copyright`、`shell`、`adjust_request_worker_size`、`print_info`、`reload_config`、`reload_tables`、`config_version`、`init_robot`、`warzone_status`、`placement_info` | 由扩展 `EngineAdminExtension` 建表并分派；`print_admin` 会打印当前全部命令 |

> 判据：**「命令表里没有」不等于「不能用」**。`reload_proto` 就是例子 —— 引擎在投事件总线之前
> 已经把它处理掉了。要确认一条命令能不能用，从客户端发一条看应答，别读服务端的注册表。

**热更相关的三条**：

| 我要… | 命令 | 怎么确认生效 |
|---|---|---|
| **换一份内容表产物**（货币/材料等），不重启 | `reload_tables <目录或 zip>` | 应答 `已生效（未落盘…）：snapshot=xxxxxxxxxxxx，currency 188 行、stuff 15 行`；回车里的快照前缀应与 `manifest.jsonl` 的哈希前 12 位一致 |
| 换完还要**让重启也用新的** | `reload_tables <目录或 zip> persist` | 应答 `已落盘并生效（目录 …）`；到该目录看 `manifest.jsonl` 已被替换 |
| 只想先确认这份产物能不能装 | `reload_tables check <目录或 zip>` | 应答 `校验通过（未生效）：snapshot=…`；失败时回 `17` 并写出原因，**旧配置不动** |
| 改完 `CommonConfig` / `PackageStateConfig` 不想等 30 秒 | `reload_config` | 应答正文 `commonKeys=N packageStateRows=M status=common[...] packageState[...]`；随后 `print_info` 里 `configReload:common[rounds=]` 的轮数**必须比之前大** |
| 改完配置还要**让在线玩家退出**、重连时拿新内容 | `reload_config kick` | 应答在刷新摘要后面多一段 `kicked=N`；玩家客户端收到「游戏配置已更新，请重新登录获取最新内容。」后断线，服务端日志 `closeReason=config_updated` |
| 换协议文件（`.ds` / 映射表）不重启 | `reload_proto` | 应答 `handlers=N failures=0`；有失败时回 `17` 并把 `type=…: 根因` 带在正文里 |
| 看热更到底跑了多少轮、失败几次 | `print_info` | 正文有 `configReload:common[rounds=R failures=F lastFinishedAtMS=…] packageState[...]` 与 `activityConfig:[gameplayConfig[...] params[...]]`；失败计数变化时会额外打一条 WARN，并推一条指标 `counters.ConfigReload\|common\|failures`（另一张表是 `\|packageState\|`）—— 前者给日志，后者给采集 |
| 看调度器的计数（提交 / 完成 / 耗时 / 异步延迟） | `print_info` | 正文有 `counters.seriesCount:N` + 每序列一行 `counters.SchedulerStatus\|<调度器>\|<作业类型>\|<指标>:值`；`counters.dropped` 只在有丢弃时出现（序列超上限或键非法） |
| 看玩法配置各族的当前版本 | `config_version [族名]` | 配了库回 `gameplayConfig=families=N` + 每族一行 `family=… version=… rows=… operator=…`；没配库回 `gameplayConfig=disabled` 并给出该设的 `-D` |
| 一个服改完配置，**让其余服也刷** | `reload_config broadcast`（可与 `kick` 组合） | 应答在刷新摘要后面接 `broadcast=requestId=… peers=N ok=N failed=N` + 逐台一行 `ok/FAIL <host:port> <结论>`；对端内容没变时那一行是 `ok … unchanged common=…`（不重读、不踢人）；**没配置广播时回 `17` + `broadcast=disabled`**（不会假装成功） |

**归属观测与归属闸（P0 只读 + P1a 闸门 + P1b 租约源）：`placement_info`**

回答「每个合服单元归哪个节点、第几代、什么状态、租约还剩多久、路由用了归属快照还是静态口径」。
归属**按服（合服单元）决定，不按用户**：`userId` 只用于反查它属于哪个单元；`ZoneUnit.NodeId`
是归属意图，`game_unit_lease` 只记运行期状态/代次/租约。当前**没有控制面写状态**：没有租约行时
状态会一直是 `ACTIVE`；它的作用是先把归属视图、路由计数与登录/写闸的拒绝点变成可见事实。

| 字段 | 读法 |
|---|---|
| `placement.source` / `placement.version` / `placement.ageMs` | 来源（资源库可用是 `resource-lease`，不可用回 `static`）、控制面版本（当前是 0）、快照年龄；年龄持续增大 = 刷新停了，看 `refreshFailure` |
| `placement.states` | 五个状态的数量（含 0）；当前正常是 `ACTIVE=N`，其余为 0 |
| `placement.routedToPlacement` / `routedToStaticFallback` | 路由用了归属快照 / 回落到 `ZoneUnit.NodeId` 的次数；当前允许回落，接控制面后要逐步收敛到 0 |
| `placement.deniedNotOwner` | 归属快照说「该单元已失权/无主」而拒绝路由或登录的次数；大于 0 先查归属/配置，不要调容量 |
| `placement.deniedMigrating` | 登录闸因 `DRAINING`/`FLUSHED` 拒绝新登录的次数；**P1a 起不再恒为 0**（写闸的同类拒绝在互调应答里带 `resultCode=MIGRATING`，不在这里计数） |
| `unit.<id>:owner=… epoch=… state=… leaseRemainingMs=… onlineUsers=… local=…` | 逐单元归属；`onlineUsers=n/a` = 该单元不在本机，在线数只能由持有它的节点回答 |

**租约表（P1b，可选）**：执行 `db/schema/06-resource.schema.sql`（目标库 `resource`）建
`game_unit_lease`。**没有这张表、或表里没有行，都按 `ZoneUnit.NodeId` 静态归属**
（`ACTIVE` / `epoch=1` / 无租约），行为与接入前完全一致；表不存在只打一条 INFO，不是错误。
游戏服只对 `DRAINING → FLUSHED` 做一次带 `OwnerEpoch` 条件的更新；改 owner/epoch 仍属控制面。

**排空协调器（P1c）**：归属快照每 2 秒刷新一次；本机持有的单元变成 `DRAINING` 后，
协调器每秒跑一轮：

1. 踢掉该单元在线用户（走正常下线保存链），并拒绝新登录/新写；
2. 等在线人数归零（默认 10 秒）；**超时不报 FLUSHED**（旧主还有活会话，切走会双写）；
3. 刷库（物品/命令记录/流水/outbox + 在线记录）；**刷库失败也不报 FLUSHED**；
4. 成功才把 `game_unit_lease` 的 `DRAINING` 条件更新成 `FLUSHED`（带 `OwnerEpoch` 与
   `State='DRAINING'` 两个谓词；影响 0 行说明有人先切了，记 ERROR 不重试）。

变成 `FENCED` 时：只踢人、**不刷库**（新主从最后一份持久状态加载，旧主再刷就是旧数据覆盖新主）。
归属集合变化时（新主拿到单元 / 旧主失去单元）会立即触发一次区服重载，不等 60 秒热更。
观测计数见 `placement_info` 的 `drainStarted` / `drainFlushed` / `drainFailed` /
`drainTimedOut` / `drainFenced` / `evictedUsers`。

**手工切主（P1c）**：确认旧主/新主都在线、`game_unit_lease` 有该单元的 `ACTIVE` 行后，在运维机执行
（classpath 取法同 §4.4）：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <ops-toolkit classpath> `
  com.zyd.game.gameserver.ops.PlacementSwitchover `
  --credentials=C:\secure\resource-db.properties --unit=70 --target=2
```

正常会依次打印 `SWITCHOVER_DRAINING` → `SWITCHOVER_FLUSHED` → `SWITCHOVER_DONE`。
`--timeout-ms`（默认 60 秒）内没等到 `FLUSHED` 时**失败退出、不自动强切**；确认可以丢未刷数据后
加 `--force`（跳过等待，直接推进 epoch 与 owner）。`--dry-run` 只打印计划；`--epoch` 不写则读当前行。
每一步都带 `expectedEpoch` 条件更新：两个运维同时切同一单元时，后一个会失败而不是覆盖前一个。

**归属闸（P1a）**：没有控制面写状态时所有单元仍是 `ACTIVE`，闸门不生效；一旦状态变为：

- `DRAINING` / `FLUSHED`：新登录回 `ZONE_IS_CLOSING`；`user.item.grant` 回
  `REJECTED resultCode=MIGRATING`（可等切主完成后按原 `commandId` 重试）；
- `FENCED` 或归属在别的节点：登录回 `CAN_NOT_LOGIN`；发放回 `REJECTED resultCode=NOT_OWNER`
  （**不要**重试原命令，先改路由/等切主）。

没有该单元的归属记录时放行，与接入前一致。

启动日志对应一行：`<PlacementExtension> 归属快照已启动：source=resource-lease localNodeId=… refreshMs=2000`
（资源库不可用时是 `source=static`）。P1a 起被登录/写闸消费，但仍不写状态。
如果这行是 ERROR，路由与闸门会回落到静态口径，行为与接入前一致。

**跨进程广播怎么启用**（默认关闭，单服部署不用配）：两份 properties 都放仓库外。

1. 本进程要能被调进来 —— `-Dcom.zyd.game.peer.serviceConfigPath=<文件>`，内容只有 `listenPort=<端口>`
   （`0` = 系统分配，仅本地调试；端口必须只对内网开放，互调层本身没有鉴权）；
2. 广播参与与收件人清单 —— `-Dcom.zyd.game.peer.reloadBroadcastConfigPath=<文件>`，键三个：
   `peers`（**可选**，逗号分隔的 `host:port`，重复项自动去重）、`deadlineMs`（缺省 2000）、
   `token`（可选，**生产多服建议配**：配了之后对端只接受带同口令的调用）。

- **配了这个文件 = 参与广播网络**（会接受别人的通知）；`peers` 只决定**要不要扇出**。
  星形扇出里绝大多数节点是**叶子**：只配 `token`、不配 `peers`，它们只被通知、不通知别人。
  叶子节点的启动日志写 `peers=0（叶子节点：只接受通知，不扇出）`；
  在叶子上敲 `reload_config broadcast` 会回 `17` + `broadcast=disabled（配置里没有 peers…）`。
- **扇出是星形**：只有发起方通知对端，接收方刷新完就结束、**不再转发** —— 所以结构上不可能成环。
  代价是发起方要知道全部对端；那份清单本来就是部署方手里的东西。
- **逐台给结论，不是「一台失败整体失败」**：三台里挂一台，另外两台已经刷新了。
  折成一个布尔值，运维只能整批重试 —— 而那会把已刷新的服再刷一遍。
- **按内容指纹比对：内容一样就不重读、也不踢人**。发起方把自己的配置指纹（`common=… packageState=…
  gameplay=…`，由三份已加载快照算出）随广播带过去；接收方比对：
  - **相同** → 回 `unchanged common=…`，不刷新、不踢人（运维连点两次不会把全服踢两遍）；
  - **不同或没带** → 正常刷新（`kick=true` 再踢人）。
  两张既有配置表没有版本列，所以「版本」只能用**内容**定义：两边加载到的内容一样就是同一个版本。
- **`requestId` 去重**：同一次广播的重试与连点不会把配置刷两遍、人踢两遍（去重表容量 64，溢出丢最旧的）。
  对端回 `duplicate requestId=…` 就是「这条已经处理过」。
- **顺序**：本地刷新 → 扇出 → 本地踢人；刷新失败就**不扇出**（本地都没刷上却让对端刷了，
  集群会长期不一致，而两边日志都写着成功）。
- **`token` 是唯一的收窄手段**：不配 = 任何能连到该端口的人都能让这台服刷新并踢人。
- **`deadlineMs` 要覆盖「握手」，不是一次 RTT**：每次广播**新建连接**，单次调用要付
  TCP 握手 + HTTP/2 settings + 一次请求响应 ≈ **3–5 个 RTT**。实测（Windows↔WSL2 + `tc netem`）：
  400ms 延迟时 `deadlineMs=2000` **失败**、8000 成功；2500ms 延迟时 5000 仍失败。
  默认 2000 只适合 RTT ≲ 100ms 的内网；跨机部署按 `≥ 8 × RTT` 估。**不要**因此调大默认值 ——
  内网里 2 秒足够，调大只会让「真挂了的对端」拖慢整批。
- **「FAIL」不等于「没执行」，但也可能真的没执行**：两种超时在发起方看起来**完全一样**
  （都是 `DEADLINE_EXCEEDED`），只有对端日志能区分：
  - 对端日志**有**这条 `requestId` → 已执行，应答丢了（实测：400ms 延迟 + 2 秒 deadline，
    A 报超时而 B 的日志是 `内容未变，跳过刷新`）。重发同一 id 会被去重；
  - 对端日志**没有**这条 `requestId` → 请求**根本没离开发起方**（实测：对端进程被 `kill -STOP`
    冻结时，gRPC 连 HTTP/2 的 SETTINGS 都收不到，请求压根没发出去）。重发是安全的。
- **两种失败形态不要混淆**：端口没人监听可能表现为 `DEADLINE_EXCEEDED`（连接一直挂着 ——
  Windows→WSL 的 NAT 对未监听端口不回 RST）也可能表现为 `UNAVAILABLE`（连接被拒）。
  要判断「是对端挂了还是链路慢」，看**同一批里其它对端是否成功**，再看**对端日志**。
- **对端重启后自动收敛**：接收方不落盘任何广播状态，它要做的只有「按库重读一遍」。
  实测 `kill -9` 对端 → 重启 → 下一次广播就是 `ok=1 unchanged`，不需要人工补数据。

**跨进程踢人（`kick_out_user`，RPC04 第一条链路）**：默认关闭，单服部署不用配。

- `kick_out_user *|all` = **这台服上的所有人**，只走本地、不扇出（与改造前一致）。
  要「让所有服的人都掉线」用 `reload_config kick`（广播链路）—— 两条命令各管一件事。
- `kick_out_user <userId0[,userId1...]> [提示文案]` = **按用户投递**：本地优先；本地没有就按玩家 id 自动推导
  目标进程（`userId` 的十进制前缀 = 原始区号 → 合服单元 → `ZoneUnit.NodeId` → `nodeconfig.PeerHostPort`），
  只问那一台；第一个回「踢到了」的就是目标。**不再需要手工维护「区 → 机器」的表**。
- 配置键三个（`-Dcom.zyd.game.peer.userCallConfigPath=<文件>`，可整份不配）：
  `peers`（可选，逗号分隔的 `host:port`，**只在解析不出位置时**按顺序问，作为兜底）、
  `deadlineMs`（缺省 2000，**每台**的超时）、`token`（可选；配了之后入站校验、出站携带）。
  只配 `token` = 只校验入站、不设兜底候选。**`zonePeers` 已删除**（旧的手工表；写了会报「不认识的键」）。
- **什么时候能跨进程**：本进程配了 nodeId（`-Dcom.zyd.game.nodeId`，归属判定本来就要它）**且**资源库
  `nodeconfig` 有节点行。两者任一缺失 = 只问本地（启动日志会说明是哪一条缺失），不会静默发网络请求。
  **目标节点就是本机时返回空列表**（本地优先已经试过，不再自己调自己）。
- 应答**逐用户**一行：`userId=… requestId=… kicked=… reason=… detail=…`，
  汇总行 `total=… kicked=… offline=… noRoute=… failed=…`；有 `noRoute` 或 `failed` 时结果码是 `17`。
  - `USER_OFFLINE` = 本地与所有候选都**明确**说「不在我这」（目标就是本机、或所有候选都回了不在线）；
  - `NO_ROUTE` = **路由解析失败**：`detail` 里带 `userId` / `originZoneId` / `unitId` / `nodeId`。
    两种成因：`ZoneUnit.NodeId` 没回填（0/未登记），或 `nodeconfig` 里没有该节点的 `PeerHostPort`。
    这是**补库**问题，重发不会变好；
  - `FAILED` = 至少一台**没给出结论**（连不上 / 超时 / 口令不对 / 对方仍在执行）。
    它**不是**「不在线」；重发是安全的（接收方按 `requestId` 去重，已定案的会重放原结论）。
- **`DUPLICATE` 只表示「对方还在执行、尚未定案」**：去重表现在记录的是**结论**，
  已完成的重试重放 `OK` / `USER_OFFLINE`。把它当成功会让「第一次其实没踢成」的重试报成功。
- **重发与核对**：接收方按 `requestId` 去重，重试必须复用同一个 id。GM 每次执行生成新 id
  （一批里**按用户派生**，否则第二个用户会被对端判成重复而不执行）。要核对「到底执行没有」，
  拿应答里的 `requestId` 去搜对端日志：有它 = 请求到了；没有 = 请求没发出去（或没到）。
- **口令**：不配 = 任何能连到互调端口的人都能踢人（与跨服互调同级别，内网信任）。
  生产多服**建议配**，两端一致；不匹配回 `REJECTED/BAD_TOKEN`（不是成功，也不是「对端坏了」）。

**客户端握手（热更第 3 步，cmd `90_1_0`）**：前两步（刷新缓存 / 让在线玩家退出）之后，客户端重连时
上报本地各族版本，服务端只下发不一致的族。协议定义在
`game-platform/proto/com/zyd/game/gameserver/module/activity/config_handshake.proto`，
**不进外部工程**（`90_*` 前缀在外部映射里为 0 条，属于本工程自留段）。

- **上行**：`ConfigHandshakeRequest{ entries[{family, version}] }` —— 一次报全部族；
  `version=0` 表示「我没有任何一版」。
- **下行**：`ConfigHandshakeResponse{ consistent[{family, version}], payloads[{family, version, entries[{key,value}]}], status }`。
- **四条比对规则**（少一条就会出现「客户端永远拿不到新内容」或「每次白拉一整族」）：
  1. 版本相同 → 进 `consistent`，**不下发内容、也不读库**（一致是常态，白读一次库就是每连接一次往返）；
  2. 版本不同 → 整族下发服务端当前版本（**整族，不做差量**：族还很小，差量会把「版本↔内容」变成补丁链）；
  3. 客户端报了、服务端没有这一族 → 下发 `version=0` 的空内容，让客户端**清掉本地缓存**
     （否则服务端删掉一族之后，客户端永远带着一份已经不存在的配置）；
  4. 客户端没报、服务端有 → **也下发**（新增一族时老客户端才收得到）。
- **版本号与内容必须同源**：下发用的是 `GameplayConfigCache.snapshot(family)` 的一次读取结果。
  先取版本再读内容是两次读取，中间正好发布就会把**新内容标成旧版本号** —— 客户端按版本号缓存，
  标错的表现是「它以为自己是最新的，永远不再拉」，而服务端日志一切正常。
- **`status` 是给人看的**：`families=N consistent=M payloads=K`；没配玩法配置库是 `disabled`，
  配置链还没起来是 `notInitialized`（两者都不下发，但含义不同，客户端不该把前者当后者）。
- **服务端挂载**：引擎的 `-Dcom.zyd.game.engine.protoDescSetPath` / `-Dcom.zyd.game.engine.protoMappingPath`
  都指向 `game-platform/proto` 根（两个池都递归扫 `.ds` / `.xml`，一次读到全部协议面；
  两个路径必须一次性交给同一次加载）。
- **mock 客户端**（验协议用，不依赖外部工程）：

```
java -cp <ops-toolkit 运行期 classpath> com.zyd.game.gameserver.ops.ConfigHandshakeClient \
     --host=127.0.0.1 --port=60431 \
     --ds=G:/c5001D_JDK21/game-platform/proto/com/zyd/game/gameserver/module/activity/ds/config_handshake.ds \
     --client=probe_reward=0
```

  第一次（`--client=probe_reward=0`）会收到整族内容；把回包里的版本号带上再连一次
  （`--client=probe_reward=9`）应当只回 `consistent`；再报一个**过时**版本（例如 `8`）应当整族下发当前版本 ——
  这三条分别对应「客户端什么都没有」「已是最新」「还停在旧版本」，最后一条才是热更真正的路径。
  报一个**服务端已经没有**的族（例如服务端删掉一族之后）会回 `version=0` + 空内容，客户端据此清本地缓存。
  探针侧对应 `--extra-proto=<game-platform/proto/com/zyd/game/gameserver/module/activity>` +
  `--handshake-ds=<.../config_handshake.ds>`，多个自有协议面用 `;` 分隔
  （例如再挂 `.../user/mail` 与 `.../user`）：
  `--extra-proto=<...>\module\activity;<...>\user\mail;<...>\user`。
  判据行是 `LAUNCHER_CONFIG_HANDSHAKE_FIRST` / `_SECOND` / `_THIRD`（没配玩法配置库时打 `_DISABLED`）。

**发一版玩法配置**（运维工具，不启动引擎；库连接同样用 `-Dcom.zyd.game.gameplayConfig.dbProperties`）：

```
java -Dcom.zyd.game.gameplayConfig.dbProperties=<文件> \
     com.zyd.game.gameserver.ops.GameplayConfigPublishProbe \
     --family=probe_reward --entries=reward.daily=120,reward.weekly=700 --operator=<谁>
```

它只写库（整族换版，内容与当前版本相同则不写、不涨版本号，打印 `PUBLISH_UNCHANGED`），
**不刷新任何进程内缓存** —— 发布之后要么等 30 秒周期，要么在目标服上敲 `reload_config broadcast`。
这个分工是有意的：发布是受控角色的动作，刷新是游戏服的动作。

**玩法配置库（`platform_config`）怎么启用**：放一份 properties 在仓库外，用
`-Dcom.zyd.game.gameplayConfig.dbProperties=<文件>` 指过去（**不设 = 不启用**，
`reload_config` 与 `config_version` 都会明确写 `disabled`）。键只有四个：
`url` / `user` / `password` 必填，`driver` 可选。表结构见 `db/schema/11-platform_config.schema.sql`。

**通用配置（`app_config`：ENV / BIZ 两类）怎么启用**：同一个库（`platform_config`），但**另一份 properties**、
另一个开关 —— 只关心其中一个的部署不该被迫配另一个：

```
# 仓库外的 app-config-db.properties（键名与玩法配置库一致，多一个必填的 env）
url=jdbc:mysql://127.0.0.1:3306/platform_config?permitMysqlScheme=true
user=<部署方提供的用户>
password=<部署方提供的口令>
env=prod
driver=org.mariadb.jdbc.Driver
```

```
java -Dcom.zyd.game.params.dbProperties=<文件> ...   # 不设 = 不启用
```

> `GameParamDb` 的系统属性名与 properties 键名**没有变**（仍是 `com.zyd.game.params.dbProperties`、
> `url`/`user`/`password`/`env`/`driver`），变的只是它读的表：`app_config` 的 `Scope='BIZ'`。
> 旧文档里说的 `config_param` / `config_override` 已退出。

- **`env` 必填**：`app_config` 的主键第一列是 `Env`，不配只能靠猜，而猜错的表现是
  「读到另一个环境的值」或「一个键都没有」；
- **配了就必须生效**：文件读不了、缺键、键名写错、驱动类不在 classpath —— 一律**启动期失败**
  并指名是哪个键/哪个类；
- 启动日志里 `params=N` 表示读到几个键，`params=disabled` 表示没启用；
- `reload_config` 的应答里有 `params[env=… keys=N rounds=… failures=…]`；
  刷新失败**保留上一版快照**（玩法不该因为一次库抖动就换行为），失败计数与原因都在状态里；
- 取值口径：**只有一层**，`app_config` 里那一行的值就是生效值（没有覆盖层）；
  **键不存在 → 用代码里的默认值**（所以不配参数时
  行为与加参数之前完全一致）；**键存在但类型不对 → 抛**（消息带 `表.键=实际值`），
  不静默退回默认值 —— 那会让「配了没生效」变成猜谜；
- 改值不用重启：等 30 秒周期，或在目标服上敲 `reload_config`。
- **ENV 的日志级别可热更**（2026-12-11）：`app_config` 里 `Scope='ENV'`、
  `GroupName`=logger 名（空 = 根）、`AppKey=log.level`、值为 `TRACE/DEBUG/INFO/WARN/ERROR/FATAL/OFF/ALL`。
  每次运营参数加载后应用到 log4j（`Configurator.setLevel`）。标了 `RestartRequired=1` 的行
  **不**热更（只记一条 WARN，重启后生效）；非法级别名**保留当前级别**并记 WARN，不会静默降级成 DEBUG。

**第一个真正被业务读的键（2026-11-29）：`item.flushIntervalMs`**

| 项 | 值 |
|---|---|
| 作用 | 物品的余额快照与追加日志多久落一次库；它同时是「进程崩溃最多丢多久的余额变更」 |
| 默认 | `1000`（毫秒）—— 与引入参数之前的行为一致 |
| 允许 | `200` ~ `10000`；越界**夹住**并记一条 WARN（不静默按越界值执行） |
| 生效方式 | 调度器固定 200ms 节拍，每轮读快照判断该不该刷 → 改值后最多等一次参数刷新，或 `reload_config` 立刻生效 |
| 怎么让 GM 能改 | 必须进 `gm.app-config.writable-keys`，例如 `GM_APP_CONFIG_WRITABLE_KEYS=BIZ/item.flushIntervalMs` |
| 值不是整数时 | **降级成默认值 + 一条 WARN**（同一个坏值只记一次），不抛 |
| 关服时 | 8 秒预算内**反复重试**排空；仍失败则落盘 `item-flush-spill.jsonl`，下次启动自动补写（补写成功才删文件） |
| 怎么查现在是多少 | `print_info` 的 `flush:` 行；`reload_config` 应答末尾的 `flush[…]`；间隔变化时会打一条 INFO |

刷库节奏是**通用抽象**（`misc.writebehind`）：新增模块只要实现 `FlushTarget`
（多少条待落库 / 怎么刷 / 怎么快照），节奏、失败告警、关服兜底、状态上报都是共享的。
每个模块的键都是 `<模块名>.flushIntervalMs`。

**为什么这里「坏值不抛」而别处抛**：这个读发生在周期任务里，抛出去会让这一轮刷库被跳过；
连续抛就是**永不刷库**（条目全留在内存里，内存涨、崩溃丢全部）。丢的是玩家资产，不是一条配置 ——
失败后果不对称，所以降级。这与 `GameParams` 的「类型不对就抛」不矛盾：那条口径针对一次性决策。

- **配了就必须生效**：文件读不了、缺键、键名拼错一律**启动期失败**并指名是哪个键 ——
  静默退回「不启用」会让运维以为玩法配置在热更，实际从来没读过。
- **版本缓存随 `reload_config` 一起刷**（同一个 30 秒周期、同一条命令）。玩法配置刷新失败
  **也算整体失败**，于是 `reload_config kick` 不会踢人 —— 否则玩家重连后拿到的还是旧玩法。
- **只缓存版本、不缓存内容**：版本是小表（每族一行），内容按需按版本号去库取；
  旧版本的行不会被删，所以读到的永远是那一版的完整内容。

- **`kick` 的顺序是「先刷新、再踢人」**，而且**刷新失败时不踢**（回 `17` 并说明原因）——
  反过来的话玩家重连进来时进程里还是旧配置，这次发布等于没生效，而运维只看到「命令成功、人也掉了」。
- **`kick` 不是默认行为**：30 秒的周期刷新走同一条缓存路径，若「刷新即踢人」，那就会每 30 秒把全服踢一次。
  踢人只能由人显式触发。
- **`kicked=N` 是「真的被这次命令关掉的会话数」**：已在关闭中的用户不重复计数；
  玩家客户端先收到一条踢下线通知（`0_A`），100ms 后才断链（`UserConst.KICK_OUT_DELAY_MS`），
  所以「回包成功」与「连接已断」之间有一个很短的间隔 —— 探针就是按这个等它关的。
- **被配置更新踢下线的人，用户对象不再复用**（与管理员踢人同一条）：对象里的状态是按旧配置派生的，
  放进离线缓存被下次登录复用，就会带着旧派生值上线。对照：区服关闭是受控关服、配置没变，所以刻意保留复用。

- **`reload_proto` 连发两次是安全的**（两次都应是 `handlers=N failures=0` 且 `N` 相同）——
  重载会把描述符池与映射池整体换掉，不会留下半装状态。
- **映射表指向不存在的消息时只告警不清理**：重载后 `CmdPbMessageHandler` 会做一致性自检，
  `dangling>0` 打一条 WARN（条数 + 前 5 条样例）。这条 WARN 的意思是「协议删了消息、映射没跟着改」，
  症状要等第一条该 cmd 的请求进来才出现（报 type not exist）—— 别去查「协议版本不对」。
- **明确不热的**：`msConfig.xml` / `msWorkspaceConfig.xml`（`AppConfig` 的消费者在启动期缓存了派生值，
  运行期换快照只会得到「一半生效」）、常量与枚举（`static final`，只能靠类重载，会让进程级单例失效）。
  改这两类**必须重启**。
- **周期刷新仍在**：两张配置表 30 秒、区服列表 60 秒。跨进程广播要**显式**触发
  （`reload_config broadcast`）—— 多开时其余服不会自己知道；没配广播就是各自等自己那一轮。

**怎么自测这条通道**：跑 `ops-toolkit` 的 `com.zyd.game.gameserver.ops.OwnEngineLoginProbe --flow=admin`
（参数与另两个探针一致：`--source-config-dir` / `--proto-root` / `--work-dir` / `--port` / `--zone`；
前两项可以写进工作目录的 `ops.properties`，模板见 `ops-toolkit/ops.properties.example`）。
它一次覆盖「回包 + 计数 + 未知命令回 `15` + 不支持的能力回 `17` + 两次 `reload_proto` + `reload_config` 轮数上涨」，
最后打一行 `OWN_ENGINE_LOGIN_OK`。

### 4.3 GM 管理端（`game-platform/gm` 后端 + `game-platform/gm-web` 前端，两个部署件）

**这不是上面那条 admin 通道**，两者不要混：admin 通道是游戏服内部的一条 TCP 协议，
面向运维脚本；GM 是独立进程（Spring Boot），面向人，管操作员身份、权限范围与操作记录。
两条入口将来调用同一套应用服务，不各写一份踢人/物品规则。

**前后端分离（2026-11-30）**：后端 `gm` 是纯 API（`gm-1.0.0.jar`），
前端 `gm-web` 是独立静态站点（`gm-web-1.0.0.jar` / 构建产物 `gm-web/target/dist/`）。
后端**不再托管 `/` 与 `/assets/**`**；前端登录表单收集口令，按 `Authorization` 头逐请求发送。

```powershell
# 起进程（默认只监听回环）。注意：不配操作员会拒绝启动
java -jar gm-1.0.0.jar `
  "--gm.security.operators[0].username=ops" `
  "--gm.security.operators[0].password={bcrypt}$2a$10$...." `
  "--gm.security.operators[0].roles[0]=GM_VIEWER"

# 健康探针免认证；业务接口要凭据
curl.exe http://127.0.0.1:17000/actuator/health
curl.exe -u ops:你的口令 http://127.0.0.1:17000/api/gm/info
```

**口令摘要怎么生成**（发布件是 Spring Boot fat jar，`java -cp gm.jar` 找不到入口类）：

```powershell
java -Dloader.main=com.zyd.game.gm.tools.GmPasswordHash `
     -cp gm-1.0.0.jar org.springframework.boot.loader.launch.PropertiesLauncher '你的口令'
# -> {bcrypt}$2a$10$....   （整串含 {bcrypt} 原样填进配置）
```

配置键：

| 键 | 默认 | 说明 |
|---|---|---|
| `GM_BIND_ADDRESS` | `127.0.0.1` | 监听地址。**默认只监听回环**：管理端直接对外等于把后门挂在公网；远程暴露必须显式改，并放在受控 TLS 入口之后 |
| `GM_PORT` | `17000` | 监听端口 |
| `GM_CORS_ALLOWED_ORIGINS` | 空（**不放行任何跨域**） | 前端独立部署在不同来源时，列出前端的完整来源（协议 + 主机 + 端口，不含路径），逗号分隔，**不能写 `*`**。留空 = 只接受同源 / 反向代理（推荐用 nginx 同源，见 `gm-web/README.md`） |
| `gm.security.operators[*].username` | **无默认** | 操作员；**缺整组配置进程拒绝启动**（fail-closed，不存在「无认证」模式） |
| `gm.security.operators[*].password` | **无默认** | 只接受 `{bcrypt}$2a$...`；明文与 `{noop}` 都在启动期被拒 |
| `gm.security.operators[*].roles` | **无默认** | 角色名**不带 `ROLE_` 前缀**（框架自动补）；`GM_VIEWER` = 全局只读，`GM_OPERATOR` = 可发起物品发放（`/api/gm/item-commands`）与发/撤回邮件（`/api/gm/mails`）。只读角色**不能**发放，运维要两样都配（`GM_OPERATOR` **不隐含** `GM_VIEWER`：只配前者时连邮件列表都会 403） |
| `GM_AUDIT_ENABLED` | `true` | 是否记审计。关掉等于放弃追责能力，启动日志留 WARN |
| `GM_AUDIT_DB_URL` | **无默认** | GM 管理库（`platform_gm`）JDBC URL；`enabled=true` 时缺它就**拒绝启动** |
| `GM_AUDIT_DB_USER` / `GM_AUDIT_DB_PASSWORD` | — | 库账号；口令只用环境变量注入，不进仓库 |
| `GM_AUDIT_DB_DRIVER` | 空 | 驱动类名；留空按 URL 自动发现（仓库不声明 GPL 的 MySQL 驱动） |

**审计**：每条请求一行写进 `platform_gm`.`gm_audit_log`，**被拒绝的请求也记**
（连续 401 是爆破、连续 403 是越权试探）。审计过滤器在 Basic 认证之前 ——
放到之后会漏掉口令错误的 401。失败政策有两条方向相反的规则：缺配置拒绝启动，
运行期写库失败只告警。细节与实测见 `gm/README.md` 的「审计」一节。

**接口现状**：`/api/gm/info`（构建与运行环境）、`/api/gm/audit`（操作记录查询）、
`/api/gm/users/{userId}/items`（用户物品快照，经 RPC 问游戏服），都要 `GM_VIEWER`。
未实现的接口返回 404，未登记的路径返回 403（默认 `denyAll`，新增能力必须显式登记）。
遇到 401 先看凭据，遇到 403 先看角色与路径登记 —— 两者含义不同。

**界面（`gm-web`，2026-11-30 拆成独立模块）**：页面不再由后端提供。
部署用后端模块产出的部署包（`mvn package` → `game-platform/gm/target/gm-1.0.0-deploy.zip`），
包里已经带了 `web/`、启动脚本、配置模板与 nginx 样例：

```powershell
# 解压后两步
bin\gm-tool.bat init --password=你的口令   # 1) 生成 {bcrypt} 摘要并写出 conf\application.yml（只做一次）
bin\gm.bat                                 # 2) 起后端（默认 127.0.0.1:17000）
```

跨域部署加 `--cors-origin=前端来源`；有审计库加 `--audit-url=... --audit-user=... --audit-password=...`
（不给就显式关闭审计并告警）。`bin\gm-tool.bat check` 检查部署布局与配置，
`hash <口令>` 单独生成摘要，`--force` 覆盖已有配置。脚本与模板在模块根的 `game-platform/gm/tools/`。

前端同源（推荐）：nginx 的 `root` 指向包里的 `web/`，`/api` 与 `/actuator/health`
反代到 `127.0.0.1:17000`（样例 `nginx/gm.conf.example`）。前后端不同来源时，
改 `web/config.js` 的 `window.__GM_API_BASE__` + 后端 `GM_CORS_ALLOWED_ORIGINS`，两边都要配。
单独分发前端时：`cd /srv/gm-web ; jar xf gm-web-1.0.0.jar`。
细节见 `gm/README.md` 的「部署包」与 `gm-web/README.md`。

六个页面：概览、操作记录（可筛选/翻页）、用户物品（按 userId 查快照）、物品发放
（发起 + 按命令 id 查询/重试 + 未定案清单）、运营参数、邮件（发信 / 按玩家查邮箱 / 撤回），
外加默认关闭的「内容表」「跨服战区」两页（见下）。
登录表单收集操作员口令，
存 sessionStorage，按 `Authorization` 头逐请求发送；口令错误或凭据失效时自动回到登录页。
前端是 Vue + Element Plus，**构建产物由 Maven 构建期生成**（`frontend-maven-plugin`，构建机需要网络；部署机不需要 node）。
界面支持**中文 / English** 切换（默认中文，登录页与顶栏都有语言选择，选择存在浏览器
`localStorage` 的 `gm.locale`；Element Plus 组件文案跟随同一语言）。
**前后端不同来源**时：改前端部署目录里的 `config.js`（`window.__GM_API_BASE__`）+
后端 `GM_CORS_ALLOWED_ORIGINS`，两边都要配。细节见 `gm-web/README.md`。

物品查询的三条失败（回 **503 + 原因码**，绝不回空列表）：
`ITEM_PEER_NOT_CONFIGURED`（没配 `gm.item.peer.host`）、`ITEM_PEER_UNREACHABLE`（连不上/超时）、
`ITEM_PEER_REJECTED`（对端拒绝，例如它没配物品库或口令不对）。空 `rows` 只表示
「这个用户没有物品行」，**不代表**用户不存在、也不代表查询失败。

**物品发放**（`/api/gm/item-commands`，2026-12-21 完成两步预览确认）：GM 先向游戏服用户所有者取
真实预览，操作员核对后确认；真正的库存写入由 `user.item.grant` 完成。待确认预览与受理意图
保存在 `platform_gm`.`gm_item_command`，**管理库不可用就不创建可派发命令**。预览默认 5 分钟有效；
确认由具备 `GM_OPERATOR` 权限的认证会话完成，不要求另一名审批人。

| 方法 / 路径 | 作用 |
|---|---|
| `POST /api/gm/item-commands/preview` | 取所有者真实预览并持久化 `PREVIEW` 草稿。体：`{"userId":7,"reason":"GM_GRANT","items":[{"type":"currency","defineId":1,"amount":500}]}`。**不含 `commandId`、`operator`、投递路径或修订**：身份与上下文由服务端生成/读取 |
| `POST /api/gm/item-commands/{commandId}/confirm` | 确认并同步尝试执行。体：`{"previewDigest":"<预览返回的摘要>"}`。摘要、状态、有效期由服务端条件核验；命令 id 和投递路径不变 |
| `POST /api/gm/item-commands` | 旧一步提交入口固定返回 **409 `PREVIEW_REQUIRED`**；不能绕过预览确认 |
| `GET /api/gm/item-commands/{commandId}` | 按身份查结果 |
| `POST /api/gm/item-commands/{commandId}/retry` | 按原身份和首次确认的固定路径推进。`PREVIEW` 不可 retry；终态不重发；`PROCESSING` 且租约（60 秒）未过期也不重发 |
| `GET /api/gm/item-commands?limit=100` | 列出未定案的命令（启动恢复看这里，**不自动重放**） |

预览返回 `deliveryPath`（`INVENTORY` / `MAIL`）、当前余额、预计实发、溢出/折算、缓存实例与修订、
定义摘要、`previewDigest` 和失效时刻；`MAIL` 表示附件进入邮箱、领取时再按当时定义与上限处理。
`PREVIEW_STALE` 以 `status=REJECTED` 返回，`PREVIEW_EXPIRED` / 摘要冲突以 409 返回；
这些情况都不可继续确认，须重新预览。

返回体的 `status` 是推进状态：`PREVIEW`（待确认，不进入重试清单）、`ACCEPTED`（已确认、待派发）、
`PROCESSING`、`COMMITTED`（**游戏服已成功定案**）、`REJECTED`（确定没执行，**不重试**）、`UNKNOWN`
（没拿到结论，按原 `commandId` 再查/重试 —— 换 id 重发会重复发放）。
`COMMITTED + SUCCESS` 表示在线库存变更已在所有者内存快照发布；`COMMITTED + MAILED`
表示离线发放已写入邮件、等待玩家领取；幂等重放也回 `COMMITTED`，不会重复改余额。
`COMMITTED` 不等于「在线库存与命令记录已写进库」：物品写走游戏服自己的批量刷库节奏（默认 1 秒），
进程崩溃最多丢「刷库间隔 + 节拍」内的变更（正常关服不丢，见 `mainserver/docs/own-engine-deployment.md`）；
`MAILED` 则以邮件已入库为准。
业务拒绝是 **HTTP 200 + `status=REJECTED`**，不是 4xx/5xx；只有参数非法（400）与
依赖不可用（503，原因码含 `ITEM_COMMAND_STORE_NOT_CONFIGURED` / `ITEM_PEER_*`）才是错误状态。

**内容表上传与生效**（`/api/gm/config-tables`，2026-12-07 上传 / 2026-12-09 加「切换生效并通知」，
**默认关闭**：`gm.config-tables.enabled=false` 时接口 404、页面不可用）：

| 方法 / 路径 | 作用 |
|---|---|
| `POST /api/gm/config-tables` | 上传一份目录产物（zip，或含 `manifest.jsonl` 的一组文件）。服务端用**与游戏服同一个** `ConfigManifest` 校验（清单在、每个文件字节数与 sha256 都对、zip 条目不许越界），存到 `gm.config-tables.dir`；配了库时同时写 `platform_config.config_snapshot`。应答含 `snapshotId`（清单哈希的前 12 位，页面显示用的短句柄）、`fullSnapshotId`（完整 64 位，`activate`/`apply` 用它）、`applyCommand`（在目标服手工执行的等价命令）、`scopeNote`（**热更边界**，见下） |
| `GET /api/gm/config-tables` | 列出已入库快照（新的在前） |
| `POST /api/gm/config-tables/{snapshotId}/activate` | **只切库里的生效指针**，不通知游戏服。给「先切好、确认 `IsActive` 对了再通知」这条顺序 |
| `POST /api/gm/config-tables/{snapshotId}/apply` | **一步完成线上替换**：先一条 SQL 切指针，再逐台调对端 `reload.config`（context 带 `tablesSnapshotId`）。应答是逐台结论，一台失败不影响其余台 |
> **热更边界（2026-12-10 明确）** —— 别把「上传成功」读成「所有策划配置都热更了」：
>
> 1. **只替换清单里的表**：当前只有 `currency` / `stuff`（`manifest.jsonl` 里列出的）。其余策划配置还没纳入内容表产物，改它们仍要发版。
> 2. **只对按库加载的进程生效**：`configSource=db`（默认）的进程能按 `tablesSnapshotId` 从库取；`configSource=file` 的进程会回 `UNSUPPORTED_TABLES`，`apply` 的逐台结论里会带上「重试无效，请在目标服执行 `reload_tables <目录> persist`」。
> 3. 边界文本由服务端随应答回（`scopeNote`），页面顶部横幅直接显示 —— 前端不硬编码，避免两边漂移。

配置键：

| 键 | 默认 | 说明 |
|---|---|---|
| `gm.config-tables.enabled` | `false` | 总开关；关着时接口不存在 |
| `gm.config-tables.dir` | `${user.dir}/gm-config-tables` | 上传落盘目录（只落盘、不配库时用；也是「拿来给 `reload_tables` 手工执行」的来源） |
| `gm.config-tables.max-bytes` | `10485760` | 整次上传的内容上限（所有文件字节数之和）；必须为正 |
| `gm.config-tables.env` | **无默认** | 快照属于哪个环境（`dev`/`test`/`prod`）。**配了 jdbc 却不配它就拒绝启动** —— 环境不能猜 |
| `gm.config-tables.jdbc.url` / `.username` / `.password` | 空 | 快照库（`platform_config`）。留空 = 只落本地目录（老行为），此时 `activate`/`apply` 不可用 |
| `gm.config-tables.apply.peers` | 空 | 要被通知的游戏服，`host:port` 逗号分隔。空 = `apply` 只切库不通知（逐台结论为空列表，不是失败） |
| `gm.config-tables.apply.token` | 空 | 与对端共用的口令；空 = 不带口令（对端没开校验时可用） |
| `gm.config-tables.apply.deadline-ms` | `2000` | 单台通知超时；必须为正 |

游戏服侧的对应开关：默认**从库读内容表**（`configSource=db`，见 §3.5），所以 `apply` 之后
对端只需重新按 `tablesSnapshotId` 读库、解包、校验、原子替换；**通知失败不回退指针** ——
库里的生效指针已经改了，那一台要么重试 `apply`（换成同一 `snapshotId` 即可，重复调用安全），
要么在目标服手工执行应答里的 `reload_tables <dir> persist`。

**运营参数一键发布**（`/api/gm/config-params/publish`，2026-12-09 加，**默认关闭**）：

| 方法 / 路径 | 作用 |
|---|---|
| `POST /api/gm/config-params/publish` | 读一份 `params.jsonl`（`file` 上传，或 `path` 读 GM 主机上已有的文件），**整表替换** base：写变化行 + 删掉文件里没有的旧键 + 一条 `config_param_publish` 记录，然后逐台调对端 `reload.config`（`params=true`）让游戏服立刻重读参数 |

要点：

- **默认 `dryRun=true`**：只算差量（新增 / 修改 / 未变 / **将要删除**）并列出「被 GM 覆盖遮蔽的键」，**不写库**；
  确认后同一份文件再发一次 `dryRun=false`。
- **默认 `prune=true`（整表替换）**：文件就是「这个环境现在应该有哪些键」的完整答案，
  库里多出来的旧键（下线活动、废弃开关）会被删掉 —— 不删的话它永远生效，而没人看得出来是残留。
  **只上传一张表的文件时必须传 `prune=false`**，否则会删掉其它表的键。
- **只写变化行**：值没变的行不碰 `UpdatedAtMs`；整份文件都没变、也没有要删的键时**不占批次号、也不通知**。
- **补通知**：`force=true` 让「没有变化也通知」—— 用于「参数已经是最新的，但有台服没收到上一次通知」；
  它不写库，只换一个 `requestId` 重新通知（对端据此重读一次参数）。
- 应答字段：`applied`、`parsed/inserted/updated/unchanged/deleted`、`deletedKeys`（最多列 50 条）、
  `prune`、`batchVersion`（没写库时为 null）、`masked`（被覆盖遮蔽，写了也不会立刻生效）、
  `peers`（逐台结论；一台失败不影响其余台）。
- `file` 与 `path` 只能给一个；`path` 只允许 `gm.params.publish.allowed-roots` 之内的文件。
- 应答字段：`applied`、`parsed/inserted/updated/unchanged`、`batchVersion`（没写库时为 null）、
  `masked`（被覆盖遮蔽，写了也不会立刻生效）、`peers`（逐台结论；一台失败不影响其余台）。
- `file` 与 `path` 只能给一个；`path` 只允许 `gm.params.publish.allowed-roots` 之内的文件。

配置键（与 `gm.params.*` 是两组，**两个开关必须同时开**：只开发布不开参数会在启动期失败并指名缺哪个键）：

| 键 | 默认 | 说明 |
|---|---|---|
| `gm.params.publish.enabled` | `false` | 一键发布总开关；关着时接口 404 |
| `gm.params.publish.allowed-roots` | 空 | 允许按 `path` 读取的根目录（多个用逗号分隔）。**空 = 只能上传** |
| `gm.params.publish.max-bytes` | `10485760` | 单次上传/读取的内容上限（运营参数是几十到几百行） |
| `gm.params.publish.peers` | 空 | 要被通知的游戏服，`host:port` 逗号分隔；空 = 写库但不通知 |
| `gm.params.publish.token` | 空 | 与对端共用的口令；空 = 不带口令（对端没开校验时可用） |
| `gm.params.publish.deadline-ms` | `2000` | 单台通知超时；必须为正 |

**通用配置管理**（`/api/gm/app-config`，2026-12-10 加，**默认关闭**：`gm.app-config.enabled=false` 时接口 404）：

| 方法 / 路径 | 角色 | 作用 |
|---|---|---|
| `GET /api/gm/app-config?scope=ENV\|BIZ&group=<命名空间>` | `GM_VIEWER` | 列出配置（值 / 类型 / 是否需重启 / 谁改的 / 为什么 / 已生效多久 / 当前版本号）；`scope`、`group` 都可省 |
| `PUT /api/gm/app-config/{scope}/{group}/{key}` | `GM_OPERATOR` | 改一个键（不存在则插入）；请求体至少要有 `value`，可带 `type` / `restartRequired` / `reason` |
| `DELETE /api/gm/app-config/{scope}/{group}/{key}` | `GM_OPERATOR` | 删一个键（读它的代码回落到默认值）；请求体只取 `reason`（可空） |

要点：

- **`scope` 只有两个值**：`ENV`（环境配置，启动期读；`restartRequired=true` 的键改了要**重启**才生效）
  与 `BIZ`（业务通用，30 秒周期刷新 + 通知即时生效）。分层与硬边界见 `docs/reference/config-strategy.md` §9.3。
- **`group` 用 `_` 表示全局**（库里 `GroupName` 是空串）：Spring 的路径变量匹配不到空段，
  所以用 `_` 占位，例如 `PUT /api/gm/app-config/BIZ/_/dropRate`。
- **`restartRequired` 只对 `ENV` 有意义**：`BIZ` 传 `true` 会被**忽略**（业务配置不该要求重启）。
- **值按 `type` 校验**（`STRING`/`INT`/`LONG`/`BOOL`；空 = `STRING`）：`DEBUG=tru` 这类会被直接拒（400），
  一个字节都不写。写入后应答给的是**库里现在那个值**（写后读回），不是请求里那个字符串。
- **失败映射**：键不在白名单 → **403**（`reason=NOT_WRITABLE`，消息里列出允许改哪些）；
  参数非法 / 值不符合类型 → **400**；删一个本来没有的键 → **404**（幂等，但让操作员知道没改到）。
- **操作员来自认证会话**，不接受请求体里的身份。

配置键：

| 键 | 默认 | 说明 |
|---|---|---|
| `gm.app-config.enabled` | `false` | 总开关；关着时接口不存在 |
| `gm.app-config.env` | **无默认** | 环境名（`dev`/`test`/`prod`），写进每行的 `Env`。**启用时必填** |
| `gm.app-config.jdbc.url` / `.username` / `.password` / `.driver` | 空 | `platform_config` 库连接（独立连接池 `gm-app-config`）；启用时 `url` 必填 |
| `gm.app-config.writable-keys` | 空 | 允许 GM 改的键，形如 `SCOPE/group.key`（全局项 group 为空，写作 `ENV/debug.level`）。**空 = 一个都不许改** |

游戏服侧：`BIZ` 项由 `AppConfigParamStore` 喂给 `GameParamCache`（30 秒周期只在版本行变化时拉全量），
全局项（空 `GroupName`）在读法里叫 `global` —— 给活动表起名时避开这个词
（同名键会互相顶掉）。

游戏服侧：收到 `reload.config` 带 `params=true` 时**只刷运营参数缓存**（`GameParamCache`），
不碰真配置与玩法配置；没接运营参数库的部署会明确回 `UNSUPPORTED_PARAMS`，不会假装刷新成功。
本地命令 `reload_config` 的语义**没有变**（只刷玩法配置），参数刷新仍走周期或这条发布链路。

审计查询参数：`operator` / `outcome` / `fromMs` / `toMs` / `limit`（上限 200）/
`offset`；默认最近 24 小时，跨度上限 31 天，越界回 400。详见 `gm/README.md` 的「审计查询」。

**读表刷库**（`/api/gm/table-reload`，2026-12-10 加，**默认关闭**）：把「导出后的表」整表替换进目标库。

| 方法 / 路径 | 角色 | 作用 |
|---|---|---|
| `POST /api/gm/table-reload` | `GM_OPERATOR` | 上传一个或多个 `<表名>.json`（导出产物），逐表整表替换 |

约定与边界：

- **文件名就是表名**（导出侧保证英文文件名与库表同名）：`activity_a_param.json` → 表 `activity_a_param`。
  一个活动可以有多张表、列数各不相同。
- **整表替换**：一表一事务，`DELETE FROM <表>` + 批量 `INSERT`（InnoDB 的 MVCC 让读侧看不到中间的空表）。
  `[]` 是合法输入，表示「这张表现在应该没有行」。
- **列必须严格匹配**：文件里的列必须在目标表里存在（拼错即 400，并列出表里现有列）；
  表的必填列（`NOT NULL` 且无默认值、非自增）必须出现在文件里；**每行列必须一致**。
- **表白名单**：只有 `gm.table-reload.tables` 里列出的表能被刷（空 = 一个都不许刷）。
- **默认 `dryRun=true`**：只校验并给出「每张表将写几行、将删几行」；确认后再发 `dryRun=false`。
- 结论逐表给 `ok/failed`：多表发布时一张失败不影响已提交的表，**已提交的不回滚**。

配置键（必须与 `gm.params.enabled` 同时打开 —— 记录表在平台库，用它的连接池）：

| 键 | 默认 | 说明 |
|---|---|---|
| `gm.table-reload.enabled` | `false` | 总开关；关着时接口 404 |
| `gm.table-reload.jdbc.url` / `.username` / `.password` / `.driver` | 空 | **目标库**（被刷的活动参数表所在库）；启用时 url 必填 |
| `gm.table-reload.tables` | 空 | 允许被刷的物理表名；**空 = 一个都不许刷** |
| `gm.table-reload.max-bytes` | `33554432` | 单次上传总字节上限 |

记录：每次刷一张表写一行 `platform_config.table_reload_log`
（环境、表名、来源、sha256、写入/删除行数、操作员、原因、时间）。

GM 没有直接写玩家库存的能力：库存的写权限在 `mainserver`，GM 要经 `server-rpc` 请求
（`user.item.grant`），且有权限与审批前提（见 `platform-refactor-plan-13-gm-and-item.md` §13）。
GM 自己只写管理库（`platform_gm`）：审计日志与发放命令的受理状态。

> GM 不继承 game-platform 父 pom（历史上是因为父 pom 钉 slf4j 1.7.36 / log4j2 2.17.2，与 Boot 4.2 的 slf4j 2.x 混搭会在启动期崩；2026-12-01 父 pom 已升到 slf4j 2.0.20 + log4j2 2.26.1，但 GM 仍由 Boot 父层治理版本 —— 回归要重做一次启动验证）。
> 代价是 GM 的 `version` 必须与父 pom 一致，有守卫用例；细节见 `gm/README.md` 与 `gm/pom.xml` 注释。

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

## 5. 客户端接入（线上契约）

### 5.1 帧格式（三种传输共用）

```
+----------------+----------+------------------+
| 4 字节长度(大端) | 1 字节类型 |      消息体       |
+----------------+----------+------------------+
长度 = 类型 + 消息体 的字节数（不含这 4 字节本身）
```

| 类型 | 含义 | 消息体 |
|---|---|---|
| `1` | ADMIN | 管理命令（admin 通道，需配凭据） |
| `2` | CmdPb（无序号） | protobuf 字节，cmd 由映射 xml 决定 |
| `3` | PING_PONG | 默认 protobuf；`requestMsgInputType != 0` 时是 JSON `{"clientTimestamp":<double>}` |
| `4` | CmdPb（带序号） | 与 `enableXtPBResponseWithSeq` 配套 |

心跳响应会**回显** `clientTimestamp`，并带上 `serverTimestamp`（毫秒）。

### 5.2 三种传输的分帧差异（最容易踩的地方）

| 传输 | 分帧 | 一条消息能不能跨包 | 会话身份 |
|---|---|---|---|
| TCP / WebSocket | 长度前缀 | **能**（内核按字节流拼） | 连接本身 |
| 裸 UDP | 长度前缀，但**一条消息必须落在一个数据报内** | **不能**；出现半截帧 → **丢弃该数据报并计数**（不关会话） | **源地址**（host:port） |
| KCP | 一次 `send` 正好一帧（KCP 负责可靠有序，不负责帮你分帧） | 不能（一条 KCP 消息 = 一条帧） | **（源地址, conv）** |

KCP 的 `conv` 是 **32 位非零整数，由客户端自己选**：同一客户端进程内不重复即可
（服务端按"源地址 + conv"区分会话）。

### 5.3 UDP / KCP 的认领（必须做）

```
① 客户端在【可靠通道】(TCP/WS) 上完成业务登录
② 服务端在登录响应里给出 16 字节凭证（由你的业务代码从 ServerContext 取）
③ 客户端在【数据通道】上发的第一条消息 = 认领帧：
   [4字节长度=18][101][版本=1][16字节凭证]        共 22 字节，独占一个数据报 / 一条 KCP 消息
④ 服务端回：[4字节长度=2][102][结果码]            共 6 字节
   0=OK  1=BAD_TOKEN  2=EXPIRED  3=ALREADY_USED  4=BAD_VERSION
```

- **未认领的会话只放行认领帧**，其他一律丢弃（连心跳都不通）。
- `2=EXPIRED` 说明凭证过期（TTL = `udp/kcp.claimTimeoutMS`，默认 5s）→ **重新登录**，不要重放同一张票。
- `3=ALREADY_USED` 在"重试"场景里通常等于成功（上一次的应答丢了）。
- 可靠通道断开 → 它签发的凭证作废，对应的数据通道会话一起关闭。所以**登录用的 TCP 要一直连着**。

### 5.4 开了每会话密钥（`perSessionKeys`）时客户端要做什么

1. 从登录响应拿到 16 字节凭证；
2. 用同一套算法派生会话密钥：
   `PRK = HMAC-SHA256(PSK, 凭证)`，`OKM = HMAC-SHA256(PRK, "kcp-aead-v1" || 0x01)`，
   keyId 也由同一规则派生（细节见 `game-platform/engine/docs/03-config-and-transport.md` 二十二·八）；
3. **在发出第一个数据报之前**把 KCP 连接的密钥换掉
   （换晚了 = 首个数据报用 PSK 加密，而服务端只认派生钥匙 → 认领永远超时）；
4. 换钥匙前把"用旧钥匙加密的在途数据报"收干净，否则旧钥匙的 ACK 会被当成"解不开"。

> 参考实现：`game-platform/windowbench/src/test/java/.../tools/RunOwnEngineBaseline.java`
> 里的 `claimSession`（登录 → 派生 → `rekey` → 发认领帧）。

### 5.5 压缩帧（可选，类型 `103`；两端均已支持，默认关闭）

服务端从 2026-12-09 起能接收压缩帧（S1）；压测端从 2026-12-10 起把开关接到了主循环
（`RunOwnEngineBaseline --compress-min-bytes=<n>`，默认 0 = 关闭，见 §6.3）。
**这不是必选项**：客户端不发 `103` 时行为与之前完全一致。想省带宽时按下面实现：

```
请求（客户端 → 服务端）：把原本的"类型 + 消息体"整体压缩，套一层 103：
+----------------+-------+----------+--------------+------------------+
| 4 字节长度(大端) | 103   | 内层类型   | 解压后长度(4)  | Deflate 压缩数据   |
+----------------+-------+----------+--------------+------------------+
长度 = 1(103) + 1(内层类型) + 4(解压后长度) + 压缩数据长度（不含这 4 字节本身）
```

规则（每条都有服务端用例，写错会被丢帧）：

1. **只允许一层**：内层类型不能又是 `103`；
2. `解压后长度` 必须**等于**真实解出的字节数（多了少了都视为格式错）；
3. 解压后上限 **1 MB**（超过即丢帧）；
4. 压缩数据必须是标准 zlib/Deflate 流（`java.util.zip.Deflater` 默认参数）；
5. 消息体太小时别压（头开销 5 字节）——建议 ≥ 128 字节才考虑。

**服务端默认只解压、不压缩**（出站字节与改造前一致），所以客户端**必须**能解析未压缩的响应帧。
客户端侧的解包参考实现见 `game-platform/windowbench/src/main/java/.../client/MessageCodec`
（`TYPE_COMPRESSED_ENVELOPE` 与 `Decoder#next` 的 103 分支，拒绝规则与服务端逐条对齐）。

> 被拒的压缩帧是**丢这一帧**（不关会话），服务端计数在 `EngineMetrics.onCompressedFrame(false, ...)`。
> 若你看到连接还在但请求没反应，先查这个计数与 `WARN` 日志里的 `frameBytes`。

### 5.6 让服务端也压缩响应（可选，维护端开开关）

要在某个端点上启用出站压缩：

```yaml
transportEngines:
  - className: com.zyd.game.engine.transport.kcp.KcpNettyEngine
    port: 7000
    compression:
      enabled: true
      level: 1                 # 默认 1；6 在 protobuf 上多花 4.3 倍 CPU 只多 7% 压缩率
      minBodyBytes: 512        # 默认 512；更小的包"省下的字节"太贵（见 07 号文档的实测表）
      maxCompressBytes: 65536  # 大于它不压（同步压缩会占 EventLoop）
```

启用后仍遵守**响应跟随请求**：

| 客户端行为 | 收到的响应 |
|---|---|
| 只发明文 | **明文**（与不开压缩逐字节一致） |
| 发过任意一条压缩请求 | 之后一律 `103`（单向锁存；解压后与明文响应逐字节相同） |

两条限制都是刻意的：
- **广播不压**：一次响应发给 N 个人时，只要有一个会话没发过压缩帧，整份响应发明文 ——
  "每个收件人看到同样的字节"比省那点带宽重要；
- **小响应不压**：压完更大就回落（判据 `compressed + 5 < body`）。

取值写错（`level` 不在 0..9、`minBodyBytes` 为负、`maxCompressBytes <= 0`）是**启动期失败**，
错误消息会点名是哪个端点的哪一项。

**该不该开、数字怎么调**（一句话版，完整推导见 `engine/docs/07-frame-compression.md` 七节）：

1. 先看**出口链路容量** C：把响应载荷套进 `B*`（盈亏平衡带宽，JSON 8 KB = 4.3 Gbps、
   protobuf 4 KB = 314 Mbps、512 B = 199 Mbps、小于 512 B 不存在）。**C ≥ `B*` 就到此为止，
   不要开** —— 带宽不缺，压缩只花 CPU。
2. C < `B*` 时再看**出口利用率**：< 30% 也不开（省下的带宽换不来任何东西）。
3. 开了之后看两个数：`onCompressedFrame` 的 `plainBytes / wireBytes` **< 1.3x 就关掉**；
   `onCompressedFrame(false)`（压完更大而回落）**不为 0 就说明有白花**。
4. 四个参数里**只动 `minBodyBytes`**；`level` 保持 1（level 6 多花 4.3 倍 CPU 只多 7% 压缩率，
   level 9 多花 26 倍换 0）。

"出口利用率"用 `EngineMetrics.onOutboundBytes`（整帧字节，压缩后即压缩值；
一帧一次、含 5 字节帧头、不含 TCP/KCP/AEAD 开销）累计后除以链路容量 —— 不必只依赖网卡计数。

---

## 6. 压测怎么用（`RunOwnEngineBaseline`）

### 6.1 三种模式，数字**不可混比**

| 模式 | 负载 | 主要指标 | 别拿它和谁比 |
|---|---|---|---|
| `pingpong` | 一请求一响应（心跳载荷） | 往返/秒 + RTT | 不要和 `lane` 比（`lane` 每条都过一次泳道） |
| `lane` | 一请求一响应，**过 `SessionRequestLane`** | 往返/秒 + RTT | 同上；它量的是"泳道值多少钱" |
| `broadcast` | 服务端按 `--frame-rate` 推帧，客户端只收 | 帧/秒 + 丢帧率 + 单向帧延迟 | **不要**和往返/秒比（完全不同口径） |

`broadcast` 还有两种语义（`--semantics`）：
`state` = 状态同步（最新优先、不补帧，丢了就丢了）；
`frame` = 帧同步（可靠有序、缺帧发 NACK 补发）。

### 6.2 常用命令

```bash
# 进程内，TCP，4 连接，3 次重复（做基线建议 repeat>=3）
... --mode=pingpong --transport=tcp --conns=4 --duration=5 --warmup=2 --repeat=3

# 逐档位扫描
... --mode=pingpong --transport=tcp --sweep=8,32,128 --duration=10

# 进程外（引擎已在别处跑着）
... --engine=external --host=127.0.0.1 --port=58052 --claim-port=58053 --transport=udp ...

# 注入丢包（只对 udp / kcp 有意义；--loss=0 是"代理开销"对照组）
... --mode=pingpong --transport=udp --loss=5 --conns=4 --duration=10

# 广播 + 帧同步语义 + 10% 丢包
... --mode=broadcast --transport=kcp --semantics=frame --frame-rate=20 --loss=10 --conns=4

# KCP 加密（不给 key 就是明文）
... --transport=kcp --kcp-aead-key=<64个hex> --kcp-aead-key-id=7
# 每会话密钥（必须与 key 一起用）
... --transport=kcp --kcp-aead-key=<64个hex> --kcp-aead-per-session=true

# 帧压缩三组对照（a/b/c 只差压缩参数，其余必须完全一致才有可比性）
... --mode=lane --sweep=8 --duration=5 --warmup=1 --payload=1024                              # a 基线
... --mode=lane --sweep=8 --duration=5 --warmup=1 --payload=1024 --server-compression=true    # b 灰度第一步
... --mode=lane --sweep=8 --duration=5 --warmup=1 --payload=1024 --server-compression=true --compress-min-bytes=512  # c 两端全开
```

> 压缩的判据在 `conclusion.txt` 的 `帧压缩实测` / `服务端指标` 两行，**b 组要求 `ok=0`、
> c 组要求 `ok>0` 且 `fail=0`、明文 CmdPb 归零**。三组的读法与三个读法陷阱见
> `windowbench/docs/04-own-engine-baseline.md` 十一·四。

### 6.3 选项表

| 选项 | 默认 | 说明 |
|---|---|---|
| `--mode=pingpong\|lane\|broadcast` | `pingpong` | 负载模式 |
| `--transport=tcp\|udp\|kcp` | `tcp` | 链路 |
| `--engine=in-process\|external` | `in-process` | 被测端位置 |
| `--host` / `--port` | `127.0.0.1` / 进程内自选 | `external` 时 `--port` **必填** |
| `--claim-port` | 进程内自选 | UDP/KCP 的**可靠通道**端口；`external` 时必填 |
| `--claim-timeout-ms` | 不给 = 引擎默认 5000 | 写进引擎配置的 `claimTimeoutMS`（仅 udp/kcp）。弱网建议 10000 |
| `--kcp-mtu` / `--kcp-interval` / `--kcp-fast-resend` / `--kcp-nodelay` | 不给 = 引擎默认 | 仅 `--transport=kcp`。工具**解析一次、两处共用**（客户端与引擎配置同源）；给了非 kcp 链路会直接失败 |
| `--in-flight` | `1` | 每条连接**同时**保持几条请求在途（仅 tcp/kcp）。>1 时吞吐不再被 `1/RTT` 钉住，p99 含排队时间；`windows.tsv` 的 note 列会写 `in-flight=N` |
| `--kcp-endpoints` | `1` | 写 N 个 KCP 端点并按 `connIndex % N` 分散（仅 kcp）。每个端点 = 一个独立 EventLoop 线程，是"单端点上限 ≈ 一个线程"的配置级解法；暂不支持与 `--loss` 同用 |
| `--conns` / `--sweep` | `32` | 单档连接数 / 多档扫描 |
| `--duration` / `--warmup` / `--repeat` | `10` / `2` / `1` | 每档测量秒数 / 预热秒数 / 重复次数 |
| `--payload` | `64` | 载荷字节数 |
| `--inByteNumLimit` | `65536` | 引擎上行帧长上限（UDP 接收缓冲 = 4 + 它） |
| `--timeout` | `3000` | 单次往返超时（毫秒） |
| `--loss` | 不给 = 不起代理 | 双向丢包率（%）；出现即起代理，`0` 是代理开销对照组 |
| `--semantics=state\|frame` | `state` | 仅 `broadcast` |
| `--frame-rate` | `20` | 仅 `broadcast`，服务端推帧 Hz |
| `--kcp-aead-key` / `--kcp-aead-key-id` | 不给 = 明文 | 仅 `--transport=kcp` |
| `--kcp-aead-per-session` | `false` | 仅 kcp + 有 key；客户端侧开关 |
| `--compress-min-bytes` | `0`（关闭） | **上行**帧压缩阈值：内层体 ≥ 它且压完更小才发 `103`。默认 0 = 关闭 → 上行字节与历史留底逐字节一致；`broadcast` 模式无意义（直接报错） |
| `--server-compression` | `false` | **服务端**出站压缩（写进端点级 `compression`）。灰度第一步就只开它，客户端不动 |
| `--server-compression-level` / `--server-compression-min-bytes` / `--server-compression-max-bytes` | 引擎默认（1 / 512 / 65536） | 服务端压缩三参数；**只在 `--server-compression=true` 时可用**，给了却没开开关直接报错 |

### 6.4 结果文件怎么读

一次运行 = 一个目录 `platform-results/<时间戳>-<模式>-<链路>/`：

| 文件 | 内容 |
|---|---|
| `meta.txt` | 时间、**完整命令行**（密钥已脱敏为 `****`）、机器、JVM、被测端位置 |
| `report.txt` / `report.html` | 完整控制台输出 / 自包含 HTML（列注解取自 `MetricGlossary`，**推荐看它**） |
| `windows.tsv` | 每个连接档位每次重复一行（pingpong / lane） |
| `broadcast.tsv` | 每个窗口一行（broadcast，**与 windows.tsv 分开**） |
| `steps.tsv` / `results.tsv` | 分步与汇总（机器可读） |
| `conclusion.txt` | 结论 + **适用前提** |
| `engine-config/` | 这一轮真实用过的引擎配置 + proto 测试样例 |

跨运行汇总：`platform-results/windows-history.tsv` / `broadcast-history.tsv`（`transport` 列区分
`tcp` / `udp` / `kcp` / `kcp+aead` / `kcp+aead-session`）。

**三个最容易读错的地方**：

1. **先看离散度，再看差异**：同一档位 `--repeat` 之间的极差，就是这台机器能分辨的最小差异；
   两个配置的差异小于它，就不能说"改参数有效"。
2. **`errors>0` 的档位不能当承载量**（失败被算成"没完成"，吞吐被低估）；
   UDP 上 `errors` 是**丢包计数**（链路特性，不代表服务端故障），KCP 上才是"重传也救不回来"。
3. **`engineSessions=-1`** 表示读不到引擎内部计数（`--engine=external` 的正常现象），不是 0。

**吞吐的分母是"配置的测量时长"，不含建连/认领**（2026-10-20 起）：每条连接在"自己准备好之后"
才跑满 `--duration`，所以准备动作（UDP/KCP 的认领、丢包时的重试）不计入分母。
`report.txt` 里会打一行 `认领：成功 N / 失败 M；EXPIRED E 次；平均 R 轮 / F 帧；窗口外耗时 Xms`——
**`平均轮次` 与 `EXPIRED` 是调 `claimTimeoutMS` 的因变量**（"成功/失败"看不出差别，重试总能救回来）。

**`--in-flight=1` 的吞吐是"模型下限"，不是引擎上限**（2026-10-20 实测）：串行"发一条等一条"
把每条连接的吞吐钉在 `1/RTT`。同一台机器、4 连接、64B 载荷：

| 在途 | TCP | KCP |
|---|---|---|
| 1 | 71 241 往返/秒 | 24 082 |
| 16 | **245 998**（×3.5，p50 55→319us） | 24 752（**几乎不涨**，p50 162→2 559us） |

两条推论：① 要回答"引擎能扛多少"必须给 `--in-flight>1`；② **KCP 上加在途只买到延迟、
买不到吞吐**（换 `interval=20` 也一样），所以别指望用它压高并发请求-响应。
另外**流水线能藏住重传**：串行 KCP + 5% 丢包只有 1.1k，在途 16 + 5% 丢包是 27.5k
（比串行无丢包还高，代价是 p99 36.9ms）—— **丢包的代价取决于并发度**。

**为什么 KCP 加在途无效（已坐实，容量规划必读）**：KCP 端点**只绑一个 `DatagramChannel`**，
而 KCP 状态只能在它的 EventLoop 上访问 —— 入站、重传推进、响应写出全在**一个 worker 线程**上。
实测：`--conns=1 --in-flight=16` 就是 24 700 往返/秒，`--conns=32` 仍是 22 279（延迟 607us → 21 503us）；
32 条连接的认领日志**全部来自 `[Nio--WorkerEventLoop--0]`**；JFR 8 秒只采到约 134 个 CPU 样本
（不是算力不足，是单线程串行）。**要更高吞吐只有两条路**：① 配**多个 KCP 端点**（各自独立
EventLoop，配置级）；② 会话处理 offload 到线程池（引擎侧改造，未做）。
→ **KCP 适合帧同步，不适合高并发请求-响应**（后者走 TCP 或裸 UDP）。

---

## 7. 排障（症状 → 原因 → 动作）

| 症状 | 最可能的原因 | 动作 |
|---|---|---|
| 启动失败，且**上方一行日志都没有** | 没有 SLF4J 绑定 | 把 log4j2 三件套（或 `slf4j-simple`）放进 classpath |
| 写 `port.txt` / `pid.txt` 失败 | `workspaceConfigPath` 的父目录无法创建，或当前用户没有写权限 | 看异常中的工作区路径；修正 `-Dcom.zyd.game.engine.workspaceConfigPath=<dir>/workspace.yaml` 或目录权限。这不是端口冲突 |
| 启动报缺 proto 描述符/映射 | 两个 proto 系统属性没配 | 配 `protoDescSetPath` / `protoMappingPath` |
| 改了配置但没生效 | 改的不是引擎在读的那份 | 看启动日志里的 `configPath`；注意"工作区目录同名文件"会覆盖 |
| `tcpServerPort` 改了没用 | 配了 `transportEngines`，端口由端点决定 | 改端点的 `port`（日志里会有告警指名这一点） |
| 设了 `-Dcom.zyd.game.configDir` 但启动失败 | 目录里缺 `manifest.jsonl`、产物被手改过（sha256 不符）、缺表、或某条不满足业务规则 | 按消息里的文件 / 期望与实际哈希 / 列名处理；产物重新导一次，**清单与产物一起拷**（见 3.5） |
| `reload_tables` 回 `17` | 产物校验没过（哈希 / 缺表 / 业务规则），或 zip 解压失败、路径不存在 | 正文直接写着原因；**旧配置保持不变**。先用 `reload_tables check <路径>` 单独校验 |
| `reload_tables … persist` 成功但重启后回退了 | 没加 `persist`，或本进程的 `-Dcom.zyd.game.configDir` 指向别处 | 应答里会写「已落盘并生效（目录 …）」；没写 `persist` 时明确回「未落盘，重启会回到磁盘上的那一份」 |
| 启动报端口重复 / 端口非法 | 两个端点同端口，或端点没写 `port` | 按报错里的"第几项"改 |
| 配了 TLS，日志却写 `(明文)` | `tls` 块没落在该端点下（缩进/层级错） | 对照 3.3 的缩进；配错键会启动期失败，不会静默 |
| 浏览器连不上 | 裸 UDP / KCP 浏览器不支持 | H5 用 WebSocket（`wss://`） |
| UDP/KCP 上所有请求都超时 | 没认领 / 认领失败 | 查认领应答码（5.3）；确认"登录用的 TCP 还连着" |
| 认领返回 `2`（EXPIRED） | 凭证过期（默认 5s），而客户端一轮重试预算超过了它 | 按 `claimTimeoutMS ≥ 重试次数 × 单次等待上限` 调大（默认形状 → 10s），或重新登录 |
| 认领返回 `1`（BAD_TOKEN） | 凭证不是这条可靠通道签发的 / 用错了通道 | 认领必须发生在**将要承载流量的那条数据通道**上 |
| UDP 大消息收不到、小消息正常 | 超过 `maxDatagramBytes`（内核截断，静默） | 调大 `maxDatagramBytes`（或让客户端别发那么大） |
| KCP 加密后认领永远超时 | 两端 `aead` 配置不一致（key / keyId / perSessionKeys） | 两端逐项对齐；看启动日志里的 `加密=…` 那半句 |
| 每会话密钥下认领超时 | 客户端没换钥匙 / 换晚了 / 服务端没开 `perSessionKeys` | 见 5.4 的四步 |
| 压测吞吐忽高忽低 | 没做重复（`--repeat=1`）或机器有负载 | `--repeat=3` 看极差；关掉同机其它负载 |
| `errors>0` 且 note 里有超时 | 端口/地址不对，或引擎没起 | 先看 `windows.tsv` 的 `note` 列首例原因 |
| GM 命令回了 `15` | 命令字拼错，或该命令在业务命令表里不存在 | 发 `print_admin` 看当前全部命令；`reload_proto` / `shutdown` 这类由**引擎**直接处理，不在那张表里 |
| GM 通道完全没回包（客户端一直转圈） | 没装 `EngineAdminExtension`，或装了两次 | 启动日志应有 `<EngineAdminExtension> 管理通道已就绪，共 N 条命令`；装两次会记 `extension init error` 并跳过建表 |
| GM 连上就被断开 | 来源 IP 不在 `admin.accessibleIpRegex` 里（回 `11` 后关会话） | 按部署拓扑改正则；本机调试用 `^127\.0\.0\.1$` |
| `reload_config` 回 `17` | 两张表里至少一张重读失败（库连不上 / 表被改坏） | 正文直接写着是哪一张 + 原因 + 两个缓存状态；旧快照保持不变，业务不受影响 |
| `reload_proto` 回 `17` | 有处理器重载失败（`.ds` 或映射表坏了） | 正文是 `handlers=N failures=M [type=…: 根因]`；按 type 去查那个处理器的 proto 路径 |
| `reload_config broadcast` 回 `17` 且正文有 `broadcast=disabled` | 本进程没配 `-Dcom.zyd.game.peer.reloadBroadcastConfigPath`（或配了但文件里没有 `peers`） | 这是**如实回报**（本地刷新已生效，只是没扇出）。要广播就补 `peers`；叶子节点（只被通知）忽略即可 |
| `reload_config broadcast` 回 `17` 且逐台明细里有 `FAIL` | 那一台连不上 / 口令不对（`BAD_TOKEN`）/ 对端刷新失败 | 按明细里那台的原因处理，然后**只补那几台**（重发整批会把已刷的服再刷一遍） |
| `kick_out_user <id>` 回 `offline=1` 而玩家其实在线 | 目标单元归本节点（本地优先没踢到），或本进程还没配 nodeId / `nodeconfig` 为空（只问本地），或解析失败时 `peers` 兜底问了一遍都不在 | 先看启动日志里「按用户投递只问本地」的原因；单服部署这是正确结论（只有这一台） |
| `kick_out_user <id>` 回 `noRoute=1` 且 `reason=NO_ROUTE` | **路由解析失败**：`detail` 里的 `UNKNOWN_LOCATION` = 区号在拓扑里查不到所属单元（且没配 `peers` 兜底）；`nodeId=0`/`未登记` = `ZoneUnit.NodeId` 没回填；`在 nodeconfig 里查不到 peerHostPort` = 节点目录缺行 | 按 `detail` 补库（`ZoneUnit.NodeId` / `nodeconfig`）后重发。这是数据问题，**重发原命令不会变好** |
| `kick_out_user` 逐用户 `reason=FAILED` | 至少一台候选没给结论（连不上 / 超时 / 口令不对 / 对方仍在执行） | 看 `detail` 里的 peer；用应答里的 `requestId` 搜对端日志，区分「没发出」与「执行了但应答丢了」 |
| 对端回 `BAD_TOKEN` | 两端 `token` 不一致，或发起方没配 | 对齐 `-Dcom.zyd.game.peer.userCallConfigPath` 里的 `token`；这是拒绝，**不等于**人不在线 |
| 对端明细是 `ok … unchanged` | 对端加载到的内容与你一样（同一个版本） | 这是**正常结论**，不是失败：它没有重读、也没有踢人。要确认对端真的换了内容，看它的日志 `<PeerReloadOperation> … 已刷新（本进程 fingerprint A → B）` |
| 发起方回 `ok=0 failed=1` 且原因是 `transport=UNAVAILABLE` | 对端进程不在 / 端口不对 / 对端刚关服 | 先确认对端在监听（`event=peer.service.started`），再确认 `peers` 里的端口是**互调端口**而不是游戏端口 |
| 日志出现 `dangling>0` 的 WARN | 协议删了消息、映射表没跟着改（两个池的重载语义相反：描述符整体替换、映射累积） | 补映射或删映射后重新 `reload_proto`；**不会自动清理**，别指望它自己好 |
| 配置握手（cmd `90_1_0`）回 `status=disabled` | 本服没配 `-Dcom.zyd.game.gameplayConfig.dbProperties`（默认部署） | 这是**如实回报**：本服没有玩法配置。要启用就配库，不是故障 |
| 配置握手回 `status=notInitialized` | 配置链还没起来（握手来得太早，或单测里没跑配置链） | 看启动日志 `ConfigCaches 配置缓存已就绪`；客户端稍后重试即可，别把它当成 `disabled` |
| 配置握手连不上 / 服务端报 `NOT EXIST cmd2Msg mapping! cmd=0_0` | 引擎的 `-D…protoDescSetPath` / `-D…protoMappingPath` 没指向 `game-platform/proto` 根（或用了没 `install` 的旧 engine jar） | 两个路径都指向 `game-platform/proto`（或 `;` 追加各协议面目录）、**一次性**加载；改 engine 后先 `mvn install` 再跑（探针用的是本地仓库里的 jar） |

---

## 8. 已知边界（别指望它们）

- **Windows（开发）与 Linux（生产）的数字不可比**：传输实现由 Netty 可用性决定 ——
  Linux 用 epoll（原生），Windows 用 NIO。启动日志的 `<TransportEventLoopGroups> …（epoll=true/false …）`
  那一行就是判据，`false` 时会带原因（**Linux 上这一条是 WARN**，上线后 grep `WARN.*epoll` 应零命中）。
  压测留底的 `meta.txt` 里也写了 `传输实现=…`。
  跨环境只能比"形状"（随连接数/在途/端点数的趋势），不能比绝对值。
- **Linux 上线的第一步不是起引擎，是自检**（不需要 Linux 开发机，也不需要先起引擎）：
  ```bash
  java -cp "<engine + engine-demo + 依赖>" com.zyd.game.engine.demo.CheckPlatform
  ```
  它会说清"跑 epoll 还是 NIO、为什么、classpath 里的原生库是哪个架构、要不要改 classifier"，
  **Linux 上跑不上 epoll 时退出码是 1** —— 部署脚本可以直接据此拦下来。
- **只有 Linux 才有的三样能力**：`SO_REUSEPORT`（同端口多 Channel）、UDP GSO/GRO、`recvmmsg` ——
  **2026-10-27 已实现**（`udp.reusePort` / `kcp.reusePort` / `udp.gro`），并在 WSL 上实测：
  两个 UDP 端点绑同一端口成功、`UdpTransportRoundTripTest` 16 条在 epoll 上全绿。
  **配置了却跑不上 epoll 会启动失败**（不会静默忽略）。细节见
  `engine/docs/03-config-and-transport.md` §二十三·二。
  仍然成立的一句：**"Windows 上调出来的单线程上限"不是 Linux 的上限**（epoll + 批处理会更高）。
- **单机回环测不出广域网的代价**。回环不丢包、不排队、RTT≈0；KCP 的补帧代价 ≈ 一个 RTT，
  所以在回环上 KCP 与裸 UDP 的差别只有"确认/窗口/定时器"的固定开销（实测慢约 30%）。
  要弱网结论：用 `--loss` 注入丢包（本仓库已做），或在内核层做延迟（Windows 上要第三方工具）。
- **KCP 端点的吞吐上限是"一个线程"**（2026-10-20 实测）：单端口 KCP 在本机约 **22~25k 往返/秒**，
  且**与连接数、在途条数无关**（`--conns=1 --in-flight=16` 就是 24 700，`--conns=32` 仍 22 279）。
  机制：KCP 端点只绑一个 `DatagramChannel`，而 KCP 状态只能在它的 EventLoop 上访问 ——
  入站、重传、响应写出全在一个 worker 线程（32 条连接的认领日志全部来自 `Nio--WorkerEventLoop--0`）。
  **要更高吞吐需配多个 KCP 端点**（各自独立 EventLoop）；会话处理 offload 未做。
  选型含义：**KCP 适合帧同步，不适合高并发请求-响应**（后者用 TCP 或裸 UDP）。
  **多端点实测有效**（2026-10-20）：请求-响应 1→2→4 端点 = 21.9k → 40.2k → 63.4k 往返/秒
  （同机共享 CPU，倍数是 1.83×/2.90×，应读作"至少"）；**推送 单端点 ~61k 帧/秒**，
  2 端点就撑住 100 连接 × 800Hz（p50 639us）。
  **容量换算：20Hz 帧同步下单端点约 3 000 客户端、4 端点约 12 000**；
  但**别用饱和吞吐当运营值**（单端点 800Hz 时 p50 已 69ms、p99 3.3s）。
  压测端用 `--kcp-endpoints=N` 量扩容比（暂不支持与 `--loss` 同用）。
- **分进程 ≠ 分机器**。`--engine=external` + `RunEngine` 解决了"两边抢同一批 CPU"，
  但没有跨机器的网络路径。没有第二台机器时，这是能做到的最好近似。
- **裸 UDP 没有加密**。KCP 有 AEAD；裸 UDP 只有认领凭证（防伪造源地址），内容仍是明文。
- **KCP 的 AEAD 不做重放窗口**（靠 KCP 自己的 sn 去重）；一次性边界由认领凭证负责。
- **每会话密钥只在 TLS 可靠通道下才真正加固**：明文 TCP 上凭证可能被旁观，
  但旁观者仍需 PSK 才能派生。
- **`claimTimeoutMS` 默认 5s 在 ≥20% 丢包下偏紧**（实测 20% 丢包会出现 `EXPIRED`、多一轮重新登录）；
  但**判据不是"网络延迟"，而是"客户端一轮认领的重试预算"**：
  `claimTimeoutMS ≥ 认领重试次数 × 单次等待上限`（默认 3 × 3s = 9s → 配 **10s**）。
  实测 10s 与 30s 效果逐项相同 —— **别默认配 30s**，配大了会让"伪造源地址的人"
  能占更久的未认领会话（它同时是安全参数）。
- **fleet 模式只压真实 上游工程 业务服**，对着自有引擎跑不通（没有那些业务处理器）。
- **`fastResend` 只在"一条消息跨多个分段"时才有可测效果**：64B 载荷（单分段）下 0/2/5 完全相同，
  因为快速重传靠"后到的 ACK 跳过某个分段"触发，而串行请求-响应同一时刻只有一个分段在途。
  把载荷放大到跨分段（`--payload=4000 --kcp-mtu=1400` = 3 段/条）后差异立刻出现：
  5% 丢包下 `fastResend=2` 比 `0` **+15% 吞吐、p99 低 19%**；10% 丢包下 **+22% / −24%**；
  而 `5` 反而更差（重传放大，−21%）。**默认 2 就是最优，别关也别往大调。**
- **本仓库不是 git 仓库**：改动只在工作区，没有回滚点 —— 改配置/代码前自己备份。

---

## 附：相关文档在哪

| 想了解 | 看 |
|---|---|
| 引擎内部结构、生命周期、并发约定 | `game-platform/engine/docs/02-architecture.md` |
| 传输与配置的**设计取舍**（为什么这样配） | `game-platform/engine/docs/03-config-and-transport.md` |
| 协议层、日志链路字段 | `game-platform/engine/docs/04-protocol-and-logging.md` |
| 踩过的坑（改代码前必读） | `game-platform/engine/docs/05-pitfalls.md` |
| 压测工具的测量口径与陷阱 | `game-platform/windowbench/docs/03-results-and-config.md` |
| 自有引擎基准的全部细节 | `game-platform/windowbench/docs/04-own-engine-baseline.md` |
| 舰队（fleet）模式 | `game-platform/windowbench/docs/02-fleet-load.md` |
| 第三方许可（KCP 是 MIT 移植） | `../THIRD-PARTY-LICENSES.md`（在 `game-platform/` 下；仓库根其它目录不适用本许可） |

## 接入监控（可选，`EngineMetrics`）

`engine-api` 提供 `com.zyd.game.engine.api.metrics.EngineMetrics`（全部 default 方法，未注册时是 `NOOP`）。
在 `engine.start()` 之前注册即可拿到：入站帧 / 出站响应计数、**出站字节数**、请求分发耗时与成功标记、
背压拒绝数、会话开/关数，以及压缩相关的 `onCompressedFrame` / `onCleartextCmdPbRequest`。

```java
engine.setMetrics(new EngineMetrics() {
    @Override public void onRequestRejected() { rejectedCounter.increment(); }
    @Override public void onOutboundBytes(int bytes) { outboundBytes.addAndGet(bytes); }
});
```

`onOutboundBytes` 的口径（详细版见 `engine/docs/07-frame-compression.md` 七·七）：
**一帧一次**（广播 N 人 = N 次，与 `onOutboundFrame` 的"每次响应一次"不同，**两者不能相加**）、
含 5 字节帧头（长度前缀 + 类型）、压缩生效时即压缩后的值、
**不含** TCP/IP 头 / KCP 分片与重传 / AEAD 的 nonce+tag。

**只算一项就够时，用这个判断要不要自己做更细的埋点**：出站字节 ÷ 采样秒数 ÷ 链路容量 = 出口利用率。
要按消息类型拆，就在采集端用 `onOutboundFrame` 的 `msgType`（只有类型没有字节）与这里的总量配合，
或者自己实现一个带标签的版本 —— 引擎侧的接口刻意只给总量（热路径上不加 map 查找）。

约束（这些方法在热路径上被调用）：实现里不要阻塞、不要抛异常、不要拼接字符串；
线程由引擎侧决定（Netty EventLoop / 会话调度线程），实现必须线程安全。
业务耗时**不在** `onRequestHandled` 里（异步处理器只把任务入队就返回），请在业务侧自行埋点。

### 可运行样例：`RateLoggingMetrics`（在 `engine-demo`）

不想从零写实现时，直接抄 `com.zyd.game.engine.demo.metrics.RateLoggingMetrics`：
回调里只做 `AtomicLong` 累加（零分配、不拼串、不抛异常），秒级速率与压缩比交给一个独立
daemon 线程（`engine-metrics-rate`）打印。**它不自行注册**，注册由启动参数决定 —— 默认关闭时
引擎侧仍是 `NOOP`，热路径上没有计数器、探针与分支判断，基线与未接监控时逐字节可比。

```bash
# 命令与 §2「路径 B」完全相同，只是多一个 --metrics；不带它 = 不注册（默认零开销）
java -Dcom.zyd.game.engine.configPath=/path/to/config \
     -Dcom.zyd.game.engine.workspaceConfigPath=/path/to/config/workspace.yaml \
     -Dcom.zyd.game.engine.protoDescSetPath=/path/to/config/proto \
     -Dcom.zyd.game.engine.protoMappingPath=/path/to/config/proto \
     -cp "target/classes;$(Get-Content cp.txt -Raw)" \
     com.zyd.game.engine.demo.RunEngine --metrics --seconds=30
```

启动时会多打一行 `[RunEngine] 指标：已注册 RateLoggingMetrics（...）` —— 它回答
「这次到底注册没注册」；没有这一行就说明指标没生效，别去日志里找 `[metrics]`。

`--metrics` 打出三行，分别回答三个问题：

| 行 | 读数 | 回答的问题 |
|---|---|---|
| 出口 | `out=... B/s` | 出口利用率（`onOutboundBytes` 口径，见上） |
| 压缩 | `ok=... fail=...` 与 `压缩比=...` | 压缩有没有效果、压缩帧有没有被拒 |
| 灰度 | `明文 CmdPb=...` 与 `背压拒绝=...` | 客户端升级到哪一步、吞吐有没有被额度钉死 |

压缩比 = 窗口内明文 ÷ 压缩后字节，只算成功解压的帧（`ok=false` 没有可信的明文长度）。
**窗口内一帧压缩帧都没有时打 `n/a` 而不是 `0.00x`** ——「没有压缩帧」与「压缩没效果」是两件事
（后者会打 `1.00x`），混写会让人去查一个不存在的问题。

换成自己的实现时，保留「回调只累加 + 另起线程格式化」这个分层即可；导出到 Prometheus、
按 `msgType` 拆标签、耗时直方图都是采集端的事，引擎侧不提供（接口刻意只给总量）。