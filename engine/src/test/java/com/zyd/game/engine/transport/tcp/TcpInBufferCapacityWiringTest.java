package com.zyd.game.engine.transport.tcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.session.SessionImpl;
import com.zyd.game.engine.transport.TransportEndpoint;

/**
 * P0-1 的<b>接线</b>判据：TCP 引擎给每条会话的上行缓冲上限，必须由
 * {@code engine.yaml} 的 {@code tcpInByteNumLimit} 推出，而不是写死的 8KB。
 *
 * <p>
 * <b>为什么单独一条</b>：{@code SessionBufferCapacityTest} 只证明"容量公式对"，
 * 证明不了"引擎真的用了它"——而缺陷的形态正是"公式没用上（写死 8KB）"。
 * 这条用例构造一个真实的 {@link TCPNettyEngine}（不绑端口）读它算出来的上限，
 * 把「配置 -> 引擎 -> 会话构造函数」这一跳钉住。
 *
 * <p>
 * <b>1:1 敏感性验证</b>：把 {@code TCPNettyEngine} 构造器里的
 * {@code SessionImpl.recommendedInBufferMaxCapacity(...)} 改回常量 8KB，本用例失败。
 *
 * <p>并发约定：JUnit 默认单线程；只改系统属性并在 {@code @After} 里还原。
 */
public class TcpInBufferCapacityWiringTest {

    private static final int CONFIGURED_LIMIT = 65536;

    private String originalConfigPath;
    private String originalWorkspacePath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
        originalWorkspacePath = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
    }

    @After
    public void restoreProperties() {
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

    @Test
    public void tcpEngineCapacityFollowsConfiguredFrameLimit() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-tcp-inbuf-base");
        Path workspaceDir = Files.createTempDirectory("engine-tcp-inbuf-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"),
                "tcpInByteNumLimit: " + CONFIGURED_LIMIT + System.lineSeparator(), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        // EngineConfig 只在 execute() 之后才有值（见 RuntimeStatusFileCommand 的说明）。
        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();

        // 只构造、不 execute() —— 不绑端口、不起线程，用例不需要清理引擎。
        TCPNettyEngine tcpEngine = new TCPNettyEngine(engine,
                new TransportEndpoint("tcp-inbuf-wiring", 0, null, null, null));

        int expected = SessionImpl.recommendedInBufferMaxCapacity(CONFIGURED_LIMIT);
        assertEquals("TCP 引擎的上行缓冲上限必须随 tcpInByteNumLimit 放大"
                + "（写死 8KB 时 16KB 的合法帧会被断开）", expected, tcpEngine.inBufferMaxCapacity());
        assertTrue("上限必须能装下 16KB 的帧，实际=" + tcpEngine.inBufferMaxCapacity(),
                tcpEngine.inBufferMaxCapacity() > 16 * 1024);
    }
}
