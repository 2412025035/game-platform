# 使用手册 §4.2：GM / 管理命令（admin 通道）

> **来源（2026-12-29 重组）**：原 `docs/reference/user-guide.md` §4.2，正文原样迁移，小节号沿用。
> 入口与目录见 `docs/reference/user-guide.md`。

### 4.2 GM / 管理命令（admin 通道）

**先开通道**：`handler.yaml` 的 `admin` 块（键表见 §3.4）。没配齐就是**禁用**（fail-closed），
启动日志会出现一条 `<AdminMessageHandler> admin.superUserMd5 / admin.superPasswordMd5 未配齐…已禁用` ——
这条 WARN 不影响普通 admin，只影响 superAdmin 通道。

**帧格式**（唯一权威出处是 `mainserver` 的 `AdminClient` 类注释，那里逐字段写清了长度前缀）：
请求 `[4 字节总长][1 字节类型=1][1 字节 len][user][1 字节 len][password][2 字节 len][cmd][4 字节参数个数][每条 4 字节 len + 内容]`；
应答 `[4 字节总长][1 字节类型][4 字节结果码][4 字节 len][描述]`。**总长不含那 4 字节长度本身、含类型字节**。

**结果码**（`AdminResultCode`，两套引擎取值相同，是线上契约）：
`1` 成功 / `11` IP 不允许 / `12` 用户不存在 / `13` 密码不对 / `14` 未知命令 /
`15` 不支持 / `16` 参数有误 / `17` 执行失败 / `18` 执行错误 / `19` 异常。

**命令分两类，走的是同一个通道**：

| 谁处理 | 命令 | 说明 |
|---|---|---|
| **引擎**（`AdminMessageHandler` 的 `switch`，**不投事件总线**） | `shutdown`、`stop`、`reload_ip_block_file`、`reload_ip_white_file`、`reload_proto` | 这几条**不在**业务命令表里，但客户端发过来就能用 |
| **业务**（`AdminCommandDispatcher`，16 条） | `print_admin`、`kick_out_user`、`print_user`、`print_offlineUser`、`remove_offline_user`、`cheat_user`、`copyright`、`shell`、`adjust_request_worker_size`、`print_info`、`reload_config`、`reload_tables`、`config_version`、`init_robot`、`warzone_status`、`placement_info` | 由扩展 `EngineAdminExtension` 建表并分派；`print_admin` 会打印当前全部命令 |

> 判据：**「命令表里没有」不等于「不能用」**。`reload_proto` 就是例子 —— 引擎在投事件总线之前
> 已经把它处理掉了。要确认一条命令能不能用，从客户端发一条看应答，别读服务端的注册表。

**热更相关的三条**：

| 我要… | 命令 | 怎么确认生效 |
|---|---|---|
| **换一份内容表产物**（货币/材料等），不重启 | `reload_tables <目录或 zip>` | 应答 `已生效（未落盘…）：snapshot=xxxxxxxxxxxx，currency 188 行、stuff 15 行`；回车里的快照前缀应与 `manifest.jsonl` 的哈希前 12 位一致 |
| 换完还要**让重启也用新的** | `reload_tables <目录或 zip> persist` | 应答 `已落盘并生效（目录 …）`；到该目录看 `manifest.jsonl` 已被替换 |
| 只想先确认这份产物能不能装 | `reload_tables check <目录或 zip>` | 应答 `校验通过（未生效）：snapshot=…`；失败时回 `17` 并写出原因，**旧配置不动** |
| 改完 `CommonConfig` / `PackageStateConfig` 不想等 30 秒 | `reload_config` | 应答正文 `commonKeys=N packageStateRows=M status=common[...] packageState[...]`；随后 `print_info` 里 `configReload:common[rounds=]` 的轮数**必须比之前大** |
| 改完配置还要**让在线玩家退出**、重连时拿新内容 | `reload_config kick` | 应答在刷新摘要后面多一段 `kicked=N`；玩家客户端收到「游戏配置已更新，请重新登录获取最新内容。」后断线，服务端日志 `closeReason=config_updated` |
| 换协议文件（`.ds` / 映射表）不重启 | `reload_proto` | 应答 `handlers=N failures=0`；有失败时回 `17` 并把 `type=…: 根因` 带在正文里 |
| 看热更到底跑了多少轮、失败几次 | `print_info` | 正文有 `configReload:common[rounds=R failures=F lastFinishedAtMS=…] packageState[...]` 与 `activityConfig:[gameplayConfig[...] params[...]]`；失败计数变化时会额外打一条 WARN，并推一条指标 `counters.ConfigReload\|common\|failures`（另一张表是 `\|packageState\|`）—— 前者给日志，后者给采集 |
| 看调度器的计数（提交 / 完成 / 耗时 / 异步延迟） | `print_info` | 正文有 `counters.seriesCount:N` + 每序列一行 `counters.SchedulerStatus\|<调度器>\|<作业类型>\|<指标>:值`；`counters.dropped` 只在有丢弃时出现（序列超上限或键非法） |
| 看玩法配置各族的当前版本 | `config_version [族名]` | 配了库回 `gameplayConfig=families=N` + 每族一行 `family=… version=… rows=… operator=…`；没配库回 `gameplayConfig=disabled` 并给出该设的 `-D` |
| 一个服改完配置，**让其余服也刷** | `reload_config broadcast`（可与 `kick` 组合） | 应答在刷新摘要后面接 `broadcast=requestId=… peers=N ok=N failed=N` + 逐台一行 `ok/FAIL <host:port> <结论>`；对端内容没变时那一行是 `ok … unchanged common=…`（不重读、不踢人）；**没配置广播时回 `17` + `broadcast=disabled`**（不会假装成功） |

**归属观测与归属闸（P0 只读 + P1a 闸门 + P1b 租约源）：`placement_info`**

回答「每个合服单元归哪个节点、第几代、什么状态、租约还剩多久、路由用了归属快照还是静态口径」。
归属**按服（合服单元）决定，不按用户**：`userId` 只用于反查它属于哪个单元；`ZoneUnit.NodeId`
是归属意图，`game_unit_lease` 只记运行期状态/代次/租约。当前**没有控制面写状态**：没有租约行时
状态会一直是 `ACTIVE`；它的作用是先把归属视图、路由计数与登录/写闸的拒绝点变成可见事实。

| 字段 | 读法 |
|---|---|
| `placement.source` / `placement.version` / `placement.ageMs` | 来源（资源库可用是 `resource-lease`，不可用回 `static`）、控制面版本（当前是 0）、快照年龄；年龄持续增大 = 刷新停了，看 `refreshFailure` |
| `placement.states` | 五个状态的数量（含 0）；当前正常是 `ACTIVE=N`，其余为 0 |
| `placement.routedToPlacement` / `routedToStaticFallback` | 路由用了归属快照 / 回落到 `ZoneUnit.NodeId` 的次数；当前允许回落，接控制面后要逐步收敛到 0 |
| `placement.deniedNotOwner` | 归属快照说「该单元已失权/无主」而拒绝路由或登录的次数；大于 0 先查归属/配置，不要调容量 |
| `placement.deniedMigrating` | 登录闸因 `DRAINING`/`FLUSHED` 拒绝新登录的次数；**P1a 起不再恒为 0**（写闸的同类拒绝在互调应答里带 `resultCode=MIGRATING`，不在这里计数） |
| `unit.<id>:owner=… epoch=… state=… leaseRemainingMs=… onlineUsers=… local=…` | 逐单元归属；`onlineUsers=n/a` = 该单元不在本机，在线数只能由持有它的节点回答 |

**租约表（P1b，可选）**：执行 `db/schema/06-resource.schema.sql`（目标库 `resource`）建
`game_unit_lease`。**没有这张表、或表里没有行，都按 `ZoneUnit.NodeId` 静态归属**
（`ACTIVE` / `epoch=1` / 无租约），行为与接入前完全一致；表不存在只打一条 INFO，不是错误。
游戏服只对 `DRAINING → FLUSHED` 做一次带 `OwnerEpoch` 条件的更新；改 owner/epoch 仍属控制面。

**排空协调器（P1c）**：归属快照每 2 秒刷新一次；本机持有的单元变成 `DRAINING` 后，
协调器每秒跑一轮：

1. 踢掉该单元在线用户（走正常下线保存链），并拒绝新登录/新写；
2. 等在线人数归零（默认 10 秒）；**超时不报 FLUSHED**（旧主还有活会话，切走会双写）；
3. 刷库（物品/命令记录/流水/outbox + 在线记录）；**刷库失败也不报 FLUSHED**；
4. 成功才把 `game_unit_lease` 的 `DRAINING` 条件更新成 `FLUSHED`（带 `OwnerEpoch` 与
   `State='DRAINING'` 两个谓词；影响 0 行说明有人先切了，记 ERROR 不重试）。

变成 `FENCED` 时：只踢人、**不刷库**（新主从最后一份持久状态加载，旧主再刷就是旧数据覆盖新主）。
归属集合变化时（新主拿到单元 / 旧主失去单元）会立即触发一次区服重载，不等 60 秒热更。
观测计数见 `placement_info` 的 `drainStarted` / `drainFlushed` / `drainFailed` /
`drainTimedOut` / `drainFenced` / `evictedUsers`。

**手工切主（P1c）**：确认旧主/新主都在线、`game_unit_lease` 有该单元的 `ACTIVE` 行后，在运维机执行
（classpath 取法同 §4.4）：

```powershell
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <ops-toolkit classpath> `
  com.zyd.game.gameserver.ops.PlacementSwitchover `
  --credentials=C:\secure\resource-db.properties --unit=70 --target=2
```

正常会依次打印 `SWITCHOVER_DRAINING` → `SWITCHOVER_FLUSHED` → `SWITCHOVER_DONE`。
`--timeout-ms`（默认 60 秒）内没等到 `FLUSHED` 时**失败退出、不自动强切**；确认可以丢未刷数据后
加 `--force`（跳过等待，直接推进 epoch 与 owner）。`--dry-run` 只打印计划；`--epoch` 不写则读当前行。
每一步都带 `expectedEpoch` 条件更新：两个运维同时切同一单元时，后一个会失败而不是覆盖前一个。

**归属闸（P1a）**：没有控制面写状态时所有单元仍是 `ACTIVE`，闸门不生效；一旦状态变为：

- `DRAINING` / `FLUSHED`：新登录回 `ZONE_IS_CLOSING`；`user.item.grant` 回
  `REJECTED resultCode=MIGRATING`（可等切主完成后按原 `commandId` 重试）；
- `FENCED` 或归属在别的节点：登录回 `CAN_NOT_LOGIN`；发放回 `REJECTED resultCode=NOT_OWNER`
  （**不要**重试原命令，先改路由/等切主）。

没有该单元的归属记录时放行，与接入前一致。

启动日志对应一行：`<PlacementExtension> 归属快照已启动：source=resource-lease localNodeId=… refreshMs=2000`
（资源库不可用时是 `source=static`）。P1a 起被登录/写闸消费，但仍不写状态。
如果这行是 ERROR，路由与闸门会回落到静态口径，行为与接入前一致。

**跨进程广播怎么启用**（默认关闭，单服部署不用配）：两份 properties 都放仓库外。

1. 本进程要能被调进来 —— `-Dcom.zyd.game.peer.serviceConfigPath=<文件>`，内容只有 `listenPort=<端口>`
   （`0` = 系统分配，仅本地调试；端口必须只对内网开放，互调层本身没有鉴权）；
2. 广播参与与收件人清单 —— `-Dcom.zyd.game.peer.reloadBroadcastConfigPath=<文件>`，键三个：
   `peers`（**可选**，逗号分隔的 `host:port`，重复项自动去重）、`deadlineMs`（缺省 2000）、
   `token`（可选，**生产多服建议配**：配了之后对端只接受带同口令的调用）。

- **配了这个文件 = 参与广播网络**（会接受别人的通知）；`peers` 只决定**要不要扇出**。
  星形扇出里绝大多数节点是**叶子**：只配 `token`、不配 `peers`，它们只被通知、不通知别人。
  叶子节点的启动日志写 `peers=0（叶子节点：只接受通知，不扇出）`；
  在叶子上敲 `reload_config broadcast` 会回 `17` + `broadcast=disabled（配置里没有 peers…）`。
- **扇出是星形**：只有发起方通知对端，接收方刷新完就结束、**不再转发** —— 所以结构上不可能成环。
  代价是发起方要知道全部对端；那份清单本来就是部署方手里的东西。
- **逐台给结论，不是「一台失败整体失败」**：三台里挂一台，另外两台已经刷新了。
  折成一个布尔值，运维只能整批重试 —— 而那会把已刷新的服再刷一遍。
- **按内容指纹比对：内容一样就不重读、也不踢人**。发起方把自己的配置指纹（`common=… packageState=…
  gameplay=…`，由三份已加载快照算出）随广播带过去；接收方比对：
  - **相同** → 回 `unchanged common=…`，不刷新、不踢人（运维连点两次不会把全服踢两遍）；
  - **不同或没带** → 正常刷新（`kick=true` 再踢人）。
  两张既有配置表没有版本列，所以「版本」只能用**内容**定义：两边加载到的内容一样就是同一个版本。
- **`requestId` 去重**：同一次广播的重试与连点不会把配置刷两遍、人踢两遍（去重表容量 64，溢出丢最旧的）。
  对端回 `duplicate requestId=…` 就是「这条已经处理过」。
- **顺序**：本地刷新 → 扇出 → 本地踢人；刷新失败就**不扇出**（本地都没刷上却让对端刷了，
  集群会长期不一致，而两边日志都写着成功）。
- **`token` 是唯一的收窄手段**：不配 = 任何能连到该端口的人都能让这台服刷新并踢人。
- **`deadlineMs` 要覆盖「握手」，不是一次 RTT**：每次广播**新建连接**，单次调用要付
  TCP 握手 + HTTP/2 settings + 一次请求响应 ≈ **3–5 个 RTT**。实测（Windows↔WSL2 + `tc netem`）：
  400ms 延迟时 `deadlineMs=2000` **失败**、8000 成功；2500ms 延迟时 5000 仍失败。
  默认 2000 只适合 RTT ≲ 100ms 的内网；跨机部署按 `≥ 8 × RTT` 估。**不要**因此调大默认值 ——
  内网里 2 秒足够，调大只会让「真挂了的对端」拖慢整批。
- **「FAIL」不等于「没执行」，但也可能真的没执行**：两种超时在发起方看起来**完全一样**
  （都是 `DEADLINE_EXCEEDED`），只有对端日志能区分：
  - 对端日志**有**这条 `requestId` → 已执行，应答丢了（实测：400ms 延迟 + 2 秒 deadline，
    A 报超时而 B 的日志是 `内容未变，跳过刷新`）。重发同一 id 会被去重；
  - 对端日志**没有**这条 `requestId` → 请求**根本没离开发起方**（实测：对端进程被 `kill -STOP`
    冻结时，gRPC 连 HTTP/2 的 SETTINGS 都收不到，请求压根没发出去）。重发是安全的。
- **两种失败形态不要混淆**：端口没人监听可能表现为 `DEADLINE_EXCEEDED`（连接一直挂着 ——
  Windows→WSL 的 NAT 对未监听端口不回 RST）也可能表现为 `UNAVAILABLE`（连接被拒）。
  要判断「是对端挂了还是链路慢」，看**同一批里其它对端是否成功**，再看**对端日志**。
- **对端重启后自动收敛**：接收方不落盘任何广播状态，它要做的只有「按库重读一遍」。
  实测 `kill -9` 对端 → 重启 → 下一次广播就是 `ok=1 unchanged`，不需要人工补数据。

**跨进程踢人（`kick_out_user`，RPC04 第一条链路）**：默认关闭，单服部署不用配。

- `kick_out_user *|all` = **这台服上的所有人**，只走本地、不扇出（与改造前一致）。
  要「让所有服的人都掉线」用 `reload_config kick`（广播链路）—— 两条命令各管一件事。
- `kick_out_user <userId0[,userId1...]> [提示文案]` = **按用户投递**：本地优先；本地没有就按玩家 id 自动推导
  目标进程（`userId` 的十进制前缀 = 原始区号 → 合服单元 → `ZoneUnit.NodeId` → `nodeconfig.PeerHostPort`），
  只问那一台；第一个回「踢到了」的就是目标。**不再需要手工维护「区 → 机器」的表**。
- 配置键三个（`-Dcom.zyd.game.peer.userCallConfigPath=<文件>`，可整份不配）：
  `peers`（可选，逗号分隔的 `host:port`，**只在解析不出位置时**按顺序问，作为兜底）、
  `deadlineMs`（缺省 2000，**每台**的超时）、`token`（可选；配了之后入站校验、出站携带）。
  只配 `token` = 只校验入站、不设兜底候选。**`zonePeers` 已删除**（旧的手工表；写了会报「不认识的键」）。
- **什么时候能跨进程**：本进程配了 nodeId（`-Dcom.zyd.game.nodeId`，归属判定本来就要它）**且**资源库
  `nodeconfig` 有节点行。两者任一缺失 = 只问本地（启动日志会说明是哪一条缺失），不会静默发网络请求。
  **目标节点就是本机时返回空列表**（本地优先已经试过，不再自己调自己）。
- 应答**逐用户**一行：`userId=… requestId=… kicked=… reason=… detail=…`，
  汇总行 `total=… kicked=… offline=… noRoute=… failed=…`；有 `noRoute` 或 `failed` 时结果码是 `17`。
  - `USER_OFFLINE` = 本地与所有候选都**明确**说「不在我这」（目标就是本机、或所有候选都回了不在线）；
  - `NO_ROUTE` = **路由解析失败**：`detail` 里带 `userId` / `originZoneId` / `unitId` / `nodeId`。
    两种成因：`ZoneUnit.NodeId` 没回填（0/未登记），或 `nodeconfig` 里没有该节点的 `PeerHostPort`。
    这是**补库**问题，重发不会变好；
  - `FAILED` = 至少一台**没给出结论**（连不上 / 超时 / 口令不对 / 对方仍在执行）。
    它**不是**「不在线」；重发是安全的（接收方按 `requestId` 去重，已定案的会重放原结论）。
- **`DUPLICATE` 只表示「对方还在执行、尚未定案」**：去重表现在记录的是**结论**，
  已完成的重试重放 `OK` / `USER_OFFLINE`。把它当成功会让「第一次其实没踢成」的重试报成功。
- **重发与核对**：接收方按 `requestId` 去重，重试必须复用同一个 id。GM 每次执行生成新 id
  （一批里**按用户派生**，否则第二个用户会被对端判成重复而不执行）。要核对「到底执行没有」，
  拿应答里的 `requestId` 去搜对端日志：有它 = 请求到了；没有 = 请求没发出去（或没到）。
- **口令**：不配 = 任何能连到互调端口的人都能踢人（与跨服互调同级别，内网信任）。
  生产多服**建议配**，两端一致；不匹配回 `REJECTED/BAD_TOKEN`（不是成功，也不是「对端坏了」）。

**客户端握手（热更第 3 步，cmd `90_1_0`）**：前两步（刷新缓存 / 让在线玩家退出）之后，客户端重连时
上报本地各族版本，服务端只下发不一致的族。协议定义在
`game-platform/proto/com/zyd/game/gameserver/module/activity/config_handshake.proto`，
**不进外部工程**（`90_*` 前缀在外部映射里为 0 条，属于本工程自留段）。

- **上行**：`ConfigHandshakeRequest{ entries[{family, version}] }` —— 一次报全部族；
  `version=0` 表示「我没有任何一版」。
- **下行**：`ConfigHandshakeResponse{ consistent[{family, version}], payloads[{family, version, entries[{key,value}]}], status }`。
- **四条比对规则**（少一条就会出现「客户端永远拿不到新内容」或「每次白拉一整族」）：
  1. 版本相同 → 进 `consistent`，**不下发内容、也不读库**（一致是常态，白读一次库就是每连接一次往返）；
  2. 版本不同 → 整族下发服务端当前版本（**整族，不做差量**：族还很小，差量会把「版本↔内容」变成补丁链）；
  3. 客户端报了、服务端没有这一族 → 下发 `version=0` 的空内容，让客户端**清掉本地缓存**
     （否则服务端删掉一族之后，客户端永远带着一份已经不存在的配置）；
  4. 客户端没报、服务端有 → **也下发**（新增一族时老客户端才收得到）。
- **版本号与内容必须同源**：下发用的是 `GameplayConfigCache.snapshot(family)` 的一次读取结果。
  先取版本再读内容是两次读取，中间正好发布就会把**新内容标成旧版本号** —— 客户端按版本号缓存，
  标错的表现是「它以为自己是最新的，永远不再拉」，而服务端日志一切正常。
- **`status` 是给人看的**：`families=N consistent=M payloads=K`；没配玩法配置库是 `disabled`，
  配置链还没起来是 `notInitialized`（两者都不下发，但含义不同，客户端不该把前者当后者）。
- **服务端挂载**：引擎的 `-Dcom.zyd.game.engine.protoDescSetPath` / `-Dcom.zyd.game.engine.protoMappingPath`
  都指向 `game-platform/proto` 根（两个池都递归扫 `.ds` / `.xml`，一次读到全部协议面；
  两个路径必须一次性交给同一次加载）。
- **mock 客户端**（验协议用，不依赖外部工程）：

```
java -cp <ops-toolkit 运行期 classpath> com.zyd.game.gameserver.ops.ConfigHandshakeClient \
     --host=127.0.0.1 --port=60431 \
     --ds=G:/c5001D_JDK21/game-platform/proto/com/zyd/game/gameserver/module/activity/ds/config_handshake.ds \
     --client=probe_reward=0
```

  第一次（`--client=probe_reward=0`）会收到整族内容；把回包里的版本号带上再连一次
  （`--client=probe_reward=9`）应当只回 `consistent`；再报一个**过时**版本（例如 `8`）应当整族下发当前版本 ——
  这三条分别对应「客户端什么都没有」「已是最新」「还停在旧版本」，最后一条才是热更真正的路径。
  报一个**服务端已经没有**的族（例如服务端删掉一族之后）会回 `version=0` + 空内容，客户端据此清本地缓存。
  探针侧对应 `--extra-proto=<game-platform/proto/com/zyd/game/gameserver/module/activity>` +
  `--handshake-ds=<.../config_handshake.ds>`，多个自有协议面用 `;` 分隔
  （例如再挂 `.../user/mail` 与 `.../user`）：
  `--extra-proto=<...>\module\activity;<...>\user\mail;<...>\user`。
  判据行是 `LAUNCHER_CONFIG_HANDSHAKE_FIRST` / `_SECOND` / `_THIRD`（没配玩法配置库时打 `_DISABLED`）。

**发一版玩法配置**（运维工具，不启动引擎；库连接同样用 `-Dcom.zyd.game.gameplayConfig.dbProperties`）：

```
java -Dcom.zyd.game.gameplayConfig.dbProperties=<文件> \
     com.zyd.game.gameserver.ops.GameplayConfigPublishProbe \
     --family=probe_reward --entries=reward.daily=120,reward.weekly=700 --operator=<谁>
```

它只写库（整族换版，内容与当前版本相同则不写、不涨版本号，打印 `PUBLISH_UNCHANGED`），
**不刷新任何进程内缓存** —— 发布之后要么等 30 秒周期，要么在目标服上敲 `reload_config broadcast`。
这个分工是有意的：发布是受控角色的动作，刷新是游戏服的动作。

**玩法配置库（`platform_config`）怎么启用**：放一份 properties 在仓库外，用
`-Dcom.zyd.game.gameplayConfig.dbProperties=<文件>` 指过去（**不设 = 不启用**，
`reload_config` 与 `config_version` 都会明确写 `disabled`）。键只有四个：
`url` / `user` / `password` 必填，`driver` 可选。表结构见 `db/schema/11-platform_config.schema.sql`。

**通用配置（`app_config`：ENV / BIZ 两类）怎么启用**：同一个库（`platform_config`），但**另一份 properties**、
另一个开关 —— 只关心其中一个的部署不该被迫配另一个：

```
# 仓库外的 app-config-db.properties（键名与玩法配置库一致，多一个必填的 env）
url=jdbc:mysql://127.0.0.1:3306/platform_config?permitMysqlScheme=true
user=<部署方提供的用户>
password=<部署方提供的口令>
env=prod
driver=org.mariadb.jdbc.Driver
```

```
java -Dcom.zyd.game.params.dbProperties=<文件> ...   # 不设 = 不启用
```

> `GameParamDb` 的系统属性名与 properties 键名**没有变**（仍是 `com.zyd.game.params.dbProperties`、
> `url`/`user`/`password`/`env`/`driver`），变的只是它读的表：`app_config` 的 `Scope='BIZ'`。
> 旧文档里说的 `config_param` / `config_override` 已退出。

- **`env` 必填**：`app_config` 的主键第一列是 `Env`，不配只能靠猜，而猜错的表现是
  「读到另一个环境的值」或「一个键都没有」；
- **配了就必须生效**：文件读不了、缺键、键名写错、驱动类不在 classpath —— 一律**启动期失败**
  并指名是哪个键/哪个类；
- 启动日志里 `params=N` 表示读到几个键，`params=disabled` 表示没启用；
- `reload_config` 的应答里有 `params[env=… keys=N rounds=… failures=…]`；
  刷新失败**保留上一版快照**（玩法不该因为一次库抖动就换行为），失败计数与原因都在状态里；
- 取值口径：**只有一层**，`app_config` 里那一行的值就是生效值（没有覆盖层）；
  **键不存在 → 用代码里的默认值**（所以不配参数时
  行为与加参数之前完全一致）；**键存在但类型不对 → 抛**（消息带 `表.键=实际值`），
  不静默退回默认值 —— 那会让「配了没生效」变成猜谜；
- 改值不用重启：等 30 秒周期，或在目标服上敲 `reload_config`。
- **ENV 的日志级别可热更**（2026-12-11）：`app_config` 里 `Scope='ENV'`、
  `GroupName`=logger 名（空 = 根）、`AppKey=log.level`、值为 `TRACE/DEBUG/INFO/WARN/ERROR/FATAL/OFF/ALL`。
  每次运营参数加载后应用到 log4j（`Configurator.setLevel`）。标了 `RestartRequired=1` 的行
  **不**热更（只记一条 WARN，重启后生效）；非法级别名**保留当前级别**并记 WARN，不会静默降级成 DEBUG。

**第一个真正被业务读的键（2026-11-29）：`item.flushIntervalMs`**

| 项 | 值 |
|---|---|
| 作用 | 物品的余额快照与追加日志多久落一次库；它同时是「进程崩溃最多丢多久的余额变更」 |
| 默认 | `1000`（毫秒）—— 与引入参数之前的行为一致 |
| 允许 | `200` ~ `10000`；越界**夹住**并记一条 WARN（不静默按越界值执行） |
| 生效方式 | 调度器固定 200ms 节拍，每轮读快照判断该不该刷 → 改值后最多等一次参数刷新，或 `reload_config` 立刻生效 |
| 怎么让 GM 能改 | 必须进 `gm.app-config.writable-keys`，例如 `GM_APP_CONFIG_WRITABLE_KEYS=BIZ/item.flushIntervalMs` |
| 值不是整数时 | **降级成默认值 + 一条 WARN**（同一个坏值只记一次），不抛 |
| 关服时 | 8 秒预算内**反复重试**排空；仍失败则落盘 `item-flush-spill.jsonl`，下次启动自动补写（补写成功才删文件） |
| 怎么查现在是多少 | `print_info` 的 `flush:` 行；`reload_config` 应答末尾的 `flush[…]`；间隔变化时会打一条 INFO |

刷库节奏是**通用抽象**（`misc.writebehind`）：新增模块只要实现 `FlushTarget`
（多少条待落库 / 怎么刷 / 怎么快照），节奏、失败告警、关服兜底、状态上报都是共享的。
每个模块的键都是 `<模块名>.flushIntervalMs`。

**为什么这里「坏值不抛」而别处抛**：这个读发生在周期任务里，抛出去会让这一轮刷库被跳过；
连续抛就是**永不刷库**（条目全留在内存里，内存涨、崩溃丢全部）。丢的是玩家资产，不是一条配置 ——
失败后果不对称，所以降级。这与 `GameParams` 的「类型不对就抛」不矛盾：那条口径针对一次性决策。

- **配了就必须生效**：文件读不了、缺键、键名拼错一律**启动期失败**并指名是哪个键 ——
  静默退回「不启用」会让运维以为玩法配置在热更，实际从来没读过。
- **版本缓存随 `reload_config` 一起刷**（同一个 30 秒周期、同一条命令）。玩法配置刷新失败
  **也算整体失败**，于是 `reload_config kick` 不会踢人 —— 否则玩家重连后拿到的还是旧玩法。
- **只缓存版本、不缓存内容**：版本是小表（每族一行），内容按需按版本号去库取；
  旧版本的行不会被删，所以读到的永远是那一版的完整内容。

- **`kick` 的顺序是「先刷新、再踢人」**，而且**刷新失败时不踢**（回 `17` 并说明原因）——
  反过来的话玩家重连进来时进程里还是旧配置，这次发布等于没生效，而运维只看到「命令成功、人也掉了」。
- **`kick` 不是默认行为**：30 秒的周期刷新走同一条缓存路径，若「刷新即踢人」，那就会每 30 秒把全服踢一次。
  踢人只能由人显式触发。
- **`kicked=N` 是「真的被这次命令关掉的会话数」**：已在关闭中的用户不重复计数；
  玩家客户端先收到一条踢下线通知（`0_A`），100ms 后才断链（`UserConst.KICK_OUT_DELAY_MS`），
  所以「回包成功」与「连接已断」之间有一个很短的间隔 —— 探针就是按这个等它关的。
- **被配置更新踢下线的人，用户对象不再复用**（与管理员踢人同一条）：对象里的状态是按旧配置派生的，
  放进离线缓存被下次登录复用，就会带着旧派生值上线。对照：区服关闭是受控关服、配置没变，所以刻意保留复用。

- **`reload_proto` 连发两次是安全的**（两次都应是 `handlers=N failures=0` 且 `N` 相同）——
  重载会把描述符池与映射池整体换掉，不会留下半装状态。
- **映射表指向不存在的消息时只告警不清理**：重载后 `CmdPbMessageHandler` 会做一致性自检，
  `dangling>0` 打一条 WARN（条数 + 前 5 条样例）。这条 WARN 的意思是「协议删了消息、映射没跟着改」，
  症状要等第一条该 cmd 的请求进来才出现（报 type not exist）—— 别去查「协议版本不对」。
- **明确不热的**：`msConfig.xml` / `msWorkspaceConfig.xml`（`AppConfig` 的消费者在启动期缓存了派生值，
  运行期换快照只会得到「一半生效」）、常量与枚举（`static final`，只能靠类重载，会让进程级单例失效）。
  改这两类**必须重启**。
- **周期刷新仍在**：两张配置表 30 秒、区服列表 60 秒。跨进程广播要**显式**触发
  （`reload_config broadcast`）—— 多开时其余服不会自己知道；没配广播就是各自等自己那一轮。

**怎么自测这条通道**：跑 `ops-toolkit` 的 `com.zyd.game.gameserver.ops.OwnEngineLoginProbe --flow=admin`
（参数与另两个探针一致：`--source-config-dir` / `--proto-root` / `--work-dir` / `--port` / `--zone`；
前两项可以写进工作目录的 `ops.properties`，模板见 `ops-toolkit/ops.properties.example`）。
它一次覆盖「回包 + 计数 + 未知命令回 `15` + 不支持的能力回 `17` + 两次 `reload_proto` + `reload_config` 轮数上涨」，
最后打一行 `OWN_ENGINE_LOGIN_OK`。
