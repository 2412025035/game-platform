# 存储写模式（IMMEDIATE / SNAPSHOT / APPEND-ONLY）

**一句话**：每张表在**设计时**决定一种写模式，之后对该表的一切写都只走那一种；
通用机制在 `com.zyd.game.misc.storage`，各模块只提供「怎么读、怎么写」的回调。

> 本文是**开发文档**（为什么这样实现、边界在哪）。使用侧的配置键与排障见 `user-guide.md`；
> 表结构与初始化见 `database-schema.md`。

## 1. 三种模式

| 模式 | 写 | 读 | 适合 |
|---|---|---|---|
| **IMMEDIATE** | 每条写一条 SQL，方法返回前已落库 | 查库 | 配置、发布、领取状态这类「数据库是分布式中心」的表；量低、跨进程要立刻可见 |
| **SNAPSHOT** | 改缓存（版本 +1），定时把**整行绝对值**写回库 | 只读缓存（首次从库加载） | 高频、只经本进程读写的用户数据；单所有者 |
| **APPEND-ONLY** | 入队，批量 `INSERT`（靠唯一键幂等） | 内存 + 库 | 流水、审计、命令记录；只追加、不改同一行 |

**决策树**

1. 跨进程 / 跨重启必须立刻可见？→ **IMMEDIATE**
2. 需要绝对值或整行覆盖（耐久、词条、状态位）？→ **IMMEDIATE**
3. 只做增量/整值、只经本进程读写、可接受「最多丢一个刷库间隔」？→ **SNAPSHOT**
4. 只追加、可按唯一键幂等？→ **APPEND-ONLY**

**没有「增量延迟刷」这一种**（2026-12-03 删除）：它需要「库 + 未落盘」合成读、
失败按组回并、刷库期间更新要防覆盖 —— 等待与出错面都大。用户数据改走快照，
审计改走只追加。

## 2. 三条不变量

1. **一张表只有一个写者**：延迟表的写者就是它的缓存（刷库是唯一落库者）；
   立即表的写者就是那条 SQL。业务代码不得绕过所属写者直接改库。
2. **快照只写绝对值、日志只追加**：绝对值让重试幂等；追加靠唯一键让重放幂等。
3. **一个业务步骤不跨模式**：跨模式必须先让延迟侧落库（`DurabilityBarrier`），再写立即侧。

## 3. 当前表清单

声明在 `PlatformWriteModes`（启动期登记；`StorageModeCoverageTest` 守着「schema 里的平台表都已登记」）：

| 表 | 模式 | 备注 |
|---|---|---|
| `user_item` | SNAPSHOT / ABSOLUTE | 玩家余额；单所有者，下线/交接前 `flushOwner`/`release` |
| `user_item_ledger` | APPEND_ONLY / APPEND | 审计流水；唯一键 `(CommandId, ItemType, DefineId)` |
| `user_item_command` | APPEND_ONLY / APPEND | 判重；主键 `CommandId` |
| `user_mail` | IMMEDIATE / ABSOLUTE | 邮箱；领取标记跨进程可见 |
| `config_param` / `config_override` / `gameplay_config*` | IMMEDIATE | 运营参数与玩法配置 |
| `warzone_*` | IMMEDIATE | 跨区活动发布 |
| `gm_audit_log` | IMMEDIATE / APPEND | GM 审计（写后立刻可查） |
| `gm_item_command` / `user_mail_outbox` | IMMEDIATE | 受理状态机（会更新同一行） |

`05-resource-schema`（资源库）与 `90-external-schema-mirror`（外部镜像）不在本批。

## 4. 机制与代码位置

| 机制 | 代码 | 负责 |
|---|---|---|
| 模式声明与自检 | `TableWritePolicy` / `WriteModeGuard` / `PlatformWriteModes` | 表 → 模式；实现类构造期自检 |
| 快照 | `storage.snapshot.SnapshotStore` + `SnapshotSource` | 加载一次、版本 CAS 清脏、失败只保留未完成、`flushOwner`、`release`、淘汰干净项、兜底编解码 |
| 只追加 | `storage.append.AppendOnlyJournal` + `JournalSink` + `Outbox` | 有界队列、批量写、失败优先重试、队列满溢出到本地段文件、自动回放 |
| 顺序编排 | `storage.OrderedFlushTarget` | 一个模块的多个步骤按顺序刷，前一步失败后面不做；兜底按步骤号回放 |
| 跨模式提交 | `storage.DurabilityBarrier` | 「先让延迟侧落库，再写立即侧」 |
| 调度 | `writebehind.FlushRegistry` / `FlushSpill` | 固定节拍、每模块间隔、失败计数、积压告警、关服排空、落盘兜底 |

物品侧的装配：`EngineRuntimeExtension` 建 `SnapshotStore("user_item", ...)` 与两个
`AppendOnlyJournal`，注册 `ItemFlushTarget(快照, 命令记录, 流水)`。

## 5. 落库顺序与崩溃窗口

顺序固定为 **余额快照 → 命令记录 → 流水**：

- 命令记录早于余额落库 → 崩溃后重试被判重挡下、而余额还在内存 → **静默少发**（不可自愈）；
- 余额早于命令记录 → 崩溃后重试查不到记录 → **重复发放**（**2026-12-11 裁决：接受**；靠人工比对余额与业务记录兜底，**不能由对账自动发现** —— 重放不撞唯一键、不产生冲突记录）；
- 流水最后：只做审计，写失败只是账少一条。

**跨模式提交**（邮件领取）：`grant`（快照）→ `flushOwner(userId)` → `store.claim`（立即表）。
少了中间那步，崩溃窗口是「邮件已领、物品在内存里丢了」，没有任何记录可重放。
用例：`MailboxServiceTest.claimPersistsItemsBeforeMarkingClaimed`。

## 6. 新增一张表要做什么

1. 在 `db/schema/*.sql` 建表（幂等 DDL）；
2. 在 `PlatformWriteModes` 登记：模式、语义、最大陈旧度、**理由**；
3. 按模式实现回调：
   - SNAPSHOT：`SnapshotSource<K,V>`（`load` 整份、`write` 绝对值、`encode/decode`），
     用 `new SnapshotStore<>(表名, source)` 包起来（构造期自检表已登记为 SNAPSHOT）；
   - APPEND-ONLY：`JournalSink<T>`（批量 `INSERT`，**必须幂等**）+ `JournalCodec<T>`，
     用 `new AppendOnlyJournal<>(表名, sink, codec, 容量, 批大小, outbox)`；
   - IMMEDIATE：不需要机制，仓储构造时调 `WriteModeGuard.require(表名, IMMEDIATE)`；
4. 若与别的表有顺序要求，用 `OrderedFlushTarget` 表达，不要依赖注册顺序；
5. 跑 `StorageModeCoverageTest`（新增表不登记会红）。

## 7. 运维

- **刷库间隔**：`item.flushIntervalMs`（运营参数，默认 1000ms，范围 200–10000ms，可热改）。
  它同时是「进程崩溃最多丢多久的余额变更」。
- **outbox 目录**：`-Dcom.zyd.game.itemOutboxDir`（默认工作目录下的 `item-outbox`）。
  必须放**本地持久卷**；不要放 NFS 上做多节点共享 append。容器重建会丢它。
- **关服**：停调度 → 8 秒预算内重试排空 → 仍失败则把内存里的待落库内容落盘
  `item-flush-spill.jsonl`；outbox 段文件留在磁盘上，下次启动自动回放。
- **观测**：`FlushRuntime` 的状态行含每模块 `pending / flushes / failures / lastTookMs`；
  日志里的失败/恢复/积压告警由宿主统一打（公共层不绑定日志实现）。

## 8. 已知边界

- **单所有者是正确性前提**：快照写的是绝对值，两个进程同时写同一个 key 时后写的会覆盖
  （包括覆盖掉对方更新的值）。用户下线 / 跨区 / 接管之前必须 `flushOwner` 或 `release`。
- **GM 不直连库改延迟表**：GM 查余额、改库存都经游戏服（RPC）。直连库会让缓存与库不一致。
- **两张表没有事务**（游戏服约定）：快照与日志之间仍有第 5 节描述的窗口，只能靠顺序与对账收敛。
- **内存 = 在线用户**：离线必须 `release`（flush + 淘汰），否则缓存随活跃用户数增长。
- **IMMEDIATE 没有运行时机制**：它的全部内容就是声明与自检；将来真长出机制再单开子包。
