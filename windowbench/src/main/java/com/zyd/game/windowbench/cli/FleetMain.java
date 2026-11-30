package com.zyd.game.windowbench.cli;

import com.zyd.game.windowbench.BenchLog;
import com.zyd.game.windowbench.CliFailure;
import com.zyd.game.windowbench.ConsoleEncoding;
import com.zyd.game.windowbench.Options;
import com.zyd.game.windowbench.Report;
import com.zyd.game.windowbench.RunRecorder;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.ProtoAssets;
import com.zyd.game.windowbench.fleet.AccountPool;
import com.zyd.game.windowbench.fleet.CapacityReport;
import com.zyd.game.windowbench.fleet.FleetConfig;
import com.zyd.game.windowbench.fleet.FleetRun;
import com.zyd.game.windowbench.fleet.PlayerFleet;
import com.zyd.game.windowbench.fleet.PlayerScript;
import com.zyd.game.windowbench.fleet.Scripts;
import com.zyd.game.windowbench.fleet.ServerWorkspace;
import com.zyd.game.windowbench.fleet.ZoneResolver;
import com.zyd.game.windowbench.fleet.cmd.CommandRegistry;
import com.zyd.game.windowbench.fleet.cmd.CommandScenario;
import com.zyd.game.windowbench.fleet.cmd.PlayerScriptXml;
import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import com.zyd.game.windowbench.fleet.sworn.AccountQualifier;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * <b>舰队压测</b>的命令行入口：连真实（或替身）游戏服，压 N 个虚拟玩家。
 * <p>
 * 这是压测工程的"第三套模式"，与另外两套分工明确：
 * <table border="1">
 *   <caption>三套模式</caption>
 *   <tr><th>模式</th><th>入口</th><th>回答的问题</th></tr>
 *   <tr><td>单次命令</td><td>{@link SingleRunMain}</td>
 *       <td>进程内 Actor 框架在某个窗口下的吞吐/延迟（模块级）</td></tr>
 *   <tr><td>场景编排</td><td>{@link ScenarioMain}</td>
 *       <td>把多个窗口测试按顺序串起来，带断言（模块级、可回归）</td></tr>
 *   <tr><td><b>舰队压测</b></td><td>本类</td>
 *       <td><b>整服能承载多少玩家</b>（端到端：连游戏服、登录、跑业务脚本）</td></tr>
 * </table>
 * 前两套不与游戏服通信，本类必须通信。所以它们的结果不能互相替代，
 * 但放在一起看才能回答"要调多少窗口才能撑住这个玩家数"。
 *
 * <h2>命令行参数（全部可选，默认取 fleet.xml）</h2>
 * <pre>
 * --config=&lt;file&gt;      配置文件（默认 classpath 上的 windowbench/fleet.xml）
 * --host= --port= --path=    覆盖目标地址
 * --players=&lt;n&gt;      虚拟玩家数
 * --script=&lt;name&gt;    玩家脚本（idle / sworn-info / sworn-read）
 * --scenario=&lt;file&gt;  用 XML 编排玩家行为（不写代码即可排列组合原语；见下）
 * --duration=&lt;sec&gt;   稳态时长
 * --iterations=&lt;n&gt;   每玩家轮数（&gt;0 时优先于时长）
 * --stagger=&lt;ms&gt;     登录错峰间隔（0 = 登录风暴）
 * --rampUp=&lt;sec&gt;     爬坡段时长：稳态窗口从它结束起算（默认 auto = 错峰 × 玩家数；0 = 不分段）
 * --maxConcurrentLogins=&lt;n&gt;  登录在途数上限（0 = 不限，默认 8）
 * --loginRetryCooldownMs=&lt;ms&gt;  登录失败后重试同一账号前的最小间隔（默认 5000，防自我顶号）
 * --accountPool=&lt;file&gt;  账号池文件（开了就固定号复用；不设 = 每轮新建账号名）
 * --accountCooldownMs=&lt;ms&gt;  池内账号归还后多久才可再次发放（默认 30000）
 * --provision=&lt;n&gt;  只把账号池补到 N 个号然后退出（不压测）
 * --qualify=&lt;n&gt;    只把账号池前 N 个号养成到"结义前提已生效"然后退出（不压测）
 * --think=&lt;ms&gt;       脚本轮之间的间隔
 * --burst=&lt;n&gt;       每轮末尾连续补发 n 条轻读（提请求密度；只压读模型，不进 Actor 模块）
 * --threads=&lt;n&gt;      平台线程数（0 = 虚拟线程）
 * --zone=&lt;id&gt;        服编号（写 {@code auto} 则查库自动解析，见下）
 * --account=&lt;prefix&gt;  账号前缀
 * --results=&lt;dir&gt;    结果留底目录
 * --list-scripts     列出可用脚本后退出
 * --list-commands    列出可用的编排原语（写 --scenario 的 XML 时用）后退出
 * --list-zones       列出 resource 库里全部 zone（标出哪个挂在本机）后退出
 * --dry-run          只校验配置并打印计划，不连服务器
 * --sweep=30,120,480 逐档位扫描玩家数，自动给出实测承载边界与建议承载量
 * </pre>
 *
 * <h2>{@code auto}：不再手工抄 host/port/zoneId</h2>
 * {@code --host=auto} / {@code --port=auto} 从 {@code msWorkspaceConfig.xml} 读，
 * {@code --zone=auto} 用该 {@code host:port} 反查 resource 库的 {@code ZoneConfig}。
 * 为什么要这么做：手工填错 zoneId 的表现是"连上了、握手成功、然后登录被业务拒绝"，
 * 与"服务端撑不住"看起来一模一样（第一次压本机服时填了 1001，实际是 18/19，
 * 表现为 2 个玩家 4 次登录全失败）。显式写死的值永远优先，所以连替身服务器不受影响。
 *
 * <h2>压测机与游戏服分离（独立压测机）</h2>
 * 压测端<b>不需要</b>和游戏服在同一台机器上。反过来讲，两者同机时压测端自己的开销
 * （虚拟线程调度、Netty 事件循环）会和游戏服抢 CPU，100 玩家档实测就是被这个压垮的 ——
 * 所以要测"服务端能承载多少"，压测机应当独立。
 * <p>
 * 做法：<b>全部写显式值</b>，不用 {@code auto} —— {@code auto} 需要读游戏服那台机器上的
 * {@code msWorkspaceConfig.xml}，在别的机器上没有这个文件（也不该有）。
 * <pre>
 *   --host=127.0.0.1 --port=60201 --zone=18
 * </pre>
 * 三个都写显式值时，{@code resolveTarget} 直接短路、<b>不碰任何本地配置文件</b>。
 * 另外压测端要能读到 proto 产物（{@code proto_desc_set}），
 * 走发行包（{@code mvn package} 产出的 {@code windowbench-*-dist/}）时它随包发出，
 * 工具按自己所在位置反推，不需要手工配 classpath。
 *
 * <h2>{@code --scenario}：不写代码就编排玩家行为</h2>
 * 内置脚本（{@code sworn-read} 等）覆盖的是"已经定型的几种负载"。想压一个新路径
 * （改一条命令的参数、换顺序、加一串轻读、多等一会儿）时，改代码 → 重新编译 → 重新跑
 * 这条链太慢，而且每改一次都多一份"和上一版怎么比"的麻烦。
 * <p>
 * {@code --scenario=<file.xml>} 用 XML 把<b>原语</b>排起来，不需要改任何 Java：
 * <pre>
 *   --scenario=src/main/resources/windowbench/scenarios/sworn-read.xml
 * </pre>
 * 可用原语与属性用 {@code --list-commands} 看（那份清单来自注册表本身，不会与实现漂移）。
 * 加载期就会校验：不认识的元素名、写错的属性名、缺 {@code <steady>} 段，都会在
 * "还没连服务端"时直接报错并列出可用项 —— 编排写错的代价应该是几秒钟，不是一整轮压测。
 * <p>
 * 两条口径提醒：
 * <ul>
 *   <li>{@code --scenario} 只决定"玩家干什么"，玩家数/时长/错峰等仍由其它选项控制；</li>
 *   <li>{@code --script} 与 {@code --scenario} 同时给时，<b>显式 {@code --script} 优先</b>
 *       （编排照样会被加载并注册，只是这一轮不用它）。</li>
 * </ul>
 */
public final class FleetMain {

    private static final DateTimeFormatter RUN_TAG = DateTimeFormatter.ofPattern("MMddHHmmss", Locale.ROOT);

    /**
     * 目标解析结果：这次压的是哪个服。
     * <p>
     * 单独包一层是为了让"用了哪条匹配规则"能一路传到报告里 ——
     * 匹配规则不同（完整 host:port / 只比主机名 / 本机网卡兜底），可信度不同，
     * 结论里必须能看出来。
     */
    private record Resolution(ZoneResolver.Zone zone, ZoneResolver.Resolution raw) {

        static Resolution none() {
            return new Resolution(null, null);
        }

        String description() {
            if (raw == null) {
                return "(显式指定，未做库解析)";
            }
            return "匹配规则=" + raw.rule()
                    + "；候选=" + raw.zones().size()
                    + (zone == null ? "" : "；选用 zone " + zone.zoneId() + " (" + zone.name() + ")"
                    + "，在线上限=" + zone.maxOnlineCount());
        }
    }

    private FleetMain() {
    }

    public static void main(String[] args) {
        // 与其它入口一致：先把控制台流统一成 UTF-8（IDE 里点 RunFleet 时也要走这条路）。
        ConsoleEncoding.apply();
        BenchLog.init();
        try {
            run(args);
        } catch (Exception e) {
            // 过去这里直接 throws：异常会以原始堆栈形式冒出来，与另外两个入口的报错风格不一致。
            CliFailure.reportAndExit("fleet", e);
        }
    }

    private static void run(String[] args) throws Exception {
        Map<String, String> options = Options.parse(args);

        // 先装内置脚本，再做任何别的事：注册表是"脚本名 → 实现"的唯一来源，
        // 而配置校验（FleetConfig.validate）与 --list-scripts 都依赖它已装好。
        // 忘了这一步的表现是"script 不存在: 'idle'，可用: （空）"。
        BuiltinScripts.install();

        if (options.containsKey("list-scripts")) {
            Report.line("可用玩家脚本：");
            Scripts.catalog().forEach((name, description) -> Report.stream().printf("  %-14s %s%n", name, description));
            return;
        }

        if (options.containsKey("list-commands")) {
            Report.line("可用编排原语（写 --scenario 的 XML 时，标签名就是左边的名字）：");
            CommandRegistry.builtin().catalog()
                    .forEach((name, summary) -> Report.stream().printf("  %-18s %s%n", name, summary));
            return;
        }

        FleetConfig config = loadConfig(options);
        // --scenario 必须在 applyOverrides <b>之前</b>：它把 config.script 指到场景名上，
        // 而显式 --script 应当能覆盖它（见 applyOverrides 里对 script 的处理）。
        registerScenario(config, options);
        applyOverrides(config, options);

        // --provision：只补号不压测。放在所有解析之后，因为账号名要按 config 的前缀来，
        // 而 --dry-run / 真跑都还轮不到它（它是"准备阶段"的命令，不是一次测量）。
        if (options.containsKey("provision")) {
            provisionAccounts(config, Options.intOf(options, "provision", 0));
            return;
        }

        if (options.containsKey("list-zones")) {
            listZones(config);
            return;
        }

        // 自动解析 host/port/zoneId。必须在打印计划之前做，否则计划里会带上 "auto"。
        Resolution resolution = resolveTarget(config, options);

        // --qualify：只把账号养成到"结义前提已生效"，不压测。
        // 必须放在 resolveTarget <b>之后</b>：它要真的连上服务端，而 host/port/zoneId 默认是
        // "auto" —— 放在解析之前会拿着 "auto"/0 去连，现象是连接失败或登录被拒，
        // 而看起来像"账号养成工具本身坏了"。
        if (options.containsKey("qualify")) {
            qualifyAccounts(config, Options.intOf(options, "qualify", 0));
            return;
        }

        // 扫描档位也必须在打印计划之前解析：给了 --sweep 时，"这一轮压多少玩家"的答案
        // 是档位列表，而不是配置默认值（见 describePlan 的说明）。
        int[] sweep = sweepPlayers(options);

        // 先把"要压什么"打出来：这是压测报告能不能被信任的前提 ——
        // 参数写错却跑出一份漂亮数字，比跑失败危险得多。
        String plan = describePlan(config, resolution, sweep);
        Report.line(plan);
        Report.blank();
        if (options.containsKey("dry-run")) {
            Report.line("--dry-run：仅校验配置，不建立任何连接。");
            return;
        }

        PbCodec codec = PbCodec.load();
        Report.line("proto 描述符 : " + codec.descriptorSetDir());
        Report.line("proto 映射   : " + codec.mappingPath());
        Report.blank();

        String runTag = options.getOrDefault("run-tag", LocalDateTime.now().format(RUN_TAG));
        List<String> banner = List.of(
                "模式        : fleet（端到端，连游戏服）",
                "脚本        : " + config.script(),
                "目标        : " + config.targetUri(),
                playersLine(sweep, config.players()),
                "zoneId      : " + config.zoneId()
                        + (resolution.zone() == null ? "" : " (" + resolution.zone().name() + ")"),
                "proto 描述符: " + codec.descriptorSetDir());

        try (RunRecorder recorder = RunRecorder.start(
                sweep.length > 0 ? "fleet-sweep" : "fleet", config.resultsDirectory(), args, banner)) {

            writeResolution(recorder, config, resolution);
            // 计划也进 HTML：报告脱离"压的是什么"就没法解释，而 report.txt 里的这段在 HTML 里看不到。
            recorder.recordText("舰队压测计划", plan);
            if (sweep.length > 0) {
                runSweep(config, codec, recorder, sweep, runTag, resolution);
            } else {
                runOnce(config, codec, recorder, runTag, resolution);
            }
            Report.line("留底目录     : " + recorder.directory().toAbsolutePath());
        }
    }

    /**
     * 解析 host:port 与 zoneId。
     * <p>
     * 这是"不再靠手工抄数字"的落点。顺序：
     * <ol>
     *   <li>{@code host="auto"} / {@code port="auto"} → 读 {@code msWorkspaceConfig.xml} 的
     *       {@code Host} + {@code TCPSeverPort}；</li>
     *   <li>{@code zoneId="auto"} → 用上面得到的 {@code host:port} 查 resource 库的
     *       {@code ZoneConfig.HostPort4MainServer}。</li>
     * </ol>
     * 显式写死的值永远优先 —— 连替身服务器/连别的环境时不受影响。
     */
    private static Resolution resolveTarget(FleetConfig config, Map<String, String> options) {
        boolean needHost = config.isHostAuto() || config.isPortAuto();
        boolean needZone = config.isZoneIdAuto();
        if (!needHost && !needZone) {
            return Resolution.none();
        }

        ServerWorkspace workspace;
        try {
            workspace = ServerWorkspace.loadDefault();
        } catch (IllegalStateException e) {
            throw new IllegalStateException("需要从 msWorkspaceConfig.xml 推导 "
                    + (needHost ? "host/port " : "") + (needZone ? "zoneId " : "")
                    + "，但读不到它。\n  " + e.getMessage()
                    + "\n  或者直接显式给出 --host= --port= --zone= 跳过自动解析。", e);
        }

        if (needHost) {
            config.withTarget(workspace.host(), workspace.port(), config.path());
            Report.line("host/port 取自 " + workspace.file() + " → " + workspace.hostPort());
        }

        if (!needZone) {
            return Resolution.none();
        }

        ZoneResolver.Resolution resolution = ZoneResolver.resolve(workspace, config.host() + ":" + config.port());
        if (!resolution.found()) {
            throw new IllegalStateException("zoneId=\"auto\"，但 resource 库里没有 zone 挂在 "
                    + config.host() + ":" + config.port() + " 上。\n" + resolution.describe()
                    + "  对策：确认 msWorkspaceConfig.xml 里的 Host/TCPSeverPort 与数据库一致，"
                    + "或用 --zone=<id> 显式指定（--list-zones 可以列出全部 zone）。");
        }
        ZoneResolver.Zone zone = resolution.preferred();
        config.withZoneId(zone.zoneId());
        return new Resolution(zone, resolution);
    }

    /**
     * {@code --list-zones}：列出 resource 库里全部 zone，标出哪个挂在本机。
     * <p>
     * 排查"到底该填哪个 zoneId"时最省事的一条命令。
     */
    private static void listZones(FleetConfig config) {
        ServerWorkspace workspace = ServerWorkspace.loadDefault();
        String localHostPort = workspace.hostPort();
        Report.line("resource 库 : " + workspace.dbHost() + ":" + workspace.dbPort()
                + "/" + workspace.dbName() + " 用户 " + workspace.dbUser());
        Report.line("配置文件    : " + workspace.file());
        Report.line("本进程地址  : " + localHostPort + "（来自配置的 Host + TCPSeverPort）");

        // 两个地址必须分开算：ZoneConfig 里记的是游戏服进程的网卡地址
        // （127.0.0.1:60201），而 fleet 配置里写的常常是回环地址（127.0.0.1:60201）——
        // 它们是同一个监听（netstat 可见 0.0.0.0:60201），但字符串不相等。
        // 直接比字符串的话一个 zone 都标不出来，这个"← 本机"标记就等于没有（第一版就是这样）。
        String targetHostPort = targetHostPortOf(config, localHostPort);
        Report.line("压测目标    : " + targetHostPort
                + (targetHostPort.equals(localHostPort) ? "（与本进程地址相同）" : ""));
        Report.blank();

        java.util.List<ZoneResolver.Zone> all = ZoneResolver.findAll(workspace);
        Report.stream().printf("%-8s %-16s %-12s %-10s %-8s %s%n",
                "ZoneId", "Name", "外显编号", "启用", "在线上限", "挂载地址");
        for (ZoneResolver.Zone zone : all) {
            String mounted = zone.hostPort4MainServer();
            String mark = "";
            if (mounted != null && !mounted.isBlank()) {
                if (mounted.contains(targetHostPort)) {
                    mark = targetHostPort.equals(localHostPort) ? "   ← 本次目标（本机）" : "   ← 本次压测目标";
                } else if (mounted.contains(localHostPort)) {
                    mark = "   ← 本机（非本次目标）";
                }
            }
            Report.stream().printf("%-8d %-16s %-12d %-10s %-8d %s%s%n",
                    zone.zoneId(), zone.name(), zone.zoneDisplayId(),
                    zone.using() ? "是" : "否", zone.maxOnlineCount(), mounted, mark);
        }
        Report.blank();
        Report.line("提示：同一个 host:port 可以挂多个 zone（本机就是），压哪个用 --zone=<id> 指定；");
        Report.line("      让配置自己算（--zone=auto / host=auto / port=auto）见 fleet.xml 的注释。");
    }

    /**
     * 本次压测会连到哪个 {@code host:port}。
     * <p>
     * 不能直接取 {@code config.host():config.port()}：默认配置可能是回环地址，也可能是 {@code auto}
     * （此时 port 为 0）。这两种写法指向的都是"本机这个游戏服进程"，所以要拿
     * {@code msWorkspaceConfig.xml} 里的网卡地址来还原成 ZoneConfig 里记的那个形式。
     */
    private static String targetHostPortOf(FleetConfig config, String localHostPort) {
        int colon = localHostPort.lastIndexOf(':');
        String localHost = colon < 0 ? localHostPort : localHostPort.substring(0, colon);
        int localPort = colon < 0 ? 0 : Integer.parseInt(localHostPort.substring(colon + 1));
        boolean localTarget = config.isHostAuto() || config.isPortAuto()
                || config.port() <= 0 || isLoopbackHost(config.host());
        if (!localTarget) {
            return config.host() + ":" + config.port();
        }
        return localHost + ":" + (config.port() > 0 ? config.port() : localPort);
    }

    /**
     * 是否是"指向本机"的地址。{@code 0.0.0.0} 也算：绑定它的服务在本机所有网卡上都能连到。
     */
    private static boolean isLoopbackHost(String host) {
        String normalized = host == null ? "" : host.trim().toLowerCase(Locale.ROOT);
        return normalized.equals("127.0.0.1") || normalized.equals("localhost")
                || normalized.equals("::1") || normalized.equals("[::1]")
                || normalized.equals("0.0.0.0") || normalized.isEmpty();
    }

    /**
     * 把"我连的是谁、压的是哪个服"写进留底。
     * <p>
     * 这几行是与数字同等重要的信息：脱离它，报告里的"480 个玩家"属于哪个服都说不清。
     */
    private static void writeResolution(RunRecorder recorder, FleetConfig config, Resolution resolution) {
        java.util.Map<String, String> extra = new java.util.LinkedHashMap<>();
        extra.put("target", config.targetUri());
        extra.put("zoneId", String.valueOf(config.zoneId()));
        if (resolution.zone() != null) {
            extra.put("zoneName", resolution.zone().name());
            extra.put("zoneMaxOnlineCount", String.valueOf(resolution.zone().maxOnlineCount()));
        }
        recorder.recordStep("target", resolution.zone() == null ? "(显式指定)" : resolution.zone().name(),
                resolution.description(), extra);
    }

    /**
     * 解析 {@code --sweep=30,120,480}。
     *
     * @return 玩家数档位；没有该选项时返回空数组
     */
    private static int[] sweepPlayers(Map<String, String> options) {
        String raw = options.get("sweep");
        if (raw == null || raw.isBlank()) {
            return new int[0];
        }
        String[] parts = raw.split(",");
        int[] values = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                values[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--sweep 里应该是逗号分隔的玩家数，例如 --sweep=30,120,480；"
                        + "无法解析: '" + parts[i] + "'");
            }
        }
        return values;
    }

    /**
     * 单档位：一次压测 + 一份结论。
     */
    private static void runOnce(FleetConfig config, PbCodec codec, RunRecorder recorder, String runTag,
                                Resolution resolution) throws Exception {
        recorder.recordStep("phase", "舰队压测开始", config.targetUri(), planExtra(config));

        FleetRun run;
        try (PlayerFleet fleet = new PlayerFleet(config, codec, scriptOf(config))) {
            run = fleet.run(runTag);
        }

        Report.block(run.render());
        recorder.recordText("单档位详细结果（" + run.playersRequested() + " 个玩家）", run.render());
        recorder.recordRow("fleet", FleetRun.historyHeader(), run.historyLine());
        recorder.recordStep("result", run.verdictCode(),
                "峰值在线 " + run.peakConnectedPlayers() + "/" + run.playersRequested()
                        + "，吞吐 " + String.format(Locale.ROOT, "%.1f", run.throughput()) + " 请求/秒"
                        + (run.isClean() ? "" : "；退化原因 " + run.degradationSummary()),
                planExtra(config));
        recorder.writeConclusion(singleConclusion(run, resolution), preconditions(run));
    }

    /**
     * 逐档位扫描：这是"算出承载量"的标准做法。
     * <p>
     * 为什么要扫描而不是压一个很大的数字：单个数字只能告诉你"这个数撑不住"，
     * 撑不住的地方在哪完全不知道。逐档位能看出<b>退化是从哪一档开始的</b>，
     * 而"第一次退化"的前一档才是承载量。另外每一档都要<b>用不同的账号前缀</b>，
     * 否则上一档的会话还没释放，下一档会撞上"账号已在线"。
     */
    private static void runSweep(FleetConfig baseConfig, PbCodec codec, RunRecorder recorder,
                                 int[] players, String runTag, Resolution resolution) throws Exception {
        Report.line("逐档位扫描：" + java.util.Arrays.toString(players)
                + "（共 " + players.length + " 档）");
        Report.blank();

        List<FleetRun> runs = new ArrayList<>();
        for (int index = 0; index < players.length; index++) {
            int count = players[index];
            FleetConfig config = baseConfig.copy().withPlayers(count);
            if (!baseConfig.usesAccountPool()) {
                // 不用池时每档换账号前缀：否则上一档的会话还没释放，下一档会撞"账号已在线"。
                config.withAccountPrefix(baseConfig.accountPrefix() + "s" + index);
            }
            // 用池时<b>不能</b>换前缀 —— 池里的号是固定身份，换前缀就等于每档造一批新号，
            // 又回到登录风暴的老路；防重号由池自己保证（同号不并发发放 + 归还后过冷却期）。
            Report.line("──────── 档位 " + (index + 1) + "/" + players.length
                    + "： " + count + " 个玩家 ────────");
            recorder.recordStep("run-start", "档位 " + count, null, planExtra(config));

            FleetRun run;
            try (PlayerFleet fleet = new PlayerFleet(config, codec, scriptOf(config))) {
                run = fleet.run(runTag);
            }
            runs.add(run);

            Report.block(run.render());
            recorder.recordText("档位 " + count + " 个玩家：详细结果", run.render());
            recorder.recordRow("fleet", FleetRun.historyHeader(), run.historyLine());
            recorder.recordStep("result", run.verdictCode(),
                    count + " 个玩家：峰值在线 " + run.peakConnectedPlayers()
                            + "，吞吐 " + String.format(Locale.ROOT, "%.1f", run.throughput())
                            + " 请求/秒"
                            + (run.isClean() ? "" : "；退化原因 " + run.degradationSummary()),
                    planExtra(config));

            // 退化了就不再往上加档。但要分清是哪种退化：
            //   前提问题（峰值在线不足 / 时长没跑满 / 玩家中途退出）—— 加玩家永远不会改善它，
            //   继续扫只是把同一份浪费重复几遍，所以立刻停；
            //   容量问题 —— 只有一个点看不出趋势，至少再测一档。
            if (!run.isClean()) {
                if (run.setupDegraded()) {
                    Report.line("档位 " + count + " 属于前提问题（" + run.degradationSummary()
                            + "），停止继续加档：加玩家不会改变脚本与业务前提，"
                            + "先对齐它们再重测。");
                    break;
                }
                if (runs.size() >= 2) {
                    Report.line("已在 " + count + " 个玩家处退化，停止继续加档"
                            + "（再加只会更糟，且会浪费压测时长）。");
                    break;
                }
            }
        }

        CapacityReport report = new CapacityReport(runs, CapacityReport.DEFAULT_SAFETY_FACTOR,
                resolution.zone() == null ? 0 : resolution.zone().maxOnlineCount());
        Report.block(report.render());
        recorder.recordText("承载量扫描结论", report.render());
        recorder.recordRow("capacity", CapacityReport.historyHeader(),
                report.historyLine(java.time.Instant.now().getEpochSecond()));
        recorder.writeConclusion(report.verdict() + "\n" + report.compareWithDeclaredLimit(),
                preconditions(runs.isEmpty() ? null : runs.get(0)));
    }

    /**
     * 单档位的结论文案。
     * <p>
     * {@code resolution} 必须一路传到这里：数字脱离"压的是哪个服、哪个 zone"就没法解释，
     * 而 zoneId 恰是压测端最容易填错、错法又最像"服务端撑不住"的一项
     * （见 {@link ZoneResolver} 的类注释）。声明在线上限一并写出，好让"实测 N"可判断。
     */
    private static String singleConclusion(FleetRun run, Resolution resolution) {
        StringBuilder out = new StringBuilder();
        double throughput = run.throughput();
        out.append("目标：").append(run.config().targetUri())
                .append("，zoneId ").append(run.config().zoneId());
        if (resolution.zone() != null) {
            out.append("（").append(resolution.zone().name())
                    .append("，服务端声明的在线上限 ").append(resolution.zone().maxOnlineCount())
                    .append("）");
        } else {
            out.append("（显式指定，未与 resource 库核对）");
        }
        out.append('\n');
        out.append("本轮以 ").append(run.playersRequested()).append(" 个虚拟玩家、脚本 ")
                .append(run.config().script()).append(" 压测：爬坡 ")
                .append(run.rampUpElapsed().toSeconds()).append(" 秒 + 稳态 ")
                .append(run.steadyElapsed().toMillis() / 1000).append(" 秒。").append('\n')
                .append(String.format(Locale.ROOT,
                        "稳态段吞吐 %.1f 请求/秒，传输成功率 %.3f%%，业务成功率 %.3f%%。%n",
                        throughput, run.steadySegment().transportSuccessRate() * 100.0,
                        run.steadySegment().businessSuccessRate() * 100.0));
        if (run.isClean()) {
            out.append("判定：干净。").append(run.playersRequested())
                    .append(" 个玩家承载得住。").append('\n')
                    .append("下一步：把 --players 往上加（或直接用 --sweep=... 逐档扫描），")
                    .append("直到出现超时/断连；那个点之前的一档就是实测承载边界。").append('\n');
        } else {
            out.append("判定：不干净。退化原因：").append(run.degradationSummary()).append('\n');
            if (run.capacityDegraded()) {
                out.append("  服务端侧证据：")
                        .append("超时 ").append(run.metrics().timeouts())
                        .append("，断连 ").append(run.metrics().disconnects())
                        .append("，协议错 ").append(run.metrics().protocolErrors())
                        .append("，登录失败 ").append(run.metrics().loginsFailed())
                        .append("，重连 ").append(run.metrics().reconnects()).append("。").append('\n')
                        .append("  → 这一类才对应\"调窗口/调配置/加机器\"。\n");
            }
            if (run.setupDegraded()) {
                out.append("  前提侧证据：峰值在线 ").append(run.peakConnectedPlayers())
                        .append('/').append(run.playersRequested())
                        .append("，稳态起点在线 ").append(run.connectedAtSteadyStart())
                        .append("，稳态段 ").append(run.steadyElapsed().toMillis() / 1000).append(" 秒（配置 ")
                        .append(run.config().duration().toSeconds()).append(" 秒）");
                if (run.metrics().abortedPlayers() > 0) {
                    out.append("，中途退出 ").append(run.metrics().abortedPlayers()).append(" 个玩家")
                            .append("（脚本第一条就被拒或抛错，之后不再产生负载）");
                }
                out.append("。\n")
                        .append("  → 这不是容量问题：这一轮没有按配置跑起来，")
                        .append("加/减玩家都不会改变它。先对齐脚本与业务前提")
                        .append("（看上面\"失败原因\"里的 cmd 与返回码，例如该业务在本服是否已开放），");
                String cause = run.metrics().failureSamples().isEmpty()
                        ? "" : "本次第一条失败原因：" + run.metrics().failureSamples().get(0) + "。";
                out.append(cause).append('\n');
            }
            out.append("下一步：\n");
            if (run.setupDegraded()) {
                out.append("  1) 先解决前提问题：把上面失败原因里的 cmd 与返回码查清")
                        .append("（例如 176012 = 结义模块未开放），或换一个在本服已开放的脚本；\n")
                        .append("  2) 确认账号可用（账号被占会被当成\"已在线\"而拒绝登录）；\n")
                        .append("  3) 前提对齐后原样重跑这一档 —— 在此之前这一轮的\"承载量\"没有意义。\n");
            } else {
                out.append("  1) 把 --players 往下收，或用 --sweep=... 逐档扫描，找出仍然干净的档位；\n")
                        .append("  2) 若瓶颈在超时：用单模块窗口测试定档位，再调 actor_runtime.xml 的")
                        .append(" windowFactor / moduleMaxConcurrentTasks；\n")
                        .append("  3) 若瓶颈在断连：优先查服务端过载保护/踢人逻辑，而不是继续加窗口。\n");
            }
        }
        return out.toString();
    }

    /**
     * 加载 {@code --scenario} 指定的 XML 编排，并注册成一个可用脚本。
     * <p>
     * <b>为什么是"注册进 Scripts"而不是"另开一条执行路径"</b>：
     * {@code PlayerFleet} 只认脚本<b>名字</b>（{@code Scripts.byName}），
     * 报告与计划也都按名字取描述。注册进去之后，编排脚本与内置脚本走的是
     * 完全同一条路径 —— 于是"这一轮压的是什么"在计划、报告、留底里都自动一致，
     * 不需要在四个地方各加一次"如果是场景就…"。
     * <p>
     * 重名会直接报错（{@link Scripts#register}）：编排若取名 {@code sworn-read}，
     * 静默覆盖会让人以为自己在压内置脚本，实际压的是 XML —— 而报告上看不出来。
     * <p>
     * 加载失败（文件不存在、原语名拼错、属性写错）在这里就抛出去：
     * 这些错误都该在"还没连服务端"时暴露，而不是压到第 300 轮才发现。
     */
    private static void registerScenario(FleetConfig config, Map<String, String> options)
            throws java.io.IOException {
        String file = options.get("scenario");
        if (file == null || file.isBlank()) {
            return;
        }
        CommandScenario scenario = PlayerScriptXml.load(Path.of(file.trim()));
        Scripts.register(scenario);
        config.withScript(scenario.name());
    }

    private static FleetConfig loadConfig(Map<String, String> options) {
        String file = options.get("config");
        if (file == null || file.isBlank()) {
            return FleetConfig.loadDefault();
        }
        return FleetConfig.load(Path.of(file));
    }

    private static void applyOverrides(FleetConfig config, Map<String, String> options) {
        String host = options.get("host");
        String port = options.get("port");
        String path = options.get("path");
        if (host != null || port != null || path != null) {
            config.withTarget(
                    host == null ? config.host() : host,
                    port == null ? config.port() : Integer.parseInt(port.trim()),
                    path == null ? config.path() : path);
        }
        if (options.containsKey("players")) {
            config.withPlayers(Options.intOf(options, "players", config.players()));
        }
        if (options.containsKey("script")) {
            config.withScript(options.get("script").trim());
        }
        if (options.containsKey("duration")) {
            config.withDuration(Duration.ofSeconds(Options.longOf(options, "duration", config.duration().toSeconds())));
        }
        if (options.containsKey("iterations")) {
            config.withIterationsPerPlayer(Options.intOf(options, "iterations", config.iterationsPerPlayer()));
        }
        if (options.containsKey("stagger")) {
            config.withLoginStaggerMs(Options.longOf(options, "stagger", config.loginStaggerMs()));
        }
        if (options.containsKey("rampUp")) {
            config.withRampUp(Duration.ofSeconds(Options.longOf(options, "rampUp", config.rampUp().toSeconds())));
        }
        if (options.containsKey("think")) {
            config.withThinkTimeMs(Options.longOf(options, "think", config.thinkTimeMs()));
        }
        if (options.containsKey("burst")) {
            config.withBurstPerRound(Options.intOf(options, "burst", config.burstPerRound()));
        }
        if (options.containsKey("threads")) {
            config.withThreads(Options.intOf(options, "threads", config.threads()));
        }
        if (options.containsKey("zone")) {
            String raw = options.get("zone").trim();
            if (FleetConfig.AUTO.equalsIgnoreCase(raw)) {
                config.withZoneAuto();
            } else {
                config.withZoneId(Options.intOf(options, "zone", config.zoneId()));
            }
        }
        if (options.containsKey("account")) {
            config.withAccountPrefix(options.get("account").trim());
        }
        if (options.containsKey("accountPool")) {
            String raw = options.get("accountPool").trim();
            config.withAccountPoolFile(raw.isEmpty() ? null : Path.of(raw));
        }
        if (options.containsKey("accountCooldownMs")) {
            config.withAccountCooldownMs(Options.longOf(options, "accountCooldownMs", config.accountCooldownMs()));
        }
        if (options.containsKey("maxConcurrentLogins")) {
            config.withMaxConcurrentLogins(Options.intOf(options, "maxConcurrentLogins", config.maxConcurrentLogins()));
        }
        if (options.containsKey("loginRetryCooldownMs")) {
            config.withLoginRetryCooldownMs(Options.longOf(options, "loginRetryCooldownMs", config.loginRetryCooldownMs()));
        }
        if (options.containsKey("results")) {
            config.withResultsDirectory(Path.of(options.get("results")));
        }
    }

    /**
     * {@code --provision=&lt;n&gt;}：把账号池补到 n 个号然后退出（<b>不压测</b>）。
     * <p>
     * 为什么要单列一个命令：账号一旦登录过就存在于服务端，"每轮新建账号"会让服务端看到
     * 一批又一批的新号（登录风暴的成因之一）。补号必须是<b>一次性的准备动作</b>，
     * 而不是压测过程中的副作用 —— 否则"这一轮压了多少"里就掺进了"这一轮造了多少号"。
     *
     * @param count 池里该前缀的账号数下限（幂等：反复执行不会把池越堆越大）
     */
    private static void provisionAccounts(FleetConfig config, int count) {
        if (!config.usesAccountPool()) {
            throw new IllegalArgumentException("--provision 必须和 --accountPool=<file> 一起用："
                    + "没说清号要存在哪个池文件里，下次压测就读不到它们");
        }
        if (count < 1) {
            throw new IllegalArgumentException("--provision 必须 ≥ 1，实际 " + count);
        }
        try (AccountPool pool = AccountPool.open(config.accountPoolFile())) {
            int added = pool.ensureSize(config.accountPrefix(), count);
            Report.line(pool.summary());
            Report.line("本次新增 " + added + " 个号；前缀 '" + config.accountPrefix() + "' 的号已达到 " + count + " 个");
        }
    }

    /**
     * {@code --qualify=&lt;n&gt;}：把账号池里<b>前 n 个</b>号一次性养成到"结义前提已生效"，然后退出（不压测）。
     * <p>
     * 为什么要单列成一条命令（而不是让压测脚本自己等）：后门养成的效果在服务端有可见延迟，
     * 在压测窗口里等就是在浪费窗口，而且并发一高就会有人等不到（实测 30 人时 2~4 个、
     * 60 人时 13~21 个在 {@code 80_2} 上收到 {@code 176012}），整档被判成前提类退化。
     * 把它挪到压测之前，压测就能用不走后门的 {@link Scripts#SWORN_READ} 跑干净。
     * <p>
     * 取的是<b>发放顺序</b>的前 n 个（{@link AccountPool#acquireOrder}），也就是下一轮压测
     * 真正会拿到的那批 —— 按名取会养到一批压测根本不会用的号（实测踩过）。
     * 这样"养成了哪些号"可复现，也能与 {@code --provision} 配合成
     * "先补到 N 个号、再养成前 N 个"。
     *
     * @param count 要养成的账号数（从池里前 count 个取）
     */
    private static void qualifyAccounts(FleetConfig config, int count) {
        if (!config.usesAccountPool()) {
            throw new IllegalArgumentException("--qualify 必须和 --accountPool=<file> 一起用："
                    + "没说清要养成哪个池里的号，下次压测就读不到它们");
        }
        if (count < 1) {
            throw new IllegalArgumentException("--qualify 必须 ≥ 1，实际 " + count);
        }
        try (AccountPool pool = AccountPool.open(config.accountPoolFile())) {
            List<String> target = pool.acquireOrder(count);
            if (target.size() < count) {
                throw new IllegalArgumentException("池里只有 " + target.size() + " 个号，养不了 " + count
                        + " 个：先跑 --provision=" + count);
            }
            Report.line("开始养成 " + count + " 个账号（按发放顺序取，即下一轮压测真正会用的那批；"
                    + "并发 " + config.maxConcurrentLogins()
                    + "，等前提生效的预算 " + AccountQualifier.OPEN_WAIT_BUDGET_MILLIS + "ms/号）…");
            PbCodec codec = PbCodec.load();
            try (AccountQualifier qualifier = new AccountQualifier(config, codec)) {
                AccountQualifier.Result result = qualifier.qualify(target);
                Report.line(result.summary());
                if (!result.allSucceeded()) {
                    // 不静默返回 0：养成的漏号会在压测里变成 176012 中途退出，
                    // 那时已经看不出根因了 —— 必须在准备这一步就把失败摆出来。
                    throw new IllegalStateException("有 " + result.failures().size()
                            + " 个账号没养成，见上面的原因；修掉之后重跑 --qualify 补齐");
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("账号养成失败: " + e.getMessage(), e);
        }
    }

    /**
     * 把这一轮要压什么渲染成人可读的一行行。压测报告的第一段，缺了它数字无法被解释。
     * <p>
     * {@code --sweep} 时"玩家数"那一行打的是档位列表而不是配置默认值，
     * 理由见 {@link #playersLine(int[], int)}。
     *
     * @param sweep 扫描档位；空数组表示单档位运行
     */
    private static String describePlan(FleetConfig config, Resolution resolution, int[] sweep) {
        StringBuilder out = new StringBuilder();
        out.append("── 舰队压测计划 ──").append('\n');
        out.append("配置        : ").append(config.name()).append('\n');
        out.append("目标        : ").append(config.targetUri())
                .append("（载体 ").append(config.transport()).append("，I/O 线程 ").append(config.ioThreads()).append("）\n");
        out.append("zoneId      : ").append(config.zoneId());
        if (resolution.zone() != null) {
            out.append("  ").append(resolution.zone().name())
                    .append("，外显编号 ").append(resolution.zone().zoneDisplayId())
                    .append("，在线上限 ").append(resolution.zone().maxOnlineCount())
                    .append("\n匹配依据    : ").append(resolution.description()).append('\n');
        } else {
            out.append("（显式指定，未查库）\n");
        }
        out.append("脚本        : ").append(config.script()).append(" — ")
                .append(scriptOf(config).description()).append('\n');
        if (scriptOf(config) instanceof CommandScenario scenario) {
            out.append(scenario.detail());
        }
        out.append(playersLine(sweep, config.players())).append('\n');
        out.append("稳态时长    : ").append(config.duration().toSeconds()).append(" 秒")
                .append(config.iterationsPerPlayer() > 0
                        ? "（每玩家跑满 " + config.iterationsPerPlayer() + " 轮后提前结束）" : "")
                .append('\n');
        out.append("爬坡段      : ").append(FleetRun.humanDuration(config.rampUp()))
                .append(config.isRampUpExplicit() ? "（指定）" : "（auto = 登录错峰 × 玩家数）")
                .append("；稳态窗口从它结束起算，期间继续登录的新人照常计入").append('\n');
        out.append("登录错峰    : ").append(config.loginStaggerMs()).append(" ms")
                .append(config.loginStaggerMs() == 0 ? "（登录风暴模式：专量连接与登录峰值）" : "（慢启动：量稳态承载量）")
                .append('\n');
        out.append("思考时间    : ").append(config.thinkTimeMs()).append(" ms\n");
        out.append("轻请求突发  : ").append(burstLine(config)).append('\n');
        out.append("并发承载    : ").append(config.threads() > 0
                ? config.threads() + " 个平台线程" : "虚拟线程（每玩家一个）").append('\n');
        out.append("断连重试    : ").append(config.reconnect()
                ? "开（最多 " + config.maxReconnectAttempts() + " 次）" : "关").append('\n');
        out.append(accountLine(config)).append('\n');
        out.append("登录在途上限: ").append(config.maxConcurrentLogins() > 0
                ? config.maxConcurrentLogins() + " 个（限的是「同时几个登录在途」，与错峰是两回事）"
                : "不限（0）").append('\n');
        if (config.usesAccountPool()) {
            out.append("账号冷却期  : ").append(config.accountCooldownMs())
                    .append(" ms；登录失败后重试冷却 ").append(config.loginRetryCooldownMs()).append(" ms\n");
        }
        out.append("结果目录    : ").append(config.resultsDirectory().toAbsolutePath()).append('\n');
        out.append("proto 产物  : ").append(ProtoAssets.descriptorSetDir()).append('\n');
        return out.toString();
    }

    /**
     * 计划与 meta 里"这一轮压多少玩家"那一行的渲染。
     * <p>
     * 单独抽出来是为了能被用例守住：这一行曾经在 {@code --sweep} 时打了配置默认值
     * （{@code 玩家数 : 200} 与 {@code --sweep=100,300} 同时出现），读起来像"这一轮要跑 200 个玩家"。
     * 报告与行为不一致属于会误导结论的缺陷，所以有档位时只打档位。
     *
     * @param sweep              扫描档位；空数组表示单档位运行
     * @param configuredPlayers  配置里的默认玩家数（只在没有档位时才被引用）
     */
    static String playersLine(int[] sweep, int configuredPlayers) {
        return sweep.length > 0
                ? "扫描档位    : " + java.util.Arrays.toString(sweep) + "（共 " + sweep.length + " 档，逐档生效）"
                : "玩家数      : " + configuredPlayers;
    }

    /**
     * 计划与 meta 里"账号从哪来"那一行的渲染。
     * <p>
     * 单独抽出来是为了能被用例守住：账号的<b>来源</b>决定了服务端看到的是
     * "一批新号第一次进游戏"还是"一批老号上线"，两者登录阶段的负载完全不同 ——
     * 报告里不说清这一条，读者没法判断数字能不能和别的轮次比。
     */
    static String accountLine(FleetConfig config) {
        return config.usesAccountPool()
                ? "账号        : 账号池 " + config.accountPoolFile() + "（固定号复用，不带运行戳）"
                : "账号        : " + config.accountPrefix() + "-<运行戳>-<序号>（每轮新号）";
    }

    /**
     * 这一轮用的玩家脚本。
     * <p>
     * 单独抽出来的理由：计划、留底元信息、结论三处都要取它，而"取不到"必须报错
     * （{@link Scripts#byName} 会带上可用名字列表）。若各处自己写
     * {@code Scripts.byName(...)}，一旦将来有人改成 {@code get} + 判空，
     * 就会出现"脚本名拼错但计划照打、跑到一半才发现"。
     */
    private static PlayerScript scriptOf(FleetConfig config) {
        return Scripts.byName(config.script());
    }

    /**
     * 计划里"轻请求突发"那一行的渲染。
     * <p>
     * 编排脚本（{@code --scenario}）的突发写在 XML 里（{@code <sworn-burst times="N"/>}），
     * 不受 {@code --burst} 控制。所以这一行不能照配置值打"无（0）"——
     * 那会与上面「稳态步骤」里明写的"补发 10 条轻读"自相矛盾，
     * 而读报告的人看到矛盾只会不知道该信哪一条（属于"报告与行为不一致"，必须修）。
     * <p>
     * 单独抽出来是为了能被用例守住：这一行曾经在 {@code --sweep} 时打了配置默认值，
     * 与行为不符。判据与 {@link #playersLine(int[], int)} 相同 ——
     * 报告里的每一行都必须是"这一轮真的会这么跑"。
     */
    static String burstLine(FleetConfig config) {
        PlayerScript script = scriptOf(config);
        if (script instanceof CommandScenario) {
            return "由编排文件决定（见上方「稳态步骤」；--burst 对编排脚本不生效）";
        }
        if (config.burstPerRound() <= 0) {
            return "无（0）";
        }
        // 补发的是什么由脚本说明（引擎不认识具体业务），见 PlayerScript#burstDescription。
        String what = script.burstDescription();
        return config.burstPerRound() + " 条 " + (what.isEmpty() ? "(脚本未说明)" : what) + "（每轮末尾连续补发）";
    }

    private static Map<String, String> planExtra(FleetConfig config) {
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("target", config.targetUri());
        extra.put("players", String.valueOf(config.players()));
        extra.put("script", config.script());
        // 编排脚本要额外留底"文件从哪来、涉及哪些 cmd"：只写一个场景名的话，
        // 过几天回看这份归档就再也说不清"当时那一轮到底发了什么命令"
        // （编排文件本身不在结果目录里，它会随代码一起变）。
        if (scriptOf(config) instanceof CommandScenario scenario) {
            extra.put("scenarioFile", scenario.source() == null ? "(内联)" : scenario.source().toString());
            extra.put("scenarioCommands", String.join(",", scenario.allCommands()));
        }
        extra.put("duration", config.duration().toSeconds() + "s");
        extra.put("stagger", config.loginStaggerMs() + "ms");
        // 爬坡段要留底：它决定了"稳态窗口从哪一刻起算"，不留底的话
        // 两轮的数字会因为窗口起点不同而不可比，而报告上看不出差别。
        extra.put("rampUp", config.rampUp().toMillis() + "ms");
        extra.put("burst", String.valueOf(config.burstPerRound()));
        // 登录风暴的两条闸门都留底：读历史表时要能看出"这一轮为什么没被登录限流打断"。
        extra.put("maxConcurrentLogins", String.valueOf(config.maxConcurrentLogins()));
        extra.put("accountSource", config.usesAccountPool()
                ? "pool:" + config.accountPoolFile() : "per-run:" + config.accountPrefix());
        return extra;
    }

    /**
     * 结论必须连同前提一起留底，否则数字会被脱离上下文引用。
     * <p>
     * 除了这几条固定的口径限制，还要带上<b>本轮特有的</b>前提：峰值在线没达到配置的玩家数、
     * 或有玩家掉队时，这一轮根本不能用来谈承载量 —— 那种情况下"实测 N 个玩家"是压测端
     * 自己先到顶的结果。这类前提不写出来，下一个人会把压测端的天花板当成服务端的能力。
     *
     * @param run 本轮结果；{@code null} 表示没有可用的单轮（例如扫描一档都没跑完）
     */
    private static List<String> preconditions(FleetRun run) {
        List<String> notes = new ArrayList<>();
        notes.add("客户端指标只反映从压测端观察到的现象，不等于服务端 CPU/内存是否见底；"
                + "要判断余量需要同时看服务端的 ActorRuntimeMonitor 快照。");
        notes.add("压测端自身的开销（虚拟线程调度、Netty 事件循环、无锁计数）也会占用 CPU；"
                + "压测机与游戏服同机时会互相影响。");
        notes.add("延迟分位数来自定长桶直方图：256 微秒以内精确，更大值相对误差 ≤ 6.25%。");
        notes.add("单条请求的延迟受网络抖动影响；判定承载量应以是否出现超时/断连为主，"
                + "以延迟拐点为辅。");
        notes.add("桩服务器（StubGameServer）能验证协议与编排，但业务耗时与生产不同，"
                + "最终结论必须在真实游戏服上复核。");
        if (run != null) {
            if (run.peakConnectedPlayers() < run.playersRequested()) {
                notes.add("本轮峰值在线只有 " + run.peakConnectedPlayers() + " / "
                        + run.playersRequested() + " 个玩家：配置的玩家数没有被完全跑起来，"
                        + "承载量应按峰值算。先确认是压测端先到顶（连接/线程/端口不足），"
                        + "再判断服务端能力。");
            }
            if (run.playersNotFinished() > 0) {
                notes.add("本轮有 " + run.playersNotFinished() + " 个玩家没有正常收尾"
                        + "（登录失败或线程卡住）：这一轮不足以判定承载量。");
            }
            if (run.metrics().abortedPlayers() > 0) {
                notes.add("本轮有 " + run.metrics().abortedPlayers() + " 个玩家登录成功后中途退出"
                        + "（脚本被业务拒绝或抛错）：退出之后它们不再产生负载，"
                        + "所以这一轮的吞吐与延迟只覆盖了实际跑起来的那段时间，"
                        + "不能代表稳态。");
            }
            if (!run.isClean() && run.setupDegraded()) {
                notes.add("本轮的退化含前提问题（峰值在线不足 / 稳态时长没跑满 / 玩家中途退出），"
                        + "不是服务端承载到顶：按容量调参（窗口、MaxOnlineCount、加机器）解决不了它。");
            }
        }
        return notes;
    }
}
