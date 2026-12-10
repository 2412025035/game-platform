package com.zyd.game.gameserver.warzone;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.sync.Readiness;
import com.zyd.game.misc.warzone.sync.SyncReport;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;
import com.zyd.game.rpc.warzone.consumer.WarZoneGameServerRole;

/**
 * <b>游戏服侧的战区模块</b>：把「查询客户端 + 游戏服角色」装配成游戏服生命周期里的一段。
 *
 * <p><b>定位</b>：引擎无关的组合根。{@code EngineRuntimeExtension} 只在 {@code init()} /
 * {@code destroy()} 里转调本类 —— 这样「起/停顺序」与「装配」都能在没有引擎的用例里验证
 * （引擎一启动就要配置目录、描述符与端口，用真实引擎测这一段代价过大，而它本来也不依赖引擎）。
 *
 * <p><b>为什么挂在引擎级组合根上而不是新写一个扩展</b>：多一个扩展就要改部署的
 * {@code extension.yaml}，漏配的表现是「模块根本没起，日志里什么都没有」。而那个扩展
 * 是自有引擎上已经被真实登录链验证过的那一个。代价是它从此不只管 user 模块 ——
 * 所以业务逻辑全部留在本类，扩展里只转调，不写装配。
 *
 * <p><b>启动不因「拉不到」而失败</b>：{@link #start} 的首轮拉取是同步的，但传输故障只会让
 * {@link SyncReport.Outcome} 变成 {@code FAILED}（角色继续按间隔重试），<b>不会抛</b>。
 * 理由：发布进程晚起一分钟，不该让游戏服起不来。代价是「模块起来了但还没就绪」是可能的，
 * 所以<b>业务侧起活动前必须问 {@link #readiness(long)}</b>，不要假设「引擎起来了战区就可用了」。
 *
 * <p><b>关闭顺序</b>：先停角色（停刷新线程）再关客户端。反过来的话，刷新线程可能在通道已关之后
 * 再发一次请求，拿到的失败会被记成「发布服务故障」，把一次正常关服写成一次故障。
 *
 * <p><b>并发</b>：{@link #start} 返回后对象即不可变（字段都是 final）；{@link #close()} 可重复调用
 * （{@link AtomicBoolean} 挡住第二次）。读取方法都转调角色，角色本身线程安全。
 */
public final class WarZoneGameModule implements AutoCloseable, WarZoneStatus {

    /** 未配置（{@code -D} 没设）时的一行说明：让「为什么没有战区」在日志里可查。 */
    public static final String EVENT_DISABLED = "warzone.game.disabled";

    /** 模块装配完成（角色自己的 {@code warzone.game.started} 之后）。 */
    public static final String EVENT_STARTED = "warzone.game.module.started";

    public static final String EVENT_STOPPED = "warzone.game.module.stopped";

    private final WarZoneGameConfig config;

    private final WarZoneQueryClient client;

    private final WarZoneGameServerRole role;

    private final LogSink logSink;

    private final AtomicBoolean closed = new AtomicBoolean();

    private WarZoneGameModule(WarZoneGameConfig config, WarZoneQueryClient client, WarZoneGameServerRole role,
                              LogSink logSink) {
        this.config = config;
        this.client = client;
        this.role = role;
        this.logSink = logSink;
    }

    /**
     * 按配置启动：建客户端 → 起角色（首轮同步拉取）→ 打一行带「就绪与否」的启动日志。
     *
     * @param config  配置
     * @param logSink 结构化日志出口（与发布角色同一套事件形状）
     * @return 已启动的模块
     * @throws RuntimeException 客户端建不出来（地址非法等）。传输失败<b>不抛</b> —— 见类注释
     */
    public static WarZoneGameModule start(WarZoneGameConfig config, LogSink logSink) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(logSink, "logSink");
        WarZoneQueryClient client = WarZoneQueryClient.connect(config.host(), config.port(), config.deadlineMs());
        WarZoneGameServerRole role = new WarZoneGameServerRole(client,
                new WarZoneGameServerRole.Config(config.purpose(), config.refreshIntervalMs()), logSink);
        try {
            SyncReport first = role.start();
            logSink.log(first.ready() ? LogLevel.INFO : LogLevel.WARN, EVENT_STARTED, Logs.fields(
                    "purpose", config.purpose(),
                    "host", config.host(),
                    "port", config.port(),
                    "refreshIntervalMs", config.refreshIntervalMs(),
                    "outcome", first.outcome(),
                    "ready", first.ready(),
                    "loadedVersion", role.loadedVersion(),
                    "reason", first.ready() ? "ok" : first.describe()));
            return new WarZoneGameModule(config, client, role, logSink);
        } catch (RuntimeException e) {
            // 启动中途失败：把已经建好的客户端关掉，否则通道会一直挂着（没有引用也就没人关）。
            role.close();
            client.close();
            throw e;
        }
    }

    /**
     * 按系统属性决定「起还是不起」：未配置返回空（只打一行 INFO），配置了但非法则抛。
     *
     * <p><b>为什么非法配置要抛</b>：配置存在说明部署方<b>打算</b>用战区；把它折成「跳过」
     * 会让活动上线时才发现没有战区，而那时离配置改动已经隔了很多天。
     * 抛出去之后由调用方（扩展）记 ERROR —— 见 {@code EngineRuntimeExtension.init()} 里的取舍说明。
     */
    public static Optional<WarZoneGameModule> startIfConfigured(LogSink logSink) {
        Objects.requireNonNull(logSink, "logSink");
        Optional<WarZoneGameConfig> config = WarZoneGameConfig.loadConfigured();
        if (config.isEmpty()) {
            logSink.log(LogLevel.INFO, EVENT_DISABLED, Logs.fields(
                    "reason", "未设置 -D" + WarZoneGameConfig.CONFIG_PATH_PROPERTY + "，本进程不启动战区模块"));
            return Optional.empty();
        }
        return Optional.of(start(config.get(), logSink));
    }

    public WarZoneGameConfig config() {
        return config;
    }

    @Override
    public String purpose() {
        return config.purpose();
    }

    @Override
    public long revision() {
        return client.currentRevision(config.purpose());
    }

    @Override
    public Optional<WarZoneSnapshot> latest() {
        WarZoneQueryClient.SnapshotReply reply = client.latest(config.purpose());
        return reply.ok() ? Optional.ofNullable(reply.snapshot()) : Optional.empty();
    }

    @Override
    public Optional<WarZoneSnapshot> effectiveAt(long atMs) {
        WarZoneQueryClient.SnapshotReply reply = client.snapshotAt(config.purpose(), atMs);
        return reply.ok() ? Optional.ofNullable(reply.snapshot()) : Optional.empty();
    }

    @Override
    public long refreshCount() {
        return role.refreshCount();
    }

    @Override
    public long failedRefreshCount() {
        return role.failedRefreshCount();
    }

    /** 就绪判定：能回答 / 不能回答 + 为什么。业务侧起活动前先问这一句。 */
    @Override
    public Readiness readiness(long atMs) {
        return role.readiness(atMs);
    }

    /**
     * {@code atMs} 时刻生效的快照（只读本地，不做 I/O）。
     *
     * @throws WarZoneNotPublishedException 本地没有覆盖该时刻的版本
     */
    public WarZoneSnapshot snapshotAt(long atMs) {
        return role.snapshotAt(atMs);
    }

    /**
     * 某个服在 {@code atMs} 的战区归属。
     *
     * @return 该服被排除时返回 {@code null}（合法结果）
     * @throws WarZoneNotPublishedException 本地没有覆盖该时刻的版本
     */
    public WarZoneRef warZoneOf(long atMs, int zoneId) {
        return role.warZoneOf(atMs, zoneId);
    }

    /** 本地已加载的最大版本号；一份都没有返回 0。 */
    public long loadedVersion() {
        return role.loadedVersion();
    }

    /** 角色本体（运维核对 / 用例断言用；业务代码请走上面几个方法）。 */
    public WarZoneGameServerRole role() {
        return role;
    }

    /** 先停角色再关客户端；可重复调用。 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        role.close();
        client.close();
        logSink.log(LogLevel.INFO, EVENT_STOPPED, Logs.fields(
                "purpose", config.purpose(),
                "refreshCount", role.refreshCount(),
                "failedRefreshCount", role.failedRefreshCount(),
                "loadedVersion", role.loadedVersion()));
    }
}
