package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.Response;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.session.ISessionManager;
import com.zyd.game.engine.transport.tls.TlsContextFactory;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;

/**
 * P1-4：{@code null} 收件人必须<b>在 {@code getData(n)} 之前</b>被过滤掉。
 *
 * <h2>它守的是什么</h2>
 * {@link Response#getData(int)} 按收件人数 retain；而发送循环会跳过 {@code null} 槽位 ——
 * 被跳过的那一份引用没有任何人 {@code release()}，就是<b>一次泄漏</b>。
 * 多引擎路由（{@code TransportManager.sendResponse}）允许把 {@code null} 传进来，
 * 所以过滤必须发生在 {@code AbstractTransportEngine.sendResponse} 里，且只有这一处。
 * <p>
 * 本用例用一个假的 {@code ISessionManager} 在 {@code sendResponseToSession} 处读 {@code refCnt}：
 * 过滤生效时它是 <b>1</b>；没过滤时 {@code getData(2)} 会给 <b>2</b>（并且漏掉一次释放）。
 *
 * <p><b>1:1 敏感性验证</b>：删掉 {@code AbstractTransportEngine.sendResponse} 里的 null 过滤，
 * 本用例以 {@code expected:<1> but was:<2>} 失败。
 *
 * <p>并发约定：单线程；引擎只执行 CONFIG 阶段（不绑端口、不起线程）。
 */
public class TransportNullRecipientTest {

    @Test
    public void nullRecipientsAreFilteredBeforeRetainingTheBuffer() throws Throwable {
        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();

        AtomicInteger refCntSeen = new AtomicInteger(-1);
        ISessionManager sessionManager = (ISessionManager) Proxy.newProxyInstance(
                TransportNullRecipientTest.class.getClassLoader(),
                new Class<?>[]{ISessionManager.class},
                (proxy, method, args) -> {
                    if ("sendResponseToSession".equals(method.getName())) {
                        ByteBuf buffer = (ByteBuf) args[0];
                        // 只记录【第一次】调用时的引用计数：过滤生效时只有一次（1 份）；
                        // 不过滤时第一次是 null 槽（2 份），后续调用会覆盖，就看不出差异了。
                        refCntSeen.compareAndSet(-1, buffer.refCnt());
                        // 模拟"会话已不存在"：SessionManager 会释放这一份
                        buffer.release();
                        return null;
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

        FakeTransportEngine fake = new FakeTransportEngine(engine, sessionManager);
        // null 与真实收件人各一个：过滤生效时 getData 只按 1 份 retain
        fake.sendResponse(new ProbeResponse(), null, new ProbeSession(1));

        assertEquals("null 收件人必须在 getData 之前被过滤（否则 getData(2) 的其中一份永远不会被释放）",
                1, refCntSeen.get());
    }

    /** 只满足签名的最小响应（不真正写数据）。 */
    private static final class ProbeResponse extends Response {
        @Override
        public byte getMessageType() {
            return 99;
        }

        @Override
        protected int estimateDataLength() {
            return 0;
        }

        @Override
        protected void writeTo(ByteBuf output) {
        }
    }

    private static final class ProbeSession implements SessionIdentifier {
        private final int sessionIdKey;

        private ProbeSession(int sessionIdKey) {
            this.sessionIdKey = sessionIdKey;
        }

        @Override
        public Integer getSessionIdKey() {
            return sessionIdKey;
        }

        @Override
        public long getRegisterTimeNS() {
            return 0;
        }

        @Override
        public String getIP() {
            return "127.0.0.1";
        }

        @Override
        public boolean identifierEquals(SessionIdentifier identifier) {
            return identifier == this;
        }
    }

    /** 不绑端口的传输引擎：只借它的 {@code sendResponse} 走一遍组帧与过滤。 */
    private static final class FakeTransportEngine extends AbstractTransportEngine {

        FakeTransportEngine(GameServerEngine engine, ISessionManager sessionManager) {
            super(engine, sessionManager, "FakeTransportEngine",
                    new TransportEndpoint("null-recipient-test", 0, null, null, null), TlsContextFactory.NO_ALPN);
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
        protected Channel bind(TransportEventLoopGroups groups, java.net.InetSocketAddress bindAddress) {
            throw new UnsupportedOperationException("本用例不绑端口");
        }
    }
}
