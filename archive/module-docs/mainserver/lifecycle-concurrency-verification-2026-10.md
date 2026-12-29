# mainserver 生命周期与并发：T04 验证证据与启动失败回收实测（2026-10-28 ～ 2026-11-10）

> **归档说明（2026-12-29）**：从 `mainserver/docs/lifecycle-and-concurrency.md` 迁出的历史改动记录与实测证据（保留原章节号 §六 / §7.1–§7.4 / §八）；只读历史，不作现行口径。现行实现说明见原文档 §一–§五、§7.5–§7.6、§九。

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
