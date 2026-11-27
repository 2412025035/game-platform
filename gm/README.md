# gm

GM 管理端。**独立进程**，Spring Boot 4.2 + JDK 25。

## 定位

它管三件事：**操作员是谁**、**他能做什么**、**他做了什么**。
它不管业务事实：用户库存、会话、区服状态由游戏服回答，GM 通过 `server-rpc` 请求，
不直连用户库，也**没有用户物品库的写权限**。

```text
浏览器 → gm（认证 / 权限 / 目标范围 / 预览审批 / 操作记录）
        → server-rpc（有类型契约）
        → mainserver（用户所有者 → 用户串行上下文 → 物品领域 → 持久化）
```

## 为什么是独立进程

管理面的故障域必须与玩家面分开：GM 页面报错、重启、被扫描都不该影响登录与战斗。
反过来，GM 停机时玩家照常上线，只是没人能管理 —— 这是可接受的降级。

## 当前状态（GM01 + 认证，2026-11-25）

已完成：

- Maven 模块与聚合接入（`platform/pom.xml` 的 `<modules>`）；
- 启动装配 `com.zyd.game.gm.GmApplication`；
- `GET /api/gm/info`：返回构建版本、JDK、SLF4J 与 Spring 版本、启动时刻（用于确认「我连的是哪个构建」）；
- `GET /actuator/health`：健康探针，免认证；
- **认证与授权**：HTTP Basic + 内存操作员表，`fail-closed`（不配操作员就无法启动），
  默认拒绝一切未登记路径；口令只接受 `{bcrypt}` 摘要；
- **审计**：每条请求一行写进 GM 自己的库（`platform_gm`.`gm_audit_log`），
  含被拒绝的请求；开了审计却没配库就**拒绝启动**，运行期写库失败只 WARN 不影响响应；
- **审计查询**：`GET /api/gm/audit?operator=&outcome=&fromMs=&toMs=&limit=&offset=`
  （只读、有边界：默认最近 24 小时、`limit` 上限 200、跨度上限 31 天）；
- **用户物品快照**：`GET /api/gm/users/{userId}/items` —— 经 `user.item.snapshot` 问
  **用户所有者**（游戏服），GM 不连玩家库；拿不到时回 503 + 原因码，**绝不回空列表**；
- **物品发放（2026-11-27）**：`POST /api/gm/item-commands` 受理并尝试派发，
  `GET /api/gm/item-commands/{commandId}` 查结果，`POST .../{commandId}/retry` 按原身份推进，
  `GET /api/gm/item-commands` 列出未定案命令。受理意图先落 `platform_gm`.`gm_item_command`
  （完整载荷 + 摘要 + 状态），管理库不可用就**不派发**（503）；真正的库存写入在游戏服；
- **口令摘要生成工具** `com.zyd.game.gm.tools.GmPasswordHash`；
- 89 条用例（2026-11-27）：审计写入 10 + 查询参数 7 + 控制器 6 + 真库审计 4 + HTTP/认证面 10 +
  操作员表拒绝路径 9 + 摘要工具 2 + 版本对齐守卫 1 + 物品查询 4 + 发放命令 6 + 意图文本 5 +
  受理状态机 11 + 发放接口 7 + 真库命令表 7。

**未完成**：权限范围（按区服/环境细分，当前发放与查询同属 `GM_VIEWER`）、表单登录与 CSRF、
审批流（当前「调用者即批准人」）、导出。

## 生成口令摘要

发布件是 Spring Boot fat jar，业务类在 `BOOT-INF/classes` 里，**`java -cp gm.jar` 找不到入口类**。
实测可用的调用方式（`platform-results/2026-11-25_gm02-security/`）：

```powershell
java -Dloader.main=com.zyd.game.gm.tools.GmPasswordHash `
     -cp gm-1.0.0.jar org.springframework.boot.loader.launch.PropertiesLauncher '你的口令'
# -> {bcrypt}$2a$10$....
```

输出整串（含 `{bcrypt}`）原样填进 `gm.security.operators[*].password`，不要只取 `$2a$` 之后的部分。

## 构建与运行

```powershell
# 在 platform 下（聚合构建，一条命令构建全部）
mvn install

# 只构建本模块
cd gm
mvn install

# 起进程（默认只监听 127.0.0.1:17000）
# 注意：不配操作员会拒绝启动，先看下面「生成口令摘要」
java -jar gm-1.0.0.jar `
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

## 配置键

| 键 | 默认 | 说明 |
|---|---|---|
| `GM_BIND_ADDRESS` | `127.0.0.1` | 监听地址。**默认只监听回环**：管理端直接对外等于把后门挂在公网 |
| `GM_PORT` | `17000` | 监听端口 |
| `gm.security.operators` | **无默认** | 操作员表；**缺这项进程拒绝启动**（fail-closed） |
| `gm.security.operators[*].username` | — | 登录名，不允许重复 |
| `gm.security.operators[*].password` | — | 只接受 `{bcrypt}$2a$...` 摘要；明文与 `{noop}` 都会被拒 |
| `gm.security.operators[*].roles` | — | 角色名，**不写 `ROLE_` 前缀**（框架会自动补）。`GM_VIEWER` = 只读；`GM_OPERATOR` = 可发起物品发放（`/api/gm/item-commands`）。只读角色**不能**发放 |
| `GM_AUDIT_ENABLED` | `true` | 是否记审计。关掉等于放弃追责能力，启动日志会留一条 WARN |
| `GM_AUDIT_DB_URL` | **无默认** | GM 管理库（`platform_gm`）的 JDBC URL；`enabled=true` 时缺它就**拒绝启动** |
| `GM_AUDIT_DB_USER` / `GM_AUDIT_DB_PASSWORD` | — | 库账号。**口令不进仓库**，只用环境变量 |
| `GM_AUDIT_DB_DRIVER` | 空 | 驱动类名；留空按 URL 自动发现。仓库不声明 GPL 的 MySQL 驱动，由部署方提供 |
| `GM_ITEM_PEER_HOST` | **无默认** | 游戏服互调地址。不配 = 物品查询回 `503 ITEM_PEER_NOT_CONFIGURED`（**不是**空背包） |
| `GM_ITEM_PEER_PORT` | `0` | 对端互调端口；配了 host 就必须有效，否则启动报错 |
| `GM_ITEM_PEER_DEADLINE_MS` | `2000` | 单次查询超时；不提供「无限等」 |
| `GM_ITEM_PEER_TOKEN` | 空 | 出站口令；对端配了 `userCall.token` 时必须一致（否则对端回 `BAD_TOKEN`） |
| `gm.version` | 由 Maven 资源过滤注入 | 构建版本，**不要手改**；它是「这个进程跑的是哪个构建」的唯一来源 |

## 审计

每条请求一行写进 `platform_gm`.`gm_audit_log`（DDL：`db/13-platform-gm.sql`，
清单：`docs/database-schema.md` §4.6d）。**被拒绝的请求也记** —— 连续 401 是口令爆破，
连续 403 是越权试探，只记成功请求等于把这两类信号丢掉。

两条方向相反的失败政策（别记混）：

| 场景 | 行为 | 为什么 |
|---|---|---|
| 开了审计但没配 `GM_AUDIT_DB_URL` | 拒绝启动 | 「以为在记、其实没记」比不记更危险 |
| 运行期写库失败 | WARN + 照常响应 | 库挂了的时候更需要能问「我连的是哪个构建」 |

审计过滤器在 **Basic 认证之前**：放到之后会漏掉口令错误的 401（那是爆破信号）。
实测证据与 1:1 注入验证见 `platform-results/2026-11-25_gm03-audit/`。

已知边界：`ClientIp` 记的是 `getRemoteAddr()`，反向代理后是**代理地址**。
要拿到真实 IP 必须显式配置「信任哪些代理」再解析 `X-Forwarded-For` ——
无条件信任这个头等于让任何人伪造来源，所以没有做。

## 审计查询

```powershell
curl.exe -u ops:口令 "http://127.0.0.1:17000/api/gm/audit?limit=20"
curl.exe -u ops:口令 "http://127.0.0.1:17000/api/gm/audit?operator=ops&outcome=forbidden"
```

| 参数 | 默认 | 约束 |
|---|---|---|
| `operator` | 不过滤 | 空白视为不过滤 |
| `outcome` | 不过滤 | `OK` / `UNAUTHENTICATED` / `FORBIDDEN` / `CLIENT_ERROR` / `SERVER_ERROR` / `UNKNOWN`，大小写不敏感 |
| `fromMs` / `toMs` | 最近 24 小时 | 跨度 > 31 天回 **400**（不静默截断） |
| `limit` | 50 | 夹到 `[1, 200]` |
| `offset` | 0 | 负数按 0 |

结果按 `Id` 倒序。`hasMore` 的意思是「可能还有」：本页取满 `limit` 即为 true，
所以最后一页恰好整页时会多一次空翻页 —— 换来不必对只增不改的表做全表 `COUNT(*)`。
**审计查询自己也会被审计**，但它在响应返回之后才落库，因此不出现在自己的结果里。

审计关掉（`GM_AUDIT_ENABLED=false`）时本接口**不存在**，访问得到 404 ——
那表示「这个部署没开审计」，不是接口写错。

## 与 platform 父 pom 的关系（改 pom 前必读）

本模块的 `<parent>` 是 `spring-boot-starter-parent:4.2.0`，**不是** `platform`。
原因与代价写在 `pom.xml` 顶部注释里，摘要：

- platform 父 pom 钉 `slf4j-api 1.7.36` / `log4j2 2.17.2`，Boot 4.2 要求 slf4j 2.x，
  两者混搭在**启动期**崩（`NoClassDefFoundError: StatusLogger`），不是编译失败；
- 因此 GM 的第三方版本由 Boot 父层治理；GM 里不要再单独钉第三方版本；
- GM 引用自有模块用 `project.version`，所以 **GM 的 version 必须等于 platform 父 pom 的 version**
  （当前都是 `1.0.0`）。守卫：`GmVersionAlignmentTest`。

本模块**没有 `module-info.java`**：Spring Boot 与 JPMS 组合需要成片的 `opens`/`requires`，
而 GM 不向其它模块导出任何包，module-path 上零收益。

## 相关文档

| 想知道什么 | 看哪里 |
|---|---|
| GM 为什么这样切、与物品系统的边界 | `docs/platform-refactor-plan.md` §13 |
| 物品系统六个写侧缺口与原子性门槛 | `docs/generic-item-system-2026-11-24.md` |
| 框架兼容实验的过程与证据 | `platform-results/2026-11-25_springboot-gm-probe/` |
| GM01 壳的构建与真进程验证 | `platform-results/2026-11-25_gm01-skeleton/` |
