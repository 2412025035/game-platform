# GM 部署包

GM 管理端拆成两个部署件：后端（本包里的 `gm.jar`）与前端静态站点（`web/`）。
两者可以在同一台机器上由 nginx 同源提供，也可以分开部署（`web/` 拷到静态托管机）。

```text
gm-deploy/
  gm.jar                        后端（Spring Boot fat jar）
  bin/gm.bat   bin/gm.sh        起后端
  bin/gm-tool.bat   bin/gm-tool.sh   部署工具：init / hash / check
  conf/application.yml.example  配置模板（手工维护时的参考）
  web/                          前端静态站点（index.html + assets/ + config.js）
  nginx/gm.conf.example         同源站点样例
  LICENSE / NOTICE / THIRD-PARTY-LICENSES.md / COMMERCIAL-LICENSE.md / EPL-2.0.txt
  LGPL-2.1.txt / THIRD-PARTY-SOURCES.md / third-party-sources/
```

## 直接运行（两步）

```powershell
# 1) 初始化：生成口令摘要并写出 conf\application.yml
#    口令含空格或 cmd 特殊字符（& | ^ < >）时用双引号括起来
bin\gm-tool.bat init --password=你的口令

# 2) 起进程（默认只监听 127.0.0.1:17000）
bin\gm.bat
```

```bash
# Linux
bin/gm-tool.sh init --password=你的口令
bin/gm.sh
```

初始化只做一次。之后改配置直接编辑 `conf/application.yml`（模板见
`conf/application.yml.example`），重启生效。

**初始化做了什么**：用服务端同一套规则校验操作员表（角色、口令前缀、CORS 来源），
通过后才写文件 —— 「初始化成功」等于「进程起得来」。没给 `--audit-url` 时会显式关闭审计
并打一条 WARN；生产必须配置审计库。

常用变体：

```powershell
# 跨域部署：前端在另一个来源
bin\gm-tool.bat init --password=口令 --cors-origin=https://gm.example.com

# 审计库（推荐；不给就关闭审计）
bin\gm-tool.bat init --password=口令 `
  --audit-url="jdbc:mariadb://127.0.0.1:3306/platform_gm?permitMysqlScheme=true" `
  --audit-user=gm --audit-password=库口令

# 已有摘要（避免明文进 shell 历史）
bin\gm-tool.bat init --password-hash="{bcrypt}$2a$10$..."

# 单独生成摘要
bin\gm-tool.bat hash 你的口令

# 检查部署布局与配置（OK / WARN / FAIL）
bin\gm-tool.bat check

# 覆盖已有配置
bin\gm-tool.bat init --password=口令 --force
```

验证：

```powershell
curl.exe http://127.0.0.1:17000/actuator/health
curl.exe -u ops:你的口令 http://127.0.0.1:17000/api/gm/info
```

`/` 不属于后端：前端是独立部署件，带凭据访问 `/` 会得到 403（刻意的）。

## 前端

**同源（推荐）**：nginx 站点 `root` 指向本包的 `web/`，`/api` 与 `/actuator/health`
反代到 `127.0.0.1:17000`。样例见 `nginx/gm.conf.example`，此时不需要配 CORS。

**跨域**：前端与后端不同来源时，两边都要配：

1. `web/config.js` 里填后端完整来源：`window.__GM_API_BASE__ = "https://gm-api.example.com";`
2. `conf/application.yml` 的 `gm.security.cors.allowed-origins` 列出前端来源
   （`gm-tool init --cors-origin=...` 会自动写）。

只配一边的表现：预检没有 `Access-Control-Allow-Origin` 头，或后端回
`403 Invalid CORS request`。

## 本机试跑（没有 nginx）

1. `web/config.js` 改成 `window.__GM_API_BASE__ = "http://127.0.0.1:17000";`
2. 重新初始化并加跨域来源：
   `bin\gm-tool.bat init --password=口令 --cors-origin=http://127.0.0.1:8080 --force`
3. 起后端 `bin\gm.bat`；另开一个窗口在 `web/` 下起任意静态服务器，
   例如 `python -m http.server 8080`
4. 浏览器打开 `http://127.0.0.1:8080`，用初始化时的操作员登录

（改界面源码时的开发模式不走这套：在仓库的 `game-platform/gm-web/frontend` 下
`npm run dev`，`/api` 已代理到 17000。）

## 必须知道的几条

- **JDK 25**：jar 的字节码是 release 25，JDK 11 加载会报字节码版本错误。
- **默认只监听回环**：对外暴露必须改 `server.address` 并放在受控 TLS 入口之后。
- **审计默认开启**：`gm-tool init` 给了 `--audit-url` 才开启；手工写配置时
  `enabled=true` 却没配 `jdbc.url` 会拒绝启动。库口令建议用环境变量
  `GM_AUDIT_DB_PASSWORD`，不要写进文件。
- **操作员表必填**：缺了进程拒绝启动（fail-closed，不存在「无认证」模式）。
- **口令只收摘要**：`{bcrypt}$2a$...`，明文与 `{noop}` 都会在启动期被拒。
- **配置文件有口令**：`conf/application.yml` 含摘要与（可选的）库口令，
  Linux 上 `chmod 600`，不要进版本库。
- **改界面不在这里**：`web/` 是构建产物；源码与重新构建见仓库的 `game-platform/gm-web/`。
