package com.zyd.game.gameserver.ops;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.transport.AbstractTransportEngine;
import com.zyd.game.gameserver.InfrastructureBootstrap;
import com.zyd.game.gameserver.config.AppConfig;

/**
 * A 步探针：用<b>自有引擎</b>（{@code game-platform/engine} 的 {@link GameServerEngine}）起一次
 * 「生命周期桥 + 基础设施 9 段 + 传输」，回答一个问题 —— 桥接在自有引擎下成不成立。
 *
 * <p><b>为什么是独立进程而不是测试样例</b>：基础设施里有一批静态单例（{@code MyResourceRoot}、
 * {@code ConfigInitialManager}、{@code ZoneManager}、{@code UserManager}），在外部引擎下已经初始化过；
 * 同一个 JVM 里再起自有引擎，它们不会重新初始化，于是「起没起来」这件事根本测不出来。
 * 所以本类是一个 {@code main}，由外部单独起一个 JVM（见 {@code docs/engine-migration-step2.md} §5.1）。
 *
 * <p><b>它做什么</b>：把一个临时目录准备成一份可用配置 —— 复制两个 XML（{@code msConfig.xml} /
 * {@code msWorkspaceConfig.xml}，A0 之后基础设施只通过 {@link AppConfig} 读它们）、写
 * {@code engine.yaml}（只覆盖 {@code tcpServerPort}）、{@code observer.yaml}（挂
 * {@code EngineServerObserver}）、{@code log4j2.xml}（console，INFO）—— 然后设系统属性、起引擎、
 * 验证端口可连、再优雅关闭。
 *
 * <p><b>它不做什么</b>：不注册任何扩展、不发业务请求。A 步只验证「桥 + 基础设施 + 传输」，
 * 业务请求要等 B/C 步把 {@code UserExtension} / {@code AdminExtension} 换到自有引擎上。
 * 但 <b>proto 描述符路径是必须的</b>：自有引擎的默认 handler 里就有 CmdPb（type=2 …），
 * 它在构造时硬校验那两个属性，缺了启动在 {@code HANDLER} 阶段失败（2026-10-30 实测）——
 * 这一点与「没有扩展就不需要 proto」的直觉相反，所以参数里保留了 {@code --proto-root}。
 *
 * <p><b>成功判据</b>（四条，全部由本类自己打印并据此决定退出码，不靠人翻日志）：
 * <ol>
 *   <li>退出码 {@code 0}，输出里有 {@code BOUND_PORT <port>} 与 {@code PORT_OK}；</li>
 *   <li>{@code INFRA_INIT_COMPLETED >= 1} 且 {@code INFRA_INIT_FAILED == 0}
 *       —— 证明 {@code observer.yaml} 里那个观察者<b>确实被引擎装配并调用了</b>，
 *       而不是「引擎起来了、桥没被调用」。没有观察者时引擎照样能起来，所以这一条不能省；</li>
 *   <li>{@code INFRA_DESTROY_COMPLETED >= 1} —— 证明关闭路径真的走了 {@code onServerDestroy}
 *       （关服排空 + 逆序销毁只有在 destroy 被调用时才被验证到）；</li>
 *   <li>输出里有 {@code SHUTDOWN_TERMINATED true}。</li>
 * </ol>
 *
 * <p><b>退出路径（2026-10-30 R00 修正）</b>：<b>不在 try 里调 {@code System.exit}</b>。
 * 上一版在「引擎没进入运行状态」「端口不可连」两处直接在 try 内退出，而 {@code System.exit}
 * 不会展开栈帧 —— 于是 {@code finally} 里的 {@code engine.shutdown()} 从未执行，
 * 「失败路径也有受控关闭」这件事其实没有证据。现在改成：try 内只记退出码，
 * {@code finally} 里无条件 shutdown + await，出了 try/finally 再 {@code System.exit(exitCode)}。
 *
 * <p><b>四类验收场景</b>（都是本类可复现的，见 {@code platform-results/2026-10-30_R00/}）：
 * <ol>
 *   <li><b>成功</b>：默认参数；判据全部成立、退出码 0；</li>
 *   <li><b>未装配观察者</b>：{@code --observer-class=none}（不写 {@code observer.yaml}）。
 *       引擎照常起来、端口也通，但基础设施一次都没初始化 —— 这时必须判失败，
 *       否则「桥没接上」会被端口证据掩盖；</li>
 *   <li><b>端口失败</b>：先把目标端口占住，再启动。绑定失败 → 退出码 3，
 *       且 {@code finally} 仍然执行受控关闭（这一条正是上一版缺失的）；</li>
 *   <li><b>部分初始化失败</b>：把配置里的 {@code RMIPort} 改成非数字 → 配置链第 9 小步抛
 *       {@code NumberFormatException} → {@link com.zyd.game.gameserver.InfrastructureBootstrap}
 *       逆序回收前 8 小步 → 退出码 3，且日志里能看到逐段 {@code 销毁} 与连接池关闭。</li>
 * </ol>
 *
 * <p><b>为什么这里直写 {@code System.out}</b>：这些行是<b>给脚本/人解析的结论</b>（协议/数据通道例外），
 * 与 {@code MainLogger} 的排查线索分两条通道 —— 混在一起时结论会被时间戳与级别前缀切碎。
 * 异常堆栈走 {@code System.err}（那是「给人排查的细节」，不是结论行）。
 *
 * <p><b>并发</b>：单线程 main；{@code start}/{@code shutdown} 由自有引擎自己保证不并发，
 * 本类不持有共享状态。
 */
public final class OwnEngineBootstrapProbe {

    private static final String ENGINE_OBSERVER_CLASS = "com.zyd.game.gameserver.EngineServerObserver";

    private static final String ENGINE_YAML_TEMPLATE = """
            # 只覆盖端口：其余键走引擎默认值（见 engine 模块文档 §八）
            tcpServerPort: %d
            """;

    private static final String OBSERVER_YAML_TEMPLATE = """
            # 挂上生命周期观察者（顺序只写在 InfrastructureBootstrap 里一处）
            serverObserver:
              className: "%s"
            """;

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 30L;

    /** 成功。 */
    private static final int EXIT_OK = 0;

    /** 参数错误（此时还没有任何资源，直接退出是安全的）。 */
    private static final int EXIT_USAGE = 2;

    /** 启动/端口/观察者/关闭任一条判据不成立。沿用原来的 3，便于与历史日志对照。 */
    private static final int EXIT_FAIL = 3;

    private OwnEngineBootstrapProbe() {
    }

    public static void main(String[] args) throws Exception {
        Path sourceConfigDir = null;
        Path protoRoot = null;
        Path workDir = null;
        int port = 60221;
        String observerClass = ENGINE_OBSERVER_CLASS;
        for (String arg : args) {
            if (arg.startsWith("--source-config-dir=")) {
                sourceConfigDir = Paths.get(arg.substring("--source-config-dir=".length()));
            } else if (arg.startsWith("--proto-root=")) {
                protoRoot = Paths.get(arg.substring("--proto-root=".length()));
            } else if (arg.startsWith("--work-dir=")) {
                workDir = Paths.get(arg.substring("--work-dir=".length()));
            } else if (arg.startsWith("--port=")) {
                port = Integer.parseInt(arg.substring("--port=".length()).trim());
            } else if (arg.startsWith("--observer-class=")) {
                observerClass = arg.substring("--observer-class=".length()).trim();
            } else if ("--help".equals(arg)) {
                printUsage();
                return;
            } else {
                System.err.println("不认识的参数：" + arg);
                printUsage();
                System.exit(EXIT_USAGE);
            }
        }
        if (sourceConfigDir == null) {
            sourceConfigDir = OpsEnv.configDir();
        }
        if (protoRoot == null) {
            protoRoot = OpsEnv.protoRoot();
        }
        if (sourceConfigDir == null) {
            System.err.println(OpsEnv.hint("configDir", "--source-config-dir"));
            printUsage();
            System.exit(EXIT_USAGE);
        }
        if (protoRoot == null) {
            System.err.println(OpsEnv.hint("protoRoot", "--proto-root"));
            printUsage();
            System.exit(EXIT_USAGE);
        }
        if (workDir == null) {
            workDir = Files.createTempDirectory("own-engine-a");
        }

        prepare(workDir, sourceConfigDir, port, "none".equalsIgnoreCase(observerClass) ? null : observerClass);
        applySystemProperties(workDir, protoRoot);
        // A0 之后基础设施读的是 AppConfig 的进程级快照：必须按刚写好的目录重读一次，
        // 否则读到的可能是上一个测试样例/上一次运行留下的值（现象是「配置改了没生效」）。
        AppConfig.reload();

        System.out.println("CONFIG_DIR " + workDir.toAbsolutePath());
        System.out.println("TARGET_PORT " + port);

        GameServerEngine engine = new GameServerEngine();
        int exitCode = EXIT_OK;
        boolean terminated = false;
        boolean engineRan = false;
        try {
            engine.start();
            if (!engine.isRunning()) {
                System.out.println("OWN_ENGINE_BOOTSTRAP_FAIL 引擎未进入运行状态（见上方日志）");
                exitCode = EXIT_FAIL;
            } else {
                engineRan = true;
                System.out.println("ENGINE_RUNNING true");
                exitCode = verifyPort(engine);
            }
        } catch (Throwable t) {
            // 启动期抛异常 = 基础设施初始化失败（含它自己的逆序回收）。结论行照旧，堆栈走 stderr。
            System.out.println("OWN_ENGINE_BOOTSTRAP_FAIL 启动抛异常：" + t);
            t.printStackTrace(System.err);
            exitCode = EXIT_FAIL;
        } finally {
            // 必须真的执行：上一版在 try 内 System.exit，JVM 直接退出、finally 不跑，
            // 于是「失败路径也做受控关闭」从来没有被验证过（R00 复核）。
            try {
                engine.shutdown();
                terminated = engine.awaitServerShutdown(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (Throwable t) {
                System.out.println("SHUTDOWN_ERROR " + t);
                terminated = false;
            }
            System.out.println("SHUTDOWN_TERMINATED " + terminated);
        }

        int initCount = InfrastructureBootstrap.completedInitCount();
        int destroyCount = InfrastructureBootstrap.completedDestroyCount();
        // 这三行无条件打印：失败场景下它们同样是结论（例如「初始化 0 次」与「初始化 1 次但没销毁」是两种问题）。
        System.out.println("INFRA_INIT_COMPLETED " + initCount);
        System.out.println("INFRA_INIT_FAILED " + InfrastructureBootstrap.failedInitCount());
        System.out.println("INFRA_DESTROY_COMPLETED " + destroyCount);
        if (!terminated) {
            System.out.println("OWN_ENGINE_BOOTSTRAP_FAIL 引擎未在 " + SHUTDOWN_TIMEOUT_SECONDS + " 秒内终止");
            exitCode = EXIT_FAIL;
        }
        if (engineRan && initCount < 1) {
            // 引擎起来了、端口也通了，但基础设施一次都没初始化：说明观察者没被装配。
            // 这条只在「引擎确实进入运行状态」时判 —— 启动就失败的场景已经由上面的失败行覆盖，
            // 在这里再报一次会把「端口被占」误读成「观察者没装配」。
            System.out.println("OWN_ENGINE_BOOTSTRAP_FAIL 观察者没有被装配：基础设施一次都没初始化成功"
                    + "（检查 observer.yaml 的 className 与上方日志）");
            exitCode = EXIT_FAIL;
        }
        if (initCount >= 1 && destroyCount < 1) {
            // 初始化成功却没走到 destroy：说明关服排空与逆序销毁这条路径没被验证到，
            // 不能因为「进程退掉了」就判成功。
            System.out.println("OWN_ENGINE_BOOTSTRAP_FAIL 基础设施初始化成功但关闭时没有走 destroy");
            exitCode = EXIT_FAIL;
        }
        if (exitCode == EXIT_OK) {
            System.out.println("OWN_ENGINE_BOOTSTRAP_OK");
        }
        System.exit(exitCode);
    }

    /**
     * 启动后的端口判据。
     *
     * <p>为什么「引擎 isRunning」不够、还要单独验端口：{@code isRunning} 只表示生命周期走完了，
     * 不表示监听真的建立（端口被占时引擎是「没进入运行状态」，但半途失败也可能留下运行标志）。
     * 而为什么「端口通了」也不够：没有观察者时端口照样通 —— 那条判据在主流程里单独查
     * {@link InfrastructureBootstrap#completedInitCount()}。
     */
    private static int verifyPort(GameServerEngine engine) {
        int exitCode = EXIT_OK;
        int boundPort = printBoundPorts(engine);
        if (!isPortConnectable(boundPort)) {
            System.out.println("PORT_FAIL " + boundPort);
            System.out.println("OWN_ENGINE_BOOTSTRAP_FAIL 端口不可连");
            exitCode = EXIT_FAIL;
        } else {
            System.out.println("PORT_OK " + boundPort);
        }
        return exitCode;
    }

    private static void printUsage() {
        System.err.println("用法：OwnEngineBootstrapProbe [--source-config-dir=<目录>] [--proto-root=<目录>]"
                + " [--work-dir=<目录>] [--port=<端口>] [--observer-class=<类名|none>]");
        System.err.println("  （前两项不写时读工作目录的 ops.properties，模板见 ops.properties.example）");
        System.err.println("  --source-config-dir  含 msConfig.xml 与 msWorkspaceConfig.xml 的目录（通常是生产配置目录）");
        System.err.println("  --proto-root         含 proto_desc_set/ 与 proto_mapping/ 的目录（引擎默认 handler 里有 CmdPb，必须有）");
        System.err.println("  --work-dir           探针写配置的目录（缺省用临时目录）");
        System.err.println("  --port               自有引擎的监听端口（缺省 60221；别用夹具的 60201）");
        System.err.println("  --observer-class     写进 observer.yaml 的观察者类名；none = 不写该文件（用引擎默认观察者），");
        System.err.println("                       用来验证「没有观察者时不能报成功」这条判据本身");
    }

    /**
     * 准备一份配置目录。
     *
     * <p>两个 XML <b>原样复制</b>：A 步要验证的是「同一份生产配置在自有引擎下也能用」，
     * 改写其中任何键都会让结论变成「改过之后能用」。端口只写在 {@code engine.yaml} 里，
     * 与 workspace 里的 {@code TCPSeverPort} 分开 —— 后者决定「哪些区服属于本机」
     * （与库里的 {@code HostPort4MainServer} 逐字比较），改了会让一个区服都不属于本机。
     */
    private static void prepare(Path workDir, Path sourceConfigDir, int port, String observerClass) throws IOException {
        Files.createDirectories(workDir);
        for (String fileName : new String[] { AppConfig.CONFIG_FILE_NAME, AppConfig.WORKSPACE_CONFIG_FILE_NAME }) {
            Path source = sourceConfigDir.resolve(fileName);
            if (!Files.isRegularFile(source)) {
                throw new IOException("源配置目录里没有 " + fileName + "：" + source.toAbsolutePath());
            }
            Files.copy(source, workDir.resolve(fileName), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        Files.writeString(workDir.resolve("engine.yaml"), String.format(ENGINE_YAML_TEMPLATE, port),
                StandardCharsets.UTF_8);
        if (observerClass == null) {
            // 验收场景之一：引擎照常起来、但没有人接基础设施 —— 判据必须把这种情况判成失败。
            System.out.println("OBSERVER_CONFIGURED false（按 --observer-class=none，不写 observer.yaml）");
        } else {
            Files.writeString(workDir.resolve("observer.yaml"),
                    String.format(OBSERVER_YAML_TEMPLATE, observerClass), StandardCharsets.UTF_8);
            System.out.println("OBSERVER_CONFIGURED " + observerClass);
        }
        // 共用探针的 console 模板：A 步只关心「INFO 行能不能看见」，不需要生产的多 appender 配置。
        Files.writeString(workDir.resolve("log4j2.xml"), OwnEngineWorkDir.CONSOLE_LOG4J2_TEMPLATE, StandardCharsets.UTF_8);
        // IP 名单是外部侧读的（IPWhiteFile / IPBlockFile），缺文件在测试样例里实测不报错，但给上更接近生产。
        Files.writeString(workDir.resolve("ip_white.txt"), "127.0.0.1" + System.lineSeparator(),
                StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("ip_block.txt"), "", StandardCharsets.UTF_8);
    }

    /** 系统属性是两套引擎唯一的共同输入；缺一个就会读默认目录（{@code ./config/}），报错点离原因很远。 */
    private static void applySystemProperties(Path workDir, Path protoRoot) {
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, workDir.toString());
        // 自有引擎把 port.txt / pid.txt 写到「workspaceConfigPath 的**父目录**」（默认 ./config/），
        // 不设这个属性时启动就在 GUARD 阶段抛 FileNotFoundException: .\config\port.txt（2026-10-30 实测）。
        // 指向一个**不创建**的文件：它存在时会被当作「旧版单文件覆盖」读进去。
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workDir.resolve("workspace.yaml").toString());
        // 自有引擎的默认 handler 里就有 CmdPb（type=2 …），它在构造时**硬校验**这两个路径；
        // 不设的话启动在 HANDLER 阶段失败（2026-10-30 实测，报错信息本身已指名两个键）。
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH,
                protoRoot.resolve("proto_desc_set").toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH,
                protoRoot.resolve("proto_mapping").toString());
        System.setProperty("com.zyd.game.mainserver.configPath", workDir.toString());
        System.setProperty("com.zyd.game.mainserver.workspaceConfigPath", workDir.toString());
        // 必须在第一次取 Logger 之前设置：log4j2 只在初始化时读一次。
        System.setProperty("log4j.configurationFile", workDir.resolve("log4j2.xml").toString());
    }

    private static int printBoundPorts(GameServerEngine engine) {
        int first = -1;
        for (AbstractTransportEngine transport : engine.getTransportManager().getTransportEngines()) {
            int boundPort = transport.getBoundPort();
            System.out.println("TRANSPORT " + transport.getClass().getSimpleName() + "=" + boundPort);
            if (first < 0) {
                first = boundPort;
            }
        }
        return first;
    }

    private static boolean isPortConnectable(int port) {
        if (port <= 0) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 3000);
            return true;
        } catch (IOException e) {
            System.err.println("连接端口 " + port + " 失败：" + e);
            return false;
        }
    }
}
