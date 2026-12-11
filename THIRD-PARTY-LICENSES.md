# 第三方许可清单（THIRD-PARTY LICENSES）

本文件登记**以源码形式纳入本仓库**的第三方代码。以二进制依赖形式引入的库（Maven 依赖）
不在此列，它们的许可由各自的 pom / jar 携带。

> **许可范围：只有 `game-platform/` 这个目录适用本套许可（AGPL-3.0 + 商业授权）。**
> 仓库根下其它目录（`server/` 等）是为参考而放入的第三方代码，版权归各自作者，
> **不受本许可约束** —— 所以许可文件都放在 `game-platform/` 里，而不是仓库根。
>
> 分发时这几份要一起给：`LICENSE` + `NOTICE` + `COMMERCIAL-LICENSE.md` + 本文件 ——
> AGPL-3.0 第 4/5 条要求接收方拿到许可证副本，MIT 要求保留被移植代码的版权与许可声明。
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
> 明细与逐条替换理由见 `docs/dependency-exit.md`（那份是当前状态的唯一出处）。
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

## 2. Jedis —— `redis.clients:jedis` 5.2.0

| 项 | 内容 |
|---|---|
| 上游 | <https://github.com/redis/jedis>（2.7.2 时代的仓库是 `xetorthio/jedis`） |
| 构件 | `redis.clients:jedis:5.2.0`；pom 里声明 `<licenses><license><name>MIT</name>` |
| 许可 | **MIT** |
| 版权 | 见上游 `LICENSE.txt`。**构件 jar 内没有 LICENSE 条目** —— 分发时要自行附上上游许可全文 |
| 本仓库位置 | `data-support/pom.xml` 的 compile 依赖（2026-11-19 起与 JDBC / 连接池合并在该数据层模块；`mainserver` 仍直接声明，探针要直接 new `Jedis` 发 PING）。此前经外部 Redis 客户端模块传递 |
| 版本沿革 | 2026-11-19 退出外部模块时用 2.7.2（classpath 上实际解析到的版本）；**2026-11-30 升到 5.2.0**（DEP02 第 3 组），理由：2.7.2 是 2015 年的版本、早已停止维护 |
| 升级时必须同步改的两处 | ① **模块名**：2.7.2 按文件名推导成 `jedis`，5.2.0 的 manifest 声明 `Automatic-Module-Name: redis.clients.jedis`（`data-support/module-info.java` 的 `requires` 要改）；② **`ShardedJedis` / `JedisShardInfo` / `ShardedJedisPool` 在 5.x 已被删除**，而原实现为了拿「读超时」正用着它们 —— 改成 `JedisPool` + `DefaultJedisClientConfig`（同时给 `connectionTimeoutMillis` 与 `socketTimeoutMillis`），超时语义不变 |
| 传递依赖 | `org.apache.commons:commons-pool2`（Apache-2.0；5.2.0 带 2.12.0）、`org.slf4j:slf4j-api`（1.7.36，与父 pom 钉值一致） |
| 怎么验证 | `JedisRedisNodeTest` 默认连**本机 RESP 替身**（`RespServerDouble`，随机端口）跑六条命令往返 + `mset` 空 Map 拒绝；传 `-Dplatform.redis.endpoint=host:port` 时改连真 Redis（两者互补，不互相替代）。1:1 敏感性：把 `mset` 的键值顺序对调 → 该用例红 |

**合规要点**：MIT 的唯一硬性义务是「保留版权声明与许可文本」—— 分发 jar / 安装包时把
上游 `LICENSE.txt` 一起带上（放进发行包的 `licenses/` 或 `META-INF/`）。
**不要**把 Jedis 源码拷进本仓库：那会把 MIT 的声明义务带进自有源文件头，而本仓库的约定是
`.java` 不加逐文件许可证头（见 `README.md` 的「许可」一节与 `copilot-instructions.md` 的四条硬约束）。

---

## 3. 前端 —— Vue 3.5.13 + Element Plus 2.8.8（打包进构建产物）

| 项 | 内容 |
|---|---|
| 上游 | <https://github.com/vuejs/core>（Vue 3.5.13）、<https://github.com/element-plus/element-plus>（Element Plus 2.8.8） |
| 许可 | 两者都是 **MIT** |
| 版权 | Vue：Copyright (c) 2018-present, Yuxi (Evan) You and Vue contributors；Element Plus：Copyright (c) 2020-present Element Plus |
| 本仓库位置（源码） | `tools/config-export/frontend/`（config-studio）、`gm-web/frontend/`（GM 管理端）；`package.json` 钉死版本 |
| 本仓库位置（vendored 运行时） | `windowbench/src/main/resources/windowbench/report/vue.global.prod.js`：**报告页面**用的 Vue 全局构建（含模板编译器），生成 `report.html` 时整段内联。它不是源码拷贝，而是官方 dist 产物；文件头保留了 `vue v3.5.13 ... @license MIT`，与本表互为备份 |
| 本仓库位置（产物，已提交） | `tools/config-export/src/main/resources/studio/`（`index.html` + `assets/config-studio.js` + `assets/config-studio.css` + `build-info.json`）、`gm-web/dist/`（`index.html` + `assets/index-<hash>.js|css` + `config.js` + `build-info.json`） |
| 为什么提交构建产物 | 使用方（策划 / 部署机）没有 node；`mvn install` 也**不允许**依赖 node。代价是「改了源码忘了构建」，由 `StudioBundleTest` / `GmWebBundleTest` 的源码哈希守卫兜住 |
| 为什么不是二进制依赖 | 前端库最终以**打包后的 JS/CSS** 进入本仓库，属于「源码形式纳入」的第三方代码，所以按本表登记 |
| 合规要点 | 打包会压缩掉注释，MIT 要求的「保留版权声明」由**本文件**承担（随仓库、jar 的 `META-INF/` 与发行包一起分发）；升级时更新本表版本号，并在两处 `package.json` 里钉住同一版本 |
| 升级方式 | 改 `package.json` → `npm install` → `npm run build` → 提交 `package-lock.json` 与产物；两个 Bundle 守卫会验证产物与源码一致 |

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
