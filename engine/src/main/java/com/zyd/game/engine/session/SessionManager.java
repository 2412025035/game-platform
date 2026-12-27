package com.zyd.game.engine.session;

import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.event.EventBus;
import com.zyd.game.engine.api.exception.IllegalSessionIdException;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.log.LogContext;
import com.zyd.game.engine.api.session.SessionCloseEvent;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.api.session.SessionIdleEvent;
import com.zyd.game.engine.session.SessionScheduler.SessionScheduleCommand;
import com.zyd.game.engine.session.SessionScheduler.SessionScheduleType;
import io.netty.buffer.ByteBuf;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 会话管理器抽象基类，实现 {@link ISessionManager} 接口。
 * <p>
 * 核心职责：
 * <ul>
 *   <li>会话注册与查找：维护 sessionId → SessionImpl 的映射</li>
 *   <li>会话关闭：标记 willClose → 发布 SessionCloseEvent → 从 Channel 关闭</li>
 *   <li>空闲检测：通过 {@link SessionScheduler} 定时扫描并踢出空闲会话</li>
 *   <li>消息发送：按 sessionId 查找会话并写出消息</li>
 * </ul>
 * <p>
 * 作为 {@link Command} 参与服务器生命周期，启动时注册定时任务，关闭时清理所有会话。
 * <p>
 * 子类实现：{@code TcpSessionManager}（TCP）与 {@code WebSocketSessionManager}（WebSocket）。
 * 它们是包内可见类型，无法用 {@code @see} 链接，故以文本形式给出。
 *
 * @see ISessionManager
 * @see SessionImpl
 */
public abstract class SessionManager extends Command implements ISessionManager {

    private final SessionRuntimeView runtime;
    private final NewSessionHandler newSessionHandler;
    private final SessionScheduler sessionScheduler;
    private final CloseSessionHandler closeSessionHandler;
    private final ConcurrentHashMap<Integer, SessionImpl> registeredSessionMap;
    /** P1-3：空闲判定策略在扫描线程上复用，每轮用当前配置刷新阈值（热更新语义不变）。 */
    private final SessionIdlePolicy idlePolicy = SessionIdlePolicy.of(0, 0, 1, 0);
    /**
     * 会话归属监听（P1-4，2026-12-07）：默认空实现，由传输层注入。
     * <p>
     * {@code volatile}：注入发生在引擎构造期（传输层），读取发生在会话建立/关闭路径
     * （IO 线程与调度线程）。注入后只读，不需要更强的同步。
     */
    private volatile SessionOwnershipListener ownershipListener = SessionOwnershipListener.NOOP;
    //
    private Future<?> checkSessionStateFuture;

    /**
     * @param runtime 会话组件用到的引擎能力（窄视图，见 {@link SessionRuntimeView}）。
     *                <b>只收窄依赖，不改行为</b>：生产上就是 {@code GameServerEngine} 本身。
     */
	protected SessionManager(SessionRuntimeView runtime) {
        this.runtime = runtime;
        this.newSessionHandler = new NewSessionHandler(runtime.getConfig());
        this.sessionScheduler = new SessionScheduler(runtime.getThreadTrack());
        this.closeSessionHandler = new CloseSessionHandler(sessionScheduler);
        this.registeredSessionMap = new ConcurrentHashMap<>();
    }

    /**
     * 会话管理器属于传输层阶段。
     * <p>
     * 注意它并不由命令链调度：{@code AbstractTransportEngine} 在启动时手工调用
     * {@code sessionManager.execute()}。所以这里返回的阶段只用于表达"它属于哪一批资源"，
     * 真正决定它何时启动的是那个调用点。
     */
    @Override
    public LifecycleStage stage() {
        return LifecycleStage.TRANSPORT;
    }

    @Override
    protected void _executeOnce() throws Throwable {
        sessionScheduler.execute();
        this.checkSessionStateFuture = sessionScheduler.schedule(new SessionScheduleCommand(SessionScheduleType.WithFixedDelay, getProcessSessionJob(),
                ConfigConst.SESSION_PROCESS_TASK_SCHEDULER_INIT_DELAY_MS, ConfigConst.SESSION_PROCESS_TASK_SCHEDULER_PERIOD_MS, TimeUnit.MILLISECONDS));
    }

    @Override
    protected void _rollbackOnce() {
        Future<?> future = this.checkSessionStateFuture;
        if (future != null) future.cancel(false);
		handleCloseAllSession();
        //
        sessionScheduler.rollback();
    }

	private void handleCloseAllSession() {
		try {
			for (SessionImpl session : this.registeredSessionMap.values()) {
				closeSessionAsync(session, SessionCloseReason.SERVER_CLOSED, 0);
			}
			closeSession();
		} catch (Throwable t) {
			EngineLogger.defaultLog.error("<SessionManager> handleSessionAfterRollBack occur error", t);
		}
	}

	@Override
	public SessionImpl getSessionImpl(SessionIdentifier identifier) {
		SessionImpl sessionImpl = this.registeredSessionMap.get(identifier.getSessionIdKey());
		return sessionImpl != null && sessionImpl.identifierEquals(identifier) ? sessionImpl : null;
	}

    @Override
    public boolean checkSession(SessionImpl session) {
        return newSessionHandler.checkSession(session);
    }

    /**
     * 从会话表里摘掉一个会话。
     * <p>
     * <b>为什么没有返回值</b>：唯一的调用点（{@code closeSession()}）只关心"摘掉"，
     * 它自己已经持有那个 {@code SessionImpl}（在 {@code task.sessionImpl} 里），
     * 拿回被移除的对象没有任何用途。过去返回 {@code SessionImpl} 而无人使用 ——
     * 那是"看起来像 API、其实没人要"的返回值，删掉它才读得出调用点的真实意图。
     */
    private void removeSessionImpl(Integer sessionIdKey) {
        registeredSessionMap.remove(sessionIdKey);
    }

	@Override
	public int getRegisteredSessionCount() {
        return registeredSessionMap.size();
    }

	@Override
	public int getCloseSessionCount() {
        return this.closeSessionHandler.getCloseSessionCount();
    }

	@Override
	public void closeSessionAsync(SessionIdentifier identifier, String reason, int delayMs) {
        SessionImpl sessionImpl = getSessionImpl(identifier);
        closeSessionAsync(sessionImpl, reason, delayMs);
    }

    @Override
    public void closeSessionAsync(SessionImpl sessionImpl, String reason, int delayMs) {
        this.closeSessionHandler.addSessionCloseTaskAsyn(sessionImpl, reason, delayMs);
    }

    @Override
    public void sendResponseToSession(ByteBuf byteBuf, SessionIdentifier recipient, Byte messageType, Consumer<Boolean> listener) {
        SessionImpl sessionImpl = getSessionImpl(recipient);
		if (sessionImpl == null || sessionImpl.isClosed()) {
            //这里的手动释放很重要
            byteBuf.release();
            return;
        }
        // 【出站字节数必须在 writeOutByteBuf 之前取】（2026-12-10）：
        // writeOutByteBuf 会把 readerIndex 推到末尾、并在异步写出后释放缓冲，
        // 之后再读 readableBytes() 要么是 0、要么碰到已归还池的缓冲。
        // 口径与 EngineMetrics#onOutboundBytes 一致：长度前缀 + 类型 + 消息体，压缩后就是压缩后的值。
        int frameBytes = byteBuf.readableBytes();
        if (!sessionImpl.writeOutByteBuf(byteBuf, listener)) {
            //这里很重要，对于无法顺利发送的消息，需要手动release
            byteBuf.release();
        } else if (frameBytes > 0) {
            // 只在"会话真的接过去了"时计数：上面那条 return 与这里的分支都不算 ——
            // 它们代表这帧没写出去，把它们算进带宽会让人以为链路比实际更忙。
            // ACK 之类的协议帧不走这个方法（Udp/Kcp 直接调 writeOutByteBuf），所以这里量的就是业务响应。
            runtime.metrics().onOutboundBytes(frameBytes);
        }
    }

    @Override
    public void setOwnershipListener(SessionOwnershipListener listener) {
        this.ownershipListener = listener == null ? SessionOwnershipListener.NOOP : listener;
    }

    @Override
    public void addSessionImpl(SessionImpl session) {
        SessionImpl elderSession = registeredSessionMap.putIfAbsent(session.getSessionIdKey(), session);
        if (elderSession != null) {
            throw new IllegalSessionIdException(String.format("<SessionManager> session id(%d) already be used!", session.getSessionIdKey()));
        }
        // P2-1：会话建立计数（默认 NOOP）。
        runtime.metrics().onSessionOpened();
        // P1-4：把归属告诉传输层（全局路由索引）。放在最后：前面的步骤失败时不应该先记索引。
        ownershipListener.onSessionAdded(session);
    }

    /**
     * 会话成功关闭后的回调；默认什么都不做。
     * <p>
     * <b>为什么需要它</b>（2026-10-14 晚加 UDP）：{@code registeredSessionMap} 是按
     * {@code sessionIdKey} 索引的，而 UDP 还需要一张<b>对端地址 → 会话</b>的表才能把入站数据报
     * 归到某个会话上。那张表属于 UDP 的会话管理器，但"会话被关掉了"这件事发生在<b>这里</b>
     * （空闲踢人 / 关服 / 读异常三条路径最终都走到 {@code closeSession()}）——
     * 不给一个钩子的话，UDP 只能自己再挂一个定时任务去扫，或者干脆让那张表泄漏。
     * <p>
     * 调用时机：会话已从 {@code registeredSessionMap} 摘掉、计数已归还之后。
     * 此时 {@code sessionImpl} 已经 {@code closed}，回调里只应做"清理自己的索引"，不要再读写它。
     *
     * @param sessionImpl 刚关闭的会话
     */
    protected void onSessionClosed(SessionImpl sessionImpl) {
    }

    /**
     * "未通过验证的会话"在本管理器的<b>存活上限</b>（毫秒）；默认取
     * {@code session.validateTimeoutMS}。
     * <p>
     * <b>为什么是可覆写的钩子</b>（2026-10-15 加 UDP 认领）：{@link SessionIdlePolicy} 的
     * 第一条分支（"未验证且超过超时 → 关会话"）在 UDP 端点上的语义是"<b>未认领会话的回收超时</b>"，
     * 取值必须来自 {@code udp.claimTimeoutMS}。而 {@code SessionIdlePolicy} 是包内可见的
     * {@code final} class，{@code transport.udp} 里的类<b>连类型名都写不出来</b>
     * （与 {@code TransportEventLoopGroups} 同一个坑）—— 所以覆写点只能返回一个 {@code long}，
     * 由本类在 {@code session} 包里建策略。
     * <p>
     * <b>只影响"未验证"那一条分支</b>：已认领（已验证）的会话走空闲起始 / 空闲踢出，
     * 那两项仍然共用配置里的值 —— 也就是说 UDP 端点<b>不会</b>因此更早踢掉活跃玩家。
     * <p>
     * <b>它是每端点一个的</b>：{@code SessionManager} 每个传输引擎一个实例，
     * 所以同一个引擎上"UDP 用 claimTimeoutMS、TCP 用 validateTimeoutMS"是天然成立的。
     *
     * @return 正数（毫秒）
     */
    protected long validateTimeoutMS() {
        return runtime.getConfig().getSessionValidateTimeoutMS();
    }

    private Runnable getProcessSessionJob() {
        return () -> {
            checkSessionState();
            closeSession();
        };
    }

    private void checkSessionState() {
        idlePolicy.updateFromConfig(runtime, validateTimeoutMS());
        EventBus sessionCommonEventBus = runtime.getEventBusProvider().getSessionCommonEventBus();
        // 整轮用同一个时间基准：否则同一轮里先判定的会话与后判定的会话判据不同
        long now = System.nanoTime();
        for (SessionImpl sessionImpl : registeredSessionMap.values()) {
            // 单个会话的判定独立兜异常。原实现整轮共用一个 try，
            // 一个会话抛异常会让本轮后面的会话全部漏检（表现是"踢下线时快时慢"且没有规律）。
            // 另外逐会话挂上会话键：这条路径由定时器驱动、没有 traceId，
            // 但"谁被踢下线"必须能在日志收集端查出来（见 LogContext）。
            LogContext.Snapshot previous = LogContext.setSession(sessionImpl.getSessionIdKey());
            try {
                SessionIdlePolicy.Decision decision = idlePolicy.evaluate(sessionImpl, now);
                if (decision.needClose()) {
                    closeSessionHandler.addSessionCloseTask(sessionImpl, decision.closeReason());
                    continue;
                }
                for (int i = 0; i < decision.idleEventCount(); i++) {
                    sessionCommonEventBus.post(new SessionIdleEvent(sessionImpl));
                }
            } catch (Throwable t) {
                EngineLogger.defaultLog.error("<SessionManager> check session state error, sessionId={}", sessionImpl.getSessionIdKey(), t);
            } finally {
                LogContext.restore(previous);
            }
        }
    }

    /**
     * 处理一批待关闭的会话：把 {@code closeSessionAsync} 排进来的任务真正关掉。
     *
     * <p><b>为什么是包内可见而不是 private</b>：生产上只有会话处理任务（500ms 周期）调用它；
     * 用例需要「不等时钟、同步推进一次」来消除负载相关的偶发（见
     * {@code UdpSessionBindingTest#awaitClosed}：2026-12-03 全量回归压满机器时，
     * 5 秒内都没轮到那一次 tick，实测假红一次）。包内可见不扩大公开 API。
     *
     * <p><b>与定时任务并发调用是安全的</b>：待关闭队列是
     * {@link com.zyd.game.engine.util.CopyAndClearList}（复制 + 清空在同一个临界区里），
     * 每个任务只会被一个批次取走；{@link SessionImpl#close(String)} 对已关闭的会话返回 false。
     */
    void closeSession() {
        try {
            EventBus sessionCommonEventBus = runtime.getEventBusProvider().getSessionCommonEventBus();
            NewSessionHandler newSessionHandler = this.newSessionHandler;
            for (SessionCloseTask task : closeSessionHandler.getSessionCloseTaskList()) {
                SessionImpl sessionImpl = task.sessionImpl;
                // 同 checkSessionState：关服 / 踢人这类日志必须带上会话键，
                // 否则收集端只看到"close failed{}"，查不出是哪个会话
                LogContext.Snapshot previous = LogContext.setSession(sessionImpl.getSessionIdKey());
                try {
                    if (sessionImpl.close(task.reason)) {
                        removeSessionImpl(sessionImpl.getSessionIdKey());
                        onSessionClosed(sessionImpl);
                        newSessionHandler.descreaseIPAndChannelCounter(sessionImpl.getIP());
                        sessionCommonEventBus.post(new SessionCloseEvent(sessionImpl, task.reason));
                        // P2-1：会话关闭计数（默认 NOOP）。
                        runtime.metrics().onSessionClosed();
                        // P1-4：摘掉归属索引。放在最后：此时会话已不在表里、事件也已发布，
                        // 监听方只应清理自己的索引，不要再读写这个会话。
                        ownershipListener.onSessionClosed(sessionImpl);
                    } else {
                        EngineLogger.defaultLog.error("<SessionManager> close failed{}", sessionImpl);
                    }
                } catch (Throwable t) {
                    EngineLogger.defaultLog.error("<SessionManager> close session error, IP:{}", task.sessionImpl.getIP(), t);
                } finally {
                    LogContext.restore(previous);
                }
            }
        } catch (Throwable t) {
            EngineLogger.defaultLog.error("<SessionManager> closeSession occur error", t);
        }
    }

}