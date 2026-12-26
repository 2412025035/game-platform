# 第三方源码与 LGPL 合规说明

本文件随 `mainserver`、`gm`、`loginserver`、`paymentserver`、`crossserver`、`windowbench`、`tools/sql-console`
等包含 `mariadb-java-client` 的发行包提供，满足 LGPL-2.1-or-later 的源码提供与可替换要求。

## 1. `org.mariadb.jdbc:mariadb-java-client:3.5.11`

| 项目 | 内容 |
|---|---|
| 构件 | `org.mariadb.jdbc:mariadb-java-client:3.5.11` |
| 声明许可 | LGPL-2.1-or-later（SPDX） |
| 版权声明 | Copyright (c) 2012-2014 Monty Program Ab；Copyright (c) 2015-2026 MariaDB plc |
| 许可全文 | 随包根目录 `LGPL-2.1.txt` |
| 上游项目 | <https://github.com/mariadb-corporation/mariadb-connector-j>（3.5.11 发行版） |
| 源码来源（Maven Central） | <https://repo.maven.apache.org/maven2/org/mariadb/jdbc/mariadb-java-client/3.5.11/mariadb-java-client-3.5.11-sources.jar> |
| 本包附带源码 | `third-party-sources/mariadb-java-client-3.5.11-sources.jar`（未修改的 3.5.11 对应源码包） |
| 修改情况 | 本工程未修改该驱动；运行时通过 JDBC 接口与配置中的驱动类名加载，无编译期类引用 |

### 替换或重新链接驱动

本工程只通过 `java.sql` 与配置里的驱动类名使用 JDBC 驱动，未静态链接驱动类，允许使用方替换为修改后的
`mariadb-java-client` 或兼容驱动：

- **`mainserver` / `crossserver` / `windowbench` / `tools/sql-console`**：发行包为展开的 `lib/` 布局，
  直接用你的同名 jar 替换 `lib/mariadb-java-client-3.5.11.jar`（或放入兼容驱动 jar，并把配置中的
  `Resource_Driver` / `driver` 改成对应驱动类名），重启进程即可。
- **`gm` / `loginserver` / `paymentserver`**：发行包是可执行 Spring Boot jar，驱动位于
  `BOOT-INF/lib/mariadb-java-client-3.5.11.jar`；解包替换该文件并按原嵌套 jar 结构重新打包即可使用
  修改后的驱动。若使用其它 JDBC 驱动，同时把配置中的 `driver`（`gm` 为 `gm.db.driver` 等对应配置键）
  改为该驱动类名。

替换驱动导致的连接串差异（例如 `jdbc:mysql://` 需要 `permitMysqlScheme=true`）见
`docs/reference/user-guide.md` 与 `mainserver/docs/own-engine-deployment.md`。

## 2. 其它第三方许可文件

- `EPL-2.0.txt`：`gm` / `loginserver` / `paymentserver` 传递依赖 `jakarta.annotation-api` 选定的 EPL-2.0 全文。
- `THIRD-PARTY-LICENSES.md`：全部 Maven 运行期构件的许可清单与归属说明。
