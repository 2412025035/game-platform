package com.zyd.game.gm.risk;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>决策面的实体来源：最近发布过信号的实体（内存环形表）</b>。
 *
 * <h2>为什么不在 Redis 里扫描</h2>
 * {@code KEYS} / {@code SCAN} 在生产上要么阻塞要么全遍历；决策面只需要「最近有点动静的
 * 实体」。写入方每发布一个信号，就把 {@code (type, id)} 记到这里（去重、有界、最旧的被淘汰），
 * 决策面每轮从这里取。
 *
 * <h2>淘汰的含义</h2>
 * 被淘汰的实体只是「下一轮不再主动看它」；如果它仍在出事，写入方每轮覆盖写会把它重新记进来。
 * 停止出事的实体自然过期，这正是想要的衰减。
 *
 * <p><b>并发</b>：显式锁（仓库约定禁用 {@code synchronized}）；临界区只有链表与集合操作。
 */
public final class RecentEntityIndex implements EntitySource {

    private final int capacity;

    /** 插入顺序即淘汰顺序：访问时删了再插到尾部。 */
    private final java.util.LinkedHashMap<String, String[]> order = new java.util.LinkedHashMap<>();

    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();

    public RecentEntityIndex(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity 必须为正：" + capacity);
        }
        this.capacity = capacity;
    }

    /** 记一个实体（已存在则移到最新）。 */
    public void touch(String type, String id) {
        if (type == null || id == null) {
            return;
        }
        String key = type + ':' + id;
        lock.lock();
        try {
            order.remove(key);
            order.put(key, new String[] { type, id });
            while (order.size() > capacity) {
                order.remove(order.keySet().iterator().next());
            }
        } finally {
            lock.unlock();
        }
    }

    /** 当前实体（最新的在最后），作为 {@link EntitySource} 的输入。 */
    @Override
    public List<String[]> entities() {
        lock.lock();
        try {
            return new ArrayList<>(order.values());
        } finally {
            lock.unlock();
        }
    }

    /** 当前规模。 */
    public int size() {
        lock.lock();
        try {
            return order.size();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String name() {
        return "recent-entity-index";
    }
}
