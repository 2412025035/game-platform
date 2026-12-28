package com.zyd.game.engine.transport;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.EMessageHandler;
import com.zyd.game.engine.message.cmd.CmdWireFixture;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;
import com.zyd.game.engine.transport.udp.UdpClaimProtocol;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;
import com.zyd.game.engine.transport.udp.UdpNettyEngine;
import com.zyd.game.engine.transport.udp.UdpSessionImpl;
import com.zyd.game.engine.transport.udp.UdpSessionManager;
import com.zyd.game.engine.transport.websocket.WebSocketNettyEngine;
import io.netty.channel.EventLoopGroup;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * <b>端到端</b>：TCP、WebSocket、UDP <b>三条传输</b>在<b>同一个 JVM 里同时</b>绑各自的端口、
 * 同时响应请求。
 *
 * <p>
 * <b>为什么必须有这一条</b>：{@code TransportEngineSelectionTest} 只证明"列表被读到了、
 * 引擎被创建成对的类、端口传对了"——它<b>不绑端口</b>。而 2026-10-14 之前
 * "两个引擎同时服务"是<b>做不到</b>的：两个引擎的 {@code getPort()} 都返回
 * {@code config.getTCPSeverPort()}，第二个引擎在 {@code bind()} 时报
 * {@code Address already in use}。所以真正要钉住的是"都绑上了、而且都真的回了包"。
 *
 * <p>
 * <b>覆盖范围（不要高估）</b>：
 * <ul>
 * <li><b>覆盖</b>：三条传输各自绑到<b>不同</b>的端口；TCP 上的心跳请求-响应完整往返；
 * WebSocket 上的握手 + 二进制帧心跳请求-响应完整往返；UDP 上的数据报心跳请求-响应完整往返；
 * 三者同时在线。顺带覆盖了发响应的<b>路由</b>（{@code TransportManager.sendResponse} 要按
 * "哪个引擎拥有这个会话"分发）—— 路由错了响应就到不了对端，这条用例会直接失败。</li>
 * <li><b>覆盖（2026-10-14 追加）</b>：三个引擎<b>共享同一组 event loop</b> ——
 * {@code getEventLoopGroups().boss()} / {@code worker()} 必须是<b>同一个实例</b>，
 * 组里的 executor 数与 Netty 线程数<b>不随引擎个数增长</b>；
 * 并且<b>关掉其中一个引擎之后，共享组仍然存活、另外两个引擎仍然能回包</b>
 * （"关自己 ≠ 关组"）。UDP 只用 worker 组，所以"共用 1 个 boss 线程"在三条传输下
 * 更能说明问题（各起一组时会是 3 个）。</li>
 * <li><b>不覆盖</b>：整条引擎命令链（{@code engine.start()}）。这里只跑
 * "配置 → 处理器表 → 三个传输引擎"三段：{@code GameServerEngine} 的构造器就建好了
 * {@code MessageHandlerFactory}，所以执行它即可，不必拉起整条链
 * （那会绑端口、写状态文件，还会关掉进程级 actor runtime，污染同 JVM 的其它用例）。
 * 心跳处理器是<b>同步</b>的（不经 lane），所以本用例不依赖 actor runtime。</li>
 * <li><b>不覆盖</b>：UDP 自己的会话模型、分帧约定与接收上限 —— 那些由
 * {@code transport.udp.UdpTransportRoundTripTest} 覆盖（这里只用一条数据报证明"回包了"）；
 * UDP 的认领失败分支（{@code BAD_TOKEN} 等）也由那个类覆盖 —— 这里只做一次<b>成功</b>认领，
 * 因为"未认领的 UDP 会话什么都不通"是前提而不是本用例的主题。</li>
 * </ul>
 *
 * <p>
 * <b>UDP 那两条断言必须先认领</b>（2026-10-16）：引擎侧未认领的 UDP 会话会被整包丢弃
 * （连心跳），所以 {@link #pingPongOverUdp} 自己先走一遍"建会话 → 领票 → 认领 → 断言 OK"。
 * 不认领的话这条用例会以"UDP 超时"失败 —— 而失败信息指向的是网络，不是"忘了认领"。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code AbstractTransportEngine.getPort()} 改回
 * "读 {@code config.getTCPSeverPort()}（两个引擎都读同一个键）" → 第二个引擎
 * {@code execute()} 时抛 {@code Address already in use}，本用例失败；
 * 把 {@code TransportManager.sendResponse} 改成"只发给第一个引擎" → WS 那条断言超时失败；
 * 把 {@code AbstractTransportEngine._executeOnce} 改回"每引擎各 {@code new} 一组"
 * （即不调 {@code TransportEventLoopGroups.acquire()}）→ 共享组那两条 {@code assertSame}
 * 失败；把 {@code TransportEventLoopGroups.release()} 改成"第一个归还者就关组" →
 * 本用例在"关掉第一个引擎之后"那一段失败（共享组被提前关掉，另一个引擎的往返超时）；
 * 把 UDP 的 {@code closeTransport()} 改成关共享 Channel → 关掉 TCP 引擎之后
 * UDP 那条断言失败。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；三个引擎在 {@code finally} 里<b>逆序</b>回滚
 * （与命令链的顺序一致：先起的后关）。端口用 {@code 0}（OS 分配），所以不与其它用例抢端口。
 */
public class MultiTransportServeTest {

    /** 心跳的消息类型（协议里的 1 字节类型字段）。 */
    private static final byte PING_PONG = EMessageHandler.PING_PONG.type;

    /** 单次网络等待上限：真实往返，给足余量但不至于挂死。 */
    private static final int WAIT_MS = 5000;

    private String originalConfigPath;
    private String originalWorkspacePath;
    private String originalProtoDescPath;
    private String originalProtoMappingPath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        originalProtoDescPath = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        originalProtoMappingPath = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);
    }

    @After
    public void restore() {
        restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
        restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
        restore(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, originalProtoDescPath);
        restore(SystemPropertyKeys.PROTO_MAPPING_PATH, originalProtoMappingPath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void allThreeTransportsBindTheirOwnPortAndServeAtTheSameTime() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-multi-serve-base");
        Path workspaceDir = Files.createTempDirectory("engine-multi-serve-workspace");
        Path protoDir = Files.createTempDirectory("engine-multi-serve-proto");
        // 指向一份【真的】proto 测试样例（描述符集 + cmd 映射）而不是空目录：
        // 空目录只能证明"加载这一跳不抛"，证明不了路径被真的用上（见 CmdWireFixture 的类注释）。
        CmdWireFixture.write(protoDir);
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                "  - className: \"" + WebSocketNettyEngine.class.getName() + "\"",
                "    port: 0",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 0",
                // P1-4：再加两个 TCP 端点，把引擎数抬到 5 —— 归属索引的判据是
                // "引擎数 >= 5 时每个端点仍能各自回包"（见 engine/docs/06-backlog.md 第 13 条的判据）。
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 0",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        // 处理器表在构造期是 null、执行后才有（MessageHandlerFactory 是命令链上的一个 Command）。
        // 执行它会连带 start() 两个 CmdPb 处理器，而它们要读 proto 资源路径 —— 路径只来自系统属性
        // （见 CmdPbMessageHandler 的构造器注释：没配就是启动期失败，不再静默 NPE）。
        // 本用例只用心跳（不碰 CmdPb），但配置仍指向真实测试样例，保证"启动前置条件"是真的满足的。
        System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
        System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());
        engine.getMessageHandlerFactory().execute();
        // 必须用【引擎自己持有的】那个 TransportManager：处理器回包走的是
        // GameServerEngine.sendResponse → 该实例。自己 new 一个并直接建引擎的话，
        // 回包会打到空列表上被丢弃，现象与"处理器没回包"一模一样（实测踩到）。
        TransportManager transportManager = engine.getTransportManager();
        transportManager.execute();
        List<AbstractTransportEngine> engines = transportManager.getTransportEngines();
        try {
            int tcpPort = engines.get(0).getBoundPort();
            int wsPort = engines.get(1).getBoundPort();
            int udpPort = engines.get(2).getBoundPort();
            assertTrue("TCP 引擎必须绑到 OS 分配的端口，实际=" + tcpPort, tcpPort > 0);
            assertTrue("WebSocket 引擎必须绑到 OS 分配的端口，实际=" + wsPort, wsPort > 0);
            assertTrue("UDP 引擎必须绑到 OS 分配的端口，实际=" + udpPort, udpPort > 0);
            assertNotEquals("两个引擎必须绑不同的端口（改造前两个都读 tcpServerPort，第二个 bind 失败）",
                    tcpPort, wsPort);
            assertNotEquals("UDP 端点也必须与 TCP 端点不同端口", tcpPort, udpPort);
            assertNotEquals("UDP 端点也必须与 WebSocket 端点不同端口", wsPort, udpPort);

            // 共享一组 event loop：三个引擎必须指向同一个组实例。
            // 这是"省线程"的 1:1 判据 —— 不共享时（每引擎各 new 一组）第一条断言就会失败。
            // 从引擎读共享组（而不是去读某个子类的 bootstrap）：共享这件事对三条传输都成立，
            // UDP 没有 ServerBootstrap，用 bootstrap 就观测不到它。
            assertSame("两个引擎必须共享同一个 boss 组（各起一组就是每个引擎一个 boss 线程）",
                    engines.get(0).getEventLoopGroups().boss(), engines.get(1).getEventLoopGroups().boss());
            assertSame("两个引擎必须共享同一个 worker 组",
                    engines.get(0).getEventLoopGroups().worker(), engines.get(1).getEventLoopGroups().worker());
            assertSame("UDP 引擎也必须共享同一个 boss 组",
                    engines.get(0).getEventLoopGroups().boss(), engines.get(2).getEventLoopGroups().boss());
            assertSame("UDP 引擎也必须共享同一个 worker 组（UDP 只用 worker，boss 对它无用）",
                    engines.get(0).getEventLoopGroups().worker(), engines.get(2).getEventLoopGroups().worker());
            assertEquals("共享组的 boss executor 数必须等于 NIO_EVENT_LOOP_BOSS_THREAD_NUM，不随引擎个数增长",
                    ConfigConst.NIO_EVENT_LOOP_BOSS_THREAD_NUM,
                    executorCount(engines.get(0).getEventLoopGroups().boss()));
            assertEquals("共享组的 worker executor 数必须等于 NIO_EVENT_LOOP_THREAD_NUM",
                    ConfigConst.NIO_EVENT_LOOP_THREAD_NUM,
                    executorCount(engines.get(0).getEventLoopGroups().worker()));

            assertEquals("TCP 引擎必须真的回包", PING_PONG, pingPongOverTcp(tcpPort));
            assertEquals("WebSocket 引擎必须真的回包（与 TCP 同时在同一个 JVM 里）",
                    PING_PONG, pingPongOverWebSocket(wsPort));
            assertEquals("UDP 引擎必须真的回包（三条传输同时在同一个 JVM 里）",
                    PING_PONG, pingPongOverUdp(udpPort, udpEngine(engines), transportManager));
            // P1-4（backlog 第 13 条判据）：引擎数 >= 5 时，每个端点仍必须能各自回包 ——
            // 归属索引（sessionIdKey → engine）错了，响应会打到别的引擎上被丢弃。
            assertEquals("第 4 个端点（TCP）必须真的回包",
                    PING_PONG, pingPongOverTcp(engines.get(3).getBoundPort()));
            assertEquals("第 5 个端点（TCP）必须真的回包",
                    PING_PONG, pingPongOverTcp(engines.get(4).getBoundPort()));

            // 再来一轮 TCP，证明第一个引擎在第二个启动之后仍然可用（不是"谁后起谁独占"）
            assertEquals("第二个引擎起来之后，第一个引擎仍必须能响应", PING_PONG, pingPongOverTcp(tcpPort));

            // 真实线程数必须在两条连接都跑过之后看：Netty 的事件循环线程是"用到才起"，
            // 绑定后 boss 线程才存在，连接进来后 worker 线程才存在。
            // UDP 只用 worker 组，所以这里仍然是 1 个 boss —— 三个引擎共用的证据。
            assertEquals("三个引擎必须共用 1 个 boss 线程（不共享时这里会是 3）",
                    1, countLiveNettyThreads("BossEventLoop"));
            int workerThreads = countLiveNettyThreads("WorkerEventLoop");
            assertTrue("worker 线程数不能超过共享组的配置值 " + ConfigConst.NIO_EVENT_LOOP_THREAD_NUM
                    + "（不共享时两个引擎各起一组，上限会翻倍），实际=" + workerThreads,
                    workerThreads >= 1 && workerThreads <= ConfigConst.NIO_EVENT_LOOP_THREAD_NUM);

            // "关自己 ≠ 关组"（共享 event loop 最容易搞错的地方）：关掉第一个引擎之后，
            // 共享组必须还活着，另外两个引擎必须继续服务。旧实现是靠 boss 组的
            // shutdownGracefully() 顺带关掉监听 socket 的 —— 共享之后那条路会把
            // 另一个还在服务的引擎一起关掉，所以这里必须有一步"只关一个引擎"。
            engines.get(0).rollback();
            assertFalse("关掉一个引擎不能把共享组关掉（还有别的使用者）",
                    engines.get(1).getEventLoopGroups().boss().isShuttingDown());
            assertEquals("关掉 TCP 引擎之后，WebSocket 引擎必须仍然能响应",
                    PING_PONG, pingPongOverWebSocket(wsPort));
            assertEquals("关掉 TCP 引擎之后，UDP 引擎必须仍然能响应（它俩共享同一组 event loop）",
                    PING_PONG, pingPongOverUdp(udpPort, udpEngine(engines), transportManager));
        } finally {
            transportManager.rollback();
            engine.getMessageHandlerFactory().rollback();
        }
    }

    // ------------------------------------------------------------------
    // 共享 event loop 的观测工具
    // ------------------------------------------------------------------

    /**
     * 组里的 executor 个数（等于配置的线程数）。
     * <p>
     * Netty 在构造 {@code MultithreadEventExecutorGroup} 时就把全部 executor 建好了，
     * 所以这个数字是<b>配置值</b>而不是"当前起了几个线程"——它用来断言"不随引擎个数增长"。
     * 真实线程数见 {@link #countLiveNettyThreads(String)}。
     */
    private static int executorCount(EventLoopGroup group) {
        AtomicInteger count = new AtomicInteger();
        group.forEach(executor -> count.incrementAndGet());
        return count.get();
    }

    /**
     * 存活的、线程名里带 {@code marker} 的 Netty 事件循环线程数。
     * <p>
     * {@code Nio--BossEventLoop--0} 与 {@code Epoll--BossEventLoop-0} 两种命名都算
     * （平台不同，见 {@code TransportEventLoopGroups.newEventLoopGroup}）。
     * 用真实线程数而不是 executor 数，是因为"省线程"是本次改造的<b>目的</b>，
     * 目的要用目的本身的指标来验收。
     */
    private static int countLiveNettyThreads(String marker) {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            String name = thread.getName();
            if (thread.isAlive()
                    && (name.startsWith("Nio--" + marker) || name.startsWith("Epoll--" + marker))) {
                count++;
            }
        }
        return count;
    }

    // ------------------------------------------------------------------
    // TCP：帧格式就是引擎的约定 [4字节长度][1字节类型][body]
    // ------------------------------------------------------------------

    private static int pingPongOverTcp(int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
        socket.setSoTimeout(WAIT_MS);
        try {
            OutputStream out = socket.getOutputStream();
            // 长度 1 = 只有类型字节（心跳体可以为空，处理器照样回包）
            out.write(new byte[]{0, 0, 0, 1, PING_PONG});
            out.flush();
            return readTcpFrameType(socket.getInputStream());
        } finally {
            socket.close();
        }
    }

    /** 读一帧 {@code [4字节长度][1字节类型][body]}，返回类型字节。 */
    private static int readTcpFrameType(InputStream in) throws IOException {
        int length = readInt(in);
        assertTrue("响应长度不合理：" + length, length >= 1 && length <= 4096);
        byte[] body = new byte[length];
        readFully(in, body);
        return body[0] & 0xFF;
    }

    // ------------------------------------------------------------------
    // UDP：数据报就是帧（一个数据报 1..N 条完整帧），客户端用真实 DatagramSocket
    // ------------------------------------------------------------------

    /** 从引擎列表里取 UDP 引擎（认领要用它按源地址查会话）。 */
    private static UdpNettyEngine udpEngine(List<AbstractTransportEngine> engines) {
        for (AbstractTransportEngine engine : engines) {
            if (engine instanceof UdpNettyEngine) {
                return (UdpNettyEngine) engine;
            }
        }
        throw new IllegalStateException("配置里有 UDP 端点，但列表里没有 UdpNettyEngine");
    }

    /**
     * 一次 UDP 心跳往返（<b>先认领</b>）。
     * <p>
     * <b>为什么必须认领</b>（2026-10-16 起）：引擎侧"未认领的 UDP 会话什么都不通"——
     * 连心跳都被整包丢弃（设计文档 D2）。所以"UDP 引擎真的回包"这条断言的前提是
     * "这条 UDP 会话已经认领过"。
     * <p>
     * <b>为什么客户端要显式绑回环地址</b>：服务端按数据报的<b>源地址</b>索引会话；
     * 通配绑定的 socket 用 {@code getLocalSocketAddress()} 拿到的是 {@code 0.0.0.0}，
     * 与内核按路由选出的源地址不是同一个地址。
     */
    private static int pingPongOverUdp(int port, UdpNettyEngine udpEngine, TransportManager transportManager)
            throws IOException {
        DatagramSocket socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        socket.setSoTimeout(WAIT_MS);
        try {
            claimUdpSession(socket, port, udpEngine, transportManager);

            byte[] frame = new byte[]{0, 0, 0, 1, PING_PONG};
            socket.send(new DatagramPacket(frame, frame.length, new InetSocketAddress("127.0.0.1", port)));
            byte[] buffer = new byte[1024];
            DatagramPacket response = new DatagramPacket(buffer, buffer.length);
            socket.receive(response);
            assertTrue("UDP 响应帧至少要装下 4 字节长度前缀 + 1 字节类型，实际 " + response.getLength(),
                    response.getLength() >= 5);
            return buffer[4] & 0xFF;
        } finally {
            socket.close();
        }
    }

    /**
     * 认领这条 UDP 连接：建会话 → 领票 → 发认领帧 → 断言 {@code OK}。
     * <p>
     * 用<b>真实会话</b>（而不是拿一个假的 {@code SessionIdentifier} 去领票）：凭证会绑定到
     * 那条会话上，假标识符会让"这条 UDP 会话属于谁"变成一条错数据 —— 而那是将来
     * "可靠通道断了要一起关 UDP 会话"的依据。
     */
    private static void claimUdpSession(DatagramSocket socket, int port, UdpNettyEngine udpEngine,
                                        TransportManager transportManager) throws IOException {
        InetSocketAddress target = new InetSocketAddress("127.0.0.1", port);
        InetSocketAddress peer = new InetSocketAddress(socket.getLocalAddress(), socket.getLocalPort());
        // 一个形状不完整的数据报：足够让服务端建会话（会话由源地址建立），又不会产生副作用
        // （太短 → 窥探不到类型 → 在"未认领"那条分支被丢弃）。
        socket.send(new DatagramPacket(new byte[]{0, 0, 0, 1}, 4, target));

        UdpSessionImpl session = awaitUdpSession(udpEngine.getSessionManager(), peer);
        byte[] token = transportManager.getUdpClaimRegistry().issue(session);

        byte[] claimFrame = new byte[UdpClaimRegistry.CLAIM_FRAME_BYTES];
        writeInt(claimFrame, 0, UdpClaimRegistry.CLAIM_FRAME_BYTES - 4);
        claimFrame[4] = MessageTypes.UDP_CLAIM;
        claimFrame[5] = 1;
        System.arraycopy(token, 0, claimFrame, 6, token.length);
        socket.send(new DatagramPacket(claimFrame, claimFrame.length, target));

        byte[] buffer = new byte[64];
        DatagramPacket ack = new DatagramPacket(buffer, buffer.length);
        socket.receive(ack);
        assertEquals("认领应答必须正好 " + UdpClaimProtocol.ACK_FRAME_BYTES + " 字节，实际 " + ack.getLength(),
                UdpClaimProtocol.ACK_FRAME_BYTES, ack.getLength());
        assertEquals("认领应答的类型必须是 UDP_CLAIM_ACK",
                MessageTypes.UDP_CLAIM_ACK, buffer[4]);
        assertEquals("认领必须成功（结果码 0=OK）", 0, buffer[5]);
        assertTrue("认领成功后会话必须是已验证的", session.isValidated());
    }

    /** 等会话被建出来（服务端处理是异步的，而这条路径没有应答可等 —— 未认领的数据报刻意不回包）。 */
    private static UdpSessionImpl awaitUdpSession(UdpSessionManager sessionManager, InetSocketAddress peer)
            throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            UdpSessionImpl session = sessionManager.sessionFor(peer);
            if (session != null) {
                return session;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待 UDP 会话时被中断，peer=" + peer, e);
            }
        }
        throw new IOException("5 秒内没能为 " + peer + " 建出 UDP 会话（服务端没处理那个数据报？）");
    }

    private static void writeInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    // ------------------------------------------------------------------
    // WebSocket：真实握手 + 掩码二进制帧（客户端发出的帧必须带掩码，RFC 6455）
    // ------------------------------------------------------------------

    private static int pingPongOverWebSocket(int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), WAIT_MS);
        socket.setSoTimeout(WAIT_MS);
        try {
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            handshake(out, in, port);
            writeMaskedBinaryFrame(out, new byte[]{0, 0, 0, 1, PING_PONG});

            byte[] payload = readServerFrame(in);
            assertTrue("WS 响应帧至少要装下 4 字节长度前缀 + 1 字节类型，实际 " + payload.length,
                    payload.length >= 5);
            int declaredLength = readInt(payload, 0);
            assertEquals("WS 帧里的长度前缀必须与内容一致", payload.length - 4, declaredLength);
            return payload[4] & 0xFF;
        } finally {
            socket.close();
        }
    }

    private static void handshake(OutputStream out, InputStream in, int port) throws IOException {
        byte[] keyBytes = new byte[16];
        new Random(42).nextBytes(keyBytes);
        String request = "GET /ws HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(keyBytes) + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "\r\n";
        out.write(request.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        String statusLine = readHttpLine(in);
        assertTrue("WebSocket 握手失败，状态行：" + statusLine, statusLine.contains("101"));
        String line;
        while (!(line = readHttpLine(in)).isEmpty()) {
            // 响应头字段，忽略；循环停在空行上
        }
    }

    /**
     * 逐字节读一行（到 {@code \n} 为止）。
     * <p>
     * 必须逐字节读、读到空行就停：多读一个字节就会把紧随其后的帧吃掉，
     * 而那正是握手之后客户端马上要发的东西。
     */
    private static String readHttpLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                line.append((char) b);
            }
        }
        return line.toString();
    }

    /** 客户端 → 服务端的帧必须带掩码，否则 Netty 按协议错误断开连接。 */
    private static void writeMaskedBinaryFrame(OutputStream out, byte[] payload) throws IOException {
        assertTrue("本用例只发小于 126 字节的载荷", payload.length < 126);
        byte[] mask = {0x11, 0x22, 0x33, 0x44};
        out.write(0x82);                  // FIN + opcode = binary
        out.write(0x80 | payload.length); // MASK 位 + 长度
        out.write(mask);
        for (int i = 0; i < payload.length; i++) {
            out.write(payload[i] ^ mask[i % 4]);
        }
        out.flush();
    }

    /** 读一个服务端帧（服务端不加掩码），返回载荷。 */
    private static byte[] readServerFrame(InputStream in) throws IOException {
        int first = in.read();
        assertTrue("帧第一个字节不对（FIN 位没置）：" + first, (first & 0x80) != 0);
        int second = in.read();
        assertTrue("服务端帧不应带掩码位：" + second, (second & 0x80) == 0);
        int length = second & 0x7F;
        assertTrue("本用例只处理短帧，实际长度=" + length, length < 126);
        byte[] payload = new byte[length];
        readFully(in, payload);
        return payload;
    }

    // ------------------------------------------------------------------
    // 字节工具
    // ------------------------------------------------------------------

    private static int readInt(InputStream in) throws IOException {
        byte[] buffer = new byte[4];
        readFully(in, buffer);
        return readInt(buffer, 0);
    }

    private static int readInt(byte[] buffer, int offset) {
        return ((buffer[offset] & 0xFF) << 24)
                | ((buffer[offset + 1] & 0xFF) << 16)
                | ((buffer[offset + 2] & 0xFF) << 8)
                | (buffer[offset + 3] & 0xFF);
    }

    private static void readFully(InputStream in, byte[] buffer) throws IOException {
        int read = 0;
        while (read < buffer.length) {
            int n = in.read(buffer, read, buffer.length - read);
            if (n < 0) {
                throw new IOException("连接在读完 " + buffer.length + " 字节之前就关了（已读 " + read + "）");
            }
            read += n;
        }
    }
}
