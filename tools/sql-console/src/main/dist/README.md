# sql-console 发行包

离线 SQL 控制台：在本机起一个页面，连 MySQL / MariaDB 执行 SQL、看结果、导出 CSV。
**不需要 Maven，不需要源码**，只需要 JDK 25+。

## 三步上手

1. **解压**到任意目录（路径里最好不要有空格和中文；脚本对空格是支持的，但省掉这类问题）。
2. **双击 `bin\start-sql-console.cmd`**，浏览器会打开 <http://127.0.0.1:8766/>。
3. 点「+ 新建」填连接（URL / 账号 / 口令），保存后点「连接」，然后就能在编辑框里写 SQL。

关掉：在启动窗口按 `Ctrl+C`。

## 界面语言

顶栏右侧可在**中文 / English** 之间切换，默认中文；选择存在浏览器 `localStorage`
（`sql-console.locale`），换标签页、重启服务都保留。页面里没有别的语言设置项。

## URL 怎么写

| 场景 | URL |
|---|---|
| 连 MariaDB（或 MySQL，用默认的 MariaDB 驱动） | `jdbc:mariadb://127.0.0.1:3306/platform_item` |
| 连 MySQL，用 MariaDB 驱动（3.x 要求显式允许） | `jdbc:mysql://127.0.0.1:3306/platform_item?permitMysqlScheme=true` |
| 连 MySQL，用自备的 MySQL 原生驱动 | `jdbc:mysql://127.0.0.1:3306/platform_item`，驱动类名填 `com.mysql.cj.jdbc.Driver` |

包里默认只带 MariaDB Connector/J（LGPL-2.1，可随 AGPL-3.0 分发）。
要用 MySQL 原生驱动时，把它的 jar 放进 `lib\`，再在连接的「驱动类名」里填 `com.mysql.cj.jdbc.Driver` ——
URL 不用改（理由见仓库 `game-platform/pom.xml` 里 mariadb 依赖的注释）。

## 连接配置与历史存在哪

默认在 `%USERPROFILE%\.zyd-sql-console\`：

- `profiles.json`：连接配置。**勾了「记住口令」的连接，口令是明文存在这里的**（与 ops-toolkit
  的 credentials properties 同一种做法）；不勾则只留在进程内存里，关掉服务就要重新输入。
- `history.json`：最近 300 条执行历史（SQL 文本 + 结论摘要，不含口令）。

想放到别处（例如 U 盘或临时目录）：`bin\start-sql-console.cmd -State D:\tmp\sql-console`。

## 常用参数

| 参数 | 说明 |
|---|---|
| `-Port 9000` | 换端口（默认 8766，与 config-studio 的 8765 错开） |
| `-State <目录>` | 配置与历史的目录（默认 `%USERPROFILE%\.zyd-sql-console`） |
| `-MaxRows 2000` | 页面预览每个结果集最多取回多少行（默认 10000；页面分批显示，导出不受此限制） |
| `-TimeoutSeconds 60` | 单条语句超时秒数（默认 30；0 = 不限制） |
| `-NoBrowser` | 不自动开浏览器 |
| `-JavaHome <JDK 目录>` | 显式指定 JDK 25+ |

也接受 Java 风格写法：`--port=9000`、`--state=<目录>`、`--max-rows=2000`、`--no-browser`。

## 只监听 127.0.0.1

页面能对配置里的任意连接执行任意 SQL（含 `DELETE` / `DROP`），所以服务只绑回环地址、不做认证。
不要改成对外监听，也不要把端口转发到共享网络；需要远程使用时走受控隧道，并在前面自行加认证。

## 一次执行里发生什么

- 输入框里的 SQL 按 `;` 切成多条语句（引号里、注释里的分号不切），逐条执行。
- **一条失败就停**：剩下的语句不再执行，页面会指出「第几条失败、错误是什么」。
- 同一个连接是常驻会话：`SET` 的会话变量、`START TRANSACTION` 之后的未提交事务会一直保留，
  直到点「断开」或关掉服务。
- 结果集最多取 `-MaxRows` 行（默认 10000，超过的部分标记「已截断」）—— 这是**页面预览**的上限；
  页面分批显示（先 200 行，点「再显示」继续追加）。
- 「导出全部 CSV」会**重新执行那条查询**，边读边写全部行（不受 `-MaxRows` 限制，服务端不缓存结果）。
  因此：导出的是导出那一刻的数据；只支持查询语句；中途失败时末尾有一行 `# 导出中断：...`。
  文件带 UTF-8 BOM，Excel 打开中文不乱码。

## 批量改结构（跨分片库）

工具栏「批量 DDL…」：

1. 选 scope：`user` / `zone` / `all` 是分片库；`resource` / `config` / `gm` / `warzone` 是单库。
2. **分片范围的连接必须指向资源库**（实例与库名从 `LogicDbSource` / `PhysicalDbSource` 发现，
   与命令行 `DdlBatchMain` 是同一份代码）；单库范围连目标实例即可。
3. 点「预览计划」确认要动哪些库，再点「执行到计划中的全部库」。

约束与命令行一致：脚本必须幂等；**分片范围不能写 `USE`**（会把连接切到别的库且不报错）；
单库失败即停，修好后整批重跑（已成功的库再跑一遍是空操作）；DDL 隐式提交、**无法回滚**。

## 这个包是怎么来的

`mvn package` 在 `tools/sql-console/target/` 下产出 `sql-console-1.0.0-deploy/`（目录）、
`.zip` 与 `.tar.gz`，布局见 `src/main/assembly/assembly.xml`。
