# gm-web

GM 管理端**前端**：独立部署的静态站点（Vue 3.5.48 + Element Plus 2.14.10，Vite 8.4.6 构建）。
后端是同级的 [`gm`](../gm/README.md)（纯 API，Spring Boot）。

## 定位

八个页面：概览 / 操作记录 / 用户物品 / 物品发放 / 运营参数 / 邮件 / 额度扩容（只读）/ 跨服战区；
另有「内容表」页（上传配置表快照，默认关闭）与「跨服战区」页（承载看板 / 发布 / 切主，默认关闭，
`gm.warzone.enabled=true` 才有接口，关着时页面显示「未启用」而不是报错）。
它只做「展示与收集输入」，所有权限、目标范围、审计与库存语义都在后端与游戏服。

```text
浏览器 → gm-web（静态站点：登录表单 + 各功能页）
        → gm（认证 / 权限 / 目标范围 / 预览审批 / 操作记录）
        → server-rpc → mainserver（用户所有者 → 物品领域 → 持久化）
```

## 为什么是独立模块（2026-11-30 拆分）

- 页面与接口的发布节奏不同：改一个按钮不该重启管理进程，换一套接口也不该重新发前端；
- 后端部署件因此只剩 `/api/**` + `/actuator/health`，不再把 Vue 产物打进 fat jar；
- 代价：浏览器不再「导航到后端就弹 Basic 口令框」，凭据改由本模块的登录表单收集，
  按 `Authorization` 头逐请求发送；前后端不同来源时后端必须显式放行（见「部署」）。

## 目录

```text
gm-web/
  frontend/                 Vite 工程（源码）
    src/                    Vue 页面与 api.js
    public/config.js        运行时配置：window.__GM_API_BASE__（后端地址）
    vite.config.mjs         构建配置 + build-info 生成（源码哈希）
    package.json / package-lock.json
  dist/                     构建产物（**提交进仓库**，部署件）
    index.html
    assets/index-<hash>.js|css
    config.js               来自 public/，部署后可直接改
    build-info.json         源码哈希，供 GmWebBundleTest 比对
  src/test/java/.../GmWebBundleTest.java
  pom.xml                   打包 dist/ 为 gm-web-1.0.0.jar（不调用 node）
```

## 构建

```powershell
cd game-platform\gm-web\frontend
npm install      # 首次
npm run build    # 产物写到 ../dist/，一起提交
```

**`mvn install` 不依赖 node**：`dist/` 是提交进仓库的，Maven 只做打包与一致性校验。
改了 `frontend/src`（或 `public/`、`index.html`、`vite.config.mjs`）忘了 `npm run build`，
`GmWebBundleTest` 会红（按内容哈希比对，git 检出会重置 mtime，所以不能按时间戳判）。

**产物文件名带内容哈希**：`npm run build` 会换掉 `assets/index-<hash>.js` 的名字，而
`maven-resources-plugin` **只复制不删除** —— 不 `clean` 直接 `mvn install`，jar 里会同时留着
旧 hash 的 JS（无害但会让人以为「新代码没生效」）。改完前端后跑 `mvn -pl gm-web clean install`。

```powershell
# 只构建本模块（会跑 4 条前端产物守卫）
cd game-platform
mvn -pl gm-web install
```

本地开发：

```powershell
cd game-platform\gm-web\frontend
npm run dev      # 5173，/api 与 /actuator 已代理到 127.0.0.1:17000
```

## 部署

**推荐**：用后端模块产出的部署包 `game-platform/gm/target/gm-1.0.0-deploy.zip` ——
它已经带上了本模块的 `dist/`（在包里叫 `web/`）、启动脚本、配置模板与 nginx 样例，
单机解压即用；前后端分开部署时把 `web/` 单独拷到静态托管机即可。
见 [`gm/README.md`](../gm/README.md) 的「部署包」一节。

单独分发本模块时：`gm-web-1.0.0.jar` 的根目录就是静态站点根（`index.html` + `assets/` +
`config.js` + `build-info.json`）。直接解压到静态托管目录，或直接用 `frontend/dist/`。

```powershell
# 解压到站点目录
cd /srv/gm-web
jar xf G:\path\to\gm-web-1.0.0.jar
```

### 同源（推荐）

nginx 同一个站点：`/` 指向前端目录，`/api` 与 `/actuator` 反代到后端。
此时 `config.js` 与后端 CORS 都不用配。

```nginx
server {
  listen 443 ssl;
  server_name gm.example.com;
  root /srv/gm-web;
  location / { try_files $uri $uri/ /index.html; }
  location /api/      { proxy_pass http://127.0.0.1:17000; }
  location /actuator/ { proxy_pass http://127.0.0.1:17000; }
}
```

### 跨域

前端与后端不同来源时，两边都要配：

1. 本模块部署目录里的 `config.js`：
   `window.__GM_API_BASE__ = "https://gm-api.example.com";`
2. 后端 `GM_CORS_ALLOWED_ORIGINS=https://gm.example.com`
   （写前端的完整来源，不能写 `*`）。

只配一边的表现：预检没有 `Access-Control-Allow-Origin` 头（浏览器报 CORS 错误），
或后端回 `403 Invalid CORS request`。

## 登录与凭据

- 登录表单收集用户名 / 口令，前端拼成 `Authorization: Basic ...` 逐请求发送；
- 凭据存 **sessionStorage**（关掉标签页即失效）：Basic 头只是 base64，等价于明文口令，
  「下次开机自动登录」不适合管理端；
- 任意接口回 401 时前端清掉凭据并切回登录页（`api.js` 广播 `gm:unauthorized`）；
- 口令仍是后端 `gm.security.operators[*].password` 的 `{bcrypt}` 摘要，生成方式见
  [`gm/README.md`](../gm/README.md) 的「生成口令摘要」。

## 多语言（中文 / English）

界面默认**中文**，右上角（登录页在标题栏）可切到 English；选择记在浏览器
`localStorage` 的 `gm.locale`，刷新与重开标签页都保留。

- 文案的唯一来源是 `frontend/src/i18n.js`：页面里不写中文串，`t("key")` 从
  `zh` / `en` 两份字典取值；缺 key 时回退中文，再回退 key 本身（不会白屏）。
- Element Plus 自身的文案（日期选择器、空状态等）由 `App.vue` 的
  `el-config-provider` 按同一个 `locale` 下发，避免「页面英文、组件中文」。
- **新增文案必须两边同时补 key**，否则英文界面会显示中文原文。
- 改了 `i18n.js` 同样要 `npm run build`：`sourcesHash` 覆盖 `src/` 全部文件，
  忘了构建会被 `GmWebBundleTest` 判红。

## 产物守卫（4 条）

`GmWebBundleTest`：

| 用例 | 守什么 |
|---|---|
| `产物存在且引用本地资源` | `dist/index.html` 存在、引用 `/assets/`、不引 CDN、加载 `config.js` |
| `源码哈希与构建时一致` | `frontend/` 源码哈希 == `dist/build-info.json` 的 `sourcesHash` |
| `运行时配置随产物发布` | `dist/config.js` 存在且提供 `window.__GM_API_BASE__` |
| `资源里没有node_modules` | 构建机依赖不进产物 |

哈希口径与 `frontend/vite.config.mjs` 的 `buildInfo` 插件一致；与
`config-export` 的 `StudioBundleTest` 是同一套算法（两个模块各一份，改口径必须两处一起改）。

## 许可

本模块产物含 Vue / Element Plus 的打包 JS（均为 MIT）。MIT 要求副本保留版权与许可声明，
所以 `pom.xml` 会把仓库根的 `LICENSE` / `NOTICE` / `THIRD-PARTY-LICENSES.md` /
`COMMERCIAL-LICENSE.md` 复制进 jar 的 `META-INF/`。新增含前端的模块都要照此办理。

## 相关文档

| 想知道什么 | 看哪里 |
|---|---|
| 后端接口、权限、审计、配置键 | [`gm/README.md`](../gm/README.md) |
| GM 为什么这样切、与物品系统的边界 | `docs/plans/todo/platform-refactor-plan-13-gm-and-item.md`（原任务书 §13） |
