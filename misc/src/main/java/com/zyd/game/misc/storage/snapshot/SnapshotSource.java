package com.zyd.game.misc.storage.snapshot;

import java.util.List;
import java.util.Map;

/**
 * <b>快照模式的数据来源与落库口</b>：{@link SnapshotStore} 只负责缓存与版本，
 * 真正读写数据库的是实现类。
 *
 * <h2>实现者必须保证的四件事</h2>
 * <ul>
 *   <li><b>{@link #load} 返回完整状态</b>：一个 key 的全部行一次读出来。只读一部分会让
 *       「整份状态写回」把没读到的行当成 0；</li>
 *   <li><b>{@link #write} 写绝对值且幂等</b>：同一份状态写两次结果相同。
 *       这是「失败重试不需要回并未写组」的前提；</li>
 *   <li><b>部分失败要精确报告</b>：已经写成功的那部分 key 放进
 *       {@link SnapshotWriteException#completedKeys()}，否则调用方会把它们当成没写、
 *       再写一次（绝对值幂等，重复写不会多，但会浪费一次往返；真正危险的是反过来 ——
 *       把没写的当成写了）；</li>
 *   <li><b>编解码可逆</b>：{@link #encode} 与 {@link #decode} 用于关服兜底（落盘/补写），
 *       值只允许 JDK 基本类型与它们的集合（{@code String} / {@code Number} /
 *       {@code Boolean} / {@code List} / {@code Map}），因为兜底文件是通用层写的。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@link #load} 可能被多个线程对不同 key 并发调用；
 * {@link #write} 可能被周期刷库与定向刷库（{@code flushOwner}）并发调用。
 * 实现必须容忍「同一个 key 被写两次」——按绝对值语义，两次结果相同。
 *
 * @param <K> 所有者键（例如 userId）
 * @param <V> 完整状态（不可变）
 */
public interface SnapshotSource<K, V> {

    /**
     * 读一个 key 的完整状态。
     *
     * <p>返回 {@code null} 视为实现错误：没有行时返回不可变的空状态，由调用方统一处理。
     *
     * @param key 所有者键
     * @return 完整状态；不能为 {@code null}
     */
    V load(K key);

    /**
     * 把一批 key 的完整状态写成绝对值。
     *
     * @param entries 待写状态（调用方保证非空）
     * @throws SnapshotWriteException 部分或全部失败（带已完成的 key）
     */
    void write(List<SnapshotEntry<K, V>> entries);

    /**
     * 把一份状态编码成可落盘的通用形状（关服兜底用）。
     *
     * @param entry 状态
     * @return 只含 JDK 基本类型与集合的 map
     */
    Map<String, Object> encode(SnapshotEntry<K, V> entry);

    /**
     * 把落盘内容解码回状态（启动补写用）。
     *
     * @param entry 编码后的 map
     * @return 状态
     */
    SnapshotEntry<K, V> decode(Map<String, Object> entry);
}
