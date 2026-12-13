package com.zyd.game.crossserver;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.zyd.game.rpc.warzone.PlacementControlClient;
import com.zyd.game.rpc.warzone.PlacementQueryClient;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;
import com.zyd.game.rpc.warzone.publish.Slf4jLogSink;

/**
 * 跨服进程入口。
 *
 * <p><b>玩法模块从哪来</b>：{@link ServiceLoader}。每个玩法在自己的 jar 里放
 * {@code META-INF/services/com.zyd.game.crossserver.CrossFeatureModule}。
 * 用 ServiceLoader 而不是配置类名，是为了让「部署了哪个 jar」直接决定「装了哪个玩法」——
 * 类名写在配置里的话，拼错的表现是启动期 {@code ClassNotFoundException}，
 * 而漏掉一个玩法的表现是运行期 {@code UNSUPPORTED}。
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

        List<CrossFeatureModule> modules = new ArrayList<>();
        for (CrossFeatureModule module : ServiceLoader.load(CrossFeatureModule.class)) {
            modules.add(module);
        }
        if (modules.isEmpty()) {
            err.println("[CrossServerHost] 一个玩法模块都没找到：检查各玩法 jar 的 "
                    + "META-INF/services/com.zyd.game.crossserver.CrossFeatureModule");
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
            return EXIT_STARTUP_FAILED;
        }

        AtomicBoolean closed = new AtomicBoolean();
        CrossServerHost startedHost = host;
        PlacementQueryClient queryClient = query;
        PlacementControlClient controlClient = control;
        WarZoneQueryClient warzoneClient = warZoneQuery;
        PeerGameServerGateway gatewayClient = gateway;
        Runnable closeOnce = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            closeQuietly(startedHost);
            closeQuietly(gatewayClient);
            closeQuietly(queryClient);
            closeQuietly(controlClient);
            closeQuietly(warzoneClient);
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
