# 依赖版本收敛与升级规划（2026-12-24）

> 日期：2026-12-24。
> 状态：✅ 已完成（2026-12-25：阶段 A、B、A5 及 C1 gRPC 1.86.0、D1 POI 6.0.1 均已实施并验证）。
> 关联：`docs/plans/todo/platform-refactor-plan-11-dependency-upgrade.md`（DEP01–DEP03 治理原则）、
> `THIRD-PARTY-LICENSES.md`（当前运行期闭包清单）、`archive/history/plan-status.md`。

## 0. 一句话原则

**先消掉「同一个仓库两套版本」和年久失修的运行期库，再谈追新；每一批只动一个兼容组，行为变化必须单独验证，可一键回退。**

本文只规划下一轮依赖整理，不涉及业务规则、协议、表结构或 JDK/数据库/Redis 服务端版本变更。

## 0.1 实施进展（2026-12-25）

**阶段 A（P0）已完成**：

| 项 | 结果 |
|---|---|
| A1 Jedis | 根 pom `5.2.0 → 8.0.2`；全仓统一 8.0.2；`commons-pool2 2.13.1`、`gson 2.14.0`、`org.json 20260719`、`redis-authx-core 0.1.1-beta2`（MIT，已加入许可清单） |
| A2 Gson | 根 pom `2.8.9 → 2.14.0`；全仓统一 2.14.0（JPMS 模块名仍为 `com.google.gson`）；后续 C1 再统一到 **2.15.0** |
| A3 HikariCP | 根 pom `6.3.3 → 7.1.0`；全仓统一 7.1.0。发现 7.x `setDriverClassName` 会实例化并校验 `java.sql.Driver`：`HikariPoolsTest` 的替身由 `java.lang.String` 改为实现 `Driver` 的 `FakeDriver`，`HikariPools` 文档与根 pom 注释已记录 |
| A4 清理与统一 | 删除 `checker-qual:3.32.0` 死钉值；三个 Boot pom 补 `error_prone_annotations:2.50.0` 管理；全仓统一 2.50.0（Gson 声明 2.48.0 / Guava 声明 2.52.0，仅编译期注解）；后续 C1 再统一到 **2.52.0** |
| 验证 | `mvn -B -o install -DskipTests` 全 29 模块 BUILD SUCCESS；`mvn -B -o test -pl '!gm-web'` 28 模块 BUILD SUCCESS（`data-support` 47 条、2 条真 Redis 用例按缺省跳过）；OSV 对 Jedis/Gson/HikariCP/commons-pool2/error_prone_annotations/redis-authx-core 查询均为 0 |
| 许可清单 | `THIRD-PARTY-LICENSES.md` 更新为 119 个运行期构件（Apache-2.0 104、MIT 5；旧版 5 个重复版本行已删除） |
| B1 client | `vite 8.4.4 → 8.4.6`、`vue-tsc 3.4.3 → 3.4.4`（更新 `package-lock.json`）；`npm audit` 0、`npm test` 56/56、`typecheck` 与 `build` 成功（`client/dist` 随之重建） |
| B2 Vite 8 统一 | `gm-web/frontend` 与 `tools/config-export/frontend`：`vite 6.4.6 → 8.4.6`、`@vitejs/plugin-vue 5.2.4 → 6.1.2`；重建 `gm-web/dist`（同步了新提交的 `i18n.js`）与 `studio/`；两处 `npm audit` 0；`GmWebBundleTest` 4/4、`StudioBundleTest` 4/4、config-export 49 条通过；仅有 Rolldown 的 chunk > 500 kB 提示 |
| A5 版本一致性守卫 | 新增 `gm/src/test/java/com/zyd/game/gm/DependencyVersionAlignmentTest.java`：校验根 pom 的 Jedis/Gson/HikariCP/Guava/error_prone_annotations/grpc 基线与三个 Boot 模块的 Boot 父版本/Guava/Gson/error_prone/objenesis/jackson-bom/grpc-java 基线；`mvn -B -o -pl gm test -Dtest=DependencyVersionAlignmentTest` 2/2 通过 |
| C1 gRPC | `grpc.version 1.84.1 → 1.86.0`；Boot 4.2.1 BOM 原治理 1.84.1，三个 Boot pom 用 `<grpc-java.version>1.86.0</grpc-java.version>` 同步覆盖；Gson 2.14.0 → **2.15.0**、error_prone_annotations 2.50.0 → **2.52.0**（根与三个 Boot pom 同步管理）；受影响模块测试通过 |
| D1 POI | `poi.version 5.4.1 → 6.0.1`、`commons-io 2.18.0 → 2.22.0`；传递组 xmlbeans 5.4.1 / commons-compress 1.28.0 / commons-collections4 4.6.0 / animal-sniffer 1.28；`ParamSnapshotMain` 显式 `setUseCachedValuesForFormulaCells(false)` 保持升级前公式文本行为，`ParamSnapshotMainTest` 新增公式单元格回归；config-export 50 条通过（3 跳过） |

> 规划时最新补丁为 Vite 8.4.5；实施时 npm 最新为 **8.4.6**，三条前端统一到 8.4.6（Node 24.12 满足引擎要求 `^20.19.0 || >=22.12.0`）。

**遗留说明（已在 B2 解决）**：阶段 A 期间 `GmWebBundleTest` 因新提交的 `gm-web/frontend/src/i18n.js` 未重建 `dist` 而失败；B2 重建 `gm-web/dist` 后已恢复，全量回归结果见 B 证据目录。

**证据**：`platform-results/2026-12-25_dependency-consolidation/A/`、`.../B/`、`.../A5/` 与 `.../C-D/`。

## 1. 背景与已完成的前置基线（2026-12-24）

当天已完成一轮安全修复（已实施并验证，不在本文重复施工）：

| 依赖 | 处理结果 | 说明 |
|---|---|---|
| Spring Boot（`gm` / `loginserver` / `paymentserver`） | 4.2.0 → **4.2.1** | 治理出 Tomcat **11.0.30**、Spring 7.1.1、Security 7.2.1、Netty 4.2.22、Micrometer 1.18.1、logback 1.6.8 |
| `org.apache.tomcat.embed:tomcat-embed-core` | 11.0.27 → **11.0.30** | 覆盖 Apache 2026-12-15 批次全部 10 个 CVE（11.0.29 修 2 个，11.0.30 修 8 个） |
| `com.google.guava:guava` | 33.6.0-android → **33.8.0-android** | CVE-2026-102554；当前最新 |
| `org.apache.commons:commons-lang3` | 3.16.0 → **3.22.0** | 仅 `config-export` 经 POI/commons-compress 传递引入 |
| `commons-codec:commons-codec` | 1.18.0 → **1.23.0** | CVE-2026-119078、CVE-2026-124077 |
| `org.json:json` | 20240303 → **20260719** | CVE-2026-59171；与 Boot 模块统一 |
| `org.mariadb.jdbc:mariadb-java-client` | 3.4.1 → **3.5.11** | 9 条 GHSA；与 Boot 模块统一 |
| `tools.jackson.core:jackson-core / jackson-databind` | 3.1.9 → **3.1.10** | CVE-2026-142547 / 142546 / 150521（3.1.10 同线修复） |
| `org.objenesis:objenesis` | 3.3 → **3.6**（test） | CVE-2026-116486；来源 Mockito |
| `com.vaadin.external.google:android-json` | **排除**（test） | jsonassert 改用已有 `org.json:json 20260719` |
| 前端 Vue / Element Plus / Vite（`gm-web/frontend`、`tools/config-export/frontend`） | Vue **3.5.48**、Element Plus **2.14.10**、Vite **6.4.6**、plugin-vue **5.2.4** | 修复 5+5 条 npm 告警；重新构建两份产物；`client` 原本 0 告警 |
| vendored Vue（windowbench 报告） | 3.5.13 → **3.5.48** | 与 `package.json` 保持一致 |

**验证记录（2026-12-24）**：全模块 `mvn -B install -DskipTests` BUILD SUCCESS；受影响 9 个模块测试通过（含 `paymentserver` 真实 MySQL 用例）；`GmWebBundleTest` 4/4、`StudioBundleTest` 4/4、`HtmlReportTest` 9/9；三份前端 `npm audit` 均为 0。

## 2. 当前仍存在的问题（本轮要解决的）

> 2.1 的双版本与 2.2 的死配置已由阶段 A 于 2026-12-25 解决，2.3 的前端工具链差异已由阶段 B 解决；以下保留作为规划基线与前后对照。

### 2.1 同仓双版本的运行期依赖

根模块继承 `game-platform` 父 pom，`gm` / `loginserver` / `paymentserver` 继承 Boot 4.2.1 父 pom；两边治理源不同，导致以下构件在同一仓库内存在两个版本：

| 构件 | 根模块（game-platform 父 pom） | Boot 模块（Boot 4.2.1） | 目标 |
|---|---|---|---|
| `redis.clients:jedis` | **5.2.0** | **8.0.2** | 统一 **8.0.2**（与 Boot 对齐，不追 8.1.0） |
| `com.google.code.gson:gson` | **2.8.9** | **2.14.0** | 统一 **2.14.0** |
| `com.zaxxer:HikariCP` | **6.3.3** | **7.1.0** | 统一 **7.1.0** |
| `org.apache.commons:commons-pool2` | **2.12.0**（Jedis 5.2.0 带） | **2.13.1** | 随 Jedis 升级自动统一 **2.13.1** |
| `com.google.errorprone:error_prone_annotations` | 同仓并存 2.48.0 / 2.50.0（跨模块） | — | 统一到 **2.50.0**（或评估后 2.54.0；仅注解，无运行期行为） |

> 说明：`jedis 5.2.0` 由 `data-support` 编译，Boot 模块运行时却加载 `8.0.2`；目前测试能通过，但属于未被显式声明的跨大版本混搭，必须收敛。Boot 模块没有继承根 pom 的 `dependencyConvergence`，也是双版本长期存在的结构性原因。

### 2.2 死配置与漂移

- `pom.xml` 仍管理 `org.checkerframework:checker-qual:3.32.0`，但 `waffle-jna` 已随 MariaDB 3.5.11 退出，当前闭包无任何消费方，属于误导性死配置。
- Boot 模块与根模块对同一依赖的版本治理没有自动守卫，容易再次漂移（可选：新增版本一致性校验，见 §5 A5）。

### 2.3 前端工具链不统一

| 前端 | Vite | `@vitejs/plugin-vue` | 备注 |
|---|---|---|---|
| `client` | `^8.4.4`（lock 8.4.4，可到 8.4.5） | `^6.0.1` | 另可补 `vue-tsc 3.4.4`（当前 3.4.3） |
| `gm-web/frontend` | **6.4.6** | **5.2.4** | Boot 场景，构建期工具 |
| `tools/config-export/frontend` | **6.4.6** | **5.2.4** | 构建期工具 |

Vite 8 要求 Node `^20.19.0 || >=22.12.0`；本机 Node 24.12 满足。两份前端配置均显式 `build.target: "es2020"`，升 Vite 不改变浏览器目标。

## 3. 目标与非目标

### 3.1 目标

1. 消除同仓双版本：同一 `groupId:artifactId` 在全部模块只保留一个运行期版本。
2. 清掉最老的运行期依赖（`gson 2.8.9`、`jedis 5.2.0`、`HikariCP 6.3.3`），并让 Boot 与根模块治理口径一致。
3. 前端工具链对齐（`client` 补丁 + 两份 Boot 前端评估升 Vite 8）。
4. 每次升级都有：官方依据、影响模块、行为变化说明、可复现验证命令、回退方式。
5. 同步更新 `THIRD-PARTY-LICENSES.md`（运行期清单、版本与许可数量）。

### 3.2 非目标（本轮明确不做）

- 不追 alpha / beta / RC：Netty 5.0.0.Alpha2、SLF4J 2.1.0-alpha1、log4j 3.0.0-beta3、protobuf 5.38.0-RC1 均不升级。
- 不做大版本迁移：MariaDB Connector/J **4.0.0**（Boot 4.2.1 仍治理 3.5.11）、POI **6.0.1**（单独立项评估）、TypeScript **7.1.2**、Vitest **5.1.2**、JUnit 4 → 5/6。
- 不强制跨 minor 追 Jackson **3.3.1**：保持 3.1.10 安全补丁线，等待 Boot 升级时跟随。
- 不改 JDK 目标、不修改业务协议/线格式/数据表/默认业务行为、不改 JDBC 驱动由部署方自备的策略。
- 不为了“版本新”引入新第三方库或替换现有库。
- 不将 Web 前端的 Vite 升级与后端依赖升级混在同一提交。

## 4. 分批实施计划

> 原则：按“兼容组”小批施工；每批独立编译、测试、生成证据、可回滚。禁止为了通过构建而同时塞两份运行库、关闭测试或放宽断言。

### 阶段 A（P0，✅ 已完成 2026-12-25）：运行期依赖版本收敛

#### A1. Jedis 5.2.0 → 8.0.2（根 pom）

- **变更点**：`pom.xml` 的 `<jedis.version>` `5.2.0 → 8.0.2`；`commons-pool2` 随之统一为 `2.13.1`；`data-support` 的 `module-info` 仍要求 `redis.clients.jedis`（需确认 8.0.2 manifest 的模块名不变）。
- **理由**：Boot 模块已运行 8.0.2，统一后消除跨 3 个大版本的混搭；5.2.0 已多年未随主线演进。
- **影响模块**：`data-support`（编译与运行）、`server-rpc`、`loginserver`、`mainserver`、`gm`、`paymentserver` 及所有依赖 `data-support` 的模块。
- **风险/行为变化**：Jedis 8 API 与超时/连接池默认值、`redis-authx-core 0.1.1-beta2` 进入根闭包；`DefaultJedisClientConfig` / `JedisPool` / `JedisPoolConfig` 需按 8.0.2 重新确认。
- **验证**：`data-support` 的 `JedisRedisNodeTest`（本机 RESP 替身，默认路径）与 `-Dplatform.redis.endpoint=host:port` 真 Redis 回归；`server-rpc` 循环测试；`loginserver`/`mainserver` 的 Redis 相关用例（会话、风控、匹配队列等）。
- **回退**：恢复 `<jedis.version>5.2.0</jedis.version>`（及 `commons-pool2` 2.12.0 原状），重新 `mvn install`。
- **交付物**：`pom.xml` 修改；`THIRD-PARTY-LICENSES.md` §2 与 §5.5 去掉 5.2.0 行、更新 `commons-pool2` 版本；证据目录记录新旧依赖树。

#### A2. Gson 2.8.9 → 2.14.0（根 pom）

- **变更点**：`pom.xml` 的 `com.google.code.gson:gson` 管理版本 `2.8.9 → 2.14.0`（可直接写属性 `<gson.version>`，减少散落）。
- **理由**：2.8.9 是全仓最老的运行期依赖之一；Boot 模块经 Boot BOM 已是 2.14.0，统一后避免同一份 `protobuf-java-util` 在不同模块解析出两版。
- **影响模块**：`config-tables`、`engine`、`engine-demo`、`gm`（`AssetReleaseStore`/`TableFileParser` 等 `JsonParser.parseString` 调用）及 `protobuf-support`（经 `protobuf-java-util`）。
- **风险/行为变化**：2.x 内 `JsonParser` API 兼容；需确认 JSON 数字/严格模式/序列化默认值在配置快照、协议 JSON 线上与字节向量用例中完全一致。`engine` 的 `module-info` 仍 `requires com.google.gson;`（2.8.6 起即显式模块名）。
- **验证**：`config-tables`、`engine`、`gm` 全量或相关测试；`protobuf-support` 的 JSON 用例；`CmdPbWireFormatTest` 等字节向量守卫。
- **回退**：恢复 2.8.9，重新构建。
- **交付物**：`pom.xml` 修改；`THIRD-PARTY-LICENSES.md` 去掉 `gson:2.8.9` 行。

#### A3. HikariCP 6.3.3 → 7.1.0（根 pom）

- **变更点**：`pom.xml` 的 `<hikaricp.version>` `6.3.3 → 7.1.0`。
- **理由**：Boot 4.2.1 管理与最新稳定版均为 7.1.0；统一后连接池行为在全部进程中一致。
- **影响模块**：`data-support`（`HikariPools`）、`mainserver`、`misc`、`ops-toolkit`、`tools/sql-console` 等通过 `data-support` 建池的模块。
- **风险/行为变化**：配置属性解析、连接初始化/超时/关闭生命周期；需确认 `HikariPools` 使用的反射 setter 仍覆盖 7.1.0 实际字段。
- **验证**：`data-support` 全量（`HikariPoolsTest`）；具备真实 MySQL 的 `Jdbc*DbTest`（paymentserver 已在本机跑通，mainserver 视环境）；进程启动/关闭冒烟。
- **回退**：恢复 6.3.3。
- **交付物**：`pom.xml` 与 `THIRD-PARTY-LICENSES.md`（去掉 6.3.3 行）。

#### A4. 死配置与版本守卫（低风险收尾）

- 删除 `pom.xml` 中已无消费方的 `org.checkerframework:checker-qual:3.32.0` 管理项及旧注释；更新 `error_prone_annotations` 注释与钉值（Boot 模块与根模块统一到 2.50.0；若要追最新标注版 2.54.0，单独说明）。
- **验证**：`mvn -B install -DskipTests` 与全聚合测试；`mvn dependency:tree` 确认 `checker-qual` 不再出现、`error_prone_annotations` 每模块只剩一版。

#### A5. （可选）跨模块版本一致性守卫

- 现有 `GmVersionAlignmentTest` / `PayVersionAlignmentTest` 只守自有模块版本；可再补一个轻量测试/构建检查，校验 Boot 模块与根模块的同一第三方构件版本一致（或至少把 `jedis/gson/HikariCP/guava/jackson` 纳入）。
- 不在本批次强行加 `maven-enforcer-plugin` 到 Boot 模块（可能引入大量无关失败），先以独立测试或脚本落地。

**阶段 A 总体验收**：
- `mvn -B install -DskipTests` 全模块成功；`mvn -B test` 全聚合成功（或至少受影响模块 + 全量聚合在本机可跑时跑全量）；
- `mvn dependency:tree` 中 `jedis`、`gson`、`HikariCP`、`commons-pool2` 各只有一个版本；
- 真 Redis / 真 MySQL 用例（环境允许时）通过，跳过项写明原因；
- 重新生成 `target/runtime-deps.txt`，`THIRD-PARTY-LICENSES.md` §5.2 数量与 §5.5 行数同步；
- 证据目录：`platform-results/2026-12-24_dependency-consolidation/A*/`（命令、日志、依赖树、测试摘要）。

### 阶段 B（P1，建议随后执行）：前端工具链

#### B1. `client` 补丁更新（不改代码，✅ 已完成 2026-12-25）

- `npm update`：`vite 8.4.4 → 8.4.6`（规划时 8.4.5，实施时最新补丁 8.4.6）、`vue-tsc 3.4.3 → 3.4.4`（均在现有 `^` 范围）；提交 `package-lock.json`。
- **不**升级 `typescript 5.9.3 → 7.1.2`（大版本）与 `vitest 4.1.12 → 5.1.2`（大版本），留作独立工具链评估。
- **验证**：`npm test`（vitest）、`npx vue-tsc --noEmit`、`npm run build`；如需发版再跑 `npm run release` 并核对 `h5-dist/` 影响范围（本批次默认不重建 `h5-dist`）。
- **回退**：恢复 lockfile。

#### B2. `gm-web/frontend` 与 `tools/config-export/frontend` 统一到 Vite 8（✅ 已完成 2026-12-25）

- **变更**：两个 `package.json` 的 `vite 6.4.6 → 8.4.6`（规划时 8.4.5，实施时最新补丁 8.4.6）、`@vitejs/plugin-vue 5.2.4 → 6.1.2`；`npm install` 更新 lockfile；`npm run build` 重建 `gm-web/dist/` 与 `tools/config-export/src/main/resources/studio/`。
- **理由**：与 `client` 统一工具链，减少三套 Vite 配置的长期维护成本；纯构建期，无运行期库语义变化（两处配置均显式 `target: es2020`）。
- **前置条件**：开发/构建机 Node 满足 Vite 8 要求（`^20.19.0 || >=22.12.0`）；部署机不装 node，不受影响。
- **风险**：产物哈希/文件名、CSS/JS 压缩结果与 `build-info.json` 变化；必须整目录替换产物，禁止新旧文件混用。
- **验证**：两个前端 `npm audit`（0）、`npm run build`；`GmWebBundleTest` 4 条、`StudioBundleTest` 4 条、`HtmlReportTest` 9 条；GM 管理端与 config-studio 关键页面人工冒烟（表格/筛选/弹窗/上传/日期选择/登录）。
- **回退**：恢复两个 `package.json`/`package-lock.json` 与旧 `dist`/`studio` 目录（或重新用旧版本构建）。
- **交付物**：manifest、lockfile、重建产物、bundle 守卫结果。

### 阶段 C（P2，✅ 已完成 2026-12-25）：gRPC 1.84.1 → 1.86.0

- 已核对 gRPC 1.86.0 发布说明、对 Netty / protobuf 的最低版本要求与 `grpc-netty` 绑定关系；实际解析 netty 4.2.22.Final（高于要求的 4.2.17.Final）、protobuf 4.36.2。
- 仅 `rpc-core` / `server-rpc` / 依赖 RPC 的模块受影响；已验证 `rpc-core`、`server-rpc`、`windowbench`、`crossserver`、`mainserver`、`gm`、`loginserver`、`paymentserver` 测试与全聚合构建。
- 实际做法见 §7.1（含 Boot 模块 `grpc-java.version` 覆盖、Gson 2.15.0 / error_prone 2.52.0 统一）。

### 阶段 D（P2，✅ 已完成 2026-12-25）：POI 6.0.1 与传递组

- 仅 `tools/config-export` 使用 POI。已升级到 **POI 6.0.1**，实际传递组：`commons-io 2.18.0 → 2.22.0`、`commons-compress 1.27.1 → 1.28.0`、`commons-collections4 4.4 → 4.6.0`、`xmlbeans 5.3.0 → 5.4.1`（POI 6 不再传递 dom4j；engine 等模块自己的 dom4j 2.1.4 保留）。
- 已核对本仓实际使用的 xlsx 读写 API，并为 `DataFormatter` 公式行为变化加 `setUseCachedValuesForFormulaCells(false)` 与回归用例；`config-export` 50 条用例通过（`ParamSnapshotMainTest` 6 条、`StudioBundleTest` 4 条、`ConfigArtifactsUpToDateTest` 按缺省跳过 1 条）。

### 明确暂缓清单

| 构件 / 升级 | 暂缓理由 | 触发条件 |
|---|---|---|
| MariaDB Connector/J 3.5.11 → 4.0.0 | 大版本；Boot 4.2.1 仍治理 3.5.11 | Boot 升级到管理 4.x 后跟随 |
| Jackson 3.1.10 → 3.3.1 | 3.1.10 已含当前全部安全修复；跨 minor 需等 Boot 验证 | Boot 升级 Jackson BOM |
| netty 5.0.0.Alpha2 / SLF4J 2.1.0-alpha1 / log4j 3.0.0-beta3 / protobuf 5.38.0-RC1 | alpha/beta/RC，不上生产 | 正式 GA 且解决自身兼容问题 |
| `org.json:json` 20260719 → 20261213 | 已是修复版，项目只经 Jedis RedisJSON 间接使用（未用） | 下次触及 Jedis 或安全公告 |
| TypeScript 5.9.3 → 7.1.2 | 大版本，编译器重写，迁移风险高 | 单独工具链升级批次 + 完整类型检查/构建 |
| Vitest 4.1.12 → 5.1.2 | 大版本，dev-only | 有明确特性需求或单独排期 |
| JUnit 4.13.2 → JUnit 5/6 | 根模块数量大、无安全驱动 | 测试体系改造单独立项 |

## 5. 验证矩阵与证据要求

| 阶段 | 必跑验证 | 证据目录（建议） |
|---|---|---|
| A（A1–A4） | `mvn -B install -DskipTests`；`mvn -B test`（全聚合，若环境不允许则受影响模块 + 说明）；`mvn dependency:tree`；`mvn dependency:list -DincludeScope=runtime` 重算清单；受影响模块真库/真 Redis 用例；依赖漏洞扫描（NVD / GitHub Advisory / OSV，结果留档） | `platform-results/2026-12-24_dependency-consolidation/A/`：命令、退出码、依赖树、测试摘要、漏洞扫描摘要 |
| B1 | `npm test`、`npx vue-tsc --noEmit`、`npm run build`、`npm audit --json` | `.../B1-client/` |
| B2 | 两个前端 `npm install --package-lock-only`/`npm ci`、`npm audit`、`npm run build`；`mvn -B -pl gm-web,tools/config-export test`（`GmWebBundleTest` / `StudioBundleTest`） | `.../B2-vite8/`：lock 差异、产物清单、守卫结果 |
| C | `server-rpc` 全量、`windowbench` 线格式、`crossserver`/`mainserver` 相关 | `.../C-grpc/` |
| D | `config-export` 全量 + xlsx 样本端到端 | `.../D-poi/` |

补充要求：
- 每次改版本后，用 `mvn dependency:tree -Dincludes=groupId:artifactId` 逐条核对**实际解析版本**，不要只看 `pom.xml` 声明。
- `THIRD-PARTY-LICENSES.md` §5.2 的许可数量、§5.4 人工确认项、§5.5 完整清单必须在同一批次同步更新；运行期清单版本以 `mvn dependency:list -DincludeScope=runtime` 为准。
- 漏洞扫描若出现新 CVE（如 2026-12-15 这批仅在 NVD、OSV 尚未同步的情况），以 NVD / GitHub Advisory / 上游安全页交叉核实并结合 Mend 面板确认，不只看 OSV 结果。
- 每次批次结束后刷新 IDE Maven 工程并重新触发 Mend 扫描；服务端告警需在提交推送后复核。

## 6. 风险、行为变化与回退

| 风险点 | 发生阶段 | 缓解 / 验证 | 回退 |
|---|---|---|---|
| Jedis 5→8 API/模块名/超时默认值变化 | A1 | 先读 8.0.2 变更说明；本机 RESP 替身 + 真 Redis；重点 `data-support`、`loginserver`、`mainserver` | 恢复 5.2.0 与 2.12.0 |
| Gson 2.8.9→2.14.0 JSON 解析严格度/序列化输出差异 | A2 | `config-tables` 快照、`engine` 线格式与 `CmdPbWireFormatTest`、`gm` JSONL 解析用例 | 恢复 2.8.9 |
| HikariCP 6→7 配置项/生命周期差异 | A3 | `HikariPoolsTest` + 真库连接池用例 + 进程启动关闭 | 恢复 6.3.3 |
| Vite 8 构建产物哈希/压缩差异 | B2 | 整目录替换 dist/studio；bundle 守卫 + 前端冒烟 | 恢复旧 manifest/lock/dist |
| gRPC/POI 升级的隐藏行为变化 | C/D | 已实测升级：gRPC 受影响模块 + 全聚合回归；POI 增加公式单元格回归并用 `setUseCachedValuesForFormulaCells(false)` 保持旧行为 | 整组恢复旧 pom（gRPC 1.84.1 / Gson 2.14.0 / error_prone 2.50.0 / POI 5.4.1 / commons-io 2.18.0） |

- 所有批次都**不涉及数据迁移与协议变更**，回退只需恢复版本与重建产物；严禁“只改版本号、不重建产物/不更新 lock”。
- 若某批次出现无法归因的失败：按 §11.3 失败规则处理——不得用双份运行库、关闭测试、放宽断言或手工 classpath 绕过。

## 7. 任务清单与建议顺序

| 任务 | 内容 | 依赖 | 状态 |
|---|---|---|---|
| **A1** | Jedis 5.2.0 → 8.0.2，统一 `commons-pool2` | — | ✅ 已完成（2026-12-25） |
| **A2** | Gson 2.8.9 → 2.14.0（C1 再统一到 2.15.0） | — | ✅ 已完成（2026-12-25） |
| **A3** | HikariCP 6.3.3 → 7.1.0 | — | ✅ 已完成（2026-12-25） |
| **A4** | 删除 `checker-qual` 死管理项；统一 `error_prone_annotations`（C1 再统一到 2.52.0） | A1–A3 | ✅ 已完成（2026-12-25） |
| **A5** | 跨模块版本一致性守卫 | A1–A4 | ✅ 已完成（2026-12-25） |
| **B1** | `client` 补丁：vite 8.4.6 / vue-tsc 3.4.4 | — | ✅ 已完成（2026-12-25） |
| **B2** | gm-web/config-export 统一 Vite 8.4.6 + plugin-vue 6.1.2 并重建产物 | B1 可并行 | ✅ 已完成（2026-12-25） |
| **C1** | gRPC 1.84.1 → 1.86.0（含 Boot 模块 `grpc-java.version` 覆盖；Gson 2.15.0 / error_prone 2.52.0 统一） | A 阶段完成 | ✅ 已完成（2026-12-25） |
| **D1** | POI 5.4.1 → 6.0.1 + commons-io 2.22.0，适配 `DataFormatter` 公式行为 | 需求触发 | ✅ 已完成（2026-12-25） |

**建议顺序**：A1 → A2 → A3 → A4（每项单独提交/单独验证，或作为一个 A 批次分小步，但失败可分别回退）→ B1 → B2（如确认）→ C1 / D1 另行评审。

## 7.1 阶段 C/D 实测与升级结果（2026-12-25）

### C1 gRPC 1.84.1 → 1.86.0：已升级

- 实测：Maven Central 最新稳定为 **1.86.0**（2026-11-24）；OSV 对 1.86.0 `grpc-api` / `grpc-netty` 均为 0；试验升级后 `rpc-core` / `server-rpc` / `windowbench` / `crossserver` / `mainserver` / `gm` / `loginserver` / `paymentserver` 测试通过。
- 变更与统一：根 pom `grpc.version 1.84.1 → 1.86.0`；Boot 4.2.1 BOM 原治理 `grpc-java.version=1.84.1`，三个 Boot poms 用 `<grpc-java.version>1.86.0</grpc-java.version>` 同步覆盖（否则 Boot 模块回落到 1.84.1）；随 `grpc-core` 声明把 Gson 统一到 **2.15.0**、随 `grpc-api` / Guava 声明把 error_prone_annotations 统一到 **2.52.0**（根 pom 与三个 Boot poms 同值）；netty 保持 4.2.22.Final（高于 1.86.0 要求的 4.2.17.Final），protobuf 保持 4.36.2。
- 行为变化：默认启用 Pick First Leaf LoadBalancer、unary/server-streaming 延迟反序列化、HPACK bucket 增至 64；已由受影响模块测试与全聚合回归覆盖。
- 守卫：`DependencyVersionAlignmentTest` 已加入 `grpc.version` / `grpc-java.version` 一致性校验，防止 Boot 模块再次回落到 Boot BOM 的旧版本。

### D1 POI 5.4.1 → 6.0.1：已升级

- 实测：Maven Central 最新为 **6.0.1**（2026-12-13）；OSV 对 `poi` / `poi-ooxml` 6.0.1 均为 0；POI 6 最低 Java 17（本工程 release 25 满足）。
- 变更与统一：根 pom `poi.version 5.4.1 → 6.0.1`、`commons-io 2.18.0 → 2.22.0`；实际传递组为 xmlbeans 5.4.1、commons-compress 1.28.0、commons-collections4 4.6.0、commons-codec 1.23.0、log4j-api 2.26.1、animal-sniffer-annotations 1.28（POI 6 不再传递 dom4j；dom4j 2.1.4 仍由 engine 等模块使用，保留）。
- 代码适配：POI 6.0.0 起 `DataFormatter` 对公式单元格默认改用缓存值（实测对比：POI 5.4.1 默认返回公式文本 `A1+B1`，POI 6.0.1 默认返回缓存值 `0`）；`ParamSnapshotMain` 显式 `formatter.setUseCachedValuesForFormulaCells(false)` 保持升级前行为，并在 `ParamSnapshotMainTest` 新增公式单元格回归用例（`formulaCellKeepsFormulaTextInsteadOfCachedValue`）。
- 验证：`config-export` **50 条测试通过**（3 跳过，0 失败），全聚合回归见 `C-D/` 证据；`THIRD-PARTY-LICENSES.md` 版本同步后仍为 119 个构件。

## 8. 决策与验证结论

1. **B2（Vite 8 统一）**：已确认纳入并完成（2026-12-25，Node 24.12 满足引擎要求）。
2. **C1（gRPC 1.86.0）与 D1（POI 6.0.1）**：实测通过后已升级（见 §7.1）；Gson 2.15.0 / error_prone_annotations 2.52.0 同步统一，POI 公式行为由代码适配保持。
3. **验证环境**：MySQL 5.7.44 真库用例已跑通（paymentserver `JdbcPayOrderStoreDbTest` 6/6，0 跳过）；真 Redis 2 条仍按缺省跳过（本机未提供 `platform.redis.endpoint`），保持本机 RESP 替身覆盖。
4. **A5 版本一致性守卫**：已落地 `DependencyVersionAlignmentTest`（2/2 通过），校验根 pom 与三个 Boot 模块的共享依赖、Boot 父版本、Jackson BOM 与 gRPC 覆盖版本，防止再次漂移。

---

**口径提醒**：`platform-refactor-plan-11-dependency-upgrade.md` 仍负责 DEP01–DEP03 的治理原则；本文只记录 2026-12-24 安全收口之后的下一轮版本收敛计划与任务状态。执行完成后应把本文移到 `archive/plans/done/`，并同步 `docs/plans/plan-active.md`、`archive/plans/plan-done.md` 与 `archive/history/plan-status.md`。
