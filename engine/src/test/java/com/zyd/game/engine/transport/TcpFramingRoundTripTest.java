package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.net.InetSocketAddress;
import java.net.URL;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import com.zyd.game.engine.api.constants.ConfigConst;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;

/**
 * Netty 升级的"真实网络往返"回归用例。
 * <h2>为什么需要它</h2>
 * 编译通过 + 单元用例全绿<b>不足以</b>证明 Netty 升级安全：前者只能证明"用到的 API 没被删"，
 * 后者根本不碰网络栈。而升级真正会踩的是<b>行为</b>变化（缓冲区累积、粘包/断包、
 * 复合缓冲区的引用计数、原生库是否还在）。所以这里做一次真实的 TCP 往返。
 * <h2>覆盖范围（不要高估）</h2>
 * <ul>
 *   <li><b>覆盖</b>：engine 的<b>分帧约定</b>在 4.1.139 下仍成立 —— 4 字节长度前缀
 *       （{@link ConfigConst#MESSAGE_BYTE_NUM_SIZE}）、粘包（一次写多个包）、
 *       断包（一个包分多次写）；以及 engine 客户端用的
 *       {@code new CompositeByteBuf(alloc, true, 2, header, data)} 写法仍能正确写出。</li>
 *   <li><b>不覆盖</b>：engine 自己的 {@code AbstractInboundHandler} / {@code TcpInboundHandler}
 *       业务逻辑。它们需要 {@code GameServerEngine}（构造它就会读配置、起事件总线），
 *       在单测里拉起整套引擎不可行（进程级 actor runtime 一旦关闭就不可重启，
 *       会污染同 JVM 的其它用例）。所以这里按 engine 的<b>约定</b>复刻了分帧，
 *       验证的是"Netty 在新版本下是否还支持这套用法"。</li>
 * </ul>
 */
public class TcpFramingRoundTripTest {

	/** 单次等待上限：真实网络往返，给足余量但不至于挂死 */
	private static final long WAIT_MS = 5000;

	/**
	 * 粘包：两个包在<b>一次</b>写里发出，服务端必须解出两个包并各自回显。
	 */
	@Test
	public void coalescedPacketsAreSplitIntoTwoMessages() throws Exception {
		EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
		EventLoopGroup worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
		EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
		try {
			LinkedBlockingQueue<byte[]> received = new LinkedBlockingQueue<byte[]>();
			Channel server = startServer(boss, worker, received);
			Channel client = startClient(clientGroup, server);

			byte[] a = payload("coalesced-A");
			byte[] b = payload("coalesced-B");
			// 一次写：两帧首尾相接
			client.writeAndFlush(frame(a, b)).sync();

			byte[] got1 = received.poll(WAIT_MS, TimeUnit.MILLISECONDS);
			byte[] got2 = received.poll(WAIT_MS, TimeUnit.MILLISECONDS);
			assertNotNull("粘包场景：第一个包没有收到", got1);
			assertNotNull("粘包场景：第二个包没有收到（粘包没有被正确切开）", got2);
			assertEquals("coalesced-A", new String(got1, java.nio.charset.StandardCharsets.UTF_8));
			assertEquals("coalesced-B", new String(got2, java.nio.charset.StandardCharsets.UTF_8));

			client.close().sync();
		} finally {
			shutdown(clientGroup, worker, boss);
		}
	}

	/**
	 * 断包：一个包被拆成"半个长度头 + 剩余部分"两次写，服务端必须等到收全才解出<b>一个</b>包。
	 */
	@Test
	public void fragmentedPacketIsReassembled() throws Exception {
		EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
		EventLoopGroup worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
		EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
		try {
			LinkedBlockingQueue<byte[]> received = new LinkedBlockingQueue<byte[]>();
			Channel server = startServer(boss, worker, received);
			Channel client = startClient(clientGroup, server);

			byte[] p = payload("fragmented");
			ByteBuf whole = Unpooled.buffer();
			whole.writeInt(p.length);
			whole.writeBytes(p);
			byte[] bytes = new byte[whole.readableBytes()];
			whole.readBytes(bytes);
			whole.release();

			// 三段写，故意覆盖两种"半包"：
			//   1) 前 3 字节 —— 连 4 字节长度头都没收全；
			//   2) 再 3 字节 —— 长度头收全了（能解析出 15），但数据只到了 2 字节，
			//      解码器必须"记住已读的长度头、等剩余数据"，不能把半包当完整包；
			//   3) 剩余部分 —— 此时才应解出唯一的一个包。
			client.writeAndFlush(Unpooled.wrappedBuffer(bytes, 0, 3)).sync();
			Thread.sleep(40);
			client.writeAndFlush(Unpooled.wrappedBuffer(bytes, 3, 3)).sync();
			Thread.sleep(40);
			client.writeAndFlush(Unpooled.wrappedBuffer(bytes, 6, bytes.length - 6)).sync();

			byte[] got = received.poll(WAIT_MS, TimeUnit.MILLISECONDS);
			assertNotNull("断包场景：重装后的包没有收到", got);
			assertEquals("fragmented", new String(got, java.nio.charset.StandardCharsets.UTF_8));
			assertTrue("断包场景：不该出现第二个包（半包被误当成完整包）", received.isEmpty());

			client.close().sync();
		} finally {
			shutdown(clientGroup, worker, boss);
		}
	}

	/**
	 * epoll 依赖完整性：类与<b>原生库</b>都必须在 classpath 上。
	 * <p>
	 * 这条守的是升级中最阴的一类回归：{@code netty-all} 从 4.1.70 起变成空壳，
	 * 换成显式模块后若漏掉 {@code netty-transport-native-epoll} 的
	 * {@code linux-x86_64} classifier，编译照样通过、用例照样全绿，
	 * 但 {@code Epoll.isAvailable()} 会静默返回 false，生产上悄悄退回 NIO ——
	 * 表现是"功能都对、吞吐与连接数变差"，不报错、不告警。
	 */
	@Test
	public void epollNativeLibraryIsOnClasspath() {
		ClassLoader cl = TcpFramingRoundTripTest.class.getClassLoader();

		// AbstractTransportEngine 直接 import EpollEventLoopGroup，缺了连编译都过不了；这里守的是原生库
		assertNotNull("io.netty.channel.epoll.Epoll 不在 classpath", cl.getResource("io/netty/channel/epoll/Epoll.class"));

		URL so = cl.getResource("META-INF/native/libnetty_transport_native_epoll_x86_64.so");
		assertNotNull("epoll 原生库不在 classpath：生产会静默退回 NIO（不报错，只是吞吐/连接数下降）。"
				+ "检查 engine/pom.xml 是否漏了 netty-transport-native-epoll 的 linux-x86_64 classifier。", so);

		// 不抛异常即可；在 Windows 上 isAvailable() 本来就是 false（走 NIO 兜底），这是设计内的行为
		io.netty.channel.epoll.Epoll.isAvailable();
	}

	// ------------------------------------------------------------------
	// 辅助
	// ------------------------------------------------------------------

	private static byte[] payload(String s) {
		return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
	}

	/** 把多个"长度前缀 + 数据"拼成一个 ByteBuf，用于制造粘包 */
	private static ByteBuf frame(byte[]... payloads) {
		ByteBuf buf = Unpooled.buffer();
		for (byte[] p : payloads) {
			buf.writeInt(p.length);
			buf.writeBytes(p);
		}
		return buf;
	}

	private Channel startServer(EventLoopGroup boss, EventLoopGroup worker, LinkedBlockingQueue<byte[]> received) throws Exception {
		ServerBootstrap sb = new ServerBootstrap();
		sb.group(boss, worker)
				.channel(NioServerSocketChannel.class)
				.childHandler(new ChannelInitializer<SocketChannel>() {
					@Override
					protected void initChannel(SocketChannel ch) {
						ch.pipeline()
								// 与 AbstractInboundHandler 同构：按 4 字节长度前缀切包，半包等收全
								.addLast(new ByteToMessageDecoder() {
									@Override
									protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
										while (in.readableBytes() >= ConfigConst.MESSAGE_BYTE_NUM_SIZE) {
											in.markReaderIndex();
											int len = in.readInt();
											if (in.readableBytes() < len) {
												in.resetReaderIndex();
												return;
											}
											out.add(in.readRetainedSlice(len));
										}
									}
								})
								.addLast(new ChannelInboundHandlerAdapter() {
									@Override
									public void channelRead(ChannelHandlerContext ctx, Object msg) {
										ByteBuf data = (ByteBuf) msg;
										try {
											byte[] copy = new byte[data.readableBytes()];
											data.getBytes(data.readerIndex(), copy);
											received.add(copy);
											// 用与 engine 客户端相同的 CompositeByteBuf 写法回显
											ByteBuf header = ctx.alloc().directBuffer(ConfigConst.MESSAGE_BYTE_NUM_SIZE);
											header.writeInt(copy.length);
											ctx.writeAndFlush(new CompositeByteBuf(ctx.alloc(), true, 2, header,
													Unpooled.wrappedBuffer(copy)));
										} finally {
											data.release();
										}
									}
								});
					}
				});
		// 端口 0 = 由系统分配空闲端口，避免与其它用例/本机服务抢端口
		return sb.bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
	}

	private Channel startClient(EventLoopGroup group, Channel server) throws Exception {
		int port = ((InetSocketAddress) server.localAddress()).getPort();
		Bootstrap b = new Bootstrap();
		b.group(group)
				.channel(NioSocketChannel.class)
				.handler(new ChannelInitializer<SocketChannel>() {
					@Override
					protected void initChannel(SocketChannel ch) {
						// 客户端只发不收，收的部分由服务端断言
					}
				});
		return b.connect("127.0.0.1", port).sync().channel();
	}

	private static void shutdown(EventLoopGroup... groups) {
		for (EventLoopGroup g : groups) {
			g.shutdownGracefully(0, 200, TimeUnit.MILLISECONDS);
		}
	}
}
