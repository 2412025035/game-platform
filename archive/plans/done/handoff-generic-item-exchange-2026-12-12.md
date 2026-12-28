# 交接：通用物品系统 · 同用户兑换（2026-12-12）

> **读者**：换到另一个 IDE / 另一个会话继续做通用物品系统的人（以及我自己下一次接手时）。
> **状态（2026-12-26 归档）**：本篇已收口并移入 `archive/plans/done/`。兑换功能**代码 + 用例 + 文档**均已交付并跑绿；
> 按 2026-12-22 用户范围裁决，内部兑换服务/RPC 保留但不接入 GM 或无明确需求的玩法调用方，GM 兑换/扣减/删除不做。
> 下文为历史交接记录，不再是待办施工任务。
> **唯一出处**：设计与取舍以 `archive/plans/done/generic-item-system-2026-11-24.md` §4.4 为准；
> 本文只记「交接必须知道的事」，不复制设计论证。

> **2026-12-12 二次接手更新（优先于下文旧状态）**：兑换已随 `bb6f975` 提交；此后又增加了
> 内部 RPC `user.item.exchange`（契约 / codec / `PeerItemExchangeOperation` / 组合根登记），
> 但**仍未接 GM 或具体玩法调用方**。同时修复了首版半成品无法绑定发放清单的问题：
> 新版 `:d` 保存扣 + 发的整单摘要；旧版仅扣减摘要且 `:g` 缺失的未完成单会回
> `NEEDS_RECONCILE`，不能自动补发。验证命令仍需 JDK 25（本机
> `C:\Users\Zyd\.jdks\openjdk-25.0.2`）。下文「没有 RPC」「尚未提交」「11 条用例」等表述
> 仅为首次交接时的历史快照，最新语义见设计文档 §4.4 的 2026-12-12 续作段。
>
> **2026-12-12 第三次更新**：ITEM02 读侧已补 `owner` / `online` / `userExists` /
> `revisionScope=cache`（持久化修订仍未做）；ITEM03 的**生产快照余额**已通过
> `SnapshotItemStore.applyDeltas` 实现一条命令跨类型整批发布，失败不留前项；
> 默认 `ItemStore` 兼容实现仍逐项写，余额与命令/流水也仍非同一持久化事务。
> 下一步优先项因此是：持久化修订与提交边界（若确有需求）、GM 兑换受理/审批，
> 而不是重复实现上述读字段或缓存批量原子。

> **2026-12-22 用户范围裁决（优先于本文其他建议）**：当前 GM 物品发放（在线库存、离线邮件）已满足需求；不实现 GM 兑换或扣减/删除类操作，因资产减少的原子性无法保证。已交付的内部兑换服务/RPC 保留，但不接入 GM 或无明确需求的玩法调用方。下方“下一步”清单仅作历史交接，不是当前施工任务。

## 1. 一句话状态

兑换 = **两条各自幂等的物品命令**（`<exchangeId>:d` 扣、`<exchangeId>:g` 发），
由 `UserItemExchangeService` 编排。物品层没有新增兑换代码、没有新增表、没有新增状态机，
**兑换单就是 `user_item_command` 里那两行**。11 条用例覆盖全部语义判据，全绿。

## 2. 交付物清单

| 文件 | git 状态 | 作用 |
|---|---|---|
| `misc/src/main/java/com/zyd/game/misc/item/ItemChangeReason.java` | `M` | 新增 `EXCHANGE` 常量：兑换两侧共用，独立统计口径 + 两侧配对的可查证据 |
| `mainserver/src/main/java/com/zyd/game/gameserver/user/item/ItemExchangeResult.java` | `A` | 兑换结论（`COMPLETE` / `REJECTED` / `NOT_ENOUGH` / `DEDUCTED_ONLY`）；`nothingWritten()` 只在真没写时为真 |
| `mainserver/src/main/java/com/zyd/game/gameserver/user/item/UserItemExchangeService.java` | `A` + 后续 `M` | 兑换实现：查两侧记录 → 发放定义预检 → 扣 → 发；`deductCommandId` / `grantCommandId` 静态方法供对账使用 |
| `mainserver/src/main/java/com/zyd/game/gameserver/user/item/package-info.java` | `M` | 说明「兑换为什么放在写侧包而不是玩法包」 |
| `mainserver/src/test/java/com/zyd/game/gameserver/user/item/UserItemExchangeServiceTest.java` | `A` + 后续 `M` | 11 条用例 |
| `archive/plans/done/generic-item-system-2026-11-24.md` | `M` | 新增 §4.4；更新 ITEM04 进度、§4 初始操作表、§7「兑换不凭空增减」判据 |
| `archive/history/plan-status.md` | `M` | 该文档状态行里的「兑换未做」已改为「已交付」 |

**没有改动**：`UserItemService`（grant / reduce / transfer）、`ItemGrantPlanner`、任何 SQL / 表结构、
任何 RPC 契约。兑换完全建立在既有能力上 —— 这是本次交付最重要的性质，改动面越小越好。

## 3. 语义契约（这些是判据，不是建议）

1. **两条命令、两个命令 id**：`<exchangeId>:d` / `<exchangeId>:g`，原因都是 `EXCHANGE`。
   单号由**调用方**给，最长 62 字符（`user_item_command.CommandId` 是 64，后缀占 2）。
2. **执行顺序**：先查两侧命令记录 → 发放侧定义预检（不存在 / 停用）→ 扣减 → 发放。
3. **两侧都命中就直接 `COMPLETE`**，不再走预检、不再读余额。重试的唯一合法动作是
   「补没做的那一步」，**不是重新求值**：余额变了会误判成 `NOT_ENOUGH`，
   定义后来被停用会误判成 `DEDUCTED_ONLY`（已有一条用例专门守这个）。
4. **不预判发放上限**：`reject` 类上限能否通过取决于执行那一刻的余额；在扣减前复制一遍
   `ItemGrantPlanner` 会与真实现漂移，漂移表现是「预检说能发、实际发不出」。
5. **不做自动补偿**：扣了发不出去就退扣，是把「一个半成品」变成「两个半成品」。
   只能按同一单号重试闭合；要不要退、退多少是业务判断。
6. **载荷不可换**：同一单号配不同清单 → `ItemCommandConflictException`（沿用物品层口径）。
7. **`DEDUCTED_ONLY` 不许被静默吞掉**：玩家已经少了东西、还没拿到东西，必须让调用方看见。

## 4. 怎么验证（换 IDE 后第一件事）

```powershell
# 只跑兑换用例（快，11 条）
mvn -q -pl mainserver -am test "-Dtest=UserItemExchangeServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false"

# 跑整个物品面（过滤后各模块全绿：server-rpc 23 条、mainserver 160 条，其中 10 条缺省跳过）
mvn -pl mainserver -am test "-Dtest=UserItem*,Item*,*Item*Test" "-Dsurefire.failIfNoSpecifiedTests=false"
```

**必须带 `-am`**：只写 `-pl mainserver` 会用本地仓库里**旧的** `misc` jar 编译，
报「找不到符号 `EXCHANGE`」「找不到符号 `ZoneUserIdCodec`」—— 那不是代码坏了，是没带上游模块。

**2026-12-12 实跑结果**：兑换用例 11/11 通过；物品面 `BUILD SUCCESS`（mainserver 160 条 0 失败）。

## 5. 历史建议（已由 2026-12-22 范围裁决暂缓）

1. **接调用方**（最可能的下一步）。当前 `UserItemExchangeService` **没有任何生产调用方**：
   没有 RPC（`user.item.exchange` 不存在）、没有 GM 接口、没有组合根装配。接之前先定两件事：
   - **单号由谁生成**：必须由调用方生成并随请求携带（服务端自增 / 时间戳会让重试拿不到同一单号，
     兑换就退化成「可能重复扣」）；
   - **调用位置**：必须在目标用户的串行上下文（Actor / 会话 lane）里。两步之间被同用户其它写入
     插入，会让发放按更少的余额算上限、或让扣减按更少的余额判不足。
2. **GM 侧兑换入口要先做审计/审批**：GM 现在只有 `gm_item_command`（grant / reduce 受理记录），
   兑换没有受理记录 —— 直接开 GM 兑换会绕过受理状态机与越权校验（`GmItemScopePolicy`）。
   建议先做预览 / 审批流，再开 GM 兑换。
3. **ITEM02 剩余三个契约字段**：`ItemSnapshotReply` 只有 `userId / source / readAtMs / rows`，
   缺修订号、在线快照标识（`SOURCE_OWNER` 未实现，实际只回 `store`）、用户存在性区分
   （「无库存行 ≠ 用户不存在」）。
4. **ITEM03 两条红判据**（与兑换同源、不是兑换引入的）：
   多物品命令不留半成品（逐项 `store.add` / `subtract`，无跨项原子）；
   重启后重试不重发（命令记录定时刷库，刷库前崩溃丢判重依据 —— 2026-12-11 已裁决接受，
   靠人工兜底，`storage-modes.md` §5 已同步）。
5. **ITEM05**：未启动（离线发放已收窄为邮件投递链路）。

## 6. 禁区（下一个人最容易踩的）

- ❌ 把两条命令合成一条「混合正负」的命令。判重是二值的，混合方向的半成品**没有任何记录能描述**。
- ❌ 在扣减前复制 `ItemGrantPlanner` 的策略做上限预判（漂移比不预检更糟）。
- ❌ 加自动补偿（退扣）。补偿本身又是一条可能失败的物品命令。
- ❌ 给 `exchangeId` 加服务端生成的自增 / 时间戳 / 请求 id。
- ❌ 在非用户串行上下文里调用。
- ❌ 缩短 `user_item_command` 的保留期：`<exchangeId>:d` 被清掉后重试会被当成新命令、**重复扣**。
- ❌ 复用 `CONSUME` / `ACTIVITY_REWARD` 当兑换原因（统计口径会被污染，且两侧配对失去标识）。

## 7. 工作区状态（重要）

- **最后一次提交**：`40fb6ca`（登录网关改名 loginserver 等）。**本次兑换工作尚未提交**。
- 工作区里**有大量与本次无关的未提交改动**（`user/` 生命周期、`record/` DAO、`zone/placement`、
  `ops-toolkit`、`log4j2*`、`scripts/init-local-db.ps1`、未跟踪的 `config-cache/` 等）。
  它们来自同一工作区里更早的工作，**不要顺手一起提交**。
- 与本次相关的改动只有上表 7 个文件；其中 `ItemExchangeResult.java` /
  `UserItemExchangeService.java` / `UserItemExchangeServiceTest.java` 是 `A`（已 add 未 commit），
  其余是 `M`。

## 8. 已知红灯：`mvn test` 全量在 engine 模块失败（**不是本次引入**）

- 用例：`engine/src/test/java/com/zyd/game/engine/LegacyXtNamingTest.java#noSourceUsesTheLegacyXtPrefix`
- 报错：命中 2 处 —— `platform-results/2026-10-30_T05-D/00-before/` 里的
  `XtLifecycleProbe`、`XtLoginClient`（那是「改动前」的源码快照，**故意**保留旧名字）。
- 原因：该守卫的注释写明要排除 `platform-results/`（证据目录），但代码里排除的是
  `platformRoot.resolve("results")`；本工作区的证据目录叫 **`platform-results/`**（已被 `.gitignore`），
  所以被 `Files.walk` 扫了进去。注释与代码的路径字面不一致。
- 影响：**全量 `mvn test` 红**，物品面不受影响（上面的过滤命令不含该用例）。
- 三个选项（本次未动，不属于物品任务）：把守卫的排除路径同时覆盖 `platform-results`；
  或把本地证据目录改名 / 移走；或把快照改成 `.txt`（会失去「可直接还原」的价值，不推荐）。

## 9. 文件位置索引

| 想做什么 | 看哪里 |
|---|---|
| 兑换的设计取舍与执行顺序表 | `archive/plans/done/generic-item-system-2026-11-24.md` §4.4 |
| 写路径不变量（快照 + 只追加日志） | `docs/reference/storage-modes.md` |
| 发放 / 扣减 / 判重 / 溢出策略 | `UserItemService`、`ItemCommandDigests`、`ItemGrantPlanner` |
| 对账（按单号查两行） | `SELECT * FROM user_item_command WHERE CommandId LIKE '<exchangeId>:%'`；CLI 见 `ItemCrashWindowReconcileMain` |
| 全部验收判据现状 | `archive/plans/done/generic-item-system-2026-11-24.md` §7 末尾表格 |