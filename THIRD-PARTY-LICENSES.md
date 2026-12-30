# 第三方许可清单（THIRD-PARTY LICENSES）

本文件登记**以源码形式纳入本仓库**的第三方代码，以及**二进制依赖（Maven 运行期闭包）的许可汇总**（§5）。
源码形式的条目逐条给出上游、许可与合规要点；二进制依赖的许可以由各自的 pom / jar 携带，§5 只是可复核的汇总。

> **许可范围：本仓库根目录就是 `game-platform/`，其中的代码适用本套许可（AGPL-3.0 + 商业授权）。**
> 历史上曾有过参考用的第三方目录（如 `server/`），现已不在本仓库中；若日后重新放入
> 参考代码，版权归各自作者，**不受本许可约束**。
>
> 分发时这几份要一起给：`LICENSE` + `NOTICE` + `COMMERCIAL-LICENSE.md` + 本文件；
> 含 EPL-2.0 构件（`gm` / `loginserver` / `paymentserver` 的 `jakarta.annotation-api`）的发行包
> 还必须附带 `EPL-2.0.txt`；含 `mariadb-java-client` 的发行包还必须附带 `LGPL-2.1.txt`、
> `THIRD-PARTY-SOURCES.md` 与 `third-party-sources/mariadb-java-client-3.5.11-sources.jar`
> —— AGPL-3.0 第 4/5 条要求接收方拿到许可证副本，MIT/LGPL 要求保留版权、许可与对应源码。
> `<licenses>` 只写在 `game-platform/pom.xml` 一处（Maven 继承给全部子模块）。

> **不在本列但容易混淆的两处**（2026-10-26）：
> <ul>
> <li><code>game-platform/base-util</code> 与 <code>game-platform/protobuf-support</code> 是**自有的重写**，
> 不是第三方代码的移植：它们取代了 <code>旧构件 utils</code> /
> <code>dbconnector</code> / <code>protobuf3-wrapper</code> / <code>message-api</code>
> 这几个**没有声明许可证**的构件，但代码是按本工程实际用到的语义重新实现的
> （只依赖 JDK 与 protobuf 官方 API），没有复制它们的实现；</li>
> <li><code>game-platform/windowbench/fleet/WorkspacePasswordCipher</code> 保留了服务端那套
> DES 口令格式与一个常量密钥 —— 这是**互操作所必需的事实**（不是创意表达），
> 目的是让已有的 <code>msWorkspaceConfig.xml</code> 仍然可读。它由
> <code>WorkspacePasswordCipherTest</code> 的固定向量守着。</li>
> </ul>

> **`game-platform/mainserver` 的旧构件已全部退出（2026-11-19，取代下面这段历史记录）**：
> 2026-10-28 曾有 20 多个「没有声明许可证」的外部构件被临时引回该模块，当时的判据是
> 「替换完成前产物不可对外分发」。**该状态已经结束**：`mvn -pl mainserver dependency:tree`
> 实测 `com.legacy.*` 归零，`utils` / `dbconnector` / `protobuf3-wrapper` / `message-api` /
> `redismoudle` / `kumisc` / `counterfacade` / `idcard` / `objectstorage` 等全部退出，
> 由自有模块（`base-util` / `data-support` / `protobuf-support` / `misc`）顶替。
> 明细与逐条替换理由见 `archive/plans/done/dependency-exit.md`（那份是当前状态的唯一出处）。
>
> **仍然有效的两条**：
> <ul>
> <li>迁入的<b>源码</b>若源自无许可证的上游工程，那部分不能对外声明属于本工程的 AGPL/商业授权 ——
> 现状：`mainserver` 的主源码树已无任何 `com.legacy.*` import，构建也不再需要那些构件；</li>
> <li>新增依赖前必须确认它声明了 `<licenses>`（见 `pom.xml` 顶部的四条硬约束）。</li>
> </ul>
>
> **历史证据（保留，勿据此判断现状）**：2026-10-28 T00 抽样 19 个外部构件，本地仓库里的 pom
> **全部没有 `<licenses>` 段**；那些 jar 内也**没有 LICENSE / NOTICE / COPYING 条目**。
> 这正是它们必须被替换的原因，而不是它们仍在 classpath 上的证据。

> **MySQL 驱动：本工程刻意不打包（2026-10-26）**：MySQL Connector/J 是
> **GPL-2.0 + FOSS 例外**。把驱动放进依赖或发行包，等于让每个拿到产物的人承担一次
> GPL 再分发义务，而本工程整体是 AGPL-3.0（双许可：见 COMMERCIAL-LICENSE.md）。所以本工程只依赖 JDK 的 `java.sql`，
> 驱动由使用方自备（与 SLF4J 绑定同一个模式）：
> <ul>
> <li>本机：`mvn -Pmysql-driver ...`（该 profile 默认关闭，见 `windowbench/pom.xml`）；</li>
> <li>发行包：把驱动 jar 放进 `<发行根>/lib/`；</li>
> <li>缺驱动时 `ZoneResolver` 会明确报"没有 JDBC 驱动"，不会误报成网络/密码问题。</li>
> </ul>
> 若合规清单禁止 GPL，可改用 MariaDB Connector/J（LGPL-2.1，与 MySQL 线协议兼容）。
> 连接池请用 HikariCP（Apache-2.0），不要用 c3p0（LGPL-2.1 / EPL-1.0）。

> **为什么必须有这份文件**：MIT / Apache-2.0 都要求"在副本或实质部分中保留版权声明与许可文本"。
> 把代码移植进仓库时**最容易丢的就是这段声明**（重构时顺手删掉注释、或者只在 commit message 里
> 提一句），而编译器、用例、代码评审都不会提醒你。对外分发（jar / 安装包）时，
> 这份文件与各源文件头部的声明一起构成合规证据。

---

## 1. KCP —— `com.zyd.game.engine.transport.kcp.internal`

| 项 | 内容 |
|---|---|
| 上游 | <https://github.com/skywind3000/kcp> |
| 上游文件 | `ikcp.c` / `ikcp.h` |
| 上游提交 | `b1a7a2101dcbb96017681a500d6b82bbe5a88766`（2026-10-17 取） |
| 许可 | **MIT** |
| 版权 | Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com) |
| 本仓库位置 | `game-platform/engine/src/main/java/com/zyd/game/engine/transport/kcp/internal/` |
| 形式 | **Java 移植**（衍生作品），未改协议行为；去掉了可插拔拥塞控制与日志钩子 |
| 维护方式 | **手动同步**：上游更新不会自动进来。升级时更新本表的上游提交号，并跑 `KcpTest` |

许可全文：

```
MIT License

Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

**合规要点（改这段代码前必读）**：

1. **保留声明**：`Kcp.java` 与 `KcpSegment.java` 的类注释里保留了上述版权与许可信息，
   重构时**不要删**。这是 MIT 唯一的硬性义务。
2. **分发时带上本文件**：发布 jar / 安装包时把本文件（或其中的许可全文）一起带上
   （例如放进 `META-INF/` 或发行包的 `licenses/` 目录）。
3. **没有专利授权条款**：MIT 不含显式的专利许可（Apache-2.0 才有）。KCP 目前没有已知的
   专利主张，但这是与 Apache-2.0 的实质差异，对外发行前应让法务确认。
4. **不要混入 Apache-2.0 的移植**：例如 `beykery/jkcp` 是 Apache-2.0，义务不同
   （要 NOTICE 文件）。本仓库只采用 MIT 上游的 C 源作为参照。

---

## 2. Jedis —— `redis.clients:jedis` 8.0.2

| 项 | 内容 |
|---|---|
| 上游 | <https://github.com/redis/jedis>（2.7.2 时代的仓库是 `xetorthio/jedis`） |
| 构件 | `redis.clients:jedis:8.0.2`；pom 里声明 `<licenses><license><name>MIT</name>` |
| 许可 | **MIT** |
| 版权 | 见上游 `LICENSE.txt`。**构件 jar 内没有 LICENSE 条目** —— 分发时要自行附上上游许可全文 |
| 本仓库位置 | `data-support/pom.xml` 的 compile 依赖（2026-11-19 起与 JDBC / 连接池合并在该数据层模块；`mainserver` 仍直接声明，探针要直接 new `Jedis` 发 PING）。此前经外部 Redis 客户端模块传递 |
| 版本沿革 | 2026-11-19 退出外部模块时用 2.7.2；**2026-11-30 升到 5.2.0**（DEP02 第 3 组）；**2026-12-25 升到 8.0.2**（阶段 A1），与三个 Boot 模块经 Boot 4.2.1 解析的版本统一，消除同仓双版本 |
| 升级注意点 | ① 2.7.2→5.2.0 时模块名从按文件名推导的 `jedis` 变为 `Automatic-Module-Name: redis.clients.jedis`，`data-support/module-info.java` 的 `requires` 跟着改；5.2.0→8.0.2 模块名不变；② `ShardedJedis` / `JedisShardInfo` / `ShardedJedisPool` 在 5.x 已被删除，改用 `JedisPool` + `DefaultJedisClientConfig`（同时给 `connectionTimeoutMillis` 与 `socketTimeoutMillis`），超时语义不变 |
| 传递依赖 | `org.apache.commons:commons-pool2`（Apache-2.0；8.0.2 带 **2.13.1**）、`com.google.code.gson:gson`（Apache-2.0；8.0.2 带 **2.14.0**，由父 pom 统一到 **2.15.0**）、`org.json:json`（Public Domain；8.0.2 带 **20260719**，由父 pom 统一）、`redis.clients.authentication:redis-authx-core:0.1.1-beta2`（**MIT**，8.0.2 新增；见 §5.5）、`org.slf4j:slf4j-api`（pom 声明 1.7.36，父 pom 钉 2.0.20） |
| 怎么验证 | `JedisRedisNodeTest` 默认连**本机 RESP 替身**（`RespServerDouble`，随机端口）跑六条命令往返 + `mset` 空 Map 拒绝；传 `-Dplatform.redis.endpoint=host:port` 时改连真 Redis（两者互补，不互相替代）。1:1 敏感性：把 `mset` 的键值顺序对调 → 该用例红 |

**合规要点**：MIT 的唯一硬性义务是「保留版权声明与许可文本」—— 分发 jar / 安装包时把
上游 `LICENSE.txt` 一起带上（放进发行包的 `licenses/` 或 `META-INF/`）。
**不要**把 Jedis 源码拷进本仓库：那会把 MIT 的声明义务带进自有源文件头，而本仓库的约定是
`.java` 不加逐文件许可证头（见 `README.md` 的「许可」一节与 `copilot-instructions.md` 的四条硬约束）。

---

## 3. 前端 —— Vue 3.5.48 + Element Plus 2.14.10（打包进构建产物）

| 项 | 内容 |
|---|---|
| 上游 | <https://github.com/vuejs/core>（Vue 3.5.48）、<https://github.com/element-plus/element-plus>（Element Plus 2.14.10） |
| 许可 | 两者都是 **MIT** |
| 版权 | Vue：Copyright (c) 2018-present, Yuxi (Evan) You and Vue contributors；Element Plus：Copyright (c) 2020-present Element Plus |
| 本仓库位置（源码） | `tools/config-export/frontend/`（config-studio）、`gm-web/frontend/`（GM 管理端）；`package.json` 钉死版本 |
| 本仓库位置（vendored 运行时） | `windowbench/src/main/resources/windowbench/report/vue.global.prod.js`：**报告页面**用的 Vue 全局构建（含模板编译器），生成 `report.html` 时整段内联。它不是源码拷贝，而是官方 dist 产物；文件头保留了 `vue v3.5.48 ... @license MIT`，与本表互为备份 |
| 本仓库位置（构建期产物，不进仓库） | `tools/config-export/target/generated-resources/studio/`（`index.html` + `assets/config-studio.js` + `assets/config-studio.css` + `build-info.json`）、`gm-web/target/dist/`（`index.html` + `assets/index-<hash>.js|css` + `config.js` + `build-info.json`）；由 Maven 构建期生成，随 jar / 部署包分发 |
| 为什么构建期生成（不提交产物） | 使用方（策划 / 部署机）没有 node，只拿 jar 或部署包；构建机由 `frontend-maven-plugin` 在 `generate-resources` 阶段自动下载 node/npm 并构建，产物落在 `target/`，不进仓库。`StudioBundleTest` / `GmWebBundleTest` 校验产物进入 classpath 且与生成目录一致 |
| 为什么不是二进制依赖 | 前端库最终以**打包后的 JS/CSS** 进入本仓库，属于「源码形式纳入」的第三方代码，所以按本表登记 |
| 合规要点 | 打包会压缩掉注释，MIT 要求的「保留版权声明」由**本文件**承担（随仓库、jar 的 `META-INF/` 与发行包一起分发）；升级时更新本表版本号，并在两处 `package.json` 里钉住同一版本 |
| 升级方式 | 改 `package.json` → `npm install` → 提交 `package-lock.json`；`npm run build` 由 Maven 构建期自动执行，产物不再提交 |

许可全文（两者相同，各自的版权行都必须保留）：

```
MIT License

Copyright (c) 2018-present, Yuxi (Evan) You and Vue contributors
Copyright (c) 2020-present Element Plus

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

**合规要点（升级前端依赖前必读）**：

1. **声明必须随产物走**：产物已压缩去注释，本文件就是 MIT 声明的唯一载体。
   `gm-web` / `gm` / `config-export` 构建时由 `maven-resources-plugin` 把 `LICENSE`、`NOTICE`、
   本文件、`COMMERCIAL-LICENSE.md` 复制进 jar 的 `META-INF/`（GM 前端拆分后，
   含 Vue 产物的是 `gm-web`；`gm` 只保留它自己重分发的第三方库声明）；`windowbench` 发行包由
   assembly 复制到包根。**新增含前端的模块时照此办理**，否则单独分发该 jar 就缺声明。
2. **只做 npm 依赖 / vendored dist，不拷源码**：把 Vue 源码拷进自有 `.vue` / `.js` 会把 MIT 的逐文件
   声明义务带进来；本仓库约定自有源文件不加许可证头。`windowbench` 报告是唯一的例外：
   它需要「不装 node 也能生成自包含页面」，所以 vendored 的是官方 **dist 构建**（`vue.global.prod.js`，
   文件头自带版权与 `@license MIT`），不是源码；升级时必须与两处 `package.json` 的 Vue 版本一致。
3. **升级要三处一致**：`package.json` 版本、`package-lock.json`、本表版本号；
   两个 Bundle 守卫会验证产物与源码哈希一致。
4. **对外提供 Web UI 时**：浏览器下载的 JS 也是一份副本，建议在页面提供「开源许可」
   入口，指向本文件与源码获取方式（AGPL §13 的源码提供义务也可在这里给出口）。

## 4. Luban（导表工具链）—— `Luban` Java 运行时子集

| 项 | 内容 |
|---|---|
| 上游 | <https://github.com/focus-creative-games/luban>（v5.x） |
| 许可 | **MIT** |
| 版权 | Copyright (c) Luban contributors（上游 `LICENSE` 为准） |
| 本仓库位置（源码） | `config-tables/src/main/java/luban/`（仅 `AbstractBean` / `SerializationException` 两个类，由 `java-json` 目标的生成代码引用）；`config-tables/src/main/java/com/zyd/game/config/gen/` 与 `export/luban/` 下的 `Templates/java-json/*.sbn` 也是 Luban 生成的产物/模板派生内容 |
| 不随仓库提交的部分 | Luban 本体（`Luban.exe` + .NET dll）是**外部工具**，只在开发机/构建机运行，不进入服务端运行时、不进发行包；使用方自备（见 `export/luban/README.md`） |
| 为什么只保留两个类 | `java-json` 生成的 bean 继承 `luban.AbstractBean`、抽象类型反序列化抛 `luban.SerializationException`；`ByteBuf` 只服务二进制目标，本工程不用，故不纳入 |
| 合规要点 | 生成的 `.java` 文件头保留了 auto-generated 标记；MIT 的「保留版权与许可声明」由本文件承担（随仓库与 jar 的 `META-INF/` 分发） |
| 升级方式 | 换 Luban 版本后重新导出（`--code`），比对 `luban/` 两个类是否需要同步；模板改动走 `export/luban/Templates/` |


## 5. 二进制依赖（Maven 运行期闭包）

本节的清单由工具生成，覆盖全部 Maven 模块（当前 29 个 reactor 项目）的 `runtime` 闭包（去重、去掉自有 `com.zyd.game` 构件）。
**这是发行包内 lib/ 的完整清单**：分发产物时必须随包提供本节表格与相应的许可全文；
其中本项目选定按 EPL-2.0 再分发的构件，其许可全文见根目录 `EPL-2.0.txt`（已随 `gm` / `loginserver` /
`paymentserver` 的 jar `META-INF/` 与部署包根附带）。

### 5.1 如何重新生成

数据来源是 `mvn dependency:list -DincludeScope=runtime` 与各构件 pom 的 `<licenses>`（沿 parent 链解析）：

```powershell
# 1) 每个模块的运行期依赖（写入各模块 target/runtime-deps.txt）
mvn -o -B org.apache.maven.plugins:maven-dependency-plugin:3.7.0:list -DincludeScope=runtime -DoutputFile=${project.build.directory}/runtime-deps.txt

# 2) 去重聚合（去掉自有构件），再逐条读本地仓库里的 pom <licenses>
#    脚本：target/license-scan.ps1 → target/runtime-licenses.csv → target/license-md.ps1 → 下表
```

重新生成后**必须与本表逐行比对**：新增构件要补许可全文，删除构件要删掉对应条目。
`commons-logging` 与 `commons-beanutils` 已不在运行期闭包里（见 §5.3），若再次出现说明有人把它们加回来了。

### 5.2 许可分布

| 许可 | 数量 | 代表构件 |
|---|---|---|
| Apache-2.0 | 105 | Netty、gRPC、Spring、log4j、Disruptor、Guava、HikariCP、xmlbeans、jspecify、netty native classifier |
| MIT | 5 | SLF4J、Jedis、animal-sniffer-annotations |
| BSD-3-Clause | 3 | protobuf-java / protobuf-java-util、curvesapi |
| BSD-2-Clause / CC0 | 1 | HdrHistogram |
| EPL-2.0（双许可，本项目选定 EPL-2.0） | 1 | jakarta.annotation-api（双许可 EPL-2.0 或 GPL2+CPE） |
| LGPL-2.1(-or-later) | 1 | mariadb-java-client |
| Public Domain | 1 | org.json |
| Plexus（BSD 风格） | 1 | dom4j |

### 5.3 JCL 提供者（split package 的处理，2026-12-15）

`commons-logging` 与 `jcl-over-slf4j` 都提供 `org.apache.commons.logging` / `.impl`。
两者同时在模块路径上是**启动期硬错误**，classpath 下则取决于加载顺序。处理方式：

| 模块 | 排除点 | 原因 |
|---|---|---|
| `gm` / `loginserver` / `paymentserver` | `spring-core` → `commons-logging` | spring-core 经多个 starter 传递，exclusion 必须写在直接声明的 `spring-core` 上 |

原先 `data-support` 经 `commons-beanutils` 也带进 `commons-logging`；2026-12-15 已把
`commons-beanutils` 整个移除（`HikariPools` 改为本模块内的反射 setter 写入），所以那里不再需要排除。
父 pom 统一声明 `org.slf4j:jcl-over-slf4j`，为仍使用旧 JCL API 的第三方库提供实现。

验证：`mvn -o -B org.apache.maven.plugins:maven-dependency-plugin:3.7.0:tree -Dincludes=commons-logging`
在全部模块中无输出；`data-support` 与三个 Spring Boot 模块的测试均通过。

### 5.4 需要人工确认的条目

1. **`mariadb-java-client`（LGPL-2.1-or-later）**：作为 runtime 驱动随发行包分发。**2026-12-26 已按方案 A
   补齐开发侧合规交付物**：根目录新增 `LGPL-2.1.txt`（LGPL-2.1 全文）、`THIRD-PARTY-SOURCES.md`
   （版权声明、上游源码地址与替换说明）及 `third-party-sources/mariadb-java-client-3.5.11-sources.jar`
   （未修改的 3.5.11 对应源码包）；`mainserver` / `gm` / `loginserver` / `paymentserver` / `crossserver` /
   `windowbench` / `tools/sql-console` 的发行包根与相关 jar 的 `META-INF/` 均随包附带对应文件。
   最终法务签认仍由负责人按发布流程完成；项目已有的驱动替换说明见 `mainserver/pom.xml` 与本文档开头的
   MySQL 驱动段落。
2. **`logback-classic` / `logback-core`（已退出）**：`gm` / `loginserver` / `paymentserver` 已排除
   `spring-boot-starter-logging`，改用 `spring-boot-starter-log4j2` + `com.lmax:disruptor:4.0.0`
   并开启 `AsyncLoggerContextSelector` 全异步日志（2026-12-26）；两个 logback 构件不再出现在运行期闭包，
   双许可与 `LGPL-2.1-only` 选项随之不再适用。
3. **`jakarta.annotation-api`（EPL-2.0 或 GPL2+CPE）**：随 Spring Boot 传递；按 EPL-2.0 再分发，
   许可全文 `EPL-2.0.txt` 仍随 `gm`/`loginserver`/`paymentserver` 的 jar `META-INF/` 与部署包根目录附带。

> **2026-12-26 后续**：第 2 项已通过换 Log4j2 消除；第 3 项按 EPL-2.0 定稿并随包附带 `EPL-2.0.txt`；
> 第 1 项 `mariadb-java-client`（LGPL-2.1-or-later）已补齐 LGPL 全文、对应源码包与替换说明（方案 A），
> 开发侧合规材料完整，最终法务签认按发布流程完成。

> 2026-12-24：MariaDB Connector/J 由 3.4.1 升到 3.5.11 后不再传递带入 `waffle-jna` / `jna` / `jna-platform`，
> 因此上一版清单中的 `jna` 双许可条目已随依赖退出，无需再确认。

### 5.5 完整清单（118 个构件）

| 构件（groupId:artifactId:version） | 声明许可 |
|---|---|
| `com.fasterxml.jackson.core:jackson-annotations:2.21` | Apache-2.0 |
| `com.github.virtuald:curvesapi:1.08` | BSD-3-Clause |
| `com.google.android:annotations:4.1.1.4` | Apache-2.0 |
| `com.google.api.grpc:proto-google-common-protos:2.64.1` | Apache-2.0 |
| `com.google.code.findbugs:jsr305:3.0.2` | Apache-2.0 |
| `com.google.code.gson:gson:2.15.0` | Apache-2.0 |
| `com.google.errorprone:error_prone_annotations:2.54.0` | Apache-2.0 |
| `com.google.guava:failureaccess:1.0.3` | Apache-2.0 |
| `com.google.guava:guava:33.8.0-android` | Apache-2.0 |
| `com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava` | Apache-2.0 |
| `com.google.j2objc:j2objc-annotations:3.1` | Apache-2.0 |
| `com.google.protobuf:protobuf-java:4.36.2` | BSD-3-Clause |
| `com.google.protobuf:protobuf-java-util:4.36.2` | BSD-3-Clause |
| `com.lmax:disruptor:4.0.0` | Apache-2.0 |
| `com.zaxxer:HikariCP:7.1.0` | Apache-2.0 |
| `com.zaxxer:SparseBitSet:1.3` | Apache-2.0 |
| `commons-cli:commons-cli:1.3.1` | Apache-2.0 |
| `commons-codec:commons-codec:1.23.0` | Apache-2.0 |
| `commons-io:commons-io:2.22.0` | Apache-2.0 |
| `io.grpc:grpc-api:1.86.0` | Apache-2.0 |
| `io.grpc:grpc-context:1.86.0` | Apache-2.0 |
| `io.grpc:grpc-core:1.86.0` | Apache-2.0 |
| `io.grpc:grpc-netty:1.86.0` | Apache-2.0 |
| `io.grpc:grpc-protobuf:1.86.0` | Apache-2.0 |
| `io.grpc:grpc-protobuf-lite:1.86.0` | Apache-2.0 |
| `io.grpc:grpc-stub:1.86.0` | Apache-2.0 |
| `io.grpc:grpc-util:1.86.0` | Apache-2.0 |
| `io.micrometer:micrometer-commons:1.18.1` | Apache-2.0 |
| `io.micrometer:micrometer-core:1.18.1` | Apache-2.0 |
| `io.micrometer:micrometer-jakarta9:1.18.1` | Apache-2.0 |
| `io.micrometer:micrometer-observation:1.18.1` | Apache-2.0 |
| `io.micrometer:micrometer-registry-prometheus:1.18.1` | Apache-2.0 |
| `io.netty:netty-buffer:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-codec-base:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-codec-compression:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-codec-http:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-codec-http2:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-codec-socks:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-common:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-handler:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-handler-proxy:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-resolver:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-transport:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-transport-classes-epoll:4.2.22.Final` | Apache-2.0 |
| `io.netty:netty-transport-native-epoll:linux-x86_64:4.2.22.Final` | Apache-2.0（父 pom；classifier 构件无独立 pom） |
| `io.netty:netty-transport-native-unix-common:4.2.22.Final` | Apache-2.0 |
| `io.perfmark:perfmark-api:0.27.0` | Apache-2.0 |
| `io.prometheus:prometheus-metrics-config:1.10.0` | Apache-2.0 |
| `io.prometheus:prometheus-metrics-core:1.10.0` | Apache-2.0 |
| `io.prometheus:prometheus-metrics-exposition-formats:1.10.0` | Apache-2.0 |
| `io.prometheus:prometheus-metrics-exposition-textformats:1.10.0` | Apache-2.0 |
| `io.prometheus:prometheus-metrics-model:1.10.0` | Apache-2.0 |
| `io.prometheus:prometheus-metrics-tracer-common:1.10.0` | Apache-2.0 |
| `jakarta.annotation:jakarta.annotation-api:3.0.0` | EPL 2.0 / GPL2 w/ CPE |
| `org.apache.commons:commons-collections4:4.6.0` | Apache-2.0 |
| `org.apache.commons:commons-compress:1.28.0` | Apache-2.0 |
| `org.apache.commons:commons-lang3:3.22.0` | Apache-2.0 |
| `org.apache.commons:commons-math3:3.6.1` | Apache-2.0 |
| `org.apache.commons:commons-pool2:2.13.1` | Apache-2.0 |
| `org.apache.logging.log4j:log4j-api:2.26.1` | Apache-2.0 |
| `org.apache.logging.log4j:log4j-core:2.26.1` | Apache-2.0 |
| `org.apache.logging.log4j:log4j-jul:2.26.1` | Apache-2.0 |
| `org.apache.logging.log4j:log4j-slf4j2-impl:2.26.1` | Apache-2.0 |
| `org.apache.poi:poi:6.0.1` | Apache-2.0 |
| `org.apache.poi:poi-ooxml:6.0.1` | Apache-2.0 |
| `org.apache.poi:poi-ooxml-lite:6.0.1` | Apache-2.0 |
| `org.apache.tomcat.embed:tomcat-embed-core:11.0.30` | Apache-2.0 |
| `org.apache.tomcat.embed:tomcat-embed-el:11.0.30` | Apache-2.0 |
| `org.apache.tomcat.embed:tomcat-embed-websocket:11.0.30` | Apache-2.0 |
| `org.apache.xmlbeans:xmlbeans:5.4.1` | Apache-2.0 |
| `org.codehaus.mojo:animal-sniffer-annotations:1.28` | MIT license |
| `org.dom4j:dom4j:2.1.4` | Plexus（BSD 风格） |
| `org.hdrhistogram:HdrHistogram:2.2.2` | BSD-2-Clause / CC0-1.0 |
| `org.json:json:20260719` | Public Domain |
| `org.jspecify:jspecify:1.0.1` | The Apache License, Version 2.0 |
| `org.mariadb.jdbc:mariadb-java-client:3.5.11` | LGPL-2.1-or-later |
| `org.slf4j:jcl-over-slf4j:2.0.20` | Apache-2.0 |
| `org.slf4j:jul-to-slf4j:2.0.20` | MIT |
| `org.slf4j:slf4j-api:2.0.20` | MIT |
| `org.springframework.boot:spring-boot:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-actuator:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-actuator-autoconfigure:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-autoconfigure:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-health:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-http-converter:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-jackson:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-micrometer-metrics:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-micrometer-observation:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-security:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-servlet:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-starter:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-starter-actuator:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-starter-jackson:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-starter-logging:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-starter-micrometer-metrics:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-starter-security:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-starter-tomcat:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-starter-tomcat-runtime:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-starter-web:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-tomcat:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-web-server:4.2.1` | Apache-2.0 |
| `org.springframework.boot:spring-boot-webmvc:4.2.1` | Apache-2.0 |
| `org.springframework.security:spring-security-config:7.2.1` | Apache-2.0 |
| `org.springframework.security:spring-security-core:7.2.1` | Apache-2.0 |
| `org.springframework.security:spring-security-crypto:7.2.1` | Apache-2.0 |
| `org.springframework.security:spring-security-web:7.2.1` | Apache-2.0 |
| `org.springframework:spring-aop:7.1.1` | Apache-2.0 |
| `org.springframework:spring-beans:7.1.1` | Apache-2.0 |
| `org.springframework:spring-context:7.1.1` | Apache-2.0 |
| `org.springframework:spring-core:7.1.1` | Apache-2.0 |
| `org.springframework:spring-expression:7.1.1` | Apache-2.0 |
| `org.springframework:spring-web:7.1.1` | Apache-2.0 |
| `org.springframework:spring-webmvc:7.1.1` | Apache-2.0 |
| `org.yaml:snakeyaml:2.7` | Apache-2.0 |
| `redis.clients.authentication:redis-authx-core:0.1.1-beta2` | MIT |
| `redis.clients:jedis:8.0.2` | MIT |
| `tools.jackson.core:jackson-core:3.1.10` | Apache-2.0 |
| `tools.jackson.core:jackson-databind:3.1.10` | Apache-2.0 |
