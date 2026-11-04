package com.zyd.game.engine.transport.websocket;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.*;
import io.netty.util.CharsetUtil;

/**
 * HTTP请求处理器，处理WebSocket升级前的HTTP请求。
 * <p>
 * 对于 /ws 路径的请求，转发给WebSocket协议处理器进行升级握手；
 * 对于其他路径的请求，返回简单的HTTP页面。
 * <p>
 * WebSocket握手完成后，此Handler会从Pipeline中移除。
 */
public class HttpRequestHandler extends SimpleChannelInboundHandler<FullHttpRequest> {
    static final String WEB_SOCKET_URI = "/ws";
    private static final String HTTP_CONTENT = "<img src='https://i.imgur.com/BKsGPGJ.gif'/>";
    private final byte[] CONTENT_DATA = HTTP_CONTENT.getBytes(CharsetUtil.UTF_8);

    @Override
    public void channelRead0(ChannelHandlerContext ctx,
                             FullHttpRequest request) throws Exception {
        if (WEB_SOCKET_URI.equalsIgnoreCase(request.uri())) {
            ctx.fireChannelRead(request.retain());
        } else {
            if (HttpUtil.is100ContinueExpected(request)) {
                send100Continue(ctx);
            }
            ByteBuf content = Unpooled.wrappedBuffer(CONTENT_DATA);
            DefaultFullHttpResponse response = new DefaultFullHttpResponse(request.protocolVersion(), HttpResponseStatus.OK, content);
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/html; charset=UTF-8");
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, CONTENT_DATA.length);
            boolean keepAlive = HttpUtil.isKeepAlive(request);
            if (keepAlive) {
                response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            }
            ChannelFuture future = ctx.writeAndFlush(response);
            if (keepAlive) {
                future.addListener(ChannelFutureListener.CLOSE);
            }
        }
    }

    private static void send100Continue(ChannelHandlerContext ctx) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE);
        ctx.writeAndFlush(response);
    }
}