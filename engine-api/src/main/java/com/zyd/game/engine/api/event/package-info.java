/**
 * 通用事件总线：发布-订阅的机制本体。我刻意让它<b>与会话无关</b>，于是它是依赖图里最低的一层。
 *
 * <p>
 * <b>为什么 {@code eventbus} 包没有了</b>：2026-10-10 重排前，"事件类型"在 {@code event}、
 * "总线实现"在 {@code eventbus} —— 同一件事被切成两个包。现在合并到本包。
 *
 * <p>
 * <b>2026-10-12 又拆出去一半</b>：{@code event} 原先同时装着"通用总线"与"会话事件"
 * （{@code SessionCommonEvent} / {@code SessionCloseEvent} / {@code SessionIdleEvent} /
 * {@code AdminRequestEvent}）以及把事件投递到会话串行上下文的接线
 * （{@code EventBusProvider}）。后三样都<b>携带 {@code Session}</b>，于是形成
 * {@code event <-> session}；它们已全部归入 {@code session}。搬完之后本包
 * <b>对 {@code session} 零依赖</b>，成为依赖图里<b>最低的一层</b>。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.api.event.EventBus}（按事件类型匹配订阅者）/
 * {@link com.zyd.game.engine.api.event.EventDispatcher}（分发策略：同步 / 线程池 / 按会话分片）/
 * {@link com.zyd.game.engine.api.event.Subscribe}（注解）/
 * {@link com.zyd.game.engine.api.event.EventSubscriber}（订阅者，反射调用回调）。
 *
 * <p>
 * <b>依赖方向</b>：本包<b>不依赖模块内任何其它包</b>（只有 JDK 的
 * {@code java.lang.reflect} / {@code java.util}）。谁都能用它，它不依赖谁。
 *
 * <p>
 * <b>边界</b>：{@code EventSubscriber.dispatchEvent} 把回调异常包装成
 * {@code RuntimeException} 抛出 —— 本包<b>不</b>吞异常；
 * "分发失败只记日志、不打断主流程"是使用方（{@code EventBusProvider}）的策略，不是本包的。
 */
package com.zyd.game.engine.api.event;