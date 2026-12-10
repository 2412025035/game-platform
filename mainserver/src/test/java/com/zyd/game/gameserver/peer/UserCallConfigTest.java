package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.junit.Test;

/**
 * {@link UserCallConfig} 的解析口径：<b>没配 = 只问本地；配了就必须生效；一次报出全部问题</b>。
 *
 * <h2>为什么这些断言重要</h2>
 * 配置错误的表现是「看起来配了、其实没生效」：键名拼错会让 {@code peers} 为空 → 出站只问本地，
 * 而 GM 应答与正常单服完全一样；端口写错会让每次投递都超时，运维只会看到「对端没结论」。
 * 两者都不会崩，所以必须在启动期一次报出来。
 *
 * <h2>敏感性（1:1）</h2>
 * 把未知键检查去掉 → {@link #unknownKeyIsReported()} 红；
 * 把空 {@code peers} 当成错误 → {@link #emptyPeersMeansLocalOnly()} 红（单服部署会被卡住）。
 */
public class UserCallConfigTest {

    private static final Path SOURCE = Path.of("user-call.properties");

    @Test
    public void emptyPeersMeansLocalOnly() {
        Properties properties = new Properties();
        properties.setProperty("peers", "  ");

        UserCallConfig config = UserCallConfig.parse(properties, SOURCE);

        assertEquals("没写 peers = 只问本地（单服部署的常态，不是错误）", List.of(), config.peers());
        assertFalse(config.hasFallbackPeers());
        assertEquals(UserCallConfig.DEFAULT_DEADLINE_MS, config.deadlineMs());
        assertFalse(config.tokenRequired());
    }

    @Test
    public void peersAreTrimmedDedupedAndKeepOrder() {
        Properties properties = new Properties();
        properties.setProperty("peers", " 10.0.0.1:39602, 10.0.0.2:39602 , 10.0.0.1:39602 ");
        properties.setProperty("deadlineMs", "1500");
        properties.setProperty("token", "  secret  ");

        UserCallConfig config = UserCallConfig.parse(properties, SOURCE);

        assertEquals("顺序就是询问顺序；重复的不能问两遍",
                List.of("10.0.0.1:39602", "10.0.0.2:39602"), config.peers());
        assertTrue(config.hasFallbackPeers());
        assertEquals(1500L, config.deadlineMs());
        assertEquals("口令两侧空白要去掉（否则与对端配置差一个空格就永远 BAD_TOKEN）", "secret", config.token());
        assertTrue(config.tokenRequired());
    }

    @Test
    public void tokenWithoutPeersIsAllowed() {
        Properties properties = new Properties();
        properties.setProperty("token", "secret");

        UserCallConfig config = UserCallConfig.parse(properties, SOURCE);

        assertFalse("只配口令 = 只校验入站，不设兜底候选", config.hasFallbackPeers());
        assertTrue("入站口令必须生效（配了就必须生效）", config.tokenRequired());
    }

    @Test
    public void unknownKeyIsReported() {
        Properties properties = new Properties();
        properties.setProperty("peer", "10.0.0.1:1");

        try {
            UserCallConfig.parse(properties, SOURCE);
            fail("拼错的键必须报出来，否则 peers 为空、出站静默只问本地");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("peer"));
            assertTrue(expected.getMessage().contains("不认识的键"));
        }
    }

    @Test
    public void malformedPeerIsReported() {
        Properties properties = new Properties();
        properties.setProperty("peers", "10.0.0.1:39602, no-port, 10.0.0.3:70000");

        try {
            UserCallConfig.parse(properties, SOURCE);
            fail("非法对端必须报出来");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue(message, message.contains("no-port"));
            assertTrue(message, message.contains("70000"));
            assertTrue("一次报出全部问题（改一个键重启一次最慢）", message.contains("2 处问题"));
        }
    }

    @Test
    public void nonPositiveDeadlineIsRejected() {
        Properties properties = new Properties();
        properties.setProperty("deadlineMs", "0");

        try {
            UserCallConfig.parse(properties, SOURCE);
            fail("不提供「无限等」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("deadlineMs"));
        }
    }

    @Test
    public void zonePeersKeyIsNoLongerAccepted() {
        Properties properties = new Properties();
        properties.setProperty("zonePeers", "18=127.0.0.1:16043");

        try {
            UserCallConfig.parse(properties, SOURCE);
            fail("zonePeers 已删除（路由由拓扑自动推导）：留着它必须报「不认识的键」，"
                    + "否则运维会以为手工表还生效，而路由其实只看拓扑");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("zonePeers"));
            assertTrue(expected.getMessage().contains("不认识的键"));
        }
    }

    @Test
    public void defaultsProvideTimeoutWithoutAnyFile() {
        UserCallConfig defaults = UserCallConfig.defaults();

        assertEquals("没有配置文件时也要能自动路由（超时取默认值）",
                List.of(), defaults.peers());
        assertEquals(UserCallConfig.DEFAULT_DEADLINE_MS, defaults.deadlineMs());
        assertFalse(defaults.tokenRequired());
        assertFalse(defaults.hasFallbackPeers());
    }

    @Test
    public void loadWithoutPropertyIsEmpty() {
        String previous = System.getProperty(UserCallConfig.CONFIG_PATH_PROPERTY);
        System.clearProperty(UserCallConfig.CONFIG_PATH_PROPERTY);
        try {
            assertFalse("没设 -D = 没配置（不是错误）", UserCallConfig.loadConfigured().isPresent());
        } finally {
            if (previous != null) {
                System.setProperty(UserCallConfig.CONFIG_PATH_PROPERTY, previous);
            }
        }
    }
}
