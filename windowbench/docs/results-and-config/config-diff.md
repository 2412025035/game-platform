# windowbench 文档 §五–§六：测试配置差异与临时放宽配置

> **来源（2026-12-29 重组）**：原 `windowbench/docs/03-results-and-config.md` §五–§六，正文原样迁移，小节号沿用。
> 入口与目录见 `windowbench/docs/03-results-and-config.md`。

## 五、测试配置与生产的差异（必须在报告里说明）

### Actor 窗口 / 场景编排模式

- 每一步都 fork **独立 JVM**：`ActorRuntimeConfig` 是进程级单例，换窗口只能换进程；
- lane 窗口与类型 cap 的测试配置会临时覆盖目标 lane / actorType 的额度（测试窗口下给目标类型足够
  预算），因此 `sweep` / `moduleGate` 测的是框架调度容量，**不等于**生产上多类型共用同 lane 窗口的
  实际并发；评估生产效果要结合 `advise` 的分配结果与线上观测；
- 模拟负载的"服务时长"是基准自造的 IO/CPU，不含真实下游（DB/Redis）容量；
- 真实业务负载会**写真实数据**，必须用测试账号/测试库，并在报告里写明。

### 舰队压测模式

- **替身服务器 vs 真实服**：替身服务器回一条只要几百微秒，跑出来的吞吐**不代表真实承载量**，
  只用来确认工具链与编排是对的；
- **压测端也是被测对象的一部分**：虚拟线程调度、Netty 事件循环、直方图与计数都吃 CPU。
  压测机与游戏服同机时会互相影响 —— 要测服务端上限时尽量分机；
- **客户端指标看不到服务端余量**：要知道"还能不能再加"必须同时看服务端的
  `ActorRuntimeMonitor` 快照（CPU/内存/邮箱水位）。客户端指标只能告诉你"玩家有没有受影响"；
- **`loginSpanMillis` 暴露压测端自己的连接上限**：如果峰值在线达不到配置的玩家数，
  说明是压测端先到顶了，此时任何"承载量"结论都不成立；
- **账号必须每轮唯一**（`accountPrefix` + 运行戳 + 序号）或使用账号池固定号复用；账号重复会被服务端
  当成"已在同线"而拒绝登录，表现是"登录全失败"，很容易被误读成服务端承载不够。

### 入口类必须"命令行能跑、IDE 点 Run 也能跑、出错能看懂"

这三条都是实际踩出来的（IDE 里点 Run 是**最常见**的入口方式，却最容易没人测）：

1. **无参数必须能跑**：`Options.split(args)` 负责拆"子命令 + 其余参数"——
   无参数 / 选项在首位 → 用 `Options.DEFAULT_SUBCOMMAND`。
   事故：`SingleRunMain` 原来写成"先把命令默认成 sweep，再无脑剥掉第一个参数"，
   于是无参数时 `Arrays.copyOfRange(args, 1, 0)` 抛 `IllegalArgumentException("1 > 0")`，
   用户只看到"失败: 1 > 0"—— 这条最常见的路径从来没跑通过。
   所以**拆参逻辑必须是可测的纯函数**，并有"空参数 / 选项在前 / 带子命令"三种用例（见 `OptionsTest`）。
2. **无参数时要说明"我按什么默认值跑"**：`SingleRunMain.printDefaultRunNotice()` 会打印
   默认子命令、默认窗口、以及"去哪改参数"。不然用户点了 Run 只能靠猜。
3. **`--help` 列出全部选项与默认值**；错误一律走 `CliFailure.reportAndExit(...)`，
   **禁止只打 `e.getMessage()`**：框架前置校验抛出来的消息可能是 `1 > 0` 这种纯条件文本，
   既没有类名也没有行号。`CliFailure` 输出四段：异常链 / 最内层消息 / **出错位置（优先非 JDK 帧，
   即压测端自己的那一行）** / 怎么调整；并能区分"参数不合法"与"压测端自己的缺陷"——
   判错方向比不判更糟（实测：把 `copyOfRange` 的用法错误说成"参数不合法"，
   会让人对着参数表查半天）。需要完整栈：`-Dwindowbench.stacktrace=true`。
   `CliFailure.hintFor/location` 都有用例（`CliFailureTest`）。

### 改完注释跑一次 doclint（可复现，零噪音）

```bash
javadoc -Xdoclint:all,-missing -quiet -encoding UTF-8 \
        -classpath <模块 classpath> -sourcepath src/main/java \
        -subpackages com.zyd.game.windowbench
```

`-missing` 关掉"缺 @param/@return"这类噪音，于是**剩下能报出来的都是结构性问题**：
`{@link}` 指向不存在的方法/类、`<table>` 缺 `<caption>`、未转义的 `<`（例如 javadoc 里写
`--classpath=<paths>` 会被当成 HTML 标签）、空 `<p>` 标签。

实测收获（一次跑出 6 个 error）：`{@link #peakInFlight()}` 指向不存在的方法
（组件真名是 `peakRunning`）、`FleetConfig` 里跨包 `{@link FleetMain}` 没写全限定名、
`ClasspathLauncher` 的表格缺 caption、`SingleRunMain` 的 `--classpath=<paths>` 未转义。
**结论：注释不是"写完就算"，它是要能被工具验证的** —— 版本升级/重构后链接最容易悄悄失效。

两个实操坑（都踩过）：

- **报错是本地语言并且终端读不出来时**，用环境变量强制英文，再往文件里写：
  `$env:JAVA_TOOL_OPTIONS='-Duser.language=en -Duser.country=US -Dfile.encoding=UTF-8'`，
  然后 `javadoc ... > target\javadoc.log 2>&1`。`-J-Duser.language=en` 在 PowerShell 里会被
  拆错参数、放进 argfile 又会被判"无效的标记"（`-J` 只能出现在命令行）。
- **成员注释里不要写 `<h2>` / `<h3>`**：doclint 认为成员注释的"隐含前序标题"已经是 `<h3>`，
  于是报 `unexpected heading used: <H2>, compared to implicit preceding heading: <H3>`。
  要么用 `<h4>`，要么改成一行加粗引导句（`<p><b>…</b>：`）—— 后者更省事，也更好读。

### 输出通道的约定由用例守住（`OutputChannelTest`）

"不要用 `System.out.println` 打日志"这条如果只写在文档里，迟早被"顺手加一行调试打印"破掉。
所以有两条用例，跑在同一个类里（都只读源码，不需要重新编译）：

- `onlyWhitelistedFilesWriteToStandardStreams`：主源码里出现 `System.out.print` / `System.err.print`
  的文件必须**恰好等于白名单**（`BenchLog` / `BenchRunner` / `ClasspathLauncher` / `ConsoleEncoding`，
  每个都有注释说明为什么不能走统一出口）。新增例外必须同时改白名单 —— 强制"把理由写下来"。
- `sourceFilesAreUtf8`：所有源文件必须是合法 UTF-8，且**不带 BOM**。
  **实测踩过**：用 PowerShell 的 `Add-Content` 往 Java 源文件追加一行（它按控制台代码页写），
  文件立刻不再是合法 UTF-8 —— 而且**照样能编译**（乱码落在字符串字面量里），
  只是报告的中文全变成问号。这类缺陷只有在"读回来按 UTF-8 严格解码"时才暴露。
  BOM 本身是合法 UTF-8，必须单独查前三个字节。

两条都做过敏感性验证（1:1）：临时加一处 `System.out.println` → 第 1 条失败且只失败这一条；
把某个源文件按 GBK 追加字节 → 第 2 条失败并**报出文件名**。验证完即还原。

额度建议的关键不变量（如"窗口不够时按负载性质决定谁被削"、"同一个上限只有一处定义"）同样由
`ModuleAdvisorTest` / `ModuleTargetsTest` 等用例守住；改动模块额度算法时若只有部分断言失败，
要检查是否还有一份口径定义没被覆盖。

**单位陷阱（踩过，值得记）**：`ModuleAdvisor` 里 `serviceSecondsOf()` 返回**秒**，
而 `Advice.serviceMillis` 是**毫秒**；局部变量原来叫 `serviceMs` 却装的是秒。
加"并发需求 = λ × S"时直接把它当毫秒用，需求算出来小 1000 倍
（5ms 的服务时长被当成 0.005ms），4 条用例同时失败。已把变量改名为 `serviceSeconds`，
并让 `Advice` 的字段名带单位（`serviceMillis`）。教训：**跨单位传递时，变量名与字段名都要带单位**。

---

## 六、临时放宽服务端配置来压测：必须备份、留底、还原

**先看这一条**：如果门槛能用**测试数据/账号准备**（升级、推主线、清残留状态等）满足，
就不要改共享配置。数据准备只改测试账号、不碰共享配置、不用重启、不用还原。下面的四步流程
只在"没有别的办法"时才用（例如某个门槛没有对应的准备手段、或要压的正是"门槛生效时"的行为）。

**什么时候会遇到**：压测脚本依赖的业务在目标服上没开放、或有等级/条件门槛、或名称触发校验。
典型返回码只是线索，具体含义与门槛位置以目标业务配置为准：

- 业务未开放 → 查 `business.xml` 里该 `BusinessType` 的 `levelOpenId` / `chapterOpenId`；
- 模块级条件不满足 → 查模块自己的 KV/XML 配置；
- 名称被拒 → 查屏蔽词库或文本检查配置。

**查门槛时别把 define id 当数值**（踩过）：`business.xml` 里类似
`<Business id="..." levelOpenId="56" chapterOpenId="61"/>` 的 `56`/`61` 是 **define 的 id**，
真实条件要去同一份文件里查那两个 define（例如
`<LevelOpen id="56" majestyLevel="12"/>`、`<ChapterOpen id="61" mainFbProgress="1#3"/>`）。
一度把 56 记成"等级要 56"写进了留底，所以这里明确写出来。

**这些文件是共享玩法配置，不是压测开关** —— 任何重新构建/发布并用到它的环境都会受影响。
所以改动必须走固定四步（都做过一遍，照抄即可）：

1. **先定位限制在哪**，别猜：按业务配置和实现确认是哪个条件、服务端实际读的是哪个文件
   （配置路径常由启动参数 + 工作目录叠加决定，不能只看源码里的相对路径）。
2. **改前备份两处**：就地 `配置文件.YYYYMMDD-bak` + 留底目录
   `<结果根目录>/<时间戳>-<改动名>/<配置文件>.orig`；并做校验：逐行 diff 只应有一行不同、XML 能解析。
3. **留底写清五件事**：改了什么、为什么、依据（文件:行）、影响面、**还原命令**；
   验证判据与实测结果写进同一个目录的 `conclusion.txt`。
4. **改完必须重启游戏服**（配置是启动时加载的单例），**测完必须还原并再重启**。
5. **还原同样要留底**：逐字节校验（哈希比对就地备份与留底原件三方一致）、记录还原时间与结论，
   并**回改原记录**里"当前未还原"这类会过期的表述 —— 否则下一个人读到的状态是错的。

**⚠ 还原"做了"不等于"生效了"**（实测踩到）：配置是启动时加载的单例，仓库里没有重载入口。
还原当天如果有一个进程是在配置被放宽**之后**启动的，它内存里仍是放宽后的值。
所以：还原后必须重启，且**不要**为了"让还原生效"去杀别人的调试会话（那是破坏现场；正确做法是记录状态、
由人决定何时重启）。判断"当前跑着的服加载的是哪一版"最省事的办法：看进程启动时间与配置文件的修改时间谁更晚。
