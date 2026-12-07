package com.zyd.game.engine.transport.websocket;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

/**
 * HTTP 请求处理器：只负责「把 /ws 的请求转给 WebSocket 协议处理器」与「其余路径回 404」。
 *
 * <h2>升级路径的匹配规则（2026-12-04 修）</h2>
 * 过去用 {@code WEB_SOCKET_URI.equalsIgnoreCase(request.uri())} 做<b>整串</b>比较，于是
 * 客户端常见写法 {@code ws://host/ws?token=abc} 永远升级不了 —— 现象是「握手失败 / 被当成普通 HTTP」，
 * 而日志里看不出是 query string 造成的。现在先用 {@link #matchesWebSocketPath(String)} 剥掉
 * query string 再比较路径，并由 {@code WebSocketChannelInitializer} 打开 Netty 的
 * {@code checkStartsWith}（Netty 自己也要接受 {@code /ws?x=1}，否则它会在我们之后再次拒绝）。
 * <p>
 * <b>为什么不用 startsWith 放行</b>：{@code /ws-evil} 会被 {@code startsWith("/ws")} 命中。
 * 所以本类保持<b>精确路径段</b>匹配；Netty 的 {@code checkStartsWith} 只作为
 * 「接受 query string」的第二道门 —— 请求能到它那里，说明我们已经精确匹配过了。
 *
 * <h2>非 /ws 路径（2026-12-04 改）</h2>
 * 过去返回 200 + 一个<b>外部图床</b>的 &lt;img&gt;（imgur.com），既是历史垃圾，
 * 也把「这个端口只服务 WebSocket」伪装成「这是个网页」。
 * 现在返回 404 + 纯文本，并<b>修掉 keep-alive 的逻辑反转</b>：
 * <ul>
 *   <li>keep-alive 请求：回 {@code Connection: keep-alive} 并<b>保持连接</b>；</li>
 *   <li>非 keep-alive 请求：回 {@code Connection: close} 并在写完后关闭连接。</li>
 * </ul>
 * 改造前是「keep-alive 时关闭、非 keep-alive 时保持」—— 完全反了。
 *
 * <h2>并发约定</h2>
 * 无内部可变状态（响应体是静态常量），可被多条 Channel 安全共享；
 * 实际使用中由 {@code WebSocketChannelInitializer} 为每条连接各建一个实例。
 */
public class HttpRequestHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    /** WebSocket 升级路径。 */
    static final String WEB_SOCKET_URI = "/ws";

    /** 非 /ws 路径的响应正文（纯文本，不含任何外部链接）。 */
    private static final String NOT_FOUND_BODY = "Not Found";

    @Override
    public void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
        if (matchesWebSocketPath(request.uri())) {
            // retain：本类继承 SimpleChannelInboundHandler，channelRead0 返回后会释放 request，
            // 而下一个处理器（WebSocket 协议处理器）还要用它做握手。
            ctx.fireChannelRead(request.retain());
            return;
        }
        if (HttpUtil.is100ContinueExpected(request)) {
            send100Continue(ctx);
        }
        ByteBuf content = Unpooled.copiedBuffer(NOT_FOUND_BODY, CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                request.protocolVersion(), HttpResponseStatus.NOT_FOUND, content);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8");
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());

        boolean keepAlive = HttpUtil.isKeepAlive(request);
        if (keepAlive) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        } else {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        }
        ChannelFuture future = ctx.writeAndFlush(response);
        if (!keepAlive) {
            future.addListener(ChannelFutureListener.CLOSE);
        }
    }

    /**
     * 请求 URI 是否指向 WebSocket 升级路径（<b>忽略 query string</b>）。
     * <p>
     * 例：{@code /ws}、{@code /ws?token=abc}、{@code /WS?x=1} 都算；
     * {@code /ws-other}、{@code /wss}、{@code /ws/extra}、{@code null} 都不算。
     * <p>
     * <b>包内可见</b>：{@code HttpRequestHandlerTest} 直接断言这个纯函数（不必造 Channel）。
     *
     * @param uri 请求 URI（可含 query string），可为 {@code null}
     * @return 命中返回 {@code true}
     */
    static boolean matchesWebSocketPath(String uri) {
        if (uri == null) {
            return false;
        }
        int queryIndex = uri.indexOf('?');
        String path = queryIndex >= 0 ? uri.substring(0, queryIndex) : uri;
        return WEB_SOCKET_URI.equalsIgnoreCase(path);
    }

    private static void send100Continue(ChannelHandlerContext ctx) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE);
        ctx.writeAndFlush(response);
    }
}