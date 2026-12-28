-- GM 自己的库（platform_gm）：
--   1) gm_audit_log    —— 每条 HTTP 请求一行的审计证据（只增不改）；
--   2) gm_item_command —— 物品发放的**受理意图 + 推进状态 + 结果**（2026-11-27 加）。
--
-- 设计要点（gm_audit_log）：
--   1) 一条请求一行（含被拒绝的请求）：401/403 才是最该看的 —— 连续 401 是口令爆破，
--      连续 403 是有人在试探自己也进不去的接口。只记成功请求等于把这两类信号丢掉；
--   2) 时间用 BIGINT 毫秒而不是 DATETIME：与 user_item 的 UpdatedAtMs 同一口径，
--      不受服务器时区与 session time_zone 影响；需要人类可读时在查询里换算；
--   3) Path 不含查询串：查询串可能带 token 或用户输入，写进审计等于把敏感值复制一份；
--   4) 没有外键、没有触发器：操作员目前来自配置（内存表），不是本库的行；
--      将来迁到库表时再评估是否加约束；
--   5) 只增不改：这张表是证据，不提供 UPDATE/DELETE 的应用入口。
--
-- 读写方：gm 模块的 com.zyd.game.gm.audit.JdbcAuditStore（只写 + 将来的只读查询）。
-- 保留期与归档由部署方决定（示例：按 Idx_Time 定期导出后删除历史分区），本脚本不做数据清理。

-- 库由 00-server.create-databases.sql 建；本文件只建表，不切库。

CREATE TABLE IF NOT EXISTS `gm_audit_log` (
  `Id`           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '自增主键，供分页与按时间回溯',
  `OccurredAtMs` BIGINT       NOT NULL COMMENT '请求结束时刻的毫秒时间戳（UTC 口径）',
  `Operator`     VARCHAR(64)  NOT NULL COMMENT '操作员登录名；未认证请求固定写 -',
  `Method`       VARCHAR(8)   NOT NULL COMMENT 'HTTP 方法',
  `Path`         VARCHAR(255) NOT NULL COMMENT '请求路径，不含查询串',
  `Status`       INT          NOT NULL COMMENT 'HTTP 状态码',
  `Outcome`      VARCHAR(16)  NOT NULL COMMENT 'OK / UNAUTHENTICATED / FORBIDDEN / CLIENT_ERROR / SERVER_ERROR / UNKNOWN',
  `DurationMs`   INT          NOT NULL COMMENT '处理耗时（毫秒），含被拒绝的请求',
  `ClientIp`     VARCHAR(64)  NOT NULL COMMENT '对端地址；反向代理后是代理地址（见 gm/README 的已知边界）',
  `UserAgent`    VARCHAR(255) NULL COMMENT 'UA 摘要，超长截断',
  `Detail`       VARCHAR(512) NULL COMMENT '失败摘要（异常类名/原因），不含凭据与请求体',
  PRIMARY KEY (`Id`),
  KEY `Idx_Operator_Time` (`Operator`, `OccurredAtMs`),
  KEY `Idx_Time` (`OccurredAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='GM 操作审计：每条请求一行，只增不改';

-- 物品发放的受理状态（2026-11-27 加）。
--
-- 为什么这张表存在（不是「多记一份日志」）：
--   GM 受理与玩家库存提交是两个确认点（见 archive/plans/done/reliable-delivery-design-2026-11-24.md §1）。
--   GM 侧必须能回答「这条命令授权时到底要发什么、推进到哪、结果是什么」——
--   只记一条摘要或只写审计日志，进程重启后都无法重放，于是「已受理」这件事就丢了。
--
-- 与 user_item_command 的分工（别混）：
--   * 本表与 gm_item_approval 在 GM 库，一起回答「谁发起、谁审批、批了什么、推进到哪」；
--   * user_item_command 在游戏服，回答「这条命令在库存侧做过没有」。
--   两张表都写不代表存在共同事务；防重复的最终依据仍是游戏服那一侧。
--
-- 设计要点：
--   1) CommandId 是主键，由 GM 在受理时生成一次：重试与恢复都复用它。
--      换 id 重发 = 换一条命令，游戏服的判重查不到记录 → 会重复发放；
--   2) ItemsText 存**完整意图**（规范化文本 {@code type:defineId:amount;...}，已排序并合并同键行），
--      不是只存摘要：只有摘要的记录在重启后无法重放（设计文档 §3.1 的硬要求）。
--      不用 JSON：这条路径不需要可扩展结构，而引入序列化库/格式版本换来的只是更多失效方式；
--      种类名受 {@code [a-z][a-z0-9_]*} 约束，{@code :} 与 {@code ;} 因此是安全分隔符；
--   3) PayloadDigest 是意图摘要（sha256 hex，排序后拼接，与顺序无关）：
--      「同一个 CommandId 换了内容」必须被拒，而不是按新内容执行；
--   4) Status 的取值与迁移见 gm 模块的 GmItemCommandStatus；PROCESSING 用
--      DispatchedAtMs 做租约，过期可被重新领取（旧执行者是否真停不保证，
--      最终防重复靠游戏服侧按 CommandId 判重）；
--   5) 时间用 BIGINT 毫秒（与 user_item / gm_audit_log 同一口径），不受时区影响；
--   6) 不存任何玩家库存：GM 只经 RPC 请求用户所有者，不直连用户库。
--
-- 读写方：gm 模块的 com.zyd.game.gm.user.JdbcGmItemCommandStore。
-- 保留期由部署方按 Idx_Status_Time 决定（已定案的命令可归档后删除），本脚本不做清理。

CREATE TABLE IF NOT EXISTS `gm_item_command` (
  `CommandId`      VARCHAR(64)  NOT NULL COMMENT '命令身份；受理时生成一次，重试/恢复复用',
  `Operator`       VARCHAR(64)  NOT NULL COMMENT '发起人登录名；需要第二人审批时，审批人另见 gm_item_approval.Approver',
  `UserId`         BIGINT       NOT NULL COMMENT '目标用户',
  `Reason`         VARCHAR(32)  NOT NULL COMMENT '变更原因（ItemChangeReason 常量）',
  `ItemsText`      TEXT         NOT NULL COMMENT '完整意图（规范化文本 type:defineId:amount;...，已排序合并），重启后可重放',
  `PayloadDigest`  CHAR(64)     NOT NULL COMMENT '意图摘要（sha256 hex，排序后拼接，与书写顺序无关）',
  `Status`         VARCHAR(16)  NOT NULL COMMENT 'PREVIEW / ACCEPTED / PROCESSING / COMMITTED / REJECTED / UNKNOWN / EXPIRED / CANCELLED；COMMITTED=游戏服成功定案（在线为内存口径、不代表已刷库，MAILED=邮件已入库）',
  `ResultCode`     VARCHAR(32)  NULL COMMENT '业务结论码（游戏服回的 resultCode，例如 SUCCESS / EXCEED_LIMIT）',
  `ResultDetail`   VARCHAR(512) NULL COMMENT '人读说明；不含凭据与完整载荷',
  `AttemptCount`   INT          NOT NULL DEFAULT 0 COMMENT '已派发次数（含恢复后的重试）',
  `CreatedAtMs`    BIGINT       NOT NULL COMMENT '受理时刻（写意图那一刻，不是派发时刻）',
  `UpdatedAtMs`    BIGINT       NOT NULL COMMENT '最后一次状态变化时刻',
  `DeliveryPath`   VARCHAR(16)  NULL COMMENT '确认时固定的投递路径：INVENTORY / MAIL；旧命令为 NULL',
  `PreviewDigest`  CHAR(64)     NULL COMMENT '绑定完整载荷、预览结果、上下文与过期时刻的 sha256',
  `PreviewResult`  TEXT         NULL COMMENT '预览时的逐项结果摘要（仅展示/审计，不参与重放）',
  `PreviewContext` VARCHAR(256) NULL COMMENT '预览时所有者上下文：deliveryPath|cacheInstanceId|revision|definitionDigest',
  `PreviewExpiresAtMs` BIGINT   NULL COMMENT '预览过期时刻；超过后不能确认',
  `ConfirmedAtMs`  BIGINT       NULL COMMENT '二次确认时刻；旧命令为 NULL',
  `RevisionBefore` BIGINT       NULL COMMENT '预览时所有者缓存修订号（来自 previewContext）；旧命令为 NULL',
  `RevisionAfter`  BIGINT       NULL COMMENT '发放成功后所有者缓存修订号（来自发放应答）；离线/拒绝/未定案为 NULL',
  `DispatchedAtMs` BIGINT       NULL COMMENT '最近一次派发时刻；PROCESSING 的租约按它算',
  `FinishedAtMs`   BIGINT       NULL COMMENT '定案时刻（COMMITTED / REJECTED / EXPIRED / CANCELLED）',
  PRIMARY KEY (`CommandId`),
  KEY `Idx_Status_Time` (`Status`, `UpdatedAtMs`),
  KEY `Idx_User_Time` (`UserId`, `CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='GM 物品发放：受理意图 + 推进状态 + 结果（不是玩家库存）';

-- ---------------------------------------------------------------------------
-- 邮件 outbox（2026-12-03 加）：GM 写这里，投递器按 userId 落到玩家的 user_z*。
--
-- 为什么 GM 不直接写玩家库：
--   邮件是玩家资产（权威行在 user_z<originZoneId>.user_mail），而 GM 是运营侧进程。
--   让 GM 持有全部玩家分片的连接与凭据，权限面会随分片数量增长；
--   反过来把玩家库当 GM 的库，又违反「玩家数据只在玩家分片」。
--   所以 GM 只写自己库里的这一行（单行 INSERT，天然原子），
--   投递器（ops-toolkit 的 MailOutboxDeliverMain）负责路由与重试。
--
-- 为什么邮件正文要在这里再存一份（不是只存 MailId）：
--   投递器在 GM 库与玩家库之间是单向的（玩家库没有 outbox）。只存 id 的话，
--   投递器重启后无法重放「要发什么」—— 而「已受理」这件事必须能重放。
--
-- **OutboxId 与分片侧的 MailId 是两个东西（2026-12-04）**：
--   OutboxId 是本表的受理行 id（GM 侧 id 空间，应用侧生成）；
--   user_mail 的 MailId 是「该用户邮箱内的序号」，由投递器按用户分配（MAX+1）。
--   投递后 OutboxId 原样写进 user_mail.OutboxId，作为**投递幂等键**（UNIQUE(UserId, OutboxId)）。
--
-- 与 user_mail 的列差异：
--   * ReadAtMs / ClaimedAtMs / ClaimCommandId 不在这里：已读与领取只发生在玩家分片；
--   * 多 DeliveryStatus / AttemptCount / DeliveredAtMs / LastError / WithdrawnAtMs。
--
-- 状态机：PENDING → DELIVERED → WITHDRAWN；PENDING → FAILED（路由不存在 / 已过期）。
-- 邮箱上限不在这里判：它是懒删除（投递成功后删最早的已领取/无附件邮件），不会让行 FAILED。
-- 撤回只允许 PENDING。**已投递的邮件不撤回**（2026-12-04 用户定）：它在玩家分片里、
-- 玩家可能已经看到；也不提供「直接删除已投递邮件」的接口（删除不可逆，风险远大于收益，
-- 真要清就用运维 SQL，那是有意且带审计的动作）。
--
-- 保留期由部署方定：DELIVERED / WITHDRAWN / FAILED 的行可归档后删除，
-- PENDING 的行删掉就丢了「已受理」这件事，不要清理。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user_mail_outbox` (
  `OutboxId`      BIGINT       NOT NULL COMMENT '受理行 id（GM 侧 id 空间，应用侧生成）；投递后成为 user_mail.OutboxId',
  `UserId`        BIGINT       NOT NULL COMMENT '收件人（路由键：userId → originZoneId → user_z*）',
  `MailType`      VARCHAR(16)  NOT NULL COMMENT 'SYSTEM / ACTIVITY / COMPENSATION',
  `Title`         VARCHAR(64)  NOT NULL COMMENT '标题（纯文本）',
  `Body`          VARCHAR(1024) NOT NULL DEFAULT '' COMMENT '正文（纯文本）',
  `Attachments`   TEXT         NULL COMMENT '规范化文本 type:defineId:amount;...（已排序合并）',
  `Operator`      VARCHAR(64)  NOT NULL COMMENT '谁发的（GM 认证会话产生）',
  `Reason`        VARCHAR(32)  NOT NULL COMMENT '变更原因（领取时写进流水）',
  `CreatedAtMs`   BIGINT       NOT NULL COMMENT '受理时刻',
  `ExpireAtMs`    BIGINT       NOT NULL COMMENT '过期时刻；投递前已过期的行直接 FAILED',
  `WithdrawnAtMs` BIGINT       NULL COMMENT '撤回时刻；只允许在 PENDING 阶段写',
  `DeliveryStatus` VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / DELIVERED / FAILED / WITHDRAWN',
  `AttemptCount`  INT          NOT NULL DEFAULT 0 COMMENT '已尝试投递次数',
  `DeliveredAtMs` BIGINT       NULL COMMENT '投递成功时刻；NULL = 未投递',
  `LastError`     VARCHAR(512) NULL COMMENT '最近一次失败原因（不含凭据与完整载荷）',
  PRIMARY KEY (`OutboxId`),
  KEY `Idx_Status_Time` (`DeliveryStatus`, `CreatedAtMs`),
  KEY `Idx_User` (`UserId`),
  KEY `Idx_Expire` (`ExpireAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='GM 邮件 outbox（投递到玩家分片 user_z*.user_mail）';


-- ---------------------------------------------------------------------------
-- 全服/区服邮件模板（2026-12-13）
--
-- 一条模板只表示「运营发布了一封什么邮件、对哪些原始区生效」，不按玩家复制。
-- 玩家个人的已读/领取状态懒写在 user_z*.mail_broadcast_state。
-- ALL 不写 mail_broadcast_zone；ZONE/UNIT 的原始区集合在创建时冻结，避免之后
-- 合服改变旧邮件的可见人群。
--
-- 停止领取只把 Status 改为 TERMINATED，不删除模板、不追回已领取物品。
-- 幂等键按操作员隔离：同一操作员用同一个 IdempotencyKey 重试必须命中同一模板；
-- 同键但内容不同由应用层按载荷摘要拒绝。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `mail_broadcast` (
  `BroadcastId`    BIGINT       NOT NULL COMMENT '模板 id（GM 应用侧生成；玩家协议里用负数虚拟 mailId）',
  `Operator`       VARCHAR(64)  NOT NULL COMMENT '创建人（认证会话）',
  `IdempotencyKey` VARCHAR(128) NOT NULL COMMENT '创建请求幂等键；重试保持不变',
  `PayloadDigest`  CHAR(64)     NOT NULL COMMENT '完整范围与邮件内容摘要；同键不同载荷拒绝',
  `ScopeType`      VARCHAR(16)  NOT NULL COMMENT 'ALL / ZONE / UNIT',
  `ScopeId`        BIGINT       NULL COMMENT 'ZONE=原始区号；UNIT=合服单元 id；ALL 为空',
  `IncludeFuture`  TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否允许创建后新注册角色看到',
  `MailType`       VARCHAR(16)  NOT NULL COMMENT 'SYSTEM / ACTIVITY / COMPENSATION',
  `Title`          VARCHAR(64)  NOT NULL,
  `Body`           VARCHAR(1024) NOT NULL DEFAULT '',
  `Attachments`    TEXT         NULL COMMENT '规范化附件文本 type:defineId:amount;...',
  `Reason`         VARCHAR(32)  NOT NULL,
  `CreatedAtMs`    BIGINT       NOT NULL,
  `ExpireAtMs`     BIGINT       NOT NULL,
  `Status`         VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / TERMINATED',
  `TerminatedAtMs` BIGINT       NULL,
  PRIMARY KEY (`BroadcastId`),
  UNIQUE KEY `Uk_Operator_Idempotency` (`Operator`, `IdempotencyKey`),
  KEY `Idx_Status_Expire` (`Status`, `ExpireAtMs`),
  KEY `Idx_Created` (`CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='全服/区服邮件模板（不按玩家复制）';

CREATE TABLE IF NOT EXISTS `mail_broadcast_zone` (
  `BroadcastId`  BIGINT NOT NULL,
  `OriginZoneId` INT    NOT NULL COMMENT '创建时冻结的原始区号',
  PRIMARY KEY (`BroadcastId`, `OriginZoneId`),
  KEY `Idx_Zone_Broadcast` (`OriginZoneId`, `BroadcastId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='全服模板的原始区范围；ALL 无行';

-- ---------------------------------------------------------------------------
-- actor 额度扩容记录（2026-12-08 加）：游戏服写、GM 只读。
--
-- 为什么要有这张表：
--   actor 的模块并发额度（{@code <Module maxConcurrentTasks>}）原先只能靠人估；
--   估小了的表现是「不报错，只是慢」。actor 侧已经能自动扩容
--   （判据：本周期被额度挡回去的次数 denied > 0，步长 +50%，上限 maxPermits 与窗口余量），
--   但「什么时候扩过容」必须能回看 —— 否则事后无法解释「这个模块的额度怎么变成 96 了」。
--
-- 为什么由游戏服写、GM 只读：
--   扩容判据（denied 计数）只有运行 actor 的进程里有。若允许 GM 反向改额度，
--   就会出现「人工值」与「自动值」两个写者互相覆盖，而且改动无法追溯到某次观测。
--   所以联动方向只有一个：actor 决定并执行扩容 → 写这张表 → GM 只读展示。
--
-- 设计要点：
--   1) 只追加（APPEND-ONLY）：每行是一次已经发生的扩容事实，不更新、不删除；
--      重放会多出重复行 —— 可接受（GM 看到同一条扩容两次，不影响任何判断）；
--   2) 时间用 BIGINT 毫秒（与 gm_audit_log / user_item 同一口径），不受时区影响；
--   3) DeniedInWindow 是「触发这次扩容的本周期被挡回次数」：没有它，事后分不清
--      「因为被拒而扩」与「因为配置改而变」；
--   4) FromPermit -> ToPermit 可能小于 +50%：扩容会被「该档位 Σ(额度) <= 窗口」夹住，
--      被夹住意味着窗口已经分完 —— 那是抬窗口的信号，不是继续调这个模块的信号；
--   5) 没有外键、没有触发器：本表只被读，不参与任何业务判定。
--
-- 读写方：写 = mainserver 的 com.zyd.game.gameserver.observation.ActorPermitExpansionLogConfig
--         （经 misc 的 PermitExpansionEventWriter 异步批量写）；读 = gm 的只读接口。
-- 保留期由部署方按 Idx_Time 归档（与 gm_audit_log 同一约定），本脚本不做数据清理。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `actor_permit_expansion_log` (
  `Id`             BIGINT      NOT NULL AUTO_INCREMENT COMMENT '自增主键，供分页与按时间回溯（只追加的审计流水，不被业务引用）',
  `OccurredAtMs`   BIGINT      NOT NULL COMMENT '扩容生效时刻（毫秒时间戳，UTC 口径）',
  `NodeId`         VARCHAR(64) NOT NULL DEFAULT '' COMMENT '发生扩容的节点标识（游戏服 serverId / 节点名；未知时为空串）',
  `Module`         VARCHAR(64) NOT NULL COMMENT '模块名',
  `Profile`        VARCHAR(16) NOT NULL COMMENT 'actor 档位（GLOBAL / SWORN）',
  `FromPermit`     INT         NOT NULL COMMENT '扩容前额度',
  `ToPermit`       INT         NOT NULL COMMENT '扩容后额度',
  `DeniedInWindow` BIGINT      NOT NULL COMMENT '触发这次扩容的本周期「拿不到额度」次数',
  `MaxPermits`     INT         NOT NULL COMMENT '模块自己声明的额度上限',
  PRIMARY KEY (`Id`),
  KEY `Idx_Time` (`OccurredAtMs`),
  KEY `Idx_Module_Time` (`Module`, `OccurredAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='actor 额度扩容记录（游戏服写、GM 只读；只增不改）';

-- ---------------------------------------------------------------------------
-- 审批阈值规则（2026-12-14 加，设计见 archive/plans/done/gm-item-approval-design-2026-12-14.md §3）
--
-- 这张表只属于 GM 的审批功能：游戏服进程不读它，也不随 reload_tables 热更。
-- 「静态表」指结构固定、内容由运营维护，不是每次运行生成的临时表。
--
-- 设计要点：
--   1) 表是运行期唯一来源；.jsonl 只作导入种子/备份，导入是显式管理操作并记录文件 sha256；
--   2) 规则在命令受理那一刻快照进 gm_item_approval.RuleSnapshot，之后改规则不影响已受理的命令；
--   3) 读取失败时 fail-closed（拒绝新的物品写操作），不回退成「免审批」；
--   4) 修改规则是受审计的高危写操作：关掉一条规则等于放宽双人控制。
--
-- 匹配：最具体的一条生效（定义 id 优先于种类，种类优先于通配）；
-- 都不命中时由 gm.approval.default-require 决定（见 application.yml）。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `gm_approval_rule` (
  `RuleId`        BIGINT      NOT NULL AUTO_INCREMENT,
  `ItemType`      VARCHAR(16) NULL     COMMENT 'NULL = 任意种类',
  `DefineId`      INT         NULL     COMMENT 'NULL = 任意定义',
  `AmountAtLeast` BIGINT      NULL     COMMENT '单项数量达到该值即需审批；NULL = 不看数量',
  `AlwaysApprove` TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '1 = 无论数量都要审批',
  `Enabled`       TINYINT(1)  NOT NULL DEFAULT 1,
  `UpdatedBy`     VARCHAR(64) NOT NULL COMMENT '最后修改的操作员',
  `UpdatedAtMs`   BIGINT      NOT NULL,
  PRIMARY KEY (`RuleId`),
  KEY `Idx_Enabled` (`Enabled`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='GM 物品审批阈值规则（仅 GM 使用，运营可改，改动留痕）';

-- ---------------------------------------------------------------------------
-- 审批证据（2026-12-14 加）：每次「需审批 / 批准 / 否决」一行，只增不改。
--
-- 为什么不只是在 gm_item_command 上加列：
--   审批是追责证据，加列会被反复 UPDATE 覆盖历史；出事时要能回答
--   「是谁、在哪个载荷摘要上批的」。与 gm_audit_log 同一哲学。
--
-- 设计要点：
--   1) PENDING 行在受理时写入，保存当时的 PayloadDigest 与命中的规则快照；
--   2) 最终决定（APPROVED / DENIED / SUPERSEDED）另起一行；
--      FinalCommandId 在最终行等于 CommandId、PENDING 行为 NULL，
--      配合唯一键保证一条命令最多一个最终决定（并发批准只有一个成功）；
--   3) 派发前必须校验：命令当前 PayloadDigest 与最终批准行的 PayloadDigest 一致；
--   4) 审批人必须不同于发起人，且自身通过发放范围校验。
--
-- 读写方：gm 模块的 com.zyd.game.gm.user.JdbcGmItemApprovalStore。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `gm_item_approval` (
  `ApprovalId`    BIGINT       NOT NULL AUTO_INCREMENT,
  `CommandId`     VARCHAR(64)  NOT NULL COMMENT '被审批的命令',
  `Decision`      VARCHAR(16)  NOT NULL COMMENT 'PENDING / APPROVED / DENIED / SUPERSEDED',
  `FinalCommandId` VARCHAR(64) NULL     COMMENT '最终决定行 = CommandId；PENDING 为 NULL（唯一键防重复决定）',
  `Approver`      VARCHAR(64)  NULL     COMMENT '审批人；PENDING 为 NULL，最终决定必填且不同于发起人',
  `PayloadDigest` CHAR(64)     NOT NULL COMMENT '该行记录时的意图摘要（冻结载荷）',
  `RuleSnapshot`  VARCHAR(1024) NULL    COMMENT '受理时命中的规则完整内容或默认值；事后可重建为何需要审批',
  `PreviewContext` VARCHAR(256) NULL    COMMENT '审批时冻结的预览上下文（C4）：deliveryPath|cacheInstanceId|revision|definitionDigest；null = 未预览/免审批',
  `Reason`        VARCHAR(512) NULL     COMMENT '审批意见',
  `BatchId`       VARCHAR(64)  NULL     COMMENT '批次号：同一次批量审批写下的行共用；null = 单条（C5）',
  `CreatedAtMs`   BIGINT       NOT NULL COMMENT '该行写入时刻',
  `DecidedAtMs`   BIGINT       NULL     COMMENT '最终决定时刻；PENDING 为 NULL',
  PRIMARY KEY (`ApprovalId`),
  UNIQUE KEY `Uk_FinalCommand` (`FinalCommandId`),
  KEY `Idx_Command` (`CommandId`, `ApprovalId`),
  KEY `Idx_Batch` (`BatchId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='GM 物品写操作的审批证据（只增不改）';

-- ---------------------------------------------------------------------------
-- 风控审核台（2026-12-18 加，设计见 docs/plans/todo/anti-bot-implementation-checklist.md §7）
--
-- 四张表的分工：
--   * risk_review       审核队列：一条待人看的线索（决策面/离线任务写，GM 处理）
--   * risk_action       处置流水：每次处置一行，只增不改（谁、为什么、依据什么）
--   * risk_whitelist    白名单：压测 / VIP，必须带环境与过期时间
--   * risk_login_deny   登录拒绝：loginserver 读 Redis 镜像，本表是权威与审计
--
-- 设计要点：
--   1) 实体用 (EntityType, EntityId) 两列表达（a=账号 d=设备 i=IP u=玩家），
--      与 risk-unified-entry-plan §4 的键规范一致；不做成四张表，否则每条查询都写四遍；
--   2) 时间一律 BIGINT 毫秒（与 gm_audit_log 同一口径），不受时区影响；
--   3) 状态列用短字符串而不是 TINYINT：DBA 直接看表就能读懂，迁移也不怕编号错位；
--   4) 审核队列只存事实与上下文摘要，不存实名内容、不存 payload 原文（最小暴露）。
--
-- 写方：
--   risk_review     = 风控决策面 / 离线任务（本仓库暂无决策面，GM 可手工登记）
--   risk_action     = gm 模块（每次处置由 GmRiskReviewService 写）
--   risk_whitelist  = gm 模块（GmRiskWhitelistService，写动作进 risk_action）
--   risk_login_deny = gm 模块（GmRiskDenyService）；loginserver 只读 Redis 镜像 rs:deny:*
--
-- 保留期由部署方定：risk_action 是追责证据，不建议清理；risk_review 已处理的行可归档。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `risk_review` (
  `ReviewId`     BIGINT       NOT NULL AUTO_INCREMENT,
  `RiskGroup`    VARCHAR(32)  NOT NULL DEFAULT 'default' COMMENT '灰度/规则分组；旧行默认组，按组统计与隔离用',
  `EntityType`   VARCHAR(8)   NOT NULL COMMENT '实体类型：a=账号 d=设备 i=IP u=玩家',
  `EntityId`     VARCHAR(64)  NOT NULL COMMENT '实体 id（账号/玩家是数字串，设备是指纹，IP 是地址）',
  `Level`        VARCHAR(16)  NOT NULL COMMENT '送审时的档位 L0..L6',
  `Reason`       VARCHAR(64)  NOT NULL COMMENT '为什么进队列（规则名/来源，不含玩家内容）',
  `Signals`      VARCHAR(2048) NULL COMMENT '证据摘要（计数与规则命中，JSON 或 key=value 文本）',
  `Status`       VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / APPROVED / BANNED / DISMISSED',
  `Source`       VARCHAR(32)  NOT NULL COMMENT '来源：decision-plane / offline-job / manual',
  `CreatedAtMs`  BIGINT       NOT NULL,
  `DecidedAtMs`  BIGINT       NULL,
  `DecidedBy`    VARCHAR(64)  NULL COMMENT '处理人（GM 操作员）',
  `Decision`     VARCHAR(512) NULL COMMENT '处理意见',
  PRIMARY KEY (`ReviewId`),
  KEY `Idx_Status_Time` (`Status`, `CreatedAtMs`),
  KEY `Idx_Group_Time` (`RiskGroup`, `CreatedAtMs`),
  KEY `Idx_Entity` (`EntityType`, `EntityId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='风控审核队列（待人工判断的线索）';

CREATE TABLE IF NOT EXISTS `risk_action` (
  `ActionId`     BIGINT       NOT NULL AUTO_INCREMENT,
  `RiskGroup`    VARCHAR(32)  NOT NULL DEFAULT 'default' COMMENT '灰度/规则分组；按组统计拒绝数用',
  `EntityType`   VARCHAR(8)   NOT NULL,
  `EntityId`     VARCHAR(64)  NOT NULL,
  `Action`       VARCHAR(24)  NOT NULL COMMENT 'OBSERVE / THROTTLE / RESTRICT / CHALLENGE / REVIEW / BAN / UNBAN / WHITELIST_ADD / WHITELIST_REMOVE / DENY_LOGIN / ALLOW_LOGIN',
  `Reason`       VARCHAR(512) NOT NULL COMMENT '处置原因（人读）',
  `Evidence`     VARCHAR(2048) NULL COMMENT '依据摘要（规则命中/审核队列 id/信号）',
  `Operator`     VARCHAR(64)  NOT NULL COMMENT '操作员；自动处置写 system',
  `ExpireAtMs`   BIGINT       NULL COMMENT '到期时刻；NULL = 不自动到期（人工解除）',
  `CreatedAtMs`  BIGINT       NOT NULL,
  PRIMARY KEY (`ActionId`),
  KEY `Idx_Entity_Time` (`EntityType`, `EntityId`, `CreatedAtMs`),
  KEY `Idx_Time` (`CreatedAtMs`),
  KEY `Idx_Group_Time` (`RiskGroup`, `CreatedAtMs`),
  KEY `Idx_Group_Action_Time` (`RiskGroup`, `Action`, `CreatedAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='风控处置流水（只增不改，追责证据）';

CREATE TABLE IF NOT EXISTS `risk_whitelist` (
  `WhitelistId`  BIGINT       NOT NULL AUTO_INCREMENT,
  `TargetType`   VARCHAR(8)   NOT NULL COMMENT 'a/d/i/u（与 risk_review.EntityType 同一套）',
  `TargetValue`  VARCHAR(64)  NOT NULL,
  `Environment`  VARCHAR(16)  NOT NULL COMMENT '只有该环境生效（如 test / prod）；生产默认不生效',
  `Reason`       VARCHAR(512) NOT NULL,
  `Operator`     VARCHAR(64)  NOT NULL,
  `ExpireAtMs`   BIGINT       NOT NULL COMMENT '必须有过期时间：临时放宽不能变永久后门',
  `CreatedAtMs`  BIGINT       NOT NULL,
  `RevokedAtMs`  BIGINT       NULL,
  PRIMARY KEY (`WhitelistId`),
  KEY `Idx_Target` (`TargetType`, `TargetValue`),
  KEY `Idx_Expire` (`ExpireAtMs`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='风控白名单（压测/VIP；带环境与过期）';

-- 申诉（2026-12-19 加）。
--
-- 为什么与 risk_review 分开：
--   审核线索是「我们怀疑你」，申诉是「玩家说你们搞错了」。两者都要人看，但证据方向、
--   处理结果和要回答的问题都不同（线索 → 封不封；申诉 → 解不解），混在一张表里
--   会让「误封率 / 申诉通过率」这类指标算不清。
--
-- 设计要点：
--   1) 与审核台同一套实体键（EntityType, EntityId）：申诉对象可以是账号，也可以是
--      被拒登录的设备 / IP；与 risk_login_deny / risk_whitelist 的键规范一致；
--   2) UserId 是提交申诉的玩家（清单 §1.1 的约定）；Content 是玩家原话，
--      但页面与导出只显示摘要，原文不进处置流水（最小暴露）；
--   3) Status 迁移：PENDING → ACCEPTED / REJECTED；处理是条件更新
--      （WHERE Status = 'PENDING'），两个 GM 同时处理只有一个赢家；
--   4) HandleResult 记处理结论，Operator / DecidedAtMs 记谁在何时处理的（追责）；
--   5) 接受申诉时由服务层解除该实体生效中的登录拒绝并刷新镜像，再写 ACCEPTED：
--      只把申诉改成 ACCEPTED 而不解除拒绝，等于玩家被告知「解了」却依然进不来。
--
-- 读写方：gm 模块的 com.zyd.game.gm.risk.JdbcRiskAppealStore（客服入口将来可写 PENDING 行）。
-- 保留期由部署方定：已处理的行可归档，PENDING 的行不要清理。
CREATE TABLE IF NOT EXISTS `risk_appeal` (
  `AppealId`     BIGINT       NOT NULL AUTO_INCREMENT,
  `RiskGroup`    VARCHAR(32)  NOT NULL DEFAULT 'default' COMMENT '灰度/规则分组；按组统计误伤申诉数用',
  `EntityType`   VARCHAR(8)   NOT NULL COMMENT '申诉对象类型：a=账号 d=设备 i=IP u=玩家',
  `EntityId`     VARCHAR(64)  NOT NULL,
  `UserId`       BIGINT       NULL     COMMENT '提交申诉的玩家；客服代录时可为空',
  `Content`      VARCHAR(2048) NOT NULL COMMENT '玩家申诉原文（页面只显示摘要）',
  `Status`       VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / ACCEPTED / REJECTED',
  `HandleResult` VARCHAR(512) NULL     COMMENT '处理结论（GM 填写）',
  `Operator`     VARCHAR(64)  NULL     COMMENT '处理人；未处理为 NULL',
  `CreatedAtMs`  BIGINT       NOT NULL,
  `DecidedAtMs`  BIGINT       NULL,
  PRIMARY KEY (`AppealId`),
  KEY `Idx_Status_Time` (`Status`, `CreatedAtMs`),
  KEY `Idx_Group_Status_Time` (`RiskGroup`, `Status`, `CreatedAtMs`),
  KEY `Idx_Entity` (`EntityType`, `EntityId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='风控申诉（玩家对处置的申辩与处理结果）';

CREATE TABLE IF NOT EXISTS `risk_login_deny` (
  `DenyId`       BIGINT       NOT NULL AUTO_INCREMENT,
  `RiskGroup`    VARCHAR(32)  NOT NULL DEFAULT 'default' COMMENT '灰度/规则分组；按组统计拒绝数用',
  `EntityType`   VARCHAR(8)   NOT NULL,
  `EntityId`     VARCHAR(64)  NOT NULL,
  `Reason`       VARCHAR(256) NOT NULL,
  `Operator`     VARCHAR(64)  NOT NULL,
  `UntilMs`      BIGINT       NOT NULL COMMENT '拒绝到什么时候；必须给截止时间，不提供永久拒绝',
  `CreatedAtMs`  BIGINT       NOT NULL,
  `RevokedAtMs`  BIGINT       NULL,
  PRIMARY KEY (`DenyId`),
  KEY `Idx_Entity` (`EntityType`, `EntityId`),
  KEY `Idx_Until` (`UntilMs`),
  KEY `Idx_Group` (`RiskGroup`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='登录/连接拒绝（loginserver 读 Redis 镜像 rs:deny:*）';