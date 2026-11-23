package com.zyd.game.base.util;

/**
 * 元素被移出缓存的原因：<b>回调必须据此决定「能不能销毁对象」</b>。
 *
 * <p><b>为什么不是一个布尔值</b>：三条路的后事完全不同 ——
 * <ul>
 *   <li>{@link #EXPIRED} / {@link #STRATEGY_WEED_OUT}：缓存<b>自己</b>丢弃对象，此后没人会再碰它，
 *       不销毁就是泄漏（属性、连接池、文件句柄都挂在这个对象上）；</li>
 *   <li>{@link #MANUAL_REMOVE}：调用方显式 {@code remove}，常见语义是「先摘出来再复用」——
 *       一律销毁会把即将复用的对象关掉。</li>
 * </ul>
 * 把三种原因混成一个 {@code boolean destroyed} 是踩过的坑：复用路径与淘汰路径必然有一边错。
 */
public enum RemoveReason {

    /** 过期（空闲超时）。 */
    EXPIRED,

    /** 容量满，按 FIFO 挤出最老的。 */
    STRATEGY_WEED_OUT,

    /** 调用方显式 {@code remove} / {@code clear}。 */
    MANUAL_REMOVE
}
