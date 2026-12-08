package com.zyd.game.engine.session;
import com.zyd.game.engine.api.session.SessionIdentifier;

import io.netty.buffer.ByteBuf;

import java.util.function.Consumer;

/**
 * 会话管理器接口，定义会话的生命周期管理和消息发送能力。
 * <p>
 * 负责会话的注册、查找、关闭、状态检查，以及向会话发送下行消息。
 * 实现类同时继承 {@link com.zyd.game.engine.api.core.Command}，参与服务器的启动/关闭生命周期。
 * 具体实现为 {@code TcpSessionManager}（TCP）与 {@code WebSocketSessionManager}（WebSocket）。
 *
 * @see SessionManager
 */
public interface ISessionManager {
    /**
     * 执行初始化（启动调度器等）
     */
    void execute() throws Throwable;

    /**
     * 回滚（停止调度器等）
     */
    void rollback();

    void closeSessionAsync(SessionIdentifier sessionIdentifier, String reason, int delayMs);

    void closeSessionAsync(SessionImpl sessionImpl, String reason, int delayMs);

    void addSessionImpl(SessionImpl session);

    void sendResponseToSession(ByteBuf byteBuf, SessionIdentifier recipient, Byte messageType, Consumer<Boolean> listener);

    boolean checkSession(SessionImpl session);

	SessionImpl getSessionImpl(SessionIdentifier identifier);

	int getRegisteredSessionCount();

	int getCloseSessionCount();

    /**
     * 注入"会话归属"监听（P1-4 全局路由索引用）。
     * <p>
     * <b>默认空实现</b>：老的实现（以及用例里的最小替身）不需要改。
     * 传输层在构造引擎时注入，把"会话建立/关闭"记到自己的索引里。
     *
     * @param listener 监听；{@code null} 等价于 {@link SessionOwnershipListener#NOOP}
     */
    default void setOwnershipListener(SessionOwnershipListener listener) {
    }
}