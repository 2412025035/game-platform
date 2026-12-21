package com.zyd.game.risk;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * <b>按玩家的近期指令序列</b>：{@link RiskFactSink} 的生产实现之一，喂给 {@link CommandSequenceFeatures}。
 *
 * <h2>与 {@link RiskFactAggregator} 的分工</h2>
 * 聚合器记「计数与间隔」，回答「被限频几次、最小间隔多少」；本类只留时间戳，
 * 回答「节奏有多机械」。两者都吃同一条事实流，互不替代。
 *
 * <h2>为什么有上限</h2>
 * 玩家数乘以每人事件数可以很大。超过上限按最久未使用淘汰；每个玩家只保留窗口内
 * 最近 {@code maxEventsPerPlayer} 条，旧事件先丢。被淘汰的玩家下次从空序列开始。
 *
 * <h2>失败语义</h2>
 * 纯内存计算，不抛异常：参数非法在构造期拒绝，运行期只做有界读写。
 *
 * <p><b>并发</b>：显式 {@link ReentrantLock}（仓库约定禁用 {@code synchronized}）；
 * 临界区只有队列与算术，无 IO。
 */
public final class SequenceFeatureAggregator implements RiskFactSink {

    private final long windowMs;
    private final int maxEventsPerPlayer;
    private final int maxPlayers;
    private final LongSupplier clockMs;
    private final Map<Long, Deque<long[]>> events;
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * @param windowMs          只看最近这么久的事件（必须为正）
     * @param maxEventsPerPlayer 每玩家最多保留的事件数（必须至少 3：少于它算不出特征）
     * @param maxPlayers        跟踪的玩家上限（必须为正）
     * @param clockMs           epoch 毫秒时钟
     */
    public SequenceFeatureAggregator(long windowMs, int maxEventsPerPlayer, int maxPlayers,
                                     LongSupplier clockMs) {
        if (windowMs <= 0) {
            throw new IllegalArgumentException("windowMs 必须为正：" + windowMs);
        }
        if (maxEventsPerPlayer < 3) {
            throw new IllegalArgumentException("maxEventsPerPlayer 至少为 3：" + maxEventsPerPlayer);
        }
        if (maxPlayers <= 0) {
            throw new IllegalArgumentException("maxPlayers 必须为正：" + maxPlayers);
        }
        this.windowMs = windowMs;
        this.maxEventsPerPlayer = maxEventsPerPlayer;
        this.maxPlayers = maxPlayers;
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
        this.events = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Deque<long[]>> eldest) {
                return size() > SequenceFeatureAggregator.this.maxPlayers;
            }
        };
    }

    /** 默认容量：10 分钟窗口、每人 60 条、最多 10 万玩家。 */
    public static SequenceFeatureAggregator defaults() {
        return new SequenceFeatureAggregator(10 * 60_000L, 60, 100_000, System::currentTimeMillis);
    }

    /**
     * 记一条事实。{@code cmd} 为空或玩家 id 非正时忽略。
     *
     * <p>事件时间是「收到这条事实的时刻」，不是客户端时间：客户端时间可伪造，
     * 节奏特征必须用服务端看到的顺序。
     */
    @Override
    public void onFact(long userId, String cmd, long intervalMs, RiskLevel level, RiskSignalResult result) {
        if (userId <= 0 || cmd == null || cmd.isBlank()) {
            return;
        }
        long now = clockMs.getAsLong();
        lock.lock();
        try {
            Deque<long[]> queue = events.computeIfAbsent(userId, k -> new ArrayDeque<>());
            // 事件用 [时间戳, 指令下标] 存；指令下标映射到 interned 字符串表，避免长字符串重复。
            queue.addLast(new long[]{now, CommandTable.idOf(cmd)});
            trimExpired(queue, now);
            while (queue.size() > maxEventsPerPlayer) {
                queue.removeFirst();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 某玩家在当前时刻的最大机械度（所有指令类型中取最高）。
     *
     * @param userId 玩家 id
     * @param nowMs  当前时刻（用例注入；生产传 {@code clockMs} 的值）
     * @return 0~1；无事件时为 0
     */
    public double maxLikeness(long userId, long nowMs) {
        Map<String, CommandSequenceFeatures.Features> features = featuresOf(userId, nowMs);
        double max = 0;
        for (CommandSequenceFeatures.Features feature : features.values()) {
            max = Math.max(max, feature.machineLikeness());
        }
        return max;
    }

    /** 某玩家当前的逐指令特征（快照，不改变内部状态）。 */
    public Map<String, CommandSequenceFeatures.Features> featuresOf(long userId, long nowMs) {
        java.util.List<CommandSequenceFeatures.Event> snapshot = new java.util.ArrayList<>();
        lock.lock();
        try {
            Deque<long[]> queue = events.get(userId);
            if (queue == null) {
                return Map.of();
            }
            Iterator<long[]> iterator = queue.iterator();
            while (iterator.hasNext()) {
                long[] event = iterator.next();
                if (nowMs - event[0] > windowMs) {
                    iterator.remove();
                    continue;
                }
                snapshot.add(new CommandSequenceFeatures.Event(CommandTable.cmdOf((int) event[1]), event[0]));
            }
            if (queue.isEmpty()) {
                events.remove(userId);
            }
        } finally {
            lock.unlock();
        }
        return CommandSequenceFeatures.analyze(snapshot);
    }

    /** 当前跟踪的玩家数（用例断言淘汰语义）。 */
    int trackedPlayers() {
        lock.lock();
        try {
            return events.size();
        } finally {
            lock.unlock();
        }
    }

    private void trimExpired(Deque<long[]> queue, long now) {
        while (!queue.isEmpty() && now - queue.peekFirst()[0] > windowMs) {
            queue.removeFirst();
        }
    }

    /**
     * 指令字 → 小整数下标 的双向表，只在进程内使用。
     *
     * <p>为什么不让每个事件都存字符串：事件队列是内存大头，存下标能让每条事件
     * 只占一个 long；上限由 {@link #MAX_COMMANDS} 兜住（真实指令数远小于它）。
     */
    private static final class CommandTable {

        private static final int MAX_COMMANDS = 4096;

        private static final Map<String, Integer> IDS = new java.util.concurrent.ConcurrentHashMap<>();

        private static final java.util.List<String> NAMES = new java.util.concurrent.CopyOnWriteArrayList<>();

        private static final ReentrantLock TABLE_LOCK = new ReentrantLock();

        static int idOf(String cmd) {
            Integer id = IDS.get(cmd);
            if (id != null) {
                return id;
            }
            // 只在首次见到某条指令时进入，不在热路径的常态上。
            TABLE_LOCK.lock();
            try {
                id = IDS.get(cmd);
                if (id == null) {
                    if (NAMES.size() >= MAX_COMMANDS) {
                        // 超出上限：归到 0 号（空指令），只是特征退化，不影响主流程。
                        return 0;
                    }
                    NAMES.add(cmd);
                    id = NAMES.size() - 1;
                    IDS.put(cmd, id);
                }
                return id;
            } finally {
                TABLE_LOCK.unlock();
            }
        }

        static String cmdOf(int id) {
            return id >= 0 && id < NAMES.size() ? NAMES.get(id) : "";
        }
    }
}
