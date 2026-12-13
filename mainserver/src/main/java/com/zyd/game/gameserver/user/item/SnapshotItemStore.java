package com.zyd.game.gameserver.user.item;

import java.util.LinkedHashMap;
import java.util.Map;

import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * <b>快照模式下的物品仓储</b>：读与写都只碰缓存，库由 {@link SnapshotStore} 定时刷。
 *
 * <h2>读</h2>
 * {@link #read} 返回缓存里的那一份（首次访问由 {@link ItemSnapshotSource} 从库加载）。
 * 它<b>包含尚未落库的变更</b> —— 所以上限校验与「够不够」看到的是最新值。
 *
 * <h2>写</h2>
 * {@link #add} / {@link #subtract} / {@link #addAll} 只改缓存，不碰数据库。
 * <b>扣减的「够不够」与「改」必须在同一段串行上下文里</b>（用户 Actor 或离线写锁）：
 * 缓存保证单次更新不丢，但不保证「读到的够不够」在两次更新之间仍然成立。
 *
 * <h2>原子性语义的变化（相对旧的单条 SQL 实现）</h2>
 * 旧实现的扣减用 {@code UPDATE ... WHERE Amount >= ?} 由数据库保证原子；
 * 快照模式没有这条条件更新，原子性改由「同一用户只有一个写者」保证。
 * 所以 {@link UserItemWriteGate} 与用户 Actor 从「优化」变成了<b>正确性前提</b>。
 *
 * <p><b>并发</b>：缓存线程安全；业务上的先读后改必须在该用户的串行上下文里。
 */
public final class SnapshotItemStore implements ItemStore {

    private final SnapshotStore<Long, ItemSnapshot> snapshots;

    public SnapshotItemStore(SnapshotStore<Long, ItemSnapshot> snapshots) {
        if (snapshots == null) {
            throw new IllegalArgumentException("snapshots 不能为 null");
        }
        this.snapshots = snapshots;
    }

    /** 底层快照缓存（组合根用它做 flushOwner / release）。 */
    public SnapshotStore<Long, ItemSnapshot> snapshots() {
        return snapshots;
    }

    @Override
    public Map<Integer, Long> read(long userId, ItemType type) {
        return snapshots.get(userId).amounts(type);
    }

    @Override
    public void add(long userId, ItemType type, int defineId, long amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("增量必须为正（要扣减请调 subtract）：" + amount);
        }
        snapshots.update(userId, state -> state.withDelta(type, defineId, amount));
    }

    @Override
    public boolean subtract(long userId, ItemType type, int defineId, long amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("扣减量必须为正：" + amount);
        }
        // 按缓存判断够不够：只看库会把已经扣过（还没刷）的余额又扣一次。
        if (snapshots.get(userId).amount(type, defineId) < amount) {
            return false;
        }
        snapshots.update(userId, state -> state.withDelta(type, defineId, -amount));
        return true;
    }

    @Override
    public void addAll(long userId, ItemType type, Map<Integer, Long> deltas) {
        if (deltas == null || deltas.isEmpty()) {
            return;
        }
        snapshots.update(userId, state -> state.withDeltas(type, deltas));
    }

    @Override
    public boolean applyDeltas(long userId, Map<ItemType, Map<Integer, Long>> deltas) {
        return applyDeltas(userId, deltas, false);
    }

    /**
     * <b>整用户、跨类型的一次原子状态替换</b>：所有增减先在旧快照上计算并检查，
     * 全部通过后才发布新快照；任一项不足、数量溢出或类型/定义非法都不会留下前半批。
     *
     * <p>这里的「原子」是<b>进程内缓存</b>口径：一次 update 只发布一个不可变
     * {@link ItemSnapshot}，刷库线程不会读到半批；它不等于数据库事务，也不改变
     * 「余额与命令记录/流水不在同一提交边界」这一持久化限制。
     *
     * @param allowOverdraft 是否允许把余额扣成负数。<b>只有追缴 / 追扣</b>传 {@code true}
     *                       （欠款语义，见 {@code ItemChangeReason#allowsOverdraft}）；
     *                       正常消耗传 {@code false}，任一项不足则整批不写。
     */
    @Override
    public boolean applyDeltas(long userId, Map<ItemType, Map<Integer, Long>> deltas,
                               boolean allowOverdraft) {
        if (deltas == null || deltas.isEmpty()) {
            return true;
        }
        try {
            snapshots.update(userId, state -> {
                ItemSnapshot working = state;
                for (Map.Entry<ItemType, Map<Integer, Long>> byType : deltas.entrySet()) {
                    ItemType type = byType.getKey();
                    if (type == null) {
                        throw new IllegalArgumentException("批量物品增量不能有 null ItemType");
                    }
                    Map<Integer, Long> normalized = new LinkedHashMap<>();
                    for (Map.Entry<Integer, Long> entry : byType.getValue().entrySet()) {
                        int defineId = entry.getKey();
                        long delta = entry.getValue();
                        if (defineId <= 0) {
                            throw new IllegalArgumentException("defineId 必须为正：" + defineId);
                        }
                        if (delta == 0L) {
                            continue;
                        }
                        // 同一 (type, defineId) 若出现两次，先合并；重复项不能靠两次更新绕过不足检查。
                        long combined = Math.addExact(normalized.getOrDefault(defineId, 0L), delta);
                        normalized.put(defineId, combined);
                    }
                    for (Map.Entry<Integer, Long> entry : normalized.entrySet()) {
                        int defineId = entry.getKey();
                        long delta = entry.getValue();
                        if (!allowOverdraft && delta < 0L && (delta == Long.MIN_VALUE
                                || working.amount(type, defineId) < -delta)) {
                            // 阻止 SnapshotStore 发布新值；异常在下面转成 false，不穿出写路径。
                            throw new BatchInsufficientException();
                        }
                    }
                    working = working.withDeltas(type, normalized);
                }
                return working;
            });
            return true;
        } catch (BatchInsufficientException e) {
            return false;
        }
    }

    /** 只用于中止本次快照更新；不是存储故障，不向调用方抛。 */
    private static final class BatchInsufficientException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        BatchInsufficientException() {
            super(null, null, false, false);
        }
    }
}
