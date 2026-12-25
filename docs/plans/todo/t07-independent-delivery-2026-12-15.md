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
4. `mainserver` jar 若单独分发，补 `META-INF` 许可副本；
5. T07 的最终验收（发行目录能按文档启动/停止/诊断）仍属于后续工作。
