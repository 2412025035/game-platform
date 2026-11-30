package com.zyd.game.misc.writebehind;

import java.util.Optional;

/**
 * <b>刷库间隔的参数来源</b>：把「读运营参数」与「刷库节奏」解耦。
 *
 * <p><b>为什么要这个端口</b>：公共层（{@code misc}）不认识游戏服的参数缓存
 * （{@code GameParams} 在 {@code mainserver}），也不该认识 —— 那会让 GM / 跨服想用刷库抽象时
 * 被迫拖上一个游戏服类。所以这里只声明「按 (表, 键) 取一个字符串」，
 * 由宿主的组合根去适配。
 *
 * <p><b>实现必须 O(1) 且不抛</b>：它会被每 200ms 一次的调度节拍调用。
 * 取不到（未启用参数库、键不存在）返回空 —— 那正是「走默认值」的正常情况。
 *
 * <p><b>并发</b>：实现必须线程安全。
 */
public interface FlushParamSource {

    /** 没有参数来源（单元测试、演算进程）：一切走默认值。 */
    FlushParamSource NONE = (table, key) -> Optional.empty();

    /**
     * 取一个参数值。
     *
     * @param table 表名（刷库抽象里就是 {@link FlushTarget#name()}）
     * @param key   键名（{@link FlushRegistry#INTERVAL_KEY}）
     * @return 原始字符串；没有这个键时为空
     */
    Optional<String> text(String table, String key);
}
