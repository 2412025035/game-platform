package com.zyd.game.gameserver.crossserver;

import org.junit.After;
import org.junit.Test;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.Assert.*;

/**
 * {@link CrossServerGatewayConfig} 的键表契约：默认关闭、缺键一次报全、可选键有默认值、非法值指名键名。
 *
 * <p><b>为什么这些断言值得写</b>：这几项配错的表现都是「游戏服起来了，跨服调用全失败」——
 * 日志里只有传输异常。尤其 {@code purpose} 配错（与跨服进程固定的那个不一致）不会在启动期报错，
 * 只会在每次调用时被对端回 {@code INVALID_ARGUMENT}。
 *
 * <p><b>断言带「」的形式</b>：只判子串会被报错里的文件路径蒙混过关（交接文件坑 131）。
 */
public class CrossServerGatewayConfigTest {

    private static final Path SOURCE = Path.of("crossserver-client.properties");

    private final String previousProperty = System.getProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY);

    @After
    public void restoreSystemProperty() {
        if (previousProperty == null) {
            System.clearProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY);
        } else {
            System.setProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY, previousProperty);
        }
    }

    @Test
    public void shouldParseACompleteConfiguration() {
        Properties properties = complete();

        CrossServerGatewayConfig config = CrossServerGatewayConfig.parse(properties, SOURCE);

        assertEquals("ranking", config.purpose());
        assertEquals("10.0.0.5", config.host());
        assertEquals(9527, config.port());
        assertEquals(2_000L, config.deadlineMs());
    }

    @Test
    public void shouldDefaultDeadline() {
        Properties properties = complete();
        properties.remove(CrossServerGatewayConfig.KEY_DEADLINE_MS);

        CrossServerGatewayConfig config = CrossServerGatewayConfig.parse(properties, SOURCE);

        assertEquals(CrossServerGatewayConfig.DEFAULT_DEADLINE_MS, config.deadlineMs());
    }

    @Test
    public void shouldReportEveryMissingKeyAtOnce() {
        try {
            CrossServerGatewayConfig.parse(new Properties(), SOURCE);
            fail("空配置必须抛异常");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            for (String key : new String[] {CrossServerGatewayConfig.KEY_PURPOSE, CrossServerGatewayConfig.KEY_HOST,
                    CrossServerGatewayConfig.KEY_PORT}) {
                assertTrue("报错必须列出「" + key + "」，实际：" + message, message.contains("「" + key + "」"));
            }
            assertTrue("报错要带文件路径", message.contains(SOURCE.toAbsolutePath().normalize().toString()));
        }
    }

    @Test
    public void shouldRejectUnknownKeys() {
        Properties properties = complete();
        properties.setProperty("prot", "9527");

        try {
            CrossServerGatewayConfig.parse(properties, SOURCE);
            fail("拼错的键必须报错，不能静默落到默认值");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("prot"));
            assertTrue("要列出已知键", expected.getMessage().contains(CrossServerGatewayConfig.KEY_PORT));
        }
    }

    @Test
    public void shouldRejectInvalidValuesNamingTheKey() {
        Properties properties = complete();
        properties.setProperty(CrossServerGatewayConfig.KEY_PORT, "70000");
        properties.setProperty(CrossServerGatewayConfig.KEY_DEADLINE_MS, "abc");

        try {
            CrossServerGatewayConfig.parse(properties, SOURCE);
            fail("非法值必须报错");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue(message.contains("「" + CrossServerGatewayConfig.KEY_PORT + "」"));
            assertTrue(message.contains("「" + CrossServerGatewayConfig.KEY_DEADLINE_MS + "」"));
        }
    }

    @Test
    public void shouldRejectANonPositiveDeadline() {
        Properties properties = complete();
        properties.setProperty(CrossServerGatewayConfig.KEY_DEADLINE_MS, "0");

        try {
            CrossServerGatewayConfig.parse(properties, SOURCE);
            fail("deadlineMs 必须为正（不提供「无限等」）");
        } catch (IllegalArgumentException expected) {
            assertTrue("要指名 deadlineMs，实际：" + expected.getMessage(),
                    expected.getMessage().contains("「" + CrossServerGatewayConfig.KEY_DEADLINE_MS + "」"));
        }
    }

    @Test
    public void shouldBeDisabledWhenSystemPropertyIsAbsent() {
        System.clearProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY);

        assertFalse("默认关闭：升级一次部署不该因为少配一个键就起不来",
                CrossServerGatewayConfig.loadConfigured().isPresent());
    }

    @Test
    public void shouldFailWithFilePathWhenTheConfiguredFileIsMissing() {
        Path missing = Path.of(System.getProperty("java.io.tmpdir"), "no-such-crossserver-client-"
                + System.nanoTime() + ".properties");
        System.setProperty(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY, missing.toString());

        try {
            CrossServerGatewayConfig.loadConfigured();
            fail("配了文件但文件不存在必须抛，不能折成「未配置」");
        } catch (UncheckedIOException expected) {
            assertTrue("报错要带完整路径与系统属性名，实际：" + expected.getMessage(),
                    expected.getMessage().contains(missing.toAbsolutePath().normalize().toString())
                            && expected.getMessage().contains(CrossServerGatewayConfig.CONFIG_PATH_PROPERTY));
        }
    }

    private static Properties complete() {
        Properties properties = new Properties();
        properties.setProperty(CrossServerGatewayConfig.KEY_PURPOSE, "ranking");
        properties.setProperty(CrossServerGatewayConfig.KEY_HOST, "10.0.0.5");
        properties.setProperty(CrossServerGatewayConfig.KEY_PORT, "9527");
        properties.setProperty(CrossServerGatewayConfig.KEY_DEADLINE_MS, "2000");
        return properties;
    }
}
