# windowbench 手册 §9–§10：代码结构与发行包

> **来源（2026-12-29 重组）**：原 `windowbench/README.md` §9–§10，正文原样迁移，小节号沿用。
> 入口与目录见 `windowbench/README.md`；细节文档在 `windowbench/docs/01..05`，历史实验/旧版手册见 `archive/module-docs/windowbench/`。

## 9. 代码结构

### 9.1 通用（三个模式共用）

| 文件 | 职责 |
|---|---|
| `ClasspathLauncher` | **通用启动器**：装配业务 classpath，按模式启动 `cli.SingleRunMain` / `cli.ScenarioMain`（只用 JDK，不能用日志设施） |
| `ClasspathAssembler` | classpath 装配（模块产物 + 必需 jar 清单 + 仓库扫描，含遮蔽/损坏 jar 排除） |
| `RunRecorder` | 结果留底：双写 stdout、写 meta/report/results.tsv/steps.tsv/conclusion、`recordRow` 写通用表、收尾生成 `report.html` |
| `Report` | **报告正文的唯一出口**（表格/结论/用法说明 → 控制台 + `report.txt`） |
| `BenchLog` | **诊断日志的唯一出口**（log4j2 异步 appender，`follow=true` 跟随 stdout 替换） |
| `HtmlReport` | 生成自包含 `report.html`（概览卡片 + 逐列注解表 + 结论 + 前提 + 词典 + 跨运行趋势） |
| `MetricGlossary` | 指标的"是什么 / 怎么读 / 易误读"单一来源（列注解与词典章节都取自它） |
| `ModuleAdvisor` | 由逐额度实测推出每个模块的建议额度（拐点 + Little's Law 取大者），并生成可粘贴的 `<Type cap>` 片段 |
| `ModuleTargets` | `advise` 的模块清单（XML）：模块名、目标 λ、驱动适配器、扫描档位 |
| `ConsoleEncoding` | 控制台流统一 UTF-8（JEP 400 只管 `file.encoding`，控制台流仍是平台编码） |
| `CliFailure` | 命令行失败的四段式报错（异常链/信息/定位/怎么调整） |
| `Options` | 参数解析与取值工具 |

### 9.2 单次命令模式 / 场景编排模式（进程内，不连服务器）

| 文件 | 职责 |
|---|---|
| `cli.SingleRunMain` | **单次命令模式入口**：解析参数、分发命令、生成结论 |
| `cli.ScenarioMain` | **场景编排模式入口**：读场景脚本、按顺序执行、汇总断言 |
| `tools/RunSingle` | **IDE 入口（单次模式）**：参数写成常量，点 Run 即可 |
| `tools/RunScenario` | **IDE 入口（编排模式）**：场景文件路径写成常量，点 Run 即可 |
| `tools/GenerateAdapterSkeleton` | **IDE 入口（生成适配器）**：参数写成常量，点 Run 即可 |
| `AdapterSkeleton` | 适配器骨架模板（唯一的一份定义，被生成器与 CLI 共用） |
| `scenario/Scenario` | 场景模型与 XML 解析（`javax.xml`，禁 DOCTYPE 防 XXE） |
| `scenario/ScenarioRunner` | 按顺序执行步骤、断言、汇总留底 |
| `BenchExecutor` | **跑一个窗口**（fork 子进程、解析结果） |
| `PlanFactory` | 从选项表构造 `BenchPlan`（两个模式共用同一套默认值） |
| `BenchRunner` | 子进程：在一个固定窗口下灌负载、采样 CPU 与并发执行数、输出结果协议行 |
| `BenchPlan` | 不可变运行参数；父子进程参数传递与序列化 |
| `BenchResult` | 结果 + 分位数 + 表格/摘要渲染 + 结论（平台期/瓶颈/压错档位）诊断 |
| `BenchDriverEntry` | 基准自己的 `ActorTypeEntry`（走与业务相同的公开提交路径） |
| `load/LoadSource` | 负载 SPI（模拟负载 / 真实业务适配器） |
| `load/SyntheticLoad` | 内置模拟负载（IO + CPU 混合） |
| `load/AdapterLoader` | 适配器加载（`--adapterClass` 直接实例化；`--adapterSource` 就地编译） |
| `discovery/ModuleScanner` | 扫描 classpath 列出可压测的 Actor 模块 |
| `ModuleLocator` | 定位本模块目录（按源码标记认，不按目录名）—— IDE 入口、场景工具、启动器、用例共用 |
| `loads/required-jars.txt` | 必需 jar 清单（数据文件，换版本只改它；**注意它在模块根的 `loads/` 下**，不在这个包路径里） |

> 本模块不随带业务适配器；要接业务负载，用
> `tools/GenerateAdapterSkeleton` 生成一个适配器，或 `--adapterSource` 就地编译。

每个包**都有 `package-info.java`**（职责 / 依赖方向 / 并发约定 / 边界），
由 `PackageDocumentationTest` 守着；包与包之间的依赖方向以那些文档为准，
本节的表只回答「某个类放在哪」。

### 9.3 舰队压测模式（端到端，连游戏服）

| 文件 | 职责 |
|---|---|
| `cli.FleetMain` | **舰队压测入口**：解析参数、逐档位扫描、渲染承载量结论、留底 |
| `tools/RunFleet` | **IDE 入口（舰队）**：参数写成常量，点 Run 即可 |
| `tools/RunFleetAgainstStub` | **IDE 入口（替身服务器演练）**：自己起替身服务器，不依赖任何外部设施 |
| `client/Transport` | **载体接口**（可替换）：只认 `byte[]`，不认识任何协议细节 |
| `client/TransportFactory` | 载体工厂 SPI：持有跨连接共享的资源（事件循环组） |
| `client/TransportSelector` | 按名字选载体（`websocket` / …）；换协议的唯一落点 |
| `client/WebSocketTransport` | Netty WebSocket V13 载体（**共享事件循环组**，二进制帧只搬字节） |
| `client/LoopbackTransport` | 内存回环载体：让上层状态机脱离网络可测（可强制半包/断连） |
| `client/MessageCodec` | **消息层**：帧编解码 + 流式拆包（粘包/半包），与载体无关 |
| `client/PbCodec` | **业务编码层**：cmd ↔ Protobuf 类名、消息 ↔ 字节 |
| `client/ProtoAssets` | 定位 proto 产物（`.ds` 描述符集合 / `proto_mapping.xml`） |
| `client/GameServerConnection` | 载体 + 消息层 + 请求响应关联 + 超时 + 断连失败；`open(factory)` 免接线顺序出错 |
| `client/StubGameServer`（test） | 替身游戏服：真 WebSocket + 真协议 + 真 Protobuf，业务应答可编程 |
| `fleet/FleetConfig` | 舰队配置（XML）+ 覆盖入口 + 开跑前的校验 |
| `fleet/PlayerScript` / `fleet/Scripts` | 玩家脚本 SPI 与内置脚本注册表（`--list-scripts` 查看） |
| `fleet/VirtualPlayer` | 一个虚拟玩家：连接 + 登录 + 业务请求 + 采点 |
| `fleet/PlayerFleet` | 舰队编排：错峰登录、虚拟线程、重连、停止条件、指标合并 |
| `fleet/FleetMetrics` | 共享计数（`LongAdder`，不加锁）+ 失败分类 |
| `fleet/LatencyHistogram` | 定长桶延迟直方图（内存固定，相对误差 ≤ 6.25%） |
| `fleet/FleetRun` | 单轮结果：报告渲染 + 历史表行 + `isClean()` 判定 |
| `fleet/CapacityReport` | 逐档位结果 → 承载量结论（实测边界 / 退化起点 / 建议承载量） |
| `src/main/resources/windowbench/fleet.xml` | 舰队配置（目标地址、玩家数、脚本、错峰、重试）；打进 jar，按 classpath 资源读 |


> 本模块**没有任何 shell 脚本**：启动、classpath 装配、结果留底、骨架生成全部是 Java。
> 原因见仓库约定 —— shell 的编码/转义极易出错（`.ps1` 缺 BOM 时中文会撑破字符串字面量、
> `.cmd` 重写文件会把中文变乱码），且无法单测。

### 依赖说明

依赖清单与每条依赖的**理由**都在 `pom.xml` 里（那里是唯一权威）：被测量的对象是
`actor-virtual`（底层 Actor 框架，不是 engine），协议层是自有的 `com.zyd.game:proto`，
`engine` 只在 **test** 作用域出现（线格式兼容用例）。这里不再重复一份会漂移的清单。

两条容易误会的边界：

- **主代码零 engine 依赖**：`client` 包不碰传输、会话与配置，才能脱离网络单测。
  写成主作用域等于把 engine 的整条栈绑进压测工具。
- **协议层是自有的 `protobuf-support`**（2026-10-26 起，原名 `proto`，2026-10-27 改名）：原来用的 `protobuf3-wrapper` + `message-api`
  没有声明许可证、且来自私有仓库，已删除；它们会传递引入 GPL-2.0 的 mysql 驱动，
  对会被分发的发行包是硬阻断。

构建（依赖会自动按 reactor 顺序装好）：

```bash
cd game-platform && mvn -pl windowbench -am install -DskipTests
```

**模式 3 的额外前提**：PB 描述符集合与 cmd 映射由协议层提供，**不在本模块的 jar 里**，
只能按路径找。`ProtoAssets` 的定位顺序是：① `-D` 覆盖 → ② 发行包内的 `proto/` →
③ 从当前工作目录逐级向上找描述符目录；找不到会明确报错（而不是让后面每个 cmd 都查不到类名）。
要指向另一份协议时用 `-Dwindowbench.proto.descSet=<目录> -Dwindowbench.proto.mapping=<文件>` 覆盖
（属性名里的 `windowbench.` 前缀是**冻结的运行时契约**，不要因为模块改名就跟着改）。

---

## 10. 打成发行包，拷到别的机器（含 Linux）

> **当前状态（2026-12-01）：发行包由 `-Pdist` 显式开启**，默认构建不产出
> （理由：发行包要把协议描述符集合一起打包，而它们由外部业务服工程的 generate-sources 产出；
> 默认绑定会让「只有 game-platform/ 的干净检出」一打包就在最后一步失败）。
> 2026-12-01 已在 WSL（真实 Linux 内核）上验证过：解压后脚本可执行、proto 按发行根定位成功、
> `fleet --dry-run` 正常；证据 `platform-results/2026-12-01_t08-wsl-correctness-and-dist/`。

这个工具不只在 IDE 里用。`mvn -Pdist package` 会产出一个自包含的发行包，
解压后直接跑，**不需要仓库、不需要 Maven、不需要 IDE**。

### 10.1 构建

```bash
mvn -pl windowbench -Pdist -DskipTests package
```

proto 产物默认取仓库内的业务服参考工程
（`../../server/pjc5-mainserver/target/generated-sources/{proto_desc_set,proto_mapping}`）；
别的检出用 `-DprotoDescSetDirectory=<目录> -DprotoMappingDirectory=<目录>` 覆盖。

产物在 `windowbench/target/`：

| 文件 | 用途 |
|---|---|
| `windowbench-1.0.0-dist/` | 目录形式，本机直接跑 |
| `windowbench-1.0.0-dist.tar.gz` | **Linux 首选** —— 保留 `.sh` 的可执行位（实测 `-rwxr-xr-x`） |
| `windowbench-1.0.0-dist.zip` | Windows 上解压方便 |

`-DskipTests` 只是跳过**执行**用例；测试仍然会**编译**。要连编译都跳过用
`-Dmaven.test.skip=true`。

**`.sh` 必须是 LF**：CRLF 会让 shebang 变成 `#!/bin/bash\r`，Linux 上直接报
`bad interpreter: No such file or directory`（2026-12-01 在 WSL 实测踩到）。
`game-platform/.gitattributes` 钉了 `*.sh text eol=lf`，
`AssemblyDescriptorTest.linuxLaunchScriptUsesLfLineEndings` 在构建期检查磁盘字节。

### 10.2 包里有什么

```
windowbench/
  bin/                     本模块自己的 class
  lib/                     全部依赖 jar（含 业务服工程，业务适配器需要它）
  proto/proto_desc_set/    PB 描述符集合（.ds）—— 从业务服工程的构建产物里取的
  proto/proto_mapping/     cmd 映射 XML
  scenarios/  targets/     现成的编排与清单 XML
  config/                  使用者自备的 msWorkspaceConfig.xml（见 10.4）
  windowbench.sh / .bat    启动脚本
```

**proto 产物必须随包发出**：它们由 mainserver 的 `generate-sources` 生成、不在任何 jar 里，
到了没有仓库的机器上就再也找不到。所以 `DistributionLayout` 会**按本类所在位置反推发行根**
（`bin/` 或 `lib/` 的父目录），再找 `<发行根>/proto/...` —— 于是**不用加任何 `-D` 参数**，
从任意工作目录启动都能找到。

**许可证文件也要随包发出**：`LICENSE` + `NOTICE` + `COMMERCIAL-LICENSE.md` + `THIRD-PARTY-LICENSES.md`
+ `LGPL-2.1.txt` + `THIRD-PARTY-SOURCES.md` + `third-party-sources/mariadb-java-client-3.5.11-sources.jar`
（AGPL-3.0 要求接收方拿到许可证副本；MIT 要求保留 KCP 的版权声明；MariaDB 驱动的 LGPL-2.1-or-later
要求附许可全文、对应源码与替换说明）。
本工程自身的许可是 **AGPL-3.0 + 商业授权（双许可）**，判据与四条硬约束见 `game-platform/README.md` 的「许可」一节，
什么时候要付费见 `game-platform/COMMERCIAL-LICENSE.md`。
注意 `lib/` 里**不会有** MySQL 驱动 —— 它由使用者自备（见 10.4）。

### 10.3 在 Linux 上跑

```bash
tar xzf windowbench-1.0.0-dist.tar.gz
cd windowbench

# 只校验配置、不建连接（第一次务必先跑这个）
./windowbench.sh fleet --dry-run

# 连真实服压测
./windowbench.sh fleet --script=idle --players=10 --duration=20 \
    --host=10.0.0.5 --port=9100 --zone=1

# 只量 Actor 窗口（进程内，不连服务器）
./windowbench.sh single sweep --io=10
```

脚本只做三件事：定位发行根 → 拼 `-cp "bin:lib/*"` → 把参数原样转给入口类。
**参数解析与默认值全在 Java 里**（有用法说明、有单测），脚本里不重复一份 ——
两边各写一份必然漂移。

不想用脚本也行，脚本拼出来的就是：

```bash
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "bin:lib/*" \
     com.zyd.game.windowbench.cli.FleetMain --dry-run
```

（`single` / `scenario` 换对应的入口类：`cli.SingleRunMain` / `cli.ScenarioMain`。）

### 10.4 `--zone=auto` 需要你自备 `config/msWorkspaceConfig.xml`

发行包里**故意不预置**这份文件 —— 它带数据库连接（`Resource_User` / `Resource_Password`，
密码是密文但解密方式就在同一个仓库里）。把它打进包等于让每个拿到包的人都拿到这套凭据。

需要 `--zone=auto` 时自己拷一份进去：

```bash
scp <服务器>:<服务器根>/<业务服模块>/src/main/config/msWorkspaceConfig.xml ./config/
```

定位顺序：① `-Dwindowbench.workspace.config=<文件>` → ② `<发行根>/config/msWorkspaceConfig.xml`
→ ③ 从当前工作目录逐级向上找任一模块下的 `src/main/config/msWorkspaceConfig.xml`。

**不拷也能跑**：`--host` / `--port` / `--zone` 直接给值时完全不读它。

**密文口令需要你提供解密密钥（2026-10-27 起）**：配置里 `Resource_CipherPwd=true` 时，
`Resource_Password` 是 DES 密文，而本工具**不再内置密钥**（那把密钥属于目标系统，
留在源码里等于把对方的密钥和产品名一起分发）。用
`-Dwindowbench.workspace.cipherKey=<密钥>` 传进来，否则 `--zone=auto` 会明确报错：

```
配置里的库口令是密文（Resource_CipherPwd=true），但本工具没有内置解密密钥 ——
请用 -Dwindowbench.workspace.cipherKey=<密钥> 提供；不提供就只能改用明文口令（Resource_CipherPwd=false）
```

不想传密钥就把那行改成明文：`<Resource_CipherPwd>false</Resource_CipherPwd>` + 明文口令。
（`fleet/WorkspacePasswordCipherTest` 用固定向量钉住"DES/ECB/PKCS5Padding + 十六进制"这条变换，
改算法或编码会在那里失败。）

**还需要 JDBC 驱动，而发行包里也没有它**（2026-10-26）：查 `ZoneConfig` 表要用驱动，
而 MySQL Connector/J 是 **GPL-2.0 + FOSS 例外** —— 打进发行包等于让每个拿到包的人
承担一次 GPL 再分发义务，而本工程整体是 AGPL-3.0（双许可）。所以驱动由你自备：

```bash
cp mysql-connector-j-*.jar <发行根>/lib/     # 启动脚本用 -cp "bin;lib/*"，放进去即生效
```

本机/IDE 里跑用 `mvn -Pmysql-driver ...`（见 `pom.xml` 里该 profile 的注释）。
忘了放不会静默失败：报的是"classpath 上没有能处理该 URL 的 JDBC 驱动"，
并给出上面两条办法（由 `ZoneResolverDriverTest` 守着，它不会被误报成网络/密码问题）。

### 10.5 打包这件事本身怎么被守住的

assembly 的错误几乎都是**静默**的，所以有 `AssemblyDescriptorTest` 盯着四条：

| 用例 | 守什么 | 踩过的坑 |
|---|---|---|
| `descriptorParsesAndCommentsHaveNoDoubleDash` | 能解析 + 注释里没有 `--` | XML 注释里写 `--file=...` 示例 → 解析直接失败（只有跑到 assembly 那一步才报，前面几分钟构建白等） |
| `everyFileSetDirectoryExists` | 每个 `<fileSet><directory>` 都真实存在 | **assembly 对不存在的目录是静默跳过的** —— 实测指错一个路径，构建成功、包里没有启动脚本、没有任何警告 |
| `launchScriptsArePresentAndShipped` | 两个脚本在位且真的被打进包 | 少文件里最容易被忽略的一种：包能解压、jar 齐全、就是没法启动 |
| `packagedPathsMatchRuntimeConstants` | 包内路径与 `DistributionLayout` 常量一致 | 打包侧与运行侧的**接口**；改一边忘另一边 → "包里明明有 proto/，运行时说找不到" |

另有一条 `formatsIncludeTarGzForLinux`：必须有 `tar.gz`，因为 **zip 不保证保留 `.sh` 的可执行位**
（Linux 上会变成 `Permission denied`）。

### 10.6 构建环境上的两个坑（不是本模块的问题，但会挡住打包）

1. **`junit` 版本**：本工程父 pom 把 `junit` 钉在 **4.12**，而 `Assert.assertThrows` 是 **4.13** 才有的。
   在 IDE 里"能编译"是因为本模块原来没声明 junit、版本由传递依赖决定，恰好命中了 4.13.2；
   走 `mvn package` 时是 4.12 → 测试编译失败（`找不到符号: 静态 assertThrows`）。
   已修：本模块显式声明 `junit`（继承父 pom 的 4.12），需要 `assertThrows` 的地方用测试树里的
   `Throws` 助手（签名与 JUnit 4.13 一致，4.12/4.13 都能编）。
   **推论**：别用"手工拼 classpath 跑用例全绿"去证明"用 Maven 也能过" —— 两者解析出的依赖版本可能不同。
2. **Maven `settings.xml` 的 `localRepository` 里混进了不可见字符**（U+202A）：
   现象是 `Could not create local repository at <cwd>\?G:\...\repository`。
   `-Dmaven.repo.local=` 在命令行上不生效，用环境变量可以：
   ```bash
   MAVEN_OPTS='-Dmaven.repo.local=G:\apache-maven-3.9.9\repository' mvn ...
   ```
   根治办法是把 `conf/settings.xml` 第 54 行那个路径重新手打一遍（去掉隐藏字符）。

**离线构建的额外限制**：`业务服工程` 的 `generate-sources` 会用 `maven-scm-plugin`
从 SVN 检出 proto 源码，离线（`-o`）时必然失败；若该服正在运行、`target/generated-sources/proto`
被占用，还会报 `Cannot remove ...`。所以**完整的 `mvn package` 需要在有网络、且目标服未运行的环境上做**。
本模块的 assembly 描述已用"指向真实产物的临时工程"单独验证过（产出目录/zip/tar.gz 布局与
`-rwxr-xr-x` 都核对过）。
