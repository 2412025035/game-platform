package com.zyd.game.crossserver;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.zyd.game.misc.match.MatchQueueRedis;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.PlacementQueryClient;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;
import com.zyd.game.rpc.warzone.publish.Slf4jLogSink;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

/**
 * 跨服进程入口。
 *
 * <p><b>玩法模块从哪来</b>：{@link ServiceLoader}。每个玩法在自己的 jar 里放
 * {@code META-INF/services/com.zyd.game.crossserver.CrossFeatureModule}。
 * 用 ServiceLoader 而不是配置类名，是为了让「部署了哪个 jar」直接决定「装了哪个玩法」——
 * 类名写在配置里的话，拼错的表现是启动期 {@code ClassNotFoundException}，
 * 而漏掉一个玩法的表现是运行期 {@code UNSUPPORTED}。
 *
 * <p><b>部署 jar 可含多个玩法，{@code purposes} 决定本节点启用哪些</b>：classpath 上发现了但
 * 不在配置 {@code purposes} 里的模块直接跳过（同一份发行包可用于只跑匹配或只跑房间的节点）。
 * 反过来，配置启用了却没发现对应模块仍然启动失败（{@link CrossServerHost} 校验），
 * 不会带着「以为装上了」跑起来。
 *
 * <p><b>启动期硬失败</b>（都是退出码 1，不折成「跑起来但什么都不做」）：
 * 没有 slf4j 绑定（唯一观测出口）；一个玩法模块都没有；配置非法；控制面连不上。
 *
 * <p><b>为什么 {@code READY} / {@code STOPPED} 直写流</b>：给脚本解析的协议行（仓库约定的例外之一）。
 */
public final class CrossServerBootstrap {

    private static final int EXIT_OK = 0;

    private static final int EXIT_STARTUP_FAILED = 1;

    private static final int EXIT_USAGE = 2;

    /**
     * 协议资源目录（递归扫描 {@code *.ds} 与 mapping {@code *.xml}）的系统属性。
     *
     * <p>默认取部署根下的 {@code proto/}（发行包按 mainserver 同款布局打入 {@code .ds} 与映射 xml）。
     * 跨服房间模块（{@code ddz-room}）推送 {@code 2_100} 视图与解析 {@code 3_*} 命令都要用这两个池；
     * 缺目录时启动期直接失败，而不是等第一个进房请求才在房间推送里抛「描述符缺失」。
     */
    public static final String PROP_PROTO_DIR = "crossserver.protoDir";

    private static final String DEFAULT_PROTO_DIR = "proto";

    private CrossServerBootstrap() {
    }

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != EXIT_OK) {
            System.exit(code);
        }
    }

    /** 可测的运行体：不调 {@code System.exit}。 */
    static int run(String[] args, PrintStream out, PrintStream err) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            err.println("[CrossServerHost] " + e.getMessage());
            printUsage(err);
            return EXIT_USAGE;
        }
        if (options.help()) {
            printUsage(out);
            return EXIT_OK;
        }

        CrossServerHostConfig config;
        try {
            config = CrossServerHostConfig.load(options.config());
        } catch (RuntimeException e) {
            err.println("[CrossServerHost] 配置不可用：" + e.getMessage());
            return EXIT_USAGE;
        }

        if (!Slf4jLogSink.bindingPresent()) {
            err.println("[CrossServerHost] 没有 slf4j 绑定，拒绝启动：租约失效与故障接管都只经结构化日志可见，"
                    + "没有绑定时它们全部进 NOP。把 log4j-slf4j2-impl / logback / slf4j-simple 之一加到 classpath。");
            return EXIT_STARTUP_FAILED;
        }

        // 协议池（描述符 + cmd 映射）：房间模块（ddz-room）的视图推送与游戏命令解析依赖它。
        // 目录存在就加载；不存在时只有启用 ddz-room 才算启动失败（只跑 ddz-match 的节点不需要协议池）。
        String protoDirText = System.getProperty(PROP_PROTO_DIR, DEFAULT_PROTO_DIR);
        Path protoDir = Path.of(protoDirText).toAbsolutePath().normalize();
        if (Files.isDirectory(protoDir)) {
            ProtobufDescriptorPool.instance.loadFiles(protoDir.toString());
            ProtobufMappingPool.instance.loadFiles(protoDir.toString());
        } else if (config.purposes().contains(com.zyd.game.rpc.match.RoomCalls.PURPOSE)) {
            err.println("[CrossServerHost] 启用了 purpose「" + com.zyd.game.rpc.match.RoomCalls.PURPOSE
                    + "」但找不到协议资源目录：" + protoDir
                    + "（需包含 *.ds 与 mapping/*.xml；用 -D" + PROP_PROTO_DIR + "=<目录> 指定，"
                    + "发行包默认在部署根 proto/）");
            return EXIT_STARTUP_FAILED;
        }

        // 指标出口（A6-2）：配了 metrics.port 才创建 registry 与 HTTP 出口，并先安装到进程持有者
        // （玩法模块由 ServiceLoader 无参构造，构造期读当前持有者）。未配置时模块只写结构化日志。
        CrossServerMetrics metrics = null;
        CrossMetricsHttpServer metricsServer = null;
        if (config.metricsPort() > 0) {
            try {
                PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
                registry.config().commonTags("application", "cross-server");
                metrics = new CrossServerMetrics(registry, new Slf4jLogSink());
                metricsServer = CrossMetricsHttpServer.start(config.metricsBindAddress(), config.metricsPort(),
                        registry);
                CrossMetricsRuntime.install(metrics);
            } catch (RuntimeException | java.io.IOException e) {
                err.println("[CrossServerHost] 指标出口启动失败（metrics.port=" + config.metricsPort()
                        + " bind=" + config.metricsBindAddress() + "）：" + e.getMessage());
                closeQuietly(metricsServer);
                CrossMetricsRuntime.uninstall(metrics);
                return EXIT_STARTUP_FAILED;
            }
        }

        List<CrossFeatureModule> modules = loadModules(config, Thread.currentThread().getContextClassLoader());
        if (modules.isEmpty()) {
            err.println("[CrossServerHost] 一个玩法模块都没找到：检查各玩法 jar 的 "
                    + "META-INF/services/com.zyd.game.crossserver.CrossFeatureModule，以及 purposes="
                    + config.purposes() + " 是否与模块名一致");
            closeQuietly(metricsServer);
            CrossMetricsRuntime.uninstall(metrics);
            return EXIT_STARTUP_FAILED;
        }

        PlacementControlClient control = null;
        PlacementQueryClient query = null;
        WarZoneQueryClient warZoneQuery = null;
        PeerGameServerGateway gateway = null;
        CrossServerHost host = null;
        try {
            control = PlacementControlClient.connect(config.controlHost(), config.controlPort(), config.deadlineMs());
            query = PlacementQueryClient.connect(config.controlHost(), config.controlPort(), config.deadlineMs());
            warZoneQuery = WarZoneQueryClient.connect(config.controlHost(), config.controlPort(),
                    config.deadlineMs());
            // 回源网关与宿主用同一个 deadline：它俩的超时口径不一致时，「跨服等游戏服」会比
            // 「跨服等控制面」更久，表现为切主期间业务线程被回源拖住。
            gateway = new PeerGameServerGateway(config.endpoints(), config.deadlineMs(), config.nodeId(),
                    new Slf4jLogSink());
            host = new CrossServerHost(config, modules, new PeerControlPort(control, query, warZoneQuery), gateway,
                    new Slf4jLogSink(), out);
            host.start();
        } catch (RuntimeException e) {
            err.println("[CrossServerHost] 启动失败（nodeId=" + config.nodeId() + "）："
                    + e.getClass().getSimpleName() + " - " + e.getMessage());
            closeQuietly(host);
            closeQuietly(gateway);
            closeQuietly(query);
            closeQuietly(control);
            closeQuietly(warZoneQuery);
            closeQuietly(metricsServer);
            CrossMetricsRuntime.uninstall(metrics);
            return EXIT_STARTUP_FAILED;
        }

        AtomicBoolean closed = new AtomicBoolean();
        CrossServerHost startedHost = host;
        PlacementQueryClient queryClient = query;
        PlacementControlClient controlClient = control;
        WarZoneQueryClient warzoneClient = warZoneQuery;
        PeerGameServerGateway gatewayClient = gateway;
        CrossMetricsHttpServer metricsServerClient = metricsServer;
        CrossServerMetrics metricsClient = metrics;
        Runnable closeOnce = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            closeQuietly(startedHost);
            closeQuietly(gatewayClient);
            closeQuietly(queryClient);
            closeQuietly(controlClient);
            closeQuietly(warzoneClient);
            closeQuietly(metricsServerClient);
            CrossMetricsRuntime.uninstall(metricsClient);
        };
        CountDownLatch stopped = new CountDownLatch(1);
        Thread hook = new Thread(() -> {
            closeOnce.run();
            stopped.countDown();
        }, "crossserver-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            if (options.seconds() > 0) {
                stopped.await(options.seconds(), TimeUnit.SECONDS);
            } else {
                stopped.await();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeOnce.run();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // JVM 已在关闭（信号路径）：hook 正在跑，closeOnce 会挡住第二次关闭。
            }
        }
        return EXIT_OK;
    }

    /**
     * 装载本进程启用的玩法模块：先把匹配队列 Redis 配置导出到系统属性，再从 {@link ServiceLoader}
     * 里只保留 {@code config.purposes()} 列出的模块。
     *
     * <p><b>为什么过滤而不是全交给宿主</b>：同一份发行包 / 测试 classpath 里可能有多个玩法模块
     * （跨服进程同时带 {@code ddz-match} 与 {@code ddz-room}；测试 classpath 还带测试玩法），
     * 单节点 / 单用途节点只应装配置里点名的那些。宿主仍校验「配置启用的 purpose 必须有模块」。
     *
     * <p><b>为什么把 Redis 配置放进系统属性</b>：模块由 ServiceLoader 无参实例化，拿不到配置对象；
     * 系统属性是进程级只读配置，与 {@code -D} 等价。每次调用都会覆盖 / 清理三个键，
     * 同一 JVM 里多次调用（用例）不会互相串。
     */
    static List<CrossFeatureModule> loadModules(CrossServerHostConfig config, ClassLoader loader) {
        exportMatchQueueProperties(config.matchQueueRedis());
        exportTicketProperties(config.ticketRedis());
        List<CrossFeatureModule> discovered = new ArrayList<>();
        for (CrossFeatureModule module : ServiceLoader.load(CrossFeatureModule.class, loader)) {
            discovered.add(module);
        }
        return filterModules(config, discovered);
    }

    /** 从已发现的模块里只保留 {@code config.purposes()} 声明的那些（保持发现顺序）。 */
    static List<CrossFeatureModule> filterModules(CrossServerHostConfig config,
                                                  List<CrossFeatureModule> discovered) {
        List<CrossFeatureModule> modules = new ArrayList<>();
        for (CrossFeatureModule module : discovered) {
            if (config.purposes().contains(module.purpose())) {
                modules.add(module);
            }
        }
        return modules;
    }

    /** 把配置里的匹配队列 Redis 导出到系统属性（{@code null} = 清掉，避免上一次调用残留）。 */
    static void exportMatchQueueProperties(CrossServerHostConfig.MatchQueueRedis redis) {
        if (redis == null) {
            System.clearProperty(MatchQueueRedis.PROP_HOST);
            System.clearProperty(MatchQueueRedis.PROP_PORT);
            System.clearProperty(MatchQueueRedis.PROP_DB);
            return;
        }
        System.setProperty(MatchQueueRedis.PROP_HOST, redis.host());
        System.setProperty(MatchQueueRedis.PROP_PORT, Integer.toString(redis.port()));
        System.setProperty(MatchQueueRedis.PROP_DB, Integer.toString(redis.db()));
    }

    /** 把配置里的房间票据 Redis 导出到系统属性（{@code null} = 清掉，避免上一次调用残留）。 */
    static void exportTicketProperties(CrossServerHostConfig.TicketRedis redis) {
        if (redis == null) {
            System.clearProperty(com.zyd.game.rpc.ticket.RoomTicketRedis.PROP_HOST);
            System.clearProperty(com.zyd.game.rpc.ticket.RoomTicketRedis.PROP_PORT);
            System.clearProperty(com.zyd.game.rpc.ticket.RoomTicketRedis.PROP_DB);
            return;
        }
        System.setProperty(com.zyd.game.rpc.ticket.RoomTicketRedis.PROP_HOST, redis.host());
        System.setProperty(com.zyd.game.rpc.ticket.RoomTicketRedis.PROP_PORT, Integer.toString(redis.port()));
        System.setProperty(com.zyd.game.rpc.ticket.RoomTicketRedis.PROP_DB, Integer.toString(redis.db()));
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            // 关闭路径不掩盖主流程结果：真正的失败已经在业务日志里。
        }
    }

    private static void printUsage(PrintStream stream) {
        stream.println("用法：java -cp <crossserver + 玩法 jar + 日志绑定> " + CrossServerBootstrap.class.getName()
                + " [--config=<properties 文件>] [--seconds=<n>]");
        stream.println("  --config=<path>   跨服宿主配置；缺省读当前目录的 config/crossserver.properties"
                + "（发行包的启动脚本正是这样传的）。键表见 crossserver/README.md");
        stream.println("  --seconds=<n>     跑 n 秒后自行关闭（冒烟/自动化）；0 或缺省 = 常驻，等 SIGTERM / Ctrl+C");
        stream.println("  --help            打印本说明");
        stream.println("退出码：0 = 正常关闭；1 = 启动失败（无日志绑定 / 无玩法模块 / 连不上控制面 / 端口占用）；"
                + "2 = 用法或配置错误");
    }

    record Options(Path config, long seconds, boolean help) {

        /**
         * 没给 {@code --config} 时的默认值：部署根下的 {@code config/crossserver.properties}。
         *
         * <p>相对当前目录解析，与发行包脚本 cd 到部署根后传的路径是同一个位置。配置文件不存在时
         * 由 {@link CrossServerHostConfig#load} 报出绝对路径，不会静默跑在默认值上。
         */
        static final Path DEFAULT_CONFIG = Path.of("config", "crossserver.properties");

        static Options parse(String[] args) {
            Path config = null;
            long seconds = 0L;
            boolean help = false;
            List<String> unknown = new ArrayList<>();
            for (String arg : args) {
                if (arg.equals("--help") || arg.equals("-h")) {
                    help = true;
                } else if (arg.startsWith("--config=")) {
                    String value = arg.substring("--config=".length());
                    if (value.isBlank()) {
                        throw new IllegalArgumentException("--config= 后面要给文件路径");
                    }
                    config = Path.of(value);
                } else if (arg.startsWith("--seconds=")) {
                    String value = arg.substring("--seconds=".length());
                    try {
                        seconds = Long.parseLong(value.trim());
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("--seconds=「" + value + "」不是整数");
                    }
                    if (seconds < 0) {
                        throw new IllegalArgumentException("--seconds 不能为负：" + seconds);
                    }
                } else {
                    unknown.add(arg);
                }
            }
            if (!unknown.isEmpty()) {
                throw new IllegalArgumentException("不认识的参数 " + unknown + "（只接受 --config / --seconds / --help）");
            }
            if (!help && config == null) {
                config = DEFAULT_CONFIG;
            }
            return new Options(config, seconds, help);
        }
    }
}
