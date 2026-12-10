package com.zyd.game.gameserver.warzone;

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
 * {@link WarZoneGameConfig} 的键表契约：默认关闭、缺键一次报全、可选键有默认值、非法值指名键名。
 *
 * <p><b>为什么这些断言值得写</b>：这几项配错的表现都是「游戏服起来了，活动里没有战区」——
 * 日志里只有一行 refresh 失败。尤其 {@code purpose} 配错（与发布侧不一致）不会报错，
 * 只会一直「没发布」。
 */
public class WarZoneGameConfigTest {

    private static final Path SOURCE = Path.of("warzone-game.properties");

    private final String previousProperty = System.getProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY);

    @After
    public void restoreSystemProperty() {
        if (previousProperty == null) {
            System.clearProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY);
        } else {
            System.setProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY, previousProperty);
        }
    }

    @Test
    public void shouldParseACompleteConfiguration() {
        Properties properties = complete();

        WarZoneGameConfig config = WarZoneGameConfig.parse(properties, SOURCE);

        assertEquals("ranking", config.purpose());
        assertEquals("10.0.0.5", config.host());
        assertEquals(9527, config.port());
        assertEquals(15_000L, config.refreshIntervalMs());
        assertEquals(2_000L, config.deadlineMs());
    }

    @Test
    public void shouldDefaultRefreshAndDeadline() {
        Properties properties = complete();
        properties.remove(WarZoneGameConfig.KEY_REFRESH_INTERVAL_MS);
        properties.remove(WarZoneGameConfig.KEY_DEADLINE_MS);

        WarZoneGameConfig config = WarZoneGameConfig.parse(properties, SOURCE);

        assertEquals(WarZoneGameConfig.DEFAULT_REFRESH_INTERVAL_MS, config.refreshIntervalMs());
        assertEquals(WarZoneGameConfig.DEFAULT_DEADLINE_MS, config.deadlineMs());
    }

    @Test
    public void shouldReportEveryMissingKeyAtOnce() {
        try {
            WarZoneGameConfig.parse(new Properties(), SOURCE);
            fail("空配置必须抛异常");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            for (String key : new String[] {WarZoneGameConfig.KEY_PURPOSE, WarZoneGameConfig.KEY_HOST,
                    WarZoneGameConfig.KEY_PORT}) {
                // 断言带引号的形式：只判子串会被文件路径里的字蒙混过关（交接文件坑 131）。
                assertTrue("报错必须列出「" + key + "」，实际：" + message, message.contains("「" + key + "」"));
            }
            assertTrue("报错要带文件路径", message.contains(SOURCE.toAbsolutePath().normalize().toString()));
        }
    }

    @Test
    public void shouldRejectUnknownKeys() {
        Properties properties = complete();
        properties.setProperty("refreshIntervallMs", "1000");

        try {
            WarZoneGameConfig.parse(properties, SOURCE);
            fail("拼错的键必须报错，不能静默落到默认值");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("refreshIntervallMs"));
            assertTrue("要列出已知键", expected.getMessage().contains(WarZoneGameConfig.KEY_REFRESH_INTERVAL_MS));
        }
    }

    @Test
    public void shouldRejectInvalidValuesNamingTheKey() {
        Properties properties = complete();
        properties.setProperty(WarZoneGameConfig.KEY_PORT, "70000");
        properties.setProperty(WarZoneGameConfig.KEY_REFRESH_INTERVAL_MS, "0");
        properties.setProperty(WarZoneGameConfig.KEY_DEADLINE_MS, "abc");

        try {
            WarZoneGameConfig.parse(properties, SOURCE);
            fail("非法值必须报错");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue(message.contains(WarZoneGameConfig.KEY_PORT));
            assertTrue(message.contains(WarZoneGameConfig.KEY_REFRESH_INTERVAL_MS));
            assertTrue(message.contains(WarZoneGameConfig.KEY_DEADLINE_MS));
        }
    }

    @Test
    public void shouldBeDisabledWhenSystemPropertyIsAbsent() {
        System.clearProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY);

        assertFalse("默认关闭：升级一次部署不该因为少配一个键就起不来",
                WarZoneGameConfig.loadConfigured().isPresent());
    }

    @Test
    public void shouldFailWithFilePathWhenTheConfiguredFileIsMissing() {
        Path missing = Path.of(System.getProperty("java.io.tmpdir"), "no-such-warzone-game-" + System.nanoTime()
                + ".properties");
        System.setProperty(WarZoneGameConfig.CONFIG_PATH_PROPERTY, missing.toString());

        try {
            WarZoneGameConfig.loadConfigured();
            fail("配了文件但文件不存在必须抛，不能折成「未配置」");
        } catch (UncheckedIOException expected) {
            assertTrue("报错要带完整路径与系统属性名，实际：" + expected.getMessage(),
                    expected.getMessage().contains(missing.toAbsolutePath().normalize().toString())
                            && expected.getMessage().contains(WarZoneGameConfig.CONFIG_PATH_PROPERTY));
        }
    }

    private static Properties complete() {
        Properties properties = new Properties();
        properties.setProperty(WarZoneGameConfig.KEY_PURPOSE, "ranking");
        properties.setProperty(WarZoneGameConfig.KEY_HOST, "10.0.0.5");
        properties.setProperty(WarZoneGameConfig.KEY_PORT, "9527");
        properties.setProperty(WarZoneGameConfig.KEY_REFRESH_INTERVAL_MS, "15000");
        properties.setProperty(WarZoneGameConfig.KEY_DEADLINE_MS, "2000");
        return properties;
    }
}
