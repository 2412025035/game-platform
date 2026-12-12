# EngineRuntimeExtension 瘦身改造方案

日期：2026-12-12　状态：Phase A/B/C 已完成，待 Phase D（itemStore）

> **工作区警告（Phase C 实测）**：本仓库同时有多条并行工作流在改同一批文件（TimeScope、ItemSnapshotReply/Codec、ReloadBroadcast(Config)、PeerServiceConfig、UserCallConfig、msConfig.xml 等）。每次编辑前必须重新 Read 目标区域，不能依赖几分钟前的行号/内容；迁移方法时以磁盘最新版为准（Phase C 因此中途改写了两次：`PeerItemSnapshotOperation.register` 新增 `UserDirectory` 参数、`ReloadBroadcast` 改为动态 `Peers` 地址簿 + `defaults()` 配置）。`mvn test-compile` 当前有与本方案无关的既有失败：`TimeScopeTest` 引用已删除的常量、`PeerItemSnapshotOperationTest` 引用 ItemSnapshotReply 新字段（并行改动未同步测试）——判断编译是否通过看 **main + ops-toolkit 的 `compile`**，不要把这两处算到迁移头上。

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
- **itemStore（D）**：字段一大家子一起迁（itemStoreConfig / itemSnapshotStore / itemStore / itemJournals / itemOutboxes / itemFlushJob / 看门狗 / CommandJournalSink…）；peer 与 mailbox 的入站操作通过 holder 引用。D 后 destroy 顺序为 item 在 peer 之后拆（入站先停，安全方向）。
- **placement（E）**：`PlacementRuntime` 原本先于 `startPeerService()` 安装（按用户投递的路由读它）。迁出后 placement 在 yaml 中位于 peer **之后** —— 原注释写明「没起来时路由回落到静态 ZoneUnit.NodeId」，若 `UserCallRouter` 是 per-call 读取则窗口期行为一致；Phase E 时核实读取时机，若是 init 期捕获则改惰性。
- **warzone / crossGw / routerGw（F/G/H）**：只依赖各自配置与 actor/引擎，与后续模块无 init 依赖（入站处理器运行期才用出站网关）；跨服网关登记到 `CrossServerRuntime` 的模式照搬。
- **终态（I）**：
  - 全局 destroy 顺序按新逆序完整推演一遍（routerGw → crossGw → warzone → placement → item → peer → mailbox → permit → admin → user），确认入站先于出站、排空先于 user 拆除。
  - 删除死 getter：`warZoneModule()` / `crossServerGateway()` / `peerService()`（当前零调用，已核实）。
  - 胖扩展类 javadoc（「五件事」）整体重写。
  - 三个监听器并入 UserExtension 后，确认命令注册顺序与现在一致（分发按注册序，命令集互不相交，无冲突）。

## 7. 进度

- [x] 删除被否方案的 `runtime/module/` 包 7 个文件（2026-12-12）
- [x] Phase A：permitLog 迁移完成（2026-12-12：新建 `observation/PermitExpansionLogExtension.java`；胖扩展删除 import/字段/init/destroy 调用/start-stop 方法；yaml 加 id2；OwnEngineWorkDir 模板泛化为 N 个扩展；ServerLauncherProbe 与 OwnEngineLoginProbe（business/admin 流程）镜像生产扩展表；`mvn -pl mainserver,ops-toolkit -am compile` 通过）
- [x] Phase B：mailbox 迁移完成（2026-12-12：新建 `user.mail.MailboxExtension`；`UserItemRuntime` 增加三参 install + `snapshotStore()` holder；胖扩展删除 mailbox 字段/start-stop/init/destroy 调用/两个 import，物品装配处改为三参 install；`MailboxRuntime` javadoc 与异常文案改指 MailboxExtension；yaml 加 id3；两个探针镜像（OwnEngineLoginProbe 改为统一 extensions 数组 + `String.join` 打印）；`compile` 与 `test-compile` 均通过）
- [x] Phase C：peer 迁移完成（2026-12-12：新建 `peer.PeerExtension`，整体搬迁互调操作登记 / PeerService / UserCall / Reload 动态地址簿；`UserItemRuntime` 改持 `SnapshotItemStore` 并加 `itemStore()`；胖扩展删除 peer 字段/getter/start-stop/helper 与相关 import，物品装配保留并改名 `startItemStore`/`stopItemRuntime`；yaml id4；两探针镜像；mainserver+ops-toolkit `compile` 通过。test-compile 的失败为并行工作流既有问题，见顶部警告）
- [ ] Phase D：itemStore（把 `startItemStore` / `stopItemRuntime` 整体迁入 `user.item` 包的 Extension；注意 yaml 位置：peer id4 已在新物品扩展之前 —— 物品扩展 init 更晚，但 peer 的物品操作全部是运行期 Supplier 解析，无 init 期捕获；destroy 时物品扩展先于 peer 关闭，与原「先停入站再排空」顺序相反，需评估：建议 D 把物品排空仍留给 fat 或调整 yaml id 顺序，确保 peer 先 close）
- [ ] Phase E：placement（核实 UserCallRouter 读取时机）
- [ ] Phase F/G/H：warzone / crossGw / routerGw
- [ ] Phase I：UserExtension 终态 + 全局 destroy 推演 + 死代码清理 + javadoc 重写
