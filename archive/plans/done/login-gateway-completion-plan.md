# 登录网关安全与契约闭环实施计划

## 1. 目标与本轮边界

以 [login-gateway-plan.md](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/archive/plans/done/login-gateway-plan.md)
为原始规划，完成此前未真正交付的客户端安全与契约闭环，并用真实 Redis / MySQL / mainserver 验证。

用户已确认：

- 本轮采用“**安全与契约闭环**”范围；
- 尚无真实 HTTP 客户端接入，**不保留旧请求/响应的兼容分支**，直接冻结新契约；
- 真实环境使用**本地隔离 Docker 与测试库**，不清空、不复用现有 `zyd-game-mysql` / `zyd-game-redis` 中的数据。

本轮**不做**：`envId` 多环境路由、`packageId/facilityId` 的完整渠道与包体校验、区服标签/可见性/上次登录列表、可靠的注册人数上限、按
`accountId` 查询全部角色、跨多个游戏节点的选服路由、支付/公告/统计，以及 Redis token 哈希。上述内容必须在原规划中保留为未完成或另立契约，不能继续标成“P1–P5
全部完成”。

## 2. 代码核查结论

### 2.1 已有且应保留的基础

- `loginserver` 已纳入聚合，具备渠道 HTTP 校验、资源库目录、gRPC 账号/用户/实名调用、Redis `st_`/`si_`/位置写入、限流、审计和环回测试。
- 游戏服 `UserLoginParam4Normal` 已按 `st_{token}` 读取事实并核对 `si_{userId}`，旧 DES 路径已删除。
- `AccountResolveReply`、`UserResolveReply` 的 codec 已分别包含 `created`、有效区服与单元字段；问题主要在网关没有完整使用。
- 账号/用户写入已由 `mainserver` 的状态所有者处理，方向正确。

### 2.2 必须修复的偏差

| 优先级 | 事实与位置                                                                                                                                                                                                                                                                          | 后果                                                                     |
|--------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------|
| P0     | [LoginController.java](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/loginserver/src/main/java/com/zyd/game/loginserver/api/LoginController.java#L99-L125) 仅凭请求体中的 `accountId` 选服，不校验 `webSessionId`                                                            | 知道/猜到 accountId 即可为任意账号签发游戏会话                           |
| P0     | [WebSessionStore.java](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/loginserver/src/main/java/com/zyd/game/loginserver/session/WebSessionStore.java#L58-L65) 先 GET 再 DEL；同一份 `webSessionId` 可并发重放，且只用于实名                                                  | 一次性凭证可竞争重放；也无法安全用于选服                                 |
| P0     | [PeerAccountService.java](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/loginserver/src/main/java/com/zyd/game/loginserver/account/PeerAccountService.java#L74-L86) 拒绝与请求不同的 `zoneId`                                                                                | 合服重定向后玩家无法选服                                                 |
| P0     | [PeerUserResolveOperation.java](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/mainserver/src/main/java/com/zyd/game/gameserver/user/login/PeerUserResolveOperation.java#L119-L131) 已有角色返回 `chosen.zoneId`（原始注册区），不是可连接的有效区；新角色返回 `originZoneId` | 客户端可能拿到已停用的老区号，或连接地址与区服不一致                     |
| P0     | RPC 只有 `(accountId, requestedZoneId)`，没有设备/版本；也不执行完整的开放、人数、关闭、迁移、禁用区服检查                                                                                                                                                                          | 网关目录的 `open` 与游戏服实际准入不一致，可能在不可登录区服建号         |
| P1     | `LoginResult` 只有 `accountId/webSessionId`；`firstLogin/hadAuth/isAdult` 未交付；账号 RPC 的 `created` 被丢弃                                                                                                                                                                      | 登录后的客户端流程缺少规划要求的状态                                     |
| P1     | `ChooseZoneResult.createUser` 写死 `false`；RPC 的 `created/zoneUnitId` 被丢弃；位置使用目录中的单元/地址                                                                                                                                                                           | 首次角色标记错误；合服时可能写错位置与连接地址                           |
| P1     | [RedisSessionStore.java](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/loginserver/src/main/java/com/zyd/game/loginserver/session/RedisSessionStore.java#L52-L72) 轮换是 GET→DEL→SET→EXPIRE 多条命令，失败会留下半套会话；`WebSessionStore` 也非原子                         | Redis 故障或并发请求可造成旧 token 未撤、新 token 无 `si_`、永不过期键等 |
| P1     | [SessionHelper.java](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/mainserver/src/main/java/com/zyd/game/gameserver/user/job/SessionHelper.java#L74-L88) 普通关服只删 `sloc_` 并续期 `si_`，不撤销 token；踢人/封号/改密没有统一撤销入口                                     | “可撤销”未真正实现；显式踢人后旧 token 在 TTL 内仍可重新登录             |
| P1     | [PeerAccountResolveOperation.java](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/mainserver/src/main/java/com/zyd/game/gameserver/user/account/PeerAccountResolveOperation.java#L96-L115) 抢渠道映射成功后，账号行/账号数据行失败会留下半建账号；重试把它当老账号            | 重试不再补建 `account/accountdata`，后续登录可能读到不完整账号           |
| P1     | [PeerUserResolveOperation.java](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/mainserver/src/main/java/com/zyd/game/gameserver/user/login/PeerUserResolveOperation.java#L100-L116) 先插 mapping，再插 userdata；后者失败后重试直接复用 mapping，不补 userdata                | 可能永久留下“有 userId、无角色行”的账号映射                              |
| P2     | [HttpChannelVerifier.java](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/loginserver/src/main/java/com/zyd/game/loginserver/channel/HttpChannelVerifier.java#L128-L203) 用字符串搜索解析 JSON，不校验字段路径、重复键、转义和响应大小                                        | 非约定 JSON 可能被误解析；错误响应有内存放大风险                         |
| P2     | 资源目录把时间未到/已结束、停用、缺地址都折叠为 `open=false`，列表没有原因；注册上限/标签/上次登录未实现                                                                                                                                                                            | 客户端无法区分“维护、未开、已满”；原 §4.2 只完成简化版                   |
| P2     | 启动期只校验 Redis；空目录/未配渠道/未配 peer 要到首个请求才暴露；无真实进程启动与部署包验收                                                                                                                                                                                        | “能构建”不等于“可部署”；漏配发现过晚                                     |
| P2     | 原规划状态与实际不符；`plan-status.md` 只写“剩真实环境联调”                                                                                                                                                                                                                         | 后续工作误判为只剩部署验收                                               |

### 2.3 已排除的误报

- `accountidcard` 的 SQL 是 `AES_ENCRYPT(?, ?)` 加密 **Name**，`IdCard`
  以明文写入；当前读取身份证不解密是正确的。只修正 [database-schema.md](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/docs/reference/database-schema.md#L134)
  和 [account.schema.sql](file:///c:/Users/Zyd/Desktop/Warehouse/game-platform/db/schema/90-external/account.schema.sql#L49)
  中“身份证被 AES 加密”的错误注释，**不改加密/解密行为**。
- 普通 TCP 断线不能直接撤销 token：现有重连依赖同一凭证；只有显式登出、管理员踢人、封号等安全事件才撤销。是否增加主动
  `/login/logout` 由后续客户端协议决定，本轮不新增非必要 HTTP 接口。

## 3. 目标契约（本轮冻结）

### 3.1 `POST /login/auth`

请求：

```json
{"platform":"sdk","token":"channel-token","facilityId":"device","os":"windows","clientVersion":"1.0"}
```

响应：

```json
{
  "accountId": 100,
  "loginTicket": "opaque",
  "idCardTicket": "opaque",
  "firstLogin": false,
  "hadAuth": true,
  "isAdult": true
}
```

- `loginTicket`：5 分钟、服务端存储、**不一次性消费**；用于 `/login/zones` 与 `/login/choose`，可重复提交，重复选服表示轮换/重选。
- `idCardTicket`：5 分钟、**原子一次性消费**；只用于 `/login/authIdCard`。
- 两张票据用途隔离，不能拿实名票选服，也不能拿登录票实名。
- `firstLogin` 来自账号 RPC 的 `created`；`hadAuth/isAdult` 来自同一次账号读取/实名状态查询。新账号为 `false/false`。
- 每次成功渠道登录轮换两张票据；旧票据删除。票据与 `accountId` 绑定，请求体不再接受可用于授权的 `accountId`。

### 3.2 `POST /login/zones`

请求：`{"loginTicket":"...","packageId":"..."}`；`packageId` 本轮只做长度/空白校验和审计字段，不参与渠道归属判定。

响应每项至少包含：

```json
{
  "zoneId": 18,
  "zoneUnitId": 18,
  "name": "s18",
  "hostPort": "127.0.0.1:60201",
  "state": "OPEN",
  "selectable": true,
  "mergedFrom": []
}
```

- `state` 先可靠区分 `OPEN`、`CLOSED`（停用/未到时间/已结束/地址缺失）；`FULL`、`MIGRATING`、`DISABLED`
  只有在目录/心跳能提供可靠依据时才返回，否则由 choose 阶段回明确业务码。
- 不返回 `lastLogin`、注册上限或标签过滤结果；这些仍属未完成项。
- 列表是候选目录，不是最终授权；最终区服、准入和地址以 `user.resolveOrCreate` 为准。

### 3.3 `POST /login/choose`

请求：

```json
{"loginTicket":"...","zoneId":18,"deviceInfo":"...","os":"windows","clientVersion":"1.0"}
```

响应：

```json
{
  "sessionId":"opaque",
  "userId":17000000001,
  "accountId":100,
  "zoneId":18,
  "zoneUnitId":18,
  "hostPort":"127.0.0.1:60201",
  "createdUser":false
}
```

- 账号只从 `loginTicket` 解析；请求里出现额外 `accountId` 字段直接拒绝（严格 JSON 未知字段策略），避免“看起来校验了、实际还用旧字段”。
- 请求区服可以是未加载的合服老区；网关不再要求它等于 RPC 返回区服。
- RPC 返回**有效可登录 zoneId、unitId、hostPort、created**。网关以 RPC 结果写 `st_` 的 `zoneId` 和位置值，不再用原请求覆盖。
- 成功签发新 token 后才使旧 token 失效；任一步失败不得留下“新 `si_` 指向未写完整的新 `st_`”。客户端可使用原 `loginTicket`
  安全重试。
- 同一个 `loginTicket` 的并发 choose 必须串行化（票据级锁或等效原子操作），避免两个响应各自返回不同 token、最后只有一个可用。

### 3.4 `POST /login/authIdCard`

请求：`{"idCardTicket":"...","name":"...","idCard":"..."}`。移除请求体中的 `accountId`。

- 账号只从票据获得；票据无论业务成败均一次性消费。
- 响应保留 `outcome/adult`；`ALREADY_AUTHENTICATED` 按幂等成功处理，HTTP 200。
- 严格限制请求体大小与字符串长度；异常响应、审计和日志不回显姓名、身份证、票据或渠道 token。

### 3.5 错误口径

- 票据缺失、无效、过期、用途不符：401；
- 请求格式/未知字段/超长：400；
- 区服不存在或不可选：409，并带稳定的机器可读 reason（`ZONE_NOT_FOUND`、`ZONE_CLOSED`、`ZONE_FULL`、`ZONE_MIGRATING`、
  `ZONE_DISABLED`）；
- 账号/用户所有者不可用、超时、响应畸形：503；
- 内部数据不一致（例如 mapping 指向缺失用户行）：503 + 告警日志，**不得自动另建角色覆盖**；
- 限流：429。

## 4. 实施步骤（依赖顺序）

### 阶段 A：先冻结契约并补失败测试

1. 更新原文档 §4/§6/§7 的状态与上述 HTTP 契约，明确哪些是本轮交付、哪些仍未做；在 `archive/history/plan-status.md` 同步真实状态。
2. 在 `server-rpc` 为账号状态与用户解析做**显式版本升级**：
    - `AccountResolveReply` 增加 `hadAuth`、`adult`（必要时增加 `accountExists`，但 `created` 已足够表达首次账号）；
    - `UserResolveRequest` 增加 `deviceInfo/os/clientVersion`；
    - `UserResolveReply` 增加 `hostPort`、`rejectionReason`（或新增显式 `UserResolveOutcome`，不使用 ordinal）；
    - 按 codec 规范升版本或增加 v2 操作，保留长度上限、尾部字节和非法枚举校验。由于网关与游戏服同批上线，可直接切到
      v2，但必须在文档写明不能混部旧版本。
3. 先补测试：无票据/他人 accountId 选服返回 401；实名票不能选服、登录票不能实名；并发消费只有一个成功；合服返回值原样穿透；
   `createdUser` 来自 RPC；位置使用有效区服/地址；故障时无半套会话。

涉及：`archive/plans/done/login-gateway-plan.md`、`archive/history/plan-status.md`、`server-rpc/.../account/*`、
`loginserver/src/test/**`。

### 阶段 B：修复账号/用户状态所有者

4. 在 `PeerAccountResolveOperation` 中补齐账号恢复：
    - 渠道 mapping 已存在但账号行/accountdata 缺失时，按同一 `accountId` 幂等补建；
    - 区分“本次新建账号”和“mapping 竞争失败后恢复”；`created` 只在账号主体首次创建时为 true；
    - 账号状态读取使用 `accountidcard` 的既有明文身份证口径与 `IdCardUtil`，返回 `hadAuth/adult`；不得把密文/空值当作已实名。
5. 在 `PeerUserResolveOperation` 中：
    - 先解析有效 `Zone`，再执行与 `AbstractLoginRegistrar` 一致的准入检查；抽取共享的 `LoginZoneAccess`
      （开放、人数、即将销毁、PlacementGate、`disableLoginZone`），不要在 RPC 里复制一套逐渐漂移的判断；
    - 已有角色返回 `zone.getZoneId()`（当前可连接的有效区），同时保留 `originZoneId` 仅用于日志/校验；`zoneUnitId` 与
      `hostPort` 来自该有效 Zone/LocalEndpoint；
    - 对 mapping 与 userdata 做一致性检查；缺 userdata 时显式失败并告警，不盲目新建；
    - 新建路径以 `account2zone` 唯一键为竞争裁决：插入成功后若 userdata
      写入失败，重试必须能识别并补做“未完成的建号”，或引入可恢复的状态标记；至少保证不会永久卡在半建状态。优先采用幂等补写
      userdata + 明确完成标记，具体方案在编码前用现有 DAO/事务能力做最小验证，不新增跨库事务假设；
    - `ZONE_NOT_FOUND/ZONE_FULL/ZONE_CLOSED/...` 返回稳定 reason，而不是所有拒绝都变 503。
6. 将管理员踢人接入会话撤销：在 `UserService.kickOutUser4Amdin` 成功路径（或统一的显式安全注销入口）删除当前 `st_` 与 `si_`
   ，并保留普通断线重连不撤销的语义；新增 `SessionHelper.revokeCurrentSession(user)`，只在能确认 `si_` 指向该 token 时删除对应
   `st_`。离线踢人若要生效，需要按 `userId` 删除 `si_` 并先读出旧 token 删除 `st_`；本轮至少覆盖在线踢人，离线场景在文档中保留限制，不假装已完成。

涉及：`mainserver/.../user/account/*`、`user/login/PeerUserResolveOperation.java`、
`user/login/AbstractLoginRegistrar.java`、`user/job/SessionHelper.java`、`user/UserService.java`、相关 DAO 与测试。

### 阶段 C：修复网关票据、会话写入与 HTTP 层

7. 将 `WebSessionStore` 拆成带用途的 `LoginTicketStore` 与 `IdCardTicketStore`（或一个 store + `purpose` 字段/独立前缀）：
    - 键含用途与账号；登录票可 GET，实名票必须原子 GETDEL；
    - 给 `RedisNode` 增加受控的原子操作（优先 `GETDEL`；若需兼容 Redis 5，则用 Lua `EVAL`，由 `JedisRedisNode`
      实现，测试替身实现同样语义）；不允许在业务层继续“GET 后 DEL”；
    - 票据值只存 `accountId`/用途/过期由 TTL 强制；token 仍只保存于 Redis。
8. 重写 `RedisSessionStore.issue`：
    - 用 Lua 脚本完成“读旧 `si_` → 条件删旧 `st_` → 写新 `st_` + TTL → 写新 `si_` + TTL”，以 `si_` 的条件写入保证并发轮换只有一个当前
      token；
    - 若暂不引入 Lua，则退化为“新 token 先写完整 → 票据级互斥 → 比较并替换 `si_` → 删旧 `st_`”，并用真实 Redis 故障注入验证不会出现无
      `st_` 的当前 `si_`；
    - `revoke` 同样使用比较删除，避免误删新会话；`sloc_/sploc_` 的 TTL 与清理口径单独核对，不能因加会话 TTL 误删长期位置数据。
9. 调整控制器与 DTO：
    - `/login/auth` 调用扩展后的账号 RPC，返回两个票据和实名状态；
    - `/login/zones`、`/login/choose` 从登录票取 accountId；
    - `/login/choose` 使用 `UserResolveReply` 的 `created/effectiveZoneId/unitId/hostPort`，校验正值和地址格式后写会话与位置；
    - 增加统一严格 JSON 配置（未知字段、重复字段、最大请求字节）与异常到 HTTP 状态的映射；不要把内部异常
      message、SQL、对端地址返回给客户端；
    - 审计增加 `ticketPurpose`/`reason`，但不记录票据值；`/login/zones` 也纳入限流与审计（只读可使用较宽松的独立桶）。
10. 将渠道 JSON 的字符串搜索替换为 Spring/Jackson 树模型或有大小上限的流式解析，只接受顶层 `code/data`
    约定路径，拒绝重复关键字段、错误类型和超大响应；保留现有平台字段名可配置能力。

涉及：`loginserver/.../api/*`、`session/*`、`account/*`、`channel/HttpChannelVerifier.java`、`config/*`、`audit/*`，以及
`data-support` 的 Redis 原子命令与测试。

### 阶段 D：目录、配置和部署可检查性

11. `ResourceZoneLoader` 补充读取 `EnableLimitRegister/CurRegisterCount/MaxRegisterCount/MaxOnlineCount` 中可靠可用的字段；无法确定
    `CurRegisterCount` 语义时不把它当作注册上限，只保留在线人数/心跳可支持的状态。目录输出从单一 `open` 扩展为
    `state/selectable/reason`，静态配置同步支持。
12. 增加启动配置健康检查：
    - 启动时验证 Redis 连接、至少一个可用渠道端点配置、account peer 可解析、目录非空；
    - 账号对端采用“启动不连接、就绪探针说明未就绪”的方式，避免 mainserver 尚未启动时网关进程直接崩溃；
    - Actuator health 只暴露聚合状态，不泄露地址、口令、堆栈。
13. 补可执行部署样例（不新增文档站点）：`loginserver/src/main/dist` 的启动脚本/外部 `application.yml.example`，明确环境变量、TLS
    反代、`trustForwardedFor`、限流、Redis、资源库只读账号、peer token、日志脱敏和滚动升级需同批部署的要求；如现有 `gm` 的
    assembly 模式可复用则复用，不引入第二套发布结构。

### 阶段 E：自动化验证与真实环境验收

14. 运行并修复受影响模块：
    - `mvn -o -pl server-rpc,data-support,loginserver -am test`；
    - `mvn -o -pl mainserver -am test`（若全量受并行 WIP 影响，至少运行账号/登录/Session/Redis/SourceHygiene 相关测试并如实记录）；
    - 全量 `mvn -o test` 或 `mvn -o install -DskipTests` 验证聚合与依赖边界。
15. 将现有环回测试升级为“真实 mainserver 规则可嵌入”的契约测试：至少直接执行 `PeerUserResolveOperation.ResolveService`
    的有效区服/拒绝分支（用测试 DAO 接缝或真实库），不再只用固定返回 `ZONE_ID` 的模拟实现证明合服正确。
16. 真实隔离环境：
    - 为本次验收启动独立 project/容器（例如 `zyd-login-it-mysql`、`zyd-login-it-redis`）和动态宿主端口，使用一次性 root
      口令；不操作现有 `zyd-game-*` 容器/卷；
    - 通过 `OpenServerMain`/`LocalResourceDbInitializer` 在该实例初始化隔离库与区服，创建专用测试账号；校验后停止并删除本次容器/卷，不执行全库删档；
    - 启动真实 mainserver（临时外部配置指向该 MySQL/Redis、固定可用 TCP/peer 端口）和真实 `loginserver`（随机端口、测试渠道
      HTTP stub）；
    - 用真实 HTTP 与 Redis 命令验证：首次登录、重复登录、选服、`st_/si_/sloc_/sploc_`、游戏服 `0_1` 正式登录、同账号重选后的旧
      token 失效、错误/他人票据、实名一次性与 `hadAuth/isAdult`、mainserver 不可用时 503；
    - 构造两个区服属于同一单元的合服夹具，验证旧 `zoneId` → RPC 有效 `zoneId/hostPort` → Redis 位置 →
      游戏服登录回包一致；不执行不可逆的真实合服数据搬迁；
    - 用真实 Redis 验证并发票据消费、并发 choose、Redis 重启/故障后的错误响应与恢复；
    - 验证管理员踢人后旧 token 不能再次登录，普通断线后同一 token 仍可重连；
    - 运行 `ResourceZoneLoaderRealDbTest` 指向隔离实例，证明只读 SQL 与真实 schema 匹配。
17. 最后回写原规划：逐项标注“已交付 / 未交付 / 被后续设计取代”，记录实际测试命令、用例数、真实环境结论和仍受限事项；不得把未执行的验收写成完成。

## 5. 依赖与兼容性

- **同批发布**：RPC 线格式和请求字段变化要求 `mainserver` 与 `loginserver` 同批升级；不做新旧 codec 长期共存。滚动部署期间先升级
  mainserver，再升级网关，或先停机窗口发布。
- **Redis**：若使用 `GETDEL` 需要 Redis 6.2+；本地 compose 当前是 5.0.5，因此优先使用兼容 Redis 5 的 Lua `EVAL`
  ，避免为验收升级生产假设。
- **数据库**：不改表结构即可完成大部分修复；若建号恢复需要持久化阶段标记，则必须新增幂等 DDL、更新 `db/schema` 与
  `docs/reference/database-schema.md`，并单独评审，不能把状态藏在 Redis 里冒充账号事实。
- **模块边界**：`loginserver` 仍不得依赖 `mainserver`。共享规则可下沉到 `misc`，或保留为 RPC 所有者实现；不能为了复用 `Zone`
  而反向依赖。
- **现有工作区**：仓库已有大量与本任务无关的未提交修改；只编辑本计划列出的登录/账号/会话相关文件，不回滚、不格式化无关文件、不创建提交。
- **安全**：测试不得使用真实玩家身份证、真实渠道 token 或生产口令；临时连接文件放仓库外并在结束后删除。

## 6. 验证清单

- [ ] 无票据、伪造票据、过期票据、错误用途票据、他人 accountId 均不能选服或实名。
- [ ] 同一实名票据并发/重复使用最多成功一次；登录票在 TTL 内可重试且绑定同一账号。
- [ ] 合服老区选服返回有效 zoneId/unitId/hostPort，会话与位置全部使用有效值。
- [ ] `firstLogin`、`createdUser`、`hadAuth`、`isAdult` 与真实 DB 状态一致。
- [ ] 已实名账号不会被第二次实名覆盖，重复请求返回一致的成年状态。
- [ ] 区服关闭/满员/迁移/禁用时不会建号或签发“成功但进不去”的会话。
- [ ] Redis 异常、RPC 超时、userdata 缺失均明确失败，不产生假 id 或不可恢复的半建 mapping。
- [ ] 轮换/撤销不会误删新 token；普通断线重连仍有效，显式踢人后旧 token 失效。
- [ ] 日志、异常响应、审计不包含 token、姓名、身份证、渠道凭据和数据库口令。
- [ ] 真实 MySQL/Redis + mainserver + loginserver 的完整 HTTP→TCP 登录链路通过。
- [ ] 文档状态与代码、测试和实际验收证据一致。

## 7. 风险与处理

| 风险                                                                       | 处理                                                                                                                |
|----------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------|
| 建号“mapping 已提交、userdata 未提交”跨两个分片/库，无法用一个本地事务覆盖 | 先复现并明确窗口；采用可恢复的幂等补写/完成标记，禁止盲目覆盖已有用户。若需要 schema 变更，先单独评审并保持迁移幂等 |
| Lua 脚本与现有 `RedisNode` 精简接口冲突                                    | 在 `data-support` 增加一个明确的原子操作方法，测试替身实现相同语义；不向业务暴露 Jedis                              |
| 多游戏节点各自只加载部分 Zone，单点 peer 无法解析任意区服                  | 本轮明确只验证单节点/该 peer 拥有目标单元；多节点路由列为未完成，不在网关复制全局拓扑猜测                           |
| 严格 JSON 未知字段会影响潜在调用方                                         | 用户已确认无旧客户端；在文档中一次性公布新请求格式，不做静默忽略                                                    |
| 真实 mainserver 启动受当前工作区其他 WIP 影响                              | 先编译相关模块并记录真实失败；必要时只做隔离 worktree/最小运行装配，不修改无关 WIP，也不把未运行写成通过            |
| 管理员踢人与断线关闭存在并发竞态                                           | 撤销使用条件删除；迟到的普通关闭不得删除新会话；以并发测试验证“只删当前 token”                                      |
| 范围再次膨胀到完整账号/角色目录                                            | 严格按 §1 停止；未完成的 env/标签/上次登录/注册上限保留在原规划待办，另开阶段                                       |

## 8. 完成定义

本计划完成的标准不是“P1–P5 全部打勾”，而是：
**一个已通过渠道鉴权的账号只能为自己选服；网关签发的会话一定对应游戏服认可的有效区服和真实角色；账号/角色创建可恢复；实名状态真实可见；显式撤销有效；真实隔离环境的
HTTP→游戏服登录与重连通过**。其余原规划项按 §1 明确留待后续。
