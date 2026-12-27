package com.zyd.game.gameserver.user.item;

import java.util.List;
import java.util.Map;
import java.util.function.LongPredicate;

import com.zyd.game.misc.storage.FlushStep;
import com.zyd.game.misc.storage.OrderedFlushTarget;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;
import com.zyd.game.misc.writebehind.UnitFlushTarget;

/**
 * <b>物品模块接进刷库注册表</b>：模块名 {@code item}，参数键 {@code item.flushIntervalMs}。
 *
 * <h2>顺序是正确性要求</h2>
 * 步骤必须按 <b>余额快照 → 命令记录 → 流水</b> 传入：
 * <ul>
 *   <li>命令记录早于余额落库 → 崩溃后重试被判重挡下、而余额还在内存 → <b>静默少发</b>；</li>
 *   <li>余额早于命令记录 → 崩溃后重试查不到记录 → 重复发放（已接受的代价，可由对账发现）；</li>
 *   <li>流水最后：只做审计，写失败只是账少一条。</li>
 * </ul>
 * 顺序由组合根传参保证，本类不猜。传错顺序不会报错，只会把崩溃窗口换成更坏的那种 ——
 * 所以用例必须覆盖「前一步失败时后一步不刷」。
 *
 * <h2>间隔边界为什么是 200~10000 毫秒</h2>
 * <ul>
 *   <li><b>上限 10 秒</b>：这个间隔同时是「进程崩溃最多丢多久的变更」。配成 1 小时等于关掉持久性；</li>
 *   <li><b>下限 200 毫秒</b>：再小就是拿数据库往返换一个玩家感知不到的窗口；</li>
 *   <li><b>默认 1000 毫秒</b>：与引入参数之前的行为一致。</li>
 * </ul>
 *
 * <p><b>并发</b>：步骤各自串行化自己的刷库；注册表保证同一时刻只有一轮 tick。
 */
public final class ItemFlushTarget implements UnitFlushTarget {

    /** 模块名（也是 {@code config_param.TableName}）。 */
    public static final String NAME = "item";

    /** 默认间隔：1 秒。 */
    public static final long DEFAULT_INTERVAL_MS = 1_000L;

    /** 下限：200 毫秒。 */
    public static final long MIN_INTERVAL_MS = 200L;

    /** 上限：10 秒（= 崩溃最多丢多久的兜底）。 */
    public static final long MAX_INTERVAL_MS = 10_000L;

    private final OrderedFlushTarget delegate;

    /** 按单元过滤刷库（M1 按单元排空）：仅具体类型构造时可用；用例构造器为 null（回退全局）。 */
    private final SnapshotStore<Long, ItemSnapshot> snapshots;

    private final AppendOnlyJournal<CommandRow> commandJournal;

    private final AppendOnlyJournal<LedgerRow> ledgerJournal;

    /**
     * @param steps 按落库顺序排列的步骤（余额快照 → 命令记录 → 流水）
     */
    public ItemFlushTarget(FlushStep... steps) {
        this.delegate = new OrderedFlushTarget(NAME, List.of(steps), DEFAULT_INTERVAL_MS,
                MIN_INTERVAL_MS, MAX_INTERVAL_MS);
        this.snapshots = null;
        this.commandJournal = null;
        this.ledgerJournal = null;
    }

    /**
     * 生产构造：保留各步骤类型，使切主排空可以只刷目标单元的用户（{@link #flushUnit}）。
     *
     * @param snapshots      余额快照（key = userId）
     * @param commandJournal 命令记录（row.userId）
     * @param ledgerJournal  审计流水（row.userId）
     */
    public ItemFlushTarget(SnapshotStore<Long, ItemSnapshot> snapshots,
                           AppendOnlyJournal<CommandRow> commandJournal,
                           AppendOnlyJournal<LedgerRow> ledgerJournal) {
        this.delegate = new OrderedFlushTarget(NAME, List.of(snapshots, commandJournal, ledgerJournal),
                DEFAULT_INTERVAL_MS, MIN_INTERVAL_MS, MAX_INTERVAL_MS);
        this.snapshots = snapshots;
        this.commandJournal = commandJournal;
        this.ledgerJournal = ledgerJournal;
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

    /**
     * 只刷属于指定单元的用户：顺序仍为 余额快照 → 命令记录 → 流水，
     * 前一步失败时后面的步骤本轮不做（与全局刷一致的顺序铁律）。
     */
    @Override
    public FlushOutcome flushUnit(int unitId, LongPredicate belongsToUnit) {
        if (snapshots == null || commandJournal == null || ledgerJournal == null) {
            return flush();
        }
        int written = 0;
        written += snapshots.flushWhere(key -> belongsToUnit.test(key.longValue())).written();
        written += commandJournal.flushWhere(row -> belongsToUnit.test(row.userId())).written();
        written += ledgerJournal.flushWhere(row -> belongsToUnit.test(row.userId())).written();
        return new FlushOutcome(written, "unit=" + unitId);
    }

    @Override
    public List<Map<String, Object>> snapshotPending() {
        return delegate.snapshotPending();
    }

    @Override
    public int restorePending(List<Map<String, Object>> entries) {
        return delegate.restorePending(entries);
    }
}
