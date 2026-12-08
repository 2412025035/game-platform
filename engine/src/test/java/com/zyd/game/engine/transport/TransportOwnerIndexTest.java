package com.zyd.game.engine.transport;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.session.ISessionManager;
import com.zyd.game.engine.session.SessionImpl;
import com.zyd.game.engine.transport.tls.TlsContextFactory;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;

/**
 * backlog 第 13 条（会话 → 引擎归属索引）的单元判据。
 *
 * <h2>它守什么</h2>
 * <ul>
 *   <li>索引命中时 {@code getSession} 直接返回会话（不必遍历引擎）；</li>
 *   <li>摘索引只摘<b>同一个会话对象</b> —— session id 会被回收重用，
 *       若按"会话 id + 引擎"删，旧会话关闭会把新会话的条目删掉；</li>
 *   <li>索引与真表不一致（会话已关但监听没来得及触发）时，<b>校验会失败并清掉陈旧条目</b>，
 *       不会把响应发给一条已经不存在的会话所属的引擎。</li>
 * </ul>
 *
 * <p><b>1:1 敏感性验证</b>：把 {@link TransportManager#unindexSession} 里的
 * {@code indexed.session == session} 判断去掉（直接按 key 删），
 * {@link #unindexRemovesOnlyTheSameSessionInstance()} 失败。
 *
 * <p>并发约定：JUnit 默认单线程；会话用 EmbeddedChannel（不绑端口）。
 */
public class TransportOwnerIndexTest {

    /** 模拟"会话 id 被回收重用"后的共享 id。 */
    private static final int REUSED_SESSION_ID_KEY = 987_654;

    @Test
    public void indexHitReturnsSessionWithoutScanningEngines() {
        GameServerEngine engine = new GameServerEngine();
        TransportManager manager = new TransportManager(engine);
        Map<Integer, SessionImpl> table = new HashMap<Integer, SessionImpl>();
        AbstractTransportEngine owner = new FakeTransportEngine(engine, sessionManager(table));
        SessionImpl session = session();
        table.put(session.getSessionIdKey(), session);
        try {
            manager.indexSession(owner, session);
            assertSame("索引命中时必须直接返回会话", session, manager.getSession(session));
        } finally {
            close(session);
        }
    }

    /**
     * 会话 id 被回收重用后，旧会话迟到的关闭通知不能摘掉新会话的索引。
     *
     * <p>
     * <b>为什么两个会话共用同一个 id</b>：{@code SessionImpl} 的 id 来自静态自增计数器，
     * 正常构造永远不会重复，于是"按 key 删"和"按同一对象删"在用例里表现不出差别
     * （第一版就是这么写的，注入缺陷后仍然全绿 —— 等于没测）。这里用
     * {@link SessionImpl#getSessionIdKey()} 的子类覆写造出 id 重用，才是这个缺陷的真实形态。
     *
     * <p>
     * <b>为什么断言"仍然拿到同一个对象"就能判死</b>：本用例的 {@code transportEngines} 是空的
     * （引擎从不启动），慢路径扫不到任何引擎、只能返回 {@code null}；所以索引一旦被误删，
     * 这里的 {@code assertSame} 立刻变成 expected:&lt;会话&gt; but was:&lt;null&gt;。
     */
    @Test
    public void unindexRemovesOnlyTheSameSessionInstance() {
        GameServerEngine engine = new GameServerEngine();
        TransportManager manager = new TransportManager(engine);
        Map<Integer, SessionImpl> table = new HashMap<Integer, SessionImpl>();
        AbstractTransportEngine owner = new FakeTransportEngine(engine, sessionManager(table));
        SessionImpl reusedOld = session(REUSED_SESSION_ID_KEY);
        SessionImpl reusedNew = session(REUSED_SESSION_ID_KEY);
        // 真表里同一个 id 已经指向新会话
        table.put(REUSED_SESSION_ID_KEY, reusedNew);
        try {
            manager.indexSession(owner, reusedOld);
            manager.indexSession(owner, reusedNew);

            // 旧会话的关闭通知迟到（它在索引指向新会话之后才走到这里）
            manager.unindexSession(reusedOld);

            assertSame("旧会话迟到的关闭通知不能摘掉新会话的索引", reusedNew,
                    manager.getSession(reusedNew));
        } finally {
            close(reusedOld);
            close(reusedNew);
        }
    }

    @Test
    public void staleIndexIsValidatedAndDropped() {
        GameServerEngine engine = new GameServerEngine();
        TransportManager manager = new TransportManager(engine);
        Map<Integer, SessionImpl> table = new HashMap<Integer, SessionImpl>();
        AbstractTransportEngine owner = new FakeTransportEngine(engine, sessionManager(table));
        SessionImpl session = session();
        try {
            // 索引里有，但会话表里已经没有了（监听还没来得及摘）——典型竞态
            manager.indexSession(owner, session);
            assertNull("索引必须用会话表校验：会话已不存在时不能发到那个引擎", manager.getSession(session));

            // 会话重新出现在表里，陈旧索引已被清掉、且本实例没有引擎可扫 → 仍然是 null
            // （证明清理生效、没有把旧索引复活）
            table.put(session.getSessionIdKey(), session);
            assertNull("陈旧索引应已清除，不能复活", manager.getSession(session));
        } finally {
            close(session);
        }
    }

    private static SessionImpl session() {
        return new SessionImpl(new EmbeddedChannel(), "127.0.0.1", 0) {
        };
    }

    /** 造出"id 被回收重用"的会话：覆写 {@link SessionImpl#getSessionIdKey()} 返回固定 id。 */
    private static SessionImpl session(final int sessionIdKey) {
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

    /** 只实现 {@code getSessionImpl} 的最小会话管理器（其余返回默认值）。 */
    private static ISessionManager sessionManager(Map<Integer, SessionImpl> table) {
        return (ISessionManager) Proxy.newProxyInstance(TransportOwnerIndexTest.class.getClassLoader(),
                new Class<?>[]{ISessionManager.class}, (proxy, method, args) -> {
                    if ("getSessionImpl".equals(method.getName())) {
                        SessionIdentifier identifier = (SessionIdentifier) args[0];
                        return table.get(identifier.getSessionIdKey());
                    }
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    if (returnType == long.class) {
                        return 0L;
                    }
                    return null;
                });
    }

    /** 不绑端口的传输引擎（只借它的 {@code getSessionManager()}）。 */
    private static final class FakeTransportEngine extends AbstractTransportEngine {

        FakeTransportEngine(GameServerEngine engine, ISessionManager sessionManager) {
            super(engine, sessionManager, "FakeTransportEngine",
                    new TransportEndpoint("owner-index-test", 0, null, null, null), TlsContextFactory.NO_ALPN);
        }

        @Override
        protected ISessionManager getSessionManager() {
            return sessionManager;
        }

        @Override
        protected ChannelHandler createChannelInitializer() {
            return null;
        }

        @Override
        protected Channel bind(TransportEventLoopGroups groups, InetSocketAddress bindAddress) {
            throw new UnsupportedOperationException("本用例不绑端口");
        }
    }
}
