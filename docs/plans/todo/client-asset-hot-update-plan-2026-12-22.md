# 客户端资源热更设计（H5 外壳 + 多游戏应用）

> 状态：设计定稿，**R0–R4 已实施**（2026-12-23）。
> 日期：2026-12-22。
> 范围：H5 客户端（`client/`）及其后续游戏应用（`games/*/client/`）的**资源热更**，不含服务端代码热更与玩法配置热更（后者已有 `90_1_0` 配置握手链路）。
> 灰度使用范围以 `docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` §2 为准：本设计属于白名单 W1（客户端资源）。
> **加载链路补完**：R0–R4 的清单/校验/原子指针已落地；方案 A（Service Worker + 固定引导页）已按 `docs/plans/todo/a0-a6-client-loading-design-2026-12-24.md` A0–A6 实施（2026-12-26），页面已按 build 桶经 SW 加载，回退/灰度/入口注入真正生效；方案 B（外壳与游戏工程拆分）仍为多游戏目标形态，见 `docs/plans/todo/client-hot-update-ab-design-2026-12-24.md`。

## 1. 结论

客户端资源热更 = **版本化清单（manifest）+ 内容寻址的不可变资源 + 本地缓存 + 原子切换**。

灰度组只决定「客户端拿到哪一份清单」，不改变资源文件本身；这与现有的灰度分流（组决定可见区服、风控快照分组）是正交的两条链路。

多游戏后，模型升级为**「一个外壳（shell）+ 每游戏一个应用（app）」**：外壳常驻并自身可热更，游戏资源按 `appId` 懒加载，所有 app 共享一个内容寻址池（CAS）去重。

## 2. 现状（证据）

| 事实 | 证据 |
|---|---|
| 客户端产物是整包，`index.html` 引用哈希文件 | `client/dist/index.html`：`/assets/index-CjjcyStl.js`、`index-CqUbFhJO.css` |
| 没有资源清单 / Service Worker / 下载器 | `client/src/` 搜索 `manifest/hotupdate/patch/cdn` 零命中 |
| `clientVersion` 是硬编码字符串，只用于灰度分组 | `client/src/state/session.ts` 的 `clientVersion: 'h5-ddz-0.1'`；`CanaryRouter.groupOf(accountId, clientVersion)` |
| 登录侧只回显灰度组，不下发资源信息 | `ZoneDirectoryView`（`zones` + `canaryGroup`） |
| 已有「配置握手」，但只覆盖玩法配置 | `90_1_0` `ConfigHandshakeRequest/Response`（`proto/.../activity/config_handshake.proto`） |
| 构建产物随仓库提交 | `client/dist/`、`gm-web/dist/` |
| 当前只有一个客户端、两个游戏模块 | `client/`；`games/doudizhu`、`games/doudizhu-room` |

**结论**：当前没有资源级热更；`clientVersion` 不是资源版本号。

## 3. 目标与非目标

**目标**
- 启动时发现新资源、增量下载、校验后原子切换、失败可回退。
- 同一机制支持灰度：不同组拿到不同资源版本。
- 加新游戏只需加目录与清单，不改加载器。
- 不改动现有选服灰度与玩法配置握手。

**非目标**
- 服务端代码热更、玩法配置热更。
- 原生客户端商店级更新（清单模型可复用，但不在本设计）。

## 4. 已决策项（用户 2026-12-22 拍板）

| # | 问题 | 决策 |
|---|---|---|
| 1 | 灰度粒度 | **实现 C 能力，默认走 A**：默认跟随账号灰度组；可用独立资源组覆盖 |
| 2 | 更新策略 | **C**：大厅（不在房间）静默更新，牌桌内只提示 |
| 3 | 资源范围 | **A + B**：应用外壳 + 运行时资源（纹理/音频/字体） |
| 4 | 托管形态 | **C**：nginx 起步，URL 前缀可配置以平滑切 CDN |
| 5 | 发布入口 | 独立页面或 **GM 页面均可** |

## 5. 多游戏模型

```
client/                     外壳：登录、选服、大厅、SDK、资源加载器
games/doudizhu/client/      游戏应用：牌桌、规则 UI
games/<new>/client/         以后的新游戏
```

- **外壳（shell）**：常驻，负责清单解析、下载、缓存、切换；自身也热更。
- **应用（app）**：按 `appId` 懒加载，进入游戏时才拉其清单与资源。
- **共享资源**：所有 app 共用一个 CAS，按 sha256 去重。

## 6. 清单与目录布局

外壳清单（常驻、很小，`no-cache`）：

```jsonc
// /h5/manifest.json
{
  "schema": 2,
  "shellBuildId": "b-shell-2026-12-22-8f3a2c",
  "apps": ["doudizhu", "mahjong"],
  "files": [ { "path": "shell/index-xxxx.js", "integrity": "sha256-..." } ]
}
```

应用清单（进入游戏时才拉）：

```jsonc
// /h5/apps/doudizhu/g/{group}/manifest.json
{
  "schema": 2,
  "appId": "doudizhu",
  "buildId": "b-ddz-2026-12-22-1a2b3c",
  "group": "canary-a",
  "minShell": "b-shell-2026-12-22-8f3a2c",
  "files": [
    { "path": "assets/table-bg-1a2b.png", "logical": "table/bg",
      "size": 4567, "integrity": "sha256-..." }
  ]
}
```

存储布局：

```
/h5/
  manifest.json                      # 外壳清单
  assets/{sha256前2}/{sha256}.{ext}   # 全局 CAS，跨 app 去重
  apps/doudizhu/
    g/canary-a/manifest.json         # 组 → buildId 指针
    g/default/manifest.json
```

要点：
- `buildId` 是版本号（时间戳 + git 短哈希或文件哈希根）。
- 每个文件带 `integrity`（sha256/SRI），下载后逐个校验。
- B 类资源带 `logical` 逻辑名，代码用 `table/bg` 查询，不写死哈希。
- 清单本身很小，永远 `no-cache`，是唯一需要「每次问一下」的东西。

## 7. 灰度解析链（C 能力，默认 A）

对一个 app 求「用哪份清单」，按顺序取第一个命中：

1. **显式 `assetGroup` 覆盖**（实验/定向验证，`localStorage: h5.assetGroup.{appId}` 或服务端下发）—— C 能力
2. **账号灰度组 `canaryGroup`**（`/login/zones` 已回显）—— 默认 A
3. **`default`**

默认行为与现状一致（A）；需要时可只对某个 app 单独灰度（C），互不影响。

发布侧只需改「组 → buildId」指针：放量 = 更多组指向新 build；回滚 = 指回旧 build（旧目录仍在，无需重传）。

## 8. 客户端加载流程

```
外壳启动
 ├─ 拉外壳 manifest → 比对/增量 → 校验 → 原子切换（可回退）
 └─ 大厅选择游戏时
      ├─ 解析该 app 的 group（覆盖 > 灰度组 > default）
      ├─ 拉 apps/{appId}/g/{group}/manifest.json
      ├─ 校验 minShell（过旧则提示刷新外壳，不阻塞其他游戏）
      ├─ 缺失资源从 CAS 下载并校验
      └─ 原子切换 app buildId → 加载该游戏入口
```

不变量：
- **原子性**：全部文件校验通过才切换 `buildId`，杜绝新旧混用。
- **可回退**：切换前保留旧 build；新 build 启动失败则回退并重载。
- **缓存介质**：优先 `Cache Storage`（`caches.open('h5-' + buildId)`），配额不足时清理最旧的 N 个 build。

## 9. 更新策略（决策 C）

- 不在房间（`session.roomId === ''`）：静默更新，下次进入生效。
- 在牌桌内：只提示「有新版本，本局结束后刷新」，不打断局面。

## 10. 缓存与完整性

| 资源 | `Cache-Control` |
|---|---|
| `manifest.json` | `no-cache` |
| `index.html`（每个 build） | `no-cache` 或短 TTL |
| `assets/*`（哈希文件） | `public, max-age=31536000, immutable` |

- 用清单里的 `integrity` 校验，防 CDN/中间人篡改与半包。
- 半包检测：下载完再算一次哈希，不匹配即丢弃重下。

## 11. 服务端与构建侧

1. **构建脚本**：`vite build` 后遍历产物生成清单（`buildId`、哈希、`logical` 映射），外壳与每个 app 各一份。
2. **部署布局**：`builds/{buildId}/` 归档，永不覆盖；`manifest.json` 只是小指针文件。
3. **GM 页面**：一张 **app × group 矩阵**，显示当前 `buildId`，支持「发布 / 回滚 / 指定组」，复用现有 GM 权限与审计日志。
4. **语义分离**：`clientVersion` 继续用于灰度分组；清单里的 `minShell` 只用于「外壳太旧，强制刷新」，两者不混用。

## 12. 失败模式

| 失败 | 处理 |
|---|---|
| 清单拉取失败 | 用本地缓存继续，后台重试 |
| 单个文件下载失败（半包） | 有限次重试，仍失败则放弃本次更新 |
| 哈希不匹配 | 丢弃重下；连续失败告警 |
| 新 build 启动即崩 | 回退旧 `buildId`，熔断（同 build 失败 N 次标记不可用） |
| 配额不足 | 清理旧 build 后重试 |
| 某 app 清单缺失 | 该游戏不可进入，其他游戏不受影响 |
| `minShell` 不满足 | 提示刷新外壳，不下载该 app 资源 |
| 某 app 下载失败 | 只回退该 app，外壳与其他 app 正常运行 |

指标建议：`h5_update_manifest_failures`、`h5_update_download_failures`、`h5_update_rollbacks`、`h5_update_active_build{app,group}`、`h5_update_duration_ms`。

## 13. 分阶段

| 阶段 | 内容 | 验收 | 状态 |
|---|---|---|---|
| R0 | 构建产出外壳 + app 清单、CAS 目录 | 可重复、哈希一致、跨 app 去重 | ✅ `scripts/gen-hotupdate.mjs` + `client` 的 `npm run release` |
| R1 | 外壳 loader：比对 → 下载 → 校验 → 原子切换 → 回退 | 断网/半包/坏包用例 | ✅ `client/src/hotupdate/loader.ts`（指针与资源分离，失败保留旧版） |
| R2 | app 懒加载 + `logical` 映射（B 类） | 新增一个 app 只加目录不改 loader | ✅ `assets.ts`（逻辑名解析）+ `runtime.ts`（按 app 聚合结果） |
| R3 | 灰度解析链（覆盖 > 灰度组 > default） | 两组加载不同版本、回滚即恢复 | ✅ `groups.ts` + `prefs.ts` + `bootstrap.ts` |
| R4 | GM app×group 矩阵页 + 指标 | 可观测、可回滚 | ✅ `gm` 的 `asset` 模块（矩阵 / 提升 / 流水）+ `gm-web` 的「客户端资源」页 |

**测试**：`client` 56 条 vitest（新增 25 条覆盖解析链、清单校验、完整性、更新事务、回退语义、启动崩溃保护与指标）、`vue-tsc` 严格检查与 `vite build` 通过；`gm` 新增 `AssetReleaseStoreTest` 8 条，GM 模块全量测试通过；`gm-web/frontend` 构建通过。

**接线情况**：
- `main.ts` 在挂载前跑一次 `bootstrapUpdates`，挂载成功才 `markHealthy`（清除启动标记）。
- `App.vue` 离开房间时再检查一次，有新版显示提示条；在牌桌内只提示不刷新。
- 启动崩溃保护（`bootGuard.ts`）：同一 build 连续失败 3 次自动回退指针。
- 指标（`metrics.ts`）：进程内计数，控制台 `h5UpdateMetrics()` 可查。
- `bootstrapUpdates` 仍然默认关闭，只有部署时配置 `VITE_ASSET_BASE_URL` 才启用（开发期没有 `/h5/` 目录，无条件请求只会制造 404 噪音）。

## 14. 风险与开放细节

- **B 类的收益依赖美术资源到位**：`client/src/table/TableView.ts` 目前几乎全部用代码绘制，B 类要在真正引入纹理/音频后再启用，机制先预留。
- **未登录时的资源版本**：首版用「登录后记住组」，因为牌桌业务在登录之后；若以后要在登录页就区分版本，可由 CDN 边缘按 cookie 选清单。
- **缓存配额**：移动端 H5 配额有限，旧 build 清理策略需要实测后再定保留个数。
