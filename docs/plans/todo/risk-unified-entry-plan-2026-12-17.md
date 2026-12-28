# 统一风控入口与灰度实施计划

状态：**🚧 主体完成（P0–P5 ✅ 2026-12-22）；⏸ P6 挂起（边缘形态与游戏网关，决策已定、实施待排期）**。
2026-12-28 对账：此前「📝 草案（2026-12-17），不代表已授权实施」为初始基线口径；P0–P5 已按 §5 各阶段记录交付并登记于 `docs/plans/plan-active.md` 与 `archive/history/plan-status.md`，
本文件头部以主体完成状态为准；P4 的真 Redis 双进程 E2E 与 P6 边缘实施仍未验收（见 §5 P4/P5、§10）。

## 0. 一页摘要

**背景**：用户可直连 `mainserver`，登录入口由 `loginserver` 下发地址。业务级风控目前分散在各进程：
`loginserver` 有设备指纹与设备-账号关联，`mainserver` 有行为聚合与本地评分，两边互不可见，也没有
统一的决策面与处置执行面。

**目标**：

1. 建立**统一决策面**：账号 / 设备 / IP / 玩家四类实体在同一处画像、评分、生成处置建议。
2. 保持**执行面分布式**：各服务读本地快照，热路径不增加网络调用。
3. 灰度能力：**区服分流**（客户端版本 / 账号百分比）、**规则分组**、**功能白名单**。
   灰度使用范围的唯一权威表见 `docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` §2（本计划的 P5 对应 W2/W3，P6 对应 W5）。

**非目标**：

- 不新增游戏网关进程，不把游戏长连接集中转发。
- 不在每条游戏指令的热路径上调用决策面或 Redis。
- 不在本文实现 DDoS 清洗；边缘形态见 P6（待定）。

**关键不变量**（沿用现有设计）：

- 游戏服本地评分**最高 L3**；L4 挑战、L5 审核、L6 封禁必须来自决策面或人工确认
  （现由 `mainserver/.../risk/RiskScoringJob.java` 的类注释与 `RiskRuntime` 的合并规则保证）。
- 风控读路径失败时 fail-open（`risk/.../ThrottleService.java` 的 `catch` 分支），但登录/实名等
  “被刷即损失”的入口在依赖不可用时应降级为更严格的本地额度，而不是完全放行。
- 玩家状态只由所有者写：`loginserver` 与 `gm` 不直接写玩家分片库。

## 1. 现状与差距

| 能力 | 现有实现 | 差距 |
|---|---|---|
| 设备指纹 | `loginserver/.../device/DeviceFingerprintService.java`（SHA-256 规范化） | 只在登录时使用，未进入游戏服 |
| 设备-账号关联 | `loginserver/.../device/RedisDeviceRegistry.java`（`rd:pair:*`、`rd:acct:*`） | 与玩家画像不联通 |
| 按维度限流 | `loginserver/.../ratelimit/DimensionRateLimiter.java`、`risk/.../CommandThrottle.java` | **进程内**，多实例额度相加 |
| 行为事实 | `risk/.../RiskFactAggregator.java`、`mainserver/.../risk/RiskSignalExtension.java` | 只在本进程内存，窗口一过即失 |
| 本地评分 | `mainserver/.../risk/RiskScoringJob.java`（10 秒一轮，最高 L3） | 只看 userId，不看设备/IP/账号关联 |
| 快照下发 | `mainserver/.../risk/RiskSnapshotPoller.java`（全局键 `risk:snapshot`） | 单键、单实体维度、无分组 |
| 快照模型 | `risk/.../RiskSnapshot.java`（`Map<Long, RiskLevel> levels`） | 只能表达 userId 档位 |
| 运行时 | `mainserver/.../risk/RiskRuntime.java`（进程级整体替换） | 无分组/分区，无设备/IP 读取入口 |
| 决策面 | **不存在** | 无 |
| 审核台 | **不存在** | 无 |

**前置阻塞**：`risk` 模块目前处于并行迁移的中间态（`archive/history/plan-status.md` §三.0：
11 个文件仍声明 `com.zyd.game.gameserver.risk`，`RiskSnapshotCodec` 调用不存在的
`RiskWhitelist.entries()`），`mainserver -am` 构建被阻塞。P0 必须先解决它。

## 2. 总体架构

```
                     ┌──────────── 决策面（gm 后端内的 risk 包）────────────┐
  loginserver ──────►│  RiskEventWriter → 信号计数（Redis）                  │
  (登录/设备/账号)    │        │                                            │
                     │        ▼                                            │
  mainserver ───────►│  RiskDecisionJob（轮询计数 → 画像 → 规则 → 处置）      │
  (行为/限频/门禁)    │        │                                            │
                     │        ├─► risk:snapshot:{group}（快照，可分组）       │
                     │        ├─► platform_gm.risk_review（L5 审核队列）      │
                     │        └─► 审计日志 + 指标                            │
                     └───────────────────────────┬─────────────────────────┘
                                                 │ Redis / MySQL（只读快照）
        ┌────────────────────────────────────────┼───────────────────────────────────┐
        ▼                                        ▼                                   ▼
  mainserver 执行面                         loginserver 执行面                    gm / ops-toolkit
  · RiskSnapshotPoller（按分组）             · 登录准入（L4/L6）                   · 审核、解封、白名单
  · ThrottleService（指令限频）              · 设备档案写入                        · 看板、审计查询
  · Feature 门禁
  · 会话踢人
```

**为什么决策面先放进 `gm`**：它已有 Spring Boot、操作员认证、权限范围、审计与运维入口
（`gm/README.md`、`docs/plans/todo/platform-refactor-plan-13-gm-and-item.md`），不需要新起一个进程；
它也已在平台侧持有 `platform_gm` 库，审核队列可直接落表。若将来吞吐要求更高，可整体拆出，
接口不变。

## 3. 设计决定（D1–D8）

| # | 决定 | 理由 |
|---|---|---|
| D1 | 决策面放 `gm` 后端的 `com.zyd.game.gm.risk` 包，不新建进程 | 复用认证/审计/部署，减少故障域 |
| D2 | 实体画像与信号存 Redis（`session` 节点），长期分析异步落 MySQL | 多实例共享、TTL 天然衰减；`RedisDeviceRegistry` 已有先例 |
| D3 | 事件不引入消息队列，决策面**轮询计数键** | 现有 `RedisNode` 只有六条命令（`data-support/.../RedisNode.java`），没有 list/pubsub；轮询延迟 ≤ 周期可接受 |
| D4 | 快照按分组键 `risk:snapshot:{group}`，默认组 `default` | 规则灰度与区服隔离 |
| D5 | `RiskSnapshot` 增加实体维度，文本编码保持向后兼容 | 滚动发布期间新旧进程可共存 |
| D6 | 热路径只读本地快照；登录/实名等入口可同步读一次 Redis，带短超时 | 延迟与安全分级 |
| D7 | 设备/IP 的处置只做“提高验证等级、限制入口”，不直接永久封禁 | 设备指纹可伪造（`DeviceFingerprintService` 的已知边界），避免误伤 |
| D9 | 边缘层统一为“高防 IP/清洗 → 游戏网关 → 内网区服”，云上与机房只换边缘产品，网关交付件不变 | 兼容两种部署形态；三层白名单（高防回源 → 网关 → 区服） |
| D10 | 不合并游戏网关与 `loginserver` 进程；重叠能力抽成共享内核（票据、限流、设备指纹、审计） | 协议栈、生命周期、故障域、扩容方式完全不同；共享代码而非共享进程 |
| D11 | 默认经游戏网关连接；直连为“受控放行”，必须由登录网关签发短时一次性 `directTicket`，客户端不能自行选择 | 否则直连等于绕过全部连接级防护 |
| D12 | 直连策略按区服/账号/风险档位/白名单组合，依据 RTT 阈值决定是否签发，而不是客户端自称延迟高 | 防止“降延迟”被滥用为“关防护” |
| D13 | 区服侧保留兜底防护（连接上限、未认证短超时、失败计数），直连不豁免 | 直连绕过了网关，区服是最后一道防线 |
| D14 | 高防/清洗只负责流量型与协议型攻击；应用层（慢连接、爆破、畸形包）由网关自身的连接级限流处理 | 带宽被打满时软件层无能为力 |
| D15 | 不期望高防 TCP 转发保留客户端源 IP；按 IP 的风控在网关处做，区服按票据与设备指纹判断 | 多数 TCP 高防回源后源 IP 变为回源地址 |
| D16 | 部署形态可切换：同一交付件同时支持**纯云**与**纯机房**，差异只允许出现在配置与边缘产品上 | 代码不得依赖云厂商专有能力、不得写死地址；迁移时不改代码。**是“同一套代码在两个环境正确运行”，不是运行中热切换**：切换形态意味着停机迁移（机器、IP、数据库） |
| D17 | 挑战只对 **L4** 档位玩家弹出；L5+ 走审核/封禁，不弹挑战 | 挑战是“证明你是人”的机会，不是惩罚；高风险号不该靠挑战洗白 |
| D18 | 挑战形式按场景分工：登录前用短信/邮箱验证码；游戏内用知识库问答 + 滑块/图形验证码；二次实名只在更高级别 | 每种形式的成本、体验、强度不同，按场景选最合适的 |
| D19 | 排队/延迟响应是必要手段（SLG 正常操作 1 秒内不会太多次） | 成本最低、对脚本最有效；作为挑战档的默认伴随动作，而不是唯一手段 |
| D20 | 挑战失败不封号，只升级处置；可给玩家少量补偿以保体验 | 避免误伤；补偿必须与服务端动作绑定，不能成为刷奖励的入口 |
| D21 | 挑战票据绑定 **设备 + 账号**（`deviceId + accountId`），一次性、短 TTL；同设备多号共享挑战额度 | 刷号核心是一台设备多号，只绑账号可被轮换绕过 |
| D22 | 挑战通过只给**短暂缓解**（如 1 小时内不再弹同类），不永久降档；缓解到期重新评估 | 防止“过一次就洗白” |
| D23 | 排队延迟带**抖动**、按指令类型分预算；挑战相关请求（弹出/提交答案）**绕过延迟**；延迟上限小于客户端超时并配合请求去重 | 固定延迟易被识别；延迟回包会造成“点了没反应”和重发 |
| D24 | 验证码只发往已绑定且已验证的联系方式；每账号每日上限、按 IP/设备限速、不回显是否绑定（防枚举与短信轰炸）；通道故障降级为延迟 + 图形验证 | 短信是付费动作，可被恶意触发 |
| D25 | **默认使用邮箱验证码（免费），短信可选但默认关闭**；通过奖励引导玩家自愿绑定邮箱/手机，不强制 | 成本可控，不牺牲体验 |
| D26 | 玩家只考虑境内，合规以 PIPL 为主（不做 GDPR 双轨） | 目前无海外玩家 |
| D27 | 审核台只显示“已实名/未实名”，不显示实名内容；敏感信息查看是独立动作并写审计 | 最小化数据暴露 |
| D28 | 账号-渠道多绑定用 `account2channel` 表；`account` 行上的渠道字段只作展示/兼容，不做鉴权 | 一个账号可绑多个渠道，权威数据只有一处 |
| D29 | AccountId 承载实名/封禁/支付/设备关联/会话；UserId 承载角色资产/邮件/战报/排行榜 | 封禁与风控必须覆盖账号全部角色 |
| D30 | UserId/AccountId 永不复用；删除留墓碑（`role_tombstone`） | 防流水、审计、风控历史串号 |
| D31 | 角色删除为“延迟删除 + 可撤销”，在排空（断连、刷库）之后执行，幂等状态机 | 可反悔、可审计、不误删 |
| D32 | 角色交易只做**归属转移**（`account2zone` + `userdata.AccountId`），用幂等状态机 + 托管支付，不迁移角色数据 | 跨库无法单事务，状态机可重放对账 |
| D33 | 角色交易纳入风控（关联、冷却、价格约束、手续费、全量审计） | 是羊号/洗钱经典通道 |
| D34 | 归属转移是**预留能力**：架构与状态机支持，但**暂不对用户开放**（无入口、无配置默认值） | 先要有删除/交易的安全基础，再开放 |
| D35 | 决策面**不直读分片库** `user_z*`；玩家价值属性走两层：A) 登录/心跳写脱敏属性到 Redis `risk:attr:{playerId}`；B) 充值/升级/VIP/角色删除转移等事件经 outbox 落到 `platform_gm.risk_player_attr`。分片库只被离线的属性采集链路接触，且不读 `IdCard` | 避免扇出爆炸、表结构耦合、与业务库抢 IO，并收敛 PII 暴露面 |
| D36 | 属性缺失按“未知”中性权重降级，不因查不到属性判高风险 | 防止采集延迟误伤人 |
| D37 | 游戏网关是**独立 Netty 进程**，与 `loginserver` 共用一套抽取出的编解码/会话 core 库；不复用 `engine` 的 actor 运行时，也不污染游戏内核 | 网关只需接入+转发+L7 策略，需独立扩容/灰度/回滚与崩溃隔离 |
| D38 | 网关**同时承载 TCP 与 UDP**：TCP 走登录/大厅/支付等可靠低频流量，UDP 走实时玩法；追求性能最优不分期 | 性能与效果优先 |
| D39 | 实时可靠层选 **KCP**，且 KCP 在**游戏逻辑侧**（`mainserver`），网关只做 UDP 无状态转发 + 按 `(IP,Port)` 一致性哈希的会话亲和；会话状态本地 + 快照 Redis，崩溃靠客户端快速重连兜底 | KCP 要与游戏帧节奏/业务优先级配合；网关保持无状态才能独立扩容灰度 |
| D40 | UDP 上线时高防必须额外开启反射放大防护（源端口限制、畸形包丢弃、DNS/NTP 类特征过滤） | UDP 更易被用于放大型 DDoS |
| D41 | 直连策略按“网关估算 RTT、差值 ≥ 40ms 且风险 L0/L1 才签发 30–60s 一次性绑定 IP+玩家+区服的 `directTicket`”，但**默认关闭**，需按区服/灰度显式开启；L2+ 永不给直连 | 直连只为省延迟，收益不明显就不开攻击面；先内白名单验证再放量 |
| D42 | `directTicket` 用 **Ed25519** 非对称签名：网关持私钥签发，`mainserver` 只持公钥验证；公钥双持（新旧各一把）实现平滑轮换，旧票过期（≤60s）后移除旧公钥 | 验证方不得具备签发能力；JDK 25/26 原生支持 EdDSA，无额外依赖 |
| D8 | 边缘代理形态待定；若自建 L4 代理，先给引擎补 PROXY protocol | 引擎当前无 PROXY 支持，代理终结会使源 IP 全部失真 |

## 4. 数据模型与键规范（草案）

统一实体类型：`a`=accountId、`d`=deviceId、`i`=ip、`u`=userId、`g`=zoneId/group。

```
# 信号计数（执行面写，决策面读）：窗口按分钟对齐，TTL 覆盖窗口 + 半衰期
rs:sig:{type}:{id}:{signal}:{windowStartMin}   -> 整数字符串（INCR + EXPIRE）

# 实体画像（决策面写，运维/执行面读）：RiskSnapshotCodec 风格的文本，SETEX
rs:prof:{type}:{id}                            -> "level=L3\nlastSeen=...\nsignals=..."

# 处置快照（决策面写，执行面轮询）：按分组
risk:snapshot:{group}                         -> RiskSnapshot 文本（v2）

# 封禁/拒绝登录（决策面或人工写，loginserver 读）
rs:deny:{type}:{id}                            -> "reason|untilMs|operator"，TTL = 截止时间

# 审核队列在 platform_gm.risk_review（MySQL），不在 Redis
```

信号最小集（全部为计数，不含业务内容，沿用 `RiskFacts` 的隐私口径）：

| 实体 | 信号 |
|---|---|
| `d` 设备 | 关联账号数、当日新建账号数、指纹字段缺失数 |
| `a` 账号 | 登录失败数、同设备切换账号数、实名失败数 |
| `i` IP | 并发连接数、登录尝试数、失败率、涉及账号数 |
| `u` 玩家 | 指令总数、限频数、门禁拒绝数、最小间隔、周期连击（已有 `RiskFacts`） |
| `g` 联盟/区服 | 同设备/同 IP 多号同联盟、资源集中度（复用 `AllianceLinkageAnalyzer`） |

## 5. 任务书

### P0 修复 `risk` 模块迁移中间态（阻塞项）

> **状态：✅ 已完成（2026-12-17 修复，2026-12-20 复核）**。包名已统一为 `com.zyd.game.risk`，
> `RiskWhitelist.entries()` 已补齐，`risk` 模块用例全绿；`archive/history/plan-status.md` §三.0 已关闭。

- **范围**：统一包名（以目录 `com.zyd.game.risk` 为准）；修正 `RiskSnapshotCodec` 与
  `RiskWhitelist` 的 API 不一致（按 `RiskWhitelist` 的实际能力二选一：补 `entries()` 或改 codec）。
  与并行工作的负责人协调，避免互相覆盖。
- **交付物**：可编译的 `risk` 模块；`archive/history/plan-status.md` §三.0 关闭。
- **验收**：`mvn -B -o -pl risk,mainserver -am test -Dtest='com/zyd/game/risk/**/*Test'` 通过；
  `mainserver` 全量测试恢复（基线以最近一次 0 失败结果为准）；`javadoc:javadoc` 与 `install` 通过。
- **依赖**：无。**风险**：与并行提交冲突；先拉最新再改。

### P1 统一实体画像与信号写入

- **范围**：
  - `risk` 模块新增只定义契约的端口（不引入 Redis 依赖）：
    ```java
    public interface RiskSignalWriter {
        void record(EntityType type, String id, String signal, long delta);
    }
    public interface RiskProfileReader {
        Optional<EntityProfile> profile(EntityType type, String id);
    }
    ```
  - `mainserver`、`loginserver` 各实现一个基于 `RedisNode` 的写入器（`incr` + `expire`）。
  - 键拼装集中在一处（仿 `misc` 的 `key` 包），禁止调用点手拼。
  - 写入失败只记 WARN 并计数，不影响主流程。
- **交付物**：`EntityType`、键规范类、写入器、`loginserver` 登录成功/失败、设备关联、
  `mainserver` 行为窗口的接入。
- **验收**：
  - 两个实例同时写同一实体，计数正确相加（Redis 集成用例）。
  - Redis 不可用时登录与游戏流程都不失败（fail-open 用例）。
  - 键带 TTL，过期后自动消失。
  - 定向用例 + 两模块全量测试 0 失败。
- **依赖**：P0。

### P2 快照 v2：多实体 + 分组 + 向后兼容

> **状态：✅ 已完成（2026-12-20）**。`EntityKey` + `RiskSnapshot.entityLevels` / `levelOf(type,id)`、
> 编解码 `entity=` 行（无实体行时输出与 v1 逐字节一致）、`RiskSnapshotPoller` 改为 `risk:snapshot:{group}`
> 分组键、`RiskRuntime.levelOf(String,String)`。用例：`RiskSnapshotCodecTest` 9 条、
> `RiskSnapshotPollerTest` 5 条、风控全量 94 条 0 失败。

- **范围**：
  - `RiskSnapshot` 增加 `Map<EntityKey, RiskLevel> entityLevels`（`EntityKey = type + id`），
    `levelOf(long userId)` 保持原语义。
  - 编码 v2：新增 `entity=<type>:<id>:<LEVEL>` 行；无实体行时输出 v1 兼容文本。
    解码同时接受 v1/v2。滚动发布期：旧进程只读 v1 行，新进程读全部。
  - `RiskSnapshotPoller` 支持分组键（构造参数），默认 `default`。
  - `RiskRuntime` 增加 `levelOf(EntityType, String)`，内部仍整体替换不可变快照。
- **验收**：编码往返（v1→v2→v1 兼容）；旧格式文本被新进程正确解码；分组隔离用例
  （A 组快照不影响 B 组）；`RiskRuntime` 并发读一致性用例；全量测试 0 失败。

### P3 决策面最小版（`gm` 后端）

> **状态：✅ 核心已收口（2026-12-20，补上快照下发）**。已有：`RiskDecisionJob` / 规则集
> （`RiskRule` + `RiskRuleSet`）/ 策略文件 `/ 冷却去重 / 审核队列与观察流水 / 实体来源。
> 本轮新增 `RiskSnapshotSink` 端口 + `RedisRiskSnapshotSink`（把本轮 L1..L4 结论投影成
> `risk:snapshot:{group}` 文本，玩家维度双写旧 `level=` 行，TTL 默认 300 秒），
> `RiskDecisionJob` 每轮结束发布一次，发布失败不影响已落库结论。
> 键名统一定义在 `risk/.../RiskSnapshotKeys.java`（决策面与执行面共用一份）。
> 用例：GM 风控 106 条（7 条跳过 = 未传真库配置）、`risk` 143 条、mainserver 风控 94 条，均 0 失败。

- **范围**：
  - `com.zyd.game.gm.risk`：`RiskDecisionJob`（周期 10~30 秒，可配）、规则表加载
    （沿用 `RiskScoringRules` 的“规则 + 阈值”形态）、`RiskSnapshotPublisher`、审计。
  - 输入是 P1 的信号键；输出是 P2 的快照、`rs:deny:*`、`platform_gm.risk_review`。
  - 规则配置放 `platform_gm`（gm 自己的库），支持按分组配置，供灰度。
  - 只写“建议”，L4~L6 的产生必须留下规则命中证据。
- **验收**：
  - 给定构造的信号，输出的档位/禁用模块可逐条断言（纯函数规则用例）。
  - 决策面停止运行 10 分钟，执行面行为不劣化（旧快照继续生效）。
  - 规则更新后一个周期内生效。
  - 审计行包含：实体、规则、输入信号、输出处置、操作者（人工时）。
- **依赖**：P1、P2。

### P4 执行面闭环

- **状态**：🚧 代码主体已完成（2026-12-21）；真实 Redis + 两进程 E2E 待做。
- **已完成**：
  - `mainserver`：`RiskGuard` 由 `RiskSignalExtension` 装到 `ExtensionManager.setRequestGuard`
    （分类表从已注册监听器扫描，经 `CmdRequestDispatcher.listenerInstances`）；
    `RiskRefreshJob` + `RiskSnapshotPoller` 轮询 `risk:snapshot:{group}`；
    `RiskKickJob` 周期性把在线且 L6 / `rs:deny:u:*` 的玩家经 `UserCallDispatcher.kickOut` 踢下线；
    `AbstractLoginRegistrar.validateLogin` 增加 `RiskLoginGate`（`u`/`i` 拒绝镜像 + L6，
    Redis 故障放行并记 WARN，网关已严格准入）。
  - `loginserver`：`LoginAdmission` 读快照与 `rs:deny:{a,i}`，L4/L5 → 人机校验、L6/镜像 → 403、
    读失败 → 要求校验（不放行无验证的新会话）；`LoginController` 接入并记 `login.admission` 审计；
    `login.risk.snapshot-group` 配置。
  - `risk`：新增 `RiskDenyKeys`（`rs:deny:<type>:<id>` 的唯一来源，GM 写、登录服/游戏服读）。
  - `gm`：审核台页面与解封/白名单操作（P3 已交付，均写 `risk_action` 审计）。
- **范围**：
  - `mainserver`：L3 功能门禁（已有 `Feature`）、L6 会话踢人（复用 `UserCallDispatcher.kickOut`
    与 `peer` 踢人操作）；连接建立/登录时检查 `rs:deny:*`。
  - `loginserver`：登录准入读一次快照与 `rs:deny:*`（短超时；超时按“提高验证等级”而不是放行）；
    L4 先实现为“要求实名/二次验证”的接口占位 + 明确错误码；L5 进审核队列。
  - `gm`：审核队列页面（复用 `gm-web` 结构）与解封/白名单操作，全部写审计。
- **验收**：
  - 被 L6 的账号：下一次登录被拒，在线会话被踢；解封后恢复（真实 Redis + 两进程 E2E）。
  - 本地评分仍无法产生 L4+（守卫用例，1:1 注入验证）。
  - Redis 故障时：游戏可玩、登录降级不放行“无验证”的新账号。
- **依赖**：P3。

### P5 灰度（完成）

- **状态**：2026-12-22 完成。`loginserver` 新增 `CanaryRouter`（账号+版本稳定哈希 / 版本白名单 → 灰度组；区服 `canary:<组>` 标签控制可见性；`enabled=false` 或百分比归零即回滚），`/login/zones` 按组过滤并回显 `canaryGroup`，`/login/choose` 拒绝直接选被隐藏的区服（403 `ZONE_CANARY_HIDDEN`），资源库 `zoneconfig.Tags` 已读进目录；`LoginAdmission.evaluate(ip, account, group)` 按组读 `risk:snapshot:{group}`（`snapshotGroupOf` 可让多组共用规则）。
- **看板按组统计**：GM 全链路透传 `RiskGroup`：`risk_review` / `risk_action` / `risk_appeal` / `risk_login_deny` 四表加 `RiskGroup` 列（幂等迁移 `db/history/2026-12-21/20-risk-group-stats.sql`，旧行归 `default`）；决策面以自己的 `snapshotGroup` 打标，人工处置 / 申诉接口可带 `group`；`GET /api/gm/risk/stats` 的 `groups` 段按组返回拒绝数（DENY_LOGIN+BAN）、申诉数、误伤数（ACCEPTED）、线索数；gm-web 风控页展示分组输入框、申诉分组列与按组统计卡片。
- **验收现状**：同账号在两组看到不同区服、`100%→0%` 回滚、组间快照隔离都有用例；看板按组统计有服务层 + 决策面透传 + JDBC 真库用例覆盖。
- **范围**：
  - 区服分流：`loginserver` 的 `/login/zones`、`/login/choose` 按 `clientVersion`、
    账号哈希百分比、区服标签返回不同 `hostPort`（`ChooseZoneResult` 已携带 `hostPort`）。
  - 规则灰度：P3 的按分组规则 + P2 的分组快照键；分组从区服/节点配置读取。
  - 功能灰度：`Feature` + `RiskWhitelist`（已支持环境维度）。
  - 指标：按分组区分。
- **验收**：
  - 同一账号在灰度组和默认组拿到不同区服地址，且可回滚（改配置即恢复）。
  - 灰度组规则不影响默认组（快照隔离用例）。
  - 看板能看到每组的拒绝数、误伤申诉数。
- **依赖**：P2、P3。

### P6 边缘形态与游戏网关（决策已定，实施待排期）

- **决策**（见 §3 的 D9–D15）：
  - 边缘统一为“高防 IP/清洗 → 游戏网关 → 内网区服”；云上与机房只换边缘产品。
  - 游戏网关与 `loginserver` **不合并进程**，重叠能力抽成共享内核。
  - 默认经网关连接；直连是受控放行，必须持有登录网关签发的短时一次性 `directTicket`。
- **范围**：
  - 共享内核模块：票据格式与校验、限流维度与共享计数、设备指纹、审计字段。
  - 游戏网关进程：连接准入、TLS、挑战、按票据路由、转发；连接级限流与黑名单。
  - `ChooseZoneResult` 扩展连接模式（`GATEWAY` / `DIRECT` / `GATEWAY_WITH_DIRECT_FALLBACK`）与
    `directTicket`；`mainserver` 登录入口校验票据并一次性消费（Redis `compareAndSet`）。
  - 区服侧兜底：收紧 `tcpMaxConnLimitPerIP` / `tcpTotalMaxConnLimit` / `validateTimeoutMS`，
    按 IP 的失败计数。
  - 边缘：云上用云高防/清洗；机房买高防 IP 或清洗服务，回源指向网关，源站只开高防回源网段。
- **参考数值**：当前 `mainserver/src/main/resources/mainserver-config/engine.yaml` 为
  `tcpTotalMaxConnLimit: 10000`、`tcpMaxConnLimitPerIP: 1000`、`validateTimeoutMS: 60000`；
  公网部署应按下线与压测结果显著收紧。
- **验收**：
  - 公网扫描只见高防 IP；源站 IP 不可达。
  - 无 `directTicket` 时直连端口拒绝（反向用例）。
  - `directTicket` 过期、换 IP、换区服、重复使用均被拒。
  - 网关故障时，已允许直连的区服可按策略重连；回归路径不劣化。
  - 两条路径分别有连接数、登录成功率、P99 延迟指标。
  - 高防清洗阈值在压测流量下不误清洗、在模拟攻击下能清洗。
- **状态**：**决策已记录，不排入本期**；实施取决于生产形态确定与 P1–P5 进展。

## 6. 测试策略

- 纯函数优先：规则、编码、键拼装、画像衰减全部可脱离 Redis 断言。
- Redis 集成用例：沿用仓库现有“缺省跳过”的真实库用例习惯，必须至少在一个真实实例上跑过一次并留档。
- 故障注入：Redis 断开、决策面停摆、快照损坏（保留旧值）。
- 守卫用例：本地评分 ≤ L3；热路径无 Redis 调用（可用注入计数断言）。

## 7. 不变量与禁止事项

1. 不得在指令热路径上同步访问 Redis 或决策面。
2. 不得在调用点绕过 `RedisNode` 自己借连接；需要新命令（如 `EVAL`）时先扩展接口（它的类注释已明确要求）。
3. 不得用 `synchronized`（仓库约定）；用显式锁或不可变快照。
4. 不得让风控故障阻断游戏流程；入口级失败策略按 D6 分级。
5. 设备/IP 证据只能提高验证等级，不能单独构成永久封禁（D7）。
6. 所有人工处置必须写审计，包含操作者与依据。

## 8. 里程碑与顺序

| 里程碑 | 任务 | 完成判据 |
|---|---|---|
| M0 | P0 | `risk` 恢复，`mainserver -am` 全量绿 |
| M1 | P1 + P2 | 信号可写入、快照 v2 可分组，全量绿 |
| M2 | P3 | 决策面可产出可断言的处置 |
| M3 | P4 | 封禁/审核闭环真实环境 E2E |
| M4 | P5 | 灰度可分流、可回滚、可观测 |
| 以后 | P6 | 基础设施确定后再立项 |

## 9. 开放问题

**已决策（见 §3）**：边缘分层与部署兼容（D9）、网关与登录服的关系（D10）、默认网关 + 受控直连（D11）、
直连策略（D12）、区服兜底（D13）、防护分工（D14）、高防源 IP（D15）。

**仍未决策**：

| # | 问题 | 影响 | 谁来定 |
|---|---|---|---|
| 1 | 边缘产品的具体选型（哪家高防 / 清洗） | 只影响采购与配置，不影响代码（D9、D16） | 你 / 基础设施 |
| 2 | 挑战的配置细节（验证码供应商、问答库内容、延迟参数数值） | 具体实现参数 | 产品 + 技术 |
| 3 | 审核队列留存期限、隐私合规（身份证等不进风控日志） | 表结构与脱敏 | ✅ 已定（D26、D27） |
| 4 | 决策面是否需要读玩家分片库（角色等级、充值等） | 若需要必须走 `server-rpc` | ✅ 已定（D35、D36：不直读，走 Redis 属性 + 事件落 `risk_player_attr`） |
| 5 | 游戏网关的实现形态：复用 `engine` 还是独立的 Netty 进程 | 工作量与可维护性 | ✅ 已定（D37：独立 Netty 进程 + 共享编解码 core 库） |
| 6 | 网关是否承载 UDP/KCP（会话亲和、丢包对体验的影响） | 协议覆盖范围 | ✅ 已定（D38–D40：TCP+UDP 同网关，KCP 在逻辑侧，网关做粘性转发） |
| 7 | 直连的 RTT 阈值与默认开关（按区服/玩法） | 体验与安全权衡 | ✅ 已定（D41：网关估算 ≥40ms 且 L0/L1 才签发，默认关闭） |
| 8 | `directTicket` 的签名方式（HMAC 本地密钥 vs 非对称）与密钥轮换 | 安全与运维 | ✅ 已定（D42：Ed25519，公钥双持轮换） |

## 10. 变更记录

| 日期 | 变更 |
|---|---|
| 2026-12-17 | 初稿：确定 P0–P6 任务与验收判据 |
| 2026-12-17 | 追加 D9–D15：高防/清洗 → 游戏网关 → 区服；网关与登录服不合并、抽共享内核；默认网关 + 受控直连 `directTicket`；P6 改为“决策已定，实施待排期” |
| 2026-12-18 | 追加 D26–D42：境内合规、审核台不展示实名内容、`account2channel` 多绑定、Account/User 职责边界与 ID 不复用、延迟可撤销删角、归属转移（预留不开放）、决策面不直读分片库（Redis 属性 + outbox 事件）、独立 Netty 网关、TCP+UDP 同网关、KCP 在逻辑侧、UDP 反射放大防护、直连阈值 40ms 且默认关闭、Ed25519 票签名 |
| 2026-12-20 | P0 复核关闭；P2 完成：快照 v2（`EntityKey`、`entity=` 行、v1 双向兼容）、分组键 `risk:snapshot:{group}`、`RiskRuntime` 实体档位读取；风控全量 94 条 0 失败 |
| 2026-12-20 | P3 收口：新增 `RiskSnapshotSink` / `RedisRiskSnapshotSink`（决策面结论投影为分组快照，只发 L1..L4，TTL 300s），`RiskDecisionJob` 每轮发布；键名抽到 `RiskSnapshotKeys` 由决策面与执行面共用；`gm.risk.decision-plane.snapshot-group` 可配。GM 风控 106 条、`risk` 143 条、mainserver 风控 94 条全绿 |
| 2026-12-21 | P4 代码主体：`mainserver` 装上 `RiskGuard`（请求守卫）、快照轮询、`RiskKickJob` 封禁踢人、登录准入 `RiskLoginGate`；`loginserver` 新增 `LoginAdmission`（L4/L5 挑战、L6/镜像 403、读失败要求校验）；`risk` 新增 `RiskDenyKeys` 统一 `rs:deny:*` 键；`CmdRequestDispatcher.listenerInstances` 只读入口 |
| 2026-12-21 | P5 代码主体：`loginserver` 新增 `CanaryRouter`（账号+版本稳定哈希分组，区服 `canary:<组>` 标签可见性），`/zones` 按组过滤并回显 `canaryGroup`、`/choose` 拒绝隐藏区服；`LoginAdmission` 支持按组读快照；资源库 `zoneconfig.Tags` 已读取；`login.canary.*` 配置化（默认关闭）。看板按组统计待补（GM 表无 group 列），当前按组观测走审计日志 |
| 2026-12-22 | P5 收口：GM 全链路 `RiskGroup`——四张风控表加 `RiskGroup` 列（幂等迁移 `db/history/2026-12-21/20-risk-group-stats.sql`），决策面 / 人工处置 / 申诉均打标，`GET /api/gm/risk/stats` 返回 `groups` 按组拒绝数/申诉数/误伤数/线索数，gm-web 展示分组与按组统计；新增 `RiskGroupTest` / `RiskDecisionServiceGroupTest` / 服务层按组统计用例 |
