package com.zyd.game.gameserver.crossserver;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.rpc.crossserver.CrossServerClient;

/**
 * <b>游戏服侧的跨服网关</b>：持有到跨服进程的连接，把「一次跨服调用」发出去并解回结论。
 *
 * <p><b>定位</b>：引擎无关的装配层。{@code CrossServerGatewayExtension} 只在 {@code init()} /
 * {@code destroy()} 里转调本类 —— 与 {@code WarZoneGameModule} 同一套路（那边管战区快照，
 * 这边管跨服调用）。
 *
 * <p><b>它做什么 / 不做什么</b>：只做「连接生命周期 + 一行调用」。<b>不做</b>重试、不做超时重发、
 * 不判断业务语义 —— 跨服操作可能不幂等（发奖、扣资源），自动重试会让一次超时变成两次副作用。
 * 「哪类用户请求算跨服、失败怎么处置」由业务决定，本类只把结论（{@link CrossServerClient.Reply}）
 * 原样交出去。
 *
 * <p><b>建网关不等于连上了</b>：gRPC 通道是惰性连接，第一次 {@link #call} 才会发现连不上（抛传输异常）。
 * 所以启动日志只说明「配好了」，不说明「跨服可达」—— 不要在启动期用它判断对端存活。
 *
 * <p><b>默认关闭</b>：{@code -Dcom.zyd.game.crossserver.clientConfigPath} 未设置时不创建网关，
 * 只打一行 INFO（{@link #EVENT_DISABLED}）。
 *
 * <p><b>并发</b>：构造后不可变；{@link #call} 线程安全（客户端本身线程安全）；{@link #close()} 可重复调用。
 */
public final class CrossServerGateway implements AutoCloseable {

    /** 未配置时的一行说明：让「为什么跨服调用不可用」在日志里可查。 */
    public static final String EVENT_DISABLED = "warzone.crossserver.client.disabled";

    public static final String EVENT_STARTED = "warzone.crossserver.client.started";

    public static final String EVENT_STOPPED = "warzone.crossserver.client.stopped";

    private final CrossServerGatewayConfig config;

    private final CrossServerClient client;

    private final LogSink logSink;

    private final AtomicBoolean closed = new AtomicBoolean();

    private CrossServerGateway(CrossServerGatewayConfig config, CrossServerClient client, LogSink logSink) {
        this.config = config;
        this.client = client;
        this.logSink = logSink;
    }

    /**
     * 建网关（只建通道，不连）。
     *
     * @param config  配置
     * @param logSink 日志出口
     * @return 网关
     */
    public static CrossServerGateway start(CrossServerGatewayConfig config, LogSink logSink) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(logSink, "logSink");
        CrossServerClient client = CrossServerClient.connect(config.host(), config.port(), config.deadlineMs());
        logSink.log(LogLevel.INFO, EVENT_STARTED, Logs.fields(
                "purpose", config.purpose(),
                "host", config.host(),
                "port", config.port(),
                "deadlineMs", config.deadlineMs()));
        return new CrossServerGateway(config, client, logSink);
    }

    /**
     * 按系统属性决定「建还是不建」：未配置返回空（只打一行 INFO），配置了但非法则抛。
     *
     * <p><b>为什么非法配置要抛</b>：配置存在说明部署方<b>打算</b>用跨服；把它折成「跳过」
     * 会让业务上线时才发现跨服不可用，而那时离配置改动已经隔了很多天。抛出去由调用方记 ERROR。
     */
    public static Optional<CrossServerGateway> startIfConfigured(LogSink logSink) {
        Objects.requireNonNull(logSink, "logSink");
        Optional<CrossServerGatewayConfig> config = CrossServerGatewayConfig.loadConfigured();
        if (config.isEmpty()) {
            logSink.log(LogLevel.INFO, EVENT_DISABLED, Logs.fields(
                    "reason", "未设置 -D" + CrossServerGatewayConfig.CONFIG_PATH_PROPERTY + "，本进程不启用跨服调用"));
            return Optional.empty();
        }
        return Optional.of(start(config.get(), logSink));
    }

    public CrossServerGatewayConfig config() {
        return config;
    }

    public String purpose() {
        return config.purpose();
    }

    /**
     * 发一次跨服调用（<b>不校验版本</b>，只用于诊断；业务请求应当带版本）。
     *
     * @param zoneId    发起方的服
     * @param operation 操作名
     * @param payload   负载；{@code null} 视为空
     * @return 服务端的结论（状态 + 版本 + 路由组 + 负载 + 说明）
     * @throws io.grpc.StatusRuntimeException 传输故障（没拿到结论 —— 与「拿到了结论」处置不同）
     */
    public CrossServerClient.Reply call(int zoneId, String operation, byte[] payload) {
        return call(0L, zoneId, operation, payload);
    }

    /**
     * 发一次带版本的跨服调用。
     *
     * @param snapshotVersion 调用方钉的版本（{@code 0} = 不校验）；业务请求应当带本节点已加载的版本
     * @param zoneId          发起方的服
     * @param operation       操作名
     * @param payload         负载；{@code null} 视为空
     * @return 服务端的结论
     * @throws io.grpc.StatusRuntimeException 传输故障
     */
    public CrossServerClient.Reply call(long snapshotVersion, int zoneId, String operation, byte[] payload) {
        return client.call(config.purpose(), snapshotVersion, zoneId, operation, payload);
    }

    /** 客户端本体（诊断/用例用；业务请走 {@link #call}）。 */
    public CrossServerClient client() {
        return client;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        client.close();
        logSink.log(LogLevel.INFO, EVENT_STOPPED, Logs.fields("purpose", config.purpose(),
                "host", config.host(), "port", config.port()));
    }
}
