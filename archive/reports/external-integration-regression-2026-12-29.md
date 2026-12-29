# 外部集成测试配置与真库副作用治理：全量回归证据（2026-12-29）

- 日期：2026-12-29（首次全量运行 2026-12-28 19:47–20:10；修复既有 `gm-web` 产物哈希漂移后复跑通过）
- 关联规划：`archive/plans/done/external-integration-test-configuration-cleanup-2026-12-22.md`（工作项 6 收口）
- 代码版本：`5fa4cb4`（全量回归期间仅重建 `gm-web/dist` 前端产物，未改 Java / POM / 配置）
- 环境：Windows 10 (10.0.19045) + Microsoft JDK 25.0.4.1 + Maven 3.9.9；
  真实 MySQL 8.4.13（WSL，`127.0.0.1:3306`）+ MariaDB Connector/J 3.5.11（测试驱动）；
  Docker Redis 5.0.5（`127.0.0.1:6379` / `16379`）+ WSL Redis 8.0.5（`127.0.0.1:16379`）

## 1. 可复现命令

```bash
# 工程 maven.compiler.release=25；默认 JAVA_HOME 指向 JDK 11 会在 testCompile 报 Unsupported major.minor version 69.0
export JAVA_HOME=C:/Users/dell/.jdks/ms-25.0.4.1
mvn -B test
```

前置修复（既有 HEAD 基线问题，与本次治理无关）：`GmWebBundleTest.源码哈希与构建时一致` 首次运行失败，
`expected:1efa20f3… but was:8bd6e1f8…`（`gm-web/frontend` 已改源码但未重新 `npm run build`）。
按测试提示在 `gm-web/frontend` 执行 `npm run build`（Vite 8.4.6，Node 24.12.0）重建 `gm-web/dist` 后
`mvn -B -f gm-web/pom.xml test` 4/4 通过，再复跑根目录全量回归。

## 2. 全量回归结果

`mvn -B test`：29 个 reactor 全部 SUCCESS，**BUILD SUCCESS**，耗时 10:39 min。
按每模块 `Results` 汇总：**5180 条测试 / 0 失败 / 0 错误 / 26 条跳过**。

主要真库 / 真 Redis 模块：

| 模块 | 测试数 | 失败 / 错误 / 跳过 | 说明 |
|---|---:|---|---|
| `misc` | 546 | 0 / 0 / 0 | 默认注入 `platform.db.properties`，MariaDB 测试驱动 |
| `server-rpc` | 375 | 0 / 0 / 0 | 战区测试隔离 `platform_test_warzone`，自动建库补表 |
| `mainserver` | 1520 | 0 / 0 / 0 | 资源库 golden 与各项写入隔离 `platform_test_*` |
| `gm` | 529 | 0 / 0 / 0 | `gm-db.properties` 默认真库，写入隔离 `platform_test_gm_*` |
| `paymentserver` | 30 | 0 / 0 / 0 | 订单真库用例落 `platform_test_pay` |
| `crossserver` | 172 | 0 / 0 / 4 | 4 条为显式可选真 Redis 压测/混沌（见 §3） |
| `loginserver` | 205 | 0 / 0 / 4 | 4 条为显式可选真 Redis E2E / 合服断言（见 §3） |

> 备注：`mainserver` 的 XML 报告另有 1 条类级初始化用例（`Tests run` 计数 1521），
> Maven `Results` 聚合为 1520；全仓 XML 合计 5044 条 / 23 跳过，与 `Results` 汇总的差异来自
> Surefire XML 对类级 `@Assume` / 套件初始化的计数口径，不影响 0 失败 / 0 错误结论。

## 3. 跳过清单与逐条原因（按 `Results` 合计 26 条，均为显式条件跳过，无 DB 静默跳过）

| 模块 | 用例 | 条数 | 跳过原因 |
|---|---|---:|---|
| `config-export` | `ConfigArtifactsUpToDateTest` | 1 | 未配置 `LUBAN_EXE`，跳过「产物是否最新」守卫 |
| `config-export` | `LubanStudioServiceTest` | 2 | 未配置 `LUBAN_EXE`，跳过依赖外部工具的导出/校验用例 |
| `engine` | `UdpGroDatagramCountTest`、`UdpReusePortBindTest` | 2 | 仅 Linux/epoll 可验（Windows 上由 `DatagramSocketOptionTest` 守对应负例） |
| `data-support` | `JedisRedisNodeTest` | 3 | 未提供 `-Dplatform.redis.endpoint=host:port`，跳过真 Redis Lua / ZSET / SCAN 用例 |
| `crossserver` | `CrossServerNodeChaosTest` | 2 | 未提供 `-Dtest.redis.host` / `-Dtest.redis.port`，跳过真 Redis 混沌；已有专项真 Redis 证据 `archive/reports/cross-node-chaos-2026-12-27.md` |
| `crossserver` | `CrossMatchLoadTest` | 2 | 未提供 `-Dtest.redis.host` / `-Dtest.redis.port`，跳过真 Redis 压测；已有专项真 Redis 证据 `archive/reports/cross-match-load-2026-12-27.md` |
| `windowbench` | `AssemblyDescriptorTest` + 9 个依赖外部业务服工程 proto 产物的客户端/场景类 | 10 | 纯 game-platform 检出无外部业务服 `target/generated-sources/proto_desc_set` 或发行包描述；机制覆盖见 `PbCodecMechanics*` |
| `loginserver` | `LoginMultiEnvRealDbAndRedisE2ETest` | 3 | 未提供 `-Dplatform.redis.endpoint`，跳过真 Redis E2E；2026-12-28 已单独跑通真库 `platform_test_login` + 真 Redis DB 14/15 的 3/3（见关联规划验证记录） |
| `loginserver` | `ResourceZoneLoaderRealDbTest.configuredMergeRouteCanBeVerifiedAgainstRealSchema` | 1 | 可选合服断言跳过；同类的真资源库用例 `packageVisibilityUsesRealResourceDbAndEnvSpecificRows` 通过 |

> 上述 26 条均来自 `Assume` 的显式外部依赖 / 平台条件；**DB 默认真库路径 0 条静默跳过**。
> 部分 Surefire XML 的 `skipped/message` 为空，原因见对应夹具的 `Assumptions.assumeTrue(...)` 消息。

## 4. 静态守卫与文档校验

- `real-db-tests` / `Assume.assume` 残留：仅保留兼容性 profile、注释与显式可选 Redis / 外部工具 / 平台相关跳过，
  无 DB 夹具静默跳过；完整红线清零归 P1 守门文档 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §4。
- `node scripts/check-doc-links.mjs` → `check-doc-links: 通过`
- `node scripts/check-doc-layering.mjs` → `check-doc-layering: 通过`

## 5. 分模块 `Results` 明细

| 模块 | 运行 | 失败 | 错误 | 跳过 |
|---|---:|---:|---:|---:|
| `base-util` | 54 | 0 | 0 | 0 |
| `config-tables` | 18 | 0 | 0 | 0 |
| `config-export` | 50 | 0 | 0 | 3 |
| `protobuf-support` | 43 | 0 | 0 | 0 |
| `engine-api` | 26 | 0 | 0 | 0 |
| `actor-virtual`（主 / observation-enabled） | 202 / 15 | 0 | 0 | 0 / 0 |
| `engine` | 384 | 0 | 0 | 2 |
| `rpc-core` | 10 | 0 | 0 | 0 |
| `data-support` | 49 | 0 | 0 | 3 |
| `misc` | 546 | 0 | 0 | 0 |
| `server-rpc` | 375 | 0 | 0 | 0 |
| `risk` | 143 | 0 | 0 | 0 |
| `doudizhu-room` | 46 | 0 | 0 | 0 |
| `mainserver` | 1520 | 0 | 0 | 0 |
| `ops-toolkit` | 91 | 0 | 0 | 0 |
| `sql-console` | 64 | 0 | 0 | 0 |
| `proto-gen` | 24 | 0 | 0 | 0 |
| `crossserver` | 172 | 0 | 0 | 4 |
| `actor-pool`（主 / observation-enabled） | 212 / 15 | 0 | 0 | 0 / 0 |
| `engine-demo` | 17 | 0 | 0 | 0 |
| `windowbench`（主 / 次） | 323 / 10 | 0 | 0 | 10 / 0 |
| `gm-web` | 4 | 0 | 0 | 0 |
| `control-plane` | 3 | 0 | 0 | 0 |
| `gm` | 529 | 0 | 0 | 0 |
| `loginserver` | 205 | 0 | 0 | 4 |
| `paymentserver` | 30 | 0 | 0 | 0 |
| **合计** | **5180** | **0** | **0** | **26** |

## 6. 副作用边界

- 默认真库配置注入源：根 POM Surefire `platform.db.properties` / `gm.db.properties` → `gm/gm-db.properties`（无新凭据、不打印凭据）。
- 写入型 DB 用例均落 `platform_test_*` 隔离库（如 `platform_test_warzone`、`platform_test_item_shard_b`、
  `platform_test_gm_*`、`platform_test_pay`、`platform_test_login` 等）；不删除共享业务表数据，测试夹具自动建库 / 补表并在失败时报错。
- 全量回归与前端产物重建未改动业务数据库 schema，也未执行生产迁移。
