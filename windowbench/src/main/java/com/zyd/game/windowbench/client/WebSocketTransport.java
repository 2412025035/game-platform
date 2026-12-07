package com.zyd.game.windowbench.client;

import com.zyd.game.windowbench.fleet.PlayerFleet;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketHandshakeException;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebSocket 载体（当前游戏服用的就是它）。
 * <p>
 * 它<b>只搬运字节</b>：把 {@code byte[]} 包成一个二进制帧发出去，把收到的二进制帧解出
 * {@code byte[]} 交给上层。帧里的长度前缀、msgType、cmd、PB 载荷统统不认识 ——
 * 那些是 {@link MessageCodec} 与 {@link PbCodec} 的事。
 *
 * <h2>与 gameclient 的差别，以及为什么必须改</h2>
 * gameclient 的 {@code SimpleWebSocketClient} <b>每条连接建一个 {@code NioEventLoopGroup}</b>。
 * 那是给"人手动连一两条"用的工具，压测端要开成千上万条连接，这个做法会瞬间把线程数和
 * 直接内存打满 —— 测出来的"承载量"其实是在测压测端自己有多糟。
 * 所以这里把 {@link EventLoopGroup} 提到 {@link Factory} 里<b>全局共享</b>，
 * 连接只占一个 Channel。
 *
 * <h2>收包为什么必须拷贝</h2>
 * Netty 的 {@code SimpleChannelInboundHandler} 在处理完消息后会自动释放 ByteBuf
 * （引用计数归零，底层内存被回收）。把 ByteBuf 直接交给上层，等于把一块随时会被回收的内存
 * 交出去 —— 典型表现是"偶发解析出乱码"，且随负载升高而变多。这里在回调前拷成 {@code byte[]}。
 *
 * <h2>{@code wss}（2026-10-14 晚）</h2>
 * 地址是 {@code wss://} 时，管线最前面会多一个 {@code SslHandler} —— 升级握手、帧格式、
 * 上层（消息层、虚拟玩家）逐字节不变，这正是"载体可替换"的意思。
 * <b>加密默认关闭</b>：必须显式 {@link Factory#withSslContext}，而
 * "地址写 {@code wss://} 却没给上下文"会<b>直接失败</b>，不会静默压一条明文链路
 * （见 {@link Factory#open(URI, ByteSink)}）。
 */
public final class WebSocketTransport implements Transport {

    /**
     * 单个 WebSocket 帧的载荷上限。
     * <p>
     * 与 gameclient 用同一个值：这是服务端写帧时的期望上限，比它小会让服务端正常的大响应
     * （例如登录时下发的一大堆初始化数据）触发协议错误并被断连。
     * 注意它和 {@link MessageCodec#MAX_PACKET_BYTES} 是两个层面的限制：
     * 后者管"一条逻辑消息"，前者管"一个 WS 帧"。
     */
    public static final int DEFAULT_MAX_FRAME_BYTES = 1_280_000;

    private final Channel channel;
    private final ByteSink sink;

    private WebSocketTransport(Channel channel, ByteSink sink) {
        this.channel = channel;
        this.sink = sink;
    }

    @Override
    public void connect() throws Exception {
        // 连接与握手在 Factory.open 里已经完成（要拿到握手结果才能算连接成功）。
    }

    @Override
    public void send(byte[] data) {
        if (!isActive()) {
            throw new IllegalStateException("连接不可用，无法发送 " + data.length + " 字节");
        }
        // wrap buffer 会把引用计数交给帧，由 Netty 负责释放，这里不做拷贝。
        channel.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(data)));
    }

    @Override
    public boolean isActive() {
        return channel.isActive();
    }

    @Override
    public void close() {
        if (!channel.isActive() && !channel.isOpen()) {
            return;
        }
        try {
            channel.writeAndFlush(new CloseWebSocketFrame()).syncUninterruptibly();
        } catch (RuntimeException ignored) {
            // 对端已经断了：直接关闭通道即可，关闭本身不该抛错。
        }
        channel.close().syncUninterruptibly();
    }

    /**
     * 当前使用的本地端口（排障用：能确认压在哪个源端口上）。
     */
    public int localPort() {
        Object addr = channel.localAddress();
        return addr instanceof java.net.InetSocketAddress ? ((java.net.InetSocketAddress) addr).getPort() : -1;
    }

    /**
     * 连接的工厂：持有<b>共享</b>的 {@link EventLoopGroup}，并负责把收到的字节回灌给上层。
     * <p>
     * 这是压测端与 gameclient 最关键的结构差异：一条连接一个事件循环组的做法，
     * 在几百条连接规模下就会因为线程爆炸和内存占用而失真。共享事件循环组之后，
     * 连接数只受限于操作系统（句柄、源端口、内存），压出来的才是<b>服务端</b>的承载量。
     */
    public static final class Factory implements TransportFactory {

        private final EventLoopGroup group;
        private final int maxFrameBytes;
        private final java.net.URI target;
        private final AtomicInteger connections = new AtomicInteger();
        /**
         * "建连 + WS 握手"的等待上限。
         * <p>
         * <b>必须有上界</b>：{@link PlayerFleet} 的登录许可只覆盖"建连 + 登录"，
         * 而一个"TCP 连上了但握手永远不完成"的连接会把这个许可<b>永久</b>占住 ——
         * 8 个（默认 {@code maxConcurrentLogins}）这样的连接就能让整场压测再也登不进新玩家。
         * 实测（2026-09-22，200 / 300 档）：正好卡在 100 个在线，
         * 而服务端侧 {@code denied=0}、error 日志一条都没有 —— 现象与"服务端到顶"一模一样，
         * 实际却是压测端把自己堵死了。
         */
        private Duration handshakeTimeout = Duration.ofSeconds(15);

        /**
         * 客户端 TLS 上下文；{@code null} = 明文（<b>默认</b>）。
         * <p>
         * <b>加密默认关闭</b>（与引擎侧同一条约定）：只有显式 {@link #withSslContext} 之后
         * {@code wss://} 才可用。而"地址是 {@code wss://} 却没给上下文"是<b>启动期失败</b>，
         * 不会静默退回明文 —— 那会让压测结果看起来正常、实际压的是一条没加密的链路
         * （见 {@link #open(URI, ByteSink)}）。
         */
        private SslContext sslContext;

        /**
         * @param ioThreads 事件循环线程数；0 表示按 Netty 默认（2 × 核数）。
         *                  压测端是纯 I/O 等待，线程数不需要多 —— 连接数由 Channel 决定，
         *                  不由线程数决定，线程开多了只会增加上下文切换。
         */
        public Factory(int ioThreads) {
            this(null, ioThreads, DEFAULT_MAX_FRAME_BYTES);
        }

        public Factory(int ioThreads, int maxFrameBytes) {
            this(null, ioThreads, maxFrameBytes);
        }

        /**
         * 绑定目标地址的工厂：压测舰队用这个构造，之后只需要 {@link #open(ByteSink)}。
         */
        public Factory(java.net.URI target, int ioThreads) {
            this(target, ioThreads, DEFAULT_MAX_FRAME_BYTES);
        }

        public Factory(java.net.URI target, int ioThreads, int maxFrameBytes) {
            this.target = target;
            this.group = ioThreads > 0 ? new MultiThreadIoEventLoopGroup(ioThreads, NioIoHandler.newFactory()) : new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
            this.maxFrameBytes = maxFrameBytes;
        }

        /**
         * 启用客户端 TLS（压 {@code wss://} 时<b>必须</b>调它）。
         * <p>
         * 传 {@code null} 表示恢复"明文"（默认）—— 允许把上下文再摘掉，语义与构造时一致。
         *
         * @param context 客户端上下文；{@code null} = 明文
         */
        public Factory withSslContext(SslContext context) {
            this.sslContext = context;
            return this;
        }

        /**
         * <b>不校验证书</b>的客户端上下文：压测自签证书的测试服时用。
         * <p>
         * <b>危险</b>：它接受任何证书，也就等于没有身份校验（中间人可以随意冒充服务端）。
         * 只在"压自己搭的测试服"时用，<b>不要</b>拿它去压任何生产/预发环境。
         * 名字里带 {@code insecure} 就是为了让它在代码评审时一眼被认出来 ——
         * 调用点应当写在压测入口（{@code tools/}）里，而不是藏在通用工具类里。
         */
        public static SslContext insecureClientContext() {
            try {
                return SslContextBuilder.forClient()
                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                        .build();
            } catch (Exception e) {
                throw new IllegalStateException("构造压测用的客户端 TLS 上下文失败", e);
            }
        }

        /**
         * 设置"建连 + WS 握手"的等待上限（见 {@link #handshakeTimeout} 的说明）。
         *
         * @param timeout 上限；{@code null} 或非正值表示沿用默认（15s）
         */
        public Factory withHandshakeTimeout(Duration timeout) {
            if (timeout != null && !timeout.isZero() && !timeout.isNegative()) {
                this.handshakeTimeout = timeout;
            }
            return this;
        }

        @Override
        public String protocol() {
            return "websocket";
        }

        @Override
        public String describeTarget() {
            return target == null ? "(未绑定地址)" : target.toString();
        }

        /**
         * 用构造时绑定的地址建一条连接。
         */
        @Override
        public WebSocketTransport open(ByteSink sink) throws Exception {
            if (target == null) {
                throw new IllegalStateException("工厂没有绑定目标地址，请用 Factory(URI, ioThreads) 构造");
            }
            return open(target, sink);
        }

        /**
         * 建立一条连接并等握手完成。
         *
         * @param uri  形如 {@code ws://127.0.0.1:9100/ws}
         * @param sink 收到字节的回调
         * @throws Exception 连接或握手失败
         */
        public WebSocketTransport open(URI uri, ByteSink sink) throws Exception {
            String scheme = uri.getScheme() == null ? "ws" : uri.getScheme();
            if (!"ws".equalsIgnoreCase(scheme) && !"wss".equalsIgnoreCase(scheme)) {
                throw new IllegalArgumentException("只支持 ws/wss，收到: " + uri);
            }
            String host = uri.getHost() == null ? "127.0.0.1" : uri.getHost();
            int port = uri.getPort();
            boolean tls = "wss".equalsIgnoreCase(scheme);
            if (port == -1) {
                port = tls ? 443 : 80;
            }
            // 地址与上下文必须一致：不一致时宁可失败，也不要"以为压的是 wss、其实压的是明文"。
            if (tls && sslContext == null) {
                throw new IllegalStateException("目标是 wss:// 但工厂没有 TLS 上下文："
                        + "请先 withSslContext(Factory.insecureClientContext())（自签证书的测试服）"
                        + "或传入信任该服务端证书的 SslContext。压测端不会静默退回明文。");
            }
            if (!tls && sslContext != null) {
                throw new IllegalStateException("工厂给了 TLS 上下文，但目标地址是 " + scheme + ":// —— "
                        + "两者矛盾（会让人以为压的是加密链路）。请把地址改成 wss://，或不要设置上下文。");
            }
            final SslContext context = sslContext;

            final WebSocketClientHandshaker handshaker = WebSocketClientHandshakerFactory.newHandshaker(
                    uri, WebSocketVersion.V13, null, false, new DefaultHttpHeaders(), maxFrameBytes);
            final Handler handler = new Handler(handshaker, sink);

            Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(group)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.TCP_NODELAY, true)
                    // TCP 建连也要有上界：光靠 await 只能限制"我们等多久"，
                    // 不设它的话内核层面的连接尝试会一直挂着，连接对象也回收不掉。
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) handshakeTimeout.toMillis())
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            if (context != null) {
                                // 必须是最前面：后面的 HTTP 编解码与 WS 握手跑在解密后的字节上。
                                ch.pipeline().addFirst("tls", context.newHandler(ch.alloc()));
                            }
                            ch.pipeline()
                                    .addLast("http-codec", new HttpClientCodec())
                                    .addLast("aggregator", new HttpObjectAggregator(65536))
                                    .addLast("ws-handler", handler);
                        }
                    });

            ChannelFuture connectFuture = bootstrap.connect(host, port);
            try {
                handler.awaitHandshake(connectFuture, handshakeTimeout);
            } catch (Exception e) {
                connectFuture.channel().close();
                throw e;
            }
            connections.incrementAndGet();
            return new WebSocketTransport(connectFuture.channel(), sink);
        }

        /**
         * 已建立的连接数（工厂级计数，压测端会交叉核对自己记的虚拟玩家数）。
         */
        public int connections() {
            return connections.get();
        }

        @Override
        public void close() {
            group.shutdownGracefully(0, 200, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }

        /**
         * 通道处理器：完成 WS 握手，并把每个二进制帧的载荷交给上层。
         * <p>
         * 它<b>刻意不循环拆包</b>：一个 WS 帧里可能装着多条逻辑消息（服务端合并写），
         * 一条逻辑消息也可能跨帧到达。拆包统一由 {@link MessageCodec.Decoder} 负责，
         * 这里只负责"把字节顺序、完整地送上去"。
         */
        private static final class Handler extends SimpleChannelInboundHandler<Object> {

            private final WebSocketClientHandshaker handshaker;
            private final ByteSink sink;
            private io.netty.channel.ChannelPromise handshake;
            private volatile Throwable failure;

            Handler(WebSocketClientHandshaker handshaker, ByteSink sink) {
                this.handshaker = handshaker;
                this.sink = sink;
            }

            @Override
            public void handlerAdded(ChannelHandlerContext ctx) {
                handshake = ctx.newPromise();
            }

            @Override
            public void channelActive(ChannelHandlerContext ctx) {
                handshaker.handshake(ctx.channel());
            }

            /**
             * 阻塞等握手结果：连接成功与否必须在这里就确定下来，
             * 否则虚拟玩家会在"以为连上了"的状态下一直发消息、一直等不到响应。
             * <p>
             * <b>两个等待都必须有上界</b>（原实现用的是 {@code syncUninterruptibly()}，没有上界）：
             * 没有上界时，一个"TCP 连上了但握手永远不完成"的连接会把
             * {@link PlayerFleet} 的登录许可永久占住 —— 8 个就能让整场压测再也登不进新玩家。
             * 实测（2026-09-22，200 / 300 档）：正好卡在 100 个在线，服务端侧却完全健康。
             * <p>
             * 超时抛 {@code TimeoutException} 而不是 {@code IllegalStateException}：
             * 前者会被 {@code FleetMetrics.classify} 归成 TIMEOUT（"服务端没回或回得太慢"），
             * 后者会被归成 DISCONNECTED —— 两者的排查方向不同，不能混。
             */
            void awaitHandshake(ChannelFuture connectFuture, Duration timeout) throws Exception {
                long timeoutMillis = timeout.toMillis();
                if (!connectFuture.await(timeoutMillis)) {
                    throw new java.util.concurrent.TimeoutException(
                            "建连超时（" + timeoutMillis + "ms）");
                }
                if (!connectFuture.isSuccess()) {
                    Throwable cause = connectFuture.cause();
                    throw new IllegalStateException("建连失败: " + cause, cause);
                }
                if (!handshake.await(timeoutMillis)) {
                    throw new java.util.concurrent.TimeoutException(
                            "WebSocket 握手超时（" + timeoutMillis + "ms）—— 对端接受了 TCP 连接但没回握手响应");
                }
                if (failure != null) {
                    throw new IllegalStateException("WebSocket 握手失败: " + failure, failure);
                }
                if (!handshaker.isHandshakeComplete()) {
                    throw new IllegalStateException("WebSocket 握手未完成");
                }
            }

            @Override
            public void channelInactive(ChannelHandlerContext ctx) {
                // 对端断开：把等待中的握手也失败掉，避免永久阻塞。
                if (handshake != null && !handshake.isDone()) {
                    handshake.setFailure(new IllegalStateException("连接在握手完成前被关闭"));
                }
            }

            @Override
            protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
                if (!handshaker.isHandshakeComplete()) {
                    try {
                        handshaker.finishHandshake(ctx.channel(), (io.netty.handler.codec.http.FullHttpResponse) msg);
                        handshake.setSuccess();
                    } catch (WebSocketHandshakeException e) {
                        failure = e;
                        handshake.setFailure(e);
                    }
                    return;
                }
                if (msg instanceof BinaryWebSocketFrame) {
                    BinaryWebSocketFrame frame = (BinaryWebSocketFrame) msg;
                    ByteBuf content = frame.content();
                    int length = content.readableBytes();
                    if (length == 0) {
                        return;
                    }
                    // 必须拷贝：本处理器返回后 Netty 会自动释放这块钱（引用计数归零）。
                    byte[] copy = new byte[length];
                    content.readBytes(copy);
                    sink.accept(copy, 0, length);
                    return;
                }
                if (msg instanceof PingWebSocketFrame) {
                    ctx.writeAndFlush(new PongWebSocketFrame(((PingWebSocketFrame) msg).content().retain()));
                    return;
                }
                if (msg instanceof PongWebSocketFrame) {
                    return;
                }
                if (msg instanceof CloseWebSocketFrame) {
                    ctx.close();
                }
                // 文本帧服务端不用；忽略而不报错，避免因无关帧把连接打掉。
            }

            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                failure = cause;
                if (handshake != null && !handshake.isDone()) {
                    handshake.setFailure(cause);
                }
                ctx.close();
            }
        }
    }
}
