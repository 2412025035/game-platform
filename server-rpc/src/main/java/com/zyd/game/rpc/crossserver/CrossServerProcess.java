package com.zyd.game.rpc.crossserver;

import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.warzone.consumer.WarZoneCrossServerModule;
import com.zyd.game.rpc.warzone.publish.Slf4jLogSink;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * <b>跨服进程入口</b>：形态类似 mainserver，但<b>不对接游戏用户</b> —— 没有会话、没有登录，
 * 只处理来自 mainserver 的跨服请求。
 *
 * <p><b>它做什么</b>：读配置 → 按固定的版本拉一次战区快照（{@link WarZoneCrossServerModule}）→
 * 用 {@link CrossServerRouting} 把业务处理器包成带路由的互调处理器、交给 {@link PeerCallServer} 起 gRPC
 * → 等信号 → 逆序关闭。<b>业务操作由 {@link CrossServerOperations} 在启动前登记</b>
 * （业务模块自己写一个 {@code main}：先登记、再转调本类的 {@code main}），本类只额外加一个诊断操作
 * {@value #OPERATION_INFO}。登记表在端口起来之后封存（晚登记不会生效，见该类 javadoc）。
 *
 * <p><b>为什么「固定版本」是启动参数而不是运行时协商</b>：跨服一旦按某个版本开局，就不该在运行中换版本 ——
 * 换了会出现「上半场按 A 版本匹配、下半场按 B 版本发奖」，而两边都不报错。要换版本就重启进程，
 * 那是一个可见的决定。
 *
 * <p><b>启动期失败一律响亮</b>：
 * <ul>
 *   <li>没有 slf4j 绑定 → 拒绝启动（常驻进程唯一的观测出口是结构化日志）；</li>
 *   <li>版本不存在 / 连不上发布服务 → 退出码 1（前者改配置，后者查链路 —— 两者的异常类型不同，
 *       见 {@link WarZoneCrossServerModule#pin}）；</li>
 *   <li>端口占用 → 退出码 1。</li>
 * </ul>
 *
 * <p><b>为什么这里直写 {@code System.out}（不是漏改）</b>：{@code READY} / {@code STOPPED} 是
 * <b>给脚本与自动化解析的</b>协议行（仓库约定的例外之一：协议与数据通道）。
 * 框架日志走 appender，部署里可能落文件，脚本不能依赖它。
 *
 * <p><b>关闭顺序</b>：先关 gRPC（不再接新调用）再关模块（释放查询通道）。
 * 反过来的话，正在处理的请求会在路由阶段撞上一个已关闭的客户端。
 *
 * <p><b>并发</b>：单线程 main；关闭只发生在两条路径（shutdown hook / main 自己），
 * {@link AtomicBoolean} 保证只执行一次。
 */
public final class CrossServerProcess {

    /** 给脚本解析的就绪行前缀；改它等于改协议。 */
    static final String READY_PREFIX = "[CrossServer] READY ";

    static final String STOPPED_PREFIX = "[CrossServer] STOPPED ";

    /** 内置诊断操作：返回这次路由的结论（不依赖任何业务处理器）。 */
    static final String OPERATION_INFO = "warzone.info";

    private static final int EXIT_OK = 0;

    private static final int EXIT_STARTUP_FAILED = 1;

    private static final int EXIT_USAGE = 2;

    private CrossServerProcess() {
    }

    /**
     * 进程入口。
     *
     * @param args {@code --config=<properties>}（必需）、{@code --seconds=<n>}（可选）、{@code --help}
     */
    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != EXIT_OK) {
            System.exit(code);
        }
    }

    /**
     * 可测的运行体：不调 {@code System.exit}，输出走传入的流。
     *
     * @return 退出码：0 = 正常关闭；1 = 启动失败；2 = 用法或配置错误
     */
    static int run(String[] args, PrintStream out, PrintStream err) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            err.println("[CrossServer] " + e.getMessage());
            printUsage(err);
            return EXIT_USAGE;
        }
        if (options.help()) {
            printUsage(out);
            return EXIT_OK;
        }

        CrossServerProcessConfig config;
        try {
            config = CrossServerProcessConfig.load(options.config());
        } catch (java.io.UncheckedIOException e) {
            err.println("[CrossServer] " + e.getMessage());
            return EXIT_USAGE;
        } catch (IllegalArgumentException e) {
            err.println("[CrossServer] 配置不可用：" + e.getMessage());
            return EXIT_USAGE;
        }

        if (!Slf4jLogSink.bindingPresent()) {
            err.println("[CrossServer] 没有 slf4j 绑定，拒绝启动：跨服请求的结论与失败原因都在结构化日志里，"
                    + "没有绑定时它们全部进 NOP。把 log4j-slf4j2-impl / logback / slf4j-simple 之一加到 classpath。");
            return EXIT_STARTUP_FAILED;
        }

        WarZoneCrossServerModule warzone;
        try {
            warzone = WarZoneCrossServerModule.pin(new WarZoneCrossServerModule.Config(config.purpose(),
                    config.publishHost(), config.publishPort(), config.pinnedVersion(), config.deadlineMs()),
                    new Slf4jLogSink());
        } catch (RuntimeException e) {
            // 版本不存在（IllegalStateException）与连不上（传输异常）在这里都让进程起不来，
            // 但消息里能分清是哪种 —— 这正是 pin 不把两者折成一种的理由。
            err.println("[CrossServer] 启动失败（purpose=" + config.purpose() + "，pinnedVersion="
                    + config.pinnedVersion() + "）：" + e.getClass().getSimpleName() + " - " + e.getMessage());
            return EXIT_STARTUP_FAILED;
        }

        // 业务操作由 CrossServerOperations 登记（进程启动前）；本类只加内置诊断操作。
        Map<String, CrossServerHandler> handlers = new LinkedHashMap<>(CrossServerOperations.snapshot());
        handlers.put(OPERATION_INFO, call -> ("zone=" + call.requestContext().getOrDefault(
                WarZoneCrossServerRouter.CONTEXT_ZONE_ID, "?")
                + ";group=" + call.shardId()
                + ";version=" + call.route().context().getOrDefault(
                        WarZoneCrossServerRouter.CONTEXT_SNAPSHOT_VERSION, "?")
                + ";period=" + call.route().context().getOrDefault("period_key", "?"))
                .getBytes(StandardCharsets.UTF_8));

        RpcServer server;
        try {
            server = RpcServer.start(config.listenPort(),
                    new PeerCallServer(CrossServerRouting.wrap(new WarZoneCrossServerRouter(warzone), handlers))
                            .bind());
        } catch (RuntimeException e) {
            err.println("[CrossServer] 监听端口失败（listenPort=" + config.listenPort() + "）：" + e);
            warzone.close();
            return EXIT_STARTUP_FAILED;
        }
        // 服务定义已经固定：再登记不会生效，所以从这里开始拒绝登记（见 CrossServerOperations 的 javadoc）。
        CrossServerOperations.seal();
        out.println(READY_PREFIX + "purpose=" + config.purpose() + " listenPort=" + server.port()
                + " pinnedVersion=" + warzone.pinnedVersion() + " periodKey=" + warzone.periodKey()
                + " digest=" + warzone.digest() + " operations=" + String.join(",", handlers.keySet()));

        AtomicBoolean closed = new AtomicBoolean();
        Runnable closeOnce = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            // 先关 gRPC（不再接新调用）再关模块（释放查询通道）：反过来的话，
            // 正在处理的请求会在路由阶段撞上一个已关闭的客户端。
            server.close();
            CrossServerOperations.unseal();
            warzone.close();
            out.println(STOPPED_PREFIX + "purpose=" + config.purpose() + " pinnedVersion="
                    + warzone.pinnedVersion());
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
            removeHook(hook);
        }
        return EXIT_OK;
    }

    private static void removeHook(Thread hook) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException e) {
            // JVM 已经在关闭（信号路径）：hook 正在跑或即将跑，closeOnce 会挡住第二次关闭。
        }
    }

    private static void printUsage(PrintStream stream) {
        stream.println("用法：java -cp <server-rpc + 依赖 + 日志绑定> " + CrossServerProcess.class.getName()
                + " --config=<properties 文件> [--seconds=<n>]");
        stream.println("  --config=<path>   必需。跨服进程配置；键表见 server-rpc/README.md §11");
        stream.println("  --seconds=<n>     跑 n 秒后自行关闭（冒烟/自动化）；0 或缺省 = 常驻，等 SIGTERM / Ctrl+C");
        stream.println("  --help            打印本说明");
        stream.println("退出码：0 = 正常关闭；1 = 启动失败（无日志绑定 / 版本钉不上 / 连不上发布服务 / 端口占用）；"
                + "2 = 用法或配置错误");
    }

    /** 命令行参数。 */
    private record Options(java.nio.file.Path config, long seconds, boolean help) {

        private static Options parse(String[] args) {
            java.nio.file.Path config = null;
            long seconds = 0L;
            boolean help = false;
            java.util.List<String> unknown = new java.util.ArrayList<>();
            for (String arg : args) {
                if (arg.equals("--help") || arg.equals("-h")) {
                    help = true;
                } else if (arg.startsWith("--config=")) {
                    String value = arg.substring("--config=".length());
                    if (value.isBlank()) {
                        throw new IllegalArgumentException("--config= 后面要给文件路径");
                    }
                    config = java.nio.file.Path.of(value);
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
                throw new IllegalArgumentException("缺少 --config=<properties 文件>");
            }
            return new Options(config, seconds, help);
        }
    }
}
