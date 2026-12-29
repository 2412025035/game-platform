# windowbench 文档：构建、JPMS 与原版差异

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），后续按现行代码修订（2026-12-29 更新用例口径）。
> 章节号（§二·四、§十一·二·三 …）保持不变，便于其它文档里的交叉引用继续有效。

## 七、命令行跑的是构建产物，不是源码

**现象**：改了源码，命令行跑出来还是老行为（"我明明改了"）。

**原因**：`ClasspathLauncher` 是 fork 子进程执行，子进程用的是装配好的 classpath；
`java -cp windowbench\target\classes ...` 同理 —— 两者都指向 `target/classes` 这个**构建产物**。

**做法**：改完源码先 `mvn -pl windowbench -am install -DskipTests`（或让 IDE 重新 build）；
不确定时看 `target/classes` 里对应 `.class` 的修改时间与源码比对。

**证据**：2026-09-18 会话中源码已改到 14:xx，而 `target/classes` 还是 09-17 11:59 的构建，
第一次集成验证跑的就是旧代码（表现为留底目录里仍然没有 `steps.tsv`）。

**顺带**：命令行加 `-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8`。
`ClasspathLauncher` 只给**子进程**加这两个参数，自己的输出仍走当前 `System.out`，
不加会出现"子进程报告正常、启动器那几行乱码"。

### 用例需要外部工程生成的 proto 产物；纯 `game-platform/` 检出时它们显式跳过（2026-11-23）

`windowbench` 的 8 个用例类（`client/PbCodecTest`、`EngineWireCompatibilityTest`、
`EngineWebSocketRoundTripTest`、`WebSocketTransportTest`、
`fleet/PlayerFleet{Test,LoginStormTest}`、
`fleet/cmd/{CommandScenarioTest,CrossPlayerScenarioTest}`）
要读 `target/generated-sources/proto_desc_set` —— 它由**外部业务服工程**的 `generate-sources`
产出，**不在任何 jar 里**。

- **生产路径**（压测端）：`ProtoAssets.descriptorSetDir()` 找不到仍然**硬失败** ——
  缺协议没法压测，静默跳过只会让人以为「压测跑通了」；
- **用例**：`ProtoFixtures.assumeProtoAssetsAvailable()` 用 JUnit `Assume` → 缺产物时整类记为
  **skipped**（报告里看得见），有产物的开发环境里照常执行；要用完整验证时
  `-Dwindowbench.proto.descSet=<目录>` 指过去。

判据（2026-12-29 实测，当前树无外部 proto 产物）：`mvn -pl windowbench clean test` 总 BUILD SUCCESS；
默认 execution **320 个用例 / 0 失败 / 9 skipped**（8 个契约类在 `@BeforeClass` 被整类跳过各记 1 条，
另 `AssemblyDescriptorTest` 中 1 条检查外部生成目录的用例被跳过），
`codec-mechanics` execution **10 / 0 / 0 / 0**。有外部 proto 产物时这 8 个契约类执行，用例数相应增加；
需要完整验证时用 `-Dwindowbench.proto.descSet=<目录>` 指过去。

#### 补丁（2026-11-30）：机制覆盖不再依赖外部产物，由自建夹具保证

上面那条留下了一个**真实的覆盖漏洞**：纯 `game-platform/` 检出时这 8 个类全 skipped，
于是 `PbCodec` 的编码/解码/缓冲复用/失败快速**零覆盖** —— 改坏了也没人发现
（T07 的判据是「无外部产物时可构建」，但「可构建 + 零覆盖」不叫交付）。

现在按用途分成两类，**类别写在类名与 javadoc 里**：

| 类别 | 用例 | 依赖 | 何时执行 |
|---|---|---|---|
| **机制** | `client/PbCodecMechanicsTest`（10 条） | 自建夹具 `client/CodecMechanicsProtocol` | **永远执行** |
| **契约** | 上表那 8 个类 | 外部业务服的 `proto_desc_set` | 有产物时执行，否则 skipped |

- 夹具用 `DescriptorProtos` **在代码里现造** `.ds` 与 `proto_mapping.xml`
  （不是提交二进制文件：二进制进仓库就没人敢改，diff 也不可读）；
- 包名与 cmd 前缀刻意与真实协议区分（`bench.codec.fixture` / `9_0`、`9_A`），
  避免与进程级池里的真实类型/cmd 撞名；
- **为什么机制用例单独一个 JVM**：`ProtobufDescriptorPool` 是「整表替换」、
  `ProtobufMappingPool` 是「累积」。机制用例用自己的夹具替换描述符池后，
  同 JVM 里后续跑真实契约用例时映射池里已含夹具 cmd、描述符池里却没有夹具类型，
  报错是「message type bench.codec.fixture.X not exist」——看起来像协议坏了。
  所以 `pom.xml` 里用第二个 surefire execution（`codec-mechanics`，`reuseForks=false`）
  给它独立 fork：**池是进程级单例，隔离方式就该与 JVM 对齐**。
  另外两个"修法"都不合适 —— 让映射池支持替换会改变生产语义（多文件累积是文档化行为），
  让契约用例跳过查不到类型的 cmd 等于把真守卫改弱；
- **1:1 敏感性验证**（2026-11-30）：删掉 `PbCodec.encode` 里的 `sink.reset()` →
  `encodesDeterministically` / `encodesEmptyMessageToZeroBytes` /
  `reusedBufferDoesNotLeakPreviousMessage` 三条变红；恢复后 10/10 全绿。

判据：`mvn -pl windowbench clean test` → 默认 execution **320/0/0/9**（其中 9 skipped 为上表 8 个契约类
的整类跳过 + 1 条依赖外部 proto 目录的 assembly 检查），`codec-mechanics` **10/0/0/0**。

### 手工跑 `target\*.txt`（argfile）时，CWD 必须与 argfile 的写法匹配

**现象**（2026-09-28 实测）：`cd target` 后跑 `java @junit-args.txt`，得到
`initializationError(JUnitCommandLineParseResult)` × 23 与
`Tests run: 23, Failures: 23`，明细是
`Caused by: java.lang.ClassNotFoundException: com.zyd.game.windowbench.AssemblyDescriptorTest`
—— 看起来像"测试代码被改坏了"，实际上一个类都没加载失败在代码上。

**原因**：`target\` 下这些 argfile 的 classpath **写法不统一**，
而 `java` 对 classpath 里的相对路径是**按当前工作目录**解析的：

- `junit-args.txt`（windowbench）开头是 `target\test-classes;target\classes;...`（**相对**）→
  只有 CWD = 模块目录（`game-platform\windowbench`）时才指向真实产物；
  在 `target\` 里跑会去找 `target\target\test-classes`，不存在 → 23 个类全部 `ClassNotFoundException`。
- `junit-misc-actor.txt`（上游基础框架工程）用的是 `G:\...\上游基础框架工程\target\test-classes`（**绝对**）→ CWD 随便。

**做法**：跑之前先看 classpath 的头几个条目是不是相对路径。

<pre>
  # windowbench 的 argfile 相对路径 → 必须在模块目录下跑
  cd game-platform\windowbench ; java @target\junit-args.txt

  # 上游基础框架工程的 argfile 绝对路径 → CWD 无关
  java @G:\...\windowbench\target\junit-misc-actor.txt
</pre>

**判据**：只要看到"全部用例都以 `initializationError(JUnitCommandLineParseResult)` 失败"、
且数量等于你传进去的类数，**先怀疑 CWD/classpath，不要怀疑代码** ——
真正的代码问题不会让 23 个类同时连类都找不到。

**证据**：同一条命令在 `target\` 下 `Tests run: 23, Failures: 23`（exit 1），
换成模块目录后 `OK (182 tests)`（exit 0）。

### 传给启动器的 `-D` 不会自动到达子进程

**现象**：命令行写 `-Dcom.zyd.game.actor.modulePermitReportMillis=2000` 想加快上报，
日志里却仍是 `module permit reporter started, intervalMillis=60000` ——
看起来像"代码没生效"，实际是**属性没传到被测进程**。

**原因**：`single` / `sweep` 模式每个窗口都在**子进程**里跑
（`BenchExecutor.writeChildArgFile` 组装子进程的 `java @argfile`），
子进程是独立 JVM，**不继承父进程的 `-D`**；而该方法是**显式列出**要传的属性的。

**做法**：`BenchExecutor` 现在会把前缀为 `windowbench.` 的系统属性转发给子进程
（`FORWARDED_CHILD_PROPERTY_PREFIX`）。新增"给被测进程用的开关"时，
属性名必须用 `windowbench.` 前缀，否则不会生效。

**判据**：凡是"命令行传了、子进程里没反应"的 `-D`，先去看 `writeChildArgFile` 有没有转发它，
不要先怀疑被测代码。

**证据**：修复前 `intervalMillis=60000`（属性被静默忽略）；修复后
`intervalMillis=2000`，并因此拿到端到端峰值数据
`actorType=example_user, lane=NORMAL, cap=512, inFlight=3, peak=200`。

---

## 九、JPMS：本模块也有 module-info（2026-10-10）

模块名 **`com.zyd.game.windowbench`**。三条与其它模块不同的点：

1. **`requires java.compiler`**：`load/AdapterLoader` 用
   `ToolProvider.getSystemJavaCompiler()` 就地编译适配器源码。漏了这条，
   拿到的 compiler 是 `null`，报的是 `NullPointerException` 而**不是**"找不到模块" ——
   排查方向会被引到"适配器源码写错了"上。
2. **没有 `opens`**：本模块的反射目标是**外部适配器类**（`--adapterClass` / `--adapterSource`，
   通常在 classpath 上，属 unnamed module —— 它默认开放），不反射本模块自己的非公开成员。
3. **module-info 里没有 engine**：engine 是 **test 作用域**依赖，不参与主代码编译，
   所以描述符里不该出现它；两条兼容用例在 **test classpath** 上跑，能直接看到 engine
   （理由与实现见 §八）。

**描述符不参与用例执行**：用例（JUnit 4，非模块化）在 classpath 上运行，
加 module-info 之后全绿、无需配置 surefire。
描述符由构建期 javac 校验，要单独验证见 `game-platform/engine/copilot-instructions.md` §十二·六。

---

## 十、与旧压测工程的差异记录（2026-10-27 起不再由用例守）

本模块最初是从另一个压测工具复制出来改的，当时用一条对拍用例把「两份差在哪些文件」变成可执行断言。
2026-10-27 那份对端已移出本仓库，用例按它自己的失效条件**一并删除**（「找不到对端就明确失败并说明怎么处置」）—— 没有对端，差异清单就只剩历史意义，
留着它反而会让读文档的人以为还有一份并行维护的副本。

结论：**本模块现在是唯一的实现**。改动只看本目录的约定，不需要再和谁对齐。
