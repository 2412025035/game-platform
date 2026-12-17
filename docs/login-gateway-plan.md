# 登录网关（login）规划

编写日期：2026-12-11
状态：**P1–P6 已落地；2026-12-13 完成安全与契约闭环修订，并在隔离 Docker + 真实 Redis/MySQL + 真实 mainserver 上跑通 HTTP→游戏服 `0_1` 登录、合服重定向、轮换/在线踢人撤销和实名状态；管理员离线会话撤销已于同日补齐代码与定向测试；2026-12-17 完成角色名/区服过滤及真实双分片 + HTTP→真实 mainserver 角色列表 E2E**。`envId`、完整区服列表过滤、封号/改密事件接入等仍未完成；角色列表返回 `roleName`，支持名称包含与原始区服精确筛选，职业/等级/外观过滤明确不做；按资源库 `zoneUnit → PeerHostPort` 的跨节点选服路由已补代码与定向/真实 SQL 测试，但真实双 mainserver E2E 尚未验收。本文档不构成后续阶段的实施授权。

> **2026-12-13 修订（当前接口以 §3–§5 与本节为准）**：
> ① 修复 `/login/choose` 只凭请求体 `accountId` 即可给任意账号签会话的越权：改为 `loginTicket`（5 分钟、可重复用于选服），实名使用独立的 `idCardTicket`（5 分钟、原子一次性消费）；两类票据用途隔离，请求体中的额外 `accountId` 按未知字段拒绝。
> ② `AccountResolveReply` v2 返回 `created/hadAuth/adult`；`UserResolveRequest` v2 携带设备/版本，`UserResolveReply` v2 返回 `outcome/userId/created/有效 zoneId/zoneUnitId/hostPort`。**mainserver 与 loginserver 必须同批发布，不能与 v1 混部**。
> ③ 选服准入复用游戏服的开放/满员/关闭/迁移/禁用规则；合服老区由 owner 重定向，网关按返回的有效区服写 `st_` 与位置。`createdUser` 不再写死。
> ④ Redis 新增 `SETEX/GETDEL/CAS/条件双删` 的原子端口；票据一次性消费、会话轮换与撤销不再依赖“先 GET 再 DEL”。普通断线仍允许同一 token 重连，在线管理员踢人会撤销 `st_/si_`；**离线踢人尚未接入**。
> ⑤ 账号/角色 mapping 与主体行的可恢复窗口已补：重试会幂等补建缺失的 `account/accountdata` 与同一 `userId` 的 `userdata`，不覆盖已有角色；若 mapping 与已有 userdata 的账号/区号不一致则响亮失败。
> ⑥ 新增完整 Spring 上下文装配测试、票据并发测试、真实 Redis Lua 用例、部署包与 `bin/login.*`/`conf/application.yml.example`。
>
> **真实环境发现（未在本轮改变方案）**：外部 `account.schema.sql` 把 `accountidcard.Name` 定义为 `VARCHAR`，而现有 `AccountDAO` 对 Name 使用 `AES_ENCRYPT`；在本次 MySQL/MariaDB 连接字符集下报 `1366 Incorrect string value`。验收时仅在临时容器把该列改为 `VARBINARY(60)` 后通过。生产部署前必须核对真实库列类型/连接字符集并单独决定兼容迁移；**不要把该临时 ALTER 当成已交付迁移**。`IdCard` 本身是明文存储，此前“身份证 AES 加密”的注释已纠正。
>
> **验收证据（2026-12-13，安全闭环阶段）**：当时 `loginserver test` 全绿，共 **77 条：75 通过、2 条真实库用例缺省跳过**（后续离线撤销与跨节点路由又新增用例，最新数字见下方补充）（`-am` 上游依赖模块同步通过）；真实 Redis 的 `JedisRedisNodeTest` 通过；mainserver 全量 **1085 条：1056 通过、0 失败、0 错误、29 跳过**（含账号/用户/会话/路由与 `DrainCoordinatorTest`；首次全量曾命中选服锁的 `synchronized` 规范，改为分段 `ReentrantLock` 后复测全绿）。隔离环境端到端验收在收尾复核前执行（收尾新增的严格 JSON、实名入口长度校验、静态目录显示与迁移分支未重跑整套环境）：首次账号 `firstLogin=true`、首次角色 `createdUser=true`、重复角色 `false`；请求 17（停用并配置 17→18）返回有效 18；游戏服 `0_1` 成功；旧 token 轮换后与在线管理员踢人后均回 `2027`，普通断线重连成功；实名首次 `OK`、重复 `ALREADY_AUTHENTICATED`，重新登录与游戏服回包均为 `hadAuth=true/adult=true`；真实 `ResourceZoneLoaderRealDbTest` 通过。验收容器与临时凭据已清理。
>
> **收尾复核补充（2026-12-13）**：JSON 严格化增加流式 `STRICT_DUPLICATE_DETECTION`，直接绑定 DTO 的重复字段也返回 400；实名姓名/证件号、平台名与渠道第三方账号按 RPC 上限提前校验；票据 Redis 故障统一折 503，启动期验证 Redis 连通性，就绪检查覆盖 Redis/目录且不泄露地址；静态目录中缺地址的项不再标为可选。另发现归属迁移排空复用管理员踢人会误撤 token，已拆出 `kickOutUserForPlacementDrain`：迁移只断开旧主连接并禁止旧用户对象复用，**保留 token 供新主重连**。管理员踢人的真实 Redis 验收已完成；迁移分支尚未做双节点真实故障切换/重连验收，不能记为已验证。
>
> **跨节点选服补充（2026-12-13）**：新增 `ZoneRoute`/`MergeRouteIndex` 与 `PeerAccountService` 的按 peer 用户解析；资源目录缓存展示列表与路由的同一快照，启动/就绪检查覆盖合服老区的 peer 完整性。静态配置新增可选 `login.zones[].peer`。`PeerAccountServiceTest` 用两个环回 gRPC owner 验证默认端与目标端各调用一次，`LoginControllerTest` 验证路由选择和缺 peer fail-closed；真实隔离 MySQL 执行 `zoneconfig/zoneunit/nodeconfig/zonemergerecord` 查询并断言 17→18→`127.0.0.1:16220`，临时容器/凭据已清理。最终 `loginserver test` 共 **84 条：81 通过、3 条真实库用例缺省跳过、0 失败**。这不是双 mainserver E2E：尚未验证两个真实游戏进程的账号库共享、跨节点建号/登录与切主，也未把 `game_unit_lease` 的动态 owner 接入网关。
>
> **离线撤销补充（2026-12-13）**：管理员显式踢人在 `UserManager` 中找不到在线对象时，也会通过进程级共享 `session` 节点按 `si_{userId}` 条件删除当前 `st_/si_`。GM 协议仍保持 `USER_OFFLINE`/`kicked=false`，不把“不在线”改写成“踢下线成功”；本地 Redis 异常会进入 `FAILED` 汇总，继续询问候选 peer，未安装 dispatcher 的批量本地命令也不会因单个用户异常中断。`SessionRevocationTest` 4 条、`UserCallDispatcherTest` 10 条、`AdminHandler_KickOutUserTest` 8 条及 `PeerKickOutOperationTest`、`SourceHygieneTest` 定向通过。**尚未重跑真实 GM→Redis→游戏服拒绝旧 token 的离线 E2E；封号/改密入口也尚未接入。** 本轮 mainserver 全量复测受到工作区另一组并发 Maven 构建写同一 `target` 的干扰（上游出现类缺失/坏 jar），已停止本任务启动的安装进程；不把这次中止记为代码全绿，最近一次无干扰全量结果仍是此前的 1085 条通过、29 跳过、0 失败。
>
> **角色列表核对与筛选验收（2026-12-17）**：`POST /login/roles` 使用 `loginTicket + roleName? + zoneId?`，额外 `accountId` 由严格 JSON 拒绝；账号只从票据取得。`user.listRoles` 升级为 **v2**：请求带名称/区服条件，应答带可空 `roleName`，v1 明确拒绝，新旧进程必须同批发布，避免旧端忽略筛选条件。mainserver 先按 `account2zone` 与原始 `zoneId` 缩小 mapping，再按 userId 分片批量读 `userdata` 和 `majesty.Nickname`，最后在 Java 中做**区分大小写的名称包含匹配**；`%`、`_` 不是 SQL 通配符。无名称条件时，主体/majesty 缺失的 mapping 仍返回（名称为 null）；带名称条件时缺少名称的行不命中；账号或区号与 mapping 不一致仍响亮失败。角色上限 256，名称条件 UTF-8 ≤72 字节。职业、等级、外观过滤不做。
>
> 验收：`server-rpc` 全量 **271 条：263 通过、8 跳过、0 失败/错误**；loginserver 全量 **114 条：111 通过、3 跳过、0 失败/错误**；mainserver 角色/TokenGuard/SQL 表名定向 **15 条通过**。真实 E2E 使用独立 MySQL 5.7（3308）与 Redis（6380）、真实 mainserver（60210）和 Spring Boot 网关（17100），账号 `917001` 的两个合法 userId 分别落在 `user_z17/user_z18`；经真实 `lt_` 票据与 HTTP 验证全量、17 区、名称包含、名称+区服、大小写命中/不命中、字面 `%`、无结果及 `zoneId=-1` 400 共 **9 个场景全部符合预期**，中文角色名往返正确。临时进程与含口令配置已清理。**这是单 mainserver、两个真实用户分片的验收，不是双节点/合服切换 E2E；不包含角色职业、等级或外观数据。**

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

> **以下 §4.1–§4.4 是 2026-12-11 的原始目标。2026-12-13 实际冻结路径统一在 `/login/*`，
> §4.5 的角色列表为后续补充；`{envId}`、`/zone/list`、`/zone/choose` 尚未实现。**

### 4.1 登录（渠道鉴权）
原始目标：`POST /login/{envId}`；当前：`POST /login/auth`。
- 入参：`platform`、`token`；`facilityId/os/clientVersion` 目前只作为可选字段，未参与包体/版本准入。
- 处理：渠道 HTTP 校验 → `(channelId, thirdAccount)`；账号解析走 `account.resolveOrCreate`。
- 出参：`accountId`、`loginTicket`、`idCardTicket`、`firstLogin`、`hadAuth`、`isAdult`。

### 4.2 区服列表
原始目标：`POST /zone/list/{envId}`；当前：`POST /login/zones`。
- 入参：`loginTicket`、可选 `packageId`（只校验长度）。
- 处理：资源库/静态目录的 `OPEN/CLOSED` 与地址存在性；**注册上限、标签过滤、可见性、区服列表上的上次登录标记未实现**。角色摘要中的最近登录时间由 §4.5 单独返回。
- 出参：`zones[]`，每项含 `zoneId/zoneUnitId/name/hostPort/state/selectable/mergedFrom`。

### 4.3 选择区服（签发会话）
当前：`POST /login/choose`。
- 入参：`loginTicket`、`zoneId`、可选 `deviceInfo/os/clientVersion`；不接受 `accountId`。
- 处理：owner 解析/重定向与准入 → `user.resolveOrCreate` → 生成 token → 写 `st_/si_` 与位置。
- 出参：`sessionId/userId/accountId/zoneId/zoneUnitId/hostPort/createdUser`；zone 为有效区。

### 4.4 实名认证
当前：`POST /login/authIdCard`。
- 入参：`idCardTicket`、`name`、`idCard`；不接受 `accountId`。
- 处理：票据原子一次性消费 → `account.authIdCard`。
- 出参：`outcome`、`adult`。

### 4.5 角色列表（2026-12-17 补角色名与筛选）
当前：`POST /login/roles`，RPC 为 `user.listRoles` v2。
- 入参：`loginTicket`、可选 `roleName`、可选 `zoneId`。不接受 `accountId`；票据无效/过期/用途不符为 401，名称超 72 UTF-8 字节或 `zoneId<0` 为 400。空白名称等价于不筛选，`zoneId=0/缺省` 表示全部原始区服。
- 处理：从票据取 `accountId`，经 `user.listRoles` 请求**默认 account peer**。mapping 按 `accountId` 分片，因此不需要按区服广播；mainserver 先按原始 `zoneId` 过滤 mapping，再按 `userId` 分片批量读取 `userdata` 与 `majesty.Nickname`，最后做名称**包含、区分大小写**匹配。`%`/`_` 按普通字符处理。
- 出参：`roles[]`，按 `zoneId/userId` 升序，每项含 `zoneId/userId/lastLoginTimeMs/dataAvailable/roleName`。`roleName` 可为 null（majesty 资料缺失）；`dataAvailable=false` 表示 mapping 对应的 userdata 主体行缺失、待修复；主体行的账号或原区号与 mapping 不一致时响亮失败。最多 256 条。
- 边界：这是账号在各原始区服的角色 mapping/摘要，不是完整角色详情；**职业、等级、外观过滤明确不做**，也暂无“上次登录区服”标记。2026-12-17 已完成单 mainserver + 两个真实用户分片的 HTTP E2E；生产完整 `majesty` 表由外部迁移链维护。

### 4.6 当前错误与限制
- 票据无效/过期/用途不符：401；未知 JSON 字段、非法 JSON、字段超长：400；
- 区服拒绝：409 + `reason=ZONE_NOT_FOUND/ZONE_CLOSED/ZONE_FULL/ZONE_MIGRATING/ZONE_DISABLED`；
- 对端/Redis 不可用或内部数据不一致：503；限流：429。
- **选服 RPC 已支持按目录路由**：资源库模式读取 `zoneunit.NodeId → nodeconfig.PeerHostPort`，并按 `zonemergerecord` 的老区/单元链解析最终 owner；静态模式可用每个 `login.zones[].peer`，未填则沿用默认 account peer。账号解析、角色列表（mapping 按 accountId 分片）与实名仍走默认 account peer；角色列表的用户资料由该 owner 按 userId 分片批量读取。已知单元缺 peer 返回 503 `ZONE_PEER_UNAVAILABLE`，未登记区号仍交默认 owner 做兼容重定向。**真实双节点登录/合服切换、动态 placement 租约路由未验收。**

### 4.7 明确不做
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
st_{token}  →  { userId|accountId|ip|zoneId|createTimeMs }   TTL = 24h
si_{userId} →  { token }                                     TTL = 24h
```

> 2026-12-13 更正：早期草稿中的 `session_token:{token}` 未被采用；实际键名与值格式以
> `RedisKeys.SessionNode`、`SessionTokenRecord` 和游戏服 `UserLoginParam4Normal` 为准。

- 位置键保持既有格式：`sloc_{userId}` 与 `sploc_{userId}` = `zoneUnitId_zoneId_hostPort`
  （两者值相同；格式来源见 `mainserver/.../job/SessionHelper.java`）。
- 为兼容排查，可同时保留 `si_{userId}` → `token` 的反向索引（便于踢人与撤销）。

### 5.2 实现要点（对齐业界共识）

1. **随机性**：`SecureRandom`，≥128 位；禁止自增、时间戳、用户信息拼接。
2. **不透明**：所有信息在服务端；客户端拿到的只是一串随机值。
3. **TTL 由存储强制**：过期由 Redis TTL 决定，而不是客户端时间戳。
4. **可撤销**：显式登出、封号、改密、管理员踢人时删除对应键；踢人时按 `si_{userId}` 找到 token 再条件删除。**普通断线与归属迁移排空不撤销**，否则无法用同一 token 重连到原节点或新主；离线管理员踢人也会撤销仍有效的旧 token，但 GM 的“用户不在线”结论不变；迁移后的双节点重连仍待真实环境验收。
5. **轮换**：登录成功或权限变化时签发新 token，旧 token 立即失效（防会话固定）。
6. **绑定**：记录 IP 与设备信息；IP 不严格拒绝（移动网络会变），只做风险记录或段级校验。
7. **传输**：只在专用协议字段或 `HttpOnly` cookie 中传递，不放在 URL。
8. **存储**：高安全要求下，Redis 存 token 的哈希（如 SHA-256），不存明文。
9. **比较**：常量时间比较（`MessageDigest.isEqual`）若在任何路径上比较 token。

### 5.3 对游戏服的改动（协议变更）

- `UserLoginParam4Normal`：从「本地解密」改为「按 token 查 Redis → 得 userId/ip → 校验」。
- `SessionHelper`：`getUserSessionId(zone, userId)` 按 `si_` 查 token；`findSessionByToken` 读 `st_`；
  普通断线的 `clearSession` 只清位置并续期 `si_`，**不删除 token**；显式安全注销走条件双删。
- 其它解析会话的进程（GM / 跨服）如仍读取旧 DES/会话格式，需逐一核对后再接入同一查询接口；本轮未全量改造。
- 迁移：新协议直接启用；旧 DES token 的双格式兼容已删除，不做长期共存。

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
| `user.listRoles` v2 | `(accountId, roleName?, zoneId?)` → 角色名与最近登录摘要 | 只读 ✅ 已实现（真实双分片 + HTTP E2E 已验收；v1 不兼容） |
| `account.authIdCard` | 写入实名，返回是否成年 | 幂等（已实名直接返回）✅ 已实现 |

原则：网关不配置分片库写账号；写入必须经过状态所有者（`mainserver`），
与 `cross-server-sharding-design-2026-12-07.md` 的权限隔离一致。

## 7. 分阶段计划

| 阶段 | 内容 | 验收判据 |
|---|---|---|
| P0 设计冻结 | 确认 §5 的 token 方案、Redis 键与查询接口；契约签名评审 | 与 `SessionHelper` / `UserLoginParam4Normal` 的调用点逐一对照 |
| P1 模块骨架 | 新建 `loginserver`，Boot 4.2 启动；无操作员配置时拒绝启动（同 `gm`） | `mvn -pl loginserver install` 通过，依赖树无私有构件 |
| P2 只读查询 | `/login/zones`（资源库/静态目录）；后续补 `/login/roles` | ✅ 区服简化版已落地并通过真实资源库只读用例；标签、注册上限、可见性、区服上次登录标记仍未做。角色 mapping/摘要接口与 `user.listRoles` 已于 2026-12-16 核对并补环回/定向测试，真实分片库 E2E 待验收（见 §4.5） |
| P3 会话签发 | `/login/choose` + 建号契约 + Redis + 游戏服 token 校验 | ✅ 已完成真实 Redis/MySQL/mainserver 登录、合服、轮换与在线管理员踢人；离线管理员撤销已补代码/定向测试但未跑 E2E；目录级跨节点 peer 路由与合服链已实现并通过真实 SQL/环回 gRPC，真实双节点 E2E 待验收；迁移保留 token 的双节点重连待验收 |
| P4 实名 | `/login/authIdCard` 契约化 | ✅ 已完成真实库首次/重复实名与状态回读；Name 列兼容迁移待部署核对 |
| P5 收尾 | 限流、日志脱敏、敏感数据审计、原子票据/会话 | ✅ 已落地；多实例分布式限流仍需由网关/代理层另行解决 |
| P6 安全与契约闭环 | 登录票/实名票、RPC v2、有效区服、恢复窗口、部署件 | ✅ 2026-12-13 完成并通过隔离真实环境验收 |

依赖：P3 依赖 P1 的 `server-rpc` 契约；P4 依赖短时票据机制。RPC v2 要求 mainserver 与 loginserver 同批发布。

## 8. 风险与待决问题

1. 渠道 OAuth 先支持哪个平台（登录服有 `_CKT` 与 `_SDK` 两套实现）。
2. Redis 是否与游戏服共享同一实例（当前假设共享，节点名 `session`）。
3. 支付回调的归宿（建议独立入口，涉及合规审计）。
4. `loginTicket` / `idCardTicket` 的 5 分钟有效期是否需要延长（取决于选服与实名流程耗时）。
5. 许可证：新增依赖必须声明 `<licenses>`；不得引入 GPL-2.0-only 构件。
6. **多游戏节点选服的剩余验收与动态归属**：静态拓扑下网关已能按 `zoneUnit → PeerHostPort` 路由，并解析 `zonemergerecord` 单元链；但真实双 mainserver 的账号/分片库共享、跨节点建号与登录尚未 E2E，`game_unit_lease` 切换后的动态 owner 也尚未接入网关。若生产使用租约归属，下一步应让目录/路由读取 owner 快照或由统一账号入口转发，不能只依赖静态 `ZoneUnit.NodeId`。
7. **封号/改密等安全事件撤销**：管理员 GM 踢人已覆盖在线与离线会话：离线时按 `si_{userId}` 条件删除 `st_/si_`，但 GM 仍返回 `USER_OFFLINE`/`kicked=false`，因为“当前不在线”和“已撤销凭证”是两个事实；Redis 故障会进入 `FAILED` 而不是误报离线。封号、改密目前没有对应业务入口，需在这些安全事件发生处显式调用同一撤销能力。配置更新踢人、区服销毁/受控关服与迁移排空是否应撤销 token，需按各自安全与重连语义分别接入，不能笼统复用管理员踢人；迁移分支已保留 token，但双节点切换尚未实测。
8. **账号/角色恢复的并发窗口**：已用幂等补写处理缺失主体行，但跨库提交没有事务；生产仍需监控“补齐主体行”告警并核对极端并发。
9. **实名 Name 列兼容**：真实部署前核对 `AES_ENCRYPT(Name)` 的二进制结果与列类型/字符集，必要时另出迁移，不要沿用临时容器的未交付 ALTER。
10. **完整区服目录与角色展示**：`envId/packageId`、注册上限、维护/标签/可见性、按账号的“上次登录区服”标记仍需新的查询契约。`/login/roles` 已返回 `zoneId/userId/lastLoginTimeMs/dataAvailable/roleName`，并支持角色名包含与原始区服过滤；职业/等级/外观及相应过滤明确不做。真实双分片与单 mainserver HTTP E2E 已于 2026-12-17 完成，双节点/合服切换仍未验收。
