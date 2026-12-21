package com.zyd.game.gm.risk;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * <b>效果冷却（内存，按去重键）</b>：同一个结论在冷却期内只执行一次。
 *
 * <h2>为什么在内存里</h2>
 * 决策面是「附加能力」：冷却状态丢了，最坏结果是同一线索被多记一次，
 * 人处理时看到重复条目即可关闭；而把它放进库里会多一张要维护、要清理的表。
 * 需要跨重启不重复时，审核队列本身的条件更新与人工处理是最后一道防线。
 *
 * <h2>为什么按 key 而不是按实体</h2>
 * 同一实体的结论会变化（L4 → L5，或规则命中不同）。按实体冷却会把这些变化吞掉；
 * 按 key 冷却只合并「完全相同的结论」。
 *
 * <p><b>并发</b>：显式锁（仓库约定禁用 {@code synchronized}）；
 * 临界区只有 Map 操作，无 IO。
 */
public final class DecisionCooldown {

    private final long cooldownMs;

    private final int maxKeys;

    private final Map<String, Long> lastRunMs = new HashMap<>();

    private final Deque<String> order = new ArrayDeque<>();

    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();

    /**
     * @param cooldownMs 冷却时长（毫秒，必须为正）
     * @param maxKeys    最多记住多少键（超出淘汰最旧的）
     */
    public DecisionCooldown(long cooldownMs, int maxKeys) {
        if (cooldownMs <= 0) {
            throw new IllegalArgumentException("cooldownMs 必须为正：" + cooldownMs);
        }
        if (maxKeys <= 0) {
            throw new IllegalArgumentException("maxKeys 必须为正：" + maxKeys);
        }
        this.cooldownMs = cooldownMs;
        this.maxKeys = maxKeys;
    }

    /**
     * 尝试占用一个键。
     *
     * @param key   去重键
     * @param nowMs 当前时刻
     * @return {@code true} = 冷却已过（或首次），调用方可以执行；{@code false} = 冷却期内，跳过
     */
    public boolean tryAcquire(String key, long nowMs) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key 不能为空");
        }
        lock.lock();
        try {
            Long last = lastRunMs.get(key);
            if (last != null && nowMs - last < cooldownMs) {
                return false;
            }
            lastRunMs.put(key, nowMs);
            if (last == null) {
                order.addLast(key);
                while (order.size() > maxKeys) {
                    lastRunMs.remove(order.removeFirst());
                }
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 当前记住的键数（用例断言淘汰语义）。 */
    int size() {
        lock.lock();
        try {
            return lastRunMs.size();
        } finally {
            lock.unlock();
        }
    }
}
