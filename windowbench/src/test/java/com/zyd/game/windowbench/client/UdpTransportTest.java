package com.zyd.game.windowbench.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static com.zyd.game.windowbench.Throws.assertThrows;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.transport.TransportManager;
import com.zyd.game.engine.transport.udp.UdpNettyEngine;
import com.zyd.game.engine.transport.udp.UdpSessionImpl;
import com.zyd.game.engine.transport.udp.UdpSessionManager;

/**
 * 裸 UDP 载体（{@link UdpTransport}）的<b>端到端</b>回归：
 * windowbench 的真实载体 ↔ 真实引擎的 {@link UdpNettyEngine} 端点。
 *
 * <h2>为什么必须有这一条</h2>
 * {@code TransportSelector} 里"注册了 udp"只证明"分支写对了"——它<b>不发一个字节</b>。
 * 而 UDP 这条路上会错的全是"跑起来才看得见"的东西：数据报没落在帧边界上（引擎会丢弃该数据报）、
 * 接收缓冲不够（大消息被内核静默截断）、一个本地端口不等于一个会话。
 * 所以这里用真实引擎 + 真实数据报验收。
 *
 * <h2>为什么走心跳（{@code PING_PONG}）而不是 CmdPb 泳道</h2>
 * 泳道负载要往<b>进程级</b>的 {@code ProtobufDescriptorPool} 里塞自建测试样例，而那个池会被后一次
 * {@code loadFiles} <b>替换</b> —— 同 JVM 的 {@code PbCodecTest}（"池里每个 cmd 都必须查得到类"）
 * 会因此失败（模块文档 §八·一 的坑，2026-10-10 实测踩到）。心跳载荷是 JSON、
 * 不需要任何 proto 定义，也就没有这个副作用；代价是<b>帧里没有 cmd 字段</b>，
 * 所以 {@link MessageCodec.Decoder}（它按 {@code [len][type][cmdLen][cmd]} 切分）在这里用不了，
 * 本用例自己维护一个"长度前缀累积器"（{@link FrameReceiver}）——
 * 这反而让"一个数据报 = 整数条完整帧"这条判据更直接。
 *
 * <h2>覆盖范围（不要高估）</h2>
 * <ul>
 * <li><b>覆盖</b>：心跳请求-响应在 UDP 上的完整往返（真引擎、真数据报）；
 * <b>认领</b>（22 字节认领帧一个数据报发出去、6 字节应答收回来、结果码为 {@code OK}）；
 * "一次 send = 一个数据报、一个数据报 = 整数条完整帧"（{@code datagramsSent/Received} 计数
 * + 每次回调后累积器必须为空）；两条连接 = 两个本地端口 = 引擎侧两个会话；
 * 大于 2048 字节的<b>请求</b>不被服务端截断；大于 2048 字节的<b>响应</b>不被客户端截断；
 * {@code close} 幂等且关闭后不可再发；地址/scheme/path 三类错误都可见地失败；
 * {@link TransportSelector} 真的注册了 {@code udp}。</li>
 * <li><b>不覆盖</b>：丢包/乱序/重复（裸 UDP 本来就没有这些保证，回环上也复现不出来）；
 * protobuf 编解码与 actor 泳道（那由 {@code EngineWebSocketRoundTripTest} 与
 * {@code EngineWireCompatibilityTest} 在 WS 载体上覆盖 —— 载体层不该重复测它们）；
 * 舰队模式（虚拟玩家、脚本、指标与载体无关，见模块文档 §二·一·2）；
 * 引擎侧的会话模型与分帧约定（由 engine 的 {@code transport/udp/UdpTransportRoundTripTest} 覆盖）；
 * <b>认领的失败分支</b>（{@code BAD_TOKEN} / {@code ALREADY_USED} / {@code BAD_VERSION} /
 * 未认领时业务消息被丢）—— 那是服务端语义，由 engine 侧用例覆盖，载体层只证明"这条帧能发出去、能收回来"。</li>
 * <li><b>不覆盖整条引擎命令链</b>：只跑"配置 → 处理器表 → 传输引擎"三段，
 * 与 engine 侧用例同一个理由（整条链会写状态文件、关掉进程级 actor runtime）。</li>
 * </ul>
 *
 * <h2>每个要收发业务消息的用例都必须先认领（2026-10-16 起）</h2>
 * 引擎侧"未认领的 UDP 会话<b>什么都不通</b>"（连心跳都被整包丢弃，见设计文档 D2）——
 * 所以本类的用例都要先调 {@link #claim(UdpTransport, FrameReceiver)}。
 * 这条规则是刻意的：失败模式必须是"什么都不通"，而不是"心跳正常、业务全被丢"（后者难查得多）。
 *
 * <h2>敏感性验证（1:1，实测）</h2>
 * <ul>
 * <li>去掉 {@code UdpTransport.Factory} 里的 {@code FixedRecvByteBufAllocator} →
 * {@link #largeResponseDatagramIsReceivedWithoutTruncation} 失败
 * （Netty 的 DatagramChannel 默认只收 2048 字节，超出的被静默截断）；</li>
 * <li>把 {@code send} 改成"把入参再拆成两半发两个数据报" →
 * {@link #oneDatagramIsExactlyOneFrame} 失败（引擎把半截帧<b>丢弃 + 计数</b>、
 * <b>不关会话</b>，后续请求仍然超时；服务端日志留下
 * {@code <UdpInboundHandler> 来自 ... 的数据报没有落在帧边界上}）。</li>
 * <li>{@code Factory.open} 复用同一个 Channel（多条连接共用一个本地端口）→
 * {@link #eachConnectionIsOneLocalPortAndOneEngineSession} 失败
 * （两条连接的 {@code localPort()} 相同，且服务端只建出 1 个会话）。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * JUnit 默认单线程；引擎在 {@link BeforeClass} 起一次、{@link AfterClass} 关一次
 * （起停一个引擎约 4 秒 —— 共享 event loop 组的关闭静默期，每个用例起一次会让模块用例时间翻倍）；
 * 载体工厂同样全类共用（它持有共享的 event loop 组，每个用例各建一个会留下线程）。
 * 收到的字节在 I/O 线程回调，用例线程从阻塞队列取（{@link FrameReceiver}）。
 */
public class UdpTransportTest {

    /** 单次等待上限：本机回环，5 秒足够；超时说明真的没回。 */
    private static final Duration WAIT = Duration.ofSeconds(5);

    /** 心跳的消息类型（协议里的 1 字节类型字段）。 */
    private static final byte PING_PONG = MessageCodec.TYPE_PING_PONG;

    /**
     * 认领应答的类型与结果码。
     * <p>
     * <b>写死数字</b>（而不是引引擎侧的常量）：这几个值是<b>线上契约</b>，压测端就是那个
     * "客户端"，它必须能独立地按契约组帧与读结果码 —— 用引擎的常量会让"契约被改错"
     * 在两侧同时生效，用例测不到。
     */
    private static final byte CLAIM_ACK = 102;

    private static final int CLAIM_CODE_OK = 0;

    /** 认领帧/应答帧的字节数（{@code [4字节长度][1字节类型][1字节版本][16字节 token]} 与 6 字节应答）。 */
    private static final int CLAIM_FRAME_BYTES = 22;

    private static final int CLAIM_ACK_BYTES = 6;

    private static String[] savedProperties;
    private static GameServerEngine engine;
    private static TransportManager transportManager;
    private static int udpPort;
    private static UdpTransport.Factory udpFactory;

    @BeforeClass
    public static void startEngineWithUdpEndpoint() throws Throwable {
        savedProperties = new String[]{
                System.getProperty(SystemPropertyKeys.CONFIG_PATH),
                System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH),
                System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH),
                System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH)};

        Path baseDir = Files.createTempDirectory("wb-udp-base");
        Path workspaceDir = Files.createTempDirectory("wb-udp-workspace");
        Path protoDir = baseDir.resolve("proto");
        // 心跳不碰 CmdPb，但引擎要求"proto 路径已配"（没配是启动期失败）—— 空目录满足这一点。
        Files.createDirectories(protoDir);

        Files.writeString(baseDir.resolve("engine.yaml"), String.join("\n",
                "host: \"127.0.0.1\"",
                "tcpServerPort: 0",
                "print:",
                "  output: false",
                "  pingPongOutput: false",
                "session:",
                // 用例跑完要几秒，别让空闲检测把会话踢掉（那会让"会话数"断言变得不稳定）
                "  idleStartTimeS: 36000",
                "  idleKickoutTimeS: 72000",
                ""), StandardCharsets.UTF_8);
        // UDP 端点：必须走 transportEngines 列表点名 UdpNettyEngine（不写列表就是单个 TCP 引擎）。
        Files.writeString(baseDir.resolve("transport.yaml"), String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 0",
                ""), StandardCharsets.UTF_8);
        // PING_PONG(3) 用 JSON 输入：requestMsgInputType=0 是 protobuf，非 0 即 JSON。
        Files.writeString(baseDir.resolve("handler.yaml"), String.join("\n",
                "messageHandlerFactory:",
                "  handlers:",
                "    - type: 3",
                "      requestMsgInputType: 1",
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
        udpPort = transportManager.getTransportEngines().get(0).getBoundPort();
        assertTrue("UDP 端点必须绑到 OS 分配的端口，实际=" + udpPort, udpPort > 0);
        udpFactory = new UdpTransport.Factory(URI.create("udp://127.0.0.1:" + udpPort), 1);
    }

    @AfterClass
    public static void stopEngine() {
        try {
            if (udpFactory != null) {
                udpFactory.close();
            }
            if (transportManager != null) {
                transportManager.rollback();
            }
            if (engine != null && engine.getMessageHandlerFactory() != null) {
                engine.getMessageHandlerFactory().rollback();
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

    /** 真实引擎的 UDP 端点：一次心跳往返，响应里必须带服务端时间戳。 */
    @Test
    public void pingPongRoundTripsOverRealUdpEndpoint() throws Exception {
        FrameReceiver receiver = new FrameReceiver();
        UdpTransport transport = open(receiver);
        try {
            claim(transport, receiver);
            String response = request(transport, receiver);
            assertTrue("响应里必须有 serverTimestamp（载荷字段名与引擎不一致时引擎照样回包，"
                    + "回的是空 JSON —— 那样这条用例会「看起来很成功」却什么都没测到）：" + response,
                    response.contains("serverTimestamp"));
        } finally {
            transport.close();
        }
    }

    /**
     * <b>一次 send = 一个数据报，一个数据报 = 整数条完整帧</b>。
     * <p>
     * 两条断言分别对应两个方向：计数（发 5 条 = 5 个数据报，不多不少）与
     * <b>帧对齐</b>（每次回调后累积器必须为空）。后者是引擎侧"一个数据报必须落在帧边界上"
     * 这条约定在压测端的对应判据：一旦某次回调后还有剩余字节，就说明有帧跨了数据报 ——
     * 在 UDP 上那不是"等下一个数据报补齐"，而是错位。
     */
    @Test
    public void oneDatagramIsExactlyOneFrame() throws Exception {
        FrameReceiver receiver = new FrameReceiver();
        UdpTransport transport = open(receiver);
        try {
            claim(transport, receiver);
            // 认领本身也发了一个数据报、收了一个应答，所以用增量断言（绝对值会被它污染）。
            long sentBefore = transport.datagramsSent();
            long receivedBefore = transport.datagramsReceived();
            int rounds = 5;
            for (int i = 0; i < rounds; i++) {
                request(transport, receiver);
            }
            assertEquals("5 条请求必须恰好是 5 个数据报",
                    rounds, transport.datagramsSent() - sentBefore);
            assertEquals("5 条响应必须恰好是 5 个数据报",
                    rounds, transport.datagramsReceived() - receivedBefore);
            assertEquals("每个数据报都必须落在帧边界上（有剩余字节说明帧跨了数据报）",
                    0, receiver.datagramsWithLeftoverBytes());
        } finally {
            transport.close();
        }
    }

    /**
     * <b>一条连接 = 一个本地端口 = 引擎侧一个会话</b>（UDP 的会话由对端地址决定）。
     * <p>
     * 两条断言各守一半，缺一不可：
     * <ul>
     *   <li><b>两条连接必须占不同的本地端口</b>：UDP 上"一个玩家"就是"一个端口"。
     *       若工厂复用同一个 Channel（多条连接共用一个端口），服务端会把所有玩家算成<b>一个</b>
     *       会话 —— 于是"多玩家并发"根本压不出来，而报告上一切正常（最坏的一类缺陷：
     *       指标看起来健康，测的却不是并发）。</li>
     *   <li><b>同一端口连发多条只 +1 会话</b>：会话按对端地址索引，不是每包一个。
     *       用<b>增量</b>断言（{@code before + 2}）而不是绝对值：同一引擎上还有别的用例建的会话。</li>
     * </ul>
     */
    @Test
    public void eachConnectionIsOneLocalPortAndOneEngineSession() throws Exception {
        FrameReceiver firstReceiver = new FrameReceiver();
        FrameReceiver secondReceiver = new FrameReceiver();
        UdpTransport first = open(firstReceiver);
        UdpTransport second = open(secondReceiver);
        try {
            assertFalse("两条连接必须绑到不同的本地端口（复用端口会把多个玩家算成一个会话）",
                    first.localPort() == second.localPort());

            // 会话数的基准必须取在【两条连接发出任何数据报之前】：认领本身就是那第一个数据报。
            int before = transportManager.getRegisteredSessionCount();
            claim(first, firstReceiver);
            claim(second, secondReceiver);

            request(first, firstReceiver);
            request(first, firstReceiver);
            request(second, secondReceiver);

            assertEquals("两条连接必须各建一个会话，且同一连接连发多条不会再建",
                    before + 2, transportManager.getRegisteredSessionCount());
        } finally {
            first.close();
            second.close();
        }
    }

    /**
     * <b>大请求不被服务端截断</b>：一条 3000 字节载荷的请求（帧 &gt; 2048）必须能拿到响应。
     * <p>
     * 守的是引擎侧 {@code udp.maxDatagramBytes}（默认自动 = 4 + {@code tcpInByteNumLimit}）：
     * 小于它时数据报被内核截断，引擎把它当半截帧丢弃 —— 客户端只会看到"没响应"。
     */
    @Test
    public void largeRequestDatagramIsNotTruncated() throws Exception {
        FrameReceiver receiver = new FrameReceiver();
        UdpTransport transport = open(receiver);
        try {
            claim(transport, receiver);
            byte[] frame = pingFrame(3000);
            assertTrue("这条用例的前提是数据报大于 Netty 的默认接收上限 2048，实际 " + frame.length,
                    frame.length > 2048);
            transport.send(frame);
            String response = receiver.next(WAIT);
            assertTrue("大于 2048 字节的请求必须被服务端完整收到：" + response,
                    response.contains("serverTimestamp"));
        } finally {
            transport.close();
        }
    }

    /**
     * <b>大响应不被客户端截断</b>：冒充服务端的裸 {@link DatagramSocket} 回一个
     * 3000 字节载荷的合法帧，客户端必须完整收到。
     * <p>
     * <b>为什么用裸 socket 而不是走引擎</b>：这条要守的是<b>客户端</b>的接收上限
     * （{@code FixedRecvByteBufAllocator}），需要一个"确定很大的响应"，而引擎的心跳响应只有
     * 几十字节。用裸 socket 直接构造大数据报，既精确又不给引擎加测试专用的回显逻辑。
     */
    @Test
    public void largeResponseDatagramIsReceivedWithoutTruncation() throws Exception {
        FrameReceiver receiver = new FrameReceiver();
        UdpTransport transport = open(receiver);
        DatagramSocket fakeServer = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        try {
            byte[] frame = pingFrame(3000);
            assertTrue("这条用例的前提是数据报大于 Netty 的默认接收上限 2048，实际 " + frame.length,
                    frame.length > 2048);

            fakeServer.send(new DatagramPacket(frame, frame.length,
                    new InetSocketAddress("127.0.0.1", transport.localPort())));

            String received = receiver.next(WAIT);
            assertEquals("大响应必须被完整收到（接收上限没设够就会被静默截断）",
                    frame.length - 5, received.getBytes(StandardCharsets.UTF_8).length);
        } finally {
            fakeServer.close();
            transport.close();
        }
    }

    /** {@code close} 幂等；关闭后 {@code isActive()} 为 false 且不能再发（必须可见地失败）。 */
    @Test
    public void closeIsIdempotentAndStopsSending() throws Exception {
        FrameReceiver receiver = new FrameReceiver();
        UdpTransport transport = open(receiver);
        assertTrue("绑定成功后必须处于可用状态", transport.isActive());
        transport.close();
        transport.close();
        assertFalse("关闭后 isActive() 必须为 false", transport.isActive());
        try {
            transport.send(pingFrame(0));
            fail("关闭后 send 必须抛 IllegalStateException，而不是静默丢弃");
        } catch (IllegalStateException expected) {
            assertTrue("异常信息要说明是「连接不可用」：" + expected.getMessage(),
                    expected.getMessage().contains("连接不可用"));
        }
    }

    /**
     * 地址与 scheme 的三类错误都必须可见地失败（而不是"连上了但收不到响应"）。
     * <p>
     * 三条都是配置写错的常见形态，症状都是"没响应"：scheme 写错、从 websocket 切过来时
     * {@code path} 留在配置里（{@code fleet.xml} 的默认值就是 {@code /ws}）、端口没写。
     */
    @Test
    public void addressAndSchemeErrorsAreVisible() {
        Transport.ByteSink sink = (bytes, offset, length) -> { };
        // 工厂建一次、用完关掉：三个断言各建一个工厂会留下三个事件循环组（每个 2×核数线程）。
        UdpTransport.Factory factory = new UdpTransport.Factory(1);
        try {
            IllegalArgumentException scheme = assertThrows(IllegalArgumentException.class,
                    () -> factory.open(URI.create("ws://127.0.0.1:61236/ws"), sink));
            assertTrue("scheme 写错要指出只支持 udp://：" + scheme.getMessage(),
                    scheme.getMessage().contains("只支持 udp://"));

            IllegalArgumentException path = assertThrows(IllegalArgumentException.class,
                    () -> factory.open(URI.create("udp://127.0.0.1:61236/ws"), sink));
            assertTrue("带 path 要说明「UDP 端点没有路径」并指路（改 transport 时记得去掉 fleet.xml 的 path）："
                    + path.getMessage(), path.getMessage().contains("没有路径"));

            IllegalArgumentException port = assertThrows(IllegalArgumentException.class,
                    () -> factory.open(URI.create("udp://127.0.0.1"), sink));
            assertTrue("缺端口要明确说出来（UDP 没有默认端口可回落）：" + port.getMessage(),
                    port.getMessage().contains("缺少端口"));
        } finally {
            factory.close();
        }
    }

    /** {@link TransportSelector} 真的注册了 {@code udp}，且不认识的名字会把可选值列全。 */
    @Test
    public void selectorRegistersUdpAndListsChoices() throws Exception {
        TransportFactory factory = TransportSelector.create(TransportSelector.UDP,
                URI.create("udp://127.0.0.1:61236"), 1);
        try {
            assertEquals("udp", factory.protocol());
            assertTrue("按名字建出来的必须是 UDP 载体，实际=" + factory.getClass().getName(),
                    factory instanceof UdpTransport.Factory);
        } finally {
            factory.close();
        }

        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
                () -> TransportSelector.create("kcp", URI.create("udp://127.0.0.1:61236"), 1));
        assertTrue("不认识的名字必须把可选值列全（含 udp）：" + unknown.getMessage(),
                unknown.getMessage().contains(TransportSelector.UDP));
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static UdpTransport open(FrameReceiver receiver) throws Exception {
        return udpFactory.open(receiver);
    }

    /**
     * <b>认领</b>这条连接：引擎侧"未认领的 UDP 会话什么都不通"（连心跳都被整包丢弃），
     * 所以每个要收发业务消息的用例都必须先走这一步。
     * <p>
     * 票由引擎的凭证登记表签发，而且必须绑到<b>引擎里真实存在的那条会话</b>上
     * （2026-10-16，D5 之后）：登记表会拿绑定去问"签发它的可靠会话还在不在"，
     * 而引擎在<b>每个已认领会话的业务数据报</b>上也会再查一次"归属还在不在" ——
     * 绑一个编造的标识符会让认领直接被拒（{@code EXPIRED}），
     * 就算硬写进去，那条会话的<b>第一个业务数据报</b>也会被丢弃并关掉。
     * <p>
     * 本用例的引擎<b>只配了 UDP 端点</b>，没有可靠通道，所以这里先发一个形状不完整的数据报
     * 把服务端会话建出来（会话由源地址建立），拿它当"可靠会话"用 ——
     * 真实的"TCP 登录 → 拿票"路径由 engine 侧的 {@code UdpSessionBindingTest} 与基准工具的
     * 测试登录覆盖。本用例要守的是<b>载体</b>：它得能把 22 字节的认领帧当一个数据报发出去、
     * 并把 6 字节应答收回来。
     */
    private static void claim(UdpTransport transport, FrameReceiver receiver) throws Exception {
        byte[] token = transportManager.getUdpClaimRegistry().issue(awaitServerSession(transport));
        transport.send(claimFrame(token));
        int code = receiver.nextClaimAck(WAIT);
        assertEquals("认领必须回 OK（结果码 " + CLAIM_CODE_OK + "），实际=" + code
                + "（BAD_TOKEN=1 / EXPIRED=2 / ALREADY_USED=3 / BAD_VERSION=4）", CLAIM_CODE_OK, code);
    }

    /**
     * 先发一个"形状不完整"的数据报让服务端建出本连接的会话，再轮询会话表拿到它。
     * <p>
     * 那个数据报刻意只有 4 字节（够建会话、又窥探不到类型 → 在"未认领"那条分支被丢弃，
     * 不产生任何副作用、也没有应答可等），所以只能轮询 —— 而认领本身需要它的句柄。
     */
    private static UdpSessionImpl awaitServerSession(UdpTransport transport) throws Exception {
        transport.send(new byte[]{0, 0, 0, 1});
        InetSocketAddress peer = new InetSocketAddress("127.0.0.1", transport.localPort());
        UdpSessionManager sessionManager =
                ((UdpNettyEngine) transportManager.getTransportEngines().get(0)).getSessionManager();
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            UdpSessionImpl session = sessionManager.sessionFor(peer);
            if (session != null) {
                return session;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("5 秒内没能为 " + peer + " 建出服务端会话（引擎没处理那个数据报？）");
    }

    /**
     * 认领帧：{@code [4字节长度=18][UDP_CLAIM=101][1字节版本=1][16字节 token]}，共 22 字节。
     * <p>
     * 手写（引擎侧不产生认领帧 —— 它是客户端的东西），并在这里把长度固定：
     * 长度不对的表现是"服务端整包丢弃、客户端一直超时"，两边都不报错。
     */
    private static byte[] claimFrame(byte[] token) {
        assertEquals("token 必须是 16 字节", 16, token.length);
        byte[] frame = new byte[CLAIM_FRAME_BYTES];
        int length = CLAIM_FRAME_BYTES - 4;
        frame[0] = (byte) (length >>> 24);
        frame[1] = (byte) (length >>> 16);
        frame[2] = (byte) (length >>> 8);
        frame[3] = (byte) length;
        frame[4] = 101;
        frame[5] = 1;
        System.arraycopy(token, 0, frame, 6, token.length);
        return frame;
    }

    /** 发一条心跳并等它的响应（阻塞）。 */
    private static String request(UdpTransport transport, FrameReceiver receiver) throws Exception {
        transport.send(pingFrame(0));
        return receiver.next(WAIT);
    }

    /**
     * 心跳帧：{@code [4字节长度][1字节类型][JSON 载荷]}，长度 = 1 + 载荷长度。
     * <p>
     * 手写而不是走 {@link MessageCodec#encode}：心跳帧<b>没有 cmd 字段</b>，而
     * {@code encode} 按 {@code [len][type][cmdLen][cmd][payload]} 写 —— 用它会多一个
     * {@code cmdLen=0} 字节，被引擎当成 JSON 的第一个字符。同口径的写法见
     * {@code RunOwnEngineBaseline.LoadMode#encodeFrame}。
     *
     * @param fillerBytes 在合法 JSON 后面补的空格数（凑载荷长度用；引擎对 JSON 里的空格不敏感）
     */
    private static byte[] pingFrame(int fillerBytes) {
        byte[] base = ("{\"clientTimestamp\":" + (System.currentTimeMillis() % 1_000_000) + ".0}")
                .getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[base.length + Math.max(0, fillerBytes)];
        System.arraycopy(base, 0, payload, 0, base.length);
        Arrays.fill(payload, base.length, payload.length, (byte) ' ');

        byte[] frame = new byte[4 + 1 + payload.length];
        frame[0] = (byte) ((1 + payload.length) >>> 24);
        frame[1] = (byte) ((1 + payload.length) >>> 16);
        frame[2] = (byte) ((1 + payload.length) >>> 8);
        frame[3] = (byte) (1 + payload.length);
        frame[4] = PING_PONG;
        System.arraycopy(payload, 0, frame, 5, payload.length);
        return frame;
    }

    /**
     * 收字节 → 按长度前缀切帧 → 按类型分派（心跳入 {@link #bodies}、认领应答入
     * {@link #claimAcks}），供用例线程同步取。
     * <p>
     * 它同时承担"帧对齐"的观测：每次回调（= 一个数据报）之后累积器必须为空，
     * 否则 {@link #datagramsWithLeftoverBytes()} 会 +1（见 {@link #oneDatagramIsExactlyOneFrame}）。
     * <p>
     * <b>为什么要按类型分派、而不是把认领应答也写入 {@code bodies}</b>：认领是每个连接
     * <b>一次性</b>的准备动作，它那 6 字节的应答若留在 {@code bodies} 里，后面每个用例的
     * "读一条心跳响应"都会先读到它 —— 失败现象是"响应里没有 serverTimestamp"，
     * 看起来像服务端回错了东西。
     */
    private static final class FrameReceiver implements Transport.ByteSink {

        private byte[] buffer = new byte[8 * 1024];
        private int size;
        private final BlockingQueue<byte[]> bodies = new LinkedBlockingQueue<>();
        private final BlockingQueue<Integer> claimAcks = new LinkedBlockingQueue<>();
        private final AtomicInteger datagramsWithLeftover = new AtomicInteger();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        @Override
        public void accept(byte[] bytes, int offset, int length) {
            try {
                append(bytes, offset, length);
                while (true) {
                    Frame frame = pollFrame();
                    if (frame == null) {
                        break;
                    }
                    if (frame.type == PING_PONG) {
                        bodies.add(frame.body);
                    } else if (frame.type == CLAIM_ACK) {
                        // 应答体就是 1 字节结果码
                        claimAcks.add(frame.body.length == 1 ? (frame.body[0] & 0xFF) : -1);
                    } else {
                        throw new IllegalStateException("响应类型既不是心跳也不是认领应答：" + frame.type);
                    }
                }
                if (size != 0) {
                    datagramsWithLeftover.incrementAndGet();
                }
            } catch (Throwable t) {
                // 在 I/O 线程上抛会把错误吞进 Netty 的管线里（现象只是"收不到响应"），
                // 所以记下来、由用例线程抛出，失败信息才读得出根因。
                failure.compareAndSet(null, t);
            }
        }

        private void append(byte[] bytes, int offset, int length) {
            if (size + length > buffer.length) {
                buffer = Arrays.copyOf(buffer, Math.max(size + length, buffer.length * 2));
            }
            System.arraycopy(bytes, offset, buffer, size, length);
            size += length;
        }

        /** 取出一条完整帧；不足一帧返回 {@code null}（长度前缀非法时抛）。 */
        private Frame pollFrame() {
            if (size < 5) {
                return null;
            }
            int declared = ((buffer[0] & 0xFF) << 24) | ((buffer[1] & 0xFF) << 16)
                    | ((buffer[2] & 0xFF) << 8) | (buffer[3] & 0xFF);
            if (declared < 1 || declared > 1024 * 1024) {
                throw new IllegalStateException("响应长度前缀不合理：" + declared
                        + "（数据报没落在帧边界上？）");
            }
            if (size < 4 + declared) {
                return null;
            }
            byte type = buffer[4];
            byte[] body = Arrays.copyOfRange(buffer, 5, 4 + declared);
            int rest = size - 4 - declared;
            System.arraycopy(buffer, 4 + declared, buffer, 0, rest);
            size = rest;
            return new Frame(type, body);
        }

        String next(Duration timeout) throws InterruptedException {
            byte[] body = bodies.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            Throwable cause = failure.get();
            if (cause != null) {
                throw new AssertionError("拆帧时抛错（数据报不是整数条完整帧？）", cause);
            }
            assertNotNull("等待响应超时（" + timeout + "）：服务端没回，或回的数据报没被完整收到", body);
            return new String(body, StandardCharsets.UTF_8);
        }

        /** 读一条认领应答的结果码（{@code -1} = 应答形状不对）。 */
        int nextClaimAck(Duration timeout) throws InterruptedException {
            Integer code = claimAcks.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            Throwable cause = failure.get();
            if (cause != null) {
                throw new AssertionError("拆帧时抛错（数据报不是整数条完整帧？）", cause);
            }
            assertNotNull("等待认领应答超时（" + timeout + "）：服务端没回，或回的数据报没被完整收到", code);
            return code;
        }

        int datagramsWithLeftoverBytes() {
            return datagramsWithLeftover.get();
        }

        /** 一条完整帧：类型字节 + 它之后的 body。 */
        private static final class Frame {

            private final byte type;
            private final byte[] body;

            private Frame(byte type, byte[] body) {
                this.type = type;
                this.body = body;
            }
        }
    }
}
