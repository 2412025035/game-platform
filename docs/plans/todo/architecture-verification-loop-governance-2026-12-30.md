# 架构解耦与验证回路治理规划（第 6 项）

> **定位 / LLM 导航**：针对「架构与验证回路固有成本」的分阶段治理规划（P0–P3）。不抢 P1 守门线性链（`docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §3），只做与之一致的前置/并行治理。
> **状态**：🚧 进行中（2026-12-31 评审收敛）：P0-1、P0-2、P2-1、P2-4、P2-5 已实施并验证；P1-1 最小版（顺序断言 + 重复 id fail-closed）待实施；P1-2/P1-3/P1-4/P1-5 与 P0-3/P0-4 按 §5 解冻条件在 M2 收口后启动。
> **目录**：§1 现状与目标 → §2 边界原则与不做 → §3 分阶段任务 → §4 验收判据与守卫 → §5 排期与解冻条件。

## 1. 现状量化与目标

第 1/3/4 项已把「文档噪声、影子规则、检索索引、跨平台验证入口」收敛；剩余拖累来自代码物理结构与反馈回路本身。评审后保留的事实基线：

| 维度 | 实测事实 | 对 LLM 的直接影响 |
|---|---|---|
| 体量 | 根 `pom.xml` 24 个直接模块，`tools` / `games` 下 6 个子模块（30 个 reactor 工程）；`src/main` 2004、`src/test` 1004 个 `.java` | 单次检索/理解必须跨多个模块与包名，上下文易被打满 |
| 单体组合根 | `mainserver` 515 main / 246 test，9 个内部依赖；其中玩法装配 44 文件（`module.*` 40 + `game.doudizhu` 4），仅 4 文件是斗地主专属 | 改一处业务要 mental-model 游戏服组合根 |
| 包名二义性（**已解**） | P0-1 前 `com.zyd.game.gameserver.module.doudizhu` 同时存在于 `mainserver` 与 `games/doudizhu-room`；`com.zyd.game.gameserver` 前缀横跨 3 个 jar | 符号跳转出现「同名包不同 jar」；P0-1 后全仓 241 个包、跨 jar 同 FQN = 0 |
| 依赖倒置 | `ops-toolkit` 编译依赖 `mainserver`，`tools/sql-console` 编译依赖 `ops-toolkit` → 离线 SQL 控制台传递拉入约 70 个 jar / 26 MB | 离线工具与线上组合根强绑定，编译/打包链被放大 |
| 显式装配（**刻意保留**） | `mainserver/src/main/resources/mainserver-config/extension.yaml` 14 个扩展按 id + FQCN 顺序敏感初始化；`@ListenCmdPbRequest` 19 文件 / 41 处；`GamePlugin` 经 `META-INF/services` 在 3 处被 `ServiceLoader.load` 发现 | 列表顺序即语义，LLM 可静态追踪；不做自动发现/拓扑排序（见 §2） |
| 回路时延 | L2 `node scripts/run-mvn-quiet.mjs test` 5223 运行 / 0 失败 / 2 跳过（2026-12-30 基线 `scripts/verification-baseline.json`），依赖本机真实 MySQL 与 Redis；全量须串行 | 每轮试错反馈约 10–12 分钟；P2-1 已消除「改底层只建局部仍跑旧 jar」的假成功 |

**目标（评审收敛后）**：

1. 全仓不存在同一 FQN 包跨 jar；`mainserver` 口径统一为「游戏服组合根：不含玩法纯规则，含游戏服内玩法入口与通用玩法装配」。
2. `extension.yaml` 的 5 条顺序约束由测试断言守住，新增玩法不改测试；重复扩展 id 启动期 fail-closed，不静默去重。
3. 离线工具不再编译依赖 `mainserver`；`ops-toolkit` 与 `mainserver` 的共享逻辑下沉到共用底层，依赖方向单向（M2 后）。
4. 验证回路分层：`upgrade` / `fast` / 真依赖 fail-closed / 基线校准已就位；L2 保持真库真 Redis 且不放宽任何门禁。

## 2. 边界原则与明确不做

遵循 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §1.1–§1.2 与 `docs/current/decisions.md`：

- **单一语义**：目标边界成为唯一语义，禁止「新路径 + 旧路径开关」「默认回落」「兼容垫片」；迁移只允许 §1.2 的三种带终点机制。
- **不降门禁**：不加任何「轻负载/跳过 DB/内存替身」profile；`Assume`、`real-db-tests`、跳过白名单口径不放宽（`docs/current/verification.md` §3）。
- **不抢 P1 主线**：M2/M3/R1–R5 是正确性工程；本规划只处理结构、命名与验证效率，若与 P1 线性链冲突，P1 优先。
- **不做大爆炸**：不做 24 模块重新分片、不引入新构建工具、不拆出一堆 `api/impl/client/server` artifact、不把 `actor-virtual` 与 `actor-pool` 合并、不替换 `engine` 自有引擎。

### 评审明确「不做」（2026-12-31，避免制造大于收益的复杂度）

| 不做项 | 理由 |
|---|---|
| 玩法入口下沉 `engine` | `engine/pom.xml` 只依赖 `actor-virtual`/`engine-api`/`protobuf-support`/`base-util`，不认 `User`/区服/DB/Redis/RPC；下沉会产生 `engine → mainserver` 循环依赖或把 `engine` 变成第二个 `mainserver` |
| 玩法入口迁出 `mainserver` 到独立 `game-modules` | 组合根仍要接线（`extension.yaml`、`RoomManager`、proto/客户端号段），反向依赖 45 条 `mainserver` 内部类型会逼出转发层，**不能阻止 `mainserver` 随新玩法增长**；只有可独立部署的插件发现机制真正落地后才有意义 |
| `Extension` 的 `ServiceLoader` 自动发现 / `@DependsOn` / 启动期拓扑排序 | 14 个扩展 + 5 条顺序约束；拓扑排序会静默重排启动顺序，且要么让 `engine` 知道业务名、要么引入注解+依赖图+环检测框架；新增玩法要动 ~111 文件，yaml 加 1 行不是瓶颈 |
| `GameplayExtension` 抽象基类 / 命令注册自动生成索引 / 文件数扩张守卫 | 目前只有 `DoudizhuExtension` 一个玩法入口实例（4 文件、3 个纯胶水，通用层 `RoomGameCommandService` 已抽出）；为 1 个实例建抽象是过早优化；`@ListenCmdPbRequest` 是显式命令入口，动态分发更难追 |
| 静态守卫禁止新玩法落入 `mainserver` | 新玩法文件是必要增长，不是要拦的膨胀；守卫会逼出假抽象 |

**三层定位（现行口径）**：`engine`（传输/会话/扩展机制，不知道玩家与玩法）→ `mainserver`（游戏服组合根，含玩法命令入口与通用玩法装配）→ `games/doudizhu-room`（玩法纯规则与 `GameHandler` 插件，可跨服复用）。

## 3. 分阶段任务

### P0：包名与模块物理边界（消除符号二义性）

| 编号 | 任务 | 具体动作 | 验收判据 |
|---|---|---|---|
| P0-1 | 唯一 FQN 包名（✅ 已完成 2026-12-30） | `mainserver` 中 `com.zyd.game.gameserver.module.doudizhu` 的 4 个客户端入口类已迁至 `com.zyd.game.gameserver.game.doudizhu`（同步 `extension.yaml`、测试、部署文档），`games/doudizhu-room` 保留协议对应的 `module.doudizhu` | `fast mainserver -- '-Dtest=ServerLauncherEngineConfigTest,DoudizhuProtoContractTest,DoudizhuRoomIntegrationTest'`：21 运行 / 0 失败 / 0 跳过；跨 jar 同 FQN 包 0 个 |
| P0-2 | 玩法归属口径收口（✅ 已完成 2026-12-31） | 不迁模块：把 `docs/reference/development-index.md:30`、`mainserver/pom.xml:16`、`mainserver/src/main/java/com/zyd/game/gameserver/package-info.java:6` 统一为「游戏服组合根：不含玩法纯规则，含游戏服内玩法入口与通用玩法装配」，与 `docs/plans/todo/platform-refactor-plan.md` §3 一致 | 三处口径一致；`check-guards` 通过 |
| P0-3 | 打包名前缀越界（M2 后） | `ops-toolkit` 的 `com.zyd.game.gameserver.ops.*`（44 文件）迁至 `com.zyd.game.ops.*`；`tools/sql-console` 同步 import。消除 `com.zyd.game.gameserver` 前缀跨 3 个 jar | `com.zyd.game.gameserver.**` 仅存于 `mainserver`；`ops-toolkit` 不 import `mainserver` 业务包 |
| P0-4 | 静态边界守卫（M2 后） | 在 `scripts/check-guards.mjs` 增加「包前缀 → 允许模块」映射校验，基于 `src/main/java` 路径扫描，不依赖 Maven 编译 | 新增违规模块或双义包即红，CI/本地提交前必过 |

### P1：装配与 SPI 显式化（仅保留最小安全项）

| 编号 | 任务 | 具体动作 | 验收判据 |
|---|---|---|---|
| P1-1 | 扩展顺序断言 + 重复 id fail-closed | ① `ServerLauncherEngineConfigTest.bundledExtensionOrderKeepsItemBeforePlacementBeforePeer` 从 14 个 FQCN 精确清单改为断言 5 条真实顺序约束（`ItemStore < Peer`、`Room < Match < Peer`、`Room < Doudizhu` 等），新增玩法扩展不再改测试；② `ExtensionFactoryConfig` 重复 id 从 warn + 保留第一个改为启动期抛异常 | 调换有约束顺序或配置重复 id 即红；`fast mainserver -- '-Dtest=ServerLauncherEngineConfigTest'` 通过 |
| P1-1 原案 | 拓扑声明 / 拓扑排序 | **已撤回，不做**（见 §2） | — |
| P1-2 | 命令注册显式索引 | **不做**（`@ListenCmdPbRequest` 保持显式，见 §2） | — |
| P1-3 | SPI 单点装配 | **不做**（`GamePlugins.load()` 3 处发现是各部署单元的显式入口，收敛会新增跨模块依赖，见 §2） | — |
| P1-4 | 依赖倒置解除（M2 后） | 将 `ops-toolkit`/`tools/sql-console` 共用的 `DdlScope`/`DdlTargetDiscovery`/`DdlExecutor` 与资源库发现逻辑从 `mainserver.db.config` 依赖中解耦：下沉到 `data-support` 或独立 `ops-core`，`ops-toolkit` 删除对 `mainserver` 的编译依赖 | `mvn -pl tools/sql-console -DskipTests package` 传递依赖不含 `mainserver`/`engine`；离线发行包体积与 jar 数下降（实测记录） |
| P1-5 | 跨服测试依赖解耦（M2 后） | `crossserver` 测试范围依赖 `mainserver`（`crossserver/pom.xml:141-145`，`GameServerMatchFlowProbe.java:216`）；把该测试夹具接口下沉到 `misc`/`server-rpc`，删除 test-scope 反向依赖 | `crossserver/pom.xml` 无 `mainserver` 依赖；三服真多进程 E2E 仍通过 |

### P2：验证回路分层与提速（不牺牲真依赖门禁）

| 编号 | 任务 | 具体动作 | 验收判据 |
|---|---|---|---|
| P2-1 | L1 依赖准备配方（✅ 已完成 2026-12-30） | `scripts/run-mvn-quiet.mjs upgrade <module[,module...]>` 固化 `-pl ... -amd -Dmaven.test.skip=true install`，自动重建全部下游并打印 L1 定向提示；`docs/current/verification.md` 同步 | `upgrade actor-virtual`：BUILD SUCCESS（含 `engine`/`mainserver`/`crossserver`/`windowbench` 下游） |
| P2-2 | 测试切片索引（M2 后） | 为 `scripts/run-mvn-quiet.mjs fast` 增加按改动模块自动推导定向测试类的映射（不新增裁剪 profile，不跑上游模块测试）；当前 `fast` 已支持显式 `-Dtest` 定向 | 与 `docs/current/verification.md` L1 口径一致；典型业务改动反馈 < 3 分钟 |
| P2-3 | 并行化可行性评估（M2 后） | 先按测试类标注「是否共享固定端口/固定库表」，统计可并行比例，再决定是否启用 Surefire 分叉并行；**未做写隔离与端口消歧前禁止并行** | 输出可并行比例与阻塞清单；若启用并行，L2 真实计数、0 失败、写隔离与 `skipAllowlist` 全部保持 |
| P2-4 | 本机真依赖启动自动化（✅ 已完成 2026-12-30） | `scripts/run-mvn-quiet.mjs` 在 L2 与 `fast` 前探测真 MySQL（从 `gm/gm-db.properties` 解析，`QUIET_MYSQL_HOST/PORT` 可覆盖）与真 Redis PING（`-Dplatform.redis.endpoint` / `QUIET_REDIS_HOST/PORT` 优先），缺服务 fail-fast；`heavy` 同步升级为 PING | 指向不可达端口即 exit 1 并给出可操作命令，不产生误导性跳过（已实测 `-Dplatform.redis.endpoint=127.0.0.1:1`） |
| P2-5 | 基线校准机制（✅ 已完成 2026-12-30） | `node scripts/run-mvn-quiet.mjs baseline-calibrate [-- <log-path>]` 从全量日志的 `Maven Results` + 按类跳过摘要输出 `run`/`skipped`/`skipAllowlist` 草稿，不自动覆写基线；拒绝失败/错误日志与局部执行日志 | 输出草稿供人工核对原因并写 `comment`；`scripts/verification-baseline.json` 保持 5223/2 未动 |

### P3：守卫、防回退与文档同步（M2 后）

| 编号 | 任务 | 具体动作 | 验收判据 |
|---|---|---|---|
| P3-1 | 反回退守卫 | 在 `check-guards.mjs` 中把「双义包」「跨层编译依赖」纳入红线；失败输出违规文件与允许的模块/包名。原「ServiceLoader 多处加载」「未声明 cmd」两项已撤回不做 | 人为注入违规即红；现有代码 0 命中 |
| P3-2 | 现行口径同步 | 完成剩余 P0/P1 后同步 `docs/current/architecture.md`、`docs/reference/development-index.md`、`docs/plans/todo/platform-refactor-plan.md` §3、`docs/current/verification.md`；按 `docs/rules.md` §3 更新 `docs/plans/plan-active.md` 状态 | `node scripts/check-guards.mjs` 通过（含 ≤ 40 KB 现行层与 ≤ 60 KB 活动文档形态守卫） |
| P3-3 | 收口证据 | 每阶段按 `docs/current/verification.md` §4 在 `archive/reports/` 写证据（日期、环境、真依赖版本、命令原样、测试计数、静态守卫命中数），全部完成后按 `docs/rules.md` §4 收口 | 证据完整；`plan-active.md` 行移至 `archive/plans/plan-done.md` 薄索引 |

## 4. 全局验收判据

1. **包边界**：`src/main/java` 中无跨 jar 同 FQN 包（P0-1 已达成：241 包 / 0 重复）；P0-4/P3-1 守卫 0 命中。
2. **口径一致**：`docs/reference/development-index.md`、`mainserver/pom.xml`、`mainserver/src/main/java/.../package-info.java` 与 `docs/plans/todo/platform-refactor-plan.md` §3 对 `mainserver` 的定位一致（P0-2 已达成）。
3. **依赖方向**：`ops-toolkit`、`tools/sql-console`、`crossserver` 不再编译/测试依赖 `mainserver`；依赖图无环（M2 后）。
4. **装配可追踪**：`extension.yaml` 保持唯一显式顺序权威，5 条约束有测试断言；重复扩展 id fail-closed；`@ListenCmdPbRequest` 保持显式命令入口（P1-1）。
5. **验证不降级**：L2 `node scripts/run-mvn-quiet.mjs test` 运行数 ≥ 当前基线 5223、跳过数 ≤ 2、`skipAllowlist` 逐类一致；三类重型用例默认排除且 0 `Assume`；fail-closed / 写隔离 / 真库真 Redis 门禁零放宽。
6. **反馈提速**：保留 `upgrade` / `fast` / `baseline-calibrate` 的实测记录；P2-2/P2-3 若未达目标，保留实测与阻塞原因，不靠削减测试达标。

## 5. 排期、依赖与解冻条件

```text
已完成（低风险先行）：P0-1 → P0-2；P2-1 / P2-4 / P2-5；P1-1（顺序断言 + 重复 id fail-closed）
        ↓
M2 收口释放施工位后：P0-3/P0-4 → P1-4/P1-5（依赖倒置解除）
        ↓
P2-2 / P2-3（回路提速与并行化评估，仅在前述写隔离/端口实测后决定）
        ↓
P3-1/P3-2/P3-3（守卫收口与证据）
```

**解冻条件（重要）**：当前 P1 守门线性链步骤 2（M2 终态动态快照）正在进行（`docs/plans/plan-active.md` §一），M2/M3/R1–R5 是当前正确性主线。本规划的剩余项**默认挂起/触发**，在 M2 收口后才启动；§2 列出的「不做」项即使 M2 收口也不启动，除非出现可独立部署的插件形态或第二个玩法入口实例带来明确收益。
