package com.zyd.game.gameserver.peer;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerResult;

/**
 * <b>游戏服作为互调服务端</b>：把 {@link PeerOperations} 里登记的操作挂到 gRPC 端口上，
 * 让别的进程（跨服 / GM / 将来的登录服）按操作名调进来。
 *
 * <p><b>为什么游戏服也要能「被调」</b>（用户 2026-11-09 口径 2）：方向不固定 ——
 * mainserver → 跨服、跨服 → mainserver、GM → mainserver 都用同一套调用机制。
 * 客户端侧是 {@code gameserver.crossserver.CrossServerGateway}，服务端侧就是本类；
 * 两侧共用 {@code server-rpc} 的 {@code peer} 协议（操作名 + 上下文 + 字节负载）。
 *
 * <p><b>只内置一个诊断操作</b>（{@value PeerOperations#OPERATION_INFO}，返回
 * {@code operations=…;port=…}）：业务操作由各业务模块通过 {@link PeerOperations} 登记 ——
 * 本类不认识任何业务概念，与跨服进程的 {@code PeerCallServer} 同一定位。
 *
 * <p><b>启动期失败一律响亮</b>：端口占用 / 配置非法 → 抛。由 {@code EngineRuntimeExtension} 记 ERROR
 * 并继续启动（登录不受影响，但本进程不提供互调服务）—— 「进程起不来」和「少一个可选能力」
 * 是两件事，这里选后者。
 *
 * <p><b>关闭顺序</b>：先停监听（不再接新调用，等在途调用完成）<b>再</b>解封操作表。反过来的话，
 * 关停窗口里登记的操作会「登记成功但永远不会被分发」—— 正是 {@link PeerOperations} 拒绝的那类静默失败。
 *
 * <p><b>并发</b>：构造后不可变；处理器表在构造时固定（{@link PeerOperations} 之后被 seal），
 * 处理器自身必须线程安全（会被不同会话的 lane 并发调用）；{@link #close()} 可重复调用。
 */
public final class PeerService implements AutoCloseable {

    /** 未配置时的一行说明：让「为什么本进程不接受互调调用」在日志里可查。 */
    public static final String EVENT_DISABLED = "peer.service.disabled";

    public static final String EVENT_STARTED = "peer.service.started";

    public static final String EVENT_STOPPED = "peer.service.stopped";

    private final PeerServiceConfig config;

    private final RpcServer server;

    /**
     * 启动时记下的实际端口。
     *
     * <p><b>为什么不用 {@code server.port()} 现取</b>：gRPC 的 {@code Server.getPort()} 在服务终止后抛
     * {@code IllegalStateException: Already terminated}（2026-11-09 实测）—— 而关闭日志与
     * {@link #close()} 的幂等路径都在终止之后，现取会让「关服」变成异常。
     */
    private final int port;

    private final Set<String> operations;

    private final LogSink logSink;

    private final AtomicBoolean closed = new AtomicBoolean();

    private PeerService(PeerServiceConfig config, RpcServer server, int port, Set<String> operations,
                        LogSink logSink) {
        this.config = config;
        this.server = server;
        this.port = port;
        this.operations = Set.copyOf(operations);
        this.logSink = logSink;
    }

    /**
     * 起服务：把已登记的操作 + 诊断操作挂到配置的端口上。
     *
     * @param config  配置（端口）
     * @param logSink 日志出口
     * @return 已启动的服务
     * @throws RuntimeException 端口占用 / 绑定失败（消息里带端口）
     */
    public static PeerService start(PeerServiceConfig config, LogSink logSink) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(logSink, "logSink");

        Map<String, PeerCallHandler> handlers = new LinkedHashMap<>(PeerOperations.snapshot());
        Set<String> names = new TreeSet<>(handlers.keySet());
        names.add(PeerOperations.OPERATION_INFO);
        String operationList = String.join(",", names);

        // 端口要等服务起来才知道（配置 0 时由系统分配），而诊断操作要报它 —— 用一个可变的格子：
        // 处理器只在启动之后才会被调用，所以读到的一定是实际端口。
        AtomicInteger actualPort = new AtomicInteger(-1);
        handlers.put(PeerOperations.OPERATION_INFO, call -> PeerResult.of(("operations=" + operationList
                + ";port=" + actualPort.get()).getBytes(StandardCharsets.UTF_8)));

        PeerCallServer callServer = new PeerCallServer(handlers);
        RpcServer rpc = RpcServer.start(config.listenPort(), callServer.bind());
        actualPort.set(rpc.port());
        // 服务定义已经固定：再登记不会生效，所以从这里开始拒绝登记（见 PeerOperations 的 javadoc）。
        PeerOperations.seal();
        logSink.log(LogLevel.INFO, EVENT_STARTED, Logs.fields(
                "listenPort", rpc.port(), "operations", operationList));
        return new PeerService(config, rpc, rpc.port(), callServer.operations(), logSink);
    }

    /**
     * 按系统属性决定「起还是不起」：未配置返回空（只打一行 INFO），配置了但非法则抛。
     *
     * <p><b>为什么非法配置要抛</b>：配置存在说明部署方<b>打算</b>让本进程接受互调调用；
     * 折成「跳过」会让对端一直拿到 {@code UNAVAILABLE}，而本进程日志里只有「未启用」。
     */
    public static Optional<PeerService> startIfConfigured(LogSink logSink) {
        Objects.requireNonNull(logSink, "logSink");
        Optional<PeerServiceConfig> config = PeerServiceConfig.loadConfigured();
        if (config.isEmpty()) {
            logSink.log(LogLevel.INFO, EVENT_DISABLED, Logs.fields("reason",
                    "未设置 -D" + PeerServiceConfig.CONFIG_PATH_PROPERTY + "，本进程不接受互调调用"));
            return Optional.empty();
        }
        return Optional.of(start(config.get(), logSink));
    }

    public PeerServiceConfig config() {
        return config;
    }

    /** 实际监听端口（配置 {@code 0} 时是系统分配的）。关闭之后仍返回启动时那个值。 */
    public int port() {
        return port;
    }

    /** 实际生效的操作名（含诊断操作；诊断/排障用）。 */
    public Set<String> operations() {
        return operations;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // 先停监听（不再接新调用，等在途调用完成）再解封：反过来的话，关停窗口里登记的操作
        // 会「登记成功但永远不会被分发」。
        server.close();
        PeerOperations.unseal();
        logSink.log(LogLevel.INFO, EVENT_STOPPED, Logs.fields("listenPort", port));
    }
}
