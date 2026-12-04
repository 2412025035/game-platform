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
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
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
import com.zyd.game.engine.session.SessionManager;
import com.zyd.game.engine.session.SessionManagerTestHooks;
import com.zyd.game.engine.session.SessionRequestLane;
import com.zyd.game.engine.transport.TransportManager;

/**
 * <b>D5</b>：认领把 UDP 会话绑到一条<b>可靠通道</b>会话上；那条会话一没，这条 UDP 会话就
 * 不能再用 —— 两层都要真的生效（事件 + 使用前校验）。
 *
 * <h2>为什么这条必须单独一个类（不能并进 {@code UdpTransportRoundTripTest}）</h2>
 * 它需要一份<b>不同的拓扑</b>：<b>两个 UDP 端点</b>，一个演"可靠通道"（R）、一个演"实时通道"（U）。
 * 单端点那份配置里"可靠会话"只能拿 UDP 会话自己凑（认领时绑定的是自己），
 * 于是"可靠会话关闭 → UDP 会话跟着关"这件事<b>无法观察</b>（关的是同一条会话）。
 *
 * <h2>为什么用 UDP 端点演"可靠通道"（诚实说明）</h2>
 * 真实拓扑是"TCP/WS 登录 → UDP 认领"，但测试树里<b>拿不到 TCP 会话的句柄</b>
 * （{@code TcpSessionManager} 没有"按对端地址查会话"这样的方法，UDP 侧有 {@code sessionFor}）。
 * 本用例要守的是"绑定与使用前校验"这套机制，它<b>与可靠通道是哪种传输无关</b> ——
 * 判据是"绑定里那条会话还在不在会话表里"（{@code TransportManager.getSession}）。
 * 用两个 UDP 端点反而更严格：绑定<b>跨引擎</b>（两个端点各是一个 {@code UdpSessionManager}），
 * 所以"按标识符跨引擎查会话"这条路是真的被走到了。
 *
 * <h2>它守的四件事（缺一不可）</h2>
 * <ul>
 *   <li><b>事件路径</b>：可靠会话关闭 → 订阅 {@code SessionCloseEvent} 后<b>立刻</b>关掉绑定它的
 *       UDP 会话（{@code UdpSessionManager.onReliableSessionClosed}）。去掉订阅 → 本用例第一条超时；</li>
 *   <li><b>使用前校验</b>（不变量兜底）：事件<b>还没跑</b>时（生产里对应"关服时事件被丢弃"），
 *       已认领会话的业务数据报必须<b>被丢 + 计数 + 关会话</b>。去掉那段校验 →
 *       第二条会收到心跳响应（业务照常通行）；</li>
 *   <li><b>不做反向</b>：UDP 会话消失不该影响可靠会话（玩家不该因此掉线）；</li>
 *   <li><b>签发会话没了票也就作废</b>：可靠会话关闭后，它签发的、还没用的票必须认领不上 ——
 *       这条同时守住"传输层真的把判据注入了登记表"（{@code TransportManager.wireClaimLiveness}），
 *       而那是唯一一处接线。</li>
 * </ul>
 *
 * <h2>怎么把"事件被丢"这件事稳定复现出来</h2>
 * 会话事件与消息走的是<b>同一条 actor 通道</b>（{@code SessionRequestLane.submitNonCritical} 用的
 * 就是 {@code sessionIdKey}）。所以第二条用例先往"可靠会话"的通道上塞一个阻塞任务，
 * 再关那条会话：会话本身被正常关闭、从会话表里摘掉，而<b>事件排在阻塞任务后面</b> ——
 * 于是"归属已经没了、事件还没被执行"这个状态可以被确定地观察到。
 * <b>阻塞任务必须在 {@code finally} 里放行</b>：那条通道是进程级的，留着会阻塞后续用例。
 *
 * <h2>敏感性验证（1:1，实测）</h2>
 * <ul>
 *   <li>去掉 {@code UdpSessionManager.onReliableSessionClosed} 的 {@code @Subscribe}
 *       （或整个订阅）→ {@link #reliableSessionClosingClosesTheBoundUdpSession} 超时失败；</li>
 *   <li>去掉 {@code UdpInboundHandler} 里的 {@code isReliableSessionAlive} 那段 →
 *       {@link #businessDatagramIsDroppedWhenTheEventHasNotRunYet} 收到心跳响应（业务通行）；</li>
 *   <li>去掉 {@code TransportManager.wireClaimLiveness} 那一句 →
 *       {@link #aTicketIssuedByAClosedReliableSessionCanNoLongerBeClaimed} 认领成功（应为 EXPIRED）；</li>
 *   <li>去掉 {@code UdpSessionManager.bindToReliableSession} 里"先摘旧键"那两行 →
 *       {@link #rebindingToANewReliableSessionKeepsTheSessionUsable} 失败
 *       （旧归属关闭时把已经改绑的 UDP 会话误关）。</li>
 * </ul>
 *
 * <h2>不覆盖整条引擎命令链</h2>
 * 与同包其它用例同一理由：只跑"配置 → 处理器表 → 传输引擎"三段（整条链会写状态文件、
 * 关掉进程级 actor runtime，污染同 JVM 的其它用例）。
 */
public class UdpSessionBindingTest {

    /** 心跳的消息类型（协议里的 1 字节类型字段）。 */
    private static final byte PING_PONG = EMessageHandler.PING_PONG.type;

    /** 认领应答的结果码（与 {@code UdpClaimProtocol.resultCode} 的映射一致，这里手写数值当契约）。 */
    private static final int ACK_OK = 0;

    private static final int ACK_EXPIRED = 2;

    /**
     * 认领窗口（毫秒）。取 60 秒是刻意的：本用例观察的是"可靠通道没了"这条链，
     * 不想让"未认领会话被回收"（默认 5 秒）掺进来 —— 它有自己的用例
     * （{@code UdpUnclaimedSessionReclaimTest}）。
     */
    private static final int CLAIM_TIMEOUT_MS = 60000;

    /** 单次网络等待上限：真实往返，给足余量但不至于挂死。 */
    private static final int WAIT_MS = 5000;

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;
    private TransportManager transportManager;

    @Before
    public void startEngineWithTwoUdpEndpoints() throws Throwable {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-binding-base");
        Path workspaceDir = Files.createTempDirectory("engine-binding-workspace");
        Path protoDir = Files.createTempDirectory("engine-binding-proto");
        // 真的 proto 测试样例（不是空目录）：心跳处理器要经 CmdPb 编解码往返一次。
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                "tcpInByteNumLimit: 4096",
                "session:",
                // 空闲那两项放到很大：本用例观察的不是空闲踢人（它有自己的用例）
                "  idleStartTimeS: 36000",
                "  idleEventPeriodMS: 600000",
                "  idleKickoutTimeS: 72000",
                ""), StandardCharsets.UTF_8);
        // 两个 UDP 端点：第 0 个演"可靠通道"，第 1 个演"实时通道"。
        // 端口都写 0 → OS 分配，用例之间不抢端口。
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    udp:",
                "      claimTimeoutMS: " + CLAIM_TIMEOUT_MS,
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
        // 必须用【引擎自己持有的】那个 TransportManager：回包走的是
        // GameServerEngine.sendResponse → 该实例（自己 new 一个的话回包会打到空列表上）。
        transportManager = engine.getTransportManager();
        transportManager.execute();
        assertTrue("两个 UDP 端点都必须绑到 OS 分配的端口",
                reliablePort() > 0 && realtimePort() > 0);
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
     * 可靠会话关闭 → <b>事件</b>把绑定它的 UDP 会话一起关掉（D5 的加速那一层）。
     * <p>
     * 关掉之后对端再发数据报会建<b>新</b>会话（未认领）—— 也就是说"归属没了"这件事
     * 在客户端侧的表现是"要重新登录认领"，而不是"偶发丢包"。
     */
    @Test
    public void reliableSessionClosingClosesTheBoundUdpSession() throws Exception {
        DatagramSocket reliable = newClient();
        DatagramSocket realtime = newClient();
        try {
            UdpSessionImpl r = createSession(reliable, reliablePort());
            UdpSessionImpl u = createSession(realtime, realtimePort());
            assertEquals("前提：认领必须成功", ACK_OK, claim(realtime, realtimePort(), registry().issue(r)));
            assertEquals("前提：UDP 会话的归属就是那条可靠会话",
                    r.getSessionIdKey().intValue(), u.getClaimedReliableSessionIdKey());

            reliableManager().closeSessionAsync(r, SessionCloseReason.REMOTE_CLOSED, 0);
            awaitClosed("可靠会话", reliableManager(), r);
            awaitClosed("绑定它的 UDP 会话", realtimeManager(), u);

            assertEquals("这条路径上不该有任何数据报被丢（被丢说明走的是使用前校验那条兜底路径）",
                    0, realtimeManager().droppedOrphanedDatagrams());
            awaitSessionCount(0, "两条会话都该关掉");
        } finally {
            reliable.close();
            realtime.close();
        }
    }

    /**
     * <b>事件还没跑</b>时，已认领会话的业务数据报必须被丢 + 计数 + 关会话（D5 的不变量兜底）。
     * <p>
     * 生产里对应"关服时会话事件被丢弃"（{@code submitNonCritical}）—— 那种情况下若没有这条
     * 现查，玩家已经离线而 UDP 会话仍然能发业务消息，正是 D5 要避免的那条 fail-open。
     * <p>
     * <b>怎么稳定复现"事件还没跑"</b>：见类注释 —— 往可靠会话的 actor 通道上塞一个阻塞任务，
     * 事件就排在它后面。
     */
    @Test
    public void businessDatagramIsDroppedWhenTheEventHasNotRunYet() throws Exception {
        DatagramSocket reliable = newClient();
        DatagramSocket realtime = newClient();
        CountDownLatch releaseLane = new CountDownLatch(1);
        try {
            UdpSessionImpl r = createSession(reliable, reliablePort());
            UdpSessionImpl u = createSession(realtime, realtimePort());
            assertEquals(ACK_OK, claim(realtime, realtimePort(), registry().issue(r)));

            // 占住可靠会话的 actor 通道：会话事件排在【同一条】通道上，于是它不会被执行。
            SessionRequestLane.submitCritical(r.getSessionIdKey(), () -> awaitQuietly(releaseLane));
            reliableManager().closeSessionAsync(r, SessionCloseReason.REMOTE_CLOSED, 0);
            awaitClosed("可靠会话", reliableManager(), r);

            assertFalse("前提：UDP 会话此刻还是活的（事件还没跑）", u.isClosed());
            long droppedBefore = realtimeManager().droppedOrphanedDatagrams();
            assertNoApplicationReply(realtime, realtimePort(), pingFrame(),
                    "归属已经不在了的会话不能发业务消息（哪怕事件还没送到）");
            awaitDroppedOrphaned(droppedBefore + 1);
            awaitClosed("那条 UDP 会话", realtimeManager(), u);
        } finally {
            releaseLane.countDown();
            reliable.close();
            realtime.close();
        }
    }

    /** <b>不做反向</b>：UDP 会话消失（实时通道断了）不该影响可靠会话 —— 玩家不该因此掉线。 */
    @Test
    public void closingTheUdpSessionDoesNotTouchTheReliableSession() throws Exception {
        DatagramSocket reliable = newClient();
        DatagramSocket realtime = newClient();
        try {
            UdpSessionImpl r = createSession(reliable, reliablePort());
            UdpSessionImpl u = createSession(realtime, realtimePort());
            assertEquals(ACK_OK, claim(realtime, realtimePort(), registry().issue(r)));

            realtimeManager().closeSessionAsync(u, SessionCloseReason.REMOTE_CLOSED, 0);
            awaitClosed("UDP 会话", realtimeManager(), u);

            assertSame("UDP 是实时通道，它消失不该让玩家掉线（可靠会话必须原样还在）",
                    r, reliableManager().sessionFor(peerOf(reliable)));
            awaitSessionCount(1, "只剩可靠会话");
        } finally {
            reliable.close();
            realtime.close();
        }
    }

    /**
     * <b>签发它的可靠会话已经关闭</b> → 那张票认领不上（{@code EXPIRED}），会话也不会被置成已验证。
     * <p>
     * 这条同时是"判据真的被注入了"的守卫：注入点是
     * {@code TransportManager.wireClaimLiveness}（唯一一处），把它删掉后本用例会认领成功。
     * <p>
     * <b>为什么判 {@code EXPIRED} 而不是新开一个结果码</b>：客户端要做的动作与"票过期"完全相同
     * （重新登录拿新票）；新码只会让老客户端把它读成未知结果。
     */
    @Test
    public void aTicketIssuedByAClosedReliableSessionCanNoLongerBeClaimed() throws Exception {
        DatagramSocket reliable = newClient();
        DatagramSocket realtime = newClient();
        try {
            UdpSessionImpl r = createSession(reliable, reliablePort());
            UdpSessionImpl u = createSession(realtime, realtimePort());
            byte[] ticket = registry().issue(r);

            reliableManager().closeSessionAsync(r, SessionCloseReason.REMOTE_CLOSED, 0);
            awaitClosed("可靠会话", reliableManager(), r);

            assertEquals("签发它的会话已经没了，这张票必须失效（否则客户端拿到一条用不了的 UDP 会话）",
                    ACK_EXPIRED, claim(realtime, realtimePort(), ticket));
            assertFalse("被拒的认领不能把会话置成已验证", u.isValidated());
        } finally {
            reliable.close();
            realtime.close();
        }
    }

    /**
     * 同一条 UDP 会话<b>改绑</b>到新的可靠会话（客户端重登后换了一张票、但源端口没变）之后，
     * <b>旧</b>归属的关闭不能把它误关 —— 它此刻属于新的那条。
     * <p>
     * 这条 1:1 守住 {@code UdpSessionManager.bindToReliableSession} 里"先摘旧键"那两行：
     * 少了它们，反向索引里会同时留着"旧键 → 本会话"，于是旧会话关闭时把正在服务的会话关掉 ——
     * 现象是"重登之后偶发掉线"，而且只在旧会话恰好后关闭时出现。
     */
    @Test
    public void rebindingToANewReliableSessionKeepsTheSessionUsable() throws Exception {
        DatagramSocket firstReliable = newClient();
        DatagramSocket secondReliable = newClient();
        DatagramSocket realtime = newClient();
        CountDownLatch releaseLane = new CountDownLatch(1);
        try {
            UdpSessionImpl r1 = createSession(firstReliable, reliablePort());
            UdpSessionImpl r2 = createSession(secondReliable, reliablePort());
            UdpSessionImpl u = createSession(realtime, realtimePort());

            assertEquals(ACK_OK, claim(realtime, realtimePort(), registry().issue(r1)));
            assertEquals(ACK_OK, claim(realtime, realtimePort(), registry().issue(r2)));
            assertEquals("改绑之后归属必须是新的那条", r2.getSessionIdKey().intValue(),
                    u.getClaimedReliableSessionIdKey());

            // 占住旧归属的 actor 通道：会话事件排在【同一条】通道上，于是放行 + 等屏障之后，
            // 就能确定"那条事件已经处理过了"（否则断言会跑在事件之前，缺陷测不出来）。
            SessionRequestLane.submitCritical(r1.getSessionIdKey(), () -> awaitQuietly(releaseLane));
            reliableManager().closeSessionAsync(r1, SessionCloseReason.REMOTE_CLOSED, 0);
            awaitClosed("旧归属", reliableManager(), r1);
            releaseLane.countDown();
            awaitLaneBarrier(r1.getSessionIdKey());

            assertFalse("旧归属关闭不能把已经改绑的会话关掉", u.isWillClose());
            send(realtime, realtimePort(), pingFrame());
            assertEquals("改绑之后业务消息必须照常通行", PING_PONG, typeOf(receive(realtime)));
        } finally {
            releaseLane.countDown();
            firstReliable.close();
            secondReliable.close();
            realtime.close();
        }
    }

    // ------------------------------------------------------------------
    // 客户端与断言工具（真实 java.net.DatagramSocket，不用 Netty）
    // ------------------------------------------------------------------

    private static DatagramSocket newClient() throws Exception {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        socket.setSoTimeout(WAIT_MS);
        return socket;
    }

    private static InetSocketAddress peerOf(DatagramSocket client) {
        return new InetSocketAddress(client.getLocalAddress(), client.getLocalPort());
    }

    /**
     * 建出这个对端在<b>指定端点</b>上的会话并返回句柄（<b>未认领</b>）。
     * <p>
     * 先发一个形状不完整的数据报：它足够让服务端建会话（会话由源地址建立），又不会产生任何
     * 副作用（太短 → 窥探不到类型 → 在"未认领"那条分支被丢弃）。然后轮询会话表 ——
     * 服务端处理是异步的，而这条路径<b>没有应答可等</b>。
     */
    private UdpSessionImpl createSession(DatagramSocket client, int port) throws Exception {
        send(client, port, new byte[]{0, 0, 0, 1});
        InetSocketAddress peer = peerOf(client);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            UdpSessionImpl session = managerOf(port).sessionFor(peer);
            if (session != null) {
                return session;
            }
            if (System.nanoTime() > deadline) {
                fail("5 秒内没能为 " + peer + " 在端口 " + port + " 上建出会话（服务端没处理那个数据报？）");
            }
            Thread.sleep(5);
        }
    }

    /**
     * 发一个认领帧并读回应答，返回结果码。
     * <p>
     * 认领帧<b>一定</b>有应答（成功失败都有），所以"收到什么"本身就是断言材料。
     */
    private int claim(DatagramSocket client, int port, byte[] ticket) throws Exception {
        send(client, port, claimFrame(ticket));
        byte[] ack = receive(client);
        assertEquals("认领应答必须是 " + UdpClaimProtocol.ACK_FRAME_BYTES + " 字节的 UDP_CLAIM_ACK 帧，"
                        + "实际收到 " + ack.length + " 字节",
                UdpClaimProtocol.ACK_FRAME_BYTES, ack.length);
        assertEquals("认领应答的类型必须是 UDP_CLAIM_ACK", MessageTypes.UDP_CLAIM_ACK, typeOf(ack));
        return ack[5] & 0xFF;
    }

    /**
     * 发一个数据报，并断言在 {@code SO_TIMEOUT} 内<b>没有应用层应答</b>（丢弃路径的判据）。
     * <p>
     * 两种"没收到"都要接受：{@link SocketTimeoutException}（正常）与
     * {@link java.net.PortUnreachableException}（Windows 上可能收到 ICMP 端口不可达）——
     * 两者都证明"没有应用层应答"。
     */
    private void assertNoApplicationReply(DatagramSocket client, int port, byte[] frame, String what)
            throws Exception {
        int originalTimeout = client.getSoTimeout();
        client.setSoTimeout(500);
        try {
            send(client, port, frame);
            byte[] unexpected = receive(client);
            fail(what + "，却收到 " + unexpected.length + " 字节");
        } catch (SocketTimeoutException expected) {
            // 预期：丢弃，不回应答
        } catch (java.net.PortUnreachableException expected) {
            // 同上：ICMP 端口不可达同样证明"没有应用层应答"
        } finally {
            client.setSoTimeout(originalTimeout);
        }
    }

    /**
     * 等"归属可靠会话已不在"的计数达到期望值（有上限，不会挂死）。
     * <p>
     * <b>为什么必须等而不是立刻断言</b>：入站处理在 Netty 线程上跑，而上面那条
     * "没有应答"的断言只是等满了 {@code SO_TIMEOUT}（回环上远早于处理完成就可能超时）——
     * 立刻断言会变成"处理之前测的"。
     */
    private void awaitDroppedOrphaned(long expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (realtimeManager().droppedOrphanedDatagrams() != expected) {
            if (System.nanoTime() > deadline) {
                fail("5 秒内「归属已不在」的计数没到 " + expected + "，实际 "
                        + realtimeManager().droppedOrphanedDatagrams()
                        + "（使用前校验没生效？数据报被正常处理了？）");
            }
            Thread.sleep(5);
        }
    }

    /**
     * 等一个会话被真正关掉（有上限，不会挂死）。
     * <p>
     * <b>为什么必须等</b>：{@code closeSessionAsync} 只是把会话放进待关闭队列，
     * 真正摘表由会话处理任务按 {@code SESSION_PROCESS_TASK_SCHEDULER_PERIOD_MS}（500ms）的周期执行。
     * "关掉之后端点还能不能服务"这类断言<b>必须等关完再看</b>，否则测的是"关之前"。
     * <p>
     * <b>为什么每一轮都主动推进一次关闭队列</b>（2026-12-03）：只等时钟的话，机器被压满时
     * 那个<b>单线程</b>调度器可能 5 秒都轮不到一次 tick —— 全量回归里实测假红过一次
     * （单独重跑 5/5 绿，26.8 秒）。这里直接调用生产上同一段 {@code closeSession()}，
     * 让「直接排队的关闭」立刻完成；剩下的等待只覆盖「关闭事件经 lane 派发」的级联路径。
     */
    private static void awaitClosed(String what, SessionManager manager, UdpSessionImpl session)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!session.isClosed()) {
            SessionManagerTestHooks.drainPendingSessionCloses(manager);
            if (session.isClosed()) {
                return;
            }
            if (System.nanoTime() > deadline) {
                fail(what + " 在 15 秒内没有被真正关掉（已主动推进关闭队列；"
                        + "仍未关闭说明关闭链路断了）");
            }
            Thread.sleep(10);
        }
    }

    /**
     * 屏障：往这条会话的 actor 通道排一个任务并等它跑完。
     * <p>
     * 同一条通道是 FIFO 的，而会话事件也走这条通道（{@code SessionRequestLane.submitNonCritical}
     * 用的就是 {@code sessionIdKey}）—— 所以"屏障任务跑完了"意味着"之前排进这条通道的会话事件
     * 都已经处理过了"。用它把"事件还没跑"这个竞态挡在断言之外。
     * <p>
     * <b>前提</b>：调用方必须保证事件是在屏障<b>之前</b>排进去的（见
     * {@link #rebindingToANewReliableSessionKeepsTheSessionUsable}：先占住通道、再关会话）。
     */
    private static void awaitLaneBarrier(int sessionIdKey) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        SessionRequestLane.submitCritical(sessionIdKey, done::countDown);
        assertTrue("actor 通道的屏障任务没有在 5 秒内跑完（通道被挂住了？）",
                done.await(5, TimeUnit.SECONDS));
    }

    /** 阻塞当前（actor）线程直到放行；只用于"占住通道"这种测试手法，异常按中断处置。 */
    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void awaitSessionCount(int expected, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (transportManager.getRegisteredSessionCount() != expected) {
            if (System.nanoTime() > deadline) {
                fail(what + "：等 5 秒后会话数是 " + transportManager.getRegisteredSessionCount()
                        + "，期望 " + expected);
            }
            Thread.sleep(10);
        }
    }

    private UdpClaimRegistry registry() {
        UdpClaimRegistry registry = transportManager.getUdpClaimRegistry();
        assertNotNull("配了 UDP 端点就必须有认领凭证登记表", registry);
        return registry;
    }

    private UdpSessionManager managerOf(int port) {
        for (UdpNettyEngine udpEngine : udpEngines()) {
            if (udpEngine.getBoundPort() == port) {
                return udpEngine.getSessionManager();
            }
        }
        throw new IllegalStateException("没有端点绑在端口 " + port + " 上");
    }

    private UdpNettyEngine[] udpEngines() {
        return transportManager.getTransportEngines().toArray(new UdpNettyEngine[0]);
    }

    private int reliablePort() {
        return udpEngines()[0].getBoundPort();
    }

    private int realtimePort() {
        return udpEngines()[1].getBoundPort();
    }

    private UdpSessionManager reliableManager() {
        return managerOf(reliablePort());
    }

    private UdpSessionManager realtimeManager() {
        return managerOf(realtimePort());
    }

    /** 一个心跳帧：{@code [4字节长度=1][1字节类型]}，空消息体。 */
    private static byte[] pingFrame() {
        return new byte[]{0, 0, 0, 1, PING_PONG};
    }

    /** 一个形状完整的认领帧：{@code [4字节长度=18][类型=UDP_CLAIM][版本][16字节 token]}。 */
    private static byte[] claimFrame(byte[] token) {
        assertEquals("token 必须是 " + UdpClaimRegistry.TOKEN_BYTES + " 字节",
                UdpClaimRegistry.TOKEN_BYTES, token.length);
        byte[] frame = new byte[UdpClaimRegistry.CLAIM_FRAME_BYTES];
        writeInt(frame, 0, UdpClaimRegistry.CLAIM_FRAME_BYTES - 4);
        frame[4] = MessageTypes.UDP_CLAIM;
        frame[5] = UdpClaimProtocol.VERSION;
        System.arraycopy(token, 0, frame, 6, token.length);
        return frame;
    }

    private static void send(DatagramSocket client, int port, byte[] frame) throws Exception {
        client.send(new DatagramPacket(frame, frame.length, new InetSocketAddress("127.0.0.1", port)));
    }

    private static byte[] receive(DatagramSocket client) throws Exception {
        byte[] buffer = new byte[8192];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        client.receive(packet);
        return Arrays.copyOf(packet.getData(), packet.getLength());
    }

    /** 响应帧 {@code [4字节长度][1字节类型][body]} 的类型字节。 */
    private static int typeOf(byte[] frame) {
        assertTrue("响应帧至少要装下 4 字节长度前缀 + 1 字节类型，实际 " + frame.length, frame.length >= 5);
        return frame[4] & 0xFF;
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }
}
