package com.zyd.game.engine.session;

/**
 * 会话归属监听（P1-4 全局路由索引的接线点，2026-12-07）。
 *
 * <h2>为什么需要它</h2>
 * 多引擎并存时，{@code TransportManager} 要回答"这个会话属于哪个引擎"。
 * 没有索引就只能线性遍历引擎（每次发送/查会话都要扫一遍）。
 * 而"会话什么时候建立/关闭"只有 {@link SessionManager} 知道 ——
 * 于是把这件事做成一个回调，由传输层（{@code AbstractTransportEngine}）注入实现。
 *
 * <h2>为什么接口放在 {@code session} 包</h2>
 * {@code session} 包不能反向依赖 {@code transport} 包（{@code PackageStructureTest} 禁止新增双向边），
 * 所以这里只定义"发生了什么"，"记到哪里"由注入方决定。
 *
 * <h2>调用时机与约束</h2>
 * <ul>
 *   <li>{@link #onSessionAdded}：会话已放进会话表之后；此时 {@code getSessionImpl} 能查到它。</li>
 *   <li>{@link #onSessionClosed}：会话已从会话表摘除、关闭事件已发布之后；此时<b>不要再读写这个会话</b>。</li>
 *   <li><b>实现必须很快</b>：这两次回调在会话建立/关闭路径上（关服时是批量），
 *       不能做 IO、不能阻塞；实现方（{@code TransportManager} 的索引）只做一次
 *       {@code ConcurrentHashMap} 写/删。</li>
 * </ul>
 *
 * <p>两个方法都有空实现：只需要其中一个回调的实现可以不写另一个。
 *
 * @see SessionManager#setOwnershipListener(SessionOwnershipListener)
 */
public interface SessionOwnershipListener {

    /** 未注入时的空实现。 */
    SessionOwnershipListener NOOP = new SessionOwnershipListener() {
    };

    /**
     * 会话已建立（已进入会话表）。
     *
     * @param session 新会话（非 {@code null}）
     */
    default void onSessionAdded(SessionImpl session) {
    }

    /**
     * 会话已关闭（已从会话表摘除）。
     *
     * @param session 刚关闭的会话（非 {@code null}；不要再用它发消息）
     */
    default void onSessionClosed(SessionImpl session) {
    }
}
