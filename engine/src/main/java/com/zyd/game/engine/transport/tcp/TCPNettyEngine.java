package com.zyd.game.engine.transport.tcp;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.session.SessionImpl;
import com.zyd.game.engine.transport.NettyServerTransportEngine;
import com.zyd.game.engine.transport.TransportEndpoint;
import com.zyd.game.engine.transport.tls.TlsContextFactory;
import io.netty.channel.ChannelHandler;
import io.netty.util.AttributeKey;

/**
 * TCP传输引擎实现，基于Netty构建TCP服务端。
 * <p>
 * 使用 {@link TcpSessionManager} 管理TCP会话，
 * 通过 Netty AttributeKey 将 {@link TCPSessionImpl} 绑定到 Channel。
 * <p>
 * <b>端口是构造参数</b>（2026-10-14）：由 {@code TransportManager} 按 {@code transport.yaml}
 * 的 {@code transportEngines} 逐项传入。这样同一个 JVM 里可以有<b>多个</b>传输引擎
 * 各绑自己的端口、同时对外服务（过去两个引擎都读 {@code tcpServerPort}，第二个必然绑不上）。
 * <p>
 * <b>端点规格（含 TLS）也是构造参数</b>（2026-10-14 晚）：{@link TransportEndpoint} 里的
 * {@code tls} 非空时，本引擎的 child pipeline 最前面会多一个 {@code SslHandler}
 * （ALPN 不声明 —— 裸 TCP 没有应用层协议要协商）。TLS 关闭时管线与改造前逐字节相同。
 *
 * @see NettyServerTransportEngine
 * @see TcpChannelInitializer
 * @see TcpInboundHandler
 */
public class TCPNettyEngine extends NettyServerTransportEngine {
    /**
     * Channel 上存 {@link TCPSessionImpl} 的键。
     * <p>
     * <b>为什么是 {@code static final}</b>：{@code AttributeKey.newInstance(name)} 在 Netty 里是
     * <b>每个 JVM 每个名字只能调一次</b>（第二次抛 {@code IllegalArgumentException: 'session' is already in use}）。
     * 写成实例字段时，同一个 JVM 里创建<b>第二个</b> TCP 引擎就会炸 ——
     * 而本引擎的文档恰恰建议"重启请新建 GameServerEngine 实例"，那条路会直接踩到这里。
     * 键的语义是"Channel 上的会话属性"，与引擎实例无关，所以共享一个静态键是正确的。
     * <p>
     * 名字用 {@code tcpSession} 而不是 {@code session}：WebSocket 那边也有一个同用途的键，
     * 名字相同会在"同一 JVM 同时用到两种传输"时互相撞车。
     */
    private static final AttributeKey<TCPSessionImpl> ATTR_KEY_SESSION = AttributeKey.newInstance("tcpSession");
    private final TcpSessionManager tcpSessionManager;

    /**
     * 本端点每条会话的上行累积器上限（字节），由 {@code engine.yaml} 的 {@code tcpInByteNumLimit} 推出。
     * <p>
     * <b>为什么在构造期算一次</b>：配置在 {@code CONFIG} 阶段就绑定好了，而本引擎的构造发生在
     * {@code TRANSPORT} 阶段（{@code TransportManager._beforeExecuteOnce}），此时读配置是安全的。
     * 每条连接都重新算一遍只是把同一件事重复做，还会让「用的是哪个上限」散落在连接建立的热路径上。
     */
    private final int inBufferMaxCapacity;

    public TCPNettyEngine(GameServerEngine server, TransportEndpoint endpoint) {
        super(server, new TcpSessionManager(server), "TCPNettyEngine", endpoint, TlsContextFactory.NO_ALPN);
        this.tcpSessionManager = (TcpSessionManager) this.sessionManager;
        this.inBufferMaxCapacity = SessionImpl.recommendedInBufferMaxCapacity(server.getConfig().getTCPInByteNumLimit());
    }

    /**
     * 本端点每条会话的上行累积器上限（字节）。
     * <p>
     * <b>包内可见</b>：{@code TcpChannelInitializer} 建会话时要用它；用例也直接断言它随
     * {@code tcpInByteNumLimit} 放大（P0-1 的 1:1 判据）。
     */
    int inBufferMaxCapacity() {
        return inBufferMaxCapacity;
    }

    @Override
    public TcpSessionManager getSessionManager() {
        return tcpSessionManager;
    }

    AttributeKey<TCPSessionImpl> getATTR_KEY_SESSION() {
        return ATTR_KEY_SESSION;
    }

    @Override
    protected ChannelHandler createChannelInitializer() {
        TcpInboundHandler tcpInboundHandler = new TcpInboundHandler(server, sessionManager, ATTR_KEY_SESSION);
        return new TcpChannelInitializer(this, sessionManager, tcpInboundHandler, getSslContext());
    }
}