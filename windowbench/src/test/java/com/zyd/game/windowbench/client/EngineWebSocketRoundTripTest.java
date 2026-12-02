package com.zyd.game.windowbench.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.message.cmd.AbstractCmdPbWithoutSeqRequest;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;
import com.zyd.game.engine.message.cmd.CmdPbWithoutSeqMessageCreator;
import com.zyd.game.engine.transport.websocket.HttpRequestHandler;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.stream.ChunkedWriteHandler;

/**
 * "自有压测端 ↔ 自有引擎"的<b>真实 WebSocket 一跳</b>回归。
 *
 * <h2>与 {@link EngineWireCompatibilityTest} 的分工</h2>
 * 那条只比字节（把帧直接传给对方的编解码器），不碰网络；这条把两边<b>真的接起来</b>：
 * 客户端是 windowbench 真实的 {@link GameServerConnection} + {@link WebSocketTransport}
 * （真握手、真分帧、真请求响应关联），服务端最后一环用 engine <b>真实的</b>
 * {@code CmdPbWithoutSeqMessageCreator} 解析请求、用真实的 {@code CmdPbResponse} 写回响应。
 * 于是"复制版能替代原版"里<b>唯一没被证明过的那一段</b>（两端跑在同一条 TCP 上）有了判据。
 *
 * <h2>服务端管线为什么是"照抄 + 换最后一环"</h2>
 * 前五环逐条照抄 engine 的 {@code WebSocketChannelInitializer.initChannel}，其中
 * {@link HttpRequestHandler} 用的是 engine 的真实实现；只有最后一环从
 * {@code WebSocketBinaryFrameHandler} 换成这里的 {@link EngineCodecHandler}。
 * 原因：原环需要 {@code GameServerEngine}（构造即读配置、起事件总线，且进程级 actor runtime
 * 一旦关闭就不可重启，会污染同 JVM 的其它用例），单测里拉不起来 —— 这与 engine 自己的
 * {@code WebSocketUpgradeRoundTripTest} 是同一处置，理由也相同。
 * 换掉的只是"谁来分发消息"，编解码仍是 engine 的真实代码。
 *
 * <h2>这条用例不能证明什么</h2>
 * 它证明的是"字节与分帧能互通"，<b>不</b>证明 engine 的会话管理、鉴权、业务 handler 也正确 ——
 * 那些需要 {@code GameServerEngine}，不在单测范围内。
 */
public class EngineWebSocketRoundTripTest {

    private static final String ACCOUNT = "bench-000001";
    private static final long SEED = 123456789L;

    /** 单次请求的等待上限（本机回环，5 秒足够；超时说明真的没回）。 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    /**
     * WebSocket 升级路径。
     * <p>
     * engine 侧这个常量是<b>包内可见</b>的（{@code HttpRequestHandler.WEB_SOCKET_URI}），
     * 跨模块读不到，所以这里写字面量 —— 这是本用例唯一一处"抄来的"常量。
     * 它是安全的：路径不一致时握手会直接失败（而不是静默通过），所以无法悄悄失效。
     */
    private static final String WS_PATH = "/ws";

    private static PbCodec codec;

    @BeforeClass
    public static void loadRealProto() {
        ProtoFixtures.assumeProtoAssetsAvailable();
        codec = PbCodec.load();
    }

    @Test
    public void windowbenchClientRoundTripsThroughEngineCodecOverRealWebSocket() throws Exception {
        EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        Channel server = null;
        GameServerConnection connection = null;
        try {
            LinkedBlockingQueue<Throwable> serverErrors = new LinkedBlockingQueue<>();
            server = startServer(boss, worker, serverErrors);
            int port = ((InetSocketAddress) server.localAddress()).getPort();

            connection = GameServerConnection.open(
                    new WebSocketTransport.Factory(new URI("ws://127.0.0.1:" + port + WS_PATH), 1));

            ProtobufMessage login = codec.newRequest(PbCodec.CMD_TEST_LOGIN);
            login.putString("account", ACCOUNT);

            MessageCodec.Frame response;
            try {
                response = connection.request(PbCodec.CMD_TEST_LOGIN, codec.encode(login), REQUEST_TIMEOUT);
            } catch (TimeoutException e) {
                // 客户端只会看到"没响应"；服务端真抛了错的话必须把它带出来，
                // 否则排查方向会被引到"cmd 写错 / 网络不通"上去
                Throwable serverSide = serverErrors.poll();
                if (serverSide != null) {
                    throw new AssertionError("服务端处理请求时抛错，客户端因此等不到响应", serverSide);
                }
                throw e;
            }

            assertEquals("响应帧的消息类型不对", MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, response.msgType());
            assertEquals("响应帧的 cmd 与请求不一致（请求响应关联错位）",
                    PbCodec.CMD_TEST_LOGIN, response.cmd());

            ProtobufMessage back = ProtobufMessage.create(codec.responseClass(PbCodec.CMD_TEST_LOGIN),
                    response.payload());
            assertEquals("服务端用 engine 编解码回的返回码，必须能按 proto 解出来",
                    PbCodec.LOGIN_RESULT_SUCCESS, back.getInt("resultConst"));
            assertEquals("服务端用 engine 编解码回的序号种子，必须能按 proto 解出来",
                    SEED, back.getLong("rqstMsgSeed"));

            assertEquals("不应有超时", 0L, connection.timeouts());
            assertEquals("不应有解不开的帧", 0L, connection.malformedFrames());
            assertEquals("不应有未答响应", 0L, connection.unansweredResponses());
            assertNull("服务端不应有异常（见 EngineCodecHandler.exceptionCaught）", serverErrors.poll());
        } finally {
            if (connection != null) {
                connection.close();
            }
            if (server != null) {
                server.close();
            }
            worker.shutdownGracefully(0, 200, TimeUnit.MILLISECONDS);
            boss.shutdownGracefully(0, 200, TimeUnit.MILLISECONDS);
        }
    }

    // ------------------------------------------------------------------
    // 服务端
    // ------------------------------------------------------------------

    private static Channel startServer(EventLoopGroup boss, EventLoopGroup worker,
                                       LinkedBlockingQueue<Throwable> errors) throws Exception {
        ServerBootstrap sb = new ServerBootstrap();
        sb.group(boss, worker)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast(new HttpServerCodec())
                                .addLast(new ChunkedWriteHandler())
                                .addLast(new HttpObjectAggregator(64 * 1024))
                                // engine 的真实实现：/ws 转发给协议处理器做升级，其它路径回一个 HTML 页
                                .addLast(new HttpRequestHandler())
                                .addLast(new WebSocketServerProtocolHandler(WS_PATH))
                                .addLast(new EngineCodecHandler(codec, errors));
                    }
                });
        // 端口 0 = 系统分配空闲端口，避免与本机其它服务抢端口
        return sb.bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
    }

    /**
     * 用 engine <b>真实</b>的编解码处理二进制帧：解析请求 → 校验 → 写回响应。
     * <p>
     * 为什么要校验请求里的 {@code account}：服务端只回固定值的话，"engine 把请求解析错了"
     * 会被掩盖（响应照样正确）。这里让解析错误直接抛出去，由用例断言失败可见。
     */
    private static final class EngineCodecHandler extends SimpleChannelInboundHandler<BinaryWebSocketFrame> {

        private final PbCodec codec;
        private final LinkedBlockingQueue<Throwable> errors;

        EngineCodecHandler(PbCodec codec, LinkedBlockingQueue<Throwable> errors) {
            this.codec = codec;
            this.errors = errors;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, BinaryWebSocketFrame frame) {
            // 帧内容是池化 direct buffer，而 engine 的 MyByteBuffer 走 array()，在 direct buffer 上会抛
            // UnsupportedOperationException。真实服务端也是先把整包拷出来再交给 createReq
            // （AbstractInboundHandler.readRangeCopied），这里照做。
            ByteBuf raw = Unpooled.wrappedBuffer(ByteBufUtil.getBytes(frame.content()));

            // 服务端口径（AbstractInboundHandler.processOneMessage）：4 字节长度 → 1 字节 msgType
            int length = raw.readInt();
            if (length != raw.readableBytes()) {
                throw new IllegalStateException("长度前缀与帧内字节数不符: length=" + length
                        + ", readable=" + raw.readableBytes());
            }
            byte msgType = raw.readByte();
            if (msgType != MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ) {
                throw new IllegalStateException("消息类型不是无序号 PB: msgType=" + msgType);
            }

            AbstractCmdPbWithoutSeqRequest request =
                    new CmdPbWithoutSeqMessageCreator(true).createReq(new MyByteBuffer(raw));

            String cmd = request.getCmd();
            String account = request.toProtobufMessage(codec.requestClass(cmd)).getString("account");
            if (!ACCOUNT.equals(account)) {
                throw new IllegalStateException("engine 解析出的 account 与压测端发送的不一致: " + account);
            }

            ProtobufMessage body = ProtobufMessage.create(codec.responseClass(cmd));
            body.putInt("resultConst", PbCodec.LOGIN_RESULT_SUCCESS);
            body.putLong("rqstMsgSeed", SEED);

            CmdPbResponse response = new CmdPbWithoutSeqMessageCreator(true).createResp();
            response.setContent(cmd, body);
            // getData 的所有权交给帧：写出后由 Netty 释放，这里不能再 release
            ctx.writeAndFlush(new BinaryWebSocketFrame(response.getData(1)));
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            // 失败路径必须可见：不记录的话客户端只会看到"连接被关闭"，
            // 排查方向会被引到客户端与网络上去
            errors.add(cause);
            ctx.close();
        }
    }
}
