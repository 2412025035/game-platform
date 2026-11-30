package com.zyd.game.windowbench.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;
import com.zyd.game.engine.transport.udp.UdpNettyEngine;
import com.zyd.game.engine.transport.udp.UdpSessionImpl;
import com.zyd.game.engine.transport.udp.UdpSessionManager;
import com.zyd.game.windowbench.client.MessageCodec;
import com.zyd.game.windowbench.client.PbCodec;

/**
 * <b>广播（帧同步 / 状态同步）的端到端用例</b>：真实引擎 + 真实数据报，
 * 覆盖"订阅 → 收帧 → 补帧"三段。
 *
 * <h2>为什么必须有这一条</h2>
 * 服务端那半边（{@link OwnEngineBroadcastExtension}）的核心是"定时器推帧 + 环形缓冲补帧"，
 * 而这两件事**只有跑起来才看得见**：
 * <ul>
 *   <li>定时器起了没有、帧率对不对 —— 用例里数帧数（{@code 50Hz × 0.6s ≈ 30 帧}）；</li>
 *   <li>序号是不是单调的、{@code sentAtNanos} 是不是原样带过来 —— 逐帧断言；</li>
 *   <li><b>补帧路径通不通</b> —— 这是最值得测的一条：它要"服务端记住最近的帧" +
 *       "客户端按 seq 归并"，而任何一环断了都只表现为"补帧数为 0"，
 *       在压测报告里与"链路没丢包"完全同形（所以压测数字<b>不能</b>替代这条用例）。</li>
 * </ul>
 *
 * <h2>怎么做到"确定性丢帧"</h2>
 * 回环上正常情况下不丢包（满负载时可能丢在 socket 缓冲，见订阅用例的缺口上限），
 * 所以这里<b>不制造丢包</b>，而是<b>直接发一条针对旧序号的 NACK</b>
 * （{@code fromSeq=1, toSeq=2}）—— 服务端应当把第 1、2 帧从环形缓冲里补发过来。
 * 这测的是"补帧这条路真的能走通"，而不是"丢包率准不准"（后者由基准的 {@code --loss} 覆盖）。
 *
 * <h2>并发约定</h2>
 * 引擎在 {@link BeforeClass} 起一次、{@link AfterClass} 关一次（起停一个引擎约 4 秒，
 * 每个用例各起一次会让模块用例时间翻倍）；客户端是阻塞式 {@link DatagramSocket}，
 * 每次等待都有 {@code SO_TIMEOUT} 上限，不会挂死。
 */
public class OwnEngineBroadcastTest {

    /** 单次等待上限：回环上 50Hz 推帧，1 秒足够；超时说明真的没来。 */
    private static final int WAIT_MS = 3000;

    /** 服务端帧率（Hz）。取 50 是为了在 0.6s 里就有约 30 帧可断言，而不必等太久。 */
    private static final int FRAME_RATE_HZ = 50;

    /** 载荷字节数（填充串长度）。 */
    private static final int PAYLOAD_BYTES = 32;

    /**
     * 0.6 秒内允许的序号缺口上限。
     *
     * <p>裸 UDP 在客户端线程被调度器挤开时会丢在 socket 缓冲里（全量构建 13 模块并行时实测出现过一次）。
     * 服务端序号不连续是缺陷，但那种缺陷会产生大量缺口；留 2 帧的余量既不掩盖缺陷，也不让用例
     * 变成「CPU 有多空」的断言。补帧能力由另一条 NACK 用例单独验证。
     */
    private static final int MAX_GAPS = 2;

    private static String[] savedProperties;
    private static GameServerEngine engine;
    private static TransportManager transportManager;
    private static int udpPort;
    private static PbCodec codec;

    @BeforeClass
    public static void startEngineWithBroadcastExtension() throws Throwable {
        savedProperties = new String[]{
                System.getProperty(SystemPropertyKeys.CONFIG_PATH),
                System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH),
                System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH),
                System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH)};

        Path baseDir = Files.createTempDirectory("wb-broadcast-base");
        Path workspaceDir = Files.createTempDirectory("wb-broadcast-workspace");
        Path protoDir = baseDir.resolve("proto");
        // 两套测试样例写进同一个目录：认领（可靠通道登录）与广播（订阅/推帧/补帧）。
        OwnEngineClaimProtocol.writeFixture(protoDir);
        OwnEngineBroadcastProtocol.writeFixture(protoDir);

        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                "print:",
                "  output: false",
                "  pingPongOutput: false",
                "session:",
                // 用例只跑几秒，别让空闲检测把会话踢掉（那会让帧数断言变得不稳定）
                "  idleStartTimeS: 36000",
                "  idleKickoutTimeS: 72000",
                ""), StandardCharsets.UTF_8);
        // 只配 UDP 端点：广播的订阅者必须是已认领的 UDP 会话。
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 0",
                ""), StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("handler.yaml"), String.join("\n",
                "messageHandlerFactory:",
                "  handlers:",
                "    - type: 1",
                "      requestMsgInputType: 0",
                "    - type: 2",
                "      requestMsgInputType: 0",
                "    - type: 3",
                "      requestMsgInputType: 1",
                ""), StandardCharsets.UTF_8);
        // 两个扩展：认领（id 1）与广播（id 2）。顺序无关，但 id 必须唯一。
        Files.writeString(baseDir.resolve("extension.yaml"), String.join("\n",
                "extensionFactory:",
                "  extensions:",
                "    - id: 1",
                "      className: \"" + OwnEngineClaimExtension.class.getName() + "\"",
                "    - id: 2",
                "      className: \"" + OwnEngineBroadcastExtension.class.getName() + "\"",
                ""), StandardCharsets.UTF_8);

        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

        codec = PbCodec.load(protoDir, protoDir, OwnEngineBroadcastProtocol.SUBSCRIBE_CMD);

        engine = new GameServerEngine();
        engine.getConfig().execute();
        engine.getMessageHandlerFactory().execute();
        engine.getExtensionManager().execute();
        transportManager = engine.getTransportManager();
        transportManager.execute();
        udpPort = transportManager.getTransportEngines().get(0).getBoundPort();
        assertTrue("UDP 端点必须绑到 OS 分配的端口，实际=" + udpPort, udpPort > 0);
    }

    @AfterClass
    public static void stopEngine() {
        try {
            if (transportManager != null) {
                transportManager.rollback();
            }
            if (engine != null) {
                if (engine.getExtensionManager() != null) {
                    engine.getExtensionManager().rollback();
                }
                if (engine.getMessageHandlerFactory() != null) {
                    engine.getMessageHandlerFactory().rollback();
                }
            }
        } finally {
            restore(SystemPropertyKeys.CONFIG_PATH, savedProperties[0]);
            restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, savedProperties[1]);
            restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, savedProperties[2]);
            restore(SystemPropertyKeys.PROTO_MAPPING_PATH, savedProperties[3]);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * <b>订阅 → 收帧</b>：帧按序号单调、带原始发出时刻、载荷大小符合订阅参数。
     * <p>
     * 判据里的"帧数"取一个下界（{@code 帧率 × 0.4s}）而不是精确值：定时器与 JVM 调度都有抖动，
     * 精确断言会让用例变成"偶发失败"，而这里要守的是"服务端真的在按帧率推"，不是"调度有多准"。
     * <p>
     * <b>序号为什么是「严格递增 + 缺口上限」而不是逐帧 +1</b>（2026-11-23 修）：这条链路是<b>裸 UDP</b>，
     * 客户端线程被调度器挤开时 datagram 会丢在 socket 缓冲里 —— 全量构建时实测出现过一次
     * {@code expected:<4> but was:<5>}（13 个模块并行，读线程被挂起）。逐帧 +1 断言于是变成
     * "CPU 有多空"的断言。服务端序号<b>不连续</b>才是缺陷，而那种缺陷会表现为大量缺口，
     * 所以这里守：① 严格递增（绝不重排）；② 0.6 秒内缺口 ≤ {@value #MAX_GAPS} 帧。
     */
    @Test
    public void subscribingYieldsMonotonicFramesWithServerTimestamps() throws Exception {
        try (DatagramSocket client = newClient()) {
            UdpSessionImpl session = claim(client);
            long firstSeq = subscribe(client);

            long deadline = System.nanoTime() + 600_000_000L;   // 收 0.6 秒
            long lastSeq = firstSeq - 1;
            int frames = 0;
            int gaps = 0;
            while (System.nanoTime() < deadline) {
                BroadcastFrame frame = receiveFrame(client);
                assertTrue("序号必须严格递增（回环 UDP 在 CPU 争用下可能丢帧，但绝不重排）："
                        + lastSeq + " → " + frame.seq, frame.seq > lastSeq);
                if (frame.seq != lastSeq + 1) {
                    gaps++;
                }
                assertTrue("帧延迟必须为正（sentAtNanos 是服务端发出时刻）：" + frame.latencyMicros,
                        frame.latencyMicros >= 0);
                assertTrue("帧延迟不该超过 1 秒（超过说明 sentAtNanos 被截断或时钟不同源）："
                        + frame.latencyMicros, frame.latencyMicros < 1_000_000);
                assertEquals("服务端必须按订阅参数填充载荷", PAYLOAD_BYTES, frame.payloadBytes);
                lastSeq = frame.seq;
                frames++;
            }
            int minimum = FRAME_RATE_HZ * 4 / 10;   // 0.4s 的帧数
            assertTrue("0.6 秒内至少该收到 " + minimum + " 帧（" + FRAME_RATE_HZ + "Hz），实际 " + frames,
                    frames >= minimum);
            assertTrue("0.6 秒内缺口必须 ≤ " + MAX_GAPS + " 帧（回环 UDP 在满负载下会丢在 socket 缓冲；"
                    + "缺口更多说明服务端序号不连续），实际 " + gaps + "/" + frames, gaps <= MAX_GAPS);
            assertTrue("前提：这条会话必须是已认领的", session.isValidated());
        }
    }

    /**
     * <b>补帧</b>：对旧序号发 NACK，服务端必须把那些帧补发回来。
     * <p>
     * 这是"帧同步（可靠有序）"那条语义的<b>唯一</b>可观测证据 —— 压测报告里"补帧数为 0"
     * 既可能是"没丢包"也可能是"补帧坏了"，只有这条用例能分开它们。
     */
    @Test
    public void nackReplaysTheRequestedFrames() throws Exception {
        try (DatagramSocket client = newClient()) {
            claim(client);
            long firstSeq = subscribe(client);
            // 先收几帧，保证环形缓冲里确实有第 1、2 帧（订阅应答里的 firstSeq 就是第一帧）。
            for (int i = 0; i < 3; i++) {
                receiveFrame(client);
            }

            sendNack(client, firstSeq, firstSeq + 1);

            // 期望：补发的两帧（seq = firstSeq / firstSeq+1）与一条 ack 会陆续到达；
            // 期间还可能有新的正常帧，所以扫到一个上限为止。
            boolean gotFirst = false;
            boolean gotSecond = false;
            boolean gotAck = false;
            long deadline = System.nanoTime() + WAIT_MS * 1_000_000L;
            while ((!gotFirst || !gotSecond || !gotAck) && System.nanoTime() < deadline) {
                byte[] body;
                try {
                    body = receiveBody(client);
                } catch (SocketTimeoutException e) {
                    break;
                }
                String cmd = cmdOf(body);
                if (OwnEngineBroadcastProtocol.NACK_CMD.equals(cmd)) {
                    gotAck = true;
                    continue;
                }
                assertEquals("只该收到推帧与补帧应答，实际 cmd=" + cmd,
                        OwnEngineBroadcastProtocol.FRAME_CMD, cmd);
                long seq = decodeFrame(payloadOf(body))
                        .getLong(OwnEngineBroadcastProtocol.FIELD_SEQ);
                if (seq == firstSeq) {
                    gotFirst = true;
                } else if (seq == firstSeq + 1) {
                    gotSecond = true;
                }
            }
            assertTrue("补帧必须把第 " + firstSeq + " 帧补回来", gotFirst);
            assertTrue("补帧必须把第 " + (firstSeq + 1) + " 帧补回来", gotSecond);
            assertTrue("补帧请求必须回一条 ack（客户端据此知道服务端处理了它）", gotAck);
        }
    }

    /**
     * <b>未认领会话收不到任何帧</b>：广播不会绕过认领。
     * <p>
     * 判据：订阅后 <b>1 秒内收不到任何帧</b>。
     *
     * <h2>这条用例守的到底是哪一层（实测结论，别读错）</h2>
     * 真正拦住它的是<b>引擎的入站规则</b>："未认领的 UDP 会话，业务消息整包丢弃"
     * （{@code UdpInboundHandler}，见 engine 文档 §二十·七）—— 订阅请求根本没到扩展。
     * {@link OwnEngineBroadcastExtension#onSubscribe} 里那句 {@code isValidated()} 是
     * <b>第二层</b>（因为最后一个参数写成 {@code Session} 时框架不再查"已验证"）。
     * <p>
     * <b>敏感性验证（实测）</b>：把扩展里的 {@code isValidated()} 判断删掉，本用例<b>仍然通过</b>
     * —— 这不是用例无效，而是"第一层确实在起作用"的直接证据。
     * 所以本用例守的是"广播不绕过认领"这个<b>行为</b>，不是扩展里那一行；
     * 那一行属于纵深防御，**无法**用本用例 1:1 验证（要验证它得先绕过引擎的入站规则）。
     */
    @Test
    public void anUnclaimedSessionCannotSubscribe() throws Exception {
        try (DatagramSocket client = newClient()) {
            // 只建会话、不认领（发一个形状不完整的数据报，与其它用例同一手法）。
            client.send(new DatagramPacket(new byte[]{0, 0, 0, 1}, 4,
                    new InetSocketAddress("127.0.0.1", udpPort)));
            awaitServerSession(client);
            sendSubscribe(client);

            client.setSoTimeout(1000);
            try {
                byte[] body = receiveBody(client);
                fail("未认领会话不该订阅成功，却收到了 cmd=" + cmdOf(body));
            } catch (SocketTimeoutException expected) {
                // 预期：没有任何帧（订阅被拒）
            }
        }
    }

    // ------------------------------------------------------------------
    // 客户端工具
    // ------------------------------------------------------------------

    /** 收到的一帧。 */
    private record BroadcastFrame(long seq, long payloadBytes, long latencyMicros) {
    }

    private static DatagramSocket newClient() throws Exception {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        socket.setSoTimeout(WAIT_MS);
        return socket;
    }

    /** 等这个对端在引擎侧建出会话（数据报建会话是异步的，而这条路径没有应答可等）。 */
    private static UdpSessionImpl awaitServerSession(DatagramSocket client) throws Exception {
        InetSocketAddress peer = new InetSocketAddress(client.getLocalAddress(), client.getLocalPort());
        UdpSessionManager manager =
                ((UdpNettyEngine) transportManager.getTransportEngines().get(0)).getSessionManager();
        long deadline = System.nanoTime() + WAIT_MS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            UdpSessionImpl session = manager.sessionFor(peer);
            if (session != null) {
                return session;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("5 秒内没能为 " + peer + " 建出会话");
    }

    /**
     * 认领这条 UDP 连接，返回引擎侧的会话。
     * <p>
     * 票由引擎的登记表直接签发并绑到<b>真实存在</b>的那条会话上（D5 之后这是硬要求：
     * 绑一个编造的标识符会拿到 {@code EXPIRED}）。真实拓扑里这张票来自可靠通道的登录，
     * 机制相同 —— 本用例只测广播，不重复测认领（那条由 {@code UdpTransportRoundTripTest} 覆盖）。
     */
    private static UdpSessionImpl claim(DatagramSocket client) throws Exception {
        client.send(new DatagramPacket(new byte[]{0, 0, 0, 1}, 4,
                new InetSocketAddress("127.0.0.1", udpPort)));
        UdpSessionImpl session = awaitServerSession(client);

        UdpClaimRegistry registry = transportManager.getUdpClaimRegistry();
        assertNotNull("配了 UDP 端点就必须有认领凭证登记表", registry);
        byte[] token = registry.issue(session);
        byte[] frame = new byte[UdpClaimRegistry.CLAIM_FRAME_BYTES];
        writeInt(frame, 0, UdpClaimRegistry.CLAIM_FRAME_BYTES - 4);
        frame[4] = 101;
        frame[5] = 1;
        System.arraycopy(token, 0, frame, 6, token.length);
        client.send(new DatagramPacket(frame, frame.length, new InetSocketAddress("127.0.0.1", udpPort)));

        byte[] ack = receive(client);
        assertEquals("认领应答必须是 " + UdpClaimRegistry.CLAIM_FRAME_BYTES + " 字节", 6, ack.length);
        assertEquals("认领必须回 OK（0）", 0, ack[5] & 0xFF);
        return session;
    }

    /** 发订阅请求并等 ack，返回服务端将要发出的第一帧序号。 */
    private static long subscribe(DatagramSocket client) throws Exception {
        sendSubscribe(client);
        long deadline = System.nanoTime() + WAIT_MS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            byte[] body = receiveBody(client);
            String cmd = cmdOf(body);
            if (OwnEngineBroadcastProtocol.FRAME_CMD.equals(cmd)) {
                continue;   // 定时器已经在跑（上一个用例订阅过）：先到的帧跳过
            }
            assertEquals("订阅应答的 cmd", OwnEngineBroadcastProtocol.SUBSCRIBE_CMD, cmd);
            Message ack = codec.decodeResponse(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD, payloadOf(body));
            assertEquals("服务端必须按订阅的帧率生效", FRAME_RATE_HZ,
                    ack.getInt(OwnEngineBroadcastProtocol.FIELD_FRAME_RATE_HZ));
            return ack.getLong(OwnEngineBroadcastProtocol.FIELD_FIRST_SEQ);
        }
        throw new AssertionError("订阅没有应答");
    }

    private static void sendSubscribe(DatagramSocket client) throws Exception {
        ProtobufMessage request = codec.newRequest(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD);
        request.putInt(OwnEngineBroadcastProtocol.FIELD_FRAME_RATE_HZ, FRAME_RATE_HZ);
        request.putInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES, PAYLOAD_BYTES);
        byte[] frame = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ,
                OwnEngineBroadcastProtocol.SUBSCRIBE_CMD, codec.encode(request));
        client.send(new DatagramPacket(frame, frame.length, new InetSocketAddress("127.0.0.1", udpPort)));
    }

    private static void sendNack(DatagramSocket client, long from, long to) throws Exception {
        ProtobufMessage request = codec.newRequest(OwnEngineBroadcastProtocol.NACK_CMD);
        request.putLong(OwnEngineBroadcastProtocol.FIELD_FROM_SEQ, from);
        request.putLong(OwnEngineBroadcastProtocol.FIELD_TO_SEQ, to);
        byte[] frame = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ,
                OwnEngineBroadcastProtocol.NACK_CMD, codec.encode(request));
        client.send(new DatagramPacket(frame, frame.length, new InetSocketAddress("127.0.0.1", udpPort)));
    }

    /** 收一帧（只接受 FRAME，收到别的就失败 —— 让"意外的消息"立刻可见）。 */
    private static BroadcastFrame receiveFrame(DatagramSocket client) throws Exception {
        byte[] body = receiveBody(client);
        String cmd = cmdOf(body);
        assertEquals("这一轮只该收到推帧，实际 cmd=" + cmd, OwnEngineBroadcastProtocol.FRAME_CMD, cmd);
        Message frame = decodeFrame(payloadOf(body));
        long sentAt = frame.getLong(OwnEngineBroadcastProtocol.FIELD_SENT_AT_NANOS);
        return new BroadcastFrame(frame.getLong(OwnEngineBroadcastProtocol.FIELD_SEQ),
                frame.getInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES),
                (System.nanoTime() - sentAt) / 1000);
    }

    private static Message decodeFrame(byte[] protobuf) {
        return codec.decodeResponse(OwnEngineBroadcastProtocol.FRAME_CMD, protobuf);
    }

    private static byte[] receiveBody(DatagramSocket client) throws Exception {
        return parseBody(receive(client));
    }

    private static byte[] receive(DatagramSocket client) throws Exception {
        byte[] buffer = new byte[8192];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        client.receive(packet);
        return Arrays.copyOf(packet.getData(), packet.getLength());
    }

    /** 校验"长度前缀 == 实到字节数"，返回类型字节之后的 body（与基准里的同名方法同一判据）。 */
    private static byte[] parseBody(byte[] frame) {
        int declared = readInt(frame, 0);
        assertEquals("长度前缀必须等于实到字节数（数据报没落在帧边界上？）", frame.length - 4, declared);
        assertEquals("响应类型必须是 CmdPbWithoutSeq(2)", MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, frame[4]);
        return Arrays.copyOfRange(frame, 5, frame.length);
    }

    private static String cmdOf(byte[] body) {
        int cmdLength = body.length == 0 ? 0 : (body[0] & 0xFF);
        if (body.length < 1 + cmdLength) {
            throw new AssertionError("CmdPb 帧太短，读不出 cmd：body=" + body.length + " 字节");
        }
        return new String(body, 1, cmdLength, StandardCharsets.US_ASCII);
    }

    private static byte[] payloadOf(byte[] body) {
        int cmdLength = body.length == 0 ? 0 : (body[0] & 0xFF);
        return Arrays.copyOfRange(body, 1 + cmdLength, body.length);
    }

    private static int readInt(byte[] target, int offset) {
        return ((target[offset] & 0xFF) << 24) | ((target[offset + 1] & 0xFF) << 16)
                | ((target[offset + 2] & 0xFF) << 8) | (target[offset + 3] & 0xFF);
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }
}
