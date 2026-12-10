package com.zyd.game.gameserver.zone.placement;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * <b>归属/路由的计数出口</b>：P0 的观测只回答「发生了多少次」，不回答「现在占用多少」。
 *
 * <p><b>为什么用计数而不是采样占用率</b>：占用率分不清「只是忙」与「被钉死」；
 * 而 {@code deniedNotOwner} / {@code deniedMigrating} 只在失败分支 +1，语义精确，
 * 能直接指导动作（大于 0 就说明路由与归属不一致，先修配置/切主，不要调容量）。
 *
 * <p><b>{@code deniedMigrating} 由登录闸累加</b>（P1a 起不再是恒 0）：单元处于
 * {@code DRAINING} / {@code FLUSHED} 时拒绝新登录的次数。写闸的同类拒绝在互调应答里
 * 带 {@code resultCode=MIGRATING}，不在这里计数 —— 它要回答的是「谁被挡在门外」，
 * 而不是「挡了多少次」。
 *
 * <p><b>为什么单独成类而不是塞进 {@link PlacementRuntime}</b>：路由（{@code ZoneUserCallRouter}）
 * 需要计数，但不应该依赖运行时的生命周期；分开后用例可以只测计数，不必起刷新线程。
 *
 * <p><b>并发</b>：{@link LongAdder}，可被任意线程并发累加；{@link #snapshot()} 返回某一刻的读数。
 */
public final class PlacementStats {

    private final LongAdder refreshSuccess = new LongAdder();

    private final LongAdder refreshFailure = new LongAdder();

    private final LongAdder routedToPlacement = new LongAdder();

    private final LongAdder routedToDraining = new LongAdder();

    private final LongAdder routedToStaticFallback = new LongAdder();

    private final LongAdder deniedNotOwner = new LongAdder();

    private final LongAdder deniedMigrating = new LongAdder();

    private final LongAdder drainStarted = new LongAdder();

    private final LongAdder drainFlushed = new LongAdder();

    private final LongAdder drainFailed = new LongAdder();

    private final LongAdder drainTimedOut = new LongAdder();

    private final LongAdder drainFenced = new LongAdder();

    private final LongAdder evictedUsers = new LongAdder();

    public void markRefreshSuccess() {
        refreshSuccess.increment();
    }

    public void markRefreshFailure() {
        refreshFailure.increment();
    }

    public void markRoutedToPlacement() {
        routedToPlacement.increment();
    }

    public void markRoutedToDraining() {
        routedToDraining.increment();
    }

    public void markRoutedToStaticFallback() {
        routedToStaticFallback.increment();
    }

    public void markDeniedNotOwner() {
        deniedNotOwner.increment();
    }

    public void markDeniedMigrating() {
        deniedMigrating.increment();
    }

    public void markDrainStarted() {
        drainStarted.increment();
    }

    public void markDrainFlushed() {
        drainFlushed.increment();
    }

    public void markDrainFailed() {
        drainFailed.increment();
    }

    public void markDrainTimedOut() {
        drainTimedOut.increment();
    }

    public void markDrainFenced() {
        drainFenced.increment();
    }

    public void addEvictedUsers(int count) {
        if (count > 0) {
            evictedUsers.add(count);
        }
    }

    /**
     * 某一刻的读数。
     *
     * <p><b>键的顺序固定</b>：GM 工具与日志按行读，顺序随机会让两次输出无法直接对比。
     */
    public Map<String, Long> snapshot() {
        Map<String, Long> result = new LinkedHashMap<>();
        result.put("refreshSuccess", Long.valueOf(refreshSuccess.sum()));
        result.put("refreshFailure", Long.valueOf(refreshFailure.sum()));
        result.put("routedToPlacement", Long.valueOf(routedToPlacement.sum()));
        result.put("routedToDraining", Long.valueOf(routedToDraining.sum()));
        result.put("routedToStaticFallback", Long.valueOf(routedToStaticFallback.sum()));
        result.put("deniedNotOwner", Long.valueOf(deniedNotOwner.sum()));
        result.put("deniedMigrating", Long.valueOf(deniedMigrating.sum()));
        result.put("drainStarted", Long.valueOf(drainStarted.sum()));
        result.put("drainFlushed", Long.valueOf(drainFlushed.sum()));
        result.put("drainFailed", Long.valueOf(drainFailed.sum()));
        result.put("drainTimedOut", Long.valueOf(drainTimedOut.sum()));
        result.put("drainFenced", Long.valueOf(drainFenced.sum()));
        result.put("evictedUsers", Long.valueOf(evictedUsers.sum()));
        return result;
    }
}
