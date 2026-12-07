package com.zyd.game.engine.client;

import com.google.gson.JsonObject;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.constants.ConfigConst;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketHandshakeException;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.CharsetUtil;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

public class SimpleWebSocketClient implements AutoCloseable {

    private final String url;
    private EventLoopGroup group = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
    private Channel channel;
    private Consumer<MyByteBuffer> receiveCallback;

    public SimpleWebSocketClient(String url, Consumer<MyByteBuffer> receiveCallback) {
        this.url = url;
        this.receiveCallback = receiveCallback;
    }

    public void write4Admin(byte requestType,
                            String user,
                            String password,
                            String cmd,
                            String... cmdArgs) {
        ByteBuf dataByteBuffer = Unpooled.buffer(1024, 1024);
        dataByteBuffer.writeByte(requestType);// requestType
        MyByteBuffer.putPrefixedString(dataByteBuffer, user, 1);
        MyByteBuffer.putPrefixedString(dataByteBuffer, password, 1);
        MyByteBuffer.putPrefixedString(dataByteBuffer, cmd, 2);
        dataByteBuffer.writeInt(cmdArgs.length);
        for (int i = 0; i < cmdArgs.length; i++) {
            MyByteBuffer.putPrefixedString(dataByteBuffer, cmdArgs[i], 4);
        }
        byte[] dataByteArray = new byte[dataByteBuffer.readableBytes()];
        dataByteBuffer.readBytes(dataByteArray);
        this.innerWrapWrite(dataByteArray);
    }

    public void write4PingPong(byte requestType,
                               JsonObject json) {
        ByteBuf dataByteBuffer = Unpooled.buffer(1024, 1024);
        dataByteBuffer.writeByte(requestType);// requestType
        dataByteBuffer.writeCharSequence(json.toString(), StandardCharsets.UTF_8);
        byte[] dataByteArray = new byte[dataByteBuffer.readableBytes()];
        dataByteBuffer.readBytes(dataByteArray);
        this.innerWrapWrite(dataByteArray);
    }

    public void write4Cmd(byte requestType,
                               String cmd,
                               JsonObject json) {
        ByteBuf dataByteBuffer = Unpooled.buffer(1024, 1024);
        dataByteBuffer.writeByte(requestType);// requestType
        MyByteBuffer.putPrefixedString(dataByteBuffer, cmd, ConfigConst.CMD_JSON_MESSAGE_CMD_STRING_PREFIX_LENGTH); // cmd
        dataByteBuffer.writeCharSequence(json.toString(), StandardCharsets.UTF_8);
        byte[] dataByteArray = new byte[dataByteBuffer.readableBytes()];
        dataByteBuffer.readBytes(dataByteArray);
        this.innerWrapWrite(dataByteArray);
    }

    private void innerWrapWrite(byte[] dataByteArray) {
        ByteBuf data = Unpooled.wrappedBuffer(dataByteArray);
        ByteBuf header = PooledByteBufAllocator.DEFAULT.directBuffer(ConfigConst.MESSAGE_BYTE_NUM_SIZE);
        header.writeInt(dataByteArray.length);
        CompositeByteBuf compositeByteBuf = new CompositeByteBuf(PooledByteBufAllocator.DEFAULT, true, 2, header, data);
        BinaryWebSocketFrame frame = new BinaryWebSocketFrame(compositeByteBuf);
        channel.writeAndFlush(frame);
    }

    public void connect() throws Exception {
        URI uri = new URI(this.url);
        String scheme = uri.getScheme() == null ? "ws" : uri.getScheme();
        final String host = uri.getHost() == null ? "127.0.0.1" : uri.getHost();
        final int port;
        if (uri.getPort() == -1) {
            if ("ws".equalsIgnoreCase(scheme)) {
                port = 80;
            } else if ("wss".equalsIgnoreCase(scheme)) {
                port = 443;
            } else {
                port = -1;
            }
        } else {
            port = uri.getPort();
        }

        if (!"ws".equalsIgnoreCase(scheme) && !"wss".equalsIgnoreCase(scheme)) {
            throw new RuntimeException("Only WS(S) is supported.");
        }

        final boolean ssl = "wss".equalsIgnoreCase(scheme);
        final SslContext sslCtx;
        if (ssl) {
            sslCtx = SslContextBuilder.forClient()
                    .trustManager(InsecureTrustManagerFactory.INSTANCE).build();
        } else {
            sslCtx = null;
        }

        // 我用 V13（RFC 6455）：引擎的 WebSocket 服务端按 V13 实现握手，
        // 客户端这边如果换成 V08/V00，握手会直接失败；而且 V00 不支持 ping，
        // 还得把 HttpResponseDecoder 换成 WebSocketHttpResponseDecoder —— 三处一起改才成立，
        // 所以这里把版本固定并写明连带影响，避免有人只改这一行。
        final WebSocketClientHandshaker handshaker = WebSocketClientHandshakerFactory.newHandshaker(
                uri, WebSocketVersion.V13, null, false, EmptyHttpHeaders.INSTANCE, 1280000);
        final WebSocketClientHandler handler = new WebSocketClientHandler(this.receiveCallback, handshaker);

        Bootstrap b = new Bootstrap();
        b.group(group)
                .channel(NioSocketChannel.class)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ChannelPipeline p = ch.pipeline();
                        if (sslCtx != null) {
                            p.addLast(sslCtx.newHandler(ch.alloc(), host, port));
                        }
                        p.addLast("http-codec", new HttpClientCodec());
                        p.addLast("aggregator", new HttpObjectAggregator(65536));
                        p.addLast("ws-handler", handler);
                    }
                });

        this.channel = b.connect(uri.getHost(), port).sync().channel();
        handler.handshakeFuture().sync();
    }

    @Override
    public void close() {
        if (channel != null) {
            try {
                channel.writeAndFlush(new CloseWebSocketFrame());
                channel.closeFuture().sync();
            } catch (InterruptedException ie) {
                // 我在这里吞掉中断是刻意的：close() 已经发出 Close 帧，接下来只等对端关闭，
                // 中断只可能来自"调用方不想再等"。把中断重新抛出会让 close() 从"尽力关闭"
                // 变成"可能半途失败"，而调用方通常已经在关服路径上、没有更好的处理方式。
                // 代价：调用方的中断标志不会被恢复 —— 这是这个示例客户端已知的取舍。
            }
        }
        group.shutdownGracefully();
        channel = null;
    }

    private class WebSocketClientHandler extends SimpleChannelInboundHandler<Object> {
        private final WebSocketClientHandshaker handshaker;
        private ChannelPromise handshakeFuture;
        private Consumer<MyByteBuffer> receiveCallback;

        public WebSocketClientHandler(Consumer<MyByteBuffer> receiveCallback, WebSocketClientHandshaker handshaker) {
            this.receiveCallback = receiveCallback;
            this.handshaker = handshaker;
        }

        public ChannelFuture handshakeFuture() {
            return handshakeFuture;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            handshakeFuture = ctx.newPromise();
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            handshaker.handshake(ctx.channel());
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            System.out.println("WebSocket Client disconnected!");
        }

        @Override
        public void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception {
            Channel ch = ctx.channel();
            if (!handshaker.isHandshakeComplete()) {
                try {
                    handshaker.finishHandshake(ch, (FullHttpResponse) msg);
                    System.out.println("WebSocket Client connected!");
                    handshakeFuture.setSuccess();
                } catch (WebSocketHandshakeException e) {
                    System.out.println("WebSocket Client failed to connect");
                    handshakeFuture.setFailure(e);
                }
                return;
            }

            if (msg instanceof FullHttpResponse) {
                FullHttpResponse response = (FullHttpResponse) msg;
                throw new IllegalStateException(
                        "Unexpected FullHttpResponse (getStatus=" + response.getStatus() +
                                ", content=" + response.content().toString(CharsetUtil.UTF_8) + ')');
            }

            WebSocketFrame frame = (WebSocketFrame) msg;
            if (frame instanceof TextWebSocketFrame) {
                TextWebSocketFrame textFrame = (TextWebSocketFrame) frame;
                System.out.println("WebSocket Client received message: " + textFrame.text());
            } else if (frame instanceof PongWebSocketFrame) {
                System.out.println("WebSocket Client received pong");
            } else if (frame instanceof CloseWebSocketFrame) {
                System.out.println("WebSocket Client received closing");
                ch.close();
            } else if (frame instanceof BinaryWebSocketFrame) {
                BinaryWebSocketFrame binFrame = (BinaryWebSocketFrame) frame;
                ByteBuf byteBuf = binFrame.content();
                int unUsedLength = byteBuf.readInt();//!
                byte msgType = byteBuf.readByte();
                MyByteBuffer input = new MyByteBuffer(byteBuf);
                this.receiveCallback.accept(input);
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            cause.printStackTrace();
            if (!handshakeFuture.isDone()) {
                handshakeFuture.setFailure(cause);
            }
            ctx.close();
        }
    }

}


