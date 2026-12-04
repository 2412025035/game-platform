package com.zyd.game.engine.transport.websocket;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.transport.AbstractInboundHandler;
import com.zyd.game.engine.session.ISessionManager;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.session.SessionImpl;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.AttributeKey;

/**
 * WebSocket二进制帧处理器，处理WebSocket握手完成后的BinaryFrame消息。
 * <p>
 * 继承 {@link AbstractInboundHandler}，从 BinaryWebSocketFrame 中提取 ByteBuf 后
 * 委托给基类处理粘包/分包和消息分发。
 * <p>
 * 握手完成时（HandshakeComplete事件）创建 {@link WebSocketSessionImpl} 并注册到SessionManager。
 * 支持通过 X-Real-IP 请求头获取真实客户端IP（反向代理场景）。
 *
 * @see AbstractInboundHandler
 * @see WebSocketSessionImpl
 */
@ChannelHandler.Sharable
public class WebSocketBinaryFrameHandler extends AbstractInboundHandler<BinaryWebSocketFrame> {
    private final WebSocketSessionManager wsSessionManager;
    /**
     * Channel 上存 {@link WebSocketSessionImpl} 的键。
     * <p>
     * <b>为什么是 {@code static final}</b>：{@code AttributeKey.newInstance(name)} 每个 JVM
     * 每个名字只能调一次，写成实例字段时"同一 JVM 里第二次启动 WebSocket 引擎"就会抛
     * {@code 'session' is already in use}。名字用 {@code webSocketSession} 以避开 TCP 那个键。
     * 详见 {@code TCPNettyEngine.ATTR_KEY_SESSION} 的说明。
     */
    private static final AttributeKey<WebSocketSessionImpl> ATTR_KEY_SESSION =
            AttributeKey.newInstance("webSocketSession");

    WebSocketBinaryFrameHandler(GameServerEngine server, WebSocketSessionManager sessionManager) {
        super(server, sessionManager, "WebSocketBinaryFrameHandler");
        this.wsSessionManager = sessionManager;
    }

    @Override
    protected SessionImpl getSession(Channel channel) {
        return channel.attr(ATTR_KEY_SESSION).get();
    }

    @Override
    protected ByteBuf extractByteBuf(BinaryWebSocketFrame msg) {
        return msg.content();
    }

    @Override
    protected AttributeKey<SessionImpl> getSessionAttrKey() {
        return (AttributeKey) ATTR_KEY_SESSION;
    }

    // WebSocket 握手完成事件处理
    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
        if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
            ctx.pipeline().remove(HttpRequestHandler.class);
            WebSocketServerProtocolHandler.HandshakeComplete e = (WebSocketServerProtocolHandler.HandshakeComplete) evt;
            Channel channel = ctx.channel();
            WebSocketSessionImpl sessionImpl = new WebSocketSessionImpl(channel, e.requestHeaders(),
                    SessionImpl.recommendedInBufferMaxCapacity(server.getConfig().getTCPInByteNumLimit()));
            if (wsSessionManager.checkSession(sessionImpl)) {
                channel.attr(ATTR_KEY_SESSION).set(sessionImpl);
                wsSessionManager.addSessionImpl(sessionImpl);
                EngineLogger.defaultLog.debug("<WebSocketBinaryFrameHandler> handshake completed from:{} subprotocol:{}", sessionImpl.getIP(), e.selectedSubprotocol());
            } else {
                sessionImpl.close(SessionCloseReason.ACCEPT_SESSION_EXCEPTION);
            }
        } else {
            ctx.fireUserEventTriggered(evt);
        }
    }
}