package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;
import com.zyd.game.engine.transport.udp.UdpConfig;
import com.zyd.game.engine.transport.udp.UdpNettyEngine;
import com.zyd.game.engine.transport.kcp.KcpNettyEngine;
import com.zyd.game.engine.transport.kcp.KcpParameters;

/**
 * 守住"<b>配置 → 认领凭证登记表</b>"这一跳（2026-10-15）。
 *
 * <p>
 * <b>为什么单独一条用例</b>：{@code udp.claimTimeoutMS} 同时是"认领凭证的有效期"与
 * "未认领会话的回收超时"，而它的读取点是
 * {@code TransportManager.createUdpClaimRegistry}（引擎级，取所有 UDP 端点的<b>最小值</b>）。
 * 这条链上的每一环都可能静默失效：
 * <ul>
 * <li>没有 UDP 端点却建出了登记表 → {@code completeLogin} 会返回一张<b>永远认领不了</b>的
 * 凭证（客户端把凭证放进登录响应，然后一直等不到应答）；</li>
 * <li>TTL 读成了别的键或写死的默认值 → "我把凭证有效期调成 1 秒"变成"其实是 5 秒"，
 * 而安全参数变宽不会有任何报错；</li>
 * <li>配了非正数却按默认值跑 → 同上，而且更难发现（配置里明明写了 0）。</li>
 * </ul>
 *
 * <p>
 * <b>为什么不起服务器</b>：只测"配置 → 引擎列表 → 登记表"这一跳。绑定端口、起 Netty、
 * 真实往返由 {@code transport.udp.UdpTransportRoundTripTest} 覆盖；不启动引擎也能测，
 * 是因为 {@link TransportManager#createTransportEngines} 与
 * {@link TransportManager#createUdpClaimRegistry} 都是包内可见（与
 * {@code TransportEngineSelectionTest} 同一处置）。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：
 * <ul>
 * <li>{@code createUdpClaimRegistry} 改成"总是 new 一个"（不判断有没有 UDP 端点）→
 * {@link #tcpOnlyEngineHasNoClaimRegistry()} 失败；</li>
 * <li>取 {@code Math.max} 而不是 {@code Math.min}（或固定用第一个端点的值）→
 * {@link #theStrictestEndpointWins()} 失败；</li>
 * <li>{@code resolveClaimTimeoutMS} 里非正数改成回落到默认值（不抛）→
 * {@link #nonPositiveClaimTimeoutIsRejectedAtStartup()} 失败。</li>
 * </ul>
 *
 * <p>
 * <b>覆盖不到的地方（诚实说明）</b>：{@code GameServerEngine.completeLogin} 在
 * "<b>只有 TCP 端点、但会话真实存在</b>"这条组合下的返回 {@code null} 分支，没有直接用例 ——
 * 测试树里拿不到 TCP 会话的句柄（{@code TcpSessionManager} 没有"按对端地址查会话"这样的方法，
 * 而 UDP 侧有 {@code sessionFor}）。它的两个组成部件分别被覆盖：登记表的 {@code null}
 * 由本用例守，{@code setValidated()} 由 {@code UdpTransportRoundTripTest} 守。
 */
public class UdpClaimWiringTest {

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

    /**
     * 没有 UDP 端点 → <b>不建</b>登记表。
     * <p>
     * 这是 {@code completeLogin} 返回 {@code null}（= "登录响应里不加凭证字段"）的唯一依据。
     * 若这里错建成"总是有"，业务会把一张永远认领不了的凭证发给客户端 ——
     * 而现象是"UDP 一直收不到应答"，排查方向会跑到网络上。
     */
    @Test
    public void tcpOnlyEngineHasNoClaimRegistry() throws Throwable {
        List<AbstractTransportEngine> engines = createEngines(tcpOnlyYaml(), "tcpServerPort: 0\n");

        assertEquals("前提：这份配置只建出 TCP 引擎", 1, engines.size());
        assertTrue(engines.get(0) instanceof TCPNettyEngine);
        assertNull("没有 UDP 端点就不该有认领凭证登记表", TransportManager.createUdpClaimRegistry(engines));
    }

    /** 配了 UDP 端点、没写 {@code claimTimeoutMS} → 用默认值。 */
    @Test
    public void udpEndpointWithoutClaimTimeoutUsesTheDefault() throws Throwable {
        UdpClaimRegistry registry = registryOf(udpYaml("    port: 0\n"), "tcpServerPort: 0\n");

        assertNotNull("配了 UDP 端点就必须有登记表", registry);
        assertEquals("不写 claimTimeoutMS 时用 UdpConfig.DEFAULT_CLAIM_TIMEOUT_MS",
                UdpConfig.DEFAULT_CLAIM_TIMEOUT_MS, registry.ticketTtlMS());
    }

    /** 配了 {@code claimTimeoutMS} → 凭证有效期就是它（不是默认值）。 */
    @Test
    public void claimTimeoutComesFromTheConfig() throws Throwable {
        UdpClaimRegistry registry = registryOf(udpYaml("    port: 0\n    udp:\n      claimTimeoutMS: 1234\n"),
                "tcpServerPort: 0\n");

        assertNotNull(registry);
        assertEquals("凭证有效期必须读配置，而不是写死的默认值", 1234, registry.ticketTtlMS());
    }

    /**
     * 两个 UDP 端点配了不同的值 → 取<b>最小值</b>。
     * <p>
     * 判据：凭证是引擎级的（业务调 {@code completeLogin} 时还不知道客户端会连哪个端口），
     * 而未认领会话的窗口是逐端点的 —— 取最严格的一侧，因为"凭证活得比未认领会话的窗口更久"
     * 没有意义（那个会话早就被回收了）。
     */
    @Test
    public void theStrictestEndpointWins() throws Throwable {
        String yaml = String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    udp:",
                "      claimTimeoutMS: 4321",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    udp:",
                "      claimTimeoutMS: 1234",
                "");
        UdpClaimRegistry registry = registryOf(yaml, "tcpServerPort: 0\n");

        assertNotNull(registry);
        assertEquals("多个 UDP 端点取值不同时必须取最小值（最严格的一侧）", 1234, registry.ticketTtlMS());
    }

    /**
     * 非正数的 {@code claimTimeoutMS} → <b>启动期失败</b>并点名这个键。
     * <p>
     * 不能回落到默认值：配 0 的人想表达"立刻失效"，静默按 5s 跑会让这条安全参数
     * 看起来生效了、实际宽了 5 秒 —— 与 {@code maxDatagramBytes} 小于自动值时抛异常同一判据。
     */
    @Test
    public void nonPositiveClaimTimeoutIsRejectedAtStartup() throws Throwable {
        try {
            createEngines(udpYaml("    port: 0\n    udp:\n      claimTimeoutMS: 0\n"), "tcpServerPort: 0\n");
            fail("claimTimeoutMS=0 必须在启动期失败：静默按默认值跑会让安全参数看起来生效了、实际宽了 5 秒");
        } catch (IllegalStateException e) {
            assertTrue("异常消息必须点名是哪个键、第几个端点：" + e.getMessage(),
                    e.getMessage().contains("claimTimeoutMS") && e.getMessage().contains("transportEngines[0]"));
        }
    }

    /**
     * 认领窗口的<b>建议下限</b>判定：低于 10s 应当告警（不是失败）。
     * <p>
     * 判据来自实测：{@code claimTimeoutMS} 必须大于客户端一轮认领的重试预算
     * （常见 3 次 × 3s = 9s）；20% 丢包下 5s 实测撞 6 次 EXPIRED、10s 撞 0 次。
     * 这条只守阈值语义 —— "告警真的打出来了"属于日志断言，代价高于收益，
     * 所以把判定抽成纯函数 {@code claimTimeoutIsBelowRecommendation} 直接断言。
     */
    @Test
    public void claimTimeoutBelowRecommendationIsFlagged() {
        assertTrue("5s（默认值）低于建议下限，必须告警：高丢包下它会先于客户端重试预算过期",
                TransportManager.claimTimeoutIsBelowRecommendation(5_000));
        assertTrue("9s 恰好等于重试预算，仍然没有余量 → 仍应告警",
                TransportManager.claimTimeoutIsBelowRecommendation(9_000));
        assertFalse("10s = 9s 预算 + 1s 余量，正好达标，不该告警",
                TransportManager.claimTimeoutIsBelowRecommendation(10_000));
        assertFalse("30s 明显达标", TransportManager.claimTimeoutIsBelowRecommendation(30_000));
    }

    /**
     * 会话不存在时 {@code completeLogin} <b>不抛</b>、返回 {@code null}。
     * <p>
     * 这是正常竞态（登录响应还没发出去，客户端就断了），不是错误；但实现里必须留日志，
     * 否则"业务调了 completeLogin 却没生效"没有任何线索。这里只守"不抛 + 返回 null"
     * （不启动引擎时传输层没有任何会话，正好是这条路径）。
     */
    @Test
    public void completeLoginWithoutASessionReturnsNullWithoutThrowing() {
        GameServerEngine engine = new GameServerEngine();

        assertNull("会话不在任何引擎里时必须返回 null，而不是抛异常",
                engine.completeLogin(new ProbeSession(1)));
    }

    /** {@code null} 会话是编程错误，但也只告警 + 返回 {@code null}（不能把调用方打挂）。 */
    @Test
    public void completeLoginWithNullSessionReturnsNullWithoutThrowing() {
        GameServerEngine engine = new GameServerEngine();

        assertNull(engine.completeLogin(null));
    }

    // ------------------------------------------------------------------
    // 配置与引擎装配工具
    // ------------------------------------------------------------------

    private UdpClaimRegistry registryOf(String transportYaml, String engineYaml) throws Throwable {
        return TransportManager.createUdpClaimRegistry(createEngines(transportYaml, engineYaml));
    }

    /** 不配 {@code transportEngines} → 走"单个 TCP 引擎"这条默认路径。 */
    private static String tcpOnlyYaml() {
        return "";
    }

    private static String udpYaml(String udpEndpointBody) {
        return String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                udpEndpointBody,
                "");
    }

    private static String kcpYaml(String kcpEndpointBody) {
        return String.join("\n",
                "transportEngines:",
                "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                kcpEndpointBody,
                "");
    }

    /**
     * 用临时配置目录起一个"只加载配置、不启动"的引擎，并让它按 {@code transport.yaml} 建引擎。
     * <p>
     * 与 {@code TransportEngineSelectionTest} 里那个同名工具是同一套做法（各自私有：
     * 两条用例关心的是不同的东西，共用一个测试基类会把它们绑在一起）。
     */
    private static List<AbstractTransportEngine> createEngines(String transportYaml, String engineYaml)
            throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-claim-base");
        Path workspaceDir = Files.createTempDirectory("engine-claim-workspace");
        Files.writeString(baseDir.resolve("transport.yaml"), transportYaml, StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("engine.yaml"), engineYaml, StandardCharsets.UTF_8);
        System.setProperty(CONFIG_PATH, baseDir.toString());
        System.setProperty(WORKSPACE_PATH, workspaceDir.resolve("workspace.yaml").toString());
        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        return TransportManager.createTransportEngines(engine);
    }

    /**
     * <b>KCP 端点也必须建出登记表</b>（2026-10-17 加）：KCP 与裸 UDP 共用同一套认领协议 ——
     * 两者都是“没有自己的登录”的 UDP 家族通道。漏掉这一条的表现是：KCP 端点上
     * {@code completeLogin} 返回 {@code null}（客户端拿不到凭证），而 KCP 侧又要求认领 ——
     * 于是“KCP 通道永远用不了”，且服务端没有任何报错。
     */
    @Test
    public void kcpOnlyEngineHasAClaimRegistry() throws Throwable {
        List<AbstractTransportEngine> engines = createEngines(kcpYaml("    port: 0\n"), "tcpServerPort: 0\n");

        assertEquals("前提：这份配置只建出 KCP 引擎", 1, engines.size());
        assertTrue(engines.get(0) instanceof KcpNettyEngine);
        UdpClaimRegistry registry = TransportManager.createUdpClaimRegistry(engines);
        assertNotNull("配了 KCP 端点就必须有认领凭证登记表", registry);
        assertEquals("不写 kcp.claimTimeoutMS 时用默认值",
                KcpParameters.DEFAULT_CLAIM_TIMEOUT_MS, registry.ticketTtlMS());
    }

    /**
     * 同时有裸 UDP 与 KCP 端点、取值不同 → 仍然取<b>最小值</b>（判据同 UDP 多端点）。
     */
    @Test
    public void claimTimeoutIsTheMinimumAcrossUdpAndKcp() throws Throwable {
        String yaml = String.join("\n",
                "transportEngines:",
                "  - className: \"" + UdpNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    udp:",
                "      claimTimeoutMS: 4321",
                "  - className: \"" + KcpNettyEngine.class.getName() + "\"",
                "    port: 0",
                "    kcp:",
                "      claimTimeoutMS: 1234",
                "");
        UdpClaimRegistry registry = registryOf(yaml, "tcpServerPort: 0\n");

        assertNotNull(registry);
        assertEquals("UDP 与 KCP 混布时必须取两者的最小值（凭证是引擎级的）",
                1234, registry.ticketTtlMS());
    }

    /** 最小会话标识：本用例只用到"查不到"这条路径。 */
    private static final class ProbeSession implements SessionIdentifier {

        private final int sessionIdKey;

        private ProbeSession(int sessionIdKey) {
            this.sessionIdKey = sessionIdKey;
        }

        @Override
        public Integer getSessionIdKey() {
            return sessionIdKey;
        }

        @Override
        public long getRegisterTimeNS() {
            return 0;
        }

        @Override
        public String getIP() {
            return "127.0.0.1";
        }

        @Override
        public boolean identifierEquals(SessionIdentifier other) {
            return other != null && other.getSessionIdKey().equals(sessionIdKey);
        }
    }
}
