package com.zyd.game.risk;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>同(玩家, 指令)相邻两次的间隔与该键的累计次数</b>：脚本最便宜的特征。
 *
 * <h2>为什么这个字段值钱</h2>
 * 人操作的间隔高方差，脚本是恒定周期。记下间隔之后，「方差极小」「周期恰好等于冷却」这类
 * 判断只需要一行聚合，不需要保存任何操作内容。
 *
 * <h2>为什么间隔要在采样之前记</h2>
 * 如果只对采中的事件记间隔，样本之间的真实间隔会被采样率放大 20 倍（5% 采样时），
 * 聚合出来的「平均间隔」就完全错了。所以本类对<b>每一条</b>参与跟踪的指令都记，
 * 采样只决定要不要落库。
 *
 * <h2>为什么有容量上限</h2>
 * 键是「玩家 + 指令」，玩家数乘以指令种类可以很大；不设上限就是一张永不释放的表。
 * 超过上限按最久未使用淘汰，被淘汰的键下一次重新开始（间隔记为「首条」）——
 * 对低频组合损失一个间隔样本，可以接受。
 *
 * <h2>为什么是「记时间并返回样本」而不是两步</h2>
 * 读取与写入必须原子：两条线程同时「先读后写」会让同一个键的间隔样本错乱。
 *
 * <p><b>并发</b>：显式 {@link ReentrantLock}（仓库约定禁用 {@code synchronized}）。
 * 临界区只有一次 Map 读写，没有 IO。
 */
public final class RiskSignalIntervalTracker {

    /**
     * 一次采样到的键状态。
     *
     * @param intervalMs 与上一条同键信号的间隔（毫秒）；首条为 {@code -1}
     * @param count      该键在本进程内累计出现次数（从 1 起；用作信号序号）
     */
    public record Sample(long intervalMs, long count) {
    }

    /** 一个键的状态：上次时刻与累计次数。 */
    private static final class KeyState {
        private long lastTsMs;
        private long count;

        private KeyState(long lastTsMs, long count) {
            this.lastTsMs = lastTsMs;
            this.count = count;
        }
    }

    private final int maxKeys;

    private final Map<String, KeyState> states;

    private final ReentrantLock lock = new ReentrantLock();

    /**
     * @param maxKeys 跟踪的 (玩家, 指令) 键上限（必须为正）
     */
    public RiskSignalIntervalTracker(int maxKeys) {
        if (maxKeys <= 0) {
            throw new IllegalArgumentException("maxKeys 必须为正：" + maxKeys);
        }
        this.maxKeys = maxKeys;
        this.states = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, KeyState> eldest) {
                return size() > RiskSignalIntervalTracker.this.maxKeys;
            }
        };
    }

    /**
     * 记下本次时间并返回与上一条同键信号的间隔与序号。
     *
     * @param userId 玩家 id
     * @param cmd    指令字
     * @param tsMs   本次时刻（epoch 毫秒）
     * @return 间隔与累计次数
     */
    public Sample record(long userId, String cmd, long tsMs) {
        String key = userId + "|" + cmd;
        lock.lock();
        try {
            KeyState state = states.get(key);
            if (state == null) {
                states.put(key, new KeyState(tsMs, 1L));
                return new Sample(-1L, 1L);
            }
            // 时钟回拨或乱序时不要产出负数：负数会污染「最小间隔」这类聚合。
            long interval = Math.max(0L, tsMs - state.lastTsMs);
            state.lastTsMs = tsMs;
            state.count++;
            return new Sample(interval, state.count);
        } finally {
            lock.unlock();
        }
    }

    /** 当前跟踪的键数（用例断言淘汰语义）。 */
    int trackedKeys() {
        lock.lock();
        try {
            return states.size();
        } finally {
            lock.unlock();
        }
    }
}
