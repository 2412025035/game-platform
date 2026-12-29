# windowbench 文档 §六·一–§六·四：取证、名称生成、BOM 与发行包

> **来源（2026-12-29 重组）**：原 `windowbench/docs/03-results-and-config.md` §六·一–§六·四，正文原样迁移，小节号沿用。
> 入口与目录见 `windowbench/docs/03-results-and-config.md`。

## 六·一、日志与配置取证：业务拒绝在 `debug`，服务端异常才在 `error`

**什么时候会遇到**：脚本报告里写着"失败原因"，去服务端找 `error` 日志却一条都没有，
于是怀疑"日志没打/服务没连上/看错环境"。

**判据**：服务端日志通道通常分工如下 —— **业务返回码只进 `debug`，永远不进 `error`；
只有抛异常才进 `error`**：

| 要找的东西 | 去哪找 | 匹配串 |
|---|---|---|
| 业务返回码 | `debug/debug` | `resultConst":<码>` |
| 请求/响应明细 | `debug/debug` | 对应 `cmd=...` 的请求/响应行 |
| 服务端异常（NPE 等） | `error/error` | 异常类名 / 业务类方法名 |
| 登录、启动、模块登记 | `info/info` | 模块/额度登记等 |

**三个读法坑**：
1. `error` / `warn` / `info` / `debug` 这几个**当前**日志文件**没有 `.log` 后缀**，
   当天不会有按日期命名的当前文件（滚动时被换下去的旧文件才带日期）。
2. 用裸数字搜 `warn` 会命中无关字段（如某条 id）；必须带上下文（`resultConst":<码>`）。
3. 正在被服务进程独占写入的文件可能无法整文件读取；用支持共享读的工具（如 `Get-Content` /
   `Select-String`）或先拷贝再读。

**"请求数 − 响应数 = 异常数"这个判据很好用**：
在 `debug` 里数某 cmd 的请求行与响应行，缺口就是"服务端抛异常、一个字节都没回"的请求数 ——
客户端会表现为**等满超时才失败**。注意响应类名可能随协议层重构变化，匹配串要按当时版本取。
同样的思路也适用于配置与回调问题取证：先确认"调用点是否存在 / 进程是否加载了修复版 class /
日志设施是否真的在写"，再下结论；不要把确定性缺陷伪装成"等久一点就好"或依赖无日志推断成功。

## 六·二、名称生成：字母表必须避开词库，且盐要扩散到每一位

**什么时候会遇到**：压测脚本要生成会被服务端校验的名称（建队、改名、起昵称）。

要记住两条通用教训（都踩过）：

1. **字母表与词库冲突**：随机拼出的名称可能命中屏蔽词/敏感词库，拒绝率可能高达百分之十几；
   并且服务端的匹配可能大小写不敏感、还有长度/边界细节。不要靠"多试几次"兜底 —— 应选一个
   与词库逐条穷举零冲突的字母表，并用"读真实词库做性质断言"的用例守住（词库新增条目时用例失败
   并列出冲突词），而不是手写黑名单。
2. **盐没有扩散到每一位**：如果生成算法把 salt 只作用在名字前几位，后缀对所有 salt 完全相同；
   恰好命中敏感后缀时，重试多少次都换不出可用名字。做法是每一位先做充分混合（如 splitmix64），
   并用"多个 salt 下每一位都出现多种字符"的性质用例守住。

这些是纯算法性质，不依赖具体业务：把字母表合法性、生成结果不命中词库、salt 影响每一位写成单测，
比在压测报告里看到一堆业务拒绝再回头猜原因便宜得多。

## 六·三、PowerShell 会把源文件写成带 BOM 的 UTF-8，javac 直接失败

**什么时候会遇到**：用 PowerShell 回写 `.java` 源文件（`Set-Content -Encoding UTF8`、
`Out-File`），Windows PowerShell 5.1 默认**带** BOM。

**后果（两层，第二层更阴）**：
1. `javac -encoding UTF-8` 报 `非法字符: '\ufeff'`，编译整体失败；
2. 更阴的是它会让**敏感性验证给出假通过** —— 编译失败后 `target/classes` 里还是旧类，
   用例照样"全绿"，于是你以为"缺陷没被用例覆盖"，其实是根本没编译进去。
   实测踩到：第一次敏感性验证就是这个假通过，第二次才拿到 1:1 结果。

**做法**：
- 回写源文件用 `[System.IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding($false)))`；
- 看到"`MAIN_EXIT`"之类的编译退出码时**不要把它丢进 `Out-Null`** ——
  编译失败必须当场看见，否则后面所有验证都不可信；
- 敏感性验证的正确姿势：改完先确认编译退出码为 0，再跑用例。
  用例没失败时要先问"是不是没编译进去"。

**守住的用例**：`OutputChannelTest#sourceFilesAreUtf8` 现在**两条断言**：
严格 UTF-8 解码 + **不带 BOM**。BOM 本身是合法 UTF-8（解码成 `U+FEFF`），
所以只靠解码发现不了它 —— 必须单独查前三个字节。

### 六·三·一、`@argfile` 里**引号内的反斜杠是转义字符**

**什么时候会遇到**：写一个新的 `javac @xxx-args.txt`（例如只想编译**一个**源文件来验证改动，
而不是走全量 `javac-main-args.txt`），并且路径用引号包起来。

**后果**：`-cp "<repo>\server\..."` 里的 `\c`、`\s` 会被当成转义序列吃掉，
javac 拿到的是一串**根本不存在的路径**，于是报**满屏**"程序包 com.上游.xxx 不存在"、
"找不到符号" —— 看起来像"依赖全丢了/源码坏了"，其实是 argfile 的写法错。
实测：同一个 argfile，加引号 → 412 行错误；去掉引号 → `exit=0`、0 行输出。

**做法**：
- argfile 里的路径**一律不加引号**（本模块现有的 `javac-*-args.txt` 全都是这个写法）；
- 代价是**带空格的路径没法写** —— 所以从别处（例如运行中进程的命令行）抄 classpath 时，
  先把含空格的条目剔掉（例如 IDE 自带的 `idea_rt.jar` 编译期用不到）；
- 反例判据：如果一次"只编译一个文件"的验证出现**几十上百行**"程序包不存在"，
  先怀疑 argfile 写法，不要先怀疑代码。

**2026-10-15 又踩了一次（同一条坑，但现象完全不同）**：`java @args.txt` 里给 `-cp` 的值加引号 ——
`-cp "target\test-classes;target\classes;G:\apache-maven-3.9.9\repository\..."` 里的 `\a`
被当成转义序列吃掉（变成 `G:apache-maven-3.9.9\...`），于是 java 报
`错误: 找不到或无法加载主类 ...`（`ClassNotFoundException`）—— 看起来像"类没编译 / classpath 没拼对"，
其实是引号。实测对照（同一份 argfile、只改引号）：值带引号（`-cp` 同行或分行都一样）→ 找不到主类；
**值不带引号（`-cp` 与值分两行）→ 正常跑起来**。
判据：`java @argfile` 报"找不到主类"而 `Test-Path target\test-classes\...\Foo.class` 是 True 时，
先看 argfile 里的引号，**不要**先去怀疑编译或依赖。

**顺带一条有用的做法**：验证服务端产品代码改动能编译，不必跑 maven ——
从**运行中的服务进程**取 classpath 即可：
```powershell
$cl = (Get-CimInstance Win32_Process -Filter "ProcessId=<主服PID>").CommandLine
$i  = $cl.IndexOf('-classpath'); $s = $cl.IndexOf('"', $i)
$cp = $cl.Substring($s+1, $cl.IndexOf('"', $s+1) - $s - 1)
$cp = ($cp.Split(';') | Where-Object { $_ -notmatch ' ' }) -join ';'   # 剔掉带空格的
# 再把 -d <临时目录> / -nowarn / -encoding UTF-8 / -cp <$cp> / <单个源文件> 写进 argfile（不加引号）
```

它拿到的是**这个进程真实在用的那套依赖**，比手工拼 classpath 可靠；
`-d` 指向临时目录，不会污染 `target\classes`。

## 六·四、发行包：这个工具要能拷到别的机器（含 Linux）上跑

**当前状态（2026-12-01）**：发行包由 **`-Pdist`** 显式开启（`mvn -pl windowbench -Pdist -DskipTests package`），
默认构建仍不产出 —— 它需要 proto 产物，而干净检出上没有。已在 WSL（真实 Linux 内核）验证：
解压后脚本可执行、`fleet --dry-run` 正常、proto 按发行根定位成功。

**什么时候会遇到**：不在 IDE 里用，而是 `mvn -Pdist package` 打成包拷到别的机器（通常是 Linux）上跑。

**做法**：产出 `target/` 下的 `windowbench-1.0.0-dist/`（目录）+ `.tar.gz` + `.zip`。布局：
`bin/`（本模块 class）+ `lib/`（全部依赖）+ `proto/`（PB 产物）+ `scenarios/`、`targets/`
+ `config/` + `windowbench.sh`/`.bat`。详细用法见 README §10。

**五条必须记住的**：

1. **proto 产物要随包发出，并且运行时能自己找到**。
   原版里它们由外部业务服工程的 `generate-sources` 生成；本副本没有那个生成步骤，
   基准用的是自建测试样例（`tools/OwnEngineLaneProtocol` / `OwnEngineClaimProtocol` /
   `OwnEngineBroadcastProtocol`，描述符集合与 cmd 映射都自包含）。无论哪种来源，
   它们都**不在本模块的 jar 里**，所以要随包发出并在运行时按路径找。
   所以 `DistributionLayout` 按**本类所在位置**（`CodeSource`）反推发行根 ——
   `bin/` / `lib/` / `classes/` 三者的父目录 —— 再找 `<发行根>/proto/...`。
   用工作目录推是错的：使用者可能在任意目录执行 `/opt/windowbench/windowbench.sh`。
   **这三个目录名必须显式列出**，放宽成"任意目录的父目录"会在错误的位置找 `proto/`，
   那种失败比返回 null 难查得多。
2. **`config/msWorkspaceConfig.xml` 故意不随包发出**：它带数据库连接（含密码）。
   需要 `--zone=auto` 的人自己拷进 `config/`。这是有意的取舍，不是漏了。
3. **assembly 的错误几乎都是静默的**，所以有 `AssemblyDescriptorTest` 守着：
   - **XML 注释里不能有连续两个减号**：写 `--file=...` 这种命令行示例就会让解析失败，
     而报错要等 assembly 那一步（前面几分钟构建白等）。实测踩到，而且是**同一个坑第二次**
     （第一次在 `actor_runtime.xml`）；
   - **`<fileSet><directory>` 指向不存在的目录会被静默跳过**：实测指错一个路径，
     构建成功、包里没有启动脚本、**没有任何警告**。用例现在逐条检查目录存在性；
   - 启动脚本在位且真的被打进包；包内路径与 `DistributionLayout` 常量一致（打包侧与运行侧的接口）；
   - 必须产出 `tar.gz`：**zip 不保证保留 `.sh` 的可执行位**（Linux 上变 `Permission denied`），
     实测 tar.gz 里是 `-rwxr-xr-x`。
4. **`.sh` 必须是 LF，否则 Linux 上根本起不来**（2026-12-01 实测，阻断级）：
   CRLF 让 shebang 变成 `#!/bin/bash\r`，执行报
   `bash: ./windowbench.sh: /bin/bash^M: bad interpreter: No such file or directory`，
   而包内容、jar、权限位看起来全都正常。`game-platform/.gitattributes` 钉了 `*.sh text eol=lf`；
   守卫是 `AssemblyDescriptorTest.linuxLaunchScriptUsesLfLineEndings`（按磁盘字节查 CR）。
   **同一缺陷在 `mainserver/src/main/dist/mainserver.sh` 也存在过**（85 行全 CRLF），
   由 `mainserver` 的 `SourceHygieneTest` 同口径守着。
5. **脚本只做"定位根 + 拼 classpath + 转发参数"**：参数解析与默认值全在 Java 里。
   两边各写一份必然漂移（这里补了默认端口、那边没补，行为就不一样了）。

**构建环境上的两个坑**（不是本模块的问题，但会挡住打包）：

- **`junit` 版本**：父 pom 钉 **4.12**，`Assert.assertThrows` 是 **4.13** 才有的。
  在 IDE 里"能编译"是因为本模块原来没声明 junit、版本由传递依赖决定恰好命中 4.13.2；
  `mvn package` 用 4.12 → 测试编译失败。已修：本模块显式声明 junit（继承 4.12），
  需要 `assertThrows` 的地方用测试树里的 `Throws` 助手（签名与 JUnit 4.13 一致）。
  **推论（比这一条更值钱）**：**别用"手工拼 classpath 跑用例全绿"去证明"用 Maven 也能过"** ——
  两者解析出的依赖版本可能不同。
- **Maven `settings.xml` 的 `localRepository` 混进了不可见字符 U+202A**：
  现象 `Could not create local repository at <cwd>\?G:\...\repository`；
  `-Dmaven.repo.local=` 在命令行上不生效，用 `MAVEN_OPTS` 环境变量可以。
  根治是重新手打那一行路径。

**离线构建的额外限制**：外部业务服工程的 `generate-sources` 若需从版本库检出 proto 源码，
离线必然失败；若目标服正在运行、`target/generated-sources/proto` 被占用，还会报 `Cannot remove ...`。
所以完整 `mvn package` 要在有网络、目标服未运行的环境上做，或使用已生成的产物目录与 `-DprotoDescSetDirectory` /
`-DprotoMappingDirectory` 指向。
