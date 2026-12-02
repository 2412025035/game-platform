package com.zyd.game.windowbench.client;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.nio.NioDatagramChannel;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.zyd.game.windowbench.BenchLog;

/**
 * <b>裸 UDP</b> 载体：一条连接 = 一个本地端口，一次 {@link #send} = <b>一个数据报</b>。
 *
 * <p>
 * 它与 {@link WebSocketTransport} 并列，是"载体层必须可替换"（见模块文档 §二·一·2）
 * 这条约束下的第三种实现。对应引擎侧的 {@code transport/udp}（{@code UdpNettyEngine}）：
 * <b>一个本地端口 = 服务端一个会话</b>（服务端按数据报的源地址索引会话，见
 * {@code UdpSessionManager}），所以"一条连接一个虚拟玩家"这条约定在 UDP 上同样成立 ——
 * 端口不同就是不同玩家，压测端的虚拟玩家不需要任何改动。
 *
 * <h2>与 WebSocket 载体的三点语义差异（改上层代码前必读）</h2>
 * <ol>
 *   <li><b>一次 {@link #send} 必须是一条完整帧</b>：裸 UDP 上"一个数据报必须落在帧边界上"
 *       是<b>引擎侧的约定</b> —— 一个数据报里可以装 1..N 条完整帧，但出现"半截帧"时
 *       引擎会<b>丢弃这个数据报 + 计数</b>（<b>不关会话</b>，见引擎文档 §二十·八 的 D8），
 *       因为丢一个数据报会让之后所有字节错位（静默乱码），不能像 TCP 那样"等下一个数据报补齐"。
 *       <b>失败模式是"这条消息没了"而不是"连接断了"</b> —— 所以上层看到的是超时，
 *       而不是断线重连；排查时先看引擎侧的 {@code droppedMalformedDatagrams()} 计数。
 *       所以本载体<b>不做任何分片</b>，调用方必须"一条消息一次 send"。
 *       （WebSocket 没这条约束：一条消息可以跨帧、一个帧可以装多条消息。）</li>
 *   <li><b>一次回调 = 一个数据报</b>：{@link Transport.ByteSink} 每次拿到的是<b>恰好一个
 *       数据报</b>的内容，而不是"一段字节流"。上层 {@link MessageCodec.Decoder} 的累积器
 *       因此应当在每次回调后恰好清空（{@code bufferedBytes() == 0}）；若某次回调后还有剩余，
 *       说明有帧跨了数据报 —— 那在 UDP 上不是"等下一个数据报补齐"，而是<b>错位</b>。</li>
 *   <li><b>{@link #isActive()} 不代表对端活着</b>：裸 UDP 没有"断开"这个信号，
 *       它只回答"本地端口还绑着"。所以"服务端进程没了"在 UDP 上<b>不会</b>让
 *       {@code isActive()} 变 false —— 除非内核回一条 ICMP 端口不可达，那时
 *       {@code exceptionCaught(...)} 会关掉本地 Channel（{@code isActive()} 随之变 false，
 *       于是虚拟玩家会重连）。这条差异决定了：UDP 上的"对端挂了"主要靠<b>请求超时</b>发现，
 *       而不是靠连接状态。</li>
 * </ol>
 *
 * <h2>接收上限必须显式设（"大响应静默消失"的唯一防线）</h2>
 * Netty 的 {@code DatagramChannel} 默认用 {@code FixedRecvByteBufAllocator(2048)}，
 * 超出的部分被内核<b>静默截断</b>（Netty 不报错）—— 表现是"响应收不全"，
 * 排查方向会跑到编解码上。所以这里按 {@link #DEFAULT_MAX_DATAGRAM_BYTES} 显式设，
 * 并允许工厂调大/调小。
 *
 * <h2>已知边界（别高估）</h2>
 * <ul>
 *   <li><b>不校验数据报来源地址</b>：服务端绑 {@code 0.0.0.0} 且有多块网卡时，
 *       回包的源地址可能与目标地址不同；按来源过滤会把正常回包丢掉。</li>
 *   <li><b>无可靠性</b>：不重传、不排序。压测端因此<b>不能</b>用"丢一个包就重试"的方式
 *       掩盖它 —— 丢包率本身就是被测指标之一（见 {@code RunOwnEngineBaseline} 的
 *       {@code --transport=udp} 口径）。</li>
 *   <li><b>明文</b>：加密（AEAD over KCP）还没做，且按全仓约定同样默认关闭。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * {@link Factory} 持有一个<b>跨连接共享</b>的 {@link EventLoopGroup}（与
 * {@link WebSocketTransport.Factory} 同一个理由：一条连接一个事件循环组在几百条连接规模下
 * 会让压测端自己先崩，那时测的是压测端有多糟）；每条连接只占一个 {@link DatagramChannel}。
 * 计数用 {@link AtomicLong}（发送方在压测线程、接收方在 I/O 线程）。
 */
public final class UdpTransport implements Transport {

    /**
     * 单个数据报的接收上限（字节），默认 {@code 4 + 65536}。
     * <p>
     * <b>这个默认值不是随便挑的</b>：它与引擎侧 {@code udp.maxDatagramBytes} 的"自动值"
     * 同口径 —— {@code 4 + tcpInByteNumLimit}，而随包模板的 {@code tcpInByteNumLimit} 是 65536。
     * 也就是"能收下服务端按最大合法帧回的消息"。服务端配了更小的 {@code tcpInByteNumLimit} 时，
     * 这里只会"偏大"（多占一点缓冲，不会出错）。
     */
    public static final int DEFAULT_MAX_DATAGRAM_BYTES = 4 + 65536;

    private final Channel channel;
    private final ByteSink sink;
    private final InetSocketAddress target;
    private final AtomicLong datagramsSent;
    private final AtomicLong datagramsReceived;

    private UdpTransport(Channel channel, ByteSink sink, InetSocketAddress target,
                         AtomicLong datagramsSent, AtomicLong datagramsReceived) {
        this.channel = channel;
        this.sink = sink;
        this.target = target;
        this.datagramsSent = datagramsSent;
        this.datagramsReceived = datagramsReceived;
    }

    @Override
    public void connect() throws Exception {
        // 本地端口绑定在 Factory.open 里完成（UDP 没有握手可等）。
    }

    /**
     * 发送<b>一个数据报</b>：{@code data} 必须是一条完整帧（见类注释第 1 条）。
     * <p>
     * 与 {@link WebSocketTransport#send} 同一个取舍：用 {@code wrappedBuffer} 包装调用方的数组，
     * <b>不拷贝</b>，所有权交给数据报、由 Netty 写完释放。所以调用方在写完成前不要复用/修改该数组。
     */
    @Override
    public void send(byte[] data) {
        if (!isActive()) {
            throw new IllegalStateException("连接不可用，无法发送 " + (data == null ? 0 : data.length) + " 字节");
        }
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("UDP 载体不接受空数据报：一次 send 必须是一条完整帧"
                    + "（帧至少含 4 字节长度前缀 + 1 字节类型）");
        }
        channel.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(data), target));
        datagramsSent.incrementAndGet();
    }

    /**
     * 本地 Channel 是否还开着。
     * <p>
     * <b>它不代表对端活着</b>（见类注释第 3 条）：裸 UDP 没有断开信号。
     */
    @Override
    public boolean isActive() {
        return channel.isActive();
    }

    @Override
    public void close() {
        if (!channel.isOpen()) {
            return;
        }
        channel.close().syncUninterruptibly();
    }

    /** 当前使用的本地端口（排障与"一个玩家一个端口"的核对都用它）。 */
    public int localPort() {
        Object addr = channel.localAddress();
        return addr instanceof InetSocketAddress ? ((InetSocketAddress) addr).getPort() : -1;
    }

    /** 本连接发出的数据报数（<b>不是</b>字节数）—— 用来核对"一条消息 = 一个数据报"。 */
    public long datagramsSent() {
        return datagramsSent.get();
    }

    /** 本连接收到的数据报数。 */
    public long datagramsReceived() {
        return datagramsReceived.get();
    }

    /**
     * 载体工厂：持有<b>共享</b>的 {@link EventLoopGroup}，并负责把每个数据报回灌给上层。
     */
    public static final class Factory implements TransportFactory {

        private final EventLoopGroup group;
        private final URI target;
        private final int maxDatagramBytes;
        private final AtomicInteger connections = new AtomicInteger();
        private final AtomicLong datagramsSent = new AtomicLong();
        private final AtomicLong datagramsReceived = new AtomicLong();

        /**
         * @param ioThreads 事件循环线程数；0 表示按 Netty 默认（2 × 核数）。
         *                  压测端是纯 I/O 等待，线程开多了只增加上下文切换。
         */
        public Factory(int ioThreads) {
            this(null, ioThreads, DEFAULT_MAX_DATAGRAM_BYTES);
        }

        /** 绑定目标地址的工厂：压测舰队用这个构造，之后只需要 {@link #open(ByteSink)}。 */
        public Factory(URI target, int ioThreads) {
            this(target, ioThreads, DEFAULT_MAX_DATAGRAM_BYTES);
        }

        public Factory(URI target, int ioThreads, int maxDatagramBytes) {
            if (maxDatagramBytes <= 0) {
                throw new IllegalArgumentException("maxDatagramBytes 必须为正数，收到 " + maxDatagramBytes);
            }
            this.target = target;
            this.group = ioThreads > 0 ? new MultiThreadIoEventLoopGroup(ioThreads, NioIoHandler.newFactory()) : new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
            this.maxDatagramBytes = maxDatagramBytes;
        }

        @Override
        public String protocol() {
            return "udp";
        }

        @Override
        public String describeTarget() {
            return target == null ? "(未绑定地址)" : target.toString();
        }

        @Override
        public UdpTransport open(ByteSink sink) throws Exception {
            if (target == null) {
                throw new IllegalStateException("工厂没有绑定目标地址，请用 Factory(URI, ioThreads) 构造");
            }
            return open(target, sink);
        }

        /**
         * 绑定一个本地随机端口，并把它当作"这条连接"。
         * <p>
         * <b>为什么 UDP 的 open 里没有握手</b>：UDP 无连接，服务端的会话是"收到第一个数据报"
         * 才建立的。所以"连上了"在这里只意味着"本地端口绑好了"，<b>不代表服务端可达</b> ——
         * 可达性只能靠第一条请求的响应来证明（见类注释第 3 条）。
         *
         * @param uri 形如 {@code udp://127.0.0.1:61236}（<b>没有路径</b>；给了路径会直接失败）
         */
        public UdpTransport open(URI uri, ByteSink sink) throws Exception {
            String scheme = uri.getScheme() == null ? "udp" : uri.getScheme();
            if (!"udp".equalsIgnoreCase(scheme)) {
                throw new IllegalArgumentException("UdpTransport 只支持 udp://，收到: " + uri);
            }
            String host = uri.getHost();
            if (host == null) {
                throw new IllegalArgumentException("目标地址缺少主机名: " + uri);
            }
            int port = uri.getPort();
            if (port <= 0) {
                throw new IllegalArgumentException("目标地址缺少端口: " + uri
                        + "（UDP 没有默认端口可回落，必须显式写）");
            }
            // UDP 端点没有"路径"这个概念。显式失败而不是忽略：fleet.xml 里的 path 默认是 "/ws"，
            // 从 websocket 切到 udp 时它会被带过来 —— 静默忽略就是"配了不生效"。
            String path = uri.getPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) {
                throw new IllegalArgumentException("UDP 端点没有路径这个概念，但地址里带了 path=" + path
                        + "（改 transport 时记得把 fleet.xml 的 path 去掉）: " + uri);
            }

            final Receiver receiver = new Receiver(sink, datagramsReceived);
            Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(group)
                    .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(maxDatagramBytes))
                    .channel(NioDatagramChannel.class)
                    // 必须显式设：Netty 的 DatagramChannel 默认只收 2048 字节，超出的被静默截断。
                    .handler(new ChannelInitializer<DatagramChannel>() {
                        @Override
                        protected void initChannel(DatagramChannel ch) {
                            ch.pipeline().addLast("udp-receiver", receiver);
                        }
                    });
            Channel channel = bootstrap.bind(new InetSocketAddress(0)).sync().channel();
            connections.incrementAndGet();
            return new UdpTransport(channel, sink, new InetSocketAddress(host, port),
                    datagramsSent, datagramsReceived);
        }

        /** 已建立的连接数（= 已绑定的本地端口数）。 */
        public int connections() {
            return connections.get();
        }

        /** 工厂级累计发出的数据报数（跨全部连接）。 */
        public long datagramsSent() {
            return datagramsSent.get();
        }

        /** 工厂级累计收到的数据报数（跨全部连接）。 */
        public long datagramsReceived() {
            return datagramsReceived.get();
        }

        @Override
        public void close() {
            group.shutdownGracefully(0, 200, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    /**
     * 收报处理器：<b>一次回调 = 一个数据报</b>。
     * <p>
     * 与 {@link WebSocketTransport} 的 Handler 一样只搬字节、不拆包（拆包是
     * {@link MessageCodec.Decoder} 的事）；差别是这里的"一次"有明确边界 ——
     * 数据报本身。上层因此可以依赖"回调之间就是数据报边界"（见类注释第 2 条）。
     */
    private static final class Receiver extends SimpleChannelInboundHandler<DatagramPacket> {

        private final ByteSink sink;
        private final AtomicLong datagramsReceived;

        Receiver(ByteSink sink, AtomicLong datagramsReceived) {
            this.sink = sink;
            this.datagramsReceived = datagramsReceived;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
            ByteBuf content = packet.content();
            int length = content.readableBytes();
            if (length == 0) {
                return;
            }
            // 必须拷贝：本处理器返回后 Netty 会自动释放这块钱（引用计数归零）。
            byte[] copy = new byte[length];
            content.getBytes(content.readerIndex(), copy);
            datagramsReceived.incrementAndGet();
            sink.accept(copy, 0, length);
        }

        /**
         * 入站异常：记一条诊断日志并关掉本地 Channel。
         * <p>
         * <b>为什么这里关 Channel</b>：UDP 上最常见的入站异常是 ICMP 端口不可达
         * （{@code PortUnreachableException}）—— 那说明对端端口已经没人监听，
         * 这条"连接"继续发也只会一直超时。关掉它让 {@link #isActive()} 变 false，
         * 于是虚拟玩家走正常的重连路径（与 WebSocket 握手失败同一个处置）。
         */
        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            BenchLog.of(UdpTransport.class).warn(
                    "<UdpTransport> 入站异常，关闭本地端口 {}：{}", ctx.channel().localAddress(), cause.toString());
            ctx.close();
        }
    }
}
