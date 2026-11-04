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
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.udp.UdpClaimProtocol;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;

/**
 * <b>每会话密钥</b>的端到端验收：登录时派生、客户端用同一套算法得到同一把钥匙、
 * 认领与业务都走这把钥匙；可靠会话关闭时密钥被摘掉。
 *
 * <h2>它守的是什么</h2>
 * “一把 PSK 用所有会话”的复用面：派生算法必须两端一致（否则认领一直失败），
 * 而 keyId 必须让服务端找回正确的钥匙（否则全部解不开）。这两件事都只有跑起来才看得见。
 *
 * <p>
 * <b>不覆盖</b>：密钥轮换（同一会话换钥匙）、可靠通道为 TLS 时的端到端（TLS 本身由
 * {@code TlsTransportRoundTripTest} 覆盖）。
 */
public class KcpPerSessionKeyTransportRoundTripTest {

    private static final byte PING_PONG = EMessageHandler.PING_PONG.type;

    private static final String KEY_HEX = "000102030405060708090a0b0c0d0e0f"
            + "101112131415161718191a1b1c1d1e1f";

    private static final int PSK_KEY_ID = 7;

    private static final int ACK_OK = 0;

    private static final int WAIT_MS = 5000;

    private static final int TICK_MS = 10;

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;
    private TransportManager transportManager;
    private int kcpPort;

    @Before
    public void startEngine() throws Throwable {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-kcp-psk-base");
        Path workspaceDir = Files.createTempDirectory("engine-kcp-psk-workspace");
        Path protoDir = Files.createTempDirectory("engine-kcp-psk-proto");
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
                "        keyId: " + PSK_KEY_ID,
                "        perSessionKeys: true",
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
        assertTrue(kcpPort > 0);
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

    /** 登录派生 → 客户端算出同一把钥匙 → 认领 + 心跳都走这把钥匙。 */
    @Test
    public void perSessionKeyIsIssuedAtLoginAndUsedForTheChannel() throws Exception {
        KcpAead psk = KcpAead.fromHex(KEY_HEX, PSK_KEY_ID, "test-client");
        Peer peer = new Peer(psk);
        try {
            int conv = 0x1111;
            peer.connect(conv);
            // 先用 PSK 建出服务端会话（PSK 是兜底；未登录前没有会话密钥）
            peer.send(conv, pingFrame());
            KcpSessionImpl session = awaitSession(peer.peer(), conv);

            byte[] ticket = engine.completeLogin(session);
            assertNotNull("配了 UDP 家族端点就必须签发认领凭证", ticket);
            assertEquals("凭证必须是 16 字节", UdpClaimRegistry.TOKEN_BYTES, ticket.length);

            KcpSessionKeyRegistry registry = transportManager.getKcpSessionKeyRegistry();
            assertNotNull("启用 perSessionKeys 就必须有密钥登记表", registry);
            assertEquals("一条可靠会话 = 一把会话密钥（一个端点一个 PSK）", 1, registry.size());

            KcpAead derived = KcpSessionKeys.derive(psk, ticket);
            assertFalse("派生的 keyId 不能等于 PSK 的 keyId",
                    derived.keyId() == PSK_KEY_ID);
            assertFalse("服务端必须登记了这把派生密钥",
                    registry.resolveAll(derived.keyId()).isEmpty());

            // 先排空“用 PSK 加密的在途数据报”（初始 ping 的 KCP ACK），再切密钥 ——
            // 真实客户端也应该这么做：切钥匙之前把旧钥匙的尾巴收干净。
            peer.drainPending();
            // 客户端切到会话密钥，再发认领帧
            peer.rekey(derived);
            peer.send(conv, claimFrame(ticket, UdpClaimProtocol.VERSION));
            byte[] ack = peer.receive(conv);
            assertEquals("认领应答长度", UdpClaimProtocol.ACK_FRAME_BYTES, ack.length);
            assertEquals("认领应答类型", MessageTypes.UDP_CLAIM_ACK, typeOf(ack));
            assertEquals("认领必须回 OK", ACK_OK, ack[5] & 0xFF);

            assertEquals("会话出站必须使用这把派生密钥", derived.keyId(), session.aeadKeyId());
            peer.send(conv, pingFrame());
            assertEquals("用会话密钥的业务消息必须照常往返", PING_PONG, typeOf(peer.receive(conv)));
        } finally {
            peer.close();
        }
    }

    /** 可靠会话关闭 → 它名下的会话密钥被摘掉（与认领凭证同一时点）。 */
    @Test
    public void keyIsRemovedWhenTheReliableSessionCloses() throws Exception {
        KcpAead psk = KcpAead.fromHex(KEY_HEX, PSK_KEY_ID, "test-client");
        Peer peer = new Peer(psk);
        try {
            int conv = 0x2222;
            peer.connect(conv);
            peer.send(conv, pingFrame());
            KcpSessionImpl session = awaitSession(peer.peer(), conv);
            engine.completeLogin(session);

            KcpSessionKeyRegistry registry = transportManager.getKcpSessionKeyRegistry();
            assertNotNull(registry);
            assertEquals(1, registry.size());

            kcpSessionManager().closeSessionAsync(session, SessionCloseReason.REMOTE_CLOSED, 0);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (registry.size() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals("可靠会话关闭后必须摘掉它名下的会话密钥（否则表只增不减）",
                    0, registry.size());
        } finally {
            peer.close();
        }
    }

    /** 用错误的派生密钥（换一个 PSK 派生）→ 服务端解不开、收不到响应，且计数增长。 */
    @Test
    public void aWrongDerivedKeyGetsNoResponse() throws Exception {
        KcpAead psk = KcpAead.fromHex(KEY_HEX, PSK_KEY_ID, "test-client");
        Peer peer = new Peer(psk);
        try {
            int conv = 0x3333;
            peer.connect(conv);
            peer.send(conv, pingFrame());
            KcpSessionImpl session = awaitSession(peer.peer(), conv);
            byte[] ticket = engine.completeLogin(session);

            KcpAead wrongPsk = KcpAead.fromHex(
                    "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100",
                    PSK_KEY_ID, "test-client");
            peer.drainPending();
            peer.rekey(KcpSessionKeys.derive(wrongPsk, ticket));

            long droppedBefore = kcpSessionManager().droppedUndecryptableDatagrams();
            peer.send(conv, claimFrame(ticket, UdpClaimProtocol.VERSION));
            assertFalse("错误的派生密钥必须解不开（收不到应答）", peer.tryReceive(conv, 700));
            assertTrue("解不开的数据报必须计数",
                    kcpSessionManager().droppedUndecryptableDatagrams() > droppedBefore);
        } finally {
            peer.close();
        }
    }

    // ------------------------------------------------------------------ 工具

    private KcpSessionManager kcpSessionManager() {
        return ((KcpNettyEngine) transportManager.getTransportEngines().get(0)).getSessionManager();
    }

    private KcpSessionImpl awaitSession(InetSocketAddress peer, int conv) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            KcpSessionImpl session = kcpSessionManager().sessionFor(peer, conv);
            if (session != null) {
                return session;
            }
            if (System.nanoTime() > deadline) {
                fail("5 秒内没能建出会话：" + peer + " conv=" + Integer.toUnsignedString(conv));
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
        assertTrue(frame.length >= 5);
        return frame[4] & 0xFF;
    }

    private static void writeIntBigEndian(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    /** 一个客户端对端：一个 socket + 一个 KCP 连接；{@link #rekey(KcpAead)} 在登录后切密钥。 */
    private final class Peer implements AutoCloseable {

        private final DatagramSocket socket;
        private KcpConnection connection;
        private KcpAead aead;
        private KcpAead.Outbound outbound;
        private final List<byte[]> outbox = new ArrayList<byte[]>();

        Peer(KcpAead aead) throws IOException {
            this.socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
            this.socket.setSoTimeout(WAIT_MS);
            rekey(aead);
        }

        InetSocketAddress peer() {
            return new InetSocketAddress(socket.getLocalAddress(), socket.getLocalPort());
        }

        void connect(int conv) {
            KcpConnection created = new KcpConnection(conv, (data, offset, length, c) ->
                    outbox.add(Arrays.copyOfRange(data, offset, offset + length)));
            KcpParameters.from(null, "test-client").applyTo(created);
            this.connection = created;
        }

        /** 登录后切换会话密钥（调用前应先 {@link #drainPending()} 把旧钥匙的在途数据报收干净）。 */
        void rekey(KcpAead newAead) {
            this.aead = newAead;
            this.outbound = newAead == null ? null : newAead.newOutbound();
        }

        /** 用当前密钥排空 socket 里已经在途的数据报（切钥匙前的收尾）。 */
        void drainPending() throws IOException {
            int original = socket.getSoTimeout();
            socket.setSoTimeout(50);
            try {
                while (true) {
                    pumpOneDatagram();
                }
            } catch (SocketTimeoutException expected) {
                // 排空
            } finally {
                socket.setSoTimeout(original);
            }
        }

        void send(int conv, byte[] frame) throws IOException {
            assertEquals(frame.length, connection.send(frame, 0, frame.length));
            connection.update(KcpClock.nowMs());
            connection.flush();
            flushOutbox();
        }

        byte[] receive(int conv) throws IOException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
            while (true) {
                byte[] message = poll();
                if (message != null) {
                    return message;
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    throw new SocketTimeoutException("等待消息超时（" + WAIT_MS + "ms）");
                }
                socket.setSoTimeout((int) Math.min(remainingMs, TICK_MS));
                try {
                    pumpOneDatagram();
                } catch (SocketTimeoutException e) {
                    connection.update(KcpClock.nowMs());
                    connection.flush();
                    flushOutbox();
                }
            }
        }

        boolean tryReceive(int conv, int timeoutMs) throws IOException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (true) {
                if (poll() != null) {
                    return true;
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    return false;
                }
                socket.setSoTimeout((int) Math.min(remainingMs, TICK_MS));
                try {
                    pumpOneDatagram();
                } catch (SocketTimeoutException e) {
                    connection.update(KcpClock.nowMs());
                    connection.flush();
                    flushOutbox();
                }
            }
        }

        private byte[] poll() {
            int peek = connection.peekSize();
            if (peek < 0) {
                return null;
            }
            byte[] message = new byte[peek];
            int length = connection.receive(message, 0, peek);
            return length < 0 ? null : Arrays.copyOf(message, length);
        }

        private void pumpOneDatagram() throws IOException {
            DatagramPacket packet = new DatagramPacket(new byte[2048], 2048);
            socket.receive(packet);
            byte[] datagram = Arrays.copyOf(packet.getData(), packet.getLength());
            if (aead != null) {
                try {
                    datagram = aead.decrypt(datagram, 0, datagram.length);
                } catch (javax.crypto.AEADBadTagException e) {
                    throw new IOException("客户端解不开服务端的数据报：" + e.getMessage(), e);
                }
            }
            connection.update(KcpClock.nowMs());
            connection.input(datagram, 0, datagram.length);
            connection.flush();
            flushOutbox();
        }

        private void flushOutbox() throws IOException {
            for (byte[] datagram : outbox) {
                byte[] wire = aead == null ? datagram
                        : aead.encrypt(datagram, 0, datagram.length, outbound);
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
