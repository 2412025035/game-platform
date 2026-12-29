# 配置方案 §9：运营参数（两个写者、硬规则与 ENV/BIZ 分法）

> **来源（2026-12-29 重组）**：原 `docs/reference/config-strategy.md` §9，正文原样迁移，小节号沿用。
> 入口与决策总表见 `docs/reference/config-strategy.md`；表结构与建库见 `docs/reference/database-schema.md`。

## 9. 运营参数：两个写者，各自只有一个

> **2026-12-10 起**：本节描述的「base + override 两层」**已定退出**（`config_override` 删除、
> `config_param` 并入 `app_config`）。GM 可改的通用配置按 **ENV / BIZ 两类 Scope** 划分，
> 边界与生效方式见 **§9.3**。本节保留，是因为它还描述着当前实现。

「GM 网页只做临时改」是对的，但会引出**同一张表两个写者**的问题，混乱出在这里：

- 导出覆盖了 GM 的临时值 → 有人以为临时改动还在生效
- GM 的值盖住新导出 → 有人以为发版生效了，其实没生效
- 回滚时不知道该回到哪个值

### 9.1 两张表

```sql
-- 只由「导出流程」或「GM 一键发布」写；config_override 由 GM 独占写
CREATE TABLE config_param (
  Env VARCHAR(16), TableName VARCHAR(64), ParamKey VARCHAR(128),
  ParamValue TEXT, Version BIGINT,          -- 批次号（导出由人工给；GM 取 max(now, 现有最大+1)）
  UpdatedAt DATETIME,
  PRIMARY KEY (Env, TableName, ParamKey)
);

-- 只由 GM 写；有操作员、原因、写入时刻（2026-12-10 删掉 ExpireAt：覆盖长期生效）
CREATE TABLE config_override (
  Id BIGINT AUTO_INCREMENT PRIMARY KEY,
  Env VARCHAR(16), TableName VARCHAR(64), ParamKey VARCHAR(128), ParamValue TEXT,
  Operator VARCHAR(64), Reason VARCHAR(255),
  CreatedAt DATETIME, IsActive TINYINT
);
```

生效值 = `override ?? base`，读取时两条查询在内存合并
（`CommonConfigCache` 已是「读快照 + 失败保留旧值」，只多一次查询与一个 merge）。

> **状态（2026-12-10）**：这两张表**已定退出** —— `config_override` 应当删除
> （GM 直接改值即可，不需要「优先读覆盖」这一层），`config_param` 并入 `app_config` 的
> `Scope='BIZ'`。分类、边界与生效方式见 **§9.3**。本节保留为当前实现的记录。

### 9.2 五条硬规则（由工具强制，不靠自觉）

1. **`config_param` 的写者只有两条路径**：导出流程（离线生成 SQL）与 GM 的一键发布
   （2026-12-09 加入；每次在同一事务里写 `config_param_publish` 记录）。
   `config_override` 仍然只有 GM 一个写者 —— 两条路都**不碰**它。
2. **GM 只能改 schema 标了 `hotfix=true` 的键**，没标的返回 403 并说明「该键由导出管，需发版」。
3. **override 没有到期时刻**（2026-12-10 删）：写进去就一直生效，只有显式撤销才结束它；
   列表永远显示 `base 值 → 覆盖值 → 谁 / 为什么 / 已生效多久`。
   「临时覆盖」被删的理由：同一个键可能同时存在「还没到期的旧覆盖」与「刚写的新覆盖」，
   谁是当前值要靠时间判断，出事时第一反应是查时间而不是查人。
4. **发布时必须报告被遮蔽的键**：

```
本次发布改动 37 个键，其中 2 个当前被 GM 覆盖遮蔽（不会立即生效）：
  activity.openCost  base=100 → 200   被 override 遮蔽（张三，override=180，原因是 活动预热）
```

没有这一行，「我导了库怎么没生效」必然发生一次。

5. **只写变化行**：两条路径都只写值真的变了的键。整批重写会刷新所有 `UpdatedAtMs`，
   之后没人能从这张表看出「这批到底改了什么」。

### 9.3 GM 可改的「通用配置」分两类：ENV / BIZ（2026-12-10 定稿，**待实现**）

> 这一节是**决策与边界**，不是现状描述。落地进度见 §15 的清单；
> 表结构等实现时进 `db/schema/`（文档不写 DDL，避免与建表脚本漂移）。

先把三类配置分清，它们**不是**同一层东西：

| 层 | 例子 | 载体 | 怎么改 |
|---|---|---|---|
| **活动运行参数** | 活动 A 的 `OpenCost` / `MaxLevel` / `DropRate`（一活动可多张表、字段数各不同） | 一活动一张（或多张）**宽表** | GM「读表刷库」整表替换（`/api/gm/table-reload`） |
| **ENV：环境配置** | DEBUG 日志级别、慢查询阈值、指标采样率、运维探针开关 | `app_config`（`Scope='ENV'`） | GM 单键改 或 整表发布 |
| **BIZ：业务通用配置** | 活动开关、掉落/经验倍率、物品刷库间隔、邮件保留天数 | `app_config`（`Scope='BIZ'`） | 同上 |

**为什么 ENV 与 BIZ 放进同一张表、只用 `Scope` 区分**：两者结构完全一样，差别只在
「什么时候生效、要不要重启」。拆成两张表的唯一后果是多一个「这个键该放哪张」的判断点 ——
而那正是 `config_param` / `config_override` 并存时的病根（见 §9.1）。

#### 生效方式（这张表的两条读路径）

| Scope | 谁读 | 频率 | 改了怎么生效 |
|---|---|---|---|
| `ENV` | 进程启动期读一次 → 进不可变快照 | 启动 + 显式 reload | 标了 `RestartRequired=1` 的键：**重启才生效**，reload 时只打 WARN「已改但需重启」；标 0 的键走热更 |
| `BIZ` | `GameParamCache`（已有那条链路） | 30 秒周期 + GM 通知 | 周期内自动生效，或 GM 通知后立即 |

**`RestartRequired` 必须是表里的一列，不能靠代码猜**：`ENV` 类里「改了要重启」与
「改了立刻生效」混在一起，靠猜必然出现「点了保存以为生效了」。GM 页面要把它显示出来。

#### 硬边界：哪些项**不能**进 `app_config`

凡是「**连库之前就要用**」的配置项一律不进库 —— 库挂了连这些配置都读不到，而它们恰恰是用来应对故障的：

- 日志框架的初始级别、appender 目标
- JDBC 连接串 / 账号口令 / TLS 证书路径
- 连接池上限、连接超时、重试次数
- 端口、监听地址、线程数

这些仍在 `yaml` / `properties` / 启动参数里；GM 最多**只读展示**，不提供写入口。

> 「DEBUG 开关」是个特例，要单独说清：它属于 `ENV`。**热更桥已建（2026-12-11）**：
> `mainserver` 的 `EnvLogLevelBridge` + `Log4jLevelSetter` 在运营参数每次加载后读
> `ENV` 行，`GroupName` = logger 名（空 = 根）、`AppKey` = `log.level`、值为级别名，
> 经 `Configurator.setLevel(...)` 立即生效；标了 `RestartRequired=1` 的行不热更（只记 WARN），
> 非法级别名不静默降级（刷新期保留当前级别并记 WARN）。键的形状与边界见
> `EnvLogLevelBridge` 的类注释。

#### 类型校验：`ValueType` 必须在表里声明

`DEBUG=true` 被写成 `tru` 时，`Boolean.parseBoolean` 会**静默变成 false** ——
你以为开了、其实没开。所以每个键要有 `ValueType`（`STRING/INT/LONG/BOOL/ENUM/DURATION`），
写入时按它校验并拒绝；读到非法值时**启动失败并指名是哪个键**（不静默用默认值）。

#### 为什么不用「30 秒全表刷新」硬扛

现状是每 30 秒已经有两路配置刷新在跑（`ConfigCaches` 与 `ActivityConfigCaches`），
`app_config` 搭 `ActivityConfigCaches` 那一路 = **轮询次数 +0**。
全表也就几十到几百行（≈20 KB），30 秒一次对 MySQL 是小 SELECT（本机 0.1~0.5 ms）。

但两件事必须做：

1. **周期加 jitter（`30s ± 5s` 随机）**：否则同批部署的进程会在同一秒一起刷，形成尖峰；
2. **版本行轮询**（推荐）：`app_config_version(Env, Version, UpdatedAtMs)`，
   写侧在**同一事务**里 `Version = Version + 1`，读侧每 30 秒只查这**一行**，变了才拉全量。
   常态成本从「20 KB/30s」降到「1 行/30s」，并且**版本号成了排障依据**：
   GM 应答带 `configVersion=N`、游戏服 reload 后回报自己读到的版本号，对不上就是没刷到。

**为什么不纯事件驱动（只靠 GM 通知）**：通知会失败（逐台结论里就有 `failed`），
漏一台就是那台长期不一致；没有兜底轮询时这种不一致没有任何机制会自愈。

#### 与本文档其它章节的冲突说明

§9.1 / §9.2 描述的是**当前实现**（`config_param` + `config_override` 两层 + 遮蔽报告）。
本节定稿后，那两个表会**退出**（`config_override` 删除、`config_param` 并入 `app_config` 的
`Scope='BIZ'`），「遮蔽」这个概念随之消失 —— 这正是本节要消掉的那类问题。
