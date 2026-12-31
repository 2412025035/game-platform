# 面向干净终态的改造收口清单与施工顺序

> 日期：2026-12-28。
> 状态：**📐 设计定稿（待评审）**：本报告是后续所有「达成最终目的」类改造的完整性守门口径；评审确认后按 §3 线性施工。
> 目的：把未实施设计中的兼容垫片、回退开关与残留旧路径一次性清理干净，给出可执行顺序、闸门与反兼容守卫。
> 规则入口：`docs/rules.md`。
> 施工队列：`docs/plans/plan-active.md`。
> 正面样板：`archive/plans/done/room-refactor-plan-2026-12-27.md`（P1–P6 已验收：无兼容垫片、一次性切换）。

> 用户要求：「对于达成最终目的的改造，我希望是完整的，不为了兼容旧代码而牺牲准确性，可读性，和性能」。
> 本文的所有条目按此口径裁决；各设计文档中的历史快照不修改，但**不得作为实现依据**。

## 1. 第一性原理与硬约束

### 1.1 什么是「完整改造」

一次改造只有在**目标语义成为唯一语义**时才算完成。验收必须同时满足六条，逐条可判、无主观裁量：

| # | 判据 | 禁止的反例（当前仓库中的实例） |
|---|---|---|
| 1 | **无双代码**：同一职责只有一条实现路径、一个权威来源 | 静态 `ZoneUnit.NodeId` 目录 + 动态路由快照长期双读；静态节点表与控制面快照并跑；GM 文件 `releases.json` + 控制面 `release_state` 双持久化 |
| 2 | **无旧语义回落**：缺数据、超时、异常一律 fail-closed 或明确错误，不静默退回旧行为 | 快照失效回落静态 `peer`；`PlacementRuntime.decisionOf` 的 `UNKNOWN→放行`；表不存在即当静态模式；`tryEncode` 吞异常返回 `null` |
| 3 | **无「为旧调用方保留」的旧构造器、旧字段、旧标志、旧入口** | `ZoneRoute` 保留旧 3 参构造；`real-db-tests` profile；`USE_DEFAULT_PEER = null` 与 `unavailable = ""` 双哨兵；`linkMode` 恒 `A` 占位 |
| 4 | **无隐式默认与真值兜底**：身份、操作者、房型、路由、权限必须由可信源显式给出 | `PlacementControlController` 从 body / `X-Operator` 取 `operator`；无 `roomType` 回落 `"doudizhu"`（已删，作为范式）；无 `releaseGroup` 就不输出组标签 |
| 5 | **准确性 > 便利性**：宁可拒绝、告警、启动失败，不吞错、不猜测 | 「控制面只绑回环所以不需要鉴权」；策略读取失败按 `AUTO` 默认扩大动作；`PrometheusServerReleaseMetricsFetcher` 异常降级空列表掩盖监控断流 |
| 6 | **可读性与无隐藏性能税**：单一事实源，热路径不做多余解码、双写、兼容分支 | `RiskSnapshot` v1/v2 双文本双写；每次匹配签发无人消费的票据并写 Redis；为「可能还有旧调用方」保留永久分支 |

### 1.2 允许的迁移机制（仅三种，均带终点）

「不做兼容垫片」不等于不考虑上线时序。以下三种是**工程机制**，不是「永久兼容」的借口：

| 机制 | 适用条件 | 强制终点与证据 |
|---|---|---|
| **A. 耦合组件原子部署** | 协议/字段/类名/配置模板/调用方能同版本切换（如房间改造的 purpose、语义化 RPC） | 两端同版本上线，旧版本在服务端明确拒绝；不留双读、双启、开关；`rg` 旧符号清零 |
| **B. 限时兼容窗口 + 删除工单** | 无法原子切换的外部调用方（已发布客户端、第三方集成） | 窗口 ≤ 1 个发布周期；文档写明「谁在何时清零 + 删除提交号」；到期执行删除并跑守卫；**禁止把窗口写成永久配置或默认分支** |
| **C. 外部线/数据迁移的双侧版本契约** | protobuf 字段号、DB schema、Redis 键空间、客户端快照格式（不按账号灰度） | 严格「接收端先全量 → 发送端切换 → 旧发送端清零 → 删除兼容分支」；每步有全量上线证据；字段号与 cmd 发布后永不复用 |

**禁止**：「保留开关以防万一」「默认走旧路径」「兼容旧调用方永久双启」「把删除列进待办但从不清零」。

### 1.3 正面样板与本文档定位

- `archive/plans/done/room-refactor-plan-2026-12-27.md` 是终态口径：`RoomUnit`/`MatchUnit`、`GamePlugins`、`room.leave/ready/nextRound/gameCommand` 带 `leaseEpoch`，`games/doudizhu` 并入 `games/doudizhu-room`，`room.command` 与 `ddz-*` purpose 一次性删除，5 套构造器收敛为 1 生产 + 1 测试工厂。
- 本文把同一标准应用到**尚未实施的设计**与**残留技术债**；**不修改各设计文档正文**，实施时以本文清理项作为评审与验收附加条款，完成后按 `docs/rules.md` §4 收口并在设计文档头部登记口径同步。

## 2. 对现有未实施设计的逐项清理清单

> 每项给出：当前设计精确出处、必须移除的兼容项、干净终态、准确/可读/性能理由、确需迁移时的机制。
> 「当前设计出处」均指现行文档段落，不含 `archive/history/` 历史记录。

### 2.1 M2 动态路由快照

- **当前设计**：`archive/plans/done/m2-dynamic-route-snapshot-design-2026-12-24.md` §3「动态模式判定」、§4.1、§4.2、§5「回滚」、§6、§8；`docs/plans/todo/process-group-canary-design-2026-12-24.md` §7 M1/M2 行；`loginserver/src/main/java/com/zyd/game/loginserver/zone/ZoneRoute.java`。
- **移除的兼容项**：
  1. 「无快照或显式停用 → 完全退回静态目录」「紧急停用动态覆盖层 → 100% 退回 M0/M1 静态行为」；
  2. `ZoneRoute` 保留旧 3 参构造、`STATIC_GROUP = "static"`、缺字段=静态模式；
  3. `USE_DEFAULT_PEER = null` 与 `unavailable = ""` 双哨兵；
  4. `ControlPlaneRouteStore.load()` 表不存在 / 无行 → 空快照即静态模式；
  5. `ResourceZoneLoader` 静态目录与动态覆盖层长期双源；
  6. `minClientAsset` 空门槛放行与「A0–A6 未落地前不启用」条件分支。
- **干净终态**：
  - 控制面 `control_plane_unit_route` 与 `game_unit_lease` **同事务**签发唯一权威快照；`ownerEpoch/state/HELD` 与 `releaseGroup/peerHostPort/minClientAsset/minClientVersion/routeVersion/ttlMs` 一份契约。
  - `ZoneRoute` 全字段替换，**更新全部调用点**（`ResourceZoneLoader`、`ResourceZoneDirectory`、`MergeRouteIndex`、`LoginController`、`ZoneDirectoryView` 及测试）；删除旧构造与双哨兵，不可用统一为显式不可用对象或 `Optional`。
  - 启动期断言：表存在、快照就绪且 `routeVersion > 0`，否则**启动失败**；不存在「静态模式」。
  - TTL 超期 / `state != ACTIVE` / `HELD` 一律 fail-closed，`allRoutesHavePeers()` 可见；回滚 = 控制面把归属与门槛指回旧组并 `routeVersion+1`，**不切回静态目录**。
  - 启用 `minClientAsset` 与部署侧引导层 `Cache-Control: no-cache`；`HELD` 作为快照一等字段供登录网关快速拒绝（与 R1 共用定义）。
- **理由**：双源路由在合服与切主时必然出现 `/zones` 与 `/choose` 指向不同进程组；`null`/`""` 双哨兵混淆「未配置」与「明确不可用」；静态回落把控制面故障伪装成正常选服，是双主与混桌的源头。删掉双源后选路只有一个判定分支，热路径少一次目录合并。
- **迁移**：**A（原子部署）**——控制面 DDL + loginserver 全量调用点同版本上线；**C（对外契约）**——`/login/zones` 仅允许追加字段（旧客户端忽略未知字段），`/login/choose` 门槛同版本生效。

### 2.2 M3 控制面鉴权与统一编排

- **当前设计**：`docs/plans/todo/m3-unified-orchestration-design-2026-12-24.md` §4.4、§5「兼容约束」、§9.1、§9.3、§10.1、§10.4；`control-plane/src/main/java/com/zyd/game/controlplane/PlacementControlController.java` 类注释与 `operator()`；`archive/plans/done/m1-control-plane-drain-design-2026-12-24.md` §4.1。
- **移除的兼容项**：
  1. `PlacementControlController` 无认证，`operator` 取自 body `operator` 或 `X-Operator` 头；
  2. `MetricsConfig.releaseGroup` 空串 = 不输出标签的「旧 series 不变」兼容分支；
  3. `PrometheusServerReleaseMetricsFetcher` 异常/超时降级空列表、缺失标签归 `unknown`；
  4. GM `FileReleaseStore`（`releases.json` / `release-audit.jsonl`）与控制面 `release_state` / `release_audit` 双持久化；
  5. §5「只增列/双写兼容」「cmd 双版本接收端」「Redis 键双读」被写为目标共存态；
  6. `rollbackActions` 中 `executable=false` 占位与 `release_group` 运行时可切换预设；
  7. `ReloadBroadcast` 按 `nodeconfig` 全表广播 `reload_config`；
  8. M1 数据面 `PlacementSnapshot.dynamicMode()` / `PlacementRuntime.decisionOf` / `LeaseAwarePlacementSource` 的「表不存在或零行 = 静态口径 `UNKNOWN→放行`，可独立回滚到 M0」分支，以及 `UserItemWriteGate` / `LoginPlacementGate` 对 `UNKNOWN` 的放行语义。
- **干净终态**：
  - 控制面与 GM 发布接口统一认证（`GM_OPERATOR` 写 / `GM_VIEWER` 读），`operator` **只来自认证主体**，删除所有请求体/header `operator` 字段。
  - 所有写操作经**同一审批策略**（`confirm + reason + audit`），覆盖 `force-handoff`、`FORCE_HANDOFF` 与 `system:auto-failover`；删除 M1/R1 各自的审批分支。
  - 状态机与审计**只落控制面库表**，删除 `FileReleaseStore`；`startCanary/step/promote/rollback` 自动驱动 M1 `begin-drain → FLUSHED → complete-handoff(epoch+1)` 与 `JdbcShardLeaseStore` 的 `MIGRATING → reportFlushed(digest) → ACTIVE`。
  - `release_group` 必填且进程启动固定，缺失即启动失败；抓取侧标签为唯一口径，补 P99 直方图桶；指标抓取失败显式报错/告警，不返回空列表。
  - 一键回滚直调控制面编排并验证 `epoch+1` 与快照生效；`ReloadBroadcast` 按 `release_group` 过滤。
  - 删除 `PlacementSnapshot.dynamicMode` 与既有静态 `StaticPlacementSource` 路径：归属与租约缺行/过期/`UNKNOWN` 在写闸、登录闸、`PlacementRuntime.decisionOf` 一律返回 `NOT_OWNER`（fail-closed），不再有「可回滚到 M0 语义」的放行分支。
- **理由**：body 自报 `operator` 让审计可伪造；空组标签把无标签流量混进默认组，按组熔断失效；文件+库表双持久化在重启后可能状态分叉；看板空列表降级掩盖监控断流；静态 `UNKNOWN→放行` 让旧主在控制面缺行时重新接受写与登录，是双主与脏数据的直接入口。
- **迁移**：**A（原子）**——鉴权、审批、状态机入库与编排同版本；**B（限时）**——新旧进程组并存窗口 ≤ 1 个发布周期，附删除工单，窗口关闭后清零所有双读/双写/默认分支。

### 2.3 故障恢复 R1–R5

- **当前设计**：`docs/plans/todo/failure-recovery-mode-design-2026-12-27.md` §2.2、§3.1、§4.3、§6.1、§8.1、§9 第 3/7 条。
- **移除的兼容项**：
  1. 方案 B `process-recovery-agent`「保留接口协议，以后需要时再补实现」的空壳；
  2. 策略读取失败使用最近缓存 / `GLOBAL` 启动默认（默认含 `AUTO_FAILOVER`）扩大自动动作；
  3. `cross_node_registry.Status.HELD` 与数据面另造 `HELD` 标记形成两份状态；
  4. R1「AUTO 行为与现网一致（回归零差异）」隐含的 `LeaseWatchdog` 自驱切主与 `RecoveryController` 并跑；
  5. §9 第 7 条「等 M3 审批流成熟后再把 `force` 系与 `HOLD` 接入审批」的延后；
  6. `exitFastFailover` 作为常驻可切换开关的语义（G1–G8 未过即应保持关闭，不做后门）。
- **干净终态**：
  - `HELD` / `RECOVERING` / `QUARANTINED` 只在控制面策略与 M2 路由快照定义一次；登录、网关、游戏服、跨服读同一快照，命中 `HELD` 直接快速拒绝 `SERVICE_HELD`，不改租约归属。
  - 策略读取失败 **fail-closed（不扩大自动动作）**；`HOLD` sticky，不因进程/看门狗重启或缓存过期自动解除。
  - 切主/回切决策收拢到 `RecoveryController`，`LeaseWatchdog` 只上报过期事件，删除节点自驱切主；`force` 系与 `HOLD` 从 R1 起即走 M3 同一审批策略与审计。
  - 进程恢复以方案 A（systemd / k8s / Windows 服务模板）为唯一路径，删除方案 B 空协议；重启进 `RECOVERING` 先对账再服务，旧 `Generation` 一律拒绝。
  - `exitFastFailover` 默认关，仅在 G1–G8 全通过后按资源范围灰度启用；出现 `dual_active_detect` / `stale_epoch_write_accepted` 立即回退标准路径并告警。
- **理由**：两份 `HELD` 状态必然出现「控制面已冻结、网关仍放行」；看门狗与控制器并跑是双主来源；策略读失败默认 AUTO 在分区中放大误切；空协议只增加维护面。
- **迁移**：**A（原子）**——`HELD` 契约随 M2 上线，R1 同步落 M3 审批与节点状态；无 B（控制面与数据面同版本）。

### 2.4 S3 协议演进门禁

- **当前设计**：`archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md` §1「非目标」、§3、§4.1、§6.2、§7；`tools/proto-gen/src/main/java/com/zyd/game/tools/protogen/ProtoValidator.java`。
- **移除的兼容项**：
  1. 「不改 `.proto` 线格式、不改任何现有字段号或 cmd」与已完成的房间破坏性 RPC 变更直接冲突；
  2. 把「阶段一接收端双版本 / 阶段三清理」当作可无限期停留的常态；
  3. 「以当前已发布版本一次性生成基线，不追溯历史」若生成在破坏性变更之后，会把不兼容固化成合法基线；
  4. 安全封堵/故障修复的「显式审批应急通道」绕过门禁。
- **干净终态**：
  - 基线 `proto/baseline/field-numbers.txt` **在房间破坏性变更之后**以唯一现行版本一次性生成；`ProtoValidator.validateBaseline` + 号段表登记校验 + CI `--check` + 网页 `/api/check` 共用同一校验入口。
  - 禁止删除/改号/改类型/复用已发布号；只追加是唯一合法演进；号段表未登记即拒绝。
  - 三步切换每一步都有全量上线证据和**删除截止提交**；未定删除截止时禁止进入阶段一；应急通道只缩短发布节奏，不跳过基线校验。
- **理由**：门禁若建在旧基线上会立刻与现行语义化 RPC 冲突，逼出「临时禁用门禁」；把双版本接收端当常态会让编解码器永久膨胀，且每次请求多一次兼容分支。
- **迁移**：**C（双侧契约）**仅用于对外客户端协议；内部 RPC 与 purpose 走 **A（原子切换）**，不引入内部双版本接收端。

### 2.5 游戏内灰度 / 进程组总纲 / 范围表

- **当前设计**：`docs/plans/todo/in-game-canary-layering-design-2026-12-24.md` §2.1、§2.3、§3、§5；`docs/plans/todo/canary-release-master-plan-2026-12-24.md` §4、§5、§8.1、§8.3；`docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` §2.3 C1、§3.2、§5 S4；`docs/plans/todo/process-group-canary-design-2026-12-24.md` §7。
- **移除的兼容项**：
  1. `platform.zone` 层「暂沿用 `CanaryRouter.bucketOf` 以不破坏已上线分组」；
  2. 「默认全部落在 `default` 切片」「不配置新层 = 现有行为完全不变」；
  3. `RULE_POOL` 的 `prerequisite=CONTROL_PLANE_M2` 与「C1 备选」「G5 等 M2 解锁」并存；
  4. 总纲 §8.3「把静态 `ZoneUnit.NodeId` 作为控制面初始快照」「M1–M3 每一阶段可独立回退」「切回静态目录源」；
  5. C1 匹配池加 group、`MatchIntent`/`MatchJoinRequest` 加 `canaryGroup`/`ruleVersion`、`match:<roomType>:<group>:<bucket>` 与 S4；
  6. 分层结果「决策面不可用时沿用旧快照，不放行也不崩」的宽松兜底。
- **干净终态**：
  - 唯一分流计算：各层独立 salt + 切片登记表，`platform.zone` 纳入同一 `LayerRouter`，删除 `CanaryRouter.bucketOf` 独立算法；未登记切片/未配置层按明确错误拒绝生效，无隐式 `default` 兜底。
  - `RULE_POOL` **只走控制面进程组 × 区服单元**；删除 C1/S4，匹配键维持 `match:<scope>:<roomType>:<bucket>` 现行契约，不引入账号级玩法分池。
  - M2 一次性导入初始归属后**删除静态目录源**；M2 之后归属权威只有控制面。切片与归属决策不可用时 fail-closed，不沿用过期切片放行新流量，与 M2 快照 TTL 同口径。
- **理由**：两条分桶算法会让同一账号在 `/zones` 与游戏内层得到矛盾结果；C1 会在现行匹配契约外再造 group 键空间，与已收口的 `MatchUnit` 语义分叉；静态初始快照+可回退会长期维持三处权威，违反 M2 唯一权威。
- **迁移**：**A（原子）**——`LayerRouter` 替换 `CanaryRouter`、M2 切换同步导入初始归属并停用静态源；C1/S4 直接删除，不实施。

### 2.6 外部集成测试配置治理

- **当前设计**：`archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md` 顶部「口径变更」、§实施原则 2/6、§工作项 6；根 POM 与 `gm`/`misc`/`mainserver`/`server-rpc`/`crossserver`/`loginserver` 的 Surefire 与测试夹具。
- **移除的兼容项**：
  1. `real-db-tests` profile「保留为兼容入口」；
  2. 把 `-Dplatform.db.properties` / `-Dgm.db.properties` / `-Dwarzone.db.properties` / `-Dplatform.redis.endpoint` / `-Dtest.redis.host` 当作启用真库/真 Redis 的开关；
  3. 夹具中「缺配置/缺驱动就 `Assume` 跳过」的残留分支与仍写 `-Preal-db-tests` 的注释；
  4. Redis 真集成用例因未配置而可跳过的默认行为。
- **干净终态**：默认 `mvn test` 连本机真库与真 Redis；缺配置/缺驱动/连库失败即红；配置来源收敛为单一默认文件，覆盖参数仅用于 CI 指向外部目标而非「启用开关」；写入统一 `platform_test_*` 隔离库，自动建表，清理失败即红；根目录全量 `mvn test` + 三服真多进程 P1/P2 作为 M2/M3 硬前置基线。
- **理由**：双入口让「为何本地跳过」难以归因；profile 与 `-D` 混用容易出现「以为跑真库其实跑替身」；删掉开关后测试语义只有一种，回归成本反而下降。
- **迁移**：**A（原子）**——一次删除 profile 与所有旧注释/回退分支；真库/真 Redis 由本机或容器基线提供，不再用 skip 掩盖缺失。

### 2.7 跨服匹配 A5-L 残留

- **当前设计**：`docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` §12.1、§12.5 与 `archive/module-docs/crossserver/cross-server-matchmaking-audit-and-plans-2026-12.md` §11.1；`archive/plans/done/room-refactor-plan-2026-12-27.md` §5、§7。
- **移除的兼容项**：
  1. `room.enterByTicket`（`RoomTicketEnterRequest/Reply/Codec`）与 `Binding.ticketNonce`：签发后**不下发客户端**，nonce 从未送达消费端，是纯死路径；
  2. `MatchResultNotify.linkMode` 字段（恒为 `A`）与路径 B 票据契约占位；
  3. `RoomTicket` / `RoomTicketStore` / `RoomTicketRedis` / `RoomTicketKeys` 与 `openIfConfigured()` 缺配置返回 `null` → `TICKET_UNAVAILABLE` 的永久旁路；
  4. `ticket.redis.*` 配置与 `CrossServerHostConfig` 对 `matchQueue.redis.*` 的回落。
- **干净终态**：路径 A（`2_1 → room.enter{leaseEpoch}`）为唯一进房入口；删除上述票据链路、配置与测试，删除 `linkMode` 字段并升协议版本（两端同版本）；路径 B 若未来要做，作为独立网关项目重新设计票据签名与鉴权，**不复用当前无签名、不下发的票据**。
- **理由**：死路径每次匹配都写 Redis、多一次 RPC 与异常分支，是纯性能税；未签名且不下发的票据无法被真实消费验证，只制造安全错觉；删后房间入口只剩一条 `leaseEpoch` 代次校验链。
- **迁移**：**A（原子）**——按 S3 冻结字段号后一次性删除并升版本；不保留 `linkMode` 占位。

### 2.8 风控统一入口残留

- **当前设计**：`docs/plans/todo/risk-unified-entry-plan-2026-12-17.md` §3 D5/D28、§5 P2、§5 P3、§5 P4。
- **移除的兼容项**：
  1. `RiskSnapshot` v1/v2 双文本（无 `entity=` 行输出 v1、解码同时接受 v1/v2、玩家维度双写 `level=` 行）；
  2. `account` 行上的渠道字段「只作展示/兼容，不做鉴权」；
  3. P4「Redis 故障放行」与 D6「登录/实名入口降级为更严格本地额度」并存的宽松语义。
- **干净终态**：`RiskSnapshot` 唯一 v2 文本编码（含 `entity=` 行），删除 v1 解码与 `level=` 双写；账号-渠道唯一权威 `account2channel`，删除 `account` 行兼容列及其读取点；快照读取按组 fail-closed 或显式降级到更严格本地额度，登录/实名入口不放行无验证新会话。
- **理由**：双文本让决策面与执行面对同一账号得出不同档位，且每次发布多一次编码/解码与双写；兼容列长期留下「哪个渠道是权威」的歧义，鉴权边界无法证明。
- **迁移**：**C（双侧契约→单侧）**——一次全量刷新 `risk:snapshot:{group}` 为 v2 后删 v1 解码与双写；DB 列按「扩展→迁移→收缩」限时删除并附删除工单。

### 2.9 `platform-refactor-plan-10-rpc.md` 冲突条款

- **当前设计**：`docs/plans/todo/platform-refactor-plan-10-rpc.md` §10.2 第 57 行、§10.3 第 66–68 行；冻结守卫历史记录见 `archive/module-docs/platform-refactor/10-rpc-history-2026-11.md` §10.7.1。
- **移除的兼容项**：「删除字段保留编号/名称」作为通用字段演进规则，与 S3「已发布字段号不得删除/复用」冲突；「一期复用现有目录/配置来源做适配」若延续为生产地址回退；仅在请求里加 `epoch` 而不校验的做法（文档已列为反例，需补落地守卫）。
- **干净终态**：删除 §10.2 该句，统一指向 `archive/plans/done/s3-protocol-evolution-gate-design-2026-12-25.md` 的「字段号冻结、只追加、永不复用」；生产节点地址发现只有控制面快照一条来源，静态节点表仅存在于测试夹具；所有携带 `ownerEpoch` 的 RPC 入口在状态修改边界强制校验（与房间改造 `leaseEpoch` 同口径）并加静态守卫。
- **理由**：两条相互冲突的字段规则会让生成器与评审各执一词；「保留编号但删字段」仍会让旧端解出默认值，准确性无法保证。
- **迁移**：**A（口径同步）**——随 S3 落地一次性修改条款，不新增任何兼容实现。

## 3. 施工顺序与依赖

**线性链，无「先起」、无并行跳序**；每一步是下一步的硬前置，闸门未过不得进入下一项。

### 步骤 0：外部测试基线

- **内容**：复跑根目录 `mvn -B test`（默认真库），删除 `real-db-tests` profile、`-D` 兼容入口与夹具旧分支；完成三服真多进程 P1/P2 联调。
- **准入闸门**：本机真库与真 Redis 可用，`:3306` / Redis 端口可达且配置就绪。
- **完成闸门**：全量 0 失败、逐类跳过均落在 `scripts/verification-baseline.json` 白名单、隔离库可重复执行；三服联调同一 `roomId`/路由、三端完成一局、切主 Fence、重连恢复，只搭一次环境、只记一份证据。

### 步骤 1：S3 基线冻结（在破坏性变更之后）

- **内容**：生成 `proto/baseline/field-numbers.txt`；接 `ProtoValidator.validateBaseline`、号段表登记、CI `--check` 与 `/api/check`；同步收口 `-10-rpc.md` §10.2；同批清理 `enterByTicket`/`linkMode` 与 `RiskSnapshot` v1（涉及字段/线格式的一次性变更并升版本）。
- **准入闸门**：步骤 0 绿；房间改造的破坏性协议变更已全量上线，当前 `.proto` 为唯一现行版本。
- **完成闸门**：删/改号/改类型/复用在命令行与网页均被拒，只追加通过；`rg` 无 `enterByTicket`/`linkMode`/`RiskSnapshot` v1 解码分支；CI 门禁与既有契约测试共同执行全绿。

### 步骤 2：M2 终态动态快照

- **内容**：`control_plane_unit_route` 与 `game_unit_lease` 同事务签发；`ZoneRoute` 全字段替换并更新全部调用点；启动期动态模式就绪断言；`HELD`/`state`/`ttlMs` 单契约与 fail-closed；`/zones` 展示 + `/choose` 403 硬拦；启用 `minClientAsset` 与部署侧引导层 `no-cache`；一次性导入初始归属后删除静态目录源。
- **准入闸门**：S3 门禁绿，后续不再改字段号，允许动态路由契约一次定型。
- **完成闸门**：静态回落分支清零；快照超 TTL / `HELD` / `state != ACTIVE` 不回落；合服老区号与新组一致；低于门槛的客户端 403 并写审计；控制面写路由失败时租约整事务回滚；`control_plane_unit_route` 存在且 `routeVersion > 0` 才能启动。

### 步骤 3：M3 控制面鉴权 + 单一审批 + 统一编排

- **内容**：控制面认证与 `operator` 主体收口；`force`/`HOLD`/`system:auto-failover` 走同一审批策略；状态机与审计入库、删除 `FileReleaseStore`；自动驱动 M1 排空与 `JdbcShardLeaseStore` digest 交接；§4.3 自动熔断；GM 面板一键回滚可执行；P99 直方图桶；`release_group` 必填；`reload_config` 按组广播隔离。
- **准入闸门**：M2 唯一快照就绪，回滚有权威路由可指。
- **完成闸门**：匿名 401、只读 403、`operator` 不可伪造；`STEP`/`PROMOTE` 过回滚就绪闸门；一键回滚真正触发 `epoch+1` 与新快照；按组指标与一次自动熔断演练通过；`release_group` 缺失启动失败。

### 步骤 4：R1–R5 故障恢复

- **内容**：R1 策略底座 + `HELD` 快速拒绝（复用 M2 快照与 M3 审批）→ R2 UNIT 自动接管（收拢 `LeaseWatchdog`）→ R3 进程恢复（方案 A 模板，删方案 B 空协议）→ R4 自动回切 → R5 观测与混沌、G1–G8 门槛核对。
- **准入闸门**：M3 鉴权、审批与编排就绪；真库/真 Redis 三服环境可复现。
- **完成闸门**：`HOLD` 下杀节点不切不重启、网关/登录立即 `SERVICE_HELD`；策略读失败不扩大动作；`QUARANTINED`、回切冷却、模块排空语义通过；`dual_active_detect` 与 `stale_epoch_write_accepted` 恒 0。

### 步骤 5：G0–G5 游戏内分层

- **内容**：`LayerRouter` 替换 `CanaryRouter`；G0–G4 分层正交、切片登记、参数/入口/按层观测；G5 `RULE_POOL` 只指向 M2 控制面进程组，删除 C1/S4。
- **准入闸门**：M2 就绪断言通过且 M3 一键回滚可执行。
- **完成闸门**：同层互斥、跨层正交；无 `default` 隐式兜底；`RULE_POOL` 两组永不混桌；切片/归属决策不可用时 fail-closed。

> **与 `docs/plans/plan-active.md` 的口径差异**：本链把 S3 放在步骤 0 之后、M2 之前（S3 是后续所有协议变更的守门），并把 M3 鉴权/审批明确为 R1 的前置；实施时以本文顺序为准，并同步更新 `plan-active.md` 的依赖描述。

## 4. 验证与反兼容守卫

### 4.1 静态守卫（每次 PR 必跑，命中即红）

| 守卫对象 | 检查命令（仓库根执行） | 期望结果 |
|---|---|---|
| 房间旧协议/purpose | `rg -n "room\.command|RoomCommandRequest|METHOD_COMMAND|ddz-room|ddz-match|DdzRoomUnit|DdzMatchUnit|DEFAULT_ROOM_TYPE" --glob '!archive/history/**' --glob '!docs/plans/**'` | 0 命中 |
| M2 / M1 静态回落与旧 `ZoneRoute` | `rg -n "STATIC_GROUP|USE_DEFAULT_PEER|staticMode|StaticPlacementSource|fallback.*static|new ZoneRoute\([^,]+,[^,]+,[^,]+\)" loginserver control-plane mainserver/src/main/java/com/zyd/game/gameserver/zone/placement` | 0 命中 |
| 无认证 / 自报操作者 | `rg -n "X-Operator|headerOperator|body\.operator" control-plane` | 0 命中 |
| `HELD` 单一来源 | `rg -n "HELD|SERVICE_HELD" control-plane loginserver mainserver crossserver` | 仅读同一快照契约与指标/审计，无第二份状态定义 |
| 测试旧开关与未登记的静默跳过 | `rg -n "real-db-tests" --glob '*.java' --glob 'pom.xml'`；默认全量回归由 `node scripts/run-mvn-quiet.mjs test` 逐类核对 `scripts/verification-baseline.json` 的 `skipAllowlist`；`Assume\.assume` 对照三类重型验收用例 | 0 命中 `real-db-tests`；`Assume.assume` 仅用于平台/工具/可选外部依赖条件守卫，默认全量实际跳过须与 `skipAllowlist` 逐类一致（未登记或数量变化即红）；重型验收三类（`CrossMatchLoadTest` / `CrossServerNodeChaosTest` / `ThreeGameServerMatchE2ETest`）0 命中 |
| 死票据与 `linkMode` | `rg -n "enterByTicket|RoomTicketStore|ticketNonce|linkMode" --glob '*.java' --glob '*.proto'` | 0 命中 |
| 风控 v1 与渠道兼容列 | `rg -n "entity=|level=|account2channel" risk gm mainserver loginserver` | 仅 v2 编码与 `account2channel` 权威读写 |
| C1 匹配池 group | `rg -n "canaryGroup|ruleVersion|RULE_POOL" misc/src/main/java/com/zyd/game/misc/match server-rpc/src/main/java/com/zyd/game/rpc/match crossserver/src/main/java/com/zyd/game/crossserver/match` | 0 命中 |
| 协议门禁 | `java -cp ... ProtoGenMain --platform-root=. --check` | 退出码 0 |

### 4.2 测试闸门（真实依赖，禁止替身假绿）

1. **fail-closed**：快照表/行缺失、TTL 超期、`state != ACTIVE`、`HELD` → `/choose` 403 或 `SERVICE_HELD`，不回落默认 peer；策略读取失败不扩大自动动作；切片/归属决策不可用不放行新流量。
2. **stale epoch**：旧 `leaseEpoch`/`ownerEpoch` 在入口与提交边界均被拒（`NOT_OWNER`），切主后旧主零写、零推送；`dual_active_detect` / `stale_epoch_write_accepted` 恒 0。
3. **auth**：控制面与 GM 发布接口匿名 401、只读 403；`operator` 不可由请求体/header 伪造；`force`/`HOLD` 审批与审计完整。
4. **rollback executable**：一键回滚真正驱动 `epoch+1` + 新路由快照 + 按组指标回落，不是 `executable=false` 占位；`STEP`/`PROMOTE` 不得绕过回滚就绪校验。
5. **real DB / Redis**：根目录 `node scripts/run-mvn-quiet.mjs test` 默认连本机真库，跳过必须逐类落在 `scripts/verification-baseline.json` 白名单（未登记或数量变化即红），写入只落 `platform_test_*`、清理失败即红；三服真多进程 P1/P2 与 R5 混沌矩阵等重型验收不随默认全量执行，用显式 `-Dtest` 命令 + 真 Redis 参数运行，缺参数即失败。
6. **同事务一致性**：`control_plane_unit_route` 与 `game_unit_lease` 注入失败时整事务回滚，不出现「路由已切、归属未切」。
7. **组隔离**：多组 `reload_config` 不串组；`release_group` 缺失或非法值启动期失败；按组指标无 `unknown` 兜底桶掩盖未打标实例。

### 4.3 验收证据格式

每步收口在 `archive/reports/` 新增或更新一份证据，必须包含：

- 日期、commit/版本、执行环境与真实依赖版本（MySQL / Redis / JDK）；
- 命令原样可复现（含默认真库执行方式，不依赖已删除的 profile）；
- 测试计数（总数 / 失败 / 跳过及每条跳过原因，禁止无理由跳过）；
- §4.1 静态守卫逐条结果与命中数；
- 故障注入输入/预期/实际（`HOLD`、TTL 超期、stale epoch、auth、rollback、同事务失败）；
- 日志、指标或截图产物路径。

无完整证据不标完成；按 `docs/rules.md` §4 移动文档、搬动 `plan-active.md` / `plan-done.md` 对应行并跑 `node scripts/check-doc-links.mjs`。

## 5. 对 `docs/plans/plan-active.md` 的同步要求

本任务**只同步 `docs/plans/plan-active.md`**，不改动其他任何文件：

1. 在「二、▶️ 设计定稿待实施（Ready，按依赖顺序）」**首位新增一行（顺序 `1 / P1`）**：
   - 文档：`docs/plans/todo/clean-final-state-refactor-2026-12-28.md`；
   - 状态：`📐 设计定稿（待评审）`；
   - 下一步 / 验收判据：按 §3 线性链执行「外部测试基线 → S3 → M2 → M3 → R1..R5 → G0..G5」，以 §4 反兼容守卫与证据格式收口；
   - 最近活动：`2026-12-28`；
   - 原 1–7 行序号顺延为 2–8，内容不变。
2. 将「施工总原则」第 **1** 条补入本文件作为**完整性守门**：后续所有以终态为目标的改造均按 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §1 判据执行，禁止保留旧路径、双代码、旧构造器/标志与静默回退；限时兼容窗口必须附删除工单并清零。
3. 不修改 `plan-active.md` 的其他行、其他索引或任何设计正文；本文件评审确认后再按各阶段进度逐行同步状态与「最后核对」。
