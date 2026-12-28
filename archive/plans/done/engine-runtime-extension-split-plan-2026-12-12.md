# EngineRuntimeExtension 瘦身改造方案

日期：2026-12-13　状态：✅ Phase A–I 全部完成；代码验收与真实进程优雅关服顺序实测均通过

> **工作区警告（Phase C 实测）**：本仓库同时有多条并行工作流在改同一批文件（TimeScope、ItemSnapshotReply/Codec、ReloadBroadcast(Config)、PeerServiceConfig、UserCallConfig、msConfig.xml 等）。每次编辑前必须重新 Read 目标区域，不能依赖几分钟前的行号/内容；迁移方法时以磁盘最新版为准（Phase C 因此中途改写了两次：`PeerItemSnapshotOperation.register` 新增 `UserDirectory` 参数、`ReloadBroadcast` 改为动态 `Peers` 地址簿 + `defaults()` 配置）。`mvn test-compile` 当前有与本方案无关的既有失败：`TimeScopeTest` 引用已删除的常量、`PeerItemSnapshotOperationTest` 引用 ItemSnapshotReply 新字段（并行改动未同步测试）——判断编译是否通过看 **main + ops-toolkit 的 `compile`**，不要把这两处算到迁移头上。
>
> **构建环境警告（Phase FGH 实测）**：工作区有十余个 Java 进程（疑似 IDE/其他 agent）并发清理各模块 `target`，普通 `mvn compile` 会在编译途中报大量 `NoSuchFileException: ...target/classes/...class`（连未改动类也报），**不是代码错误**。可把构建输出指到临时目录绕开：
> `mvn -pl mainserver,ops-toolkit -am compile -q "-Dproject.build.directory=$env:TEMP\phaseX-build-target"`（PowerShell）。Phase FGH 用此法 exit 0。

## 1. 问题

`mainserver/src/main/java/com/zyd/game/gameserver/runtime/EngineRuntimeExtension.java`（约 1240 行）是进程级组合根，混杂了 user 端口、命令监听器、战区、跨服网关 ×2、placement、互调服务端、邮箱、物品库、扩容落库等十余个模块的装配代码。模块越多越难维护；同时希望模块注册成功时日志收敛为「每模块一条」。

## 2. 已确认方案（用户已拍板，勿再讨论）

- **不**自制 ModuleRegistry / RuntimeModule 体系（2026-12-12 试过一版，被否，`runtime/module/` 包 7 个文件已删除）。
- **每个模块一个引擎 Extension**，类写在各自业务包下（observation、user.mail、peer、user.item、zone.placement、warzone、crossserver、user…），`extension.yaml` 每模块一行注册。
- 命令监听器类（UserCommandListeners、ConfigHandshakeListeners、MailListeners）最终并入对应 Extension：引擎 `setServerContext` 自动 `registerCmdListeners(this)`，`addListeners` 调用消失，且额外获得普通 listener 拿不到的 `@Subscribe` 能力。
- 每个模块 init 成功只打一条 INFO。

## 3. 引擎事实（已核实，勿重查）

- Extension 构造签名必须 `(int id)`：引擎用 `getDeclaredConstructor(int.class)` 反射创建（yaml 里「无参构造」的注释是错的）。**构造失败 = fail-fast**；init 失败只记日志。
- `extension.yaml` 列表顺序 = init 顺序（stage 为 final EXTENSION、稳定排序）；destroy 自动严格逆序（`ListCommand._rollbackOnce`）。
- `init()` 抛异常：引擎只记一条 `extension init error` 并**继续启动**（`Extension._executeOnce` L124-135）；destroy 异常同样只记日志。「可选模块失败不挡登录」是引擎原生语义 —— 胖扩展时代的显式 catch-ERROR 与之等效，迁移后无行为回退。
- `setServerContext(ServerContext)` 自动 `registerCmdListeners(this)`（与 `addListeners` 同一条路，`GameServerEngine` L562-564）并注册 `@Subscribe` 事件方法。
- mainserver 生产 yaml：`mainserver/src/main/resources/mainserver-config/extension.yaml`（当前 id0=EngineRuntimeExtension，id1=EngineAdminExtension）。

## 4. 迁移顺序（链尾倒拆，混跑期每步等价）

胖扩展 `init()` 内模块顺序（= 依赖链）：
`user 端口+监听器 → warzone → crossGw → routerGw → placement → peer → mailbox → permitLog`

迁移顺序（每次摘「链尾」模块为独立 Extension，追加到 yaml **末尾、EngineAdminExtension 之后**，id 递增）：

| Phase | 模块 | 新 Extension 位置 |
|---|---|---|
| A（进行中） | permitLog | `com.zyd.game.gameserver.observation.PermitExpansionLogExtension` |
| B | mailbox | `user.mail` 包 |
| C | peer | `peer` 包 |
| D | itemStore | `user.item` 包 |
| E | placement | `zone.placement` 包 |
| F | warzone | `warzone` 包 |
| G | crossGw | `crossserver` 包 |
| H | routerGw | `crossserver` 包 |
| I（终态） | 胖扩展改名 UserExtension | `user` 包：吸收 UserRuntime.install、三个 addListeners、onSessionClose |

等价性论证：新 Extension 在 yaml 中位于胖扩展之后 → init 晚于胖扩展全部内容（该模块原本就在胖扩展链尾，相对顺序不变）；destroy 早于胖扩展（该模块原本就是胖扩展 destroy 的第一批）。跨已迁模块间的顺序交叉见 §6。

### 每步操作清单（模板）

1. 在模块业务包新建 `XxxExtension extends Extension`：构造 `(int id)` 调 `super(id)`；`init()` = 原 `startXxx()` 逻辑（失败**不 catch**，交给引擎记 ERROR；成功只留一条 INFO）；`destroy()` = 原 `stopXxx()`。
2. 从 EngineRuntimeExtension 删除：字段、`startXxx`/`stopXxx`、`init()`/`destroy()` 中调用行与注释、相关 import、类 javadoc 对应描述。
3. `extension.yaml` 追加一行（id 递增，放 EngineAdminExtension 之后）。
4. 同步 ops-toolkit 探针（见 §5）。
5. 编译：仓库根 `mvn -pl mainserver -am compile`、`mvn -pl ops-toolkit -am compile`。

### Phase A 细节（permitLog）

- 新文件 `observation/PermitExpansionLogExtension.java`：
  - `init()`：`ActorPermitExpansionLogConfig.loadConfigured()`；返回空打一条 INFO「扩容落库未启用」；成功的单条 INFO 由 `config.start()` 内部已打出（`<ActorPermitExpansionLog> 扩容事件落库已启用…`），Extension 不再重复打。异常不 catch。
  - `destroy()`：`config.close()`（内部已含「关闭时有事件未写完」warn）。
  - javadoc 影响面：失败时 GM 看不到扩容记录（不影响调度与玩法）。
- 胖扩展删除点（行号为 2026-12-12 现场）：import L47、字段 L211-214、init L315-316、destroy L323-324、`startPermitExpansionLog`/`stopPermitExpansionLog` L729-765。
- yaml：id 2 = `com.zyd.game.gameserver.observation.PermitExpansionLogExtension`。
- permitLog 无 admin/GM 命令引用（已 grep 核实，影响面仅胖扩展与 misc 的 writer）。

## 5. ops-toolkit 同步点（每次迁移都要检查）

- `OwnEngineWorkDir.java`：extension.yaml 模板只有 1/2 个扩展两档（`EXTENSION_YAML_TEMPLATE` / `_2`，L68-81；写入逻辑 L145-148）。**Phase A 顺带泛化为 N 个**（header + 循环拼接条目），`prepare(...)` 的 `String[] extensionClasses` 参数签名不变。
- `ServerLauncherProbe.java` L177：硬编码 `new String[] {EngineRuntimeExtension.class.getName(), EngineAdminExtension.class.getName()}` → 追加新扩展（镜像生产 yaml）。
- `OwnEngineLoginProbe.java` L57-60（字符串常量）、L776-778（组数组）：business/admin 流程追加新扩展类名（permitLog 无配置时仅一条 INFO，对探针判据无噪声）。
- `OpenServerMain.java` 无扩展引用，非同步点（已核实）。

## 6. 依赖与坑（后续 Phase 逐个处理）

- **mailbox（B，已完成）**：余额快照的 `flushOwner` 经 `UserItemRuntime.snapshotStore()` 取得（Phase B 新增 holder：`install(service, exchangeService, snapshotStore)` 三参签名 + 访问器，uninstall 一并清），邮箱不再碰胖扩展私有字段。mailbox 的 catch+markDisabled **保留**：mailDisabled 回包里的原因是玩家侧唯一证据，引擎的 extension init error 替代不了它。
- **peer（C，已完成）**：边界定为「只迁 PeerService + 全部互调操作登记 + UserCall/Reload 出站安装」；**物品存储 / 刷库 / 排空仍留胖扩展**（改名 `startItemStore` / `stopItemRuntime`，D 再迁）。顺序：fat（含物品装配）→ admin → permit → mailbox → peer，因此 peer 登记物品操作时 holder 已就绪；mailbox 的 eager 捕获也不受影响（C 未带走物品装配）。
  - `UserItemRuntime` holder 在 C 扩展：持有 `SnapshotItemStore`（三参 install 第 3 参类型由 SnapshotStore 改为 SnapshotItemStore），新增 `itemStore()`（**不受 catalog 加载状态影响**，快照读操作需要）与 `snapshotStore()`（邮箱 flushOwner）。
  - placement 用现成的 `PlacementRuntime.current()`，不再读 fat 私有字段（E 迁移时 fat 的 placementRuntime 字段仍保留给 drain/stop，无需合并）。
  - 日志收敛：PeerService 自身已有一条启动/未启用 INFO（端口+操作清单），各操作登记 / 路由明细降为 DEBUG；失败仍 catch + ERROR（语义=不接受互调，不挡其它模块）。
  - 删除死 getter `peerService()`（零调用）。`warZoneModule()` / `crossServerGateway()` 留到 I。
  - **D 注意**：`PeerItemSnapshotOperation` 的 `UserDirectory`（在线检查 `UserService.isOnline` + `UserDAO.selectUserData`）与 reload 的动态 `nodeConfigPeers()` 都已在 PeerExtension 内，D 不需要再动它们。
- **itemStore（D，已完成）**：`user.item.ItemStoreExtension` 整体接管 `startItemStore` / `stopItemRuntime` 及全部刷库 helper（flushTick / flushWatchdog / replayFlushSpill / drainFlushOnShutdown / outbox 目录与常量）。
  - **yaml 顺序重排（重要）**：id 只是身份/去重，顺序看列表（引擎同 stage 稳定排序，见 `ListCommand.resolvedCommandOrder` L71-75；destroy 严格逆序 L107-112）。最终顺序：`fat(0) → admin(1) → item(2) → permit(3) → mailbox(4) → peer(5)`。item 必须在 mailbox/peer **之前** init（后两者启动期读 `UserItemRuntime`），因而 destroy 时 peer/mailbox 先停、item 后排空关池，满足「先停入站再排空」。以后新增模块按依赖插入，不要机械追加到末尾。
  - `FLUSH_DRAIN_BUDGET_MS` 保留在 fat（placement 的 drain 也用），item 内有同值常量（8s）。`FlushRuntime` 是全局 registry 持有者：placement drain 经 `FlushRuntime.registry()` 触发；item destroy 时 `FlushRuntime.uninstall()`，发生在 fat 的 placement 停止**之前**（item 先 destroy）——即关服逆序下 placement 后停，但 drain 只在切主 tick 中发生，关服时 drain 调度在 `stopPlacement` 才停，存在极短窗口：item 已 uninstall registry 后若 drain tick 触发，会拿不到 registry 而跳过刷库（与原行为相比：原来 stopPeerService 先 drain + uninstall registry，再 stopPlacement，窗口相同，未恶化）。
- **placement（E，已完成）**：`zone.placement.PlacementExtension` 整体接管 `startPlacement` / `stopPlacement` / `resourceDb` / `placementSource` / `startDrain` / `tickDrain`（含并行新增的 `kickOutUserForPlacementDrain`，原样保留）。
  - yaml 顺序：`fat(0) → admin(1) → item(2) → placement(3) → permit(4) → mailbox(5) → peer(6)`。placement 在 peer 前（peer init 读 `PlacementRuntime.current()`）、在 item 后（drain 用 `FlushRuntime`）。
  - destroy 逆序：peer → mailbox → permit → **placement** → item → admin → fat。placement 先停 drain 调度，item 后卸载 registry，Phase D 记录的「registry 已卸载但 drain tick 还在跑」窗口已消除。
  - `FLUSH_DRAIN_BUDGET_MS` / `PLACEMENT_REFRESH_INTERVAL_MS` 随迁；fat 不再有任何 placement/db/drain 相关 import。
- **warzone / crossGw / routerGw（F/G/H，已完成）**：新建 `warzone.WarZoneExtension`、`crossserver.CrossServerGatewayExtension`、`crossserver.CrossServerRouterGatewayExtension`，start/stop 原样搬迁（先 Runtime 注销再 close；失败 catch + ERROR）。三者均无 init 依赖，yaml 放在 admin 之后、item 之前。`startIfConfigured` 与 `start()` 已自带未配置/启动 INFO，Extension 不重复打成功行。死 getter `warZoneModule()` / `crossServerGateway()` 已删（零调用）。
  - 当前 yaml：`fat(0) → admin(1) → warzone(2) → crossGw(3) → routerGw(4) → item(5) → placement(6) → permit(7) → mailbox(8) → peer(9)`。
  - 各 Runtime / Operation 的 javadoc 仍有「由 EngineRuntimeExtension 安装」等过时表述（peer、item、warzone、crossserver、writebehind、config 等约 20 处），统一留到 Phase I 做文档引用清扫，不影响编译。
- **终态（I）**：
  - fat 现在只剩 89 行：`setServerContext` + `init`（UserRuntime.install、PlatformWriteModes、UserCommandListeners / ConfigHandshakeListeners / MailListeners 注册）+ `destroy`（UserRuntime.destroy）+ `onSessionClose`。下一步：改名为 `UserExtension` 并迁入 `user` 包；`UserCommandListeners` / `ConfigHandshakeListeners`（在 module.activity 包）/ `MailListeners` 如何并入需先确认构造依赖（它们都吃 ServerContext），可保留独立 listener 类由 UserExtension 注册，不必强行合并。
  - 改名后同步：`extension.yaml` id0 类名、`ServerLauncherProbe`（class 引用）、`OwnEngineLoginProbe`（字符串常量）、`ItemSnapshotPeerProbe` 等 javadoc 引用、`mainserver/docs` 与 `docs` 中按类名定位的说明；全局 grep `EngineRuntimeExtension` 清扫（含各 Runtime 的异常文案与 javadoc）。
  - 全局 destroy 顺序按最终 yaml 逆序推演（peer → mailbox → permit → placement → item → routerGw → crossGw → warzone → admin → user），确认入站先停、drain 先于 item 卸载 registry、user 最后拆。
  - 确认命令注册顺序与现在一致（三个 listener 的注册都在 UserExtension.init 内，顺序保持 user → configHandshake → mail）。

## 7. 进度

- [x] 删除被否方案的 `runtime/module/` 包 7 个文件（2026-12-12）
- [x] Phase A：permitLog 迁移完成（2026-12-12：新建 `observation/PermitExpansionLogExtension.java`；胖扩展删除 import/字段/init/destroy 调用/start-stop 方法；yaml 加 id2；OwnEngineWorkDir 模板泛化为 N 个扩展；ServerLauncherProbe 与 OwnEngineLoginProbe（business/admin 流程）镜像生产扩展表；`mvn -pl mainserver,ops-toolkit -am compile` 通过）
- [x] Phase B：mailbox 迁移完成（2026-12-12：新建 `user.mail.MailboxExtension`；`UserItemRuntime` 增加三参 install + `snapshotStore()` holder；胖扩展删除 mailbox 字段/start-stop/init/destroy 调用/两个 import，物品装配处改为三参 install；`MailboxRuntime` javadoc 与异常文案改指 MailboxExtension；yaml 加 id3；两个探针镜像（OwnEngineLoginProbe 改为统一 extensions 数组 + `String.join` 打印）；`compile` 与 `test-compile` 均通过）
- [x] Phase C：peer 迁移完成（2026-12-12：新建 `peer.PeerExtension`，整体搬迁互调操作登记 / PeerService / UserCall / Reload 动态地址簿；`UserItemRuntime` 改持 `SnapshotItemStore` 并加 `itemStore()`；胖扩展删除 peer 字段/getter/start-stop/helper 与相关 import，物品装配保留并改名 `startItemStore`/`stopItemRuntime`；yaml id4；两探针镜像；mainserver+ops-toolkit `compile` 通过。test-compile 的失败为并行工作流既有问题，见顶部警告）
- [x] Phase D：itemStore 迁移完成（2026-12-12：新建 `user.item.ItemStoreExtension`，物品装配/刷库/看门狗/补写/排空/outbox/关池整体迁入；fat 删除全部 item 字段、常量与方法（约 −390 行，diff 干净无换行重写）；yaml 重排为 fat→admin→item→permit→mailbox→peer 并加顺序注释；两探针同步；`mvn -pl mainserver,ops-toolkit -am compile` 通过）
- [x] Phase E：placement 迁移完成（2026-12-13：新建 `zone.placement.PlacementExtension`，快照/来源/资源库/drain 协调器整体迁入；fat 删除字段、常量、方法与全部相关 import（fat 降至 ~250 行；相对 HEAD 累计 +5/−629）；yaml 重排为 fat→admin→item→placement→permit→mailbox→peer；两探针同步；`mvn -pl mainserver,ops-toolkit -am compile` 通过）
- [x] Phase F/G/H：warzone / crossGw / routerGw（2026-12-13 核对：`WarZoneExtension`、`CrossServerGatewayExtension`、`CrossServerRouterGatewayExtension` 已存在，生产 yaml 与 `ServerLauncherProbe` / `OwnEngineLoginProbe` 均已按同一顺序登记；胖扩展中的 start/stop 与字段已删除。`ServerLauncherEngineConfigTest` 增加随包扩展清单的完整顺序、类型与 `(int)` 构造守卫）
- [x] Phase I 代码收口：`user.UserExtension` 已成为正式实现，生产 yaml 与两个 ops 探针已切换；旧 `runtime.EngineRuntimeExtension` 保留为 `@Deprecated` 兼容子类（**新旧类不能同时登记**，否则重复安装用户端口）。35 个 Java 文件的旧归属注释与 `runtime/package-info.java` 已更新，死 getter 已无引用；`mainserver,ops-toolkit -am compile`、`mainserver javadoc:javadoc`、扩展顺序/用户运行时/生命周期定向测试均通过。
- [x] 真实进程优雅关服实测（2026-12-13）：用 `OwnEngineLoginProbe --flow=admin` 装载完整 10 个扩展，`ENGINE_RUNNING true`、`print_info` / `placement_info` 均 `resultCode=1`，`reload_proto` 两轮均 `handlers=4 failures=0`，`SHUTDOWN_TERMINATED true`、`INFRA_INIT_COMPLETED 1`、`INFRA_DESTROY_COMPLETED 1`、退出码 0；引擎实际打印的 destroy 顺序为 `Peer(9) → Mailbox(8) → PermitLog(7) → Placement(6) → ItemStore(5) → RouterGw(4) → CrossGw(3) → WarZone(2) → Admin(1) → User(0)`，无扩展 init/destroy error。运行需显式传 `configSnapshotJdbcUrl/User/Password/configEnv`（直启引擎的探针不经过 `ServerLauncher` 的 Resource_URL 推导），并把自有 `.ds` / mapping 汇总到临时 `proto_desc_set` / `proto_mapping`；证据日志：`%TEMP%\phase-i-shutdown-20261213-114502\probe.out.log`。
