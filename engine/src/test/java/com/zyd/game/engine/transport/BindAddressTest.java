package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.EngineConfig;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;

/**
 * 守住 {@code engine.yaml} 的 {@code host} 真的决定监听地址。
 *
 * <p>
 * <b>为什么需要它（2026-10-13 修掉的安全相关静默失效）</b>：过去传输层绑的是
 * {@code new InetSocketAddress(getPort())} —— 那是<b>通配地址</b>（0.0.0.0），
 * 于是 {@code host} 配了也不生效：把它改成 {@code 127.0.0.1} 的人以为"只监听本机"，
 * 实际仍对所有网卡开放。**这类"配了不生效"在安全字段上最危险**（与 IP 黑白名单同类）。
 *
 * <p>
 * <b>判据</b>：未配置（{@code null} / 空白）→ 通配地址（与改造前行为一致，不能因为
 * "少配一个键"就起不来）；配了 → 必须用它。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code AbstractTransportEngine} 的
 * {@code resolveBindAddress(...)} 换回 {@code new InetSocketAddress(port)} →
 * {@link #configuredHostIsActuallyUsedForBinding} 失败（拿到的仍是通配地址）。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；系统属性在 {@link #restore()} 里还原。
 * 本用例只算地址、<b>不绑端口</b>。
 */
public class BindAddressTest {

    private static final int PORT = 61234;

    private String originalConfigPath;
    private String originalWorkspacePath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
    }

    @After
    public void restore() {
        restore(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
        restore(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, originalWorkspacePath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /** 未配置 → 通配地址（等价于旧行为 {@code new InetSocketAddress(port)}）。 */
    @Test
    public void unconfiguredBindsToWildcard() {
        assertTrue("null → 通配地址",
                AbstractTransportEngine.resolveBindAddress(null, PORT).getAddress().isAnyLocalAddress());
        assertTrue("空白 → 通配地址",
                AbstractTransportEngine.resolveBindAddress("   ", PORT).getAddress().isAnyLocalAddress());
        assertTrue("显式写 0.0.0.0 → 通配地址",
                AbstractTransportEngine.resolveBindAddress("0.0.0.0", PORT).getAddress().isAnyLocalAddress());
    }

    /** 配了具体地址 → 必须用它（这是"只监听本机"能生效的前提）。 */
    @Test
    public void configuredHostIsHonored() {
        InetSocketAddress loopback = AbstractTransportEngine.resolveBindAddress("127.0.0.1", PORT);
        assertTrue("127.0.0.1 必须是回环地址，而不是通配地址",
                loopback.getAddress().isLoopbackAddress());
        assertEquals("端口必须照传", PORT, loopback.getPort());
    }

    /** 接线：{@code engine.yaml} 里写的 host 会一路走到监听地址（只测"配置被读到"这一跳）。 */
    @Test
    public void configuredHostIsActuallyUsedForBinding() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-bind-base");
        Path workspaceDir = Files.createTempDirectory("engine-bind-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"),
                "host: \"127.0.0.1\"\ntcpServerPort: 61234\n", StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        EngineConfig config = new EngineConfig();
        config.execute();

        assertEquals("配置里的 host 必须被读到", "127.0.0.1", config.getHost());
        assertTrue("并且真的成为监听地址（旧实现恒为通配地址）",
                AbstractTransportEngine.resolveBindAddress(config.getHost(), PORT).getAddress().isLoopbackAddress());
    }

    /**
     * <b>端到端</b>：真的起一个 TCP 传输引擎（只起传输层，不起整条引擎命令链 ——
     * 后者会拉起进程级 actor runtime，单测里不可行），断言它<b>绑到了配置的网卡</b>。
     * <p>
     * <b>为什么必须是这条</b>：上面两条只覆盖"地址怎么算"与"配置被读到"，
     * 而真正的缺陷在"算出来的地址有没有被用上"（旧实现调的是 {@code new InetSocketAddress(port)}）。
     * 敏感性验证：把 {@code _executeOnce} 换回 {@code new InetSocketAddress(getPort())} → 本用例失败。
     * <p>
     * 端口用 <b>0</b>（让 OS 分配临时端口），所以不会与其它用例抢端口；
     * 这里只断言<b>地址</b>（回环 vs 通配），不断言端口。
     */
    @Test
    public void engineBindsToTheConfiguredHost() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-bind-e2e-base");
        Path workspaceDir = Files.createTempDirectory("engine-bind-e2e-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"),
                "host: \"127.0.0.1\"\ntcpServerPort: 0\n", StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        TCPNettyEngine tcpEngine = new TCPNettyEngine(engine,
                new TransportEndpoint("BindAddressTest", 0, null, null, null));
        try {
            tcpEngine.execute();
            InetSocketAddress bound = (InetSocketAddress) tcpEngine.bootstrap.config().localAddress();
            assertTrue("必须绑到配置的 127.0.0.1，而不是通配地址（旧实现就是通配）",
                    bound.getAddress().isLoopbackAddress());
        } finally {
            tcpEngine.rollback();
        }
    }
}
