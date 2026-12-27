package com.zyd.game.misc.storage.snapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import com.zyd.game.misc.storage.FlushStep;
import com.zyd.game.misc.storage.TableWritePolicy;
import com.zyd.game.misc.storage.WriteMode;
import com.zyd.game.misc.storage.WriteModeGuard;
import com.zyd.game.misc.writebehind.FlushTarget;

/**
 * <b>SNAPSHOT 模式：缓存即权威，定时把整份状态按绝对值写回库</b>。
 *
 * <h2>它解决的问题</h2>
 * 高频用户数据（余额、档案、计数）如果每次操作都写库，玩家路径上就是一次数据库往返；
 * 如果改成「攒增量 + 定时刷」，读要合成「库 + 未落盘」、失败要按组回并，
 * 等待与出错面都大。快照模式把这两件事分开：<b>读只读缓存，写只改缓存</b>，
 * 定时任务把整份状态写回库。玩家路径上没有数据库往返。
 *
 * <h2>三条必须同时成立的机制</h2>
 * <ol>
 *   <li><b>版本号</b>：每次更新把版本 +1。刷库时先记下「这份值的版本」，
 *       写成功后再检查版本没变才清脏。没有这一步，刷库期间发生的更新会被
 *       「先读后写」的旧值覆盖 —— 定时刷就是必丢更新；</li>
 *   <li><b>整份状态一起写</b>：同一个 key 的所有行一次写回，不会出现「这行新、那行旧」；</li>
 *   <li><b>绝对值 + 幂等</b>：失败重试写的是最新状态，不需要「已写组回并」。</li>
 * </ol>
 *
 * <h2>正确性的前提（必须由调用方保证）</h2>
 * <ul>
 *   <li><b>同一 key 只有一个写者</b>：快照写的是绝对值，两个进程同时写同一个 key 时，
 *       后写的会覆盖先写的（包括覆盖掉对方更新的值）。所以用户必须归属唯一进程，
 *       下线 / 跨区 / 接管之前要 {@link #flushOwner(Object)} 或 {@link #release(Object)}；</li>
 *   <li><b>业务上的「先读后改」在 owner 的串行上下文里执行</b>：缓存本身的
 *       {@code compute} 只保证单次更新不丢，不保证「读到的够不够」在两次更新之间仍然成立。</li>
 * </ul>
 *
 * <h2>崩溃窗口</h2>
 * 进程崩溃时，未刷库的更新会丢（库回退到上一份快照）。这与「缓存最多落后多久」
 * 是同一个数，由刷库间隔决定；需要更强保证的表不要用本模式。
 *
 * <h2>并发</h2>
 * {@link #get} 可被任意线程调用；{@link #update} 必须在该 key 的串行上下文里调用
 * （见上）；{@link #flush()} 与 {@link #flushOwner(Object)} 可以并发 —— 两者写的是
 * 同一版本时值相同（绝对值幂等），版本变了则保留脏标记等下一轮。
 * 本类不使用 {@code synchronized}（本仓库约定）。
 *
 * @param <K> 所有者键（例如 userId）
 * @param <V> 完整状态（不可变）
 */
public final class SnapshotStore<K, V> implements FlushStep {

    /**
     * 缓存槽：值 + 版本 + 是否待落库。
     *
     * <p>不可变：所有改动都换一个新实例，这样刷库线程拿到的永远是「一个不会变的快照」。
     */
    private record Slot<V>(V value, long version, boolean dirty) {

        Slot<V> updated(V next) {
            return new Slot<>(next, version + 1, true);
        }

        Slot<V> cleared() {
            return dirty ? new Slot<>(value, version, false) : this;
        }
    }

    private final String table;

    private final SnapshotSource<K, V> source;

    private final ConcurrentHashMap<K, Slot<V>> slots = new ConcurrentHashMap<>();

    /**
     * 脏 key 数。
     *
     * <p>它必须 O(1)：{@code FlushTarget.pendingCount()} 每 200ms 被调用一次，
     * 现场遍历全部在线用户是 O(用户数)。计数的增减在 {@code compute} <b>之外</b>做 ——
     * {@code ConcurrentHashMap.compute} 在竞争下可能重试回调，把计数放进回调里会重复加减。
     */
    private final AtomicInteger dirtyCount = new AtomicInteger();

    /**
     * @param table  表名（必须已在 {@link TableWritePolicy} 登记为 {@link WriteMode#SNAPSHOT}）
     * @param source 读写库的适配器
     */
    public SnapshotStore(String table, SnapshotSource<K, V> source) {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("表名不能为空");
        }
        this.table = table;
        WriteModeGuard.require(table, WriteMode.SNAPSHOT);
        this.source = Objects.requireNonNull(source, "source 不能为 null");
    }

    /** 表名。 */
    public String table() {
        return table;
    }

    /**
     * 读一个 key 的完整状态：缓存命中直接返回，未命中才从库加载并放进缓存。
     *
     * <p><b>不标记脏</b>：加载只是读，不改变状态。
     *
     * @param key 所有者键
     * @return 完整状态（不可变）
     */
    public V get(K key) {
        Objects.requireNonNull(key, "key 不能为 null");
        Slot<V> slot = slots.get(key);
        if (slot != null) {
            return slot.value();
        }
        // 加载放在 map 的桶锁之外：慢查询不能挡住同一个桶里的其它 key。
        V loaded = requireLoaded(key);
        Slot<V> created = new Slot<>(loaded, 0L, false);
        Slot<V> existing = slots.putIfAbsent(key, created);
        return (existing != null ? existing : created).value();
    }

    /**
     * 读一个 key 的值与当前缓存版本。
     *
     * <p>版本随每次 {@link #update} +1；首次从库加载为 0。因此它只在<b>本进程、本次缓存生命周期</b>
     * 内有意义：release / 重启后会重置，不能当作跨重启的持久化修订号。
     * 本方法一次取同一个不可变 {@link Slot}，不会出现「值与版本来自两次读取」。
     */
    public VersionedValue<V> getVersioned(K key) {
        V value = get(key);
        Slot<V> slot = slots.get(key);
        if (slot == null) {
            // get 与读取之间被 release 淘汰：重新加载后再取一次，仍返回同一槽的值与版本。
            value = get(key);
            slot = slots.get(key);
        }
        if (slot == null) {
            throw new IllegalStateException("快照 key 在加载后仍不在缓存中：" + key);
        }
        return new VersionedValue<>(slot.value(), slot.version());
    }

    /** 不可变值 + 它对应的缓存版本。 */
    public record VersionedValue<V>(V value, long version) {
    }

    /**
     * 改一个 key 的状态（<b>必须在 owner 的串行上下文里调用</b>）。
     *
     * @param key    所有者键
     * @param change 由当前状态算出新状态（不能返回 {@code null}）
     * @return 新状态
     */
    public V update(K key, UnaryOperator<V> change) {
        Objects.requireNonNull(key, "key 不能为 null");
        Objects.requireNonNull(change, "change 不能为 null");
        // 预热：把首次加载放到 compute 外（compute 内做慢查询会锁住同一个桶）。
        get(key);
        Slot<V> updated = applyToSlot(key, old -> {
            Slot<V> base = old;
            if (base == null) {
                // 预热与 compute 之间被 release 淘汰了：必须重新加载，否则会基于空状态算。
                base = new Slot<>(requireLoaded(key), 0L, false);
            }
            V next = Objects.requireNonNull(change.apply(base.value()),
                    "change 不能返回 null（清空请返回不可变空状态）");
            return base.updated(next);
        });
        return updated.value();
    }

    /**
     * 只刷一个 key（跨模式提交用，例如「先落库物品、再标记邮件已领」）。
     *
     * <p><b>为什么不等全局刷库</b>：全局刷库可能正在写几千个 key，等它等于把玩家卡住；
     * 这里只写这一个 key。它与全局刷库并发时写的是同一版本的值（绝对值幂等），
     * 版本变了则保留脏标记。
     *
     * @param key 所有者键
     * @return {@code true} = 这次确实写了；{@code false} = 本来就没有待落库内容
     * @throws RuntimeException 写失败（条目保持脏，下一轮重试）
     */
    public boolean flushOwner(K key) {
        Objects.requireNonNull(key, "key 不能为 null");
        Slot<V> captured = slots.get(key);
        if (captured == null || !captured.dirty()) {
            return false;
        }
        source.write(List.of(new SnapshotEntry<>(key, captured.value())));
        applyToSlot(key, old -> old != null && old.dirty() && old.version() == captured.version()
                ? old.cleared() : old);
        return true;
    }

    /**
     * 释放一个 key：先刷库，干净了才淘汰。
     *
     * <p>用户下线 / 离线写结束 / 交接完成时调用，缓存才不会随活跃用户数无限增长。
     * <b>刷失败时保留脏数据</b>（不淘汰），由周期刷库继续重试 —— 淘汰掉就等于丢玩家资产。
     *
     * @param key 所有者键
     * @return {@code true} = 已淘汰；{@code false} = 还有脏数据，留在缓存里
     */
    public boolean release(K key) {
        Objects.requireNonNull(key, "key 不能为 null");
        try {
            flushOwner(key);
        } catch (RuntimeException e) {
            return false;
        }
        Slot<V> remaining = applyToSlot(key, old -> old != null && !old.dirty() ? null : old);
        return remaining == null;
    }

    /** 待落库的 key 数（O(1)）。 */
    @Override
    public int pendingCount() {
        return dirtyCount.get();
    }

    /** 缓存里的 key 数（在线用户数 + 只读过没释放的用户）。 */
    public int size() {
        return slots.size();
    }

    /**
     * 把缓存条目淘汰到不超过 {@code maxEntries} 个（只淘汰干净条目）。
     *
     * <p>它是安全阀，不是主淘汰路径：主路径是用户下线时 {@link #release(Object)}。
     * 脏条目一律不淘汰（淘汰就是丢数据）。
     *
     * @param maxEntries 目标上限
     * @return 实际淘汰数
     */
    public int evictCleanTo(int maxEntries) {
        if (maxEntries < 0) {
            throw new IllegalArgumentException("maxEntries 不能为负：" + maxEntries);
        }
        int removed = 0;
        for (K key : slots.keySet()) {
            if (slots.size() <= maxEntries) {
                break;
            }
            Slot<V> remaining = applyToSlot(key, old -> old != null && !old.dirty() ? null : old);
            if (remaining == null) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * 把全部脏 key 的整份状态写成绝对值。
     *
     * <p>失败时：{@link SnapshotWriteException} 带上已完成的 key，只清那些的脏标记；
     * 其它异常视为全部未完成，全部保持脏。
     */
    @Override
    public FlushTarget.FlushOutcome flush() {
        return flushWhere(key -> true);
    }

    /**
     * 只刷满足过滤条件的脏 key（按单元排空用：只落该单元用户的余额，不影响其他单元）。
     *
     * <p>写成功后的清理与失败语义与 {@link #flush()} 完全一致；过滤只决定「这一轮选哪些 key」。
     */
    public FlushTarget.FlushOutcome flushWhere(java.util.function.Predicate<K> filter) {
        Objects.requireNonNull(filter, "filter 不能为 null");
        List<SnapshotEntry<K, V>> entries = new ArrayList<>();
        Map<K, Long> captured = new LinkedHashMap<>();
        for (Map.Entry<K, Slot<V>> entry : slots.entrySet()) {
            Slot<V> slot = entry.getValue();
            if (slot.dirty() && filter.test(entry.getKey())) {
                entries.add(new SnapshotEntry<>(entry.getKey(), slot.value()));
                captured.put(entry.getKey(), slot.version());
            }
        }
        if (entries.isEmpty()) {
            return FlushTarget.FlushOutcome.none();
        }
        try {
            source.write(entries);
            clearCaptured(captured, null);
            return new FlushTarget.FlushOutcome(entries.size(), "keys=" + entries.size());
        } catch (SnapshotWriteException e) {
            // 只清「已经写成功」的那些；其余的下一轮重试。
            clearCaptured(captured, e.completedKeys());
            throw e;
        }
    }

    @Override
    public List<Map<String, Object>> snapshotPending() {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Map.Entry<K, Slot<V>> entry : slots.entrySet()) {
            Slot<V> slot = entry.getValue();
            if (!slot.dirty()) {
                continue;
            }
            Map<String, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("version", slot.version());
            wrapper.put("entry", source.encode(new SnapshotEntry<>(entry.getKey(), slot.value())));
            entries.add(wrapper);
        }
        return entries;
    }

    /**
     * 把落盘内容放回缓存（启动补写用）。
     *
     * <p><b>只允许在启动期、开始服务之前调用</b>：版本号是进程内计数器，
     * 跨重启比较没有绝对意义；这里按「落盘版本不低于缓存版本就覆盖」合并，
     * 前提是缓存里还没有本次启动之后的新写入。
     */
    @Override
    public int restorePending(List<Map<String, Object>> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        int restored = 0;
        for (Map<String, Object> raw : entries) {
            long version = ((Number) raw.get("version")).longValue();
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) raw.get("entry");
            SnapshotEntry<K, V> entry = source.decode(payload);
            Slot<V> updated = applyToSlot(entry.key(), old -> {
                if (old != null && old.version() >= version) {
                    return old;
                }
                return new Slot<>(entry.value(), version, true);
            });
            if (updated != null && updated.dirty() && updated.version() == version) {
                restored++;
            }
        }
        return restored;
    }

    /** 清掉「这一轮已写成功」的脏标记；版本变过的保持脏。 */
    private void clearCaptured(Map<K, Long> captured, Set<?> onlyCompleted) {
        for (Map.Entry<K, Long> entry : captured.entrySet()) {
            if (onlyCompleted != null && !onlyCompleted.contains(entry.getKey())) {
                continue;
            }
            applyToSlot(entry.getKey(), old -> old != null && old.dirty()
                    && old.version() == entry.getValue() ? old.cleared() : old);
        }
    }

    /**
     * 对槽位做一次原子改动，并在<b>回调之外</b>维护脏计数。
     *
     * <p>回调可能被 {@code compute} 因竞争重试多次，所以计数不能放在回调里；
     * 这里记录最后一次（也就是真正提交的那次）看到的旧值，返回后再比较新旧状态。
     */
    private Slot<V> applyToSlot(K key, UnaryOperator<Slot<V>> change) {
        AtomicReference<Slot<V>> previous = new AtomicReference<>();
        Slot<V> updated = slots.compute(key, (k, old) -> {
            previous.set(old);
            return change.apply(old);
        });
        Slot<V> old = previous.get();
        boolean wasDirty = old != null && old.dirty();
        boolean isDirty = updated != null && updated.dirty();
        if (!wasDirty && isDirty) {
            dirtyCount.incrementAndGet();
        } else if (wasDirty && !isDirty) {
            dirtyCount.decrementAndGet();
        }
        return updated;
    }

    private V requireLoaded(K key) {
        V loaded = source.load(key);
        return Objects.requireNonNull(loaded,
                "SnapshotSource.load 返回了 null：没有行时请返回不可变的空状态（key=" + key + "）");
    }
}
