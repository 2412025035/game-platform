package com.zyd.game.engine.transport.websocket;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;

/**
 * P0-2：{@link HttpRequestHandler} 的三条修正 —— 升级路径接受 query string、
 * 非 /ws 路径回 404（不再返回外链页面）、keep-alive 逻辑不再反转。
 *
 * <h2>为什么必须有这一条</h2>
 * 这三个缺陷都不会让编译失败、也不会让既有用例变红：
 * <ul>
 *   <li>{@code /ws?token=abc} 过去被当成普通 HTTP 请求（整串 equals 比较），现象是「握手失败」；</li>
 *   <li>{@code keepAlive} 写反时，HTTP/1.1 的正规客户端（默认 keep-alive）每发完一个请求就被断开，
 *       而新连接又能建立 —— 看起来像「偶发断线」；</li>
 *   <li>外链页面只是垃圾内容，但它掩盖了「这条端口只服务 WebSocket」这个事实。</li>
 * </ul>
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code if (!keepAlive)} 改回 {@code if (keepAlive)}，
 * {@link #keepAliveRequestKeepsTheConnectionOpen()} 失败；把路径比较改回
 * {@code WEB_SOCKET_URI.equalsIgnoreCase(uri)}，{@link #matchesWebSocketPathAcceptsQueryString()} 失败。
 *
 * <p>并发约定：JUnit 默认单线程；{@link EmbeddedChannel} 用完即关。
 */
public class HttpRequestHandlerTest {

    @Test
    public void matchesWebSocketPathAcceptsQueryString() {
        assertTrue(HttpRequestHandler.matchesWebSocketPath("/ws"));
        assertTrue("带 query string 的升级路径必须被接受（过去整串比较会拒绝）",
                HttpRequestHandler.matchesWebSocketPath("/ws?token=abc"));
        assertTrue("多个参数同样要接受", HttpRequestHandler.matchesWebSocketPath("/ws?a=1&b=2"));
        assertTrue("大小写仍然不敏感（与改造前一致）", HttpRequestHandler.matchesWebSocketPath("/WS"));
    }

    @Test
    public void matchesWebSocketPathRejectsLookAlikes() {
        assertFalse(HttpRequestHandler.matchesWebSocketPath(null));
        assertFalse("不能用 startsWith 放行 /ws-evil", HttpRequestHandler.matchesWebSocketPath("/ws-evil"));
        assertFalse(HttpRequestHandler.matchesWebSocketPath("/wss"));
        assertFalse(HttpRequestHandler.matchesWebSocketPath("/ws/extra"));
        assertFalse(HttpRequestHandler.matchesWebSocketPath("/other"));
        assertFalse("query string 里的 /ws 不算", HttpRequestHandler.matchesWebSocketPath("/other?p=/ws"));
    }

    @Test
    public void nonWsPathReturnsNotFoundWithoutExternalLinks() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler());
        try {
            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/other"));
            FullHttpResponse response = channel.readOutbound();
            assertNotNull("非 /ws 路径必须有一条响应", response);
            try {
                assertEquals(HttpResponseStatus.NOT_FOUND, response.status());
                String body = response.content().toString(CharsetUtil.UTF_8);
                assertEquals("Not Found", body);
                assertFalse("响应体不能包含外部图床链接（历史垃圾）", body.contains("imgur"));
                assertEquals("非 /ws 路径必须是纯文本", "text/plain; charset=UTF-8",
                        response.headers().get(HttpHeaderNames.CONTENT_TYPE));
            } finally {
                ReferenceCountUtil.release(response);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void keepAliveRequestKeepsTheConnectionOpen() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler());
        try {
            // HTTP/1.1 且不写 Connection: close = keep-alive（HttpUtil.isKeepAlive 的判据）
            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/other"));
            channel.runPendingTasks();
            FullHttpResponse response = channel.readOutbound();
            assertNotNull(response);
            try {
                assertEquals(HttpResponseStatus.NOT_FOUND, response.status());
                assertEquals("keep-alive 请求必须回 keep-alive",
                        HttpHeaderValues.KEEP_ALIVE.toString(),
                        response.headers().get(HttpHeaderNames.CONNECTION));
            } finally {
                ReferenceCountUtil.release(response);
            }
            assertTrue("keep-alive 请求不能关闭连接（改造前这里逻辑写反了）", channel.isOpen());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void connectionCloseRequestClosesTheChannel() {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler());
        try {
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/other");
            request.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            channel.writeInbound(request);
            channel.runPendingTasks();
            FullHttpResponse response = channel.readOutbound();
            assertNotNull(response);
            try {
                assertEquals(HttpResponseStatus.NOT_FOUND, response.status());
                assertEquals("Connection: close 请求必须回 close",
                        HttpHeaderValues.CLOSE.toString(),
                        response.headers().get(HttpHeaderNames.CONNECTION));
            } finally {
                ReferenceCountUtil.release(response);
            }
            assertFalse("Connection: close 请求处理完必须关闭连接", channel.isOpen());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void wsPathWithQueryStringIsForwardedDownstream() {
        final Object[] forwarded = new Object[1];
        EmbeddedChannel channel = new EmbeddedChannel(new HttpRequestHandler(), new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                forwarded[0] = msg;
            }
        });
        try {
            channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/ws?token=abc"));
            assertNotNull("带 query string 的 /ws 必须转发给下游（WebSocket 握手处理器）", forwarded[0]);
            assertEquals("/ws?token=abc", ((FullHttpRequest) forwarded[0]).uri());
            assertTrue("转发路径上不应产生 HTTP 响应", channel.outboundMessages().isEmpty());
        } finally {
            ReferenceCountUtil.release(forwarded[0]);
            channel.finishAndReleaseAll();
        }
    }
}
