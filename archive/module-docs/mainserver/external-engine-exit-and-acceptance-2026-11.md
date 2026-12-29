# mainserver 外部引擎退出进度与部署验收记录（2026-11-16 ～ 2026-12-26）

> **归档说明（2026-12-29）**：从 `mainserver/docs/own-engine-deployment.md` 迁出的外部引擎路径退出进度（原 §6.4，含第 ③–⑥ 步删除清单与判据）与验收记录（原 §9）；只读历史，不作现行口径。现行部署见原文档 §1–§5、§7–§8。

### 6.4 外部引擎路径的退出进度（2026-11-16 用户口径）

**这条路径是过渡件，不是长期资产。** 进度：

| 步骤 | 状态 |
|---|---|
| ① 入口下线（删引擎选择参数、缺省引擎常量与启动前置检查） | ✅ **已完成 2026-11-16** |
| ② 加「登录只走 lane」的守卫用例 | ✅ **已完成 2026-11-16**（`UserLoginLaneOnlyTest` 4 条） |
| ③ 删 userjob / RMI 整块 | ✅ **已完成 2026-11-16**（见下方「第 ③ 步实际删了什么」） |
| ④ 删外部 dbconnector 的 SPI（T06） | ✅ **已完成 2026-11-17**（见下方「第 ④ 步」） |
| ⑤ 删 `MyServerObserver`、`DevExtensionObserver` 与外部引擎测试样例 | ✅ **已完成 2026-11-17**（见下方「第 ⑤ 步」） |
| ⑥ 删外部引擎本体与 `compat/` 的外部实现 | ✅ **已完成 2026-11-17**（见下方「第 ⑥ 步」） |

**第 ③ 步实际删了什么**（2026-11-16，`mainserver/src/main/java` 的 pjc5 import 64 行 → **1 行**）：

- `user/MyRequestExecutor`、`user/job/*` 里除 `LocalUserJob` / `LocalUserJob4User` /
  `SimpleCannotDropLocalUserJob` / `SessionHelper` 之外的整块（worker 服务、本地消费、RMI 注册门面、监控埋点）
  （其中 `LocalUserJob` 一组三个类已于 2026-12-13 删除：它们的「可丢 / 不可丢」标记已无读取方，
  见 `archive/plans/done/rpc04-task-contract-design-2026-11-23.md` §9.3 的 P1）；
- 假人登录四件套（`GlobalFake...` / `LocalFake...` / `AbstractFake...` / `UserLoginParam4Fake`）
  与 `DefaultJobSessionIdentifier` / `LocalUserSerializableJob4CloseSession`；
- `rmi` 整包（`RMIProvider` / `RemoteZoneEventService` / `RemoteZoneEventRMIServiceImpl`）；
- 外部引擎专属的 5 个探针（`XtLoginProbe` / `XtLifecycleProbe` / `XtConcurrencyProbe` /
  `XtAdminProbe` / `XtStartupFailureProbe`）与 `DevMinimalServer.startFullStack`（「全栈」档）；
- `ResultConst` 改成自包含（不再 `extends` 外部的 `pjc5.misc.constant.ResultConst`），
  `HeartbeatDbManager` 换成自有 `config/HeartbeatDb`（键名/库组语义逐项相同）；
- 登录提示文案的登记从 `MyRequestExecutor` 移到 `UserModuleLifecycle.init()`
  （此前自有引擎从未登记过，失败提示一律是 `unknown` —— 顺带修掉）。

**第 ④ 步（2026-11-17）**：删 `monitor/ServerEngineMonitorFacade` 与
`META-INF/services/...IMonitorFacade`，并从 pom 去掉 `pjc5-misc` 与 `base-schedulermonitor`
（后者只做「四个计数 + 一个时间差」，已由自有 `SchedulerJobMonitor` 取代，指标键逐字保留）。
`LegacyConstantParityTest`（比对外部常量）随外部类一起删除。
判据达成：**pjc5 import 0 行**、`dependency:tree` 里 **0 个 `pjc5-*`**。

**第 ⑤ 步（2026-11-17）**：删 `MyServerObserver`（旧引擎的生命周期适配器）、
`DevExtensionObserver` / `DevServerObserver` / `DevMinimalServer` / `RunDevMinimalServer`
（旧引擎的冒烟测试样例，只用于跑 userjob 登录链）与 `DevMinimalServerTest` / `InfraStartupTest`；
`EngineLifecycleBridgeTest` 收窄为只测 `EngineServerObserver` 的钩子映射与无参构造。
自有引擎探针共用件（`LoginClient` / `AdminClient` / `OwnEngineWorkDir`）保留。

**第 ⑥ 步（2026-11-17）：旧引擎本体与 `compat/` 的外部实现一并删除。**

| 类别 | 具体 |
|---|---|
| 依赖 | pom 去掉外部引擎本体与它的 PB / JSON 协议构件（连带三条 `netty-all` 排除块）；`dependency:tree` 里外部引擎 **0 条** |
| 旧引擎的入口绑定 | 删 `user/UserExtension`、`admin/AdminExtension`。**注意：这不是「删掉客户端入口」** —— 它们只是<b>旧引擎那一侧的绑定</b>（外部引擎的 `Extension` 基类 + 外部请求监听注解 / 外部事件）。客户端能力本身仍在：`0_0`/`0_1`/`0_2`/`0_3` 由 `user/UserCommandListeners` 承接（`@ListenCmdPbRequest`，由 `EngineRuntimeExtension` 注册），15 条 GM 命令由 `admin/AdminCommandDispatcher` + `EngineAdminExtension` 承接。守卫用例 `admin/ClientEntryPointsTest` 钉住这两份清单 |
| 其他 | 删 `MyMsgSeqGenerator`（旧引擎的序号生成器，随会话适配器一起没有调用方） |
| 端口默认值 | `AdminSupport.NOT_INSTALLED` / `SessionCloser.NOT_INSTALLED` / `PbResponseSender.NOT_INSTALLED` —— 组合根漏装端口时**抛异常**并指名该调哪个方法（不再有「外部引擎默认实现」可回落） |
| 适配器 | 删 `compat/LegacySessions` / `LegacySessionAdapter` / `LegacyIdentifierAdapter` / `LegacySessionCloser` / `LegacyPbResponseSender` / `LegacyAdminSupport` |
| 会话身份 | `User` 不再 `extends` 外部引擎的 `SessionIdentifier`（只留 `engine-api` 那一种）；`UserImpl` 删掉外部 `login(Session,...)` 重载与 `UserSessionIdentifier` 的外部分支；`UserConst` / `SimpleUserWithProp` / `ProbeSessionUser` 同步 |
| 工具 | 自有 `util/CopyAndClearList`（`ReentrantLock` + 取走即清空 + 收缩），取代旧引擎的同名工具；用例 6 条，**敏感性已确认**（去掉清空 → 4 条红） |
| 计数出口 | `monitor/EngineCounterSink` 不再转发引擎监控门面：2026-11-19 起先改为进程内聚合 + GM `print_info`；**2026-12-17 起新增可选 Prometheus 出口**（见 §4.8），GM 格式不变 |

判据：`mainserver/src/main/java` 对旧引擎的 import **0 行**、`dependency:tree` 里 **0 条外部引擎构件**、
`mainserver` **323 / 0 / 3 跳过**、全聚合 14 模块 BUILD SUCCESS（含 doclint）。
证据 `platform-results/2026-11-16_userjob-rmi-off/`。

退出时**一起删**的清单（逐条核实，别盲删）：

| 类别 | 具体 |
|---|---|
| 只服务外部引擎的适配器 | `MyServerObserver`（**已无调用方**）、`user/MyRequestExecutor`、`dev/DevExtensionObserver` |
| userjob 整块 | `com.legacy.game.pjc5.userjob.*` 与 `rmi.dto.userjob*` 的 import；连带 `misc.constant` 与 `DefaultLocalJobConsumeService`（其 javadoc 已写明「只在 `MyRequestExecutor` 构造里创建」→ 死的） |
| RMI 那一层 | `RMIProvider` / `KuRMIFacade`、`rmi.dto.event.zone`、`rmi.dto.constant`、`rmi.dto.common`、`misc.config.HeartbeatDbManager`、`misc.zone.event` |
| 外部 dbconnector 的 SPI | `monitor/ServerEngineMonitorFacade` + `META-INF/services` + pom 依赖；`EngineCounterSink` 的外部门面调用随之没有调用点 |
| 配置 | `msConfig.xml` / `msWorkspaceConfig.xml` 里的 `<ServerObserver>` / `<ExtensionFactory>` / `<ProtocolConfig>` 三段落 |

**`adjust_request_worker_size` 的现状**：`UserWorkerService` 已删，`LegacyAdminSupport` 的
`adjustRequestWorkerCount` 直接返回 `UNSUPPORTED`（`jobWorkersLoad` 返回 `n/a`），
命令层回 `EXECUTE_FAIL` + 一句「worker 数是启动期配置（handler.yaml）」的说明。
用例 `AdminSupportTest#externalSupportReportsUserJobCapabilitiesAsUnsupported` 钉住它，
避免退化成「未捕获 NPE」。

**删完的判据（2026-11-17 已达成）**：`mainserver/src/main/java` 的 `com.legacy.game.pjc5.*`
import **0 行**、`dependency:tree` 里不再有 `com.legacy.game:pjc5-*`、`MigrationBoundaryTest` 仍绿。
第 ⑥ 步（2026-11-17）之后，外部引擎构件也已不在依赖树里。

**顺序**：② → ③ → ④ → ⑤。反过来会让中间态编译不过或留下起不来的路径。

## 9. 验收记录

| 项 | 证据 |
|---|---|
| 生产入口 + 自有引擎跑通（登录 / 管理 / 关服 / 基础设施逆序回收） | `platform-results/2026-11-02_T05-D2/40-launcher-own/` |
| 区服加载 / 心跳 / 热更在真实进程里跑通（含「配置没变不重建」） | `platform-results/2026-11-13_zone-startup-summary/`（`run-hold.log`） |
| 外部入口回归（历史记录，该路径已移除） | `platform-results/2026-10-31_T05-C/{32,36}/` |
| 启动前置检查（`engine.yaml` 缺失时响亮失败） | `ServerLauncherEngineConfigTest` 9 条 |
| 删掉 8 个零引用类之后 | `platform-results/2026-11-02_S02-cleanup/`（用例 110/2 + 四条端到端全绿） |
| 从 `mainserver-1.0.0-dist.zip` 解压目录完成启动五判据 / `0_0` 登录 / `print_info` / 受控关服 / 三类启动失败退出码 1 | `platform-results/2026-12-26_t07-release-acceptance/`（T07 最终发行验收） |
