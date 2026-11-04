/**
 * 会话：一条客户端连接的服务端表示、会话表、空闲策略、关闭任务、请求泳道，
 * 以及<b>会话状态</b>——序号生成器、会话事件与事件总线接线。
 *
 * <p>
 * <b>为什么这个包是从 {@code transport} 里拆出来的</b>：2026-10-10 重排前
 * {@code transport} 有 15 个类，其中 12 个是会话（{@code Session} / {@code SessionImpl} /
 * {@code SessionManager} / {@code SessionIdentifier} / {@code SessionIdlePolicy} /
 * {@code CloseSessionHandler} / {@code NewSessionHandler} …），只有 3 个是传输骨架；
 * 而专设的 {@code session} 包当时只有请求泳道。现在"会话"归本包，"传输"只留骨架与两种实现。
 *
 * <p>
 * <b>2026-10-12 又归位了两组"会话状态"</b>（都是为了让包依赖成单向）：
 * <ul>
 * <li>{@link com.zyd.game.engine.api.session.MsgSeqGenerator} 与
 * {@link com.zyd.game.engine.session.DefaultMsgSeqGenerator} —— 序号是<b>每会话</b>状态
 * （{@code SessionImpl} 持有 {@code rqstSeqGenerator} / {@code rspnSeqGenerator} 两个字段），
 * 原先在 {@code message} 包，造成 {@code message <-> session}；</li>
 * <li>{@link com.zyd.game.engine.api.session.SessionCommonEvent} 及其三个子类
 * （{@code SessionCloseEvent} / {@code SessionIdleEvent} /
 * {@link com.zyd.game.engine.api.session.AdminRequestEvent}）与
 * {@link com.zyd.game.engine.session.EventBusProvider} —— 它们都<b>携带 {@code Session}</b>
 * （{@code SessionCommonEvent.session} 是 {@code public final} 字段），原先在 {@code event} 包，
 * 造成 {@code event <-> session}。</li>
 * </ul>
 *
 * <p>
 * <b>内容（运行时实现）</b>：{@link com.zyd.game.engine.session.SessionImpl}（会话本体）/
 * {@link com.zyd.game.engine.session.ISessionManager} 与
 * {@link com.zyd.game.engine.session.SessionManager}（会话表，本身是
 * {@link com.zyd.game.engine.api.core.Command}）/
 * {@link com.zyd.game.engine.session.SessionIdlePolicy} 与
 * {@link com.zyd.game.engine.session.SessionIdleView}（空闲判定）/
 * {@link com.zyd.game.engine.session.SessionCloseTask}（关闭语义）/
 * {@link com.zyd.game.engine.session.CloseSessionHandler} 与
 * {@link com.zyd.game.engine.session.NewSessionHandler} /
 * {@link com.zyd.game.engine.session.SessionRequestLane} 与
 * {@link com.zyd.game.engine.session.SessionRequestLaneCommand}（按会话串行化请求）/
 * {@link com.zyd.game.engine.session.SessionScheduler} /
 * {@link com.zyd.game.engine.session.EventBusProvider}（事件总线接线）。
 *
 * <p>
 * <b>契约侧已搬到 engine-api</b>（{@code com.zyd.game.engine.api.session}）：
 * {@code Session} / {@code SessionIdentifier}（会话与其轻量引用）、
 * {@code SessionCloseReason}、四个会话事件（{@code SessionCommonEvent} 及其三个子类）、
 * {@code MsgSeqGenerator}（序号生成器抽象，默认实现 {@code DefaultMsgSeqGenerator} 仍在本包）。
 * 判据：它们要么出现在业务方会读的签名上，要么是"每会话状态"的抽象；实现留在运行时。
 * {@code ISessionManager} <b>没有</b>搬过去 —— 它的方法签名直接出现 {@code SessionImpl}
 * （Netty 实现），属于运行时的内部接口，不是契约。
 *
 * <p>
 * <b>依赖方向</b>：{@code session -> core}、{@code -> config}、{@code -> util}、{@code -> log}、
 * {@code -> api.event}（只用通用总线 {@code EventBus}）、{@code -> api.session}、{@code -> 门面包}。
 * 三条双向边（{@code message} / {@code event} / {@code transport.tcp|websocket}）
 * 已于 2026-10-12 全部断掉，{@code session} 对传输实现的引用只剩 javadoc 里的全限定名。
 *
 * <p>
 * <b>并发约定</b>：会话表是并发容器；关闭动作走
 * {@link com.zyd.game.engine.session.SessionCloseTask} 在 Netty EventLoop 上执行 ——
 * <b>不能</b>在任意线程上直接关 Channel（Netty 的线程模型会拒绝或排队）。
 * 会话事件由 {@code EventBusProvider} 投递到
 * {@link com.zyd.game.engine.session.SessionRequestLane}，保证在会话绑定的串行上下文里执行。
 */
package com.zyd.game.engine.session;
