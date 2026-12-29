# mainserver 部署手册 §4.4–§4.4a：内容表与物品挂库

> **来源（2026-12-29 重组）**：原 `mainserver/docs/own-engine-deployment.md` §4.4、§4.4a，正文原样迁移，小节号沿用。
> 入口与目录见 `mainserver/docs/own-engine-deployment.md`。

### 4.4 第十一个 `-D`（可选）：内容表

**默认从库读**（2026-12-08）：不写任何属性时，进程会读 `platform_config.config_snapshot`
里该环境的生效快照。

**2026-12-11 起本地开发不需要任何属性**：快照库连接由 `msWorkspaceConfig.xml` 的
`Resource_URL` 推导（**同一个实例，库名换成 `platform_config`**），账号/口令沿用
`Resource_User` / `Resource_Password`（密文按 `Resource_CipherPwd` 解）；环境名取该文件的
`Config_Env`（内置配置里是 `dev`）。所以 IDE 里零参数启动即可。

**部署方要连别的实例/环境时才覆盖**（只补空值，不覆盖显式 `-D`）：

```powershell
-Dcom.zyd.game.configEnv=dev
-Dcom.zyd.game.configSnapshotJdbcUrl=jdbc:mysql://<host>:3306/platform_config
-Dcom.zyd.game.configSnapshotJdbcUser=<用户>
-Dcom.zyd.game.configSnapshotJdbcPassword=<口令>
# 可选：解包缓存目录（默认 <user.home>/.game-platform/config-cache，与启动目录无关）
-Dcom.zyd.game.configSnapshotCacheDir=<目录>
```

> `platform_config` 与 `resource` 不在同一实例时，必须显式给
> `-Dcom.zyd.game.configSnapshotJdbcUrl` —— 推导只换库名、不换实例。

**改回读文件**（旧部署的等价行为）：

```powershell
-Dcom.zyd.game.configSource=file -Dcom.zyd.game.configDir=<deploy>\config\content
```

> 优先级：显式 `configSource` > 只写 `configDir`（视为 file）> 默认 db。
> 默认 db 而既没有 `Resource_URL` 也没配 `-D` 时**启动失败并指名缺哪个属性** ——
> 不会静默退回「不加载配置」。环境名同样不猜：`-Dcom.zyd.game.configEnv` 与
> `Config_Env` 都没有时启动失败（猜错会读到别的环境的快照）。

产物内容：`item_tbcurrency.json`（188 行）+ `item_tbstuff.json`（15 行）+ `manifest.jsonl`
（每张表的 sha256 与字节数，启动时逐个比对）。

**服务器只校验自己读的字段**（id 正整数、名字非空、子类 1/2/3、上下架 0/1、两个上限非负、
同一类型的 id 不重叠），类型 / 必填 / 枚举由导出期（Luban schema）负责。依据与取舍见
`docs/reference/config-strategy/validation.md` §8.2 与 `archive/module-docs/reference/config-strategy-history-2026-12-29.md` §14.4。

**这两张表就是物品定义的来源**：`JsonlItemCatalog` 把它们接成 `ItemCatalog`，
`UserItemService` 的发放 / 扣减按它校验。语义只映射已确认的部分 ——
货币的「物品上限」→ 持有上限（0 或没配 = 不限）；
材料的「堆叠上限」是背包格子怎么装，**不是**持有上限，所以材料按不限处理。

**物品写服务什么时候可用**：`UserItemRuntime` 在「物品库已配置
（`-Dcom.zyd.game.itemStoreConfigPath`）**且**本节的 JSONL 配置已装载」时才可用；
缺哪个，启动日志会写一行 `物品写服务不可用：<缺什么>`。

**写入口（2026-11-27 已开放）**：可用时登记互调操作 `user.item.grant`
（启动日志 `物品发放入站操作已登记：user.item.grant`），由 GM 经 RPC 发起；
不可用时**不登记** —— 对端拿到 `UNSUPPORTED`（这个部署没有写入口），
而不是 `ITEM_SERVICE_NOT_AVAILABLE`（部署故障、值得重试）。命令身份（`commandId`）
由调用方生成并携带，服务端只校验形态与判重；业务拒绝走应答，只有部署故障才抛异常。

**同一用户的写入串行化（2026-11-27）**：`UserItemWriteGate` 按调用时刻的在线状态分流 ——
**在线投给该用户自己的 Actor 并等结果**（`UserSerialDispatch`，按 userId 串行），
**离线按 userId 加锁**（256 片 `ReentrantLock`）。在线但 Actor 收不下（邮箱满/关闭中）
时报「忙」而不是就地执行（就地执行会与排在 Actor 里的写并发）。等 Actor / 等锁超时
（默认 1.5 秒）抛 `ItemWriteUnknownException` → 框架折成 `FAILED` → GM 记「未定案」，
按原 `commandId` 重查。跨进程同时写同一用户仍不覆盖（切服/移交要先夺权）。

**快照 + 追加日志（2026-12-03 取代「增量写缓存」）**：装配好之后，余额走 `SnapshotStore`
（读与写都只碰缓存，首次访问从库加载整份状态，定时把**整行绝对值**写回库）；
命令记录与流水走 `AppendOnlyJournal`（入队后批量 `INSERT`，靠唯一键幂等）。
日志队列满（库长时间不可用）时溢出到本地 outbox：`-Dcom.zyd.game.itemOutboxDir`
（默认工作目录下的 `item-outbox`），库恢复后自动回放、成功一段删一段 —— 必须放本地持久卷。
落库顺序固定为 **余额快照 → 命令记录 → 流水**（命令记录早于余额会让重试少发），
由 `ItemFlushTarget` 内部的 `OrderedFlushTarget` 保证。写模式、决策树与崩溃窗口见
`docs/reference/storage-modes.md`。

**刷库节奏是通用抽象 `misc.writebehind`**（2026-11-29）：固定 **200ms 节拍** +
每个模块自己的间隔（运营参数 **`<模块>.flushIntervalMs`**，物品是 `item.flushIntervalMs`，
默认 1000、允许 200~10000 毫秒）。**改值不需要重启**：最多等一次参数刷新（30 秒），
或在目标服敲 `reload_config` 立刻生效。新增一个模块只需实现 `FlushTarget`
（多少条待落库 / 怎么刷 / 怎么快照），节奏与兜底都是共享的。

**关服保证**（2026-11-29）：先停调度 → 在 8 秒预算内**反复重试**排空（退避 50→1000ms）→
仍然失败就把待落库内容**落盘**到工作目录的 `item-flush-spill.jsonl`，下次启动自动补写
（补写成功才删文件；文件里有「当前进程没注册的模块」或刷库仍失败时**保留文件**并报 ERROR）。

**快照写库的批量边界是「同一个库的同一张表」，不是「一个用户」**：`ItemSnapshotSource.write`
先按 `UserShardRouter.targetOf(userId)` 聚合，**同库同表合成一条多行
`INSERT ... ON DUPLICATE KEY UPDATE`**（按 **500 行/块** 切；切块单位是「用户」，
一个用户的整份状态不会被切到两条语句里 —— 否则部分成功无法按 key 报告）。
失败时 `SnapshotWriteException.completedKeys()` 精确给出已完成的用户。
判据：`ItemSnapshotSourceTest`（绝对值/幂等/类型隔离）+ `ItemShardRoutingTest`（真库两库）。

**写法就是一条 SQL**：渲染交给 `data-support` 的
`com.zyd.game.jdbc.DeferredSql`（`render(head, row, tail, rows)` → `(sql, args)`）。
`ItemSnapshotSource` 与两个 journal sink 都用它拼语句，所以「会发几条 SQL、长什么样」在代码里直接可读。

**它不认识主键**（用户 2026-11-30 指出：不是每张表都以 `userId` 为主键）：
`DeferredSql` 的每行参数只是<b>按占位符顺序排列的列值</b>，联合主键
（例如 `(ZoneId, UserId, Seq)`）只是占位符多几个。别的表要定义自己的分组类型，
不要复用物品的 `(userId, 整份状态)` —— 复用会让「按什么回滚/报告完成」被一个不相干的键绑住。

**分库分表已实接（2026-11-30，P2-2）**：路由抽成 `UserShardRouter`
（`targetOf(userId)` + `databaseFor(targetId)`），`ItemSnapshotSource` 的
**读（load）与写（write）共用同一个判断** —— 这不是预留接口，而是正确性要求：
两处各写一遍分片算法，迟早出现「读 A 库、写 B 库」，那时余额像凭空变化而两边日志都正常。
`write` 先按目标聚合：**同库同表合成一条语句、跨库各一条**（不能跨库合成，那是不同连接）；
跨分片当前**串行**执行（并行要另配线程池，且失败语义要从「已写到第几块」扩成
「哪些目标已完成」）。
三个实现：
<ul>
<li>{@code SingleUserShardRouter} —— 单库单表（`ItemStoreConfig` 只配 `url`）的默认实现；</li>
<li>{@code DbGroupShardRouter} —— 按工作区库组分片（2026-12-01 接线，2026-12-04 起只给
  account / config / warzone 这类仍由库组选库的表用）：目标标识 = `&lt;库别名&gt;.&lt;表名&gt;`，
  库由 `DbGroup.getDb(分片键)` 选、别名由 `DbManager` 解析；数据层是 `DbSqlExecutor`。
  **玩家资产不再走它**：`ItemStoreConfig` 的 `dbGroup=&lt;库组名&gt;` 键已于 2026-12-04 退出，
  配了会在启动期失败（玩家资产的路由形态由组合根固定为 `zone-prefix`，见 §4.4a）；</li>
<li>{@code FunctionUserShardRouter} —— 自定义算法时用（两个函数即可表达），
  适配器是同一个 `DbSqlExecutor`；</li>
<li>测试用匿名实现（见下）。</li>
</ul>
判据：`DbGroupShardRouterTest`（纯函数）+ `DbSqlExecutorTest`（真库）+
`ItemShardRoutingTest.dbAdapterRoutesAndReadsThroughTheSameShard()`（真库两库，
与 `Jdbc` 通路的落点逐条对齐）+ `ItemShardRoutingViaResourceDbTest`（**真资源库 + 真玩家库**，见下）。
1:1 敏感性：把 `targetOf` 改成恒返回 `shardA.user_item` → 恰好 2 条红
（路由断言 + 落点断言）；让 `ItemStoreConfig` 忽略 `dbGroup` →
`itemStoreConfigRejectsTheRetiredDbGroupKey` 一条红。

### 4.4a 把物品挂到玩家库组（部署步骤，2026-12-01 验证）

物品是玩家个人资产，最终形态是**和玩家数据同库同分片**（一个 `userId` 一个分片键），
不是另起一套物品分片。三步都是部署侧动作：

1. **资源库放行库组**：`resourceconf` 里 `ConfType=dbGroup / ConfKey=availableDbGroups`
   要包含 `user`（代码默认只有 `resource`）。基线值已是
   `resource,config,account,user,zone,zonelog,userlog,warzone,channel,sdk,battle,gm,gmlog,stat`；
   同时 `LogicDbSource` 要有 `user` 组到玩家库的映射（本地基线：`user` → `user_0_0` → 物理库 `user`，
   算法 `IdSegmentHashDbGroup`）。
2. **每个玩家库建三张表**：`user_item` / `user_item_ledger` / `user_item_command`
   （`db/schema/20-user_z.schema.sql` 的前三张）。三张表都按 `userId` 经同一个路由落库组 ——
   流水与命令记录也带 `UserId` 查询条件，所以它们跟着玩家走，不留在单库。
3. **物品库配置**（`-Dcom.zyd.game.itemStoreConfigPath` 指向的文件，或在 `msConfig.xml` 里配
   `ItemStoreConfigPath`）：
   - **路由形态由组合根决定（2026-12-12 起不再是配置项）**：生产进程固定按 `userId` 的十进制区号
     前缀落 `user_z<originZoneId>`，`url` **可以省**（本进程不为单库开池，路由表与实例地址来自资源库）；
     本地示例见 `%LOCALAPPDATA%\platform-item-store.properties`；
   - **`routingMode` 已退出（2026-12-12）**：配了会在启动期抛并说明生产固定 `zone-prefix`；
   - **`dbGroup=<库组名>` 已退出（2026-12-04）**：配了同样在启动期抛。静默忽略会让部署方以为
     还在按库组分片，而实际全在单库。

**证据**：`ItemShardRoutingViaResourceDbTest`（`-Dplatform.resource.db.properties` 指向资源库）
在本机实测通过 —— 资源库 → `DbManager` → `user` 组 → `DbGroupShardRouter`
（目标 `user_0_0.user_item`）→ 写入后用玩家库的 `Db` 直接读回；
另有 `itemStoreConfigRejectsTheRetiredDbGroupKey` 验证 `dbGroup` 键被响亮拒绝。
缺 `user_item` 表时该用例**跳过并说明**（那是部署没做完，不是代码错）。
（那是部署没做完，不是代码错）。

判据：`ItemShardRoutingTest`（真实 MySQL，两个独立测试库 `platform_test_item_shard_a/_b`，
按 `userId % 2` 路由）3 条：
① 两个用户在 A、一个在 B → 各自落到自己的库，且**另一库里查不到别人的用户**；
② 写进 B 的用户必须能从 B **读到**（读错库会得到空状态）；
③ 把 B 库的表删掉 → 抛 `SnapshotWriteException`，`completedKeys()`**只含 A 库那个用户**，
且 A 库那笔确实已在库里。
1:1 敏感性：把 `write` 的路由换成固定目标 → 三条全红。

**切块单位必须等于「报告完成的单位」**：一条多行语句要么全成、要么全不成；两条语句之间失败就是
「前一条已提交」。物品按「用户」报告完成，所以按用户切块；把同一个用户的整份状态切到两条语句里，
第二条失败时这个用户是「完成还是没完成」就说不清（绝对值重写虽然幂等，但会多写一次，且报告失真）。

**失败必须精确到「哪些用户已落库」**：整批可能被切成多条语句，中途失败时前面的语句已提交。
所以失败一律抛 `SnapshotWriteException`（带 `completedKeys()`），调用方只把<b>没写成功的用户</b>
保持脏 —— 绝对值语义下下一轮重写整份，不会重复累加；把已成功的也标脏只会白写一次。

**代价**：进程崩溃最多丢「间隔 + 节拍」内的变更（默认 1.2 秒）；关服时若库不可用，
数据在兜底文件里（不会丢，但需要下次启动才能补）。
