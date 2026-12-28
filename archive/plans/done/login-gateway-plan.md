# 登录网关（loginserver）规划

> 状态：**已完成并验收（2026-12-26 由 `docs/plans/todo/` 移入 `archive/plans/done/`）**：核心阶段 P1–P6 已交付验收；§9.1 中
> L1/L2 已实现并通过真实资源库/Redis E2E 验收，L3 注册上限已实现并通过真实 MySQL 用例与真实 `mainserver` + 网关进程链路
> E2E
> 验收。§8/§10 的双 `mainserver`/合服切换 E2E 与 `accountidcard.Name` 兼容迁移作为上线前复核项保留在文档中。本文是唯一现行口径，不保留历史修订层。
> 执行与验收记录：`archive/plans/done/login-gateway-completion-plan.md`。
> 本规划只负责「渠道鉴权 → 选服 → 签发会话 → 实名」主线；风控准入、灰度分流、动态路由与观测归属相邻规划，见 §9。

## 1. 背景与结论

`game-platform` 原先缺少对外账号登录入口：游戏服登录只读 Redis 会话（`st_` 与 `si_`），
但没有进程负责签发。仓库内的参考登录服依赖私有构件与旧技术栈，不能整包迁入。

结论：新建窄范围的对外登录网关模块 `loginserver`，只做
「渠道鉴权 → 选服 → 签发 `sessionId` → 写 Redis」，其余职责通过内部契约落到已有模块。

关键代码事实：

| 事实                                                                            | 位置                                                               |
|---------------------------------------------------------------------------------|--------------------------------------------------------------------|
| 游戏服按 `st_{token}` 读取会话事实并核对 `si_{userId}`，有效期由 Redis TTL 决定 | `mainserver/.../login/UserLoginParam4Normal.java`、`SessionHelper` |
| Redis 节点名 `session`                                                          | `misc/.../key/RedisNames.java`                                     |
| 会话过期默认 24 小时                                                            | `UserConst.WEB_SESSION_OUTTIME`                                    |
| 位置值格式 `zoneUnitId_zoneId_hostPort`                                         | `mainserver/.../job/SessionHelper.java`、`loginserver` 位置写入    |

## 2. 目标与非目标

目标：

- 补齐「渠道鉴权 → 选服 → 签发 `sessionId`」链路，真实客户端可走正常登录路径。
- 账号/用户状态写入只走 `server-rpc` 契约；网关不直接持有分片库写账号。
- 依赖全部为许可证明确的构件（AGPL-3.0 + 商业双许可）。

非目标：

- 不迁入参考登录服的支付回调、公告、聊天监控、统计打点、IP 归属地入库。
- 不在网关复制区服目录规则、账号 DAO、实名 DAO。
- 不引入 `mysql-connector-java`。

## 3. 模块与依赖

```
loginserver（Spring Boot 4.2 / JDK 25）
 ├─ misc          ：只读区服目录 / 区服状态 / 标签常量
 ├─ server-rpc    ：账号解析、建号、角色列表、实名等内部契约
 ├─ rpc-core      ：gRPC 客户端底座
 ├─ data-support  ：Redis（会话、票据、位置键）
 └─ 不依赖 mainserver（不得引用 User / Session / 单例实现类）
```

- 聚合：`loginserver` 已纳入根 `pom.xml` 的 `<modules>`，不参与启动顺序约束。
- 契约线格式只保留一个最终版本，不维护新旧格式兼容分支；`mainserver` 与 `loginserver`
  必须使用同一构建同批发布（滚动发布先升级 `mainserver` 再升级网关，或停机窗口发布）。
- 共享规则下沉到 `misc` 或保留在状态所有者 `mainserver` 内，网关不反向依赖。

## 4. 对外 HTTP 接口

统一前缀 `/login`；严格 JSON：未知字段、重复字段、非法 JSON、字段超长返回 400；
请求体有大小上限。凭证只出现在请求/响应体，不进入 URL。

### 4.1 `POST /login/{envId}/auth`

- 入参：`platform`、`token` 必填；`facilityId/os/clientVersion/deviceClass` 可选。
  `facilityId/os/clientVersion` 只做长度限制与记录，不参与区服准入；
  `deviceClass` 是机型档位提示，只用于抬升人机校验难度（该字段由防刷规划定义）。
- 处理：渠道 HTTP 校验 → `(channelId, thirdAccount)` → `account.resolveOrCreate`。
- 出参：`accountId`、`loginTicket`、`idCardTicket`、`firstLogin`、`hadAuth`、`isAdult`；
  启用信任分级时附加 `trustTier`（`BASIC`/`TRUSTED`，未启用为 `null`，由统一风控规划定义）。
- 票据：`loginTicket`（5 分钟，可重复用于 `/zones` 与 `/choose`）与
  `idCardTicket`（5 分钟，原子一次性消费，只用于 `/authIdCard`）；用途隔离，每次成功登录轮换并删除旧票。
- 请求体中的 `accountId` 不是授权字段，按未知字段拒绝。

### 4.2 `POST /login/{envId}/zones`

- 入参：`loginTicket`、必填 `packageId`（trim 后 1–10 位纯数字、拒绝前导零；缺失/非法 400）、
  可选 `clientVersion`（灰度分流用，可空）。
- 处理：读取资源库或静态目录，返回候选项；是否最终可选以 `/choose` 的 owner 解析为准。
- 出参：`zones[]`（`zoneId/zoneUnitId/name/hostPort/state/selectable/mergedFrom/lastLogin`），
  以及 `lastLoginStatus`（`AVAILABLE/NONE/UNAVAILABLE`）、`lastLoginZoneId`、`lastLoginAtMs`；
  启用灰度时附加 `canaryGroup`。
- 目录状态区分 `OPEN/CLOSED/FULL`：`FULL` 来自权威累计计数达到上限（`registerFullZoneIds`），
  `MIGRATING/DISABLED` 等运行期原因由 `/choose` 返回明确业务原因。
- 最近登录标记来自 `user.listRoles` 的摘要；角色服务故障时降级为 `UNAVAILABLE`，不影响选服。
- `envId`、包体标签过滤、`packageId` 校验与注册上限均已实现（见 §9.1 与
  `archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md`、
  `archive/plans/done/login-gateway-registration-limit-plan-2026-12-26.md`）；灰度组可见性由灰度规划负责，选服阶段同样拒绝组内不可见区服。

### 4.3 `POST /login/{envId}/roles`

- 入参：`loginTicket`、可选 `roleName`、可选 `zoneId`。空白名称等价于不筛选；
  `zoneId=0/缺省` 表示全部原始区服；`zoneId<0` 或名称超过 72 UTF-8 字节返回 400。
- 处理：从票据取 `accountId`，经 `user.listRoles` 请求默认 account peer；
  mapping 按 `accountId` 分片。`mainserver` 先按原始区服过滤 mapping，再按 `userId` 分片批量读取
  `userdata` 与 `majesty.Nickname`，最后在 Java 中做区分大小写的名称包含匹配；
  `%`、`_` 作为普通字符处理。
- 出参：`roles[]`，按 `zoneId/userId` 升序，每项含
  `zoneId/userId/lastLoginTimeMs/dataAvailable/roleName`；最多 256 条。
  主体行缺失时 `dataAvailable=false`；`roleName` 可为 `null`；主体行与 mapping 不一致时响亮失败。
- 明确不做：职业、等级、外观过滤；返回的是角色 mapping/摘要，不是完整角色详情。

### 4.4 `POST /login/{envId}/choose`

- 入参：`loginTicket`、`zoneId`（正数）、可选 `deviceInfo/os/clientVersion`。
  请求体不接受 `accountId`（未知字段直接拒绝）；账号只从票据解析。
- 处理：按目录路由到 owner peer（目录未登记区号交默认 owner 做兼容重定向）→
  `user.resolveOrCreate` 执行开放/满员/关闭/迁移/禁用与合服重定向 → 生成新 token →
  写入 `st_/si_` 与位置。
- 出参：`sessionId/userId/accountId/zoneId/zoneUnitId/hostPort/createdUser`；
  其中 `zoneId/zoneUnitId/hostPort` 使用 RPC 返回的有效值（合服后可不同于请求值）。
- 同一 `loginTicket` 的并发选服按票据哈希分段加锁串行；并发轮换竞争失败返回 409，
  客户端可用原票据重试。任何失败不得留下半套会话。

### 4.5 `POST /login/{envId}/authIdCard`

- 入参：`idCardTicket`、`name`、`idCard`；不接受 `accountId`。
- 处理：一次性票据原子消费 → 长度校验 → `account.authIdCard`。
- 出参：`outcome`、`adult`；`ALREADY_AUTHENTICATED` 按幂等成功返回 200。
- 日志、异常响应与审计不回显姓名、证件号、票据或渠道 token。

### 4.6 扩展入口与人机校验（由相邻规划定义）

- `POST /login/{envId}/challenge`：人机校验兑换入口，仅在启用 `login.challenge` 时存在；
- 多环境路径：未配置 `login.environments` 时只有环境 `1`；非法 `envId` 返回 400 `INVALID_ENV_ID`，未配置环境返回 404
  `ENV_NOT_FOUND`，旧 `/login/*` 路径已移除（2026-12-26 L1/L2 实现，详见
  `archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md`）。
  未启用返回 404。挑战触发与降级属于统一风控/防刷规划，不属于本规划核心契约。
- `/login/{envId}/auth` 的登录拒绝（403 `LOGIN_DENIED`）、风险准入挑战、信任档位与信号发布，
  由统一风控规划与安全观测规划接入；未装配扩展时保持本规划基础行为。

### 4.7 错误口径

- 票据缺失、无效、过期、用途不符：401；
- 请求格式/未知字段/超长：400；
- 区服拒绝：409，`reason` 为 `ZONE_NOT_FOUND/ZONE_CLOSED/ZONE_FULL/ZONE_MIGRATING/ZONE_DISABLED`；
  灰度隐藏区服选服返回 403 `ZONE_CANARY_HIDDEN`；
- 对端/Redis 不可用或内部数据不一致：503；路由缺 peer 返回 503 `ZONE_PEER_UNAVAILABLE`；
- 限流：429（启用人机校验时先 429 `CHALLENGE_REQUIRED` 并签发挑战）。

## 5. 会话凭证

选定方案：**不透明随机 token + 服务端 Redis 存储**。

### 5.1 键与格式

```
st_{token}   → userId|accountId|ip|zoneId|createTimeMs     TTL = 24h（默认）
si_{userId}  → token                                       TTL = 24h（默认）
sloc_{userId}  = zoneUnitId_zoneId_hostPort
sploc_{userId} = zoneUnitId_zoneId_hostPort
```

- token 为 `Base64Url(SecureRandom 128 位)`，不携带用户信息。
- 键名由 `SessionKeys` 与 `mainserver` 的 `RedisKeys.SessionNode` 保持一致；
  节点名取 `RedisNames.SESSION`。位置值格式沿用 `SessionHelper`，不得简化。

### 5.2 语义

- 随机性：`SecureRandom`，至少 128 位；禁止自增/时间戳/用户信息拼接。
- 过期由 Redis TTL 强制；轮换先写新 `st_`，再条件替换 `si_`，成功后删除旧 `st_`；
  竞争失败时清理本次未生效的新 `st_`，绝不误删胜方 token。
- 比较：涉及 token 比较使用常量时间比较（`MessageDigest.isEqual`）。
- 撤销：按 `si_{userId}` 条件删除对应 `st_/si_`；`RedisSessionStore.revoke` 使用比较双删。
- 普通断线重连不撤销 token；显式管理员踢人与安全事件撤销；归属迁移排空保留 token 供新主重连。
- 管理员踢人：在线路径撤销当前 token；离线路径按 `si_{userId}` 条件删除当前 `st_/si_`；
  GM 仍按事实返回 `USER_OFFLINE/kicked=false`，Redis 故障进入 `FAILED` 汇总。
- 传输：只在协议字段或 `HttpOnly` cookie 中传递；日志、审计、异常不回显凭据与个人信息。

## 6. 内部契约（`server-rpc`）

操作名与线格式由 `com.zyd.game.rpc.account` 统一维护，手写二进制 codec
（版本字节、长度上限、尾部字节与非法枚举校验）。两端同批发布，不保留旧格式兼容路径。

| 操作名                    | 语义                                                                                                            | 幂等性                              |
|---------------------------|-----------------------------------------------------------------------------------------------------------------|-------------------------------------|
| `account.resolveOrCreate` | `(platform, channelId, thirdAccount)` → `accountId/created/hadAuth/adult`                                       | 幂等；账号主体与映射可恢复补写      |
| `user.resolveOrCreate`    | `(accountId, zoneId, deviceInfo, os, clientVersion)` → `outcome/userId/created/有效 zoneId/zoneUnitId/hostPort` | 幂等；合服重定向与建号由 owner 裁决 |
| `user.listRoles`          | `(accountId, roleName?, zoneId?)` → 角色名与最近登录摘要                                                        | 只读                                |
| `account.authIdCard`      | 写入实名并返回 `outcome/adult`                                                                                  | 幂等；已实名直接返回                |

- 账号/角色恢复窗口：mapping 已存在但 `account/accountdata` 或 `userdata` 缺失时，
  重试按同一 id 幂等补建，不覆盖已有角色；mapping 与主体行账号/区号不一致时响亮失败。
- 写入必须经过状态所有者 `mainserver`，网关不直连分片库写账号。
- 契约带 `channelId` 而非仅平台名：账号与渠道映射主键是 `(ChannelId, ThirdAccount)`。

## 7. 目录与路由

- 资源库模式：读 `zoneconfig` + `zoneunit` + `nodeconfig`（地址取
  `zoneunit.NodeId → nodeconfig.TcpHostPort`），按 `zonemergerecord` 解析合服单元与 owner；
  开放 = `ZoneStatus.OPEN` 且地址存在；空目录直接失败。
- 静态模式：`login.zones[]`，可选每项 `peer`；未配置资源库 `url` 时使用。
- 目录缓存按 `refreshMs` 刷新，失败保留旧值、首次失败抛出；不变量复用
  `misc` 的 `ZoneDirectorySnapshot`。
- 选服路由：目录与路由共用同一快照；已登记单元缺 peer 返回 503 `ZONE_PEER_UNAVAILABLE`；
  未登记区号交默认 owner 做兼容重定向；`hostPort` 来自 owner 的 `user.resolveOrCreate` 结果。
- 动态 placement/租约 owner、版本化路由快照与按组熔断不在本规划，见 §9 相邻规划。

## 8. 交付与验收基线

- P1：`loginserver` 模块、会话凭证与位置写入、最小接口。
- P2：资源库/静态区服目录、合服路由索引、真实只读库用例。
- P3：账号/用户解析契约与实现、Redis token 校验、合服有效区服、会话轮换。
- P4：实名契约与 `/login/{envId}/authIdCard`；`accountidcard` 的 `Name` 使用既有 `AES_ENCRYPT` 口径，
  `IdCard` 为明文存储（schema 注释已纠正）。
- P5：进程内令牌桶限流（按地址/设备维度）、客户端地址解析（受 `trustForwardedFor` 约束）、
  固定字段审计与日志脱敏。
- P6：登录票/实名票、有效区服、恢复窗口、原子轮换与撤销、部署样例、严格 JSON。

已记录的核心验证（截至 2026-12-17）：

- `server-rpc` 全量 271 条：263 通过、8 跳过、0 失败；`loginserver` 全量 114 条：111 通过、3 跳过、0 失败。
- 隔离 Docker + 真实 Redis/MySQL + 真实 `mainserver` 跑通 HTTP→游戏服 `0_1` 登录、合服重定向、
  轮换、在线踢人撤销、离线撤销定向测试与实名；真实 `ResourceZoneLoaderRealDbTest` 通过。
- `/login/{envId}/roles`：单 `mainserver` + 两个真实用户分片，9 个场景（全量、区服、名称包含、名称+区服、
  大小写、字面 `%`、无结果、`zoneId=-1` 400）通过。
- 在线踢人已做真实 Redis 验收；离线撤销仅有定向测试，未跑真实 GM→Redis→游戏服 E2E。
- 未验收：真实双 `mainserver` 的共享库建号/登录/合服切换与迁移保留 token 的双节点重连。
- 2026-12-26 注册人数上限真实进程链路 E2E 通过：独立 MySQL 5.7/Redis + 真实 `mainserver`/`loginserver`，MaxRegisterCount=2
  下顺序建号达上限、第 3 个 409 `ZONE_REGISTER_LIMIT`、`/zones` FULL、满员时已有角色可登录、主服重启后状态保持、8 并发选服恰好
  2 成功 6 拒绝；对账工具 dry-run 无修复动作。
- 后续风险准入与灰度扩展由 §9 相邻规划另行验证，不构成本规划核心契约的验收证据。

## 9. 边界、移交与未完成

### 9.1 本规划待办与验收结论

三项剩余工作的统一勾选清单已合并到
**[archive/plans/done/login-gateway-remaining-todo.md](../done/login-gateway-remaining-todo.md)**（L1–L3 分组 + 前置确认 +
验收结果），避免多处同步：

- [x] **L1 `envId` 多环境路由** — 已实现（`/login/{envId}/*`、每环境独立 Redis/目录/账号/渠道/缓存、配置继承/覆盖）；单测/控制器用例及真实
  MySQL 5.7 + Redis 逻辑库 14/15 隔离 E2E 通过（`LoginMultiEnvRealDbAndRedisE2ETest` 3/3，2026-12-26）— 详见
  `archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md`
- [x] **L2 完整区服目录（标签/可见性、`packageId` 校验）** — 已实现（`packageId` 必填、`PackageStateConfig` 标签过滤、fail-open
  审计）；单测/控制器用例及真实 `platform_test_login` 夹具库 E2E 通过（2026-12-26）— 详见
  `archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md`
- [x] **L3 注册人数上限** — 已实现（`07-resource` 计数/预留表、`ZoneRegisterLimiter`、`PeerUserResolveOperation` 新建分支、
  `ZONE_REGISTER_LIMIT` 409、`/zones` FULL、`ZoneRegisterReconciler`+`ZoneRegisterReconcileMain`）；真实 MySQL 用例 11 条、
  `mainserver`/`loginserver` 回归与真实进程链路 E2E（顺序建号/满员拒绝/已有角色登录/主服重启/8 并发不超发）通过（2026-12-26）—
  详见 `archive/plans/done/login-gateway-registration-limit-plan-2026-12-26.md`

勾选状态只维护在总清单中；本规划仅在验收完成后回写结论。

### 9.2 移交与非目标

| 事项                                                          | 处理                                                            | 归属                                                                                                  |
|---------------------------------------------------------------|-----------------------------------------------------------------|-------------------------------------------------------------------------------------------------------|
| 角色职业/等级/外观及其过滤                                    | 明确不做                                                        | 本规划非目标                                                                                          |
| 封号、改密等安全事件撤销会话                                  | 已实现的管理员踢人可作为统一能力被调用；封号/改密入口与拒绝镜像 | 移交 `risk-unified-entry-plan-2026-12-17.md`                                                          |
| 登录准入、IP 风险挑战、设备档案、信任分级、信号发布、拒绝镜像 | 已接入网关扩展点                                                | 移交 `risk-unified-entry-plan-2026-12-17.md`、`anti-bot-implementation-checklist.md`                  |
| 灰度分组、区服按组可见、按组指标                              | 网关扩展字段与 `CanaryRouter` 已存在                            | 移交 `canary-release-master-plan-2026-12-24.md` 及分册、`s1-group-observability-design-2026-12-25.md` |
| `game_unit_lease` 动态 owner、版本化路由快照、排空与熔断      | 未接入本规划核心链路                                            | 移交 `m1`/`m2`/`m3` 施工设计与 `process-group-canary-design-2026-12-24.md`                            |
| 外部集成测试的配置与清理规范                                  | 独立治理                                                        | 移交 `external-integration-test-configuration-cleanup-2026-12-22.md`                                  |
| 多实例分布式限流                                              | 进程内桶不跨实例                                                | 由网关/代理层另行解决                                                                                 |

## 10. 风险与部署前置

1. `accountidcard.Name`：真实库列类型/字符集必须与 `AES_ENCRYPT(Name)` 匹配；
   验收中的临时列修改不是已交付迁移，生产部署前需核对并单独决定兼容迁移。
2. 账号/角色恢复窗口跨库无事务：已用幂等补写处理，仍需监控补齐告警并核对极端并发。
3. 同批发布：`mainserver` 与 `loginserver` 契约无旧格式兼容路径；部署脚本与滚动升级必须明确顺序。
4. Redis 兼容性：原子命令需兼容部署的 Redis 版本（本地 compose 为 5.x，原子操作走 Lua/受控实现路径）。
5. 票据 TTL 5 分钟：选服与实名流程耗时若增加需重新评估，但不得退化为可重放的一次性语义。
6. 迁移排空保留 token 的双节点重连尚未实测，切换前必须补真实切换验收。
7. 日志脱敏与审计为强约束：不得记录 token、姓名、证件号、渠道凭据或数据库口令。
