# 通用物品系统：共享模型与用户状态所有权（2026-11-24）

> **2026-12-03 更新（写路径已变）**：物品写路径从「增量写缓存 + 定时刷」改为
> **余额快照（缓存权威、定时整行绝对值写回）+ 命令记录/流水只追加日志**；
> `JdbcItemStore` / `BufferedItemStore` / `ItemWriteBuffer` 已删除，新的实现与约束见
> `docs/reference/storage-modes.md`。本文保留当时的判断与证据，不逐句改写。

> **2026-12-11 逐项核对（以代码为准，覆盖本文所有「进度 / 未做」字样）**：
> - **ITEM01 已完成**（2026-11-24）。
> - **ITEM02 部分完成**：查询 RPC、GM 读页面、`owner` 在线/所有者快照标识、`online` 与 `userExists`
>   已通；`revision` 当前仅为**进程内缓存版本**（`revisionScope=cache`，重启/淘汰重置），
>   **跨重启持久化修订号**仍未做。
> - **ITEM03 代码已落地**：判重、并发上限、落库顺序、崩溃窗口对账 CLI 已交付；
>   **生产快照仓储的多物品余额状态已能整批发布**（2026-12-12），但「余额与命令/流水同一持久化
>   提交边界」及「重启后重试不重发」仍未闭环（见 §7 末尾「验收判据现状」）。
> - **ITEM04 发放与同用户兑换已通**：单用户发放 + GM 受理状态机已通；同用户兑换（2026-12-12）
>   由 `UserItemExchangeService` 用两条各自幂等的命令组合而成，并已有内部 `user.item.exchange`
>   入口（见 §4.4）；**GM / 具体玩法调用方、预览、审批流、游戏服侧原子边界**未做。
> - **ITEM05 未启动**（离线发放口径已定，见 §3.3）。
> - **定义层的 `storage` / `overflow` 已接入运行期**（2026-12-11 的 A1–A5，见 §4.3 末尾的落地记录）。

> **2026-12-11 裁决结论（用户定案，覆盖本文所有「待决」字样）**：
> 1. **重启重发窗口**：**接受**。余额早于命令记录落库的窗口内崩溃，重试会重复发放；
>    第一版不为此新增持久化手段，靠人工对账 / 手工补偿兜底，后续按需增强
>    （例如把命令记录与余额纳入同一提交边界）。对应 §5 与 `storage-modes.md` §5。
> 2. **离线发放**：**GM 发物品对离线用户走邮件**，不在 GM 里构造临时用户直写离线库存；
>    而**已受理、已进入 Actor 任务的写入**，即使执行前用户下线，也**允许该任务执行完**
>    （不中途撤销、不回滚）。两者是不同场景：前者是「受理时用户已离线」，后者是「受理时在线、
>    投递后才掉线」。对应 §3.3。
> 3. **溢出处理**：**默认 `mail`（转邮件）**；设计上允许某些物品直接「吃掉」溢出量，
>    但**必须写结构化溢出记录**（复用 `user_item_ledger`，带应发 / 实发 / 溢出量与原因），
>    `clamp` / `reject` 同样**不允许静默丢弃**。对应 §4.2、§4.3。
> 4. **GM 按区服细分**：确有「某些操作员只能管某些区服」的实际需求，纳入规划。
>    区服判定用 `userId = originZoneId * 10_000_000 + seq` 的十进制前缀解码
>    （`originZoneId = userId / 10_000_000`），不随合服变化。对应 §6.1。

> **2026-12-22 核对（以代码、真库与测试为准，覆盖上方旧进度）**：
> - **ITEM01 已完成**；ITEM02 查询快照、所有者/在线/用户存在性字段已完成，跨重启持久修订号按
>   2026-12-15 的触发条件暂缓。ITEM03 的命令幂等、并发上限与生产缓存内整批发布已实现；余额、命令、
>   流水之间的共同持久化提交边界和崩溃窗口是 2026-12-11 已接受的风险，不作为当前施工门槛。
> - **ITEM04 发放与内部兑换代码已交付**：GM 发放预览确认按 5 分钟 TTL 持久化 `PREVIEW`，摘要匹配后
>   确认派发；旧一步接口返回 `PREVIEW_REQUIRED`，确认要求 `GM_OPERATOR`，不要求第二审批人；审批 C1–C5
>   仍为独立能力。内部同用户兑换通过 `user.item.exchange` 暴露，但 GM 兑换受理与具体玩法调用方尚未交付。
> - **验收证据**：GM 默认全量 460 条（0 失败/错误，41 跳过）；显式用 `gm/gm-db.properties` 配置运行
>   `JdbcGmItemCommandStoreTest` 真库 8/8 通过，GM 迁移在 `platform_gm` 连续执行两次成功，6 个新增列可空。
>   mainserver 单模块全量 1360 条（0 失败/错误，30 跳过）；物品面 misc 47（7 跳过）/ server-rpc 48 /
>   mainserver 206（11 跳过）均无失败。2026-12-21 重编 `data-support` 后，`mvn.cmd -B -pl mainserver -am test`
>   全聚合通过：14 个 reactor 模块、6104 tests、0 failures/errors、164 skipped（518 suites）。
>   GM Web 构建、4 条 bundle 测试通过；隔离 mock API 的 headless Edge 页面检查完成预览→确认，截图见
>   `platform-results/2026-12-22_generic-item-system/gm-grant-preview-mock.png` 为 mock 页面检查；真实派发 E2E 已于 2026-12-22 在隔离 MySQL/GM/Peer/Edge 环境通过，记录与截图见 `platform-results/2026-12-21_item-e2e/`。
> - **范围裁决（2026-12-22，用户确认）**：GM 物品发放（在线进库存、离线走邮件）满足当前需求；不新增 GM 兑换、扣减/删除类操作，避免无法保证原子性的资产减少。已实现的内部同用户兑换服务/RPC 保留为未接入能力，不连接 GM 或未指定的玩法调用方；具体玩法、批量与实例类扩展仅在明确需求后启动。
> - **当前状态：本阶段范围已完成**。GM 兑换、GM 扣减/删除、具体玩法调用方与 ITEM05 均是明确排除/按需项，不是本计划未完成任务。真库测试参数治理另立计划，不属于本物品系统实现范围。

**状态**：**ITEM01 已完成（2026-11-24）**——共享模型留在 `misc.item`，用户库存写侧
（`ItemStore` / `SnapshotItemStore` / `ItemChangeContext` / `UserItemService`）已移到
`mainserver` 的 `com.zyd.game.gameserver.user.item`。原子提交与幂等是 ITEM03 的前置
（ITEM03 已于 2026-11-26 落地，ITEM04 的写入口见下）。

**2026-11-26 补充**：物品定义的来源已经接上 —— 导表工具产出 `currency` / `stuff` 的 JSONL，
`mainserver` 启动时装载并经 `JsonlItemCatalog` 接成 `ItemCatalog`（货币的「物品上限」→ 持有上限，
材料没有这一列 → 不限）；`UserItemRuntime` 把 `UserItemService` 装配进运行期，
**可用 = 物品库已配置 且 JSONL 配置已装载**。

**2026-11-30 补充（包结构）**：物品相关的东西不再挤在 `config/jsonl` 一个包里。`mainserver`
新增一级目录 `module`，物品模块在 `com.zyd.game.gameserver.module.item`，按物品类型分包：
`currency`（货币的定义 / 读取契约 / Catalog / 定义来源）与 `stuff`（材料同类内容）；
跨类型的抽象与装配（`JsonlItemCatalog` / `ItemJsonlTables` / `ItemIdOverlapRule` /
`JsonlItemCatalog.Source`）在模块根包。通用 JSONL 读取机制（`JsonlConfigInitial` /
`JsonlTableProvider` / `JsonlCrossTableChecks` / `TableHolder` / `JsonRowValues`）留在
`config.jsonl`，不认识任何具体物品。物品库写侧仍在 `user.item`（所有权边界不变）。

**2026-11-27 补充**：写入口已开放（ITEM04 的服务端与 GM 侧都落地）——游戏服登记互调操作 `user.item.grant`（命令身份由调用方携带，服务端只校验形态与判重；
业务拒绝走应答、只有部署故障才抛），GM 侧有受理状态机（`platform_gm.gm_item_command`，
先落意图再派发，`UNKNOWN` 按原身份推进）。仍未做：审批流、游戏服侧的「库存与命令结果
同一原子边界」（2026-12-03 后是缓存加减 + 刷库整行写回，仍无共同提交边界）；**并发上限的实测判据已完成**
（`UserItemCapConcurrencyTest`，8 线程 × 25 次 → 100/100，去掉串行化 → 104，见 §7 ITEM03）；
GM 侧写角色已细分为 `GM_OPERATOR`（原「发放与查询同属 `GM_VIEWER`」已过期）。
GM 模块规划与联合实施顺序见 `platform-refactor-plan-13-gm-and-item.md` §13；投递与恢复语义见
`reliable-delivery-design-2026-11-24.md`。本文是物品领域设计的唯一详细出处。

## 1. 结论：共享物品模型，不共享用户物品的写入权

物品归属于用户；`misc` 被 GM、游戏服、跨服等角色引用，本身没有问题。
问题在于把「大家都需要理解的物品」与「谁负责修改某个用户的物品」混成同一层。

**建议保留 `misc.item` 的不可变类型、定义和纯计算，把用户库存、写服务、存储适配与生命周期移到
`mainserver` 的用户领域。** GM 和跨服提交命令或读取快照，不在各自进程新建一套库存写服务。
仅把参数从 `User` 改为 `userId` 并不能获得跨进程串行性。

| 内容 | 建议位置 | 使用者与限制 |
|---|---|---|
| `ItemType`、`Item`、`ItemDefine`、`ItemCatalog`、文件解析与不可变目录 | `misc.item` | 各角色都能理解类型、展示定义、校验文件；不持有某用户的可变状态 |
| 持有快照、变更明细、原因码与业务结果类型 | `misc.item` | 只读值对象，不能拿到数据库连接或可变库存引用 |
| 同批归并、数量合法性等纯计算 | `misc.item` | 输入快照、输出计算结果；无 I/O、单例、Actor 或事件派发 |
| 用户库存聚合、用户级写服务 `UserItemService` | `mainserver` 的 `user.item`（**已落地**） | 归属于该用户的唯一执行上下文；不是每次 RPC 创建的新对象 |
| `ItemStore` 与 `SnapshotItemStore` | 同一包 `user.item`（**已落地**） | 只由权威游戏服装配；GM、跨服在编译期就拿不到 |
| 查询、变更、操作结果查询的 RPC 契约及客户端 | `server-rpc` | DTO + codec + 调用语义；不承载库存状态和业务实现 |
| JDBC、连接池、基础设施生命周期工具 | `data-support` | 不认识物品、奖励或用户库存 |
| 页面、权限、审批、批次、操作审计 | 新建的 `gm` 模块 | 只写自身管理数据，通过 RPC 访问用户域 |

第一阶段只新增 GM 这一个 Maven 模块，不再同时拆 `item-api`、`item-core`、`item-server`。
如果以后多个角色确实要独立托管用户库存，才考虑抽取专门的库存领域模块；那也不意味着多个
进程能同时写同一份用户库存。复用算法与分配状态所有权是两件事。

## 2. 当前原型能复用什么，不能当作什么

**ITEM01 之后的位置**：`misc.item` 只剩共享模型；写侧四件套
（`ItemStore` / `SnapshotItemStore` / `ItemChangeContext` / `UserItemService`）在
`mainserver` 的 `com.zyd.game.gameserver.user.item`，其单元与真库用例也随之迁移
（`misc` 保留 `ItemCatalogFileTest` 6 条；`mainserver` 收下 20 + 7 条）。

2026-11-24 核对（移包前）：`mainserver` 主源码没有物品相关接线，`UserItemService.grant`
的直接调用方只有测试。**移包不改变这一点**——原型仍未接入用户生命周期，不是实际玩家数据入口。

| 已有内容 | 处置 |
|---|---|
| `CURRENCY` / `PROP`，存储名 `currency` / `prop` | 保留；`Item` 是统称，种类不要再与统称同名 |
| 不可变定义、文件加载、同批物品归并 | 复用并补边界；重复定义按解析后的类型/id 判断，不只比较原始文本键 |
| `ItemChangeContext` | 拆分为共享的不可变请求、游戏服内部执行状态；同一 Java 对象不能执行两次不是持久幂等 |
| `ItemService` | 已改名为 `UserItemService` 并移到 `mainserver` 的 `user.item`；仍**未**接入用户生命周期，写前必须先修下表的缺口 |
| `ItemStore` / `SnapshotItemStore` | 已随 ITEM01 移到 `mainserver` 的 `user.item`；GM、跨服在编译期拿不到它 |
| `ItemHolding` / `holdings` | 发展为带用户、修订号、定义版本与来源的不可变快照；无库存行不等于用户存在 |
| 当前 `transfer` | 不对外开放；不是同用户的「扣道具换奖励」，也不是已经可靠的跨用户转账 |

**写入口前必须补齐的缺口**（以下是源码事实，不宣称已有故障注入覆盖）：

| 缺口 | 依据（`game-platform` 下的路径） | 为什么阻塞管理写入 |
|---|---|---|
| 批量逐项写，没有整体提交点 | `misc\src\main\java\com\zyd\game\misc\item\ItemService.java:46–82` | 第二项失败时第一项可能已落库；`NOT_ENOUGH` 不能同时表示「零写入」与「部分扣除」 |
| 上限在读快照时校验，SQL 只累加 | 同文件 `154–185`；`JdbcItemStore.java:34–36,62–66` | 两个独立进程都校验通过仍能一起突破上限；单条增量 SQL 只解决丢更新，不解决整个业务规则 |
| 变更集 id 没有持久化 | `ItemChangeContext.java:52–61`；`JdbcItemStore.java:31–40` | 新建上下文重试会再次发放，进程重启也无法查询原结果 |
| 转移双方各自提供一批物品 | `ItemService.java:91–127` | 没有校验物品与数量守恒，且先扣后加可中途失败；不能当可靠转账 API |
| 持有查询按类型分别读 | 同文件 `141–150` | 不能把多次读取拼成一个有一致修订号的库存快照 |
| 现有通用投递入口可回落 lane | `mainserver\src\main\java\com\zyd\game\gameserver\user\UserSerialDispatch.java:41–60` | Actor 忙碌不等于它不再写状态；物品链不能靠换另一条队列规避背压 |

现有数据库表清单与 DDL 只在 `database-schema.md` §4.6c 和 `db\schema\20-user_z.schema.sql` 维护
（2026-12-03 起：物品三张表与玩家邮箱 `user_mail` 同属玩家分片 `user_z<originZoneId>`，原 `12-platform-item.sql` 已并入 `20-`）。
已有测试数据不自动获得生产数据地位；改表前仍须确认部署使用情况，不默认删库重建。

**2026-11-27 更新（上表是 2026-11-24 的清单，路径指向迁移前的文件，保留作决策依据）**：
「变更集 id 没有持久化」已由 ITEM03 解决（`user_item_command` 判重与结果）；
「批量逐项写没有整体提交点」部分解决（余额/流水/命令记录各自走自己的写模式，
但三者之间仍无共同提交边界；顺序固定为 余额快照 → 命令记录 → 流水，见 `storage-modes.md` §5）；「上限在读快照时校验」由 `UserItemWriteGate` 把同一用户的写入
串行化（在线 Actor / 离线锁）；「现有通用投递入口可回落 lane」这条仍然成立 ——
闸门在「在线但 Actor 收不下」时**报忙而不是就地执行**，正是为了不绕开 Actor 的背压。
（2026-12-11 补：`JdbcItemStore.java` 与 `ItemService.java` 都已不存在 —— 前者 2026-12-03 删除，
后者已改名为 `UserItemService.java` 并移到 `user.item`；上表的文件与行号只作历史定位。）

## 3. 用户库存与执行模型

### 3.1 区分三种对象

- **物品定义**：某类物品是什么、数量边界和可执行的操作，所有用户共享。
- **用户库存**：某个用户实际持有什么、当前修订号，属于用户域。
- **变更命令**：谁因为什么要求改变哪个用户的库存；被接受后仍不等于已经提交。

建议 `UserInventory` 按 userId 唯一，由游戏服用户生命周期创建/加载、缓存和释放。
进程级组件只持不可变目录、仓储与调度接线，不能以一个全局库存对象替代用户聚合。
GM、跨服、客户端不持有可修改的 `UserInventory`，只能接收快照。

### 3.2 一条写链

```text
玩家操作 / 游戏服内部逻辑 / 经过鉴权的 GM 或跨服命令
  → 解析目标用户与所有者代次
  → 用户级有界准入与串行执行
  → 固定一份定义版本和库存修订，校验完整命令
  → 计算候选状态，不提前发布可变结果
  → 持久化原子提交（库存变化与可重试判据同一提交边界）
  → 更新用户内存快照
  → 返回结果、发送客户端变更通知和提交后事件
```

查询线上最新状态也经过所有者读取一致快照。离线查询可以由游戏服只读仓储完成，
但必须标明 `PERSISTED`、修订号和采集时点，不能标成「当前在线背包」。

**并发不变量**：同一用户的客户端、GM、跨服请求和登录/注销在同一用户级顺序内处理。
异步 I/O 的等待不阻塞 I/O 线程；如把 I/O 移到共享执行资源，完成后必须回到原用户上下文，
核对操作、修订与所有者代次。在前一笔提交尚未定案时，后续变更不能基于旧快照开始。
不为每个用户另建线程池；Actor 拒绝时明确返回过载，不回落另一条队列直接写库存。

归属切换必须拒绝旧执行者的写入；Redis 登录位置可用于寻找候选，不是跨进程写入锁。
在存储边界校验归属代次/修订，不能只在请求里携带一个 epoch 就声称旧主无法继续写。

### 3.3 离线与关闭

首个版本建议开放离线查询，**离线写明确拒绝**，不在 GM 中构造临时用户直写数据库。
离线发放需求启动后，交由同一用户所有者体系中的持久命令执行器处理；
它与登录加载互斥，不再开第二个写库存的角色。

> **2026-12-11 核对（口径未对齐）**：`UserItemWriteGate` 对**离线用户**是「按 `userId` 取 256 把分片锁、
> 在调用线程直写」，不是拒绝。本文与 `reliable-delivery-design-2026-11-24.md` §4 说的「离线写明确拒绝」
> 指的是**离线受理 / 持久命令执行器**（不为物品再开第二个写库存的角色），两者不是同一件事，
> 但文档没有把区别写清楚。**2026-12-11 裁决（离线写口径已定）**：
> - **受理时用户已离线（典型是 GM 发放）**：**不走加锁直写库存，改走邮件**；GM 只落受理意图与邮件，
>   物品真正入包发生在玩家下次登录领取时，因此不触碰离线库存写；
> - **受理时在线、投递后才下线（Actor 任务已受理）**：**允许该 Actor 任务执行完**，不因下线撤销或回滚；
>   `UserItemWriteGate` 的离线锁路径保留，作为该窗口的兜底，不新增第二套写库存角色。
> 由此 ITEM05 的「离线发放」范围收窄为**邮件投递链路**，不再需要为离线库存写单独做持久命令执行器。
>
> **2026-12-11 落地（D1）**：离线分支写在入站操作 `PeerItemGrantOperation`（`user.item.grant`）里，
> **不新增 RPC、不改 GM 受理状态机**：
> - 受理时用 `UserService.isOnline` 判一次（时点固定为受理，不重判）；
> - 离线 → 只写一封 `MailType.COMPENSATION` 邮件（`sourceCommandId` 就是 `commandId`，
>   幂等由 `user_mail.Uk_User_SourceCmd` 闭合），**`user_item` / `user_item_command` / `user_item_ledger` 一个字节都不写**；
> - 应答 `COMMITTED + MAILED`（资产在邮箱、等玩家领取），与在线发放的 `COMMITTED + SUCCESS` 区分开；
> - 邮箱未启用 → `REJECTED + MAIL_NOT_AVAILABLE`（确定没执行，启用邮箱后重新受理即可，旧命令没写过任何东西）；
> - 用例：`PeerItemGrantOperationTest` 4 条（离线转邮件不碰库存 / 同命令重放只入箱一次 / 邮箱未启用拒绝 / 在线不投邮件）。

关闭时先撤销写准入，再处理已接受命令、落盘或保留恢复记录，最后释放用户状态与连接池。
未提交变更不是可丢缓存，不能依赖离线 TTL 淘汰、`close()` 或 JVM 退出碰运气保存。

## 4. 定义、种类与通用能力范围
| 关注点 | 建议 |
|---|---|
| 当前类型 | `CURRENCY` / `PROP`；不写具体游戏的金币、钻石、道具编号到框架 |
| 物品标识 | 类型 + 定义 id；所有结果都带完整标识，避免相同 id 在不同类型下混淆 |
| 数量 | `long`；任何加法、同批归并都检查溢出；配置的「不限」也不能超过数值类型边界 |
| 上限 | 区分「总持有上限」「单堆叠上限」「格子容量」；原型的 `maxAmount` 只表示总持有上限 |
| 禁用定义 | 不自动删除玩家已有物品；「停止获取」「禁止使用」「允许扣除/回收」需要不同业务口径，不能仅靠一个 using 布尔值推断全部动作 |
| 初始操作 | 单用户增加、扣减、查询；同用户兑换（扣 A 获得 B）**已于 2026-12-12 开放**，实现为两条各自幂等的命令而非「批量原子提交」（见 §4.4） |
| 扩展顺序 | 绑定/有效期/格子等有需求时扩展；独立装备实例使用实例 id 与属性，不硬写入一个数量字段 |
| 随机与礼包 | 可以设计为产出具体物品清单的上层策略；随机结果需固定后再提交，重试不能重新抽取 |
| 使用效果 | 消耗品效果由业务处理器定义；库存服务不直接认识战斗、邮件、活动或回血逻辑 |
| 跨用户转移 | 独立工程，需要守恒、双方归属、恢复与补偿协议；不在第一版开放现有 transfer |

### 4.1 定义继续采用版本化文件，但不是因为数据库必然更差

沿用现有 `ItemCatalogFile`，暂不新增 `item_define` 表。理由是已有加载器、定义随版本管理、
当前没有在线编辑流程，而不是数据库无法评审、必须每次查库或必然更慢。
**文件和数据库都可以发布不可变版本、维护审计并加载到内存；二者都不天然保证多服同时生效。**

**当前格式（2026-11-25 扩展）**：

```text
# <type>.<defineId>=<maxAmount>,<using>[,key=value...]
currency.1=0,true                                   # 不限上限
prop.101=9999,true                                   # 到上限按 clamp（默认）
prop.102=200,true,overflow=reject                    # 整笔拒收
prop.103=500,true,overflow=convert,target=currency.2,ratio=10   # 溢出 10 个换 1 个
prop.104=999,true,storage=ledger                     # 这类物品用追加流水存
prop.105=0,false                                     # 停用
```

可选键：`overflow`（clamp / mail / reject / convert）、`target` 与 `ratio`（convert 必填）、
`storage`（row / ledger）。**未知键、非法组合、以及「不限上限却配了溢出策略」都会在启动期报出行号**
—— 这三类配置错误的共同点是「看起来配了、其实不生效」，等出问题再查最费时间。

### 4.2 上限触碰后的处理（2026-11-25 定）

上限的语义分两类，处理方式必须不同：**堆叠上限**是背包容量问题（东西不能丢，换个地方放）；
**持有上限**是经济控制（多了就截断/折算/拒收）。策略写在定义里，由
`ItemGrantPlanner`（纯计算、无副作用）算出结果：

| 策略 | 行为 | 适用 | 必须记录 |
|---|---|---|---|
| `clamp`（默认） | 发到上限，溢出丢弃 | 大多数可堆叠资源 | 应发/实发/溢出三个数 |
| `mail` | 溢出转邮件/临时箱 | 堆叠上限、玩家不该丢的东西 | 溢出量 + 邮件唯一键 = `commandId` |
| `reject` | 整笔拒收 | 本就不该无限获取的收藏品 | 拒收原因 |
| `convert` | 按比例折算成另一种物品，余数截断 | 满级经验→金币这类 | 折算结果 + 余数 |

四条实现约束（2026-12-11 裁决补第 4 条）：

1. **溢出处理与发放是同一笔写入的一部分**，不是「先发出再回头扣」；
2. **`reject` 只拒收这一件物品，不能让同一命令里的其它物品也失败** —— 整单失败是最差的结果
   （玩家做完任务什么都没拿到，客服还得手工补）；
3. **转邮件必须以 `commandId` 为唯一键**：重放不能重复入箱。（**2026-12-11 修正**：2026-12-03 起
   `user_mail` 与 `user_item` **同库同分片** `user_z<originZoneId>`，不再是「邮件与物品不在同一个库」；
   领取判重靠 `user_item_command` 的 `mail:<userId>:<mailId>` 键，见 `db/schema/20-user_z.schema.sql`。）
4. **「吃掉」溢出也必须留记录**：`clamp` 允许设计上损耗，但**不允许静默丢弃** ——
   每次截断都要在 `user_item_ledger` 写一行结构化记录（应发、实发、溢出量、原因、`commandId`），
   否则「发少了」这件事事后无法区分「策略如此」与「写漏了」。`reject` 同理记拒收原因。

`ItemGrantPlanner` 还要能处理两种非正常输入：**持有量已超上限**（并发多发、或策划调低了上限）
时按「剩余空间 0、全部溢出」处理并**不报错**；**负数欠款**时剩余空间 = 上限 - 负数，
即先还债再计入。两条都有用例（`ItemGrantPlannerTest`）。

配置后续增加版本/摘要标识，加载时完整校验，成功后一次替换不可变目录。
一笔命令固定一份目录；GM 的预览不是最终校验，执行方必须核对目标服的实际定义版本。
版本不符时重新预览/确认，不把新规则下的结果冒充原审批内容。
热更新失败保留旧版并明确报告；不对一部分物品用新版、一部分用旧版。

GM 第一版显示定义版本和差异、支持提交配置变更建议；不直接改持有表，也不承诺在界面点保存
就同步改变所有游戏进程。是否增加配置编辑、审批和发布中心另按实际需求推进。

### 4.3 定义层与运行期之间还缺一层（2026-12-11 核对）

`ItemDefine` 有 `storage`（row / ledger）与 `overflow`（clamp / mail / reject / convert），
`ItemCatalogFile` 也能解析并校验这些键；但**运行期没有任何物品命中它们**：

- 运行期目录是 `JsonlItemCatalog`，两个定义来源都用四参构造 → 全部是 `ROW + CLAMP`
  （`CurrencyItemSource` / `StuffItemSource`）；
- `ItemGrantPlanner`（§4.2 里那个「算出 clamp / mail / reject / convert 结果」的纯计算）
  在 `mainserver` / `gm` / `crossserver` 主源码里**没有调用方**，只有它自己和测试；
- 因此写路径碰到上限只有一种行为：整笔 `EXCEED_LIMIT`（`UserItemService.plan`），
  clamp、转邮件、折算溢出**都不会发生**；
- 连带后果：没有定义会命中 `LEDGER`，`user_item_ledger` 在运行期**没有写入来源**
  （审计流水实际为空），而 `EngineRuntimeExtension` 仍然装配了流水日志与刷库步骤。

**2026-12-11 裁决（选择「接进运行期」，不删配置承诺）**：保留 `storage` / `overflow` 的语义，
把定义接进 JSONL 目录并让写路径真正命中策略。落地清单（按依赖顺序）：

| 步骤 | 内容 | 完成判据 |
|---|---|---|
| A1 | `CurrencyItemSource` / `StuffItemSource` 读入 `storage` / `overflow` / `target` / `ratio`，目录从 `ROW + CLAMP` 变为按定义取值 | 目录能读出每类物品的实际策略；非法组合仍在启动期报行号 |
| A2 | `UserItemService.plan` 改调 `ItemGrantPlanner`；`EXCEED_LIMIT` 只保留给 `reject` 与未配策略的兜底 | 溢出按 §4.2 表发生；`ItemGrantPlanner` 在主源码有真实调用方 |
| A3 | 溢出记录写 `user_item_ledger`（复用现有审计表）：`clamp` / `reject` / `convert` 的应发、实发、溢出量、原因 | 每种策略都有真库用例断言溢出记录「不多一条、不少一条」 |
| A4 | `mail` 溢出按 `commandId` 唯一键入箱，重放不重复 | 同一 `commandId` 重放两次 → 只入箱一封 |
| A5 | `storage = ledger` 的物品恢复流水写入来源 | `user_item_ledger` 不再只由测试写入 |

A1–A3 是「配了不生效」的修复主体；A4 依赖邮件投递链路（见 `mail-delivery-design-2026-11-27.md`）；
A5 可与 A1 同批。在 A2 落地前，§4.2 的溢出策略表仍属**设计**，运行期行为仍是整笔 `EXCEED_LIMIT`。

> **2026-12-11 落地（A1–A5）**：上面「运行期没有任何物品命中它们」一段已过期，逐条改成了：
> - **A1**：`CurrencyItemSource` 把「超出上限发邮件」翻成 `MAIL`（没勾 / 无上限退化成 `CLAMP`），
>   `StuffItemSource` 仍是 `CLAMP`。**偏差**：`currency.jsonl` 没有「存储形态」列，所以形态不是从
>   配置读的，而是落在类型包里（货币 `LEDGER`、材料 `ROW`，理由见 `ItemStorageMode` 与
>   `CurrencyItemSource` 的注释）。
>   **2026-12-11 补列后已修正**：`currency` 表新增 `overflowPolicy` / `overflowTarget` /
>   `overflowRatio` 三列（Luban schema + Excel + 服务端产物 + `CurrencyConfig` 同步），
>   `reject` / `convert` 因此可以通过配置声明并在运行期生效；`overflowPolicy` 留空时仍回落到
>   旧的「超出上限发邮件」推断，现有 188 行产物无需改写。三列的合法组合与 `convert` 目标是否
>   存在，由 `ItemConfigTables` 在启动校验期逐行报出（与安装期同一解析入口）。
> - **A2**：`UserItemService.plan` 改调 `ItemGrantPlanner`，写路径按「实发 / 溢出 / 去向」写；
>   `EXCEED_LIMIT` 只剩 `reject`、本进程没有邮箱时的 `mail`，以及「一件都没落地」。
> - **A3**：溢出记录进 `user_item_ledger`（`LedgerRow` 加 `Requested / Granted / Overflow / Policy /
>   Remainder`，表用幂等补列）；命令里没有审计物品时走 `ItemAuditStore.recordOverflow`。
> - **A4**：`mail` 溢出在写余额**之前**投递（`(userId, sourceCommandId)` 唯一键判重，
>   `sourceCommandId` = `changeSetId`），一条命令最多一封；`MAIL_CLAIM` 不转邮件（附件留在原邮件里）。
> - **A5**：货币声明 `LEDGER`，`user_item_ledger` 因此在运行期有了写入来源（不再只由用例写入）。

### 4.4 同用户兑换：两个事件，不是一个「混合正负」的命令（2026-12-12）

兑换（扣 A 得 B）由 `UserItemExchangeService` 组合实现，**物品层没有新增兑换代码**，
也没有新增表或状态机。理由先摆在前面：

- **物品层的命令方向是整批一个**（`grant` 全加、`reduce` 全减），一条命令里写正负没有表达方式；
- **判重是二值的**（`user_item_command` 只回答「这条命令做过 / 没做过」）。一条能混合正负的命令
  一旦中途失败，留下的半成品**没有任何记录能描述** —— 既不知道该补哪一半，也不知道该退哪一半。

所以兑换 = **两条各自幂等的命令**：`<exchangeId>:d`（扣，`ItemChangeReason.EXCHANGE`）与
`<exchangeId>:g`（发，同一原因）。**兑换单不落库，命令记录本身就是兑换单**：
「扣了没发」= 命令表里只有 `:d` 没有 `:g`，运维按 `<exchangeId>:%` 一查即得。
代价与命令记录同源：**保留期必须覆盖允许的重试窗口**，否则 `:d` 被清掉后重试会被当成新命令、重复扣。

执行顺序（每一步都写在 `UserItemExchangeService` 的注释里，这里只记为什么）：

| 步骤 | 做什么 | 为什么在这个位置 |
|---|---|---|
| 1 | 先查两侧命令记录；**两侧都命中就直接返回 `COMPLETE`** | 「余额够不够」会随余额变化，放在后面会把**已经做完的单子**判成 `NOT_ENOUGH`；定义是否停用也会随配置变化，走预检会把做完的单子判成 `DEDUCTED_ONLY`（玩家会被重复要求补偿）。重试的唯一合法动作是「补没做的那一步」，不是重新求值 |
| 2 | 发放侧定义预检（不存在 / 停用） | 配置错误重试无用，必须在扣减**之前**挡住，否则玩家白扣 |
| 3 | `reduce` 扣减 | 内部先校验整批持有量，再逐项扣 |
| 4 | `grant` 发放 | 溢出按定义策略处理（§4.2） |

结论不是单个 `ItemResult`，而是 `ItemExchangeResult`（`COMPLETE` / `REJECTED` / `NOT_ENOUGH` /
`DEDUCTED_ONLY`）—— **「扣成功、发失败」必须被调用方看见**：折成 `SUCCESS` 等于宣称整单完成，
折成失败等于宣称什么都没写，两种折法都会让资产对不上。

**失败窗口与补偿**：第 3 步成功、第 4 步失败（或中间崩溃）→ `DEDUCTED_ONLY`，
**按同一 `exchangeId` 重试只补发、不重复扣**。不做「发不出去就把扣的退回去」的自动补偿 ——
补偿本身又是一条可能失败的物品命令，会把「一个半成品」变成「两个半成品」；
能自动闭合的只有**重试同一份意图**。要不要退、退多少是业务判断，这正是 §13.8
「游戏服不开事务」的代价。

**不预判发放上限**：`reject` 类的上限能否通过，取决于执行那一刻的余额；在扣减前复制一遍
`ItemGrantPlanner` 的策略会与真实现漂移，漂移的表现是「预检说能发、实际发不出」——
比不预检更糟。所以这里如实回报 `DEDUCTED_ONLY`，不假装原子。

首版用例见 `UserItemExchangeServiceTest`（现 13 条）：不凭空增减、不足不写、扣了没发按同一单号重试只补发、
发放被拒不回滚且重试不重复扣、定义问题在扣减前挡住、已完成单不因定义后来停用而改判、同单号换载荷被拒、
单号形态在写之前就拒。

**2026-12-12 续作：内部 RPC 与整单意图绑定**。新增 `user.item.exchange`
（`UserItemExchangeContract` / `ItemExchangeCodec` / `PeerItemExchangeOperation`），
仅面向内部玩法/业务调用方，**未接 GM、未接具体玩法**。请求由调用方携带 `exchangeId`
（≤62 字符）、`userId` 与扣/发两张清单，原因固定 `EXCHANGE`；入站经 `UserItemWriteGate`
在用户 Actor 或同一 userId 的分片锁内串行执行，不沿用 GM 离线发放的邮件分支。
应答保留 `COMPLETE` / `REJECTED` / `NOT_ENOUGH` / `DEDUCTED_ONLY`，并新增：
- `CONFLICT`：同一单号的整单意图与已记录内容不同；此前可能已有扣减，不能当成「未执行」；
- `NEEDS_RECONCILE`：旧记录不足以证明原发放清单，或 `:g` 在而 `:d` 缺失，禁止自动重做；
- 超时 / Actor 繁忙 / 未分类运行期异常仍由互调层表达为**结果未知**，不折成确定未执行。

同时修正了首版「半成品重试只验 `:d`、无法发现 `:g` 被换」的缺口：新版把**扣 + 发的整单摘要**
存入 `:d` 的 `PayloadDigest`，`:g` 仍存发放侧摘要，普通 grant / reduce 的摘要口径不变，
**不需要改表**。因此：
- 新版 `:d` 成功后，更换任一侧清单都会得到 `CONFLICT`；
- 两侧都已存在的历史完成单仍按原两侧摘要验放；
- **旧版仅扣减摘要且 `:g` 缺失的未完成单不能自动补发**：无法从现有记录还原原发放清单，
  必须按 `<exchangeId>:d` / `:g` 与审计流水人工核对。此类单在真实生产中是否存在，
  上线前应先按命令 id 的 `:d` / `:g` 配对排查（注意 `user_item_command` **没有 `Reason` 列**，
  不能直接按 `Reason='EXCHANGE'` 筛；`user_item_ledger.Reason` 只能作为有审计行时的辅助证据）。

**2026-12-12 续作：ITEM02 读侧字段**。`ItemSnapshotReply` 升到线格式 v2，新增
`revision` / `revisionScope` / `online` / `userExists`，GM 视图与物品页同步展示：
- 生产路径从 `SnapshotItemStore.snapshots().getVersioned` 一次取同一不可变 `ItemSnapshot`
  与版本，`source=owner`，不再按货币/道具分别读取后拼出可能跨版本的响应；
  `revision` 随本进程每次缓存更新 +1，首次加载为 0，**不是持久化修订或乐观锁 ETag**；
- `online` 来自 `UserService.isOnline`；在线用户直接判定 `userExists=true`，离线才查
  `userdata`。查询异常让整个快照失败，不会被吞成 `false`；未装配目录时两个字段为 `null`；
- 旧四参构造保留，v2 编码器同时接受 v1 应答并把新字段解为 `null`。滚动发布应**先升 GM、
  再升游戏服**：旧 GM 解码器不能读 v2；
- **仍未做**：跨重启/跨进程持久化修订号（需要 `user_item` 修订列或等价提交协议），
  以及基于该修订的条件读/写。

**2026-12-15 决策记录：跨重启持久修订号暂不实施（有触发条件，不是永久结论）**

结论：当前不实施，也不每次重新评估；满足下列任一触发条件时再重新评审。

依据（2026-12-15 核对代码）：现有三处修订号消费者都不依赖跨重启的值。
GM 快照只是展示字段（`revisionScope=cache`）；预览新鲜度用 `PreviewGuard` 的
`cacheInstanceId`（`ItemRuntimeIds` 每次进程启动生成新 UUID）+ `cacheRevision`，
重启后必然不匹配并回 `PREVIEW_STALE`，要求重新预览，不会用旧预览误发；
写命令判重走 `user_item_command` 的 `commandId`，与修订号无关。
并发与归属由用户 Actor 串行化、离线分片锁与 placement 归属栅栏承担。
因此重启后最坏结果是审批人重新预览一次，不会错发或重发。

重新评审的触发条件（任一出现）：
1. 出现跨重启或跨进程的条件读/写需求（例如 GM 或外部系统「读到版本 V 再改回」的乐观锁）；
2. 落库写回需要防止旧主覆盖新值（归属交接存在旧进程仍在刷库的窗口）；
3. 业务要求预览在进程重启后仍然有效（目前是刻意作废的）。

实施时的形态约束：在 `user_item` 加修订列，与余额在**同一条 UPDATE** 中推进并校验
（`SET Amount=?, Revision=Revision+1 WHERE … AND Revision=?`），由数据库推进修订；
不单独建修订表，也不把修订号兼作幂等键（幂等仍按 `commandId`）。

**2026-12-22 范围裁决**：当前由 GM 发放（在线库存 / 离线邮件）满足物品发送需求。GM 兑换受理与 GM 扣减/删除不纳入当前产品范围；后者不能保证物品余额与命令记录原子提交。已有 `UserItemExchangeService` / `user.item.exchange` 仅保留为内部基础能力，不开放 GM，也不接入无明确需求的玩法调用方。余额与命令结果共同持久化提交边界依 2026-12-11 决策作为已接受限制，不是本期门槛。

## 5. 持久化与原子性：这是写功能的门槛

**目标**：单用户一次已承诺为原子的物品变更，库存全部成功或全部不变；
重复请求返回原结果，同键不同载荷拒绝。不能靠「先校验完」冒充原子提交。
`commandId` 是持久业务操作标识，区别于一次 HTTP/RPC 尝试的 traceId。

游戏服不引入显式事务的约束保持。当前逐物品增量 SQL 无法同时解决多物品原子性、
持久幂等和提交结果，不能在它旁边补写一张去重表就宣布完成。

**建议先验证的存储方案**：单用户带修订的库存快照，将本次命令的身份、载荷摘要及结果纳入同一
原子条件提交，条件包含预期修订和所有者代次。候选状态在内存计算成功后才能尝试提交，
数据库分配/推进修订；旧版本不能覆盖新版本。它适合验证同用户兑换，不延伸到跨用户转账。

该方案目前是实验候选，**不是已确定的新表结构**。必须测每用户快照大小、写放大、热点用户、
幂等结果保留成本与恢复时间。保留期之外的旧命令必须可识别并拒绝/核对，不能删记录后当新命令执行。
若快照方案不满足业务容量，重新选择存储边界；不悄悄改成多步写，也不通过移动类名绕开事务约定。
存储实验未闭环时，只交付查询和离线演算，不上线财产写入口。

**2026-11-25 实测更新（下面这几条覆盖上面的「快照方案」候选）**：

- 选定方向改为**追加流水 + 命令幂等键进唯一键**（单条多行 INSERT 原子、重放撞键可识别），
  压缩用「快照 + 水位」，读 = 快照 + 增量；六种方案的对照与数字见
  `reliable-delivery-design-2026-11-24.md` §3.2.1–§3.2.2；
  **（2026-11-26 修正：余额权威在 `user_item`，流水只做审计；「压缩 / 快照 + 增量」作废）**
- **容忍度已经定了**（同文件 §3.2.4）：**负库存禁止**；离线批量改数据放**停服脚本**；
  绕开 actor 的批量任务用「单进程单任务 + 只处理本进程数据」或分布式锁；
  跨进程移交必须**先夺权再写**；
  **（2026-11-27 修正：「多发允许」只在跨进程成立）** 同一进程内已由 `UserItemWriteGate`
  按用户串行化，上限实测守得住：8 线程 × 25 次对同一用户发上限 100 的物品 → 成功 **100**、
  余额 100、命令记录 100（去掉串行化同一用例 → **104**，即 §3.2.3 实验 G 的现象在真实写路径上复现）；
- ~~**由此出现一个未解问题**：流水表里余额是 `SUM(Delta)` 派生的，**没有一行挂得住
  `WHERE Amount >= ?`**，扣减因此失去防负数的闸门~~ —— **2026-11-26 已消解**：
  余额在 `user_item`（每用户每物品一行），扣减直接 `UPDATE ... WHERE Amount >= ?`，
  `affectedRows = 0` 即不足；不再需要「发放与扣减用不同存储形态」。

> **2026-12-11 注**：上面这条在 2026-12-03 之后不再准确 —— 运行期余额由 `SnapshotItemStore` 在缓存上加减，
> 防超发靠 `UserItemWriteGate` 的用户串行化（在线 Actor / 离线分片锁），不再有 `WHERE Amount >= ?` 的数据库闸门；
> 条件更新只出现在 `user_item` 的整行绝对值写回，且不承担上限校验。

**2026-11-26 实施进度（按同日修正）**：`user_item_ledger` 只做审计
（`mainserver` 的 `JdbcItemAuditStore`，只 `record` 追加，7 条真实库用例）；
余额仍由 `ItemStore` 写、读路径只读 `user_item`；`UserItemService` 在余额之外为声明审计的物品
记流水（命令 id = `changeSetId`），12 条服务层用例。**不做**「压缩 / 快照 + 增量」。

> **2026-12-11 注**：上面这些类名是 2026-11-26 的实现。2026-12-03 起 `JdbcItemStore` / `BufferedItemStore` /
> `BufferedItemCommandRecordStore` / `BufferedItemAuditStore` / `ItemWriteBuffer` 已删除，换成
> `SnapshotItemStore` + `JournalItemCommandRecordStore` / `JournalItemAuditStore` + `ItemFlushTarget`；
> 三张表与「余额 → 命令记录 → 流水」的顺序不变，见 `storage-modes.md`。

**2026-11-26 补充：判重与审计拆成两张表**。原来打算用流水唯一键判重，
但流水只覆盖 `storage = ledger` 的物品 —— 纯余额形态在流水里一行都没有，
用流水判重会**漏掉这类命令**（重试会重复加钱）。所以拆分：

| 关注点 | 表 | 适配器 | 谁在用 |
|---|---|---|---|
| 余额（权威） | `user_item` | `SnapshotItemStore` | 读路径、上限校验（2026-12-03 起缓存权威、定时整行写回） |
| 判重 + 结果 | `user_item_command` | `JournalItemCommandRecordStore`（原 `JdbcItemCommandRecordStore`，2026-12-03 改为只追加日志） | `UserItemService` 每个写入口先查 |
| 审计 | `user_item_ledger` | `JournalItemAuditStore`（原 `JdbcItemAuditStore`，只追加） | 只追加，供对账 |

写路径：判重 → 写余额 → 追加流水 → 记命令记录（只记成功）。
刷库顺序：余额 → 命令记录 → 流水（先让判重依据落地，再补审计）。
`UserItemService` 现在用**两份命令视图**：给流水的只含审计项（`auditedCommand`），
给判重/记录的含全部物品并按方向补符号（`fullCommand`）—— 混用会让流水里出现
不该有的余额项，也会让纯余额命令拿不到判重身份。
敏感性验证（1:1）：去掉 `replayResult` 判重后，`同一条命令重试不重复写余额` 报
`expected:<5> but was:<10>`、`同一个命令身份换了载荷时抛冲突` 同时红；还原后 59 条绿。


### 5.1 两种物品存储形态并存（2026-11-25 用户定；2026-11-26 修正语义）

> **2026-11-26 修正（用户定案，覆盖下面形态 L 的描述）**：**余额永远在 `user_item`（权威）**；
> `user_item_ledger` **只做审计** —— 单独保留、**不汇总、不压缩、不清理**；
> 形态只决定「要不要在余额之外另外记一条审计流水」。
> 所以下面形态 L 里的「余额由流水聚合得到」「读 = 快照 + 增量」「压缩」这几条**作废**；
> 「命令幂等键进唯一键」「负数可解释」「流水可查」仍然成立。
> 两者不一致时**不自动裁决** —— 以谁为准由写这段代码的人按业务判断。
> 实现：判重与审计已拆成 `ItemCommandRecordStore`（`find` / `record`，表 `user_item_command`）
> 与 `ItemAuditStore`（`record`，表 `user_item_ledger`）；余额仍由 `ItemStore` 写。
> 性能方向（用户定）：**优先写缓存 + 定时批量刷库** —— 已实现（`BufferedItemStore` /
> `BufferedItemCommandRecordStore` / `BufferedItemAuditStore` + `ItemWriteBuffer`，
> `ItemStoreExtension` 按间隔批量刷；节奏自 2026-11-29 起由通用抽象 `misc.writebehind` 管理，
> 间隔是运营参数 `item.flushIntervalMs`，默认 1000ms、可热改；关服重试排空 + 落盘兜底）。
> **2026-12-11 注**：这段描述的 `BufferedItemStore` / `ItemWriteBuffer` 已随 2026-12-03 的写路径变更删除；
> 现在是 `SnapshotItemStore`（缓存权威）+ `ItemFlushTarget`（按间隔整行绝对值写回，顺序 余额 → 命令记录 → 流水），
> 节奏与运营参数不变。

**流水记录是流水记录，实际持有量记录表归持有量表。** 两者不是「选一个」，而是**两种物品方案**：
有的物品用「流水聚合得到总数」，有的用「单行记录持有量」，互不冲突 ——
但**每一种都必须自己把正确性说清楚**，不能依赖另一种的保证。

存储形态由**定义**（`ItemDefine`）声明，属于配置；同一 `(UserId, ItemType, DefineId)`
只能属于一种形态。**不能按行混用** —— 混了之后读路径不知道该信哪个数，
而且两种形态的幂等与防负机制不同，混用等于两边都不成立。切换形态必须走数据迁移。

#### 形态 L：流水聚合（`user_item_ledger`）

| 项 | 内容 |
|---|---|
| 表 | `(Seq 自增, CommandId, UserId, ItemType, DefineId, Delta, Reason, OccurredAtMs)`，唯一键 `(CommandId, ItemType, DefineId)` |
| 写 | 一条多行 `INSERT`（语句级原子） |
| 读 | **余额读 `user_item`（权威）**；流水不参与读 |
| 幂等 | **靠命令记录 `user_item_command`**（不看流水）：查到同命令同载荷 → 跳过余额写入；`record` 撞键说明并发重复 |
| 跨行原子 | **2026-12-12 起生产快照余额可跨类型整批发布**；流水仍是独立的多行审计 INSERT，余额与流水不在同一事务 |
| 负数 | **允许**：余额可以扣成负数（欠款）；前提是每条负向命令都带原因（`Reason`） |
| 上限 | 读余额写前算；**同一进程内**由 `UserItemWriteGate` 串行化后守得住（2026-11-27 实测 100/100），**跨进程**仍可被打破 |
| 适用 | 货币/积分这类需要完整审计、**需要能追扣到负数**的物品 |
| 代价 | 每次变更多一条 INSERT（审计）；余额与流水之间有一个「账少一条」的失败窗口（见 `db/schema/20-user_z.schema.sql` 注释） |

#### 形态 R：单行持有量（`user_item`，现有）

| 项 | 内容 |
|---|---|
| 表 | `(UserId, ItemType, DefineId) → Amount`（+ 可选的 `LastCommandId`） |
| 写 | 条件更新：`UPDATE ... SET Amount = Amount - ? WHERE ... AND Amount >= ?`（扣减）/ 条件累加（带上限）。**2026-12-11 注**：运行期已改为缓存加减 + 定时整行绝对值写回（`SnapshotItemStore`），这一行描述的是已删除的 `JdbcItemStore` |
| 读 | 一行一个值，最快 |
| 负数 | 允许（扣减不再需要 `WHERE Amount >= ?` 的闸门）；读取方仍要能处理负值 |
| 上限 | 可用条件更新严格守住（`Amount + ? <= Cap`），也可以按 §3.2.4 ③ 放弃严格性 |
| 幂等 | 行上 `LastCommandId` 只能挡住**最近一次**命令（§3.2.1 场景 C 的局限：`命令1 → 命令2 → 重放命令1` 会再执行一次）。**所以两种形态统一靠命令记录表 `user_item_command` 判重**（现为 `JournalItemCommandRecordStore`，已实现）；行上那个字段不承担判重职责 |
| 跨行原子 | **2026-12-12 起生产快照实现具备进程内整批原子性**；默认 `ItemStore` 兼容实现仍逐项写，不能据此宣称原子 |
| 适用 | 单物品兑换、读多写少、需要严格上限的限量品、以及**不需要逐条审计**的场景 |
| 代价 | 余额整批与命令/流水仍非同一持久化事务；幂等只有「最近一次」这一层；追扣到负数后，读取方要处理负值 |

#### 两种形态共同的硬要求

1. **命令身份一致**：`commandId` 是持久业务标识；重放必须返回**同一结论**，不能一次成功一次报错；
2. **负数仅限追缴透支，且必须可解释**：2026-12-13 起只有 `RECLAIM` 允许把余额扣成负数，
   正常消耗不足即拒绝；历史负余额可能来自旧规则。给定一个负数必须能列出导致它的命令与原因，
   列不出来的负数就是缺陷。**两种形态都靠 `user_item_command` 记命令**，
   L 另有 `user_item_ledger` 提供逐项审计；
3. **多行命令**：生产 `SnapshotItemStore.applyDeltas` 把一条命令的全部余额变化合并为一次不可变快照更新，任一项不足/溢出均不发布半批；默认 `ItemStore` 的逐项兼容路径不承诺原子。**这不是数据库事务**：余额、命令记录、流水之间的持久化提交边界仍按 §5；
4. **结果要能回答「哪来的、什么时候、对不对」**：来源（store/owner）、读取时刻、以及（将来）修订号；
5. **两种形态都要能对账**：L 的判据是「余额与流水能逐条对上」（流水是账、余额是权威，
   差异要能被列出）；R 的判据是「命令记录与实际变更一一对应」。没有对账手段的形态不能上线；
6. **读取方要能处理负值**：`amount > 0` 不能再当作「持有该物品」的判据。

存储实验未闭环时，只交付查询和离线演算，不上线财产写入口。

若先开放更小的单物品能力，同样要证明上限与持久幂等在提交边界成立；
不能以「一笔只有一件物品」为由省掉重复请求处理。可靠受理/重放流程见
`reliable-delivery-design-2026-11-24.md`，这里不重复维护。

## 6. GM 与跨服怎样使用

GM：登录鉴权 → 选择环境/目标用户 → 查询快照 → 预览变更 → 权限/审批 → 提交稳定命令 id
→ 通过 `server-rpc` 发给权威游戏服 → 查询结果与库存新修订。

跨服：可以计算结算所得的具体物品清单，但要把结算期次/业务流水作为命令身份的一部分，
交给用户所有者落库。跨服进程不因此获得直接更新用户库存的资格。

建议契约分开查询与变更：库存快照查询、用户物品变更、按命令 id 查询结果。
具体操作名在实现切片中冻结；不把 `ItemChangeContext` 这样的可变执行对象序列化到 RPC。
原始 SQL、类名、Runnable、任意 admin 命令字符串都不作为 GM 的业务请求载荷。

快照/结果包含 userId、完整物品键、库存修订、定义版本、数据来源、变更前后数量与业务原因。
调用者身份由服务端认证上下文产生，不能信任浏览器自报的 operator 字段。
返回 `COMMITTED` 成功定案后（当前在线为内存口径、不代表已刷库），客户端通知失败只导致重取快照，不重新执行资产变更。

### 6.1 按区服细分（2026-12-11 裁决纳入）

实际需求：**某些操作员只能管某些区服**。它与物品白名单（`GmItemScopePolicy` 按种类 / 定义 id）
正交，两者都要过。落地方式：

- **区服从 userId 解出，不查表、不依赖外部服务**：`originZoneId = userId / 10_000_000`
  （`ZoneUserIdCodec.originZoneIdOf`）。十进制前缀编码意味着**合服不改 id、不改表**，
  「按区服授权」因此天然稳定，不会因为合服把某操作员的权限悄悄换区；
- **配置维度**：`gm.security.operators[*].scope.zoneIds`（与 `itemTypes` / `defineIds` 并列，
  空 = 不限）。判定放进 `GmItemScopePolicy.check`、**在受理之前** —— 越权必须在写
  `gm_item_command` 之前变成 403，否则库里留下一条注定越权的意图，运维只看到一直 `UNKNOWN`；
- **重试同口径**：`/retry` 用命令自己的 items **与目标 userId** 再过一遍本类，
  防止低权限操作员知道 id 就能推进高权限命令；
- **非法 userId 直接拒**：`originZoneIdOf` 对非编码 id 抛异常，GM 侧转成 400/403，
  不放行「解不出区号就当不限」；
- **解码器下沉（2026-12-11 已完成）**：`ZoneUserIdCodec` 已从 `mainserver` 的 `zone.config` 移到
  `misc` 的 `com.zyd.game.misc.zone`（纯静态、无状态，语义不变）；`mainserver` 侧保留同名类做
  **纯静态委托**，一百多处调用点零改动 —— GM 因此不需要依赖游戏服包，也不会出现两份编码规则各自漂移。

配套用例：区内放行 / 跨区拒绝 / `zoneIds` 为空不限 / 非法 userId 拒绝 / 重试走同一校验。
**已落地（2026-12-11）**：`GmItemScopePolicyTest` 10 条（区服维度 4 条：区内放行、跨区 403、
只配区服不限制物品、解不出区号的 userId 拒绝，外加「未配区服时不解码」），`GmItemCommandController`
（受理 / 重试）与 `GmMailService` 三处调用点都已传入目标 `userId`。

## 7. 实施顺序与验收

| 编号 | 实施内容 | 前置与完成判据 |
|---|---|---|
| ITEM01 | 划分共享值对象与游戏服写实现，更新文档与可见性 | 先迁测试和调用面；GM 可编译使用共享模型，但不能拿到用户仓储；无生产双写过渡 |
| ITEM02 | 用户库存所有者、定义版本、只读快照与查询 RPC | ITEM01；用户不存在、离线快照、在线快照分得开；同用户查询与修改有一致修订。**进度（2026-11-25）**：查询 RPC 已通（`user.item.snapshot`，GM → 所有者 → 持久化，两进程实测见 `platform-results/2026-11-25_item02-read-rpc/`）；**2026-12-11 核对**：读侧已通，且写路径已改为「快照缓存即权威」；**2026-12-12 读侧补全**：已有 `revision`（仅 `cache` 进程内版本）、`source=owner`、`online`、`userExists`；**持久化修订号仍未做**（见 §4.4 末尾续作段） |
| ITEM03 | 原子持久化/幂等实验并改写服务 | ITEM02；重复、并发上限、同键改载荷、提交前后崩溃、响应丢失、旧所有者写入均有判据。**已实现**：余额权威 `user_item`、只追加审计 `user_item_ledger`、命令结果 `user_item_command`；判重、并发上限、生产 `SnapshotItemStore.applyDeltas` 的缓存内整批发布与崩溃对账 CLI 均有实现和测试。⚠️ 余额、命令、流水尚无共同持久化提交边界；2026-12-11 已接受对应崩溃窗口并以人工对账/补偿兜底，故该项作为已裁决限制而非当前施工门槛。 |
| ITEM04 | 单用户 GM 发放与同用户兑换基础能力 | ITEM03 + GM 权限/审计；预览不能被用作过期执行许可；一次命令只产生一次资产结果。**2026-12-22 当前范围验收完成**：GM grant 预览/二次确认、旧入口拦截、固定 retry 路径和 owner stale 守卫已实现；真库迁移重复执行成功，`JdbcGmItemCommandStoreTest` 8/8，mainserver 单模块全量 1360 条无失败；GM Web 构建、4 条 bundle 测试、mock API 浏览器检查均通过。2026-12-21 `mainserver -am` 全聚合 6104 tests / 0 failures / 0 errors / 164 skipped，`BUILD SUCCESS`。2026-12-22 真实页面派发 E2E 通过：离线用户只产生一封待领邮件、重复确认只执行一次、重复领取被拒；在线用户仅写一份库存/命令/GM_GRANT 流水；页面审计与截图核验通过，证据见 `platform-results/2026-12-21_item-e2e/dispatch-pass.log`。既有 GM 审批 C1–C5 单独保留。内部兑换服务与 `user.item.exchange` RPC 已交付（`<exchangeId>:d` / `:g`，结果含 `CONFLICT` / `NEEDS_RECONCILE`），但不接入 GM 或未指定的玩法调用方。按用户裁决，不实现 GM 兑换及 GM 扣减/删除；具体玩法调用仅由明确需求触发。持久化提交边界按 ITEM03 裁决接受，跨重启修订按 2026-12-15 触发条件暂缓，见 §4.4 与上方核对。 |
| ITEM05 | 持久批量、离线处理与实例类扩展 | 分别由真实需求启动；不把跨用户转移混入单用户写服务。**进度（2026-12-11）**：未启动；离线发放口径已定 —— GM 对离线用户走邮件，Actor 任务受理后下线允许执行完（见 §3.3），ITEM05 的离线范围收窄为邮件投递链路与批量任务 |

关键用例必须验证真实存储状态与恢复结果，不只看返回码：
同一用户被两条入口修改仍不超限；第二项提交失败不留下第一项；兑换不凭空增减；
相同命令重试、重启后重试都不重发；超时结果未知不能返回普通「不足」；
重复/过期定义与数值溢出明确拒绝；移包守卫覆盖大小写命名和依赖方向。

**验收判据现状（2026-12-11 核对）**：

| 判据 | 现状 |
|---|---|
| 同一用户被两条入口修改仍不超限 | ✅ `UserItemCapConcurrencyTest`（8 线程 × 25 次 → 100/100；去掉串行化 → 104） |
| 第二项提交失败不留下第一项 | ✅ **生产余额缓存路径成立（2026-12-12）**：`SnapshotItemStore.applyDeltas` 对一条命令的全部类型/定义增量一次计算、一次发布，第二项不足时第一项也不生效；`SnapshotItemStoreTest` 覆盖跨类型成功只推进一次版本、失败不写前项且版本不变。⚠️ **不是持久化事务**：默认 `ItemStore` 仍逐项兼容写入；余额与 `user_item_command` / `user_item_ledger` 不保证同一提交，ITEM03 的持久化提交边界仍未闭环 |
| 兑换不凭空增减 | ✅ 2026-12-12：`UserItemExchangeServiceTest` —— 成功的兑换在 `user_item_command` 留下 `<exchangeId>:d` / `:g` 两条记录，余额变化与之一致；定义问题一个字节都不写；不足时生产快照批量扣减不发布半批，扣了没发只留 `:d`，重试只补 `:g`。**注意**：判据成立的前提是命令记录保留期覆盖重试窗口（同下一行） |
| 相同命令重试不重发 | ✅ `replayResult` 判重（`user_item_command`） |
| 重启后重试不重发 | ⚠️ 有窗口：命令记录走只追加日志 + 定时刷库，刷库前崩溃会丢判重依据；**2026-12-11 裁决接受该窗口**：重放不撞唯一键、不产生冲突记录，**不能由对账自动发现**，靠人工比对余额与业务记录兜底；`storage-modes.md` §5 口径已同步 |
| 超时结果未知不能返回普通「不足」 | ✅ `ItemWriteUnknownException` + GM `UNKNOWN` 状态 |
| 重复/过期定义与数值溢出明确拒绝 | ✅ 目录校验 + `ItemGrantPlanner` 溢出用例；溢出策略已于 2026-12-11 接入运行期（§4.3 的 A1–A5） |
| 移包守卫覆盖大小写命名与依赖方向 | ✅ ITEM01 守卫用例 |


### 7.1 四项裁决的落地清单（按依赖顺序）

| 序 | 事项 | 依据 | 前置 | 完成判据 |
|---|---|---|---|---|
| D1 | GM 向**离线**用户发放改走邮件：受理时判定离线 → 只落 `gm_item_command` + `user_mail`，不触碰 `user_item` | 裁决 2 | 邮件投递链路（`mail-delivery-design-2026-11-27.md`） | 离线用户发放后 `user_item` 无变化、`user_mail` 有信；玩家登录领取后余额才变；同一 `commandId` 重放不重复入箱。**进度（2026-12-11）：已完成** —— 离线分支落在 `PeerItemGrantOperation`（受理时 `UserService.isOnline` 判定一次）：离线只写 `user_mail`（`sourceCommandId` 就是 `commandId`，靠 `Uk_User_SourceCmd` 幂等），`user_item` / `user_item_command` / `user_item_ledger` 零写入；应答 `COMMITTED + MAILED`，邮箱未启用回 `REJECTED + MAIL_NOT_AVAILABLE`（确定没执行，启用后重新受理）；新增 4 条用例，`PeerItemGrantOperationTest` 21 条全过 |
| D2 | 溢出策略接入运行期（A1–A5，见 §4.3） | 裁决 3 | A1 先于 A2；A4 依赖 D1 的邮件链路 | 目录能读出真实策略；`ItemGrantPlanner` 有真实调用方；`clamp` / `reject` / `convert` 各有一条真库溢出记录用例。**进度（2026-12-11）：已完成** —— `CurrencyItemSource` 解析出真实策略（配置列 `OverflowPolicy` / `ConvertTargetType` / `ConvertTargetId` / `ConvertRatio`），`UserItemService` 改为唯一调用 `ItemGrantPlanner`；`JournalItemAuditStoreTest` 新增 3 条真库用例（`clamp` 应发 3 / 实发 2 / 溢出 1，`reject` 应发 3 / 实发 0 / 溢出 3 且不连坐同命令其它物品，`convert` 应发 25 / 实发 2 / 溢出 23 / 余数 3），断言直接读 `user_item_ledger` 五列 |
| D3 | 溢出「吃掉」必须留记录（`user_item_ledger` 结构化溢出行） | 裁决 3 | D2 的 A2 | 每笔截断都有一行：应发 / 实发 / 溢出量 / 原因 / `commandId`；缺记录即视为缺陷。**进度（2026-12-11）：已完成** —— 溢出记录与物品形态无关：命令里有审计物品时溢出行与普通行按（类型, 定义 id）合并成同一行（唯一键 `(CommandId, ItemType, DefineId)` 不允许一行装两次），一个审计物品都没有时走 `ItemAuditStore#recordOverflow`；`JournalItemAuditStoreTest` 追加 `auditedItemOverflowMergesIntoOneRow`（LEDGER 物品溢出只留一行、`Requested/Granted/Overflow/Policy/CommandId/Reason` 六项齐全，同命令形态 R 物品照发但不入流水），全类 11 条真库用例通过 |
| D4 | GM 按区服细分（`scope.zoneIds` + `userId` 前缀解码，见 §6.1） | 裁决 4 | `ZoneUserIdCodec` 下沉到 `misc` | 区内放行 / 跨区 403 / 空不限 / 非法 userId 拒绝 / `/retry` 同口径。**进度（2026-12-11）：已完成** —— 解码器下沉 `misc`；`ItemScope` 增加 `zoneIds`（启动期校验区号范围）；`GmItemScopePolicy.check` 增加 `userId` 形参并在物品校验前先判区服；受理 / 重试 / 邮件三处入口全部改传 `userId`；10 条用例通过 |
| D5 | 重启重发窗口的人工兜底口径落成运维步骤 | 裁决 1 | 崩溃窗口对账 CLI（已交付） | 手册写明「对账 CLI 查不出重复」这一限制与手工比对步骤；客服补发前先比对余额与业务记录。**进度（2026-12-11）：已完成** —— `user-guide.md` §3.5「崩溃窗口只读对账」之后新增「它查不出的一件事：崩溃后的重复发放」，含非正常停机后的人工比对步骤、客服补发前的判定顺序、补发必须沿用原 `commandId`，并明确区分「重启」与「崩溃」 |

顺带修复（不属四项裁决，属角色细分的副作用）：`GET /api/gm/item-commands` 原本整条路径要求
`GM_OPERATOR`，导致纯 `GM_VIEWER` 也看不到命令历史；**2026-12-11 已修** —— 按方法拆分后读接口
落到 `/api/**` 的 `GM_VIEWER`，写接口保持 `GM_OPERATOR`。

**本次规划未承诺**：已经完成库存所有者、幂等发放、可靠转账、完整背包或自有 GM。
已有单测与 SQL 往返是原型证据，不能替代上述验收。