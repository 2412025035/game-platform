package com.zyd.game.misc.storage.snapshot;

import java.util.Objects;

/**
 * <b>快照模式下「一个所有者的一份完整状态」</b>：交给 {@link SnapshotSource#write} 的写入单位。
 *
 * <p>为什么写入单位是「整份状态」而不是「一个字段」：快照模式落库写的是绝对值，
 * 只有把同一个 key 的整份状态一起写，才不会出现「这一行写的是新值、那一行还是旧值」。
 * 一次刷库会把多个 key 的整份状态放在同一个列表里，由实现决定怎么合成一条多行语句。
 *
 * @param key   所有者键（例如 userId）
 * @param value 该键的完整状态（不可变；由实现定义形状）
 * @param <K>   键类型
 * @param <V>   状态类型
 */
public record SnapshotEntry<K, V>(K key, V value) {

    public SnapshotEntry {
        Objects.requireNonNull(key, "key 不能为 null");
        Objects.requireNonNull(value, "value 不能为 null（空状态请用不可变空对象，不要用 null）");
    }
}
