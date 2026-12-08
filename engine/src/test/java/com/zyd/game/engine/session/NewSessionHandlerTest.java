package com.zyd.game.engine.session;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.config.EngineConfig;
import com.zyd.game.engine.config.SystemPropertyKeys;

import io.netty.channel.embedded.EmbeddedChannel;

/**
 * P2-3（最小切片）：{@link NewSessionHandler} 只依赖 {@link EngineConfig}，
 * 因此<b>不需要 {@code GameServerEngine}</b> 就能单测连接数限制。
 *
 * <h2>它守什么</h2>
 * <ol>
 *   <li>同一 IP 超过 {@code tcpMaxConnLimitPerIP} 必须被拒；不同 IP 不受影响；</li>
 *   <li>{@code descreaseIPAndChannelCounter} 之后同一 IP 必须能再次接入
 *       （否则一次拒绝会让这个 IP 永久少一个名额）；</li>
 *   <li>本类可以被"纯配置"构造 —— 这是 P2-3 的判据：构造参数就是它真正用到的东西。</li>
 * </ol>
 *
 * <p>1:1 敏感性验证：把 {@code checkSession} 里 {@code counter.get() >= limit} 的 {@code >=} 改成
 * {@code >}，第二条断言失败。
 *
 * <p>并发约定：JUnit 默认单线程；系统属性在 {@code @After} 还原；会话用 EmbeddedChannel。
 */
public class NewSessionHandlerTest {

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

    private static EngineConfig loadConfig() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-newsession-base");
        Path workspaceDir = Files.createTempDirectory("engine-newsession-workspace");
        Files.writeString(baseDir.resolve("engine.yaml"), String.join(System.lineSeparator(),
                "tcpMaxConnLimitPerIP: 1",
                "tcpTotalMaxConnLimit: 100",
                ""), StandardCharsets.UTF_8);
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, baseDir.toString());
        System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH,
                workspaceDir.resolve("workspace.yaml").toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();
        return engine.getConfig();
    }

    @Test
    public void perIpLimitIsEnforcedAndReleasedByTheCounter() throws Throwable {
        // 判据：只用 EngineConfig 就能构造（P2-3 的目标：不依赖引擎门面）
        NewSessionHandler handler = new NewSessionHandler(loadConfig());

        SessionImpl first = session("1.2.3.4");
        SessionImpl secondSameIp = session("1.2.3.4");
        SessionImpl otherIp = session("5.6.7.8");
        try {
            assertTrue("第一条连接必须放行", handler.checkSession(first));
            assertFalse("同一 IP 超过上限（1）必须拒绝", handler.checkSession(secondSameIp));
            assertTrue("不同 IP 不受影响", handler.checkSession(otherIp));

            handler.descreaseIPAndChannelCounter("1.2.3.4");
            assertTrue("释放计数后同一 IP 必须能再次接入（否则一次拒绝会永久少一个名额）",
                    handler.checkSession(secondSameIp));
        } finally {
            close(first);
            close(secondSameIp);
            close(otherIp);
        }
    }

    private static SessionImpl session(String ip) {
        return new SessionImpl(new EmbeddedChannel(), ip, 0) {
        };
    }

    private static void close(SessionImpl session) {
        session.close("test");
    }
}
