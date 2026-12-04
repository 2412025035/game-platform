package com.zyd.game.engine.transport.websocket;

import com.zyd.game.engine.session.SessionImpl;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;

import java.util.function.Consumer;

/**
 * WebSocket会话实现，将ByteBuf包装为BinaryWebSocketFrame后通过Channel写出。
 * <p>
 * 支持通过 X-Real-IP HTTP头获取反向代理场景下的真实客户端IP。
 *
 * @see SessionImpl
 * @see WebSocketBinaryFrameHandler
 */
public class WebSocketSessionImpl extends SessionImpl {

    WebSocketSessionImpl(Channel channel, HttpHeaders httpHeaders, int inBufferMaxCapacity) {
        super(channel, httpHeaders.get("X-Real-IP"), inBufferMaxCapacity);
    }

    @Override
    public boolean writeOutByteBuf(ByteBuf byteBuf, Consumer<Boolean> listener) {
        if (canWrite()) {
            BinaryWebSocketFrame binaryWebSocketFrame = new BinaryWebSocketFrame(byteBuf);
            if (listener == null) {
                channel.writeAndFlush(binaryWebSocketFrame);
            } else {
                channel.writeAndFlush(binaryWebSocketFrame).addListener(f -> listener.accept(f.isSuccess()));
            }
            return true;
        }
        if (listener != null) listener.accept(Boolean.FALSE);
        return false;
    }

}