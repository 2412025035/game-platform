package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.risk.RiskSignalIntervalTracker.Sample;

/**
 * <b>按玩家聚合的滑动窗口计数</b>：{@link RiskFactSink} 的唯一生产实现。
 *
 * <h2>记什么</h2>
 * 每个玩家一个 {@link Window}：窗口内的指令总数、限频数、门禁拒绝数、
 * 最小间隔，以及「同一指令连续间隔几乎相同」的最长连击（周期性）。
 * <b>不记任何业务内容</b>，只记计数与间隔。
 *
 * <h2>为什么窗口按时间滚动</h2>
 * 脚本可能被人工处理后停手；按时间窗口（默认 60 秒）滚动，旧的劣迹自然过期，
 * 不需要「谁来清零」这种容易漏的逻辑。
 *
 * <h2>为什么有容量上限</h2>
 * 键是玩家 id，在线人数可能很大；超过上限按最久未使用淘汰，
 * 被淘汰的玩家下次从空窗口开始（与间隔跟踪器的取舍一致）。
 *
 * <h2>为什么在采样之前调用</h2>
 * 采样会让普通玩家的样本变稀疏；聚合必须看全部事实，否则「被限频次数」这类计数会被低估。
 *
 * <p><b>并发</b>：显式 {@link ReentrantLock}（仓库约定禁用 {@code synchronized}）；
 * 临界区只有几次 Map 与算术操作，无 IO。
 */
public final class RiskFactAggregator implements RiskFactSink {

    /**
     * 一个玩家的窗口状态。可变，只在锁内读写。
     */
    static final class Window {

        long windowStartMs;

        long total;

        long throttled;

        long gateRejected;

        long minIntervalMs = -1;

        int repeat;

        int maxRepeat;

        String lastCmd;

        long lastIntervalMs = -1;

        Window(long windowStartMs) {
            this.windowStartMs = windowStartMs;
        }
    }

    /** 窗口长度（毫秒）。 */
    private final long windowMs;

    private final int maxKeys;

    private final Map<Long, Window> windows;

    private final ReentrantLock lock = new ReentrantLock();

    public RiskFactAggregator(long windowMs, int maxKeys) {
        if (windowMs <= 0) {
            throw new IllegalArgumentException("windowMs 必须为正：" + windowMs);
        }
        if (maxKeys <= 0) {
            throw new IllegalArgumentException("maxKeys 必须为正：" + maxKeys);
        }
        this.windowMs = windowMs;
        this.maxKeys = maxKeys;
        this.windows = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Window> eldest) {
                return size() > RiskFactAggregator.this.maxKeys;
            }
        };
    }

    @Override
    public void onFact(long userId, String cmd, long intervalMs, RiskLevel level, RiskSignalResult result) {
        if (userId <= 0 || cmd == null) {
            return;
        }
        long now = System.currentTimeMillis();
        lock.lock();
        try {
            Window window = windows.get(userId);
            if (window == null) {
                window = new Window(now);
                windows.put(userId, window);
            } else if (now - window.windowStartMs >= windowMs) {
                reset(window, now);
            }
            window.total++;
            if (result == RiskSignalResult.THROTTLED) {
                window.throttled++;
            } else if (result == RiskSignalResult.GATE_REJECTED) {
                window.gateRejected++;
            }
            if (intervalMs >= 0) {
                if (window.minIntervalMs < 0 || intervalMs < window.minIntervalMs) {
                    window.minIntervalMs = intervalMs;
                }
                // 周期性：同一指令、间隔与上次「几乎相同」（±5% 或 ±20ms 内）算一次连击。
                if (cmd.equals(window.lastCmd) && similar(intervalMs, window.lastIntervalMs)) {
                    window.repeat++;
                } else {
                    window.repeat = 1;
                }
                window.maxRepeat = Math.max(window.maxRepeat, window.repeat);
                window.lastIntervalMs = intervalMs;
            }
            window.lastCmd = cmd;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 取某玩家在当前窗口的聚合（读快照，不影响窗口）。
     *
     * @param userId 玩家 id
     * @param nowMs  当前时刻（用例注入）
     * @return 不在窗口或已过期时返回 {@link RiskFacts#empty}
     */
    public RiskFacts factsOf(long userId, long nowMs) {
        lock.lock();
        try {
            Window window = windows.get(userId);
            if (window == null || nowMs - window.windowStartMs >= windowMs) {
                return RiskFacts.empty(userId);
            }
            return new RiskFacts(userId, window.total, window.throttled, window.gateRejected,
                    window.maxRepeat, window.minIntervalMs);
        } finally {
            lock.unlock();
        }
    }

    /** 当前窗口里的所有玩家（评分任务遍历用）。 */
    public List<RiskFacts> allFacts(long nowMs) {
        lock.lock();
        try {
            List<RiskFacts> facts = new ArrayList<>(windows.size());
            Iterator<Map.Entry<Long, Window>> iterator = windows.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<Long, Window> entry = iterator.next();
                Window window = entry.getValue();
                if (nowMs - window.windowStartMs >= windowMs) {
                    iterator.remove();
                    continue;
                }
                facts.add(new RiskFacts(entry.getKey(), window.total, window.throttled,
                        window.gateRejected, window.maxRepeat, window.minIntervalMs));
            }
            return facts;
        } finally {
            lock.unlock();
        }
    }

    private static void reset(Window window, long now) {
        window.windowStartMs = now;
        window.total = 0;
        window.throttled = 0;
        window.gateRejected = 0;
        window.minIntervalMs = -1;
        window.repeat = 0;
        window.maxRepeat = 0;
        window.lastCmd = null;
        window.lastIntervalMs = -1;
    }

    /** 两个间隔是否「几乎相同」：绝对差 20ms 内或相对差 5% 内。 */
    static boolean similar(long a, long b) {
        if (a < 0 || b < 0) {
            return false;
        }
        long diff = Math.abs(a - b);
        return diff <= 20 || diff * 20L <= Math.max(a, b);
    }

    /** 当前跟踪的玩家数（用例断言淘汰语义）。 */
    int trackedPlayers() {
        lock.lock();
        try {
            return windows.size();
        } finally {
            lock.unlock();
        }
    }
}
