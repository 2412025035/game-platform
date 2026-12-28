# 邮件链路收口、RPC 单发与全服模板实施计划

> **实施进度：✅ 已完成并验收（2026-12-26 收口，由 `docs/plans/todo/` 移入 `archive/plans/done/`）。**
> 2026-12-23 已完成真实 MySQL 5.7 DDL/迁移与并发发号验收（含旧结构迁移模拟、
> `db/history/2026-12-23/10-mail-seq-init.sql`）及真实双分片验收（`DualShardMailRealDbTest` 3 条 +
> mainserver 邮件测试包 31 条，证据 `platform-results/2026-12-23_mail-real-db/`）。
> 2026-12-23 另完成单节点 **GM HTTP→RPC→领取端到端**实测（真实 mainserver + 真实 GM，
> `platform-results/2026-12-23_mail-e2e/`）。
> 2026-12-26：**多节点路由**落地（`PeerMailSendForwarder` 按 `ZoneUserCallRouter` 把请求转发到
> 归属节点；`PeerMailSendForwarderTest` 12 条含真实 gRPC loopback，`PeerMailSendOperationTest` 5 条，
> 新增 `PeerExtensionMailForwarderTest` 3 条；补空候选落本地、对端拒绝/不支持映射、多候选切换、非法 peer、
> 装配退化与入参 `BAD_REQUEST`）；**protoc 注释**刷新（注释不进 `.ds`，映射标签未变，
> `MailProtoContractTest` 3 条）。**真实库转发补强**：新增 `ForwardedMailRealDbTest` 2 条（真实 gRPC
> 入口 A → 归属 B → 真实 MySQL 分片 `platform_test_mail_forward`），带真库配置复跑 mainserver
> 真库用例全集 **181 条 / 0 失败 / 1 跳过**（跳过项为需独立 `-Dplatform.resource.db.properties` 的
> `ResourceDbConfigLoaderTest`），证据 `platform-results/2026-12-26_mail-forwarding/`
> （`TEST-CASES.md`、`TEST-CASE-GAPS.md`、`mainserver-real-db-tests-after-gap.log`）。
> 仍为可选的加测：真实双 mainserver 进程启动式转发端到端（未做，不阻塞收口；同一链路已由真实 gRPC
> 双节点 + 真实 MySQL 用例覆盖）。发布前运维窗口须先停旧 `MAX+1` 写入并执行 `10-mail-seq-init.sql`。

## 一、已核对的现状

`archive/plans/done/mail-delivery-design-2026-11-27.md` 顶部“GM 接口与页面、proto/handler、数据库清单未完成”已过时。当前已有：

- GM 发信、查询、撤回接口与 `MailsView.vue`，但单发仍写 `platform_gm.user_mail_outbox`，不是 RPC。
- `user_mail_outbox` → `MailOutboxDeliverMain` → `user_z<originZoneId>.user_mail` 的离线投递、重试、幂等与懒删除。
- 玩家列表、已读、领取协议 `90_2_0/1/2`、`MailboxService`、串行化、`flushOwner` 后再标记领取。
- 跨服 `user.mail.deliver`、邮件保留清理 CLI、`database-schema.md` §4.6f/§4.6h。

同时确认以下问题：

1. 旧文档仍写 `platform_mail`、`mail:<MailId>`、邮箱满 100 拒收等已被取代的内容。
2. GM 视图的 `readAtMs/claimedAtMs` 恒为 null，页面却用 `claimedAtMs` 控制撤回按钮；后端实际只允许撤回 `PENDING`
   ，与投递器中“已投递且已撤回”的兼容链路口径不一致。
3. 普通邮件使用 `MAX(MailId)+1`，邮件删除后可能复用编号；领取键却由 `(userId, mailId)` 派生。
4. 没有全服、原始区服、合服单元发送能力；没有批次/模板、幂等创建和停止领取能力。
5. 现有 `userdata` 属于外部角色库，`user_z*` 是资产分片。不能为了全服发送直接扫描 `user_z*.userdata`。

工作区已有其他未提交改动。实施时只定点修改邮件及其直接依赖文件，不处理无关模块、不创建 Git 提交。

## 二、用户已确认的目标与边界

1. **少数指定玩家**：直接经 mainserver RPC 投递，**不写 outbox**；一次可提交多个明确 `userId`，逐人返回结果。
2. **全服/区服**：支持全游戏、指定原始区号、指定合服单元；**不为每个玩家复制一封邮件或一行 outbox**。
3. 全服邮件只保存一份模板与可见范围；玩家首次已读/领取时才写个人状态。
4. 页面创建全服邮件时二次确认范围；创建请求使用幂等键，重试不产生第二个模板。
5. “发送时已有角色”与“未来新角色”由发送选项决定：

- 不允许未来角色：按玩家 `userdata.RegisterTime <= 模板创建时刻` 判定；
- 允许未来角色：不做注册时间限制。

6. 全服模板可停止领取，但**不追回已领取物品**；停止后不可再领，不做逐人扣款。
7. 普通邮件 `MailId` 改为持久发号，删除/清理邮件不回退；同时把领取命令身份持久化，避免以后编号规则变化影响判重。
8. 撤回统一为：普通邮件仅 `PENDING` 的历史 outbox 记录可撤回；已投递普通邮件不提供撤回。全服模板使用独立的 `TERMINATED`
   停止领取语义。
9. 本轮不做：账号下全部角色、上传文件名单、审批后执行、已领取物品追回、全服邮件逐人投递进度。

## 三、总体设计

### 3.1 普通邮件：RPC 直投 + 持久编号

新增 GM → mainserver 的 `user.mail.send` 契约，不复用跨服 `user.mail.deliver` 的固定 `operator=cross-server` /
`ACTIVITY_REWARD` 语义。

- GM 校验操作员、附件白名单、目标区服范围与人数上限。
- 每个请求携带客户端生成并在重试中保持不变的 `requestKey`；服务端派生稳定的 `sourceCommandId`，例如
  `gm:<requestKey>:<userId>`。
- RPC 携带 `operator`、`reason` 和完整载荷摘要。mainserver 按 `(UserId, SourceCommandId)` 判重：
    - 同键同载荷：返回 `DUPLICATE`，不重复插入；
    - 同键不同载荷：明确返回 `SOURCE_CONFLICT`，不能静默当成功；
    - 超时/连接失败/`FAILED`：结果可能未知，页面保留原 `requestKey`，只允许按原键重试，不换键重发。
- 多收件人不做全批事务：逐人返回 `DELIVERED` / `DUPLICATE` / `REJECTED` / `UNKNOWN`，页面可只重试未确定项。
- 现有 outbox 与 `MailOutboxDeliverMain` 仅用于历史 `PENDING` 行和升级兼容，不再承接新的 GM 单发；待积压排空后再决定是否退役，本轮不删表、不删
  CLI。

### 3.2 普通邮件：每用户持久发号

在每个 `user_z*` 新增 `user_mail_seq`：

```text
UserId PK
NextMailId BIGINT NOT NULL
```

分配方式为低成本 CAS，不使用 `MAX+1`：

1. 首次访问时用该用户现有 `MAX(MailId)+1` 初始化；
2. 读取 `NextMailId`；
3. 条件更新 `NextMailId = old + 1 WHERE UserId=? AND NextMailId=old`；
4. 更新成功后使用 `old`；冲突则重读重试。

已分配的序号不因邮件删除、保留清理或懒删除而回退；插入失败最多产生空洞。GM outbox 投递器、跨服/RPC 投递和测试造数统一走同一分配器。

`user_mail` 新增/启用 `ClaimCommandId`：

- 新邮件插入时写入稳定值；旧行该列为 NULL 时回退到 `mail:<userId>:<mailId>`。
- 领取、领取后的 `ClaimCommandId` 回写以及对账均以该列为准。
- `user_item_command` 的唯一约束不变；`ClaimCommandId` 长度继续满足 `VARCHAR(64)`。

**发布约束**：新旧写入端不能在未初始化序号的情况下并发使用两套编号算法。上线前必须停掉旧投递器/旧 mainserver 的邮件写入，完成各分片
`user_mail_seq` 初始化，再启用新版本；或由部署脚本在确认无旧写入后执行初始化。该约束写入部署文档。

### 3.3 全服邮件：全局模板 + 分区范围 + 玩家懒状态

模板放 `platform_gm`，由 GM 写入，mainserver 只读；个人状态放玩家自己的 `user_z*`。

建议表：

**`mail_broadcast`**

- `BroadcastId`：GM 应用侧生成的正整数。
- `Operator`、`IdempotencyKey`、`PayloadDigest`。
- `ScopeType`：`ALL` / `ZONE` / `UNIT`。
- `ScopeId`：ZONE 存原始区号，UNIT 存合服单元 id；ALL 为空。
- `IncludeFuture`：是否允许创建后新注册角色看到。
- `Title`、`Body`、`Attachments`、`Reason`、`MailType`。
- `CreatedAtMs`、`ExpireAtMs`、`Status`（`ACTIVE` / `TERMINATED`）、`TerminatedAtMs`。
- `UNIQUE(Operator, IdempotencyKey)`。

**`mail_broadcast_zone`**（platform_gm）

- `BroadcastId`、`OriginZoneId`，主键 `(BroadcastId, OriginZoneId)`。
- ZONE 保存一个原始区；UNIT 在创建时解析并冻结该合服单元当时的全部原始区。
- ALL 不写范围行，表示全部原始区；是否包含未来角色仍只由 `IncludeFuture` 决定。
- 冻结的目的：合服以后，旧邮件的可见人群不随单元拓扑变化；GM 授权校验也使用同一份解析结果。

**`mail_broadcast_state`**（每个玩家分片）

- `UserId`、`BroadcastId`。
- `ReadAtMs`、`ClaimedAtMs`。
- `ClaimCommandId`：`broadcast:<broadcastId>:<userId>`。
- `PRIMARY KEY(UserId, BroadcastId)`。

没有 state 行代表未读、未领；首次已读或领取时才 upsert。模板和状态都不需要为每个玩家预生成行。

**可见性**同时满足：

1. 模板未过期；
2. 区服范围匹配：ZONE/UNIT 都查创建时冻结的 `mail_broadcast_zone`，按 `userId` 的 `originZoneId` 命中；ALL 不限原始区；
3. `IncludeFuture=true`，或玩家 `RegisterTime <= CreatedAtMs`；
4. `TERMINATED` 后不可领取。停止的模板在原过期时刻前可继续显示为失效状态，过期后与普通邮件一样不再列出。

**协议兼容**：现有 `MailEntry.mailId` 是 `int64`，全服模板使用负数虚拟 id：`mailId = -BroadcastId`；普通邮件继续为正数。
`90_2_1` 和 `90_2_2` 按正负分流到普通邮件或全服状态，不新增玩家命令号。新客户端可增加可选 `source` / `broadcastId`
字段用于展示和排障，但旧字段号不变。

**领取**：仍在该用户串行上下文中执行：

```text
校验模板范围、注册时间、有效期和 ACTIVE
→ UserItemService.grant(commandId = broadcast:<broadcastId>:<userId>)
→ flushOwner(userId)
→ upsert mail_broadcast_state.ClaimedAtMs
```

崩溃窗口与普通邮件一致：物品和余额已落库、状态未写时，玩家重试，命令判重返回原结果并补写状态。停止操作与正在执行的领取没有跨库事务；已越过最后一次状态检查的在途领取可能完成，这是“停止新领取、不追回”的明确边界。

**范围授权**：GM 操作员配置了 `zoneIds` 时，ALL 必须拒绝；ZONE 必须属于白名单；UNIT 必须先解析其全部原始区并确认是白名单子集。附件仍走现有物品种类/defineId
白名单。

### 3.4 mainserver 读取 platform_gm

新增独立的只读广播模板连接配置，复用 `ActorPermitExpansionLogConfig` 的 `platform_gm` 连接推导方式，但不共享其异步写入器或生命周期：

- 支持 `-Dcom.zyd.game.mailBroadcastConfigPath`；
- 未显式配置时可从 `msWorkspaceConfig.xml` 的 `Resource_URL` 推导同实例 `platform_gm`；
- 查询失败必须在邮箱响应中明确标记 `mailBroadcastUnavailable`，不能静默当成“没有全服邮件”；
- 该故障不影响普通邮件和物品领取，但也不能让 GM 误以为全服邮件已对玩家生效。

## 四、涉及文件与模块

- `db/schema/13-platform_gm.schema.sql`：`mail_broadcast`、索引和幂等唯一键。
- `db/schema/20-user_z.schema.sql`：`user_mail_seq`、`mail_broadcast_state`、`ClaimCommandId` 幂等补列。
- `misc/.../mail/`：持久发号器、普通邮件仓储、广播模型/仓储、载荷摘要与状态判据。
- `server-rpc/.../usermail/`：新增 GM `user.mail.send` 契约、codec、请求/响应；保留跨服 deliver。
- `mainserver/.../user/mail/`：普通/RPC 投递、广播列表/已读/领取、注册时间判断、platform_gm 只读仓储及装配。
- `mainserver/.../peer/`：`PeerMailSendOperation`；复用现有 peer token 与错误映射。
- `ops-toolkit/.../mail/`：outbox 投递改用持久发号器，不再 `MAX+1`。
- `gm/.../mail/`：RPC 客户端、直接发送服务、广播创建/查询/停止、区服范围解析与授权。
- `gm-web/frontend/src/views/MailsView.vue`、`api.js`、`i18n.js`：多玩家 RPC、全服范围、未来角色选项、幂等重试和停止领取；撤回按钮只依据真实
  `deliveryStatus`。
- `proto/.../mail.proto`、`.ds`、`mapping/mail.xml`：负数虚拟 id 与可选新字段说明，必要时重新生成产物。
- `archive/plans/done/mail-delivery-design-2026-11-27.md`、`docs/reference/database-schema.md`、
  `docs/reference/user-guide.md`、`gm/README.md`、`archive/history/plan-status.md`：以现行实现覆盖过时表述，并登记验收证据。

## 五、实施顺序

1. **冻结契约与迁移**：确定表结构、`sourceCommandId`/摘要格式、负数虚拟 id、旧 `ClaimCommandId` 回退；写出旧邮件和序号初始化
   SQL。
2. **持久编号与普通邮件判重**：实现 `user_mail_seq` CAS、`ClaimCommandId`、同键载荷校验；先补并发和删除后不复号测试。
3. **RPC 直发**：新增 GM send 契约和 mainserver handler，接通 operator/reason、逐人结果、UNKNOWN 与原键重试；GM 页面改为明确
   userId 列表。
4. **广播存储与读路径**：建模板/个人状态表，实现 platform_gm 只读连接、范围与注册时间判定、合并普通/广播列表及未读数。
5. **广播已读/领取/停止**：按正负 id 分流，复用用户串行闸门、物品发放、`flushOwner` 和崩溃自愈；实现 `TERMINATED`。
6. **GM 与前端**：广播创建、幂等键、范围二次确认、未来角色选项、列表和停止操作；清理虚假的“GM 已跟踪领取”展示。
7. **保留清理与运维文档**：明确 `user_mail_seq` 永不随邮件删除；为广播模板/状态补保留口径和清理入口（若扩展现有 CLI，保持默认
   dry-run、先归档后删除）。
8. **全量验证与文档收口**：跑相关模块测试、真库用例、前端构建与协议守卫；更新设计文档和 `plan-status.md`。

## 六、验证要求

- `misc`：附件/摘要、CAS 发号并发、删除后编号不复用、同 `sourceCommandId` 同/不同载荷。
- `mainserver`：
    - 普通邮件 RPC 幂等、超时 UNKNOWN 后原键重试、同键不同载荷拒绝；
    - 8 次并发领取只发一次；发放后/刷盘后/标记前各崩溃窗口可自愈；
    - 广播 ALL/ZONE/UNIT、IncludeFuture true/false、合并后的原始区判断、过期、停止、已领不追回、别人的广播状态不可探测；
    - 广播领取同样满足命令判重与 `flushOwner` 后标记。
- `ops-toolkit`：outbox 历史行仍可投递；抢号/重复 `OutboxId`/插入失败不会静默丢信。
- `gm`：权限范围、幂等创建、参数校验、RPC 故障映射、控制器认证和 400/403/404/409/503。
- 真实 MySQL：执行幂等 DDL 和旧序号初始化；验证两个用户分片及广播懒状态。具备条件时做 GM HTTP → RPC → 邮箱领取端到端。
- `gm-web`：中英文案、构建、dist 与源码一致性守卫。
- 协议：重新生成 `.ds`/映射，`MailProtoContractTest` 通过，并专门覆盖负数 `mailId` 的编码与回传。
- 最后按仓库规则更新 `archive/history/plan-status.md`，写明日期、测试数量、跳过项和未验证环境，不能只写“已完成”。

## 七、风险与处理

- **客户端把 mailId 当无符号数或拒绝负数**：实施前检查现有客户端使用方式；若不能透传负数，则改为新增 `broadcastId`
  字段和独立命令，不能假装协议天然兼容。
- **新旧 MailId 分配器并发**：要求发布窗口内停止旧写入并初始化 `user_mail_seq`；文档明确禁止滚动混用。
- **RegisterTime 时区、缺失或外部角色库不可用**：统一按 `UserData` 的 epoch 毫秒比较；缺失/查询失败时 fail closed
  并给出明确状态，不默认放行。
- **GM 固定的 mainserver 入口不拥有目标用户**：先验证现有 `ShardedMailboxStore` 的全目标路由和连接权限；若生产按单元隔离导致无法写其他分片，必须补基于
  `ZoneUserCallRouter` 的 RPC 转发后才能宣称多节点可用。**2026-12-26 已核实并处理**：`ZoneTopologySnapshot` 只装本机承载区服，
  `UserDbRouteTable` 也只覆盖本机单元，入口节点确实写不到别的节点的玩家；新增 `PeerMailSendForwarder`（本机能解析则本地投递，否则按
  `ZoneUserCallRouter` 转发到归属节点，仍是 `user.mail.send` 同一契约）并用真实 gRPC loopback 双节点用例验证。
- **platform_gm 故障导致全服邮件静默消失**：读失败显式上报，不返回“无全服邮件”。
- **范围在合服后变化**：UNIT 创建时把解析出的原始区集合冻结到 `mail_broadcast_zone`；拓扑解析失败或集合为空时拒绝创建，不允许退化成“全服”。
- **工作区已有并行改动**：不整文件覆盖、不回退他人修改；每轮只核对本次 Edit 片段和测试结果。
