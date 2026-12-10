package com.zyd.game.gameserver.compat;

import java.util.Objects;

import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.transport.TransportManager;

/**
 * {@link SessionCloser} 的<b>自有引擎</b>实现：转发到 {@code TransportManager.closeSessionAsyn}。
 *
 * <p><b>为什么不是 {@code ServerContext}</b>：engine-api 没有关闭会话的入口（只有
 * {@code isClosed}/{@code isWillClose}），而运行时模块的 {@code TransportManager} 是 public 的。
 * 组合根拿得到 {@code GameServerEngine.getTransportManager()}，就在这里注入。
 * 将来 engine-api 补上入口后，本类改一行转发目标即可，业务侧不用动。
 *
 * <p><b>为什么抽一个 {@link EngineCloseAction}</b>：{@code TransportManager} 是引擎命令链的一部分，
 * 构造它要拉起传输与 actor；用例只需要断言「标识、原因、延迟原样传下去」，所以这里接受一个函数式依赖，
 * 生产入口 {@link #of(TransportManager)} 再绑到真实实现。
 *
 * <p><b>并发</b>：无状态（只有 action 引用），线程安全；{@code TransportManager.closeSessionAsyn}
 * 本身按会话归属找引擎，找不到时什么也不做（见接口注释里的语义）。
 */
public final class EngineSessionCloser implements SessionCloser {

    /** 真正去关会话的动作（生产实现是 {@code TransportManager::closeSessionAsyn}）。 */
    @FunctionalInterface
    public interface EngineCloseAction {
        void close(SessionIdentifier session, String reason, int delayMs);
    }

    private final EngineCloseAction action;

    EngineSessionCloser(EngineCloseAction action) {
        this.action = Objects.requireNonNull(action);
    }

    /** 生产入口：绑到运行时传输管理器。 */
    public static EngineSessionCloser of(TransportManager transportManager) {
        Objects.requireNonNull(transportManager, "transportManager");
        return new EngineSessionCloser(transportManager::closeSessionAsyn);
    }

    @Override
    public void closeSessionAsyn(SessionIdentifier session, String reason, int delayMs) {
        action.close(session, reason, delayMs);
    }
}
