# 第三方许可清单（THIRD-PARTY LICENSES）

本文件登记**以源码形式纳入本仓库**的第三方代码。以二进制依赖形式引入的库（Maven 依赖）
不在此列，它们的许可由各自的 pom / jar 携带。

> **许可范围：只有 `platform/` 这个目录适用本套许可（AGPL-3.0 + 商业授权）。**
> 仓库根下其它目录（`server/` 等）是为参考而放入的第三方代码，版权归各自作者，
> **不受本许可约束** —— 所以许可文件都放在 `platform/` 里，而不是仓库根。
>
> 分发时这几份要一起给：`LICENSE` + `NOTICE` + `COMMERCIAL-LICENSE.md` + 本文件 ——
> AGPL-3.0 第 4/5 条要求接收方拿到许可证副本，MIT 要求保留被移植代码的版权与许可声明。
> `<licenses>` 只写在 `platform/pom.xml` 一处（Maven 继承给全部子模块）。

> **不在本列但容易混淆的两处**（2026-10-26）：
> <ul>
> <li><code>platform/base-util</code> 与 <code>platform/protobuf-support</code> 是**自有的重写**，
> 不是第三方代码的移植：它们取代了 <code>旧构件 utils</code> /
> <code>dbconnector</code> / <code>protobuf3-wrapper</code> / <code>message-api</code>
> 这几个**没有声明许可证**的构件，但代码是按本工程实际用到的语义重新实现的
> （只依赖 JDK 与 protobuf 官方 API），没有复制它们的实现；</li>
> <li><code>platform/windowbench/fleet/WorkspacePasswordCipher</code> 保留了服务端那套
> DES 口令格式与一个常量密钥 —— 这是**互操作所必需的事实**（不是创意表达），
> 目的是让已有的 <code>msWorkspaceConfig.xml</code> 仍然可读。它由
> <code>WorkspacePasswordCipherTest</code> 的固定向量守着。</li>
> </ul>

> **`platform/mainserver` 目前把上面那几个构件又引回来了（2026-10-28）** —— 这是已知的、
> 有意的临时状态，**不是**回归：该模块是从上游业务服工程迁入的基础架构层，
> 而它的 268 个 java 文件（266 个源文件 + 2 个 `package-info`）直接依赖 20 多个
> 「没有声明许可证」的构件（清单见
> `mainserver/docs/external-dependencies.md`；这些构件不在本工程**其它**模块的依赖里，
> 只在 mainserver 这一处）。
>
> 判据：**`mainserver` 的产物在完成替换前不可对外分发**。要分发必须二选一：
> 完成 `mainserver/docs/external-dependencies.md` §2.1–§2.4 的替换，
> 或者把这些构件的许可证逐个核实并登记进本文件（「未知」不等于「没有」——
> 私有仓库里的 jar 也可能带许可证文件，只是没写进 pom）。
> 内部开发与本机验证不受此限。
>
> **2026-10-28 T00 的可复核证据**（把「未知」收窄到具体范围）：
> <ul>
> <li>抽样的 19 个外部构件，本地仓库里的 pom **全部没有 `<licenses>` 段**；</li>
> <li>外部的那几个构件（`utils` / 旧引擎 / 上游基础框架工程 / `protobuf3-wrapper`）的 jar 内
> **没有 LICENSE / NOTICE / COPYING 条目**；`server/` 根目录也没有 LICENSE 文件；</li>
> <li>迁入源码本身来自无许可证的上游业务服工程，因此**不能**对外声明这部分源码
> 属于本工程的 AGPL/商业授权 —— 需权利人确认后才谈得上分发；</li>
> <li>MySQL 驱动（GPL-2.0 + FOSS 例外）**当时在 mainserver 的运行期 classpath 上**
> （`mysql-connector-java 8.0.16`，经 `redismoudle` 传递）。与下文「本工程刻意不打包」
> 不冲突（自有模块确实没打包），但 mainserver 的产物连同依赖一起分发时就会带上它。
> **2026-11-18 已消除**：`redismoudle` 退出后 `mysql-connector-java` 不再出现在
> `mainserver` 的依赖树里（`mvn dependency:tree` 实测），运行期驱动改为
> MariaDB Connector/J 3.4.1（LGPL-2.1）。</li>
> </ul>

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
| 本仓库位置 | `platform/engine/src/main/java/com/zyd/game/engine/transport/kcp/internal/` |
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

## 2. Jedis —— `redis.clients:jedis` 2.7.2

| 项 | 内容 |
|---|---|
| 上游 | <https://github.com/redis/jedis>（2.7.2 时代的仓库是 `xetorthio/jedis`） |
| 构件 | `redis.clients:jedis:2.7.2`；pom 里声明 `<licenses><license><name>MIT</name>` |
| 许可 | **MIT** |
| 版权 | 见上游 `LICENSE.txt`。**构件 jar 内没有 LICENSE 条目** —— 分发时要自行附上上游许可全文 |
| 本仓库位置 | `data-support/pom.xml` 的 compile 依赖（2026-11-19 起与 JDBC / 连接池合并在该数据层模块；`mainserver` 仍直接声明，探针要直接 new `Jedis` 发 PING）。此前经外部 Redis 客户端模块传递 |
| 为什么固定在 2.7.2 | 退出外部模块前 classpath 上实际解析到的版本。升版本要单独评估 `ShardedJedis` / `JedisPool` 的 API 与超时行为（`JedisPool` 没有 soTimeout 参数，见 `JedisRedisNode` 的类注释） |
| 传递依赖 | `org.apache.commons:commons-pool2`（Apache-2.0） |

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
| 本仓库位置（源码） | `config-export/frontend/`（config-studio）、`gm/frontend/`（GM 管理端）；`package.json` 钉死版本 |
| 本仓库位置（产物，已提交） | `config-export/src/main/resources/studio/`、`gm/src/main/resources/static/`（`index.html` + `assets/index-<hash>.js|css` + `build-info.json`） |
| 为什么提交构建产物 | 使用方（策划 / 部署机）没有 node；`mvn install` 也**不允许**依赖 node。代价是「改了源码忘了构建」，由 `StudioBundleTest` / `GmBundleTest` 的源码哈希守卫兜住 |
| 为什么不是二进制依赖 | 前端库最终以**打包后的 JS/CSS** 进入本仓库，属于「源码形式纳入」的第三方代码，所以按本表登记 |
| 合规要点 | 打包会压缩掉注释，MIT 要求的「保留版权声明」由**本文件**承担（随仓库与发行包一起分发）；升级时更新本表版本号，并在两处 `package.json` 里钉住同一版本 |
| 升级方式 | 改 `package.json` → `npm install` → `npm run build` → 提交 `package-lock.json` 与产物；两个 Bundle 守卫会验证产物与源码一致 |
