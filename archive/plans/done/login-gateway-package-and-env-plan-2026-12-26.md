# 登录网关下一阶段：环境、包体与区服标签可见性设计

编写日期：2026-12-26
状态：**已实现并通过真实资源库/Redis 隔离环境 E2E 验收（2026-12-26）**（不改变 `login-gateway-plan.md` 核心 P1–P6 契约）
实施进度（2026-12-26）：已完成 `/login/{envId}/*` 多环境路由与每环境独立上下文、Redis
逻辑库隔离（启动期拒绝重复逻辑库）、配置继承/覆盖、严格启动校验与按环境健康检查；已完成 `packageId` 必填与
`PackageStateConfig` 标签过滤（`Allowed/Hidden/DenyZoneTags`、hidden 可直选、deny/未命中 allowed 403 `ZONE_PACKAGE_DENIED`
、配置缺失 fail-open + 审计）；`CanaryRouter` 同步兼容 `#` 分隔。
验证：`loginserver` 全量测试通过（带 Docker 真实 MySQL 5.7 与真实 Redis 参数：192 条通过、1 条需额外 `login.it.*`
的可选合服断言跳过）；新增 `PackageVisibilityTest`、`LoginEnvironmentRoutingTest`、`LoginControllerTest` 包体/多环境用例、
`LoginApplicationContextTest` 多环境绑定用例与 `LoginMultiEnvRealDbAndRedisE2ETest`（真实 MySQL 5.7 `platform_test_login`
夹具库 + 真实 Redis 同一实例逻辑库 14/15：3/3 通过）；`ResourceZoneLoaderRealDbTest` 对 Docker 真实 `resource` 只读库运行通过（2
通过、1 可选跳过）。E2E 同时验证旧 `/login/*` 路径返回 404（顺带修复 `ApiExceptionHandler` 将未匹配路由兜底成 500 的问题）。
关联：`archive/plans/done/login-gateway-plan.md`、`archive/plans/done/login-gateway-registration-limit-plan-2026-12-26.md`、
`archive/plans/done/login-gateway-remaining-todo.md`。

## 1. 目标与范围

补齐登录网关剩余待办中的 L1/L2：

- 单网关多环境：路径化环境标识、完整隔离、允许配置继承复用；
- 包体必填与 `PackageStateConfig` 区服标签过滤，覆盖 `/zones` 与 `/choose`。

不做：角色职业/等级/外观过滤、注册人数上限（见注册上限设计）、区服在线人数/迁移新状态源（仍由 `user.resolveOrCreate` 权威裁决）。

## 2. 已确认设计决定（2026-12-26）

### 2.1 多环境

| 项              | 决定                                                                                                                                                                                    |
|-----------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| E2 路由         | **全量切到 `/login/{envId}/*`，移除旧 `/login/*` 路径**；`envId` 为正整数路径变量                                                                                                       |
| E3 隔离范围     | **完整隔离**：每个环境独立目录（资源库或静态）、账号 peer、渠道配置、Redis 会话、`CommonConfig/PackageStateConfig`；审计带 `envId`；限流/风控等进程级共享                               |
| E3 配置复用     | 允许共享默认配置 + 按环境整块/按需覆盖复用；**同一资源可显式复用，但会话 Redis 必须按环境隔离**                                                                                         |
| E3 会话隔离方案 | **按环境选择 Redis 逻辑库（DB index）**：连接配置增加 `database`，同一 Redis 实例不同库可安全复用；会话键名（`st_/si_/sloc_/sploc_`）保持不变；网关与 `mainserver` 使用同一环境对应的库 |
| E3 故障边界     | 启动期严格校验配置，任何环境配置错误拒绝启动；运行期单环境故障只影响该环境，其他环境正常                                                                                                |
| E4 环境校验     | `envId` 非正整数返回 400；未配置的环境返回 404 `ENV_NOT_FOUND`                                                                                                                          |
| E5 响应字段     | 不在响应体重复返回 `envId`（路径已表达）                                                                                                                                                |
| E6 包版本       | 每个环境使用其资源库 `CommonConfig.defaultPackageVersion`（缺省 `1.0`），不使用请求 `clientVersion`                                                                                     |

说明：

- 一个 `loginserver` 进程可装载多个环境；每个环境拥有独立的配置解析结果与缓存/连接实例。
- 配置结构支持共享默认值（顶层/共享段）与环境覆盖；对同一物理资源（如资源库、peer）显式复用时，各环境仍使用独立缓存实例，避免环境间数据串读。
- 会话 Redis 禁止两个环境共用同一逻辑库；若共用同一实例，必须配置不同 `database`。

### 2.2 包体与标签可见性

| 项                  | 决定                                                                                                                                                                                 |
|---------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| P1 `packageId` 必填 | **`/login/{envId}/zones` 与 `/login/{envId}/choose` 必填**；缺失或空串返回 400。`/auth`、`/roles`、`/authIdCard` 不要求                                                              |
| P1.1 格式           | trim 后为 1–10 位纯数字，拒绝前导零，与 `PackageStateConfig` 的 key 口径一致                                                                                                         |
| P2.2 配置缺失       | 查不到配置或 `IsUsing=0`：包体标签过滤不生效（fail-open），记录审计/告警；初始加载失败启动失败，运行期刷新失败保留旧快照                                                             |
| P2.3 标签语义       | `Deny`：不显示且 `/choose` 拒绝；`Hidden`：不显示但允许直接 `/choose`；`Allowed` 非空时无命中标签视为不允许（不显示且拒绝）；判定优先级：`Deny` > `Allowed` 未命中 > `Hidden` > 可见 |
| P2.3 标签解析       | 统一兼容 `#`、`,`、`;`、`\|` 与空白分隔；`canary:<组>` 与包体标签可共存；与 `CanaryRouter` 可见性同时满足才展示/可选                                                                 |
| P2.4 包版本         | 使用该环境资源库 `CommonConfig.defaultPackageVersion`（缺省 `1.0`）                                                                                                                  |
| P2.5 拒绝口径       | 包体拒绝返回 403 `ZONE_PACKAGE_DENIED`；`/choose` 不得绕过 `/zones` 的包体拒绝规则（Hidden 除外）                                                                                    |
| P2.6 刷新           | 包状态/公共配置默认 30 秒刷新，可配置 `login.packageState.refreshMs`                                                                                                                 |

实现复用：`misc` 既有 `PackageStateConfigCache`、`CommonConfigCache`、`TagsConfig`、`JdbcConfigRowSource`、`ReloadScheduler`
，网关不写第二套 SQL/标签规则。

## 3. 多环境实现要点

1. 配置模型：顶层共享默认块 + `environments[]`（含 `id` 与可选覆盖块）；环境配置合并后独立构建每环境整套组件（目录、Redis
   节点/会话存储/票据、账号服务、渠道校验、包状态缓存、风险/挑战/信任扩展）。
2. 路由：Controller 路径统一加 `/{envId}`；按 `envId` 查环境注册表，未配置 404 `ENV_NOT_FOUND`，非法 400。
3. Redis 逻辑库：`RedisNodeSpec` / Redis 连接配置支持 `database`（默认 0）。`mainserver` 从自身环境资源库的 Redis 连接配置读取
   DB 编号，网关按环境配置读取，二者必须一致；同一 Redis 上不同环境用不同 DB。
4. 启动检查：逐环境校验配置（目录非空、Redis 可连、channel/peer 配置等）；任一环境失败拒绝启动；就绪检查按环境汇总且不泄露地址/口令。
5. 审计：记录增加 `envId`；不记录票据/身份证/渠道 token/口令。

## 4. 包体过滤实现要点

1. 每环境从资源库读取 `CommonConfig`（`defaultPackageVersion`）与 `PackageStateConfig`（按 envId），使用既有缓存与刷新策略。
2. `/zones`：解析并校验 `packageId` → 查 `(envId, packageId, packageVersion)` → 按标签规则过滤 → 再组合灰度可见性 →
   输出既有字段；过滤为空返回合法空数组。
3. `/choose`：请求体新增必填 `packageId`；按相同规则拒绝 Deny/未命中 Allowed 的区服（403 `ZONE_PACKAGE_DENIED`）；Hidden
   可直选；灰度隐藏仍按既有 403 `ZONE_CANARY_HIDDEN`。
4. 区服标签统一解析为标签集合；不向客户端返回内部标签/配置内容。

## 5. 验收判据

- 旧 `/login/*` 路径返回 404；所有新路径按 `envId` 正确路由，未配置/非法 envId 分别 404/400。
- 两个环境指向同一 Redis 实例不同 `database` 时会话互不串读；配置复用/覆盖生效。
- `packageId` 缺失 400；无配置不过滤；`Deny`/`Allowed`/`Hidden` 三类标签行为及 `/zones` 与 `/choose` 一致性通过。
- 环境初始配置错误启动失败；运行期单环境 Redis/目录故障不影响其他环境。
- `mainserver` Redis 配置 DB 支持解析与连接验证；网关与游戏服同库读写会话通过 E2E。
- `loginserver`/`data-support`/`mainserver` 相关模块测试全绿；真实隔离环境验证环境隔离与标签过滤。
