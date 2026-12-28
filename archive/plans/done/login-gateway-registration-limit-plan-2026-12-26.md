# 登录网关下一阶段：区服注册人数上限设计

编写日期：2026-12-26
状态：**已实现并通过真实 MySQL 用例、真实进程链路 E2E 与现网只读审计验收（2026-12-26）**（不改变 `login-gateway-plan.md` 核心
P1–P6 契约）
关联：`archive/plans/done/login-gateway-plan.md`、`archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md`、
`archive/plans/done/login-gateway-remaining-todo.md`。

## 1. 事实与问题

| 事实                                                                                                                                      | 位置                               |
|-------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------|
| 资源库 `zoneconfig` 有 `EnableLimitRegister`、`CurRegisterCount`、`MaxRegisterCount`、`MaxOnlineCount`                                    | `db/schema/05-resource.schema.sql` |
| `ZoneConfig`/`ZoneLoader` 仅读取这些字段，未发现业务代码用 `enableLimitRegister()`/`getCurRegisterCount()`/`getMaxRegisterCount()` 做准入 | `mainserver` 全仓搜索              |
| `Zone.isUserFull()` 只比较在线人数与 `MaxOnlineCount`                                                                                     | `mainserver/.../zone/Zone.java`    |
| 网关不直连分片库；账号/用户状态写入与准入由 `mainserver` 状态所有者裁决                                                                   | `login-gateway-plan.md` §6         |

原 `CurRegisterCount` 无明确维护者与并发写路径；不能直接把它当作可靠事实源。

## 2. 已确认需求口径（2026-12-26）

| 项                       | 决定                                                                                           |
|--------------------------|------------------------------------------------------------------------------------------------|
| 计数对象                 | **历史累计注册角色/用户数**（`account2zone`/`userdata` 维度），含已删除角色；不是当前活跃行数  |
| 作用域                   | **合服后有效目标区/单元归集**                                                                  |
| 删除角色                 | **不释放名额**（累计口径）                                                                     |
| 合服                     | **累加历史计数**，归集到有效目标区/单元                                                        |
| 迁移                     | **保留/携带计数，不重算**                                                                      |
| 达到上限后的登录         | **仅拦截新建角色**；已有角色仍可正常登录和游戏                                                 |
| 列表展示                 | **`/zones` 展示满员**：满员区服标记为不可选；`/choose` 返回明确拒绝原因                        |
| 上限开关语义（默认实现） | `EnableLimitRegister=1` 且 `MaxRegisterCount>0` 才启用；否则不限制                             |
| 拒绝原因                 | 新增独立原因 `ZONE_REGISTER_LIMIT`（`UserResolveOutcome` 线格式/网关 reason 同批发布）         |
| 写入者（默认实现）       | `mainserver` 的 `user.resolveOrCreate` 新建用户路径；网关不写计数                              |
| 存储（默认实现）         | 状态所有者内持久化累计计数（新增幂等计数表/DDL，单独迁移评审）；不能只靠 `userdata` 实时 COUNT |

因此计数必须为持久化累计值：删除不扣减、合服累加、迁移携带。

## 3. 设计要点

1. **建号路径**：`PeerUserResolveOperation` 解析出有效区服后、确认需要新建用户前检查上限；已有用户直接放行（不受上限影响）。
2. **原子性与幂等**：同一账号并发/重试选服必须幂等，只有真正新建分支消耗名额；采用预留→创建→确认/失败释放的可恢复流程，保证多网关并发、重试、owner
   切换不超发/不重扣。
3. **合服/迁移**：计数按有效目标区/单元归集，合服累加、迁移携带；提供可回放的修复/对账脚本（按历史来源重建并记录差异）。
4. **配置**：上限开关与上限值来自该环境资源库 `zoneconfig`（按环境隔离）；`zoneconfig.CurRegisterCount`
   若需同步展示必须由唯一所有者维护，不能与独立计数表形成双写事实源；优先由所有者计数作为权威值。
5. **目录展示**：`/zones` 需要满员快照。由权威计数产生只读快照（例如经 owner 提供的只读能力/汇总），不能把网关本地猜测当事实；未取得可靠快照时不得误报满员。输出：
    - 满员：`state=FULL`、`selectable=false`（或稳定等价字段，需与前端约定）；`/choose` 仍以 owner 判断为准，返回 409
      `ZONE_REGISTER_LIMIT`。
    - 其他区服保持既有状态。
6. **错误口径**：
    - 新建超限：`UserResolveOutcome.ZONE_REGISTER_LIMIT`（新增 wireId，网关 HTTP 409 + reason `ZONE_REGISTER_LIMIT`）；需
      `mainserver`/`loginserver` 同批发布。
    - 已有角色登录：正常 `OK`。

## 4. 验收判据

- 达到上限前最后一个新建成功，下一个新建被拒绝且不产生半建 user/account2zone；
- 已有角色在上限满时仍能登录；
- 删除角色不释放名额；合服累加、迁移保留计数；
- 多网关并发、重试、owner 切换不超发/不重扣；
- `/zones` 展示满员状态与实际 owner 拒绝一致；未启用上限时行为不变；
- 计数修复/对账脚本可回放并记录差异；
- 真实隔离 MySQL/Redis/mainserver 环境覆盖上述路径，`loginserver`/`server-rpc`/`mainserver` 测试全绿。

## 5. 实施前置

- 新增计数表 DDL/迁移评审；
- 明确 `/zones` 满员快照的读取接口与前端字段约定；
- [x] 上线前只读数据审计 `EnableLimitRegister/MaxRegisterCount/CurRegisterCount` 的现网值及维护方，避免第二写入方（2026-12-26
  完成，见 §7）。

## 6. 实施结果（2026-12-26）

| 项         | 落地                                                                                                                                                                                                                                                                                                              |
|------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| DDL        | `db/schema/07-resource.schema.sql`（`zone_register_counter` / `zone_register_reservation`）；`LocalResourceDbInitializer` / `OpenServerMain` 必需表校验纳入两表；真实库夹具 `db/test-fixtures/100-platform_test_register.fixture.sql`                                                                             |
| 计数与幂等 | `mainserver/.../user/login/ZoneRegisterLimiter`：`PENDING→RESERVED→CONFIRMED`；名额扣减为单条条件更新 `RegisterCount+1 WHERE RegisterCount<max`；超时接管不重复计数；释放先删 Token 匹配行再回退计数；`CONFIRMED` 在角色删除后重新创建时复位并占新历史名额                                                        |
| 建号路径   | `PeerUserResolveOperation` 仅在新建用户分支调用预留/确认/释放；已有角色复用分支不碰上限；超限返回 `UserResolveOutcome.ZONE_REGISTER_LIMIT`                                                                                                                                                                        |
| 契约与网关 | `UserResolveOutcome.ZONE_REGISTER_LIMIT`（`mainserver`/`loginserver` 同批发布）；网关 `/choose` 映射 409 `ZONE_REGISTER_LIMIT`；`/zones` 由 `ZoneDirectory.registerFullZoneIds()`（读 `zone_register_counter` + `zoneconfig` 上限）输出 `state=FULL` / `selectable=false`，快照读取失败返回空集不误报             |
| 合服/对账  | `ZoneRegisterReconciler` + `ops-toolkit` 的 `login.ZoneRegisterReconcileMain`：按 `zonemergerecord` 合服累加（单条自连接 `UPDATE`，可重跑不重复累加）、欠账上调到已计数预留下界（只上调不下调）、超时 PENDING 清理、超时 RESERVED 只报告不改；默认 dry-run、`--apply` 才写、支持 `--report` 落盘                  |
| 真实库用例 | `ZoneRegisterLimiterRealDbTest` 6/6（并发不超发、失败释放、超时接管不重扣、确认后删角色再注册）；`ZoneRegisterReconcilerRealDbTest` 5/5（合服/多级合服累加、欠账补齐、超时残留、满员/差异只读报告、幂等重跑）；`mainserver` 登录相关 43 条、`loginserver` 全量 194 条通过（2026-12-26，Docker MySQL 5.7 + Redis） |

## 7. 真实进程链路 E2E（2026-12-26）

环境：独立 Docker `mysql:5.7`（127.0.0.1:13307）+ `redis:5.0.5`（16381，独立容器，不动 `zyd-game-*`）；`OpenServerMain` 初始化后把
`90-external/user.schema.sql` 补到玩家分片 `user_z18`（当前真实登录的 `userdata` 在玩家分片；`LocalResourceDbInitializer`
会做这一步，单独跑 `OpenServerMain` 不会）；`zoneconfig` 18 服 `EnableLimitRegister=1, MaxRegisterCount=2`；真实
`mainserver`（TCP 61234 / Peer 61235）与真实 `loginserver`（17300，`refreshMs=5s`）各一个进程，本地渠道桩 17400。

结果（全部通过）：

- **顺序建号**：A、B 注册成功（`createdUser=true`，Redis 写入 `st_/si_/sloc_`），`register_counter=1→2`；C 选服返回
  `409 ZONE_REGISTER_LIMIT`，`counter` 仍 2、`account2zone=2`、C 无 reservation 行；目录刷新后 `/zones` 返回 18 服
  `state=FULL, selectable=false`；满员时 A 再次登录返回 `createdUser=false`、同 userId、新 session、`counter` 仍
  2；reservation 全部 `State=2 (CONFIRMED)`。
- **对账工具 dry-run**（隔离资源库）：只输出 `[full] zoneId=18 ...` 与 `CurRegisterCount=0` 只读差异提示，
  `stalePending=0 staleReserved=0`，无修复动作。
- **进程重启（owner 变更等价场景）**：重启真实 `mainserver` 后，新账号 D 仍返回 409 `ZONE_REGISTER_LIMIT`，`/zones` 仍
  FULL，已有角色 A 仍可登录且 `counter=2`（计数在资源库持久化，不依赖节点内存）。
- **并发**：8 个不同账号同时选服 → 恰好 2 个成功、6 个 `409 ZONE_REGISTER_LIMIT`；`counter=2`、`account2zone=2`、`userdata=2`
  、reservation 2 条 CONFIRMED；目录刷新后 FULL。
- 观察：真实主服启动时 `RoomExtension` 报「互调服务已经启动…操作表已固定」，不影响登录/建号/上限链路（未改无关模块）。

## 8. 现网只读审计（L3.6c，2026-12-26）

当前环境即生产环境（游戏尚未上线）。对 `zyd-game-mysql`（127.0.0.1:3306）`resource` 资源库执行 `ZoneRegisterReconcileMain`
**dry-run**（未加 `--apply`）：`mode=DRY-RUN`、`stalePending=0 stalePendingDeleted=0 staleReserved=0`，无修复动作、无差异提示；审计时
`zoneconfig` 仅 18 服一行（`EnableLimitRegister=0, MaxRegisterCount=1000000, CurRegisterCount=0`），
`zone_register_counter`/`zone_register_reservation`/`zonemergerecord` 均为 0 行，计数一致。

第二写入方排查：全仓 `CurRegisterCount` 仅 `OpenServerMain` 建库种子与 `92-resource.local-overlay.sql` 初始化插入写入；运行期仅
`ZoneLoader`/`ZoneConfig` 读取与 `ZoneRegisterReconciler` 只读比较，无 UPDATE；`RecreateServerMain` 仅改 `IsUsing`
；资源库无触发器、存储过程/函数与定时事件。结论：不存在第二写入方维护 `zoneconfig.CurRegisterCount`。

证据：`platform-results/2026-12-26_login-register-reconcile/`（`AUDIT.md`、`dry-run-report.txt`）。
