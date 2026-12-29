# 外部集成测试配置与真库副作用治理（2026-12-22）

## 目标

盘点并统一所有需要真实 MySQL / Redis 的测试配置，**默认 `mvn test` 直接连接本机真实数据库**，
同时保证写入型测试只写隔离测试库，不污染业务库。

> **口径变更（2026-12-28，用户确认）**：所有 DB 相关测试都连真实数据库；默认 `mvn test`
> 也直接连本机真库，缺配置 / 缺驱动 / 连库失败直接失败，不再用 `Assume` 静默跳过或依赖
> `-Preal-db-tests` 才启用；写入必须使用隔离测试库（`platform_test_*`）。显式 `-D` 覆盖与
> `real-db-tests` profile 仅保留为兼容入口，不再是默认测试的前置开关。

## 当前状态

**✅ 已完成（2026-12-29）**：工作项 1–6 全部落地并验收；根目录全量 `mvn -B test` 默认真库回归
**5180 条 / 0 失败 / 0 错误 / 26 条显式条件跳过**（DB 默认真库路径 0 条静默跳过），
证据见 `archive/reports/external-integration-regression-2026-12-29.md`。
三服真多进程联调属 `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` 后续独立验收项，
不再挂在本计划下。

### 已完成要点

- **默认入口**：根 POM 与 Boot 模块（`gm` / `paymentserver` / `loginserver`）的 Surefire
  默认注入 `platform.db.properties` / `gm.db.properties`，指向仓库内本机开发配置
  `gm/gm-db.properties`；显式 `-D` 仍可覆盖。
- **失败语义**：GM、支付、`misc`、`mainserver`、`server-rpc`、`crossserver`、`loginserver`
  的 DB 夹具均移除“缺配置 / 缺驱动 / 配置缺失就 `Assume` 跳过”，改为直接抛错。
- **驱动**：`misc` 测试作用域默认带 MariaDB Connector/J（LGPL-2.1）；各模块夹具默认驱动
  为 `org.mariadb.jdbc.Driver`，仍尊重配置里的 `driver`。
- **写入隔离**：所有写入型 DB 用例统一落到独立 `platform_test_*` 库；战区测试统一为
  `platform_test_warzone`，由测试夹具自动建库 / 补表；主服资源库 / 玩家分片相关写入
  分别使用 `platform_test_resource*` / `platform_test_item*` 等隔离库。
- **资源库 golden**：主服资源库基线（含 `zoneunit` 组与 userlog 新参数）已重新生成
  `mainserver/src/test/resources/golden/{resource-db,db-selector}.tsv`。
- **Redis 边界**：本轮按用户确认聚焦 DB 测试默认真库；仍需显式 `test.redis.host/port` 或
  `platform.redis.endpoint` 的压测 / 混沌 / 登录 E2E 保留可选用例跳过，不改变 DB 默认真库要求。

### 测试依赖盘点（工作项 1）

| 模块 | 默认连接配置入口 | 写入隔离库 | 说明 |
|---|---|---|---|
| `gm` | `gm/gm-db.properties`（`GmTestDatabase` 也会回退 `application.yml`） | `platform_test_gm_*` | 审计 / 风控 / 命令 / 审批 / 参数发布 / 配置快照 / 表重载 |
| `paymentserver` | `gm/src/main/resources/application.yml` | `platform_test_pay` | 订单存储真库用例 |
| `misc` | Surefire 注入 `platform.db.properties` → `gm/gm-db.properties` | `platform_test_permit` / `platform_test_mail*` / `platform_test_config*` 等 | MariaDB 驱动默认在测试作用域 |
| `mainserver` | `MainserverTestDatabase`（`platform.db.properties` / `gm.db.properties` 回退约定配置） | `platform_test_*`（counter / jdbc / object_storage / item / mail / register / zone_runtime / resource 等） | 资源库只读基线自动换库名到 resource；写入统一隔离库 |
| `server-rpc` | 根 Surefire 注入 `platform.db.properties`，`warzone.db.properties` 优先覆盖 | `platform_test_warzone` / `platform_test_zone` | `TestDatabases` 自动建库补战区表，移除 `Assume` |
| `crossserver` | 同上（`warzone.db.properties` → `platform.db.properties`） | `platform_test_warzone` | `CrossServerDbTestSupport` 自动补表；多进程共用隔离战区库 |
| `loginserver` | 模块 Surefire 注入 `platform.db.properties` | `platform_test_login`（E2E） / 只读 `resource` | 真 Redis E2E 仍需可选 `platform.redis.endpoint` |

### 验证记录（2026-12-28）

- 全量编译：`mvn -B -DskipTests test-compile` → `BUILD SUCCESS`。
- 默认真库：`gm` 42/42、`paymentserver` 6/6、`misc` 546/546、`server-rpc` 120/120、
  `crossserver` 12/12 真实库端到端通过。
- `loginserver`：`LoginMultiEnvRealDbAndRedisE2ETest` 3/3（真库 `platform_test_login` +
  真 Redis DB 14/15）；`ResourceZoneLoaderRealDbTest` 2 条通过 + 1 条可选合服断言跳过。
- `mainserver`：DB 夹具相关 157 条 + 额外 19 条（`ItemStoreConfigTest` /
  `JdbcItemCommandRecordStoreTest` / `JournalItemAuditStoreTest`）通过；资源库 golden 已重生成。
- 根目录全量 `mvn -B test`（JDK 25，默认真库）于 2026-12-28 复跑：首次运行仅命中既有 HEAD 基线
  `gm-web` 前端产物哈希漂移，执行 `npm run build` 重建 `gm-web/dist` 后复跑 **BUILD SUCCESS**，
  **5180 条 / 0 失败 / 0 错误 / 26 条显式条件跳过**（DB 默认真库路径 0 静默跳过）。
  完整计数、跳过原因、静态守卫与环境版本见 `archive/reports/external-integration-regression-2026-12-29.md`。

## 实施原则

1. 默认 `mvn test` 连接本机真实数据库；缺配置、缺驱动或连库失败必须让测试失败，不再静默跳过。
2. 默认连接信息由各模块 Surefire 注入（`platform.db.properties` / `gm.db.properties`），
   `-D` 显式属性仍可覆盖；`real-db-tests` profile 保留为兼容开关，不再是启用真库测试的必要条件。
3. 不读取、打印、复制或提交凭据；失败信息只报告配置来源、目标 schema 标识等非敏感信息，
   不回显连接串或密码。
4. 写入型 DB 测试必须使用独立 `platform_test_*` 库，自动建库 / 补表并可重复执行；清理失败必须
   让测试失败。追加式审计等不能安全回滚的用例只在隔离测试库执行。
5. 不得通过删除共享业务表数据来清理测试；战区等共享隔离测试库按唯一 purpose / 节点 id 清理。
6. 保留 `-Dwarzone.db.properties` / `-Dplatform.redis.endpoint` 等显式覆盖入口供特殊环境使用。

## 工作项

| 序 | 工作 | 完成判据 | 状态 |
|---|---|---|---|
| 1 | 全仓盘点外部依赖测试及其参数、配置回退、跳过逻辑 | 清单覆盖 DB / Redis / 其他服务；区分真集成测试与配置单测 | ✅ 2026-12-28（见上表） |
| 2 | 为 GM JDBC 用例统一配置读取与默认真库入口 | 默认 `mvn test` 可直接运行 GM DB 用例；缺配置 / 驱动直接失败；写入隔离 | ✅ 2026-12-28（42/42） |
| 3 | 统一其他模块默认配置与隔离入口，消除重复 / 冲突参数 | 各模块 Surefire 默认注入，夹具统一回退；减少逐条 `-D` | ✅ 2026-12-28 |
| 4 | 按写入副作用分类并补齐隔离、fixture 唯一性及清理 | 写用例只写 `platform_test_*`；自动补表 / 清理失败即红 | ✅ 2026-12-28 |
| 5 | 更新各模块 README、数据库 / 测试说明与计划状态 | 文档命令可直接执行，描述与实际默认行为一致 | ✅ 2026-12-28（本同步） |
| 6 | 分别运行默认测试与显式集成测试，核对副作用 | 默认测试真实执行 DB 断言；全量回归与清理结果有记录 | ✅ 2026-12-29（全量 5180/0/0/26，真库 0 静默跳过，见证据报告） |

## 恢复入口

本计划已收口归档至 `archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md`；
后续三服真多进程联调按 `docs/plans/todo/cross-server-matchmaking-plan-2026-12-21.md` 独立执行。

## 验收边界

- 不能只以“少传一个参数”作为完成标准；配置更方便但意外写业务库不算完成。
- 真实写路径仍需真实数据库证据；优先使用隔离测试 schema。不得把“跳过”当作通过。
- 测试清理本身失败、跳过原因不明确、或目标库无法确认时，不得记为通过。
- 本计划不改变业务数据库 schema，也不自动执行迁移或清空表。
