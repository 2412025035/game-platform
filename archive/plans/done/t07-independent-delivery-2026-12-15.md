# T07 / DEP03：独立构建、JPMS 可行性与发行许可核对（2026-12-15）

> 本轮是 T07 的核对与三项修正，不是 T07 全部收口。已执行的部分都写了命令与真实退出码；
> 未执行的部分写「未验证」，不以推断代替。

## 1. 独立构建（通过）

在 `C:\Users\dell\AppData\Local\Temp\t07-build\game-platform`（只复制源码，**没有** `server/` 目录、没有 `target/`），
用一份不含 `com.zyd` 自有构件的独立本地仓库（`...\t07-repo`，其余依赖从现有离线仓库复制），执行：

```powershell
mvn -o -B '-Dmaven.repo.local=C:\Users\dell\AppData\Local\Temp\t07-repo' '-Dmaven.test.failure.ignore=true' install
```

结果：**BUILD SUCCESS，25 个 reactor 项目**（含 `tools` 下的 `config-export` / `sql-console` / `proto-gen`、
`crossserver`、`gm`、`loginserver`、`paymentserver` 与 `windowbench` 发行包）。这证明：
没有 `server/` 源码、没有私有构件缓存时，整棵聚合仍可构建与打包。

测试结论：`mainserver` 的 `StorageModeCoverageTest.everySchemaTableIsRegisteredAndViceVersa` 失败，
原因是 `db/schema/13-platform_gm.schema.sql` 里的 `gm_approval_rule` / `gm_item_approval` 两张表
没有在 `misc` 的 `PlatformWriteModes` 登记。该失败**不是本轮依赖清理引起的**：在正常工作区单独运行同一用例
（`mvn -o -B -pl mainserver -am test '-Dtest=StorageModeCoverageTest' ...`）同样失败，改动前即如此。
处理建议：为两张表补登记（`gm_item_approval` 只增不改 → `APPEND_ONLY`；`gm_approval_rule` 是
「整表删除 + 重插」的运营规则 → `IMMEDIATE`），并同步 `keyTablesKeepTheirIntendedMode` 的期望表。
本轮未改这两处登记（属于 GM 模块的写模式声明，不在 T07 的依赖/许可范围内）。

## 2. JPMS 可行性（结论：mainserver 暂不可模块化，阻塞具体）

用真实 jar 与 jdeps 检查（JDK 25）：

- `mainserver` 目前没有 `module-info.java`；11 个自有模块有，`mainserver` / `gm` / `crossserver` /
  `server-rpc` / `rpc-core` / `loginserver` / `paymentserver` / `ops-toolkit` 没有。
- jdeps（带反应堆 `target/classes` 作 classpath）显示 `mainserver` 只依赖 JDK 的
  `java.base` / `java.net.http` / `java.sql` / `java.xml`，以及自有模块、Netty、gRPC、protobuf、
  log4j、HikariCP、Jedis、commons-cli。
- **具体阻塞**：
  1. **split package**：`commons-logging-1.2`（经 `commons-beanutils` 编译依赖）与
     `jcl-over-slf4j-2.0.7`（经 `waffle-jna` 运行期传递）同时提供 `org.apache.commons.logging` 与
     `org.apache.commons.logging.impl`。两者同时在模块路径上是**启动期硬错误**（classpath 下只是谁先谁生效）。
     要模块化必须先排除其中一个（或让两者都留在 classpath）。
     **已解决（2026-12-15）**：`commons-beanutils` 已从工程中移除（`data-support` 的 `HikariPools`
     改为本模块内的反射 setter 写入），它带来的 `commons-logging` 随之消失；
     `gm` / `loginserver` / `paymentserver` 的 `commons-logging` 来自 `spring-core`
     （经多个 starter 传递），在这三个 pom 里直接声明 `spring-core` 并排除。
     父 pom 统一声明 `org.slf4j:jcl-over-slf4j`（版本由 `dependencyManagement` 钉为 `${slf4j.version}`，
     与 slf4j-api 同步升级）提供同一套 JCL API（转到 SLF4J）。
     验证：`mvn -o -B org.apache.maven.plugins:maven-dependency-plugin:3.7.0:tree -Dincludes=commons-logging`
     在 25 个模块中已无输出；`data-support`（46 个用例，1 跳过）与三个 Spring Boot 模块的测试均通过。
     enforcer 的 `bannedDependencies` 与 `dependencyConvergence` 两条规则都已在父 pom 启用
     （`maven-enforcer-plugin` 3.5.0），`mvn -o validate` 25 个模块全部通过。
     为满足 convergence，在父 pom `dependencyManagement` 钉传递依赖版本（2026-12-15 时为四个：
     commons-io 2.18.0、commons-codec 1.18.0、error_prone_annotations 2.50.0、checker-qual 3.32.0；
     **2026-12-25 更新**：commons-io 2.22.0、commons-codec 1.23.0、error_prone_annotations 2.52.0，
     checker-qual 已随 waffle-jna 退出而删除，最新清单以 `THIRD-PARTY-LICENSES.md` 为准）。
     回归：`mvn -o -DskipTests package` 全 reactor 成功；
     `-pl tools/config-export,rpc-core,windowbench -am test` 通过（windowbench 323 个用例，10 跳过）。
  2. **大量自动模块**：gRPC 全家、Guava、Jedis、commons-cli、dom4j、protobuf（`-util`）等都没有
     `module-info`，只能做自动模块；自动模块没有 exports/opens 控制，JPMS 的封装收益大打折扣。
  3. **反射**：扩展由 `ExtensionManager.createExtensionInstance` 用
     `getDeclaredConstructor(int.class)` 实例化；`LocalEventBus` 对 `@Subscribe` 方法
     `setAccessible(true)`；`TextIdRegister` 读私有静态字段。模块化后需要对应的 `opens`，
     且这些包的所有者（mainserver 自己）必须显式列出。
- 结论：**能做的话需要先排除 commons-logging、补齐 opens，并接受一堆自动模块**；
  当前收益不足，先记录阻塞，不盲目全导出。判据是上面三条，而不是「JPMS 很麻烦」。

## 3. 依赖声明清理（已改）

用 `mainserver` 的类路径 + `jdeps -verbose:package` 核对每个直接声明的依赖：

| 模块 | 改动 | 依据 |
|---|---|---|
| `mainserver` | 删除直接声明的 `redis.clients:jedis` | 主源码与测试源码都没有 `redis.clients` 的 import；真正直接 `new Jedis` 的探针 `ResourceDbProbe` 在 `ops-toolkit`。Redis 能力经 `data-support` 的 `com.zyd.game.redis` 使用 |
| `ops-toolkit` | 新增 `redis.clients:jedis` | `ResourceDbProbe.java:188` 直接 `new redis.clients.jedis.Jedis(...)`；此前靠 `mainserver` 传递带进来 |

验证：`mvn -o -B -q -pl mainserver,ops-toolkit -am -DskipTests compile` 退出码 0。

仍然有效、未改的声明：`mainserver` 的 `HikariCP`（`DbManager` 等直接用 `HikariDataSource`）、
`commons-cli`（`AdminHandler_CommandLine`）、`log4j-core`（`Log4jLevelSetter`）、
`data-support`（`ConfigCaches` / `DbManager` / redis 包直接用）、`misc` / `config-tables` /
`server-rpc` / `engine` / `engine-api` / `actor-virtual`（均有直接 import）。

## 4. 发行许可清单核对（部分完成；以下为 2026-12-15 快照，最新见 `THIRD-PARTY-LICENSES.md`）

`mainserver` 的运行期闭包共 67 个构件（`mvn dependency:list -DincludeScope=runtime` 输出到
`mainserver/target/runtime-deps.txt`），逐个查 `pom.xml` 的 `<licenses>`（沿 parent 链解析）：

- **全部有明确声明**，没有「无许可证」的构件；
- 分布：Apache-2.0（Netty / gRPC / log4j / Guava / HikariCP / commons-* / protobuf 的同类依赖最多）、
  MIT（SLF4J、Jedis、checker-qual、animal-sniffer、waffle-jna）、BSD-3-Clause（protobuf-java / -util）、
  LGPL-2.1（`mariadb-java-client`；`jna` 是 LGPL-2.1-or-later / Apache-2.0 双选）、
  Public Domain（`org.json`）、Plexus（`dom4j`，实际是 BSD 风格）。
- **需要人工确认的两条**：
  1. `mariadb-java-client`（LGPL-2.1）作为 runtime 驱动随发行包分发 —— 项目已有说明（`mainserver/pom.xml`、
     `THIRD-PARTY-LICENSES.md`），但 LGPL 的再分发条件（提供源码/替换方式）应在发布前由合规负责人确认；
  2. `net.java.dev.jna` 声明双许可，实际使用按 Apache-2.0 选择即可，但需在清单里写明选择。
- **Jar 内缺少 LICENSE 条目的构件**（如 Netty、gRPC、Guava、protobuf、Jedis、HikariCP、dom4j）：
  Apache-2.0 / MIT / BSD 都要求在副本中保留许可文本，所以发行包必须自带这些许可全文，
  不能依赖 jar 内条目。目前 `THIRD-PARTY-LICENSES.md` 只登记了**以源码形式纳入**的第三方代码
  （KCP / Jedis 源码说明 / Vue / Luban），**没有**二进制依赖的许可汇总。
- `mainserver` 的 jar 里没有 `META-INF/LICENSE` 等条目（只复制到了 `gm` / `gm-web` / `loginserver` /
  `paymentserver`）。若 `mainserver` 的 jar 会被单独分发，需要按父 pom 第 822 行的约定补 copy-resources。
  **2026-12-26 已补齐**，见 §7.1。

## 5. 资源显式化

- `windowbench` 的 `dist` profile 默认从 `../../server/pjc5-mainserver/target/generated-sources/...`
  取 proto 产物（`windowbench/pom.xml:355-356`）。在只有 `game-platform/` 的检出里必须用
  `-DprotoDescSetDirectory=` / `-DprotoMappingDirectory=` 显式覆盖；assembly 对不存在的目录静默跳过，
  所以这是「显式提供资源」的既有机制，未改动。
- 其余模块的协议资源、配置与工作目录本轮未发现新的隐式依赖。

## 6. 未完成 / 下一步

1. ~~补 `gm_approval_rule` / `gm_item_approval` 的写模式登记~~（**已完成 2026-12-15**：`gm_approval_rule` = `IMMEDIATE`，
   `gm_item_approval` = `APPEND_ONLY`，并在 `StorageModeCoverageTest.keyTablesKeepTheirIntendedMode` 加期望；
   `StorageModeCoverageTest` 4 个用例通过）；
2. ~~决定是否排除 `commons-logging`~~（**已完成**：移除 `commons-beanutils`（改用 HikariPools 内的反射 setter），
   `gm` / `loginserver` / `paymentserver` 直接声明 `spring-core` 并排除 `commons-logging`；
   见 §2 与 `THIRD-PARTY-LICENSES.md` §5.3）；
3. ~~为二进制依赖生成完整的发行许可清单~~（**已完成**：`THIRD-PARTY-LICENSES.md` §5，133 个运行期构件逐条列出，
   含分布与需人工确认的条目）；
4. ~~`mainserver` jar 若单独分发，补 `META-INF` 许可副本~~（**已完成 2026-12-26**：`mainserver/pom.xml` 增加
   `copy-license-notices`，jar 的 `META-INF/` 含 `LICENSE` / `NOTICE` / `THIRD-PARTY-LICENSES.md` /
   `COMMERCIAL-LICENSE.md`）；
5. ~~T07 的最终验收（发行目录能按文档启动/停止/诊断）仍属于后续工作~~（**已完成 2026-12-26**：见 §7）。

## 7. 最终发行验收（2026-12-26，通过）

证据目录：`platform-results/2026-12-26_t07-release-acceptance/`（含 README、全部命令日志、探针 JSON 与部署目录）。

### 7.1 发行包与布局

- `mainserver/pom.xml` 新增 `dist` assembly（描述符 `mainserver/src/main/assembly/assembly.xml`）：
  `mvn -B -o -pl mainserver -am -DskipTests package` 退出码 0，产出
  `mainserver/target/mainserver-1.0.0-dist/{mainserver/, .tar.gz, .zip}`。
  布局：`bin/`（classes）、`lib/`（74 个运行期 jar）、`config/`（随包默认配置与 log4j2）、
  `proto/proto_desc_set`（`*.ds`）、`proto/proto_mapping`（`*.xml`）、`mainserver.bat|.sh`、
  许可四个文件。最终 zip（全聚合构建后）：24,465,581 字节，
  SHA-256 `4150C43E77BA9F7F7B5AED97EAEDAC800EBD3B7421CE997A359F6670CBE11F65`。
- 全聚合复跑：`mvn -B -DskipTests package` BUILD SUCCESS（29 个 reactor，6 分 26 秒；本机离线仓库缺
  `poi-ooxml:6.0.1`，该次在线补齐，`04-full-aggregate-package.log`）。
- `mainserver-1.0.0.jar` 已核对含 `META-INF/LICENSE`、`META-INF/NOTICE`、
  `META-INF/THIRD-PARTY-LICENSES.md`、`META-INF/COMMERCIAL-LICENSE.md`。
- 随包默认 `msConfig.xml` 仍为 `EnableBackdoor=false`；验收只在从 zip 解压出的部署目录临时改为 `true` 以跑 `0_0` 测试登录。
- 依赖/许可核对：`THIRD-PARTY-LICENSES.md` §5.5 当前 118 个运行期构件（2026-12-26 全工程异步日志改造后）；
  发行包 `lib/` 不含 `commons-logging` / `commons-beanutils` / `jna`。
  `gm`/`loginserver`/`paymentserver` 已排除 `spring-boot-starter-logging`，改用 `spring-boot-starter-log4j2` +
  `com.lmax:disruptor:4.0.0`；`mainserver` / `engine-demo` / `ops-toolkit` 同样加入 `com.lmax:disruptor:4.0.0`；
  上述运行期模块均通过 `log4j2.component.properties` 开启 `AsyncLoggerContextSelector`（`windowbench` 原本即
  `AsyncAppender(blocking=false)`）。探针实测三个新改模块与三个 Boot 模块均为 `AsyncLoggerContext`。
  `logback` 退出运行期闭包；`jakarta.annotation-api` 仍按 **EPL-2.0** 再分发（`EPL-2.0.txt` 随三个 Boot
  模块的 jar `META-INF/` 与部署包根附带），`jna` 已随 MariaDB 3.5.11 退出；
  `mariadb-java-client` 已按 **LGPL-2.1-or-later 方案 A 补齐开发侧合规**：根目录新增 `LGPL-2.1.txt`、
  `THIRD-PARTY-SOURCES.md`、`third-party-sources/mariadb-java-client-3.5.11-sources.jar`，并随
  `mainserver`/`gm`/`loginserver`/`paymentserver`/`crossserver`/`windowbench`/`tools/sql-console` 发行包与
  相关 jar `META-INF/` 附带；最终法务签认按发布流程完成，不再缺开发侧材料。

> **2026-12-26 后续（全工程异步日志改造 + LGPL 合规补齐）**：`mainserver` 发行包已重新生成，
> `mainserver/target/mainserver-1.0.0-dist.zip` 为 25,076,461 字节、SHA-256
> `727E519E7FA4C2B84188C1625695B1A2B67420D12AF262DE581091524E049A89`；`lib/` 变为 75 个 jar
> = 14 个自有模块 + 61 个第三方（新增 `disruptor-4.0.0.jar`），`bin/` 新增 `log4j2.component.properties`，
> 根目录新增 LGPL 全文、源码说明与 3.5.11 源码包。
> 本次已复跑全聚合 `-DskipTests package`、`LogConfigChannelsTest`（6/6）、`LoggingBindingTest`（3/3）、
> 异步上下文探针，以及新 zip 的实际部署主链路：五条启动判据全中、0 ERROR、`0_0` 登录 `userId=180006001`、
> `print_info` 正常、受控 `shutdown` 后 `基础设施销毁完成` / `shutdown over!` 且端口释放（证据
> `34-async-smoke.stdout.log`、`35-async-probe-login-info.json`、`36-async-shutdown.json`）。
> **§7.2–§7.5 中完整的三类启动失败场景实测仍对应异步改造前的 zip（`4150C43E…`），发布前按需复跑。**

### 7.2 启动 / 探针 / 停止（从解压后的实际发行目录）

- 扩展顺序守卫：`mvn -B -o -pl mainserver -am -Dtest=ServerLauncherEngineConfigTest -Dsurefire.failIfNoSpecifiedTests=false test`
  退出码 0。
- 启动判据全中且无 ERROR：`区服加载完成 ... [18]`、`基础设施初始化完成`、`user 端口已安装`、
  `管理通道已就绪，共 16 条命令`、`listening on ...:60201`、`running=true`。
- 真实登录探针：`0_0` 回 `resultConst=1 / resultMsg=success / userId=180005001`。
- 管理探针：`print_info` 回 `resultCode=1`，含 `userOnlineCount:1`。
- 受控关服：`shutdown` 回 `resultCode=1`；进程 `EXIT_CODE=0`；60201/60210 关闭；日志按逆序出现
  `PeerService` → … → `RedisProvider` → `DbConfigInit` → `ConfigTablesInitial` →
  `InfrastructureBootstrap 销毁 资源库` → `基础设施销毁完成` → `shutdown over`；无残留 java 进程，无需手工 kill。

### 7.3 启动失败诊断（三类都退出码 1、无残留进程）

| 场景 | 复现方式 | 日志判据 | 退出码 |
|---|---|---|---|
| 缺 JDBC 驱动 | 移走 `lib/mariadb-java-client-3.5.11.jar` | 指名缺驱动；`基础设施销毁完成`；`running=false` | 1 |
| 错误数据库配置 | `Resource_URL` 端口改为 3399 | 带 `127.0.0.1:3399` 连接拒绝与 SQL；`基础设施销毁完成`；`running=false` | 1 |
| 端口占用 | 先占用 `0.0.0.0:60201` | `绑定 /0.0.0.0:60201 失败` + 排查命令；`基础设施销毁完成`；`running=false` | 1 |

### 7.4 验收中修正（均已回归）

1. `extension.yaml`：`RoomExtension` 原先排在 `PeerExtension` 之后，启动即报 `peer service already started`，
   跨服房间下行操作未登记。现已调到 `PeerExtension` 之前（`DoudizhuExtension` 仍在其后），并同步
   `ServerLauncherEngineConfigTest` 的期望顺序。
2. `ServerLauncher.main`：引擎启动失败时 `isRunning=false`，原先仍以 0 退出；现改为 `System.exit(1)`
   （`launch()` 供同进程探针使用的语义不变），三类失败实测均为退出码 1。
3. `PeerMailSendOperation` 类级 javadoc 的不合法 `@return` / `@throws` 阻塞默认 `mvn package`；
   已改为普通段落，默认生命周期恢复通过。
4. 本机资源库 `userlog` 的 `availableIdRanges` 还是旧值 `1-999999`（overlay 漂移），导致登录时
   `UserLogWriter` 报分片键不在区段；重新应用 `db/schema/92-resource.local-overlay.sql` 后为 `1-999999999`，
   登录/登出日志写入不再报 ERROR（环境数据修正，不改代码）。

### 7.5 局限与未验证

- `0_0` 测试登录依赖 `EnableBackdoor=true`（仅验收部署配置打开）；正常客户端 `0_1` 登录需登录网关与 Redis 票据，
  属于登录网关专项，不在本次 mainserver 发行目录验收范围。
- Windows 启动日志有 Netty native `epoll` 回退 NIO 的 INFO（功能正常）；原生 Linux/epoll 性能验证留给 T08。
- 全聚合默认打包已复跑成功（29 个 reactor / `-DskipTests`）；本轮未重跑全量测试，已跑与本次改动直接相关的
  扩展顺序守卫测试（`ServerLauncherEngineConfigTest`）。
