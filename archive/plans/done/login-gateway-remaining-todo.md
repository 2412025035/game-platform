# 登录网关剩余待办总清单

日期：2026-12-26
状态：**已全部实现并完成验收（2026-12-26）**（L1/L2 通过真实 MySQL/Redis 隔离 E2E；L3 通过真实 MySQL 用例与真实
`mainserver` + 网关进程链路 E2E；L3.6c 已完成当前环境只读审计；核心 P1–P6 不在本清单内）
口径来源：`archive/plans/done/login-gateway-plan.md` §9.1
设计依据：

- `archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md`
- `archive/plans/done/login-gateway-registration-limit-plan-2026-12-26.md`

> 本文件是三项剩余工作的唯一同步清单；实施时直接勾选并标注日期。主规划只回写验收结论，不重复维护勾选状态。

## 进度总览

| 组 | 主题                                          | 状态            | 说明                                                                                                                                                                                                                        |
|----|-----------------------------------------------|-----------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| L1 | `envId` 多环境路由                            | ✅ 已实现并验收 | `/login/{envId}/*`、每环境独立 Redis/目录/账号/渠道/缓存、配置继承/覆盖、启动校验与审计已落地；单测/控制器用例与真实 MySQL 5.7 + Redis 逻辑库 14/15 隔离 E2E 通过（2026-12-26）                                             |
| L2 | 完整区服目录（标签/可见性、`packageId` 校验） | ✅ 已实现并验收 | `packageId` 必填校验、`CommonConfigCache`+`PackageStateConfigCache`、标签过滤与拒绝/隐藏语义已落地；单测/控制器用例与真实 `platform_test_login` 夹具库 E2E 通过（2026-12-26）                                               |
| L3 | 注册人数上限                                  | ✅ 已实现并验收 | 计数/预留表、`ZoneRegisterLimiter`、`PeerUserResolveOperation` 接入、`ZONE_REGISTER_LIMIT`、`/zones` FULL、`ZoneRegisterReconciler`+CLI 已落地；真实 MySQL 用例 11 条与真实进程链路 E2E（顺序/并发/重启）通过（2026-12-26） |

## L1 `envId` 多环境路由

设计依据：`archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md` §3

- [x] **L1.1** 确定环境来源：**未配置 `login.environments` 时默认单一环境 `1`**，使用顶层共享配置（2026-12-26）
- [x] **L1.2** 确定是否允许单网关服务多环境：**已确认支持单网关多环境（E2=B）**——全量切到 `/login/{envId}/*`，移除旧
  `/login/*` 路径；完整隔离 + 允许配置继承复用（2026-12-26）
- [x] **L1.3a** 多环境注册表/`/login/{envId}/*` 路由/每环境独立上下文（目录、会话 Redis、账号对端、渠道、缓存、限流/风控）与审计带
  `envId`：**已实现**（`LoginEnvironmentRegistry` / `LoginEnvironmentFactory` / `LoginGatewayController`）；非法 envId 400
  `INVALID_ENV_ID`，未配置环境 404 `ENV_NOT_FOUND`；同 Redis 逻辑库重复在启动期拒绝（2026-12-26）
- [x] **L1.3b** 真实 Redis 多逻辑库 + 真实资源库隔离环境 E2E：`LoginMultiEnvRealDbAndRedisE2ETest` 使用 Docker 内真实
  MySQL 5.7（`platform_test_login` 夹具库）与真实 Redis（同一实例 DB 14/15），验证两环境同键名 `st_/si_/sloc_` 隔离、跨环境票据
  401、`/login/{envId}/*` 路由与旧路径移除；3/3 通过（2026-12-26）

## L2 完整区服目录（标签/可见性、`packageId` 校验）

设计依据：`archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md` §4

- [x] **L2.1** 拍板并固化 `packageId` 口径：**/zones 与 /choose 必填**；trim 后 1–10 位纯数字、拒绝前导零；缺失/非法
  400（2026-12-26）
- [x] **L2.2** 网关装配只读 `CommonConfigCache` + `PackageStateConfigCache`（复用 `misc`，不复制规则）：资源库模式下每环境独立加载并
  30s 周期刷新（`login.package-state.refreshMs` 可配）；初始加载失败拒绝启动，运行期刷新失败保留旧快照；未配置资源库时禁用过滤（fail-open）（2026-12-26）
- [x] **L2.3** 统一区服标签解析（兼容 `# , ; |` 与空白），`Allowed/Hidden/DenyZoneTags` 应用到 `/login/{envId}/zones` 与
  `/login/{envId}/choose`；`CanaryRouter` 同步支持 `#` 分隔（2026-12-26）
- [x] **L2.4** 设计确认：Hidden 标签仅隐藏展示、允许直接 `/choose`；`Deny`/未命中 `Allowed` 的区服不显示且 `/choose` 拒绝；与
  `CanaryRouter` 可见性同时满足才展示/可选（2026-12-26）
- [x] **L2.5** 默认行为：查不到 `(envId, packageId, version)` 或 `IsUsing=0` → 不过滤并记录 WARN 审计（
  `packageFilterBypassed`）；拒绝 reason 为 403 `ZONE_PACKAGE_DENIED`；审计只记 client/accountId/zoneId/packageId；包版本取环境资源库
  `CommonConfig.defaultPackageVersion`（缺省 `1.0`）（2026-12-26）
- [x] **L2.6** 补单测、真实资源库只读夹具与隔离环境 E2E：单测 `PackageVisibilityTest`、控制器用例与多环境路由用例通过；真实
  Docker MySQL 5.7 运行 `ResourceZoneLoaderRealDbTest`（2 通过、1 条需额外 `login.it.*` 的合服指定断言跳过）与
  `LoginMultiEnvRealDbAndRedisE2ETest`（3/3 通过，覆盖 version 取 DB、Allowed/Deny/Hidden、fail-open、`packageId`
  400）（2026-12-26）

## L3 注册人数上限

设计依据：`archive/plans/done/login-gateway-registration-limit-plan-2026-12-26.md` §3–§5

- [x] **L3.1** 设计确认：累计注册角色/用户数（含已删除），合服后按有效目标区/单元归集；删除不释放、合服累加、迁移携带；达到上限仅拦新建角色（已有角色可登录）；
  `/zones` 展示满员；写入者为 `mainserver` 新建路径；存储为所有者持久化累计计数表；开关口径默认
  `EnableLimitRegister=1 且 MaxRegisterCount>0`
- [x] **L3.2** 并发与幂等：`ZoneRegisterLimiter` 预留→创建→确认/失败释放；名额为单条条件更新，超时接管不重扣、同账号并发重试不双扣、状态在资源库不依赖节点内存；
  `ZoneRegisterLimiterRealDbTest` 覆盖并发不超发/释放/接管/删角色重建（6/6，2026-12-26）
- [x] **L3.3** 删除角色/合服/迁移口径（选 B：删除不释放、合服累加、迁移携带）与对账/修复脚本：`ZoneRegisterReconciler` +
  `ops-toolkit` 的 `ZoneRegisterReconcileMain`（合服累加、欠账只上调、超时 PENDING 清理、超时 RESERVED 只报告；默认 dry-run、
  `--apply` 才写、`--report` 落盘）；`ZoneRegisterReconcilerRealDbTest` 5/5 通过（2026-12-26）
- [x] **L3.4** 新增 `UserResolveOutcome.ZONE_REGISTER_LIMIT`（线格式新枚举，`mainserver`/`loginserver` 同批发布）；网关
  `/choose` 返回 409 `ZONE_REGISTER_LIMIT`；`AccountCodecsTest` 往返用例通过（2026-12-26）
- [x] **L3.5** `PeerUserResolveOperation` 仅在新建用户分支执行预留/确认/释放；已有角色复用分支不碰上限；上限开关取有效区服
  `EnableLimitRegister=1 && MaxRegisterCount>0`；超限不产生 account2zone/userdata（2026-12-26）
- [x] **L3.6a** 单测/并发/真实 MySQL 用例：`ZoneRegisterLimiterRealDbTest` 6/6、`ZoneRegisterReconcilerRealDbTest` 5/5、
  `mainserver` 登录相关 43 条、`loginserver` 全量 194 条通过；`ops-toolkit` 的 `ZoneRegisterReconcileMain` 对 Docker 资源库
  dry-run 冒烟通过（2026-12-26）
- [x] **L3.6b** 真实 `mainserver` 进程 + 网关建号/满员链路 E2E（2026-12-26）：独立 MySQL 5.7/Redis + 真实 mainserver
  (61234/61235) + 真实 loginserver(17300)；达到上限前 2 个成功、第 3 个 409 `ZONE_REGISTER_LIMIT`、`/zones` 显示
  FULL、满员时已有角色可登录；重启主服后计数保持且拒绝/满员/复用不变；8 并发选服恰好 2 成功 6 拒绝（不超发）
- [x] **L3.6c** 对当前环境（即生产环境）只读执行 `ZoneRegisterReconcileMain` dry-run 审计，并确认无第二写入方维护
  `zoneconfig.CurRegisterCount`：`DRY-RUN`、`stalePending=0 staleReserved=0`、无差异无修复；`resource` 库 18 服计数 0 与
  `CurRegisterCount=0` 一致，无计数器/预留/合服行；全仓仅初始化种子写该列，运行期只读，资源库无触发器/例程/事件（2026-12-26，证据
  `platform-results/2026-12-26_login-register-reconcile/`）

## 实施前置确认汇总

- [x] 包体/环境：单网关多环境、`packageId` 必填（缺失/空 400）、无配置 fail-open、Hidden 允许直接选服已确认并实现
- [x] 注册上限：R1–R4、R9（计数对象、合服口径、权威写入者、计数存储方式、`EnableLimitRegister` 语义）已确认并按 §6
  实施（2026-12-26）
- [x] 验收环境（L1/L2）：Docker MySQL 5.7 + Redis 真实实例；独立 `platform_test_login` 夹具库、Redis 专用逻辑库 14/15（用例内
  `FLUSHDB` 仅这两个库）、真实 `RpcServer` 契约桩；
  `mvn -o -pl loginserver test -Dplatform.db.properties=... -Dplatform.redis.endpoint=127.0.0.1:6379` 全量 192 条通过、仅
  1 条可选合服断言跳过（2026-12-26）
- [x] 注册上限（L3）真实库验收环境：Docker MySQL 5.7 + Redis；独立 `platform_test_register` 夹具库（用例内清理
  `zone_register_reservation/counter/zoneconfig/zoneunit/zonemergerecord`）
- [x] 注册上限（L3）真实进程链路验收环境：独立 Docker MySQL 5.7 + Redis；真实 `mainserver` 61234/61235、真实 `loginserver`
  17300、渠道桩 17400；验证后停止进程并删除隔离容器（2026-12-26）

## 完成判据

- 三条主线全部勾选并经真实隔离环境验收（L1/L2 只读库 + HTTP，L3 需并发与真实建号路径）；
- `login-gateway-plan.md` §9.1 已按实际结果回写“已交付/未交付”；
- `plan-todo.md` 对应条目状态与本清单一致。
