# 客户端资源热更：方案 A / B 对比与迁移设计

> 日期：2026-12-24。
> 状态：**方案 A 已按 A0–A6 实施**（2026-12-26，详见 `a0-a6-client-loading-design-2026-12-24.md` §9）；方案 B 为多游戏目标形态，未启动。
> 前置：`archive/plans/done/client-asset-hot-update-plan-2026-12-22.md`（R0–R4 已落地）、`docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md`（灰度范围 W1）。
> 配套：B 管游戏之间的独立发布，单个游戏内部的细粒度灰度见 `docs/plans/todo/in-game-canary-layering-design-2026-12-24.md`。

## 1. 为什么要重审

R0–R4 已落地的部分是「清单解析 / 完整性校验 / 原子指针 / GM 发布矩阵」这套**库与后台**，但真实加载链路没有接上：

```
现状（实际生效链路）
  静态服务器 index.html ──► /assets/index-<hash>.js（由构建时写死）
  loader.ts 下载到 CacheStorage ──X──► 页面从未从 CacheStorage 加载
```

即：**更新器在下载，页面却按静态 HTML 引用加载**。这导致「资源热更」尚未真正生效，回退与新版本切换都只作用于指针，不影响下一次页面跑哪份代码。

下文给出两条修正路径（A / B）的对比与迁移步骤，供评审后择一实施。**本文件不修改实现代码。**

## 2. 已落地部分的缺陷清单（逐条对应）

| # | 缺陷 | 证据 | 后果 |
|---|---|---|---|
| D1 | **下载链路与加载链路脱节（最严重）** | `client/src/main.ts` 从 `index.html` 引入；`client/src/hotupdate/loader.ts` 下载到 CacheStorage，但页面不按缓存桶加载 | 热更未生效；实际仍是整包发布 |
| D2 | **外壳清单没被消费，回退无效** | `bootstrapUpdates` 调 `updateShell`，但启动从不从 `builds/<shellBuildId>/index.html` 进 | `bootGuard` 回退指针不改变下次入口，启动崩溃回退无效 |
| D3 | **灰度组来源没打通** | `rememberCanaryGroup`（`bootstrap.ts:92`）全仓无调用点；`/login/zones` 回显 `canaryGroup` 未写本地 | 「默认跟随账号灰度组」实际一直是 `default` |
| D4 | **启动阻塞** | `main.ts:9` 等 `bootstrapUpdates` 结束才 `createApp` | 清单慢 = 首屏白屏 |
| D5 | **启动保护键互相覆盖** | `bootstrap.ts` 对 shell 与每个 app 都写同一个 `h5.boot` | 多游戏时后写覆盖前写 |
| D6 | **无超时 / 无重试 / 无配额清理** | `fetchJson` / `fetchVerified` 无 timeout；`AssetCache.prune` 未调用 | 挂起请求拖住启动；手机配额满后写缓存失败 |
| D7 | **GM 复制清单不重写 `group`** | `AssetReleaseStore.promote` 原样复制源组清单 | 目标组清单的 `group` 仍是源组名，元数据失真 |
| D8 | **B 类逻辑名映射是孤岛** | `assets.ts` 的 `logicalMapOf` / `resolveAsset` 无调用点 | 纹理/音频无法按逻辑名热更 |

范围文档（`canary-release-scope-and-upgrade-plan-2026-12-24.md`）的 W1–W6 / B1–B6 / C1–C2 不受影响；要改的是 W1 的实现路径。

## 3. 方案对比

### 方案 A：Service Worker 作为唯一资源入口（推荐起步）

```
/h5/index.html        永不哈希的引导页，只引 /h5/boot.js
/h5/boot.js           不哈希的引导脚本
/h5/sw.js             Service Worker，拦截 /h5/* 资源请求
```

启动时序：

```
boot.js
 ├─ recoverIfCrashed（按指针键分桶的 h5.boot.{key}）
 ├─ resolveGroup（assetGroup 覆盖 > h5.canaryGroup > default）
 ├─ fetch /h5/apps/{appId}/g/{group}/manifest.json（AbortSignal.timeout）
 ├─ 与本地 buildId 比对；相同直接启动
 ├─ 缺失文件下载 + SRI 校验 → 写入 CacheStorage 桶（并发 4，有限重试）
 ├─ 全部通过 → 原子写指针 + prune 旧桶
 └─ 按生效 buildId 请求入口；SW 从对应桶提供资源
```

- **SW 拦截**：资源请求优先命中「当前 build 桶」；未命中才走网络并校验写入。
- **固定引导页**：`index.html` 永远只有引导脚本，不随构建改变。
- **回退有效**：`boot.js` 回退指针 → SW 下次按旧 build 桶提供旧入口与旧资源。
- **首屏不阻塞**：更新检查设超时（建议 2s），超时用本地缓存/旧版本启动，更新转后台。

**优点**：不改工程结构、不动 Vue/Pixi 业务代码，能最小代价把已落地的清单库接进真实加载链路；回退、灰度、B 类映射都能真正生效。
**代价**：SW 生命周期（`install` / `activate` / `skipWaiting` / `clients.claim`）与「新 SW 接管时机」复杂，需要单测与端到端验证；`index.html` 与 `boot.js` 必须永不缓存（`no-cache`）。

### 方案 B：外壳独立构建 + 清单驱动模块加载（目标形态）

```
client/shell/            外壳工程：登录/选服/大厅/SDK/加载器，独立构建
games/doudizhu-room/client/ 游戏应用工程：牌桌、规则 UI，独立构建
games/<new>/client/      后续新游戏
```

- 外壳构建产出带 manifest 的加载器；每个 app 构建产出 `apps/<appId>/builds/<buildId>/manifest.json`。
- 外壳按 app manifest 用动态 `import()` / import maps 加载 app 入口；B 类资源经 `logical` 映射加载。
- 共享 CAS 跨 app 去重；GM 发布矩阵直接切 app × group 指针。

**优点**：真正实现「一个外壳 + N 个游戏」的多游戏平台，外壳与游戏解耦发布，每个 app 独立灰度与回滚。
**代价**：要拆现有 `client/` 工程、拆大厅与牌桌、引入模块加载机制与跨工程共享 SDK，工作量远大于 A。

### 选择建议

| 维度 | 方案 A | 方案 B |
|---|---|---|
| 让现有热更真正生效 | ✅ | ✅ |
| 改动范围 | 新增引导页 + SW + 接线；不动业务代码 | 拆工程 + 改大厅/牌桌 + 模块加载 |
| 多游戏独立发布 | 🟡 仍需按 app 拆构建 | ✅ 原生支持 |
| 上线风险 | 中（SW 生命周期） | 高（结构性重构） |
| 适用时机 | **现在** | 真要新增第二个游戏客户端时 |

**推荐：A 起步，把 W1 补到真正生效；B 作为多游戏工程拆分的同步目标。**

## 4. 迁移步骤（方案 A）

| 步骤 | 内容 | 验收 |
|---|---|---|
| A0 | 固定引导页 `/h5/index.html`（只引 `boot.js`）、`boot.js` 不哈希且 `no-cache`；`gen-hotupdate.mjs` 拆出「引导层」与「业务层」产物 | 静态服务器只托管固定引导层；业务层按 buildId 归档 |
| A1 | 实现 `sw.js`：按当前 `buildId` 桶服务 `/h5/builds/*` 与 `/h5/apps/*`；未命中则下载 + SRI 校验 + 写缓存 | 断网可用；篡改字节被拒；切换 build 后不混用 |
| A2 | `boot.js` 接入现有 `hotupdate/` 库：超时、有限重试、原子切换、`prune`、按指针键分桶的 `h5.boot.{key}` | 清单超时不白屏；坏包 3 次自动回退且下次真的加载旧入口 |
| A3 | 打通灰度组：登录拿到 `/login/zones` 的 `canaryGroup` → 调 `rememberCanaryGroup` | 同账号在两个灰度组拿到不同 app 清单 |
| A4 | GM `promote` 复制清单后重写 `group` 字段（保持文件哈希不变）；`manifest.group` 校验接入 `updateApp` | 组指针不串组；A/B 归因不污染 |
| A5 | app 入口与 B 类资源经清单 + `logical` 映射加载 | `logical` 映射不再是孤岛；新增 app 只加目录 |
| A6 | 端到端演练：放量 → 观测 → 回滚 → 坏包熔断 | 四步都在真实加载链路上成立 |

## 5. 方案 B 的迁移触发条件

只有满足以下任一条件才启动 B：
1. 第二个游戏客户端工程落地（例如 `games/mahjong/client/`）；
2. 外壳与游戏需要不同发布节奏，共用一次 Vite 构建已成瓶颈；
3. 需要不同游戏用不同技术栈（渲染层/框架）但共用大厅与 SDK。

B 的迁移以 A 的清单/CAS/SW 基础设施为底座：外壳与每个 app 只是「产出各自清单」的独立构建单元，A 的加载器继续服务它们。

## 6. 与既有文档的关系

- `client-asset-hot-update-plan-2026-12-22.md`：R0–R4 的库与 GM 后台已落地；本文件补「最后一公里」的加载链路设计，不推翻其清单/灰度/范围口径。
- `canary-release-scope-and-upgrade-plan-2026-12-24.md`：W1 的实现路径由本文件细化；S1（按组观测）与 S2（分组开关）不受影响。
- 修复 D1–D8 后，才把 W1 的状态从「已落地」更新为「端到端生效」。
