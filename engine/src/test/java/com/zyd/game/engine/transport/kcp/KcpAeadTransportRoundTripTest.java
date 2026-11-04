package com.zyd.game.engine.transport.kcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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
 * <b>端到端</b>：AEAD 加密的 KCP 端点（真实 `DatagramSocket` 客户端）。
 *
 * <h2>覆盖</h2>
 * <ul>
 *   <li>配了 {@code kcp.aead} 之后，认领 + 心跳往返<b>照常工作</b>（加密对 KCP 透明）；</li>
 *   <li><b>明文客户端连加密端点</b> → 收不到任何响应，且引擎的
 *       {@code droppedUndecryptableDatagrams} 增长（“配错密钥”与“网络坏”必须能区分）；</li>
 *   <li><b>篡改一个数据报</b> → 只丢那一个，不关会话；同一会话的下一个合法数据报照常服务
 *       （源地址可伪造，坏包不能成为关会话的依据 —— 与裸 UDP 同一条判据）。</li>
 * </ul>
 *
 * <p>
 * <b>不覆盖</b>：密钥轮换/会话密钥下发（AEAD 的 keyId 已经为它留好位置，但下发的传输层
 * 还没做）；重放窗口（KCP 自己按 sn 去重）。
 *
 * <p>
 * <b>并发约定</b>：JUnit 单线程；每个用例各自起引擎；客户端是阻塞式 socket，等待有上限。
 */
public class KcpAeadTransportRoundTripTest {

    private static final byte PING_PONG = EMessageHandler.PING_PONG.type;

    private static final String KEY_HEX = "000102030405060708090a0b0c0d0e0f"
            + "101112131415161718191a1b1c1d1e1f";

    private static final int KEY_ID = 7;

    private static final int ACK_OK = 0;

    private static final int WAIT_MS = 5000;

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;
    private TransportManager transportManager;
    private int kcpPort;

    @Before
    public void startEncryptedKcpEngine() throws Throwable {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-kcp-aead-base");
        Path workspaceDir = Files.createTempDirectory("engine-kcp-aead-workspace");
        Path protoDir = Files.createTempDirectory("engine-kcp-aead-proto");
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                "tcpInByteNumLimit: 4096",
                ""), StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    kcp:",
                "      aead:",
                "        key: \"" + KEY_HEX + "\"",
                "        keyId: " + KEY_ID,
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
    public void stopEngine() {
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

    /** 加密端点：认领 + 心跳往返照常工作。 */
    @Test
    public void claimAndPingWorkOverAead() throws Exception {
        Peer peer = new Peer(KcpAead.fromHex(KEY_HEX, KEY_ID, "test-client"));
        try {
            int conv = 0x1111;
            peer.connect(conv);
            claim(peer, conv);
            peer.send(conv, pingFrame());
            assertEquals("加密之后 KCP 的可靠有序行为必须完全不变",
                    PING_PONG, typeOf(peer.receive(conv)));
        } finally {
            peer.close();
        }
    }

    /**
     * 明文客户端连加密端点：<b>收不到任何响应</b>，且计数增长。
     * <p>
     * 判据必须是“计数增长”而不只是“没响应”：否则“密钥配错”与“网络不通/服务端没起”
     * 表现完全一样，排查方向会全错。
     */
    @Test
    public void plaintextClientGetsNoResponseAndIsCounted() throws Exception {
        Peer plaintext = new Peer(null);
        try {
            int conv = 0x2222;
            plaintext.connect(conv);
            plaintext.send(conv, pingFrame());

            assertFalse("明文数据报在加密端点上必须解不开（收不到响应）",
                    plaintext.tryReceive(conv, 700));
            long dropped = kcpSessionManager().droppedUndecryptableDatagrams();
            assertTrue("解不开的数据报必须计数（否则「密钥配错」会被读成「网络坏」），实际=" + dropped,
                    dropped > 0);
            assertEquals("解不开的数据报不该建出会话", 0,
                    transportManager.getRegisteredSessionCount());
        } finally {
            plaintext.close();
        }
    }

    /**
     * 篡改一个数据报：只丢那一个，<b>不关会话</b>；同一会话的下一个合法数据报照常服务。
     */
    @Test
    public void aTamperedDatagramDoesNotKillTheSession() throws Exception {
        Peer peer = new Peer(KcpAead.fromHex(KEY_HEX, KEY_ID, "test-client"));
        try {
            int conv = 0x3333;
            peer.connect(conv);
            claim(peer, conv);
            KcpSessionImpl session = awaitSession(peer.peer(), conv);
            long droppedBefore = kcpSessionManager().droppedUndecryptableDatagrams();

            peer.sendTampered(conv, pingFrame());
            // 紧接着发一个合法帧：同一会话必须照常服务
            peer.send(conv, pingFrame());
            assertEquals("坏包只该丢它自己：同一会话的下一个合法帧必须照常收到响应",
                    PING_PONG, typeOf(peer.receive(conv)));

            assertEquals("被篡改的数据报必须计数", droppedBefore + 1,
                    kcpSessionManager().droppedUndecryptableDatagrams());
            assertEquals("会话不能被一条坏包关掉（源地址可伪造）",
                    session, kcpSessionManager().sessionFor(peer.peer(), conv));
        } finally {
            peer.close();
        }
    }

    // ------------------------------------------------------------------ 工具

    private KcpSessionManager kcpSessionManager() {
        KcpNettyEngine kcpEngine = (KcpNettyEngine) transportManager.getTransportEngines().get(0);
        return kcpEngine.getSessionManager();
    }

    private void claim(Peer peer, int conv) throws Exception {
        peer.send(conv, pingFrame());
        KcpSessionImpl session = awaitSession(peer.peer(), conv);
        UdpClaimRegistry registry = transportManager.getUdpClaimRegistry();
        assertNotNull("配了 KCP 端点就必须有认领凭证登记表", registry);
        byte[] ticket = registry.issue(session);
        peer.send(conv, claimFrame(ticket, UdpClaimProtocol.VERSION));
        byte[] ack = peer.receive(conv);
        assertEquals("认领应答必须是 " + UdpClaimProtocol.ACK_FRAME_BYTES + " 字节",
                UdpClaimProtocol.ACK_FRAME_BYTES, ack.length);
        assertEquals("认领应答类型", MessageTypes.UDP_CLAIM_ACK, typeOf(ack));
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
                fail("5 秒内没能为 " + peer + " conv=" + Integer.toUnsignedString(conv) + " 建出会话");
            }
            Thread.sleep(5);
        }
    }

    private static byte[] pingFrame() {
        return new byte[]{0, 0, 0, 1, PING_PONG};
    }

    private static byte[] claimFrame(byte[] token, byte version) {
        byte[] frame = new byte[UdpClaimRegistry.CLAIM_FRAME_BYTES];
        writeIntBigEndian(frame, 0, UdpClaimRegistry.CLAIM_FRAME_BYTES - 4);
        frame[4] = MessageTypes.UDP_CLAIM;
        frame[5] = version;
        System.arraycopy(token, 0, frame, 6, token.length);
        return frame;
    }

    private static int typeOf(byte[] frame) {
        assertTrue("帧至少要有 4 字节长度 + 1 字节类型", frame.length >= 5);
        return frame[4] & 0xFF;
    }

    private static void writeIntBigEndian(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    /**
     * 一个客户端对端：一个 socket 上可以挂多个 conv；{@code aead == null} 时是<b>明文</b>
     * （用来验证“明文客户端连加密端点”这条负例）。
     */
    /** 客户端也要有 KCP 时钟：等待响应期间必须周期性 update，否则丢掉的请求永远不会重传。 */
    private static final int TICK_MS = 10;

    private final class Peer implements AutoCloseable {

        private final DatagramSocket socket;
        private final KcpAead aead;
        private final Map<Integer, KcpConnection> connections = new LinkedHashMap<Integer, KcpConnection>();
        private final Map<Integer, KcpAead.Outbound> outbounds = new LinkedHashMap<Integer, KcpAead.Outbound>();
        private final List<byte[]> outbox = new ArrayList<byte[]>();

        Peer(KcpAead aead) throws IOException {
            this.aead = aead;
            this.socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
            this.socket.setSoTimeout(WAIT_MS);
        }

        InetSocketAddress peer() {
            return new InetSocketAddress(socket.getLocalAddress(), socket.getLocalPort());
        }

        void connect(int conv) {
            KcpConnection connection = new KcpConnection(conv, (data, offset, length, c) ->
                    outbox.add(Arrays.copyOfRange(data, offset, offset + length)));
            KcpParameters.from(null, "test-client").applyTo(connection);
            connections.put(conv, connection);
            if (aead != null) {
                outbounds.put(conv, aead.newOutbound());
            }
        }

        void send(int conv, byte[] frame) throws IOException {
            KcpConnection connection = connections.get(conv);
            assertNotNull("先 connect(" + conv + ")", connection);
            assertEquals("一条消息必须正好是一条帧", frame.length, connection.send(frame, 0, frame.length));
            connection.update(KcpClock.nowMs());
            connection.flush();
            flushOutbox(conv);
        }

        /** 加密一条帧、篡改密文的最后一个字节、再发出（模拟“有人在链路上改包”）。 */
        void sendTampered(int conv, byte[] frame) throws IOException {
            KcpConnection connection = connections.get(conv);
            assertEquals(frame.length, connection.send(frame, 0, frame.length));
            connection.update(KcpClock.nowMs());
            connection.flush();
            assertFalse("前提：应该正好产生一个数据报", outbox.isEmpty());
            byte[] plain = outbox.get(0);
            byte[] wire = aead == null
                    ? plain
                    : aead.encrypt(plain, 0, plain.length, outbounds.get(conv));
            wire[wire.length - 1] ^= 0x01;
            outbox.clear();
            socket.send(new DatagramPacket(wire, wire.length,
                    new InetSocketAddress("127.0.0.1", kcpPort)));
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
                socket.setSoTimeout((int) Math.min(remainingMs, TICK_MS));
                try {
                    receiveOneDatagram();
                } catch (SocketTimeoutException e) {
                    // 等待期间推进 KCP 时钟（重传/ACK 都靠它）。
                    tickAll();
                }
            }
        }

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
                socket.setSoTimeout((int) Math.min(remainingMs, TICK_MS));
                try {
                    receiveOneDatagram();
                } catch (SocketTimeoutException e) {
                    tickAll();
                }
            }
        }

        /** 推进所有连接的 KCP 时钟（等待响应期间的重传/ACK）。 */
        private void tickAll() throws IOException {
            int now = KcpClock.nowMs();
            for (Map.Entry<Integer, KcpConnection> entry : connections.entrySet()) {
                entry.getValue().update(now);
                entry.getValue().flush();
                flushOutbox(entry.getKey());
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
            byte[] buffer = new byte[2048];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            socket.receive(packet);
            byte[] datagram = Arrays.copyOf(packet.getData(), packet.getLength());
            if (aead != null) {
                try {
                    datagram = aead.decrypt(datagram, 0, datagram.length);
                } catch (javax.crypto.AEADBadTagException e) {
                    throw new IOException("客户端解不开服务端的数据报：" + e.getMessage(), e);
                }
            }
            int conv = KcpConnection.readConv(datagram, 0, datagram.length);
            KcpConnection connection = connections.get(conv);
            if (connection == null) {
                fail("收到未知 conv=" + Integer.toUnsignedString(conv) + " 的数据报");
            }
            connection.update(KcpClock.nowMs());
            connection.input(datagram, 0, datagram.length);
            connection.flush();
            flushOutbox(conv);
        }

        private void flushOutbox(int conv) throws IOException {
            KcpAead.Outbound outbound = outbounds.get(conv);
            for (byte[] datagram : outbox) {
                byte[] wire = aead == null ? datagram : aead.encrypt(datagram, 0, datagram.length, outbound);
                socket.send(new DatagramPacket(wire, wire.length,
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
