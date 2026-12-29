# 用户 / 区服生命周期与并发收尾（T04，第一阶段）

> **状态（2026-12-29）**：现行开发参考（T04 初始记录 + 后续补记）；旧引擎专属路径已退出，当前实现以自有引擎为准；文档地图见 `mainserver/docs/README.md`。

日期：2026-10-28
任务：`docs/plans/todo/platform-refactor-plan.md` §T04
前置：T01（行为与守卫）、T02（最小运行闭环）、T03（能力归属表）

本文件记录**状态与所有权**、**本轮修掉的竞态**、**锁与回调重入的实际集合**，
以及**没有验证到的部分**。凡未验证的一律写明，不用「构建通过」代替。

## 一、状态与所有权

| 对象 | 谁创建 | 谁持有 | 谁销毁 | 备注 |
|---|---|---|---|---|
| `Session`（引擎侧） | 外部引擎（`TcpSessionManager`，连接建立时） | 引擎；登录后 `session.setPropValue(User.class, user)` 反指用户 | 引擎（关闭时回调 `UserExtension` 的会话关闭事件） | 会话串行由引擎的请求执行器保证 |
| `UserImpl`（在线） | 登录流程：优先从离线缓存取，取不到才 `new UserImpl(userId)` | `UserManager.onlineUsers`（`OnlineUserRegistry`） | **不销毁**，只从在线表摘除 | 同一 userId 只能有一条在线登记（`putIfAbsent`） |
| `UserImpl`（离线） | 同上（对象复用，不是新建） | `UserManager.offlineUserCache`（`FIFOCache`） | 过期 / 容量挤出时由 `OfflineUserCacheLifecycle` 的淘汰回调销毁；「换机器不复用」与「不可复用」两条分支直接销毁 | `MANUAL_REMOVE`（取出复用）**不销毁** |
| `UserData` / `UserOnlineRecord` / `UserLoginRecord` 等属性 | 首次访问时由 `UserPropBuilder` 惰性构建 | `UserImpl.propMap` | 随 `UserImpl.close()` 一起释放（`AutoCloseable` 会被 close） | 因此「对象不销毁」等于「属性不释放」 |
| `Zone` / `ZoneUnit` | 区服加载链（`ZoneService` → `ZoneManager`） | 区服管理器；`UserImpl.zone` 在登录时指向它 | 区服销毁链 | `UserImpl.logout()` 会调 `zone.logout(this)` 并置空 |
| 离线缓存本身 | `UserManager` 构造（读 `OfflineUserCacheSize` / `ExpiredTimeMS`） | `UserManager` 单例 | 进程结束 | 所有访问都在 `synchronized (offlineUserCache)` 内 |

**状态迁移**（一条用户对象的一生）：

```
离线缓存 ──takeOfflineUser（同机器）──▶ 登录中 ──user.login(session,zone)──▶ 在线
   ▲                                                                        │
   └──── putBackOfflineUser（可复用）◀── 会话关闭（handleUserRelate）◀────────┘
                                    └─（不可复用 / 换机器）─▶ destroyQuietly
```

判据：
- **在线不回收**：`prune()` 只操作 `offlineUserCache`，在线表没有任何超时机制（`OnlineUserRegistry` 里没有时间字段）。
- **离线可回收**：`FIFOCache` 的 TTL（`OfflineUserCacheExpiredTimeMS`）+ 容量（`OfflineUserCacheSize`）两条路都接销毁回调。

## 二、本轮修掉的竞态：迟到的旧会话关闭

### 2.1 修之前

`AbstractLoginRegistrar.handleUserRelate(session, reason)`（会话关闭的唯一入口）：

```java
user.setWillLogout();
... post(UserLogoutEvent) ...
user.logout();                       // zone.logout + zone=null
UserManager.instance.logout(user);   // ← 按 key 摘除，不校验是不是同一个对象
user.setOffline();
UserManager.instance.putBackOfflineUser(user);
```

`UserManager.logout` 原来是 `onlineUserMap.remove(user.getIdKey())`。只要这条关闭是**迟到**的
（用户已经重新登录、在线表里已经是另一条会话），这一步会把**新会话**的登记摘掉，
随后 `setOffline()` + `putBackOfflineUser(user)` 又把对象塞回离线缓存 —— 用户还在线，
但 `isOnline` 变成 false，而且对象同时存在于「在线」与「离线」两套语义里。

### 2.2 修之后

1. 在线表抽成 `OnlineUserRegistry`，摘除改为**按值**：`users.remove(idKey, user)`。
   只有表里存的确实是这个对象时才摘得掉（顺带挡住「重复关闭」与「换了实例」两种情形）。
2. `handleUserRelate` 把摘除**提前到整段下线处理之前**，并把它当作准入守卫：
   摘不掉就记一条 warn 并只清掉会话上的 `User` 属性，**不再**标离线、不再放回缓存、不再发登出事件。
3. 顺序变更的代价写在代码注释里：`UserLogoutEvent` 的订阅者现在看到的是「用户已不在在线表」。
   目前两个订阅者（`UserHandler.onUserLogout` / `onUserLogoutFinally`）都只用 `event.user`，不查在线表。

### 2.3 当前是否真的会发生（诚实结论）

**单传输下不可达**，证据是顺序：`handleUserRelate` 里 `session.removePropValue(User.class)` 在
`UserManager.logout(user)` **之前**执行，而登录又要求用户不在在线表（`putIfAbsent` 失败即「被顶号」）。
也就是说「旧会话还挂着 User 属性 + 用户已重新在线」这个组合在单 TCP 会话下构造不出来。

**多连接 / UDP 会话迁移接入后可达**：引擎的 UDP 认领（`ServerContext.completeLogin` 返回凭证）会让
同一用户同时存在两条通道的会话对象；此时旧 TCP 会话的迟到关闭就会走进上面那条路径。
所以本轮把它做成**按值摘除 + 守卫前置**，属于「为下一步准备的前置条件」，不是修复一个已复现的线上缺陷。
到那时还差一步：**把会话身份绑定挪到登记之前**（现在 `UserManager.login` 在 `user.login(session,…)`
之前，中间那一瞬在线表里的对象身份还是旧会话）。这条写在 §五 的待办里。

## 三、串行执行点：会话串行 ≠ 用户串行

> **2026-11-16 更新**：userjob 客户端与 `MyRequestExecutor` 已删除。下表是当时的实测记录，
> 保留用于回答「为什么现在只剩 lane 这一条路」。当前实现：
> **引擎 lane**（`SessionRequestLane`，按 `sessionIdKey`）负责会话内 FIFO；
> `UserSerialDispatch` 先试 `UserActorRuntime`（按 `userId`），投不出去才回落会话 lane。

| 层 | 串行粒度 | 位置 | 现状（2026-11-16） |
|---|---|---|---|
| 引擎请求执行器 | **会话**（按 `shardingObject`/`session` 分片） | 自有引擎的 `SessionRequestLane`（外部引擎的 `MyRequestExecutor` 已删） | 在用；并发由 `handler.yaml` 的启动期配置决定 |
| ~~userjob 客户端~~ | ~~用户/会话~~ | ~~`MyRequestExecutor` 内嵌 `getUserJobClient()`~~ | **已删除**（外部引擎路径退出第 ③ 步） |
| `game-platform/actor-virtual` / `actor-pool` | 按 actor key | 自有模块 | `UserActorRuntime` 已在用（投递首选） |

结论：今天「用户级串行」由两条**有明确优先级**的通道承担（Actor → 会话 lane），
且每一级只在上一级明确拒绝时才回落；不存在「两套互不协调的用户队列」。
新增通道时必须沿用这条规则：**同一时刻只能有一个状态变更所有者**。

> **命名约定（2026-11-27 用户定）**：这条链路叫 `UserSerialDispatch` / `UserSerialExecutor`，
> **不要用 task 命名**。本工程的「任务」指游戏内的任务系统（`taskPointId` / `onTaskPointChange`），
> `UserTaskDispatch` 这种名字会让人以为这里跑的是玩家任务；这里的承诺是「同一 userId 串行」。

## 四、锁与回调重入（实测集合，不是原则口号）

`synchronized` 共 **22 处 / 13 个文件**（`grep -n synchronized` 实测）。按锁对象分组：

| 锁对象 | 位置 | 保护什么 | 锁内是否调用外部代码 |
|---|---|---|---|
| `offlineUserCache`（缓存实例） | `UserManager` 6 处（take / prune / putBack / remove / removeCache / clear） | 缓存索引与 TTL | **部分是**：缓存淘汰（过期 / 容量挤出）的回调仍在缓存锁内执行 `OfflineUserCacheLifecycle.destroyQuietly(user)` → `UserImpl.close()`；`takeOut` 的换机器分支已于 2026-11-30 改为**出锁后**销毁（对象已摘下、无竞争，用例 `takeOutDestroysOutsideTheCacheLock`） |
| `this`（`UserImpl`） | `_getUserPropNotNull`、`updateUserString` | 惰性构建属性的「只建一次」 | 是：`builder.build(this)` 是用户属性构建器（可能读 DB） |
| `propMap` | `UserImpl`（`SimpleUserWithProp`）、`Zone`、`ZoneUnit` | 属性表读写 | 否 |
| `this`（`UserOnlineRecord` / `UserLoginRecord` / `UserAddictionChecker` / `TimeScope`） | 各自 1-2 处 | 单对象的标记位/惰性初始化 | 否 |
| `this`（`ConfigInitialManager` / `CounterProvider` / `ObjectStorageProvider`） | 各 2 处（initial/destory） | 生命周期幂等 | 是：init 里会建连接池 / 建缓存 |

**锁顺序**（观测到的唯一嵌套）：`offlineUserCache` → `UserImpl(this)` → 属性对象自身的锁。
没有观测到反向路径（`UserImpl` 的方法不会回调 `UserManager`）。

**重入风险（必须知道）**：缓存淘汰回调（过期 / 容量挤出）仍在缓存锁内执行 `UserImpl.close()`
（`takeOut` 的换机器分支已于 2026-11-30 改为出锁后销毁）。
如果某个用户属性的 `close()` 里再去碰 `UserManager`（例如查在线数、再取一次离线用户），
就会在同一线程上重入同一把锁 —— 显式 `ReentrantLock` 可重入所以**不会死锁**，但会读到
「对象已被摘出、属性正在关闭」的中间态。规范：**属性的 `close()` 不得回调 `UserManager`**。
这条写在这里而不是靠约定，因为一旦有人这么写，症状是「偶发看到半关闭的对象」，很难定位。

## 五、未验证 / 待办（不要当成已完成）

| 项 | 现状 | 下一步 |
|---|---|---|
| 登录 / 注销 / 持久化整链 | **单连接已验证**（2026-10-28，`XtLoginProbe` / `XtLifecycleProbe`）；**并发已验证**（2026-10-29，`XtConcurrencyProbe`，见 §七） | 剩下的是「失败注入」（DB 写失败时保存能否丢），见下面那行 |
| `UserManager.takeOfflineUser` 的**机器位置来源** | 判断逻辑已抽到 `OfflineUserCache` 并有 6 条用例；但「当前机器位置」仍来自 `MyRequestExecutor.getUserJobClient()`（静态单例），这一段**未测** | 接入引擎后可注入；或把机器位置改为构造参数 |
| 会话身份绑定顺序 | 在线登记在 `user.login(session,…)` 之前，存在「表里身份还是旧会话」的瞬间 | 多连接/UDP 接入前，把身份绑定挪到登记之前 |
| 保存的可丢/不可丢 | `UserOnlineRecord.save()` 在登出路径上同步调用。**并发下不丢**（8 条连接同时注销，8 条记录全部落库，见 §七）。**失败时**：修了「一处失败打断整段注销」（累计在线秒数不再跟着丢，见 §9.1），但**当天记录仍然丢且不重试**（§9.2） | 需要业务口径：能不能接受丢一次；不能的话要「失败入队 + 关服前重试」 |
| 关服拒收 / 排空 / 超时 | 引擎侧有 `shutdown(true)` + `awaitServerShutdown`（T02 已验证端口释放）；业务侧排空有逻辑用例 + 端到端 `P6/P7`；**「对活用户有效」已有运行证据**（`--drain-live`，8 人全部落库、在线表不变，见 §7.5）；但真实关服路径下 drain 仍是兜底（`EXTENSION` 早于 `OBSERVER`，不命中） | 要让它成为主路径得改 `LifecycleStage` 划分（属 T05） |
| 属性 `close()` 回调 `UserManager` | 只是文档约定，没有守卫 | 可加一条「`UserImpl.close()` 期间禁止回调」的静态检查或用例（成本较高，暂缓） |
| 测试后门建号并发重复 | **已修（2026-10-29）**：`TestAccountResolveCache` 用 `computeIfAbsent` 做单飞解析；修之前同一账号 N 条连接会建出 N 个账号，修之后 `distinctUserIds=1`、其余回 `2006 被抢先登录`。证据与敏感性验证见 §7.3 | 回归守卫：`XtConcurrencyProbe` 的 E 段默认就是判据（`--loose-same-account` 才能退回只报 FINDING）；另有用例 `TestAccountResolveCacheTest` 6 条 |
| 启动失败时线程/连接池完整回收 | **已验证（2026-10-29）**：`XtStartupFailureProbe` 四档实测 —— 引擎的失败回滚有效（`HikariCPConnPool - Shutdown completed` + `MultiWorkers shutdown`），`port` 档一条都不漏；`rmi` 档（配置链最后一步失败）只残留外部监控栈的 `commons-pool-metrics-updater`（每 3s 打一条 ERROR，daemon），见 §八 | 残余项属监控栈（不在本模块注册，无法 unbind）；另记：RMI 注册中心线程在**正常关闭**后也在，`close()` 没 unexport |

## 六、本轮改动与验证

| 文件 | 改动 |
|---|---|
| `user/OnlineUserRegistry.java`（新增） | 在线表：`register`（putIfAbsent）、`unregister`（**按值**摘除）、快照 |
| `user/OfflineUserCache.java`（新增） | 离线缓存：取出复用 / 换机器销毁 / 不可复用销毁 / 过期销毁，机器位置改为**入参** |
| `user/UserManager.java` | 委托上面两个类；`logout` 改为返回 boolean 的按值摘除；补类注释（两类状态、两条生命周期） |
| `user/AbstractLoginRegistrar.java` | `handleUserRelate` 把摘除提前为守卫；摘不掉则只清会话属性并 warn |
| `src/test/.../user/OnlineUserRegistryTest.java`（新增） | 4 条：重复登记拒绝 / 按值摘除 / 未知与 null / 快照是副本 |
| `src/test/.../user/OfflineUserCacheLifecycleTest.java`（新增，从源工程迁入） | 3 条：过期销毁 / 容量挤出销毁 / 显式 remove 不销毁 |
| `src/test/.../user/OfflineUserCacheTest.java`（新增） | 6 条：同机器复用 / 换机器销毁 / 取不到不误销毁 / 不可复用销毁 / 过期销毁 / 机器位置判定 |

验证记录：

| 步骤 | 命令 | 退出码 | 结果 | 日志 |
|---|---|---|---|---|
| 全量用例 | `mvn -B -o -pl mainserver test` | 0 | 编译 275 源文件；**24 个用例**全通过 | `39-t04-final-with-offline-cache.log` |
| 敏感性①：`unregister` 改回按 key | 同上（`-Dtest=OnlineUserRegistryTest`） | 1 | **只有** `unregisterOnlyRemovesMatchingInstance` 失败 | `31-t04-sens1-unregister-by-key.log` |
| 敏感性②：去掉淘汰回调 | 同上（`-Dtest=OfflineUserCacheLifecycleTest`） | 1 | 过期/挤出两条失败（`expected:<1> but was:<0>`），显式 remove 那条仍通过 | `32-t04-sens2-no-remove-callback.log` |
| 敏感性③：换机器也复用 | 同上（`-Dtest=OfflineUserCacheTest`） | 1 | **只有** `takeOutDifferentMachineDestroysAndReturnsNull` 失败（`expected null, but was UserImpl`） | `37-t04-sens3-cross-machine-reuse.log` |
| 敏感性④：去掉「不可复用」判断 | 同上（`-Dtest=OfflineUserCacheTest`） | 1 | **只有** `putBackUnreusableDestroysAndDoesNotCache` 失败（`expected:<1> but was:<0>`） | `38-t04-sens4-unreusable-cached.log` |
| 还原后重跑 | 同上 | 0 | 24 个用例全通过 | `39-t04-final-with-offline-cache.log` |

聚合构建（含其他会话对 engine 的改动）：`mvn -B -o install` 退出码 0，
**1093 个用例、3 跳过**（日志 `40-aggregate-install-t04-final.log`）。

## 七、并发保存的端到端验证（2026-10-29，T04 第二阶段的证据部分）

单连接探针证明不了「并发」，所以新增 `dev/XtConcurrencyProbe`：用 `CountDownLatch` 做栅栏，
N 条连接<b>在同一瞬间</b>发起登录 / 断线，然后在真实库上回读结果。命令与输出见
`archive/module-docs/mainserver/integration-environment.md` §6.9。

### 7.1 结论（每条都有实测）

| 断言 | 结果 | 证据 |
|---|---|---|
| N 个不同账号同时首次登录：全部成功、userId 两两不同 | **成立**（N=4/8 各多次） | `05-run1.log`、`06-small-1..3.log` |
| 同时建号不会建出重复账号（`UserData.AccountId` 两两不同） | **成立** | 同上 `A_ACCOUNT_ID` 行 |
| 同时断线后在线表清零 | **成立**，实测 101–507ms | `B_ONLINE_COUNT_AFTER_DISCONNECT` |
| 并发注销的保存全部落库、互不覆盖 | **成立**（8/8 有当天记录、秒数正确、第二轮累加到 4） | `C/D2_ONLINE_RECORD_SUMMARY` |
| 并发复用登录：走离线缓存、userId 不变 | **成立** | `D_RELOGIN` 逐行比对 |
| 重复登录顶号 + 旧会话迟到关闭：新会话不被误摘 | **成立**（`userStillOnline=true`，收尾 0） | `E_AFTER_LATE_CLOSE` |

### 7.2 敏感性验证（1:1）

把 `UserHandler.onUserLogout` 里的 `userOnlineRecord.save()` 注释掉 → 探针在 C 段失败
（3/3 个账号等满 20s 仍是 0，`zeroSeconds=3`，退出码 3）；还原并**重新编译**（`Compiling 282 source files`
可见）后重跑退出码 0。日志：`07-sensitivity-no-save.log` / `08-after-restore.log`。

### 7.3 已修：测试后门并发建号重复

**原缺陷**：`UserLoginParam4Test.preprocess` 是 check-then-act —— 先查 `Channel2Account0`，
再查计数器 `CounterKeys.TEST_ACCOUNT`，都没有才用 ID 生成器建号并回写计数。三步之间没有互斥，
于是**同一账号的 N 条连接同时走 `0_0` 会各建一个账号**：实测 3 线程 → 3 个 userId、
4 线程 → 4 个 userId，**每次复现**。

**为什么没加锁**：加锁只能保证「同一时刻只有一个线程在建号」，后一个线程仍要去**读**前一个线程写下的结果，
而这两处读都不是主库读 —— 读不到新值就照样建第二个账号，缺陷会以「概率降低」的形式留下来。

**修法**：`user/TestAccountResolveCache` —— 用 `ConcurrentHashMap.computeIfAbsent` 做**单飞解析**
（同一 key 的映射函数至多执行一次），key 分别是「账号名」与「账号 id + 区服 id」。
命中不到时仍走原来的持久路径，所以跨进程 / 重启后一致（缓存只是进程内的前置层）。
失效条件：同一进程里删掉库里的账号/用户行后，缓存仍返回旧 id —— 调 `clear()` 或重启。

**证据**：

| 项 | 结果 | 日志 |
|---|---|---|
| 修之前 | 4 线程 → `distinctUserIds=4`，4 个账号同时在线 | `03`–`10`（FINDING 行） |
| 修之后 | 4 线程 → **`success=1 distinctUserIds=1`**，其余 3 条回 `2006 被抢先登录` | `13`、`16-final-1/2` |
| 敏感性 1:1（把单飞退化成每次重新解析） | `distinctUserIds=4` → `FAIL E`，退出码 3 | `14-sensitivity-no-singleflight.log` |
| 还原后 | 退出码 0；模块用例 38 / 2 跳过 | `15-after-restore-tests.log`、`16-final-*` |
| 单飞语义的用例 | `TestAccountResolveCacheTest` 6 条：并发同 key 只解析一次 / null 不缓存 / 不同 key 独立 / userId 按区服分键 / null 账号透传 / clear | `11-test-account-cache.log` |

为什么不算高优先级（修之前也一样）：`0_1` 正常登录的 userId 由 web 会话解出
（`UserLoginParam4Normal.preprocess` 不建号），这条路径碰不到；后门由 `EnableBackdoor` 控制，默认 false。
但它的**下游影响**要记住：用测试后门做压测时，同一账号会被拆成多个用户，
于是「在线人数」「在线时长」都会虚高 —— 压测脚本必须保证每个虚拟用户用不同账号名。


### 7.4 三个读法陷阱（会让人把正常现象判成缺陷）
1. **回读走主库**：`Db.executeQueryObject` 读的不一定是主库。实测同一份代码，普通读拿到 4 个 0，
   改 `getMasterDbCommands()` 后 8 个全是 2。生产代码里 `UserOnlineRecordDAO.selectUserOnlineSeconds`
   显式走 master，理由相同。
2. **在线表清零 ≠ 保存落库**：`handleUserRelate` 先 `UserManager.logout(user)`（摘表）再 post
   `UserLogoutEvent` → `save()`。所以「在线人数回到 0」那一刻去读，可能还是登录时
   `increaseLoginCount` 插入的 0；实测滞后 **8–143ms**。探针因此改成「等到非 0 或超时才算失败」。
3. **在线表清零 ≠ 登出流程结束**：摘表之后还有「标离线 + 放回离线缓存」。这中间重登会拿到
   **`2055`「用户正在登出中，请稍后重试」** —— 实测 8 条连接同时断线、在线表刚清零就重登，
   8 条里有 6 条被拒（`12-after-fix.log`）。这不是缺陷（服务端明确让客户端重试），
   但**压测端必须把它当可重试而不是失败**，否则统计出来的错误率是假的。
   探针的判据是「离线缓存里已包含全部 userId」（`D_OFFLINE_CACHE_SETTLE waitedMs=0..1`），
   比 sleep 一个固定时长精确。

### 7.5 关服排空：对活用户有效（`--drain-live`）

真实关服里排空**不命中**（`EXTENSION` 早于 `OBSERVER`，见 §0.4.3），所以之前只有逻辑用例、
没有运行证据。探针补的是「排空动作本身对活用户是否有效」这一段：8 个用户在线时直接调
`UserService.instance.drainOnlineUsersForShutdown(5000)`。

```
F_DRAIN_ONLINE_BEFORE count=8 expected=8
F_DRAIN_SUMMARY 关服排空: total=8 flushed=8 failed=0 timedOut=false
F_ONLINE_RECORD i=0 userId=17000257 ... onlineSeconds=2 loginCount=1 waitedMs=5   ← 8 条全部落库
F_ONLINE_COUNT_AFTER_DRAIN count=8 expected=8    ← 排空只保存、不摘人
```

判据三条：排空前在线人数 == N；摘要 `total=N flushed=N failed=0 timedOut=false`；
每个 userId 的当天秒数落库且**在线人数不变**（排空若动了在线表就是越界）。
证据 `17-drain-live.log`、`20-final-with-drain.log`。

**敏感性 1:1**：注释掉 `UserManager.drainOnlineUsersForShutdown` 里的 `record.save()` →
F 段 2/2 等满 20s 仍是 0、退出码 3（`18-sensitivity-no-drain-save.log`）；还原 + 重新编译后退出码 0。

**一个必须记住的坑**：那次敏感性验证里摘要仍然是 `flushed=2` —— `flushed` 统计的是
「flusher 没抛异常」，**不是「落库了」**。所以判「排空是否成功」不能只看摘要，必须回读库。

**它证明什么、不证明什么**：证明排空动作有效（活用户能被保存）；
**不证明**真实关服时它会命中 —— 那取决于引擎按 `LifecycleStage` 逆序回滚的顺序，
要改它属 T05（把排空挪到 `EXTENSION` 销毁之前）。

### 7.6 真实关服时排空会不会命中（2026-11-10 用真实日志核实）

**结论：不命中是正常的，而且不是数据丢失。** 原来那条「要改 `LifecycleStage`」的猜测**不成立** ——
不需要改，因为落库在更早的一步就做完了。

证据（own engine + 真实登录 + 受控关闭，
`platform-results/2026-11-02_T06-A/11-own-engine-business.log` 第 274–290 行）：

```
274  engine begin shutdown!
275  <SessionImpl> closing session(IP=127.0.0.1, sessionId=2), reason=remote_closed
276  <SessionImpl> session closed(...), reason=remote_closed isSuc=true
278  <AbstractLoginRegistrar> start handle doCloseIOSession session=... prop={User=...}
279  <AbstractLoginRegistrar> end handle doCloseIOSession session=... prop={}      ← 用户已摘出
280  engine shutdown completed!
284  <Extension> start destroy extension(name:EngineUserExtension ...)
288  <ServerObserverManager> notify server observer destroy...
290  <InfrastructureBootstrap> 关服排空: total=0 flushed=0 failed=0 timedOut=false
```

链条：`TRANSPORT` 回滚 → `SessionManager._rollbackOnce()` → `handleCloseAllSession()` →
每个会话 `closeSessionAsync(SERVER_CLOSED)` → `closeSession()` 发布 `SessionCloseEvent` →
`UserRuntime.onSessionClose` → `doCloseIOSession`（**落库 + 摘出在线表**）。
等 `OBSERVER` 阶段跑排空时，在线表已经空了 —— 所以 `total=0`。

**读法（重要）**：
- `total=0` = 正常形态（会话走了正常关闭路径），**不要**读成「排空没生效」或「要改 LifecycleStage」；
- `total>0` = **兜底命中**：有会话没走正常关闭路径（例如关闭过程中会话关闭抛错）。
  这时排空是有用的，而且它本身值得关注 —— 所以 2026-11-10 起这一档改打 **WARN**
  （`InfrastructureBootstrap.drainOnlineUsersBeforeShutdown`，`total` 从摘要里解析；
  解析不出走 WARN，不把读不懂的摘要当「没事」）。用例 `InfrastructureBootstrapDrainSummaryTest` 4 条。

**仍未解决的**（与本条无关，属 §9 的业务口径）：单次保存失败时当天记录仍会丢且不重试。

## 八、启动失败的回收（2026-10-29 实测）

`dev/XtStartupFailureProbe` 用「线程是否回落到基线」回答「启动失败后有没有东西留下」。
一个 JVM 只能构造一次引擎（`AttributeKey.newInstance("session")` 名字全局唯一），
所以<b>一次运行只做一种场景</b>，用 `--mode` 选。四个档的实测：

| 档 | 故障注入 | 失败发生在 | 结果 |
|---|---|---|---|
| `close` | 无（对照） | — | 正常起、正常关；只剩 2 个 JVM 级线程 |
| `port` | 占住 `TCPSeverPort`(60201) | 当时为 `AvoidMultipleStartup` 的早期端口探测；当前实现已改为 TRANSPORT 阶段真实 `bind()` | **一条都没漏**（remaining == baseline；这是 2026-10-29 的历史实测） |
| `rmi` | 占住 `RMIPort`(60211) | 配置链最后一步（DB/Redis/计数器/调度**都已建好**） | 池与工作线程都回收；**残留 1 个监控线程**（见下） |
| `proto` | `--proto-root` 指向不存在的目录 | — | **启动成功**：描述符是懒加载的，路径错不会在启动期暴露 |

### 8.1 结论

1. **引擎的启动失败回滚是有效的**：`rmi` 档日志里能看到
   `HikariCPConnPool - Shutdown completed`、`MultiWorkers shutdown workers(...)`、`shutdown over!`，
   线程回落到基线。所以「启动失败时连接池/工作线程没回收」这个担心，实测不成立。
2. **残留的是第三方观测线程**：`commons-pool-metrics-updater`（micrometer 的 commons-pool2 binder）。
   它由外部的监控栈在第一次建连接池时注册，**不在 mainserver 代码里注册**，引擎关闭也没有 unbind 它。
   更麻烦的是它留下之后**每 3 秒打一条**
   `ERROR io.micrometer.core.instrument.binder.commonspool2.CommonsObjectPool2Metrics - can not set name tag`，
   直到进程退出（daemon 线程，不阻塞退出）。
   危害范围：同一 JVM 内反复启停时累积 + 日志噪音；本仓库的测试样例本来就是「一个 JVM 只起一次」，所以不阻塞。
3. **RMI 注册中心线程在正常关闭后也在**（`RMI TCP Accept-60211`）：`kurmi.bind` 用
   `LocateRegistry.createRegistry(port)` 自建注册中心，`close()` 没有 unexport。
   它出现在<b>正常关闭</b>路径上，与启动失败无关，所以探针把它归为「JVM 级放行」而不是泄漏。
4. **proto 配置错不会在启动期失败**（`proto` 档）：不存在的目录也能起来。后果是
   「服务看起来正常、每次 xt 请求失败」，排查方向容易被引到协议编解码而不是配置。
   这与 §0.5 的 P1「proto 代码生成链缺口」是同一件事的两面。

### 8.2 敏感性验证（1:1）

在 `DevMinimalServer` 的失败分支里故意留一个 `probe-injected-leak` 线程 →
`--mode=rmi` 报 `THREADS_LEAKED count=1 [probe-injected-leak]`、退出码 3，
且**没有**把已知的 `commons-pool-metrics-updater` 混进去（它单独报 `KNOWN_LEAK`）；
还原 + 重新编译后四档全部退出码 0。日志 `08-sensitivity-injected-leak.log`、`10-final-*.log`。

### 8.3 判据为什么分「放行」「已知泄漏」两类

`ALLOWED` 是**量出来的**：`--mode=close` 跑完只剩 `mysql-cj-abandoned-connection-cleanup`
（Connector/J 驱动级，进程内唯一，没有关闭入口）与 `RMI TCP Accept-*`。
`KNOWN_LEAK` 单独报、不判红：把它判红会让「真泄漏」被这条已知噪音盖住 ——
敏感性验证里正是靠这个区分，`probe-injected-leak` 才会单独被点名。

### 8.4 纠正（2026-10-30，R00）：引擎回滚**不覆盖**观察者的半截初始化

§8.1 第 1 条的适用范围要收窄：它证明的是**引擎自己**建的池与工作线程会回滚。
观察者（`MyServerObserver` / `EngineServerObserver`）是**在 init 里抛异常**的那一方 ——
它从来没成功返回，因此**不会**进入引擎的 initialized 列表，引擎也就不会调它的
`onServerDestroy`。所以「引擎回滚有效」这句话对基础设施那 4 段（资源库 / 配置链 /
事件监控 / 区服）**不成立**。

实测（`platform-results/2026-10-30_R00/13-probe-partial-init/probe.log`）：把 workspace 配置里的
`RMIPort` 改成 `abc`，让配置链第 9 小步抛 `NumberFormatException`。日志里
`INFRA_DESTROY_COMPLETED` 是 **0** —— 引擎只打了 `server start error`，
**没有**调观察者的 destroy。

处置：账本与逆序回收搬进 `InfrastructureBootstrap` 自己（先记账再执行、严格逆序、
单步回收失败不阻断其余步骤）。同一份日志里能看到完整的逆序销毁：

```text
<InfrastructureBootstrap> 基础设施初始化失败，开始逆序回收已开步骤
<InfrastructureBootstrap> 销毁 配置链（DB/Redis/计数器/对象存储/调度/公共配置/异步日志/RMI）
<ConfigInitialManager> destory DbAsynWriterManager → ConfigCacheInitial → SchedulerManager
  → ObjectStorageProvider → CounterProvider → RedisProvider → DbConfigInitial
  （HikariCPConnPool - Shutdown completed）→ MSWorkspaceConfigInitial
<InfrastructureBootstrap> 销毁 资源库
```

退出码 3、`SHUTDOWN_TERMINATED true`（受控关闭在探针的 `finally` 里执行，见
`archive/module-docs/mainserver/engine-migration-step2.md` §5.5）。

守卫：`InfrastructureBootstrapRollbackTest` 5 条（不需要外部依赖）。敏感性（1:1）：
去掉 `init()` 失败分支里的 `rollback()` 调用 → 2 条红
（`startFailureRollsBackOpenedStepsInReverseOrder`、`destroyIsIdempotentAfterRollback`）；
还原并重新编译后 62 用例全绿。

## 九、注销保存失败时会发生什么（2026-10-29 实测）

做法：在 `UserOnlineRecordDAO.insertOrUpdateUserOnlineRecord(…, List)` 里加一个
`-Dprobe.injectSaveFailure=true` 开关抛异常（量完已删除），然后用 `XtLifecycleProbe --hold-ms=1500`
跑三遍。**为什么必须 `--hold-ms`**：在线秒数按秒取整，登录后立刻断线时当天记录与累计秒数都是 0，
「写没写」判不出来。

| 场景 | 当天记录 `UserOnlineRecord.OnlineSeconds` | 累计 `UserTotalOnlineSeconds`（DB 计数器） | 日志 |
|---|---|---|---|
| 正常 | **2** | **2** | 无 ERROR |
| 保存失败·修前 | **0**（行是登录时 `increaseLoginCount` 插的） | **0**（没写） | 只有 `<<KuEventBus>> dispatching event error, subscriber: KuReflectMethodSubscriber@…` |
| 保存失败·修后 | **0**（仍然丢，见下） | **3**（保住了） | `<UserHandler> 在线记录保存失败，继续执行注销收尾。userId=… reason=remote_closed` |

### 9.1 修的是什么

**一处失败会打断整段注销**。原代码是：

```java
if (userOnlineRecord != null) {
    userOnlineRecord.save();                       // 抛了
    userOnlineRecord.updateOnUserLogout(...);      // ← 就再也不会执行
}
```

`updateOnUserLogout` 写的是**累计**在线秒数。丢一段当天时长可以讨论（业务口径），
丢累计值没有道理 —— 它和这次写失败毫无关系。修法是把 `save()` 就地捕获、记 ERROR 带
`userId` + `reason`，然后继续收尾。

**为什么日志也要改**：事件总线那条 `dispatching event error` 只给订阅者对象和事件类，
不给 `userId`；现场要靠读栈帧才知道是 `UserHandler.onUserLogout` 挂的。失败路径要可见，
「可见」指的是**能直接定位到人和原因**，不是「日志里有一坨栈」。

### 9.2 还没解决的（需要业务口径，不是技术选择）

**当天记录仍然会丢**：`save()` 失败后没有任何重试，`UserOnlineRecord` 对象在
`removeUserOnlineRecord` 时已经从用户属性里摘掉，异常一过就没有第二次机会。要不要重试、重试几次、
丢了能不能接受，取决于业务对「在线时长」的精度要求：

- 若能接受丢一次（几分钟内的记录会随下一次保存补齐）→ 现在这样就够；
- 若不能接受 → 需要「失败入队 + 关服前重试」，那是 T04 第二阶段的活，且必须先定
  「重试队列放哪、进程崩了怎么办」。

> **2026-11-10 已按「入队但不无限重试」落地**（见 §9.3）。上面这两条保留作为当时的判断依据。

**「单次保存」到底保存什么**（2026-11-10 补，避免把几处写库混为一谈）：
`UserOnlineRecord.save()` → `calculateAndSave(true)` → 写**两张表**：
① `UserOnlineRecordDAO.insertOrUpdateUserOnlineRecord`（表 `UserOnlineRecord`，用户维度）；
② `AccountOnlineRecordDAO.insertOrUpdateOnlineSeconds`（表 `AccountOnlineRecord`，账号维度）。
两张写的都是**日在线秒数**（`Date` + `OnlineSeconds`，批量 `INSERT … ON DUPLICATE KEY UPDATE`），
跨天时会一次补写多行（当天之前的整天按 86400 秒算）。它**不写**下面这些，别混：

| 数据 | 谁写 | 失败时是否也丢 |
|---|---|---|
| 日在线秒数（用户维度 `UserOnlineRecord`） | 本次 `save()`（登出时 / 关服排空时） | **入队重试**（§9.3），有界后仍可能丢 |
| 日在线秒数（账号维度 `AccountOnlineRecord`） | 同上（同一个 `save()`） | 同上 |
| 累计在线秒数（计数器 `tos`） | `updateOnUserLogout` → `setUserTotalOnlineSeconds` | 修后**保住**（`save()` 失败不再打断它） |
| 登录次数（`LoginCount`） | 登录时 `increaseLoginCount` | 与本条无关 |
| 最新登录/登出时间、设备、认证信息 | `UserDAO.updateUserData` | 与本条无关 |

所以「丢一次」丢的是**这一天这个人多在线了几分钟**（下次保存会从上次结算点继续累加，不会重复计），
累计值和登录次数不受影响。判据与实测数字见 §九的表格（修后 `OnlineSeconds=0` 但累计 `=3`）。

证据：`platform-results/2026-10-29_save-failure/`（`01` 无 hold 的对照、`02` 正常、`03` 修前、`04` 修后、`06` 还原后）。

### 9.3 写失败后的有界重试（2026-11-10）

**做了什么**：`UserOnlineSaveRetryQueue`（进程内、有界）。`UserOnlineRecord.persist` 在写库抛异常时
**先把要写的行入队，再原样抛出**（异常照旧让 `UserHandler` 记 ERROR，累计值照写 —— 不改变原有语义）。

**「不要过度尝试」= 四条硬上限**：

| 上限 | 值 | 为什么 |
|---|---|---|
| 每条尝试次数 | **3**（提交算第 1 次，之后最多再试 2 次） | 瞬时故障（连接池抖动 / 死锁回滚）两次机会够了；再多就是在给长期故障交学费 |
| 队列容量 | **1024 个用户** | 满了丢新来的，不挤掉已在队列的（已在队列的离成功更近） |
| **失败即停 + 冷却 30s** | 一批里**第一次写失败就停**；30s 内不再做顺带重试 | 库挂时**每一次**写都要等连接池超时（外部的 `dbconnector` 用 HikariCP，默认 `connectionTimeout=30s`）—— 不这么做，8 次就是 4 分钟；而断线高峰会让**每个**注销都付一次超时。30s 与单次超时同量级：库恢复后最迟半分钟就能重新推进 |
| 重试时机 | **只有两个**：下一次 `save()` 之前（冷却外）+ 关服排空之后（忽略冷却、同样失败即停） | 没有后台线程、没有定时器 —— 库长期不可用时，多试只会拖慢注销路径 |

**按 userId 覆盖而不是逐条排队**：同一用户后来的快照包含更早的累计（`calcDayOnlineSeconds` 累加），
且写入是绝对值 upsert，所以「新的覆盖旧的」等价且更省。

**丢弃必须可见**：每次丢弃打 WARN，带 userId、行数、已试次数、原因、累计丢弃数。
（静默丢数据正是这一整类问题最初的样子 —— 当时只有一条 `dispatching event error`，看不出是谁。）

**语义边界**：这是**尽力而为**，不是「不可丢」通道 —— 进程崩溃时队列一起丢。
要真正的至少一次，得把队列持久化（T04 第二阶段，要先定「队列放哪、崩了怎么办」）。

**关服时的两条收尾**（`InfrastructureBootstrap.drainOnlineUsersBeforeShutdown`）：
排空管「此刻还在线」的人，`retryPendingOnlineSaves()` 管「已注销但当时写失败」的人；
后者返回剩余未补写数，`>0` 时记一条 WARN 总结（明细在队列自己的 WARN 里）。
**关服补写有 2 秒总预算**（`SHUTDOWN_RETRY_DEADLINE_MS`）：库健康但队列很长时，
逐条补写累计也能把关闭拖到几十秒，而关服首要要求是尽快结束 —— 没补上的会计数后随进程结束丢掉。
预算只在两次写之间检查（单次写库不可打断），所以「库不可用」那种情况靠的是「第一次失败就停」。

### 9.4 关服到底要做什么、哪一步最慢（2026-11-10 梳理）

**必要的（不可丢）**

| 步 | 谁做 | 做什么 | 最坏耗时 |
|---|---|---|---|
| 1 | `SessionManager._rollbackOnce()`（`TRANSPORT` 回滚） | 逐个关在线会话；每个已登录用户同步落库：**日在线秒数（2 张表）+ 累计秒数 + UserData** | **N 个用户 × 3~4 次写**。库健康时每用户几毫秒；**库不可用时每次写要等连接池超时（默认 30s）** → N×30s 量级 |
| 2 | `SessionRequestLaneCommand` | 排空 actor runtime（must-consume 消息） | 与在途消息数成正比 |
| 3 | `InfrastructureBootstrap.rollback()` | 逆序回收 DB 池 / Redis / RMI / 配置 | 各组件自己的关闭超时（HikariCP 等） |

**兜底（正常路径下几乎不做事）**

| 步 | 条件 | 代价 |
|---|---|---|
| 排空 `drainOnlineUsersForShutdown(5s)` | 只有「会话没走正常关闭」时才有人 | 0 人时不做任何写；命中时按 5s 预算逐个开始 |
| 补写 `retryPendingOnlineSaves()` | 只有之前保存失败进过队列 | 空队列 0 次写；非空时最多 2s，且失败即停 |

**结论（要记住的一条）**：**关服的耗时几乎全在第 1 步**，而它由「在线人数 × 单次写库耗时」决定。
第 1 步在引擎的 `SessionManager` 里、且是同步逐个做（`COMMON_SYN` 派发 `UserLogoutEvent`，
`UserHandler.onUserLogout` 就地写库）—— 要让它有总预算或并行化，属**引擎侧改动**（T05 范围），
不是本模块能单独解决的。本模块能做的是「不额外增加关闭时间」：排空有预算、补写有预算且失败即停。

**排障用法**：关服慢时先看这两条日志 ——
`<AbstractLoginRegistrar> start/end handle doCloseIOSession`（第 1 步，每个在线用户一对）
与 `<InfrastructureBootstrap> 关服排空` / `关服补写日在线秒数`（兜底那两步有没有真做事）。

**用例 11 条**（`UserOnlineSaveRetryQueueTest`，假 writer 不连库）：补写成功即清空 / 尝试次数上限后丢弃并计数 /
同用户覆盖不增长 / 容量满不再接收 / 空队列不碰 writer / 拿不到 accountId 时只补用户维度 /
**失败即停**（20 个在队也只付一次超时）/ **冷却期内不尝试**（队列仍在）/ **冷却到期后恢复** /
**关服全量一次清空** / **关服扫也失败即停**。
**敏感性（1:1）**：去掉「尝试次数上限」两处判定 → `shouldGiveUpAfterTheConfiguredAttempts` 红（`22-*`）；
忽略「失败即停」的信号（`if (false && !ok)`）→ **3 条同时红**
（`shouldStopTheBatchAtTheFirstFailure`、`shouldSkipTheBatchDuringTheCooldown`、
`shutdownSweepShouldAlsoStopAtTheFirstFailure`，`28-*`）。



