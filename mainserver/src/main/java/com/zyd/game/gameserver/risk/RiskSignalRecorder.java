package com.zyd.game.gameserver.risk;

import java.util.function.LongSupplier;

import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.RiskFactSink;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSignalIntervalTracker;
import com.zyd.game.risk.RiskSignalResult;
import com.zyd.game.risk.RiskSignalSamplingPolicy;

/**
 * <b>行为信号采集口</b>：热路径上唯一的调用点（守卫旁边），做三件廉价的事后立即返回。
 *
 * <h2>三步</h2>
 * <ol>
 *   <li><b>记间隔</b>（{@link RiskSignalIntervalTracker}）：每一条参与跟踪的指令都记，
 *       否则样本间隔会被采样率放大、聚合失真；</li>
 *   <li><b>采样</b>（{@link RiskSignalSamplingPolicy}）：决定这条要不要落库；</li>
 *   <li><b>入队</b>（{@link AppendOnlyJournal}）：有界队列，满了溢出到本地 outbox，绝不阻塞。</li>
 * </ol>
 *
 * <h2>零 IO、fail-open</h2>
 * 不查库、不查缓存、不拼 SQL。任何异常（队列与磁盘同时写不进去）只计数并返回，
 * 绝不让埋点把玩家请求打挂。未安装（{@code journal == null}）时整个方法只有一次字段读。
 *
 * <h2>为什么 accountId 由调用方给</h2>
 * 会话上能无代价拿到的只有 userId；accountId 需要从已加载的玩家数据里读
 * （再往下就是一次数据库查询）。所以本类不自己取，拿不到时调用方传 0。
 *
 * <p><b>并发</b>：热路径方法可来自任意会话线程；间隔跟踪内部加锁，
 * 入队走 {@link AppendOnlyJournal#append}（线程安全）。
 */
public final class RiskSignalRecorder {

    private final AppendOnlyJournal<RiskSignal> journal;

    private final RiskSignalIntervalTracker intervals;

    private final RiskSignalSamplingPolicy sampling;

    private final LongSupplier clockMs;

    private final RiskFactSink factSink;

    /** 序列特征聚合器；{@code null} = 不算机械度。 */
    private final RiskFactSink sequenceSink;

    /** 因为队列与 outbox 都满而被丢掉的事件数（应当为 0；非 0 说明库和磁盘都出问题了）。 */
    private long dropped;

    /**
     * @param journal   落库日志；{@code null} = 关闭采集（零开销）
     * @param intervals 间隔跟踪
     * @param sampling  采样策略
     * @param clockMs   epoch 毫秒时钟
     */
    public RiskSignalRecorder(AppendOnlyJournal<RiskSignal> journal,
                              RiskSignalIntervalTracker intervals,
                              RiskSignalSamplingPolicy sampling, LongSupplier clockMs) {
        this(journal, intervals, sampling, clockMs, RiskFactSink.NONE);
    }

    /**
     * @param journal   落库日志；{@code null} = 关闭采集（零开销）
     * @param intervals 间隔跟踪
     * @param sampling  采样策略
     * @param clockMs   epoch 毫秒时钟
     * @param factSink  聚合事实出口（在采样判断之前调用；可空 = 不聚合）
     */
    public RiskSignalRecorder(AppendOnlyJournal<RiskSignal> journal,
                              RiskSignalIntervalTracker intervals,
                              RiskSignalSamplingPolicy sampling, LongSupplier clockMs,
                              RiskFactSink factSink) {
        this(journal, intervals, sampling, clockMs, factSink, null);
    }

    /**
     * @param journal     落库日志；{@code null} = 关闭采集（零开销）
     * @param intervals   间隔跟踪
     * @param sampling    采样策略
     * @param clockMs     epoch 毫秒时钟
     * @param factSink    聚合事实出口（在采样判断之前调用；可空 = 不聚合）
     * @param sequenceSink 序列特征出口（同样在采样之前；可空 = 不算机械度）
     */
    public RiskSignalRecorder(AppendOnlyJournal<RiskSignal> journal,
                              RiskSignalIntervalTracker intervals,
                              RiskSignalSamplingPolicy sampling, LongSupplier clockMs,
                              RiskFactSink factSink, RiskFactSink sequenceSink) {
        this.journal = journal;
        this.intervals = java.util.Objects.requireNonNull(intervals, "intervals");
        this.sampling = sampling == null ? RiskSignalSamplingPolicy.DEFAULT : sampling;
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
        this.factSink = factSink == null ? RiskFactSink.NONE : factSink;
        this.sequenceSink = sequenceSink == null ? RiskFactSink.NONE : sequenceSink;
    }

    /** 关闭采集（不跟踪间隔、不入队）。 */
    public static RiskSignalRecorder disabled() {
        return new RiskSignalRecorder(null, new RiskSignalIntervalTracker(1),
                RiskSignalSamplingPolicy.none(), System::currentTimeMillis);
    }

    /** 是否启用（调用方可以据此跳过 accountId 的读取）。 */
    public boolean enabled() {
        return journal != null;
    }

    /**
     * 记一条信号。
     *
     * @param userId    玩家 id
     * @param accountId 账号 id；拿不到传 0
     * @param cmd       指令字
     * @param type      指令分类（可空）
     * @param level     当前档位（可空，按 L0）
     * @param result    结论
     * @param force     已知必须全采（白名单 / 新号）
     */
    public void record(long userId, long accountId, String cmd, CommandType type,
                       RiskLevel level, RiskSignalResult result, boolean force) {
        if (journal == null || userId <= 0 || cmd == null) {
            return;
        }
        try {
            long now = clockMs.getAsLong();
            RiskSignalIntervalTracker.Sample sample = intervals.record(userId, cmd, now);
            // 聚合在采样之前：计数与间隔必须看全部事实，否则会被采样率放大/稀释。
            try {
                factSink.onFact(userId, cmd, sample.intervalMs(), level, result);
            } catch (RuntimeException ignored) {
                // 聚合失败不影响落库判断。
            }
            try {
                sequenceSink.onFact(userId, cmd, sample.intervalMs(), level, result);
            } catch (RuntimeException ignored) {
                // 序列特征失败同样不影响落库判断。
            }
            if (!sampling.sample(userId, cmd, now, level, type, force)) {
                return;
            }
            journal.append(new RiskSignal(userId, accountId, cmd, type, sample.count(), now,
                    sample.intervalMs(), result));
        } catch (RuntimeException e) {
            dropped++;
        }
    }

    /** 被丢弃的事件数（运维排查与用例断言）。 */
    public long droppedCount() {
        return dropped;
    }
}
