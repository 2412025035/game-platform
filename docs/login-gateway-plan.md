# 登录网关（login）规划

编写日期：2026-12-11
状态：**P1 已落地（2026-12-11）**；P2–P5 未实施。本文档不构成后续阶段的实施授权。

> **P1 落地记录**：新建 `game-platform/login` 模块（Boot 4.2 / JDK 25，不继承父 pom，同 `gm`），
> 已交付：会话凭证核心（`SecureRandom` 128 位 token、Redis 存储 `st_`/`si_`、撤销与轮换、TTL）、
> 位置写入（`sloc_`/`sploc_` = `zoneUnitId_zoneId_hostPort`）、短时 `webSessionId`、
> 渠道校验与账号契约的 fail-closed 端口、配置化只读区服目录、最小 HTTP 接口
> （`/login/auth`、`/login/zones`、`/login/choose`），23 条用例全绿
> （`mvn -o -pl login test`）。尚未做：`server-rpc` 契约实现、真实渠道校验器、
> `/auth` 实名、接资源库目录、限流与日志脱敏审计。

## 1. 背景与结论

`game-platform` 目前缺少「对外的账号/登录入口」：游戏服的正常登录只校验 Redis 里的
`sessionId`（`UserLoginParam4Normal.preprocess`），而**签发 `sessionId` 的进程不存在**。
`server` 目录下的参考登录服是外部实现（Spring Boot 2.3.4 / Java 11，依赖大量
私有构件与 MySQL 驱动），只能作为语义参考，不能整包迁入。

结论：新建一个**窄的对外登录网关**模块（暂名 `login`），只做
「渠道鉴权 → 选服 → 签发 `sessionId` → 写 Redis」，其余职责落到已有模块。

依据（代码事实）：

| 事实 | 位置 |
|---|---|
| 游戏服校验会话：解密 `userId\|ip\|timestamp`，与 Redis 比对（**现状**） | `mainserver/.../login/UserLoginParam4Normal.java:32-58` |
| 现有会话凭证：DES（8 字节密钥）+ Base64 + URLEncode（**现状，§5 将替换**） | 同上 `decrypt`（`:74-82`） |
| Redis 键：`si_%s`（会话）、`sloc_%s` / `sploc_%s`（位置） | `mainserver/.../constant/RedisKeys.java:33-42` |
| Redis 节点名：`session` | `misc/.../key/RedisNames.java:16` |
| 会话过期：24 小时 | `UserConst.WEB_SESSION_OUTTIME` |
| 位置值格式 `zoneUnitId_zoneId_hostPort`（不得简化） | `mainserver/.../job/SessionHelper.java:19-33` |
| 文档已把登录服视为「将来的」对外入口 | `mainserver/.../peer/PeerService.java:23`、`platform-refactor-plan-10-rpc.md`（§10） |

## 2. 目标与非目标

目标：
- 补齐「渠道鉴权 → 选服 → 签发 `sessionId`」链路，使真实客户端能走正常登录路径。
- 所有账号/用户状态写入走内部契约（`server-rpc`），网关不直接持有分片库写账号。
- 依赖全部为许可证明确的构件（AGPL-3.0 + 商业双许可可分发）。

非目标：
- 不迁入参考登录服的支付回调、公告、聊天监控、统计打点、IP 归属地入库。
- 不在网关复制区服目录、战区划分、账号 DAO、实名 DAO。
- 不引入 `mysql-connector-java`（GPL-2.0，与商业授权不兼容）。

## 3. 模块与依赖

```
login（新模块：对外 HTTP 网关，Spring Boot 4.2，JDK 25）
 ├─ misc          ：区服目录 / 区服状态 / 标签过滤（只读查询）
 ├─ server-rpc    ：账号解析、建号、实名等内部契约
 ├─ rpc-core      ：gRPC 客户端底座
 ├─ data-support  ：Redis（写 sessionId 与位置键）
 └─ 不依赖 mainserver（不得引用 User / Session / 单例实现类）
```

父 pom 改动：
- `<modules>` 中加入 `login`（位置在 `gm-web` / `gm` 附近，不参与启动顺序约束）。
- `dependencyManagement` 中加入 `com.zyd.game:login` 的 `${project.version}` 条目
  （仅当其它模块要反向依赖时；默认不需要）。
- 技术栈与 `gm` 对齐，不继承参考登录服的 Boot 2.3.4。

## 4. 对外 HTTP 接口（最小集）

### 4.1 登录（渠道鉴权）
`POST /login/{envId}`
- 入参：`platform`、渠道 token、`facilityId`、`os`、`clientVersion`。
- 处理：渠道 OAuth 校验 → `(packageId, channelId, thirdAccount)`；
  账号解析走契约 `account.resolveOrCreate`（不存在则建）。
- 出参：`accountId`、`webSessionId`、`firstLogin`、`hadAuth`、`isAdult`。

### 4.2 区服列表
`POST /zone/list/{envId}`
- 入参：`accountId`、`packageId`、客户端 IP。
- 处理：`misc` 区服目录 + 状态规则（维护 / 未开 / 注册上限）+ 标签过滤。
- 出参：`zoneId`、状态、名称、host:port、可见性、上次登录标记。

### 4.3 选择区服（签发会话）
`POST /zone/choose`
- 入参：`accountId`、`zoneId`、`deviceInfo`。
- 处理：
  1. `misc` 校验可登录、合服重定向（返回有效 `zoneId`）；
  2. 契约 `user.resolveOrCreate(accountId, zoneId)` → `userId`；
  3. 生成 `sessionId`（格式见 §5）；
  4. Redis 写 `si_{userId}` 与 `sloc_/sploc_` 位置键。
- 出参：`sessionId`、`userId`、`createUser`、`zoneId`（合服后的有效值）。

### 4.4 实名认证
`POST /auth`
- 入参：`accountId`、`webSessionId`、`name`、`idCard`。
- 处理：`webSessionId` 校验（短时有效的一次性凭证，5 分钟）→
  契约 `account.authIdCard`（落到 `mainserver` 的 `UserHandler#handleIdCardAuth` 同一逻辑）。
- 出参：`isAdult`。

### 4.5 明确不做
充值回调、公告、聊天监控、统计、IP 归属地。需要时另建入口或先有 `server-rpc` 契约。

## 5. 会话凭证（P0 必须冻结）

**选定方案：不透明随机 token + 服务端存储（Redis）**，即业界对「长期会话凭证」的主流做法
（类比 OAuth2 refresh token / 服务端 session）。理由：可主动撤销、可轮换、token 不泄露用户信息。

### 5.1 token 生成

```
token = Base64Url( SecureRandom 的 128 位 )    // 至少 128 位熵，CSPRNG
```

- 不携带任何用户信息（不做加密、不做签名）。
- 服务端存储（节点 `session`）：

```
session_token:{token}  →  { userId, accountId, ip, zoneId, createTimeMs, expireAtMs }   TTL = 24h
```

- 位置键保持既有格式：`sloc_{userId}` 与 `sploc_{userId}` = `zoneUnitId_zoneId_hostPort`
  （两者值相同；格式来源见 `mainserver/.../job/SessionHelper.java`）。
- 为兼容排查，可同时保留 `si_{userId}` → `token` 的反向索引（便于踢人与撤销）。

### 5.2 实现要点（对齐业界共识）

1. **随机性**：`SecureRandom`，≥128 位；禁止自增、时间戳、用户信息拼接。
2. **不透明**：所有信息在服务端；客户端拿到的只是一串随机值。
3. **TTL 由存储强制**：过期由 Redis TTL 决定，而不是客户端时间戳。
4. **可撤销**：登出、封号、改密时删除对应键；踢人时按 `si_{userId}` 找到 token 再删。
5. **轮换**：登录成功或权限变化时签发新 token，旧 token 立即失效（防会话固定）。
6. **绑定**：记录 IP 与设备信息；IP 不严格拒绝（移动网络会变），只做风险记录或段级校验。
7. **传输**：只在专用协议字段或 `HttpOnly` cookie 中传递，不放在 URL。
8. **存储**：高安全要求下，Redis 存 token 的哈希（如 SHA-256），不存明文。
9. **比较**：常量时间比较（`MessageDigest.isEqual`）若在任何路径上比较 token。

### 5.3 对游戏服的改动（协议变更）

- `UserLoginParam4Normal`：从「本地解密」改为「按 token 查 Redis → 得 userId/ip → 校验」。
- `SessionHelper`：`getUserSessionId(zone, userId)` 改为按 token 查询；`clearSession` 改为删除 token 键。
- 其它解析会话的进程（GM / 跨服）统一走同一查询接口。
- 迁移：新协议直接启用；旧 DES token 可设置截止日期后停用（不做长期双格式共存）。

### 5.4 约束

- 网关日志不得打印 token、身份证、渠道 token。
- 种子与密钥（如有哈希盐）从环境变量或资源库注入，不落仓库。

## 6. 内部契约（`server-rpc` 侧新增）

命名约定沿用现有 `@PeerContract` 推导（参见 `user.mail.deliver`、`user.item.grant`）：

| 操作名 | 语义 | 幂等性 |
|---|---|---|
| `account.resolveOrCreate` | 渠道账号 → `accountId`，不存在则建 | 幂等（同一 thirdAccount 只建一次） |
| `account.channelMap` | `(channelId, thirdAccount)` → `accountId` | 只读 |
| `user.resolveOrCreate` | `(accountId, zoneId)` → `userId`，建号建用户 | 幂等 |
| `account.authIdCard` | 写入实名，返回是否成年 | 幂等（已实名直接返回） |

原则：网关不配置分片库写账号；写入必须经过状态所有者（`mainserver`），
与 `cross-server-sharding-design-2026-12-07.md` 的权限隔离一致。

## 7. 分阶段计划

| 阶段 | 内容 | 验收判据 |
|---|---|---|
| P0 设计冻结 | 确认 §5 的 token 方案、Redis 键与查询接口；契约签名评审 | 与 `SessionHelper` / `UserLoginParam4Normal` 的调用点逐一对照 |
| P1 模块骨架 | 新建 `login`，Boot 4.2 启动；无操作员配置时拒绝启动（同 `gm`） | `mvn -pl login install` 通过，依赖树无私有构件 |
| P2 只读查询 | `/login` + `/zone/list`（走 `misc`） | 单测 + 对真实区服目录的只读集成用例 |
| P3 会话签发 | `/zone/choose` + 建号契约 + Redis 写入（§5.3 的游戏服改动一并落地） | 真实客户端凭签发的 token 走通登录；撤销后立即失效 |
| P4 实名 | `/auth` 契约化 | 已实名 / 格式错误 / 第三方失败三类返回码与游戏服一致 |
| P5 收尾 | 限流、日志脱敏、敏感数据审计 | `sessionId`、身份证、token 零落日志 |

依赖：P3 依赖 P1 的 `server-rpc` 契约；P4 依赖 P2 的 `webSessionId` 机制。

## 8. 风险与待决问题

1. 渠道 OAuth 先支持哪个平台（登录服有 `_CKT` 与 `_SDK` 两套实现）。
2. Redis 是否与游戏服共享同一实例（当前假设共享，节点名 `session`）。
3. 支付回调的归宿（建议独立入口，涉及合规审计）。
4. `webSessionId` 的 5 分钟有效期是否需要延长（取决于实名流程的界面耗时）。
5. 许可证：新增依赖必须声明 `<licenses>`；不得引入 GPL-2.0-only 构件。
