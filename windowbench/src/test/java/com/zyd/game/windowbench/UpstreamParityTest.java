package com.zyd.game.windowbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * 守住"自有副本与原版之间的差异清单"：两份之间，除了这里登记过的分叉，不得再出现其它差异。
 *
 * <p>
 * <b>定位</b>：本模块的防漂移守卫，只在测试期运行，不参与任何压测，也不影响压测行为。
 *
 * <p>
 * <b>为什么需要它</b>：2026-10-10 定下的处置是"原版保持可用、只修缺陷"（方向 B），
 * 于是两份会各自演进。此时"差异清单"若只是 {@code README.md} 里的一段散文，
 * 改了代码不会有人顺手去改它 —— 清单必然漂移，而漂移的表现是"读文档的人以为两份只差 7 条"。
 * 这条用例把那份清单变成断言：<b>未登记的差异</b>（改了一份忘了另一份）与
 * <b>登记了却已不存在的差异</b>（清单过期）都会失败，并在失败信息里直接指出该动哪一行。
 *
 * <p>
 * <b>前提与失效条件</b>：方向 B 的前提是原版仍在 {@code server/pjc5-windowbench}。
 * 若将来把它归档或删除，这条用例会<b>明确失败</b>并说明该删掉它、同时更新 README ——
 * 不做"找不到就跳过"，因为静默跳过的绿等于没验（见 {@code copilot-instructions.md}）。
 *
 * <p>
 * <b>比对范围</b>：只比 {@code src/}（代码与随代码发布的资源）与 {@code scenarios/}
 * （根目录的场景脚本，原版 3 个、本副本保留 1 个）。以下目录<b>有意不比</b>：
 * <ul>
 * <li>{@code results/} —— 运行留底，两份本就不同（原版 148 个运行目录、本副本为空），
 * 且它按"一次运行一个目录"增长，比对它等于让用例随压测结果抖动；</li>
 * <li>{@code target/} —— 构建产物；</li>
 * <li>{@code loads/}、{@code accounts/}、{@code targets/} —— 可写数据（依赖清单、账号池、模块目标），
 * 会被工具运行改写。其中 {@code loads/required-jars.txt} 与 {@code targets/example-modules.xml}
 * 确实不同（各自指向自己的被测目标），差异登记在 {@code README.md} 而不在这里。</li>
 * </ul>
 *
 * <p>
 * <b>归一化假设</b>（比对前先做这三处替换，否则 130 个文件里有 20 个会被误判为"分叉"）：
 * <ul>
 * <li>{@code com.cokutau.game.pjc5.windowbench} → {@code com.zyd.game.windowbench}：本副本改名；</li>
 * <li>{@code com/cokutau/game/pjc5/windowbench} → {@code com/zyd/game/windowbench}：同上，路径形式
 * （{@code src/main/dist/*} 与 {@code fleet.xml} 里出现，只看文本会以为它们没差异，实际长度差 9 字节/处）；</li>
 * <li>{@code com.cokutau.game.pjc5.misc.actor} → {@code com.zyd.game.actor}：<b>两个不同的模块</b>，
 * 但后者是从前者的 actor 包整体抽出来的同一套代码，5 个文件（{@code BenchDriverEntry} /
 * {@code BenchExecutor} / {@code BenchPlan} / {@code BenchRunner} / {@code discovery.ModuleScanner} /
 * {@code Options}）的差异只是这一处包名，归一化后逐字节相同。</li>
 * </ul>
 *
 * <p>
 * <b>并发约定</b>：只用静态只读状态，无共享可变字段；JUnit 默认单线程执行本类。
 */
public class UpstreamParityTest {

    private static final String UPSTREAM_DIR = "server/pjc5-windowbench";
    private static final String OWN_DIR = "platform/windowbench";

    private static final String UPSTREAM_PACKAGE_SLASHED = "com/cokutau/game/pjc5/windowbench";
    private static final String OWN_PACKAGE_SLASHED = "com/zyd/game/windowbench";

    private static final List<String> COMPARED_ROOTS = Arrays.asList("src", "scenarios");

    private static final List<String> TEXT_SUFFIXES =
            Arrays.asList(".java", ".xml", ".bat", ".sh", ".cmd", ".md", ".properties", ".txt");

    /** 归一化用的三处替换，顺序有意义（先长的、再路径形式、最后 actor 包）。 */
    private static final String[][] RENAMES = {
            {"com.cokutau.game.pjc5.windowbench", "com.zyd.game.windowbench"},
            {UPSTREAM_PACKAGE_SLASHED, OWN_PACKAGE_SLASHED},
            {"com.cokutau.game.pjc5.misc.actor", "com.zyd.game.actor"},
    };

    /** 两份都有、但内容不同（有意分叉）。键是原版侧相对模块根的路径，值是"为什么不同"。 */
    private static final Map<String, String> DIVERGED = new LinkedHashMap<String, String>();

    /** 原版有、本副本没有（有意删除）。 */
    private static final Map<String, String> REMOVED = new LinkedHashMap<String, String>();

    /** 本副本有、原版没有（新增）。 */
    private static final Map<String, String> ADDED = new LinkedHashMap<String, String>();

    static {
        String m = "src/main/java/com/cokutau/game/pjc5/windowbench/";
        String t = "src/test/java/com/cokutau/game/pjc5/windowbench/";
        DIVERGED.put(m + "client/MessageCodec.java",
                "本副本补了带序号帧（msgType=4），原版只有无序号帧");
        DIVERGED.put(m + "load/SyntheticLoad.java",
                "本副本改成无参构造，计划由 SPI 的 prepare(plan) 注入，于是能被 --adapterClass 点名");
        DIVERGED.put(m + "BenchRunner.java",
                "跟着上一条：实例化处去掉 plan 实参");
        DIVERGED.put(m + "CliFailure.java",
                "本副本把 harness 包前缀抽成常量，改名后不能再写死 com.cokutau.");
        DIVERGED.put(m + "discovery/ModuleScanner.java",
                "默认包前缀 com.cokutau.game.pjc5 改成 com.zyd.game");
        DIVERGED.put(m + "ClasspathLauncher.java",
                "用法示例里的业务适配器名换成中性示例（本副本没有 pjc5 业务适配器）");
        DIVERGED.put(m + "ModuleTargets.java",
                "javadoc 示例里的适配器名换成中性示例");
        DIVERGED.put(m + "PlanFactory.java",
                "javadoc 实测示例里的适配器名换成中性示例");
        DIVERGED.put(m + "scenario/Scenario.java",
                "javadoc 示例里的适配器名换成中性示例");
        DIVERGED.put(m + "tools/GenerateAdapterSkeleton.java",
                "生成骨架的默认类名从 SwornTeamLoad 换成中性示例");
        DIVERGED.put(m + "tools/RunSingle.java",
                "javadoc 示例里的适配器名换成中性示例");
        DIVERGED.put(t + "client/MessageCodecTest.java",
                "跟着 client/MessageCodec：补带序号帧的用例");
        DIVERGED.put(t + "CliFailureTest.java",
                "断言里的 harness 包名跟着改");
        DIVERGED.put(t + "HtmlReportTest.java",
                "断言里的负载名换成中性示例");
        DIVERGED.put(t + "PlanFactoryTest.java",
                "断言里的 adapterClass 换成中性示例");
        DIVERGED.put(m + "MetricGlossary.java",
                "本副本多了「自有引擎基准」那组列（OWN_ENGINE_ENTRIES，tools/RunOwnEngineBaseline 用）："
                        + "同名指标在心跳基准与 Actor 窗口基准里含义不同，混进原表会误导读报告的人");
        DIVERGED.put(t + "tools/RunFleetAgainstStub.java",
                "修 locateModuleDir()：原版按字面量 pjc5-windowbench 往上找，在自有副本里会命中"
                        + " server/pjc5-windowbench（原版），把结果写到别的模块去");
        DIVERGED.put(m + "client/PbCodec.java",
                "加了 load(dir, mapping, requiredCmd) 重载：原版把自检 cmd 写死成 0_0，而自有引擎基准"
                        + "用的是自建夹具（cmd=B_1，刻意不覆盖真实 0_0 映射）。两参数版行为不变");
        DIVERGED.put(m + "client/WebSocketTransport.java",
                "补了 wss：Factory.withSslContext(SslContext) + insecureClientContext()，"
                        + "wss:// 没给上下文（或 ws:// 给了上下文）直接失败而不是静默压明文。"
                        + "原版只有明文 ws");
        DIVERGED.put(m + "client/TransportSelector.java",
                "注册了 udp 载体（本副本有 client/UdpTransport，原版没有 UDP 端点可压）："
                        + "可选值列表与错误信息都跟着更新；websocket 分支逐字节不变");
        DIVERGED.put(m + "fleet/FleetConfig.java",
                "加了 TRANSPORT_UDP 常量，并让 targetUri() 对 udp 【不拼 path】——"
                        + "UDP 端点没有路径这个概念，而 fleet.xml 的 path 默认是 /ws，"
                        + "拼上去会让 UdpTransport.open 直接失败（原版只有 websocket，无此问题）");
        DIVERGED.put(m + "fleet/FleetMetrics.java",
                "loginOk 全程持 ReentrantLock：LatencyHistogram 是「玩家各写各的、最后合并」的设计"
                        + "（record 里的 counts[i]++ / total++ 不是原子的），而登录延迟是全舰队"
                        + "唯一「多个玩家线程直接写同一份直方图」的路径。不加锁会丢样本"
                        + "（实测 8 线程 × 2 万次只记下 98 338 / 160 000 条，丢 38%）。"
                        + "原版没有这个修复（它压的是借来的 pjc5 服务端，本轮刻意不动它）");
        DIVERGED.put(t + "fleet/FleetMetricsTest.java",                "加了 concurrentLoginSamplesAreNotLost：把上面那条竞态变成确定性断言"
                        + "（去掉锁 → 样本数对不上；加回锁 → 160000/160000）");
        DIVERGED.put(m + "fleet/ServerWorkspace.java",
                "dbPassword() 改调本副本的 WorkspacePasswordCipher：原实现 PwdCryptHelper 所在的"
                        + "com.cokutau.common:dbconnector 没有声明许可证（还会传递引入 GPL-2.0 的"
                        + "mysql-connector-java），已删除；解密行为逐字节不变");
        DIVERGED.put(m + "fleet/ZoneResolver.java",
                "查库前先 requireDriver：缺 JDBC 驱动时要说「少了一个驱动 jar」，"
                        + "而不是被下面那段 catch 说成「库在别的网段 / 需要 VPN / 密码已轮换」。"
                        + "驱动由使用方自备（MySQL Connector/J 是 GPL-2.0 + FOSS 例外，不随产物分发），"
                        + "所以「忘放驱动」是个常见场景，报错归属必须正确。原版依赖 dbconnector 传递进来的"
                        + "驱动，不会有这个问题");
        DIVERGED.put(m + "BenchExecutor.java",
                "转发前缀从单个 pjc5. 改成数组 {pjc5., com.zyd.game.actor.}：actor 的运行时属性"
                        + "改名后，只认旧前缀会让「命令行传了开关、子进程收不到」——2026-09-29 在"
                        + "writeChildArgFile 上踩过同一个坑，当时现象是查「代码没生效」而不是查转发");

        // 2026-10-26 的协议层迁移：下面 10 个文件的唯一差异就是 import 从借来的
        // com.cokutau.protocol.protobuf_wrapper 换成自有的 com.zyd.game.protobuf.support
        // （那两个 jar 没有许可证、来自私有仓库，已删除）。原版刻意不动 —— 它继续压借来的服务端。
        String protoSwap = "协议层迁移（2026-10-26）：import 从 com.cokutau.protocol.protobuf_wrapper 的"
                + " ProtobufMessage / ProtobufMappingPool 换成自有的 com.zyd.game.protobuf.support。"
                + "逐行差异只有 import，行为不变；原版继续用借来的那套，所以这里必然分叉";
        DIVERGED.put(m + "fleet/VirtualPlayer.java", protoSwap);
        DIVERGED.put(m + "fleet/cmd/SendCommand.java", protoSwap);
        DIVERGED.put(m + "fleet/sworn/SwornShopOps.java", protoSwap);
        DIVERGED.put(m + "fleet/sworn/SwornTeamOps.java", protoSwap);
        DIVERGED.put(t + "client/PbCodecTest.java", protoSwap);
        DIVERGED.put(t + "client/StubGameServer.java", protoSwap);
        DIVERGED.put(t + "client/WebSocketTransportTest.java", protoSwap);
        DIVERGED.put(t + "fleet/BackdoorScriptTest.java", protoSwap);
        DIVERGED.put(t + "fleet/PlayerFleetLoginStormTest.java", protoSwap);
        DIVERGED.put(t + "fleet/cmd/CommandScenarioTest.java", protoSwap);
        DIVERGED.put(m + "tools/RunFleet.java",
                "协议层迁移的收尾（2026-10-26）：javadoc 里列依赖的地方从 protobuf3-wrapper 改成自有的"
                        + " com.zyd.game:proto（那个 jar 已删除）。只动注释，行为不变；"
                        + "原版继续用借来的那套，所以这里必然分叉");

        // 2026-10-26 去掉「借来的产品名」：运行期字符串里写 pjc5-windowbench 会出现在给人看的产物上
        // （report.html 标题、usage 横幅、advise 生成的 XML 注释、错误提示）。
        String ownName = "运行期字符串与注释里的 pjc5-windowbench 改成 windowbench（2026-10-26）："
                + "这些字串会进 report.html / usage / 生成的配置片段，带着别的产品名会让人以为跑的是原版。"
                + "原版刻意不改（它就是那个产品）";
        DIVERGED.put(m + "HtmlReport.java", ownName);
        DIVERGED.put(m + "ModuleAdvisor.java", ownName);
        DIVERGED.put(m + "cli/SingleRunMain.java", ownName);
        DIVERGED.put(m + "cli/ScenarioMain.java", ownName);
        DIVERGED.put(m + "cli/FleetMain.java", ownName);
        DIVERGED.put(m + "client/ProtoAssets.java", ownName);

        String locatorFix = "模块目录定位改成 ModuleLocator（2026-10-26）：原来按字面量 pjc5-windowbench"
                + " 找目录，而本副本的目录叫 windowbench，于是永远退化成「当前目录」——"
                + "从仓库根或 IDE 默认工作目录启动时产物会写到别处（RunFleetAgainstStub 曾写进原版模块）。"
                + "现在按源码标记 src/main/java/com/zyd/game/windowbench 认，与目录名无关";
        DIVERGED.put(m + "tools/RunScenario.java", locatorFix);
        DIVERGED.put(t + "OutputChannelTest.java", locatorFix);

        DIVERGED.put("src/main/assembly/assembly.xml",
                "加了 LICENSE / NOTICE / THIRD-PARTY-LICENSES.md 三份文件的 fileSet（2026-10-26）："
                        + "Apache-2.0 第 4 条要求随分发提供许可证副本，MIT（KCP 移植）要求保留"
                        + "版权与许可声明。原版没有这套文件，所以这里必然分叉");

        DIVERGED.put(t + "fleet/cmd/CrossPlayerScenarioTest.java",
                "落单队长那条用例改成只断言 capacityDegraded()（2026-10-26）：原版断言 isClean()，"
                        + "而 isClean() 还包含「峰值在线 == 配置玩家数」这个压测端采样口径 ——"
                        + "实测在 9 模块全量构建的负载下偶发 peak 2/3（三个玩家其实都连上了），"
                        + "于是这条用例在「单跑绿、全量负载红」之间摇摆。用例要验的性质是"
                        + "「发布 > 取走 不算失败」，与峰值采样无关。原版对着借来的服务端，"
                        + "结论口径不同，刻意不改");

        REMOVED.put(m + "loads/SwornGlobalActorLoad.java",
                "依赖 pjc5-globalcommonserver，本副本不依赖任何 pjc5 模块");
        REMOVED.put(m + "loads/SwornTeamActorLoad.java",
                "依赖 pjc5-mainserver 的结义业务");
        REMOVED.put(m + "loads/SwornUserActorLoad.java",
                "依赖 pjc5-mainserver 的用户业务");
        REMOVED.put("scenarios/sworn-capacity.xml",
                "引用上面被删的 Sworn*ActorLoad，留下就是「照文档跑必失败」");
        REMOVED.put("scenarios/sworn-window-ladder.xml",
                "引用上面被删的 Sworn*ActorLoad");

        ADDED.put("src/main/java/module-info.java",
                "自有模块的 JPMS 描述符（原版经 pjc5 父 pom 解析依赖，模块名不可控）");
        ADDED.put("src/test/java/com/zyd/game/windowbench/UpstreamParityTest.java",
                "本用例自身");
        ADDED.put("src/test/java/com/zyd/game/windowbench/client/EngineWireCompatibilityTest.java",
                "与自有 engine 的线格式兼容用例（原版压的是 pjc5 服务端，没有对应物）");
        ADDED.put("src/test/java/com/zyd/game/windowbench/client/EngineWebSocketRoundTripTest.java",
                "同上，真实 WebSocket 一跳");
        ADDED.put("src/test/java/com/zyd/game/windowbench/load/SyntheticLoadAdapterEntryTest.java",
                "守住 SyntheticLoad 的无参构造可被 --adapterClass 点名");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/RunOwnEngineBaseline.java",
                "自有引擎的端到端基准入口（进程内启动 engine + 落盘留底）；两种负载模式："
                        + "心跳（不过泳道）与 CmdPb 扩展往返（过泳道）。原版压的是 pjc5 服务端，没有对应物");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/OwnEngineLaneProtocol.java",
                "泳道基准用的一份自建 protobuf 夹具（描述符集合 + cmd 映射）：自包含，"
                        + "不依赖 server/pjc5-mainserver 的 generate-sources 产物");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/OwnEngineLaneProtocolTest.java",
                "夹具自检：只解析字节/文本，刻意不往进程级池里加载（否则打挂同 JVM 的其它用例）");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/OwnEngineLaneExtension.java",
                "泳道基准用的 Extension（@ListenCmdPbRequest 回显 value+1），由 extension.yaml 按类名点名；"
                        + "原版没有「过泳道」的基准负载，也没有与自有 engine 扩展点对接的用例");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/OwnEngineClaimProtocol.java",
                "UDP 基准用的「测试登录」夹具（描述符集合 + cmd 映射，cmd=B_2）："
                        + "UDP 会话在引擎侧未认领就什么都不通，而认领凭证必须由可靠通道上的业务登录签发 ——"
                        + "这条请求就是那条通道（2026-10-16，D7）。原版没有自有引擎、也没有 UDP 基准");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/OwnEngineClaimExtension.java",
                "UDP 基准用的「测试登录」Extension（调 ServerContext.completeLogin 并把凭证编成 hex 回包），"
                        + "由 extension.yaml 按类名点名。原版没有与自有 engine 扩展点对接的用例");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/RunOwnEngineBaselineOptionsTest.java",
                "守住 RunOwnEngineBaseline 的 --engine / --port 校验（本副本才有的「外部引擎」模式）");
        ADDED.put("src/test/java/com/zyd/game/windowbench/client/WebSocketTransportTlsTest.java",
                "守住压测端 wss 的两个前提：地址与 TLS 上下文必须一致（不一致直接失败，"
                        + "不静默压明文）、客户端开口第一条记录必须是 TLS ClientHello。"
                        + "原版只有明文 ws，没有对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/client/UdpTransport.java",
                "裸 UDP 载体（一个数据报一条完整帧；一条连接一个本地端口 = 引擎侧一个会话）。"
                        + "原版只压 pjc5 服务端的 WebSocket，没有对应物");
        ADDED.put("src/test/java/com/zyd/game/windowbench/client/UdpTransportTest.java",
                "UDP 载体的端到端用例（真实 engine 的 UdpNettyEngine 端点 + 冒充服务端的裸 socket）："
                        + "往返、帧对齐、一个端口一个会话、大请求/大响应不被截断、地址校验。"
                        + "原版没有 UDP 载体，也没有自有引擎的 UDP 端点可连");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/UdpLossProxy.java",
                "UDP 丢包代理（每个客户端一个专属 socket，保证引擎侧仍是一客户端一会话）："
                        + "把「真实网络会丢包」搬进回环实验 —— 回环上 UDP 与 TCP 几乎一样，"
                        + "UDP 的价值与代价都在丢包上。TCP 不能用应用层丢包模拟（那等于破坏字节流）");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/UdpLossProxyTest.java",
                "丢包代理的三条判据：双向转发 + 对端一一对应、丢包率真的生效、关闭幂等且真的停转。"
                        + "原版没有丢包注入能力");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/OwnEngineBroadcastProtocol.java",
                "帧同步/状态同步的协议夹具（订阅 / 推帧 / 补帧三个 cmd + 两种语义的枚举）。"
                        + "原版没有「服务端按帧率广播」这个负载模型");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/OwnEngineBroadcastExtension.java",
                "广播端（定时器推帧 + 环形缓冲补帧）：这是「服务端权威状态/帧广播」那个角色，"
                        + "串行往返模型里没有它 —— 而 UDP 的真实用途正是它");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/OwnEngineBroadcastProtocolTest.java",
                "广播夹具的纯逻辑用例：三个 cmd 的映射、帧体字段双射（尤其 int64 的 sentAtNanos）、"
                        + "语义解析 fail-loud");
        ADDED.put("src/test/java/com/zyd/game/windowbench/tools/OwnEngineBroadcastTest.java",
                "广播的端到端用例：订阅后按帧率收帧、序号单调、NACK 能从环形缓冲补回旧帧、"
                        + "未认领会话收不到帧。原版没有这个负载模型");
        ADDED.put("src/main/java/com/zyd/game/windowbench/fleet/WorkspacePasswordCipher.java",
                "服务端配置里数据库口令的解密（DES/ECB/PKCS5Padding，JDK javax.crypto）。"
                        + "原版用 dbconnector 的 PwdCryptHelper，那个构件没有声明许可证，"
                        + "且会传递引入 GPL-2.0 的 mysql-connector-java —— 对会被分发的发行包是硬阻断");
        ADDED.put("src/test/java/com/zyd/game/windowbench/fleet/WorkspacePasswordCipherTest.java",
                "锁定与 PwdCryptHelper 的逐字节兼容：固定向量取自删除前的原始实现"
                        + "（往返自证证明不了兼容，密钥抄错时往返照样通过）");
        ADDED.put("src/test/java/com/zyd/game/windowbench/fleet/ZoneResolverDriverTest.java",
                "守住「缺 JDBC 驱动」的报错归属：必须说缺驱动并给出自备办法，"
                        + "不能被 ZoneResolver 里那段 catch 说成网络/密码问题。"
                        + "原版依赖 dbconnector 传递的驱动，不存在这个场景");
        ADDED.put("src/main/java/com/zyd/game/windowbench/ModuleLocator.java",
                "模块目录定位的单一实现（2026-10-26）：按源码标记认模块，不按目录名。"
                        + "原来 4 处各写一份「找 pjc5-windowbench 目录」，在本副本里全部退化成当前目录。"
                        + "原版没有对应物");
        ADDED.put("src/test/java/com/zyd/game/windowbench/PackageDocumentationTest.java",
                "结构守卫（2026-10-26 加）：每个含源码的包都必须有 package-info.java。"
                        + "补文档是一次性的，新增包时忘了写要靠它挡住；原版没有对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/package-info.java",
                "包文档（2026-10-26 补）：定位 / 两条输出通道 / 共享静态状态清单 / 输出目录不可并发复用。"
                        + "原版没有任何 package-info，包职责只存在于 README 与作者记忆里");
        ADDED.put("src/main/java/com/zyd/game/windowbench/cli/package-info.java",
                "包文档：组合根定位、退出码 0/1/2 的语义、留底目录按当前工作目录解析。原版无对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/client/package-info.java",
                "包文档：载体/消息层/编码层三层的分工、主代码零 engine 依赖的理由、IO 线程上不许阻塞。"
                        + "原版无对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/discovery/package-info.java",
                "包文档：为什么只扫描不反射调用、扫的是 classpath 所以 IDE 与命令行结果可能不同。原版无对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/fleet/package-info.java",
                "包文档：虚拟线程与固定线程池两条路径、采集路径无锁、玩家之间不许互相等待。原版无对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/fleet/cmd/package-info.java",
                "包文档：命令树为什么不是扁平步骤表、命令在该玩家线程上执行、Rendezvous 是唯一跨线程等待点。"
                        + "原版无对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/fleet/script/package-info.java",
                "包文档：内置脚本为什么这么薄、脚本实例可能被多玩家共享所以必须无状态。原版无对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/fleet/sworn/package-info.java",
                "包文档：命令号是服务端事实（改前先确认服务端）、队名撞屏蔽词库单字符条目的实测坑。"
                        + "原版无对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/load/package-info.java",
                "包文档：为什么让使用者写适配器而不是反射调业务方法、适配器跑在 fork 出的子进程里"
                        + "（只有 pjc5. 与 com.zyd.game.actor. 前缀的 -D 会被转发）。原版无对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/scenario/package-info.java",
                "包文档：断言失败不中断的理由、禁用 DOCTYPE、执行串行所以不加缓存。原版无对应物");
        ADDED.put("src/main/java/com/zyd/game/windowbench/tools/package-info.java",
                "包文档：IDE 入口只许做参数装配（否则命令行与 IDE 两条路会分叉）、进程内基准需要 test 作用域的"
                        + "日志绑定。原版无对应物");
    }

    private static File repoRoot;
    private static File upstreamModule;
    private static File ownModule;
    private static Set<String> diverged;
    private static Set<String> removed;
    private static Set<String> added;
    private static int identical;
    /** 比对面的文件数（原版侧 {@code src/} + {@code scenarios/}），README 顶部那段引用它。 */
    private static int upstreamFileCount;
    /**
     * 本副本 {@code README.md} 的全文。
     * <p>
     * 在 {@code @BeforeClass} 里读一次：{@link #diffCountsMatchTheDocumentedSummaryInReadme}
     * 的五条断言都从它解析数字（不再各硬编码一份），所以"读失败"必须在<b>建类时</b>就报出来，
     * 而不是等到某条断言里抛 {@code IOException}。
     */
    private static String readmeText;

    @BeforeClass
    public static void compareBothCopies() throws IOException {
        repoRoot = findRepoRoot();
        if (repoRoot == null) {
            fail("找不到仓库根：从 " + System.getProperty("user.dir")
                    + " 向上找不到同时含 " + UPSTREAM_DIR + " 与 " + OWN_DIR + " 的目录。"
                    + "本用例的前提是「原版保留可用」（README 与 copilot-instructions.md 登记的方向 B）；"
                    + "若原版已归档或删除，请删掉本用例并更新 README 的差异清单。");
        }
        upstreamModule = new File(repoRoot, UPSTREAM_DIR);
        ownModule = new File(repoRoot, OWN_DIR);
        readmeText = new String(Files.readAllBytes(new File(ownModule, "README.md").toPath()),
                StandardCharsets.UTF_8);

        List<String> upstreamFiles = new ArrayList<String>();
        for (String root : COMPARED_ROOTS) {
            collect(upstreamModule, new File(upstreamModule, root), upstreamFiles);
        }
        upstreamFileCount = upstreamFiles.size();
        List<String> ownFiles = new ArrayList<String>();
        for (String root : COMPARED_ROOTS) {
            collect(ownModule, new File(ownModule, root), ownFiles);
        }

        diverged = new TreeSet<String>();
        removed = new TreeSet<String>();
        identical = 0;
        Set<String> mapped = new LinkedHashSet<String>();
        for (String relative : upstreamFiles) {
            String counterpart = mapToOwn(relative);
            mapped.add(counterpart);
            File own = new File(ownModule, counterpart);
            if (!own.isFile()) {
                removed.add(relative);
            } else if (sameContent(new File(upstreamModule, relative), own)) {
                identical++;
            } else {
                diverged.add(relative);
            }
        }

        added = new TreeSet<String>();
        for (String relative : ownFiles) {
            if (!mapped.contains(relative)) {
                added.add(relative);
            }
        }
    }

    @Test
    public void contentDifferencesAreExactlyTheDeclaredOnes() {
        assertSameSet("两份内容不同的文件", DIVERGED, diverged,
                "判据：改一份就得同时想另一份。若是有意分叉，把该文件加进 DIVERGED 并写清理由；"
                        + "若是漏改，把两边对齐后这一条会自己消失。");
    }

    @Test
    public void removedUpstreamFilesAreExactlyTheDeclaredOnes() {
        assertSameSet("原版有、本副本缺的文件", REMOVED, removed,
                "判据：本副本不该再丢掉原版的功能。若是有意删除，加进 REMOVED 并写清理由"
                        + "（例如「它依赖会被移除的 pjc5 模块」）。");
    }

    @Test
    public void addedFilesAreExactlyTheDeclaredOnes() {
        assertSameSet("本副本新增的文件", ADDED, added,
                "判据：新增要留痕，否则下一个人不知道两份为什么不一样。"
                        + "若是有意新增，加进 ADDED 并写清它解决什么问题。");
    }

    /**
     * 差异条数的<b>汇总数字</b>也必须与实测一致 —— 数字<b>从 {@code README.md} 顶部那段解析</b>，
     * 不在本用例里再硬编码一份。
     *
     * <p>
     * <b>为什么需要它（2026-10-13 实测发现）</b>：上面三条用例只保证"清单与实测集合一致"，
     * 而 README 顶部那段写的是<b>数字</b>（比对面文件数、逐字节相同、有意分叉、有意删除、新增）。
     * 那些数字是散文，改了代码不会有人顺手去改它 —— 实测当时已经过期：
     * README 写 {@code 113/15/5/5}，实测是 {@code 110/18/5/9}
     * （2026-10-12 的泳道基准与 MetricGlossary/PbCodec/RunFleetAgainstStub 三处分叉没回写）。
     * <b>数字写错比没写更坏</b>：读的人会以为两份只差 15 个文件，于是漏掉真正要看的那几处。
     *
     * <p>
     * <b>2026-10-27 改：从"两处硬编码"改成"只信 README"</b>。原来这 5 个期望值在本用例里
     * 又抄了一遍，于是新增一处分叉要改三处（{@code DIVERGED} + README 数字 + 本用例期望值），
     * 其中后两处是同一组数字 —— 典型的结构性重复。现在只改 {@code DIVERGED} 与 README 两处，
     * 本用例负责"把 README 的话与实测对上"。
     * <p>
     * <b>代价（写清楚，免得下次误以为是漏改）</b>：README 那段<b>格式被改坏</b>时，
     * 本条会以"解析不到"失败，而不是"数字不符"。所以失败信息分两种，见下面两个断言。
     *
     * @see #readmeNumber(String, String) 解析口径（正则只认 README 顶部那一段的固定措辞）
     */
    @Test
    public void diffCountsMatchTheDocumentedSummaryInReadme() {
        assertEquals("README 顶部写的「比对面文件数」与实测不符（改动差异后要同步 README 那一段）",
                readmeNumber("比对面文件数", "共 **<N>** 个文件"), upstreamFileCount);
        assertEquals("README 顶部写的「归一化后逐字节相同」与实测不符",
                readmeNumber("逐字节相同", "**<N> 个归一化后逐字节相同**"), identical);
        assertEquals("README 顶部写的「有意分叉」与实测不符",
                readmeNumber("有意分叉", "**<N> 个有意分叉**"), diverged.size());
        assertEquals("README 顶部写的「有意删除」与实测不符",
                readmeNumber("有意删除", "**<N> 个有意删除**"), removed.size());
        assertEquals("README 顶部写的「本副本新增」与实测不符",
                readmeNumber("本副本新增", "**<N> 个本副本新增**"), added.size());
    }

    /**
     * 从 {@code README.md} 顶部那段解析一个数字。
     * <p>
     * <b>为什么是"解析"而不是"再硬编码一份"</b>：见 {@link #diffCountsMatchTheDocumentedSummaryInReadme}
     * 的 javadoc —— 同一组数字写两遍，新增一处分叉就要改三处，而其中两处必然一起漂。
     * <p>
     * <b>失败信息为什么带上"期望的措辞"</b>：README 那段是人写的散文，改写措辞是正常的事；
     * 解析不到时必须让人一眼看出"是我把格式改了"还是"数字错了"，否则会去查一个不存在的差异。
     *
     * @param what       数字的含义（只用于失败信息）
     * @param expectedShape 该数字在 README 里的固定措辞，{@code <N>} 代表数字位置
     * @return README 里写的数字
     */
    private static int readmeNumber(String what, String expectedShape) {
        String regex;
        if ("共 **<N>** 个文件".equals(expectedShape)) {
            regex = "共 \\*\\*([0-9]+)\\*\\* 个文件";
        } else if ("**<N> 个归一化后逐字节相同**".equals(expectedShape)) {
            regex = "\\*\\*([0-9]+) 个归一化后逐字节相同\\*\\*";
        } else if ("**<N> 个有意分叉**".equals(expectedShape)) {
            regex = "\\*\\*([0-9]+) 个有意分叉\\*\\*";
        } else if ("**<N> 个有意删除**".equals(expectedShape)) {
            regex = "\\*\\*([0-9]+) 个有意删除\\*\\*";
        } else if ("**<N> 个本副本新增**".equals(expectedShape)) {
            regex = "\\*\\*([0-9]+) 个本副本新增\\*\\*";
        } else {
            throw new IllegalArgumentException("未登记的 README 数字措辞：" + expectedShape);
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(regex).matcher(readmeText);
        if (!matcher.find()) {
            throw new AssertionError("README 顶部解析不到「" + what + "」这个数字："
                    + "期望的措辞是 " + expectedShape + "。"
                    + "要么那段被改写了（那就同步改本用例的解析口径），要么数字整段被删了。");
        }
        return Integer.parseInt(matcher.group(1));
    }

    @Test
    public void mostFilesAreStillByteIdentical() {
        // 这条不是清单的一部分，而是防止清单被滥用的下限：若有人把大批文件都声明成「有意分叉」，
        // 上面几条会全绿而守卫已失效。当前实测 133 个文件里 84 个归一化后逐字节相同
        // （2026-10-26：协议层迁移 11 个文件只差 import/注释，去掉借来的产品名 6 个、
        // 模块定位统一 2 个 —— 逐字节相同数从 103 降到 84，每一条都在 DIVERGED 里写了理由）。
        // 下限设 80 而不是 100：下限的作用是挡住「一次性把 30 个文件声明成分叉」，
        // 而不是要求「大多数文件必须相同」；真实的分叉逐条审查靠上面三条集合断言。
        if (identical < 80) {
            fail("归一化后逐字节相同的文件只有 " + identical + " 个（预期 80 个以上）。"
                    + "要么原版被大改而本副本没跟，要么 DIVERGED 被滥用了 —— 先看上面三条的清单是不是在膨胀。");
        }
    }

    private static void assertSameSet(String what, Map<String, String> declared, Set<String> actual,
            String howToFix) {
        Set<String> expected = new TreeSet<String>(declared.keySet());
        Set<String> unexpected = new TreeSet<String>(actual);
        unexpected.removeAll(expected);
        Set<String> stale = new TreeSet<String>(expected);
        stale.removeAll(actual);
        if (unexpected.isEmpty() && stale.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(what).append(" 与登记不符：");
        for (String path : unexpected) {
            sb.append(System.lineSeparator()).append("  [未登记] ").append(path);
        }
        for (String path : stale) {
            sb.append(System.lineSeparator()).append("  [已登记但不存在] ").append(path)
                    .append("  —— 原登记理由：").append(declared.get(path));
        }
        sb.append(System.lineSeparator()).append(howToFix);
        fail(sb.toString());
    }

    /** 从 {@code user.dir} 向上找同时含两份副本的仓库根；找不到返回 {@code null}。 */
    private static File findRepoRoot() {
        File dir = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (dir != null) {
            if (new File(dir, UPSTREAM_DIR).isDirectory() && new File(dir, OWN_DIR).isDirectory()) {
                return dir;
            }
            dir = dir.getParentFile();
        }
        return null;
    }

    /** 收集 {@code dir} 下的全部文件，路径相对 {@code moduleRoot}、以 {@code /} 分隔；{@code dir} 不存在则什么都不收。 */
    private static void collect(File moduleRoot, File dir, List<String> out) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        Arrays.sort(children);
        for (File child : children) {
            if (child.isDirectory()) {
                collect(moduleRoot, child, out);
            } else if (child.isFile()) {
                out.add(relative(moduleRoot, child));
            }
        }
    }

    private static String relative(File moduleRoot, File file) {
        String root = moduleRoot.getAbsolutePath();
        String full = file.getAbsolutePath();
        return full.substring(root.length() + 1).replace(File.separatorChar, '/');
    }

    private static String mapToOwn(String upstreamRelative) {
        return upstreamRelative.replace(UPSTREAM_PACKAGE_SLASHED, OWN_PACKAGE_SLASHED);
    }

    /**
     * 文本文件按归一化后的文本比，其余按字节比。
     * 文本按 UTF-8 显式解码，避免"跟随平台编码"导致同一份文件在不同机器上比对结果不同。
     */
    private static boolean sameContent(File upstream, File own) throws IOException {
        byte[] left = Files.readAllBytes(upstream.toPath());
        byte[] right = Files.readAllBytes(own.toPath());
        if (!isText(upstream)) {
            return Arrays.equals(left, right);
        }
        return normalize(new String(left, StandardCharsets.UTF_8))
                .equals(normalize(new String(right, StandardCharsets.UTF_8)));
    }

    private static boolean isText(File file) {
        String name = file.getName().toLowerCase();
        for (String suffix : TEXT_SUFFIXES) {
            if (name.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String text) {
        String result = text;
        for (String[] rename : RENAMES) {
            result = result.replace(rename[0], rename[1]);
        }
        return result;
    }
}
