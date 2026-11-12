package com.zyd.game.rpc.warzone.consumer;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;

/**
 * <b>跨服角色的装配与生命周期</b>：把「查询客户端 + 钉死版本的跨服角色」装成一段可启停的东西。
 *
 * <p><b>与 {@link WarZoneCrossServerRole} 的分工</b>：角色只做「按版本查一次 → 之后只在内存里路由」，
 * 它<b>不持有连接</b>（javadoc 里写明了）。本类补上另一半：谁创建客户端、钉版本失败时谁来关它、
 * 关的时候先关谁。这些是「装错了不报错、只在跑起来之后慢慢漏」的地方 ——
 * 例如钉版本失败却把客户端留着，表现是通道一直挂着而没人持有它。
 *
 * <p><b>为什么放在 {@code server-rpc} 而不是某个进程模块</b>：跨服进程目前还不存在（平台里只有游戏服）。
 * 把「装配 + 生命周期」留在这个层里，等进程形态定了之后，进程只需要解析自己的配置再调 {@link #pin}；
 * 反过来把它写进某个具体进程，将来那个进程一变就要搬一遍。
 *
 * <p><b>失败语义（两种失败必须分开）</b>：
 * <ul>
 *   <li>版本不存在 / 用途从未发布 → {@link IllegalStateException}（{@link WarZoneCrossServerRole#pin} 抛），
 *       意思是「配置的版本号错了」，要改配置；</li>
 *   <li>连不上发布服务 → 传输异常（{@code StatusRuntimeException}）原样抛出，意思是「网络/服务问题」，
 *       要查链路。<b>不折成前一种</b> —— 折了会让运维去改一个本来正确的版本号。</li>
 * </ul>
 *
 * <p><b>关闭之后钉死的快照仍然可用</b>：{@link #close()} 只释放通道（跨服做完在途工作可能还要用
 * 这份快照）。这是有意的：把「连接」与「数据」分开，关服不会让正在结算的那批消息突然找不到战区。
 *
 * <p><b>并发</b>：构造后不可变；{@link #close()} 可重复调用（{@link AtomicBoolean}）。
 */
public final class WarZoneCrossServerModule implements AutoCloseable {

    /** 装配完成（角色的 {@code warzone.crossserver.pinned} 之后）。 */
    public static final String EVENT_STARTED = "warzone.crossserver.module.started";

    public static final String EVENT_STOPPED = "warzone.crossserver.module.stopped";

    /**
     * 装配参数。
     *
     * @param purpose       用途（必须与发布侧一致）
     * @param host          发布服务地址
     * @param port          发布服务 gRPC 端口
     * @param pinnedVersion 要钉死的版本号（{@code > 0}；0 表示「由存储分配」，不是可钉的版本）
     * @param deadlineMs    单次 RPC 超时
     */
    public record Config(String purpose, String host, int port, long pinnedVersion, long deadlineMs) {

        public Config {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(host, "host");
            if (purpose.isBlank()) {
                throw new IllegalArgumentException("purpose 不能为空");
            }
            if (host.isBlank()) {
                throw new IllegalArgumentException("host 不能为空");
            }
            if (port <= 0 || port > 65535) {
                throw new IllegalArgumentException("port 越界（1..65535）：" + port);
            }
            if (pinnedVersion <= 0) {
                throw new IllegalArgumentException("pinnedVersion 必须为正（0 是「由存储分配」的占位值）："
                        + pinnedVersion);
            }
            if (deadlineMs <= 0) {
                throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
            }
        }
    }

    private final Config config;

    private final WarZoneQueryClient client;

    private final WarZoneCrossServerRole role;

    private final LogSink logSink;

    private final AtomicBoolean closed = new AtomicBoolean();

    private WarZoneCrossServerModule(Config config, WarZoneQueryClient client, WarZoneCrossServerRole role,
                                     LogSink logSink) {
        this.config = config;
        this.client = client;
        this.role = role;
        this.logSink = logSink;
    }

    /**
     * 建客户端 → 按版本钉死 → 打一行装配日志。
     *
     * @param config  参数
     * @param logSink 日志出口（钉版本必须留痕：事后核对「跨服当时用的哪一版」只能靠它）
     * @return 已装配的模块
     * @throws IllegalStateException 该版本不存在 / 用途从未发布（配置错）
     * @throws RuntimeException      传输失败原样抛出（{@code StatusRuntimeException}）
     */
    public static WarZoneCrossServerModule pin(Config config, LogSink logSink) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(logSink, "logSink");
        WarZoneQueryClient client = WarZoneQueryClient.connect(config.host(), config.port(), config.deadlineMs());
        WarZoneCrossServerRole role;
        try {
            role = WarZoneCrossServerRole.pin(client, config.purpose(), config.pinnedVersion(), logSink);
        } catch (RuntimeException e) {
            // 钉不上就把客户端关掉：否则通道挂着而没有任何人持有它（既不报错也不回收）。
            client.close();
            throw e;
        }
        logSink.log(LogLevel.INFO, EVENT_STARTED, Logs.fields(
                "purpose", config.purpose(),
                "host", config.host(),
                "port", config.port(),
                "snapshotVersion", role.snapshotVersion(),
                "periodKey", role.periodKey(),
                "digest", role.digest(),
                "memberCount", role.members().size()));
        return new WarZoneCrossServerModule(config, client, role, logSink);
    }

    public Config config() {
        return config;
    }

    /** 钉死的版本号。 */
    public long pinnedVersion() {
        return role.snapshotVersion();
    }

    /** 钉死版本的周期键。 */
    public String periodKey() {
        return role.periodKey();
    }

    /** 钉死版本的摘要（跨进程比对用）。 */
    public String digest() {
        return role.digest();
    }

    /** 全部成员 zoneId（升序）。 */
    public List<Integer> members() {
        return role.members();
    }

    /** 路由（带版本号）。 */
    public WarZoneCrossServerRole.Route route(int zoneId) {
        return role.route(zoneId);
    }

    /**
     * 校验消息携带的版本是否与本模块钉死的一致。
     *
     * @throws IllegalStateException 不一致（<b>不自动跟随</b>：同一活动跨版本且两边都不报错，是最难查的形态）
     */
    public void verifyVersion(long messageVersion) {
        role.verifyVersion(messageVersion);
    }

    /** 角色本体（诊断/用例用）。 */
    public WarZoneCrossServerRole role() {
        return role;
    }

    /** 释放通道；<b>钉死的快照仍然可用</b>（在途工作还要用）。可重复调用。 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        client.close();
        logSink.log(LogLevel.INFO, EVENT_STOPPED, Logs.fields(
                "purpose", config.purpose(),
                "snapshotVersion", role.snapshotVersion(),
                "digest", role.digest()));
    }
}
