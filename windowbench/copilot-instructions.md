# windowbench 约定（Copilot / 开发者共同遵循）

> **本文件描述的是 `game-platform/windowbench`**（自有压测工具，模块名 `com.zyd.game.windowbench`）。
> 本模块不依赖任何业务模块，也不认识具体业务协议：内置脚本只有 `idle`，业务行为由使用方实现
> `PlayerScript` 或通过通用 XML 原语接入。

本文件是**测试工程**（`game-platform/windowbench`）的局部约定，
补充仓库级约定。冲突时以本文件为准。

> **2026-10-17 拆分**：本文件只保留“入口 + 必读不变量 + 脚本规则”。细节按下面的索引读
> `docs/` 下的主题文件 —— 拆分前单文件已 125KB。**章节号保持不变**
> （§二·四、§十一·二·三 …），所以原文里的交叉引用继续有效；`02` / `03` 于 2026-12-29 重写为通用手册，
> 旧版归档在 `archive/module-docs/windowbench/`。

## 文档索引（按“你要做什么”查）

> 状态说明（2026-12-29）：现行 = 按本文档施工；含历史章节 = 头部变更块与代码为现行口径，正文历史段仅作背景；已归档 = `archive/module-docs/` 只读参考。模块文档总览见 `docs/reference/development-index.md` §1.1。

| 文件 | 覆盖的章节 | 状态 | 什么时候读 |
|---|---|---|---|
| `windowbench/docs/01-principles-and-modes.md` | §二、§二·一、§二·二、§二·三、§二·五 | 现行 | 选模式、看与游戏服通信的硬事实、测量口径、替身服务器、XML 配置 |
| `windowbench/docs/02-fleet-load.md`（入口） | §二·四、§二·四·一、§二·六 | 现行（2026-12-29 重写 + 重组；§二·七–§二·十拆到 `windowbench/docs/fleet-load/`；lane / `<Type cap>` 模型） | 调 Actor 额度、写型负载、玩家编排、多玩家交互、舰队开关、包结构 |
| `windowbench/docs/03-results-and-config.md`（入口） | §三–§四 | 现行（2026-12-29 重写 + 重组；§五–§六·四拆到 `windowbench/docs/results-and-config/`） | 留底、指标、生产差异、临时放宽、日志/名称取证、BOM/argfile、发行包 |
| `windowbench/docs/04-own-engine-baseline.md` | §八、§十一 intro / §十一·四 | 现行（§十一·一～§十一·三历史实验已归档） | 跑自有引擎基准：线格式兼容用例、工具参数/读法、帧压缩对照；历史实验数据见 `archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md` |
| `windowbench/docs/05-build-and-parity.md` | §七、§九 | 现行（§十已归档） | 构建产物、JPMS；旧压测工程差异记录见 `archive/module-docs/windowbench/build-and-parity-history-2026-12-29.md` |
| `archive/module-docs/windowbench/02-fleet-load-legacy.md` | —（历史版本） | 已归档（2026-12-29） | 仅作历史参考：业务压测时期的设计取舍与实测曲线，不可按原文复跑 |
| `archive/module-docs/windowbench/03-results-and-config-legacy.md` | —（历史版本） | 已归档（2026-12-29） | 仅作历史参考：业务故障取证与修复记录，不可按原文复跑 |
| `archive/module-docs/windowbench/06-kcp-timer-ab.md` | —（已归档历史操作手册） | 已归档（2026-12-27 开关与 `full-scan` 分支已删除） | 仅作历史参考：KCP 定时器 A/B 的读数方法与局限，不可按原文复跑 |
| **本文件** | §一 | 现行入口 | 入口 + 下面这十一条不变量 |

## 目录结构（模块根；改结构前先看这张表）

| 路径 | 是什么 | 谁读它 |
|---|---|---|
| `src/main/java`、`src/test/java` | 源码。**10 个包每个都有 `package-info.java`**（定位 / 依赖方向 / 并发约定 / 边界），由 `PackageDocumentationTest` 守着 | javac |
| `src/main/resources/windowbench/` | 打包进 jar 的 classpath 资源：`fleet.xml`（舰队配置） | `FleetConfig` / `FleetMain` |
| `src/main/resources/windowbench/report/` | `report.html` 的内联资源：`report.css`、`report-app.js`、vendored `vue.global.prod.js`（Vue 3.5.48 全局构建）。`HtmlReport` 在渲染时整段内联，报告本身**不引用任何外部资源** | `HtmlReport` |
| `src/main/dist/`、`src/main/assembly/` | 发行包资产（启动脚本、`config/README.md`、assembly 描述）。由 `AssemblyDescriptorTest` 守住「描述里的目录必须真实存在」 | `mvn package`（profile 已移除，见 pom 顶部） |
| `accounts/pool.tsv` | 账号池样本（`--accountPool=` 固定号复用，配合 LRU 发放） | 手工运行时 |
| `loads/required-jars.txt` | 必需 jar 清单（数据文件，换版本只改它） | `ClasspathAssembler` |
| `scenarios/` | 场景脚本样本（含 `_selfcheck-assert-fail.xml` 这条故意必败的自检） | `scenario --file=` |
| `targets/example-modules.xml` | `advise` 的模块清单样本 | `single advise --targets=` |
| `results/` | 运行留底：每次运行一个目录（meta / report / results.tsv / conclusion / report.html）+ 跨运行汇总 TSV（可重定向到平级 `platform-results/`） | 人看（规则见 §三） |
| `docs/` | 本模块的主题文档（§二–§十一 拆出来的 5 个文件） | 人看 |
| `target/` | Maven 产物，**可随时删**（不要往里放手工文件，也不要把它当留底） | — |

三条与结构有关的硬约定：

1. **模块根不再放生成物**。2026-10-26 清掉过一次 javadoc 倾倒：根目录被写进 15 个 `.html`、
   `element-list`、5 个 `*-search-index.js` 与 `com/` `legal/` `resource-files/` `script-files/` 四个目录，
   共 4.64 MB，看起来像"模块里多了一份源码树"。要生成 javadoc 就显式给 `-d target/apidocs`，
   **不要用 `-d .`**；本模块也不在 pom 里配 javadoc 插件。
2. **上面四张"样本数据"目录（`accounts` / `loads` / `scenarios` / `targets`）的路径是被引用的**：
   README、`docs/`、`src/main/dist/*`、`ClasspathAssembler.REQUIRED_JARS_FILE` 都按这些名字找。
   要挪它们得同步改这四处。
3. **新增包必须带 `package-info.java`**，写清「为什么这样分层、谁不许依赖谁、并发约定」。
   只写"这个包放工具类"等于没写 —— 判据是：新来的人读完能不能判断"我这个类该放哪个包"。

## 必读不变量（改脚本/跑基准前先过一遍；细节见对应章节）

1. **测试脚本一律用 Java 写**，不写 `.ps1` / `.cmd` / `.sh`（编码、转义、可测试性都差）。见 §一。
2. **三个模式不混**：`pingpong`（不过泳道）、`lane`（过泳道）、`broadcast`（服务端推帧，
   分 `state` / `frame` 两种语义）。口径不同，数字不可直接混比。见 §二。
3. **三种链路不混**：`tcp` / `udp` / `kcp`；`kcp` 可选 AEAD。**errors 的口径不同**
   （UDP 超时=丢包继续压；TCP/KCP 超时=故障结束窗口）。见 §十一·二、§十一·二·三。
4. **结果必须落盘**：每次运行一个目录，含元信息 / 原始 TSV / 完整报告 / 结论；跨运行汇总
   按模式追加到 `history.tsv` / `fleet-history.tsv` / `capacity-history.tsv` 等
   （自有引擎基准为 `windows-history.tsv` / `broadcast-history.tsv`）。见 §三。
5. **测量口径**：吞吐/延迟/失败各自的定义写进报告；`--repeat=3` 看离散度；不要把
   “已提交未完成”当并发数、不要拿没到平台期的峰值当容量。见 §四。
6. **配置一律 XML**（舰队/脚本），基准的引擎配置由工具生成并随结果留底。见 §二·五。
7. **临时放宽服务端配置必须备份、留底、还原**（否则压测改坏了生产配置没人知道）。见 §六。
8. **命令行跑的是构建产物**：改了源码先 `mvn -pl windowbench test-compile`，否则测的是旧 class。见 §七。
9. **本模块是唯一实现**（2026-10-27 起）：改动只看本目录的约定，不需要再和另一份副本对齐。
   
10. **KCP 客户端必须有 ticker**：等响应时短超时轮询 `update + flush`，否则丢掉的请求永不重传；
    **加密默认关闭，给了 `--kcp-aead-key` 就必须生效**。见 §十一·二·三。
11. **`report.html` 是 Vue 渲染的自包含页面**（样式 / Vue / 应用全内联，无外部资源；需要 JS）。
    中英文案成对维护：页面文案在 `report-app.js` 的 `UI` 字典，指标英文在
    `MetricGlossary.english(...)`（`MetricGlossaryTest` 守卫完整性）。报告资源在 classpath 上，
    改完必须 `mvn -pl windowbench test` 让 `process-resources` 重新拷贝，否则 `HtmlReport` 读到的还是旧文件。
    `HtmlReportTest` 守三件事：内联无外部资源、数据按 JSON 转义、双语/主题开关存在。

## 一、测试脚本一律用 Java 写，不要 shell 脚本

**本模块不允许新增 `.ps1` / `.cmd` / `.sh` / `.bat`。** 压测与测试相关的
"脚本"必须是一个 Java 类。理由（都是实际踩过的坑，不是风格偏好）：

| 问题 | 具体后果 |
|---|---|
| 编码不可控 | `.ps1` 不带 UTF-8 BOM 时 Windows PowerShell 5.1 按 ANSI 读取，中文会撑破字符串字面量；`.cmd` 用控制台代码页重写文件会把中文变乱码 |
| 转义陷阱 | `.cmd` 的 `call` + 延迟展开会吃掉 `!`，把注释起始标记 `<!--` 写成 `<--`，直接把 XML 变成非法文档 |
| 不可测 | shell 没有单测、没有类型检查，出错时只给半截提示 |
| 不可移植 | 换平台/换 CI 就要重写 |

**Java 工具的写法要求**：

1. 入口是一个带 `main` 的类，参数用 `--key=value` 解析（用本模块的 `Options`）；
2. **不引入新依赖**：用 JDK 自带能力 —— `ProcessBuilder`（起进程）、`java.nio`（文件）、
   `ToolProvider`（就地编译）、`java.util.regex`（解析）；
3. **长 classpath 一律走 `java @argfile`**：命令行 32K 上限会以
   "The filename or extension is too long" 形式失败，而且报错信息完全不提 classpath；
4. 中文输出显式加 `-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8`
   （JEP 400 只改 `file.encoding`，控制台流仍是平台编码，否则中文报告是乱码）；
5. 需要"IDE 里点一下就运行"的，就再写一个 `tools/` 下的入口类，**把参数写成常量**
   （见 `tools/RunSingle` / `tools/RunScenario` / `tools/GenerateAdapterSkeleton`）。
6. **编码：入口类的第一件事是 `ConsoleEncoding.apply()`**，把控制台流统一成 UTF-8；
   留底文件一律 `StandardCharsets.UTF_8`（**不随环境变**，否则留底没法 diff 和跨工具读）。
   要按环境来就用 `-Dwindowbench.console.encoding=<编码名>`。
   为什么不能"属性存在就听 `stdout.encoding`"：JEP 400 会把 `stdout.encoding` 默认填成
   **平台编码**（实测中文 Windows 上 `stdout.encoding` 与 `native.encoding` 都是 GBK），
   那样写等于永远听平台编码 —— 第一版就这么错，实测 `APPLIED=GBK`、输出照旧乱码
   （`[launcher] ģʽ = single`）。判定规则见 `ConsoleEncoding` 的类注释。

---


---

## 章节 → 文件对照（便于按 §号直接跳转）

| § | 文件 |
|---|---|
| §一 脚本一律 Java | 本文件 |
| §二 / §二·一 / §二·二 / §二·三 / §二·五 | `windowbench/docs/01-principles-and-modes.md` |
| §二·四 / §二·四·一 / §二·六 | `windowbench/docs/02-fleet-load.md`（入口） |
| §二·七 / §二·八 / §二·九 / §二·十 | `windowbench/docs/fleet-load/scenario.md`、`switches.md` |
| §三 / §四 | `windowbench/docs/03-results-and-config.md`（入口） |
| §五–§六 / §六·一–§六·四 | `windowbench/docs/results-and-config/config-diff.md`、`ops-gotchas.md` |
| §八 / §十一 intro / §十一·四 | `windowbench/docs/04-own-engine-baseline.md`（§十一·一～三见 `archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md`） |
| §七 / §九 | `windowbench/docs/05-build-and-parity.md`（§十已归档） |