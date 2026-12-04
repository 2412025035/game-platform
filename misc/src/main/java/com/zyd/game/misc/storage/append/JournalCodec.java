package com.zyd.game.misc.storage.append;

import java.util.Map;

/**
 * <b>只追加行的落盘编解码</b>：把一条业务行变成可落盘的通用形状，反之亦然。
 *
 * <p>用途只有两个：关服兜底（{@code FlushStep.snapshotPending}）与本地 outbox 溢出。
 * 两者都要求「值只含 JDK 基本类型与集合」，公共层不认识业务类型。
 *
 * @param <T> 行类型
 */
public interface JournalCodec<T> {

    /**
     * 编码一行。
     *
     * @param row 行
     * @return 只含 {@code String} / {@code Number} / {@code Boolean} / {@code List} / {@code Map}
     */
    Map<String, Object> encode(T row);

    /**
     * 解码一行。
     *
     * @param row 编码后的 map
     * @return 行
     */
    T decode(Map<String, Object> row);
}
