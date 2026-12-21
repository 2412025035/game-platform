package com.zyd.game.gm.risk;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * <b>证据的进程内汇聚点</b>：信号来源（游戏服 / 登录服的读取器、内部接口、测试）把
 * {@link RiskEvidence} 交进来，决策面每轮取走。
 *
 * <h2>为什么有容量上限、满了丢最旧的</h2>
 * 决策面 20 秒一轮；两次之间来的证据量取决于上游，不能无限增长。
 * 丢弃只损失「这一轮没看到」：下一轮上游仍会送来新的计数（信号是持续状态，不是一次性事件）。
 * 丢弃数可查，运维据此判断是不是处理不过来了。
 *
 * <p><b>并发</b>：显式锁（仓库约定禁用 {@code synchronized}）；临界区只有队列操作。
 */
public final class RiskEvidenceCollector {

    private final int maxItems;

    private final Deque<RiskEvidence> items = new ArrayDeque<>();

    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();

    private long dropped;

    public RiskEvidenceCollector(int maxItems) {
        if (maxItems <= 0) {
            throw new IllegalArgumentException("maxItems 必须为正：" + maxItems);
        }
        this.maxItems = maxItems;
    }

    /** 提交一条证据；满了丢最旧的。 */
    public void submit(RiskEvidence evidence) {
        if (evidence == null) {
            return;
        }
        lock.lock();
        try {
            if (items.size() >= maxItems) {
                items.removeFirst();
                dropped++;
            }
            items.addLast(evidence);
        } finally {
            lock.unlock();
        }
    }

    /** 取走当前全部证据（决策面每轮调用一次）。 */
    public List<RiskEvidence> drain() {
        lock.lock();
        try {
            List<RiskEvidence> out = new ArrayList<>(items);
            items.clear();
            return out;
        } finally {
            lock.unlock();
        }
    }

    /** 因容量上限被丢弃的条数（运维排查用）。 */
    public long dropped() {
        lock.lock();
        try {
            return dropped;
        } finally {
            lock.unlock();
        }
    }
}
