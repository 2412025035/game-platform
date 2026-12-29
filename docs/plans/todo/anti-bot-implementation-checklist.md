# SLG 防刷号：设计实现清单

> 状态：**🚧 与总体方案同步；指标看板部分完成；仅设备维度分布未落**（见 `docs/plans/plan-active.md` §三）。
> 配套文档：`docs/plans/todo/anti-bot-account-farming-plan.md`（总体方案）。
> 本文把方案落到本仓库（Java 服务端，`loginserver` / `mainserver` / `gm` / `ops-toolkit` / `db/schema`）的具体模块、类、表、协议与配置上。
> 现有代码基线：`loginserver`（`LoginController`、`PeerAccountService`、`RedisSessionStore`、`SessionTokens`、`SessionLocationWriter`）、`account`/`userdata` 库（含 `accountonlinerecord`、`useronlinerecord`、`LatestDeviceInfo`、`FacilityId`、`ThirdAccount`）。

标注约定：
- **[已有]** 仓库中已存在，可直接接入。
- **[改造]** 需要在现有模块上扩展。
- **[新增]** 需要新建。

---

## 0. 分层与模块归属

| 层 | 主要落点 | 说明 |
|---|---|---|
| 注册/登录 | `loginserver` | 限流、设备指纹、分级账号 |
| 行为采集 | `mainserver` + `loginserver` | 操作日志、心跳、在线时长 |
| 评分与处置 | `mainserver`（可独立风控服务） | 规则引擎、分档动作 |
| 经济分析 | `mainserver` + 离线任务 | 资源流向图 |
| 联盟/地图 | `mainserver` | 关联分析、占点权重 |
| 运营 | `gm` / `gm-web` / `ops-toolkit` | 审核、封禁、申诉、看板 |
| 存储 | `db/schema` | 新增风控表 |

---

## 1. 数据模型（db/schema）

### 1.1 新增表

| 表 | 关键字段 | 用途 |
|---|---|---|
| `risk_device` | `DeviceId`(PK)、`FingerprintHash`、`FirstSeen`、`LastSeen`、`RiskLevel`、`BoundAccountCount` | 设备指纹档案 |
| `risk_account_device` | `AccountId`、`DeviceId`、`FirstSeen` | 账号-设备关联（多对多） |
| `risk_account_ip` | `AccountId`、`IpSegment`、`LastSeen`、`Count` | 账号-IP 段关联 |
| `risk_score` | `AccountId`/`UserId`、`Score`、`Level`、`Signals`(JSON)、`UpdatedAt` | 当前风险评分 |
| `risk_action` | `Id`、`TargetId`、`Action`(观察/限制/封禁/解封)、`Reason`、`Operator`、`ExpireAt` | 处置流水 |
| `risk_signal_log` | `Id`、`UserId`、`SignalType`、`Value`、`Ts` | 原始信号（可分区/可归档） |
| （已实现）`user_z*.risk_signal_log` | `UserId`、`ServerTsMs`、`Seq`、`Cmd`、`AccountId`、`CommandType`、`IntervalMs`、`ResultCode` | 行为信号明细：只记事实不记内容；主键幂等；按时间清理（见 §3.1） |
| `risk_resource_flow` | `FromId`、`ToId`、`ResourceType`、`Amount`、`Ts` | 资源转移边（供图分析） |
| `risk_ip_blacklist` | `IpSegment`、`Source`、`Reason`、`ExpireAt` | IP/号段黑名单 |
| `risk_appeal` | `Id`、`UserId`、`Status`、`Content`、`HandleResult` | 申诉 |

### 1.2 现有表利用 [已有]

- `accountdata.RegisterTime`、`accountonlinerecord`（`Date`/`OnlineSeconds`/`LoginCount`）→ 注册与在线时长基线。
- `userdata.LatestDeviceInfo`、`LatestLoginTime`、`LatestLogoutTime` → 设备与登录时间。
- `account.FacilityId`、`account.ThirdAccount` → 设备/第三方账号维度关联。
- `c_accountcounter` / `c_usercounter`（`Key`/`Counter`/`ExpireDatetime`）→ 限流计数器，可直接复用。

---

## 2. 注册与登录层（loginserver）

### 2.1 限流

- [改造] `LoginController`：在入口增加限流拦截。
  - 维度：IP、`FacilityId`、`ThirdAccount`、设备指纹。
  - 复用 `c_accountcounter`（`Key = "rate:register:<ip>"`，`ExpireDatetime` 做滑动窗口）。
  - 配置项：`risk.rate.register-per-ip`、`risk.rate.login-per-device` 等，放 `loginserver` 配置文件。
- [已完成，2026-12-16] 登录入口限流：`RateLimiter` 已有按地址的 `TokenBucketRateLimiter`（四个入口全接），本次新增按维度的 `DimensionRateLimiter`（设备 `facilityId` / 账号），在 `/login/auth` 上作为第二层生效。额度比地址更紧（地址额度的 1/4，至少 1 次/秒）；空维度不判（拿不到设备时不能把全服塞进一个桶）；有容量上限防伪造键撑爆内存。跨实例计数见下一项的 `RateLimitService`（复用会话 Redis，不再依赖 `c_accountcounter`）。
- [已完成，2026-12-16] `RateLimitService`：封装跨实例共享计数（`SharedCounter` 端口 + `RedisSharedCounter`，复用会话 Redis 的 `INCR`/`EXPIRE` 固定窗口），返回 `ALLOW / CHALLENGE / REJECT` 三态而不是简单 429。`/login/auth` 上：进程内令牌桶先挡瞬时洪峰，共享计数按设备维度分档（软阈值要求人机校验 `CHALLENGE_REQUIRED`，硬阈值直接 429）。计数器不可用时 fail-open 放行（登录入口不能因风控存储抖动整体不可用）；空维度不判；窗口不续期，对 NAT 的误伤有界。配置：`login.rateLimit.sharedWindowSeconds`（0 = 不启用）、`sharedSoftLimit`、`sharedHardLimit`。

### 2.2 设备指纹

- [已完成，2026-12-16] `DeviceFingerprintService`：把客户端上报的原始特征（`facilityId` / `os` / `clientVersion`，以及可选的 UA、屏幕、时区、语言、Canvas hash）规范化（trim + 小写，空值不参与）后做 SHA-256，得到定长稳定 `DeviceId`。缺字段不等于空字段，避免「什么都没报」的客户端被合并成同一台设备。客户端可以伪造 `facilityId`，所以它只提高刷号成本、不能证明身份。
- [已完成，2026-12-16] `DeviceProfileRecorder` + `DeviceRegistry`（`RedisDeviceRegistry`）：`/login/auth` 在账号解析成功后记录「设备-账号」关联（`rd:pair:<deviceId>:<accountId>`，带 TTL）与设备维度的累计账号数（`rd:acct:<deviceId>`）。已知关联不重复计数（否则同一账号重登会把自己算成新号）。档案放会话 Redis：登录网关不直接读写账号分片库（见 `AccountService` 边界），多实例天然共享；需要长期分析时再由离线任务导出，因此暂不建 `risk_device` / `risk_account_device` 表。记录失败 fail-open：档案是旁路数据，不影响登录。审计只记 `newPair` 与 `accountCount`，不记设备 id。
  - 待办：`proto` 扩展字段（UA、屏幕、时区、语言、Canvas hash）目前客户端还不能上报，指纹只用已有字段。
- [已完成，2026-12-17] `IpRiskService`：IP 归属/号段识别、数据中心/代理号段判定，命中只提高验证等级。
- [已完成，2026-12-17] 人机校验闭环：`ProofOfWork`（`risk` 模块，SHA-256 前导零比特）+ `ChallengeService`（签发一次性挑战令牌、绑定客户端地址、通过后短时免挑战）+ `POST /login/challenge` 兑换端点。`/login/auth` 被限流或 IP 号段命中时返回 429 并带 `challengeToken` / `challengePrefix` / `difficultyBits`，客户端解出 nonce 兑换后重发登录即可通过。存储不可用时 fail-open 放行；默认关闭（客户端支持前打开会卡住玩家）。配置：`login.challenge.*`。

### 2.3 分级账号与新手奖励后置

- [改造] `userdata` 增列（或独立表）`AccountLevel`（基础/可信），默认基础。
- [已完成，2026-12-18] 账号信任分级的核心：`TrustTier` + `AccountTrustPolicy`（`risk` 模块，纯计算：实名、连续登录天数、同设备账号数三项同时满足才升到可信）+ `TrustStateService`（`loginserver`，按自然日累计连续登录天数，状态放会话 Redis，同一天重复登录不加速、断档重置）。`/login/auth` 在登录成功后评估并返回 `trustTier`（未启用时为 `null`，不改变登录结果；存储抖动 fail-open）。配置：`login.trust.*`，默认关闭。
  - 待办：`userdata.AccountLevel` 持久列（目前档位不落分片库，只在登录期计算并返回）；新手奖励按里程碑发放、入盟/交易门槛——`mainserver` 目前还没有联盟/交易/引导玩法模块，等相应模块落地后再接。
- [新增] `AccountTrustService`：根据实名、手机号、连续登录、引导完成度升到可信。
- [改造] 新手奖励发放逻辑：由一次性发放改为按行为里程碑发放，未达门槛的号不可领奖、不可加入联盟、不可交易。

### 2.4 引导校验

- [新增] 引导埋点协议（`proto`）：上报关键步骤的 `timestamp`、操作序列 hash、轨迹摘要。
- [新增] `TutorialAuditService`：检测「秒过引导」「序列与模板完全一致」，命中打标。

---

## 3. 行为采集与评分（mainserver）

### 3.1 采集

- [新增] 操作埋点：出征、采集、建造、训练、扫田、铺路、交易等关键指令，记录 `userId`、`cmd`、`seq`、`clientTs`、`serverTs`、`payloadHash`。
- [已完成，2026-12-16] 指令入口采集：`RiskGuard` 在 `CmdRequestDispatcher.dispatch` 上采集 `userId`、`accountId`（已加载数据里取，缺失写 0）、`cmd`、`commandType`、`seq`、`serverTs`、`intervalMs`（同玩家同指令间隔，脚本特征）、`resultCode`。**不记 payload 内容。**
- [已完成] 异步有界队列 + 本地 outbox + 批量写库（`RiskSignalExtension` / `AppendOnlyJournal` / `Outbox`），热路径零 IO；队列满时丢弃并计数，绝不阻塞。
- [已完成] 采样：L≥1 全采、`VALUE` 全采、白名单/新号全采（仍记录）、普通玩家默认 5%；可用运营参数 `risksignal.*SampleRate` 调整。
- [部分完成，2026-12-19] 客户端上报（`clientTs`、`payloadHash`）：服务端校验已就绪（`risk` 模块 `ClientReportValidator`：时间戳双向偏差默认 5 分钟、SHA-256 载荷指纹、脏输入一律拒绝并可由调用方计数）；仍缺 proto 字段与客户端发送端，见 §8.1。
- [已完成，2026-12-16] 心跳采样：`RiskOnlineConcurrencyJob` 每 30 秒快照在线玩家 → IP，`OnlineConcurrencyAnalyzer` 算同 IP 在线号数并发布到 `RiskOnlineConcurrency`；同 IP 多号的玩家补一条全采信号（`cmd=online_concurrency`），供离线关联。只作特征，不做处置（网吧/NAT 会误伤）。
- [已完成，2026-12-16] 离线清理 CLI：`RiskSignalRetentionMain` 按 `Idx_ServerTs` 分批删除过期明细（与 `MailRetentionMain` 同一做法；dry-run 默认，`--apply` 才删；逐分片执行）。
- 存储：本进程明细落 `user_z*.risk_signal_log`（APPEND_ONLY）；聚合与评分在风控服务/离线侧。

### 3.2 特征

| 特征 | 计算方式 |
|---|---|
| 操作间隔方差 | 滑动窗口内相邻指令间隔的标准差/均值 |
| 周期性 | 间隔序列自相关，检测恒定周期 |
| 跨号序列相似度 | 同设备下多个账号的指令序列 hash 相似度 |
| 在线模式 | 24h 覆盖、连续在线时长、异常时段 |
| 输入特征 | 有无鼠标轨迹、坐标重复率、按键间隔均匀度 |
| 无人类噪声 | 误点、回看、界面切换次数 |

- [已完成，2026-12-18] 特征计算的纯计算部分：`CommandSequenceFeatures`（`risk` 模块）按指令分开统计间隔均值/标准差/变异系数、一阶自相关（固定周期趋近 1）、最长近似等间隔连击，并合成 0~1 的机械度。样本不足时保持中性（不因两三个间隔就判脚本）。它只输出特征，档位判定仍归 `RiskScoringRules`；接入采集侧的事件流与离线评分待后续。
- [已完成，2026-12-18] 接入采集侧：`SequenceFeatureAggregator`（`risk` 模块，有界内存：10 分钟窗口、每人 60 条、最多 10 万玩家，LRU 淘汰）与计数聚合器吃同一条事实流，指令字用进程内小整数表存储以免重复长字符串。`RiskScoringRules.score(facts, likeness)` 在机械度达到阈值时加一次分（`sequenceLikeness`，默认阈值 0.9、可关闭），`RiskScoringJob` 每轮取最高机械度参与本地评分（仍最高 L3）。`RiskSignalRecorder` 新增可空的序列出口，失败不影响落库。阈值可用运营参数 `risksignal.sequenceLikenessForL2` 调整（与采样率同一配置路径）。
- [待做] 跨号序列相似度、输入特征（鼠标轨迹、按键间隔均匀度）、无人类噪声：需要客户端上报，见 §8.1。

### 3.3 评分与处置

- [已完成，2026-12-16] 评分与处置（本地规则版）：`RiskFactAggregator` 在采样前聚合窗口事实（周期连击、限频数、门禁拒绝数、最小间隔）→ `RiskScoringRules` 评分（阈值可配、本地最高 L3）→ `RiskScoringJob` 每 10 秒发布到 `RiskRuntime` 本地档位，与远端快照<b>取较高者</b>（本地不能降级服务下发的封禁）。
- [新增] `RiskScoringService`（规则版，服务端）：精确评分在风控服务；本地版只兜底「明显机械化」的号。
  - 输入：上述特征；输出：`score`、`level`（低/中/高）、命中信号列表。
  - 规则全部配置化：`risk.rules.*`（阈值、权重、开关）。
- [新增] `RiskActionService`：
  - 中：降产出、弹验证、限排行榜、进观察名单。
  - 高：限交易/联盟、转人工审核、封禁。
  - 写 `risk_score`、`risk_action`。
- [新增] 灰度与回滚：按 zone / 百分比灰度，动作可回滚。

### 3.4 软限制档位（不封号，只限频）

处置做成阶梯，触发风控默认落 **L2**，而不是直接封禁：

| 档位 | 动作 | 玩家感受 |
|---|---|---|
| L0 正常 | 无 | — |
| L1 观察 | 只记录、不限制 | 无感 |
| L2 限频 | 对高频指令加令牌桶/冷却（出征、采集、铺路、扫田、交易） | 操作变慢，仍能玩 |
| L3 限功能 | 限交易/联盟/排行榜/领奖，保留核心玩法 | 能玩但不能套利 |
| L4 挑战 | 弹验证、强制下线重登 | 脚本成本升高 |
| L5 审核 | 转人工，可临时冻结 | 极端情况 |
| L6 封禁 | 最后手段 | — |

实现要点：

- [新增] `ThrottleService`：按「账号 + 指令类型」做令牌桶/滑动窗口，参数配置化。
- [改造] 动态衰减：风险分越高，桶容量与恢复速率越低（L2 约为正常的 50%，更高风险降到 20%）。
- [改造] 本地执行：限频判断在 `mainserver` 指令入口本地完成（读 Redis/内存计数器），不同步调用风控服务。
- [改造] **fail-open**：风控服务或缓存不可用时默认放行，不因风控故障阻断玩家。
- [改造] 只限高频套利类指令，不一刀切。
- [新增] 自动恢复：行为正常一段时间后自动降档；给玩家温和提示（不暴露规则），保留申诉。

### 3.5 白名单机制（压测必须）

白名单按多维、可组合，并且**只在非生产环境生效**：

| 维度 | 用途 |
|---|---|
| `AccountId` / `UserId` 列表 | 压测号 |
| `DeviceId` / `FacilityId` | 压测机统一指纹 |
| `IpSegment` | 压测环境网段 |
| `ZoneId` / 服务器环境 | 只在测试服生效 |
| `BenchTag` | 压测工具标记（如 `windowbench`） |

设计原则：

- [新增] `risk_whitelist` 表：`TargetType`、`TargetValue`、`Environment`、`ExpireAt`、`Operator`、`Reason`。
- **必须带环境标识 + 过期时间**，生产服默认不生效；默认 24h 或一个压测周期后自动失效。
- **压测号专用号池**：使用独立账号池（如 `windowbench/accounts/swpool.tsv`），不拿真实玩家号压测。
- **优先级**：黑名单（已确认作弊）> 白名单 > 正常评分。
- **只免限制、不免采集**：白名单命中时跳过限频，但埋点照常记录，保证压测数据可信、防止白名单被滥用。
- **全程审计**：谁加、何时加、何时过期，写入 `risk_action`，`gm` 后台可见。
- [改造] 白名单查缓存在限频执行点进行（Redis），管理入口放 `gm` / `gm-web`。
- 区分「压测白名单」与「VIP/客服白名单」，后者需更严格审批与审计。

---

## 4. 经济层

- [已完成，2026-12-16] 资源转移分析的数据基础：`ResourceFlowAnalyzer` 直接消费现有物品流水 `user_item_ledger`（`CommandId/UserId/ItemType/DefineId/Delta/Reason`），按命令聚合出净流向边，并识别「同一命令下既有正又有负」= 跨用户转移；不新增表、不改写入路径。
- [新增] 资源转移采集：交易、联盟仓库、掠夺、赠送等入口写 `risk_resource_flow`。
- [已完成，2026-12-18] 离线图分析的纯计算部分：`ResourceFlowGraphAnalyzer`（`risk` 模块）把「账号→账号」转移边聚成有向加权图，识别三类可疑结构：多来源**汇聚**、强连通分量**环路**（迭代版 Kosaraju，大图不递归）、短窗口**高频**（滑动窗口）。阈值全部参数化，只输出团伙 id 集合与理由，不做处置。取数（流水 → 转移边）仍由离线任务负责：现有 `ResourceFlowAnalyzer` 只能给出净流向，真正的对手方匹配需要交易/仓库/赠送入口写入 `risk_resource_flow`。
- [新增] 离线图分析任务（ops-toolkit 或独立 job）：
  - 构建「账号 → 账号」有向加权图；
  - 识别多对一汇聚、环路、短时间高频转移；
  - 输出可疑团伙 ID，回写 `risk_score`。
- [改造] 交易限制：账号间转移加冷却、等级差限制、绑定校验（配置表 `config-tables`）。
- [改造] 产出递减：低等级/不可信账号采集生产收益打折。
- [改造] 榜单/活动：成绩需服务端可复现（战报、日志摘要），拒绝纯客户端上报。

---

## 5. 联盟与地图层

- [新增] 联盟涌入检测：短时间大量新号进入同一联盟 → 联盟打标、降低收益。
- [改造] 占点/要塞权重：账号可信度与活跃度参与权重，削弱人海。
- [新增] 地图行为分析：路径直线度、坐标规律性、无侦察精准打点。
- [已完成，2026-12-16] 关联分析（纯计算）：`AllianceLinkageAnalyzer` 按联盟统计成员共享的身份维度，权重可配且默认 <b>同设备 10 &gt; 同 IP 2 &gt; 同账号 1</b>。同 IP 只作旁证（网吧/NAT 会大量误伤）；同账号下的分号是正常玩法，几乎不计分。按组记 {@code n-1} 条证据而不是两两配对。只输出特征，不做处置。
- [新增] 关联规则：同设备/同 IP 多号同联盟 → 限制或降权。

---

## 6. 对抗成本

- [新增] 蜜罐：在地图/界面放置只有脚本会点的隐藏格或接口，命中直接高分区。
- [新增] 动态挑战 token：服务端随机下发逻辑不透明的校验，客户端回传 token，脚本难以低成本伪造。
- [改造] 协议加密/校验：关键字段签名，校验逻辑只在服务端（`proto` / `protobuf-support` 配合）。
- [新增] 数据噪声：客户端展示数据加延迟/扰动。

---

## 7. 运营与工具

- [已完成，2026-12-18] `gm` / `gm-web` 审核台：查询线索、处置、解封、白名单与登录拒绝。
  - 表（`db/schema/13-platform_gm.schema.sql`）：`risk_review`（审核队列）、`risk_action`（处置流水，只增不改）、`risk_whitelist`（带环境与过期）、`risk_login_deny`（登录拒绝，权威 + 审计）。
  - 后端（`gm` 的 `com.zyd.game.gm.risk`）：`GmRiskService` / `DefaultGmRiskService`（每个改变都进流水；改变玩家体验的动作必须有上限内的到期时间；重复处理只有一个赢家）、四个 `Jdbc*Store`、`RiskDenyMirror` + `RedisRiskDenyMirror`（GM 写镜像）、`GmRiskController`（身份只取会话）。默认关闭：`gm.risk.enabled=false` 时接口 404。
  - 登录服（`loginserver` 的 `com.zyd.game.loginserver.risk.LoginDenyReader`）：`/login/auth` 在账号解析后检查账号与来源 IP 的镜像键 `rs:deny:<type>:<id>`，命中回 403 `LOGIN_DENIED`；Redis 故障 fail-open（存储抖动不能挡住所有人）。
  - 前端（`gm-web`）：`RiskView.vue`（审核队列、处置与历史、白名单、登录拒绝），接口在 `api.js`、文案在 `i18n.js`（中英）。
  - 配置（`gm/src/main/resources/application.yml`）：`gm.risk.enabled`、`gm.risk.environment`（白名单只在该环境生效）、`gm.risk.deny-mirror.host/port`（指向会话 Redis，不配则拒绝只写库）、`gm.risk.max-deny-hours` / `max-whitelist-hours`。
- [已完成，2026-12-19] 手工登记线索：决策面落地前，工单 / 举报 / 截图得到的线索经 `POST /api/gm/risk/reviews` 进同一队列（`source=manual`、档位必须 L0..L6、处置流水写 `REVIEW`、操作员来自会话）。
- [已完成，2026-12-19] 看板统计（完整版）：`GET /api/gm/risk/stats?windowHours=24` 在计数之上给出**比率与分布**。
  - 比率（`RiskMetrics`，纯计算、可单测）：线索确认率 =（BANNED + APPROVED）/ 已处理线索、误报率 = DISMISSED / 已处理线索、申诉通过率 = ACCEPTED / 已处理申诉。分母为 0 时返回 0（不是 NaN）。
  - 分布（`RiskReviewStore.breakdownSince`）：窗口内线索按档位（L0..L6）与来源（`decision-plane` / `manual` …）拆分。
  - 页面：概览卡片显示三个比率与两组分布，中英文案在 `i18n.js`。
  - 真库用例 `JdbcRiskStoresTest` 已在本机 MySQL 5.7 上验证（包含新的分组查询），并在结束时按唯一前缀清理自己写的行。
- [已完成，2026-12-19] 决策面最小版（自动入队）：`gm` 的 `RiskDecisionJob`（默认周期 20 秒，`gm.risk.decision-plane.*`）。
  - 规则（`RiskDecisionRules`，纯函数）：证据 → 档位 L0..L5，阈值可配；规则**永不产生 L6（封禁）**；`TRUSTED` 只降一档不豁免。
  - 效果（`RiskDecisionPlanner`）：L5 写审核线索（`source=decision-plane`，带规则命中与计数证据）+ `REVIEW` 流水；L1..L4 只写 `OBSERVE` 流水。
  - 执行（`RiskDecisionService`）与去重（`DecisionCooldown`，按去重键冷却，默认 30 分钟）：每 20 秒一轮不会把同一结论刷满队列；单条失败不影响其余，下一轮重试。
  - 输入（`RiskEvidenceCollector`）：进程内汇聚点，容量有界。目前没有上游聚合器，证据来源默认为空（`Supplier`）；游戏服 / 登录服把信号写进 Redis 后，换读取器即可，规则与执行层不变。
  - 配置：`gm.risk.decision-plane.enabled`（默认 false）/ `period-seconds`（10..3600）/ `cooldown-minutes`。
- [已完成，2026-12-19] 上游信号接入（决策面的真实输入）：`rs:sig:<type>:<id>` 单键覆盖写 + TTL，不做键扫描。
  - 格式（`risk` 模块的 `RiskEntitySignal`）：`accounts=… loginFail=… throttled=… gateRejected=… maxRepeat=… minInterval=… trust=…`；格式只有一份定义，写入方与读取方共用。
  - 写入（`mainserver`）：`RiskScoringJob` 每轮把聚合事实（限频/门禁/周期连击/最小间隔）经 `RedisRiskSignalWriter` 覆盖写到会话 Redis（`SETEX`，默认 600 秒）。覆盖而不是累加：衰减交给上游的 60 秒窗口，键只负责传输；写入失败只记 WARN 并计数，绝不影响玩家请求或本地评分。
  - 读取（`gm`）：`RedisRiskSignalReader` + `RedisEvidenceSource` 按实体索引读回并转成 `RiskEvidence`（全零、未知类型、坏值都跳过）；实体来源 `RecentEntityIndex`（去重、有界、最旧淘汰），由 `POST /api/gm/risk/entities/hint` 登记（运行时提示，不写任何处置）。
  - 配置：写入沿用会话 Redis；读取复用 `gm.risk.deny-mirror.host/port`（两者必须指向同一实例与逻辑库）。
- [部分完成，2026-12-19] 指标看板：封禁命中率、误封率、申诉通过率已由 `stats` 给出（见上面「看板统计（完整版）」）。仍缺**设备维度**的分布（单设备账号数、资源集中度）：需要设备档案导出与长期聚合，`risk` 里的 `ResourceFlowGraphAnalyzer` 等纯计算已就绪。
- [已完成，2026-12-19] 申诉处理：`risk_appeal` 表（实体键 + `UserId` + 原文 + 终态 + 处理结论 + 处理人）。
  - 后端：`POST /api/gm/risk/appeals` 登记（原文只进申诉表，处置流水只记摘要）、`GET /api/gm/risk/appeals` 队列、`POST /api/gm/risk/appeals/{id}/decide` 处理。
  - 处理语义：条件更新（并发只有一个赢家）；**接受**时先记终态再解除该实体生效中的登录拒绝并刷新镜像，解除失败回 503 并提示手工处理（不会出现「已通过却仍被拒」）；**驳回**只留证据。
  - 统计：`GET /api/gm/risk/stats` 的 `appeals` 给出窗口内提交 / 处理（按终态）与当前待处理。
  - 页面：`RiskView.vue` 的「申诉」卡片（登记、处理、状态），文案在 `i18n.js`（中英）。
- [已完成，2026-12-18] 审计日志：所有处置动作写 `risk_action`，记录操作人与原因。
- [已完成，2026-12-18] 批量处置：按同类型实体集合批量执行同一动作（`POST /api/gm/risk/actions/batch`，上限 100）。先整体校验（集合非空、id 合法、时限在范围内），任何一项不合法则一条都不执行；执行阶段逐条独立，失败逐条返回，已成功的行不回滚。页面在批量处置卡片里二次确认后提交。

---

## 8. 协议与配置

### 8.1 proto

- 客户端上报指纹字段（注册/登录请求扩展）。
- 行为埋点上报消息。
- 引导步骤上报消息。

### 8.2 config-tables

- `risk_rule`：规则 ID、阈值、权重、等级、开关。
- `risk_penalty`：各等级对应的收益折扣、功能限制参数。
- `trade_limit`：交易冷却、等级差、绑定限制参数。
- `throttle_rule`：指令类型、令牌桶容量、恢复速率、各风险档的衰减系数（支持热更新）。
- `risk_whitelist`：白名单条目（目标类型/值、环境、过期时间、操作人、原因）。

---

## 9. 实施阶段与验收

| 阶段 | 任务 | 验收 |
|---|---|---|
| P0 | 登录/注册限流（`RateLimitService` + `c_accountcounter`）；关键指令服务端校验审计 | 单 IP 注册速率可控，无伪造奖励 |
| P1 | 设备指纹（`risk_device`/`risk_account_device`）、IP 风控、新手奖励后置、分级账号 | 同设备多号可识别，批量号收益受限 |
| P2 | 行为埋点、特征计算、规则评分、分档处置、软限制档位（L2 限频）、压测白名单 | 挂机号可被「中」档处置，误封率有指标；压测在测试服不受限且不被采集污染 |
| P3 | 资源流向图、联盟关联、交易与占点限制 | 可输出羊号/工作室团伙清单 |
| P4 | 蜜罐、动态挑战、ML 模型 | 对抗成本提升，规则可迭代 |

### 指标基线

- 单设备账号数 P50/P95/P99
- 每日新号 → 可信号转化率
- 资源转移集中度（Top N 账号占比）
- 处置命中率 / 误封率 / 申诉通过率

---

## 10. 风险与注意事项

- **误伤**：SLG 玩家挂机时间长，中档先限制收益、后封禁；保留申诉。
- **性能**：埋点与评分不能阻塞主流程，异步化、采样、批量落库。
- **数据增长**：`risk_signal_log` 量大，按天分区 + 归档。
- **对抗升级**：阈值与规则保密，避免写在客户端。
- **合规**：设备指纹与实名信息的存储、脱敏、留存期需符合当地法规。
