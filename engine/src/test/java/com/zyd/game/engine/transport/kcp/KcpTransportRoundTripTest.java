package com.zyd.game.engine.transport.kcp;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.udp.UdpClaimProtocol;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;

/**
 * <b>端到端</b>：真实的 {@link DatagramSocket} 客户端 ↔ {@link KcpNettyEngine}，用真实数据报跑通
 * 可靠有序往返、会话键、认领与“一条消息 = 一条帧”的约定。
 *
 * <h2>为什么必须有这一条</h2>
 * {@code KcpTest} 只证明“算法在模拟链路上正确”；它<b>不碰</b> EventLoop 投递、会话表、
 * 认领、DatagramChannel 的接收缓冲。而 KCP 集成里真正会错的全是“只有跑起来才看得见”的东西：
 * 发送任务投递到了错误的线程（KCP 状态并发）、会话键少了 conv（重连串线）、
 * 接收缓冲小于 MTU（大分段被截断）、认领帧被当成业务帧（落到处理器表抛异常）。
 *
 * <p>
 * <b>覆盖范围（不要高估）</b>：
 * <ul>
 * <li><b>覆盖</b>：心跳往返；未认领 → 业务消息被丢；认领成功 → 业务通；
 * 一条 3005 字节的帧（3 个 KCP 分段）不被截断；同一对端地址上两个 conv = 两个独立会话；
 * 引擎回滚后端口不再响应。</li>
 * <li><b>不覆盖</b>：真实丢包（回环不丢包；丢包/乱序/重传由 {@code KcpTest} 的模拟链路覆盖）、
 * 空闲踢人与未认领会话回收超时（需要单独配一份引擎，与 UDP 的
 * {@code UdpUnclaimedSessionReclaimTest} 同一处置）、死链（要 20 次重传，时间不可控）。</li>
 * </ul>
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；每个用例各自起一个引擎（{@code @Before}）并在
 * {@code @After} 里回滚；端口用 {@code 0}。客户端是阻塞式 {@link DatagramSocket}，
 * 每次等待都有 {@code SO_TIMEOUT} 上限。
 */
public class KcpTransportRoundTripTest {

    private static final byte PING_PONG = EMessageHandler.PING_PONG.type;

    /** 认领应答的结果码（线上契约，独立写死，不调实现里的映射）。 */
    private static final int ACK_OK = 0;

    private static final int WAIT_MS = 5000;

    /** 大消息的消息体长度：> Netty DatagramChannel 的默认接收上限 2048。 */
    private static final int LARGE_BODY_BYTES = 3000;

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;
    private TransportManager transportManager;
    private int kcpPort;

    @Before
    public void startKcpEngine() throws Throwable {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-kcp-base");
        Path workspaceDir = Files.createTempDirectory("engine-kcp-workspace");
        Path protoDir = Files.createTempDirectory("engine-kcp-proto");
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                // 4096：一条消息的上限 = 4 + 4096，装得下 3005 字节的大帧
                "tcpInByteNumLimit: 4096",
                ""), StandardCharsets.UTF_8);
        // 不写 kcp 块：走默认参数（mtu=1400 / interval=10 / fastResend=2 / nc=1）。
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                "    port: 0",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        engine = new GameServerEngine();
        engine.getConfig().execute();
        engine.getMessageHandlerFactory().execute();
        transportManager = engine.getTransportManager();
        transportManager.execute();
        kcpPort = transportManager.getTransportEngines().get(0).getBoundPort();
        assertTrue("KCP 引擎必须绑到 OS 分配的端口，实际=" + kcpPort, kcpPort > 0);
    }

    @After
    public void stopKcpEngine() {
        try {
            if (transportManager != null) {
                transportManager.rollback();
            }
            if (engine != null && engine.getMessageHandlerFactory() != null) {
                engine.getMessageHandlerFactory().rollback();
            }
        } finally {
            restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
            restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
            restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, originalProtoDescPath);
            restore(SystemPropertyKeys.PROTO_MAPPING_PATH, originalProtoMappingPath);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    // ------------------------------------------------------------------ 用例

    /** 认领之后，心跳必须能可靠往返。 */
    @Test
    public void pingPongRoundTripOverKcp() throws Exception {
        Peer peer = new Peer();
        try {
            int conv = 0x1111;
            peer.connect(conv);
            claim(peer, conv);
            peer.send(conv, pingFrame());
            assertEquals("KCP 上必须真的能往返心跳", PING_PONG, typeOf(peer.receive(conv)));
            assertEquals("一个 (对端, conv) = 一个会话", 1, transportManager.getRegisteredSessionCount());
        } finally {
            peer.close();
        }
    }

    /**
     * 未认领的会话：业务消息被<b>丢弃</b>（不回应答、不关会话）；认领之后同一条会话立刻可用。
     * <p>
     * 判据与裸 UDP 一致：认领是唯一入口，忘了认领的表现必须是“什么都不通”，
     * 而不是“心跳正常、业务全被丢”。
     */
    @Test
    public void unclaimedBusinessMessageIsDroppedAndClaimMakesTheSessionUsable() throws Exception {
        Peer peer = new Peer();
        try {
            int conv = 0x2222;
            peer.connect(conv);
            peer.send(conv, pingFrame());
            KcpSessionImpl session = awaitSession(peer.peer(), conv);
            assertFalse("KCP 会话天生不是已验证的 —— 认领才置位", session.isValidated());

            peer.send(conv, pingFrame());
            assertFalse("未认领的会话不能收到业务响应", peer.tryReceive(conv, 500));

            claimWithFreshTicket(peer, conv, session);
            peer.send(conv, pingFrame());
            assertEquals("认领之后同一条会话必须立刻可用", PING_PONG, typeOf(peer.receive(conv)));
        } finally {
            peer.close();
        }
    }

    /**
     * 3005 字节的帧（3 个 KCP 分段）必须被完整接收并正常回包。
     * <p>
     * 这条 1:1 守住 {@code NettyDatagramTransportEngine} 的
     * {@code FixedRecvByteBufAllocator}：KCP 引擎按 {@code kcp.mtu} 设接收上限，
     * 设小了分段会被内核静默截断 → 表现为“偶发重传 / 永远收不齐一条消息”。
     */
    @Test
    public void frameLargerThan2048BytesIsDeliveredIntact() throws Exception {
        Peer peer = new Peer();
        try {
            int conv = 0x3333;
            peer.connect(conv);
            claim(peer, conv);

            byte[] frame = new byte[4 + 1 + LARGE_BODY_BYTES];
            writeIntBigEndian(frame, 0, 1 + LARGE_BODY_BYTES);
            frame[4] = PING_PONG;
            Arrays.fill(frame, 5, frame.length, (byte) 0x5A);
            assertTrue("前提：这条帧必须大于 2048", frame.length > 2048);

            peer.send(conv, frame);
            assertEquals("超过 2048 字节的合法帧必须能收到响应（接收上限没设够会被静默截断）",
                    PING_PONG, typeOf(peer.receive(conv)));
        } finally {
            peer.close();
        }
    }

    /**
     * 同一个对端地址上的两个 conv 是<b>两条独立会话</b>。
     * <p>
     * 这条守住会话键里的 conv：只用源地址当键的话，第二条连接的数据报会喂进第一条的
     * KCP 状态机（现象是“重连/多开客户端后第一条消息丢失”）。
     */
    @Test
    public void twoConversationsFromTheSamePeerAreIndependent() throws Exception {
        Peer peer = new Peer();
        try {
            int first = 0x4444;
            int second = 0x5555;
            peer.connect(first);
            peer.connect(second);
            claim(peer, first);
            claim(peer, second);

            peer.send(first, pingFrame());
            assertEquals(PING_PONG, typeOf(peer.receive(first)));
            peer.send(second, pingFrame());
            assertEquals(PING_PONG, typeOf(peer.receive(second)));
            assertEquals("同一对端地址 + 两个 conv = 两个会话", 2, transportManager.getRegisteredSessionCount());
        } finally {
            peer.close();
        }
    }

    /**
     * <b>写出必须释放它复制的那块缓冲</b>（回归守卫）。
     * <p>
     * 约定：{@code writeOutByteBuf} 返回 {@code true} 表示“缓冲所有权已交给本方法”
     * （TCP/UDP 交给 Netty 写出后释放）。KCP 是“复制 + 投递到 EventLoop”，所以必须自己释放 ——
     * 漏了不会报错，只会每响应一次泄漏一块 direct buffer。
     * <p>
     * <b>实测</b>：2026-10-17 首次 KCP 基准（4 连接 × 5 秒）就被
     * {@code ResourceLeakDetector} 报 LEAK，堆栈指向 {@code Response.getData}。
     * 这条用例把那个偶发的异步报告变成确定性的断言。
     */
    @Test
    public void writingAResponseReleasesTheBufferItCopies() throws Exception {
        Peer peer = new Peer();
        try {
            int conv = 0x7777;
            peer.connect(conv);
            claim(peer, conv);
            KcpSessionImpl session = awaitSession(peer.peer(), conv);

            io.netty.buffer.ByteBuf buffer = io.netty.buffer.Unpooled.buffer(8);
            buffer.writeBytes(pingFrame());
            assertEquals("前提：缓冲引用计数为 1", 1, buffer.refCnt());

            assertTrue("写出必须成功（会话可用）", session.writeOutByteBuf(buffer, null));
            assertEquals("返回 true 表示所有权已转移：KCP 复制后必须自己释放，"
                    + "否则每响应一次泄漏一块 direct buffer", 0, buffer.refCnt());
        } finally {
            peer.close();
        }
    }

    /** 回滚之后端口不再响应（引擎真的把 Channel 关了，而不是只清了会话表）。 */
    @Test
    public void afterRollbackThePortStopsResponding() throws Exception {
        Peer peer = new Peer();
        try {
            int conv = 0x6666;
            peer.connect(conv);
            claim(peer, conv);
            transportManager.rollback();
            transportManager = null;

            peer.send(conv, pingFrame());
            assertFalse("回滚之后必须收不到响应", peer.tryReceive(conv, 500));
        } finally {
            peer.close();
        }
    }

    // ------------------------------------------------------------------ 认领工具

    private KcpSessionManager kcpSessionManager() {
        KcpNettyEngine kcpEngine = (KcpNettyEngine) transportManager.getTransportEngines().get(0);
        return kcpEngine.getSessionManager();
    }

    /** 发一条业务帧让服务端建出会话，然后走“登记表签票 → 认领帧 → OK”的真实路径。 */
    private void claim(Peer peer, int conv) throws Exception {
        peer.send(conv, pingFrame());
        KcpSessionImpl session = awaitSession(peer.peer(), conv);
        claimWithFreshTicket(peer, conv, session);
    }

    private void claimWithFreshTicket(Peer peer, int conv, KcpSessionImpl session) throws Exception {
        UdpClaimRegistry registry = transportManager.getUdpClaimRegistry();
        assertNotNull("配了 KCP 端点就必须有认领凭证登记表", registry);
        byte[] ticket = registry.issue(session);
        peer.send(conv, claimFrame(ticket, UdpClaimProtocol.VERSION));

        byte[] ack = peer.receive(conv);
        assertEquals("认领应答必须是 " + UdpClaimProtocol.ACK_FRAME_BYTES + " 字节，实际 "
                + ack.length, UdpClaimProtocol.ACK_FRAME_BYTES, ack.length);
        assertEquals("认领应答的类型必须是 UDP_CLAIM_ACK", MessageTypes.UDP_CLAIM_ACK, typeOf(ack));
        assertEquals("认领必须回 OK", ACK_OK, ack[5] & 0xFF);
        assertTrue("认领成功后会话必须是已验证的", session.isValidated());
    }

    private KcpSessionImpl awaitSession(InetSocketAddress peer, int conv) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            KcpSessionImpl session = kcpSessionManager().sessionFor(peer, conv);
            if (session != null) {
                return session;
            }
            if (System.nanoTime() > deadline) {
                fail("5 秒内没能为 " + peer + " conv=" + Integer.toUnsignedString(conv)
                        + " 建出会话（服务端没处理那个数据报？）");
            }
            Thread.sleep(5);
        }
    }

    // ------------------------------------------------------------------ 帧工具

    private static byte[] pingFrame() {
        return new byte[]{0, 0, 0, 1, PING_PONG};
    }

    private static byte[] claimFrame(byte[] token, byte version) {
        assertEquals(UdpClaimRegistry.TOKEN_BYTES, token.length);
        byte[] frame = new byte[UdpClaimRegistry.CLAIM_FRAME_BYTES];
        writeIntBigEndian(frame, 0, UdpClaimRegistry.CLAIM_FRAME_BYTES - 4);
        frame[4] = MessageTypes.UDP_CLAIM;
        frame[5] = version;
        System.arraycopy(token, 0, frame, 6, token.length);
        return frame;
    }

    private static int typeOf(byte[] frame) {
        assertTrue("帧至少要装下 4 字节长度前缀 + 1 字节类型，实际 " + frame.length, frame.length >= 5);
        return frame[4] & 0xFF;
    }

    private static void writeIntBigEndian(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    // ------------------------------------------------------------------ 客户端

    /**
     * 一个客户端“对端”：一个 {@link DatagramSocket} 上可以挂多个 conv（模拟多开/重连）。
     * <p>
     * 收包时按数据报前 4 字节的 conv 路由到对应连接 —— 这正是服务端会话键的另一半，
     * 用例里也照它写，避免“用例自己按 socket 分连接”掩盖掉串线问题。
     */
    private final class Peer implements AutoCloseable {

        private final DatagramSocket socket;
        private final Map<Integer, KcpConnection> connections = new LinkedHashMap<Integer, KcpConnection>();
        private final List<byte[]> outbox = new ArrayList<byte[]>();

        Peer() throws IOException {
            socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
            socket.setSoTimeout(WAIT_MS);
        }

        InetSocketAddress peer() {
            return new InetSocketAddress(socket.getLocalAddress(), socket.getLocalPort());
        }

        KcpConnection connect(int conv) {
            KcpConnection connection = new KcpConnection(conv, (data, offset, length, c) ->
                    outbox.add(Arrays.copyOfRange(data, offset, offset + length)));
            // 与引擎默认参数一致（不写 kcp 块时的默认值）
            KcpParameters.from(null, "test-client").applyTo(connection);
            connections.put(conv, connection);
            return connection;
        }

        void send(int conv, byte[] frame) throws IOException {
            KcpConnection connection = connections.get(conv);
            assertNotNull("先 connect(" + conv + ")", connection);
            assertEquals("一条消息必须正好是一条帧", frame.length, connection.send(frame, 0, frame.length));
            connection.update(KcpClock.nowMs());
            connection.flush();
            flushOutbox();
        }

        byte[] receive(int conv) throws IOException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
            while (true) {
                byte[] message = poll(conv);
                if (message != null) {
                    return message;
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    throw new SocketTimeoutException("等待 conv=" + Integer.toUnsignedString(conv)
                            + " 的消息超时（" + WAIT_MS + "ms）");
                }
                socket.setSoTimeout((int) remainingMs);
                receiveOneDatagram();
            }
        }

        /** 在 {@code timeoutMs} 内能否收到一条应用层消息；收不到返回 {@code false}。 */
        boolean tryReceive(int conv, int timeoutMs) throws IOException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (true) {
                if (poll(conv) != null) {
                    return true;
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    return false;
                }
                socket.setSoTimeout((int) remainingMs);
                try {
                    receiveOneDatagram();
                } catch (SocketTimeoutException expected) {
                    return false;
                }
            }
        }

        private byte[] poll(int conv) {
            KcpConnection connection = connections.get(conv);
            int peek = connection.peekSize();
            if (peek < 0) {
                return null;
            }
            byte[] message = new byte[peek];
            int length = connection.receive(message, 0, peek);
            return length < 0 ? null : Arrays.copyOf(message, length);
        }

        private void receiveOneDatagram() throws IOException {
            DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
            socket.receive(packet);
            int conv = KcpConnection.readConv(packet.getData(), 0, packet.getLength());
            KcpConnection connection = connections.get(conv);
            if (connection == null) {
                fail("收到未知 conv=" + Integer.toUnsignedString(conv) + " 的数据报");
            }
            connection.update(KcpClock.nowMs());
            connection.input(packet.getData(), 0, packet.getLength());
            connection.flush();
            flushOutbox();
        }

        private void flushOutbox() throws IOException {
            for (byte[] datagram : outbox) {
                socket.send(new DatagramPacket(datagram, datagram.length,
                        new InetSocketAddress("127.0.0.1", kcpPort)));
            }
            outbox.clear();
        }

        @Override
        public void close() {
            socket.close();
        }
    }
}
