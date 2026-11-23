package com.zyd.game.base.util;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>FIFO 缓存</b>：容量满时按插入顺序挤出最老的元素；支持逐元素空闲超时与移除回调。
 *
 * <p><b>定位</b>：替换外部工具模块里的 {@code FIFOCache}。本工程只用到 FIFO 一种策略
 * （离线用户缓存），没有 LRU / 定时扫描 —— 需要时再加，不要在调用点各写一套。
 *
 * <p><b>为什么必须支持移除回调</b>：本缓存装的是「离开缓存就必须销毁的对象」（离线用户，
 * 属性与连接挂在上面）。淘汰有三条路，语义不同（见 {@link RemoveReason}）：
 * 过期与容量挤出必须销毁，显式 {@code remove} 常常是「摘出来复用」，不能销毁。
 *
 * <p><b>并发</b>：内部用 {@link ReentrantLock}（模块内禁用 {@code synchronized}）。
 * 回调在<b>持锁状态</b>下执行，实现约定见 {@link RemoveCallback}。
 * 读路径也加锁：{@code get} 可能顺手删过期项，属于写操作。
 *
 * <p><b>容量</b>：{@code maxSize <= 0} 表示不限制容量（只受超时约束）。
 *
 * <p><b>超时</b>：{@code put(key, value, timeoutMs)} 里 {@code timeoutMs <= 0} 表示不过期；
 * 过期判定是<b>惰性</b>的（读或 {@link #prune()} 时才清理），没有后台线程。
 */
public final class FifoCache<K, V> {

    private final int maxSize;

    private final LinkedHashMap<K, Entry<V>> entries = new LinkedHashMap<K, Entry<V>>();

    private final ReentrantLock lock = new ReentrantLock();

    private volatile RemoveCallback<K, V> removeCallback;

    public FifoCache(int maxSize) {
        this.maxSize = maxSize;
    }

    /**
     * 设置移除回调；传 {@code null} 取消。
     *
     * <p><b>必须在放入对象之前设置</b>：否则第一次淘汰就已经漏掉了。
     */
    public void setRemoveCallback(RemoveCallback<K, V> callback) {
        this.removeCallback = callback;
    }

    /** 读；不存在或已过期返回 {@code null}（过期项会被顺手移除并回调 {@link RemoveReason#EXPIRED}）。 */
    public V get(K key) {
        lock.lock();
        try {
            Entry<V> entry = entries.get(key);
            if (entry == null) {
                return null;
            }
            if (entry.isExpired(System.currentTimeMillis())) {
                entries.remove(key);
                notifyRemoved(key, entry.value, RemoveReason.EXPIRED);
                return null;
            }
            return entry.value;
        } finally {
            lock.unlock();
        }
    }

    /** 写入（不过期）。 */
    public void put(K key, V value) {
        put(key, value, 0L);
    }

    /**
     * 写入并设置空闲超时。
     *
     * <p>容量已满且是<b>新键</b>时，先按插入顺序挤出最老的（回调 {@link RemoveReason#STRATEGY_WEED_OUT}）。
     * 覆盖已有键<b>不</b>触发挤出，也不回调。
     */
    public void put(K key, V value, long timeoutMs) {
        lock.lock();
        try {
            if (!entries.containsKey(key) && maxSize > 0 && entries.size() >= maxSize) {
                Iterator<Map.Entry<K, Entry<V>>> iterator = entries.entrySet().iterator();
                if (iterator.hasNext()) {
                    Map.Entry<K, Entry<V>> eldest = iterator.next();
                    iterator.remove();
                    notifyRemoved(eldest.getKey(), eldest.getValue().value, RemoveReason.STRATEGY_WEED_OUT);
                }
            }
            long expireAt = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : 0L;
            entries.put(key, new Entry<V>(value, expireAt));
        } finally {
            lock.unlock();
        }
    }

    /** 显式移除（回调 {@link RemoveReason#MANUAL_REMOVE}）；不存在时什么也不做。 */
    public void remove(K key) {
        lock.lock();
        try {
            Entry<V> removed = entries.remove(key);
            if (removed != null) {
                notifyRemoved(key, removed.value, RemoveReason.MANUAL_REMOVE);
            }
        } finally {
            lock.unlock();
        }
    }

    /** 清空（逐项回调 {@link RemoveReason#MANUAL_REMOVE}）。 */
    public void clear() {
        lock.lock();
        try {
            List<Map.Entry<K, Entry<V>>> snapshot = new ArrayList<Map.Entry<K, Entry<V>>>(entries.entrySet());
            entries.clear();
            for (Map.Entry<K, Entry<V>> entry : snapshot) {
                notifyRemoved(entry.getKey(), entry.getValue().value, RemoveReason.MANUAL_REMOVE);
            }
        } finally {
            lock.unlock();
        }
    }

    /** 清理所有过期项，返回清理个数。 */
    public int prune() {
        lock.lock();
        try {
            long now = System.currentTimeMillis();
            List<K> expired = new ArrayList<K>();
            for (Map.Entry<K, Entry<V>> entry : entries.entrySet()) {
                if (entry.getValue().isExpired(now)) {
                    expired.add(entry.getKey());
                }
            }
            for (K key : expired) {
                Entry<V> removed = entries.remove(key);
                if (removed != null) {
                    notifyRemoved(key, removed.value, RemoveReason.EXPIRED);
                }
            }
            return expired.size();
        } finally {
            lock.unlock();
        }
    }

    /** 当前键集合的快照（顺序即插入顺序）。 */
    public Collection<K> keys() {
        lock.lock();
        try {
            return new ArrayList<K>(entries.keySet());
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return entries.size();
        } finally {
            lock.unlock();
        }
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    private void notifyRemoved(K key, V value, RemoveReason reason) {
        RemoveCallback<K, V> callback = removeCallback;
        if (callback != null) {
            callback.onRemove(key, value, reason);
        }
    }

    private static final class Entry<V> {

        private final V value;

        /** 0 表示不过期。 */
        private final long expireAt;

        private Entry(V value, long expireAt) {
            this.value = value;
            this.expireAt = expireAt;
        }

        private boolean isExpired(long now) {
            return expireAt > 0 && now >= expireAt;
        }
    }
}
