# 配置方案 §11：可视化导出（config-studio）

> **来源（2026-12-29 重组）**：原 `docs/reference/config-strategy.md` §11，正文原样迁移，小节号沿用。
> 入口与决策总表见 `docs/reference/config-strategy.md`；表结构与建库见 `docs/reference/database-schema.md`。

## 11. 可视化导出（**已实现：`config-studio`，2026-11-27**）

| 方案 | 策划体验 | 代价 | 与仓库现状的契合 |
|---|---|---|---|
| **A. 本地 Web（Spring Boot + 静态页）** | 双击 bat → 浏览器 → 选工作簿 → 看校验/差异 → 点导出 | 1 个独立 jar，**复用 `gm` 已验证的 Boot 4.2 栈** | 最高 |
| B. JavaFX 桌面 | 双击 exe | jpackage 打包、每平台一份 | 新工具链 |
| C. Excel 插件（VBA） | Excel 里点按钮 | 跨工作簿校验做不了、宏安全限制 | 不推荐 |

选 A 的理由不是「它最好」，而是 `gm` 已经把依赖钉版本、fat jar、`PropertiesLauncher`、
fail-closed 配置这些坑踩过一遍，不需要再验证一次。

**实现时的两个偏离（2026-11-27，都是收窄而不是放宽）**：

1. **没有引入 Spring Boot**：三个端点用 JDK 自带 `com.sun.net.httpserver.HttpServer`。
   Boot 在这个规模上换来的是「多一个模块 + 一套版本治理」，而 `gm` 已经为那套治理付过代价。
   方案（本地 Web）没变，只是不吃那笔依赖账；
2. **没有做「只导改动」的自动推断**：一个 xlsx 一个导出单元，用户按工作簿勾选（可全选）。
   省的是「不碰没改过的工作簿」，而不是「跳过没变的 Sheet」——
   POI 必须打开工作簿才知道哪张 Sheet 变了，自动跳过省不到解析时间，只会让人以为它跳错了。

**界面库（2026-11-27；2026-12-24 安全升级；2026-12-29 产物移出仓库）**：**Vue 3.5.48 + Element Plus 2.14.10**（都是 MIT，已登记
`THIRD-PARTY-LICENSES.md` §3）。前端源码在 `tools/config-export/frontend/`（Vite + SFC），
**构建产物由 Maven 构建期生成到** `tools/config-export/target/generated-resources/studio/`（不进仓库）。

**为什么不引 CDN、产物不进仓库**：

| 约束 | 做法 |
|---|---|
| 使用方（策划）机器没有 node、也可能没有外网 | 构建机由 `frontend-maven-plugin` 生成产物，服务端按 classpath 直接吐 `index.html` + `assets/*`；使用方只拿发行包，不需要 node |
| `mvn install` 一条命令跑完 | 前端构建接入 Maven 生命周期：`generate-resources` 阶段装 node/npm → `npm install --prefer-offline`（依赖已就绪时约 1s，不重复下载）→ `npm run build`（构建机首次需能访问网络） |
| 「改了源码忘了构建」 | 构建期自动重建，不再存在产物过期问题；`StudioBundleTest` 校验产物进入 classpath 且与生成目录一致 |

**本地开发前端**：

```powershell
cd game-platform\tools\config-export\frontend
npm install        # 首次
npm run dev        # 开发模式；正式产物由 mvn 构建自动生成
```

**界面结构**：左栏「数据源 + 工作簿」，右栏「校验结果 / 导出差异」，组件用
`el-card` / `el-table` / `el-dialog` / `el-tag` / `el-empty`；错误行可点击复制
`Sheet!第N行`（Excel 的 Ctrl+G 只按单元格跳，所以不做「点开 Excel」）。

**目录与产物的规则（2026-11-27 用户定）**：

| 项 | 规则 | 为什么 |
|---|---|---|
| 描述符目录 | 页面里**点选**（服务端目录浏览，`GET /api/browse`），不是手填路径 | 手填路径的典型错误是拼错一层，而报错是「没有描述符」，看起来像工具坏了 |
| 产物目录 | **描述符根的同级 `common_conf`**（`game-platform/export` → `game-platform/common_conf`），页面只显示、不可编辑 | 产物目录与描述符根绑定；让人自由填最常见的后果是「导到别处，服务端读的还是旧目录」，两边都显示成功 |
| 为什么不是每个 owner 一个产物目录 | 服务端只读一个目录（`-Dcom.zyd.game.jsonlConfigDir`） | 产物分散到多个目录，部署时还得再合并一次，多一步就多一次漏拷 |
| 产物是否进仓库 | **进**（`game-platform/common_conf/`，与旧工程 `server/common_conf/` 对应） | 服务端读的就是这一份；Excel 仍是唯一真相 —— 产物是它的确定性输出（§12.1 第 12 条：重导一次逐字节相同） |

界面三要素的落地：

| 要素 | 落地 |
|---|---|
| 校验结果可定位 | 每条问题显示「Sheet / 行 / 列名 / 值」，点一行复制 `Sheet!第N行` |
| 只导改动 | 按工作簿勾选；导出后按 sha256 标出「已变 / 未变」 |
| 导出前看差异 | 导出后给「行数 旧→新 + 新增/删除行数」；**不做字段级 diff**（那会变成第二套 JSONL diff 工具） |

**入口**：`java -cp "<config-export 的 classpath>" com.zyd.game.config.export.ConfigStudioMain
--port=8765 --root=game-platform\export`（默认只监听 127.0.0.1；端口与 gm 的 17000 错开）。

**一键启动**：`game-platform\tools\config-export\start-config-studio.cmd`（自动定位 JDK 25+ 与 Maven、构建
`config-export` 后起服务；工程目录默认 `game-platform/export`，产物按规则推导为
`game-platform/common_conf/server`）。

**发行包**（2026-12-01）：`mvn -pl tools/config-export -am package` 产出
`tools/config-export/target/config-export-1.0.0-deploy.zip`（同目录还有 `-deploy/` 与 `.tar.gz`），
布局见 `tools/config-export/src/main/assembly/assembly.xml`，使用者说明见
`tools/config-export/src/main/dist/README.md`。包内 `bin/start-config-studio.cmd` 与源码树是
**同一份脚本**：靠 `bin\` 的同级有没有 `lib\` 判断走发行包还是源码树布局。

**目录记忆**（2026-11-30 用户定）：页面用下拉框保留最近用过的描述符目录（最多 10 个，
最近用的排最前，可移除），存在 `~/.config-studio/roots.json`，所以关掉服务再开不用重选。
端点：`GET /api/roots`、`POST /api/roots?path=`、`DELETE /api/roots?path=`；位置用 `--state=` 改。
用例：`ConfigStudioMainTest` 的「目录记忆」三条。

**多工作簿必须合成一份清单**：`ConfigExporter.exportAll` 把选中的工作簿产物全部写完后
**只写一份** `manifest.jsonl`，并保留「本次没重导、但目录里仍存在」的产物条目；
目录里被删掉的产物不会留在清单里（自愈）。否则加载期会报「清单里少一张表」。
用例：`ConfigExporterMultiTest` 5 条。

**明确不做**：页面里编辑数据、提交 git、发布到服、多用户并发、权限。
理由：通用化的「在线填表」做不出来 —— 一个功能跨多个 xlsx 时，
按业务单独设计填表页面才是对的做法（2026-11-27 用户定）。
