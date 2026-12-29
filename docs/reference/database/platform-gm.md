# platform_gm 库表（`13-platform_gm.schema.sql`）

> **来源（2026-12-29 重组）**：原 `docs/reference/database-schema.md` §4.6d；正文原样迁移，小节号沿用原文；§4.6m 为同日按 DDL 补入的审批/风控表。
> 入口见 `docs/reference/database-schema.md`。DDL 唯一出处：`db/schema/13-platform_gm.schema.sql`。

### 4.6d `platform_gm`（**`game-platform` 自己的库**，2026-11-25 加）

GM 管理端自己的库：**只存「谁在什么时候做了什么」这类证据**，不存任何玩家数据。
玩家库存、会话、区服状态仍由游戏服回答，GM 经 RPC 请求，不直连用户库。

| 表                           | 用途                                                                                                                                                                                                                                           | 当前代码                                                                                                                                                                                                                                              |
|------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `gm_audit_log`               | 每条 HTTP 请求一行：操作员、方法、路径、状态、结论、耗时、来源地址                                                                                                                                                                             | `gm` 的 `com.zyd.game.gm.audit.JdbcAuditStore`（只写）；查询直接查库，接口未开                                                                                                                                                                        |
| `gm_item_command`            | **物品发放的待确认预览、受理意图 + 推进状态 + 结果**（2026-11-27 加；2026-12-21 扩展；2026-12-22 增 `RevisionBefore`/`RevisionAfter`）：主键 `CommandId`，存规范化载荷/摘要、固定路径、预览摘要/结果/所有者上下文/过期与确认时刻、库存前后修订 | `gm` 的 `com.zyd.game.gm.user.JdbcGmItemCommandStore`（`find` / `insert` / `confirmPreview` / `expirePreview` / `claimForDispatch` / `finish` / `findUnfinished`），状态机在 `GmItemGrantService`                                                     |
| `actor_permit_expansion_log` | **actor 模块额度扩容记录**（2026-12-08 加）：每行一次已发生的扩容（模块 / 档位 / `FromPermit -> ToPermit` / 触发它的本周期 `denied` 次数 / 模块上限），只增不改                                                                                | 写：`mainserver` 的 `com.zyd.game.gameserver.observation.ActorPermitExpansionLogConfig`（经 `misc` 的 `PermitExpansionEventWriter` 异步批量写）；读：`gm` 的 `GET /api/gm/actor-permits/expansions`（`misc` 的 `JdbcPermitExpansionEventQueryStore`） |

`gm_item_command` 的几条边界（读这张表之前先看）：

- **它不是玩家库存**：GM 只记录「谁批的、批了什么、推进到哪」；库存的权威在游戏服的
  `user_item`，两者不一致时以游戏服为准。GM 不直连用户库，写入经 `user.item.grant`；
- **受理先于派发**：状态 `ACCEPTED` 的行代表「已授权、尚未证明游戏服成功执行」。管理库不可用时 **不派发**（发出去的东西必须能追溯），接口回
  503 并给原因码 `ITEM_COMMAND_STORE_NOT_CONFIGURED`；
- **新写入必须预览确认**：`PREVIEW` 表示所有者已返回真实预览、GM 已持久化完整待确认草稿；
  `DeliveryPath` 固定 `INVENTORY` / `MAIL`，`PreviewDigest` 绑定意图、逐项结果、所有者上下文和过期时刻。
  `POST /preview` 创建，`POST /{commandId}/confirm` 条件更新为 `ACCEPTED` 并同步派发；
  旧一步 `POST /api/gm/item-commands` 返回 `PREVIEW_REQUIRED`。`PREVIEW` 不进入未定案重试列表，
  默认有效 5 分钟；首次派发发现所有者上下文变化时返回 `PREVIEW_STALE`，不改资产。
  旧 `ACCEPTED` 行保留原 retry 兼容；这次确认是操作员本人二次确认，不代表新增双人审批或共同事务；
- **`ItemsText` 是规范化文本**（`type:defineId:amount;...`，已排序、同键行已合并），不是 JSON：
  它只服务「重启后按原样重放」。`PayloadDigest` 是它的 sha256（含 userId 与 reason），
  「同一个 `CommandId` 换了内容」必须被拒；
- **派发权是条件 UPDATE**（`ACCEPTED` / `UNKNOWN` / 租约过期的 `PROCESSING` → `PROCESSING`），
  两个操作员同时点重试只有一方领到。租约 60 秒；过期可被重新领取，但**不证明**旧执行者已停 ——
  最终防重复靠游戏服按 `CommandId` 判重；
- **状态迁移**：新命令 `PREVIEW → ACCEPTED → PROCESSING → COMMITTED / REJECTED / UNKNOWN`；
  预览确认成功后设 `ConfirmedAtMs`，旧版 `ACCEPTED` 行仍可按原路径 retry；
  `UNKNOWN` 可再推进；`COMMITTED` / `REJECTED` / `EXPIRED` / `CANCELLED` 是终态。
  `COMMITTED` 只表示游戏服成功定案：在线 `SUCCESS` 为所有者内存口径（不代表已刷库），
  `MAILED` 为邮件已入库；它不等于库存与命令记录已共同持久化提交。
  `UNKNOWN`（超时/连接中断）**不能**当「确定没执行」；
- **启动不自动重放**：`findUnfinished` 只列出待处理命令（`ACCEPTED` / `PROCESSING` / `UNKNOWN`），
  不含待人工确认或过期的 `PREVIEW`；
  推进由人按原身份触发。自动重放会替运维做「这笔奖励该不该发」的判断；
- **升级**：新建表列在 `db/schema/13-platform_gm.schema.sql`；既有库执行
  `db/history/2026-12-21/10-gm-item-preview-confirm.sql`（刷新 `Status` 注释、逐列检查 `information_schema` 后幂等补列）。
  历史命令新增列均为 `NULL`，不伪造预览；schema 和迁移均不删表、不重写旧命令；
- **保留期由部署方定**：已定案的行可归档后删除（按 `Idx_Status_Time`）；未定案的行删掉就丢了
  「已受理」这件事，不要清理。

DDL 出处：`game-platform\db\schema\13-platform_gm.schema.sql`，建库在 `00-server.create-databases.sql`。
结构上的几个约定（读这两列之前先看这里）：

- **`OccurredAtMs` 是 BIGINT 毫秒**，不是 `DATETIME`：与 `user_item.UpdatedAtMs` 同一口径，
  不受服务器时区与 session `time_zone` 影响。要人类可读就在查询里
  `FROM_UNIXTIME(OccurredAtMs/1000)`，不要在写入端转换；
- **`Path` 不含查询串**：查询串可能带 token 或用户输入，复制进长期保留的表等于新开一个泄漏面；
- **`Operator` 未认证时固定写 `-`**，不是 `NULL`：要能区分「不知道是谁」与「字段没写」；
- **`Outcome` 把 401 与 403 分开**：401 连续出现是口令爆破，403 连续出现是越权试探，
  并成 `CLIENT_ERROR` 会让这两类信号都需要回读状态码才能分辨；
- **只增不改**：应用层没有 UPDATE/DELETE 入口。保留期与归档由部署方按 `Idx_Time` 处理，
  DDL 里不做数据清理，测试代码也不删自己写的行（不给这张表做「应用层可删除」的示范）。

**失败政策（两条方向相反，别记混）**：开了审计却没有 `gm.audit.jdbc.url` → **拒绝启动**
（「以为在记、其实没记」比不记更危险）；运行期写库失败 → **WARN + 照常响应**
（库挂了的时候更需要能问「我连的是哪个构建」）。写操作上线后要拆分：写操作必须
「先审计落盘、再执行」（见 `platform-refactor-plan-13-gm-and-item.md` §13.4）。

证据：`platform-results/2026-11-25_gm03-audit/`（含真库端到端与 1:1 位置敏感性验证）。

#### `actor_permit_expansion_log` 的几条边界（2026-12-08 加）

- **写者只有一个**：游戏服（`mainserver`）在 actor 的周期上报线程上收到扩容回调后，
  只入队、由专用线程批量 INSERT。**GM 不写** —— 扩容判据（本周期 `denied > 0`）只有运行
  actor 的进程里有，让 GM 写会让「人工值」与「自动值」互相覆盖，且改动无法追溯到某次观测；
- **`DeniedInWindow` 是判据**：它是触发这次扩容的「本周期被额度挡回去次数」（精确计数）。
  没有它，事后分不清「因为被拒而扩」与「因为配置变了」；
- **`ToPermit` 可能小于 `FromPermit × 1.5`**：扩容会被「该档位 Σ(额度) ≤ 窗口」夹住。
  被夹住说明窗口已经分完 —— 那是抬窗口的信号，不是继续调这个模块的信号；
- **丢弃是允许的，但必须可见**：写不进去时（队列满 / 库长期不可用）入队侧直接丢弃并计数， **绝不阻塞上报线程**；丢弃数会以限流
  WARN 打在 `actor-permit-expansion-log` 线程上。
  所以「GM 里少了某次扩容」有两种原因：真没扩，或落库被丢——看日志能区分；
- **只增不改**：应用层没有 UPDATE/DELETE 入口。保留期按 `Idx_Time` 归档，脚本不做清理。

DDL 出处：`game-platform/db/schema/13-platform_gm.schema.sql`；写模式登记（APPEND-ONLY）在
`misc` 的 `PlatformWriteModes`，由 `mainserver` 的 `StorageModeCoverageTest` 双向守门。

**真实库用例**（2026-12-28 起默认真库，不再跳过）：

```powershell
mvn -B -pl misc test
```

默认由 Surefire 注入本机开发配置（`gm/gm-db.properties`）；显式
`-Dplatform.db.properties=<properties>` 仍可覆盖。缺配置 / 驱动 / 连库直接失败。它自建夹具库
`platform_test_permit` 并执行 `13-platform_gm.schema.sql`（**不碰** `platform_gm`）。
判据：`JdbcPermitExpansionEventStoreDbTest` 5 条（列顺序/类型往返/中文模块名/分页/过滤 +
writer 从入队到落库整条链路）；敏感性：把 `FromPermit`/`ToPermit` 对调 → 该用例 1:1 红。

### 4.6m platform_gm 的审批与风控表（2026-12-14 / 2026-12-18 / 2026-12-19 加）

> 2026-12-29 按 `db/schema/13-platform_gm.schema.sql` 的 DDL 与表注释补入（此前 `database-schema.md` 清单未列这 7 张表）。

**审批两表（2026-12-14 加；设计 `archive/plans/done/gm-item-approval-design-2026-12-14.md` §3；读方 `com.zyd.game.gm.user.JdbcGmItemApprovalStore`）**

| 表 | 用途 |
|---|---|
| `gm_approval_rule` | GM 物品审批阈值规则：按 `ItemType` / `DefineId` / `AmountAtLeast` / `AlwaysApprove` 匹配（最具体优先；都不命中时由 `gm.approval.default-require` 决定）；仅 GM 使用、运营可改、改动留痕（`UpdatedBy` / `UpdatedAtMs`）；读取失败 fail-closed（拒绝新的物品写操作）。规则在受理时快照进 `gm_item_approval.RuleSnapshot` |
| `gm_item_approval` | 每次「需审批 / 批准 / 否决」一行，只增不改：PENDING 行记 `PayloadDigest` 与命中的规则快照；最终决定行 `FinalCommandId = CommandId`（唯一键保证一条命令至多一个最终决定）；审批人须不同于发起人；派发前校验当前 `PayloadDigest` 与批准行一致 |

**风控审核台（2026-12-18 / 2026-12-19 加；设计 `docs/plans/todo/anti-bot-implementation-checklist.md` §7；键规范见 `docs/plans/todo/risk-unified-entry-plan-2026-12-17.md` §4）**

| 表 | 用途 |
|---|---|
| `risk_review` | 审核队列：一条待人看的线索（决策面 / 离线任务写，GM 处理）；实体用 `(EntityType, EntityId)`（a=账号 / d=设备 / i=IP / u=玩家）；只存事实与摘要，不存实名内容 |
| `risk_action` | 处置流水：每次处置一行，只增不改（谁、为什么、依据什么）；追责证据，不建议清理 |
| `risk_whitelist` | 白名单：压测 / VIP，必须带环境与过期时间 |
| `risk_login_deny` | 登录拒绝：本表是权威与审计；`loginserver` 读 Redis 镜像 `rs:deny:*` |
| `risk_appeal` | 申诉（2026-12-19 加）：与 `risk_review` 分开（线索 → 封不封；申诉 → 解不解）；`Status` PENDING → ACCEPTED / REJECTED，处理为条件更新；接受时须先解除生效中的登录拒绝并刷新镜像，再写 ACCEPTED |

读写方：审批 `gm` 的 `GmItemApprovalService` / `JdbcGmItemApprovalStore`；风控 `gm/src/main/java/com/zyd/game/gm/risk/`（`DefaultGmRiskService` + `JdbcRiskReviewStore` / `JdbcRiskActionStore` / `JdbcRiskWhitelistStore` / `JdbcRiskLoginDenyStore` / `JdbcRiskAppealStore`）；其余表的读写方见 `gm/README.md` 与 `db/schema/13-platform_gm.schema.sql` 表注释。
