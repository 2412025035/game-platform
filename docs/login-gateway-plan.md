# 登录网关（login）规划

编写日期：2026-12-11
状态：**P1–P5 已落地；真实渠道校验器、真实资源库集成用例、端到端联调（环回）已完成（2026-12-11）**；真实 Redis + 真实分片库的部署联调待做。本文档不构成后续阶段的实施授权。

> **P1 落地记录**：新建 `game-platform/loginserver` 模块（Boot 4.2 / JDK 25，不继承父 pom，同 `gm`），
> 已交付：会话凭证核心（`SecureRandom` 128 位 token、Redis 存储 `st_`/`si_`、撤销与轮换、TTL）、
> 位置写入（`sloc_`/`sploc_` = `zoneUnitId_zoneId_hostPort`）、短时 `webSessionId`、
> 渠道校验与账号契约的 fail-closed 端口、配置化只读区服目录、最小 HTTP 接口
> （`/login/auth`、`/login/zones`、`/login/choose`），23 条用例全绿
> （`mvn -o -pl loginserver test`）。尚未做：真实渠道校验器、
> `/auth` 实名、接资源库目录、限流与日志脱敏审计。
>
> **P3 契约记录（2026-12-11）**：`server-rpc` 新增 `com.zyd.game.rpc.account`：
> `account.resolveOrCreate`（`platform` + `channelId` + `thirdAccount` → `accountId`）与
> `user.resolveOrCreate`（`accountId` + `zoneId` → `userId` / 有效区服 / 合服单元），
> 手写二进制 codec（版本字节、长度上限、尾部字节校验）；
> `mainserver` 侧实现 `PeerAccountResolveOperation`（渠道表 `INSERT IGNORE` 抢占唯一键、
> 竞争失败回读）与 `PeerUserResolveOperation`（合服重定向、`account2zone` 主键竞争回读）；
> `loginserver` 侧 `PeerAccountService` 经 `PeerCallClient` 调用（失败抛异常，控制器折 503）。
> 契约带 `channelId` 而不是只带平台名：账号表与渠道映射表的主键是 `(ChannelId, ThirdAccount)`。
>
> **P3 游戏服侧记录（2026-12-11）**：`UserLoginParam4Normal` 从「本地 DES 解密」改为
> 「按 token 查 Redis」：读 `st_{token}`（解析为 `SessionTokenRecord`，字段
> `userId|accountId|ip|zoneId|createTimeMs`），再核对 `si_{userId}` 指向同一 token，
> 两次比较都用 `MessageDigest.isEqual`；有效期完全由 Redis TTL 强制，不再看客户端时间戳。
> `SessionHelper` 新增 `findSessionByToken`，`RedisKeys.SessionNode` 新增
> `SESSION_TOKEN_KEY_PREFIX = "st_%s"`。旧的 DES 路径与 `E_KEY` 已删除（不做双格式共存）。
> 仍未做：真实渠道校验器、端到端联调（真实 Redis + 分片库）。
>
> **P4 实名记录（2026-12-11）**：`server-rpc` 新增 `account.authIdCard`
> （`AuthIdCardContract`、`AuthIdCardRequest` / `AuthIdCardReply`、
> `AuthIdCardOutcome`（显式 wireId，不用 ordinal）、`AuthIdCardCodec`
> （长度前缀先校验、异常消息不含姓名/身份证））；
> `mainserver` 侧 `PeerAuthIdCardOperation`：姓名格式 → 身份证格式 → 已实名幂等返回 →
> 第三方核验（失败关闭，只有 `ID_CARD_CORRECT` 算通过）→ 写 `accountidcard`；
> `loginserver` 侧新增 `POST /login/authIdCard`：`webSessionId` 一次性凭证（缺失/过期 401），
> 业务失败回 200 + 结果码，对端不可用 503。`loginserver` 30 条用例全绿。
>
> **P2 目录记录（2026-12-11）**：新增 `ResourceZoneLoader`（读资源库 `zoneconfig` +
> `zoneunit` + `nodeconfig`，地址取 `zoneunit.NodeId → nodeconfig.TcpHostPort`，
> 开放 = `ZoneStatus.OPEN` 且地址存在；空目录直接失败）与 `ResourceZoneDirectory`
> （按 `refreshMs` 缓存；刷新失败保留旧值，首次失败抛出）。
> 目录不变量复用以 `misc` 的 `ZoneDirectorySnapshot`（构造期校验，不写第二套规则）。
> 配置项 `login.resource.*`：未配 `url` 时退回静态清单 `login.zones`。
> `loginserver` 34 条用例全绿。仍未做：对真实资源库的只读集成用例。
>
> **P5 收尾记录（2026-12-11）**：`TokenBucketRateLimiter`（进程内令牌桶，按地址、
> 桶容量 = 速率、LRU 地址上限防伪造地址撑爆内存；默认关闭）；
> `ClientAddress`（只有 `trustForwardedFor=true` 才读 `X-Forwarded-For`，否则用 `remoteAddr`）；
> `AuditLog`（固定字段 action/client/accountId/zoneId/outcome，不记凭据与个人信息）与
> `Redaction`（只回类型与长度）。三个接口（`/login/auth`、`/login/choose`、`/login/authIdCard`）
> 都接入了限流与审计；选服写会话位置时记录真实客户端地址。
> 配置 `login.rateLimit.*`。`loginserver` 45 条用例全绿。
>
> **收尾三项记录（2026-12-11）**：
> ① <b>真实渠道校验器</b>：`HttpChannelVerifier`（按平台配置端点，POST JSON `{"token":...}`，
> 应答 `{"code":1,"data":{channelID,thirdAccount}}`；未配置平台 / 非 2xx / 超时 / 非约定 JSON /
> `code!=1` / 空 thirdAccount 一律拒绝）。配置 `login.channel.platforms.*`。
> ② <b>真实资源库集成用例</b>：`ResourceZoneLoaderRealDbTest`（沿用 `-Dplatform.db.properties`
> 约定，缺省跳过；只读 SELECT，把库名换成 resource）。
> ③ <b>端到端联调（环回）</b>：`LoginGatewayEndToEndTest`（真实 gRPC 契约服务 + 真实控制器 +
> 共享编解码 + 内存 Redis）：登录 → 选服 → 按游戏服的读法校验 `st_`/`si_`/位置 → 轮换后旧 token 失效
> → 实名一次性凭证。`loginserver` 58 条用例全绿（2 条真实库用例缺省跳过）。

## 1. 背景与结论

`game-platform` 目前缺少「对外的账号/登录入口」：游戏服的正常登录只校验 Redis 里的
`sessionId`（`UserLoginParam4Normal.preprocess`），而**签发 `sessionId` 的进程不存在**。
`server` 目录下的参考登录服是外部实现（Spring Boot 2.3.4 / Java 11，依赖大量
私有构件与 MySQL 驱动），只能作为语义参考，不能整包迁入。

结论：新建一个**窄的对外登录网关**模块（定名 `loginserver`），只做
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
- `<modules>` 中加入 `loginserver`（位置在 `gm-web` / `gm` 附近，不参与启动顺序约束）。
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
| `account.resolveOrCreate` | 渠道账号 → `accountId`，不存在则建 | 幂等（同一 thirdAccount 只建一次）✅ 已实现 |
| `account.channelMap` | `(channelId, thirdAccount)` → `accountId` | 只读（已并入 `resolveOrCreate` 的查询路径） |
| `user.resolveOrCreate` | `(accountId, zoneId)` → `userId`，建号建用户 | 幂等 ✅ 已实现 |
| `account.authIdCard` | 写入实名，返回是否成年 | 幂等（已实名直接返回）✅ 已实现 |

原则：网关不配置分片库写账号；写入必须经过状态所有者（`mainserver`），
与 `cross-server-sharding-design-2026-12-07.md` 的权限隔离一致。

## 7. 分阶段计划

| 阶段 | 内容 | 验收判据 |
|---|---|---|
| P0 设计冻结 | 确认 §5 的 token 方案、Redis 键与查询接口；契约签名评审 | 与 `SessionHelper` / `UserLoginParam4Normal` 的调用点逐一对照 |
| P1 模块骨架 | 新建 `loginserver`，Boot 4.2 启动；无操作员配置时拒绝启动（同 `gm`） | `mvn -pl loginserver install` 通过，依赖树无私有构件 |
| P2 只读查询 | `/login` + `/zone/list`（走 `misc`） | 🚧 已落地：`ResourceZoneDirectory`（资源库 `zoneconfig`/`zoneunit`/`nodeconfig` 只读 + 缓存，复用 `misc` 的 `ZoneDirectorySnapshot` 校验）；对真实资源库的只读集成用例待做 |
| P3 会话签发 | `/zone/choose` + 建号契约 + Redis 写入（§5.3 的游戏服改动一并落地） | ✅ 已落地：契约、游戏服按 token 校验；真实客户端走通登录与撤销失效待端到端联调 |
| P4 实名 | `/auth` 契约化 | ✅ 已落地：`account.authIdCard` + `/login/authIdCard`；三类返回码映射有单测 |
| P5 收尾 | 限流、日志脱敏、敏感数据审计 | ✅ 已落地：令牌桶限流（可配）、审计日志与脱敏、`RedactionTest` 断言原值不出现在输出里 |

依赖：P3 依赖 P1 的 `server-rpc` 契约；P4 依赖 P2 的 `webSessionId` 机制。

## 8. 风险与待决问题

1. 渠道 OAuth 先支持哪个平台（登录服有 `_CKT` 与 `_SDK` 两套实现）。
2. Redis 是否与游戏服共享同一实例（当前假设共享，节点名 `session`）。
3. 支付回调的归宿（建议独立入口，涉及合规审计）。
4. `webSessionId` 的 5 分钟有效期是否需要延长（取决于实名流程的界面耗时）。
5. 许可证：新增依赖必须声明 `<licenses>`；不得引入 GPL-2.0-only 构件。
