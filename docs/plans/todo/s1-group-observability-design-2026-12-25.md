# S1 施工设计：按组观测与 GM 汇总看板

> 日期：2026-12-25。
> 状态：**✅ 已实施（2026-12-27），实施记录见文末 §8**。
> 总纲：`docs/plans/todo/canary-release-master-plan-2026-12-24.md` §5、§8。
> 范围表：`docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` §4。
> 前置事实：`loginserver/.../audit/AuditLog.java`、`gm/.../risk/GmRiskController.java`、`client/src/hotupdate/metrics.ts`、`gm/.../asset/AssetReleaseController.java`、`mainserver/.../monitor/MetricsRuntime.java`。

## 1. 目标与原则

**目标**：在放 5% 之前能回答「每个灰度组 / 每个进程组此刻跑什么版本、失败率是否异常、能否一键回滚」，覆盖账号组（W1–W3/G0–G4）与 `release_group`（M3）两个观测维度。

**原则**：
- **不改现有审计语义**：`AuditLog.java:9-16` 明确「只记谁、对什么动作、结果，不记凭据与个人信息」，按组指标从既有审计事件聚合，不把 token/姓名写进指标。
- **先复用再新增**：风控按组统计已落地（`GmRiskController.java:71-74` `/api/gm/risk/stats/groups`）；客户端矩阵/流水已落地（`AssetReleaseController.java`）；Prometheus/Grafana 已落地（`deploy/monitoring/`）。
- **按一致性边界聚合**：账号切片按 `canaryGroup` / `assetGroup` / `layer` 聚合；服务端按 `release_group` 聚合（M3），两套维度不混算。

## 2. 现有事实与缺口

| 维度 | 已落地 | 缺口 |
|---|---|---|
| 风控 W3 | `GmRiskController.java:71` `GET /api/gm/risk/stats/groups`（拒绝/误伤申诉/线索按组） | 已满足，直接接入汇总看板 |
| 客户端资源 W1 | `client/src/hotupdate/metrics.ts` 进程内计数（`window.h5UpdateMetrics()`）、GM `release-journal.jsonl`、矩阵 `GET /api/gm/asset-release/matrix` | **无服务端上报**：坏包/回退/下载失败只留在浏览器控制台；无按组失败率 |
| 登录/区服 W2、`/choose` | `AuditLog.java:32-49` `chooseRejected` / `chooseFailed` / `zoneListFailed`，含 `reason`（`ZONE_CANARY_HIDDEN`、`ZONE_PEER_UNAVAILABLE`、M2 `CLIENT_VERSION_TOO_OLD`） | 审计是文本日志，**无按 `canaryGroup` 的计数聚合**；`/zones` 回显 `canaryGroup`（`ZoneDirectoryView.java:19`）但未计数 |
| 服务端 `release_group` | `MetricsRuntime.java:28-32,57`（公共标签仅 `application`）、`deploy/monitoring/targets/game-server.yml:9-11`（`env/zone`）、16 条告警规则 | 无 `release_group` 标签与按组看板、无直方图桶算不了 P99、通知渠道未配（归 M3） |
| 回滚入口 | `login.canary.enabled=false`、GM `promote`、M1 控制面 API（待实施） | 分散在三处，无「一页看到分组版本 + 一键回滚」汇总 |

## 3. 四项具体改动

### 3.1 登录侧：按组计数（从 `AuditLog` 延伸到内存聚合器）

- 新增 `loginserver/.../audit/GroupMetrics`（进程内固定窗口，例如 5 分钟滚动桶，按 `canaryGroup` 聚合）：
  - `zoneListTotal` / `zoneListFailed`（`AuditLog.zoneListFailed` 增补 group 参数，缺省 `default` 保持既有日志格式兼容）；
  - `chooseTotal` / `chooseOk` / `chooseRejected` / `chooseFailed`，按 `reason` 细分（`ZONE_CANARY_HIDDEN`、`ZONE_PEER_UNAVAILABLE`、`CLIENT_VERSION_TOO_OLD`、角色服务冲突等）。
- `LoginController` 的 `/zones`（`330-380`）与 `/choose`（`416-505`）在算完 `canaryGroup` 后调用 `groupMetrics.record(...)`；`AuditLog` 文本行**追加** `group={}`，不删改既有字段（日志解析兼容）。
- 暴露只读 HTTP 接口 `GET /internal/metrics/groups`（或经既有 RPC/HTTP 被 GM 拉取），返回窗口内计数与失败率。
- **不新增外部依赖**：同 `LoginProperties.java:69-102` 的 `login.canary.*` 配置风格，纯内存计数，重启清零；GM 汇总时也能看到样本不足。

### 3.2 客户端：指标上报到服务端（按 `canaryGroup` / `assetGroup`）

- `client/src/hotupdate/metrics.ts` 的 `METRIC_NAMES` 已覆盖下载、校验失败、更新、回退、延后等计数；A2/A3 落地后新增上报通道：
  - `POST /h5/metrics/client`（loginserver 或 GM 暴露的轻量接口，鉴权用现有登录票据，限流复用 `ClientAddress` + `rateLimiter`）；
  - 载荷：`{ canaryGroup, assetGroup, shellBuildId, appBuildIds, counters, scenario }`，不含账号 id、token、设备 id；
  - 上报时机：健康启动成功后上报一次、检测到失败/回退时立即上报；失败不阻塞、不重试风暴（退避 + 会话内最多 N 次）。
- 服务端按 `(canaryGroup, assetGroup, shellBuildId)` 聚合到与 3.1 相同的 `GroupMetrics` 或 GM 内存聚合器，供看板展示「每组白屏/启动崩溃/回退/校验失败次数」。

### 3.3 GM：一页分组版本与回滚看板

- 新增 `GET /api/gm/canary/dashboard` 汇总：
  - `loginGroups`：来自 3.1 的登录按组失败率与拒绝原因分布；
  - `riskGroups`：直接复用 `GmRiskController` 的 `service.stats(windowHours).groups()`，不重复实现；
  - `assetMatrix`：复用 `AssetReleaseStore.matrix()`（`AssetReleaseStore.java:69-127`）；
  - `clientMetrics`：来自 3.2 的按组客户端失败/回退；
  - `serverReleaseGroups`：M3 就绪后接入 Prometheus 按 `release_group` 的指标（未就绪显示空/未启用）。
  - `rollbackActions`：给出每个维度的回滚入口（对应 `login.canary.enabled=false`、GM `promote` 指回旧 build、M1 控制面 `rollback` API）。
- `gm-web/frontend/src/views/CanaryDashboardView.vue`：与 `AssetReleaseView.vue` 并列，一页展示每组版本 + 失败率 + 回滚按钮；读接口给 `ROLE_VIEWER`，写/回滚按钮要求 `GM_OPERATOR` 并在 UI 禁用非授权操作。

### 3.4 权限收口（与 A4/M3 同步）

- `GmSecurityConfig.java:49-51,273-274` 当前 `/api/**` 只要求 `ROLE_VIEWER`，导致 `AssetReleaseController.java:32` 声明的 `GM_OPERATOR` 不生效。
- 显式加：
```
.requestMatchers(HttpMethod.POST, "/api/gm/asset-release/promote").hasRole(ROLE_OPERATOR)
.requestMatchers(HttpMethod.POST, "/api/gm/canary/rollback/**").hasRole(ROLE_OPERATOR)
```
- 任何回滚动作写审计流水（复用 `AssetReleaseStore.appendJournal` 的格式与 M1 `release_audit` 口径），不允许无审计的静默切换。

## 4. 放量硬门槛（与总纲 §6 对齐）

在 S1 验收前，**禁止按百分比扩量**：
- 没有按组失败率 → 出事不知道（"盲飞"）；
- 没有一键回滚 → 回滚窗口比故障窗口更长。

S1 完成后的最小放量证据：每档至少能在 GM 看板同时看到「组名 + 当前版本 + 样本量 + 失败率 + 回滚按钮」五项。

## 5. 测试清单

| 用例 | 验证 |
|---|---|
| `GroupMetricsTest`（新，loginserver） | 固定窗口滚动、按 `canaryGroup` 与 `reason` 分组、并发计数准确 |
| `LoginControllerTest` 增补 | `/zones`、`/choose` 拒绝时 `group` 计数递增；`AuditLog` 既有字段不破 |
| `ClientMetricsControllerTest`（新） | 载荷校验、组名/版本白名单、限流、无 PII |
| `AssetReleaseStoreTest` 增补 + `GmSecurityConfigTest` | promote 重写 `group`（A4）；`ROLE_VIEWER` 403 / `GM_OPERATOR` 通过 |
| `CanaryDashboardControllerTest`（新） | 汇总四个数据源，缺源降级不整页 500；写操作审计完整 |

## 6. 风险与边界

1. **样本量与小窗口**：新组初期样本少，失败率波动大；看板必须同时展示绝对计数与样本量，不能只看百分比。
2. **客户端上报隐私**：只传组名与 buildId 与计数器，不传账号/设备标识，避免与 `AuditLog` 的脱敏原则冲突。
3. **内存聚合的边界**：loginserver 多实例部署时每台只有本地窗口，GM 拉取需聚合或按实例展示；后续若要全局精确统计，再接 Prometheus/Redis，不在 S1 引入新基础设施。
4. **不替代 M3 熔断**：S1 是人工决策看板；自动熔断仍归 M3（按 `release_group` 标签 + 阈值）。

## 7. 验收标准

- 一页能看到每个账号组（`default` / `canary-*`）与每个资源组的当前 build、登录失败率、客户端失败/回退数、风控按组统计；
- 每个维度都有一键回滚入口且要求 `GM_OPERATOR`、写审计；
- 无 PII 泄漏；`loginserver`、`gm`、`client` 全部相关单测与回归通过。

## 8. 实施记录（2026-12-27）

按 §3.1–§3.4 全量落地，未新增外部依赖；旧日志字段与既有接口语义保持兼容。

### 8.1 登录侧按组计数（§3.1）

- `loginserver/.../audit/GroupMetrics.java`（新）：进程内滚动窗口（默认 5 个 1 分钟桶 = 5 分钟，可注入 `Clock`/桶长/桶数用于测试），按 `canaryGroup` 聚合 `zoneListTotal/zoneListFailed`、`chooseTotal/chooseOk/chooseRejected/chooseFailed` 与 `rejectedReasons/failedReasons` 分布，并输出 `zoneListFailureRate`/`chooseFailureRate`；线程安全（`ReentrantLock`），过期桶惰性重置，重启清零；同时承载 §3.2 的客户端上报聚合 `(canaryGroup, assetGroup, shellBuildId)`（计数器白名单、单桶 key 上限防膨胀）。
- `AuditLog.java`：`zoneListFailed` / `chooseSucceeded` / `chooseRejected` / `chooseFailed` / `packageDenied` 新增带 `group` 重载，文本行**只在行尾追加** `group={}`（缺省 `default`），既有字段与顺序不变；旧签名保留并委托新重载。
- `LoginController.java`：`/zones` 在算完 `canaryGroup` 后计数（区服目录不可用、非法 `packageId` 记为失败，成功记 ok）；`/choose` 的每个出口按组计数：`ZONE_PEER_UNAVAILABLE`、`ZONE_CANARY_HIDDEN`、`ZONE_PACKAGE_DENIED`、角色服务返回冲突/失败、会话轮换冲突、会话存储失败、成功。构造器新增 `GroupMetrics` 参数（其余调用点已同步）。
- `InternalCanaryController.java`（新）：`GET /internal/metrics/groups` 返回各环境窗口快照（`environments[].snapshot.loginGroups/clientMetrics`）。

### 8.2 客户端上报（§3.2）

- 服务端 `ClientMetricsController.java`（新）：`POST /h5/metrics/client?envId=1`，`Authorization: Bearer <loginTicket>` 复用环境 `LoginTicketStore` 鉴权（401），限流复用 `ClientAddress` + 环境 `RateLimiter`（429），字段白名单校验（组名 `[A-Za-z0-9_.-]{1,32}`、buildId、scenario、已知计数器名与非负值、条目上限；未知字段由严格 JSON 拒绝，400），成功 202；载荷无账号 id / token / 设备 id，票据不落指标。`RequestSizeFilter` 将 `/h5/metrics/` 纳入 16KiB 限制。
- 客户端 `client/src/hotupdate/metricsReporter.ts`（新）：`reportClientMetrics(scenario)` 收集 `canaryGroup/assetGroup/shellBuildId/appBuildIds/counters/scenario`，票据只放 `Authorization: Bearer` 头；未配置登录网关或没有票据时只保留本地计数不发请求；失败指数退避（`retryBaseMs * 2^n`，有上限）且会话内最多 6 次，不发异常、不阻塞。
- 接线：`main.ts` 在 `markHealthy()` 后上报 `healthy`；`bootstrap.ts` 回退与更新失败立即上报 `rollback`/`failure`；`state/session.ts` 登录成功记录内存票据（`sdk/authTicket.ts`，不落盘）并补报 `login`，登录失败清除票据。

### 8.3 GM 汇总看板与回滚（§3.3 / §3.4）

- `gm/.../canary/`（新包）：`CanaryDashboardController` 暴露 `GET /api/gm/canary/dashboard?windowHours=24`，`CanaryDashboardService` 汇总 `loginGroups`（`HttpLoginMetricsFetcher` 拉取 loginserver `GET /internal/metrics/groups`）、`clientMetrics`、`riskGroups`（包装 `GmRiskService.stats(windowHours).groups()`，未启用/异常降级）、`assetMatrix`（`AssetReleaseStore.matrix()`，未启用/异常降级）、`serverReleaseGroups`（M3 占位 `enabled=false`）、`rollbackActions`（login/asset/server 三维度入口、角色与可执行标记）。缺源只带 `error` 文案与空列表，不返回 500。
- 回滚写操作：`POST /api/gm/canary/rollback/login`（`CanaryRollbackJournal` 写 `canary-rollback-journal.jsonl`，先落 `REQUESTED` 再调 loginserver `POST /internal/canary/rollback` 运行时关闭灰度分流即等价 `login.canary.enabled=false`，无审计目录/地址则拒绝 503，失败 502 并写失败流水）；`POST /api/gm/canary/rollback/asset` 复用 `AssetReleaseStore.promote` 与 `release-journal.jsonl`。loginserver `CanaryRouter` 增加 `disable()`/`runtimeDisabled()`，`InternalCanaryController` 提供回滚端点，进程重启恢复配置。
- `GmSecurityConfig`：显式增加 `POST /api/gm/canary/rollback/**` 要求 `ROLE_OPERATOR`（与既有 `POST /api/gm/asset-release/promote` 一致）；看板 GET 走 `/api/**` 的 `ROLE_VIEWER`。配置项 `gm.canary.login-metrics-url / login-rollback-url / journal-root / timeout-ms`（默认留空不阻塞启动）。
- `gm-web`：新增 `views/CanaryDashboardView.vue`（登录组/客户端指标/风控按组/资源矩阵/服务端占位/回滚入口；回滚按钮非 `GM_OPERATOR` 置灰，矩阵内按组一键回滚到默认组），在 `App.vue`、`api.js`、`i18n.js`（中英）注册；`npm run build` 产物已更新到 `gm-web/dist`。

### 8.4 验证

- loginserver：`GroupMetricsTest`（4）、`ClientMetricsControllerTest`（5）、`LoginControllerTest`（31，含新增按组计数用例）、`RequestSizeFilterTest`、`LoginGatewayEndToEndTest`、`LoginEnvironmentRoutingTest`、`CanaryRouterTest`、`AuthIdCardControllerTest`、`LoginApplicationContextTest` 全部通过。
- gm：`CanaryDashboardControllerTest`（6）、`AssetReleaseStoreTest`（10）、`GmApplicationTest`（26，含看板只读 200 与回滚 401/403/503 权限用例）全部通过。
- client：`metricsReporter.test.ts`（8）+ 既有 vitest 共 88 条全绿，`vue-tsc --noEmit`、`vite build`、`build:boot` 通过；gm-web `vite build` 通过。

### 8.5 与设计差异/边界

- 登录侧一键回滚通过 loginserver 新增内部端点 `POST /internal/canary/rollback` 运行时置位 `CanaryRouter.runtimeDisabled` 实现（等价 `login.canary.enabled=false`，重启恢复配置），而不是让 GM 改 loginserver 配置文件。
- 客户端在启动时未登录拿不到登录票据，因此除健康启动上报外，还在登录成功拿到票据后补报一次（`scenario=login`），保证服务端实际收到样本。
- S1 实施时服务端 `release_group` 维度为占位；后续 M3 跟进已接入（见 `m3-unified-orchestration-design-2026-12-24.md` §9）：
  `serverReleaseGroups` 通过 `gm.canary.prometheus-url` 读取按 `release_group` 聚合的真实统计，未配置/失败时仍降级显示；
  服务端一键回滚与 M1/M3 控制面自动熔断仍未实施，看板保留不可执行标记。
