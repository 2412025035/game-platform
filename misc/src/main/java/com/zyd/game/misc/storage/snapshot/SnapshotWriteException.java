package com.zyd.game.misc.storage.snapshot;

import java.util.Set;

/**
 * <b>快照写库部分失败</b>：带上「已经写成功的 key」。
 *
 * <h2>为什么必须带已完成集合</h2>
 * 一次刷库会把很多 key 的整份状态交给 {@link SnapshotSource#write}，实现通常按分片/表
 * 拆成多条语句。中途失败时，前面的语句已经提交了。调用方据此只保留<b>没写成功的 key</b>
 * 为脏；把已成功的也标脏会让它们在下一轮再写一次 —— 绝对值语义下不会多，但会让
 * 「写成功」与「还在重试」这两件事混在一起，告警与积压计数都失真。
 *
 * <p><b>键的类型</b>：异常不带泛型（Java 不允许抛泛型异常），
 * {@link #completedKeys()} 里的元素与 {@link SnapshotSource#write} 收到的
 * {@link SnapshotEntry#key()} 同类型；调用方用 {@code equals} 比对。
 */
public class SnapshotWriteException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient Set<?> completedKeys;

    /**
     * @param message       说明失败在哪个目标/哪条语句
     * @param completedKeys 已经写成功的 key（不可变副本）
     * @param cause         底层异常
     */
    public SnapshotWriteException(String message, Set<?> completedKeys, Throwable cause) {
        super(message, cause);
        this.completedKeys = completedKeys == null ? Set.of() : Set.copyOf(completedKeys);
    }

    /** 已经写成功的 key。 */
    public Set<?> completedKeys() {
        return completedKeys;
    }
}
