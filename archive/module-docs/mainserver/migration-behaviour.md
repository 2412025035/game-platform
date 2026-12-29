# mainserver 迁移行为清单（T01 交付）

> **2026-11-17 更新：本文提到的旧引擎专属类（`MyRequestExecutor` / `UserExtension` /
> `AdminExtension` / 假人登录 / RMI）都已删除。** 当前入口与端口见 `own-engine-deployment.md`。
> 本文保留为当时的行为盘点记录。

日期：2026-10-28
任务：`docs/plans/todo/platform-refactor-plan.md` §T01（迁移行为与边界守卫）
基线：`archive/plans/done/baseline-2026-10-28-T00.md` + `platform-results/2026-10-28_T00-baseline/`

这份文档回答一个问题：**从 `server/pjc5-mainserver` 迁入时，哪些行为被保留、哪些被移除、
哪些明确「不支持」，每一处靠什么断言守着。** 没有断言的项单独列出，不假装已验证。

## 一、行为清单

| # | 行为点 | 处理 | 断言 / 证据 | 位置 |
|---|---|---|---|---|
| 1 | 登录后账号次数累加（`AccountDAO.incAccountLogin`） | **保留副作用**，并恢复「非关键」异常语义：单独 try/catch，失败只记日志 | 无自动化断言（`AccountDAO` 是静态 DB 门面，起它需要真实库） | `user/AbstractLoginRegistrar#doRegister` |
| 2 | 登录后四条业务上报（`MajestyBehavior` / `MajestyService` / `StatService` / `CKTDataCollectService`） | **移除**（标「业务接入点」） | `MigrationBoundaryTest` 禁 import 业务包 + 代码评审 | 同上 |
| 3 | 登出后四条上报 | **移除**（同上） | 同上 | `user/UserHandler#onUserLogout` |
| 4 | 登出时长计算的空值顺序 | **修复**：先判 `userData` 再取登录时间（原来先取后判，重复/部分注销会 NPE） | 无自动化断言（需要 `UserData` 与 DB） | `user/UserHandler#onUserLogout` |
| 5 | 军团 id（`UserOnlineRecord.ArmyId`） | **未提供该业务维度**：恒记 0 | 无断言；见 §三 风险 | `user/UserHandler` / `user/UserOnlineRecordDAO` |
| 6 | 战区策略工厂 | **不支持（已删除）**：旧骨架登记 0 个 tag、恒不生效，2026-12-01 整体删除；新战区由 `warzone` + `server-rpc` 模块承载 | 见 §2.3 | 原 `zone/MyWarZoneStrategyFactory`（已删） |
| 7 | `InitRobot` 管理命令 | **不支持**：命令保留，回 `UNSUPPORTED` 并指名缺机器人系统 | `AdminHandler_InitRobotTest`：真调 `handleEvent`，截获应答断言返回码/次数/说明 | `admin/AdminHandler_InitRobot` |
| 8 | 业务包边界 | **守卫加强**：普通/静态/通配 import、全限定名、包声明、反射字符串 | `MigrationBoundaryTest`：源码扫描 + 守卫自检用例 | `MigrationBoundaryTest` |
| 9 | 外部依赖（外部引擎 / `pjc5-misc` / `userjob` …） | **已全部退出**（2026-11-17/19；见 `archive/plans/done/dependency-exit.md`） | `MigrationBoundaryTest` + `dependency:tree` | `archive/module-docs/mainserver/external-dependencies.md` |
| 10 | 战区「配了但没有策略」 | **不再核对**：旧骨架已删除，见 §2.3 | 无断言（能力已迁出本模块） | 原 `zone/WarZoneStrategyCoverage` + `ZoneManager#warnUncoveredWarZoneStrategies`（已删） |
| 11 | 小号判定 `UserMarkHandler.isAssistAccount` | **保持原版的空实现**（`return false;`）：原版就是空实现，不是迁移丢失；声称能做这件事的 `UserMarkConfig*` 整条链是死代码，已删 | 无断言（行为就是常量 `false`）；说明见 §2.5 | `user/UserMarkHandler` |
| 12 | 防沉迷开关 `UserService.isEnableAntiAddiction` | **保持原版**（`return false;` + 整段注释）：默认不开启是产品决定 | 无断言；说明见 §2.5 | `user/UserService` |
| 13 | 作弊名单 `UserService.isCheatUser` | **保持原版**（零调用）：封禁入口在 GM 侧，登录侧不拦截 | 无断言；说明见 §2.5 | `user/UserService` + `admin/AdminHandler_CheatUser` |
| 14 | `adjust_request_worker_size` 管理命令 | **外部引擎生效；自有引擎显式回 `EXECUTE_FAIL` + 说明「worker 数是启动期配置」**（原来是 NPE → `EXCEPTION`） | `AdminDispatchTest` 5 条 + `AdminSupportTest` 1 条；端到端 `platform-results/2026-11-02_T05-E2/50-own-engine-admin-adjust/` | `admin/AdminHandler_AdjustRequestWorkerSize` + `compat/AdminSupport` |

## 二、逐项说明（为什么这样处理）

### 2.1 登录次数累加：保留副作用，恢复「非关键」语义

原代码把这一句放在统计的 try/catch 里：

```java
try {
    Majesty majesty = MajestyService.instance.getMajesty(user);
    CKTDataCollectService.instance.onUserLogin(...);
    boolean isAccountFirst = AccountDAO.incAccountLogin(userData.getAccountId()) == 1;
    StatService.INSTANCE.log(user, StatEventType.ROLE_LOGIN, isAccountFirst, latestLoginTimeMS);
} catch (Throwable t) {
    MainLogger.defaultLog.error("CKTOnUserLoginError.", t);
}
```

迁入时统计三条被删，`incAccountLogin` 被留下来 —— 但它落到了方法的**外层** catch：

```java
} catch (Throwable t) {
    ...
    notifyLoginFailAndCloseSession(session, UserConstTextIdHolder..., "区服正在关闭");
}
```

后果：DB 写失败从「统计没记上」升级成「玩家被踢下线，提示区服正在关闭」。玩家看到的提示与
真实原因完全无关，排查会先去看关服流程。所以这一处单独 try/catch，只保留「累加」这个副作用。

### 2.2 登出：空值顺序（真 bug）

```java
UserData userData = UserData.removeUserData(user);
long durationMs = event.logoutTimeMS - userData.getLatestLoginTime().getTime();  // 原来这一行在判空之前
if (userData != null) { ... }
```

重复注销 / 部分注销时 `removeUserData` 返回 `null`，原写法必 NPE。现在先判空再算时长；
`durationMs` 为 0 表示「这次没有可用的登录时间」，接回统计时不能当成真实在线时长。

同时删掉了注释里「实测过一次差 200ms 级」这句 —— 没有原始记录支撑（T00 §五 第 9 条），
保留的只是「不要重新取时间戳」这条理由本身。

### 2.3 战区：旧骨架已移除，新战区在独立模块（2026-10-28 决定，2026-12-01 更新）

- 2026-10-28 决定：迁入时删掉 7 个玩法 tag / 6 个创建器，随后把 17 个「通用策略」tag 也一并清空，
  旧骨架（`MyWarZoneStrategyFactory` / `WarZoneStrategyCoverage` / `WarZoneConfig` /
  `WarZoneStrategyRegistry`）只保留为「登记 0 个 tag、恒不生效」的空实现。
- 2026-12-01（Stage 1 Step 1.1）：这层空骨架**已整体删除**。新战区由 `gameserver/warzone` +
  `server-rpc` 模块承载，与 `zone` 包无关。
- **为什么删而不是留**：这套骨架登记 0 个 tag，加载末尾的 `WarZoneBinder` 接缝遍历不到任何 tag、
  产出恒为空；启动期的「配了但没实现」告警因此永远只会打印一份「全部 tag 未覆盖」的清单，
  而那份清单指向的是一个**已经不再由本模块实现**的能力 —— 留着只会让排障的人以为「接上这个工厂就好了」。
- **改动面**：删除 4 个生产类 + 3 个测试类；`ZoneManager` 去掉 `warnUncoveredWarZoneStrategies()`；
  `ZoneLoader` 去掉 `WarZoneBinder` 接缝与 `loadZoneConfigList(boolean, WarZoneBinder)` 重载；
  区服/单元配置与全局视图去掉 `getWarZoneConfgList` / `addWarZoneConfig` / `getWarZoneConfig*` /
  `getWarZoneConfigList`；`ResourceDbProbe` 不再打印战区 tag。
  （其中全局视图那一层已在 Stage 1 Step 1.3 整体删除，见 §2.7。）
- **行为影响**：无。旧骨架从未登记任何 tag，删除前后都不会创建、更新或匹配任何战区。
- **判据**：`grep -r "WarZone" game-platform/mainserver/src` 只剩新 `warzone` 模块的类名。

### 2.4 `InitRobot`：命令保留，回 `UNSUPPORTED`

删掉命令会让运维脚本拿到「未知命令」，分不清「没实现」和「打错了」。所以保留命令并明确回
`UNSUPPORTED` + 说明。行为用例真调 `handleEvent`：为此把 `AdminHandler#sendAdminResponse`
的 `final` 去掉（唯一目的是让用例截获应答，生产代码不要覆写，注释里已写明）。

### 2.5 「原版就是空实现」的三处（2026-11-02 核对，**不是迁移丢失**）

迁移时容易把「看起来该工作但没工作」的地方都当成漏接线。逐条与 `server/pjc5-mainserver` 比对后，
下面三处**原版就如此**，本模块保持原样并在此登记 —— 目的是**防止后人按「修 bug」的方向改产品行为**：

| 项 | 原版行为（实测） | 本模块 | 要真实现需要什么 |
|---|---|---|---|
| `UserMarkHandler.isAssistAccount(user)` | `return false;` 一行（**空实现**） | 同原版（补了 javadoc 说明） | ① 一个配置来源（原设计是 `usermark.xml`）；② 把规则判定接进来；③ 定「哪些账号算小号」——**都是产品/玩法决定** |
| `UserService.isEnableAntiAddiction()` | `initEnableAntiAddiction()` 里 `return false;`，读 `EnableAntiAddiction` 的实现整段注释 | 同原版（注释掉的那份已改读 `AppConfig`，恢复注释即可用） | 产品决定「这个部署要不要开防沉迷」；原注释写的是「目前只有版署版才要加」 |
| `UserService.isCheatUser(userId)` | 只有定义、**零调用方** | 同原版 | 决定「封禁要不要在登录路径拦截」；目前封禁入口在 GM 侧（`cheat_user` 加 id + 立即踢人） |

**顺带删掉的死代码**（2026-11-02，S02）：`UserMarkConfig` / `UserMarkConfigReader` / `UserMarkDefine`
与整个 `define` 包 —— 它们声称能做小号判定，但 `getConfig()` 零调用方、`init()` 一直是注释状态、
`isAssistAccount` 根本不查配置。快照见 `platform-results/2026-11-02_S02-cleanup/20-before-usermark-define/`。

**判据（下次遇到同类问题照做）**：看到「这个方法该有人调但没人调」时，**先与 `server/pjc5-mainserver` 比对**，
再决定是「修」还是「记」。三条里有两条（防沉迷、作弊名单）如果按「修 bug」处理，会直接改变线上行为。

### 2.6 边界守卫：从「import 正则」升级为「文本扫描」

旧实现只匹配 `^import ... zz[.\w]*;`，漏掉三类：通配 import（`...zz.*;`）、
全限定名直接使用（没有 import）、反射字符串与包声明。现在按前缀做整份源码扫描，
并额外加一条**守卫自检**用例：六种形态必须命中、架构包与短名注释不得误报 ——
否则扫描逻辑退化成「永远返回没有违规」时没人会发现。

### 2.7 拍平 `zone.global`（2026-12-01，Stage 1 Step 1.3）

- **删掉了什么**：整个 `zone/global/` 包（`GlobalZone` / `GlobalZoneImpl` / `GlobalZoneResource` /
  `GlobalZoneResourceImpl` / 两个 Wrapper / 两个 AttachedObject / `GlobalZoneManager` /
  `GlobalZoneLookup` / `GlobalZoneManageListener` / `SimpleGlobalZoneManageListener`），
  以及 `ZoneSomeConfigUpdater`、`ZoneResourceView`、`MainServerGlobalZoneManageListener`。
- **换成了什么**：
  - `ZoneTopologySnapshot`（不可变）：一轮加载成功后整份替换，装「区服配置 + 单元配置 + 合服重定向索引 +
    全部区服开服时间（含已合掉老区）」。读方要么看到上一轮、要么看到这一轮；
  - `ZoneRuntimeCoordinator`（包内）：差异计算 / 创建 / 销毁 / 热更 / 20 秒等待，全部收在一处；
  - `LocalZoneMatcher`（无状态纯函数）：本机归属判定（`Host:Port` 逐字比较）与「同单元拆进程」告警；
  - `Zone` / `ZoneUnit`（当时叫 `ZoneResource`）不再继承 Wrapper，直接持有 `volatile` 配置引用（热更保留对象时只换引用）。
- **为什么不再需要 `ZoneSomeConfigUpdater`**：它的作用是"保留对象时把老对象手里的配置链接换成新的"。
  快照整份替换后，这一步只剩一次 `setZoneConfig` / `setResourceConfig`，不需要第二份 diff 数据结构。
- **为什么删掉 `ZoneResourceView` 接口**：它原本是为了"配置可以来自不同实现"而留的；拍平后只有
  `ZoneResourceConfig` 一个实现，多一层接口只让类型判断要回头查两次。
- **对外 API 的变化**：`ZoneService` 去掉 `getGlobalZone*` 一族（它们与 `getZone*` 是同一件事的两套名字），
  新增 `getZoneResourceConfig(int)` 给"只要单元配置（用户库列表等）"的调用方（`UserService.getAllUserIds`）；
  `RedisProvider.getRedisNode4ZoneResource` 的参数从 `GlobalZoneResource` 改成 `ZoneResourceConfig`。
- **顺带修的命名**：`Zone#getZoneResouceId` / `ZoneResource#getZoneResouceId` /
  `ZoneLoader.ZoneResouceRow` 统一改为 `...Resource...`（原注释写的是"外部实现如此，改名是噪音"，
  2026-12-01 用户要求一并改掉；调用点已全部更新，`grep -i resouce` 为 0）。
- **不可破坏的契约（都有用例）**：
  - 配置来源返回 `null` 必须抛（`ZoneRuntimeCoordinatorTest#nullConfigListFailsLoudly`）；
  - 配置一致时保留同一实例（`#consistentConfigKeepsTheSameInstance`）；
  - 销毁顺序：`onUnitWillDestroy` 期间单元**仍在**索引里（`#unitIsStillIndexedWhenItIsAboutToBeDestroyed`），
    `onZoneDestroyed` 到达时区服**已摘出**索引（`#zoneIsUnindexedBeforeDestroyedNotification`）；
  - 等待 `isClosed()` 最多 20 秒、超时记日志继续（`ZoneRuntimeCoordinator.AWAIT_DESTROY_TIMEOUT_MS`，
    超时分支只打 INFO 不抛）；
  - 热更抢不到 `updateLock` 时跳过本轮（`tryLock`），不排队。
- **判据**：`zone` 包生产文件 39 → **22**；`mvn -B -o -pl mainserver clean install -DskipTests` 通过
  （javadoc/doclint 零错误）。

### 2.8 热更分级：热可变字段不再踢人（2026-12-01，Stage 2 Step 2.1）

- **问题**：早先 `ZoneConfig.isConsistent` 把区名、展示编号、开服时间、在线/注册上限全纳入比较，
  `ZoneResourceConfig.isConsistent` 还把 `zoneIdList` 与合服记录纳入比较。结果：改一个在线上限、
  改一个区名、补一条合服记录，都会让该单元整体重建 —— `Zone.close()` 对每个在线玩家调
  `kickOutUser4ZoneDestroy`，**全单元掉线**。
- **改成两级比较**（方法名改为 `isStructurallyConsistent`，语义显式）：
  - **结构字段（变了必须重建）**：
    - 单元：`zoneResourceId`、`zoneDbName`、`userDbRegexNameList`、`userIdRangeList`、`redisNodeNameList`；
    - 区服：`zoneId`、`zoneResourceId`、`isAtRunTime()`（停服/开服切换）。
    - 归属不参与比较：由 `LocalZoneMatcher` 在加载时过滤，不再属于本机的服走"配置里没有"的销毁路径。
  - **热可变字段（只换配置引用、零踢人）**：区名、展示编号、开服时间、在线上限、注册上限、
    是否限制注册、当前注册数、展示窗口、状态/标记表达式、标签、批次、`zoneIdList`、合服记录。
- **改名的额外处理**：区名是 `zonesByName` 的键，保留对象时必须同步换键，否则
  `getZone("新名")` 查不到、`getZone("旧名")` 还能查到（`ZoneRuntimeCoordinator#swapConfigs`）。
- **合服记录**：不再触发重建；仍由 `ZoneMergeRecordDiff` 打 WARN 并回调 `onMergeRecordsChanged`
  （真实合服会改 `UserIdRanges` / `IsUsing`，那两者自然会触发重建）。
- **判据（都有用例）**：改 `MaxOnlineCount` / 区名 → 同一实例 + 新值立刻可读
  （`ZoneRuntimeCoordinatorTest#hotFieldsChangeWithoutRebuildingTheZone` /
  `#zoneRenameKeepsTheInstanceAndUpdatesTheNameIndex`）；改 `UserIdRanges` → 单元与区服重建
  （`#unitOwnershipChangeRebuildsTheUnitAndItsZones`）；补合服记录 → 不重建但告警+回调
  （`#addingAMergeRecordDoesNotRebuildAnything`）；真实库端到端见
  `ZoneHotReloadWithRealDatabaseTest`（改上限保留实例 / 改区间重建 / 删一服只销毁它）。

### 2.9 `userId → 合服单元` 有序二分 + 区间重叠强校验（2026-12-01，Stage 2 Step 2.2）

- **问题**：早先按 userId 反查单元是"遍历所有单元的区间"（`O(单元数 × 区间数)`），登录与跨服路由
  都在热路径上；更严重的是<b>配置写错时完全静默</b> —— 两个单元配了重叠区间，玩家会随机落进
  "遍历到的第一个"，表现为串库（读到另一个单元的存档），两边日志都正常。
- **做法**：新增 `zone/config/UserIdRangeIndex`（不可变）：
  - 装配时收集全部单元的 `(IdRange, zoneResourceId)`，按 `min` 排序；
  - **同一单元的重叠/相接段合并**（不合并的话，二分只找到"最后一个 `min ≤ id` 的段"，
    可能落在不覆盖该 id 的那一段上而误判为"不属于任何单元"）；
  - **不同单元重叠 → 抛 `IllegalStateException`**，消息带两个单元 id 与重叠区间；
  - 查询 `resourceIdOf(userId)` 是 `O(log R)`。
- **接线**：索引挂在 `ZoneTopologySnapshot` 上；`ZoneService#getZoneResourceIdByUserId` /
  `#getZoneByUserId` / `#getBelongFirstZoneHostPortInfoByUserId` 全部改走索引。
- **失败时的行为**：快照在**任何销毁动作之前**构建（`ZoneRuntimeCoordinator#loadZoneListInternal`），
  所以坏配置的后果是"这一轮失败"：热更时打 ERROR 并保留上一版快照与运行期对象，
  启动期直接起不来（`ZoneServiceTest#overlappingRangesFailTheInstall`）。
- **判据**：`UserIdRangeIndexTest`（边界含闭区间 / 间隙不命中 / 乱序输入 / 同单元合并 /
  跨单元重叠抛且带两个 id / 空索引）、`ZoneRuntimeCoordinatorTest#overlappingRangesFailTheRoundAndKeepThePreviousSnapshot`。

## 三、未完成 / 未验证（不要当成已验证）

| 项 | 现状 | 下一步 |
|---|---|---|
| 2.1 / 2.2 两处修复 | **没有自动化断言**：`AccountDAO` / `UserData` 都是静态 + DB 依赖，单元测试起不来 | T02 建立隔离 DB 的集成测试样例后补：登录时让 `incAccountLogin` 抛异常 → 断言登录仍成功；重复注销 → 断言不抛 NPE |
| `ArmyId = 0` | 未核对消费方与表结构是否接受 0 | 接回玩法/军团系统时确认；在此之前不要扩散成「所有未知值都填 0」的惯例 |
| 战区静默不生效 | **已不适用**：旧战区骨架于 2026-12-01 删除（§2.3），新战区在 `warzone` 模块 | 无 |
| 三处「原版就是空实现」（§2.5） | **没有断言**（行为就是常量 `false` / 零调用）；本模块与原版一致 | 不需要补断言；需要的是**产品决定**：要不要开防沉迷、要不要在登录拦截作弊、要不要实现小号判定。三项都不在本模块单方面能定 |
| 集成 / 启动 / 业务闭环 | 仍未验证（同 T00 §三） | T02 |

## 四、验证记录（命令 + 退出码 + 日志）

| 步骤 | 命令 | 退出码 | 结果 | 日志 |
|---|---|---|---|---|
| 改动后构建 + 用例 | `mvn -B -o -pl mainserver test` | 0 | 5 个用例全通过（InitRobot 1 + 边界 2 + 战区 2） | `12-t01-mainserver-test.log` |
| 敏感性①：`UNSUPPORTED` → `SUCCESS` | 同上 | 1 | **只有** `AdminHandler_InitRobotTest` 失败：`expected:<15> but was:<1>` | `13-sensitivity-initrobot.log` |
| 敏感性②：往 `ServerLauncher` 注入业务包字面量 | 同上 | 1 | **只有** `MigrationBoundaryTest` 失败，报出 `ServerLauncher.java:8` 与片段 | `14-sensitivity-boundary.log` |
| 敏感性③：战区登记表塞一个 `"probe"` | 同上 | 1 | **只有** `registryIsEmpty` 失败，打印 `[probe]` | `15-sensitivity-warzone.log` |
| 还原后重跑 | 同上 | 0 | 5 个用例全通过；确认 `ServerLauncher` 与 T00 快照逐字节一致 | `16-t01-final-mainserver-test.log` |
| 加入战区覆盖核对后 | 同上 | 0 | **10 个用例**全通过（+`WarZoneStrategyCoverageTest` 5 条） | `19-t01-warzone-warn-test.log` |
| 敏感性④：`uncoveredMessage` 恒返回 `null` | 同上 | 1 | **只有** `emptyRegistryWithConfiguredTagsWarns` / `uncoveredTagsAreDeduplicatedAndSorted` 失败 | `20-sensitivity-warzone-coverage.log` |
| 还原后重跑（最终） | 同上 | 0 | 10 个用例全通过，且日志里有 `Compiling 269 source files` | `21-t01-final-with-coverage.log` |

四次注入都确认过日志里有 `Compiling ... source files`（真重编译），不是跑旧 class。
注入均为**可编译**改动（返回码常量、字符串字面量、集合内容、提前 `return null`），
没有靠编译失败制造「失败」。

## 五、改动文件（T01）

| 文件 | 改动 |
|---|---|
| `user/AbstractLoginRegistrar.java` | `incAccountLogin` 单独 try/catch，恢复非关键语义 |
| `user/UserHandler.java` | 登出先判空再算时长；删掉无记录的 200ms 实测断言 |
| `zone/MyWarZoneStrategyFactory.java` | 改为空实现（登记表空、策略恒 null），javadoc 写清决定与后果 |
| `zone/WarZoneStrategyCoverage.java` | 新增：纯函数核对「配置的 tag vs 登记的 tag」，产出告警文本 |
| `zone/ZoneManager.java` | `init()` 里加 `warnUncoveredWarZoneStrategies()`（启动期一次，失败可见但不拦启动） |
| `admin/AdminHandler.java` | `sendAdminResponse` 去掉 `final`（用例可截获），注明生产不要覆写 |
| `admin/AdminHandler_InitRobot.java` | javadoc 指向行为用例 |
| `src/test/.../MigrationBoundaryTest.java` | 文本扫描 + 守卫自检用例 |
| `src/test/.../zone/MyWarZoneStrategyFactoryTest.java` | 改为「登记表必须为空」+「恒返回 null」 |
| `src/test/.../zone/WarZoneStrategyCoverageTest.java` | 新增：覆盖核对的 5 条判据 |
| `src/test/.../admin/AdminHandler_InitRobotTest.java` | 新增：真调 `handleEvent` 断言应答 |
| `archive/module-docs/mainserver/external-dependencies.md` | §1.2 战区行改为「留空实现 + 启动期 warn」口径 |

> 2026-12-01（Stage 1 Step 1.1）起，上表里的 `MyWarZoneStrategyFactory` / `WarZoneStrategyCoverage`
> 与它们的两个测试类**已整体删除**，`ZoneManager` 的 `warnUncoveredWarZoneStrategies()` 调用也已移除。
> 本表保留为 T01 当时的事实记录，不代表当前代码仍含这些文件（见 §2.3）。
