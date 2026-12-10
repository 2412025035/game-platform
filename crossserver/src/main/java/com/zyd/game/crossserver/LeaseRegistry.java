package com.zyd.game.crossserver;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * <b>本地租约视图</b>：这个进程当前认为自己拥有哪些逻辑战区、在第几代。
 *
 * <p><b>它不是权威</b>：权威在控制面的 {@code cross_shard_lease} 表。本地这份是「最近一次成功续租的
 * 结论」，用来让每次入站请求做一次内存判定，而不是每条请求都去查库/RPC。
 *
 * <p><b>本地提前自裁</b>：{@link #leaseStaleLocally(long, long)} 用「距上次成功续租的时间」判断 ——
 * 一旦超过 {@code ttl - lead}，宿主必须立刻停止接活（早于控制面把租约颁给新主）。
 * 只依赖「续租调用失败」是不够的：调用可能挂住、也可能对端已经把你判死但你还以为在续。
 *
 * <p><b>并发</b>：{@link ReentrantLock} 保护；判定是 O(1) 的哈希查找。
 */
public final class LeaseRegistry {

    /** 一条本地租约。 */
    public record Entry(long ownerEpoch, LeaseState state, long expireAtMs, boolean fenced) {

        /** 能否接新请求：ACTIVE 且未被本地自裁。 */
        public boolean serves() {
            return state == LeaseState.ACTIVE && !fenced;
        }
    }

    private final long leaseTtlMs;

    private final ReentrantLock lock = new ReentrantLock();

    private final Map<ShardKey, Entry> entries = new LinkedHashMap<>();

    private long lastRenewOkAtMs;

    private boolean fencedAll;

    public LeaseRegistry(long leaseTtlMs, long nowMs) {
        if (leaseTtlMs <= 0) {
            throw new IllegalArgumentException("leaseTtlMs 必须为正：" + leaseTtlMs);
        }
        this.leaseTtlMs = leaseTtlMs;
        this.lastRenewOkAtMs = nowMs;
    }

    public long leaseTtlMs() {
        return leaseTtlMs;
    }

    /** 记录一次续租成功（整批算一次：本次调用拿到了结论）。 */
    public void markRenewOk(long nowMs) {
        lock.lock();
        try {
            lastRenewOkAtMs = nowMs;
            fencedAll = false;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 距上次成功续租是否已到「本地提前自裁点」。
     *
     * <p><b>手里一组都没有时一律不算过期</b>：本地提前自裁保护的是「我以为还归我、其实已经该放手」
     * 的那几组；一组都不剩时没有需要保护的东西，而自裁会把已 {@code UNLOADED} 的槽也一并忘掉，
     * 让后续调用从 {@code NOT_OWNER}（调用方会据此刷新路由）退化成 {@code VERSION_MISMATCH}
     * （调用方只会一直打到本进程）—— 交接完成后旧主正是这个处境。
     *
     * @param fenceLeadMs 提前量：必须早于 TTL 到期，给「停接客 + 停刷库」留出时间
     */
    public boolean leaseStaleLocally(long nowMs, long fenceLeadMs) {
        lock.lock();
        try {
            if (entries.isEmpty()) {
                return false;
            }
            return nowMs - lastRenewOkAtMs >= Math.max(1L, leaseTtlMs - fenceLeadMs);
        } finally {
            lock.unlock();
        }
    }

    /** 应用控制面给出的租约（续租 / 授予 / 交接结果）。 */
    public void apply(ShardLease lease) {
        Objects.requireNonNull(lease, "lease");
        lock.lock();
        try {
            if (entries.containsKey(lease.key())) {
                fencedAll = false;
            }
            entries.put(lease.key(), new Entry(lease.ownerEpoch(), lease.state(), lease.leaseExpireAtMs(), false));
        } finally {
            lock.unlock();
        }
    }

    /** 取本地视图。 */
    public Optional<Entry> entry(ShardKey key) {
        lock.lock();
        try {
            return Optional.ofNullable(entries.get(key));
        } finally {
            lock.unlock();
        }
    }

    /** 该组现在能否接客（未登记也算不能）。 */
    public boolean serves(ShardKey key) {
        lock.lock();
        try {
            Entry entry = entries.get(key);
            return !fencedAll && entry != null && entry.serves();
        } finally {
            lock.unlock();
        }
    }

    /** 本地代次；未登记返回 0。 */
    public long epochOf(ShardKey key) {
        lock.lock();
        try {
            Entry entry = entries.get(key);
            return entry == null ? 0L : entry.ownerEpoch();
        } finally {
            lock.unlock();
        }
    }

    /** 标记某个组自裁（代次已被推进 / 控制面要求 FENCE）。 */
    public void fence(ShardKey key) {
        lock.lock();
        try {
            Entry entry = entries.get(key);
            if (entry != null) {
                entries.put(key, new Entry(entry.ownerEpoch(), LeaseState.RELEASED, entry.expireAtMs(), true));
            }
        } finally {
            lock.unlock();
        }
    }

    /** 全部自裁：续租彻底失败时用 —— 之后不再接任何请求，直到下一次续租成功。 */
    public void fenceAll() {
        lock.lock();
        try {
            fencedAll = true;
        } finally {
            lock.unlock();
        }
    }

    /** 是否已进入全局自裁。 */
    public boolean allFenced() {
        lock.lock();
        try {
            return fencedAll;
        } finally {
            lock.unlock();
        }
    }

    /** 移除一个组（卸载之后）。 */
    public void remove(ShardKey key) {
        lock.lock();
        try {
            entries.remove(key);
        } finally {
            lock.unlock();
        }
    }

    /** 已登记的组（升序：purpose, version, group）。 */
    public List<ShardKey> keys() {
        lock.lock();
        try {
            List<ShardKey> keys = new java.util.ArrayList<>(entries.keySet());
            keys.sort((a, b) -> {
                int byPurpose = a.purpose().compareTo(b.purpose());
                if (byPurpose != 0) {
                    return byPurpose;
                }
                int byVersion = Long.compare(a.snapshotVersion(), b.snapshotVersion());
                return byVersion != 0 ? byVersion : Integer.compare(a.groupIndex(), b.groupIndex());
            });
            return List.copyOf(keys);
        } finally {
            lock.unlock();
        }
    }
}