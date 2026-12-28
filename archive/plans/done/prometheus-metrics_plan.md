# 主服接入 Micrometer / Prometheus 指标出口 实施计划

> 日期：2026-12-17
> 状态：✅ 代码、全量回归与真实进程指标抓取已完成（2026-12-17）；`LAUNCHER_OK` 登录链路因本机缺外部协议集未跑完，见文末「实施记录」
> 目标：让 `mainserver` 能被 Prometheus 抓取，并为后续 Grafana 看板提供稳定、语义正确的指标名与标签；本次**不**部署 Prometheus/Grafana，也**不**做看板。

## 一、可行性评估（先给结论）

**可行，建议实施；但不要走 Spring Boot Actuator，也不要重写现有计数器。**

依据：

1. **运行形态适合自建 HTTP 出口**：`mainserver` 不是 Spring Boot 进程，不能直接用 `/actuator/prometheus`。但工程已有 JDK `com.sun.net.httpserver.HttpServer` 的成熟先例（`tools/sql-console/.../SqlConsoleServer.java`），零 Web 框架成本。
2. **依赖可获得**：Nexus（`maven-repo1.dev.cokutau.cn`）实测可达，`micrometer-core:1.18.0`、`micrometer-registry-prometheus:1.18.0`、`prometheus-metrics-core:1.10.0` 均返回 HTTP 200。
3. **版本应对齐 1.18.0，而不是旧缓存里的 1.11.4**：`paymentserver` 使用的 Spring Boot 4.2.0 治理的正是 Micrometer **1.18.0**，对齐后避免同一仓库出现两套 Micrometer 版本。首次构建需联网把 registry 1.18.0 及 Prometheus 新客户端传递链拉全（实测 nexus 可达，已完成），之后可继续 `mvn -o`。（评估初期曾误查 `~/.m2`，而本机 Maven 实际 localRepository 是 `G:\apache-maven-3.9.9\repository`；该路径下 1.11.4 的 jar 是齐的。这不影响「对齐 1.18.0」的结论。）
4. **许可证合规**：Micrometer、Prometheus client_java、jspecify 均为 Apache-2.0 或兼容许可，满足父 pom「新增依赖必须有 `<licenses>`」的硬约束。实施后仍须按 `THIRD-PARTY-LICENSES.md` §5 重新生成并登记新增构件。
5. **无 JPMS 阻碍**：`mainserver` 没有 `module-info.java`，走 classpath；新增依赖不需要 `requires`。`engine-api` 的 `com.zyd.game.engine.api.metrics` 已导出。
6. **现有指标源足够，缺的是适配层**：
   - `EngineCounterSink`：调度器四类计数、配置刷新失败、`dropped`，已有 `snapshot()`；
   - `RpcMetrics`：RPC 调用/失败状态码/累计耗时，已有 `snapshot()`，且已接入 GM `print_info`；
   - `EngineMetrics`：帧、字节、请求耗时、拒绝、会话、压缩、明文 CmdPb 共 8 组回调，但**生产从未注册实现**，只有 demo/压测探针在用；
   - `CommonConfigCache` / `PackageStateConfigCache` 已有 `getReloadCount()` / `getReloadFailureCount()`，可直接暴露「刷新是否还在跑」。
7. **启动与关闭点明确**：`ServerLauncher.launchEngine()` 在 `engine.start()` 前构造引擎，可在那里 `setMetrics(...)` 并启动 HTTP；`EngineServerObserver.onServerDestroy()` 是基础设施统一销毁点，可在此关闭出口， shutdown hook 再做一次幂等兜底。

**主要限制 / 代价**：

- 首次需要一次联网 Maven 构建；`dependency:list` 不要用本地缺失的 `maven-dependency-plugin:3.11.0`，许可证扫描按文档显式用 **3.7.0**。
- `EngineMetrics` 位于 Netty/请求热路径，**不能逐帧拼标签字符串**。必须按 `msgType` 预建/缓存指标持有者，热路径只做数组查找与计数。
- 指标名一旦被 Grafana/告警使用就成为事实上的契约，本次必须把命名、标签与单位（秒、字节、次）定清楚。
- 多进程同机部署时，每个游戏服需要**不同的 metrics 端口**；默认不启用，避免探针/多实例端口冲突。

### 被排除的备选方案

- **JDK 自渲染 Prometheus 文本**：零依赖，但 label 转义、TYPE、分位数、JVM 指标都要自己维护。既然已确定未来接 Grafana/Prometheus，这项一次性工作以后会作废，故不选。
- **引入 Spring Boot Actuator**：会把整套 Boot 依赖带进非 Boot 的 `mainserver`，与父 pom 的 slf4j/log4j2 版本治理冲突，代价远大于收益。
- **把现有计数全部改写成 Micrometer API**：会让 `rpc-core` 等底座额外依赖监控库，并改动热路径与现有测试。正确做法是**保留现有采集，在抓取时适配到 Micrometer**。

## 二、范围与默认决策

本次范围：

1. 引入 Micrometer 1.18.0 + Prometheus registry；
2. 暴露 JVM/进程标准指标；
3. 把 `EngineCounterSink`、`RpcMetrics` 适配为 Prometheus 指标；
4. 新增 `EngineMetrics` 的生产实现并注册到引擎；
5. 直接暴露两个配置缓存的刷新轮数；
6. JDK HTTP Server 提供 `GET /metrics`；
7. 单元/HTTP/生命周期测试 + 端到端探针验证；
8. 更新部署文档、第三方许可清单与 `archive/history/plan-status.md`。

明确不做：

- 不部署 Prometheus / Grafana，不写 dashboard JSON、不配置告警规则；
- 不引入直方图/百分位（先只保留 Timer 的 count/sum，避免高开销与高基数）；
- 不做跨进程聚合：每个进程暴露自己的指标，由 Prometheus 按 `instance` 汇总；
- 不改 GM `print_info` 的现有输出格式。

默认决策（如无异议按此执行）：

- **默认关闭**：只有配置了端口才启动 `/metrics`；
- **默认只绑 `127.0.0.1`**：需要跨机抓取时显式改绑定地址，并由部署侧保证端口只对内网/ Prometheus 可达；本期不做鉴权（与现有互调层同为内网信任模型，文档必须写明不可暴露公网）；
- 公共标签：`application="game-server"`；实例由 Prometheus 的 `instance` 区分，不把 `userId`、`roleId`、`requestId` 等做成标签。

## 三、文件与模块改动

### 构建与许可

- `pom.xml`（父）
  - 新增 `micrometer.version=1.18.0`；
  - 在 `dependencyManagement` 导入 `io.micrometer:micrometer-bom:${micrometer.version}`（或等价地显式钉 core/registry 版本，优先 BOM，避免传递版本漂移）。
- `mainserver/pom.xml`
  - 显式声明 `io.micrometer:micrometer-core`；
  - 显式声明 `io.micrometer:micrometer-registry-prometheus`；
  - 旁边写清用途、版本来源、许可证与「为什么不用 Actuator」。
- `THIRD-PARTY-LICENSES.md`
  - 按 §5.1 重新生成运行期闭包，更新 §5.2 数量与 §5.5 完整清单；新增构件逐一核对 `<licenses>` 与许可全文要求。

### 新增代码（全部放在现有 `monitor` 包，避免新增包触发 `PackageInfoCoverageTest`）

- `mainserver/src/main/java/com/zyd/game/gameserver/monitor/MetricsConfig.java`
  - 解析 `-Dcom.zyd.game.metrics.port` / `-Dcom.zyd.game.metrics.bindAddress`；
  - `-D` 优先，其次 `RuntimeSettings` 读取业务 XML 的 `MetricsPort` / `MetricsBindAddress`；
  - 无端口 = 未启用；端口非法（非 0–65535、非数字）、地址空白等**启动期明确失败**；
  - `0` 可用于测试（由系统分配），生产应配固定端口。
- `.../monitor/MetricsRuntime.java`
  - 持有 `PrometheusMeterRegistry`、HTTP server、`MicrometerEngineMetrics`；
  - `startFromSettings()` / `close()`（幂等）；
  - 注册 JVM 指标（classloader、内存、GC、线程、处理器、运行时间）；
  - 抓取前调用 `LegacySeriesBridge.sync()`，再返回 `registry.scrape()`；
  - 进程级 `current` 供销毁钩子关闭（参考 `ReloadBroadcastRuntime` 的 install/current/uninstall 模式）。
- `.../monitor/MicrometerEngineMetrics.java`
  - 实现 `EngineMetrics`；
  - 按 `msgType` 缓存指标持有者（256 个槽位，首次用到时创建，标签字符串只在创建时生成）；
  - 会话数用 `AtomicLong` + Gauge（**不能用 Counter**）；
  - 请求耗时用 Timer，`success` 作为标签；先不开百分位直方图；
  - 回调不做 IO、不逐帧拼字符串、不向业务线程抛异常。
- `.../monitor/LegacySeriesBridge.java`
  - 把 `EngineCounterSink` 与 `RpcMetrics` 的键路径解析成稳定的指标名与标签；
  - 每次抓取前同步新出现的序列；已注册序列通过 supplier 直接读 `EngineCounterSink.value(key)`，不复制累计值、不重复累加；
  - 保留 256 序列上限语义；非法/无法解析的键跳过并计入桥接错误，不影响其它序列；
  - 同时暴露 `counters.dropped` 与 `seriesCount`。
- `.../monitor/MetricsHttpServer.java`
  - 仿 `SqlConsoleServer`：只处理 `GET /metrics`，其它路径 404、非 GET 405；
  - `Content-Type` 使用 registry 返回的 exposition content type，`Cache-Control: no-store`；
  - daemon 工作线程，`stop(0)` 释放端口。

### 现有代码接线

- `.../ServerLauncher.java`
  - `launchEngine()` 中在 `applyBundledConfigDefaults()` 之后、`engine.start()` 之前启动 `MetricsRuntime`；
  - `engine.setMetrics(metricsRuntime.engineMetrics())`；
  - 启动失败时关闭已启动的 HTTP 出口再抛出；
  - 现有 shutdown hook 在 `engine.shutdown()` 后兜底调用 `MetricsRuntime.closeCurrent()`。
- `.../EngineServerObserver.java`
  - `onServerDestroy()` 在 `bootstrap.destroy()` 后调用 `MetricsRuntime.closeCurrent()`，覆盖非 shutdown-hook 的正常关服路径。
- `.../monitor/EngineCounterSink.java`
  - 增加包内/公开的 `long value(String seriesName)` 单点读取方法（供桥接 supplier）；
  - 类注释从「当前没有外部指标后端」更新为「GM + Prometheus 两个读数出口，GM 输出保持不变」。
- `.../monitor/package-info.java`
  - 同步更新「当前指标后端」的描述与边界。
- `mainserver/docs/own-engine-deployment.md`
  - 增加配置项、示例、端口规划、安全注意事项、Prometheus scrape 示例与「如何确认指标在涨」。
- `archive/plans/done/dependency-exit.md`
  - 更新 §6.8「仍未做：没有任何指标后端」的过期结论，登记本次出口与证据（完成后）。
- `archive/history/plan-status.md`
  - 按工作区规则刷新顶部「最后核对」日期；若本任务已有对应规划行则更新状态与验收证据；本计划作为新规划文档登记到「一、规划与设计文档」。

### 测试（JUnit 4，沿用现有风格）

- `MetricsConfigTest`：未配端口=disabled；`-D` 覆盖 XML；非法端口/地址启动失败并指名键；默认绑定 127.0.0.1。
- `MicrometerEngineMetricsTest`：
  - 会话 open/close 后 Gauge 正确；
  - 入站帧/字节、出站响应/收件人、拒绝、压缩 ok/rejected、明文 CmdPb 数值正确；
  - 请求 Timer 区分 success/failure 且记录耗时；
  - 多个 `msgType` 不串序列；回调连续调用不抛。
- `LegacySeriesBridgeTest`：
  - 调度器四段键路径 → `scheduler/job` 标签；
  - RPC 三段/四段键路径 → `service/method/status`；
  - 纳秒/毫秒到秒的换算；
  - 新 jobType 只注册一次；同一序列不重复累加；
  - 非法键跳过；`dropped`/`seriesCount` 可见。
- `MetricsHttpServerTest`：端口 0 启动后 `GET /metrics` 返回 200 与预期指标文本；未知路径 404；stop 后端口释放。
- 可能新增一个轻量接线测试，验证 `ServerLauncher`/`EngineServerObserver` 对 `MetricsRuntime` 的安装与关闭（若难以隔离真实引擎，则由端到端探针覆盖，不为此大规模改造启动类）。

## 四、指标命名约定（实施时不得随意改名）

| 来源 | Prometheus 指标 | 类型 / 标签 |
|---|---|---|
| 调度器提交 | `game_scheduler_submitted_total{scheduler,job}` | Counter |
| 调度器完成 | `game_scheduler_finished_total{scheduler,job}` | Counter |
| 调度器执行耗时 | `game_scheduler_running_seconds_total{scheduler,job}` | Counter，由 NS ÷ 1e9 |
| 调度器异步延迟 | `game_scheduler_async_delay_seconds_total{scheduler,job}` | Counter，由 NS ÷ 1e9 |
| 配置刷新失败 | `game_config_reload_failures_total{cache}` | Counter，`cache=common/packageState` |
| 配置刷新轮数 | `game_config_reload_rounds_total{cache}` | Counter，直接读缓存 getter |
| RPC 调用 | `game_rpc_calls_total{service,method}` | Counter |
| RPC 失败 | `game_rpc_call_failures_total{service,method,status}` | Counter，`status=gRPC 状态码` |
| RPC 累计耗时 | `game_rpc_call_latency_seconds_total{service,method}` | Counter，由 MS ÷ 1000 |
| 引擎入站 | `game_engine_inbound_frames_total{msg_type}`、`game_engine_inbound_bytes_total{msg_type}` | Counter |
| 引擎出站 | `game_engine_outbound_responses_total{msg_type}`、`game_engine_outbound_recipients_total{msg_type}`、`game_engine_outbound_bytes_total` | Counter |
| 请求处理 | `game_engine_request_duration_seconds{msg_type,success}` | Timer（count/sum） |
| 背压拒绝 | `game_engine_requests_rejected_total` | Counter |
| 在线会话 | `game_engine_sessions_active` | Gauge（open +1 / close -1；不做截断，负值暴露接线不平衡） |
| 压缩 | `game_engine_compressed_frames_total{result}`、`..._wire_bytes_total{result}`、`..._plain_bytes_total{result}` | Counter，`result=ok/rejected` |
| 明文 CmdPb | `game_engine_cleartext_cmdpb_requests_total{msg_type}` | Counter |
| 自有出口自身 | `game_counter_sink_dropped_total`、`game_counter_sink_series` | Counter / Gauge |

补充规则：

- 时间单位统一为**秒**，字节统一为 **bytes**；累计量用 `_total` 后缀。
- `msg_type` 使用无符号数值字符串（`byte & 0xFF`），与引擎帧头一致；不翻译成业务名，避免在监控层维护第二份协议表。
- `service/method` 只来自 gRPC 已注册方法，`job` 来自现有作业类型；二者都是有限集合。禁止把用户/请求级唯一值加入标签。

## 五、实施顺序

1. **依赖先行**：父 pom 钉 Micrometer BOM，`mainserver` 声明 core/registry；执行一次在线 `mvn -pl mainserver -am dependency:resolve`（或直接 test）确认传递链与许可证 POM 可解析。
2. **配置与生命周期**：实现 `MetricsConfig`、`MetricsRuntime` 骨架与 `MetricsHttpServer`，先只暴露 JVM 指标；完成配置/HTTP 测试。
3. **适配现有计数**：给 `EngineCounterSink` 增加单点读取；实现 `LegacySeriesBridge` 与调度器/RPC/配置映射测试。
4. **接通引擎**：实现 `MicrometerEngineMetrics` 并注册到 `GameServerEngine`；完成单元测试。
5. **接线启动/关闭**：修改 `ServerLauncher`、`EngineServerObserver`，确认默认关闭时行为与现在完全一致。
6. **全量验证**：`mainserver` 全量测试、javadoc、相关模块 install、端到端探针 + 实际 HTTP 抓取。
7. **合规与文档**：更新 `THIRD-PARTY-LICENSES.md`、部署文档、`dependency-exit.md`、`plan-status.md`，记录实测数字与证据路径。

## 六、验证与验收

### 构建与测试

```powershell
# 首次需要联网，用于补齐 1.18.0 传递链
mvn -B -pl mainserver -am test -DskipTests=false

# 依赖已进本地仓库后，验证离线可构建
mvn -B -o -pl mainserver test
mvn -B -o -pl mainserver javadoc:javadoc
```

- 新增测试必须全绿；
- `mainserver` 全量用例与当前基线对比：**不得新增红**。已知基线为 983 用例 / 28 跳过 / 1 红（`PackageInfoCoverageTest` 指向 `user.account` 缺 `package-info.java`），若该遗留已被他人修复则以最新基线为准并记录；
- javadoc 保持 0 error / 0 warning；
- 用 `mvn -B -o -pl ops-toolkit -am install -DskipTests`（或按既有探针文档的最小 install 集合）确保探针运行时拿到的是新 `mainserver` jar，而不是本地仓库旧 jar。

### 端到端（需要本地 MySQL/Redis，沿用既有探针环境）

1. 用 `ServerLauncherProbe --hold-seconds=60`（或等效启动方式）拉起真实主服，额外设置 `-Dcom.zyd.game.metrics.port=<空闲端口>`；
2. 等待 `PORT_READY true` 后，在保持期间请求：

```powershell
Invoke-WebRequest -UseBasicParsing http://127.0.0.1:<端口>/metrics
```

3. 断言响应中至少出现：
   - `game_engine_sessions_active`；
   - `game_scheduler_submitted_total{...}`；
   - `game_rpc_calls_total{...}`（若本轮有 RPC；无调用时允许尚无该序列，但桥接单测必须覆盖）；
   - `game_config_reload_rounds_total{cache="common"}`；
   - JVM 指标（如 `jvm_memory_used_bytes`、`jvm_gc_*`、`jvm_threads_live_threads`）；
4. 登录/心跳后确认入站帧、请求 Timer、会话 Gauge 有非零变化；`reload_config` 后确认配置轮数增长；
5. 探针结束仍应输出 `LAUNCHER_OK`、`INFRA_DESTROY_COMPLETED` 正常，且 metrics 端口随关服释放；
6. 默认不配端口再跑一次启动/探针，确认没有额外监听端口、GM `print_info` 的 `counters.*` / `rpc.*` 行与改动前同形。

### 合规

- 重新生成的运行期依赖清单中，新增构件均有明确 `<licenses>`；
- 发行 classpath / `lib/` 组装结果包含新 jar；若存在手工维护的 jar 清单或启动脚本，必须同步（实施时核对 `mainserver/docs/own-engine-deployment.md` 与实际发行组装过程）。

## 七、风险与处理

| 风险 | 影响 | 处理 |
|---|---|---|
| 首次联网拉依赖失败 | 无法编译 | Nexus 已实测可达且依赖已拉全；失败时核对 Maven `settings.xml` 的 localRepository/镜像，不改用无许可旧构件；版本仍应与 Boot 4.2 的 1.18.0 对齐 |
| 高基数标签（job/msgType/method 被拼成唯一值） | Prometheus 内存与抓取量膨胀 | 复用 256 序列上限；`msgType` 最多 256 槽；RPC method 来自注册表；禁止用户/请求 ID 标签；超限计入 dropped 并 WARN 一次 |
| 热路径性能回退 | 增加每帧开销 | 按 msgType 缓存 holder；标签只在首次创建时拼接；不开直方图/百分位；Timer 只记 count/sum；实施后用既有压测/基线做一次对比 |
| 重复注册导致读数翻倍 | 面板错误 | 桥接只注册一次，supplier 直接读原 AtomicLong；测试断言「同步两次值不翻倍」 |
| 会话 Gauge 因开关不平衡变负 | 看板出现负值 | 不静默截断；负值作为接线缺陷信号；端到端验证登录/登出与关服路径 |
| 端口冲突或意外暴露 | 探针失败 / 信息泄露 | 默认关闭、默认 127.0.0.1；每进程显式端口；文档强调非公网暴露 |
| 关服后 HTTP 线程阻止 JVM 退出 | 探针/部署无法结束 | daemon executor + `stop()`；`onServerDestroy` 与 shutdown hook 幂等关闭；E2E 验证端口释放与进程退出 |
| 指标改名导致未来看板失效 | Grafana 空白 | 本计划第四节作为命名契约；代码中集中定义常量，禁止散落字符串 |

## 八、后续（不在本次实施内）

- Prometheus `scrape_configs`（静态 targets 或服务发现）、告警规则；
- Grafana dashboard：JVM 总览、在线会话/入站流量、调度器堆积、RPC 失败率、配置刷新失败与停摆；
- 多实例统一 `service` / `cluster` 标签与服务发现；
- 若未来需要跨进程统一指标或远端写入，再评估 Pushgateway / OTLP，不提前引入。

## 九、实施记录（2026-12-17）

**已完成**：

- 父 pom 新增 `micrometer.version=1.18.0` 并导入 `micrometer-bom`；`mainserver` 显式声明
  `micrometer-core` / `micrometer-registry-prometheus`。用独立最小 POM 核实运行期闭包为
  core/commons/observation + registry + prometheus-metrics core/model/config/tracer-common
  + exposition-formats/textformats + HdrHistogram + jspecify，全部 Apache-2.0 或兼容许可；
  `THIRD-PARTY-LICENSES.md` §5.5 已包含这些构件（无需新增行）。
- 新增 `MetricsConfig` / `MetricsRuntime` / `MetricsHttpServer` / `LegacySeriesBridge` /
  `MicrometerEngineMetrics`；`EngineCounterSink#value`、`RpcMetrics#value`、
  `ConfigCaches#reloadRounds/reloadFailures` 提供直接读数。
- `ServerLauncher` 在 `engine.start()` 前启动出口并注册引擎指标；`EngineServerObserver`
  与 shutdown hook 幂等关闭；引擎启动失败时释放端口。
- 部署文档新增 §4.8（配置、安全、指标、scrape 示例）；`dependency-exit.md` §6.8 与
  `plan-status.md` 已更新。

**验证证据**：

- 监控包 5 个测试类 **23 条 JUnit 全绿**（`OK (23 tests)`，退出码 0）：
  既有 `EngineCounterSinkTest` 8，新增 `MetricsConfigTest` 7、
  `MicrometerEngineMetricsTest` 7、`LegacySeriesBridgeTest` 6、`MetricsHttpServerTest` 3。
- monitor 包 `javadoc -Xdoclint:all,-missing`：**0 error / 0 warning**。
- `ServerLauncher` / `EngineServerObserver` 与全部新增主代码 `javac --release 25` 通过。
- 真实 Prometheus registry + JDK HttpServer 抓取验证：返回 `application="game-server"`，
  JVM/会话/配置轮数/丢弃数均可见；向 `EngineCounterSink` 写入
  `SchedulerStatus|main|DumpJob|SubmitTaskNum=3` 与 2e9 ns 后，实际输出
  `game_scheduler_submitted_total{job="DumpJob",scheduler="main"} 3.0` 与
  `game_scheduler_running_seconds_total{...} 2.0`，命名/标签/单位换算符合第四节。

**全量回归与真实进程（2026-12-17 下午补跑，risk 迁移已修复）**：

- `mvn -B -o -pl mainserver -am -DskipTests install`：**BUILD SUCCESS**（13 个 reactor 项目，
  含 javadoc jar）；`mvn -B -o -pl ops-toolkit -am -DskipTests install`：**BUILD SUCCESS**。
- `mvn -B -o -pl mainserver test`：**1280 用例 / 0 失败 / 0 错误 / 30 跳过，BUILD SUCCESS**。
- 真实进程：`ServerLauncherProbe` + `configSource=file`（绕过本机缺失的
  `platform_config.config_snapshot`）成功启动，日志 `基础设施初始化完成`、
  `PORT_READY true`、`引擎已启动（running=true）`；`GET /metrics` 返回 **HTTP 200 / 约 17.8 KB**，
  配置轮数=1、调度提交、JVM 内存/线程、入站帧 `msg_type=2` 均有真实读数；
  进程退出后 metrics 端口释放。
- 证据：`platform-results/2026-12-17_prometheus-metrics/`（README + 全量测试日志 + 首次抓取正文）。

**唯一未跑完的判据**：`LAUNCHER_OK` 登录链路。本机缺少 `ServerLauncherProbe` 所需的外部协议集
（`proto_desc_set/` / `proto_mapping/`，登录 `0_0` 的映射不在本仓库），探针在
`NOT EXIST cmd2Msg mapping! cmd=0_0` 后登录失败，因此没有走到管理命令与正常 destroy，
最终 `INFRA_DESTROY_COMPLETED 0`。这与指标出口无关。需在具备完整外部协议集的环境补跑
`--hold-seconds=60` + 抓取 + `LAUNCHER_OK` + `INFRA_DESTROY_COMPLETED>=1`，
以最终确认「正常 shutdown → `EngineServerObserver.onServerDestroy` → metrics 关闭」的完整进程链路；
关闭与端口释放本身已由 `MetricsHttpServerTest` 覆盖。
