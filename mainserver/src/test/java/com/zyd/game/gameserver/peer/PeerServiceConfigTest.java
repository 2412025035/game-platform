package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.After;
import org.junit.Test;

/**
 * {@link PeerServiceConfig} 的键表契约：默认关闭、缺键一次报全、端口必须有值、非法值指名键名。
 *
 * <p><b>为什么这些断言值得写</b>：这几项配错的表现都是「本进程不监听，对端一律 UNAVAILABLE」——
 * 而本进程日志里只有一行「未启用」或「已启动」，看不出是端口配错了还是没配。
 *
 * <p><b>断言带「」的形式</b>：只判子串会被报错里的文件路径蒙混过关（交接文件坑 131）。
 */
public class PeerServiceConfigTest {

    private static final Path SOURCE = Path.of("peer-service.properties");

    private final String previousProperty = System.getProperty(PeerServiceConfig.CONFIG_PATH_PROPERTY);

    @After
    public void restoreSystemProperty() {
        if (previousProperty == null) {
            System.clearProperty(PeerServiceConfig.CONFIG_PATH_PROPERTY);
        } else {
            System.setProperty(PeerServiceConfig.CONFIG_PATH_PROPERTY, previousProperty);
        }
    }

    @Test
    public void shouldParseACompleteConfiguration() {
        PeerServiceConfig config = PeerServiceConfig.parse(complete("9600"), SOURCE);

        assertEquals(9600, config.listenPort());
    }

    @Test
    public void shouldAllowZeroAsSystemAssigned() {
        PeerServiceConfig config = PeerServiceConfig.parse(complete("0"), SOURCE);

        assertEquals("0 = 系统分配（用例与本地调试）", 0, config.listenPort());
    }

    @Test
    public void shouldReportTheMissingKeyWithTheFilePath() {
        try {
            PeerServiceConfig.parse(new Properties(), SOURCE);
            fail("空配置必须抛异常");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue("报错必须列出「" + PeerServiceConfig.KEY_LISTEN_PORT + "」，实际：" + message,
                    message.contains("「" + PeerServiceConfig.KEY_LISTEN_PORT + "」"));
            assertTrue("报错要带文件路径", message.contains(SOURCE.toAbsolutePath().normalize().toString()));
        }
    }

    @Test
    public void shouldRejectUnknownKeys() {
        Properties properties = complete("9600");
        properties.setProperty("listenport", "9600");

        try {
            PeerServiceConfig.parse(properties, SOURCE);
            fail("拼错的键必须报错，不能静默落到默认值");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("listenport"));
            assertTrue("要列出已知键", expected.getMessage().contains(PeerServiceConfig.KEY_LISTEN_PORT));
        }
    }

    @Test
    public void shouldRejectNonNumericAndOutOfRangePortsNamingTheKey() {
        for (String value : new String[] {"abc", "70000", "-1"}) {
            try {
                PeerServiceConfig.parse(complete(value), SOURCE);
                fail("非法端口必须报错：" + value);
            } catch (IllegalArgumentException expected) {
                assertTrue("要指名「" + PeerServiceConfig.KEY_LISTEN_PORT + "」，实际：" + expected.getMessage(),
                        expected.getMessage().contains("「" + PeerServiceConfig.KEY_LISTEN_PORT + "」"));
            }
        }
    }

    @Test
    public void shouldDefaultToTheStandardPortWhenNothingIsConfigured() {
        System.clearProperty(PeerServiceConfig.CONFIG_PATH_PROPERTY);

        PeerServiceConfig config = PeerServiceConfig.loadConfigured()
                .orElseThrow(() -> new AssertionError("默认启用：没配端口也应该监听默认端口"));
        assertEquals("默认端口", PeerServiceConfig.DEFAULT_LISTEN_PORT, config.listenPort());
    }

    @Test
    public void shouldFailWithFilePathWhenTheConfiguredFileIsMissing() {
        Path missing = Path.of(System.getProperty("java.io.tmpdir"), "no-such-peer-service-"
                + System.nanoTime() + ".properties");
        System.setProperty(PeerServiceConfig.CONFIG_PATH_PROPERTY, missing.toString());

        try {
            PeerServiceConfig.loadConfigured();
            fail("配了文件但文件不存在必须抛，不能折成「未配置」");
        } catch (UncheckedIOException expected) {
            assertTrue("报错要带完整路径与系统属性名，实际：" + expected.getMessage(),
                    expected.getMessage().contains(missing.toAbsolutePath().normalize().toString())
                            && expected.getMessage().contains(PeerServiceConfig.CONFIG_PATH_PROPERTY));
        }
    }

    private static Properties complete(String listenPort) {
        Properties properties = new Properties();
        properties.setProperty(PeerServiceConfig.KEY_LISTEN_PORT, listenPort);
        return properties;
    }
}
