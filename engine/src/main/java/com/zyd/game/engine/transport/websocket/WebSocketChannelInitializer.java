package com.zyd.game.engine.transport.websocket;

import com.zyd.game.engine.util.ChannelIpHelper;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.session.ISessionManager;
import com.zyd.game.engine.transport.tls.TlsPipeline;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.stream.ChunkedWriteHandler;

/**
 * WebSocket Channel 初始化器，配置HTTP/WebSocket Pipeline。
 * <p>
 * Pipeline顺序：
 * <ol>
 *   <li>（可选）{@code SslHandler} - 只有该端点配了 {@code tls} 块时，即 {@code wss}</li>
 *   <li>HttpServerCodec - HTTP编解码</li>
 *   <li>ChunkedWriteHandler - 大文件写入支持</li>
 *   <li>HttpObjectAggregator - HTTP消息聚合</li>
 *   <li>HttpRequestHandler - HTTP请求处理/WS升级</li>
 *   <li>WebSocketServerProtocolHandler - WebSocket协议处理器</li>
 *   <li>WebSocketBinaryFrameHandler - 二进制帧业务处理</li>
 * </ol>
 * <p>
 * <b>{@code wss} 只是"最前面多一个 SslHandler"</b>：升级握手、帧格式、会话生命周期
 * 与明文 {@code ws} 完全同一条路径 —— 这正是"加密不改变协议"的意思。
 * TLS 上下文由引擎按端点配置建好并传进来（{@code null} = 明文）。
 * <p>
 * 服务器关闭时（isShutdown=true），新连接直接拒绝。
 */
@ChannelHandler.Sharable
class WebSocketChannelInitializer extends ChannelInitializer<Channel> {
    private final WebSocketNettyEngine webSocketNettyEngine;
    private final WebSocketBinaryFrameHandler webSocketBinaryFrameHandler;
    private final ISessionManager sessionManager;
    /** 该端点的 TLS 上下文；{@code null} = 明文（默认）。 */
    private final SslContext sslContext;

    public WebSocketChannelInitializer(WebSocketNettyEngine webSocketNettyEngine, WebSocketBinaryFrameHandler webSocketBinaryFrameHandler, ISessionManager sessionManager, SslContext sslContext) {
        this.webSocketNettyEngine = webSocketNettyEngine;
        this.webSocketBinaryFrameHandler = webSocketBinaryFrameHandler;
        this.sessionManager = sessionManager;
        this.sslContext = sslContext;
    }

    @Override
    protected void initChannel(Channel ch) throws Exception {
        if (webSocketNettyEngine.isShutdown()) {
            ch.close();
            return;
        }
        // 必须先插：HTTP 编解码器与升级握手都跑在解密后的字节上（明文端点这里是空操作）。
        TlsPipeline.addIfEnabled(ch, sslContext);
        // WebSocketSessionImpl sessionImpl = new WebSocketSessionImpl(ch);
        if (EngineLogger.defaultLog.isDebugEnabled()) {
            EngineLogger.defaultLog.debug("<WebSocketChannelAcceptor> accept socket channel(IP={}).", ChannelIpHelper.getNettyChannelIP(ch));
        }
        //   if (sessionManager.checkSession(sessionImpl)) {
            ch.pipeline()
                    .addLast(new HttpServerCodec())
                    .addLast(new ChunkedWriteHandler())
                    .addLast(new HttpObjectAggregator(64 * 1024))
                    .addLast(new HttpRequestHandler())
                    // checkStartsWith(true)：升级路径允许带 query string（/ws?token=xxx）。
                    // 精确的路径段匹配已由 HttpRequestHandler.matchesWebSocketPath 完成（它排在前面），
                    // 所以这里放宽只影响「我们主动转发过来」的请求，不会让 /ws-evil 通过。
                    .addLast(new WebSocketServerProtocolHandler(WebSocketServerProtocolConfig.newBuilder()
                            .websocketPath(HttpRequestHandler.WEB_SOCKET_URI)
                            .checkStartsWith(true)
                            .build()))
                    .addLast(webSocketBinaryFrameHandler);
        //    ch.attr(webSocketNettyEngine.getATTR_KEY_SESSION()).set(sessionImpl);
        //     sessionManager.addSessionImpl(sessionImpl);
        //  } else {
            //这里因为还没有开始计数，所以这里直接关闭算了
        //       sessionImpl.close(SessionCloseReason.ACCEPT_SESSION_EXCEPTION);
        //    }
    }
}