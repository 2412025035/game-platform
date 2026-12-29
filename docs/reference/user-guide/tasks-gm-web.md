# 使用手册 §4.3：GM 管理端（gm 后端 + gm-web 前端）

> **来源（2026-12-29 重组）**：原 `docs/reference/user-guide.md` §4.3，正文原样迁移，小节号沿用。
> 入口与目录见 `docs/reference/user-guide.md`。

### 4.3 GM 管理端（`game-platform/gm` 后端 + `game-platform/gm-web` 前端，两个部署件）

**这不是上面那条 admin 通道**，两者不要混：admin 通道是游戏服内部的一条 TCP 协议，
面向运维脚本；GM 是独立进程（Spring Boot），面向人，管操作员身份、权限范围与操作记录。
两条入口将来调用同一套应用服务，不各写一份踢人/物品规则。

**前后端分离（2026-11-30）**：后端 `gm` 是纯 API（`gm-1.0.0.jar`），
前端 `gm-web` 是独立静态站点（`gm-web-1.0.0.jar` / 构建产物 `gm-web/target/dist/`）。
后端**不再托管 `/` 与 `/assets/**`**；前端登录表单收集口令，按 `Authorization` 头逐请求发送。

```powershell
# 起进程（默认只监听回环）。注意：不配操作员会拒绝启动
java -jar gm-1.0.0.jar `
  "--gm.security.operators[0].username=ops" `
  "--gm.security.operators[0].password={bcrypt}$2a$10$...." `
  "--gm.security.operators[0].roles[0]=GM_VIEWER"

# 健康探针免认证；业务接口要凭据
curl.exe http://127.0.0.1:17000/actuator/health
curl.exe -u ops:你的口令 http://127.0.0.1:17000/api/gm/info
```

**口令摘要怎么生成**（发布件是 Spring Boot fat jar，`java -cp gm.jar` 找不到入口类）：

```powershell
java -Dloader.main=com.zyd.game.gm.tools.GmPasswordHash `
     -cp gm-1.0.0.jar org.springframework.boot.loader.launch.PropertiesLauncher '你的口令'
# -> {bcrypt}$2a$10$....   （整串含 {bcrypt} 原样填进配置）
```

配置键：

| 键 | 默认 | 说明 |
|---|---|---|
| `GM_BIND_ADDRESS` | `127.0.0.1` | 监听地址。**默认只监听回环**：管理端直接对外等于把后门挂在公网；远程暴露必须显式改，并放在受控 TLS 入口之后 |
| `GM_PORT` | `17000` | 监听端口 |
| `GM_CORS_ALLOWED_ORIGINS` | 空（**不放行任何跨域**） | 前端独立部署在不同来源时，列出前端的完整来源（协议 + 主机 + 端口，不含路径），逗号分隔，**不能写 `*`**。留空 = 只接受同源 / 反向代理（推荐用 nginx 同源，见 `gm-web/README.md`） |
| `gm.security.operators[*].username` | **无默认** | 操作员；**缺整组配置进程拒绝启动**（fail-closed，不存在「无认证」模式） |
| `gm.security.operators[*].password` | **无默认** | 只接受 `{bcrypt}$2a$...`；明文与 `{noop}` 都在启动期被拒 |
| `gm.security.operators[*].roles` | **无默认** | 角色名**不带 `ROLE_` 前缀**（框架自动补）；`GM_VIEWER` = 全局只读，`GM_OPERATOR` = 可发起物品发放（`/api/gm/item-commands`）与发/撤回邮件（`/api/gm/mails`）。只读角色**不能**发放，运维要两样都配（`GM_OPERATOR` **不隐含** `GM_VIEWER`：只配前者时连邮件列表都会 403） |
| `GM_AUDIT_ENABLED` | `true` | 是否记审计。关掉等于放弃追责能力，启动日志留 WARN |
| `GM_AUDIT_DB_URL` | **无默认** | GM 管理库（`platform_gm`）JDBC URL；`enabled=true` 时缺它就**拒绝启动** |
| `GM_AUDIT_DB_USER` / `GM_AUDIT_DB_PASSWORD` | — | 库账号；口令只用环境变量注入，不进仓库 |
| `GM_AUDIT_DB_DRIVER` | 空 | 驱动类名；留空按 URL 自动发现（仓库不声明 GPL 的 MySQL 驱动） |

**审计**：每条请求一行写进 `platform_gm`.`gm_audit_log`，**被拒绝的请求也记**
（连续 401 是爆破、连续 403 是越权试探）。审计过滤器在 Basic 认证之前 ——
放到之后会漏掉口令错误的 401。失败政策有两条方向相反的规则：缺配置拒绝启动，
运行期写库失败只告警。细节与实测见 `gm/docs/frontend-and-config.md` 的「审计」一节。

**接口现状**：`/api/gm/info`（构建与运行环境）、`/api/gm/audit`（操作记录查询）、
`/api/gm/users/{userId}/items`（用户物品快照，经 RPC 问游戏服），都要 `GM_VIEWER`。
未实现的接口返回 404，未登记的路径返回 403（默认 `denyAll`，新增能力必须显式登记）。
遇到 401 先看凭据，遇到 403 先看角色与路径登记 —— 两者含义不同。

**界面（`gm-web`，2026-11-30 拆成独立模块）**：页面不再由后端提供。
部署用后端模块产出的部署包（`mvn package` → `game-platform/gm/target/gm-1.0.0-deploy.zip`），
包里已经带了 `web/`、启动脚本、配置模板与 nginx 样例：

```powershell
# 解压后两步
bin\gm-tool.bat init --password=你的口令   # 1) 生成 {bcrypt} 摘要并写出 conf\application.yml（只做一次）
bin\gm.bat                                 # 2) 起后端（默认 127.0.0.1:17000）
```

跨域部署加 `--cors-origin=前端来源`；有审计库加 `--audit-url=... --audit-user=... --audit-password=...`
（不给就显式关闭审计并告警）。`bin\gm-tool.bat check` 检查部署布局与配置，
`hash <口令>` 单独生成摘要，`--force` 覆盖已有配置。脚本与模板在模块根的 `game-platform/gm/tools/`。

前端同源（推荐）：nginx 的 `root` 指向包里的 `web/`，`/api` 与 `/actuator/health`
反代到 `127.0.0.1:17000`（样例 `nginx/gm.conf.example`）。前后端不同来源时，
改 `web/config.js` 的 `window.__GM_API_BASE__` + 后端 `GM_CORS_ALLOWED_ORIGINS`，两边都要配。
单独分发前端时：`cd /srv/gm-web ; jar xf gm-web-1.0.0.jar`。
细节见 `gm/docs/status-and-deploy.md` 的「部署包」与 `gm-web/README.md`。

六个页面：概览、操作记录（可筛选/翻页）、用户物品（按 userId 查快照）、物品发放
（发起 + 按命令 id 查询/重试 + 未定案清单）、运营参数、邮件（发信 / 按玩家查邮箱 / 撤回），
外加默认关闭的「内容表」「跨服战区」两页（见下）。
登录表单收集操作员口令，
存 sessionStorage，按 `Authorization` 头逐请求发送；口令错误或凭据失效时自动回到登录页。
前端是 Vue + Element Plus，**构建产物由 Maven 构建期生成**（`frontend-maven-plugin`，构建机需要网络；部署机不需要 node）。
界面支持**中文 / English** 切换（默认中文，登录页与顶栏都有语言选择，选择存在浏览器
`localStorage` 的 `gm.locale`；Element Plus 组件文案跟随同一语言）。
**前后端不同来源**时：改前端部署目录里的 `config.js`（`window.__GM_API_BASE__`）+
后端 `GM_CORS_ALLOWED_ORIGINS`，两边都要配。细节见 `gm-web/README.md`。

物品查询的三条失败（回 **503 + 原因码**，绝不回空列表）：
`ITEM_PEER_NOT_CONFIGURED`（没配 `gm.item.peer.host`）、`ITEM_PEER_UNREACHABLE`（连不上/超时）、
`ITEM_PEER_REJECTED`（对端拒绝，例如它没配物品库或口令不对）。空 `rows` 只表示
「这个用户没有物品行」，**不代表**用户不存在、也不代表查询失败。

**物品发放**（`/api/gm/item-commands`，2026-12-21 完成两步预览确认）：GM 先向游戏服用户所有者取
真实预览，操作员核对后确认；真正的库存写入由 `user.item.grant` 完成。待确认预览与受理意图
保存在 `platform_gm`.`gm_item_command`，**管理库不可用就不创建可派发命令**。预览默认 5 分钟有效；
确认由具备 `GM_OPERATOR` 权限的认证会话完成，不要求另一名审批人。

| 方法 / 路径 | 作用 |
|---|---|
| `POST /api/gm/item-commands/preview` | 取所有者真实预览并持久化 `PREVIEW` 草稿。体：`{"userId":7,"reason":"GM_GRANT","items":[{"type":"currency","defineId":1,"amount":500}]}`。**不含 `commandId`、`operator`、投递路径或修订**：身份与上下文由服务端生成/读取 |
| `POST /api/gm/item-commands/{commandId}/confirm` | 确认并同步尝试执行。体：`{"previewDigest":"<预览返回的摘要>"}`。摘要、状态、有效期由服务端条件核验；命令 id 和投递路径不变 |
| `POST /api/gm/item-commands` | 旧一步提交入口固定返回 **409 `PREVIEW_REQUIRED`**；不能绕过预览确认 |
| `GET /api/gm/item-commands/{commandId}` | 按身份查结果 |
| `POST /api/gm/item-commands/{commandId}/retry` | 按原身份和首次确认的固定路径推进。`PREVIEW` 不可 retry；终态不重发；`PROCESSING` 且租约（60 秒）未过期也不重发 |
| `GET /api/gm/item-commands?limit=100` | 列出未定案的命令（启动恢复看这里，**不自动重放**） |

预览返回 `deliveryPath`（`INVENTORY` / `MAIL`）、当前余额、预计实发、溢出/折算、缓存实例与修订、
定义摘要、`previewDigest` 和失效时刻；`MAIL` 表示附件进入邮箱、领取时再按当时定义与上限处理。
`PREVIEW_STALE` 以 `status=REJECTED` 返回，`PREVIEW_EXPIRED` / 摘要冲突以 409 返回；
这些情况都不可继续确认，须重新预览。

返回体的 `status` 是推进状态：`PREVIEW`（待确认，不进入重试清单）、`ACCEPTED`（已确认、待派发）、
`PROCESSING`、`COMMITTED`（**游戏服已成功定案**）、`REJECTED`（确定没执行，**不重试**）、`UNKNOWN`
（没拿到结论，按原 `commandId` 再查/重试 —— 换 id 重发会重复发放）。
`COMMITTED + SUCCESS` 表示在线库存变更已在所有者内存快照发布；`COMMITTED + MAILED`
表示离线发放已写入邮件、等待玩家领取；幂等重放也回 `COMMITTED`，不会重复改余额。
`COMMITTED` 不等于「在线库存与命令记录已写进库」：物品写走游戏服自己的批量刷库节奏（默认 1 秒），
进程崩溃最多丢「刷库间隔 + 节拍」内的变更（正常关服不丢，见 `mainserver/docs/own-engine-deployment.md`）；
`MAILED` 则以邮件已入库为准。
业务拒绝是 **HTTP 200 + `status=REJECTED`**，不是 4xx/5xx；只有参数非法（400）与
依赖不可用（503，原因码含 `ITEM_COMMAND_STORE_NOT_CONFIGURED` / `ITEM_PEER_*`）才是错误状态。

**内容表上传与生效**（`/api/gm/config-tables`，2026-12-07 上传 / 2026-12-09 加「切换生效并通知」，
**默认关闭**：`gm.config-tables.enabled=false` 时接口 404、页面不可用）：

| 方法 / 路径 | 作用 |
|---|---|
| `POST /api/gm/config-tables` | 上传一份目录产物（zip，或含 `manifest.jsonl` 的一组文件）。服务端用**与游戏服同一个** `ConfigManifest` 校验（清单在、每个文件字节数与 sha256 都对、zip 条目不许越界），存到 `gm.config-tables.dir`；配了库时同时写 `platform_config.config_snapshot`。应答含 `snapshotId`（清单哈希的前 12 位，页面显示用的短句柄）、`fullSnapshotId`（完整 64 位，`activate`/`apply` 用它）、`applyCommand`（在目标服手工执行的等价命令）、`scopeNote`（**热更边界**，见下） |
| `GET /api/gm/config-tables` | 列出已入库快照（新的在前） |
| `POST /api/gm/config-tables/{snapshotId}/activate` | **只切库里的生效指针**，不通知游戏服。给「先切好、确认 `IsActive` 对了再通知」这条顺序 |
| `POST /api/gm/config-tables/{snapshotId}/apply` | **一步完成线上替换**：先一条 SQL 切指针，再逐台调对端 `reload.config`（context 带 `tablesSnapshotId`）。应答是逐台结论，一台失败不影响其余台 |
> **热更边界（2026-12-10 明确）** —— 别把「上传成功」读成「所有策划配置都热更了」：
>
> 1. **只替换清单里的表**：当前只有 `currency` / `stuff`（`manifest.jsonl` 里列出的）。其余策划配置还没纳入内容表产物，改它们仍要发版。
> 2. **只对按库加载的进程生效**：`configSource=db`（默认）的进程能按 `tablesSnapshotId` 从库取；`configSource=file` 的进程会回 `UNSUPPORTED_TABLES`，`apply` 的逐台结论里会带上「重试无效，请在目标服执行 `reload_tables <目录> persist`」。
> 3. 边界文本由服务端随应答回（`scopeNote`），页面顶部横幅直接显示 —— 前端不硬编码，避免两边漂移。

配置键：

| 键 | 默认 | 说明 |
|---|---|---|
| `gm.config-tables.enabled` | `false` | 总开关；关着时接口不存在 |
| `gm.config-tables.dir` | `${user.dir}/gm-config-tables` | 上传落盘目录（只落盘、不配库时用；也是「拿来给 `reload_tables` 手工执行」的来源） |
| `gm.config-tables.max-bytes` | `10485760` | 整次上传的内容上限（所有文件字节数之和）；必须为正 |
| `gm.config-tables.env` | **无默认** | 快照属于哪个环境（`dev`/`test`/`prod`）。**配了 jdbc 却不配它就拒绝启动** —— 环境不能猜 |
| `gm.config-tables.jdbc.url` / `.username` / `.password` | 空 | 快照库（`platform_config`）。留空 = 只落本地目录（老行为），此时 `activate`/`apply` 不可用 |
| `gm.config-tables.apply.peers` | 空 | 要被通知的游戏服，`host:port` 逗号分隔。空 = `apply` 只切库不通知（逐台结论为空列表，不是失败） |
| `gm.config-tables.apply.token` | 空 | 与对端共用的口令；空 = 不带口令（对端没开校验时可用） |
| `gm.config-tables.apply.deadline-ms` | `2000` | 单台通知超时；必须为正 |

游戏服侧的对应开关：默认**从库读内容表**（`configSource=db`，见 §3.5），所以 `apply` 之后
对端只需重新按 `tablesSnapshotId` 读库、解包、校验、原子替换；**通知失败不回退指针** ——
库里的生效指针已经改了，那一台要么重试 `apply`（换成同一 `snapshotId` 即可，重复调用安全），
要么在目标服手工执行应答里的 `reload_tables <dir> persist`。

**运营参数一键发布**（`/api/gm/config-params/publish`，2026-12-09 加，**默认关闭**）：

| 方法 / 路径 | 作用 |
|---|---|
| `POST /api/gm/config-params/publish` | 读一份 `params.jsonl`（`file` 上传，或 `path` 读 GM 主机上已有的文件），**整表替换** base：写变化行 + 删掉文件里没有的旧键 + 一条 `config_param_publish` 记录，然后逐台调对端 `reload.config`（`params=true`）让游戏服立刻重读参数 |

要点：

- **默认 `dryRun=true`**：只算差量（新增 / 修改 / 未变 / **将要删除**）并列出「被 GM 覆盖遮蔽的键」，**不写库**；
  确认后同一份文件再发一次 `dryRun=false`。
- **默认 `prune=true`（整表替换）**：文件就是「这个环境现在应该有哪些键」的完整答案，
  库里多出来的旧键（下线活动、废弃开关）会被删掉 —— 不删的话它永远生效，而没人看得出来是残留。
  **只上传一张表的文件时必须传 `prune=false`**，否则会删掉其它表的键。
- **只写变化行**：值没变的行不碰 `UpdatedAtMs`；整份文件都没变、也没有要删的键时**不占批次号、也不通知**。
- **补通知**：`force=true` 让「没有变化也通知」—— 用于「参数已经是最新的，但有台服没收到上一次通知」；
  它不写库，只换一个 `requestId` 重新通知（对端据此重读一次参数）。
- 应答字段：`applied`、`parsed/inserted/updated/unchanged/deleted`、`deletedKeys`（最多列 50 条）、
  `prune`、`batchVersion`（没写库时为 null）、`masked`（被覆盖遮蔽，写了也不会立刻生效）、
  `peers`（逐台结论；一台失败不影响其余台）。
- `file` 与 `path` 只能给一个；`path` 只允许 `gm.params.publish.allowed-roots` 之内的文件。
- 应答字段：`applied`、`parsed/inserted/updated/unchanged`、`batchVersion`（没写库时为 null）、
  `masked`（被覆盖遮蔽，写了也不会立刻生效）、`peers`（逐台结论；一台失败不影响其余台）。
- `file` 与 `path` 只能给一个；`path` 只允许 `gm.params.publish.allowed-roots` 之内的文件。

配置键（与 `gm.params.*` 是两组，**两个开关必须同时开**：只开发布不开参数会在启动期失败并指名缺哪个键）：

| 键 | 默认 | 说明 |
|---|---|---|
| `gm.params.publish.enabled` | `false` | 一键发布总开关；关着时接口 404 |
| `gm.params.publish.allowed-roots` | 空 | 允许按 `path` 读取的根目录（多个用逗号分隔）。**空 = 只能上传** |
| `gm.params.publish.max-bytes` | `10485760` | 单次上传/读取的内容上限（运营参数是几十到几百行） |
| `gm.params.publish.peers` | 空 | 要被通知的游戏服，`host:port` 逗号分隔；空 = 写库但不通知 |
| `gm.params.publish.token` | 空 | 与对端共用的口令；空 = 不带口令（对端没开校验时可用） |
| `gm.params.publish.deadline-ms` | `2000` | 单台通知超时；必须为正 |

**通用配置管理**（`/api/gm/app-config`，2026-12-10 加，**默认关闭**：`gm.app-config.enabled=false` 时接口 404）：

| 方法 / 路径 | 角色 | 作用 |
|---|---|---|
| `GET /api/gm/app-config?scope=ENV\|BIZ&group=<命名空间>` | `GM_VIEWER` | 列出配置（值 / 类型 / 是否需重启 / 谁改的 / 为什么 / 已生效多久 / 当前版本号）；`scope`、`group` 都可省 |
| `PUT /api/gm/app-config/{scope}/{group}/{key}` | `GM_OPERATOR` | 改一个键（不存在则插入）；请求体至少要有 `value`，可带 `type` / `restartRequired` / `reason` |
| `DELETE /api/gm/app-config/{scope}/{group}/{key}` | `GM_OPERATOR` | 删一个键（读它的代码回落到默认值）；请求体只取 `reason`（可空） |

要点：

- **`scope` 只有两个值**：`ENV`（环境配置，启动期读；`restartRequired=true` 的键改了要**重启**才生效）
  与 `BIZ`（业务通用，30 秒周期刷新 + 通知即时生效）。分层与硬边界见 `docs/reference/config-strategy/ops-params.md` §9.3。
- **`group` 用 `_` 表示全局**（库里 `GroupName` 是空串）：Spring 的路径变量匹配不到空段，
  所以用 `_` 占位，例如 `PUT /api/gm/app-config/BIZ/_/dropRate`。
- **`restartRequired` 只对 `ENV` 有意义**：`BIZ` 传 `true` 会被**忽略**（业务配置不该要求重启）。
- **值按 `type` 校验**（`STRING`/`INT`/`LONG`/`BOOL`；空 = `STRING`）：`DEBUG=tru` 这类会被直接拒（400），
  一个字节都不写。写入后应答给的是**库里现在那个值**（写后读回），不是请求里那个字符串。
- **失败映射**：键不在白名单 → **403**（`reason=NOT_WRITABLE`，消息里列出允许改哪些）；
  参数非法 / 值不符合类型 → **400**；删一个本来没有的键 → **404**（幂等，但让操作员知道没改到）。
- **操作员来自认证会话**，不接受请求体里的身份。

配置键：

| 键 | 默认 | 说明 |
|---|---|---|
| `gm.app-config.enabled` | `false` | 总开关；关着时接口不存在 |
| `gm.app-config.env` | **无默认** | 环境名（`dev`/`test`/`prod`），写进每行的 `Env`。**启用时必填** |
| `gm.app-config.jdbc.url` / `.username` / `.password` / `.driver` | 空 | `platform_config` 库连接（独立连接池 `gm-app-config`）；启用时 `url` 必填 |
| `gm.app-config.writable-keys` | 空 | 允许 GM 改的键，形如 `SCOPE/group.key`（全局项 group 为空，写作 `ENV/debug.level`）。**空 = 一个都不许改** |

游戏服侧：`BIZ` 项由 `AppConfigParamStore` 喂给 `GameParamCache`（30 秒周期只在版本行变化时拉全量），
全局项（空 `GroupName`）在读法里叫 `global` —— 给活动表起名时避开这个词
（同名键会互相顶掉）。

游戏服侧：收到 `reload.config` 带 `params=true` 时**只刷运营参数缓存**（`GameParamCache`），
不碰真配置与玩法配置；没接运营参数库的部署会明确回 `UNSUPPORTED_PARAMS`，不会假装刷新成功。
本地命令 `reload_config` 的语义**没有变**（只刷玩法配置），参数刷新仍走周期或这条发布链路。

审计查询参数：`operator` / `outcome` / `fromMs` / `toMs` / `limit`（上限 200）/
`offset`；默认最近 24 小时，跨度上限 31 天，越界回 400。详见 `gm/docs/frontend-and-config.md` 的「审计查询」。

**读表刷库**（`/api/gm/table-reload`，2026-12-10 加，**默认关闭**）：把「导出后的表」整表替换进目标库。

| 方法 / 路径 | 角色 | 作用 |
|---|---|---|
| `POST /api/gm/table-reload` | `GM_OPERATOR` | 上传一个或多个 `<表名>.json`（导出产物），逐表整表替换 |

约定与边界：

- **文件名就是表名**（导出侧保证英文文件名与库表同名）：`activity_a_param.json` → 表 `activity_a_param`。
  一个活动可以有多张表、列数各不相同。
- **整表替换**：一表一事务，`DELETE FROM <表>` + 批量 `INSERT`（InnoDB 的 MVCC 让读侧看不到中间的空表）。
  `[]` 是合法输入，表示「这张表现在应该没有行」。
- **列必须严格匹配**：文件里的列必须在目标表里存在（拼错即 400，并列出表里现有列）；
  表的必填列（`NOT NULL` 且无默认值、非自增）必须出现在文件里；**每行列必须一致**。
- **表白名单**：只有 `gm.table-reload.tables` 里列出的表能被刷（空 = 一个都不许刷）。
- **默认 `dryRun=true`**：只校验并给出「每张表将写几行、将删几行」；确认后再发 `dryRun=false`。
- 结论逐表给 `ok/failed`：多表发布时一张失败不影响已提交的表，**已提交的不回滚**。

配置键（必须与 `gm.params.enabled` 同时打开 —— 记录表在平台库，用它的连接池）：

| 键 | 默认 | 说明 |
|---|---|---|
| `gm.table-reload.enabled` | `false` | 总开关；关着时接口 404 |
| `gm.table-reload.jdbc.url` / `.username` / `.password` / `.driver` | 空 | **目标库**（被刷的活动参数表所在库）；启用时 url 必填 |
| `gm.table-reload.tables` | 空 | 允许被刷的物理表名；**空 = 一个都不许刷** |
| `gm.table-reload.max-bytes` | `33554432` | 单次上传总字节上限 |

记录：每次刷一张表写一行 `platform_config.table_reload_log`
（环境、表名、来源、sha256、写入/删除行数、操作员、原因、时间）。

GM 没有直接写玩家库存的能力：库存的写权限在 `mainserver`，GM 要经 `server-rpc` 请求
（`user.item.grant`），且有权限与审批前提（见 `platform-refactor-plan-13-gm-and-item.md` §13）。
GM 自己只写管理库（`platform_gm`）：审计日志与发放命令的受理状态。

> GM 不继承 game-platform 父 pom（历史上是因为父 pom 钉 slf4j 1.7.36 / log4j2 2.17.2，与 Boot 4.2 的 slf4j 2.x 混搭会在启动期崩；2026-12-01 父 pom 已升到 slf4j 2.0.20 + log4j2 2.26.1，但 GM 仍由 Boot 父层治理版本 —— 回归要重做一次启动验证）。
> 代价是 GM 的 `version` 必须与父 pom 一致，有守卫用例；细节见 `gm/docs/frontend-and-config.md` 的「与 game-platform 父 pom 的关系」与 `gm/pom.xml` 注释。
