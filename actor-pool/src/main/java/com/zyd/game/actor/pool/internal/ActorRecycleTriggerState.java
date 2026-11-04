package com.zyd.game.actor.pool.internal;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 回收触发策略运行态。我把"上次触发时间/上次 actor 数"放在这里，由策略解释。
 * <p>
 * 保存“上次数量触发”的时间与 actor 数，用于冷却/增量门槛判定。
 * <p>
 * 并发方案：<b>完全无锁</b>。该状态会被提交线程（数量/压力探测）与回收线程同时访问，
 * 但每次判定只依赖一个不可变快照，因此用 CAS 直接替换快照即可保证
 * “同一时刻只有一个线程拿到触发资格”，竞争失败的线程读到新快照后重新判定或直接跳过，
 * 不存在阻塞等待，也不会互相覆盖。
 * <p>
 * 自旋有界的前提（由 {@link ActorRecycleTriggerPolicy} 保证，改动时务必同步检查）：
 * - {@code cooldownMs >= 1000}、{@code minGrowth >= 1} —— 落败线程重读快照后会立刻判定为“不触发”而退出，
 * 最多多迭代一次；
 * - 若将来允许 {@code cooldownMs <= 0} 或 {@code minGrowth <= 0}，落败线程会持续满足门槛，
 * 循环会退化为“反复成功/忙循环”（结果仍不正确性问题，但会持续触发扫描，必须避免）。
 */
public final class ActorRecycleTriggerState {
    /**
     * 初始数量触发状态：从未触发过。我让首次触发不受冷却限制。
     */
    private static final CountTrigger INITIAL_COUNT_TRIGGER = new CountTrigger(0L, 0L);
    /**
     * 数量触发状态快照。我用不可变对象 + CAS 更新，保证"时间与 actor 数"成对一致。
     */
    private final AtomicReference<CountTrigger> countTrigger = new AtomicReference<>(INITIAL_COUNT_TRIGGER);
    /**
     * 上次压力触发时间。我用 CAS 更新，保证同一时刻只有一个线程能占住触发资格。
     */
    private final AtomicLong lastPressureTriggerAtMillis = new AtomicLong(0L);

    /**
     * 尝试通过"数量阈值 + 冷却 + 增量"占用一次触发资格。我要求这三条一起判，缺一条都会误触发。
     * <p>
     * <b>触发条件（两者满足其一即可）</b>：
     * <ul>
     *   <li>距上次触发已过 {@code cooldownMs}；<b>或</b></li>
     *   <li>与上次触发时的 actor 数相比，新增量达到 {@code minGrowth}。</li>
     * </ul>
     * 这是刻意的 OR 语义：数量触发要解决的正是"短时间涌入大量 actor"（此时等冷却反而错过时机），
     * 而"不会连续触发"由"每次触发都刷新计数"保证（触发后再攒够 {@code minGrowth} 才可能再次触发）。
     * 换言之 {@code cooldownMs} 不是两次触发之间的硬下限，而是"这段时间内至少也扫一次"的兜底节拍。
     * <p>
     * 时序：读取快照 -> 判定门槛 -> CAS 抢占；
     * CAS 失败说明其他线程刚更新过快照，重读后重新判定（通常直接判定为不触发）。
     *
     * @return true 表示本次允许触发，且已更新触发状态。
     */
    boolean tryMarkCountTriggered(
            long nowMillis,
            long actorCount,
            int threshold,
            int minGrowth,
            long cooldownMs
    ) {
        if (threshold <= 0 || actorCount < threshold) {
            return false;
        }
        while (true) {
            CountTrigger current = countTrigger.get();
            boolean cooldownPassed = nowMillis - current.atMillis() >= cooldownMs;
            boolean growthReached = actorCount - current.actorCount() >= minGrowth;
            if (!cooldownPassed && !growthReached) {
                return false;
            }
            if (countTrigger.compareAndSet(current, new CountTrigger(nowMillis, actorCount))) {
                return true;
            }
        }
    }

    /**
     * 资源压力触发的冷却判定。我按冷却窗口挡住重复触发，避免高压期间连续扫描。
     * <p>
     * 时序：读取上次触发时间 -> 冷却判定 -> CAS 抢占；失败则重读重判，同样不阻塞。
     *
     * @return true 表示本次允许触发，且已更新触发时间。
     */
    boolean tryMarkPressureTriggered(long nowMillis, long cooldownMs) {
        while (true) {
            long lastTriggerAtMillis = lastPressureTriggerAtMillis.get();
            if (nowMillis - lastTriggerAtMillis < cooldownMs) {
                return false;
            }
            if (lastPressureTriggerAtMillis.compareAndSet(lastTriggerAtMillis, nowMillis)) {
                return true;
            }
        }
    }

    /**
     * 数量触发状态快照。我要求时间与 actor 数成对更新，所以用不可变对象 + CAS。
     */
    private record CountTrigger(long atMillis, long actorCount) {
    }
}
