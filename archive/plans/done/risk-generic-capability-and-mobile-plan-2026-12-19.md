# 风控通用化与手机端适配（设计）

> **状态**：已实施（2026-12-20，迁移步骤 1–6 全部完成；§10 的开放问题不影响实施）。
> **部署形态（已确认）**：每款游戏一套部署（`per_game`）。demo 里为了省事把几款游戏放在同一个平台里，
> 实施时把它们视为**一款游戏**处理，不需要 `gameId` 列或租户隔离。
> **手机端（已确认）**：H5 与原生 App 都要覆盖。
> **配套**：`risk-unified-entry-plan-2026-12-17.md`（统一入口与键规范）、
> `anti-bot-account-farming-plan.md` / `anti-bot-implementation-checklist.md`（防刷号总方案与实现清单）。

## 0. 一页摘要

现有风控核心（`risk` 模块）已经与具体游戏无关：它是纯计算，输入是抽象结构
（`RiskFacts`、`RiskEntitySignal`、`RiskEvidence`），输出是档位与建议动作。
**通用化不是重写，而是把「游戏相关」的部分全部收敛到边界上**：

| 边界 | 现状 | 目标 |
|---|---|---|
| 信号产生 | 游戏服的 `RiskScoringJob` 直接读本游戏的聚合事实 | 游戏通过 `RiskFactSink` 提交标准信号；标准信号集之外的用 `ext:<名字>` 扩展 |
| 规则与阈值 | 全局默认值 | 每款游戏一份配置（`risk-policy`），规则阈值、信任策略、手机端参数都在里面 |
| 动作执行 | 只有建议（`OBSERVE/RESTRICT/…`） | `RiskActionHandler` 端口，游戏注册自己的执行端（踢下线、弹验证、禁交易…） |
| 证据来源 | 单一实体列表 | 可插拔的 `EntitySource`（在线表、设备档案、登录失败表…） |
| 手机端 | 指纹只有 UA/屏幕/时区等 | 分 H5 / 原生两档能力，参数按机型与网络配置 |

**不变量**：决策面永不自动产出 L6（封禁）；所有阈值按「单款游戏」配置；客户端上报的任何字段
都不参与安全决策，只用于判断数据是否值得分析。

## 1. 现状盘点（什么已经通用，什么还没有）

### 1.1 已经通用的

- `risk` 模块：`RiskLevel`、`CommandThrottle`、`RiskScoringRules`、`ProofOfWork`、
  `RiskEntitySignal`（编解码）、`RiskSignalReader/Writer`（端口）、`ClientReportValidator`、
  `AccountTrustPolicy`、`AllianceLinkageAnalyzer`、`ResourceFlowGraphAnalyzer` 等。
- GM 决策面：`RiskDecisionRules`（纯函数、阈值来自构造参数）、`RiskDecisionPlanner`、
  `RiskDecisionService`、`DecisionCooldown`。
- 实体维度固定为四类：`a` 账号 / `d` 设备 / `i` IP / `u` 玩家（统一入口计划里另有 `g` 联盟/区服）。

### 1.2 还不通用的

| 问题 | 位置 | 影响 |
|---|---|---|
| Redis 键没有产品命名空间 | `RiskEntitySignal.key` = `rs:sig:<type>:<id>` | 同一 Redis 实例上的两款游戏会互相覆盖（per_game 部署下仍需前缀，因为常共用一个 Redis）→ 已改为 `rs:<product>:sig:...` |
| 阈值只能写死在代码 | `RiskDecisionRules.Thresholds.DEFAULT`、`GmRiskProperties.DecisionPlane` | 每款游戏玩法不同，同一阈值必然误判 |
| 动作只有建议 | `RiskActionType` 枚举 | 游戏无法接入「自己的」处置（禁交易、禁联盟、弹验证） |
| 信号字段绑本游戏 | `RiskEntitySignal` 的限频/门禁/连击等 | 别的游戏没有这些概念时键值是 0，尚可用；但有新特征时没有位置放 |
| 实体来源只有一个内存索引 | `RecentEntityIndex` | 别的游戏可能从在线表、登录失败表、设备档案导出 |
| 手机端参数固定 | `ClientReportValidator` 默认 5 分钟 | 移动端时钟漂移更大，PoW 难度与机型相关 |
| GM 审核表没有「游戏」列 | `risk_review` 等五表 | per_game 部署下不需要；只有共享 GM 时才需要（本次不做） |

## 2. 设计决定

| 编号 | 决定 | 理由 |
|---|---|---|
| G1 | 每款游戏一套部署，不做租户列 | 已确认的部署形态；省掉所有跨租户的过滤条件与权限 |
| G2 | Redis 键带**产品前缀**（默认取应用名，如 `rs:` → `rs:<product>:`） | per_game 部署也一样：多款游戏常共用一个 Redis 实例（demo 就是这样），前缀是唯一的隔离手段 |
| G3 | 规则与阈值按游戏配置，代码只提供默认值 | 玩法不同，阈值必须可调；默认值只用于「没有配置」的本地开发 |
| G4 | 标准信号集 + `ext:<名字>` 扩展 | 决策面只认识标准集（可跨游戏复用规则），扩展信号只进证据摘要，不参与默认规则 |
| G5 | 动作执行是端口（`RiskActionHandler`），游戏注册实现 | 决策面只决定「该做什么」，怎么做是游戏的业务 |
| G6 | 客户端上报一律「不可信输入」，只用于分析价值判断 | 已有 `ClientReportValidator` 的口径；手机端只是更大的偏差 |
| G7 | 手机端分两档能力：H5（浏览器可得）与原生（平台证明） | 两档能拿到的字段不同，混淆会让「设备 id」的含义漂移 |
| G8 | 移动端 PoW 难度按机型档位与网络给，且必须可后台计算 | 低端机 20 bit 要几十秒；占用 UI 线程等于把玩家卡死 |
| G9 | 移动端上报幂等、可批量、可离线缓存重发 | 移动网络断线是常态，丢一条埋点不能影响登录 |
| G10 | 不依赖 Cookie，令牌走请求头，载荷尽量小 | 移动网络与 WebView 的 Cookie 行为不一致；流量敏感 |

## 3. 分层结构（通用内核 + 游戏适配层）

```
┌────────────────────────────────────────────────────────────┐
│ 游戏适配层（每款游戏一份，薄）                               │
│  - risk-policy：阈值、信任策略、手机端参数、动作映射          │
│  - RiskActionHandler 实现：踢下线 / 弹验证 / 禁交易 / 禁联盟  │
│  - EntitySource 实现：在线表、登录失败表、设备档案…           │
│  - 信号提交：RiskFactSink.submit(标准信号或 ext: 信号)        │
└──────────────────────────▲─────────────────────────────────┘
                           │ 只用 risk 模块的契约
┌──────────────────────────┴─────────────────────────────────┐
│ 通用内核（risk 模块 + GM 决策面，所有游戏共用）               │
│  - 信号编解码、键规范、评分规则、PoW、客户端校验              │
│  - 决策面：证据 → 规则 → 效果规划 → 执行端口                  │
└────────────────────────────────────────────────────────────┘
```

**判断标准**：如果一段代码提到某个游戏的具体玩法、指令名或奖励，它就在适配层；
如果它只处理「计数、间隔、档位、阈值」，它就在内核。

## 4. 信号模型与命名空间

### 4.1 键规范

沿用统一入口计划的思路，但**按本仓库实际实现**（覆盖写）对齐：

```
rs:<product>:sig:<type>:<id>   -> "accounts=.. loginFail=.. throttled=.. gateRejected=.. maxRepeat=.. minInterval=.. trust=.. ext.<name>=.."
```

- `<product>`：产品短名（默认取 GM 配置的 `gm.risk.product`，缺省 `default`）；只允许 `[a-z0-9-]{1,16}`。
- 覆盖写 + TTL：衰减交给上游的窗口，键只传输最新窗口（与 `RiskEntitySignal` 的现有语义一致）。
- 统一入口计划 §4 里的 `:{signal}:{windowStartMin}` 累加式键是草案，**本设计以覆盖写为准**；
  若将来需要保留历史窗口，由写入方另写一份到 `rs:<product>:hist:` 前缀，而不是改主键语义。

### 4.2 标准信号集

| 字段 | 含义 | 适用实体 |
|---|---|---|
| `accounts` | 关联账号数 | `d`、`i` |
| `loginFail` | 登录失败数 | `a`、`i` |
| `throttled` | 被限频次数 | `u`、`a` |
| `gateRejected` | 门禁拒绝次数 | `u` |
| `maxRepeat` | 周期连击 | `u` |
| `minInterval` | 最小指令间隔（毫秒，无样本 -1） | `u` |
| `trust` | 信任档位（BASIC / TRUSTED） | 所有 |

- 新游戏的映射示例（不需要改内核）：塔防游戏「同秒操作数」→ `maxRepeat`；
  卡牌游戏「抽卡间隔」→ `minInterval`；MMO「交易次数」→ `ext:trade`。
- `ext:<名字>` 的约束：名字 `[a-z0-9_]{1,24}`，值是非负整数；只进证据摘要与 GM 详情，不参与默认规则。
  要让它参与规则，游戏在自己的适配层里写规则（下一节）。

### 4.3 为什么不是全部自定义

如果每款游戏都自定义字段，GM 的审核页面与通用规则（同设备多号、撞库、脚本连击）就无法复用。
标准集是「跨游戏有意义」的最小集合；`ext:` 是逃生舱，不是主路径。

### 4.4 实时与历史的兼顾方案（推荐）

两种存储各有短板：覆盖写省内存、可修正，但单写者会互相覆盖且没有历史；
累加式保留历史、天然多写者安全，但键数膨胀、无法撤回。兼顾的办法是**按用途分层**，
而不是在一个键上同时做到两件事。

**1）实时层：按来源分键，读时合并**

```
rs:<product>:sig:<type>:<id>:<src>   -> "window=<windowStartMs> accounts=.. throttled=.. minInterval=.. trust=.."
```

- `<src>` 是写入方短名（如 `gs` 游戏服、`ls` 登录服、`gm` 决策面回写），每个写入方只写自己的键，
  **不会互相覆盖**。
- 值里带 `window`（上游计数窗口的起点）。读取方按字段合并，并**丢弃窗口更旧的键**：
  迟到的写入不会覆盖更新的证据。
- 合并规则（`RiskEntitySignal.merge`，纯函数）：
  - 计数（`accounts`、`loginFail`、`throttled`、`gateRejected`、`maxRepeat`、`ext:*`）：取**最大值**
    （窗口内计数是单调的，最大值对迟到写入安全）。
  - `minInterval`：取**最小值**（有样本优先于 -1）。
  - `trust`：取**最强档位**（TRUSTED > BASIC）。
- 解码是**严格**的：键必须带来源段，值必须恰好包含全部已知字段；缺字段、多字段、
  重复字段、值非整数都视为损坏（读取方跳过并计数）。平台尚未上线，没有旧格式兼容——
  宁可响亮失败，也不要让版本不一致的写入方静默读成 0。

**2）历史层：不新增 Redis 结构，用已经在写的明细表**

- `user_z*.risk_signal_log`（APPEND_ONLY，已有）记录每一条事实：`ServerTsMs`、`Cmd`、
  `IntervalMs`、`ResultCode`。趋势、「持续 10 分钟机械化」、事后复盘都从它聚合，
  而不是在 Redis 里再存一份窗口历史。
- 离线聚合的结果（分布、团伙清单）写回 GM 的看板或 `risk_review`，不写回实时键。
- 只有需要「近期历史」且不能等离线时，才写 `rs:<product>:hist:` 前缀，并且**只对被标记的实体写**
  （采样），避免键数随全体实体线性增长。

**3）短窗口的可选加速**

如果规则需要「最近 10 分钟的每窗口计数」，可以在实时层之外加一个有界环形结构：

```
rs:<product>:win:<type>:<id>   -> 最近 N 个窗口的紧凑文本（写入方追加、裁剪到 N）
```

它在同一个键里保留有限历史（N 默认 10），键数仍是「每实体一个」。
这是可选项：先不上，等有规则真的需要时再加。

**分工总结**

| 问题 | 用哪层 |
|---|---|
| 现在该给什么档位 | 实时层（合并后的证据） |
| 这个号过去一周是否持续机械化 | 历史层（明细表聚合） |
| 两个进程同时写同一实体 | 实时层按来源分键 |
| 误报后要立刻消退 | 实时层覆盖写（上游窗口重算） |
| 需要窗口内趋势 | 可选加速层或历史层 |

## 5. 规则扩展

### 5.1 配置

```
gm.risk:
  product: mygame            # 键前缀
  policy:
    file: conf/risk-policy.yml   # 每款游戏一份；缺省用内置默认
```

`risk-policy.yml`（内容由 `RiskPolicyCodec` 解析，纯文本、可热更新）：

```yaml
thresholds:
  accountsForL5: 10
  loginFailuresForL4: 20
  throttleHitsForL4: 50
  gateRejectsForL4: 20
  maxRepeatForL5: 12
  minIntervalMsForL4: 20
trust:
  trustedRequiresRealName: true
  trustedMinConsecutiveDays: 7
mobile:
  maxClockSkewMs: 600000          # 手机默认 10 分钟（桌面 5 分钟）
  powDifficultyByClass:          # 机型档位 → 难度比特
    low: 16
    mid: 18
    high: 20
  reportBatchSize: 20
  reportRetrySeconds: [5, 30, 120]
```

### 5.2 游戏自定义规则（适配层）

规则接口保持纯函数：

```java
public interface RiskRule {
    String name();                         // 进证据摘要
    RiskLevel evaluate(RiskEvidence evidence, RiskPolicy policy);
}
```

- 内核自带默认规则集（现有的 `RiskDecisionRules` 就是其中一条）。
- 游戏在适配层注册额外规则；最终档位 = 所有规则的最大值（L0..L5，永不 L6）。
- 规则不能读数据库、不能发网络请求：需要外部状态时先由 `EntitySource` 取成证据。

## 6. 动作执行端口

```java
public interface RiskActionHandler {
    /** 支持的动作（由策略决定何时触发）。 */
    Set<RiskActionType> supports();

    /** 执行；返回是否生效（未生效要写明原因，进审计）。 */
    ActionResult apply(RiskActionRequest request);
}
```

- 决策面仍然只写 `risk_action` 流水与审核线索；执行端是**额外的**副作用，
  失败不回滚流水（流水是「决定」，执行是「结果」，分开记录才能追责）。
- 默认实现：`RiskActionHandler.NONE`（只记流水）。
- 游戏实现示例：`KickSessionHandler`（按玩家踢下线）、`ChallengeHandler`（下发验证弹窗）、
  `TradeRestrictHandler`（禁交易 24 小时）。
- 顺序：先落流水 → 再执行 → 执行结果补一行 `RiskActionRecord`（`operator=system`，
  带 `result=succeeded/notSupported/failed:<reason>`）。

## 7. 手机端

### 7.1 H5 与原生能拿到什么

| 能力 | H5 | 原生 App |
|---|---|---|
| UA、屏幕、时区、语言、Canvas hash | 有 | 有 |
| 持久安装标识 | LocalStorage（可被清） | 系统提供的标识（Android `IdUtils`、iOS `identifierForVendor`，都可被重装/抹掉） |
| 平台完整性证明 | 无 | Android Play Integrity、iOS DeviceCheck / App Attest |
| 后台计算 | Web Worker / WASM | 独立线程 / 原生 |
| 离线缓存 | IndexedDB（可能被清理） | 文件 / 数据库（更可靠） |

**结论**：H5 的设备 id 只能当「提高刷号成本」的弱标识；原生的平台证明才能给出「这是一台真设备」的强证据。
`RiskEvidence` 里的 `trust` 档位应考虑这一点：有平台证明的设备可以进 `TRUSTED` 评估，H5 默认不进。

### 7.2 PoW 在手机上的约束

- **难度按档次**：低端机 16 bit（毫秒级～秒级）、中端 18、高端 20；由服务端根据挑战请求里的
  机型提示（H5：UA + 硬件并发数；原生：系统给的机型档）决定，客户端不能自选难度。
- **不能占用 UI 线程**：H5 用 Web Worker，原生用后台线程；计算期间显示进度，允许取消。
- **令牌可重试**：挑战令牌绑定客户端地址（现有 `ChallengeService`），断网重连后同一个 nonce
  可以继续提交；过期则重新申请，不要求玩家从头解。
- **失败不计入登录失败**：PoW 失败是「太慢/被取消」，不是「口令错误」，避免手机卡一下就被锁定。
- **默认关闭**：与现有 `login.challenge.*` 一致，客户端支持后再打开。

### 7.3 上报（埋点）

- **幂等**：每条带客户端生成的 `reportId`，服务端按 `reportId` 去重（窗口 10 分钟）。
- **批量**：`reportBatchSize`（默认 20）条一次，压缩后发送。
- **离线重发**：失败按指数退避（5s / 30s / 120s），进入本地队列；队列上限 500 条，满了丢最旧的。
- **不阻塞游戏**：上报在后台线程，失败只计数，不影响登录或对局。
- **客户端时间戳**：`clientTs` 必填，由 `ClientReportValidator` 校验（手机默认 10 分钟偏差）；
  超限的数据丢弃并计数，**绝不**用客户端时间做服务端决策。

### 7.4 流量与电量

- 载荷用紧凑文本（现有 `key=value` 风格）或 protobuf，单条 < 200 字节。
- 不轮询：上报只在有数据时发送。
- 服务端下发的是短令牌（几十字节）而不是 JSON 大对象。

## 8. 迁移步骤（每步独立可回滚）

1. **键前缀**：`RiskEntitySignal.key` 增加产品前缀（默认 `default`），读写两端同时改；
   旧键在同一 TTL 内自然过期，不需要迁移脚本。
2. **配置**：引入 `risk-policy.yml` 与 `RiskPolicyCodec`；不配时行为与现在完全相同。
3. **动作端口**：`RiskActionHandler` + 默认 `NONE`；决策面执行后补记结果行。
4. **规则扩展**：`RiskRule` 接口，默认规则集 = 现有规则。
5. **实体来源**：`EntitySource` 变成可注册的多个实现（现有内存索引是一种）。
6. **手机端**：`ClientReportValidator` 的偏差参数化（已参数化）；PoW 难度按档次；
   上报幂等/批量/重发由客户端 SDK 负责，服务端只加去重。

每一步的验收都是：旧行为不变（全量用例绿）+ 新能力有独立用例。

## 9. 不变量与禁止事项

- 决策面永不自动产出 L6（封禁）；封禁只能由人处理线索后决定。
- 阈值只按单款游戏配置，不跨游戏共享。
- 客户端字段（`clientTs`、`payloadHash`、指纹、机型）一律不可信，不参与安全决策。
- 动作执行失败不回滚流水，但必须留下结果记录。
- H5 的设备 id 不得当作强身份；只有平台证明才能提高信任档位。
- PoW 不得在 UI 线程计算，不得因失败锁定账号。
- `risk` 模块保持纯计算：无 IO、无存储、无引擎依赖、无单例。

## 10. 开放问题

| # | 问题 | 影响 | 谁来定 |
|---|---|---|---|
| 1 | 产品前缀用应用名还是运营配置 | 只影响键名 | 实施时定 |
| 2 | 原生平台证明如何接（Play Integrity / App Attest 的服务端校验依赖 Google/Apple 的服务） | 需要联网校验与密钥管理 | 有原生客户端后 |
| 3 | `risk-policy.yml` 还是放进 `config-tables` 发布 | 后者有版本与回滚，前者更简单 | 与配置表负责人 |
| 4 | 动作执行端要不要同步等待结果 | 同步简单但会拖慢决策轮；异步需要结果表 | 实施时按首个接入方定 |
| 5 | H5 是否有 Worker / WASM 的最低要求 | 决定 PoW 的低端机下限 | 客户端负责人 |

## 11. 变更记录

| 日期 | 变更 |
|---|---|
| 2026-12-19 | 初稿：确认 per_game 部署、H5 + 原生；给出信号命名空间、按游戏配置、规则与动作端口、手机端约束与迁移步骤 |
| 2026-12-19 | 追加 §4.4：实时层按来源分键 + 读时合并（多写者安全、迟到写入不覆盖新证据），历史层复用 `risk_signal_log` 明细表，短窗口加速层作为可选项 |
| 2026-12-19 | 实施 §4.4 的实时层：`RiskEntitySignal` 带来源段与 `window` 字段并新增 `merge`；游戏服以 `gs`、登录服以 `ls` 写入；GM 读取端按来源读取并合并 |
| 2026-12-19 | 去掉旧格式兼容（未上线）：键必须带来源段，值严格解码（缺/多/重复字段与非整数值一律判为损坏）；写入方由游戏服 `gs` 与登录服 `ls` 各自分键写入 |
| 2026-12-19 | 迁移步骤 1：键加产品前缀 `rs:<product>:sig:<type>:<id>:<src>`。GM 用 `gm.risk.product` 读，登录服用 `login.product` 写，游戏服用运营参数 `risksignal.product` 写；未配置一律 `default`。三端必须一致，否则读不到（不兼容旧键，未上线无需迁移） |
| 2026-12-19 | 迁移步骤 2：`RiskPolicy` + `RiskPolicyCodec`（`risk` 模块，无第三方依赖的行式 YAML 子集）。GM 通过 `gm.risk.policy-file`（`GM_RISK_POLICY_FILE`）读取每款游戏一份的 `risk-policy.yml`，缺省/文件不存在时用内置默认阈值；文件非法则启动失败 |
| 2026-12-19 | 迁移步骤 3：动作执行端口 `RiskActionHandler`（`gm`，与 `RiskActionType` 同包）+ `RiskActionRequest` / `ActionResult`。决策面顺序：先落流水 → 再执行 → 结果补一行 `RiskActionRecord`（`operator=system`，`result=succeeded/notSupported/failed:<reason>`）；执行失败不回滚决定。默认 `RiskActionHandler.NONE`（只记流水），部署通过 Bean 接入 |
| 2026-12-20 | 迁移步骤 4：规则扩展 `RiskRule`（`name` + `evaluate(evidence, policy)`，纯函数）+ `RiskRuleSet`（内核默认 `evidence-thresholds` / `no-auto-ban`，部署方按名注册或覆盖，最终档位取最大值，永不 L6）。`RiskDecisionJob` 改为规则集驱动，阈值仍来自 `RiskPolicy` |
| 2026-12-20 | 迁移步骤 5：实体来源抽象。`EntitySource` 提升为顶层可注册接口（`RecentEntityIndex` 是其中一种），`EntitySources` 组合多个来源（去重保序、有界、单个失败不影响其他），`ExtraEntitySource` 供适配层注册（避免组合来源自引用）。决策调度改为注入 `EntitySource` |
| 2026-12-20 | 迁移步骤 6（迁移步骤全部完成）：手机端参数。`LoginProperties.Challenge` 增加机型档位 → 难度映射（`powDifficultyByClass`，只升不降：客户端机型提示不可信，不能自选更低难度），`LoginRequest.deviceClass` 仅用于抬升；`LoginProperties.Mobile.maxClockSkewMs`（默认 10 分钟）供 `ClientReportValidator`；服务端上报去重 `ClientReportDeduper`（按 `reportId` 原子占位 + TTL，fail-open）+ 受理入口 `ClientReportIntake`（时间戳可信度 + 去重） |
