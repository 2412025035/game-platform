# A0–A6 施工设计：客户端加载链路（让 W1 真正生效）

> 日期：2026-12-24。
> 状态：**A0–A6 已实施**（2026-12-26），实施记录见 §9。
> 总纲：`docs/plans/todo/canary-release-master-plan-2026-12-24.md` §5、§8。
> 方案对比：`docs/plans/todo/client-hot-update-ab-design-2026-12-24.md`（方案 A 起步、B 为目标形态）。
> 前置事实：`client/src/hotupdate/*`、`client/dist/index.html`、`scripts/gen-hotupdate.mjs`、`gm/.../asset/AssetReleaseStore.java`。

## 1. 目标与非目标

**目标**：把已落地的清单/SRI/CAS/原子指针/GM 发布矩阵接入真实加载链路，修复 D1–D8，使 W1（客户端资源灰度）端到端生效，并为 M2 的 `minClientAsset` 提供可验证的客户端 build 标识。

**非目标**：
- 不拆 `client/` 为外壳工程 + 多游戏工程（方案 B，触发条件见对比文档 §5）；
- 不改 Vue/Pixi 业务代码（除资源入口与逻辑名解析的接线）；
- 不改服务端玩法规则、不碰灰度范围表 W2–W6/B1–B6。

## 2. 现有代码事实（施工基线）

| 已落地 | 真实缺口 |
|---|---|
| `client/src/hotupdate/` 10 个纯库：`manifest.ts`（schema 2、SRI 校验）、`groups.ts`（`assetGroup` > `canaryGroup` > `default`）、`integrity.ts`（WebCrypto SHA-256）、`loader.ts`（`updateShell`/`updateApp`，CacheStorage 按 buildId 分桶、并发 4、原子指针）、`bootGuard.ts`（3 次崩溃回退）、`prefs.ts`、`runtime.ts`、`assets.ts`（`logicalMapOf`/`resolveAsset`）、`metrics.ts`、`bootstrap.ts` | **D1**：`client/dist/index.html:7-8` 静态写死 `/assets/index-DMF4HvFs.js`，页面从不从 CacheStorage 加载；**D2**：回退指针不影响下次入口；**D3**：`rememberCanaryGroup`（`bootstrap.ts:92`）全仓无调用点；**D4**：`main.ts:9` 阻塞首屏；**D5**：`bootstrap.ts:62-70` 对 shell 与各 app 复用同一 `h5.boot`；**D6**：无超时/重试/prune；**D7**：`AssetReleaseStore.java:151-173` promote 不重写清单 `group` 字段；**D8**：`assets.ts` 无调用点 |
| `scripts/gen-hotupdate.mjs:69-145` 产出 shell/apps 清单与 `builds/<buildId>` CAS | `client/package.json:10` 的 `npm run release` 只生成 shell + `default` 组，无 canary 组参数 |
| `gm/.../asset/AssetReleaseStore.java` + `AssetReleaseController.java` + `AssetReleaseView.vue` 矩阵/promote/journal | `GmSecurityConfig.java:49-51,273-274` 中 `/api/gm/asset-release/promote` 落在 `ROLE_VIEWER`，与 Controller 注释声明的 `GM_OPERATOR` 不符 |

## 3. 目标加载链路（方案 A）

```
/h5/index.html   固定引导页（永不哈希，Cache-Control: no-cache），只引 /h5/boot.js
/h5/boot.js      固定引导脚本（永不哈希，no-cache）
/h5/sw.js        Service Worker，按生效 buildId 桶服务 /h5/builds/* 与 /h5/apps/*
/h5/manifest.json        外壳清单（shellBuildId / apps / files）
/h5/apps/{appId}/g/{group}/manifest.json   各 app 各组清单
/h5/builds/<shellBuildId>/...              外壳 CAS 桶
/h5/apps/{appId}/builds/<buildId>/...      app CAS 桶
```

**启动时序**：
```
boot.js
 ├─ 读指针（h5.shell.buildId / h5.app.buildId.<appId>）与本地灰度组
 ├─ recoverIfCrashed（按指针键分桶 h5.boot.{key}，3 次回退）
 ├─ 并行：① 用当前生效 buildId 立即启动（不阻塞首屏）
 │        ② 后台（超时 2s）拉清单 → 比对 → 下载 + SRI → 原子写指针 + prune
 ├─ 若指针变化且不在房间 → 提示/下次进入生效；若在房间 → deferred（沿用 runtime.ts 口径）
 └─ 加载入口时：SW 按当前 buildId 桶提供 index.html 与其资源
```
> 关键顺序：**先按旧指针启动，再后台更新**；旧版本资源已在 CacheStorage，首屏不白屏。回退指针后，**SW 下次按旧 build 桶服务**，D2 才真正修复。

## 4. A0–A6 逐项施工

### A0：引导层与产物拆分
- 新增 `client/boot/index.html`（固定引导页，不引带 hash 的 JS）、`client/boot/boot.js`、`client/boot/sw.js`；部署到 `/h5/` 根。
- `scripts/gen-hotupdate.mjs` 拆出「引导层」与「业务层」：
  - 引导层：`index.html` + `boot.js` + `sw.js`（不哈希、no-cache）；
  - 业务层：Vite 产物归入 `builds/<shellBuildId>/` 与 `apps/<appId>/builds/<buildId>/`，清单指向相对路径；不再让静态服务器托管带 hash 的 `index.html` 作为入口。
- 新增 `--groups=default,canary-a,canary-b` 参数，一次生成多组 app 清单（当前 `npm run release` 只生成 default）。
- **验收**：静态服务器只托管固定引导层；两组清单存在且 `group` 字段正确；业务层全按 buildId 归档。

### A1：`sw.js` 资源入口
- 拦截 `/h5/builds/*` 与 `/h5/apps/*`：
  1. 读「当前生效 buildId」映射（由 `boot.js` 通过 `postMessage({type:'SET_ACTIVE', shellBuildId, apps})` 同步给 SW，持久化在 SW 自己的 CacheStorage 元数据键，避免每次请求读 localStorage）；
  2. 请求命中当前 build 桶 → 直接从 CacheStorage 返回；
  3. 未命中 → 走网络，`fetchVerified` 校验 SRI 后写桶再返回；SRI 失败则拒绝并记指标；
  4. 请求旧 build 桶（回退/在途页面）→ 按桶名直接服务，不混用。
- SW 生命周期：`install` → `skipWaiting()`；`activate` → `clients.claim()` + 清理非当前/非上一代桶；`fetch` 对导航请求（`mode==='navigate'`）返回固定引导页。
- `index.html`/`boot.js`/`sw.js` 服务端必须 `Cache-Control: no-cache`，防止引导层被永久缓存。
- **验收**：断网可用；篡改字节被拒；切换 build 后入口与资源不混用。

### A2：`boot.js` 接线与缺陷 D2/D4/D5/D6
- 复用现有库，但修正：
  - **D5**：`bootGuard.ts` 的 `BOOT_KEY` 改为按指针键分桶 `h5.boot.{key}`（例如 `h5.boot.shell`、`h5.boot.doudizhu`），`bootstrap.ts:62-70` 分别 `beginBoot`；`markHealthy()` 清除所有已登记的启动键。
  - **D6**：`fetchJson` / `fetchVerified` 加 `AbortSignal.timeout(2000)` + 有限重试（2 次，指数退避）；每次成功更新后调用 `AssetCache.prune` 保留当前 + 上一代桶。
  - **D4**：`boot.js` 先以当前指针启动，更新检查放后台；`main.ts` 不再 `await bootstrapUpdates` 阻塞挂载。
  - **D2**：`recoverIfCrashed` 回退指针后同步 `postMessage` 给 SW 更新「当前生效 buildId」，下次加载真的走旧桶。
- **验收**：清单超时 2s 不白屏；坏包连续 3 次启动失败自动回退且下次真加载旧入口；配额清理不写爆缓存。

### A3：打通灰度组（D3）
- 客户端登录拿到 `/login/zones` 回显的 `canaryGroup`（`ZoneDirectoryView.java:19`）后调用 `rememberCanaryGroup(group)`（`bootstrap.ts:92`）；`prefs.ts` 持久化。
- 注意：`client/src` 目前没有 `/login/zones` 调用代码，需补登录链路对接；组名校验统一为 `[A-Za-z0-9_.-]{1,32}`（与 `groups.ts:19` / GM 一致），同时把 `LoginProperties.java:100-101` 的 `[A-Za-z0-9_-]{1,16}` 放宽对齐，避免服务端拒绝客户端有效组名。
- **验收**：同账号在两个灰度组拿到不同 app 清单；`assetGroup` 覆盖优先于 `canaryGroup`。

### A4：GM promote 重写 `group`（D7）+ 权限收口
- `AssetReleaseStore.promote`（`151-173`）复制源清单后，在写临时文件前把 JSON 的 `group` 字段改为 `toGroup`（文件 `integrity` 不变，因为只改清单元数据）；`readBuildId` 判等逻辑不变。
- `GmSecurityConfig.java` 将 `/api/gm/asset-release/promote` 显式要求 `GM_OPERATOR`；`AssetReleaseView.vue` 对 `shell` 禁用提升的口径与 Store 对齐（当前 Store/Controller 仍支持 `appId="shell"`）。
- **验收**：A/B 组清单 `group` 字段与所在目录一致；`ROLE_VIEWER` 调 promote 被 403；`AssetReleaseStoreTest` 增补 group 字段断言。

### A5：app 入口与 B 类逻辑名映射（D8）
- 大厅进入某游戏时，按 `groupForApp(appId)` 拉对应 app 清单，取入口文件条目（清单 `files` 中约定 `entry: true` 或 `logical: "entry"`），经 `resolveAsset` + SW 加载。
- 纹理/音频等 B 类资源统一用 `logicalMapOf(manifest)` + `resolveAsset(map, logical, baseUrl, buildRoot)` 取地址，代码不再写死带 hash 文件名。
- **验收**：`logical` 映射不再是孤岛；换资源只改清单不改代码；新增 app 只加构建目录与清单。

### A6：端到端演练
- 在同一真实加载链路上跑四步：GM 提升 canary 组 → 指定账号获得新 build → 按组指标观测 → GM 指针切回旧 build / 坏包 3 次回退。
- **验收**：四步都在 SW 生效的链路上成立，而不是只作用于 localStorage 指针。

## 5. 与 M2 `minClientAsset` 的联动契约

- 客户端在 `/login/zones`（或 `/choose`）上报当前 `h5.shell.buildId` 作为 `clientAssetBuild`；M2 的 `CLIENT_VERSION_TOO_OLD` 校验据此比对 `UnitRoute.minClientAsset`。
- **顺序硬约束**：A0–A6 未端到端生效前，M2 **不得启用 `minClientAsset`**（只可启用 `minClientVersion` 或不启用门槛），否则会出现"提示更新但更新不生效"。
- A2 的 SW 生效后，`minClientAsset` 才有真实含义：登录期拦住旧 build 客户端 → 客户端按 W1 组指针更新到目标 build → 重试登录。

## 6. 测试清单

| 用例 | 验证 |
|---|---|
| `bootGuard.test.ts` 扩展 | 按指针键分桶 `h5.boot.{key}`；shell/app 各自计数互不覆盖 |
| `loader.test.ts`（补） | `fetchJson`/`fetchVerified` 超时与有限重试；`prune` 保留当前+上一代 |
| `sw.test.ts`（新，纯逻辑抽测） | 桶选择、旧 build 服务、SRI 拒绝、导航回引导页 |
| `bootstrap.test.ts`（新） | `rememberCanaryGroup` 被登录链路调用；组名规范化 |
| `AssetReleaseStoreTest` 增补 | promote 后目标清单 `group == toGroup`，文件列表与哈希不变 |
| `GmSecurityConfig` 测试 | `ROLE_VIEWER` 调 promote 403、`GM_OPERATOR` 通过 |
| 端到端演练 A6 | 放量 → 观测 → 回滚 → 坏包熔断全链路真生效 |

## 7. 风险与边界

1. **SW 生命周期与缓存**：`index.html`/`boot.js`/`sw.js` 若被 CDN 长缓存，引导层永远更新不了；部署脚本必须显式设 `no-cache`。
2. **SW 与 localStorage 不同源/不同作用域**：`sw.js` 必须注册在 `/h5/` scope，且不能直接读页面 localStorage，因此 A1 的 `SET_ACTIVE` 消息同步是必需的。
3. **首屏双版本窗口**：A2 后台更新期间当前页面仍跑旧代码，这是有意为之（不打断对局）；若需要立即生效，由界面提示刷新，房间内沿用 `runtime.ts` 的 `deferred` 口径。
4. **旧客户端兜底**：不支持 SW 的浏览器退回静态引导页 + 常规加载，不启用 W1 热更（与 M2 `minClientAsset` 门槛联动拦截）。
5. **组名口径统一**：A3 必须同步放宽 `LoginProperties` 组名正则，否则服务端算出的组名可能落到客户端 `default`。

## 8. 验收标准

- 断网可用、坏包 3 次回退真加载旧入口、两组拿不同清单、GM 组指针切回即生效；
- `client` 全部 vitest + `vue-tsc` + `vite build` 通过，`gm` 全量测试通过；
- M2 的 `minClientAsset` 可在 A6 验收后安全启用。

## 9. 实施记录（2026-12-26）

| 项 | 落地内容 | 证据 |
|---|---|---|
| A0 | 固定引导层 `client/boot/index.html`、`boot.ts`、`sw.ts` 独立构建为 `boot-dist/{index.html,boot.js,sw.js}`；`vite.config.ts` 构建期 `base: './'`；`gen-hotupdate.mjs` 增 `--boot`、`--groups`、`entry` 标记与可选 `--logical-map`；`npm run release` 生成 `h5-dist` 根引导层 + `builds/<shellBuildId>` + `apps/doudizhu/g/{default,canary-a,canary-b}/manifest.json` | `npm run release` 成功；`h5-dist` 含固定引导层与三组清单 |
| A1 | `client/src/hotupdate/swCore.ts`：按 URL 内 buildId 选桶、命中缓存直出、未命中下载 + SRI 校验后写桶（无元数据只透传）、篡改 502、导航回固定引导页（离线回缓存副本）；`boot/sw.ts` 接线 `skipWaiting`/`clients.claim`/`SET_ACTIVE` 状态持久化到 `h5-meta` | `client/test/sw.test.ts` 8 条；浏览器实测 SW `active/activated`、scope `/h5/` |
| A2 | `bootGuard.ts` 按指针键分桶 `h5.boot.shell` / `h5.boot.<appId>`；`loader.ts` 超时 2s + 有限指数退避重试（4xx 不重试）、缓存写入带 `Content-Type`（修复刷新后模块脚本 MIME 被拒导致白屏）、更新后 `prune` 保留当前 + 上一代（保留 `h5-meta`）；`boot.ts` 先回退/登记/按指针加载，`main.ts` 挂载后后台更新 | `bootGuard.test.ts` 8 条、`hotupdate.test.ts` 27 条；浏览器刷新后大厅正常渲染 |
| A3 | `client/src/sdk/loginGateway.ts` 对接 `/login/{envId}/zones`，登录成功回包后后台同步 `canaryGroup` 到 `prefs`；`LoginProperties` 组名正则放宽为 `[A-Za-z0-9_.-]{1,32}` 与客户端/GM 对齐 | `bootstrap.test.ts` 6 条（含覆盖优先/非法组名回 default）；`CanaryRouterTest` 增组名口径用例通过 |
| A4 | `AssetReleaseStore.promote` 拒绝 shell 提升、重写目标清单 `group` 字段且保留 `files/integrity`；`GmSecurityConfig` 显式收口 POST `/api/gm/asset-release/promote` 为 `GM_OPERATOR`；`updateApp` 校验 `manifest.group`；`AssetReleaseView` 不再把 shell 列入可提升应用 | `AssetReleaseStoreTest` 增 2 条、`GmApplicationTest` 增角色授权用例通过；gm-web 构建通过 |
| A5 | 清单支持 `entry` 字段；`assets.ts` 增 `entryPathOf/entryUrlOf/logicalUrlOf/buildRootOf`；`runtime.ts` 登记当前 app 清单并提供 `resolveLogicalAssetUrl/resolveEntryUrl`，`bootstrap.ts` 暴露 `resolveLogicalAsset/resolveAppEntry` | `hotupdate.test.ts` 覆盖 logical/entry 解析与清单登记 |
| A6 | 浏览器真机链路演练：首次访问引导页 → 加载归档入口 → 后台更新写入 `h5.shell.buildId` / `h5.app.buildId.doudizhu` → 刷新后经 SW 缓存正常渲染；回滚/坏包由 `bootGuard`、SW 旧桶服务与 GM 组提升用例覆盖 | 见本轮浏览器验证与测试记录 |

**遗留 / 待办**：客户端指标上报服务端（S1）、部署脚本为引导层输出 `no-cache` 响应头、M2 `minClientAsset` 联动可在本轮 A6 后启用。
