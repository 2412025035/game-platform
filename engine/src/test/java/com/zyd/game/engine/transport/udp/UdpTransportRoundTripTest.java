package com.zyd.game.engine.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
import java.util.Arrays;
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

/**
 * <b>端到端</b>：真实的 {@link DatagramSocket} 客户端 ↔ {@link UdpNettyEngine}，
 * 用真实数据报跑通心跳往返、会话模型、分帧约定与接收缓冲。
 *
 * <p>
 * <b>为什么必须有这一条</b>：{@code TransportEngineSelectionTest} 只证明"配置被读到、
 * 引擎被创建成对的类"—— 它<b>不绑端口、不发一个字节</b>。而 UDP 这条路上真正会错的
 * 全是"只有跑起来才看得见"的东西：接收缓冲不够（大消息被内核静默截断）、
 * 关会话误关共享 Channel（随机掉线）、<b>坏数据报被当成"关会话"的理由</b>（伪造源地址一条包
 * 就能踢人，D8）、一条 DatagramChannel 的会话与对端地址不是一对一。所以这里全部用真实数据报验收。
 *
 * <p>
 * <b>覆盖范围（不要高估）</b>：
 * <ul>
 * <li><b>覆盖</b>：心跳请求-响应往返；同一对端连发两个数据报只建 1 个会话；
 * 两个不同对端建 2 个会话；<b>半截帧 / 非法长度前缀 → 只丢那个数据报、不关会话</b>
 * （D8；且同一会话的下一个合法帧照常被服务）；<b>坏包不能把受害者踢下线</b>
 * （三种坏数据报之后合法请求仍通）；"正在关闭的会话不会再被发出去"这条不变量；
 * <b>一个 3005 字节的数据报不被截断</b>（这条 1:1 守住 {@code FixedRecvByteBufAllocator}）；
 * 引擎回滚后端口不再响应；
 * <b>登录上报（{@code completeLogin}）置已验证 + 签发可认领的凭证</b>；
 * <b>认领的校验与应答</b>（成功 / {@code BAD_TOKEN} / {@code ALREADY_USED} / {@code BAD_VERSION} /
 * 形状不对 → 丢弃）；<b>未认领会话的业务消息被整包丢弃且会话不被关</b>。</li>
 * <li><b>不覆盖</b>：丢包/乱序/重复（裸 UDP 本来就没有这些保证，用例里也复现不出来）；
 * 空闲检测踢人与"未认领会话的回收超时"（{@code udp.claimTimeoutMS} 生效需要单独配一份引擎，
 * 由 {@code UdpUnclaimedSessionReclaimTest} 覆盖）；被连接数 / IP 名单拒绝
 * （走的是 {@code checkSession} 同一份实现）。</li>
 * <li><b>不覆盖整条引擎命令链</b>（{@code engine.start()}）：这里只跑
 * "配置 → 处理器表 → 传输引擎"三段，与 {@code MultiTransportServeTest} 同一个理由
 * （整条链会写状态文件、关掉进程级 actor runtime，污染同 JVM 的其它用例）。</li>
 * </ul>
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：
 * <ul>
 * <li>去掉 {@code NettyDatagramTransportEngine.bind()} 里的
 * {@code FixedRecvByteBufAllocator} → {@link #datagramLargerThan2048BytesIsNotTruncated} 失败
 * （Netty 的 DatagramChannel 默认只收 2048 字节，多出的被静默丢弃）；</li>
 * <li>{@code UdpSessionImpl.closeTransport()} 改成 {@code channel.close()} →
 * {@link #twoDifferentPeersGetTwoSessions} 失败（关掉第一个对端的会话会把整条
 * DatagramChannel 关掉，第二个对端收不到响应）；</li>
 * <li>{@code UdpSessionManager.isUsable} 去掉 {@code isWillClose} 这一半 →
 * {@link #aSessionThatIsClosingIsNeverHandedOutAgain} 失败
 * （正在关闭的会话被原样发出去，对端下一个数据报被丢进它，收不到响应）；</li>
 * <li>{@code UdpSessionManager.onSessionClosed} 改成无条件 {@code remove(peer)} →
 * {@link #aSessionThatIsClosingIsNeverHandedOutAgain} 最后两条断言失败
 * （摘旧会话时把刚建好的新会话一起删掉）；</li>
 * <li>{@code GameServerEngine.completeLogin} 去掉 {@code session.setValidated()} →
 * {@link #completeLoginValidatesTheSessionAndIssuesAClaimableTicket} 失败；</li>
 * <li>{@code UdpClaimRegistry.claim} 恒返回 {@code OK}（去掉 token 校验）→
 * {@link #aForgedTicketIsRejectedWithBadToken} 与
 * {@link #replayingTheSameTicketIsRejectedWithAlreadyUsed} 失败；</li>
 * <li>去掉"未认领 → 整包丢弃"那段 → {@link #businessDatagramOnAnUnclaimedSessionIsDropped}
 * 失败（未认领会话的心跳被正常处理并回包）；</li>
 * <li>去掉版本校验（不比较 {@code versionOf}）→
 * {@link #aClaimFrameWithAnUnsupportedVersionIsRejectedWithBadVersion} 失败
 * （v2 的帧被按 v1 静默处理并认领成功）；</li>
 * <li><b>D8（2026-10-19）</b>：把 {@code dispatchFramesOnly} 换回 {@code feedAndDispatch}
 * （= 还原"跨数据报累积"）→
 * {@link #aPartialDatagramIsDroppedWithoutClosingTheSession} 失败（半截帧吞掉了下一个完整帧）；
 * 再把半截帧分支改回 {@code closeSessionAsync(..., UDP_PARTIAL_DATAGRAM, 0)}（= 还原旧实现的整对行为）
 * → {@link #forgedBadBytesCannotTakeDownTheVictimSession} 也失败；
 * 把 catch 改回 {@code closeSessionAsync(..., READ_EXCEPTION, 0)} →
 * {@link #anIllegalLengthPrefixIsDroppedWithoutClosingTheSession} 失败。
 * <b>注意"只做一半"会假通过</b>：只还原累积器、不还原"关会话"时，
 * {@code forgedBadBytes...} 实测<b>会通过</b> —— 脏字节恰好拼出一个"合法"帧，ping 处理器照常回包。
 * 这正是污染最危险的形态：<b>响应来自错误的数据</b>。</li>
 * </ul>
 * 前三条都<b>必须等异步关闭真正完成</b>才有意义（见 {@link #awaitClosed}）——
 * 不等就变成"关之前测的"，注入缺陷也会通过。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；每个用例各自起一个引擎（{@code @Before}）并在
 * {@code @After} 里回滚（传输层 → 处理器表），端口用 {@code 0}（OS 分配）所以不抢端口。
 * 客户端是 {@link DatagramSocket}（阻塞式），每次等待都有 {@code SO_TIMEOUT} 上限，
 * 不会挂死。
 */
public class UdpTransportRoundTripTest {

    /** 心跳的消息类型（协议里的 1 字节类型字段）。 */
    private static final byte PING_PONG = EMessageHandler.PING_PONG.type;

    /**
     * 认领应答的结果码（与 {@code UdpClaimProtocol.resultCode} 的映射一致）。
     * <p>
     * 刻意<b>手写数值</b>而不是调 {@code UdpClaimProtocol.resultCode(...)}：那样"映射被改错"
     * 时用例会跟着一起错（断言与实现同源 = 测不到）。这两个数字是<b>线上契约</b>，
     * 应该由用例独立钉住。
     */
    private static final int ACK_OK = 0;

    private static final int ACK_BAD_TOKEN = 1;

    private static final int ACK_ALREADY_USED = 3;

    private static final int ACK_BAD_VERSION = 4;

    /** 单次网络等待上限：真实往返，给足余量但不至于挂死。 */
    private static final int WAIT_MS = 5000;

    /**
     * 大消息用例的消息体长度。
     * <p>
     * 取值判据：<b>必须 > 2048</b>（Netty 的 DatagramChannel 默认接收上限，
     * 见 {@code NettyDatagramTransportEngine} 的类注释），且 4 + 1 + 它 <b>≤
     * 本用例 {@code engine.yaml} 里的 {@code tcpInByteNumLimit}（4096）</b>，
     * 否则会被分帧逻辑当成非法帧长。
     */
    private static final int LARGE_BODY_BYTES = 3000;

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    private GameServerEngine engine;
    private TransportManager transportManager;
    private int udpPort;

    @Before
    public void startUdpEngine() throws Throwable {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);

        Path baseDir = Files.createTempDirectory("engine-udp-base");
        Path workspaceDir = Files.createTempDirectory("engine-udp-workspace");
        Path protoDir = Files.createTempDirectory("engine-udp-proto");
        // 真的 proto 测试样例（不是空目录）：处理器表执行时会启动 CmdPb 处理器，
        // 而它们要读 proto 资源路径（没配就是启动期失败）。
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                // 4096 让"自动接收上限"= 4 + 4096 = 4100，既能装下大消息用例的 3005 字节，
                // 又不至于像默认的 65536 那样每次读都分配 64KB。
                "tcpInByteNumLimit: 4096",
                ""), StandardCharsets.UTF_8);
        // 故意【不写】udp 块：走"自动值"这条最常被用到的路（显式取值与非法取值由
        // TransportEngineSelectionTest 覆盖）。
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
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
        // 必须用【引擎自己持有的】那个 TransportManager：处理器回包走的是
        // GameServerEngine.sendResponse → 该实例（自己 new 一个的话回包会打到空列表上）。
        transportManager = engine.getTransportManager();
        transportManager.execute();
        udpPort = transportManager.getTransportEngines().get(0).getBoundPort();
        assertTrue("UDP 引擎必须绑到 OS 分配的端口，实际=" + udpPort, udpPort > 0);
    }

    @After
    public void stopUdpEngine() {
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

    /** 心跳往返：一个数据报进，一个数据报出，并建出 1 个会话。 */
    @Test
    public void pingPongRoundTripOverUdp() throws Exception {
        DatagramSocket client = newClient();
        try {
            claim(client);
            send(client, pingFrame());
            assertEquals("UDP 上必须真的能往返心跳", PING_PONG, typeOf(receive(client)));
            assertEquals("一个对端 = 一个会话", 1, transportManager.getRegisteredSessionCount());
        } finally {
            client.close();
        }
    }

    /** 同一个对端连发两个数据报：只建 1 个会话（会话由源地址决定，不是每包一个）。 */
    @Test
    public void twoDatagramsFromTheSamePeerShareOneSession() throws Exception {
        DatagramSocket client = newClient();
        try {
            claim(client);
            send(client, pingFrame());
            assertEquals(PING_PONG, typeOf(receive(client)));
            send(client, pingFrame());
            assertEquals(PING_PONG, typeOf(receive(client)));
            assertEquals("同一个对端地址只对应一个会话", 1, transportManager.getRegisteredSessionCount());
        } finally {
            client.close();
        }
    }

    /**
     * 两个不同对端：2 个会话，<b>且关掉其中一个对端的会话不会影响另一个</b>。
     * <p>
     * 后半句才是这条用例的真正价值：UDP 的会话与 Channel 不是一对一，
     * 若 {@code UdpSessionImpl.closeTransport()} 真的去关 Channel（或某个路径误关共享 Channel），
     * 关掉一个对端的会话就会把整个端点关掉 —— 现象是"随机掉线"。
     * 所以这里<b>等那个会话真的关完</b>再断言另一个对端仍然能收响应（不等就测不到：
     * 关是异步的，紧接着发的话可能赶在 Channel 被关之前）。
     */
    @Test
    public void twoDifferentPeersGetTwoSessions() throws Exception {
        DatagramSocket first = newClient();
        DatagramSocket second = newClient();
        try {
            claim(first);
            claim(second);
            send(first, pingFrame());
            assertEquals(PING_PONG, typeOf(receive(first)));
            send(second, pingFrame());
            assertEquals(PING_PONG, typeOf(receive(second)));
            assertEquals("两个对端地址 = 两个会话", 2, transportManager.getRegisteredSessionCount());

            // 再回到第一个对端：它必须还在服务
            send(first, pingFrame());
            assertEquals("第一个对端不能被第二个对端的加入影响", PING_PONG, typeOf(receive(first)));

            // 关掉第一个对端的会话（真实路径：空闲踢人 / 关服 / 读异常都汇到这一个方法）
            UdpSessionManager sessionManager = udpSessionManager();
            UdpSessionImpl firstSession = sessionManager.sessionFor(peerOf(first));
            assertNotNull("第一个对端必须有会话", firstSession);
            sessionManager.closeSessionAsync(firstSession, SessionCloseReason.REMOTE_CLOSED, 0);
            awaitClosed("第一个对端的会话", firstSession);

            // 关完一个会话之后，共享的 DatagramChannel 必须还活着
            send(second, pingFrame());
            assertEquals("关掉一个对端的会话不能把整个端点关掉（那会断掉所有玩家）",
                    PING_PONG, typeOf(receive(second)));

            // 裸 UDP 没有"断开"信号，会话回收只体现在表里：第一个对端再发就是新会话
            // （新会话是未认领的，所以要先重新认领才收得到业务响应）。
            claim(first);
            send(first, pingFrame());
            assertEquals("会话被回收之后，同一个对端再发必须能建出新会话",
                    PING_PONG, typeOf(receive(first)));
        } finally {
            first.close();
            second.close();
        }
    }

    /**
     * <b>半截帧只丢这个数据报，不关会话</b>（D8，2026-10-19 改）：紧接着发的完整帧
     * <b>同一条会话</b>就能收到响应，不需要重新认领。
     * <p>
     * <b>为什么"不关会话"是安全要求而不是宽容</b>：UDP 的会话由<b>源地址</b>决定、源地址
     * <b>可以伪造</b> —— 于是"一条坏数据报 → 关会话"就等于<b>任何人一条包就能踢掉任意在线玩家</b>
     * （engine 文档 §二十·八）。改造后累积器就是数据报本身，坏字节不跨数据报留存，
     * 所以"丢弃这个数据报"就是完整的处置。
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：把 {@code UdpInboundHandler} 的
     * {@code dispatchFramesOnly} 换回 {@code feedAndDispatch}（= 还原跨数据报累积）→
     * 本用例在"必须能收到响应"处失败：半截帧留在累积器里，下一个完整帧被拼进那个半截帧，
     * 于是既没有响应、还会再关一次会话（客户端看到的是"重连后第一包丢失"）。
     */
    @Test
    public void aPartialDatagramIsDroppedWithoutClosingTheSession() throws Exception {
        DatagramSocket client = newClient();
        try {
            claim(client);
            UdpSessionImpl session = udpSessionManager().sessionFor(peerOf(client));
            assertNotNull("前提：已认领的会话必须能拿到句柄", session);
            long droppedBefore = udpSessionManager().droppedMalformedDatagrams();

            // 长度前缀说 10 字节，实际只给了 1 字节（类型）→ 半截帧
            send(client, new byte[]{0, 0, 0, 10, PING_PONG});
            // 紧接着发一个完整帧：同一会话必须照常服务。
            // 若旧实现（跨数据报累积 + 关会话）还在，这个数据报要么被追加到那 5 个残留字节后面
            // （解析不出完整帧），要么落在已经关掉的会话上 —— 两种都收不到响应。
            send(client, pingFrame());
            assertEquals("半截帧只该丢那个数据报：同一会话的下一个完整帧必须照常收到响应",
                    PING_PONG, typeOf(receive(client)));

            assertSame("半截帧不能关掉会话（否则伪造源地址一条包就能踢人）",
                    session, udpSessionManager().sessionFor(peerOf(client)));
            assertFalse("会话不能被置成待关闭", session.isWillClose());
            assertEquals("被丢弃的半截帧必须计数（否则「有包没被处理」查不出来）",
                    droppedBefore + 1, udpSessionManager().droppedMalformedDatagrams());
        } finally {
            client.close();
        }
    }

    /**
     * <b>长度前缀非法的数据报也只丢这一个，不关会话</b>（D8 的第二条踢人路径）。
     * <p>
     * 旧实现在这里抛 {@code IllegalInByteNumException} 并被入站的 catch 接住 →
     * <b>关掉会话</b>。而 UDP 不需要握手、源地址可伪造 —— 离路伪造一条长度前缀非法的数据报
     * 就能踢掉任意在线玩家。现在改成"丢弃 + 计数"。
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：把 {@code UdpInboundHandler} 的 catch 改回
     * {@code closeSessionAsync(session, READ_EXCEPTION, 0)} → 本用例在"必须能收到响应"处失败。
     */
    @Test
    public void anIllegalLengthPrefixIsDroppedWithoutClosingTheSession() throws Exception {
        DatagramSocket client = newClient();
        try {
            claim(client);
            UdpSessionImpl session = udpSessionManager().sessionFor(peerOf(client));
            assertNotNull(session);
            long droppedBefore = udpSessionManager().droppedMalformedDatagrams();

            // 长度前缀 = 0（非法：<=0）→ 旧实现抛 IllegalInByteNumException 并关会话
            send(client, new byte[]{0, 0, 0, 0, PING_PONG});
            send(client, pingFrame());
            assertEquals("长度前缀非法的数据报只该丢它自己：下一个合法帧必须照常收到响应",
                    PING_PONG, typeOf(receive(client)));

            assertSame("非法长度前缀不能关掉会话", session, udpSessionManager().sessionFor(peerOf(client)));
            assertEquals("被丢弃的非法数据报必须计数", droppedBefore + 1,
                    udpSessionManager().droppedMalformedDatagrams());
        } finally {
            client.close();
        }
    }

    /**
     * <b>伪造者的坏包不能影响别人的会话</b>：受害者自己先发一个坏数据报（模拟"攻击者用伪造源地址
     * 往我的会话里塞坏字节"在服务端看起来的样子），随后自己的合法请求必须照常被服务。
     * <p>
     * <b>为什么这条测试能代表"伪造源地址"</b>：服务端只按数据报的<b>源地址</b>找会话，
     * 所以"从我的地址发来的坏字节"与"伪造我的地址发来的坏字节"在服务端是<b>同一件事</b>
     * —— 差别只在谁能发出它。普通 socket 伪造不了源地址，但这条用例要守的是
     * <b>"坏字节不产生持久影响"</b>这个不变量，而不是"伪造能不能成功"。
     * <p>
     * 判据：坏包之后<b>同一会话</b>仍然 validated、仍然服务合法请求、且只丢那一个数据报。
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：还原<b>旧实现的整对行为</b> ——
     * ① {@code dispatchFramesOnly} 换回 {@code feedAndDispatch}（跨数据报累积）；
     * ② 半截帧分支改回 {@code closeSessionAsync(..., UDP_PARTIAL_DATAGRAM, 0)} ——
     * 本用例在"必须能收到响应"处失败（会话被第一条坏包关掉，之后的合法请求落在未认领的新会话上被丢）。
     * <b>只做 ① 时本用例会通过</b>（实测）：脏字节恰好拼出了一个"看起来合法"的帧，
     * 于是 ping 处理器回了包 —— 也就是说"污染"的危害不是"一定没响应"，而是<b>响应来自错误的数据</b>，
     * 那比没响应更难查。所以这条用例的判据是"会话身份 + 仍 validated"，不是"有没有回包"。
     */
    @Test
    public void forgedBadBytesCannotTakeDownTheVictimSession() throws Exception {
        DatagramSocket victim = newClient();
        try {
            claim(victim);
            UdpSessionImpl session = udpSessionManager().sessionFor(peerOf(victim));
            assertNotNull(session);

            // 三种坏数据报：半截帧、非法长度前缀、认领类形状错误（后者走另一条分支）。
            send(victim, new byte[]{0, 0, 0, 10, PING_PONG});
            send(victim, new byte[]{0, 0, 0, 0, PING_PONG});
            send(victim, new byte[]{0, 0, 0, 1});

            send(victim, pingFrame());
            assertEquals("坏包不能让受害者掉线：他自己的合法请求必须照常被服务",
                    PING_PONG, typeOf(receive(victim)));
            assertSame("会话必须还是同一条", session, udpSessionManager().sessionFor(peerOf(victim)));
            assertTrue("会话必须仍然 validated", session.isValidated());
            assertEquals("整个过程只该有一个会话", 1, transportManager.getRegisteredSessionCount());
        } finally {
            victim.close();
        }
    }

    /**
     * 不变量：<b>正在关闭的会话不会再被发出去</b>。
     * <p>
     * {@code closeSessionAsync} 是异步的 —— 它立刻把会话标成 {@code willClose}，
     * 但真正摘表要等会话处理任务的下一轮（最长 500ms）。这一窗口里若还把会话交出去：
     * 轻则喂进"已经错位的累积器"（半截帧那个场景），重则喂进已 {@code release()} 的累积器
     * （{@code IllegalReferenceCountException}）。这条用例同步地把会话置成关闭态，
     * 然后<b>立刻</b>断言它不再被发出、且对端下一个数据报能建出新会话。
     */
    @Test
    public void aSessionThatIsClosingIsNeverHandedOutAgain() throws Exception {
        DatagramSocket client = newClient();
        try {
            claim(client);
            send(client, pingFrame());
            assertEquals(PING_PONG, typeOf(receive(client)));

            UdpSessionManager sessionManager = udpSessionManager();
            InetSocketAddress peer = peerOf(client);
            UdpSessionImpl closing = sessionManager.sessionFor(peer);
            assertNotNull("第一个数据报必须建出会话，peer=" + peer, closing);

            // 真实路径（半截帧 / 空闲踢人 / 关服）用的就是这一个方法
            sessionManager.closeSessionAsync(closing, SessionCloseReason.UDP_PARTIAL_DATAGRAM, 0);
            assertNull("正在关闭的会话不能再被发出去（累积器已错位或已 release）",
                    sessionManager.sessionFor(peer));

            // 对端下一个数据报必须建新会话（未认领 → 要先认领才收得到业务响应）
            UdpSessionImpl fresh = createSession(client);
            assertNotEquals("新会话不能是那个正在关闭的会话", closing, fresh);
            claimWithTicket(client, issueTicket(fresh));

            send(client, pingFrame());
            assertEquals("对端下一个数据报必须建新会话并得到响应", PING_PONG, typeOf(receive(client)));
            assertSame("认领之后 sessionFor 必须还是这条新会话", fresh, sessionManager.sessionFor(peerOf(client)));

            // 等那个旧会话被会话处理任务真正摘表（这期间 onSessionClosed 会跑）。
            // 摘表必须是【条件删除】：无条件 remove(peer) 会把刚建好的新会话一起删掉 ——
            // 现象是"每隔一次重连就丢一轮消息"（对端每包都建新会话，会话表里同一地址堆多个会话）。
            awaitClosed("那个正在关闭的会话", closing);
            assertSame("摘表不能把已经建好的新会话一起删掉", fresh, sessionManager.sessionFor(peerOf(client)));

            // 而且它必须还能正常收包（不只是"表里还在"）
            send(client, pingFrame());
            assertEquals("新会话必须继续正常工作", PING_PONG, typeOf(receive(client)));
        } finally {
            client.close();
        }
    }

    /**
     * <b>大消息不被截断</b>：一个 3005 字节的数据报必须被完整收下并正常回包。
     * <p>
     * 这条 1:1 守住 {@code NettyDatagramTransportEngine} 里那个
     * {@code FixedRecvByteBufAllocator}：Netty 的 DatagramChannel 默认接收上限是
     * <b>2048</b> 字节，超出部分被内核截断、Netty 不报错 —— 现象不是"报错"，
     * 而是"发大消息的对端被当成半截帧丢弃"（D8 之后不再关会话，所以现象是"这条消息没了"），
     * 排查方向会跑到分帧逻辑上去。
     * <p>
     * 心跳的请求体不做 protobuf 解析（{@code PingPongRequest_FromPB} 只在前 8 字节里读一个
     * double，见其 {@code existsClientTimestamp()}），所以填充任意字节都能被正常处理。
     */
    @Test
    public void datagramLargerThan2048BytesIsNotTruncated() throws Exception {
        DatagramSocket client = newClient();
        try {
            claim(client);
            byte[] frame = new byte[4 + 1 + LARGE_BODY_BYTES];
            writeInt(frame, 0, 1 + LARGE_BODY_BYTES);
            frame[4] = PING_PONG;
            Arrays.fill(frame, 5, frame.length, (byte) 0x5A);
            assertTrue("这条用例的前提是数据报大于 Netty 的默认接收上限 2048，实际 " + frame.length,
                    frame.length > 2048);

            send(client, frame);
            assertEquals("超过 2048 字节的合法消息必须能收到响应（接收上限没设够就会被静默截断）",
                    PING_PONG, typeOf(receive(client)));
        } finally {
            client.close();
        }
    }

    /**
     * <b>登录上报</b>（{@code ServerContext.completeLogin}）：把会话置为已验证，并签发一张
     * UDP 认领凭证 —— 而这张凭证必须能被登记表认领，且归属就是这条会话。
     *
     * <p>
     * 这条守的是"业务防线① 第一次真正可用"：在它之前，{@code Session.setValidated()} 的
     * 唯一调用点是 admin 通道，于是 TCP / WebSocket 会话永远不会被置位，
     * 而按推荐签名（{@code SessionIdentifier}）写的业务方法<b>永远收不到消息</b>。
     *
     * <p>
     * <b>为什么这里拿 UDP 会话当"可靠会话"</b>：{@code completeLogin} 只要求一个
     * {@code SessionIdentifier}（它要的是"置位哪条会话" + "凭证归属哪条会话"），
     * 而本用例的引擎只配了 UDP 端点 —— 测试树里拿不到 TCP 会话的句柄
     * （{@code TcpSessionManager} 没有"按对端地址查会话"这样的方法，UDP 侧有
     * {@code sessionFor}）。真实业务路径是"登录走 TCP/WS → 那一条会话置位"，
     * 那由 {@code ServerContext.completeLogin} 的 javadoc 描述，机制完全相同。
     */
    @Test
    public void completeLoginValidatesTheSessionAndIssuesAClaimableTicket() throws Exception {
        DatagramSocket client = newClient();
        try {
            UdpSessionImpl session = createSession(client);
            assertFalse("UDP 会话天生不是已验证的 —— 这正是「认领」要解决的问题", session.isValidated());

            byte[] ticket = engine.completeLogin(session);

            assertTrue("completeLogin 必须把会话置为已验证（防线① 从此放行这条会话）",
                    session.isValidated());
            assertNotNull("本引擎配了 UDP 端点，必须签发凭证", ticket);
            assertEquals("凭证就是协议里的 16 字节原始值（不是十六进制文本）",
                    UdpClaimRegistry.TOKEN_BYTES, ticket.length);

            UdpClaimRegistry registry = transportManager.getUdpClaimRegistry();
            assertNotNull("配了 UDP 端点就必须有登记表", registry);
            UdpClaimRegistry.Claim claim = registry.claim(ticket);
            assertTrue("刚签发的凭证必须能被认领，实际=" + claim.result(), claim.ok());
            assertEquals("认领成功必须报出这张凭证归属的可靠会话",
                    session.getSessionIdKey(), claim.reliableSession().getSessionIdKey());
        } finally {
            client.close();
        }
    }

    /**
     * <b>认领成功</b>：登录签发的凭证拿来做首包认领 → 回 {@code OK} + 会话变已验证 +
     * 记录归属 + 之后的业务消息通行。
     *
     * <p>
     * 这条是"<b>登录 → 拿票 → 认领 → 业务通行</b>"这条端到端链路的守卫。它的四个断言各守一段：
     * <ul>
     *   <li>{@code OK} 应答：证明"校验 + 组帧 + 写出"三段都通了（少一段的表现是客户端一直超时）；</li>
     *   <li>{@code isValidated()}：证明认领真的置位了防线① 要看的那个标记；</li>
     *   <li>归属 {@code claimedReliableSessionIdKey}：证明凭证绑定的可靠会话被记下来了
     *       （丢了它以后再也查不出归属，也做不了 D5 的"使用前校验"）；</li>
     *   <li>随后的心跳往返：证明"未认领 → 整包丢弃"这条规则确实被解除了
     *       （只回 OK 但业务仍被丢的话，前三个断言都会过）。</li>
     * </ul>
     */
    @Test
    public void claimingWithALoginTicketValidatesTheSessionAndLetsBusinessThrough() throws Exception {
        DatagramSocket client = newClient();
        try {
            UdpSessionImpl session = createSession(client);
            byte[] ticket = engine.completeLogin(session);
            assertNotNull(ticket);

            assertEquals("认领必须回 OK（结果码 0）", ACK_OK, claimWithTicket(client, ticket));
            assertTrue("认领成功必须把会话置为已验证（防线① 从此放行它）", session.isValidated());
            assertEquals("认领必须把归属（签发凭证的那条可靠会话）记在会话上",
                    session.getSessionIdKey().intValue(), session.getClaimedReliableSessionIdKey());
            send(client, pingFrame());
            assertEquals("认领之后业务消息必须通行", PING_PONG, typeOf(receive(client)));
        } finally {
            client.close();
        }
    }

    /**
     * 未认领会话发业务消息 → <b>整包丢弃</b>：没有应答、会话不被关、也不变成已验证。
     *
     * <p>
     * <b>【为什么必须整包丢弃而不是"过滤掉那一帧"】</b>
     * {@code AbstractInboundHandler.feedAndDispatch} 的第一步是
     * {@code inByteBuffer.put(byteBuf)}（<b>无条件</b>），所以"走通用分帧"就等于让
     * <b>未认证的输入</b>影响会话状态 —— 而污染累积器还能踢掉这个会话
     * （见 engine 文档 §二十·八）。
     *
     * <p>
     * <b>【为什么"没有应答"是刻意的】</b>回了就是给<b>任意伪造源地址</b>回一个包
     * （免费的回包触发器）。所以这条同时断言"计数 +1"——否则"客户端一直超时"
     * 无法区分"没认领"与"网络坏"。
     *
     * <p>
     * <b>【为什么这段等待是有效判据】</b>{@code SO_TIMEOUT=500ms} 内收不到任何东西，
     * 就证明服务端已经处理过那个数据报（回环上到达是亚毫秒级）。随后的心跳（未认领 → 同样被丢）
     * 是更强的屏障：同一条 Channel 上的数据报<b>按到达顺序</b>处理，所以"第二个心跳也被丢"
     * 意味着"第一个心跳早就处理完了"，此时再断言会话身份才不是"处理之前测的"
     * （不等就注入缺陷也会通过，是假通过）。
     *
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：去掉 {@code UdpInboundHandler} 里
     * {@code if (!session.isValidated())} 那段整包丢弃 → 本用例在"没有应答"处失败
     * （未认领会话的心跳被正常处理并回了包）。
     */
    @Test
    public void businessDatagramOnAnUnclaimedSessionIsDropped() throws Exception {
        DatagramSocket client = newClient();
        try {
            UdpSessionImpl session = createSession(client);
            UdpSessionManager sessionManager = udpSessionManager();
            long droppedBefore = sessionManager.droppedUnclaimedDatagrams();

            assertNoApplicationReply(client, pingFrame(),
                    "未认领会话的业务消息必须被整包丢弃（不回应答）");
            // 屏障 + 第二份证据：心跳（同样是业务消息）也不通
            assertNoApplicationReply(client, pingFrame(),
                    "未认领会话的心跳同样要被丢（认领是唯一入口，没有例外）");

            assertSame("丢弃不等于关会话：会话必须还在（客户端只是还没认领）",
                    session, sessionManager.sessionFor(peerOf(client)));
            assertFalse("被丢弃的业务消息不能把会话变成已验证", session.isValidated());
            assertEquals("整个过程只该有一个会话", 1, transportManager.getRegisteredSessionCount());
            assertEquals("被丢弃的未认领数据报必须计数（否则「客户端一直超时」查不出是没认领还是网络坏）",
                    droppedBefore + 2, sessionManager.droppedUnclaimedDatagrams());
        } finally {
            client.close();
        }
    }

    /**
     * 重放同一张票 → {@code ALREADY_USED}（凭证是<b>一次性</b>的）。
     * <p>
     * 守的是"窃听者拿到凭证也只有一次机会"这条：{@code UdpClaimRegistry} 用
     * {@link java.util.concurrent.atomic.AtomicBoolean#compareAndSet} 实现一次性，
     * 所以第二次 {@code claim} 必然拿不到 {@code OK}。
     * <p>
     * <b>注意"重放"发生在同一个会话上</b>：认领成功后会话已经是已验证的，而认领路径
     * <b>不检查</b> {@code isValidated()}（否则"会话已被别处置位"会让重放变成静默成功）。
     */
    @Test
    public void replayingTheSameTicketIsRejectedWithAlreadyUsed() throws Exception {
        DatagramSocket client = newClient();
        try {
            UdpSessionImpl session = createSession(client);
            byte[] ticket = issueTicket(session);

            assertEquals("第一次认领必须成功", ACK_OK, claimWithTicket(client, ticket));
            assertEquals("同一张票第二次认领必须被拒（一次性）", ACK_ALREADY_USED,
                    claimWithTicket(client, ticket));
        } finally {
            client.close();
        }
    }

    /**
     * 乱造的票 → {@code BAD_TOKEN}，且会话<b>不</b>变成已验证、也<b>不</b>被关。
     * <p>
     * <b>为什么"不关会话"是判据的一部分</b>：客户端可能只是组帧写错或拿了一张别人的票 ——
     * 关掉它的代价是"玩家要重连可靠通道"，而收益为零（它本来就什么都做不了）。
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：{@code UdpClaimRegistry.claim} 改成恒返回 {@code OK}
     * → 本用例在"必须被拒"处失败。
     */
    @Test
    public void aForgedTicketIsRejectedWithBadToken() throws Exception {
        DatagramSocket client = newClient();
        try {
            UdpSessionImpl session = createSession(client);

            byte[] forged = new byte[UdpClaimRegistry.TOKEN_BYTES];
            Arrays.fill(forged, (byte) 0x11);
            assertEquals("从没签发过的票必须被拒", ACK_BAD_TOKEN, claimWithTicket(client, forged));

            assertFalse("认领失败不能把会话置成已验证", session.isValidated());
            assertSame("认领失败不该关会话（客户端只是拿了张坏票，应该重新申请）",
                    session, udpSessionManager().sessionFor(peerOf(client)));
        } finally {
            client.close();
        }
    }

    /**
     * 版本字节 != 1 → {@code BAD_VERSION}（<b>不</b>按当前版本静默处理）。
     * <p>
     * <b>为什么只有一个版本也要校验</b>：不校验的话，一个发 v2 的客户端会被按 v1 解析 ——
     * 那时"新客户端发的字段被当旧格式处理"，现象是"认领成功但后续全乱"。
     * 校验之后，将来加版本时的失败是<b>响亮</b>的。
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：去掉 {@code handleClaimDatagram} 里的版本比较
     * → 本用例失败（v2 的帧被当 v1 处理并认领成功）。
     */
    @Test
    public void aClaimFrameWithAnUnsupportedVersionIsRejectedWithBadVersion() throws Exception {
        DatagramSocket client = newClient();
        try {
            UdpSessionImpl session = createSession(client);
            byte[] ticket = issueTicket(session);

            assertEquals("版本不是当前版本必须明确拒绝，而不是按当前版本静默处理", ACK_BAD_VERSION,
                    claimWithFrame(client, claimFrame(ticket, (byte) (UdpClaimProtocol.VERSION + 1))));
            assertFalse("被拒的认领不能把会话置成已验证", session.isValidated());

            // 而且这张票没有被消费掉：拿正确的版本重发必须成功（否则"拒绝"会变成"把票烧掉"）
            assertEquals("版本不对的帧不该消费掉凭证", ACK_OK,
                    claimWithFrame(client, claimFrame(ticket, UdpClaimProtocol.VERSION)));
        } finally {
            client.close();
        }
    }

    /**
     * 形状不对的"认领类"数据报 → 丢弃（不回应答、<b>不关会话</b>）。
     * <p>
     * 覆盖两种形状错误，它们各自都会踩到一个地雷：
     * <ul>
     *   <li>长度不是 22（这里是 21）→ 若落到通用分帧，长度前缀对不上会被当成"不成帧的数据报"
     *       丢弃并计数（D8 之前是关会话）；</li>
     *   <li>类型是 {@code UDP_CLAIM_ACK}(102)（那是<b>服务端</b>发的东西）→ 若落到处理器表，
     *       {@code getMessageHandler(102)} 会抛 {@code IllegalRequestTypeException} 并关掉会话。</li>
     * </ul>
     * 所以"会话还在"就是这条用例的核心断言 —— 它 1:1 守住"101/102 必须在分帧之前被拦下"。
     */
    @Test
    public void aMalformedClaimDatagramIsDroppedWithoutClosingTheSession() throws Exception {
        DatagramSocket client = newClient();
        try {
            UdpSessionImpl session = createSession(client);

            // ① 长度少 1 字节（21 而不是 22）
            byte[] shortFrame = Arrays.copyOf(claimFrame(new byte[UdpClaimRegistry.TOKEN_BYTES], UdpClaimProtocol.VERSION),
                    UdpClaimRegistry.CLAIM_FRAME_BYTES - 1);
            assertNoApplicationReply(client, shortFrame, "形状不对的认领帧必须被丢弃（不回应答）");

            // ② 类型 102（服务端才发这个）
            byte[] ackTypeFrame = claimFrame(new byte[UdpClaimRegistry.TOKEN_BYTES], UdpClaimProtocol.VERSION);
            ackTypeFrame[4] = MessageTypes.UDP_CLAIM_ACK;
            assertNoApplicationReply(client, ackTypeFrame, "客户端发 102 必须被丢弃（落到处理器表会抛异常并关会话）");

            assertSame("形状不对的认领类数据报不能把会话关掉", session,
                    udpSessionManager().sessionFor(peerOf(client)));
            assertFalse("被丢弃的认领帧不能把会话置成已验证", session.isValidated());
            assertEquals("整个过程只该有一个会话", 1, transportManager.getRegisteredSessionCount());
        } finally {
            client.close();
        }
    }

    /** 引擎回滚后：端口不再响应（也不该有任何会话残留）。 */
    @Test
    public void rollbackStopsAnswering() throws Exception {
        DatagramSocket client = newClient();
        try {
            claim(client);
            send(client, pingFrame());
            assertEquals(PING_PONG, typeOf(receive(client)));

            transportManager.rollback();
            transportManager = null;
            assertEquals("回滚必须把会话全部关掉", 0, engine.getTransportManager().getRegisteredSessionCount());

            client.setSoTimeout(500);
            send(client, pingFrame());
            try {
                byte[] response = receive(client);
                fail("引擎回滚后端口不该再响应，却收到了 " + response.length + " 字节");
            } catch (SocketTimeoutException expected) {
                // 预期：没有响应（端口已关闭）。Windows 上也可能收到 ICMP 端口不可达
                // 而抛 PortUnreachableException —— 两者都证明"不再服务"。
            } catch (java.net.PortUnreachableException expected) {
                // 同上
            }
        } finally {
            client.close();
        }
    }

    // ------------------------------------------------------------------
    // 客户端与断言工具（真实 java.net.DatagramSocket，不用 Netty）
    // ------------------------------------------------------------------

    /**
     * 建一个<b>显式绑在回环地址</b>上的客户端。
     * <p>
     * 必须绑 127.0.0.1 而不是通配地址：服务端按数据报的<b>源地址</b>索引会话，
     * 而 {@code getLocalSocketAddress()} 对通配绑定的 socket 返回的是 {@code 0.0.0.0:port}
     * —— 与源地址（内核按路由选出的 127.0.0.1）不是同一个地址，于是
     * {@link #peerOf(DatagramSocket)} 算出来的 peer 查不到会话。
     */
    private static DatagramSocket newClient() throws IOException {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        socket.setSoTimeout(WAIT_MS);
        return socket;
    }

    /** 服务端看到的对端地址（= 客户端显式绑定的回环地址）。 */
    private static InetSocketAddress peerOf(DatagramSocket client) {
        return new InetSocketAddress(client.getLocalAddress(), client.getLocalPort());
    }

    /**
     * 等一个会话被真正关掉（有上限，不会挂死）。
     * <p>
     * <b>为什么必须等</b>：{@code closeSessionAsync} 只是把会话标成 {@code willClose} 并放进待关闭队列，
     * 真正摘表由会话处理任务按 {@code SESSION_PROCESS_TASK_SCHEDULER_PERIOD_MS}（500ms）的周期执行。
     * "关掉一个会话之后端点还能不能服务"这类断言<b>必须等关完再看</b> ——
     * 不等就变成"关之前测的"，注入"关会话误关共享 Channel"时用例照样通过（假通过）。
     *
     * @param what    出错时用来定位的描述
     * @param session 待观察的会话
     */
    private static void awaitClosed(String what, UdpSessionImpl session) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!session.isClosed()) {
            if (System.nanoTime() > deadline) {
                fail(what + " 在 5 秒内没有被真正关掉（会话处理任务的周期是 500ms，"
                        + "5 秒都没关说明关闭链路断了）");
            }
            Thread.sleep(10);
        }
    }

    private UdpSessionManager udpSessionManager() {
        UdpNettyEngine udpEngine = (UdpNettyEngine) transportManager.getTransportEngines().get(0);
        return udpEngine.getSessionManager();
    }

    // ------------------------------------------------------------------
    // 认领工具（本类每个"要收发业务消息"的用例都要先认领）
    // ------------------------------------------------------------------

    /**
     * 建出这个对端的会话并返回句柄（<b>未认领</b>）。
     * <p>
     * 先发一个<b>形状不完整</b>的数据报：它足够让服务端建会话（会话由源地址建立），
     * 又不会产生任何副作用（太短 → 窥探不到类型 → 在"未认领"那条分支被丢弃）。
     * 然后轮询会话表 —— 服务端处理是异步的，而这条路径<b>没有应答可等</b>
     * （未认领的数据报刻意不回包），所以只能轮询。
     */
    private UdpSessionImpl createSession(DatagramSocket client) throws Exception {
        send(client, new byte[]{0, 0, 0, 1});
        InetSocketAddress peer = peerOf(client);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            UdpSessionImpl session = udpSessionManager().sessionFor(peer);
            if (session != null) {
                return session;
            }
            if (System.nanoTime() > deadline) {
                fail("5 秒内没能为 " + peer + " 建出会话（服务端没处理那个数据报？）");
            }
            Thread.sleep(5);
        }
    }

    /**
     * 直接向登记表要一张绑到这条会话上的票。
     * <p>
     * <b>为什么不用 {@code engine.completeLogin}</b>：那个方法会<b>顺带把会话置成已验证</b>，
     * 于是"认领成功 → 会话变已验证"这条断言就测不到了（会话早就是已验证的）。
     * 认领路径本身要独立验收，所以这里走登记表这个唯一的签发入口。
     * 真实的"登录 → 拿票"路径由
     * {@link #completeLoginValidatesTheSessionAndIssuesAClaimableTicket} 与
     * {@link #claimingWithALoginTicketValidatesTheSessionAndLetsBusinessThrough} 覆盖。
     */
    private byte[] issueTicket(UdpSessionImpl session) {
        UdpClaimRegistry registry = transportManager.getUdpClaimRegistry();
        assertNotNull("配了 UDP 端点就必须有认领凭证登记表", registry);
        return registry.issue(session);
    }

    /**
     * 走<b>真实路径</b>让这个对端可用：建会话 → 业务登录（{@code completeLogin}）拿票 →
     * 发认领帧 → 断言 {@code OK}。
     * <p>
     * 语义上"拿 UDP 会话当可靠会话"是不对的（真实路径是 TCP/WS 登录），但
     * {@code completeLogin} 只要求一个 {@link com.zyd.game.engine.api.session.SessionIdentifier}，
     * <b>机制完全相同</b>；而本用例的引擎只配了 UDP 端点，测试树里拿不到 TCP 会话的句柄
     * （{@code TcpSessionManager} 没有"按对端地址查会话"这样的方法，UDP 侧有 {@code sessionFor}）。
     */
    private void claim(DatagramSocket client) throws Exception {
        UdpSessionImpl session = createSession(client);
        byte[] ticket = engine.completeLogin(session);
        assertNotNull("本引擎配了 UDP 端点，completeLogin 必须签发凭证", ticket);
        assertEquals("认领必须回 OK（结果码 0）", ACK_OK, claimWithTicket(client, ticket));
        assertTrue("认领成功后会话必须是已验证的", session.isValidated());
    }

    /**
     * 发一个认领帧并读回应答，返回结果码。
     * <p>
     * 这里<b>不</b>用 {@code assertNoApplicationReply} 那种"靠超时判定"的写法：
     * 认领帧<b>一定</b>有应答（成功失败都有），所以"收到什么"本身就是断言材料。
     */
    private int claimWithTicket(DatagramSocket client, byte[] ticket) throws IOException {
        return claimWithFrame(client, claimFrame(ticket, UdpClaimProtocol.VERSION));
    }

    /** 发一个<b>已经组好的</b>认领帧并读回应答，返回结果码（给形状/版本用例用）。 */
    private int claimWithFrame(DatagramSocket client, byte[] claimFrame) throws IOException {
        send(client, claimFrame);
        byte[] ack = receive(client);
        assertEquals("认领应答必须是 " + UdpClaimProtocol.ACK_FRAME_BYTES + " 字节的 "
                        + "UDP_CLAIM_ACK 帧，实际收到 " + ack.length + " 字节",
                UdpClaimProtocol.ACK_FRAME_BYTES, ack.length);
        assertEquals("认领应答的类型必须是 UDP_CLAIM_ACK", MessageTypes.UDP_CLAIM_ACK, typeOf(ack));
        return ack[5] & 0xFF;
    }

    /**
     * 发一个数据报，并断言在 {@code SO_TIMEOUT} 内<b>没有应用层应答</b>（丢弃路径的判据）。
     * <p>
     * 两种"没收到"都要接受：{@link SocketTimeoutException}（正常）与
     * {@link java.net.PortUnreachableException}（Windows 上可能收到 ICMP 端口不可达）——
     * 两者都证明"没有应用层应答"，而后者在"端口真的关了"时也会出现，
     * 所以真正的"会话还在不在"由调用方另外用 {@code sessionFor} 断言。
     */
    private void assertNoApplicationReply(DatagramSocket client, byte[] frame, String what)
            throws IOException {
        int originalTimeout = client.getSoTimeout();
        client.setSoTimeout(500);
        try {
            send(client, frame);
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

    /** 一个心跳帧：{@code [4字节长度=1][1字节类型]}，空消息体。 */
    private static byte[] pingFrame() {
        return new byte[]{0, 0, 0, 1, PING_PONG};
    }

    /**
     * 一个<b>形状完整</b>的认领帧：{@code [4字节长度=18][类型=UDP_CLAIM][版本][16字节 token]}。
     * <p>
     * 长度必须与 {@link UdpClaimRegistry#CLAIM_FRAME_BYTES} 一致 —— 那是"独占一个数据报"
     * 这条约定的两侧实现，不一致的表现是"客户端一直收不到应答"，而两边都不报错。
     */
    private static byte[] claimFrame(byte[] token, byte version) {
        assertEquals("token 必须是 " + UdpClaimRegistry.TOKEN_BYTES + " 字节",
                UdpClaimRegistry.TOKEN_BYTES, token.length);
        byte[] frame = new byte[UdpClaimRegistry.CLAIM_FRAME_BYTES];
        writeInt(frame, 0, UdpClaimRegistry.CLAIM_FRAME_BYTES - 4);
        frame[4] = MessageTypes.UDP_CLAIM;
        frame[5] = version;
        System.arraycopy(token, 0, frame, 6, token.length);
        return frame;
    }

    private void send(DatagramSocket client, byte[] frame) throws IOException {
        client.send(new DatagramPacket(frame, frame.length, new InetSocketAddress("127.0.0.1", udpPort)));
    }

    private static byte[] receive(DatagramSocket client) throws IOException {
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
