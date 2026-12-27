package com.zyd.game.crossserver;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.room.core.RoomMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * <b>跨服进程的指标出口</b>：结构化日志（事件名与既有 {@code CrossRoomMetrics} 一致）+ 可选 Micrometer。
 *
 * <h2>双出口</h2>
 * <ul>
 *   <li><b>结构化日志</b>：直接走 {@link LogSink}，事件名如 {@code crossserver.room.created}；
 *       没有配指标端口时这是唯一的观测出口，语义与改造前完全一致。</li>
 *   <li><b>Micrometer</b>：只在进程配了 {@code metrics.port} 时由 {@code CrossServerBootstrap}
 *       注入 {@link MeterRegistry}；所有指标名以 {@code crossserver.} 为前缀（Prometheus 导出为
 *       {@code crossserver_*}），与 mainserver 的 {@code room.*} 等指标不冲突。</li>
 * </ul>
 *
 * <h2>指标清单</h2>
 * <ul>
 *   <li>房间（{@link RoomMetrics}）：{@code crossserver.room.active}（Gauge，建房 +1 / 解散 -1）、
 *       {@code room.created{roomType}}、{@code room.dismissed{roomType,reason}}、
 *       {@code game.started{roomType}}、{@code game.settled{roomType}}、{@code game.duration{roomType}}（Timer）、
 *       {@code cmd.rejected{code}}、{@code trustee.activated}、{@code timer.stale.dropped}；</li>
 *   <li>匹配：{@code match.join{result=matched|queued|rejected}}、{@code match.cancel{result}}、
 *       {@code match.wait{roomType}}（Timer，入队→成桌）、{@code match.table}、
 *       {@code match.claim.conflict}、{@code match.fanout.failed}；</li>
 *   <li>票据：{@code ticket.consumed{result=ok|replayed|expired|invalid|unavailable|...}}；</li>
 *   <li>租约 / 单元：{@code lease.fenced{purpose}}、{@code unit.loaded{purpose}}；</li>
 *   <li>结算回源：{@code settlement.forward{result=done|failed|skipped}}。</li>
 * </ul>
 *
 * <p><b>Prometheus 命名注意</b>：Micrometer 的 Prometheus 命名约定会把计数器末尾的 {@code created}
 * 去掉再加 {@code _total}，所以 {@code crossserver.room.created} 在 {@code /metrics} 里呈现为
 * {@code crossserver_room_total}（与 mainserver 的 {@code room.created} 同一约定）；其余计数器为
 * {@code crossserver_<name>_total}，Timer 为 {@code crossserver_<name>_seconds_*}。
 *
 * <h2>热路径约束</h2>
 * 计数器 / 计时器按「名字 + 标签」缓存，首次遇到才注册；每次调用只有一次 map 查找与原子加法。
 * 观测失败（注册冲突、回调异常）一律吞掉，不得影响房间推进或匹配裁决。
 *
 * <p><b>并发</b>：线程安全（{@link ConcurrentHashMap} + Micrometer 线程安全计量器）。
 */
public final class CrossServerMetrics implements RoomMetrics {

    public static final String EVENT_ROOM_CREATED = "crossserver.room.created";
    public static final String EVENT_ROOM_DISMISSED = "crossserver.room.dismissed";
    public static final String EVENT_GAME_STARTED = "crossserver.game.started";
    public static final String EVENT_GAME_SETTLED = "crossserver.game.settled";
    public static final String EVENT_CMD_REJECTED = "crossserver.cmd.rejected";
    public static final String EVENT_TRUSTEE_ACTIVATED = "crossserver.trustee.activated";
    public static final String EVENT_TIMER_STALE_DROPPED = "crossserver.timer.stale.dropped";
    /** 房间计时器到期任务执行失败（执行器拒绝 / 任务异常）。 */
    public static final String EVENT_TIMER_FAILED = "crossserver.timer.failed";
    public static final String EVENT_TICKET_CONSUMED = "crossserver.ticket.consumed";
    public static final String EVENT_LEASE_FENCED = "crossserver.lease.fenced";
    public static final String EVENT_UNIT_LOADED = "crossserver.unit.loaded";

    /** 指标前缀（与事件名前缀同形，Prometheus 导出为 {@code crossserver_*}）。 */
    public static final String METRIC_PREFIX = "crossserver.";

    public static final String METRIC_ROOM_ACTIVE = METRIC_PREFIX + "room.active";

    private static final LogSink NOOP_SINK = (level, event, fields) -> {
    };

    private final MeterRegistry registry;

    private final LogSink logSink;

    private final LongAdder activeRooms = new LongAdder();

    private final ConcurrentHashMap<String, Counter> counters = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Timer> timers = new ConcurrentHashMap<>();

    /**
     * @param registry 指标注册表；{@code null} = 只写结构化日志（未配 metrics 端口）
     * @param logSink  结构化日志出口；{@code null} = 不写日志
     */
    public CrossServerMetrics(MeterRegistry registry, LogSink logSink) {
        this.registry = registry;
        this.logSink = logSink == null ? NOOP_SINK : logSink;
        if (registry != null) {
            try {
                Gauge.builder(METRIC_ROOM_ACTIVE, activeRooms, LongAdder::sum)
                        .description("当前存活跨服房间数")
                        .register(registry);
            } catch (Throwable ignored) {
                // 观测注册失败不影响业务。
            }
        }
    }

    /** 只写结构化日志的实例（无 Micrometer；测试或未开指标端口的组装用）。 */
    public static CrossServerMetrics logsOnly(LogSink logSink) {
        return new CrossServerMetrics(null, logSink);
    }

    // ------------------------------------------------------------------ RoomMetrics

    @Override
    public void roomCreated(String roomType) {
        logSink.log(LogLevel.INFO, EVENT_ROOM_CREATED, Logs.fields("roomType", roomType));
        activeRooms.increment();
        increment("room.created", 1L, "roomType", roomType);
    }

    @Override
    public void roomDismissed(String roomType, String reason) {
        logSink.log(LogLevel.INFO, EVENT_ROOM_DISMISSED, Logs.fields("roomType", roomType,
                "reason", reason == null ? "" : reason));
        activeRooms.decrement();
        increment("room.dismissed", 1L, "roomType", roomType, "reason", reason == null ? "" : reason);
    }

    @Override
    public void gameStarted(String roomType) {
        logSink.log(LogLevel.INFO, EVENT_GAME_STARTED, Logs.fields("roomType", roomType));
        increment("game.started", 1L, "roomType", roomType);
    }

    @Override
    public void gameSettled(String roomType, long durationMs) {
        logSink.log(LogLevel.INFO, EVENT_GAME_SETTLED, Logs.fields("roomType", roomType,
                "durationMs", durationMs));
        increment("game.settled", 1L, "roomType", roomType);
        record("game.duration", Math.max(0L, durationMs), "roomType", roomType);
    }

    @Override
    public void cmdRejected(int resultConst) {
        logSink.log(LogLevel.DEBUG, EVENT_CMD_REJECTED, Logs.fields("resultConst", resultConst));
        increment("cmd.rejected", 1L, "code", String.valueOf(resultConst));
    }

    @Override
    public void trusteeActivated(int seats) {
        logSink.log(LogLevel.DEBUG, EVENT_TRUSTEE_ACTIVATED, Logs.fields("seats", seats));
        if (seats > 0) {
            increment("trustee.activated", seats);
        }
    }

    @Override
    public void timerStaleDropped() {
        logSink.log(LogLevel.DEBUG, EVENT_TIMER_STALE_DROPPED, Logs.fields());
        increment("timer.stale_dropped", 1L);
    }

    // ------------------------------------------------------------------ 跨服业务（匹配 / 票据 / 租约 / 结算）

    /**
     * 一次票据消费的结论。
     *
     * @param result {@code ok} / {@code replayed} / {@code expired} / {@code invalid} /
     *               {@code unavailable} / {@code not-owner} / {@code room-not-found} / …
     */
    public void ticketConsumed(String result) {
        logSink.log(LogLevel.DEBUG, EVENT_TICKET_CONSUMED, Logs.fields("result", result));
        increment("ticket.consumed", 1L, "result", result);
    }

    /**
     * 一次匹配加入的结果。
     *
     * @param result {@code matched}（凑齐成桌）/ {@code queued}（排队中）/ {@code rejected}（参数或存储不可用）
     */
    public void matchJoined(String result) {
        increment("match.join", 1L, "result", result);
    }

    /**
     * 一次取消匹配的结果。
     *
     * @param result {@code cancelled} / {@code rejected}
     */
    public void matchCancelled(String result) {
        increment("match.cancel", 1L, "result", result);
    }

    /** 一张桌从入队到成桌的等待时长（按成员各记一次）。 */
    public void matchWait(String roomType, long waitMs) {
        record("match.wait", Math.max(0L, waitMs), "roomType", roomType);
    }

    /** 凑成一桌。 */
    public void matchTable() {
        increment("match.table", 1L);
    }

    /** 原子领取失败（被别的匹配器抢先拿走同一批候选人），本单元会重试。 */
    public void matchClaimConflict() {
        increment("match.claim.conflict", 1L);
    }

    /** 向某个成员游戏服推 {@code match.found} 失败。 */
    public void matchFanoutFailed() {
        increment("match.fanout.failed", 1L);
    }

    /** 本单元被 Fence（租约丢失 / 代次被推进）。 */
    public void leaseFenced(String purpose) {
        logSink.log(LogLevel.INFO, EVENT_LEASE_FENCED, Logs.fields("purpose", purpose));
        increment("lease.fenced", 1L, "purpose", purpose);
    }

    /** 一个玩法单元装载完成。 */
    public void unitLoaded(String purpose) {
        logSink.log(LogLevel.INFO, EVENT_UNIT_LOADED, Logs.fields("purpose", purpose));
        increment("unit.loaded", 1L, "purpose", purpose);
    }

    /**
     * 一次结算回源的结果。
     *
     * @param result {@code done}（拿到结论）/ {@code failed}（未知或失败，可重投）/
     *               {@code skipped}（找不到区服或已被 Fence）
     */
    public void settlementForward(String result) {
        increment("settlement.forward", 1L, "result", result);
    }

    // ------------------------------------------------------------------ 内部

    private void increment(String name, long amount, String... tags) {
        if (registry == null) {
            return;
        }
        try {
            counter(name, tags).increment(amount);
        } catch (Throwable ignored) {
            // 观测失败不得影响主流程。
        }
    }

    private void record(String name, long millis, String... tags) {
        if (registry == null) {
            return;
        }
        try {
            timers.computeIfAbsent(cacheKey(name, tags), key -> {
                Timer.Builder builder = Timer.builder(METRIC_PREFIX + name);
                addTags(builder, tags);
                return builder.register(registry);
            }).record(millis, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    private Counter counter(String name, String... tags) {
        return counters.computeIfAbsent(cacheKey(name, tags), key -> {
            Counter.Builder builder = Counter.builder(METRIC_PREFIX + name);
            addTags(builder, tags);
            return builder.register(registry);
        });
    }

    private static void addTags(Counter.Builder builder, String... tags) {
        for (int i = 0; i + 1 < tags.length; i += 2) {
            builder.tag(tags[i], tags[i + 1] == null ? "" : tags[i + 1]);
        }
    }

    private static void addTags(Timer.Builder builder, String... tags) {
        for (int i = 0; i + 1 < tags.length; i += 2) {
            builder.tag(tags[i], tags[i + 1] == null ? "" : tags[i + 1]);
        }
    }

    private static String cacheKey(String name, String... tags) {
        if (tags.length == 0) {
            return name;
        }
        StringBuilder key = new StringBuilder(name);
        for (int i = 0; i + 1 < tags.length; i += 2) {
            key.append('|').append(tags[i]).append('=').append(tags[i + 1] == null ? "" : tags[i + 1]);
        }
        return key.toString();
    }

    /** 当前存活房间数（Gauge 的后备值，测试断言用）。 */
    public long activeRooms() {
        return activeRooms.sum();
    }
}
