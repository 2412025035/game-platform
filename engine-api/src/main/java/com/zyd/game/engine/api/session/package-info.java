/**
 * 会话契约：我把 {@code Session} / {@code SessionIdentifier}（会话与轻量引用）、
 * {@code SessionCloseReason}、四个会话事件（{@code SessionCommonEvent} 及其三个子类）、
 * {@code MsgSeqGenerator}（序号生成器抽象）。
 *
 * <p>
 * <b>定位</b>：业务方写事件订阅者（{@code @Subscribe}）或处理器时要读会话状态，
 * 只需要本包。会话实现（{@code SessionImpl} / {@code SessionManager} / 传输相关的
 * {@code SessionRequestLane} 等）在 engine 运行时模块。
 *
 * <p>
 * <b>并发约定</b>：{@code Session} 的属性映射与状态位由实现类保证并发可见；
 * 会话事件由运行时投递到该会话的串行上下文，因此订阅者不会与同一会话的业务消息并发。
 */
package com.zyd.game.engine.api.session;