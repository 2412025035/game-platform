# gm（后端）

GM 管理端**后端**。独立进程、纯 API，Spring Boot 4.2 + JDK 25。
页面是同级的独立模块 [`gm-web`](../gm-web/README.md)（静态托管 / nginx）， **前后端分离部署**：本进程不再托管 `/` 与
`/assets/**`。

## 定位

它管三件事：**操作员是谁**、**他能做什么**、**他做了什么**。
它不管业务事实：用户库存、会话、区服状态由游戏服回答，GM 通过 `server-rpc` 请求，
不直连用户库，也**没有用户物品库的写权限**。

```text
浏览器 → gm-web（静态站点：登录表单 / 六个页面）
        → gm（认证 / 权限 / 目标范围 / 预览审批 / 操作记录）
        → server-rpc（有类型契约）
        → mainserver（用户所有者 → 用户串行上下文 → 物品领域 → 持久化）
```

## 为什么是独立进程

管理面的故障域必须与玩家面分开：GM 页面报错、重启、被扫描都不该影响登录与战斗。
反过来，GM 停机时玩家照常上线，只是没人能管理 —— 这是可接受的降级。

## 为什么前端也拆出去（2026-11-30）

页面与接口的发布节奏不同：改一个按钮不该重启管理进程，换一套接口也不该重新发前端。
拆开后两边各自是独立部署件：

| 模块           | 部署件                                            | 内容                                   |
|----------------|---------------------------------------------------|----------------------------------------|
| `gm`（本模块） | `gm-1.0.0.jar`（Boot fat jar）                    | `/api/**` + `/actuator/health`         |
| `gm-web`       | `gm-web-1.0.0.jar` / `gm-web/target/dist/`（静态站点） | 页面、登录表单、运行时配置 `config.js` |

代价：跨域从「浏览器同源自动带凭据」变成「前端登录后靠会话 cookie、后端显式放行来源」，
见下面的「跨域」一节。

## 当前状态（GM01 + 认证，2026-11-25；界面 2026-11-27；**前后端拆分 2026-11-30**）

已完成：

- Maven 模块与聚合接入（`game-platform/pom.xml` 的 `<modules>`）；
- 启动装配 `com.zyd.game.gm.GmApplication`；
- `GET /api/gm/info`：返回构建版本、JDK、SLF4J 与 Spring 版本、启动时刻（用于确认「我连的是哪个构建」）；
- `GET /actuator/health`：健康探针，免认证；
- **认证与授权**：表单登录（`POST /api/gm/login`）+ 有状态会话 + CSRF（`XSRF-TOKEN` cookie → `X-XSRF-TOKEN` 头），
  内存操作员表，`fail-closed`（不配操作员就无法启动），
  默认拒绝一切未登记路径；口令只接受 `{bcrypt}` 摘要；
- **审计**：每条请求一行写进 GM 自己的库（`platform_gm`.`gm_audit_log`），
  含被拒绝的请求；开了审计却没配库就**拒绝启动**，运行期写库失败只 WARN 不影响响应；
- **审计查询**：`GET /api/gm/audit?operator=&outcome=&fromMs=&toMs=&limit=&offset=`
  （只读、有边界：默认最近 24 小时、`limit` 上限 200、跨度上限 31 天）；
- **用户物品快照**：`GET /api/gm/users/{userId}/items` —— 经 `user.item.snapshot` 问 **用户所有者**（游戏服），GM
  不连玩家库；拿不到时回 503 + 原因码，**绝不回空列表**；
- **物品发放（2026-12-21）**：`POST /api/gm/item-commands/preview` 向用户所有者取真实预览并保存
  5 分钟有效的待确认草稿；`POST /api/gm/item-commands/{commandId}/confirm` 回传预览摘要后同步执行。
  旧的 `POST /api/gm/item-commands` 固定返回 `PREVIEW_REQUIRED`；`GET .../{commandId}` 查结果、
  `POST .../{commandId}/retry` 按原身份/固定路径推进，`GET /api/gm/item-commands` 只列未定案命令。
  `PREVIEW` 不进入重试列表；确认需要 `GM_OPERATOR` 认证会话，不新增第二人审批要求。
  命令、完整载荷、投递路径、预览上下文及结果保存在 `platform_gm`.`gm_item_command`；
  管理库不可用就**不创建可派发命令**（503），真正的库存写入在游戏服；
- **运营参数（2026-11-27；2026-12-09 加「一键发布」）**：
  `GET /api/gm/config-params?table=` 看 base 与覆盖（`GM_VIEWER`），
  `PUT /api/gm/config-params/{table}/{key}` 设覆盖、`DELETE .../{table}/{key}` 撤销（`GM_OPERATOR`）。
  覆盖那条只写 `platform_config`.`config_override`，写要过 `gm.params.hotfix-keys`
  白名单（不在里面回 403 并说明「该键由导出管，需发版」）；**覆盖长期生效、没有到期时刻**
  （2026-12-10 删掉 `ExpireAtMs`），要恢复 base 只能显式撤销，列表会显示「写入时刻 · 已生效多久」；
  撤销不删行。**默认关闭**（`gm.params.enabled=false`），关着时接口不存在（404）。 **一键发布**（
  `POST /api/gm/config-params/publish`，`GM_OPERATOR`，默认关闭）：
  读一份 `params.jsonl`（上传 `file`，或 `path` 读 GM 主机上已有的文件，只允许
  `gm.params.publish.allowed-roots` 之内的路径），**整表替换** base：写变化行 + 删掉文件里没有的旧键 +
  一条 `config_param_publish` 记录，然后逐台调对端 `reload.config`（`params=true`）让游戏服立刻重读。 **默认 dry-run**
  （先看差量与被覆盖遮蔽的键）；`dryRun=false` 才写。`force=true` 表示
  「即使没有变化也通知」（补通知：参数已是最新、但有台服漏收通知时用，不写库）。
  `prune=true`（默认）= 整表替换（文件里没有的键删掉）；**只传单表时传 `prune=false`**，否则会删掉其它表的键。
  两个开关必须同时打开（`gm.params.publish.enabled` + `gm.params.enabled`），
  只开一个会在启动期失败并指名缺哪个键；
- **actor 额度扩容记录（2026-12-08）**：`GET /api/gm/actor-permits/expansions?module=&fromMs=&toMs=&limit=&offset=`
  （`GM_VIEWER`）。读 `platform_gm.actor_permit_expansion_log`（游戏服写的只追加表，每行一次已发生的扩容）。
  **只读、没有写入口**：扩容判据（本周期被额度挡回去的次数 > 0）只有运行 actor 的游戏进程里有，
  让 GM 改额度会造成「人工值」与「自动值」两个写者互相覆盖。默认最近 24 小时、每页 50 行，
  时间跨度上限 31 天（越界回 400）；`gm.audit.enabled=false`（没有运营库）时接口 404。
  边界与丢弃语义见 `docs/reference/database-schema.md` §4.6d；
- **内容表快照上传与生效（2026-12-07 上传；2026-12-09 加「切换生效并通知」）**：
  `POST /api/gm/config-tables`（`GM_OPERATOR`，multipart，一个 zip 或一组含 `manifest.jsonl` 的文件）→
  用与游戏服同一个 `ConfigManifest` 校验（清单在、每个文件字节数与 sha256 都对、zip 条目不越界），
  存到 `gm.config-tables.dir`；**配了 `gm.config-tables.jdbc.url` 时同时写 `platform_config.config_snapshot`**
  （`Env` 取 `gm.config-tables.env`），应答带服务器路径、快照前缀与**可粘贴的执行命令** `reload_tables <dir> persist`；
  `GET /api/gm/config-tables` 列出已入库快照（`GM_VIEWER`）；
  `POST /api/gm/config-tables/{snapshotId}/activate`（`GM_OPERATOR`）**只切库里的生效指针、不通知**
  —— 给「先切好、确认 `IsActive` 对了再通知」这条运维顺序；
  `POST /api/gm/config-tables/{snapshotId}/apply`（`GM_OPERATOR`）**一步完成线上替换**：
  先一条 SQL 切指针，再逐台调对端的 `reload.config`（context 带 `tablesSnapshotId`），
  应答是逐台结论（`ok/failed`，一台失败不影响其余台）。对端列表来自
  `gm.config-tables.apply.peers`（`host:port` 逗号分隔，空 = 只切库不通知），
  共用口令 `gm.config-tables.apply.token`，单台超时 `gm.config-tables.apply.deadline-ms`（默认 2000，必须为正）。
  **默认关闭**（`gm.config-tables.enabled=false`），关着时接口 404；
  配了 `gm.config-tables.jdbc.url` 却不配 `gm.config-tables.env` 会**拒绝启动**（不猜环境）； **热更边界（2026-12-10 明确，随应答
  `scopeNote` 一起回给页面）**：
  只替换**清单里列出的表**（当前 `currency` / `stuff`），其余策划配置还没纳入内容表产物，
  改它们仍要发版；而且只对**按库加载内容表**的进程生效（`configSource=db`，默认），
  `configSource=file` 的进程会回 `UNSUPPORTED_TABLES`，`apply` 的逐台结论里会附带
  「重试无效，请在目标服执行 `reload_tables <目录> persist`」这条处置建议；
- **读表刷库（2026-12-10）**：`POST /api/gm/table-reload`（`GM_OPERATOR`，multipart，一个或多个
  `<表名>.json`）。**文件名就是物理表名**（导出侧保证英文同名），一个活动可以有多张表、列数不同。
  逐表整表替换（一表一事务：`DELETE` + 批量 `INSERT`；`[]` = 清空该表），写入前做三重校验
  （表在 `gm.table-reload.tables` 白名单里、文件列都在目标表里存在、表的必填列都在文件里），
  任何一张表不过就**整体拒绝**；执行阶段逐表给 `ok/failed`，已提交的表不回滚。 **默认 dry-run**（先看每张表将写几行、删几行）。配置：
  `gm.table-reload.enabled`（默认 false）、
  `.jdbc.*`（目标库）、`.tables`（白名单，**空 = 一个都不许刷**）、`.max-bytes`；
  记录写 `platform_config.table_reload_log`（用 `gm.params.jdbc` 的连接池，所以两个开关必须同开）。
  边界与失败语义见 `gm/README.md` 与本包的 `package-info`；
- **奖励邮件（2026-12-13：RPC 指定玩家 + 全服模板；历史 outbox 保留）**：
    - `POST /api/gm/mails/direct`：body 含 `requestKey`、最多 100 个去重 `userIds`、**必填绝对
      `expireAtMs`**。逐人返回 `OK/DUPLICATE/SOURCE_CONFLICT/UNKNOWN`；不写 outbox。
      `UNKNOWN` 表示超时/断连/对端失败，可能已投递，只能按原键和原请求重试。
    - `POST /api/gm/mails/broadcasts`：`scopeType=ALL/ZONE/UNIT`、`scopeId`、`includeFuture`、
      `requestKey` 与邮件内容。模板和冻结原始区存 `platform_gm`，不逐人复制。
      `POST /api/gm/mails/broadcasts/{id}/terminate` 停止新领取，不追回物品；
      `GET /api/gm/mails/broadcasts/zones|units` 提供范围目录。
    - 历史接口：`POST /api/gm/mails` 仍写 outbox，供旧调用方和积压兼容；
      `POST /api/gm/mails/{outboxId}/withdraw` 只允许 `PENDING`；
      `GET /api/gm/mails?userId=` 与 `GET /api/gm/mails/{outboxId}` 查询历史受理行。
    - RPC 使用 `gm.item.peer.host/port/deadlineMs/token` 与 mainserver 通信，入站共用 peer token； **GM 只需配一个入口**
      ：入口进程本机路由表能解析收件人分片时本地投递，否则由 mainserver
      `PeerMailSendForwarder` 按拓扑把同一 `user.mail.send` 请求转到归属节点（路由失败回 `REJECTED`，
      转发/归属节点执行失败回 `UNKNOWN`，按原 `requestKey` 重试）。
      广播 ZONE/UNIT 需要 `gm.mail.resource-jdbc.*`（未配时可从 platform_gm URL 推导 resource）。
    - 普通邮件 `MailId` 由 `user_mail_seq` 持久发号；广播在玩家协议中为 `-broadcastId`。
      领取仍由游戏服 `MailboxService` 走 `grant → flushOwner → claim`，不直接改库存。
      三类邮件：`SYSTEM`（公告，不可撤回、允许无附件）/ `ACTIVITY`（默认 7 天）/
      `COMPENSATION`（默认 30 天）；**撤回只允许 `PENDING`**（已投递的邮件**不撤回**：
      玩家可能已经看到；也**不提供**删除已投递邮件的接口 —— 删除不可逆，风险远大于收益，
      真要清就用运维 SQL）； **每人邮箱上限由投递器在目标分片上判**（默认 500 封，`--mailbox-limit`）：超了不是拒收，
      而是投递成功后**按发送时间最早删「附件已领取 / 无附件」的邮件**；未领取的附件邮件一封都不删，
      全是这类时超过上限也照旧保存。在 GM 侧按 outbox 计数是错的 —— 玩家领完之后 outbox 仍非空；
      附件受 `gm.security.operators[*].scope` 白名单约束（与直发同一份规则）。 **默认关闭**（`gm.mail.enabled=false`
      ），关着时接口不存在（404）；
      开启后缺 `gm.mail.jdbc.url` 拒绝启动。 **历史 outbox 的身份是 `OutboxId`**（`gm.mail.node-id` + 应用侧生成，
      **同一环境内每个进程必须不同**）；广播 id 也由该生成器产生。玩家分片普通 `MailId`
      由 `user_mail_seq` 分配，不再使用 `MAX+1`；
- **跨服匹配队列只读查询（2026-12-27，A6-3a）**：`GET /api/gm/crossserver/match/queues` 列出当前匹配队列摘要
  （队列键 / 组 / 房型 / 评分桶 / 等待人数 / 队首等待时长），
  `GET /api/gm/crossserver/match/queues/entries?key=&limit=` 查看单个队列的成员明细
  （位置 / 玩家 / 区服 / 评分 / 入队时间 / 已等待）。**只读**（`SCAN` + `ZCARD` + `ZRANGE`，不提供改队列/解散），
  `GM_VIEWER` 可访问；参数错 400、队列不存在/已空 404、Redis 故障 503。
  **默认关闭**（`gm.crossserver.enabled=false`，关着时接口 404）；开启后缺 `gm.crossserver.redis.host`
  或端口越界启动期失败；`max-queues` / `max-entries` 限制扫描与返回条数，超限在应答里明确 `truncated=true`。
  房间 / 分片占用看「跨服战区」工作台，不新增跨服节点接口；强制解散等写操作留待 A6-3b。
- **口令摘要生成工具** `com.zyd.game.gm.tools.GmPasswordHash`；
- **跨域（2026-11-30）**：`gm.security.cors.allowed-origins` 显式列出前端来源
  （默认空 = 只接受同源 / 反向代理）；预检放行、允许 `Content-Type` 与 `X-XSRF-TOKEN` 头与凭据。
  前端（`gm-web`）登录一次后靠 `JSESSIONID` 会话 cookie 识别操作员，写请求另带 CSRF 令牌；
- **后端用例 286 条（2026-12-14，其中 28 条需要真库的按条件跳过）**：审计写入 11 + 查询参数 7 +
  控制器 6 + 真库审计 4（跳过）+ HTTP/认证/跨域面 24 + 操作员表拒绝路径 9 + 摘要工具 2 +
  版本对齐守卫 1 + 物品查询 4 + 发放命令 6 + 意图文本 5 + 受理状态机 12 + 发放接口 7 +
  真库命令表 7（跳过）+ 运营参数 18 + 邮件 8 + **部署包守卫 8** + **部署工具 11**。 **前端产物守卫 3 条在 `gm-web`**（构建期产物存在、
  `target/classes` 与生成目录一致、`config.js` 随产物发布）。

**改界面时**（前端在 `gm-web`，构建期由 `frontend-maven-plugin` 自动重建，不再手动 `npm run build`）：

```powershell
cd game-platform\gm-web\frontend
npm run dev      # 本地开发

# 产物重建：直接 Maven 构建（generate-resources 阶段自动执行 npm install + npm run build）
cd game-platform
mvn -pl gm-web clean install
```

部署见 [`gm-web/README.md`](../gm-web/README.md)。

**未完成**：权限范围（按区服/环境细分，当前发放与查询同属 `GM_VIEWER`/`GM_OPERATOR`）、
审批流、导出。表单登录与 CSRF 已于 2026-12-14 完成（Basic 认证已移除）。

## 生成口令摘要

部署包里用工具（推荐）：

```powershell
bin\gm-tool.bat hash 你的口令        # Linux: bin/gm-tool.sh hash 你的口令
# -> {bcrypt}$2a$10$....
```

直接从仓库的 jar 调（不经过部署包）也可以。发布件是 Spring Boot fat jar，业务类在
`BOOT-INF/classes` 里，**`java -cp gm.jar` 找不到入口类**；实测可用的调用方式
（`platform-results/2026-11-25_gm02-security/`）：

```powershell
java -Dloader.main=com.zyd.game.gm.tools.GmPasswordHash `
     -cp target/gm-1.0.0.jar org.springframework.boot.loader.launch.PropertiesLauncher '你的口令'
# -> {bcrypt}$2a$10$....
```

输出整串（含 `{bcrypt}`）原样填进 `gm.security.operators[*].password`，不要只取 `$2a$` 之后的部分。

## 构建与运行

```powershell
# 在 game-platform 下（聚合构建，一条命令构建全部；gm-web 与 gm 都会构建）
mvn install

# 只构建后端（不产出部署包）：cd gm; mvn package
# 要部署包（带 web/）：部署包取 gm-web 构建期生成的 target/dist，先在反应堆里一起构建
cd game-platform
mvn -pl gm-web,gm package

# 起进程（默认只监听 127.0.0.1:17000）
# 注意：不配操作员会拒绝启动，先看上面「生成口令摘要」
java -jar target/gm-1.0.0.jar `
  "--gm.security.operators[0].username=ops" `
  "--gm.security.operators[0].password={bcrypt}$2a$10$...." `
  "--gm.security.operators[0].roles[0]=GM_VIEWER"
```

验证：

```powershell
# 健康探针免认证
curl.exe http://127.0.0.1:17000/actuator/health

# 业务接口要凭据（不带凭据 401；角色不足 403）
curl.exe -u ops:你的口令 http://127.0.0.1:17000/api/gm/info
```

## 部署包（真实部署用这个）

脚本与模板统一放在模块根的 [`tools/`](tools/)（`tools/bin` 启动脚本、`tools/conf` 模板、
`tools/nginx` 样例、`tools/README.md` 部署说明），`mvn package` 把它们映射进包里的
`bin/` 与包根（描述文件 `src/main/assembly/assembly.xml`）：

```text
target/gm-1.0.0-deploy.zip        （也有 .tar.gz 与解压好的目录）
  gm-deploy/
    gm.jar                       后端 fat jar（固定名，脚本不依赖版本号）
    bin/gm.bat   bin/gm.sh       起后端（薄脚本）
    bin/gm-tool.bat  .sh         部署工具：init / hash / check
    conf/application.yml.example 配置模板（手工维护时的参考）
    web/                         前端静态站点（gm-web 构建产物 target/dist）
    nginx/gm.conf.example        同源站点样例
    README.md                    部署说明
    LICENSE / NOTICE / THIRD-PARTY-LICENSES.md / COMMERCIAL-LICENSE.md / EPL-2.0.txt
    LGPL-2.1.txt / THIRD-PARTY-SOURCES.md
    third-party-sources/mariadb-java-client-3.5.11-sources.jar
```

两步（解压后）：

```powershell
# 1) 初始化：生成 {bcrypt} 摘要并写出 conf\application.yml（只做一次）
#    口令含空格或 cmd 特殊字符（& | ^ < >）时用双引号括起来
bin\gm-tool.bat init --password=你的口令

# 2) 起进程
bin\gm.bat
```

`gm-tool` 的其它用法：`init --cors-origin=...`（跨域部署）、
`init --audit-url=... --audit-user=... --audit-password=...`（审计库）、
`init --password-hash=...`（不传明文）、`hash <口令>`、`check`、`--force`。
`init` 先用服务端同一套规则校验，再写文件 —— 「初始化成功」等于「进程起得来」；
没给 `--audit-url` 时显式关闭审计并打 WARN（生产必须配）。
细节见 [`tools/README.md`](tools/README.md)。

脚本只做「定位部署根 → 拼 JVM 选项 → 交给 `java -jar gm.jar`」，
配置一律走 `--spring.config.additional-location=file:conf/`；
`.bat` 是纯 ASCII（cmd 按 OEM 代码页读，中文会毁掉脚本），`.sh` 是 LF。
守卫用例 `DeployKitTest`（8 条）守着：描述文件引用的目录都存在、脚本确实来自 `tools/`
且映射成 `bin/`、注释里没有 `--`、`.bat` 无中文、`.sh` 无 CRLF、启动脚本指向
`gm.jar` 与 `conf/`、部署工具走 `GmDeploy` + `PropertiesLauncher`、
配置模板是合法 YAML 且带操作员表与 CORS、nginx 样例反代 `/api`；
`GmDeployTest`（11 条）守着 init/hash/check 的行为。

部署包里的 `web/` 与 `gm-web` 是同一份产物（构建期由 `gm-web` 生成到 `target/dist`）：单机部署时一个包解压即用；
前后端分开部署时把 `web/` 单独拷到静态托管机即可（见 [`gm-web/README.md`](../gm-web/README.md)）。

## 前端怎么连上来（同源代理 vs 跨域）

前端是独立部署件（`gm-web`），有两种接法，**优先第一种**：

| 接法             | 前端 `config.js`                               | 后端 `GM_CORS_ALLOWED_ORIGINS`                | 说明                                                                                                                              |
|------------------|------------------------------------------------|-----------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------|
| **同源（推荐）** | 留空                                           | 留空                                          | nginx 同一个站点：`/` 与 `/assets/**` 指向前端目录，`/api` 与 `/actuator` 反代到 `127.0.0.1:17000`。不需要跨域，也不需要放宽 CORS |
| 跨域             | 后端完整来源，例如 `http://gm-api.example.com` | 前端的完整来源，例如 `https://gm.example.com` | 必须两边都配：只配一边的表现是「预检没有 ACAO 头」或「403 Invalid CORS request」                                                  |

跨域时浏览器会先发预检（前端写请求带 `Content-Type` 与 `X-XSRF-TOKEN` 头，都是非简单头）。
后端只放行配置里列出的来源，**默认一个都不放行** —— 管理端不放宽边界是默认姿态。

**会话 cookie 的 SameSite（2026-12-14）**：默认 `lax`，即「同站跨源」（子域或不同端口）即可正常携带会话；
完全跨站部署才需要 `GM_SESSION_COOKIE_SAME_SITE=none` 且 `GM_SESSION_COOKIE_SECURE=true`（必须 HTTPS）。
在纯 HTTP 下把 `secure` 置 true，浏览器会直接丢弃 cookie，现象是「登录返回 200，下一个请求仍 401」。

nginx 同源示例：

```nginx
server {
  listen 443 ssl;
  server_name gm.example.com;
  root /srv/gm-web;            # gm-web 构建产物（或解压 gm-web-1.0.0.jar）
  location / { try_files $uri $uri/ /index.html; }
  location /api/      { proxy_pass http://127.0.0.1:17000; }
  location /actuator/ { proxy_pass http://127.0.0.1:17000; }
}
```

> 本进程**不再有 `/` 页面**：带凭据访问 `/` 会得到 403（`anyRequest().denyAll()`），
> 这是刻意的，用来防止「把静态托管又塞回后端」。

## 配置键

| 键                                            | 默认                     | 说明                                                                                                                                                     |
|-----------------------------------------------|--------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------|
| `GM_BIND_ADDRESS`                             | `127.0.0.1`              | 监听地址。**默认只监听回环**：管理端直接对外等于把后门挂在公网                                                                                           |
| `GM_PORT`                                     | `17000`                  | 监听端口                                                                                                                                                 |
| `GM_CORS_ALLOWED_ORIGINS`                     | 空（**不放行任何跨域**） | 允许跨域访问的前端来源，逗号分隔，写完整来源（协议 + 主机 + 端口，不含路径），**不能写 `*`**（带凭据的跨域请求不接受通配）。留空 = 只接受同源 / 反向代理 |
| `gm.security.operators`                       | **无默认**               | 操作员表；**缺这项进程拒绝启动**（fail-closed）                                                                                                          |
| `gm.security.operators[*].username`           | —                        | 登录名，不允许重复                                                                                                                                       |
| `gm.security.operators[*].password`           | —                        | 只接受 `{bcrypt}$2a$...` 摘要；明文与 `{noop}` 都会被拒                                                                                                  |
| `gm.security.operators[*].roles`              | —                        | 角色名，**不写 `ROLE_` 前缀**（框架会自动补）。`GM_VIEWER` = 只读查询；`GM_OPERATOR` = 可预览、确认、重试物品命令。只读角色**不能**写入                  |
| `GM_AUDIT_ENABLED`                            | `true`                   | 是否记审计。关掉等于放弃追责能力，启动日志会留一条 WARN                                                                                                  |
| `GM_AUDIT_DB_URL`                             | **无默认**               | GM 管理库（`platform_gm`）的 JDBC URL；`enabled=true` 时缺它就**拒绝启动**                                                                               |
| `GM_AUDIT_DB_USER` / `GM_AUDIT_DB_PASSWORD`   | —                        | 库账号。**口令不进仓库**，只用环境变量                                                                                                                   |
| `GM_AUDIT_DB_DRIVER`                          | 空                       | 驱动类名；留空按 URL 自动发现。仓库不声明 GPL 的 MySQL 驱动，由部署方提供                                                                                |
| `GM_ITEM_PEER_HOST`                           | **无默认**               | 游戏服互调地址。不配 = 物品快照/发放预览回 `503 ITEM_PEER_NOT_CONFIGURED`，**不是**空背包或本地假预览                                                    |
| `GM_ITEM_PEER_PORT`                           | `0`                      | 对端互调端口；配了 host 就必须有效，否则启动报错                                                                                                         |
| `GM_ITEM_PEER_DEADLINE_MS`                    | `2000`                   | 单次查询超时；不提供「无限等」                                                                                                                           |
| `GM_ITEM_PEER_TOKEN`                          | 空                       | 出站口令；对端配了 `userCall.token` 时必须一致（否则对端回 `BAD_TOKEN`）                                                                                 |
| `GM_PARAMS_ENABLED`                           | `false`                  | 是否启用运营参数管理。**关着时接口不存在（404）**                                                                                                        |
| `GM_PARAMS_ENV`                               | **无默认**               | 环境名（`config_param.Env`）；启用时必填                                                                                                                 |
| `GM_PARAMS_DB_URL`                            | **无默认**               | `platform_config` 库的 JDBC URL；启用时缺它就**拒绝启动**                                                                                                |
| `GM_PARAMS_DB_USER` / `GM_PARAMS_DB_PASSWORD` | —                        | 库账号。**口令不进仓库**，只用环境变量                                                                                                                   |
| `GM_PARAMS_DB_DRIVER`                         | 空                       | 驱动类名；留空按 URL 自动发现                                                                                                                            |
| `GM_PARAMS_HOTFIX_KEYS`                       | 空（**一个都不许改**）   | 允许 GM 热改的键，逗号分隔，形如 `activity.openCost` 或 `item.flushIntervalMs`。空 = 所有写请求 403                                                      |
| `GM_PARAMS_DEFAULT_EXPIRE_MS`                 | `86400000`（24 小时）    | 请求没给到期时刻时用多久                                                                                                                                 |
| `GM_PARAMS_MAX_EXPIRE_MS`                     | `2592000000`（30 天）    | 到期时刻上限。没有上限时「临时」覆盖可以写成 100 年后到期                                                                                                |
| `GM_CROSSSERVER_ENABLED`                      | `false`                  | 是否启用跨服匹配队列只读查询；关着时 `/api/gm/crossserver/**` 404                                                                                       |
| `GM_CROSSSERVER_REDIS_HOST` / `_PORT` / `_DB` | 无 / `6379` / `0`        | 匹配队列 Redis（与跨服 `matchQueue.redis.*` 同一实例与逻辑库）；启用时缺 host 或端口越界启动期失败                                                      |
| `GM_CROSSSERVER_MAX_QUEUES`                   | `200`（上限 1000）       | 队列列表一次最多扫出的队列键数；达到上限时应答 `truncated=true`                                                                                          |
| `GM_CROSSSERVER_MAX_ENTRIES`                  | `100`（上限 500）        | 单个队列详情最多返回的成员条数；超出时 `truncated=true`                                                                                                  |
| `gm.version`                                  | 由 Maven 资源过滤注入    | 构建版本，**不要手改**；它是「这个进程跑的是哪个构建」的唯一来源                                                                                         |

## 审计

每条请求一行写进 `platform_gm`.`gm_audit_log`（DDL：`db/schema/13-platform_gm.schema.sql`，
清单：`docs/reference/database-schema.md` §4.6d）。**被拒绝的请求也记** —— 连续 401 是口令爆破，
连续 403 是越权试探，只记成功请求等于把这两类信号丢掉。

两条方向相反的失败政策（别记混）：

| 场景                             | 行为            | 为什么                                     |
|----------------------------------|-----------------|--------------------------------------------|
| 开了审计但没配 `GM_AUDIT_DB_URL` | 拒绝启动        | 「以为在记、其实没记」比不记更危险         |
| 运行期写库失败                   | WARN + 照常响应 | 库挂了的时候更需要能问「我连的是哪个构建」 |

审计过滤器在 **CSRF 与认证之前**：放到之后会漏掉口令错误的 401 与被 CSRF 拒绝的 403。
实测证据与 1:1 注入验证见 `platform-results/2026-11-25_gm03-audit/`。

**只跳过健康探针**（`GmAuditProperties.DEFAULT_SKIP_PATHS` = `/actuator/health`）。
2026-11-30 前后端拆分后，页面与静态资源不再经过本进程，到达这里的请求都是接口调用，
每一条都携带「谁做了什么」，不该再跳过。原来「打开页面」那条信号，现在体现为第一条
API 调用（通常是 `GET /api/gm/info`），它同样落在审计里。
守卫用例 `AuditFilterTest.skipsOnlyTheHealthProbe`（1:1：把 `/api/gm/info` 加回跳过列表 → 该条红）。

已知边界：`ClientIp` 记的是 `getRemoteAddr()`，反向代理后是**代理地址**。
要拿到真实 IP 必须显式配置「信任哪些代理」再解析 `X-Forwarded-For` ——
无条件信任这个头等于让任何人伪造来源，所以没有做。

## 审计查询

```powershell
curl.exe -u ops:口令 "http://127.0.0.1:17000/api/gm/audit?limit=20"
curl.exe -u ops:口令 "http://127.0.0.1:17000/api/gm/audit?operator=ops&outcome=forbidden"
```

| 参数              | 默认         | 约束                                                                                               |
|-------------------|--------------|----------------------------------------------------------------------------------------------------|
| `operator`        | 不过滤       | 空白视为不过滤                                                                                     |
| `outcome`         | 不过滤       | `OK` / `UNAUTHENTICATED` / `FORBIDDEN` / `CLIENT_ERROR` / `SERVER_ERROR` / `UNKNOWN`，大小写不敏感 |
| `fromMs` / `toMs` | 最近 24 小时 | 跨度 > 31 天回 **400**（不静默截断）                                                               |
| `limit`           | 50           | 夹到 `[1, 200]`                                                                                    |
| `offset`          | 0            | 负数按 0                                                                                           |

结果按 `Id` 倒序。`hasMore` 的意思是「可能还有」：本页取满 `limit` 即为 true，
所以最后一页恰好整页时会多一次空翻页 —— 换来不必对只增不改的表做全表 `COUNT(*)`。 **审计查询自己也会被审计**
，但它在响应返回之后才落库，因此不出现在自己的结果里。

审计关掉（`GM_AUDIT_ENABLED=false`）时本接口**不存在**，访问得到 404 ——
那表示「这个部署没开审计」，不是接口写错。

## 运营参数

`config_param`（base，**只由导出流程写**）与 `config_override`（GM 的临时覆盖）合成生效值：
`生效值 = override ?? base`。口径见 `docs/reference/config-strategy.md` §9，表结构见
`docs/reference/database-schema.md` §4.6e，读取侧实现见 `misc` 的 `com.zyd.game.misc.configparam`。

```powershell
# 看参数（GM_VIEWER）：base → 覆盖 → 谁/为什么/何时到期
curl.exe -u viewer:口令 "http://127.0.0.1:17000/api/gm/config-params?table=activity"

# 设覆盖（GM_OPERATOR）；不给 expireAtMs 就是 24 小时
curl.exe -u ops:口令 -X PUT -H "Content-Type: application/json" `
  -d '{\"value\":\"180\",\"reason\":\"工单 A-1\"}' `
  "http://127.0.0.1:17000/api/gm/config-params/activity/openCost"

# 撤销（回到 base，行保留）
curl.exe -u ops:口令 -X DELETE "http://127.0.0.1:17000/api/gm/config-params/activity/openCost"
```

四条规则（都由工具强制，不靠自觉）：

| 规则                                 | 行为                                                                                | 为什么                                                                              |
|--------------------------------------|-------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------|
| 写要过白名单                         | 不在 `gm.params.hotfix-keys` → **403** + `HOTFIX_NOT_ALLOWED`，消息里列出允许改的键 | 「哪些参数能热改」是策划的决定；默认放行等于让 GM 能改任何参数                      |
| 撤销不看白名单                       | 永远允许                                                                            | 撤销只会让参数回到 base，风险是负的；键被移出白名单后禁止撤销，等于让旧覆盖永远生效 |
| 到期时刻必填（可缺省 24h）且 ≤ 30 天 | 越界 → **400**                                                                      | 「永不到期」正是这一列要防的事；没有上限时「临时」覆盖可以写成 100 年后到期         |
| 撤销不删行                           | `IsActive=0`                                                                        | 覆盖表是「谁在什么时候改过什么」的记录，删行等于销毁证据                            |

**失败码**：403 = 不该由 GM 改；400 = 参数非法（值缺失 / 到期越界 / 原因超 255 字符）；
404 = 撤销时本来就没有生效覆盖（幂等，但要让人知道「没改到」）；
404（GET/PUT 整条路径）= 这个部署没开参数管理。

**实测（2026-11-27，真 fat jar + 真库）**：`dev` 环境有一条 base `activity.openCost=200`，
白名单只放 `activity.openCost`：

- 无凭据 GET → **401**；带凭据 GET → `effectiveValue=200, overridden=false`；
- PUT `{"value":"180","reason":"e2e"}` → 返回 `effectiveValue=180, overridden=true, operator=ops`，
  `expireAtMs` = 现在 +24h；
- PUT 到白名单外的 `activity.dropRate` → **403**，消息带「当前允许热改的键：[activity.openCost]」；
- DELETE → 回到 `effectiveValue=200, overridden=false`；再 DELETE → **404**；
- 库里最后是 **1 行** `IsActive=0`（撤销不删行）。

## 与 game-platform 父 pom 的关系（改 pom 前必读）

本模块的 `<parent>` 是 `spring-boot-starter-parent:4.2.1`，**不是** `game-platform`。
原因与代价写在 `pom.xml` 顶部注释里，摘要：

- game-platform 父 pom 钉 `slf4j-api 1.7.36` / `log4j2 2.17.2`，Boot 4.2 要求 slf4j 2.x，
  两者混搭在**启动期**崩（`NoClassDefFoundError: StatusLogger`），不是编译失败； **2026-12-01 更新**：game-platform 已升到
  `slf4j-api 2.0.20` + `log4j2 2.26.1`（与 Boot 4.2 对齐），
  混搭障碍消失；GM 仍保持 Boot 父 pom（版本治理单一来源 + 回归要重做启动验证），
  见 `pom.xml` 顶部的「2026-12-01 更新」段；
- 因此 GM 的第三方版本由 Boot 父层治理；GM 里不要再单独钉第三方版本；
- GM 引用自有模块用 `project.version`，所以 **GM 的 version 必须等于 game-platform 父 pom 的 version**
  （当前都是 `1.0.0`）。守卫：`GmVersionAlignmentTest`。

本模块**没有 `module-info.java`**：Spring Boot 与 JPMS 组合需要成片的 `opens`/`requires`，
而 GM 不向其它模块导出任何包，module-path 上零收益。

## 相关文档

| 想知道什么                             | 看哪里                                                                     |
|----------------------------------------|----------------------------------------------------------------------------|
| 前端怎么构建、怎么部署、运行时配置在哪 | [`gm-web/README.md`](../gm-web/README.md)                                  |
| GM 为什么这样切、与物品系统的边界      | `docs/plans/todo/platform-refactor-plan-13-gm-and-item.md`（原任务书 §13） |
| 物品系统设计范围、GM 发放与原子性约束  | `archive/plans/done/generic-item-system-2026-11-24.md`                        |
| 框架兼容实验的过程与证据               | `platform-results/2026-11-25_springboot-gm-probe/`                         |
| GM01 壳的构建与真进程验证              | `platform-results/2026-11-25_gm01-skeleton/`                               |
