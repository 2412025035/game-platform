package com.zyd.game.engine.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.zyd.game.engine.api.exception.IllegalSessionIdException;
import com.zyd.game.engine.api.metrics.EngineMetrics;
import com.zyd.game.engine.config.EngineConfig;
import com.zyd.game.engine.core.ThreadUsageTracker;

import io.netty.channel.embedded.EmbeddedChannel;

/**
 * backlog 第 15 条第二个切片的判据：{@link SessionManager} 只依赖
 * {@link SessionRuntimeView}，不再持有 {@code GameServerEngine}。
 *
 * <p>
 * <b>为什么这条用例值得存在</b>：{@code addSessionImpl} / {@code getSessionImpl} 是全会话层的入口，
 * 但它们过去只能通过"起一整套引擎 + 真连接"间接覆盖，失败时看不出是会话表坏了还是传输层没起来。
 * 这里用假视图直接构造，把两件事钉死：
 * <ul>
 *   <li>会话表的<b>值语义</b>：{@code getSessionImpl} 要求 sessionId <b>与注册时间</b>都对得上
 *       （sessionId 会被回收重用，只比 id 会把响应发给下一条会话）；</li>
 *   <li>归属监听（P1-4）在<b>入表之后、并且只入表成功时</b>触发 —— 索引先于入表写入的话，
 *       一次失败的 {@code addSessionImpl} 会留下指向不存在会话的索引。</li>
 * </ul>
 *
 * <p>
 * <b>1:1 敏感性验证</b>：把 {@code addSessionImpl} 里的
 * {@code ownershipListener.onSessionAdded(session)} 删掉 → {@link #ownershipListenerSeesNewSession()} 失败；
 * 把 {@code getSessionImpl} 的 {@code identifierEquals} 判断改成只比 sessionId →
 * {@link #sessionTableUsesValueSemantics()} 失败。
 *
 * <p>
 * <b>本类不覆盖关闭路径</b>：{@code closeSession()} 会把 {@code SessionCloseEvent} 投进会话 actor 通道，
 * 而那条通道要 {@code ActorManager} 已登记模块。为它专门拉一个 actor runtime 属于整体用例的地盘，
 * 这里只测"不依赖引擎也能跑通"的那部分；关闭路径的守卫仍是
 * {@code TransportOwnerIndexTest} 与 {@code MultiTransportServeTest}。
 *
 * <p>
 * 并发约定：JUnit 默认单线程；会话用 {@link EmbeddedChannel}（不绑端口）。
 */
public class SessionManagerWiringTest {

    @Test
    public void sessionTableUsesValueSemantics() {
        TestSessionManager manager = new TestSessionManager();
        SessionImpl session = session();
        manager.addSessionImpl(session);
        try {
            assertSame("同一个 identifier 必须取回同一个会话", session, manager.getSessionImpl(session));
            assertEquals(1, manager.getRegisteredSessionCount());

            // 同一个 id、但注册时间不同 → 是"上一条会话"，必须查不到
            SessionIdentifierLike stale = new SessionIdentifierLike(session.getSessionIdKey(),
                    session.getRegisterTimeNS() - 1);
            assertNull("sessionId 相同但注册时间不同时必须查不到（id 会被回收重用）", manager.getSessionImpl(stale));
        } finally {
            close(session);
        }
    }

    @Test
    public void ownershipListenerSeesNewSession() {
        TestSessionManager manager = new TestSessionManager();
        Recorder recorder = new Recorder();
        manager.setOwnershipListener(recorder);
        SessionImpl session = session();
        try {
            manager.addSessionImpl(session);
            assertEquals("会话入表后必须通知一次归属监听", 1, recorder.added.size());
            assertSame(session, recorder.added.get(0));
        } finally {
            close(session);
        }
    }

    @Test
    public void duplicateSessionIdFailsWithoutNotifyingIndexAgain() {
        TestSessionManager manager = new TestSessionManager();
        Recorder recorder = new Recorder();
        manager.setOwnershipListener(recorder);
        SessionImpl first = session();
        SessionImpl duplicate = sessionWithKey(first.getSessionIdKey());
        try {
            manager.addSessionImpl(first);
            try {
                manager.addSessionImpl(duplicate);
                fail("同一个 sessionId 重复入表必须抛 IllegalSessionIdException");
            } catch (IllegalSessionIdException expected) {
                // 期望路径
            }
            assertEquals("失败的入表不能再通知一次归属监听（否则索引会指向不存在的会话）",
                    1, recorder.added.size());
            assertSame(first, manager.getSessionImpl(first));
        } finally {
            close(first);
            close(duplicate);
        }
    }

    @Test
    public void nullListenerFallsBackToNoop() {
        TestSessionManager manager = new TestSessionManager();
        manager.setOwnershipListener(null);
        manager.setOwnershipListener(new Recorder());
        manager.setOwnershipListener(null);
        SessionImpl session = session();
        try {
            manager.addSessionImpl(session);
            assertEquals(1, manager.getRegisteredSessionCount());
        } finally {
            close(session);
        }
    }

    private static SessionImpl session() {
        return new SessionImpl(new EmbeddedChannel(), "127.0.0.1", 0) {
        };
    }

    /** 造出"id 相同"的会话（模拟 id 回收重用）；{@code getSessionIdKey} 不是 final。 */
    private static SessionImpl sessionWithKey(final int sessionIdKey) {
        return new SessionImpl(new EmbeddedChannel(), "127.0.0.1", 0) {
            @Override
            public Integer getSessionIdKey() {
                return sessionIdKey;
            }
        };
    }

    private static void close(SessionImpl session) {
        session.close("test");
    }

    /** 归属监听记录器。 */
    private static final class Recorder implements SessionOwnershipListener {
        private final List<SessionImpl> added = new ArrayList<SessionImpl>();

        @Override
        public void onSessionAdded(SessionImpl session) {
            added.add(session);
        }

        @Override
        public void onSessionClosed(SessionImpl session) {
        }
    }

    /** 只供断言用的"看起来像 identifier"的对象。 */
    private static final class SessionIdentifierLike implements com.zyd.game.engine.api.session.SessionIdentifier {
        private final int sessionIdKey;
        private final long registerTimeNS;

        private SessionIdentifierLike(int sessionIdKey, long registerTimeNS) {
            this.sessionIdKey = sessionIdKey;
            this.registerTimeNS = registerTimeNS;
        }

        @Override
        public Integer getSessionIdKey() {
            return sessionIdKey;
        }

        @Override
        public long getRegisterTimeNS() {
            return registerTimeNS;
        }

        @Override
        public String getIP() {
            return "127.0.0.1";
        }

        /** 生产路径不会在 identifier 上调用它（判定发生在 {@code SessionImpl.identifierEquals}）。 */
        @Override
        public boolean identifierEquals(com.zyd.game.engine.api.session.SessionIdentifier identifier) {
            return false;
        }
    }

    /**
     * 不依赖引擎的会话管理器：视图里的四项全部是本地对象。
     * <p>
     * {@code new EngineConfig()} 只算路径、不读文件（读文件发生在它的 {@code _executeOnce}），
     * 所以本用例<b>不能</b>碰任何配置取值 —— 需要配置取值的路径（空闲扫描）不在这里测。
     */
    private static final class TestSessionManager extends SessionManager {
        TestSessionManager() {
            super(new TestRuntimeView());
        }
    }

    private static final class TestRuntimeView implements SessionRuntimeView {
        private final EngineConfig config = new EngineConfig();
        private final ThreadUsageTracker threadTrack = new ThreadUsageTracker();
        private final EventBusProvider eventBusProvider = new EventBusProvider();

        @Override
        public EngineConfig getConfig() {
            return config;
        }

        @Override
        public ThreadUsageTracker getThreadTrack() {
            return threadTrack;
        }

        @Override
        public EventBusProvider getEventBusProvider() {
            return eventBusProvider;
        }

        @Override
        public EngineMetrics metrics() {
            return EngineMetrics.NOOP;
        }
    }
}
