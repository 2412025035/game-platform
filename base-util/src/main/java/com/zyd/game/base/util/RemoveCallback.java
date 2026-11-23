package com.zyd.game.base.util;

/**
 * 元素被移出缓存时的回调：{@link FifoCache} 在<b>持锁状态</b>下调用它。
 *
 * <p><b>实现约定</b>：
 * <ul>
 *   <li>回调里不要回调缓存本身（{@link java.util.concurrent.locks.ReentrantLock} 可重入，
 *       不死锁，但会看到半更新状态）；</li>
 *   <li>回调要快：它在缓存的写锁内执行，慢回调会把所有缓存访问一起拖住。销毁对象的
 *       {@code close()} 若可能阻塞，应由实现方转到别的线程 —— 本工程当前的实现是同步销毁，
 *       因为对象属性来自内存，不碰 IO；</li>
 *   <li>必须按 {@link RemoveReason} 区分处置（见该枚举的说明）。</li>
 * </ul>
 *
 * @param <K> 键类型
 * @param <V> 值类型
 */
public interface RemoveCallback<K, V> {

    /**
     * @param key    被移除的键
     * @param value  被移除的值
     * @param reason 移除原因；{@code null} 不会出现
     */
    void onRemove(K key, V value, RemoveReason reason);
}
