package com.zyd.game.gameserver.monitor;

import com.zyd.game.misc.room.core.RoomMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * <b>{@link RoomMetrics} 的生产实现</b>：把房间框架事件接进 Micrometer（设计 §10）。
 *
 * <h2>指标清单</h2>
 * <ul>
 *   <li>{@code room.active}：当前存活房间数（Gauge，读 {@link #bindActiveRooms} 注入的
 *       {@code RoomManager::roomCount}；有开有关，<b>不是</b> Counter）；</li>
 *   <li>{@code room.created} / {@code room.dismissed}（标签 {@code roomType} / {@code reason}）；</li>
 *   <li>{@code game.started} / {@code game.settled}（标签 {@code roomType}）；</li>
 *   <li>{@code game.duration}（Timer，标签 {@code roomType}，只记 count/sum）；</li>
 *   <li>{@code cmd.rejected}（标签 {@code code} = {@code resultConst}）；</li>
 *   <li>{@code trustee.activated}（按座位累计）；{@code timer.stale_dropped}。</li>
 * </ul>
 *
 * <h2>热路径约束</h2>
 * 回调在房间 actor 串行上下文里执行。Counter / Timer 按标签组合缓存，首次遇到才注册；
 * 之后每次调用只有一次 {@link ConcurrentHashMap#get} 与一次原子加法，不拼字符串。
 * 观测失败不能影响房间推进：所有回调吞掉异常。
 *
 * <h2>未启用指标时</h2>
 * {@code RoomExtension} 在 {@link MetricsRuntime#current()} 为空时用 {@link RoomMetrics#NOOP}，
 * 不创建本类，也不注册任何 Meter。
 */
public final class MicrometerRoomMetrics implements RoomMetrics {

    private final MeterRegistry registry;

    /**
     * 缓存键：metric 名 + 标签值（避免每次调用拼 tags 数组与查表）。
     */
    private final ConcurrentHashMap<String, Counter> counters = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Timer> durations = new ConcurrentHashMap<>();

    public MicrometerRoomMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 绑定存活房间数 Gauge（在 {@code RoomManager} 构造之后调用一次）。
     *
     * @param activeRooms 存活房间数供应器（{@code RoomManager::roomCount}）
     */
    public void bindActiveRooms(LongSupplier activeRooms) {
        Gauge.builder("room.active", activeRooms, LongSupplier::getAsLong)
                .description("当前存活房间数")
                .register(registry);
    }

    @Override
    public void roomCreated(String roomType) {
        try {
            counter("room.created", "建房成功", "roomType", roomType).increment();
        } catch (Throwable ignored) {
            // 观测失败不得影响建房。
        }
    }

    @Override
    public void roomDismissed(String roomType, String reason) {
        try {
            counter("room.dismissed", "房间解散（按原因）", "roomType", roomType,
                    "reason", reason == null ? "" : reason).increment();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void gameStarted(String roomType) {
        try {
            counter("game.started", "开局成功", "roomType", roomType).increment();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void gameSettled(String roomType, long durationMs) {
        try {
            Timer timer = durations.computeIfAbsent(roomType, type -> Timer.builder("game.duration")
                    .description("单局时长（从 onStart 成功到 settle）")
                    .tag("roomType", type)
                    .register(registry));
            timer.record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
            counter("game.settled", "一局结算", "roomType", roomType).increment();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void cmdRejected(int resultConst) {
        try {
            counter("cmd.rejected", "玩家操作被框架拒绝（按错误码）", "code", String.valueOf(resultConst))
                    .increment();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void trusteeActivated(int seats) {
        try {
            if (seats <= 0) {
                return;
            }
            Counter counter = counters.computeIfAbsent("trustee.activated", key -> Counter.builder("trustee.activated")
                    .description("离线座位超过宽限转为托管（按座位累计）")
                    .register(registry));
            counter.increment(seats);
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void timerStaleDropped() {
        try {
            counter("timer.stale_dropped", "陈旧计时器到期被丢弃（代数不匹配）").increment();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    private Counter counter(String name, String description, String... tags) {
        StringBuilder key = new StringBuilder(name);
        for (int i = 0; i + 1 < tags.length; i += 2) {
            key.append('|').append(tags[i]).append('=').append(tags[i + 1]);
        }
        return counters.computeIfAbsent(key.toString(), k -> Counter.builder(name)
                .description(description)
                .tags(tags)
                .register(registry));
    }
}
