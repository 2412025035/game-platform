# 通用物品系统：设计对照与第一片（2026-11-24）

> 用户 2026-11-24 指示：参考 `server` 目录下的物品类，设计一套**通用物品系统**。
> 本文记录对照结论、platform 版边界与第一片落地的形状。第一片只做「持有与变更」，
> 不做玩法（袋子产出、邮件补发、活动领取）与可靠投递。

## 1. 参考实现的结构（`server/pjc5-mainserver`）

| 概念 | 类 | 职责 |
|---|---|---|
| 可量化事物 | `zz.thing.Thing` | `type + id + value`；`unpack` 把袋子展开成具体物品 |
| 类型 | `zz.thing.ThingType` | `PROP` / `CURRENCY` / …，每种对应一个 `ThingClan` |
| 一次变更 | `zz.thing.ThingContext` | `user + opReason + changeSetId + 一批 Thing`，带状态机（新建 → 已校验 → 已执行） |
| 唯一入口 | `zz.thing.ThingService` | `gain` / `reduce` / `reduceThenGain`：**先把所有类型校验完，再统一执行** |
| 按类型操作 | `MaterialThingCommonOperator` | 查定义 → 校验数量与非负 → 内存加 → `DAO.set` 批量写 → 版本号 +1 → 事件 → 变更日志 |
| 持有 | `UserMaterialCommon` | `(id, num, gridNum)` |
| 定义 | `MaterialDefine` / `MaterialDefineCatalog` | 上限、是否使用中、转换规则 |
| 变更原因 | `zz.thing.ThingOpReason` | 大量 int 常量（27 KB） |
| 变更日志 | `UserThingChangeLogWriter` | 异步写库 |
| 袋子 | `zz.thing.bag.Bag` 及 6 个实现 | 固定 / 随机 / 保底 / 互斥，`generate(BagContext)` → 一批 Thing |
| 溢出 | `BackpackService.dealExcessMaterial`、`MaterialService.dealReachLimitMaterials` | 超出上限后的处置（转邮件等，属玩法） |

**值得保留的四条设计**：

1. **统一抽象**：货币、道具、经验在**同一批变更**里走同一个入口，而不是每种资源一套加减方法；
2. **先校验后执行**：`validate` 全部通过才动数据，避免「发了一半发现第三个物品没定义」；
3. **变更原因贯穿**：每笔变更带原因与变更集 id，日志与事件可追溯；
4. **上限属于定义**：上限不是调用方各写一遍，而是物品定义的一部分。

**不保留的三条**：

1. **类型上没有玩法耦合**，但参考实现把「溢出转邮件」写进了基础层 —— 那是玩法，platform 版不下沉；
2. **`User` 对象贯穿**：platform 版只认 `userId`，否则公共层会依赖游戏服的 `User`；
3. **`Thing` 太泛**：它还包括「武将」这类实体；platform 版只做**可累加的持有物**（货币 / 道具），
   实体类事物（武将、装备实例）各自有自己的领域模型，不进这张表。

## 2. platform 版的边界

| 项 | 决定 | 理由 |
|---|---|---|
| 所在模块 | `misc`（包 `com.zyd.game.misc.item`） | 游戏服 / GM / 跨服都要用；`misc` 已是公共领域层且已依赖 `data-support` |
| 依赖 | 只依赖 `data-support` 的 `Jdbc`（`DataSource` 由组合根给） | 与 `objectstorage` / `gameplayconfig` 一致：本模块不建池、不声明驱动 |
| 身份 | `userId`（`long`） | 不依赖游戏服的 `User` / `Session` / 单例 |
| 并发 | **调用方负责该用户的串行**（Actor / 会话 lane） | 与既有「用户级串行」约定一致；本类不做锁，也不假装线程安全 |
| 事务 | **不用显式事务** | 游戏服约定；单条 SQL 天然原子，多物品变更**明确标注非原子** |
| 变更原因 | 字符串常量（大写 + 下划线），带格式校验 | 参考实现用 int；字符串在日志与排障里可读，且跨进程契约不需要维护一份数字表 |
| 溢出 | **第一片：超出上限整笔拒绝**（`EXCEED_LIMIT`） | 转邮件属玩法；先保证「不会静默吞掉」 |

## 3. 第一片的形状（已落地）

### 3.0 定义从哪来：**配置文件，不是数据库**（2026-11-24 定）

物品定义（哪些 id 合法、上限多少、是否启用）放在一份纯文本配置里，由
`ItemCatalogFile` 读入内存。**不放数据库**，理由：

| 维度 | 文件 | 数据库 |
|---|---|---|
| 变更频率 | 低（随版本发布，一次配好） | 适合高频运营调整 |
| 可评审/回滚 | 进 git，有 diff、可回滚 | 改错没痕迹（除非另建审计表） |
| 启动依赖 | 无 | 库连不上就起不来，或要设计降级 |
| 读取开销 | 启动期加载进内存，查询零成本 | 每次校验查库，否则自己造缓存 + 失效 |
| 与代码一致 | 定义变更通常伴随代码变更 | 两边版本容易错开 |

**换成数据库的唯一条件**：运营需要不发版改上限，且多个服要立刻同时生效。
真到那天只换一个 `ItemCatalog` 实现，`ItemService` 不动。

格式（`#` 注释、空行忽略；`<type>.<id>=<maxAmount>,<using>`）：

```text
# maxAmount=0 表示不限；using=false 表示停用
currency.1=0,true
prop.101=9999,true
prop.103=0,false
```

**为什么不直接用 `Properties`**：它对重复键静默取最后一个 —— 同一物品配两行（一行 10、一行 0）
时谁生效取决于书写顺序，而人看到的是「两行都在」。这里逐行解析，重复即报错并给出两处行号。
**失败语义**：一处不对就整份拒绝，消息带文件路径 + 行号 + 原因（不跳过坏行继续跑）。

### 3.1 类清单

```
misc/src/main/java/com/zyd/game/misc/item/
  ItemType.java            种类（CURRENCY / PROP），带存储名
  Item.java                record(type, defineId, amount)；amount 必须为正
  ItemDefine.java          record(type, id, maxAmount, using)；maxAmount=0 表示不限
  ItemCatalog.java         定义查询（接口）
  SimpleItemCatalog.java   内存实现（测试与静态配置）
  ItemCatalogFile.java     从纯文本配置读定义（逐行解析、报行号、挡重复）
  ItemHolding.java         record(defineId, amount)
  ItemStore.java           持有读写（接口）
  JdbcItemStore.java       生产实现（单条 upsert / 条件更新）
  ItemChangeReason.java    原因常量 + 格式校验
  ItemResult.java          结果码（含 isSuccess）
  ItemChangeContext.java   一次变更（userId + reason + changeSetId + 一批 Item + 状态机）
  ItemService.java         grant / reduce / transfer / holdings：先全部校验，再逐个执行
```

### 3.2 还没接的地方（下一步）

**物品系统目前没有被任何入口使用**：`misc` 里可测，但 `mainserver` 没装配、也没有命令能触发它。
要真正可用，还差三件：

1. **物品库连接**：`platform_item` 库的 DataSource（照 `GameplayConfigDb` 的模式，
   用 `-Dcom.zyd.game.item.dbProperties=<仓库外 properties>`，池化用 `HikariPools`）；
2. **进程级持有者**：`ItemRuntime`（与 `UserCallRuntime` 同款），由组合根在启动时装、关闭时拆；
3. **一个入口**：`platform` 里可用的只有引擎 admin 通道（`AdminCommandDispatcher`）与玩家协议，
   **没有 GM 网站**。建议先加**只读**的 `print_item <userId>`（查持有，零风险），
   发放命令等「幂等键 + 业务行」的设计定下来再加（见 `docs/reliable-delivery-design-2026-11-24.md`）。


**命名约定（2026-11-24 用户指出后修正）**：`Item` 是统称（物品），种类的值是
`CURRENCY`（货币）/ `PROP`（道具），存储名 `currency` / `prop` 与外部
`MaterialType.CURRENCY` / `MaterialType.PROP` 一致。**不要**再把某个种类叫 `ITEM`
—— `Item(ItemType.ITEM)` 无法区分「统称」与「某一类」，而这类命名混淆会在
日志、配置表与运营沟通里反复出现。

**存储形状**（`platform/db/12-platform-item.sql`）：

```sql
CREATE TABLE IF NOT EXISTS `user_item` (
  `UserId`      BIGINT      NOT NULL,
  `ItemType`    VARCHAR(16) NOT NULL,
  `DefineId`    INT         NOT NULL,
  `Amount`      BIGINT      NOT NULL,
  `UpdatedAtMs` BIGINT      NOT NULL,
  PRIMARY KEY (`UserId`, `ItemType`, `DefineId`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

- 增加：`INSERT ... ON DUPLICATE KEY UPDATE Amount = Amount + VALUES(Amount)`（单条，原子）；
- 扣减：`UPDATE ... SET Amount = Amount - ? WHERE ... AND Amount >= ?`（`affectedRows=0` = 不足或不存在）；
- 读取：`SELECT DefineId, Amount FROM user_item WHERE UserId = ? AND ItemType = ?`。

## 4. 第一片的判据

| # | 场景 | 期望 |
|---|---|---|
| 1 | 发一个未定义 id | `DEFINE_NOT_EXIST`，且**一次存储调用都没有** |
| 2 | 发 0 或负数 | `PARAM_ERROR`，且一次存储调用都没有 |
| 3 | 发到超过上限 | `EXCEED_LIMIT`，且**整笔不写**（不是部分写） |
| 4 | 一次变更里第二个物品未定义 | 第一个也**不写**（先校验后执行） |
| 5 | 扣减超过持有量 | `NOT_ENOUGH`，且不写 |
| 6 | 正常发放 / 扣减 | `SUCCESS`，存储里数值正确 |
| 7 | 转移时来源不足 | `NOT_ENOUGH`，目标不收 |
| 8 | 同一个上下文执行两次 | 第二次抛 `IllegalStateException`（状态机挡住重复执行） |
| 9 | `define.using=false` | `DEFINE_DISABLED`（定义存在但已停用） |

## 5. 明确不做（留给后续片）

1. **幂等发放**：`ItemService` 不幂等。可靠发放要求「业务行 + 幂等键同一条 SQL」，
   见 `docs/reliable-delivery-design-2026-11-24.md`；不要用反复调用 `grant` 去模拟重试。
2. **袋子 / 随机 / 保底**：`Bag` 属于玩法或运营配置，等有真实调用方再进。
3. **溢出转邮件**：属玩法；第一片整笔拒绝，保证「要么全发，要么明说没发」。
4. **多物品变更的原子性**：当前是「先校验后逐个写」，中途库故障可能半成功。
   需要原子时不要在这里加事务，而是把该业务设计成**单条 SQL**（参考 §12.2 的结论）。
5. **缓存**：直接从库读写。用户级串行 + 单条 SQL 已足够；加缓存要回答失效与回滚，收益不成立。
