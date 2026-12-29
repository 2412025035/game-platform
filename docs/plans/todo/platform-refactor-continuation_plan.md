# 任务书继续推进计划（2026-12-17 对账）

> **现行状态（2026-12-29）**：2026-12-17 的推进计划与第一批记录（§8）；阶段 2–5 剩余项归入 `docs/plans/todo/platform-refactor-plan.md` 长期主线（placement/排空边界、C02/S02、T08 未结项），本文不再单独排施工位。

## 1. 仓库研究结论

### 1.1 任务书主线的真实位置

以磁盘源码和 `archive/history/plan-status.md` 为准，不按 `platform-refactor-plan.md` §4.1 的旧描述重复施工：

- R00、C01/S01/DEP01、M01/W01/RPC01 设计已完成。
- M02、W02/W03 主体、RPC02–RPC04、T06 外部依赖退出、自有引擎入口切换均已有落地和验收证据。
- RPC05 所指的旧 RMI/userjob 路径在现行源码与状态登记中已删除；需要的是最终对账和状态回写，不是再设计一套迁移。
- C02/S02 还剩最终命名与领域残留清理：
  - `MyResourceRoot` 已改名为 `ResourceRoot`，该改动已在提交 `e6d9282` 中；2026-12-15 定向运行 `ConfigCachesTest` 2 条、`SourceHygieneTest` 7 条，共 9 条通过。
  - 生产源码中仍有公开 API `MyByteBuffer`、私有 `AdminHandler_CommandLine.MyWriter`。
  - `constant/VersionKey.java` 在全仓文本检索中只有自身引用，可作为独立的小清理候选，但删除前仍需检查配置、反射和资源中的类名/字段名。
  - `UserPropKey` 仍有大量旧玩法常量，但键可能参与持久化或被外部模块按名消费。不能按“本仓库零引用”直接删除。旧的 `ZoneResourcePropKey` 已不存在，任务书和盘点文档中的规模描述只具历史意义。
- T07/DEP03 已于 2026-12-15 在无 `server/` 源码、独立本地仓库的副本上跑通 25 个 reactor 项目的 `install`。剩余不是重做独立构建，而是：
  1. ~~POM 在 12-15 后又有变化，最终需复跑~~（**2026-12-26 已完成**：全聚合 `mvn -B -DskipTests package` 29 个 reactor BUILD SUCCESS）；
  2. ~~`mainserver` 若单独分发，补 jar 内许可副本~~（**2026-12-26 已完成**：`META-INF` 含 4 个许可文件）；
  3. ~~从实际发行目录完成启动、停止、配置错误与诊断验收~~（**2026-12-26 已完成**，已归档 `archive/plans/done/t07-independent-delivery-2026-12-15.md` §7）；
  4. LGPL 分发合规：开发侧已按方案 A 补齐 `mariadb-java-client`（LGPL-2.1-or-later）材料（`LGPL-2.1.txt`、`THIRD-PARTY-SOURCES.md`、3.5.11 源码包随发行包与 jar `META-INF/` 附带），最终法务签认按发布流程完成；`jna` 已随 MariaDB 3.5.11 退出，Spring Boot 模块已改 Log4j2 + Disruptor 全异步，logback 退出。
- T08 尚未开始，且其前置条件是语义、资源所有权和发行形态稳定。

### 1.2 不能直接覆盖的并行工作

当前工作区有大量未提交的防刷号相关改动，且状态在多次查看间仍在变化：

- `engine-api` 的 `CmdRequestGuard`，`engine` 的 `ExtensionManager`、`CmdRequestDispatcher`；
- `loginserver` 的限流、设备识别、配置与测试；
- `mainserver/risk` 下多批新增、删除、暂存后又修改的文件；
- 新出现的顶层 `risk/` 模块及根 `pom.xml`、`mainserver/pom.xml` 改动；
- `extension.yaml`、`UserExtension`、`ZoneFeatureActorRuntime`、`PlatformWriteModes`、`db/schema/20-user_z.schema.sql` 等共享文件。

其中 `AD` 状态表示文件曾加入暂存区、随后又从工作区删除，可能正在进行包迁移。**不能擅自 `reset`、`stash`、提交、恢复删除或批量改名，也不能把这些文件当作 C02 的普通背景。**

### 1.3 T08 前仍需关闭的正确性风险

`archive/history/plan-status.md` 第三节第 5 条登记了两个与 T04/T08 直接相关的边界：

1. `PlacementRuntime.resolveLocalFences` 在新快照缺少某单元时也会解除本地自裁；随后 `decisionOf` 对缺失单元返回 `UNKNOWN`，写闸和登录闸按现有约定可能放行。必须先区分“静态部署没有 placement 数据”“快照尚未就绪”“动态分片权威删除该单元”，不能一律放行或一律拒绝。
2. `DrainCoordinator` 目前主要依据在线人数和全局刷库判断排空，未显式等待已通过归属检查、仍在离线锁或调用线程中执行的写。需要用确定性并发测试验证 `FLUSHED` 后是否还有这类写落入缓存。

另有一项较低优先级的审计缺口：`RECLAIM` 的操作者/审批证据尚未完整进入游戏服侧命令与流水。它属于可靠投递 §3.2.4 ③，可在上述两个数据安全边界之后单独处理。

## 2. 本计划的边界

本计划只收口 **`platform-refactor-plan.md` 主线剩余事项**，不自动吸收防刷号、支付、登录网关、邮件、GM/物品等新专项的全部后续需求。那些专项仅在以下情况进入本计划：

- 其未提交改动使主线无法构建或无法安全修改；
- 其边界直接阻塞 T04/T08；
- 用户明确把对应专项优先级调到主线之前。

每次只交付一个可独立核查、可恢复的小批次；不在一轮内同时做防刷号、公开 API 改名、POM 升级和性能优化。

## 3. 实施步骤

### 阶段 0：确认 WIP 归属与可写范围（动手前闸门）

1. 由用户确认防刷号改动是否仍由其他会话写入，以及本会话能否修改相关文件。
2. 只读记录当前 `git status`、根 POM 模块列表和 `mainserver/risk` 与顶层 `risk/` 的实际源码归属；不整理暂存区。
3. 若其他会话仍在写：
   - 本会话只做只读核查、文档规划和与其文件不相交的小项；
   - 不改 `pom.xml`、`engine` 请求分发、`UserExtension`、`extension.yaml`、`PlatformWriteModes`、`20-user_z.schema.sql` 等热点。
4. 若用户确认由本会话接管：
   - 先确认包迁移是否完成、POM 是否同时保留两套 `risk` 源码；
   - 先编译并运行该专项现有测试，区分“进行中的半成品”与“已完成未提交”；
   - 修复仅限恢复其自身可编译/可测，不借机制定新的防刷号规则；
   - 在用户明确要求提交前不创建 commit。

**第一批在未获得上述确认时停止写代码。**

### 阶段 1：建立当前基线并回写失真的总表

1. 使用本机 JDK 25：
   `C:\Users\dell\.jdks\ms-25.0.4.1`。
2. 在 WIP 不再变化后运行聚合编译/测试；不使用 `clean`，避免与其他会话的 `target` 清理互相干扰。
3. 保存命令、退出码、各模块测试数与失败清单。环境跳过和真实库跳过必须分别列示，不能写成全量通过。
4. 只更新已经核实的状态：
   - `archive/history/plan-status.md` 顶部“最后核对”和对应行；
   - `docs/plans/todo/platform-refactor-plan.md` §4.1 中已明显过期的 M/W/RPC/T07 描述；
   - RPC05 按“旧 RMI/userjob 已删除”核对后标记，不再保留“等待 userjob 六步退出”的旧指令。
5. 若聚合基线失败，先归因到具体 WIP 或既有专项，不在同一批里做无关清理。

### 阶段 2：关闭归属与排空两个正确性闸门

先做 characterization test，再改实现：

1. **placement 缺失语义**
   - 为“无 placement 模块的静态模式”“快照为空/未就绪”“快照就绪但单元缺失”“单元从存在变为缺失”“旧 owner 与更高代次”分别建立用例。
   - 明确缺失记录是否是权威归属结论；若不是，动态 placement 模式应保持 fence 或 fail closed。静态模式不能被误伤到无法登录/写物品。
   - 修改 `PlacementRuntime`、`UserItemWriteGate`、`LoginPlacementGate` 及必要的快照来源标记；同步 `lifecycle-and-concurrency.md`、`storage-modes.md` 或可靠投递设计中的前提。
2. **排空与在途离线写**
   - 找出“通过写闸 → 离线锁/调用线程 → 修改快照 → flush”的全部入口，确定唯一的在途操作计数或执行屏障。
   - 关服/移交顺序明确为：拒收新写 → 等待或有界取消已接受调用 → 最终 flush → `markFlushed` → handover/local fence。
   - 用可控锁/屏障做并发注入，不依靠 `sleep` 或加长等待。覆盖超时、写失败、重复关闭和移交竞态。
3. 跑 `mainserver` 相关测试与全量回归；按仓库要求对关键守卫做可编译的 1:1 缺陷注入并恢复。

这一阶段的产物是确定性的状态所有权证据；若需要改变“缺失即放行”的既有产品语义，先提交具体选项让用户确认。

### 阶段 3：C02/S02 小步收尾

按风险从低到高拆批，不做全仓批量替换：

1. **C02-a：无持久化/协议影响的清理**
   - 删除前再次确认 `VersionKey` 没有反射、配置或资源引用；若无，删除该零引用类。
   - 将 `AdminHandler_CommandLine.MyWriter` 改为职责明确的私有名称。
   - 检查并更新相关包文档与现行说明，历史盘点保留原类名作为证据。
2. **C02-b：`MyByteBuffer` 公开 API 改名**
   - 建议改为 `ByteBufferView`，因为它是对底层字节缓冲的读写视图；最终名称在实施前确认。
   - 使用 IDE 重构覆盖所有 import、Javadoc、测试与 windowbench parity 登记；不改线格式、方法行为或模块边界。
   - 单独跑 `engine-api`、`engine`、`engine-demo`、`windowbench` 及使用方测试。
3. **C02-c：`UserPropKey` 证据化治理，暂不直接删**
   - 先定位用户属性的真实持久化形式，再申请只读查询实际出现过的 key，并向外部玩法模块维护者核对按名引用。
   - 取得证据后才分“基础层保留 / 玩法迁移 / 可删除 / 永久兼容”四类；新增消费者登记守卫。
   - `ArmyId=0`、协议数字、枚举序号、数据库列名和 Redis key 不为了“去旧词”而改。
4. 若无法取得真实数据或外部模块清单，本项保持阻塞，并在 `archive/history/plan-status.md` 写明所需输入，不把“未删除”误报为 C02 全部完成。

### 阶段 4：T07/DEP03 最终发行验收

1. 根 POM 在 12-15 后已有变化，重新核对依赖树、运行期构件清单和许可清单；不需要为“最新版本”而升级全部依赖。
2. 确认 `mainserver` jar 是否单独分发：
   - 是：按父 POM 既有约定补 `META-INF` LICENSE/NOTICE 及所需许可文本；
   - 否：在 T07 记录“不单独分发”的适用范围，并确认发行包仍带完整许可。
3. 从 assembly 产出的实际目录，而不是 IDE 或 `target/classes`：
   - 按 `docs/reference/user-guide.md` 准备显式工作目录与配置并启动；
   - 用真实管理/登录探针确认就绪，而非只看端口；
   - 验证 `print_info`、受控关服、基础设施逆序回收和进程退出；
   - 至少验证缺驱动、错误数据库配置、端口占用三类启动失败有可诊断信息且无残留进程；
   - 按文档执行停止流程，确认无需手工 kill。
4. 将命令、退出码、发行包摘要、日志和局限写入带日期的 `platform-results`，并更新 `archive/plans/done/t07-independent-delivery-2026-12-15.md` 与 `plan-status.md`。
5. LGPL/JNA 合规确认单列为“发布前外部阻塞”，测试通过不表示法务批准。

> **2026-12-26 完成记录**：阶段 4 已完成。`mainserver` 增加 `dist` assembly（实际发行目录）与 jar 内 `META-INF`
> 许可副本；从 `mainserver-1.0.0-dist.zip` 解压后的目录完成启动判据、`0_0` 登录、`print_info`、受控关服与逆序回收，
> 以及缺驱动 / 错误数据库 / 端口占用三类失败（均退出码 1、无残留进程）；同时修正了扩展顺序
> （`RoomExtension` 必须在 `PeerExtension` 之前）、启动失败退出码与一处 javadoc 构建阻塞。
> 证据：`platform-results/2026-12-26_t07-release-acceptance/`，细节见 `t07-independent-delivery-2026-12-15.md` §7。
> `jna` 已随 MariaDB 3.5.11 退出；全工程运行期日志已异步化（Log4j2 + Disruptor / windowbench AsyncAppender）；MariaDB 驱动 LGPL-2.1-or-later 开发侧合规材料已补齐并随发行包附带，最终法务签认按发布流程完成。T08 尚未开始。

### 阶段 5：T08 容量与性能验证

只有在阶段 2、4 完成且原生 Linux 环境可用时开始：

1. Windows 只验证 NIO 正确性；WSL 只验证 epoll/reusePort/GRO 等能力正确性，不用 WSL 数据推断原生 Linux 性能。
2. 原生 Linux 使用固定 JDK、配置、协议、数据集、连接数、预热和稳态窗口，建立首轮基线。
3. 分清 transport、Actor、DB/Redis/peer 下游瓶颈；记录 offered/completed、错误、拒绝、队列、延迟、CPU、线程、堆/直接内存和 GC 的定义与原始数据。
4. 不预设线程数、Actor 容量或吞吐目标；首轮报告给出环境限制、稳定窗口和可复现命令。
5. 归档机器可读原始记录与离线可读 HTML；完成后更新任务书 T08 和 `plan-status.md`。

### 可并行的只读评估，不直接实施

- **T05 玩法扩展评估**：盘点 `zz.*` 的真实扩展点、外部玩法源码/制品和消费方，输出“迁移 / 保持外部玩法包 / 明确不支持”的逐项结论。没有玩法模块清单和迁移授权前，不把玩法实现搬回 `mainserver`。
- **战区 Redis 存储**：只有出现“MySQL 不适用且明确要求 Redis”的部署需求时实施；现有 MySQL/JDBC 适配已可满足当前主线，不为完整性预建。
- **外部指标后端**：先选定后端与协议；当前进程内聚合加 GM `print_info` 是已声明的能力边界，不用假数据补“完成”。

## 4. 涉及文件与模块

- 状态与记录：`archive/history/plan-status.md`、`docs/plans/todo/platform-refactor-plan.md`、`archive/plans/done/t07-independent-delivery-2026-12-15.md`。
- 归属/排空：`mainserver` 的 `zone/placement`、`user/item`、`user/login`、`user/record` 及相关测试；具体文件由阶段 2 的调用链核查确定。
- C02：`engine-api` 的 `MyByteBuffer` 及全部使用方、`mainserver` 的 `AdminHandler_CommandLine`、`VersionKey`、`UserPropKey`。
- T07：相关模块 `pom.xml`、assembly/dist 资源、`THIRD-PARTY-LICENSES.md`、`docs/reference/user-guide.md`。
- 不主动修改：防刷号、登录限流、支付、邮件、GM 审批等 WIP/专项文件，除非阶段 0 明确授权且当前批次就是修复其基线。

## 5. 验证策略

- 每个小批先跑最小相关测试，再跑受影响模块及 `-am` 上游构建；跨模块改名后跑聚合测试。
- 测试统计以 Maven 实际输出和退出码为准；`-DskipTests`、缺库跳过和未运行都必须明确区分。
- 并发/归属守卫按仓库规则做可编译的 1:1 缺陷注入，确认新用例确实失败，再恢复并重编译。
- 不用删除断言、放宽守卫、增加 sleep、清理整个工作区或共享 Maven 缓存换取通过。
- 不提交 Git commit，除非用户另行明确要求。

## 6. 风险与回退

| 风险 | 处理 |
|---|---|
| 其他会话同时改文件，造成覆盖或构建结果不可归因 | 阶段 0 未确认前不写热点文件；发现内容继续变化立即停止并报告 |
| `AD`/未跟踪文件是未完成的包迁移 | 不恢复、不删除、不纳入本批清理；由所属会话或用户确认 |
| 缺失 placement 记录被误判为可写，或一刀切拒绝导致全服无法登录 | 区分静态、未就绪、权威删除三种状态；先用 characterization test 固定现状，再按明确决策修改 |
| 排空修复引入关服卡死或误拒正常写 | 使用有界等待、失败可见和重复关闭测试；保留超时与强制关闭证据 |
| 删除 `UserPropKey` 导致老属性静默丢失 | 无真实 key/外部消费证据不删；持久化名不做美化 |
| `MyByteBuffer` 改名波及协议和 windowbench parity | 独立批次、IDE 重构、全使用方编译和字节/协议测试，不改方法行为 |
| T07 并发构建删除彼此 `target` | 不跑全仓 `clean`；必要时按既有做法把临时构建目录指向本批专属位置 |
| 性能环境不具备或数据集不真实 | T08 标记阻塞并写明缺项，不用 WSL/空库结果冒充生产容量结论 |

## 7. 建议批准后的第一批

只执行 **阶段 0 的确认 + 阶段 1 的基线/状态对账**，随后汇报：

- WIP 文件归属和是否仍在变化；
- 当前能否编译、测试，失败属于哪条专项；
- 可安全修改的文件范围；
- 经核实的任务书剩余项与更新后的状态表。

第一批结束后暂停，再决定先做阶段 2 的数据安全边界，还是先做阶段 3 中不相交的 C02-a 小项。

## 8. 第一批执行记录（2026-12-17）

- 防刷号 WIP 已由其他会话提交为 `281abf6`（`feat: 新增风控共享策略层及相关基础设施`），
  开跑前代码无未提交修改；未触碰另外三份未跟踪的新规划文档。
- 等待另一会话的 `mvn -pl mainserver -am -DskipTests install` 结束后才启动本批 Maven。
- `mvn -B -o test` 退出码 0，26 个 reactor 项目全部成功；surefire XML 汇总为
  695 套件、4207 条、0 失败、0 错误、140 跳过。
- 证据：`platform-results/2026-12-17_continuation-baseline/00-summary.txt`、
  `01-aggregate-test.log`、`02-module-test-totals.csv`。
- 已在 `docs/plans/todo/platform-refactor-plan.md` §4.1 增加优先于历史表格的对账，
  并更新 `archive/history/plan-status.md` 顶部与总体任务书行。
- 下一步按原计划暂停，等待选择「placement/排空风险」或「C02-a 低风险清理」。
