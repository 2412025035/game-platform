package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.junit.After;
import org.junit.Test;

/**
 * {@link ReloadBroadcastConfig} 的键表契约：默认关闭、缺键一次报全、对端必须是 {@code host:port}、
 * 端口越界指名是哪一条。
 *
 * <p><b>为什么这些断言值得写</b>：这几项配错的表现都是「广播回 ok=0 failed=0」或
 * 「一台都没通知到」—— 发起方看日志只有一行摘要，看不出是清单写空了还是对端地址写坏了。
 * 配错的代价还是<b>集群长期不一致</b>：本地刷了、对端没刷，而两边日志都正常。
 *
 * <p><b>为什么断言带「」</b>：只判子串会被报错里的文件路径蒙混过关（同 {@code PeerServiceConfigTest}）。
 */
public class ReloadBroadcastConfigTest {

    private static final Path SOURCE = Path.of("reload-broadcast.properties");

    private final String previousProperty = System.getProperty(ReloadBroadcastConfig.CONFIG_PATH_PROPERTY);

    @After
    public void restoreSystemProperty() {
        if (previousProperty == null) {
            System.clearProperty(ReloadBroadcastConfig.CONFIG_PATH_PROPERTY);
        } else {
            System.setProperty(ReloadBroadcastConfig.CONFIG_PATH_PROPERTY, previousProperty);
        }
    }

    @Test
    public void shouldParsePeersAndDefaultTheDeadline() {
        ReloadBroadcastConfig config = ReloadBroadcastConfig.parse(properties("10.0.0.1:9600, 10.0.0.2:9600"), SOURCE);

        assertEquals(List.of("10.0.0.1:9600", "10.0.0.2:9600"), config.peers());
        assertEquals("缺省 2 秒：广播是运维动作，够重读两张小表又不会让 GM 一直转圈",
                ReloadBroadcastConfig.DEFAULT_DEADLINE_MS, config.deadlineMs());
        assertTrue(config.enabled());
    }

    @Test
    public void shouldDedupePeersAndKeepTheirOrder() {
        ReloadBroadcastConfig config = ReloadBroadcastConfig.parse(
                properties("b:1,a:2,b:1,c:3"), SOURCE);

        assertEquals("重复投递同一台 = 对端多刷一次（还多踢一次人）", List.of("b:1", "a:2", "c:3"), config.peers());
    }

    @Test
    public void shouldBeOptionalOnToken() {
        assertFalse("不配 token = 不校验（升级不该卡住），生产多服建议配",
                ReloadBroadcastConfig.parse(properties("a:1"), SOURCE).tokenRequired());
        assertTrue(ReloadBroadcastConfig.parse(withToken("a:1", "secret"), SOURCE).tokenRequired());
    }

    @Test
    public void shouldAllowMissingPeersSoLeafNodesCanBeConfigured() {
        Properties properties = new Properties();
        properties.setProperty(ReloadBroadcastConfig.KEY_TOKEN, "secret");

        ReloadBroadcastConfig config = ReloadBroadcastConfig.parse(properties, SOURCE);

        assertFalse("叶子节点只被通知、不扇出：没有 peers 是合法配置（配了文件就要能收通知）",
                config.enabled());
        assertTrue("但口令照样生效：入站仍然校验", config.tokenRequired());
        assertTrue(config.peers().isEmpty());
    }

    @Test
    public void shouldRejectAPeersKeyThatParsesToNothing() {
        try {
            ReloadBroadcastConfig.parse(properties(" , ,"), SOURCE);
            fail("写了 peers 却一个有效项都没有 = 拼错了，不能当成「叶子节点」静默放过");
        } catch (IllegalArgumentException expected) {
            assertTrue("要指名「peers」，实际：" + expected.getMessage(),
                    expected.getMessage().contains("「" + ReloadBroadcastConfig.KEY_PEERS + "」"));
        }
    }

    @Test
    public void shouldRejectUnknownKeys() {
        Properties properties = properties("a:1");
        properties.setProperty("peer", "b:2");

        try {
            ReloadBroadcastConfig.parse(properties, SOURCE);
            fail("拼错的键必须报错：静默忽略的表现是「配了却没生效」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("peer"));
            assertTrue("要列出已知键", expected.getMessage().contains(ReloadBroadcastConfig.KEY_PEERS));
        }
    }

    @Test
    public void shouldRejectMalformedPeersNamingTheOffendingEntry() {
        String[] bad = {"no-port", ":9600", "host:", "host:abc", "host:0", "host:70000"};
        for (String peer : bad) {
            try {
                ReloadBroadcastConfig.parse(properties(peer), SOURCE);
                fail("非法对端必须报错：" + peer);
            } catch (IllegalArgumentException expected) {
                assertTrue("要指名是哪一条，实际：" + expected.getMessage(), expected.getMessage().contains(peer));
            }
        }
    }

    @Test
    public void shouldRejectNonPositiveDeadline() {
        for (String value : new String[] {"0", "-5", "abc"}) {
            try {
                ReloadBroadcastConfig.parse(withDeadline("a:1", value), SOURCE);
                fail("deadlineMs 必须是正整数：" + value);
            } catch (IllegalArgumentException expected) {
                assertTrue("要指名「deadlineMs」，实际：" + expected.getMessage(),
                        expected.getMessage().contains("「" + ReloadBroadcastConfig.KEY_DEADLINE_MS + "」"));
            }
        }
    }

    @Test
    public void shouldReportAllProblemsAtOnce() {
        Properties properties = properties("bad");
        properties.setProperty("peer", "b:2");
        properties.setProperty(ReloadBroadcastConfig.KEY_DEADLINE_MS, "-1");

        try {
            ReloadBroadcastConfig.parse(properties, SOURCE);
            fail("多处问题必须抛");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue("改一个键重启一次是最慢的排查方式，必须一次报全：" + message,
                    message.contains("bad") && message.contains("peer") && message.contains("-1"));
        }
    }

    @Test
    public void shouldBeDisabledWhenSystemPropertyIsAbsent() {
        System.clearProperty(ReloadBroadcastConfig.CONFIG_PATH_PROPERTY);

        assertFalse("默认关闭：单服部署不该因为少配一个键就起不来",
                ReloadBroadcastConfig.loadConfigured().isPresent());
    }

    @Test
    public void shouldFailWithFilePathWhenTheConfiguredFileIsMissing() {
        Path missing = Path.of(System.getProperty("java.io.tmpdir"), "no-such-reload-broadcast-"
                + System.nanoTime() + ".properties");
        System.setProperty(ReloadBroadcastConfig.CONFIG_PATH_PROPERTY, missing.toString());

        try {
            ReloadBroadcastConfig.loadConfigured();
            fail("配了文件但文件不存在必须抛，不能折成「未配置」");
        } catch (UncheckedIOException expected) {
            assertTrue("报错要带完整路径与系统属性名，实际：" + expected.getMessage(),
                    expected.getMessage().contains(missing.toAbsolutePath().normalize().toString())
                            && expected.getMessage().contains(ReloadBroadcastConfig.CONFIG_PATH_PROPERTY));
        }
    }

    private static Properties properties(String peers) {
        Properties properties = new Properties();
        properties.setProperty(ReloadBroadcastConfig.KEY_PEERS, peers);
        return properties;
    }

    private static Properties withToken(String peers, String token) {
        Properties properties = properties(peers);
        properties.setProperty(ReloadBroadcastConfig.KEY_TOKEN, token);
        return properties;
    }

    private static Properties withDeadline(String peers, String deadlineMs) {
        Properties properties = properties(peers);
        properties.setProperty(ReloadBroadcastConfig.KEY_DEADLINE_MS, deadlineMs);
        return properties;
    }
}
