package com.zyd.game.engine.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.transport.AbstractTransportEngine;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;

/**
 * <b>D4</b>：未认领的 UDP 会话按 {@code udp.claimTimeoutMS} 被回收，而<b>同一个引擎上</b>
 * 的 TCP 端点仍然按 {@code session.validateTimeoutMS} 走。
 *
 * <h2>为什么这条必须单独一个类（不能并进 {@code UdpTransportRoundTripTest}）</h2>
 * 它需要一份<b>不同的配置</b>：那个类故意不写 {@code udp} 块（走"自动值"这条最常被用的路），
 * 而这里必须让两个键取<b>数量级不同</b>的值才断言得出来（{@code claimTimeoutMS=500} vs
 * {@code validateTimeoutMS=60000}）。它也必须有<b>两个端点</b>（TCP + UDP），
 * 因为要守的不变量正是"同一个引擎、两条端点各自生效"。
 *
 * <h2>它守的是什么（三条，缺一不可）</h2>
 * <ul>
 *   <li><b>UDP 端点的未认领会话必须被回收</b>：{@code UdpSessionManager} 覆写了
 *       {@code SessionManager.validateTimeoutMS()}。去掉那个覆写 → 未认领会话按
 *       {@code validateTimeoutMS}（60s）走 → 本用例的轮询超时失败；</li>
 *   <li><b>TCP 端点必须不受影响</b>：把 {@code SessionManager.validateTimeoutMS()} 改成
 *       返回一个与配置无关的值（例如把 UDP 的窗口全局化）→ TCP 会话也被回收 →
 *       "只剩 1 个会话"的断言会看到 0；</li>
 *   <li><b>已认领的 UDP 会话不能被这个窗口回收</b>：那条分支的前半是
 *       {@code !isValidated()}，所以覆写<b>只</b>影响未认领的会话。若有人把
 *       {@code validateTimeoutMS} 用到了空闲踢出上，认领过的玩家会在 500ms 后掉线 ——
 *       而现象是"打着打着掉线"，最难查的那一类。</li>
 * </ul>
 * <b>判据一句话</b>：会话数从 2 掉到 1（而不是 0 或停在 2），就是"各按各的窗口"。
 *
 * <h2>为什么不断言"剩下的是哪一个"</h2>
 * 会话数本身已经把三种情况分开了：停在 2 = 覆写没生效；掉到 0 = 覆写泄漏到 TCP；
 * 掉到 1 = 正确。再补一条"UDP 对端重发能建出新会话"，就排除了"掉的是 TCP"这个残余可能
 * （若掉的是 TCP，UDP 那条不会新建）。
 *
 * <h2>时间判据的前提</h2>
 * 扫描任务是"启动后 1000ms 起、每 500ms 一轮"（{@code ConfigConst}），所以
 * {@code claimTimeoutMS=500} 的会话在 <b>1.0~1.5s</b> 内被回收。这里给 5 秒上限
 * （机器忙时轮询会晚一点，但不会晚到 5 秒；真晚到说明回收链路断了）。
 *
 * <h2>不覆盖整条引擎命令链</h2>
 * 与 {@code UdpTransportRoundTripTest} 同一理由：只跑"配置 → 处理器表 → 传输引擎"三段
 * （整条链会写状态文件、关掉进程级 actor runtime）。
 */
public class UdpUnclaimedSessionReclaimTest {

    /** 未认领会话的窗口（毫秒）；必须明显小于下面那个 {@code validateTimeoutMS}。 */
    private static final int CLAIM_TIMEOUT_MS = 500;

    /** TCP 端点的"未登录会话"窗口（毫秒）；故意取 60s —— 轮询窗口内绝不该触发。 */
    private static final int VALIDATE_TIMEOUT_MS = 60000;

    /** 会话回收的观察上限；正常在 1.0~1.5s 内发生（见类注释"时间判据的前提"）。 */
    private static final long RECLAIM_WAIT_SECONDS = 5;

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;
    private TransportManager transportManager;
    private int udpPort;

    @Before
    public void startEngineWithTcpAndUdp() throws Throwable {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-reclaim-base");
        Path workspaceDir = Files.createTempDirectory("engine-reclaim-workspace");
        Path protoDir = baseDir.resolve("proto");
        // 引擎要求"proto 路径已配"（CmdPb 处理器启动期读它）—— 空目录满足这一点。
        Files.createDirectories(protoDir);

        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                "tcpInByteNumLimit: 4096",
                "session:",
                // TCP 的未登录窗口：60s（本用例只观察 5s，所以它不该被触发）
                "  validateTimeoutMS: " + VALIDATE_TIMEOUT_MS,
                // 空闲那两项放到很大：本用例观察的是"未验证"那条分支，不是空闲踢人
                "  idleStartTimeS: 36000",
                "  idleEventPeriodMS: 600000",
                "  idleKickoutTimeS: 72000",
                ""), StandardCharsets.UTF_8);
        // 两个端点：TCP（走 validateTimeoutMS）+ UDP（走 claimTimeoutMS）。
        // 端口都写 0 → OS 分配，用例之间不抢端口。
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    udp:",
                "      claimTimeoutMS: " + CLAIM_TIMEOUT_MS,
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
        udpPort = udpEngine().getBoundPort();
        assertTrue("UDP 端点必须绑到 OS 分配的端口，实际=" + udpPort, udpPort > 0);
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

    // ------------------------------------------------------------------
    // 用例
    // ------------------------------------------------------------------

    /**
     * 未认领的 UDP 会话在 {@code udp.claimTimeoutMS} 内被回收，而同引擎的 TCP 会话不受影响。
     */
    @Test
    public void unclaimedUdpSessionIsReclaimedOnItsOwnWindowWhileTcpKeepsTheConfigWindow() throws Exception {
        try (Socket tcp = new Socket("127.0.0.1", tcpPort());
             DatagramSocket udp = newClient()) {
            awaitRegisteredSessions(1, "TCP 连上就必须建出会话（TcpChannelInitializer 在建管线时注册）");

            sendBogusDatagram(udp);
            awaitRegisteredSessions(2, "UDP 数据报必须建出第二个会话");

            int remaining = awaitSessionsBelow(2);
            assertEquals("会话数必须从 2 掉到 1：掉到 0 说明 UDP 的窗口泄漏到了 TCP，"
                            + "停在 2 说明 UdpSessionManager 没有覆写 validateTimeoutMS（未认领会话按 "
                            + VALIDATE_TIMEOUT_MS + "ms 走）", 1, remaining);

            // 残余可能：掉的是 TCP 而不是 UDP？UDP 对端重发必须能建出新会话（TCP 不会因它而 +1）。
            sendBogusDatagram(udp);
            awaitRegisteredSessions(2, "被回收的必须是 UDP 会话：UDP 对端重发要能建出新的");
            assertTrue("TCP 连接还开着，它的会话不能消失", tcp.isConnected());
        }
    }

    /**
     * <b>已认领</b>的 UDP 会话<b>不</b>受 {@code udp.claimTimeoutMS} 影响。
     * <p>
     * 这条守的是"覆写只作用于未验证那一条分支"：若有人把 {@code validateTimeoutMS} 用到空闲踢出上，
     * 认领过的玩家会在 500ms 后掉线 —— 现象是"打着打着掉线"，比"认领不上"难查得多。
     * 观察窗口取 {@code 3 × claimTimeoutMS}（1.5s），足够跨过两轮扫描。
     */
    @Test
    public void claimedUdpSessionIsNotReclaimedByTheClaimWindow() throws Exception {
        try (DatagramSocket udp = newClient()) {
            sendBogusDatagram(udp);
            awaitRegisteredSessions(1, "UDP 数据报必须建出会话");

            UdpSessionImpl session = udpSessionManager().sessionFor(peerOf(udp));
            assertNotNull("必须拿得到会话句柄", session);
            assertFalse("前提：这条会话是未认领的", session.isValidated());

            // 票必须绑到引擎里【真实存在】的会话上（D5）：登记表会拿它问"签发它的会话还在不在"，
            // 绑一个编造的标识符会得到 EXPIRED —— 这里用会话自己（本用例的引擎只有 UDP 端点，
            // 真实拓扑里那是 TCP/WS 上的登录会话，机制相同）。
            byte[] ticket = transportManager.getUdpClaimRegistry().issue(session);
            udp.send(new DatagramPacket(claimFrame(ticket), UdpClaimRegistry.CLAIM_FRAME_BYTES,
                    new InetSocketAddress("127.0.0.1", udpPort)));
            awaitValidated(session);
            assertEquals("认领必须回 OK", 0, receive(udp)[5] & 0xFF);

            // 跨过 3 个 claimTimeoutMS 窗口：未认领会话早就该被回收了，已认领的必须还在。
            Thread.sleep(3L * CLAIM_TIMEOUT_MS);
            assertSame("已认领的会话不能被 claimTimeoutMS 回收（那条分支的前半是 !isValidated()）",
                    session, udpSessionManager().sessionFor(peerOf(udp)));
            assertEquals("会话数必须还是 1", 1, transportManager.getRegisteredSessionCount());
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private UdpNettyEngine udpEngine() {
        for (AbstractTransportEngine engine : transportManager.getTransportEngines()) {
            if (engine instanceof UdpNettyEngine) {
                return (UdpNettyEngine) engine;
            }
        }
        throw new IllegalStateException("配置里有两个端点，但没建出 UDP 引擎");
    }

    private int tcpPort() {
        for (AbstractTransportEngine engine : transportManager.getTransportEngines()) {
            if (engine instanceof TCPNettyEngine) {
                return engine.getBoundPort();
            }
        }
        throw new IllegalStateException("配置里有两个端点，但没建出 TCP 引擎");
    }

    private UdpSessionManager udpSessionManager() {
        return udpEngine().getSessionManager();
    }

    private static DatagramSocket newClient() throws Exception {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        socket.setSoTimeout(5000);
        return socket;
    }

    private static InetSocketAddress peerOf(DatagramSocket client) {
        return new InetSocketAddress(client.getLocalAddress(), client.getLocalPort());
    }

    /**
     * 发一个"形状不完整"的数据报：它足够让服务端建会话（会话由源地址建立），
     * 又不会产生任何副作用（太短 → 窥探不到类型 → 在"未认领"那条分支被丢弃）。
     */
    private void sendBogusDatagram(DatagramSocket client) throws Exception {
        byte[] bogus = {0, 0, 0, 1};
        client.send(new DatagramPacket(bogus, bogus.length, new InetSocketAddress("127.0.0.1", udpPort)));
    }

    private static byte[] receive(DatagramSocket client) throws Exception {
        byte[] buffer = new byte[64];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        client.receive(packet);
        return java.util.Arrays.copyOf(packet.getData(), packet.getLength());
    }

    private void awaitRegisteredSessions(int expected, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RECLAIM_WAIT_SECONDS);
        while (transportManager.getRegisteredSessionCount() != expected) {
            if (System.nanoTime() > deadline) {
                fail(what + "：等 " + RECLAIM_WAIT_SECONDS + " 秒后会话数是 "
                        + transportManager.getRegisteredSessionCount() + "，期望 " + expected);
            }
            Thread.sleep(5);
        }
    }

    /** 等会话数掉到 {@code from} 以下并返回它；超时即失败（说明回收链路没动）。 */
    private int awaitSessionsBelow(int from) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RECLAIM_WAIT_SECONDS);
        while (transportManager.getRegisteredSessionCount() >= from) {
            if (System.nanoTime() > deadline) {
                fail("未认领的 UDP 会话在 " + RECLAIM_WAIT_SECONDS + " 秒内没有被回收"
                        + "（会话数还是 " + transportManager.getRegisteredSessionCount()
                        + "）：UdpSessionManager 没有覆写 validateTimeoutMS？");
            }
            Thread.sleep(5);
        }
        return transportManager.getRegisteredSessionCount();
    }

    private static void awaitValidated(UdpSessionImpl session) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RECLAIM_WAIT_SECONDS);
        while (!session.isValidated()) {
            if (System.nanoTime() > deadline) {
                fail("认领帧发出后 " + RECLAIM_WAIT_SECONDS + " 秒内会话仍未被置为已验证");
            }
            Thread.sleep(5);
        }
    }

    /** 认领帧：{@code [4字节长度][UDP_CLAIM][版本][16字节 token]}，独占一个数据报。 */
    private static byte[] claimFrame(byte[] token) {
        byte[] frame = new byte[UdpClaimRegistry.CLAIM_FRAME_BYTES];
        int length = UdpClaimRegistry.CLAIM_FRAME_BYTES - 4;
        frame[0] = (byte) (length >>> 24);
        frame[1] = (byte) (length >>> 16);
        frame[2] = (byte) (length >>> 8);
        frame[3] = (byte) length;
        frame[4] = MessageTypes.UDP_CLAIM;
        frame[5] = UdpClaimProtocol.VERSION;
        System.arraycopy(token, 0, frame, 6, token.length);
        return frame;
    }
}
