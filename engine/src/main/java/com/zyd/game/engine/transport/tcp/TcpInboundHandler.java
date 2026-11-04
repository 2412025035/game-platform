package com.zyd.game.engine.transport.tcp;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.transport.AbstractInboundHandler;
import com.zyd.game.engine.session.ISessionManager;
import com.zyd.game.engine.session.SessionImpl;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.util.AttributeKey;

/**
 * TCP入站消息处理器，从Channel的AttributeKey获取Session，直接使用ByteBuf作为消息载体。
 *
 * @see AbstractInboundHandler
 */
@ChannelHandler.Sharable
public class TcpInboundHandler extends AbstractInboundHandler<ByteBuf> {
    private final AttributeKey<TCPSessionImpl> attrKeySession;

    TcpInboundHandler(GameServerEngine server, ISessionManager sessionManager, AttributeKey<TCPSessionImpl> attrKeySession) {
        super(server, sessionManager, "TCPChannelRead");
        this.attrKeySession = attrKeySession;
    }

    @Override
    protected SessionImpl getSession(Channel channel) {
        return channel.attr(attrKeySession).get();
    }

    @Override
    protected ByteBuf extractByteBuf(ByteBuf msg) {
        return msg;
    }

    @Override
    protected AttributeKey<SessionImpl> getSessionAttrKey() {
        // 不要直接转换 AttributeKey 类型，保留原始类型安全
        return (AttributeKey) attrKeySession;
    }
}