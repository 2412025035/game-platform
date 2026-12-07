package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;
import com.zyd.game.engine.transport.tls.TlsTestFixture;
import com.zyd.game.engine.transport.udp.UdpNettyEngine;
import com.zyd.game.engine.transport.websocket.WebSocketNettyEngine;
import com.zyd.game.engine.transport.kcp.KcpNettyEngine;

/**
 * 守住"传输引擎列表由配置决定"这件事：{@code transportEngines} 配了必须真的生效，
 * 配错必须<b>在启动期可见地失败</b>。
 *
 * <p>
 * <b>为什么需要它（2026-10-13 修掉的静默失效）</b>：过去
 * {@code TransportManager.createTransportEngine()} <b>硬编码</b> {@code new TCPNettyEngine(server)}，
 * 而 {@code transport.yaml} 里的 {@code transportEngine.className} 注释示例写着
 * {@code WebSocketNettyEngine} —— 配置看起来完全正常，但<b>没有任何代码读它</b>，
 * 于是 WebSocket 这条路径不可达。这类"配了不生效"在本仓库被反复强调：
 * 它不报错，只是让运维以为改配置就能换实现。
 *
 * <p>
 * <b>2026-10-14 改成列表</b>：单个类名只能表达"二选一"，而实际要的是"TCP 与 WebSocket
 * 同时对外服务"。列表化之后多出两类配置错误，都必须<b>在启动期</b>报出来
 * （不要留给 Netty 的 {@code bind()}：{@code Address already in use} 指向网络层，
 * 看不出是配置问题）：<b>端点没写 port</b>、<b>两个端点端口重复</b>。
 *
 * <p>
 * <b>两条互补的断言</b>：
 * <ul>
 * <li><b>解析</b>（{@link #unconfiguredDefaultsToTcpNettyEngine} 等）：类名 → 类型 的规则
 * （未配置 = TCP；非法配置必须可见地失败，不静默回退）；</li>
 * <li><b>接线</b>（{@link #bothEnginesAreCreatedWithTheirOwnPorts}）：从
 * {@code transport.yaml} 写进去的列表，经过 {@code EngineConfig} 读到、再由
 * {@code TransportManager} 真的创建成那两个类、各自带自己的端口。
 * 只测解析不测接线，等于没测"配置是否被读"。</li>
 * </ul>
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code createTransportEngines} 改回"只建一个 TCP" →
 * {@link #bothEnginesAreCreatedWithTheirOwnPorts} 失败（只拿到 1 个引擎）；
 * 把端口校验删掉 → {@link #entryWithoutPortFailsVisibly} 与
 * {@link #duplicatePortsFailVisibly} 失败（本该抛异常却拿到引擎）。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；系统属性在本类内设置并在 {@link #restore()} 还原。
 * 这里只<b>构造</b>传输引擎，不调用它的 {@code execute()}（那才会绑定端口），
 * 所以用例不起服务器、不占端口 —— "真的绑上了并且能响应请求"由
 * {@code MultiTransportServeTest} 覆盖。
 */
public class TransportEngineSelectionTest {

    private static final String CONFIG_PATH = SystemPropertyKeys.CONFIG_PATH;
    private static final String WORKSPACE_PATH = SystemPropertyKeys.WORKSPACE_CONFIG_PATH;

    private String originalConfigPath;
    private String originalWorkspacePath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(CONFIG_PATH);
        originalWorkspacePath = System.getProperty(WORKSPACE_PATH);
    }

    @After
    public void restore() {
        restore(CONFIG_PATH, originalConfigPath);
        restore(WORKSPACE_PATH, originalWorkspacePath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /** 未配置（{@code null} 或空白）→ 默认 TCP；这是 {@code transport.yaml} 里写明的默认值。 */
    @Test
    public void unconfiguredDefaultsToTcpNettyEngine() {
        assertEquals(TCPNettyEngine.class, TransportManager.resolveTransportEngineClass(null));
        assertEquals(TCPNettyEngine.class, TransportManager.resolveTransportEngineClass("   "));
    }

    /** 配了全限定类名 → 解析成那个类（当前仓库里可选的另一实现是 WebSocket）。 */
    @Test
    public void configuredClassNameResolvesToThatClass() {
        assertEquals(WebSocketNettyEngine.class,
                TransportManager.resolveTransportEngineClass(WebSocketNettyEngine.class.getName()));
        assertEquals(TCPNettyEngine.class,
                TransportManager.resolveTransportEngineClass(TCPNettyEngine.class.getName()));
    }

    /** 类名写错（不存在）→ 抛异常，且消息里带上是哪个类名（不要静默回退 TCP）。 */
    @Test
    public void unknownClassNameFailsVisibly() {
        String bad = "com.zyd.game.engine.transport.tcp.NoSuchTransportEngine";
        try {
            TransportManager.resolveTransportEngineClass(bad);
            fail("类名不存在时必须抛 IllegalStateException，而不是回退到某个默认实现");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须带上配错的类名，便于直接定位：" + e.getMessage(),
                    e.getMessage().contains(bad));
        }
    }

    /** 配了一个"存在但不是传输引擎"的类 → 抛异常并指出期望的父类型（同样不要静默回退）。 */
    @Test
    public void classThatIsNotATransportEngineFailsVisibly() {
        String bad = String.class.getName();
        try {
            TransportManager.resolveTransportEngineClass(bad);
            fail("不是 AbstractTransportEngine 子类时必须抛 IllegalStateException");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须带上配错的类名：" + e.getMessage(), e.getMessage().contains(bad));
        }
    }

    /**
     * 没配（{@code transportEngines} 为空）→ 真的创建成<b>单个</b>默认 TCP 引擎，
     * 端口取 {@code tcpServerPort}（改造前的行为，向后兼容）。
     */
    @Test
    public void unconfiguredCreationIsOneTcpEngineOnTcpServerPort() throws Throwable {
        List<AbstractTransportEngine> engines = createEngines("# 故意不配 transportEngines\n", 61234);

        assertEquals("未配置时必须只有 1 个引擎", 1, engines.size());
        assertTrue("未配置时必须创建 TCPNettyEngine，实际是 " + engines.get(0).getClass().getName(),
                engines.get(0) instanceof TCPNettyEngine);
        assertEquals("端口必须取 tcpServerPort", 61234, engines.get(0).getPort());
    }

    /**
     * 接线（最重要的一条）：列表里写两个端点 → 真的创建成两个引擎，各自带自己的端口，
     * 顺序与配置一致。这就是"TCP 与 WebSocket 同时对外服务"的装配层证明。
     */
    @Test
    public void bothEnginesAreCreatedWithTheirOwnPorts() throws Throwable {
        List<AbstractTransportEngine> engines = createEngines(String.join("\n",
                "transportEngines:",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 61234",
                "  - className: \"" + WebSocketNettyEngine.class.getName() + "\"",
                "    port: 61235",
                ""), 61234);

        assertEquals("列表里有 2 项就必须创建 2 个引擎", 2, engines.size());
        assertTrue("第 1 项应当是 TCPNettyEngine，实际是 " + engines.get(0).getClass().getName(),
                engines.get(0) instanceof TCPNettyEngine);
        assertTrue("第 2 项应当是 WebSocketNettyEngine，实际是 " + engines.get(1).getClass().getName(),
                engines.get(1) instanceof WebSocketNettyEngine);
        assertEquals("第 1 个引擎必须用第 1 项自己的端口", 61234, engines.get(0).getPort());
        assertEquals("第 2 个引擎必须用第 2 项自己的端口（改造前两个引擎都读 tcpServerPort，"
                + "第二个必然 bind 失败）", 61235, engines.get(1).getPort());
    }

    /** {@code className} 省略 = 默认 TCP；{@code port: 0} = OS 分配临时端口，是合法值。 */
    @Test
    public void classNameIsOptionalAndPortZeroMeansOsAssigned() throws Throwable {
        List<AbstractTransportEngine> engines = createEngines(String.join("\n",
                "transportEngines:",
                "  - port: 0",
                ""), 61234);

        assertEquals(1, engines.size());
        assertTrue("省略 className 时必须默认 TCP，实际是 " + engines.get(0).getClass().getName(),
                engines.get(0) instanceof TCPNettyEngine);
        assertEquals("port: 0 必须原样传给引擎（由 OS 分配），不能被改成 tcpServerPort",
                0, engines.get(0).getPort());
    }

    /**
     * 端点没写 {@code port} → 启动期失败，且消息里指名是第几项。
     * <p>
     * <b>为什么不能回落到 {@code tcpServerPort}</b>：两个端点都会拿到同一个端口，
     * 第二个在 {@code bind()} 时报 {@code Address already in use} —— 那个报错指向网络层，
     * 排查方向会被引到端口占用上，而不是"配置漏了一个键"。
     */
    @Test
    public void entryWithoutPortFailsVisibly() throws Throwable {
        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                    ""), 61234);
            fail("端点没写 port 时必须抛 IllegalStateException，而不是回落到 tcpServerPort");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名是列表里的第几项：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[0]"));
        }
    }

    /** 两个端点配同一个端口 → 启动期失败（一个端口只能绑一个引擎），并指名两项。 */
    @Test
    public void duplicatePortsFailVisibly() throws Throwable {
        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                    "    port: 61234",
                    "  - className: \"" + WebSocketNettyEngine.class.getName() + "\"",
                    "    port: 61234",
                    ""), 61234);
            fail("端口重复时必须抛 IllegalStateException，而不是留到 bind 报 Address already in use");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须同时指出重复的两项：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[1]") && e.getMessage().contains("transportEngines[0]"));
        }
    }

    /**
     * 接线（TLS 那一段，2026-10-14 晚）：{@code transportEngines[].tls} 必须真的被读到，
     * 并一路传到<b>引擎构造期</b>。
     * <p>
     * <b>怎么在不起服务器、不发连接的前提下断言"TLS 被接线了"</b>：让 {@code tls} 块里的
     * 证书指向一个不存在的文件 —— 引擎构造器会为此抛异常（{@code TlsContextFactory} 的红线：
     * 绝不允许"配了 TLS 实际跑明文"）。若 {@code tls} 这一段没被读、没被传下去，
     * 这里就<b>不会</b>抛异常，本用例失败。
     * <p>
     * "配了 TLS 真的能加密往返"由 {@code TlsTransportRoundTripTest} 用真实 socket 覆盖
     * （它走的是同一条"配置 → 端点 → 引擎"的路），所以这里只守接线，不重复绑端口。
     */
    @Test
    public void tlsBlockIsWiredIntoTheEngine() throws Throwable {
        Path missingCert = Files.createTempDirectory("engine-transport-tls").resolve("no-such-cert.crt");
        String certPath = missingCert.toAbsolutePath().toString().replace('\\', '/');
        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + WebSocketNettyEngine.class.getName() + "\"",
                    "    port: 61235",
                    "    tls:",
                    "      certFile: \"" + certPath + "\"",
                    "      keyFile: \"/also/missing.key\"",
                    ""), 61234);
            fail("tls 块里的证书不存在时必须在创建引擎时（启动期）失败 —— 这里没抛，"
                    + "说明 transportEngines[].tls 这一段根本没被读到");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名是列表里的第几项：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[0]"));
            assertTrue("异常消息必须带上出问题的路径：" + e.getMessage(),
                    e.getMessage().contains("no-such-cert.crt"));
        }
    }

    /**
     * 接线（UDP 那一段，2026-10-15）：{@code transportEngines[].udp} 必须真的被读到，
     * 并一路传到<b>引擎构造期</b>。
     * <p>
     * <b>怎么在不起服务器、不发数据报的前提下断言"udp 块被接线了"</b>：{@code maxDatagramBytes}
     * 允许的最小值由 {@code engine.yaml} 的 {@code tcpInByteNumLimit} 推导
     * （{@code 4 + 它}）—— 所以把 {@code engine.yaml} 钉成 {@code tcpInByteNumLimit: 4096}
     * 之后，"自动值"= 4100：<b>4099 必须被拒绝、4100 必须被接受</b>。
     * 若 {@code udp} 这一段没被读、没被传下去，4099 这一侧就<b>不会</b>抛异常，用例失败。
     * 边界值（正好等于）也一起断言，防止"校验写成 {@code <} 或 {@code <=} 反了"这类错。
     * <p>
     * "配了 udp 真的按那个上限收数据报"由 {@code UdpTransportRoundTripTest} 用真实
     * {@code DatagramSocket} 覆盖（它走的是同一条"配置 → 端点 → 引擎"的路），
     * 所以这里只守接线，不重复绑端口。
     */
    @Test
    public void udpMaxDatagramBytesIsWiredIntoTheEngine() throws Throwable {
        String engineYaml = "tcpServerPort: 61234\ntcpInByteNumLimit: 4096\n";

        // 比自动值（4 + 4096 = 4100）小 1：必须启动期失败并点名两个键
        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                    "    port: 61234",
                    "    udp:",
                    "      maxDatagramBytes: 4099",
                    ""), engineYaml);
            fail("maxDatagramBytes 小于自动值（4 + tcpInByteNumLimit）时必须启动期失败 —— 这里没抛，"
                    + "说明 transportEngines[].udp 这一段根本没被读到");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名是列表里的第几项：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[0]"));
            assertTrue("异常消息必须点名两个键（udp.maxDatagramBytes 与 tcpInByteNumLimit）：" + e.getMessage(),
                    e.getMessage().contains("maxDatagramBytes") && e.getMessage().contains("tcpInByteNumLimit"));
        }

        // 正好等于自动值：必须被接受（边界）
        List<AbstractTransportEngine> engines = createEngines(String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 61234",
                "    udp:",
                "      maxDatagramBytes: 4100",
                ""), engineYaml);
        assertEquals("配了合法的 udp 块之后仍必须创建出那一个引擎", 1, engines.size());
        assertTrue("必须真的创建成 UDP 引擎，实际=" + engines.get(0).getClass().getName(),
                engines.get(0) instanceof UdpNettyEngine);
    }

    /**
     * {@code udp} 块只对 UDP 端点有意义：配在 TCP / WebSocket 端点上必须<b>启动期失败</b>。
     * <p>
     * <b>为什么不能"忽略掉"</b>：两个端点的配置形状看起来一模一样（都是 {@code className}
     * + {@code port} + 一个可选块），静默忽略就是本仓库反复强调的"配了不生效"——
     * 运维以为调大了 UDP 的接收上限，实际读的是 TCP 端点，而且不报错。
     */
    @Test
    public void udpBlockOnANonUdpEndpointFailsVisibly() throws Throwable {
        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                    "    port: 61234",
                    "    udp:",
                    "      maxDatagramBytes: 4096",
                    ""), 61234);
            fail("udp 块配在 TCP 端点上必须启动期失败（否则就是「配了不生效」）");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名是第几项、配的是哪个类、应该用哪个类：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[0]")
                            && e.getMessage().contains(TCPNettyEngine.class.getName())
                            && e.getMessage().contains(UdpNettyEngine.class.getName()));
        }
    }

    /**
     * <b>`tls` 块配在 UDP 端点上 → 启动期失败</b>（2026-10-19 加，TLS 的红线）。
     * <p>
     * <b>为什么必须是失败而不是告警</b>：{@code AbstractTransportEngine} 的构造器会照常建出
     * {@code SslContext}（所以证书写错也会报错，看起来一切正常），但
     * {@code NettyDatagramTransportEngine} <b>从不</b>把 {@code SslHandler} 插进管线 ——
     * 于是这条端点实际跑的是<b>明文</b>。从外部完全看不出来（端口开着、包也能收发），
     * 而部署的人以为"这条通道加密了"。
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：删掉 {@code TransportManager.createTransportEngines} 里
     * 那段 {@code tls != null && UDP} 判断 → 本用例失败（引擎被正常创建，明文端点静默起来了）。
     */
    @Test
    public void tlsBlockOnAUdpEndpointFailsVisibly() throws Throwable {
        try {
            // 用【真实可用的】证书：否则先抛的是 TlsContextFactory 的"文件不存在"，
            // 那样即使把本守卫删掉，用例也会因为"另一条报错"而失败 —— 判据就失效了。
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                    "    port: 61234",
                    "    tls:",
                    "      certFile: \"" + escapeYaml(TlsTestFixture.serverCert()) + "\"",
                    "      keyFile: \"" + escapeYaml(TlsTestFixture.serverKey()) + "\"",
                    ""), 61234);
            fail("tls 块配在 UDP 端点上必须启动期失败：TLS 只在 TCP/WS 上生效，"
                    + "静默忽略等于「以为加密了、其实在传明文」");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名是第几项、哪个键、以及为什么：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[0]")
                            && e.getMessage().contains("tls")
                            && e.getMessage().contains("明文"));
        }
    }

    /**
     * 接线（KCP 那一段，2026-10-17）：{@code transportEngines[].kcp} 必须真的被读到，
     * 并一路传到<b>引擎构造期</b>。
     * <p>
     * <b>怎么在不起服务器、不发数据报的前提下断言“kcp 块被接线了”</b>：
     * ① 非法值（{@code interval: 5}，KCP 会静默夹到 10）必须启动期失败并点名 {@code kcp.interval}；
     * ② 合法值（{@code mtu: 1200}）必须真的进了引擎（{@link KcpNettyEngine#parameters()}）。
     * 只测 ① 会漏掉“校验读了配置、但参数没传给引擎”这种半接线。
     */
    @Test
    public void kcpBlockIsWiredIntoTheEngine() throws Throwable {
        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                    "    port: 61237",
                    "    kcp:",
                    "      interval: 5",
                    ""), 61234);
            fail("kcp.interval 小于 10 时必须启动期失败 —— 这里没抛，说明 kcp 块根本没被读到");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名是列表里的第几项与哪个键：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[0]")
                            && e.getMessage().contains("kcp.interval"));
        }

        List<AbstractTransportEngine> engines = createEngines(String.join("\n",
                "transportEngines:",
                "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                "    port: 61237",
                "    kcp:",
                "      mtu: 1200",
                ""), 61234);
        assertEquals(1, engines.size());
        assertTrue("必须真的创建成 KCP 引擎，实际=" + engines.get(0).getClass().getName(),
                engines.get(0) instanceof KcpNettyEngine);
        assertEquals("kcp.mtu 必须一路传到引擎（校验读了配置不等于参数传下去了）",
                1200, ((KcpNettyEngine) engines.get(0)).parameters().mtu());
    }

    /** {@code kcp} 块只对 KCP 端点有意义：配在 TCP 端点上必须启动期失败（与 udp 块同一条判据）。 */
    @Test
    public void kcpBlockOnANonKcpEndpointFailsVisibly() throws Throwable {
        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                    "    port: 61234",
                    "    kcp:",
                    "      mtu: 1200",
                    ""), 61234);
            fail("kcp 块配在 TCP 端点上必须启动期失败（否则就是「配了不生效」）");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名是第几项、配的是哪个类、应该用哪个类：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[0]")
                            && e.getMessage().contains(TCPNettyEngine.class.getName())
                            && e.getMessage().contains(KcpNettyEngine.class.getName()));
        }
    }

    /**
     * <b>{@code tls} 块配在 KCP 端点上 → 启动期失败</b>（与裸 UDP 同一条红线）。
     * <p>
     * TLS 只在 TCP/WebSocket 上生效；KCP 端点的加密走 {@code kcp.aead}（AES-256-GCM，默认关闭、
     * 配了就必须生效）。静默忽略的后果与裸 UDP 完全一样：端点实际跑明文，而部署的人以为它加密了。
     */
    @Test
    public void tlsBlockOnAKcpEndpointFailsVisibly() throws Throwable {
        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                    "    port: 61237",
                    "    tls:",
                    "      certFile: \"" + escapeYaml(TlsTestFixture.serverCert()) + "\"",
                    "      keyFile: \"" + escapeYaml(TlsTestFixture.serverKey()) + "\"",
                    ""), 61234);
            fail("tls 块配在 KCP 端点上必须启动期失败：TLS 只在 TCP/WS 上生效，"
                    + "静默忽略等于「以为加密了、其实在传明文」");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须指名是第几项、哪个键、以及为什么：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[0]")
                            && e.getMessage().contains("tls")
                            && e.getMessage().contains("明文"));
        }
    }

    /**
     * 接线（KCP 的 AEAD，2026-10-17）：{@code kcp.aead} 必须真的被读到、并在<b>构造期</b>校验。
     * <p>
     * 三条断言：① 合法密钥 + keyId 真的进了引擎参数；② 非法 hex → 启动期失败并点名
     * {@code kcp.aead.key}；③ 启用 AEAD 后 {@code mtu + 33 > 1500} → 启动期失败并点名
     * {@code kcp.mtu}（加密的固定开销必须算进 MTU 预算，否则线上数据报会超过路径 MTU）。
     */
    @Test
    public void kcpAeadIsWiredIntoTheEngine() throws Throwable {
        String key = "000102030405060708090a0b0c0d0e0f"
                + "101112131415161718191a1b1c1d1e1f";

        List<AbstractTransportEngine> engines = createEngines(String.join("\n",
                "transportEngines:",
                "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                "    port: 61237",
                "    kcp:",
                "      aead:",
                "        key: \"" + key + "\"",
                "        keyId: 7",
                ""), 61234);
        assertTrue(engines.get(0) instanceof KcpNettyEngine);
        assertNotNull("kcp.aead 必须真的进了引擎参数",
                ((KcpNettyEngine) engines.get(0)).parameters().aead());
        assertEquals("keyId 必须一路传下去", 7,
                ((KcpNettyEngine) engines.get(0)).parameters().aead().keyId());

        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                    "    port: 61237",
                    "    kcp:",
                    "      aead:",
                    "        key: \"not-hex\"",
                    ""), 61234);
            fail("非法 hex 必须启动期失败（配了加密就必须生效，不能静默退回明文）");
        } catch (IllegalStateException e) {
            assertTrue("异常必须点名 kcp.aead.key：" + e.getMessage(),
                    e.getMessage().contains("kcp.aead.key"));
        }

        try {
            createEngines(String.join("\n",
                    "transportEngines:",
                    "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                    "    port: 61237",
                    "    kcp:",
                    "      mtu: 1480",
                    "      aead:",
                    "        key: \"" + key + "\"",
                    ""), 61234);
            fail("启用 AEAD 时 mtu + 33 不能超过 1500（否则线上数据报会超过路径 MTU）");
        } catch (IllegalStateException e) {
            assertTrue("异常必须点名 kcp.mtu 并说明 AEAD 开销：" + e.getMessage(),
                    e.getMessage().contains("kcp.mtu") && e.getMessage().contains("AEAD"));
        }
    }

    /** YAML 里 Windows 路径含反斜杠：统一成斜杠（SnakeYAML 里双引号串的反斜杠是转义符）。 */
    private static String escapeYaml(java.nio.file.Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/');
    }

    /**
     * <b>配置差集</b>：配了 {@code transportEngines} 之后 {@code tcpServerPort} 不再被读 ——
     * 必须告警说明它不生效（否则"改了它、重启、发现没生效"会被查成端口/防火墙问题）。
     * <p>
     * 这里断言的是<b>纯函数</b>而不是日志：抓日志的用例在日志级别或 appender 一改就失效，
     * 而"这个键会不会被读"本身是个可以单独回答的问题。
     */
    @Test
    public void unusedTcpServerPortIsReportedWhenEndpointsAreConfigured() {
        String warning = TransportManager.describeUnusedTcpServerPort(61234, 2);
        assertTrue("配了端点时 tcpServerPort 不生效，必须给出提示", warning != null);
        assertTrue("提示必须点名那个键：" + warning, warning.contains("tcpServerPort"));
        assertTrue("提示必须说明改它不会有任何效果：" + warning, warning.contains("不生效"));
        assertTrue("提示必须指出真正的端口来源：" + warning, warning.contains("transportEngines[].port"));

        assertNull("没配 transportEngines 时它就是唯一端点的端口，不该告警",
                TransportManager.describeUnusedTcpServerPort(61234, 0));
    }

    /**
     * 回归守卫：<b>同一个 JVM 里可以创建多个传输引擎实例</b>（TCP 与 WebSocket 并存）。
     * <p>
     * <b>为什么需要它（实测踩到）</b>：Netty 的 {@code AttributeKey.newInstance(name)}
     * 每个 JVM 每个名字<b>只能调一次</b>，而两个传输引擎过去都把键建在<b>实例</b>字段上、
     * 名字都叫 {@code "session"}。后果有两个方向：
     * <ul>
     * <li>同一 JVM 建第二个 TCP 引擎 → {@code IllegalArgumentException: 'session' is already in use}；
     * 这直接推翻引擎文档里"重启请新建 GameServerEngine 实例"那条建议；</li>
     * <li>TCP 与 WebSocket 的键同名 → 两种传输在同一 JVM 里无法共存，
     * 而"同时启用两个引擎"正是 2026-10-14 要做的事。</li>
     * </ul>
     * 修法：两个键都改成 {@code static final}，且名字区分开（{@code tcpSession} / {@code webSocketSession}）。
     * 本用例用"同一份列表构造两轮、四个引擎都不抛异常"来守住它。
     */
    @Test
    public void multipleTransportEngineInstancesCanBeCreatedInOneJvm() throws Throwable {
        String yaml = String.join("\n",
                "transportEngines:",
                "  - className: \"" + TCPNettyEngine.class.getName() + "\"",
                "    port: 61234",
                "  - className: \"" + WebSocketNettyEngine.class.getName() + "\"",
                "    port: 61235",
                "");

        assertEquals("第一轮", 2, createEngines(yaml, 61234).size());
        assertEquals("第二轮（旧实现在第二个 TCP 引擎上抛 'session' is already in use）",
                2, createEngines(yaml, 61234).size());

        // 触发 WebSocket 侧会话属性键的初始化：键名若与 TCP 相同，这里会抛 ExceptionInInitializerError
        Class.forName("com.zyd.game.engine.transport.websocket.WebSocketBinaryFrameHandler", true,
                TransportEngineSelectionTest.class.getClassLoader());
    }

    /**
     * 用临时配置目录起一个"只加载配置、不启动"的引擎，并让它按 {@code transport.yaml} 建引擎。
     * <p>
     * 不调用 {@code engine.start()}：那会绑端口、起 Netty；这里只需要"配置 → 引擎列表"这一跳。
     *
     * @param transportYaml {@code transport.yaml} 的内容
     * @param tcpServerPort {@code engine.yaml} 里的端口（"未配置列表"时的默认端口）
     */
    private static List<AbstractTransportEngine> createEngines(String transportYaml, int tcpServerPort)
            throws Throwable {
        return createEngines(transportYaml, "tcpServerPort: " + tcpServerPort + "\n");
    }

    /**
     * 同上，但 {@code engine.yaml} 的内容由调用方给。
     * <p>
     * <b>为什么需要这个重载</b>：UDP 的自动接收上限由 {@code tcpInByteNumLimit} 推导
     * （{@code 4 + tcpInByteNumLimit}），所以"取值边界"这类用例必须能自己写这个键 ——
     * 否则断言会依赖随包发布的模板里那个数字（模板一改，用例就变成假失败）。
     *
     * @param transportYaml {@code transport.yaml} 的内容
     * @param engineYaml    {@code engine.yaml} 的内容
     */
    private static List<AbstractTransportEngine> createEngines(String transportYaml, String engineYaml)
            throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-transport-base");
        Path workspaceDir = Files.createTempDirectory("engine-transport-workspace");
        Files.writeString(baseDir.resolve("transport.yaml"), transportYaml, StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("engine.yaml"), engineYaml, StandardCharsets.UTF_8);
        System.setProperty(CONFIG_PATH, baseDir.toString());
        System.setProperty(WORKSPACE_PATH, workspaceDir.resolve("workspace.yaml").toString());
        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        return TransportManager.createTransportEngines(engine);
    }
}
