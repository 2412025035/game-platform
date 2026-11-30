package com.zyd.game.windowbench.client;

import com.zyd.game.windowbench.client.MessageCodec.Frame;
import com.zyd.game.protobuf.support.ProtobufMessage;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 端到端回归：<b>真实 WebSocket + 真实协议帧 + 真实 Protobuf</b> 走完整条链路。
 * <p>
 * 这条用例覆盖的是本地能覆盖的最后一层。回环载体（{@link GameServerConnectionTest}）验证
 * 上层状态机，这里验证"字节真的能穿过 WebSocket 而不被改动"：
 * Netty WS 握手、二进制帧边界、长度前缀、msgType、cmd、PB 字段值，一层都不跳过。
 * <p>
 * 它也是压测脚本的演练场：脚本先用替身服务器跑通，确认编排无误，再指向真实游戏服。
 * 这样"脚本写错了"和"服务器扛不住"不会混成一个问题。
 */
public class WebSocketTransportTest {

    private static PbCodec codec;
    private static WebSocketTransport.Factory factory;

    @BeforeClass
    public static void setUp() {
        ProtoFixtures.assumeProtoAssetsAvailable();
        codec = PbCodec.load();
        // 2 个 I/O 线程服务全部连接：压测端是纯等待型负载，线程数由共享事件循环组决定，
        // 不由连接数决定。
        factory = new WebSocketTransport.Factory(2);
    }

    @AfterClass
    public static void tearDown() {
        if (factory != null) {
            factory.close();
        }
    }

    /**
     * 登录全链路：建连 → 发 {@code 0_0} 请求 → 收到 {@code 0_0} 响应 → 解析出字段。
     * <p>
     * 断言的是<b>具体字段值</b>（不是"收到了东西"）：如果 cmd 前缀长度写错、或 PB 载荷被
     * 当成文本处理，字段会错位或变成默认值，这些断言会立刻失败。
     */
    @Test(timeout = 60_000L)
    public void shouldLoginOverRealWebSocket() throws Exception {
        try (StubGameServer server = StubGameServer.loginOk(codec);
             GameServerConnection connection = open(server)) {

            ProtobufMessage request = codec.newRequest(PbCodec.CMD_TEST_LOGIN);
            request.putString("account", "bench-e2e-0001");
            request.putInt("zoneId", 1001);
            request.putString("clientVersion", "1.0.0-bench");

            Frame frame = connection.request(PbCodec.CMD_TEST_LOGIN, codec.encode(request), Duration.ofSeconds(10));
            ProtobufMessage response = codec.decodeResponse(frame.cmd(), frame.payload());

            assertEquals("登录应成功", PbCodec.LOGIN_RESULT_SUCCESS, response.getInt("resultConst"));
            assertEquals("服务端应回下发同一个账号的 userId", 100001L, response.getLong("userId"));
            assertEquals("zoneId 应按请求原样带回", 1001, response.getInt("zoneId"));
            assertEquals("zoneName 应能解析（说明字符串字段没被破坏）", "stub-zone", response.getString("zoneName"));
            assertEquals("服务端应确实收到过一次 0_0", 1L, server.received(PbCodec.CMD_TEST_LOGIN));
            assertEquals("不该有协议错位", 0L, connection.malformedFrames());
        }
    }

    /**
     * 连发多条请求：每一条都要拿到<b>属于自己的</b>响应。
     * <p>
     * 这验证的是 cmd 关联在真实网络下也成立（响应可能在一次 TCP 读里合并到达，
     * 也可能被拆分）。若关联错了，调用方会拿到别人的结果，数据全错却没有异常 ——
     * 所以这里逐条校验载荷里的序号。
     */
    @Test(timeout = 60_000L)
    public void shouldKeepRequestResponseOrderingUnderLoad() throws Exception {
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH, (cmd, request) -> {
            ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
            response.putInt("resultConst", PbCodec.LOGIN_RESULT_SUCCESS);
            // 回显 account 里的序号，便于断言"这条响应配的是哪条请求"
            response.putString("resultMsg", request.getString("account"));
            return response;
        }); GameServerConnection connection = open(server)) {

            int rounds = 50;
            for (int i = 0; i < rounds; i++) {
                ProtobufMessage request = codec.newRequest(PbCodec.CMD_TEST_LOGIN);
                request.putString("account", "seq-" + i);
                Frame frame = connection.request(PbCodec.CMD_TEST_LOGIN, codec.encode(request), Duration.ofSeconds(10));
                ProtobufMessage response = codec.decodeResponse(frame.cmd(), frame.payload());
                assertEquals("第 " + i + " 条的响应配错了请求", "seq-" + i, response.getString("resultMsg"));
            }
            assertEquals("服务端应收到全部请求", rounds, server.received(PbCodec.CMD_TEST_LOGIN));
            assertEquals("不该有未匹配响应", 0L, connection.unansweredResponses());
        }
    }

    /**
     * 服务端不回时必须超时，而不是永久阻塞。
     * <p>
     * 这是压测里最常见的事故：cmd 写错、或服务端没注册，虚拟玩家就会静默挂死，
     * 表现为"承载量上不去"却查不出原因。
     */
    @Test(timeout = 60_000L)
    public void shouldTimeoutWhenServerSilentlyDrops() throws Exception {
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH,
                (cmd, request) -> null); GameServerConnection connection = open(server)) {

            try {
                connection.request(PbCodec.CMD_TEST_LOGIN, codec.encode(codec.newRequest(PbCodec.CMD_TEST_LOGIN)),
                        Duration.ofMillis(500));
                fail("服务端不回时必须超时");
            } catch (TimeoutException expected) {
                assertTrue("错误信息应含 cmd: " + expected.getMessage(),
                        expected.getMessage().contains(PbCodec.CMD_TEST_LOGIN));
            }
            assertEquals("超时必须被计数", 1L, connection.timeouts());
        }
    }

    /**
     * 服务端主动推送（没有在途请求）必须交给处理者，不能被丢掉。
     * <p>
     * 生产的登录响应之后会持续下发推送（其他玩家、活动、踢下线等）。压测端要能收下它们，
     * 否则"服务器发了但客户端没处理"会被误判成服务端卡住。
     */
    @Test(timeout = 60_000L)
    public void shouldReceiveServerPush() throws Exception {
        try (StubGameServer server = StubGameServer.loginOk(codec);
             GameServerConnection connection = open(server)) {

            List<Frame> pushed = new ArrayList<>();
            connection.onUnsolicitedMessage(pushed::add);

            // 用一个"压测端没有发出过"的下行 cmd 主动推：它必然没有在途请求，
            // 因此只能走"未匹配消息"这条路。
            ProtobufMessage kickOut = ProtobufMessage.create(codec.responseClass("0_A"));
            kickOut.putString("reason", "bench-push");
            server.push("0_A", kickOut);

            long deadline = System.currentTimeMillis() + 10_000;
            while (pushed.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }

            assertEquals("主动推送应交给处理者", 1, pushed.size());
            assertEquals("推送的 cmd 应保持不变", "0_A", pushed.get(0).cmd());
            ProtobufMessage received = codec.decodeResponse("0_A", pushed.get(0).payload());
            assertEquals("推送的字段应能解析", "bench-push", received.getString("reason"));
            assertEquals("推送必须被计数（它是无主消息）", 1L, connection.unansweredResponses());
        }
    }

    /**
     * 服务端断开时，连接必须立刻变成不可用。
     * <p>
     * 压测端靠它判断是否需要重连。如果对端已经断了而 {@code isActive()} 还是 true，
     * 虚拟玩家会一直往一个死连接里发消息、一直等超时 —— 压测结果会莫名其妙地差。
     */
    @Test(timeout = 60_000L)
    public void shouldDetectPeerDisconnect() throws Exception {
        try (StubGameServer server = StubGameServer.loginOk(codec)) {
            GameServerConnection connection = open(server);
            assertTrue("刚建好应可用", connection.isActive());

            server.disconnectAll();

            long deadline = System.currentTimeMillis() + 10_000;
            while (connection.isActive() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertFalse("对端断开后必须立刻变成不可用（供重连判断）", connection.isActive());
        }
    }

    /**
     * 大量连接并发：共享事件循环组下必须能同时建起并各自完成登录。
     * <p>
     * 这条是在验证"压测端自己不会先垮"。若每条连接都建一个事件循环组（gameclient 的做法），
     * 这个规模就会因为线程数爆炸而失败 —— 那样测出来的就不是服务端的承载量。
     */
    @Test(timeout = 120_000L)
    public void shouldSupportManyConcurrentConnections() throws Exception {
        int players = 40;
        try (StubGameServer server = StubGameServer.loginOk(codec)) {
            List<GameServerConnection> connections = new ArrayList<>();
            try {
                for (int i = 0; i < players; i++) {
                    connections.add(open(server));
                }
                AtomicInteger ok = new AtomicInteger();
                List<Thread> threads = new ArrayList<>();
                for (int i = 0; i < players; i++) {
                    final int index = i;
                    final GameServerConnection connection = connections.get(i);
                    Thread thread = new Thread(() -> {
                        try {
                            ProtobufMessage request = codec.newRequest(PbCodec.CMD_TEST_LOGIN);
                            request.putString("account", "player-" + index);
                            request.putInt("zoneId", 1001);
                            Frame frame = connection.request(PbCodec.CMD_TEST_LOGIN, codec.encode(request),
                                    Duration.ofSeconds(15));
                            ProtobufMessage response = codec.decodeResponse(frame.cmd(), frame.payload());
                            if (response.getInt("resultConst") == PbCodec.LOGIN_RESULT_SUCCESS) {
                                ok.incrementAndGet();
                            }
                        } catch (Exception e) {
                            throw new IllegalStateException("player-" + index + " 登录失败", e);
                        }
                    }, "player-" + index);
                    thread.start();
                    threads.add(thread);
                }
                for (Thread thread : threads) {
                    thread.join(30_000);
                }
                assertEquals(players + " 个虚拟玩家应全部登录成功", players, ok.get());
                assertEquals("服务端应看到同样多的连接", players, server.connections());
            } finally {
                for (GameServerConnection connection : connections) {
                    connection.close();
                }
            }
        }
    }

    /**
     * "TCP 连上了但握手永远不完成"必须在<b>有界</b>时间内失败，而不是阻塞。
     * <p>
     * 这条守的是一个能把整场压测堵死的缺陷：{@code PlayerFleet} 的登录许可只覆盖
     * "建连 + 登录"，而握手原来用的是 {@code syncUninterruptibly()}（<b>没有上界</b>）——
     * 8 个（默认 {@code maxConcurrentLogins}）这样的连接就能把许可全部占死，
     * 之后再也登不进新玩家。实测（2026-09-22，200 / 300 档）正好卡在 100 个在线，
     * 而服务端侧 {@code denied=0}、error 日志一条都没有 —— 现象与"服务端到顶"一模一样。
     */
    @Test(timeout = 30_000L)
    public void handshakeTimeoutFailsFastInsteadOfHangingForever() throws Exception {
        // 黑洞服务端：接受 TCP 连接，但一个字节都不回 —— 握手永远完不成。
        try (java.net.ServerSocket blackHole = new java.net.ServerSocket(0)) {
            Thread acceptor = new Thread(() -> {
                try {
                    while (!blackHole.isClosed()) {
                        blackHole.accept();   // 只接受，不回
                    }
                } catch (java.io.IOException ignored) {
                    // 关闭套接字时正常退出
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            WebSocketTransport.Factory blackHoleFactory = new WebSocketTransport.Factory(
                    URI.create("ws://127.0.0.1:" + blackHole.getLocalPort() + "/ws"), 1)
                    .withHandshakeTimeout(Duration.ofMillis(800));
            try {
                long start = System.currentTimeMillis();
                try {
                    blackHoleFactory.open((bytes, offset, length) -> { });
                    fail("握手永远完不成时必须抛超时，而不是挂住");
                } catch (Exception e) {
                    long elapsed = System.currentTimeMillis() - start;
                    assertTrue("应在 ~800ms 内失败，实际 " + elapsed + "ms（异常: " + e + "）",
                            elapsed < 5_000);
                    assertTrue("超时必须归类成 TIMEOUT（'服务端没回或回得太慢'），实际: " + e,
                            e instanceof TimeoutException
                                    || e.getMessage().contains("超时"));
                }
            } finally {
                blackHoleFactory.close();
            }
        }
    }

    /**
     * 关连接后必须立刻不可用，且在途请求不能继续等。
     * <p>
     * 否则跑完压测后进程迟迟退不出来（成百上千个虚拟玩家各等到自己的超时）。
     */
    @Test(timeout = 60_000L)
    public void shouldBecomeInactiveAfterClose() throws Exception {
        try (StubGameServer server = new StubGameServer(codec, 0, StubGameServer.DEFAULT_PATH, (cmd, request) -> {
            ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
            response.putInt("resultConst", PbCodec.LOGIN_RESULT_SUCCESS);
            return response;
        })) {
            GameServerConnection connection = open(server);
            assertTrue("刚建好应可用", connection.isActive());
            connection.close();
            assertFalse("关闭后必须不可用", connection.isActive());

            try {
                connection.request(PbCodec.CMD_TEST_LOGIN, new byte[0], Duration.ofSeconds(30));
                fail("关闭后的连接不应接受请求");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains(PbCodec.CMD_TEST_LOGIN));
            }
        }
    }

    /**
     * 连不上的地址必须<b>快速失败</b>，而不是阻塞。
     * <p>
     * 压测开始前如果连错端口，应该立刻知道，而不是等几分钟才发现"一条都没连上"。
     */
    @Test(timeout = 60_000L)
    public void shouldFailFastWhenServerUnreachable() throws Exception {
        // 先占一个端口再关掉，得到一个"确定没人监听"的端口，比猜端口号可靠。
        int deadPort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            deadPort = probe.getLocalPort();
        }
        URI uri = URI.create("ws://127.0.0.1:" + deadPort + "/ws");

        long start = System.currentTimeMillis();
        try {
            factory.open(uri, (bytes, offset, length) -> {
            });
            fail("连不上时必须抛错");
        } catch (Exception expected) {
            assertNotNull("失败必须带原因", expected);
            long elapsed = System.currentTimeMillis() - start;
            assertTrue("连不上应快速失败（实测 " + elapsed + "ms），而不是等超时", elapsed < 30_000);
        }
    }

    private GameServerConnection open(StubGameServer server) throws Exception {
        GameServerConnection[] holder = new GameServerConnection[1];
        WebSocketTransport transport = factory.open(URI.create(server.uri()),
                (bytes, offset, length) -> holder[0].onBytes(bytes, offset, length));
        GameServerConnection connection = new GameServerConnection(transport);
        holder[0] = connection;
        connection.connect();
        assertNotNull("连接应被建立", transport);
        return connection;
    }

    /**
     * 协议产物必须真的存在。这条没有独立价值，但把"proto 产物没构建"变成一条明确的用例，
     * 而不是让后面所有用例都因为同一个原因失败。
     */
    @Test
    public void shouldHaveProtoAssetsOnDisk() {
        assertTrue("描述符集合目录应存在: " + codec.descriptorSetDir(),
                Files.isDirectory(codec.descriptorSetDir()));
        Path mapping = codec.mappingPath();
        assertTrue("映射文件应存在: " + mapping, Files.isRegularFile(mapping));
    }
}
