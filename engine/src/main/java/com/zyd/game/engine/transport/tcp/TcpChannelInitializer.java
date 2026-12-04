package com.zyd.game.engine.transport.tcp;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.session.ISessionManager;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.transport.tls.TlsPipeline;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.ssl.SslContext;

/**
 * TCP Channel 初始化器，在新连接建立时创建会话并配置Pipeline。
 * <p>
 * 处理流程：
 * <ol>
 *   <li>（可选）把 {@code SslHandler} 插到管线最前面 —— 只有该端点配了 {@code tls} 块时</li>
 *   <li>创建 {@link TCPSessionImpl}</li>
 *   <li>通过 {@link ISessionManager#checkSession} 检查连接限制</li>
 *   <li>检查通过：添加 {@link TcpInboundHandler} 到Pipeline，绑定Session到Channel</li>
 *   <li>检查失败：直接关闭连接</li>
 * </ol>
 * <p>
 * <b>会话在 TLS 握手完成之前就建好了</b>：{@code SslHandler} 的握手是异步的，
 * 而这里在建管线时立刻 {@code addSessionImpl}。这与改造前（明文）的行为一致 ——
 * 明文下"连上"就是"建立会话"。区别只是：加密端点上，一个握手中途失败的连接会短暂地
 * 占用一个会话名额（{@code TcpInboundHandler} 的 {@code channelInactive} 会把它回收）。
 * 这是<b>有意保留</b>的：TLS 握手超时本身由 Netty 的 {@code SslHandler} 管，
 * 引擎不额外加一层"等握手"的状态机。
 */
@ChannelHandler.Sharable
class TcpChannelInitializer extends ChannelInitializer<SocketChannel> {
    private final TCPNettyEngine tcpNettyEngine;
    private final ISessionManager sessionManager;
    private final TcpInboundHandler tcpInboundHandler;
    /** 该端点的 TLS 上下文；{@code null} = 明文（默认）。 */
    private final SslContext sslContext;

    TcpChannelInitializer(TCPNettyEngine tcpNettyEngine, ISessionManager sessionManager,
            TcpInboundHandler tcpInboundHandler, SslContext sslContext) {
        this.tcpNettyEngine = tcpNettyEngine;
        this.sessionManager = sessionManager;
        this.tcpInboundHandler = tcpInboundHandler;
        this.sslContext = sslContext;
    }

    @Override
    protected void initChannel(SocketChannel ch) {
        // 必须先插：它之后的处理器才拿得到解密后的字节（明文端点这里是空操作）。
        TlsPipeline.addIfEnabled(ch, sslContext);
        TCPSessionImpl sessionImpl = new TCPSessionImpl(ch, tcpNettyEngine.inBufferMaxCapacity());
        if (EngineLogger.defaultLog.isDebugEnabled()) {
            EngineLogger.defaultLog.debug("<TCPNettyEngine> accept socket channel(IP={}).", sessionImpl.getIP());
        }
        if (sessionManager.checkSession(sessionImpl)) {
            ch.pipeline().addLast(tcpInboundHandler);
            ch.attr(tcpNettyEngine.getATTR_KEY_SESSION()).set(sessionImpl);
            sessionManager.addSessionImpl(sessionImpl);
        } else {
            //这里因为还没有开始计数，所以这里直接关闭算了
            sessionImpl.close(SessionCloseReason.ACCEPT_SESSION_EXCEPTION);
        }
    }
}