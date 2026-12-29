# game-platform 改造任务书

编写日期：2026-10-28；本次修订：2026-11-24（补充 §13 自有 GM 与用户物品边界规划）；2026-12-11 按章节拆分（§8–§13 移至分卷，编号不变，见文末索引）
改造范围：`G:\c5001D_JDK21\game-platform`；`server` 仅作参考，不在本次实施范围内。  
用途：当前唯一的总体任务书。保留 T00–T08 编号，新增清理、精简、公共模块、战区、服务器间通信与依赖升级任务，
不另建一份并行计划。本次修订只做源码核对和规划，没有运行构建或修改业务代码。

## 1. 总体结论

本轮的目标（含 2026-10-30 补充的服务器间通信与第三方依赖升级）是：

| 目标 | 对应任务 | 交付边界 |
|---|---|---|
| 清理旧项目注释、旧玩法词汇和有旧项目含义的硬编码 | C01、C02 | 清掉无用内容；仍被协议、配置或存储消费的名字按兼容迁移处理，不能全局替换 |
| 完成之前未完成的改造 | R00、T04、T05、T06、T07 | 自有引擎上的完整用户链路、明确的状态所有权、退出旧依赖、独立交付 |
| 通用战区规则 | W01、W02、W03 | 按用途划分，自动周期生成与人工提前发布融合，版本化结果供多种服务器读取 |
| 精简意义不明或重复的功能，必要功能补清楚说明 | S01、S02 | 先查用途与隐式调用，再决定保留、合并、移出或删除，不因看不懂就删 |
| 抽出多服务器复用的公共能力 | M01、M02 | 暂定 `game-platform\misc`，先做区服目录和战区能力，不搬入整个游戏服运行时 |
| 规划服务器间通信，逐步替换 RMI | RPC01–RPC05 | 首选候选为 gRPC；路由、Actor 顺序、幂等、持久化投递不能指望换 RPC 库自动解决，详见 `platform-refactor-plan-10-rpc.md`（§10） |
| 评估并分批升级现有第三方依赖 | DEP01–DEP03 | 现有版本只是基线，不是永久约束；先核对来源、维护状态、许可证与兼容性，再按耦合组升级，详见 `platform-refactor-plan-11-dependency-upgrade.md`（§11） |

推荐顺序：**收尾当前临时实现 → 分类旧内容与功能 → 定公共模型/战区/内部通信契约
→ 完成自有引擎业务闭环 → 落地 Misc、通用战区与 gRPC 第一条链路
→ 退出旧远程任务及依赖 → 独立交付 → 性能验证**。

不要从「给 engine 补齐旧 ServerEngine 的全部 API」开始，也不要从批量改名、补注释或拆模块开始。
已经有旧引擎业务基线和自有引擎启动探针，不再从头做 T00/T02；
当前缺的是自有引擎上的完整业务闭环、公共领域边界和可执行的战区规则。

最终目标：

- `mainserver` 是不包含养成、活动、战斗等具体玩法的游戏服基础架构；不只删除玩法 import，
  也要处置残留的玩法属性、常量、数据字段和注释。
- 实际运行在自有 `engine` 上，而不是仅在 pom 中依赖它。
- 用户在线期间不被空闲回收；离线回收、保存、重新登录和关服有明确且可验证的顺序。
- 游戏服、跨服和 GM 通过同一公共契约读取区服/战区，但不依赖游戏服的 User、Session、单例或启动过程。
- 内部通信使用明确的数据协议，不远程传递 Java Runnable/对象图；
  区分 RPC 成功、命令执行完成和持久化完成，超时不等于未执行。
- 每个用途独立划分战区；同一有效版本内，每个符合条件的划分单元恰好归属一个战区。
- 自动周期任务与人工指定版本走同一发布入口，都能提前发布未来生效的结果；
  活动无需等人在开始的那一秒操作，且一轮活动内成员不会被后台重算改变。
- 自有模块能在没有 `server` 源码目录和私有构件缓存的环境中构建；运行资源可显式提供。
- 未支持的能力明确拒绝或在启动期失败，不以假成功、假统计值或空实现维持表面兼容。
- 构建、测试、运行、协议兼容、性能和授权状态分别声明，不再用一个「完成」覆盖全部状态。

**本轮已经确认的要求**：

- 按用途分别划分：同一区服可同时参加多套划分，同一用途、同一生效版本内只属于一个战区。
- 自动与人工融合：按配置周期自动划分，也允许主动发布指定版本、提前配置生效时间。
- 第三方依赖升级先纳入规划，现有版本不必锁死，评估兼容性后分批升级；当前尚未选择或实施具体目标版本。

模块名称、具体分组算法参数、数据存储方式、已有功能的删除、线上协议/数据格式迁移仍是设计建议，
不因这份任务书而自动获得实施授权。重要决策在相应任务开始前确认，不阻塞无关的只读分析。
gRPC 是本轮核对后的推荐方案，具体版本与依赖升级尚未实施；不因此直接增加消息中间件或修改玩家通信协议。
依赖升级是贯穿各能力切片的任务：可以为接入 gRPC 升级 Protobuf，
不能反过来为了保住旧版本而长期选择过时的新组件，也不能跳过现有消费者的兼容验证。

## 2. 本次核对的事实与必须纠正的旧结论

本次核对日期为 2026-10-30。源码位置以下以 `game-platform` 为根；这是规划核对，
没有重新运行测试。此前的运行证据在 `results\2026-10-30_app-config`、
`results\2026-10-30_step2-A` 等目录；测试条数不能代替本节列出的行为验收。

| 事实/旧结论 | 本次依据 | 对计划的影响 |
|---|---|---|
| A0/A 不等于自有引擎业务迁移完成 | `AppConfig` 已接入；`OwnEngineBootstrapProbe` 能起自有引擎；但 `ServerLauncher.java:13-14` 仍创建外部引擎实例 | 已有证据复用，不重做；继续 T05 的用户/管理/生产装配链路 |
| B 步不能承诺「只改 UserExtension 的注解，方法体不动」 | `user\User.java:17` 直接继承旧 `SessionIdentifier`；`UserExtension` 同时使用旧事件、Message、Session、用户注册链 | 迁移切片必须覆盖完整类型与调用边界，不能只换入口签名 |
| 旧玩法并未从基础架构中完全清除 | `constant\ZoneResourcePropKey`、`UserPropKey`、`ResultConst` 仍有军团、竞技场、抽卡、月卡等条目；`ConditionalExprFuncMinGuarantee` 持有 User 并写 Redis 计数 | 清理的不只是注释；先判断这些能力是否还在基础架构职责内 |
| 当前没有通用战区实现 | `zone\MyWarZoneStrategyFactory` 返回空登记集合；`createWarZoneStrategy` 返回 null | W01/W02 是新能力设计，不能把旧空工厂当成通用策略 |
| 区服基础模型仍依赖外部公共库 | `ZoneManager` 的 `GlobalZoneManager`、`ZoneLoader`、`GlobalZoneService` 均来自 `pjc5-misc` | 只把 mainserver 包移动到 misc 不能解除依赖 |
| ZoneResource 不是可直接共享的区服 DTO | `zone\ZoneResource.java:35-40` 继承旧包装器，同时持有 User、在线表、玩法属性表；后面还暴露 DB/Redis 对象 | 先拆只读区服目录与游戏服运行状态，GM 不能为查战区而加载 User/DB/引擎 |
| 监控暂时绕开旧引擎，不是完成替换 | `RMIProvider.createStatInvokeBehavior` 和 `RedisProvider.registerRedisMonitorIfAvailable` 使用 `catch (Throwable)` 选择降级 | R00 把明确禁用/不可用与意外错误区分开，不把一切异常解释成「旧监控缺席」 |
| A 的探针还有退出清理边界 | `OwnEngineBootstrapProbe` 在 try 内 `System.exit(3)`，不能依靠其 finally 完成关闭 | R00 修正探针判据与退出路径，正常启动不能证明失败回收成立 |
| 部分初始化失败需由应用侧负责回收 | `engine\...\ServerObserverManager` 在 `onServerInit()` 成功返回后才登记 initialized | 观察者中途失败时，不能假定引擎会替它销毁已创建的所有基础设施 |
| 意义不明功能中存在重叠实现候选 | `RuntimeStatsReportService` 与 `RuntimeStatsReportServiceV2` 并存；当前源码/配置文本检索未见外部装配引用，IDE 调用分析超时 | S01 继续核查反射/SPI/外部消费，暂不以「搜索不到」判定可删除 |
| 同步机制和文档仍需收尾 | `ZoneResource.buildPropIfAbsent`、`ConfigInitialManager`、多个 Provider 仍有 synchronized；旧文档还写「pjc5-misc 全放 base-util」 | 生命周期与互斥先说明，按状态所有权修正；领域共享能力改放受限的 Misc |
| 旧 RMI 不只承担远程方法调用 | `RMIClientGroup` 使用心跳库发现节点、缓存代理并配置替身；`DefaultUserJobClientRMIRegisterFacade` 注册用户任务服务 | RPC01 分别盘点寻址、注册、调用、替身/失败与资源回收，不把替换 stub 视为完整迁移 |
| 远程用户任务仍是 Java 可执行对象 | `UserSerializableRunnable` 持有 `LocalUserSerializableJob`；`UserService.runJobGlobal` 注释明确说明可能丢任务、未完成至少一次投递 | 改成有类型的业务命令；是否需要持久化投递逐方法决定，gRPC 重试不是可靠队列 |
| gRPC 引入有已知的依赖前置 | 父 pom 的 protobuf-java / protobuf-java-util 均为 3.10.0，Netty 为 4.1.139.Final | **RPC02 已实验（2026-11-02）**：门槛**不是** protobuf，而是「gRPC ≤1.34 与 netty 4.1.139 的 HTTP/2 headers 接口不兼容」；可行组合 = gRPC 1.62.2 + protobuf 3.25.3 + netty 4.1.139。见 `platform-refactor-plan-10-rpc.md` §10.6.1。**2026-12-01 起实际版本以父 pom 为准**：DEP02 第八组后为 gRPC **1.84.1** + protobuf **4.36.2** + netty **4.2.20**（此处的最低可行组合仅记录当时的实验下限） |

另外两条概念需要纠正：

- `dependencyManagement` 管理版本，不会自动给所有子模块引入依赖；不要用错误理由拒绝统一版本。
- 自动模块名不能简单理解成「版本号一变名字就变」。应以实际 jar、模块描述与 `jdeps` 结果判断；
  JPMS 的阻塞应写成具体 split package、可读性或反射问题，而不是泛泛推迟。

许可另设准入门槛：不仅检查二进制依赖，也要核实已经迁入的第三方源码授权。
**换包名或继承父 pom 的 licenses 不能改变原作者的权利。**
「没有找到许可证」不等于可以内部使用，也不等于必然没有其他授权。
授权不清的内容交由权利人/合规负责人确认；在确认前不扩大复制或分发范围。

## 3. 目标模块边界

| 模块 | 应承担 | 不应承担 |
|---|---|---|
| `base-util` | 零第三方依赖的通用纯工具 | 用户、区服、DB/Redis、服务单例、全局业务配置 |
| `protobuf-support` | 描述符、映射、消息表示与协议工具 | 游戏服业务 DTO、协议资源的全仓猜测搜索 |
| `actor-virtual` / `actor-pool` | 调度、邮箱、额度、生命周期与观测 | 登录协议、用户数据库、区服路由；两个模块也不应相互依赖 |
| `engine-api` | 消费方确实需要的协议、会话、扩展与运行时契约 | 旧引擎大门面的镜像、Netty/数据库实现类型、无消费方的预留 API |
| `engine` | 传输、会话、协议分发、引擎生命周期与真实运行统计 | 游戏账号、DB/Redis/RMI 配置、玩法策略、全局业务单例 |
| `mainserver` | 游戏服组合根、用户/区服生命周期、用户库存所有者、持久化协调、服务适配 | GM 页面/权限与审批；其它角色直接改用户状态；给底层引擎反向提供业务类型 |
| `misc`（已有） | 公共领域模型、区服/战区快照；物品不可变值对象、定义和纯计算 | User/Session、可变用户库存、用户物品写服务与专用 DAO、角色单例、启动即连接基础设施 |
| `rpc-core`（已有） | gRPC 通道/服务与描述符等传输底座 | 物品、用户和 GM 业务字段与状态 |
| `server-rpc`（已有） | 内部有类型契约、编解码、调用适配；GM/跨服与用户所有者之间的查询和命令 | GM 页面、用户对象图、任意代码执行、复制一套用户库存状态 |
| `gm`（本次规划新增） | 独立管理应用：身份/权限、页面/API、节点与用户查询、审批、批次、操作审计 | 依赖 mainserver 的实现类/单例；直接写玩家物品库；复刻全部 admin 命令或提供任意 SQL/Shell 入口 |
| `engine-demo` | 可运行的独立引擎示例与最小协议测试样例 | 真实生产账号/私有配置依赖 |
| `windowbench` | 客户端、负载、测量、报告、离线留底 | 服务端业务状态的权威维护；把协议资源路径碰巧命中当正确加载 |

上表是目标边界，不宣称现有源码已经完全符合。`misc` 和 `server-rpc` 已存在，
`game-platform\gm` 已于 2026-11-25 建成独立管理应用壳（认证、审计、查询已有；权限范围、CSRF、审批仍待做，见 §13 分卷），
当前游戏进程内的 admin 通道仍是运行期管理入口，不等同于 GM 产品。
`misc.item` 暂时包含写服务与 JDBC 实现，是本次要收尾的原型，迁移计划见
`generic-item-system-2026-11-24.md` §1–2。

物品属于用户，不妨碍各角色共享物品定义；共享代码也不等于共享状态写入权。
不把一切用户相关 DTO 都搬进 mainserver，也不因为 GM 要显示背包就把库存写实现保留在 misc。
数据访问基础设施仍由 `data-support` 提供，业务仓储由状态所有者装配。
GM 的加入只增加一个部署模块，不提前拆出一串 api/impl/client/server artifact。

## 4. 任务依赖与执行顺序

### 4.1 当前推进表（2026-10-30）

旧的 T00–T08 是能力任务编号，不代表全部未开始。当前顺序以下表为准；
后面的 T00–T08 细则保留作为验收约束，不要求把已经有证据的阶段重新实施一遍。

> **2026-12-17 对账（优先于下表中的历史进度描述）**：R00、M01/M02、W02/W03 主体、
> RPC01–RPC04、T06 外部依赖退出与自有引擎入口切换均已有交付证据，不要按表中早期的
> 「剩 userjob 六步」继续施工。`mainserver` 生产源码和 POM 中已无 `java.rmi` /
> `com.legacy` / userjob 实现或依赖，RPC05 的旧接线删除已完成；其多节点故障与容量证据
> 分别由现有跨服回归和 T08 承接。当前主线剩余为：①验证 placement 缺失语义与排空在途写；
> ②C02/S02 的最终命名和有数据依据的属性键治理；③T08 原生 Linux 容量基线。
> **T07/DEP03 独立交付与最终发行验收已于 2026-12-26 完成并归档 `archive/plans/done/t07-independent-delivery-2026-12-15.md`**
> （含实际发行目录启动/停止/诊断验收、全工程异步日志、MariaDB LGPL 合规材料补齐）；无 `server` 独立构建和许可清单
> 已于 2026-12-15 完成首轮，不必重做。全聚合基线：2026-12-17 `mvn -B -o test` 退出码 0，26 个 reactor 项目成功，
> 695 个测试套件 / 4207 条 / 0 失败 / 0 错误 / 140 跳过；跳过不等于真实外部依赖场景全跑。
> 证据：`platform-results/2026-12-17_continuation-baseline/`。

| 顺序/编号 | 实际工作 | 交付物与完成条件 |
|---|---|---|
| 1 / **R00** | 收尾 A0/A 的临时适配和验证工具 | **已完成 2026-10-30**（证据见 §4.2「R00 完成记录」与 `platform-results/2026-10-30_R00/`）：监控按状态判定而非捕获异常、探针先关闭后退出、基础设施自记账逆序回收、`AppConfig` 边界与外部侧逐键等价 |
| 2 / **C01 + S01 + DEP01** | 全 game-platform 内容/功能分类与依赖升级盘点 | **已完成 2026-10-30**：交付 `archive/plans/done/classification-and-dependencies-2026-10-30.md`（模块/包/旧内容分类 + §9.2 七类逐项 + 依赖声明-解析-候选矩阵 + 8 项待核查）；证据 `platform-results/2026-10-30_C01-S01-DEP01/`。本轮未改代码/POM |
| 3 / **M01 + W01 + RPC01** | 定义公共区服模型、战区规则和服务器间调用契约 | **已完成 2026-10-30（设计）**：交付 `archive/plans/done/zone-model-and-rpc-design-2026-10-30.md`（四概念与身份/地址边界、两种策略与校验码表、旧 RMI/userjob 八项盘点与四类流量映射、6 项待确认）。未建模块、未改代码 |
| 4 / **T04 收尾 + T05-B/C/D** | 自有引擎的完整用户/管理链路与入口切换 | **B 机制已验证**（B-pilot）；**B2-a**（`User` 双身份 + `LegacySessionAdapter`）；**踢人链已跑通**；**B2-b1**（`SessionCloser` 端口）；**B2-b2 第一步**（`LegacySessions` 四向转换唯一入口 + `UserHandler` 走端口，78 用例 / 外部路径 `LIFECYCLE_OK`）。**执行顺序已调整**：先做 **T05-E 第一片**（lane 替代 userjob 的会话串行化），再做 B2-b2 的 19 文件类型迁移 —— 类型全换也不会让自有引擎能登录（`handleLogin` 走 userjob）。见 `archive/module-docs/mainserver/engine-migration-step2.md` §5.10。**2026-12-13 更新**：运行时扩展拆分（permitLog / mailbox / peer / itemStore / placement / warzone / crossGw / routerGw）已完成 Phase A–I，`UserExtension` 已接替 `EngineRuntimeExtension`，进程级优雅关服实测通过；T04 的关服排空、保存有界重试、缓存淘汰语义均已有结论（`mainserver/docs/lifecycle-and-concurrency.md` §7.6、§9.3），详见 `plan-status.md` |
| 5 / **M02 + W02/W03 + RPC02/RPC03 + DEP02** | 在 Misc 落地规则和发布，通过 gRPC 完成第一条跨进程查询/发布链 | **M02 已完成（2026-11-02）**：新建 `game-platform/misc` 模块（`com.zyd.game.misc`，零第三方依赖，101 用例），区服目录 / 两种规则 / 预览 / 不可变快照 / 查询与发布契约全部落地，十次敏感性验证 1:1，证据 `platform-results/2026-11-02_M02/`，细节见 `platform-refactor-plan-08-misc-warzone.md` §8.6。**W02 增量已完成（2026-11-02）**：三消费者测试样例 + `WarZoneDiff` 变化说明 + `WarZoneQuery.versionFor`，见 `platform-refactor-plan-08-misc-warzone.md` §8.7。**W03 增量已完成（2026-11-02）**：`PublicationSchedule` + `PeriodicPublisher` + `TickReport`（自动不覆盖人工、基准取生效起点、单周期失败不中断），见 `platform-refactor-plan-08-misc-warzone.md` §8.8；**剩**调度器落地形态与唯一写入资格、刷新通道（RPC03）、发布记录持久化、真实存储适配器。**RPC02 已完成（2026-11-02）**：门槛是「gRPC 与 netty 4.1.139 的 HTTP/2 headers 接口」，**不是 protobuf**。**DEP02 第一组已落地（2026-11-02）**：protobuf 3.10.0 → **3.21.12**，聚合 11 模块 **BUILD SUCCESS / 1278 用例 / 0 失败 / 5 跳过**；落地时发现 **gson 2.8.6 起模块名变 `com.google.gson`**（连带 engine/engine-demo 的 `module-info` 与显式依赖）与 **`LegacyXtNamingTest` 把 `platform-results/` 证据也扫了**（聚合红了两天没人发现）。见 `platform-refactor-plan-10-rpc.md` §10.6.1 / `platform-refactor-plan-11-dependency-upgrade.md` §11.3.1 / `platform-results/2026-11-02_DEP02/landing.md`。**RPC03 协议面已完成（2026-11-03 结构定稿）**：`rpc-core`（传输底座，零业务消息）+ `server-rpc`（服务器间互调协议面，**战区的查询与发布合在一个模块**）；`server-rpc` 25 用例，含「响应丢失后重试不产生第二个版本」的真实故障注入。**RPC 只对内**（除 mainserver / SDK / 登录这类对外入口）——所以「唯一写入资格」改由运行期三条保证，不再靠 classpath。见 §10.7.1 与 `platform-results/2026-11-03_RPC03-merge/`。**预加载/刷新通道已完成（2026-11-03）**：拉取式（`misc/warzone/sync`）+ 协议面 `latest`，`server-rpc` 33 用例 / `misc` 120 用例（含双 JVM 断线/重启回归 3 条），六次敏感性验证 1:1，见 `platform-results/2026-11-03_RPC03-refresh/`。**真实存储适配器已完成（2026-11-03，MySQL/JDBC）**：新增 `jdbc-support`（自有薄封装，零第三方依赖）+ `JdbcWarZoneStore`（在 `server-rpc` 的 `com.zyd.game.rpc.warzone.store` 包；**不再单独建模块**），真实库 10 条契约用例通过、四次敏感性 1:1，见 `platform-results/2026-11-03_RPC03-store/`。**发布记录已完成（2026-11-04）**：契约加必填 `operator`，`DiffSummary` 由存储实现算，自动周期发布用 `PeriodicPublisher.SYSTEM_OPERATOR`。**调度器与发布角色已完成（2026-11-04）**：常驻 + 进程内定时器（`PeriodicPublishDriver`），组合根 `WarZonePublishRole` 装配存储/调度/协议面/日志，真实 `LogSink` 实现 `Slf4jLogSink`；`server-rpc` 48 用例，见 §10.7.1 与 `platform-results/2026-11-04_publish-scheduler/`。**剩**：游戏服 / 跨服 / GM 三个角色的组合根、Redis 存储。 |
| 6 / **T05-E + T06 + RPC04/RPC05** | 完成远程命令、任务系统和外部能力退出 | **E 第 1/2/4 片已收尾**（第 3 片按「不要跨进程任务路由」处理，归宿是 RPC04；**2026-11-09 已标注 + 登记退出顺序**，见 `archive/module-docs/mainserver/external-dependencies.md` §2.4.3）；登录链与管理通道均已接管；生产入口可切自有引擎 + 部署件已写出；**S02 第一批清理**（删 8 个零引用类）；**T06-A 登录驱动与 userjob 类型解耦**（`LocalRegisterDriver`/`UserHandler` 零 userjob import，33→29 处）。112 用例。**T06 依赖侧已完成（2026-11-17/19）**：`mainserver` 主源码 `com.legacy.*` import 与依赖树均归零（见 `archive/plans/done/dependency-exit.md`），外部 DB / Redis / 缓存 / 事件 / 调度 / 监控 / 协议层全部换成自有实现。**入口已切**：`ServerLauncher` 只起自有引擎（没有引擎选择参数；回滚用旧部署）。**2026-11-23 收尾**：`LoginSessionHandle`（原 `DefaultAttachObject2JobSession`）已改成自有语义名，参数 `attach` 一并改为 `sessionHandle`；兄弟类型 `AbstractLoginRegistrar` / `RealUserLoginRegistrar`（原 `AbstractRegisterJobSessionManager` / `RealUserRegisterJobSessionManager`）同批改名（IDE 重命名 31 处 + 注释/日志标签同步）。**剩**：userjob 客户端能力按 RPC04 六步退出（`archive/module-docs/mainserver/external-dependencies.md` §2.4.3）。**2026-12-13 更新**：该六步表现状为 1/2/4/5/6 步已完成、第 3 步已失效（userjob 路径已删），不要再按旧表施工；RPC04 的契约、入站出站、GM 接线、按用户路由已按 `archive/plans/done/rpc04-task-contract-design-2026-11-23.md` 落地，剩真实客户端接入与持久化投递口径。`BeforeRegisterValidateResult` / `UserSerializableRunnable` 已从代码中消失，只在历史注释里出现。见 §5.11–§5.19 |
| 7 / **C02 + S02** | 职责稳定后的最终改名、删除重复/过渡实现 | **S02 已做四批 + 包文档满覆盖（2026-11-02）**：① 8 个零引用且持有外部门面/监控类型的类；② `expr/conditional` 整包；③ `UserMark` 配置链 + `define` 整包；④ `container` 整包；⑤ `rmi/package-info` 补上 → **`packages=23 documented=23 pending=0`**，顺带修一个既有缺陷（`RemoteZoneEventRMIServiceImpl` 缺 `return`，原版同样）。**C01 三条「缺陷候选」已订正为「原版即如此」**。**剩**：C02 的改名（等职责稳定） |
| 8 / **T07 + DEP03** | 独立构建、资源与升级后交付复核 | 无 server 源码/产物和私有构件缓存时可构建；解析版本与已验证版本一致，发行/许可清单准确，三种角色均无需依赖 mainserver 查询战区。**T06 的依赖侧已完成（2026-11-17/19，`com.legacy.*` 归零）**，且**「无 server 可构建」已于 2026-11-23 实测通过**：把 `game-platform/` 源码复制到没有 `server/` 兄弟目录的位置后跑聚合 `mvn -o install` → BUILD SUCCESS（12 个模块用例数与正常树一致；`windowbench` 280/0/0/10 skipped —— 9 个需要外部 proto 产物的类显式跳过，见 `platform-results/2026-11-23_t07-no-server/`）。**2026-11-10 已验证整棵聚合 14/14 全绿**（1533 run / 11 skipped，`platform-results/2026-11-10_aggregate/05-*`），2026-11-23 复跑 13 模块全绿（`platform-results/2026-11-23_config-handshake/full-build-after-layout.log`）。**2026-12-26 已完成并归档**：实际发行目录的启动/停止/配置错误诊断验收通过（`platform-results/2026-12-26_t07-release-acceptance/`），全工程运行期日志已异步化，许可清单更新为 118 构件并补齐 MariaDB LGPL-2.1-or-later 合规材料（`LGPL-2.1.txt`、`THIRD-PARTY-SOURCES.md`、3.5.11 源码包随包）；证据与后续说明见 `archive/plans/done/t07-independent-delivery-2026-12-15.md` §7 与 `plan-status.md` |
| 9 / **T08** | 正确性完成后再测容量 | 真实环境、原始数据与完整报告留底；不提前猜线程数、组大小的性能阈值 |

设计 M01/W01/RPC01 可以提前，RPC02 的最小兼容实验可在设计后独立开展；
涉及父 pom 和协议运行库时串行实施，不与登录链同时升级同一依赖。
DEP02 不局限于第 5 阶段：其他依赖家族按实际使用它的能力切片插入，
但每批只处理一组有直接耦合关系的升级，不与无关重构混在一起。
T05-E 的本地串行语义设计必须在 B/D 前确定，**不能先上线两套互不协调的状态修改队列，
再把一致性留给第 6 阶段**。第 6 阶段承担的是剩余远程能力与旧实现的最终退出。

```text
已有 T00/T01/T02/T03 与 T05-A0/A 证据
  → R00 临时实现收尾
  → C01/S01/DEP01 分类、M01/W01/RPC01 公共模型与通信契约设计
  → T04 收尾 + T05-B/C/D 自有引擎业务闭环
  → M02 + W02/W03 + RPC02/RPC03 通用战区与跨进程消费
  → T05-E + T06 + RPC04/RPC05 旧远程任务与依赖退出
  → C02/S02 最终清理
  → T07/DEP03 独立交付
  → T08 容量验证
```

T06 的依赖盘点、授权核查和协议契约研究可提前，但不与 T05 同时改同一调用链。
package-info 与文档随职责改动更新，不把批量注释润色当主要进度。

### 4.2 R00：下一批先做什么

这是一批收尾任务，不是再做一次全仓审计：

- 固定当前 game-platform 源码及这两轮的改动清单，保留可恢复来源；不清共享 Maven 缓存。
- 把 RMI/Redis 的「明确未装配旧监控」与真正构造/运行错误区分。
  由组合根选择监控实现或明确禁用；错误不得一概吞成无监控的成功启动。
- 修正探针在 try 中退出 JVM 的路径；先完成受控关闭再返回非零退出码。
  检查观察者确实被装配，初始化、销毁与端口证据都成立，不能无观察者也报成功。
- 检查 InfrastructureBootstrap 在中途失败后的资源账本和逆序清理；
  未成功返回的观察者不会自动进入引擎的 initialized 列表，不能照搬旧引擎回滚结论。
- AppConfig 的等价性补空元素、空白归一化、CDATA、重复键、非法数字与快照切换边界；
  只在当前生产 XML 上取值相同不足以证明所有旧语义相同。
- 校正文档中的过强结论：A 是启动/基础设施/传输冒烟，不是完整业务或所有失败回收证明；
  Windows 使用 NIO 是正常平台差异，不仅凭日志模板归因于 epoll classifier。

**验收**：成功、部分初始化失败、未装配观察者、端口失败四类场景有准确退出结果；
本任务创建的资源按所有权回收，关键守卫做 1:1 敏感性验证；新的结果与旧报告分开留底。
不在这一批实施整个 B 步、战区算法或大范围重命名。

#### R00 完成记录（2026-10-30）

| 事项 | 落地 | 判据 / 证据 |
|---|---|---|
| 固定源码与可恢复来源 | `platform-results/2026-10-30_R00/00-before/`（12 个文件 + `MANIFEST.tsv` 带 SHA256）；共享 Maven 缓存未动 | 按相对路径覆盖即可恢复；`07-after-restore-tests.log` 是还原后的全量绿 |
| 监控装配与「真错误」分开 | 新增 `monitor/MonitorStack`（读 `MonitorSingletonHolder` 状态：facade + histogram key exchanger + operatorMonitor 三件都在才算装配）；`RMIProvider` / `RedisProvider` 先问它，未装配才降级，已装配时失败照常抛 | `MonitorStackTest` 3 条；敏感性：判定改 `return true` → 2 条红（`05-sensitivity-monitor-decision.log`） |
| 探针先清理后退出 | `OwnEngineBootstrapProbe` 不在 try 内 `System.exit`：try 只记退出码，`finally` 无条件 `shutdown + await`，出了 try/finally 再退出 | 端口失败场景 `SHUTDOWN_TERMINATED true` 且退出码 3（`12-probe-port-busy/`）—— 旧写法这条路径 `finally` 不执行 |
| 不能无观察者也报成功 | 判据从「端口可连 + 进程能退」改成「`INFRA_INIT_COMPLETED >= 1` 且 `INFRA_DESTROY_COMPLETED >= 1`」 | `--observer-class=none`：引擎起来、端口通，但退出码 3（`11-probe-no-observer/`） |
| 部分初始化失败可回收 | `InfrastructureBootstrap` 持「已开步骤」栈（先记账再执行），失败时逆序回收后抛出；账本为空时 `destroy` 直接跳过 | `InfrastructureBootstrapRollbackTest` 5 条；敏感性：去掉 `rollback()` → 2 条红（`06-…log`）；真实场景 `13-probe-partial-init/`：8 小步逆序销毁 + `HikariCPConnPool - Shutdown completed` |
| 配置语义边界 | `AppConfig` 与 dom4j `isTextOnly`/`getTextTrim` 逐条对齐（空元素=空串、注释算纯文本但不贡献文本、CDATA 收、内部空白压成一个空格、`getBoolean` 空串为 false）；快照切换与失败保留补用例 | `AppConfigTest` 8 条 + `AppConfigEdgeCaseEquivalenceTest` 1 条（把边界段追加进生产配置副本，用外部侧 `MSConfig` 当判据）；敏感性 2 次各 1:1 |
| 校正过强结论 | 「A 是启动/基础设施/传输冒烟，不是完整业务或所有失败回收证明」写回 `archive/module-docs/mainserver/engine-migration-step2.md` §5.4；`lifecycle-and-concurrency.md` 新增 §8.4（引擎回滚不覆盖观察者的半截初始化）；Windows 用 NIO 归因为平台差异 | 文档改动；`13-probe-partial-init` 的 `INFRA_DESTROY_COMPLETED 0` 是这条结论的运行证据 |
| 回归 | `mvn -B -o -pl mainserver test`：**62 用例 / 0 失败 / 2 跳过**，退出码 0；探针成功场景退出码 0 | `01`/`08` 日志；`10-probe-success/` |
| 外部路径未被改坏 | `XtLifecycleProbe` → `LIFECYCLE_OK`，日志里**没有**「外部监控栈未装配」的 WARN —— 说明状态判定在外部引擎下仍判「已装配」，Redis/RMI 指标没被悄悄关掉 | `14-external-path-lifecycle/` |

**未完成（有意不做，留给后续）**：聚合构建 `mvn -B -o install` 本轮未重跑（另一个会话在改
`engine`/`engine-api`，避免互相干扰）；`RedisProvider`/`RMIProvider` 的消费点只有集成证据
（探针 WARN 行）没有单测替身；B 步业务链路未开始。

### T00：重建基线与事实清单

**范围**：父 pom、模块 pom、规则文件、现有报告和相关说明。先不改业务代码。

工作：

- 固定本轮源码快照、JDK/Maven、命令、配置输入、依赖解析结果；该目录不是 Git 仓库，
  必须使用用户认可的版本管理或范围明确的备份。保留其他模型/用户的已有改动。
- 分别记录编译、单测、集成测试、进程启动和完整业务链的状态；缺证据就写未验证。
- 列出 mainserver 的直接/传递依赖、实际版本与来源；重点区分 netty-all 和具体 Netty 模块，
  以及同包重复类。不要凭 pom 中的两个引擎名称推断实际 classpath。
- 将上节冲突事实写回各自权威文档，旧交接文件只作线索，不继续追加流水账。
- 识别源码授权、二进制授权和发行打包范围；授权不明时明确阻塞。

**验收**：一份可复核的基线记录，失败带命令、退出码和定位；没有把已完成事项重新列入待做。
历史日期、测试条数或一次单跑通过，不足以解释另一轮失败。

### T01：修正迁移行为与守卫

**范围**：mainserver 的迁移改动文件、测试、外部依赖登记表。

工作：

- 核对登录后账号次数累加的异常策略是否因移除统计 try/catch 而改变，
  保留副作用不等于自动允许它从非关键统计失败升级为登录失败。
- 核对注销顺序、空值与重复注销、保存失败、属性销毁；只修影响本次基础架构闭环的部分。
- 把军团 id 固定为 0 的处理登记为明确的「未提供该业务维度」，
  检查表结构与消费方是否允许；不要扩散为所有未知值都填 0 的惯例。
- 追踪战区工厂返回 null 后的真实分支。推荐：无玩法配置时不登记相应策略；
  显式配置了未支持策略时在配置/注册边界明确拒绝，不在未知路径静默降级。
  改行为前确认调用方契约，不直接把工厂所有 null 改成异常。
- 为 InitRobot 实际返回 UNSUPPORTED 写行为测试；import 守卫不能代替该测试。
- 增强边界守卫：覆盖普通/静态/通配 import、实际类型依赖和业务包声明，
  并核对反射类名与资源注册。避免把「注释里不出现 zz」当作隔离成功。

**验收**：每个迁移行为差异都有「保留/移除/不支持」说明与对应断言；
关键守卫完成可编译的 1:1 缺陷注入、失败、恢复重编译、通过。
不以新增测试数量为交付标准。

### T02：在已选择的旧引擎方案上建立最小运行闭环

**范围**：mainserver 启动入口、配置装配、应用观察者、运行资源及测试。
用户此前选择先保留外部引擎，此任务不擅自切换引擎。

工作：

- 从 ServerLauncher 追到配置加载、扩展/观察者登记、用户/区服/调度/DAO 初始化。
  补上缺失的基础设施接线，不把旧 MyServerObserver/MyExtensionObserver 的玩法初始化全部搬回。
- 给出本模块明确的资源路径与最小配置；不得读取原服务的生产工作区或使用真实账号数据。
- 区分两种验证：不连外部服务的本地启动测试样例，以及隔离 DB/Redis/RMI 的基础业务集成验证。
  测试替身必须显式标识，不能进入生产默认路径或被宣称为真实持久化验证。
- 运行闭环至少覆盖启动、接受连接、基础认证/登录、一次无玩法请求、断线/重连、
  注销保存、受控关闭；外部依赖缺失时明确报告阻塞。
- 验证启动一半失败时已分配线程、端口、连接池是否释放；正常退出不能留下本任务进程。

**验收**：能从独立进程和明确工作目录复现；以真实请求响应而不只是「端口打开」确认就绪。
测试账号和测试样例不能提供默认绕过认证的生产通道。
只有集成验证完成才可写「基础架构运行闭环通过」。

### T03：按消费方确定 API 归属，不复活旧全局门面

**范围**：mainserver 实际调用点、engine-api 的 ServerContext/SessionRequestExecutor、
engine 的 GameServerEngine/TransportManager/配置/监控。

交付一张能力表：旧调用点 → 真正需求 → 当前可复用能力 → 目标归属 → 并发/失败语义 → 验证方法。

建议：

| 旧需求 | 推荐处理方向 |
|---|---|
| 通用 getConfigValueByKey | mainserver 应用侧类型化配置；引擎配置继续用自己的类型化入口，不恢复字符串 switch |
| sendAdminResponse | 先核对 AdminResponse 与现有发送契约能否组合，不因方法不同名就新增 engine API |
| 会话查找/关闭/连接统计 | 复用现有实现，确有消费方缺口再扩展契约；定义关闭后、启动前与竞态中的行为 |
| 新建连接数、直接内存 | 先定义累计/当前、引擎级/JVM级、采样/精确与不可用状态；禁止硬编码 0 |
| 监控 facade/直方图 | 核对现有观测出口；指标契约与后端实现分离，不把外部监控类型泄漏到 engine-api |
| DB/Redis/RMI/区服配置 | 应用层负责，禁止写入 engine |
| 启停、扩展装配 | 组合根管理实例与所有权，复用现有生命周期，不新增可随时替换委托的全局单例 |

**验收**：每个新增接口成员有真实调用者和边界测试设计；逐项说明复用、迁移或不支持。
允许临时适配层，但限制在 mainserver 的集成边界，并写明删除条件。
此任务只批准设计，不自动批准所有设想中的接口。

### T04：用户与区服生命周期、Actor 和持久化收尾

**范围**：mainserver 的 user/zone/scheduler/event 与相邻存储生命周期；Actor 模块仅在证明缺能力时改。

工作：

- 画出状态与所有权表：加载、登录中、在线、断线重连、离线缓存、销毁、关服。
  明确 User、Session、用户 Actor、区服 Actor 各由谁创建/持有/销毁。
- 一个用户多连接/重连时，旧会话的迟到关闭不得把新会话用户标离线或销毁；
  需要时使用现有身份/版本机制，而不是散落的布尔标志。
- 在线用户不做空闲回收；离线用户按明确策略回收。Actor 与离线缓存的保活/销毁条件需一致。
- 先确定用户串行执行点。会话串行不等于用户串行，不能把每个入口都叠一层 Actor 来碰运气。
  定时任务、离线任务、RMI 回调、请求必须遵守同一状态所有权。
- 排查 userjob 与自有 Actor 的调度职责重叠；选定唯一状态变更通道，
  分步适配，禁止保留两个互不协调的用户队列。
- 对必须共享的缓存与 Provider 使用显式锁，列出原 synchronized 的完整互斥集合、
  锁顺序和回调重入风险；不要逐字替换后宣称并发正确。
- 保存与销毁明确可丢/不可丢：排队、失败重试、超时、强制关闭的处理和可见性。
  缓存 EXPIRED/STRATEGY_WEED_OUT 销毁；MANUAL_REMOVE 的取出复用不得误销毁。

**验收**：在线不回收、离线可回收、重登与旧关闭竞态、并发保存、缓存淘汰、关服拒收/
排空/超时有确定性测试。每条不变量能指到 Actor 串行上下文、锁或 CAS；
不能靠 sleep 变长或删失败断言通过。

**已核实（2026-11-10）**：关服排空的「会不会命中」已有实测答案 —— `total=0` 是**正常形态**
（`TRANSPORT` 回滚时会话逐个关闭并落库，`OBSERVER` 阶段表已空），**不需要改 `LifecycleStage`**；
`total>0` 才是兜底命中（有会话没走正常关闭路径），现在打 WARN。证据与读法见
`mainserver/docs/lifecycle-and-concurrency.md` §7.6。**2026-11-10 补**：单次保存失败已改为**有界重试**（`UserOnlineSaveRetryQueue`：每条最多 3 次、
队列上限 1024 用户、只在「下次 save 之前」与「关服排空之后」重试；丢弃打 WARN 并计数）。
语义是尽力而为（进程崩溃时队列一起丢），要至少一次得持久化队列 —— 见
`mainserver/docs/lifecycle-and-concurrency.md` §9.3。

### T05：自有引擎分阶段替换

**前置**：T01–T04 的行为基线与接口归属已确定。

建议以真实纵向链路推进，不做全仓 import 替换：

1. 装配与配置：自有引擎能加载隔离工作区并正确回滚失败启动。
2. 连接、Session 与登录：会话身份、验证置位、重连、用户串行归属接通。
3. 协议与回包：cmd 映射、类型字节、长度、序号、错误响应、关闭原因逐项保持或显式迁移。
4. 事件、定时器、管理与观测：补齐应用生命周期调用，避免两套订阅者或定时任务重复执行。
5. 完整闭环通过后，删除外部引擎的启动接线及直接/传递依赖，移除临时适配代码。

过渡时优先用独立测试装配/独立进程比较两套实现；不要新增长期双引擎生产配置旋钮。
切换默认运行入口前取得确认，提供可恢复的旧部署/配置版本。

**验收**：T02 的完整基础链路在自有引擎上运行；协议固定向量、非法帧与连接生命周期通过；
解析依赖树、反射注册和运行类来源均不再落到旧引擎。
日志必须真实显示当前实现。仅仅删掉外部引擎的显式 dependency 不算退出成功。

**已完成部分（2026-10-30 → 10-31）**：

| 步 | 状态 | 判据 / 证据 |
|---|---|---|
| 1 装配与配置 | 完成（A/A0/R00） | 自有引擎起得来、9 段基础设施跑通、失败回滚有账本；`AppConfig` 与外部侧逐键等价；`platform-results/2026-10-30_step2-A`、`.../2026-10-30_R00` |
| 2 连接 / Session / 登录 | **完成（T05-D）** | `EngineUserExtension` 接管 `0_0`/`0_1`/`0_2`/`0_3` + 会话关闭；真实登录 → 断线清理 → 重连同 `userId`，退出码 0；`LANE_REGISTER_RUNS 1→2` 证明走的是 lane 而非 userjob；`platform-results/2026-10-30_T05-D` |
| 3 协议与回包 | 完成 | 登录回包与踢人通知统一走 `PbResponseSender`（自有实现按字段名搬到 protobuf-support 消息）；管理应答单独走 `AdminSupport`（管理帧没有 cmd 前缀，不能共用） |
| 4 事件 / 定时器 / 管理与观测 | **管理通道完成（C 步，2026-10-31）；事件与定时器已自有化；观测已接 GM（2026-11-23）** | 14 条 admin 命令两个引擎共用一份实现；自有引擎 `print_info` 回 `resultCode=1` + 真实计数、未知命令回 `UNSUPPORTED`；外部路径由 `XtAdminProbe` 覆盖。事件/定时器 → 自有 `LocalEventBus` / `ScheduleManagement` 族（2026-11-17/18 外部事件总线与调度退出）。观测 → `EngineCounterSink` 进程内聚合，`print_info` 输出 `counters.*`（2026-11-23，探针 `LAUNCHER_COUNTERS` 判据）。**剩**：`closeJobSession`、机器位置、假用户本地消费、RMI 注册四处仍是外部专属（归宿 RPC04/外部工程） |
| 5 删除接线与依赖 | **依赖侧已完成（2026-11-17/19）；入口已切自有引擎（2026-11-2x）** | `mainserver` 主源码 `com.legacy.*` import 与依赖树均归零（`archive/plans/done/dependency-exit.md`）；外部事件总线 / 调度 / 监控栈 / 缓存 / DB / Redis / 协议层全部换成自有实现。**入口**：`ServerLauncher` 只起自有引擎（没有引擎选择参数；回滚 = 用旧部署产物，见 `mainserver/docs/own-engine-deployment.md` §6）。**剩**：`server/` 目录是否可完全移出仍需一次「移走 server/ 再构建」的验证（属 T07） |

**D 步已完成（2026-11-02）**：生产入口能起整套服务并跑通
「真实登录 → 管理命令 → 受控关服 → 基础设施逆序回收」（`platform-results/2026-11-02_T05-D2/`）。
**入口切换已于 2026-11-16 完成并收敛为单一引擎**（回滚 = 用旧部署产物，见
`mainserver/docs/own-engine-deployment.md` §6）。

**仍缺的验收项**：玩法扩展（`zz.*`）迁入自有引擎的评估。

### T06：逐项替换外部依赖

每批只替换一条能力链。顺序以 T00 得到的依赖图决定，不能仅按 import 数排序。

建议批次：

- 协议支持：与 T05 协调迁入自有 protobuf-support，守住线上字节契约，不以改包名代替协议验证。
- 工具/事件/缓存：只重写或引入有授权的实际需求；核对订阅优先级、同步异常传播、
  缓存淘汰回调及对象所有权，不能只凭同名 API 判断等价。
- 用户/区服/时间模型：User 与本地运行状态留 mainserver；跨服务器共用的区服目录、
  合服映射、战区快照按 M01/M02 放入 misc。时间工具与领域时间分开；
  不把整个 pjc5-misc 搬到 base-util 或新 misc。
- 数据访问、计数器、对象存储：优先有授权的成熟组件与小适配器，
  保留 SQL/事务/分库路由/一致性/失败契约；不要自行发明通用 ORM。
- Redis/RMI/用户任务：先梳理对端与交付语义、超时、重试、幂等、顺序、序列化兼容，
  再按 `platform-refactor-plan-10-rpc.md`（§10）的 gRPC 候选方案逐链路替换。跨进程协议变更必须有对端迁移方案，不能假定对端同步升级。
- 实名、防沉迷、热更、监控：业务服务接入与通用机制分开；不支持时明确失败，
  不以允许所有用户、返回空数据或忽略热更请求替代实现。

**验收**：每批有旧/新契约对照、异常路径验证、移除依赖后的编译与集成结果；
禁用构件及类型不从传递依赖回流。持久化格式变更必须另附数据迁移和回滚边界。

### T07：结构、可独立构建与交付

工作：

- 清理无消费方的预留依赖；父 pom 管理共有版本，子模块声明实际依赖，不扩大底层依赖面。
- 新增并登记 mainserver 模块规则；按职责补包文档及结构守卫。
  不为「每包必须多几个类」这样的指标移动类型。
- 对 mainserver 的 JPMS 可行性用真实 jar 和 jdeps 检查；
  能做则按必要 exports/opens 落地，不能做则列出具体阻塞与解除条件，不盲目全导出。
- 协议资源、配置、驱动和工作目录显式化。windowbench 的自有引擎测试应使用自有测试样例；
  对外部业务服的兼容验证隔离运行，不能因恰好发现 server 产物才通过。
- 在新的构建目录与独立 Maven 本地仓库验证，不删除用户现有缓存或 server 源码。
  如需下载依赖，先确认授权和仓库访问条件。
- 对实际发行内容生成来源/许可清单；未经确认的源码或构件不得被宣称属于自有商业授权。

**验收**：完整聚合构建与关键集成测试通过；去掉 server 源码和私有构件缓存后，
自有构建链仍可复现。发行目录能按文档启动、停止、诊断配置错误；
是否可以分发由授权核实结果决定，不由「在 game-platform 下」决定。

**完成状态（2026-12-26）**：已完成并归档至 `archive/plans/done/t07-independent-delivery-2026-12-15.md`；
最终发行验收证据见 `platform-results/2026-12-26_t07-release-acceptance/`；全工程运行期日志已异步化，
许可清单 118 构件，MariaDB LGPL-2.1-or-later 合规材料已随包补齐（最终法务签认按发布流程完成）。

### T08：真实平台容量与性能验证

**前置**：语义与资源所有权稳定，启动/请求/关闭正确性已经通过。

工作：

- Windows 测 NIO 正确性；WSL 只验证 epoll/reusePort/GRO 等 Linux 能力正确性。
  不用 WSL 吞吐推断原生 Linux 性能，不重复实施已经落地的 Linux 能力。
- 原生 Linux 按相同 JDK、配置、协议、数据集、连接数、预热与稳态条件建立新基线。
- 分清 transport、Actor、DB/Redis/RMI 下游瓶颈；记录 offered/completed、
  错误、拒绝、队列、延迟、CPU、线程、堆/直接内存、GC 等有明确定义的指标。
- 容量配置根据观测决定，不用猜测值去修改生产配置。
- 每次执行归档命令与元信息、机器可读原始记录、完整报告、结论与局限；
  HTML 离线可读，不用 CDN。

**验收**：报告说明测试环境、稳定窗口、资源约束、误读边界与可复现命令。
性能门槛由首轮原生基线与业务目标共同确定，本任务书不虚构吞吐目标。

## 5. 多模型协作与交付规则

建议一个协调者维护任务状态和公共接口，一名执行者一次接一个任务；
需要第二个模型时，给它独立的只读核查或不相交文件范围，不把整棵 game-platform 同时分给多模型改。

共享写入热点必须串行：`game-platform\pom.xml`、engine-api 公共契约、mainserver 登录链、
windowbench parity 清单、使用手册与模块规则文件。
同一工作目录不得同时运行 Maven 编译、清产物或敏感性注入。
不要上传私有源码、配置、凭据或数据库数据到外部服务；其他模型应在用户授权的环境内工作。

每项交付必须包含：

| 项目 | 要求 |
|---|---|
| 实施范围 | 任务编号、基线标识、允许/实际修改文件 |
| 关键决策 | 复用/新增/移除什么，原因，用户确认记录 |
| 行为影响 | 默认值、配置、协议、数据格式、线程/所有权、错误路径 |
| 验证证据 | 命令、真实退出码、用例/进程结果、日志位置、敏感性验证与恢复结果 |
| 未完成 | 阻塞、未验证假设、下一步，不得伪装成已完成 |
| 恢复方式 | 对应本批的备份/版本；数据库变更另写兼容与回滚限制 |

状态仅用：未开始、核查中、实施中、验证通过、阻塞。
「已修改」不等于「验证通过」。已通过任务除非有新证据，不重新推进。

## 6. 执行环境与验证纪律

规则入口：

- 仓库当前提供的全局约定。
- `game-platform\actor-virtual\copilot-instructions.md`
- `game-platform\actor-pool\copilot-instructions.md`
- `game-platform\engine\copilot-instructions.md`
- `game-platform\windowbench\copilot-instructions.md`
- `game-platform\README.md`、`docs/reference/user-guide.md`
- `archive/module-docs/mainserver/external-dependencies.md`：仅作历史盘点，冲突以本轮源码证据校正。

PowerShell 构建前置（每次新 shell 设置；执行者先确认该 JDK 路径仍存在）：

```powershell
$env:JAVA_HOME='<JDK25_HOME>'
$env:PATH="$env:JAVA_HOME\bin;$env:PATH"
Set-Location '<repo>\platform'
mvn -B -o -pl mainserver test
if ($LASTEXITCODE -ne 0) { throw 'mainserver tests failed' }
```

有跨模块变更时用聚合构建覆盖依赖；完整里程碑验证：

```powershell
mvn -B -o install
if ($LASTEXITCODE -ne 0) { throw 'game-platform install failed' }
```

离线依赖不足应明确报告，不以无关缓存或手工 classpath 替代 Maven 验证。
上述命令不是本次执行结果。启动命令须由 T02 根据实际装配产出，不在这里猜测配置参数。

硬性要求：

- 原则上只改 game-platform；server 保持参考来源，确需修改先确认。
- 不批量改注释、不用 shell 回写 Java、不用正则批量改包名代替 IDE 重构。
  Java 注释用中文说明原因/边界，使用 Javadoc/HTML，不写 Markdown 或无来源的实测数字。
- 并发代码使用明确的状态所有权与显式锁；失败必须可见。
- 加密默认关闭；显式配置后必须生效，配置错误不得静默回退明文。
- 修改配置键、默认值、启动文案、线上字节格式，同步 README 和 user-guide。
- 修改 windowbench 的相同文件导致新分叉时，更新 parity 登记与 README 数字；
  不关闭守卫，不重复登记本来就已分叉的文件。
- 先运行最小相关验证；结构性调整按仓库规则跑全量。
  修改一个注释文件后按仓库要求编译；涉及 Javadoc 链接时确保 install/doclint 能覆盖。
- 缺陷注入必须可编译，确认测试确实执行并失败；恢复后刷新源码时间或清理本批精确的
  classes 路径，再确认真实重编译。禁止删除整个工作区或广泛清理共享缓存。

## 7. 可直接交给其他模型的开场提示词

```text
改造目录是 G:\c5001D_JDK21\game-platform；server 仅供参考，不修改。
先读 docs/plans/todo/platform-refactor-plan.md 与目标模块的规则。

本轮仅执行任务 R00（§4.2）；不要开始其他任务，不要批量重构。
T05-A0/A 已有历史证据，不要从头复做 T00，也不要把 A 当成完整业务迁移完成。
以磁盘源码和本轮运行结果为准，历史交接文件和文档数字只是线索。
先确认源码范围与可恢复来源，按 §4.2 收尾临时监控、探针退出与部分启动失败清理。
若文件被其他模型修改，停止写入冲突文件并报告，不覆盖、不猜测。
只处理本任务范围；不要顺手修改 actor/windowbench 的无关问题。
授权不清的第三方代码不得继续扩大复制或发布范围。
交付时给出文件清单、命令与退出码、证据路径、未完成项和下一任务的前置条件。
完成 R00 后停止，等待分配下一项。
```

后续任务沿用该提示词，把 R00 换成目标任务编号，并附已通过的前置任务记录。
不要给执行模型一句「把整个 game-platform 重构完」：每次交付必须小到能够核查行为、归因失败并恢复。


## 分卷索引（2026-12-11 拆分）

本文档按顶层章节拆分为多个文件，**章节编号保持不变**（引用「§10」「§13.4」时按编号对应到下表）。
主文件保留 §1–§7（总体结论、事实核对、模块边界、任务依赖与 T00–T08、协作规则、验证纪律、开场提示词）。

| 章节 | 文件 |
|---|---|
| §8 Misc 与通用战区 | `platform-refactor-plan-08-misc-warzone.md` |
| §9 旧内容清理与功能精简 | `platform-refactor-plan-09-cleanup.md` |
| §10 服务器间通信（gRPC） | `platform-refactor-plan-10-rpc.md` |
| §11 第三方依赖升级 | `platform-refactor-plan-11-dependency-upgrade.md` |
| §12 条件触发的扩展路线 | `platform-refactor-plan-12-extension-roadmap.md` |
| §13 自有 GM 与物品系统 | `platform-refactor-plan-13-gm-and-item.md` |

各分卷的当前状态见 `plan-status.md`。
