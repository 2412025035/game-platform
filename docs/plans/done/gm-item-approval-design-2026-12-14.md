# GM 物品写操作的审批与写意图设计

编写日期：2026-12-14。状态：**C1–C4 已实施，C5 未做**（见 §9 与 §11）；`SUPERSEDED` 写入路径已补（§14），审批表真库用例已补（§15），定义版本核对已补（§16）。
上级任务书：`platform-refactor-plan-13-gm-and-item.md` §13（GM03 + ITEM04）。
相关文档：`generic-item-system-2026-11-24.md`（物品领域）、`reliable-delivery-design-2026-11-24.md`（投递语义）、
`rpc04-task-contract-design-2026-11-23.md`（跨进程命令契约）。

本文回答三个问题：审批在现有受理链路上加在哪、证据怎么存、按什么阈值触发。
三处结论按 2026-12-14 的确认：**按阈值审批**、**追加式审批表**、**先出设计不写代码**。

## 1. 范围

审批解决的是「一个人点一下就发」。它不解决：

- 物品侧 dry-run 预览（物品领域目前没有预览接口，见 `generic-item-system-2026-11-24.md` §4.4）；
- 游戏服侧「库存与命令结果同一提交边界」；
- 批次、离线处理等通用作业引擎（任务书明确「没有真实需求时不先建」）。

## 2. 现状

| 已有 | 位置 |
|---|---|
| 完整意图视图 + 与书写顺序无关的摘要 `sha256(userId\|reason\|排序合并后的物品行)` | `GmItemCommand` |
| 先落意图再派发、`UNKNOWN` 按原 commandId 推进、条件 UPDATE 领取派发权 | `GmItemGrantService`、`gm_item_command` |
| 越权在写库之前 403（种类 / 定义 id / 原始区号三维白名单） | `GmItemScopePolicy` |
| 每条请求（含 401/403）写审计 | `AuditFilter`、`gm_audit_log` |

| 缺的 | 影响 |
|---|---|
| 审批人、审批时刻、审批结论 | `Operator` 一列同时表示「发起并批准」，职责分离不存在 |
| `GM_APPROVER` 角色与审批接口 | 没有第二人参与的可能 |
| 冻结载荷的审批摘要 | 「审批后篡改」只能防住「同一 commandId 换载荷」，防不住「审批后改数量再派发」 |
| 物品定义版本 | 定义在审批后被改（上限、启停、溢出规则）无法发现 |
| 物品价值 | **`ItemDefine` 没有价值/价格字段**（只有 `maxAmount`、`using`、`storage`、`overflow`），阈值无数据可依 |

## 3. 阈值从哪来（本设计的核心未决点）

「按阈值审批」必须先回答「阈值按什么算」。仓库里现有可用于判定的量只有：

| 候选 | 数据是否已有 | 作为阈值的性质 |
|---|---|---|
| 物品总行数 / 命令条数 | 有 | 只能防批量，防不住「一次发一个天价物品」 |
| 单项数量（`amount`） | 有 | 不同物品数量不可比（1 个稀有道具 vs 1 万金币） |
| 定义 id 白名单 | 有（`GmItemScopePolicy` 的 `defineIds`） | 是「权限」不是「风险」，可以叠加但不能替代价值 |
| **物品价值** | **没有** | 需要给 `ItemDefine` 增加价值字段，或引用外部配置表 |

推荐：**阈值不在代码或 yaml 里猜，也不写死在内存里**，而是由 GM 管理库中的一张可运营的表维护
（2026-12-14 确认：阈值用另外的表维护，按动态配置表处理）。理由：
阈值是运营会反复调的参数，改一次不该重新发版；而它又决定「哪些操作要双人」，
必须有变更历史，不能在 `application.yml` 里被悄悄改掉。

### 3.1 阈值表

**归属**：这张表只属于审批功能，放在 GM 自己的管理库 `platform_gm`（与审批证据、审计同库），
DDL 放 `db/schema/13-platform_gm.schema.sql`。它**不是**游戏服的配置表：
不随 `reload_tables` 热更、不进入游戏服配置目录、游戏服进程完全不读它。
「静态表」在这里指**结构固定、内容由运营维护的表**（不是每次运行生成的临时表）。

```sql
CREATE TABLE IF NOT EXISTS `gm_approval_rule` (
  `RuleId`        BIGINT       NOT NULL AUTO_INCREMENT,
  `ItemType`      VARCHAR(16)  NULL     COMMENT 'NULL = 任意种类',
  `DefineId`      INT          NULL     COMMENT 'NULL = 任意定义',
  `AmountAtLeast` BIGINT       NULL     COMMENT '单项数量达到该值即需审批；NULL = 不看数量',
  `AlwaysApprove` TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '1 = 无论数量都要审批',
  `Enabled`       TINYINT(1)   NOT NULL DEFAULT 1,
  `UpdatedBy`     VARCHAR(64)  NOT NULL COMMENT '最后修改的操作员',
  `UpdatedAtMs`   BIGINT       NOT NULL,
  PRIMARY KEY (`RuleId`),
  KEY `Idx_Enabled` (`Enabled`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='GM 物品审批阈值规则（仅 GM 使用，运营可改，改动留痕）';
```

- 匹配：最具体的一条生效（定义 id 优先于种类，种类优先于通配），都不命中的默认值由
  `gm.approval.default-require` 决定（建议默认 `true`，即全部审批，最保守）。
- **只在受理时读一次**：规则在命令受理那一刻快照进命令/审批记录，之后改规则不改变已受理的命令
  —— 否则一条排队中的命令会因为规则变化而莫名变成免审批或需要审批。
- 读取失败（库不可达）：**拒绝新写操作**（fail-closed），不回退成「免审批」。
- 改规则本身是受审计的写接口（`GM_OPERATOR` 或单独角色），且要二次确认：
  把某条规则关掉等于放宽双人控制。
- 维护入口：GM 页面/API（`GET/PUT /api/gm/approval-rules`），不靠直接连库改；
  手工 SQL 改动只能作为停服运维手段，且同样要进审计。
- 导入/导出（2026-12-14 确认）：表是运行期**唯一**来源；`.jsonl` 只作导入种子与备份，
  GM 运行时不直接读它。导入是一次显式的管理操作（`POST /api/gm/approval-rules/import`）：
  逐行校验结构（未知字段、缺字段、类型错误、重复规则都拒绝并指出行号），
  默认「校验通过才整体替换」，不做部分导入；导入内容与文件 sha256 一并进审计。
  导出（`GET /api/gm/approval-rules/export`）产出同一格式，便于备份与对比。
  规则行格式与 `docs/reference/config-strategy.md` 的 JSON Lines 约定一致（一行一个 JSON 对象）。

### 3.2 判定器

判定器（类似 `GmItemScopePolicy` 的纯函数）接收「规则快照 + 一条命令」，输出「是否需审批 + 命中的规则 id」，
命中的规则 id 一并写进审批记录 —— 事后要能回答「当时为什么这条命令免审批」。
单独成类并做纯函数用例的原因：这是「哪些操作要双人」的安全策略，
错了的表现是「本该审批的悄悄直接发了」。

### 3.3 受理时快照规则内容（2026-12-14 确认的 B 方案）

只在命令行里记规则 id 不够：规则表是可变的，事后规则内容一变，
「当时命中的规则是什么」就无法重建。所以在受理那一刻，把命中的规则**完整内容**
（以及「未命中任何规则时采用的默认值」）序列化进审批记录的一列（例如 `RuleSnapshot`，
有界长度，超限截断并标记）。理由是：

- 审批记录本来就是只增不改的证据，快照跟着它天然不可变；
- 不依赖 `gm_audit_log` 存请求体（审计表刻意不存业务载荷）；
- 运营侧「阈值何时被谁改过」这类查询，可以先用操作日志 + 规则表的 `UpdatedBy/UpdatedAtMs` 顶住，
  **规则变更历史表因此降为可选项**：只有出现「要按时间线回看规则变化」的真实需求再加。

将来 `ItemDefine` 有了价值字段，只需在表里加一列、在判定器里多一个比较，不改状态机。


## 4. 状态机

审批状态与派发状态**分开**，不塞进同一个枚举（现有 `REJECTED` 已表示游戏服侧的拒绝）：

```text
审批（新）：PENDING → APPROVED / DENIED / SUPERSEDED
派发（现有）：ACCEPTED → PROCESSING → COMMITTED / REJECTED / UNKNOWN / EXPIRED / CANCELLED
```

规则：

1. 受理时若判定器返回「需审批」，命令写为审批 `PENDING`，派发不得开始。
2. 只需审批的命令，只有审批 `APPROVED` 且摘要一致才能进入派发。
3. 审批 `DENIED` 的命令终结，不派发；如需重发，重新受理一条新命令（新 commandId）。
4. 任何对意图的修改（数量、目标、原因、物品行）都产生新命令；旧命令的待审记录置 `SUPERSEDED`。
5. 审批人必须 ≠ 发起人，且自身通过 `GmItemScopePolicy`（审批人能批，等于他能发）。
6. 审批动作本身是受审计的写请求（`AuditFilter` 自动覆盖），不需要另写审计。

## 5. 摘要绑定：防「审批后篡改」

1. 审批时服务端**重新读出**命令，计算当前 `payloadDigest`，连同当时的**物品定义目录版本**写入审批行。
2. 派发前比对：`command.payloadDigest == approval.approvedDigest`，不等则拒绝并回到 `PENDING`。
3. 游戏服侧核对实际定义版本；不符时回「需重新预览/审批」，GM 不把它当作成功。

因为摘要已包含 userId、reason 与规范化后的物品行，改数量、改目标、改原因都会被第 2 条拦住。
**唯一的残余漏洞是定义版本**：同一 defineId 在审批后改了上限或规则，摘要不变。
这就是第 3 条存在的原因，也是本设计中唯一涉及 `server-rpc` 查询契约的改动（游戏服需要回报定义版本）。

## 6. 证据表（追加式）

`gm_item_command` 保留当前指针 `ApprovalId`，审批历史只增不改：

```sql
CREATE TABLE IF NOT EXISTS `gm_item_approval` (
  `ApprovalId`     BIGINT       NOT NULL AUTO_INCREMENT,
  `CommandId`      VARCHAR(64)  NOT NULL COMMENT '被审批的命令',
  `Decision`       VARCHAR(16)  NOT NULL COMMENT 'APPROVED / DENIED / SUPERSEDED',
  `Approver`       VARCHAR(64)  NOT NULL COMMENT '审批人（必须不同于发起人）',
  `ApprovedDigest` CHAR(64)     NOT NULL COMMENT '审批时命令的 payloadDigest（冻结载荷）',
  `DefineVersion`  VARCHAR(64)  NULL     COMMENT '审批时的物品定义目录版本；null = 未核对',
  `Reason`         VARCHAR(512) NULL     COMMENT '审批意见',
  `DecidedAtMs`    BIGINT       NOT NULL,
  PRIMARY KEY (`ApprovalId`),
  KEY `Idx_Command_Time` (`CommandId`, `DecidedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='GM 物品写操作的审批证据（只增不改）';
```

选追加式而不是在 `gm_item_command` 加列的理由：审批是追责证据，和 `gm_audit_log` 同一哲学；
加列会被反复 UPDATE 覆盖历史，出事时无法回答「是谁、在哪个版本上批的」。

## 7. 失败语义

| 场景 | 处理 |
|---|---|
| 审批后、派发前崩溃 | 恢复时按同一 commandId 继续，沿用同一审批 |
| 游戏服已成功定案、GM 回写失败 | 保持 `UNKNOWN`，用同一 commandId 查询，绝不重发；`COMMITTED` 的在线库存为内存口径，不等于已刷库 |
| 审批与重试并发 | 派发权用现有条件 UPDATE（CAS）领取，输了的一方只能读取结果 |
| 重复点击「批准」 | 幂等：第二次返回当前审批状态，不新增审批行 |
| 审批行写入失败 | 拒绝该审批；管理记录不可写时不推进状态（任务书 §13.4） |

## 8. 接口与前端（概要）

- 后端：`POST /api/gm/item-commands/{commandId}/approve`、`.../reject`（要求 `GM_APPROVER`），
  `GET /api/gm/item-commands?approvalStatus=PENDING`（审批队列）。
- 前端 `gm-web`：审批队列页、详情页展示**完整冻结载荷**（物品行、目标用户、原因、区服、摘要、定义版本），
  批准/否决按钮；界面区分已完成 / 被拒 / 待处理 / 待审批 / 未知 / 部分完成。
  审批人不能只看 commandId 就批准。

## 9. 实施切片

| 片 | 内容 | 可独立验收 |
|---|---|---|
| **C1** | 阈值表 `gm_approval_rule` + 纯函数判定器；审批表与 `ApprovalId`；派发入口强制 `APPROVED` + 摘要一致 | 纯后端；用例钉「未审批不能派发」「摘要不一致拒绝」「判定器 1:1 注入」 |
| **C2** | `GM_APPROVER` 角色、approve/reject 接口、审批人范围与「≠ 发起人」校验；阈值表维护接口（含 `.jsonl` 导入/导出，需独立角色 `GM_RULE_ADMIN`） | 控制器用例 + 真库用例 |
| **C3** | 前端审批队列与冻结载荷展示 | `gm-web` 构建 + 产物守卫 |
| **C4** | 定义版本纳入派发核对（需游戏服回报版本） | 已完成（§16）：审批冻结预览上下文，派发 v2 带回，游戏服首次执行前复核 |
| **C5** | 批次审批（目标集合冻结） | 等单用户流程稳定后 |

## 10. 待确认

1. 阈值规则的具体取值（哪些定义必须审批、金额阈值多少）—— 属于运营决定，代码只提供机制。
2. `default-require` 的默认值：本文建议「清单为空 = 全部审批」，即默认最保守。
3. 定义版本（C4）是否本轮就做：它是唯一牵涉 `server-rpc` 的部分。**已在 §16 落地。**

## 11. C1 落地记录（2026-12-14）

- DDL：`gm_approval_rule`、`gm_item_approval` 追加在 `db/schema/13-platform_gm.schema.sql`。
  `gm_item_approval` 含 `PENDING` 行（受理时写）与最终决定行；`FinalCommandId` 对 PENDING 为
  `NULL`，唯一键 `Uk_FinalCommand` 保证一条命令最多一个最终决定（并发批准只有一个赢家）。
- 摘要列名为 `PayloadDigest`（每行记录写该行时的命令摘要），每行都必填。
- 代码：`GmApprovalRule`、`GmApprovalDecider`（纯函数，最具体规则优先、同具体度取保守）、
  `GmApprovalRuleStore` / `JdbcGmApprovalRuleStore`、`GmItemApproval` / `GmItemApprovalStore` /
  `JdbcGmItemApprovalStore`、不可用占位（fail-closed 503）、`GmApprovalProperties`。
- 受理：`GmItemGrantService.submit` 先读规则判定（读失败 = 抛错，不落库），需审批时命令停在
  `ACCEPTED` 并写 `PENDING` 证据；`dispatch` 在领取派发权之前过门禁：无审批行 = 免审批放行，
  `PENDING` / 非批准 / 摘要不一致都抛 `GmApprovalException`（409）。
- 未做（C2 起）：`GM_APPROVER` 角色与 approve/reject 接口、规则维护与 `.jsonl` 导入导出、
  `SUPERSEDED` 的写入路径、前端审批队列、定义版本核对。

## 12. C2 落地记录（2026-12-15）

- 角色：`GM_APPROVER`（批准/否决）、`GM_RULE_ADMIN`（整体替换规则），与 `GM_OPERATOR` 分开。
- 接口（`GmApprovalController`）：
  - `POST /api/gm/item-commands/{commandId}/approve` / `.../reject`（`GM_APPROVER`）；
  - `GET /api/gm/item-commands/{commandId}/approval`（最近证据）；
  - `GET /api/gm/approval-rules`、`GET /api/gm/approval-rules/export`（只读）；
  - `POST /api/gm/approval-rules/import`（`GM_RULE_ADMIN`，整体替换）。
- `GmItemApprovalService`：审批人 ≠ 发起人、审批人过 `GmItemScopePolicy`、摘要冻结、
  最终决定靠唯一键；批准后立刻尝试派发（派发失败不撤销批准）。
- `.jsonl`（`GmApprovalRuleJsonl`）：严格解析（未知/缺字段、类型错误、重复规则都拒绝并带行号），
  确定性导出；导入成功后另写一条审计（行数 + sha256）。
- 用例：`GmApprovalRuleJsonlTest` 8、`GmItemApprovalServiceTest` 7、`GmApprovalControllerTest` 6 条通过。
- 仍未做：`SUPERSEDED` 的写入路径（新命令取代旧待审命令）、前端审批队列（C3）、
  定义版本核对（C4）、批次审批（C5）、真库用例（`gm.db.properties` 开启时）。

## 13. C3 落地记录（2026-12-15）

- 后端补一个读接口：`GET /api/gm/approval-queue?limit=100`（`GM_VIEWER`）。每行是
  `{command, approval}`：命令全文（目标用户、物品行、原因、操作员、摘要）+ 待审批证据（含命中规则快照）。
  审批人不能只看 commandId 就批准，所以队列一次给全意图。
- `GmItemApprovalStore.findPending`：只取「最新一行为 `PENDING` 且该命令没有任何最终决定」的证据
  （`NOT EXISTS FinalCommandId`），最旧在前。已决定的命令自动离开队列。
- 前端（`gm-web/frontend`）：
  - `ApprovalView.vue`：审批队列。每条展示冻结载荷与摘要，批准/否决都要二次确认并填意见。
  - `ApprovalRulesView.vue`：规则列表 + `.jsonl` 导出/导入（导入前确认「整体替换」）。
  - `api.js` 增加队列 / 批准 / 否决 / 规则读写的调用；`App.vue` 增加两个导航项；中英文案齐全。
- 验证：`mvn -pl gm -am test` 通过；`npm run build` 通过（产物在 `gm-web/dist`）。
- 仍未做：定义版本核对（C4）、批次审批（C5）、`SUPERSEDED` 写入路径、真库用例。

## 14. `SUPERSEDED` 写入路径（2026-12-15）

§4 规则 4 的「旧命令的待审记录置 `SUPERSEDED`」原先只有枚举、没有写入路径，本轮补上：

- `POST /api/gm/item-commands/{commandId}/supersede`（`GM_OPERATOR`）：发起人撤回自己仍待审批的命令。
- `GmItemApprovalService.supersede`：只对「最新证据为 `PENDING`」的命令生效，写一行 `SUPERSEDED`
  最终证据（`Approver` = 撤回人、`PayloadDigest` 冻结当时载荷）并把命令终结为 `CANCELLED`
  （`resultCode=APPROVAL_SUPERSEDED`）。唯一键保证与并发的批准/否决只有一个赢家。
- 为什么只有发起人能撤回：审批人要阻止它应当**否决**（留下 `DENIED` 证据），替发起人作废会丢失
  「是谁不同意」这一事实。越权撤回回 `APPROVAL_NOT_INITIATOR`（409）。
- 前端审批队列加了「撤回」按钮（确认 + 填理由）。
- 与设计文字的一处取舍：§4 说「修改意图产生新命令、旧命令置 SUPERSEDED」，但当前没有「在原命令上修改」
  的入口（摘要绑定意味着改一个字节就是另一条命令），所以这里由发起人**显式撤回**触发，
  而不是在受理新命令时自动猜「哪条旧命令被取代」。
- 用例：`GmItemApprovalServiceTest` 新增 3 条、`GmApprovalControllerTest` 新增 1 条；`mvn -pl gm -am test`
  331 条通过（28 跳过），`npm run build` 通过。

## 15. 审批证据的真库用例（2026-12-15）

任务书 GM03+ITEM04 的验收列了「审核后篡改载荷被拒」和真库判据。篡改拒绝在服务层已有
（`GmItemGrantServiceTest.approvedButTamperedPayloadIsRejected`），缺的是审批表的真实读写：

- 新增 `JdbcGmItemApprovalStoreTest`（认 `-Dgm.db.properties`，缺省跳过）：PENDING 行往返
  （含 `RuleSnapshot`）、最终决定后离开队列、`Uk_FinalCommand` 拒绝第二个最终决定、
  多个 PENDING 行的 NULL 被唯一键放行且 `findLatest`/`findPending` 只认最新一条。
- 本机 `platform_gm` 原先没有这两张表（DDL 只在 schema 文件里），已用
  `db/schema/13-platform_gm.schema.sql` 实建；真库 10 条（命令 7 + 审批 3）全绿。
- 全量 `mvn -pl gm -am test`：334 条通过、31 跳过、0 失败（跳过的是未给 `gm.db.properties` 的真实库用例）。

## 16. 定义版本纳入派发核对（C4，2026-12-15）

§5 的残余漏洞「同一 defineId 在审批后改了上限或规则，载荷摘要不变」本轮闭合。链路是三段：

1. **审批时冻结**（GM）：批准前调用 `user.item.preview`（`UserItemPreviewClient`），把成功应答的
   `deliveryPath / cacheInstanceId / cacheRevision / definitionDigest` 写进审批行的
   `PreviewContext`（单列，`path|instance|revision|digest`）。拿不到预览或预览被业务拒绝时
   **拒绝批准**（`APPROVAL_PREVIEW_UNAVAILABLE` / `APPROVAL_PREVIEW_REJECTED`，命令留在 `PENDING`）：
   批准一个不知道定义版本的载荷，等于把漏洞留在原地还让人以为核对过了。
   只有整个部署没有预览出口（没配游戏服地址）时才退化为不冻结 —— 那时审批照常可用。
2. **派发时带回**（GM）：`GmItemGrantService.confirmationFor` 只对「已批准且审批行有
   `PreviewContext`」的命令构造 `ItemGrantConfirmation`，随 `user.item.grant` 的 v2 请求发出。
   `checkFreshness` 仅在首次派发（`attemptCount == 0`）为真：重试时对端可能已执行过，
   再按修订号复核只会因「自己上次的写入」误判过期；但投递路径始终携带，
   防止在线状态变化把库存命令改写成邮件（或反过来）。
3. **执行前复核**（mainserver）：`PeerItemGrantOperation` 把确认上下文转成 `PreviewGuard`
   传给 `UserItemService.grant(context, guard)`；不一致时 `ItemPreviewStaleException`
   折成 `REJECTED / PREVIEW_STALE`（确定没执行，GM 归档并要求重新预览审批，不能换 id 重发）。

- DDL：`gm_item_approval.PreviewContext VARCHAR(256) NULL`（本地 `platform_gm` 需 `ALTER TABLE`）。
- 用例：`GmItemApprovalServiceTest` 新增 3 条（批准冻结上下文并带回、预览不可用拒绝批准、
  预览失败不留下批准）、`ItemGrantCodecTest` 新增 2 条（v2 往返、重试不复核）、
  `PeerItemGrantOperationTest` 新增 2 条（过期拒绝且不写入、重试跳过复核仍成功）。
- 仍未做：批次审批（C5）。

## 17. 批次审批（C5，2026-12-15）

§4 的「一条一条批」在大批量发放时是运维负担：审批人逐条点，容易漏看，也容易在两条之间
状态变化（别人批了、发起人撤回）后才发现。C5 让一次请求决定一组命令，而**原子性**是它的核心：

1. **集合冻结**：请求里的 `commandIds` 就是这一批的全集（非空、去重后排序、1..50 条）。
   服务在事务内逐条重读最新审批行，任何一条已不是 `PENDING`（别人批过 / 撤回 / 摘要变了）
   或载荷摘要与命令当前摘要不一致，**整批拒绝并指名是哪一条**，一行证据都不写。
2. **全或无写入**：`JdbcGmItemApprovalStore.insertFinalAll` 在一个事务里写完整批最终决定行；
   `Uk_FinalCommand` 的唯一键仍兜底「同一条命令第二个最终决定」。一半成功一半失败不存在。
3. **批次号**：`BatchId = B<sha256(排序后集合)前16位>-<时刻>`，整批共用，`Idx_Batch` 可按批次
   回查一整个决定。它只是证据上的分组标签，不是幂等键（重复提交会因「已不是 PENDING」被拒）。
4. **派发在提交之后**：批准成功后逐条走既有的派发路径（与单条批准同一份代码），
   派发失败不回滚审批决定 —— 证据已落库，命令停在可重试状态。
5. **权限**：`POST /api/gm/item-commands/approve-batch|reject-batch` 需要 `GM_APPROVER`，
   且审批人不能是这一批里任何一条的发起人。

- DDL：`gm_item_approval.BatchId VARCHAR(64) NULL` + `KEY Idx_Batch (BatchId)`
  （历史库执行 `db/history/2026-12-15/10-gm-item-approval-preview-batch.sql`，幂等）。
- 接口：请求体 `{commandIds: [...], reason}`，应答是这一批命令的最终状态列表。
- 前端：审批队列加多选框、「全选本页」与批量批准 / 否决按钮（`ApprovalView.vue`，中英文案齐全）。
- 用例：`GmItemApprovalServiceTest` 覆盖整批成功、部分已决定整批不写、摘要变化、越权、
  超上限、重复 id；`GmApprovalControllerTest` 覆盖两个端点与请求体缺失；真库
  `JdbcGmItemApprovalStoreTest` 覆盖同批次多行写入与冲突时全或无回滚。
- 真库连接配置：仓库根下的 `gm/gm-db.properties`（`-Dgm.db.properties=<绝对路径>`；
  注意 `driver` 要显式写，别留空）。补列后 gm 真库 16 条（审计 4 + 审批 5 + 命令 7）全绿。
