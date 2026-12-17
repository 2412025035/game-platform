package com.zyd.game.gameserver.risk;

import java.util.List;
import java.util.Map;

import com.zyd.game.misc.storage.FlushStep;
import com.zyd.game.misc.storage.OrderedFlushTarget;
import com.zyd.game.misc.writebehind.FlushTarget;

/**
 * <b>行为信号接进刷库注册表</b>：模块名 {@code risksignal}，参数键 {@code risksignal.flushIntervalMs}。
 *
 * <h2>为什么间隔是 1~30 秒</h2>
 * <ul>
 *   <li><b>上限 30 秒</b>：信号是分析数据，晚一点不影响任何人；但太长会让「进程崩溃丢多少」变得不可接受；</li>
 *   <li><b>下限 1 秒</b>：再小就是拿数据库往返换一个没人感知的窗口；</li>
 *   <li><b>默认 5 秒</b>：量比物品流水更稀疏，5 秒一批足够。</li>
 * </ul>
 *
 * <p><b>只有一步</b>：信号表没有「余额」这种权威状态，也没有先后顺序要求，
 * 但仍走 {@link OrderedFlushTarget}，让兜底文件（关服落盘）与模块框架保持同一套形状。
 *
 * <p><b>并发</b>：与 {@link FlushTarget} 一致（调度线程 + 关服线程）。
 */
public final class RiskSignalFlushTarget implements FlushTarget {

    /** 模块名（也是 {@code config_param.TableName}）。 */
    public static final String NAME = "risksignal";

    /** 默认间隔：5 秒。 */
    public static final long DEFAULT_INTERVAL_MS = 5_000L;

    /** 下限：1 秒。 */
    public static final long MIN_INTERVAL_MS = 1_000L;

    /** 上限：30 秒。 */
    public static final long MAX_INTERVAL_MS = 30_000L;

    private final OrderedFlushTarget delegate;

    /**
     * @param steps 按落库顺序排列的步骤（当前只有信号日志一步）
     */
    public RiskSignalFlushTarget(FlushStep... steps) {
        this.delegate = new OrderedFlushTarget(NAME, List.of(steps), DEFAULT_INTERVAL_MS,
                MIN_INTERVAL_MS, MAX_INTERVAL_MS);
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public long defaultIntervalMs() {
        return delegate.defaultIntervalMs();
    }

    @Override
    public long minIntervalMs() {
        return delegate.minIntervalMs();
    }

    @Override
    public long maxIntervalMs() {
        return delegate.maxIntervalMs();
    }

    @Override
    public int pendingCount() {
        return delegate.pendingCount();
    }

    @Override
    public FlushOutcome flush() {
        return delegate.flush();
    }

    @Override
    public List<Map<String, Object>> snapshotPending() {
        return delegate.snapshotPending();
    }

    @Override
    public int restorePending(List<Map<String, Object>> entries) {
        return delegate.restorePending(entries);
    }

    /** 底层日志（关服时检查积压、关闭 outbox 用）。 */
    public OrderedFlushTarget delegate() {
        return delegate;
    }
}
