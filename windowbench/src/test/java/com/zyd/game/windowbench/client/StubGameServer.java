package com.zyd.game.windowbench.client;

import com.zyd.game.protobuf.support.ProtobufMessage;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

/**
 * 本地"替身游戏服"：真的 WebSocket 服务端 + 真的协议帧 + 真的 Protobuf，只是业务逻辑由测试指定。
 * <p>
 * 为什么要造一个真的服务端（而不是继续用 {@link LoopbackTransport}）：
 * 回环载体验证的是"上层状态机对不对"，验证不了"<b>字节在最前面那一层有没有被 WS 改掉</b>" ——
 * 而 WS 恰恰是最容易出问题的一层（帧边界、二进制 vs 文本、握手失败、粘包合并）。
 * 所以这里把整条链路（Netty WS → 长度前缀 → msgType → cmd → Protobuf）在本地完整走一遍，
 * 真实服务器上剩下的就只有"业务逻辑是否与生产一致"这一件事了。
 *
 * <h2>它也是个演练场</h2>
 * 压测脚本可以先用它跑通、确认脚本编排没问题，再指向真实游戏服。这样"脚本写错了"和
 * "服务器扛不住"这两个完全不同的问题不会混在一起。
 */
public final class StubGameServer implements AutoCloseable {

    /**
     * 一条请求的上下文：<b>这条请求是谁发的</b>。
     *
     * <h2>为什么需要它</h2>
     * 老的应答签名只有 {@code (cmd, request)} —— 对"所有玩家一视同仁"的替身够用，
     * 但多玩家交互（A 发布 → B 取用）必须区分"这是 A 还是 B"：A 的操作要记到 A 名下、
     * B 的操作要记到 B 名下。不区分的话，两个玩家的请求会互相串，
     * 而那种替身会"看起来通过"却验证不了任何东西。
     *
     * @param cmd     命令号
     * @param request 请求消息
     * @param userId  这个连接对应的用户 id（登录时按账号分配；登录之前是 0）
     */
    public record RequestContext(String cmd, ProtobufMessage request, long userId) {
    }

    /**
     * 带上下文的应答逻辑。
     * <p>
     * 与 {@link BiFunction} 版本并存而不是替换它：绝大多数替身不需要知道"谁发的"，
     * 强制它们都写一遍 {@code ctx.request()} 只会增加噪声。
     */
    @FunctionalInterface
    public interface Responder {
        ProtobufMessage respond(RequestContext ctx);
    }

    /**
     * 默认路径：与生产一致（gameclient 连的就是 {@code /ws}）。
     */
    public static final String DEFAULT_PATH = "/ws";

    private final EventLoopGroup bossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private final EventLoopGroup workerGroup = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    private final Channel serverChannel;
    private final PbCodec codec;
    private final Map<String, AtomicLong> receivedByCmd = new ConcurrentHashMap<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicLong bytesReceived = new AtomicLong();
    /** 当前活着的连接通道：服务端主动推送要用。 */
    private final java.util.Set<Channel> liveChannels = ConcurrentHashMap.newKeySet();
    private volatile BiFunction<String, ProtobufMessage, ProtobufMessage> responder;
    /** 带上下文的应答逻辑；设了它就优先于 {@link #responder}。 */
    private volatile Responder contextualResponder;
    /**
     * 账号 → userId 的稳定映射：多玩家交互的替身靠它区分"A 还是 B"。
     * <p>
     * 按<b>账号</b>而不是按连接分配：重连后同一个账号必须还是同一个 userId，
     * 否则"重新登录的玩家"在替身里会变成另一个人，配对归属就乱了。
     */
    private final Map<String, Long> userIdByAccount = new ConcurrentHashMap<>();
    private final AtomicLong nextUserId = new AtomicLong(17_000_000L);

    /**
     * @param codec   用来解析请求、编码响应（与压测端同一套，所以协议一致性由它保证）
     * @param port    监听端口；0 表示由系统分配
     * @param path    WS 路径
     * @param responder 收到 (cmd, 请求消息) 时的应答逻辑；返回 null 表示"故意不回"
     *                  （用来验证压测端的超时/重连行为）
     */
    public StubGameServer(PbCodec codec, int port, String path,
                          BiFunction<String, ProtobufMessage, ProtobufMessage> responder) throws Exception {
        this.codec = codec;
        this.responder = responder;
        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 128)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast("http", new HttpServerCodec())
                                .addLast("aggregator", new HttpObjectAggregator(65536))
                                .addLast("ws", new WebSocketServerProtocolHandler(path,
                                        WebSocketTransport.DEFAULT_MAX_FRAME_BYTES))
                                .addLast("bench", new ServerHandler());
                    }
                });
        serverChannel = bootstrap.bind(new InetSocketAddress("127.0.0.1", port)).sync().channel();
    }

    /**
     * 建一个替身服务器，默认应答"登录成功"。
     */
    public static StubGameServer loginOk(PbCodec codec) throws Exception {
        return new StubGameServer(codec, 0, DEFAULT_PATH, (cmd, request) -> {
            if (!PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return null;
            }
            return loginResponse(codec, cmd, request);
        });
    }

    /**
     * 建一个"登录成功 + 指定命令一律回成功"的替身服务器。
     * <p>
     * 只是通用替身：不解释任何业务字段，适合验证脚本计数、重试、指标与报告。
     * 有状态的多玩家交互请用构造函数传入自定义 {@link Responder}。
     *
     * @param acceptedCmds 登录之后要回 {@code resultConst=1} 的业务命令
     */
    public static StubGameServer okForCommands(PbCodec codec, String... acceptedCmds) throws Exception {
        java.util.Set<String> accepted = java.util.Set.of(acceptedCmds);
        return new StubGameServer(codec, 0, DEFAULT_PATH, (cmd, request) -> {
            if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return loginResponse(codec, cmd, request);
            }
            if (!accepted.contains(cmd)) {
                return null;
            }
            ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
            response.putInt("resultConst", 1);
            return response;
        });
    }

    /**
     * 构造一条"登录成功"响应。
     * <p>
     * 公开给用例复用（{@link #setResponder} 是整体替换，用例想在自己造的应答里
     * 保留登录成功，就只能自己拼一份）。
     */
    public static ProtobufMessage loginResponse(PbCodec codec, String cmd, ProtobufMessage request) {
        return loginResponse(codec, cmd, request, 100001L);
    }

    /**
     * 构造一条"登录成功"响应，并指定这个连接的用户 id。
     * <p>
     * 多玩家交互的替身必须给不同玩家<b>不同的 userId</b>：服务端就是按 userId 区分"A 还是 B"的。
     * 都回同一个 id 的替身会让"A 的操作"和"B 的操作"落成同一个人，
     * 于是那种替身能跑通却验证不了任何东西。
     *
     * @param userId 本连接的用户 id（由 {@link #userIdOf} 按账号分配，重连后不变）
     */
    public static ProtobufMessage loginResponse(PbCodec codec, String cmd, ProtobufMessage request,
                                                long userId) {
        ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
        response.putInt("resultConst", PbCodec.LOGIN_RESULT_SUCCESS);
        response.putLong("rqstMsgSeed", 42L);
        response.putLong("userId", userId);
        response.putInt("zoneId", request.getInt("zoneId"));
        response.putString("zoneName", "stub-zone");
        return response;
    }

    public int port() {
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    public String uri() {
        return "ws://127.0.0.1:" + port() + DEFAULT_PATH;
    }

    /**
     * 替换应答逻辑（用例运行中途改行为，例如"先正常回、之后开始不回"）。
     */
    public void setResponder(BiFunction<String, ProtobufMessage, ProtobufMessage> responder) {
        this.responder = responder;
        this.contextualResponder = null;
    }

    /**
     * 替换应答逻辑，并让应答能看到"这条请求是谁发的"（多玩家交互的替身需要）。
     * <p>
     * 两个 setter 是互斥的：后设置的那个生效。让它们同时生效（先试带上下文的、
     * 不认再回退）会让"用例想整体替换行为"变成一件不确定的事。
     */
    public void setResponder(Responder responder) {
        this.contextualResponder = responder;
        this.responder = null;
    }

    /** 本替身已分配的账号 → userId 映射（多玩家交互的用例断言"确实是两个不同的人"）。 */
    public Map<String, Long> userIdByAccount() {
        return Map.copyOf(userIdByAccount);
    }

    /** 账号对应的 userId；第一次见到就分配一个（重连后同一个账号拿到同一个）。 */
    private long userIdOf(String account) {
        return userIdByAccount.computeIfAbsent(account, ignored -> nextUserId.incrementAndGet());
    }

    public long received(String cmd) {
        AtomicLong counter = receivedByCmd.get(cmd);
        return counter == null ? 0L : counter.get();
    }

    public int connections() {
        return connections.get();
    }

    public long bytesReceived() {
        return bytesReceived.get();
    }

    /**
     * 向所有活着的连接主动推一条消息（没有对应的在途请求）。
     * <p>
     * 生产服务端大量使用主动推送（其他玩家状态、活动通知、踢下线）。压测端必须能收下并
     * 交给处理者，否则"服务器发了而客户端没处理"会被误判成服务端卡住。
     */
    public void push(String cmd, ProtobufMessage payload) {
        byte[] wire = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, cmd, codec.encode(payload));
        for (Channel channel : liveChannels) {
            channel.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(wire.clone())));
        }
    }

    /**
     * 强制断开所有连接（模拟服务端重启 / 踢人），用于验证压测端的重连逻辑。
     */
    public void disconnectAll() {
        for (Channel channel : liveChannels) {
            channel.close();
        }
    }

    @Override
    public void close() {
        serverChannel.close().syncUninterruptibly();
        bossGroup.shutdownGracefully(0, 200, java.util.concurrent.TimeUnit.MILLISECONDS).syncUninterruptibly();
        workerGroup.shutdownGracefully(0, 200, java.util.concurrent.TimeUnit.MILLISECONDS).syncUninterruptibly();
    }

    /**
     * 每个连接一个处理器实例，因此解码器可以是<b>连接私有</b>的状态机 —— 这正对应生产服务端的做法。
     */
    private final class ServerHandler extends SimpleChannelInboundHandler<WebSocketFrame> {

        private final MessageCodec.Decoder decoder = new MessageCodec.Decoder();
        /**
         * 这条连接对应的 userId；登录时按账号分配。
         * <p>
         * 是<b>连接私有</b>的状态（每个连接一个 handler 实例），所以不需要加锁：
         * 一个连接的读事件只会在它自己的 event loop 线程上跑。
         */
        private long userId;

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            connections.incrementAndGet();
            liveChannels.add(ctx.channel());
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            liveChannels.remove(ctx.channel());
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) {
            if (!(frame instanceof BinaryWebSocketFrame)) {
                return;
            }
            ByteBuf content = ((BinaryWebSocketFrame) frame).content();
            byte[] bytes = new byte[content.readableBytes()];
            content.readBytes(bytes);
            bytesReceived.addAndGet(bytes.length);

            decoder.append(bytes, 0, bytes.length);
            while (true) {
                MessageCodec.Frame request = decoder.next();
                if (request == null) {
                    return;
                }
                receivedByCmd.computeIfAbsent(request.cmd(), key -> new AtomicLong()).incrementAndGet();
                respond(ctx, request);
            }
        }

        private void respond(ChannelHandlerContext ctx, MessageCodec.Frame request) {
            ProtobufMessage requestMsg;
            try {
                requestMsg = codec.decodeRequest(request.cmd(), request.payload());
            } catch (RuntimeException e) {
                // 服务端真实行为：解析不了就丢弃，不回任何东西。压测端会表现为超时。
                return;
            }
            // 登录是"这条连接是谁"的唯一来源：之后所有请求都靠它归属到某个用户。
            // 放在这里而不是让每个替身自己解析账号：账号字段只出现在登录请求里，
            // 而业务请求不带账号 —— 替身如果自己解析，就必须自己维护连接状态。
            if (userId == 0 && PbCodec.CMD_TEST_LOGIN.equals(request.cmd())) {
                userId = userIdOf(requestMsg.getString("account"));
            }
            ProtobufMessage responseMsg = respondWith(request.cmd(), requestMsg);
            if (responseMsg == null) {
                return;
            }
            byte[] payload = codec.encode(responseMsg);
            byte[] wire = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, request.cmd(), payload);
            ctx.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(wire)));
        }

        private ProtobufMessage respondWith(String cmd, ProtobufMessage requestMsg) {
            Responder contextual = contextualResponder;
            if (contextual != null) {
                return contextual.respond(new RequestContext(cmd, requestMsg, userId));
            }
            return responder.apply(cmd, requestMsg);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }
}
