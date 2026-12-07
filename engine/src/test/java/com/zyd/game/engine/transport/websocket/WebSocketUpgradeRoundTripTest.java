package com.zyd.game.engine.transport.websocket;

import com.zyd.game.engine.api.constants.ConfigConst;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.EmptyHttpHeaders;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.stream.ChunkedWriteHandler;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/**
 * WebSocket 升级路径的"真实握手 + 二进制帧往返"回归用例（Netty 升级的安全网）。
 * <h2>保真度</h2>
 * 服务端 Pipeline <b>逐条照抄</b> {@code WebSocketChannelInitializer.initChannel}：
 * {@code HttpServerCodec → ChunkedWriteHandler → HttpObjectAggregator(64*1024) →
 * HttpRequestHandler → WebSocketServerProtocolHandler(uri) → 二进制帧处理器}。
 * 其中 {@link HttpRequestHandler} 用的是 <b>engine 的真实实现</b>
 * （它把 {@code /ws} 的请求 {@code fireChannelRead} 给协议处理器做升级），
 * 只有最后一环换成回显处理器（原来那环需要 {@code GameServerEngine}）。
 * 客户端侧照抄 engine 的 WebSocket 客户端写法：同一套 handshaker 参数、
 * 同一种 {@code CompositeByteBuf} 组帧。
 * <h2>为什么需要它</h2>
 * Netty 升级的风险几乎全在<b>行为</b>上（握手协商、HTTP 聚合与升级的衔接、帧的引用计数），
 * 编译与单元用例都碰不到。这条用例把"握手能成、二进制帧能原样往返"固定。
 */
public class WebSocketUpgradeRoundTripTest {

	private static final long WAIT_MS = 5000;

	@Test
	public void handshakeSucceedsAndBinaryFrameRoundTrips() throws Exception {
		assertRoundTrip(HttpRequestHandler.WEB_SOCKET_URI);
	}

	/**
	 * 升级路径带 query string 时也必须能握手成功（P0-2）。
	 * <p>
	 * 客户端常见写法是 {@code ws://host/ws?token=abc}；改造前 {@code HttpRequestHandler} 用整串
	 * {@code equals} 比较，于是这类请求被当成普通 HTTP（连接被回一个页面/404），
	 * 而服务端日志里看不出是 query string 造成的。这条用例让「接受 query string」变成可断言的。
	 */
	@Test
	public void handshakeSucceedsWhenPathCarriesQueryString() throws Exception {
		assertRoundTrip(HttpRequestHandler.WEB_SOCKET_URI + "?token=abc&ts=1");
	}

	private void assertRoundTrip(String websocketPath) throws Exception {
		EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
		EventLoopGroup worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
		EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
		Channel server = null;
		ClientHandler clientHandler = null;
		try {
			LinkedBlockingQueue<byte[]> serverReceived = new LinkedBlockingQueue<byte[]>();
			server = startServer(boss, worker, serverReceived);

			int port = ((InetSocketAddress) server.localAddress()).getPort();
			LinkedBlockingQueue<byte[]> clientReceived = new LinkedBlockingQueue<byte[]>();
			clientHandler = startClient(clientGroup, port, clientReceived, websocketPath);
			// 握手失败会在这里抛出，用例直接失败 —— 这正是升级最可能出问题的一步
			clientHandler.handshakeFuture().sync();
			assertTrue("握手未完成", clientHandler.handshakeFuture().isSuccess());

			byte[] payload = "ws-binary-frame".getBytes(StandardCharsets.UTF_8);
			ByteBuf outbound = frame(payload);
			// engine 的约定：长度前缀是<b>帧内容的一部分</b>（见 SimpleWebSocketClient.innerWrapWrite），
			// 所以对端看到的应当是 [4 字节长度][数据]，而不是裸数据。
			byte[] expectedContent = bytes(outbound.duplicate());
			clientHandler.channel().writeAndFlush(new BinaryWebSocketFrame(outbound)).sync();

			byte[] atServer = serverReceived.poll(WAIT_MS, TimeUnit.MILLISECONDS);
			assertNotNull("服务端没有收到二进制帧", atServer);
			assertArrayEquals("帧内容在客户端→服务端方向被改变（长度前缀 + 数据应原样到达）", expectedContent, atServer);

			byte[] atClient = clientReceived.poll(WAIT_MS, TimeUnit.MILLISECONDS);
			assertNotNull("客户端没有收到回显帧", atClient);
			assertArrayEquals("帧内容在往返后被改变", expectedContent, atClient);
			assertTrue("回显不应产生额外帧", clientReceived.isEmpty());
		} finally {
			if (clientHandler != null && clientHandler.channel() != null) {
				clientHandler.channel().close();
			}
			if (server != null) {
				server.close();
			}
			clientGroup.shutdownGracefully(0, 200, TimeUnit.MILLISECONDS);
			worker.shutdownGracefully(0, 200, TimeUnit.MILLISECONDS);
			boss.shutdownGracefully(0, 200, TimeUnit.MILLISECONDS);
		}
	}

	// ------------------------------------------------------------------
	// 辅助
	// ------------------------------------------------------------------

	/** 按 engine 的约定组帧：4 字节长度前缀 + 数据，整体放进 CompositeByteBuf */
	private static ByteBuf frame(byte[] payload) {
		ByteBuf header = PooledByteBufAllocator.DEFAULT.directBuffer(ConfigConst.MESSAGE_BYTE_NUM_SIZE);
		header.writeInt(payload.length);
		return new CompositeByteBuf(PooledByteBufAllocator.DEFAULT, true, 2, header, Unpooled.wrappedBuffer(payload));
	}

	private static byte[] bytes(ByteBuf buf) {
		byte[] out = new byte[buf.readableBytes()];
		buf.getBytes(buf.readerIndex(), out);
		return out;
	}

	private Channel startServer(EventLoopGroup boss, EventLoopGroup worker, LinkedBlockingQueue<byte[]> received) throws Exception {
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
								// engine 的真实实现：/ws 转发给协议处理器，其它路径回一个 HTML 页
								.addLast(new HttpRequestHandler())
								// 与生产管线一致（WebSocketChannelInitializer）：允许升级路径带 query string。
								.addLast(new WebSocketServerProtocolHandler(WebSocketServerProtocolConfig.newBuilder()
										.websocketPath(HttpRequestHandler.WEB_SOCKET_URI)
										.checkStartsWith(true)
										.build()))
								.addLast(new SimpleChannelInboundHandler<BinaryWebSocketFrame>() {
									@Override
									protected void channelRead0(ChannelHandlerContext ctx, BinaryWebSocketFrame frame) {
										received.add(bytes(frame.content()));
										ctx.writeAndFlush(new BinaryWebSocketFrame(frame.content().retainedDuplicate()));
									}
								});
					}
				});
		// 端口 0 = 系统分配空闲端口，避免与本机其它服务抢端口
		return sb.bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
	}

	private ClientHandler startClient(EventLoopGroup group, int port, LinkedBlockingQueue<byte[]> received,
			String websocketPath) throws Exception {
		URI uri = new URI("ws://127.0.0.1:" + port + websocketPath);
		// 与 engine 的 WebSocket 客户端同一套握手参数
		WebSocketClientHandshaker handshaker = WebSocketClientHandshakerFactory.newHandshaker(
				uri, WebSocketVersion.V13, null, false, EmptyHttpHeaders.INSTANCE, 1280000);
		final ClientHandler handler = new ClientHandler(handshaker, received);

		Bootstrap b = new Bootstrap();
		b.group(group)
				.channel(NioSocketChannel.class)
				.handler(new ChannelInitializer<SocketChannel>() {
					@Override
					protected void initChannel(SocketChannel ch) {
						ch.pipeline()
								.addLast(new HttpClientCodec())
								.addLast(new HttpObjectAggregator(65536))
								.addLast(handler);
					}
				});
		b.connect("127.0.0.1", port).sync();
		return handler;
	}

	/** WebSocket 客户端：完成握手，然后把收到的二进制帧原样投进队列 */
	private static final class ClientHandler extends SimpleChannelInboundHandler<Object> {
		private final WebSocketClientHandshaker handshaker;
		private final LinkedBlockingQueue<byte[]> received;
		private ChannelPromise handshakeFuture;
		private Channel channel;

		ClientHandler(WebSocketClientHandshaker handshaker, LinkedBlockingQueue<byte[]> received) {
			this.handshaker = handshaker;
			this.received = received;
		}

		@Override
		public void handlerAdded(ChannelHandlerContext ctx) {
			handshakeFuture = ctx.newPromise();
		}

		@Override
		public void channelActive(ChannelHandlerContext ctx) {
			channel = ctx.channel();
			handshaker.handshake(channel);
		}

		@Override
		protected void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception {
			if (!handshaker.isHandshakeComplete()) {
				handshaker.finishHandshake(ctx.channel(), (FullHttpResponse) msg);
				handshakeFuture.setSuccess();
				return;
			}
			if (msg instanceof BinaryWebSocketFrame) {
				received.add(bytes(((BinaryWebSocketFrame) msg).content()));
			}
		}

		@Override
		public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
			if (handshakeFuture != null && !handshakeFuture.isDone()) {
				handshakeFuture.setFailure(cause);
			}
			ctx.close();
		}

		ChannelFuture handshakeFuture() {
			return handshakeFuture;
		}

		Channel channel() {
			return channel;
		}
	}
}
