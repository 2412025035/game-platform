package com.zyd.game.gameserver.util;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>批量写库的缓冲区</b>：收集参数行，取走时一次性给出副本并清空。
 *
 * <p><b>为什么不是普通 {@code ArrayList}</b>：写库线程要「取走当前这一批、同时不清掉新进来的」。
 * 先 {@code new ArrayList(list)} 再 {@code list.clear()} 是两步，中间到达的行会丢
 * （或者被清掉却已经复制进上一批，导致重复写）。本类把「复制 + 清空」做成一个原子动作。
 *
 * <p><b>为什么要 shrink</b>：容量峰值往往远高于稳态（例如开服瞬间的登录日志）。
 * 不收缩的话那个大数组会一直挂在写库线程上。{@code clear()} 在「刚清掉的元素数 >= shrinkSize」时
 * 换一个新的 {@code ArrayList(initCapacity)}，把旧数组还给 GC。
 * 阈值用「元素数」而不是「容量」，是因为 {@code ArrayList} 的容量不可观测。
 *
 * <p><b>空的时候返回共享的空列表</b>：写库路径每次 flush 都会问一次，而绝大多数 tick 是空的。
 * 共享一个不可变空列表可以省掉每次一个 {@code ArrayList} 的分配。
 * <b>代价：调用方不得修改返回值</b> —— 它是 {@link Collections#emptyList()}，
 * 改它会抛 {@link UnsupportedOperationException}（这是有意的：静默改成功会让下一次 flush 拿到脏数据）。
 *
 * <p><b>并发</b>：{@link ReentrantLock} 保护 {@code list}。模块约定禁用 {@code synchronized}
 * （见仓库规则），所以不用它。锁只覆盖「一次 add / 一次 copy-and-clear」，
 * 临界区里没有 IO —— 取走的副本在锁外写库，否则写库会挡住所有业务线程的 add。
 */
public final class CopyAndClearList<T> {

    private static final List<Object> EMPTY = Collections.emptyList();

    private final ReentrantLock lock = new ReentrantLock();

    private final int initCapacity;

    private final int shrinkSize;

    /** 只在持锁时读写。 */
    private List<T> list;

    /**
     * @param initCapacity 新建底层列表的初始容量（也是收缩后的容量）
     * @param shrinkSize   清空时若元素数达到该值就收缩底层数组；{@code <= 0} 表示不收缩
     */
    public CopyAndClearList(int initCapacity, int shrinkSize) {
        if (initCapacity < 0) {
            throw new IllegalArgumentException("<CopyAndClearList> initCapacity 不能为负：" + initCapacity);
        }
        this.initCapacity = initCapacity;
        this.shrinkSize = shrinkSize;
        this.list = new ArrayList<T>(initCapacity);
    }

    public void add(T element) {
        lock.lock();
        try {
            list.add(element);
        } finally {
            lock.unlock();
        }
    }

    public void addAll(Collection<T> elements) {
        if (elements == null || elements.isEmpty()) {
            return;
        }
        lock.lock();
        try {
            list.addAll(elements);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 取走当前这一批并清空。
     *
     * @return 元素副本；<b>为空时返回共享的不可变空列表</b>（调用方不得修改）
     */
    @SuppressWarnings("unchecked")
    public List<T> getCopyListAndClear() {
        lock.lock();
        try {
            if (list.isEmpty()) {
                return (List<T>) EMPTY;
            }
            List<T> copy = new ArrayList<T>(list);
            clearLocked();
            return copy;
        } finally {
            lock.unlock();
        }
    }

    public void clear() {
        lock.lock();
        try {
            clearLocked();
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return list.size();
        } finally {
            lock.unlock();
        }
    }

    private void clearLocked() {
        int size = list.size();
        list.clear();
        if (shrinkSize > 0 && size >= shrinkSize) {
            list = new ArrayList<T>(initCapacity);
        }
    }
}
