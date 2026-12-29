# 使用手册 §1–§2：三条上手路径、起一个引擎

> **来源（2026-12-29 重组）**：原 `docs/reference/user-guide.md` §1–§2，正文原样迁移，小节号沿用。
> 入口与目录见 `docs/reference/user-guide.md`。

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
