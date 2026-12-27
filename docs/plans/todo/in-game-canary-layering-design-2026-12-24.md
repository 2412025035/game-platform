# 游戏内灰度与分层分流设计（单游戏内的细粒度放量）

> 日期：2026-12-24。
> 状态：**设计已评审确认（2026-12-27）；未实施（G0–G4 可启动，G5 `RULE_POOL` 等 M2 就绪）**。
> 评审记录（2026-12-27）：已评审确认，按推荐口径实施。确认项：`Layer × Slice` 正交分桶、切片配置化登记；G0–G4 在现有 `client/` 上实施（不依赖方案 B 拆工程）；G5 `RULE_POOL` 在 M2 就绪前不放行，C1 仅作同服按账号细分备选。
> 前置：`docs/plans/todo/canary-release-master-plan-2026-12-24.md`（总纲）、`docs/plans/todo/client-hot-update-ab-design-2026-12-24.md`（方案 A/B）、`docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md`（灰度范围 W1–W6 / B1–B6 / C1–C2）、`docs/plans/todo/process-group-canary-design-2026-12-24.md`（控制面统一归属）。

## 1. 问题陈述

方案 B 解决的是「**游戏与游戏之间**独立发布」（外壳 + N 个 app，各自构建、各自清单）。但**单个游戏内部**同样需要灰度，而且粒度比「一个 app」细得多：

- 斗地主里可以只灰「快速匹配」房型、只灰「某个活动」、只灰「叫分超时秒数」、只灰「新版牌桌 UI」，而不是整app 一刀切。
- 一局三人同桌，按账号灰「服务端玩法规则」仍会混桌（范围表 B1）；游戏内灰度必须把「**可独立放量的切片**」与「**必须整池一致的切片**」分开设计。

**结论**：需要一套「分层分流 + 切片注册表」机制，让 B 方案每个 app 内部也能安全放量。

## 2. 核心模型：分流层（Layer）× 切片（Slice）

### 2.1 分流层（正交分桶）

借鉴业界实验平台的分层正交模型：**每个层用自己的 salt 独立分桶，同层互斥、跨层正交**。

```
hash(accountId + "|" + layerId + "|" + salt) % 100  → bucket
```

| 层 | 作用 |salt | 与谁正交 |
|---|---|---|---|
| `platform.zone` | 区服可见性（现有 `CanaryRouter`） | 固定（现有算法兼容） | 所有游戏内层 |
| `platform.risk` | 风控快照（现有 `snapshotGroupOf`） | 固定（与 `platform.zone` 同源） | 游戏内层 |
| `asset.<appId>` | 客户端资源灰度（现有 `assetGroup` 覆盖） | 按 appId 派生 | 其他游戏内层 |
| `game.<appId>.params` | 游戏内参数/数值/开关 | 按 appId 派生 | 资源、玩法池 |
| `game.<appId>.mode` | 游戏内玩法入口/房型可见性 | 按 appId 派生 | 参数、资源 |
| `game.<appId>.pool` | 匹配池 / 规则版本（**控制面 M2 就绪**，C1 为备选） | 按 appId 派生 | 其余各层 |

要点：
- **与现有 CanaryRouter 兼容**：`platform.zone` 层暂沿用 `CanaryRouter.bucketOf(accountId, clientVersion)` 以不破坏已上线分组；其余层用新公式，互不污染。
- **默认全部落在 `default` 切片**：不配置新层 = 现有行为完全不变。
- **正交性**：资源灰度 5% 与玩法参数灰度 5% 不必然是同一批人，避免观测归因混在一起（这正是目前 `assetGroup` 按 app 独立还没做到的「层」级隔离）。

### 2.2 切片（Slice）：每个游戏内可灰度的单位

一个游戏内每次要灰度的改动，都登记为一个**切片**，明确「它改什么、按哪层分、谁能进、怎么回滚」。

```yaml
# 示例：斗地主内的切片登记（配置化，不写死在代码里）
slices:
  doudizhu.quick-match:
    layer: game.doudizhu.mode
    scope: ENTRY_VISIBILITY        # 只控制入口可见
    rollout:
      default: 100
      canary-a: 100
      canary-b: 0
    rollback: "改 rollout 百分比归零"
  doudizhu.bid-timeout:
    layer: game.doudizhu.params
    scope: PARAMETER               # 只影响单人参数读取
    key: bid_timeout_sec
    rollout:
      default: 100
      canary-a: 5                  # 新值 15s，仅 5% 玩家
      canary-b: 0
    baseline: 20                   # 旧值
    rollback: "改 rollout 归零或改回 baseline"
  doudizhu.rule-v2:
    layer: game.doudizhu.pool
    scope: RULE_POOL               # 必须整池一致（进程组 × 区服单元）
    rollout:
      default: 0
      canary-a: 100               # 仅限 canary-a 进程组所辖区服
    prerequisite: CONTROL_PLANE_M2   # 控制面动态归属快照未就绪前禁止启用（C1 仅作同服细分备选）
```

### 2.3 切片范围分类（与范围表对齐）

| `scope` | 含义 | 允许的分流层 | 范围表归属 |
|---|---|---|---|
| `ASSET` | 客户端资源/UI/美术 | `asset.<appId>` | W1 ✅ |
| `ENTRY_VISIBILITY` | 入口、活动页、房型列表可见性 | `game.<appId>.mode` | W6 🟡 |
| `PARAMETER` | 数值、超时、功能开关（不影响同局一致性） | `game.<appId>.params` | W4 🟡 |
| `RISK_RULE` | 风控规则与快照 | `platform.risk` | W3 ✅ |
| `ZONE_VISIBILITY` | 区服可见性 | `platform.zone` | W2 ✅ |
| `RULE_POOL` | 服务端玩法规则/结算/协议 | `game.<appId>.pool` + **控制面 `release_group` × 区服单元**（C1 备选） | C1 条件放行；**首选控制面统一归属，见 `process-group-canary-design-2026-12-24.md`** |
| `PROTOCOL` | 协议线格式 | 不按账号分流 | B2 / C2（向后兼容三步切换） |

任何新切片若 `scope=RULE_POOL` 且前置 **控制面 M2 未就绪**，配置校验直接拒绝启动/拒绝生效，不靠人自觉。

## 3. 客户端与服务端的取值链路

```
登录网关
  └─ /login/zones 回显 platform.zone 组（现有）
        │
        ├─ 下发各层分流结果（可选扩展登录回包，或由配置中心下发分层表）
        │     { "game.doudizhu.params": "canary-a", ... }
        └─ 客户端存本地偏好（h5.layer.<layerId>）

客户端
  ├─ 资源层：asset.<appId> → apps/{appId}/g/{group}/manifest.json（已有）
  ├─ 入口层：game.<appId>.mode → 显示哪些房型/活动入口
  └─ 参数层：90_1_0 配置握手按 family 版本下发（已有通道，按层取不同 family 版本）

服务端
  ├─ 参数/开关：按账号读对应层的切片配置（热路径只读本地快照，不改协议）
  ├─ 入口列表：大厅/房型列表按 mode 层过滤
  └─ 控制面（M2 落地后）：pool 层决定 release_group，整块区服单元路由到对应进程组
```

**关键约束**：
- 所有层级的分组必须**由服务端算并下发**（或由服务端下发分层表后客户端按同一公式算），不允许客户端自报组名决定服务端行为。
- 登录期一次算完所有层的结果随 `/login/zones` 或一次轻量接口下发，避免每个功能各请求一次。
- 游戏服热路径只读本地快照（与风控快照同一模式），决策面不可用时沿用旧快照，不放行也不崩。

## 4. 与方案 B 的关系

| 维度 | 方案 B（游戏间） | 本设计（游戏内） |
|---|---|---|
| 分流对象 | 哪个 app 用哪个 build | app 内哪个功能/参数/池用哪版 |
| 配置载体 | `apps/{appId}/g/{group}/manifest.json` + GM 资源矩阵 | 切片登记表 + 分层分桶配置 |
| 隔离边界 | app 边界（独立构建、独立清单） | 层边界（正交 salt、scope 白名单） |
| 回滚 | GM 组指针切回旧 build | 切片 rollout 归零 / 改回 baseline |
| 共用底座 | 清单/CAS/指针/审计 | 同一套分流与按组观测基础设施 |

两者是**正交叠加**：B 决定「这个游戏跑哪个 build」，本设计决定「这个 build 里哪些功能对哪些人放开」。

## 5. 落地步骤（建议排在方案 A 之后）

| 阶段 | 内容 | 验收 |
|---|---|---|
| G0 | 分层分桶纯计算（`LayerRouter`）+ 切片配置模型与校验（scope / prerequisite / rollout） | 同层互斥、跨层正交；非法 `RULE_POOL` 切片被拒 |
| G1 | 登录回包下发分层结果 + 客户端本地偏好存储 | 不同层给同一账号不同组；重启稳定 |
| G2 | 接入 W4 参数层（运营参数/超时/开关按 `game.<appId>.params` 取值） | 两组读不同参数，改配置即回滚 |
| G3 | 接入 W6 入口层（房型/活动入口按 `game.<appId>.mode` 过滤） | 组内可见、组外不可见，绕过直接分配被拒 |
| G4 | 接入按层观测与 GM 切片矩阵（每组成功率/错误率/等待时长） | 一页能看到每个切片在各组的放量与该组指标 |
| G5 | **控制面 M2 就绪后**解锁 `RULE_POOL` 切片 | 两组永不混桌；可安全放服务端玩法规则 |

> G0–G4 不依赖方案 B 的拆工程，可以在现有 `client/` 上先做；B 的拆分只影响「清单按 app 组织」，不影响分层分桶。

## 6. 明确不做

- 不按账号分流协议线格式（B2 / C2 的向后兼容流程不变）。
- **控制面 M2 未就绪前，不放行任何 `RULE_POOL` 切片**（C1 仅作同服内按账号细分玩法时的备选）。
- 不做「所有层共用一组」的简单做法：会让资源、参数、入口三个维度的观测无法归因，也无法独立回滚。
