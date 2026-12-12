package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.After;
import org.junit.Test;

/**
 * {@link ReloadBroadcastConfig} 的键表契约：<b>不含 peers</b>（收件人来自 nodeconfig）、
 * 缺键一次报全、超时必须是正整数、旧键要响亮失败。
 *
 * <p><b>为什么断言「peers 被拒绝」值得写</b>：静默忽略旧键的表现是「配了却没生效」——
 * 部署方会以为广播还在按那份清单扇出，而实际走的是 nodeconfig 里的全部节点。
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
    public void shouldDefaultTheDeadline() {
        ReloadBroadcastConfig config = ReloadBroadcastConfig.parse(new Properties(), SOURCE);

        assertEquals("缺省 2 秒：广播是运维动作，够重读两张小表又不会让 GM 一直转圈",
                ReloadBroadcastConfig.DEFAULT_DEADLINE_MS, config.deadlineMs());
    }

    @Test
    public void shouldBeOptionalOnToken() {
        assertFalse("不配 token = 不校验（升级不该卡住），生产多服建议配",
                ReloadBroadcastConfig.parse(new Properties(), SOURCE).tokenRequired());
        Properties properties = new Properties();
        properties.setProperty(ReloadBroadcastConfig.KEY_TOKEN, "secret");
        assertTrue(ReloadBroadcastConfig.parse(properties, SOURCE).tokenRequired());
    }

    @Test
    public void shouldRejectTheRetiredPeersKeyAndPointAtNodeconfig() {
        Properties properties = new Properties();
        properties.setProperty("peers", "10.0.0.1:9600");

        try {
            ReloadBroadcastConfig.parse(properties, SOURCE);
            fail("peers 已不再从配置读取：静默忽略会让部署方以为还在按它扇出");
        } catch (IllegalArgumentException expected) {
            assertTrue("要说清收件人改由 nodeconfig 提供，实际：" + expected.getMessage(),
                    expected.getMessage().contains("peers") && expected.getMessage().contains("nodeconfig"));
            assertTrue("要给出「临时只通知某几台」的做法，实际：" + expected.getMessage(),
                    expected.getMessage().contains("node="));
        }
    }

    @Test
    public void shouldRejectUnknownKeys() {
        Properties properties = new Properties();
        properties.setProperty("deadline", "1000");

        try {
            ReloadBroadcastConfig.parse(properties, SOURCE);
            fail("拼错的键必须报错：静默忽略的表现是「配了却没生效」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("deadline"));
            assertTrue("要列出已知键", expected.getMessage().contains(ReloadBroadcastConfig.KEY_DEADLINE_MS));
        }
    }

    @Test
    public void shouldRejectNonPositiveDeadline() {
        for (String value : new String[] {"0", "-5", "abc"}) {
            try {
                ReloadBroadcastConfig.parse(withDeadline(value), SOURCE);
                fail("deadlineMs 必须是正整数：" + value);
            } catch (IllegalArgumentException expected) {
                assertTrue("要指名「deadlineMs」，实际：" + expected.getMessage(),
                        expected.getMessage().contains("「" + ReloadBroadcastConfig.KEY_DEADLINE_MS + "」"));
            }
        }
    }

    @Test
    public void shouldReportAllProblemsAtOnce() {
        Properties properties = withDeadline("-1");
        properties.setProperty("peer", "b:2");

        try {
            ReloadBroadcastConfig.parse(properties, SOURCE);
            fail("多处问题必须抛");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue("改一个键重启一次是最慢的排查方式，必须一次报全：" + message,
                    message.contains("peer") && message.contains("-1"));
        }
    }

    @Test
    public void shouldBeOptionalWhenNothingIsConfigured() {
        System.clearProperty(ReloadBroadcastConfig.CONFIG_PATH_PROPERTY);

        assertFalse("没配置 = 用默认值（默认超时、不校验口令），不是「不启用」",
                ReloadBroadcastConfig.loadConfigured().isPresent());
        assertEquals(ReloadBroadcastConfig.DEFAULT_DEADLINE_MS, ReloadBroadcastConfig.defaults().deadlineMs());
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

    private static Properties withDeadline(String deadlineMs) {
        Properties properties = new Properties();
        properties.setProperty(ReloadBroadcastConfig.KEY_DEADLINE_MS, deadlineMs);
        return properties;
    }
}
